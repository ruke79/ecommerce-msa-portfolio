#!/usr/bin/env python3
"""Amazon ESCI(Shopping Queries Dataset、Apache-2.0)からこのシステムが使う二つを取り出す。

  describe  商品説明 — 標本商品(product_id · category_id · name · brand の TSV)ごとに ESCI の同じ商品種別
            (生成器の名詞 — 'Rain Jacket' など)の実際の説明 · 箇条書きを付ける。ESCI にその種別がなければ
            Python で作った説明(小分類 · 形容詞 · オプション種別に合わせた文)で。出力は COPY 用 TSV(product_id, description)。
  details   スペック(product_details) · 問答(product_qa) — 標本の商品ごとにスペック 5 〜 15 行: ブランド · モデル · フィルタメニュー三つ(Style · Material ·
            Gender — 小さな語リストからのみ) + ESCI 同種の箇条書き('名前: 値' なら分けて、でなければ Feature N)、問答はそのスペックから
            0 〜 3個(85% は 0)。出力は COPY 用 TSV 二つ。
  seed      オートコンプリート辞書 — ESCI の実際の検索語(us · jp)のうち**このカタログの単語だけでできたもの**と
            カタログ自体の単語(名詞 · '形容詞 名詞' · 小分類 · 大分類 · ブランド)。出力は TSV(term, locale, weight, source)。
  evalset   検索品質の評価セット — 検索語は ESCI(人が打った言葉)、正解はカタログの**生成規則から**導く
            (名詞 · 形容詞 · ブランド)。seed と違い、商品名にそのまま含まれるかで絞らない — 絞ると
            0 件率が構造的に 0 になる。出力は TSV(docs/103 §4)。
  parse     検索語 → 名詞 · 形容詞 · ブランド(evalset の正解の導き方をそのまま見せる — テスト用)。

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
  ops/tools/esci-data.py details  [--esci <パス>] --sample sample.tsv --categories categories.tsv --out details.tsv --qa-out qa.tsv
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
MAX_BULLETS = 12         # ESCI 商品ごとに残す箇条書き — 説明は先頭 5個、スペック(details)はすべて
MAX_COL = 255            # product_details.name · value · product_qa.question · answer varchar(255)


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
            log(f"  ESCI 商品 {seen:,} 読了 · 名詞 {len(pools)} 個に説明")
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
            pools[hit].append((desc, bullets[:MAX_BULLETS], (r["product_brand"] or "").strip()))
    log(f"  ESCI 商品 {seen:,} · 説明が付いた名詞 {len(pools)} / {len(tax.nouns)}")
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
    for b in bullets[:5]:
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
    log(f"  説明 {sum(per_cat.values()):,} 個 — ESCI {src['esci']:,} · 生成 {src['generated']:,} · 名前を読めず {src['unparsed']:,}")
    log("  カテゴリごと: " + " ".join(f"{c}:{n}" for c, n in sorted(per_cat.items(), key=lambda x: int(x[0]))))


# ── details — スペック(product_details) · 問答(product_qa) ─────────────────────────
# フィルタメニュー(Style · Material · Gender)に使う名前は小さな語リストからのみ — 画面のメニューはこの三つだけ読む(browse.jsx filterArray)、
# ESCI の箇条書きをその名前で入れるとメニューの値が数十万になる。残りのスペックは ESCI の箇条書き('名前: 値' なら分けて、でなければ Feature N)。
MATERIALS = {
    "apparel": ["Cotton", "Polyester", "Wool Blend", "Linen", "Denim", "Nylon"],
    "shoes": ["Leather", "Mesh", "Canvas", "Suede", "Synthetic"],
    "dimension": ["Wood", "Metal", "Fabric", "Glass", "Plastic"],
    "single": ["Stainless Steel", "Plastic", "Aluminum", "Leather", "Silicone"],
    "storage": ["Aluminum", "Glass", "Plastic"],
}
STYLE_KINDS = {"apparel", "shoes", "single", "dimension"}
GENDER_KINDS = {"apparel", "shoes"}
_SPEC = re.compile(r"^([A-Za-z][A-Za-z0-9 &/()'-]{1,38}?)\s*:\s*(.{2,})$")
QA_TEMPLATES = [
    ("What is the {name} of this {noun}?", "It is {value}."),
    ("Can you tell me the {name} of the {noun}?", "{value}"),
]


def cut(text: str, limit: int = MAX_COL) -> str:
    """limit 文字の中で語の境界で切る(超えたら '…')。"""
    text = text.strip()
    if len(text) <= limit:
        return text
    head = text[:limit - 1].rsplit(" ", 1)[0]
    return (head if len(head) > limit // 2 else text[:limit - 1]) + "…"


def h(key: int, salt: str) -> int:
    return int.from_bytes(hashlib.blake2b(f"{key}:{salt}".encode(), digest_size=8).digest(), "big")


def spec_count(pid: int) -> int:
    """スペックの行数 5 〜 15 — 商品ごとに固定(もう一度回しても同じ)。"""
    return 5 + h(pid, "n") % 11


def qa_count(pid: int) -> int:
    """問答の数 — 偏らせる: 85% 0 · 10% 1 · 4% 2 · 1% 3(実際の店のようにほとんどなく、いくつかの商品に集まる)。"""
    r = h(pid, "qa") % 100
    return 0 if r < 85 else 1 if r < 95 else 2 if r < 99 else 3


def gender_of(sub: str) -> str:
    s = sub.lower()
    return "Men" if s.startswith("men") else "Women" if s.startswith("women") else "Kids" if s.startswith("kid") else "Unisex"


def specs(pid, tax, dept, adj, noun, brand, model, pools):
    """(名前, 値) のリスト — 構造の行(ブランド · モデル · メニュー三つ) + ESCI の箇条書き、足りなければ生成文。行数は spec_count。"""
    sub, kind = tax.noun_sub.get((dept, noun), ("", "single"))
    rows = [("Brand", brand)]
    if model:
        rows.append(("Model", model))
    if kind in MATERIALS:
        rows.append(("Material", pick(MATERIALS[kind], pid, "mat")))
    if kind in STYLE_KINDS:
        rows.append(("Style", adj))
    if kind in GENDER_KINDS:
        rows.append(("Gender", gender_of(sub)))
    want = spec_count(pid)
    pool = pools.get(noun)
    bullets, esci_brand = [], ""
    if pool:
        _desc, bullets, esci_brand = pick(pool, pid, "pool")
    used = {n.lower() for n, _ in rows}
    feature = 0
    for b in bullets:
        if len(rows) >= want:
            break
        b = rebrand(b, esci_brand, brand)
        m = _SPEC.match(b)
        if m and m.group(1).strip().lower() not in used and m.group(1).strip().lower() not in ("style", "material", "gender"):
            rows.append((m.group(1).strip().title(), cut(m.group(2))))
            used.add(m.group(1).strip().lower())
        else:
            feature += 1
            rows.append((f"Feature {feature}", cut(b)))
    extra = [pick(KIND_LINES.get(kind, KIND_LINES["single"]), pid, f"k{i}") for i in range(3)] + \
            [pick(tax.features, pid, f"f{i}") for i in range(6)]
    for line in dict.fromkeys(extra):
        if len(rows) >= want:
            break
        feature += 1
        rows.append((f"Feature {feature}", line))
    return rows[:max(want, 5)], ("esci" if bullets else "generated")


def qas(pid, noun, rows):
    """その商品のスペックから作った短い問答 qa_count 個 — ESCI には問答がない。"""
    n = qa_count(pid)
    if not n:
        return []
    cands = [(k, v) for k, v in rows if not k.startswith("Feature") and k not in ("Brand",)] or rows
    out = []
    for i in range(min(n, len(cands))):
        k, v = cands[(h(pid, f"q{i}") + i) % len(cands)]
        q, a = QA_TEMPLATES[h(pid, f"t{i}") % len(QA_TEMPLATES)]
        out.append((cut(q.format(name=k.lower(), noun=noun.lower())), cut(a.format(value=v))))
    return list(dict.fromkeys(out))


def cmd_details(a):
    gen = load_generator()
    tax = Taxonomy(gen)
    cats = dict(line.rstrip("\n").split("|", 1) for line in open(a.categories, encoding="utf-8") if "|" in line)
    log = lambda m: print(m, file=sys.stderr, flush=True)  # noqa: E731
    pools = build_pools(Path(a.esci), tax, log) if a.esci else {}
    src = collections.Counter()
    nspec = nqa = 0
    with open(a.out, "w", encoding="utf-8") as out, open(a.qa_out, "w", encoding="utf-8") as qout:
        for i, line in enumerate(open(a.sample, encoding="utf-8")):
            if a.total and i >= a.total:
                break
            pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
            pid = int(pid)
            dept = cats.get(cid, "")
            adj, noun = tax.parse(dept, name, brand)
            if not noun:
                src["unparsed"] += 1
                continue
            tail = name.rsplit(" ", 1)[-1]
            model = tail if re.fullmatch(r"[A-Z]{1,3}\d{2,5}", tail) else ""
            rows, how = specs(pid, tax, dept, adj, noun, brand, model, pools)
            src[how] += 1
            for k, v in rows:
                out.write(f"{pid}\t{copy_escape(cut(k))}\t{copy_escape(cut(v))}\n")
            nspec += len(rows)
            for q, ans in qas(pid, noun, rows):
                qout.write(f"{pid}\t{copy_escape(q)}\t{copy_escape(ans)}\n")
                nqa += 1
    log(f"  スペック {nspec:,}行 · 問答 {nqa:,}個 — 商品 ESCI {src['esci']:,} · 生成 {src['generated']:,} · 名前を読めない {src['unparsed']:,}")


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
    log(f"  ESCI 検索語 {len(total):,} → 残す {len(kept):,} · 捨てる {dict(reasons)}")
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
    log(f"  辞書 {len(rows):,}行(catalog {sum(r[3] == 'catalog' for r in rows):,} · esci {sum(r[3] == 'esci' for r in rows):,}) → {a.out}")


def cmd_normalize(_a):
    """一行に一つ — 正規化の結果(null なら空行)。common SearchTermsTest が Java と比べる。"""
    for line in sys.stdin.read().split("\n")[:-1]:
        raw = line.encode("ascii").decode("unicode_escape")   # やり取りは ASCII エスケープだけ
        n = normalize(raw)
        print("" if n is None else "".join(
            c if 0x20 <= ord(c) <= 0x7E and c != "\\" else (f"\\u{ord(c):04x}" if ord(c) <= 0xFFFF else f"\\U{ord(c):08x}")
            for c in n))


# ── evalset — 検索品質の評価セット ───────────────────────────────────────────────


def _phrase_in(q: str, phrase: str) -> bool:
    """語の境界で含まれるか — 'earbuds' は 'wireless earbuds' には合い、'earbudsx' には合わない。"""
    return bool(phrase) and f" {phrase} " in f" {q} "


def parse_query(tax: Taxonomy, q: str, brands=()):
    """検索語 → (名詞, 形容詞, ブランド)。3 つともなければ評価セットから外す。

    ⚠️ 正解の集合は**生成規則から**導く — 今の検索(`search_key(名前) LIKE '%検索語%'`)で
    正解を取ると、今の検索を今の検索で測る循環論法になる(docs/103 §4)。
    長いものから合わせる(名詞 'rain jacket' を 'jacket' より先に)。"""
    noun = next((n for n in tax.nouns if _phrase_in(q, normalize(n) or "")), None)
    adjs = sorted({a for d in tax.depts.values() for a in d["adjectives"]}, key=len, reverse=True)
    adj = next((x for x in adjs if _phrase_in(q, normalize(x) or "")), None)
    brand = next((b for b in sorted(brands, key=len, reverse=True) if _phrase_in(q, normalize(b) or "")), None)
    return noun, adj, brand


def cmd_evalset(a):
    """検索品質の評価セット — 出力は TSV(term, locale, esci_judged, in_name_grams, noun, adj, brand, n_exact, n_substitute)。

    関連度は ESCI と同じ形の等級にする(点数は測る側で):
      exact(E)       検索語が言う名詞 · 形容詞 · ブランドをすべて満たす商品
      substitute(S)  名詞は同じで形容詞 · ブランドが違う商品 — 同じ種類の別のもの
      それ以外        関連なし

    n_exact · n_substitute は**標本の中の数**(正解の集合が空でないかを見る用途)。カタログ全体の正解は
    測る側が noun · adj · brand で DB に問い合わせる — 標本の大きさに評価が引きずられないように。

    ★ `seed` と違い、`name_grams`(商品名にそのまま含まれる語の並び)で**絞らない**。絞ると LIKE 検索が
    必ず 1 件以上を返し、0 件率が構造的に 0 になる。代わりに `in_name_grams` で印を付けておく —
    0 の行がまさに「正解はあるのに今の検索は 0 件」の検索語だ(同義語 · 語順 · 正規化が直すところ)。"""
    gen = load_generator()
    tax = Taxonomy(gen)
    log = lambda m: print(m, file=sys.stderr, flush=True)  # noqa: E731
    # ① ESCI の検索語と判定数
    judged = collections.Counter()
    seen = set()
    path = Path(a.esci) / "shopping_queries_dataset" / "shopping_queries_dataset_examples.parquet"
    for r in parquet_lite.read_rows(path, ["query", "product_locale", "esci_label"]):
        loc = {"us": "en", "jp": "ja"}.get(r["product_locale"])
        if not loc:
            continue
        q = normalize(r["query"])
        if not q:
            continue
        seen.add((loc, q))
        if r["esci_label"] in ("E", "S"):
            judged[(loc, q)] += 1
    # ② 標本の商品 — 名詞ごとの(形容詞, ブランド)の数
    cats = dict(line.rstrip("\n").split("|", 1) for line in open(a.categories, encoding="utf-8") if "|" in line)
    per_noun = collections.defaultdict(collections.Counter)
    by_brand, by_adj = collections.Counter(), collections.Counter()
    brands = collections.Counter()
    for line in open(a.sample, encoding="utf-8"):
        pid, cid, name, brand = line.rstrip("\n").split("\t", 3)
        brands[brand] += 1
        by_brand[normalize(brand) or ""] += 1
        adj, noun = tax.parse(cats.get(cid, ""), name, brand)
        if adj:
            by_adj[normalize(adj) or ""] += 1
        if noun:
            per_noun[normalize(noun) or ""][(normalize(adj) or "", normalize(brand) or "")] += 1
    top_brands = [b for b, _n in brands.most_common(a.brands)]
    grams = name_grams(tax, top_brands)
    # ③ 検索語ごとに正解を導く
    rows, reasons = [], collections.Counter()
    for (loc, q) in sorted(seen):
        if personal_data_shaped(q):
            reasons["personal"] += 1
            continue
        if sum(c.isalnum() for c in q) < 3:
            reasons["short"] += 1
            continue
        noun, adj, brand = parse_query(tax, q, top_brands)
        if not (noun or adj or brand):
            # 日本語の検索語はここですべて外れる — 商品名が英語だ(docs/105 §15)
            reasons["no-taxonomy-match"] += 1
            continue
        nk, ak, bk = (normalize(x) or "" if x else "" for x in (noun, adj, brand))
        if nk:
            cands = per_noun.get(nk, collections.Counter())
            total_noun = sum(cands.values())
            n_exact = sum(c for (a2, b2), c in cands.items()
                          if (not ak or a2 == ak) and (not bk or b2 == bk))
            n_sub = total_noun - n_exact
        else:                                  # 名詞のない検索語 — ブランドだけ · 形容詞だけ
            n_exact = by_brand.get(bk, 0) if bk else by_adj.get(ak, 0)
            n_sub = 0
        if n_exact == 0:
            reasons["no-product-in-sample"] += 1   # 標本にその組み合わせがない — 評価できない
            continue
        rows.append((q, loc, judged[(loc, q)], 1 if q in grams else 0, noun or "", adj or "", brand or "", n_exact, n_sub))
        if a.max_terms and len(rows) >= a.max_terms:
            break
    rows.sort(key=lambda r: (r[1], -r[2], r[0]))
    with open(a.out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write("\t".join(copy_escape(str(x)) for x in r) + "\n")
    outside = sum(1 for r in rows if r[3] == 0)
    log(f"  ESCI の検索語 {len(seen):,} → 評価セット {len(rows):,} · 捨てた {dict(reasons)}")
    log(f"  そのうち商品名にそのまま含まれない検索語 {outside:,}"
        f"({outside * 100 // max(1, len(rows))}%) — 今の名前検索はこれらの行に 0 件を返す")
    log(f"  → {a.out}")


def cmd_parse(a):
    """標準入力の行ごとに '名詞<TAB>形容詞<TAB>ブランド'(なければ空欄)。common の SearchEvalSetTest が期待値と比べる。"""
    tax = Taxonomy(load_generator())
    brands = [b for b in (a.brands or "").split(",") if b]
    for line in sys.stdin.read().split("\n")[:-1]:
        q = normalize(line)
        n, adj, b = parse_query(tax, q, brands) if q else (None, None, None)
        print("\t".join(x or "" for x in (n, adj, b)))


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
    s.add_argument("--brands", type=int, default=2000, help="標本で多いブランドをいくつ辞書に入れるか")
    s.add_argument("--out", required=True)
    dt = sub.add_parser("details", help="スペック(product_details) · 問答(product_qa) TSV — product_id, name, value / product_id, question, answer")
    dt.add_argument("--esci", help="なければ ESCI なしで構造の行 + 生成文だけ")
    dt.add_argument("--sample", required=True, help="product_id<TAB>category_id<TAB>name<TAB>brand")
    dt.add_argument("--categories", required=True, help="category_id|category_name (psql -At)")
    dt.add_argument("--total", type=int, default=0, help="標本の先頭から何個(0 = すべて)")
    dt.add_argument("--out", required=True)
    dt.add_argument("--qa-out", required=True)
    e = sub.add_parser("evalset", help="検索品質の評価セット — 検索語は ESCI、正解はカタログの生成規則(docs/103 §4)")
    e.add_argument("--esci", required=True)
    e.add_argument("--sample", required=True, help="product_id<TAB>category_id<TAB>name<TAB>brand")
    e.add_argument("--categories", required=True, help="category_id|category_name (psql -At)")
    e.add_argument("--brands", type=int, default=2000, help="標本で多いブランドの上位いくつを検索語の解釈に使うか")
    e.add_argument("--max-terms", type=int, default=0, help="何行まで(0 = すべて)")
    e.add_argument("--out", required=True)
    pr = sub.add_parser("parse", help="標準入力の検索語ごとに '名詞<TAB>形容詞<TAB>ブランド'")
    pr.add_argument("--brands", help="カンマ区切りのブランド名(なければブランドは解釈しない)")
    sub.add_parser("normalize", help="標準入力の行ごとに正規化(unicode_escape でやり取りする)")
    a = p.parse_args()
    {"describe": cmd_describe, "seed": cmd_seed, "details": cmd_details,
     "evalset": cmd_evalset, "parse": cmd_parse, "normalize": cmd_normalize}[a.cmd](a)


if __name__ == "__main__":
    main()
