#!/usr/bin/env bash
#
# デプロイ用コンテナイメージのビルド — アーキテクチャを選んで、レジストリへ。
#
# ops/13-k3s-deploy.sh とは役割が違う:
#   · 13 = **ローカル単一ノードの検証**。イメージを k3s の中に直接入れて終わる(レジストリなし)。
#   · 19 = **デプロイ**。レジストリに上げ、アーキテクチャを指定できる。
#
# なぜ必要か: 開発機(Apple Silicon = arm64)とデプロイ先(WSL/一般サーバー = amd64)の
# アーキテクチャが違うとイメージはそのままでは動かない。arm64 で作ったイメージを amd64 ノードに
# 載せると `exec format error` で死ぬ。
#
# ⭐ パイプラインでも**このスクリプトがそのまま使われる。** .github/workflows/build.yml の
#    package ステージが --skip-gradle でこのファイルを呼ぶ。CI の中に別の
#    docker build 段階を置かない理由は一つだ — 二つになった瞬間に必ず食い違い、
#    そのとき「CI ではできるのに手でやるとできない」が始まる。スクリプトは一つでなければならない。
#
# 使い方:
#   ops/19-build-images.sh --registry ghcr.io/USER --platform linux/amd64 --push
#   ops/19-build-images.sh --registry ghcr.io/USER --platform linux/amd64,linux/arm64 --push
#   ops/19-build-images.sh --platform linux/amd64 --load        # ローカルの Docker にだけ
#
#   --tag の既定値は**現在のコミットの SHA(12 文字)**だ。人が選んだ 1.0.0 ではない — 理由は
#   下の「タグは基本的にリビジョンだ」を参照。
#   --skip-gradle  既存の jar を使う (コミットステージの成果物の再利用)
#
#   --only で一部だけ作る。**引用符で囲んで複数**を与えられ、frontend も混ぜられる:
#     ops/19-build-images.sh --registry ghcr.io/USER --push --only delivery-service
#     ops/19-build-images.sh --registry ghcr.io/USER --push --only "delivery-service frontend"
#   common はサービスではなくライブラリだ — 書かない。Gradle が自動で一緒に作る。
#
# ── arm64 (OCI Ampere) にデプロイするなら ──────────────────────────────
#
# **インスタンスの上でそのまま回すのが最も速い。** Ampere は arm64 なので --platform を
# 与えなくてもホスト基準で arm64 になり、エミュレーションがまったくない:
#
#   ssh ubuntu@<Ampere-IP>
#   ./ops/19-build-images.sh --registry ghcr.io/USER --push
#
# Mac でリモート向けに作るときだけ --platform が必要だ。Apple Silicon も arm64 なので
# OCI Ampere 向けならやはりネイティブだ — 遅くなる組み合わせは**amd64 を arm で、またはその逆で**
# 作るときだけだ(ops/Dockerfile.runtime のコメント参照: jar は一度だけビルドするのでそれさえ短い)。
#
set -euo pipefail

# ---------------------------------------------------------------- 既定値

REGISTRY="${REGISTRY:-localhost:5000}"
PLATFORM=""                     # 空ならホストのアーキテクチャ
OUTPUT=""                       # --push | --load
# 既定の JRE は ops/Dockerfile.runtime の固定値(正確な版 + ダイジェスト、B-98) — 二か所に別々に書かない
JRE_IMAGE="${JRE_IMAGE:-$(sed -n 's/^ARG JRE_IMAGE=//p' "$(dirname "$0")/Dockerfile.runtime")}"
SKIP_GRADLE="${SKIP_GRADLE:-0}"
ONLY=""

# ── タグは基本的に**リビジョン**だ ──────────────────────────────────────
#
# 以前の既定値は `1.0.0` だった。人が選んだ数字なので二つのことが同時に壊れた:
#
#   ① 追跡不能 — クラスタで動く `:1.0.0` がどのコミットかを知る方法がない。
#      「このバグはデプロイ版に入っているか?」に答えられないということだ。
#   ② 同じタグの再利用 — 直して再び push してもノードはキャッシュされたイメージを使い続ける
#      (imagePullPolicy の既定値が IfNotPresent)。このセッションで実際に経験した。
#
# コミット SHA は両方を解決する。決して再利用されず、イメージからソースへたどれる。
# リリース候補の名前はリビジョンだ — 人が選んだ瞬間にその性質を失う。
if [ -z "${TAG:-}" ]; then
    if TAG=$(git -C "$(dirname "$0")/.." rev-parse --short=12 HEAD 2>/dev/null); then
        :
    else
        TAG="0.0.0-nogit"
    fi
fi

# フロントエンドはビルド時に値がバンドルに埋め込まれる(実行時の環境変数では変えられない)。
#
# 値は環境変数で受け取るか**ops/frontend.env**(gitignore — ops/frontend.env.example をコピー)から読む。環境変数があればそちらが
# 勝つ。
#
# 🐛 シェルで `REACT_APP_API_URL=https://…` を**一行で別に**打つと、それはそのシェルの変数にすぎずスクリプトには渡らない(export が
# なければ子プロセスは見えない)。echo では見えるので「設定したのに空だと言われる」になる。ファイルならそういうことはない。
FRONTEND_ENV="${FRONTEND_ENV:-$(cd "$(dirname "$0")" && pwd)/frontend.env}"
FRONTEND_ENV_LOADED=""
if [ -f "$FRONTEND_ENV" ]; then
    # source しない — REACT_APP_* キーだけ、値は文字どおり(引用符は一重外す)。コマンドが混ざっていても実行されない。
    while IFS= read -r line || [ -n "$line" ]; do
        line="${line%$'\r'}"
        case "$line" in ''|'#'*) continue ;; esac
        key="${line%%=*}"; val="${line#*=}"
        key="${key#export }"; key="${key// /}"
        [[ "$key" =~ ^REACT_APP_[A-Z0-9_]+$ ]] || continue
        case "$val" in \"*\") val="${val:1:${#val}-2}" ;; \'*\') val="${val:1:${#val}-2}" ;; esac
        if [ -z "${!key:-}" ]; then
            printf -v "$key" '%s' "$val"
            export "${key?}"
            FRONTEND_ENV_LOADED="$FRONTEND_ENV_LOADED $key"
        fi
    done < "$FRONTEND_ENV"
fi
REACT_APP_API_URL="${REACT_APP_API_URL:-}"
REACT_APP_PAYPAL_CLIENT_ID="${REACT_APP_PAYPAL_CLIENT_ID:-}"
# ポートワン(任意)。加盟店識別コードは公開値だ(imp で始まる)。PG コードはコンソールの決済チャネルと
# 同じでなければならない — 違うと決済画面が「登録されていない PG」で開く。
REACT_APP_PORTONE_IMP_CODE="${REACT_APP_PORTONE_IMP_CODE:-}"
REACT_APP_PORTONE_PG="${REACT_APP_PORTONE_PG:-html5_inicis}"
# ポートワン V2(新規アカウント)。Store ID(store-…)とチャネルキー(channel-key-…)は公開値だ。両方あれば
# 画面は V2 で動作し上の V1 の値は無視される。請求通貨(KRW など)は注文が持ってくる。
REACT_APP_PORTONE_STORE_ID="${REACT_APP_PORTONE_STORE_ID:-}"
REACT_APP_PORTONE_CHANNEL_KEY="${REACT_APP_PORTONE_CHANNEL_KEY:-}"
# イニシス日本決済(CBT JPPG)は決済画面に店舗情報が必須だ — 店舗名・連絡先は画面のコード(util/portone.js)、メールだけここ(公開値)。
REACT_APP_PORTONE_STORE_EMAIL="${REACT_APP_PORTONE_STORE_EMAIL:-}"
# 店舗通貨 — サーバーの STORE_CURRENCY と同じでなければならない。請求通貨は注文が持ってくるのでビルド引数ではない。
REACT_APP_STORE_CURRENCY="${REACT_APP_STORE_CURRENCY:-USD}"

SERVICES="eureka-server config-server gateway-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 時間計測
#
# なぜ入れるか: 「ビルドが遅い」までは誰でも知っているが、**どこが**遅いかは誰も知らない。
# このスクリプトは性格のまったく違う仕事三つ(Java コンパイル / Docker ビルド+プッシュ / CRA バンドル)を
# 続けて行うので、合計時間だけを見て直そうとすると見当違いの所をいじることになる。
#
# 実際にそうだった。jar が再現可能でなくレイヤーが毎回変わることを見つけて直したが
# (build.gradle の preserveFileTimestamps) 体感時間はそのままだった — プッシュがボトルネックでは
# なかったからだ。計測せずに直した代償だ。
#
# だから区間ごとに秒を測り最後に表で出す。次に「遅い」という話が出たら
# 推測の代わりにこの表を見る。
TIMINGS=""
now() { date +%s; }
record() {   # record <ラベル> <開始秒>
    TIMINGS="${TIMINGS}$(( $(now) - $2 ))|$1
"
}

# ---------------------------------------------------------------- 引数

while [ $# -gt 0 ]; do
    case "$1" in
        --registry) REGISTRY="$2"; shift 2 ;;
        --tag)      TAG="$2";      shift 2 ;;
        --platform) PLATFORM="$2"; shift 2 ;;
        --only)     ONLY="$2";     shift 2 ;;
        --push)     OUTPUT="--push"; shift ;;
        --load)     OUTPUT="--load"; shift ;;
        --skip-gradle) SKIP_GRADLE=1; shift ;;
        -h|--help)
            sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'
            exit 0 ;;
        *) die "不明なオプション: $1" ;;
    esac
done

command -v docker >/dev/null || die "docker が必要です"
docker buildx version >/dev/null 2>&1 || die "docker buildx が必要です (Docker 19.03+)"

# プラットフォーム未指定ならホストのアーキテクチャに固定する。明示しないと buildx がホストの
# アーキテクチャで作るが、そうすると「なぜ amd64 ノードで動かない?」をあとで経験することになる。
if [ -z "$PLATFORM" ]; then
    case "$(uname -m)" in
        x86_64|amd64)  PLATFORM="linux/amd64" ;;
        arm64|aarch64) PLATFORM="linux/arm64" ;;
        *) die "ホストのアーキテクチャが分かりません: $(uname -m). --platform で指定してください" ;;
    esac
    warn "--platform 未指定 → ホスト基準の $PLATFORM でビルドします"
fi

MULTIARCH=0
case "$PLATFORM" in *,*) MULTIARCH=1 ;; esac

# 出力方式の決定と検証。
if [ -z "$OUTPUT" ]; then
    if [ "$MULTIARCH" = "1" ]; then
        die "マルチアーキテクチャのビルドには --push が必要です (下の説明を参照)"
    fi
    OUTPUT="--load"
    warn "--push/--load 未指定 → --load (ローカルの Docker にだけ保存)"
fi

# ⚠️ Docker の既定のイメージストアは**一つのイメージに複数のアーキテクチャを入れられない。**
#    マルチアーキの成果物はマニフェストリストなのでレジストリにしか上げられない。
#    (containerd image store を有効にすれば --load もできるが、既定値ではないので前提にしない。)
if [ "$MULTIARCH" = "1" ] && [ "$OUTPUT" = "--load" ]; then
    die "マルチアーキテクチャは --load で取り込めません。--push を使うかプラットフォームを一つだけ指定してください"
fi

# ⚠️ frontend は Java サービスではない — 3 段階で dist を作って別にビルドする。
#    ところが以前は `--only frontend` がこのリストにそのまま入り、2 段階が frontend の
#    **jar を探して死んでいた**(「frontend の jar が見つからない」というエラー)。3 段階まで進めもしないので
#    `--only frontend` ではフロントエンドを決して作れなかった。
#    ここで取り除く。リストが空なら 2 段階は飛ばす。
BUILD_FRONTEND=1
if [ -n "$ONLY" ]; then
    SERVICES=$(printf '%s\n' $ONLY | grep -vx frontend | tr '\n' ' ' || true)
    # 🐛 以前は 3 段階の条件が `[ "$ONLY" = "frontend" ]` だった。文字列を丸ごと比べるので
    #    `--only "delivery-service frontend"` のように**二つ以上与えるとフロントエンドが静かに
    #    抜けていた。** スクリプトは成功で終わり、デプロイしたあとで初めて「画面がそのまま」で表に出る。
    #    単語単位で見る。
    BUILD_FRONTEND=0
    case " $ONLY " in *" frontend "*) BUILD_FRONTEND=1 ;; esac
fi

# ---------------------------------------------------------------- 失敗を語らせる
#
# 以前はすべてのビルドを `>/dev/null 2>&1` で回し「ビルド失敗」だけを出していた。それでは
# なぜ失敗したかを知る方法がない — しかも「上のコマンドを直接実行してください」と案内しながら
# 肝心のそのコマンドを出力もしていなかった。今は出力を取っておき失敗時に見せる。

BUILD_LOG="$(mktemp)"
trap 'rm -f "$BUILD_LOG"' EXIT

# よくある失敗を見分けて何をすべきかを伝える。ops/26 が発射失敗を分類するのと同じだ。
explain_failure() {
    # スコープ不足とログイン失敗を**区別する。** ログに [auth] ... DONE が出ていればログインは
    # すでに成功しており、そのとき「もう一度ログインしてください」と案内すると無駄骨を折らせるだけだ。
    if grep -qiE 'does not match expected scopes|insufficient_scope' "$BUILD_LOG"; then
        warn "ログインはできましたが **トークンのスコープが足りません** — ログインし直しても解決しません。"
        warn "  今のトークンがどのスコープを持っているか確認してください(トークンの値は表示されません):"
        warn "    curl -sI -H \"Authorization: Bearer \$GHCR_PAT\" https://api.github.com/user \\"
        warn "      | grep -i x-oauth-scopes"
        warn ""
        warn "  · write:packages が一覧にない → GitHub のトークン設定でチェックして保存してください"
        warn "  · x-oauth-scopes ヘッダーがまったく出ない → **fine-grained トークン**です。"
        warn "    GHCR への push には classic トークンが必要です。Tokens (classic) で新しく作ってください"
        warn ""
        warn "  トークンを直した後は必ずログインし直してください(資格情報がキャッシュされます):"
        warn "    docker logout ghcr.io && echo \"\$GHCR_PAT\" | docker login ghcr.io -u <USER> --password-stdin"
    elif grep -qiE 'permission_denied: read_package|permission_denied' "$BUILD_LOG"; then
        # ⚠️ この失敗を上の「ログインの問題」と**必ず区別しなければならない。** ログインは成功し
        #    トークンも発行されたのに(ログに `[auth] ... pull,push token` が DONE と出る)
        #    push だけが拒否された状態だ。ここで「PAT を作り直してください」と案内すると何の役にも
        #    立たないことをさせることになる — 実際に最初のパイプライン実行でこの誤診をした。
        #
        #    原因は**パッケージとリポジトリの連携**だ。GHCR パッケージは作った主体のものであり、
        #    人が PAT で先に push しておいたパッケージはリポジトリに連携されていない。そのため
        #    Actions の GITHUB_TOKEN は packages: write があってもそのパッケージに触れられない。
        warn "ログインはできましたが **パッケージへのアクセスが拒否**されました — 資格情報の問題ではありません。"
        warn "  GHCR パッケージがこのリポジトリに紐付いていないときに返る応答です。"
        warn "  (人が PAT で先に push したパッケージは自動では紐付きません。)"
        warn ""
        warn "  解決 ① 推奨 — パッケージごとに一度だけやれば終わります:"
        warn "    github.com/users/<OWNER>/packages/container/<パッケージ>/settings"
        warn "    → Manage Actions access → Add Repository → このリポジトリ → Role: Write"
        warn ""
        warn "  解決 ② 暫定 — リポジトリのシークレット GHCR_PAT(classic, write:packages)を入れると"
        warn "    ワークフローが GITHUB_TOKEN の代わりにそれを使います。ただし寿命の長い秘密が"
        warn "    一つ増えるので ① に移すほうがよいです。"
    elif grep -qiE 'denied|unauthorized|authentication required' "$BUILD_LOG"; then
        warn "レジストリが拒否しました — ログインか権限の問題です:"
        warn "    echo \"\$GHCR_PAT\" | docker login ghcr.io -u <USER> --password-stdin"
        warn "  PAT は **classic** でなければならず write:packages スコープが必要です"
        warn "  --registry のユーザー名がログインしたアカウントと同じかも確認してください(小文字でなければなりません)"
    elif grep -qiE 'exec format error|no match for platform|cannot be used' "$BUILD_LOG"; then
        warn "要求したアーキテクチャを実行できません — エミュレーションがありません:"
        warn "    docker run --privileged --rm tonistiigi/binfmt --install all"
    elif grep -qiE 'pull access denied|manifest unknown|not found|failed to resolve' "$BUILD_LOG"; then
        warn "ベースイメージを取得できませんでした: $JRE_IMAGE"
        warn "  レジストリのミラーを使うには: JRE_IMAGE=mirror.gcr.io/library/${JRE_IMAGE#*/} $0 ...  (同じ版 · ダイジェスト)"
    elif grep -qiE 'no space left on device' "$BUILD_LOG"; then
        warn "ディスクがいっぱいです:  docker system prune -af  /  df -h"
    elif grep -qiE 'i/o timeout|TLS handshake|failed to dial|proxyconnect' "$BUILD_LOG"; then
        warn "ネットワークの問題のようです — プロキシ・DNS・アウトバウンドのファイアウォールを確認してください"
    fi
}

# イメージに入れる jar を選び、実行できる jar かを確認する。
#
# 以前: `ls *.jar | head -1` を確認なしに入れていた — 切れた jar・名前順で最初の古い版(…-0.0.1-SNAPSHOT.jar)が
#    入ってもビルド・push・レジストリの 14 個確認がすべて通り、Pod が "Error: Invalid or corrupt jarfile
#    /app/app.jar" で 1 秒で死ぬとき(exit 1)に初めて表に出る。
#    (2026-10-18 デモの saga-projection がその症状だったが、そのときレジストリのイメージの jar は無事だった — ハッシュが
#     ビルド結果と同じだった。壊れていたのはあるノードが展開しておいたコピーだった — ops/28 show_startup_error の案内。この確認は
#     同じ症状のビルド側の原因を push 前に防ぐ。)
#    今は最も新しい jar を選び、zip が完全か(CRC)・MANIFEST に Main-Class があるかを見てからだけイメージを作る。
pick_jar() {   # pick_jar <モジュール> — jar のパスを出力、使えなければ理由を stderr に書いて 1
    local m="$1" jar
    jar=$(ls -t "$m"/build/libs/*.jar 2>/dev/null | grep -v plain | head -1 || true)
    if [ -z "$jar" ]; then
        echo "$m の jar が見つかりません (gradle ビルドが必要です)" >&2
        return 1
    fi
    if command -v python3 >/dev/null 2>&1; then
        if ! python3 -I - "$jar" <<'PY'
import sys, zipfile
try:
    with zipfile.ZipFile(sys.argv[1]) as z:
        bad = z.testzip()
        if bad:
            sys.exit(f"CRC が合わない項目: {bad}")
        manifest = z.read("META-INF/MANIFEST.MF").decode("utf-8", "replace")
except (zipfile.BadZipFile, KeyError, OSError, EOFError) as e:
    sys.exit(f"zip として読めない: {e}")
if "Main-Class:" not in manifest:
    sys.exit("MANIFEST に Main-Class がない — 実行 jar(bootJar)ではない")
PY
        then
            echo "$jar を実行できません — この jar で作ったイメージは 'Invalid or corrupt jarfile' で落ちます。" >&2
            echo "  ディスク(df -h)を確認して消した後ビルドし直してください:  rm -f $m/build/libs/*.jar && $0 ... --only $m" >&2
            return 1
        fi
    else
        warn "python3 がないので $jar が完全か確認できませんでした" >&2
    fi
    printf '%s\n' "$jar"
}

# 実行し、失敗したら**なぜ**失敗したかを見せてから死ぬ。
run_build() {  # run_build <説明> <コマンド...>
    local what="$1"; shift
    if "$@" >"$BUILD_LOG" 2>&1; then
        return 0
    fi
    printf '\n'
    printf '  \033[0;31m─ %s 失敗 — 最後の出力 ─────────────────────────\033[0m\n' "$what"
    tail -25 "$BUILD_LOG" | sed 's/^/      /'
    printf '\n'
    explain_failure
    printf '\n  コマンド全体:\n      %s\n' "$*"
    die "$what 失敗"
}

# --push なのにログインしていなければ 12 個をすべてビルドしたあと最後に拒否される。
# その前に言ってあげる。(config.json に項目があるかだけ見る — 値は読まない。)
# ⚠️ 同じタグを上書きすると**ノードは新しいイメージを取得しない。** マニフェストに
#    imagePullPolicy がなくタグが latest でないので既定値が IfNotPresent だからだ。
#    実際にこのせいで「イメージを直して push したのになぜそのままなのか」を経験した — kubelet は
#    `Container image "...:1.0.0" already present on machine` とだけ出す。
if [ "$OUTPUT" = "--push" ] && command -v docker >/dev/null 2>&1; then
    # ⚠️ ONLY をそのまま挟むと複数のとき "…/a b c" という存在しない名前になる。最初の対象だけを見る。
    PROBE_NAME=$(printf '%s\n' ${ONLY:-eureka-server} | head -1)
    PROBE="$REGISTRY/ecommerce-msa/$PROBE_NAME:$TAG"
    case "$PROBE" in *" "*) PROBE="" ;; esac      # --only が複数なら飛ばす
    if [ -n "$PROBE" ] && docker manifest inspect "$PROBE" >/dev/null 2>&1; then
        warn "タグ $TAG がレジストリに **既にあります** — 上書きすることになります。"
        warn "  ノードに同じタグがキャッシュされていると新しいイメージを取得しません(IfNotPresent)。"
        warn "  安全な方法: --tag を上げてデプロイ時にイメージを差し替える"
        warn "    $0 ... --tag <新タグ>"
        warn "    kubectl -n ecommerce set image deploy/<名前> <コンテナ>=$REGISTRY/ecommerce-msa/<名前>:<新タグ>"
        warn "  同じタグにこだわるならノードのキャッシュを消す必要があります:"
        warn "    sudo k3s crictl rmi $PROBE"
    fi
fi

if [ "$OUTPUT" = "--push" ]; then
    REG_HOST="${REGISTRY%%/*}"
    DOCKER_CFG="${DOCKER_CONFIG:-$HOME/.docker}/config.json"
    if [ -f "$DOCKER_CFG" ] && grep -q "\"$REG_HOST\"" "$DOCKER_CFG" 2>/dev/null; then
        info "$REG_HOST のログイン項目を確認"
    else
        warn "$REG_HOST にログインした形跡がありません — push で拒否されるかもしれません"
        warn "    echo \"\$GHCR_PAT\" | docker login $REG_HOST -u <USER> --password-stdin"
        warn "  (資格情報ヘルパーを使うと config.json に残らないことがあります — その場合この警告は誤検知です)"
    fi
fi

# ---------------------------------------------------------------- buildx ビルダー

# 既定の 'docker' ドライバはマルチプラットフォームができない。必要なときだけコンテナドライバを作る。
BUILDER=""
if [ "$MULTIARCH" = "1" ]; then
    if ! docker buildx inspect ecommerce-multiarch >/dev/null 2>&1; then
        log "マルチアーキテクチャ用の buildx ビルダーを作成"
        docker buildx create --name ecommerce-multiarch --driver docker-container --use >/dev/null \
            || die "buildx ビルダーを作れませんでした"
    fi
    BUILDER="--builder ecommerce-multiarch"

    # 別のアーキテクチャをビルドするにはそのアーキテクチャのバイナリを実行できなければならない
    # (ベースイメージの mkdir/chown のような RUN)。macOS の OrbStack/Docker Desktop は
    # Rosetta・QEMU を標準で提供するが、Linux ホストは binfmt の登録が別に必要だ。
    if ! docker buildx inspect ecommerce-multiarch 2>/dev/null | grep -q "$(echo "$PLATFORM" | cut -d, -f2)"; then
        warn "要求したプラットフォームがビルダーに見えません。エミュレーションがなければ失敗します:"
        warn "  docker run --privileged --rm tonistiigi/binfmt --install all"
    fi
fi

log "設定"
info "レジストリ : $REGISTRY"
info "タグ       : $TAG"
info "プラットフォーム : $PLATFORM"
info "出力       : $OUTPUT"

# 作業ツリーが汚れているとイメージのタグ(コミット SHA)が**嘘になる。** その SHA をチェックアウトしても
# 作ったばかりのイメージを再現できない。リリース候補の定義が「リビジョン」なのにリビジョンでたどれない
# 成果物が出ることになるので、push するときは特に大きく警告する。
if git rev-parse --git-dir >/dev/null 2>&1 && [ -n "$(git status --porcelain 2>/dev/null)" ]; then
    warn "作業ツリーにコミットされていない変更があります — タグ $TAG から辿ってもこのイメージは再現できません"
    [ "$OUTPUT" = "--push" ] && warn "  レジストリに上げるなら先にコミットしてください。でなければ --tag で一時タグを付けてください"
fi

# ---------------------------------------------------------------- 1. jar ビルド (一度だけ)

# ⭐ Java のバイトコードはアーキテクチャに依存しない。jar は**ネイティブで一度だけ**作り、
#    アーキテクチャごとに違うのは JRE のベースイメージだけだ。こうすると QEMU の上で Gradle を
#    回すことがまったくない(それがマルチアーキビルドが遅くなるほぼ唯一の原因だ)。
# Java サービスを一つも作らないとき(例: --only frontend)は jar が要らない。
# 以前はそれでも全体の bootJar を回して数分を無駄にしていた。
BUILD_STARTED_AT=$(now)

if [ -z "${SERVICES// /}" ]; then
    warn "1/3  Java サービスの対象がないので bootJar を飛ばします"
elif [ "$SKIP_GRADLE" != "1" ]; then
    # ── --only なら**そのモジュールの bootJar だけ**作る ─────────────────────
    #
    # 以前は `--only user-service` を与えてもここで `gradlew bootJar` をそのまま回して
    # **13 個のモジュールをすべて**ビルドしていた。--only は 2 段階(イメージ)だけを絞っていたのだ。そのため
    # ops/31-deploy-one.sh(「サービス一つだけ速く」)が全体ビルドとほぼ同じ時間を使い、
    # 「個別ビルドを作ったのになぜ速くならないのか」となった。
    #
    # Gradle は依存モジュール(:common など)を自動で一緒に作る。だからここで必要なのは
    # 対象モジュールのタスクパスだけだ。
    GRADLE_TASKS="bootJar"
    if [ -n "$ONLY" ] ; then
        GRADLE_TASKS=""
        for m in $SERVICES; do
            GRADLE_TASKS="$GRADLE_TASKS :$m:bootJar"
        done
    fi

    log "1/3  bootJar ビルド (ネイティブ、アーキテクチャ非依存)${ONLY:+ —$GRADLE_TASKS}"
    t0=$(now)
    # gradlew に実行権限のないチェックアウトがあるので `sh gradlew` を先に試す。
    # 両方失敗したら二回目の試行の出力を見せる — 静かに死なないように。
    if ! sh gradlew $GRADLE_TASKS -q >/dev/null 2>&1; then
        run_build "gradle bootJar" ./gradlew $GRADLE_TASKS -q
    fi

    # ⚠️ 以前はここで無条件に `gradlew --stop` をしていた。そうすると**次のビルドが常に
    #    ゼロから始まる** — JVM が新しく起動し、設定段階をもう一度回り、増分ビルドが
    #    使っていたインメモリの状態がすべて消える。ファイルを一つ直しただけでも全体ビルドと同じくらいの時間が
    #    かかる理由がこれだった。直しては確認するを繰り返す開発ループで最も高くつく行が
    #    この一行だった。
    #
    #    デーモンを残しておくとメモリを数百 MB 抱えている。メモリがぎりぎりのノード(1~2GB)では
    #    そのほうが痛いこともあるので止める道を残す — ただし**既定値は残す側**だ。
    #    ビルドは一日に何度も行い、メモリが足りないノードはまれだ。
    if [ "${GRADLE_STOP:-0}" = "1" ]; then
        sh gradlew --stop >/dev/null 2>&1 || true
        info "gradle デーモン終了 (GRADLE_STOP=1) — 次のビルドはまっさらな状態から始まります"
    fi
    record "1/3 bootJar (gradle)" "$t0"
    info "jar 生成完了"
else
    warn "1/3  --skip-gradle → 既存の jar を使用"
fi

# ---------------------------------------------------------------- 2. サービスイメージ

log "2/3  サービスイメージのビルド"
stage2=$(now)

for m in $SERVICES; do
    [ -d "$m" ] || { warn "$m ディレクトリなし — スキップ"; continue; }
    svc0=$(now)

    jar=$(pick_jar "$m") || die "$m の jar をイメージに入れられません(上記)"

    port=$(grep -hoP '^\s*port:\s*\K\d+' "$m"/src/main/resources/application*.yml 2>/dev/null | head -1 || echo 8080)

    # コンテキストを jar のディレクトリに絞る。リポジトリ全体を送るとサービスごとに数百 MB を転送する。
    run_build "$m イメージのビルド" \
        docker buildx build $BUILDER \
        --platform "$PLATFORM" \
        -f ops/Dockerfile.runtime \
        --build-arg "JAR_FILE=$(basename "$jar")" \
        --build-arg "SERVICE_PORT=$port" \
        --build-arg "JRE_IMAGE=$JRE_IMAGE" \
        -t "$REGISTRY/ecommerce-msa/$m:$TAG" \
        $OUTPUT \
        "$(dirname "$jar")"

    info "$m:$TAG  (port $port)  $(( $(now) - svc0 ))s"
done
record "2/3 サービスイメージ ($(printf '%s\n' $SERVICES | grep -c . )個)" "$stage2"

# ---------------------------------------------------------------- 3. フロントエンド

if [ "$BUILD_FRONTEND" = "1" ]; then
    log "3/3  フロントエンドイメージのビルド"

    if [ -n "$FRONTEND_ENV_LOADED" ]; then
        info "フロント設定ファイルから読み込み($FRONTEND_ENV):$FRONTEND_ENV_LOADED"
    fi
    # REACT_APP_* はバンドルに埋め込まれるので dist を作る前に決まっていなければならない。
    # ⚠️ ここで誤った値が通ると**イメージを作り直さないと**直せない。実行時に
    #    変える方法がない。だから空かどうかだけでなく形まで見る。
    if [ -z "$REACT_APP_API_URL" ]; then
        warn "REACT_APP_API_URL が空です — バンドルの API アドレスが undefined になります"
        warn "  $FRONTEND_ENV に書くか(cp ops/frontend.env.example ops/frontend.env)、export REACT_APP_API_URL=… で渡してください"
        warn "  (export せずに別に打った変数はスクリプトに渡りません)"
    else
        case "$REACT_APP_API_URL" in
            https://*|http://*) ;;
            *) die "REACT_APP_API_URL が http:// または https:// で始まっていません:
    $REACT_APP_API_URL" ;;
        esac
        # Markdown のリンク・引用符・空白が混ざって入ってくる事故が実際にあった:
        #   https:[www.example.com](https://www.example.com)
        # このままバンドルに埋め込まれるとフロントエンドが API をまったく呼べない。
        case "$REACT_APP_API_URL" in
            *'['*|*']'*|*'('*|*')'*|*' '*|*'"'*|*"'"*)
                die "REACT_APP_API_URL に括弧・空白・引用符があります — 貼り付けミスのようです:
    $REACT_APP_API_URL

    Markdown のリンクをそのままコピーするとこうなります。アドレスだけ入れてください:
        https://shop.example.com" ;;
        esac
        # パスが付くとフロントエンドが `${URL}/user-service/...` と連結して二重のパスになる。
        case "${REACT_APP_API_URL#https://}" in
            */*) warn "REACT_APP_API_URL にパスが付いています: $REACT_APP_API_URL"
                 warn "  フロントエンドが後ろに /user-service/... を付けるので通常はホストまでだけ入れます" ;;
        esac
        info "API アドレス: $REACT_APP_API_URL"
    fi

    # ⚠️ PayPal のクライアント id もバンドルに埋め込まれる。空だと SDK プロバイダが client-id
    #    パラメータをまるごと抜いてスクリプトを呼び、PayPal が 400 を返したあとブラウザで
    #    こう爆発する:
    #
    #        SDK Validation error: 'Expected client-id to be passed'
    #
    #    ビルドは成功し他の画面も無事だ — **決済画面だけ**が壊れ、それも人が
    #    チェックアウトまで押してみないとわからない。REACT_APP_API_URL と同じ類の事故なのにここだけ
    #    警告がなかった。
    if [ -z "$REACT_APP_PAYPAL_CLIENT_ID" ]; then
        warn "REACT_APP_PAYPAL_CLIENT_ID が空です — 決済画面が SDK の読み込みで壊れます"
        warn "  $FRONTEND_ENV に書くか export REACT_APP_PAYPAL_CLIENT_ID=… で渡してください"
        warn "  (サンドボックスのキーでも構いません。決済を使わない予定なら無視してもよいですが、チェックアウトは開きません)"
    else
        case "$REACT_APP_PAYPAL_CLIENT_ID" in
            *' '*|*'"'*|*"'"*|*'['*|*']'*)
                die "REACT_APP_PAYPAL_CLIENT_ID に空白・引用符・括弧があります — 貼り付けミスのようです" ;;
        esac
        # 値そのものは出さない。長さと先頭だけを残して「渡ってきたかどうか」を確認できるようにする。
        info "PayPal client id: ${REACT_APP_PAYPAL_CLIENT_ID:0:6}… (${#REACT_APP_PAYPAL_CLIENT_ID}文字)"
    fi

    # ポートワンは任意だ。空なら決済手段のリストでポートワンを押したとき「設定されていない」
    # 案内が出て残りはそのまま動作する — だから warn ではなく info だ。
    if [ -n "$REACT_APP_PORTONE_STORE_ID" ]; then
        case "$REACT_APP_PORTONE_STORE_ID" in
            store-*) ;;
            *) warn "REACT_APP_PORTONE_STORE_ID が store- で始まっていません — V2 の Store ID で合っているか確認してください" ;;
        esac
        [ -n "$REACT_APP_PORTONE_CHANNEL_KEY" ] \
            || warn "REACT_APP_PORTONE_STORE_ID はあるのに REACT_APP_PORTONE_CHANNEL_KEY がありません — 決済画面が開きません"
        info "PortOne V2: store=${REACT_APP_PORTONE_STORE_ID:0:12}… channel=${REACT_APP_PORTONE_CHANNEL_KEY:0:16}… store-currency=$REACT_APP_STORE_CURRENCY"
        [ -z "$REACT_APP_PORTONE_IMP_CODE" ] || info "  (V1 の識別コードもありますが V2 が優先します)"
    elif [ -z "$REACT_APP_PORTONE_IMP_CODE" ]; then
        info "REACT_APP_PORTONE_IMP_CODE / STORE_ID なし — PortOne 決済は画面で無効"
    else
        case "$REACT_APP_PORTONE_IMP_CODE" in
            imp*) ;;
            *) warn "REACT_APP_PORTONE_IMP_CODE が imp で始まっていません — 加盟店識別コードで合っているか確認してください" ;;
        esac
        info "PortOne 識別コード: ${REACT_APP_PORTONE_IMP_CODE:0:5}… (${#REACT_APP_PORTONE_IMP_CODE}文字), PG=$REACT_APP_PORTONE_PG"
    fi

    npm0=$(now)
    (
        cd frontend
        [ -d node_modules ] || run_build "npm ci" npm ci --silent
        # env で包む — run_build はコマンドを受け取るので `VAR=x cmd` の接頭辞を使えない。
        run_build "フロントエンドバンドルのビルド" env \
            REACT_APP_API_URL="$REACT_APP_API_URL" \
            REACT_APP_PAYPAL_CLIENT_ID="$REACT_APP_PAYPAL_CLIENT_ID" \
            REACT_APP_PORTONE_IMP_CODE="$REACT_APP_PORTONE_IMP_CODE" \
            REACT_APP_PORTONE_PG="$REACT_APP_PORTONE_PG" \
            REACT_APP_PORTONE_STORE_ID="$REACT_APP_PORTONE_STORE_ID" \
            REACT_APP_PORTONE_CHANNEL_KEY="$REACT_APP_PORTONE_CHANNEL_KEY" \
            REACT_APP_PORTONE_STORE_EMAIL="$REACT_APP_PORTONE_STORE_EMAIL" \
            REACT_APP_STORE_CURRENCY="$REACT_APP_STORE_CURRENCY" \
            REACT_APP_PROFILE=production \
            PUBLIC_URL="" \
            NODE_ENV=production \
            npm run build --silent
    )

    # 空の dist を包むと**200 を返す空のサイト**ができる。最も気づきにくい失敗だ。
    [ -f frontend/dist/index.html ] || die "frontend/dist/index.html がありません — バンドルのビルドが黙って失敗しました"
    record "3/3 フロントバンドル (npm)" "$npm0"
    info "dist 生成完了 (静的ファイル — アーキテクチャ非依存)  $(( $(now) - npm0 ))s"

    img0=$(now)
    run_build "フロントエンドイメージのビルド" \
        docker buildx build $BUILDER \
        --platform "$PLATFORM" \
        -f ops/Dockerfile.frontend-runtime \
        -t "$REGISTRY/ecommerce-msa/frontend:$TAG" \
        $OUTPUT \
        frontend

    record "3/3 フロントイメージ (docker)" "$img0"
    info "frontend:$TAG"
fi

# ---------------------------------------------------------------- 仕上げ

log "完了"
info "イメージの接頭辞: $REGISTRY/ecommerce-msa/"

# どこに時間が使われたか。合計だけを見ると毎回同じ所を見誤ることになる(上の「時間計測」コメント)。
printf '\n  \033[1;36m所要時間\033[0m\n'
printf '%s' "$TIMINGS" | while IFS='|' read -r secs label; do
    [ -n "$label" ] || continue
    printf '    %5ss  %s\n' "$secs" "$label"
done
printf '    %5ss  \033[1m合計\033[0m\n' "$(( $(now) - BUILD_STARTED_AT ))"

if [ "$OUTPUT" = "--load" ]; then
    warn "ローカルの Docker にだけあります。クラスターに上げるには --push を使ってください"
fi

cat <<EOF

  次のステップ — **ops/28-deploy.sh 一つで** デプロイする(環境は引数):

    ./ops/28-deploy.sh prod $TAG
    ./ops/28-deploy.sh dev  $TAG      # 同じスクリプト、同じパス。環境だけが違う

  28 がすること: レジストリにイメージが実際にあるか確認 → オーバーレイにタグを注入(コミットされた
  ファイルには触れない) → ロールアウト待ち → ops/06 スモーク → 失敗したら **直前の版に自動で戻す**。

  手でやるなら(推奨しない — デプロイ順序とスモークのゲートを自分で守る必要がある):

    kubectl apply -k k8s-overlays/prod
    kubectl apply -f k8s/70-autoscaling.yaml

  ⚠️ k8s/ に kustomization.yaml ができたので \`kubectl apply -f k8s/\` はもう使えない。
     個別ファイルの適用はそのままできる。
     (この行のバッククォートは必ずエスケープする。この heredoc は \$TAG を置換するために引用符
      なしで開いたので \`...\` も **コマンド置換** だ — 以前はこの案内文がビルドのたびに
      実際に kubectl apply -f k8s/ を実行して HPA を復活させ、イメージを 1.0.0 に
      戻していた。ConfigurationGuardrailTest B-47 がこのミスを防ぐ。)

  ⚠️ デプロイ順序: user-service を gateway-server より **先に** 上げる必要があります。
     (gateway が uid クレームのないトークンを拒否するので — docs/27 参照)
EOF
