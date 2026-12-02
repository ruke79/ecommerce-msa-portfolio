#!/usr/bin/env bash
# 運用アクション 54 — 負荷テスト用の注文履歴の大量生成 · 確認 · 削除 (docs/83 §2.4)
#
# ops/tools/generate-demo-orders.py が出した SQL を PostgreSQL Pod の psql に流し込む。デモユーザー(ops/48)ごとに完了した注文を積み、
# 注文表が大きい状態で order · contention シナリオ(ops/53)を測れるようにする。決済 · 配送 · クーポン · 在庫 · 読み取りモデルには書かない。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/54-bulk-orders.sh estimate            # 行数 · 容量 (既定は客10万 × 20 = 注文200万)
#   ./ops/54-bulk-orders.sh load                # 確認 → 塊ごとに投入(再実行すれば続きから) → 結果
#   ./ops/54-bulk-orders.sh status              # 生成した注文 · 状態別 · 行 · 表のサイズ
#   ./ops/54-bulk-orders.sh purge               # 生成範囲のデモ注文だけを消す(tracking_id 'demo-')
#
#   USERS=10000 ORDERS_PER_USER=100 ./ops/54-bulk-orders.sh load   # 客の数 · 客あたりの注文(purge · status も同じ値で)
#
# 環境変数(既定値):
#   USERS=100000  ORDERS_PER_USER=20  CHUNK=1000(客)   # USERS は ops/48 で作ったデモユーザー数以下
#   PRODUCTS=1000000  PRODUCT_ID_OFFSET=1000000          # 行の商品 id 範囲 — ops/44 で入れた範囲
#   USER_ID_OFFSET=7000000000  ID_OFFSET=8000000000      # デモユーザー id(ops/48) · 注文 id の開始
#   PG_NS=postgres PG_DEPLOY=postgres PG_USER=product ORDER_DB=orderdb USER_DB=userdb
#   APP_NS=ecommerce   FORCE=1(バックアップ時間帯 02~06 UTC を無視)   YES=1(確認を求めない)
#
# ⚠️ 実習クラスタでのみ — 偽の注文が本番 DB に入ると売上 · 注文集計 · 客の注文一覧を汚す。このクラスタの
#    APP_PUBLIC_URL が本番アドレスなら拒否する(ops/53 と同じ確認)。
set -euo pipefail

USERS="${USERS:-100000}"
ORDERS_PER_USER="${ORDERS_PER_USER:-20}"
CHUNK="${CHUNK:-1000}"
PRODUCTS="${PRODUCTS:-1000000}"
PRODUCT_ID_OFFSET="${PRODUCT_ID_OFFSET:-1000000}"
USER_ID_OFFSET="${USER_ID_OFFSET:-7000000000}"
ID_OFFSET="${ID_OFFSET:-8000000000}"
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
ORDER_DB="${ORDER_DB:-orderdb}"
USER_DB="${USER_DB:-userdb}"
APP_NS="${APP_NS:-ecommerce}"

HERE="$(cd "$(dirname "$0")" && pwd)"
GEN="$HERE/tools/generate-demo-orders.py"

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }
need() { command -v "$1" >/dev/null || die "$1 が必要です"; }

for v in USERS ORDERS_PER_USER CHUNK PRODUCTS PRODUCT_ID_OFFSET USER_ID_OFFSET ID_OFFSET; do
    [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v は 0 以上の整数"
done

gen() {
    python3 -I "$GEN" --users "$USERS" --orders-per-user "$ORDERS_PER_USER" --chunk "$CHUNK" \
        --user-offset "$USER_ID_OFFSET" --id-offset "$ID_OFFSET" --line-offset "$((ID_OFFSET * 4))" \
        --product-offset "$PRODUCT_ID_OFFSET" --products "$PRODUCTS" "$@"
}

psql_db() {   # psql_db <db> [psql 引数…] — SQL は stdin または -c
    local db="$1"; shift
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -X -q -U "$PG_USER" -d "$db" -v ON_ERROR_STOP=1 "$@"
}

lab_cluster_or_die() {
    need kubectl
    local url
    url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config を読めなかった — kubectl のコンテキストが実習クラスタか"
    case "$url" in
        *ysyproject.com*) die "本番クラスタだ(APP_PUBLIC_URL=$url) — 偽の注文履歴は入れない" ;;
        "") die "APP_PUBLIC_URL が空だ — 実習クラスタ(デモオーバーレイ)か確認できない" ;;
    esac
}

confirm() {
    [ "${YES:-0}" = "1" ] && return 0
    printf '  %s [y/N] ' "$1" >&2
    local a; read -r a
    [ "$a" = "y" ] || [ "$a" = "Y" ] || die "やめます"
}

check_window() {   # バックアップ CronJob(03:00 · 04:00 毎日、05:00 月曜 — k8s/85)と重ならないように — ops/44 と同じ窓
    local h; h=$((10#$(date -u +%H)))
    if [ "$h" -ge 2 ] && [ "$h" -lt 6 ]; then
        [ "${FORCE:-0}" = "1" ] || die "バックアップ時間帯の近くだ(02~06 UTC) — その後に、または FORCE=1"
        warn "バックアップ時間帯だが FORCE=1 — そのまま進む"
    fi
}

range_sql() { echo "order_id BETWEEN $ID_OFFSET AND $((ID_OFFSET + USERS * ORDERS_PER_USER - 1)) AND tracking_id LIKE 'demo-%'"; }

existing() {
    psql_db "$ORDER_DB" -At -c "SELECT count(*) FROM orders.orders WHERE $(range_sql)" | tr -d '[:space:]'
}

cmd_load() {
    need python3
    [ -f "$GEN" ] || die "$GEN がない"
    lab_cluster_or_die
    check_window
    info "対象: $(kubectl config current-context 2>/dev/null || echo '?') · $PG_NS/$PG_DEPLOY · $ORDER_DB"
    gen --estimate | sed 's/^/    /'
    local users
    users="$(psql_db "$USER_DB" -At -c "SELECT count(*) FROM users.users WHERE user_id BETWEEN $USER_ID_OFFSET AND $((USER_ID_OFFSET + USERS - 1)) AND email LIKE '%@demo.invalid'" 2>/dev/null | tr -d '[:space:]' || true)"
    if [ "${users:-0}" != "$USERS" ]; then
        warn "デモユーザーが ${users:-?} 人 — USERS=$USERS より少ないと存在しない客の注文ができる(先に USERS=$USERS ./ops/48-bulk-users.sh load)"
    fi
    local have; have="$(existing)" || die "orders.orders を読めなかった — PG_NS · PG_DEPLOY · ORDER_DB を確認"
    info "この範囲にすでにあるデモ注文: $have 個"
    confirm "注文 $((USERS * ORDERS_PER_USER)) 個を作る(実習クラスタ) — 進めますか?"

    local chunks=$(( (USERS + CHUNK - 1) / CHUNK ))
    local first=$(( have / (CHUNK * ORDERS_PER_USER) ))   # 塊はひとつのトランザクション — 入りきった塊の次から(入れ直しても同じ)
    local i
    for i in $(seq "$first" $((chunks - 1))); do
        gen --chunk-index "$i" | psql_db "$ORDER_DB" >/dev/null \
            || die "バッチ $i 失敗 — 同じコマンドで再実行すれば続きから入れる"
        printf '\r    バッチ %d/%d' $((i + 1)) "$chunks"
    done
    echo
    psql_db "$ORDER_DB" -c "ANALYZE orders.orders; ANALYZE orders.order_product; ANALYZE orders.order_address;" >/dev/null
    cmd_status
}

cmd_status() {
    need kubectl
    info "デモ注文 (id $ID_OFFSET … $((ID_OFFSET + USERS * ORDERS_PER_USER - 1)), tracking_id 'demo-')"
    psql_db "$ORDER_DB" <<SQL
SELECT order_status AS "状態", count(*) FROM orders.orders WHERE $(range_sql) GROUP BY 1 ORDER BY 2 DESC;
SELECT (SELECT count(*) FROM orders.orders) AS "注文 全体",
       (SELECT count(*) FROM orders.order_product) AS "行 全体",
       pg_size_pretty(pg_total_relation_size('orders.orders') + pg_total_relation_size('orders.order_product')
                      + pg_total_relation_size('orders.order_address')) AS "注文 · 行 · 配送先 + インデックス";
SQL
}

cmd_purge() {
    need python3
    lab_cluster_or_die
    info "消すもの: $(existing) 個(tracking_id 'demo-' で id が範囲内の注文とその行 · 配送先だけ)"
    confirm "消しますか?"
    gen --purge | psql_db "$ORDER_DB"
    cmd_status
}

case "${1:-}" in
    estimate) need python3; gen --estimate ;;
    load)     cmd_load ;;
    status)   cmd_status ;;
    purge)    cmd_purge ;;
    *)        sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
