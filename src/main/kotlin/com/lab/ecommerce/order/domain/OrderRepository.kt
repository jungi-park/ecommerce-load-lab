package com.lab.ecommerce.order.domain

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface OrderRepository : JpaRepository<Order, Long> {

    fun countByProductId(productId: Long): Long

    @Query("select coalesce(sum(o.quantity), 0) from Order o where o.productId = :productId")
    fun sumQuantityByProductId(productId: Long): Long

    @Modifying
    @Query("delete from Order o where o.productId = :productId")
    fun deleteByProductIdInBulk(productId: Long): Int
}
