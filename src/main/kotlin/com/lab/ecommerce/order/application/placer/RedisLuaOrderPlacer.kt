package com.lab.ecommerce.order.application.placer

import com.lab.ecommerce.common.exception.NotFoundException
import com.lab.ecommerce.common.exception.SoldOutException
import com.lab.ecommerce.order.application.PlaceOrderCommand
import com.lab.ecommerce.order.domain.Order
import com.lab.ecommerce.order.domain.OrderRepository
import com.lab.ecommerce.product.domain.ProductRepository
import com.lab.ecommerce.product.infra.RedisStockStore
import com.lab.ecommerce.product.infra.RedisStockStore.Result
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * Redis Lua 전략: "문 앞에서 번호표를 나눠 주고, 번호표 받은 사람만 안으로(DB)".
 *
 * 🧒 사탕 100개에 아이 3,000명이 몰려옴.
 *    문 앞 담당자(Redis)가 번호표 100장만 나눠 준다. 번호표를 받은 100명만 교실(DB)에 들어가 이름을 적는다.
 *    나머지 2,900명은 문 앞에서 "다 떨어졌어요" 하고 바로 돌아간다. 교실은 붐비지 않는다.
 *
 * ## 전체 흐름
 * ```
 * ① require(quantity > 0)     값 검사                         ~0ms     DB X, Redis X
 * ② reserveInRedis()          Redis Lua로 재고 확인 + 차감     ~0.1ms   DB X   ← 품절 요청은 여기서 409로 끝
 * ③ tx.execute { saveToDb }   DB 트랜잭션: 재고 차감 + 주문 저장  수 ms~   DB O   ← 번호표 받은 소수만
 * ④ 실패하면 catch            Redis 재고 되돌리기 (보상)
 * ```
 * "싼 검사부터, 비싼 자원(DB 커넥션)은 마지막에" 쓰는 순서가 이 전략의 핵심이다.
 *
 * ## 다른 전략과 비교
 * - 비관적 락 / 조건부 UPDATE: 3,000명 전부가 DB 커넥션을 잡고 같은 행 앞에 줄을 선다. 품절 확인도 DB가 한다.
 * - Redis Lua: DB까지 오는 건 성공할 100명뿐. 품절 확인은 Redis(메모리, 싱글 스레드, 원자적)가 한다.
 *   → Grafana "RPS vs TPS"에서 TPS(DB 트랜잭션)가 RPS(요청)보다 훨씬 낮게 나와야 한다.
 *
 * ## 대가: 재고가 두 군데(Redis, DB)에 있다
 * 두 저장소를 한 트랜잭션으로 묶을 수 없다 (Redis는 DB 트랜잭션에 참여하지 못함). 그래서 어긋날 수 있다.
 * - ② 성공 후 ③ 전에 앱이 죽으면: Redis만 줄고 주문은 없다 → 재고가 "덜" 팔림 (판매 기회 손실)
 *   초과 판매보다는 안전한 방향으로 틀어지게 설계했다. 실무에서는 정산 배치로 DB 기준으로 맞춘다.
 * - Redis가 재시작돼 키가 사라지면: DB 값으로 다시 채운다 (reserveInRedis의 NotLoaded)
 * 이 틈을 Outbox·Kafka로 메우는 게 Phase 4의 주제다.
 */
@Component
class RedisLuaOrderPlacer(
    private val stockStore: RedisStockStore,
    private val productRepository: ProductRepository,
    private val orderRepository: OrderRepository,
    /**
     * 트랜잭션을 "코드로" 여닫는 도구.
     * @Transactional은 메서드 전체가 트랜잭션이 되지만, 이걸 쓰면 원하는 부분(③)만 트랜잭션으로 감쌀 수 있다.
     */
    private val tx: TransactionTemplate,
) : OrderPlacer {

    private val log = LoggerFactory.getLogger(javaClass)

    /** OrderService가 ?strategy=REDIS_LUA 요청을 이 구현체로 보내기 위한 표시 */
    override val strategy = StockStrategy.REDIS_LUA

    /**
     * ⚠️ 이 메서드에는 일부러 @Transactional을 붙이지 않았다.
     *
     * @Transactional을 붙이면 Spring이 메서드에 "들어가는 순간" 트랜잭션을 시작하고, 이때 DB 커넥션을 잡는다.
     * 그러면 2,900명의 품절 요청도 커넥션을 하나씩 쥐고 Redis를 부르게 된다.
     * 커넥션 풀이 10개뿐이라 Phase 1처럼 커넥션 대기·503이 그대로 생기고, "DB 보호"라는 목적이 사라진다.
     * 그래서 Redis를 통과한 뒤에만 tx.execute { }로 트랜잭션(=커넥션)을 연다.
     */
    override fun place(command: PlaceOrderCommand): Order {
        // ① 수량 검사. 웹 요청은 @Min(1)이 먼저 막지만, Kafka 컨슈머·테스트처럼 웹을 안 거치는 호출도 있다.
        //    특히 Redis에서는 필수: 0이면 품절이어도 "성공"(0 - 0 = 0)하고, 음수면 DECRBY가 재고를 "늘린다".
        //    그래서 Redis를 부르기 "전에" 막는다.
        require(command.quantity > 0) { "quantity must be positive" }

        // ② Redis에서 재고를 먼저 잡아 둔다. 품절이면 여기서 SoldOutException → 409, DB에는 안 간다.
        reserveInRedis(command)

        try {
            // ③ 번호표를 받은 요청만 DB 트랜잭션을 연다.
            //    tx.execute { }: 블록 시작 = BEGIN(커넥션 획득), 정상 종료 = COMMIT, 예외 = ROLLBACK 후 예외를 다시 던짐.
            //    블록의 반환값을 그대로 돌려주는데 Java 쪽 시그니처라 Kotlin에선 nullable(Order?)로 보여 !!를 붙였다.
            //    (saveToDb는 null을 반환하지 않는다)
            return tx.execute { saveToDb(command) }!!
        } catch (e: SoldOutException) {
            // ④-1 Redis는 "남았다"고 했는데 DB는 "없다"고 함 = 두 저장소가 이미 어긋난 상태.
            //      여기서 Redis를 되돌리면 Redis는 계속 "남았다"고 하고, 다음 요청도 DB에서 또 실패한다(무한 반복).
            //      그래서 되돌리지 않고 경고 로그만 남긴다. 이 로그가 보이면 정산(DB 기준으로 Redis 맞추기)이 필요하다는 신호.
            log.warn("redis/db stock mismatch: product={}", command.productId)
            throw e
        } catch (e: Exception) {
            // ④-2 DB 쪽 실패 (커넥션 타임아웃 503, DB 장애 등): 주문이 저장되지 않았으니 번호표를 반납한다 (보상).
            //      반납하지 않으면 그 재고는 영영 안 팔린다 (Redis에서만 빠진 채로 남음).
            //      ⚠️ 보상 자체가 실패하면(Redis 장애) 어긋난 채로 남는다. 완벽한 해결은 Phase 4(Outbox)에서.
            stockStore.increase(command.productId, command.quantity)
            throw e   // 원래 예외를 그대로 던져서 OrderService가 결과를 분류하고 GlobalExceptionHandler가 응답 코드를 정한다
        }
    }

    /**
     * Redis 재고 가예약. 성공하면 그냥 return, 실패하면 예외.
     *
     * "decrease"가 아니라 "reserve(예약)"인 이유: 이 시점엔 판매가 확정되지 않았다.
     * ③ DB 저장까지 성공해야 확정이고, 실패하면 ④에서 되돌린다.
     */
    private fun reserveInRedis(command: PlaceOrderCommand) {
        // Result가 sealed interface라서 세 경우를 모두 처리하지 않으면 컴파일 에러가 난다 (빠뜨릴 수 없음)
        when (stockStore.tryDecrease(command.productId, command.quantity)) {

            // 차감 성공 (남은 재고 값도 들어 있지만 여기선 쓰지 않음)
            is Result.Decreased -> return

            // 재고 부족: Lua가 아무것도 바꾸지 않았으니 되돌릴 것도 없다 → 바로 409
            Result.NotEnough -> throw SoldOutException(command.productId)

            // Redis에 재고 키가 없음: 앱 첫 실행, Redis 재시작, 키 만료 등
            Result.NotLoaded -> {
                // DB에서 현재 재고를 읽어 Redis에 채운다. (이 경우에만 DB를 잠깐 쓴다)
                // findById 같은 Spring Data 기본 메서드는 바깥에 트랜잭션이 없으면 스스로 짧은 읽기 전용 트랜잭션을 열고 닫는다.
                val product = productRepository.findById(command.productId)
                    .orElseThrow { NotFoundException("product=${command.productId}") }

                // SET NX: 동시에 여러 요청이 채우려 해도 "첫 값"만 남는다.
                // 그냥 SET이면 늦게 온 요청이 이미 차감된 값을 원래 재고로 덮어써 초과 판매가 생길 수 있다.
                stockStore.setIfAbsent(product.id, product.stock)

                // 채운 뒤 딱 한 번만 다시 시도한다. 그래도 Decreased가 아니면(재고 부족 또는 또 비어 있음) 품절로 처리.
                // 무한 재시도를 하지 않는 이유: Redis가 계속 비는 비정상 상황에서 요청이 빠져나오지 못하는 걸 막기 위해.
                if (stockStore.tryDecrease(command.productId, command.quantity) !is Result.Decreased) {
                    throw SoldOutException(command.productId)
                }
            }
        }
    }

    /**
     * DB 확정 기록. tx.execute { } 안에서만 호출된다 (트랜잭션 안).
     *
     * 왜 Redis에서 이미 뺐는데 DB 재고도 빼나?
     * - DB가 "원본"이다. 정산·관리자 화면·Redis 복구가 모두 DB 재고를 기준으로 한다.
     * - Redis가 날아가도 DB 값으로 다시 채울 수 있어야 한다.
     *
     * 왜 그냥 엔티티 dirty checking(product.decreaseStock)이 아니라 조건부 UPDATE인가?
     * - 성공한 요청들(최대 100명)끼리는 여전히 동시에 DB에 온다. 읽고-빼고-덮어쓰면 NAIVE처럼 갱신 유실이 생긴다.
     * - 조건부 UPDATE는 "stock >= qty인지 확인 + 빼기"를 한 문장으로 해서 안전하다 (CONDITIONAL_UPDATE 전략과 같은 SQL).
     * - 동시에 오는 인원이 100명 이하로 줄었으니, 같은 행 락 대기도 훨씬 짧다.
     */
    private fun saveToDb(command: PlaceOrderCommand): Order {
        // 가격을 얻기 위한 조회. 여기서 읽은 stock은 판단에 쓰지 않는다 (오래된 값일 수 있음).
        val product = productRepository.findById(command.productId)
            .orElseThrow { NotFoundException("product=${command.productId}") }

        // UPDATE product SET stock = stock - ? WHERE id = ? AND stock >= ?
        // 0행이면 DB에는 재고가 없다 = Redis와 어긋남 → place()의 catch(SoldOutException)로 간다
        if (productRepository.decreaseStockIfEnough(product.id, command.quantity) == 0) {
            throw SoldOutException(product.id)
        }
        // INSERT orders ... (커밋은 tx.execute 블록이 끝날 때)
        return orderRepository.save(newOrder(command, product))
    }
}
