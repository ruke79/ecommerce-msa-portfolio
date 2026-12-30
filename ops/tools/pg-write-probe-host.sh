#!/usr/bin/env bash
# PostgreSQL 書き込みプローブ — ホスト版(Kubernetes なし — RDS フェイルオーバー比較、docs/144)。実習専用 · RDS のアドレスだけ。
# 数え方は ops/tools/pg-write-probe.sh(ポッド版、docs/125 §10)と同じ — 入れる文 · 時間の上限 · 失敗後の休み · report の awk が同じかをテストが見る。
#
#   pg-write-probe-host start <名前>    # 裏で回る — コミットごとに連番 1 つ、確認を受けた番号だけを ack と記す
#   pg-write-probe-host stop <名前>     # 書き込みを止める
#   pg-write-probe-host report <名前>   # ack · fail の数、最長の停止(秒)、失ったコミット(ack なのに表にない番号)
#
#   環境: PGHOST(RDS エンドポイント — *.rds.amazonaws.com だけ) · PROBE_SECRET_ARN(マスターシークレット — PGPASSWORD がないとき読む) · AWS_REGION
#        PROBE_ENV_FILE(既定 /etc/pg-probe.env — 起動スクリプトが上の三つを書く) · PROBE_DIR(既定 /var/tmp/pg-probe) · PGDATABASE · PGUSER
#   シークレットの値は書く直前に読み、環境変数だけで渡す — 表示しない。
#
#   判定: 失敗した番号は結果不明(コミットされたかも) — 失ったコミットの数から外す。停止 = 隣り合う二つの ack の最長間隔(/proc/uptime — 単調時計)。
set -euo pipefail

ENV_FILE="${PROBE_ENV_FILE:-/etc/pg-probe.env}"
if [ -f "$ENV_FILE" ]; then
    # アドレス · ARN · リージョンだけ — 既に決まった環境変数が勝つ
    while IFS='=' read -r k v; do
        case "$k" in
            PGHOST|PROBE_SECRET_ARN|AWS_REGION) [ -n "${!k:-}" ] || export "$k=$v" ;;
        esac
    done < "$ENV_FILE"
fi
PROBE_DIR="${PROBE_DIR:-/var/tmp/pg-probe}"
export PGDATABASE="${PGDATABASE:-postgres}" PGUSER="${PGUSER:-postgres}" PGSSLMODE="${PGSSLMODE:-require}" PGCONNECT_TIMEOUT="${PGCONNECT_TIMEOUT:-2}"

die() { echo "🔴 $*" >&2; exit 1; }

cmd="${1:-}"; name="${2:-}"
[ -n "$cmd" ] && [ -n "$name" ] || die "使い方: $0 start|stop|report <名前>"
[[ "$name" =~ ^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$ ]] || die "名前は小文字 · 数字 · - で 32 文字まで: $name"
log="$PROBE_DIR/$name.log"
stopf="$PROBE_DIR/$name.stop"

# 実習専用 — RDS のエンドポイントだけ(本番 DB はクラスター内の名前 · 私設アドレスなのでここで止まる)
[ -n "${PGHOST:-}" ] || die "PGHOST が要る(RDS エンドポイント)"
[[ "$PGHOST" =~ ^[a-z0-9.-]+\.rds\.amazonaws\.com$ ]] || die "RDS エンドポイントだけを測る(実習専用): $PGHOST"
export PGHOST

auth() {
    [ -n "${PGPASSWORD:-}" ] && return 0
    [ -n "${PROBE_SECRET_ARN:-}" ] || die "PGPASSWORD も PROBE_SECRET_ARN もない"
    PGPASSWORD="$(aws secretsmanager get-secret-value --region "${AWS_REGION:?}" --secret-id "$PROBE_SECRET_ARN" \
        --query SecretString --output text | python3 -c 'import json,sys; print(json.load(sys.stdin)["password"])')" \
        || die "マスターシークレットを読めなかった(IAM · ARN を確認)"
    export PGPASSWORD
}

case "$cmd" in
start)
    [ -e "$log" ] && die "$name は既にある — 別の名前で"
    mkdir -p "$PROBE_DIR"
    auth
    psql -v ON_ERROR_STOP=1 -qc "create schema if not exists probe" >/dev/null || die "RDS に届かなかった"
    psql -v ON_ERROR_STOP=1 -qc "create table if not exists probe.ha_probe(seq bigint primary key, at timestamptz not null default clock_timestamp())" >/dev/null || die "表を作れなかった"
    i=$(psql -Atc "select coalesce(max(seq),0) from probe.ha_probe"); i=$((i+1))
    # 下のループはポッド版(pg-write-probe.sh)のループと同じ — 停止ファイルの名前だけ違う
    setsid bash -c '
          i=$1; stopf=$2
          read up _ < /proc/uptime; echo "start $i $(date +%s) $up"
          while [ ! -f "$stopf" ]; do
            if timeout 3 psql -qAtc "insert into probe.ha_probe(seq) values ($i)" >/dev/null 2>&1; then
              read up _ < /proc/uptime; echo "ack $i $(date +%s) $up"
            else
              read up _ < /proc/uptime; echo "fail $i $(date +%s) $up"; sleep 0.2
            fi
            i=$((i+1))
          done
          read up _ < /proc/uptime; echo "stop $i $(date +%s) $up"
    ' _ "$i" "$stopf" > "$log" 2>&1 < /dev/null &
    for _ in $(seq 1 30); do grep -q '^ack ' "$log" 2>/dev/null && break; sleep 0.2; done
    grep -q '^ack ' "$log" || die "最初の ack がない — $log"
    echo "✅ $name → $PGHOST (書き込み開始)"
    ;;
stop)
    [ -f "$log" ] || die "$name がない"
    touch "$stopf"
    for _ in $(seq 1 50); do grep -q '^stop ' "$log" && break; sleep 0.2; done
    echo "✅ $name 書き込み停止"
    ;;
report)
    [ -f "$log" ] || die "$name がない"
    log="$(cat "$log")"
    acks="$(printf '%s\n' "$log" | awk '$1=="ack"{print $2}')"
    [ -n "$acks" ] || die "ack が一つもない"
    auth
    lo="$(printf '%s\n' "$acks" | awk 'NR==1')"; hi="$(printf '%s\n' "$acks" | awk 'END{print}')"
    have="$(psql -Atc "select seq from probe.ha_probe where seq between $lo and $hi")" \
        || die "今の主に届かなかった — 失ったコミットは数えられない"
    lost="$(comm -23 <(printf '%s\n' "$acks" | sort) <(printf '%s\n' "$have" | sort) | wc -l | tr -d ' ')"
    printf '%s\n' "$log" | awk -v lost="$lost" '
        $1=="ack"  { n++; if (prev != "") { g = $4 - prev; if (g > gap) { gap = g; gapEnd = $3 } } prev = $4 }
        $1=="fail" { f++; if (firstFail == "") firstFail = $3; lastFail = $4 }
        END {
            printf "ack %d · fail %d · 最長の停止 %.2f秒(終わり %s, epoch) · 最初の失敗 %s · 失ったコミット %d\n", n, f, gap, gapEnd, (firstFail == "" ? "-" : firstFail), lost
            if (lastFail != "" && lastFail > prev) printf "⚠️ 最後の ack の後 %.2f秒の間失敗だけ — 書き込みが戻らないまま終わった\n", lastFail - prev
        }'
    ;;
*) die "知らないコマンド: $cmd" ;;
esac
