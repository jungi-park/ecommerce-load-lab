package com.lab.ecommerce.ratelimit

import org.springframework.stereotype.Component

/**
 * 지금 적용 중인 레이트리밋 규칙을 들고 있는 곳 (앱 메모리, 싱글턴 빈).
 *
 * ## 누가 읽고 누가 쓰나
 *   - 읽기: TokenBucketRateLimiter가 **요청마다** current를 읽는다 (초당 수천 번, Tomcat 스레드 여러 개가 동시에)
 *   - 쓰기: k6가 실험을 시작할 때 `PUT /lab/rate-limit` → LabRateLimitController → update() (가끔)
 *   그래서 앱 재시작 없이 실험마다 규칙을 바꿀 수 있다.
 *
 * ## generation (세대 번호)
 * Redis 키 이름에 들어간다: `rl:{generation}:orders`.
 * 규칙을 바꾸면 이전 실험에서 남은 토큰 수를 지워야 공정하다. 그런데 Redis에서 옛 키를 찾아 지우려면
 * KEYS(전체 키를 훑는 동안 Redis가 멈춤)나 SCAN(여러 번 왕복)이 필요하다.
 * 대신 generation을 바꿔 **키 이름 자체를 바꾸면** 새 이름의 키는 없으니 "가득 찬 새 통"에서 시작한다.
 * 옛 키는 아무도 안 쓰니 TTL이 지나면 Redis가 알아서 지운다.
 * (실무에서도 캐시를 한꺼번에 무효화할 때 "키에 버전 번호를 넣고 버전을 올리는" 방식을 많이 쓴다)
 *
 * ## 멀티 스레드 안전 (@Volatile + @Synchronized + 불변 객체)
 *   - Active는 val만 있는 data class(불변) → 만들어진 뒤 안에서 바뀌지 않는다
 *   - 바꿀 때는 Active 객체를 **통째로** 새로 만들어 갈아 끼운다
 *   - @Volatile: 갈아 끼운 새 객체가 다른 스레드에 **바로** 보이게 한다 (CPU 캐시의 옛 값을 보지 않게)
 *   - @Synchronized: update()에 동시에 두 스레드가 들어와 같은 generation을 만드는 일을 막는다
 *   읽기에는 락이 없어서 요청마다 줄을 서지 않는다 (자주 읽고 드물게 쓰는 값의 흔한 패턴).
 *
 * ⚠️ 앱 메모리라서 **서버 1대 안에서만** 통한다. 서버가 여러 대면 서버마다 규칙이 다를 수 있으므로
 *    실무라면 설정 서버나 Redis에 두고 공유한다. (실험용이라 단순하게 둠)
 */
@Component
class RateLimitSettings {

    /**
     * 규칙 + 세대 번호를 한 묶음으로.
     * 따로 두 변수로 두면, 쓰는 쪽이 policy만 바꾸고 generation은 아직 못 바꾼 순간에
     * 읽는 쪽이 "새 규칙 + 옛 generation(=옛 통)"을 보게 된다. 한 객체면 옛 묶음 아니면 새 묶음 둘 중 하나만 보인다.
     */
    data class Active(val policy: RateLimitPolicy, val generation: Long)

    /** 처음엔 기본 규칙(꺼짐). generation은 현재 시각 → 앱을 재시작해도 이전 실행의 키와 겹치지 않는다 */
    @Volatile
    private var active = Active(RateLimitPolicy(), System.currentTimeMillis())

    // @Component 클래스는 kotlin-spring 플러그인이 open으로 만들어서 "private set"을 쓸 수 없다 → 읽기 전용 getter로 노출
    val current: Active get() = active

    /**
     * 규칙을 바꾸고 새 generation을 매긴다.
     * maxOf(현재 시각, 이전 + 1): 같은 ms 안에 두 번 바꿔도 번호가 반드시 커지게 (같은 번호 = 옛 통을 재사용하는 버그)
     */
    @Synchronized
    fun update(policy: RateLimitPolicy): Active =
        Active(policy, maxOf(System.currentTimeMillis(), active.generation + 1)).also { active = it }
}
