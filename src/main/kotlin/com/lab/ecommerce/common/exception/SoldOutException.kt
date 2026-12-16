package com.lab.ecommerce.common.exception

/** 재고가 모자람: 정상적인 비즈니스 거절 (장애 아님) → 409 */
class SoldOutException(productId: Long) : RuntimeException("sold out: product=$productId")
