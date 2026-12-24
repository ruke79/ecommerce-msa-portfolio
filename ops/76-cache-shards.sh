#!/usr/bin/env bash
#
# 運用アクション ㊻ — キャッシュ層(docs/120)。共用 Redis のキャッシュ分の棚卸し(C0) · キャッシュシャードの状態 · シャード数変更の計画と後片付け(C1 ~)。
#
# 使い方:
#   ./ops/76-cache-shards.sh inventory              # 名前(接頭辞)ごとのキー数 · メモリ推定 · 寿命なしキーの標本
#   SAMPLE=50 ./ops/76-cache-shards.sh inventory    # 接頭辞ごとに MEMORY USAGE · TTL を見るキー数(既定 30)
#   ./ops/76-cache-shards.sh status                 # ConfigMap の段階 · シャードごとのキー数 · メモリ · ヒット率 · 追い出し
#   ./ops/76-cache-shards.sh plan '<新しい一覧>'     # 今のシャードのキーが新しい一覧でどこへ移るか(取り分) · 三段階のコマンド
#   ./ops/76-cache-shards.sh retire-previous        # 今のリング(SHARDS)で主でないキーの数(乾式) — APPLY=1 なら消す(UNLINK)
#   ./ops/76-cache-shards.sh flush <キャッシュ名>     # 全シャード(オフなら共用 Redis)の '<名前>::*' キー数(乾式) — APPLY=1 なら消す
#   ./ops/76-cache-shards.sh repro prepare [余裕 MB] # 実習だけ — 共用 Redis の上限を「今の使用量 + 余裕(既定 4MB)」に下げ、追い出しカウンタを 0 に
#   ./ops/76-cache-shards.sh repro report           # 実習だけ — 共用 Redis · シャードの使用量 · 上限 · 追い出し(prepare 以降)
#   ./ops/76-cache-shards.sh repro restore          # 実習だけ — 上限を prepare 前の値に。計測が終わったら必ず(docs/120 §8-1)
#
# シャード一覧は ConfigMap(ecommerce-config の CACHE_REDIS_SHARDS · _EVICT_ALSO)から読む — SHARDS= · EVICT_ALSO= で上書きできる。
# シャード id = redis 名前空間の Deployment 名(k8s/90 cache-redis-0 …)。主の計算は ops/tools/cache_shard_ring.py — Java と同じ
# ハッシュ(試験ベクトル一つ)なのでリポジトリのチェックアウトで動かす(スクリプトだけコピーしたら RING_PY= でそのファイルを指す)。
# シャード数の変更は三段階(docs/120 §4-4): ① SHARDS=旧 · EVICT_ALSO=新 ② SHARDS=新 · EVICT_ALSO=旧 → retire-previous ③ EVICT_ALSO を空に。
#
# 方法: ポッド内の redis-cli --scan(-i 0.01 — SCAN 一回ごとに休む、KEYS は使わない)でキー名だけを受けて接頭辞で数える。
#   接頭辞 = Spring キャッシュのキーなら '::' の前(キャッシュ名)、でなければ最初の ':' の前。接頭辞ごとに数キーだけ MEMORY USAGE · TTL を聞き
#   平均 × キー数で推定する。結果は docs/120 §8 に書く — キャッシュが共用メモリの半分を超えるかノードの上限に近づけば C1 を急ぐ。
# 🔒 キー名は出さない(ユーザー id を含むキーがある) — 接頭辞と数だけ。パスワードはポッド内の環境変数だけ(外に出ない)。
set -euo pipefail
REDIS_NS="${REDIS_NAMESPACE:-redis}"
# 共用 Redis — 空なら Sentinel に今の主を聞く(旧 redis は 2026-12-24 に 0 レプリカ — docs/136 §3 ③)
REDIS_TARGET="${REDIS_TARGET:-}"
REDIS_CONTAINER="${REDIS_CONTAINER:-}"
SAMPLE="${SAMPLE:-30}"
APP_NS="${APP_NAMESPACE:-ecommerce}"
RING_PY="${RING_PY:-$(cd "$(dirname "$0")" && pwd)/tools/cache_shard_ring.py}"

die()  { echo "ERROR: $*" >&2; exit 1; }
info() { echo ">>> $*"; }

# 共用 Redis の今の主 — Sentinel 三つに順に聞き(主が s-0 に移っていることがある)、誰も答えなければ(切り替え前 · 実習 fresh)
# 旧 redis。書き込み(flush · CONFIG SET)があるので複製へ行ってはいけない。一度決めたら聞き直さない。
resolve_redis_target() {
    [ -n "$REDIS_TARGET" ] && return 0
    local s h
    for s in redis-sentinel-a-0 redis-sentinel-a-1 redis-sentinel-s-0; do
        h="$(kubectl -n "$REDIS_NS" exec "$s" -c sentinel -- sh -c \
            'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -p 26379 SENTINEL get-master-addr-by-name ecommerce' </dev/null 2>/dev/null \
            | tr -d '\r' | sed -n 1p)" || h=""
        case "$h" in redis-ha-?-0.*) REDIS_TARGET="pod/${h%%.*}"; REDIS_CONTAINER=redis; return 0 ;; esac
    done
    REDIS_TARGET=deploy/redis
}
# ポッド内の redis-cli — 引数はそのまま、コマンドは stdin でも受ける
rcli() {
    kubectl -n "$REDIS_NS" exec -i "$REDIS_TARGET" ${REDIS_CONTAINER:+-c "$REDIS_CONTAINER"} -- \
        sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"' rcli "$@"
}
# キャッシュシャード一つの redis-cli — シャード id = Deployment 名
rcli_at() { local id="$1"; shift; kubectl -n "$REDIS_NS" exec -i "deploy/$id" -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"' rcli "$@"; }

# ConfigMap の値(環境変数があればそれ)
cm_value() {   # cm_value <キー> <上書きの値>
    if [ -n "${2+x}" ] && [ -n "$2" ]; then printf '%s' "$2"; return; fi
    kubectl -n "$APP_NS" get configmap ecommerce-config -o "jsonpath={.data.$1}" 2>/dev/null || true
}

# 一覧のシャード id(行ごと) — 形が違えば止まる
shard_ids() { python3 -I "$RING_PY" ids "$1"; }

need_ring() {
    command -v kubectl >/dev/null || die "kubectl がありません"
    command -v python3 >/dev/null || die "python3 がありません"
    [ -f "$RING_PY" ] || die "主の計算ファイルがありません: $RING_PY — リポジトリのチェックアウトで動かすか RING_PY= で指してください"
}

# シャード一つのキー名(SCAN — 休みながら、KEYS なし)をファイルへ
scan_shard() { rcli_at "$1" --scan --count 1000 -i 0.01 | tr -d '\r' > "$2"; }

cmd_status() {
    need_ring
    local shards also id info
    shards="$(cm_value CACHE_REDIS_SHARDS "${SHARDS:-}")"
    also="$(cm_value CACHE_REDIS_SHARDS_EVICT_ALSO "${EVICT_ALSO:-}")"
    if [ -z "$shards" ]; then
        info "キャッシュ層シャード オフ — CACHE_REDIS_SHARDS が空(キャッシュは共用 Redis)。取り分は inventory で"
        return 0
    fi
    shard_ids "$shards" > /dev/null; [ -z "$also" ] || shard_ids "$also" > /dev/null
    info "リング — 読み · 書き: $(shard_ids "$shards" | tr '\n' ' ')"
    if [ -n "$also" ]; then
        echo "  削除も: $(shard_ids "$also" | tr '\n' ' ')— 二つのリングの期間(docs/120 §4-4)。ロールアウトが終わったら次の段階へ"
    fi
    printf '  %-16s %10s %9s %9s %8s %10s\n' シャード キー "使用 MB" "上限 MB" ヒット率 追い出し
    for id in $( (shard_ids "$shards"; [ -z "$also" ] || shard_ids "$also") | awk '!seen[$0]++'); do
        if ! info="$( { rcli_at "$id" INFO memory && rcli_at "$id" INFO stats && rcli_at "$id" DBSIZE | sed 's/^/dbsize:/'; } 2>/dev/null | tr -d '\r')"; then
            printf '  %-16s %s\n' "$id" "⚠️ 届かない(ポッド · パスワードを確認) — アプリは遮断器でその分を DB へ送る"
            continue
        fi
        INFO_TEXT="$info" python3 - "$id" <<'EOF'
import os, sys
v = dict(l.split(":", 1) for l in os.environ["INFO_TEXT"].splitlines() if ":" in l and not l.startswith("#"))
h, m = int(v.get("keyspace_hits", 0)), int(v.get("keyspace_misses", 0))
ratio = f"{h / (h + m) * 100:.1f}%" if h + m else "-"
mb = lambda k: f"{int(v.get(k, 0)) / 1048576:.1f}"
keys, evicted = v.get("dbsize", "?"), v.get("evicted_keys", "?")
print(f"  {sys.argv[1]:<16} {keys:>10} {mb('used_memory'):>9} {mb('maxmemory'):>9} {ratio:>8} {evicted:>10}")
EOF
    done
    echo "  ※ ヒット率 · 追い出しは Redis 起動後の累積。アプリ側の遮断器は指標 cache_shard_breaker_open · 削除失敗は cache_shard_evict_failures"
}

cmd_plan() {
    need_ring
    local new="${1:-}" cur id
    [ -n "$new" ] || die "新しい一覧を渡してください — 例: plan 'cache-redis-0@cache-redis-0.redis.svc.cluster.local:6379,cache-redis-1@cache-redis-1.redis.svc.cluster.local:6379'"
    cur="$(cm_value CACHE_REDIS_SHARDS "${SHARDS:-}")"
    [ -n "$cur" ] || die "今の CACHE_REDIS_SHARDS が空 — 初めて有効にするときは plan は要らない(共用 → シャード: キャッシュは空から始まって埋まる)"
    shard_ids "$new" > /dev/null; shard_ids "$cur" > /dev/null
    tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
    for id in $(shard_ids "$cur"); do
        scan_shard "$id" "$tmp/keys.$id" || die "$id を走査できなかった"
    done
    info "移る取り分 — 今 $(shard_ids "$cur" | tr '\n' ' ')→ 新 $(shard_ids "$new" | tr '\n' ' ')(キー名は出しません)"
    python3 -I "$RING_PY" plan "$cur" "$new" "$tmp"
    cat <<EOT
  三段階(docs/120 §4-4 — 一度に変えるとローリング中に旧ポッドが旧い主だけを消し、古い値が残る):
    ⓪ 新しいシャードを立てる(k8s/90 — アプリは知らない)
    ① CACHE_REDIS_SHARDS=今 · CACHE_REDIS_SHARDS_EVICT_ALSO=新 → ops/28 --config-only --restart catalog-service --restart cart-service → ロールアウト完了
    ② CACHE_REDIS_SHARDS=新 · CACHE_REDIS_SHARDS_EVICT_ALSO=今 → 同じコマンド → ロールアウト完了 → $0 retire-previous(乾式) → APPLY=1
    ③ CACHE_REDIS_SHARDS_EVICT_ALSO を空に → 同じコマンド
  移った分はそのシャードで外れて DB へ行く — セール前なら一日前に(docs/120 §12-5)
EOT
}

cmd_retire_previous() {
    need_ring
    local shards also id n
    shards="$(cm_value CACHE_REDIS_SHARDS "${SHARDS:-}")"
    also="$(cm_value CACHE_REDIS_SHARDS_EVICT_ALSO "${EVICT_ALSO:-}")"
    [ -n "$shards" ] || die "CACHE_REDIS_SHARDS が空 — 片付けるシャードがない"
    [ -n "$also" ] || die "CACHE_REDIS_SHARDS_EVICT_ALSO が空 — 二つのリングの期間(②)でだけ使う(docs/120 §4-4)"
    shard_ids "$shards" > /dev/null; shard_ids "$also" > /dev/null
    # ロールアウトが終わっていなければ旧設定のポッドがまだ旧リングに書く — 消した後にまたできる
    if [ -z "${SKIP_ROLLOUT_CHECK:-}" ]; then
        for d in catalog-service cart-service; do
            kubectl -n "$APP_NS" rollout status "deploy/$d" --timeout=5s >/dev/null 2>&1 \
                || die "$d ロールアウトが終わっていない — 終わってから再度(旧設定のポッドが旧い主に書いている)"
        done
    fi
    tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
    info "今のリングで主でないキー — $([ "${APPLY:-}" = 1 ] && echo '消す(UNLINK)' || echo '乾式(APPLY=1 なら消す)')"
    for id in $( (shard_ids "$shards"; shard_ids "$also") | awk '!seen[$0]++'); do
        scan_shard "$id" "$tmp/keys" || die "$id を走査できなかった"
        python3 -I "$RING_PY" strays "$shards" "$id" < "$tmp/keys" > "$tmp/strays"
        n="$(grep -c . "$tmp/strays" || true)"
        printf '  %-16s キー %8s · 主でない %8s\n' "$id" "$(grep -c . "$tmp/keys" || true)" "$n"
        if [ "${APPLY:-}" = 1 ] && [ "$n" -gt 0 ]; then
            unlink_keys "$tmp/strays" rcli_at "$id"
        fi
    done
    [ "${APPLY:-}" = 1 ] && echo "  次: ③ CACHE_REDIS_SHARDS_EVICT_ALSO を空に → ops/28 --config-only --restart catalog-service --restart cart-service" || true
}

# キーファイルのキーを一行ずつ UNLINK で送り、消した数を出す — キー名は画面に出さない
unlink_keys() {   # unlink_keys <キーファイル> <redis-cli 関数と引数…>
    local file="$1"; shift
    python3 - "$file" <<'EOF' | "$@" > "$tmp/out"
import sys
for k in open(sys.argv[1], encoding="utf-8", errors="surrogateescape").read().splitlines():
    print('UNLINK "' + k.replace("\\", "\\\\").replace('"', '\\"') + '"')
EOF
    echo "    削除 $(awk '$1 ~ /^[0-9]+$/ {s += $1} END {print s + 0}' "$tmp/out")"
}

cmd_flush() {
    local name="${1:-}" shards also id n
    command -v kubectl >/dev/null || die "kubectl がありません"
    command -v python3 >/dev/null || die "python3 がありません"
    # キャッシュ名だけ — アスタリスク · コロンが入ると他のキャッシュや状態キー(セッション)までかかる
    [[ "$name" =~ ^[A-Za-z0-9_.-]{1,64}$ ]] || die "キャッシュ名を渡してください(英数字 · _ . - だけ、例: flush products) — 消すのは '<名前>::*' だけ"
    tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
    shards="$(cm_value CACHE_REDIS_SHARDS "${SHARDS:-}")"
    also="$(cm_value CACHE_REDIS_SHARDS_EVICT_ALSO "${EVICT_ALSO:-}")"
    info "キャッシュ '$name' を空にする — $([ "${APPLY:-}" = 1 ] && echo '消す(UNLINK)' || echo '乾式(APPLY=1 なら消す)')"
    if [ -z "$shards" ]; then
        # シャードがオフならキャッシュは共用 Redis にある — '<名前>::*' だけなのでセッション · ロックはかからない
        rcli --scan --pattern "$name::*" --count 1000 -i 0.01 | tr -d '\r' > "$tmp/keys"
        n="$(grep -c . "$tmp/keys" || true)"
        printf '  %-16s キー %8s\n' "共用 Redis" "$n"
        if [ "${APPLY:-}" = 1 ] && [ "$n" -gt 0 ]; then unlink_keys "$tmp/keys" rcli; fi
        return 0
    fi
    [ -f "$RING_PY" ] || die "主の計算ファイルがありません: $RING_PY — リポジトリのチェックアウトで動かすか RING_PY= で指してください"
    shard_ids "$shards" > /dev/null; [ -z "$also" ] || shard_ids "$also" > /dev/null
    for id in $( (shard_ids "$shards"; [ -z "$also" ] || shard_ids "$also") | awk '!seen[$0]++'); do
        if ! rcli_at "$id" --scan --pattern "$name::*" --count 1000 -i 0.01 2>/dev/null | tr -d '\r' > "$tmp/keys"; then
            printf '  %-16s %s\n' "$id" "⚠️ 届かない — このシャードは空にできなかった(戻ったら再度)"
            continue
        fi
        n="$(grep -c . "$tmp/keys" || true)"
        printf '  %-16s キー %8s\n' "$id" "$n"
        if [ "${APPLY:-}" = 1 ] && [ "$n" -gt 0 ]; then unlink_keys "$tmp/keys" rcli_at "$id"; fi
    done
}

# ── C1-0 実習再現(docs/120 §8-1) — 共用 Redis の上限を一時的に下げ、キャッシュの圧力でセッションが追い出されるか見る ─────────────
# ポリシー(volatile-lru)はそのまま、上限だけ下げる — そうして本番と同じ形で「何が追い出されるか」を見る。元の上限は状態ファイルに残し
# restore が戻す(すでに下げていれば prepare をやり直さない — 下げた値を元の値として記録しないように)。本番クラスタでは止まる。
REPRO_STATE="${CACHE_REPRO_STATE:-$HOME/.ecommerce-msa/cache-repro/shared-redis.env}"

repro_lab_or_die() {
    local url
    url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config を読めなかった — kubectl のコンテキストが実習クラスタか"
    case "$url" in
        *ysyproject.com*) die "本番クラスタだ(APP_PUBLIC_URL=$url) — repro は実習だけ(共用 Redis の上限を下げると客のセッションが追い出される)" ;;
        "") die "APP_PUBLIC_URL が空だ — 実習クラスタか確認できない" ;;
    esac
}

redis_conf() { rcli CONFIG GET "$1" | tr -d '\r' | sed -n 2p; }   # redis_conf <名前> → 値
redis_field() { rcli INFO "$1" | tr -d '\r' | sed -n "s/^$2://p"; }   # redis_field <節> <フィールド>

repro_shards() {   # 今の ConfigMap のシャード id(行ごと、オフなら無し)
    local shards; shards="$(cm_value CACHE_REDIS_SHARDS "${SHARDS:-}")"
    [ -z "$shards" ] || shard_ids "$shards"
}

cmd_repro() {
    need_ring
    local sub="${1:-}" used max orig policy new headroom id
    repro_lab_or_die
    resolve_redis_target
    case "$sub" in
        prepare)
            headroom="${2:-4}"
            [[ "$headroom" =~ ^[1-9][0-9]*$ ]] || die "余裕 MB は正の整数 — $headroom"
            [ ! -f "$REPRO_STATE" ] || die "すでに下げてある($REPRO_STATE) — 先に repro restore。もう一度下げると下げた値を元の値として記録する"
            orig="$(redis_conf maxmemory)"; policy="$(redis_conf maxmemory-policy)"; used="$(redis_field memory used_memory)"
            [[ "$orig" =~ ^[0-9]+$ ]] && [[ "$used" =~ ^[0-9]+$ ]] || die "共用 Redis の上限 · 使用量を読めなかった(maxmemory='$orig' used='$used')"
            new=$(( used + headroom * 1048576 ))
            [ "$orig" -eq 0 ] || [ "$new" -lt "$orig" ] || die "下げるものがない — 今の上限 $((orig / 1048576))MB ≤ 使用量 + 余裕 $((new / 1048576))MB"
            mkdir -p "$(dirname "$REPRO_STATE")"
            printf 'ORIG_MAXMEMORY=%s\nPOLICY=%s\n' "$orig" "$policy" > "$REPRO_STATE"
            rcli CONFIG SET maxmemory "$new" > /dev/null || { rm -f "$REPRO_STATE"; die "CONFIG SET maxmemory 失敗"; }
            rcli CONFIG RESETSTAT > /dev/null
            for id in $(repro_shards); do rcli_at "$id" CONFIG RESETSTAT > /dev/null || echo "  ⚠️ $id のカウンタを 0 にできなかった"; done
            info "共用 Redis の上限 $((orig / 1048576))MB → $((new / 1048576))MB(使用 $((used / 1048576))MB + 余裕 ${headroom}MB) · ポリシー $policy そのまま · 追い出しカウンタ 0"
            [ "$policy" = "volatile-lru" ] || echo "  ⚠️ ポリシーが volatile-lru ではない($policy) — 本番と違う形"
            if [ -n "$(repro_shards)" ]; then
                echo "  キャッシュ層オン($(repro_shards | tr '\n' ' ')) — キャッシュはシャードへ。期待: セッション追い出し 0"
            else
                echo "  キャッシュ層オフ — キャッシュも共用 Redis へ。期待: セッションが追い出される(再現)"
            fi
            echo "  次: USERS=100 PRODUCTS=<ops/44 の数> SPREAD=1 ./ops/53-load-k6.sh evict → $0 repro report → $0 repro restore"
            ;;
        report)
            used="$(redis_field memory used_memory)"; max="$(redis_conf maxmemory)"
            info "共用 Redis — 使用 $(( ${used:-0} / 1048576 ))MB / 上限 $(( ${max:-0} / 1048576 ))MB · ポリシー $(redis_conf maxmemory-policy) · 追い出し $(redis_field stats evicted_keys) · キー $(rcli DBSIZE | tr -d '\r')"
            if [ -f "$REPRO_STATE" ]; then
                orig="$(sed -n 's/^ORIG_MAXMEMORY=//p' "$REPRO_STATE")"
                echo "  下げた状態 — 元の上限 $(( ${orig:-0} / 1048576 ))MB(restore で戻す)"
            else
                echo "  ⚠️ 状態ファイルがない — prepare をしていないか、すでに restore した(追い出し数は Redis 起動以降の累積かもしれない)"
            fi
            if [ -n "$(repro_shards)" ]; then cmd_status; else echo "  キャッシュ層オフ — シャード無し"; fi
            ;;
        restore)
            [ -f "$REPRO_STATE" ] || die "状態ファイルがない($REPRO_STATE) — 下げたことがないか、すでに戻した。マニフェストの値は k8s/90 REDIS_MAXMEMORY"
            orig="$(sed -n 's/^ORIG_MAXMEMORY=//p' "$REPRO_STATE")"
            [[ "$orig" =~ ^[0-9]+$ ]] || die "状態ファイルの元の上限がおかしい: '$orig'"
            rcli CONFIG SET maxmemory "$orig" > /dev/null || die "CONFIG SET maxmemory 失敗 — 状態ファイルは残す"
            [ "$(redis_conf maxmemory)" = "$orig" ] || die "戻した値が違う — 状態ファイルは残す"
            rm -f "$REPRO_STATE"
            info "共用 Redis の上限を $((orig / 1048576))MB に戻した"
            ;;
        *) die "repro <prepare [余裕 MB]|report|restore>" ;;
    esac
}

cmd_inventory() {
    command -v kubectl >/dev/null || die "kubectl がありません"
    command -v python3 >/dev/null || die "python3 がありません"
    [[ "$SAMPLE" =~ ^[0-9]+$ ]] && [ "$SAMPLE" -ge 1 ] || die "SAMPLE は 1 以上の整数"
    # グローバル — EXIT トラップは関数の終了後に走る(local だとその時変数がなく set -u で失敗する)
    tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
    info "メモリ"
    rcli INFO memory | tr -d '\r' | grep -E '^(used_memory|maxmemory|maxmemory_policy):' | sed 's/^/  /'
    rcli INFO memory | tr -d '\r' | sed -n 's/^used_memory:\([0-9]*\)$/\1/p' > "$tmp/used"
    info "キー名の走査(SCAN — キー名は出力しません)"
    rcli --scan --count 1000 -i 0.01 | tr -d '\r' > "$tmp/keys"
    echo "  キー $(grep -c . "$tmp/keys" || true) 個"
    # 接頭辞ごとに標本キーを選び MEMORY USAGE · TTL を一度に聞く(行ごとに二コマンド — 応答も二行)
    python3 - "$tmp" "$SAMPLE" <<'EOF'
import sys, json, collections, re
tmp, n = sys.argv[1], int(sys.argv[2])
# 🐛 2026-12-13 本番の初回実行: 接頭辞のないキー(リフレッシュセッション — キー = セッション id)が接頭辞として出力され、セッション id 1,000 個余りの先頭 28 文字が
#    出力された。接頭辞は名前の形(英字 · 数字 · _ . -、数字だけではない)のものだけそのまま — 残りは形でまとめる。
UUID = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_.-]{0,39}$")
def shape(p):
    if UUID.match(p):
        return "<uuid>"
    if p.isdigit():
        return "<数字>"
    if NAME.match(p) and not re.search(r"[0-9a-fA-F]{16,}", p):
        return p
    return "<その他>"
groups = collections.OrderedDict()
for k in open(f"{tmp}/keys", encoding="utf-8", errors="replace").read().splitlines():
    if not k:
        continue
    p = shape(k.split("::", 1)[0] if "::" in k else k.split(":", 1)[0])
    groups.setdefault(p, []).append(k)
plan, cmds = [], []
for p, ks in groups.items():
    for k in ks[:n]:
        q = '"' + k.replace("\\", "\\\\").replace('"', '\\"') + '"'
        cmds.append(f"MEMORY USAGE {q} SAMPLES 0")
        cmds.append(f"TTL {q}")
        plan.append(p)
open(f"{tmp}/cmds", "w", encoding="utf-8").write("\n".join(cmds) + ("\n" if cmds else ""))
json.dump({"plan": plan, "count": {p: len(ks) for p, ks in groups.items()}}, open(f"{tmp}/plan.json", "w"))
EOF
    if [ -s "$tmp/cmds" ]; then rcli < "$tmp/cmds" | tr -d '\r' > "$tmp/answers"; else : > "$tmp/answers"; fi
    info "接頭辞ごと(メモリは標本平均 × キー数 — 推定)"
    python3 - "$tmp" <<'EOF'
import sys, json
tmp = sys.argv[1]
meta = json.load(open(f"{tmp}/plan.json"))
ans = open(f"{tmp}/answers").read().splitlines()
mem, ttl0, seen = {}, {}, {}
for i, p in enumerate(meta["plan"]):
    m, t = ans[2 * i] if 2 * i < len(ans) else "", ans[2 * i + 1] if 2 * i + 1 < len(ans) else ""
    seen[p] = seen.get(p, 0) + 1
    mem[p] = mem.get(p, 0) + (int(m) if m.strip().lstrip("-").isdigit() and int(m) > 0 else 0)
    if t.strip() == "-1":
        ttl0[p] = ttl0.get(p, 0) + 1
used = open(f"{tmp}/used").read().strip()
used = int(used) if used.isdigit() else 0
rows = []
for p, c in meta["count"].items():
    est = mem.get(p, 0) / seen[p] * c if seen.get(p) else 0
    rows.append((est, p, c, seen.get(p, 0), ttl0.get(p, 0)))
rows.sort(reverse=True)
total = sum(r[0] for r in rows)
print(f"  {'接頭辞':<28} {'キー':>8} {'推定 MB':>9} {'割合':>6}  寿命なし(標本)")
for est, p, c, s, z in rows:
    share = f"{est / used * 100:5.1f}%" if used else "    -"
    flag = f"{z}/{s}" + ("  ⚠️ 寿命なしキー" if z else "")
    print(f"  {p[:28]:<28} {c:>8} {est / 1048576:>9.2f} {share:>6}  {flag}")
print(f"  {'合計(キー値の推定)':<28} {sum(r[2] for r in rows):>8} {total / 1048576:>9.2f}"
      + (f" {total / used * 100:5.1f}%  (used_memory {used / 1048576:.1f} MB)" if used else ""))
EOF
    echo "  ※ キャッシュ層へ行くもの(docs/120 §1): Spring キャッシュ名(search_cache · products · *_cache …) · カートキャッシュ。残りは状態層。"
}

# 共用 Redis を使う動作だけ今の主を決める(一度 — サブシェルで聞き直さないように)
# repro は本番の確認(repro_lab_or_die)を通ってから決める — 本番では Redis に何も送らない(CacheReproScriptTest)
case "${1:-}" in inventory|flush) resolve_redis_target ;; esac

case "${1:-}" in
    inventory) shift; cmd_inventory "$@" ;;
    repro) shift; cmd_repro "$@" ;;
    status) shift; cmd_status "$@" ;;
    plan) shift; cmd_plan "$@" ;;
    retire-previous) shift; cmd_retire_previous "$@" ;;
    flush) shift; cmd_flush "$@" ;;
    -h|--help|"") sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "知らないコマンド: $1 (inventory · status · plan · retire-previous · flush · repro)" ;;
esac
