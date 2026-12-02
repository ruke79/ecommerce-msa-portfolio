#!/usr/bin/env python3
"""自動補完の品質 — 二つのエンジンの recall@5 を同じ検索語で(docs/105 §14-4 ⑤ · §15-5)。

辞書(ops/69 seed の TSV)から 6 文字以上の検索語を固定シードで N 個選び、接頭辞(前半分 · 最低 3 文字)と、その接頭辞の真ん中の 1 文字を
変えた誤字で問い合わせ、その検索語が上位 5 件に入るかをエンジンごとに数える。engine= 指定なので前段キャッシュの外 · ゲートウェイの流入制限(毎秒 20)を下回るよう間隔を置く。
証明書検証は切らない(デモ CA)。

  GATEWAY=https://shop.lab CA=~/.ecommerce-msa/demo/certs/ca.crt ./ops/tools/autocomplete-quality.py ~/esci-work/seed.tsv [N]
"""
import json
import os
import random
import ssl
import sys
import time
import urllib.parse
import urllib.request

GATEWAY = os.environ.get("GATEWAY", "https://shop.lab").rstrip("/")
CTX = ssl.create_default_context(cafile=os.path.expanduser(os.environ.get("CA", "~/.ecommerce-msa/demo/certs/ca.crt")))


def ask(q, engine):
    u = f"{GATEWAY}/autocomplete-service/api/suggest?" + urllib.parse.urlencode({"q": q, "limit": 5, "engine": engine})
    time.sleep(0.12)
    with urllib.request.urlopen(u, context=CTX, timeout=10) as r:
        return json.load(r)["suggestions"]


def typo(p):
    i = len(p) // 2 - 1
    return p[:i] + ("x" if p[i] != "x" else "z") + p[i + 1:]


def main():
    rows = [l.rstrip("\n").split("\t") for l in open(sys.argv[1], encoding="utf-8")]
    rows = [r for r in rows if r[1] == "en" and len(r[0]) >= 6]
    random.seed(7)
    sample = random.sample(rows, min(int(sys.argv[2]) if len(sys.argv) > 2 else 150, len(rows)))
    out = {}
    for engine in ("trie", "es"):
        exact = fuzzy = 0
        for t, *_ in sample:
            p = t[:max(3, len(t) // 2)]
            exact += t in ask(p, engine)
            fuzzy += t in ask(typo(p) if len(p) >= 4 else p, engine)
        out[engine] = {"prefix_recall_at_5": round(exact / len(sample), 3), "typo_recall_at_5": round(fuzzy / len(sample), 3)}
    print(json.dumps({"terms": len(sample), **out}, ensure_ascii=False))


if __name__ == "__main__":
    main()
