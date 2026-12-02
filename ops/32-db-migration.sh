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

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"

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
    || die "$PG_NS/$PG_DEPLOY 를 찾을 수 없습니다 (PG_NS·PG_DEPLOY 로 지정하세요)"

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
    log "마이그레이션 상태 (DB: $PG_NS/$PG_DEPLOY)"
    printf '  %-22s %-20s %-6s %-6s %s\n' 서비스 DB 적용 저장소 상태
    printf '  %-22s %-20s %-6s %-6s %s\n' ---------------------- -------------------- ------ ------ ------
    local rc=0
    for s in $SERVICES; do
        [ -d "$s" ] || continue
        local db; db=$(db_of "$s")
        [ -n "$db" ] || { printf '  %-22s %s\n' "$s" "jdbc URL 을 읽지 못함"; continue; }

        local applied failed have state hist base; hist=$(hist_of "$s")
        # 🐛 baseline 行(V0 `<< Flyway Baseline >>`)は適用されたマイグレーションではない — 数えると数える基準が二つになる
        #    (履歴の行数 vs リポジトリのファイル数)。本番 catalog は 2026-09-11 に baseline で始まり「適用 25 · リポジトリ 24」
        #    に見えた。チェックサムがないので drift はもともと飛ばす。
        applied=$(q "$db" "select count(*) from $hist where success and type <> 'BASELINE'")
        failed=$(q "$db" "select count(*) from $hist where not success")
        base=$(q "$db" "select count(*) from $hist where type = 'BASELINE'")
        have=$(local_versions "$s" | grep -c .)

        if [ -z "$applied" ]; then
            state="이력 테이블 없음(아직 한 번도 안 뜸)"
        elif [ "${failed:-0}" -gt 0 ]; then
            state="❌ 실패 ${failed}건 — repair 필요"
            rc=1
        elif [ "$applied" -lt "$have" ]; then
            state="대기 $((have - applied))건"
        else
            state="최신"
        fi
        printf '  %-22s %-20s %-6s %-6s %s\n' "$s" "$db" "${applied:-–}" "$have" "$state"

        [ "${base:-0}" = "0" ] || info "  ↑ 이 DB 는 Flyway baseline 에서 시작했습니다(V0 행 ${base}개) — '적용' 은 그 행을 세지 않습니다"

        # 別のスキーマの古い履歴表 — 修飾しないクエリがそれを読む。消さずに知っておくだけ。
        local others; others=$(other_history_schemas "$db" "${hist%%.*}")
        [ -z "$others" ] || info "  ↑ 이력 표는 ${hist%%.*} 를 읽습니다. 다른 스키마에도 있습니다(옛 기록): $others"
    done

    if [ "$rc" = "1" ]; then
        echo
        warn "실패한 마이그레이션이 있으면 그 서비스는 기동하지 못합니다"
        warn "  원인 확인:  $0 info <서비스>"
        warn "  복구:       $0 repair <서비스>"
    fi
    return $rc
}

# ---------------------------------------------------------------- 詳細

info_one() {
    local s="$1" db; db=$(db_of "$s")
    [ -n "$db" ] || die "$s 의 DB 를 알 수 없습니다"

    local hist; hist=$(hist_of "$s")
    log "$s ($db, 이력 스키마 ${hist%%.*}) 적용 이력"
    local rows
    rows=$(q "$db" "select installed_rank, version, description, success,
                           to_char(installed_on,'YYYY-MM-DD HH24:MI'), execution_time
                    from $hist order by installed_rank")
    if [ -z "$rows" ]; then
        info "이력이 없습니다 — 이 서비스가 아직 한 번도 뜨지 않았거나 DB 가 다릅니다"
        return 0
    fi

    printf '  %-5s %-8s %-38s %-6s %-17s %s\n' '#' 버전 설명 성공 적용시각 ms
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
        info "다음 기동에 적용될 것: $(echo "$pending" | tr '\n' ' ')"
    fi
    return $rc
}

# ---------------------------------------------------------------- 待機一覧

pending_all() {
    log "배포하면 DB 에 적용될 마이그레이션"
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
                warn "      ↑ 되돌리기를 깨뜨릴 수 있는 문장이 있습니다 — 옛 이미지가 validate 에서 죽습니다"
            fi
        done
    done
    [ "$any" = "1" ] || info "대기 중인 마이그레이션이 없습니다 — 이 배포는 스키마를 바꾸지 않습니다"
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
    log "적용된 마이그레이션 파일이 수정됐는지 (수정됐다면 다음 기동에서 죽는다)"

    command -v python3 >/dev/null || {
        warn "python3 가 없어 체크섬을 계산할 수 없습니다 — 이 검사는 건너뜁니다"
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
                bad "$s V$version — 적용됐는데 저장소에 파일이 없습니다(지웠거나 이름이 바뀌었습니다)"
                rc=1; continue
            fi
            checked=$((checked+1))
            local now; now=$(checksum_of "$f")
            if [ "$now" != "$applied_sum" ]; then
                bad "$s V$version $(basename "$f") — 적용 후 파일이 바뀌었습니다 (DB $applied_sum ≠ 파일 $now)"
                rc=1
            fi
        done <<< "$rows"
    done

    if [ "$rc" = "0" ]; then
        ok "적용된 마이그레이션 ${checked}개 모두 파일과 일치합니다"
    else
        echo
        warn "이 상태로 배포하면 해당 서비스가 'Migration checksum mismatch' 로 기동하지 못합니다."
        warn "  적용된 마이그레이션은 **고치지 않는다**가 원칙입니다 — 변경은 새 버전 파일로."
        warn "  되돌릴 수 없는 상황이라면(파일이 이미 머지됨) 그 환경에서 checksum 을 갱신해야"
        warn "  하고, 그건 Flyway repair 의 영역입니다. 먼저 파일을 원래대로 되돌리세요."
    fi
    return $rc
}

# ---------------------------------------------------------------- 復旧

repair_one() {
    local s="$1" db; db=$(db_of "$s")
    [ -n "$db" ] || die "$s 의 DB 를 알 수 없습니다"

    local hist; hist=$(hist_of "$s")
    log "$s ($db, 이력 스키마 ${hist%%.*}) 실패한 마이그레이션 정리"

    local rows
    rows=$(q "$db" "select installed_rank, version, description
                    from $hist where not success order by installed_rank")
    if [ -z "$rows" ]; then
        ok "실패한 마이그레이션이 없습니다 — 할 일이 없습니다"
        return 0
    fi

    echo "  지울 행:"
    echo "$rows" | while IFS='|' read -r rank version desc; do
        [ -n "$rank" ] && printf '    #%-4s V%-8s %s\n' "$rank" "${version:--}" "$desc"
    done

    cat <<'EOF'

  ⚠️ 이 행들을 지우면 Flyway 는 그 마이그레이션을 **다시 시도**합니다.
     그 전에 반드시 확인하세요 — 실패한 마이그레이션이 **일부만 적용됐을 수 있습니다**:

       · PostgreSQL 은 DDL 도 트랜잭션이라 대개 통째로 롤백된다. 그러면 그냥 다시 돌려도 된다.
       · 다만 CREATE INDEX CONCURRENTLY 처럼 트랜잭션 밖에서 도는 문장은 남는다.
       · 여러 문장이 든 마이그레이션이 중간에서 죽었다면 앞 문장의 결과가 남아 있을 수 있다.

     남은 것이 있으면 손으로 정리한 뒤 repair 하세요. 그러지 않으면 재시도가
     "already exists" 로 다시 죽습니다.
EOF

    if [ "$YES" != "1" ]; then
        printf '\n  계속하려면 정확히 repair 라고 입력하세요: '
        local answer; read -r answer
        [ "$answer" = "repair" ] || { info "취소했습니다"; return 0; }
    fi

    # 失敗行だけを消す。成功行には触れない — 消すとすでに適用されたものをもう一度回す。
    local deleted
    deleted=$(q "$db" "delete from $hist where not success")
    ok "실패 행을 제거했습니다. 파드를 재시작하면 다시 시도합니다:"
    echo "      kubectl -n ecommerce rollout restart deploy/$s"
}

# ---------------------------------------------------------------- エントリポイント

case "$ACTION" in
    summary) summary ;;
    info)    [ -n "$SERVICE" ] || die "서비스를 지정하세요: $0 info <서비스>"
             [ -d "$SERVICE" ] || die "그런 서비스가 없습니다: $SERVICE"
             info_one "$SERVICE" ;;
    pending) pending_all ;;
    drift)   drift_all ;;
    repair)  [ -n "$SERVICE" ] || die "서비스를 지정하세요: $0 repair <서비스>"
             [ -d "$SERVICE" ] || die "그런 서비스가 없습니다: $SERVICE"
             repair_one "$SERVICE" ;;
    -h|--help) sed -n '2,50p' "$0" | sed 's/^# \{0,1\}//' ;;
    *)       die "알 수 없는 동작: $ACTION (summary|info|pending|drift|repair)" ;;
esac
