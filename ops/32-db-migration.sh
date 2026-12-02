#!/usr/bin/env bash
# 運用アクション ㉜ — DB マイグレーションの状態照会・復旧
#
# ── このスクリプトが必要な理由 ──────────────────────────────────────────
#
# マイグレーションツールはすでにある。Flyway がサービス9個すべてでスキーマを所有し、
# Hibernate は `ddl-auto: validate` で検証だけをする(docs/20)。マイグレーションは**アプリの起動時に**
# 適用される。
#
# なかったのはそれを**本番で扱う方法**だ。これまでは:
#
#   · 配備が DB を何に変えるかを**事前に見る方法がなかった。** ops/28 はイメージを替え、
#     Pod が起動しながらマイグレーションが静かに適用される。
#   · マイグレーションが失敗すると flyway_schema_history に success=false の行が残り、その時から
#     **そのサービスは永遠に起動できない**("Detected failed migration")。直すにはその行を消さなければ
#     ならないが(flyway repair)、その方法がリポジトリになかった — 運用者が手で DELETE を
#     組まなければならず、誤って消すとすでに適用されたマイグレーションをもう一度回す。
#   · Pod が CrashLoopBackOff のとき「どこまで適用されたか」を見る場所がなかった。
#
# Flyway CLI を新しく入れない。必要な情報はすべて flyway_schema_history テーブルに
# あり、待機中の一覧はこのリポジトリの db/migration/*.sql と照合すれば出る。
#
# ── ⚠️ ロールバックはスキーマを戻さない ──────────────────────────────────
#
# `ops/28 --rollback` は**イメージだけ**を戻す。スキーマは進んだまま残る。だから
# ある配備がカラムを消したり名前を変えたりしたなら、戻した古いイメージは Hibernate validate で
# 起動に失敗する — 安全網があると信じた瞬間にないのだ。
#
# ルール: **マイグレーションは一世代後ろと互換になるよう書く**(expand-contract)。
#   ① 足すだけの変更を先に配備する(カラム追加、nullable で)
#   ② コードが新しいカラムを使うようになり、古いカラムをもう読まないバージョンが配備されて安定したら
#   ③ その時に古いものを消すマイグレーションを**次のリリースで**出す
#
# そうしてこそ ①・② のどの地点でも一バージョンの戻しが動作する。消す文をどうしても書くなら
# マイグレーションファイルに `-- ROLLBACK-UNSAFE: <理由と対策>` を書く
# (ConfigurationGuardrailTest B-54 がその表示を要求する)。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/32-db-migration.sh                      # 全サービスの要約
#   ./ops/32-db-migration.sh info user-service    # 適用履歴の全体
#   ./ops/32-db-migration.sh pending              # 配備すると何が適用されるか (配備前に)
#   ./ops/32-db-migration.sh drift                # 適用済みファイルが修正されたか (配備前に)
#   ./ops/32-db-migration.sh repair user-service  # 失敗行の除去 (元に戻せない — 確認を求める)
#
# 終了コード: 0=正常 · 1=失敗したマイグレーションがある · 2=使い方の誤り
set -uo pipefail

ACTION="${1:-summary}"
SERVICE="${2:-}"

PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_SUPERUSER="${PG_SUPERUSER:-postgres}"
YES="${YES:-0}"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ok()   { echo "  ✅ $1"; }
bad()  { echo "  ❌ $1"; }
info() { echo "  ℹ️  $1"; }
warn() { echo "  ⚠️  $1" >&2; }
die()  { echo "ERROR: $1" >&2; exit 2; }
log()  { echo; echo "▶ $1"; }

command -v kubectl >/dev/null || die "kubectl が必要です"

# サービス → データベース。application-local.yml の jdbc URL から読む — ここにまた書くと
# 二重になり、必ずずれる。
db_of() {
    grep -hoP 'url:\s*jdbc:postgresql://[^/]+/\K[A-Za-z0-9_]+' \
        "$1/src/main/resources/application-local.yml" 2>/dev/null | head -1
}

# サービスの Flyway 履歴表が**どのスキーマ**にあるか。
#
# 🐛 2026-11-19: このスクリプトは表名だけを書いて(`from flyway_schema_history`) psql の search_path に
#    任せていた。クエリは postgres スーパーユーザーで回るので search_path は `"$user", public` → postgres スキーマは
#    ないので**常に public** だ。catalog は 2026-10-21 から `spring.flyway.default-schema: product`
#    (空の DB の二回目の起動が V1 から再び回った事故 — docs/83 §2.8)なので本当の履歴は product にあり、
#    public にはそれ以前の古い記録(V5)が残っている。だから本番で `pending` は「V6 から全部待機」、
#    `drift` は「適用されたのにリポジトリにファイルがない」と**嘘をついた** — 配備前点検が嘘をつく
#    場所だ。今はスキーマを設定から読んで表名を修飾する(表名だけを書かない)。
flyway_schema_of() {   # flyway_schema_of <サービス>
    local f sch
    # local プロファイルが base を上書きする — 読む順序もそのように。
    for f in "$1/src/main/resources/application-local.yml" "$1/src/main/resources/application.yml"; do
        [ -f "$f" ] || continue
        sch=$(awk '
            /^[ ]*flyway:[ ]*$/        { ind = match($0, /[^ ]/) - 1; inblk = 1; next }
            inblk {
                if ($0 ~ /^[ ]*(#.*)?$/) next                      # 空行 · コメントはブロックを終わらせない
                if (match($0, /[^ ]/) - 1 <= ind) { inblk = 0; next }
                if ($0 ~ /^[ ]*default-schema:/) {
                    sub(/^[ ]*default-schema:[ ]*/, ""); sub(/[ ]*(#.*)?$/, "")
                    gsub(/["\x27]/, ""); print; exit
                }
            }' "$f")
        [ -n "$sch" ] && { echo "$sch"; return; }
    done
    echo public   # 書かれていないサービスは search_path が決める = public
}

# クエリに使う修飾された名前。これだけを使う。
hist_of() { echo "$(flyway_schema_of "$1").flyway_schema_history"; }

# 同じ DB の**別の**スキーマにも履歴表があるか — あれば古い記録で、修飾しないクエリが
# それを読む(上の 🐛 がその場合だった)。本番 productdb の public 版は古い記録なのでそのままにする。
other_history_schemas() {   # other_history_schemas <db> <使うスキーマ>
    q "$1" "select table_schema from information_schema.tables
            where table_name = 'flyway_schema_history' and table_schema <> '$2'
            order by table_schema" | tr '\n' ' '
}

SERVICES="user-service catalog-service cart-service order-service pay-service
          coupon-service chat-service notification-service delivery-service"

# Pod の中で psql。-A -t で値だけ、-F で区切り文字を固定。
q() {  # q <db> <sql>
    kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- \
        psql -U "$PG_SUPERUSER" -d "$1" -At -F'|' -c "$2" 2>/dev/null
}

kubectl -n "$PG_NS" get "deploy/$PG_DEPLOY" >/dev/null 2>&1 \
    || die "$PG_NS/$PG_DEPLOY が見つかりません (PG_NS·PG_DEPLOY で指定してください)"

# リポジトリが持っているマイグレーションのバージョン(ソート済み)。
local_versions() {
    ls "$1"/src/main/resources/db/migration/V*__*.sql 2>/dev/null \
        | sed 's|.*/V\([0-9.]*\)__.*|\1|' | sort -V
}

# リポジトリにはあるがまだ適用されていないバージョン。
#
# ⚠️ comm を使わない。comm は両方が**同じソート規則**でなければならないが、バージョンは 1,2,10 のような
#    数字なので `sort -V`(自然順)と comm が期待する辞書順がずれる — "file 1 is not in
#    sorted order" で静かに間違った答えを出す。集合差はソートなしで求める。
pending_versions() {  # pending_versions <サービス> <db>
    local applied; applied=$(q "$2" "select version from $(hist_of "$1") where version is not null")
    if [ -z "$applied" ]; then
        local_versions "$1"
    else
        local_versions "$1" | grep -vxF -f <(echo "$applied") || true
    fi
}

# ---------------------------------------------------------------- 要約

summary() {
    log "マイグレーション状態 (DB: $PG_NS/$PG_DEPLOY)"
    printf '  %-22s %-20s %-6s %-6s %s\n' サービス DB 適用 リポジトリ 状態
    printf '  %-22s %-20s %-6s %-6s %s\n' ---------------------- -------------------- ------ ------ ------
    local rc=0
    for s in $SERVICES; do
        [ -d "$s" ] || continue
        local db; db=$(db_of "$s")
        [ -n "$db" ] || { printf '  %-22s %s\n' "$s" "jdbc URL を読めない"; continue; }

        local applied failed have state hist base; hist=$(hist_of "$s")
        # 🐛 baseline 行(V0 `<< Flyway Baseline >>`)は適用されたマイグレーションではない — 数えると数える基準が二つになる
        #    (履歴の行数 vs リポジトリのファイル数)。本番 catalog は 2026-09-11 に baseline で始まり「適用 25 · リポジトリ 24」
        #    に見えた。チェックサムがないので drift はもともと飛ばす。
        applied=$(q "$db" "select count(*) from $hist where success and type <> 'BASELINE'")
        failed=$(q "$db" "select count(*) from $hist where not success")
        base=$(q "$db" "select count(*) from $hist where type = 'BASELINE'")
        have=$(local_versions "$s" | grep -c .)

        if [ -z "$applied" ]; then
            state="履歴テーブルなし(まだ一度も起動していない)"
        elif [ "${failed:-0}" -gt 0 ]; then
            state="❌ 失敗 ${failed}件 — repair が必要"
            rc=1
        elif [ "$applied" -lt "$have" ]; then
            state="待機 $((have - applied))件"
        else
            state="最新"
        fi
        printf '  %-22s %-20s %-6s %-6s %s\n' "$s" "$db" "${applied:-–}" "$have" "$state"

        [ "${base:-0}" = "0" ] || info "  ↑ この DB は Flyway baseline から始まりました(V0 行 ${base}個) — '適用' はその行を数えません"

        # 別のスキーマの古い履歴表 — 修飾しないクエリがそれを読む。消さずに知っておくだけ。
        local others; others=$(other_history_schemas "$db" "${hist%%.*}")
        [ -z "$others" ] || info "  ↑ 履歴表は ${hist%%.*} を読みます。別のスキーマにもあります(古い記録): $others"
    done

    if [ "$rc" = "1" ]; then
        echo
        warn "失敗したマイグレーションがあるとそのサービスは起動できません"
        warn "  原因確認:  $0 info <サービス>"
        warn "  復旧:       $0 repair <サービス>"
    fi
    return $rc
}

# ---------------------------------------------------------------- 詳細

info_one() {
    local s="$1" db; db=$(db_of "$s")
    [ -n "$db" ] || die "$s の DB がわかりません"

    local hist; hist=$(hist_of "$s")
    log "$s ($db, 履歴スキーマ ${hist%%.*}) 適用履歴"
    local rows
    rows=$(q "$db" "select installed_rank, version, description, success,
                           to_char(installed_on,'YYYY-MM-DD HH24:MI'), execution_time
                    from $hist order by installed_rank")
    if [ -z "$rows" ]; then
        info "履歴がありません — このサービスがまだ一度も起動していないか DB が違います"
        return 0
    fi

    printf '  %-5s %-8s %-38s %-6s %-17s %s\n' '#' バージョン 説明 成功 適用時刻 ms
    local rc=0
    while IFS='|' read -r rank version desc success at ms; do
        [ -n "$rank" ] || continue
        local mark="✅"
        if [ "$success" != "t" ]; then mark="❌"; rc=1; fi
        printf '  %-5s %-8s %-38s %-6s %-17s %s\n' \
            "$rank" "${version:--}" "${desc:0:38}" "$mark" "$at" "$ms"
    done <<< "$rows"

    # リポジトリにだけあるもの = 次の起動で適用されるもの。
    local pending
    pending=$(pending_versions "$s" "$db")
    if [ -n "$pending" ]; then
        echo
        info "次の起動で適用されるもの: $(echo "$pending" | tr '\n' ' ')"
    fi
    return $rc
}

# ---------------------------------------------------------------- 待機一覧

pending_all() {
    log "デプロイすると DB に適用されるマイグレーション"
    local any=0
    for s in $SERVICES; do
        [ -d "$s" ] || continue
        local db; db=$(db_of "$s")
        [ -n "$db" ] || continue
        local applied pending
        pending=$(pending_versions "$s" "$db")
        [ -n "$pending" ] || continue
        any=1
        echo
        echo "  $s ($db)"
        for v in $pending; do
            local f; f=$(ls "$s"/src/main/resources/db/migration/V${v}__*.sql 2>/dev/null | head -1)
            printf '    V%-6s %s\n' "$v" "$(basename "${f:-?}")"
            # 戻しを壊す文があるなら配備前に知らなければならない。
            if [ -n "$f" ] && grep -qiE '^\s*(ALTER TABLE .*(DROP COLUMN|DROP CONSTRAINT|RENAME)|DROP TABLE)' "$f"; then
                warn "      ↑ ロールバックを壊しうる文があります — 古いイメージが validate で落ちます"
            fi
        done
    done
    [ "$any" = "1" ] || info "待機中のマイグレーションはありません — このデプロイはスキーマを変えません"
}

# ---------------------------------------------------------------- チェックサムのドリフト

# Flyway のマイグレーションのチェックサムを再現する。
#
# アルゴリズム: ファイルを**行単位で**読み、各行の UTF-8 バイトで CRC32 を更新する。改行は
# 含めず、結果を符号付き32ビットとみなす(Flyway の AbstractLoadableResource 参照)。
# このリポジトリのマイグレーション6個で Java(java.util.zip.CRC32)の実装と値が一致することを確認した。
checksum_of() {
    python3 - "$1" <<'PYEOF'
import sys, zlib
c = 0
with open(sys.argv[1], encoding='utf-8-sig', newline=None) as f:
    for line in f:
        c = zlib.crc32(line.rstrip('\n').encode('utf-8'), c)
print(c - (1 << 32) if c >= (1 << 31) else c)
PYEOF
}

# すでに適用されたマイグレーションファイルを直すと、次の起動でそのサービスが落ちる:
#
#     Migration checksum mismatch for migration version N
#
# コメントを一行足すだけでもそうなる — Flyway はファイルの**内容**でチェックサムを計算する。この検査を
# 作りながら実際にそうなりかけた(すでに適用された V1 四つに説明を付けようとして)。
drift_all() {
    log "適用済みマイグレーションファイルが修正されたか (修正されていれば次の起動で落ちる)"

    command -v python3 >/dev/null || {
        warn "python3 がないのでチェックサムを計算できません — この検査は飛ばします"
        return 0
    }

    local rc=0 checked=0
    for s in $SERVICES; do
        [ -d "$s" ] || continue
        local db; db=$(db_of "$s")
        [ -n "$db" ] || continue

        local rows; rows=$(q "$db" "select version, checksum from $(hist_of "$s")
                                    where success and version is not null and checksum is not null")
        [ -n "$rows" ] || continue

        while IFS='|' read -r version applied_sum; do
            [ -n "$version" ] || continue
            local f; f=$(ls "$s"/src/main/resources/db/migration/V${version}__*.sql 2>/dev/null | head -1)
            if [ -z "$f" ]; then
                bad "$s V$version — 適用済みなのにリポジトリにファイルがありません(消したか名前が変わりました)"
                rc=1; continue
            fi
            checked=$((checked+1))
            local now; now=$(checksum_of "$f")
            if [ "$now" != "$applied_sum" ]; then
                bad "$s V$version $(basename "$f") — 適用後にファイルが変わりました (DB $applied_sum ≠ ファイル $now)"
                rc=1
            fi
        done <<< "$rows"
    done

    if [ "$rc" = "0" ]; then
        ok "適用済みマイグレーション ${checked}個すべてファイルと一致します"
    else
        echo
        warn "この状態でデプロイすると該当サービスが 'Migration checksum mismatch' で起動できません。"
        warn "  適用済みマイグレーションは**直さない**のが原則です — 変更は新しいバージョンのファイルで。"
        warn "  戻せない状況なら(ファイルがすでにマージ済み) その環境で checksum を更新しなければ"
        warn "  ならず、それは Flyway repair の領域です。まずファイルを元に戻してください。"
    fi
    return $rc
}

# ---------------------------------------------------------------- 復旧

repair_one() {
    local s="$1" db; db=$(db_of "$s")
    [ -n "$db" ] || die "$s の DB がわかりません"

    local hist; hist=$(hist_of "$s")
    log "$s ($db, 履歴スキーマ ${hist%%.*}) 失敗したマイグレーションの整理"

    local rows
    rows=$(q "$db" "select installed_rank, version, description
                    from $hist where not success order by installed_rank")
    if [ -z "$rows" ]; then
        ok "失敗したマイグレーションはありません — やることはありません"
        return 0
    fi

    echo "  消す行:"
    echo "$rows" | while IFS='|' read -r rank version desc; do
        [ -n "$rank" ] && printf '    #%-4s V%-8s %s\n' "$rank" "${version:--}" "$desc"
    done

    cat <<'EOF'

  ⚠️ これらの行を消すと Flyway はそのマイグレーションを**再試行**します。
     その前に必ず確認してください — 失敗したマイグレーションが**一部だけ適用されたかもしれません**:

       · PostgreSQL は DDL もトランザクションなのでたいてい丸ごとロールバックされる。それならそのまま再実行してよい。
       · ただし CREATE INDEX CONCURRENTLY のようにトランザクション外で動く文は残る。
       · 複数の文を含むマイグレーションが途中で落ちたなら前の文の結果が残っているかもしれない。

     残ったものがあれば手で整理してから repair してください。そうしないと再試行が
     "already exists" で再び落ちます。
EOF

    if [ "$YES" != "1" ]; then
        printf '\n  続けるには正確に repair と入力してください: '
        local answer; read -r answer
        [ "$answer" = "repair" ] || { info "取り消しました"; return 0; }
    fi

    # 失敗行だけを消す。成功行には触れない — 消すとすでに適用されたものをもう一度回す。
    local deleted
    deleted=$(q "$db" "delete from $hist where not success")
    ok "失敗行を削除しました。Pod を再起動すると再試行します:"
    echo "      kubectl -n ecommerce rollout restart deploy/$s"
}

# ---------------------------------------------------------------- エントリポイント

case "$ACTION" in
    summary) summary ;;
    info)    [ -n "$SERVICE" ] || die "サービスを指定してください: $0 info <サービス>"
             [ -d "$SERVICE" ] || die "そのようなサービスはありません: $SERVICE"
             info_one "$SERVICE" ;;
    pending) pending_all ;;
    drift)   drift_all ;;
    repair)  [ -n "$SERVICE" ] || die "サービスを指定してください: $0 repair <サービス>"
             [ -d "$SERVICE" ] || die "そのようなサービスはありません: $SERVICE"
             repair_one "$SERVICE" ;;
    -h|--help) sed -n '2,50p' "$0" | sed 's/^# \{0,1\}//' ;;
    *)       die "不明な動作: $ACTION (summary|info|pending|drift|repair)" ;;
esac
