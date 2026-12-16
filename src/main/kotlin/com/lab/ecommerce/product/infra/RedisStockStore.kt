package com.lab.ecommerce.product.infra

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component

/**
 * Redis에 둔 "재고 사본". (진짜 원본은 MySQL product.stock)
 *
 * ## 저장 모양
 * - 키   : "stock:{productId}"  예) stock:1
 * - 값   : 남은 재고 숫자를 문자열로  예) "100"
 *   Redis의 문자열 값은 숫자처럼 INCRBY / DECRBY 할 수 있다.
 *
 * ## 왜 패키지가 product/infra 인가?
 * domain(Product, ProductRepository)은 "재고란 무엇인가"라는 규칙이고,
 * 이 클래스는 "재고를 Redis에 어떻게 저장하나"라는 기술 세부사항이다.
 * 기술(Redis)을 바꿔도 domain 코드는 안 바뀌게 infra로 분리했다.
 *
 * ## 왜 Lua 스크립트인가? (가장 중요)
 * Lua 없이 짜면 이렇게 된다.
 *   1) GET stock:1          → "1"
 *   2) 앱에서 if (1 >= 1)   → 통과
 *   3) DECRBY stock:1 1     → 0
 * 요청 A가 1)과 3) 사이에 있을 때, 요청 B도 1)에서 "1"을 읽으면 둘 다 통과한다.
 * 3)이 두 번 실행돼서 재고가 -1이 된다 = 초과 판매. Phase 1 NAIVE와 똑같은 check-then-act 문제다.
 *
 * Redis는 명령을 "한 줄로 세워 하나씩" 처리한다(싱글 스레드로 명령 실행).
 * 그리고 Lua 스크립트 하나는 통째로 "명령 하나"처럼 실행된다. 스크립트가 끝날 때까지 다른 요청은 끼어들 수 없다.
 * 그래서 "읽기 → 확인 → 빼기"가 쪼개지지 않는다. 락도, 재시도도 필요 없다.
 *
 * 🧒 번호표 담당자가 한 명뿐이라, 한 아이에게 "남았나 보고 → 한 장 주기"를 끝까지 해 준 다음에야
 *    다음 아이를 받는 것과 같다. 두 아이가 동시에 마지막 한 장을 받을 수 없다.
 *
 * ## 주의
 * - 스크립트가 도는 동안 Redis 전체가 다른 일을 못 한다 → 스크립트는 짧고 단순하게 (반복문·대량 키 조회 금지).
 * - 스크립트가 중간에 에러로 멈추면, 그 전까지 실행된 쓰기 명령은 되돌려지지 않는다 (DB 트랜잭션의 롤백과 다름).
 *   그래서 이 스크립트는 "쓰기(DECRBY)를 마지막 한 줄에만" 두었다.
 * - Redis Cluster에서는 스크립트가 건드리는 키가 모두 같은 슬롯에 있어야 한다. 여기선 키가 1개라 문제없다.
 */
@Component
class RedisStockStore(
    /**
     * 키와 값을 모두 "문자열"로 다루는 RedisTemplate (Spring Boot가 자동으로 빈을 만들어 준다).
     * 그냥 RedisTemplate<Any, Any>는 값을 자바 직렬화 바이트로 저장해서
     * redis-cli로 봤을 때 "\xac\xed\x00..." 처럼 깨져 보이고, Lua에서 숫자로 다룰 수도 없다.
     */
    private val redis: StringRedisTemplate,
) {

    /**
     * 재고가 충분하면 quantity만큼 빼고, 아니면 아무것도 안 바꾼다. (원자적)
     *
     * redis.execute(스크립트, 키 목록, 인자...)
     * - 키 목록 → Lua 안에서 KEYS[1], KEYS[2] ... (Lua 배열은 1부터 시작)
     * - 인자     → Lua 안에서 ARGV[1], ARGV[2] ...
     *   StringRedisTemplate이라 인자도 문자열로 넘긴다 → Lua에서 tonumber()로 숫자로 바꾼다.
     *
     * 키를 스크립트 안에 문자열로 박지 않고 KEYS로 넘기는 이유:
     * Redis Cluster가 "이 스크립트가 어떤 키를 건드리는지" 알아야 맞는 노드로 보낼 수 있기 때문 (관례).
     *
     * 반환값(Long)의 약속
     * - -2 (NOT_LOADED) : 키가 없음. Redis에 재고를 아직 안 올렸거나, Redis가 재시작돼 사라짐
     * - -1 (NOT_ENOUGH) : 재고 부족. 아무것도 안 뺐음
     * - 0 이상          : 빼고 남은 재고 (DECRBY의 결과)
     * 재고는 0 아래로 내려가지 않으니 음수를 "신호"로 써도 정상 값과 겹치지 않는다.
     */
    fun tryDecrease(productId: Long, quantity: Int): Result {
        val r = redis.execute(DECREASE, listOf(key(productId)), quantity.toString())
            // 스크립트는 항상 숫자를 반환하므로 null이면 연결 문제 등 비정상 상황 → 바로 예외
            ?: error("redis returned null")

        // 숫자 신호를 "이름 있는 결과"로 바꿔 돌려준다.
        // 호출하는 쪽이 -1, -2 같은 마법의 숫자를 몰라도 되게 하기 위해서다.
        return when (r) {
            NOT_LOADED -> Result.NotLoaded
            NOT_ENOUGH -> Result.NotEnough
            else -> Result.Decreased(r)
        }
    }

    /**
     * 되돌리기(보상). Redis에서는 뺐는데 DB 저장이 실패했을 때 번호표를 반납한다.
     *
     * INCRBY 하나만 쓰므로 그 자체로 원자적이다 (Lua 불필요: "확인"이 없고 "더하기"만 있으니까).
     * ⚠️ 키가 없으면 INCRBY는 0에서 시작해 quantity를 만든다. 즉 그 사이 Redis가 비었다면
     *    "재고 1" 같은 틀린 값이 생길 수 있다. 실험용이라 감수하고, 실무라면 정산 배치로 DB와 맞춘다.
     */
    fun increase(productId: Long, quantity: Int) {
        redis.opsForValue().increment(key(productId), quantity.toLong())
    }

    /**
     * 실험 초기화(/lab/products/{id}/reset): 무조건 덮어쓴다 (SET).
     * 부하 테스트 시작 전에 DB 재고와 Redis 재고를 같은 값으로 맞추는 용도.
     */
    fun set(productId: Long, stock: Int) = redis.opsForValue().set(key(productId), stock.toString())

    /**
     * 키가 없을 때만 넣는다 (SET key value NX). 키가 이미 있으면 아무것도 안 한다.
     *
     * 왜 그냥 SET이 아닌가?
     * Redis가 비어 있을 때 200명이 동시에 "키가 없네 → DB 값(100)으로 채우자"를 할 수 있다.
     *   A가 100을 넣음 → 몇 명이 차감해서 97 → 늦게 온 B가 SET으로 다시 100을 넣음
     *   → 이미 판 3개가 되살아나서 3개를 더 팔게 된다(초과 판매).
     * NX는 "첫 번째로 넣은 값만 남기고 나머지는 무시"하므로 이 덮어쓰기가 생기지 않는다.
     *
     * (남는 틈: DB에서 100을 읽은 뒤 Redis에 넣기 전 사이에 다른 주문이 DB에 반영되면 값이 약간 어긋날 수 있다.
     *  실무에서는 상품 오픈 전에 미리 올려 두는 "워밍업"으로 이 경로를 아예 안 타게 한다.)
     */
    fun setIfAbsent(productId: Long, stock: Int) {
        redis.opsForValue().setIfAbsent(key(productId), stock.toString())
    }

    /** 정합성 리포트용 조회. 키가 없으면 null */
    fun get(productId: Long): Int? = redis.opsForValue().get(key(productId))?.toInt()

    /**
     * tryDecrease의 결과 종류.
     *
     * sealed interface: "결과는 이 세 가지뿐"이라고 컴파일러에게 알려 준다.
     * 그래서 호출하는 쪽의 when에서 하나라도 빠뜨리면 컴파일 에러가 나고, else가 필요 없다.
     * (새 결과를 추가하면 처리 안 한 곳을 컴파일러가 전부 찾아 준다)
     *
     * - data class Decreased : 남은 재고라는 "값"을 들고 다녀야 해서 class
     * - data object          : 들고 다닐 값이 없으니 객체 하나만 만들어 재사용 (싱글턴).
     *                          data를 붙이면 로그에 "NotEnough"처럼 이름이 예쁘게 찍힌다.
     */
    sealed interface Result {
        data class Decreased(val remaining: Long) : Result
        data object NotEnough : Result
        data object NotLoaded : Result
    }

    /** companion object: 클래스에 하나만 있으면 되는 것들 (자바의 static과 비슷) */
    companion object {
        private const val NOT_LOADED = -2L
        private const val NOT_ENOUGH = -1L

        /** 키 이름 규칙을 한곳에 모아 둔다. "stock:" 오타 하나로 다른 키를 보는 사고를 막기 위해 */
        private fun key(productId: Long) = "stock:$productId"

        /**
         * 재고 차감 Lua 스크립트.
         *
         * DefaultRedisScript(스크립트 문자열, 반환 타입)
         * - 반환 타입 Long: Lua의 숫자는 Redis를 거치면 정수(integer reply)로 오므로 Long으로 받는다.
         * - 객체를 상수로 한 번만 만들어 재사용한다. Spring은 스크립트의 SHA1 값을 계산해 두고
         *   EVALSHA(해시로 실행)를 먼저 시도한다 → 매번 스크립트 전문을 보내지 않아 네트워크를 아낀다.
         *   Redis에 아직 없으면(NOSCRIPT) 그때 전문으로 EVAL 한다.
         *
         * 스크립트 한 줄씩
         *   local stock = redis.call('GET', KEYS[1])
         *       → 현재 재고를 읽는다. 키가 없으면 Lua의 false가 들어온다.
         *   if not stock then return -2 end
         *       → 키 없음 신호. Redis를 아직 안 채운 상태
         *   local qty = tonumber(ARGV[1])
         *       → 인자는 문자열("1")로 오므로 숫자로 바꾼다
         *   if tonumber(stock) < qty then return -1 end
         *       → 재고 부족 신호. 여기서 끝나므로 아무것도 안 바뀐다
         *   return redis.call('DECRBY', KEYS[1], qty)
         *       → 재고에서 qty를 빼고, 뺀 뒤의 값을 돌려준다. 쓰기는 이 한 줄뿐
         *
         * 이 네 줄 전체가 다른 요청에 끊기지 않고 실행된다 = 원자성.
         *
         * 참고: quantity가 0 이하인지는 여기서 검사하지 않는다 (음수면 DECRBY가 재고를 늘려 버림).
         *       그래서 호출하는 RedisLuaOrderPlacer가 require(quantity > 0)로 먼저 막는다.
         *
         * """...""".trimIndent(): 여러 줄 문자열의 앞쪽 공통 들여쓰기를 지운다.
         * $NOT_LOADED: Kotlin 문자열 템플릿. 스크립트에 -2라는 숫자가 들어간다 (Kotlin 상수와 값을 맞추기 위해)
         */
        private val DECREASE = DefaultRedisScript(
            """
            local stock = redis.call('GET', KEYS[1])
            if not stock then return $NOT_LOADED end
            local qty = tonumber(ARGV[1])
            if tonumber(stock) < qty then return $NOT_ENOUGH end
            return redis.call('DECRBY', KEYS[1], qty)
            """.trimIndent(),
            Long::class.java,
        )
    }
}
