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
        *) die "不明なオプション: $1" ;;
    esac
done

[ "$(id -u)" = "0" ] || die "root で実行してください: sudo bash $0"

# ---------------------------------------------------------------- 1. 環境確認

log "1/6  環境の確認"

ARCH="$(uname -m)"
case "$ARCH" in
    aarch64|arm64) info "アーキテクチャ: $ARCH (Ampere A1)" ;;
    x86_64) warn "アーキテクチャが $ARCH です — Ampere ではありません。続行はできます" ;;
    *) die "対応していないアーキテクチャ: $ARCH" ;;
esac

CPUS=$(nproc)
MEM_GB=$(( $(grep MemTotal /proc/meminfo | awk '{print $2}') / 1024 / 1024 ))
info "CPU ${CPUS} コア / メモリ ${MEM_GB}GB"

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
info "ディストリビューション: $OS_NAME (系統: $OS_FAMILY)"
[ "$OS_FAMILY" = "unknown" ] && \
    warn "ディストリビューションを判別できませんでした — ファイアウォール・SELinux の処理を飛ばすことがあります"

# OL8/Rocky8 は cgroup v1 が既定だ。k3s は v2 を期待する。
if [ ! -f /sys/fs/cgroup/cgroup.controllers ]; then
    warn "cgroup v2 の統合階層が見えません — k3s のメモリ・CPU 制限が緩くなります"
    case "$OS_FAMILY" in
        rhel) warn "  OL8 / Rocky 8 なら既定が v1 です。**9 で作り直すこと**が答えです" ;;
        *)    warn "  コンテナの中でこのスクリプトを回すとここで誤検知が出ます(実際の VM で確認してください)" ;;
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
    info "推奨オーバーレイ: $OVERLAY  (要求 3,550m — ${CPUS} コアに収まります)"
    info "  もっと絞りたければ k8s-overlays/oci を使っても構いません(1,120m)"
elif [ "$CPUS" -ge 2 ]; then
    OVERLAY="k8s-overlays/oci"
    info "推奨オーバーレイ: $OVERLAY  (要求 1,120m)"
    warn "  external(3,550m)は ${CPUS} コアに収まりません"
else
    OVERLAY="k8s-overlays/oci"
    warn "CPU ${CPUS} コア — 一番絞った $OVERLAY でも要求の合計が 1,120m です"
fi
warn "どちらにしても k8s/70-autoscaling.yaml は適用しないでください (HPA min=2 → 5,300m)"

# 実際の使用量(Java サービス 13 個 + Kafka)は 8GB 前後だ。リクエスト合計よりこちらが本当の制約だ。
if [ "$MEM_GB" -lt 10 ]; then
    warn "メモリ ${MEM_GB}GB — Java サービス 13 個 + Kafka の実使用が 8GB 前後なので余裕がありません"
fi

# ---------------------------------------------------------------- 2. ファイアウォール

log "2/6  iptables ルールの点検 (OCI の代表的な落とし穴)"

# OCI イメージは INPUT チェーンの末尾に REJECT を置く。これをそのままにすると CNI トラフィックが塞がれる。
#
# ⚠️ `iptables` コマンドがないとこの検査は「ルール 0 個」を返す — **ないことと見えなかったことは違う。**
#    最小インストールの Oracle Linux イメージがまさにこのケースで、ルールがしっかりあるのに通ったと
#    報告しうる。だからコマンドの有無を先に分ける。
IPTABLES_SEEN=1
if ! command -v iptables >/dev/null 2>&1; then
    IPTABLES_SEEN=0
    REJECT_RULES=0
    warn "iptables コマンドがないのでルールを確認できませんでした — 通過ではなく **未確認**です"
    case "$OS_FAMILY" in
        rhel)   warn "  確認するには: dnf install -y iptables-nft の後もう一度実行" ;;
        debian) warn "  確認するには: apt-get install -y iptables の後もう一度実行" ;;
    esac
    warn "  下の firewalld の点検はそのまま進みます(RHEL 系は普通こちらが原因です)"
else
REJECT_RULES=$(iptables -L INPUT -n --line-numbers 2>/dev/null | grep -c "REJECT" || true)
fi
if [ "$REJECT_RULES" -gt 0 ]; then
    warn "INPUT チェーンに REJECT ルール ${REJECT_RULES} 個 — k3s の Pod ネットワークを塞ぎます"
    if [ "$CHECK_ONLY" = "0" ]; then
        # ルールを丸ごと消さない。**k3s が使う帯域だけを明示的に許可**し、
        # 残りはそのままにする — REJECT を全部取り払うとインスタンスがそのまま晒される。
        #
        # 10.42.0.0/16  Pod CIDR (k3s 既定)
        # 10.43.0.0/16  サービス CIDR (k3s 既定)
        for cidr in 10.42.0.0/16 10.43.0.0/16; do
            iptables -C INPUT -s "$cidr" -j ACCEPT 2>/dev/null \
                || iptables -I INPUT 1 -s "$cidr" -j ACCEPT
            info "許可: $cidr"
        done
        # cni0/flannel インターフェースから来るものも許可。
        iptables -C INPUT -i cni0 -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -i cni0 -j ACCEPT 2>/dev/null || true
        iptables -C FORWARD -s 10.42.0.0/16 -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -s 10.42.0.0/16 -j ACCEPT
        iptables -C FORWARD -d 10.42.0.0/16 -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -d 10.42.0.0/16 -j ACCEPT
        info "FORWARD チェーンに Pod CIDR を許可"

        # 再起動後も残るように保存する。これを忘れると「昨日は動いたのに」になる。
        if command -v netfilter-persistent >/dev/null 2>&1; then
            netfilter-persistent save >/dev/null 2>&1 && info "netfilter-persistent で保存"
        elif command -v iptables-save >/dev/null 2>&1 && [ -d /etc/iptables ]; then
            iptables-save > /etc/iptables/rules.v4 && info "/etc/iptables/rules.v4 に保存"
        else
            warn "ルールを永続保存できませんでした — 再起動すると消えます。"
            case "$OS_FAMILY" in
                debian) warn "  apt-get install -y iptables-persistent の後もう一度実行してください" ;;
                rhel)   warn "  RHEL 系は普通 firewalld がファイアウォールを所有します(下記参照)。"
                        warn "  あえて raw iptables を残すなら:"
                        warn "    dnf install -y iptables-services && systemctl enable --now iptables"
                        warn "    service iptables save" ;;
                *)      warn "  iptables-save の結果を起動時に復元するよう自分で設定してください" ;;
            esac
        fi
    fi
elif [ "$IPTABLES_SEEN" = "1" ]; then
    info "遮断ルールなし"
fi

# Oracle Linux は firewalld を使う。有効なら同じ問題が起きる。
if systemctl is-active --quiet firewalld 2>/dev/null; then
    warn "firewalld が有効です — k3s と衝突します"
    if [ "$CHECK_ONLY" = "0" ]; then
        # 無効にする代わりに Pod の帯域を trusted ゾーンに入れる。
        firewall-cmd --permanent --zone=trusted --add-source=10.42.0.0/16 >/dev/null
        firewall-cmd --permanent --zone=trusted --add-source=10.43.0.0/16 >/dev/null
        firewall-cmd --reload >/dev/null
        info "firewalld の trusted ゾーンに Pod・Service の CIDR を追加"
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
[ "$SELINUX_MODE" = "N/A" ] || log "2b/6  SELinux ポリシー (RHEL 系)"
if [ "$SELINUX_MODE" = "Enforcing" ]; then
    warn "SELinux が enforcing です — ポリシーなしでは k3s のコンテナ作成が拒否されます"
    if [ "$CHECK_ONLY" = "0" ]; then
        if rpm -q container-selinux >/dev/null 2>&1; then
            info "container-selinux は既にインストール済み"
        elif command -v dnf >/dev/null 2>&1 && dnf install -y container-selinux >/dev/null 2>&1; then
            info "container-selinux をインストール"
        else
            warn "container-selinux のインストール失敗 — k3s のインストールがポリシーを入れられないかもしれません"
        fi
        # k3s-selinux は下の get.k3s.io が勝手にインストールする。インストール後に 4/6 で確認する。
    fi
elif [ "$SELINUX_MODE" != "N/A" ]; then
    info "SELinux: $SELINUX_MODE (ポリシーの処理は不要)"
fi

if [ "$CHECK_ONLY" = "1" ]; then
    log "--check — 診断だけして終わります"
    exit 0
fi

# ---------------------------------------------------------------- 3. カーネル·システム

log "3/6  カーネルパラメータ"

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
info "vm.max_map_count=262144 (ES 必須), inotify 引き上げ"

# ---------------------------------------------------------------- 4. k3s

log "4/6  k3s のインストール"

if command -v k3s >/dev/null 2>&1; then
    info "既にインストール済み: $(k3s --version | head -1)"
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
        sh - || die "k3s のインストール失敗"
    info "k3s $K3S_VERSION をインストール"
fi

# インストールスクリプトがポリシーを実際に入れたかを確認する。「インストールが成功した」と「ポリシーが入った」は
# 別のことで、食い違うと症状が Pod の段階になって初めて現れる。
if [ "$SELINUX_MODE" = "Enforcing" ]; then
    if rpm -q k3s-selinux >/dev/null 2>&1; then
        info "k3s-selinux ポリシーを確認"
    else
        warn "SELinux が enforcing なのに k3s-selinux ポリシーがありません。"
        warn "  Pod が Running なのにコンテナが permission denied で落ちるならこれが原因です。"
        warn "  どちらかを選んでください:"
        warn "    ① ポリシーを入れる(推奨): dnf install -y k3s-selinux && systemctl restart k3s"
        warn "    ② 無効にする(推奨しない): setenforce 0 && /etc/selinux/config で permissive"
    fi
fi

# 準備できるまで待つ。すぐに kubectl を叩くとまだ API が起動していない。
for i in $(seq 1 60); do
    k3s kubectl get nodes >/dev/null 2>&1 && break
    sleep 2
done
k3s kubectl get nodes >/dev/null 2>&1 || die "k3s API が上がりませんでした: journalctl -u k3s -n 50"
info "ノード: $(k3s kubectl get nodes --no-headers | awk '{print $1, $2}')"

# ---------------------------------------------------------------- 5. 検証

log "5/6  Pod ネットワークの検証 (ファイアウォールがきちんと開いたか)"

# CoreDNS が起動するかが最も早い判定だ。ファイアウォールが塞いでいればここで CrashLoopBackOff だ。
for i in $(seq 1 60); do
    ready=$(k3s kubectl -n kube-system get deploy coredns -o jsonpath='{.status.readyReplicas}' 2>/dev/null || echo 0)
    [ "${ready:-0}" -ge 1 ] && break
    sleep 5
done
if [ "${ready:-0}" -ge 1 ]; then
    info "CoreDNS 正常 — Pod ネットワークは開いています"
else
    warn "CoreDNS が準備できていません。順に確認してください:"
    warn "  k3s kubectl -n kube-system get pods"
    warn "  iptables -L INPUT -n --line-numbers"
    if [ "$OS_FAMILY" = "rhel" ]; then
        warn "  firewall-cmd --zone=trusted --list-sources        # Pod・Service の CIDR があるか"
        warn "  getenforce && rpm -q k3s-selinux                  # enforcing なのにポリシーがなければそれが原因"
        warn "  ausearch -m avc -ts recent                        # SELinux の拒否ログ"
    fi
fi

# ---------------------------------------------------------------- 6. 仕上げ

log "6/6  完了"

cat <<EOF

  kubeconfig : /etc/rancher/k3s/k3s.yaml
  ローカルで使うには:

    scp <ユーザー>@<公開IP>:/etc/rancher/k3s/k3s.yaml ~/.kube/oci-config
    sed -i '' 's/127.0.0.1/<公開IP>/' ~/.kube/oci-config    # macOS
    export KUBECONFIG=~/.kube/oci-config

  ⚠️ そのためには 6443 を Security List で開ける必要があります。開けたくなければ SSH トンネルを使ってください:

    ssh -L 6443:127.0.0.1:6443 <ユーザー>@<公開IP>    # Ubuntu は ubuntu、Oracle Linux は opc

  次のステップ:

    1. イメージのビルド — **このインスタンスの上で** 回せば arm64 ネイティブなのでエミュレーションがありません
         ./ops/19-build-images.sh --platform linux/arm64 --registry <レジストリ> --push

    2. シークレットの注入 (docs/13)
         kubectl apply -f k8s/20-secret.yaml

    3. デプロイ — この箱(${CPUS} OCPU / ${MEM_GB}GB)に合うオーバーレイ
         kubectl apply -k $OVERLAY

         ⚠️ k8s/70-autoscaling.yaml は **適用しないでください** (HPA min=2 → 5,300m).
            以前はこの場所の警告のすぐ下にそのコマンドが書いてありました。3 番の項目を
            丸ごとコピーすると警告まで一緒にコピーされますが実行されるのはコマンドだけなので、
            "消してもデプロイすると復活する HPA" として現れました。それで外しました。
            複数ノードのクラスターでだけ k8s/README を見て別に適用してください。

    4. 外部公開 — インバウンドのポートを開けずに
         ./ops/24-cloudflare-tunnel.sh --hostname shop.example.com

EOF
