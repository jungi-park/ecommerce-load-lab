package com.lab.ecommerce.admin.api

import com.lab.ecommerce.ratelimit.RateLimitPolicy
import com.lab.ecommerce.ratelimit.RateLimitSettings
import org.springframework.web.bind.annotation.*

/**
 * 실험 도구: 레이트리밋 규칙을 앱 재시작 없이 보고 바꾼다.
 *
 * k6의 setup()이 실험 시작 때 `PUT /lab/rate-limit`을 부른다.
 *   - RATE_LIMIT=50/250을 줬으면 → 그 규칙으로 켬
 *   - 안 줬으면 → enabled=false로 끔 (이전 실험의 규칙이 남아 다음 실험을 망치지 않게, 매번 명시적으로 맞춘다)
 * 바꿀 때마다 generation이 올라가서 통이 "가득 찬 새 통"에서 다시 시작한다.
 *
 * 직접 써 보기
 *   curl localhost:8080/lab/rate-limit
 *   curl -X PUT localhost:8080/lab/rate-limit -H 'Content-Type: application/json' \
 *        -d '{"enabled":true,"capacity":50,"refillPerSec":250}'
 *
 * ⚠️ 실습 전용. 운영이라면 관리자 인증 뒤에 두거나 설정 서버로 바꾼다 (누구나 레이트리밋을 끌 수 있으면 안 된다).
 */
@RestController
@RequestMapping("/lab/rate-limit")
class LabRateLimitController(private val settings: RateLimitSettings) {

    /** 지금 규칙과 generation 확인 */
    @GetMapping
    fun get(): RateLimitSettings.Active = settings.current

    /**
     * 규칙 교체. 본문 JSON을 RateLimitPolicy로 바꾸면서 init의 require로 검사한다.
     * 빠진 필드는 RateLimitPolicy의 기본값이 들어간다 (예: {"enabled":false}만 보내도 됨).
     */
    @PutMapping
    fun update(@RequestBody policy: RateLimitPolicy): RateLimitSettings.Active = settings.update(policy)
}
