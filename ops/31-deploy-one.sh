#!/usr/bin/env bash
# 運用アクション ㉛ — サービス一つだけをビルドしてその場に載せる (開発ループ用)
#
# 二つ以上を一緒に載せる必要があれば ops/33-deploy-some.sh — ビルド一回、決まった順序、失敗したら止まって戻す。
#
# ── ⚠️ これは ops/28 の代替ではない ─────────────────────────────────────
#
# ops/28 は**システム全体を一つのバージョンで**デプロイする(docs/36)。そうしてこそ「今デプロイされて
# いるのは何か」に答えが一つに定まり、失敗したときに戻す地点が明確になる。このリポジトリはその
# 答えがぼやけてデプロイが七時間止まったことがある(docs/39 §7)。
#
# このスクリプトはそのモデルを**わざと壊す。** 一つのサービスだけを別のタグで載せるので:
#
#   · デプロイジャーナルに記録されない → `--rollback` の基準にならない
#   · スモークゲートを通らない → **検証されていないデプロイ**だ
#   · クラスタが複数のバージョンの混ざった状態になる
#
# だから用途は一つだ: **直しては確認するを繰り返す間の速いループ。** 原因をつかんだら
# 必ず ops/28 で全体を一つのバージョンにそろえて収束させる。このスクリプトは終わるときにそのコマンドを
# 出力する。
#
# ⚠️ user-service と gateway-server は**互いに異なるバージョンにしておかないこと。** ゲートウェイが
#    uid クレームのないトークンを拒否するので、ゲートウェイだけ新しいバージョンだと旧 user-service が発行した
#    トークンがすべて 401 になる(docs/27)。どちらかを載せたらもう一方も載せる。
#
# ── なぜ全体ビルドが遅かったか ─────────────────────────────────────────
#
# jar が再現可能でなかったからだ。Gradle の既定値がファイルのタイムスタンプをアーカイブに埋め込む
# ため、ソースが同じでもビルドごとにバイトが変わり → Docker レイヤーが変わり →
# 変わっていないサービス 13 個まで毎回レジストリへ転送されていた。build.gradle の
# `preserveFileTimestamps = false` がそれをなくした(そのコメント参照)。だから今は
# **全体ビルドもずっと速い** — このスクリプトが必要な場面が減ったということだ。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/31-deploy-one.sh user-service                 # HEAD でビルド→プッシュ→差し替え
#   ./ops/31-deploy-one.sh frontend                     # REACT_APP_* を一緒に渡すこと
#   ./ops/31-deploy-one.sh user-service --dry-run       # 何をするかだけ出力
#   TAG=abc123def456 ./ops/31-deploy-one.sh user-service   # タグを直接指定
#   REGISTRY=ghcr.io/owner ...                          # 既定値は現在デプロイされているイメージから読む
#
# 終了コード: 0=成功、1=失敗
set -uo pipefail

NS="${NS:-ecommerce}"
SERVICE="${1:-}"
DRY_RUN=0
[ "${2:-}" = "--dry-run" ] && DRY_RUN=1

ok()   { echo "  ✅ $1"; }
info() { echo "  ℹ️  $1"; }
warn() { echo "  ⚠️  $1" >&2; }
die()  { echo "ERROR: $1" >&2; exit 1; }
log()  { echo; echo "▶ $1"; }

[ -n "$SERVICE" ] || die "サービス名を指定してください。
  例: $0 user-service
  対象: kubectl -n $NS get deploy -o name で確認"

command -v kubectl >/dev/null || die "kubectl が必要です"
[ -x ops/19-build-images.sh ] || die "リポジトリのルートで実行してください"

kubectl -n "$NS" get "deploy/$SERVICE" >/dev/null 2>&1 \
    || die "$NS に deploy/$SERVICE がありません"

# ── タグ ────────────────────────────────────────────────────────────────
#
# 既定はコミット SHA 12 文字だ。ops/28 と同じ規則でなければ、あとで全体デプロイに収束させるときに
# 同じタグを使えない。
TAG="${TAG:-$(git rev-parse --short=12 HEAD 2>/dev/null || true)}"
[ -n "$TAG" ] || die "TAG がわかりません。TAG=... で指定してください"

# ── レジストリ ──────────────────────────────────────────────────────────
#
# 今**実際に動いているイメージ**から読む。オーバーレイを解釈し直さなくてよく、
# 何よりオーバーレイとクラスタが食い違っていてもクラスタ側に従う — 今動いているものを
# 同じ場所で差し替えるのがこのスクリプトの目的だからだ。
CURRENT_IMAGE=$(kubectl -n "$NS" get "deploy/$SERVICE" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null)
[ -n "$CURRENT_IMAGE" ] || die "$SERVICE の現在のイメージを読めませんでした"

CONTAINER=$(kubectl -n "$NS" get "deploy/$SERVICE" \
    -o jsonpath='{.spec.template.spec.containers[0].name}')

IMAGE_NAME="${CURRENT_IMAGE%:*}"            # タグを外した名前
CURRENT_TAG="${CURRENT_IMAGE##*:}"
NEW_IMAGE="$IMAGE_NAME:$TAG"

# REGISTRY は ops/19 が `<REGISTRY>/ecommerce-msa/<サービス>` と組み立てるので、
# イメージ名から最後の二つの部分を外せばよい。
DERIVED_REGISTRY="${IMAGE_NAME%/ecommerce-msa/*}"
REGISTRY="${REGISTRY:-$DERIVED_REGISTRY}"

log "対象"
info "サービス      : $SERVICE (コンテナ $CONTAINER)"
info "現在のイメージ : $CURRENT_IMAGE"
info "新しいイメージ   : $NEW_IMAGE"
info "レジストリ  : $REGISTRY"

if [ "$CURRENT_TAG" = "$TAG" ]; then
    # 同じタグで載せ直すとノードがキャッシュされたイメージをそのまま使う(imagePullPolicy:
    # IfNotPresent)。新しく作ったイメージが反映されず、そのことがどこにも現れない。
    warn "現在のタグと同じです($TAG)。イメージを新しく作ってもノードがキャッシュを使います。"
    warn "  コミットして新しい SHA にするか TAG=... で別の値を指定してください。"
    die "中断します"
fi

if [ "$DRY_RUN" = "1" ]; then
    log "--dry-run — 実際には何もしません"
    echo "    ./ops/19-build-images.sh --registry $REGISTRY --push --only $SERVICE --tag $TAG"
    echo "    kubectl -n $NS set image deploy/$SERVICE $CONTAINER=$NEW_IMAGE"
    exit 0
fi

# ── 1. ビルド ───────────────────────────────────────────────────────────
#
# ビルドは ops/19 に任せる。jar 生成・ポート抽出・buildx・レジストリのログイン確認がすべて
# そこにあり、ここで再実装すると二つが少しずつ食い違っていく。
log "1/3  イメージビルド ($SERVICE)"
./ops/19-build-images.sh --registry "$REGISTRY" --push --only "$SERVICE" --tag "$TAG" \
    || die "ビルドに失敗しました"

# ── 2. 差し替え ─────────────────────────────────────────────────────────
log "2/3  イメージ差し替え"
kubectl -n "$NS" set image "deploy/$SERVICE" "$CONTAINER=$NEW_IMAGE" \
    || die "set image に失敗しました"

# 誰が・いつ・何を変えたかを残す。ops/28 と同じ形式なので rollout history で
# 並べて読める — ただし "(部分)" を付けて全体デプロイと区別する。
kubectl -n "$NS" annotate "deploy/$SERVICE" \
    "kubernetes.io/change-cause=ops/31-deploy-one.sh $SERVICE $TAG (部分) @ $(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    --overwrite >/dev/null 2>&1 || true

# ── 3. ロールアウト ─────────────────────────────────────────────────────
log "3/3  ロールアウト待機"
if kubectl -n "$NS" rollout status "deploy/$SERVICE" --timeout="${ROLLOUT_TIMEOUT:-600s}"; then
    ok "$SERVICE → $TAG"
else
    kubectl -n "$NS" get pods -l "app=$SERVICE" \
        -o custom-columns=POD:.metadata.name,READY:.status.containerStatuses[0].ready,REASON:.status.containerStatuses[0].state.waiting.reason,RESTARTS:.status.containerStatuses[0].restartCount \
        2>/dev/null | sed 's/^/      /'
    die "ロールアウト失敗/タイムアウト — 戻すには:
    kubectl -n $NS set image deploy/$SERVICE $CONTAINER=$CURRENT_IMAGE"
fi

cat <<EOF

  ⚠️ **検証されていない部分デプロイです。** スモークゲートを通っておらずデプロイジャーナルにも
     残っていません。今のクラスターは $SERVICE だけ $TAG で残りは別のバージョンです。

  確認:
    GATEWAY=https://<ドメイン> ./ops/06-smoke-test.sh

  原因をつかんだら全体を一つのバージョンに収束させてください — そうすればジャーナルに ok が残り
  次の失敗のときに戻す地点ができます:
    ./ops/28-deploy.sh local $TAG
EOF
