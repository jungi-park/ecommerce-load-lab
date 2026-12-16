package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 비관적 락: "어차피 부딪힐 거니까 처음부터 줄 세우자".
 *
 * 1) SELECT ... FOR UPDATE   ← 행 X락. 뒤에 온 트랜잭션은 여기서 대기
 * 2) 자바에서 재고 확인·차감  ← 락을 쥔 사람만 하니 안전 (NAIVE와 같은 코드!)
 * 3) INSERT orders
 * 4) 커밋 → 락 해제 → 다음 사람
 *
 * 비용: 락을 쥔 채로 2)~3)과 커밋까지 기다린다. 그동안 대기자들은 DB 커넥션을 쥔 채 서 있다.
 *      커넥션 풀이 10개면 1명이 일하고 9명은 커넥션을 쥐고 기다리는 셈 → 처리량은 1줄짜리.
 *      대기가 innodb_lock_wait_timeout(5초)을 넘으면 락 타임아웃 예외.
 */
@Component
class PessimisticLockOrderPlacer(
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
) : OrderPlacer {

    override val strategy = StockStrategy.PESSIMISTIC_LOCK

    @Transactional
    override fun place(command: PlaceOrderCommand): Order {
        val product = productRepository.findByIdForUpdate(command.productId)
            ?: throw NotFoundException("product=${command.productId}")

        product.decreaseStock(command.quantity) // 락을 쥐고 있으니 dirty checking 덮어쓰기도 안전

        return orderRepository.save(newOrder(command, product))
    }
}
