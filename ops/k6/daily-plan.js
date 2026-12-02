// 毎日のトラフィック試験のリクエスト選択・アドレス生成 — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で回してみる、docs/106 §1)。
//
// 比率・検索語リスト・接頭辞リストは固定だ — ある日の数字を別の日と比べるため(変えたらその日から新しい基準線)。
// すべてのアドレスに probe=daily-load — 前段キャッシュの表示が no-store(catalog EdgeCacheHeaders・autocomplete SuggestController)なのでオリジンを測る。
// 検索履歴ビーコン(画面の sendBeacon)は送らない — 合成検索が自動補完の候補にならないように(docs/103 §3)。

export const PROBE = 'daily-load';

/** リクエストの種類と比率(%) — 合計は 100(docs/106 §1 の表)。 */
export const MIX = [
  ['home', 25],
  ['search', 25],          // カテゴリ一覧の最初のページ(フィルタメニューも — 画面そのまま)
  ['filter_search', 10],   // 価格帯フィルタ(2026-10-25 の 503 の箇所 — docs/83 §2.8)
  ['name_search', 15],
  ['product', 15],
  ['suggest', 10],         // 自動補完 — 客がいなくても経路を常に通る(docs/105 §11)
];

/** 0 ≤ r < 1 → 種類一つ。 */
export function pickKind(r = Math.random()) {
  let acc = 0;
  for (const [kind, weight] of MIX) {
    acc += weight / 100;
    if (r < acc) {
      return kind;
    }
  }
  return MIX[MIX.length - 1][0];
}

const SEARCH = '/catalog-service/api/search';

function pick(list, rnd) {
  return list[Math.floor(rnd() * list.length)];
}

function withProbe(path) {
  return `${path}${path.includes('?') ? '&' : '?'}probe=${PROBE}`;
}

/**
 * 種類一つのアドレス。data = { categories: [id…], products: [slug…], terms: [検索語…], prefixes: [接頭辞…] }。
 * 価格帯は下限 0 ~ 100・幅 50 ~ 300(spread.js より狭く — 結果が 0 件の組み合わせを減らす)。
 */
export function pathFor(kind, data, rnd = Math.random) {
  switch (kind) {
    case 'home':
      return withProbe('/catalog-service/api/content/home');
    case 'search':
      return withProbe(`${SEARCH}?category=${encodeURIComponent(pick(data.categories, rnd))}&page=1&pageSize=10&includeFilters=true`);
    case 'filter_search': {
      const low = Math.floor(rnd() * 101);
      const high = low + 50 + Math.floor(rnd() * 251);
      const category = encodeURIComponent(pick(data.categories, rnd));
      return withProbe(`${SEARCH}?category=${category}&lowPrice=${low}&highPrice=${high}&page=1&pageSize=10&includeFilters=false`);
    }
    case 'name_search':
      return withProbe(`${SEARCH}?search=${encodeURIComponent(pick(data.terms, rnd))}&page=1&pageSize=10&includeFilters=true`);
    case 'product':
      return withProbe(`/catalog-service/api/product/${encodeURIComponent(pick(data.products, rnd))}`);
    case 'suggest':
      return withProbe(`/autocomplete-service/api/suggest?q=${encodeURIComponent(pick(data.prefixes, rnd))}&limit=8`);
    default:
      throw new Error(`모르는 종류 ${kind}`);
  }
}

/**
 * 停止判定を遅らせる時間 — <b>ウォームアップ + 60 秒</b>(計測区間で 1 分は見たあと)。k6 の delayAbortEval は計測区間ではなく試験開始から数える。
 * 🐛 2026-11-30 本番の初回実行: '60s' だったためウォームアップ 1 分が終わるとすぐ判定が始まり、計測区間の最初の 30 件(2 秒)で止まった — 30 件なら一つ失敗しただけで
 * 3.3% となり 1% を超える。
 */
export function abortDelay(warmup, graceSeconds = 60) {
  let sec = 0;
  const re = /(\d+)(ms|s|m|h)/g;
  let m;
  while ((m = re.exec(String(warmup))) !== null) {
    sec += Number(m[1]) * { ms: 0.001, s: 1, m: 60, h: 3600 }[m[2]];
  }
  return `${Math.round(sec) + graceSeconds}s`;
}

/** 固定リストのファイル — 空行・# 行は除く。 */
export function listFile(text) {
  return String(text).split('\n').map((l) => l.trim()).filter((l) => l && !l.startsWith('#'));
}
