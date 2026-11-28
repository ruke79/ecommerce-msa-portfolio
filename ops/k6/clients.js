// 손님 IP 흉내 · 부하 VM 나누기 — lib.js 와 ops/53 이 쓴다. k6 모듈을 쓰지 않는 순수 함수라 LoadK6ScriptTest 가 node 로 돌려 본다(docs/83 §2.6).
// [JA] 客の IP の模倣 · 負荷 VM の分割 — k6 モジュールを使わない純粋関数で、LoadK6ScriptTest が node で動かす。
//
// 게이트웨이의 유입 제한 키는 로그인 사용자 → CF-Connecting-IP → 소켓 주소다(CustomUserKeyResolver). 운영은 Cloudflare 엣지가
// CF-Connecting-IP 를 실제 손님 IP 로 덮어쓰고, 실습 클러스터에는 엣지가 없어 모든 요청이 Traefik 파드 IP 하나로 보인다 — 부하 VM 을
// 늘려도 게이트웨이에게는 손님 하나다. CLIENT_IPS=N 이면 VU 마다 시험용 대역(198.18.0.0/15, RFC 2544)의 주소를 그 헤더에 싣는다:
// 실습에서 운영과 같이 손님마다 버킷이 생긴다. 운영에서는 엣지가 덮어써 아무 일도 없다(그리고 ops/53 은 운영 주소를 거절한다).

export const CLIENT_IP_MAX = 65536;

/** VU 번호(1부터) → 손님 IP. count 개를 돌려 쓰고, offset 은 다른 부하 VM 과 겹치지 않게(SPLIT). */
// [JA] VU 番号(1 から) → 客の IP。count 個を使い回し、offset は他の負荷 VM と重ならないように(SPLIT)。
export function clientIp(vuId, count, offset = 0) {
  if (!(count > 0)) {
    return null;
  }
  const n = offset + ((Math.max(1, vuId) - 1) % count);
  return `198.18.${Math.floor(n / 256) % 256}.${n % 256}`;
}

/** "i/n" → { part, of } — 1 ≤ i ≤ n ≤ 16. 틀리면 null. */
// [JA] "i/n" → { part, of } — 1 ≤ i ≤ n ≤ 16。誤りなら null。
export function splitPart(spec) {
  const m = /^([1-9][0-9]?)\/([1-9][0-9]?)$/.exec(String(spec || ''));
  if (!m) {
    return null;
  }
  const part = Number(m[1]);
  const of = Number(m[2]);
  return part <= of && of <= 16 ? { part, of } : null;
}

/**
 * 데모 계정 로그인의 손님 IP 와 쉬는 시간 — setup() 이 계정 i(0부터)마다 부른다.
 *
 * <p>로그인은 아직 로그인 전이라 게이트웨이 유입 제한 키가 손님 IP 다(로그인 경로 초당 1 · 버스트 10 — 보안 설정이라 측정에서도 올리지
 * 않는다). setup() 은 VU 0 이라 예전에는 계정 200개가 모두 한 IP(Traefik 파드)로 로그인해 9개 뒤로는 1.1초씩 — 계단마다 약 4분,
 * order 천장 넷이면 약 17분이 로그인이었다(2026-11-25). loginIps = L > 0 이면 계정마다 시험 대역 뒤쪽 절반(198.18.128.0 ~)의 L 개를
 * 돌려 쓴다: IP 마다 버킷이 따로라 IP 하나에 9번이 차기 전(i < 9·L)에는 쉬지 않고, 그 뒤로는 L 개가 함께 초당 1 씩(1.1 / L 초).
 * 로그인 뒤의 요청은 로그인 사용자 키로 묶이므로 측정 조건은 같다. L = 0 이면 예전 그대로(IP 없음 · 9개 뒤 1.1초).
 * [JA] ログインの客 IP と待ち時間。以前は 200 アカウントが一つの IP でログインし 9 件以降 1.1 秒ずつ(段ごとに約 4 分)。
 *      L 個の IP を回すと IP ごとにバケットが別で、9·L 件までは待たない。ログイン後の要求はユーザーのキーなので条件は同じ。
 */
export const LOGIN_IP_BASE = 32768;   // 198.18.128.0 — 손님 흉내(CLIENT_IPS, 앞쪽)와 겹치지 않게 [JA] 198.18.128.0 — 客の真似(CLIENT_IPS、前側)と重ならないように

export function loginPlan(i, loginIps) {
  const per = 9;   // 버스트 10 — 한 IP 에 9번까지는 바로 [JA] バースト 10 — 一つの IP に 9 回まではすぐ
  if (!(loginIps > 0)) {
    return { ip: null, waitSeconds: i >= per ? 1.1 : 0 };
  }
  const n = LOGIN_IP_BASE + (i % loginIps);
  return {
    ip: `198.18.${Math.floor(n / 256) % 256}.${n % 256}`,
    waitSeconds: i >= per * loginIps ? Math.round((1.1 / loginIps) * 1000) / 1000 : 0,
  };
}
