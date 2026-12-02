// 在庫競合 — ログインしたデモユーザー USERS 人が在庫 STOCK 個の一つの商品を同じ瞬間に注文する。実行: ./ops/53-load-k6.sh contention (docs/83 §2.3)。
//
// 見るもの: 受け付けられた注文(振込案内まで進んだもの)が回ごとに STOCK を超えないか — 超えたら過剰販売だ(閾値)。
//   在庫予約(docs/59)は SKU 行をロックして残数を数える。同じ SKU に注文が集中するとロックを待ち、待ちが gRPC 期限(3 秒)を
//   超えると order は予約なしで進む(fail-open — OrderStockHold.UNAVAILABLE)。読み取り中心の browse・客ごとに別の商品を買う
//   order ではこの経路は一度も開かなかった。
//
// 一回(ROUNDS 回):
//   準備 — カート投入情報 → 投入 → チェックアウト保存・読み取り (回の開始前に、集中させるのは注文から)
//   開始時刻 — すべての VU が一斉に: 注文(Idempotency-Key) → 注文詳細 → 銀行振込案内(振込期限まで再び確保する)
//   解除時刻(開始 + HOLD_SECONDS) — 受け付けられた注文の振込を一斉に取り消して行を外す → GAP 秒後に次の回
// 解除時刻のあとに受け付けられたものは "遅れ" として別に数える — 先の客の取り消しで戻った在庫なので過剰販売ではない。
//
// 在庫は開始前にホストで合わせる: ./ops/53-load-k6.sh stock set <数> [商品 id] — そのコマンドがこのシナリオの実行行を教えてくれる。
// アカウント一つは VU 一つ(order と同じ — リフレッシュトークンが回転する)。ログインは setup でゆっくり。
import http from 'k6/http';
import { sleep, fail } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { loginSetupTimeout, GATEWAY, ok, json, authHeaders, loginSessions, refresh, errorThresholds, limitsRaisedOrFail, idempotencyKey,
  FALLBACK_ADDRESS } from './lib.js';
import { roundWindow, classify } from './contention-plan.js';

const USERS = Number(__ENV.USERS || 50);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
export const STOCK = Number(__ENV.STOCK || 0);
export const PRODUCT = String(__ENV.CONTENTION_PRODUCT || '');
export const ROUNDS = Number(__ENV.ROUNDS || 3);
const HOLD = Number(__ENV.HOLD_SECONDS || 20);
const GAP = Number(__ENV.ROUND_GAP_SECONDS || 10);

// 回ごとに — 受付・在庫不足拒否(注文 / 振込案内)・遅れ・その他の拒否・エラー
const accepted = new Counter('contention_accepted');
const shortCreate = new Counter('contention_short_create');
const shortStart = new Counter('contention_short_start');
const late = new Counter('contention_late');
const refused = new Counter('contention_refused');
const failed = new Counter('contention_errors');

const perRound = {};
for (let r = 0; r < ROUNDS; r++) {
  perRound[`contention_accepted{round:${r}}`] = [`count<=${STOCK}`];   // 過剰販売がない
  perRound[`contention_short_create{round:${r}}`] = ['count>=0'];
  perRound[`contention_late{round:${r}}`] = ['count>=0'];
}

// 在庫不足の拒否(400)は期待した結果 — http_req_failed に入れない
const SHORT_OK = http.expectedStatuses(200, 400);

export const options = {
  setupTimeout: loginSetupTimeout(USERS),
  scenarios: {
    contention: {
      executor: 'per-vu-iterations',
      exec: 'contention',
      vus: USERS,
      iterations: ROUNDS,
      maxDuration: `${ROUNDS * (HOLD + GAP) + 120}s`,
    },
  },
  thresholds: Object.assign(perRound, {
    contention_refused: ['count<1'],
    contention_errors: ['count<1'],
    contention_short_start: ['count>=0'],
    http_req_failed: ['rate<0.01'],
    not_json: ['count<1'],
  }, errorThresholds(['signin', 'token_refresh', 'cart_info', 'cart_add', 'cart_save', 'checkout', 'order_create', 'order_detail',
    'bank_transfer_start', 'bank_transfer_cancel', 'cart_remove'])),
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (!(STOCK > 0) || !/^[1-9][0-9]*$/.test(PRODUCT)) {
    fail('STOCK · CONTENTION_PRODUCT 가 필요하다 — 호스트에서 ./ops/53-load-k6.sh stock set <수> [상품 id] 가 실행 줄을 알려 준다');
  }
  if (USERS <= STOCK) {
    fail(`USERS(${USERS}) 가 STOCK(${STOCK}) 보다 많아야 경합이다`);
  }
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD 가 없다 — ops/53 이 PASSWORD_FILE 에서 넘긴다');
  }
  limitsRaisedOrFail();
  const sessions = loginSessions(password, USERS, ID_OFFSET);
  // カートに入れられるか一度 — SKU 一つ・最初のサイズ(stock set が選んだ商品)
  session = Object.assign({}, sessions[0]);
  const info = send('GET', `/catalog-service/api/cart/${PRODUCT}?style=0&size=0`, null, 'cart_info');
  if (info.status !== 200) {
    fail(`상품 ${PRODUCT} 의 담기 정보가 ${info.status} — 상품 id · 재고를 stock show 로 확인`);
  }
  // すべての VU がログインを終えたあと同じ時刻に始まるように — 最初の回は 10 秒後
  return { sessions, t0: Date.now() + 10_000 };
}

let session = null;

function mySession(data) {
  if (!session || session.vu !== exec.vu.idInTest) {
    session = Object.assign({ vu: exec.vu.idInTest }, data.sessions[(exec.vu.idInTest - 1) % data.sessions.length]);
  }
  if (Date.now() - session.at > 13 * 60 * 1000 && !refresh(session)) {
    fail('토큰 갱신 실패 — 같은 계정을 두 VU 가 쓰고 있지 않은지');
  }
  return session;
}

function send(method, path, body, name, extra = {}, params = {}) {
  return http.request(method, `${GATEWAY}${path}`, body === null ? null : JSON.stringify(body),
    Object.assign({ headers: Object.assign(authHeaders(session.access), extra), tags: { name } }, params));
}

function waitUntil(ms) {
  const d = ms - Date.now();
  if (d > 0) {
    sleep(d / 1000);
  }
}

/** 注文・振込案内の応答を数える — 在庫不足は期待した 400、それ以外の 400・5xx はシナリオ・サーバーの失敗。 */
function judge(res, name, round, shortCounter) {
  const kind = classify(res.status, res.body);
  const tags = { round: String(round) };
  if (kind === 'short') {
    ok(res, name, 400);
    shortCounter.add(1, tags);
  } else if (kind === 'refused') {
    ok(res, name);
    refused.add(1, tags);
  } else if (kind === 'error') {
    ok(res, name);
    failed.add(1, tags);
  } else {
    ok(res, name);
  }
  return kind;
}

export function contention(data) {
  mySession(data);
  const round = exec.vu.iterationInScenario;
  const w = roundWindow(data.t0, round, HOLD, GAP);

  // 準備 — 回の開始前に(集中させるのは注文から)
  const infoRes = send('GET', `/catalog-service/api/cart/${PRODUCT}?style=0&size=0`, null, 'cart_info');
  if (!ok(infoRes, 'cart_info')) {
    failed.add(1, { round: String(round) });
    return;
  }
  const info = json(infoRes);
  const line = Object.assign({}, info, { qty: 1, _uid: `${PRODUCT}_0_0` });
  const addRes = send('PUT', '/cart-service/api/cart/items', line, 'cart_add');
  if (!ok(addRes, 'cart_add')) {
    failed.add(1, { round: String(round) });
    return;
  }
  const mine = (json(addRes) || []).filter((l) => String(l.id) === PRODUCT && String(l.size) === String(info.size));
  ok(send('POST', '/cart-service/api/cart/savecart', { products: mine.length ? mine : [line] }, 'cart_save'), 'cart_save');
  ok(send('GET', '/cart-service/api/cart/checkout', null, 'checkout'), 'checkout');

  // 開始 — すべての VU が同じ瞬間に
  waitUntil(w.start);
  let trackingId = null;
  let awaiting = false;
  const createRes = send('POST', '/order-service/api/order/create',
    { shippingAddress: FALLBACK_ADDRESS, paymentMethod: 'cash', couponApplied: '' },
    'order_create', { 'Idempotency-Key': idempotencyKey() }, { responseCallback: SHORT_OK });
  if (judge(createRes, 'order_create', round, shortCreate) === 'ok') {
    const orderId = (json(createRes) || {}).orderId;
    const detail = send('GET', `/order-service/api/order/${encodeURIComponent(orderId)}`, null, 'order_detail');
    ok(detail, 'order_detail');
    trackingId = (json(detail) || {}).trackingId;
    if (trackingId) {
      const startRes = send('POST', '/order-service/api/order/payment/bank-transfer/start',
        { trackingId, depositorName: '경합시험' }, 'bank_transfer_start', {}, { responseCallback: SHORT_OK });
      if (judge(startRes, 'bank_transfer_start', round, shortStart) === 'ok') {
        awaiting = true;
        // 解除時刻のあとに受け付けられたものは他人が返した在庫だ — 過剰販売として数えない
        (Date.now() <= w.release ? accepted : late).add(1, { round: String(round) });
      }
    }
  }

  // 解除 — 全員一斉に。振込を取り消して予約を解き(振込待ちの上限 3 件も空ける)行を外す
  waitUntil(w.release);
  if (awaiting) {
    ok(send('POST', '/order-service/api/order/payment/bank-transfer/cancel', { trackingId }, 'bank_transfer_cancel'),
      'bank_transfer_cancel');
  }
  const colorId = info.color && info.color.id;
  ok(send('DELETE', `/cart-service/api/cart/items?productId=${PRODUCT}&colorId=${encodeURIComponent(colorId)}`
    + `&size=${encodeURIComponent(info.size || '')}`, null, 'cart_remove'), 'cart_remove');
}

export default contention;
