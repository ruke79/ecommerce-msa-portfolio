#!/usr/bin/env bash
# 運用アクション 74 — PostgreSQL の計画的な主 DB 切り替え(switchover): Ampere → 主 DB ノード (docs/114 §4 · k8s/92)
#
# ops/65 promote は障害用(主 DB が Ready なら拒否)だ. これは主 DB が生きているときに **失う書き込みなしで** 移す:
#
#   ./ops/74-pg-switchover.sh check      # 読み取りのみ — 今の段階 · 条件(新スタンバイのストリーミング · 遅延 · ノード · スロット · 保存した元テンプレート)
#   ./ops/74-pg-switchover.sh run        # ① 元テンプレート保存 ② 書き込み停止(default_transaction_read_only · 書き込みトランザクション終了)
#                                        # ③ 新スタンバイの遅延 0 ④ データノードスタンバイのスロットを新側に ⑤ 旧主 DB をきれいに停止(0)
#                                        # ⑥ 新スタンバイを停止(0) ⑦ Deployment postgres を DB ノード · pg-db-data に変更(まだ復旧中)
#                                        # ⑧ 昇格 — この瞬間に書き込みが再開する(Service はそのまま app=postgres)
#   ./ops/74-pg-switchover.sh rollback   # ⑧ の前まで — 元テンプレートに戻し旧主 DB を再起動して書き込みを開く. 昇格後は拒否(FORCE=1)
#   ./ops/74-pg-switchover.sh finish     # 確認後 — データノードスタンバイが新主 DB に従うか · postgres-db Deployment(0) 削除(PVC は残す)
#   ./ops/74-pg-switchover.sh render     # 切り替え後の k8s/90 postgres = k8s/90 + k8s-overlays/postgres-db-node(このスクリプトの既定値) — 描画のみ
#   ./ops/74-pg-switchover.sh diff       # その形 ↔ クラスタ(ecommerce.io/infra=postgres) — 差分があれば 1
#   ./ops/74-pg-switchover.sh apply-manifest   # 昇格後のみ · バックアップ窓の外 · 差分を見せて尋ねる — そのラベルだけ apply
#
# 戻しの境界は ⑧(昇格)だ: その前は旧主 DB が最後の書き込みまで持っていて誰も新側に書いていない. 昇格後は前に向かって直す.
# ⑤で旧主 DB は SIGTERM(fast shutdown)で止まる — 最後の WAL(終了チェックポイント)までスタンバイに送ってから終わる.
# データノードスタンバイ(k8s/91)は Service に従って新主 DB に付く — スロット(standby_oci2)を ④で新スタンバイに先に作っておき
# 昇格後の新タイムラインをそのまま追う(スロットは昇格しても残る).
#
# ガード: 済んだ段階は繰り返さない(段階はクラスタの状態から読む) · flock · 変える前に尋ねる(YES=1) · バックアップ窓(02:00 ~ 06:00 UTC) 拒否.
# 終わったら同じ窓で: ACTION=setup ./ops/29-enable-pitr-in-cluster.sh(PITR — アーカイブ PVC は pg-db-wal-archive) · k8s/90 を新しい形でコミット
# (それまでは k8s/90 の postgres を apply しない — 旧ノード · 旧 PVC に戻る = 古いデータ).
#
# 環境変数: NS=postgres · PRIMARY=postgres · NEW=postgres-db · NEW_APP=standby-db · DATA_SLOT=standby_oci2 · DATA_STANDBY=postgres-standby · DB_LABEL=ecommerce.io/db ·
#            NEW_PVC=pg-db-data · NEW_ARCHIVE_PVC=pg-db-wal-archive · SB=4GB · ECS=10GB · MEM_REQ=6Gi · MEM_LIMIT=12Gi ·
#            FREEZE_WAIT=60 · LAG_WAIT=120 · STOP_WAIT=180 · STATE_DIR=~/.ecommerce-msa/pg-switchover · LOCK_FILE=/tmp/ecommerce-pg-switchover.lock ·
#            YES=1 · FORCE=1(rollback — 昇格後でも) · ALLOW_BACKUP_WINDOW=1 · NOW_HOUR(試験)
# 試験: PgSwitchoverScriptTest
set -euo pipefail

ACTION="${1:-check}"
NS="${NS:-postgres}"
PRIMARY="${PRIMARY:-postgres}"
NEW="${NEW:-postgres-db}"
NEW_APP="${NEW_APP:-standby-db}"
DATA_SLOT="${DATA_SLOT:-standby_oci2}"
DATA_STANDBY="${DATA_STANDBY:-postgres-standby}"
DB_LABEL="${DB_LABEL:-ecommerce.io/db}"
NEW_PVC="${NEW_PVC:-pg-db-data}"
NEW_ARCHIVE_PVC="${NEW_ARCHIVE_PVC:-pg-db-wal-archive}"
SB="${SB:-4GB}"
ECS="${ECS:-10GB}"
MEM_REQ="${MEM_REQ:-6Gi}"
MEM_LIMIT="${MEM_LIMIT:-12Gi}"
FREEZE_WAIT="${FREEZE_WAIT:-60}"
LAG_WAIT="${LAG_WAIT:-120}"
STOP_WAIT="${STOP_WAIT:-180}"
STATE_DIR="${STATE_DIR:-$HOME/.ecommerce-msa/pg-switchover}"
LOCK_FILE="${LOCK_FILE:-/tmp/ecommerce-pg-switchover.lock}"
SAVED="$STATE_DIR/$PRIMARY-before.json"

say()  { printf '>>> %s\n' "$*"; }
ok()   { printf '  ✅ %s\n' "$*"; }
skip() { printf '  ⏭️  %s\n' "$*"; }
warn() { printf '  ⚠️  %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

for v in NS PRIMARY NEW NEW_APP NEW_PVC NEW_ARCHIVE_PVC DATA_STANDBY; do [[ "${!v}" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?$ ]] || die "$v の形がおかしい: ${!v}"; done
[[ "$DATA_SLOT" =~ ^[a-z_][a-z0-9_]*$ ]] || die "DATA_SLOT の形がおかしい: $DATA_SLOT"
[[ "$DB_LABEL" =~ ^ecommerce\.io/[a-z]+$ ]] || die "DB_LABEL の形がおかしい: $DB_LABEL"
[[ "$SB" =~ ^[0-9]+(MB|GB)$ && "$ECS" =~ ^[0-9]+(MB|GB)$ ]] || die "SB · ECS は <数>MB · <数>GB"
[[ "$MEM_REQ" =~ ^[0-9]+(Mi|Gi)$ && "$MEM_LIMIT" =~ ^[0-9]+(Mi|Gi)$ ]] || die "MEM_REQ · MEM_LIMIT は <数>Mi · <数>Gi"
for v in FREEZE_WAIT LAG_WAIT STOP_WAIT; do [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v は秒(整数)"; done

kc() { kubectl -n "$NS" "$@"; }
sql_on()  { kc exec "deploy/$1" -c postgres -- psql -U postgres -tA -v ON_ERROR_STOP=1 -c "$2"; }
q()       { { sql_on "$1" "$2" 2>/dev/null || true; } | tr -d '[:space:]'; }   # 応答がなければ空値
replicas() { local r; r="$(kc get deploy "$1" -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"; echo "${r:-}"; }
ready()    { local r; r="$(kc get deploy "$1" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)"; echo "${r:-0}"; }
# 終わったポッド(Error · Completed — 以前に死んだ残骸)は数えない. 2026-12-07 実習リハーサル: 数日前の Error ポッド三つのせいで
# 旧主 DB が止まったのに「180秒以内に止まらなかった」で中断した(書き込みを止めたまま 3分).
pods_of()  { kc get pods -l "app=$1" --no-headers --field-selector=status.phase!=Failed,status.phase!=Succeeded 2>/dev/null | wc -l | tr -d ' '; }
has_data_standby() { kc get deploy "$DATA_STANDBY" >/dev/null 2>&1; }
primary_on_db_node() { [ "$(kc get deploy "$PRIMARY" -o jsonpath="{.spec.template.spec.nodeSelector.ecommerce\.io/db}" 2>/dev/null || true)" = "true" ]; }

confirm() {
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "確認の質問に答える端末がない — 変えるなら YES=1 で明示する"
    local a
    read -r -p "  $1 — 進めますか? [y/N] " a
    case "$a" in y|Y) ;; *) die "中止する" ;; esac
}
lock() {
    command -v flock >/dev/null 2>&1 || die "flock がない(util-linux)"
    exec 9>"$LOCK_FILE"
    flock -n 9 || die "別の ops/74 · TARGET=db ops/65 が動いている($LOCK_FILE)"
}
backup_window() {
    [ "${ALLOW_BACKUP_WINDOW:-}" = "1" ] && return 1
    local h="${NOW_HOUR:-$(date -u +%H)}"; h=$((10#$h))
    [ "$h" -ge 2 ] && [ "$h" -lt 6 ]
}
wait_gone() {   # wait_gone <app> <秒>
    local i
    for ((i = 0; i < $2; i += 2)); do [ "$(pods_of "$1")" = "0" ] && return 0; sleep 2; done
    return 1
}

# 段階 — クラスタの状態から読む(ファイルではなく): before · patched(テンプレートは DB ノード, まだ復旧中) · promoted
stage() {
    if primary_on_db_node; then
        case "$(q "$PRIMARY" "select pg_is_in_recovery()")" in
            f) echo promoted ;;
            *) echo patched ;;
        esac
    else
        echo before
    fi
}

# ---------------------------------------------------------------- check

check() {
    say "主 DB 切り替え状態 — $NS (読み取りのみ)"
    local st node rec lag
    st="$(stage)"
    echo "  · 段階: $st"
    node="$(kubectl get nodes -l "$DB_LABEL=true" --no-headers 2>/dev/null | awk '$2 == "Ready" { print $1; exit }')"
    if [ -n "$node" ]; then ok "DB ノード $node Ready"; else warn "Ready な DB ノード($DB_LABEL=true)がない"; fi
    if [ -f "$SAVED" ]; then ok "元テンプレート保存済み: $SAVED"; else echo "  · 元テンプレートはまだ保存していない(run が最初に行う)"; fi
    case "$st" in
        before)
            rec="$(q "$NEW" "select pg_is_in_recovery()")"
            case "$rec" in
                t) ok "新スタンバイ $NEW — 復旧中" ;;
                f) warn "新スタンバイ $NEW が昇格している — 手で判断" ;;
                *) warn "新スタンバイ $NEW が応答しない(TARGET=db ./ops/65-pg-standby.sh apply)" ;;
            esac
            lag="$(q "$PRIMARY" "select state || ',' || coalesce(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)::bigint, -1) from pg_stat_replication where application_name = '$NEW_APP'")"
            if [[ "$lag" == streaming,* ]]; then ok "レプリケーション $NEW_APP streaming · 遅延 ${lag#streaming,} バイト"; else warn "レプリケーション $NEW_APP が streaming でない('${lag:-なし}')"; fi
            echo "  · 主 DB 書き込み停止: $(q "$PRIMARY" "show default_transaction_read_only")" ;;
        patched)
            warn "テンプレートは DB ノードに変わりまだ昇格前 — run で続けるか rollback" ;;
        promoted)
            ok "主 DB は DB ノード(昇格済み)"
            local s; s="$(q "$PRIMARY" "select active::text from pg_replication_slots where slot_name = '$DATA_SLOT'")"
            echo "  · データノードスタンバイのスロット $DATA_SLOT: active=${s:-なし}"
            echo "  · 次: finish" ;;
    esac
    return 0
}

# ---------------------------------------------------------------- run

freeze() {
    sql_on "$PRIMARY" "ALTER SYSTEM SET default_transaction_read_only = on" >/dev/null
    sql_on "$PRIMARY" "select pg_reload_conf()" >/dev/null
    ok "書き込み停止(default_transaction_read_only = on, 再読み込み) — 新しいトランザクションは読み取りのみ"
    local i n=""
    for ((i = 0; i < FREEZE_WAIT; i += 2)); do
        n="$(q "$PRIMARY" "select count(*) from pg_stat_activity where backend_type = 'client backend' and backend_xid is not null and pid <> pg_backend_pid()")"
        [ "$n" = "0" ] && break
        sleep 2
    done
    if [ "$n" != "0" ]; then
        warn "書き込みトランザクション ${n:-?}個が ${FREEZE_WAIT}秒以内に終わらなかった — 切断する(その要求は失敗, アプリが再試行する)"
        sql_on "$PRIMARY" "select count(pg_terminate_backend(pid)) from pg_stat_activity where backend_type = 'client backend' and backend_xid is not null and pid <> pg_backend_pid()" >/dev/null
    fi
    ok "開いている書き込みトランザクション 0"
}

unfreeze_old() {
    sql_on "$PRIMARY" "ALTER SYSTEM RESET default_transaction_read_only" >/dev/null
    sql_on "$PRIMARY" "select pg_reload_conf()" >/dev/null
}

# テンプレート変更 — ノード · テイント許容 · 二つの PVC · メモリ · /dev/shm. 名前 · ラベル(app=postgres) · Service はそのまま.
# 引数は今のテンプレートのものを守り shared_buffers · effective_cache_size の値だけ変える(max_connections などを失わないように —
# スタンバイ · 昇格後の主 DB が同じ値である必要がある). nodeSelector は丸ごと替える(旧ノードの条件が残ると起動先がない).
# 2026-12-07 実習リハーサルの準備で判明した: 実習の主 DB は max_connections=300 · nodeSelector ecommerce.io/data だった.
# ⚠️ nodeSelector はこの strategic パッチに入れず JSON パッチ(nodeselector_json — マップ丸ごと)で先に替える. 2026-12-08 本番切り替え:
# strategic の `"$patch": "replace"` が k3s v1.30 で一緒に入れたキーまで消しテンプレートの nodeSelector が空になった — 段階を before と
# 読み finish が詰まった(ポッドは local-path PV のノード条件のおかげで db-node に起動した). 替えた後はテンプレートを読み直して確認する.
patch_json() {
    kc get deploy "$PRIMARY" -o json | DB_LABEL="$DB_LABEL" SB="$SB" ECS="$ECS" MEM_REQ="$MEM_REQ" MEM_LIMIT="$MEM_LIMIT" \
        NEW_PVC="$NEW_PVC" NEW_ARCHIVE_PVC="$NEW_ARCHIVE_PVC" python3 -c '
import json, os, sys
e = os.environ
cur = json.load(sys.stdin)
cs = cur.get("spec", {}).get("template", {}).get("spec", {}).get("containers", [])
args = next((c.get("args", []) for c in cs if c.get("name") == "postgres"), [])
want = {"shared_buffers": e["SB"], "effective_cache_size": e["ECS"]}
out, seen = [], set()
for a in args:
    k = a.split("=", 1)[0] if "=" in a else None
    if k in want:
        out.append(k + "=" + want[k]); seen.add(k)
    else:
        out.append(a)
for k, v in want.items():
    if k not in seen:
        out += ["-c", k + "=" + v]
patch = {"spec": {"replicas": 1, "template": {"spec": {
    "tolerations": [{"key": e["DB_LABEL"], "operator": "Equal", "value": "true", "effect": "NoSchedule"}],
    "containers": [{"name": "postgres", "args": out,
        "resources": {"requests": {"cpu": "500m", "memory": e["MEM_REQ"]}, "limits": {"memory": e["MEM_LIMIT"]}},
        "volumeMounts": [{"name": "dshm", "mountPath": "/dev/shm"}]}],
    "volumes": [
        {"name": "data", "persistentVolumeClaim": {"claimName": e["NEW_PVC"]}},
        {"name": "wal-archive", "persistentVolumeClaim": {"claimName": e["NEW_ARCHIVE_PVC"]}},
        {"name": "dshm", "emptyDir": {"medium": "Memory", "sizeLimit": "1Gi"}}]}}}}
print(json.dumps(patch))'
}
nodeselector_json() { printf '[{"op":"add","path":"/spec/template/spec/nodeSelector","value":{"%s":"true"}}]' "$DB_LABEL"; }

run() {
    lock
    local st
    st="$(stage)"
    if [ "$st" = "promoted" ]; then ok "既に替えた(DB ノード · 昇格) — 次: finish"; return 0; fi
    backup_window && die "バックアップ窓(02:00 ~ 06:00 UTC) — postgres-backup · restore-drill と重なる(ALLOW_BACKUP_WINDOW=1 でのみ)"
    if [ "$st" = "before" ]; then
        [ "$(kc get svc "$PRIMARY" -o jsonpath='{.spec.selector.app}' 2>/dev/null || true)" = "$PRIMARY" ] \
            || die "Service $PRIMARY のセレクタが app=$PRIMARY でない — 障害昇格(ops/65 promote) 後の状態かもしれない, 手で"
        [ "$(ready "$PRIMARY")" = "1" ] || die "主 DB $PRIMARY が Ready でない — 障害なら ops/65 promote"
        [ "$(q "$PRIMARY" "select pg_is_in_recovery()")" = "f" ] || die "主 DB $PRIMARY が書き込み可能な状態でない"
        [ "$(q "$NEW" "select pg_is_in_recovery()")" = "t" ] || die "新スタンバイ $NEW が復旧中でない — TARGET=db ./ops/65-pg-standby.sh apply · check"
        [[ "$(q "$PRIMARY" "select state from pg_stat_replication where application_name = '$NEW_APP'")" == streaming ]] \
            || die "レプリケーション $NEW_APP が streaming でない"
        kubectl get nodes -l "$DB_LABEL=true" --no-headers 2>/dev/null | awk '$2 == "Ready"' | grep -q . || die "Ready な DB ノードがない"

        say "主 DB 切り替え — $PRIMARY(今のノード) → $DB_LABEL ノード · PVC $NEW_PVC. 書き込み停止は数分, 戻しは昇格前まで"
        confirm "書き込みを止めて主 DB を移す"

        # ① 元テンプレート — rollback の基準(一度だけ書く — 既にあれば上書きしない)
        mkdir -p "$STATE_DIR"; chmod 700 "$STATE_DIR"
        if [ -s "$SAVED" ]; then
            skip "元テンプレートは既に保存してある: $SAVED"
        else
            kc get deploy "$PRIMARY" -o json > "$SAVED.tmp" && mv "$SAVED.tmp" "$SAVED"
            ok "元テンプレート保存: $SAVED"
        fi

        # ② 書き込み停止
        freeze

        # ③ 新スタンバイの遅延 0 — チェックポイント後の LSN まで再生
        sql_on "$PRIMARY" "CHECKPOINT" >/dev/null
        local lsn i caught=0
        lsn="$(q "$PRIMARY" "select pg_current_wal_lsn()")"
        for ((i = 0; i < LAG_WAIT; i += 2)); do
            [ "$(q "$PRIMARY" "select (replay_lsn >= '$lsn'::pg_lsn)::text from pg_stat_replication where application_name = '$NEW_APP'")" = "true" ] && { caught=1; break; }
            sleep 2
        done
        if [ "$caught" = 0 ]; then
            unfreeze_old
            die "新スタンバイが ${LAG_WAIT}秒以内に $lsn まで追いつけなかった — 書き込みを再開した(何も移していない)"
        fi
        ok "新スタンバイ再生 ≥ $lsn"

        # ④ データノードスタンバイのスロットを新側に先に — 昇格後に新タイムラインをすぐ追えるように(スタンバイで作ったスロットは昇格しても残る)
        if ! has_data_standby; then
            skip "データノードスタンバイ($DATA_STANDBY)がない — スロットを作らない(誰も使わないスロットは WAL を際限なく抱える)"
        elif [ -n "$(q "$NEW" "select 1 from pg_replication_slots where slot_name = '$DATA_SLOT'")" ]; then
            skip "新側にスロット $DATA_SLOT が既にある"
        else
            sql_on "$NEW" "select pg_create_physical_replication_slot('$DATA_SLOT', true)" >/dev/null
            ok "新側にスロット $DATA_SLOT(今の再生位置から WAL を抱える)"
        fi

        # ⑤ 旧主 DB をきれいに停止 — fast shutdown は終了チェックポイントまでスタンバイに送る
        kc scale "deploy/$PRIMARY" --replicas=0 >/dev/null
        wait_gone "$PRIMARY" "$STOP_WAIT" || die "旧主 DB のポッドが ${STOP_WAIT}秒以内に止まらなかった — ./ops/74-pg-switchover.sh rollback"
        ok "旧主 DB 停止(0)"
        sleep "${SETTLE:-3}"   # 最後の WAL が届く間
        local rcv rpl
        rcv="$(q "$NEW" "select pg_last_wal_receive_lsn()")"; rpl="$(q "$NEW" "select pg_last_wal_replay_lsn()")"
        [ -n "$rcv" ] && [ "$rcv" = "$rpl" ] || die "新スタンバイの受信位置($rcv)と再生位置($rpl)が異なる — 少し後に再度 run、さもなくば rollback"
        ok "新スタンバイ 受信 = 再生 = $rpl(旧主 DB の最後の WAL)"

        # ⑥ 新スタンバイ停止 — 同じ PVC を Deployment postgres が開く(二つが同時に開くと破損)
        kc scale "deploy/$NEW" --replicas=0 >/dev/null
        wait_gone "$NEW" "$STOP_WAIT" || die "新スタンバイのポッドが止まらなかった — rollback"
        ok "新スタンバイ停止(0)"

        # ⑦ テンプレート差し替え — 同じ名前の postgres が DB ノードの PVC で起動する(standby.signal があるのでまだ復旧中 = 書き込みなし)
        local pj; pj="$(patch_json)" || die "テンプレート差し替えを作れなかった(python3) — 新スタンバイは 0、旧主 DB も 0: rollback"
        # nodeSelector を先に(replicas 0 — ポッドを作らない) → 残り(replicas 1)。ポッドは一度だけ起動する
        kc patch deploy "$PRIMARY" --type json -p "$(nodeselector_json)" >/dev/null \
            || die "nodeSelector を変えられなかった — 新スタンバイは 0、旧主 DB も 0: rollback"
        kc patch deploy "$PRIMARY" --type strategic -p "$pj" >/dev/null
        primary_on_db_node || die "テンプレートの nodeSelector が $DB_LABEL=true ではない — 昇格していない: kubectl -n $NS get deploy $PRIMARY -o yaml を確認後 rollback"
        ok "Deployment $PRIMARY → $DB_LABEL ノード · $NEW_PVC · shared_buffers=$SB · 上限 $MEM_LIMIT"
    else
        skip "テンプレートは既に DB ノードに変わっている — 昇格から続ける"
    fi
    kc rollout status "deploy/$PRIMARY" --timeout=600s >/dev/null || die "新主 DB が起動しなかった — kubectl -n $NS describe pod -l app=$PRIMARY · 戻すなら rollback"
    [ "$(q "$PRIMARY" "select pg_is_in_recovery()")" = "t" ] || die "新ポッドが復旧中ではない — 手で確認(昇格していない)"
    ok "新主 DB ポッド Ready · 復旧中(書き込みなし)"

    # ⑧ 昇格 — ここから書き込みが再び開く(戻しの境界)
    confirm "昇格する(この後は rollback しない)"
    sql_on "$PRIMARY" "select pg_promote()" >/dev/null
    local i
    for i in $(seq 1 30); do [ "$(q "$PRIMARY" "select pg_is_in_recovery()")" = "f" ] && break; sleep 2; done
    [ "$(q "$PRIMARY" "select pg_is_in_recovery()")" = "f" ] || die "昇格が終わっていない — kubectl -n $NS logs deploy/$PRIMARY"
    if [ "$(q "$PRIMARY" "show default_transaction_read_only")" != "off" ]; then
        sql_on "$PRIMARY" "ALTER SYSTEM RESET default_transaction_read_only" >/dev/null
        sql_on "$PRIMARY" "select pg_reload_conf()" >/dev/null
    fi
    ok "昇格 · 書き込み開放(default_transaction_read_only = off)"
    echo
    echo "  次(同じウィンドウ):"
    echo "    1) スモーク — サイト 200 · 注文一件 · サービス health · 指標 11 up · アプリログの接続エラーが止むか"
    echo "    2) ./ops/74-pg-switchover.sh finish        # データノードのスタンバイが新主 DB に追従するか · postgres-db 整理"
    echo "    3) ACTION=setup ./ops/29-enable-pitr-in-cluster.sh   # PITR(再起動一回 — アーカイブ PVC $NEW_ARCHIVE_PVC)"
    echo "    4) k8s/90 の postgres を新しい形でコミットするまでそのブロックを apply しない(旧ノード · 旧 PVC = 旧データ)"
}

# ---------------------------------------------------------------- rollback

rollback() {
    lock
    local st
    st="$(stage)"
    if [ "$st" = "promoted" ] && [ "${FORCE:-}" != "1" ]; then
        die "新主 DB は既に昇格した — その後の書き込みを失う。前へ直す(docs/114 §4-4)。本当なら FORCE=1"
    fi
    say "戻し — 元のテンプレートで旧主 DB を再び起動し書き込みを開く"
    confirm "戻す"
    if [ "$st" != "before" ]; then
        [ -s "$SAVED" ] || die "元のテンプレートがない($SAVED) — 手で"
        kc scale "deploy/$PRIMARY" --replicas=0 >/dev/null
        wait_gone "$PRIMARY" "$STOP_WAIT" || die "新側のポッドが止まらなかった"
        # 保存したオブジェクトをそのまま — resourceVersion · status を外して無条件に上書きする
        python3 -c 'import json,sys; o=json.load(open(sys.argv[1])); m=o["metadata"]
for k in ("resourceVersion","uid","creationTimestamp","generation","managedFields"): m.pop(k,None)
o.pop("status",None); json.dump(o,sys.stdout)' "$SAVED" | kc replace -f - >/dev/null
        ok "Deployment $PRIMARY ← 元のテンプレート"
    elif [ "$(replicas "$PRIMARY")" = "0" ]; then
        kc scale "deploy/$PRIMARY" --replicas=1 >/dev/null
        ok "旧主 DB → 1"
    fi
    kc rollout status "deploy/$PRIMARY" --timeout=600s >/dev/null || die "旧主 DB が起動しなかった — kubectl -n $NS describe pod -l app=$PRIMARY"
    unfreeze_old
    ok "旧主 DB 書き込み開放"
    # 次の run がこの版を再利用しないよう片付ける — その間にテンプレートが変わると戻しが古い版に行く(2026-12-07 実習: 二回目の run が前回のファイルを再利用)
    [ -f "$SAVED" ] && mv -f "$SAVED" "$SAVED.rolled-back-$(date -u +%Y%m%dT%H%M%SZ)"
    if [ "$(replicas "$NEW")" = "0" ]; then
        if [ "$st" = "promoted" ]; then
            warn "新側は昇格していた — その PVC でスタンバイを戻せない: TARGET=db ./ops/65-pg-standby.sh remove → prepare → apply(取り直し)"
        else
            kc scale "deploy/$NEW" --replicas=1 >/dev/null
            ok "新スタンバイ → 1(再び追従する)"
        fi
    fi
    [ "$st" = "promoted" ] && warn "データノードのスタンバイが新しいタイムラインに追従したなら旧主 DB に追従できない — ./ops/65-pg-standby.sh check、駄目なら remove → apply"
    return 0
}

# ---------------------------------------------------------------- finish

finish() {
    lock
    [ "$(stage)" = "promoted" ] || die "まだ切り替えていない(段階 $(stage)) — 先に run"
    say "仕上げ — データノードのスタンバイ · postgres-db 整理"
    local i s=""
    if ! has_data_standby; then
        skip "データノードのスタンバイ($DATA_STANDBY)がない"
    else
    for i in $(seq 1 30); do
        s="$(q "$PRIMARY" "select active::text from pg_replication_slots where slot_name = '$DATA_SLOT'")"
        [ "$s" = "true" ] && break
        sleep 2
    done
    if [ "$s" = "true" ]; then
        ok "データノードのスタンバイが新主 DB に接続した(スロット $DATA_SLOT active)"
    else
        warn "スロット $DATA_SLOT が active ではない(${s:-なし}) — kubectl -n $NS rollout restart deploy/$DATA_STANDBY の後 ./ops/65-pg-standby.sh check"
    fi
    fi
    # 旧主 DB の standby_db スロットは旧側(停止)に残り害はない。新側の standby_db スロットはない(スタンバイだったので)。
    if kc get deploy "$NEW" >/dev/null 2>&1; then
        [ "$(replicas "$NEW")" = "0" ] || die "$NEW が 0 ではない — 同じ PVC を二つのポッドが開きうる、手で"
        confirm "Deployment $NEW(0) を消す — PVC $NEW_PVC · $NEW_ARCHIVE_PVC は今の主 DB のデータなので残す"
        kc delete deploy "$NEW" >/dev/null
        ok "Deployment $NEW 削除(PVC はそのまま)"
    else
        skip "Deployment $NEW — 既にない"
    fi
    echo "  残り: 一日確認後に旧ノードの PVC(pg-data · pg-wal-archive) 整理 — 消す前にノード外バックアップを確認"
    echo "           k8s/90 の postgres ブロックを新しい形(ノード · PVC · メモリ)でコミット · ops/65 monitor 指標はそのまま(Service 基準)"
}

# ---------------------------------------------------------------- 新しい形のマニフェスト(k8s/90 + オーバーレイ)
# 切替後 k8s/90 の postgres ブロック(旧ノード · 旧 PVC)をそのまま apply すると旧データに戻る — 新しい形はオーバーレイ
# k8s-overlays/postgres-db-node(このスクリプトの既定値と同じ値)で描く。90-dev-infra はオーバーレイの外なので kustomize のロード制限に
# かかる — 一時ディレクトリで(ops/71 render と同じ方式)。適用は ecommerce.io/infra=postgres のみ。
ROOT="${ROOT:-$(cd "$(dirname "$0")/.." && pwd)}"
OVERLAY="${OVERLAY:-$ROOT/k8s-overlays/postgres-db-node}"
render() {
    local dir rc=0 p
    dir="$(mktemp -d)"
    cp "$ROOT/k8s/90-dev-infra.yaml" "$dir/"
    cp "$OVERLAY"/patch-*.yaml "$dir/"
    {
        echo "# ops/74 render が作った一時ファイル — 原本は k8s/90-dev-infra.yaml + k8s-overlays/postgres-db-node/"
        echo "apiVersion: kustomize.config.k8s.io/v1beta1"
        echo "kind: Kustomization"
        echo "resources: [90-dev-infra.yaml]"
        echo "patches:"
        for p in "$dir"/patch-*.yaml; do echo "  - path: $(basename "$p")"; done
    } > "$dir/kustomization.yaml"
    if [ -n "${KUSTOMIZE:-}" ]; then "$KUSTOMIZE" build "$dir" || rc=$?; else kubectl kustomize "$dir" || rc=$?; fi
    rm -rf "$dir"
    return "$rc"
}
# 描いた結果が新しい形か — 旧 PVC を掴むなら適用しない
render_checked() {   # render_checked <ファイル>
    render > "$1" || die "レンダー失敗"
    grep -q "claimName: $NEW_PVC\$" "$1" && grep -q "claimName: $NEW_ARCHIVE_PVC\$" "$1" && grep -q "$DB_LABEL: \"true\"" "$1" \
        || die "レンダー結果に新しい形(ノード $DB_LABEL · $NEW_PVC · $NEW_ARCHIVE_PVC)がない — $OVERLAY を確認"
    ! grep -qE 'claimName: (pg-data|pg-wal-archive)$' "$1" || die "レンダー結果が旧 PVC(pg-data · pg-wal-archive)を掴む — 適用しない"
}
manifest_diff() {
    echo "════ k8s/90 postgres(新しい形) ↔ クラスター — ecommerce.io/infra=postgres ════"
    local out rc=0
    out="$(mktemp)"
    render_checked "$out"
    kubectl diff -l ecommerce.io/infra=postgres -f "$out" || rc=$?
    rm -f "$out"
    case "$rc" in
        0) ok "差分なし — リポジトリの新しい形 = 本番" ;;
        1) warn "上の差分がある — リポジトリを本番に合わせるか(オーバーレイ) apply-manifest で本番をリポジトリに合わせる"; return 1 ;;
        *) die "kubectl diff 失敗(rc=$rc)" ;;
    esac
}
apply_manifest() {
    echo "════ k8s/90 postgres を新しい形で適用 — ecommerce.io/infra=postgres のみ ════"
    primary_on_db_node || die "主 DB がまだ DB ノードにない(切替前) — この形を適用するとデータのない PVC で起動する: 先に run"
    [ "$(stage)" = promoted ] || die "主 DB が昇格していない(段階 $(stage)) — 切替中は適用しない"
    if backup_window; then die "バックアップ時間帯(02:00 ~ 06:00 UTC)だ — 変えない(ALLOW_BACKUP_WINDOW=1)"; fi
    lock
    local out rc=0
    out="$(mktemp)"
    render_checked "$out"
    kubectl diff -l ecommerce.io/infra=postgres -f "$out" || rc=$?
    case "$rc" in
        0) rm -f "$out"; ok "差分なし — 適用するものがない"; return 0 ;;
        1) ;;
        *) rm -f "$out"; die "kubectl diff 失敗(rc=$rc)" ;;
    esac
    warn "Deployment postgres のテンプレートが変わると主 DB が再起動する(Recreate — 数十秒書き込み · 読み取り断)"
    confirm "上の差分を適用"
    kubectl apply -l ecommerce.io/infra=postgres -f "$out" >/dev/null || { rm -f "$out"; die "apply 失敗"; }
    rm -f "$out"
    kc rollout status "deploy/$PRIMARY" --timeout=600s >/dev/null || die "ロールアウト失敗 — kubectl -n $NS describe pod -l app=$PRIMARY"
    primary_on_db_node && [ "$(q "$PRIMARY" "select pg_is_in_recovery()")" = f ] || die "適用後に主 DB が DB ノード · 書き込み可能ではない"
    ok "適用 — 主 DB は DB ノード · 書き込み可能"
}

case "$ACTION" in
    check|status) check ;;
    render)       render ;;
    diff)         manifest_diff ;;
    apply-manifest) apply_manifest ;;
    run)          run ;;
    rollback)     rollback ;;
    finish)       finish ;;
    help|-h|--help) sed -n '2,35p' "$0" ;;
    *) die "不明な動作: $ACTION (check · run · rollback · finish · render · diff · apply-manifest)" ;;
esac
