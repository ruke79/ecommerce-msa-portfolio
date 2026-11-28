// 연결 상한 시나리오 — 로그인한 손님마다 열어 두는 알림 SSE(`/user-service/api/sse`)를 N 개 열어 둔 채, 보통 요청(둘러보기)이
// 느려지거나 실패하는지 본다(docs/91 §4-1-3). 실행: USERS=<연결 수> ./ops/53-load-k6.sh connections (실습만 — 운영은 거절).
// [JA] 接続上限シナリオ — ログイン客ごとに開く通知 SSE を N 本開いたまま、普通のリクエスト(閲覧)が遅くなるか失敗するかを見る。
//
// 왜: 요청/초 천장(§4-1)은 요청이 짧게 끝난다는 전제다. 로그인한 손님은 페이지에 있는 동안 SSE 하나를 쥔다(Notification.js) —
//     손님 수가 늘면 '열린 연결 수' 가 게이트웨이(Netty · 백엔드 연결 풀) · user-service(Tomcat 연결 · 메모리) · cloudflared 를
//     요청/초보다 먼저 누를 수 있다. SSE 라우트(`user-service-auth`)에는 격벽 · 시간 상한이 없다 — 막는 것은 연결 자원뿐이다.
//
// 모양:
//   · setup — 데모 계정 USERS + 탐침 VU 몫 로그인(ops/48 — 계정이 그만큼 있어야 한다). SSE 는 로그인 세션(sessionId)마다 하나라(NotificationService.userEmitters)
//     연결 N 개 = 계정 N 개. 계정 하나를 두 VU 가 쓰면 서로 밀어낸다.
//   · hold — VU 하나 = SSE 하나. RAMP 동안 0 → USERS 로 늘리고 HOLD 동안 쥔다. 요청은 끝나지 않으니 k6 의 시간 상한으로 끊는다
//     (끝 시각까지). 끝 시각 전에 끝나면(서버가 닫음 · 오류) `sse_dropped`, 곧바로 4xx · 5xx 면 `sse_rejected`.
//   · probe — RAMP 뒤 HOLD 동안 PROBE_RATE 요청/초로 홈 · 상품 상세(로그인 없음) — 열린 연결이 보통 요청을 늦추는지.
//   판정: sse_rejected · sse_dropped 0 · probe p99 ≤ PROBE_P99_MS · probe 5xx 0. 단계마다 USERS 를 올려(500 · 1000 · 2000 …) 다시.
//   서버 쪽은 Prometheus 로 — tomcat_connections_current_connections{service="user-service"} · 게이트웨이 파드 메모리 · CPU(docs/91 §4-1-3).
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
  // VU 번호(1 ~ 연결 수 + 탐침 최대 VU) = 계정 — 탐침 VU 몫까지 로그인해 두 연결이 한 계정을 나눠 쓰지 않게(서로 밀어낸다)
  // [JA] VU 番号(1 〜 接続数 + 探針の最大 VU) = アカウント — 探針 VU の分までログインし、二つの接続が一つのアカウントを分け合わないように(互いに押し出す)
  const sessions = loginSessions(password, PLAN.sessions, ID_OFFSET);
  console.log(`connections: SSE ${USERS} 개 · 늘리기 ${PLAN.rampSeconds}초 · 쥐기 ${PLAN.holdSeconds}초 · 탐침 ${PLAN.probeRate}/초`
    + ` (p99 ≤ ${PLAN.probeP99Ms}ms) — 끝 시각까지 열어 둔다`);
  // 끝 시각(모든 VU 공통) — setup 이 끝난 뒤 시나리오가 시작한다
  // [JA] 終了時刻(全 VU 共通) — setup が終わった後にシナリオが始まる
  return { sessions, products, endsAt: Date.now() + (PLAN.rampSeconds + PLAN.holdSeconds) * 1000 };
}

let session = null;

export function hold(data) {
  if (!session) {
    // VU 하나 = 계정 하나 — 번호가 계정 수를 넘으면 계획이 틀린 것(나머지로 돌리면 두 VU 가 한 계정을 쓴다)
    // [JA] VU 一つ = アカウント一つ — 番号がアカウント数を超えたら計画の誤り(余りで回すと二つの VU が一つのアカウントを使う)
    const s = data.sessions[exec.vu.idInTest - 1];
    if (!s) {
      fail(`VU ${exec.vu.idInTest} 에 계정이 없다(로그인 ${data.sessions.length}) — connections-plan.js 의 sessions`);
    }
    session = Object.assign({}, s);
  }
  const left = data.endsAt - Date.now();
  if (left < 2000) {
    sleep(1);   // 끝 무렵 — 다시 붙지 않고 기다린다(빈 반복을 돌지 않게) [JA] 終わり際 — つなぎ直さずに待つ(空の反復を回さないように)
    return;
  }
  // 액세스 토큰 15분 — 연결이 끝날 때까지 수명 안이 되게 연결 전에 갱신(setup 이 길면 앞 계정의 토큰은 이미 낡았다)
  // [JA] アクセストークン 15 分 — 接続が終わるまで寿命内になるよう接続の前に更新(setup が長いと前のアカウントのトークンはもう古い)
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
    // 끝 시각보다 일찍 끝났다 — 서버가 닫았거나(status 200) 연결이 끊겼다(status 0)
    // [JA] 終了時刻より早く終わった — サーバーが閉じたか(status 200)接続が切れた(status 0)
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
