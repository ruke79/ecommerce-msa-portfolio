#!/usr/bin/env bash
#
# OCI Always Free Ampere A1 インスタンスを**取れるまで**リトライする。
#
# ── 何を解決するか ────────────────────────────────────────────────────
#
# 東京・ソウルのような人気リージョンで A1 を作ろうとすると、ほぼ必ずこれに出会う:
#
#     Out of host capacity.
#
# これは設定ミスではなく、**その瞬間ホストに A1 コアが空いていない**という意味だ。
# だから次の三つは全部役に立たない:
#
#   · イメージを Ubuntu から Oracle Linux に替える   — 容量はイメージと無関係だ
#   · shape を A1 以外に替える                     — そうすると Always Free ではない
#                                                    (PAYG のアプリノードのように無料でなくてよいなら x86 E5.Flex が代替 —
#                                                     OCI_SHAPE · x86_64 イメージ、docs/107 §3-1)
#   · 別のリージョンを選ぶ                          — ⚠️ Always Free は**ホームリージョンでしか**できない
#   · 別の AD/FD を選ぶ                             — ⚠️ 東京・大阪・ソウルは**AD がひとつしかない**。
#                                                    FD を指定するとむしろ範囲が狭まるだけだ
#
# 実際に効くのは二つだけだ: **試し続けるか**、Pay As You Go にアップグレードするか
# (Always Free のリソースはそれでも $0 で、割り当ての成功率が上がるという報告が多い)。
# このスクリプトは前者を自動化する。
#
# ── 何を作るか ──────────────────────────────────────────────────────────
#
# docs/33 §4 が要求する仕様そのまま:
#   VM.Standard.A1.Flex · 2 OCPU / 12GB · ブートボリューム 100GB (既定値 — 下を参照)
#
# ⚠️ **上限はテナンシーごとに違う。** 2026-06-15 付で無料の上限が 4 OCPU/24GB → 2 OCPU/12GB
#    に縮小されたと文書だけが変わったが、**4 OCPU/24GB がそのまま取れるアカウントがある。**
#    既定値は安全に 2/12 にしておいた。自分のアカウントが 4/24 をくれるならこう渡す:
#
#      OCI_OCPUS=4 OCI_MEMORY_GB=24 ops/26-oci-launch-retry.sh
#
#    上限を超えると LimitExceeded が出るが、このスクリプトはそれを**リトライせずに即座に
#    止まる** — 永遠に通らないリクエストだからだ。だから 4/24 を試してみるコストは低い。
#    (容量不足と上限超過は別の失敗だ。下の分類を見よ。)
#
# ⚠️ この値は Always Free A1 の**上限すべて**を使うという意味だ。すでに A1 インスタンスがあれば
#    上限を超えて LimitExceeded が出て、それはリトライしても永遠に通らない — 下で区別する。
#
# ── 使い方 ───────────────────────────────────────────────────────────────
#
#   # 0) 必要な OCID を探す (このスクリプトが手伝う)
#   ops/26-oci-launch-retry.sh --list-ads
#   ops/26-oci-launch-retry.sh --list-images
#   ops/26-oci-launch-retry.sh --list-subnets
#   ops/26-oci-launch-retry.sh --list-orphan-volumes   # どこにも付いていないブートボリューム(料金が発生する) — 見せるだけ
#
#   # 1) 値を入れて点検
#   export OCI_COMPARTMENT_OCID=ocid1.compartment.oc1..xxxx
#   export OCI_SUBNET_OCID=ocid1.subnet.oc1.ap-tokyo-1.xxxx
#   export OCI_IMAGE_OCID=ocid1.image.oc1.ap-tokyo-1.xxxx
#   ops/26-oci-launch-retry.sh --check-network   # SSH が入れる経路か
#   ops/26-oci-launch-retry.sh --check
#
#   # 2) 取れるまで回す (tmux/screen の中で数日置いてもよい)
#   ops/26-oci-launch-retry.sh
#
# 要件: oci CLI (`oci setup config` で認証済み), jq
#
set -euo pipefail

# ---------------------------------------------------------------- 既定値

SHAPE="${OCI_SHAPE:-VM.Standard.A1.Flex}"
OCPUS="${OCI_OCPUS:-2}"
MEMORY_GB="${OCI_MEMORY_GB:-12}"
BOOT_GB="${OCI_BOOT_GB:-100}"
DISPLAY_NAME="${OCI_DISPLAY_NAME:-ecommerce-msa}"
SSH_KEY="${OCI_SSH_PUBLIC_KEY:-$HOME/.ssh/id_rsa.pub}"

COMPARTMENT="${OCI_COMPARTMENT_OCID:-}"
SUBNET="${OCI_SUBNET_OCID:-}"
IMAGE="${OCI_IMAGE_OCID:-}"

INTERVAL="${OCI_RETRY_INTERVAL:-60}"    # 秒。短すぎると OCI が 429 で止める
MAX_ATTEMPTS="${OCI_MAX_ATTEMPTS:-0}"   # 0 = 無制限

ACTION="launch"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --check)        ACTION="check";        shift ;;
        --list-ads)     ACTION="list-ads";     shift ;;
        --list-images)  ACTION="list-images";  shift ;;
        --list-subnets) ACTION="list-subnets"; shift ;;
        --list-orphan-volumes) ACTION="list-orphan-volumes"; shift ;;
        --check-network) ACTION="check-network"; shift ;;
        --dry-run)      ACTION="dry-run";      shift ;;
        --name)         DISPLAY_NAME="$2";     shift 2 ;;
        --interval)     INTERVAL="$2";         shift 2 ;;
        -h|--help) sed -n '2,50p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "不明なオプション: $1" ;;
    esac
done

command -v oci >/dev/null || die "oci CLI が必要です。
    インストール: bash -c \"\$(curl -L https://raw.githubusercontent.com/oracle/oci-cli/master/scripts/install/install.sh)\"
    認証: oci setup config"
command -v jq >/dev/null || die "jq が必要です"

# テナンシーは CLI 設定から読む。ほとんどの個人アカウントは compartment == tenancy だ。
TENANCY="${OCI_TENANCY_OCID:-$(grep -m1 '^tenancy' ~/.oci/config 2>/dev/null | cut -d= -f2 | tr -d ' ' || true)}"

# ---------------------------------------------------------------- 照会ヘルパー

if [ "$ACTION" = "list-ads" ]; then
    log "可用性ドメイン (AD)"
    [ -n "$TENANCY" ] || die "テナンシーの OCID が見つかりませんでした — OCI_TENANCY_OCID を指定してください"
    oci iam availability-domain list --compartment-id "$TENANCY" \
        | jq -r '.data[].name' | sed 's/^/  /'
    exit 0
fi

if [ "$ACTION" = "list-images" ]; then
    log "Ubuntu 24.04 aarch64 イメージ (この shape で使えるものだけ)"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID が必要です"
    oci compute image list --compartment-id "$COMPARTMENT" \
        --operating-system "Canonical Ubuntu" --shape "$SHAPE" \
        --sort-by TIMECREATED --sort-order DESC \
        | jq -r '.data[] | "  \(.["display-name"])\n    \(.id)"' | head -20
    case "$SHAPE" in
        *A1*|*A2*) printf '\n  ⚠️ aarch64(ARM) イメージか名前で確認してください。x86 イメージは A1 には付きません。\n' ;;
        *)         printf '\n  ⚠️ %s は x86 — aarch64 ではないイメージを選んでください(ARM イメージは付きません)。\n' "$SHAPE" ;;
    esac
    exit 0
fi

if [ "$ACTION" = "list-subnets" ]; then
    log "サブネット"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID が必要です"
    oci network subnet list --compartment-id "$COMPARTMENT" \
        | jq -r '.data[] | "  \(.["display-name"])  (public=\(.["prohibit-public-ip-on-vnic"] | not))\n    \(.id)"'
    printf '\n  ⚠️ 公開 IP が付くサブネットでなければなりません(public=true)。SSH で入る必要があるからです。\n'
    printf '  経路全体を見るには: %s --check-network\n' "$0"
    exit 0
fi

# 外れたブートボリューム — インスタンスが準備中に失敗したり(2026-11-30 アプリノード、docs/107 §3-1)「ブートボリューム保持」で終了すると残る。
# 外れていても課金される(無料ブロックストレージはブート + ブロックの合計 200GB)。**消さない** — 一覧と消すコマンドだけを見せる。
# 判定: 状態が AVAILABLE で、ATTACHED · ATTACHING のブートボリューム接続にその id がない。
if [ "$ACTION" = "list-orphan-volumes" ]; then
    log "切り離されたブートボリューム (どのインスタンスにも付いていない)"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID が必要です"
    mapfile -t _ads < <(oci iam availability-domain list --compartment-id "${TENANCY:-$COMPARTMENT}" | jq -r '.data[].name')
    [ "${#_ads[@]}" -gt 0 ] || die "可用性ドメインを照会できませんでした — oci CLI の認証を確認してください"
    _orphans=0; _total=0; _orphan_gb=0
    for _ad in "${_ads[@]}"; do
        _vols="$(oci bv boot-volume list --compartment-id "$COMPARTMENT" --availability-domain "$_ad" --all)" \
            || die "ブートボリュームの一覧を読めませんでした ($_ad)"
        _att="$(oci compute boot-volume-attachment list --compartment-id "$COMPARTMENT" --availability-domain "$_ad" --all)" \
            || die "ブートボリュームの接続一覧を読めませんでした ($_ad) — 接続が分からないと付いているボリュームも切り離されたものに見えるので止めます"
        # 空の一覧なら oci は何も出力しない
        [ -n "$_vols" ] || _vols='{"data":[]}'
        [ -n "$_att" ]  || _att='{"data":[]}'
        _rows="$(jq -r --argjson att "$_att" '
            [ ($att.data // [])[] | select(.["lifecycle-state"] == "ATTACHED" or .["lifecycle-state"] == "ATTACHING") | .["boot-volume-id"] ] as $used
            | (.data // [])[] | select(.["lifecycle-state"] != "TERMINATED" and .["lifecycle-state"] != "TERMINATING")
            | [ (if (.["lifecycle-state"] == "AVAILABLE" and ((.id as $i | $used | index($i)) | not)) then "ORPHAN" else "USED" end),
                .id, (.["display-name"] // "-"), (.["size-in-gbs"] // 0 | tostring), (.["time-created"] // "-") ] | @tsv' <<<"$_vols")"
        while IFS=$'\t' read -r _kind _id _name _gb _created; do
            [ -n "$_kind" ] || continue
            _total=$((_total + ${_gb%.*}))
            if [ "$_kind" = ORPHAN ]; then
                _orphans=$((_orphans + 1)); _orphan_gb=$((_orphan_gb + ${_gb%.*}))
                printf '  %s  %sGB  %s\n    %s\n' "$_name" "$_gb" "$_created" "$_id"
            fi
        done <<<"$_rows"
    done
    printf '\n  ブートボリューム合計 %sGB (無料ブロックストレージはブート + ブロック合計 200GB) · 切り離されたもの %s 個 %sGB\n' "$_total" "$_orphans" "$_orphan_gb"
    if [ "$_orphans" -gt 0 ]; then
        printf '\n  名前 · 作成時刻で消すものか確認した後、一つずつ(確認を聞く — 元に戻せない):\n'
        printf '    oci bv boot-volume delete --boot-volume-id <上の id>\n'
    fi
    exit 0
fi

# ---------------------------------------------------------------- ネットワーク点検
#
# 「セキュリティリストにポートを開けておくべきでは?」 — **22番は既定のセキュリティリストにすでにある。**
# OCI が VCN を作るとき `0.0.0.0/0 → TCP 22` のイングレスを入れてくれる。ウィザードで作ったなら
# 触るものはない。そしてこのプロジェクトは Cloudflare Tunnel で入ってくるので 80・443・6443 は
# **開けない**(kubectl は SSH トンネルで繋ぐ — docs/33 §8)。
#
# だから SSH が通らないとき、犯人は普通セキュリティリストではない。三つのうちのどれかだ:
#
#   ① プライベートサブネットを選んだ   公開 IP 自体が付かない
#   ② ルートテーブルに IGW がない      公開 IP はあるが外から入る道がない
#   ③ インスタンス**内**のファイアウォール   OCI の外の問題だ。ops/23 が扱う
#
# ①②(OCI 側)と③(ホスト側)は症状で見分けられる:
#
#   timeout             パケットが静かに捨てられた  → ①②・セキュリティリスト
#   Connection refused  パケットは届いた             → ③ または sshd が起動していない
#
# この点検は①②とセキュリティリストだけを見る。③ は `ops/23 --check` がインスタンス上で見る。
#
# ⚠️ NSG はサブネットではなく VNIC に付くのでここでは見えない。OCI はセキュリティリストと
#    NSG を**和集合**で適用するので、セキュリティリストに 22 があれば通る。ただし NSG だけで
#    許可している構成なら、この点検が「22 なし」と言うことがある — そのときは誤検知だ。

if [ "$ACTION" = "check-network" ]; then
    log "ネットワーク経路の点検 — SSH で入れるか"
    [ -n "$SUBNET" ] || die "OCI_SUBNET_OCID が必要です — 先に $0 --list-subnets"

    if ! RAW=$(oci network subnet get --subnet-id "$SUBNET" 2>&1); then
        printf '%s\n' "$RAW" | head -3
        die "サブネットを読めませんでした: $SUBNET"
    fi
    SUBNET_JSON=$(printf '%s' "$RAW" | jq '.data')

    SUBNET_NAME=$(printf '%s' "$SUBNET_JSON" | jq -r '.["display-name"]')
    info "サブネット: $SUBNET_NAME"

    FAIL=0

    # ── ① 公開 IP が付くか ──────────────────────────────────────────────
    if [ "$(printf '%s' "$SUBNET_JSON" | jq -r '.["prohibit-public-ip-on-vnic"]')" = "true" ]; then
        warn "プライベートサブネットです — 公開 IP が付かないので SSH で入れません"
        warn "  VCN ウィザードで作るとパブリック・プライベートのサブネットが **両方** できます。パブリックの方を選んでください"
        FAIL=1
    else
        info "パブリックサブネット — 公開 IP が付きます"
    fi

    # ── ② ルートテーブルにインターネットゲートウェイがあるか ───────────
    RT_ID=$(printf '%s' "$SUBNET_JSON" | jq -r '.["route-table-id"]')
    if ! RAW=$(oci network route-table get --rt-id "$RT_ID" 2>&1); then
        printf '%s\n' "$RAW" | head -3
        warn "ルートテーブルを読めませんでした — 自分で確認してください"
    else
        IGW=$(printf '%s' "$RAW" | jq -r '
            [.data["route-rules"][]
             | select(.destination == "0.0.0.0/0")
             | select(.["network-entity-id"] | test("internetgateway"))] | length')
        if [ "$IGW" -gt 0 ]; then
            info "ルート 0.0.0.0/0 → インターネットゲートウェイ"
        else
            warn "0.0.0.0/0 → インターネットゲートウェイのルートがありません"
            warn "  公開 IP が付いても外から入る道がありません。症状は **timeout** です"
            warn "  NAT ゲートウェイは出ていく方向だけです — 入ってくるには IGW でなければなりません"
            FAIL=1
        fi
    fi

    # ── ③ セキュリティリスト: 22 は開いているか、他に開いているものはないか ─
    #
    # protocol "6"=TCP, "all"=全部。tcp-options がなければ全ポートだ。
    PORT_FILTER='
      def allows($p):
        (.protocol == "all" or .protocol == "6")
        and (.["tcp-options"]["destination-port-range"] as $r
             | $r == null or ($r.min <= $p and $r.max >= $p));
    '
    SSH_OK=0
    for SL in $(printf '%s' "$SUBNET_JSON" | jq -r '.["security-list-ids"][]'); do
        if ! RAW=$(oci network security-list get --security-list-id "$SL" 2>&1); then
            printf '%s\n' "$RAW" | head -3
            warn "セキュリティリストを読めませんでした: $SL"
            continue
        fi
        SL_NAME=$(printf '%s' "$RAW" | jq -r '.data["display-name"]')

        # 22 を許可するルールがひとつでもあるか
        N=$(printf '%s' "$RAW" | jq "$PORT_FILTER"'
            [.data["ingress-security-rules"][] | select(allows(22))] | length')
        [ "$N" -gt 0 ] && SSH_OK=1

        # 0.0.0.0/0 で開いたルールを列挙する。22 以外のものがあればそれが露出だ。
        #
        # ICMP(1)・ICMPv6(58)は除外する。既定のセキュリティリストの `type 3 code 4` は Path MTU
        # Discovery 用なので**なければならない**ルールで、これを警告すると警告自体がノイズになる。
        OPEN=$(printf '%s' "$RAW" | jq -r '
            .data["ingress-security-rules"][]
            | select(.source == "0.0.0.0/0")
            | select(.protocol != "1" and .protocol != "58")
            | if (.["tcp-options"] // null) == null or ((.["tcp-options"]["destination-port-range"]) // null) == null
              then "\(.protocol):全ポート"
              else "\(.protocol):\(.["tcp-options"]["destination-port-range"].min)-\(.["tcp-options"]["destination-port-range"].max)"
              end')
        if [ -n "$OPEN" ]; then
            printf '  \033[0;33m·\033[0m %s — 0.0.0.0/0 に開いたルール: %s\n' \
                "$SL_NAME" "$(printf '%s' "$OPEN" | tr '\n' ' ')"
        fi
        # 22(=6:22-22)以外に開いたものがあれば警告する。トンネルを使うのであるべき理由がない。
        EXTRA=$(printf '%s' "$OPEN" | grep -v '^6:22-22$' || true)
        if [ -n "$EXTRA" ]; then
            warn "$SL_NAME: 22 番以外にインターネットへ開いたルールがあります"
            warn "  このプロジェクトは Cloudflare Tunnel で入ってきます — 80/443/6443 を開ける理由はありません"
            warn "  特に 6443 が開いていれば **k8s API がインターネットに露出** しています。消してください"
        fi
    done

    if [ "$SSH_OK" = "1" ]; then
        info "セキュリティリストが TCP 22 を許可しています"
    else
        warn "TCP 22 を許可するイングレスルールが見つかりませんでした"
        warn "  既定のセキュリティリストには元々入っています — 消したなら入れ直してください:"
        warn "    ソース <自分のIP>/32 · IP プロトコル TCP · 宛先ポート 22"
        warn "  (NSG だけで許可している構成ならこの警告は誤検知です)"
        FAIL=1
    fi

    printf '\n'
    if [ "$FAIL" = "0" ]; then
        info "OCI 側の経路は開いています。"
        printf '  それでも SSH できなければインスタンス **内** のファイアウォールです — ops/23 --check を回してください。\n'
        printf '  症状で切り分けます: timeout = OCI 側 / Connection refused = ホスト側。\n'
    else
        die "上の項目を直すまでは SSH で入れません"
    fi
    exit 0
fi

# ---------------------------------------------------------------- 点検

[ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID が必要です (--list-subnets のヘルプ参照)"
[ -n "$SUBNET" ]      || die "OCI_SUBNET_OCID が必要です — ops/26-oci-launch-retry.sh --list-subnets"
[ -n "$IMAGE" ]       || die "OCI_IMAGE_OCID が必要です — ops/26-oci-launch-retry.sh --list-images"
[ -f "$SSH_KEY" ]     || die "SSH 公開鍵がありません: $SSH_KEY
    作るには: ssh-keygen -t ed25519 -f ~/.ssh/oci -C oci  →  OCI_SSH_PUBLIC_KEY=~/.ssh/oci.pub"

# AD の一覧を受け取っておく。AD は**作成リクエストで選ぶ値**なので(すでに作ったインスタンスは移せ
# ない)試行ごとに別の AD を使え、AD が複数あれば容量も AD ごとに違う。
#
# ⚠️ ただし**ほとんどのリージョンは AD がひとつしかない。** 3つあるのはアッシュバーン・フェニックス・フランクフルト・
#    ロンドンくらいで、東京・大阪・ソウルはすべて単一 AD だ。そうしたリージョンでは下の巡回が
#    要素1個のリストを回す **no-op** だ — 害はないが、これを「解決策」として期待してはいけない。
mapfile -t ADS < <(oci iam availability-domain list --compartment-id "${TENANCY:-$COMPARTMENT}" \
                     | jq -r '.data[].name')
[ "${#ADS[@]}" -gt 0 ] || die "可用性ドメインを照会できませんでした — oci CLI の認証を確認してください"

# フォールトドメイン(FD)は**わざと指定しない。** 指定すると OCI が探す範囲を狭めるだけなので
# 容量確保に不利だ。空にしておけば OCI が余裕のある FD を自分で選ぶ。

log "設定"
info "shape      : $SHAPE  ($OCPUS OCPU / ${MEMORY_GB}GB)"
info "ブートボリューム : ${BOOT_GB}GB"
info "名前       : $DISPLAY_NAME"
info "SSH 公開鍵 : $SSH_KEY"
info "AD ${#ADS[@]} 個: ${ADS[*]}"
if [ "${#ADS[@]}" -eq 1 ]; then
    warn "このリージョンは AD が一つだけです — AD の巡回は効果がありません(東京・大阪・ソウルなど)。"
    warn "  ここで効くのは **時間** だけです。容量が空くまで叩き続けるか、"
    warn "  Pay As You Go にアップグレードするかの二つです。"
fi
info "リトライ間隔: ${INTERVAL}秒"

if [ "$ACTION" = "check" ]; then
    printf '\n  設定だけ確認しました (--check)。実際に作るにはオプションなしで実行してください。\n'
    printf '  ⚠️ %s OCPU / %sGB を要求します。Always Free A1 の上限はアカウント全体の合計で\n' "$OCPUS" "$MEMORY_GB"
    printf '     **テナンシーごとに 2 OCPU/12GB または 4 OCPU/24GB** です(縮小後も 4/24 のアカウントがあります)。\n'
    printf '     既存の A1 インスタンスがあると LimitExceeded が出て、リトライでは解決しません。\n'
    printf '     4/24 をまだ試していなければ: OCI_OCPUS=4 OCI_MEMORY_GB=24 %s\n\n' "$0"
    exit 0
fi

# ---------------------------------------------------------------- 発射

launch_cmd() {  # launch_cmd <AD>
    oci compute instance launch \
        --compartment-id "$COMPARTMENT" \
        --availability-domain "$1" \
        --shape "$SHAPE" \
        --shape-config "{\"ocpus\":$OCPUS,\"memoryInGBs\":$MEMORY_GB}" \
        --image-id "$IMAGE" \
        --subnet-id "$SUBNET" \
        --assign-public-ip true \
        --boot-volume-size-in-gbs "$BOOT_GB" \
        --display-name "$DISPLAY_NAME" \
        --ssh-authorized-keys-file "$SSH_KEY" \
        --wait-for-state RUNNING
}

if [ "$ACTION" = "dry-run" ]; then
    log "実行されるコマンド (最初の AD 基準)"
    printf '  oci compute instance launch \\\n    --compartment-id %s \\\n    --availability-domain %s \\\n' \
        "$COMPARTMENT" "${ADS[0]}"
    printf '    --shape %s --shape-config {"ocpus":%s,"memoryInGBs":%s} \\\n' "$SHAPE" "$OCPUS" "$MEMORY_GB"
    printf '    --image-id %s --subnet-id %s \\\n' "$IMAGE" "$SUBNET"
    printf '    --assign-public-ip true --boot-volume-size-in-gbs %s \\\n' "$BOOT_GB"
    printf '    --display-name %s --ssh-authorized-keys-file %s\n\n' "$DISPLAY_NAME" "$SSH_KEY"
    exit 0
fi

log "起動 — 取れるまでリトライします (Ctrl-C で中断)"
printf '  tmux/screen の中で回せば SSH が切れても続きます。\n'

START=$(date +%s)
attempt=0

while :; do
    attempt=$((attempt + 1))
    AD="${ADS[$(( (attempt - 1) % ${#ADS[@]} ))]}"

    ERR=$(launch_cmd "$AD" 2>&1 >/tmp/oci-launch-$$.json) && {
        ELAPSED=$(( $(date +%s) - START ))
        log "成功 — ${attempt} 回試行、${ELAPSED}秒経過"
        IP=$(oci compute instance list-vnics --instance-id \
                "$(jq -r '.data.id' /tmp/oci-launch-$$.json)" 2>/dev/null \
             | jq -r '.data[0]["public-ip"]' || echo "?")
        info "AD    : $AD"
        info "公開IP: $IP"
        rm -f /tmp/oci-launch-$$.json
        cat <<EOF

  ────────────────────────────────────────────────────────────────────────
   次のステップ (docs/33 §5)

     ssh ubuntu@$IP
     scp ops/23-oci-ampere-bootstrap.sh ubuntu@$IP:~/
     ssh ubuntu@$IP 'sudo bash 23-oci-ampere-bootstrap.sh --check'

   ⚠️ Security List のイングレスは **22 番だけ** 開けておいてください。80/443 は必要ありません —
      Cloudflare Tunnel で入ってきます(docs/31)。

EOF
        exit 0
    }

    # ── 失敗の分類 — リトライすべきものとしてはいけないものを分ける ──────
    #
    # ここで区別しないと「永遠に通らないリクエスト」を何日も叩き続けることになる。
    case "$ERR" in
        # 🐛 2026-11-30 アプリノード(docs/107): 42回目に作成リクエストは受け付けられたが VM の準備が失敗した — コンソールは
        # "A problem occurred while provisioning the virtual machine"、インスタンスは TERMINATED · ブートボリュームは
        # 外れたまま残った。以前はこれも「予期しないエラー」としてリトライし、さらに67回叩いた — その間に成功すれば
        # インスタンスが二つになり、失敗ごとに残るブートボリュームが無料の 200GB を超えて課金される。止まって残ったものを知らせる。
        *"Failed to wait until the resource entered the specified state"*|*"Waiting until the resource has entered state"*)
            ID=$(jq -r '.data.id // empty' /tmp/oci-launch-$$.json 2>/dev/null || true)
            STATE=$(jq -r '.data["lifecycle-state"] // empty' /tmp/oci-launch-$$.json 2>/dev/null || true)
            rm -f /tmp/oci-launch-$$.json
            die "作成リクエストは受け付けられましたが VM が RUNNING になれませんでした (${attempt} 回目) — **リトライしません。**

    インスタンス: ${ID:-'(応答に id なし — コンソールの Compute → Instances で名前 $DISPLAY_NAME)'}
    最後の状態: ${STATE:-?}

    1) コンソールでそのインスタンスの状態を見ます。PROVISIONING なら数分待ってみて、
       TERMINATED なら消せません(灰色) — 一覧から自然に消えます。
    2) Block Storage → Boot Volumes に切り離された(Available)ブートボリュームが残っていないか見ます。
       切り離されていても料金がかかります(無料ブロックストレージは合計 200GB) — 名前 · 作成時刻で
       そのインスタンスのものか確認してから Terminate。
    3) もう一度回すなら同じコマンド。A1 がずっと取れなければ x86 の代案(docs/107 §3-1):
         OCI_SHAPE=VM.Standard.E5.Flex OCI_OCPUS=2 OCI_MEMORY_GB=24 OCI_IMAGE_OCID=<x86_64 イメージ> $0"
            ;;
        *"Out of host capacity"*|*OutOfCapacity*|*"out of capacity"*)
            printf '\r  [%3d回] %s  容量なし — %s 後にリトライ   ' \
                "$attempt" "$(date +%H:%M:%S)" "${INTERVAL}s"
            ;;
        *TooManyRequests*|*"429"*)
            warn "リクエストが多すぎます — 間隔を 2 倍にします (${INTERVAL} → $((INTERVAL * 2))秒)"
            INTERVAL=$((INTERVAL * 2))
            ;;
        *LimitExceeded*|*QuotaExceeded*|*"exceed"*)
            rm -f /tmp/oci-launch-$$.json
            die "上限超過です — **リトライしても通りません。**

    $(printf '%s' "$ERR" | head -3)

    Always Free A1 の上限はアカウント全体の合計で、**テナンシーごとに 2 OCPU/12GB または
    4 OCPU/24GB** です(2026-06-15 の縮小後も 4/24 のアカウントがあります)。
    今の要求: ${OCPUS} OCPU / ${MEMORY_GB}GB

    既に A1 インスタンスがあるなら消すか、今回の要求を減らしてください:
        OCI_OCPUS=1 OCI_MEMORY_GB=6 $0

    逆に 4/24 をまだ試していなければ一度試す価値があります — だめならここで
    すぐ止まるので費用はかかりません:
        OCI_OCPUS=4 OCI_MEMORY_GB=24 $0"
            ;;
        *NotAuthenticated*|*NotAuthorized*|*"401"*|*"403"*)
            rm -f /tmp/oci-launch-$$.json
            die "認証/権限のエラーです — リトライでは解決しません。

    $(printf '%s' "$ERR" | head -3)

    oci setup config をもう一度確認してください。"
            ;;
        *)
            warn "想定外のエラー (${attempt} 回目):"
            printf '%s\n' "$ERR" | head -5 | sed 's/^/      /'
            warn "  リトライは続けます。同じエラーが繰り返されるなら Ctrl-C で止めてください。"
            ;;
    esac

    if [ "$MAX_ATTEMPTS" -gt 0 ] && [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
        rm -f /tmp/oci-launch-$$.json
        die "$MAX_ATTEMPTS 回試しましたが失敗しました。"
    fi

    # 同じ秒に集中しないよう、少しジッターを与える。
    sleep $(( INTERVAL + RANDOM % 15 ))
done
