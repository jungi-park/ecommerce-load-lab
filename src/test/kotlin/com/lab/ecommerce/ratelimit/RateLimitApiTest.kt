package com.lab.ecommerce.ratelimit

import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.support.IntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionTemplate

/** HTTP 입구에서 429가 나오는지, 주문 외 API는 막지 않는지 확인 */
class RateLimitApiTest : IntegrationTest() {

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var settings: RateLimitSettings
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var tx: TransactionTemplate

    @BeforeEach
    fun setUp() {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(1)
            productRepository.resetStock(1, 10)
        }
        settings.update(RateLimitPolicy(enabled = true, capacity = 1, refillPerSec = 0.5))
    }

    @AfterEach
    fun off() { settings.update(RateLimitPolicy()) }

    private fun order(userId: Long) = mockMvc.post("/orders") {
        contentType = MediaType.APPLICATION_JSON
        content = """{"userId": $userId, "productId": 1, "quantity": 1}"""
    }

    @Test
    fun `통이 비면 누가 주문하든 429와 Retry-After`() {
        order(7).andExpect { status { isCreated() } }
        order(8).andExpect { // 다른 사용자여도 같은 통을 쓰므로 거절
            status { isTooManyRequests() }
            header { string("Retry-After", "2") } // 0.5개/초 → 토큰 1개에 2초
            jsonPath("$.code") { value("RATE_LIMITED") }
        }
    }

    @Test
    fun `주문이 아닌 API는 레이트리밋 대상이 아니다`() {
        repeat(5) { mockMvc.get("/products/1").andExpect { status { isOk() } } }
    }
}
