package com.lab.ecommerce.queue

import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.queue.application.QueueBatchProcessor
import com.lab.ecommerce.queue.application.QueueSettings
import com.lab.ecommerce.queue.infra.RedisOrderQueue
import com.lab.ecommerce.queue.infra.RedisOrderQueue.EnqueueResult
import com.lab.ecommerce.queue.infra.RedisOrderQueue.QueuedTicket
import com.lab.ecommerce.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 대기열: 먼저 줄 선 사람이 사는가, 한 사람은 한 자리만 차지하는가, 묶어서 처리해도 정합성이 맞는가.
 * 순서를 확인하는 테스트는 작업자를 멈춰(paused) 줄을 먼저 다 세운 뒤 다시 돌린다.
 */
class QueueOrderTest : IntegrationTest() {

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var queue: RedisOrderQueue
    @Autowired lateinit var settings: QueueSettings
    @Autowired lateinit var processor: QueueBatchProcessor
    @Autowired lateinit var productRepository: ProductRepository
    @Autowired lateinit var orderRepository: OrderRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: TransactionTemplate

    private fun resetStock(stock: Int) {
        tx.executeWithoutResult {
            orderRepository.deleteByProductIdInBulk(1)
            productRepository.resetStock(1, stock)
        }
        queue.reset(1)
    }

    @BeforeEach
    fun setUp() = resetStock(10)

    @AfterEach
    fun tearDown() {
        settings.update(QueueSettings.Policy())
        queue.reset(1)
    }

    /**
     * 작업자 멈춤. 작업자는 바퀴를 시작할 때 설정을 읽으므로, 이미 돌고 있던 한 바퀴가 끝날 때까지 잠깐 기다린다
     * (안 기다리면 멈추기 직전 바퀴가 방금 줄 선 사람을 꺼내 갈 수 있다)
     */
    private fun pauseWorker() {
        settings.update(QueueSettings.Policy(paused = true))
        Thread.sleep(200)
    }

    private fun stock() = productRepository.findById(1).get().stock

    /** 모든 번호표가 WAITING을 벗어날 때까지 기다린다 (작업자는 별도 스레드) */
    private fun awaitDecided(ticketIds: List<Long>): Map<Long, String> {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val statuses = ticketIds.associateWith { queue.find(it)!!.status }
            if (statuses.values.none { it == RedisOrderQueue.WAITING }) return statuses
            check(System.currentTimeMillis() < deadline) { "timeout: $statuses" }
            Thread.sleep(20)
        }
    }

    private fun enqueue(userId: Long) = queue.enqueue(1, userId, 1) as EnqueueResult.Accepted

    @Test
    fun `먼저 줄 선 사람부터 산다 - 재고 3, 10명`() {
        resetStock(3)
        pauseWorker()

        val tickets = (1L..10L).map { enqueue(it) }
        assertThat(tickets.map { it.position }).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9) // 앞에 몇 명
        assertThat(queue.find(tickets[4].ticketId)!!.position).isEqualTo(4)

        settings.update(QueueSettings.Policy(batchSize = 4)) // 다시 돌림: 4명씩 묶음
        val statuses = awaitDecided(tickets.map { it.ticketId })

        assertThat(tickets.take(3).map { statuses[it.ticketId] }).containsOnly(RedisOrderQueue.SUCCESS)
        assertThat(tickets.drop(3).map { statuses[it.ticketId] }).containsOnly(RedisOrderQueue.SOLD_OUT)
        // DB에 주문이 생긴 사람도 정확히 1, 2, 3번
        val buyers = jdbc.queryForList("select user_id from orders where product_id = 1", Long::class.java)
        assertThat(buyers).containsExactlyInAnyOrder(1L, 2L, 3L)
        assertThat(stock()).isZero()
        // 재고가 0이 되면 입구에서 바로 품절
        assertThat(queue.enqueue(1, 99, 1)).isEqualTo(EnqueueResult.SoldOut)
    }

    @Test
    fun `같은 사람이 여러 번 눌러도 줄은 한 자리 - 동시 20번`() {
        pauseWorker()
        val pool = Executors.newFixedThreadPool(20)
        val results = (1..20).map { pool.submit<EnqueueResult> { queue.enqueue(1, 7, 1) } }.map { it.get() }
        pool.shutdown(); pool.awaitTermination(5, TimeUnit.SECONDS)

        assertThat(results.filterIsInstance<EnqueueResult.Accepted>()).hasSize(1)
        assertThat(results.filterIsInstance<EnqueueResult.Duplicate>()).hasSize(19)
        val ids = results.map { if (it is EnqueueResult.Accepted) it.ticketId else (it as EnqueueResult.Duplicate).ticketId }
        assertThat(ids.toSet()).hasSize(1) // 모두 같은 번호표
        assertThat(queue.waitingCount(1)).isEqualTo(1)
    }

    @Test
    fun `묶어서 처리해도 초과 판매 없음 - 재고 100, 150명, 50건씩`() {
        resetStock(100)
        pauseWorker()
        val tickets = (1L..150L).map { enqueue(it) }
        settings.update(QueueSettings.Policy(batchSize = 50))

        val statuses = awaitDecided(tickets.map { it.ticketId })

        assertThat(statuses.values.count { it == RedisOrderQueue.SUCCESS }).isEqualTo(100)
        assertThat(orderRepository.countByProductId(1)).isEqualTo(100)
        assertThat(stock()).isZero()
    }

    @Test
    fun `묶음 처리기 - 순서대로 나눠 주고 남은 사람은 품절`() {
        resetStock(2)
        val batch = (1L..4L).map { QueuedTicket(ticketId = it, userId = it, quantity = 1, enqueuedAtMs = 0) }

        val r = processor.process(1, batch)

        assertThat(r.success.map { it.userId }).containsExactly(1L, 2L)
        assertThat(r.soldOut.map { it.userId }).containsExactly(3L, 4L)
        assertThat(r.remainingStock).isZero()
        assertThat(orderRepository.countByProductId(1)).isEqualTo(2)
        assertThat(stock()).isZero()
    }

    @Test
    fun `HTTP - 202와 번호표, 조회하면 결과`() {
        val body = mockMvc.post("/queue/orders") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"userId": 5, "productId": 1, "quantity": 1}"""
        }.andExpect {
            status { isAccepted() }
            header { exists("Location") }
            jsonPath("$.status") { value("WAITING") }
        }.andReturn().response.contentAsString

        val ticketId = Regex("\"ticketId\":(\\d+)").find(body)!!.groupValues[1].toLong()
        awaitDecided(listOf(ticketId))

        mockMvc.get("/queue/tickets/$ticketId").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("SUCCESS") }
        }
        mockMvc.get("/queue/tickets/999999999").andExpect { status { isNotFound() } }
    }
}
