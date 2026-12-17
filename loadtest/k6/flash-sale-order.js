// 타임딜 주문 폭주 시나리오
// - 재고 STOCK개 상품에 VUS명이 동시에 ITERATIONS번 주문을 시도한다.
// - 끝나면 서버에 정합성 리포트를 요청해 초과 판매/갱신 유실을 출력한다.
//
// 실행: make load-order STRATEGY=NAIVE
//       (전략: NAIVE, PESSIMISTIC_LOCK, OPTIMISTIC_LOCK, CONDITIONAL_UPDATE, REDIS_LUA)
//       make load-compare  → 네 전략을 차례로
// Phase 3 옵션
//   RATE_LIMIT=50/250  레이트리밋(입구 통): 용량 50, 초당 250개 충전. 비우면 끔
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';
// 기본 요약(터미널 출력)을 그대로 쓰기 위한 k6 공식 라이브러리
import { textSummary } from 'https://jslib.k6.io/k6-summary/0.1.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const STRATEGY = __ENV.STRATEGY || 'NAIVE';
const PRODUCT_ID = Number(__ENV.PRODUCT_ID || 1);
const STOCK = Number(__ENV.STOCK || 100);
const VUS = Number(__ENV.VUS || 200);
const ITERATIONS = Number(__ENV.ITERATIONS || 2000);
const PHASE = __ENV.PHASE || 'adhoc';   // 결과 파일을 단계별로 묶기 위한 이름 (예: phase2)
const LABEL = __ENV.LABEL || '';        // 같은 전략이라도 조건이 다를 때 구분용 (예: precheck)
const RATE_LIMIT = __ENV.RATE_LIMIT || ''; // "용량/초당충전" 예: 50/250

const created = new Counter('orders_created');   // 201
const soldOut = new Counter('orders_sold_out');  // 409
const unavailable = new Counter('orders_unavailable'); // 503 SERVICE_BUSY: DB 커넥션을 못 받음 (재시도 가능)
const conflict = new Counter('orders_conflict');       // 503 STOCK_CONFLICT: 낙관적 락 재시도 소진 (재시도 가능)
const failed = new Counter('orders_failed');     // 그 외 (500 버그, 연결 실패, 타임아웃)
const noResponse = new Counter('orders_failed_no_response'); // 그중 응답을 못 받은 것 (연결 거절·끊김·타임아웃 = 서버에 도착 못 했을 수 있음)
const rateLimited = new Counter('orders_rate_limited'); // 429 RATE_LIMITED: 입구 통이 비어서 바로 거절
// 429로 바로 거절된 요청을 뺀, "실제로 처리된"(201/409) 요청의 응답시간.
// 429는 1~2ms라서 전체 p99를 끌어내린다 → 거절 덕분에 좋아 보이는 착시와 나눠서 본다
const servedDuration = new Trend('orders_served_duration', true);

export const options = {
  scenarios: {
    flash_sale: {
      executor: 'shared-iterations', // VUS명이 ITERATIONS개의 요청을 최대한 빨리 나눠 처리
      vus: VUS,
      iterations: ITERATIONS,
      maxDuration: '2m',
    },
  },
  tags: { strategy: STRATEGY },
  // 요약에 p99도 포함 (기본은 p90, p95까지)
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // 이 값은 "목표"다. 깨지면 k6가 실패로 표시한다.
    'http_req_duration{name:place_order}': ['p(99)<1000'],
    // 429는 1~2ms라서 위 p99를 쉽게 통과시킨다. "실제로 처리된" 사람 요청도 1초 안이어야 진짜 통과
    orders_served_duration: ['p(99)<1000'],
    orders_failed: ['count==0'],      // 버그성 실패는 0건이어야 한다
    orders_unavailable: ['count==0'], // 과부하 거절도 목표는 0건 (Phase 3 레이트리밋 전까지는 깨질 수 있음)
  },
};

// 409(품절)는 정상적인 거절이므로 실패로 세지 않는다 (주문 요청에만 적용)
// 429(레이트리밋)도 서버가 의도해서 돌려준 응답이라 http_req_failed에서 뺀다
const orderExpected = http.expectedStatuses(201, 409, 429);

export function setup() {
  // 앱이 꺼져 있으면 2,000건이 전부 접속 실패로 끝나므로, 시작 전에 확인하고 바로 멈춘다
  const health = http.get(`${BASE_URL}/actuator/health`, { timeout: '3s' });
  if (health.status !== 200) {
    fail(`앱에 접속할 수 없습니다 (${BASE_URL}). IntelliJ 또는 'make run'으로 앱을 먼저 실행하세요. status=${health.status} error=${health.error}`);
  }
  const res = http.post(`${BASE_URL}/lab/products/${PRODUCT_ID}/reset?stock=${STOCK}`);
  check(res, { 'reset ok': (r) => r.status === 200 });

  // 레이트리밋 규칙을 이번 실행 조건으로 맞춘다 (매번 버킷이 새로 시작됨). 옵션이 없으면 끈다
  const rl = http.put(`${BASE_URL}/lab/rate-limit`, JSON.stringify(ratePolicy()), { headers: { 'Content-Type': 'application/json' } });
  if (rl.status !== 200) fail(`레이트리밋 설정 실패 status=${rl.status} body=${rl.body}`);
}

// "50/250" → { enabled: true, capacity: 50, refillPerSec: 250 }, 없으면 { enabled: false }
function ratePolicy() {
  if (!RATE_LIMIT) return { enabled: false };
  const [capacity, refillPerSec] = RATE_LIMIT.split('/').map(Number);
  return { enabled: true, capacity, refillPerSec };
}

export default function () {
  const userId = Math.floor(Math.random() * 1_000_000) + 1; // 매번 다른 사람
  const res = http.post(
    `${BASE_URL}/orders?strategy=${STRATEGY}`,
    JSON.stringify({ userId, productId: PRODUCT_ID, quantity: 1 }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'place_order' }, timeout: '10s', responseCallback: orderExpected },
  );
  if (res.status === 201 || res.status === 409) servedDuration.add(res.timings.duration);
  if (res.status === 201) created.add(1);
  else if (res.status === 409) soldOut.add(1);
  else if (res.status === 429) rateLimited.add(1);
  else if (res.status === 503 && res.json('code') === 'STOCK_CONFLICT') conflict.add(1);
  else if (res.status === 503) unavailable.add(1);
  else {
    failed.add(1);
    if (res.status === 0) noResponse.add(1);
    console.warn(`주문 실패: status=${res.status} error=${res.error || '-'}`); // 원인이 터미널에 남도록
  }
}

export function teardown() {
  const res = http.get(`${BASE_URL}/lab/products/${PRODUCT_ID}/report?initialStock=${STOCK}`);
  if (res.status !== 200) {
    console.error(`정합성 리포트를 받지 못했습니다. status=${res.status} error=${res.error}`);
    return;
  }
  const r = res.json();
  console.log('\n================ 정합성 리포트 [' + STRATEGY + '] ================');
  console.log(`초기 재고        : ${r.initialStock}`);
  console.log(`생성된 주문 수   : ${r.orderCount}`);
  console.log(`현재 DB 재고     : ${r.currentStock}  (기대값 ${r.initialStock - r.soldQuantity})`);
  if (STRATEGY === 'REDIS_LUA') console.log(`Redis 재고       : ${r.redisStock}  (DB 재고와 같아야 정상)`);
  console.log(`초과 판매(oversold)  : ${r.oversold}`);
  console.log(`갱신 유실(lostUpdate): ${r.lostUpdates}`);
  console.log(`정합성             : ${r.consistent ? '✅ OK' : '❌ 깨짐'}`);
  console.log('==========================================================\n');
}

// ───────────────────────── 결과 파일 저장 ─────────────────────────
// 테스트가 끝나면 k6가 호출한다. 반환한 객체의 키가 파일 경로, 값이 내용이다.
// - stdout          : 터미널에 원래 보이던 요약
// - *.md            : 사람이 읽는 결과 (실행 1번 = 파일 1개)
// - *.json          : 비교표(loadtest/results/README.md)를 만들 때 쓰는 숫자
export function handleSummary(data) {
  const report = fetchReport();
  const row = toRow(data, report);
  const stamp = row.time.slice(0, 10).replace(/-/g, '') + '-' + row.time.slice(11).replace(/:/g, ''); // 20261216-183005
  const name = `${PHASE}_${stamp}_${STRATEGY}_vus${VUS}${LABEL ? '_' + LABEL : ''}`;
  return {
    stdout: textSummary(data, { indent: ' ', enableColors: true }),
    [`/results/${name}.md`]: toMarkdown(row),
    [`/results/${name}.json`]: JSON.stringify(row, null, 2),
  };
}

function fetchReport() {
  const res = http.get(`${BASE_URL}/lab/products/${PRODUCT_ID}/report?initialStock=${STOCK}`);
  return res.status === 200 ? res.json() : null;
}

function kstNow() {
  // 2026-12-16 18:30:05 형태의 한국 시간
  return new Date(Date.now() + 9 * 3600 * 1000).toISOString().replace('T', ' ').slice(0, 19);
}

function toRow(data, report) {
  const m = data.metrics;
  const d = (m['http_req_duration{name:place_order}'] || {}).values || {};
  const sd = (m.orders_served_duration || {}).values || {};
  const count = (k) => (m[k] ? m[k].values.count : 0);
  const ms = (v) => (v === undefined ? null : Math.round(v));
  const failedThresholds = Object.entries(m)
    .flatMap(([metric, v]) => Object.entries(v.thresholds || {}).filter(([, t]) => !t.ok).map(([expr]) => `${metric} ${expr}`));
  return {
    time: kstNow(),
    phase: PHASE,
    label: LABEL,
    strategy: STRATEGY,
    vus: VUS,
    iterations: ITERATIONS,
    stock: STOCK,
    durationSec: Math.round(data.state.testRunDurationMs / 100) / 10,
    rps: Math.round(m.http_reqs.values.rate),
    created: count('orders_created'),
    soldOut: count('orders_sold_out'),
    unavailable: count('orders_unavailable'),
    conflict: count('orders_conflict'),
    failed: count('orders_failed'),
    failedNoResponse: count('orders_failed_no_response'),
    rateLimited: count('orders_rate_limited'),
    rateLimit: RATE_LIMIT || null,
    // 모든 주문 요청 (429 포함)
    latencyMs: { avg: ms(d.avg), min: ms(d.min), p50: ms(d.med), p90: ms(d['p(90)']), p95: ms(d['p(95)']), p99: ms(d['p(99)']), max: ms(d.max) },
    // 실제로 처리된 것(201/409)만
    servedLatencyMs: { p50: ms(sd.med), p95: ms(sd['p(95)']), p99: ms(sd['p(99)']), max: ms(sd.max) },
    consistency: report,
    thresholdsPassed: failedThresholds.length === 0,
    failedThresholds,
  };
}

function toMarkdown(r) {
  const c = r.consistency;
  const l = r.latencyMs;
  const sl = r.servedLatencyMs;
  return `# ${r.strategy}${r.label ? ` (${r.label})` : ''} — ${r.phase}

- 실행 시각: ${r.time} (KST)
- 조건: VUS ${r.vus}, 주문 ${r.iterations}건, 재고 ${r.stock}
- 레이트리밋: ${r.rateLimit ? `용량/초당 충전 = ${r.rateLimit}` : '끔'}
- 걸린 시간: ${r.durationSec}초, 처리량 ${r.rps} req/s

## 결과
| 성공(201) | 품절(409) | 429 레이트리밋 | 503 과부하 | 503 충돌 | 기타 실패 | 그중 응답 없음 |
| --- | --- | --- | --- | --- | --- | --- |
| ${r.created} | ${r.soldOut} | ${r.rateLimited} | ${r.unavailable} | ${r.conflict} | ${r.failed} | ${r.failedNoResponse} |

## 주문 응답시간 (클라이언트, ms)
| 구분 | avg | min | p50 | p90 | p95 | p99 | max |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 전체 요청 (429 포함) | ${l.avg} | ${l.min} | ${l.p50} | ${l.p90} | ${l.p95} | ${l.p99} | ${l.max} |
| 처리된 요청 (201/409) | | | ${sl.p50} | | ${sl.p95} | ${sl.p99} | ${sl.max} |

## 정합성
${c ? `| 주문 수 | DB 재고 | Redis 재고 | 초과 판매 | 갱신 유실 | 정합성 |
| --- | --- | --- | --- | --- | --- |
| ${c.orderCount} | ${c.currentStock} | ${c.redisStock ?? '-'} | ${c.oversold} | ${c.lostUpdates} | ${c.consistent ? '✅' : '❌'} |` : '리포트를 받지 못함'}

## 목표(thresholds)
${r.thresholdsPassed ? '✅ 모두 통과' : r.failedThresholds.map((t) => `- ❌ ${t}`).join('\n')}

## 메모
<!-- 관찰한 것, Grafana에서 본 것, 다음에 해 볼 것 -->
`;
}

