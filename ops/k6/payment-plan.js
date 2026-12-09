// カード決済負荷の純粋部分(docs/109 §1 ①) — 確定経路選び · Stripe Webhook 署名 · イベント本文。k6 モジュールを使わない
// (LoadK6ScriptTest が node で走らせ署名が order-service の StripeWebhookVerifier の規則と同じか見る)。

/** 確定経路と取り分(%) — 実際の客は復帰が大半で、Webhook が先 · 同時 · 二度来る場合が混ざる。合計 100(整数 — 小数を足すと 0.4 + 0.2 が 0.6 を超える)。 */
export const PAY_MIX = [
  ['return', 40],    // ブラウザー復帰(/payment/stripe/confirm)のみ — Webhook が遅れたか抜けた
  ['webhook', 20],   // Webhook のみ — 客がウィンドウを閉じた
  ['both', 30],      // 復帰と Webhook が同時に — 行ロック · 同じ決済の再送
  ['dup', 10],       // Webhook 二度 + 復帰 — Stripe の再試行
];

/** 0 ≤ r < 1 → 経路一つ。 */
export function payMode(r) {
  let acc = 0;
  for (const [mode, share] of PAY_MIX) {
    acc += share;
    if (r * 100 < acc) {
      return mode;
    }
  }
  return PAY_MIX[PAY_MIX.length - 1][0];
}

/** Stripe-Signature ヘッダー — t=<秒>,v1=HMAC-SHA256(キー = whsec_ 文字列そのまま, 本文 = "<t>.<payload>")の16進(StripeWebhookVerifier)。 */
export function stripeSignature(payload, secret, t, hmacHex) {
  return `t=${t},v1=${hmacHex(secret, `${t}.${payload}`)}`;
}

/** checkout.session.completed — サーバーは data.object.id(セッション)だけ読み残りは Stripe に問い直す(模擬サーバー)。 */
export function completedEvent(sessionId, eventId) {
  return JSON.stringify({ id: eventId, object: 'event', type: 'checkout.session.completed',
    data: { object: { id: sessionId, object: 'checkout.session' } } });
}
