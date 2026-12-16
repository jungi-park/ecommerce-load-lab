package com.lab.ecommerce.product.domain

import com.lab.ecommerce.common.exception.SoldOutException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * 단위 테스트: Spring·DB 없이 도메인 규칙만 검증한다 (수 ms).
 * 한 스레드에서는 decreaseStock()이 완벽하다는 걸 보여 준다.
 * → 문제는 규칙이 아니라 "동시에 실행될 때"라는 걸 동시성 테스트와 비교해서 보자.
 */
class ProductTest {

    @Test
    fun `재고가 충분하면 수량만큼 줄어든다`() {
        val product = Product(name = "이어폰", price = 39000, stock = 10)

        product.decreaseStock(3)

        assertEquals(7, product.stock)
    }

    @Test
    fun `재고와 같은 수량은 주문할 수 있고 재고는 0이 된다`() {
        val product = Product(name = "이어폰", price = 39000, stock = 3)

        product.decreaseStock(3)

        assertEquals(0, product.stock)
    }

    @Test
    fun `재고보다 많이 주문하면 품절 예외가 나고 재고는 그대로다`() {
        val product = Product(name = "이어폰", price = 39000, stock = 2)

        assertThrows<SoldOutException> { product.decreaseStock(3) }
        assertEquals(2, product.stock)
    }

    @Test
    fun `수량이 0 이하면 잘못된 요청이다`() {
        val product = Product(name = "이어폰", price = 39000, stock = 10)

        assertThrows<IllegalArgumentException> { product.decreaseStock(0) }
    }
}
