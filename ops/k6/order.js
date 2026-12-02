// 注文シナリオ — ログインしたデモユーザーが商品を見てカートに入れ、銀行振込で注文する。実行: ./ops/53-load-k6.sh order (docs/83 §2)。
//
// 1 回の反復 = 画面での 1 回の購入:
//   商品詳細 → カート投入情報(catalog) → カート投入(cart) → チェックアウト保存 → チェックアウト · 配送先の読み込み → 注文(Idempotency-Key)
//   → 注文詳細(trackingId) → 銀行振込の案内 → (既定) 振込取消 · 行の削除
// 書き込み経路をすべて通る — 在庫予約(gRPC) · 注文アウトボックス · Kafka · カートキャッシュ。
//
// 最後に振込を取り消す理由: 振込待ちの注文は客ごとに 3 件まで(bank-transfer.max-pending-per-customer)で、在庫を 49 時間押さえる —
// そのままにすると同じアカウントの 4 回目の反復から 400 になり、何度か回すと在庫が尽きる。KEEP_ORDERS=1 なら取り消さない(一度だけ見るとき)。
//
// ログインは setup() で一つずつ、ゆっくり(ログインの流入制限は毎秒 1 · バースト 10 — 変えられない)。アカウント一つは VU 一つだけが使う:
// リフレッシュトークンがローテーションするので、二つが同時に更新すると遅いほうがそのログインを終わらせる(RefreshTokenController)。だから maxVUs = USERS。
import http from 'k6/http';
import { sleep, fail } from 'k6';
import exec from 'k6/execution';
import { Trend } from 'k6/metrics';
import { loginSetupTimeout, GATEWAY, getWhenReachable, ok, json, homeOrFail, limitsRaisedOrFail, errorThresholds, authHeaders, loginSessions, refresh, purchasable, categories, pick, rate, stages,
  idempotencyKey, FALLBACK_ADDRESS, get } from './lib.js';

const USERS = Number(__ENV.USERS || 100);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
const PEAK = rate(Math.min(10, USERS));
const KEEP = __ENV.KEEP_ORDERS === '1';

// 1 回の購入全体の時間 — 個々のリクエストではなく客が感じるもの
const purchase = new Trend('purchase_duration', true);

export const options = {
  setupTimeout: loginSetupTimeout(USERS),
  scenarios: {
    order: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(USERS, Math.max(5, PEAK * 3)),
      maxVUs: USERS,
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
    'http_req_duration{name:order_create}': ['p(95)<2000'],
    'http_req_duration{name:cart_add}': ['p(95)<1000'],
    purchase_duration: ['p(95)<6000'],
    checks: ['rate>0.99'],
    not_json: ['count<1'],
    ...errorThresholds(['signin', 'token_refresh', 'product', 'cart_info', 'cart_add', 'cart_save', 'checkout', 'address', 'order_create', 'order_detail',
    'bank_transfer_start', 'bank_transfer_cancel', 'cart_remove']),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD 가 없다 — ops/53 이 PASSWORD_FILE 에서 넘긴다');
  }
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'home' } }));
  limitsRaisedOrFail();   // 流入制限を上げていなければここで止まる(smoke は飛ばす)
  const products = purchasable(home);
  if (!products.length) {
    fail('담을 수 있는 상품이 없다(SKU 하나 · 재고 5 이상) — 먼저 ops/44 load');
  }

  const sessions = loginSessions(password, USERS, ID_OFFSET);
  return { products, sessions, categories: categories(home) };
}

// VU ごとのセッション — setup が返したもののコピーから始めてこの VU が更新する
let session = null;

function mySession(data) {
  if (!session) {
    const idx = (exec.vu.idInTest - 1) % data.sessions.length;
    session = Object.assign({}, data.sessions[idx]);
  }
  // アクセストークンは 15 分 — 13 分経ったら更新(画面は期限の 10 秒前)
  if (Date.now() - session.at > 13 * 60 * 1000) {
    if (!refresh(session)) {
      fail('토큰 갱신 실패 — 같은 계정을 두 VU 가 쓰고 있지 않은지(USERS ≥ maxVUs)');
    }
  }
  return session;
}

function send(method, path, body, name, extra = {}) {
  const params = { headers: Object.assign(authHeaders(session.access), extra), tags: { name } };
  return http.request(method, `${GATEWAY}${path}`, body === null ? null : JSON.stringify(body), params);
}

export function order(data) {
  mySession(data);
  const started = Date.now();
  const p = pick(data.products);

  // 商品詳細 → カート投入情報
  ok(send('GET', `/catalog-service/api/product/${encodeURIComponent(p.slug)}`, null, 'product'), 'product');
  sleep(Math.random());
  const infoRes = send('GET', `/catalog-service/api/cart/${encodeURIComponent(p.id)}?style=${p.style}&size=${p.size}`, null, 'cart_info');
  if (!ok(infoRes, 'cart_info')) {
    return;
  }
  const info = json(infoRes);
  const line = Object.assign({}, info, { qty: 1, _uid: `${p.id}_${p.style}_${p.size}` });

  // カート投入 — 応答はカート全体
  const addRes = send('PUT', '/cart-service/api/cart/items', line, 'cart_add');
  if (!ok(addRes, 'cart_add')) {
    return;
  }
  const cart = json(addRes) || [];
  const mine = cart.filter((l) => String(l.id) === String(p.id) && String(l.size) === String(info.size));

  // チェックアウトボタン — 選んだ行だけ保存(残りは選択解除)
  ok(send('POST', '/cart-service/api/cart/savecart', { products: mine.length ? mine : [line] }, 'cart_save'), 'cart_save');
  ok(send('GET', '/cart-service/api/cart/checkout', null, 'checkout'), 'checkout');
  const addrRes = send('GET', '/user-service/api/user/profile/address', null, 'address');
  ok(addrRes, 'address');
  const saved = (json(addrRes) || []).find((a) => a && a.active) || null;
  sleep(Math.random());

  // 注文 — 画面のように試行ごとに新しい冪等キー、銀行振込は paymentMethod "cash"
  const createRes = send('POST', '/order-service/api/order/create',
    { shippingAddress: saved || FALLBACK_ADDRESS, paymentMethod: 'cash', couponApplied: '' },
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

  const awaiting = ok(send('POST', '/order-service/api/order/payment/bank-transfer/start',
    { trackingId, depositorName: '부하시험' }, 'bank_transfer_start'), 'bank_transfer_start');
  purchase.add(Date.now() - started);

  if (!KEEP) {
    // 客が振り込まずに取り消す — 在庫予約を解き、振込待ちの上限(3 件)を空ける。入れた行も抜く(カートが際限なく長くならないように)。
    // 取消は振込案内が成功したときだけ — 失敗した注文は振込待ちではないので取消も 400 になり、一つの失敗が二回数えられた
    // (2026-10-18: 上限に掛かったアカウント一つが start · cancel を両方失敗として上げた)。
    if (awaiting) {
      ok(send('POST', '/order-service/api/order/payment/bank-transfer/cancel', { trackingId }, 'bank_transfer_cancel'),
        'bank_transfer_cancel');
    }
    const colorId = info.color && info.color.id;
    ok(send('DELETE', `/cart-service/api/cart/items?productId=${encodeURIComponent(p.id)}&colorId=${encodeURIComponent(colorId)}`
      + `&size=${encodeURIComponent(info.size || '')}`, null, 'cart_remove'), 'cart_remove');
  }
}

export default order;
