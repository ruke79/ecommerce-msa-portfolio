// 조회 시나리오 — 비회원이 홈 → 카테고리 목록(1 · 2쪽) → 상품 상세를 본다. 실행: ./ops/53-load-k6.sh browse (docs/83 §2).
// [JA] 閲覧シナリオ — 非会員がホーム → カテゴリ一覧 → 商品詳細を見る。
//
// 도착률을 계단으로 올린다(ramping-arrival-rate) — 어느 단계에서 p95 · 오류가 꺾이는지가 결과다.
// ⚠️ 비로그인 요청은 IP 하나의 유입 제한 버킷(기본 초당 20)을 나눠 쓴다 — 데모에서는 모두 Traefik 파드 IP 로 보인다. 용량을 재려면
//    먼저 ./ops/53-load-k6.sh limits load (docs/83 §3). 그대로 두면 rate_limited 가 늘고 그것이 결과다.
//
// 데이터 규모 모드(PRODUCTS 를 주면, docs/83 §2.1) — ops/44 로 넣은 범위 전체에서 고른다:
//   · 상세는 그 범위의 무작위 상품 id(product_cold) — 홈에 나온 수십 개만 읽으면 늘 캐시에서 나와 데이터 크기가 보이지 않는다
//   · 목록은 1 ~ DEEP_PAGES 쪽 중 무작위(search_deep) — OFFSET 이 커질수록 비용이 는다
//   · NAME_SEARCH 비율만큼 이름 검색(name_search) — PostgreSQL 검색은 LIKE '%…%' 라 상품 수에 비례한다(docs/19 §6.1)
//   · SPREAD=1 — 검색 조합을 넓혀 search_cache(60분)를 비껴간다: 깊은 쪽 기본 1000쪽 · 이름 검색 1 ~ NAME_PAGES(기본 50)쪽 ·
//     FILTER_SEARCH 비율(기본 0 — 주면)만큼 가격대 · 색상 · 사이즈 필터 검색(filter_search). 🐛 그 전의 100만 회차는 첫 1분 반 뒤로
//     검색이 모두 캐시에서 나와 데이터 비용이 보이지 않았다(docs/83 §5). 주소 만들기는 spread.js
// [JA] 到着率を階段状に上げる(ramping-arrival-rate) — どの段で p95・エラーが折れるかが結果である。
//      ⚠️ 非ログインの要求は IP 一つの流入制限バケット(既定で毎秒 20)を分け合う — デモではすべて Traefik Pod の IP に見える。容量を
//      測るには先に ./ops/53-load-k6.sh limits load(docs/83 §3)。そのままだと rate_limited が増え、それが結果になる。
//      データ規模モード(PRODUCTS を与えると、docs/83 §2.1) — ops/44 で入れた範囲全体から選ぶ:
//        · 詳細はその範囲のランダムな商品 id(product_cold) — ホームに出た数十個だけを読むと常にキャッシュから出てデータの大きさが見えない
//        · 一覧は 1 ~ DEEP_PAGES ページのうちランダム(search_deep) — OFFSET が大きいほどコストが増える
//        · NAME_SEARCH の割合だけ名前検索(name_search) — PostgreSQL の検索は LIKE '%…%' なので商品数に比例する(docs/19 §6.1)
//        · SPREAD=1 — 検索の組み合わせを広げて search_cache(60 分)を避ける: 深いページは既定 1000 ページ・名前検索は 1 ~ NAME_PAGES
//          (既定 50)ページ・FILTER_SEARCH の割合(既定 0 — 与えれば)だけ価格帯・色・サイズのフィルター検索(filter_search)。🐛 それ以前の
//          100 万の回は最初の 1 分半以降、検索がすべてキャッシュから出てデータのコストが見えなかった(docs/83 §5)。アドレス生成は spread.js
// [JA] データ規模モード — ops/44 で入れた範囲全体から選ぶ(詳細はランダムな id、一覧は深いページ、名前検索を一定割合)。
//      SPREAD=1 は検索の組み合わせを広げてキャッシュ外を測る(FILTER_SEARCH で価格帯 · 色 · サイズのフィルター検索も)。
// [JA] データ規模モード — ops/44 で入れた範囲全体から選ぶ(詳細はランダムな id、一覧は深いページ、名前検索を一定割合)。
//      SPREAD=1 は検索の組み合わせを広げてキャッシュ外を測る(FILTER_SEARCH で価格帯 · 色 · サイズのフィルター検索も)。
// [JA] データ規模モード — ops/44 で入れた範囲全体から選ぶ(詳細はランダムな id、一覧は深いページ、名前検索を一定割合)。
//      SPREAD=1 は検索の組み合わせを広げてキャッシュ外を測る(FILTER_SEARCH で価格帯 · 色 · サイズのフィルター検索も)。
// [JA] データ規模モード — ops/44 で入れた範囲全体から選ぶ(詳細はランダムな id、一覧は深いページ、名前検索を一定割合)。
//      SPREAD=1 は検索の組み合わせを広げてキャッシュ外を測る(FILTER_SEARCH で価格帯 · 色 · サイズのフィルター検索も)。
// [JA] データ規模モード — ops/44 で入れた範囲全体から選ぶ(詳細はランダムな id、一覧は深いページ、名前検索を一定割合)。
//      SPREAD=1 は検索の組み合わせを広げてキャッシュ外を測る(FILTER_SEARCH で価格帯 · 色 · サイズのフィルター検索も)。
import { sleep, fail } from 'k6';
import { get, getWhenReachable, ok, json, homeOrFail, limitsRaisedOrFail, errorThresholds, purchasable, categories, pick, rate, stages } from './lib.js';
import { deepSearchPath, nameSearchPath, filterSearchPath } from './spread.js';
import { parseBrowseMix, pickKind } from './browse-mix.js';

const PEAK = rate(100);

// ops/44 의 기본 ID_OFFSET(1000000)과 같다 — 생성기는 ID_OFFSET+1 ~ ID_OFFSET+PRODUCTS 에 넣는다(가드 LoadK6ScriptTest)
// [JA] ops/44 の既定の ID_OFFSET(1000000)と同じ — 生成器は ID_OFFSET+1 〜 ID_OFFSET+PRODUCTS に入れる(ガード LoadK6ScriptTest)
export const PRODUCT_ID_OFFSET = Number(__ENV.PRODUCT_ID_OFFSET || 1000000);
export const PRODUCTS = Number(__ENV.PRODUCTS || 0);
const SCALE = PRODUCTS > 0;
export const SPREAD = __ENV.SPREAD === '1';
const DEEP_PAGES = Number(__ENV.DEEP_PAGES || (SPREAD ? 1000 : SCALE ? 50 : 2));
const NAME_SEARCH = Number(__ENV.NAME_SEARCH || (SCALE ? 0.2 : 0));
const NAME_PAGES = Number(__ENV.NAME_PAGES || (SPREAD ? 50 : 1));
const FILTER_SEARCH = Number(__ENV.FILTER_SEARCH || 0);
// BROWSE_MIX(docs/91 §4-1-2) — 주면 반복 한 번 = 비중대로 고른 요청 하나(browse-mix.js). 'origin' = 앞단 캐시 뒤 원본에 남는 모양.
// [JA] BROWSE_MIX — 与えると 1 反復 = 比重で選んだリクエスト 1 つ。'origin' は前段キャッシュの後にオリジンへ残る形。
export const MIX = parseBrowseMix(__ENV.BROWSE_MIX, SCALE);
// 생성기(dept 분류)의 상품 이름에 들어가는 명사 — ops/tools/generate-catalog-data.py TAXONOMY
// [JA] 生成器(dept 分類)の商品名に入る名詞 — ops/tools/generate-catalog-data.py TAXONOMY
const NAME_TERMS = ['Hoodie', 'Laptop', 'Novel', 'Sofa', 'Earbuds', 'Backpack', 'Olive Oil', 'Sneakers', 'Blender', 'Serum',
  'Tablet', 'Desk', 'Cookbook', 'Jacket', 'Camera', 'Pillow'];

/** 데이터 규모 모드의 상품 id — 문자열(TSID 와 같이 브라우저로는 문자열). 상세는 숫자 id 로도 열린다(ProductController). */
// [JA] データ規模モードの商品 id — 文字列(TSID と同様にブラウザへは文字列)。詳細は数値 id でも開ける(ProductController)。
export function coldProductId() {
  return String(PRODUCT_ID_OFFSET + 1 + Math.floor(Math.random() * PRODUCTS));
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
    // 데이터 규모 모드에서만 나온다 — 상품 수마다 같은 도착률로 비교하는 것이 목적이라 임계값은 넉넉하게(넘으면 표에 적는다)
    // [JA] データ規模モードでだけ出る — 商品数ごとに同じ到着率で比べるのが目的なので閾値は緩めに(超えたら表に書く)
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

// 상품 · 카테고리 목록은 VU 마다 한 번 — 홈을 매번 다시 읽지만 고르는 목록은 처음 것으로(목록이 바뀌어도 상세는 slug 로 열린다).
// [JA] 商品 · カテゴリ一覧は VU ごとに一度 — ホームは毎回読み直すが選ぶ一覧は最初のもので(一覧が変わっても詳細は slug で開ける)。
let products = null;
let cats = null;

export function setup() {
  const home = homeOrFail(getWhenReachable('/catalog-service/api/content/home', { tags: { name: 'home' } }));
  limitsRaisedOrFail();   // 유입 제한을 올리지 않았으면 여기서 멈춘다(smoke 는 건너뜀) ／ [JA] 流入制限を上げていなければここで止まる(smoke は飛ばす)
  const list = purchasable(home);
  if (!list.length) {
    fail('홈에 담을 수 있는 상품이 없다 — 먼저 PRODUCTS=1000 PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load');
  }
  if ((SPREAD || FILTER_SEARCH > 0) && !SCALE) {
    fail('SPREAD · FILTER_SEARCH 는 데이터 규모 모드에서만 — PRODUCTS 를 함께 준다(docs/83 §2.1)');
  }
  if (SCALE) {
    // 범위의 처음과 끝이 실제로 있는가 — 없으면 상세가 전부 400 이라 "느리다" 가 아니라 "없다" 를 재게 된다
    // [JA] 範囲の最初と最後が実際にあるか — なければ詳細がすべて 400 で、「遅い」ではなく「ない」を測ることになる
    for (const id of [PRODUCT_ID_OFFSET + 1, PRODUCT_ID_OFFSET + PRODUCTS]) {
      const res = get(`/catalog-service/api/product/${id}`, { tags: { name: 'product_cold' } });
      if (res.status !== 200) {
        fail(`상품 id ${id} 가 없다(${res.status}) — PRODUCTS · PRODUCT_ID_OFFSET 이 ops/44 로 넣은 범위와 같은지`
          + ` (PRODUCTS=${PRODUCTS} ./ops/44-bulk-catalog.sh status)`);
      }
    }
  }
  const cats = categories(home);
  if (MIX) {
    console.log(`BROWSE_MIX ${__ENV.BROWSE_MIX} → ${JSON.stringify(MIX)} — 반복 한 번 = 요청 하나(도착률 = 요청/초)`);
  }
  if (SCALE) {
    // 조합 수 — 요청 수보다 크게 작으면 대부분 캐시에서 나온다(search_cache 60분 — 회차 사이에 ops/44 flush-cache)
    // [JA] 組み合わせ数 — リクエスト数よりずっと小さいと大半がキャッシュから出る(search_cache 60 分 — 回の間に ops/44 flush-cache)
    console.log(`검색 조합: 깊은 쪽 ${cats.length} × ${Math.max(1, DEEP_PAGES - 1)} · 이름 검색 ${NAME_TERMS.length} × ${NAME_PAGES}`
      + (FILTER_SEARCH > 0 ? ` · 필터 검색 비율 ${FILTER_SEARCH}(가격대 ${201 * 481}가지 × 색상 · 사이즈)` : ''));
  }
  return { products: list, categories: cats };
}

/** BROWSE_MIX 의 요청 하나 — 종류마다 browse 의 그 요청과 같은 주소 · 같은 이름. [JA] BROWSE_MIX の要求一つ — 種類ごとに browse のその要求と同じアドレス · 同じ名前。 */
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
      // 첫 쪽의 메뉴 없이 — 가격대만(browse 의 첫 쪽 실패 때와 같다)
      // [JA] 最初のページのメニューなしで — 価格帯だけ(browse の最初のページ失敗時と同じ)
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
        // 화면처럼 첫 쪽의 필터 메뉴에서 고른다 — 첫 쪽이 실패했으면 가격대만
        // [JA] 画面のように最初のページのフィルターメニューから選ぶ — 最初のページが失敗していたら価格帯だけ
        const facets = first.status === 200 ? json(first) : null;
        ok(get(filterSearchPath(category, facets), { tags: { name: 'filter_search' } }), 'filter_search');
      }
    } else {
      // 화면(browse.jsx)처럼 2쪽은 메뉴를 받지 않는다 — 🐛 2026-11-28 전에는 빠져 서버 기본값(true)으로 2쪽도 메뉴를 붙였다(Redis GET 넷 더 ·
      //    1.5초까지 기다릴 수 있음). 그 전 browse 천장(docs/83 · docs/91 §4-1-1 · docs/92 X-2 · X-15)은 이 요청이 화면보다 무거웠다
      // [JA] 画面(browse.jsx)のように 2 ページ目はメニューを受けない — 2026-11-28 より前は抜けていてサーバー既定(true)で 2 ページ目にもメニューが付いた。それ以前の browse の天井はこの要求が画面より重かった。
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
