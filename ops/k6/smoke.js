// 点検 — 閲覧 1 回 · 注文 1 回(デモアカウント 1 つ)。本測定の前に経路 · アカウント · データ · 証明書が正しいかを見る。実行: ./ops/53-load-k6.sh smoke
//
// 1 つでも失敗すれば終了コードは 0 でない(閾値 checks == 100%)。測定結果としては使わない。
import { browse } from './browse.js';
import { order, setup as orderSetup } from './order.js';

export const options = {
  setupTimeout: '120s',
  scenarios: {
    browse_once: { executor: 'per-vu-iterations', vus: 1, iterations: 1, exec: 'browseOnce' },
    order_once: { executor: 'per-vu-iterations', vus: 1, iterations: 1, exec: 'orderOnce', startTime: '2s' },
  },
  thresholds: {
    checks: ['rate==1'],
    not_json: ['count<1'],
    rate_limited: ['count<1'],
  },
};

// order の setup がホーム(商品 · カテゴリ)とログインを一緒に準備する — USERS は ops/53 が smoke で 1 として渡す
export const setup = orderSetup;

export function browseOnce(data) {
  browse(data);
}

export function orderOnce(data) {
  order(data);
}
