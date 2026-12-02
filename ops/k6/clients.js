// 客の IP の模倣 · 負荷 VM の分割 — lib.js と ops/53 が使う。k6 モジュールを使わない純粋関数なので LoadK6ScriptTest が node で動かしてみる(docs/83 §2.6)。
//
// ゲートウェイの流入制限キーはログインユーザー → CF-Connecting-IP → ソケットアドレスだ(CustomUserKeyResolver)。本番は Cloudflare エッジが
// CF-Connecting-IP を実際の客の IP で上書きし、実習クラスターにはエッジがないのですべてのリクエストが Traefik Pod の IP 一つに見える — 負荷 VM を
// 増やしてもゲートウェイにとっては客一人だ。CLIENT_IPS=N なら VU ごとに試験用帯域(198.18.0.0/15、RFC 2544)のアドレスをそのヘッダーに載せる:
// 実習でも本番と同じく客ごとにバケットができる。本番ではエッジが上書きするので何も起きない(そして ops/53 は本番アドレスを拒否する)。

export const CLIENT_IP_MAX = 65536;

/** VU 番号(1 から) → 客の IP。count 個を使い回し、offset は他の負荷 VM と重ならないように(SPLIT)。 */
export function clientIp(vuId, count, offset = 0) {
  if (!(count > 0)) {
    return null;
  }
  const n = offset + ((Math.max(1, vuId) - 1) % count);
  return `198.18.${Math.floor(n / 256) % 256}.${n % 256}`;
}

/** "i/n" → { part, of } — 1 ≤ i ≤ n ≤ 16。誤りなら null。 */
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
 * デモアカウントのログインの客 IP と待ち時間 — setup() がアカウント i(0 から)ごとに呼ぶ。
 *
 * <p>ログインはまだログイン前なのでゲートウェイの流入制限キーが客の IP だ(ログイン経路は毎秒 1 · バースト 10 — セキュリティ設定なので測定でも上げ
 * ない)。setup() は VU 0 なので、以前はアカウント 200 個がすべて一つの IP(Traefik Pod)でログインし 9 個以降は 1.1 秒ずつ — 段ごとに約 4 分、
 * order の天井 4 つなら約 17 分がログインだった(2026-11-25)。loginIps = L > 0 ならアカウントごとに試験帯域の後ろ半分(198.18.128.0 ~)の L 個を
 * 使い回す: IP ごとにバケットが別なので IP 一つに 9 回が溜まる前(i < 9·L)は待たず、その後は L 個が一緒に毎秒 1 ずつ(1.1 / L 秒)。
 * ログイン後のリクエストはログインユーザーのキーでまとまるので測定条件は同じ。L = 0 なら以前のまま(IP なし · 9 個以降 1.1 秒)。
 */
export const LOGIN_IP_BASE = 32768;   // 198.18.128.0 — 客の模倣(CLIENT_IPS、前側)と重ならないように

export function loginPlan(i, loginIps) {
  const per = 9;   // バースト 10 — 一つの IP に 9 回まではすぐ
  if (!(loginIps > 0)) {
    return { ip: null, waitSeconds: i >= per ? 1.1 : 0 };
  }
  const n = LOGIN_IP_BASE + (i % loginIps);
  return {
    ip: `198.18.${Math.floor(n / 256) % 256}.${n % 256}`,
    waitSeconds: i >= per * loginIps ? Math.round((1.1 / loginIps) * 1000) / 1000 : 0,
  };
}
