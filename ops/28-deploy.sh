#!/usr/bin/env bash
#
# デプロイ — **すべての環境で同じ手順で。**
#
# 『Continuous Delivery』(Humble & Farley) 10 章:
#
#     "It is essential to use the same process to deploy to every environment"
#     "On no account should you have a different process for backing out than
#      you do for deploying"
#
# だからこのスクリプトは一つだけで、環境は**引数**である:
#
#   ./ops/28-deploy.sh dev  a1b2c3d4e5f6
#   ./ops/28-deploy.sh prod a1b2c3d4e5f6      # 同じコードパス。オーバーレイだけが違う
#   ./ops/28-deploy.sh prod --rollback        # 戻しも**同じコードパス**である
#
# 戻しに別の手順がないことが要点だ。別の手順は定義上ほとんど実行されず、
# そのため本当に必要な日 — 障害の真っ只中、明け方 — に初めて実行され、その日に初めてバグが
# 露わになる。ここでのロールバックは「直前にうまく動いていたバージョンを、いつも使うその経路で再デプロイする」
# 以上でも以下でもない。
#
# ── 何を検証し、何を拒否するか ───────────────────────────────────
#
#   1. レジストリにそのバージョンのイメージが**実際にあるか**を先に確認する。
#      なければクラスタに触れる前に死ぬ。「名前が解決される」が「そこに何かがある」を
#      意味しないことは、このプロジェクトで何度も経験した(docs/33 §13)。
#   2. コミットされたオーバーレイファイルは**決して変更しない。**タグの注入はリポジトリ内の
#      一時オーバーレイ(.deploy/、gitignore 済み)で行う。以前の手順は運用者に
#      `kustomize edit set image` をさせていたが、そうすると作業ツリーが汚れ、
#      「今デプロイされているのは何か」がコミットされていないローカル変更に隠れる。
#   3. デプロイ後の ops/06 スモークが**ゲート**である。失敗すれば直前のバージョンに自動で戻る。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/28-deploy.sh <環境> <バージョン>
#   ./ops/28-deploy.sh <環境> --rollback        直前の成功バージョンに戻す
#   ./ops/28-deploy.sh <環境> latest            既定ブランチの最新の緑のコミット(ops/tools/latest-green.sh — build.yml push 成功)
#                                               チェックアウトがそのコミットでなければならない — 違えば fetch · switch コマンドを示して止まる
#   本番クラスタ(APP_PUBLIC_URL が本番アドレス)で成功すると git タグ prod/<UTC 日付-時刻>-<SHA12> を作って push する
#   (GHCR の整理がそのタグのイメージを残す — 手作業の記録を減らす)。無効化 DEPLOY_TAG=0、本番以外で有効化 DEPLOY_TAG=1
#   続けてデプロイ前バックアップ(~/backups/pre-*)を整理する(ops/63 — 最新 2 個 · 7 日経っていないものは残す)。無効化 PREDEPLOY_PRUNE=0
#   他の ops/28 の実行(Ctrl+Z で止まったものを含む)が生きていればクラスターに触れる前に止まる — PID · 開始時刻 · 片付けのコマンドを知らせる
#   (ops/tools/deploy-running.sh、--dry-run · --report は見ない)。一緒に回すには ALLOW_PARALLEL_DEPLOY=1
#   本番でこのチェックアウトの k8s マニフェストが <バージョン> と違えば止まる(2026-12-27)。意図的に混ぜるなら ALLOW_CHECKOUT_MISMATCH=1
#
# ⚠️ **戻しはスキーマを戻さない。**--rollback はイメージだけを変える。マイグレーションは
#    アプリの起動時に適用され、前にしか進まない。そのため、あるデプロイがカラムを消したり名前を変えたりしていれば
#    戻した古いイメージは Hibernate validate で起動できない — あると信じた瞬間に存在しない
#    セーフティネットである。デプロイ前に何が適用されるかを見て、その後で戻せるかを判断すること:
#
#      ./ops/32-db-migration.sh pending     # このデプロイが DB を何に変えるか
#      ./ops/32-db-migration.sh drift       # 適用済みファイルを誰かが直したか(直していれば起動失敗)
#
#    規則は expand-contract である(ops/32 のコメント)。
#   ./ops/28-deploy.sh <環境> <バージョン> --dry-run  適用せず何が変わるかだけを見る
#   ./ops/28-deploy.sh --report                 デプロイ履歴とサイクルタイム
#
#   ./ops/28-deploy.sh <環境> --config-only [--restart <deploy>]...
#       イメージはそのままにして**設定だけ**を反映する(ConfigMap·Secret·Ingress など)。
#
#       🔴 このとき `kubectl apply -k k8s-overlays/<環境>` を直接打ってはならない。
#          そのオーバーレイの `images:` には手で書いた `newTag` が埋め込まれていて、apply は
#          **全サービスをそのタグに戻す。**実際にそうして数週間前のバージョンに戻った。
#          このスクリプトはクラスタで今動いているタグを読み、それで固定してから適用する。
#
#       ConfigMap はハッシュ接尾辞がないので、変わってもポッドは再起動しない。値を実際に
#       読ませるにはそのサービスを再起動する必要がある — それが --restart である:
#
#         ./ops/28-deploy.sh local --config-only --restart delivery-service
#
#   環境: k8s-overlays/ 配下のディレクトリ名(dev · prod · external · oci · local)
#   バージョン: パイプラインが付けたコミット SHA 12 文字。.github/workflows/build.yml を参照
#
#   オプション環境変数:
#     GATEWAY=https://shop.example.com   スモークの対象。未指定なら Ingress のホストから
#                                        推定し、それもなければ port-forward する
#     NO_SMOKE=1                         スモークゲートを省略(**検証されていないデプロイ**になる)
#     NO_ROLLBACK=1                      失敗しても自動で戻さない(原因調査用)
#     DEPLOY_JOURNAL=<パス>              デプロイ履歴ファイル(既定 ~/.ecommerce-msa/deploy-journal.tsv)
#     ROLLOUT_TIMEOUT=600s               既定値。マニフェストの startupProbe 予算(60×5 秒=300 秒)
#                                        より余裕がなければならない — 同じだと正常な起動がタイムアウトと
#                                        競合して負ける(下の説明)
#     APPLY_HPA=1                        HPA·PDB を強制的に適用する。既定では prod でだけ
#                                        · ops/68 の HPA 実験中(ConfigMap hpa-trial)なら local でも適用し、
#                                          HPA 対象の replicas は今の値に固定する(docs/107)
#     REGISTRY_API=http://<ホスト:ポート>    イメージの確認をそのレジストリの HTTP API で行う(クラスタ内の HTTP レジストリ)。
#                                        イメージ名のレジストリ部分(例: registry.local:5000)はノードのミラーキーなのでこのマシンでは
#                                        解決されず、docker manifest inspect は HTTP レジストリを拒否する
#                                        適用し、単一ノード環境(local·external·oci·dev)では
#                                        飛ばす — 理由は下の apply ブロックのコメントを参照
#
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

NS="${NS:-ecommerce}"
# ── ロールアウトの待ち時間 ────────────────────────────────────────────────────
#
# 以前の既定値は 300 秒だった。ところがすべてのアプリケーションマニフェストの startupProbe 予算も
# **ちょうど 300 秒**である(failureThreshold 60 × periodSeconds 5)。二つが同じだと、コンテナの開始
# 時間が少し加わるだけで正常な起動がタイムアウトに負ける — するとこのスクリプトは失敗と判定して
# **自動で戻し**、運用者は「ポッドがまた Running だ」を見てデプロイできたと誤解する。
# (実際に経験した: マイグレーション 4 つを一度に回す最初のデプロイで user-service がこうして
#  ロールバックされ、旧 ReplicaSet のポッドが Running なので成功したように見えた。)
#
# そこで startupProbe 予算の 2 倍にする。本当に起動に失敗したポッドは CrashLoopBackOff
# で先に現れるので、この値を増やしても障害を知るのが遅れるわけではない — 増えるのは
# 「遅いが結局は起動する」場合を待つ余裕だけである。
#
# ⚠️ マニフェストの failureThreshold·periodSeconds を上げるなら、この値も一緒に上げなければならない。
#    ガードレール B-43 が二つの値を照合する。
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
JOURNAL="${DEPLOY_JOURNAL:-$HOME/.ecommerce-msa/deploy-journal.tsv}"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
err()  { printf '  \033[0;31m✗\033[0m %s\n' "$*" >&2; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 引数

ENVIRONMENT=""
VERSION=""
DRY_RUN=0
DO_ROLLBACK=0
REPORT=0
CONFIG_ONLY=0
RESTART_DEPLOYS=""

while [ $# -gt 0 ]; do
    case "$1" in
        --dry-run)  DRY_RUN=1; shift ;;
        --rollback) DO_ROLLBACK=1; shift ;;
        --report)   REPORT=1; shift ;;
        --config-only) CONFIG_ONLY=1; shift ;;
        --restart)  [ -n "${2:-}" ] || die "--restart の後に Deployment 名が必要です"
                    RESTART_DEPLOYS="$RESTART_DEPLOYS $2"; shift 2 ;;
        -h|--help)  sed -n '2,60p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*)         die "不明なオプション: $1" ;;
        *)
            if [ -z "$ENVIRONMENT" ]; then ENVIRONMENT="$1"
            elif [ -z "$VERSION" ];  then VERSION="$1"
            else die "引数が多すぎます: $1"
            fi
            shift ;;
    esac
done

# ---------------------------------------------------------------- デプロイ履歴
#
# なぜファイルが必要か: デプロイしてしまうと**直前のバージョンはクラスタのどこにも残らない。**
# Deployment の revision history には残るがイメージタグを辿るのは面倒で、
# `kubectl rollout undo` はこのプロジェクトが望むものと違う — undo はポッドスペックだけを
# 戻すので、その間にオーバーレイが変わっていれば次の apply で黙ってまた前に進む。
# ここでは「直前にスモークまで通ったバージョン」を明示的に書いておき、それを**順方向で
# 再デプロイ**する。

journal_append() {   # journal_append <env> <version> <result>
    mkdir -p "$(dirname "$JOURNAL")" 2>/dev/null || return 0
    local committed
    committed=$(git show -s --format=%cI "$2" 2>/dev/null || echo "-")
    printf '%s\t%s\t%s\t%s\t%s\n' \
        "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" "$2" "$3" "$committed" >> "$JOURNAL"
}

last_good() {        # last_good <env>  → 最後に ok で終わったバージョン
    [ -f "$JOURNAL" ] || return 0
    awk -F'\t' -v e="$1" '$2==e && $4=="ok" {v=$3} END {if (v) print v}' "$JOURNAL"
}

# ── --report: サイクルタイム ────────────────────────────────────────────────
#
# 本が唯一のグローバル指標として挙げるのがサイクルタイム — 「コミットがユーザーに届くまで」。
# そこでジャーナルにコミット時刻を一緒に書いておき、ここで引く。測らないものは改善され
# ない。デプロイ回数ではなく**間隔**を見るのが要点だ。
to_epoch() {   # to_epoch <ISO8601>  → 秒。パースできなければ空文字列(GNU/BSD date の両方を試す)。
    date -u -d "$1" +%s 2>/dev/null || date -u -j -f '%Y-%m-%dT%H:%M:%SZ' "$1" +%s 2>/dev/null
}

humanize() {   # humanize <秒>
    local s="$1"
    if   [ "$s" -lt 3600 ];  then printf '%d分' $(( s / 60 ))
    elif [ "$s" -lt 86400 ]; then printf '%d時間 %d分' $(( s / 3600 )) $(( (s % 3600) / 60 ))
    else printf '%d日 %d時間' $(( s / 86400 )) $(( (s % 86400) / 3600 ))
    fi
}

if [ "$REPORT" = "1" ]; then
    [ -f "$JOURNAL" ] || die "デプロイ履歴がありません: $JOURNAL
  まだこのスクリプトでデプロイしたことがありません。"
    log "デプロイ履歴  ($JOURNAL)"
    # printf の %-21s は**バイト**を数える。ハングルは表示幅 2 桁で 3 バイトなのでヘッダーだけ
    # 幅がずれる。そのためヘッダーは手で合わせた空白を使う。
    echo "  デプロイ時刻             環境      バージョン           結果      サイクルタイム(コミット→デプロイ)"
    while IFS=$'\t' read -r at env ver result committed; do
        cycle="-"
        if [ "${committed:-}" != "-" ] && [ -n "${committed:-}" ]; then
            c=$(to_epoch "$committed"); d=$(to_epoch "$at")
            if [ -n "$c" ] && [ -n "$d" ] && [ "$d" -ge "$c" ]; then
                cycle="$(humanize $(( d - c )))"
            fi
        fi
        printf '  %-21s %-9s %-14s %-9s %s\n' "$at" "$env" "$ver" "$result" "$cycle"
    done < "$JOURNAL"
    echo
    echo "  サイクルタイムは本が唯一のグローバル指標に挙げる値です — コミットがユーザーに届くまで。"
    echo "  長ければボトルネックはたいていパイプラインではなく「デプロイを押すまで」にあります。"
    exit 0
fi

# ---------------------------------------------------------------- 環境の確認
# ── 他の ops/28 の実行があれば止まる(docs/93 §0-5 ⑦) ─────────────────────────────
#
# ロックがなく、2026-12-07 に Ctrl+Z で止まった実行(イメージ確認の段階)が 5 日残ったまま二つ目の実行が警告なく起動した — 最初の実行が
# 適用の段階だったら二つの実行が同じクラスターを同時に変えた。Ctrl+Z は終了ではなく trap で捕まえられないので開始時に見る。
# 自分自身はプロセスグループで除く($(…) のサブシェルも同じコマンドライン)。--dry-run · --report は読むだけなので見ない。
# 本当に一緒に回すなら ALLOW_PARALLEL_DEPLOY=1。
if [ "$DRY_RUN" = "0" ]; then
    self_pgid="$(ps -o pgid= -p $$ 2>/dev/null | tr -d ' ')"
    others="$(bash "$ROOT/ops/tools/deploy-running.sh" --exclude-pgid "${self_pgid:-$$}")"
    if [ -n "$others" ]; then
        while read -r o_pid o_pg o_st o_et o_args; do
            [ -n "$o_pid" ] || continue
            if [[ "$o_st" == *T* ]]; then
                err "止まった(Ctrl+Z) ops/28 — PID $o_pid · $(humanize "$o_et") 前に開始: $o_args"
                err "  続けると(fg · kill -CONT)その時の版でデプロイが続きます。終わらせるには(止まったプロセスには TERM が届かない):"
                if [ "$o_pg" = "$o_pid" ]; then err "    kill -KILL -- -$o_pg"
                else err "    pkill -KILL -P $o_pid; kill -KILL $o_pid"; fi
            else
                err "他の ops/28 が実行中 — PID $o_pid · $(humanize "$o_et") 前に開始: $o_args"
            fi
        done <<< "$others"
        if [ "${ALLOW_PARALLEL_DEPLOY:-0}" = "1" ]; then
            warn "ALLOW_PARALLEL_DEPLOY=1 — 他の実行がありますがそのまま進めます"
        else
            die "他の ops/28 の実行があります — 終わるか片付けてから再度(二つの実行が同じクラスターを同時に変えないように)。一緒に回すには ALLOW_PARALLEL_DEPLOY=1"
        fi
    fi
fi

[ -n "$ENVIRONMENT" ] || die "環境を指定してください。例: $0 prod <バージョン>
  使用可能: $(ls k8s-overlays 2>/dev/null | grep -v '\.example$' | tr '\n' ' ')"

OVERLAY="k8s-overlays/$ENVIRONMENT"
[ -f "$OVERLAY/kustomization.yaml" ] || die "オーバーレイがありません: $OVERLAY/kustomization.yaml
  使用可能: $(ls k8s-overlays 2>/dev/null | grep -v '\.example$' | tr '\n' ' ')"

command -v kubectl >/dev/null || die "kubectl が必要です"

# どのクラスタにつながっているかを**先に見せる。**コンテキストを取り違えたまま prod を叩く
# 事故はこの系統で最も多く、最も高くつく。
CONTEXT=$(kubectl config current-context 2>/dev/null || echo "?")
kubectl cluster-info >/dev/null 2>&1 || die "クラスターに届きません (context: $CONTEXT)"

# ---------------------------------------------------------------- 現在のバージョンを読む
#
# クラスタが権威ある出所である。ジャーナルはロールバック対象を覚えておくためのもので、「今何が
# 動いているか」は常にクラスタに尋ねる。

current_tag_of() {   # current_tag_of <deployment>
    local img
    img=$(kubectl -n "$NS" get deploy "$1" \
            -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null) || return 0
    [ -n "$img" ] || return 0
    printf '%s' "${img##*:}"
}

CURRENT_VERSION="$(current_tag_of gateway-server)"
[ -n "$CURRENT_VERSION" ] || CURRENT_VERSION="$(current_tag_of user-service)"

# 今動いているイメージのタグ — 「イメージの短い名前<TAB>タグ」を 1 行ずつ(Deployment のすべてのコンテナ)。
# --config-only がサービスごとに**自分の**タグで固定するのに使う。
running_tags() {
    kubectl -n "$NS" get deploy \
        -o jsonpath='{range .items[*]}{range .spec.template.spec.containers[*]}{.image}{"\n"}{end}{end}' 2>/dev/null \
        | awk -F: 'NF>1 {tag=$NF; name=$0; sub(":" tag "$", "", name); n=split(name, p, "/"); print p[n] "\t" tag}' \
        | sort -u
}
RUNNING_TAGS=""

# --rollback: バージョンをジャーナルから探す。
if [ "$DO_ROLLBACK" = "1" ]; then
    [ -z "$VERSION" ] || die "--rollback とバージョンを同時に指定できません (戻すバージョンは履歴が決めます)"
    VERSION="$(last_good "$ENVIRONMENT")"
    [ -n "$VERSION" ] || die "この環境($ENVIRONMENT)でスモークまで通過したデプロイ履歴がありません: $JOURNAL
  戻すバージョンを直接知っている場合はそのままデプロイしてください:  $0 $ENVIRONMENT <バージョン>"
    if [ "$VERSION" = "$CURRENT_VERSION" ]; then
        # 最後の成功 = 今動いているもの。その前の成功を探す。
        VERSION=$(awk -F'\t' -v e="$ENVIRONMENT" -v cur="$CURRENT_VERSION" \
            '$2==e && $4=="ok" && $3!=cur {v=$3} END {if (v) print v}' "$JOURNAL")
        [ -n "$VERSION" ] || die "今動いている $CURRENT_VERSION 以外に成功したデプロイ履歴がありません"
    fi
    warn "ロールバック対象: $VERSION (現在 $CURRENT_VERSION)"
fi

# ── latest: 既定ブランチの最新の緑のコミット(4 段階 ②) ─────────────────
# マニフェストはこのチェックアウトから来るので、そのコミットでなければならない — このスクリプトは自分で switch しない(実行中のスクリプトファイルが
# 変わる)。合わなければコマンドを示して止まる。
resolve_latest() {
    local sha head
    sha="$("$ROOT/ops/tools/latest-green.sh")" || die "最新のグリーンコミットが見つからなかった(上の latest-green メッセージ) — バージョンを直接指定してください"
    head="$(git -C "$ROOT" rev-parse --short=12 HEAD 2>/dev/null || true)"
    if [ "$head" != "$sha" ]; then
        die "最新のグリーンコミットは $sha なのにこのチェックアウトは ${head:-?} だ — マニフェストもそのコミットでなければならない:
  git fetch origin && git switch --detach $sha && $0 $ENVIRONMENT $sha"
    fi
    printf '%s' "$sha"
}

if [ "$VERSION" = "latest" ]; then
    [ "$DO_ROLLBACK" = "0" ] && [ "$CONFIG_ONLY" = "0" ] || die "latest は --rollback · --config-only と一緒に使えません"
    VERSION="$(resolve_latest)" || exit 1   # die は $(…) の中ではそのサブシェルだけを終わらせる
    info "latest → $VERSION (デフォルトブランチの最新のグリーンコミット · このチェックアウトと同じ)"
fi

# --config-only: バージョンは**クラスタが決める。**人がタグを書くことがあってはならない —
# その一行をオーバーレイから読んでくる瞬間、古いタグに戻す事故が起きる。
if [ "$CONFIG_ONLY" = "1" ]; then
    [ "$DO_ROLLBACK" = "0" ] || die "--config-only と --rollback は一緒に使えません"
    [ -z "$VERSION" ] || die "--config-only にはバージョンを指定しません (今動いているものをそのまま維持します)"
    VERSION="$CURRENT_VERSION"
    [ -n "$VERSION" ] || die "クラスターから現在のバージョンを読めませんでした — 初回デプロイならバージョンを指定してデプロイしてください"
    # 🐛 以前は**ゲートウェイのタグ一つ**で全サービスを固定していた。ops/31·33 でいくつかのサービスだけを新しいタグに上げておいた状態(よくある)
    #    で呼ぶと、それらのサービスがゲートウェイの古いタグに**戻ってしまった** — このオプションが防ごうとしたまさにその事故だ。今はサービスごとに
    #    今動いている自分のタグで固定する(write_overlay)。$VERSION はクラスタにまだないサービスにだけ使われる。
    RUNNING_TAGS="$(running_tags)"
    [ -n "$RUNNING_TAGS" ] || die "クラスターから今動いているイメージを読めませんでした"
    if [ "$(printf '%s\n' "$RUNNING_TAGS" | cut -f2 | sort -u | wc -l | tr -d ' ')" -gt 1 ]; then
        info "設定だけ反映 — サービスごとにタグが違う(ops/31·33 で一部だけ上げた状態)。それぞれ今動いているタグに固定する:"
        printf '%s\n' "$RUNNING_TAGS" | sed 's/^/      /; s/\t/ @ /'
    else
        info "設定だけ反映 — イメージは現在のバージョン($VERSION)に固定します"
    fi
fi

[ -n "$VERSION" ] || die "バージョンを指定してください。パイプラインが付けたコミット SHA 12 文字です。
  例: $0 $ENVIRONMENT $(git rev-parse --short=12 HEAD 2>/dev/null || echo a1b2c3d4e5f6)
  または直前の成功バージョンへ: $0 $ENVIRONMENT --rollback"

# ---------------------------------------------------------------- イメージ一覧の解決
#
# サービス一覧をスクリプトに埋め込まない。オーバーレイをレンダリングして**そこに実際にある**
# イメージを読む。サービスが追加·削除されてもこのスクリプトを直す必要がなく、何より
# 「オーバーレイにはあるのにデプロイスクリプトは知らないサービス」が生まれない。

log "オーバーレイ解釈  ($OVERLAY)"

# kubectl 内蔵の kustomize を先に使い、なければ単体の kustomize に落ちる。
# (kubectl 内蔵版が古くて最新の文法で詰まる環境がある。)
render() {   # render <オーバーレイのパス>
    # 成功した出力だけを出す。すぐにパイプで流すと、kubectl が半分ほど出して死んだとき
    # その半分がフォールバックの出力と混ざる。
    local out
    if out=$(kubectl kustomize "$1" 2>/dev/null); then printf '%s\n' "$out"; return 0; fi
    if command -v kustomize >/dev/null 2>&1; then kustomize build "$1"; return $?; fi
    kubectl kustomize "$1"      # 失敗メッセージを見せるためにもう一度
}

RENDERED="$(render "$OVERLAY" 2>&1)" \
    || {
        # 最も多い失敗: 同じキーを二度書いた YAML(例 — PORTONE_ENABLED: "true" を既存の
        # "false" 行を消さずに下に足した)。kustomize はファイル名なしで行番号だけを
        # 言うので、どのファイルかをここで探してやる。
        if grep -q 'already defined' <<<"$RENDERED"; then
            key=$(printf '%s' "$RENDERED" | sed -n 's/.*mapping key "\([^"]*\)" already defined.*/\1/p' | head -1)
            echo "  ↳ 同じキー('$key')が一つのファイルに二度ある。値を変えるべきで、行を足してはいけない:" >&2
            grep -rn --include='*.yaml' --include='*.yml' "^\s*$key:" k8s "$OVERLAY" 2>/dev/null \
                | sed 's/^/      /' >&2
            echo "  ↳ ローカル値は $OVERLAY/patch-local-endpoints.yaml の data に置けばベースを上書きする(docs/49 §6)。" >&2
        fi
        die "kustomize build 失敗:
$RENDERED"
    }

# このリポジトリが作るイメージだけが対象である(cloudflared·postgres などのサードパーティには触れない)。
#
# ⚠️ `- image:` の形も捕まえなければならない。コンテナマップの最初のキーが image だと YAML の直列化が
#    `      - image: ...` で出てくる。最初は `^\s+image:` だけを見ていたら **frontend 一つが
#    黙って抜けた** — 12 個のはずの一覧が 11 個で、そのままにしていたらフロントエンドだけが古い
#    バージョンのまま残り、「デプロイしたのに画面がそのまま」になっていただろう。
IMAGES=$(printf '%s\n' "$RENDERED" \
    | grep -E '^[[:space:]]*-?[[:space:]]*image:[[:space:]]' \
    | sed -E 's/^[[:space:]]*-?[[:space:]]*image:[[:space:]]*//' | tr -d '"' \
    | grep -E '(^|/)ecommerce-msa/' | sort -u)

[ -n "$IMAGES" ] || die "オーバーレイから ecommerce-msa イメージが見つかりませんでした。
  $OVERLAY の images: 項目がまだ REPLACE_ME_OWNER のままかもしれません。"

# タグを外して名前だけを残す。これらの名前がタグ注入の対象である。
IMAGE_NAMES=$(printf '%s\n' "$IMAGES" | sed 's/:[^:/]*$//' | sort -u)
info "$(printf '%s\n' "$IMAGE_NAMES" | wc -l | tr -d ' ') 個のイメージ"
info "現在のデプロイバージョン: ${CURRENT_VERSION:-(なし — 初回デプロイ)}"
info "デプロイするバージョン   : $VERSION"

# ── 戻せないマイグレーション(ROLLBACK-UNSAFE, B-54)がこの範囲にあるか ─────────────────────
#
# 🐛 2026-09-26: 85 コミットを一度に上げたところ user-service·chat が起動に失敗し、スクリプトは**自動で戻した**。ところがその間に
#    order(V16·V18)·pay(V6)·chat(V5)のマイグレーションはすでに成功してカラム·テーブルを消していた — 古いイメージはそのスキーマで Hibernate
#    validate により起動できず("missing table orders.customer")、戻しが障害を**大きくした。**イメージは戻してもスキーマは戻ら
#    ない。こういう範囲では失敗したら**前に向かって直す**必要がある — 自動の戻しを切り、手動の --rollback も止める。
unsafe_migrations() {   # $1=from $2=to — その間に入った ROLLBACK-UNSAFE マイグレーションファイル。コミットが分からなければ "?"
    git rev-parse -q --verify "$1^{commit}" >/dev/null 2>&1 && git rev-parse -q --verify "$2^{commit}" >/dev/null 2>&1 \
        || { echo "?"; return; }
    local lo="$1" hi="$2" f
    # 戻し(新 → 旧)も同じ範囲である — 旧い方が祖先になるように合わせる。
    git merge-base --is-ancestor "$hi" "$lo" 2>/dev/null && { lo="$2"; hi="$1"; }
    git diff --name-only --diff-filter=A "$lo" "$hi" -- '*/src/main/resources/db/migration/*.sql' 2>/dev/null \
        | while read -r f; do git show "$hi:$f" 2>/dev/null | grep -q "ROLLBACK-UNSAFE" && echo "$f"; done
}
UNSAFE=""
if [ -n "$CURRENT_VERSION" ] && [ "$CURRENT_VERSION" != "$VERSION" ]; then
    UNSAFE="$(unsafe_migrations "$CURRENT_VERSION" "$VERSION")"
    if [ "$UNSAFE" = "?" ]; then
        warn "二つのバージョンのどちらかがこのリポジトリに見つからず、戻せないマイグレーションを確認できませんでした(git fetch?)。"
        UNSAFE=""
    elif [ -n "$UNSAFE" ]; then
        warn "戻せないマイグレーション(ROLLBACK-UNSAFE)がこの範囲にあります — 失敗しても**自動復帰しません**:"
        printf '%s\n' "$UNSAFE" | sed 's/^/        /' >&2
        warn "  失敗したら前に進んで直します(直したイメージを再デプロイ)。複数段階に分けてデプロイするよう作った移行があればその順序を守ります。"
        if [ "$DO_ROLLBACK" = "1" ] && [ "${FORCE_UNSAFE_ROLLBACK:-0}" != "1" ]; then
            die "--rollback はこの範囲を越えて戻します — 古いイメージが今のスキーマで起動できないかもしれません。
  各ファイルの ROLLBACK-UNSAFE の説明どおりにスキーマを先に戻した後なら: FORCE_UNSAFE_ROLLBACK=1 $0 $ENVIRONMENT --rollback"
        fi
    fi
fi
info "クラスター      : $CONTEXT / ns=$NS"

# ---------------------------------------------------------------- 成果物が実際にあるか
#
# クラスタに触れる**前に**確認する。存在しないタグで apply するとポッドが ImagePullBackOff
# で止まり、そのときはすでに古いポッドが終了し始めた後だ — つまり障害が起きてから初めて分かる。

verify_images() {
    local prober="" missing=0 name
    # クラスタ内の HTTP レジストリ — イメージ名からレジストリ部分を外し、その API に問い合わせる。指定されればこれだけを使う:
    # ノードが実際に取得する先と同じリポジトリを見る方法はこれしかない(docker があってもその名前を解決できない)。
    if [ -n "${REGISTRY_API:-}" ]; then
        prober=registry-api
        # まずその API があるか — 届かないとタグごとに「なし」が 14 行出て、「ビルドされていない」と読まれる。
        # 🐛 2026-11-21 実習: レジストリは別の VM なのに REGISTRY_API=http://127.0.0.1:5000(ホスト — 何もない)で
        #    デプロイし、「イメージ 14 個が見つかりません」だけが出た。届かない · レジストリではない · タグがない、を分けて言う。
        local api="${REGISTRY_API%/}/v2/" code
        code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$api" 2>/dev/null || true)"
        case "$code" in
            200|401) ;;   # 401 — 認証を求めるレジストリ。API はある(タグの確認で改めて分かる)
            ""|000)
                die "レジストリに届きませんでした: $api (REGISTRY_API) — イメージがないという意味ではありません
  · レジストリが別 VM ならその IP で:  REGISTRY_API=http://<その IP>:5000
  · ホストのレジストリなら:  docker ps --filter name=registry
  · ノードが取得する場所と同じでなければならない:  ssh <ノード> sudo cat /etc/rancher/k3s/registries.yaml" ;;
            *)
                die "REGISTRY_API がレジストリ API ではありません: $api → HTTP $code — registry:2 は /v2/ に 200 を返す" ;;
        esac
    elif command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
        prober=docker
    elif command -v skopeo >/dev/null 2>&1; then
        prober=skopeo
    elif command -v crane >/dev/null 2>&1; then
        prober=crane
    else
        warn "docker·skopeo·crane のどれもないのでイメージの存在確認を飛ばします。"
        warn "  タグが誤っていれば ImagePullBackOff で**デプロイ中に**表れます。"
        return 0
    fi

    log "レジストリに $VERSION があるか確認 ($prober)"
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        case "$prober" in
            docker) docker manifest inspect "$name:$VERSION" >/dev/null 2>&1 ;;
            skopeo) skopeo inspect "docker://$name:$VERSION" >/dev/null 2>&1 ;;
            crane)  crane manifest "$name:$VERSION" >/dev/null 2>&1 ;;
            # マニフェストの HEAD — 一覧(index)·単一のどちらも受け取る。200 ならそのタグがある。
            registry-api) curl -fsS -o /dev/null -I \
                    -H 'Accept: application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json' \
                    "${REGISTRY_API%/}/v2/${name#*/}/manifests/$VERSION" 2>/dev/null ;;
        esac
        if [ $? -eq 0 ]; then
            info "${name##*/}"
        else
            err "${name##*/}:$VERSION なし"
            missing=$((missing+1))
        fi
    done <<EOF
$IMAGE_NAMES
EOF

    if [ "$missing" -gt 0 ]; then
        die "イメージ $missing 個がレジストリに見つかりませんでした。

  · パイプラインがまだ終わっていないかもしれません — リリース候補の昇格まで待ってください
  · 非公開パッケージならログインが必要です:
        echo \"\$GHCR_PAT\" | docker login ghcr.io -u <USER> --password-stdin
  · バージョンを手で作るなら:  ./ops/19-build-images.sh --registry <レジストリ> --tag $VERSION --push
  · クラスター内レジストリ(REGISTRY_API)ならそのレジストリにこのタグを上げたか確認してください"
    fi
}

# ---------------------------------------------------------------- 一時オーバーレイの生成
#
# コミットされたオーバーレイには触れない。このディレクトリは .gitignore されていて毎回新しく書く。

WORK="$ROOT/.deploy/$ENVIRONMENT"

write_overlay() {   # write_overlay <ディレクトリ> <バージョン> [ゲートウェイ固定バージョン]
    local dir="$1" ver="$2" gw_pin="${3:-}" name short pins
    rm -rf "$dir"; mkdir -p "$dir"
    pins="$(hpa_replica_pins)"
    [ -z "$pins" ] || info "HPA 実験中 — HPA 対象の replicas を今の値に固定: $(printf '%s' "$pins" | tr '\n' ',')"
    {
        echo "# ops/28-deploy.sh が生成したファイルです。直接直さないでください — デプロイのたびに上書きします。"
        echo "apiVersion: kustomize.config.k8s.io/v1beta1"
        echo "kind: Kustomization"
        echo "resources:"
        # $dir は常に <リポジトリ>/.deploy/<環境> なので、二つ上がリポジトリのルートである。
        echo "  - ../../$OVERLAY"
        echo "images:"
        while IFS= read -r name; do
            [ -n "$name" ] || continue
            short="${name##*/}"
            echo "  - name: $name"
            local running=""
            [ -z "$RUNNING_TAGS" ] || running=$(printf '%s\n' "$RUNNING_TAGS" | awk -F'\t' -v n="$short" '$1==n {print $2; exit}')
            if [ -n "$gw_pin" ] && [ "$short" = "gateway-server" ]; then
                echo "    newTag: \"$gw_pin\""
            elif [ -n "$running" ]; then
                echo "    newTag: \"$running\""      # --config-only — 今動いているそのタグのまま
            else
                echo "    newTag: \"$ver\""
            fi
        done <<EOF
$IMAGE_NAMES
EOF
        if [ -n "$pins" ]; then
            echo "replicas:"
            printf '%s\n' "$pins" | while read -r name count; do
                echo "  - name: $name"
                echo "    count: $count"
            done
        fi
    } > "$dir/kustomization.yaml"
}

# ---------------------------------------------------------------- HPA 実験(ops/68)中の replicas
#
# 本番(local)はオーバーレイが replicas を書く(ほとんど 1)。HPA が増やしている間にそのまま適用すると、デプロイのたびに 1 に減ってから 15 秒後に
# HPA が戻す — 増えたポッドがデプロイのたびに消されてまた立ち上がる(JVM 起動 · キャッシュの温め)。prod オーバーレイのように replicas を消すと
# kubectl apply が前回の適用記録と比べてそのフィールドを**消し**、既定値 1 になる(最初のデプロイ一回) — だから消さずに
# 今の値で固定する。対象は HPA が指す Deployment だけで、prod には触れない(すでに replicas がない — B-111)。
# 有効にする条件: ops/68 の目印(ConfigMap hpa-trial)または APPLY_HPA=1。出力は「名前 数」の行(試験 HpaTrialScriptTest)。
hpa_trial_on() { kubectl -n "$NS" get configmap hpa-trial >/dev/null 2>&1; }

hpa_replica_pins() {
    [ "$ENVIRONMENT" = "prod" ] && return 0
    [ "${APPLY_HPA:-auto}" = "1" ] || { [ "${APPLY_HPA:-auto}" = "auto" ] && hpa_trial_on; } || return 0
    local kind name cur
    kubectl -n "$NS" get hpa -o jsonpath='{range .items[*]}{.spec.scaleTargetRef.kind}{" "}{.spec.scaleTargetRef.name}{"\n"}{end}' 2>/dev/null \
        | while read -r kind name; do
            [ "$kind" = "Deployment" ] && [ -n "$name" ] || continue
            cur=$(kubectl -n "$NS" get deploy "$name" -o jsonpath='{.spec.replicas}' 2>/dev/null) || continue
            [[ "$cur" =~ ^[0-9]+$ ]] || continue
            echo "$name $cur"
        done
    return 0
}

# ---------------------------------------------------------------- ロールアウト待ち

# ⚠️ `kubectl apply -k` は Deployment を**一斉に**変える。だからロールアウトは同時に
#    進み、この関数が順に待っても全体の時間は合計ではなく**最も遅い一つ**が
#    決める。下の表の秒は「この段階が始まってから何秒で終わったか」である — それぞれがどれだけ
#    かかったかではない。後尾が誰かを見るのが目的である。
#
# そしてポッドが**スケジュールされずにいるか**を一緒に見る。このクラスタは単一ノードなのに
# アプリの Deployment に strategy がないので既定値(replicas 1 → maxSurge 1)がかかる。つまり
# ロールアウト中はサービスごとにポッドが二つで、13 個なら要求リソースが瞬間的に 2 倍になる。
# ノードがそれを受けられなければ surge ポッドが Pending で列をなし、ロールアウトが**直列化される** —
# 失敗せずにただ遅くなるだけなので、ログを見ただけでは永遠に分からない。
# 最も新しいポッドの起動エラーを見せる — ロールアウト失敗の直後、自動の戻しでそのポッドが消える前に。
# ログ全体ではなく失敗を語る行だけ: Spring の APPLICATION FAILED TO START ブロック、
# 例外の Caused by、ERROR。DEBUG の洪水(LOG_LEVEL_SQL=debug など)の中でも原因が見えるように。
#
# 🐛 以前: 「最も新しいポッド」を選んでいた — イメージ取得中の Pending ポッドが最も新しいとログがなく何も
#    出ず、自動の戻しが CrashLoop ポッドを消して手でも見られなかった(2026-10-17 デモ、saga-projection
#    再起動 6 回 · Pending 3 個)。OOMKilled はログに原因がなく、grep では永遠に見えなかった。
#    今は再起動が最も多いポッド(同じなら最も新しいもの)を選び、ノード · 直前の終了理由を出し、
#    describe · ログ · イベントをファイルに残す(FAILED_POD_DIR、既定 ~/.ecommerce-msa/failed-pods — 700)。
show_startup_error() {   # show_startup_error <deployment>
    local d="$1" pod info node reason code image dir logs
    # コンテナがまだない(Pending)ポッドは再起動の欄が空で名前一つだけが出る → 0 と数える
    pod=$(kubectl -n "$NS" get pods -l "app=$d" --sort-by=.metadata.creationTimestamp \
        -o jsonpath='{range .items[*]}{.status.containerStatuses[0].restartCount}{" "}{.metadata.name}{"\n"}{end}' 2>/dev/null \
        | awk 'NF == 1 { r = 0; n = $1 } NF >= 2 { r = $1 + 0; n = $2 } NF && r >= best { best = r; name = n } END { print name }')
    [ -n "$pod" ] || return 0
    printf '      ── %s の起動エラー (Pod %s) ──\n' "$d" "$pod"
    info=$(kubectl -n "$NS" get pod "$pod" \
        -o jsonpath='{.spec.nodeName}{"|"}{.status.containerStatuses[0].lastState.terminated.reason}{"|"}{.status.containerStatuses[0].lastState.terminated.exitCode}{"|"}{.spec.containers[0].image}' 2>/dev/null)
    IFS='|' read -r node reason code image <<<"$info"
    printf '      ノード %s · 直前の終了 %s%s\n' "${node:-?}" "${reason:-なし}" "${code:+ (exit $code)}"
    [ "$reason" = "OOMKilled" ] && printf '      → メモリ上限超過 — ログには原因がありません(resources.limits.memory と JVM ヒープを見てください)\n'

    dir="${FAILED_POD_DIR:-$HOME/.ecommerce-msa/failed-pods}/$(date +%Y%m%d-%H%M%S)-$pod"
    if (umask 077 && mkdir -p "$dir") 2>/dev/null; then
        kubectl -n "$NS" describe pod "$pod" > "$dir/describe.txt" 2>&1
        kubectl -n "$NS" logs "$pod" --tail=2000 > "$dir/current.log" 2>&1
        kubectl -n "$NS" logs "$pod" --tail=2000 --previous > "$dir/previous.log" 2>&1
        kubectl -n "$NS" get events --field-selector "involvedObject.name=$pod" \
            --sort-by=.lastTimestamp > "$dir/events.txt" 2>&1
    else
        dir=""
    fi
    if [ -n "$dir" ]; then
        logs=$(cat "$dir/current.log" "$dir/previous.log")
    else
        logs=$({ kubectl -n "$NS" logs "$pod" --tail=400; kubectl -n "$NS" logs "$pod" --tail=400 --previous; } 2>/dev/null)
    fi
    # JVM が Spring より前に死ぬと "Error: …" 一行だけである — ERROR · Caused by では引っかからない
    printf '%s\n' "$logs" \
      | grep -E "APPLICATION FAILED TO START|Caused by:|\bERROR\b|Description:|Action:|^Error: |jarfile|no main manifest" \
      | grep -vE "DEBUG|^\s*$" | tail -12 | sed 's/^/      /'
    # 🐛 2026-10-18 デモ: saga-projection が "Invalid or corrupt jarfile" で死んだが、レジストリのイメージの jar は無事だった
    #    (ハッシュがビルド結果と同じで、ノードのダイジェストもレジストリと同じだった) — そのノードが展開しておいたコピーだけが壊れていた。
    #    同じタグなので kubelet は取得し直さない(IfNotPresent) — そのノードで消す必要がある。
    if grep -qE "Invalid or corrupt jarfile|Unable to access jarfile|no main manifest attribute" <<<"$logs"; then
        printf '      → jar を開けませんでした。レジストリのイメージが無事でもノード %s のコピーだけ壊れているかもしれません:\n' "${node:-?}"
        printf '          確認(ビルド VM):  docker run --rm --entrypoint sha256sum <レジストリ>/%s /app/app.jar  ↔ build/libs の jar\n' "${image#*/}"
        printf '          ノード %s で:  sudo k3s crictl ps -a -q --name %s | xargs -r sudo k3s crictl rm; sudo k3s crictl rmi %s\n' \
            "${node:-?}" "$d" "${image:-<イメージ>}"
        printf '          その後:  kubectl -n %s delete pod %s   (新しい Pod がイメージを再取得する)\n' "$NS" "$pod"
    fi
    if [ -n "$dir" ]; then
        printf '      保存:  %s/{describe.txt,previous.log,current.log,events.txt} — 自動復帰で Pod が消えても残る\n' "$dir"
    else
        printf '      全体:  kubectl -n %s logs %s --previous | grep -B2 -A12 "APPLICATION FAILED"\n' "$NS" "$pod"
    fi
    printf '      (復帰後の `kubectl logs deploy/%s` は**古い Pod** なのでこのエラーは見えません)\n' "$d"
}

wait_rollouts() {   # wait_rollouts <deployment...>
    local d rc=0
    local phase_start pending_log sampler
    phase_start=$(date +%s)
    pending_log="$(mktemp)"

    # 待つ間に Pending ポッドを標本として集める。バックグラウンドで回す理由: 前の
    # deployment を待つ間に後ろのものが Pending でも気づかなければならないからだ。
    (
        while :; do
            kubectl -n "$NS" get pods --field-selector=status.phase=Pending \
                -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null \
                >> "$pending_log"
            sleep 10
        done
    ) & sampler=$!
    # shellcheck disable=SC2064
    trap "kill $sampler 2>/dev/null" RETURN

    local timings=""
    for d in "$@"; do
        kubectl -n "$NS" get deploy "$d" >/dev/null 2>&1 || continue
        if kubectl -n "$NS" rollout status "deploy/$d" --timeout="$ROLLOUT_TIMEOUT" >/dev/null 2>&1; then
            timings="${timings}$(( $(date +%s) - phase_start ))|$d
"
            info "$d ロールアウト完了 ($(( $(date +%s) - phase_start ))s)"
        else
            err "$d ロールアウト失敗/タイムアウト"
            # なぜ起動できなかったかをここですぐ見せる。これを出さないと運用者が
            # describe/logs を手で探し回ることになる。
            kubectl -n "$NS" get pods -l "app=$d" \
                -o custom-columns=POD:.metadata.name,READY:.status.containerStatuses[0].ready,REASON:.status.containerStatuses[0].state.waiting.reason,RESTARTS:.status.containerStatuses[0].restartCount \
                2>/dev/null | sed 's/^/      /'
            # 🐛 起動失敗の原因は**新しいポッド**のログにある。ところが自動の戻しの後に
            #    `kubectl logs deploy/<名前>` を打つと古いポッド(無事な方)のログが出る —
            #    運用者はスケジューラーが回る DEBUG 行だけをしばらく眺めて「ログに何もない」と
            #    言う(実際に経験した: order-service が Stripe ビーンの不在で起動に失敗したのに古い
            #    ポッドのアウトボックスポーリングのログだけが見えた)。だからここで、戻す前に、最も新しい
            #    ポッドの起動エラーを抜き出しておく。再起動中なら --previous が直前の試行である。
            show_startup_error "$d"
            rc=1
        fi
    done

    kill $sampler 2>/dev/null

    # 後尾から見る — この段階の長さを決めたのはそれである。
    if [ -n "$timings" ]; then
        printf '\n  この段階で遅く終わった順 (段階開始基準の秒):\n'
        printf '%s' "$timings" | sort -rn | head -5 | while IFS='|' read -r secs name; do
            printf '    %5ss  %s\n' "$secs" "$name"
        done
    fi

    # Pending が観測されたなら、それが遅い理由である。単一ノード + maxSurge の組み合わせを疑うこと。
    local pending
    pending=$(sort -u "$pending_log" 2>/dev/null | grep -c . || true)
    if [ "${pending:-0}" -gt 0 ]; then
        printf '\n  ⚠️ 待機中に Pending だった Pod %s 個 — スケジュールされずロールアウトが直列化されました:\n' "$pending"
        sort -u "$pending_log" | sed 's/^/      /' | head -10
        printf '      原因確認:  kubectl -n %s describe pod <名前> | tail -15\n' "$NS"
        printf '      単一ノードなら strategy に maxSurge: 0 / maxUnavailable: 1 を検討してください\n'
        printf '      (サービスごとに Pod が二つになりません。代わりにそのサービスは再起動の間切れます。)\n'
    fi
    rm -f "$pending_log"
    return $rc
}

# 待つ対象は**こちらがバージョンを変える Deployment だけである。**
#
# オーバーレイにはこちらのものではない Deployment もある(cloudflared)。それまで待つと、
# もともと具合の悪かった cloudflared のせいで無事なデプロイが失敗と判定され、何の役にも立たない
# ロールバックが回る。デプロイの成否はデプロイしたものだけで判定しなければならない。
OUR_NAMES=$(printf '%s\n' "$IMAGE_NAMES" | sed 's|.*/||' | sort -u)
ALL_DEPLOYS=$(printf '%s\n' "$RENDERED" \
    | awk '/^kind: Deployment$/{d=1} d && /^  name: /{print $2; d=0}' | sort -u)
MANAGED_DEPLOYS=$(comm -12 <(printf '%s\n' "$ALL_DEPLOYS") <(printf '%s\n' "$OUR_NAMES"))
OTHER_DEPLOYS=$(printf '%s\n' "$MANAGED_DEPLOYS" | grep -vx -e user-service -e gateway-server || true)

# ---------------------------------------------------------------- リビジョン注釈
#
# `kubectl rollout history` は ReplicaSet の `kubernetes.io/change-cause` を読む。
# 誰も書かなければすべて `<none>` で、「リビジョン 37 はどのコミットか」を知るには
# ReplicaSet を全部取り出してイメージタグを目で照合しなければならない。実際にそうなった —
# リビジョン 38 個がすべて `<none>` で、何がデプロイされているかを確かめるだけでしばらくかかった。
#
# Deployment の **metadata 注釈**を付けると、コントローラーが同期時にその時点の ReplicaSet に
# コピーする。消えた `kubectl --record` がしていたことがまさにこれである。注釈を付ける行為
# 自体が同期を起こすので、apply 直後に付けても新しい ReplicaSet に載る。
#
# ⚠️ ポッドテンプレート(spec.template)には**決して**入れない。そこに入れると注釈一行が
#    テンプレートハッシュを変え、内容がまったく同じでもデプロイのたびに新しいロールアウトが回る。
stamp_change_cause() {   # stamp_change_cause <バージョン> <deployment...>
    local ver="$1"; shift
    local cause d
    cause="ops/28-deploy.sh $ENVIRONMENT $ver @ $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    for d in "$@"; do
        kubectl -n "$NS" get deploy "$d" >/dev/null 2>&1 || continue
        # 失敗してもデプロイは止めない — 記録がないほうがデプロイできないよりましである。
        kubectl -n "$NS" annotate deploy "$d" \
            "kubernetes.io/change-cause=$cause" --overwrite >/dev/null 2>&1 || true
    done
}

# ---------------------------------------------------------------- スモークゲート
#
# デプロイは「ポッドが Running」ではなく「リクエストが正常に応答する」で終わる。このプロジェクトは
# ポッドがすべて Running なのにサイトが 522 を返す状態を実際に経験した(docs/33 §2)。

SMOKE_PF_PID=""
SMOKE_MGMT_PF_PID=""
cleanup_pf() {
    [ -n "$SMOKE_PF_PID" ] && kill "$SMOKE_PF_PID" 2>/dev/null; SMOKE_PF_PID=""
    [ -n "$SMOKE_MGMT_PF_PID" ] && kill "$SMOKE_MGMT_PF_PID" 2>/dev/null; SMOKE_MGMT_PF_PID=""
}
trap cleanup_pf EXIT

# ⚠️ 結果を echo で返さず、グローバルの SMOKE_TARGET に入れる。
#    $(...) で呼ぶと port-forward が**サブシェルで**立ち上がり、その PID を親が知ることができない。
#    するとスクリプトが終わっても port-forward が残る — trap が殺す対象を見つけられない。
SMOKE_TARGET=""
# スモークに渡す追加設定。resolve_gateway が対象に合わせて決める。
SMOKE_INSECURE=""
SMOKE_SKIP_DIRECT=""
resolve_gateway() {
    if [ -n "${GATEWAY:-}" ]; then SMOKE_TARGET="$GATEWAY"; return 0; fi

    # Ingress のホストを使う。なければ(ホスト未指定の Ingress がこのリポジトリの既定値である —
    # k8s/60-ingress.yaml を参照) port-forward でゲートウェイに直接つなぐ。
    # 対象が見つからなかったからといってゲートを黙って飛ばしはしない。
    local host
    host=$(printf '%s\n' "$RENDERED" | awk '/^kind: Ingress$/{i=1} i && /^ *- host: /{print $3; exit}')
    if [ -n "$host" ]; then SMOKE_TARGET="https://$host"; return 0; fi

    kubectl -n "$NS" port-forward svc/gateway-server 18000:8000 >/dev/null 2>&1 &
    SMOKE_PF_PID=$!
    # ポートが開くまで最大 10 秒。固定の sleep より速く、開かなければ確実に分かる。
    local i
    for i in $(seq 1 20); do
        if (exec 3<>/dev/tcp/127.0.0.1/18000) 2>/dev/null; then exec 3<&- 3>&-; break; fi
        sleep 0.5
    done

    # ⚠️ **https である。**ゲートウェイは自分で TLS を終端する(profile local の server.ssl、
    #    ポート 8000)。以前はここが `http://` で、そのためスモークのすべてのリクエストが Tomcat で
    #    400 "This combination of host and port requires TLS" で弾かれた。つまり**スモークゲートは
    #    構造的に通過できなかった** — 何をデプロイしても失敗と判定されて自動で戻った。
    #    ジャーナルに ok が一行もなかった理由である。(docs/39 §7.7)
    SMOKE_TARGET="https://localhost:18000"
    # ゲートウェイの証明書は ops/07 が作った自己署名である。この区間はローカルのポートフォワードで
    # 中間者が入り込む余地がないので検証を切る。
    SMOKE_INSECURE=1
    # ⚠️ 個別サービスの直接点検を切る。ops/06 は $GATEWAY が localhost なら「ローカル実行」と
    #    みなして localhost:8080 などを直接叩くが、ここで localhost なのはポートフォワードのためで、
    #    サービスのポートはクラスタの外に出ない。そのままにすると偽の失敗が 7 件出て
    #    (最後のコード 000)本当の問題がその間に埋もれる。k8s のプローブがすでに同じことをしている。
    SMOKE_SKIP_DIRECT=1
}

# ゲートウェイの health は管理ポート(9180)にある — アプリポート(8000)には /actuator がない(B-119, docs/57 §25)。Service は管理ポートを
# 出さないので Deployment に port-forward する。古いバージョン(管理ポートなし — 戻しの後)なら開かないので、以前のようにアプリポートの
# /actuator/health を見る(SMOKE_GATEWAY_HEALTH を空にしておく)。
SMOKE_GATEWAY_HEALTH=""
resolve_gateway_health() {
    SMOKE_GATEWAY_HEALTH=""
    [ -n "${GATEWAY_HEALTH:-}" ] && { SMOKE_GATEWAY_HEALTH="$GATEWAY_HEALTH"; return 0; }
    kubectl -n "$NS" get deploy gateway-server -o jsonpath='{.spec.template.spec.containers[0].ports[*].name}' 2>/dev/null \
        | grep -qw management || return 0
    kubectl -n "$NS" port-forward deploy/gateway-server 19180:9180 >/dev/null 2>&1 &
    SMOKE_MGMT_PF_PID=$!
    local i
    for i in $(seq 1 20); do
        if (exec 3<>/dev/tcp/127.0.0.1/19180) 2>/dev/null; then exec 3<&- 3>&-; SMOKE_GATEWAY_HEALTH="https://localhost:19180/actuator/health"; return 0; fi
        sleep 0.5
    done
    warn "ゲートウェイの管理ポート(9180) port-forward が開かなかった — アプリポートの /actuator/health で見る"
}

run_smoke() {
    if [ "${NO_SMOKE:-0}" = "1" ]; then
        warn "NO_SMOKE=1 — スモークゲートを飛ばします。**検証されていないデプロイ**です。"
        return 0
    fi
    resolve_gateway
    resolve_gateway_health
    log "スモークテスト  ($SMOKE_TARGET${SMOKE_GATEWAY_HEALTH:+ · health $SMOKE_GATEWAY_HEALTH})"
    # SKIP_DIRECT は空値なら ops/06 が自分で判断する — その自動判断を上書きしなければならない
    # 場合(ポートフォワード)にだけ値が入っている。
    GATEWAY="$SMOKE_TARGET" \
        GATEWAY_HEALTH="$SMOKE_GATEWAY_HEALTH" \
        INSECURE="${SMOKE_INSECURE:-${INSECURE:-0}}" \
        SKIP_DIRECT="${SMOKE_SKIP_DIRECT:-${SKIP_DIRECT:-}}" \
        ./ops/06-smoke-test.sh
    local rc=$?
    cleanup_pf
    return $rc
}

# ---------------------------------------------------------------- デプロイ本体
#
# ⚠️ user-service を gateway-server より先に上げる。
#    ゲートウェイは uid クレームのないトークンを拒否するので、ゲートウェイが先に新しいバージョンになると
#    まだ古い user-service が発行したトークンがすべて 401 になる(docs/27)。
#    そこで 1 段階目ではゲートウェイだけを**現在のバージョンに固定**しておき、残りを上げた後、
#    2 段階目でゲートウェイを上げる。最初のデプロイ(現在のバージョンなし)では段階を分けない。

deploy_version() {   # deploy_version <バージョン>
    local ver="$1"

    if [ -n "$CURRENT_VERSION" ] && [ "$CURRENT_VERSION" != "$ver" ]; then
        log "1/2  ゲートウェイを除くサービス → $ver"
        write_overlay "$WORK" "$ver" "$CURRENT_VERSION"
        kubectl apply -k "$WORK" || return 1
        # ゲートウェイはまだ $CURRENT_VERSION に固定されているので、ここでは記録しない —
        # 実際にデプロイされたものと違うバージョンが履歴に残るなら、ないほうがましだ。
        # shellcheck disable=SC2086
        stamp_change_cause "$ver" user-service $OTHER_DEPLOYS
        # shellcheck disable=SC2086
        wait_rollouts user-service $OTHER_DEPLOYS || return 1

        log "2/2  ゲートウェイ → $ver"
        write_overlay "$WORK" "$ver"
        kubectl apply -k "$WORK" || return 1
        stamp_change_cause "$ver" gateway-server
        wait_rollouts gateway-server || return 1
    else
        log "全サービス → $ver"
        write_overlay "$WORK" "$ver"
        kubectl apply -k "$WORK" || return 1
        # shellcheck disable=SC2086
        stamp_change_cause "$ver" user-service $OTHER_DEPLOYS gateway-server
        # shellcheck disable=SC2086
        wait_rollouts user-service $OTHER_DEPLOYS gateway-server || return 1
    fi

    # HPA·PDB はオーバーレイの外にある(k8s-overlays/prod のコメント参照 — kustomize はオーバーレイ
    # ディレクトリ外の単体ファイルを参照できない)。バージョンとは無関係だが、デプロイのたびに一緒に合わせておく。
    #
    # ⚠️ **prod でだけ適用する。**以前は環境に関係なく毎回適用していたが、リポジトリの他の
    #    文書はまったく逆のことを言っていた:
    #      · k8s-overlays/external  「どちらにしても k8s/70-autoscaling.yaml は適用しない」
    #      · ops/23-oci-ampere      「どちらにしても ... 適用しないでください(HPA min=2 → 5,300m)」
    #      · k8s-overlays/local.example 「単一ノードなら HPA を消すこと」
    #
    #    そのため運用者が `kubectl delete hpa --all` で消しても**次のデプロイが復活させた。**
    #    その結果が単一ノードで連鎖的に現れた: サービスごとにポッドが最低 2 個 → デプロイ時に
    #    新しいポッド 2 個が同時に起動 → startupProbe 予算(300 秒)を超える → ロールアウトのタイムアウト →
    #    自動の戻し。「デプロイしたのにそのサービスだけ古いバージョン」の正体だった(実測: gateway-server)。
    #
    #    prod は replicas を Deployment から完全に消して HPA が所有するモデルなので必要である。
    #    単一ノード環境(local·external·oci·dev)では必要もなく、収まりもしない。
    #    それでも有効にしたければ APPLY_HPA=1 で強制する。
    # 2026-11-29: ops/68 の HPA 実験中(ConfigMap hpa-trial)なら local でも合わせる — 実験の途中のデプロイが behavior を古い版のままにしないように。
    if [ "${APPLY_HPA:-auto}" = "1" ] \
            || { [ "${APPLY_HPA:-auto}" = "auto" ] && [ "$ENVIRONMENT" = "prod" ]; } \
            || { [ "${APPLY_HPA:-auto}" = "auto" ] && hpa_trial_on; }; then
        kubectl apply -f k8s/70-autoscaling.yaml >/dev/null 2>&1 \
            && info "HPA·PDB 適用" || warn "HPA·PDB 適用失敗 (無視して続けます)"
    else
        info "HPA·PDB スキップ (環境=$ENVIRONMENT — 単一ノードでは適用しない。強制するなら APPLY_HPA=1)"

        # 適用しないことと**存在しないこと**は違う。
        #
        # このスクリプトが作らなくても、HPA は別の経路で入ってきうる — 手で打った
        # `kubectl apply -f k8s/70-autoscaling.yaml`(ops/23 と k8s/README の案内文に
        # そのまま書いてある)、以前のバージョンのこのスクリプト、別のウィンドウで回した何か。
        # すると minReplicas=2 がここで決めた replicas=1 を 15 秒以内に戻し、
        # 単一ノードではそれがそのまま起動の競合 → startupProbe 超過 → ロールアウト失敗になる。
        #
        # 消しはしない。運用者がわざと有効にしたのかもしれないし、デプロイスクリプトが他人のリソースを
        # 黙って削除するのはそれ自体が驚くべき動作である。代わりに**見えるように**する —
        # この警告がないと、症状は「デプロイするとポッドがやたら二つになる」としか現れない。
        local hpas
        hpas=$(kubectl -n "$NS" get hpa -o name 2>/dev/null | wc -l | tr -d ' ')
        if [ "${hpas:-0}" -gt 0 ]; then
            warn "この環境($ENVIRONMENT)に HPA が $hpas 個残っています — このスクリプトが作ったものではありません"
            warn "  minReplicas=2 がオーバーレイの replicas を戻します。単一ノードなら消してください:"
            warn "    kubectl -n $NS delete hpa --all"
            warn "  誰が作ったかはこう確認します:"
            warn "    kubectl -n $NS get hpa -o yaml --show-managed-fields | grep -E 'manager:|time:'"
        fi
    fi

    return 0
}

# ---------------------------------------------------------------- サービスごとの ID Secret があるか
#
# バックエンドのマニフェスト(k8s/40~49)は自分の ID Secret(tls-id-<サービス>)をマウントする(docs/57 §16)。なければ新しいポッドが
# ContainerCreating で止まり、ロールアウトがタイムアウトで終わる — 適用する**前に**止める。
check_identity_secrets() {
    local missing="" name
    for name in $(grep -ho 'secretName: tls-id-[a-z-]*' "$ROOT"/k8s/*.yaml 2>/dev/null | awk '{print $2}' | sort -u); do
        kubectl -n "$NS" get secret "$name" >/dev/null 2>&1 || missing="$missing $name"
    done
    [ -z "$missing" ] || die "サービスごとのアイデンティティ Secret がありません:$missing
  先に発行してください: ./ops/38-issue-service-identities.sh   (ops/07 の CA で、値は出力しない)"
    # ID はサーバー証明書にもなる(B-121) — 指標エージェントが確認する名前がなければ、デプロイ後にサービス指標がすべて途切れる(ServiceDown)。
    # 2026-11-20 より前に作った ID にはその名前がない。証明書は公開情報なので読んでよい — 鍵は読まない。
    local noname="" san
    for name in $(grep -ho 'secretName: tls-id-[a-z-]*' "$ROOT"/k8s/*.yaml 2>/dev/null | awk '{print $2}' | sort -u); do
        san=$(kubectl -n "$NS" get secret "$name" -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d 2>/dev/null \
            | openssl x509 -noout -ext subjectAltName 2>/dev/null) || true
        printf '%s' "$san" | grep -q "DNS:metrics.$NS.svc.cluster.local" || noname="$noname $name"
    done
    [ -z "$noname" ] || die "サーバー証明書に使うアイデンティティにメトリクスエージェントの名前(metrics.$NS.svc.cluster.local)がありません:$noname
  cert-manager なら: ./ops/39-cert-manager.sh apply   (k8s/96 の dnsNames が変わって再発行される)
  手動発行なら:     ./ops/38-issue-service-identities.sh   (その名前のないアイデンティティを作り直す, docs/57 §27)"
}

# ---------------------------------------------------------------- 測定用の例外が残っているか
#
# ops/53 は負荷測定の間 `kubectl set env` でゲートウェイの流入制限(GATEWAY_RATE_LIMIT_*)と DB プール(DB_POOL_SIZE)を
# 変える。マニフェストにない env は apply が消さないので(3-way マージ)**デプロイを越えて残る。**流入制限が上がったままだと
# スモーク 3 番(同時 70 発 → 429)が通過できない — 無事なデプロイが失敗と判定されて自動で戻り、戻したバージョンも同じ
# 理由で失敗する(2026-10-18 デモ a84e4acba5ff: バースト 4000 が残って「429 未発生」)。だから適用する**前に**止まる。
# DB プールはスモークを壊さないので、残っていると知らせるだけにする。
check_load_overrides() {
    local d var jvm found_limit=""
    for d in $MANAGED_DEPLOYS; do
        # ops/53 jvm load(docs/92 §4-3) — 元の値を書いた注釈があれば測定用の JVM 設定がかかっている。apply は CPU の上限だけをマニフェストに
        # 戻し、JAVA_OPTS · JVM_MAX_RAM_PERCENTAGE は残す(スモークは壊れないので知らせるだけ)。
        jvm="$(kubectl -n "$NS" get deploy "$d" -o jsonpath='{.metadata.annotations.ecommerce\.io/jvm-measure}' 2>/dev/null || true)"
        [ -z "$jvm" ] || warn "$d に測定用 JVM 設定が残っています(GC · ヒープ比率 · GC ログ — デプロイ後も残ります) — 戻すには: ./ops/53-load-k6.sh jvm default $d"
        for var in $(kubectl -n "$NS" get deploy "$d" \
                -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}{"\n"}{end}' 2>/dev/null \
                | grep -E '^(GATEWAY_RATE_LIMIT_[A-Z_]+|GATEWAY_BULKHEAD_MAX_CONCURRENT|DB_POOL_SIZE)$' || true); do
            # マニフェストが宣言した値なら測定用の例外ではない。
            # ⚠️ パイプ(printf | grep -q)ではしない — grep -q が最初の行で終わると printf が SIGPIPE(141)を受け pipefail が
            #    それを '無し' に変える。レンダー結果(~90KB)では常にそうなり、マニフェストの catalog プール 5(catalog-db-pool.yaml)を
            #    測定用と誤って知らせた(2026-12-04 本番デプロイ)。ここの文字列(<<<)はパイプではない。
            grep -qE "^ *- name: $var\$" <<<"$RENDERED" && continue
            case "$var" in
                GATEWAY_RATE_LIMIT_*) found_limit="$found_limit $d/$var" ;;
                DB_POOL_SIZE) warn "$d に測定用 DB_POOL_SIZE が残っています(デプロイ後も残ります) — 戻すには: ./ops/53-load-k6.sh pool default $d" ;;
                # バルクヘッドはスモークを壊さない(流入制限と違って) — 知らせるだけ。残ると本番と違う上限で客を受けることになる。
                GATEWAY_BULKHEAD_MAX_CONCURRENT) warn "$d に測定用バルクヘッド同時数(GATEWAY_BULKHEAD_MAX_CONCURRENT)が残っています(デプロイ後も残ります) — 戻すには: ./ops/53-load-k6.sh bulkhead default" ;;
            esac
        done
    done
    [ -n "$found_limit" ] || return 0
    if [ "${NO_SMOKE:-0}" = "1" ]; then
        warn "測定用の流入制限が残っています:$found_limit (NO_SMOKE=1 — そのままデプロイします)"
        return 0
    fi
    die "測定用の流入制限が残っています:$found_limit
  このままだとスモークの 429 確認が失敗してこのデプロイが自動復帰します。先に戻してください:
    ./ops/53-load-k6.sh limits default
  (測定を続けるならデプロイした後にもう一度: ./ops/53-load-k6.sh limits load)"
}

# ---------------------------------------------------------------- 実行

# --config-only は今動いているイメージをそのまま使うので、レジストリの確認は不要である
# (タグがレジストリから消されていてもノードには残っている)。
[ "$CONFIG_ONLY" = "1" ] || verify_images
# ---------------------------------------------------------------- 本番 Secret が暗号文と同じか
#
# 本番 Secret の原本は暗号文 k8s/20-secret.enc.yaml(SOPS + age, docs/57 §24)。誰かがクラスタの Secret を手で変えて暗号文を
# 直していなければ(またはその逆)、次の apply がどちらか一方の値を上書きする。デプロイは止めず知らせる — 値は見ない(キー名だけ)。
# sops · このマシンの鍵 · 暗号文がなければ黙って飛ばす(開発 PC · まだ暗号文を作る前)。
check_secret_drift() {
    [ "${SKIP_SECRET_DRIFT:-0}" = "1" ] && return 0
    [ -f k8s/20-secret.enc.yaml ] || return 0
    command -v "${SOPS_BIN:-sops}" >/dev/null 2>&1 || { info "sops がないので本番 Secret ↔ 暗号文の比較を飛ばします(docs/57 §24)"; return 0; }
    [ -f "${SOPS_AGE_KEY_FILE:-$HOME/.config/sops/age/keys.txt}" ] || return 0
    local out
    if out=$(SECRET_NAMESPACE="$NS" ./ops/62-secrets-sops.sh drift 2>&1); then
        info "本番 Secret = 暗号文(k8s/20-secret.enc.yaml)"
    else
        warn "本番 Secret が暗号文と違います — デプロイは続けます(値は見ていない):"
        printf '%s\n' "$out" | sed 's/^/    /' >&2
    fi
}

# ---------------------------------------------------------------- 本番の NetworkPolicy がリポジトリと同じか
#
# ポリシー(k8s/95 受信 · k8s/97 送信)はこのデプロイが適用しない — ops/35 が叩いて確かめながら適用する。🐛 2026-11-20 ~ 23 本番: 管理ポート
# のマニフェストはデプロイされたが受信ポリシーを再適用せず、同じ名前空間に全ポートが開いた古いポリシーが 3 日残った。デプロイは止めず
# 違うポリシーの名前だけ知らせる(ops/35 drift — 本文 · ノード IP は出さない)。ポリシーが一つもないクラスター(実習 · デモ)は一行の案内。
# 無効化 SKIP_NETPOL_DRIFT=1。テスト EgressPolicyScriptTest。
check_netpol_drift() {
    [ "${SKIP_NETPOL_DRIFT:-0}" = "1" ] && return 0
    if [ -z "$(kubectl -n "$NS" get networkpolicy -o name 2>/dev/null)" ]; then
        info "$NS に NetworkPolicy が一つもありません — 本番なら ./ops/35-network-policy.sh apply · egress-apply"
        return 0
    fi
    local out
    if out=$(./ops/35-network-policy.sh drift 2>&1); then
        info "NetworkPolicy = リポジトリ(k8s/95 · k8s/97)"
    else
        warn "本番の NetworkPolicy がリポジトリと違います — デプロイは続けます:"
        printf '%s\n' "$out" | sed 's/^/    /' >&2
    fi
}

# ---------------------------------------------------------------- 本番トンネルのゲートウェイ経路がリポジトリと同じか
#
# トンネル設定(ConfigMap cloudflared-config — k8s-overlays/prod/cloudflared.yaml、トンネル ID は ops/24 がクラスタでだけ置換)はこのデプロイが
# 適用しない。ゲートウェイに新しい接頭辞ができると、リポジトリの正規表現は B-82 が合わせてくれるが本番設定は古い版のままで、その経路が
# traefik → フロントの nginx の index.html 200 に行く — ゲートウェイまで来もしないのでサーバーログにない。
# 🐛 2026-12-01 本番: /autocomplete-service/… がそうして HTML 200 だった(ゲートウェイ直接なら trie · 候補 — docs/105 §15-3 6.)。
# デプロイは止めない(外の経路が一つ届かないだけ) — 抜けた接頭辞と直すコマンド(本番値のその正規表現だけを変える · バックアップ · 再起動)を知らせる。
# トンネル設定のないクラスタ(実習 · デモ)は黙って通過する。無効化 SKIP_TUNNEL_CHECK=1。試験 TunnelPathDriftScriptTest。
tunnel_gateway_paths() {   # 標準入力の cloudflared 設定 → ゲートウェイへ送る規則の path 正規表現(1 行に一つ)
    awk '
        /^[[:space:]]*-[[:space:]]*path:/ { sub(/^[[:space:]]*-[[:space:]]*path:[[:space:]]*/, ""); sub(/[[:space:]]+$/, "");
                                            gsub(/^["'\'']|["'\'']$/, ""); path = $0; next }
        path != "" && /^[[:space:]]*service:/ { if ($0 ~ /gateway-server/) print path; path = ""; next }
    '
}

check_tunnel_paths() {
    [ "${SKIP_TUNNEL_CHECK:-0}" = "1" ] && return 0
    [ -f k8s-overlays/prod/cloudflared.yaml ] || return 0
    local live repo missing="" prefix
    live=$(kubectl -n "$NS" get configmap cloudflared-config -o jsonpath='{.data.config\.yaml}' 2>/dev/null) || return 0
    [ -n "$live" ] || return 0
    live=$(printf '%s\n' "$live" | tunnel_gateway_paths)
    repo=$(tunnel_gateway_paths < k8s-overlays/prod/cloudflared.yaml)
    if [ "$live" = "$repo" ]; then
        info "本番トンネルのゲートウェイ経路 = リポジトリ(k8s-overlays/prod/cloudflared.yaml)"
        return 0
    fi
    # ゲートウェイのルートの最初のパス片のうち、リポジトリの正規表現は受けるが本番の正規表現は受けないもの
    for prefix in $(grep -ohE 'Path=/[A-Za-z0-9_-]+' gateway-server/src/main/resources/application*.yml 2>/dev/null | sed 's/^Path=//' | sort -u); do
        printf '%s/\n' "$prefix" | grep -qE "$repo" 2>/dev/null || continue
        printf '%s/\n' "$prefix" | grep -qE "${live:-^$}" 2>/dev/null || missing="$missing $prefix"
    done
    warn "本番トンネルのゲートウェイ経路がリポジトリと違います — デプロイは続けます(ops/28 はトンネル設定を適用しない):"
    warn "  本番:   ${live:-(ゲートウェイ規則なし)}"
    warn "  リポジトリ: $repo"
    [ -z "$missing" ] || warn "  外からゲートウェイに届かない接頭辞(フロントの index.html 200 に行く):$missing"
    if [ -n "$live" ] && [ "$(printf '%s\n' "$live" | wc -l)" = 1 ] && [ "$(printf '%s\n' "$repo" | wc -l)" = 1 ]; then
        warn "  直し方(トンネル ID は本番値のまま — リポジトリのファイルを丸ごと apply しない):"
        warn "    kubectl -n $NS get cm cloudflared-config -o yaml > ~/backups/cloudflared-config-\$(date -u +%Y%m%dT%H%MZ).yaml"
        warn "    kubectl -n $NS get cm cloudflared-config -o yaml | python3 -c 'import sys; s=sys.stdin.read(); print(s.replace(sys.argv[1], sys.argv[2], 1), end=\"\")' $(printf '%q' "$live") $(printf '%q' "$repo") | kubectl apply -f -"
        warn "    kubectl -n $NS rollout restart deploy/cloudflared && kubectl -n $NS rollout status deploy/cloudflared"
    fi
}

# ---------------------------------------------------------------- 流入制限専用 Redis が起動しているか(docs/107 §7 H1)
# オーバーレイが GATEWAY_RATE_LIMITER_REDIS_HOST をクラスタ Service にするなら、その Service に準備済みエンドポイントが必要だ — 無ければゲートウェイが
# 届かず流入制限が黙って fail-open(通過)する。値をコミットした後、最初のデプロイが Redis を起動する前に来る順序を防ぐ(そのファイル冒頭の順序)。
check_ratelimit_redis() {
    local host svc ns ips
    host=$(printf '%s\n' "$RENDERED" | sed -n 's/^[[:space:]]*GATEWAY_RATE_LIMITER_REDIS_HOST:[[:space:]]*"\{0,1\}\([^"]*\)"\{0,1\}[[:space:]]*$/\1/p' | head -1)
    [ -n "$host" ] || return 0
    case "$host" in
        *.*.svc.cluster.local) svc=${host%%.*}; ns=${host#*.}; ns=${ns%%.*} ;;
        *) warn "GATEWAY_RATE_LIMITER_REDIS_HOST=$host — クラスタ Service のアドレスではないので確認しない"; return 0 ;;
    esac
    ips=$(kubectl -n "$ns" get endpoints "$svc" -o jsonpath='{.subsets[*].addresses[*].ip}' 2>/dev/null)
    [ -n "$ips" ] || die "流入制限専用 Redis($svc.$ns)に準備済みポッドがない — このままデプロイするとゲートウェイの流入制限が fail-open だ。
  先に: kubectl apply -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=$svc
        kubectl -n $ns rollout status deploy/$svc
  その後このコマンドをもう一度。使わないならオーバーレイからそのパッチ(GATEWAY_RATE_LIMITER_REDIS_HOST)を外す(docs/107 §7)."
    info "流入制限専用 Redis $svc.$ns 準備済み"
}

# ---------------------------------------------------------------- マニフェスト(このチェックアウト)とイメージ(バージョン)が同じ版か
# イメージは引数のバージョンから、マニフェストはこのチェックアウトから来る。2026-12-27 本番: git switch されていない古いチェックアウト(256015e98)から新しい版
# (74e7e20fd875)をデプロイし、新しいイメージに古い設定が付いたが、スモークは通過した。k8s · k8s-overlays が違えば本番は止まり、ほかは知らせる。
# 文書だけ違うコミットは通す。意図的に混ぜるなら ALLOW_CHECKOUT_MISMATCH=1。--rollback(イメージだけ戻す) · --config-only は見ない。
check_checkout_matches() {
    [ "${DO_ROLLBACK:-0}" = "0" ] && [ "${CONFIG_ONLY:-0}" = "0" ] || return 0
    local head
    head="$(git -C "$ROOT" rev-parse --short=12 HEAD 2>/dev/null || true)"
    if ! git -C "$ROOT" rev-parse -q --verify "$VERSION^{commit}" >/dev/null 2>&1; then
        warn "このチェックアウト(${head:-?})に $VERSION のコミットがなく、マニフェストが同じ版か確認できませんでした — git fetch origin"
        return 0
    fi
    if git -C "$ROOT" diff --quiet HEAD "$VERSION" -- k8s k8s-overlays 2>/dev/null; then
        info "マニフェスト = $VERSION (チェックアウト ${head:-?})"
        return 0
    fi
    if [ "${ALLOW_CHECKOUT_MISMATCH:-0}" != "1" ] && is_prod_cluster; then
        die "このチェックアウト(${head:-?})の k8s マニフェストが $VERSION と違います — 新しいイメージに別の版の設定が付きます:
  git fetch origin && git switch --detach $VERSION && $0 $ENVIRONMENT $VERSION
  意図的に混ぜるなら: ALLOW_CHECKOUT_MISMATCH=1"
    fi
    warn "このチェックアウト(${head:-?})の k8s マニフェストが $VERSION と違います — そのまま進めます"
}

is_prod_cluster() {
    local url
    url="$(kubectl -n "$NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null || true)"
    case "$url" in *ysyproject.com*) return 0 ;; esac
    return 1
}

check_checkout_matches
check_identity_secrets
check_secret_drift
check_tunnel_paths
check_netpol_drift
check_ratelimit_redis
# --config-only はスモークを回さない。
[ "$CONFIG_ONLY" = "1" ] || check_load_overrides

if [ "$CONFIG_ONLY" = "1" ]; then
    log "設定反映 — $ENVIRONMENT (イメージ $VERSION 維持)"
    write_overlay "$WORK" "$VERSION"
    if [ "$DRY_RUN" = "1" ]; then
        kubectl apply -k "$WORK" --dry-run=server || die "適用(dry-run) 失敗"
        exit 0
    fi
    kubectl apply -k "$WORK" || die "適用失敗"
    for d in $RESTART_DEPLOYS; do
        kubectl -n "$NS" get deploy "$d" >/dev/null 2>&1 \
            || die "そのような Deployment はありません: $d"
        kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null || die "$d 再起動失敗"
        info "$d 再起動"
    done
    # shellcheck disable=SC2086
    [ -z "$RESTART_DEPLOYS" ] || wait_rollouts $RESTART_DEPLOYS || die "再起動したサービスが起動しませんでした"
    if [ -z "$RESTART_DEPLOYS" ]; then
        warn "ConfigMap が変わってもすでに起動している Pod は読みません — 値を反映するには:"
        warn "  $0 $ENVIRONMENT --config-only --restart <deploy>"
    fi
    log "設定反映完了 — $ENVIRONMENT @ $VERSION"
    exit 0
fi

if [ "$DRY_RUN" = "1" ]; then
    log "DRY RUN — 適用しません"
    write_overlay "$WORK" "$VERSION"
    printf '%s\n' "$IMAGE_NAMES" | sed "s|^|  |; s|$|:$VERSION|"
    echo
    if [ -n "$CURRENT_VERSION" ]; then
        echo "  現在 $CURRENT_VERSION → $VERSION"
        if [ "$CURRENT_VERSION" = "$VERSION" ]; then
            warn "同じバージョンです — Pod は再起動されません"
        fi
    fi
    echo
    echo "  適用するには --dry-run を外して再実行してください。"
    exit 0
fi

START_EPOCH=$(date -u +%s)

# 指標エージェント(k8s-overlays/external · demo の metrics-agent)はこのデプロイが適用しない。管理ポート(B-119)に変わったサービスを
# 古い規則(ポートごとにスクレイプ)でスクレイプすると、アプリポートの /actuator/prometheus が 404 → サービス指標 0 · ServiceDown。古い規則なら知らせる。
#
# 🐛 2026-11-20 本番(d8922fc53e0c): ConfigMap はすでに新しい規則で何の警告もなかったのに、サービス指標が 21 分途切れた。エージェントは
# 起動時に initContainer が ConfigMap を設定ファイルにし、その後は読み直さない — ConfigMap を直した後に再起動していない
# ポッドは古い規則を握っている。今は**ポッドが起動した時刻 < ConfigMap が最後に変わった時刻**ならエージェントを再起動する
# (METRICS_AGENT_RESTART=0 なら知らせるだけ)。指標が少し空くだけなのでデプロイは止めない。
warn_metrics_agent() {
    kubectl -n "$NS" get configmap metrics-agent-config >/dev/null 2>&1 || return 0
    if ! kubectl -n "$NS" get configmap metrics-agent-config -o yaml 2>/dev/null | grep -q '__meta_kubernetes_pod_container_port_name'; then
        warn "メトリクスエージェントが古い規則だ — 管理ポート(9180)をスクレイプせずサービスの指標が途切れる(B-119)。今再適用する:"
        warn "  kubectl apply -f k8s-overlays/external/metrics-agent.yaml && kubectl -n $NS rollout restart deploy/metrics-agent   # 本番(oci)"
        return 0
    fi
    # ConfigMap が最後に変わった時刻(managedFields の最も遅い time) · ポッドごとの起動時刻 — どちらも RFC 3339 UTC なので文字比較でよい
    local cm_time stale="" name started
    cm_time=$(kubectl -n "$NS" get configmap metrics-agent-config \
        -o jsonpath='{range .metadata.managedFields[*]}{.time}{"\n"}{end}' 2>/dev/null | grep . | sort | tail -n 1) || true
    [ -n "$cm_time" ] || return 0
    while read -r name started; do
        [ -n "$name" ] || continue
        if [ -z "$started" ] || [[ "$started" < "$cm_time" ]]; then
            stale="$stale $name"
        fi
    done < <(kubectl -n "$NS" get pods -l app=metrics-agent \
        -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.startTime}{"\n"}{end}' 2>/dev/null)
    [ -n "$stale" ] || return 0
    warn "メトリクスエージェントの Pod が ConfigMap が変わる前に起動した($cm_time) — 古い規則を握っている:$stale"
    if [ "${METRICS_AGENT_RESTART:-1}" = "0" ]; then
        warn "  METRICS_AGENT_RESTART=0 — 再起動しなかった:  kubectl -n $NS rollout restart deploy/metrics-agent"
        return 0
    fi
    if kubectl -n "$NS" rollout restart deploy/metrics-agent >/dev/null 2>&1 \
        && kubectl -n "$NS" rollout status deploy/metrics-agent --timeout=180s >/dev/null 2>&1; then
        info "メトリクスエージェントを再起動した — サービスの指標は次の収集(15 秒)から。確認: count(up{job=\"spring-actuator\"} == 1) が 11(再起動直後の 5 分は古いターゲットの up=0 も一緒に見える)"
    else
        warn "  メトリクスエージェントの再起動が終わらなかった — kubectl -n $NS rollout status deploy/metrics-agent で見る(デプロイはそのまま成功)"
    fi
}

# ── デプロイタグ(4 段階 ②): 本番で成功すると prod/<UTC>-<SHA12> を作って push する ──────────
# 「今の本番は何か · いつ何が出たか」を git が覚える — GHCR の整理がこのタグのイメージを残す。
# 失敗してもデプロイは成功である(警告だけ)。タグの push は CI を起こさない(build.yml の push はブランチだけ)。
tag_deploy() {   # tag_deploy <version>
    case "${DEPLOY_TAG:-auto}" in
        0) return 0 ;;
        1) ;;
        *) is_prod_cluster || return 0 ;;
    esac
    local full tag
    full="$(git -C "$ROOT" rev-parse -q --verify "$1^{commit}" 2>/dev/null)"         || { warn "デプロイタグ: このチェックアウトに $1 コミットがないので飛ばす — git fetch の後に再度タグ付けできる"; return 0; }
    tag="prod/$(date -u +%Y%m%d-%H%M)-$1"
    if git -C "$ROOT" tag -a "$tag" "$full" -m "deploy $ENVIRONMENT $1" 2>/dev/null \
        && git -C "$ROOT" push -q origin "refs/tags/$tag" 2>/dev/null; then
        info "デプロイタグ $tag を push した"
    else
        warn "デプロイタグ $tag を作れないか push できなかった(デプロイは成功) — 後で: git tag -a $tag $full -m deploy && git push origin $tag"
    fi
}

# ── デプロイ前バックアップの整理(4 段階 ⑥): 本番で成功すると ops/63 — 最新 2 個 · 7 日経っていないものは残して消す ────────────────
# ノード外のコピーは保管マシンが毎日取りに来る(読み取り専用の鍵)。失敗してもデプロイは成功(警告だけ)。無効化 PREDEPLOY_PRUNE=0。
prune_predeploy_backups() {
    case "${PREDEPLOY_PRUNE:-auto}" in
        0) return 0 ;;
        1) ;;
        *) is_prod_cluster || return 0 ;;
    esac
    local out
    if out="$(APPLY=1 "$ROOT/ops/63-predeploy-backups.sh" prune 2>&1)"; then
        info "$(printf '%s\n' "$out" | tail -1)"
    else
        warn "デプロイ前バックアップの整理が失敗した(デプロイは成功) — ./ops/63-predeploy-backups.sh list で見る: $(printf '%s\n' "$out" | tail -1)"
    fi
}

if deploy_version "$VERSION" && run_smoke; then
    journal_append "$ENVIRONMENT" "$VERSION" ok
    [ "$CONFIG_ONLY" = "1" ] || tag_deploy "$VERSION"
    [ "$CONFIG_ONLY" = "1" ] || prune_predeploy_backups
    warn_metrics_agent
    ELAPSED=$(( $(date -u +%s) - START_EPOCH ))
    log "デプロイ完了 — $ENVIRONMENT @ $VERSION  (${ELAPSED}秒)"
    info "戻すには:  $0 $ENVIRONMENT --rollback   (→ ${CURRENT_VERSION:-履歴参照})"
    info "履歴·サイクルタイム:  $0 --report"
    exit 0
fi

# ── ここからは失敗の経路 ────────────────────────────────────────────────

journal_append "$ENVIRONMENT" "$VERSION" fail
err "デプロイまたはスモークが失敗しました: $ENVIRONMENT @ $VERSION"

if [ "${NO_ROLLBACK:-0}" = "1" ]; then
    warn "NO_ROLLBACK=1 — 戻さずに現在の状態を維持します(原因調査用)。"
    warn "  調査が終わったら:  $0 $ENVIRONMENT --rollback"
    exit 1
fi

if [ -z "$CURRENT_VERSION" ] || [ "$CURRENT_VERSION" = "$VERSION" ]; then
    warn "戻す直前のバージョンがありません(初回デプロイか同じバージョン)。手動対処が必要です。"
    exit 1
fi

if [ -n "$UNSAFE" ]; then
    err "自動復帰しません — 戻せないマイグレーションがすでに適用されたかもしれません(上の一覧)。"
    err "  古いイメージはそのスキーマで起動できないかもしれず、復帰が障害を広げます。**前に進んで直します:**"
    err "    ① 上のサービスごとの起動エラーを直したイメージを作り  ② $0 $ENVIRONMENT <新しいバージョン>"
    err "  今新しいバージョンで起動したサービスはそのまま動き、失敗したサービスは古い Pod が動き続けます(ローリングが止まった状態)。"
    exit 1
fi

# ⭐ ここが本の処方がそのまま現れるところだ。ロールバック専用の経路には乗らない —
#    **いつも使うデプロイ関数を直前のバージョンで呼び直すだけである。**だからこの経路は
#    一度も別にテストする必要がない。毎回のデプロイがそのままこの経路のテストである。
log "自動復帰 — 直前のバージョン $CURRENT_VERSION を再デプロイします"

ROLLBACK_TO="$CURRENT_VERSION"

# 戻しは**一度にすべて**戻す(段階を分けない)。
#
# 2 段階の順序(user-service が先、gateway が後)は前に進むときだけ成り立つ規則である。
# 後ろに戻るときに同じ順序を使うと、かえって古い user-service + 新しい gateway の組み合わせができて
# 問題を大きくする。逆の順序を新しく作れば、それこそ「デプロイと違う別の手順」 —
# ほとんど実行されず、必要な日に初めてバグが露わになるあの経路である。
#
# そこで戻しは本が言うとおりにする: **直前にうまく動いていた構成全体をそのまま
# 再デプロイする**("redeploy the previous good version from scratch")。部分的に
# 巻き戻さないので組み合わせの数が増えない。
#
# 根本的な解決は順序ではなく互換性である — ゲートウェイが二つの形のトークンをどちらも受け付ければ
# 順序そのものがなくなる(docs/36 §5 の残課題)。
CURRENT_VERSION=""

if deploy_version "$ROLLBACK_TO"; then
    journal_append "$ENVIRONMENT" "$ROLLBACK_TO" rollback
    if NO_SMOKE=0 run_smoke; then
        info "復帰完了 — $ROLLBACK_TO でサービスが正常です"
    else
        err "復帰したがスモークがまだ失敗します — 原因が今回のバージョンではないかもしれません"
        err "  インフラ(DB·Kafka·トンネル)側を見てください: docs/33 §13 の「層が複数ある経路」"
    fi
else
    err "復帰さえ失敗しました。手動介入が必要です:"
    err "    kubectl -n $NS get pods"
    err "    kubectl -n $NS describe deploy/gateway-server"
fi

exit 1
