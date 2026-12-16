package com.lab.ecommerce.order.domain

import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
@Table(name = "orders")
class Order(
    @Column(nullable = false) val userId: Long,
    @Column(nullable = false) val productId: Long,
    @Column(nullable = false) val quantity: Int,
    @Column(nullable = false) val totalPrice: Long,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: OrderStatus = OrderStatus.CREATED,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0

    @Column(nullable = false, updatable = false, insertable = false)
    val createdAt: LocalDateTime? = null
}
