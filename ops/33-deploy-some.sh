#!/usr/bin/env bash
# 運用アクション ㉝ — サービス**複数**を 1 つのタグでビルドしてその場に上げる(開発ループ用)
#
# ops/31 の複数サービス版だ。1 つの機能が 2 つ以上のサービスにまたがることはよくある — 在庫予約だけでも catalog·order·frontend
# の 3 つが一緒に変わる(docs/59)。ops/31 を 3 回呼ぶとビルドが 3 回(gradle·buildx の起動 3 回)走り、3 つのうち 1 つが失敗しても
# 前の 2 つはすでに上がっている。
#
# ── ⚠️ これも ops/28 の代替ではない ─────────────────────────────────
#
# ops/31 と同じ理由で(その冒頭を参照): デプロイジャーナルに残らず(`--rollback` の基準にならない)、スモークゲートを通らず、
# クラスターが複数バージョンの混在状態になる。原因を突き止めたら ops/28 で全体を 1 つのバージョンに収束させる — 終わるときにそのコマンドを出力する。
#
# ── ops/31 にないもの ───────────────────────────────────────────────────
#
#   · ビルドは **1 回** — ops/19 に `--only "a b c"` でまとめて渡す(bootJar もそのモジュールだけ)。
#   · 上げる**順序**が決まっている — 基盤(eureka·config) → バックエンド → ゲートウェイ → フロント。user-service がゲートウェイより
#     先だ: 新しいゲートウェイが古い user-service のトークンを拒否しうる(docs/27)。
#   · 既定は **1 つずつ**上げ、ロールアウトが終わってから次へ進む。1 つが失敗すると**そこで止まり**、すでに上げたものの戻し
#     コマンドを逆順で出力する。`--rollback-on-failure` ならそれを直接実行する。`--parallel` はすべて変えた後にまとめて待つ。
#   · user-service と gateway-server は**対**だ — 片方だけ指定するともう片方を自動で加える(ops/31 はコメントで警告するだけだった)。
#     `--allow-split` で無効にする。
#   · `--changed <git ref>` — その ref 以降に変わったファイルで対象を選ぶ。common·ルートの gradle·ランタイム Dockerfile が変わると Java
#     サービスすべてだ。クラスターにデプロイされていないサービスは飛ばす。
#   · `--changed deployed` — ⭐ 基準を選ぶ必要がない。サービスごとに**今動いているイメージのタグ(= コミット)**以降にそのサービスが
#     変わったかを見る。⚠️ `--changed <今のブランチ>` は HEAD と HEAD を比べるので常に「なし」だ — 基準は「デプロイされたもの」でなければならない。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/33-deploy-some.sh catalog-service order-service frontend     # HEAD でビルド→プッシュ→順に入れ替え
#   ./ops/33-deploy-some.sh catalog-service order-service --dry-run    # 何をするかだけ出力
#   ./ops/33-deploy-some.sh --changed deployed                         # ⭐ 動いているイメージ以降に変わったサービスだけ
#   ./ops/33-deploy-some.sh --changed 8314abc                          # 8314abc 以降に変わったサービスだけ
#   ./ops/33-deploy-some.sh --changed origin/main --dry-run
#   ./ops/33-deploy-some.sh a b --parallel --rollback-on-failure
#   TAG=abc123def456 ./ops/33-deploy-some.sh a b                       # タグを直接指定
#   REGISTRY=ghcr.io/owner ...                                         # 既定値は現在デプロイされているイメージから読む
#
#   frontend を入れるなら REACT_APP_* を ops/19 に渡すときと同じく環境に置く(ビルド時点の値だ — B-51)。
#   もっと簡単な道: ops/frontend.env(gitignore、ops/frontend.env.example 参照)に書いておけば ops/19 が勝手に読む — export を忘れることがない。
#
# 終了コード: 0=成功、1=失敗(戻したかどうかにかかわらず)
set -uo pipefail

NS="${NS:-ecommerce}"

ok()   { echo "  ✅ $1"; }
info() { echo "  ℹ️  $1"; }
warn() { echo "  ⚠️  $1" >&2; }
die()  { echo "ERROR: $1" >&2; exit 1; }
log()  { echo; echo "▶ $1"; }

# 上げる順序。ops/19 の SERVICES と同じ名前で、frontend が最後だ。
ORDER="eureka-server config-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service gateway-server frontend"
JAVA_SERVICES="eureka-server config-server gateway-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service"

known() { case " $ORDER " in *" $1 "*) return 0 ;; esac; return 1; }
has()   { case " $2 " in *" $1 "*) return 0 ;; esac; return 1; }

# ── 引数 ────────────────────────────────────────────────────────────────
REQUESTED=""
EXPLICIT=""     # 引数で直接名前を与えたサービス — 対·--changed で入ってきたものと分ける
CHANGED_REF=""
DRY_RUN=0
PARALLEL=0
ROLLBACK_ON_FAILURE=0
ALLOW_SPLIT=0

while [ $# -gt 0 ]; do
    case "$1" in
        --dry-run)             DRY_RUN=1; shift ;;
        --parallel)            PARALLEL=1; shift ;;
        --rollback-on-failure) ROLLBACK_ON_FAILURE=1; shift ;;
        --allow-split)         ALLOW_SPLIT=1; shift ;;
        --changed)             [ $# -ge 2 ] || die "--changed に git ref を指定してください (例: --changed origin/main)"
                               CHANGED_REF="$2"; shift 2 ;;
        -h|--help)             sed -n '2,40p' "$0"; exit 0 ;;
        -*)                    die "不明なオプション: $1" ;;
        *)                     known "$1" || die "不明なサービス: $1
  対象: $ORDER"
                               has "$1" "$REQUESTED" || REQUESTED="$REQUESTED $1"
                               EXPLICIT="$EXPLICIT $1"; shift ;;
    esac
done

command -v kubectl >/dev/null || die "kubectl が必要です"
[ -x ops/19-build-images.sh ] || die "リポジトリのルートで実行してください"

# ── --changed: 変わったファイル → サービス ───────────────────────────────────────
#
# モジュールディレクトリ名がそのままサービス(=デプロイ)名だ。すべての Java サービスが共用するもの(common、ルートの gradle 設定、Java ランタイム
# イメージ)が変わると Java サービスすべてだ — その jar は common を中に含んでいる。
# ref 以降に変わったファイル → サービス一覧(空白区切り)
services_changed_since() {
    local ref="$1" files out="" f s top
    files=$(git diff --name-only "$ref" HEAD) || return 1
    while IFS= read -r f; do
        [ -n "$f" ] || continue
        case "$f" in
            common/*|build.gradle|settings.gradle|gradle.properties|gradle/*|ops/Dockerfile.runtime)
                for s in $JAVA_SERVICES; do has "$s" "$out" || out="$out $s"; done ;;
            ops/Dockerfile.frontend-runtime)
                has frontend "$out" || out="$out frontend" ;;
            */*)
                top="${f%%/*}"
                if known "$top" && ! has "$top" "$out"; then out="$out $top"; fi ;;
        esac
    done <<< "$files"
    echo "$out"
}

if [ "$CHANGED_REF" = "deployed" ]; then
    # サービスごとに動いているイメージのタグが基準だ(ops/19·28·31·33 はタグをコミット SHA で付ける)。
    log "起動中のイメージ以降に変わったサービス"
    FROM_CHANGES=""
    for s in $ORDER; do
        img=$(kubectl -n "$NS" get "deploy/$s" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null) || continue
        [ -n "$img" ] || continue
        tag="${img##*:}"
        if ! git rev-parse --verify --quiet "$tag^{commit}" >/dev/null; then
            # コミットとして読めないタグ(latest·旧バージョン番号·まだ fetch していないコミット) — 分からなければ上げる。
            info "$s: タグ $tag をコミットとして読めないので入れます(git fetch が必要かもしれません)"
            FROM_CHANGES="$FROM_CHANGES $s"
            continue
        fi
        if has "$s" "$(services_changed_since "$tag")"; then
            info "$s: $tag 以降に変更"
            FROM_CHANGES="$FROM_CHANGES $s"
        fi
    done
    [ -n "$FROM_CHANGES" ] || info "(なし — 起動中のイメージがすべて HEAD と同じコードです)"
    for s in $FROM_CHANGES; do has "$s" "$REQUESTED" || REQUESTED="$REQUESTED $s"; done
elif [ -n "$CHANGED_REF" ]; then
    git rev-parse --verify --quiet "$CHANGED_REF^{commit}" >/dev/null \
        || die "git ref が見つかりません: $CHANGED_REF (git fetch が必要かもしれません)"
    FROM_CHANGES=$(services_changed_since "$CHANGED_REF") || die "git diff に失敗しました"

    log "$CHANGED_REF 以降に変わったサービス"
    if [ -z "${FROM_CHANGES// /}" ]; then
        info "(なし — サービスのコードが変わっていません)"
        if [ "$(git rev-parse "$CHANGED_REF^{commit}")" = "$(git rev-parse HEAD)" ]; then
            info "⚠️  $CHANGED_REF は HEAD と同じコミットです — 自分自身と比較しました。起動中のイメージと比較するには: $0 --changed deployed"
        fi
    else
        info "$FROM_CHANGES"
    fi
    for s in $FROM_CHANGES; do has "$s" "$REQUESTED" || REQUESTED="$REQUESTED $s"; done
fi

[ -n "${REQUESTED// /}" ] || die "上げるサービスがありません。
  例: $0 catalog-service order-service
      $0 --changed deployed        # 動いているイメージ以降に変わったもの
      $0 --changed origin/main"

# ── 対: user-service ↔ gateway-server ───────────────────────────────────
if [ "$ALLOW_SPLIT" = "0" ]; then
    if has user-service "$REQUESTED" && ! has gateway-server "$REQUESTED"; then
        REQUESTED="$REQUESTED gateway-server"
        info "user-service と対の gateway-server を加えます(docs/27 — 無効にするなら --allow-split)"
    elif has gateway-server "$REQUESTED" && ! has user-service "$REQUESTED"; then
        REQUESTED="$REQUESTED user-service"
        info "gateway-server と対の user-service を加えます(docs/27 — 無効にするなら --allow-split)"
    fi
fi

# ── クラスターにあるか — 順序どおりに並べながら絞る ───────────────────────
#
# 直接名前を与えたサービスがなければタイプミスか間違ったクラスターだ — 止まる。--changed だけで選んだサービスがなければ(この環境に
# デプロイしないモジュール)飛ばす。
TARGETS=""
for s in $ORDER; do
    has "$s" "$REQUESTED" || continue
    if kubectl -n "$NS" get "deploy/$s" >/dev/null 2>&1; then
        TARGETS="$TARGETS $s"
    elif [ -n "$CHANGED_REF" ] && has "$s" "${FROM_CHANGES:-}"; then
        info "$s: $NS にデプロイされていないので飛ばします"
    else
        die "$NS に deploy/$s がありません"
    fi
done
TARGETS="${TARGETS# }"
[ -n "$TARGETS" ] || die "上げるサービスがありません(対象がすべてこのクラスターにありません)"

# ── タグ ────────────────────────────────────────────────────────────────
TAG="${TAG:-$(git rev-parse --short=12 HEAD 2>/dev/null || true)}"
[ -n "$TAG" ] || die "TAG がわかりません。TAG=... で指定してください"

if [ -n "$(git status --porcelain --untracked-files=no 2>/dev/null)" ]; then
    # コミットしていない変更はイメージに入るがタグ(=コミット SHA)にはない — 後でこのタグが何なのか答えられない。
    warn "コミットしていない変更があります。イメージは作業ツリーから作られますがタグ $TAG はそれを示しません。"
fi

# ── サービスごとの現在のイメージ ────────────────────────────────────────────────
#
# 今動いているイメージから名前·コンテナ·レジストリを読む(ops/31 と同じ)。複数サービスのレジストリが違うと 1 回の
# ops/19 呼び出しでは作れない — 止まる。
declare -A CONTAINER CURRENT NEW
REG_SEEN=""
SAME_TAG=""
KEPT=""
for s in $TARGETS; do
    img=$(kubectl -n "$NS" get "deploy/$s" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null)
    [ -n "$img" ] || die "$s の現在のイメージを読めませんでした"
    # 対(user-service ↔ gateway-server)や --changed で入ってきたのに、すでにこのタグで動いていればやることがない — 飛ばす。
    # 🐛 以前はこれも「同じタグ」で止まっていた: gateway-server を上げようとしたのに user-service がすでに同じコミットだとデプロイ全体が中断。
    #    直接名前を与えたサービスだけ止まる — 同じタグで再ビルドするとノードがキャッシュされた古いイメージを使うからだ。
    if [ "${img##*:}" = "$TAG" ] && ! has "$s" "$EXPLICIT"; then
        info "$s: すでに $TAG で起動しているので飛ばします"
        continue
    fi
    KEPT="$KEPT $s"
    CONTAINER[$s]=$(kubectl -n "$NS" get "deploy/$s" -o jsonpath='{.spec.template.spec.containers[0].name}')
    CURRENT[$s]="$img"
    name="${img%:*}"
    NEW[$s]="$name:$TAG"
    [ "${img##*:}" = "$TAG" ] && SAME_TAG="$SAME_TAG $s"
    reg="${name%/ecommerce-msa/*}"
    if [ -z "$REG_SEEN" ]; then
        REG_SEEN="$reg"
    elif [ "$reg" != "$REG_SEEN" ] && [ -z "${REGISTRY:-}" ]; then
        die "サービスごとにレジストリが違います($REG_SEEN, $reg — $s)。REGISTRY=... で一つを指定してください"
    fi
done
REGISTRY="${REGISTRY:-$REG_SEEN}"
TARGETS="${KEPT# }"
[ -n "$TARGETS" ] || { info "上げるものがありません — 対象がすべてすでに $TAG です"; exit 0; }

log "対象 (上げる順序)"
i=0
for s in $TARGETS; do
    i=$((i + 1))
    info "$i. $s  ${CURRENT[$s]##*:} → $TAG"
done
info "レジストリ : $REGISTRY"
info "方式       : $([ "$PARALLEL" = 1 ] && echo '一度に替えて待つ(--parallel)' || echo '一つずつ — 失敗したらそこで止まる')"
info "失敗したら   : $([ "$ROLLBACK_ON_FAILURE" = 1 ] && echo 'すでに替えたものを戻す' || echo '戻すコマンドを出力')"

if [ -n "$SAME_TAG" ]; then
    # 同じタグで上げ直すとノードはキャッシュされたイメージをそのまま使う(imagePullPolicy: IfNotPresent)。
    warn "現在のタグと同じサービスがあります:$SAME_TAG ($TAG)"
    warn "  イメージを新しく作ってもノードがキャッシュを使います。コミットして新しい SHA にするか TAG=... で別の値を指定してください。"
    die "中断します"
fi

rollback_cmds() {   # $@ = 戻すサービス(変えた順) → 逆順で出力
    local list=("$@") k
    for ((k = ${#list[@]} - 1; k >= 0; k--)); do
        local s="${list[$k]}"
        echo "    kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${CURRENT[$s]}"
    done
}

if [ "$DRY_RUN" = "1" ]; then
    log "--dry-run — 実際には何もしません"
    echo "    ./ops/19-build-images.sh --registry $REGISTRY --push --only \"$TARGETS\" --tag $TAG"
    for s in $TARGETS; do
        echo "    kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${NEW[$s]}"
        [ "$PARALLEL" = 1 ] || echo "    kubectl -n $NS rollout status deploy/$s"
    done
    echo
    echo "  失敗したときの戻し方(逆順):"
    # shellcheck disable=SC2086
    rollback_cmds $TARGETS
    exit 0
fi

# ── 1. ビルド — 1 回で ───────────────────────────────────────────────────
log "1/3  イメージビルド ($TARGETS)"
./ops/19-build-images.sh --registry "$REGISTRY" --push --only "$TARGETS" --tag "$TAG" \
    || die "ビルドに失敗しました — 何も変えていません"

# ── 2·3. 入れ替えとロールアウト ──────────────────────────────────────────────────
APPLIED=()
FAILED=""

set_image() {
    local s="$1"
    kubectl -n "$NS" set image "deploy/$s" "${CONTAINER[$s]}=${NEW[$s]}" >/dev/null || return 1
    APPLIED+=("$s")
    # ops/31 と同じ形式 — rollout history で全体デプロイ(ops/28)と「(部分)」で区別される。
    kubectl -n "$NS" annotate "deploy/$s" \
        "kubernetes.io/change-cause=ops/33-deploy-some.sh $s $TAG (部分: $TARGETS) @ $(date -u +%Y-%m-%dT%H:%M:%SZ)" \
        --overwrite >/dev/null 2>&1 || true
}

wait_rollout() {
    local s="$1"
    if kubectl -n "$NS" rollout status "deploy/$s" --timeout="${ROLLOUT_TIMEOUT:-600s}"; then
        ok "$s → $TAG"
        return 0
    fi
    kubectl -n "$NS" get pods -l "app=$s" \
        -o custom-columns=POD:.metadata.name,READY:.status.containerStatuses[0].ready,REASON:.status.containerStatuses[0].state.waiting.reason,RESTARTS:.status.containerStatuses[0].restartCount \
        2>/dev/null | sed 's/^/      /'
    return 1
}

if [ "$PARALLEL" = "1" ]; then
    log "2/3  イメージ差し替え (一度に)"
    for s in $TARGETS; do
        set_image "$s" || { FAILED="$s (set image)"; break; }
        info "$s → ${NEW[$s]}"
    done
    if [ -z "$FAILED" ]; then
        log "3/3  ロールアウト待機"
        for s in $TARGETS; do
            wait_rollout "$s" || FAILED="$FAILED $s"
        done
    fi
else
    log "2/3·3/3  一つずつ差し替えてロールアウトを待つ"
    for s in $TARGETS; do
        echo "  ── $s"
        set_image "$s" || { FAILED="$s (set image)"; break; }
        wait_rollout "$s" || { FAILED="$s"; break; }
    done
fi

if [ -n "$FAILED" ]; then
    warn "失敗:${FAILED# }"
    if [ ${#APPLIED[@]} -eq 0 ]; then
        die "何も変えられませんでした"
    fi
    if [ "$ROLLBACK_ON_FAILURE" = "1" ]; then
        log "戻す (替えたもの ${#APPLIED[@]}個, 逆順)"
        for ((k = ${#APPLIED[@]} - 1; k >= 0; k--)); do
            s="${APPLIED[$k]}"
            if ! kubectl -n "$NS" set image "deploy/$s" "${CONTAINER[$s]}=${CURRENT[$s]}" >/dev/null; then
                warn "$s を戻せませんでした — 直接: kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${CURRENT[$s]}"
            elif kubectl -n "$NS" rollout status "deploy/$s" --timeout="${ROLLOUT_TIMEOUT:-600s}" >/dev/null; then
                ok "$s → ${CURRENT[$s]##*:} (戻した)"
            else
                # イメージは古いものに戻した。古いバージョンのロールアウトが終わらないのは今回のデプロイとは別の原因(ノード·DB など)の場合がある。
                warn "$s は古いイメージに戻したがロールアウトが終わっていません — kubectl -n $NS get pods -l app=$s"
            fi
        done
        die "デプロイを戻しました。原因を確認してください(kubectl -n $NS logs deploy/<サービス>)"
    fi
    echo
    echo "  すでに替えたサービスを戻すには(逆順):"
    rollback_cmds "${APPLIED[@]}"
    die "デプロイが途中で止まりました — 今のクラスターでは上のサービスだけ $TAG です"
fi

cat <<EOF

  ⚠️ **検証されていない部分デプロイです。** スモークゲートを通っておらずデプロイジャーナルにも
     残っていません。今のクラスターは [$TARGETS] だけ $TAG で残りは別のバージョンです。

  確認:
    GATEWAY=https://<ドメイン> ./ops/06-smoke-test.sh

  戻すには(逆順):
$(rollback_cmds $TARGETS)

  原因をつかんだら全体を一つのバージョンに収束させてください — そうすればジャーナルに ok が残り
  次の失敗のときに戻す地点ができます:
    ./ops/28-deploy.sh local $TAG
EOF

# ── マニフェスト(k8s/)の変更はこのスクリプトでは反映しない ───────────────────────────────────
# 🐛 イメージだけを替える(kubectl set image)。サービス別 mTLS アイデンティティ(マウント·JAVA_TOOL_OPTIONS、docs/57 §16)をマニフェストに入れた後
#    これだけで上げたところ、Pod は新イメージなのに古い仕様のままで共有証明書(CN=localhost)で呼んでいた — ops/37 --callers が
#    すべて localhost だった。上げたサービスの古いタグ以降に k8s/ が変わっていれば知らせる。
k8s_changed=""
for s in $TARGETS; do
    old="${CURRENT[$s]##*:}"
    git cat-file -e "${old}^{commit}" 2>/dev/null || continue
    k8s_changed+="$(git diff --name-only "$old" HEAD -- k8s/ 2>/dev/null)"$'\n'
done
k8s_changed=$(printf '%s' "$k8s_changed" | sed '/^$/d' | sort -u)
if [ -n "$k8s_changed" ]; then
    warn "マニフェスト(k8s/)が変わったがこのスクリプトは反映しません(イメージだけ替える):"
    printf '%s\n' "$k8s_changed" | sed 's/^/      /' >&2
    warn "  反映 — サービスごとに今動いているタグをそのままにして仕様だけ適用: ./ops/28-deploy.sh local --config-only"
fi
