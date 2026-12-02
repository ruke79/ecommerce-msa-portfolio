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
need() { command -v "$1" >/dev/null 2>&1 || die "$1 이 없다 — $2"; }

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
    [ -f "$CONFIG" ] || die "$CONFIG 이 없다 — ./ops/62-secrets-sops.sh init <age 공개 키…>"
    if grep -q 'age1REPLACE_ME' "$CONFIG"; then
        die "$CONFIG 의 받는 사람이 자리표시(age1REPLACE_ME)다 — ./ops/62-secrets-sops.sh init <age 공개 키…>"
    fi
}

plain_not_tracked() {
    if git ls-files --error-unmatch "$PLAIN" >/dev/null 2>&1; then
        die "$PLAIN 이 git 에 추적되고 있다 — 'git rm --cached $PLAIN' 뒤 값을 교체한다(이미 이력에 남았다)"
    fi
}

cmd_keygen() {
    need age-keygen "age 를 설치한다(apt install age)"
    # 🐛 2026-11-19 利用者の指摘: ファイル名が SOPS_AGE_KEY_FILE(既定 ~/.config/sops/age/keys.txt)一つに固定で、保管用の鍵を別に作る
    #    ことができなかった。引数で受け取る — この機械が使う鍵(SOPS_AGE_KEY_FILE)には触れない。
    local KEY_FILE="${1:-$KEY_FILE}"
    if [ -d "$KEY_FILE" ]; then die "$KEY_FILE 은 디렉터리다 — 파일 이름을 준다(예: $KEY_FILE/age-offline.txt)"; fi
    if [ -f "$KEY_FILE" ]; then
        echo "ℹ️  이미 있다: $KEY_FILE"
    else
        install -d -m 700 "$(dirname "$KEY_FILE")"
        (umask 077; age-keygen -o "$KEY_FILE" 2>/dev/null)
        echo "✅ 만들었다: $KEY_FILE (0600 — 저장소 밖, 백업은 오프라인으로)"
    fi
    echo "공개 키(받는 사람으로 init 에 넘긴다):"
    age-keygen -y "$KEY_FILE"
    if [ "$KEY_FILE" != "$SOPS_AGE_KEY_FILE" ]; then
        echo "ℹ️  이 파일로 풀려면: SOPS_AGE_KEY_FILE=$KEY_FILE ./ops/62-secrets-sops.sh check — 보관용이면 옮긴 뒤 이 기계에서는 지운다"
    fi
}

cmd_init() {
    [ "$#" -ge 1 ] || die "받는 사람(age 공개 키)을 하나 이상 — 예: init age1… age1…"
    local r
    for r in "$@"; do
        [[ "$r" =~ ^age1[0-9a-z]{58}$ ]] || die "age 공개 키 모양이 아니다: ${r:0:12}…"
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
    echo "✅ $CONFIG — 받는 사람 ${#uniq[@]}명$([ "${#uniq[@]}" -ne "$#" ] && echo " (중복 $(( $# - ${#uniq[@]} ))개 제거)"). 이미 암호문이 있으면: ./ops/62-secrets-sops.sh updatekeys"
}

cmd_encrypt() {
    need "$SOPS" "sops 를 설치한다(docs/57 §24 — 릴리스 바이너리 + 체크섬)"
    recipients_ok
    plain_not_tracked
    [ -f "$PLAIN" ] || die "$PLAIN 이 없다 — 평문을 이 자리에 두고 다시"
    local tmp
    tmp=$(mktemp "${ENC}.XXXXXX"); CLEANUP+=("$tmp")
    "$SOPS" --config "$CONFIG" --encrypt --filename-override "$ENC" --input-type yaml --output-type yaml "$PLAIN" > "$tmp"
    # 往復確認 — 復号して同じキー · 同じ値(指紋)かを確かめてからだけ置き換える。
    local back
    back=$(mktemp); CLEANUP+=("$back")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$tmp" > "$back") \
        || { rm -f "$back"; die "방금 만든 암호문을 이 기계의 키로 풀지 못했다 — 이 기계의 공개 키가 받는 사람에 있는가(keygen 의 출력)"; }
    if [ "$(fingerprints "$PLAIN")" != "$(fingerprints "$back")" ]; then
        rm -f "$back"; die "왕복 결과가 평문과 다르다 — 암호문을 바꾸지 않는다"
    fi
    rm -f "$back"
    mv "$tmp" "$ENC"
    echo "✅ $ENC — 키 $(key_names "$PLAIN" | wc -l)개 암호화. 커밋한다: git add $ENC $CONFIG"
    echo "   클러스터와 같은지: ./ops/62-secrets-sops.sh drift — 바꾼 키만 달라야 한다(apply 는 그 이름을 EXPECT_CHANGED 로)"
}

cmd_check() {
    [ -f "$ENC" ] || die "$ENC 이 없다 — encrypt 먼저"
    local bad=0
    # ① 値がすべて暗号文か — 平文が混ざったままコミットされるのを防ぐ(ガード B-118 も同じものを見る)。
    local leaked
    # 空の値("")は sops が暗号化しない — 隠すものがないので漏えいではない。
    leaked=$(section_lines "$ENC" | grep -v 'ENC\[AES256_GCM,' | grep -vE ':[ ]*(""|'"''"')?[ ]*$' \
        | sed -E 's/^[ ]+//; s/:.*//' || true)
    local count
    count=$(key_names "$ENC" | wc -l)
    [ "$count" -gt 0 ] || { echo "🔴 암호문에서 키를 하나도 읽지 못했다 — 모양이 다르다"; bad=1; }
    if [ -n "$leaked" ]; then echo "🔴 암호화되지 않은 값: $(tr '\n' ' ' <<<"$leaked")"; bad=1; else echo "✅ 값이 모두 암호문"; fi
    grep -q '^sops:' "$ENC" || { echo "🔴 sops 메타데이터가 없다"; bad=1; }
    # ② 例示とキー名が同じか — 新しいキーを例示だけ · 暗号文だけに入れたものを見つける。
    local missing extra
    missing=$(comm -23 <(key_names "$EXAMPLE") <(key_names "$ENC") | tr '\n' ' ')
    extra=$(comm -13 <(key_names "$EXAMPLE") <(key_names "$ENC") | tr '\n' ' ')
    [ -z "${missing// /}" ] && echo "✅ 예시의 키가 모두 있다" || { echo "⚠️  예시에는 있고 암호문에 없는 키: $missing"; }
    [ -z "${extra// /}" ] || echo "ℹ️  암호문에만 있는 키(예시에 더할지 본다): $extra"
    # ③ 復号できるか · 平文があれば同じか(値なしで指紋で)。
    if command -v "$SOPS" >/dev/null 2>&1 && [ -f "$KEY_FILE" ]; then
        local back
        back=$(mktemp)
        if (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$back" 2>/dev/null); then
            echo "✅ 이 기계의 키로 풀린다"
            if [ -f "$PLAIN" ]; then
                local differ
                differ=$(diff <(fingerprints "$PLAIN") <(fingerprints "$back") | awk '/^[<>]/ {print $2}' | sort -u | tr '\n' ' ' || true)  # diff は違えば 1 — pipefail で黙って終わらないように
                if [ -z "${differ// /}" ]; then echo "✅ 평문 $PLAIN 과 같다"
                else echo "⚠️  평문과 다른 키: $differ— 어느 쪽이 최신인지 보고 encrypt 또는 decrypt"; bad=1; fi
            fi
        else
            echo "🔴 이 기계의 키($KEY_FILE)로 풀리지 않는다 — 받는 사람에 이 기계가 없다"; bad=1
        fi
        rm -f "$back"
    else
        echo "ℹ️  sops · 개인 키가 없어 풀어 보지 않았다"
    fi
    plain_not_tracked
    return $bad
}

cmd_apply() {
    need "$SOPS" "sops 를 설치한다"
    need kubectl "클러스터에 닿는 곳에서 돌린다"
    [ -f "$ENC" ] || die "$ENC 이 없다"
    # 🐛 2026-11-20 本番: 11-19 の古い平文で作った暗号文を適用し、キー 22 個が古い値で上書きされ(10-25 に変えたストアのパスワード ·
    #    JWT · DB …)、暗号文になかったキー五つ(Redis のパスワード · OAuth 四つ)は消された — kubectl apply は前回の適用にあったキーが新しいファイルに
    #    なければ消す。新しい user-service Pod がキーストアを開けず CrashLoop、古い Pod たちが持っていた値で復旧した。
    #    今はまずクラスターと比べる: クラスターにだけあるキー → 拒否、値が変わる · 新しく増えるキー → EXPECT_CHANGED に名前が必要。
    local dir err
    dir=$(mktemp -d); chmod 700 "$dir"; CLEANUP+=("$dir")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null) \
        || die "이 기계의 키($KEY_FILE)로 암호문이 풀리지 않는다"
    if (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2> "$dir/err" < /dev/null); then
        normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
        normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
        local only_cluster changed k unexpected=""
        only_cluster=$(join -v2 <(cut -d' ' -f1 "$dir/a") <(cut -d' ' -f1 "$dir/b") | tr '\n' ' ')
        changed=$( { join -v1 <(cut -d' ' -f1 "$dir/a") <(cut -d' ' -f1 "$dir/b"); join "$dir/a" "$dir/b" | awk '$2 != $3 { print $1 }'; } \
            | sort -u | tr '\n' ' ')
        if [ -n "${only_cluster// /}" ]; then
            die "클러스터에만 있는 키: ${only_cluster}— 적용하면 지워진다. 암호문이 낡았다: ./ops/62-secrets-sops.sh from-cluster → 고치기 → encrypt → drift"
        fi
        for k in $changed; do
            [[ " ${EXPECT_CHANGED:-} " == *" $k "* ]] || unexpected="$unexpected$k "
        done
        if [ -n "$unexpected" ]; then
            die "바뀌거나 새로 생기는 키: ${unexpected}— 바꾸려던 키가 맞으면 EXPECT_CHANGED=\"${unexpected% }\" 로 다시. 아니면 암호문이 낡았다(from-cluster → encrypt)"
        fi
        if [ -z "${changed// /}" ]; then echo "✅ 클러스터와 같다 — 적용할 것이 없다"; return 0; fi
        echo "▶ 바뀌는 키: $changed"
    else
        err=$(cat "$dir/err")
        [[ "$err" == *NotFound* || "$err" == *"not found"* ]] \
            || die "클러스터에서 $NS/$SECRET_NAME 를 읽지 못했다 — 비교 없이 적용하지 않는다"
        echo "ℹ️  클러스터에 $NS/$SECRET_NAME 이 없다 — 새로 만든다"
    fi
    # 平文は 700 の一時ディレクトリの中だけ — 終われば EXIT トラップが消す。
    kubectl apply -f "$dir/plain.yaml" < /dev/null
    echo "✅ 적용 — 값이 바뀐 키를 읽는 Deployment 는 재시작해야 새 값을 읽는다(ops/28 --restart 또는 해당 ops)"
}

# クラスター Secret → 平文 — 暗号文が本番より古いとき本番の値からやり直す(2026-11-20)。値は出力しない。
# UTF-8 の値は stringData(1 行の JSON 文字列 — 手で直しやすいように)、それ以外のバイトは data(base64)。
cmd_from_cluster() {
    need kubectl "클러스터에 닿는 곳에서 돌린다"
    need python3 "python3 를 설치한다"
    if [ -f "$PLAIN" ] && [ "${FORCE:-0}" != 1 ]; then
        die "$PLAIN 이 이미 있다 — 덮어쓰지 않는다(그 평문이 낡았으면 FORCE=1)"
    fi
    local dir tmp
    dir=$(mktemp -d); chmod 700 "$dir"; CLEANUP+=("$dir")
    (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" < /dev/null) \
        || die "클러스터에서 $NS/$SECRET_NAME 를 읽지 못했다"
    (umask 077; python3 - "$dir/cluster.json" > "$dir/plain.yaml") <<'PY' || die "평문을 만들지 못했다"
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
out = ["# ops/62 from-cluster — 클러스터 Secret 에서 만든 평문. 커밋하지 않는다(gitignore). 고친 뒤 encrypt → drift.",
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
    echo "✅ $PLAIN (0600) — 클러스터의 키 $(key_names "$PLAIN" | wc -l)개. 고친 뒤 encrypt → drift(바꾼 키만 달라야 한다)"
}

cmd_decrypt() {
    need "$SOPS" "sops 를 설치한다"
    [ -f "$ENC" ] || die "$ENC 이 없다"
    local tmp
    tmp=$(mktemp "${PLAIN}.XXXXXX")
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$tmp") || { rm -f "$tmp"; die "풀지 못했다"; }
    if [ -f "$PLAIN" ] && [ "${FORCE:-0}" != 1 ] && [ "$(fingerprints "$PLAIN")" != "$(fingerprints "$tmp")" ]; then
        local differ
        differ=$(diff <(fingerprints "$PLAIN") <(fingerprints "$tmp") | awk '/^[<>]/ {print $2}' | sort -u | tr '\n' ' ' || true)  # diff は違えば 1 — pipefail で黙って終わらないように
        rm -f "$tmp"
        die "있는 평문과 다른 키: $differ— 덮어쓰지 않는다(평문이 최신이면 encrypt, 암호문이 최신이면 FORCE=1)"
    fi
    chmod 600 "$tmp"; mv "$tmp" "$PLAIN"
    plain_not_tracked
    echo "✅ $PLAIN (0600) — 다 쓴 뒤 지워도 된다(암호문이 원본)"
}

cmd_updatekeys() {
    need "$SOPS" "sops 를 설치한다"
    recipients_ok
    [ -f "$ENC" ] || die "$ENC 이 없다"
    "$SOPS" --config "$CONFIG" updatekeys --yes "$ENC"
    echo "✅ 받는 사람을 $CONFIG 대로 — 뺀 사람의 키로는 이제 못 푼다(그 사람이 값을 이미 봤다면 값 자체를 교체한다)"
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
    [ -z "${only_l// /}" ] || echo "  ⚠️  $1 에만 있는 키: $only_l"
    [ -z "${only_r// /}" ] || echo "  ⚠️  $3 에만 있는 키: $only_r"
    [ -z "${differ// /}" ] || echo "  ⚠️  값이 다른 키: $differ"
    [ -z "${only_l// /}${only_r// /}${differ// /}" ]
}

cmd_drift() {
    need "$SOPS" "sops 를 설치한다"
    need kubectl "클러스터에 닿는 곳에서 돌린다"
    [ -f "$ENC" ] || die "$ENC 이 없다 — 암호문을 아직 만들지 않았다(encrypt)"
    local dir
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null) \
        || die "이 기계의 키($KEY_FILE)로 암호문이 풀리지 않는다"
    (umask 077; kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2>/dev/null) \
        || die "클러스터에서 $NS/$SECRET_NAME 를 읽지 못했다(컨텍스트: $(kubectl config current-context 2>/dev/null || echo 없음))"
    normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
    normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
    echo "▶ 암호문 $ENC ↔ 클러스터 $NS/$SECRET_NAME (키 $(wc -l < "$dir/a")개 · $(wc -l < "$dir/b")개)"
    if compare_fingerprints "암호문" "$dir/a" "클러스터" "$dir/b"; then
        echo "  ✅ 같다"
    else
        echo "  → 암호문이 최신이면 ./ops/62-secrets-sops.sh apply, 클러스터가 최신이면(손으로 바꿨다) decrypt → 그 값으로 고치기 → encrypt"
        return 1
    fi
}

cmd_drill() {
    [ "$#" -ge 1 ] || die "보관 키 파일을 준다 — 예: drill /media/usb/age-offline-backup.txt"
    local key="$1"
    [ -f "$key" ] || die "$key 이 없다"
    need "$SOPS" "sops 를 설치한다"
    need age-keygen "age 를 설치한다"
    [ -f "$ENC" ] || die "$ENC 이 없다"
    local pub
    pub=$(age-keygen -y "$key" 2>/dev/null) || die "$key 은 age 개인 키가 아니다"
    echo "▶ 보관 키 복구 훈련 — $key (공개 키 ${pub:0:16}…)"
    local bad=0
    if grep -q "$pub" "$CONFIG" 2>/dev/null; then echo "  ✅ $CONFIG 의 받는 사람에 있다"
    else echo "  🔴 $CONFIG 의 받는 사람에 없다 — 이 키로는 다음 encrypt 부터 풀 수 없다(init 에 넣고 updatekeys)"; bad=1; fi
    local dir
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    # この機械の鍵は使わない — 保管鍵一つだけで復号できなければならない。
    if (umask 077; SOPS_AGE_KEY_FILE="$key" "$SOPS" --decrypt --input-type yaml --output-type yaml "$ENC" > "$dir/plain.yaml" 2>/dev/null); then
        normalized_fingerprints "$dir/plain.yaml" yaml > "$dir/a"
        echo "  ✅ 이 키 하나로 풀린다 — 키 $(wc -l < "$dir/a")개"
        if [ -f "$PLAIN" ]; then
            normalized_fingerprints "$PLAIN" yaml > "$dir/p"
            if compare_fingerprints "보관 키로 푼 것" "$dir/a" "평문 $PLAIN" "$dir/p"; then echo "  ✅ 평문과 같다"; else bad=1; fi
        fi
        if command -v kubectl >/dev/null 2>&1 && kubectl -n "$NS" get secret "$SECRET_NAME" -o json > "$dir/cluster.json" 2>/dev/null; then
            normalized_fingerprints "$dir/cluster.json" json > "$dir/b"
            if compare_fingerprints "보관 키로 푼 것" "$dir/a" "클러스터" "$dir/b"; then echo "  ✅ 클러스터와 같다"; else bad=1; fi
        else
            echo "  ℹ️  클러스터에 닿지 않아 비교하지 않았다"
        fi
    else
        echo "  🔴 이 키로 풀리지 않는다 — 받는 사람에서 빠졌거나 다른 키다. 다른 키가 모두 사라지면 운영 비밀을 잃는다"; bad=1
    fi
    [ "$bad" = 0 ] && echo "✅ 훈련 통과 — 날짜를 docs/57 §24 의 점검표에 적는다(키는 다시 오프라인으로)"
    return $bad
}

# 四半期の交換点検表 — キーごとに値が最後に変わったコミット日、古い順。暗号文の行ではなく**値の指紋**で見る: encrypt は値をすべて
# 新しく暗号化するので(新しい IV)行は毎回変わる。履歴の版ごとにこの機械の鍵で復号し指紋だけを残す(値 · 平文ファイルは残さない)。
cmd_rotation() {
    need "$SOPS" "sops 를 설치한다"
    [ -f "$ENC" ] || die "$ENC 이 없다"
    # 履歴は暗号文が入っているリポジトリから読む(SOPS_ENC で別の場所を指していても)。
    local gdir gname
    gdir=$(dirname "$ENC"); gname=$(basename "$ENC")
    git -C "$gdir" ls-files --error-unmatch "$gname" >/dev/null 2>&1 || die "$ENC 이 아직 커밋되지 않았다 — 이력이 없다"
    local days="${ROTATION_DAYS:-90}" now dir i=0 h ct cs
    now=$(date -u +%s)
    dir=$(mktemp -d); chmod 700 "$dir"
    trap 'rm -rf "$dir"' RETURN
    # 新しいものから: 版ごとに「版番号 コミット時刻 日付 キー 指紋」の行。復号できない版(この機械が受信者でなかった頃)で止まる。
    while read -r h ct cs; do
        git -C "$gdir" show "$h:./$gname" > "$dir/enc.yaml" 2>/dev/null || continue
        (umask 077; "$SOPS" --decrypt --input-type yaml --output-type yaml "$dir/enc.yaml" > "$dir/plain.yaml" 2>/dev/null) || {
            echo "  ℹ️  $cs 판부터는 이 기계의 키로 풀리지 않는다 — 그 앞은 보지 않는다"; break; }
        normalized_fingerprints "$dir/plain.yaml" yaml | sed "s/^/$i $ct $cs /" >> "$dir/history"
        rm -f "$dir/plain.yaml"
        i=$((i + 1))
    done < <(git -C "$gdir" log --format='%H %ct %cs' -- "$gname")
    [ -s "$dir/history" ] || die "이력의 어느 판도 풀리지 않았다"
    echo "▶ 분기 교체 점검표 — 값이 마지막으로 바뀐 날(판 $i개 · 기준 ${days}일)"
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
        if [ "$age" -ge "$days" ]; then echo "  ⏰ $k — $d (${age}일)"; else echo "  ✅ $k — $d (${age}일)"; fi
    done < <(sort -n "$dir/since")
    echo "  ⏰ 는 교체 차례 — 어떤 값을 바꾸면 무엇을 재시작하는지는 docs/57 §24 의 점검표"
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
