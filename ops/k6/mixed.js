// 書き込みが混ざる閲覧 — browse をそのまま回しつつ、ログインしたデモユーザーが毎秒 REVIEW_RATE 回レビューを書く。実行: ./ops/53-load-k6.sh mixed (docs/83 §2.2)。
//
// なぜレビューか: レビューを書いたり直したりするたびに user-service がその商品の平均星評価を catalog に送り(ReviewService.publishRating →
// PUT /api/product/rating)、catalog の ProductService.updateRating は search_cache とフィルターメニューのキャッシュ(colors · sizes · details ·
// brands)を**丸ごと**空にしていた(@CacheEvict allEntries) — 2026-10-19 レビュー毎秒 1 件で失敗 79.90%、その商品のキャッシュだけ直すよう改めた後は 0.02%
// (docs/83 §5)。読むだけの browse はこの経路を一度も通らない — mixed はそれが再び広がらないかを見る。
//
// デモアカウントは受け取った商品がないのでレビューが 403(受け取った商品だけ — review.require-purchase)だ。計測する間だけその確認を切る:
// ホストで ./ops/53-load-k6.sh reviews open → 終わったら reviews default。開始時にレビューを一つ書いてみて 403 なら止まる。
// 同じ人が同じ商品にもう一度書くと修正になる(レビューは人 · 商品ごとに一つ) — そのときも星評価を送り直す。本文は 'k6 ' で始まる(下の review の文字列)。
//
// ログインは order と同じ(setup でレビュー VU の数だけ、ゆっくり)。VU 番号は browse VU と通しで振られ、二つのレビュー VU が同じアカウントを選ぶことが
// ある — 問題は 13 分後のトークン更新だけなので(リフレッシュトークンがローテーションする)、更新に失敗したらそのアカウントでログインし直す。
import http from 'k6/http';
import { fail } from 'k6';
import exec from 'k6/execution';
import { loginSetupTimeout, GATEWAY, ok, authHeaders, login, loginSessions, refresh, errorThresholds, pick, demoEmail } from './lib.js';
import { browse, setup as browseSetup, options as browseOptions, coldProductId, PRODUCTS } from './browse.js';
import { totalSeconds } from './durations.js';

const USERS = Number(__ENV.USERS || 100);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
export const REVIEW_RATE = Number(__ENV.REVIEW_RATE || 1);
const REVIEW_VUS = Math.max(1, Math.min(USERS, Math.ceil(REVIEW_RATE * 5)));
const BROWSE_NAMES = ['home', 'banners', 'search', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold'];

const browseScenario = browseOptions.scenarios.browse;

export const options = {
  setupTimeout: loginSetupTimeout(USERS),
  scenarios: {
    browse: Object.assign({}, browseScenario, { exec: 'browse' }),
    reviews: {
      executor: 'constant-arrival-rate',
      exec: 'review',
      rate: REVIEW_RATE,
      timeUnit: '1s',
      duration: `${totalSeconds(browseScenario.stages)}s`,
      preAllocatedVUs: REVIEW_VUS,
      maxVUs: REVIEW_VUS,
    },
  },
  thresholds: Object.assign({}, browseOptions.thresholds, {
    'http_req_duration{name:review_add}': ['p(95)<3000'],
    not_json: ['count<1'],
  }, errorThresholds([...BROWSE_NAMES, 'review_add', 'signin', 'token_refresh'])),
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (!(REVIEW_RATE > 0)) {
    fail(`REVIEW_RATE は正の数 — ${__ENV.REVIEW_RATE}`);
  }
  if (USERS < REVIEW_VUS) {
    fail(`USERS(${USERS}) がレビュー VU(${REVIEW_VUS}) より少ない — アカウント 1 つは VU 1 つ`);
  }
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD がない — ops/53 が PASSWORD_FILE から渡す');
  }
  const data = browseSetup();
  const sessions = loginSessions(password, REVIEW_VUS, ID_OFFSET);
  // 開始前の確認 — レビューを書けるか(受け取った商品だけの確認が有効なら 403)
  const probe = writeReview(sessions[0], reviewTarget(data));
  if (probe.status === 403) {
    fail('レビューが 403 だ(受け取った商品のみ) — ホストで ./ops/53-load-k6.sh reviews open の後に再度(終わったら reviews default)');
  }
  if (probe.status !== 200) {
    fail(`レビュー書き込みの確認が ${probe.status} — ${String(probe.body).slice(0, 200)}`);
  }
  return Object.assign({}, data, { sessions });
}

export { browse };

/** レビューを書く商品 — データ規模モードなら ops/44 の範囲のランダムな商品、そうでなければホームの商品。 */
function reviewTarget(data) {
  return PRODUCTS > 0 ? coldProductId() : String(pick(data.products).id);
}

/** 画面と同じ形(Review.jsx) — multipart、パート 'review' は JSON。サイズのない商品のようにサイズ · 着用感は空にする。 */
function writeReview(session, productId) {
  const body = {
    review: `k6 리뷰 ${Date.now()}`,
    rating: 0.5 * (1 + Math.floor(Math.random() * 10)),
    size: '',
    fit: '',
    style: { color: 'k6', image: '' },
  };
  const headers = Object.assign({}, authHeaders(session.access));
  delete headers['Content-Type'];   // k6 が multipart の境界を付ける
  const res = http.post(`${GATEWAY}/user-service/api/review/add/${encodeURIComponent(productId)}`,
    { review: http.file(JSON.stringify(body), 'review.json', 'application/json') },
    { headers, tags: { name: 'review_add' } });
  ok(res, 'review_add');
  return res;
}

let session = null;

let account = 0;

/** レビュー VU ごとのセッション — setup のセッション 1 つから始めて 13 分経ったら更新し、更新に失敗したら(他の VU が先にローテーションした)ログインし直す。 */
function mySession(data) {
  if (!session) {
    account = (exec.vu.idInTest - 1) % data.sessions.length;
    session = Object.assign({}, data.sessions[account]);
  }
  if (Date.now() - session.at > 13 * 60 * 1000 && !refresh(session)) {
    const again = login(demoEmail(ID_OFFSET + account), __ENV.DEMO_PASSWORD);
    if (again.error) {
      fail(`再ログイン失敗 ${demoEmail(ID_OFFSET + account)}: ${again.error}`);
    }
    session = again;
  }
  return session;
}

export function review(data) {
  writeReview(mySession(data), reviewTarget(data));
}

export default browse;
