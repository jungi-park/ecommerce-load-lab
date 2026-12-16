package com.lab.ecommerce.common.exception

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.sql.SQLTransientConnectionException

/**
 * 커넥션 풀 고갈을 실제로 만들지 않고, 그때 던져지는 예외를 직접 던지는 가짜 컨트롤러로
 * "예외 → HTTP 응답" 변환만 검증한다. Spring 컨텍스트·DB 없이 돈다 (standaloneSetup).
 */
class GlobalExceptionHandlerTest {

    @RestController
    class FakeController {
        @GetMapping("/busy")
        fun busy(): Nothing = throw CannotCreateTransactionException(
            "Could not open JPA EntityManager for transaction",
            SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 3000ms"),
        )

        @GetMapping("/bug")
        fun bug(): Nothing = throw IllegalStateException("unexpected")
    }

    private val mockMvc = MockMvcBuilders.standaloneSetup(FakeController())
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    @Test
    fun `커넥션을 못 받으면 503과 Retry-After를 돌려주고 내부 정보는 숨긴다`() {
        mockMvc.get("/busy").andExpect {
            status { isServiceUnavailable() }
            header { string("Retry-After", "1") }
            jsonPath("$.code") { value("SERVICE_BUSY") }
            content { string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("HikariPool"))) }
        }
    }
}
