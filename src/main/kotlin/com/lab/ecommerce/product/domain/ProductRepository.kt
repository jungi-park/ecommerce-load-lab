package com.lab.ecommerce.product.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface ProductRepository : JpaRepository<Product, Long> {

    /** 실험 초기화용. version도 올려서, 진행 중이던 낙관적 락 시도가 있으면 실패하게 한다 */
    @Modifying
    @Query("update Product p set p.stock = :stock, p.version = p.version + 1 where p.id = :id")
    fun resetStock(id: Long, stock: Int): Int

    /**
     * [비관적 락] SELECT ... FOR UPDATE
     * 이 행에 X락을 걸고 읽는다. 다른 트랜잭션의 FOR UPDATE/UPDATE는 내가 커밋할 때까지 줄 서서 기다린다.
     * 락을 걸고 읽는 "현재 읽기(current read)"라서 스냅샷이 아니라 최신 커밋 값을 본다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Product p where p.id = :id")
    fun findByIdForUpdate(id: Long): Product?

    /**
     * [조건부 UPDATE] 확인과 차감을 SQL 한 문장으로.
     * UPDATE는 행에 X락을 걸고 최신 값으로 WHERE를 다시 평가한다 → "남았나?"와 "빼기"가 쪼개지지 않는다.
     * 반환값 = 바뀐 행 수. 0이면 재고 부족(또는 상품 없음).
     */
    @Modifying
    @Query("update Product p set p.stock = p.stock - :quantity where p.id = :id and p.stock >= :quantity")
    fun decreaseStockIfEnough(id: Long, quantity: Int): Int

    /**
     * [낙관적 락] 내가 읽은 version 그대로일 때만 차감 (Compare-And-Set).
     * JPA @Version을 붙이면 Hibernate가 dirty checking UPDATE에 자동으로 만들어 주는 SQL과 같은 모양이다.
     * 반환값 0 = 그 사이 누가 먼저 바꿨다 → 다시 읽고 재시도.
     */
    @Modifying
    @Query(
        "update Product p set p.stock = p.stock - :quantity, p.version = p.version + 1 " +
            "where p.id = :id and p.version = :version"
    )
    fun decreaseStockIfVersion(id: Long, quantity: Int, version: Long): Int
}
