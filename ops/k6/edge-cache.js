// 前段(Cloudflare)キャッシュのヒット率計測 — ノート PC 1 台から本番アドレスへ低い到着率だけ(docs/91 §2-9-1)。
//
// 実行(ops/53 の外 — クラスター内の k6 Job は Cloudflare を通らないのでこれを測れない):
//   k6 run ops/k6/edge-cache.js                                   # 10 → 25 → 50 リクエスト/秒、各 10 分
//   RATES=10,25 HOLD=5m PRODUCTS=2000000 PRODUCT_ID_OFFSET=1000000 k6 run ops/k6/edge-cache.js
//   結果: edge-cache-summary.json(種類 · 到着率 · cf-cache-status 別の件数) → python3 ops/tools/edge-cache-model.py --measured edge-cache-summary.json
//
// 守ること(edge-plan.js — 試験 EdgeCacheToolTest):
//   · 到着率 ≤ EDGE_MAX_RATE(既定 50、最大 100) — 5,000 は送らずに計算する
//   · 計測全体が本番バックアップの時間帯(02:45 ~ 05:15 UTC)と重なるなら開始しない
//   · 403(Cloudflare のボット遮断 · チャレンジ) · 429(流入制限 — 外れた要求だけがゲートウェイに届く) · 5xx が溜まれば自ら止まる
//   · CF-Connecting-IP を載せない(Cloudflare が実 IP で上書きする) · Accept は JSON(catalog は */* だと CBOR — キャッシュ外)
//   · 探針クエリ(probe=)を載せない — それは常にキャッシュを素通りする(EdgeCacheHeaders)
// 限界: ノート PC 1 台は Cloudflare のデータセンター 1 か所しか見ない — 実際の客は複数か所に散らばってそれぞれ外れる。モデルの --pops で見る。
// 複数台(AWS リージョンごと — ops/66-aws-edge-fleet.sh, docs/91 §2-9-3): EDGE_FLEET_INSTANCES · EDGE_FLEET_POPS · EDGE_ORIGIN_BUDGET を渡すと
//   比重の既定値が FLEET_MIX(アドレス数が決まった種類だけ)になり、setup が「オリジンに届く要求の上端」を予算(既定 40 · 最大 80/秒)と比べて超えれば
//   開始しない(fleetProblems)。EDGE_START_AT(Unix 秒)まで待ち、全台が同じ瞬間に階段を上る。要約に応答したデータセンター
//   (cf-ray の末尾 — setup の要求)を書く → ops/tools/edge-fleet-merge.py がデータセンター別に合わせる。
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
// 到着率ごとに先頭の WARM は数えない — キャッシュが空の最初の瞬間を除き、安定したヒット率だけ
const WARM_SEC = seconds(__ENV.WARM || '1m');
const FLEET = Number(__ENV.EDGE_FLEET_INSTANCES || 1) > 1;
const MIX_TEXT = __ENV.MIX || (FLEET ? FLEET_MIX : DEFAULT_MIX);
const START_AT = Number(__ENV.EDGE_START_AT || 0);  // 複数台が同じ瞬間に — Unix 秒(0 ならすぐ)
const SUMMARY_FILE = __ENV.EDGE_SUMMARY || 'edge-cache-summary.json';
const HOT = Number(__ENV.HOT || 200);          // 人気商品の数(Zipf の K) — ホーム · カテゴリーの最初のページから集める
const ZIPF = Number(__ENV.ZIPF || 1.0);        // 人気の偏り — 大きいほど少数の商品に集まる
const DEEP_PAGES = Number(__ENV.DEEP_PAGES || 50); // 検索の深いページ 3 ~ DEEP_PAGES(モデルの --deep-pages)
const PRODUCTS = Number(__ENV.PRODUCTS || 0);  // ロングテール — 商品 id の範囲(ops/44 と同じ ID_OFFSET+1 ~ +PRODUCTS)
const PRODUCT_ID_OFFSET = Number(__ENV.PRODUCT_ID_OFFSET || 1000000);
const TTL = __ENV.TTL || '30';                 // サーバーの s-maxage(EdgeCacheHeaders) — 要約に書きモデルが読む

const problems = planProblems(RATES, HOLD_SEC, __ENV.EDGE_MAX_RATE || DEFAULT_MAX_RATE, new Date());
if (problems.length) {
  throw new Error(`edge-cache 計画の拒否:\n  - ${problems.join('\n  - ')}`);
}
const MIX = parseMix(MIX_TEXT);

// X-Synthetic — 指標で客と分ける(docs/118)。ヘッダーなので前段のキャッシュキーはそのまま(probe= とは違う)。
const HEADERS = { Accept: 'application/json', 'Accept-Language': 'ko', 'X-Synthetic': __ENV.SYNTHETIC || 'k6' };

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
  // k6 は閾値を掛けた部分指標だけを要約に残す — 到着率 × 種類 × 状態ごとに常に通るもの(count>=0)を掛ける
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
  setupTimeout: '360s',   // 複数台は EDGE_START_AT まで setup で待つ(最大 300 秒)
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
    fail(`EDGE_START_AT が 300秒より後だ(${START_AT}) — ops/66 が今 + 90秒で渡す`);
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
    fail(`ホームが ${home.res.status} ${type || '(形式なし)'} — 403 なら Cloudflare のボット遮断、429 なら流入制限(しばらくして再度)`);
  }
  if (!home.res.headers['Cf-Cache-Status'] && !home.res.headers['cf-cache-status']) {
    console.warn(`cf-cache-status ヘッダーがない — ${GATEWAY} は Cloudflare を通らないアドレスか(すべてのリクエストを none と数える)`);
  }
  const cats = getJson('/catalog-service/api/category/categories', 'setup');
  seenColo(cats.res);
  const categories = Array.isArray(cats.body) ? cats.body.map((c) => String(c.id)).filter(Boolean) : [];
  if (!categories.length) {
    fail(`カテゴリ一覧が空だ(${cats.res.status})`);
  }
  // 人気商品 — ホームの区画 · カテゴリーごとの最初のページの商品を出た順に(前ほど人気と見る — Zipf の 0 番)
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
    // 範囲の最初と最後が実際にあるか — なければロングテールがすべて 4xx で、「キャッシュされない」ではなく「ない」を測る
    for (const id of [PRODUCT_ID_OFFSET + 1, PRODUCT_ID_OFFSET + PRODUCTS]) {
      const r = http.get(`${GATEWAY}/catalog-service/api/product/${id}`, { headers: HEADERS, tags: { name: 'setup' } });
      if (r.status !== 200) {
        fail(`商品 id ${id} がない(${r.status}) — PRODUCTS · PRODUCT_ID_OFFSET を本番の商品範囲に合わせる`);
      }
    }
  } else if (mix.product_tail > 0) {
    console.warn('PRODUCTS がないのでロングテール(product_tail)を外す — モデルでは --products で別に見る');
    mix.product_tail = 0;
  }
  if (!hot.length) {
    mix.product_hot = 0;
  }
  const problems = fleetProblems(RATES, mix, __ENV,
    { categories: categories.length, hot: hot.length, deepPages: DEEP_PAGES }, Number(TTL));
  if (problems.length) {
    fail(`複数台計画の拒否:\n  - ${problems.join('\n  - ')}`);
  }
  if (START_AT) {
    const wait = START_AT * 1000 - Date.now();
    if (wait > 0) {
      sleep(wait / 1000);
    }
  }
  console.log(`edge-cache: ${GATEWAY} · 到着率 ${RATES.join(' → ')} × ${HOLD}(先頭 ${WARM_SEC}秒除外) · カテゴリ ${categories.length}`
    + ` · 人気商品 ${hot.length}(Zipf ${ZIPF}) · ロングテール ${PRODUCTS} · 比重 ${JSON.stringify(mix)}`);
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
  // 応答がなければ(DNS · 接続失敗 — status 0)前段を通っていない — ヒット率に入れない(edge_5xx でだけ数える)。
  // 🐛 2026-11-27 本計測の終わり(1782 秒)にノート PC の DNS が一瞬失敗し、それらの要求が 'none' として混ざった。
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

/** 要約 — 到着率 → 種類 → 状態別の件数。モデル(edge-cache-model.py --measured)が読む。 */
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
    // 複数台(ops/66) — データセンター別に合わせるときに使う。一台なら instance · region が空で fleetInstances 1
    instance: __ENV.EDGE_INSTANCE || '',
    region: __ENV.EDGE_REGION || '',
    fleetInstances: Number(__ENV.EDGE_FLEET_INSTANCES || 1),
    colos: setupData.colos || {},
    counts,
  };
  const lines = ['到着率  種類          リクエスト 前段で     ヒット率'];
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
    stdout: `${lines.join('\n')}\n\n次: python3 ops/tools/edge-cache-model.py --measured ${SUMMARY_FILE}`
      + `${out.fleetInstances > 1 ? ' (複数台は ops/tools/edge-fleet-merge.py で先にまとめる)' : ''}\n`,
  };
}
