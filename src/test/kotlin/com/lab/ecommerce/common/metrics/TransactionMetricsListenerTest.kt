package com.lab.ecommerce.common.metrics

import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.application.placer.NaiveOrderPlacer
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals

/** 주문 성공 = 커밋 1, 품절 = 롤백 1 로 세는지 확인 */
class TransactionMetricsListenerTest : IntegrationTest() {

    @Autowired lateinit var meterRegistry: MeterRegistry
    @Autowired lateinit var naiveOrderPlacer: NaiveOrderPlacer
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var tx: TransactionTemplate

    private fun count(result: String) =
        meterRegistry.get("lab.db.transactions").tag("result", result).counter().count()

    @Test
    fun `성공한 주문은 커밋으로, 품절은 롤백으로 센다`() {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(1)
            productRepository.resetStock(1, 1)
        }
        val commitBefore = count("commit")
        val rollbackBefore = count("rollback")

        naiveOrderPlacer.place(PlaceOrderCommand(userId = 1, productId = 1, quantity = 1))       // 성공
        assertThrows<SoldOutException> {
            naiveOrderPlacer.place(PlaceOrderCommand(userId = 2, productId = 1, quantity = 1))   // 품절
        }

        assertEquals(1.0, count("commit") - commitBefore)
        assertEquals(1.0, count("rollback") - rollbackBefore)
    }
}
