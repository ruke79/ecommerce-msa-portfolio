// 매일 트래픽 시험의 요청 고르기 · 주소 만들기 — k6 모듈을 쓰지 않는 순수 함수(LoadK6ScriptTest 가 node 로 돌려 본다, docs/106 §1).
// [JA] 毎日のトラフィック試験のリクエスト選び · アドレス組み立て — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で動かす)。
//
// 비율 · 검색어 목록 · 접두사 목록은 고정이다 — 어느 날의 숫자를 다른 날과 견주려고(바꾸면 그날부터 새 기준선).
// 모든 주소에 probe=daily-load — 앞단 캐시 표시가 no-store(catalog EdgeCacheHeaders · autocomplete SuggestController)라 원본을 잰다.
// 검색 기록 비콘(화면의 sendBeacon)은 보내지 않는다 — 합성 검색이 자동완성 후보가 되지 않게(docs/103 §3).
// [JA] 比率 · 検索語 · 接頭辞は固定。すべてのアドレスに probe=daily-load。検索ログのビーコンは送らない。

export const PROBE = 'daily-load';

/** 요청 종류와 비율(%) — 합은 100(docs/106 §1 의 표). [JA] リクエストの種類と比率(%) — 合計は 100(docs/106 §1 の表)。 */
export const MIX = [
  ['home', 25],
  ['search', 25],          // 카테고리 목록 첫 쪽(필터 메뉴 함께 — 화면 그대로)
  // [JA] カテゴリ一覧の最初のページ(フィルターメニューも — 画面どおり)
  ['filter_search', 10],   // 가격대 필터(2026-10-25 의 503 자리 — docs/83 §2.8)
  // [JA] 価格帯フィルター(2026-10-25 の 503 の箇所 — docs/83 §2.8)
  ['name_search', 15],
  ['product', 15],
  ['suggest', 10],         // 자동완성 — 손님이 없어도 경로를 늘 지나간다(docs/105 §11)
  // [JA] 自動補完 — 客がいなくても経路を常に通る(docs/105 §11)
];

/** 0 ≤ r < 1 → 종류 하나. [JA] 0 ≤ r < 1 → 種類一つ。 */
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
 * 종류 하나의 주소. data = { categories: [id…], products: [slug…], terms: [검색어…], prefixes: [접두사…] }.
 * 가격대는 하한 0 ~ 100 · 폭 50 ~ 300(spread.js 보다 좁게 — 결과가 0 건인 조합을 줄인다).
 * [JA] 種類一つのアドレス。価格帯は下限 0 〜 100 · 幅 50 〜 300(spread.js より狭く — 結果が 0 件の組み合わせを減らす)。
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
 * 멈춤 판정을 미루는 시간 — <b>데움 + 60초</b>(측정 구간에서 1분은 본 뒤). k6 의 delayAbortEval 은 측정 구간이 아니라 시험 시작부터 센다.
 * 🐛 2026-11-30 운영 첫 실행: '60s' 라 데움 1분이 끝나자마자 판정이 시작돼 측정 구간 첫 30건(2초)으로 멈췄다 — 30건이면 하나만 실패해도
 * 3.3% 로 1% 를 넘는다. [JA] 中止判定の遅延 = 暖機 + 60 秒 — delayAbortEval は試験開始から数える(暖機直後の 30 件で判定していた)。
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

/** 고정 목록 파일 — 빈 줄 · # 줄은 뺀다. [JA] 固定リストのファイル — 空行 · # 行は除く。 */
export function listFile(text) {
  return String(text).split('\n').map((l) => l.trim()).filter((l) => l && !l.startsWith('#'));
}
