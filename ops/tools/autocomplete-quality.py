#!/usr/bin/env python3
"""자동완성 품질 — 두 엔진의 recall@5 를 같은 검색어로(docs/105 §14-4 ⑤ · §15-5).

사전(ops/69 seed 의 TSV)에서 6글자 이상 검색어를 고정 시드로 N 개 골라, 접두사(앞 절반 · 최소 3글자)와 그 접두사의 가운데 한 글자를
바꾼 오타로 물어 그 검색어가 상위 5 안에 있는가를 엔진마다 센다. engine= 지정이라 앞단 캐시 밖 · 게이트웨이 유입 제한(초당 20) 아래로 간격을 둔다.
인증서 검증은 끄지 않는다(데모 CA).

  GATEWAY=https://shop.lab CA=~/.ecommerce-msa/demo/certs/ca.crt ./ops/tools/autocomplete-quality.py ~/esci-work/seed.tsv [N]
[JA] 自動補完の品質 — 二つのエンジンの recall@5 を同じ検索語で。接頭辞(前半)と一文字違いのタイプミスで尋ねる。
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
