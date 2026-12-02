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
        *) die "알 수 없는 옵션: $1" ;;
    esac
done

command -v oci >/dev/null || die "oci CLI 가 필요합니다.
    설치: bash -c \"\$(curl -L https://raw.githubusercontent.com/oracle/oci-cli/master/scripts/install/install.sh)\"
    인증: oci setup config"
command -v jq >/dev/null || die "jq 가 필요합니다"

# テナンシーは CLI 設定から読む。ほとんどの個人アカウントは compartment == tenancy だ。
TENANCY="${OCI_TENANCY_OCID:-$(grep -m1 '^tenancy' ~/.oci/config 2>/dev/null | cut -d= -f2 | tr -d ' ' || true)}"

# ---------------------------------------------------------------- 照会ヘルパー

if [ "$ACTION" = "list-ads" ]; then
    log "가용성 도메인 (AD)"
    [ -n "$TENANCY" ] || die "테넌시 OCID 를 찾지 못했습니다 — OCI_TENANCY_OCID 를 지정하세요"
    oci iam availability-domain list --compartment-id "$TENANCY" \
        | jq -r '.data[].name' | sed 's/^/  /'
    exit 0
fi

if [ "$ACTION" = "list-images" ]; then
    log "Ubuntu 24.04 aarch64 이미지 (이 shape 에서 쓸 수 있는 것만)"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID 가 필요합니다"
    oci compute image list --compartment-id "$COMPARTMENT" \
        --operating-system "Canonical Ubuntu" --shape "$SHAPE" \
        --sort-by TIMECREATED --sort-order DESC \
        | jq -r '.data[] | "  \(.["display-name"])\n    \(.id)"' | head -20
    case "$SHAPE" in
        *A1*|*A2*) printf '\n  ⚠️ aarch64(ARM) 이미지인지 이름으로 확인하세요. x86 이미지는 A1 에 붙지 않습니다.\n' ;;
        *)         printf '\n  ⚠️ %s 는 x86 — aarch64 가 아닌 이미지를 고르세요(ARM 이미지는 붙지 않습니다).\n' "$SHAPE" ;;
    esac
    exit 0
fi

if [ "$ACTION" = "list-subnets" ]; then
    log "서브넷"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID 가 필요합니다"
    oci network subnet list --compartment-id "$COMPARTMENT" \
        | jq -r '.data[] | "  \(.["display-name"])  (public=\(.["prohibit-public-ip-on-vnic"] | not))\n    \(.id)"'
    printf '\n  ⚠️ 공인 IP 가 붙는 서브넷이어야 합니다(public=true). SSH 로 들어가야 하니까요.\n'
    printf '  경로 전체를 보려면: %s --check-network\n' "$0"
    exit 0
fi

# 外れたブートボリューム — インスタンスが準備中に失敗したり(2026-11-30 アプリノード、docs/107 §3-1)「ブートボリューム保持」で終了すると残る。
# 外れていても課金される(無料ブロックストレージはブート + ブロックの合計 200GB)。**消さない** — 一覧と消すコマンドだけを見せる。
# 判定: 状態が AVAILABLE で、ATTACHED · ATTACHING のブートボリューム接続にその id がない。
if [ "$ACTION" = "list-orphan-volumes" ]; then
    log "떨어진 부트 볼륨 (어느 인스턴스에도 붙지 않음)"
    [ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID 가 필요합니다"
    mapfile -t _ads < <(oci iam availability-domain list --compartment-id "${TENANCY:-$COMPARTMENT}" | jq -r '.data[].name')
    [ "${#_ads[@]}" -gt 0 ] || die "가용성 도메인을 조회하지 못했습니다 — oci CLI 인증을 확인하세요"
    _orphans=0; _total=0; _orphan_gb=0
    for _ad in "${_ads[@]}"; do
        _vols="$(oci bv boot-volume list --compartment-id "$COMPARTMENT" --availability-domain "$_ad" --all)" \
            || die "부트 볼륨 목록을 읽지 못했습니다 ($_ad)"
        _att="$(oci compute boot-volume-attachment list --compartment-id "$COMPARTMENT" --availability-domain "$_ad" --all)" \
            || die "부트 볼륨 연결 목록을 읽지 못했습니다 ($_ad) — 연결을 모르면 붙은 볼륨도 떨어진 것으로 보이므로 멈춥니다"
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
    printf '\n  부트 볼륨 합계 %sGB (무료 블록 스토리지는 부트 + 블록 합계 200GB) · 떨어진 것 %s개 %sGB\n' "$_total" "$_orphans" "$_orphan_gb"
    if [ "$_orphans" -gt 0 ]; then
        printf '\n  이름 · 생성 시각으로 지울 것인지 확인한 뒤 하나씩(확인을 묻는다 — 되돌릴 수 없다):\n'
        printf '    oci bv boot-volume delete --boot-volume-id <위 id>\n'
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
    log "네트워크 경로 점검 — SSH 가 들어갈 수 있는가"
    [ -n "$SUBNET" ] || die "OCI_SUBNET_OCID 가 필요합니다 — 먼저 $0 --list-subnets"

    if ! RAW=$(oci network subnet get --subnet-id "$SUBNET" 2>&1); then
        printf '%s\n' "$RAW" | head -3
        die "서브넷을 읽지 못했습니다: $SUBNET"
    fi
    SUBNET_JSON=$(printf '%s' "$RAW" | jq '.data')

    SUBNET_NAME=$(printf '%s' "$SUBNET_JSON" | jq -r '.["display-name"]')
    info "서브넷: $SUBNET_NAME"

    FAIL=0

    # ── ① 公開 IP が付くか ──────────────────────────────────────────────
    if [ "$(printf '%s' "$SUBNET_JSON" | jq -r '.["prohibit-public-ip-on-vnic"]')" = "true" ]; then
        warn "프라이빗 서브넷입니다 — 공인 IP 가 붙지 않아 SSH 로 들어갈 수 없습니다"
        warn "  VCN 마법사로 만들면 퍼블릭·프라이빗 서브넷이 **둘 다** 생깁니다. 퍼블릭 쪽을 고르세요"
        FAIL=1
    else
        info "퍼블릭 서브넷 — 공인 IP 가 붙습니다"
    fi

    # ── ② ルートテーブルにインターネットゲートウェイがあるか ───────────
    RT_ID=$(printf '%s' "$SUBNET_JSON" | jq -r '.["route-table-id"]')
    if ! RAW=$(oci network route-table get --rt-id "$RT_ID" 2>&1); then
        printf '%s\n' "$RAW" | head -3
        warn "라우트 테이블을 읽지 못했습니다 — 직접 확인하세요"
    else
        IGW=$(printf '%s' "$RAW" | jq -r '
            [.data["route-rules"][]
             | select(.destination == "0.0.0.0/0")
             | select(.["network-entity-id"] | test("internetgateway"))] | length')
        if [ "$IGW" -gt 0 ]; then
            info "라우트 0.0.0.0/0 → 인터넷 게이트웨이"
        else
            warn "0.0.0.0/0 → 인터넷 게이트웨이 라우트가 없습니다"
            warn "  공인 IP 가 붙어도 밖에서 들어올 길이 없습니다. 증상은 **timeout** 입니다"
            warn "  NAT 게이트웨이는 나가는 것만 됩니다 — 들어오려면 IGW 여야 합니다"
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
            warn "보안 리스트를 읽지 못했습니다: $SL"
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
              then "\(.protocol):전체포트"
              else "\(.protocol):\(.["tcp-options"]["destination-port-range"].min)-\(.["tcp-options"]["destination-port-range"].max)"
              end')
        if [ -n "$OPEN" ]; then
            printf '  \033[0;33m·\033[0m %s — 0.0.0.0/0 으로 열린 규칙: %s\n' \
                "$SL_NAME" "$(printf '%s' "$OPEN" | tr '\n' ' ')"
        fi
        # 22(=6:22-22)以外に開いたものがあれば警告する。トンネルを使うのであるべき理由がない。
        EXTRA=$(printf '%s' "$OPEN" | grep -v '^6:22-22$' || true)
        if [ -n "$EXTRA" ]; then
            warn "$SL_NAME: 22번 외에 인터넷으로 열린 규칙이 있습니다"
            warn "  이 프로젝트는 Cloudflare Tunnel 로 들어옵니다 — 80/443/6443 을 열 이유가 없습니다"
            warn "  특히 6443 이 열려 있으면 **k8s API 가 인터넷에 노출**된 것입니다. 지우세요"
        fi
    done

    if [ "$SSH_OK" = "1" ]; then
        info "보안 리스트가 TCP 22 를 허용합니다"
    else
        warn "TCP 22 를 허용하는 인그레스 규칙을 찾지 못했습니다"
        warn "  기본 보안 리스트에는 원래 들어 있습니다 — 지웠다면 다시 넣으세요:"
        warn "    소스 <본인IP>/32 · IP 프로토콜 TCP · 목적지 포트 22"
        warn "  (NSG 로만 허용해 둔 구성이면 이 경고는 오탐입니다)"
        FAIL=1
    fi

    printf '\n'
    if [ "$FAIL" = "0" ]; then
        info "OCI 쪽 경로는 열려 있습니다."
        printf '  그래도 SSH 가 안 되면 인스턴스 **안**의 방화벽입니다 — ops/23 --check 를 돌리세요.\n'
        printf '  증상으로 가릅니다: timeout = OCI 쪽 / Connection refused = 호스트 쪽.\n'
    else
        die "위 항목을 고치기 전에는 SSH 로 들어갈 수 없습니다"
    fi
    exit 0
fi

# ---------------------------------------------------------------- 点検

[ -n "$COMPARTMENT" ] || die "OCI_COMPARTMENT_OCID 가 필요합니다 (--list-subnets 도움말 참고)"
[ -n "$SUBNET" ]      || die "OCI_SUBNET_OCID 가 필요합니다 — ops/26-oci-launch-retry.sh --list-subnets"
[ -n "$IMAGE" ]       || die "OCI_IMAGE_OCID 가 필요합니다 — ops/26-oci-launch-retry.sh --list-images"
[ -f "$SSH_KEY" ]     || die "SSH 공개키가 없습니다: $SSH_KEY
    만들려면: ssh-keygen -t ed25519 -f ~/.ssh/oci -C oci  →  OCI_SSH_PUBLIC_KEY=~/.ssh/oci.pub"

# AD の一覧を受け取っておく。AD は**作成リクエストで選ぶ値**なので(すでに作ったインスタンスは移せ
# ない)試行ごとに別の AD を使え、AD が複数あれば容量も AD ごとに違う。
#
# ⚠️ ただし**ほとんどのリージョンは AD がひとつしかない。** 3つあるのはアッシュバーン・フェニックス・フランクフルト・
#    ロンドンくらいで、東京・大阪・ソウルはすべて単一 AD だ。そうしたリージョンでは下の巡回が
#    要素1個のリストを回す **no-op** だ — 害はないが、これを「解決策」として期待してはいけない。
mapfile -t ADS < <(oci iam availability-domain list --compartment-id "${TENANCY:-$COMPARTMENT}" \
                     | jq -r '.data[].name')
[ "${#ADS[@]}" -gt 0 ] || die "가용성 도메인을 조회하지 못했습니다 — oci CLI 인증을 확인하세요"

# フォールトドメイン(FD)は**わざと指定しない。** 指定すると OCI が探す範囲を狭めるだけなので
# 容量確保に不利だ。空にしておけば OCI が余裕のある FD を自分で選ぶ。

log "설정"
info "shape      : $SHAPE  ($OCPUS OCPU / ${MEMORY_GB}GB)"
info "부트볼륨   : ${BOOT_GB}GB"
info "이름       : $DISPLAY_NAME"
info "SSH 공개키 : $SSH_KEY"
info "AD ${#ADS[@]}개: ${ADS[*]}"
if [ "${#ADS[@]}" -eq 1 ]; then
    warn "이 리전은 AD 가 하나뿐입니다 — AD 순회는 효과가 없습니다(도쿄·오사카·서울 등)."
    warn "  여기서 통하는 것은 **시간**뿐입니다. 용량이 열릴 때까지 계속 두드리거나,"
    warn "  Pay As You Go 로 업그레이드하는 두 가지입니다."
fi
info "재시도 간격: ${INTERVAL}초"

if [ "$ACTION" = "check" ]; then
    printf '\n  설정만 확인했습니다 (--check). 실제로 만들려면 옵션 없이 실행하세요.\n'
    printf '  ⚠️ %s OCPU / %sGB 를 요청합니다. Always Free A1 한도는 계정 전체 합계이고\n' "$OCPUS" "$MEMORY_GB"
    printf '     **테넌시마다 2 OCPU/12GB 또는 4 OCPU/24GB** 입니다(축소 이후에도 4/24 인 계정이 있습니다).\n'
    printf '     기존 A1 인스턴스가 있으면 LimitExceeded 가 나고, 재시도로 해결되지 않습니다.\n'
    printf '     4/24 를 아직 안 써 봤다면: OCI_OCPUS=4 OCI_MEMORY_GB=24 %s\n\n' "$0"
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
    log "실행될 명령 (첫 AD 기준)"
    printf '  oci compute instance launch \\\n    --compartment-id %s \\\n    --availability-domain %s \\\n' \
        "$COMPARTMENT" "${ADS[0]}"
    printf '    --shape %s --shape-config {"ocpus":%s,"memoryInGBs":%s} \\\n' "$SHAPE" "$OCPUS" "$MEMORY_GB"
    printf '    --image-id %s --subnet-id %s \\\n' "$IMAGE" "$SUBNET"
    printf '    --assign-public-ip true --boot-volume-size-in-gbs %s \\\n' "$BOOT_GB"
    printf '    --display-name %s --ssh-authorized-keys-file %s\n\n' "$DISPLAY_NAME" "$SSH_KEY"
    exit 0
fi

log "발사 — 잡힐 때까지 재시도합니다 (Ctrl-C 로 중단)"
printf '  tmux/screen 안에서 돌리면 SSH 가 끊겨도 계속됩니다.\n'

START=$(date +%s)
attempt=0

while :; do
    attempt=$((attempt + 1))
    AD="${ADS[$(( (attempt - 1) % ${#ADS[@]} ))]}"

    ERR=$(launch_cmd "$AD" 2>&1 >/tmp/oci-launch-$$.json) && {
        ELAPSED=$(( $(date +%s) - START ))
        log "성공 — ${attempt}회 시도, ${ELAPSED}초 경과"
        IP=$(oci compute instance list-vnics --instance-id \
                "$(jq -r '.data.id' /tmp/oci-launch-$$.json)" 2>/dev/null \
             | jq -r '.data[0]["public-ip"]' || echo "?")
        info "AD    : $AD"
        info "공인IP: $IP"
        rm -f /tmp/oci-launch-$$.json
        cat <<EOF

  ────────────────────────────────────────────────────────────────────────
   다음 단계 (docs/33 §5)

     ssh ubuntu@$IP
     scp ops/23-oci-ampere-bootstrap.sh ubuntu@$IP:~/
     ssh ubuntu@$IP 'sudo bash 23-oci-ampere-bootstrap.sh --check'

   ⚠️ Security List 인그레스는 **22번만** 열어 두세요. 80/443 은 필요 없습니다 —
      Cloudflare Tunnel 로 들어옵니다(docs/31).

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
            die "생성 요청은 받아들여졌지만 VM 이 RUNNING 이 되지 못했습니다 (${attempt}회차) — **재시도하지 않습니다.**

    인스턴스: ${ID:-'(응답에 id 없음 — 콘솔 Compute → Instances 에서 이름 $DISPLAY_NAME)'}
    마지막 상태: ${STATE:-?}

    1) 콘솔에서 그 인스턴스의 상태를 봅니다. PROVISIONING 이면 몇 분 더 기다려 보고,
       TERMINATED 면 지울 수 없습니다(회색) — 목록에서 저절로 사라집니다.
    2) Block Storage → Boot Volumes 에 떨어진(Available) 부트 볼륨이 남았는지 봅니다.
       떨어져 있어도 요금이 나옵니다(무료 블록 스토리지는 합계 200GB) — 이름 · 생성 시각으로
       그 인스턴스의 것인지 확인한 뒤 Terminate.
    3) 다시 돌리려면 같은 명령. A1 이 계속 안 잡히면 x86 대안(docs/107 §3-1):
         OCI_SHAPE=VM.Standard.E5.Flex OCI_OCPUS=2 OCI_MEMORY_GB=24 OCI_IMAGE_OCID=<x86_64 이미지> $0"
            ;;
        *"Out of host capacity"*|*OutOfCapacity*|*"out of capacity"*)
            printf '\r  [%3d회] %s  용량 없음 — %s 후 재시도   ' \
                "$attempt" "$(date +%H:%M:%S)" "${INTERVAL}s"
            ;;
        *TooManyRequests*|*"429"*)
            warn "요청이 너무 잦습니다 — 간격을 2배로 늘립니다 (${INTERVAL} → $((INTERVAL * 2))초)"
            INTERVAL=$((INTERVAL * 2))
            ;;
        *LimitExceeded*|*QuotaExceeded*|*"exceed"*)
            rm -f /tmp/oci-launch-$$.json
            die "한도 초과입니다 — **재시도해도 되지 않습니다.**

    $(printf '%s' "$ERR" | head -3)

    Always Free A1 한도는 계정 전체 합계이고, **테넌시마다 2 OCPU/12GB 또는
    4 OCPU/24GB** 입니다(2026-06-15 축소 이후에도 4/24 인 계정이 있습니다).
    지금 요청: ${OCPUS} OCPU / ${MEMORY_GB}GB

    이미 A1 인스턴스가 있다면 지우거나, 이번 요청을 줄이세요:
        OCI_OCPUS=1 OCI_MEMORY_GB=6 $0

    반대로 4/24 를 아직 안 써 봤다면 한 번 시도해 볼 만합니다 — 안 되면 여기서
    바로 멈추므로 비용이 없습니다:
        OCI_OCPUS=4 OCI_MEMORY_GB=24 $0"
            ;;
        *NotAuthenticated*|*NotAuthorized*|*"401"*|*"403"*)
            rm -f /tmp/oci-launch-$$.json
            die "인증/권한 오류입니다 — 재시도로 해결되지 않습니다.

    $(printf '%s' "$ERR" | head -3)

    oci setup config 를 다시 확인하세요."
            ;;
        *)
            warn "예상치 못한 오류 (${attempt}회차):"
            printf '%s\n' "$ERR" | head -5 | sed 's/^/      /'
            warn "  재시도는 계속합니다. 같은 오류가 반복되면 Ctrl-C 로 멈추세요."
            ;;
    esac

    if [ "$MAX_ATTEMPTS" -gt 0 ] && [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
        rm -f /tmp/oci-launch-$$.json
        die "$MAX_ATTEMPTS 회 시도했지만 실패했습니다."
    fi

    # 同じ秒に集中しないよう、少しジッターを与える。
    sleep $(( INTERVAL + RANDOM % 15 ))
done
