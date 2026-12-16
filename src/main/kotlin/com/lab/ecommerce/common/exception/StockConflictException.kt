package com.lab.ecommerce.common.exception

/**
 * 낙관적 락 재시도를 다 쓰고도 계속 남에게 밀림 = "지금 너무 붐빔".
 * 재고가 없는 게 아니라(409) 경쟁에서 진 것이므로, 나중에 다시 하면 성공할 수 있다 → 503
 */
class StockConflictException(productId: Long, attempts: Int) :
    RuntimeException("stock update conflict: product=$productId, attempts=$attempts")
