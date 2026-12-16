package com.lab.ecommerce.product.api

import com.lab.ecommerce.product.domain.Product

data class ProductResponse(val id: Long, val name: String, val price: Long, val stock: Int) {
    companion object {
        fun from(p: Product) = ProductResponse(p.id, p.name, p.price, p.stock)
    }
}
