package com.lab.ecommerce.queue.application

import com.lab.ecommerce.order.domain.OrderStatus
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.queue.infra.RedisOrderQueue.QueuedTicket
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 대기열에서 꺼낸 한 묶음(최대 N명)을 **DB 트랜잭션 1번**으로 처리한다.
 *
 * 🧒 계산대 1개에서 손님을 한 명씩 계산하면 손님마다 "영수증 출력(커밋)"을 기다려야 한다.
 *    장바구니 50개를 한꺼번에 계산하면 영수증은 1장만 뽑으면 된다.
 *
 * 한 묶음의 SQL (묶음 크기와 상관없이 왕복 수가 같다)
 *   SELECT ... FOR UPDATE      1번  재고 읽기 + 행 잠금
 *   INSERT orders ... (k건)    1번  JDBC 배치 (rewriteBatchedStatements로 한 문장)
 *   UPDATE product SET stock   1번  커밋 직전 dirty checking
 *   COMMIT                     1번  ← 이 환경에서 가장 비싼 부분 (fsync 2번). 이걸 k명이 나눠 낸다
 *
 * ## 왜 락을 거나? 작업자는 1개뿐인데
 * 이 행을 바꾸는 곳이 작업자만이 아니다 (동기 주문 API `/orders`, 관리자 재고 수정).
 * 읽은 재고가 커밋 전에 바뀌면 초과 판매가 된다. 묶음당 1번이라 비용은 거의 없다.
 *
 * ## 왜 JPA saveAll이 아니라 JdbcTemplate인가
 * Order의 id는 IDENTITY(AUTO_INCREMENT)라서 Hibernate는 INSERT 직후 id를 받아야 한다
 * → JDBC 배치를 꺼 버리고 1건씩 INSERT 한다. 주문 id가 당장 필요 없으니 JDBC로 직접 묶어 보낸다.
 * 대가: 엔티티 생명주기(@PrePersist 등)와 1차 캐시를 거치지 않는다. 컬럼이 바뀌면 SQL도 같이 고쳐야 한다.
 */
@Service
class QueueBatchProcessor(
    private val productRepository: ProductRepository,
    private val jdbcTemplate: JdbcTemplate,
) {
    data class BatchResult(
        val success: List<QueuedTicket>,
        val soldOut: List<QueuedTicket>,
        val remainingStock: Int,
    )

    @Transactional
    fun process(productId: Long, tickets: List<QueuedTicket>): BatchResult {
        // 상품이 없으면 아무도 살 수 없다 → 전부 품절로 돌려보낸다 (줄에 다시 넣으면 영원히 돈다)
        val product = productRepository.findByIdForUpdate(productId)
            ?: return BatchResult(emptyList(), tickets, 0)

        // ① 줄 선 순서대로 재고를 나눠 준다. tickets는 이미 번호표 순서다
        var remaining = product.stock
        val success = ArrayList<QueuedTicket>(tickets.size)
        val soldOut = ArrayList<QueuedTicket>()
        for (t in tickets) {
            if (t.quantity <= remaining) {
                remaining -= t.quantity
                success += t
            } else {
                // 남은 게 1개인데 2개를 원하면 이 사람은 못 산다.
                // 뒤 사람이 1개를 원하면 그 사람은 산다 → 수량이 섞이면 "엄격한 선착순"은 아니다 (k6는 모두 1개)
                soldOut += t
            }
        }
        if (success.isEmpty()) return BatchResult(success, soldOut, remaining)

        // ② 주문 k건을 한 번에 INSERT
        jdbcTemplate.batchUpdate(
            "INSERT INTO orders (user_id, product_id, quantity, total_price, status) VALUES (?, ?, ?, ?, ?)",
            success,
            success.size,
        ) { ps, t ->
            ps.setLong(1, t.userId)
            ps.setLong(2, productId)
            ps.setInt(3, t.quantity)
            ps.setLong(4, product.price * t.quantity)
            ps.setString(5, OrderStatus.CREATED.name)
        }

        // ③ 재고는 한 번에 뺀다 (커밋 직전 UPDATE 1번)
        product.decreaseStock(product.stock - remaining)
        return BatchResult(success, soldOut, remaining)
    }
}
