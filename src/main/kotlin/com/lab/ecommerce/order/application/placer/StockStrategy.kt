package com.lab.ecommerce.order.application.placer

/**
 * 재고 차감 방식(전략). 같은 API에서 ?strategy= 로 바꿔 가며 비교한다.
 */
enum class StockStrategy {
    /** Phase 1: 읽고 → 자바에서 빼고 → 덮어쓰기. 초과 판매 재현용 */
    NAIVE,
    /** SELECT ... FOR UPDATE 로 줄 세우기 */
    PESSIMISTIC_LOCK,
    /** version 비교 후 실패하면 재시도 */
    OPTIMISTIC_LOCK,
    /** UPDATE ... WHERE stock >= qty 한 문장 */
    CONDITIONAL_UPDATE,
    /** Redis Lua로 먼저 재고를 차감하고, 통과한 요청만 DB에 기록 */
    REDIS_LUA,
}
