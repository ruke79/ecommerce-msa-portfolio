#!/usr/bin/env python3
"""앞단(Cloudflare) 캐시 적중률 모델 — 도착률 R 에서 원본에 남는 요청/초를 계산한다(docs/91 §2-9-1).

[JA] 前段キャッシュのヒット率モデル — 到着率 R でオリジンに残るリクエスト/秒を計算する。

모델: 주소 하나가 데이터센터 하나에 초당 λ 로 오면(포아송), 빗나간 요청이 TTL 초 동안 사본을 둔다 — 그 사이 오는 λ·TTL 개가
맞는다. 그래서 그 주소의 적중률 = λT / (1 + λT). 종류(edge-plan.js CLASSES)마다 주소 수와 분포가 다르다:
  single(홈 · 배너 · 카테고리 목록) — 주소 1, per_category(검색 1 · 2쪽) — 카테고리 수만큼 고르게,
  deep(검색 3 ~ D쪽) — 카테고리 × (D − 2) 에 고르게,
  zipf(인기 상품) — 상위 K 개에 Zipf(s), uniform(긴 꼬리 상세) — 상품 N 개에 고르게.
데이터센터 P 곳에 고르게 나뉘면 λ 도 P 로 나뉜다. stale-while-revalidate 는 넣지 않는다(보수적으로).

쓰임:
  python3 ops/tools/edge-cache-model.py                                   # 기본 가정으로 5,000 요청/초
  python3 ops/tools/edge-cache-model.py --measured edge-cache-summary.json # 잰 값과 모델을 견준 뒤 같은 우주로 5,000
  python3 ops/tools/edge-cache-model.py --rate 5000 --pops 1,3,6 --zipf 0.8,1.2 --products 2000000 --uncacheable 0.1
"""
import argparse
import json
import sys

# edge-plan.js DEFAULT_MIX 와 같은 글자 — 가드 EdgeCacheToolTest
# [JA] edge-plan.js DEFAULT_MIX と同じ文字 — ガード EdgeCacheToolTest
DEFAULT_MIX = 'home:20,banners:10,categories:5,search:15,search2:10,search_deep:10,product_hot:20,product_tail:10'
CLASSES = {
    'home': 'single', 'banners': 'single', 'categories': 'single',
    'search': 'per_category', 'search2': 'per_category', 'search_deep': 'deep',
    'product_hot': 'zipf', 'product_tail': 'uniform',
}
EDGE = ('hit', 'stale', 'updating')


def parse_mix(text):
    mix = {}
    for part in [p.strip() for p in text.split(',') if p.strip()]:
        name, w = part.split(':')
        if name not in CLASSES:
            raise SystemExit(f"모르는 종류 '{name}'")
        mix[name] = float(w)
    total = sum(mix.values())
    if total <= 0:
        raise SystemExit('비중 합이 0')
    return {k: v / total for k, v in mix.items()}


def floats(text):
    return [float(x) for x in str(text).split(',') if x.strip()]


def hit(lam, ttl):
    x = lam * ttl
    return x / (1.0 + x)


def zipf_probs(k, s):
    w = [1.0 / (i + 1) ** s for i in range(k)]
    t = sum(w)
    return [x / t for x in w]


def class_hit(kind, class_rate, ttl, pops, categories, hot, zipf, products, deep_pages=50):
    """종류 하나의 적중률(요청 가중) — class_rate 는 그 종류 전체의 요청/초."""
    per_pop = class_rate / pops
    if kind == 'single':
        return hit(per_pop, ttl)
    if kind == 'per_category':
        return hit(per_pop / max(1, categories), ttl)
    if kind == 'deep':
        return hit(per_pop / (max(1, categories) * max(1, deep_pages - 2)), ttl)
    if kind == 'zipf':
        if hot <= 0:
            return 0.0
        return sum(p * hit(per_pop * p, ttl) for p in zipf_probs(hot, zipf))
    if products <= 0:
        return 0.0
    return hit(per_pop / products, ttl)


def predict(rate, mix, ttl, pops, categories, hot, zipf, products, uncacheable, deep_pages=50):
    """→ (전체 적중률, 원본 요청/초, 종류별 적중률). uncacheable 은 캐시 밖 요청(로그인 · 장바구니 · 주문 …)의 몫."""
    cacheable = rate * (1.0 - uncacheable)
    by_class = {}
    served = 0.0
    for cls, w in mix.items():
        if w <= 0:
            continue
        h = class_hit(CLASSES[cls], cacheable * w, ttl, pops, categories, hot, zipf, products, deep_pages)
        by_class[cls] = h
        served += cacheable * w * h
    return served / rate, rate - served, by_class


def compare_measured(summary):
    """잰 값(한 데이터센터) vs 모델(P=1) — 종류 · 도착률마다. 차이가 크면 가정(분포 · TTL)을 고친다."""
    mix = parse_mix(','.join(f'{k}:{v}' for k, v in summary['mix'].items()))
    rows = []
    for rate_text, classes in sorted(summary['counts'].items(), key=lambda kv: int(kv[0])):
        total_all = sum(sum(c.values()) for c in classes.values())
        dur = max(1, summary['holdSeconds'] - summary['warmSeconds'])
        measured_rate = total_all / dur
        for cls in sorted(classes):
            c = classes[cls]
            n = sum(c.values())
            got = sum(c.get(s, 0) for s in EDGE) / n if n else 0.0
            want = class_hit(CLASSES[cls], measured_rate * mix.get(cls, 0), summary['ttlSeconds'], 1,
                             summary['categories'], summary['hot'], summary['zipf'], summary['products'],
                             summary.get('deepPages', 50))
            rows.append((int(rate_text), cls, n, got, want))
    return rows


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--measured', help='edge-cache.js 의 edge-cache-summary.json')
    ap.add_argument('--rate', type=float, default=5000.0, help='전체 요청/초(기본 5000 — docs/91 §2-5 단계 3 목표)')
    ap.add_argument('--mix', default=None, help=f'종류별 비중(기본 {DEFAULT_MIX})')
    ap.add_argument('--ttl', type=float, default=None, help='s-maxage 초(기본 30 — EdgeCacheHeaders)')
    ap.add_argument('--pops', default='1,3,6', help='손님이 나뉘는 데이터센터 수(쉼표)')
    ap.add_argument('--zipf', default=None, help='인기 쏠림 s(쉼표, 기본 0.8,1.0,1.2)')
    ap.add_argument('--categories', type=int, default=None, help='카테고리 수(기본 20)')
    ap.add_argument('--deep-pages', type=int, default=None, help='검색 깊은 쪽의 끝 D(3 ~ D쪽, 기본 50)')
    ap.add_argument('--hot', type=int, default=None, help='인기 상품 수 K(기본 200)')
    ap.add_argument('--products', type=int, default=None, help='긴 꼬리 상품 수(기본 2000000 — 운영 데모 데이터)')
    ap.add_argument('--uncacheable', type=float, default=0.10, help='캐시 밖 요청의 몫(로그인 · 장바구니 · 주문 · 재고 · SSE, 기본 0.10)')
    ap.add_argument('--ceiling', type=float, default=174.6, help='원본 천장 요청/초(기본 174.6 — 운영, docs/91 §4-1)')
    a = ap.parse_args(argv)

    summary = None
    if a.measured:
        with open(a.measured, encoding='utf-8') as f:
            summary = json.load(f)
        print('잰 값(데이터센터 한 곳) vs 모델(P=1)')
        print(f"{'도착률':>6}  {'종류':<12} {'요청':>6} {'잰 적중률':>9} {'모델':>7}")
        for rate, cls, n, got, want in compare_measured(summary):
            print(f'{rate:>6}  {cls:<12} {n:>6} {got * 100:>8.1f}% {want * 100:>6.1f}%')
        print()

    # 5,000 의 비중은 --mix 나 기본값 — 잰 회차의 비중은 쓰지 않는다(PRODUCTS 없이 재면 긴 꼬리가 0 이라 너무 좋게 나온다)
    # [JA] 5,000 の比重は --mix か既定値 — 測った回の比重は使わない(PRODUCTS なしで測るとロングテールが 0 で良すぎる値になる)
    mix = parse_mix(a.mix or DEFAULT_MIX)
    ttl = a.ttl if a.ttl is not None else (summary['ttlSeconds'] if summary else 30.0)
    categories = a.categories if a.categories is not None else (summary['categories'] if summary else 20)
    hot = a.hot if a.hot is not None else (summary['hot'] if summary else 200)
    products = a.products if a.products is not None else ((summary or {}).get('products') or 2000000)
    deep = a.deep_pages if a.deep_pages is not None else ((summary or {}).get('deepPages') or 50)
    zipfs = floats(a.zipf) if a.zipf else ([summary['zipf']] if summary else [0.8, 1.0, 1.2])
    print(f'도착률 {a.rate:g} · TTL {ttl:g}초 · 카테고리 {categories} · 인기 상품 {hot} · 긴 꼬리 {products:,} · 캐시 밖 {a.uncacheable:.0%}'
          f' · 깊은 쪽 3 ~ {deep} · 원본 천장 {a.ceiling:g}')
    print(f"{'데이터센터':>8} {'Zipf':>5} {'적중률':>7} {'원본 요청/초':>11} {'천장 배수':>8}   종류별 적중률")
    worst = 0.0
    for pops in [int(p) for p in floats(a.pops)]:
        for s in zipfs:
            total_hit, origin, by_class = predict(a.rate, mix, ttl, pops, categories, hot, s, products, a.uncacheable, deep)
            worst = max(worst, origin)
            detail = ' · '.join(f'{k} {v * 100:.0f}%' for k, v in by_class.items())
            print(f'{pops:>8} {s:>5.2f} {total_hit * 100:>6.1f}% {origin:>11.0f} {origin / a.ceiling:>8.1f}×   {detail}')
    print()
    verdict = '원본 천장 안' if worst <= a.ceiling else f'원본이 최악 {worst / a.ceiling:.1f}배 모자람'
    print(f'판정: {verdict} — 원본 쪽(docs/89 단계 1 · 2)의 크기는 이 원본 요청/초로 정한다')
    return 0 if worst <= a.ceiling else 3


if __name__ == '__main__':
    sys.exit(main())
