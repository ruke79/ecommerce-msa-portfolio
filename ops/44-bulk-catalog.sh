#!/usr/bin/env bash
# 運用アクション ㊹ — 負荷テスト用商品の大量登録 · 確認 · 削除 (docs/19 §5.1)
#
# ops/tools/generate-catalog-data.py を本番ノードで安全に回すラッパーだ。手でやると漏らしやすいことを代わりに行う:
#
#   · ディスクの余裕(テーブル + インデックス + WAL)とバックアップ時間帯(03:00~05:00 UTC)を先に見る
#   · DB を port-forward で一時的に開き、終われば(失敗しても)閉じる
#   · DB パスワードは Secret から読んで生成器プロセスの環境変数でだけ渡す — 画面 · コマンドライン · シェル履歴に残らない
#   · 途切れても再実行すれば続きから入れる(生成器 --resume)
#   · 投入 · 削除の後にカタログキャッシュを空にする — "products" キャッシュは期限がないので、空にしないと一覧が古い状態のまま残る
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/44-bulk-catalog.sh estimate            # 行数 · 容量 · 時間の推定だけ (既定 200 万個)
#   ./ops/44-bulk-catalog.sh load                # 点検 → 投入(続きから) → キャッシュ削除 → 結果
#   ./ops/44-bulk-catalog.sh status              # 生成範囲に入った商品数 · テーブルサイズ
#   ./ops/44-bulk-catalog.sh purge               # 生成範囲だけ削除 → VACUUM ANALYZE → キャッシュ削除
#   ./ops/44-bulk-catalog.sh flush-cache         # カタログキャッシュだけ削除
#   KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache
#                                                  # フィルターメニューのキャッシュ(FACET_CACHES)は残し商品 · 検索結果だけ — 天井測定の回の間に。
#                                                  # 🐛 2026-11-24 実習(商品 1,000 万): まるごと空にしてから天井を測ると最初のページの検索ごとにメニューを 1.5 秒
#                                                  # 待ち p99 1,518ms · catalog CPU 87% — 本番は FacetWarmer がメニューを常に埋めている(その状態を測る)
#
#   PRODUCTS=500000 ./ops/44-bulk-catalog.sh load   # 個数を変える(purge も同じ値で)
#   PRODUCTS=1000 PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load
#                                                  # 画像ストレージ(S3)がないデモクラスター — シードバッチジョブなしで
#
# 環境変数(既定値):
#   PRODUCTS=2000000  ID_OFFSET=1000000  TAXONOMY=dept  CHUNK=20000
#   PG_NS=postgres PG_SVC=postgres PG_DEPLOY=postgres PG_USER=product PG_DB=productdb LOCAL_PORT=15432
#   APP_NS=ecommerce SECRET=ecommerce-secrets SECRET_KEY=LOCAL_DB_PASSWORD
#   REDIS_NS=redis REDIS_DEPLOY=redis
#   STORAGE_DIR=/var/lib/rancher/k3s/storage   # local-path が PVC を置く場所(ディスクの余裕をここで測る)
#   SKEW=0  SKEW_CATEGORY=  LONG_NAMES=0   # データの形(docs/83 §2.5): 商品の SKEW 割合を一つの大分類に(既定: 重みが最も大きいもの)、
#                        LONG_NAMES=1 なら名前 100 ~ 180 文字。続きの投入は同じ値で(違うと前後の束の形が変わる)
#   PLACEHOLDER_IMAGE=   # 空ならシードバッチジョブが作った色 · 画像 URL が必要。与えると(/パス · http(s))色が空のとき
#                        # シード CSV から入れ、すべての SKU 画像をこのアドレスに — デモ(S3 なし)はフロントが配信する /logo512.png
#   FORCE=1   バックアップ時間帯 · ディスク警告を無視     YES=1   purge の確認を聞かない
#
# ⚠️ 2,000 万個のような大きな値は本番ノードに入れない — ディスク 60~90GB、PostgreSQL Pod のメモリ 512Mi(docs/19 §5.1)。
#
set -euo pipefail

PRODUCTS="${PRODUCTS:-2000000}"
ID_OFFSET="${ID_OFFSET:-1000000}"
TAXONOMY="${TAXONOMY:-dept}"
CHUNK="${CHUNK:-20000}"
PG_NS="${PG_NS:-postgres}"
PG_SVC="${PG_SVC:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-productdb}"
LOCAL_PORT="${LOCAL_PORT:-15432}"
APP_NS="${APP_NS:-ecommerce}"
SECRET="${SECRET:-ecommerce-secrets}"
SECRET_KEY="${SECRET_KEY:-LOCAL_DB_PASSWORD}"
REDIS_NS="${REDIS_NS:-redis}"
REDIS_DEPLOY="${REDIS_DEPLOY:-redis}"
STORAGE_DIR="${STORAGE_DIR:-/var/lib/rancher/k3s/storage}"
PLACEHOLDER_IMAGE="${PLACEHOLDER_IMAGE:-}"

# 商品あたりのテーブル + インデックスのバイト数 — 生成器の MEASURED["bytes_per_product"] と同じ値(ローカル 50 万個の実測)
BYTES_PER_PRODUCT=2108
# カタログが使うキャッシュ名(@Cacheable)。キーは "<名前>::<キー>" だ。
# フィルターメニュー(SearchFilterFacets — カテゴリごと、1,000 万商品では計算がカテゴリあたり数分)は別 — KEEP_FACETS=1 なら残す。
FACET_CACHES="colors_cache sizes_cache details_cache brands_cache"
CACHES="products product products_by_category search_cache $FACET_CACHES"

HERE="$(cd "$(dirname "$0")" && pwd)"
GEN="$HERE/tools/generate-catalog-data.py"
PF_PID=""

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }

cleanup() {
    if [ -n "$PF_PID" ] && kill -0 "$PF_PID" 2>/dev/null; then
        kill "$PF_PID" 2>/dev/null || true
        wait "$PF_PID" 2>/dev/null || true
    fi
}
trap cleanup EXIT INT TERM

need() { command -v "$1" >/dev/null || die "$1 が必要です"; }

psql_in() {
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 "$@"
}

gen() {
    python3 "$GEN" --products "$PRODUCTS" --id-offset "$ID_OFFSET" "$@"
}

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# DB を一時的に開く。終われば trap が閉じる。
open_db() {
    need kubectl
    port_open "$LOCAL_PORT" && die "127.0.0.1:$LOCAL_PORT はすでに誰かが使っている — LOCAL_PORT を変えて再度"
    kubectl -n "$PG_NS" port-forward "svc/$PG_SVC" "$LOCAL_PORT:5432" >/dev/null 2>&1 &
    PF_PID=$!
    for _ in $(seq 1 30); do
        port_open "$LOCAL_PORT" && return 0
        kill -0 "$PF_PID" 2>/dev/null || die "port-forward がすぐに終わった — kubectl -n $PG_NS get svc $PG_SVC を確認"
        sleep 0.5
    done
    die "port-forward が 15秒以内に開かなかった"
}

dsn() { echo "host=127.0.0.1 port=$LOCAL_PORT dbname=$PG_DB user=$PG_USER sslmode=require"; }

# パスワードはこの関数の出力としてだけ通る — 変数に入れて echo したりコマンドライン引数で渡したりしない。
db_password() {
    kubectl -n "$APP_NS" get secret "$SECRET" -o "jsonpath={.data.$SECRET_KEY}" | base64 -d
}

run_gen_db() {
    local pw
    pw="$(db_password)" || die "Secret $APP_NS/$SECRET の $SECRET_KEY を読めなかった"
    [ -n "$pw" ] || die "Secret $APP_NS/$SECRET の $SECRET_KEY が空だ"
    PGPASSWORD="$pw" gen --copy "$(dsn)" "$@"
}

check_python() {
    need python3
    [ -f "$GEN" ] || die "$GEN がない"
    python3 -c 'import psycopg2' 2>/dev/null \
        || die "psycopg2 がない — Ubuntu は sudo apt-get install -y python3-psycopg2 (pip --user は 24.04 では externally-managed で止められる), それ以外は pip install --user psycopg2-binary"
}

check_window() {
    local h
    h=$(date -u +%H)
    # バックアップ CronJob: 03:00 · 04:00 毎日、05:00 月曜(k8s/85)。投入と重なると両方遅くなり、ダンプが半分埋まったテーブルを取り込む。
    if [ "$h" -ge 2 ] && [ "$h" -lt 6 ]; then
        [ "${FORCE:-0}" = "1" ] && { warn "バックアップ時間帯(02~06 UTC)だが FORCE=1 — 進める"; return; }
        die "今はバックアップ時間帯の近くだ(02~06 UTC, 韓国 11~15時)。その後に再度, または FORCE=1"
    fi
}

check_disk() {
    local dir need_kb free_kb
    dir="$STORAGE_DIR"; [ -d "$dir" ] || dir=/
    # テーブル + インデックス × 1.5(投入中の WAL · チェックポイントの余裕)
    need_kb=$(( PRODUCTS * BYTES_PER_PRODUCT * 3 / 2 / 1024 ))
    free_kb=$(df -Pk "$dir" | awk 'NR==2 {print $4}')
    echo "  ディスク($dir): 残り $(( free_kb / 1024 / 1024 )) GiB · 必要 約 $(( need_kb / 1024 / 1024 + 1 )) GiB"
    if [ "$free_kb" -lt "$need_kb" ]; then
        [ "${FORCE:-0}" = "1" ] && { warn "ディスクが足りないかもしれないが FORCE=1 — 進める"; return; }
        die "ディスクが足りない — PRODUCTS を減らすか空きを作ってから再度"
    fi
    # 使い切った後も 10% は残そう — 満杯のノードは kubelet が Pod を追い出す(ディスク圧迫による退避)
    local total_kb
    total_kb=$(df -Pk "$dir" | awk 'NR==2 {print $2}')
    if [ $(( free_kb - need_kb )) -lt $(( total_kb / 10 )) ]; then
        [ "${FORCE:-0}" = "1" ] || die "投入後のディスクの空きが 10% を下回る — ノードが Pod を退去させうる。FORCE=1 で無視"
        warn "投入後のディスクの空きが 10% 未満 — FORCE=1"
    fi
}

flush_cache() {
    local caches="$CACHES" c
    if [ "${KEEP_FACETS:-0}" = "1" ]; then
        caches=""
        for c in $CACHES; do case " $FACET_CACHES " in *" $c "*) ;; *) caches="$caches${caches:+ }$c" ;; esac; done
        info "フィルターメニューのキャッシュは残す(KEEP_FACETS=1 — $FACET_CACHES)"
    fi
    info "カタログキャッシュのクリア ($caches)"
    # パスワードは Pod 内の環境変数(REDIS_PASSWORD)をそのまま使う — 外に取り出さない。
    # 🐛 2026-11-24 実習: 検索結果のキーには空白がある("search_cache::SimpleKey [SearchParamsRequest(search=…, …)]")。
    #    以前は `xargs -n 500 redis-cli del` が空白でキーを切って消せず、「消したキャッシュキー」は見つけた数だった — 天井の回の間に
    #    検索結果キャッシュがそのまま残った。今は行単位(NUL)で渡し、DEL が返した数を数え、残ったキーがあれば失敗で終える。
    kubectl -n "$REDIS_NS" exec "deploy/$REDIS_DEPLOY" -- sh -c '
        export REDISCLI_AUTH="$REDIS_PASSWORD"
        deleted=0; left=0
        for c in '"$caches"'; do
            redis-cli --scan --pattern "$c::*" > /tmp/keys.$$
            if [ -s /tmp/keys.$$ ]; then
                d=$(tr "\n" "\0" < /tmp/keys.$$ | xargs -0 -n 200 redis-cli del | awk "{s += \$1} END {print s + 0}")
                deleted=$((deleted + d))
            fi
            left=$((left + $(redis-cli --scan --pattern "$c::*" | wc -l)))
        done
        rm -f /tmp/keys.$$
        echo "  消したキャッシュキー: $deleted · 残ったキー: $left"
        [ "$left" -eq 0 ] || { echo "  残ったキャッシュキーがある — その間にリクエストが再び埋めたか消せなかった" >&2; exit 3; }'
}

status() {
    local lo=$(( ID_OFFSET + 1 )) hi=$(( ID_OFFSET + PRODUCTS ))
    info "生成範囲 id $lo ~ $hi ($PG_DB)"
    psql_in -v lo="$lo" -v hi="$hi" <<'SQL'
SELECT count(*) AS "入った商品", min(product_id) AS "最初の id", max(product_id) AS "最後の id"
  FROM product.product WHERE product_id BETWEEN :lo AND :hi;
SELECT c.relname AS "表",
       to_char(c.reltuples::bigint, 'FM999,999,999') AS "行(推定)",
       pg_size_pretty(pg_total_relation_size(c.oid)) AS "表 + インデックス"
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname = 'product' AND c.relname IN ('product', 'product_sku', 'product_size', 'product_subcategory')
 ORDER BY pg_total_relation_size(c.oid) DESC;
SELECT pg_size_pretty(pg_database_size(current_database())) AS "productdb 全体";
SQL
}

cmd_estimate() {
    need python3
    python3 "$GEN" --products "$PRODUCTS" --estimate
}

cmd_load() {
    info "点検 — 商品 $PRODUCTS 件, 分類 $TAXONOMY"
    check_python
    need kubectl
    check_window
    check_disk
    open_db
    info "投入 — 途切れたら同じコマンドを再実行すれば続きから入れる"
    local extra=()
    [ -n "$PLACEHOLDER_IMAGE" ] && extra+=(--placeholder-image "$PLACEHOLDER_IMAGE")
    if [ -n "${SKEW:-}" ] && [ "$SKEW" != "0" ]; then
        [[ "$SKEW" =~ ^(0(\.[0-9]+)?|1(\.0+)?)$ ]] || die "SKEW は 0 ~ 1 の数"
        extra+=(--skew "$SKEW")
        [ -n "${SKEW_CATEGORY:-}" ] && extra+=(--skew-category "$SKEW_CATEGORY")
    fi
    [ "${LONG_NAMES:-0}" = "1" ] && extra+=(--long-names)
    run_gen_db --taxonomy "$TAXONOMY" --chunk "$CHUNK" --resume --yes ${extra[@]+"${extra[@]}"}
    flush_cache
    status
    echo
    echo "  次: 負荷測定  ./ops/14-load-test.sh"
    echo "        終わったら    PRODUCTS=$PRODUCTS ./ops/44-bulk-catalog.sh purge"
}

cmd_purge() {
    local lo=$(( ID_OFFSET + 1 )) hi=$(( ID_OFFSET + PRODUCTS ))
    check_python
    need kubectl
    if [ "${YES:-0}" != "1" ]; then
        echo "商品 id $lo ~ $hi とその SKU · サイズ · 分類の紐付けを消す(元の商品は残る)。"
        local answer=""
        read -r -p "続けるには yes を入力: " answer || true
        [ "$answer" = "yes" ] || die "取り消した"
    fi
    open_db
    run_gen_db --purge --yes
    info "VACUUM ANALYZE — 消した領域を再利用できるように(ディスクに返してもらうには VACUUM FULL — 表をロックする)"
    psql_in -c "VACUUM ANALYZE product.product, product.product_sku, product.product_size, product.product_subcategory, product.product_details, product.product_qa"
    flush_cache
    status
}

case "${1:-}" in
    estimate)    cmd_estimate ;;
    load)        cmd_load ;;
    status)      need kubectl; status ;;
    purge)       cmd_purge ;;
    flush-cache) need kubectl; flush_cache ;;
    *) sed -n '2,34p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
