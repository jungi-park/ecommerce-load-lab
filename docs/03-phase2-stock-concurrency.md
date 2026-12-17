# Phase 2 — 재고 동시성 4가지 방법 비교

Phase 1에서 재고 100개짜리 상품이 **994개 팔리는** 걸 봤습니다. 이번에는 같은 API, 같은 부하에서
`?strategy=`만 바꿔 가며 **네 가지 고치는 방법**을 비교합니다.

## 🧒 어린이 설명: 사탕 100개, 아이 200명

| 방법 | 비유 |
| --- | --- |
| **NAIVE** (Phase 1) | 다들 칠판의 "100"을 동시에 보고 각자 "99"라고 덮어씀 → 엉망 |
| **비관적 락** | 칠판 앞에 **열쇠가 하나**. 열쇠를 쥔 아이만 칠판을 보고 고칠 수 있음. 나머지는 줄 서서 기다림 |
| **낙관적 락** | 칠판 숫자 옆에 **고친 횟수(버전)** 가 적혀 있음. "내가 봤을 때 7번째였으면 고친다" → 그새 누가 고쳤으면 처음부터 다시 |
| **조건부 UPDATE** | 아이들이 직접 안 고치고 **선생님(DB)에게 "남았으면 하나 빼 주세요"** 라고 부탁. 선생님은 한 번에 한 명씩, 확인과 빼기를 한 동작으로 |
| **Redis Lua** | 교실 **문 앞에서 번호표 100장**을 나눠 줌. 번호표 받은 100명만 교실(DB)에 들어감. 나머지 100명은 문 앞에서 바로 "끝났어요" |

## 🗺️ 그림으로 보기

### 아키텍처: 같은 API, 전략만 바꿈
```mermaid
flowchart LR
    K6["k6"] --> C["POST /orders?strategy="]
    C --> P{"OrderPlacer<br/>전략 선택"}
    P -->|NAIVE| N["SELECT → 계산 → UPDATE<br/>❌ 초과 판매"]
    P -->|PESSIMISTIC_LOCK| PL["SELECT FOR UPDATE<br/>→ UPDATE → INSERT"]
    P -->|OPTIMISTIC_LOCK| OL["SELECT version<br/>→ UPDATE WHERE version<br/>실패하면 재시도 최대 10번"]
    P -->|CONDITIONAL_UPDATE| CU["UPDATE WHERE stock ≥ 1<br/>→ INSERT"]
    P -->|REDIS_LUA| RL["Redis Lua 차감<br/>→ 조건부 UPDATE → INSERT"]
    N & PL & OL & CU --> DB[("MySQL")]
    RL --> R[("Redis 재고 사본")]
    RL --> DB
```

### 시간 흐름: 행 락을 쥐는 구간
주문 성공 TPS 실측(재고 4,000)으로 계산한 "주문 1건이 행 락을 쥐는 시간" = 1 ÷ TPS.
```mermaid
sequenceDiagram
    autonumber
    participant A as 앱 (커넥션 1개)
    participant DB as product 1번 행
    rect rgb(255, 235, 235)
    Note over A,DB: PESSIMISTIC_LOCK: 약 13ms (76 TPS)
    A->>DB: SELECT ... FOR UPDATE (락 시작)
    A->>DB: UPDATE stock
    A->>DB: INSERT orders
    A->>DB: COMMIT (fsync 2번, 락 해제)
    end
    rect rgb(235, 245, 255)
    Note over A,DB: CONDITIONAL_UPDATE: 약 11ms (94 TPS)
    A->>DB: UPDATE ... WHERE stock>=1 (락 시작)
    A->>DB: INSERT orders
    A->>DB: COMMIT (락 해제)
    end
    Note over A,DB: 왕복 1번을 줄여도 약 2ms 차이 → 락 시간의 대부분은 COMMIT
```

### REDIS_LUA: 품절 요청은 DB까지 안 간다
```mermaid
sequenceDiagram
    autonumber
    participant K as k6
    participant A as 앱
    participant R as Redis
    participant DB as MySQL
    K->>A: POST /orders
    A->>R: Lua DECR (재고 사본)
    alt 재고 없음
        R-->>A: 0
        A-->>K: 409 (실측 p50 44ms, DB 안 감)
    else 재고 있음
        R-->>A: 1
        A->>DB: 조건부 UPDATE + INSERT + COMMIT
        A-->>K: 201 (실측 p50 1,107ms, DB 줄을 선다)
    end
    Note over K,DB: 성공 TPS는 약 90으로 조건부 UPDATE(94)와 같다<br/>Redis는 "안 될 요청"을 일찍 돌려보낼 뿐 파는 속도는 못 올린다
```

### OPTIMISTIC_LOCK이 무너진 과정 (재고 4,000)
```mermaid
sequenceDiagram
    participant K as k6
    participant A as 앱
    participant DB as MySQL
    K->>A: POST /orders (t=0)
    loop 최대 10번, 백오프
        A->>DB: UPDATE WHERE version=v
        DB-->>A: 0행 (누가 먼저 바꿈)
    end
    Note over K: t=10s 타임아웃, k6는 실패로 기록
    A->>DB: 재시도 계속 → 결국 성공, COMMIT
    Note over K,DB: k6 성공 718 vs DB 주문 2,522<br/>약 1,800건이 "유령 주문"
```

## 🔧 무엇을 만들었나

| 파일 | 핵심 SQL / 동작 |
| --- | --- |
| `placer/PessimisticLockOrderPlacer.kt` | `SELECT ... FOR UPDATE` → 자바에서 확인·차감 → 커밋 때 락 해제 |
| `placer/OptimisticLockOrderPlacer.kt` | `UPDATE ... SET stock=stock-1, version=version+1 WHERE id=? AND version=?` → 0행이면 **새 트랜잭션으로** 재시도 (최대 10번, 지수 백오프 + 지터) |
| `placer/ConditionalUpdateOrderPlacer.kt` | 락 없는 SELECT로 품절 선체크 → `UPDATE ... SET stock=stock-1 WHERE id=? AND stock>=1` → 0행이면 품절 |
| `placer/RedisLuaOrderPlacer.kt` + `product/infra/RedisStockStore.kt` | Redis Lua로 확인+차감 → 통과한 요청만 DB 트랜잭션(조건부 UPDATE + INSERT) → DB 실패 시 Redis 되돌리기 |
| `V2__product_version.sql` | 낙관적 락용 `version` 컬럼 |
| `common/exception/StockConflictException.kt` | 낙관적 락 재시도 소진 → **503 `STOCK_CONFLICT`** |
| `admin/api/*` | reset이 Redis 재고도 맞추고, report에 `redisStock` 표시 |
| 대시보드 | "낙관적 락 재시도/초" 패널, "RPS vs TPS" 패널 |

### 일부러 이렇게 한 부분
- **`@Version`을 쓰지 않고 JPQL로 직접 version 비교**: `@Version`을 엔티티에 붙이면 모든 dirty checking UPDATE에 `where version=?`가 붙어서 NAIVE까지 낙관적 락이 돼 버립니다(비교 기준이 사라짐). 실무에서는 보통 `@Version`을 씁니다. 만들어지는 SQL은 같습니다.
- **낙관적 락 재시도를 트랜잭션 밖에서**: MySQL REPEATABLE READ는 한 트랜잭션 안에서 처음 본 스냅샷을 계속 보여 줍니다. 같은 트랜잭션에서 다시 읽어도 옛 version만 보여서 **영원히 실패**합니다. 그래서 시도마다 `TransactionTemplate`으로 새 트랜잭션을 엽니다. 쉬는 동안 DB 커넥션도 반납됩니다.
- **Redis 전략은 메서드에 `@Transactional`을 붙이지 않음**: 붙이면 메서드에 들어오자마자 DB 커넥션을 잡아서, 품절 요청도 커넥션을 쥔 채 Redis를 부릅니다. Redis를 통과한 요청만 DB 트랜잭션을 엽니다.

## ✅ 동시성 테스트 결과 (32스레드, 200건, 재고 50)

`StockStrategyConcurrencyTest` — Phase 1에서 NAIVE가 깨진 것과 **같은 조건**입니다.

| 전략 | 걸린 시간 | 성공 | 품절 | 충돌 포기 | 남은 재고 | 정합성 |
| --- | --- | --- | --- | --- | --- | --- |
| NAIVE (Phase 1) | | 200 | 0 | | 29~30 | ❌ |
| PESSIMISTIC_LOCK | 1,072ms | 50 | 150 | 0 | 0 | ✅ |
| OPTIMISTIC_LOCK | 1,938ms | 50 | 135 | **15** | 0 | ✅ |
| CONDITIONAL_UPDATE | 1,101ms | 50 | 150 | 0 | 0 | ✅ |
| REDIS_LUA | **607ms** | 50 | 150 | 0 | 0 (Redis 0) | ✅ |

- 네 가지 모두 **초과 판매 0, 갱신 유실 0**입니다.
- 낙관적 락은 가장 느리고, **15건은 재고 문제가 아니라 경쟁에 밀려서 포기**했습니다. 한 행을 모두가 노리는 타임딜에는 맞지 않는다는 신호입니다.
- 걸린 시간은 테스트 컨테이너 기준이라 참고용입니다. 진짜 비교는 아래 부하 테스트로 합니다.

## 📊 부하 테스트 비교 (k6)

```bash
make load-compare                       # 네 전략을 VUS 200으로 차례로
make load-compare VUS=400 ITERATIONS=4000
make load-order STRATEGY=REDIS_LUA      # 하나만
```
앱을 재시작한 뒤 돌리면 Grafana 누적 숫자가 깔끔합니다.

### 결과: VUS 400, 4,000건, 재고 100 (워밍업 후 실측)

실행별 원본 파일과 전체 비교표: [loadtest/results/README.md](../loadtest/results/README.md)

| 전략 | 걸린 시간 | 처리량 | p50 | p95 | p99 | 성공 / 품절 / 503 | 정합성 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| NAIVE (Phase 1) | 15.0s | 267/s | 742ms | 4,100ms | 4,200ms | 994 / 2,977 / 29 | ❌ 초과 894 |
| PESSIMISTIC_LOCK | 14.6s | 273/s | 1,299ms | 2,158ms | 2,497ms | 100 / 3,900 / 0 | ✅ |
| OPTIMISTIC_LOCK | 9.4s | 427/s | 564ms | 3,931ms | 4,256ms | 100 / 3,900 / 0 | ✅ (재시도 약 909) |
| CONDITIONAL_UPDATE (+품절 선체크) | 6.7s | 597/s | 556ms | 1,347ms | 1,651ms | 100 / 3,900 / 0 | ✅ |
| REDIS_LUA | **1.7s** | **2,335/s** | **45ms** | **79ms** | 1,223ms | 100 / 3,900 / 0 | ✅ |

응답 종류별 (Prometheus, ms)

| 전략 | 성공(201) p50 / p95 | 품절(409) p50 / p95 |
| --- | --- | --- |
| PESSIMISTIC_LOCK | 866 / 1,460 | 1,665 / 2,461 |
| OPTIMISTIC_LOCK | 2,005 / 3,601 | 2,158 / 4,267 |
| CONDITIONAL_UPDATE | 564 / 1,089 | 556 / 1,465 |
| REDIS_LUA | 1,107 / 1,571 | **44 / 71** |

### 해석
1. **네 전략 모두 정확히 100개.** 초과 판매·갱신 유실·503 모두 0.
2. **비관적 락이 가장 느리다 (NAIVE와 처리량이 같음).** 품절 요청조차 `FOR UPDATE` 줄을 선다. 재고 0인 걸 확인하려고 락을 기다리는 셈.
3. **낙관적 락은 중앙값(p50)과 처리량은 비관적 락보다 좋지만 꼬리(p95)가 가장 나쁘다.**
   - 재고가 0이 된 뒤에는 락 없는 SELECT만 보고 바로 품절 → 사실상 "품절 선체크"가 들어 있는 구조라 빠르다.
   - 재고가 남아 있던 구간에서는 모두가 충돌·재시도(약 909회)하며 4초 가까이 걸린 요청이 생긴다.
4. **조건부 UPDATE(+품절 선체크)가 DB 전략 중 가장 빠르고 꼬리도 가장 짧다.** 락은 UPDATE 순간에만, 품절은 락 없이.
   그래도 모든 요청이 커넥션 10개 줄(대기 189)을 서므로 p50이 0.5초 밑으로 안 내려간다.
5. **REDIS_LUA는 차원이 다르다: 처리량 약 4배, 품절 응답 44ms.** 품절 요청이 DB 커넥션을 아예 쓰지 않는다.
   p99(1.2초)는 전체의 2.5%인 **성공 100건**이 만든 꼬리다. 통과한 100명은 여전히 커넥션과 같은 행 UPDATE 줄을 선다 → Phase 4(비동기 기록) 주제.
6. 첫 실행(18:21, 워밍업 전) REDIS_LUA는 p95 470ms로 두 번째(79ms)보다 6배 느렸다 → **측정은 워밍업 후 값으로 비교한다.**

### 가설 검증
| 가설 | 결과 |
| --- | --- |
| DB 세 전략은 p95가 비슷할 것 | ❌ 1.3초 ~ 3.9초로 크게 다름. 락을 쥐는 시간과 "품절을 락 없이 판단하는가"가 차이를 만듦 |
| 낙관적 락이 가장 느리고 503이 나올 것 | 절반: p95는 가장 나쁘지만 처리량은 비관적 락보다 좋음. 503은 0 |
| Redis Lua는 TPS ≪ RPS, 가장 빠를 것 | ✅ 처리량 약 4배, 품절 p95 71ms |

### 더 해 볼 것
- ✅ 적용함: 조건부 UPDATE 앞 **품절 선체크** (위 표의 CONDITIONAL_UPDATE가 적용 버전)
  - "부족하다"는 스냅샷 판단은 믿어도 된다 (재고는 줄기만 함). "충분하다"는 판단은 UPDATE가 최종 결정.
  - 줄어드는 건 행 락 대기뿐, 커넥션 대기는 그대로.
- 비관적 락에도 같은 선체크를 넣으면 얼마나 좋아지는지
- `lab.optimistic.max-attempts=3`으로 줄이면 `STOCK_CONFLICT`가 나오기 시작하는지

### 추가 측정: 주문 성공 TPS (재고 4,000, 2026-12-17)

위 비교는 재고 100이라 대부분이 가벼운 품절(409) 응답이다. **판매 중 실제로 1초에 몇 건을 팔 수 있는지**는
재고를 주문 수만큼(4,000) 두고 모든 요청이 성공 경로를 타게 해서 따로 쟀다. (VUS 400, 4,000건, 레이트리밋 없음)

```bash
make load-order STRATEGY=<전략> VUS=400 ITERATIONS=4000 STOCK=4000 LABEL=capacity
```

| 전략 | 시간 | 성공(k6) | 503 | 응답 없음 | DB 주문 수 | **성공 TPS** | p50 | p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| PESSIMISTIC_LOCK | 49.8s | 3,765 | 235 | 0 | 3,765 | **약 76** | 4,904 | 5,826 |
| CONDITIONAL_UPDATE | 40.0s | 3,768 | 227 | 5 | 3,768 | **약 94** | 3,833 | 4,949 |
| REDIS_LUA | 44.5s | 4,000 | 0 | 0 | 4,000 | **약 90** | 4,365 | 4,723 |
| OPTIMISTIC_LOCK | 100.4s | 718 | 1 (+충돌 83) | **3,198** | **2,522** | **약 25** (DB 기준) | 9,999 | 10,003 |

(성공 TPS = 주문 수 ÷ 걸린 시간. 낙관적 락은 k6가 본 성공이 아니라 DB에 실제로 생긴 주문 수로 계산. 모두 정합성 ✅)

**1. 재고 100일 때의 순위와 다르다.** RPS로는 REDIS_LUA(2,335)가 조건부 UPDATE(597)의 4배였지만, **성공 TPS는 거의 같다(90 vs 94).**
REDIS_LUA도 Redis를 통과한 뒤에는 조건부 UPDATE와 **똑같은 DB 트랜잭션**(`UPDATE ... WHERE stock>=1` + `INSERT`)을 하기 때문이다.
Redis의 이점은 "품절 요청을 DB까지 안 보내는 것"이지, 파는 속도를 올려 주는 게 아니다.

**2. 조건부 UPDATE가 비관적 락보다 약 25% 빠르다.** 락을 쥔 채 하는 왕복이 `SELECT FOR UPDATE` 한 번만큼 적다.
그런데 겨우 25%다. → 락을 쥔 시간의 대부분이 왕복이 아니라 **커밋**(이 환경에선 커밋마다 디스크 fsync 2번, [실행 환경](../loadtest/results/ENVIRONMENT.md))이라는 뜻이다.
행 락은 커밋할 때까지 풀리지 않으므로, 어떤 전략이든 **한 행에 줄을 서는 한 "커밋 1번에 걸리는 시간"이 상한**이 된다.

**3. REDIS_LUA만 503이 0건이었다.** 원인은 아직 확인하지 않았다. (Redis를 거치는 시간만큼 DB 도착이 흩어졌을 가능성)

**4. 낙관적 락은 무너졌다. 그리고 "유령 주문"이 생겼다.**
- 경합이 심하면 재시도(최대 10번, 백오프)가 쌓여 요청 하나가 10초를 넘긴다 → k6가 10초에 포기(응답 없음 3,198건).
- 그런데 **서버는 계속 재시도해서 주문을 만들었다.** k6가 본 성공은 718건인데 DB 주문은 2,522건이다.
  약 1,800건은 **사용자는 실패로 봤는데 실제로는 주문이 된** 경우다.
- 클라이언트가 타임아웃으로 끊어도 서버 작업은 취소되지 않는다. 결제였다면 "실패했다고 다시 눌러서 두 번 결제"가 된다.
  → 해결: 서버 처리 시간 상한을 클라이언트 타임아웃보다 짧게, **멱등 키**(같은 요청은 한 번만 처리), 주문 상태 조회 API.

**TPS를 더 올리려면** (다음 후보)
- 커밋 비용 줄이기: MySQL fsync 설정 (`innodb_flush_log_at_trx_commit`, `sync_binlog`) — 대신 장애 시 최근 커밋 유실 위험
- 한 행에 줄 서지 않기: 재고를 여러 행으로 나누기, 또는 Redis에서 확정하고 DB 저장은 Kafka로 나중에 (Phase 4)

## ⚖️ 트레이드오프

| | 정합성 | 속도 (타임딜) | 구현 난이도 | 잘 맞는 곳 | 대가 |
| --- | --- | --- | --- | --- | --- |
| 비관적 락 | ✅ | 줄 1개 | 쉬움 (NAIVE에 FOR UPDATE만) | 충돌이 잦고, 읽은 값으로 복잡한 판단을 해야 할 때 | 락 대기 동안 **커넥션을 쥐고** 기다림. 여러 행을 잠그면 데드락 가능 |
| 낙관적 락 | ✅ | 느림 (재시도) | 중간 (재시도·백오프) | 충돌이 **드문** 수정 (프로필, 관리자 화면) | 경합이 심하면 재시도 폭주, 실패 응답 처리 필요 |
| 조건부 UPDATE | ✅ | 줄 1개, 락 시간 짧음 | 쉬움 | 규칙이 SQL 한 줄로 표현될 때 (재고, 잔액, 좌석) | 규칙이 복잡하면(1인 1개, 쿠폰 조합) 한 줄에 못 담음 |
| Redis Lua | ✅ (Redis 기준) | **가장 빠름**, DB 보호 | 어려움 | 트래픽이 몰리고 대부분이 거절되는 타임딜·선착순 | 재고가 **두 군데** → 어긋날 수 있음, Redis 장애 대비 필요 |

### Redis 전략이 아직 해결 못 한 것 (Phase 4로)
1. Redis 차감 성공 → **DB 저장 전에 앱이 죽으면**: Redis만 줄고 주문이 없습니다. 초과 판매가 아니라 **덜 팔리는** 쪽이라 상대적으로 안전하지만, 정산 배치나 이벤트 기록으로 맞춰야 합니다.
2. 성공 요청은 여전히 DB에 **같은 행 UPDATE**로 줄을 섭니다. Phase 4에서 Kafka로 넘겨 비동기로 기록하면 이 줄도 사라집니다.
3. Redis 재시작으로 키가 사라지면 DB 값으로 다시 채웁니다(`SET NX`). 이때 진행 중인 주문이 있으면 잠깐 어긋날 수 있습니다.

## 🎯 미션
1. `make load-compare`를 돌려 위 표를 채우고, 가설과 비교하기
2. Grafana **RPS vs TPS** 패널에서 REDIS_LUA일 때 주황 선(TPS)이 흰 선(RPS)보다 얼마나 낮은지 보기
3. `lab.optimistic.max-attempts`를 3, 30으로 바꿔 보고 성공·`STOCK_CONFLICT`·p99가 어떻게 바뀌는지 보기
4. (도전) 비관적 락에서 `innodb_lock_wait_timeout`을 1초로 줄이면 무슨 에러가 나는지, 몇 번으로 매핑해야 할지 생각하기

## 🎤 면접 질문
1. 비관적 락과 낙관적 락의 차이와, 타임딜 재고에 무엇을 쓰겠는가? 이유는?
2. `UPDATE ... WHERE stock >= 1`은 왜 동시성 문제가 없는가? (UPDATE의 X락 + 최신 값으로 WHERE 재평가 = current read)
3. 낙관적 락 재시도를 `@Transactional` 메서드 안에서 반복하면 왜 안 되는가? (REPEATABLE READ 스냅샷)
4. Redis Lua 스크립트는 왜 원자적인가? `GET` 후 `DECR`과 무엇이 다른가? 스크립트가 길면 어떤 문제가 있나?
5. Redis 재고와 DB 재고가 어긋나는 경우와 대처는?
6. 비관적 락에서 커넥션 풀 크기를 늘리면 빨라지는가? (같은 행에 줄 서는 건 그대로 → 대기자만 늘어남)
7. 재시도할 때 지터(무작위 대기)를 넣는 이유는?
