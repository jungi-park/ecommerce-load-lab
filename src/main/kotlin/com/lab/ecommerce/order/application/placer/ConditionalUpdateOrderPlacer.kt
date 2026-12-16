package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 조건부 UPDATE: "확인"과 "빼기"를 DB에게 한 번에 맡긴다.
 *
 * 1) SELECT (락 없음)                         ← 가격 조회 + 품절 선체크 (이미 0이면 락 줄을 안 서고 바로 409)
 * 2) UPDATE ... SET stock = stock - 1
 *    WHERE id = ? AND stock >= 1              ← 행 X락 + 최신 값으로 조건 검사 + 차감이 한 문장
 *    → 1행 바뀜: 성공 / 0행: 품절
 * 3) INSERT orders
 * 4) 커밋 → 락 해제
 *
 * 비관적 락과 차이: 락을 잡는 시점이 "읽을 때"가 아니라 "UPDATE할 때"라서 락을 쥐는 시간이 짧다.
 *                 자바에서 재고를 계산하지 않으니 덮어쓰기가 원천적으로 없다.
 * 한계: 여전히 같은 행 하나에 줄을 선다 (행 락 경합). 규칙이 복잡하면(1인 1개, 쿠폰 등) SQL 한 줄로 못 담는다.
 */
@Component
class ConditionalUpdateOrderPlacer(
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
) : OrderPlacer {

    override val strategy = StockStrategy.CONDITIONAL_UPDATE

    @Transactional
    override fun place(command: PlaceOrderCommand): Order {
        require(command.quantity > 0) { "quantity must be positive" }
        // 스냅샷 읽기 (락 없음). 가격을 얻고, 품절 선체크에도 쓴다
        val product = productRepository.findById(command.productId)
            .orElseThrow { NotFoundException("product=${command.productId}") }

        // 품절 선체크: 이미 재고가 모자라면 행 락 줄을 서지 않고 바로 409.
        // - "부족하다"는 판단은 믿어도 된다: 재고는 줄어들기만 하므로(reset 제외) 스냅샷이 부족하면 최신 값도 부족하다.
        // - "충분하다"는 판단은 믿으면 안 된다: 그 사이 팔렸을 수 있다 → 최종 판단은 아래 조건부 UPDATE가 한다.
        // - 한계: 커넥션 대기는 그대로다 (@Transactional이라 이 SELECT 전에 이미 커넥션을 잡았다). 줄이는 건 "행 락 대기"뿐.
        if (product.stock < command.quantity) throw SoldOutException(product.id)

        // 벌크 UPDATE는 영속성 컨텍스트를 거치지 않는다: product.stock은 갱신되지 않은 옛 값으로 남는다.
        // product를 수정하지 않았으니 커밋 때 덮어쓰는 UPDATE도 나가지 않는다.
        if (productRepository.decreaseStockIfEnough(product.id, command.quantity) == 0) {
            throw SoldOutException(product.id)
        }
        return orderRepository.save(newOrder(command, product))
    }
}
