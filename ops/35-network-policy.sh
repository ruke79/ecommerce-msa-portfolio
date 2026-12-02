#!/usr/bin/env bash
#
# 運用アクション ㉟ — ネットワークポリシー(k8s/95-network-policy.yaml)を**確認しながら**適用し、誤っていれば自分で戻す (docs/57 §11)。
#
# なぜスクリプトか: NetworkPolicy は誤ると静かに切る — Pod は Running なのにサービス同士がつながらず決済が止まる。そして
# 逆に、クラスタがポリシーを執行しなければファイルを適用しても**何も防がない**のに、それも静かだ。どちらも叩いてみないとわからない。
#
# 使い方:
#   ./ops/35-network-policy.sh check     # 今の状態で許可・遮断の流れを叩いてみる(変更しない)
#   ./ops/35-network-policy.sh apply     # 適用 → 確認 → 許可されるべき流れがふさがれたら戻す
#   ./ops/35-network-policy.sh remove    # ポリシーを消す(戻す)
#
#   出ていく接続(egress) 1・2 段階 — k8s/97-network-policy-egress.yaml (docs/57 §23・§26):
#   ./ops/35-network-policy.sh egress-render   # ノード IP を展開したマニフェストを出力するだけ
#   ./ops/35-network-policy.sh egress-check    # グループごとに(internal・public・mail・mongo・metrics・cloudflared・backup)許可・遮断の流れを叩く
#   ./ops/35-network-policy.sh egress-apply    # 事前点検 → 適用前に叩く → 適用 → 叩く → ふさがれたら戻す
#   ./ops/35-network-policy.sh egress-remove   # egress ポリシーだけを消す(戻す)
#
# 叩く方法: 一時的に起動する busybox Pod から `nc -z` で TCP 接続だけ試す(資格情報は使わない)。
#   · 許可されるべき流れ — ecommerce 名前空間から: 各サービス、Postgres・Redis・Kafka・Mongo・ES
#   · ふさがれるべき流れ — default 名前空間から: user-service・order-service の内部 API、Postgres・Redis
#   · 管理ポート(9180, B-119) — netpol-probe-metrics(metrics-agent と同じポリシー) Pod は届き、同じ名前空間の他の Pod はふさがれる
#     (Pod IP で — Service はそのポートを公開しない)
# そして適用後に ecommerce のすべての Pod が準備状態を保つか(kubelet のプローブがふさがれないか)を見る。
set -euo pipefail

cd "$(dirname "$0")/.."
MANIFEST="k8s/95-network-policy.yaml"
EGRESS_MANIFEST="k8s/97-network-policy-egress.yaml"
# k8s/97 のポリシー名・叩くグループ(叩く Pod のラベル netpol-probe-<グループ>)。ポリシーを足したら両方とも。
EGRESS_POLICIES="egress-cluster-only egress-public-no-private egress-smtp egress-mongo-atlas egress-metrics-agent egress-cloudflared egress-backup-postgres"
EGRESS_GROUPS="internal public mail mongo metrics cloudflared backup"
IMAGE="${PROBE_IMAGE:-mirror.gcr.io/library/busybox:1.36}"
TIMEOUT=3

ALLOWED_FROM_ECOMMERCE=(
  "gateway-server.ecommerce.svc.cluster.local:8000"
  "user-service.ecommerce.svc.cluster.local:8080"
  "catalog-service.ecommerce.svc.cluster.local:8081"
  "order-service.ecommerce.svc.cluster.local:8084"
  "postgres.postgres.svc.cluster.local:5432"
  "redis.redis.svc.cluster.local:6379"
  "kafka.kafka.svc.cluster.local:9092"
  "mongodb.mongodb.svc.cluster.local:27017"
  "elasticsearch.elasticsearch.svc.cluster.local:9200"
)
BLOCKED_FROM_DEFAULT=(
  "user-service.ecommerce.svc.cluster.local:8080"
  "order-service.ecommerce.svc.cluster.local:8084"
  "postgres.postgres.svc.cluster.local:5432"
  "redis.redis.svc.cluster.local:6379"
)

# 一つの名前空間から対象に TCP 接続を試み "対象 OK|FAIL" の行を返す。Pod は終わったら消す。
probe() {
    local ns="$1"; shift
    # ラベルがそのまま受けるポリシーだ — egress の叩きは k8s/97 の netpol-probe-internal・netpol-probe-public で起動する。
    local label="${PROBE_LABEL:-netpol-probe}"
    local name="${label}-$RANDOM"
    # ポリシーがあると起動したばかりの Pod はポリシーコントローラ(kube-router)が許可リストに入れるまで数秒ふさがれる — すぐ叩くと許可の流れも
    # "ふさがれた" と読まれて apply が戻してしまう。少し待ってから叩く(ops/37 も同じ隙間に出くわした)。
    local script="sleep ${PROBE_WARMUP:-5}; "
    for t in "$@"; do
        if [[ "$t" == dns:* ]]; then
            # 名前解決だけを見る — egress ポリシーが kube-dns(53)をふさぐとすべての接続が名前で止まる。
            script+="if nslookup ${t#dns:} >/dev/null 2>&1; then echo '$t OK'; else echo '$t FAIL'; fi; "
        else
            script+="if nc -z -w $TIMEOUT ${t%:*} ${t##*:} 2>/dev/null; then echo '$t OK'; else echo '$t FAIL'; fi; "
        fi
    done
    kubectl -n "$ns" run "$name" --image="$IMAGE" --restart=Never --rm -i --quiet \
        --labels=app="$label" --command -- sh -c "$script" 2>/dev/null || true
}

# ポリシーの**前**に開いていた許可の流れ — apply が埋める。空なら(check)すべての許可の流れが開いていなければならない。
#
# 🐛 最初は適用**後**にだけ叩いていた。そのためもともと届かない対象(外部 Atlas を使うため Pod のない MongoDB など)も "ポリシーが
#    ふさいだ" と読んで戻していた。今は "前は開いていたのに後でふさがれたもの" だけがポリシーのせいだ。
BASELINE=""
MGMT_BASELINE=""

# 管理ポート(9180, actuator — B-119)を叩く Pod IP — 管理ポートを公開する user-service Pod 一つ。Service は管理ポートを公開しない。
# 試験は NETPOL_MGMT_IP で与える。なければ(古いマニフェスト・Pod なし)管理ポートの点検を飛ばす。
mgmt_ip() {
    if [ -n "${NETPOL_MGMT_IP+x}" ]; then echo "$NETPOL_MGMT_IP"; return 0; fi
    kubectl -n ecommerce get pods -l app=user-service \
        -o jsonpath='{range .items[*]}{.status.podIP}{" "}{.spec.containers[0].ports[*].name}{"\n"}{end}' 2>/dev/null \
        | awk '/management/ && $1 != "" { print $1; exit }' || true   # 見つからなければ空の値(set -e で止まらないように)
}

baseline() {
    echo "▶ 적용 전 — 허용돼야 할 흐름이 지금 열려 있나"
    while read -r target result; do
        [[ "$target" =~ ^[a-z0-9.-]+:[0-9]+$ && "$result" =~ ^(OK|FAIL)$ ]] || continue
        if [ "$result" = "OK" ]; then
            BASELINE="$BASELINE $target"; echo "  ✅ $target"
        else
            echo "  ℹ️  $target — 정책 전에도 닿지 않는다(쓰지 않거나 떠 있지 않다). 판정에서 뺀다"
        fi
    done < <(probe ecommerce "${ALLOWED_FROM_ECOMMERCE[@]}")
    local mip; mip=$(mgmt_ip)
    if [ -n "$mip" ]; then
        if [[ "$(PROBE_LABEL=netpol-probe-metrics probe ecommerce "$mip:9180")" == *"$mip:9180 OK"* ]]; then
            MGMT_BASELINE=open; echo "  ✅ metrics-agent → $mip:9180 (관리 포트)"
        else
            echo "  ℹ️  metrics-agent → $mip:9180 — 정책 전에도 닿지 않는다. 판정에서 뺀다"
        fi
    fi
}

check() {
    local bad=0 enforced=1

    echo "▶ 허용돼야 할 흐름 (ecommerce → …)"
    while read -r target result; do
        [[ "$target" =~ ^[a-z0-9.-]+:[0-9]+$ && "$result" =~ ^(OK|FAIL)$ ]] || continue   # 結果の行だけ
        if [ "$result" = "OK" ]; then
            echo "  ✅ $target"
        elif [ -n "$BASELINE" ] && [[ " $BASELINE " != *" $target "* ]]; then
            echo "  ℹ️  $target — 닿지 않지만 정책 전에도 그랬다(정책 탓이 아니다)"
        else
            echo "  🔴 $target — 막혔다"; bad=1
        fi
    done < <(probe ecommerce "${ALLOWED_FROM_ECOMMERCE[@]}")

    echo "▶ 막혀야 할 흐름 (default → …)"
    while read -r target result; do
        [[ "$target" =~ ^[a-z0-9.-]+:[0-9]+$ && "$result" =~ ^(OK|FAIL)$ ]] || continue
        if [ "$result" = "FAIL" ]; then echo "  ✅ $target — 막혔다"; else echo "  ⚠️  $target — 열려 있다"; enforced=0; fi
    done < <(probe default "${BLOCKED_FROM_DEFAULT[@]}")

    # 管理ポート(B-119) — 指標エージェントは届き、同じ名前空間の他の Pod はふさがれる。
    local mip; mip=$(mgmt_ip)
    if [ -z "$mip" ]; then
        echo "▶ 관리 포트 — 관리 포트를 내는 user-service 파드가 없다(옛 매니페스트?) · 건너뛴다"
    else
        echo "▶ 관리 포트 $mip:9180 (actuator)"
        if [[ "$(PROBE_LABEL=netpol-probe-metrics probe ecommerce "$mip:9180")" == *"$mip:9180 OK"* ]]; then
            echo "  ✅ metrics-agent → 관리 포트"
        elif [ -n "$BASELINE" ] && [ "$MGMT_BASELINE" != open ]; then
            echo "  ℹ️  metrics-agent → 관리 포트 — 닿지 않지만 정책 전에도 그랬다"
        else
            echo "  🔴 metrics-agent → 관리 포트 — 막혔다(지표가 끊긴다)"; bad=1
        fi
        if [[ "$(probe ecommerce "$mip:9180")" == *"$mip:9180 FAIL"* ]]; then
            echo "  ✅ 다른 파드(ecommerce) → 관리 포트 — 막혔다"
        else
            echo "  ⚠️  다른 파드(ecommerce) → 관리 포트 — 열려 있다"; enforced=0
        fi
    fi

    echo "▶ ecommerce 파드 준비 상태"
    local not_ready
    not_ready=$(kubectl -n ecommerce get pods --no-headers 2>/dev/null \
        | awk '$3=="Running" { split($2,a,"/"); if (a[1]!=a[2]) print $1 }')
    if [ -n "$not_ready" ]; then
        echo "  🔴 준비되지 않은 파드:"; echo "$not_ready" | sed 's/^/     /'; bad=1
    else
        echo "  ✅ Running 파드 모두 준비됨"
    fi

    CHECK_BAD=$bad
    CHECK_ENFORCED=$enforced
}


# ══ 出ていく接続(egress) 1 段階 — k8s/97 (docs/57 §23) ═════════════════════════════════════════

# ノードの InternalIP — Pod の HOST_IP(トレースを送る OTLP コレクタのアドレス)と同じ値。試験は NETPOL_NODE_IPS で与える。
node_ips() {
    if [ -n "${NETPOL_NODE_IPS:-}" ]; then
        tr ' ' '\n' <<<"$NETPOL_NODE_IPS" | grep -v '^$'
    else
        kubectl get nodes -o jsonpath='{range .items[*]}{.status.addresses[?(@.type=="InternalIP")].address}{"\n"}{end}' \
            | grep -v '^$'
    fi
}

# `__NODE_IP__` の行をノードごとに一行に展開する。ノードがないか IPv4 でなければ止まる(空のリストだとコレクタへ行くトレースが切れる)。
egress_render() {
    local ips
    ips=$(node_ips)
    [ -n "$ips" ] || { echo "🔴 노드 IP 를 읽지 못했다 — 렌더하지 않는다" >&2; return 1; }
    while read -r ip; do
        [[ "$ip" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]] || { echo "🔴 IPv4 가 아닌 노드 주소: $ip" >&2; return 1; }
    done <<<"$ips"
    # カンマで渡す — mawk(Ubuntu 既定の awk)は -v の値の中の改行を受け付けない。
    awk -v ips="$(tr '\n' ',' <<<"$ips" | sed 's/,$//')" '
        /__NODE_IP__/ { n = split(ips, a, ","); for (i = 1; i <= n; i++) { line = $0; sub(/__NODE_IP__/, a[i], line); print line } next }
        { print }' "$EGRESS_MANIFEST"
}

# "外が要らない" グループはクラスタの外に出られない — そのグループが使う PostgreSQL・Redis・Kafka がクラスタの外なら(external
# オーバーレイの Neon・Upstash・Confluent)適用すると切れる。ConfigMap のアドレスがすべて *.svc.cluster.local のときだけ進める。
# 試験は NETPOL_BACKENDS で与える。
egress_precheck() {
    local backends="${NETPOL_BACKENDS:-}"
    if [ -z "$backends" ]; then
        # 🐛 2026-11-19 実習: registry-vm(イメージビルド VM)で回して "読めなかった" の一行で止まった — なぜかわからなかった。理由を分けて言う:
        #    クラスタに届かない(このシェルの kubectl がそのクラスタを指していない)・ConfigMap なし・キーが空。
        local err
        if ! err=$(kubectl -n ecommerce get configmap ecommerce-config -o name 2>&1 >/dev/null); then
            if kubectl get namespace ecommerce -o name >/dev/null 2>&1; then
                echo "🔴 ecommerce 네임스페이스에 ConfigMap ecommerce-config 가 없다 — 배포(ops/28)가 끝난 클러스터인지 본다"
            else
                local ctx
                ctx=$(kubectl config current-context 2>/dev/null || echo "(없음)")
                echo "🔴 kubectl 이 클러스터에 닿지 못한다 — 지금 컨텍스트: $ctx"
                echo "   ${err%%$'\n'*}"
                echo "   그 클러스터의 kubeconfig 가 있는 곳(노드 · kubectl 을 쓰는 PC)에서 돌리거나 KUBECONFIG · --context 를 맞춘다"
            fi
            return 1
        fi
        local key v
        for key in POSTGRES_HOST SPRING_DATA_REDIS_HOST REDIS_HOST KAFKA_URL; do
            v=$(kubectl -n ecommerce get configmap ecommerce-config -o "jsonpath={.data.$key}" 2>/dev/null || true)
            [ -n "$v" ] && backends="$backends $v"
        done
    fi
    [ -n "${backends// /}" ] || { echo "🔴 ConfigMap ecommerce-config 에 POSTGRES_HOST · SPRING_DATA_REDIS_HOST · REDIS_HOST · KAFKA_URL 이 모두 비어 있다 — 적용하지 않는다(직접 주려면 NETPOL_BACKENDS)"; return 1; }
    local bad=0 b host
    for b in ${backends//,/ }; do
        host="${b%%:*}"
        if [[ "$host" == *.svc.cluster.local || "$host" == *.svc ]]; then
            echo "  ✅ $host — 클러스터 안"
        else
            echo "  🔴 $host — 클러스터 밖이다. '바깥이 필요 없는' 그룹(cart · coupon · pay · gateway …)이 이것을 쓰면 끊긴다"; bad=1
        fi
    done
    egress_precheck_stage2 || bad=1
    return $bad
}

# 2 段階の前提(docs/57 §26) — 絞ったポートの外を使う設定なら適用しない。値は出力しない(合っているかだけ)。
#   · メールポート(Secret MAIL_PORT)は 465・587 — 25・2525 のようなポートなら egress-smtp がふさぐ
#   · 設定リポジトリ(config-server の CONFIG_GIT_URI)は https — ssh(22)は public の 443 の外
#   · PostgreSQL バックアップ(backup-config の PGHOST)はクラスタ内 — マネージド DB なら egress-backup-postgres がふさぐ
# 試験は NETPOL_MAIL_PORT・NETPOL_GIT_URI・NETPOL_BACKUP_PGHOST で与える(空の値 = 使わない)。
egress_precheck_stage2() {
    local bad=0 v
    # 🐛 2026-11-20 実習: 実習の Secret は MAIL_HOST=localhost・MAIL_PORT=25(メールを送らない場所)なのにポートだけ見て拒否した。
    #    Pod 内のループバックは NetworkPolicy が選ばない — ホストが localhost・127.x・::1 なら '使わない' とみなす。
    local mhost
    if [ -n "${NETPOL_MAIL_HOST+x}" ]; then mhost="$NETPOL_MAIL_HOST"
    else mhost=$(kubectl -n ecommerce get secret ecommerce-secrets -o 'jsonpath={.data.MAIL_HOST}' 2>/dev/null | base64 -d 2>/dev/null || true); fi
    if [ -n "${NETPOL_MAIL_PORT+x}" ]; then v="$NETPOL_MAIL_PORT"
    else v=$(kubectl -n ecommerce get secret ecommerce-secrets -o 'jsonpath={.data.MAIL_PORT}' 2>/dev/null | base64 -d 2>/dev/null || true); fi
    case "$mhost" in localhost|127.*|::1|"[::1]") v="" ;; esac
    case "$v" in
        ""|465|587) echo "  ✅ 메일 포트 — 465 · 587 이거나 쓰지 않는다(호스트가 localhost 면 쓰지 않는 것으로 본다)" ;;
        *) echo "  🔴 메일 포트(Secret MAIL_PORT)가 465 · 587 이 아니다 — egress-smtp 가 막는다(k8s/97 의 그 정책에 포트를 더하고 다시)"; bad=1 ;;
    esac
    if [ -n "${NETPOL_GIT_URI+x}" ]; then v="$NETPOL_GIT_URI"
    else v=$(kubectl -n ecommerce get deploy config-server \
        -o 'jsonpath={.spec.template.spec.containers[0].env[?(@.name=="CONFIG_GIT_URI")].value}' 2>/dev/null || true); fi
    case "$v" in
        ssh://*|git@*|git://*) echo "  🔴 설정 저장소 주소가 ssh/git 프로토콜이다 — public 그룹은 https(443) 만 나간다. https 주소로 바꾸고 다시"; bad=1 ;;
        *) echo "  ✅ 설정 저장소 — https 이거나 쓰지 않는다" ;;
    esac
    if [ -n "${NETPOL_BACKUP_PGHOST+x}" ]; then v="$NETPOL_BACKUP_PGHOST"
    else v=$(kubectl -n ecommerce get configmap backup-config -o 'jsonpath={.data.PGHOST}' 2>/dev/null || true); fi
    if [ -z "$v" ] || [[ "$v" == *.svc.cluster.local || "$v" == *.svc ]]; then echo "  ✅ 백업 PGHOST — 클러스터 안이거나 백업 설정 없음"
    else echo "  🔴 백업 PGHOST($v)가 클러스터 밖이다 — egress-backup-postgres 는 postgres 네임스페이스만 연다"; bad=1; fi
    return $bad
}

# 指標エージェントが実際に行く先 — 複数ノードのクラスタ(実習)では API サーバーが一つのノードにだけあり remote write はノードの外(観測 VM)だ。
# 🐛 2026-11-20 実習: 最初のノード IP の 6443・9090 を叩いて 'ポリシー前も閉じている' とだけ出て、その二つの経路を判定できなかった。
#    API サーバー = kubernetes エンドポイント、remote write = metrics-agent ConfigMap の url(`__HOST_IP__` ならノード)。読めなければ以前どおりノード。
api_server_target() {   # $1 = 代わりに使うノード IP
    if [ -n "${NETPOL_API_TARGET:-}" ]; then echo "$NETPOL_API_TARGET"; return 0; fi
    local ip port
    ip=$(kubectl -n default get endpoints kubernetes -o 'jsonpath={.subsets[0].addresses[0].ip}' 2>/dev/null || true)
    port=$(kubectl -n default get endpoints kubernetes -o 'jsonpath={.subsets[0].ports[0].port}' 2>/dev/null || true)
    if [[ "$ip" =~ ^[0-9.]+$ && "$port" =~ ^[0-9]+$ ]]; then echo "$ip:$port"; else echo "$1:6443"; fi
}
remote_write_target() {   # $1 = 代わりに使うノード IP
    if [ -n "${NETPOL_RW_TARGET:-}" ]; then echo "$NETPOL_RW_TARGET"; return 0; fi
    local hp
    hp=$(kubectl -n ecommerce get configmap metrics-agent-config -o yaml 2>/dev/null \
        | grep -oE 'url: *https?://[^/ ]+' | head -1 | sed -E 's#.*://##' || true)
    case "$hp" in
        ""|__HOST_IP__*) echo "$1:9090" ;;
        *:*) echo "$hp" ;;
        *) echo "$hp:80" ;;
    esac
}

EGRESS_NODE=""
egress_targets() {   # $1 = internal | public
    local node="${EGRESS_NODE:-$(node_ips | head -1)}"
    ALLOW=( "dns:kafka.kafka.svc.cluster.local"
            "gateway-server.ecommerce.svc.cluster.local:8000"
            "user-service.ecommerce.svc.cluster.local:8080"
            "postgres.postgres.svc.cluster.local:5432"
            "redis.redis.svc.cluster.local:6379"
            "kafka.kafka.svc.cluster.local:9092"
            "$node:4318" )
    # ふさがれるべきもの: クラウドメタデータ、ノードの kubelet(10250 — 常に起動している)
    BLOCK=( "169.254.169.254:80" "$node:10250" )
    case "$1" in
        public)
            ALLOW+=( "dns:api.stripe.com" "api.stripe.com:443" "1.1.1.1:443" )
            BLOCK+=( "1.1.1.1:80" ) ;;   # 2 段階: インターネットは 443 だけ
        internal)
            BLOCK+=( "1.1.1.1:443" "api.stripe.com:443" ) ;;
        mail)   # notification — public + SMTP(587 · 465)
            ALLOW+=( "1.1.1.1:443" "smtp.gmail.com:587" )
            BLOCK+=( "1.1.1.1:80" ) ;;
        # 以下は 1・2 段階の二つのグループの外 — それぞれポリシーを一つだけ受ける
        mongo)  # mongo-backup — DNS・Atlas(27017)・クラスタ内 mongodb
            ALLOW=( "dns:kafka.kafka.svc.cluster.local" "mongodb.mongodb.svc.cluster.local:27017" )
            BLOCK=( "169.254.169.254:80" "$node:10250" "1.1.1.1:443" "postgres.postgres.svc.cluster.local:5432"
                    "gateway-server.ecommerce.svc.cluster.local:8000" ) ;;
        metrics)   # metrics-agent — 管理ポート・API サーバー・remote write
            local mip; mip=$(mgmt_ip)
            ALLOW=( "dns:kafka.kafka.svc.cluster.local" "$(api_server_target "$node")" "$(remote_write_target "$node")" )
            [ -z "$mip" ] || ALLOW+=( "$mip:9180" )
            BLOCK=( "169.254.169.254:80" "$node:10250" "1.1.1.1:443" "postgres.postgres.svc.cluster.local:5432"
                    "user-service.ecommerce.svc.cluster.local:8080" ) ;;
        cloudflared)   # トンネル — Cloudflare・gateway・traefik
            ALLOW=( "dns:region1.v2.argotunnel.com" "gateway-server.ecommerce.svc.cluster.local:8000"
                    "traefik.kube-system.svc.cluster.local:80" "1.1.1.1:443" )
            BLOCK=( "169.254.169.254:80" "$node:10250" "1.1.1.1:80" "postgres.postgres.svc.cluster.local:5432"
                    "user-service.ecommerce.svc.cluster.local:8080" ) ;;
        backup)   # postgres-backup・restore-drill — postgres だけ
            ALLOW=( "dns:postgres.postgres.svc.cluster.local" "postgres.postgres.svc.cluster.local:5432" )
            BLOCK=( "169.254.169.254:80" "$node:10250" "1.1.1.1:443" "redis.redis.svc.cluster.local:6379"
                    "gateway-server.ecommerce.svc.cluster.local:8000" ) ;;
    esac
}

# 一つのグループを叩く。結果は "グループ 対象 OK|FAIL" の行 — EGRESS_BEFORE に適用前の結果を入れておくと "前もふさがれていたもの" を判定から外す。
egress_probe() {   # $1 = internal | public
    egress_targets "$1"
    PROBE_LABEL="netpol-probe-$1" probe ecommerce "${ALLOW[@]}" "${BLOCK[@]}" | sed "s/^/$1 /"
}

EGRESS_BEFORE=""
egress_check() {
    local bad=0 blocked=0 leaked=0 group target result
    local results=""
    for group in $EGRESS_GROUPS; do
        results+=$(egress_probe "$group")$'\n'
    done
    for group in $EGRESS_GROUPS; do
        egress_targets "$group"
        echo "▶ $group 그룹 — 허용돼야 할 흐름"
        for target in "${ALLOW[@]}"; do
            result=$(awk -v g="$group" -v t="$target" '$1==g && $2==t {print $3}' <<<"$results" | tail -1)
            local before
            before=$(awk -v g="$group" -v t="$target" '$1==g && $2==t {print $3}' <<<"$EGRESS_BEFORE" | tail -1)
            if [ "$result" = OK ]; then echo "  ✅ $target"
            elif [ -n "$EGRESS_BEFORE" ] && [ "$before" != OK ]; then echo "  ℹ️  $target — 닿지 않지만 정책 전에도 그랬다"
            else echo "  🔴 $target — 막혔다"; bad=1; fi
        done
        echo "▶ $group 그룹 — 막혀야 할 흐름"
        for target in "${BLOCK[@]}"; do
            result=$(awk -v g="$group" -v t="$target" '$1==g && $2==t {print $3}' <<<"$results" | tail -1)
            local before
            before=$(awk -v g="$group" -v t="$target" '$1==g && $2==t {print $3}' <<<"$EGRESS_BEFORE" | tail -1)
            if [ "$result" = FAIL ]; then
                if [ -n "$EGRESS_BEFORE" ] && [ "$before" != OK ]; then echo "  ℹ️  $target — 막혔지만 정책 전에도 그랬다(판정에서 뺀다)"
                else echo "  ✅ $target — 막혔다"; blocked=1; fi
            else
                echo "  ⚠️  $target — 열려 있다"; leaked=1
            fi
        done
    done
    echo "▶ ecommerce 파드 준비 상태"
    local not_ready
    not_ready=$(kubectl -n ecommerce get pods --no-headers 2>/dev/null \
        | awk '$3=="Running" { split($2,a,"/"); if (a[1]!=a[2]) print $1 }')
    if [ -n "$not_ready" ]; then echo "  🔴 준비되지 않은 파드:"; echo "$not_ready" | sed 's/^/     /'; bad=1
    else echo "  ✅ Running 파드 모두 준비됨"; fi
    CHECK_BAD=$bad
    # ふさがれるべきものがすべてふさがれたときだけ "執行済み" — 一部だけふさがれるならポリシー・コントローラが期待と違う(戻しはしない、それ以上開きはしない)。
    if [ "$blocked" = 1 ] && [ "$leaked" = 0 ]; then CHECK_ENFORCED=1; else CHECK_ENFORCED=0; fi
}

egress_apply() {
    echo "▶ 사전 점검 — '바깥이 필요 없는' 그룹의 백엔드가 클러스터 안인가"
    egress_precheck || { echo "🔴 적용하지 않는다 — 이 환경은 k8s/97 1번 정책의 전제와 다르다(docs/57 §23)"; exit 1; }
    local rendered
    rendered=$(egress_render) || exit 1
    EGRESS_NODE=$(node_ips | head -1)
    echo "▶ 적용 전 — 그룹마다의 흐름을 기록한다"
    EGRESS_BEFORE=""
    local group
    for group in $EGRESS_GROUPS; do EGRESS_BEFORE+=$(egress_probe "$group")$'\n'; done
    grep -q ' OK$' <<<"$EGRESS_BEFORE" || { echo "🔴 적용 전인데도 열린 흐름이 하나도 없다 — 두드리는 파드가 뜨지 않았을 수 있다. 적용하지 않는다."; exit 1; }
    kubectl apply -f - <<<"$rendered"
    echo "정책이 퍼지기를 ${NETPOL_SETTLE:-10}초 기다린다…"; sleep "${NETPOL_SETTLE:-10}"
    egress_check
    if [ "$CHECK_BAD" != 0 ]; then
        echo "🔴 허용돼야 할 흐름이 막혔다 — 되돌린다."
        # shellcheck disable=SC2086
        kubectl -n ecommerce delete networkpolicy $EGRESS_POLICIES --ignore-not-found
        exit 1
    fi
    if [ "$CHECK_ENFORCED" != 1 ]; then
        echo "⚠️  정책은 적용됐지만 막혀야 할 흐름이 열려 있다(⚠️ 줄) — 클러스터가 egress 정책을 집행하지 않거나 정책이 기대와 다르다. 남겨 둔다(해롭지 않다)."
        exit 2
    fi
    echo "✅ egress 1 · 2단계 적용 — 바깥이 필요 없는 서비스는 클러스터 밖으로, 바깥이 필요한 서비스는 사설 대역 · 메타데이터 · 443 밖으로,"
    echo "   지표 에이전트 · cloudflared · 백업은 제 할 일 밖으로 나가지 못한다."
}

case "${1:-}" in
  check)
    check
    [ "$CHECK_ENFORCED" = 1 ] || echo "ℹ️  막혀야 할 흐름이 열려 있다 — 정책이 없거나 클러스터가 집행하지 않는다."
    [ "$CHECK_BAD" = 0 ]
    ;;
  apply)
    baseline
    [ -n "$BASELINE" ] || { echo "🔴 적용 전인데도 허용 흐름이 하나도 열려 있지 않다 — 두드리는 파드가 뜨지 않았을 수 있다. 적용하지 않는다."; exit 1; }
    kubectl apply -f "$MANIFEST"
    echo "정책이 퍼지기를 10초 기다린다…"; sleep ${NETPOL_SETTLE:-10}
    check
    if [ "$CHECK_BAD" != 0 ]; then
        echo "🔴 허용돼야 할 흐름이 막혔다 — 되돌린다."
        kubectl delete -f "$MANIFEST" --ignore-not-found
        exit 1
    fi
    if [ "$CHECK_ENFORCED" != 1 ]; then
        echo "⚠️  정책은 적용됐지만 막혀야 할 흐름이 열려 있다 — 클러스터가 NetworkPolicy 를 집행하지 않는 것 같다"
        echo "   (k3s 를 --disable-network-policy 로 올렸는지 확인). 정책은 남겨 둔다 — 해롭지는 않다."
        exit 2
    fi
    echo "✅ 적용 완료 — 허용 흐름 정상, 다른 네임스페이스에서의 연결은 막힌다."
    ;;
  remove)
    kubectl delete -f "$MANIFEST" --ignore-not-found
    ;;
  egress-render)
    egress_render
    ;;
  egress-precheck)
    egress_precheck
    ;;
  egress-check)
    egress_check
    [ "$CHECK_BAD" = 0 ]
    ;;
  egress-apply)
    egress_apply
    ;;
  egress-remove)
    # shellcheck disable=SC2086
    kubectl -n ecommerce delete networkpolicy $EGRESS_POLICIES --ignore-not-found
    ;;
  *)
    sed -n '2,27p' "$0"; exit 1 ;;
esac
