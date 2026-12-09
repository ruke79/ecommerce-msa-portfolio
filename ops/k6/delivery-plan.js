// 配送トラフィック試験の段階の形(docs/108 §2) — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で走らせて確かめる)。
//
//   a スモーク 1件(最初から最後まで道がつながるか)
//   b 一定     毎秒 1 · 30分(1,800件) — 遅延が平らか
//   c 集中     毎秒 10 · 3分(1,800件) — セール集中: 決済応答 · 配送作成 Feign · コンシューマーバッチ
//   d 積み上げ 毎秒 RATE(既定 20) · COUNT 件(既定 10,000) — 送り状が一斉に DISPATCHED: ポーラー一周(最初に表れる限界)
// RATE · DURATION を与えると b · c の値を変える。上限: 毎秒 50 · 2時間(実習アカウント · 在庫が耐える範囲 — 超えると拒否)。

export const MAX_RATE = 50;
export const MAX_SECONDS = 7200;

/** DURATION('90s' · '30m' · '1h') → 秒。知らない形なら NaN。 */
export function seconds(text) {
  const m = /^(\d+)(s|m|h)?$/.exec(String(text || '').trim());
  if (!m) {
    return NaN;
  }
  return Number(m[1]) * ({ s: 1, m: 60, h: 3600 }[m[2] || 's']);
}

/** 段階 → { kind: 'once' | 'rate', rate, seconds, orders }。意味のない値なら例外。 */
export function stagePlan(stage, rate, duration, count) {
  const s = String(stage || 'a').toLowerCase();
  if (s === 'a') {
    if (rate || duration || count) {
      throw new Error('a(スモーク)は1件だ — RATE · DURATION · COUNT を外して');
    }
    return { kind: 'once', rate: 0, seconds: 0, orders: 1 };
  }
  const defaults = { b: [1, 1800], c: [10, 180] };
  let r;
  let secs;
  if (s === 'b' || s === 'c') {
    if (count) {
      throw new Error(`${s} は COUNT を受けない — RATE · DURATION で`);
    }
    r = rate ? Number(rate) : defaults[s][0];
    secs = duration ? seconds(duration) : defaults[s][1];
  } else if (s === 'd') {
    if (duration) {
      throw new Error('d は DURATION の代わりに COUNT(積む配送数)で');
    }
    r = rate ? Number(rate) : 20;
    const n = count ? Number(count) : 10000;
    if (!Number.isInteger(n) || n < 1) {
      throw new Error(`COUNT は 1 以上の整数: ${count}`);
    }
    secs = Math.ceil(n / r);
  } else {
    throw new Error(`知らない段階 ${stage} — a · b · c · d`);
  }
  if (!Number.isInteger(r) || r < 1 || r > MAX_RATE) {
    throw new Error(`RATE は 1 ~ ${MAX_RATE} の整数: ${rate}`);
  }
  if (!Number.isFinite(secs) || secs < 10 || secs > MAX_SECONDS) {
    throw new Error(`長さは 10秒 ~ ${MAX_SECONDS / 3600}時間: ${duration || count}`);
  }
  return { kind: 'rate', rate: r, seconds: secs, orders: r * secs };
}

// 客ごとの入金待ち上限(order `BankTransferService.TOO_MANY_PENDING_MESSAGE` · 設定 bank-transfer.max-pending-per-customer、既定 3)の
// 拒否文言 — 韓国語 · 日本語(order client-text.ja.txt)。試験客に注文が集中し運営者確認より速く買うとかかる — 保護装置が正しく
// 動いているのであって欠陥ではない(2026-12-07 実習 D 525件 — すべてその瞬間同じ客の入金待ち 3件以上、docs/108 §8-3-5)。
export const DEPOSIT_CAP_TEXTS = ['입금을 기다리는 주문이 너무 많습니다', '入金待ちの注文が多すぎます'];

/** 入金案内の応答が客ごとの入金待ち上限の拒否か(400 + その文言)。 */
export function depositCapRejected(status, body) {
  return status === 400 && DEPOSIT_CAP_TEXTS.some((t) => String(body || '').includes(t));
}
