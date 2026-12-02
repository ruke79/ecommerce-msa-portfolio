#!/usr/bin/env python3
"""HAR で「キャッシュ外の要求の割合」を測る — 前段キャッシュモデルの --uncacheable を仮定から実測へ(docs/91 §2-9-2)。


使い方:
  1) 本番サイトをブラウザで一巡(閲覧だけ · ログインしてカートに入れ注文まで など客の流れごとに別々に) —
     開発者ツール → Network → 'Preserve log' を有効にし → 終わったら 'Save all as HAR'(Chrome) / 'Save All As HAR'(Firefox)
  2) python3 ops/tools/har-cacheable.py browse.har:7 buyer.har:3     # ファイル:比重(客の流れの比率、なければ 1)
  3) 出た値をモデルに: python3 ops/tools/edge-cache-model.py --uncacheable <値>

判定(応答ヘッダそのまま — 本番の実際の動作):
  · API リクエスト(最初のパス要素が `*-service` · `saga-projection`、サイトと同じホスト)だけを数える — モデルのリクエストはゲートウェイへ行くリクエストだ
  · 前段が受けられる = 200 · 304(ブラウザの再問い合わせに前段が答えたもの)で Cache-Control が `public` · 前段の寿命 > 0 — 寿命は `s-maxage`、なければ `max-age`(Cloudflare ルールは
    オリジンの Cache-Control に従う、docs/91 §2-9)。catalog EdgeCacheHeaders は `max-age=0, s-maxage=30` — ブラウザは毎回、前段だけ30秒
  · それ以外(no-store · POST · 4xx/5xx · ログインが必要なパス)はキャッシュ外 — オリジンへ行く
  · エラー(5xx)はキャッシュ外だが別にも数える — 客の流れの形ではなくその時のオリジンの問題だ(2026-11-28 最初の本番 HAR: 検索 503 二件)。
    エラーを除いた割合も出す — モデルに入れる値は普通そちら、エラーは専用の疑似パス(出力の「5xx」行)で別に見る
  · 長く開いた接続(SSE `text/event-stream` · SockJS/WebSocket)は別に数える — リクエスト数では一つだが接続を握り続ける(docs/91 候補 5)
  · ブラウザキャッシュから出たもの(`_fromCache` · 0 バイト 304 なしで status 0)は前段にも届いていない — 除いて数える
  · 同じホストの HTML · 静的ファイル · 画像、外部ホスト(決済 · 地図 …)は API の外なので別に数だけ

⚠️ HAR にはクッキー · トークン · 個人情報がそのまま入っている — このツールはメソッド · パス · 状態 · 応答ヘッダ四つ(Cache-Control ·
   cf-cache-status · Content-Type · Age)だけを読み、パスの数字 · 商品名はまとめて出力する。HAR ファイルはコミットしない(`.gitignore`
   の `*.har`) · 共有しない · 使ったら消す。
"""
import argparse
import json
import re
import sys
from collections import Counter
from urllib.parse import urlsplit, parse_qs

API_FIRST = re.compile(r'^/([a-z]+-service|saga-projection)(/|$)')
LONG_LIVED_PATHS = re.compile(r'/user-service/api/sse\b|/chat-service/chat/|/websocket\b|/xhr_streaming\b')


def header(entry_part, name):
    for h in entry_part.get('headers') or []:
        if str(h.get('name', '')).lower() == name:
            return str(h.get('value', ''))
    return ''


def edge_ttl(cache_control):
    """前段の寿命(秒) — s-maxage、なければ max-age(共有キャッシュは s-maxage を先に見る、RFC 9111 §5.2.2.10)。"""
    cc = cache_control or ''
    m = re.search(r's-maxage\s*=\s*(\d+)', cc, re.I) or re.search(r'(?<![-\w])max-age\s*=\s*(\d+)', cc, re.I)
    return int(m.group(1)) if m else 0


def edge_cacheable(status, cache_control):
    cc = (cache_control or '').lower()
    # 304 も前段の分 — ブラウザは max-age=0 なので毎回問い合わせ直し(If-None-Match)、Cloudflare が前段で(HIT) 304 で答える。
    # 🐛 2026-11-28 本番 HAR: 200 だけを数えて HIT 304 が「キャッシュ外」に — search · home · banners · 商品がキャッシュ外の一覧に載り、割合が 52% に膨らんだ。
    return status in (200, 304) and 'public' in cc and edge_ttl(cc) > 0 and 'no-store' not in cc and 'private' not in cc


def endpoint(path):
    """パスをまとめる — 数字 · 長い id · 商品名(slug)を {x} に(個人情報 · 商品名を出さない)。"""
    parts = []
    for seg in path.split('/'):
        if re.fullmatch(r'\d+', seg) or re.fullmatch(r'[0-9a-f-]{16,}', seg, re.I):
            parts.append('{id}')
        elif '-' in seg and len(seg) > 24:
            parts.append('{slug}')
        else:
            parts.append(seg)
    return '/'.join(parts)


def model_class(path, query):
    """catalog の前段キャッシュ要求をモデル(edge-plan.js CLASSES)の種類に — 割合を合わせてみる参考。"""
    if path.endswith('/catalog-service/api/content/home'):
        return 'home'
    if path.endswith('/catalog-service/api/content/banners'):
        return 'banners'
    if path.endswith('/catalog-service/api/category/categories'):
        return 'categories'
    if path.endswith('/catalog-service/api/search'):
        page = int((query.get('page') or ['1'])[0] or 1)
        if query.get('search'):
            return 'name_search'
        return 'search' if page <= 1 else 'search2' if page == 2 else 'search_deep'
    if '/catalog-service/api/product/' in path:
        return 'product'
    return 'other'


def classify(har, site_host=None):
    entries = (har.get('log') or {}).get('entries') or []
    hosts = Counter(urlsplit(e.get('request', {}).get('url', '')).hostname for e in entries)
    host = site_host or (max(((h, n) for h, n in hosts.items() if h), key=lambda x: x[1])[0] if hosts else None)
    out = {'host': host, 'api': 0, 'cacheable': 0, 'uncacheable': 0, 'long_lived': 0, 'errors': 0, 'browser_cache': 0,
           'non_api_same_host': 0, 'other_hosts': 0, 'uncacheable_endpoints': Counter(), 'cacheable_classes': Counter(),
           'cf_status': Counter()}
    for e in entries:
        req, res = e.get('request') or {}, e.get('response') or {}
        url = urlsplit(req.get('url', ''))
        if url.hostname != host:
            out['other_hosts'] += 1
            continue
        status = int(res.get('status') or 0)
        from_cache = e.get('_fromCache') or (status == 0 and not res.get('headers'))
        if not API_FIRST.match(url.path):
            out['non_api_same_host'] += 1
            continue
        if from_cache:
            out['browser_cache'] += 1
            continue
        out['api'] += 1
        method = str(req.get('method', 'GET')).upper()
        ctype = header(res, 'content-type').lower()
        cf = header(res, 'cf-cache-status').lower() or 'none'
        out['cf_status'][cf] += 1
        if 'text/event-stream' in ctype or LONG_LIVED_PATHS.search(url.path) or status == 101:
            out['long_lived'] += 1
            out['uncacheable'] += 1
            out['uncacheable_endpoints'][f'{method} {endpoint(url.path)} (오래 열림)'] += 1
        elif method == 'GET' and edge_cacheable(status, header(res, 'cache-control')):
            out['cacheable'] += 1
            out['cacheable_classes'][model_class(url.path, parse_qs(url.query))] += 1
        else:
            out['uncacheable'] += 1
            if status >= 500:
                out['errors'] += 1
                out['uncacheable_endpoints'][f'{method} {endpoint(url.path)} (오류 {status})'] += 1
            else:
                out['uncacheable_endpoints'][f'{method} {endpoint(url.path)}'] += 1
    return out


def parse_arg(text):
    if ':' in text and re.fullmatch(r'\d+(\.\d+)?', text.rsplit(':', 1)[1]):
        path, w = text.rsplit(':', 1)
        return path, float(w)
    return text, 1.0


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('hars', nargs='+', help='파일.har[:비중] — 손님 흐름마다 하나, 비중은 그 흐름의 손님 비율')
    ap.add_argument('--host', help='사이트 호스트(기본: HAR 에서 가장 많은 호스트)')
    ap.add_argument('--top', type=int, default=12, help='캐시 밖 경로를 몇 개 보일지')
    ap.add_argument('--json', help='요약을 이 파일에 JSON 으로')
    a = ap.parse_args(argv)

    rows = []
    for spec in a.hars:
        path, weight = parse_arg(spec)
        with open(path, encoding='utf-8') as f:
            har = json.load(f)
        c = classify(har, a.host)
        if c['api'] == 0:
            print(f'⚠️ {path}: API 요청이 하나도 없다 — Preserve log 를 켜고 다시 기록하거나 --host 를 준다', file=sys.stderr)
            continue
        rows.append((path, weight, c))
    if not rows:
        return 2

    print(f"{'흐름':<28} {'비중':>5} {'API':>5} {'앞단 가능':>8} {'캐시 밖':>7} {'오래 열림':>8} {'몫':>7}   (브라우저 캐시 · 같은 호스트 API 밖 · 바깥 호스트)")
    total_w = sum(w for _, w, _ in rows)
    share = 0.0
    share_ok = 0.0   # エラー(5xx)を標本から除いて数え直した割合
    endpoints = Counter()
    classes = Counter()
    for path, w, c in rows:
        s = c['uncacheable'] / c['api']
        share += s * w / total_w
        ok_api = c['api'] - c['errors']
        share_ok += ((c['uncacheable'] - c['errors']) / ok_api if ok_api else 0.0) * w / total_w
        for k, v in c['uncacheable_endpoints'].items():
            endpoints[k] += v * w / c['api']
        for k, v in c['cacheable_classes'].items():
            classes[k] += v * w / c['api']
        name = path.rsplit('/', 1)[-1][:28]
        print(f"{name:<28} {w:>5g} {c['api']:>5} {c['cacheable']:>8} {c['uncacheable']:>7} {c['long_lived']:>8} {s * 100:>6.1f}%"
              f"   ({c['browser_cache']} · {c['non_api_same_host']} · {c['other_hosts']})")
    print()
    print(f'캐시 밖 요청 몫(비중 평균): {share * 100:.1f}%  →  python3 ops/tools/edge-cache-model.py --uncacheable {share:.3f}')
    errors = sum(c['errors'] for _, _, c in rows)
    if errors:
        print(f'⚠️ 오류 응답(5xx) {errors}건이 섞였다 — 그것을 뺀 몫: {share_ok * 100:.1f}%(--uncacheable {share_ok:.3f}).'
              " 오류는 손님 흐름의 모양이 아니라 그때의 원본 문제다 — 아래 '(오류 …)' 경로를 따로 본다")
    if any(c['cf_status'].get('none', 0) == c['api'] for _, _, c in rows):
        print('⚠️ cf-cache-status 가 하나도 없는 HAR 이 있다 — Cloudflare 를 지나지 않는 주소(실습 · port-forward)를 기록했나')
    print()
    print('캐시 밖 경로(흐름 비중으로 섞은 몫 — 원본에 남는 것):')
    norm = sum(w for _, w, _ in rows)
    for k, v in endpoints.most_common(a.top):
        print(f'  {v / norm * 100:5.1f}%  {k}')
    if classes:
        print()
        print('앞단 가능 요청의 종류(모델 edge-plan.js 의 비중과 견줘 본다):')
        for k, v in classes.most_common():
            print(f'  {v / norm * 100:5.1f}%  {k}')
    if a.json:
        with open(a.json, 'w', encoding='utf-8') as f:
            json.dump({'uncacheable': round(share, 4), 'uncacheable_without_errors': round(share_ok, 4),
                       'flows': [{'file': p.rsplit('/', 1)[-1], 'weight': w, 'api': c['api'], 'cacheable': c['cacheable'],
                                  'uncacheable': c['uncacheable'], 'long_lived': c['long_lived'],
                                  'errors': c['errors']} for p, w, c in rows],
                       'uncacheable_endpoints': {k: round(v / norm, 4) for k, v in endpoints.most_common()},
                       'cacheable_classes': {k: round(v / norm, 4) for k, v in classes.most_common()}},
                      f, ensure_ascii=False, indent=2)
    return 0


if __name__ == '__main__':
    sys.exit(main())
