// 前段(Cloudflare)キャッシュのヒット率計測の計画 — edge-cache.js が使う純粋関数(k6 モジュールなし、LoadK6ScriptTest が node で回す)。
//
// 本番(www.ysyproject.com)にノート PC 一台で低い到着率だけを送る(docs/91 §2-9-1)。5,000 リクエスト/秒を直接送らない理由:
// キャッシュを外れたリクエスト(詳細・検索のロングテール)はオリジンへ行き、本番オリジンの天井は 174.6 リクエスト/秒だ(docs/91 §4-1)・IP 一つなので流入制限
// (毎秒 20・バースト 40 — 外れたリクエストだけが受ける)に掛かる・Cloudflare データセンター一か所しか見えず実際より良く出る。そこで低い到着率
// いくつかで URL 種類別のヒット率を測り、5,000 は ops/tools/edge-cache-model.py が計算する。

/** 種類別の比重(整数 — 合計で割る)。モデル(edge-cache-model.py DEFAULT_MIX)と同じ文字でなければならない — ガード EdgeCacheToolTest。 */
export const DEFAULT_MIX = 'home:20,banners:10,categories:5,search:15,search2:10,search_deep:10,product_hot:20,product_tail:10';

/** 種類 — アドレス一つ(single)・カテゴリごとに一つ(per_category)・カテゴリ × 深いページ(deep)・人気商品(zipf)・ロングテール(uniform)。 */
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

/** cf-cache-status の値 — それ以外は other。hit・stale・updating だけがオリジンへ行かない。 */
export const CACHE_STATUSES = ['hit', 'stale', 'updating', 'miss', 'expired', 'revalidated', 'bypass', 'dynamic', 'none', 'other'];
const SERVED_FROM_EDGE = new Set(['hit', 'stale', 'updating']);

/** 本番一台の安全上限 — EDGE_MAX_RATE で下げることはできてもこの値を超えることはできない(外れたリクエストが流入制限・天井に届く)。 */
export const HARD_MAX_RATE = 100;
export const DEFAULT_MAX_RATE = 50;

/** 本番バックアップ時間帯(UTC 分) — 02:45 ~ 05:15(postgres-backup 03:00・mongo-backup 04:00、ops/53 PROD_READONLY と同じ)。 */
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

/** "10m"・"30s"・"1m30s" → 秒。 */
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
 * 計画の点検 — 違反すれば理由のリスト(空なら通過)。now は開始時刻(Date)、holdSec は到着率一つの長さ(秒)。
 * 上限は EDGE_MAX_RATE(既定 50、最大 HARD_MAX_RATE)、計測全体がバックアップ時間帯と重なれば拒否。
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

/** 比重どおりに種類を 1 つ。 */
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

/** Zipf(s) 累積分布 — 0 番が最も人気。zipfIndex が使う(モデルの zipf_probs と同じ式)。 */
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

/** cf-cache-status ヘッダ → CACHE_STATUSES の一つ(なければ none)。 */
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

// ─── 複数台(AWS リージョンごとの負荷生成器、ops/66 — docs/91 §2-9-3) ───────────────────────────────────────────────
//
// 一台の到着率上限(HARD_MAX_RATE 100)はそのままにし、全体を 'オリジンに届くリクエスト/秒' の上端で抑える。キャッシュされる種類は
// データセンターごとにアドレス数 ÷ TTL が外れの上端なので(30 秒間にアドレス一つに外れ一つ)到着率を上げてもオリジンは増えない。
// ロングテール(product_tail)はほぼすべて外れて到着率の分だけオリジンへ行く — だから複数台ではその分がオリジン予算をすぐに食う。

/**
 * 複数台の既定の比重 — アドレス数が決まった種類だけ(ロングテール・深いページを除く): 到着率を上げてもオリジンはデータセンターごとに(アドレス数 ÷ TTL)を
 * 超えない。ロングテール・深いページのヒット率は一台の計測(§2-9-1)ですでに測った — 到着率にほぼ比例して外れる。
 */
export const FLEET_MIX = 'home:20,banners:10,categories:5,search:15,search2:10,product_hot:20';

/** 複数台全体の到着率の上限 — 本番サイトに送るものなので計画ミス一つで大きな数が出ないように。 */
export const FLEET_HARD_MAX_TOTAL = 2000;
/** オリジン(ゲートウェイ)に届くリクエスト/秒の上端 — 既定 40・最大 80(本番天井 174.6 の半分未満 — 客の分を残す)。 */
export const DEFAULT_ORIGIN_BUDGET = 40;
export const HARD_ORIGIN_BUDGET = 80;
/** ゲートウェイの流入制限(IP 一つ毎秒 20 — 外れたリクエストだけが届く) — 一台の外れの上端がこれを超えると 429 を測ることになる。 */
export const GATEWAY_PER_IP_RPS = 20;

/** 種類一つの '互いに異なるアドレス数' — 上端の計算用(uniform は無限とみなす)。 */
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
 * 複数台が到着率 rate(一台あたり)で送るときにオリジンに届くリクエスト/秒の上端(モデルではなく上限 — ポアソン仮定なし)。
 * データセンター pops か所に均等に分かれるとみなす(外れはデータセンターごとに別)。
 * @return { total, perInstance } — perInstance は一台(= IP 一つ)がオリジンに送る上端
 */
export function originBound(mix, rate, instances, pops, shape, ttl) {
  const weights = Object.entries(mix).filter(([, w]) => w > 0);
  const sum = weights.reduce((a, [, w]) => a + w, 0);
  const fleetRate = rate * instances;
  const perPop = fleetRate / Math.max(1, pops);
  let bounded = 0;   // データセンター一つ
  let tail = 0;      // 全体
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
  // 一つのデータセンターの外れはそこへ行く台数で分け合うが最悪(一台がすべて受ける)を見る + 自分の分のロングテール
  const perInstance = bounded + tail / instances;
  return { total, perInstance };
}

/**
 * 複数台の計画点検 — 違反すれば理由のリスト。env は __ENV の形(EDGE_FLEET_INSTANCES・EDGE_FLEET_POPS・EDGE_ORIGIN_BUDGET)、
 * shape は setup が集めた { categories, hot, deepPages }。一台(EDGE_FLEET_INSTANCES なし・1)は空のリスト。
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

/** cf-ray ヘッダ('8f1c…-NRT')の末尾 — 応答した Cloudflare データセンター(空港コード)。なければ '?'。 */
export function colo(cfRay) {
  const m = /-([A-Z]{3})$/.exec(String(cfRay || '').trim());
  return m ? m[1] : '?';
}
