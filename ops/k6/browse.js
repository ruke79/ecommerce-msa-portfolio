// 閲覧シナリオ — 非会員がホーム → カテゴリ一覧(1 · 2 ページ) → 商品詳細を見る。実行: ./ops/53-load-k6.sh browse (docs/83 §2)。
//
// 到着率を階段状に上げる(ramping-arrival-rate) — どの段で p95 · エラーが折れるかが結果だ。
// ⚠️ 非ログインのリクエストは IP 一つの流入制限バケット(既定で毎秒 20)を分け合う — デモではすべて Traefik Pod の IP に見える。容量を測るには
//    先に ./ops/53-load-k6.sh limits load (docs/83 §3)。そのままだと rate_limited が増え、それが結果になる。
//
// データ規模モード(PRODUCTS を与えると、docs/83 §2.1) — ops/44 で入れた範囲全体から選ぶ:
//   · 詳細はその範囲のランダムな商品 id(product_cold) — ホームに出た数十個だけを読むと常にキャッシュから出てデータの大きさが見えない
//   · 一覧は 1 ~ DEEP_PAGES ページのうちランダム(search_deep) — OFFSET が大きいほどコストが増える
//   · NAME_SEARCH の割合だけ名前検索(name_search) — PostgreSQL の検索は LIKE '%…%' なので商品数に比例する(docs/19 §6.1)
//   · SPREAD=1 — 検索の組み合わせを広げて search_cache(60 分)を避ける: 深いページは既定 1000 ページ · 名前検索は 1 ~ NAME_PAGES(既定 50)ページ ·
//     FILTER_SEARCH の割合(既定 0 — 与えれば)だけ価格帯 · 色 · サイズのフィルター検索(filter_search)。🐛 それ以前の 100 万の回は最初の 1 分半以降
//     検索がすべてキャッシュから出てデータのコストが見えなかった(docs/83 §5)。アドレス生成は spread.js
import { sleep, fail } from 'k6';
import { get, getWhenReachable, ok, json, homeOrFail, limitsRaisedOrFail, errorThresholds, purchasable, categories, pick, rate, stages } from './lib.js';
import { deepSearchPath, nameSearchPath, filterSearchPath } from './spread.js';
import { parseBrowseMix, pickKind } from './browse-mix.js';
import { parseProductPick, productPicker } from './product-pick.js';

const PEAK = rate(100);

// ops/44 の既定の ID_OFFSET(1000000)と同じ — 生成器は ID_OFFSET+1 ~ ID_OFFSET+PRODUCTS に入れる(ガード LoadK6ScriptTest)
export const PRODUCT_ID_OFFSET = Number(__ENV.PRODUCT_ID_OFFSET || 1000000);
export const PRODUCTS = Number(__ENV.PRODUCTS || 0);
const SCALE = PRODUCTS > 0;
export const SPREAD = __ENV.SPREAD === '1';
const DEEP_PAGES = Number(__ENV.DEEP_PAGES || (SPREAD ? 1000 : SCALE ? 50 : 2));
const NAME_SEARCH = Number(__ENV.NAME_SEARCH || (SCALE ? 0.2 : 0));
const NAME_PAGES = Number(__ENV.NAME_PAGES || (SPREAD ? 50 : 1));
const FILTER_SEARCH = Number(__ENV.FILTER_SEARCH || 0);
// BROWSE_MIX(docs/91 §4-1-2) — 与えると 1 反復 = 比重で選んだリクエスト 1 つ(browse-mix.js)。'origin' = 前段キャッシュの後にオリジンへ残る形。
export const MIX = parseBrowseMix(__ENV.BROWSE_MIX, SCALE);
// 生成器(dept 分類)の商品名に入る名詞 — ops/tools/generate-catalog-data.py TAXONOMY
const NAME_TERMS = ['Hoodie', 'Laptop', 'Novel', 'Sofa', 'Earbuds', 'Backpack', 'Olive Oil', 'Sneakers', 'Blender', 'Serum',
  'Tablet', 'Desk', 'Cookbook', 'Jacket', 'Camera', 'Pillow'];

// 詳細の商品選び(PRODUCT_PICK) — uniform(既定 · 以前の結果と比べられる) | zipf(ZIPF の偏り · HOT_SHARE 人気の割合、product-pick.js)
export const PRODUCT_PICK = parseProductPick(__ENV.PRODUCT_PICK);
const pickProduct = SCALE ? productPicker({ products: PRODUCTS, offset: PRODUCT_ID_OFFSET, mode: PRODUCT_PICK,
  zipf: Number(__ENV.ZIPF || 1.0), hotShare: Number(__ENV.HOT_SHARE || 0.01) }) : null;

/** データ規模モードの商品 id — 文字列(TSID と同様にブラウザへは文字列)。詳細は数値 id でも開ける(ProductController)。 */
export function coldProductId() {
  return pickProduct();
}

export const options = {
  scenarios: {
    browse: {
      executor: 'ramping-arrival-rate',
      startRate: Math.max(1, Math.round(PEAK / 10)),
      timeUnit: '1s',
      preAllocatedVUs: Math.max(10, PEAK),
      maxVUs: Math.max(50, PEAK * 4),
      stages: stages([
        { duration: '1m', target: Math.round(PEAK * 0.25) },
        { duration: '2m', target: Math.round(PEAK * 0.25) },
        { duration: '1m', target: Math.round(PEAK * 0.5) },
        { duration: '2m', target: Math.round(PEAK * 0.5) },
        { duration: '1m', target: PEAK },
        { duration: '2m', target: PEAK },
        { duration: '30s', target: 0 },
      ]),
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{name:home}': ['p(95)<800'],
    'http_req_duration{name:search}': ['p(95)<1200'],
    'http_req_duration{name:product}': ['p(95)<800'],
    // データ規模モードでだけ出る — 商品数ごとに同じ到着率で比べるのが目的なので閾値は緩めに(超えたら表に書く)
    'http_req_duration{name:product_cold}': ['p(95)<1500'],
    'http_req_duration{name:search_deep}': ['p(95)<2000'],
    'http_req_duration{name:name_search}': ['p(95)<3000'],
    'http_req_duration{name:filter_search}': ['p(95)<3000'],
    checks: ['rate>0.99'],
    not_json: ['count<1'],
    ...errorThresholds(['home', 'banners', 'search', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold']),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

// 商品 · カテゴリ一覧は VU ごとに一度 — ホームは毎回読み直すが選ぶ一覧は最初のもので(一覧が変わっても詳細は slug で開ける)。
let products = null;
let cats = null;

export function setup() {
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'home' } }));
  limitsRaisedOrFail();   // 流入制限を上げていなければここで止まる(smoke は飛ばす)
  const list = purchasable(home);
  if (!list.length) {
    fail('ホームに入れられる商品がない — 先に PRODUCTS=1000 PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load');
  }
  if ((SPREAD || FILTER_SEARCH > 0) && !SCALE) {
    fail('SPREAD · FILTER_SEARCH はデータ規模モードでのみ — PRODUCTS を一緒に渡す(docs/83 §2.1)');
  }
  if (SCALE) {
    // 範囲の最初と最後が実際にあるか — なければ詳細がすべて 400 で、「遅い」ではなく「ない」を測ることになる
    for (const id of [PRODUCT_ID_OFFSET + 1, PRODUCT_ID_OFFSET + PRODUCTS]) {
      const res = get(`/catalog-service/api/product/${id}`, { tags: { name: 'product_cold' } });
      if (res.status !== 200) {
        fail(`商品 id ${id} がない(${res.status}) — PRODUCTS · PRODUCT_ID_OFFSET が ops/44 で入れた範囲と同じか`
          + ` (PRODUCTS=${PRODUCTS} ./ops/44-bulk-catalog.sh status)`);
      }
    }
  }
  const cats = categories(home);
  if (MIX) {
    console.log(`BROWSE_MIX ${__ENV.BROWSE_MIX} → ${JSON.stringify(MIX)} — 反復 1 回 = リクエスト 1 つ(到着率 = リクエスト/秒)`);
  }
  if (SCALE) {
    console.log(`詳細の商品選び: ${pickProduct.describe}`);
    // 組み合わせ数 — リクエスト数よりずっと小さいと大半がキャッシュから出る(search_cache 60 分 — 回の間に ops/44 flush-cache)
    console.log(`検索の組み合わせ: 深いページ ${cats.length} × ${Math.max(1, DEEP_PAGES - 1)} · 名前検索 ${NAME_TERMS.length} × ${NAME_PAGES}`
      + (FILTER_SEARCH > 0 ? ` · フィルター検索の比率 ${FILTER_SEARCH}(価格帯 ${201 * 481}通り × 色 · サイズ)` : ''));
  }
  return { products: list, categories: cats };
}

/** BROWSE_MIX のリクエスト 1 つ — 種類ごとに browse のそのリクエストと同じアドレス · 同じ名前。 */
function oneRequest(kind) {
  const category = cats.length ? pick(cats) : null;
  switch (kind) {
    case 'home':
      return ok(get('/catalog-service/api/content/home', { tags: { name: 'home' } }), 'home');
    case 'banners':
      return ok(get('/catalog-service/api/content/banners', { tags: { name: 'banners' } }), 'banners');
    case 'search':
    case 'search2': {
      const page = kind === 'search' ? 1 : 2;
      return ok(get(`/catalog-service/api/search?category=${encodeURIComponent(category)}&page=${page}&pageSize=10&includeFilters=${page === 1}`,
        { tags: { name: 'search' } }), 'search');
    }
    case 'search_deep':
      return ok(get(deepSearchPath(category, DEEP_PAGES), { tags: { name: 'search_deep' } }), 'search_deep');
    case 'name_search':
      return ok(get(nameSearchPath(pick(NAME_TERMS), NAME_PAGES), { tags: { name: 'name_search' } }), 'name_search');
    case 'filter_search':
      // 最初のページのメニューなしで — 価格帯だけ(browse の最初のページ失敗時と同じ)
      return ok(get(filterSearchPath(category, null), { tags: { name: 'filter_search' } }), 'filter_search');
    case 'product':
      return ok(get(`/catalog-service/api/product/${encodeURIComponent(pick(products).slug)}`, { tags: { name: 'product' } }), 'product');
    default:
      return ok(get(`/catalog-service/api/product/${coldProductId()}`, { tags: { name: 'product_cold' } }), 'product_cold');
  }
}

export function browse(data) {
  products = products || data.products;
  cats = cats || data.categories;
  if (MIX) {
    oneRequest(pickKind(MIX));
    return;
  }

  ok(get('/catalog-service/api/content/home', { tags: { name: 'home' } }), 'home');
  ok(get('/catalog-service/api/content/banners', { tags: { name: 'banners' } }), 'banners');
  sleep(Math.random() * 0.5);

  if (cats.length) {
    const category = pick(cats);
    const first = get(`/catalog-service/api/search?category=${encodeURIComponent(category)}&page=1&pageSize=10&includeFilters=true`,
      { tags: { name: 'search' } });
    ok(first, 'search');
    if (SCALE) {
      ok(get(deepSearchPath(category, DEEP_PAGES), { tags: { name: 'search_deep' } }), 'search_deep');
      if (FILTER_SEARCH > 0 && Math.random() < FILTER_SEARCH) {
        // 画面のように最初のページのフィルターメニューから選ぶ — 最初のページが失敗していたら価格帯だけ
        const facets = first.status === 200 ? json(first) : null;
        ok(get(filterSearchPath(category, facets), { tags: { name: 'filter_search' } }), 'filter_search');
      }
    } else {
      // 画面(browse.jsx)のように 2 ページ目はメニューを受けない — 🐛 2026-11-28 より前は抜けていてサーバー既定(true)で 2 ページ目にもメニューが付いた(Redis GET 4 つ追加 ·
      //    1.5 秒まで待ちうる)。それ以前の browse の天井(docs/83 · docs/91 §4-1-1 · docs/92 X-2 · X-15)はこのリクエストが画面より重かった
      ok(get(`/catalog-service/api/search?category=${encodeURIComponent(category)}&page=2&pageSize=10&includeFilters=false`,
        { tags: { name: 'search' } }), 'search');
    }
    sleep(Math.random() * 0.5);
  }

  if (NAME_SEARCH > 0 && Math.random() < NAME_SEARCH) {
    ok(get(nameSearchPath(pick(NAME_TERMS), NAME_PAGES), { tags: { name: 'name_search' } }), 'name_search');
  }

  if (SCALE) {
    ok(get(`/catalog-service/api/product/${coldProductId()}`, { tags: { name: 'product_cold' } }), 'product_cold');
  } else {
    const p = pick(products);
    ok(get(`/catalog-service/api/product/${encodeURIComponent(p.slug)}`, { tags: { name: 'product' } }), 'product');
  }
}

export default browse;
