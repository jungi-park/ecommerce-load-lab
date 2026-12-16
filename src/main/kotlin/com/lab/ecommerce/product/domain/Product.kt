package com.lab.ecommerce.product.domain

import com.lab.ecommerce.common.exception.SoldOutException
import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
@Table(name = "product")
class Product(
    @Column(nullable = false)
    var name: String,

    @Column(nullable = false)
    var price: Long,

    @Column(nullable = false)
    var stock: Int,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0

    @Column(nullable = false, updatable = false, insertable = false)
    val createdAt: LocalDateTime? = null

    /**
     * 낙관적 락용 버전. 일부러 @Version을 붙이지 않았다.
     * @Version을 붙이면 dirty checking UPDATE 전부에 "where version = ?"가 붙어서
     * Phase 1 NAIVE 전략까지 낙관적 락이 돼 버린다 (비교 기준이 사라짐).
     * 그래서 읽기 전용으로 매핑하고, OPTIMISTIC_LOCK 전략에서만 JPQL로 직접 비교한다.
     * 실무에서는 보통 @Version을 쓴다.
     */
    @Column(nullable = false, updatable = false, insertable = false)
    val version: Long = 0

    /**
     * "확인하고(check) → 바꾼다(act)".
     * 한 사람만 쓸 때는 완벽하지만, 여러 트랜잭션이 동시에 같은 stock 값을 읽으면
     * 각자 "아직 남았네!" 하고 각자 빼서 덮어쓴다 → 갱신 유실(lost update).
     */
    fun decreaseStock(quantity: Int) {
        require(quantity > 0) { "quantity must be positive" }
        if (stock < quantity) throw SoldOutException(id)
        stock -= quantity
    }
}
