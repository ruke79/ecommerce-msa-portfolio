// 毎日の合成顧客ジャーニー — 登録 → 検索 → 購入(結末 A ~ E) → 日をまたぐ注文 → レビュー → 退会 (docs/133 §3)。実行は ops/80-daily-journey.sh。
//
// 負荷試験ではない — VU 一つが計画(journey-plan.json、ops/tools/journey_plan.py が作る)を順に一度通る。歩みの間は 0.5 ~ 2 秒。
// 段階ごとに結果 1 行(JOURNEY …)を残し、ops/80 がそれを計画と突き合わせて判定する — 計画にあるのに行がなければ失敗だ。
//
// 🔒 鍵(SYNTHETIC_JOURNEY_KEY)は Job の secretKeyRef でだけ来る(k6-job.sh の K6_SECRET_ENV) — 出力しない。アカウントのパスワードは鍵とアドレスから
//    作る(SHA-256) — 状態ファイル · 結果 · ログのどこにもない。トークン · 確認リンクも出力しない。
//
// コードに合わせたもの(設計 §3 と違うところ — docs/133 P2 節):
//   · 合成配送は作られるとすぐ送り状が付き、注文がすぐ DISPATCHED になる → 結末 C(発送前の返金)は決済直後にすぐ返金し、すでに発送段階なら
//     配送取消 → PAID → 返金(結末 D の道)で進む。
//   · 配送取消が拒否(409)されるのは配送業者が引き取った後(PICKED_UP)から → 結末 E の「拒否を期待」はその後の日に見る(followup)。
import http from 'k6/http';
import { sleep } from 'k6';
import crypto from 'k6/crypto';
import exec from 'k6/execution';
import { GATEWAY, baseHeaders, FALLBACK_ADDRESS, json, idempotencyKey, getWhenReachable } from './lib.js';
import {
  PROBE, reached, pickedUp, waitOutcome, judgeRejection, confirmToken, usernameFor, shouldAbort, resultLine,
  STUCK_AFTER_DAYS, daysBetween, FAIL_AFTER_MS,
} from './journey-plan.js';

const PLAN = JSON.parse(open('./journey-plan.json'));
const TERMS = open('./daily-terms.txt').split('\n').map((l) => l.trim()).filter((l) => l && !l.startsWith('#'));
const KEY = __ENV.SYNTHETIC_JOURNEY_KEY || '';
const PRODUCTS = (__ENV.PRODUCTS || '').split(',').map((s) => s.trim()).filter(Boolean);
const PACE = Number(__ENV.PACE || 1);   // 歩みの間の休みの倍率 — 実習でだけ減らす(0 なら休まない)

export const options = {
  scenarios: {
    journey: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: __ENV.MAX_DURATION || '55m' },
  },
  // しきい値なし — 判定は結果行で行う(ops/80)。要約はリクエスト数 · 遅延を残すため。
};

// ヘッダーはリクエストごとに lib の baseHeaders() を通る(お客様 IP のまねと同じ道 — LoadK6ScriptTest)
const DELIVERIES = '/delivery-service/api/deliveries';

function headers(extra = {}) {
  return Object.assign({}, baseHeaders(), { 'X-Synthetic': PROBE }, extra);
}

let consecutive = 0;
let serverErrors = 0;

function pause(min = 0.5, max = 2) {
  if (PACE > 0) {
    sleep((min + Math.random() * (max - min)) * PACE);
  }
}

/** 結果 1 行 — 失敗が続けば止まる(§6)。 */
function record(step, key, outcome, detail = '', data = null) {
  const r = { step, key: String(key), outcome };
  if (detail) {
    r.detail = detail;
  }
  if (data) {
    r.data = data;
  }
  console.log(resultLine(r));
  consecutive = outcome === 'failed' ? consecutive + 1 : 0;
  const why = shouldAbort(consecutive, serverErrors);
  if (why) {
    console.log(resultLine({ step: 'abort', key: '', outcome: 'failed', detail: `${why} — 残りの段階を行わない` }));
    exec.test.abort(why);
  }
}

/** リクエスト一つ — 429 は少し待って 3 回までやり直し、5xx は数える。 */
function call(method, path, body, name, extra = {}, params = {}) {
  let res = null;
  for (let attempt = 0; attempt < 4; attempt++) {
    res = http.request(method, `${GATEWAY}${path}`, body === null || body === undefined ? null : JSON.stringify(body),
      Object.assign({ headers: headers(extra), tags: { name } }, params));
    if (res.status !== 429) {
      break;
    }
    sleep(3);
  }
  if (res.status >= 500 || res.status === 0) {
    serverErrors += 1;
  }
  return res;
}

function bearer(access) {
  return { Authorization: `Bearer ${access}` };
}

function passwordFor(email) {
  return `Sj-${crypto.sha256(`${KEY}:${email}`, 'hex').slice(0, 24)}`;
}

/** ログイン → アクセストークン(応答ヘッダー ACCESS)または null。 */
function signIn(email) {
  const res = call('POST', '/user-service/api/auth/public/signin', { email, password: passwordFor(email) }, 'signin', {},
    { jar: new http.CookieJar() });
  const access = res.headers['Access'] || res.headers['ACCESS'] || res.headers['access'];
  return res.status === 200 && access ? access : null;
}

/** cond() が真になるまで 2 秒ごと — { found, ms }。既定の上限は 5 分(その後は失敗)。 */
function waitFor(cond, limitMs = FAIL_AFTER_MS) {
  const started = Date.now();
  for (;;) {
    if (cond()) {
      return { found: true, ms: Date.now() - started };
    }
    if (Date.now() - started >= limitMs) {
      return { found: false, ms: Date.now() - started };
    }
    sleep(PACE > 0 ? 2 : 0.2);
  }
}

function orderOf(access, orderId) {
  const res = call('GET', `/order-service/api/order/${encodeURIComponent(orderId)}`, null, 'order_detail', bearer(access));
  return res.status === 200 ? (json(res) || {}) : {};
}

function deliveryOf(access, orderId) {
  const res = call('GET', `${DELIVERIES}/order/${encodeURIComponent(orderId)}`, null, 'delivery', bearer(access));
  return res.status === 200 ? (json(res) || {}) : null;
}

// ── 登録: 鍵で登録 → 合成メールボックスで確認リンク → リンクを開く → ログイン ─────────────────
function signup(email) {
  const reg = call('POST', '/user-service/api/auth/public/register',
    { username: usernameFor(email), email, password: passwordFor(email) }, 'register', { 'X-Synthetic-Key': KEY });
  if (reg.status !== 200) {
    return record('signup', email, 'failed', `登録 ${reg.status}`);
  }
  let token = null;
  const waited = waitFor(() => {
    const box = call('GET', `/notification-service/api/notifications/public/synthetic-mailbox?to=${encodeURIComponent(email)}`,
      null, 'mailbox', { 'X-Synthetic-Key': KEY });
    token = box.status === 200 ? confirmToken((json(box) || {}).mails) : null;
    return token !== null;
  });
  if (!waited.found) {
    return record('signup', email, 'failed', '確認メールがメールボックスに来なかった');
  }
  const confirm = call('GET', `/user-service/registrationConfirm?token=${encodeURIComponent(token)}`, null, 'confirm', {}, { redirects: 0 });
  const where = String(confirm.headers['Location'] || '');
  if (confirm.status < 300 || confirm.status >= 400 || !where.includes('verified=1')) {
    return record('signup', email, 'failed', `確認リンク ${confirm.status}`);
  }
  pause(1, 2);
  if (!signIn(email)) {
    return record('signup', email, 'failed', '登録したアカウントでログインできなかった');
  }
  return record('signup', email, waitOutcome(true, waited.ms), waited.ms > 60000 ? `メールまで ${Math.round(waited.ms / 1000)}秒` : '');
}

// ── 検索: 実際の商品を読むだけ(名前 · カテゴリ) → 最初の商品詳細 ─────────────────────────
function search(n, pickIndex, categoryIds) {
  let path;
  if (n % 3 === 2 && categoryIds.length) {
    path = `/catalog-service/api/search?category=${encodeURIComponent(categoryIds[pickIndex % categoryIds.length])}&page=1&pageSize=10&includeFilters=true`;
  } else {
    path = `/catalog-service/api/search?search=${encodeURIComponent(TERMS[pickIndex % TERMS.length])}&page=1&pageSize=10&includeFilters=true`;
  }
  const res = call('GET', `${path}&probe=${PROBE}`, null, 'search');
  const body = json(res) || {};
  const found = (body.product && body.product.content) || [];
  if (res.status !== 200 || body.searchTimedOut || !found.length) {
    return record('search', n, 'failed', res.status !== 200 ? `検索 ${res.status}` : (body.searchTimedOut ? '検索タイムアウト' : '結果 0 件'));
  }
  pause(0.3, 1);
  const first = found[0];
  const detail = call('GET', `/catalog-service/api/product/${encodeURIComponent(first.slug || first.id)}?probe=${PROBE}`, null, 'product');
  if (detail.status !== 200) {
    return record('search', n, 'failed', `商品詳細 ${detail.status}`);
  }
  return record('search', n, 'ok');
}

// ── 購入: 合成商品をカートに入れる → 注文 → 結末に応じて ───────────────────────────────
function refund(access, trackingId) {
  return call('POST', '/order-service/api/order/refund', { trackingId, reason: 'synthetic journey' }, 'refund', bearer(access));
}

function cancelDelivery(access, orderId) {
  return call('POST', `${DELIVERIES}/order/${encodeURIComponent(orderId)}/cancel`, {}, 'delivery_cancel', bearer(access));
}

function purchase(p) {
  const key = p.n;
  const productId = PRODUCTS[p.product % Math.max(1, PRODUCTS.length)];
  const access = signIn(p.email);
  if (!access || !productId) {
    return record('purchase', key, 'failed', access ? '合成商品 id がない' : 'ログイン失敗');
  }
  const infoRes = call('GET', `/catalog-service/api/cart/${encodeURIComponent(productId)}?style=0&size=0`, null, 'cart_info', bearer(access));
  if (infoRes.status !== 200) {
    return record('purchase', key, 'failed', `カート情報 ${infoRes.status}`);
  }
  const info = json(infoRes) || {};
  const line = Object.assign({}, info, { qty: 1, _uid: `${productId}_0_0` });
  const add = call('PUT', '/cart-service/api/cart/items', line, 'cart_add', bearer(access));
  if (add.status !== 200) {
    return record('purchase', key, 'failed', `カート追加 ${add.status}`);
  }
  const mine = (json(add) || []).filter((l) => String(l.id) === String(productId));
  const save = call('POST', '/cart-service/api/cart/savecart', { products: mine.length ? mine : [line] }, 'cart_save', bearer(access));
  if (save.status !== 200) {
    return record('purchase', key, 'failed', `チェックアウト保存 ${save.status}`);
  }
  pause();
  const create = call('POST', '/order-service/api/order/create',
    { shippingAddress: FALLBACK_ADDRESS, paymentMethod: 'synthetic', couponApplied: '' }, 'order_create',
    Object.assign({ 'Idempotency-Key': idempotencyKey() }, bearer(access)));
  const orderId = (json(create) || {}).orderId;
  if (create.status !== 200 || orderId === undefined || orderId === null) {
    return record('purchase', key, 'failed', `注文作成 ${create.status}`);
  }
  const data = { orderId, email: p.email, ending: p.ending, product: p.product, stage: 'created' };
  const fail = (detail) => record('purchase', key, 'failed', detail, data);
  const trackingId = orderOf(access, orderId).trackingId;
  if (!trackingId) {
    return fail('注文を読み直せなかった(trackingId なし)');
  }
  let slowest = 0;
  const until = (cond) => {
    const w = waitFor(cond);
    slowest = Math.max(slowest, w.ms);
    return w.found;
  };
  pause();

  if (p.ending === 'B') {   // 決済前の取消 — 元帳に行ができない
    const cancel = call('POST', '/order-service/api/order/payment/paypal/cancel', { trackingId }, 'order_cancel', bearer(access));
    if (cancel.status !== 200 || !until(() => orderOf(access, orderId).orderStatus === 'CANCELED')) {
      return fail(`決済前の取消 ${cancel.status} — CANCELED にならなかった`);
    }
    data.stage = 'canceled';
    return record('purchase', key, waitOutcome(true, slowest), '', data);
  }

  const pay = call('POST', '/order-service/api/order/payment/synthetic/confirm', { trackingId }, 'synthetic_pay', bearer(access));
  if (pay.status !== 200 || !until(() => reached(orderOf(access, orderId).orderStatus, 'PAID'))) {
    return fail(`合成決済 ${pay.status} — PAID にならなかった`);
  }
  data.stage = 'paid';

  if (p.ending === 'C' || p.ending === 'D') {
    let res = p.ending === 'C' ? refund(access, trackingId) : null;
    if (!res || res.status !== 200) {
      // D — または C がすでに発送段階: 配送を取り消して PAID に戻してから返金
      if (res && res.status !== 400) {
        return fail(`返金 ${res.status}`);
      }
      if (!until(() => deliveryOf(access, orderId) !== null)) {
        return fail('決済後に配送が作られなかった');
      }
      const cancel = cancelDelivery(access, orderId);
      if (cancel.status !== 200 || (json(cancel) || {}).cancelled !== true) {
        return fail(`配送取消 ${cancel.status}`);
      }
      if (!until(() => orderOf(access, orderId).orderStatus === 'PAID')) {
        return fail('配送取消の後に注文が PAID に戻らなかった');
      }
      res = refund(access, trackingId);
      if (res.status !== 200) {
        return fail(`配送取消後の返金 ${res.status}`);
      }
    }
    if (!until(() => orderOf(access, orderId).orderStatus === 'REFUNDED')) {
      return fail('返金の後に REFUNDED にならなかった');
    }
    data.stage = 'refunded';
  }
  // A · E — 配送は次の日から追う(followup)。
  return record('purchase', key, waitOutcome(true, slowest), '', data);
}

// ── 日をまたぐ注文: 発送後の取消(拒否を期待) → 配送完了 → 購入確定 ────────────────────
const completedToday = [];

function followup(f) {
  const access = signIn(f.email);
  if (!access) {
    return record('followup', f.orderId, 'failed', 'ログイン失敗');
  }
  let order = orderOf(access, f.orderId);
  if (!order.orderStatus) {
    return record('followup', f.orderId, 'failed', '注文を読めなかった');
  }
  const data = { stage: f.stage };
  if (order.orderStatus === 'CANCELED' || order.orderStatus === 'REFUNDED') {
    // A · E が取消 · 返金されていれば、ジャーニーがやっていないことだ。
    data.stage = order.orderStatus === 'CANCELED' ? 'canceled' : 'refunded';
    const unexpected = f.ending === 'A' || f.ending === 'E';
    return record('followup', f.orderId, unexpected ? 'failed' : 'ok', unexpected ? `想定外の ${order.orderStatus}` : '', data);
  }
  if (f.ending === 'E' && !f.rejected) {
    const delivery = deliveryOf(access, f.orderId);
    if (delivery && pickedUp(delivery.status)) {
      const cancel = cancelDelivery(access, f.orderId);
      pause();
      const back = refund(access, order.trackingId);
      const verdict = judgeRejection(cancel.status, back.status);
      data.rejected = true;
      if (verdict.outcome === 'failed') {
        data.stage = 'failed';
        return record('followup', f.orderId, 'failed', `発送後の取消が拒否されなかった — ${verdict.detail}`, data);
      }
      order = orderOf(access, f.orderId);
    }
  }
  if (order.orderStatus === 'DELIVERED') {
    const confirm = call('POST', `/order-service/api/order/${encodeURIComponent(f.orderId)}/confirm`, {}, 'order_confirm', bearer(access));
    if (confirm.status !== 200 || (json(confirm) || {}).orderStatus !== 'COMPLETED') {
      return record('followup', f.orderId, 'failed', `購入確定 ${confirm.status}`, data);
    }
    order.orderStatus = 'COMPLETED';
  }
  if (order.orderStatus === 'COMPLETED') {
    data.stage = 'completed';
    completedToday.push(String(f.orderId));
    return record('followup', f.orderId, 'ok', '', data);
  }
  data.stage = reached(order.orderStatus, 'DISPATCHED') ? 'dispatched' : 'paid';
  if (daysBetween(f.created, PLAN.date) >= STUCK_AFTER_DAYS) {
    data.stage = 'failed';
    return record('followup', f.orderId, 'failed', `${STUCK_AFTER_DAYS}日目も ${order.orderStatus} — 配送が終わらない`, data);
  }
  return record('followup', f.orderId, 'ok', '', data);   // まだ配送中 — 明日もう一度
}

// ── レビュー: 受け取った注文の合成商品にだけ ─────────────────────────────────────
function review(c, rating, textIndex) {
  const access = signIn(c.email);
  const productId = PRODUCTS[(c.product || 0) % Math.max(1, PRODUCTS.length)];
  if (!access || !productId) {
    return record('review', c.orderId, 'failed', access ? '合成商品 id がない' : 'ログイン失敗');
  }
  const info = json(call('GET', `/catalog-service/api/cart/${encodeURIComponent(productId)}?style=0&size=0`, null, 'cart_info', bearer(access))) || {};
  const body = { rating, review: `合成ジャーニーのレビュー ${PLAN.date} #${textIndex % 1000}`, style: { color: (info.color && info.color.color) || 'default', image: '' }, size: '', fit: '' };
  const multipart = headers(bearer(access));
  delete multipart['Content-Type'];   // multipart — 境界は k6 が付ける
  const res = http.post(`${GATEWAY}/user-service/api/review/add/${encodeURIComponent(productId)}`,
    { review: http.file(JSON.stringify(body), 'review.json', 'application/json') }, { headers: multipart, tags: { name: 'review_add' } });
  if (res.status >= 500 || res.status === 0) {
    serverErrors += 1;
  }
  return record('review', c.orderId, res.status === 200 || res.status === 201 ? 'ok' : 'failed', res.status === 200 || res.status === 201 ? '' : `レビュー ${res.status}`);
}

// ── 退会: 予約(7 日後に匿名化) ──────────────────────────────────────────
function withdraw(email) {
  const access = signIn(email);
  if (!access) {
    return record('withdrawal', email, 'failed', 'ログイン失敗');
  }
  const res = call('POST', '/user-service/api/user/withdrawal', { password: passwordFor(email), reason: 'synthetic journey' }, 'withdrawal', bearer(access));
  const done = res.status === 200 && (json(res) || {}).pending === true;
  return record('withdrawal', email, done ? 'ok' : 'failed', done ? '' : `退会 ${res.status}`);
}

export default function journey() {
  if (KEY.length < 32) {
    console.log(resultLine({ step: 'abort', key: '', outcome: 'failed', detail: '鍵(SYNTHETIC_JOURNEY_KEY)がないか短い' }));
    exec.test.abort('鍵なし');
  }
  const homeRes = getWhenReachable(`/catalog-service/api/content/home?probe=${PROBE}`, { headers: headers() });
  const home = homeRes.status === 200 ? (json(homeRes) || {}) : {};
  const categoryIds = Array.from(new Set(((home.sections) || []).map((s) => s.categoryId).filter(Boolean).map(String)));

  for (const email of PLAN.signups) {
    signup(email);
    pause(3, 5);   // 登録ルートは IP ごとに毎秒 1(バースト 10) — 登録一つが三つのリクエスト
  }
  PLAN.searches.forEach((pickIndex, i) => {
    search(i + 1, pickIndex, categoryIds);
    pause();
  });
  for (const p of PLAN.purchases) {
    purchase(p);
    pause(1, 3);
  }
  for (const f of PLAN.followups) {
    followup(f);
    pause(1, 3);
  }
  const ready = PLAN.reviews.candidates.filter((c) => c.stage === 'completed' || completedToday.includes(String(c.orderId)));
  for (let i = 0; i < PLAN.reviews.count; i++) {
    if (i < ready.length) {
      review(ready[i], PLAN.reviews.rating[i], PLAN.reviews.text[i]);
      pause(1, 3);
    } else {
      record('review', `short-${i + 1}`, 'short', '受け取った注文が足りない');
    }
  }
  for (const email of PLAN.withdrawals) {
    withdraw(email);
    pause(1, 3);
  }
}
