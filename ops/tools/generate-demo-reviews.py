#!/usr/bin/env python3
"""レビューの大量生成器 — デモ商品(ops/44)にレビュー · いいねを積む(docs/122).

なぜ: 商品 · ユーザー · 注文は大量に入れて測ったが、レビューが多く溜まった状態は測ったことがない — レビュー一覧(ページ分けなし) · レビューの書き込み ·
毎日の評価照合がレビュー数でどうなるかを見るデータがなかった。

何を作るか:

  users.users          投稿者 — **ログインできない**アカウント(enabled=false · パスワード NULL)、メール rv<番号>@demo.invalid
  users.review_style   レビューごとに一つ(レビューが指す — rstyle_id は一意)
  users.review         レビュー — 商品は ops/44 の生成範囲だけ
  users.review_like    いいね — 投稿者アカウント同士(自分のレビューは除く)
  product.product      評価だけ(--rating-sql) — レビュー平均に合わせ、元の値は demo_seed.review_rating_backup に残す

外部ライブラリはない。**psql スクリプトを stdout に出す** — ops/77-bulk-reviews.sh が PostgreSQL Pod の psql に流し込む。

規則:

  · id       予約区間 — 投稿者 [60 億, 70 億) · レビューとスタイル [90 億, 95 億) · いいね [95 億, 100 億)。アプリの TSID(約 10^18) · デモユーザー(70 億 〜) ·
             デモ注文(80 億 〜)と重ならない。purge は区間**かつ** created_by の印の行だけを消す。
  · 商品     人気順位 → 商品 id は k6 の PRODUCT_PICK=zipf と同じ順列(ops/k6/product-pick.js) — k6 がよく読む商品にレビューも多い。
             順位ごとに 1/(順位)^ZIPF で配り、商品あたりの上限を超えた分は残りの商品に配り直す。合計は --reviews とちょうど同じ。
  · はしご   最も売れない順位の五商品にちょうど 0 · 10 · 100 · 1,000 · 上限 個 — レビュー数に応じた応答時間を測る場所。
  · 投稿者   一商品の中で重ならない((user_id, product_id) 一意 — V18)。だから上限 ≤ 投稿者数。
  · 登録日   2 年より前 — UserReplicationReconciler は直近 7 日に変わったユーザーのイベントを書き直す。user-created イベントは作らない
             (ログインできないのでクーポン · チャットの複製は要らない).
  · 再実行しても同じ — ステージング表に COPY してから ON CONFLICT DO NOTHING。束ごとにシードは固定(CHUNK を変えない限り)。

使い方(ふつうは ops/77-bulk-reviews.sh が呼ぶ):

    ./ops/tools/generate-demo-reviews.py --estimate
    ./ops/tools/generate-demo-reviews.py --reviewers-sql > reviewers.sql
    ./ops/tools/generate-demo-reviews.py --chunk-index 0 > chunk0.sql
    ./ops/tools/generate-demo-reviews.py --ladder
    ./ops/tools/generate-demo-reviews.py --rating-sql export|head|tail|restore
    ./ops/tools/generate-demo-reviews.py --purge

人気順位 → 商品 id は k6 の zipf と同じ順列。psql スクリプトを stdout に出し、ops/77 が PostgreSQL Pod の psql に流し込む。
"""
from __future__ import annotations

import argparse
import math
import random
import sys
from bisect import bisect_right
from datetime import datetime, timedelta, timezone
from itertools import accumulate

# 予約区間 [始め, 終わり)
REVIEWER_LO, REVIEWER_HI = 6_000_000_000, 7_000_000_000
REVIEW_LO, REVIEW_HI = 9_000_000_000, 9_500_000_000
LIKE_LO, LIKE_HI = 9_500_000_000, 10_000_000_000
LIKE_SLOTS = 8                        # レビュー一つのいいね id の枠 — 多くて 7 個
MARK = "demo-review-generator"        # created_by — purge がこの印の行だけを消す
DOMAIN = "demo.invalid"               # RFC 2606 — メールはどこにも行かない
LADDER = [0, 10, 100, 1000]           # 最後の段は上限(--cap)
REVIEW_MAX_DAYS = 730
# 実測(PG16、レビュー 40 万 · いいね 20 万 — 2026-12-16 ローカルコンテナ): レビュー + スタイル + インデックス · いいね + インデックス。WAL は 514MB(データの約 1.9 倍)。
BYTES_PER_REVIEW, BYTES_PER_LIKE, WAL_RATIO = 590, 160, 1.9

SIZES = ["S", "M", "L", "XL", "FREE"]
FITS = ["Small", "True to size", "True to size", "True to size", "Large"]   # フロントの Select.jsx の FIT_LABEL_KEYS
COLORS = ["#1f2937", "#f8fafc", "#b91c1c", "#1d4ed8", "#15803d", "#a16207", "#6b21a8", "#d6d3d1"]

# 文のひな形 — 評価が高い側 · 低い側
GOOD = {
    "ko": ["생각했던 것보다 훨씬 마음에 듭니다.", "배송이 빨라서 좋았어요.", "사진과 색이 거의 같습니다.", "선물로 샀는데 받은 분이 좋아했어요.",
           "마감이 깔끔하고 튼튼해 보입니다.", "가격을 생각하면 아주 만족합니다.", "매일 쓰고 있는데 아직 문제가 없어요.", "다음에도 같은 걸로 살 생각입니다."],
    "ja": ["思っていたよりずっと気に入りました。", "配送が早くて助かりました。", "写真とほぼ同じ色です。", "贈り物にしたら喜んでもらえました。",
           "仕上げがきれいで丈夫そうです。", "この価格ならとても満足です。", "毎日使っていますが今のところ問題ありません。", "次も同じものを買うつもりです。"],
}
BAD = {
    "ko": ["기대한 것과는 조금 달랐습니다.", "포장이 찌그러져서 왔어요.", "색이 사진보다 어둡습니다.", "며칠 쓰니 흠집이 눈에 띕니다.",
           "설명서가 부족해서 헤맸어요.", "가격에 비하면 아쉽습니다."],
    "ja": ["期待していたものとは少し違いました。", "箱がへこんで届きました。", "写真より色が暗いです。", "数日で傷が目立ってきました。",
           "説明書が足りなくて迷いました。", "価格のわりに惜しいです。"],
}

USER_COLS = ("user_id, username, email, password, name, enabled, email_verified, account_non_expired, account_non_locked, "
             "credentials_non_expired, is_two_factor_enabled, sign_up_method, created_at, updated_at, version, created_by")
STYLE_COLS = "rstyle_id, color, created_at, updated_at, version, created_by"
REVIEW_COLS = ("review_id, rstyle_id, user_id, product_id, rating, review, size, fit, images, created_at, updated_at, "
               "version, created_by")
LIKE_COLS = "like_id, review_id, user_id, created_at"


def csv_field(v) -> str:
    """COPY … (FORMAT csv) の一欄 — None は空欄(NULL)、文字列は引用符で。"""
    if v is None:
        return ""
    if isinstance(v, bool):
        return "t" if v else "f"
    if isinstance(v, int):
        return str(v)
    if isinstance(v, datetime):
        return v.isoformat(sep=" ", timespec="seconds")
    return '"' + str(v).replace('"', '""') + '"'


def csv_line(values) -> str:
    return ",".join(csv_field(v) for v in values)


def multiplier(n: int) -> int:
    """ops/k6/product-pick.js  の multiplier と同じ値 — 試験が二つを突き合わせる。"""
    a = 2654435761 % n or 1
    while math.gcd(a, n) != 1:
        a = (a + 1) % n or 1
    return a


def allocate(total: int, k: int, cap: int, s: float) -> list[int]:
    """順位 0 … k-1 に total 個を 1/(順位+1)^s で配る — 上限を超える上位は上限で止め、残りを後ろに配り直す。"""
    if total > k * cap:
        sys.exit(f"レビュー {total:,} 個は商品 {k:,} 個 × 上限 {cap:,} に収まらない — PRODUCT_SHARE · PER_PRODUCT_CAP を上げる")
    if k == 0:
        return []
    w = [1.0 / (r + 1) ** s for r in range(k)]
    rest_w, left, m = math.fsum(w), total, 0
    while m < k and left * w[m] / rest_w > cap:
        left -= cap
        rest_w -= w[m]
        m += 1
    counts = [cap] * m + [min(cap, int(left * x / rest_w)) for x in w[m:]]
    short = total - sum(counts)       # 切り捨てで残った分 — 上位から一つずつ
    while short > 0:
        for r in range(m, k):
            if short == 0:
                break
            if counts[r] < cap:
                counts[r] += 1
                short -= 1
    return counts


class Plan:
    """商品ごとのレビュー数 — 引数だけで決まる(束をどう分けて呼んでも同じ)。"""

    def __init__(self, a):
        n = a.products
        mul, add = multiplier(n), n // 3
        self.a = a
        self.pid = lambda rank: a.product_offset + 1 + (rank * mul + add) % n
        steps = LADDER + [a.cap]
        self.ladder = [(self.pid(n - 1 - i), c) for i, c in enumerate(steps)]   # 順位のいちばん最後の五つ
        k = min(n - len(steps), round(n * a.share))
        rest = a.reviews - sum(steps)
        self.counts = allocate(rest, k, a.cap, a.zipf)
        self.sizes = steps + self.counts
        self.ends = list(accumulate(self.sizes))

    def product(self, slot: int) -> int:
        return self.ladder[slot][0] if slot < len(self.ladder) else self.pid(slot - len(self.ladder))

    def reviewed_products(self) -> int:
        return sum(1 for c in self.sizes if c > 0)


def check_args(a) -> None:
    steps = sum(LADDER) + a.cap
    for name, v in (("--reviews", a.reviews), ("--products", a.products), ("--reviewers", a.reviewers),
                    ("--cap", a.cap), ("--chunk", a.chunk)):
        if v <= 0:
            sys.exit(f"{name} は 1 以上")
    if a.cap <= LADDER[-1]:
        sys.exit(f"--cap は {LADDER[-1]} より大きく(計測のはしごの最後の段)")
    if a.cap > a.reviewers:
        sys.exit(f"商品あたりの上限 {a.cap:,} > 投稿者 {a.reviewers:,} — 一人は一商品にレビュー一つ(V18)なので投稿者のほうが多くなければならない")
    if a.reviews < steps:
        sys.exit(f"--reviews は計測のはしごの合計 {steps:,} 以上")
    if not 0 < a.share <= 1 or a.zipf <= 0 or not 0 <= a.likes <= 3:
        sys.exit("0 < --share ≤ 1 · --zipf > 0 · 0 ≤ --likes ≤ 3")
    if a.products <= len(LADDER) + 1:
        sys.exit("--products が少なすぎる")
    if a.reviewers > REVIEWER_HI - REVIEWER_LO or a.reviews > min(REVIEW_HI - REVIEW_LO, (LIKE_HI - LIKE_LO) // LIKE_SLOTS):
        sys.exit("予約 id 区間を超える")
    if a.product_offset < 0 or a.product_offset + a.products >= REVIEWER_LO:
        sys.exit("--product-offset · --products がおかしい(ops/44 の ID_OFFSET · PRODUCTS)")


def text(rng: random.Random, rating: int) -> str:
    lang = "ko" if rng.random() < 0.6 else "ja"
    pool = (GOOD if rating >= 4 else BAD)[lang]
    out = " ".join(rng.sample(pool, rng.randint(2, len(pool))))
    return out[:300]


def build_chunk(a, plan: Plan, now: datetime):
    """この束の(スタイル、レビュー、いいね)の行。"""
    start = a.chunk_index * a.chunk
    if a.chunk_index < 0 or start >= a.reviews:
        sys.exit(f"--chunk-index {a.chunk_index} は範囲外だ(束の数 {(a.reviews + a.chunk - 1) // a.chunk})")
    rng = random.Random(a.seed * 1_000_003 + a.chunk_index)
    styles, reviews, likes = [], [], []
    slot, prev = -1, None
    for g in range(start, min(start + a.chunk, a.reviews)):
        s = bisect_right(plan.ends, g) if prev is None or g >= plan.ends[slot] else slot
        if s != slot or prev is None:
            slot = s
            prev = plan.ends[slot] - plan.sizes[slot]
            pid = plan.product(slot)
            by_product = random.Random(a.seed * 7_368_787 + pid)   # 商品ごとに固定 — 束が分かれても投稿者が重ならない
            base, mean = by_product.randrange(a.reviewers), by_product.uniform(2.8, 4.8)
        author = (base + g - prev) % a.reviewers
        rating = min(5, max(1, round(rng.gauss(mean, 0.9))))
        created = (now - timedelta(days=rng.uniform(1, REVIEW_MAX_DAYS))).replace(microsecond=0)
        rid = REVIEW_LO + g
        styles.append([rid, rng.choice(COLORS), created, created, 0, MARK])
        reviews.append([rid, rid, REVIEWER_LO + author, pid, rating, text(rng, rating), rng.choice(SIZES), rng.choice(FITS),
                        "{}", created, created, 0, MARK])
        p, t = a.likes / (1 + a.likes), 0   # 幾何分布 — 平均 a.likes
        while t < min(LIKE_SLOTS - 1, a.reviewers - 1) and rng.random() < p:
            liked = min(now, created + timedelta(days=rng.uniform(0, 30))).replace(microsecond=0)
            likes.append([LIKE_LO + g * LIKE_SLOTS + t, rid, REVIEWER_LO + (author + 1 + t) % a.reviewers, liked])
            t += 1
    return styles, reviews, likes


def copy_block(w, stage: str, table: str, cols: str, rows) -> None:
    w(f"CREATE TEMP TABLE {stage} (LIKE {table} INCLUDING DEFAULTS) ON COMMIT DROP;\n")
    w(f"COPY {stage} ({cols}) FROM stdin WITH (FORMAT csv);\n")
    for r in rows:
        w(csv_line(r) + "\n")
    w("\\.\n")


def begin(w, title: str) -> None:
    w(f"-- generate-demo-reviews: {title}\n\\set ON_ERROR_STOP on\nBEGIN;\nSET LOCAL synchronous_commit = off;\n")


def prefixed(alias: str, cols: str) -> str:
    return ", ".join(f"{alias}.{c.strip()}" for c in cols.split(","))


def emit_reviewers(a, out) -> None:
    w = out.write
    rng = random.Random(a.seed)
    now = utcnow()
    begin(w, f"投稿者 {a.reviewers} 名 — ログインできないアカウント")
    rows = []
    for i in range(a.reviewers):
        joined = (now - timedelta(days=rng.uniform(REVIEW_MAX_DAYS + 1, REVIEW_MAX_DAYS + 365))).replace(microsecond=0)
        rows.append([REVIEWER_LO + i, f"rv{i:07d}", f"rv{i:07d}@{DOMAIN}", None, f"レビュアー{i:07d}", False, True, True, True, True,
                     False, "email", joined, joined, 0, MARK])
    copy_block(w, "demo_reviewer_stage", "users.users", USER_COLS, rows)
    w(f"INSERT INTO users.users ({USER_COLS}, role_id)\n"
      f"SELECT {USER_COLS}, (SELECT role_id FROM users.roles WHERE role_name = 'ROLE_USER') FROM demo_reviewer_stage\n"
      "ON CONFLICT DO NOTHING;\nCOMMIT;\n")


def emit_chunk(a, out) -> None:
    styles, reviews, likes = build_chunk(a, Plan(a), utcnow())
    w = out.write
    begin(w, f"束 {a.chunk_index} — レビュー {len(reviews)} · いいね {len(likes)}")
    copy_block(w, "demo_style_stage", "users.review_style", STYLE_COLS, styles)
    copy_block(w, "demo_review_stage", "users.review", REVIEW_COLS, reviews)
    copy_block(w, "demo_like_stage", "users.review_like", LIKE_COLS, likes)
    # スタイルが先(レビューが指す)。いいねは実際に入ったデモのレビューにだけ — すでにあるもの(再実行)は飛ばす。
    w(f"INSERT INTO users.review_style ({STYLE_COLS}) SELECT {STYLE_COLS} FROM demo_style_stage ON CONFLICT DO NOTHING;\n")
    w(f"INSERT INTO users.review ({REVIEW_COLS}) SELECT {REVIEW_COLS} FROM demo_review_stage ON CONFLICT DO NOTHING;\n")
    w(f"INSERT INTO users.review_like ({LIKE_COLS}) SELECT {prefixed('l', LIKE_COLS)} FROM demo_like_stage l\n"
      f"  JOIN users.review r ON r.review_id = l.review_id AND r.created_by = '{MARK}'\nON CONFLICT DO NOTHING;\nCOMMIT;\n")


def emit_purge(a, out) -> None:
    """user DB — 束ごとにコミット。レビューを消すといいね(お客様が押したものも)は外部キーが一緒に消す。レビュー → スタイル → 投稿者。"""
    w = out.write
    w(f"-- generate-demo-reviews: 削除 — created_by '{MARK}' のものだけ\n\\set ON_ERROR_STOP on\n")
    step = 200_000
    ranges = [(b, b + step - 1) for b in range(REVIEW_LO, REVIEW_LO + a.reviews, step)]
    ranges.append((ranges[-1][1] + 1, REVIEW_HI - 1))   # もっと大きい値で入れた残り
    for lo, hi in ranges:
        w(f"BEGIN;\nDELETE FROM users.review WHERE review_id BETWEEN {lo} AND {hi} AND created_by = '{MARK}';\n"
          f"DELETE FROM users.review_style WHERE rstyle_id BETWEEN {lo} AND {hi} AND created_by = '{MARK}';\nCOMMIT;\n")
    w(f"DELETE FROM users.users WHERE user_id BETWEEN {REVIEWER_LO} AND {REVIEWER_HI - 1} AND created_by = '{MARK}' "
      f"AND email LIKE 'rv%@{DOMAIN}';\n")
    w("VACUUM ANALYZE users.review;\nVACUUM ANALYZE users.review_style;\nVACUUM ANALYZE users.review_like;\nVACUUM ANALYZE users.users;\n")


def emit_rating(a, part: str, out) -> None:
    """評価 — user DB の平均(export)を catalog DB へ(head + その CSV + tail)。値は照合(ReviewRatingReconciler)が送るものと同じ。"""
    w = out.write
    lo, hi = a.product_offset + 1, a.product_offset + a.products
    if part == "export":
        w("COPY (SELECT product_id, avg(rating)::real FROM users.review WHERE product_id IN "
          f"(SELECT product_id FROM users.review WHERE review_id BETWEEN {REVIEW_LO} AND {REVIEW_HI - 1} AND created_by = '{MARK}') "
          "GROUP BY product_id) TO STDOUT WITH (FORMAT csv)")
    elif part == "head":
        begin(w, "評価を合わせる")
        w("CREATE SCHEMA IF NOT EXISTS demo_seed;\n"
          "CREATE TABLE IF NOT EXISTS demo_seed.review_rating_backup (product_id bigint PRIMARY KEY, rating real NOT NULL);\n"
          "CREATE TEMP TABLE demo_rating_stage (product_id bigint PRIMARY KEY, rating real NOT NULL) ON COMMIT DROP;\n"
          "COPY demo_rating_stage FROM stdin WITH (FORMAT csv);\n")
    elif part == "tail":
        # 元の評価は最初の一度だけ残す — 再実行時はもう変わった値なので上書きしない
        w("\\.\n"
          f"DELETE FROM demo_rating_stage WHERE product_id NOT BETWEEN {lo} AND {hi};\n"
          "INSERT INTO demo_seed.review_rating_backup SELECT p.product_id, p.rating FROM product.product p "
          "JOIN demo_rating_stage s USING (product_id) ON CONFLICT DO NOTHING;\n"
          "UPDATE product.product p SET rating = s.rating FROM demo_rating_stage s "
          "WHERE p.product_id = s.product_id AND p.rating IS DISTINCT FROM s.rating;\nCOMMIT;\n")
    else:
        begin(w, "評価を戻す")
        w("CREATE SCHEMA IF NOT EXISTS demo_seed;\n"
          "CREATE TABLE IF NOT EXISTS demo_seed.review_rating_backup (product_id bigint PRIMARY KEY, rating real NOT NULL);\n"
          "UPDATE product.product p SET rating = b.rating FROM demo_seed.review_rating_backup b "
          "WHERE p.product_id = b.product_id AND p.rating IS DISTINCT FROM b.rating;\n"
          "DROP TABLE demo_seed.review_rating_backup;\nDROP SCHEMA demo_seed;\nCOMMIT;\n")


def estimate(a) -> None:
    plan = Plan(a)
    likes = int(a.reviews * a.likes)
    size = (a.reviews * BYTES_PER_REVIEW + likes * BYTES_PER_LIKE) / 1e9
    print(f"レビュー {a.reviews:,} 個 · いいね 約 {likes:,} · 投稿者 {a.reviewers:,} 名 · 束 {(a.reviews + a.chunk - 1) // a.chunk} 個")
    print(f"レビューが付く商品 {plan.reviewed_products():,} 個(上限 {a.cap:,} に届いた商品 {sum(1 for c in plan.sizes if c == a.cap):,}) "
          "= 毎日の評価照合の catalog 呼び出し回数")
    print(f"商品 id {a.product_offset + 1} … {a.product_offset + a.products} · レビュー id {REVIEW_LO} … {REVIEW_LO + a.reviews - 1}")
    print(f"容量(実測 {BYTES_PER_REVIEW} B/レビュー · {BYTES_PER_LIKE} B/いいね、インデックス込み) ≈ {size:.2f} GB · 投入中の WAL ≈ {size * WAL_RATIO:.1f} GB")


def utcnow() -> datetime:
    return datetime.now(timezone.utc).replace(tzinfo=None)


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--reviews", type=int, default=4_000_000, help="レビュー数(はしごを含む)")
    ap.add_argument("--products", type=int, default=2_000_000, help="デモ商品の数(ops/44 の PRODUCTS)")
    ap.add_argument("--product-offset", type=int, default=1_000_000, help="デモ商品 id の始まり(ops/44 の ID_OFFSET)")
    ap.add_argument("--share", type=float, default=0.3, help="レビューが付く商品の割合")
    ap.add_argument("--cap", type=int, default=5000, help="商品あたりのレビュー上限 — はしごの最後の段")
    ap.add_argument("--reviewers", type=int, default=20_000, help="投稿者数(上限以上)")
    ap.add_argument("--likes", type=float, default=0.5, help="レビューあたりの平均いいね")
    ap.add_argument("--zipf", type=float, default=1.0, help="偏り — ops/53 の ZIPF と同じ意味")
    ap.add_argument("--chunk", type=int, default=50_000, help="一トランザクションのレビュー数")
    ap.add_argument("--seed", type=int, default=122)
    what = ap.add_mutually_exclusive_group(required=True)
    what.add_argument("--estimate", action="store_true", help="行数 · 容量 · 照合の呼び出し回数")
    what.add_argument("--reviewers-sql", action="store_true", help="投稿者アカウントの SQL(user DB)")
    what.add_argument("--chunk-index", type=int, help="この束の SQL(user DB、0 から)")
    what.add_argument("--ladder", action="store_true", help="計測のはしご — '商品id レビュー数' の五行")
    what.add_argument("--rating-sql", choices=["export", "head", "tail", "restore"], help="評価を合わせる · 戻す")
    what.add_argument("--purge", action="store_true", help="削除 SQL(user DB)")
    a = ap.parse_args()
    check_args(a)
    if a.estimate:
        estimate(a)
    elif a.reviewers_sql:
        emit_reviewers(a, sys.stdout)
    elif a.chunk_index is not None:
        emit_chunk(a, sys.stdout)
    elif a.ladder:
        for pid, n in Plan(a).ladder:
            print(pid, n)
    elif a.rating_sql:
        emit_rating(a, a.rating_sql, sys.stdout)
    else:
        emit_purge(a, sys.stdout)


if __name__ == "__main__":
    main()
