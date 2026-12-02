#!/usr/bin/env bash
# 運用アクション ㉗ — Secret の認証情報が**実際に通用するか**を確認する。
#
# ── なぜ必要か ────────────────────────────────────────────────────────
#
# ops/25 はプロビジョニング時点で `product` でログインしてみて終わる。その瞬間は正しい。
# 問題はその後だ。二つのシステム(マネージド DB とクラスタの Secret)は**それぞれ別々に変わりうるし、
# 食い違っても誰も教えてくれない。**食い違った状態はこう現れる:
#
#   · すでに立ち上がっているポッドは**問題なく動き続ける** — 起動時に読んだ値を持っている
#   · だから `kubectl get pods` はすべて緑だ
#   · 次のロールアウト·再起動·ノード交換のときに**一斉に**死ぬ
#   · そのときのエラーは `password authentication failed for user 'product'` 一つだけで、
#     ホストなのか TLS なのかロールなのかパスワードなのかをメッセージは教えてくれない
#
# 実際のデプロイでこの状態のまま数時間を過ごした(docs/33 §13)。5 時間経ったポッドは Running なのに
# 新しく立ち上がるポッドだけが CrashLoopBackOff で、原因は Secret のパスワードだった。
#
# ── どう確認するか ──────────────────────────────────────────────────
#
# **値を比較しない。接続してみる。**
#
# 今回のデプロイで繰り返し確かめたことがある — 「名前が解決される」は「そこに何かがある」を意味
# しない(Neon のワイルドカード DNS、ポッドのない Service の ClusterIP)。値の比較も同じ罠を
# 持つ: Secret とどこかに書いておいた値が同じだからといって、**DB がその値を受け入れる保証は
# ない。**唯一信頼できる検査は、その認証情報で実際にログインしてみることだ。
#
# そして検査は**クラスタ内で**回す。理由は二つ:
#   · パスワードがローカルのシェル·履歴·プロセス一覧に出ない(Secret 参照で注入する)
#   · サービスが受け取る値と**まったく同じ値**を試すことになる。ローカルファイルを読んで試すと
#     「ファイルは正しいのにクラスタの Secret が違う」場合を見逃す — それが実際に起きたことだ
#
# ── 使い方 ───────────────────────────────────────────────────────────────
#
#   ./ops/27-check-secret-drift.sh                 # すべて点検
#   ./ops/27-check-secret-drift.sh --only postgres # postgres | redis | mongo | file
#   NAMESPACE=ecommerce ./ops/27-check-secret-drift.sh
#
# 終了コード: 0 = すべて合格、1 = 一つでも食い違い、2 = 点検不能(クラスタ未接続など)
#
# ⚠️ このスクリプトは値を**決して出力しない。**食い違ったという事実とどこが食い違ったかだけを
#    知らせる。失敗メッセージにパスワードを載せると、そのメッセージがログ·イシュー·スクリーンショットで広がる。
set -uo pipefail

NAMESPACE="${NAMESPACE:-ecommerce}"
SECRET="${SECRET:-ecommerce-secrets}"
CONFIGMAP="${CONFIGMAP:-ecommerce-config}"
ONLY=""
# 一つだけ接続してみれば十分だ — 同じロール·同じサーバーである。全部回っても遅いだけだ。
PROBE_DB="${PROBE_DB:-userdb}"

while [ $# -gt 0 ]; do
    case "$1" in
        --only) ONLY="$2"; shift 2 ;;
        -h|--help) sed -n '2,45p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "알 수 없는 인자: $1" >&2; exit 2 ;;
    esac
done

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
ok()   { printf '  \033[0;32m✓\033[0m %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[0;31m✗\033[0m %s\n' "$*"; FAIL=$((FAIL+1)); }
skip() { printf '  \033[0;33m⏭\033[0m %s\n' "$*"; SKIP=$((SKIP+1)); }
note() { printf '      %s\n' "$*"; }
PASS=0; FAIL=0; SKIP=0

want() { [ -z "$ONLY" ] || [ "$ONLY" = "$1" ]; }

# ── 前提 ───────────────────────────────────────────────────────────────

command -v kubectl >/dev/null || { echo "kubectl 이 필요합니다" >&2; exit 2; }

# ⚠️ 接続できないまま進めると「ありません」を「大丈夫です」と報告することになる。ops/24 がまさに
#    そう誤報し、そのせいで認証情報が見当違いのクラスタに作られた。
if ! CONN_ERR=$(kubectl cluster-info 2>&1 >/dev/null); then
    printf '%s\n' "$CONN_ERR" | head -2 | sed 's/^/      /'
    echo "클러스터에 붙지 못했습니다 — 점검할 수 없습니다." >&2
    exit 2
fi
printf '  컨텍스트: %s / 네임스페이스: %s\n' \
    "$(kubectl config current-context 2>/dev/null || echo '?')" "$NAMESPACE"

kubectl -n "$NAMESPACE" get secret "$SECRET" >/dev/null 2>&1 \
    || { echo "Secret '$SECRET' 이 없습니다 (네임스페이스 $NAMESPACE)" >&2; exit 2; }

# クラスタ内で一つのコンテナを回し、終了コードと出力を返す。
#   $1 = 名前, $2 = イメージ, $3 = sh -c に渡すスクリプト, $4.. = env 注入の JSON 断片
run_probe() {
    local name="$1" image="$2" script="$3" envjson="$4"
    kubectl -n "$NAMESPACE" run "$name" \
        --rm --attach --restart=Never --quiet \
        --image="$image" \
        --overrides="{\"spec\":{\"containers\":[{\"name\":\"$name\",\"image\":\"$image\",\"command\":[\"/bin/sh\",\"-c\"],\"args\":[$(printf '%s' "$script" | python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()))')],\"env\":$envjson}]}}" \
        2>&1
}

secret_env() {  # $1 = 環境変数名, $2 = Secret のキー
    printf '{"name":"%s","valueFrom":{"secretKeyRef":{"name":"%s","key":"%s"}}}' "$1" "$SECRET" "$2"
}
config_env() {  # $1 = 環境変数名, $2 = ConfigMap のキー
    printf '{"name":"%s","valueFrom":{"configMapKeyRef":{"name":"%s","key":"%s"}}}' "$1" "$CONFIGMAP" "$2"
}

# ── 1. PostgreSQL ──────────────────────────────────────────────────────

if want postgres; then
    log "1. PostgreSQL — Secret 의 비밀번호로 실제 로그인"

    if ! kubectl -n "$NAMESPACE" get configmap "$CONFIGMAP" \
            -o jsonpath='{.data.POSTGRES_HOST}' >/dev/null 2>&1; then
        skip "ConfigMap '$CONFIGMAP' 에 POSTGRES_HOST 가 없습니다"
    else
        ENVJSON="[$(secret_env PGPASSWORD LOCAL_DB_PASSWORD),$(config_env PGHOST POSTGRES_HOST),$(config_env PGPORT POSTGRES_PORT),{\"name\":\"PGUSER\",\"value\":\"${PGUSER:-product}\"},{\"name\":\"PGDATABASE\",\"value\":\"$PROBE_DB\"},{\"name\":\"PGSSLMODE\",\"value\":\"require\"},{\"name\":\"PGCONNECT_TIMEOUT\",\"value\":\"10\"}]"
        # ⚠️ エラー出力にパスワードが混ざる余地がないよう、psql の stderr だけを残す。
        OUT=$(run_probe pgdrift-check postgres:16-alpine \
            'psql -X -q -t -A -c "select 1" >/dev/null 2>/tmp/e && echo PROBE_OK || { echo PROBE_FAIL; cat /tmp/e; }' \
            "$ENVJSON")

        case "$OUT" in
            *PROBE_OK*)
                ok "Secret 의 LOCAL_DB_PASSWORD 로 ${PGUSER:-product} 로그인 성공" ;;
            *"password authentication failed"*)
                bad "**비밀번호가 어긋나 있습니다** (28P01)"
                note "호스트·TLS·역할은 전부 맞았습니다 — 비밀번호만 다릅니다."
                note "지금 떠 있는 파드는 기동 시점의 값을 들고 있어 멀쩡히 돕니다."
                note "**다음 롤아웃에서 한꺼번에 죽습니다.** 지금 맞추세요:"
                note "  ops/25-provision-external-postgres.sh  로 새 비밀번호를 설정하고"
                note "  같은 셸에서 Secret 과 redis-auth 를 함께 갱신 (docs/33 §7)" ;;
            *"does not exist"*)
                bad "역할 또는 데이터베이스가 없습니다 — 비밀번호 이전 단계입니다"
                printf '%s\n' "$OUT" | grep -i "does not exist" | head -2 | sed 's/^/      /' ;;
            *"could not translate host name"*|*"could not connect"*|*"timeout expired"*)
                bad "호스트에 닿지 못했습니다 — POSTGRES_HOST 를 확인하세요"
                note "⚠️ Neon 은 와일드카드 DNS 라 오타가 나도 이름은 해석됩니다."
                printf '%s\n' "$OUT" | grep -iv "^PROBE" | head -2 | sed 's/^/      /' ;;
            *)
                bad "판단할 수 없는 실패입니다"
                printf '%s\n' "$OUT" | head -4 | sed 's/^/      /' ;;
        esac
    fi
fi

# ── 2. Redis ───────────────────────────────────────────────────────────

if want redis; then
    # アプリケーションが使う Redis パスワード: SPRING_DATA_REDIS_PASSWORD があればそれ(ops/36 で DB と分けた後 — 環境変数が
    # 設定ファイルの ${LOCAL_DB_PASSWORD} を上書きする)、なければ LOCAL_DB_PASSWORD。値は読まずにキーがあるかだけを見る。
    REDIS_APP_KEY=LOCAL_DB_PASSWORD
    if [ -n "$(kubectl -n "$NAMESPACE" get secret "$SECRET" -o jsonpath='{.data.SPRING_DATA_REDIS_PASSWORD}' 2>/dev/null)" ]; then
        REDIS_APP_KEY=SPRING_DATA_REDIS_PASSWORD
    fi
    log "2. Redis — redis-auth 가 애플리케이션의 비밀번호($REDIS_APP_KEY)와 맞는가"

    # ⚠️ この二つは**同じでなければならない。**アプリケーション設定は spring.data.redis.password を
    #    ${LOCAL_DB_PASSWORD} にしているのに、redis サーバーは別の Secret(redis-auth)の
    #    値で requirepass をかける。DB パスワードだけを変えると、次の再起動で Redis を使う
    #    **7 つのサービス**(cart·catalog·chat·notification·order·pay·user)が死ぬ。
    if ! kubectl -n redis get secret redis-auth >/dev/null 2>&1; then
        skip "redis-auth Secret 이 없습니다 (관리형 Redis 를 쓰는 구성이면 정상)"
    else
        ENVJSON="[$(secret_env APP_PW "$REDIS_APP_KEY"),{\"name\":\"REDIS_HOST\",\"value\":\"${REDIS_HOST:-redis.redis.svc.cluster.local}\"}]"
        OUT=$(run_probe redisdrift-check redis:7-alpine \
            'REDISCLI_AUTH="$APP_PW" redis-cli -h "$REDIS_HOST" ping 2>&1' \
            "$ENVJSON")

        case "$OUT" in
            *PONG*)   ok "애플리케이션이 쓰는 비밀번호로 Redis 인증 성공" ;;
            *WRONGPASS*|*"invalid username-password"*)
                bad "**redis-auth 와 $REDIS_APP_KEY 가 어긋나 있습니다**"
                note "다음 재시작에서 Redis 를 쓰는 7개 서비스가 죽습니다:"
                note "  cart · catalog · chat · notification · order · pay · user"
                note "맞추기:"
                note "  kubectl -n redis create secret generic redis-auth \\"
                note "    --from-literal=password=\"\$LOCAL_DB_PASSWORD\" \\"
                note "    --dry-run=client -o yaml | kubectl apply -f -"
                note "  kubectl -n redis rollout restart deploy/redis" ;;
            *"Connection refused"*|*"Could not connect"*)
                bad "Redis 에 닿지 못했습니다 — 파드가 없을 수 있습니다"
                note "⚠️ Service 는 남아 있어 이름 해석과 ClusterIP 는 정상입니다."
                note "  kubectl -n redis get endpoints redis    # <none> 이면 파드가 없습니다" ;;
            *)
                bad "판단할 수 없는 실패입니다"
                printf '%s\n' "$OUT" | head -3 | sed 's/^/      /' ;;
        esac
    fi
fi

# ── 3. MongoDB ─────────────────────────────────────────────────────────

if want mongo; then
    log "3. MongoDB — 접속 문자열이 아직 통하는가"

    if ! kubectl -n "$NAMESPACE" get secret "$SECRET" \
            -o jsonpath='{.data.SPRING_DATA_MONGODB_CLIENT}' 2>/dev/null | grep -q .; then
        skip "SPRING_DATA_MONGODB_CLIENT 키가 없습니다"
    else
        ENVJSON="[$(secret_env MONGO_URI SPRING_DATA_MONGODB_CLIENT)]"
        OUT=$(run_probe mongodrift-check mongo:7 \
            'mongosh "$MONGO_URI" --quiet --eval "db.runCommand({ping:1}).ok" 2>&1' \
            "$ENVJSON")

        # ⚠️ 失敗の判定を**先に**する。mongosh のエラー文言にも数字の 1 が混ざりうるので、
        #    成功(ok が 1)を先にマッチさせると失敗を成功と読んでしまう。
        case "$OUT" in
            *"Authentication failed"*|*"bad auth"*|*"AuthenticationFailed"*)
                bad "**Mongo 자격증명이 어긋나 있습니다**"
                note "Atlas 콘솔에서 사용자 비밀번호가 바뀌었는지 확인하세요."
                note "chat-service 는 다음 재시작에서 기동에 실패합니다." ;;
            *getaddrinfo*|*ENOTFOUND*|*ETIMEDOUT*|*ServerSelection*|*"connection timed out"*)
                bad "Mongo 에 닿지 못했습니다 — 자격증명 이전 단계입니다"
                note "Atlas Network Access 에 이 클러스터의 공인 IP 가 있는지 확인하세요." ;;
            *)
                # ping が成功すると `db.runCommand({ping:1}).ok` が 1 を一行だけ出す。
                if printf '%s\n' "$OUT" | grep -qx '1'; then
                    ok "Mongo 접속 문자열로 ping 성공"
                else
                    bad "판단할 수 없는 실패입니다"
                    printf '%s\n' "$OUT" | head -3 | sed 's/^/      /'
                fi ;;
        esac
    fi
fi

# ── 4. ファイル ↔ クラスタ ─────────────────────────────────────────────────

if want file; then
    log "4. k8s/20-secret.yaml 과 클러스터 Secret 이 같은가"

    # ⚠️ ファイルが違っても今すぐには何も起きない。そのうち誰かが
    #    `kubectl apply -f k8s/20-secret.yaml` を回した瞬間、**クラスタがファイル側に
    #    戻る。**今回のデプロイではこのやり方でパスワードが三度よみがえった。
    if [ ! -f k8s/20-secret.yaml ]; then
        skip "k8s/20-secret.yaml 이 없습니다 (이 머신에서 관리하지 않는 구성)"
    elif ! command -v python3 >/dev/null; then
        skip "python3 가 없어 비교할 수 없습니다"
    else
        # 値は出力しない。ハッシュだけを比較する。
        # ⚠️ Python を `python3 -c '...'` で渡さない。コードの中にシングルクォートがあると
        #    シェルの引用がその場で閉じ、スクリプト全体が壊れる(実際に一度そうなった)。
        #    引用されたヒアドキュメントは、中に何が入ってもシェルが手を付けない。
        LIVEJSON=$(mktemp)
        trap 'rm -f "$LIVEJSON"' EXIT
        kubectl -n "$NAMESPACE" get secret "$SECRET" -o json > "$LIVEJSON"
        DIFFKEYS=$(python3 - "$LIVEJSON" <<'PYEOF' 2>/dev/null
import base64, hashlib, json, sys, re, pathlib

live = {k: base64.b64decode(v)
        for k, v in (json.load(open(sys.argv[1])).get("data") or {}).items()}

text = pathlib.Path("k8s/20-secret.yaml").read_text()
docs, cur = [], []
for line in text.splitlines():
    if line.strip() == "---":
        docs.append("\n".join(cur)); cur = []
    else:
        cur.append(line)
docs.append("\n".join(cur))

filevals = {}
for d in docs:
    if not re.search(r"^\s*name:\s*ecommerce-secrets\s*$", d, re.M):
        continue
    section = None
    for line in d.splitlines():
        if re.match(r"^(stringData|data):\s*$", line):
            section = line.split(":")[0]; continue
        if re.match(r"^\S", line):
            section = None; continue
        m = re.match(r"^\s{2}([A-Za-z0-9_.-]+):\s*(.*)$", line)
        if section and m:
            k, v = m.group(1), m.group(2).strip()
            if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
                v = v[1:-1]
            filevals[k] = base64.b64decode(v) if section == "data" else v.encode()

if not filevals:
    print("NOFILEKEYS"); raise SystemExit

h = lambda b: hashlib.sha256(b).hexdigest()
diff = [k for k, v in filevals.items() if k in live and h(v) != h(live[k])]
missing = [k for k in filevals if k not in live]
for k in sorted(diff):    print("DIFF " + k)
for k in sorted(missing): print("ONLYFILE " + k)
PYEOF
)

        if [ -z "$DIFFKEYS" ]; then
            ok "파일과 클러스터의 값이 일치합니다"
        elif [ "$DIFFKEYS" = "NOFILEKEYS" ]; then
            skip "파일에서 ecommerce-secrets 항목을 읽지 못했습니다"
        else
            bad "파일과 클러스터가 다릅니다 — 다음 apply 에서 클러스터가 되돌아갑니다"
            printf '%s\n' "$DIFFKEYS" | sed 's/^DIFF /      다름:     /; s/^ONLYFILE /      파일에만: /'
            note "지금 클러스터 값이 맞다면 파일을 그 값으로 고치세요."
            note "⚠️ 값 자체는 출력하지 않았습니다 — 키 이름만 보여 줍니다."
        fi
    fi
fi

# ── 結果 ───────────────────────────────────────────────────────────────

printf '\n════════════════════════════════════════\n'
printf '  통과 %d · 실패 %d · 생략 %d\n' "$PASS" "$FAIL" "$SKIP"
if [ "$FAIL" -gt 0 ]; then
    printf '\n  \033[0;31m어긋난 자격증명이 있습니다.\033[0m 지금은 파드가 멀쩡해 보여도\n'
    printf '  다음 롤아웃에서 드러납니다 — 배포 전에 맞추세요.\n\n'
    exit 1
fi
printf '  \033[0;32m자격증명이 실제로 통합니다.\033[0m\n\n'
exit 0
