package com.lab.ecommerce.common.exception

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(SoldOutException::class)
    fun soldOut(e: SoldOutException) =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ErrorResponse("SOLD_OUT", e.message))

    @ExceptionHandler(NotFoundException::class)
    fun notFound(e: NotFoundException) =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(ErrorResponse("NOT_FOUND", e.message))

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException) =
        ResponseEntity.badRequest().body(ErrorResponse("BAD_REQUEST", e.message))

    /**
     * DB 커넥션을 제때 못 받음 = "지금 너무 붐빔" → 503 + Retry-After.
     *
     * - CannotCreateTransactionException: @Transactional 시작 시 커넥션 획득 실패
     *   (HikariCP connection-timeout 초과 → SQLTransientConnectionException이 원인으로 감싸져 옴)
     * - DataAccessResourceFailureException: 트랜잭션 밖에서 커넥션을 얻다 실패하거나 DB에 닿지 않을 때
     *
     * 500(서버 버그)과 나누는 이유
     * - 클라이언트·로드밸런서가 "재시도해도 되는 실패"로 판단할 수 있다
     * - 모니터링에서 과부하(503)와 버그(500)를 다른 알림으로 받을 수 있다
     * 메시지에는 내부 예외 내용을 넣지 않는다 (커넥션 풀 이름·DB 정보 노출 방지)
     */
    @ExceptionHandler(CannotCreateTransactionException::class, DataAccessResourceFailureException::class)
    fun serviceBusy(e: Exception): ResponseEntity<ErrorResponse> {
        log.warn("DB connection unavailable: {}", e.mostSpecificMessage())
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
            .body(ErrorResponse("SERVICE_BUSY", "요청이 많아 잠시 처리할 수 없습니다. 잠시 후 다시 시도해 주세요."))
    }

    /** 낙관적 락 재시도 소진: 재고가 없는 게 아니라 경쟁에서 밀린 것 → 다시 하면 될 수 있다 → 503 */
    @ExceptionHandler(StockConflictException::class)
    fun stockConflict(e: StockConflictException): ResponseEntity<ErrorResponse> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
            .body(ErrorResponse("STOCK_CONFLICT", "주문이 몰려 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."))

    private fun Exception.mostSpecificMessage(): String? {
        var cause: Throwable = this
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return cause.message
    }

    companion object {
        /** 초 단위. 너무 짧으면 재시도가 몰려 다시 막히고, 너무 길면 사용자가 오래 기다린다 */
        const val RETRY_AFTER_SECONDS = "1"
    }
}
