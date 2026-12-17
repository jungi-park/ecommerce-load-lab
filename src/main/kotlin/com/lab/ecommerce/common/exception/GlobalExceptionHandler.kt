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

    /**
     * 레이트리밋 거절 → 429 Too Many Requests + Retry-After(토큰이 다시 찰 때까지, 초 단위 올림).
     *
     * 429인가 503인가
     * - 429 Too Many Requests: "요청이 너무 많다". 레이트리밋 거절에 가장 흔히 쓰는 코드
     * - 503 Service Unavailable: "서버가 지금 감당 못 한다". 입구 통은 서버 전체 보호용이라 503으로 주는 곳도 있다
     * 여기선 429를 쓴다. 덕분에 대시보드·k6에서 "의도한 빠른 거절(429)"과 "DB 커넥션을 못 받은 늦은 실패(503)"가
     * 다른 숫자로 나뉘어 보인다 (Phase 3 실험에서 이 둘을 비교한다).
     *
     * Retry-After를 줘야 클라이언트가 "언제 다시 해도 되는지" 안다.
     * 없으면 클라이언트는 보통 바로 다시 누르고, 그 재시도들이 다시 몰려 또 거절되는
     * "재시도 폭풍"이 생긴다. (잘 만든 클라이언트는 여기에 지터(무작위 대기)를 더해 흩어져서 다시 온다)
     */
    @ExceptionHandler(RateLimitedException::class)
    fun rateLimited(e: RateLimitedException): ResponseEntity<ErrorResponse> {
        // Retry-After는 초 단위 정수만 쓸 수 있다 → ms를 초로 "올림" (4ms → 1초, 2000ms → 2초)
        // 내림하면 "0초 후 다시"가 되어 바로 다시 와서 또 거절된다. 그래서 최소 1초.
        // (초당 250개처럼 빠르게 차는 통은 실제 대기가 몇 ms라 거의 항상 1초가 된다)
        val retryAfterSec = maxOf(1, (e.retryAfterMs + 999) / 1000)
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, retryAfterSec.toString())
            .body(ErrorResponse("RATE_LIMITED", "지금 주문이 몰리고 있습니다. ${retryAfterSec}초 후 다시 시도해 주세요."))
    }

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
