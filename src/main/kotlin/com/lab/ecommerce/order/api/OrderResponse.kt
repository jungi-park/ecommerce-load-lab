package com.lab.ecommerce.order.api

import com.lab.ecommerce.order.domain.Order

data class OrderResponse(val orderId: Long, val productId: Long, val quantity: Int, val totalPrice: Long) {
    companion object {
        fun from(o: Order) = OrderResponse(o.id, o.productId, o.quantity, o.totalPrice)
    }
}
