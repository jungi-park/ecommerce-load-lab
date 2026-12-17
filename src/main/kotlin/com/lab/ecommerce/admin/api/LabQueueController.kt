package com.lab.ecommerce.admin.api

import com.lab.ecommerce.queue.application.QueueSettings
import org.springframework.web.bind.annotation.*

/**
 * 실험 도구: 대기열 작업자 설정을 앱 재시작 없이 보고 바꾼다.
 *
 *   curl localhost:8080/lab/queue
 *   curl -X PUT localhost:8080/lab/queue -H 'Content-Type: application/json' -d '{"batchSize":1}'
 *
 * k6 setup()이 실험마다 BATCH 값으로 맞춘다 (BATCH=1 → 묶지 않음, BATCH=50 → 최대 50건 묶음).
 * ⚠️ 실습 전용. 운영이라면 관리자 인증 뒤에 둔다.
 */
@RestController
@RequestMapping("/lab/queue")
class LabQueueController(private val settings: QueueSettings) {

    @GetMapping
    fun get(): QueueSettings.Policy = settings.current

    /** 빠진 필드는 기본값 (batchSize 50, idleSleepMs 5, paused false) */
    @PutMapping
    fun update(@RequestBody policy: QueueSettings.Policy): QueueSettings.Policy = settings.update(policy)
}
