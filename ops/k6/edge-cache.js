// 앞단(Cloudflare) 캐시 적중률 측정 — 노트북 한 대에서 운영 주소로 낮은 도착률만(docs/91 §2-9-1).
// [JA] 前段(Cloudflare)キャッシュのヒット率計測 — ノート PC 1 台から本番アドレスへ低い到着率だけ。
//
// 실행(ops/53 밖 — 클러스터 안 k6 Job 은 Cloudflare 를 지나지 않아 이것을 잴 수 없다):
//   k6 run ops/k6/edge-cache.js                                   # 10 → 25 → 50 요청/초, 각 10분
//   RATES=10,25 HOLD=5m PRODUCTS=2000000 PRODUCT_ID_OFFSET=1000000 k6 run ops/k6/edge-cache.js
//   결과: edge-cache-summary.json(종류 · 도착률 · cf-cache-status 별 수) → python3 ops/tools/edge-cache-model.py --measured edge-cache-summary.json
//
// 지키는 것(edge-plan.js — 시험 EdgeCacheToolTest):
//   · 도착률 ≤ EDGE_MAX_RATE(기본 50, 최대 100) — 5,000 은 보내지 않고 계산한다
//   · 측정 전체가 운영 백업 시간대(02:45 ~ 05:15 UTC)와 겹치면 시작하지 않는다
//   · 403(Cloudflare 봇 차단 · 챌린지) · 429(유입 제한 — 빗나간 요청만 게이트웨이에 닿는다) · 5xx 가 쌓이면 스스로 멈춘다
//   · CF-Connecting-IP 를 싣지 않는다(Cloudflare 가 실제 IP 로 덮는다) · Accept 는 JSON(catalog 는 */* 에 CBOR — 캐시 밖)
//   · 탐침 쿼리(probe=)를 싣지 않는다 — 그것은 늘 캐시를 지나친다(EdgeCacheHeaders)
// 한계: 노트북 한 대는 Cloudflare 데이터센터 한 곳만 본다 — 실제 손님은 여러 곳으로 흩어져 저마다 빗나간다. 모델의 --pops 로 본다.
// 여러 대(AWS 리전마다 — ops/66-aws-edge-fleet.sh, docs/91 §2-9-3): EDGE_FLEET_INSTANCES · EDGE_FLEET_POPS · EDGE_ORIGIN_BUDGET 를 주면
//   비중 기본값이 FLEET_MIX(주소 수가 정해진 종류만), setup 이 '원본에 닿는 요청의 위쪽 끝' 을 예산(기본 40 · 최대 80/초)과 견줘 넘으면
//   시작하지 않는다(fleetProblems). EDGE_START_AT(유닉스 초)까지 기다려 모든 대가 같은 순간에 계단을 오른다. 요약에 응답한 데이터센터
//   (cf-ray 끝 — setup 의 요청들)를 적는다 → ops/tools/edge-fleet-merge.py 가 데이터센터별로 합친다.
// [JA] 到着率は上限 50(最大 100)、本番バックアップ時間帯は拒否、403 · 429 · 5xx が溜まれば自ら止まる。データセンター 1 か所しか見えない限界はモデルの --pops で扱う。
import http from 'k6/http';
import { fail, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import {
  DEFAULT_MAX_RATE, DEFAULT_MIX, CLASSES, CACHE_STATUSES, parseRates, parseMix, seconds, planProblems,
  pickClass, zipfCdf, zipfIndex, cacheStatus, servedFromEdge, FLEET_MIX, fleetProblems, colo,
} from './edge-plan.js';

const GATEWAY = (__ENV.GATEWAY || 'https://www.ysyproject.com').replace(/\/+$/, '');
const RATES = parseRates(__ENV.RATES || '10,25,50');
const HOLD = __ENV.HOLD || '10m';
const HOLD_SEC = seconds(HOLD);
// 도착률마다 앞 WARM 은 세지 않는다 — 캐시가 비어 있는 첫 순간을 빼고 안정된 적중률만
// [JA] 到着率ごとに先頭の WARM は数えない — キャッシュが空の最初の瞬間を除き、安定したヒット率だけ
const WARM_SEC = seconds(__ENV.WARM || '1m');
const FLEET = Number(__ENV.EDGE_FLEET_INSTANCES || 1) > 1;
const MIX_TEXT = __ENV.MIX || (FLEET ? FLEET_MIX : DEFAULT_MIX);
const START_AT = Number(__ENV.EDGE_START_AT || 0);  // 여러 대가 같은 순간에 — 유닉스 초(0 이면 곧바로) [JA] 複数台が同じ瞬間に — Unix 秒(0 ならすぐ)
const SUMMARY_FILE = __ENV.EDGE_SUMMARY || 'edge-cache-summary.json';
const HOT = Number(__ENV.HOT || 200);          // 인기 상품 수(Zipf 의 K) — 홈 · 카테고리 첫 쪽에서 모은다 [JA] 人気商品の数(Zipf の K) — ホーム · カテゴリーの最初のページから集める
const ZIPF = Number(__ENV.ZIPF || 1.0);        // 인기 쏠림 — 클수록 소수 상품에 몰린다 [JA] 人気の偏り — 大きいほど少数の商品に集まる
const DEEP_PAGES = Number(__ENV.DEEP_PAGES || 50); // 검색 깊은 쪽 3 ~ DEEP_PAGES(모델의 --deep-pages) [JA] 検索の深いページ 3 〜 DEEP_PAGES(モデルの --deep-pages)
const PRODUCTS = Number(__ENV.PRODUCTS || 0);  // 긴 꼬리 — 상품 id 범위(ops/44 와 같은 ID_OFFSET+1 ~ +PRODUCTS) [JA] ロングテール — 商品 id の範囲(ops/44 と同じ ID_OFFSET+1 〜 +PRODUCTS)
const PRODUCT_ID_OFFSET = Number(__ENV.PRODUCT_ID_OFFSET || 1000000);
const TTL = __ENV.TTL || '30';                 // 서버의 s-maxage(EdgeCacheHeaders) — 요약에 적어 모델이 읽는다 [JA] サーバーの s-maxage(EdgeCacheHeaders) — 要約に書きモデルが読む

const problems = planProblems(RATES, HOLD_SEC, __ENV.EDGE_MAX_RATE || DEFAULT_MAX_RATE, new Date());
if (problems.length) {
  throw new Error(`edge-cache 계획 거절:\n  - ${problems.join('\n  - ')}`);
}
const MIX = parseMix(MIX_TEXT);

const HEADERS = { Accept: 'application/json', 'Accept-Language': 'ko' };

export const edgeReq = new Counter('edge_req');
export const edgeOrigin = new Counter('edge_origin');
export const edgeBlocked = new Counter('edge_blocked');
export const edgeLimited = new Counter('edge_rate_limited');
export const edge5xx = new Counter('edge_5xx');

function scenarioList() {
  const out = {};
  RATES.forEach((r, i) => {
    out[`r${r}`] = {
      executor: 'constant-arrival-rate',
      exec: 'edge',
      rate: r,
      timeUnit: '1s',
      duration: HOLD,
      startTime: `${i * HOLD_SEC}s`,
      preAllocatedVUs: Math.max(5, r),
      maxVUs: Math.max(20, r * 4),
      tags: { rate: String(r) },
    };
  });
  return out;
}

function thresholdList() {
  // k6 는 임계값을 건 부분 지표만 요약에 남긴다 — 도착률 × 종류 × 상태마다 늘 통과하는 것(count>=0)을 건다
  // [JA] k6 は閾値を掛けた部分指標だけを要約に残す — 到着率 × 種類 × 状態ごとに常に通るもの(count>=0)を掛ける
  const t = {
    edge_blocked: [{ threshold: 'count<20', abortOnFail: true, delayAbortEval: '10s' }],
    edge_rate_limited: [{ threshold: 'count<100', abortOnFail: true, delayAbortEval: '10s' }],
    edge_5xx: [{ threshold: 'count<50', abortOnFail: true, delayAbortEval: '10s' }],
  };
  for (const r of RATES) {
    for (const cls of Object.keys(CLASSES)) {
      for (const st of CACHE_STATUSES) {
        t[`edge_req{rate:${r},cls:${cls},cache:${st}}`] = ['count>=0'];
      }
    }
  }
  return t;
}

export const options = {
  scenarios: scenarioList(),
  thresholds: thresholdList(),
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '360s',   // 여러 대는 EDGE_START_AT 까지 setup 에서 기다린다(최대 300초) [JA] 複数台は EDGE_START_AT まで setup で待つ(最大 300 秒)
};

function getJson(path, name) {
  const res = http.get(`${GATEWAY}${path}`, { headers: HEADERS, tags: { name } });
  let body = null;
  try {
    body = res.json();
  } catch (e) {
    body = null;
  }
  return { res, body };
}

export function setup() {
  if (START_AT && (START_AT * 1000 - Date.now() > 300 * 1000)) {
    fail(`EDGE_START_AT 이 300초보다 뒤다(${START_AT}) — ops/66 이 지금 + 90초로 준다`);
  }
  const colos = {};
  const seenColo = (res) => {
    const c = colo(res.headers['Cf-Ray'] || res.headers['cf-ray']);
    colos[c] = (colos[c] || 0) + 1;
  };
  const home = getJson('/catalog-service/api/content/home', 'setup');
  seenColo(home.res);
  const type = String(home.res.headers['Content-Type'] || '');
  if (home.res.status !== 200 || !type.includes('application/json')) {
    fail(`홈이 ${home.res.status} ${type || '(형식 없음)'} — 403 이면 Cloudflare 봇 차단, 429 면 유입 제한(잠시 뒤 다시)`);
  }
  if (!home.res.headers['Cf-Cache-Status'] && !home.res.headers['cf-cache-status']) {
    console.warn(`cf-cache-status 머리가 없다 — ${GATEWAY} 가 Cloudflare 를 지나지 않는 주소인가(모든 요청이 none 으로 센다)`);
  }
  const cats = getJson('/catalog-service/api/category/categories', 'setup');
  seenColo(cats.res);
  const categories = Array.isArray(cats.body) ? cats.body.map((c) => String(c.id)).filter(Boolean) : [];
  if (!categories.length) {
    fail(`카테고리 목록이 비었다(${cats.res.status})`);
  }
  // 인기 상품 — 홈 구역 · 카테고리마다 첫 쪽의 상품을 나온 순서대로(앞이 더 인기라고 본다 — Zipf 0 번)
  // [JA] 人気商品 — ホームの区画 · カテゴリーごとの最初のページの商品を出た順に(前ほど人気と見る — Zipf の 0 番)
  const hot = [];
  const seen = new Set();
  const add = (p) => {
    if (p && p.slug && !seen.has(p.slug) && hot.length < HOT) {
      seen.add(p.slug);
      hot.push(p.slug);
    }
  };
  for (const section of (home.body && home.body.sections) || []) {
    (section.products || []).forEach(add);
  }
  for (const c of categories) {
    if (hot.length >= HOT) {
      break;
    }
    const page = getJson(`/catalog-service/api/search?category=${encodeURIComponent(c)}&page=1&pageSize=10&includeFilters=true`, 'setup');
    seenColo(page.res);
    ((page.body && page.body.product && page.body.product.content) || []).forEach(add);
  }
  const mix = Object.assign({}, MIX);
  if (PRODUCTS > 0) {
    // 범위의 처음과 끝이 실제로 있는가 — 없으면 긴 꼬리가 모두 4xx 라 '캐시 안 됨' 이 아니라 '없음' 을 잰다
    // [JA] 範囲の最初と最後が実際にあるか — なければロングテールがすべて 4xx で、「キャッシュされない」ではなく「ない」を測る
    for (const id of [PRODUCT_ID_OFFSET + 1, PRODUCT_ID_OFFSET + PRODUCTS]) {
      const r = http.get(`${GATEWAY}/catalog-service/api/product/${id}`, { headers: HEADERS, tags: { name: 'setup' } });
      if (r.status !== 200) {
        fail(`상품 id ${id} 가 없다(${r.status}) — PRODUCTS · PRODUCT_ID_OFFSET 을 운영 상품 범위에 맞춘다`);
      }
    }
  } else if (mix.product_tail > 0) {
    console.warn('PRODUCTS 가 없어 긴 꼬리(product_tail)를 뺀다 — 모델에서는 --products 로 따로 본다');
    mix.product_tail = 0;
  }
  if (!hot.length) {
    mix.product_hot = 0;
  }
  const problems = fleetProblems(RATES, mix, __ENV,
    { categories: categories.length, hot: hot.length, deepPages: DEEP_PAGES }, Number(TTL));
  if (problems.length) {
    fail(`여러 대 계획 거절:\n  - ${problems.join('\n  - ')}`);
  }
  if (START_AT) {
    const wait = START_AT * 1000 - Date.now();
    if (wait > 0) {
      sleep(wait / 1000);
    }
  }
  console.log(`edge-cache: ${GATEWAY} · 도착률 ${RATES.join(' → ')} × ${HOLD}(앞 ${WARM_SEC}초 제외) · 카테고리 ${categories.length}`
    + ` · 인기 상품 ${hot.length}(Zipf ${ZIPF}) · 긴 꼬리 ${PRODUCTS} · 비중 ${JSON.stringify(mix)}`);
  return { categories, hot, cdf: zipfCdf(Math.max(1, hot.length), ZIPF), mix, colos };
}

function pathFor(cls, data) {
  switch (cls) {
    case 'home':
      return '/catalog-service/api/content/home';
    case 'banners':
      return '/catalog-service/api/content/banners';
    case 'categories':
      return '/catalog-service/api/category/categories';
    case 'search':
    case 'search2': {
      const c = data.categories[Math.floor(Math.random() * data.categories.length)];
      return cls === 'search'
        ? `/catalog-service/api/search?category=${encodeURIComponent(c)}&page=1&pageSize=10&includeFilters=true`
        : `/catalog-service/api/search?category=${encodeURIComponent(c)}&page=2&pageSize=10&includeFilters=false`;
    }
    case 'search_deep': {
      const c = data.categories[Math.floor(Math.random() * data.categories.length)];
      const page = 3 + Math.floor(Math.random() * Math.max(1, DEEP_PAGES - 2));
      return `/catalog-service/api/search?category=${encodeURIComponent(c)}&page=${page}&pageSize=10&includeFilters=false`;
    }
    case 'product_hot':
      return `/catalog-service/api/product/${encodeURIComponent(data.hot[zipfIndex(data.cdf)])}`;
    default:
      return `/catalog-service/api/product/${PRODUCT_ID_OFFSET + 1 + Math.floor(Math.random() * PRODUCTS)}`;
  }
}

export function edge(data) {
  const cls = pickClass(data.mix);
  const res = http.get(`${GATEWAY}${pathFor(cls, data)}`, { headers: HEADERS, tags: { name: cls } });
  if (res.status === 403) {
    edgeBlocked.add(1);
  } else if (res.status === 429) {
    edgeLimited.add(1);
  } else if (res.status >= 500 || res.status === 0) {
    edge5xx.add(1);
  }
  const elapsed = (Date.now() - exec.scenario.startTime) / 1000;
  // 응답이 없으면(DNS · 연결 실패 — status 0) 앞단을 지나지 않았다 — 적중률에 넣지 않는다(edge_5xx 로만 센다).
  // 🐛 2026-11-27 본 측정 끝(1782초)에 노트북 DNS 가 잠깐 실패해 그 요청들이 'none' 으로 섞였다.
  // [JA] 応答なし(status 0)は前段を通っていない — ヒット率に入れない。
  if (elapsed < WARM_SEC || res.status === 0) {
    return;
  }
  const st = cacheStatus(res.headers['Cf-Cache-Status'] || res.headers['cf-cache-status']);
  const tags = { rate: String(exec.scenario.name).slice(1), cls, cache: st };
  edgeReq.add(1, tags);
  if (!servedFromEdge(st)) {
    edgeOrigin.add(1, { rate: tags.rate, cls });
  }
}

/** 요약 — 도착률 → 종류 → 상태별 수. 모델(edge-cache-model.py --measured)이 읽는다. [JA] 要約 — 到着率 → 種類 → 状態別の数。モデル(edge-cache-model.py --measured)が読む。 */
export function handleSummary(data) {
  const counts = {};
  const re = /^edge_req\{rate:(\d+),cls:([a-z_0-9]+),cache:([a-z]+)\}$/;
  for (const [key, m] of Object.entries(data.metrics)) {
    const hit = re.exec(key);
    if (!hit || !m.values || !m.values.count) {
      continue;
    }
    const [, rate, cls, st] = hit;
    counts[rate] = counts[rate] || {};
    counts[rate][cls] = counts[rate][cls] || {};
    counts[rate][cls][st] = m.values.count;
  }
  const setupData = data.setup_data || {};
  const out = {
    gateway: GATEWAY,
    ttlSeconds: Number(TTL),
    holdSeconds: HOLD_SEC,
    warmSeconds: WARM_SEC,
    mix: setupData.mix || MIX,
    categories: (setupData.categories || []).length,
    hot: (setupData.hot || []).length,
    zipf: ZIPF,
    deepPages: DEEP_PAGES,
    products: PRODUCTS,
    rates: RATES,
    // 여러 대(ops/66) — 데이터센터별로 합칠 때 쓴다. 한 대면 instance · region 이 비고 fleetInstances 1
    // [JA] 複数台 — データセンター別に合わせるときに使う。一台なら instance · region が空で fleetInstances 1
    instance: __ENV.EDGE_INSTANCE || '',
    region: __ENV.EDGE_REGION || '',
    fleetInstances: Number(__ENV.EDGE_FLEET_INSTANCES || 1),
    colos: setupData.colos || {},
    counts,
  };
  const lines = ['도착률  종류          요청   앞단에서   적중률'];
  for (const rate of Object.keys(counts).sort((a, b) => a - b)) {
    for (const cls of Object.keys(counts[rate]).sort()) {
      const c = counts[rate][cls];
      const total = Object.values(c).reduce((a, b) => a + b, 0);
      const edgeServed = ['hit', 'stale', 'updating'].reduce((a, s) => a + (c[s] || 0), 0);
      lines.push(`${rate.padStart(5)}  ${cls.padEnd(12)} ${String(total).padStart(6)} ${String(edgeServed).padStart(9)}`
        + `   ${total ? ((100 * edgeServed) / total).toFixed(1) : '-'}%`);
    }
  }
  return {
    [SUMMARY_FILE]: JSON.stringify(out, null, 2),
    stdout: `${lines.join('\n')}\n\n다음: python3 ops/tools/edge-cache-model.py --measured ${SUMMARY_FILE}`
      + `${out.fleetInstances > 1 ? ' (여러 대는 ops/tools/edge-fleet-merge.py 로 먼저 합친다)' : ''}\n`,
  };
}
