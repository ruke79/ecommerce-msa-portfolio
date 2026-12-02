#!/usr/bin/env bash
#
# 運用アクション ㊻ — JWT 署名鍵を**誰もログアウトさせずに**替える(docs/68 §17)。値は出力しない。
#
# なぜ: 鍵が 1 つ(JWT_SECRET_KEY)のときは替えた瞬間にそれ以前のすべてのトークンが無効 — 全員ログアウトだった。そのため鍵の漏洩が
# 疑われても先送りになる。今はトークンのヘッダーに kid を書き、検証者(gateway · user · chat)はその名前で鍵を探す。
#
# 順序 — 1 つずつ、間にデプロイが終わっている必要がある:
#   ① add       新しい鍵をリング(JWT_SIGNING_KEYS)に入れ 3 サービスを再起動する。署名はまだ旧鍵 — 全員が新しい鍵を「知る」だけだ。
#   ② activate  署名鍵(JWT_ACTIVE_KID)を新しい鍵に。旧トークンは旧鍵で引き続き検証される。
#               ①の再起動が 3 サービスすべてで終わったことを確認してからだけ行う — 新しい鍵を知らない検証者が残っていると新トークンを拒否する。
#   ③ retire    旧鍵で署名されたトークンがすべて期限切れになった後(切り替え後リフレッシュの絶対寿命 = 30 日)リングから外す。legacy(JWT_SECRET_KEY)は
#               JWT_ACCEPT_LEGACY=false で引退させる — JWT_SECRET_KEY の値そのものは消さない(他の鍵を派生する根)。
#
# 値は引数 · ログ · 画面に残らない — 生成はシェル変数、クラスターには stdin(kubectl patch --patch-file /dev/stdin)、
# ローカル k8s/20-secret.yaml には環境変数で渡して同じ値を書く(ops/27 --only file がずれを見ないように)。
#
# 使い方:
#   ./ops/46-rotate-jwt-key.sh status
#   ./ops/46-rotate-jwt-key.sh add [kid]          # kid の既定値: kYYYYMMDD
#   ./ops/46-rotate-jwt-key.sh activate <kid>
#   ./ops/46-rotate-jwt-key.sh retire <kid|legacy> [--force]   # --force: 30 日を待たない(鍵が漏れたとき — その鍵のトークンは即時無効)
#   --dry-run を付けると何をするかだけを見せる。
set -euo pipefail

NS="${NAMESPACE:-ecommerce}"
SECRET="${SECRET:-ecommerce-secrets}"
SECRET_FILE="${SECRET_FILE:-k8s/20-secret.yaml}"
DEPLOYS="${DEPLOYS:-user-service gateway-server chat-service}"
# 切り替えた時刻 — retire が「旧鍵のトークンがすべて期限切れになったか」を判断する。
ACTIVATED_ANN="ecommerce.io/jwt-activated-at"
# リフレッシュトークンの絶対寿命(JWT_REFRESH_ABSOLUTE_MS と同じでなければならない) — 既定 30 日。
ABSOLUTE_SEC="${ABSOLUTE_SEC:-2592000}"

die()  { echo "ERROR: $1" >&2; exit 1; }
step() { echo; echo "▶ $*"; }
need() { command -v "$1" >/dev/null || die "$1 が必要です"; }

DRY=0; FORCE=0; ARGS=()
for a in "$@"; do
    case "$a" in
        --dry-run) DRY=1 ;;
        --force)   FORCE=1 ;;
        -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
        *)         ARGS+=("$a") ;;
    esac
done
CMD="${ARGS[0]:-status}"
ARG="${ARGS[1]:-}"

need kubectl

secret_value() {   # secret_value KEY — 画面に出さず値だけを返す(呼ぶ側が変数に入れる)
    kubectl -n "$NS" get secret "$SECRET" -o "jsonpath={.data.$1}" 2>/dev/null | base64 -d 2>/dev/null || true
}

kids_of() {        # kids_of "kid=秘密,kid2=秘密2" → 名前だけ
    printf '%s' "$1" | tr ',' '\n' | sed -n 's/^[[:space:]]*\([^=[:space:]]*\)=.*/\1/p'
}

patch_secret() {   # patch_secret KEY VALUE — 値は stdin でだけ
    local b64; b64="$(printf '%s' "$2" | base64 | tr -d '\n')"
    printf '{"data":{"%s":"%s"}}' "$1" "$b64" \
        | kubectl -n "$NS" patch secret "$SECRET" --type merge --patch-file /dev/stdin >/dev/null
}

sync_file() {      # sync_file KEY VALUE — ローカルの 20-secret.yaml も同じ値に(なければ飛ばす)
    [ -f "$SECRET_FILE" ] || { echo "  · $SECRET_FILE がない — クラスタだけ変えた"; return 0; }
    command -v python3 >/dev/null || { echo "  ⚠️ python3 がないので $SECRET_FILE は手で合わせる必要がある($1)"; return 0; }
    K="$1" V="$2" F="$SECRET_FILE" python3 - <<'EOF'
import os, re
k, v, f = os.environ["K"], os.environ["V"], os.environ["F"]
s = open(f, encoding="utf-8").read()
line = f'  {k}: "{v}"'
pat = re.compile(rf'^\s*{re.escape(k)}:.*$', re.M)
if pat.search(s):
    s = pat.sub(lambda _: line, s, count=1)
elif re.search(r'^stringData:\s*$', s, re.M):
    s = re.sub(r'^(stringData:\s*\n)', lambda m: m.group(1) + line + "\n", s, count=1, flags=re.M)
else:
    raise SystemExit(f"{f} に stringData: がない — {k} を手で入れる必要がある")
open(f, "w", encoding="utf-8").write(s)
EOF
    echo "  · $SECRET_FILE の $1 も合わせた(値は出力しない)"
}

restart_all() {
    for d in $DEPLOYS; do
        kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null || die "deploy/$d がない"
    done
    for d in $DEPLOYS; do
        kubectl -n "$NS" rollout status "deploy/$d" --timeout=300s >/dev/null 2>&1 \
            || die "$d のロールアウトが終わらなかった — 鍵の設定が間違っていると起動が止まる(ログの [jwt] · JwtKeyRing の文言)。次の段階に進まないこと"
        echo "  ✅ $d"
    done
}

secret_changed_at() {   # Secret が最後に変わった時刻(epoch)
    local t
    t="$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{range .metadata.managedFields[*]}{.time}{"\n"}{end}' | sort | tail -1)"
    [ -n "$t" ] && date -d "$t" +%s 2>/dev/null || echo 0
}

all_pods_newer_than() {  # 3 サービスのすべての Pod がその時刻より後に起動したか(= 今の Secret を読んだか)
    local since="$1" d started bad=""
    for d in $DEPLOYS; do
        local sel; sel="$(kubectl -n "$NS" get deploy "$d" -o jsonpath='{.spec.selector.matchLabels.app}')"
        for started in $(kubectl -n "$NS" get pods -l "app=$sel" -o jsonpath='{range .items[*]}{.status.startTime}{"\n"}{end}'); do
            [ "$(date -d "$started" +%s)" -ge "$since" ] || bad="$bad $d"
        done
    done
    [ -z "$bad" ] || { echo "$bad" | tr ' ' '\n' | sort -u | tr '\n' ' '; return 1; }
}

KEYS="$(secret_value JWT_SIGNING_KEYS)"
ACTIVE="$(secret_value JWT_ACTIVE_KID)"; ACTIVE="${ACTIVE:-legacy}"
LEGACY_OK="$(secret_value JWT_ACCEPT_LEGACY)"; LEGACY_OK="${LEGACY_OK:-true}"

case "$CMD" in
status)
    echo "署名鍵(active): $ACTIVE"
    echo "既知の鍵: legacy$( [ "$LEGACY_OK" = false ] && echo '(引退)') $(kids_of "$KEYS" | tr '\n' ' ')"
    at="$(kubectl -n "$NS" get secret "$SECRET" -o "jsonpath={.metadata.annotations.ecommerce\.io/jwt-activated-at}" 2>/dev/null || true)"
    if [ -n "$at" ]; then
        left=$(( at + ABSOLUTE_SEC - $(date +%s) ))
        [ "$left" -gt 0 ] && echo "最後の切り替え: $(date -d "@$at" '+%F %T') — 旧鍵の引退まで $(( (left + 86399) / 86400 )) 日" \
                          || echo "最後の切り替え: $(date -d "@$at" '+%F %T') — 旧鍵を引退させてよい"
    fi
    if stale=$(all_pods_newer_than "$(secret_changed_at)"); then
        echo "三つのサービスすべてが今の Secret で起動している ✅"
    else
        echo "⚠️ 今の Secret をまだ読んでいないサービス: $stale — 再起動が必要だ"
    fi
    ;;

add)
    need openssl
    KID="${ARG:-k$(date +%Y%m%d)}"
    [[ "$KID" =~ ^[A-Za-z0-9._-]{1,32}$ ]] || die "kid は英字 · 数字 · . _ - 1~32 文字"
    [ "$KID" != legacy ] || die "legacy は JWT_SECRET_KEY の名前だ"
    kids_of "$KEYS" | grep -qx "$KID" && die "$KID はすでにリングにある"
    if [ "$DRY" = 1 ]; then
        echo "① $KID を JWT_SIGNING_KEYS に加え(秘密は新しく作る) $DEPLOYS を再起動 — 署名鍵はそのまま($ACTIVE)"; exit 0
    fi
    step "① 新しい鍵 $KID をリングに加える — 署名はまだ $ACTIVE"
    NEW="$(openssl rand -hex 32)"
    [ "${#NEW}" -eq 64 ] || die "鍵の生成失敗"
    NEXT="${KEYS:+$KEYS,}$KID=$NEW"
    patch_secret JWT_SIGNING_KEYS "$NEXT"
    sync_file JWT_SIGNING_KEYS "$NEXT"
    unset NEW NEXT
    step "三つのサービスを再起動 — 全員に $KID を知らせる"
    restart_all
    echo
    echo "✅ 次: ./ops/46-rotate-jwt-key.sh activate $KID"
    ;;

activate)
    KID="$ARG"; [ -n "$KID" ] || die "activate <kid>"
    [ "$KID" = legacy ] || kids_of "$KEYS" | grep -qx "$KID" || die "$KID がリングにない — 先に add"
    [ "$KID" != "$ACTIVE" ] || die "すでに $KID で署名している"
    if ! stale=$(all_pods_newer_than "$(secret_changed_at)"); then
        die "まだ今の Secret を読んでいないサービスがある: $stale — その状態で切り替えるとそのサービスが新しいトークンを拒否する。再起動が終わってからもう一度"
    fi
    if [ "$DRY" = 1 ]; then echo "② 署名鍵 $ACTIVE → $KID、$DEPLOYS を再起動"; exit 0; fi
    step "② 署名鍵 $ACTIVE → $KID"
    patch_secret JWT_ACTIVE_KID "$KID"
    sync_file JWT_ACTIVE_KID "$KID"
    kubectl -n "$NS" annotate secret "$SECRET" --overwrite "$ACTIVATED_ANN=$(date +%s)" >/dev/null
    restart_all
    echo
    echo "✅ これから新しいトークンは $KID で署名される。旧鍵($ACTIVE)は $(( ABSOLUTE_SEC / 86400 )) 日後: ./ops/46-rotate-jwt-key.sh retire $ACTIVE"
    ;;

retire)
    KID="$ARG"; [ -n "$KID" ] || die "retire <kid|legacy>"
    [ "$KID" != "$ACTIVE" ] || die "$KID で今署名している — 先に別の鍵で activate"
    at="$(kubectl -n "$NS" get secret "$SECRET" -o "jsonpath={.metadata.annotations.ecommerce\.io/jwt-activated-at}" 2>/dev/null || true)"
    if [ "$FORCE" != 1 ]; then
        [ -n "$at" ] || die "切り替えの記録がない — この鍵で署名されたトークンがまだ生きているかもしれない。本当なら --force(その鍵のトークンは即無効 = そのユーザーたちはログアウト)"
        left=$(( at + ABSOLUTE_SEC - $(date +%s) ))
        [ "$left" -le 0 ] || die "切り替え後 $(( (left + 86399) / 86400 )) 日さらに経つ必要がある — その前に外すとその鍵でログインしたユーザーがログアウトされる。鍵が漏れたなら --force"
    fi
    if [ "$KID" = legacy ]; then
        [ "$LEGACY_OK" != false ] || die "legacy はすでに引退した"
        if [ "$DRY" = 1 ]; then echo "③ JWT_ACCEPT_LEGACY=false、$DEPLOYS を再起動"; exit 0; fi
        step "③ legacy(JWT_SECRET_KEY) 引退 — その鍵で署名されたトークンを拒否する(値は消さない)"
        patch_secret JWT_ACCEPT_LEGACY false
        sync_file JWT_ACCEPT_LEGACY false
    else
        kids_of "$KEYS" | grep -qx "$KID" || die "$KID がリングにない"
        if [ "$DRY" = 1 ]; then echo "③ JWT_SIGNING_KEYS から $KID を外して $DEPLOYS を再起動"; exit 0; fi
        step "③ $KID をリングから外す"
        NEXT="$(printf '%s' "$KEYS" | tr ',' '\n' | grep -v "^[[:space:]]*$KID=" | paste -sd, -)"
        patch_secret JWT_SIGNING_KEYS "$NEXT"
        sync_file JWT_SIGNING_KEYS "$NEXT"
        unset NEXT
    fi
    restart_all
    echo
    echo "✅ $KID 引退。状態: ./ops/46-rotate-jwt-key.sh status"
    ;;

*)
    sed -n '2,30p' "$0"; exit 1 ;;
esac
unset KEYS
