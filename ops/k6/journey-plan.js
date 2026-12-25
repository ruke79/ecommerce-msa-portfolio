// 毎日の合成顧客ジャーニーの判定 · 名前作り — k6 モジュールを使わない純粋関数(DailyJourneyScriptTest が node で回す、docs/133 §3 · §6)
//
// 計画(その日の数 · 結末 · 削減)は ops/tools/journey_plan.py が作る — ここは応答を見て「成功 · 失敗 · 遅い」を分ける規則だけ。

export const PROBE = 'daily-journey';

/** 注文状態の順序 — 目標に「届いたか過ぎたか」を見る(PAID · PROCESSING は短くて見えないことがある)。 */
export const ORDER_FLOW = ['NOT_PROCESSED', 'UNPAID', 'PAID', 'PROCESSING', 'DISPATCHED', 'DELIVERED', 'COMPLETED'];

export function reached(status, target) {
  const a = ORDER_FLOW.indexOf(status);
  const b = ORDER_FLOW.indexOf(target);
  return a >= 0 && b >= 0 && a >= b;
}

/** 配送業者が荷物を引き取った後か — このときから配送取消は拒否される(DeliveryService — PENDING · INFO_RECEIVED までだけ取消)。 */
const BEFORE_PICKUP = ['PENDING', 'INFO_RECEIVED', 'CANCELLED'];

export function pickedUp(deliveryStatus) {
  return typeof deliveryStatus === 'string' && deliveryStatus.length > 0 && !BEFORE_PICKUP.includes(deliveryStatus);
}

/** 待った時間の判定(§3) — 60 秒以内は成功 · 5 分以内は遅い · それ以外は失敗。 */
export const SLOW_AFTER_MS = 60 * 1000;
export const FAIL_AFTER_MS = 5 * 60 * 1000;

export function waitOutcome(found, elapsedMs) {
  if (!found || elapsedMs > FAIL_AFTER_MS) {
    return 'failed';
  }
  return elapsedMs > SLOW_AFTER_MS ? 'slow' : 'ok';
}

/**
 * 結末 E — 発送後の取消は「拒否されて」合格: 配送取消 409 · 直接の返金 400。
 * 一つでも受け入れられれば(200)失敗 — 発送済みの品物の代金がお客様に戻ったという意味だ。
 */
export function judgeRejection(cancelStatus, refundStatus) {
  const wrong = [];
  if (cancelStatus !== 409) {
    wrong.push(`配送取消が ${cancelStatus}(期待 409)`);
  }
  if (refundStatus !== 400) {
    wrong.push(`返金が ${refundStatus}(期待 400)`);
  }
  return { outcome: wrong.length ? 'failed' : 'ok', detail: wrong.join(' · ') };
}

/** メールボックスのメールから登録確認リンクのトークンを取り出す — なければ null。メールのアドレスのホストは使わない(ゲートウェイを呼ぶ)。 */
export function confirmToken(mails) {
  for (const mail of mails || []) {
    for (const link of (mail && mail.links) || []) {
      const m = /\/registrationConfirm\?(?:[^#]*&)?token=([^&#\s]+)/.exec(String(link));
      if (m) {
        return m[1];
      }
    }
  }
  return null;
}

/** 合成アドレス → ユーザー名(3 ~ 20 文字): sj-20261225-01-3958ab@… → sj2026122501ab58 の形。 */
export function usernameFor(email) {
  return String(email).split('@')[0].replace(/[^A-Za-z0-9]/g, '').slice(0, 20);
}

/** 停止の判定(§6) — 連続失敗 5 · 5xx 三つ。 */
export const MAX_CONSECUTIVE_FAILURES = 5;
export const MAX_5XX = 3;

export function shouldAbort(consecutiveFailures, serverErrors) {
  if (serverErrors >= MAX_5XX) {
    return `5xx が ${serverErrors}回`;
  }
  if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
    return `連続失敗 ${consecutiveFailures}回`;
  }
  return '';
}

/** 結果 1 行 — ログ形式(logfmt · raw)で引用符が壊れないようパーセントエンコードする。ops/80 が 'JOURNEY ' の後ろを読む。 */
export function resultLine(record) {
  return `JOURNEY ${encodeURIComponent(JSON.stringify(record))}`;
}

/** 何日も配達されなければ詰まったとみなす(模擬配送業者の一歩は 6 時間 — ふつう 2 日以内)。 */
export const STUCK_AFTER_DAYS = 7;

export function daysBetween(from, to) {
  return Math.round((Date.parse(`${to}T00:00:00Z`) - Date.parse(`${from}T00:00:00Z`)) / 86400000);
}
