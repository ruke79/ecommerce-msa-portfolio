// カード決済負荷(docs/109 §1 ①) — Stripe を呼ばない: 実習 order-service の STRIPE_API_BASE_URL が模擬サーバー(ops/pg-mock)を
// 指すときだけ ops/53 が走らせる。測るのは自分のサーバー — 決済開始 · 復帰確定 · Webhook(署名検証) · サーガ · アウトボックス — で PG ではない。
//
// 一反復 = 客一回のカード決済(画面 Payment.jsx · StripeReturn.jsx と同じ API):
//   カート追加 → チェックアウト → 注文(paymentMethod stripe) → 在庫予約更新(Payment-Attempt) → 決済セッション → [客が Stripe ウィンドウで決済 — 模擬サーバーは
//   常に '決済済み'] → 確定経路一つ(PAY_MIX): return(ブラウザー復帰のみ) · webhook(Webhook のみ) · both(復帰と Webhook が同時に) · dup(Webhook 二度 + 復帰)
//   → 注文が決済済みになるまで短く見る(決済 → 注文反映時間) → 一部は客の返金(REFUND_SHARE)。
// 揺さぶり: SECOND_TAB 分は決済セッション前に別ウィンドウの Payment-Attempt で在庫予約をもう一度 — 400(別ウィンドウ決済中)であるべき。
//         BAD_SIGNATURE 分は署名の誤った Webhook をもう一つ — 400 であるべきでその注文はその Webhook で変わらない。
// 判定: 決済されるべき注文が未決済 0 · 別ウィンドウの決済開始が通過 0 · 誤った署名が通過 0 · リクエスト失敗 < 1%,
//       失敗模擬でなければ(FAULTS なし) 確定 · Webhook · 返金の失敗も 0。失敗模擬(paymock on slow)ならその失敗はありうる — Stripe のように
//       Webhook を再送して(WEBHOOK_RETRY_SECONDS) 最終的に決済済みになるかだけ見る。
// 二重決済(OrderDuplicatePayment) · 決済照合アラートはサーバー側 — ops/53 payment-report が DB で見る。
import http from 'k6/http';
import crypto from 'k6/crypto';
import { sleep, fail } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { loginSetupTimeout, GATEWAY, getWhenReachable, ok, json, homeOrFail, limitsRaisedOrFail, errorThresholds, authHeaders, loginSessions,
  refresh, purchasable, pick, rate, stages, idempotencyKey, FALLBACK_ADDRESS, SYNTHETIC } from './lib.js';
import { payMode, stripeSignature, completedEvent } from './payment-plan.js';

const USERS = Number(__ENV.USERS || 100);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
const PEAK = rate(Math.min(10, USERS));
const REFUND_SHARE = Number(__ENV.REFUND_SHARE || 0.1);
const SECOND_TAB = Number(__ENV.SECOND_TAB || 0.05);
const BAD_SIGNATURE = Number(__ENV.BAD_SIGNATURE || 0.05);
const WEBHOOK_SECRET = __ENV.STRIPE_WEBHOOK_SECRET || '';

const paidMs = new Trend('payment_paid_ms', true);           // 確定リクエストを送った瞬間 → 注文が決済済みに見えるまで
const notPaid = new Counter('payment_not_paid');              // 待っても決済済みでない — 決済消失
const secondTabAllowed = new Counter('second_tab_allowed');   // 別ウィンドウの決済開始が通過 — 一つの注文に決済ウィンドウ二つ
const badSignatureAccepted = new Counter('bad_signature_accepted');
const badSignatureOther = new Counter('bad_signature_other');      // 誤った署名に 400 でも 2xx でもない(過負荷 5xx など)
const modes = new Counter('payment_mode');
const confirmFailed = new Counter('confirm_failed');          // 復帰確定が 2xx ではない(画面は '反映が遅れる' — Webhook が受ける)
const webhookFailed = new Counter('webhook_failed');          // Webhook が 2xx ではない(Stripe が再送する)
const webhookRetries = new Counter('webhook_retries');
const refundFailed = new Counter('refund_failed');
// 失敗模擬(ops/53 paymock on slow → FAULTS=1): 確定 · Webhook · 返金の失敗はありうる — 判定は決済消失 0 のみ。でなければ失敗 0 であるべき
const FAULTS = __ENV.FAULTS === '1';
const WEBHOOK_RETRY_SECONDS = [2, 4, 8, 8, 8, 8, 8, 8];

export const options = {
  setupTimeout: loginSetupTimeout(USERS),
  scenarios: {
    payment: {
      executor: 'ramping-arrival-rate', startRate: 1, timeUnit: '1s',
      preAllocatedVUs: Math.min(USERS, Math.max(5, PEAK * 4)), maxVUs: USERS,
      stages: stages([
        { duration: '1m', target: Math.max(1, Math.round(PEAK * 0.3)) },
        { duration: '2m', target: Math.max(1, Math.round(PEAK * 0.3)) },
        { duration: '1m', target: PEAK },
        { duration: '3m', target: PEAK },
        { duration: '30s', target: 0 },
      ]),
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{name:stripe_session}': ['p(95)<2000'],
    payment_not_paid: ['count<1'],
    second_tab_allowed: ['count<1'],
    bad_signature_accepted: ['count<1'],
    ...(FAULTS ? {} : {
      confirm_failed: ['count<1'], webhook_failed: ['count<1'], refund_failed: ['count<1'],
      'http_req_duration{name:stripe_confirm}': ['p(95)<2000'], 'http_req_duration{name:stripe_webhook}': ['p(95)<2000'],
      payment_paid_ms: ['p(95)<5000'],
    }),
    checks: ['rate>0.99'],
    not_json: ['count<1'],
    ...errorThresholds(['signin', 'token_refresh', 'cart_info', 'cart_add', 'cart_save', 'checkout', 'address', 'order_create', 'order_detail',
      'stock_hold', 'stripe_session', 'cart_remove']),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD がない — ops/53 が PASSWORD_FILE から渡す');
  }
  if (!WEBHOOK_SECRET.startsWith('whsec_')) {
    fail('STRIPE_WEBHOOK_SECRET がない — ops/53 が実習 stripe-test.env から渡す(order-service と同じ値でないと署名が合わない)');
  }
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'home' } }));
  limitsRaisedOrFail();
  const products = purchasable(home);
  if (!products.length) {
    fail('カートに入れられる商品がない(SKU 1 つ · 在庫 5 以上) — 先に ops/44 load');
  }
  return { products, sessions: loginSessions(password, USERS, ID_OFFSET) };
}

let session = null;

// 失敗模擬(FAULTS) の間 4xx · 5xx が正常でありうるリクエスト — リクエスト失敗率の代わりに別に数える(下の *_failed)
const LENIENT = http.expectedStatuses({ min: 200, max: 299 }, 400, 409, 500, 502, 503);

function send(method, path, body, name, extra = {}, responseCallback = null) {
  const params = { headers: Object.assign(authHeaders(session.access), extra), tags: { name } };
  if (responseCallback) {
    params.responseCallback = responseCallback;
  }
  return http.request(method, `${GATEWAY}${path}`, body === null ? null : JSON.stringify(body), params);
}

function webhookRequest(payload, secret) {
  const t = Math.floor(Date.now() / 1000);
  const sig = stripeSignature(payload, secret, t, (key, msg) => crypto.hmac('sha256', key, msg, 'hex'));
  return {
    method: 'POST', url: `${GATEWAY}/order-service/api/order/payment/stripe/webhook`, body: payload,
    params: { headers: { 'Content-Type': 'application/json', 'Stripe-Signature': sig, 'X-Synthetic': SYNTHETIC }, tags: { name: 'stripe_webhook' }, responseCallback: LENIENT },
  };
}

function confirmRequest(trackingId, sessionId) {
  return {
    method: 'POST', url: `${GATEWAY}/order-service/api/order/payment/stripe/confirm`,
    body: JSON.stringify({ trackingId, providerPaymentId: sessionId }),
    params: { headers: authHeaders(session.access), tags: { name: 'stripe_confirm' }, responseCallback: LENIENT },
  };
}

/** 注文が決済済みに見えるまで seconds 秒(0.5秒ごとに注文詳細)。 */
function waitPaid(orderId, seconds) {
  for (let i = 0; i < seconds * 2; i++) {
    const d = json(send('GET', `/order-service/api/order/${encodeURIComponent(orderId)}`, null, 'order_detail')) || {};
    if (d.orderStatus === 'PAID' || d.orderStatus === 'PROCESSING' || d.paymentStatus === 'PAID') {
      return true;
    }
    sleep(0.5);
  }
  return false;
}

export function pay(data) {
  if (!session) {
    session = Object.assign({}, data.sessions[(exec.vu.idInTest - 1) % data.sessions.length]);
  }
  if (Date.now() - session.at > 13 * 60 * 1000 && !refresh(session)) {
    fail('トークン更新失敗 — 同じアカウントを二つの VU が使っていないか(USERS ≥ maxVUs)');
  }
  const p = pick(data.products);
  const infoRes = send('GET', `/catalog-service/api/cart/${encodeURIComponent(p.id)}?style=${p.style}&size=${p.size}`, null, 'cart_info');
  if (!ok(infoRes, 'cart_info')) {
    return;
  }
  const info = json(infoRes);
  const line = Object.assign({}, info, { qty: 1, _uid: `${p.id}_${p.style}_${p.size}` });
  const addRes = send('PUT', '/cart-service/api/cart/items', line, 'cart_add');
  if (!ok(addRes, 'cart_add')) {
    return;
  }
  const mine = (json(addRes) || []).filter((l) => String(l.id) === String(p.id) && String(l.size) === String(info.size));
  ok(send('POST', '/cart-service/api/cart/savecart', { products: mine.length ? mine : [line] }, 'cart_save'), 'cart_save');
  ok(send('GET', '/cart-service/api/cart/checkout', null, 'checkout'), 'checkout');
  const addrRes = send('GET', '/user-service/api/user/profile/address', null, 'address');
  ok(addrRes, 'address');
  const saved = (json(addrRes) || []).find((a) => a && a.active) || null;

  const createRes = send('POST', '/order-service/api/order/create',
    { shippingAddress: saved || FALLBACK_ADDRESS, paymentMethod: 'stripe', couponApplied: '' },
    'order_create', { 'Idempotency-Key': idempotencyKey() });
  if (!ok(createRes, 'order_create')) {
    return;
  }
  const orderId = (json(createRes) || {}).orderId;
  const detailRes = send('GET', `/order-service/api/order/${encodeURIComponent(orderId)}`, null, 'order_detail');
  ok(detailRes, 'order_detail');
  const trackingId = (json(detailRes) || {}).trackingId;
  if (!trackingId) {
    return;
  }

  // 決済ウィンドウを開く直前 — 画面のようにウィンドウごとの決済試行キーで在庫予約更新
  const attempt = idempotencyKey();
  if (!ok(send('POST', `/order-service/api/order/payment/stock-hold/${trackingId}`, {}, 'stock_hold', { 'Payment-Attempt': attempt }),
    'stock_hold')) {
    return;
  }
  if (Math.random() < SECOND_TAB) {
    // 別タブが同じ注文を決済しようとする — 生きている試行があるので 400 であるべき
    const other = http.post(`${GATEWAY}/order-service/api/order/payment/stock-hold/${trackingId}`, '{}', {
      headers: Object.assign(authHeaders(session.access), { 'Payment-Attempt': idempotencyKey() }),
      tags: { name: 'second_tab' }, responseCallback: http.expectedStatuses(400) });
    if (other.status === 200) {
      secondTabAllowed.add(1);
    }
  }
  const sessRes = send('POST', '/order-service/api/order/payment/stripe/session', { trackingId }, 'stripe_session');
  if (!ok(sessRes, 'stripe_session')) {
    return;
  }
  const sessionId = (json(sessRes) || {}).sessionId;
  if (!sessionId) {
    return;
  }

  // 客が決済を終えた — 確定経路一つ
  const mode = payMode(Math.random());
  modes.add(1, { mode });
  const payload = completedEvent(sessionId, `evt_mock_${idempotencyKey()}`);
  const reqs = [];
  if (mode !== 'webhook') {
    reqs.push(confirmRequest(trackingId, sessionId));
  }
  if (mode !== 'return') {
    reqs.push(webhookRequest(payload, WEBHOOK_SECRET));
  }
  if (mode === 'dup') {
    reqs.push(webhookRequest(payload, WEBHOOK_SECRET));
  }
  const sent = Date.now();
  let webhookDone = false;
  for (const r of http.batch(reqs)) {   // both · dup は同時に — 行ロック · 同じ決済の再送処理を揺さぶる
    const hook = r.request && r.request.url.endsWith('/webhook');
    if (r.status >= 200 && r.status < 300) {
      webhookDone = webhookDone || hook;
    } else {
      (hook ? webhookFailed : confirmFailed).add(1, { status: String(r.status) });
    }
  }
  if (Math.random() < BAD_SIGNATURE) {
    const bad = webhookRequest(payload, `${WEBHOOK_SECRET}x`);
    bad.params.tags = { name: 'bad_signature' };
    bad.params.responseCallback = http.expectedStatuses(400);   // 400 が正常 — リクエスト失敗率に入れない
    const r = http.request(bad.method, bad.url, bad.body, bad.params);
    // 通過 = 2xx(署名なしで決済が付きえた)。🐛 2026-12-07 実習(失敗模擬): 以前は 400 でないすべての応答を '通過' と数え、
    // order プールが詰まった間の 5xx 9件がセキュリティ欠陥のように見えた — 署名検証は DB の前だ。それ以外の応答は別に数える。
    if (r.status >= 200 && r.status < 300) {
      badSignatureAccepted.add(1);
    } else if (r.status !== 400) {
      badSignatureOther.add(1);
    }
  }

  // Stripe は登録された Webhook を 2xx を受けるまで間隔を延ばして再送する(実際は三日 — ここでは秒に縮める)。'return' 経路も Webhook が
  // '遅れて' 来るという意味で来ないという意味ではない — 決済済みが見えなければ送る。それでも最終的に決済済みでなければ決済消失だ。
  let paid = waitPaid(orderId, webhookDone ? 10 : 2);
  for (let i = 0; !paid && i < WEBHOOK_RETRY_SECONDS.length; i++) {
    sleep(WEBHOOK_RETRY_SECONDS[i]);
    webhookRetries.add(1);
    const w = webhookRequest(payload, WEBHOOK_SECRET);
    const r = http.request(w.method, w.url, w.body, w.params);
    if (r.status >= 200 && r.status < 300) {
      paid = waitPaid(orderId, 10);
    } else {
      webhookFailed.add(1, { status: String(r.status) });
    }
  }
  if (paid) {
    paidMs.add(Date.now() - sent);
  } else {
    notPaid.add(1, { mode });
  }

  if (paid && Math.random() < REFUND_SHARE) {
    // 返金もセッションを照会する — 遅い PG なら失敗しうる: 管理者のようにもう一度(同じ注文の二度目の返金はサーバーが弾く)
    let r = send('POST', '/order-service/api/order/refund', { trackingId, reason: '부하 시험 환불' }, 'refund', {}, LENIENT);
    if (r.status !== 200) {
      sleep(3);
      r = send('POST', '/order-service/api/order/refund', { trackingId, reason: '부하 시험 환불' }, 'refund', {}, LENIENT);
    }
    if (r.status !== 200) {
      refundFailed.add(1, { status: String(r.status) });
    }
  }
  const colorId = info.color && info.color.id;
  ok(send('DELETE', `/cart-service/api/cart/items?productId=${encodeURIComponent(p.id)}&colorId=${encodeURIComponent(colorId)}`
    + `&size=${encodeURIComponent(info.size || '')}`, null, 'cart_remove'), 'cart_remove');
}

export default pay;
