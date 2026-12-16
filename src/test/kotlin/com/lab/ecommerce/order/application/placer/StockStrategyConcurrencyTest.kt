package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.common.exception.StockConflictException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.product.infra.RedisStockStore
import com.lab.ecommerce.support.IntegrationTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 2: NAIVE가 깨졌던 것과 "같은 조건"(32스레드, 200건, 재고 50)에서
 * 올바른 전략들은 정확히 50개만 팔고 재고 0이 되는지 확인한다.
 */
class StockStrategyConcurrencyTest : IntegrationTest() {

    @Autowired lateinit var placers: List<OrderPlacer>
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var redisStockStore: RedisStockStore
    @Autowired lateinit var tx: TransactionTemplate

    private val productId = 1L
    private val initialStock = 50
    private val requests = 200
    private val threads = 32

    @ParameterizedTest
    @EnumSource(StockStrategy::class, names = ["NAIVE"], mode = EnumSource.Mode.EXCLUDE)
    fun `동시에 주문해도 재고만큼만 팔린다`(strategy: StockStrategy) {
        reset()
        val placer = placers.single { it.strategy == strategy }
        val success = AtomicInteger()
        val soldOut = AtomicInteger()
        val conflict = AtomicInteger()
        val errors = AtomicInteger()

        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(requests)
        val began = System.nanoTime()
        repeat(requests) { i ->
            pool.submit {
                start.await()
                try {
                    placer.place(PlaceOrderCommand(userId = i + 1L, productId = productId, quantity = 1))
                    success.incrementAndGet()
                } catch (e: SoldOutException) {
                    soldOut.incrementAndGet()
                } catch (e: StockConflictException) {
                    conflict.incrementAndGet()   // 낙관적 락 재시도 소진 (재고가 남아 있어도 생길 수 있음)
                } catch (e: Exception) {
                    errors.incrementAndGet()
                    e.printStackTrace()
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS), "60초 안에 끝나지 않음")
        pool.shutdown()
        val elapsedMs = (System.nanoTime() - began) / 1_000_000

        val sold = orderRepository.sumQuantityByProductId(productId)
        val stock = productRepository.findById(productId).orElseThrow().stock
        println("[$strategy] ${elapsedMs}ms 성공 ${success.get()}, 품절 ${soldOut.get()}, 충돌포기 ${conflict.get()}, 에러 ${errors.get()}, 남은 재고 $stock, redis ${redisStockStore.get(productId)}")

        assertEquals(0, errors.get())
        // 핵심 1: 초과 판매 없음
        assertTrue(sold <= initialStock, "초과 판매: sold=$sold")
        // 핵심 2: 갱신 유실 없음 (판 만큼 정확히 줄었다)
        assertEquals(initialStock.toLong(), stock + sold)
        assertEquals(success.get().toLong(), sold)

        if (strategy == StockStrategy.OPTIMISTIC_LOCK) {
            // 낙관적 락은 정합성은 지키지만, 재시도를 다 쓰고 포기한 요청 때문에 재고가 남을 수 있다
            assertEquals(requests, success.get() + soldOut.get() + conflict.get())
        } else {
            assertEquals(initialStock, success.get())
            assertEquals(0, stock)
        }
        if (strategy == StockStrategy.REDIS_LUA) assertEquals(stock, redisStockStore.get(productId))
    }

    private fun reset() {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(productId)
            productRepository.resetStock(productId, initialStock)
        }
        redisStockStore.set(productId, initialStock)
    }
}
