// 앞단(Cloudflare) 캐시 적중률 측정의 계획 — edge-cache.js 가 쓰는 순수 함수(k6 모듈 없음, LoadK6ScriptTest 가 node 로 돌린다).
// [JA] 前段(Cloudflare)キャッシュのヒット率計測の計画 — edge-cache.js が使う純粋関数(k6 モジュールなし)。
//
// 운영(www.ysyproject.com)에 노트북 한 대로 낮은 도착률만 보낸다(docs/91 §2-9-1). 5,000 요청/초를 직접 보내지 않는 이유:
// 캐시에서 빗나간 요청(상세 · 검색의 긴 꼬리)은 원본으로 가고 운영 원본의 천장은 174.6 요청/초다(docs/91 §4-1) · IP 하나라 유입 제한
// (초당 20 · 버스트 40 — 빗나간 요청만 받는다)에 걸린다 · Cloudflare 데이터센터 한 곳만 보여 실제보다 좋게 나온다. 그래서 낮은 도착률
// 몇 개에서 URL 종류별 적중률을 재고, 5,000 은 ops/tools/edge-cache-model.py 가 계산한다.
// [JA] 本番へノート PC 1 台で低い到着率だけを送る。5,000 は直接送らず、URL 種別ごとのヒット率を測ってモデルで計算する。

/** 종류별 비중(정수 — 합으로 나눈다). 모델(edge-cache-model.py DEFAULT_MIX)과 같은 글자여야 한다 — 가드 EdgeCacheToolTest. [JA] 種類別の比重(整数 — 合計で割る)。モデル(edge-cache-model.py DEFAULT_MIX)と同じ文字でなければならない — ガード EdgeCacheToolTest。 */
export const DEFAULT_MIX = 'home:20,banners:10,categories:5,search:15,search2:10,search_deep:10,product_hot:20,product_tail:10';

/** 종류 — 주소 하나(single) · 카테고리마다 하나(per_category) · 카테고리 × 깊은 쪽(deep) · 인기 상품(zipf) · 긴 꼬리(uniform). [JA] 種類 — アドレス一つ(single) · カテゴリーごとに一つ(per_category) · カテゴリー × 深いページ(deep) · 人気商品(zipf) · ロングテール(uniform)。 */
export const CLASSES = {
  home: 'single',
  banners: 'single',
  categories: 'single',
  search: 'per_category',
  search2: 'per_category',
  search_deep: 'deep',
  product_hot: 'zipf',
  product_tail: 'uniform',
};

/** cf-cache-status 의 값 — 그 밖은 other. hit · stale · updating 만 원본에 가지 않는다. [JA] cf-cache-status の値 — それ以外は other。hit · stale · updating だけが原本に行かない。 */
export const CACHE_STATUSES = ['hit', 'stale', 'updating', 'miss', 'expired', 'revalidated', 'bypass', 'dynamic', 'none', 'other'];
const SERVED_FROM_EDGE = new Set(['hit', 'stale', 'updating']);

/** 운영 한 대의 안전 상한 — EDGE_MAX_RATE 로 낮출 수는 있어도 이 값을 넘길 수는 없다(빗나간 요청이 유입 제한 · 천장에 닿는다). [JA] 本番一台の安全上限 — EDGE_MAX_RATE で下げられても、この値は超えられない(外れた要求が流入制限 · 天井に届く)。 */
export const HARD_MAX_RATE = 100;
export const DEFAULT_MAX_RATE = 50;

/** 운영 백업 시간대(UTC 분) — 02:45 ~ 05:15(postgres-backup 03:00 · mongo-backup 04:00, ops/53 PROD_READONLY 와 같다). [JA] 本番のバックアップ時間帯(UTC の分) — 02:45 〜 05:15(postgres-backup 03:00 · mongo-backup 04:00、ops/53 PROD_READONLY と同じ)。 */
export const BACKUP_WINDOW = [2 * 60 + 45, 5 * 60 + 15];

export function parseRates(text) {
  const rates = String(text || '').split(',').map((s) => s.trim()).filter(Boolean).map(Number);
  if (!rates.length || rates.some((r) => !Number.isInteger(r) || r <= 0)) {
    throw new Error(`RATES 는 양의 정수 목록이다(예: 10,25,50) — '${text}'`);
  }
  return rates;
}

export function parseMix(text) {
  const mix = {};
  for (const part of String(text || DEFAULT_MIX).split(',').map((s) => s.trim()).filter(Boolean)) {
    const [name, w] = part.split(':');
    if (!(name in CLASSES)) {
      throw new Error(`MIX 의 모르는 종류 '${name}' — ${Object.keys(CLASSES).join(' · ')}`);
    }
    const weight = Number(w);
    if (!Number.isFinite(weight) || weight < 0) {
      throw new Error(`MIX 의 비중은 0 이상의 수 — '${part}'`);
    }
    mix[name] = weight;
  }
  if (Object.values(mix).reduce((a, b) => a + b, 0) <= 0) {
    throw new Error('MIX 의 비중 합이 0 이다');
  }
  return mix;
}

/** "10m" · "30s" · "1m30s" → 초. [JA] "10m" · "30s" · "1m30s" → 秒。 */
export function seconds(text) {
  let sec = 0;
  const re = /(\d+)(ms|s|m|h)/g;
  let m;
  while ((m = re.exec(String(text))) !== null) {
    sec += Number(m[1]) * { ms: 0.001, s: 1, m: 60, h: 3600 }[m[2]];
  }
  return sec;
}

/**
 * 계획 점검 — 어기면 이유 목록(비면 통과). now 는 시작 시각(Date), holdSec 은 도착률 하나의 길이(초).
 * 상한은 EDGE_MAX_RATE(기본 50, 최대 HARD_MAX_RATE), 측정 전체가 백업 시간대와 겹치면 거절.
 * [JA] 計画の点検 — 違反すれば理由の一覧(空なら合格)。上限は EDGE_MAX_RATE(既定 50、最大 HARD_MAX_RATE)、測定全体がバックアップ時間帯と重なれば拒否。
 */
export function planProblems(rates, holdSec, maxRate, now) {
  const problems = [];
  const cap = Math.min(Number(maxRate || DEFAULT_MAX_RATE), HARD_MAX_RATE);
  if (Number(maxRate) > HARD_MAX_RATE) {
    problems.push(`EDGE_MAX_RATE ${maxRate} 는 ${HARD_MAX_RATE} 를 넘을 수 없다 — 운영 원본 한 대 · IP 하나의 유입 제한`);
  }
  for (const r of rates) {
    if (r > cap) {
      problems.push(`도착률 ${r} > 상한 ${cap} — 5,000 은 보내지 않고 계산한다(ops/tools/edge-cache-model.py)`);
    }
  }
  const startMin = now.getUTCHours() * 60 + now.getUTCMinutes();
  const endMin = startMin + Math.ceil((rates.length * holdSec) / 60);
  for (const day of [0, 1440]) {
    const [lo, hi] = [BACKUP_WINDOW[0] + day, BACKUP_WINDOW[1] + day];
    if (startMin < hi && endMin > lo) {
      problems.push('측정이 운영 백업 시간대(02:45 ~ 05:15 UTC)와 겹친다 — 그 밖에서 시작한다');
      break;
    }
  }
  return problems;
}

/** 비중대로 종류 하나. [JA] 比重どおりに種類を一つ。 */
export function pickClass(mix, rnd = Math.random) {
  const entries = Object.entries(mix).filter(([, w]) => w > 0);
  const total = entries.reduce((a, [, w]) => a + w, 0);
  let x = rnd() * total;
  for (const [name, w] of entries) {
    x -= w;
    if (x < 0) {
      return name;
    }
  }
  return entries[entries.length - 1][0];
}

/** Zipf(s) 누적 분포 — 0 번이 가장 인기. zipfIndex 가 쓴다(모델의 zipf_probs 와 같은 식). [JA] Zipf(s) の累積分布 — 0 番が最も人気。zipfIndex が使う(モデルの zipf_probs と同じ式)。 */
export function zipfCdf(k, s) {
  const w = Array.from({ length: k }, (_, i) => 1 / Math.pow(i + 1, s));
  const total = w.reduce((a, b) => a + b, 0);
  let acc = 0;
  return w.map((x) => (acc += x / total));
}

export function zipfIndex(cdf, rnd = Math.random) {
  const x = rnd();
  let lo = 0;
  let hi = cdf.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (cdf[mid] < x) {
      lo = mid + 1;
    } else {
      hi = mid;
    }
  }
  return lo;
}

/** cf-cache-status 머리 → CACHE_STATUSES 의 하나(없으면 none). [JA] cf-cache-status ヘッダー → CACHE_STATUSES の一つ(なければ none)。 */
export function cacheStatus(header) {
  const v = String(header || '').trim().toLowerCase();
  if (!v) {
    return 'none';
  }
  return CACHE_STATUSES.includes(v) ? v : 'other';
}

export function servedFromEdge(status) {
  return SERVED_FROM_EDGE.has(status);
}

// ─── 여러 대(AWS 리전마다 부하기, ops/66 — docs/91 §2-9-3) ───────────────────────────────────────────────
// [JA] 複数台(AWS リージョンごとの負荷生成機)。一台ごとの上限は上と同じ 100、全体の原本到着を予算で抑える。
//
// 한 대의 도착률 상한(HARD_MAX_RATE 100)은 그대로 두고, 전체를 '원본에 닿는 요청/초' 의 위쪽 끝으로 막는다. 캐시되는 종류는
// 데이터센터마다 주소 수 ÷ TTL 이 빗나감의 위쪽 끝이라(30초 동안 주소 하나에 빗나감 하나) 도착률을 올려도 원본은 늘지 않는다.
// 긴 꼬리(product_tail)는 거의 다 빗나가 도착률만큼 원본에 간다 — 그래서 여러 대에서는 그 몫이 원본 예산을 바로 먹는다.

/**
 * 여러 대의 기본 비중 — 주소 수가 정해진 종류만(긴 꼬리 · 깊은 쪽 빼기): 도착률을 올려도 원본은 데이터센터마다 (주소 수 ÷ TTL) 를
 * 넘지 않는다. 긴 꼬리 · 깊은 쪽의 적중률은 한 대 측정(§2-9-1)이 이미 쟀다 — 도착률에 거의 비례해 빗나간다.
 * [JA] 複数台の既定の比重 — アドレス数が決まった種類だけ(ロングテール · 深いページを除く): 到着率を上げても原本はデータセンターごとに (アドレス数 ÷ TTL) を超えない。ロングテール · 深いページのヒット率は一台の測定(§2-9-1)で測った。
 */
export const FLEET_MIX = 'home:20,banners:10,categories:5,search:15,search2:10,product_hot:20';

/** 여러 대 전체 도착률의 상한 — 운영 사이트에 보내는 것이라 계획 실수 하나로 큰 수가 나가지 않게. [JA] 複数台全体の到着率の上限 — 本番サイトに送るので計画のミス一つで大きな数が出ないように。 */
export const FLEET_HARD_MAX_TOTAL = 2000;
/** 원본(게이트웨이)에 닿는 요청/초의 위쪽 끝 — 기본 40 · 최대 80(운영 천장 174.6 의 절반 아래 — 손님 몫을 남긴다). [JA] 原本(ゲートウェイ)に届く要求/秒の上端 — 既定 40 · 最大 80(本番の天井 174.6 の半分以下 — 客の分を残す)。 */
export const DEFAULT_ORIGIN_BUDGET = 40;
export const HARD_ORIGIN_BUDGET = 80;
/** 게이트웨이 유입 제한(IP 하나 초당 20 — 빗나간 요청만 닿는다) — 한 대의 빗나감 위쪽 끝이 이것을 넘으면 429 를 잰다. [JA] ゲートウェイの流入制限(IP 一つ毎秒 20 — 外れた要求だけ届く) — 一台の外れの上端がこれを超えると 429 を測る。 */
export const GATEWAY_PER_IP_RPS = 20;

/** 종류 하나의 '서로 다른 주소 수' — 위쪽 끝 계산용(uniform 은 무한으로 본다). [JA] 種類一つの「異なるアドレス数」 — 上端の計算用(uniform は無限と見る)。 */
export function urlCount(cls, { categories, hot, deepPages }) {
  switch (CLASSES[cls]) {
    case 'single':
      return 1;
    case 'per_category':
      return Math.max(1, categories);
    case 'deep':
      return Math.max(1, categories) * Math.max(1, deepPages - 2);
    case 'zipf':
      return Math.max(0, hot);
    default:
      return Infinity;
  }
}

/**
 * 여러 대가 도착률 rate(한 대) 로 보낼 때 원본에 닿는 요청/초의 위쪽 끝(모델이 아니라 상한 — 포아송 가정 없이).
 * 데이터센터 pops 곳에 고르게 나뉜다고 본다(빗나감은 데이터센터마다 따로).
 * @return { total, perInstance } — perInstance 는 한 대(= IP 하나)가 원본에 보내는 위쪽 끝
 * [JA] 複数台が到着率 rate(一台)で送るとき原本に届く要求/秒の上端(モデルではなく上限 — ポアソン仮定なし)。データセンター pops か所に均等に分かれると見る。@return { total, perInstance } — perInstance は一台(= IP 一つ)が原本に送る上端
 */
export function originBound(mix, rate, instances, pops, shape, ttl) {
  const weights = Object.entries(mix).filter(([, w]) => w > 0);
  const sum = weights.reduce((a, [, w]) => a + w, 0);
  const fleetRate = rate * instances;
  const perPop = fleetRate / Math.max(1, pops);
  let bounded = 0;   // 데이터센터 하나 [JA] データセンター一つ
  let tail = 0;      // 전체 [JA] 全体
  for (const [cls, w] of weights) {
    const share = w / sum;
    const urls = urlCount(cls, shape);
    if (urls === Infinity) {
      tail += fleetRate * share;
    } else {
      bounded += Math.min(perPop * share, urls / ttl);
    }
  }
  const total = bounded * Math.max(1, pops) + tail;
  // 한 데이터센터의 빗나감은 그곳으로 가는 대수가 나눠 갖지만 최악(한 대가 모두 맞음)을 본다 + 제 몫의 긴 꼬리
  // [JA] 一つのデータセンターの外れはそこへ行く台数で分け合うが最悪(一台がすべて受ける)を見る + 自分の分のロングテール
  const perInstance = bounded + tail / instances;
  return { total, perInstance };
}

/**
 * 여러 대 계획 점검 — 어기면 이유 목록. env 는 __ENV 모양(EDGE_FLEET_INSTANCES · EDGE_FLEET_POPS · EDGE_ORIGIN_BUDGET),
 * shape 은 setup 이 모은 { categories, hot, deepPages }. 한 대(EDGE_FLEET_INSTANCES 없음 · 1)는 빈 목록.
 * [JA] 複数台の計画の点検 — 違反すれば理由の一覧。env は __ENV の形、shape は setup が集めた { categories, hot, deepPages }。一台なら空の一覧。
 */
export function fleetProblems(rates, mix, env, shape, ttl) {
  const instances = Number(env.EDGE_FLEET_INSTANCES || 1);
  if (instances <= 1) {
    return [];
  }
  const problems = [];
  const pops = Number(env.EDGE_FLEET_POPS || 1);
  if (!Number.isInteger(instances) || !Number.isInteger(pops) || pops < 1 || pops > instances) {
    problems.push(`EDGE_FLEET_INSTANCES(${env.EDGE_FLEET_INSTANCES}) · EDGE_FLEET_POPS(${env.EDGE_FLEET_POPS}) 는 1 ≤ 데이터센터 ≤ 대수 의 정수`);
    return problems;
  }
  const budget = Number(env.EDGE_ORIGIN_BUDGET || DEFAULT_ORIGIN_BUDGET);
  if (!(budget > 0) || budget > HARD_ORIGIN_BUDGET) {
    problems.push(`EDGE_ORIGIN_BUDGET ${env.EDGE_ORIGIN_BUDGET} 는 0 초과 ${HARD_ORIGIN_BUDGET} 이하 — 운영 원본 천장 174.6 의 절반 아래`);
  }
  for (const r of rates) {
    if (r * instances > FLEET_HARD_MAX_TOTAL) {
      problems.push(`전체 도착률 ${r} × ${instances}대 = ${r * instances} > ${FLEET_HARD_MAX_TOTAL}`);
    }
    const b = originBound(mix, r, instances, pops, shape, ttl);
    if (b.total > Math.min(budget, HARD_ORIGIN_BUDGET)) {
      problems.push(`도착률 ${r} × ${instances}대에서 원본에 닿는 요청의 위쪽 끝 ${b.total.toFixed(1)}/초 > 예산 ${budget}`
        + ' — 긴 꼬리(product_tail) · 깊은 쪽(search_deep) 몫을 줄이거나 도착률을 낮춘다');
    }
    if (b.perInstance > GATEWAY_PER_IP_RPS * 0.75) {
      problems.push(`한 대의 빗나감 위쪽 끝 ${b.perInstance.toFixed(1)}/초 — 게이트웨이 IP 당 ${GATEWAY_PER_IP_RPS}/초의 75% 를 넘어 429 를 잰다`);
    }
  }
  return problems;
}

/** cf-ray 머리('8f1c…-NRT')의 끝 — 응답한 Cloudflare 데이터센터(공항 코드). 없으면 '?'. [JA] cf-ray ヘッダー('8f1c…-NRT')の末尾 — 応答した Cloudflare のデータセンター(空港コード)。なければ '?'。 */
export function colo(cfRay) {
  const m = /-([A-Z]{3})$/.exec(String(cfRay || '').trim());
  return m ? m[1] : '?';
}
