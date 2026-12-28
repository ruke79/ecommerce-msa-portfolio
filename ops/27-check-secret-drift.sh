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
        *) echo "不明な引数: $1" >&2; exit 2 ;;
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

command -v kubectl >/dev/null || { echo "kubectl が必要です" >&2; exit 2; }

# ⚠️ 接続できないまま進めると「ありません」を「大丈夫です」と報告することになる。ops/24 がまさに
#    そう誤報し、そのせいで認証情報が見当違いのクラスタに作られた。
if ! CONN_ERR=$(kubectl cluster-info 2>&1 >/dev/null); then
    printf '%s\n' "$CONN_ERR" | head -2 | sed 's/^/      /'
    echo "クラスターに接続できませんでした — 点検できません。" >&2
    exit 2
fi
printf '  コンテキスト: %s / ネームスペース: %s\n' \
    "$(kubectl config current-context 2>/dev/null || echo '?')" "$NAMESPACE"

kubectl -n "$NAMESPACE" get secret "$SECRET" >/dev/null 2>&1 \
    || { echo "Secret '$SECRET' がありません (ネームスペース $NAMESPACE)" >&2; exit 2; }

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
    log "1. PostgreSQL — Secret のパスワードで実際にログイン"

    if ! kubectl -n "$NAMESPACE" get configmap "$CONFIGMAP" \
            -o jsonpath='{.data.POSTGRES_HOST}' >/dev/null 2>&1; then
        skip "ConfigMap '$CONFIGMAP' に POSTGRES_HOST がありません"
    else
        ENVJSON="[$(secret_env PGPASSWORD LOCAL_DB_PASSWORD),$(config_env PGHOST POSTGRES_HOST),$(config_env PGPORT POSTGRES_PORT),{\"name\":\"PGUSER\",\"value\":\"${PGUSER:-product}\"},{\"name\":\"PGDATABASE\",\"value\":\"$PROBE_DB\"},{\"name\":\"PGSSLMODE\",\"value\":\"require\"},{\"name\":\"PGCONNECT_TIMEOUT\",\"value\":\"10\"}]"
        # ⚠️ エラー出力にパスワードが混ざる余地がないよう、psql の stderr だけを残す。
        # 起動直後の点検 Pod は NetworkPolicy に載る前で最初の接続が拒否されうる(2 番の Redis と同じ) — 拒否だけ 3 秒おきに 5 回まで。
        OUT=$(run_probe pgdrift-check postgres:16-alpine \
            'for i in 1 2 3 4 5; do if psql -X -q -t -A -c "select 1" >/dev/null 2>/tmp/e; then echo PROBE_OK; exit 0; fi; grep -q refused /tmp/e || break; sleep 3; done; echo PROBE_FAIL; cat /tmp/e' \
            "$ENVJSON")

        case "$OUT" in
            *PROBE_OK*)
                ok "Secret の LOCAL_DB_PASSWORD で ${PGUSER:-product} ログイン成功" ;;
            *"password authentication failed"*)
                bad "**パスワードが食い違っています** (28P01)"
                note "ホスト·TLS·ロールはすべて合っていました — パスワードだけが違います。"
                note "今動いているポッドは起動時点の値を持っているので問題なく動きます。"
                note "**次のロールアウトで一斉に落ちます。** 今合わせてください:"
                note "  ops/25-provision-external-postgres.sh  で新しいパスワードを設定し"
                note "  同じシェルで Secret と redis-auth を一緒に更新 (docs/33 §7)" ;;
            *"does not exist"*)
                bad "ロールまたはデータベースがありません — パスワード以前の段階です"
                printf '%s\n' "$OUT" | grep -i "does not exist" | head -2 | sed 's/^/      /' ;;
            *"could not translate host name"*|*"could not connect"*|*"timeout expired"*|*"Connection refused"*)
                bad "ホストに届きませんでした — POSTGRES_HOST を確認してください"
                note "⚠️ Neon はワイルドカード DNS なので、タイプミスがあっても名前は解決されます。"
                printf '%s\n' "$OUT" | grep -iv "^PROBE" | head -2 | sed 's/^/      /' ;;
            *)
                bad "判断できない失敗です"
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
    log "2. Redis — redis-auth がアプリケーションのパスワード($REDIS_APP_KEY)と合っているか"

    # ⚠️ この二つは**同じでなければならない。**アプリケーション設定は spring.data.redis.password を
    #    ${LOCAL_DB_PASSWORD} にしているのに、redis サーバーは別の Secret(redis-auth)の
    #    値で requirepass をかける。DB パスワードだけを変えると、次の再起動で Redis を使う
    #    **7 つのサービス**(cart·catalog·chat·notification·order·pay·user)が死ぬ。
    if ! kubectl -n redis get secret redis-auth >/dev/null 2>&1; then
        skip "redis-auth Secret がありません (マネージド Redis を使う構成なら正常)"
    else
        # 共用 Redis の今の主 — Sentinel 三つに順に聞き、誰も答えなければ(切り替え前 · 実習 fresh)旧 redis(docs/136 §3 ③ —
        # 旧 redis は 2026-12-24 に 0 レプリカなのでそのアドレスでは「届かない」になる)。REDIS_HOST を渡せばそのまま。
        if [ -z "${REDIS_HOST:-}" ]; then
            for s in redis-sentinel-a-0 redis-sentinel-a-1 redis-sentinel-s-0; do
                h="$(kubectl -n redis exec "$s" -c sentinel -- sh -c \
                    'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -p 26379 SENTINEL get-master-addr-by-name ecommerce' </dev/null 2>/dev/null \
                    | tr -d '\r' | sed -n 1p)" || h=""
                case "$h" in redis-ha-?-0.*) REDIS_HOST="$h"; break ;; esac
            done
            REDIS_HOST="${REDIS_HOST:-redis.redis.svc.cluster.local}"
        fi
        note "対象 $REDIS_HOST"
        ENVJSON="[$(secret_env APP_PW "$REDIS_APP_KEY"),{\"name\":\"REDIS_HOST\",\"value\":\"$REDIS_HOST\"}]"
        # 起動直後の点検 Pod は NetworkPolicy にアドレスが載る前で、最初の接続が拒否されうる（本番 2026-12-25 — Redis は正常なのに
        # 'Connection refused'、数秒後の同じコマンドは通過）。拒否なら 3 秒おきに 5 回まで再試行する。
        OUT=$(run_probe redisdrift-check redis:7-alpine \
            'for i in 1 2 3 4 5; do o=$(REDISCLI_AUTH="$APP_PW" redis-cli -h "$REDIS_HOST" ping 2>&1); case "$o" in *refused*|*"Could not connect"*) sleep 3 ;; *) break ;; esac; done; echo "$o"' \
            "$ENVJSON")

        case "$OUT" in
            *PONG*)   ok "アプリケーションが使うパスワードで Redis 認証成功" ;;
            *WRONGPASS*|*"invalid username-password"*)
                bad "**redis-auth と $REDIS_APP_KEY が食い違っています**"
                note "次の再起動で Redis を使う 7 つのサービスが落ちます:"
                note "  cart · catalog · chat · notification · order · pay · user"
                note "合わせ方:"
                note "  kubectl -n redis create secret generic redis-auth \\"
                note "    --from-literal=password=\"\$LOCAL_DB_PASSWORD\" \\"
                note "    --dry-run=client -o yaml | kubectl apply -f -"
                note "  次に Redis を再起動 — Sentinel なら複製を先に · 主は最後(./ops/75-redis-sentinel.sh status で主を見る、docs/134 §3-2)、"
                note "  旧い単一の redis なら kubectl -n redis rollout restart deploy/redis" ;;
            *"Connection refused"*|*"Could not connect"*)
                bad "Redis に届きませんでした — ポッドがない可能性があります"
                note "原文: $(printf '%s' "$OUT" | tail -1)"
                note "⚠️ Service は残っているので名前解決と ClusterIP は正常です。"
                note "  kubectl -n redis get pods    # 対象($REDIS_HOST)のポッドが Running か" ;;
            *)
                bad "判断できない失敗です"
                printf '%s\n' "$OUT" | head -3 | sed 's/^/      /' ;;
        esac
    fi
fi

# ── 3. MongoDB ─────────────────────────────────────────────────────────

if want mongo; then
    log "3. MongoDB — 接続文字列がまだ通用するか"

    if ! kubectl -n "$NAMESPACE" get secret "$SECRET" \
            -o jsonpath='{.data.SPRING_DATA_MONGODB_CLIENT}' 2>/dev/null | grep -q .; then
        skip "SPRING_DATA_MONGODB_CLIENT キーがありません"
    else
        ENVJSON="[$(secret_env MONGO_URI SPRING_DATA_MONGODB_CLIENT)]"
        OUT=$(run_probe mongodrift-check mongo:7 \
            'mongosh "$MONGO_URI" --quiet --eval "db.runCommand({ping:1}).ok" 2>&1' \
            "$ENVJSON")

        # ⚠️ 失敗の判定を**先に**する。mongosh のエラー文言にも数字の 1 が混ざりうるので、
        #    成功(ok が 1)を先にマッチさせると失敗を成功と読んでしまう。
        case "$OUT" in
            *"Authentication failed"*|*"bad auth"*|*"AuthenticationFailed"*)
                bad "**Mongo の資格情報が食い違っています**"
                note "Atlas コンソールでユーザーのパスワードが変わっていないか確認してください。"
                note "chat-service は次の再起動で起動に失敗します。" ;;
            *getaddrinfo*|*ENOTFOUND*|*ETIMEDOUT*|*ServerSelection*|*"connection timed out"*)
                bad "Mongo に届きませんでした — 資格情報以前の段階です"
                note "Atlas Network Access にこのクラスターのパブリック IP があるか確認してください。" ;;
            *)
                # ping が成功すると `db.runCommand({ping:1}).ok` が 1 を一行だけ出す。
                if printf '%s\n' "$OUT" | grep -qx '1'; then
                    ok "Mongo 接続文字列で ping 成功"
                else
                    bad "判断できない失敗です"
                    printf '%s\n' "$OUT" | head -3 | sed 's/^/      /'
                fi ;;
        esac
    fi
fi

# ── 4. ファイル ↔ クラスタ ─────────────────────────────────────────────────

if want file; then
    log "4. k8s/20-secret.yaml とクラスターの Secret が同じか"

    # ⚠️ ファイルが違っても今すぐには何も起きない。そのうち誰かが
    #    `kubectl apply -f k8s/20-secret.yaml` を回した瞬間、**クラスタがファイル側に
    #    戻る。**今回のデプロイではこのやり方でパスワードが三度よみがえった。
    if [ ! -f k8s/20-secret.yaml ]; then
        skip "k8s/20-secret.yaml がありません (このマシンで管理していない構成)"
    elif ! command -v python3 >/dev/null; then
        skip "python3 がないので比較できません"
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
            ok "ファイルとクラスターの値が一致します"
        elif [ "$DIFFKEYS" = "NOFILEKEYS" ]; then
            skip "ファイルから ecommerce-secrets の項目を読めませんでした"
        else
            bad "ファイルとクラスターが違います — 次の apply でクラスターが戻ります"
            printf '%s\n' "$DIFFKEYS" | sed 's/^DIFF /      差異:     /; s/^ONLYFILE /      ファイルのみ: /'
            note "今のクラスターの値が正しいなら、ファイルをその値に直してください。"
            note "⚠️ 値そのものは出力していません — キー名だけを表示します。"
        fi
    fi
fi

# ── 結果 ───────────────────────────────────────────────────────────────

printf '\n════════════════════════════════════════\n'
printf '  合格 %d · 失敗 %d · 省略 %d\n' "$PASS" "$FAIL" "$SKIP"
if [ "$FAIL" -gt 0 ]; then
    printf '\n  \033[0;31m食い違った資格情報があります。\033[0m 今はポッドが正常に見えても\n'
    printf '  次のロールアウトで表に出ます — デプロイ前に合わせてください。\n\n'
    exit 1
fi
printf '  \033[0;32m資格情報が実際に通用します。\033[0m\n\n'
exit 0
