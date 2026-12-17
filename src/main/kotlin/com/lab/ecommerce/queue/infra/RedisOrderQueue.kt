package com.lab.ecommerce.queue.infra

import org.springframework.data.redis.connection.StringRedisConnection
import org.springframework.data.redis.core.RedisCallback
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ZSetOperations.TypedTuple
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component

/**
 * Redis에 둔 주문 대기열. "누가 먼저 왔나"와 "결과가 어떻게 됐나"만 들고 있고, **재고 숫자는 들고 있지 않다**
 * (재고의 원본은 DB. 팔지 말지는 작업자가 DB에서 정한다).
 *
 * ## 저장 모양
 *   queue:seq                  STRING  번호표 발급기 (INCR). 1, 2, 3 ... 전체 상품 공통이라 번호표가 겹치지 않는다
 *   queue:{상품}:waiting       ZSET    기다리는 번호표. member = 번호표, score = 번호표
 *                                       → 점수 작은 순 = 먼저 온 순. ZRANK로 "앞에 몇 명"을 바로 알 수 있다
 *   queue:{상품}:users         HASH    userId → 번호표. 한 사람이 연타해도 줄은 한 자리만 (중복 접수 방지)
 *   queue:{상품}:soldout       STRING  품절 표시. 있으면 입구에서 바로 409 (줄이 쓸데없이 길어지지 않게)
 *   queue:active               SET     기다리는 사람이 있을 수 있는 상품 목록 (작업자가 어디를 볼지)
 *   queue:ticket:{번호표}      HASH    { productId, userId, quantity, status, enqueuedAt, decidedAt }
 *                                       status = WAITING → SUCCESS / SOLD_OUT
 *
 * ## 왜 도착 시각이 아니라 번호표(INCR)를 점수로?
 * 같은 ms에 두 명이 오면 시각이 같아 순서가 애매하다. INCR은 Redis가 한 줄로 처리하니 절대 겹치지 않는다
 * = 은행 번호표 기계.
 *
 * ## 왜 Lua인가
 * 접수는 "품절인가? → 이미 줄 섰나? → 번호표 뽑기 → 줄에 넣기 → 내 정보 저장"이 한 덩어리다.
 * 쪼개면 같은 사람이 동시에 두 번 눌렀을 때 둘 다 "아직 안 섰네"를 보고 두 자리를 차지할 수 있다.
 *
 * ⚠️ 스크립트 안에서 `queue:ticket:{번호}` 키를 직접 만들어 쓴다 (KEYS로 미리 알릴 수 없는 키).
 *    단일 Redis에서는 괜찮지만 Redis Cluster에서는 슬롯이 달라 실패할 수 있다 → 그땐 해시태그로 같은 슬롯에 둔다.
 */
@Component
class RedisOrderQueue(private val redis: StringRedisTemplate) {

    /** 접수 결과 */
    sealed interface EnqueueResult {
        /** 새로 줄을 섰다. position = 내 앞에 있는 사람 수 (0이면 맨 앞) */
        data class Accepted(val ticketId: Long, val position: Long) : EnqueueResult
        /** 이미 줄을 서 있다 (같은 사용자의 중복 접수). 같은 번호표를 돌려준다 */
        data class Duplicate(val ticketId: Long, val position: Long?) : EnqueueResult
        /** 이미 품절 */
        data object SoldOut : EnqueueResult
    }

    /** 작업자가 꺼낸 한 사람 */
    data class QueuedTicket(val ticketId: Long, val userId: Long, val quantity: Int, val enqueuedAtMs: Long)

    /** 번호표 조회 결과 */
    data class TicketView(val ticketId: Long, val productId: Long, val status: String, val position: Long?)

    fun enqueue(productId: Long, userId: Long, quantity: Int): EnqueueResult {
        val r: List<Long> = redis.execute(
            ENQUEUE,
            listOf(soldOutKey(productId), usersKey(productId), waitingKey(productId), SEQ_KEY, ACTIVE_KEY),
            userId.toString(), quantity.toString(), productId.toString(), TICKET_TTL_SECONDS.toString(),
        )
        return when (r[0]) {
            1L -> EnqueueResult.Accepted(r[1], r[2])
            0L -> EnqueueResult.Duplicate(r[1], r[2].takeIf { it >= 0 })
            else -> EnqueueResult.SoldOut
        }
    }

    /**
     * 앞에서부터 **최대** max명을 꺼낸다. 다 찰 때까지 기다리지 않는다 (1명뿐이면 1명).
     * 꺼내는 순간 줄에서 지워진다 → 꺼낸 뒤 DB 처리 전에 앱이 죽으면 이 사람들은 사라진다 (문서의 트레이드오프 참고).
     */
    fun popBatch(productId: Long, max: Int): List<QueuedTicket> {
        val flat: List<String> = redis.execute(POP, listOf(waitingKey(productId)), max.toString())
        return flat.chunked(4).map { (id, userId, qty, at) ->
            QueuedTicket(id.toLong(), userId.toLong(), qty.toInt(), at.toLong())
        }
    }

    /**
     * 꺼냈는데 처리하지 못했을 때(DB 장애 등) 원래 자리로 되돌린다.
     * 점수가 번호표 그대로라 줄의 맨 뒤가 아니라 **원래 순서대로** 들어간다.
     */
    fun requeue(productId: Long, tickets: List<QueuedTicket>) {
        if (tickets.isEmpty()) return
        val tuples = tickets.map { TypedTuple.of(it.ticketId.toString(), it.ticketId.toDouble()) }.toSet()
        redis.opsForZSet().add(waitingKey(productId), tuples)
    }

    /** 결과 기록 (DB 커밋이 끝난 뒤에 부른다). 파이프라인으로 여러 명을 왕복 1번에 */
    fun markDecided(success: List<QueuedTicket>, soldOut: List<QueuedTicket>, decidedAtMs: Long) {
        if (success.isEmpty() && soldOut.isEmpty()) return
        redis.executePipelined(RedisCallback<Any?> { connection ->
            val c = connection as StringRedisConnection
            success.forEach { c.hMSet(ticketKey(it.ticketId), mapOf("status" to SUCCESS, "decidedAt" to decidedAtMs.toString())) }
            soldOut.forEach { c.hMSet(ticketKey(it.ticketId), mapOf("status" to SOLD_OUT, "decidedAt" to decidedAtMs.toString())) }
            null
        })
    }

    fun markSoldOut(productId: Long) {
        redis.opsForValue().set(soldOutKey(productId), "1")
    }

    fun isSoldOut(productId: Long): Boolean = redis.hasKey(soldOutKey(productId))

    /** 기다리는 사람이 있을 수 있는 상품들 (작업자가 돌아볼 목록) */
    fun activeProducts(): Set<Long> = redis.opsForSet().members(ACTIVE_KEY).orEmpty().map { it.toLong() }.toSet()

    fun waitingCount(productId: Long): Long = redis.opsForZSet().zCard(waitingKey(productId)) ?: 0

    fun find(ticketId: Long): TicketView? {
        val h = redis.opsForHash<String, String>().entries(ticketKey(ticketId))
        if (h.isEmpty()) return null
        val productId = h.getValue("productId").toLong()
        val status = h.getValue("status")
        val position = if (status == WAITING) redis.opsForZSet().rank(waitingKey(productId), ticketId.toString()) else null
        return TicketView(ticketId, productId, status, position)
    }

    /**
     * 실험 초기화: 줄·중복 표시·품절 표시를 지운다. 번호표 정보(queue:ticket:*)는 TTL로 사라진다.
     * 번호표 발급기(queue:seq)는 지우지 않는다 → 이전 실험의 번호표와 겹치지 않게.
     */
    fun reset(productId: Long) {
        redis.delete(listOf(waitingKey(productId), usersKey(productId), soldOutKey(productId)))
    }

    private fun waitingKey(productId: Long) = "queue:$productId:waiting"
    private fun usersKey(productId: Long) = "queue:$productId:users"
    private fun soldOutKey(productId: Long) = "queue:$productId:soldout"
    private fun ticketKey(ticketId: Long) = "queue:ticket:$ticketId"

    companion object {
        const val WAITING = "WAITING"
        const val SUCCESS = "SUCCESS"
        const val SOLD_OUT = "SOLD_OUT"

        private const val SEQ_KEY = "queue:seq"
        private const val ACTIVE_KEY = "queue:active"
        /** 번호표 정보를 얼마나 남길지. 결과를 확인할 시간을 넉넉히 준다 */
        private const val TICKET_TTL_SECONDS = 3600

        /**
         * 접수. KEYS[1] 품절 표시, KEYS[2] 사용자→번호표, KEYS[3] 대기 ZSET, KEYS[4] 번호표 발급기, KEYS[5] 활성 상품 SET
         *      ARGV[1] userId, ARGV[2] quantity, ARGV[3] productId, ARGV[4] TTL(초)
         * 반환 {1, 번호표, 앞사람 수}  새로 접수
         *      {0, 번호표, 앞사람 수}  이미 줄 서 있음 (이미 처리돼 줄에 없으면 앞사람 수 = -1)
         *      {-1, 0, 0}             품절
         */
        @Suppress("UNCHECKED_CAST")
        private val ENQUEUE = DefaultRedisScript(
            """
            -- ① 품절이면 줄을 세우지 않는다
            if redis.call('EXISTS', KEYS[1]) == 1 then return {-1, 0, 0} end

            -- ② 이미 줄 선 사람이면 같은 번호표를 돌려준다 (HGET 결과가 없으면 Lua에선 false)
            local existing = redis.call('HGET', KEYS[2], ARGV[1])
            if existing then
              local rank = redis.call('ZRANK', KEYS[3], existing)
              return {0, tonumber(existing), rank or -1}
            end

            -- ③ 번호표 뽑기 (1씩 증가, 절대 겹치지 않음)
            local id = redis.call('INCR', KEYS[4])

            -- 접수 시각 (대기 시간 측정용, Redis 시계 기준 ms)
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            -- ④ 줄에 서기: 점수 = 번호표 → 번호가 작을수록 앞
            redis.call('ZADD', KEYS[3], id, id)
            redis.call('HSET', KEYS[2], ARGV[1], id)
            redis.call('EXPIRE', KEYS[2], ARGV[4])
            redis.call('SADD', KEYS[5], ARGV[3])

            -- ⑤ 내 번호표 정보 저장 (작업자가 꺼낼 때, 결과 조회할 때 씀)
            local tk = 'queue:ticket:' .. id
            redis.call('HSET', tk, 'productId', ARGV[3], 'userId', ARGV[1], 'quantity', ARGV[2],
                       'status', 'WAITING', 'enqueuedAt', tostring(now))
            redis.call('EXPIRE', tk, ARGV[4])

            return {1, id, redis.call('ZRANK', KEYS[3], id)}
            """.trimIndent(),
            List::class.java,
        ) as DefaultRedisScript<List<Long>>

        /**
         * 꺼내기. KEYS[1] 대기 ZSET, ARGV[1] 최대 몇 명
         * 반환 [번호표, userId, quantity, enqueuedAt, 번호표, userId, ...] (한 사람당 4칸)
         * ZPOPMIN으로 점수가 가장 작은(= 먼저 온) 사람부터 꺼내고, 각자의 정보를 같은 스크립트에서 읽어 왕복 1번으로 끝낸다.
         */
        @Suppress("UNCHECKED_CAST")
        private val POP = DefaultRedisScript(
            """
            -- ZPOPMIN은 {member, score, member, score, ...} 순서로 돌려준다 → 2칸씩 건너뛰며 member만 쓴다
            local popped = redis.call('ZPOPMIN', KEYS[1], ARGV[1])
            local out = {}
            for i = 1, #popped, 2 do
              local id = popped[i]
              local v = redis.call('HMGET', 'queue:ticket:' .. id, 'userId', 'quantity', 'enqueuedAt')
              if v[1] then   -- 정보가 TTL로 사라진 번호표는 건너뛴다
                table.insert(out, id)
                table.insert(out, v[1])
                table.insert(out, v[2])
                table.insert(out, v[3])
              end
            end
            return out
            """.trimIndent(),
            List::class.java,
        ) as DefaultRedisScript<List<String>>
    }
}
