#!/usr/bin/env python3
"""前段(Cloudflare)キャッシュのヒット率モデル — 到着率 R でオリジンに残るリクエスト/秒を計算する(docs/91 §2-9-1)。


モデル: アドレス一つがデータセンター一つに毎秒 λ で来ると(ポアソン)、外れた要求が TTL 秒のあいだコピーを置く — その間に来る λ·TTL 個が
当たる。だからそのアドレスのヒット率 = λT / (1 + λT)。種類(edge-plan.js CLASSES)ごとにアドレス数と分布が違う:
    single(ホーム · バナー · カテゴリー一覧) — アドレス 1、per_category(検索 1 · 2 ページ) — カテゴリー数だけ均等に、
    deep(検索 3 ~ D ページ) — カテゴリー × (D − 2) に均等に、
    zipf(人気商品) — 上位 K 個に Zipf(s)、uniform(ロングテールの詳細) — 商品 N 個に均等に。
データセンター P か所に均等に分かれると λ も P で割られる。stale-while-revalidate は入れない(保守的に)。

使い方:
  python3 ops/tools/edge-cache-model.py                                   # 既定の仮定で 5,000 リクエスト/秒
  python3 ops/tools/edge-cache-model.py --measured edge-cache-summary.json # 測った値とモデルを比べた後、同じ前提で 5,000
  python3 ops/tools/edge-cache-model.py --rate 5000 --pops 1,3,6 --zipf 0.8,1.2 --products 2000000 --uncacheable 0.1
"""
import argparse
import json
import sys

# edge-plan.js DEFAULT_MIX と同じ文字 — ガード EdgeCacheToolTest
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
            raise SystemExit(f"不明な種類 '{name}'")
        mix[name] = float(w)
    total = sum(mix.values())
    if total <= 0:
        raise SystemExit('比重の合計が 0')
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
    """種類一つのヒット率(要求で加重) — class_rate はその種類全体のリクエスト/秒。"""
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
    """→ (全体のヒット率, オリジンのリクエスト/秒, 種類別のヒット率)。uncacheable はキャッシュ外の要求(ログイン · カート · 注文 …)の割合。"""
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
    """測った値(データセンター一つ) vs モデル(P=1) — 種類 · 到着率ごとに。差が大きければ仮定(分布 · TTL)を直す。"""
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
    ap.add_argument('--measured', help='edge-cache.js の edge-cache-summary.json')
    ap.add_argument('--rate', type=float, default=5000.0, help='全体のリクエスト/秒(既定 5000 — docs/91 §2-5 段階 3 の目標)')
    ap.add_argument('--mix', default=None, help=f'種類別の比重(既定 {DEFAULT_MIX})')
    ap.add_argument('--ttl', type=float, default=None, help='s-maxage 秒(既定 30 — EdgeCacheHeaders)')
    ap.add_argument('--pops', default='1,3,6', help='客が分かれるデータセンター数(カンマ区切り)')
    ap.add_argument('--zipf', default=None, help='人気の偏り s(カンマ区切り、既定 0.8,1.0,1.2)')
    ap.add_argument('--categories', type=int, default=None, help='カテゴリ数(既定 20)')
    ap.add_argument('--deep-pages', type=int, default=None, help='検索の深いページの終わり D(3 ~ D ページ、既定 50)')
    ap.add_argument('--hot', type=int, default=None, help='人気商品数 K(既定 200)')
    ap.add_argument('--products', type=int, default=None, help='ロングテール商品数(既定 2000000 — 本番のデモデータ)')
    ap.add_argument('--uncacheable', type=float, default=0.10, help='キャッシュ外リクエストの割合(ログイン · カート · 注文 · 在庫 · SSE、既定 0.10)')
    ap.add_argument('--ceiling', type=float, default=174.6, help='オリジンの天井 リクエスト/秒(既定 174.6 — 本番、docs/91 §4-1)')
    a = ap.parse_args(argv)

    summary = None
    if a.measured:
        with open(a.measured, encoding='utf-8') as f:
            summary = json.load(f)
        print('実測値(データセンター 1 か所) vs モデル(P=1)')
        print(f"{'到着率':>6}  {'種類':<12} {'要求':>6} {'実測ヒット率':>9} {'モデル':>7}")
        for rate, cls, n, got, want in compare_measured(summary):
            print(f'{rate:>6}  {cls:<12} {n:>6} {got * 100:>8.1f}% {want * 100:>6.1f}%')
        print()

    # 5,000 の比重は --mix か既定値 — 測った回の比重は使わない(PRODUCTS なしで測るとロングテールが 0 で良すぎる値になる)
    mix = parse_mix(a.mix or DEFAULT_MIX)
    ttl = a.ttl if a.ttl is not None else (summary['ttlSeconds'] if summary else 30.0)
    categories = a.categories if a.categories is not None else (summary['categories'] if summary else 20)
    hot = a.hot if a.hot is not None else (summary['hot'] if summary else 200)
    products = a.products if a.products is not None else ((summary or {}).get('products') or 2000000)
    deep = a.deep_pages if a.deep_pages is not None else ((summary or {}).get('deepPages') or 50)
    zipfs = floats(a.zipf) if a.zipf else ([summary['zipf']] if summary else [0.8, 1.0, 1.2])
    print(f'到着率 {a.rate:g} · TTL {ttl:g}秒 · カテゴリ {categories} · 人気商品 {hot} · ロングテール {products:,} · キャッシュ外 {a.uncacheable:.0%}'
          f' · 深いページ 3 ~ {deep} · オリジンの天井 {a.ceiling:g}')
    print(f"{'データセンター':>8} {'Zipf':>5} {'ヒット率':>7} {'オリジン要求/秒':>11} {'天井倍率':>8}   種類別ヒット率")
    worst = 0.0
    for pops in [int(p) for p in floats(a.pops)]:
        for s in zipfs:
            total_hit, origin, by_class = predict(a.rate, mix, ttl, pops, categories, hot, s, products, a.uncacheable, deep)
            worst = max(worst, origin)
            detail = ' · '.join(f'{k} {v * 100:.0f}%' for k, v in by_class.items())
            print(f'{pops:>8} {s:>5.2f} {total_hit * 100:>6.1f}% {origin:>11.0f} {origin / a.ceiling:>8.1f}×   {detail}')
    print()
    verdict = 'オリジンの天井内' if worst <= a.ceiling else f'オリジンが最悪 {worst / a.ceiling:.1f}倍不足'
    print(f'判定: {verdict} — オリジン側(docs/89 段階 1 · 2)の規模はこのオリジン要求/秒で決める')
    return 0 if worst <= a.ceiling else 3


if __name__ == '__main__':
    sys.exit(main())
