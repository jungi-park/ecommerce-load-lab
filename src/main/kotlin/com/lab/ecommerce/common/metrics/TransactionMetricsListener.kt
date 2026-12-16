package com.lab.ecommerce.common.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener

/**
 * 진짜 "TPS"(DB 트랜잭션 수)를 세는 지표: lab_db_transactions_total{result=...}
 *
 * HTTP 요청 수(RPS)와 일부러 따로 센다. 둘은 같지 않다.
 * - 요청 1번에 트랜잭션 여러 번 (예: 주문 저장 + 결제 기록을 따로 커밋)
 * - 요청 1번에 트랜잭션 0번 (예: Phase 2 Redis 재고 차감, Phase 6 캐시 적중, 400 검증 실패)
 * - 트랜잭션 시작 자체 실패 (커넥션 타임아웃 → 503)
 *
 * Spring Boot 3.2+는 TransactionExecutionListener 빈을 자동으로 트랜잭션 매니저에 붙인다.
 * 새로 시작한 트랜잭션만 호출된다 (이미 있는 트랜잭션에 참여한 @Transactional은 세지 않음).
 */
@Component
class TransactionMetricsListener(meterRegistry: MeterRegistry) : TransactionExecutionListener {

    private fun counter(registry: MeterRegistry, result: String) =
        Counter.builder("lab.db.transactions")
            .description("새로 시작된 DB 트랜잭션의 결과")
            .tag("result", result)
            .register(registry)

    // 0으로 미리 등록: increase()/rate()가 정확하도록 (OrderService와 같은 이유)
    private val committed = counter(meterRegistry, "commit")
    private val rolledBack = counter(meterRegistry, "rollback")
    private val beginFailed = counter(meterRegistry, "begin_failed")

    override fun afterBegin(transaction: TransactionExecution, beginFailure: Throwable?) {
        if (beginFailure != null) beginFailed.increment()   // 커넥션을 못 받아 시작도 못 함
    }

    override fun afterCommit(transaction: TransactionExecution, commitFailure: Throwable?) {
        if (commitFailure == null) committed.increment() else rolledBack.increment()
    }

    override fun afterRollback(transaction: TransactionExecution, rollbackFailure: Throwable?) {
        rolledBack.increment()   // 품절 예외 등으로 롤백
    }
}
