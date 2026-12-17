# ecommerce-load-lab

선착순 타임딜 이커머스에 일부러 부하를 걸어 **무엇이 깨지는지 보고, 기술을 붙여 고치고, 숫자로 비교**하는 학습 프로젝트.

- 스택: Kotlin, Spring Boot 3.3, JPA, MySQL 8, Redis, Kafka(KRaft), Elasticsearch(nori), Prometheus, Grafana, k6
- 로드맵: [docs/00-roadmap.md](docs/00-roadmap.md)
- 부하 테스트 결과 모음 (단계별 비교표): [loadtest/results/README.md](loadtest/results/README.md)

## 빠른 시작

순서가 중요합니다. **인프라 → 앱 → 부하** 순서로 실행하세요.

**1. 인프라 실행** (MySQL 3307, Redis 6379, Prometheus 9090, Grafana 3000)

```bash
make infra-up
```

**2. 앱 실행** (8080): 둘 중 **하나만** 하세요. 둘 다 켜면 8080 포트가 충돌합니다.

- IntelliJ (추천, 디버깅 가능): `EcommerceLoadLabApplication.kt` ▶ 실행
- 터미널:

```bash
make run
```

Run 창에 `Started EcommerceLoadLabApplicationKt`가 보이면 준비된 것입니다.

**3. 부하 테스트** (새 터미널에서)

```bash
make load-order STRATEGY=NAIVE
```

앱이 꺼져 있으면 k6가 `앱에 접속할 수 없습니다`를 출력하고 멈춥니다. 2번부터 다시 하세요.

**4. 모니터링**: http://localhost:3000 → Dashboards → *Load Lab* → **Load Lab - 한눈에 보기**. 부하를 거는 동안 보면 된다. Prometheus 원본 지표는 http://localhost:9090

**자동 테스트** (Docker 필요, 앱 실행 여부와 무관)

```bash
make test
```

**끄기**: 앱은 IntelliJ ■ 버튼 또는 터미널에서 Ctrl+C로 끕니다. 인프라는 아래 명령으로 끕니다.

```bash
make infra-down
```

- Grafana: http://localhost:3000 → *Load Lab - 한눈에 보기*
- Prometheus: http://localhost:9090

## 패키지 구조

도메인으로 먼저 나누고(`product`, `order`), 그 안을 역할(레이어)로 나눈다.

```
com.lab.ecommerce
├── product
│   ├── api            ProductController, ProductResponse        ← HTTP 입구 (요청/응답 모양)
│   └── domain         Product, ProductRepository                ← 핵심 규칙 + 저장
├── order
│   ├── api            OrderController, PlaceOrderRequest, OrderResponse
│   ├── application    OrderService, PlaceOrderCommand            ← 유스케이스 흐름, 트랜잭션
│   │   └── placer     OrderPlacer, StockStrategy, Naive/PessimisticLock/OptimisticLock/ConditionalUpdate/RedisLua  ← 재고 차감 전략
│   └── domain         Order, OrderStatus, OrderRepository
├── admin/api          LabAdminController, ConsistencyReport      ← 실험 도구
└── common/exception   예외, ErrorResponse, GlobalExceptionHandler
```

의존 방향은 **api → application → domain** 한쪽으로만 흐른다. domain은 웹(DTO)을 모른다.

- 🧒 식당으로 치면 `api`는 **주문받는 직원**, `application`은 **주방장**(순서 지휘), `domain`은 **레시피와 재료 창고**입니다. 레시피는 손님이 홀에서 주문했는지 배달앱으로 주문했는지 몰라도 됩니다.
- 얻은 것: Phase 4에서 Kafka 컨슈머가 주문을 만들 때 `PlaceOrderCommand`로 같은 `OrderService`를 재사용할 수 있다. 웹 DTO가 바뀌어도 domain은 그대로다.
- 잃은 것: 파일과 변환 코드(`toCommand()`, `from()`)가 늘어난다. `product`처럼 아직 단순한 도메인은 `application` 없이 컨트롤러가 리포지토리를 바로 쓴다. 흐름이 생기면 그때 추가한다.
- 고르지 않은 것: 헥사고날(포트/어댑터)로 리포지토리 인터페이스까지 domain에 두고 JPA 구현을 infrastructure로 빼는 방식. 학습 범위 대비 과하다고 보고, Spring Data JPA 인터페이스를 domain에 둔다.

## 진행 현황

| Phase | 주제 | 상태 | 문서 |
| --- | --- | --- | --- |
| 0 | 인프라 + 관측 | ✅ | [01-phase0-infra.md](docs/01-phase0-infra.md) |
| 1 | 순진한 주문 (초과 판매 재현) | ✅ | [02-phase1-naive-order.md](docs/02-phase1-naive-order.md) |
| 2 | 재고 동시성 4종 비교 | ✅ | [03-phase2-stock-concurrency.md](docs/03-phase2-stock-concurrency.md) |
| 3 | 레이트리밋 + 대기열 | ✅ 3-A 레이트리밋 · ✅ 3-B 대기열 | [04-phase3-rate-limit.md](docs/04-phase3-rate-limit.md) · [05-phase3-queue.md](docs/05-phase3-queue.md) |
| 4 | Outbox + Kafka + Inbox | ⏳ | |
| 5 | 비동기 + 서킷 브레이커 | ⏳ | |
| 6 | 캐시 + Elasticsearch 검색 | ⏳ | |
| 7 | 알림·회고 | ⏳ | |
