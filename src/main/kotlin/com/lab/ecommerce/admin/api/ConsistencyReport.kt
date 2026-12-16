package com.lab.ecommerce.admin.api

/** 부하 테스트 후 정합성 검사 결과 */
data class ConsistencyReport(
    val productId: Long,
    val initialStock: Int,
    val currentStock: Int,
    /** Redis에 둔 재고 사본 (REDIS_LUA 전략). DB 재고와 같아야 정상 */
    val redisStock: Int?,
    val orderCount: Long,
    val soldQuantity: Long,
    /** 재고보다 더 판 수량 (초과 판매) */
    val oversold: Long,
    /** 주문은 들어갔는데 재고에서 안 빠진 수량 (갱신 유실) */
    val lostUpdates: Long,
    val consistent: Boolean,
)
