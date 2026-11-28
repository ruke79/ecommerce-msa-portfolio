// browse 의 요청 비중(BROWSE_MIX) — k6 모듈을 쓰지 않는 순수 함수(LoadK6ScriptTest 가 node 로 돌린다). docs/91 §4-1-2.
// [JA] browse のリクエスト比重(BROWSE_MIX) — k6 モジュールを使わない純粋関数。
//
// 기본 browse 는 반복 한 번 = 홈 → 배너 → 목록 1 · 2쪽 → 상세(요청 약 5개)다. 앞단(Cloudflare) 캐시를 켠 뒤 원본에 오는 것은
// 그 모양이 아니다 — 홈 · 배너 · 첫 쪽 · 인기 상품은 앞단이 거의 다 받고, 원본에는 긴 꼬리 상세 · 깊은 쪽만 남는다(docs/91 §2-9-1,
// 2026-11-27 실측 · 모델). BROWSE_MIX 를 주면 반복 한 번 = 비중대로 고른 요청 **하나**가 되어, 원본이 실제로 받을 모양으로 천장을 잰다.
// ⚠️ 그래서 도착률(RATE · CEILING_RATES)의 뜻이 '반복/초(≈ 요청 5개)' 에서 '요청/초' 로 바뀐다 — 계단을 그만큼 크게 준다.
// [JA] BROWSE_MIX を与えると 1 反復 = 比重で選んだリクエスト 1 つ。前段キャッシュの後にオリジンへ残る形で天井を測る。到着率の意味が「リクエスト/秒」になる。

/** 고를 수 있는 종류 — browse.js 의 요청 이름과 같다. [JA] 選べる種類 — browse.js の要求名と同じ。 */
export const BROWSE_KINDS = ['home', 'banners', 'search', 'search2', 'search_deep', 'name_search', 'filter_search', 'product', 'product_cold'];

/** 데이터 규모 모드(PRODUCTS)가 있어야 하는 종류 — 범위 전체에서 고르거나 넓은 조합을 만든다. [JA] データ規模モード(PRODUCTS)が必要な種類 — 範囲全体から選ぶか広い組み合わせを作る。 */
export const NEEDS_SCALE = ['search_deep', 'filter_search', 'product_cold'];

/**
 * 미리 정한 비중 — `origin`: 앞단 캐시 뒤 원본에 남는 catalog 요청(docs/91 §2-9-1 의 모델, 5,000 요청/초 · 데이터센터 3곳 · 캐시 밖 10%):
 * 긴 꼬리 상세 ≈ 449 · 깊은 쪽 ≈ 79 · 인기 상품 ≈ 19 · 목록 1 · 2쪽 ≈ 4 요청/초(합 ≈ 551) → 81 : 14 : 3 : 1 : 1.
 * 캐시 밖 요청(로그인 · 장바구니 · 주문)은 browse 밖이라 넣지 않는다. 모델과 2%p 안인지 시험 EdgeCacheToolTest 가 본다.
 * 🐛 2026-11-27 첫 판은 54 : 44 : 2 — 깊은 쪽을 ≈ 370 으로 잘못 셌다(실제 ≈ 79). 그 판으로 잰 실습 천장은 깊은 쪽이 3배 많은 값이다(docs/91 §4-1-2).
 * [JA] 前段キャッシュの後にオリジンへ残る catalog のリクエスト(モデル、5,000 リクエスト/秒 · データセンター 3 か所)。最初の版は深いページを過大に数えていた。
 */
export const PRESETS = {
  origin: 'product_cold:81,search_deep:14,product:3,search:1,search2:1',
};

/** 'k:w,…' 또는 미리 정한 이름 → { kind: 비중 } (합으로 나누지 않는다). 비면 null(예전 browse). [JA] 'k:w,…' または決まった名前 → { kind: 比重 }(合計で割らない)。空なら null(以前の browse)。 */
export function parseBrowseMix(text, scale) {
  const raw = String(text || '').trim();
  if (!raw) {
    return null;
  }
  const spec = PRESETS[raw] || raw;
  const mix = {};
  for (const part of spec.split(',').map((s) => s.trim()).filter(Boolean)) {
    const [kind, w] = part.split(':');
    if (!BROWSE_KINDS.includes(kind)) {
      throw new Error(`BROWSE_MIX 의 모르는 종류 '${kind}' — ${BROWSE_KINDS.join(' · ')} 또는 ${Object.keys(PRESETS).join(' · ')}`);
    }
    const weight = Number(w);
    if (!Number.isFinite(weight) || weight < 0) {
      throw new Error(`BROWSE_MIX 의 비중은 0 이상의 수 — '${part}'`);
    }
    mix[kind] = weight;
  }
  const total = Object.values(mix).reduce((a, b) => a + b, 0);
  if (total <= 0) {
    throw new Error('BROWSE_MIX 의 비중 합이 0 이다');
  }
  const scaleOnly = Object.keys(mix).filter((k) => mix[k] > 0 && NEEDS_SCALE.includes(k));
  if (scaleOnly.length && !scale) {
    throw new Error(`BROWSE_MIX 의 ${scaleOnly.join(' · ')} 는 데이터 규모 모드에서만 — PRODUCTS 를 함께 준다(docs/83 §2.1)`);
  }
  return mix;
}

/** 비중대로 종류 하나. [JA] 比重どおりに種類を一つ。 */
export function pickKind(mix, rnd = Math.random) {
  const entries = Object.entries(mix).filter(([, w]) => w > 0);
  const total = entries.reduce((a, [, w]) => a + w, 0);
  let x = rnd() * total;
  for (const [kind, w] of entries) {
    x -= w;
    if (x < 0) {
      return kind;
    }
  }
  return entries[entries.length - 1][0];
}
