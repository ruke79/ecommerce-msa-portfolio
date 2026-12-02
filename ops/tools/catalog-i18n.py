#!/usr/bin/env python3
"""상품 이름의 한국어 · 일본어 별칭과 그 자동완성 사전(docs/105 §16).

생성기(generate-catalog-data.py)의 이름은 '브랜드 형용사 명사 모델[ 긴 이름 꼬리]' 이다. 형용사 · 명사를 낱말 표
(ops/tools/catalog-i18n.tsv)로 옮겨 — 카테고리마다 대표 상품을 골라 정보를 복사하는 것과 같은 효과를 모든 상품에 정확히:
같은 낱말 조합이면 같은 번역 —

  name_ko = '브랜드 형용사 명사 모델'           (띄어 쓴다)
  name_ja = '브랜드 形容詞名詞 モデル'            (형용사와 명사를 붙인다 — 일본어 검색어는 띄어 쓰지 않는다)

긴 이름의 꼬리(Premium Edition … · 특징 문장)는 옮기지 않는다 — 별칭은 검색에만 쓴다(응답 · 화면은 영어 이름 그대로).
읽지 못한 이름(시드 CSV 의 실제 상품 '… #id' 등)은 별칭이 없다(NULL — 영어 이름으로만 찾는다).

  names  --products P --categories C --out O   P: product_id<TAB>category_id<TAB>name<TAB>brand  → product_id<TAB>name_ko<TAB>name_ja
  terms  [--sample S --categories C] --out O   → term<TAB>locale<TAB>weight<TAB>source<TAB>reading(일본어 읽기, 없으면 \\N)
  phrases                                      → 일본어 낱말열(한 줄에 하나) — esci-data.py seed 가 일본어 ESCI 검색어를 거른다
  check                                        → 낱말 표 점검: 생성기의 형용사 · 명사가 모두 있나 · 남는 줄 · 한자가 든 일본어에 읽기가 있나 · 읽기는 히라가나

[JA] 商品名の韓国語 · 日本語の別名と自動補完辞書。形容詞 · 名詞を単語表で訳す — 同じ組み合わせなら同じ訳。日本語は形容詞と名詞を
     つなげる(日本語の検索語は分かち書きしない)。読めない名前は別名なし(NULL)。
"""
from __future__ import annotations

import argparse
import collections
import importlib.util
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
VOCAB = HERE / "catalog-i18n.tsv"


def _load(name: str, file: str):
    spec = importlib.util.spec_from_file_location(name, HERE / file)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def load_vocab(path: Path = VOCAB) -> dict:
    """(종류, 영어) → (한국어, 일본어, 일본어 읽기 — 없으면 일본어를 히라가나로)."""
    out = {}
    for line in open(path, encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        c = line.rstrip("\n").split("\t")
        kind, en, ko, ja = c[:4]
        reading = c[4] if len(c) > 4 and c[4] else hiragana(ja)
        out[(kind, en)] = (ko, ja, reading)
    return out


def hiragana(s: str) -> str:
    """가타카나 → 히라가나(ァ ~ ヶ 를 0x60 내림, ー 와 다른 글자는 그대로) — autocomplete-service PrefixTable.hiragana 와 같다."""
    return "".join(chr(ord(ch) - 0x60) if "\u30a1" <= ch <= "\u30f6" else ch for ch in s)


def translate(tax, vocab, dept: str, name: str, brand: str):
    """이름 하나 → (name_ko, name_ja). 읽지 못하면 None."""
    adj, noun = tax.parse(dept, name, brand)
    if not adj or not noun or ("adj", adj) not in vocab or ("noun", noun) not in vocab:
        return None
    rest = name[len(brand) + 1:] if brand and name.startswith(brand + " ") else name
    tail = rest[len(adj) + 1 + len(noun):].strip()
    model = tail.split(" ", 1)[0] if tail else ""
    ko_a, ja_a, _ = vocab[("adj", adj)]
    ko_n, ja_n, _ = vocab[("noun", noun)]
    head = f"{brand} " if brand and name.startswith(brand + " ") else ""
    ko = f"{head}{ko_a} {ko_n}" + (f" {model}" if model else "")
    ja = f"{head}{ja_a}{ja_n}" + (f" {model}" if model else "")
    return ko[:255], ja[:255]


def copy_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")


def _categories(path):
    return dict(line.rstrip("\n").split("|", 1) for line in open(path, encoding="utf-8") if "|" in line)


def cmd_names(a):
    esci = _load("escidata", "esci-data.py")
    tax = esci.Taxonomy(esci.load_generator())
    vocab = load_vocab()
    cats = _categories(a.categories)
    done = skipped = 0
    with open(a.products, encoding="utf-8") as src, open(a.out, "w", encoding="utf-8") as out:
        for line in src:
            pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
            t = translate(tax, vocab, cats.get(cid, ""), name, brand)
            if t is None:
                skipped += 1
                continue
            out.write(f"{pid}\t{copy_escape(t[0])}\t{copy_escape(t[1])}\n")
            done += 1
    print(f"  이름 {done + skipped:,} → 별칭 {done:,} · 읽지 못함 {skipped:,} → {a.out}", file=sys.stderr)


def phrases(vocab, tax):
    """(대분류, 명사)마다 일본어 '명사' · '형용사명사' — (한국어, 일본어, 읽기) 셋."""
    out = []
    for (dept, noun) in tax.noun_sub:
        if ("noun", noun) not in vocab:
            continue
        ko_n, ja_n, rd_n = vocab[("noun", noun)]
        out.append((noun.lower(), ko_n, ja_n, rd_n))
        for adj in tax.depts[dept]["adjectives"]:
            if ("adj", adj) not in vocab:
                continue
            ko_a, ja_a, rd_a = vocab[("adj", adj)]
            out.append((f"{adj} {noun}".lower(), f"{ko_a} {ko_n}", f"{ja_a}{ja_n}", rd_a + rd_n))
    return out


def cmd_terms(a):
    esci = _load("escidata", "esci-data.py")
    tax = esci.Taxonomy(esci.load_generator())
    vocab = load_vocab()
    counts = collections.Counter()   # 영어 '명사' · '형용사 명사'(소문자) → 표본 상품 수 — 영어 사전과 같은 무게
    # [JA] 英語の「名詞」 · 「形容詞 名詞」(小文字) → 標本の商品数 — 英語辞書と同じ重み
    if a.sample:
        cats = _categories(a.categories)
        for line in open(a.sample, encoding="utf-8"):
            _pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
            adj, noun = tax.parse(cats.get(cid, ""), name, brand)
            if noun:
                counts[noun.lower()] += 1
                counts[f"{adj} {noun}".lower()] += 1
    rows = {}
    for en, ko, ja, rd in phrases(vocab, tax):
        w = max(1, counts[en] // 10)
        for loc, term, reading in (("ko", ko, None), ("ja", ja, rd)):
            n = esci.normalize(term)
            if not n:
                continue
            r = esci.normalize(reading) if reading else None
            if r == hiragana(n):
                r = None          # 가타카나만인 말 — 서비스가 스스로 바꾼다
                # [JA] カタカナだけの語 — サービスが自分で変換する
            key = (n, loc)
            if key not in rows or rows[key][0] < w:
                rows[key] = (w, r)
    with open(a.out, "w", encoding="utf-8") as f:
        for (term, loc), (w, r) in sorted(rows.items(), key=lambda kv: (kv[0][1], -kv[1][0], kv[0][0])):
            f.write(f"{copy_escape(term)}\t{loc}\t{w}\tcatalog\t{copy_escape(r) if r else chr(92) + 'N'}\n")
    print(f"  사전(ko · ja) {len(rows):,}줄 → {a.out}", file=sys.stderr)


def cmd_phrases(_a):
    esci = _load("escidata", "esci-data.py")
    tax = esci.Taxonomy(esci.load_generator())
    for _en, _ko, ja, _rd in phrases(load_vocab(), tax):
        print(esci.normalize(ja))


def cmd_check(_a):
    gen = _load("gencat", "generate-catalog-data.py")
    vocab = load_vocab()
    raw = {}
    for line in open(VOCAB, encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        c = line.rstrip("\n").split("\t")
        raw[(c[0], c[1])] = c
    want = set()
    for _name, _pool, _w, adjs, subs in gen.TAXONOMY:
        want |= {("adj", a) for a in adjs}
        for _s, _k, _p, nouns in subs:
            want |= {("noun", n) for n in nouns}
    problems = [f"빠짐 {k} {e}" for (k, e) in sorted(want - set(vocab))]
    problems += [f"남음 {k} {e}" for (k, e) in sorted(set(vocab) - want)]
    for key, c in raw.items():
        if len(c) not in (4, 5) or not all(c[:4]):
            problems.append(f"열 {key}: {c}")
            continue
        ja, reading = c[3], (c[4] if len(c) > 4 else "")
        if any("\u4e00" <= ch <= "\u9fff" or ch == "\u3005" for ch in ja) and not reading:
            problems.append(f"읽기 없음(한자) {key}: {ja}")
        if reading and not all("\u3041" <= ch <= "\u309f" or ch in "ー" or ch.isascii() for ch in reading):
            problems.append(f"읽기가 히라가나가 아님 {key}: {reading}")
    for p in problems:
        print(p)
    print(f"  낱말 {len(vocab)} · 생성기 {len(want)} · 문제 {len(problems)}", file=sys.stderr)
    sys.exit(1 if problems else 0)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    n = sub.add_parser("names")
    n.add_argument("--products", required=True)
    n.add_argument("--categories", required=True)
    n.add_argument("--out", required=True)
    t = sub.add_parser("terms")
    t.add_argument("--sample")
    t.add_argument("--categories")
    t.add_argument("--out", required=True)
    sub.add_parser("phrases")
    sub.add_parser("check")
    a = p.parse_args()
    {"names": cmd_names, "terms": cmd_terms, "phrases": cmd_phrases, "check": cmd_check}[a.cmd](a)


if __name__ == "__main__":
    main()
