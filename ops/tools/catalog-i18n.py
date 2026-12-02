#!/usr/bin/env python3
"""商品名の韓国語 · 日本語の別名とその自動補完辞書(docs/105 §16)。

生成器(generate-catalog-data.py)の名前は「ブランド 形容詞 名詞 モデル[ 長い名前の尾]」である。形容詞 · 名詞を単語表
(ops/tools/catalog-i18n.tsv)で訳し — カテゴリごとに代表商品を選んで情報をコピーするのと同じ効果を全商品に正確に:
同じ単語の組み合わせなら同じ訳 —

  name_ko = 'ブランド 形容詞 名詞 モデル'(韓国語)  (分かち書きする)
  name_ja = 'ブランド 形容詞名詞 モデル'            (形容詞と名詞をつなげる — 日本語の検索語は分かち書きしない)

長い名前の尾(Premium Edition … · 特徴の文)は訳さない — 別名は検索にだけ使う(応答 · 画面は英語名のまま)。
読めない名前(シード CSV の実在商品「… #id」など)は別名がない(NULL — 英語名でだけ検索される)。

  names  --products P --categories C --out O   P: product_id<TAB>category_id<TAB>name<TAB>brand  → product_id<TAB>name_ko<TAB>name_ja
  terms  [--sample S --categories C] --out O   → term<TAB>locale<TAB>weight<TAB>source<TAB>reading(日本語の読み、なければ \\N)
  phrases                                      → 日本語の単語列(1 行に 1 つ) — esci-data.py seed が日本語 ESCI 検索語を絞り込む
  check                                        → 単語表の点検: 生成器の形容詞 · 名詞がすべてあるか · 余る行 · 漢字を含む日本語に読みがあるか · 読みはひらがなか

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
    """(種類, 英語)→(韓国語, 日本語, 日本語の読み — なければ日本語をひらがなに)。"""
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
    """カタカナ → ひらがな(ァ 〜 ヶ を 0x60 下げ、ー と他の文字はそのまま)— autocomplete-service PrefixTable.hiragana と同じ。"""
    return "".join(chr(ord(ch) - 0x60) if "\u30a1" <= ch <= "\u30f6" else ch for ch in s)


def translate(tax, vocab, dept: str, name: str, brand: str):
    """名前一つ →(name_ko, name_ja)。読めなければ None。"""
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
    """(大分類, 名詞)ごとに日本語の「名詞」· 「形容詞名詞」—(韓国語, 日本語, 読み)の三つ。"""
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
    counts = collections.Counter()   # 英語の「名詞」 · 「形容詞 名詞」(小文字) → 標本商品数 — 英語辞書と同じ重み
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
                r = None          # カタカナだけの語 — サービスが自分で変換する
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
