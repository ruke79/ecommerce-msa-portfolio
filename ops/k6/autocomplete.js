// 자동완성 — 두 엔진(Trie · ES)의 지연을 같은 접두사 · 같은 도착률로(docs/105 §14-4 ② · §15-5).
// 실행(실습): ENGINE=trie RATE=15 DURATION=3m k6 run ops/k6/autocomplete.js — A-B-A-B 로 번갈아(docs/92 §4-1).
//   · engine= 지정이라 응답은 no-store(앞단 캐시 밖) — 서비스 파드 캐시(30초)는 그대로 탄다: 손님이 겪는 모양.
//     엔진만의 시간은 서버 지표 autocomplete_suggest_seconds{engine}(파드 캐시 적중은 빼고 잰다)로 본다.
//   · 도착률은 게이트웨이 기본 유입 제한(IP 마다 초당 20) 아래 — 넘기면 429 를 재게 된다.
//   · 접두사는 ops/k6/autocomplete-prefixes.txt(사전 상위 400 검색어의 1 ~ 4글자, 고정).
//   · 인증서 검증은 끄지 않는다 — 데모 CA 를 믿게 SSL_CERT_FILE=~/.ecommerce-msa/demo/certs/ca.crt(ops/53 과 같다).
// [JA] 自動補完 — 二つのエンジンの遅延を同じ接頭辞 · 同じ到着率で。engine= 指定なので no-store、Pod キャッシュはそのまま通る。
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { GATEWAY } from './lib.js';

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
    { tags: { name: 'suggest', engine: ENGINE } });
  check(r, { '200': (x) => x.status === 200 });
  if (r.status === 200) {
    const body = r.json();
    suggestions.add((body.suggestions || []).length);
    if (r.headers['X-Suggest-Engine'] !== ENGINE) wrongEngine.add(1);
  }
}
