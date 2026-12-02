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
#   ② ecommerce-secrets に SPRING_DATA_REDIS_PASSWORD(新値)を入れ、redis-auth も新値に。
#      環境変数 SPRING_DATA_REDIS_PASSWORD はサービス設定ファイルの ${LOCAL_DB_PASSWORD} を上書きする(Spring の優先順位)。
#   ③ ecommerce の Deployment を順に再起動する — 新しい Pod は新値で接続し、旧 Pod は旧値で動き続ける。
#   ④ Redis を再起動する — 新プロセスは redis-auth(新値)だけを受け付ける。**この瞬間数秒切れる**(Recreate)。サービスは再接続する。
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

kubectl -n redis get deploy redis >/dev/null 2>&1 || die "redis/redis Deployment 가 없습니다 — 관리형 Redis 면 그쪽 콘솔에서 바꾸고 SPRING_DATA_REDIS_PASSWORD 만 넣으세요."
kubectl -n "$NS" get secret "$SECRET" >/dev/null 2>&1 || die "$NS/$SECRET Secret 이 없습니다."
command -v openssl >/dev/null || die "openssl 이 없습니다."

redis_cli() {   # stdin でコマンドを受け取る。認証は Pod 内の現在のパスワード — 値は Pod の外に出ない。
    kubectl -n redis exec -i deploy/redis -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli'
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
        echo "⚠️  --keep-old — 옛 비밀번호(DB 와 같은 값)는 다음 Redis 재시작 때까지 통한다:"
        echo "    kubectl -n redis rollout restart deploy/redis"
        return
    fi
    step "④ Redis 재시작 — 새 프로세스는 새 비밀번호만 받는다(수 초 끊김)"
    kubectl -n redis rollout restart deploy/redis >/dev/null
    kubectl -n redis rollout status deploy/redis --timeout=300s
}

if [ "$FINISH" = 1 ]; then
    [ -n "$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}')" ] \
        || die "--finish 인데 $SECRET 에 SPRING_DATA_REDIS_PASSWORD 가 없다 — 처음부터 돌린다(옵션 없이)."
    step "새 비밀번호(Secret 의 값)가 Redis 에 통하는가"
    # 値はパイプでのみ — 画面 · 引数に出ない。
    pong=$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}' | base64 -d \
        | kubectl -n redis exec -i deploy/redis -- sh -c 'REDISCLI_AUTH="$(cat)" redis-cli ping' 2>&1)
    [ "$pong" = "PONG" ] || die "Secret 의 새 값이 Redis 에 통하지 않는다 — Redis 가 그새 재시작됐을 수 있다. 처음부터 다시 돌린다(옵션 없이)."
    echo "  ✅ PING"
    for d in $FINISH_DEPLOYS; do
        step "재시작 — $d"
        kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null || die "deploy/$d 가 없다"
        kubectl -n "$NS" rollout status "deploy/$d" --timeout=300s || die "$d 롤아웃이 끝나지 않았다 — Redis 는 두 값을 다 받고 있어 멈추지 않는다. 원인을 본 뒤 다시 --finish"
    done
    step "ecommerce 가 전부 준비됐는가"
    all_ready || die "아직 준비되지 않았다: $NOT_READY — Redis 재시작은 하지 않는다. 고친 뒤: $0 --finish $NOT_READY"
    echo "  ✅ 전부 준비됨"
    restart_redis
    echo
    echo "✅ 끝. 확인: ./ops/27-check-secret-drift.sh --only redis"
    exit 0
fi

if [ -n "$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}')" ]; then
    echo "이미 분리돼 있다 — 새 값으로 교체한다."
else
    echo "처음 분리한다 — 지금은 DB 비밀번호(LOCAL_DB_PASSWORD)를 함께 쓰고 있다."
fi

DEPLOYS=$(kubectl -n "$NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}')
if [ "$DRY" = 1 ]; then
    echo "① Redis default 사용자에 새 비밀번호 추가"
    echo "② $NS/$SECRET 의 SPRING_DATA_REDIS_PASSWORD · redis/redis-auth 의 password 교체"
    echo "③ 재시작: $(echo $DEPLOYS)"
    [ "$KEEP_OLD" = 1 ] && echo "④ (건너뜀) Redis 재시작" || echo "④ Redis 재시작 — 수 초 끊김"
    exit 0
fi

NEW="$(openssl rand -base64 48 | tr -d '/+=\n' | cut -c1-40)"
[ "${#NEW}" -ge 32 ] || die "비밀번호 생성 실패"
B64="$(printf '%s' "$NEW" | base64 | tr -d '\n')"

step "① Redis 에 새 비밀번호를 더한다(옛 값도 계속 통한다)"
out=$(printf 'ACL SETUSER default >%s\n' "$NEW" | redis_cli 2>&1)
[ "$out" = "OK" ] || die "ACL SETUSER 실패: $(echo "$out" | head -1)"
pong=$(printf '%s' "$NEW" | kubectl -n redis exec -i deploy/redis -- sh -c 'REDISCLI_AUTH="$(cat)" redis-cli ping' 2>&1)
[ "$pong" = "PONG" ] || die "새 비밀번호로 인증되지 않습니다 — 아무것도 바꾸지 않았습니다(Secret 그대로)."
echo "  ✅ 새 비밀번호로 PING"

step "② Secret 교체 — $NS/$SECRET(SPRING_DATA_REDIS_PASSWORD), redis/redis-auth(password)"
printf '{"data":{"SPRING_DATA_REDIS_PASSWORD":"%s"}}' "$B64" \
    | kubectl -n "$NS" patch secret "$SECRET" --type merge --patch-file /dev/stdin >/dev/null
printf '{"data":{"password":"%s"}}' "$B64" \
    | kubectl -n redis patch secret redis-auth --type merge --patch-file /dev/stdin >/dev/null
unset NEW B64
echo "  ✅ 두 Secret 갱신"

step "③ 서비스 재시작 — 새 파드가 새 비밀번호로 붙는다"
failed=""
for d in $DEPLOYS; do
    kubectl -n "$NS" rollout restart "deploy/$d" >/dev/null
    if kubectl -n "$NS" rollout status "deploy/$d" --timeout=300s >/dev/null 2>&1; then
        echo "  ✅ $d"
    else
        echo "  🔴 $d — 롤아웃이 끝나지 않았다"; failed+=" $d"
    fi
done
if [ -n "$failed" ]; then
    echo
    echo "🔴 롤아웃 실패:$failed"
    echo "   Redis 는 옛·새 비밀번호를 **둘 다** 받고 있어 지금은 멈추지 않는다. Redis 재시작은 하지 않고 멈춘다."
    echo "   원인을 본 뒤(예: kubectl -n $NS get pods; kubectl -n $NS logs deploy/<이름> --tail=80),"
    echo "   처음부터가 아니라 남은 것만: $0 --finish$failed"
    exit 1
fi

restart_redis
echo
echo "✅ 끝. 확인: ./ops/27-check-secret-drift.sh --only redis"
echo "   이제 DB 비밀번호를 바꿀 때 Redis 를 함께 맞출 필요가 없다(ops/01·ops/25)."
