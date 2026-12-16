package com.lab.ecommerce.product.api

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.product.domain.ProductRepository
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/products")
class ProductController(private val productRepository: ProductRepository) {

    /** Phase 6에서 캐시를 붙이기 전, "DB 직행" 기준선 */
    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    fun get(@PathVariable id: Long): ProductResponse =
        productRepository.findById(id)
            .map(ProductResponse::from)
            .orElseThrow { NotFoundException("product=$id") }
}
