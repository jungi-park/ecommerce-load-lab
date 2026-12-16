// 타임딜 주문 폭주 시나리오
// - 재고 STOCK개 상품에 VUS명이 동시에 ITERATIONS번 주문을 시도한다.
// - 끝나면 서버에 정합성 리포트를 요청해 초과 판매/갱신 유실을 출력한다.
//
// 실행: make load-order STRATEGY=NAIVE
//       (전략: NAIVE, PESSIMISTIC_LOCK, OPTIMISTIC_LOCK, CONDITIONAL_UPDATE, REDIS_LUA)
//       make load-compare  → 네 전략을 차례로
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const STRATEGY = __ENV.STRATEGY || 'NAIVE';
const PRODUCT_ID = Number(__ENV.PRODUCT_ID || 1);
const STOCK = Number(__ENV.STOCK || 100);
const VUS = Number(__ENV.VUS || 200);
const ITERATIONS = Number(__ENV.ITERATIONS || 2000);

const created = new Counter('orders_created');   // 201
const soldOut = new Counter('orders_sold_out');  // 409
const unavailable = new Counter('orders_unavailable'); // 503 SERVICE_BUSY: DB 커넥션을 못 받음 (재시도 가능)
const conflict = new Counter('orders_conflict');       // 503 STOCK_CONFLICT: 낙관적 락 재시도 소진 (재시도 가능)
const failed = new Counter('orders_failed');     // 그 외 (500 버그, 연결 실패, 타임아웃)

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
  thresholds: {
    // 이 값은 "목표"다. 깨지면 k6가 실패로 표시한다.
    'http_req_duration{name:place_order}': ['p(99)<1000'],
    orders_failed: ['count==0'],      // 버그성 실패는 0건이어야 한다
    orders_unavailable: ['count==0'], // 과부하 거절도 목표는 0건 (Phase 3 레이트리밋 전까지는 깨질 수 있음)
  },
};

// 409(품절)는 정상적인 거절이므로 실패로 세지 않는다 (주문 요청에만 적용)
const orderExpected = http.expectedStatuses(201, 409);

export function setup() {
  // 앱이 꺼져 있으면 2,000건이 전부 접속 실패로 끝나므로, 시작 전에 확인하고 바로 멈춘다
  const health = http.get(`${BASE_URL}/actuator/health`, { timeout: '3s' });
  if (health.status !== 200) {
    fail(`앱에 접속할 수 없습니다 (${BASE_URL}). IntelliJ 또는 'make run'으로 앱을 먼저 실행하세요. status=${health.status} error=${health.error}`);
  }
  const res = http.post(`${BASE_URL}/lab/products/${PRODUCT_ID}/reset?stock=${STOCK}`);
  check(res, { 'reset ok': (r) => r.status === 200 });
}

export default function () {
  const userId = Math.floor(Math.random() * 1_000_000) + 1;
  const res = http.post(
    `${BASE_URL}/orders?strategy=${STRATEGY}`,
    JSON.stringify({ userId, productId: PRODUCT_ID, quantity: 1 }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'place_order' }, timeout: '10s', responseCallback: orderExpected },
  );
  if (res.status === 201) created.add(1);
  else if (res.status === 409) soldOut.add(1);
  else if (res.status === 503 && res.json('code') === 'STOCK_CONFLICT') conflict.add(1);
  else if (res.status === 503) unavailable.add(1);
  else failed.add(1);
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
