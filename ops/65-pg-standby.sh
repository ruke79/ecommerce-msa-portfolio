#!/usr/bin/env bash
# 運用アクション 65 — PostgreSQL スタンバイ(k8s/91-postgres-standby.yaml): primary の準備・適用・昇格・取り外し
#
# 手でやると順序・抜け漏れが危ない作業を一か所に集めた — 特に取り外すときにスロットを消さないと primary が WAL を握り続ける。
# すべての段階は**すでに済んだことは再実行しない**(Secret・アカウント・スロット・設定・適用・昇格・Service ごとに先に確認する)、変更する動作は
# 一度に一つだけ回る(flock — 二人が同時に回すと二人目が止まる)、そして変更する前に尋ねる(端末がなければ YES=1)。
#
#   ./ops/65-pg-standby.sh check       # 今の状態 — 読み取りのみ(Secret・アカウント・スロット・WAL 上限・データノード・スタンバイ・複製)
#   ./ops/65-pg-standby.sh prepare     # primary 側の準備 — Secret・複製アカウント・スロット・max_slot_wal_keep_size(再起動なし、再読み込みのみ)
#   ./ops/65-pg-standby.sh apply       # マニフェスト適用・初回取得(約 5.3GB)・複製確認 — すでにあれば再適用しない
#   ./ops/65-pg-standby.sh promote     # 昇格(primary を失ったときだけ) — primary が Ready なら拒否(FORCE=1)、旧 primary 0・Service をスタンバイへ
#   ./ops/65-pg-standby.sh remove      # スタンバイを外す — Deployment・PVC・**スロットまで**。昇格したスタンバイ(= 今の本番)は拒否
#
#   監視(アラートグループ postgres-standby — observability/alert-rules.yml):
#   ./ops/65-pg-standby.sh metrics          # 指標ファイルを一回 — <TEXTFILE_DIR>/pg_standby.prom(node-exporter textfile)。読み取りのみ、アトミックに書き換える
#   ./ops/65-pg-standby.sh monitor-install  # 本番ノードに 1 分タイマー(systemd・root) — スクリプトは /usr/local/sbin にコピー(チェックアウト版とは無関係)。同じならすることなし
#   ./ops/65-pg-standby.sh monitor-remove   # タイマー・コピー・指標ファイルを外す(スタンバイを完全に外すとき)
#   問い合わせが失敗したら指標ファイルをそのままにする — 最後の成功時刻が古くなり PgStandbyMetricsStale が鳴る(黙って '正常' に見えないように)。
#
#   二つ目のスタンバイ — 主 DB ノード(docs/114 B · k8s/92): 同じコマンドに TARGET=db を付ける(名前 · スロット · ノードラベルだけが変わる)。
#   TARGET=db ./ops/65-pg-standby.sh prepare|apply|check|remove   # postgres-db · スロット standby_db · ecommerce.io/db ノード · PVC pg-db-data
#   切替(計画された主 DB の入れ替え)は ops/74-pg-switchover.sh — このスタンバイを受けて Deployment postgres をそのノードへ移す。
#
# ガード — 事前にやったことを再実行しない:
#   · Secret があれば新しく作らない(パスワードを変えるとすでに作ったアカウントと食い違う)
#   · アカウントがあれば作らない。アカウントはあるのに Secret がなければ止まる(パスワードがわからない — 手で合わせる)
#   · スロットがあれば作らない(同じ名前の論理スロットなら止まる)
#   · WAL 上限がすでにその値なら飛ばし、誰かが別の値を設定していれば上書きしない(知らせるだけ)
#   · スタンバイ Deployment があれば apply しない・すでに昇格 + Service がスタンバイなら promote はすることなし
#
# パスワードは画面・コマンドライン・ファイルに残さない — Secret は mktemp(0600、終わったら消す)から、アカウントは psql の標準入力で(ps に見えない)。
#
# 環境変数: NS=postgres · PRIMARY=postgres(Deployment · Service) · STANDBY=postgres-standby · ROLE=replicator · SLOT=standby_oci2 ·
#            SECRET=pg-replication · WAL_KEEP=10GB · MANIFEST=k8s/91-postgres-standby.yaml · APPLY_TIMEOUT=1800s ·
#            LOCK_FILE=/tmp/ecommerce-pg-standby.lock · YES=1(尋ねない) · FORCE=1(promote — primary が Ready でも) ·
#            APP_NAME=standby-oci2(primary_conninfo の application_name) · TEXTFILE_DIR=/var/lib/node_exporter ·
#            INSTALL_PATH=/usr/local/sbin/ecommerce-pg-standby.sh · SYSTEMD_DIR=/etc/systemd/system · SUDO='sudo -n'
# 試験: PgStandbyScriptTest
set -euo pipefail

ACTION="${1:-check}"
HERE="$(cd "$(dirname "$0")" && pwd)"
# TARGET=db — 主 DB ノードのスタンバイ(k8s/92)。個別の変数があればそれが勝つ。
case "${TARGET:-data}" in
    data) ;;
    db)
        STANDBY="${STANDBY:-postgres-db}"; SLOT="${SLOT:-standby_db}"; APP_NAME="${APP_NAME:-standby-db}"
        PVC="${PVC:-pg-db-data}"; NODE_LABEL="${NODE_LABEL:-ecommerce.io/db}"
        MANIFEST="${MANIFEST:-$HERE/../k8s/92-postgres-db-node.yaml}"
        LOCK_FILE="${LOCK_FILE:-/tmp/ecommerce-pg-switchover.lock}" ;;
    *) printf 'ERROR: TARGET は data · db\n' >&2; exit 1 ;;
esac
NS="${NS:-postgres}"
PRIMARY="${PRIMARY:-postgres}"
STANDBY="${STANDBY:-postgres-standby}"
ROLE="${ROLE:-replicator}"
SLOT="${SLOT:-standby_oci2}"
PVC="${PVC:-pg-standby-data}"
NODE_LABEL="${NODE_LABEL:-ecommerce.io/data}"
SECRET="${SECRET:-pg-replication}"
WAL_KEEP="${WAL_KEEP:-10GB}"
MANIFEST="${MANIFEST:-$HERE/../k8s/91-postgres-standby.yaml}"
APPLY_TIMEOUT="${APPLY_TIMEOUT:-1800s}"
LOCK_FILE="${LOCK_FILE:-/tmp/ecommerce-pg-standby.lock}"
APP_NAME="${APP_NAME:-standby-oci2}"
TEXTFILE_DIR="${TEXTFILE_DIR:-/var/lib/node_exporter}"
INSTALL_PATH="${INSTALL_PATH:-/usr/local/sbin/ecommerce-pg-standby.sh}"
SYSTEMD_DIR="${SYSTEMD_DIR:-/etc/systemd/system}"
SUDO="${SUDO-sudo -n}"
UNIT=ecommerce-pg-standby-metrics

say()  { printf '>>> %s\n' "$*"; }
ok()   { printf '  ✅ %s\n' "$*"; }
skip() { printf '  ⏭️  %s\n' "$*"; }
warn() { printf '  ⚠️  %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# SQL にそのまま入る名前・値 — 先に形を確認する
[[ "$ROLE" =~ ^[a-z_][a-z0-9_]*$ ]] || die "ROLE の形がおかしい: $ROLE"
[[ "$SLOT" =~ ^[a-z_][a-z0-9_]*$ ]] || die "SLOT の形がおかしい: $SLOT"
[[ "$WAL_KEEP" =~ ^[1-9][0-9]*(MB|GB)$ ]] || die "WAL_KEEP は <数>MB · <数>GB: $WAL_KEEP"
[[ "$APP_NAME" =~ ^[a-z0-9-]+$ ]] || die "APP_NAME の形がおかしい: $APP_NAME"
[[ "$NODE_LABEL" =~ ^ecommerce\.io/[a-z]+$ ]] || die "NODE_LABEL の形がおかしい: $NODE_LABEL"
for v in NS PRIMARY STANDBY SECRET PVC; do [[ "${!v}" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?$ ]] || die "$v の形がおかしい: ${!v}"; done

kc() { kubectl -n "$NS" "$@"; }
# primary・スタンバイに問い合わせ一つ — 値だけ(ヘッダなし)。標準入力はつながない(-i なし)
sql()         { kc exec "deploy/$PRIMARY" -c postgres -- psql -U postgres -tA -v ON_ERROR_STOP=1 -c "$1"; }
sql_standby() { kc exec "deploy/$STANDBY" -c postgres -- psql -U postgres -tA -v ON_ERROR_STOP=1 -c "$1"; }

secret_exists()  { kc get secret "$SECRET" >/dev/null 2>&1; }
role_state()     { sql "select rolreplication::text || ',' || rolcanlogin::text from pg_roles where rolname = '$ROLE'"; }   # "" | "true,true" …
slot_state()     { sql "select slot_type || ',' || active::text from pg_replication_slots where slot_name = '$SLOT'"; }       # "" | "physical,false" …
keep_setting()   { sql "select current_setting('max_slot_wal_keep_size')"; }
standby_exists() { kc get deploy "$STANDBY" >/dev/null 2>&1; }
pvc_exists()     { kc get pvc "$PVC" >/dev/null 2>&1; }
svc_target()     { kc get svc "$PRIMARY" -o jsonpath='{.spec.selector.app}' 2>/dev/null || true; }
primary_ready()  { local r; r="$(kc get deploy "$PRIMARY" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)"; echo "${r:-0}"; }
data_node()      { kubectl get nodes -l "$NODE_LABEL=true" --no-headers 2>/dev/null | awk '$2 == "Ready" { print $1; exit }'; }
# 応答しなければ空の値 — set -e・pipefail の下で黙って終わらないように(取得中・停止は呼ぶ側が判断する)
in_recovery()    { { sql_standby "select pg_is_in_recovery()" 2>/dev/null || true; } | tr -d '[:space:]'; }   # t | f | ""

confirm() {   # confirm <何を>
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "確認の質問に答える端末がない — 変えるなら YES=1 で明示する"
    local a
    read -r -p "  $1 — 進めますか? [y/N] " a
    case "$a" in y|Y) ;; *) die "やめる(何も変えていない)" ;; esac
}

# 変更する動作は一度に一つ — 二つのシェルで同時に prepare すると Secret・アカウントが互いに異なるパスワードで作られうる
lock() {
    command -v flock >/dev/null 2>&1 || die "flock がない(util-linux) — 同時実行を防げないので止まる"
    exec 9>"$LOCK_FILE"
    flock -n 9 || die "別の ops/65 がすでに動いている($LOCK_FILE) — それが終わってからもう一度"
}

# ---------------------------------------------------------------- check

check() {
    say "PostgreSQL スタンバイの状態 — 名前空間 $NS (読むだけ)"
    if secret_exists; then ok "Secret $SECRET あり"; else echo "  · Secret $SECRET なし"; fi
    local rs ss ks node target rec
    rs="$(role_state)"
    case "$rs" in
        "") echo "  · 複製アカウント $ROLE なし" ;;
        true,true) ok "複製アカウント $ROLE(REPLICATION · LOGIN)" ;;
        *) warn "アカウント $ROLE はあるが REPLICATION · LOGIN ではない($rs)" ;;
    esac
    ss="$(slot_state)"
    if [ -z "$ss" ]; then echo "  · スロット $SLOT なし"; else ok "スロット $SLOT($ss)"; fi
    ks="$(keep_setting)"
    if [ "$ks" = "$WAL_KEEP" ]; then ok "max_slot_wal_keep_size=$ks"; else echo "  · max_slot_wal_keep_size=$ks(目標 $WAL_KEEP)"; fi
    node="$(data_node)"
    if [ -n "$node" ]; then ok "ノード $node Ready($NODE_LABEL)"; else warn "Ready のノード($NODE_LABEL=true)が無い"; fi
    if standby_exists; then
        rec="$(in_recovery)"
        case "$rec" in
            t) ok "スタンバイ $STANDBY — リカバリ中(ストリーミング)" ;;
            f) warn "スタンバイ $STANDBY が **昇格している**(書き込み可能)" ;;
            *) echo "  · スタンバイ $STANDBY あり — まだ応答しない(受信中かもしれない: kubectl -n $NS logs deploy/$STANDBY -c basebackup)" ;;
        esac
    else
        echo "  · スタンバイ $STANDBY なし"
    fi
    target="$(svc_target)"
    [ "$target" = "$STANDBY" ] && warn "Service $PRIMARY がスタンバイを指している(昇格後)"
    [ -n "$ss" ] && sql "select 'replication ' || application_name || ' ' || state || ' ' || sync_state || ' replay_lag=' || coalesce(replay_lag::text, '-') from pg_stat_replication" | sed 's/^/  · /' || true
    if [ -f "$TEXTFILE_DIR/pg_standby.prom" ]; then
        local age=$(( $(date +%s) - $(stat -c %Y "$TEXTFILE_DIR/pg_standby.prom") ))
        if [ "$age" -le 180 ]; then ok "監視指標 $TEXTFILE_DIR/pg_standby.prom — ${age} 秒前"; else warn "監視指標が ${age} 秒間更新されていない(タイマー $UNIT.timer)"; fi
    else
        echo "  · 監視指標なし — ./ops/65-pg-standby.sh monitor-install"
    fi
    return 0
}

# ---------------------------------------------------------------- prepare

prepare() {
    lock
    local had_secret=0 rs ss ks todo=()
    secret_exists && had_secret=1
    rs="$(role_state)"
    ss="$(slot_state)"
    ks="$(keep_setting)"

    # 食い違い — 変更する前に止まる
    if [ -n "$rs" ] && [ "$had_secret" = 0 ]; then
        die "アカウント $ROLE はあるが Secret $SECRET がない — そのアカウントのパスワードが分からない。新しい Secret を作って ALTER ROLE で合わせるか(手で)、アカウントを消してからもう一度 prepare"
    fi
    [ -z "$rs" ] || [ "$rs" = "true,true" ] || die "アカウント $ROLE はあるが REPLICATION · LOGIN ではない($rs) — 別用途のアカウントかもしれない、手で確認"
    [ -z "$ss" ] || [[ "$ss" == physical,* ]] || die "スロット $SLOT が物理スロットではない($ss) — 別用途かもしれない、手で確認"

    say "primary 側の準備 — 名前空間 $NS · Deployment $PRIMARY"
    if [ "$had_secret" = 1 ]; then skip "Secret $SECRET — すでにある(そのまま使う)"; else echo "  · Secret $SECRET — 作る(乱数、画面に出ない)"; todo+=(secret); fi
    if [ -n "$rs" ]; then skip "複製アカウント $ROLE — すでにある"; else echo "  · 複製アカウント $ROLE — 作る(Secret のパスワードで)"; todo+=(role); fi
    if [ -n "$ss" ]; then skip "スロット $SLOT — すでにある($ss)"; else echo "  · スロット $SLOT — 作る"; todo+=(slot); fi
    if [ "$ks" = "$WAL_KEEP" ]; then
        skip "max_slot_wal_keep_size — すでに $WAL_KEEP"
    elif [ "$ks" = "-1" ]; then
        echo "  · max_slot_wal_keep_size -1(無制限) → $WAL_KEEP(再読み込みのみ)"; todo+=(keep)
    else
        warn "max_slot_wal_keep_size がすでに別の値($ks) — 誰かが決めた値なので上書きしない(変えるなら手で ALTER SYSTEM)"
    fi
    if [ "${#todo[@]}" -eq 0 ]; then
        ok "すでに終わった — やることなし"
        return 0
    fi
    confirm "上の ${#todo[@]} 件を primary に行う(再起動なし)"

    local t
    for t in "${todo[@]}"; do
        case "$t" in
            secret)
                local tmp
                tmp="$(umask 077; mktemp)"
                trap 'rm -f -- "${tmp:-}"' EXIT
                openssl rand -base64 24 | tr -d '\n' > "$tmp"
                kc create secret generic "$SECRET" --from-file=password="$tmp" >/dev/null
                rm -f -- "$tmp"
                ok "Secret $SECRET 作成"
                ;;
            role)
                local pw
                pw="$(kc get secret "$SECRET" -o jsonpath='{.data.password}' | base64 -d)"
                [ -n "$pw" ] || die "Secret $SECRET の password が空だ"
                [[ "$pw" =~ ^[A-Za-z0-9+/=._-]+$ ]] || die "Secret $SECRET の password に SQL に入れられない文字がある — 手で"
                # パスワードは標準入力で — コマンドライン(ps)に見えない
                printf "CREATE ROLE %s WITH REPLICATION LOGIN PASSWORD '%s';\n" "$ROLE" "$pw" \
                    | kc exec -i "deploy/$PRIMARY" -c postgres -- psql -U postgres -v ON_ERROR_STOP=1 -q
                unset pw
                ok "複製アカウント $ROLE 作成"
                ;;
            slot)
                sql "select pg_create_physical_replication_slot('$SLOT')" >/dev/null
                ok "スロット $SLOT 作成 — 今から WAL を保持する(上限 max_slot_wal_keep_size)。apply をあまり長く先延ばしにしない"
                ;;
            keep)
                sql "ALTER SYSTEM SET max_slot_wal_keep_size = '$WAL_KEEP'" >/dev/null
                sql "select pg_reload_conf()" >/dev/null
                ok "max_slot_wal_keep_size=$WAL_KEEP(再読み込み)"
                ;;
        esac
    done
    echo
    check
    echo "  次: ./ops/65-pg-standby.sh apply"
}

# ---------------------------------------------------------------- apply

apply() {
    lock
    [ -f "$MANIFEST" ] || die "マニフェストがない: $MANIFEST"
    secret_exists || die "Secret $SECRET がない — 先に ./ops/65-pg-standby.sh prepare"
    [ "$(role_state)" = "true,true" ] || die "複製アカウント $ROLE がない — 先に prepare"
    [[ "$(slot_state)" == physical,* ]] || die "スロット $SLOT がない — 先に prepare"
    if standby_exists; then
        skip "スタンバイ $STANDBY がすでにある — 再適用しない(状態だけ)"
        check
        return 0
    fi
    [ "$(svc_target)" = "$STANDBY" ] && die "Service $PRIMARY がスタンバイを指している — 昇格後の状態だ、新しいスタンバイは手で判断"
    local node
    node="$(data_node)"
    [ -n "$node" ] || die "Ready のノード($NODE_LABEL=true — データノード · DB ノード)が無い — スタンバイが起動する場所が無い"
    say "スタンバイ適用 — $MANIFEST → ノード $node、最初の一回は primary から丸ごと受け取る"
    confirm "スタンバイを作る(アプリはそのまま primary だけを見る)"
    kubectl apply -f "$MANIFEST"
    say "受信を待つ(最大 $APPLY_TIMEOUT) — 進行: kubectl -n $NS logs -f deploy/$STANDBY -c basebackup"
    kc rollout status "deploy/$STANDBY" --timeout="$APPLY_TIMEOUT"
    echo
    check
}

# ---------------------------------------------------------------- promote

promote() {
    lock
    standby_exists || die "スタンバイ $STANDBY がない"
    local rec target ready i
    rec="$(in_recovery)"
    target="$(svc_target)"
    if [ "$rec" = "f" ] && [ "$target" = "$STANDBY" ]; then
        ok "すでに昇格済みで Service もスタンバイを指している — やることなし"
        return 0
    fi
    [ "$rec" = "t" ] || [ "$rec" = "f" ] || die "スタンバイが応答しない(pg_is_in_recovery) — 昇格できない"
    ready="$(primary_ready)"
    if [ "$rec" = "t" ] && [ "$ready" != "0" ] && [ "${FORCE:-}" != "1" ]; then
        die "primary $PRIMARY がまだ Ready($ready) — 生きている primary の横で昇格すると書き込みが二つに分かれる。primary を失ったときだけ — それでもやるなら FORCE=1"
    fi
    say "昇格 — スタンバイ $STANDBY を新しい primary に、旧 $PRIMARY は 0、Service $PRIMARY をスタンバイへ"
    confirm "昇格する(元に戻せない — 旧 primary は二度と使わない)"
    if [ "$rec" = "t" ]; then
        sql_standby "select pg_promote()" >/dev/null
        for i in $(seq 1 30); do
            [ "$(in_recovery)" = "f" ] && break
            sleep 2
        done
        [ "$(in_recovery)" = "f" ] || die "昇格が終わっていない — kubectl -n $NS logs deploy/$STANDBY"
        ok "昇格済み(pg_is_in_recovery = f)"
    else
        skip "スタンバイはすでに昇格している"
    fi
    if [ "$(kc get deploy "$PRIMARY" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo 0)" != "0" ]; then
        kc scale "deploy/$PRIMARY" --replicas=0 >/dev/null
        ok "旧 primary $PRIMARY → 0(戻ってきても書き込みを受けないように)"
    else
        skip "旧 primary $PRIMARY はすでに 0"
    fi
    if [ "$target" != "$STANDBY" ]; then
        kc patch svc "$PRIMARY" -p "{\"spec\":{\"selector\":{\"app\":\"$STANDBY\"}}}" >/dev/null
        ok "Service $PRIMARY → app=$STANDBY"
    else
        skip "Service はすでにスタンバイを指している"
    fi
    warn "k8s/90-dev-infra.yaml を再び apply すると Service が旧 primary に戻る — そのファイルを直すまで apply しない"
    warn "アプリのコネクションプールは切れた接続を捨てて再接続する — 数分間エラーログ · 指標 11 · サイトを見る"
}

# ---------------------------------------------------------------- remove

remove() {
    lock
    local target rec ss todo=()
    # 切替(ops/74) 後はこの PVC が主 DB のデータだ — マニフェストごと消すと(delete -f) 本番 DB が消える
    if kc get deploy "$PRIMARY" -o jsonpath='{.spec.template.spec.volumes[*].persistentVolumeClaim.claimName}' 2>/dev/null | tr ' ' '\n' | grep -qx "$PVC"; then
        die "PVC $PVC を主 DB($PRIMARY)が使っている — 切替(ops/74) 後の状態だ。消さない"
    fi
    target="$(svc_target)"
    [ "$target" = "$STANDBY" ] && die "Service $PRIMARY がスタンバイを指している — 昇格したスタンバイが現在の本番 DB だ。消さない"
    if standby_exists; then
        rec="$(in_recovery)"
        [ "$rec" = "f" ] && die "スタンバイが昇格している(書き込み可能) — そのデータは消さない、手で判断"
        todo+=(deploy)
    elif pvc_exists; then
        todo+=(deploy)
    fi
    ss="$(slot_state)"
    [ -n "$ss" ] && todo+=(slot)
    say "スタンバイの取り外し"
    if [[ " ${todo[*]:-} " == *" deploy "* ]]; then echo "  · Deployment $STANDBY · PVC $PVC(そのノードのコピー) — 消す"; else skip "Deployment · PVC — 無い"; fi
    if [ -n "$ss" ]; then echo "  · スロット $SLOT — 消す(残すと primary が WAL を $WAL_KEEP まで溜める)"; else skip "スロット $SLOT — ない"; fi
    if [ "${#todo[@]}" -eq 0 ]; then
        ok "すでに外れている — やることなし"
        return 0
    fi
    confirm "スタンバイを外す"
    if [[ " ${todo[*]} " == *" deploy "* ]]; then
        kubectl delete -f "$MANIFEST" --ignore-not-found --wait=true >/dev/null
        ok "Deployment · PVC 削除"
    fi
    if [ -n "$ss" ]; then
        local i
        for i in $(seq 1 30); do
            [[ "$(slot_state)" == *,true ]] || break
            sleep 2
        done
        [[ "$(slot_state)" == *,true ]] && die "スロット $SLOT がまだ使われている(active) — スタンバイが別の場所で動いていないか確認"
        sql "select pg_drop_replication_slot('$SLOT')" >/dev/null
        ok "スロット $SLOT 削除"
    fi
    echo "  残したもの: 複製アカウント $ROLE · Secret $SECRET · max_slot_wal_keep_size — 再び付けるときそのまま使う(prepare が飛ばす)"
}

# ---------------------------------------------------------------- metrics · monitor

# 今の primary(= postgres Service の後ろの Deployment — 昇格後はスタンバイ)に一回だけ問い合わせる。7 個の値 — 一行、空白区切り。
metrics() {
    local dep row configured active retained lost streaming lag_s lag_b v
    dep="$(svc_target)"; dep="${dep:-$PRIMARY}"
    [[ "$dep" =~ ^[a-z0-9-]+$ ]] || die "Service のセレクタがおかしい: $dep"
    [ -d "$TEXTFILE_DIR" ] || die "textfile ディレクトリがない: $TEXTFILE_DIR"
    row="$(kc exec "deploy/$dep" -c postgres -- psql -U postgres -tA -F ' ' -v ON_ERROR_STOP=1 -c "select
        (select count(*) from pg_replication_slots where slot_name = '$SLOT'),
        coalesce((select active::int from pg_replication_slots where slot_name = '$SLOT'), 0),
        coalesce((select pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)::bigint from pg_replication_slots where slot_name = '$SLOT'), 0),
        coalesce((select (wal_status = 'lost')::int from pg_replication_slots where slot_name = '$SLOT'), 0),
        coalesce((select (state = 'streaming')::int from pg_stat_replication where application_name = '$APP_NAME' limit 1), 0),
        coalesce((select round(extract(epoch from replay_lag)::numeric, 3) from pg_stat_replication where application_name = '$APP_NAME' limit 1), 0),
        coalesce((select pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)::bigint from pg_stat_replication where application_name = '$APP_NAME' limit 1), 0)")" \
        || die "primary($dep)に問い合わせられなかった — 指標ファイルはそのまま残す(古くなれば PgStandbyMetricsStale)"
    read -r configured active retained lost streaming lag_s lag_b <<<"$row"
    for v in "$configured" "$active" "$retained" "$lost" "$streaming" "$lag_s" "$lag_b"; do
        [[ "$v" =~ ^-?[0-9]+(\.[0-9]+)?$ ]] || die "クエリ結果の形がおかしい: '$row' — 指標ファイルはそのまま残す"
    done
    local tmp
    tmp="$(mktemp "$TEXTFILE_DIR/.pg_standby.prom.XXXXXX")"
    cat > "$tmp" <<EOF
# HELP pg_standby_configured 1 = primary にスタンバイのスロットがある(監視対象)。0 なら他の指標の警報は鳴らない。
# TYPE pg_standby_configured gauge
pg_standby_configured{slot="$SLOT"} $configured
# HELP pg_standby_streaming 1 = スタンバイが primary からストリーミング中(pg_stat_replication state=streaming)。
# TYPE pg_standby_streaming gauge
pg_standby_streaming{application_name="$APP_NAME"} $streaming
# HELP pg_standby_replay_lag_seconds スタンバイの再生遅延(秒, pg_stat_replication.replay_lag — 書き込みがなければ 0 に戻る)。
# TYPE pg_standby_replay_lag_seconds gauge
pg_standby_replay_lag_seconds{application_name="$APP_NAME"} $lag_s
# HELP pg_standby_replay_lag_bytes primary の現在の WAL とスタンバイが再生した WAL の差(バイト)。
# TYPE pg_standby_replay_lag_bytes gauge
pg_standby_replay_lag_bytes{application_name="$APP_NAME"} $lag_b
# HELP pg_standby_slot_active 1 = スロットにスタンバイが接続している。
# TYPE pg_standby_slot_active gauge
pg_standby_slot_active{slot="$SLOT"} $active
# HELP pg_standby_slot_retained_bytes スロットが primary に保持させている WAL(バイト) — max_slot_wal_keep_size を超えるとスロットが捨てられる。
# TYPE pg_standby_slot_retained_bytes gauge
pg_standby_slot_retained_bytes{slot="$SLOT"} $retained
# HELP pg_standby_slot_lost 1 = スロットが捨てられた(wal_status=lost) — スタンバイを受け取り直す必要がある。
# TYPE pg_standby_slot_lost gauge
pg_standby_slot_lost{slot="$SLOT"} $lost
# HELP pg_standby_metrics_last_success_timestamp_seconds このファイルを最後に書き込みに成功した時刻(Unix 秒)。
# TYPE pg_standby_metrics_last_success_timestamp_seconds gauge
pg_standby_metrics_last_success_timestamp_seconds $(date +%s)
EOF
    chmod 644 "$tmp"
    mv -f "$tmp" "$TEXTFILE_DIR/pg_standby.prom"
    echo "pg_standby.prom — primary=$dep configured=$configured streaming=$streaming lag=${lag_s}s/${lag_b}B slot_active=$active retained=$retained lost=$lost"
}

unit_service() {
    cat <<EOF
[Unit]
Description=ecommerce-msa — PostgreSQL スタンバイ監視指標(ops/65 metrics → $TEXTFILE_DIR/pg_standby.prom)
[Service]
Type=oneshot
Environment=KUBECONFIG=/etc/rancher/k3s/k3s.yaml
Environment=PATH=/usr/local/bin:/usr/local/sbin:/usr/bin:/bin
Environment=NS=$NS
Environment=PRIMARY=$PRIMARY
Environment=SLOT=$SLOT
Environment=APP_NAME=$APP_NAME
Environment=TEXTFILE_DIR=$TEXTFILE_DIR
ExecStart=$INSTALL_PATH metrics
EOF
}

unit_timer() {
    cat <<EOF
[Unit]
Description=ecommerce-msa — PostgreSQL スタンバイ監視指標 1 分ごと(ops/65)
[Timer]
OnBootSec=1min
OnUnitActiveSec=1min
AccuracySec=10s
[Install]
WantedBy=timers.target
EOF
}

# 同じ版がすでに入って動いていればすることなし — 違えば(スクリプト・ユニットが変わっていれば)入れ直す
monitor_install() {
    lock
    local svc="$SYSTEMD_DIR/$UNIT.service" tim="$SYSTEMD_DIR/$UNIT.timer" same=1
    $SUDO cmp -s "$0" "$INSTALL_PATH" 2>/dev/null || same=0
    [ "$($SUDO cat "$svc" 2>/dev/null)" = "$(unit_service)" ] || same=0
    [ "$($SUDO cat "$tim" 2>/dev/null)" = "$(unit_timer)" ] || same=0
    $SUDO systemctl is-active --quiet "$UNIT.timer" 2>/dev/null || same=0
    if [ "$same" = 1 ]; then
        ok "監視タイマー $UNIT.timer — 同じ版がすでに動いている、やることなし"
        return 0
    fi
    say "監視のインストール — $INSTALL_PATH · $UNIT.service · $UNIT.timer(1 分) → $TEXTFILE_DIR/pg_standby.prom"
    confirm "本番ノードに監視タイマーを入れる(読むだけのクエリ · 指標ファイル一つ)"
    local t
    t="$(mktemp)"; trap 'rm -f -- "${t:-}"' EXIT
    $SUDO install -m 0755 "$0" "$INSTALL_PATH"
    unit_service > "$t"; $SUDO install -m 0644 "$t" "$svc"
    unit_timer > "$t";   $SUDO install -m 0644 "$t" "$tim"
    rm -f -- "$t"
    $SUDO systemctl daemon-reload
    $SUDO systemctl enable --now "$UNIT.timer" >/dev/null 2>&1
    $SUDO systemctl start "$UNIT.service" || die "初回実行が失敗した — journalctl -u $UNIT.service"
    ok "インストール · 初回実行完了 — 指標: $TEXTFILE_DIR/pg_standby.prom"
    echo "  Prometheus が警報グループ postgres-standby を読むには観測スタックを立ち上げ直す(ルールファイルが変わったチェックアウトで — /-/reload は無効)"
}

monitor_remove() {
    lock
    local svc="$SYSTEMD_DIR/$UNIT.service" tim="$SYSTEMD_DIR/$UNIT.timer" any=0
    for f in "$svc" "$tim" "$INSTALL_PATH" "$TEXTFILE_DIR/pg_standby.prom"; do $SUDO test -e "$f" && any=1; done
    if [ "$any" = 0 ]; then ok "監視は入っていない — やることなし"; return 0; fi
    confirm "監視タイマー · コピー · 指標ファイルを外す"
    $SUDO systemctl disable --now "$UNIT.timer" >/dev/null 2>&1 || true
    $SUDO rm -f -- "$svc" "$tim" "$INSTALL_PATH" "$TEXTFILE_DIR/pg_standby.prom"
    $SUDO systemctl daemon-reload
    ok "監視を外した"
}

case "$ACTION" in
    check|status) check ;;
    prepare)      prepare ;;
    apply)        apply ;;
    promote)      promote ;;
    remove)       remove ;;
    metrics)      metrics ;;
    monitor-install) monitor_install ;;
    monitor-remove)  monitor_remove ;;
    help|-h|--help) sed -n '2,36p' "$0" ;;
    *) die "不明な動作: $ACTION (check · prepare · apply · promote · remove · metrics · monitor-install · monitor-remove)" ;;
esac
