package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.support.IntegrationTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 동시성 테스트: k6 없이 JUnit 안에서 "동시에 주문"을 재현한다.
 *
 * ⚠️ 이 클래스에 @Transactional을 붙이면 안 된다.
 *    붙이면 테스트 스레드의 트랜잭션은 다른 스레드에 전달되지 않아서(트랜잭션은 스레드에 묶임)
 *    준비 데이터가 다른 스레드에 안 보이고, 끝나고 롤백돼서 결과 확인도 못 한다.
 */
class NaiveOrderPlacerConcurrencyTest : IntegrationTest() {

    @Autowired lateinit var naiveOrderPlacer: NaiveOrderPlacer
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var tx: TransactionTemplate

    private val productId = 1L
    private val initialStock = 50
    private val requests = 200

    @BeforeEach
    fun setUp() {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(productId)
            productRepository.resetStock(productId, initialStock)
        }
    }

    @Test
    fun `대조군 - 한 명씩 차례로 주문하면 정확히 재고만큼만 팔린다`() {
        var success = 0
        repeat(requests) {
            try {
                naiveOrderPlacer.place(PlaceOrderCommand(userId = it + 1L, productId = productId, quantity = 1))
                success++
            } catch (e: SoldOutException) { /* 품절은 정상 거절 */ }
        }

        assertEquals(initialStock, success)
        assertEquals(0, currentStock())
        assertEquals(initialStock.toLong(), orderRepository.countByProductId(productId))
    }

    @Test
    fun `동시에 주문하면 재고보다 많이 팔린다 (갱신 유실 재현)`() {
        val threads = 32
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)   // 모든 스레드가 출발선에 설 때까지
        val start = CountDownLatch(1)         // "땅!" 신호
        val done = CountDownLatch(requests)
        val success = AtomicInteger()
        val soldOut = AtomicInteger()
        val errors = AtomicInteger()

        repeat(requests) { i ->
            pool.submit {
                if (i < threads) { ready.countDown() }
                start.await()                 // 다 같이 출발해야 경쟁이 생긴다
                try {
                    naiveOrderPlacer.place(PlaceOrderCommand(userId = i + 1L, productId = productId, quantity = 1))
                    success.incrementAndGet()
                } catch (e: SoldOutException) {
                    soldOut.incrementAndGet()
                } catch (e: Exception) {
                    errors.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }
        }
        ready.await()
        start.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS), "60초 안에 끝나지 않음")
        pool.shutdown()

        val sold = orderRepository.sumQuantityByProductId(productId)
        val stock = currentStock()
        println("[NAIVE] 재고 $initialStock, 성공 ${success.get()}, 품절 ${soldOut.get()}, 에러 ${errors.get()}, 남은 재고 $stock")

        assertEquals(0, errors.get())
        // 확률적인 현상이지만, 32개 스레드가 같은 행을 두고 경쟁하면 사실상 항상 재현된다.
        // Phase 2의 올바른 전략들은 이 자리에서 sold == 50, stock == 0 을 보장해야 한다.
        assertTrue(sold > initialStock, "초과 판매가 재현되지 않음: sold=$sold")
        assertTrue(stock + sold != initialStock.toLong(), "갱신 유실이 재현되지 않음: stock=$stock, sold=$sold")
    }

    private fun currentStock(): Int = productRepository.findById(productId).orElseThrow().stock
}
