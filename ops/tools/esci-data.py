#!/usr/bin/env python3
"""Amazon ESCI(Shopping Queries Dataset、Apache-2.0)からこのシステムが使う二つを取り出す。

  describe  商品説明 — 標本商品(product_id · category_id · name · brand の TSV)ごとに ESCI の同じ商品種別
            (生成器の名詞 — 'Rain Jacket' など)の実際の説明 · 箇条書きを付ける。ESCI にその種別がなければ
            Python で作った説明(小分類 · 形容詞 · オプション種別に合わせた文)で。出力は COPY 用 TSV(product_id, description)。
  seed      オートコンプリート辞書 — ESCI の実際の検索語(us · jp)のうち**このカタログの単語だけでできたもの**と
            カタログ自体の単語(名詞 · '形容詞 名詞' · 小分類 · 大分類 · ブランド)。出力は TSV(term, locale, weight, source)。

なぜこう選ぶか:
  - 実習 · 本番の商品は生成データ(ops/tools/generate-catalog-data.py)なので名前が「ブランド 形容詞 名詞 モデル」だ。
    ESCI の商品を名前ごと持ち込むとカタログにない商品を提案してしまう — 説明だけ、同じ種別のものを借りる。
  - ESCI の検索語は人が実際に打ったものだ(頻度はない — 判定数(E · S)を重みの代用に使う)。そのうち
    カタログの単語だけでできたものだけを残す — オートコンプリートは「あるものだけを提案する」(docs/105 §0 ①、docs/103 §3 の候補規則と同じ意味)。
  - 正規化は catalog `SearchLogTerms.normalize` と同じだ(NFKC · 小文字 · 空白の畳み込み · 100 文字) — ビルド · 照会が同じ形(docs/105 §1)。
  - 個人情報の形(メール · 数字だけ 9 桁以上)は捨てる(SearchLogTerms.personalDataShaped)。

     を取り出す。正規化は catalog の SearchLogTerms.normalize と同じ。

使い方:
  ops/tools/esci-data.py describe --esci <esci-data のパス> --sample sample.tsv --categories categories.tsv --out desc.tsv
  ops/tools/esci-data.py seed     --esci <esci-data のパス> [--sample sample.tsv] --out seed.tsv
外部パッケージなしで動く(parquet_lite)。
"""
from __future__ import annotations

import argparse
import collections
import hashlib
import html
import importlib.util
import re
import sys
import unicodedata
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import parquet_lite  # noqa: E402

MAX_DESC = 1000          # product.description varchar(1000)
MAX_TERM = 100           # SearchLogTerms.MAX_LENGTH
POOL_PER_NOUN = 400      # 名詞ごとに集めておく ESCI 説明の数
MIN_DESC = 80            # これより短い ESCI 説明は使わない


def load_generator():
    spec = importlib.util.spec_from_file_location("gencat", HERE / "generate-catalog-data.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


# ── 正規化 — catalog SearchLogTerms と同じ規則 ───────────────────────────────
# Java の \s は ASCII 空白だけだ(Pattern 既定) — Python の \s(ユニコード)とは違う。String.strip() は Character.isWhitespace。
_WS = re.compile(r"[ \t\n\x0b\f\r]+")
_JAVA_WS = set(" \t\n\x0b\f\r\x1c\x1d\x1e\x1f") | {c for c in map(chr, range(0x80, 0x3001))
                                                       if unicodedata.category(c) in ("Zs", "Zl", "Zp")
                                                       and c not in "\u00a0\u2007\u202f"}


def _jstrip(s: str) -> str:
    i, j = 0, len(s)
    while i < j and s[i] in _JAVA_WS:
        i += 1
    while j > i and s[j - 1] in _JAVA_WS:
        j -= 1
    return s[i:j]
_EMAIL = re.compile(r"[^\s@]+@[^\s@]+\.[^\s@]+")
_NUMBER_LIKE = re.compile(r"^[+\d\s().\-]+$")


def normalize(raw: str | None) -> str | None:
    if raw is None:
        return None
    s = _jstrip(_WS.sub(" ", unicodedata.normalize("NFKC", raw).lower()))
    if not s or any(unicodedata.category(c) == "Cc" for c in s):
        return None
    if len(s) > MAX_TERM:
        s = _jstrip(s[:MAX_TERM])
    return s


def personal_data_shaped(term: str) -> bool:
    if _EMAIL.search(term):
        return True
    digits = sum(c.isdigit() for c in term)
    return digits >= 9 and bool(_NUMBER_LIKE.match(term))


# ── 分類 ─────────────────────────────────────────────────────────────────────


class Taxonomy:
    def __init__(self, gen):
        self.depts = {}      # 大分類名 → {adjectives, subcats: [(name, kind, nouns)]}
        self.noun_sub = {}   # (大分類, 名詞) → (小分類名, 種別)
        for name, _pool, _w, adjs, subs in gen.TAXONOMY:
            self.depts[name] = {"adjectives": sorted(adjs, key=len, reverse=True), "subcats": subs}
            for sname, kind, _price, nouns in subs:
                for n in nouns:
                    self.noun_sub[(name, n)] = (sname, kind)
        self.nouns = sorted({n for (_d, n) in self.noun_sub}, key=len, reverse=True)
        self.features = gen.FEATURES

    def parse(self, dept: str, name: str, brand: str):
        """「ブランド 形容詞 名詞 モデル[ 長い名前の尻尾]」→(形容詞, 名詞)。読めなければ (None, None)。"""
        d = self.depts.get(dept)
        if not d:
            return None, None
        rest = name[len(brand) + 1:] if brand and name.startswith(brand + " ") else name
        adj = next((a for a in d["adjectives"] if rest.startswith(a + " ")), None)
        if adj is None:
            return None, None
        rest = rest[len(adj) + 1:]
        for _s, _k, _p, nouns in d["subcats"]:
            for n in sorted(nouns, key=len, reverse=True):
                if rest.startswith(n + " ") or rest == n:
                    return adj, n
        return adj, None


def singular(w: str) -> str:
    if len(w) > 3 and w.endswith("ies"):
        return w[:-3] + "y"
    if len(w) > 3 and w.endswith("es") and w[-3] in "sxz":
        return w[:-2]
    if len(w) > 2 and w.endswith("s") and not w.endswith("ss"):
        return w[:-1]
    return w


def words(text: str) -> list[str]:
    return re.findall(r"[a-z0-9]+(?:[-'][a-z0-9]+)*", text.lower())


# ── describe ─────────────────────────────────────────────────────────────────
_TAG = re.compile(r"<[^>]+>")
_BAD = re.compile(r"https?://|www\.|@|amazon|\bprime\b|\basin\b|customer service|click|\bcopyright\b", re.I)


def clean(text: str | None) -> str:
    if not text:
        return ""
    t = _TAG.sub(" ", html.unescape(text))
    t = "".join(c for c in t if unicodedata.category(c)[0] != "C" or c == " ")
    return _WS.sub(" ", t).strip()


def noun_index(tax: Taxonomy):
    """名詞(小文字 · 単数の語列)→ 元の名詞。タイトルの n-gram と合わせる。"""
    idx = {}
    for n in tax.nouns:
        key = tuple(singular(w) for w in words(n))
        if key:
            idx.setdefault(key, n)
    return idx, max(len(k) for k in idx)


def build_pools(esci: Path, tax: Taxonomy, log):
    idx, maxn = noun_index(tax)
    pools = collections.defaultdict(list)
    seen = 0
    path = esci / "shopping_queries_dataset" / "shopping_queries_dataset_products.parquet"
    for r in parquet_lite.read_rows(path, ["product_title", "product_description", "product_bullet_point",
                                           "product_brand", "product_locale"]):
        seen += 1
        if seen % 200000 == 0:
            log(f"  ESCI 상품 {seen:,} 읽음 · 명사 {len(pools)}개에 설명")
        if r["product_locale"] != "us":
            continue
        desc = clean(r["product_description"])
        bullets = [clean(b) for b in (r["product_bullet_point"] or "").split("\n")]
        bullets = [b for b in bullets if 20 <= len(b) <= 300 and not _BAD.search(b)]
        if len(desc) < MIN_DESC and len(bullets) < 2:
            continue
        if _BAD.search(desc):
            desc = ""
            if len(bullets) < 2:
                continue
        title = (r["product_title"] or "").lower()
        # アクセサリーのタイトル('… for Roku Streaming Stick', 'Webcam Stand')はその商品ではない — 'for · compatible · with' の前だけを見て、
        # アクセサリーの単語があれば捨てる(名詞自体がその単語を持つなら — 'Tote Bag' — 残る)
        head = re.split(r"\b(?:for|compatible|with|fits|replacement)\b", title, maxsplit=1)[0]
        toks = [singular(w) for w in words(head)]
        hit = None
        for n in range(maxn, 0, -1):     # 長い名詞から — 'Rain Jacket' が 'Jacket' より先
            for i in range(len(toks) - n + 1):
                k = tuple(toks[i:i + n])
                if k in idx:
                    hit = idx[k]
                    break
            if hit:
                break
        if hit and set(toks) & ACCESSORY and not (set(singular(w) for w in words(hit)) & ACCESSORY):
            hit = None
        if hit and len(pools[hit]) < POOL_PER_NOUN:
            pools[hit].append((desc, bullets[:5], (r["product_brand"] or "").strip()))
    log(f"  ESCI 상품 {seen:,} · 설명이 붙은 명사 {len(pools)} / {len(tax.nouns)}")
    return pools


ACCESSORY = {"case", "cover", "mount", "stand", "holder", "replacement", "adapter", "charger", "strap", "protector",
             "bag", "sleeve", "skin", "cable", "cord", "remote", "battery", "decal", "sticker", "part", "accessory",
             "accessorie", "refill", "filter", "lens", "screen", "insert", "hook", "clip", "bracket", "pad", "tip"}


def pick(seq, key: int, salt: str):
    h = int.from_bytes(hashlib.blake2b(f"{key}:{salt}".encode(), digest_size=8).digest(), "big")
    return seq[h % len(seq)]


def rebrand(text: str, esci_brand: str, brand: str) -> str:
    if esci_brand and len(esci_brand) >= 2:
        text = re.sub(re.escape(esci_brand), brand, text, flags=re.I)
    return text


KIND_LINES = {
    "apparel": ["Available in a range of sizes for a comfortable fit.", "Soft fabric that keeps its shape wash after wash.",
                "Tailored lines that pair easily with the rest of your wardrobe."],
    "shoes": ["Cushioned insole for all-day comfort.", "Grippy outsole for confident steps on wet or dry ground.",
              "Breathable lining keeps feet fresh."],
    "storage": ["Choose the storage capacity that matches how you work.", "Fast, responsive performance for apps and media.",
                "Long battery life to keep up with a busy day."],
    "volume": ["Choose the size that suits your routine.", "A little goes a long way.", "Dermatologist-tested formula."],
    "weight": ["Packed fresh and sealed to lock in flavor.", "Choose the pack weight that suits your household.",
               "Store in a cool, dry place after opening."],
    "pack": ["Multi-pack options keep you stocked up.", "Great value for families and offices.",
             "Each unit is individually packed for convenience."],
    "format": ["Available in paperback, hardcover and eBook editions.", "A page-turner readers return to again and again.",
               "Includes a reader's guide for book clubs."],
    "dimension": ["Choose the size that fits your space.", "Clean lines that suit modern and classic interiors alike.",
                  "Assembly is quick with the included hardware."],
    "single": ["Ready to use straight out of the box.", "A practical choice for everyday use.",
               "Built with attention to the small details."],
}


def generated(pid: int, tax: Taxonomy, dept: str, sub: str, kind: str, adj: str, noun: str, brand: str) -> str:
    lines = [f"{adj} {noun.lower()} by {brand}, part of our {sub} collection in {dept}."]
    lines += sorted(set(pick(KIND_LINES.get(kind, KIND_LINES["single"]), pid, f"k{i}") for i in range(2)))
    lines += sorted(set(pick(tax.features, pid, f"f{i}") for i in range(3)))
    return " ".join(lines)


def compose(pid, tax, dept, adj, noun, brand, pools):
    sub, kind = tax.noun_sub.get((dept, noun), ("", "single"))
    pool = pools.get(noun)
    if not pool:
        return generated(pid, tax, dept, sub, kind, adj, noun, brand), "generated"
    desc, bullets, esci_brand = pick(pool, pid, "pool")
    head = f"{adj} {noun.lower()} by {brand}" + ("" if brand.endswith(".") else ".")
    body = rebrand(desc, esci_brand, brand)
    parts = [head]
    if body:
        parts.append(body)
    for b in bullets:
        parts.append("• " + rebrand(b, esci_brand, brand))
    out = ""
    for p in parts:                   # 1,000 文字以内で — あふれる断片は単語の境界で切って '…'
        cand = (out + " " + p).strip()
        if len(cand) > MAX_DESC:
            room = MAX_DESC - len(out) - 2
            if room > 80:
                out = (out + " " + p[:room].rsplit(" ", 1)[0] + "…").strip()
            break
        out = cand
    return out, "esci"


def copy_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace("\t", " ").replace("\n", " ").replace("\r", " ")


def cmd_describe(a):
    gen = load_generator()
    tax = Taxonomy(gen)
    cats = dict(line.rstrip("\n").split("|", 1) for line in open(a.categories, encoding="utf-8") if "|" in line)
    log = lambda m: print(m, file=sys.stderr, flush=True)  # noqa: E731
    pools = build_pools(Path(a.esci), tax, log)
    per_cat = collections.Counter()
    src = collections.Counter()
    rows = []
    for line in open(a.sample, encoding="utf-8"):
        pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
        rows.append((int(pid), cid, name, brand))
    # カテゴリごとに同じ数(--total / カテゴリ数) — 足りないカテゴリの分は残りに均等に
    by_cat = collections.defaultdict(list)
    for r in rows:
        by_cat[r[1]].append(r)
    quota = {}
    left, cats_left = a.total, sorted(by_cat, key=lambda c: len(by_cat[c]))
    while cats_left:
        share = left // len(cats_left)
        c = cats_left.pop(0)
        quota[c] = min(share, len(by_cat[c]))
        left -= quota[c]
    with open(a.out, "w", encoding="utf-8") as out:
        for c, lst in by_cat.items():
            for pid, cid, name, brand in lst[:quota[c]]:
                dept = cats.get(cid, "")
                adj, noun = tax.parse(dept, name, brand)
                if not noun:
                    src["unparsed"] += 1
                    continue
                text, how = compose(pid, tax, dept, adj, noun, brand, pools)
                src[how] += 1
                per_cat[cid] += 1
                out.write(f"{pid}\t{copy_escape(text)}\n")
    log(f"  설명 {sum(per_cat.values()):,}개 — ESCI {src['esci']:,} · 생성 {src['generated']:,} · 이름을 못 읽음 {src['unparsed']:,}")
    log("  카테고리마다: " + " ".join(f"{c}:{n}" for c, n in sorted(per_cat.items(), key=lambda x: int(x[0]))))


# ── seed ─────────────────────────────────────────────────────────────────────


def name_grams(tax: Taxonomy, brands=()):
    """商品名に**そのまま含まれる**語列すべて — 名前検索は search_key(名前) LIKE '%検索語%' なので
    (SearchService · SearchSuggestionCandidates)、この集合の中の検索語だけ商品が出る。名前 = 「ブランド 形容詞 名詞 モデル」。"""
    grams = set()

    def add(text):
        ws = normalize(text).split(" ")
        for i in range(len(ws)):
            for j in range(i + 1, len(ws) + 1):
                grams.add(" ".join(ws[i:j]))

    for (dept, noun) in tax.noun_sub:
        for adj in tax.depts[dept]["adjectives"]:
            add(f"{adj} {noun}")
    for b in brands:
        add(b)
    return grams


def cmd_seed(a):
    gen = load_generator()
    tax = Taxonomy(gen)
    log = lambda m: print(m, file=sys.stderr, flush=True)  # noqa: E731
    judged = collections.Counter()
    path = Path(a.esci) / "shopping_queries_dataset" / "shopping_queries_dataset_examples.parquet"
    total = collections.Counter()
    for r in parquet_lite.read_rows(path, ["query", "product_locale", "esci_label"]):
        loc = {"us": "en", "jp": "ja"}.get(r["product_locale"])
        if not loc:
            continue
        q = normalize(r["query"])
        if not q:
            continue
        total[(loc, q)] += 0
        if r["esci_label"] in ("E", "S"):
            judged[(loc, q)] += 1
    counts = collections.Counter()
    brands = collections.Counter()
    if a.sample:
        cats = dict(line.rstrip("\n").split("|", 1) for line in open(a.categories, encoding="utf-8") if "|" in line)
        for line in open(a.sample, encoding="utf-8"):
            pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
            adj, noun = tax.parse(cats.get(cid, ""), name, brand)
            if noun:
                counts[noun.lower()] += 1
                counts[f"{adj} {noun}".lower()] += 1
            brands[brand] += 1
    top_brands = [b for b, _n in brands.most_common(a.brands)]
    grams = name_grams(tax, top_brands)
    # 日本語名の別名(catalog V27 name_ja — catalog-i18n.py、docs/105 §16)は形容詞と名詞をつなげて書く — 単語列ではなく部分文字列として見る
    # (名前検索も search_key(name_ja) LIKE '%検索語%')。別名がなかった頃は日本語の検索語がすべて落ちていた。
    spec = importlib.util.spec_from_file_location("catalogi18n", HERE / "catalog-i18n.py")
    i18n = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(i18n)
    ja_names = "\0".join(normalize(ja) for _en, _ko, ja, _rd in i18n.phrases(i18n.load_vocab(), tax))
    kept = {}
    reasons = collections.Counter()
    for (loc, q) in total:
        if personal_data_shaped(q):
            reasons["personal"] += 1
        elif sum(c.isalnum() for c in q) < 3:
            reasons["short"] += 1
        elif q not in grams and not (loc == "ja" and q in ja_names):
            # 日本語の検索語は日本語の別名(name_ja)に含まれるときだけ残る(docs/105 §16)
            reasons["no-product-name-contains-it"] += 1
        else:
            kept[(loc, q)] = 20 * max(1, judged[(loc, q)])
    log(f"  ESCI 검색어 {len(total):,} → 남김 {len(kept):,} · 버림 {dict(reasons)}")
    # カタログの単語 — 重みは標本商品数(あれば)、なければ 1
    out = {}
    for (dept, noun) in tax.noun_sub:      # 小分類 · 大分類名は商品名にない — 入れない(0 件の提案)
        out[("en", normalize(noun))] = 1
    for t, n in counts.items():
        out[("en", normalize(t))] = max(1, n // 10)
    for b in top_brands:
        out[("en", normalize(b))] = max(1, brands[b] // 10)
    rows = [(t, loc, w, "catalog") for (loc, t), w in out.items() if t and (loc, t) not in kept]
    rows += [(t, loc, w, "esci") for (loc, t), w in kept.items()]
    rows.sort(key=lambda r: (r[1], -r[2], r[0]))
    with open(a.out, "w", encoding="utf-8") as f:
        for t, loc, w, s in rows:
            f.write(f"{copy_escape(t)}\t{loc}\t{w}\t{s}\n")
    log(f"  사전 {len(rows):,}줄(catalog {sum(r[3] == 'catalog' for r in rows):,} · esci {sum(r[3] == 'esci' for r in rows):,}) → {a.out}")


def cmd_normalize(_a):
    """一行に一つ — 正規化の結果(null なら空行)。common SearchTermsTest が Java と比べる。"""
    for line in sys.stdin.read().split("\n")[:-1]:
        raw = line.encode("ascii").decode("unicode_escape")   # やり取りは ASCII エスケープだけ
        n = normalize(raw)
        print("" if n is None else "".join(
            c if 0x20 <= ord(c) <= 0x7E and c != "\\" else (f"\\u{ord(c):04x}" if ord(c) <= 0xFFFF else f"\\U{ord(c):08x}")
            for c in n))


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    d = sub.add_parser("describe")
    d.add_argument("--esci", required=True)
    d.add_argument("--sample", required=True, help="product_id<TAB>category_id<TAB>name<TAB>brand")
    d.add_argument("--categories", required=True, help="category_id|category_name (psql -At)")
    d.add_argument("--total", type=int, default=2_000_000)
    d.add_argument("--out", required=True)
    s = sub.add_parser("seed")
    s.add_argument("--esci", required=True)
    s.add_argument("--sample")
    s.add_argument("--categories")
    s.add_argument("--brands", type=int, default=2000, help="표본에서 많은 브랜드 몇 개를 사전에")
    s.add_argument("--out", required=True)
    sub.add_parser("normalize", help="표준 입력의 줄마다 정규화(unicode_escape 로 주고받는다)")
    a = p.parse_args()
    {"describe": cmd_describe, "seed": cmd_seed, "normalize": cmd_normalize}[a.cmd](a)


if __name__ == "__main__":
    main()
