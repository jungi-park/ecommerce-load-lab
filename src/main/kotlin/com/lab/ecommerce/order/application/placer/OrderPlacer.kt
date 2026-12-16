package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order

/**
 * 같은 API·같은 부하 스크립트로 전략만 바꿔 비교하기 위한 인터페이스.
 * 트랜잭션 경계는 각 구현체가 책임진다.
 */
interface OrderPlacer {
    val strategy: StockStrategy
    fun place(command: PlaceOrderCommand): Order
}
