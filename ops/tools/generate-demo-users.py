#!/usr/bin/env python3
"""本番デモ · 負荷試験用のユーザー大量生成器 — 実際にログインできるアカウントを作る(docs/79)。

何を作るか(一人あたり):

  users.users              ログインできる行 — enabled、BCrypt($2a$10$) ハッシュ、ROLE_USER、2FA オフ
  users.shipping_address   既定の配送先一つ(任意、既定オン) — すぐ注文を試せるように
  users.outbox_event       user-created イベント(任意、既定オン) — 同じトランザクションで。ウェルカムクーポン(coupon) · チャット会員(chat)
                           の複製はこれで作られる。外すと docs/47 の事故(イベントのないユーザー)を手で作るのと同じだ。

外部ライブラリはない。**psql スクリプトを stdout に出す** — ops/48-bulk-users.sh が PostgreSQL ポッドの psql に流し込む。
DB パスワード · port-forward · psycopg2 は不要で、パスワードハッシュは引数ではなく環境変数(DEMO_PASSWORD_HASH)で受け取る。

規則(アプリに合わせたもの — docs/79 §2):

  · id      予約範囲 [--id-offset, --id-offset + --users)。アプリの TSID(約 10^18)とは重ならない。purge はこの範囲だけを消す。
  · メール  demo<番号>@demo.invalid — 小文字(ログイン照会は完全一致)、.invalid(RFC 2606)なのでメールはどこにも届かない。
            purge は範囲**かつ**このドメインの行だけを消す — 範囲を誤って指定しても実ユーザーは消さない。
  · 加入日  8 日 ~ 2 年前の間に散らす。UserReplicationReconciler は毎日「直近 7 日の加入者」のイベントを書き直す —
            現在時刻で入れると翌日に数十万件が一斉に再送される。
  · アウトボックス  STARTED で入れる — user-service のポーラーが送る(UserOutboxHelper と同じ)。created_at は現在 —
            月パーティションがある範囲。
  · 再実行しても同じ — ステージング表に COPY した後 ON CONFLICT DO NOTHING で入れる。イベントは実際に入った
            ユーザーの分だけを書く(既存ユーザーに二つ目の user-created を作らない)。

使い方(普通は ops/48-bulk-users.sh が呼ぶ):

    DEMO_PASSWORD_HASH='$2a$10$…' ./ops/tools/generate-demo-users.py --users 100000 --chunk-index 0 > chunk0.sql
    ./ops/tools/generate-demo-users.py --users 100000 --estimate
    ./ops/tools/generate-demo-users.py --users 100000 --purge          # users DB 用の削除 SQL
    ./ops/tools/generate-demo-users.py --users 100000 --purge-replicas coupon|chat

ops/48 が PostgreSQL Pod の psql に流し込む。id は予約範囲、メールは demo<番号>@demo.invalid、加入日は 8 日〜2 年前に散らす。
"""
from __future__ import annotations

import argparse
import json
import os
import random
import re
import sys
import uuid
from datetime import datetime, timedelta, timezone

DOMAIN = "demo.invalid"
DEFAULT_OFFSET = 7_000_000_000
# アプリの TSID は (2020 年以降のミリ秒 << 22) — 今は約 10^18。予約範囲はそれよりずっと小さくなければならない。
TSID_FLOOR = 1 << 40
# users.users の列の長さ(V2) — username varchar(20), email varchar(50), name varchar(20)
USERNAME_MAX, EMAIL_MAX, NAME_MAX = 20, 50, 20
# UserReplicationReconciler の窓(7 日)より前でなければならない — 1 日の余裕をさらに置く。
MIN_AGE_DAYS, MAX_AGE_DAYS = 8, 730
# 実測(ローカル PG16、2 万人 — 2026-10-08): ユーザー + インデックス + 配送先 + アウトボックス行 — docs/79 §3。estimate が使う。
BYTES_PER_USER = 1012

KO_FAMILY = ["김", "이", "박", "최", "정", "강", "조", "윤", "장", "임", "한", "오", "서", "신", "권", "황"]
KO_GIVEN = ["민준", "서연", "도윤", "하은", "시우", "지유", "주원", "서윤", "예준", "지민", "하준", "수아", "지호", "채원",
            "건우", "다은", "유준", "소윤", "현우", "예린"]
JA_FAMILY = ["佐藤", "鈴木", "高橋", "田中", "伊藤", "渡辺", "山本", "中村", "小林", "加藤", "吉田", "山田"]
JA_GIVEN = ["蓮", "陽翔", "湊", "結菜", "陽葵", "凛", "大和", "芽依", "悠真", "葵", "樹", "さくら"]
KO_CITIES = [("서울특별시", "강남구", "06"), ("서울특별시", "마포구", "04"), ("부산광역시", "해운대구", "48"),
             ("인천광역시", "연수구", "21"), ("대구광역시", "수성구", "42"), ("경기도", "성남시 분당구", "13"),
             ("경기도", "수원시 영통구", "16"), ("광주광역시", "서구", "61"), ("대전광역시", "유성구", "34")]
KO_ROADS = ["테헤란로", "월드컵북로", "해운대로", "컨벤시아대로", "달구벌대로", "판교역로", "광교중앙로", "상무대로", "대학로"]
JA_CITIES = [("東京都", "渋谷区", "150"), ("東京都", "新宿区", "160"), ("大阪府", "大阪市北区", "530"),
             ("神奈川県", "横浜市西区", "220"), ("愛知県", "名古屋市中村区", "450"), ("福岡県", "福岡市博多区", "812")]
JA_STREETS = ["道玄坂", "西新宿", "梅田", "みなとみらい", "名駅", "博多駅前"]

USER_COLS = ("user_id, username, email, password, name, enabled, email_verified, account_non_expired, account_non_locked, "
             "credentials_non_expired, is_two_factor_enabled, account_expiry_date, credentials_expiry_date, "
             "sign_up_method, created_at, version")
ADDR_COLS = ("shipping_address_id, user_id, active, firstname, lastname, phone_number, address1, address2, city, state, "
             "zip_code, country, created_at, version")


def csv_field(v) -> str:
    """COPY … (FORMAT csv) の一欄。None は空欄(= NULL)、文字列は引用符で囲みカンマ · 改行 · 引用符に安全にする。"""
    if v is None:
        return ""
    if isinstance(v, bool):
        return "t" if v else "f"
    if isinstance(v, (int,)):
        return str(v)
    s = str(v)
    return '"' + s.replace('"', '""') + '"'


def csv_line(values) -> str:
    return ",".join(csv_field(v) for v in values)


def ident(n: int, width: int) -> str:
    return f"{n:0{width}d}"


def person(rng: random.Random, n: int, width: int) -> dict:
    """一人分 — 韓国 · 日本 7:3。ニックネームは番号を付けて重ならないように(チャット · レビュー画面で区別される)。"""
    tag = ident(n, width)
    if rng.random() < 0.7:
        family, given = rng.choice(KO_FAMILY), rng.choice(KO_GIVEN)
        city, district, zip_prefix = rng.choice(KO_CITIES)
        road = rng.choice(KO_ROADS)
        return {
            "nickname": f"{family}{given}{tag}"[:NAME_MAX],
            "firstname": given, "lastname": family, "country": "KR",
            "phone": f"010-{rng.randint(1000, 9999)}-{rng.randint(1000, 9999)}",
            "address1": f"{district} {road} {rng.randint(1, 400)}",
            "address2": f"{rng.randint(1, 30)}층 {rng.randint(1, 20)}호",
            "city": district, "state": city, "zip": f"{zip_prefix}{rng.randint(100, 999)}",
        }
    family, given = rng.choice(JA_FAMILY), rng.choice(JA_GIVEN)
    pref, city, zip_prefix = rng.choice(JA_CITIES)
    return {
        "nickname": f"{family}{given}{tag}"[:NAME_MAX],
        "firstname": given, "lastname": family, "country": "JP",
        "phone": f"090-{rng.randint(1000, 9999)}-{rng.randint(1000, 9999)}",
        "address1": f"{city}{rng.choice(JA_STREETS)}{rng.randint(1, 5)}-{rng.randint(1, 30)}-{rng.randint(1, 20)}",
        "address2": f"{rng.randint(101, 1505)}号室",
        "city": city, "state": pref, "zip": f"{zip_prefix}-{rng.randint(1000, 9999)}",
    }


def check_args(a) -> None:
    if a.users <= 0:
        sys.exit("--users は 1 以上")
    if a.id_offset <= 0 or a.id_offset + a.users >= TSID_FLOOR:
        sys.exit(f"--id-offset の範囲がアプリの TSID と重なり得る: [{a.id_offset}, {a.id_offset + a.users}) — {TSID_FLOOR} 未満でなければならない")
    width = len(str(a.users - 1)) if a.users > 1 else 1
    width = max(width, 7)
    if len(f"demo{'9' * width}") > USERNAME_MAX or len(f"demo{'9' * width}@{DOMAIN}") > EMAIL_MAX:
        sys.exit("ユーザー数が多すぎて username · email の長さ制限を超える")
    a.width = width


def chunk_range(a) -> tuple[int, int]:
    start = a.chunk_index * a.chunk
    if start >= a.users:
        sys.exit(f"--chunk-index {a.chunk_index} は範囲外だ(バッチ数 {(a.users + a.chunk - 1) // a.chunk})")
    return start, min(start + a.chunk, a.users)


def emit_chunk(a, out) -> None:
    pw_hash = os.environ.get("DEMO_PASSWORD_HASH", "")
    # アプリは接頭辞なしの BCryptPasswordEncoder(強度 10)だ — {bcrypt} 接頭辞や別の強度だとログインできない。
    if not re.fullmatch(r"\$2[aby]\$10\$[./A-Za-z0-9]{53}", pw_hash):
        sys.exit("DEMO_PASSWORD_HASH が $2a$10$ BCrypt ハッシュではない(アプリの BCryptPasswordEncoder と同じでないとログインできない)")
    start, end = chunk_range(a)
    # チャンクごとにシードを固定 — 続けて入れても(resume)同じ番号は同じ人になる。
    rng = random.Random(a.seed * 1_000_003 + a.chunk_index)
    now = datetime.now(timezone.utc).replace(tzinfo=None)
    expiry = (now + timedelta(days=365)).date().isoformat()

    w = out.write
    w(f"-- generate-demo-users: バッチ {a.chunk_index} — ユーザー {a.id_offset + start} … {a.id_offset + end - 1}\n")
    w("\\set ON_ERROR_STOP on\nBEGIN;\n")
    w("SET LOCAL synchronous_commit = off;\n")
    # 同名の一時表がセッションに残っていてもよいように — トランザクションが終われば消える。
    w(f"CREATE TEMP TABLE demo_user_stage (LIKE users.users INCLUDING DEFAULTS) ON COMMIT DROP;\n")
    w(f"CREATE TEMP TABLE demo_addr_stage (LIKE users.shipping_address INCLUDING DEFAULTS) ON COMMIT DROP;\n")
    w(f"COPY demo_user_stage ({USER_COLS}) FROM stdin WITH (FORMAT csv);\n")
    people = []
    for i in range(start, end):
        uid = a.id_offset + i
        tag = ident(i, a.width)
        p = person(rng, i, a.width)
        created = now - timedelta(days=rng.uniform(MIN_AGE_DAYS, MAX_AGE_DAYS))
        people.append((uid, p, created))
        w(csv_line([uid, f"demo{tag}", f"demo{tag}@{DOMAIN}", pw_hash, p["nickname"], True, True, True, True, True, False,
                    expiry, expiry, "email", created.isoformat(sep=" ", timespec="microseconds"), 0]) + "\n")
    w("\\.\n")
    # role_id は名前で探す — シードの id は DB ごとに違いうる(V3 は「なければ入れる」)。
    w(f"INSERT INTO users.users ({USER_COLS}, role_id)\n"
      f"SELECT {USER_COLS}, (SELECT role_id FROM users.roles WHERE role_name = 'ROLE_USER')\n"
      f"  FROM demo_user_stage ON CONFLICT DO NOTHING;\n")
    if a.addresses:
        w(f"COPY demo_addr_stage ({ADDR_COLS}) FROM stdin WITH (FORMAT csv);\n")
        for uid, p, created in people:
            w(csv_line([uid, uid, True, p["firstname"], p["lastname"], p["phone"], p["address1"], p["address2"], p["city"],
                        p["state"], p["zip"], p["country"], created.isoformat(sep=" ", timespec="microseconds"), 0]) + "\n")
        w("\\.\n")
        # 実際に入った(この範囲 · このドメインの)ユーザーの分だけ、すでに配送先がある人は飛ばす(一人につき有効な住所は一つ — V7)。
        w(f"INSERT INTO users.shipping_address ({ADDR_COLS})\n"
          f"SELECT s.* FROM (SELECT {ADDR_COLS} FROM demo_addr_stage) s\n"
          f"  JOIN users.users u ON u.user_id = s.user_id AND u.email LIKE '%@{DOMAIN}'\n"
          f" WHERE NOT EXISTS (SELECT 1 FROM users.shipping_address x WHERE x.user_id = s.user_id)\n"
          f"ON CONFLICT DO NOTHING;\n")
    if a.events:
        # UserOutboxHelper.recordUserCreated と同じ形: {"userId","image","nickname"} — メールは載せない(docs/48 §6-⑥)。
        # このチャンクで**新しく**入ったユーザーだけ — アウトボックスに同じユーザーの user-created がすでにあれば作らない。
        w("CREATE TEMP TABLE demo_event_stage (id varchar(255), aggregate_id varchar(255), payload jsonb) ON COMMIT DROP;\n")
        w("COPY demo_event_stage (id, aggregate_id, payload) FROM stdin WITH (FORMAT csv);\n")
        for uid, p, _ in people:
            payload = json.dumps({"userId": uid, "image": None, "nickname": p["nickname"]}, ensure_ascii=False)
            w(csv_line([str(uuid.UUID(int=rng.getrandbits(128), version=4)), str(uid), payload]) + "\n")
        w("\\.\n")
        w("INSERT INTO users.outbox_event (id, aggregate_id, aggregate_type, event_type, payload, created_at, outbox_status)\n"
          "SELECT e.id, e.aggregate_id, 'User', 'user-created', e.payload, now(), 'STARTED'\n"
          "  FROM demo_event_stage e\n"
          f"  JOIN users.users u ON u.user_id = e.aggregate_id::bigint AND u.email LIKE '%@{DOMAIN}'\n"
          " WHERE NOT EXISTS (SELECT 1 FROM users.outbox_event o\n"
          "                    WHERE o.aggregate_id = e.aggregate_id AND o.event_type = 'user-created');\n")
    w("COMMIT;\n")


def emit_purge(a, out) -> None:
    lo, hi = a.id_offset, a.id_offset + a.users - 1
    w = out.write
    w(f"-- generate-demo-users: 削除 — ユーザー {lo} … {hi} のうち @{DOMAIN} の行だけ\n\\set ON_ERROR_STOP on\nBEGIN;\n")
    # users.users を指すすべての外部キーをカタログから探し、下から消す — デモ中にできた機器 · 通知 · レビュー · ウィッシュリストまで。
    # 表の一覧をここに書いておくと新しい表ができたときに漏れる(そうなると FK 違反で purge が止まる)。パーティションの子は親の制約で足りる。
    w("""CREATE FUNCTION pg_temp.demo_purge(target regclass, cond text) RETURNS bigint LANGUAGE plpgsql AS $f$
DECLARE fk record; n bigint;
BEGIN
  FOR fk IN SELECT c.conrelid::regclass AS child, a.attname AS child_col, pa.attname AS parent_col
              FROM pg_constraint c
              JOIN pg_attribute a  ON a.attrelid = c.conrelid  AND a.attnum = c.conkey[1]
              JOIN pg_attribute pa ON pa.attrelid = c.confrelid AND pa.attnum = c.confkey[1]
             WHERE c.contype = 'f' AND c.confrelid = target AND c.conrelid <> target
               AND c.conparentid = 0 AND array_length(c.conkey, 1) = 1
  LOOP
    PERFORM pg_temp.demo_purge(fk.child,
      format('%I IN (SELECT %I FROM %s WHERE %s)', fk.child_col, fk.parent_col, target, cond));
  END LOOP;
  EXECUTE format('DELETE FROM %s WHERE %s', target, cond);
  GET DIAGNOSTICS n = ROW_COUNT;
  RAISE NOTICE 'purge %: % 行', target, n;
  RETURN n;
END $f$;
""")
    # 消す人を先に固定する — ユーザー行を消した後では「誰がデモだったか」をもう知ることができない。
    w("CREATE TEMP TABLE demo_ids ON COMMIT DROP AS\n"
      f"SELECT user_id FROM users.users WHERE user_id BETWEEN {lo} AND {hi} AND email LIKE '%@{DOMAIN}';\n")
    # まだ出ていない user-created は一緒に消す — ユーザーがいないのにイベントだけ出ると、クーポン · チャットに幽霊ができる。
    w("DELETE FROM users.outbox_event WHERE aggregate_id IN (SELECT user_id::text FROM demo_ids)\n"
      "   AND outbox_status <> 'COMPLETED';\n")
    # 外部キーなしで user_id だけを持つ表(known_device など) — カタログから探す。その表の子は demo_purge が辿る。
    w("""DO $d$
DECLARE t record;
BEGIN
  FOR t IN SELECT c.oid::regclass AS tbl
             FROM pg_class c JOIN pg_namespace ns ON ns.oid = c.relnamespace
             JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'user_id' AND NOT a.attisdropped
            WHERE ns.nspname = 'users' AND c.relkind IN ('r', 'p') AND NOT c.relispartition
              AND c.oid <> 'users.users'::regclass
  LOOP
    PERFORM pg_temp.demo_purge(t.tbl, 'user_id IN (SELECT user_id FROM demo_ids)');
  END LOOP;
END $d$;
""")
    w("SELECT pg_temp.demo_purge('users.users', 'user_id IN (SELECT user_id FROM demo_ids)') AS deleted_users;\n")
    w("COMMIT;\nANALYZE users.users;\nANALYZE users.shipping_address;\n")


def emit_purge_replicas(a, out) -> None:
    """別 DB の複製 — イベントで生まれたもの。id の範囲だけで消す(その DB にはメールアドレスがない)。"""
    lo, hi = a.id_offset, a.id_offset + a.users - 1
    w = out.write
    w("\\set ON_ERROR_STOP on\nBEGIN;\n")
    if a.purge_replicas == "coupon":
        # ウェルカムクーポン(user-created で発行) — 使われたクーポン(注文に紐づく)もデモのものなので一緒に消す。処理記録は残しても害はない。
        w(f"DELETE FROM coupon.coupon WHERE user_id BETWEEN {lo} AND {hi};\n")
    else:
        w(f"DELETE FROM chat.member WHERE member_id BETWEEN {lo} AND {hi};\n")
    w("COMMIT;\n")


def estimate(a) -> None:
    chunks = (a.users + a.chunk - 1) // a.chunk
    gb = a.users * BYTES_PER_USER / 1e9
    print(f"ユーザー {a.users:,} 人 · バッチ {chunks} 個(バッチあたり {a.chunk:,})")
    print(f"id {a.id_offset} … {a.id_offset + a.users - 1}  ·  メール demo{'0' * a.width}@{DOMAIN} …")
    print(f"容量(テーブル + インデックス + 配送先 + アウトボックス、実測 {BYTES_PER_USER} B/人) ≈ {gb:.2f} GB  — WAL は投入中に一時的にその分さらに")
    if a.events:
        print("イベント: ポーリングリレーはレプリカあたり 10 秒に 100 件(user-service.outbox) — "
              f"{a.users:,} 件ならレプリカ 1 個で約 {a.users / 10 / 3600:.1f} 時間(docs/79 §4)")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--users", type=int, required=True, help="作る(または消す)ユーザー数")
    ap.add_argument("--id-offset", type=int, default=DEFAULT_OFFSET, help=f"予約 id 範囲の開始 (既定 {DEFAULT_OFFSET})")
    ap.add_argument("--chunk", type=int, default=5000, help="一トランザクションのユーザー数 (既定 5000)")
    ap.add_argument("--chunk-index", type=int, help="このバッチの SQL を出す(0 から)")
    ap.add_argument("--seed", type=int, default=79, help="乱数シード — 同じ番号はいつも同じ人")
    ap.add_argument("--no-addresses", dest="addresses", action="store_false", help="配送先を作らない")
    ap.add_argument("--no-events", dest="events", action="store_false",
                    help="user-created を書かない — クーポン · チャットの複製が作られない(docs/47)")
    ap.add_argument("--estimate", action="store_true", help="行数 · 容量 · イベント所要時間だけ")
    ap.add_argument("--purge", action="store_true", help="users DB の削除 SQL")
    ap.add_argument("--purge-replicas", choices=("coupon", "chat"), help="他の DB の複製削除 SQL")
    a = ap.parse_args()
    check_args(a)
    if a.chunk <= 0:
        sys.exit("--chunk は 1 以上")
    out = sys.stdout
    if a.estimate:
        estimate(a)
    elif a.purge:
        emit_purge(a, out)
    elif a.purge_replicas:
        emit_purge_replicas(a, out)
    elif a.chunk_index is not None:
        emit_chunk(a, out)
    else:
        sys.exit("--chunk-index · --estimate · --purge · --purge-replicas のいずれか")


if __name__ == "__main__":
    main()
