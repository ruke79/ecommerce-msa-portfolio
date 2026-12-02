#!/usr/bin/env bash
#
# 運用アクション 62 — 本番 Secret(k8s/20-secret.yaml)を SOPS + age で**暗号化したままリポジトリに**置く(docs/57 §24)。
#
# なぜ: 今は平文の `k8s/20-secret.yaml` が本番ノード · 作業 PC に散らばっていて(gitignore)、どれが最新か · いつ何が変わったか
# 知る手段がない(ops/27 がドリフトを事後に探す)。暗号文(`k8s/20-secret.enc.yaml`)をコミットすれば履歴が残り、値は age 秘密鍵が
# ある場所でだけ復号できる。キー名 · メタデータは平文なので、レビューで「何が変わったか」は見える(値は見えない)。
# なぜ SOPS + age か(Vault · Sealed Secrets ではなく): 運用者 1 人 · ノード 1 台 — サーバーなしでファイル一つ、クラスター鍵のバックアップ義務なし。
#
# 使い方:
# age 鍵を作る(あればそのまま) — 公開鍵だけを出力。ファイルを渡すとその名前で:
#                                                    保管用(オフライン) · 他の機械用の鍵をこの機械の鍵とは別に作る
#                                                    (例: keygen ~/age-offline.txt → 移した後この機械では消す)
# .sops.yaml の受信者(公開鍵)を決める — 本番ノード · 作業 PC · 保管用を一つずつ
# 平文 → 暗号文(往復確認の後に置き換える)
# 暗号文がすべて暗号化されているか · 復号できるか · 例示とキー名が同じか · 平文と同じか
# 復号して kubectl apply(平文は 700 の一時ディレクトリにだけ)。まずクラスターと比べる —
#                                                    クラスターにだけあるキーがあれば拒否(apply が消す)、変わる · 新しく増えるキーは
#                                                    EXPECT_CHANGED="K1 K2" で名前を挙げる必要がある — 古い暗号文が本番の値を上書きしないように(2026-11-20)
# クラスター Secret → 平文(0600) — 暗号文が本番より古いとき本番の値からやり直す
# 平文ファイルに復号する(0600) — 他の ops スクリプトが平文を読むときだけ
# .sops.yaml の受信者が変わった後 — 値はそのまま、受信者だけをやり直す
# 暗号文 ↔ クラスターの Secret — どのキーが違うか(値なしで指紋)。ops/28 がデプロイ前に呼ぶ
# 保管鍵の復旧訓練 — その鍵一つで復号できるか · 平文 · クラスターと同じか(四半期ごと、docs/57 §24)
# 交換点検表 — キーごとに値が最後に変わった日(履歴の版ごとの指紋) · 古い順
#
# 守ること: 値を出力しない(キー名 · 件数 · 指紋の先頭 12 文字だけ)。平文は umask 077 · 一時ファイルは消す。
# 秘密鍵の場所: SOPS_AGE_KEY_FILE(既定 ~/.config/sops/age/keys.txt) — リポジトリの外。失うとその鍵でしか復号できなかった暗号文は復号できない →
# 受信者を三つ(本番ノード · 作業 PC · オフライン保管)にする理由。
set -euo pipefail

cd "$(dirname "$0")/.."
PLAIN="${SOPS_PLAIN:-k8s/20-secret.yaml}"
ENC="${SOPS_ENC:-k8s/20-secret.enc.yaml}"
EXAMPLE="k8s/20-secret.example.yaml"
CONFIG="${SOPS_CONFIG:-.sops.yaml}"
KEY_FILE="${SOPS_AGE_KEY_FILE:-$HOME/.config/sops/age/keys.txt}"
NS="${SECRET_NAMESPACE:-ecommerce}"
SECRET_NAME="${SECRET_NAME:-ecommerce-secrets}"
export SOPS_AGE_KEY_FILE="$KEY_FILE"
SOPS="${SOPS_BIN:-sops}"

die() { echo "🔴 $*" >&2; exit 1; }

# die(exit) で終わっても一時ファイルを消す — RETURN トラップは exit では動かず、encrypt が失敗すると `20-secret.enc.yaml.XXXXXX`
# が k8s/ に残った(2026-11-20 本番ノード)。
CLEANUP=()
trap 'rm -rf ${CLEANUP[@]+"${CLEANUP[@]}"}' EXIT
need() { command -v "$1" >/dev/null 2>&1 || die "$1 がない — $2"; }

# stringData · data のキー名(ソート済み) — 値は見ない。
# 🐛 最初は 2 桁のインデントだけを見ていた — sops は 4 桁で書き直す。そのため暗号文の「平文混入」検査が 1 行も見ずに通っていた。
#    インデントに関係なくその節の第 1 階層のキーを読む(コメント · 空行は除く)。
section_lines() {
    awk '/^(stringData|data):/ { inside = 1; next }
         /^[^ #]/ { inside = 0 }
         inside && /^[ ]+[A-Za-z0-9_.-]+:/ { print }' "$1"
}

key_names() {
    section_lines "$1" | sed -E 's/^[ ]+//; s/:.*//' | sort
}

# 値ごとに sha256 の先頭 12 文字 — 平文と暗号文が同じ値を持つかを値なしで比べる。
fingerprints() {
    python3 - "$1" <<'PY'
import hashlib, sys, yaml
doc = yaml.safe_load(open(sys.argv[1]))
for section in ("stringData", "data"):
    for k, v in sorted((doc.get(section) or {}).items()):
        print(k, hashlib.sha256(str(v).encode()).hexdigest()[:12])
PY
}

recipients_ok() {
    [ -f "$CONFIG" ] || die "$CONFIG がない — ./ops/62-secrets-sops.sh init <age 公開鍵…>"
    if grep -q 'age1REPLACE_ME' "$CONFIG"; then
        die "$CONFIG の受信者がプレースホルダ(age1REPLACE_ME)だ — ./ops/62-secrets-sops.sh init <age 公開鍵…>"
    fi
}

plain_not_tracked() {
    if git ls-files --error-unmatch "$PLAIN" >/dev/null 2>&1; then
        die "$PLAIN が git で追跡されている — 'git rm --cached $PLAIN' の後に値を交換する(すでに履歴に残った)"
    fi
}

cmd_keygen() {
    need age-keygen "age をインストールする(apt install age)"
    # 🐛 2026-11-19 利用者の指摘: ファイル名が SOPS_AGE_KEY_FILE(既定 ~/.config/sops/age/keys.txt)一つに固定で、保管用の鍵を別に作る
    #    ことができなかった。引数で受け取る — この機械が使う鍵(SOPS_AGE_KEY_FILE)には触れない。
    local KEY_FILE="${1:-$KEY_FILE}"
    if [ -d "$KEY_FILE" ]; then die "$KEY_FILE はディレクトリだ — ファイル名を渡す(例: $KEY_FILE/age-offline.txt)"; fi
    if [ -f "$KEY_FILE" ]; then
        echo "ℹ️  すでにある: $KEY_FILE"
    else
        install -d -m 700 "$(dirname "$KEY_FILE")"
        (umask 077; age-keygen -o "$KEY_FILE" 2>/dev/null)
        echo "✅ 作った: $KEY_FILE (0600 — リポジトリの外、バックアップはオフラインで)"
    fi
    echo "公開鍵(受信者として init に渡す):"
    age-keygen -y "$KEY_FILE"
    if [ "$KEY_FILE" != "$SOPS_AGE_KEY_FILE" ]; then
        echo "ℹ️  このファイルで復号するには: SOPS_AGE_KEY_FILE=$KEY_FILE ./ops/62-secrets-sops.sh check — 保管用なら移した後このマシンからは消す"
    fi
}

cmd_init() {
    [ "$#" -ge 1 ] || die "受信者(age 公開鍵)を一つ以上 — 例: init age1… age1…"
    local r
    for r in "$@"; do
        [[ "$r" =~ ^age1[0-9a-z]{58}$ ]] || die "age 公開鍵の形ではない: ${r:0:12}…"
    done
    # 同じ鍵を二度渡しても一度だけ書く(順序は保つ) — 2026-11-19 本番ノードの .sops.yaml に同じ鍵が二つ入っていた。
    # sops は重複を拒まないため静かに残り、レビューで「受信者が三人」に見えて誰が他にいるのか数えさせる。
    local uniq=() seen
    for r in "$@"; do
        seen=0
        for u in "${uniq[@]:-}"; do [ "$u" = "$r" ] && seen=1 && break; done
        [ "$seen" = 1 ] || uniq+=("$r")
    done
    local joined
    joined=$(IFS=,; echo "${uniq[*]}")
    cat > "$CONFIG" <<EOF
# SOPS の規則 — ops/62-secrets-sops.sh init が書く(docs/57 §24)。受信者は公開鍵なのでコミットしてよい。
creation_rules:
  - path_regex: k8s/20-secret\\.enc\\.yaml\$
    # 値だけを暗号化する — kind · metadata · キー名は平文で残り、レビューで何が変わったかが見える。
    encrypted_regex: ^(data|stringData)\$
    age: $joined
EOF
    echo "✅ $CONFIG — 受信者 ${#uniq[@]} 人$([ "${#uniq[@]}" -ne "$#" ] && echo " (重複 $(( $# - ${#uniq[@]} )) 個を除去)"). すでに暗号文があれば: ./ops/62-secrets-sops.sh updatekeys"
}

cmd_encrypt() {
    need "$SOPS" "sops をインストールする(docs/57 §24 — リリースバイナリ + チェックサム)"
    recipients_ok
    plain_not_tracked
    [ -f "$PLAIN" ] || die "$PLAIN がない — 平文をこの場所に置いてもう一度"
    local tmp
    tmp=$(mktemp "${ENC}.XXXXXX"); CLEANUP+=("$tmp")
    "$SOPS" --config "$CONFIG" --encrypt --filename-override "$ENC" --input-type yaml --output-type yaml "$PLAIN" > "$tmp"
    # 往復確認 — 復号して同じキー · 同じ値(指紋)かを確かめてからだけ置き換える。
    local back
    back=$(mktemp); CLEANUP+=("$back")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$tmp" > "$back") \
        || { rm -f "$back"; die "今作った暗号文をこのマシンの鍵で復号できなかった — このマシンの公開鍵が受信者にあるか(keygen の出力)"; }
    if [ "$(fingerprints "$PLAIN")" != "$(fingerprints "$back")" ]; then
        rm -f "$back"; die "往復の結果が平文と違う — 暗号文を変えない"
    fi
    rm -f "$back"
    mv "$tmp" "$ENC"
    echo "✅ $ENC — キー $(key_names "$PLAIN" | wc -l) 個を暗号化。コミットする: git add $ENC $CONFIG"
    echo "   クラスタと同じか: ./ops/62-secrets-sops.sh drift — 変えたキーだけが違うはず(apply はその名前を EXPECT_CHANGED に)"
}

cmd_check() {
    [ -f "$ENC" ] || die "$ENC がない — 先に encrypt"
    local bad=0
    # ① 値がすべて暗号文か — 平文が混ざったままコミットされるのを防ぐ(ガード B-118 も同じものを見る)。
    local leaked
    # 空の値("")は sops が暗号化しない — 隠すものがないので漏えいではない。
    leaked=$(section_lines "$ENC" | grep -v 'ENC\[AES256_GCM,' | grep -vE ':[ ]*(""|'"''"')?[ ]*$' \
        | sed -E 's/^[ ]+//; s/:.*//' || true)
    local count
    count=$(key_names "$ENC" | wc -l)
    [ "$count" -gt 0 ] || { echo "🔴 暗号文からキーを一つも読めなかった — 形が違う"; bad=1; }
    if [ -n "$leaked" ]; then echo "🔴 暗号化されていない値: $(tr '\n' ' ' <<<"$leaked")"; bad=1; else echo "✅ 値はすべて暗号文"; fi
    grep -q '^sops:' "$ENC" || { echo "🔴 sops メタデータがない"; bad=1; }
    # ② 例示とキー名が同じか — 新しいキーを例示だけ · 暗号文だけに入れたものを見つける。
    local missing extra
    missing=$(comm -23 <(key_names "$EXAMPLE") <(key_names "$ENC") | tr '\n' ' ')
    extra=$(comm -13 <(key_names "$EXAMPLE") <(key_names "$ENC") | tr '\n' ' ')
    [ -z "${missing// /}" ] && echo "✅ 例のキーはすべてある" || { echo "⚠️  例にはあり暗号文にないキー: $missing"; }
    [ -z "${extra// /}" ] || echo "ℹ️  暗号文にだけあるキー(例に足すか見る): $extra"
    # ③ 復号できるか · 平文があれば同じか(値なしで指紋で)。
    if command -v "$SOPS" >/dev/null 2>&1 && [ -f "$KEY_FILE" ]; then
        local back
        back=$(mktemp)
        if (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$back" 2>/dev/null); then
            echo "✅ このマシンの鍵で復号できる"
            if [ -f "$PLAIN" ]; then
                local differ
                differ=$(diff <(fingerprints "$PLAIN") <(fingerprints "$back") | awk '/^[<>]/ {print $2}' | sort -u | tr '\n' ' ' || true)  # diff は違えば 1 — pipefail で黙って終わらないように
                if [ -z "${differ// /}" ]; then echo "✅ 平文 $PLAIN と同じ"
                else echo "⚠️  平文と違うキー: $differ— どちらが最新かを見て encrypt または decrypt"; bad=1; fi
            fi
        else
            echo "🔴 このマシンの鍵($KEY_FILE)で復号できない — 受信者にこのマシンがない"; bad=1
        fi
        rm -f "$back"
    else
        echo "ℹ️  sops · 秘密鍵がないので復号を試していない"
    fi
    plain_not_tracked
    return $bad
}

cmd_apply() {
    need "$SOPS" "sops をインストールする"
    need kubectl "クラスタに届く場所で実行する"
    [ -f "$ENC" ] || die "$ENC がない"
    # 🐛 2026-11-20 本番: 11-19 の古い平文で作った暗号文を適用し、キー 22 個が古い値で上書きされ(10-25 に変えたストアのパスワード ·
    #    JWT · DB …)、暗号文になかったキー五つ(Redis のパスワード · OAuth 四つ)は消された — kubectl apply は前回の適用にあったキーが新しいファイルに
    #    なければ消す。新しい user-service Pod がキーストアを開けず CrashLoop、古い Pod たちが持っていた値で復旧した。
    #    今はまずクラスターと比べる: クラスターにだけあるキー → 拒否、値が変わる · 新しく増えるキー → EXPECT_CHANGED に名前が必要。
    local dir err
    dir=$(mktemp -d); chmod 700 "$dir"; CLEANUP+=("$dir")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null) \
        || die "このマシンの鍵($KEY_FILE)で暗号文を復号できない"
    if (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2> "$dir/err" < /dev/null); then
        normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
        normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
        local only_cluster changed k unexpected=""
        only_cluster=$(join -v2 <(cut -d' ' -f1 "$dir/a") <(cut -d' ' -f1 "$dir/b") | tr '\n' ' ')
        changed=$( { join -v1 <(cut -d' ' -f1 "$dir/a") <(cut -d' ' -f1 "$dir/b"); join "$dir/a" "$dir/b" | awk '$2 != $3 { print $1 }'; } \
            | sort -u | tr '\n' ' ')
        if [ -n "${only_cluster// /}" ]; then
            die "クラスタにだけあるキー: ${only_cluster}— 適用すると消える。暗号文が古い: ./ops/62-secrets-sops.sh from-cluster → 修正 → encrypt → drift"
        fi
        for k in $changed; do
            [[ " ${EXPECT_CHANGED:-} " == *" $k "* ]] || unexpected="$unexpected$k "
        done
        if [ -n "$unexpected" ]; then
            die "変わるか新しくできるキー: ${unexpected}— 変えるつもりのキーなら EXPECT_CHANGED=\"${unexpected% }\" でもう一度。でなければ暗号文が古い(from-cluster → encrypt)"
        fi
        if [ -z "${changed// /}" ]; then echo "✅ クラスタと同じ — 適用するものがない"; return 0; fi
        echo "▶ 変わるキー: $changed"
    else
        err=$(cat "$dir/err")
        [[ "$err" == *NotFound* || "$err" == *"not found"* ]] \
            || die "クラスタから $NS/$SECRET_NAME を読めなかった — 比較なしには適用しない"
        echo "ℹ️  クラスタに $NS/$SECRET_NAME がない — 新しく作る"
    fi
    # 平文は 700 の一時ディレクトリの中だけ — 終われば EXIT トラップが消す。
    kubectl apply -f "$dir/plain.yaml" < /dev/null
    echo "✅ 適用 — 値が変わったキーを読む Deployment は再起動しないと新しい値を読まない(ops/28 --restart または該当 ops)"
}

# クラスター Secret → 平文 — 暗号文が本番より古いとき本番の値からやり直す(2026-11-20)。値は出力しない。
# UTF-8 の値は stringData(1 行の JSON 文字列 — 手で直しやすいように)、それ以外のバイトは data(base64)。
cmd_from_cluster() {
    need kubectl "クラスタに届く場所で実行する"
    need python3 "python3 をインストールする"
    if [ -f "$PLAIN" ] && [ "${FORCE:-0}" != 1 ]; then
        die "$PLAIN がすでにある — 上書きしない(その平文が古ければ FORCE=1)"
    fi
    local dir tmp
    dir=$(mktemp -d); chmod 700 "$dir"; CLEANUP+=("$dir")
    (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" < /dev/null) \
        || die "クラスタから $NS/$SECRET_NAME を読めなかった"
    (umask 077; python3 - "$dir/cluster.json" > "$dir/plain.yaml") <<'PY' || die "平文を作れなかった"
import base64, json, sys
doc = json.load(open(sys.argv[1]))
meta = doc.get("metadata") or {}
text, raw = {}, {}
for k, v in sorted((doc.get("data") or {}).items()):
    b = base64.b64decode(v or "")
    try:
        text[k] = b.decode("utf-8")
    except UnicodeDecodeError:
        raw[k] = v
out = ["# ops/62 from-cluster — クラスタの Secret から作った平文。コミットしない(gitignore)。直した後 encrypt → drift.",
       "apiVersion: v1", "kind: Secret", "metadata:",
       "  name: " + json.dumps(meta.get("name", "")),
       "  namespace: " + json.dumps(meta.get("namespace", "")),
       "type: " + json.dumps(doc.get("type", "Opaque"))]
if text:
    out.append("stringData:")
    out += ["  %s: %s" % (k, json.dumps(v, ensure_ascii=False)) for k, v in text.items()]
if raw:
    out.append("data:")
    out += ["  %s: %s" % (k, v) for k, v in raw.items()]
print("\n".join(out))
PY
    tmp=$(mktemp "${PLAIN}.XXXXXX"); CLEANUP+=("$tmp")
    cat "$dir/plain.yaml" > "$tmp"; chmod 600 "$tmp"; mv "$tmp" "$PLAIN"
    plain_not_tracked
    echo "✅ $PLAIN (0600) — クラスタのキー $(key_names "$PLAIN" | wc -l) 個。直した後 encrypt → drift(変えたキーだけが違うはず)"
}

cmd_decrypt() {
    need "$SOPS" "sops をインストールする"
    [ -f "$ENC" ] || die "$ENC がない"
    local tmp
    tmp=$(mktemp "${PLAIN}.XXXXXX")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$tmp") || { rm -f "$tmp"; die "復号できなかった"; }
    if [ -f "$PLAIN" ] && [ "${FORCE:-0}" != 1 ] && [ "$(fingerprints "$PLAIN")" != "$(fingerprints "$tmp")" ]; then
        local differ
        differ=$(diff <(fingerprints "$PLAIN") <(fingerprints "$tmp") | awk '/^[<>]/ {print $2}' | sort -u | tr '\n' ' ' || true)  # diff は違えば 1 — pipefail で黙って終わらないように
        rm -f "$tmp"
        die "既存の平文と違うキー: $differ— 上書きしない(平文が最新なら encrypt、暗号文が最新なら FORCE=1)"
    fi
    chmod 600 "$tmp"; mv "$tmp" "$PLAIN"
    plain_not_tracked
    echo "✅ $PLAIN (0600) — 使い終わったら消してよい(暗号文が原本)"
}

cmd_updatekeys() {
    need "$SOPS" "sops をインストールする"
    recipients_ok
    [ -f "$ENC" ] || die "$ENC がない"
    "$SOPS" --config "$CONFIG" updatekeys --yes "$ENC"
    echo "✅ 受信者を $CONFIG のとおりに — 外した人の鍵ではもう復号できない(その人がすでに値を見たなら値そのものを交換する)"
}

# 値を正規化した指紋 — stringData は値そのまま、data · クラスター Secret は base64 を解いたバイト。同じ値なら同じ指紋だ。
normalized_fingerprints() {   # $1 = マニフェスト yaml | secret json, $2 = yaml|json
    python3 - "$1" "$2" <<'PY'
import base64, hashlib, json, sys, yaml
path, kind = sys.argv[1], sys.argv[2]
doc = json.load(open(path)) if kind == "json" else yaml.safe_load(open(path))
out = {}
for k, v in (doc.get("stringData") or {}).items():
    out[k] = hashlib.sha256(("" if v is None else str(v)).encode()).hexdigest()[:12]
for k, v in (doc.get("data") or {}).items():
    out[k] = hashlib.sha256(base64.b64decode(v or "")).hexdigest()[:12]
for k in sorted(out):
    print(k, out[k])
PY
}

# 二つの指紋一覧の差をキー名だけで。同じなら 0、違えば 1。
compare_fingerprints() {   # $1 左の名前, $2 左のファイル, $3 右の名前, $4 右のファイル
    local only_l only_r differ
    only_l=$(join -v1 <(cut -d' ' -f1 "$2") <(cut -d' ' -f1 "$4") | tr '\n' ' ')
    only_r=$(join -v2 <(cut -d' ' -f1 "$2") <(cut -d' ' -f1 "$4") | tr '\n' ' ')
    differ=$(join "$2" "$4" | awk '$2 != $3 { print $1 }' | tr '\n' ' ')
    [ -z "${only_l// /}" ] || echo "  ⚠️  $1 にだけあるキー: $only_l"
    [ -z "${only_r// /}" ] || echo "  ⚠️  $3 にだけあるキー: $only_r"
    [ -z "${differ// /}" ] || echo "  ⚠️  値が違うキー: $differ"
    [ -z "${only_l// /}${only_r// /}${differ// /}" ]
}

cmd_drift() {
    need "$SOPS" "sops をインストールする"
    need kubectl "クラスタに届く場所で実行する"
    [ -f "$ENC" ] || die "$ENC がない — 暗号文をまだ作っていない(encrypt)"
    local dir
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null) \
        || die "このマシンの鍵($KEY_FILE)で暗号文を復号できない"
    (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2>/dev/null) \
        || die "クラスタから $NS/$SECRET_NAME を読めなかった(コンテキスト: $(kubectl config current-context 2>/dev/null || echo なし))"
    normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
    normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
    echo "▶ 暗号文 $ENC ↔ クラスタ $NS/$SECRET_NAME (キー $(wc -l < "$dir/a") 個 · $(wc -l < "$dir/b") 個)"
    if compare_fingerprints "暗号文" "$dir/a" "クラスタ" "$dir/b"; then
        echo "  ✅ 同じ"
    else
        echo "  → 暗号文が最新なら ./ops/62-secrets-sops.sh apply、クラスタが最新なら(手で変えた) decrypt → その値で修正 → encrypt"
        return 1
    fi
}

cmd_drill() {
    [ "$#" -ge 1 ] || die "保管鍵のファイルを渡す — 例: drill /media/usb/age-offline-backup.txt"
    local key="$1"
    [ -f "$key" ] || die "$key がない"
    need "$SOPS" "sops をインストールする"
    need age-keygen "age をインストールする"
    [ -f "$ENC" ] || die "$ENC がない"
    local pub
    pub=$(age-keygen -y "$key" 2>/dev/null) || die "$key は age の秘密鍵ではない"
    echo "▶ 保管鍵の復旧訓練 — $key (公開鍵 ${pub:0:16}…)"
    local bad=0
    if grep -q "$pub" "$CONFIG" 2>/dev/null; then echo "  ✅ $CONFIG の受信者にある"
    else echo "  🔴 $CONFIG の受信者にない — この鍵では次の encrypt から復号できない(init に入れて updatekeys)"; bad=1; fi
    local dir
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    # この機械の鍵は使わない — 保管鍵一つだけで復号できなければならない。
    if (umask 077; SOPS_AGE_KEY_FILE="$key" "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null); then
        normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
        echo "  ✅ この鍵一つで復号できる — キー $(wc -l < "$dir/a") 個"
        if [ -f "$PLAIN" ]; then
            normalized_fingerprints "$PLAIN" yaml > "$dir/p"
            if compare_fingerprints "保管鍵で復号したもの" "$dir/a" "平文 $PLAIN" "$dir/p"; then echo "  ✅ 平文と同じ"; else bad=1; fi
        fi
        if command -v kubectl >/dev/null 2>&1 && kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2>/dev/null; then
            normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
            if compare_fingerprints "保管鍵で復号したもの" "$dir/a" "クラスタ" "$dir/b"; then echo "  ✅ クラスタと同じ"; else bad=1; fi
        else
            echo "  ℹ️  クラスタに届かないので比較しなかった"
        fi
    else
        echo "  🔴 この鍵で復号できない — 受信者から外れたか別の鍵だ。他の鍵がすべて失われると本番の秘密を失う"; bad=1
    fi
    [ "$bad" = 0 ] && echo "✅ 訓練合格 — 日付を docs/57 §24 の点検表に書く(鍵はまたオフラインへ)"
    return $bad
}

# 四半期の交換点検表 — キーごとに値が最後に変わったコミット日、古い順。暗号文の行ではなく**値の指紋**で見る: encrypt は値をすべて
# 新しく暗号化するので(新しい IV)行は毎回変わる。履歴の版ごとにこの機械の鍵で復号し指紋だけを残す(値 · 平文ファイルは残さない)。
cmd_rotation() {
    need "$SOPS" "sops をインストールする"
    [ -f "$ENC" ] || die "$ENC がない"
    # 履歴は暗号文が入っているリポジトリから読む(SOPS_ENC で別の場所を指していても)。
    local gdir gname
    gdir=$(dirname "$ENC"); gname=$(basename "$ENC")
    git -C "$gdir" ls-files --error-unmatch "$gname" >/dev/null 2>&1 || die "$ENC がまだコミットされていない — 履歴がない"
    local days="${ROTATION_DAYS:-90}" now dir i=0 h ct cs
    now=$(date -u +%s)
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    # 新しいものから: 版ごとに「版番号 コミット時刻 日付 キー 指紋」の行。復号できない版(この機械が受信者でなかった頃)で止まる。
    while read -r h ct cs; do
        git -C "$gdir" show "$h:./$gname" > "$dir/enc.yaml" 2>/dev/null || continue
        (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$dir/enc.yaml" > "$dir/plain.yaml" 2>/dev/null) || {
            echo "  ℹ️  $cs 版からはこのマシンの鍵で復号できない — それより前は見ない"; break; }
        normalized_fingerprints "$dir/plain.yaml" yaml | sed "s/^/$i $ct $cs /" >> "$dir/history"
        rm -f "$dir/plain.yaml"
        i=$((i + 1))
    done < <(git -C "$gdir" log --format='%H %ct %cs' -- "$gname")
    [ -s "$dir/history" ] || die "履歴のどの版も復号できなかった"
    echo "▶ 四半期の交換点検表 — 値が最後に変わった日(版 $i 個 · 基準 ${days} 日)"
    # キーごとに: 現在(版 0)の指紋と同じ版が途切れずに続く最も古い版 = その値が入ったコミット
    python3 - "$dir/history" > "$dir/since" <<'PY'
import sys
by = {}
for line in open(sys.argv[1]):
    idx, ct, cs, k, fp = line.split()
    by.setdefault(int(idx), {})[k] = (ct, cs, fp)
for k, (ct, cs, fp) in by[0].items():
    since, i = (ct, cs), 1
    while i in by and by[i].get(k, (None, None, None))[2] == fp:
        since, i = by[i][k][:2], i + 1
    print(f"{since[0]}\t{since[1]}\t{k}")
PY
    local when d k age
    while IFS=$'\t' read -r when d k; do
        age=$(( (now - when) / 86400 ))
        if [ "$age" -ge "$days" ]; then echo "  ⏰ $k — $d (${age} 日)"; else echo "  ✅ $k — $d (${age} 日)"; fi
    done < <(sort -n "$dir/since")
    echo "  ⏰ は交換の番 — どの値を変えると何を再起動するかは docs/57 §24 の点検表"
}

case "${1:-}" in
  keygen)     shift; cmd_keygen "$@" ;;
  init)       shift; cmd_init "$@" ;;
  encrypt)    cmd_encrypt ;;
  check)      cmd_check ;;
  apply)      cmd_apply ;;
  from-cluster) cmd_from_cluster ;;
  decrypt)    cmd_decrypt ;;
  updatekeys) cmd_updatekeys ;;
  drift)      cmd_drift ;;
  drill)      shift; cmd_drill "$@" ;;
  rotation)   cmd_rotation ;;
  *) sed -n '2,31p' "$0"; exit 1 ;;
esac
