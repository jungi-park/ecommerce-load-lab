# Phase 0 — 인프라와 관측: "재지 못하면 고칠 수 없다"

## 🧒 어린이 설명

병원에 가면 의사 선생님이 먼저 **체온계**를 꽂아요. 열이 몇 도인지 모르면 약을 줘도 나았는지 알 수가 없거든요.
서버도 똑같아요. 고치기 전에 **체온계(Prometheus)** 와 **체온 그래프(Grafana)** 부터 달고,
일부러 **감기 바이러스(k6 부하)** 를 넣어 봅니다.

## 🗺️ 그림으로 보기

### 아키텍처
```mermaid
flowchart LR
    subgraph Host["내 노트북 (호스트)"]
        App["Spring 앱 :8080<br/>Actuator /actuator/prometheus"]
    end
    subgraph Docker["Docker Desktop VM"]
        K6["k6<br/>부하 발생기"]
        MySQL[("MySQL :3307")]
        Redis[("Redis")]
        Prom["Prometheus"]
        Graf["Grafana :3000"]
    end
    K6 -- "HTTP 요청" --> App
    App --> MySQL
    App --> Redis
    Prom -- "5초마다 수집(scrape)" --> App
    K6 -- "remote write<br/>클라이언트 측 응답시간" --> Prom
    Graf -- "5초마다 조회" --> Prom
```

### 시간 흐름: 요청 하나가 그래프에 뜨기까지
```mermaid
sequenceDiagram
    autonumber
    participant K as k6
    participant A as Spring 앱
    participant P as Prometheus
    participant G as Grafana
    K->>A: POST /orders (t=0)
    Note over A: 서버 측 시간은 Tomcat 스레드가<br/>요청을 잡은 순간부터 잰다<br/>(입구 대기는 안 보임)
    A-->>K: 201 (t=수 ms~수 초)
    Note over K: 클라이언트 측 시간 = 입구 대기 포함
    K->>P: remote write (실행 중 계속)
    P->>A: scrape (최대 5초 뒤)
    A-->>P: 히스토그램 버킷 카운트
    G->>P: 쿼리 (최대 5초 뒤)
    Note over G: 요청부터 그래프까지 최대 약 10초<br/>1~3초짜리 실험은 점 1~2개로 뭉개진다<br/>→ 짧은 실험은 k6 결과 파일로 본다
```

## 🔧 무엇을 만들었나

| 구성 | 위치 | 역할 |
| --- | --- | --- |
| Docker Compose | `docker-compose.yml` | MySQL(3307), Redis, Prometheus, Grafana / Kafka·ES는 profile로 분리 |
| Actuator + Micrometer | `application.yml` `management.*` | `/actuator/prometheus`로 지표 노출, **http 요청 히스토그램 활성화** |
| Prometheus | `infra/prometheus/prometheus.yml` | 5초마다 앱 지표 수집 + k6 결과를 remote write로 받음 |
| Grafana | `infra/grafana/` | 대시보드 자동 등록: http://localhost:3000 → *Load Lab - 한눈에 보기* |
| k6 | `loadtest/k6/`, `make load-order` | Docker로 실행(설치 불필요), 결과를 Prometheus로 전송 |

## ⚖️ 트레이드오프

### 1. 평균 대신 p95 / p99 — 히스토그램을 켠 이유
- 🧒 반 친구 10명 중 9명은 1분 만에 급식을 받고, 1명은 30분을 기다렸어요. **평균은 약 4분**이라 "괜찮네?" 싶지만, 그 1명은 엄청 화가 났죠. p99는 **"가장 오래 기다린 사람들"** 을 보는 숫자예요.
- 얻은 것: 느린 꼬리(tail latency)를 볼 수 있음.
- 잃은 것: 히스토그램 버킷 수만큼 시계열이 늘어남(uri × status × 버킷 ~70개). 운영에서는 필요한 API만 켜거나 `slo` 버킷만 둔다.
- 주의: **p99는 서버별로 평균 낼 수 없다.** 그래서 서버가 계산한 percentile이 아니라 버킷을 모아서 `histogram_quantile`로 계산한다.

### 2. 서버 측 vs 클라이언트(k6) 측 응답시간을 둘 다 보는 이유
- 서버 지표는 "요청이 Tomcat 스레드에 들어온 뒤"부터 잰다. **accept 큐에서 기다린 시간은 서버 지표에 안 보인다.**
- 그래서 대시보드에 둘 다 놓고, 둘의 차이가 크면 "서버 입구에서 줄 서 있다"고 판단한다.

### 3. 앱은 호스트에서, 인프라는 Docker에서
- 얻은 것: 코드 수정 → 재시작이 빠름, IDE 디버깅 가능.
- 잃은 것: 노트북 CPU를 k6·MySQL과 나눠 쓰므로 **절대 수치는 운영과 다르다.** 이 프로젝트의 숫자는 "같은 환경에서 전략 A vs B의 **상대 비교**"로만 쓴다. (면접에서도 그렇게 말할 것)

### 4. Kafka·ES는 profile로 분리
- Docker 메모리 8GB에서 전부 띄우면 측정 자체가 흔들린다. 필요한 Phase에서만 띄운다.

### 5. 스키마는 Flyway, `ddl-auto: validate`
- 인덱스·컬럼 변경을 SQL 파일로 남겨 **"왜 이 인덱스를 만들었나"** 를 버전으로 추적. 블루그린 배포의 확장-축소(expand-contract) 마이그레이션과도 연결된다.

## 🎤 면접 꼬리질문
1. 평균 응답시간만 보면 놓치는 것은? p99를 여러 서버에서 합치려면?
2. Prometheus는 pull 방식인데, k6 결과는 왜 push(remote write)로 받았나? (짧게 끝나는 배치/테스트는 긁어갈 틈이 없다)
3. 노트북에서 잰 TPS를 운영 용량 산정에 써도 되나?
