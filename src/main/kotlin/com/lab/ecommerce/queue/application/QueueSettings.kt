package com.lab.ecommerce.queue.application

import org.springframework.stereotype.Component

/**
 * 대기열 작업자 설정. 앱 재시작 없이 바꿔서 같은 부하를 비교한다 (`PUT /lab/queue`).
 *
 * batchSize = 한 번에 꺼낼 **최대** 인원. 다 찰 때까지 기다리지 않는다.
 *   1  → 묶지 않음 (한 명씩 커밋) = 비교 기준
 *   50 → 몰릴 때 최대 50명이 커밋 1번을 나눠 냄
 * idleSleepMs = 줄이 비었을 때 다시 볼 때까지 쉬는 시간. 한가할 때 생기는 최대 지연이다.
 * paused      = 작업자 멈춤. 줄만 쌓이고 처리는 안 된다 (테스트에서 순서를 확인할 때, "작업자가 죽으면?" 관찰할 때)
 *
 * RateLimitSettings와 같은 방식: 바꿀 수 없는 data class를 @Volatile 참조 하나로 통째 교체한다.
 */
@Component
class QueueSettings {
    data class Policy(val batchSize: Int = 50, val idleSleepMs: Long = 5, val paused: Boolean = false) {
        init {
            require(batchSize in 1..1000) { "batchSize must be 1..1000" }
            require(idleSleepMs in 1..1000) { "idleSleepMs must be 1..1000" }
        }
    }

    @Volatile
    private var policy = Policy()

    val current: Policy get() = policy

    fun update(p: Policy): Policy = p.also { policy = it }
}
