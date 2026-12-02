// 接続上限シナリオ(connections.js)の計画 — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で回す)。docs/91 §4-1-3。

/** アクセストークンの寿命(user-service JWT 15分) — 接続が終わるまでこの範囲内でないと、サーバーが再認証を求めて切断する。 */
export const TOKEN_TTL_SECONDS = 15 * 60;
/** 増やす + 保持の上限 — トークン寿命から1分の余裕。もっと長く測るなら回を分ける。 */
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

/** 環境変数 → 計画。違反すれば例外を投げる(k6 は init で止まる)。 */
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
  // k6 の VU 番号はシナリオを問わず 1 ~ (hold 最大 + probe 最大) — その数だけアカウントにログインし、番号 = アカウントで重ならないようにする
  return { users, rampSeconds, holdSeconds, probeRate, probeP99Ms, probeMaxVUs, sessions: users + probeMaxVUs };
}

/** 接続の前にトークンを更新するか — 今の経過時間 + 残りの保持時間が寿命(1分の余裕)を超えるなら。 */
export function needsRefresh(ageMs, leftMs) {
  return ageMs + leftMs > (TOKEN_TTL_SECONDS - 60) * 1000;
}

/** 接続ひとつの終わり — 'held'(終了時刻まで) · 'rejected'(4xx · 5xx) · 'dropped'(終了時刻の5秒前より早く終わった)。 */
export function outcome(status, endedAtMs, endsAtMs) {
  if (status >= 400) {
    return 'rejected';
  }
  return endedAtMs < endsAtMs - 5000 ? 'dropped' : 'held';
}
