package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.product.domain.Product

/** 전략마다 같은 주문 생성 코드를 반복하지 않도록 */
internal fun newOrder(command: PlaceOrderCommand, product: Product) = Order(
    userId = command.userId,
    productId = product.id,
    quantity = command.quantity,
    totalPrice = product.price * command.quantity,
)
