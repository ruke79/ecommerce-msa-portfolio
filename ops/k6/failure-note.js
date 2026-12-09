// 失敗応答一行 — k6 が 4xx · 5xx 本文の文言を VU ごとに数行だけ画面(summary.txt)に残す。純粋モジュール(node 試験)。
//
// 🐛 2026-12-08 実習 D: 注文作成 4xx 10件の原因を見つけられなかった — 実習 order ポッドのログは負荷中数分で回転し(kubelet
// 10Mi · リクエストごとに INFO 数行) 回の前半が消え、実習 Loki にはログがない。原因の文言は応答本文にあった。
// トークン · メールを載せないよう: JSON なら message · error のみ、でなければ先頭 120字、メール形式は隠す。

export const FAILURE_NOTES_PER_VU = 3;

export function failureNote(name, status, body) {
  let text = String(body == null ? '' : body);
  try {
    const j = JSON.parse(text);
    if (j && typeof j === 'object') {
      text = String(j.message || j.error || j.detail || '');
    }
  } catch (e) {
    // JSON でなければ本文の先頭部分そのまま
  }
  text = text.replace(/\s+/g, ' ').replace(/[^\s@]+@[^\s@]+/g, '<email>').trim().slice(0, 120);
  return `[失敗] ${name} ${status} ${text || '(本文なし)'}`;
}
