#!/usr/bin/env bash
# 運用アクション 77 — レビューの大量生成 · 確認 · 削除 (docs/122)
#
# ops/tools/generate-demo-reviews.py が出した SQL を PostgreSQL Pod の psql に流し込む。デモ商品(ops/44)にだけレビュー · いいねを積み、
# 商品の評価をレビュー平均に合わせる(元の値は残しておき purge が戻す)。投稿者はログインできないアカウント。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/77-bulk-reviews.sh estimate            # 行数 · 容量 · 毎日の評価照合が呼ぶ商品数(クラスタには触れない)
#   ./ops/77-bulk-reviews.sh load                # 点検 → 投稿者 → レビュー(再実行すると続きから) → 評価 → キャッシュを空に → 結果
#   ./ops/77-bulk-reviews.sh ratings             # 評価を合わせる · キャッシュを空にするだけをもう一度(load がその手前で途切れたとき)
#   ./ops/77-bulk-reviews.sh status              # 件数 · レビューの多い商品 · 計測のはしご(0 · 10 · 100 · 1,000 · 上限)の商品 id · 表のサイズ
#   ./ops/77-bulk-reviews.sh purge               # 作ったものだけを消し、評価を戻す
#
# 環境変数(既定値 — ラボ 400 万):
#   REVIEWS=4000000  PRODUCT_SHARE=0.3  PER_PRODUCT_CAP=5000  REVIEWERS=20000  LIKES_PER_REVIEW=0.5  ZIPF=1.0
#   CHUNK=50000(レビュー · 一トランザクション — 続きから入れるときは変えない)
#   PRODUCTS=2000000  PRODUCT_ID_OFFSET=1000000          # ops/44  で入れた範囲のまま
#   LAG_MAX_S=60  LAG_WAIT_S=1800                        # スタンバイの再生がこれより遅れたら束の間で待つ · これだけ待っても変わらなければ止まる
#   PG_NS=postgres PG_DEPLOY=postgres PG_CONTAINER=postgres PG_USER=product USER_DB=userdb PRODUCT_DB=productdb
#   APP_NS=ecommerce   FORCE=1(バックアップの時間帯 02~06 UTC を無視)   YES=1(確認を尋ねない)   ALLOW_PROD=1(本番での purge)
#
# ⚠️ 本番の load はまだ拒否する — 毎日の評価照合がレビューの付いた商品ごとに catalog を一回ずつ呼ぶ(docs/122 §2 R4)。それを直した版が
#    本番に出てから開く(4 段階)。実際に売る商品にはどこでも入れない — 商品範囲の点検は切れない。
set -euo pipefail

REVIEWS="${REVIEWS:-4000000}"
PRODUCT_SHARE="${PRODUCT_SHARE:-0.3}"
PER_PRODUCT_CAP="${PER_PRODUCT_CAP:-5000}"
REVIEWERS="${REVIEWERS:-20000}"
LIKES_PER_REVIEW="${LIKES_PER_REVIEW:-0.5}"
ZIPF="${ZIPF:-1.0}"
CHUNK="${CHUNK:-50000}"
PRODUCTS="${PRODUCTS:-2000000}"
PRODUCT_ID_OFFSET="${PRODUCT_ID_OFFSET:-1000000}"
LAG_MAX_S="${LAG_MAX_S:-60}"
LAG_WAIT_S="${LAG_WAIT_S:-1800}"
LAG_POLL_S="${LAG_POLL_S:-15}"
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_CONTAINER="${PG_CONTAINER:-postgres}"
PG_USER="${PG_USER:-product}"
USER_DB="${USER_DB:-userdb}"
PRODUCT_DB="${PRODUCT_DB:-productdb}"
APP_NS="${APP_NS:-ecommerce}"

HERE="$(cd "$(dirname "$0")" && pwd)"
GEN="$HERE/tools/generate-demo-reviews.py"
CACHE_TOOL="${CACHE_TOOL:-$HERE/76-cache-shards.sh}"
# 評価が入っている catalog のキャッシュ — フィルターメニューのキャッシュ(色 · サイズ …)には評価がない
RATING_CACHES="products product products_by_category search_cache"
MARK="created_by = 'demo-review-generator'"
REVIEW_RANGE="review_id BETWEEN 9000000000 AND 9499999999 AND $MARK"
REVIEWER_RANGE="user_id BETWEEN 6000000000 AND 6999999999 AND $MARK"

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }
need() { command -v "$1" >/dev/null || die "$1 が必要です"; }

for v in REVIEWS PER_PRODUCT_CAP REVIEWERS CHUNK PRODUCTS PRODUCT_ID_OFFSET LAG_MAX_S LAG_WAIT_S LAG_POLL_S; do
    [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v は 0 以上の整数"
done
for v in PRODUCT_SHARE LIKES_PER_REVIEW ZIPF; do
    [[ "${!v}" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "$v は 0 以上の数"
done

gen() {
    python3 -I "$GEN" --reviews "$REVIEWS" --products "$PRODUCTS" --product-offset "$PRODUCT_ID_OFFSET" --share "$PRODUCT_SHARE" \
        --cap "$PER_PRODUCT_CAP" --reviewers "$REVIEWERS" --likes "$LIKES_PER_REVIEW" --zipf "$ZIPF" --chunk "$CHUNK" "$@"
}

psql_db() {   # psql_db <db> [psql 引数…] — SQL は stdin または -c
    local db="$1"; shift
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- psql -X -q -U "$PG_USER" -d "$db" -v ON_ERROR_STOP=1 "$@"
}

scalar() { psql_db "$1" -At -c "$2" </dev/null | tr -d '[:space:]'; }

cluster_kind() {   # lab | prod — 分からなければ止まる
    local url
    url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config を読めなかった — kubectl のコンテキストを確認"
    case "$url" in
        *ysyproject.com*) echo prod ;;
        "") die "APP_PUBLIC_URL が空だ — ラボか本番か分からない" ;;
        *) echo lab ;;
    esac
}

confirm() {
    [ "${YES:-0}" = "1" ] && return 0
    printf '  %s [y/N] ' "$1" >&2
    local a; read -r a
    [ "$a" = "y" ] || [ "$a" = "Y" ] || die "やめます"
}

check_window() {   # バックアップの CronJob(k8s/85)と重ならないように — ops/44 · ops/54 と同じ時間帯
    local h; h=$((10#$(date -u +%H)))
    if [ "$h" -ge 2 ] && [ "$h" -lt 6 ]; then
        [ "${FORCE:-0}" = "1" ] || die "バックアップ時間帯の近くだ(02~06 UTC) — その後に、または FORCE=1"
        warn "バックアップ時間帯だが FORCE=1 — そのまま進む"
    fi
}

# 🔴 デモ商品にだけ — 商品の行には「デモ」の印がないので範囲で見る。ops/44 は範囲を隙間なく埋め、終わるとシーケンスを範囲の上へ上げる。
#    だから ① 範囲内の商品数 = PRODUCTS ② シーケンス ≥ 範囲の終わり(これから作る本物の商品が範囲に入らない)の両方が必要。
check_products() {
    local lo=$((PRODUCT_ID_OFFSET + 1)) hi=$((PRODUCT_ID_OFFSET + PRODUCTS)) n seq last
    n="$(scalar "$PRODUCT_DB" "SELECT count(*) FROM product.product WHERE product_id BETWEEN $lo AND $hi")" \
        || die "product.product を読めなかった — PG_NS · PG_DEPLOY · PG_USER · PRODUCT_DB を確認"
    [ "$n" = "$PRODUCTS" ] || die "商品 id $lo … $hi に ${n:-?} 個 — PRODUCTS=$PRODUCTS と違う。ops/44 で入れた範囲(PRODUCTS · PRODUCT_ID_OFFSET)をそのまま渡す"
    seq="$(scalar "$PRODUCT_DB" "SELECT pg_get_serial_sequence('product.product', 'product_id')")"
    [[ "$seq" =~ ^[a-z_.]+$ ]] || die "商品 id のシーケンスが見つからなかった"
    last="$(scalar "$PRODUCT_DB" "SELECT last_value FROM $seq")"
    [[ "$last" =~ ^[0-9]+$ ]] && [ "$last" -ge "$hi" ] \
        || die "商品 id のシーケンス(${last:-?})が範囲の終わり($hi)より低い — 本物の商品がこの範囲にできうる。偽のレビューは入れない"
}

wait_replay() {   # スタンバイの再生遅れ — 12-09 の埋めで最大 78 分遅れた(docs/111 §3)
    local lag waited=0
    while :; do
        lag="$(scalar "$USER_DB" "SELECT coalesce(max(extract(epoch FROM replay_lag)), 0)::int FROM pg_stat_replication")"
        [[ "$lag" =~ ^[0-9]+$ ]] || die "スタンバイの再生遅れを読めなかった"
        [ "$lag" -gt "$LAG_MAX_S" ] || return 0
        [ "$waited" -lt "$LAG_WAIT_S" ] || die "スタンバイの再生が ${lag} 秒遅れたまま ${waited} 秒 — 止まる。追いついたら同じコマンドで続きから"
        printf '\n'; warn "スタンバイの再生が ${lag} 秒遅れ(しきい値 ${LAG_MAX_S} 秒) — ${LAG_POLL_S} 秒待つ"
        sleep "$LAG_POLL_S"; waited=$((waited + LAG_POLL_S))
    done
}

flush_caches() {
    local c
    for c in $RATING_CACHES; do
        APPLY=1 "$CACHE_TOOL" flush "$c" </dev/null || warn "キャッシュ '$c' を空にできなかった — APPLY=1 ./ops/76-cache-shards.sh flush $c (それまでは古い評価が見える)"
    done
}

sync_ratings() {
    info "商品の評価をレビュー平均に — 元の値は $PRODUCT_DB の demo_seed.review_rating_backup に"
    local csv; csv="$(mktemp)"
    # 先にファイルへ — 読み取りが途中で切れて半分だけ適用されないように
    if ! psql_db "$USER_DB" -c "$(gen --rating-sql export)" </dev/null > "$csv"; then rm -f "$csv"; die "平均を読めなかった"; fi
    if [ ! -s "$csv" ]; then rm -f "$csv"; die "デモのレビューがない — 先に load"; fi
    if ! { gen --rating-sql head; cat "$csv"; gen --rating-sql tail; } | psql_db "$PRODUCT_DB" >/dev/null; then
        rm -f "$csv"; die "評価を合わせられなかった — ratings でもう一度"
    fi
    echo "    商品 $(wc -l < "$csv" | tr -d ' ') 個"
    rm -f "$csv"
    flush_caches
}

cmd_load() {
    need python3; need kubectl
    local kind; kind="$(cluster_kind)"
    [ "$kind" = lab ] \
        || die "本番クラスタだ — 評価照合の修正(docs/122 §6 R4)が本番に出てから開く。いまはラボにだけ入れる"
    check_window
    info "対象: $(kubectl config current-context 2>/dev/null || echo '?') · $PG_NS/$PG_DEPLOY · $USER_DB · $PRODUCT_DB"
    gen --estimate | sed 's/^/    /'
    check_products
    local have; have="$(scalar "$USER_DB" "SELECT count(*) FROM users.review WHERE $REVIEW_RANGE")" || die "users.review を読めなかった"
    [[ "$have" =~ ^[0-9]+$ ]] || die "users.review を読めなかった"
    info "すでにあるデモのレビュー: $have 個"
    [ "$have" -le "$REVIEWS" ] || die "すでにもっと多い(REVIEWS=$REVIEWS) — 値を変えるなら先に purge"
    [ "$have" -eq "$REVIEWS" ] || [ $((have % CHUNK)) -eq 0 ] \
        || die "ある数が束の大きさ(CHUNK=$CHUNK)で割り切れない — 入れたときの REVIEWS · CHUNK をそのまま渡すか purge の後でもう一度"
    confirm "レビュー $((REVIEWS - have)) 個を追加する — 進めるか?"

    gen --reviewers-sql | psql_db "$USER_DB" >/dev/null || die "投稿者を入れられなかった"
    local n; n="$(scalar "$USER_DB" "SELECT count(*) FROM users.users WHERE $REVIEWER_RANGE AND NOT enabled AND password IS NULL")"
    [ "${n:-0}" -ge "$REVIEWERS" ] || die "ログインできない投稿者が ${n:-?} 名 — REVIEWERS=$REVIEWERS より少ない"

    local chunks=$(( (REVIEWS + CHUNK - 1) / CHUNK )) i
    for ((i = have / CHUNK; have < REVIEWS && i < chunks; i++)); do   # 束は一トランザクション — 入りきった束の次から
        wait_replay
        gen --chunk-index "$i" | psql_db "$USER_DB" >/dev/null || die "束 $i 失敗 — 同じコマンドで再実行すると続きから入れる"
        printf '\r    バッチ %d/%d' $((i + 1)) "$chunks"
    done
    echo
    have="$(scalar "$USER_DB" "SELECT count(*) FROM users.review WHERE $REVIEW_RANGE")"
    [ "$have" = "$REVIEWS" ] || die "入れた後 $have 個 — REVIEWS=$REVIEWS と違う(前の投入と値が違った)。purge の後でもう一度"
    psql_db "$USER_DB" -c "ANALYZE users.review" -c "ANALYZE users.review_style" -c "ANALYZE users.review_like" -c "ANALYZE users.users" </dev/null >/dev/null
    sync_ratings
    cmd_status
    warn "毎日 18:40 UTC の評価照合がレビューの付いた商品ごとに catalog を呼ぶ — その時刻のほかの計測と重ならないように(docs/122 §5 ③)"
}

cmd_ratings() {
    need python3; need kubectl
    local kind; kind="$(cluster_kind)"
    [ "$kind" = lab ] || [ "${ALLOW_PROD:-0}" = 1 ] || die "本番クラスタだ — ALLOW_PROD=1 でのみ"
    check_products
    sync_ratings
}

cmd_status() {
    need python3; need kubectl
    info "デモのレビュー(created_by 'demo-review-generator')"
    psql_db "$USER_DB" <<SQL
SELECT (SELECT count(*) FROM users.review WHERE $REVIEW_RANGE) AS "デモのレビュー",
       (SELECT count(*) FROM users.review) AS "レビュー全体",
       (SELECT count(*) FROM users.review_like) AS "いいね全体",
       (SELECT count(*) FROM users.users WHERE $REVIEWER_RANGE) AS "投稿者",
       pg_size_pretty(pg_total_relation_size('users.review') + pg_total_relation_size('users.review_style')
                      + pg_total_relation_size('users.review_like')) AS "レビュー · スタイル · いいね + インデックス";
SELECT product_id AS "レビューの多い商品", count(*) AS "レビュー" FROM users.review WHERE $REVIEW_RANGE GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 5;
SQL
    info "計測のはしご — 商品 id · 決めたレビュー数 · いまの数"
    local pid want
    while read -r pid want; do
        printf '    %s  %6s  %6s\n' "$pid" "$want" "$(scalar "$USER_DB" "SELECT count(*) FROM users.review WHERE product_id = $pid")"
    done < <(gen --ladder)
}

cmd_purge() {
    need python3; need kubectl
    local kind; kind="$(cluster_kind)"
    [ "$kind" = lab ] || [ "${ALLOW_PROD:-0}" = 1 ] || die "本番クラスタだ — 消すなら ALLOW_PROD=1"
    check_window
    info "消すもの: デモのレビュー $(scalar "$USER_DB" "SELECT count(*) FROM users.review WHERE $REVIEW_RANGE") 個とそのいいね · 投稿者、評価は元の値へ"
    confirm "消しますか?"
    # レビューが先 — 評価から戻すとその間に照合がまた上書きする
    gen --purge | psql_db "$USER_DB" >/dev/null || die "レビューを消せなかった — 評価はそのままにした。同じコマンドでもう一度"
    gen --rating-sql restore | psql_db "$PRODUCT_DB" >/dev/null || die "評価を戻せなかった — 同じコマンドでもう一度(レビューは消した)"
    flush_caches
    cmd_status
}

case "${1:-}" in
    estimate) need python3; gen --estimate ;;
    load)     cmd_load ;;
    ratings)  cmd_ratings ;;
    status)   cmd_status ;;
    purge)    cmd_purge ;;
    *)        sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
