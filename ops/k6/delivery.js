// 配送トラフィック試験(docs/108) — 決済後の道に負荷: 注文 → 銀行振込入金案内 → (運営者) 入金確認 → 配送作成 → (運営者) 送り状登録
// → シミュレーション宅配段階 → 注文状態。実行: ./ops/53-load-k6.sh delivery (実習のみ — 本番なら ops/53 が拒否する)。
//
// 二系統に分ける — 一つの VU が配送作成 · 状態反映まで待つと VU 数が到着率 × 数十秒になりアカウント · ログインが耐えられない:
//   buyer    客(デモアカウント、ops/48) — 画面と同じ購入 → 銀行振込入金案内(入金者名 '부하시험')。入金取消はしない(order.js と違う点)。
//   operator 管理者(ops/30 で昇格したデモアカウント一つ、ADMIN_ID) — 実際の運営者のように一覧を見て処理する:
//            入金待ち(UNPAID · デモメール · 入金期限あり) → 入金確認、その VU が入金確認した注文に送り状(SIMULATED · 模擬サーバー番号)。
//            運営者 VU 同士は注文番号の剰余で分け同じ注文を二度処理しない。
// 遅延(入金確認 → 配送作成、送り状 → 注文 DISPATCHED、宅配完了 → 注文 DELIVERED)は k6 ではなく DB の時刻で測る —
// ./ops/53-load-k6.sh delivery-report <結果フォルダー>。k6 が数えるのはリクエストの成功 · 遅延と運営者が処理した数だ。
//
// 段階(DELIVERY_STAGE, docs/108 §2): a スモーク 1件 · b 一定 毎秒 1 · 30分 · c 集中 毎秒 10 · 3分 · d 積み上げ(RATE 毎秒 · COUNT 件 — ポーラー限界)。
// RATE · DURATION を与えると段階の値の代わりにそれで(b · c · d)。
import http from 'k6/http';
import { sleep, fail } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { loginSetupTimeout, GATEWAY, getWhenReachable, ok, json, homeOrFail, limitsRaisedOrFail, errorThresholds, authHeaders, loginSessions,
  login, demoEmail, refresh, purchasable, pick, idempotencyKey, FALLBACK_ADDRESS } from './lib.js';
import { stagePlan, depositCapRejected } from './delivery-plan.js';

const USERS = Number(__ENV.USERS || 100);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
const OPERATORS = Math.max(1, Math.min(8, Number(__ENV.OPERATORS || 2)));
const PLAN = stagePlan(__ENV.DELIVERY_STAGE || 'a', __ENV.RATE, __ENV.DURATION, __ENV.COUNT);
// 運営者は客が終わった後も DRAIN の間、残った入金 · 送り状を処理する
const DRAIN_SECONDS = Number(__ENV.DRAIN_SECONDS || 180);
// 宅配業者 — SIMULATED(既定、番号なし) | YAMATO · SAGAWA · JAPAN_POST(17TRACK 模擬サーバー — 送り状 CM-<現在 epoch 秒>-<一段階の秒>-<注文番号>,
// 模擬サーバーがその時刻から段階ごとに進む — ops/carrier-mock, docs/108 §8-1)。
const CARRIER = (__ENV.CARRIER || 'SIMULATED').toUpperCase();
const CARRIER_STEP_SECONDS = Number(__ENV.CARRIER_STEP_SECONDS || 60);
function trackingFor(orderId) {
  return CARRIER === 'SIMULATED' ? '' : `CM-${Math.floor(Date.now() / 1000)}-${CARRIER_STEP_SECONDS}-${orderId}`;
}
export const DEPOSITOR = '부하시험';
// 画面(frontend/src/api/deliveryApi.js)と同じベースアドレス
const DELIVERIES = '/delivery-service/api/deliveries';

const purchase = new Trend('purchase_duration', true);
const depositsConfirmed = new Counter('deposits_confirmed');
const trackingsRegistered = new Counter('trackings_registered');
const operatorErrors = new Counter('operator_errors');
// 送り状を付けようとしたが配送がまだなかった(入金確認 → 配送作成は非同期 — 次の周期に再度)。エラーではなく遅延の表れ。
const trackingNotReady = new Counter('tracking_not_ready');
// 客ごとの入金待ち上限(既定 3)にかかった入金案内 — errors_4xx と別に数える(保護装置が動いている、欠陥ではない — delivery-plan.js)。
const depositCapRejectedCount = new Counter('deposit_cap_rejected');
// 入金確認後最初の送り状試行まで(ms) · 配送が最後までできなければ諦める時刻(ms) — 超えると operator_errors
const TRACKING_FIRST_TRY_MS = Number(__ENV.TRACKING_FIRST_TRY_MS || 2000);
const TRACKING_GIVE_UP_MS = Number(__ENV.TRACKING_GIVE_UP_MS || 120000);
const TRACKING_PER_LOOP = 100;

const buyer = PLAN.kind === 'once'
  ? { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '2m', exec: 'buy' }
  : {
    executor: 'constant-arrival-rate', rate: PLAN.rate, timeUnit: '1s', duration: `${PLAN.seconds}s`,
    preAllocatedVUs: Math.min(USERS, Math.max(5, PLAN.rate * 4)), maxVUs: USERS, exec: 'buy',
  };

// 運営者 VU は枠(slot)ごとにシナリオ一つ · VU 一つ — 枠番号をシナリオ env で渡す。
// 🐛 2026-12-07 実習 C: 以前は一つのシナリオ(VU 二つ)で exec.vu.idInTest の剰余で分けたが、VU 番号は客 VU と一緒に振られ
//    二人の運営者が同じ剰余(1)を受けた — 剰余 0 の注文は誰も確認せず入金待ち 120件が残り、その客たちの次の
//    入金案内が上限(3)にかかり 1,572件失敗。枠は今や VU 番号と無関係だ。
export function operatorScenarios() {
  const out = {};
  for (let i = 0; i < OPERATORS; i++) {
    out[`operator${i}`] = {
      executor: 'constant-vus', vus: 1, exec: 'operate', env: { OPERATOR_SLOT: String(i) },
      duration: `${(PLAN.kind === 'once' ? 120 : PLAN.seconds) + DRAIN_SECONDS}s`,
    };
  }
  return out;
}

function operatorSlot() {
  return Number(__ENV.OPERATOR_SLOT || 0);
}

export const options = {
  setupTimeout: loginSetupTimeout(USERS),   // + 管理者 OPERATORS 回 — 上限の 60秒余裕内
  scenarios: Object.assign({ buyer }, operatorScenarios()),
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{name:order_create}': ['p(95)<2000'],
    'http_req_duration{name:deposit_confirm}': ['p(95)<2000'],
    'http_req_duration{name:tracking_register}': ['p(95)<2000'],
    purchase_duration: ['p(95)<6000'],
    operator_errors: ['count<1'],
    deposit_cap_rejected: ['count>=0'],   // 常に要約に見えるよう(0 でも) — 判定ではない
    checks: ['rate>0.99'],
    not_json: ['count<1'],
    ...errorThresholds(['signin', 'token_refresh', 'cart_info', 'cart_add', 'cart_save', 'checkout', 'address', 'order_create',
      'order_detail', 'bank_transfer_start', 'cart_remove', 'admin_orders', 'deposit_confirm', 'tracking_register']),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD がない — ops/53 が PASSWORD_FILE から渡す');
  }
  const adminId = Number(__ENV.ADMIN_ID);
  if (!Number.isInteger(adminId) || adminId < 0) {
    fail('ADMIN_ID がない — ops/30 で ROLE_ADMIN を与えたデモアカウント番号(客範囲外)');
  }
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'home' } }));
  limitsRaisedOrFail();
  const products = purchasable(home);
  if (!products.length) {
    fail('カートに入れられる商品がない(SKU 1 つ · 在庫 5 以上) — 先に ops/44 load');
  }
  const sessions = loginSessions(password, USERS, ID_OFFSET);
  // 運営者 — 同じ管理者アカウントで VU ごとに別々にログイン(リフレッシュトークンが回転する — 一つのセッションは一つの VU だけが更新)
  const admins = [];
  for (let i = 0; i < OPERATORS; i++) {
    const s = login(demoEmail(adminId), password, `198.19.255.${10 + i}`);
    if (s.error) {
      fail(`管理者ログイン失敗 ${demoEmail(adminId)}: ${s.error} — ops/30 promote をしたか · 二段階認証が切れているか`);
    }
    admins.push(s);
  }
  // 本当に管理者か — でなければ運営者が 403 だけ数えて終わる
  const probe = http.get(`${GATEWAY}/order-service/api/order/admin/orders?status=UNPAID&size=1`,
    { headers: authHeaders(admins[0].access), tags: { name: 'admin_orders' } });
  if (probe.status !== 200) {
    fail(`管理者の注文一覧が ${probe.status} — ${demoEmail(adminId)} に ROLE_ADMIN がない(./ops/30-admin-account.sh promote)か、実習の ConfigMap に ADMIN_TWO_FACTOR_REQUIRED=false がない(docs/108 §8-1)`);
  }
  return { products, sessions, admins, startedAt: Date.now() };
}

// ── 客 ────────────────────────────────────────────────────────────────
let session = null;

function fresh(s) {
  // アクセストークン 15分 — 13分過ぎたら更新
  if (Date.now() - s.at > 13 * 60 * 1000 && !refresh(s)) {
    fail('トークン更新失敗 — 同じアカウントを二つの VU が使っていないか(USERS ≥ maxVUs)');
  }
  return s;
}

function send(s, method, path, body, name, extra = {}, responseCallback = undefined) {
  const params = { headers: Object.assign(authHeaders(s.access), extra), tags: { name } };
  if (responseCallback) {
    params.responseCallback = responseCallback;
  }
  return http.request(method, `${GATEWAY}${path}`, body === null ? null : JSON.stringify(body), params);
}

export function buy(data) {
  if (!session) {
    session = Object.assign({}, data.sessions[(exec.vu.idInTest - 1) % data.sessions.length]);
  }
  const s = fresh(session);
  const started = Date.now();
  const p = pick(data.products);
  const infoRes = send(s, 'GET', `/catalog-service/api/cart/${encodeURIComponent(p.id)}?style=${p.style}&size=${p.size}`, null, 'cart_info');
  if (!ok(infoRes, 'cart_info')) {
    return;
  }
  const info = json(infoRes);
  const line = Object.assign({}, info, { qty: 1, _uid: `${p.id}_${p.style}_${p.size}` });
  const addRes = send(s, 'PUT', '/cart-service/api/cart/items', line, 'cart_add');
  if (!ok(addRes, 'cart_add')) {
    return;
  }
  const mine = (json(addRes) || []).filter((l) => String(l.id) === String(p.id) && String(l.size) === String(info.size));
  ok(send(s, 'POST', '/cart-service/api/cart/savecart', { products: mine.length ? mine : [line] }, 'cart_save'), 'cart_save');
  ok(send(s, 'GET', '/cart-service/api/cart/checkout', null, 'checkout'), 'checkout');
  const addrRes = send(s, 'GET', '/user-service/api/user/profile/address', null, 'address');
  ok(addrRes, 'address');
  const saved = (json(addrRes) || []).find((a) => a && a.active) || null;

  const createRes = send(s, 'POST', '/order-service/api/order/create',
    { shippingAddress: saved || FALLBACK_ADDRESS, paymentMethod: 'cash', couponApplied: '' },
    'order_create', { 'Idempotency-Key': idempotencyKey() });
  if (!ok(createRes, 'order_create')) {
    return;
  }
  const orderId = (json(createRes) || {}).orderId;
  const detailRes = send(s, 'GET', `/order-service/api/order/${encodeURIComponent(orderId)}`, null, 'order_detail');
  ok(detailRes, 'order_detail');
  const trackingId = (json(detailRes) || {}).trackingId;
  if (!trackingId) {
    return;
  }
  // 400 は http_req_failed に入れずここで分ける — 入金待ち上限なら deposit_cap_rejected、それ以外の 400 は従来通り errors_4xx · checks。
  const startRes = send(s, 'POST', '/order-service/api/order/payment/bank-transfer/start', { trackingId, depositorName: DEPOSITOR },
    'bank_transfer_start', {}, http.expectedStatuses(200, 400));
  if (depositCapRejected(startRes.status, startRes.body)) {
    depositCapRejectedCount.add(1);
  } else {
    ok(startRes, 'bank_transfer_start');
  }
  purchase.add(Date.now() - started);
  // 注文した行はカートから外す(決済後 cart-empty が外すが、入金確認前に同じ客が再度買うと行が重なる)
  const colorId = info.color && info.color.id;
  ok(send(s, 'DELETE', `/cart-service/api/cart/items?productId=${encodeURIComponent(p.id)}&colorId=${encodeURIComponent(colorId)}`
    + `&size=${encodeURIComponent(info.size || '')}`, null, 'cart_remove'), 'cart_remove');
}

// ── 運営者 ──────────────────────────────────────────────────────────────
let admin = null;
// この VU が入金確認した注文 → 確認した時刻。送り状はここからだけ選ぶ。
// 🐛 2026-12-07 実習 D: 以前は管理者 '送り状待ち' 一覧(古い順 100件)から今回の客のものを選んだが、決済実習が残した送り状のない
//    配送 10,515件がその 100件を常に埋め送り状登録が 0件 — 注文 9,870件が PROCESSING で止まった。一覧に何が残っていても詰まらないよう
//    自分が確認した注文番号で直接付ける。
const awaitingTracking = new Map();
// この VU が既に入金確認した注文 — 再確認しない。確認後注文が PAID になるまで(サーガ · 数秒)一覧に UNPAID で残りサーバーは同じ
// 確認に 200(冪等)を返す — 🐛 2026-12-07 実習 D 再実行: 同じ注文を再確認して送り状待ち行列に再び入れ 46件に送り状を二度付けた(二つ目の箱)。
const depositConfirmed = new Set();

function mine(orderId) {
  // 運営者 VU 同士で分ける — 同じ注文を二つの VU が確認すると遅い方が 400(既に決済)
  const n = Number(String(orderId).slice(-6));
  return Number.isFinite(n) && n % OPERATORS === operatorSlot();
}

export function operate(data) {
  if (!admin) {
    admin = Object.assign({}, data.admins[operatorSlot() % data.admins.length]);
  }
  const a = fresh(admin);

  // ① 入金待ち → 入金確認
  const listRes = send(a, 'GET', '/order-service/api/order/admin/orders?status=UNPAID&size=100', null, 'admin_orders');
  if (ok(listRes, 'admin_orders')) {
    for (const o of ((json(listRes) || {}).content || [])) {
      if (!o || !o.depositDeadline || !String(o.customerEmail || '').endsWith('@demo.invalid')) {
        continue;
      }
      if (!mine(o.orderId) || depositConfirmed.has(String(o.orderId))) {
        continue;
      }
      const r = send(a, 'POST', '/order-service/api/order/admin/deposit-confirmed',
        { trackingId: o.trackingId, depositReference: `load-${o.orderId}` }, 'deposit_confirm');
      if (ok(r, 'deposit_confirm')) {
        depositsConfirmed.add(1);
        depositConfirmed.add(String(o.orderId));
        awaitingTracking.set(String(o.orderId), Date.now());
      } else {
        operatorErrors.add(1, { step: 'deposit_confirm' });
      }
    }
  }

  // ② 入金確認した注文 → 送り状(SIMULATED は番号を空にしてよい · 17TRACK の三つは模擬サーバー番号 — trackingFor)。
  //    配送がまだなければ 400 — 遅延でありエラーではなく次の周期に再度(TRACKING_GIVE_UP_MS を超えるとエラー)。
  let tried = 0;
  for (const [orderId, confirmedAt] of awaitingTracking) {
    if (tried >= TRACKING_PER_LOOP) {
      break;
    }
    const age = Date.now() - confirmedAt;
    if (age < TRACKING_FIRST_TRY_MS) {
      continue;   // Map は入れた順 — 後ろほど新しい
    }
    tried++;
    const r = http.request('POST', `${GATEWAY}${DELIVERIES}/order/${encodeURIComponent(orderId)}/tracking`,
      JSON.stringify({ carrierCode: CARRIER, trackingNumber: trackingFor(orderId) }),
      { headers: authHeaders(a.access), tags: { name: 'tracking_register' }, responseCallback: http.expectedStatuses(200, 400) });
    if (r.status === 400 && age < TRACKING_GIVE_UP_MS) {
      trackingNotReady.add(1);
      continue;
    }
    awaitingTracking.delete(orderId);
    if (ok(r, 'tracking_register')) {
      trackingsRegistered.add(1);
    } else {
      operatorErrors.add(1, { step: 'tracking_register' });
    }
  }
  sleep(1);
}

export default buy;
