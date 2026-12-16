package com.lab.ecommerce.order.application

import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.common.exception.StockConflictException
import com.lab.ecommerce.order.application.placer.OrderPlacer
import com.lab.ecommerce.order.application.placer.StockStrategy
import com.lab.ecommerce.order.domain.Order
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.CannotCreateTransactionException

/**
 * 전략 선택 + 비즈니스 지표(lab_orders_total) 기록.
 * 트랜잭션은 각 OrderPlacer 안에서 시작한다 (여기에 @Transactional을 걸면
 * 지표 기록·예외 분류까지 트랜잭션에 묶여서 커넥션을 더 오래 잡는다).
 */
@Service
class OrderService(
    placers: List<OrderPlacer>,
    private val meterRegistry: MeterRegistry,
) {
    private val placerByStrategy = placers.associateBy { it.strategy }

    /**
     * 카운터를 앱 시작 시점에 0으로 미리 등록한다.
     *
     * 처음 쓰일 때 등록하면, 예를 들어 "sold_out"은 부하 도중 처음 생겨서 Prometheus가 처음 본 값이
     * 이미 1,000 같은 큰 수가 된다. increase()/rate()는 "처음 본 값"을 0에서 늘어난 것으로 계산하지
     * 않으므로 그만큼 증가량이 빠진다 (대시보드에서 409가 0 req/s로 보였던 원인).
     * 0부터 시작하게 해 두면 증가량을 정확히 계산할 수 있다.
     */
    private val counters: Map<Pair<StockStrategy, String>, Counter> =
        StockStrategy.entries.flatMap { strategy ->
            RESULTS.map { result ->
                (strategy to result) to Counter.builder("lab.orders")
                    .description("주문 결과 (전략별)")
                    .tag("strategy", strategy.name)
                    .tag("result", result)
                    .register(meterRegistry)
            }
        }.toMap()

    fun place(command: PlaceOrderCommand, strategy: StockStrategy): Order {
        val placer = placerByStrategy[strategy]
            ?: throw IllegalArgumentException("unsupported strategy: $strategy")
        try {
            return placer.place(command).also { count(strategy, "success") }
        } catch (e: SoldOutException) {
            count(strategy, "sold_out")
            throw e
        } catch (e: StockConflictException) {
            count(strategy, "conflict")      // 낙관적 락 재시도 소진 (503)
            throw e
        } catch (e: CannotCreateTransactionException) {
            count(strategy, "unavailable")   // 과부하: 커넥션을 못 받음 (503)
            throw e
        } catch (e: DataAccessResourceFailureException) {
            count(strategy, "unavailable")
            throw e
        } catch (e: Exception) {
            count(strategy, "error")
            throw e
        }
    }

    private fun count(strategy: StockStrategy, result: String) =
        counters.getValue(strategy to result).increment()

    companion object {
        private val RESULTS = listOf("success", "sold_out", "conflict", "unavailable", "error")
    }
}
