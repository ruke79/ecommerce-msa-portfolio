// 検索アドレスの組み立て — browse のデータ規模モードが使う(docs/83 §2.1)。k6 モジュールを使わない純粋関数なので LoadK6ScriptTest が node で動かしてみる。
//
// 🐛 2026-10-19 100 万商品の回(docs/83 §5): 検索の組み合わせがカテゴリー × ページ 50 · 名前検索語 16 個だけで、最初の 1 分半以降はすべて
//    search_cache(60 分)から返った — 100 万件での件数カウント · LIKE のコストは最初の数分にしか見えなかった。SPREAD=1 は組み合わせを広げ
//    要求のほとんどがキャッシュにない組み合わせになるようにする(深いページ · 名前検索のページ · 価格帯フィルター)。

const SEARCH = '/catalog-service/api/search';

/** lo ~ hi(両端を含む)の整数。 */
export function between(lo, hi, rnd = Math.random) {
  return lo + Math.floor(rnd() * (hi - lo + 1));
}

/**
 * カテゴリー一覧の深いページ — 2 ~ deepPages。画面のように includeFilters=false(下の行 — 2026-10-21 から)。
 */
export function deepSearchPath(category, deepPages, rnd = Math.random) {
  const page = between(2, Math.max(2, deepPages), rnd);
  // 画面(browse.jsx)のように 2 ページ目からはメニューを受け取らない — 🐛 2026-10-21 以前は抜けていてサーバー既定値(true)で深いページもメニューを付けて待っていた
  return `${SEARCH}?category=${encodeURIComponent(category)}&page=${page}&pageSize=10&includeFilters=false`;
}

/** 名前検索 — 1 ~ namePages ページ(1 なら常に最初のページ)。最初のページだけフィルターメニューを一緒に受け取る。 */
export function nameSearchPath(term, namePages, rnd = Math.random) {
  const page = between(1, Math.max(1, namePages), rnd);
  return `${SEARCH}?search=${encodeURIComponent(term)}&page=${page}&pageSize=10&includeFilters=${page === 1}`;
}

/**
 * フィルターを掛けた検索(画面の価格帯 · 色 · サイズ) — 最初のページ。価格帯は下限 0 ~ 200 · 幅 20 ~ 500 なので同じ組み合わせはほとんど出ない。
 * 色 · サイズはそのカテゴリーの最初のページの応答のフィルターメニュー(colors · sizes)から選ぶ — ない値で結果 0 件を測らないように。
 */
export function filterSearchPath(category, facets, rnd = Math.random) {
  const low = between(0, 200, rnd);
  const high = low + between(20, 500, rnd);
  let q = `category=${encodeURIComponent(category)}&lowPrice=${low}&highPrice=${high}`;
  const colors = usable(facets && facets.colors);
  if (colors.length && rnd() < 0.5) {
    q += `&color=${encodeURIComponent(colors[Math.floor(rnd() * colors.length)])}`;
  }
  const sizes = usable(facets && facets.sizes);
  if (sizes.length && rnd() < 0.3) {
    q += `&size=${encodeURIComponent(sizes[Math.floor(rnd() * sizes.length)])}`;
  }
  return `${SEARCH}?${q}&page=1&pageSize=10&includeFilters=true`;
}

function usable(values) {
  return (Array.isArray(values) ? values : []).filter((v) => typeof v === 'string' && v.trim() !== '');
}
