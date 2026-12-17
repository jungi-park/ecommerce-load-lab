# Grafana 대시보드 JSON 생성기. 패널을 고칠 때는 이 파일을 수정하고 다시 생성한다.
# 사용: python3 infra/grafana/generate_dashboard.py infra/grafana/dashboards/load-lab.json
# (Grafana가 10초 안에 파일 변경을 자동으로 다시 읽는다)
import json, sys
APP='{application="ecommerce-load-lab", uri!~"/actuator.*"}'
panels=[]
def ts(title, targets, x, y, w=12, h=8, unit="short", calcs=("max","mean")):
    panels.append({"type":"timeseries","title":title,"datasource":{"type":"prometheus","uid":"prometheus"},
      "gridPos":{"x":x,"y":y,"w":w,"h":h},
      "fieldConfig":{"defaults":{"unit":unit},"overrides":[]},
      "options":{"legend":{"displayMode":"table","placement":"right","calcs":list(calcs)},"tooltip":{"mode":"multi"}},
      "targets":[{"refId":chr(65+i),"expr":e,"legendFormat":l} for i,(e,l) in enumerate(targets)]})
def row(title,y):
    panels.append({"type":"row","title":title,"collapsed":False,"gridPos":{"x":0,"y":y,"w":24,"h":1},"panels":[]})
row("HTTP (앱이 받은 요청)",0)
ts("RPS (주소별, 상태 합산)",[
 (f'sum(rate(http_server_requests_seconds_count{APP}[30s]))',"전체"),
 (f'sum by (method, uri) (rate(http_server_requests_seconds_count{APP}[30s]))',"{{method}} {{uri}}")],0,1,unit="reqps")
panels[-1]["fieldConfig"]["overrides"]=[{"matcher":{"id":"byName","options":"전체"},
 "properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"white"}}]}]
panels[-1]["description"]="주소(uri)별 초당 HTTP 요청 수(RPS). 응답 코드(201/409/503 등)를 모두 합친 값이다. DB 트랜잭션 수(TPS)는 아래 'RPS vs TPS' 패널, 성공한 주문만은 '주문 결과/초' 패널을 본다."
ts("RPS (주소·상태별)",[
 (f'sum(rate(http_server_requests_seconds_count{APP}[30s]))',"전체"),
 (f'sum by (method, uri, status) (rate(http_server_requests_seconds_count{APP}[30s]))',"{{method}} {{uri}} {{status}}")],12,1,unit="reqps")
panels[-1]["fieldConfig"]["overrides"]=[{"matcher":{"id":"byName","options":"전체"},
 "properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"white"}}]}]
ts("응답시간 p50 / p95 / p99 (서버 측)",[
 (f'histogram_quantile(0.50, sum by (le, uri) (rate(http_server_requests_seconds_bucket{APP}[30s])))',"p50 {{uri}}"),
 (f'histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{APP}[30s])))',"p95 {{uri}}"),
 (f'histogram_quantile(0.99, sum by (le, uri) (rate(http_server_requests_seconds_bucket{APP}[30s])))',"p99 {{uri}}")],0,9,unit="s")
ts("RPS vs TPS (HTTP 요청 vs DB 트랜잭션)",[
 (f'sum(rate(http_server_requests_seconds_count{APP}[30s]))',"RPS: HTTP 요청/s"),
 ('sum(rate(lab_db_transactions_total[30s]))',"TPS: DB 트랜잭션/s (커밋+롤백+시작실패)"),
 ('sum by (result) (rate(lab_db_transactions_total[30s]))',"TPS · {{result}}")],12,9,unit="ops")
panels[-1]["fieldConfig"]["overrides"]=[
 {"matcher":{"id":"byName","options":"RPS: HTTP 요청/s"},"properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"white"}}]},
 {"matcher":{"id":"byName","options":"TPS: DB 트랜잭션/s (커밋+롤백+시작실패)"},"properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"orange"}}]}]
panels[-1]["description"]="RPS는 HTTP 요청 수, TPS는 새로 시작된 DB 트랜잭션 수(lab_db_transactions_total). Phase 1은 주문 1건 = 트랜잭션 1번이라 두 선이 거의 겹친다. 캐시·Redis를 쓰면 TPS가 RPS보다 낮아지고, 한 요청에서 여러 번 커밋하면 높아진다. rollback = 품절 등 예외, begin_failed = 커넥션을 못 받아 시작도 못 함(503)."
_shift_from=len(panels)
row("주문 결과 (비즈니스 지표)",9)
ts("주문 결과/초 (strategy, result)",[('sum by (strategy, result) (rate(lab_orders_total[30s]))',"{{strategy}} {{result}}")],0,10,unit="ops")
ts("주문 결과 (최근 1분 증가량)",[
 ('sum(increase(lab_orders_total[1m]))',"전체"),
 ('sum by (strategy, result) (increase(lab_orders_total[1m]))',"{{strategy}} {{result}}")],12,10,calcs=("max",))
panels[-1]["fieldConfig"]["overrides"]=[{"matcher":{"id":"byName","options":"전체"},
 "properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"white"}}]}]
panels[-1]["fieldConfig"]["defaults"]["decimals"]=0
panels[-1]["description"]="각 시점에서 직전 1분 동안 늘어난 주문 수. 실행 1번(16초)이 끝나면 약 1분 동안 같은 높이의 산으로 보이고, 산의 최고점(Max)이 그 실행의 건수다. 앱 재시작으로 카운터가 0이 되어도 increase()가 보정한다. Prometheus가 구간 끝을 추정(외삽)하므로 정확히 4000이 아니라 조금 다를 수 있다."
ts("낙관적 락 재시도/초 (OPTIMISTIC_LOCK)",[('sum(rate(lab_optimistic_retries_total[30s]))',"재시도/s"),
 ('sum(rate(lab_orders_total{strategy="OPTIMISTIC_LOCK", result="success"}[30s]))',"성공/s")],0,18,w=24,h=6,unit="ops")
panels[-1]["description"]="성공 1건을 위해 몇 번 다시 시도했나. 재시도가 성공보다 훨씬 많으면 경합이 심해 낙관적 락이 맞지 않는 곳이다."
_shift2_from=len(panels)
row("DB 커넥션 풀 (HikariCP)",18)
ts("커넥션 active / idle / pending",[
 ('sum(hikaricp_connections_active{application="ecommerce-load-lab"})',"active"),
 ('sum(hikaricp_connections_idle{application="ecommerce-load-lab"})',"idle"),
 ('sum(hikaricp_connections_pending{application="ecommerce-load-lab"})',"pending (기다리는 스레드)"),
 ('max(hikaricp_connections_max{application="ecommerce-load-lab"})',"max")],0,19)
ts("커넥션 획득 대기시간 / 타임아웃",[
 ('rate(hikaricp_connections_acquire_seconds_sum[30s]) / rate(hikaricp_connections_acquire_seconds_count[30s])',"평균 획득 대기(s)"),
 ('rate(hikaricp_connections_timeout_total[30s])',"timeout/s")],12,19)
row("JVM / Tomcat",27)
ts("스레드 (JVM live, Tomcat busy)",[
 ('jvm_threads_live_threads{application="ecommerce-load-lab"}',"jvm live"),
 ('tomcat_threads_busy_threads{application="ecommerce-load-lab"}',"tomcat busy"),
 ('tomcat_threads_config_max_threads{application="ecommerce-load-lab"}',"tomcat max")],0,28)
ts("Heap 사용량 / GC 정지",[
 ('sum(jvm_memory_used_bytes{application="ecommerce-load-lab", area="heap"})',"heap used"),
 ('rate(jvm_gc_pause_seconds_sum[30s])',"gc pause s/s {{gc}}")],12,28,unit="bytes")
row("k6 (클라이언트가 체감한 값)",36)
K6='{name="place_order"}'
ts("k6 가상 사용자 수 / 주문 요청 수",[
 ('sum by (strategy) (k6_vus)',"동시 사용자(VU) [{{strategy}}]"),
 (f'sum by (strategy) (rate(k6_http_reqs_total{K6}[30s]))',"주문 요청/s [{{strategy}}]")],0,37)
ts("k6 주문 응답시간 (클라이언트 측) — 201 성공 / 409 품절",[
 (f'k6_http_req_duration_p50{{name="place_order", status=~"201|409"}}',"p50 · {{status}} [{{strategy}}]"),
 (f'k6_http_req_duration_p95{{name="place_order", status=~"201|409"}}',"p95 · {{status}} [{{strategy}}]"),
 (f'k6_http_req_duration_p99{{name="place_order", status=~"201|409"}}',"p99 · {{status}} [{{strategy}}]"),
 (f'k6_http_req_duration_max{{name="place_order", status=~"201|409"}}',"max · {{status}} [{{strategy}}]")],12,37,unit="s")
row("레이트리밋 (Phase 3)",45)
ts("레이트리밋 판정/초",[
 ('sum(rate(lab_ratelimit_total[30s]))',"전체 판정"),
 ('sum by (result) (rate(lab_ratelimit_total[30s]))',"{{result}}")],0,46,unit="ops")
panels[-1]["fieldConfig"]["overrides"]=[{"matcher":{"id":"byName","options":"전체 판정"},
 "properties":[{"id":"custom.lineWidth","value":3},{"id":"color","value":{"mode":"fixed","fixedColor":"white"}}]}]
panels[-1]["description"]="allowed = 통과해서 주문 로직으로 감, rejected = 입구 통이 비어 429, redis_error = Redis 장애로 검사 못 하고 통과시킴(fail-open). allowed가 설정한 초당 충전량(예: 250) 근처에서 평평하면 레이트리밋이 일하는 중이다. 꺼져 있으면 아무것도 기록하지 않는다."
ts("주문 응답 상태별 /초 (/orders)",[
 ('sum by (status) (rate(http_server_requests_seconds_count{application="ecommerce-load-lab", uri="/orders"}[30s]))',"{{status}}")],12,46,unit="reqps")
panels[-1]["description"]="429가 늘면서 503(커넥션 못 받음)이 줄어드는지 본다. 빨리 거절(429, 수 ms)하는 것이 늦게 실패(503, 3초 대기)하는 것보다 서버에도 사용자에게도 낫다."
row("대기열 (Phase 3-B)",54)
ts("대기열: 줄 서기 / 결과 확정 /초",[
 ('sum by (result) (rate(lab_queue_enqueue_total[30s]))',"접수 {{result}}"),
 ('sum by (result) (rate(lab_queue_decided_total[30s]))',"확정 {{result}}")],0,55,w=8,unit="ops")
panels[-1]["description"]="접수 accepted = 줄 섬, sold_out = 입구에서 바로 409, duplicate = 같은 사람이 또 누름. 확정 success = 주문 생성(= 대기열의 성공 TPS), sold_out = 차례가 왔는데 재고 없음. 확정 success가 평평하게 유지되는 높이가 이 방식의 처리량이다."
ts("기다리는 사람 수",[('max(lab_queue_waiting)',"줄 길이")],8,55,w=8)
panels[-1]["description"]="지금 줄에 서 있는 사람 수. 접수가 처리보다 빠르면 늘고, 몰림이 끝나면 처리 속도로 줄어든다. 기울기 = 처리 속도."
ts("묶음 크기 · 결과까지 대기",[
 ('sum(rate(lab_queue_batch_size_sum[30s])) / sum(rate(lab_queue_batch_size_count[30s]))',"평균 묶음 크기"),
 ('histogram_quantile(0.99, sum by (le) (rate(lab_queue_wait_seconds_bucket[30s])))',"대기 p99 (초)"),
 ('histogram_quantile(0.99, sum by (le) (rate(lab_queue_batch_duration_seconds_bucket[30s])))',"묶음 처리 p99 (초)")],16,55,w=8)
panels[-1]["description"]="평균 묶음 크기: 몰릴 때 설정값(예: 50)에 가깝고 한가하면 1. 대기 p99: 줄 선 순간부터 결과 확정까지(폴링 간격 제외). 묶음 처리 p99: 묶음 1개의 DB 트랜잭션 + Redis 기록 시간 — 묶음이 커져도 이 값이 크게 안 늘면 커밋 비용을 나눠 내고 있다는 뜻."
for _p in panels[_shift_from:]: _p["gridPos"]["y"]+=8
for _p in panels[_shift2_from:]: _p["gridPos"]["y"]+=6
dash={"uid":"load-lab","title":"Load Lab - 한눈에 보기","timezone":"browser","refresh":"5s",
 "time":{"from":"now-15m","to":"now"},"schemaVersion":39,"panels":panels,"tags":["load-lab"]}
json.dump(dash, open(sys.argv[1],"w"), ensure_ascii=False, indent=2)
