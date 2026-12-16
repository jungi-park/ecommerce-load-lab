package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.common.exception.StockConflictException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.ThreadLocalRandom

/**
 * 낙관적 락: "대부분 안 부딪히겠지. 부딪히면 다시 하자".
 *
 * 한 번의 시도(= 트랜잭션 1개)
 * 1) SELECT (락 없음)  → stock=10, version=7 을 읽음
 * 2) 자바에서 재고 확인
 * 3) UPDATE ... SET stock = stock - 1, version = 8 WHERE id = ? AND version = 7
 *    → 1행: 내가 읽은 뒤로 아무도 안 바꿨다 = 성공 → INSERT orders → 커밋
 *    → 0행: 누가 먼저 바꿨다 = 충돌 → 롤백하고 잠깐 쉬었다가 1)부터 다시
 *
 * ⚠️ 재시도는 트랜잭션 "바깥"에서 해야 한다.
 *    MySQL REPEATABLE READ는 트랜잭션 안에서 처음 읽은 스냅샷을 계속 보여 주므로,
 *    같은 트랜잭션 안에서 다시 SELECT 해 봐야 옛 version이 보여 영원히 실패한다.
 *    그래서 시도마다 TransactionTemplate으로 새 트랜잭션을 연다 (@Transactional을 메서드에 붙이지 않음).
 *    덤으로, 쉬는 동안에는 DB 커넥션을 반납하고 있다.
 *
 * 잘 맞는 곳: 충돌이 드문 곳 (내 프로필 수정, 관리자 상품 수정).
 * 안 맞는 곳: 타임딜처럼 모두가 한 행을 노리는 곳 → 대부분이 충돌·재시도 → DB 왕복만 늘어남.
 */
@Component
class OptimisticLockOrderPlacer(
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
    private val tx: TransactionTemplate,                 // 시도 1번 = 트랜잭션 1개를 코드로 열기 위해 (@Transactional 대신)
    meterRegistry: MeterRegistry,                        // 재시도 횟수 지표 등록용 (생성자에서만 쓰므로 val 아님)
    @Value("\${lab.optimistic.max-attempts:10}") private val maxAttempts: Int, // 최대 시도 횟수 (설정 없으면 10)
) : OrderPlacer {

    override val strategy = StockStrategy.OPTIMISTIC_LOCK   // ?strategy=OPTIMISTIC_LOCK 요청이 여기로 온다

    /** 충돌 때문에 다시 시도한 횟수. 경합이 얼마나 심한지 보여 준다 (Grafana "낙관적 락 재시도/초") */
    private val retries = Counter.builder("lab.optimistic.retries")
        .description("낙관적 락 충돌로 재시도한 횟수")
        .register(meterRegistry)

    // 메서드에 @Transactional이 없다: 재시도 루프는 트랜잭션 "밖", 시도 한 번(tryOnce)만 트랜잭션 "안"
    override fun place(command: PlaceOrderCommand): Order {
        require(command.quantity > 0) { "quantity must be positive" }   // 0·음수 차단 (음수면 재고가 늘어남) → 400
        repeat(maxAttempts) { attempt ->                                 // attempt = 0, 1, 2 ... (0이 첫 시도)
            if (attempt > 0) {                                           // 첫 시도는 바로, 두 번째부터만
                retries.increment()                                      // 재시도 1회 기록
                backoff(attempt)                                         // 잠깐 비켜 주기 (회차가 늘수록 길게)
            }
            tryOnce(command)?.let { return it }                          // 성공(Order)이면 place() 전체 종료, null(충돌)이면 다음 회차
        }                                                                // 품절 예외는 루프를 뚫고 바로 나간다 (재시도 안 함)
        throw StockConflictException(command.productId, maxAttempts)     // 끝까지 충돌만 남 → 503 STOCK_CONFLICT
    }

    /** 새 트랜잭션으로 한 번 시도한다. 성공하면 주문, 충돌이면 null, 품절이면 예외 */
    private fun tryOnce(command: PlaceOrderCommand): Order? = tx.execute {   // BEGIN ~ COMMIT(정상) / ROLLBACK(예외)
        val product = productRepository.findById(command.productId)          // 락 없이 읽기 (새 트랜잭션이라 최신 스냅샷)
            .orElseThrow { NotFoundException("product=${command.productId}") }
        if (product.stock < command.quantity) throw SoldOutException(product.id) // 최신 스냅샷 기준 품절 → 409

        // UPDATE ... SET stock = stock - ?, version = version + 1 WHERE id = ? AND version = (내가 읽은 version)
        val updated = productRepository.decreaseStockIfVersion(product.id, command.quantity, product.version)
        if (updated == 0) null                                 // 0행 = 그새 누가 먼저 바꿈(충돌). 바꾼 게 없으니 그냥 끝냄
        else orderRepository.save(newOrder(command, product))  // 1행 = 내가 이김 → 주문 저장, 블록 끝에서 커밋
    }

    /**
     * 지수 백오프 + 지터: 10ms, 20ms, 40ms ... 최대 200ms, 그 범위 안에서 무작위.
     * 다 같이 똑같이 쉬면 다 같이 깨어나 또 다 같이 부딪힌다 → 무작위로 흩뜨린다.
     */
    private fun backoff(attempt: Int) {
        val cap = minOf(BASE_BACKOFF_MS shl (attempt - 1), MAX_BACKOFF_MS)    // 10 × 2^(회차-1), 200 넘으면 200 (shl = 비트 왼쪽 이동 = ×2)
        Thread.sleep(ThreadLocalRandom.current().nextLong(cap / 2, cap + 1)) // 상한의 절반~상한 사이 무작위로 잠 (커넥션은 반납된 상태, 스레드는 점유)
    }

    companion object {
        private const val BASE_BACKOFF_MS = 10L   // 첫 재시도 대기 상한
        private const val MAX_BACKOFF_MS = 200L   // 대기 상한의 최대치 (최악의 총 대기 ≈ 1.1초)
    }
}
