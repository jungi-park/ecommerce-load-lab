package com.lab.ecommerce.order.api

import com.lab.ecommerce.order.application.PlaceOrderCommand
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Positive

data class PlaceOrderRequest(
    @field:Positive val userId: Long,
    @field:Positive val productId: Long,
    @field:Min(1) val quantity: Int = 1,
) {
    fun toCommand() = PlaceOrderCommand(userId, productId, quantity)
}
