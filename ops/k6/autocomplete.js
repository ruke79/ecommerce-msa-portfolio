// オートコンプリート — 二つのエンジン(Trie · ES)の遅延を同じ接頭辞 · 同じ到着率で測る(docs/105 §14-4 ② · §15-5)。
// 実行(実習): ENGINE=trie RATE=15 DURATION=3m k6 run ops/k6/autocomplete.js — A-B-A-B で交互に(docs/92 §4-1)。
//   · engine= 指定なので応答は no-store(前段キャッシュの外) — サービスポッドのキャッシュ(30 秒)はそのまま効く: 客が体験する形。
//     エンジンだけの時間はサーバー指標 autocomplete_suggest_seconds{engine}(ポッドキャッシュのヒットは除いて測る)で見る。
//   · 到着率はゲートウェイ既定の流入制限(IP ごとに毎秒 20)を下回る — 超えると 429 を測ることになる。
//   · 接頭辞は ops/k6/autocomplete-prefixes.txt(辞書上位 400 検索語の 1 ~ 4 文字、固定)。
//   · 証明書検証は切らない — デモ CA を信頼させるため SSL_CERT_FILE=~/.ecommerce-msa/demo/certs/ca.crt(ops/53 と同じ)。
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { GATEWAY, baseHeaders } from './lib.js';

const ENGINE = __ENV.ENGINE || 'trie';
const RATE = Number(__ENV.RATE || 15);
const DURATION = __ENV.DURATION || '3m';
const PREFIXES = open('./autocomplete-prefixes.txt').split('\n').filter((l) => l && !l.startsWith('#'));

export const suggestions = new Trend('autocomplete_suggestions');
export const wrongEngine = new Counter('autocomplete_wrong_engine');

export const options = {
  scenarios: {
    suggest: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(5, RATE),
      maxVUs: RATE * 4,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const q = PREFIXES[Math.floor(Math.random() * PREFIXES.length)];
  const r = http.get(`${GATEWAY}/autocomplete-service/api/suggest?q=${encodeURIComponent(q)}&limit=8&engine=${ENGINE}`,
    { headers: baseHeaders(), tags: { name: 'suggest', engine: ENGINE } });
  check(r, { '200': (x) => x.status === 200 });
  if (r.status === 200) {
    const body = r.json();
    suggestions.add((body.suggestions || []).length);
    if (r.headers['X-Suggest-Engine'] !== ENGINE) wrongEngine.add(1);
  }
}
