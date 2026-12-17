package com.lab.ecommerce.ratelimit

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component

/**
 * Redis + Lua 토큰 버킷. 주문 API 전체가 같이 쓰는 **버킷 하나**("입구 통")로 초당 주문 수를 제한한다.
 *
 * ## 전체 흐름에서의 위치
 *   POST /orders
 *     → RateLimitInterceptor.preHandle()
 *     → [여기] tryAcquire()      통과/거절 판정
 *     → 통과면 OrderController, 거절이면 RateLimitedException → 429
 *
 * ## 저장 모양 (버킷 = Redis HASH 1개)
 *   rl:{generation}:orders  →  { tokens: "37.4", ts: "1734412345678" }
 *   - tokens : 마지막으로 계산했을 때 남은 토큰 (소수점 가능. 0.3개 = "1개가 되려면 조금 더 기다려야 함")
 *   - ts     : 그 계산을 한 시각 (ms)
 *   - generation : 규칙을 바꿀 때마다 바뀌는 번호 (RateLimitSettings 참고) → 규칙이 바뀌면 새 통을 쓴다
 *   HASH를 쓴 이유: 값 2개(tokens, ts)를 키 하나에 묶어 한 번에 읽고(HMGET) 쓰기(HSET) 위해.
 *
 * ## 토큰은 누가 채우나? → 아무도 안 채운다 (lazy refill)
 * 1초마다 토큰을 넣는 타이머를 두지 않는다. 요청이 왔을 때
 * "마지막으로 본 뒤 흐른 시간 × 충전 속도"만큼 **찼다고 계산**한다.
 *   예) 용량 50, 초당 250개. 0.2개 남은 통을 2ms 뒤에 열면 → 0.2 + 0.002 × 250 = 0.7개 → 아직 1개 안 됨 → 거절
 * 타이머가 없으니 따로 돌아가는 스레드도, 아무도 안 누를 때 Redis가 할 일도 없다.
 *
 * ## 왜 Lua인가 (원자성)
 * Lua 없이 하면 "HMGET → 앱에서 계산 → HSET" 3단계가 된다.
 * 요청 A와 B가 동시에 HMGET으로 "토큰 1개"를 읽으면 둘 다 통과하고 둘 다 "0개"를 저장한다.
 * 토큰 1개로 2명이 들어간 것 = Phase 1의 check-then-act(초과 판매)와 같은 문제다.
 * Lua 스크립트는 Redis 안에서 통째로 실행되고, 끝날 때까지 다른 명령이 끼어들 수 없다.
 * (TokenBucketRateLimiterTest의 "50스레드가 동시에 눌러도 정확히 용량만큼만" 테스트가 이걸 확인한다)
 *
 * ## 시간은 Redis의 TIME으로
 * 앱 서버가 여러 대면 서버마다 시계가 몇 ms~몇 초씩 다르다. 서버 시계로 ts를 쓰면
 * 시계가 앞선 서버가 "시간이 더 흘렀다"고 계산해서 토큰을 더 채운다. Redis 한 곳의 시계만 쓰면 기준이 하나다.
 *
 * ## Redis가 죽으면? → 통과시킨다 (fail-open)
 * 레이트리밋은 "보호 장치"이지 주문 자체가 아니다. Redis 장애 때 주문을 전부 막으면(fail-closed)
 * 보호 장치 고장 때문에 서비스 전체가 멈춘다. 대신 로그와 지표(redis_error)를 남겨 바로 알 수 있게 한다.
 * (반대로 로그인 실패 횟수 제한처럼 "뚫리면 보안 사고"인 곳은 fail-closed가 맞다)
 *
 * ## 키가 하나 = 핫키
 * 모든 주문 요청이 이 키 하나를 친다. Redis 1대는 초당 수만 번은 버티지만, 그보다 커지면
 * 버킷을 N개로 쪼개(rl:..:orders:0 ~ N-1, 각각 속도 1/N) 요청을 나눠 보낸다.
 */
@Component
class TokenBucketRateLimiter(
    /** 키·값·인자를 모두 문자열로 다루는 템플릿. Lua에서 tonumber()로 숫자로 바꿔 쓴다 */
    private val redis: StringRedisTemplate,
    /** 지금 규칙(용량·속도)과 generation. 요청마다 읽는다 */
    private val settings: RateLimitSettings,
    meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 판정 결과. sealed라서 when에서 두 경우를 모두 처리했는지 컴파일러가 확인해 준다.
     * - Allowed  : 통과 (data object = 상태가 없는 싱글턴. 매번 새로 만들 필요 없음)
     * - Rejected : 거절 + 몇 ms 뒤에 토큰 1개가 다시 생기는지(→ Retry-After)
     */
    sealed interface Decision {
        data object Allowed : Decision
        data class Rejected(val retryAfterMs: Long) : Decision
    }

    /**
     * 판정 결과별 카운터 → Prometheus 지표 lab_ratelimit_total{result=...} → 대시보드 "레이트리밋 판정/초".
     * 앱 시작 때 0으로 미리 등록한다. 처음 쓰일 때 등록하면 Prometheus가 처음 본 값이
     * 이미 큰 수라서 increase()/rate()가 그만큼 빠뜨린다 (Phase 1에서 겪은 문제).
     */
    private val counters = RESULTS.associateWith {
        Counter.builder("lab.ratelimit").description("레이트리밋 판정").tag("result", it).register(meterRegistry)
    }

    /** 토큰 1개를 얻어 보고 통과/거절을 돌려준다. */
    fun tryAcquire(): Decision {
        // 규칙과 generation을 한 번에 꺼낸다 (Active 객체 하나라서 둘이 어긋나지 않음). 구조 분해 선언
        val (policy, generation) = settings.current

        // 레이트리밋이 꺼져 있으면 Redis에 가지도 않는다 (Phase 2 실험이 이 경로)
        if (!policy.enabled) return Decision.Allowed

        val result: List<Long> = try {
            redis.execute(
                SCRIPT,
                // KEYS: 스크립트가 건드리는 키 목록 → Lua의 KEYS[1]
                listOf("rl:$generation:orders"),
                // ARGV: 그 밖의 값 → Lua의 ARGV[1], ARGV[2] (문자열로 넘어가므로 Lua에서 tonumber)
                policy.capacity.toString(), policy.refillPerSec.toString(),
            )
        } catch (e: DataAccessException) {
            // Redis 연결 실패·타임아웃 등을 Spring이 DataAccessException 계열로 바꿔서 던진다
            // → fail-open: 통과시키되 기록은 남긴다 (조용히 통과시키면 장애를 모르고 지나간다)
            count("redis_error")
            log.warn("rate limiter unavailable, allowing request (fail-open): {}", e.message)
            return Decision.Allowed
        }

        // 스크립트가 돌려준 배열: [0]이 판정(1 통과 / 0 거절), [1]이 남은 토큰 또는 기다릴 ms
        return if (result[0] == ALLOWED) {
            Decision.Allowed.also { count("allowed") }
        } else {
            Decision.Rejected(result[1]).also { count("rejected") }
        }
    }

    private fun count(result: String) = counters.getValue(result).increment()

    companion object {
        /** Lua 스크립트의 return {1, ...}과 짝 */
        private const val ALLOWED = 1L

        private val RESULTS = listOf("allowed", "rejected", "redis_error")

        /**
         * 토큰 버킷 Lua 스크립트.
         *
         * 입력   KEYS[1] 버킷 키,  ARGV[1] 용량,  ARGV[2] 초당 충전
         * 반환   {1, 남은 토큰}  통과
         *        {0, 기다릴 ms}  거절
         *        Lua 숫자를 Redis가 응답으로 바꿀 때 정수로 잘라서 보내므로 소수점은 버려진다.
         *
         * 순서: ① 지금 시각 → ② "지금 토큰" 계산 → ③ 확인(모자라면 아무것도 안 쓰고 끝) → ④ 통과면 쓰기
         * 쓰기(HSET)를 맨 끝에만 두었다. Lua는 중간에 에러가 나도 이미 실행한 쓰기를 되돌리지 않으므로
         * (DB 트랜잭션의 롤백이 없다), "확인을 다 끝낸 뒤 쓰기"로 반쯤 쓴 상태를 피한다.
         *
         * DefaultRedisScript는 스크립트의 SHA1을 계산해 두고 EVALSHA로 보낸다.
         * 매번 스크립트 전문을 보내지 않고 해시만 보내므로 네트워크가 덜 든다 (처음 한 번만 전문을 올림).
         */
        @Suppress("UNCHECKED_CAST") // List::class.java로는 List<Long>을 표현할 수 없어서 캐스팅 (실제 원소는 Long)
        private val SCRIPT = DefaultRedisScript(
            """
            -- ─────────────────────────────────────────────────────────────────────
            -- 이 스크립트는 Redis 안에서 "명령 하나"처럼 처음부터 끝까지 한 번에 실행된다.
            -- 도는 동안 다른 요청은 끼어들 수 없으니, 읽고 → 계산하고 → 쓰는 사이에 값이 바뀔 걱정이 없다.
            --
            -- 입력 (Kotlin의 redis.execute(SCRIPT, 키 목록, 인자...)에서 넘어옴)
            --   KEYS[1] : 통 키. 예) "rl:1734412345678:orders"   (Lua 배열은 1번부터 센다)
            --   ARGV[1] : 용량.        예) "50"   ← 문자열로 넘어온다
            --   ARGV[2] : 초당 충전량. 예) "250"
            --
            -- Redis에 저장된 통 (HASH)
            --   tokens : "마지막으로 계산했을 때" 남은 토큰 수 (소수 가능)
            --   ts     : 그 계산을 한 시각 (ms)
            --   → 지금 토큰 수가 아니라 "과거의 쪽지"다. 지금 몇 개인지는 매번 ②에서 새로 계산한다.
            -- ─────────────────────────────────────────────────────────────────────

            -- ① 지금 시각을 ms 숫자 하나로 만든다
            --    TIME은 {"1734412345", "678901"} 처럼 {초, 그 초 안의 마이크로초}를 문자열 두 칸으로 돌려준다
            --    초 × 1000 = ms,  마이크로초 ÷ 1000 = ms (소수점은 floor로 버림)
            --    예) 1734412345 × 1000 + 678 = 1734412345678
            --    앱 서버 시계가 아니라 Redis 시계 하나만 기준으로 쓴다 (서버마다 시계가 달라도 같은 기준)
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            -- 인자는 문자열이라 계산하려면 숫자로 바꿔야 한다 ("50" → 50)
            local capacity, rate = tonumber(ARGV[1]), tonumber(ARGV[2])

            -- ② 지금 이 순간의 토큰 수를 구한다 (아직 Redis에 쓰지는 않음)
            --
            -- (2-1) 저장된 쪽지를 읽는다
            --    HMGET 키 필드1 필드2 → 두 필드 값을 한 번에 배열로 받는다
            --    키가 있으면 v = {"0.4", "1734412345200"} (문자열)
            --    키가 없으면 v = {false, false}  ← Redis의 "값 없음"은 Lua에서 nil이 아니라 false로 온다
            local v = redis.call('HMGET', KEYS[1], 'tokens', 'ts')

            -- (2-2) 숫자로 바꿔 변수에 담는다 = "과거의 값"을 일단 담아 두는 것
            --    a, b = x, y : Lua의 다중 대입. tokens = tonumber(v[1]), ts = tonumber(v[2])와 같다
            --    tonumber("0.4") → 0.4,  tonumber(false) → nil (숫자로 바꿀 수 없으면 nil)
            --    여기까지의 tokens는 "ts 시각에 남아 있던 양"이다. 그 뒤로 흐른 시간만큼 찬 양은 아직 안 더했다
            local tokens, ts = tonumber(v[1]), tonumber(v[2])

            -- (2-3) 그동안 찼을 양을 더해 tokens를 "지금 값"으로 덮어쓴다 (local이 아니므로 같은 변수에 다시 대입)
            if tokens == nil then
              -- 쪽지가 없다 = 처음이거나, 오래 안 써서 TTL로 지워진 통
              -- 어느 쪽이든 지금쯤 가득 찼을 것이므로 용량만큼 있다고 본다
              tokens = capacity
            else
              -- 흐른 시간(ms). 시계가 혹시 뒤로 가서 음수가 되면 토큰이 줄어드는 일을 막으려고 0과 비교
              local elapsed = math.max(0, now - ts)
              -- 찬 양 = 흐른 ms × 초당 충전 ÷ 1000   예) 100ms × 250 ÷ 1000 = 25개
              -- 아무리 오래 쉬어도 통 크기(capacity)를 넘을 수 없으니 min으로 자른다
              tokens = math.min(capacity, tokens + elapsed * rate / 1000)
            end
            -- 이제 tokens = "지금 이 순간 통에 있는 토큰 수"

            -- ③ 1개가 안 되면 거절한다
            --    이때 Redis에는 아무것도 쓰지 않는다. 토큰을 안 썼으니 쪽지(과거 tokens, ts)는 그대로 둬도
            --    다음 요청이 같은 방식으로 계산하면 정확한 값이 나온다 (쓰기가 줄어 Redis도 덜 바쁘다)
            --    기다릴 ms = 모자란 양 ÷ 1ms당 충전량
            --      예) 0.3개, 초당 250개 → (1 - 0.3) × 1000 / 250 = 2.8 → 올림 3ms
            --      내림하면 그 시각에 와도 아직 1개가 안 돼서 또 거절되므로 ceil(올림)
            --    돌려주는 값 {0, 기다릴 ms} → Kotlin에서 Decision.Rejected(retryAfterMs)
            if tokens < 1 then
              return {0, math.ceil((1 - tokens) * 1000 / rate)}
            end

            -- ④ 통과: 1개를 쓰고, "새 쪽지"를 남긴다
            --    HSET 키 필드 값 필드 값 → tokens와 ts를 한 번에 저장
            --    tostring: Redis에는 문자열로 저장된다 (읽을 때 다시 tonumber)
            --    ts에 now를 적는 이유: 다음 요청이 "지금부터 흐른 시간"만 더하게 하려고
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens - 1), 'ts', tostring(now))

            --    PEXPIRE 키 ms → 이 시간 동안 아무도 안 쓰면 Redis가 키를 지운다
            --    빈 통이 가득 차는 시간 = 용량 ÷ 초당 충전 (예: 50 ÷ 250 = 0.2초 = 200ms), 여유로 +1초
            --    그 시간이 지나면 어차피 "가득 찬 통"이라, 지워진 뒤 (2-3)의 "처음" 경로로 가도 결과가 같다
            --    통과할 때마다 다시 설정하므로 계속 쓰이는 통은 지워지지 않는다
            redis.call('PEXPIRE', KEYS[1], math.ceil(capacity * 1000 / rate) + 1000)

            -- 돌려주는 값 {1, 남은 토큰} → Kotlin에서 Decision.Allowed
            -- Redis가 Lua 숫자를 응답으로 바꿀 때 정수로 자르므로 floor로 미리 정수로 맞춘다
            return {1, math.floor(tokens - 1)}
            """.trimIndent(),
            List::class.java, // 반환 타입: Lua 배열 → Redis 다중 응답 → 자바 List
        ) as DefaultRedisScript<List<Long>>
    }
}
