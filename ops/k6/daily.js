// 毎日のトラフィック試験 — 読み取りのみ・ログインなし・同じ小さな負荷(毎秒 20・10 分)で日ごとに p95・p99・エラーを残す(docs/106)。
// 実行: ./ops/70-daily-load.sh run (本番ノードのタイマーが毎日 20:00 UTC — ops/53 daily → クラスタ内 k6 Job)。
//
//   · 最初の 1 分(warmup)は捨てる — JIT・コネクションプール(docs/92 §4-1)。判定・記録は measure の 9 分だけ({scenario:measure})。
//   · 停止(docs/106 §3): measure の 5xx・タイムアウト > 1% または p99 > 2 秒 — 計測区間 60 秒後(ウォームアップ + 60 秒)から見て超えたらその場で(abortOnFail、終了コード 99)。
//   · すべてのリクエストに X-Synthetic: daily-load ヘッダ + probe=daily-load クエリ(daily-plan.js) — 前段キャッシュの外・ログで区別できるように。
//   · 客の IP の模倣(CLIENT_IPS) — 本番の流入制限(IP ごとに毎秒 20)を変えずにバケットを分ける(ops/53 が CLIENT_IPS ≥ 100 を要求)。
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
// 判定は計測区間で 1 分を見たあとから(ウォームアップ + 60 秒 — delayAbortEval は試験開始から数える)
const ABORT_DELAY = abortDelay(WARMUP);

const arrival = (extra) => Object.assign({
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  preAllocatedVUs: Math.max(10, RATE),
  maxVUs: Math.max(40, RATE * 4),
}, extra);

// 種類ごとに p95・p99・件数を要約に残す閾値 — 常に通る(k6 は閾値を掛けた部分指標だけを要約に書く)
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

/** GET — 客の IP(baseHeaders) + 合成を示すヘッダ。 */
function get(path, params = {}) {
  return http.get(`${GATEWAY}${path}`, Object.assign({}, params, { headers: Object.assign({}, baseHeaders(), { 'X-Synthetic': PROBE }) }));
}

/** 最初のリクエスト — 新しい k6 Pod はネットワークポリシーに入るまで数秒接続が拒否される(lib.getWhenReachable と同じ理由、2026-11-21)。 */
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
  // トップ画面のカテゴリが空ならカテゴリメニュー(ヘッダ・サイドメニューと同じアドレス)から
  if (!cats.length) {
    const menu = json(get(`/catalog-service/api/category/categories?probe=${PROBE}`, { tags: { name: 'setup' } }));
    for (const c of Array.isArray(menu) ? menu : []) {
      if (c && c.id != null) {
        cats.push(String(c.id));
      }
    }
  }
  if (!cats.length || !products.length) {
    fail(`最初の画面にカテゴリ ${cats.length} · 商品 ${products.length} — 選ぶものがない(データ · catalog の状態から)`);
  }
  if (!TERMS.length || !PREFIXES.length) {
    fail('daily-terms.txt · autocomplete-prefixes.txt が空だ');
  }
  // 自動補完がまだないクラスタ(autocomplete-service デプロイ前 — ゲートウェイ 404・503)ならその種類を外して回す — 外さないとリクエストの 10% が
  // 失敗して毎日止まる。外れた日は結果の routes に suggest がない(基準線は入った日から)。
  const suggest = get(pathFor('suggest', { prefixes: PREFIXES }), { tags: { name: 'setup' } }).status === 200;
  console.log(`毎日の試験: 毎秒 ${RATE} · ウォームアップ ${WARMUP} + 測定 ${MEASURE} · カテゴリ ${cats.length} · 商品 ${products.length} · 検索語 ${TERMS.length} · 接頭辞 ${PREFIXES.length}`
    + (suggest ? '' : ' · ⚠️ オートコンプリートが応答しないので外して回す(残りは比率どおり)'));
  return { categories: cats, products, terms: TERMS, prefixes: PREFIXES, suggest };
}

export default function (data) {
  let kind = pickKind();
  while (kind === 'suggest' && !data.suggest) {
    kind = pickKind();
  }
  ok(get(pathFor(kind, data), { tags: { name: kind } }), kind);
}

