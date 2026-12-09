#!/usr/bin/env python3
"""検索の限界の組み合わせリスト — 本番 DB を読むだけで PostgreSQL 検索が最後まで走査する組み合わせを選び、固定リスト(TSV)として残す。

PostgreSQL の最終測定と ES 切替後の比較(docs/111 §2-7 · docs/112 §13)に同じリストを使う — リストを抽出し直さずこのファイルのまま。

区分(class) — アプリ(SearchService、フィルタキー有効)と同じ意味で正解件数を一緒に記す:
  K0  色 × サイズ(同じ SKU — 'cs:' キー) どちらもそのカテゴリのメニューにあるのに一致する商品 0      — メニュー判定を通り最後まで走査する
  K1  同じ組が 1 〜 20                                                               — まれな重なり
  R1  色 · サイズの一つがそのカテゴリで 1 〜 5個だけ(他のカテゴリではありふれている)
  D0  ブランド × 詳細(性別 · スタイル · 素材) どちらもメニューにあるのに 0 / D1 は 1 〜 20          — ブランドは前方一致(アプリと同じ)
  P0  価格 1単位の帯がそのカテゴリの価格範囲内なのに 0 / P1 は 1 〜 5                      — 価格はキーがなく SKU EXISTS(特集割引を除く)
  N1  名前検索 1 〜 20件 · NC 1,001件以上 · N0 ありふれた二語を逆にして 0件 · NX ありふれた語 × その語が 0 〜 20件のカテゴリ
  C   対照群 — 一致が多い組み合わせ(カテゴリだけ · ありふれたサイズ)
  同じ(same) 列: yes = 二つのエンジンの結果が同じでなければならない(フィルタ — docs/112 §5-1)、no = 名前検索(ES は関連度 · 語の一致なので意味が違う — 件数 · 最初のページの重なりだけ)

🔒 安全: セッションが default_transaction_read_only = on(書き込みは DB が拒否) · クエリごとに statement_timeout。商品表を二回丸ごと読む
   (キー集計 · 価格集計 — 本番 200万でそれぞれ数十秒 〜 数分)。バックアップ · 整理の時間帯(02:45 〜 05:15 UTC)は拒否。客の少ない時間に。

使い方(本番ノード — リポジトリのルートで、kubectl が本番クラスタ):
  python3 -I ops/tools/limit-set.py                 # → $OUT_DIR/limit-set.tsv · limit-set.raw/(集計の原文)
  PER_CLASS=6 python3 -I ops/tools/limit-set.py     # 区分ごとの個数(既定 10)
環境変数: OUT_DIR(~/loadtest/limit-set) · PER_CLASS(10) · MIN_CATEGORY(10000 — これより小さいカテゴリは選ばない)
          AGG_TIMEOUT_MS(600000 — 集計一つ) · QUERY_TIMEOUT_MS(20000 — 件数一つ) · KUBECTL · PG_NS · PG_DEPLOY · PG_USER · DB · UTC_HHMM(テスト)
"""
import bisect
import collections
import datetime
import os
import re
import subprocess
import sys
import urllib.parse

ENV = os.environ
KUBECTL = ENV.get("KUBECTL", "kubectl")
PG_NS, PG_DEPLOY = ENV.get("PG_NS", "postgres"), ENV.get("PG_DEPLOY", "postgres")
PG_USER, DB = ENV.get("PG_USER", "postgres"), ENV.get("DB", "productdb")
OUT_DIR = os.path.expanduser(ENV.get("OUT_DIR", "~/loadtest/limit-set"))
LIMIT = 1001          # 件数はここで止まる(アプリの先読みと同じ上限) — '1001' は「それ以上」
RARE = 20


def die(msg):
    print(f"⛔ {msg}", file=sys.stderr)
    sys.exit(1)


def int_env(name, default):
    v = ENV.get(name, str(default))
    if not re.fullmatch(r"[1-9][0-9]*", v):
        die(f"{name} は正の整数: [{v}]")
    return int(v)


PER_CLASS = int_env("PER_CLASS", 10)
MIN_CATEGORY = int_env("MIN_CATEGORY", 10000)
AGG_TIMEOUT_MS = int_env("AGG_TIMEOUT_MS", 600000)
QUERY_TIMEOUT_MS = int_env("QUERY_TIMEOUT_MS", 20000)


def lit(s):
    return "'" + s.replace("'", "''") + "'"


def psql(marker, timeout_ms, body):
    """読み取り専用セッションで SQL を送り (stdout+stderr) 行を返す。ON_ERROR_STOP は切る — タイムアウト一つで残りを捨てないように。"""
    sql = (f"-- limit-set:{marker}\nset default_transaction_read_only = on;\n"
           f"set statement_timeout = {timeout_ms};\n{body}")
    os.makedirs(os.path.join(OUT_DIR, "limit-set.raw"), exist_ok=True)
    with open(os.path.join(OUT_DIR, "limit-set.raw", f"{marker}.sql"), "w", encoding="utf-8") as fh:
        fh.write(sql)
    cmd = [KUBECTL, "-n", PG_NS, "exec", "-i", f"deploy/{PG_DEPLOY}", "-c", "postgres", "--",
           "psql", "-X", "-q", "-At", "-F", "\t", "-U", PG_USER, "-d", DB]
    p = subprocess.run(cmd, input=sql, capture_output=True, text=True)
    out = p.stdout + ("\n" + p.stderr if p.stderr else "")
    with open(os.path.join(OUT_DIR, "limit-set.raw", f"{marker}.out"), "w", encoding="utf-8") as fh:
        fh.write(out)
    if p.returncode != 0:
        die(f"psql が終われなかった({marker}、コード {p.returncode}) — {OUT_DIR}/limit-set.raw/{marker}.out")
    return out.splitlines()


def tagged(lines):
    """'@@ <id>' の次の行 = そのクエリの値(タイムアウト · エラーなら None)。"""
    res, cur = {}, None
    for line in lines:
        if line.startswith("@@ "):
            cur = line[3:].strip()
            res[cur] = None
        elif cur is not None and res[cur] is None:
            if re.fullmatch(r"-?[0-9]+", line.strip()):
                res[cur] = int(line.strip())
            elif "ERROR" in line or "canceling statement" in line:
                res[cur] = None
                cur = None
    return res


def name_cond(term):
    t = term.replace("!", "!!").replace("%", "!%").replace("_", "!_")
    k = f"product.search_key({lit(t)})"
    return ("p.status <> 'DELETED' and (" + " or ".join(
        f"product.search_key(p.{col}) like concat('%', {k}, '%') escape '!'" for col in ("name", "name_ko", "name_ja")) + ")")


def capped(where):
    return f"select count(*) from (select 1 from product.product p where {where} limit {LIMIT}) s;"


# ── 1. 集計(読むだけ · 表を二回) ─────────────────────────────────────────────────────────────────────
def aggregate():
    a = psql("A", AGG_TIMEOUT_MS, """
\\echo '@@ categories'
select category_id, count(*) from product.product where status <> 'DELETED' group by 1;
\\echo '@@ keys'
select p.category_id, k, count(*) from product.product p cross join lateral unnest(p.filter_keys) k
 where p.status <> 'DELETED' group by 1, 2;
\\echo '@@ brands'
select category_id, brand, count(*) from product.product where status <> 'DELETED' and coalesce(brand, '') <> '' group by 1, 2;
\\echo '@@ brand-details'
select p.category_id, p.brand, k, count(*) from product.product p cross join lateral unnest(p.filter_keys) k
 where p.status <> 'DELETED' and k like 'd:%' and coalesce(p.brand, '') <> '' group by 1, 2, 3;
\\echo '@@ prices'
select p.category_id, floor(round(z.price * (100 - least(greatest(coalesce(s.discount, 0), 0), 100)) / 100, 2))::int, count(distinct p.product_id)
  from product.product p join product.product_sku s on s.product_id = p.product_id
  join product.product_size z on z.skuproduct_id = s.skuproduct_id
 where p.status <> 'DELETED' and z.price is not null group by 1, 2;
\\echo '@@ names'
select name from product.product tablesample system (0.05) repeatable (42) where status <> 'DELETED' and name is not null;
\\echo '@@ end'
""")
    sec, data = None, collections.defaultdict(list)
    for line in a:
        if line.startswith("@@ "):
            sec = line[3:].strip()
        elif "ERROR" in line or "canceling statement" in line:
            die(f"集計が失敗した — {line.strip()} (原文 {OUT_DIR}/limit-set.raw/A.out — タイムアウトなら AGG_TIMEOUT_MS を増やすか客の少ない時間に)")
        elif sec and line:
            data[sec].append(line.split("\t"))
    if "end" not in [l[3:].strip() for l in a if l.startswith("@@ ")]:
        die("集計が最後まで回らなかった")
    return data


# ── 2. 選ぶ ────────────────────────────────────────────────────────────────────────────────────
def build(data):
    cat_size = {int(c): int(n) for c, n in data["categories"]}
    cats = sorted((c for c, n in cat_size.items() if n >= MIN_CATEGORY), key=lambda c: (-cat_size[c], c))
    if not cats:
        die(f"商品が {MIN_CATEGORY}個以上のカテゴリがない(MIN_CATEGORY)")
    keys = collections.defaultdict(dict)       # cat → key → count
    glob = collections.Counter()
    for c, k, n in data["keys"]:
        keys[int(c)][k] = int(n)
        glob[k] += int(n)
    brands = collections.defaultdict(dict)     # cat → brand → count
    for c, b, n in data["brands"]:
        brands[int(c)][b] = int(n)
    bd = collections.defaultdict(lambda: collections.defaultdict(dict))   # cat → brand → dkey → count
    for c, b, k, n in data["brand-details"]:
        bd[int(c)][b][k] = int(n)
    prices = collections.defaultdict(dict)     # cat → 整数価格 → 商品数
    for c, b, n in data["prices"]:
        prices[int(c)][int(b)] = int(n)

    rows = []

    def add(cls, cat, params, expect, same, why):
        q = {"category": str(cat)} if cat is not None else {}
        q.update(params)
        rows.append({"class": cls, "category": "" if cat is None else str(cat), "query": urllib.parse.urlencode(q),
                     "expect": expect, "same": same, "why": why})

    def per_category(cls, pick):
        """カテゴリごとに候補一つ(点数の高いもの) → 点数順に PER_CLASS 個。"""
        cands = [x for x in (pick(c) for c in cats) if x]
        for score, fn in sorted(cands, key=lambda x: -x[0])[:PER_CLASS]:
            fn()

    # K0 · K1 — 同じ SKU の色 × サイズ
    def cs_pick(lo, hi, cls):
        def pick(c):
            ks = keys[c]
            colors = [k[2:] for k in ks if k.startswith("c:")]
            sizes = [k[2:] for k in ks if k.startswith("s:")]
            best = None
            for col in colors:
                for sz in sizes:
                    n = ks.get(f"cs:{col}|{sz}", 0)
                    if lo <= n <= hi:
                        score = ks[f"c:{col}"] * ks[f"s:{sz}"]
                        if best is None or score > best[0] or (score == best[0] and (col, sz) < best[1:3]):
                            best = (score, col, sz, n)
            if not best:
                return None
            score, col, sz, n = best
            why = f"色 {col}({ks['c:' + col]:,}) × サイズ {sz}({ks['s:' + sz]:,}) 同じ SKU {n} · 全体 {glob['cs:' + col + '|' + sz]:,}"
            return score, lambda: add(cls, c, {"color": "^" + col, "size": "^" + sz}, str(n), "yes", why)
        return pick

    per_category("K0", cs_pick(0, 0, "K0"))
    per_category("K1", cs_pick(1, RARE, "K1"))

    # R1 — そのカテゴリでまれな色 · サイズ一つ(他ではありふれている — プランナーがキーの GIN を避ける)
    def r_pick(c):
        ks = keys[c]
        best = None
        for k, n in ks.items():
            if k[:2] in ("c:", "s:") and 1 <= n <= 5:
                score = glob[k] - n
                if best is None or score > best[0] or (score == best[0] and k < best[1]):
                    best = (score, k, n)
        if not best:
            return None
        score, k, n = best
        param = {"c:": "color", "s:": "size"}[k[:2]]
        return score, lambda: add("R1", c, {param: "^" + k[2:]}, str(n), "yes", f"{param} {k[2:]} このカテゴリ {n} · 全体 {glob[k]:,}")

    per_category("R1", r_pick)

    # D0 · D1 — ブランド(前方一致) × 詳細キー
    def d_pick(lo, hi, cls):
        def pick(c):
            dkeys = {k: n for k, n in keys[c].items() if k.startswith("d:")}
            if not dkeys:
                return None
            lows = sorted((b.lower(), b) for b in brands[c] if "|" not in b and not b.startswith("^"))
            keys_l = [x[0] for x in lows]
            best = None
            for lb, b in lows:
                i, j = bisect.bisect_left(keys_l, lb), bisect.bisect_left(keys_l, lb + "\uffff")
                pre = [x[1] for x in lows[i:j]]     # アプリの lower(brand) like '値%' — この名前で始まるブランドすべて
                nb_all = sum(brands[c][x] for x in pre)
                for dk, nd in dkeys.items():
                    n = sum(bd[c][x].get(dk, 0) for x in pre)
                    if lo <= n <= hi:
                        score = nb_all * nd
                        if best is None or score > best[0] or (score == best[0] and (b, dk) < best[1:3]):
                            best = (score, b, dk, n, nb_all)
            if not best:
                return None
            score, b, dk, n, nb_all = best
            name, value = dk[2:].split("=", 1)
            param = {"gender": "gender", "style": "style", "material": "material"}.get(name)
            if not param:
                return None
            why = f"ブランド {b}({nb_all:,}) × {name}={value}({dkeys[dk]:,}) {n}"
            return score, lambda: add(cls, c, {"brand": "^" + b, param: "^" + value}, str(n), "yes", why)
        return pick

    per_category("D0", d_pick(0, 0, "D0"))
    per_category("D1", d_pick(1, RARE, "D1"))

    # P0 · P1 — 価格 1単位の帯(正確な件数は 3. で数え直す)
    def p_pick(lo, hi, cls):
        def pick(c):
            ps = prices[c]
            if not ps:
                return None
            lo_p, hi_p = min(ps), max(ps)
            dense = sorted(ps, key=lambda b: (-ps[b], b))[0]          # 最も混んだ帯 — その近くほどプランナーが「多い」と見る
            best = None
            for b in range(lo_p, hi_p + 1):
                n = ps.get(b, 0)
                if lo <= n <= hi:
                    score = -abs(b - dense)
                    if best is None or score > best[0]:
                        best = (score, b, n)
            if not best:
                return None
            score, b, n = best
            why = f"価格 {b} 〜 {b}.99 · 範囲 {lo_p} 〜 {hi_p} · 混んだ帯 {dense}({ps[dense]:,})"
            return cat_size[c] + score, lambda: add(cls, c, {"lowPrice": str(b), "highPrice": f"{b}.99"}, "?", "yes", why)
        return pick

    per_category("P0", p_pick(0, 0, "P0"))
    per_category("P1", p_pick(1, 5, "P1"))

    # C — 対照群: 最も大きいカテゴリ三つのカテゴリだけ · 最もありふれたサイズ
    for c in cats[:3]:
        add("C", c, {}, str(min(cat_size[c], LIMIT)), "yes", f"カテゴリだけ {cat_size[c]:,}")
        sizes = sorted(((n, k) for k, n in keys[c].items() if k.startswith("s:")), reverse=True)
        if sizes:
            n, k = sizes[0]
            add("C", c, {"size": "^" + k[2:]}, str(min(n, LIMIT)), "yes", f"ありふれたサイズ {k[2:]} {n:,}")
    return rows, cats


# ── 3. 名前検索 · 価格の件数(クエリごとに上限) ─────────────────────────────────────────────────────────
def names_and_prices(data, rows, cats, cat_size):
    words, bigrams = collections.Counter(), collections.Counter()
    for (name,) in data["names"]:
        toks = re.findall(r"[a-z]{4,}", name.lower())
        words.update(set(toks))
        bigrams.update({f"{a} {b}" for a, b in zip(toks, toks[1:])})
    cand_w = sorted(words, key=lambda w: (-words[w], w))[:30]
    cand_b = sorted(bigrams, key=lambda w: (bigrams[w], w))[:60]
    rev = [f"{b} {a}" for a, b in (x.split() for x in sorted(bigrams, key=lambda w: (-bigrams[w], w))[:20])
           if f"{b} {a}" not in bigrams]
    terms = list(dict.fromkeys(cand_w + cand_b + rev))
    body = "".join(f"\\echo '@@ {i}'\n{capped(name_cond(t))}\n" for i, t in enumerate(terms))
    price_rows = [r for r in rows if r["class"] in ("P0", "P1")]
    for i, r in enumerate(price_rows):
        q = dict(urllib.parse.parse_qsl(r["query"]))
        low, high = q["lowPrice"], q["highPrice"]
        where = (f"p.status <> 'DELETED' and p.category_id = {int(q['category'])} and exists (select 1 from product.product_sku s "
                 f"join product.product_size z on z.skuproduct_id = s.skuproduct_id where s.product_id = p.product_id and z.price >= {low} "
                 f"and round(z.price * (100 - least(greatest(coalesce(s.discount, 0), 0), 100)) / 100, 2) between {low} and {high})")
        body += f"\\echo '@@ p{i}'\n{capped(where)}\n"
    got = tagged(psql("B", QUERY_TIMEOUT_MS, body))
    for i, r in enumerate(price_rows):
        n = got.get(f"p{i}")
        r["expect"] = "⏱" if n is None else str(n)
        r["why"] += " · 特集割引を除く"
    count = {t: got.get(str(i)) for i, t in enumerate(terms)}

    def add(cls, params, n, why, cat=None):
        q = {"category": str(cat)} if cat is not None else {}
        q.update(params)
        rows.append({"class": cls, "category": "" if cat is None else str(cat), "query": urllib.parse.urlencode(q),
                     "expect": "⏱" if n is None else str(n), "same": "no", "why": why})

    rare = [t for t in terms if count[t] is not None and 1 <= count[t] <= RARE]
    common = [t for t in cand_w if count[t] is not None and count[t] >= LIMIT]
    zero = [t for t in rev if count[t] == 0]
    for t in rare[:PER_CLASS]:
        add("N1", {"search": t}, count[t], "まれな名前")
    for t in common[:max(3, PER_CLASS // 2)]:
        add("NC", {"search": t}, count[t], "ありふれた名前")
    for t in zero[:max(3, PER_CLASS // 2)]:
        add("N0", {"search": t}, 0, "ありふれた二語を逆に — 0件")
    for t in [x for x in cand_b if count.get(x) is None][:3]:
        add("N1", {"search": t}, None, "件数の数えが上限を超えた")

    # NX — ありふれた語三つ × その語が最も少ない大きなカテゴリ
    body = ""
    pick = common[:3]
    for i, t in enumerate(pick):
        body += (f"\\echo '@@ x{i}'\nselect string_agg(category_id || ':' || n, ',') from (select p.category_id, count(*) n from product.product p "
                 f"where {name_cond(t)} group by 1) s;\n")
    if body:
        lines = psql("C", AGG_TIMEOUT_MS, body)
        cur = None
        for line in lines:
            if line.startswith("@@ x"):
                cur = int(line[4:])
                continue
            if cur is None or not re.fullmatch(r"[0-9:,]*", line.strip()):
                continue
            per = {int(a): int(b) for a, b in (x.split(":") for x in line.strip().split(",") if x)}
            t = pick[cur]
            c = min(cats, key=lambda c: (per.get(c, 0), -c))
            add("NX", {"search": t}, per.get(c, 0), f"ありふれた名前 × その名前が最も少ないカテゴリ {c}({cat_size[c]:,}個中 {per.get(c, 0):,})", c)
            cur = None


def main():
    hhmm = ENV.get("UTC_HHMM") or datetime.datetime.now(datetime.timezone.utc).strftime("%H%M")
    if not re.fullmatch(r"[0-9]{4}", hhmm):
        die(f"UTC_HHMM の形: [{hhmm}]")
    if 245 <= int(hhmm) <= 515:
        die("バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC)だ — 避けてやり直す")
    print(f">>> 集計(読むだけ · 商品表を二回 — 数分) · クエリ上限 {AGG_TIMEOUT_MS}ms", flush=True)
    data = aggregate()
    rows, cats = build(data)
    print(f">>> 名前 · 価格の件数(クエリごとに上限 {QUERY_TIMEOUT_MS}ms)", flush=True)
    names_and_prices(data, rows, cats, {int(c): int(n) for c, n in data["categories"]})
    out = os.path.join(OUT_DIR, "limit-set.tsv")
    with open(out, "w", encoding="utf-8") as fh:
        fh.write("id\tclass\tcategory\texpect\tsame\tquery\twhy\n")
        for i, r in enumerate(rows, 1):
            fh.write(f"L{i:03d}\t{r['class']}\t{r['category']}\t{r['expect']}\t{r['same']}\t{r['query']}\t{r['why']}\n")
    by = collections.Counter(r["class"] for r in rows)
    print(">>> " + " · ".join(f"{k} {by[k]}" for k in ("K0", "K1", "R1", "D0", "D1", "P0", "P1", "N1", "NC", "N0", "NX", "C") if by[k]))
    print(f">>> {len(rows)}個 → {out}  (expect 1001 = それ以上 · ⏱ = 数えが上限を超えた)")


if __name__ == "__main__":
    main()
