// k6 シナリオ共通 — 画面(frontend/src/util/api.js)と同じアドレス · 同じヘッダー。実行は ops/53-load-k6.sh (docs/83)。
//
// 応答が JSON かを常に見る — 🐛 デモのイングレスが API をフロントへ送っていた頃(2026-10-17 以前)はすべての API が index.html の 200 で、
// ステータスコードだけを見る検査はすべて「成功」だった。
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { clientIp, loginPlan } from './clients.js';
import { failureNote, FAILURE_NOTES_PER_VU } from './failure-note.js';

export const GATEWAY = (__ENV.GATEWAY || 'https://shop.lab').replace(/\/+$/, '');

// 流入制限(429)は失敗と別に数える — 制限が働いたのかサーバーが耐えられなかったのかを分けて読む(docs/19 §4)。
export const rateLimited = new Counter('rate_limited');
export const notJson = new Counter('not_json');
// 429 以外の失敗を種類別に数える — 🐛 2026-10-18: 要約に http_req_failed の比率だけが残り、cart_add の失敗 464 件 · browse の 1.06% が
// 5xx(サーバー)か 4xx(データ · リクエスト)かタイムアウトか分からなかった。エンドポイント別の値は errorThresholds が要約に残す。
export const errors5xx = new Counter('errors_5xx');
export const errors4xx = new Counter('errors_4xx');
export const noResponse = new Counter('errors_no_response');
// 検索が上限(5秒)を超え '見つからない' 200(searchTimedOut — catalog SearchService.timedOut、2026-12-06 前は 503)を受けたリクエスト。
// 客には結果のない失敗なので errors_5xx にも一緒に数える — 閾値 · 毎日試験の停止判定が以前の 503 と同じに見る。
export const searchTimedOut = new Counter('search_timed_out');

/**
 * エンドポイント別のエラー数を要約(--summary-export)に残す閾値 — 常に通過する(count>=0)。k6 は閾値をかけたサブ指標だけを要約に書く。
 * シナリオの thresholds に展開して入れる: { ..., ...errorThresholds(['home', ...]) }。
 */
export function errorThresholds(names) {
  const t = {};
  for (const n of names) {
    t[`errors_5xx{name:${n}}`] = ['count>=0'];
    t[`errors_4xx{name:${n}}`] = ['count>=0'];
  }
  return t;
}

// 合成リクエストの印 — ゲートウェイ · サービスが指標タグ traffic=synthetic で分ける(許可リストの値だけ、docs/118)。キャッシュキーは変えない。
export const SYNTHETIC = __ENV.SYNTHETIC || 'k6';
export const BASE_HEADERS = {
  'X-Synthetic': SYNTHETIC,
  'Content-Type': 'application/json',
  Accept: 'application/json',
  MultiLogin: 'false',
  'Accept-Language': 'ko',
};

// 客の IP の模倣(docs/83 §2.6) — CLIENT_IPS 個を VU ごとに使い回す。他の負荷 VM とは CLIENT_IP_OFFSET で重ならない(ops/53 SPLIT)。
export const CLIENT_IPS = Number(__ENV.CLIENT_IPS || 0);
const CLIENT_IP_OFFSET = Number(__ENV.CLIENT_IP_OFFSET || 0);

/** この VU のリクエストヘッダー — 客の IP を模倣するなら CF-Connecting-IP を足す(setup は VU 0 → 最初のアドレス)。 */
export function baseHeaders() {
  const ip = clientIp(exec.vu.idInTest, CLIENT_IPS, CLIENT_IP_OFFSET);
  return ip ? Object.assign({}, BASE_HEADERS, { 'CF-Connecting-IP': ip }) : BASE_HEADERS;
}

/** 応答 1 つを判定する — 期待ステータス · JSON。429 は rate_limited へ。 */
let failureNotes = 0;   // VU ごと(モジュール状態は VU ごとに別)

export function ok(res, name, expected = 200) {
  if (res.status === 429) {
    rateLimited.add(1, { name });
  } else if (res.status === 0) {
    noResponse.add(1, { name });
  } else if (res.status >= 500) {
    errors5xx.add(1, { name });
  } else if (res.status >= 400 && res.status !== expected) {
    errors4xx.add(1, { name });
  }
  // 失敗文言を VU ごとに数行だけ — 回の後サーバーログが回転して無くても原因を読む(failure-note.js)
  if (res.status >= 400 && res.status !== 429 && res.status !== expected && failureNotes < FAILURE_NOTES_PER_VU) {
    failureNotes += 1;
    console.warn(failureNote(name, res.status, res.body));
  }
  const type = String(res.headers['Content-Type'] || '');
  const isJson = type.includes('application/json');
  if (res.status === 200 && isJson && res.body && String(res.body).includes('"searchTimedOut":true')) {
    searchTimedOut.add(1, { name });
    errors5xx.add(1, { name });
  }
  if (res.status === expected && res.body && String(res.body).length > 0 && !isJson) {
    notJson.add(1, { name });
  }
  return check(res, {
    [`${name} ${expected}`]: (r) => r.status === expected,
    [`${name} json`]: () => expected === 204 || !res.body || String(res.body).length === 0 || isJson,
  });
}

/**
 * 開始前の確認 — ホームが JSON で来るか。HTML なら API がゲートウェイではなくフロント(nginx の index.html)に行った:
 * デモのイングレスにその経路がない — データの問題ではない。
 */
export function homeOrFail(res) {
  const type = String(res.headers['Content-Type'] || '');
  if (res.status !== 200 || !type.includes('application/json')) {
    fail(`ホームの応答が ${res.status} ${type || '(形式なし)'} — JSON でなければ API がゲートウェイへ行っていない(`
      + 'ゲートウェイのイングレスがデプロイされたか)。429 なら流入制限 — しばらくして再度');
  }
  return res.json();
}

/**
 * 開始前の確認 — ゲートウェイの流入制限を上げたか(ops/53 limits load)。非ログインのリクエスト 60 個を一度に送り、429 が一つでも出たら止まる。
 * 🐛 2026-10-18 最初の計測: 制限が既定値(毎秒 20 · バースト 40)のまま browse · order · spike を回し、非ログインのリクエストがすべて Traefik の IP
 *    一つのバケットを分け合った — catalog が受けたリクエストはちょうど毎秒 20 で、browse の失敗 138,046 件のうち 137,981 件が 429 だった。
 *    サービスの容量ではなく制限値を測った結果なのですべて捨てた。smoke は制限を上げる前に回す点検なので飛ばす。
 *    制限自体を測るには ALLOW_RATE_LIMIT=1。
 */
export function limitsRaisedOrFail() {
  // 客の IP を模倣するなら制限は客ごとだ — 既定の制限のまま測るのが目的なので確認しない(docs/83 §2.6)
  if (__ENV.SCENARIO === 'smoke' || __ENV.ALLOW_RATE_LIMIT === '1' || CLIENT_IPS > 0) {
    return;
  }
  const reqs = [];
  for (let i = 0; i < 60; i++) {
    reqs.push(['GET', `${GATEWAY}/catalog-service/api/content/banners`, null, { headers: BASE_HEADERS, tags: { name: 'limit_probe' } }]);
  }
  const limited = http.batch(reqs).filter((r) => r.status === 429).length;
  if (limited > 0) {
    fail(`ゲートウェイの流入制限が既定値に見える — 非ログインのリクエスト 60 件中 ${limited}件が 429。 `
      + 'ホストで ./ops/53-load-k6.sh limits load の後 limits status で確認して再度(docs/83 §3)。制限そのものを測るなら ALLOW_RATE_LIMIT=1');
  }
}

export function json(res) {
  try {
    return res.json();
  } catch (e) {
    return null;
  }
}

/** 認証ヘッダー — ゲートウェイは Bearer を先に見る(JwtAuthorizationGatewayFilterFactory)。 */
export function authHeaders(access) {
  return Object.assign({}, baseHeaders(), { Authorization: `Bearer ${access}` });
}

export function get(path, params = {}) {
  return http.get(`${GATEWAY}${path}`, Object.assign({ headers: baseHeaders() }, params));
}

/**
 * 開始確認用の GET — 応答が status 0(接続そのものができない)なら少し待って再試行する(既定 30 秒)。
 * 🐛 2026-11-21 本番の最初の天井測定: クラスター内の k6 Job Pod の **最初のリクエストが拒否** された(1ms · connection refused) — k3s のネットワークポリシー
 *    (kube-router)が新しい Pod を「同じネームスペース」の許可集合に入れるまで数秒かかる(5 秒後から 200)。setup() がその一回で止まり
 *    測定がまるごと回らなかった。0 以外の状態(429 · 5xx · 4xx)は再試行しない — それは本物の応答だ。
 */
export function getWhenReachable(path, params = {}, seconds = 30) {
  let res = get(path, params);
  for (let waited = 0; res.status === 0 && waited < seconds; waited += 2) {
    sleep(2);
    res = get(path, params);
  }
  return res;
}

/** デモアカウントのメール — ops/48 と同じ番号(7 桁、0 から)。 */
export function demoEmail(n) {
  return `demo${String(n).padStart(7, '0')}@demo.invalid`;
}

/** クッキーの値 1 つ(Set-Cookie から)。 */
function cookieValue(res, name) {
  const c = res.cookies && res.cookies[name];
  return c && c.length ? c[0].value : null;
}

/**
 * ログイン — アクセストークンは応答ヘッダー ACCESS、リフレッシュは REFRESH クッキー(AuthLoginFilter)。2FA · リスク確認の応答は失敗とみなす。
 * クッキージャーは使わない — setup() で受けたトークンを VU ごとに分けて持ち、更新はその VU が自分のクッキーで行う。
 */
export function login(email, password, ip = null) {
  // ip — ログインだけ別の客 IP で(loginPlan)。なければこの VU のヘッダーのまま
  const headers = ip ? Object.assign({}, baseHeaders(), { 'CF-Connecting-IP': ip }) : baseHeaders();
  const res = http.post(`${GATEWAY}/user-service/api/auth/public/signin`, JSON.stringify({ email, password }),
    { headers, jar: new http.CookieJar(), tags: { name: 'signin' } });
  ok(res, 'signin');
  const access = res.headers['Access'] || res.headers['ACCESS'] || res.headers['access'];
  const body = json(res) || {};
  if (res.status !== 200 || !access) {
    return { error: `${res.status} ${body.code || ''}`.trim() };
  }
  return { access, refresh: cookieValue(res, 'REFRESH'), device: cookieValue(res, 'DEVICE'), at: Date.now() };
}

/**
 * loginSessions を呼ぶ setup() の時間上限 — アカウントごとに 3 秒 + 60 秒。
 * 🐛 2026-11-23 実習: 以前の `USERS × 1.2 + 60`(100 人 = 180 秒)は間隔 1.1 秒だけを数えていた — ログイン応答そのもの(パスワードハッシュ ·
 * user-service 1 コア)と 429 の再試行(2 秒)が加わり、order の天井が最初の段の前に `setup() execution timed out after 180 seconds` で止まった。
 */
export const LOGIN_SECONDS_PER_USER = 3;
export function loginSetupTimeout(users) {
  return `${Math.ceil(users * LOGIN_SECONDS_PER_USER) + 60}s`;
}

/**
 * デモアカウントのログイン — setup() でアカウントごとに一度、ゆっくり(ログインの流入制限は毎秒 1 · バースト 10 — 変えられない)。429 なら待って同じアカウントで
 * 再試行。1 アカウントは 1 VU だけが使う — リフレッシュトークンがローテーションするので二つが一緒に更新すると遅い方がそのログインを終わらせる(RefreshTokenController)。
 */
export function loginSessions(password, users, offset) {
  const sessions = [];
  // LOGIN_IPS — ログインだけアカウントごとに別の客 IP で(ops/53 の既定 = USERS)。0 なら以前どおり IP 一つ · 9 個の後 1.1 秒ずつ(clients.js loginPlan)
  const loginIps = Number(__ENV.LOGIN_IPS || 0);
  for (let i = 0; i < users; i++) {
    const plan = loginPlan(i, loginIps);
    if (plan.waitSeconds > 0) {
      sleep(plan.waitSeconds);
    }
    let s = login(demoEmail(offset + i), password, plan.ip);
    for (let tries = 0; s.error && s.error.startsWith('429') && tries < 5; tries++) {
      sleep(2);
      s = login(demoEmail(offset + i), password, plan.ip);
    }
    if (s.error) {
      fail(`ログイン失敗 ${demoEmail(offset + i)}: ${s.error} — アカウントがあるか(ops/48 status) · パスワードファイル`);
    }
    sessions.push(s);
  }
  return sessions;
}

/** トークン更新 — REFRESH クッキーがローテーションする(同じ値を二度使うとそのログインが終わる)。1 アカウントは 1 VU だけが更新する。 */
export function refresh(session) {
  const jar = new http.CookieJar();
  jar.set(GATEWAY, 'REFRESH', session.refresh, { secure: true, http_only: true, path: '/' });
  const res = http.get(`${GATEWAY}/user-service/api/token/refresh`, { headers: baseHeaders(), jar, tags: { name: 'token_refresh' } });
  ok(res, 'token_refresh');
  session.lastStatus = res.status;   // evict.js が追い出し(400)と流入制限(429)を分ける
  const access = res.headers['Access'] || res.headers['ACCESS'] || res.headers['access'];
  if (res.status !== 200 || !access) {
    return false;
  }
  session.access = access;
  session.refresh = cookieValue(res, 'REFRESH') || session.refresh;
  session.at = Date.now();
  return true;
}

/**
 * 到着率の段階 — STAGES="1m:50,3m:50,1m:0" を k6 の stages に。なければ既定値。
 * 目標は毎秒の反復数(arrival-rate) — VU 数ではなく客が来る速度を決める(閉じたモデルはサーバーが遅くなると負荷も減ってボトルネックを隠す)。
 */
export function stages(defaults) {
  const raw = __ENV.STAGES;
  if (!raw) {
    return defaults;
  }
  return raw.split(',').map((s) => {
    const [duration, target] = s.trim().split(':');
    if (!duration || target === undefined || Number.isNaN(Number(target))) {
      fail(`STAGES の形式: 長さ:目標,… (例 1m:50,3m:50,1m:0) — ${s}`);
    }
    return { duration, target: Number(target) };
  });
}

export function rate(def) {
  const r = Number(__ENV.RATE || def);
  if (!(r > 0)) {
    fail(`RATE は正の数 — ${__ENV.RATE}`);
  }
  return r;
}

/** 冪等キー — 画面は試行ごとに 1 つ(8~64 文字 [A-Za-z0-9_-]、OrderService)。 */
export function idempotencyKey() {
  let s = '';
  for (let i = 0; i < 32; i++) {
    s += Math.floor(Math.random() * 16).toString(16);
  }
  return `k6-${s}`;
}

/**
 * カートに入れられる商品 — ホームのセクションで在庫のあるサイズを持つもの。SKU(色)が 1 つの商品を選ぶ:
 * catalog のカート追加(skip(style) — 順序保証のない Set)と cart の確認(skus.get(style))が同じ SKU を指すと確かなのは 1 つのときだけだ。
 */
export function purchasable(home) {
  const out = [];
  for (const section of (home && home.sections) || []) {
    for (const p of section.products || []) {
      const skus = p.skus || [];
      if (skus.length !== 1) {
        continue;
      }
      const sizes = skus[0].sizes || [];
      for (let i = 0; i < sizes.length; i++) {
        if ((sizes[i].quantity || 0) - (sizes[i].onHold || 0) >= 5) {
          out.push({ id: p.id, slug: p.slug, style: 0, size: i });
          break;
        }
      }
    }
  }
  return out;
}

/** 探索画面のカテゴリ id — ホームセクションの categoryId(文字列の TSID)。 */
export function categories(home) {
  const ids = new Set();
  for (const section of (home && home.sections) || []) {
    if (section.categoryId) {
      ids.add(String(section.categoryId));
    }
  }
  return Array.from(ids);
}

export function pick(list) {
  return list[Math.floor(Math.random() * list.length)];
}

/** デモの配送先 — 注文本文の OrderAddressDto(必須 4 項目 + 受取人)。画面は保存済みの既定の配送先をそのまま載せる。 */
export const FALLBACK_ADDRESS = {
  firstname: '부하',
  lastname: '시험',
  address1: '테스트로 1',
  address2: '101동 101호',
  city: '서울',
  state: '서울특별시',
  zipCode: '04524',
  country: 'KR',
  phoneNumber: '010-0000-0000',
};
