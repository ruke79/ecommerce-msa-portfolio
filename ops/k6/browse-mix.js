// browse のリクエスト比重(BROWSE_MIX) — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で動かす)。docs/91 §4-1-2。
//
// 既定の browse は 1 反復 = ホーム → バナー → 一覧 1 · 2 ページ → 詳細(リクエスト約 5 個)だ。前段(Cloudflare)キャッシュを有効にした後にオリジンへ来るのは
// その形ではない — ホーム · バナー · 最初のページ · 人気商品は前段がほぼすべて受け、オリジンにはロングテールの詳細 · 深いページだけが残る(docs/91 §2-9-1、
// 2026-11-27 実測 · モデル)。BROWSE_MIX を与えると 1 反復 = 比重で選んだリクエスト **1 つ** になり、オリジンが実際に受ける形で天井を測る。
// ⚠️ そのため到着率(RATE · CEILING_RATES)の意味が「反復/秒(≈ リクエスト 5 個)」から「リクエスト/秒」に変わる — 段をその分大きく与える。

/** 選べる種類 — browse.js のリクエスト名と同じ。 */
export const BROWSE_KINDS = ['home', 'banners', 'search', 'search2', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold'];

/** データ規模モード(PRODUCTS)が必要な種類 — 範囲全体から選んだり広い組み合わせを作ったりする。 */
export const NEEDS_SCALE = ['search_deep', 'filter_search', 'product_cold'];

/**
 * あらかじめ決めた比重 — `origin`: 前段キャッシュの後にオリジンへ残る catalog リクエスト(docs/91 §2-9-1 のモデル、5,000 リクエスト/秒 · データセンター 3 か所 · キャッシュ外 10%):
 * ロングテールの詳細 ≈ 449 · 深いページ ≈ 79 · 人気商品 ≈ 19 · 一覧 1 · 2 ページ ≈ 4 リクエスト/秒(合計 ≈ 551) → 81 : 14 : 3 : 1 : 1。
 * キャッシュ外のリクエスト(ログイン · カート · 注文)は browse の外なので入れない。モデルと 2%p 以内かは試験 EdgeCacheToolTest が見る。
 * 🐛 2026-11-27 の最初の版は 54 : 44 : 2 — 深いページを ≈ 370 と誤って数えた(実際は ≈ 79)。その版で測った実習の天井は深いページが 3 倍多い値だ(docs/91 §4-1-2)。
 */
export const PRESETS = {
  origin: 'product_cold:81,search_deep:14,product:3,search:1,search2:1',
};

/** 'k:w,…' またはあらかじめ決めた名前 → { kind: 比重 }(合計で割らない)。空なら null(以前の browse)。 */
export function parseBrowseMix(text, scale) {
  const raw = String(text || '').trim();
  if (!raw) {
    return null;
  }
  const spec = PRESETS[raw] || raw;
  const mix = {};
  for (const part of spec.split(',').map((s) => s.trim()).filter(Boolean)) {
    const [kind, w] = part.split(':');
    if (!BROWSE_KINDS.includes(kind)) {
      throw new Error(`BROWSE_MIX 의 모르는 종류 '${kind}' — ${BROWSE_KINDS.join(' · ')} 또는 ${Object.keys(PRESETS).join(' · ')}`);
    }
    const weight = Number(w);
    if (!Number.isFinite(weight) || weight < 0) {
      throw new Error(`BROWSE_MIX 의 비중은 0 이상의 수 — '${part}'`);
    }
    mix[kind] = weight;
  }
  const total = Object.values(mix).reduce((a, b) => a + b, 0);
  if (total <= 0) {
    throw new Error('BROWSE_MIX 의 비중 합이 0 이다');
  }
  const scaleOnly = Object.keys(mix).filter((k) => mix[k] > 0 && NEEDS_SCALE.includes(k));
  if (scaleOnly.length && !scale) {
    throw new Error(`BROWSE_MIX 의 ${scaleOnly.join(' · ')} 는 데이터 규모 모드에서만 — PRODUCTS 를 함께 준다(docs/83 §2.1)`);
  }
  return mix;
}

/** 比重どおりに種類を 1 つ。 */
export function pickKind(mix, rnd = Math.random) {
  const entries = Object.entries(mix).filter(([, w]) => w > 0);
  const total = entries.reduce((a, [, w]) => a + w, 0);
  let x = rnd() * total;
  for (const [kind, w] of entries) {
    x -= w;
    if (x < 0) {
      return kind;
    }
  }
  return entries[entries.length - 1][0];
}
