#!/usr/bin/env bash
#
# git 履歴全体から認証情報を探す。**値は決して出力しない。**
#
# なぜ必要か: 作業ツリーをきれいにすることと履歴をきれいにすることはまったく別のことだ。
# このリポジトリは docs/13 · ops/01 で作業ツリーから秘密を取り除いたが、**履歴にはそのまま残っていた。**
# 公開リポジトリなので、コミット SHA さえ分かれば誰でもブラウザで読める。
#
#   https://github.com/ruke79/ecommerce-msa/blob/<SHA>/backend/src/main/resources/application.properties
#
# ⚠️ このスクリプトは**検知だけ**する。見つかったらやることは二つで、順序が重要だ:
#      1) ops/README.md の破棄チェックリストどおりに**認証情報を破棄・再発行**する  ← 本当の解決策
#      2) ops/21-purge-history-secrets.sh で履歴を整理する                  ← 後片付け
#    2 を先にして 1 を後回しにすると何も解決しない。履歴を消しても既に漏れた値は
#    有効なまま残るからだ(docs/30 §2)。
#
# 使い方:
# 履歴全体
# 現在のチェックアウトのみ(速い、コミット前の点検用)
# ⭐ GitHub の refs/pull/* まで — 整理後に必ず
# その範囲のコミットが入れた blob だけ — CI がプッシュ・PR ごとに(docs/57 §6)
#
set -euo pipefail
# SECRET-SCANNER-SELF-EXCLUDE — このファイルは認証情報の**パターン**を含むので自分自身に引っかかる。
# パスではなく目印で除外する理由: 名前が変わっても、履歴の古い版を
# 検査するときもそのまま動かなければならないからだ。


# すでにどこかの git リポジトリの中で実行しているなら**そこを**検査する。
#
# 自分のリポジトリへ cd しない理由: ops/21 が書き換えたクローンをこのスクリプトで再検査する。
# 無条件に自分の親へ移動すると、そのとき元のリポジトリを検査することになり、「整理した」という確認が
# 整理されていないリポジトリを見て出てくることになる — 検証として最悪の失敗だ。
if ! git rev-parse --git-dir >/dev/null 2>&1; then
    cd "$(cd "$(dirname "$0")/.." && pwd)"
fi

MODE="history"
RANGE=""
case "${1:-}" in
    --head)   MODE="head" ;;
    --remote) MODE="remote" ;;
    # 範囲モード:「現在のツリー」だけを見ると、PR の中で入れて次のコミットで消した秘密を見逃す — そのコミットはマージされると
    # 履歴にそのまま残る。履歴全体は毎回回すには重い。今回入ってきたコミットが作った blob だけを見る。
    --range)  MODE="range"; RANGE="${2:-}" ;;
esac

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
bad()  { printf '  \033[0;31m🔴\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

command -v git >/dev/null || die "git 이 필요합니다"
command -v python3 >/dev/null || die "python3 이 필요합니다"

# シャロークローンなら履歴の大半がない。それを知らずに「きれいだ」と結論づけるのは最悪だ。
if [ "$MODE" = "history" ] && [ "$(git rev-parse --is-shallow-repository)" = "true" ]; then
    die "얕은 클론입니다 — 이력의 일부만 있어 검사 결과를 믿을 수 없습니다.
    먼저: git fetch --unshallow"
fi

# ── リモートモード: GitHub の refs/pull/* まで見る ───────────────────────────
#
# ⭐ このモードがないと**「整理した」が嘘になる。**
#
# 履歴を書き換えて force-push しても、GitHub は閉じた PR の参照(refs/pull/N/head)をそのまま
# 保持する。その参照は古いコミットを掴んでおり、**クライアントは消すことも上書きすることもできない**
# (プッシュすると 403)。つまりブランチをいくらきれいにしてもファイルは読まれ続ける。
#
# 実際このリポジトリでそうなった: ブランチ 5 本をすべて force-push した後も
# refs/pull/1~4/head から問題のコミットとファイルがそのまま参照できた(docs/30 §4.5)。
#
# 通常のクローンは refs/pull を取得しないので普段の検査では見えない。明示的に取得する。
if [ "$MODE" = "remote" ]; then
    REMOTE_URL="${2:-$(git remote get-url origin 2>/dev/null || true)}"
    [ -n "$REMOTE_URL" ] || die "원격 URL 을 찾을 수 없습니다: ops/20 --remote <url>"

    TMP_REMOTE="$(mktemp -d)"
    trap 'rm -rf "$TMP_REMOTE"' EXIT
    log "원격 검사 — refs/pull/* 포함해서 새로 받습니다"
    git clone -q --mirror "$REMOTE_URL" "$TMP_REMOTE/repo.git" \
        || die "클론 실패: $REMOTE_URL"
    n=$(git -C "$TMP_REMOTE/repo.git" for-each-ref --format='%(refname)' refs/pull/ | wc -l | tr -d ' ')
    info "PR 참조 ${n}개를 포함해 검사합니다"
    cd "$TMP_REMOTE/repo.git"
    MODE="history"
fi

if [ "$MODE" = "range" ]; then
    [ -n "$RANGE" ] || die "범위가 필요합니다: ops/20 --range <base>..<head>"
    git rev-list --quiet "$RANGE" >/dev/null 2>&1 || die "범위를 읽을 수 없습니다(얕은 클론이면 fetch-depth: 0): $RANGE"
fi

log "자격증명 검사 (${MODE}${RANGE:+ $RANGE})"

MODE="$MODE" RANGE="$RANGE" python3 - <<'PY'
import os, re, subprocess, collections, sys

MODE = os.environ["MODE"]
RANGE = os.environ.get("RANGE", "")

# ⚠️ 区切りの後ろは `[ \t]*` だ。`\s*` にすると**改行まで食い**、値が空行のとき
#    次の行の内容を値と取り違える。実際に `#  client-secret:` というコメント 1 行が
#    直下の行を値として拾い、漏洩と報告された。
#
# パターンは**誤検知より見逃しをより恐れるように**取る。見逃した秘密 1 つがアカウント乗っ取りにつながる一方、
# 誤検知は人が 1 秒見て流せばよい。ただしまったく無意味な誤検知(${PLACEHOLDER}, secretKeyRef:)は
# 下の IGNORE で除く — ノイズが多いと誰もこのスクリプトを回さない。
PATTERNS = {
    "AWS access key":          (rb'AKIA[0-9A-Z]{16}',                          "🔴 최우선 — 공개 저장소의 AKIA 키는 자동 스크레이퍼가 몇 분 만에 찾아 채굴에 쓴다"),
    "Google OAuth secret":     (rb'GOCSPX-[A-Za-z0-9_\-]{10,}',                "🔴 앱 사칭 가능"),
    "GitHub OAuth client id":  (rb'\bOv23[A-Za-z0-9]{10,}',                    "   id 자체는 비밀이 아니지만, 같은 파일에 secret 이 있었다는 신호"),
    "Slack/Discord webhook":   (rb'https://hooks\.slack\.com/services/\S+|https://discord(app)?\.com/api/webhooks/\S+', "인증 자료다"),
    "Private key block":       (rb'-----BEGIN [A-Z ]*PRIVATE KEY-----',        "🔴 개인키는 절대 커밋 금지"),
    "SMTP/메일 비밀번호":        (rb'(?i)mail\.password\s*[=:][ \t]*(?!\$\{)[^\r\n]{4,}', "🔴 Gmail 앱 비밀번호면 본인 주소로 피싱 발송이 가능하다"),
    # 🐛 値を `[^\r\n]{8,}`(行末まで何でも)で見ていた — 設定ファイルのコメントの説明文("client-secret = アプリの Client Secret …")や
    #    文書の表(docs/33 の LINE 行)まで秘密として捉え、CI の現在ツリー検査がカカオ・LINE ログインのコミット(b96a11e)以降ずっと失敗していた。
    #    実際の client secret は空白のない ASCII トークンだ — JSON の password パターンと同じ規則で値を見る(空白 · 非 ASCII · <> を除く)。
    "OAuth client-secret":     (rb'(?i)client[-_.]secret\s*[=:][ \t]*(?!\$\{)["\']?[^\s"\'<>*\x80-\xff]{8,}', "🔴"),
    "JWT secret":              (rb'(?i)jwt[-_.]?secret\w*\s*[=:][ \t]*(?!\$\{)\S{16,}', "🔴 아무 사용자로든 토큰을 위조할 수 있다"),
    "DB password":             (rb'(?i)(datasource\.password|spring\.datasource\.password)\s*[=:][ \t]*(?!\$\{)[^\r\n]{4,}', "ops/01 로테이션 대상"),
    # 🐛 上のパターンは properties/yml の形しか見ていなかった。Debezium コネクター JSON の `"database.password": "…"` は
    #    キーが引用符で閉じられて `password"` になり引っかからなかった — だから「認証情報 0 件」と出たのに
    #    コミット 740f81a のコネクター 4 個に product のパスワードがそのまま入っていた(docs/30 §6)。引用符付きのキーをすべて見る。
    #    値は **ASCII トークン**だけを見る — 空白・非 ASCII(翻訳文言「パスワード」など)・`<プレースホルダー>`・`****`(マスク
    #    結果)は秘密ではない。これを除かないと i18n ファイルごとに 7 件ずつ赤く出て誰も回さなくなる。
    "JSON 안의 password":       (rb'(?i)"[\w.\-]*password"\s*:\s*"(?!\$\{)[^"\s<>*\x80-\xff]{6,}"', "ops/01 로테이션 대상 — 커넥터·설정 JSON"),
    "PayPal secret":           (rb'(?i)paypal[^\n]{0,40}secret\s*[=:][ \t]*(?!\$\{)\S{8,}', "🔴 결제"),
    "Cloudinary 자격증명":       (rb'(?i)cloudinary[a-z_]*(?:secret|key)\s*[=:][ \t]*(?!\$\{)\S{8,}', "🔴 미디어 업로드/삭제 권한"),
    # ⭐ REACT_APP_* に入った秘密は種類を問わず問題だ。
    #    Create React App はこの接頭辞の付いた値を**バンドルにそのまま埋め込んで**配布する。
    #    つまり git 履歴だけでなく**サイトを開いたすべての訪問者**に露出したということだ。
    #    これは履歴を整理しても戻らない — 破棄するほかない。
    "REACT_APP_* 안의 비밀":     (rb'(?i)REACT_APP_[A-Z_]*(?:SECRET|PASSWORD|PRIVATE)[A-Z_]*\s*=[ \t]*(?!\$\{)\S{8,}', "🔴 번들에 박혀 공개 배포됐다"),
}

# 明らかに秘密ではないもの。値ではなく**構造**を見て除く。
#
# 誤検知を残してはいけない理由: 毎回同じ 3 件が赤く出るスキャナーは誰も回さない。
# そして結局「どうせ誤検知だろう」と本物の漏洩を見過ごすことになる。
#
# `0123456789…` は開発・テスト用のダミーキーだ(ops/12, ops/13, ChatStompIntegrationTest)。
# 実際の秘密がこんな形のはずはなく、これらの値は意図的にリポジトリにあるべきだ —
# テストを決定的に回すには固定されたキーが必要だからだ。
IGNORE = re.compile(rb'(?i)REPLACE_ME|CHANGE_?ME|example\.com|changeit|localhost|'
                    rb'secretKeyRef|secretName|password\.file|your[-_]|xxx+|\.\.\.|'
                    rb'0123456789012345|abcdef0123|local-dev|dry-run|test-?pw|hunter2|'
                    rb'\$\{|\$\(|'
                    # SOPS 暗号文の値(k8s/20-secret.enc.yaml, docs/57 §24) — キー名は平文なので `JWT_SECRET_KEY: ENC[…]` が
                    # パターンに当たる。sops は値全体を暗号化するので(部分的な平文なし)値がこの形なら秘密ではない(2026-11-20 — 暗号文を
                    # コミットした後に CI の現在ツリー検査が失敗した)。平文の混入は ops/62 check · ガード B-118 が別に見る。
                    rb'ENC\[AES256_GCM,data:')

# ops/21 が残す置換の目印。**値全体が目印のときだけ**通す。
#
# ⚠️ 単に `***REMOVED` を IGNORE に入れてはいけない。部分的に置換された値
#    (`password=***REMOVED*** cubv ieio rodd`)まで通して、秘密が半分残っているのに
#    「整理完了」と報告することになる。実際にそう作って検証で捕まえた。
#    だから目印が**行末**にあるときだけ無視する。
REDACTED_ONLY = re.compile(rb'\*\*\*REMOVED[A-Z0-9_-]*\*\*\*\s*$')

SELF = b"SECRET-SCANNER-SELF-EXCLUDE"

def scan(data):
    # スキャナー・整理スクリプト自身は飛ばす。パターン定義がそのままパターンに引っかかるので、
    # そうしないとこのツールは**永遠に自分自身を漏洩と報告**する。
    if SELF in data:
        return []
    found = []
    for name, (rx, note) in PATTERNS.items():
        for m in re.finditer(rx, data):
            frag = m.group(0)
            if IGNORE.search(frag) or REDACTED_ONLY.search(frag):
                continue
            found.append(name)
            break
    return found

hits = collections.defaultdict(set)      # 種類 -> {blob}
blob_paths = {}

if MODE == "head":
    files = subprocess.run(['git','ls-files'], capture_output=True, text=True).stdout.split('\n')
    for f in files:
        if not f: continue
        try:
            data = open(f,'rb').read()
        except OSError:
            continue
        for name in scan(data):
            hits[name].add(f)
            blob_paths[f] = f
elif MODE == "range":
    # 範囲のコミットが指すオブジェクトのうち blob だけ — パスも一緒に来る("sha path")。
    listed = subprocess.run(['git','rev-list','--objects', RANGE], capture_output=True, text=True).stdout
    candidates = {}
    for line in listed.splitlines():
        parts = line.split(' ', 1)
        if len(parts) == 2:
            candidates.setdefault(parts[0], parts[1])
    kinds = subprocess.run(['git','cat-file','--batch-check=%(objecttype) %(objectname)'],
                           input='\n'.join(candidates), capture_output=True, text=True).stdout
    blobs = [l.split()[1] for l in kinds.splitlines() if l.startswith('blob ')]
    print(f"  blob {len(blobs)}개 검사 중...", file=sys.stderr)
    for sha in blobs:
        p = subprocess.run(['git','cat-file','-p',sha], capture_output=True)
        if b'\0' in p.stdout[:8000]:
            continue
        for name in scan(p.stdout):
            hits[name].add(sha)
            blob_paths[sha] = candidates[sha]
else:
    # すべての blob を一度ずつだけ読む。コミットごとに走査すると同じ blob を何百回も読むことになる。
    shas = subprocess.run(
        ['git','cat-file','--batch-all-objects','--batch-check=%(objecttype) %(objectname)'],
        capture_output=True, text=True).stdout
    blobs = [l.split()[1] for l in shas.splitlines() if l.startswith('blob ')]
    print(f"  blob {len(blobs)}개 검사 중...", file=sys.stderr)

    for sha in blobs:
        p = subprocess.run(['git','cat-file','-p',sha], capture_output=True)
        # バイナリは飛ばす。ソースでないところの偶然の一致には意味がない。
        if b'\0' in p.stdout[:8000]:
            continue
        for name in scan(p.stdout):
            hits[name].add(sha)

    if hits:
        allsha = {s for v in hits.values() for s in v}
        out = subprocess.run(['git','rev-list','--objects','--all'],
                             capture_output=True, text=True).stdout
        for line in out.splitlines():
            parts = line.split(' ', 1)
            if len(parts) == 2 and parts[0] in allsha:
                blob_paths.setdefault(parts[0], parts[1])

if not hits:
    print("\n  \033[0;32m✓ 자격증명이 발견되지 않았습니다\033[0m")
    sys.exit(0)

print()
for name, (rx, note) in PATTERNS.items():
    where = hits.get(name)
    if not where:
        continue
    print(f"  \033[0;31m🔴 {name}\033[0m  — {len(where)}곳")
    if note.strip():
        print(f"       {note}")
    paths = sorted({blob_paths.get(w, w) for w in where})
    for p in paths[:6]:
        print(f"       {p}")
    if len(paths) > 6:
        print(f"       … 외 {len(paths)-6}개 경로")
    print()

print("\033[1;33m  다음 할 일 — 순서가 중요합니다\033[0m")
print("    1) 자격증명을 폐기·재발급한다   ← 진짜 해결책 (docs/30 §3)")
print("    2) ops/21-purge-history-secrets.sh 로 이력을 정리한다  ← 뒷정리")
print()
print("  이력을 지워도 이미 유출된 값은 유효합니다. 1 을 건너뛰면 아무것도 해결되지 않습니다.")
sys.exit(2)
PY
