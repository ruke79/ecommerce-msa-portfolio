#!/usr/bin/env bash
# スキーマのベースラインリハーサル — `ddl-auto: update` を切る前に必ず一度。
#
# 何を確認するか
# ---------------
# このリポジトリでは今や Flyway がスキーマを所有し、Hibernate は `validate` で検証だけをする(docs/20)。
# 移行のリスクはただ一つ: **既存の DB がエンティティとずれていると、サービスは起動すら
# できない**(`Schema-validation: missing table/column`)。それをデプロイ中に知っては遅い。
#
# このスクリプトはデプロイ前に同じ判定を下す:
#   ① 適用前のスキーマをスナップショット
#   ② ベースラインマイグレーションを適用(すべての文が冪等なので、すでに合っている DB では何もしない)
#   ③ 適用後のスナップショット → 何が変わったかを正確に見せる
#   ④ ベースラインが要求するカラムが**すべて存在するか**を照合 — Hibernate validate と同じ判定
#
# ⚠️ 本番 DB に直接回さないこと。ops/09 の復元版か pg_dump のコピーに回す。
#    (--force を付けると強行するが、それはコピーであることを確認したという意味である。)
#
# 使い方
#   PGURL='postgresql://user:pw@host:5432/productdb' SERVICE=catalog-service ./ops/15-schema-baseline-rehearsal.sh
#   PGURL=... SERVICE=order-service ./ops/15-schema-baseline-rehearsal.sh
#
# 終了コード: 0 = validate が通るはず · 1 = 今デプロイすると起動に失敗する

set -euo pipefail

PGURL="${PGURL:-}"
SERVICE="${SERVICE:-}"
FORCE="${FORCE:-0}"
APPLY="${APPLY:-1}"     # APPLY=0 なら適用せずに診断だけ

if [[ -z "$PGURL" || -z "$SERVICE" ]]; then
    cat >&2 <<'USAGE'
使い方: PGURL='postgresql://user:pw@host:5432/db' SERVICE=<サービス名> ./ops/15-schema-baseline-rehearsal.sh

  PGURL    対象データベース (本番 DB ではなく**コピー**)
  SERVICE  catalog-service | order-service | pay-service | user-service |
           cart-service | chat-service | coupon-service
  APPLY=0  適用せず診断のみ (今デプロイしたらどうなるか)
  FORCE=1  ホスト名が本番のように見えても強行
USAGE
    exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MIGRATIONS="$ROOT/$SERVICE/src/main/resources/db/migration"
BASELINE="$(ls "$MIGRATIONS"/V*__baseline_schema.sql 2>/dev/null | head -1 || true)"

if [[ -z "$BASELINE" ]]; then
    echo "ERROR: $SERVICE にベースラインマイグレーションがありません ($MIGRATIONS)" >&2
    echo "       ./gradlew -PexportSchema -PwithContainers :$SERVICE:test --tests '*ApplicationTests*'" >&2
    echo "       ./ops/tools/hbm2flyway.py build/schema/$SERVICE.sql -o $MIGRATIONS/Vn__baseline_schema.sql" >&2
    exit 2
fi

command -v psql >/dev/null || { echo "ERROR: psql が必要です" >&2; exit 2; }

# 本番 DB に見える名前なら止まる。このスクリプトは DDL を実行する。
if [[ "$APPLY" == "1" && "$FORCE" != "1" ]]; then
    if [[ "$PGURL" =~ (prod|production|live) ]]; then
        echo "REFUSED: PGURL が本番 DB に見えます。コピーに対して実行してください (確信があれば FORCE=1)。" >&2
        exit 2
    fi
fi

PSQL=(psql "$PGURL" -v ON_ERROR_STOP=1 -qtA)
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

snapshot() {
    "${PSQL[@]}" -c "
        SELECT 'COL '||table_schema||'.'||table_name||'.'||column_name
               ||' '||data_type||coalesce('('||character_maximum_length||')','')
          FROM information_schema.columns
         WHERE table_schema NOT IN ('pg_catalog','information_schema')
        UNION ALL
        SELECT 'IDX '||schemaname||'.'||indexname FROM pg_indexes
         WHERE schemaname NOT IN ('pg_catalog','information_schema')
        UNION ALL
        SELECT 'CON '||n.nspname||'.'||r.relname||'.'||c.conname
               ||' '||c.contype::text||' '||pg_get_constraintdef(c.oid)
          FROM pg_constraint c
          JOIN pg_class r ON r.oid = c.conrelid
          JOIN pg_namespace n ON n.oid = r.relnamespace
         WHERE n.nspname NOT IN ('pg_catalog','information_schema')
    " | sort
}

# ベースラインの 'ADD COLUMN IF NOT EXISTS' 行は、エンティティが要求するカラムの**完全なリスト**である。
# validate が見るものと同じ集合なので、これで判定できる。
expected_columns() {
    sed -n 's/^ALTER TABLE \([^ ]*\) ADD COLUMN IF NOT EXISTS \([^ ]*\) .*/\1.\2/p' "$BASELINE" \
        | tr 'A-Z' 'a-z' | sort -u
}

actual_columns() {
    "${PSQL[@]}" -c "
        SELECT lower(table_schema||'.'||table_name||'.'||column_name)
          FROM information_schema.columns
         WHERE table_schema NOT IN ('pg_catalog','information_schema')
    " | sort -u
}

echo "════════════════════════════════════════════════════════════"
echo " スキーマベースラインのリハーサル — $SERVICE"
echo " 対象   : $(sed 's|://[^@]*@|://***@|' <<<"$PGURL")"
echo " マイグレ: $(basename "$BASELINE")"
echo " モード : $([[ "$APPLY" == "1" ]] && echo '適用' || echo '診断のみ (APPLY=0)')"
echo "════════════════════════════════════════════════════════════"
echo

"${PSQL[@]}" -c "SELECT 1" >/dev/null || { echo "ERROR: 接続失敗" >&2; exit 1; }

echo "① 適用前スナップショット"
snapshot > "$WORK/before.txt"
echo "   項目 $(wc -l < "$WORK/before.txt") 個"
echo

fail=0

if [[ "$APPLY" == "1" ]]; then
    echo "② ベースライン適用"
    # NOTICE(すでに存在する)は正常なので取り除き、本当のエラーだけを見せる。
    if ! psql "$PGURL" -v ON_ERROR_STOP=1 -q -f "$BASELINE" 2> "$WORK/err.txt"; then
        echo "   ❌ 適用失敗:"
        sed 's/^/      /' "$WORK/err.txt"
        exit 1
    fi
    if grep -q '^ERROR' "$WORK/err.txt"; then
        echo "   ❌ エラーが報告されました:"
        grep '^ERROR' "$WORK/err.txt" | sed 's/^/      /'
        fail=1
    else
        skipped=$(grep -c 'already exists, skipping' "$WORK/err.txt" || true)
        echo "   ✅ エラーなし (既に存在したのでスキップしたオブジェクト $skipped 個)"
    fi
    echo

    echo "③ 適用後の変化"
    snapshot > "$WORK/after.txt"
    if diff -q "$WORK/before.txt" "$WORK/after.txt" >/dev/null; then
        echo "   変化なし — この DB はすでにベースラインと一致していました"
    else
        # diff は差分があると 1 を返す。pipefail + set -e の下ではそれだけで
        # スクリプトがここで死に、④ の判定が見られなくなるので、状態を飲み込む。
        { diff "$WORK/before.txt" "$WORK/after.txt" || true; } \
            | grep '^[<>]' | sed 's/^</   削除: /; s/^>/   追加: /' || true
    fi
    echo
fi

echo "④ Hibernate validate 判定 — エンティティが要求するカラムがすべてあるか"
expected_columns > "$WORK/expected.txt"
actual_columns   > "$WORK/actual.txt"
missing="$(comm -23 "$WORK/expected.txt" "$WORK/actual.txt" || true)"

if [[ -n "$missing" ]]; then
    echo "   ❌ 存在しないカラム $(wc -l <<<"$missing") 個 — 今デプロイすると起動に失敗します:"
    sed 's/^/      /' <<<"$missing"
    echo
    echo "   → ベースラインを適用すれば(APPLY=1)ほとんど解消されます。"
    echo "     それでも残るならスキーマがエンティティとずれているので、マイグレーションを別に書く必要があります。"
    fail=1
else
    echo "   ✅ 要求カラム $(wc -l < "$WORK/expected.txt") 個すべて存在 — validate が通ります"
fi
echo

# ddl-auto が残した名残で最も多いもの: @OneToOne が作っておいた UNIQUE。
# Flyway ではこういうものを明示的に消す必要があるので(V4 がその例)、見つかれば知らせる。
echo "⑤ 参考 — ddl-auto 時代の名残の点検"
orphan_unique="$("${PSQL[@]}" -c "
    SELECT n.nspname||'.'||r.relname||'.'||c.conname
      FROM pg_constraint c
      JOIN pg_class r ON r.oid = c.conrelid
      JOIN pg_namespace n ON n.oid = r.relnamespace
     WHERE c.contype = 'u'
       AND n.nspname NOT IN ('pg_catalog','information_schema')
       AND c.conname ~ '^uk[0-9a-z]{20,}\$'
" || true)"
if [[ -n "$orphan_unique" ]]; then
    echo "   ⚠️  Hibernate が生成した名前の UNIQUE 制約が残っています:"
    sed 's/^/      /' <<<"$orphan_unique"
    echo "      意図したものか確認してください。ddl-auto は制約を**消さないので**、"
    echo "      マッピングを直してもこうした制約は残ります(V4 がまさにその例)。"
else
    echo "   Hibernate 生成名の UNIQUE 制約なし"
fi
echo

echo "════════════════════════════════════════════════════════════"
if [[ "$fail" == "0" ]]; then
    echo " ✅ 合格 — この DB で ddl-auto: validate で起動できます"
else
    echo " ❌ 失敗 — 上の項目を解消するまではデプロイしないでください"
fi
echo "════════════════════════════════════════════════════════════"
exit "$fail"
