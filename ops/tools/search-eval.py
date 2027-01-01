#!/usr/bin/env python3
"""検索ゴールデンセット評価 — docs/103 段階 0 の基準値(nDCG@10 · P@10 · 0件率 · 併せて集めた recall@50)を同じクエリで測る。

正解を商品ごとに手で選ばない。カタログが生成データ('ブランド 形容詞 名詞 モデル', ops/tools/generate-catalog-data.py)なので
クエリごとに **条件**(must: 商品種類 noun · color · size · price_min/max, soft: 形容詞 adj)を書き、検索結果カードで等級を付ける:
  3 = must 全部 + soft 全部 · 2 = must 全部 · 1 = 商品種類(noun)だけ合う · 0 = 種類が違う
must に noun だけなら合うカードは 2(soft があれば 3 まで)。カードだけで付ける — 名前(英語) · SKU 色 · サイズ · 価格(サイズ中の最低、割引前)。
expect_zero クエリ(カタログにないもの)は 0件が正解 — 何か出せば 'false_hit'。

  validate  [GOLDEN]                 クエリファイル検査(形 · 重複 id · noun · adj が catalog-i18n.tsv にあるか) — ネットワークなし
  run       [GOLDEN]                 BASE の公開検索 API をクエリごとに一回(ページサイズ 50) → OUT(jsonl、クエリごとに一行)
                                     STRUCTURED=1 なら検索語の代わりに条件をフィルターで(検索語 = noun の最初の単語 · size · 価格 · 色の系統 colorFamily) —
                                     'クエリ理解が完璧なら' の天井(docs/103 段階 1 の上限)
  report    RUN.jsonl                 指標 — 全体 · 種類(kind)ごと · 言語ごと
  compare   A.jsonl B.jsonl           二回分 — 同じクエリ同士、理想等級(≥ 2)の束を二回分から集めて recall@50 · 理想 DCG を共通に
  selftest                            等級 · nDCG 計算を固定例で確認(試験が呼ぶ)

環境変数: BASE(https://www.ysyproject.com) · OUT(~/loadtest/search-eval/run-<UTC>.jsonl) · GAP_MS(300) · TIMEOUT_S(15) ·
           CA(私設 CA ファイル — 実習) · STRUCTURED(1) · COLOR_FILTER(0 = STRUCTURED で色を送らない)
全リクエストに probe=search-eval(前段キャッシュを素通りする — no-store) · Accept: application/json。証明書検証は切らない。
02:45 ~ 05:15 UTC(バックアップ · 整理)には run を拒否する。外部パッケージなし。
     run は公開検索 API を質問ごとに一回、compare は二回分の正解をまとめて recall@50 を出す。
"""
import datetime
import json
import math
import os
import re
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

ENV = os.environ
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
DEFAULT_GOLDEN = os.path.join(ROOT, "ops", "search-eval", "golden.jsonl")
I18N = os.path.join(HERE, "catalog-i18n.tsv")
KINDS = {"plain", "synonym", "typo", "natural_filter", "mixed_lang", "semantic", "zero_expected"}
LANGS = {"ko", "ja", "en"}
MUST_KEYS = {"noun", "color", "size", "price_min", "price_max"}
SOFT_KEYS = {"adj"}
PAGE = 50


def die(msg):
    print(f"⛔ {msg}", file=sys.stderr)
    sys.exit(1)


# ------------------------------------------------------------------ クエリファイル
def load_golden(path):
    if not os.path.isfile(path):
        die(f"クエリファイルがない: {path}")
    rows = []
    with open(path, encoding="utf-8") as fh:
        for i, line in enumerate(fh, 1):
            if not line.strip():
                continue
            try:
                rows.append(json.loads(line))
            except ValueError as e:
                die(f"{path}:{i} JSON でない — {e}")
    return rows


def vocabulary():
    nouns, adjs = set(), set()
    with open(I18N, encoding="utf-8") as fh:
        for line in fh:
            if line.startswith("#") or not line.strip():
                continue
            kind, en = line.rstrip("\n").split("\t")[:2]
            (nouns if kind == "noun" else adjs).add(en)
    return nouns, adjs


def problems(rows):
    """クエリファイルの誤り — 空リストなら合格。"""
    nouns, adjs = vocabulary()
    out, seen = [], set()
    for r in rows:
        rid = r.get("id")
        where = f"[{rid}]"
        if not isinstance(rid, str) or not re.fullmatch(r"(ko|ja|en)-[0-9]{2,3}", rid):
            out.append(f"{where} id の形は <言語>-<番号>")
        if rid in seen:
            out.append(f"{where} id が重なる")
        seen.add(rid)
        if r.get("lang") not in LANGS:
            out.append(f"{where} lang は {sorted(LANGS)}")
        elif isinstance(rid, str) and not rid.startswith(r["lang"] + "-"):
            out.append(f"{where} id の先頭が lang と違う")
        if r.get("kind") not in KINDS:
            out.append(f"{where} kind は {sorted(KINDS)}")
        if not isinstance(r.get("q"), str) or not r["q"].strip():
            out.append(f"{where} q が空だ")
        extra = set(r) - {"id", "lang", "kind", "q", "must", "soft", "expect_zero", "note"}
        if extra:
            out.append(f"{where} 知らないキー {sorted(extra)}")
        if r.get("expect_zero"):
            if r.get("kind") != "zero_expected" or r.get("must") or r.get("soft"):
                out.append(f"{where} expect_zero は kind zero_expected で must · soft がない")
            continue
        if r.get("kind") == "zero_expected":
            out.append(f"{where} kind zero_expected は expect_zero: true")
        must, soft = r.get("must") or {}, r.get("soft") or {}
        if not must.get("noun"):
            out.append(f"{where} must.noun がない — 等級の土台")
        if set(must) - MUST_KEYS:
            out.append(f"{where} must の知らないキー {sorted(set(must) - MUST_KEYS)}")
        if set(soft) - SOFT_KEYS:
            out.append(f"{where} soft の知らないキー {sorted(set(soft) - SOFT_KEYS)}")
        for n in must.get("noun", []):
            if n not in nouns:
                out.append(f"{where} noun '{n}' が catalog-i18n.tsv にない(生成器の単語のみ)")
        for a in soft.get("adj", []):
            if a not in adjs:
                out.append(f"{where} adj '{a}' が catalog-i18n.tsv にない")
        for c in must.get("color") or []:
            if c not in COLOR_FAMILIES:
                out.append(f"{where} color '{c}' は系統名のみ {list(COLOR_FAMILIES)} — 商品の色は hex")
        for k in ("color", "size"):
            v = must.get(k)
            if v is not None and (not isinstance(v, list) or not v or not all(isinstance(x, str) and x for x in v)):
                out.append(f"{where} must.{k} は空でない文字列のリスト")
        for k in ("price_min", "price_max"):
            v = must.get(k)
            if v is not None and (not isinstance(v, (int, float)) or v <= 0):
                out.append(f"{where} must.{k} は正の数(店の通貨)")
    return out


# ------------------------------------------------------------------ 等級 · 指標
# 色系統 — 商品の色はシード CSV のランダム hex(#940800 …)なので名前がない。クエリの色名と hex を HSV で分けた系統で比較する。
COLOR_FAMILIES = ("Red", "Orange", "Yellow", "Green", "Blue", "Purple", "Pink", "Brown", "Black", "White", "Gray")


def color_family(hexcode):
    """'#rrggbb' · '#rgb' → 系統名(COLOR_FAMILIES)、形が違えば None。"""
    import colorsys
    m = re.fullmatch(r"#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6})", (hexcode or "").strip())
    if not m:
        return None
    h = m.group(1)
    if len(h) == 3:
        h = "".join(c * 2 for c in h)
    r, g, b = (int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))
    hue, sat, val = colorsys.rgb_to_hsv(r, g, b)
    hue *= 360
    if val < 0.2:
        return "Black"
    if sat < 0.15:
        return "White" if val > 0.85 else "Gray"
    if 15 <= hue < 45 and val < 0.6:
        return "Brown"
    if hue < 15 or hue >= 345:
        return "Pink" if sat < 0.45 and val > 0.7 else "Red"
    if hue < 45:
        return "Orange"
    if hue < 70:
        return "Yellow"
    if hue < 170:
        return "Green"
    if hue < 255:
        return "Blue"
    if hue < 290:
        return "Purple"
    return "Pink"


def _colors(card):
    """カードの色系統(小文字) — hex は系統に、名前が来ればその名前のまま。"""
    out = set()
    for s in card.get("skus") or []:
        c = s.get("color")
        if isinstance(c, dict):
            c = c.get("color") or c.get("name")
        if isinstance(c, str) and c:
            out.add((color_family(c) or c).casefold())
    return out


def _sizes(card):
    return [z for s in card.get("skus") or [] for z in (s.get("sizes") or [])]


def grade(card, must, soft):
    name = (card.get("name") or "").casefold()
    if not any(n.casefold() in name for n in must.get("noun", [])):
        return 0
    ok = True
    if must.get("color"):
        ok &= bool(_colors(card) & {c.casefold() for c in must["color"]})
    sizes = _sizes(card)
    if must.get("size"):
        want = {s.casefold() for s in must["size"]}
        ok &= any(str(z.get("size") or "").casefold() in want for z in sizes)
    prices = [z.get("price") for z in sizes if isinstance(z.get("price"), (int, float))]
    if "price_max" in must:
        ok &= bool(prices) and min(prices) <= must["price_max"]
    if "price_min" in must:
        ok &= bool(prices) and max(prices) >= must["price_min"]
    if not ok:
        return 1
    if soft.get("adj") and all(a.casefold() in name for a in soft["adj"]):
        return 3
    return 2


def dcg(grades, k=10):
    return sum((2 ** g - 1) / math.log2(i + 2) for i, g in enumerate(grades[:k]))


def ndcg(grades, ideal_grades, k=10):
    best = dcg(sorted(ideal_grades, reverse=True), k)
    return round(dcg(grades, k) / best, 4) if best > 0 else 0.0


# ------------------------------------------------------------------ run
def request_url(base, r, structured):
    must = r.get("must") or {}
    if structured and not r.get("expect_zero"):
        p = {"search": must["noun"][0]}
        # 色は系統の名前で(colorFamily — サーバーが hex に広げる)。その条件がない版を測るときは COLOR_FILTER=0。
        if must.get("color") and ENV.get("COLOR_FILTER", "1") != "0":
            p["colorFamily"] = "|".join(must["color"])
        if must.get("size"):
            p["size"] = must["size"][0]
        if "price_min" in must:
            p["lowPrice"] = int(must["price_min"])
        if "price_max" in must:
            p["highPrice"] = int(math.ceil(must["price_max"]))
    else:
        p = {"search": r["q"]}
    p.update(page=1, pageSize=PAGE, probe="search-eval")
    return f"{base}/catalog-service/api/search?" + urllib.parse.urlencode(p)


def call(url, ctx, timeout):
    req = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "search-eval", "X-Synthetic": "search-eval"})  # 指標で客と分ける(docs/118)
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as resp:
            body, code, hdr = resp.read(), resp.status, resp.headers
    except urllib.error.HTTPError as e:
        body, code, hdr = e.read(), e.code, e.headers
    except Exception as e:  # 接続 · タイムアウト
        return {"code": 0, "ms": round((time.monotonic() - t0) * 1000), "err": type(e).__name__}, []
    out = {"code": code, "ms": round((time.monotonic() - t0) * 1000), "engine": hdr.get("X-Search-Engine")}
    cards = []
    if code == 200:
        try:
            d = json.loads(body)
            cards = (d.get("product") or {}).get("content") or []
            if d.get("searchTimedOut") is True:
                out["timed_out"] = d.get("timeoutReason") or "yes"
        except ValueError:
            out["err"] = "json"
    return out, cards


def run(golden):
    hhmm = ENV.get("UTC_HHMM") or datetime.datetime.now(datetime.timezone.utc).strftime("%H%M")
    if 245 <= int(hhmm) <= 515:
        die("バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC)だ — 避けてやり直す")
    rows = load_golden(golden)
    bad = problems(rows)
    if bad:
        die("クエリファイルが誤っている — validate:\n  " + "\n  ".join(bad))
    base = ENV.get("BASE", "https://www.ysyproject.com").rstrip("/")
    ca = ENV.get("CA")
    ctx = ssl.create_default_context(cafile=os.path.expanduser(ca)) if ca else ssl.create_default_context()
    gap, timeout = int(ENV.get("GAP_MS", "300")) / 1000, int(ENV.get("TIMEOUT_S", "15"))
    structured = ENV.get("STRUCTURED") == "1"
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = os.path.expanduser(ENV.get("OUT", f"~/loadtest/search-eval/run-{stamp}.jsonl"))
    os.makedirs(os.path.dirname(out), exist_ok=True)
    print(f">>> {len(rows)}個のクエリ · {'条件(STRUCTURED)' if structured else '検索語そのまま'} · {base} → {out}", flush=True)
    with open(out, "w", encoding="utf-8") as fh:
        for r in rows:
            res, cards = call(request_url(base, r, structured), ctx, timeout)
            must, soft = r.get("must") or {}, r.get("soft") or {}
            grades = [] if r.get("expect_zero") else [grade(c, must, soft) for c in cards]
            rec = {"id": r["id"], "lang": r["lang"], "kind": r["kind"], "mode": "structured" if structured else "raw",
                   "expect_zero": bool(r.get("expect_zero")), **res, "n": len(cards),
                   "ids": [c.get("id") for c in cards], "grades": grades}
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
            fh.flush()
            print(f"  {r['id']:6} {r['kind']:14} {res.get('code')} {res.get('ms')}ms n={len(cards)}", flush=True)
            time.sleep(gap)
    report(out)


# ------------------------------------------------------------------ report · compare
def read_run(path):
    if not os.path.isfile(path):
        die(f"結果ファイルがない: {path}")
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


def per_query(rec, ideal=None, relevant=None):
    """クエリ一つの指標。ideal · relevant を渡せば二回分を集めた基準(compare)。"""
    ok = rec.get("code") == 200 and not rec.get("timed_out") and not rec.get("err")
    if rec.get("expect_zero"):
        return {"ok": ok, "zero": rec.get("n", 0) == 0, "false_hit": ok and rec.get("n", 0) > 0}
    g = rec.get("grades") or []
    out = {"ok": ok, "zero": rec.get("n", 0) == 0,
           "ndcg10": ndcg(g, g if ideal is None else ideal),
           "p10": round(sum(1 for x in g[:10] if x >= 2) / 10, 4)}
    if relevant is not None:
        found = {i for i, x in zip(rec.get("ids") or [], g) if x >= 2}
        out["recall50"] = round(len(found & relevant) / len(relevant), 4) if relevant else None
    return out


def summarize(recs, metrics):
    def mean(key, xs):
        vals = [m[key] for m in xs if m.get(key) is not None]
        return round(sum(vals) / len(vals), 4) if vals else None

    def block(sel):
        ms = [metrics[i] for i in sel]
        normal = [m for m, i in zip(ms, sel) if not recs[i].get("expect_zero")]
        zeros = [m for m, i in zip(ms, sel) if recs[i].get("expect_zero")]
        b = {"queries": len(sel), "errors": sum(1 for m in ms if not m["ok"]),
             "zero_rate": round(sum(1 for m in normal if m["zero"]) / len(normal), 4) if normal else None,
             "ndcg10": mean("ndcg10", normal), "p10": mean("p10", normal)}
        if any("recall50" in m for m in normal):
            b["recall50"] = mean("recall50", normal)
        if zeros:
            b["false_hit"] = sum(1 for m in zeros if m["false_hit"])
        lat = sorted(recs[i]["ms"] for i in sel if "ms" in recs[i])
        if lat:
            b["p50_ms"], b["p95_ms"] = lat[len(lat) // 2], lat[min(len(lat) - 1, math.ceil(len(lat) * 0.95) - 1)]
        return b

    idx = range(len(recs))
    return {"all": block(list(idx)),
            "kind": {k: block([i for i in idx if recs[i]["kind"] == k]) for k in sorted({r["kind"] for r in recs})},
            "lang": {k: block([i for i in idx if recs[i]["lang"] == k]) for k in sorted({r["lang"] for r in recs})}}


def report(path):
    recs = read_run(path)
    out = summarize(recs, [per_query(r) for r in recs])
    print(json.dumps(out, ensure_ascii=False, indent=1))
    return out


def compare(pa, pb):
    a, b = {r["id"]: r for r in read_run(pa)}, {r["id"]: r for r in read_run(pb)}
    ids = sorted(set(a) & set(b))
    if not ids:
        die("二つのファイルに同じクエリ id がない")
    ra, rb, ma, mb = [], [], [], []
    for i in ids:
        x, y = a[i], b[i]
        pool = {}
        for r in (x, y):
            for pid, g in zip(r.get("ids") or [], r.get("grades") or []):
                pool[pid] = max(pool.get(pid, 0), g)
        ideal, relevant = list(pool.values()), {p for p, g in pool.items() if g >= 2}
        ra.append(x), rb.append(y)
        ma.append(per_query(x, ideal, relevant)), mb.append(per_query(y, ideal, relevant))
    out = {"queries": len(ids), "a": summarize(ra, ma), "b": summarize(rb, mb),
           "changed": [{"id": i, "a": m1.get("ndcg10"), "b": m2.get("ndcg10")} for i, m1, m2 in zip(ids, ma, mb)
                       if m1.get("ndcg10") != m2.get("ndcg10")]}
    print(json.dumps(out, ensure_ascii=False, indent=1))
    return out


# ------------------------------------------------------------------ selftest
def selftest():
    must, soft = {"noun": ["Running Shoes"], "color": ["Red"], "price_max": 40}, {"adj": ["Lightweight"]}

    def card(name, color, price, size="260"):
        return {"name": name, "skus": [{"color": {"color": color}, "sizes": [{"size": size, "price": price}]}]}

    cases = [
        (card("Lumo Lightweight Running Shoes R2", "#940800", 39), 3),
        (card("Lumo Classic Running Shoes R2", "#c04f44", 40), 2),
        (card("Lumo Classic Running Shoes R2", "#0368ef", 30), 1),
        (card("Lumo Classic Running Shoes R2", "#940800", 41), 1),
        (card("Lumo Classic Hiking Boots R2", "#940800", 30), 0),
    ]
    for c, want in cases:
        got = grade(c, must, soft)
        assert got == want, f"grade {c['name']} {c['skus']} → {got}, 期待 {want}"
    assert grade(card("X Running Shoes", "Red", 30, "270"), {"noun": ["Running Shoes"], "size": ["270"]}, {}) == 2
    assert grade(card("X Running Shoes", "Red", 30, "260"), {"noun": ["Running Shoes"], "size": ["270"]}, {}) == 1
    fam = {"#940800": "Red", "#0368ef": "Blue", "#006c2c": "Green", "#cbd800": "Yellow", "#da7c0e": "Orange",
           "#8549d9": "Purple", "#fa1be0": "Pink", "#8b4513": "Brown", "#1a1c08": "Black", "#aba59b": "Gray",
           "#f7f7f5": "White", "#999": "Gray", "nope": None}
    for hx, want in fam.items():
        assert color_family(hx) == want, f"color_family {hx} → {color_family(hx)}, 期待 {want}"
    assert ndcg([3, 2, 0], [3, 2, 0]) == 1.0
    assert ndcg([0, 2, 3], [3, 2, 0]) < ndcg([3, 2, 0], [3, 2, 0])
    assert ndcg([0, 0], [0, 0]) == 0.0
    assert abs(ndcg([2], [3, 2]) - round(3 / (7 + 3 / math.log2(3)), 4)) < 1e-4
    print("selftest 合格")


def main():
    a = sys.argv[1:]
    if not a:
        die("使い方: validate [GOLDEN] | run [GOLDEN] | report RUN | compare A B | selftest")
    cmd, rest = a[0], a[1:]
    if cmd == "validate":
        path = rest[0] if rest else DEFAULT_GOLDEN
        bad = problems(load_golden(path))
        if bad:
            print("\n".join(bad))
            die(f"{len(bad)}個の誤り")
        rows = load_golden(path)
        kinds = {k: sum(1 for r in rows if r["kind"] == k) for k in sorted({r["kind"] for r in rows})}
        print(f"合格 — クエリ {len(rows)}個 · {kinds}")
    elif cmd == "run":
        run(rest[0] if rest else DEFAULT_GOLDEN)
    elif cmd == "report" and len(rest) == 1:
        report(rest[0])
    elif cmd == "compare" and len(rest) == 2:
        compare(rest[0], rest[1])
    elif cmd == "selftest":
        selftest()
    else:
        die(f"知らないコマンド: {' '.join(a)}")


if __name__ == "__main__":
    main()
