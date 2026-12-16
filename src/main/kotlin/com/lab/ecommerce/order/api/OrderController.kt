package com.lab.ecommerce.order.api

import com.lab.ecommerce.order.application.OrderService
import com.lab.ecommerce.order.application.placer.StockStrategy
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/orders")
class OrderController(private val orderService: OrderService) {

    /** strategy 쿼리 파라미터로 재고 차감 방식을 바꿔 같은 부하를 비교한다. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun place(
        @Valid @RequestBody request: PlaceOrderRequest,
        @RequestParam(defaultValue = "NAIVE") strategy: StockStrategy,
    ): OrderResponse = OrderResponse.from(orderService.place(request.toCommand(), strategy))
}
