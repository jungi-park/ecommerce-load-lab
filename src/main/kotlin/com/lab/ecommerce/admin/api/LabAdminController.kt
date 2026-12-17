package com.lab.ecommerce.admin.api

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.product.infra.RedisStockStore
import com.lab.ecommerce.queue.infra.RedisOrderQueue
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*

/**
 * 실험 도구: 부하 테스트 전 초기화 / 후 정합성 검사.
 * (실습 전용 API. 운영 코드라면 인증 뒤에 두거나 아예 두지 않는다.)
 */
@RestController
@RequestMapping("/lab")
class LabAdminController(
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
    private val redisStockStore: RedisStockStore,
    private val orderQueue: RedisOrderQueue,
) {
    @PostMapping("/products/{id}/reset")
    @Transactional
    fun reset(@PathVariable id: Long, @RequestParam stock: Int): Map<String, Any> {
        val deleted = orderRepository.deleteByProductIdInBulk(id)
        if (productRepository.resetStock(id, stock) == 0) throw NotFoundException("product=$id")
        redisStockStore.set(id, stock) // REDIS_LUA 전략용 사본도 같이 맞춘다
        orderQueue.reset(id)            // 대기열: 줄·중복 표시·품절 표시를 비운다
        return mapOf("productId" to id, "stock" to stock, "deletedOrders" to deleted)
    }

    @GetMapping("/products/{id}/report")
    @Transactional(readOnly = true)
    fun report(@PathVariable id: Long, @RequestParam initialStock: Int): ConsistencyReport {
        val product = productRepository.findById(id).orElseThrow { NotFoundException("product=$id") }
        val sold = orderRepository.sumQuantityByProductId(id)
        val expectedStock = initialStock - sold
        return ConsistencyReport(
            productId = id,
            initialStock = initialStock,
            currentStock = product.stock,
            redisStock = redisStockStore.get(id),
            orderCount = orderRepository.countByProductId(id),
            soldQuantity = sold,
            oversold = maxOf(0, sold - initialStock),
            lostUpdates = product.stock - expectedStock,
            consistent = product.stock.toLong() == expectedStock && sold <= initialStock,
        )
    }
}
