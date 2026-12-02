// 接続上限シナリオ — ログインした客ごとに開いておく通知 SSE(`/user-service/api/sse`)を N 個開いたまま、普通のリクエスト(閲覧)が
// 遅くなるか失敗するかを見る(docs/91 §4-1-3)。実行: USERS=<接続数> ./ops/53-load-k6.sh connections (実習のみ — 本番は拒否)。
//
// なぜ: リクエスト/秒の天井(§4-1)はリクエストが短く終わるという前提だ。ログインした客はページにいる間 SSE を一つ握る(Notification.js) —
//     客の数が増えると '開いている接続数' がゲートウェイ(Netty・バックエンド接続プール)・user-service(Tomcat 接続・メモリ)・cloudflared を
//     リクエスト/秒より先に圧迫しうる。SSE ルート(`user-service-auth`)には隔壁・時間上限がない — 抑えるのは接続資源だけだ。
//
// 形:
//   · setup — デモアカウント USERS + プローブ VU 分のログイン(ops/48 — アカウントがその数だけ必要)。SSE はログインセッション(sessionId)ごとに一つなので(NotificationService.userEmitters)
//     接続 N 個 = アカウント N 個。一つのアカウントを二つの VU が使うと互いに押し出す。
//   · hold — VU 一つ = SSE 一つ。RAMP の間に 0 → USERS へ増やし HOLD の間握る。リクエストは終わらないので k6 の時間上限で切る
//     (終了時刻まで)。終了時刻前に終われば(サーバーが閉じた・エラー) `sse_dropped`、すぐに 4xx・5xx なら `sse_rejected`。
//   · probe — RAMP のあと HOLD の間 PROBE_RATE リクエスト/秒でホーム・商品詳細(ログインなし) — 開いた接続が普通のリクエストを遅らせるか。
//   判定: sse_rejected・sse_dropped 0・probe p99 ≤ PROBE_P99_MS・probe 5xx 0。段階ごとに USERS を上げて(500・1000・2000 …)もう一度。
//   サーバー側は Prometheus で — tomcat_connections_current_connections{service="user-service"}・ゲートウェイ Pod のメモリ・CPU(docs/91 §4-1-3)。
import http from 'k6/http';
import { fail, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { GATEWAY, authHeaders, loginSessions, loginSetupTimeout, refresh, getWhenReachable, homeOrFail, purchasable, ok, get, pick } from './lib.js';
import { connectionPlan, needsRefresh, outcome } from './connections-plan.js';

const PLAN = connectionPlan(__ENV);
const USERS = PLAN.users;
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);

export const sseRejected = new Counter('sse_rejected');
export const sseDropped = new Counter('sse_dropped');
export const sseHeld = new Trend('sse_held_seconds');

export const options = {
  setupTimeout: loginSetupTimeout(PLAN.sessions),
  scenarios: {
    hold: {
      executor: 'ramping-vus',
      exec: 'hold',
      startVUs: 0,
      stages: [
        { duration: `${PLAN.rampSeconds}s`, target: USERS },
        { duration: `${PLAN.holdSeconds}s`, target: USERS },
      ],
      gracefulRampDown: '0s',
      gracefulStop: '5s',
    },
    probe: {
      executor: 'constant-arrival-rate',
      exec: 'probe',
      startTime: `${PLAN.rampSeconds}s`,
      duration: `${PLAN.holdSeconds}s`,
      rate: PLAN.probeRate,
      timeUnit: '1s',
      preAllocatedVUs: Math.max(5, PLAN.probeRate * 2),
      maxVUs: PLAN.probeMaxVUs,
    },
  },
  thresholds: {
    sse_rejected: ['count<1'],
    sse_dropped: ['count<1'],
    'http_req_duration{name:probe}': [`p(99)<${PLAN.probeP99Ms}`],
    'http_req_failed{name:probe}': ['rate<0.001'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD 가 없다 — ops/53 이 PASSWORD_FILE 에서 넘긴다');
  }
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'probe' } }));
  const products = purchasable(home);
  // VU 番号(1 ~ 接続数 + プローブ最大 VU) = アカウント — プローブ VU 分までログインしておき、二つの接続が一つのアカウントを分け合わないように(互いに押し出す)
  const sessions = loginSessions(password, PLAN.sessions, ID_OFFSET);
  console.log(`connections: SSE ${USERS} 개 · 늘리기 ${PLAN.rampSeconds}초 · 쥐기 ${PLAN.holdSeconds}초 · 탐침 ${PLAN.probeRate}/초`
    + ` (p99 ≤ ${PLAN.probeP99Ms}ms) — 끝 시각까지 열어 둔다`);
  // 終了時刻(全 VU 共通) — setup が終わったあとシナリオが始まる
  return { sessions, products, endsAt: Date.now() + (PLAN.rampSeconds + PLAN.holdSeconds) * 1000 };
}

let session = null;

export function hold(data) {
  if (!session) {
    // VU 一つ = アカウント一つ — 番号がアカウント数を超えたら計画が誤り(剰余で回すと二つの VU が一つのアカウントを使う)
    const s = data.sessions[exec.vu.idInTest - 1];
    if (!s) {
      fail(`VU ${exec.vu.idInTest} 에 계정이 없다(로그인 ${data.sessions.length}) — connections-plan.js 의 sessions`);
    }
    session = Object.assign({}, s);
  }
  const left = data.endsAt - Date.now();
  if (left < 2000) {
    sleep(1);   // 終わり際 — 再接続せずに待つ(空の繰り返しを回さないように)
    return;
  }
  // アクセストークン 15 分 — 接続が終わるまで寿命内になるよう接続前に更新(setup が長いと前のアカウントのトークンはもう古い)
  if (needsRefresh(Date.now() - session.at, left) && !refresh(session)) {
    sseRejected.add(1, { reason: 'refresh' });
    return;
  }
  const started = Date.now();
  const res = http.get(`${GATEWAY}/user-service/api/sse`, {
    headers: Object.assign(authHeaders(session.access), { Accept: 'text/event-stream', 'Cache-Control': 'no-cache' }),
    timeout: `${Math.ceil(left / 1000)}s`,
    tags: { name: 'sse' },
    responseType: 'none',
  });
  const heldMs = Date.now() - started;
  sseHeld.add(heldMs / 1000);
  const end = outcome(res.status, Date.now(), data.endsAt);
  if (end === 'rejected') {
    sseRejected.add(1, { status: String(res.status) });
  } else if (end === 'dropped') {
    // 終了時刻より早く終わった — サーバーが閉じたか(status 200)接続が切れた(status 0)
    sseDropped.add(1, { status: String(res.status) });
  }
}

export function probe(data) {
  if (data.products.length && Math.random() < 0.5) {
    ok(get(`/catalog-service/api/product/${encodeURIComponent(pick(data.products).slug)}`, { tags: { name: 'probe' } }), 'probe');
  } else {
    ok(get('/catalog-service/api/content/home', { tags: { name: 'probe' } }), 'probe');
  }
}
