// 연결 상한 시나리오(connections.js)의 계획 — k6 모듈을 쓰지 않는 순수 함수(LoadK6ScriptTest 가 node 로 돌린다). docs/91 §4-1-3.
// [JA] 接続上限シナリオの計画 — k6 モジュールを使わない純粋関数。

/** 액세스 토큰 수명(user-service JWT 15분) — 연결이 끝날 때까지 이 안이어야 서버가 다시 인증을 요구하며 끊지 않는다. [JA] アクセストークンの寿命(user-service JWT 15 分) — 接続が終わるまでこの中でなければ、サーバーが再認証を求めて切る。 */
export const TOKEN_TTL_SECONDS = 15 * 60;
/** 늘리기 + 쥐기의 상한 — 토큰 수명에서 1분 여유. 더 길게 재려면 회차를 나눈다. [JA] 増やす + 保持の上限 — トークンの寿命から 1 分の余裕。もっと長く測るなら回を分ける。 */
export const MAX_WINDOW_SECONDS = TOKEN_TTL_SECONDS - 60;
export const MAX_USERS = 20000;

function seconds(text, name) {
  const m = /^(\d+)(s|m)?$/.exec(String(text).trim());
  if (!m) {
    throw new Error(`${name} 는 '90s' · '5m' 꼴 — '${text}'`);
  }
  return Number(m[1]) * (m[2] === 'm' ? 60 : 1);
}

function int(text, name, lo, hi) {
  const n = Number(text);
  if (!Number.isInteger(n) || n < lo || n > hi) {
    throw new Error(`${name} 는 ${lo} ~ ${hi} 의 정수 — '${text}'`);
  }
  return n;
}

/** 환경 변수 → 계획. 어기면 던진다(k6 는 init 에서 멈춘다). [JA] 環境変数 → 計画。違反すれば投げる(k6 は init で止まる)。 */
export function connectionPlan(env) {
  const users = int(env.USERS || 100, 'USERS(연결 수)', 1, MAX_USERS);
  const rampSeconds = seconds(env.RAMP || '2m', 'RAMP');
  const holdSeconds = seconds(env.HOLD || '5m', 'HOLD');
  if (rampSeconds < 10 || holdSeconds < 30) {
    throw new Error('RAMP ≥ 10초 · HOLD ≥ 30초');
  }
  if (rampSeconds + holdSeconds > MAX_WINDOW_SECONDS) {
    throw new Error(`RAMP + HOLD(${rampSeconds + holdSeconds}초)는 ${MAX_WINDOW_SECONDS}초 이하 — 액세스 토큰 15분 안에 끝나야 `
      + '서버가 다시 인증을 요구하며 연결을 끊지 않는다(그것을 연결 상한으로 잘못 읽는다)');
  }
  const probeRate = int(env.PROBE_RATE || 5, 'PROBE_RATE', 1, 200);
  const probeP99Ms = int(env.PROBE_P99_MS || 300, 'PROBE_P99_MS', 50, 10000);
  const probeMaxVUs = Math.max(20, probeRate * 10);
  // k6 의 VU 번호는 시나리오를 가리지 않고 1 ~ (hold 최대 + probe 최대) — 계정을 그만큼 로그인해 번호 = 계정으로 겹치지 않게
  // [JA] k6 の VU 番号はシナリオを問わず 1 〜 (hold 最大 + probe 最大) — その数だけアカウントにログインし、番号 = アカウントで重ならないように
  return { users, rampSeconds, holdSeconds, probeRate, probeP99Ms, probeMaxVUs, sessions: users + probeMaxVUs };
}

/** 연결 전에 토큰을 갱신할까 — 지금 나이 + 남은 쥘 시간이 수명(1분 여유)을 넘으면. [JA] 接続の前にトークンを更新するか — 今の年齢 + 残りの保持時間が寿命(1 分の余裕)を超えるなら。 */
export function needsRefresh(ageMs, leftMs) {
  return ageMs + leftMs > (TOKEN_TTL_SECONDS - 60) * 1000;
}

/** 연결 하나의 끝 — 'held'(끝 시각까지) · 'rejected'(4xx · 5xx) · 'dropped'(끝 시각 5초 전보다 일찍 끝남). [JA] 接続一つの終わり — 'held'(終了時刻まで) · 'rejected'(4xx · 5xx) · 'dropped'(終了時刻の 5 秒前より早く終わった)。 */
export function outcome(status, endedAtMs, endsAtMs) {
  if (status >= 400) {
    return 'rejected';
  }
  return endedAtMs < endsAtMs - 5000 ? 'dropped' : 'held';
}
