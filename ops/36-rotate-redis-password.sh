#!/usr/bin/env bash
#
# 運用アクション ㊱ — クラスター Redis のパスワードを **DB パスワードから分離**する(初回)、または再度変える(その後)。値は出力しない。
#
# なぜ: クラスター Redis は DB と同じパスワードを使っている — サービス設定が spring.data.redis.password を ${LOCAL_DB_PASSWORD} に
# しており、redis-auth Secret も同じ値だ(docs/00 §11.1)。一つが漏れれば両方漏れる。そして DB パスワードを変えるたびに Redis も
# 合わせる必要があり、漏らすと次の再起動で Redis を使うサービスが一斉に死ぬ(ops/27 §2)。
#
# どうやって — 途切れなく:
#   ① Redis の default ユーザーに**新しいパスワードを追加する**(ACL SETUSER default >新値)。旧値も引き続き通る。
#      redis 名前空間で redis-auth を読む Redis **すべて**(旧 redis · redis-ha · cache-redis — Pod ごと)に。一つでも失敗したら Secret は変えない。
#      Sentinel にも — 新しい値を足し(アプリは ③ の後に新しい値で Sentinel に聞く)、Redis · 他の Sentinel につなぐ値(auth-pass · sentinel-pass)を新しい値に。
#   ② ecommerce-secrets に SPRING_DATA_REDIS_PASSWORD(新値)を入れ、redis-auth も新値に。
#      環境変数 SPRING_DATA_REDIS_PASSWORD はサービス設定ファイルの ${LOCAL_DB_PASSWORD} を上書きする(Spring の優先順位)。
#   ③ ecommerce の Deployment を順に再起動する — 新しい Pod は新値で接続し、旧 Pod は旧値で動き続ける。
#   ④ その Redis を再起動する(データが先、Sentinel は後) — 新しいプロセスは redis-auth(新しい値)だけを受け付ける。**この瞬間に数秒切れる**(Recreate)。サービスは再接続する。
#      Sentinel が主を知っていれば(切り替え後): 複製 → SENTINEL FAILOVER(書き込み停止 1 秒前後) → 旧主 → Sentinel を一つずつ。主をそのまま再起動すると
#      Sentinel が複製を昇格させ、その複製を再起動するときまた移って書き込みが二回途切れる(docs/134 §3-2)。最後に主は反対側にある。
#      `--keep-old` なら飛ばす — 旧値(=DB パスワード)は次の Redis 再起動まで通る。
#
# 値は引数 · ログ · ファイルに残らない — 生成はシェル変数、受け渡しは stdin(kubectl patch --patch-file /dev/stdin、redis-cli 標準入力)。
#
# 使い方:
# 分離(または交換)の後 Redis を再起動
# Redis は再起動しない
# 何をするかだけ
#   ./ops/36-rotate-redis-password.sh --finish chat-service   # ③で止まったとき — 原因を直した後**残りだけ**を終える:
#        Secret の新値が Redis に通るか確認 → 指定した Deployment だけ再起動 → ecommerce がすべて準備できていれば④(Redis 再起動)。
#        新しいパスワードは作り直さない(最初から回し直すと全部をもう一度再起動する)。
#
# 環境変数: SKIP_DEPLOYS · SENTINEL_MASTER(ecommerce) · SYNC_WAIT(複製がつながるのを待つ秒、60) · FAILOVER_WAIT(90) · QUORUM_WAIT(Sentinel が互いに見えるのを待つ秒、30)
# 終わったら ./ops/27-check-secret-drift.sh --only redis で確認する(今は SPRING_DATA_REDIS_PASSWORD で試験する)。
set -euo pipefail

NS="${NAMESPACE:-ecommerce}"
SECRET="${SECRET:-ecommerce-secrets}"
KEEP_OLD=0; DRY=0; FINISH=0; FINISH_DEPLOYS=""
for a in "$@"; do
    case "$a" in
        --keep-old) KEEP_OLD=1 ;;
        --dry-run)  DRY=1 ;;
        --finish)   FINISH=1 ;;
        -*) sed -n '2,34p' "$0"; exit 1 ;;
        *)  [ "$FINISH" = 1 ] || { sed -n '2,34p' "$0"; exit 1; }
            FINISH_DEPLOYS="$FINISH_DEPLOYS $a" ;;
    esac
done

step() { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
die()  { printf '\033[0;31m❌ %s\033[0m\n' "$*" >&2; exit 1; }

kubectl -n "$NS" get secret "$SECRET" >/dev/null 2>&1 || die "$NS/$SECRET Secret がありません。"
command -v openssl >/dev/null || die "openssl がありません。"

# redis-auth を読む Redis をすべて探す — 旧 redis だけを変えると、同じ Secret を読む redis-ha · cache-redis は旧い値のまま残り
# Secret の新しい値を拒む(2026-12-23 実習: WRONGPASS)。サービスをそちらへ移した瞬間 · その Pod が再起動した瞬間に切れる。
#   DATA     — コンテナ redis が redis-auth を読むもの(新しいパスワードを足して確かめる先)
#   OTHERS   — ほかのコンテナだけが読むもの(Sentinel など — 再起動だけ)
#   EXECS    — ACL を掛ける Pod(Deployment は deploy/名前、StatefulSet は 名前-0 … 名前-(レプリカ数-1))
#   SENTS    — Sentinel のポッド(コンテナ sentinel が redis-auth を読むもの、ポート 26379)
DATA=""; OTHERS=""; EXECS=""; SENTS=""
while read -r obj reps conts; do
    [ -n "$obj" ] || continue
    printf '%s' "$conts" | tr ';' '\n' | grep -Eq '=(.*,)?redis-auth,' || continue
    [ "${reps:-0}" -gt 0 ] 2>/dev/null || continue
    name="${obj#*/}"
    case "${obj%%/*}" in
        Deployment)  ref="deployment/$name" ;;
        StatefulSet) ref="statefulset/$name" ;;
        *) continue ;;
    esac
    if printf '%s' "$conts" | tr ';' '\n' | grep -Eq '^redis=(.*,)?redis-auth,'; then
        DATA="$DATA $ref"
        if [ "$ref" = "deployment/$name" ]; then EXECS="$EXECS deploy/$name"
        else for i in $(seq 0 $(( reps - 1 ))); do EXECS="$EXECS $name-$i"; done; fi
    else
        OTHERS="$OTHERS $ref"
        if printf '%s' "$conts" | tr ';' '\n' | grep -Eq '^sentinel=(.*,)?redis-auth,'; then
            if [ "$ref" = "deployment/$name" ]; then SENTS="$SENTS deploy/$name"
            else for i in $(seq 0 $(( reps - 1 ))); do SENTS="$SENTS $name-$i"; done; fi
        fi
    fi
done <<EOF_TARGETS
$(kubectl -n redis get deploy,statefulset -o jsonpath='{range .items[*]}{.kind}/{.metadata.name} {.spec.replicas} {range .spec.template.spec.containers[*]}{.name}={range .env[*]}{.valueFrom.secretKeyRef.name},{end};{end}{"\n"}{end}' 2>/dev/null)
EOF_TARGETS
DATA="${DATA# }"; OTHERS="${OTHERS# }"; EXECS="${EXECS# }"; SENTS="${SENTS# }"
SENTINEL_MASTER="${SENTINEL_MASTER:-ecommerce}"
[ -n "$EXECS" ] || die "redis 名前空間に redis-auth を読む Redis がありません — マネージド Redis ならそちらのコンソールで変えて SPRING_DATA_REDIS_PASSWORD だけ入れてください。"
redis_cli() {   # redis_cli <Pod> — stdin でコマンドを受ける。認証は Pod 内の現在のパスワード — 値は Pod の外に出ない。
    kubectl -n redis exec -i "$1" -c redis -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli'
}
ping_with() {   # ping_with <Pod> — stdin のパスワードで PING。値はパイプだけで。
    kubectl -n redis exec -i "$1" -c redis -- sh -c 'REDISCLI_AUTH="$(cat)" redis-cli ping' 2>&1
}
# Sentinel 側 — 同じ方式、ポート 26379
sentinel_cli() {
    kubectl -n redis exec -i "$1" -c sentinel -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -p 26379'
}
sentinel_ping_with() {
    kubectl -n redis exec -i "$1" -c sentinel -- sh -c 'REDISCLI_AUTH="$(cat)" redis-cli -p 26379 ping' 2>&1
}
# Sentinel が Redis(auth-pass) · 他の Sentinel(sentinel-pass)へつなぐ値を替え、三つが再び互いを見るまで待つ。標準入力のパスワードで。
# 🐛 2026-12-29 の実習: Sentinel を一つずつ「新しい値を受ける」と「新しい値でつなぐ」を同時に替えたところ、先に替わった側がまだ新しい値を知らない側に拒まれ、
# その接続は 23 分たっても張り直されなかった(NOQUORUM · Redisson を使う cart · chat · order が起動できない)。だから**全員が新しい値を受けるようになった後にだけ**呼ぶ。
sentinel_adopt() {
    local pw e out i n want
    pw="$(cat)"; want=$(printf '%s\n' $SENTS | grep -c .)
    for e in $SENTS; do
        out=$(printf 'SENTINEL SET %s auth-pass %s\nSENTINEL CONFIG SET sentinel-pass %s\n' "$SENTINEL_MASTER" "$pw" "$pw" | sentinel_cli "$e" 2>&1 | tr -d '\r' | tr '\n' ' ')
        [ "$out" = "OK OK " ] || { echo "$e: Sentinel の auth-pass · sentinel-pass を替えられなかった: $(echo "$out" | cut -c1-80)"; return 1; }
    done
    for e in $SENTS; do
        i=0
        while :; do
            out=$(printf 'SENTINEL CKQUORUM %s\n' "$SENTINEL_MASTER" | sentinel_cli "$e" 2>&1 | tr -d '\r' | sed -n 1p)
            n=$(printf '%s' "$out" | sed -n 's/^OK \([0-9][0-9]*\) usable.*/\1/p')
            [ "${n:-0}" -ge "$want" ] && break
            i=$((i + 1))
            [ "$i" -lt "${QUORUM_WAIT:-30}" ] || { echo "$e: 他の Sentinel が見えない($(echo "$out" | cut -c1-60))"; return 1; }
            sleep 1
        done
        echo "  ✅ Sentinel $e — auth-pass · sentinel-pass は新しい値 · 互いに見える($n)"
    done
}
# Sentinel が知っている今の主のポッド名(redis-ha-?-0) — 知らなければ空
sentinel_master() {
    local s h
    for s in $SENTS; do
        h=$(printf 'SENTINEL get-master-addr-by-name %s\n' "$SENTINEL_MASTER" | sentinel_cli "$s" 2>/dev/null | tr -d '\r' | sed -n 1p) || true
        case "$h" in redis-ha-?-0.*) echo "${h%%.*}"; return ;; esac
    done
}
link_up() {   # link_up <ポッド> — 複製が主につながったか(最大 SYNC_WAIT 秒)
    local i
    for i in $(seq 1 "${SYNC_WAIT:-60}"); do
        printf 'INFO replication\n' | redis_cli "$1" 2>/dev/null | tr -d '\r' | grep -q '^master_link_status:up' && return 0
        sleep 1
    done
    return 1
}

# Redis を再起動してよいか — ecommerce の Deployment がすべて準備できているか。一つでも旧 Pod が残っていればその Pod は旧値を
# 持っている可能性がある(再起動前の環境変数)。その状態で Redis を再起動するとその Pod が Redis を失う。
all_ready() {
    local d bad=""
    for d in $(kubectl -n "$NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
        kubectl -n "$NS" rollout status "deploy/$d" --timeout=5s >/dev/null 2>&1 || bad="$bad $d"
    done
    NOT_READY="${bad# }"
    [ -z "$bad" ]
}

# ④ の順序 — Sentinel が主を知っていれば HA の対は 複製 → 切り替え → 旧主、その他のデータ Redis は先に、Sentinel は最後。
plan_restart() {
    MASTER_POD="$(sentinel_master)"
    PLAN_FIRST=""; PLAN_REPLICAS=""; PLAN_MASTER=""; PLAN_SKIP_OLD=""
    local r
    for r in $DATA; do
        case "$r" in
            statefulset/redis-ha-?)
                if [ -z "$MASTER_POD" ]; then PLAN_FIRST="$PLAN_FIRST $r"
                elif [ "$r-0" = "statefulset/$MASTER_POD" ]; then PLAN_MASTER="$r"
                else PLAN_REPLICAS="$PLAN_REPLICAS $r"; fi ;;
            deployment/redis)
                # 切り替え後の旧 redis は再起動しない — 立ち上がり直すと複製の設定(実行時の値)を失い、古いデータの主になる
                # (ops/75 の old-master、docs/136 §3 — 2026-12-25 の実習でこのスクリプトがそうした)。アプリは使わない。
                if [ -n "$MASTER_POD" ]; then PLAN_SKIP_OLD="$r"; else PLAN_FIRST="$PLAN_FIRST $r"; fi ;;
            *) PLAN_FIRST="$PLAN_FIRST $r" ;;
        esac
    done
    PLAN_FIRST="${PLAN_FIRST# }"; PLAN_REPLICAS="${PLAN_REPLICAS# }"
    # 複製がなければ切り替え先がない — 主をそのまま再起動する(一回途切れる)
    if [ -n "$PLAN_MASTER" ] && [ -z "$PLAN_REPLICAS" ]; then PLAN_FIRST="$PLAN_FIRST $PLAN_MASTER"; PLAN_MASTER=""; fi
}

restart_one() {
    kubectl -n redis rollout restart "$1" >/dev/null
    kubectl -n redis rollout status "$1" --timeout=300s
}

restart_redis() {
    plan_restart
    if [ "$KEEP_OLD" = 1 ]; then
        echo
        echo "⚠️  --keep-old — 旧パスワードは次の Redis 再起動まで通る。後ですること: $0 --finish"
        echo "    (手でやるならこの順序:)"
        for r in $PLAN_FIRST $PLAN_REPLICAS; do echo "    kubectl -n redis rollout restart $r"; done
        if [ -n "$PLAN_MASTER" ]; then
            echo "    # 複製がつながった後(master_link_status:up) — 主を移す(書き込み停止 1 秒前後)"
            echo "    kubectl -n redis exec ${SENTS%% *} -c sentinel -- sh -c 'REDISCLI_AUTH=\"\$REDIS_PASSWORD\" redis-cli -p 26379 SENTINEL FAILOVER $SENTINEL_MASTER'"
            echo "    kubectl -n redis rollout restart $PLAN_MASTER"
        fi
        for r in $OTHERS; do echo "    kubectl -n redis rollout restart $r"; done
        [ -z "$PLAN_SKIP_OLD" ] || echo "    # 旧 redis($PLAN_SKIP_OLD)は再起動しない — 立ち上がり直すと古い主になる(docs/136 §3)"
        return
    fi
    # データの Redis が先、Sentinel は後 — 再起動した側は新しい値だけ、まだの側は両方を受けるので複製 · 監視が切れない。
    step "④ Redis の再起動 — 新しいプロセスは新しいパスワードだけ受ける(数秒途切れる): $PLAN_FIRST $PLAN_REPLICAS $PLAN_MASTER $OTHERS"
    for r in $PLAN_FIRST; do restart_one "$r"; done
    if [ -n "$PLAN_MASTER" ]; then
        echo "  Sentinel の主: $MASTER_POD — 複製を先に再起動し、主を移してから旧主を再起動する(切り替え一回)"
        local r rp target=""
        for r in $PLAN_REPLICAS; do
            restart_one "$r"
            rp="${r#statefulset/}-0"
            link_up "$rp" || die "$rp が主につながらない — 主($MASTER_POD)はそのまま。原因を見た後: $0 --finish"
            echo "  ✅ $rp 複製がつながった"
            target="${target:-$rp}"
        done
        # 再起動したばかりの複製を Sentinel は数秒 'ダウン' と見る — その間 FAILOVER は NOGOODSLAVE(2026-12-25 の実習)。
        # 受けてくれるまで聞き直す(最大 FAILOVER_WAIT 秒)。
        local fw=0 out=""
        while :; do
            out=$(printf 'SENTINEL FAILOVER %s\n' "$SENTINEL_MASTER" | sentinel_cli "${SENTS%% *}" 2>&1 | tr -d '\r')
            [ "$out" = "OK" ] && break
            fw=$((fw + 2))
            [ "$fw" -lt "${FAILOVER_WAIT:-90}" ] || die "SENTINEL FAILOVER 失敗: $out — 主($MASTER_POD)は再起動していない。./ops/75-redis-sentinel.sh status を見た後: $0 --finish"
            sleep 2
        done
        [ "$fw" = 0 ] || echo "  (Sentinel が複製を受けるまで ${fw} 秒)"
        local i now=""
        for i in $(seq 1 30); do
            now="$(sentinel_master)"
            [ -n "$now" ] && [ "$now" != "$MASTER_POD" ] && break
            sleep 1
        done
        [ -n "$now" ] && [ "$now" != "$MASTER_POD" ] || die "30 秒以内に主が移らなかった(まだ $MASTER_POD) — 旧主は再起動していない。./ops/75-redis-sentinel.sh status"
        echo "  ✅ 主 → $now"
        restart_one "$PLAN_MASTER"
        link_up "$MASTER_POD" || die "$MASTER_POD が新しい主($now)につながらない — ./ops/75-redis-sentinel.sh status"
        echo "  ✅ $MASTER_POD 複製がつながった"
    fi
    for r in $OTHERS; do restart_one "$r"; done
    [ -z "$PLAN_SKIP_OLD" ] || echo "  旧 redis($PLAN_SKIP_OLD)は再起動しなかった — 旧 · 新のパスワードを両方受ける。引退(docs/136 §3)が終われば消える"
    if [ -n "$PLAN_MASTER" ]; then
        now="$(sentinel_master)"
        case "$now" in
            redis-ha-a-0*) echo "  プライマリは今 $now — Ampere にある（戻すものなし）" ;;
            *) echo "  プライマリは今 $now — Ampere(redis-ha-a-0) に戻すなら静かな時間に ./ops/75-redis-sentinel.sh failback" ;;
        esac
    fi
}

if [ "$FINISH" = 1 ]; then
    [ -n "$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}')" ] \
        || die "--finish なのに $SECRET に SPRING_DATA_REDIS_PASSWORD がない — 最初から実行する(オプションなしで)。"
    step "新しいパスワード(Secret の値)が Redis に通用するか"
    # 値はパイプでのみ — 画面 · 引数に出ない。
    for e in $EXECS; do
        pong=$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}' | base64 -d | ping_with "$e")
        [ "$pong" = "PONG" ] || die "Secret の新しい値が $e に通らない — Redis がその間に再起動したかもしれない。最初からやり直す(オプションなしで)。"
        echo "  ✅ PING $e"
    done
    for e in $SENTS; do
        pong=$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}' | base64 -d | sentinel_ping_with "$e")
        [ "$pong" = "PONG" ] || die "Secret の新しい値が Sentinel $e に通らない — 最初から回し直す(オプションなし)。"
        echo "  ✅ PING $e(Sentinel)"
    done
    # 互いを見失った Sentinel もここでつなぎ直す — そのままだと Redisson を使うサービスが起動できない
    if [ -n "$SENTS" ]; then
        kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}' | base64 -d | sentinel_adopt \
            || die "Sentinel が万全でない(上の行) — 再起動しない。./ops/75-redis-sentinel.sh status"
    fi
    for d in $FINISH_DEPLOYS; do
        step "再起動 — $d"
        kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null || die "deploy/$d がない"
        kubectl -n "$NS" rollout status "deploy/$d" --timeout=300s || die "$d のロールアウトが終わらなかった — Redis は両方の値を受け付けているので止まらない。原因を見た後もう一度 --finish"
    done
    step "ecommerce がすべて準備できたか"
    all_ready || die "まだ準備できていない: $NOT_READY — Redis の再起動はしない。直した後: $0 --finish $NOT_READY"
    echo "  ✅ すべて準備完了"
    restart_redis
    echo
    echo "✅ 完了。確認: ./ops/27-check-secret-drift.sh --only redis"
    exit 0
fi

if [ -n "$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}')" ]; then
    echo "すでに分離されている — 新しい値に交換する。"
else
    echo "初めて分離する — 今は DB パスワード(LOCAL_DB_PASSWORD)を共用している。"
fi

# Redis を使わないものは再起動しない — 特に eureka-server: 一つだけなので再起動すると登録簿が一時空になり、それを受け取った
# gateway が経路を失う(2026-12-23 実習: 検索の 404 · 503 が 42 秒)。SKIP_DEPLOYS="" ならすべて再起動する。
SKIP_DEPLOYS="${SKIP_DEPLOYS-eureka-server config-server frontend metrics-agent carrier-mock}"
DEPLOYS=$(kubectl -n "$NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' \
    | grep -vxF -f <(printf '%s\n' $SKIP_DEPLOYS) || true)
if [ "$DRY" = 1 ]; then
    echo "① Redis の default ユーザーに新しいパスワードを追加: $EXECS"
    [ -z "$SENTS" ] || echo "   Sentinel にも(+ auth-pass · sentinel-pass を新しい値に): $SENTS"
    echo "② $NS/$SECRET の SPRING_DATA_REDIS_PASSWORD · redis/redis-auth の password を交換"
    echo "③ 再起動: $(echo $DEPLOYS)"
    [ -z "$SKIP_DEPLOYS" ] || echo "   (Redis を使わないので飛ばす: $SKIP_DEPLOYS)"
    plan_restart
    if [ "$KEEP_OLD" = 1 ]; then echo "④ (飛ばす) Redis の再起動"
    elif [ -n "$PLAN_MASTER" ]; then
        echo "④ Redis の再起動: $PLAN_FIRST → 複製 $PLAN_REPLICAS → SENTINEL FAILOVER(主 $MASTER_POD を移す) → 旧主 $PLAN_MASTER → $OTHERS"
        [ -z "$PLAN_SKIP_OLD" ] || echo "   (旧 redis $PLAN_SKIP_OLD は再起動しない — docs/136 §3)"
    else echo "④ Redis の再起動 — 数秒途切れる: $PLAN_FIRST $OTHERS"; fi
    exit 0
fi

NEW="$(openssl rand -base64 48 | tr -d '/+=\n' | cut -c1-40)"
[ "${#NEW}" -ge 32 ] || die "パスワード生成失敗"
B64="$(printf '%s' "$NEW" | base64 | tr -d '\n')"

MASTER_AT_START="$(sentinel_master)"
step "① Redis に新しいパスワードを足す(古い値も引き続き通用する)"
# 一つでも失敗したら Secret を変える前に止まる — すでに足した先は旧 · 新の両方を受けるだけ(次の再起動で新しい値は消える)。
for e in $EXECS; do
    out=$(printf 'ACL SETUSER default >%s\n' "$NEW" | redis_cli "$e" 2>&1)
    [ "$out" = "OK" ] || die "$e: ACL SETUSER 失敗: $(echo "$out" | head -1) — Secret はそのままです。"
    pong=$(printf '%s' "$NEW" | ping_with "$e")
    [ "$pong" = "PONG" ] || die "$e: 新しいパスワードで認証できません — Secret はそのままです。"
    echo "  ✅ 新しいパスワードで PING $e"
done
# Sentinel — 新しい値を足し、Redis(auth-pass) · 他の Sentinel(sentinel-pass)につなぐ値を新しい値に。今の Redis は両方受けるので
# 監視が途切れず、④ で新しい値だけ受けるようになった Redis にもつながり続ける。変えた値は Sentinel が自分の設定ファイルに書く。
# 🐛 これがないと ③ で再起動したサービスが新しい値で Sentinel に聞いて拒まれる — 主を見つけられず立ち上がれない。
for e in $SENTS; do
    out=$(printf 'ACL SETUSER default >%s\n' "$NEW" | sentinel_cli "$e" 2>&1)
    [ "$out" = "OK" ] || die "$e: Sentinel の ACL SETUSER 失敗: $(echo "$out" | head -1) — Secret はそのままです。"
    pong=$(printf '%s' "$NEW" | sentinel_ping_with "$e")
    [ "$pong" = "PONG" ] || die "$e: Sentinel が新しいパスワードで認証されません — Secret はそのままです。"
    echo "  ✅ 新しいパスワードで PING $e(Sentinel)"
done
[ -z "$SENTS" ] || printf '%s' "$NEW" | sentinel_adopt || die "Sentinel が万全でない(上の行) — Secret はそのままです(Redis · Sentinel は二つの値を受ける)。"

step "② Secret 交換 — $NS/$SECRET(SPRING_DATA_REDIS_PASSWORD), redis/redis-auth(password)"
printf '{"data":{"SPRING_DATA_REDIS_PASSWORD":"%s"}}' "$B64" \
    | kubectl -n "$NS" patch secret "$SECRET" --type merge --patch-file /dev/stdin >/dev/null
printf '{"data":{"password":"%s"}}' "$B64" \
    | kubectl -n redis patch secret redis-auth --type merge --patch-file /dev/stdin >/dev/null
unset NEW B64
echo "  ✅ 二つの Secret を更新"

step "③ サービス再起動 — 新しいポッドが新しいパスワードで接続する"
failed=""
for d in $DEPLOYS; do
    kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null
    if kubectl -n "$NS" rollout status "deploy/$d" --timeout=300s >/dev/null 2>&1; then
        echo "  ✅ $d"
    else
        echo "  🔴 $d — ロールアウトが終わらなかった"; failed+=" $d"
    fi
done
# 2026-12-25 本番: ① 〜 ③ の間に予定外の主の切り替えが一度あり、理由は分からない(docs/134 §3-5) — 再び起きたら Sentinel の記録をその場で残す。
master_now="$(sentinel_master)"
if [ -n "$MASTER_AT_START" ] && [ -n "$master_now" ] && [ "$master_now" != "$MASTER_AT_START" ]; then
    echo "  ⚠️  途中で主が移った($MASTER_AT_START → $master_now) — 予定外の切り替え。Sentinel の記録(保管しておく):"
    for e in $SENTS; do kubectl -n redis logs "$e" -c sentinel --since=30m 2>/dev/null | grep -E 'down|switch-master|try-failover|tilt' | tail -8 | sed "s/^/      $e: /" || true; done
fi
if [ -n "$failed" ]; then
    echo
    echo "🔴 ロールアウト失敗:$failed"
    echo "   Redis は古い·新しいパスワードを**両方**受け付けているので今は止まらない。Redis の再起動はせずに止める。"
    echo "   原因を見た後(例: kubectl -n $NS get pods; kubectl -n $NS logs deploy/<名前> --tail=80),"
    echo "   最初からではなく残りだけ: $0 --finish$failed"
    exit 1
fi

restart_redis
echo
echo "✅ 完了。確認: ./ops/27-check-secret-drift.sh --only redis"
echo "   これで DB パスワードを変えるときに Redis を一緒に合わせる必要はない(ops/01·ops/25)。"
