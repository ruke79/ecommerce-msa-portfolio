#!/usr/bin/env bash
#
# OCI Ampere A1(arm64) インスタンスに k3s を載せる。
#
# 対象: Oracle Cloud Always Free の Ampere A1 (arm64)。
#
# ⚠️ **上限はテナンシーごとに違う。** 2026-06-15 付で Always Free Ampere の上限が
#    4 OCPU/24GB → 2 OCPU/12GB に縮小されたと告知なしにドキュメントだけ変わったが、実際には
#    4 OCPU/24GB がそのまま確保できるアカウントがある。このスクリプトが `nproc` で確認してくれる。
#
#    CPU リクエストの合計 (docs/32 §2):
#
#                                                                  4 OCPU  2 OCPU
#      prod(HPA min=2) + クラスター内インフラ 5 種   5,950m/10,048Mi   🔴      🔴
#      **k8s-overlays/external** すべて 1 レプリカ   3,550m/ 6,592Mi   ✅      🔴
#      **k8s-overlays/oci** + Kafka·Redis(ES 除く)  1,120m/ 4,032Mi   ✅      ✅
#
#    (2026-09: saga-projection と config-server が加わり external はそれぞれ +100m/384Mi、
#     oci はそれぞれ +60m/256Mi。saga-projection は external オーバーレイが 1 レプリカに固定する —
#     マニフェストの既定値は 2 だ。config-server はマニフェスト自体が 1 だ。)
#
#    受け取ったサイズによってオーバーレイが分かれる。4 OCPU なら external、2 OCPU なら oci だ
#    (oci は external を継承してさらに絞ったものなので 4 OCPU で使ってもよい。逆はだめだ)。
#
#    **どちらでも k8s/70-autoscaling.yaml は適用しない** — prod の HPA は min=2 なので
#    11 サービスが 5,300m になり 4 OCPU も超える(replicas フィールドがなければ既定値 1)。
#    ⚠️ レプリカ 1 では、このリポジトリがレプリカ 2 で見つけてきた並行性バグを再現できない
#       (docs/31 §3)。4 OCPU なら余裕で主要な 2 つほどだけ手で 2 レプリカに上げてみられる。
#       2 OCPU なら ops/12-staging-rehearsal.sh で Linux 上で別途確認すること。
#
# ⚠️ **インスタンスの上で直接実行する。** ローカルからリモートで動くスクリプトではない。
#
#   scp ops/23-oci-ampere-bootstrap.sh <ユーザー>@<公開IP>:~/
#   ssh <ユーザー>@<公開IP> 'sudo bash 23-oci-ampere-bootstrap.sh'
#
#   既定のユーザーはイメージごとに違う: Ubuntu は `ubuntu`、**Oracle Linux は `opc`**。
#   root では直接入れない(どちらのイメージも `PermitRootLogin` が塞がれている)。
#
# ── どのイメージを選ぶか ──────────────────────────────────────────
#
#   **Oracle Linux 9 (aarch64)** を勧める。3 つとも動くが OCI の中でだけ差が出る:
#
#     Oracle Linux 9  プラットフォームイメージ(コンソールに常にある)、oci-utils·cloud-init 内蔵、2032 まで
#     Rocky Linux 9   技術的には同等だが OCI ではマーケットプレイスのイメージ — OCID を別途探す必要がある
#     CentOS          **選択肢ではない。** CentOS Linux は 2024-06 で EOL、残る Stream はローリング
#     Ubuntu          よく動くが東京リージョンで A1 のイメージ一覧に出ない場合が報告されている
#
#   ⚠️ イメージを替えても `Out of host capacity` は解決しない — 容量はイメージと無関係だ
#      (ops/26 参照)。イメージの選択は容量問題とは別だ。
#
#   ⚠️ OL8 ではなく **OL9** を使うこと。OL8 は cgroup v1 が既定なので k3s が v2 を使えない。
#
#   このスクリプトは Ubuntu(iptables + netfilter-persistent)と RHEL 系(firewalld + SELinux)の
#   両方を扱う。
#
# ══════════════════════════════════════════════════════════════════════════
#  ⚠️ OCI で k3s が壊れる最もよくある理由 — このスクリプトが扱うもの
# ══════════════════════════════════════════════════════════════════════════
#
# OCI の Ubuntu·Oracle Linux イメージは**インスタンスの中に iptables の REJECT ルールをあらかじめ入れて
# ある。** 22 番以外のほぼすべての入力を塞ぎ、それが Pod ネットワーク(CNI)まで塞ぐ。
# 症状は見当違いの形で現れる — Pod は Running なのに互いに通信できず、CoreDNS が
# CrashLoopBackOff を繰り返し、`kubectl exec` がタイムアウトする。「k3s がおかしい」ように見えるが
# 原因はファイアウォールだ。
#
# 2 つ目は **Security List / NSG** だ。これはインスタンスの外(コンソール)なのでスクリプトは手を出せない。
# ただしこのプロジェクトは Cloudflare Tunnel で入ってくるので(ops/24)**インバウンドを開ける必要がない。**
# 22 番(SSH)さえあればよい。それがトンネルを使う最大の理由だ。
#
# ══════════════════════════════════════════════════════════════════════════
#
# 使い方:
#   sudo bash ops/23-oci-ampere-bootstrap.sh
#   sudo bash ops/23-oci-ampere-bootstrap.sh --check     # 診断だけ、変更なし
#
set -euo pipefail

CHECK_ONLY=0
K3S_VERSION="${K3S_VERSION:-v1.30.4+k3s1}"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --check) CHECK_ONLY=1; shift ;;
        -h|--help) sed -n '2,45p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "알 수 없는 옵션: $1" ;;
    esac
done

[ "$(id -u)" = "0" ] || die "root 로 실행하세요: sudo bash $0"

# ---------------------------------------------------------------- 1. 環境確認

log "1/6  환경 확인"

ARCH="$(uname -m)"
case "$ARCH" in
    aarch64|arm64) info "아키텍처: $ARCH (Ampere A1)" ;;
    x86_64) warn "아키텍처가 $ARCH 입니다 — Ampere 가 아닙니다. 계속 진행은 됩니다" ;;
    *) die "지원하지 않는 아키텍처: $ARCH" ;;
esac

CPUS=$(nproc)
MEM_GB=$(( $(grep MemTotal /proc/meminfo | awk '{print $2}') / 1024 / 1024 ))
info "CPU ${CPUS}코어 / 메모리 ${MEM_GB}GB"

# ディストリビューションを判別する。下のファイアウォール·SELinux の処理が系統ごとにまったく違うからだ。
#   Ubuntu/Debian : iptables ルールファイル + netfilter-persistent、SELinux なし
#   RHEL 系       : firewalld + SELinux enforcing (Oracle Linux·Rocky·AlmaLinux)
OS_ID=""; OS_VER=""; OS_NAME="unknown"
if [ -r /etc/os-release ]; then
    # shellcheck disable=SC1091
    . /etc/os-release
    OS_ID="${ID:-}"; OS_VER="${VERSION_ID:-}"; OS_NAME="${PRETTY_NAME:-$OS_ID}"
fi
case "$OS_ID" in
    ol|rocky|almalinux|rhel|centos|fedora) OS_FAMILY="rhel" ;;
    ubuntu|debian)                         OS_FAMILY="debian" ;;
    *)                                     OS_FAMILY="unknown" ;;
esac
info "배포판: $OS_NAME (계열: $OS_FAMILY)"
[ "$OS_FAMILY" = "unknown" ] && \
    warn "배포판을 알아내지 못했습니다 — 방화벽·SELinux 처리를 건너뛸 수 있습니다"

# OL8/Rocky8 は cgroup v1 が既定だ。k3s は v2 を期待する。
if [ ! -f /sys/fs/cgroup/cgroup.controllers ]; then
    warn "cgroup v2 통합 계층이 보이지 않습니다 — k3s 의 메모리·CPU 제한이 헐거워집니다"
    case "$OS_FAMILY" in
        rhel) warn "  OL8 / Rocky 8 이면 기본이 v1 입니다. **9 로 다시 만드는 것**이 답입니다" ;;
        *)    warn "  컨테이너 안에서 이 스크립트를 돌리면 여기서 오탐이 납니다(실제 VM 에서 확인하세요)" ;;
    esac
fi

# ── このマシンに合うオーバーレイを選んでやる ────────────────────────────────
#
# 上限がテナンシーごとに違うので(4 OCPU/24GB または 2 OCPU/12GB)ドキュメントだけ見て選べない。
# 実際のコア数で判定する。リクエスト合計は docs/32 §2:
#
#   external  3,550m / 6,592Mi     oci  1,120m / 4,032Mi
#
# oci は external を継承してさらに絞ったものなので 4 OCPU で使ってもよい。逆はだめだ。
if [ "$CPUS" -ge 4 ]; then
    OVERLAY="k8s-overlays/external"
    info "권장 오버레이: $OVERLAY  (요청 3,550m — ${CPUS}코어에 들어갑니다)"
    info "  더 조이고 싶으면 k8s-overlays/oci 를 써도 됩니다(1,120m)"
elif [ "$CPUS" -ge 2 ]; then
    OVERLAY="k8s-overlays/oci"
    info "권장 오버레이: $OVERLAY  (요청 1,120m)"
    warn "  external(3,550m)은 ${CPUS}코어에 들어가지 않습니다"
else
    OVERLAY="k8s-overlays/oci"
    warn "CPU ${CPUS}코어 — 가장 조인 $OVERLAY 도 요청 합계가 1,120m 입니다"
fi
warn "어느 쪽이든 k8s/70-autoscaling.yaml 은 적용하지 마세요 (HPA min=2 → 5,300m)"

# 実際の使用量(Java サービス 13 個 + Kafka)は 8GB 前後だ。リクエスト合計よりこちらが本当の制約だ。
if [ "$MEM_GB" -lt 10 ]; then
    warn "메모리 ${MEM_GB}GB — 자바 서비스 13개 + Kafka 의 실사용이 8GB 안팎이라 빠듯합니다"
fi

# ---------------------------------------------------------------- 2. ファイアウォール

log "2/6  iptables 규칙 점검 (OCI 의 대표적 함정)"

# OCI イメージは INPUT チェーンの末尾に REJECT を置く。これをそのままにすると CNI トラフィックが塞がれる。
#
# ⚠️ `iptables` コマンドがないとこの検査は「ルール 0 個」を返す — **ないことと見えなかったことは違う。**
#    最小インストールの Oracle Linux イメージがまさにこのケースで、ルールがしっかりあるのに通ったと
#    報告しうる。だからコマンドの有無を先に分ける。
IPTABLES_SEEN=1
if ! command -v iptables >/dev/null 2>&1; then
    IPTABLES_SEEN=0
    REJECT_RULES=0
    warn "iptables 명령이 없어 규칙을 확인하지 못했습니다 — 통과가 아니라 **미확인**입니다"
    case "$OS_FAMILY" in
        rhel)   warn "  확인하려면: dnf install -y iptables-nft 후 다시 실행" ;;
        debian) warn "  확인하려면: apt-get install -y iptables 후 다시 실행" ;;
    esac
    warn "  아래 firewalld 점검은 그대로 진행됩니다(RHEL 계열은 보통 이쪽이 원인입니다)"
else
REJECT_RULES=$(iptables -L INPUT -n --line-numbers 2>/dev/null | grep -c "REJECT" || true)
fi
if [ "$REJECT_RULES" -gt 0 ]; then
    warn "INPUT 체인에 REJECT 규칙 ${REJECT_RULES}개 — k3s 파드 네트워크를 막습니다"
    if [ "$CHECK_ONLY" = "0" ]; then
        # ルールを丸ごと消さない。**k3s が使う帯域だけを明示的に許可**し、
        # 残りはそのままにする — REJECT を全部取り払うとインスタンスがそのまま晒される。
        #
        # 10.42.0.0/16  Pod CIDR (k3s 既定)
        # 10.43.0.0/16  サービス CIDR (k3s 既定)
        for cidr in 10.42.0.0/16 10.43.0.0/16; do
            iptables -C INPUT -s "$cidr" -j ACCEPT 2>/dev/null \
                || iptables -I INPUT 1 -s "$cidr" -j ACCEPT
            info "허용: $cidr"
        done
        # cni0/flannel インターフェースから来るものも許可。
        iptables -C INPUT -i cni0 -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -i cni0 -j ACCEPT 2>/dev/null || true
        iptables -C FORWARD -s 10.42.0.0/16 -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -s 10.42.0.0/16 -j ACCEPT
        iptables -C FORWARD -d 10.42.0.0/16 -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -d 10.42.0.0/16 -j ACCEPT
        info "FORWARD 체인에 파드 CIDR 허용"

        # 再起動後も残るように保存する。これを忘れると「昨日は動いたのに」になる。
        if command -v netfilter-persistent >/dev/null 2>&1; then
            netfilter-persistent save >/dev/null 2>&1 && info "netfilter-persistent 로 저장"
        elif command -v iptables-save >/dev/null 2>&1 && [ -d /etc/iptables ]; then
            iptables-save > /etc/iptables/rules.v4 && info "/etc/iptables/rules.v4 에 저장"
        else
            warn "규칙을 영구 저장하지 못했습니다 — 재부팅하면 사라집니다."
            case "$OS_FAMILY" in
                debian) warn "  apt-get install -y iptables-persistent 후 다시 실행하세요" ;;
                rhel)   warn "  RHEL 계열은 보통 firewalld 가 방화벽을 소유합니다(아래 참조)."
                        warn "  굳이 raw iptables 를 남기려면:"
                        warn "    dnf install -y iptables-services && systemctl enable --now iptables"
                        warn "    service iptables save" ;;
                *)      warn "  iptables-save 결과를 부팅 시 복원하도록 직접 설정하세요" ;;
            esac
        fi
    fi
elif [ "$IPTABLES_SEEN" = "1" ]; then
    info "차단 규칙 없음"
fi

# Oracle Linux は firewalld を使う。有効なら同じ問題が起きる。
if systemctl is-active --quiet firewalld 2>/dev/null; then
    warn "firewalld 가 켜져 있습니다 — k3s 와 충돌합니다"
    if [ "$CHECK_ONLY" = "0" ]; then
        # 無効にする代わりに Pod の帯域を trusted ゾーンに入れる。
        firewall-cmd --permanent --zone=trusted --add-source=10.42.0.0/16 >/dev/null
        firewall-cmd --permanent --zone=trusted --add-source=10.43.0.0/16 >/dev/null
        firewall-cmd --reload >/dev/null
        info "firewalld trusted 존에 파드·서비스 CIDR 추가"
    fi
fi

# ---------------------------------------------------------------- 2b. SELinux
#
# RHEL 系(Oracle Linux·Rocky·AlmaLinux)は SELinux が **enforcing** で出てくる。
# ポリシーなしで k3s を載せるとインストールは成功するがコンテナの作成が拒否され、ログには
# `permission denied` だけが残ってファイアウォールの問題のように見える。原因はファイアウォールではなくポリシーだ。
#
# ここでやることは**無効にすることではなくポリシーを入れること**だ。`setenforce 0` もできるにはできるが
# 再起動すると戻り、何よりディストリビューションが与える隔離を丸ごと捨てる選択だ。
#
#   container-selinux  コンテナランタイム用の基本ポリシー(ディストリビューションのリポジトリにある)
#   k3s-selinux        k3s 専用ポリシー(get.k3s.io が rancher リポジトリを追加してインストールする)

SELINUX_MODE="$(getenforce 2>/dev/null || echo "N/A")"
[ "$SELINUX_MODE" = "N/A" ] || log "2b/6  SELinux 정책 (RHEL 계열)"
if [ "$SELINUX_MODE" = "Enforcing" ]; then
    warn "SELinux 가 enforcing 입니다 — 정책 없이는 k3s 컨테이너 생성이 거부됩니다"
    if [ "$CHECK_ONLY" = "0" ]; then
        if rpm -q container-selinux >/dev/null 2>&1; then
            info "container-selinux 이미 설치됨"
        elif command -v dnf >/dev/null 2>&1 && dnf install -y container-selinux >/dev/null 2>&1; then
            info "container-selinux 설치"
        else
            warn "container-selinux 설치 실패 — k3s 설치가 정책을 못 넣을 수 있습니다"
        fi
        # k3s-selinux は下の get.k3s.io が勝手にインストールする。インストール後に 4/6 で確認する。
    fi
elif [ "$SELINUX_MODE" != "N/A" ]; then
    info "SELinux: $SELINUX_MODE (정책 처리 불필요)"
fi

if [ "$CHECK_ONLY" = "1" ]; then
    log "--check — 진단만 하고 끝냅니다"
    exit 0
fi

# ---------------------------------------------------------------- 3. カーネル·システム

log "3/6  커널 파라미터"

# Elasticsearch が要求する。ないとブートストラップチェックで即座に落ちる
# ("max virtual memory areas vm.max_map_count [65530] is too low").
cat > /etc/sysctl.d/99-k3s-ecommerce.conf <<'EOF'
# Elasticsearch のブートストラップチェックを通すため
vm.max_map_count = 262144
# コネクションの多いサービス(ゲートウェイ·Kafka)でポートの枯渇を防ぐ
net.ipv4.ip_local_port_range = 10240 65535
# コンテナが多く、既定値では inotify の監視数が足りない
fs.inotify.max_user_watches = 524288
fs.inotify.max_user_instances = 512
EOF
sysctl -p /etc/sysctl.d/99-k3s-ecommerce.conf >/dev/null
info "vm.max_map_count=262144 (ES 필수), inotify 상향"

# ---------------------------------------------------------------- 4. k3s

log "4/6  k3s 설치"

if command -v k3s >/dev/null 2>&1; then
    info "이미 설치됨: $(k3s --version | head -1)"
else
    # --write-kubeconfig-mode 644 : sudo なしで kubectl を使うため
    # traefik は**無効にしない** — 60-ingress.yaml と Cloudflare Tunnel がこれを使う
    # --disable servicelb : トンネルで入ってくるので LoadBalancer タイプは不要だ。
    #                       有効にしておくと klipper-lb Pod が 80/443 を取ろうとして失敗する
    #
    # metrics-server は**無効にしない** — prod オーバーレイの HPA がこれを使う。k3s は既定で
    # 含むので何もしなければ有効だ(`--disable metrics-server=false` のような文法はない)。
    #
    # イメージ GC の閾値を下げた理由: 無料枠のブートボリュームが小さく(既定 50GB)イメージが何度か
    # 溜まるとディスクが埋まる。ディスクが埋まると kubelet が Pod を evict し始める。
    curl -sfL https://get.k3s.io | \
        INSTALL_K3S_VERSION="$K3S_VERSION" \
        INSTALL_K3S_EXEC="server \
            --write-kubeconfig-mode 644 \
            --disable servicelb \
            --kubelet-arg=image-gc-high-threshold=70 \
            --kubelet-arg=image-gc-low-threshold=50" \
        sh - || die "k3s 설치 실패"
    info "k3s $K3S_VERSION 설치"
fi

# インストールスクリプトがポリシーを実際に入れたかを確認する。「インストールが成功した」と「ポリシーが入った」は
# 別のことで、食い違うと症状が Pod の段階になって初めて現れる。
if [ "$SELINUX_MODE" = "Enforcing" ]; then
    if rpm -q k3s-selinux >/dev/null 2>&1; then
        info "k3s-selinux 정책 확인"
    else
        warn "SELinux 가 enforcing 인데 k3s-selinux 정책이 없습니다."
        warn "  파드가 Running 인데 컨테이너가 permission denied 로 죽으면 이게 원인입니다."
        warn "  둘 중 하나를 고르세요:"
        warn "    ① 정책을 넣는다(권장): dnf install -y k3s-selinux && systemctl restart k3s"
        warn "    ② 끈다(권장하지 않음): setenforce 0 && /etc/selinux/config 에서 permissive"
    fi
fi

# 準備できるまで待つ。すぐに kubectl を叩くとまだ API が起動していない。
for i in $(seq 1 60); do
    k3s kubectl get nodes >/dev/null 2>&1 && break
    sleep 2
done
k3s kubectl get nodes >/dev/null 2>&1 || die "k3s API 가 뜨지 않았습니다: journalctl -u k3s -n 50"
info "노드: $(k3s kubectl get nodes --no-headers | awk '{print $1, $2}')"

# ---------------------------------------------------------------- 5. 検証

log "5/6  파드 네트워크 검증 (방화벽이 제대로 열렸는지)"

# CoreDNS が起動するかが最も早い判定だ。ファイアウォールが塞いでいればここで CrashLoopBackOff だ。
for i in $(seq 1 60); do
    ready=$(k3s kubectl -n kube-system get deploy coredns -o jsonpath='{.status.readyReplicas}' 2>/dev/null || echo 0)
    [ "${ready:-0}" -ge 1 ] && break
    sleep 5
done
if [ "${ready:-0}" -ge 1 ]; then
    info "CoreDNS 정상 — 파드 네트워크가 열려 있습니다"
else
    warn "CoreDNS 가 준비되지 않았습니다. 순서대로 확인하세요:"
    warn "  k3s kubectl -n kube-system get pods"
    warn "  iptables -L INPUT -n --line-numbers"
    if [ "$OS_FAMILY" = "rhel" ]; then
        warn "  firewall-cmd --zone=trusted --list-sources        # 파드·서비스 CIDR 이 있는지"
        warn "  getenforce && rpm -q k3s-selinux                  # enforcing 인데 정책이 없으면 그게 원인"
        warn "  ausearch -m avc -ts recent                        # SELinux 거부 로그"
    fi
fi

# ---------------------------------------------------------------- 6. 仕上げ

log "6/6  완료"

cat <<EOF

  kubeconfig : /etc/rancher/k3s/k3s.yaml
  로컬에서 쓰려면:

    scp <사용자>@<공인IP>:/etc/rancher/k3s/k3s.yaml ~/.kube/oci-config
    sed -i '' 's/127.0.0.1/<공인IP>/' ~/.kube/oci-config    # macOS
    export KUBECONFIG=~/.kube/oci-config

  ⚠️ 그러려면 6443 을 Security List 에 열어야 합니다. 열기 싫으면 SSH 터널을 쓰세요:

    ssh -L 6443:127.0.0.1:6443 <사용자>@<공인IP>    # Ubuntu は ubuntu、Oracle Linux は opc

  다음 단계:

    1. 이미지 빌드 — **이 인스턴스 위에서** 돌리면 arm64 네이티브라 에뮬레이션이 없습니다
         ./ops/19-build-images.sh --platform linux/arm64 --registry <레지스트리> --push

    2. 시크릿 주입 (docs/13)
         kubectl apply -f k8s/20-secret.yaml

    3. 배포 — 이 박스(${CPUS} OCPU / ${MEM_GB}GB)에 맞는 오버레이
         kubectl apply -k $OVERLAY

         ⚠️ k8s/70-autoscaling.yaml 은 **적용하지 마세요** (HPA min=2 → 5,300m).
            예전에는 이 자리에 경고 바로 밑에 그 명령이 적혀 있었습니다. 3번 항목을
            통째로 복사하면 경고까지 같이 복사되지만 실행되는 것은 명령뿐이라,
            "지워도 배포하면 되살아나는 HPA" 로 나타났습니다. 그래서 뺐습니다.
            여러 노드 클러스터에서만 k8s/README 를 보고 따로 적용하세요.

    4. 외부 노출 — 인바운드 포트를 열지 않고
         ./ops/24-cloudflare-tunnel.sh --hostname shop.example.com

EOF
