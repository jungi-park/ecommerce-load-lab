package com.lab.ecommerce.order.api

import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.support.IntegrationTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionTemplate

/**
 * API 테스트: HTTP 요청 → 컨트롤러 → 서비스 → DB까지 한 번에 확인 (상태 코드·응답 모양).
 * MockMvc는 실제 포트를 열지 않아서 IntelliJ로 띄운 8080 앱과 충돌하지 않는다.
 */
class OrderApiTest : IntegrationTest() {

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var tx: TransactionTemplate

    @BeforeEach
    fun setUp() {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(1)
            productRepository.resetStock(1, 1)
        }
    }

    private fun order(productId: Long) = mockMvc.post("/orders") {
        contentType = MediaType.APPLICATION_JSON
        content = """{"userId": 1, "productId": $productId, "quantity": 1}"""
    }

    @Test
    fun `재고가 있으면 201과 주문 정보를 돌려준다`() {
        order(1).andExpect {
            status { isCreated() }
            jsonPath("$.productId") { value(1) }
            jsonPath("$.totalPrice") { value(39000) }
        }
    }

    @Test
    fun `재고가 없으면 409 SOLD_OUT을 돌려준다`() {
        order(1).andExpect { status { isCreated() } }   // 마지막 1개

        order(1).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SOLD_OUT") }
        }
    }

    @Test
    fun `없는 상품이면 404를 돌려준다`() {
        order(999).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    @Test
    fun `수량이 0이면 400을 돌려준다`() {
        mockMvc.post("/orders") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"userId": 1, "productId": 1, "quantity": 0}"""
        }.andExpect { status { isBadRequest() } }
    }
}
