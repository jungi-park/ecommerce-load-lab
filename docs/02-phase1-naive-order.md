# Phase 1 — 순진한 주문: 초과 판매를 일부러 만들어 보기

## 🧒 어린이 설명

교실 칠판에 **"사탕 100개 남음"** 이라고 적혀 있어요. 200명이 동시에 칠판을 보고,
각자 "100개 남았네! 하나 가져가고 **99**라고 고쳐 써야지" 해요.
모두가 "100"을 보고 "99"라고 덮어쓰니까, 사탕은 수십 개가 나갔는데 칠판은 99예요.
이게 **갱신 유실(lost update)** 이고, 그 결과 가게는 **가진 것보다 더 많이 팔게(초과 판매)** 돼요.

## 🗺️ 그림으로 보기

### 아키텍처: 요청이 지나가는 줄 3개
```mermaid
flowchart LR
    K6["k6<br/>VUS 200~400"] --> Q1["Tomcat 입구<br/>accept-count 100"]
    Q1 --> T["Tomcat 스레드<br/>최대 200"]
    T --> Q2["Hikari 대기<br/>최대 3초 → 503"]
    Q2 --> C["커넥션 10개"]
    C --> Q3["product 1번 행 락<br/>UPDATE가 커밋까지 쥠"]
    Q3 --> DB[("MySQL")]
```
VUS 400일 때 실측: 스레드 200개 모두 바쁨, 커넥션 대기 최대 189, 커넥션 획득 최대 3.01초 (22건은 3초를 넘겨 실패).

### 코드 흐름 (NAIVE)
```mermaid
sequenceDiagram
    autonumber
    participant K as k6
    participant C as OrderController
    participant S as NaiveOrderPlacer
    participant H as HikariCP
    participant DB as MySQL
    K->>C: POST /orders
    C->>S: place()
    S->>H: 커넥션 요청
    Note over H: 풀 10개를 200 스레드가 다툼<br/>대기 최대 약 2.4초(VUS 200), 3초 넘으면 503
    H-->>S: 커넥션
    S->>DB: SELECT stock (락 없음, 스냅샷 읽기)
    S->>S: stock 100 → 99 계산 (자바 메모리)
    S->>DB: INSERT orders
    S->>DB: UPDATE stock = 99 (행 락 시작)
    S->>DB: COMMIT (행 락 해제)
    S-->>K: 201
    Note over K,DB: 실측(VUS 200): p50 0.97초, p95 2.54초<br/>대부분은 일한 시간이 아니라 줄 선 시간
```

### 갱신 유실이 생기는 순간 (예시 시각)
```mermaid
sequenceDiagram
    participant A as 주문 A
    participant DB as product.stock
    participant B as 주문 B
    A->>DB: t=0ms SELECT → 100
    B->>DB: t=1ms SELECT → 100 (A가 아직 안 씀)
    A->>DB: t=5ms UPDATE stock=99, COMMIT
    B->>DB: t=6ms UPDATE stock=99 (A의 결과를 덮어씀)
    Note over A,B: 2개 팔렸는데 재고는 99<br/>실측: 재고 100에 주문 995건 (초과 판매 895)
```

## 🔧 무엇을 만들었나

| 파일 | 내용 |
| --- | --- |
| `order/application/placer/NaiveOrderPlacer.kt` | 조회 → 자바에서 재고 확인 → 자바에서 빼기 → 커밋 때 UPDATE (덮어쓰기) |
| `order/application/placer/OrderPlacer.kt` | 전략 인터페이스. Phase 2에서 전략을 추가해 **같은 API·같은 부하로 비교** |
| `order/application/OrderService.kt` | 전략 선택 + `lab_orders_total{strategy,result}` 지표 기록 |
| `admin/api/LabAdminController.kt` | 실험 도구: 재고 초기화 / 정합성 리포트 |
| `loadtest/k6/flash-sale-order.js` | 200명이 2,000번 주문 시도 → 끝나면 리포트 출력 |

실행 순서 (자세한 설명은 [README 빠른 시작](../README.md#빠른-시작))

1. 인프라 실행

```bash
make infra-up
```

2. 앱 실행: IntelliJ ▶ 또는 `make run` 중 **하나만** (둘 다 켜면 8080 충돌)
3. 부하 테스트 (앱이 `Started`된 뒤)

```bash
make load-order STRATEGY=NAIVE
```

## 📊 측정 결과 (2026-12-16, 로컬 MacBook / 200 VUs / 2,000회 / 재고 100)

| 항목 | 값 | 해석 |
| --- | --- | --- |
| 생성된 주문 | **995건** | 재고 100개인데 주문이 995건 |
| 초과 판매 | **895개** | 가진 것보다 895개 더 팜 |
| 품절 응답(409) | 1,005건 | 재고가 0으로 "덮어써진" 뒤부터 거절 |
| 최종 DB 재고 | 0 | 음수가 아니라 0. 덮어쓰기라서 "이상해 보이지 않는" 게 더 무섭다 |
| 처리량 | 약 180 req/s | |
| 응답시간 | 중앙값 0.97s / **p95 2.54s** / max 2.76s | 목표 p99 < 1s 실패 |
| 커넥션 풀 | active 10/10, **pending 최대 189** | Tomcat 스레드 200개가 커넥션 10개를 기다림 |

### 왜 재고가 음수가 아니라 0인가? (면접에서 자주 파고드는 지점)
`UPDATE product SET stock = 99` 처럼 **계산된 값을 덮어쓰기** 때문입니다.
여러 트랜잭션이 같은 "100"을 읽고 각자 99로 덮으니 재고는 아주 천천히 줄고, 그 사이 주문은 계속 들어갑니다.
반대로 `SET stock = stock - 1`을 조건 없이 쓰면 이번엔 **음수**가 됩니다. (Phase 2에서 조건부 UPDATE로 해결)

### 왜 이렇게 느린가? (정합성이 깨졌는데도 느리다!)
1. **커넥션 풀 대기**: 스레드 200개 vs 커넥션 10개. 189개가 줄 서 있었다.
2. **행 락 직렬화**: UPDATE는 product 1번 행에 배타 락을 건다. 커밋까지 다른 UPDATE는 기다린다. 락을 잡은 채로 orders INSERT까지 하니 대기가 길어진다.

즉 **"락을 안 걸었으니 빠르겠지"는 틀렸다.** DB는 UPDATE 순간에 어차피 줄을 세운다. 다만 **줄을 세우는 시점이 너무 늦어서(이미 옛날 값을 읽은 뒤라)** 정합성은 못 지킨다.

### 실험 2: VUS 400 — 서버 지표에 안 보이는 "입구 대기"

`make load-order STRATEGY=NAIVE VUS=400 ITERATIONS=4000` (Tomcat 스레드 최대 200의 2배)

| 지표 | VUS 200 | VUS 400 | 해석 |
| --- | --- | --- | --- |
| Tomcat busy | 200 | 200 | 스레드는 200에서 더 못 늘어남 |
| 커넥션 pending 최대 | 189 | 189 | DB 앞 줄은 스레드 수가 상한 |
| 서버 측 p95 (201) | 2.39초 | 2.48초 | **거의 그대로** |
| **클라이언트(k6) p95 (201)** | 2.25초 | **4.52초** | **2배**: 나머지 200개 요청이 Tomcat 입구에서 대기 |
| 커넥션 획득 최대 대기 | 2.43초 | **3.01초** | 줄이 꽉 찬 상태가 더 오래 지속 → 3초 제한 초과 |
| 실패 | 0 | **22건 (500)** | `CannotCreateTransactionException` = Hikari 타임아웃 22건 |

- 🧒 놀이기구(스레드)는 200자리인데 400명이 왔다. 운영자 기록(서버 지표)엔 "탑승 시간"만 남아 그대로지만, 손님(k6)은 줄 선 시간까지 합쳐 두 배로 느꼈다.
- **교훈**: 서버 측 응답시간만 보면 사용자 체감의 절반만 본다. 입구 대기는 VU 수 vs `tomcat max`, 클라이언트 측 지표로 판단한다.
- ⚠️ 서버 p95는 히스토그램 버킷(2초 근처 약 0.36초 간격)으로 **추정한 값**이라, 서버·클라이언트 p95의 작은 차이로 대기를 판단하면 안 된다.

### 결정: 커넥션 획득 실패는 500이 아니라 503

| | 500 Internal Server Error | **503 Service Unavailable** (선택) |
| --- | --- | --- |
| 의미 | 서버 버그 | 지금 붐빔, 잠시 후 재시도 |
| 클라이언트·LB | 재시도해도 될지 모름 | `Retry-After: 1`을 보고 재시도 |
| 모니터링 | 버그와 과부하가 섞임 | `lab_orders_total{result="unavailable"}`로 따로 알림 |

- 구현: `GlobalExceptionHandler`가 `CannotCreateTransactionException`, `DataAccessResourceFailureException` → 503 + `Retry-After`. 응답 메시지에 HikariPool 이름 같은 내부 정보는 넣지 않는다.
- k6는 503을 `orders_unavailable`로 따로 센다 (`orders_failed`는 버그성 실패만).
- 대가: `Retry-After`가 너무 짧으면 재시도가 한꺼번에 몰려 다시 막힌다(재시도 폭풍). 클라이언트 재시도에는 지터(무작위 지연)가 필요하다.
- `connection-timeout` 3초는 **빨리 실패(fail fast)** 를 고른 것이다. 30초(기본)면 실패는 줄지만 스레드가 그만큼 묶여 장애가 퍼진다.
- **근본 해결은 타임아웃 조정이 아니라 DB까지 오는 요청을 줄이는 것**: Phase 2(커넥션 점유 시간 단축), Phase 3(레이트리밋·대기열).

## ⚖️ 트레이드오프 (이 코드가 "나쁜" 건 아니다)

| 얻은 것 | 잃은 것 |
| --- | --- |
| 코드가 가장 단순하고 읽기 쉬움 | 동시에 같은 행을 바꾸면 정합성이 깨짐 |
| 동시 수정이 드문 데이터(회원 프로필 등)에는 충분 | 경쟁이 심한 "한 개의 뜨거운 행(hot row)"에는 치명적 |

**언제 괜찮나?** 같은 행을 동시에 바꿀 일이 거의 없을 때. **언제 안 되나?** 재고·포인트·좌석처럼 **숫자를 여러 명이 동시에 깎을 때**.

## ✅ 테스트

테스트는 세 층으로 나눴습니다. 위로 갈수록 빠르고 좁게, 아래로 갈수록 느리지만 실제와 비슷합니다.

| 층 | 파일 | 무엇을 확인하나 | 속도 |
| --- | --- | --- | --- |
| 단위 | `product/domain/ProductTest.kt` | `decreaseStock()` 규칙 (재고 차감, 품절, 잘못된 수량) | 수 ms, DB 없음 |
| API | `order/api/OrderApiTest.kt` | HTTP 상태 코드: 201 / 409 SOLD_OUT / 404 / 400 | 수백 ms |
| 동시성 | `order/application/placer/NaiveOrderPlacerConcurrencyTest.kt` | 한 명씩이면 정확, **동시에 하면 초과 판매** | 수 초 |
| 부하 | `loadtest/k6/flash-sale-order.js` | 실제 HTTP로 200명 동시, p95/p99, 커넥션 풀 | 수십 초 |

실행 (Docker가 켜져 있어야 합니다. 앱이 IntelliJ에서 실행 중이어도 상관없습니다)

```bash
make test
```

IntelliJ에서는 `src/test` 폴더 우클릭 → *Run 'Tests in ...'*, 또는 테스트 메서드 옆 ▶ 버튼.

### 동시성 테스트 결과 (5회 반복)

| 회차 | 재고 | 성공 주문 | 품절 | 남은 재고 |
| --- | --- | --- | --- | --- |
| 1~5 | 50 | **200** (매번) | 0 | 29~30 |

대조군(한 명씩 차례로 200번)은 정확히 50건만 성공하고 재고 0. **같은 코드인데 "동시에"만 바꾸면 깨진다**는 것이 이 테스트의 핵심입니다.

### 테스트 설계 트레이드오프

- **H2 대신 Testcontainers MySQL**
  - 🧒 수영 연습을 욕조에서 하면 편하지만, 바다(운영 DB)의 파도는 경험할 수 없어요.
  - 얻은 것: 운영과 같은 MySQL 8.0의 행 락, REPEATABLE READ 동작을 그대로 재현. H2는 락 동작이 달라 동시성 테스트 결과를 믿을 수 없다.
  - 잃은 것: 첫 실행 시 컨테이너 기동 시간(수 초), Docker 필요.
- **컨텍스트 1개 공유** (`support/IntegrationTest.kt`): 모든 통합 테스트가 같은 어노테이션 조합을 쓰게 해서 Spring 컨텍스트 캐시를 재사용 → 앱 기동 1번, MySQL 컨테이너 1개. 클래스마다 `@MockBean`이나 설정을 다르게 주면 컨텍스트가 새로 떠서 느려진다.
- **동시성 테스트에 `@Transactional`을 붙이지 않음**: 트랜잭션은 스레드에 묶여서 작업 스레드로 전달되지 않는다. 붙이면 준비 데이터가 다른 스레드에 안 보이고, 끝나면 롤백돼서 결과를 확인할 수 없다. 대신 `@BeforeEach`에서 직접 초기화한다.
- **CountDownLatch로 "출발선"을 맞춤**: 스레드가 만들어지는 순서대로 실행되면 경쟁이 약해진다. 모두 준비시킨 뒤 동시에 출발시켜야 재현율이 높다.
- **확률적 테스트라는 한계**: 경쟁 상태는 운에 따라 안 나올 수도 있다. 32스레드·200요청으로 5회 연속 재현을 확인했지만, CI에서 드물게 실패할 수 있다는 점은 감수한다. Phase 2의 올바른 전략은 반대로 **"항상 정확히 50건"**을 검증하므로 결정적이다.

## 🧪 직접 해보기 (미션)
1. `make load-order STRATEGY=NAIVE VUS=10` → VUS를 10으로 줄이면 초과 판매가 줄어드나? 왜?
2. 부하 중에 다른 터미널에서 `curl localhost:8080/products/1` 을 반복 호출해 보기. **주문과 상관없는 조회 API도 느려지는가?** (힌트: 커넥션 풀을 같이 쓴다)
3. `application.yml`의 `maximum-pool-size`를 50으로 올리면 p95는 좋아지나? 정합성은? (풀을 늘려도 정합성 문제는 그대로라는 걸 확인)
4. Grafana의 "커넥션 active/idle/pending" 패널 캡처를 `docs/results/`에 저장

## 🎤 면접 꼬리질문
1. MySQL 기본 격리 수준(REPEATABLE READ)에서 일반 SELECT는 왜 다른 트랜잭션의 커밋을 못 보나? 그런데 UPDATE는 왜 최신 값에 락을 거나?
2. 격리 수준을 SERIALIZABLE로 올리면 해결되나? 대가는? (InnoDB에서는 일반 SELECT가 공유 락이 되어 데드락이 늘어난다)
3. `@Transactional`을 컨트롤러가 아니라 `OrderPlacer`에 둔 이유는? (트랜잭션 = 커넥션 점유 시간)
4. 커넥션 풀을 키우면 해결되나? 풀 크기 × 인스턴스 수와 DB `max_connections`의 관계는?
5. `connection-timeout`을 30초(기본)에서 3초로 줄인 이유는? (빨리 실패해야 장애가 퍼지지 않고, 사용자가 재시도할 수 있다)
