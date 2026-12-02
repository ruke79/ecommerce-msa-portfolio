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
        --changed)             [ $# -ge 2 ] || die "--changed 에 git ref 를 주세요 (예: --changed origin/main)"
                               CHANGED_REF="$2"; shift 2 ;;
        -h|--help)             sed -n '2,40p' "$0"; exit 0 ;;
        -*)                    die "모르는 옵션: $1" ;;
        *)                     known "$1" || die "모르는 서비스: $1
  대상: $ORDER"
                               has "$1" "$REQUESTED" || REQUESTED="$REQUESTED $1"
                               EXPLICIT="$EXPLICIT $1"; shift ;;
    esac
done

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"
[ -x ops/19-build-images.sh ] || die "저장소 루트에서 실행하세요"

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
    log "떠 있는 이미지 이후 바뀐 서비스"
    FROM_CHANGES=""
    for s in $ORDER; do
        img=$(kubectl -n "$NS" get "deploy/$s" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null) || continue
        [ -n "$img" ] || continue
        tag="${img##*:}"
        if ! git rev-parse --verify --quiet "$tag^{commit}" >/dev/null; then
            # コミットとして読めないタグ(latest·旧バージョン番号·まだ fetch していないコミット) — 分からなければ上げる。
            info "$s: 태그 $tag 를 커밋으로 읽을 수 없어 넣습니다(git fetch 가 필요할 수 있습니다)"
            FROM_CHANGES="$FROM_CHANGES $s"
            continue
        fi
        if has "$s" "$(services_changed_since "$tag")"; then
            info "$s: $tag 이후 바뀜"
            FROM_CHANGES="$FROM_CHANGES $s"
        fi
    done
    [ -n "$FROM_CHANGES" ] || info "(없음 — 떠 있는 이미지가 모두 HEAD 와 같은 코드입니다)"
    for s in $FROM_CHANGES; do has "$s" "$REQUESTED" || REQUESTED="$REQUESTED $s"; done
elif [ -n "$CHANGED_REF" ]; then
    git rev-parse --verify --quiet "$CHANGED_REF^{commit}" >/dev/null \
        || die "git ref 를 찾을 수 없습니다: $CHANGED_REF (git fetch 가 필요할 수 있습니다)"
    FROM_CHANGES=$(services_changed_since "$CHANGED_REF") || die "git diff 에 실패했습니다"

    log "$CHANGED_REF 이후 바뀐 서비스"
    if [ -z "${FROM_CHANGES// /}" ]; then
        info "(없음 — 서비스 코드가 바뀌지 않았습니다)"
        if [ "$(git rev-parse "$CHANGED_REF^{commit}")" = "$(git rev-parse HEAD)" ]; then
            info "⚠️  $CHANGED_REF 는 HEAD 와 같은 커밋입니다 — 자기 자신과 비교했습니다. 떠 있는 이미지와 비교하려면: $0 --changed deployed"
        fi
    else
        info "$FROM_CHANGES"
    fi
    for s in $FROM_CHANGES; do has "$s" "$REQUESTED" || REQUESTED="$REQUESTED $s"; done
fi

[ -n "${REQUESTED// /}" ] || die "올릴 서비스가 없습니다.
  예: $0 catalog-service order-service
      $0 --changed deployed        # 動いているイメージ以降に変わったもの
      $0 --changed origin/main"

# ── 対: user-service ↔ gateway-server ───────────────────────────────────
if [ "$ALLOW_SPLIT" = "0" ]; then
    if has user-service "$REQUESTED" && ! has gateway-server "$REQUESTED"; then
        REQUESTED="$REQUESTED gateway-server"
        info "user-service 와 짝인 gateway-server 를 더합니다(docs/27 — 끄려면 --allow-split)"
    elif has gateway-server "$REQUESTED" && ! has user-service "$REQUESTED"; then
        REQUESTED="$REQUESTED user-service"
        info "gateway-server 와 짝인 user-service 를 더합니다(docs/27 — 끄려면 --allow-split)"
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
        info "$s: $NS 에 배포돼 있지 않아 건너뜁니다"
    else
        die "$NS 에 deploy/$s 가 없습니다"
    fi
done
TARGETS="${TARGETS# }"
[ -n "$TARGETS" ] || die "올릴 서비스가 없습니다(대상이 모두 이 클러스터에 없습니다)"

# ── タグ ────────────────────────────────────────────────────────────────
TAG="${TAG:-$(git rev-parse --short=12 HEAD 2>/dev/null || true)}"
[ -n "$TAG" ] || die "TAG 를 알 수 없습니다. TAG=... 로 지정하세요"

if [ -n "$(git status --porcelain --untracked-files=no 2>/dev/null)" ]; then
    # コミットしていない変更はイメージに入るがタグ(=コミット SHA)にはない — 後でこのタグが何なのか答えられない。
    warn "커밋하지 않은 변경이 있습니다. 이미지는 작업 트리로 만들어지지만 태그 $TAG 는 그것을 말해 주지 않습니다."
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
    [ -n "$img" ] || die "$s 의 현재 이미지를 읽지 못했습니다"
    # 対(user-service ↔ gateway-server)や --changed で入ってきたのに、すでにこのタグで動いていればやることがない — 飛ばす。
    # 🐛 以前はこれも「同じタグ」で止まっていた: gateway-server を上げようとしたのに user-service がすでに同じコミットだとデプロイ全体が中断。
    #    直接名前を与えたサービスだけ止まる — 同じタグで再ビルドするとノードがキャッシュされた古いイメージを使うからだ。
    if [ "${img##*:}" = "$TAG" ] && ! has "$s" "$EXPLICIT"; then
        info "$s: 이미 $TAG 로 떠 있어 건너뜁니다"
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
        die "서비스마다 레지스트리가 다릅니다($REG_SEEN, $reg — $s). REGISTRY=... 로 하나를 지정하세요"
    fi
done
REGISTRY="${REGISTRY:-$REG_SEEN}"
TARGETS="${KEPT# }"
[ -n "$TARGETS" ] || { info "올릴 것이 없습니다 — 대상이 모두 이미 $TAG 입니다"; exit 0; }

log "대상 (올리는 순서)"
i=0
for s in $TARGETS; do
    i=$((i + 1))
    info "$i. $s  ${CURRENT[$s]##*:} → $TAG"
done
info "레지스트리 : $REGISTRY"
info "방식       : $([ "$PARALLEL" = 1 ] && echo '한꺼번에 바꾸고 기다림(--parallel)' || echo '하나씩 — 실패하면 거기서 멈춤')"
info "실패하면   : $([ "$ROLLBACK_ON_FAILURE" = 1 ] && echo '이미 바꾼 것을 되돌림' || echo '되돌리기 명령을 출력')"

if [ -n "$SAME_TAG" ]; then
    # 同じタグで上げ直すとノードはキャッシュされたイメージをそのまま使う(imagePullPolicy: IfNotPresent)。
    warn "현재 태그와 같은 서비스가 있습니다:$SAME_TAG ($TAG)"
    warn "  이미지를 새로 만들어도 노드가 캐시를 씁니다. 커밋하고 새 SHA 로 하거나 TAG=... 로 다른 값을 주세요."
    die "중단합니다"
fi

rollback_cmds() {   # $@ = 戻すサービス(変えた順) → 逆順で出力
    local list=("$@") k
    for ((k = ${#list[@]} - 1; k >= 0; k--)); do
        local s="${list[$k]}"
        echo "    kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${CURRENT[$s]}"
    done
}

if [ "$DRY_RUN" = "1" ]; then
    log "--dry-run — 실제로는 아무것도 하지 않습니다"
    echo "    ./ops/19-build-images.sh --registry $REGISTRY --push --only \"$TARGETS\" --tag $TAG"
    for s in $TARGETS; do
        echo "    kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${NEW[$s]}"
        [ "$PARALLEL" = 1 ] || echo "    kubectl -n $NS rollout status deploy/$s"
    done
    echo
    echo "  실패했을 때의 되돌리기(역순):"
    # shellcheck disable=SC2086
    rollback_cmds $TARGETS
    exit 0
fi

# ── 1. ビルド — 1 回で ───────────────────────────────────────────────────
log "1/3  이미지 빌드 ($TARGETS)"
./ops/19-build-images.sh --registry "$REGISTRY" --push --only "$TARGETS" --tag "$TAG" \
    || die "빌드에 실패했습니다 — 아무것도 바꾸지 않았습니다"

# ── 2·3. 入れ替えとロールアウト ──────────────────────────────────────────────────
APPLIED=()
FAILED=""

set_image() {
    local s="$1"
    kubectl -n "$NS" set image "deploy/$s" "${CONTAINER[$s]}=${NEW[$s]}" >/dev/null || return 1
    APPLIED+=("$s")
    # ops/31 と同じ形式 — rollout history で全体デプロイ(ops/28)と「(部分)」で区別される。
    kubectl -n "$NS" annotate "deploy/$s" \
        "kubernetes.io/change-cause=ops/33-deploy-some.sh $s $TAG (부분: $TARGETS) @ $(date -u +%Y-%m-%dT%H:%M:%SZ)" \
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
    log "2/3  이미지 교체 (한꺼번에)"
    for s in $TARGETS; do
        set_image "$s" || { FAILED="$s (set image)"; break; }
        info "$s → ${NEW[$s]}"
    done
    if [ -z "$FAILED" ]; then
        log "3/3  롤아웃 대기"
        for s in $TARGETS; do
            wait_rollout "$s" || FAILED="$FAILED $s"
        done
    fi
else
    log "2/3·3/3  하나씩 교체하고 롤아웃을 기다린다"
    for s in $TARGETS; do
        echo "  ── $s"
        set_image "$s" || { FAILED="$s (set image)"; break; }
        wait_rollout "$s" || { FAILED="$s"; break; }
    done
fi

if [ -n "$FAILED" ]; then
    warn "실패:${FAILED# }"
    if [ ${#APPLIED[@]} -eq 0 ]; then
        die "아무것도 바꾸지 못했습니다"
    fi
    if [ "$ROLLBACK_ON_FAILURE" = "1" ]; then
        log "되돌리기 (바꾼 것 ${#APPLIED[@]}개, 역순)"
        for ((k = ${#APPLIED[@]} - 1; k >= 0; k--)); do
            s="${APPLIED[$k]}"
            if ! kubectl -n "$NS" set image "deploy/$s" "${CONTAINER[$s]}=${CURRENT[$s]}" >/dev/null; then
                warn "$s 를 되돌리지 못했습니다 — 직접: kubectl -n $NS set image deploy/$s ${CONTAINER[$s]}=${CURRENT[$s]}"
            elif kubectl -n "$NS" rollout status "deploy/$s" --timeout="${ROLLOUT_TIMEOUT:-600s}" >/dev/null; then
                ok "$s → ${CURRENT[$s]##*:} (되돌림)"
            else
                # イメージは古いものに戻した。古いバージョンのロールアウトが終わらないのは今回のデプロイとは別の原因(ノード·DB など)の場合がある。
                warn "$s 는 옛 이미지로 돌렸지만 롤아웃이 끝나지 않았습니다 — kubectl -n $NS get pods -l app=$s"
            fi
        done
        die "배포를 되돌렸습니다. 원인을 확인하세요(kubectl -n $NS logs deploy/<서비스>)"
    fi
    echo
    echo "  이미 바꾼 서비스를 되돌리려면(역순):"
    rollback_cmds "${APPLIED[@]}"
    die "배포가 중간에 멈췄습니다 — 지금 클러스터에는 위 서비스들만 $TAG 입니다"
fi

cat <<EOF

  ⚠️ **검증되지 않은 부분 배포입니다.** 스모크 게이트를 거치지 않았고 배포 저널에도
     남지 않았습니다. 지금 클러스터는 [$TARGETS] 만 $TAG 이고 나머지는 다른 버전입니다.

  확인:
    GATEWAY=https://<도메인> ./ops/06-smoke-test.sh

  되돌리려면(역순):
$(rollback_cmds $TARGETS)

  원인을 잡았으면 전체를 한 버전으로 수렴시키세요 — 그래야 저널에 ok 가 남고
  다음 실패 때 되돌릴 지점이 생깁니다:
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
    warn "매니페스트(k8s/)가 바뀌었는데 이 스크립트는 반영하지 않습니다(이미지만 바꿈):"
    printf '%s\n' "$k8s_changed" | sed 's/^/      /' >&2
    warn "  반영 — 서비스마다 지금 도는 태그를 그대로 두고 명세만 적용: ./ops/28-deploy.sh local --config-only"
fi
