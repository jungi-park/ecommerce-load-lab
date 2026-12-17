package com.lab.ecommerce.ratelimit

import com.lab.ecommerce.ratelimit.TokenBucketRateLimiter.Decision
import com.lab.ecommerce.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 진짜 Redis(Testcontainers)에 Lua 스크립트를 돌려 토큰 버킷 규칙을 확인한다 */
class TokenBucketRateLimiterTest : IntegrationTest() {

    @Autowired lateinit var limiter: TokenBucketRateLimiter
    @Autowired lateinit var settings: RateLimitSettings

    @AfterEach
    fun off() { settings.update(RateLimitPolicy()) } // 다른 테스트에 영향 없게 끈다

    private fun policy(capacity: Int, refillPerSec: Double) =
        settings.update(RateLimitPolicy(enabled = true, capacity = capacity, refillPerSec = refillPerSec))

    @Test
    fun `꺼져 있으면 항상 통과`() {
        repeat(100) { assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed) }
    }

    @Test
    fun `용량만큼 통과하고 그다음은 거절 + 기다릴 시간`() {
        policy(capacity = 3, refillPerSec = 1.0)
        repeat(3) { assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed) }

        val rejected = limiter.tryAcquire()
        assertThat(rejected).isInstanceOf(Decision.Rejected::class.java)
        assertThat((rejected as Decision.Rejected).retryAfterMs).isBetween(1, 1000) // 1초에 1개 차니까 1초 안에는 생긴다
    }

    @Test
    fun `시간이 지나면 토큰이 다시 찬다`() {
        policy(capacity = 1, refillPerSec = 20.0) // 50ms마다 1개
        assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed)
        assertThat(limiter.tryAcquire()).isInstanceOf(Decision.Rejected::class.java)
        Thread.sleep(120)
        assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed)
    }

    @Test
    fun `규칙을 바꾸면 새 통에서 다시 시작한다 (generation)`() {
        policy(capacity = 1, refillPerSec = 0.1)
        assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed)
        assertThat(limiter.tryAcquire()).isInstanceOf(Decision.Rejected::class.java)

        policy(capacity = 1, refillPerSec = 0.1) // 같은 규칙이라도 다시 설정하면 가득 찬 새 통
        assertThat(limiter.tryAcquire()).isEqualTo(Decision.Allowed)
    }

    @Test
    fun `50스레드가 동시에 눌러도 정확히 용량만큼만 통과 (Lua 원자성)`() {
        policy(capacity = 10, refillPerSec = 0.001)
        val pool = Executors.newFixedThreadPool(50)
        val start = CountDownLatch(1)
        val done = CountDownLatch(50)
        val allowed = AtomicInteger()
        repeat(50) {
            pool.submit {
                start.await()
                if (limiter.tryAcquire() == Decision.Allowed) allowed.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        done.await()
        pool.shutdown()
        assertThat(allowed.get()).isEqualTo(10)
    }
}
