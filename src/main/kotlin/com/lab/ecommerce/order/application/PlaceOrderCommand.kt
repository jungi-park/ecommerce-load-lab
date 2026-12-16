package com.lab.ecommerce.order.application

/** 웹 요청(PlaceOrderRequest)과 분리된 "유스케이스 입력". Kafka 컨슈머 등 다른 입구에서도 재사용 */
data class PlaceOrderCommand(val userId: Long, val productId: Long, val quantity: Int)
