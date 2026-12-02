#!/usr/bin/env bash
#
# 運用アクション ㊵ — OCI Ampere(arm64) インスタンスに GitHub Actions の**セルフホステッドランナー**を入れる(docs/36 §6)。
#
# なぜ: クラスタのインバウンドは SSH 22 番(特定 IP)一つだけで、GitHub ホステッドランナーは kube-apiserver に届かない。ランナーは
# GitHub 側への**出ていく接続だけ**を使う — ポートをこれ以上開けない。デプロイワークフロー(.github/workflows/deploy-oci.yml)がこのランナーで
# `ops/28-deploy.sh` を実行する(Environment `production` の承認の後)。
#
# ランナーは**運用者と同じユーザー**で動く — そうすれば ~/.kube/config(クラスタ)·~/.docker/config.json(GHCR)·デプロイ履歴
# (~/.ecommerce-msa/deploy-journal.tsv)が手でデプロイするときと同じになる。別ユーザーを作ると履歴が二つに分かれる。
#
# 使い方:
#   ./ops/40-deploy-runner.sh check        # インストール前の点検 — arm64·kubectl·docker·オーバーレイ·リポジトリ公開の有無
#   ./ops/40-deploy-runner.sh install      # 取得 → 登録(トークンは入力で) → サービスとして開始
#   ./ops/40-deploy-runner.sh status       # サービス状態
#   ./ops/40-deploy-runner.sh uninstall    # サービス停止·解除 → 登録解除(トークンが必要)
#
# 登録トークン: GitHub リポジトリ → Settings → Actions → Runners → New self-hosted runner 画面の `--token` の値(1 時間有効)。
# 🔒 トークンは**コマンドライン引数で渡さない**(ps·シェル履歴に残る) — 画面で入力させ、環境変数でだけ config.sh に渡す。
set -euo pipefail

cd "$(dirname "$0")/.."
REPO_DIR="$(pwd)"
RUNNER_DIR="${RUNNER_DIR:-$HOME/actions-runner}"
REPO_URL="${REPO_URL:-https://github.com/ruke79/ecommerce-msa}"
LABELS="${LABELS:-oci-ampere}"
RUNNER_NAME="${RUNNER_NAME:-oci-ampere-$(hostname -s)}"
DEPLOY_ENV="${DEPLOY_ENV:-local}"
NS="${NAMESPACE:-ecommerce}"

ok()   { echo "  ✅ $*"; }
info() { echo "  ℹ️  $*"; }
warn() { echo "  ⚠️  $*"; }
die()  { echo "ERROR: $*" >&2; exit 1; }
step() { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }

check() {
    step "インストール前の点検"
    local bad=0
    case "$(uname -m)" in
        aarch64|arm64) ok "arm64 — パイプラインが発行した arm64 イメージをエミュレーションなしで使う" ;;
        *) warn "arm64 ではない($(uname -m)) — ラベル ARM64 と合わないのでデプロイジョブがこのランナーを選ばない"; bad=1 ;;
    esac
    [ "$(id -u)" != "0" ] || { warn "root で動かさないこと — 運用者アカウント(ubuntu)で"; bad=1; }
    if command -v kubectl >/dev/null && kubectl -n "$NS" get deploy >/dev/null 2>&1; then
        ok "kubectl — $NS ネームスペースに届く(~/.kube/config)"
    else
        warn "kubectl で $NS に届かない — このユーザーの ~/.kube/config を確認"; bad=1
    fi
    if command -v docker >/dev/null && docker info >/dev/null 2>&1; then
        ok "docker — ops/28 がデプロイ前にイメージの存在を確認する"
    else
        warn "docker を使えない — ops/28 がイメージ確認をスキップする(存在しないタグでデプロイし得る)。docker グループにこのユーザーを入れること"
    fi
    if [ -f "$REPO_DIR/k8s-overlays/$DEPLOY_ENV/kustomization.yaml" ]; then
        ok "ローカルオーバーレイ k8s-overlays/$DEPLOY_ENV — デプロイジョブがここをリンクする(リポジトリ Variable DEPLOY_REPO_DIR=$REPO_DIR)"
    else
        warn "k8s-overlays/$DEPLOY_ENV/kustomization.yaml がない — 手でデプロイしていたそのコピーで実行すること"; bad=1
    fi
    info "リポジトリは**非公開**でなければならない — 公開リポジトリのセルフホステッドランナーはフォーク PR のコードを実行し得る(GitHub の勧告)"
    info "デプロイは Actions → deploy (OCI Ampere) → Run workflow でのみ始まる(実行 = 承認)。非公開リポジトリは Required reviewers を使えない"
    return $bad
}

latest_version() {
    curl -fsSL https://api.github.com/repos/actions/runner/releases/latest \
        | sed -n 's/.*"tag_name": *"v\([^"]*\)".*/\1/p' | head -1
}

install() {
    check || die "先に点検を通すこと"
    command -v curl >/dev/null || die "curl が必要です"

    step "ランナーの取得 — $RUNNER_DIR"
    local ver="${RUNNER_VERSION:-$(latest_version)}"
    [ -n "$ver" ] || die "ランナーの最新バージョンを読めなかった — RUNNER_VERSION=2.x.y で指定"
    mkdir -p "$RUNNER_DIR"
    if [ -x "$RUNNER_DIR/config.sh" ]; then
        info "すでに取得済み — スキップ($RUNNER_DIR)"
    else
        local tgz="actions-runner-linux-arm64-$ver.tar.gz"
        curl -fsSL -o "$RUNNER_DIR/$tgz" "https://github.com/actions/runner/releases/download/v$ver/$tgz"
        # リリースが告げる SHA-256 と照合する(受け取ったファイルがそのファイルか)。
        local want
        want=$(curl -fsSL "https://api.github.com/repos/actions/runner/releases/tags/v$ver" \
            | tr ',' '\n' | grep -A2 "\"name\": *\"$tgz\"" | sed -n 's/.*"digest": *"sha256:\([0-9a-f]*\)".*/\1/p' | head -1) || true
        if [ -n "$want" ]; then
            echo "$want  $RUNNER_DIR/$tgz" | sha256sum -c - >/dev/null || die "チェックサムが違う — 取得したファイルを使わない"
            ok "v$ver 取得 — SHA-256 一致"
        else
            warn "リリースにチェックサムがなく照合できなかった(v$ver)"
        fi
        tar -xzf "$RUNNER_DIR/$tgz" -C "$RUNNER_DIR"
        rm -f "$RUNNER_DIR/$tgz"
    fi

    step "登録 — $REPO_URL (ラベル: self-hosted, linux, ARM64, $LABELS)"
    local token
    printf '  登録トークン(Settings → Actions → Runners → New self-hosted runner, 入力は画面に表示されない): ' >&2
    read -rs token; echo >&2
    [ -n "$token" ] || die "トークンが空だ"
    # 🔒 引数ではなく環境変数で — ランナーは ACTIONS_RUNNER_INPUT_<名前> を同名の引数として読む。
    ( cd "$RUNNER_DIR" && ACTIONS_RUNNER_INPUT_TOKEN="$token" ./config.sh --unattended --replace \
        --url "$REPO_URL" --name "$RUNNER_NAME" --labels "$LABELS" --work _work )
    unset token
    ok "登録済み — $RUNNER_NAME"

    step "サービスとして開始(再起動後も) — ユーザー $(id -un)"
    ( cd "$RUNNER_DIR" && sudo ./svc.sh install "$(id -un)" && sudo ./svc.sh start ) >/dev/null
    ( cd "$RUNNER_DIR" && sudo ./svc.sh status ) | grep -E "Active:" | sed 's/^/  /' || true
    echo
    echo "✅ 完了。リポジトリの Variables に DEPLOY_REPO_DIR=$REPO_DIR, DEPLOY_ENV=$DEPLOY_ENV(既定値と同じなら省略可)。"
    echo "   最初のデプロイは Actions → deploy (OCI Ampere) → Run workflow で今動いているバージョンを一度流してみることを勧める。"
}

status() {
    [ -x "$RUNNER_DIR/svc.sh" ] || die "$RUNNER_DIR にランナーがない — $0 install"
    ( cd "$RUNNER_DIR" && sudo ./svc.sh status ) | sed 's/^/  /'
}

uninstall() {
    [ -x "$RUNNER_DIR/svc.sh" ] || die "$RUNNER_DIR にランナーがない"
    ( cd "$RUNNER_DIR" && sudo ./svc.sh stop && sudo ./svc.sh uninstall ) >/dev/null || true
    local token
    printf '  解除トークン(Settings → Actions → Runners → このランナー → Remove 画面のトークン): ' >&2
    read -rs token; echo >&2
    ( cd "$RUNNER_DIR" && ACTIONS_RUNNER_INPUT_TOKEN="$token" ./config.sh remove --unattended )
    unset token
    ok "解除済み"
}

case "${1:-}" in
    check)     check ;;
    install)   install ;;
    status)    status ;;
    uninstall) uninstall ;;
    *) sed -n '2,20p' "$0"; exit 1 ;;
esac
