#!/usr/bin/env python3
"""Hibernate が生成した DDL スクリプトを**冪等な** Flyway ベースラインのマイグレーションに変える。

なぜ必要か
-----------
`ddl-auto: update` を捨てて `validate` に移るには、Flyway が**エンティティと正確に一致する**
スキーマを作れなければならない。その DDL を手で書き写すと必ずずれるので
(カラム一つ違うだけで起動時に validate が失敗する)、Hibernate 自身に書き出させる:

    ./gradlew -PexportSchema -PwithContainers :order-service:test --tests '*ApplicationTests*'
    ./ops/tools/hbm2flyway.py build/schema/order-service.sql \\
        -o order-service/src/main/resources/db/migration/V2__baseline_schema.sql

ところが Hibernate の出力はそのままでは使えない。このリポジトリの DB は二つの状態で存在する:

  ① 空の DB(新しい環境·Testcontainers) — マイグレーションがすべてを作らなければならない
  ② すでに `ddl-auto: update` が作っておいた DB(本番·開発サーバー) — すべてがすでにある

②に `create table` をそのまま投げると 'relation already exists' で起動が死ぬ。そこですべての
文を**すでにあれば飛ばす**形に変える。そうすれば一つのファイルが両方で正しくなる。

変換規則
---------
  create schema S              → create schema if not exists S
  create sequence S ...        → create sequence if not exists S ...
  create table T (...)         → create table if not exists T (...)
                                 + カラムごとに alter table T add column if not exists
  create index I on T (...)    → create index if not exists I on T (...)
  alter table T add constraint → pg_constraint で名前の存在を確認する DO ブロック

`add column` を付け足す理由: ②の DB がエンティティより**遅れている**ことがある。create table
は既存のテーブルに触れないので、カラムが抜けたまま残ると validate が失敗する。
このときカラムは必ず **nullable で**追加する — 既存行のあるテーブルに NOT NULL カラムは
既定値なしでは付けられないからである。Hibernate の validate は NULL 許容かどうかを見ないので
これで十分である(テーブル/カラムの存在と型だけを見る)。
"""
from __future__ import annotations

import argparse
import pathlib
import re
import sys

# ─────────────────────────────────────────────────────────────────────────────
# パース
# ─────────────────────────────────────────────────────────────────────────────


def statements(text: str) -> list[str]:
    """セミコロンで文を分ける。Hibernate の出力には文字列リテラルがないので単純な分割で足りる。"""
    out = []
    for raw in text.split(";"):
        s = re.sub(r"\s+", " ", raw.strip())
        if s:
            out.append(s)
    return out


def split_table_body(body: str) -> list[str]:
    """create table の本体を最上位のカンマで切る(numeric(38,2) のような括弧内のカンマは無視)。"""
    parts, depth, cur = [], 0, []
    for ch in body:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == "," and depth == 0:
            parts.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    if "".join(cur).strip():
        parts.append("".join(cur).strip())
    return parts


# 本文でカラムではなく制約である行
CONSTRAINT_LEAD = re.compile(
    r"^(primary\s+key|unique|foreign\s+key|constraint|check|exclude)\b", re.I
)

# serial 系は add column で付けるとシーケンスを新しく作ってしまうので、基本の整数型に下げる。
SERIAL_TO_PLAIN = {
    "bigserial": "bigint",
    "serial": "integer",
    "smallserial": "smallint",
}


def column_for_add(defn: str) -> tuple[str, str] | None:
    """カラム定義を(名前, add column に使う型)へ。制約の行なら None。"""
    if CONSTRAINT_LEAD.match(defn):
        return None
    m = re.match(r'^("?[\w$]+"?)\s+(.*)$', defn)
    if not m:
        return None
    name, rest = m.group(1), m.group(2)

    # nullable でだけ付ける(既存行のあるテーブルのため)。既定値·生成列も外す。
    rest = re.sub(r"\bnot\s+null\b", "", rest, flags=re.I)
    rest = re.sub(r"\bdefault\s+.*$", "", rest, flags=re.I)
    rest = re.sub(r"\bgenerated\s+.*$", "", rest, flags=re.I)
    rest = re.sub(r"\bunique\b", "", rest, flags=re.I)
    rest = re.sub(r"\bprimary\s+key\b", "", rest, flags=re.I)
    rest = re.sub(r"\s+", " ", rest).strip()
    if not rest:
        return None

    head = rest.split("(")[0].split()[0].lower()
    if head in SERIAL_TO_PLAIN:
        rest = SERIAL_TO_PLAIN[head] + rest[len(head):]
    return name, rest


# ─────────────────────────────────────────────────────────────────────────────
# 変換
# ─────────────────────────────────────────────────────────────────────────────


def guarded_constraint(stmt: str) -> str | None:
    """alter table ... add constraint NAME ... → 名前がないときだけ実行する DO ブロック。"""
    m = re.match(
        r"^alter\s+table\s+(?:if\s+exists\s+)?(\S+)\s+add\s+constraint\s+(\S+)\s+(.*)$",
        stmt,
        re.I,
    )
    if not m:
        return None
    table, name, rest = m.group(1), m.group(2), m.group(3)
    # テーブルがまだないこともある(別のマイグレーションが作る場合)。そのときは黙って飛ばす。
    return (
        "DO $$\nBEGIN\n"
        f"    IF to_regclass('{table}') IS NOT NULL\n"
        f"       AND NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = '{name.lower()}') THEN\n"
        f"        ALTER TABLE {table} ADD CONSTRAINT {name} {rest};\n"
        "    END IF;\n"
        "END $$;"
    )


def convert(text: str, service: str) -> str:
    out: list[str] = []
    add_columns: list[str] = []
    counts = {"schema": 0, "sequence": 0, "table": 0, "index": 0, "constraint": 0, "other": 0}

    for stmt in statements(text):
        low = stmt.lower()

        if low.startswith("create schema"):
            name = stmt.split()[-1]
            out.append(f"CREATE SCHEMA IF NOT EXISTS {name};")
            counts["schema"] += 1

        elif low.startswith("create sequence"):
            out.append(re.sub(r"^create\s+sequence\s+", "CREATE SEQUENCE IF NOT EXISTS ",
                              stmt, flags=re.I) + ";")
            counts["sequence"] += 1

        elif low.startswith("create table"):
            m = re.match(r"^create\s+table\s+(\S+)\s*\((.*)\)$", stmt, re.I | re.S)
            if not m:
                sys.exit(f"ERROR: create table 을 해석하지 못했습니다:\n{stmt[:200]}")
            table, body = m.group(1), m.group(2)
            defns = split_table_body(body)
            pretty = ",\n".join(f"    {d}" for d in defns)
            out.append(f"CREATE TABLE IF NOT EXISTS {table} (\n{pretty}\n);")
            counts["table"] += 1
            for defn in defns:
                col = column_for_add(defn)
                if col:
                    add_columns.append(
                        f"ALTER TABLE {table} ADD COLUMN IF NOT EXISTS {col[0]} {col[1]};")

        elif low.startswith("create index") or low.startswith("create unique index"):
            out.append(re.sub(r"^create\s+(unique\s+)?index\s+",
                              lambda mm: f"CREATE {(mm.group(1) or '').upper()}INDEX IF NOT EXISTS ",
                              stmt, flags=re.I) + ";")
            counts["index"] += 1

        elif low.startswith("alter table"):
            guarded = guarded_constraint(stmt)
            if guarded:
                out.append(guarded)
                counts["constraint"] += 1
            else:
                out.append(f"-- 변환하지 못한 문장 (검토 필요): {stmt};")
                counts["other"] += 1

        else:
            out.append(f"-- 변환하지 못한 문장 (검토 필요): {stmt};")
            counts["other"] += 1

    header = f"""-- {service} 스키마 베이스라인 — Flyway 가 스키마를 소유한다 (docs/20).
--
-- ⚠️ 손으로 쓰지 말 것. Hibernate 가 엔티티에서 생성한 DDL 을 기계 변환한 것이다:
--     ./gradlew -PexportSchema -PwithContainers :{service}:test --tests '*ApplicationTests*'
--     ./ops/tools/hbm2flyway.py build/schema/{service}.sql -o <이 파일>
--
-- 왜 베이스라인이 필요한가: 예전에는 `ddl-auto: update` 가 스키마를 만들었다. 그래서
--   · 스키마 변경이 이력에 남지 않고 (무엇이 언제 왜 바뀌었는지 아무도 모른다)
--   · 운영 DB 에 예고 없는 DDL 이 나가며
--   · 제약을 **지우지는 않아** 잘못된 제약이 영원히 남는다 (V4 가 그 뒤처리였다)
-- 이제 Flyway 가 소유하고 Hibernate 는 `validate` 로 검증만 한다.
--
-- 모든 문장이 멱등이다. 빈 DB 에서는 전부 만들고, `ddl-auto` 가 이미 만들어 둔 DB 에서는
-- 전부 건너뛴다. 그래서 기존 환경도 이 마이그레이션을 그대로 통과한다.
--
-- 파일 끝의 `add column if not exists` 묶음은 기존 DB 가 엔티티보다 **뒤처진** 경우를 메운다.
-- "그건 ddl-auto 랑 뭐가 다르냐"에 대한 답: ddl-auto 는 매 기동마다 그때의 코드에서 DDL 을
-- 새로 유추해 **검토 없이** 실행한다. 이건 커밋된 파일에 적힌 고정된 문장 목록이고, 리뷰를
-- 거치며, Flyway 가 기록하므로 **딱 한 번만** 실행된다. 뒤에 스키마를 또 바꾸려면 새 마이그
-- 레이션을 써야 한다. 컬럼은 반드시 널 허용으로 추가한다 — 기존 행이 있는 테이블에 기본값
-- 없는 NOT NULL 은 붙지 않기 때문이고, validate 는 널 여부가 아니라 존재와 타입만 본다.
--
-- 스키마 {counts['schema']} · 시퀀스 {counts['sequence']} · 테이블 {counts['table']} · 인덱스 {counts['index']} · 제약 {counts['constraint']}
"""

    body = "\n\n".join(out)
    if add_columns:
        body += (
            "\n\n-- ── 기존 DB 가 엔티티보다 뒤처진 경우를 메운다 ──────────────────────────\n"
            "-- 빈 DB 에서는 위 create table 이 이미 만들었으므로 전부 무동작이다.\n\n"
            + "\n".join(add_columns)
        )

    unresolved = counts["other"]
    if unresolved:
        print(f"  ⚠️  변환하지 못한 문장 {unresolved}건 — 출력 파일에서 '검토 필요' 를 확인하세요",
              file=sys.stderr)
    print(f"  {service}: 스키마 {counts['schema']}, 시퀀스 {counts['sequence']}, "
          f"테이블 {counts['table']}, 인덱스 {counts['index']}, 제약 {counts['constraint']}, "
          f"add column {len(add_columns)}")
    return header + "\n" + body + "\n"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("input", type=pathlib.Path, help="Hibernate 가 생성한 DDL 스크립트")
    ap.add_argument("-o", "--out", type=pathlib.Path, required=True, help="출력 마이그레이션 파일")
    ap.add_argument("--service", help="헤더에 적을 서비스 이름 (기본: 입력 파일명)")
    args = ap.parse_args()

    if not args.input.exists():
        sys.exit(f"ERROR: {args.input} 가 없습니다. 먼저 -PexportSchema 로 뽑으세요.")
    service = args.service or args.input.stem
    sql = convert(args.input.read_text(encoding="utf-8"), service)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(sql, encoding="utf-8")
    print(f"  → {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
