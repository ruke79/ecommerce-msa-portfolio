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
need() { command -v "$1" >/dev/null || die "$1 이 필요합니다"; }

for v in USERS ORDERS_PER_USER CHUNK PRODUCTS PRODUCT_ID_OFFSET USER_ID_OFFSET ID_OFFSET; do
    [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v 는 0 이상의 정수"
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
        || die "ecommerce-config 를 읽지 못했다 — kubectl 컨텍스트가 실습 클러스터인지"
    case "$url" in
        *ysyproject.com*) die "운영 클러스터다(APP_PUBLIC_URL=$url) — 가짜 주문 이력은 넣지 않는다" ;;
        "") die "APP_PUBLIC_URL 이 비어 있다 — 실습 클러스터(데모 오버레이)인지 확인할 수 없다" ;;
    esac
}

confirm() {
    [ "${YES:-0}" = "1" ] && return 0
    printf '  %s [y/N] ' "$1" >&2
    local a; read -r a
    [ "$a" = "y" ] || [ "$a" = "Y" ] || die "그만둡니다"
}

check_window() {   # バックアップ CronJob(03:00 · 04:00 毎日、05:00 月曜 — k8s/85)と重ならないように — ops/44 と同じ窓
    local h; h=$((10#$(date -u +%H)))
    if [ "$h" -ge 2 ] && [ "$h" -lt 6 ]; then
        [ "${FORCE:-0}" = "1" ] || die "백업 시간대 근처다(02~06 UTC) — 그 뒤에, 또는 FORCE=1"
        warn "백업 시간대지만 FORCE=1 — 그대로 간다"
    fi
}

range_sql() { echo "order_id BETWEEN $ID_OFFSET AND $((ID_OFFSET + USERS * ORDERS_PER_USER - 1)) AND tracking_id LIKE 'demo-%'"; }

existing() {
    psql_db "$ORDER_DB" -At -c "SELECT count(*) FROM orders.orders WHERE $(range_sql)" | tr -d '[:space:]'
}

cmd_load() {
    need python3
    [ -f "$GEN" ] || die "$GEN 이 없다"
    lab_cluster_or_die
    check_window
    info "대상: $(kubectl config current-context 2>/dev/null || echo '?') · $PG_NS/$PG_DEPLOY · $ORDER_DB"
    gen --estimate | sed 's/^/    /'
    local users
    users="$(psql_db "$USER_DB" -At -c "SELECT count(*) FROM users.users WHERE user_id BETWEEN $USER_ID_OFFSET AND $((USER_ID_OFFSET + USERS - 1)) AND email LIKE '%@demo.invalid'" 2>/dev/null | tr -d '[:space:]' || true)"
    if [ "${users:-0}" != "$USERS" ]; then
        warn "데모 사용자가 ${users:-?}명 — USERS=$USERS 보다 적으면 없는 손님의 주문이 생긴다(먼저 USERS=$USERS ./ops/48-bulk-users.sh load)"
    fi
    local have; have="$(existing)" || die "orders.orders 를 읽지 못했다 — PG_NS · PG_DEPLOY · ORDER_DB 확인"
    info "이 범위에 이미 있는 데모 주문: $have 개"
    confirm "주문 $((USERS * ORDERS_PER_USER)) 개를 만든다(실습 클러스터) — 진행할까?"

    local chunks=$(( (USERS + CHUNK - 1) / CHUNK ))
    local first=$(( have / (CHUNK * ORDERS_PER_USER) ))   # 塊はひとつのトランザクション — 入りきった塊の次から(入れ直しても同じ)
    local i
    for i in $(seq "$first" $((chunks - 1))); do
        gen --chunk-index "$i" | psql_db "$ORDER_DB" >/dev/null \
            || die "묶음 $i 실패 — 같은 명령으로 다시 실행하면 이어서 넣는다"
        printf '\r    묶음 %d/%d' $((i + 1)) "$chunks"
    done
    echo
    psql_db "$ORDER_DB" -c "ANALYZE orders.orders; ANALYZE orders.order_product; ANALYZE orders.order_address;" >/dev/null
    cmd_status
}

cmd_status() {
    need kubectl
    info "데모 주문 (id $ID_OFFSET … $((ID_OFFSET + USERS * ORDERS_PER_USER - 1)), tracking_id 'demo-')"
    psql_db "$ORDER_DB" <<SQL
SELECT order_status AS "상태", count(*) FROM orders.orders WHERE $(range_sql) GROUP BY 1 ORDER BY 2 DESC;
SELECT (SELECT count(*) FROM orders.orders) AS "주문 전체",
       (SELECT count(*) FROM orders.order_product) AS "줄 전체",
       pg_size_pretty(pg_total_relation_size('orders.orders') + pg_total_relation_size('orders.order_product')
                      + pg_total_relation_size('orders.order_address')) AS "주문 · 줄 · 배송지 + 인덱스";
SQL
}

cmd_purge() {
    need python3
    lab_cluster_or_die
    info "지울 것: $(existing) 개(tracking_id 'demo-' 이고 id 가 범위 안인 주문과 그 줄 · 배송지만)"
    confirm "지울까?"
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
