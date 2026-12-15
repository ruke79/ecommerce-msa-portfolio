// キャッシュの圧力でセッションが追い出されるか — docs/120 C1-0 の実習再現。実行: ./ops/53-load-k6.sh evict (実習クラスタだけ、ops/76 repro prepare の後)。
//
// ① setup: デモアカウント USERS 人がログインする — リフレッシュセッション(Redis、寿命あり)が USERS 個できる。
// ② browse: データ規模モードの閲覧(SPREAD=1 推奨)で search_cache · products · フィルタメニューのキャッシュを膨らませる — キャッシュ層がオフなら共用 Redis、
//    オンなら(CACHE_REDIS_SHARDS)キャッシュシャードに溜まる。共用 Redis の上限は ops/76 repro prepare が下げておく(volatile-lru そのまま)。
// ③ teardown: セッションごとに更新を一回 — 200 = 残る、400 = 追い出し(その客はログアウト、RefreshTokenController)。429 は少し休んで再試行。
// 判定: キャッシュ層オフの形で session_lost > 0(再現)、オンの形で 0。閾値は lost 0 — オフの形では 99 で終わるのが「再現成功」。
import { sleep, fail } from 'k6';
import { Counter } from 'k6/metrics';
import { loginSetupTimeout, loginSessions, refresh, errorThresholds } from './lib.js';
import { browse, setup as browseSetup, options as browseOptions, PRODUCTS } from './browse.js';

const USERS = Number(__ENV.USERS || 100);
const ID_OFFSET = Number(__ENV.ID_OFFSET || 0);
const BROWSE_NAMES = ['home', 'banners', 'search', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold'];

const kept = new Counter('session_kept');
const lost = new Counter('session_lost');
const unknown = new Counter('session_unknown');

export const options = {
  setupTimeout: loginSetupTimeout(USERS),
  teardownTimeout: `${Math.ceil(USERS * 0.5) + 60}s`,
  scenarios: { browse: Object.assign({}, browseOptions.scenarios.browse, { exec: 'browse' }) },
  thresholds: Object.assign({}, errorThresholds([...BROWSE_NAMES, 'signin', 'token_refresh']), {
    session_lost: ['count<1'],
    session_unknown: ['count<1'],
  }),
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (!(PRODUCTS > 0)) {
    fail('evict はデータ規模モードで — PRODUCTS(と SPREAD=1)を与える。ホームの商品だけ読むとキャッシュが膨らまない(docs/120 §8-1)');
  }
  const password = __ENV.DEMO_PASSWORD;
  if (!password) {
    fail('DEMO_PASSWORD がない — ops/53 が PASSWORD_FILE から渡す');
  }
  const sessions = loginSessions(password, USERS, ID_OFFSET);
  console.log(`セッション ${sessions.length} 個ログイン — これから閲覧でキャッシュを膨らませる`);
  return Object.assign({}, browseSetup(), { sessions });
}

export { browse };

/** セッションを一つ更新してみる — 200 残る · 400/401 追い出し · 429 は休んで再試行(三回まで) · それ以外は不明。 */
export function checkSession(session) {
  for (let tries = 0; tries < 4; tries++) {
    if (refresh(session)) {
      return 'kept';
    }
    if (session.lastStatus === 400 || session.lastStatus === 401) {
      return 'lost';
    }
    if (session.lastStatus !== 429) {
      break;
    }
    sleep(2);
  }
  return 'unknown';
}

export function teardown(data) {
  const n = { kept: 0, lost: 0, unknown: 0 };
  for (const s of data.sessions) {
    const r = checkSession(s);
    n[r] += 1;
    (r === 'kept' ? kept : r === 'lost' ? lost : unknown).add(1);
    sleep(0.1);
  }
  console.log(`セッション確認 — 残る ${n.kept} · 追い出し ${n.lost} · 不明 ${n.unknown} (全 ${data.sessions.length})`
    + ' — 共用 Redis の追い出し数は ./ops/76-cache-shards.sh repro report');
}

export default browse;
