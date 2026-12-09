#!/usr/bin/env bash
# 運用アクション ㊼ — Elasticsearch をデータノードに(docs/112 §8 A案 · §13-3、2026-12-04 決定)
#
# k8s/90 の ES ブロック(Namespace · PVC · Deployment · Service) + k8s-overlays/es-data-node(データノード · ヒープ 2g · 上限 4Gi · セキュリティ ·
# 入ってくる接続は catalog · autocomplete だけ)を一時ディレクトリでレンダーし ecommerce.io/infra=elasticsearch だけ適用する — k8s/90 を丸ごと
# apply すると他のインフラが原本に戻る(B-120)。検索はこれだけでは移らない: 次は SEARCH_ENGINE=es → ops/03 再索引 → フラグの比率。
#
# 使い方(順に):
#   ./ops/71-es-data-node.sh check     # データノード · 残り CPU · メモリ · vm.max_map_count · 既存の ES — 変えない
#   ./ops/71-es-data-node.sh secret    # パスワード二つ(elastic · アプリアカウント search_app) — elasticsearch/es-credentials · ecommerce/es-client、長さだけ出力
#   ./ops/71-es-data-node.sh apply     # レンダー → 適用(ES 四つ + ポリシー) → Ready → アプリアカウント · ロール(Pod の中で — 値はコマンドラインにない)
#   ./ops/71-es-data-node.sh status    # Pod · ノード · health · 世代 · エイリアス · ディスク · スタンバイ遅延
#   CONFIRM=1 ./ops/71-es-data-node.sh remove   # ES 四つ · ポリシー · PVC 削除(検索は PostgreSQL フォールバック — 先にフラグ 0 · SEARCH_ENGINE=postgres)
#   ./ops/71-es-data-node.sh render    # 適用する YAML だけ(確認用)
#
# 本番クラスタは ALLOW_PROD=1 が必要。バックアップの時間帯(02:45 〜 05:15 UTC)には apply を拒否する(FORCE=1 なら無視) —
# 初回起動のプラグインダウンロード · ディスク書き込みがスタンバイ · バックアップと重ならないように。
#
# 環境変数: ES_NS=elasticsearch  APP_NS=ecommerce  APP_USER=search_app  ROTATE=1(secret — 既存のパスワードを替える)
#           MIN_FREE_CPU_M=500  MIN_FREE_MEM_MI=3072(check — ES の要求分が残っていなければならない)  KUSTOMIZE(kubectl 内蔵の代わり)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ES_NS="${ES_NS:-elasticsearch}"
APP_NS="${APP_NS:-ecommerce}"
APP_USER="${APP_USER:-search_app}"
ALLOW_PROD="${ALLOW_PROD:-0}"
FORCE="${FORCE:-0}"
ROTATE="${ROTATE:-0}"
MIN_FREE_CPU_M="${MIN_FREE_CPU_M:-500}"
MIN_FREE_MEM_MI="${MIN_FREE_MEM_MI:-3072}"
KUSTOMIZE="${KUSTOMIZE:-}"
DATA_LABEL="ecommerce.io/data"
CRED=es-credentials
CLIENT=es-client

die()  { echo "🔴 $*" >&2; exit 2; }
ok()   { echo "  ✅ $*"; }
bad()  { echo "  ❌ $*"; }
info() { echo "  ℹ️  $*"; }

lab_or_allowed() {
    [ "$ALLOW_PROD" = "1" ] && return 0
    kubectl get nodes -o name 2>/dev/null | grep -q 'server-node' \
        || die "実習クラスタ(server-node)ではありません — 本番でやるなら ALLOW_PROD=1"
}

outside_backup_window() {
    [ "$FORCE" = "1" ] && return 0
    local hm; hm=$((10#${BACKUP_WINDOW_NOW:-$(date -u +%H%M)}))
    if [ "$hm" -ge 245 ] && [ "$hm" -lt 515 ]; then
        die "バックアップ窓(02:45 ~ 05:15 UTC)です — 終わった後に(FORCE=1 なら無視)"
    fi
}

data_node() {   # データノード名一つ(なければ空)
    kubectl get nodes -l "$DATA_LABEL=true" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true
}

# CPU(m) · メモリ(Mi) の数 — '500m' · '2' · '3Gi' · '512Mi' · '1G' を整数に
cpu_m() { local v="$1"; case "$v" in *m) echo "${v%m}" ;; "") echo 0 ;; *) awk -v x="$v" 'BEGIN{printf "%d", x*1000}' ;; esac; }
mem_mi() {
    local v="$1"
    case "$v" in
        *Ki) echo $(( ${v%Ki} / 1024 )) ;;
        *Mi) echo "${v%Mi}" ;;
        *Gi) echo $(( ${v%Gi} * 1024 )) ;;
        *M)  echo "${v%M}" ;;
        *G)  echo $(( ${v%G} * 1000 )) ;;
        "")  echo 0 ;;
        *)   echo $(( v / 1048576 )) ;;
    esac
}

# すでにある PVC es-data がこの配置と合うか — local-path はサイズを増やせず(apply が Forbidden)、最初に作ったノードに縛られる(他のノードの Pod は Pending)。
# 🐛 2026-12-05 本番: 以前 k8s/90 のまま作った 5Gi の PVC があり、apply が 'only dynamically provisioned pvc can be resized' で途中で止まった。
pvc_check() {
    kubectl -n "$ES_NS" get pvc es-data >/dev/null 2>&1 || return 0
    local size want pv pv_node node
    size="$(kubectl -n "$ES_NS" get pvc es-data -o jsonpath='{.spec.resources.requests.storage}')"
    want="$(sed -n 's/^ *storage: *//p' "$ROOT/k8s-overlays/es-data-node/patch-es-pvc.yaml" | head -1)"
    pv="$(kubectl -n "$ES_NS" get pvc es-data -o jsonpath='{.spec.volumeName}')"
    pv_node=""
    [ -n "$pv" ] && pv_node="$(kubectl get pv "$pv" -o jsonpath='{.spec.nodeAffinity.required.nodeSelectorTerms[0].matchExpressions[0].values[0]}' 2>/dev/null || true)"
    node="$(data_node)"
    if [ "$size" != "$want" ] || { [ -n "$pv_node" ] && [ "$pv_node" != "$node" ]; }; then
        bad "PVC es-data がすでにある — サイズ $size(望むもの $want) · ノード ${pv_node:-不明}(データノード $node)。local-path は増やすことも移すこともできない"
        echo "       ES は PostgreSQL から作り直す — 先に CONFIRM=1 ALLOW_PROD=1 ./ops/71-es-data-node.sh remove の後 apply · 再索引(ops/03)"
        return 1
    fi
    ok "PVC es-data $size · ノード ${pv_node:-まだない} — この配置と同じ"
}

# ── check ───────────────────────────────────────────────────────────────
check() {
    echo "════ ES をデータノードに — 点検(変えない) ════"
    lab_or_allowed
    local node; node="$(data_node)"
    [ -n "$node" ] || die "データノード($DATA_LABEL=true)がありません — ES の Pod が Pending で止まる(先にデータノードを用意する)"
    ok "データノード: $node"

    # 残りの枠 = 割り当て可能 − すでに取られた要求(終わっていない Pod)
    local alloc_cpu alloc_mem used_cpu=0 used_mem=0 c m line
    alloc_cpu="$(cpu_m "$(kubectl get node "$node" -o jsonpath='{.status.allocatable.cpu}')")"
    alloc_mem="$(mem_mi "$(kubectl get node "$node" -o jsonpath='{.status.allocatable.memory}')")"
    while read -r line; do
        for c in $line; do
            case "$c" in
                cpu=*) used_cpu=$(( used_cpu + $(cpu_m "${c#cpu=}") )) ;;
                mem=*) used_mem=$(( used_mem + $(mem_mi "${c#mem=}") )) ;;
            esac
        done
    done < <(kubectl get pods -A --field-selector "spec.nodeName=$node,status.phase!=Succeeded,status.phase!=Failed" \
        -o jsonpath='{range .items[*]}{range .spec.containers[*]}cpu={.resources.requests.cpu} mem={.resources.requests.memory}{"\n"}{end}{end}' 2>/dev/null)
    local es_cpu=0 es_mem=0 es_node=""
    if kubectl -n "$ES_NS" get deploy elasticsearch >/dev/null 2>&1; then
        es_node="$(kubectl -n "$ES_NS" get pod -l app=elasticsearch -o jsonpath='{.items[0].spec.nodeName}' 2>/dev/null || true)"
        local req_cpu req_mem
        req_cpu="$(kubectl -n "$ES_NS" get deploy elasticsearch -o jsonpath='{.spec.template.spec.containers[0].resources.requests.cpu}')"
        req_mem="$(kubectl -n "$ES_NS" get deploy elasticsearch -o jsonpath='{.spec.template.spec.containers[0].resources.requests.memory}')"
        if [ "$es_node" = "$node" ]; then
            # すでにこのノードにある ES の分は残りの枠に戻してみる(再適用 · 拡大)
            es_cpu="$(cpu_m "$req_cpu")"; es_mem="$(mem_mi "$req_mem")"
            info "ES がすでにこのデータノードにある(要求 $req_cpu · $req_mem) — 再適用すれば変わったものだけ"
        else
            # 🐛 2026-12-05 本番: 他のノードの ES の要求まで戻して足し、「残るもの = 割り当て可能すべて」に見えた
            info "ES がすでにある — ノード ${es_node:-なし(Pod なし)} · 要求 $req_cpu · $req_mem(データノードの分ではないので計算に入れない)"
        fi
    fi
    pvc_check || fail_pvc=1
    local free_cpu=$(( alloc_cpu - used_cpu + es_cpu )) free_mem=$(( alloc_mem - used_mem + es_mem ))
    info "割り当て可能 ${alloc_cpu}m · ${alloc_mem}Mi、取られた要求 ${used_cpu}m · ${used_mem}Mi → ES 分として残るもの ${free_cpu}m · ${free_mem}Mi"
    local fail=0
    [ "${fail_pvc:-0}" = 1 ] && fail=1
    if [ "$free_cpu" -ge "$MIN_FREE_CPU_M" ]; then ok "CPU ${free_cpu}m ≥ ${MIN_FREE_CPU_M}m"; else bad "CPU ${free_cpu}m < ${MIN_FREE_CPU_M}m — ES の Pod が Pending"; fail=1; fi
    if [ "$free_mem" -ge "$MIN_FREE_MEM_MI" ]; then ok "メモリ ${free_mem}Mi ≥ ${MIN_FREE_MEM_MI}Mi"; else bad "メモリ ${free_mem}Mi < ${MIN_FREE_MEM_MI}Mi — ES の Pod が Pending"; fail=1; fi

    # vm.max_map_count — ノード全体の値なのでそのノードのどの Pod からでも読める(権限なしで)。ES は 262144 未満だと起動点検で止まる。
    local mmc
    mmc="$(kubectl run es-mmc-check --rm -i --restart=Never --quiet --image=mirror.gcr.io/busybox:1.36 \
        --overrides="{\"spec\":{\"nodeSelector\":{\"$DATA_LABEL\":\"true\"},\"tolerations\":[{\"key\":\"$DATA_LABEL\",\"operator\":\"Equal\",\"value\":\"true\",\"effect\":\"NoSchedule\"}]}}" \
        -- cat /proc/sys/vm/max_map_count 2>/dev/null | tr -dc '0-9' || true)"
    if [ -z "$mmc" ]; then
        bad "vm.max_map_count を読めませんでした — データノードで直接: sysctl vm.max_map_count"
        fail=1
    elif [ "$mmc" -ge 262144 ]; then
        ok "vm.max_map_count $mmc ≥ 262144"
    else
        bad "vm.max_map_count $mmc < 262144 — ES が起動点検で止まる。データノードで(再起動後も残るように):"
        echo "       echo 'vm.max_map_count=262144' | sudo tee /etc/sysctl.d/99-elasticsearch.conf && sudo sysctl --system"
        fail=1
    fi

    if kubectl -n "$ES_NS" get secret "$CRED" >/dev/null 2>&1 && kubectl -n "$APP_NS" get secret "$CLIENT" >/dev/null 2>&1; then
        ok "秘密: $ES_NS/$CRED · $APP_NS/$CLIENT あり"
    else
        info "秘密なし — 次は ./ops/71-es-data-node.sh secret"
    fi
    info "スタンバイと一緒に使う — 再索引の間スタンバイの再生遅延(警報 postgres-standby)を一緒に見る(docs/112 §8)"
    [ "$fail" = 0 ] || die "点検失敗 — 上の ❌ を直してからもう一度"
    echo "✅ 点検合格 — 次は secret → apply"
}

# ── secret ──────────────────────────────────────────────────────────────
SECRET_TMP=""
wipe_tmp() {   # 秘密の一時ファイルを消す(shred がなければ rm)
    [ -n "$SECRET_TMP" ] || return 0
    find "$SECRET_TMP" -type f -exec shred -u {} + 2>/dev/null || true
    rm -rf "$SECRET_TMP"
    SECRET_TMP=""
}

gen_password() {   # 40文字 — 48バイトの base64 から記号を除く(ops/69 redis-secret と同じ方式)
    head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 40
}

secret() {
    echo "════ ES パスワード — $ES_NS/$CRED · $APP_NS/$CLIENT(アプリアカウント $APP_USER) ════"
    lab_or_allowed
    kubectl get ns "$ES_NS" >/dev/null 2>&1 || kubectl create ns "$ES_NS" >/dev/null
    local have_elastic have_app
    have_elastic="$(kubectl -n "$ES_NS" get secret "$CRED" -o jsonpath='{.data.elastic-password}' 2>/dev/null || true)"
    have_app="$(kubectl -n "$ES_NS" get secret "$CRED" -o jsonpath='{.data.app-password}' 2>/dev/null || true)"
    local dir; dir="$(mktemp -d)"; chmod 700 "$dir"
    SECRET_TMP="$dir"
    if [ -n "$have_elastic" ] && [ -n "$have_app" ] && [ "$ROTATE" != "1" ]; then
        printf '%s' "$have_elastic" | base64 -d > "$dir/elastic-password"
        printf '%s' "$have_app" | base64 -d > "$dir/app-password"
        info "すでにある — 同じ値で二つの名前空間を揃える(替えるなら ROTATE=1)"
    else
        gen_password > "$dir/elastic-password"
        gen_password > "$dir/app-password"
    fi
    printf '%s' "$APP_USER" > "$dir/username"
    kubectl -n "$ES_NS" create secret generic "$CRED" --from-file=elastic-password="$dir/elastic-password" \
        --from-file=app-password="$dir/app-password" --dry-run=client -o yaml | kubectl apply -f - >/dev/null \
        || { wipe_tmp; die "$ES_NS/$CRED を作れませんでした"; }
    # アプリ側はアプリアカウントだけ — elastic(管理者)のパスワードは ecommerce 名前空間に置かない
    kubectl -n "$APP_NS" create secret generic "$CLIENT" --from-file=username="$dir/username" \
        --from-file=password="$dir/app-password" --dry-run=client -o yaml | kubectl apply -f - >/dev/null \
        || { wipe_tmp; die "$APP_NS/$CLIENT を作れませんでした"; }
    ok "$CRED — elastic 長さ $(wc -c < "$dir/elastic-password") · アプリ長さ $(wc -c < "$dir/app-password"); $CLIENT — ユーザー $APP_USER"
    wipe_tmp
    if [ "$ROTATE" = "1" ]; then
        info "替えた — apply(ES 再起動 · アカウントのパスワード更新)の後 catalog-service · autocomplete-service 再起動"
    fi
}

# ── render / apply ──────────────────────────────────────────────────────
render() {   # 90-dev-infra は overlay の外なので kustomize のロード制限にかかる — 一時ディレクトリで
    local dir; dir="$(mktemp -d)"
    cp "$ROOT/k8s/90-dev-infra.yaml" "$dir/"
    cp "$ROOT"/k8s-overlays/es-data-node/*.yaml "$dir/"
    {
        echo "# ops/71 が作った一時ファイル — 原本は k8s/90-dev-infra.yaml + k8s-overlays/es-data-node/"
        echo "apiVersion: kustomize.config.k8s.io/v1beta1"
        echo "kind: Kustomization"
        echo "resources: [90-dev-infra.yaml, netpol-elasticsearch.yaml]"
        echo "patches:"
        local p
        for p in "$dir"/patch-*.yaml; do echo "  - path: $(basename "$p")"; done
    } > "$dir/kustomization.yaml"
    local rc=0
    if [ -n "$KUSTOMIZE" ]; then "$KUSTOMIZE" build "$dir" || rc=$?; else kubectl kustomize "$dir" || rc=$?; fi
    rm -rf "$dir"
    return "$rc"
}

es_exec() {   # es_exec '<bash コマンド>' — ES の Pod の中で(秘密は Pod の環境変数でだけ)
    kubectl -n "$ES_NS" exec deploy/elasticsearch -c elasticsearch -- bash -c "$1"
}

apply() {
    echo "════ ES をデータノードに — 適用(ecommerce.io/infra=elasticsearch だけ) ════"
    lab_or_allowed
    outside_backup_window
    [ -n "$(data_node)" ] || die "データノード($DATA_LABEL=true)がありません — 先に check"
    kubectl -n "$ES_NS" get secret "$CRED" >/dev/null 2>&1 || die "$ES_NS/$CRED がありません — 先に secret"
    pvc_check || die "PVC がこの配置と違う — 上の案内どおり remove の後もう一度(適用前に止めた — 変わったものなし)"
    local out; out="$(mktemp)"
    render > "$out" || { rm -f "$out"; die "レンダー失敗"; }
    grep -q 'ecommerce.io/data' "$out" || { rm -f "$out"; die "レンダー結果にデータノード配置がありません — overlay を確認"; }
    kubectl apply -l ecommerce.io/infra=elasticsearch -f "$out" >/dev/null || { rm -f "$out"; die "apply 失敗"; }
    rm -f "$out"
    # 初回起動はプラグイン(nori · kuromoji)ダウンロード · ヒープ 2g — 余裕を持って
    kubectl -n "$ES_NS" rollout status deploy/elasticsearch --timeout=900s >/dev/null \
        || die "ロールアウト失敗 — kubectl -n $ES_NS describe pod -l app=elasticsearch · logs deploy/elasticsearch -c install-analysis-plugins"
    ok "elasticsearch Ready ($(kubectl -n "$ES_NS" get pod -l app=elasticsearch -o jsonpath='{.items[0].spec.nodeName}'))"

    # アプリアカウント · ロール — 商品検索(products-*、旧バッチ product*) · オートコンプリート(ac-suggest*)だけ。アカウントのパスワードは Pod の APP_PASSWORD。
    # ロール定義は k8s-overlays/es-data-node/search-app-role.json 一つ(テスト EsSearchAppRoleIntegrationTest が同じファイルで権限を確かめる)
    kubectl -n "$ES_NS" exec -i deploy/elasticsearch -c elasticsearch -- bash -c 'set -e
        A=(-fsS -u "elastic:$ELASTIC_PASSWORD" -H "Content-Type: application/json")
        curl "${A[@]}" -X PUT localhost:9200/_security/role/search_app --data-binary @- >/dev/null
        curl "${A[@]}" -X PUT localhost:9200/_security/user/'"$APP_USER"' -d "{\"password\":\"$APP_PASSWORD\",\"roles\":[\"search_app\"]}" >/dev/null
        curl -fsS -u "'"$APP_USER"':$APP_PASSWORD" localhost:9200/_security/_authenticate >/dev/null' \
        < "$ROOT/k8s-overlays/es-data-node/search-app-role.json" \
        && ok "アプリアカウント $APP_USER · ロール search_app(products-* · ac-suggest* だけ、クラスタは monitor)" \
        || die "アプリアカウントを作れませんでした — kubectl -n $ES_NS logs deploy/elasticsearch"
    es_exec 'curl -fsS -u "elastic:$ELASTIC_PASSWORD" "localhost:9200/_analyze" -H "Content-Type: application/json" -d "{\"analyzer\":\"standard\",\"text\":\"ok\"}" >/dev/null' \
        && ok "ES 応答正常"
    es_exec 'ls /usr/share/elasticsearch/plugins' 2>/dev/null | grep -q analysis-nori \
        && ok "形態素解析プラグイン(nori · kuromoji)あり" || bad "nori プラグインがない — 再索引の最初の段階(インデックス作成)で失敗する"
    cat <<'NEXT'
  次(検索はまだ PostgreSQL のまま):
    ① アプリが ES を使うように — ConfigMap SEARCH_ENGINE=es(本番 overlay patch-config) → ./ops/28-deploy.sh local --config-only --restart catalog-service
       (catalog · autocomplete は Secret es-client を読む — 新しく作ったなら autocomplete-service も再起動)
    ② 再索引 — ./ops/03-enable-es-search.sh(ゲートウェイ · 管理者トークン、ES_URL は port-forward · ES_USER=elastic) — 本番 200万 約 22分
    ③ 比率 — k8s/15-feature-flags.yaml catalog.search-engine 10 → 50 → 100(--config-only、再起動なし) · 戻すのは 0
NEXT
}

# ── status ──────────────────────────────────────────────────────────────
status() {
    echo "════ ES(データノード) 状態 ════"
    if ! kubectl -n "$ES_NS" get deploy elasticsearch >/dev/null 2>&1; then
        info "ES なし — check → secret → apply"
        return 0
    fi
    kubectl -n "$ES_NS" get pod -l app=elasticsearch -o wide --no-headers 2>/dev/null | awk '{print "  Pod " $1 " · " $3 " · 再起動 " $4 " · ノード " $7}'
    es_exec 'A=(-sS -u "elastic:$ELASTIC_PASSWORD")
        echo "  health: $(curl "${A[@]}" "localhost:9200/_cluster/health?filter_path=status,number_of_nodes" 2>/dev/null)"
        echo "  世代:"; curl "${A[@]}" "localhost:9200/_cat/indices/products-g*?h=index,docs.count,store.size&s=index" 2>/dev/null | sed "s/^/    /"
        echo "  エイリアス:"; curl "${A[@]}" "localhost:9200/_cat/aliases/products-*?h=alias,index" 2>/dev/null | sed "s/^/    /"
        echo "  ディスク:"; curl "${A[@]}" "localhost:9200/_cat/allocation?h=disk.used,disk.avail,disk.percent" 2>/dev/null | sed "s/^/    /"' \
        || bad "ES に問い合わせられませんでした(Secret · Pod の状態)"
    kubectl -n "$ES_NS" top pod -l app=elasticsearch --no-headers 2>/dev/null | awk '{print "  使用 CPU " $2 " · メモリ " $3}' || true
    info "スタンバイ遅延は ./ops/65-pg-standby.sh check"
}

# ── remove ──────────────────────────────────────────────────────────────
remove() {
    echo "════ ES 削除 — ES 四つ · ポリシー · PVC(索引は PostgreSQL から作り直す) ════"
    lab_or_allowed
    [ "${CONFIRM:-0}" = "1" ] || die "消すなら CONFIRM=1 — 先にフラグ catalog.search-engine 0 · SEARCH_ENGINE=postgres(検索はフォールバックで続く)"
    kubectl -n "$ES_NS" delete deploy/elasticsearch svc/elasticsearch networkpolicy/allow-search-clients-only --ignore-not-found >/dev/null
    kubectl -n "$ES_NS" delete pvc es-data --ignore-not-found >/dev/null
    ok "消した — Secret($CRED · $CLIENT)と名前空間は残した(もう一度 apply すれば同じパスワード)"
}

case "${1:-}" in
    check)  check ;;
    secret) secret ;;
    apply)  apply ;;
    render) render ;;
    status) status ;;
    remove) remove ;;
    *) sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
