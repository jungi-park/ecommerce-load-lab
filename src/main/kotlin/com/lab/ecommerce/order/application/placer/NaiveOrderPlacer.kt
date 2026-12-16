package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Phase 1: 일부러 "평범하게" 짠 코드.
 *
 * 1) SELECT * FROM product WHERE id = ?          ← 락 없음. MySQL 기본(REPEATABLE READ)은 스냅샷을 읽는다
 * 2) if (stock < qty) 품절                          ← 자바 메모리에서 판단
 * 3) stock = stock - qty                            ← 자바 메모리에서 계산
 * 4) INSERT INTO orders ...
 * 5) 커밋 시 UPDATE product SET stock = <계산한 값>  ← "빼기"가 아니라 "덮어쓰기"
 *
 * 두 트랜잭션이 1)에서 둘 다 stock=10을 읽으면 둘 다 9로 덮어쓴다.
 * 주문은 2건인데 재고는 1만 줄어든다. 이걸 부하로 재현하는 게 Phase 1의 목표.
 */
@Component
class NaiveOrderPlacer(
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
) : OrderPlacer {

    override val strategy = StockStrategy.NAIVE

    @Transactional
    override fun place(command: PlaceOrderCommand): Order {
        val product = productRepository.findById(command.productId)
            .orElseThrow { NotFoundException("product=${command.productId}") }

        product.decreaseStock(command.quantity) // dirty checking → 커밋 때 UPDATE

        return orderRepository.save(newOrder(command, product))
    }
}
