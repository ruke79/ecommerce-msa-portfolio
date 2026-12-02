// 急増シナリオ — 閲覧を短く集中させ、HPA(k8s/70、最小 2 · 最大 3)が増える間にエラーが出るかを見る。実行: ./ops/53-load-k6.sh spike (docs/83 §2).
//
// 見るもの: 新しい Pod が Ready になる前(readiness)にトラフィックを受けないか、コネクションプールの合計が DB の上限を超えないか(docs/19 §3 —
// 以前はスケールアウトした瞬間に Pod が DB 接続を得られず起動に失敗した)。同じ時間に `kubectl -n ecommerce get hpa -w`。
import { browse, setup as browseSetup } from './browse.js';
import { rate, stages, errorThresholds } from './lib.js';

const PEAK = rate(200);
const BASE = Math.max(1, Math.round(PEAK / 10));

export const options = {
  scenarios: {
    spike: {
      executor: 'ramping-arrival-rate',
      startRate: BASE,
      timeUnit: '1s',
      preAllocatedVUs: Math.max(20, PEAK),
      maxVUs: Math.max(100, PEAK * 4),
      stages: stages([
        { duration: '2m', target: BASE },     // 平常
        { duration: '20s', target: PEAK },    // 集中
        { duration: '3m', target: PEAK },     // HPA が追いつく間
        { duration: '20s', target: BASE },    // 引き
        { duration: '3m', target: BASE },     // 縮小する間(scale-in の安定化ウィンドウ)
      ]),
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.02'],
    'http_req_duration{name:product}': ['p(99)<3000'],
    checks: ['rate>0.98'],
    not_json: ['count<1'],
    ...errorThresholds(['home', 'banners', 'search', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold']),
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export const setup = browseSetup;
export default browse;
