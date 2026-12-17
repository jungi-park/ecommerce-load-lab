package com.lab.ecommerce.queue.api

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.order.api.PlaceOrderRequest
import com.lab.ecommerce.queue.infra.RedisOrderQueue
import com.lab.ecommerce.queue.infra.RedisOrderQueue.EnqueueResult
import io.micrometer.core.instrument.MeterRegistry
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * 대기열 주문 API. 동기 주문(`POST /orders`)과 달리 **DB를 전혀 건드리지 않는다** (Redis만, 수 ms).
 *
 *   POST /queue/orders            줄 서기 → 202 Accepted + 번호표 (결과는 아직 모름)
 *   GET  /queue/tickets/{id}      결과 확인 → WAITING(앞에 몇 명) / SUCCESS / SOLD_OUT
 *
 * 🧒 맛집 앞 대기표 기계. 번호표를 뽑으면 바로 손에 쥐고(202), 순서가 되면 전광판(조회)에 결과가 뜬다.
 *
 * ## 202 Accepted
 * "요청은 받았고, 처리는 나중에" 라는 뜻의 표준 상태 코드. 201(만들었다)과 달리 주문이 생겼다는 약속이 아니다.
 * Location 헤더로 결과를 확인할 주소를 알려 준다.
 *
 * ## 같은 사람이 또 누르면
 * 새 번호표를 주지 않고 **원래 번호표**를 돌려준다 (200). 연타해도 줄은 한 자리 = 멱등.
 */
@RestController
class QueueController(
    private val queue: RedisOrderQueue,
    registry: MeterRegistry,
) {
    private val accepted = registry.counter("lab.queue.enqueue", "result", "accepted")
    private val duplicate = registry.counter("lab.queue.enqueue", "result", "duplicate")
    private val soldOut = registry.counter("lab.queue.enqueue", "result", "sold_out")

    data class TicketResponse(val ticketId: Long, val status: String, val position: Long?)

    @PostMapping("/queue/orders")
    fun enqueue(@Valid @RequestBody request: PlaceOrderRequest): ResponseEntity<TicketResponse> =
        when (val r = queue.enqueue(request.productId, request.userId, request.quantity)) {
            is EnqueueResult.Accepted -> {
                accepted.increment()
                ResponseEntity.status(HttpStatus.ACCEPTED)
                    .header("Location", "/queue/tickets/${r.ticketId}")
                    .body(TicketResponse(r.ticketId, RedisOrderQueue.WAITING, r.position))
            }
            is EnqueueResult.Duplicate -> {
                duplicate.increment()
                // 이미 처리된 번호표일 수도 있으니 지금 상태를 다시 읽어서 돌려준다
                val view = queue.find(r.ticketId)
                ResponseEntity.ok()
                    .header("Location", "/queue/tickets/${r.ticketId}")
                    .body(TicketResponse(r.ticketId, view?.status ?: RedisOrderQueue.WAITING, r.position))
            }
            EnqueueResult.SoldOut -> {
                soldOut.increment()
                throw SoldOutException(request.productId) // 409, 동기 주문과 같은 응답
            }
        }

    @GetMapping("/queue/tickets/{ticketId}")
    fun ticket(@PathVariable ticketId: Long): TicketResponse {
        val v = queue.find(ticketId) ?: throw NotFoundException("ticket=$ticketId")
        return TicketResponse(v.ticketId, v.status, v.position)
    }
}
