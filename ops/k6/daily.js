// 매일 트래픽 시험 — 읽기만 · 로그인 없음 · 같은 작은 부하(초당 20 · 10분)로 날마다 p95 · p99 · 오류를 남긴다(docs/106).
// 실행: ./ops/70-daily-load.sh run (운영 노드의 타이머가 매일 20:00 UTC — ops/53 daily → 클러스터 안 k6 Job).
// [JA] 毎日のトラフィック試験 — 読み取りだけ · ログインなし · 同じ小さな負荷(毎秒 20 · 10 分)で日ごとの p95 · p99 · エラーを残す。
//
//   · 처음 1분(warmup)은 버린다 — JIT · 커넥션 풀(docs/92 §4-1). 판정 · 기록은 measure 9분만({scenario:measure}).
//   · 멈춤(docs/106 §3): measure 의 5xx · 시간 초과 > 1% 또는 p99 > 2초 — 측정 구간 60초 뒤(데움 + 60초)부터 보고 넘으면 그 자리에서(abortOnFail, 종료 코드 99).
//   · 모든 요청에 X-Synthetic: daily-load 머리 + probe=daily-load 쿼리(daily-plan.js) — 앞단 캐시 밖 · 로그에서 가를 수 있게.
//   · 손님 IP 흉내(CLIENT_IPS) — 운영 유입 제한(IP 마다 초당 20)을 바꾸지 않고 버킷을 나눈다(ops/53 이 CLIENT_IPS ≥ 100 을 요구).
// [JA] 最初の 1 分は捨てる。measure の 5xx > 1% か p99 > 2 秒でその場で止める。全リクエストに X-Synthetic と probe=daily-load。
import http from 'k6/http';
import { fail, sleep } from 'k6';
import { GATEWAY, baseHeaders, ok, homeOrFail, json, categories, errorThresholds } from './lib.js';
import { MIX, pickKind, pathFor, listFile, PROBE, abortDelay } from './daily-plan.js';

const RATE = Number(__ENV.RATE || 20);
const WARMUP = __ENV.WARMUP || '1m';
const MEASURE = __ENV.DURATION || '9m';
const TERMS = listFile(open('./daily-terms.txt'));
const PREFIXES = listFile(open('./autocomplete-prefixes.txt'));
const NAMES = MIX.map(([kind]) => kind);
// 판정은 측정 구간에서 1분을 본 뒤부터(데움 + 60초 — delayAbortEval 은 시험 시작부터 센다)
// [JA] 判定は測定区間で 1 分を見てから(ウォームアップ + 60 秒 — delayAbortEval は試験開始から数える)
const ABORT_DELAY = abortDelay(WARMUP);

const arrival = (extra) => Object.assign({
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  preAllocatedVUs: Math.max(10, RATE),
  maxVUs: Math.max(40, RATE * 4),
}, extra);

// 종류마다 p95 · p99 · 수를 요약에 남기는 임계값 — 언제나 통과(k6 는 임계값을 건 부분 지표만 요약에 쓴다)
// [JA] 種類ごとに p95 · p99 · 件数を要約に残すしきい値 — 常に通過(k6 はしきい値を掛けた部分指標だけを要約に書く)
const perKind = {};
for (const n of NAMES) {
  perKind[`http_req_duration{scenario:measure,name:${n}}`] = ['p(99)>=0'];
  perKind[`http_reqs{scenario:measure,name:${n}}`] = ['count>=0'];
}

export const options = {
  scenarios: {
    warmup: arrival({ duration: WARMUP }),
    measure: arrival({ duration: MEASURE, startTime: WARMUP }),
  },
  thresholds: {
    'http_req_failed{scenario:measure}': [{ threshold: 'rate<0.01', abortOnFail: true, delayAbortEval: ABORT_DELAY }],
    'http_req_duration{scenario:measure}': [{ threshold: 'p(99)<2000', abortOnFail: true, delayAbortEval: ABORT_DELAY }],
    'http_reqs{scenario:measure}': ['count>=0'],
    ...perKind,
    ...errorThresholds(NAMES),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

/** GET — 손님 IP(baseHeaders) + 합성 표시 머리. [JA] GET — 客の IP(baseHeaders) + 合成の印ヘッダー。 */
function get(path, params = {}) {
  return http.get(`${GATEWAY}${path}`, Object.assign({}, params, { headers: Object.assign({}, baseHeaders(), { 'X-Synthetic': PROBE }) }));
}

/** 첫 요청 — 새 k6 파드는 네트워크 정책에 들기까지 몇 초 연결이 거부된다(lib.getWhenReachable 과 같은 까닭, 2026-11-21). [JA] 最初のリクエスト — 新しい k6 ポッドはネットワークポリシーに入るまで数秒接続が拒否される(lib.getWhenReachable と同じ理由, 2026-11-21)。 */
function getWhenReachable(path, params, seconds = 30) {
  let res = get(path, params);
  for (let waited = 0; res.status === 0 && waited < seconds; waited += 2) {
    sleep(2);
    res = get(path, params);
  }
  return res;
}

export function setup() {
  const home = homeOrFail(getWhenReachable(`/catalog-service/api/content/home?probe=${PROBE}`, { tags: { name: 'setup' } }));
  const cats = categories(home);
  const products = [];
  for (const section of (home && home.sections) || []) {
    for (const p of section.products || []) {
      if (p.slug) {
        products.push(String(p.slug));
      }
    }
  }
  // 첫 화면 카테고리가 비면 카테고리 메뉴(헤더 · 옆 메뉴와 같은 주소)에서
  // [JA] 最初の画面のカテゴリが空ならカテゴリメニュー(ヘッダー · 横メニューと同じアドレス)から
  if (!cats.length) {
    const menu = json(get(`/catalog-service/api/category/categories?probe=${PROBE}`, { tags: { name: 'setup' } }));
    for (const c of Array.isArray(menu) ? menu : []) {
      if (c && c.id != null) {
        cats.push(String(c.id));
      }
    }
  }
  if (!cats.length || !products.length) {
    fail(`첫 화면에 카테고리 ${cats.length} · 상품 ${products.length} — 고를 것이 없다(데이터 · catalog 상태부터)`);
  }
  if (!TERMS.length || !PREFIXES.length) {
    fail('daily-terms.txt · autocomplete-prefixes.txt 가 비었다');
  }
  // 자동완성이 아직 없는 클러스터(autocomplete-service 배포 전 — 게이트웨이 404 · 503)면 그 종류를 빼고 돈다 — 빼지 않으면 요청의 10% 가
  // 실패해 매일 멈춘다. 빠진 날은 결과의 routes 에 suggest 가 없다(기준선은 들어온 날부터). [JA] 自動補完がないクラスターではその種類を抜く。
  const suggest = get(pathFor('suggest', { prefixes: PREFIXES }), { tags: { name: 'setup' } }).status === 200;
  console.log(`매일 시험: 초당 ${RATE} · 데움 ${WARMUP} + 측정 ${MEASURE} · 카테고리 ${cats.length} · 상품 ${products.length} · 검색어 ${TERMS.length} · 접두사 ${PREFIXES.length}`
    + (suggest ? '' : ' · ⚠️ 자동완성이 응답하지 않아 빼고 돈다(나머지 비율대로)'));
  return { categories: cats, products, terms: TERMS, prefixes: PREFIXES, suggest };
}

export default function (data) {
  let kind = pickKind();
  while (kind === 'suggest' && !data.suggest) {
    kind = pickKind();
  }
  ok(get(pathFor(kind, data), { tags: { name: kind } }), kind);
}

