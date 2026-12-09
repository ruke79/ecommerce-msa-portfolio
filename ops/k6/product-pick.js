// 詳細照会の商品選び — uniform(一様ランダム、以前のまま · キャッシュに最も不利) | zipf(人気の偏り、実際の店のように)。browse.js が使う。
//
// zipf: 順位 r(0 から)の重み 1/(r+1)^s で N 個すべて — 先頭 HOT_SHARE(既定 1%)は正確な累積分布(edge-plan.js の zipfCdf · zipfIndex)で、
// 残りの長い裾は積分で割合だけ求め、裾の中では一様(数百万個の分布表を VU ごとに作らない)。順位 → 商品 id は乗算の置換
// (r × A + B) mod N — 人気商品が id の前の方に集まらない(前の方は先に入れたカテゴリなので一つのカテゴリに集まる)。
import { zipfCdf, zipfIndex } from './edge-plan.js';

export const PICKS = ['uniform', 'zipf'];

export function parseProductPick(raw) {
  const v = (raw || 'uniform').trim().toLowerCase();
  if (!PICKS.includes(v)) {
    throw new Error(`PRODUCT_PICK は ${PICKS.join(' · ')} のどれか — 受け取った値: ${raw}`);
  }
  return v;
}

function gcd(a, b) {
  while (b) {
    [a, b] = [b, a % b];
  }
  return a;
}

/** N と互いに素な乗数 — 置換になるように(同じ N ならいつも同じ値 · 同じ順序)。 */
export function multiplier(n) {
  let a = 2654435761 % n || 1;
  while (gcd(a, n) !== 1) {
    a = (a + 1) % n || 1;
  }
  return a;
}

/** ∫_a^b x^-s dx — 長い裾の重み(順位 K+1 〜 N の和を連続で)。 */
function tailWeight(a, b, s) {
  return Math.abs(s - 1) < 1e-9 ? Math.log(b / a) : (Math.pow(b, 1 - s) - Math.pow(a, 1 - s)) / (1 - s);
}

/**
 * 選ぶ関数 — 呼ぶたびに商品 id(文字列、数値 id で詳細が開く)。
 * @param {{products:number, offset:number, mode:string, zipf?:number, hotShare?:number, rnd?:()=>number}} o
 */
export function productPicker(o) {
  const n = o.products;
  const offset = o.offset;
  const rnd = o.rnd || Math.random;
  if (!(n > 0)) {
    throw new Error('PRODUCTS が必要');
  }
  if (o.mode === 'uniform') {
    const pick = () => String(offset + 1 + Math.floor(rnd() * n));
    pick.describe = `uniform(商品 ${n}個 一様)`;
    return pick;
  }
  const s = o.zipf ?? 1.0;
  const share = o.hotShare ?? 0.01;
  if (!(s > 0) || !(share > 0 && share <= 1)) {
    throw new Error(`ZIPF > 0 · 0 < HOT_SHARE ≤ 1 — 受け取った値: ${s} · ${share}`);
  }
  const k = Math.max(1, Math.min(n, Math.round(n * share)));
  const cdf = zipfCdf(k, s);
  let hot = 0;
  for (let i = 1; i <= k; i++) {
    hot += 1 / Math.pow(i, s);
  }
  const tail = k < n ? tailWeight(k + 0.5, n + 0.5, s) : 0;
  const hotMass = hot / (hot + tail);
  const a = multiplier(n);
  const b = Math.floor(n / 3);
  const toId = (rank) => String(offset + 1 + ((rank * a + b) % n));
  const pick = () => {
    const rank = rnd() < hotMass ? zipfIndex(cdf, rnd) : k + Math.floor(rnd() * (n - k));
    return toId(rank);
  };
  pick.hotMass = hotMass;
  pick.hotCount = k;
  pick.rankToId = toId;
  pick.describe = `zipf(s=${s} · 人気上位 ${k}個(${(share * 100).toFixed(2)}%)が照会の ${(hotMass * 100).toFixed(1)}%)`;
  return pick;
}
