package com.lab.ecommerce.ratelimit

/**
 * 레이트리밋 규칙 = 토큰 버킷("입구 통") 하나의 크기와 채워지는 속도.
 *
 * 🧒 놀이공원 입구에 사탕 통이 하나 있다. 들어가려면 사탕 1개를 낸다 (주문 1번 = 사탕 1개).
 *    - capacity     : 통에 최대로 들어가는 사탕 수 = "한순간에 몰려도 받아 주는 양"(버스트)
 *    - refillPerSec : 1초마다 새로 채워지는 사탕 수 = "1초에 들여보내는 평균 인원"
 *    사탕이 없으면 "지금은 꽉 찼어요, 잠깐 뒤에 오세요"(429).
 *
 * 숫자 고르는 법
 * - refillPerSec : 부하 테스트로 잰 "서버가 버티는 처리량"을 기준으로 정한다.
 *                  Phase 2에서 비관적 락은 약 270 req/s → 그보다 조금 낮은 250 같은 값.
 *                  너무 낮으면 서버는 한가한데 손님을 돌려보내고, 너무 높으면 입구를 통과한 요청이 DB에서 다시 밀린다.
 * - capacity     : 한순간에 DB로 몰려도 되는 양. 크게 잡을수록 순간 폭주를 더 받아 주지만 그만큼 DB가 순간적으로 붐빈다.
 *
 * k6에서는 RATE_LIMIT=50/250 처럼 "용량/초당충전"으로 넘기고,
 * k6 setup()이 JSON으로 바꿔 `PUT /lab/rate-limit`에 보낸다 (Jackson이 이 클래스로 변환).
 */
data class RateLimitPolicy(
    /** false면 레이트리밋을 끈다 (Redis에 가지도 않음). 기본값: 꺼짐 → Phase 2 실험에 영향 없게 */
    val enabled: Boolean = false,
    /** 통 용량 */
    val capacity: Int = 50,
    /** 초당 충전량 = 주문 API 전체가 1초에 받아 줄 요청 수 */
    val refillPerSec: Double = 250.0,
) {
    /**
     * 잘못된 규칙은 만들어지지 않게 막는다 (객체가 생길 때 검사).
     * 충전 속도가 0이면 Lua에서 "기다릴 시간 = (1 - 토큰) / 0" → 0으로 나누기가 된다.
     * require가 실패하면 IllegalArgumentException → JSON 변환 단계에서 실패해 400 응답.
     */
    init {
        require(capacity > 0) { "capacity는 1 이상" }
        require(refillPerSec > 0) { "refillPerSec는 0보다 커야 함" }
    }
}
