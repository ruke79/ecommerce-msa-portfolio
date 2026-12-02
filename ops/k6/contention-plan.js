// 在庫競合の計算 — contention.js が使う。k6 モジュールを使わない純粋関数なので LoadK6ScriptTest が node で回してみる(docs/83 §2.3)。

/**
 * 回 r の時刻 — すべての VU が start に一斉に注文し(一度に集中させる)、release に受け付けられた注文を一斉に取り消す。
 * 回と回の間の gap 秒は、取り消し · 行の削除が終わって在庫が戻る時間である。
 */
export function roundWindow(t0, round, holdSec, gapSec) {
  const start = t0 + round * (holdSec + gapSec) * 1000;
  return { start, release: start + holdSec * 1000 };
}

/**
 * 注文作成 · 振込案内の応答の分類。
 *   ok      — 受け付けられた
 *   short   — 在庫不足で拒否(400 "在庫が不足して …" というメッセージ) — 競合で期待どおりの結果であり、失敗ではない
 *   refused — それ以外の 400(リクエスト · アカウント状態 — 入金待ちの上限など) — シナリオの組み方が誤っている
 *   error   — 5xx · 応答なし · その他
 */
export function classify(status, body) {
  if (status === 200) {
    return 'ok';
  }
  if (status === 400) {
    // 本文の message を見る — JSON がハングルを \uXXXX で書いて送っても(偽サーバーの試験でそうだった)同じ文字である
    let text = String(body || '');
    try {
      const o = JSON.parse(text);
      if (o && typeof o.message === 'string') {
        text = o.message;
      }
    } catch (e) {
      // JSON でなければ本文そのまま
    }
    return /재고가 부족/.test(text) ? 'short' : 'refused';
  }
  return 'error';
}

/**
 * 回の判定 — 受け付けられた注文(振込案内まで進んだもの)が在庫を超えれば過剰販売だ。売れ残り(在庫が残っているのに拒否された客)も別に数える:
 * ロック待ちが長くて拒否されたか、前の回の予約がまだ解けていない。
 */
export function verdict(stock, accepted) {
  return { oversold: Math.max(0, accepted - stock), unsold: Math.max(0, stock - accepted) };
}
