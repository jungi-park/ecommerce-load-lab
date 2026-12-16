# 자주 쓰는 명령 모음. `make help`로 목록 확인
STRATEGY ?= NAIVE
VUS ?= 200
ITERATIONS ?= 2000
STOCK ?= 100

.PHONY: help infra-up infra-up-kafka infra-up-search infra-down infra-clean metrics-reset run test load-order load-compare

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

load-order: ## 타임딜 주문 부하 (예: make load-order STRATEGY=NAIVE VUS=200)
	docker compose --profile k6 run --rm \
		-e STRATEGY=$(STRATEGY) -e VUS=$(VUS) -e ITERATIONS=$(ITERATIONS) -e STOCK=$(STOCK) \
		k6 run -o experimental-prometheus-rw /scripts/flash-sale-order.js

STRATEGIES ?= PESSIMISTIC_LOCK OPTIMISTIC_LOCK CONDITIONAL_UPDATE REDIS_LUA

load-compare: ## Phase 2 전략들을 같은 조건으로 차례로 실행 (사이에 20초 쉼)
	@for s in $(STRATEGIES); do \
		echo "\n########## $$s ##########"; \
		$(MAKE) --no-print-directory load-order STRATEGY=$$s || true; \
		sleep 20; \
	done
