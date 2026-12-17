# 자주 쓰는 명령 모음. `make help`로 목록 확인
STRATEGY ?= NAIVE
VUS ?= 200
ITERATIONS ?= 2000
STOCK ?= 100
# 결과 파일 묶음 이름. 다음 단계로 넘어갈 때 바꾼다 (make load-order PHASE=phase3 처럼 덮어써도 됨)
PHASE ?= phase3
LABEL ?=
# Phase 3: 레이트리밋(입구 통) "용량/초당충전", 비우면 끔 (예: RATE_LIMIT=50/250)
RATE_LIMIT ?=
# Phase 3-B: 대기열 작업자가 한 번에 꺼낼 최대 인원 (1 = 묶지 않음)
BATCH ?= 50
POLL_MS ?= 200
POLL_MAX_MS ?= 2000

.PHONY: help infra-up infra-up-kafka infra-up-search infra-down infra-clean metrics-reset run test load-order load-queue load-compare results env

help:
	@grep -E '^[a-z-]+:.*##' Makefile | awk -F':.*## ' '{printf "  %-18s %s\n", $$1, $$2}'

infra-up: ## MySQL, Redis, Prometheus, Grafana 실행
	docker compose up -d mysql redis prometheus grafana

infra-up-kafka: ## + Kafka, Kafka UI (Phase 4)
	docker compose --profile kafka up -d

infra-up-search: ## + Elasticsearch(nori) (Phase 6)
	docker compose --profile search up -d --build

infra-down: ## 컨테이너 중지 (데이터 유지)
	docker compose --profile kafka --profile search down

infra-clean: ## 컨테이너 + 데이터 볼륨 삭제
	docker compose --profile kafka --profile search down -v

metrics-reset: ## Prometheus에 쌓인 지표 기록 전부 삭제 (Grafana 그래프 초기화)
	docker compose rm -sfv prometheus
	docker compose up -d prometheus

run: ## Spring 앱 실행 (localhost:8080)
	./gradlew bootRun

test: ## 테스트
	./gradlew test

load-order: ## 타임딜 주문 부하 + 결과 파일 저장 (예: make load-order STRATEGY=PESSIMISTIC_LOCK RATE_LIMIT=50/250 LABEL=메모)
	@mkdir -p loadtest/results/runs
	@docker compose --profile k6 run --rm \
		-e STRATEGY=$(STRATEGY) -e VUS=$(VUS) -e ITERATIONS=$(ITERATIONS) -e STOCK=$(STOCK) \
		-e PHASE=$(PHASE) -e LABEL=$(LABEL) \
		-e RATE_LIMIT=$(RATE_LIMIT) \
		k6 run -o experimental-prometheus-rw /scripts/flash-sale-order.js; \
	status=$$?; python3 loadtest/results/build_index.py; exit $$status

load-queue: ## 대기열 주문 부하 + 결과 파일 저장 (예: make load-queue BATCH=50 STOCK=4000 LABEL=capacity)
	@mkdir -p loadtest/results/runs
	@docker compose --profile k6 run --rm \
		-e VUS=$(VUS) -e ITERATIONS=$(ITERATIONS) -e STOCK=$(STOCK) \
		-e PHASE=$(PHASE) -e LABEL=$(LABEL) -e BATCH=$(BATCH) -e POLL_MS=$(POLL_MS) -e POLL_MAX_MS=$(POLL_MAX_MS) \
		k6 run -o experimental-prometheus-rw /scripts/flash-sale-queue.js; \
	status=$$?; python3 loadtest/results/build_index.py; exit $$status

results: ## 결과 비교표(loadtest/results/README.md) 다시 만들기
	@python3 loadtest/results/build_index.py

env: ## 실행 환경(PC 사양, Docker 자원, 컨테이너, DB 설정)을 loadtest/results/ENVIRONMENT.md로 기록
	@bash loadtest/results/capture_env.sh

STRATEGIES ?= PESSIMISTIC_LOCK OPTIMISTIC_LOCK CONDITIONAL_UPDATE REDIS_LUA

load-compare: ## 전략들을 같은 조건으로 차례로 실행 (사이에 20초 쉼, PHASE=phase2로 Phase 2 재측정)
	@for s in $(STRATEGIES); do \
		echo "\n########## $$s ##########"; \
		$(MAKE) --no-print-directory load-order STRATEGY=$$s || true; \
		sleep 20; \
	done
