#!/usr/bin/env bash
#
# 運用アクション ㊾ — キーストア · トラストストアのパスワード交換(docs/57 §16「ストアのパスワード」)
#
# なぜ: 2026-10-14 以前のマニフェストはパスワードを JAVA_TOOL_OPTIONS で渡しており、JVM が起動のたびに `Picked up JAVA_TOOL_OPTIONS: …` として
#     ポッドログ · Loki に平文で残していた(B-83)。デプロイで新しいログにはもう残らないが、過去のログは保持期間のあいだ照会できる —
#     漏れたとみなして変える。同じ値がワイルドカード秘密鍵 · サービス ID のキーストア · トラストストアのパスワードである。
#
# 何を: 鍵と証明書はそのままにして**ストアのパスワードだけ**を変える(keytool -storepasswd — PKCS12 は鍵のパスワードも一緒に変わる、
#   トラストストアの信頼エントリはそのまま)。ops/07 で再発行しない理由: CA が変わるとサービス ID(ops/38) · PostgreSQL
#   証明書 · ブラウザの信頼まですべてやり直す必要がある。
#   · クラスタ: ネームスペース Secret の .p12 · .jks すべて(tls-keystore · tls-id-<サービス> …) + ecommerce-secrets のパスワードキー
#     (LOCAL_KEY_STORE_PASSWORD · LOCAL_KEY_PASSWORD · KAFKA_SSL_*_PASSWORD のうち古い値と同じものだけ — 別の値には触れない)
#   · このマシン: certs/ のストア · certs/certs.env · k8s/20-secret.yaml(あれば) — 後で再適用しても古い値に戻らないように
#   · 再起動: ecommerce-secrets の LOCAL_KEY_STORE_PASSWORD を読む Deployment すべて
#
# 使い方:
#   ./ops/59-rotate-store-password.sh            # check — 変えるもの · 今のパスワードで開けるか · 再起動するもの(値は出力しない)
#   ./ops/59-rotate-store-password.sh apply      # 交換 — 'yes' を尋ねる(YES=1 なら尋ねない)
#   ./ops/59-rotate-store-password.sh rollback   # 交換前に(クラスタの <Secret>-prerotate · ファイルの .prerotate) + 再起動
#   ./ops/59-rotate-store-password.sh cleanup    # 確認が終わったら戻し用のコピーを消す — その中に古いパスワードがある
#
# 🔒 パスワードは引数 · ログ · 画面に出ない — keytool には 0600 のファイル(-storepass:file)で渡し、長さだけを出力する。作業ファイルは
#    0700 の一時ディレクトリで作り、終われば消す。戻し用のコピーは原本と同じネームスペースの Secret である(アクセス範囲が同じ)。
#
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077

NS="${NAMESPACE:-ecommerce}"
APP_SECRET="${APP_SECRET:-ecommerce-secrets}"
CERTS_DIR="${CERTS_DIR:-./certs}"
SECRET_FILE="${SECRET_FILE:-./k8s/20-secret.yaml}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
JRE_IMAGE="${JRE_IMAGE:-$(sed -n 's/^ARG JRE_IMAGE=//p' ops/Dockerfile.runtime)}"
PW_KEYS="LOCAL_KEY_STORE_PASSWORD LOCAL_KEY_PASSWORD KAFKA_SSL_KEY_STORE_PASSWORD KAFKA_SSL_TRUST_STORE_PASSWORD"
LABEL="ecommerce.io/store-password-rotation"
SUFFIX="-prerotate"
MODE="${1:-check}"

say()  { printf '%s\n' "$*"; }
ok()   { printf '  ✅ %s\n' "$*"; }
bad()  { printf '  ❌ %s\n' "$*"; }
info() { printf '  · %s\n' "$*"; }
die()  { printf '❌ %s\n' "$*" >&2; exit 1; }

case "$MODE" in
    check|apply|rollback|cleanup) ;;
    -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
    *) die "不明なモード: $MODE (check | apply | rollback | cleanup)" ;;
esac

command -v kubectl >/dev/null 2>&1 || die "kubectl がありません"
command -v python3 >/dev/null 2>&1 || die "python3 がありません"

WORK=$(mktemp -d)
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

# ── JSON の扱い(秘密の値はファイルでだけやり取りする) ──────────────────────────────────────────────
py() {
    python3 - "$@" <<'PY'
import base64, json, re, secrets, string, sys
cmd, args = sys.argv[1], sys.argv[2:]

def load(p):
    with open(p, encoding="utf-8") as f:
        return json.load(f)

# サーバーが決める欄だけを外す。ラベル · 注釈 · ownerReferences はそのまま — cert-manager(ops/39)が受け持つ Secret はそれで自分の
# ものを見分ける。抜けると証明書を新しく発行しうる(2026-10-25 本番の check: tls-id-* 10 個が cert-manager)。
# managedFields はリクエストから外すとサーバーが既存のものを残す。
def clean(obj):
    md = obj.setdefault("metadata", {})
    for k in ("resourceVersion", "uid", "creationTimestamp", "managedFields", "generation", "selfLink"):
        md.pop(k, None)
    obj.pop("status", None)
    return obj

if cmd == "stores":            # Secret 一覧 → "名前\tキー"(戻し用のコピーは除く)
    suffix = args[1]
    for s in load(args[0]).get("items", []):
        name = s["metadata"]["name"]
        if name.endswith(suffix):
            continue
        for key in sorted((s.get("data") or {})):
            if key.endswith(".p12") or key.endswith(".jks"):
                print(f"{name}\t{key}")
elif cmd == "backups":         # 目印が付いたコピーの名前
    for s in load(args[0]).get("items", []):
        if args[1] in (s["metadata"].get("labels") or {}):
            print(s["metadata"]["name"])
elif cmd == "value":           # Secret の一つのキー → ファイル(バイトそのまま)。なければ終了コード 3
    data = load(args[0]).get("data") or {}
    if args[1] not in data:
        sys.exit(3)
    with open(args[2], "wb") as f:
        f.write(base64.b64decode(data[args[1]]))
elif cmd == "newpass":         # 英数字 32 文字 — YAML · env · JSON のどこに入れても引用符の問題がない
    alphabet = string.ascii_letters + string.digits
    with open(args[0], "w") as f:
        f.write("".join(secrets.choice(alphabet) for _ in range(32)))
elif cmd == "same":            # 二つのファイルが同じか(終了コード)
    sys.exit(0 if open(args[0], "rb").read() == open(args[1], "rb").read() else 1)
elif cmd == "setdata":         # Secret JSON + キー=ファイル … → 変えた Secret JSON(条件なしの replace — resourceVersion を外す)
    obj = clean(load(args[0]))
    for pair in args[2:]:
        key, path = pair.split("=", 1)
        obj.setdefault("data", {})[key] = base64.b64encode(open(path, "rb").read()).decode()
    json.dump(obj, open(args[1], "w"))
elif cmd == "backup":          # 原本 → <名前><suffix>。元のラベル · 注釈 · 所有者は注釈一つに畳んでおく — コピーにそのまま置くと
    obj = clean(load(args[0]))  # cert-manager がコピーを自分のものとみなし、所有者(Certificate)が消えるとコピーも一緒に消える
    md = obj["metadata"]
    original = md["name"]
    meta = {k: md.pop(k) for k in ("labels", "annotations", "ownerReferences") if k in md}
    md["name"] = original + args[2]
    md["labels"] = {args[3]: args[4]}
    md["annotations"] = {args[3] + "-of": original, args[3] + "-meta": json.dumps(meta)}
    json.dump(obj, open(args[1], "w"))
elif cmd == "restore":         # コピー → 元の名前 · ラベル · 注釈 · 所有者そのままの Secret
    obj = clean(load(args[0]))
    md = obj["metadata"]
    notes = md.pop("annotations")
    md.pop("labels", None)
    md["name"] = notes[args[2] + "-of"]
    md.update(json.loads(notes.get(args[2] + "-meta", "{}")))
    json.dump(obj, open(args[1], "w"))
elif cmd == "deploys":         # この Secret のこのキーを読む Deployment
    secret, key = args[1], args[2]
    for d in load(args[0]).get("items", []):
        spec = d["spec"]["template"]["spec"]
        hit = False
        for c in spec.get("containers", []) + spec.get("initContainers", []):
            for e in c.get("env", []) or []:
                ref = (e.get("valueFrom") or {}).get("secretKeyRef") or {}
                hit |= ref.get("name") == secret and ref.get("key") == key
            for e in c.get("envFrom", []) or []:
                hit |= (e.get("secretRef") or {}).get("name") == secret
        if hit:
            print(d["metadata"]["name"])
elif cmd == "textfile":        # 設定ファイル(20-secret.yaml · certs.env)で古い値のパスワード行 → 新しい値。変えた行数を出力
    path, oldp, newp, keys, write = args[0], args[1], args[2], args[3].split(), args[4] == "1"
    old = open(oldp).read()
    new = open(newp).read() if newp != "-" else ""
    pat = re.compile(r'^(\s*(?:export\s+)?)(' + "|".join(map(re.escape, keys)) + r')(\s*[:=]\s*)(["\']?)(.*?)\4(\s*)$')
    out, n = [], 0
    for line in open(path, encoding="utf-8").read().split("\n"):
        m = pat.match(line)
        if m and m.group(5) == old:
            q = m.group(4) or ('"' if ":" in m.group(3) else "")
            line = f"{m.group(1)}{m.group(2)}{m.group(3)}{q}{new}{q}{m.group(6)}"
            n += 1
        out.append(line)
    if write and n:
        open(path, "w", encoding="utf-8").write("\n".join(out))
    print(n)
else:
    sys.exit(f"py: 不明なコマンド {cmd}")
PY
}

# ── keytool — ホストになければサービスと同じ JRE イメージ(B-98)で。ファイルはすべて WORK 内の相対パス ───────────────────────
kt() {
    if command -v keytool >/dev/null 2>&1; then
        (cd "$WORK" && keytool "$@")
    elif command -v docker >/dev/null 2>&1; then
        docker run --rm --network none --user "$(id -u):$(id -g)" -v "$WORK:/w" -w /w "$JRE_IMAGE" keytool "$@"
    else
        die "keytool も docker もありません — sudo apt-get install -y openjdk-21-jre-headless"
    fi
}
store_type() { case "$1" in *.jks) echo JKS ;; *) echo PKCS12 ;; esac; }
# opens <WORK 内のストア> <WORK 内のパスワードファイル>
opens() { kt -list -keystore "$1" -storetype "$(store_type "$1")" -storepass:file "$2" >/dev/null 2>&1; }

kube() { kubectl -n "$NS" "$@"; }

# cert-manager(ops/39)が受け持つ ID は更新時に ecommerce-secrets のパスワードで keystore.p12 を作り直す — 変えた後の値なので
# 食い違わない。今すぐ合わせたければ ops/39 renew。
cert_manager_note() {
    local c; c=$(kube get certificates -o name 2>/dev/null || true)
    [ -z "$c" ] || info "cert-manager Certificate $(echo "$c" | wc -l) 個 — 次の更新から新しいパスワードで作る(今合わせるなら ./ops/39-cert-manager.sh renew <サービス>)"
}

read_current_password() {
    kube get secret "$APP_SECRET" -o json > "$WORK/app.json" 2>/dev/null || die "Secret $APP_SECRET を読めませんでした"
    py value "$WORK/app.json" LOCAL_KEY_STORE_PASSWORD "$WORK/old" || die "$APP_SECRET に LOCAL_KEY_STORE_PASSWORD がありません"
    [ -s "$WORK/old" ] || die "LOCAL_KEY_STORE_PASSWORD が空です"
}

# クラスタのストア一覧 → $WORK/stores.txt ("Secret\tキー")
list_stores() {
    kube get secrets -o json > "$WORK/secrets.json"
    py stores "$WORK/secrets.json" "$SUFFIX" > "$WORK/stores.txt"
}

# このマシンのストア(あるものだけ)
local_stores() {
    [ -d "$CERTS_DIR" ] || return 0
    find "$CERTS_DIR" -maxdepth 1 -type f \( -name '*.p12' -o -name '*.jks' \) ! -name "*$SUFFIX" | sort
}

local_textfiles() {
    for f in "$SECRET_FILE" "$CERTS_DIR/certs.env"; do [ -f "$f" ] && echo "$f"; done
    return 0
}

restart_targets() {
    kube get deploy -o json > "$WORK/deploys.json"
    py deploys "$WORK/deploys.json" "$APP_SECRET" LOCAL_KEY_STORE_PASSWORD
}

restart_all() {
    local targets failed=""
    targets=$(restart_targets)
    [ -n "$targets" ] || { info "再起動する Deployment がない"; return 0; }
    # 一つずつ — ノードが一つなので一斉に立ち上げるとメモリが集中する。登録簿(eureka) · 設定(config)を先に、外の入口(gateway)は最後。
    local ordered="" d
    for d in eureka-server config-server; do echo "$targets" | grep -qx "$d" && ordered="$ordered $d"; done
    for d in $targets; do case " eureka-server config-server gateway-server " in *" $d "*) ;; *) ordered="$ordered $d" ;; esac; done
    echo "$targets" | grep -qx gateway-server && ordered="$ordered gateway-server"
    say "▶ 再起動 — $(echo $ordered | wc -w) 個、一つずつ"
    for d in $ordered; do
        kube rollout restart "deploy/$d" >/dev/null
        if kube rollout status "deploy/$d" --timeout="$ROLLOUT_TIMEOUT" >/dev/null 2>&1; then ok "$d"; else bad "$d — 準備できていない"; failed="$failed $d"; fi
    done
    [ -z "$failed" ] || { say "⚠️ 準備できていない Deployment:$failed — 'kubectl -n $NS logs deploy/<名前>' で keystore のエラーを見て、戻すなら $0 rollback"; return 1; }
}

# ── check ──────────────────────────────────────────────────────────────────────────────
do_check() {
    read_current_password
    say "▶ 今のパスワード: $(wc -c < "$WORK/old" | tr -d ' ')文字 ($APP_SECRET/LOCAL_KEY_STORE_PASSWORD — 値は出力しない)"
    list_stores
    local n=0 fail=0 secret key f
    say "▶ クラスタのストア (名前空間 $NS)"
    while IFS=$'\t' read -r secret key; do
        [ -n "$secret" ] || continue
        n=$((n + 1)); f="s$n-$key"
        kube get secret "$secret" -o json > "$WORK/one.json"
        py value "$WORK/one.json" "$key" "$WORK/$f"
        if opens "$f" old; then ok "$secret/$key ($(store_type "$key")) — 今のパスワードで開ける"; else bad "$secret/$key — 今のパスワードで開けない"; fail=$((fail + 1)); fi
    done < "$WORK/stores.txt"
    [ "$n" -gt 0 ] || bad "ストアが一つもない"
    say "▶ $APP_SECRET のパスワードキー"
    for k in $PW_KEYS; do
        if py value "$WORK/app.json" "$k" "$WORK/k" 2>/dev/null; then
            if py same "$WORK/k" "$WORK/old"; then info "$k — 同じ値(変える)"; else info "$k — 別の値(そのまま残す)"; fi
        else info "$k — なし"; fi
    done
    say "▶ このマシンのファイル"
    local any=0
    while read -r f; do
        [ -n "$f" ] || continue; any=1
        cp "$f" "$WORK/local.store"
        if opens local.store old; then info "$f — 今のパスワードで開ける(変える)"; else info "$f — 開けない(触らない)"; fi
    done < <(local_stores)
    while read -r f; do
        [ -n "$f" ] || continue; any=1
        info "$f — 今の値の行 $(py textfile "$f" "$WORK/old" - "$PW_KEYS" 0) 個(変える)"
    done < <(local_textfiles)
    [ "$any" = 1 ] || info "なし($CERTS_DIR · $SECRET_FILE)"
    say "▶ 再起動する Deployment"
    local t; t=$(restart_targets); [ -n "$t" ] && info "$(echo $t)" || info "なし"
    kube get secrets -o json > "$WORK/all.json"
    local b; b=$(py backups "$WORK/all.json" "$LABEL")
    [ -z "$b" ] || say "⚠️ 前回の交換のロールバック用コピーが残っている: $(echo $b) — 確認が済んだら $0 cleanup"
    cert_manager_note
    if [ "$fail" -gt 0 ]; then say "❌ 開けないストアがあるので apply は止まる — その Secret が別のパスワードを使っていないか先に見る"; return 1; fi
    say "✅ apply できる: $0 apply"
}

# ── apply ──────────────────────────────────────────────────────────────────────────────
do_apply() {
    read_current_password
    list_stores
    [ -s "$WORK/stores.txt" ] || die "変えるストアがありません"
    kube get secrets -o json > "$WORK/all.json"
    [ -z "$(py backups "$WORK/all.json" "$LABEL")" ] || die "前回の交換のコピー(${SUFFIX})が残っています — 確認したら $0 cleanup、戻すなら $0 rollback"

    say "▶ 事前確認 — すべてのストアが今のパスワードで開けるか"
    local n=0 secret key f
    : > "$WORK/plan.txt"
    while IFS=$'\t' read -r secret key; do
        [ -n "$secret" ] || continue
        n=$((n + 1)); f="s$n-$key"
        kube get secret "$secret" -o json > "$WORK/one.json"
        py value "$WORK/one.json" "$key" "$WORK/$f"
        opens "$f" old || die "$secret/$key が今のパスワードで開けません — 何も変えていません"
        printf '%s\t%s\t%s\n' "$secret" "$key" "$f" >> "$WORK/plan.txt"
    done < "$WORK/stores.txt"
    ok "ストア $n 個"
    local targets; targets=$(restart_targets)
    info "再起動する Deployment $(echo $targets | wc -w) 個"

    if [ "${YES:-0}" != "1" ]; then
        read -r -p "ストアのパスワードを変えて上の Deployment を再起動します。続けますか? (yes): " a
        [ "$a" = "yes" ] || die "取り消しました — 何も変えていません"
    fi

    py newpass "$WORK/new"
    py same "$WORK/new" "$WORK/old" && die "新しい値が古い値と同じです(もう一度実行)"
    say "▶ 新しいパスワード: $(wc -c < "$WORK/new" | tr -d ' ')文字(値は出力しない)"

    say "▶ ストアを掛け直す(鍵 · 証明書はそのまま)"
    while IFS=$'\t' read -r secret key f; do
        kt -storepasswd -keystore "$f" -storetype "$(store_type "$key")" -storepass:file old -new:file new >/dev/null 2>&1 \
            || die "$secret/$key のパスワードを変えられませんでした — クラスタは変えていません"
        opens "$f" new && ! opens "$f" old || die "$secret/$key が新しいパスワードで開けません — クラスタは変えていません"
    done < "$WORK/plan.txt"
    ok "作業コピー $n 個 — 新しいパスワードで開き古いパスワードでは開かない"

    local stamp; stamp=$(date -u +%Y%m%dT%H%M%SZ)
    say "▶ ロールバック用コピー(<Secret>${SUFFIX}, 印 $LABEL=$stamp)"
    for secret in "$APP_SECRET" $(cut -f1 "$WORK/plan.txt" | sort -u); do
        kube get secret "$secret" -o json > "$WORK/one.json"
        py backup "$WORK/one.json" "$WORK/bk.json" "$SUFFIX" "$LABEL" "$stamp"
        kube create -f "$WORK/bk.json" >/dev/null || die "$secret のコピーを作れませんでした — 変える前に止まります(残ったコピー: $0 cleanup)"
        ok "$secret$SUFFIX"
    done

    # ecommerce-secrets を先に — cert-manager は作り直すときそこからパスワードを読む。ストアが先に変わると、その間に作り
    # 直された keystore が古いパスワードになる。逆の順序ならいつ作り直しても新しい値になる。
    say "▶ クラスタへ反映"
    kube get secret "$APP_SECRET" -o json > "$WORK/app.json"
    local keys=()
    for k in $PW_KEYS; do
        if py value "$WORK/app.json" "$k" "$WORK/k" 2>/dev/null && py same "$WORK/k" "$WORK/old"; then keys+=("$k=$WORK/new"); fi
    done
    py setdata "$WORK/app.json" "$WORK/put.json" "${keys[@]}"
    kube replace -f "$WORK/put.json" >/dev/null || die "$APP_SECRET の反映失敗 — 戻すなら $0 rollback"
    ok "$APP_SECRET — $(printf '%s ' "${keys[@]%%=*}")"

    for secret in $(cut -f1 "$WORK/plan.txt" | sort -u); do
        kube get secret "$secret" -o json > "$WORK/one.json"
        local pairs=()
        while IFS=$'\t' read -r s key f; do [ "$s" = "$secret" ] && pairs+=("$key=$WORK/$f"); done < "$WORK/plan.txt"
        py setdata "$WORK/one.json" "$WORK/put.json" "${pairs[@]}"
        kube replace -f "$WORK/put.json" >/dev/null || die "$secret の反映失敗 — 戻すなら $0 rollback"
        ok "$secret (${#pairs[@]} 個)"
    done
    say "▶ このマシンのファイル(.prerotate コピーを残す)"
    while read -r f; do
        [ -n "$f" ] || continue
        cp "$f" "$WORK/local.store"
        if opens local.store old; then
            kt -storepasswd -keystore local.store -storetype "$(store_type "$f")" -storepass:file old -new:file new >/dev/null 2>&1 \
                || { bad "$f — 変えられなかった"; continue; }
            cp -p "$f" "$f$SUFFIX"; cp "$WORK/local.store" "$f"; ok "$f"
        fi
    done < <(local_stores)
    while read -r f; do
        [ -n "$f" ] || continue
        if [ "$(py textfile "$f" "$WORK/old" - "$PW_KEYS" 0)" -gt 0 ]; then
            cp -p "$f" "$f$SUFFIX"
            ok "$f — $(py textfile "$f" "$WORK/old" "$WORK/new" "$PW_KEYS" 1) 行"
        fi
    done < <(local_textfiles)

    restart_all || exit 1
    cert_manager_note
    cat <<EOF

✅ 交換完了。確認:
   kubectl -n $NS get pods                                   # 再起動 0 · Ready
   ./ops/28-deploy.sh --report のスモーク、またはサイトでログイン · 商品 · 注文を一度
   ./ops/37-check-mtls.sh                                    # サービス間 mTLS はそのまま
問題があれば: $0 rollback
一日ほど経って異常がなければ: $0 cleanup   (コピーの中に古いパスワードがある)
EOF
}

# ── rollback ───────────────────────────────────────────────────────────────────────────
do_rollback() {
    kube get secrets -o json > "$WORK/all.json"
    local backups; backups=$(py backups "$WORK/all.json" "$LABEL")
    [ -n "$backups" ] || die "戻すコピー(${SUFFIX})がありません"
    if [ "${YES:-0}" != "1" ]; then
        read -r -p "交換前の Secret に戻して再起動します。続けますか? (yes): " a
        [ "$a" = "yes" ] || die "取り消しました"
    fi
    say "▶ クラスタを戻す"
    backups="$(echo "$backups" | grep -x "$APP_SECRET$SUFFIX" || true) $(echo "$backups" | grep -vx "$APP_SECRET$SUFFIX" || true)"
    for b in $backups; do
        kube get secret "$b" -o json > "$WORK/one.json"
        py restore "$WORK/one.json" "$WORK/put.json" "$LABEL"
        kube replace -f "$WORK/put.json" >/dev/null || die "$b のロールバック失敗"
        ok "${b%"$SUFFIX"}"
    done
    say "▶ このマシンのファイル"
    local any=0
    for f in "$CERTS_DIR"/*"$SUFFIX" "$SECRET_FILE$SUFFIX"; do
        [ -f "$f" ] || continue; any=1
        mv "$f" "${f%"$SUFFIX"}"; ok "${f%"$SUFFIX"}"
    done
    [ "$any" = 1 ] || info "なし"
    restart_all || exit 1
    say "✅ 戻した。コピーは残っている — 再び試す前に $0 cleanup"
}

# ── cleanup ────────────────────────────────────────────────────────────────────────────
do_cleanup() {
    kube get secrets -o json > "$WORK/all.json"
    local backups; backups=$(py backups "$WORK/all.json" "$LABEL")
    for b in $backups; do kube delete secret "$b" >/dev/null && ok "削除 $b"; done
    for f in "$CERTS_DIR"/*"$SUFFIX" "$SECRET_FILE$SUFFIX"; do
        [ -f "$f" ] || continue; rm -f "$f" && ok "削除 $f"
    done
    say "✅ ロールバック用コピーの整理完了"
}

case "$MODE" in
    check) do_check ;;
    apply) do_apply ;;
    rollback) do_rollback ;;
    cleanup) do_cleanup ;;
esac
