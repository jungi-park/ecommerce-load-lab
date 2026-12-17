package com.lab.ecommerce.queue.application

import com.lab.ecommerce.queue.infra.RedisOrderQueue
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * 대기열 작업자: 스레드 1개가 계속 돌면서 줄 앞에서 묶음을 꺼내 처리한다.
 *
 * 한 바퀴
 *   ① 기다리는 사람이 있을 수 있는 상품마다 앞에서 **최대** batchSize명을 꺼낸다 (있는 만큼만, 기다리지 않음)
 *   ② DB 트랜잭션 1번으로 처리 (QueueBatchProcessor)
 *   ③ **커밋이 끝난 뒤** Redis에 결과(SUCCESS/SOLD_OUT) 기록. 재고가 0이면 품절 표시
 *   ④ 아무 상품에서도 꺼낸 게 없으면 idleSleepMs만큼 쉰다
 *
 * ## 왜 작업자가 1개인가
 * 한 상품의 재고는 어차피 한 행이다. 작업자를 늘리면 같은 행에서 다시 줄을 선다 (Phase 2의 문제로 돌아감).
 * 상품이 여러 개라면 "상품별로 작업자 1개"로 나누는 게 자연스럽다 (Kafka라면 상품 id를 파티션 키로).
 * ⚠️ 앱 서버를 여러 대 띄우면 작업자도 여러 개가 된다 → 그땐 상품별 분산 락이나 리더 선출이 필요하다.
 *
 * ## 왜 BZPOPMIN(기다리며 꺼내기)이 아니라 짧게 쉬기인가
 * 꺼내면서 번호표 정보도 같이 읽으려고 Lua로 꺼내는데, Lua 안에서는 기다리는(blocking) 명령을 쓸 수 없다.
 * 대신 줄이 비었을 때만 5ms 쉰다 → 한가할 때 최대 5ms 늦어지고, 바쁠 때는 쉬지 않고 계속 꺼낸다.
 *
 * ## 아직 못 막는 장애 (Phase 4에서 다룸)
 * - 꺼낸 뒤 커밋 전에 앱이 죽으면: ZPOPMIN으로 이미 줄에서 지워졌으니 그 사람들은 **사라진다** (영원히 WAITING).
 *   → Redis Streams의 확인 응답(XACK)이나 Kafka 오프셋 커밋처럼 "처리 끝났다고 말해야 지워지는" 구조가 필요하다.
 * - 커밋 뒤 Redis 기록 전에 죽으면: 주문은 생겼는데 사용자는 계속 WAITING을 본다.
 *   → 결과를 DB 기준으로 다시 맞추는 작업(정산)이나, 결과 조회 시 DB를 보는 방법이 필요하다.
 * - DB 오류(커넥션 부족 등)로 실패하면: 꺼낸 사람들을 **원래 순서대로** 줄에 되돌리고 잠깐 쉰다 (requeue).
 */
@Component
class QueueWorker(
    private val queue: RedisOrderQueue,
    private val processor: QueueBatchProcessor,
    private val settings: QueueSettings,
    private val registry: MeterRegistry,
) : SmartLifecycle {

    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile private var running = false
    private var thread: Thread? = null

    // ── 지표 ──────────────────────────────────────────────────────────────
    /** 묶음 1개를 처리하는 데 걸린 시간 (DB 트랜잭션 + Redis 기록) */
    private val batchTimer = Timer.builder("lab.queue.batch.duration")
        .publishPercentileHistogram().register(registry)
    /** 묶음 크기: 몰릴 때 커지고 한가할 때 1이 되는지 본다 */
    private val batchSize = DistributionSummary.builder("lab.queue.batch.size")
        .publishPercentileHistogram().register(registry)
    /** 줄 선 순간부터 결과가 확정될 때까지 (사용자가 기다린 시간. 폴링 간격은 빠져 있다) */
    private val waitTimer = Timer.builder("lab.queue.wait")
        .publishPercentileHistogram().register(registry)
    private val decidedSuccess = Counter.builder("lab.queue.decided").tag("result", "success").register(registry)
    private val decidedSoldOut = Counter.builder("lab.queue.decided").tag("result", "sold_out").register(registry)
    private val batchErrors = Counter.builder("lab.queue.batch.errors").register(registry)

    init {
        // 지금 줄에 서 있는 사람 수 (Prometheus가 수집할 때마다 Redis에 물어본다)
        Gauge.builder("lab.queue.waiting") { queue.activeProducts().sumOf { queue.waitingCount(it) }.toDouble() }
            .register(registry)
    }

    // ── 생명주기: 앱이 다 뜬 뒤 시작, 내려갈 때 멈춤 ─────────────────────────
    override fun start() {
        running = true
        thread = Thread(::loop, "queue-worker").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread?.join(2_000)
    }

    override fun isRunning() = running

    private fun loop() {
        while (running) {
            val policy = settings.current
            val worked = try {
                if (policy.paused) false else runOnce(policy.batchSize)
            } catch (e: Exception) {
                // Redis가 죽었을 때 등. 작업자 스레드가 죽으면 대기열 전체가 멈추므로 절대 밖으로 던지지 않는다
                log.warn("queue worker loop error: {}", e.toString())
                sleep(100)
                false
            }
            if (!worked) sleep(policy.idleSleepMs)
        }
    }

    /** 한 바퀴. 하나라도 처리했으면 true (그러면 쉬지 않고 바로 다음 바퀴) */
    fun runOnce(max: Int): Boolean {
        var worked = false
        for (productId in queue.activeProducts()) {
            val batch = queue.popBatch(productId, max)
            if (batch.isEmpty()) continue
            worked = true
            handle(productId, batch)
        }
        return worked
    }

    private fun handle(productId: Long, batch: List<RedisOrderQueue.QueuedTicket>) {
        val started = System.nanoTime()
        val result = try {
            processor.process(productId, batch)
        } catch (e: Exception) {
            // 커밋 안 됨 → 아무도 사지 않았다. 원래 자리로 되돌리고 DB가 숨 돌릴 시간을 준다
            batchErrors.increment()
            log.warn("queue batch failed, requeue {} tickets: {}", batch.size, e.toString())
            queue.requeue(productId, batch)
            sleep(100)
            return
        }

        // 커밋이 끝난 뒤에만 결과를 알린다 (커밋 전에 SUCCESS를 쓰면, 롤백됐을 때 거짓말이 된다)
        val now = System.currentTimeMillis()
        queue.markDecided(result.success, result.soldOut, now)
        if (result.remainingStock == 0) queue.markSoldOut(productId)

        batchTimer.record(Duration.ofNanos(System.nanoTime() - started))
        batchSize.record(batch.size.toDouble())
        decidedSuccess.increment(result.success.size.toDouble())
        decidedSoldOut.increment(result.soldOut.size.toDouble())
        batch.forEach { waitTimer.record(Duration.ofMillis(maxOf(0, now - it.enqueuedAtMs))) }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }
}
