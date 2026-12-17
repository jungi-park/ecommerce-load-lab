// 타임딜 대기열 시나리오 (Phase 3-B)
// - VUS명이 ITERATIONS명분의 손님을 나눠 맡는다. 손님 한 명 = "줄 서기(POST) → 결과가 나올 때까지 조회(GET)"
// - 동기 주문(flash-sale-order.js)과 같은 조건으로 돌려서 비교한다
//
// 실행: make load-queue BATCH=50                 (재고 100: 공정성·품절 확인)
//       make load-queue BATCH=50 STOCK=4000 LABEL=capacity   (성공 TPS 측정)
//       BATCH=1 → 묶지 않음 (한 명씩 커밋) = 비교 기준
//
// 보는 숫자
//   - 성공 TPS        : 성공 ÷ 걸린 시간. 동기 주문의 최대치(조건부 UPDATE 약 94)를 넘는가
//   - 결과까지 걸린 시간: 줄 선 순간부터 결과를 알게 된 순간까지 (조회 간격만큼, 최대 POLL_MAX_MS 늦게 알 수 있다)
//   - 공정성          : 성공한 번호표 중 가장 늦은 것 < 품절된 번호표 중 가장 이른 것 이면 "먼저 온 사람이 샀다"
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { textSummary } from 'https://jslib.k6.io/k6-summary/0.1.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const PRODUCT_ID = Number(__ENV.PRODUCT_ID || 1);
const STOCK = Number(__ENV.STOCK || 100);
const VUS = Number(__ENV.VUS || 400);
const ITERATIONS = Number(__ENV.ITERATIONS || 4000);
const PHASE = __ENV.PHASE || 'adhoc';
const LABEL = __ENV.LABEL || '';
const BATCH = Number(__ENV.BATCH || 50);      // 작업자가 한 번에 꺼낼 최대 인원
// 결과 조회 간격: POLL_MS에서 시작해 조회할 때마다 1.5배, 최대 POLL_MAX_MS (지수 백오프)
// 고정 200ms로 400명이 조회하면 초당 2,000번 → 작업자와 CPU를 다투고 조회가 타임아웃 났다 (처음 BATCH=1 실행)
const POLL_MS = Number(__ENV.POLL_MS || 200);
const POLL_MAX_MS = Number(__ENV.POLL_MAX_MS || 2000);
const WAIT_LIMIT_MS = 180_000;                // 이 시간 안에 결과가 안 나오면 포기 (타임아웃으로 셈)
const STRATEGY = `QUEUE_B${BATCH}`;           // 결과표에서 동기 주문 전략들과 나란히 보이도록

const accepted = new Counter('queue_accepted');         // 202 줄 서기 성공
const entrySoldOut = new Counter('queue_entry_sold_out'); // 409 입구에서 바로 품절 (줄도 못 섬)
const success = new Counter('orders_created');          // 결과 SUCCESS (동기 주문 결과와 같은 이름으로 맞춤)
const decidedSoldOut = new Counter('queue_decided_sold_out'); // 줄 섰지만 차례가 왔을 때 재고가 없음
const timeout = new Counter('queue_timeout');           // WAIT_LIMIT_MS 안에 결과 못 받음
const failed = new Counter('orders_failed');            // 그 외 (500, 연결 실패 등)
const polls = new Counter('queue_polls');               // 결과 조회 요청 수 (폴링 부하)
const pollErrors = new Counter('queue_poll_errors');    // 조회가 실패/타임아웃 → 손님은 포기하지 않고 다시 조회

const enqueueDuration = new Trend('queue_enqueue_duration', true);  // 줄 서기 응답 (Redis만)
const timeToResult = new Trend('queue_time_to_result', true);       // 줄 선 순간 → 결과를 안 순간
// 공정성 확인용: 번호표 번호를 값으로 넣고 max/min만 본다
const successTicket = new Trend('queue_success_ticket');
const soldOutTicket = new Trend('queue_sold_out_ticket');

export const options = {
  scenarios: {
    flash_sale_queue: { executor: 'shared-iterations', vus: VUS, iterations: ITERATIONS, maxDuration: '5m' },
  },
  tags: { strategy: STRATEGY },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_duration{name:enqueue}': ['p(99)<1000'], // 줄 서기는 DB를 안 타니 항상 빨라야 한다
    orders_failed: ['count==0'],
    queue_timeout: ['count==0'],
  },
};

const json = { headers: { 'Content-Type': 'application/json' } };

export function setup() {
  const health = http.get(`${BASE_URL}/actuator/health`, { timeout: '3s' });
  if (health.status !== 200) fail(`앱에 접속할 수 없습니다 (${BASE_URL}). status=${health.status} error=${health.error}`);
  // 재고·주문·대기열 초기화
  const res = http.post(`${BASE_URL}/lab/products/${PRODUCT_ID}/reset?stock=${STOCK}`);
  check(res, { 'reset ok': (r) => r.status === 200 });
  // 레이트리밋은 끈다 (대기열만 본다). 작업자 묶음 크기를 이번 조건으로
  const rl = http.put(`${BASE_URL}/lab/rate-limit`, JSON.stringify({ enabled: false }), json);
  const q = http.put(`${BASE_URL}/lab/queue`, JSON.stringify({ batchSize: BATCH }), json);
  if (rl.status !== 200 || q.status !== 200) fail(`설정 실패 rate-limit=${rl.status} queue=${q.status} ${q.body}`);
}

export default function () {
  const userId = Math.floor(Math.random() * 1_000_000_000) + 1; // 매번 다른 사람 (같으면 중복 접수로 원래 번호표를 받음)
  const started = Date.now();

  // ① 줄 서기
  const res = http.post(`${BASE_URL}/queue/orders`, JSON.stringify({ userId, productId: PRODUCT_ID, quantity: 1 }),
    { ...json, tags: { name: 'enqueue' }, timeout: '10s', responseCallback: http.expectedStatuses(200, 202, 409) });
  enqueueDuration.add(res.timings.duration);
  if (res.status === 409) { entrySoldOut.add(1); return; }
  if (res.status !== 202 && res.status !== 200) {
    failed.add(1);
    console.warn(`줄 서기 실패: status=${res.status} error=${res.error || '-'}`);
    return;
  }
  accepted.add(1);
  const ticketId = res.json('ticketId');

  // ② 결과가 나올 때까지 조회. 간격은 점점 늘린다 (오래 기다릴 사람일수록 덜 자주 묻는다)
  let interval = POLL_MS;
  while (Date.now() - started < WAIT_LIMIT_MS) {
    sleep(interval / 1000);
    interval = Math.min(POLL_MAX_MS, interval * 1.5);
    const t = http.get(`${BASE_URL}/queue/tickets/${ticketId}`,
      { tags: { name: 'ticket' }, timeout: '10s', responseCallback: http.expectedStatuses(200) });
    polls.add(1);
    // 조회 실패는 주문 실패가 아니다 (번호표는 여전히 줄에 있다) → 기록만 하고 다시 조회
    if (t.status !== 200) { pollErrors.add(1); continue; }
    const status = t.json('status');
    if (status === 'WAITING') continue;
    timeToResult.add(Date.now() - started);
    if (status === 'SUCCESS') { success.add(1); successTicket.add(ticketId); }
    else { decidedSoldOut.add(1); soldOutTicket.add(ticketId); }
    return;
  }
  timeout.add(1);
}

export function teardown() {
  const r = fetchReport();
  if (!r) return console.error('정합성 리포트를 받지 못했습니다');
  console.log(`\n================ 정합성 리포트 [${STRATEGY}] ================`);
  console.log(`초기 재고 ${r.initialStock} / 주문 ${r.orderCount} / DB 재고 ${r.currentStock} / 초과 판매 ${r.oversold} / 갱신 유실 ${r.lostUpdates}`);
  console.log(`정합성             : ${r.consistent ? '✅ OK' : '❌ 깨짐'}`);
  console.log('==========================================================\n');
}

// ───────────────────────── 결과 파일 저장 ─────────────────────────
// 동기 주문과 같은 필드(created/soldOut/latencyMs...)로 저장해서 결과표에 나란히 나오게 하고, 대기열 전용 숫자는 queue에 담는다
export function handleSummary(data) {
  const report = fetchReport();
  const row = toRow(data, report);
  const stamp = row.time.slice(0, 10).replace(/-/g, '') + '-' + row.time.slice(11).replace(/:/g, '');
  const name = `${PHASE}_${stamp}_${STRATEGY}_vus${VUS}${LABEL ? '_' + LABEL : ''}`;
  return {
    stdout: textSummary(data, { indent: ' ', enableColors: true }),
    [`/results/${name}.md`]: toMarkdown(row),
    [`/results/${name}.json`]: JSON.stringify(row, null, 2),
  };
}

// 긴 실행(BATCH=1, 2분 이상) 뒤 결과 파일에만 리포트가 빠진 적이 있어 3번까지 다시 시도하고, 실패하면 이유를 남긴다
function fetchReport() {
  for (let i = 0; i < 3; i++) {
    const res = http.get(`${BASE_URL}/lab/products/${PRODUCT_ID}/report?initialStock=${STOCK}`, { timeout: '10s' });
    if (res.status === 200) return res.json();
    console.warn(`정합성 리포트 조회 실패 (${i + 1}/3): status=${res.status} error=${res.error || '-'}`);
    sleep(1);
  }
  return null;
}

function kstNow() {
  return new Date(Date.now() + 9 * 3600 * 1000).toISOString().replace('T', ' ').slice(0, 19);
}

function toRow(data, report) {
  const m = data.metrics;
  const v = (k) => (m[k] || {}).values || {};
  const count = (k) => (m[k] ? m[k].values.count : 0);
  const ms = (x) => (x === undefined ? null : Math.round(x));
  const lat = (t) => ({ avg: ms(t.avg), min: ms(t.min), p50: ms(t.med), p90: ms(t['p(90)']), p95: ms(t['p(95)']), p99: ms(t['p(99)']), max: ms(t.max) });
  const failedThresholds = Object.entries(m)
    .flatMap(([metric, x]) => Object.entries(x.thresholds || {}).filter(([, t]) => !t.ok).map(([expr]) => `${metric} ${expr}`));
  const durationSec = Math.round(data.state.testRunDurationMs / 100) / 10;
  const created = count('orders_created');
  const maxSuccess = v('queue_success_ticket').max;
  const minSoldOut = v('queue_sold_out_ticket').min;
  return {
    time: kstNow(),
    phase: PHASE,
    label: LABEL,
    strategy: STRATEGY,
    vus: VUS,
    iterations: ITERATIONS,
    stock: STOCK,
    durationSec,
    rps: Math.round(m.http_reqs.values.rate), // 조회(폴링) 요청 포함
    created,
    soldOut: count('queue_entry_sold_out') + count('queue_decided_sold_out'),
    unavailable: 0,
    conflict: 0,
    failed: count('orders_failed') + count('queue_timeout'),
    failedNoResponse: 0,
    rateLimited: 0,
    rateLimit: null,
    // 결과표의 응답시간 = 손님이 결과를 알게 되기까지 걸린 시간
    latencyMs: lat(v('queue_time_to_result')),
    servedLatencyMs: (({ p50, p95, p99, max }) => ({ p50, p95, p99, max }))(lat(v('queue_time_to_result'))),
    queue: {
      batchSize: BATCH,
      pollMs: POLL_MS,
      accepted: count('queue_accepted'),
      entrySoldOut: count('queue_entry_sold_out'),
      decidedSoldOut: count('queue_decided_sold_out'),
      timeout: count('queue_timeout'),
      polls: count('queue_polls'),
      pollErrors: count('queue_poll_errors'),
      pollMaxMs: POLL_MAX_MS,
      successTps: Math.round((created / durationSec) * 10) / 10,
      enqueueLatencyMs: lat(v('http_req_duration{name:enqueue}')),
      // 공정성: 성공 번호표 최대 < 품절 번호표 최소 (둘 중 하나가 없으면 판단 불가 = null)
      maxSuccessTicket: maxSuccess ?? null,
      minSoldOutTicket: minSoldOut ?? null,
      fair: maxSuccess === undefined || minSoldOut === undefined ? null : maxSuccess < minSoldOut,
    },
    consistency: report,
    thresholdsPassed: failedThresholds.length === 0,
    failedThresholds,
  };
}

function toMarkdown(r) {
  const c = r.consistency;
  const q = r.queue;
  const l = r.latencyMs;
  const e = q.enqueueLatencyMs;
  return `# ${r.strategy}${r.label ? ` (${r.label})` : ''} — ${r.phase}

- 실행 시각: ${r.time} (KST)
- 조건: VUS ${r.vus}, 손님 ${r.iterations}명, 재고 ${r.stock}, 묶음 최대 ${q.batchSize}건, 조회 간격 ${q.pollMs}→최대 ${q.pollMaxMs}ms
- 걸린 시간: ${r.durationSec}초, 요청 ${r.rps} req/s (조회 포함)
- **성공 TPS: ${q.successTps}** (성공 ÷ 걸린 시간)

## 결과
| 줄 서기 성공(202) | 입구 품절(409) | 성공 | 차례 왔는데 품절 | 타임아웃 | 실패 | 조회 요청 수 | 조회 실패 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| ${q.accepted} | ${q.entrySoldOut} | ${r.created} | ${q.decidedSoldOut} | ${q.timeout} | ${r.failed - q.timeout} | ${q.polls} | ${q.pollErrors} |

## 공정성 (먼저 온 사람이 샀나)
- 성공한 번호표 중 가장 늦은 것: ${q.maxSuccessTicket ?? '-'}
- 품절된 번호표 중 가장 이른 것: ${q.minSoldOutTicket ?? '-'}
- 판정: ${q.fair === null ? '판단 불가 (한쪽이 없음)' : q.fair ? '✅ 먼저 줄 선 사람만 샀다' : '❌ 뒤에 선 사람이 앞사람보다 먼저 샀다'}

## 시간 (ms)
| 구분 | avg | p50 | p90 | p95 | p99 | max |
| --- | --- | --- | --- | --- | --- | --- |
| 줄 서기 응답 (POST) | ${e.avg} | ${e.p50} | ${e.p90} | ${e.p95} | ${e.p99} | ${e.max} |
| 결과를 알기까지 | ${l.avg} | ${l.p50} | ${l.p90} | ${l.p95} | ${l.p99} | ${l.max} |

## 정합성
${c ? `| 주문 수 | DB 재고 | 초과 판매 | 갱신 유실 | 정합성 |
| --- | --- | --- | --- | --- |
| ${c.orderCount} | ${c.currentStock} | ${c.oversold} | ${c.lostUpdates} | ${c.consistent ? '✅' : '❌'} |` : '리포트를 받지 못함'}

## 목표(thresholds)
${r.thresholdsPassed ? '✅ 모두 통과' : r.failedThresholds.map((t) => `- ❌ ${t}`).join('\n')}

## 메모
<!-- 관찰한 것, Grafana에서 본 것, 다음에 해 볼 것 -->
`;
}
