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
#   ② ecommerce-secrets に SPRING_DATA_REDIS_PASSWORD(新値)を入れ、redis-auth も新値に。
#      環境変数 SPRING_DATA_REDIS_PASSWORD はサービス設定ファイルの ${LOCAL_DB_PASSWORD} を上書きする(Spring の優先順位)。
#   ③ ecommerce の Deployment を順に再起動する — 新しい Pod は新値で接続し、旧 Pod は旧値で動き続ける。
#   ④ その Redis を再起動する(データが先、Sentinel は後) — 新しいプロセスは redis-auth(新しい値)だけを受け付ける。**この瞬間に数秒切れる**(Recreate)。サービスは再接続する。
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
        -*) sed -n '2,30p' "$0"; exit 1 ;;
        *)  [ "$FINISH" = 1 ] || { sed -n '2,30p' "$0"; exit 1; }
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
DATA=""; OTHERS=""; EXECS=""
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
    fi
done <<EOF_TARGETS
$(kubectl -n redis get deploy,statefulset -o jsonpath='{range .items[*]}{.kind}/{.metadata.name} {.spec.replicas} {range .spec.template.spec.containers[*]}{.name}={range .env[*]}{.valueFrom.secretKeyRef.name},{end};{end}{"\n"}{end}' 2>/dev/null)
EOF_TARGETS
DATA="${DATA# }"; OTHERS="${OTHERS# }"; EXECS="${EXECS# }"
[ -n "$EXECS" ] || die "redis 名前空間に redis-auth を読む Redis がありません — マネージド Redis ならそちらのコンソールで変えて SPRING_DATA_REDIS_PASSWORD だけ入れてください。"
redis_cli() {   # redis_cli <Pod> — stdin でコマンドを受ける。認証は Pod 内の現在のパスワード — 値は Pod の外に出ない。
    kubectl -n redis exec -i "$1" -c redis -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli'
}
ping_with() {   # ping_with <Pod> — stdin のパスワードで PING。値はパイプだけで。
    kubectl -n redis exec -i "$1" -c redis -- sh -c 'REDISCLI_AUTH="$(cat)" redis-cli ping' 2>&1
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

restart_redis() {
    if [ "$KEEP_OLD" = 1 ]; then
        echo
        echo "⚠️  --keep-old — 旧いパスワードは次の Redis 再起動まで通る:"
        for r in $DATA $OTHERS; do echo "    kubectl -n redis rollout restart $r"; done
        return
    fi
    # データの Redis が先、Sentinel は後 — 再起動した側は新しい値だけ、まだの側は両方を受けるので複製 · 監視が切れない。
    step "④ Redis の再起動 — 新しいプロセスは新しいパスワードだけを受ける(数秒の切断): $DATA $OTHERS"
    for r in $DATA $OTHERS; do
        kubectl -n redis rollout restart "$r" >/dev/null
        kubectl -n redis rollout status "$r" --timeout=300s
    done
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
    echo "② $NS/$SECRET の SPRING_DATA_REDIS_PASSWORD · redis/redis-auth の password を交換"
    echo "③ 再起動: $(echo $DEPLOYS)"
    [ -z "$SKIP_DEPLOYS" ] || echo "   (Redis を使わないので飛ばす: $SKIP_DEPLOYS)"
    [ "$KEEP_OLD" = 1 ] && echo "④ (飛ばす) Redis の再起動" || echo "④ Redis の再起動 — 数秒の切断: $DATA $OTHERS"
    exit 0
fi

NEW="$(openssl rand -base64 48 | tr -d '/+=\n' | cut -c1-40)"
[ "${#NEW}" -ge 32 ] || die "パスワード生成失敗"
B64="$(printf '%s' "$NEW" | base64 | tr -d '\n')"

step "① Redis に新しいパスワードを足す(古い値も引き続き通用する)"
# 一つでも失敗したら Secret を変える前に止まる — すでに足した先は旧 · 新の両方を受けるだけ(次の再起動で新しい値は消える)。
for e in $EXECS; do
    out=$(printf 'ACL SETUSER default >%s\n' "$NEW" | redis_cli "$e" 2>&1)
    [ "$out" = "OK" ] || die "$e: ACL SETUSER 失敗: $(echo "$out" | head -1) — Secret はそのままです。"
    pong=$(printf '%s' "$NEW" | ping_with "$e")
    [ "$pong" = "PONG" ] || die "$e: 新しいパスワードで認証できません — Secret はそのままです。"
    echo "  ✅ 新しいパスワードで PING $e"
done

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
