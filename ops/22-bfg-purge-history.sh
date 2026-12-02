#!/usr/bin/env bash
#
# BFG Repo-Cleaner で git 履歴から秘密の入ったファイルを**削除**し、残った値を置換する。
#
# SECRET-SCANNER-SELF-EXCLUDE — このファイルは資格情報のパターンを含んでいるので自分自身に引っかかる。
#
# ══════════════════════════════════════════════════════════════════════════
#  ⚠️ このスクリプトも流出を**解決しない** — docs/30 §2
# ══════════════════════════════════════════════════════════════════════════
#
#   · 値は AWS·Google·PayPal で依然として有効だ。**失効・再発行が唯一の解決策だ。**
#   · GitHub は force-push 後も古いオブジェクトを SHA でアクセス可能なまま残す → Support に GC 依頼が必要
#   · すでにスクレイパーが収集したと前提しなければならない (Google が検知してメールを送ってきたならもう遅い)
#
# ══════════════════════════════════════════════════════════════════════════
#
# ops/21 (git-filter-repo) と何が違うか:
#
#   ops/21  値だけを ***REMOVED*** に置換する。ファイルは残る — 履歴が読める状態のまま保たれる。
#   ops/22  **ファイルを丸ごと削除**する(BFG --delete-files) + 残った値は置換する。
#
# どちらでも結果は「秘密が見えない」で同じだ。ファイルを消す方がより確実だが、その時点の
# 設定が何だったかも一緒に消える。死んだ設定ファイルなので、ここではその損失を受け入れる。
#
# ══════════════════════════════════════════════════════════════════════════
#  ⚠️ BFG の罠二つ — 知らずに使うと消えない
# ══════════════════════════════════════════════════════════════════════════
#
# 1) **BFG はファイル名で照合する。パスではない。**
#    `--delete-files application.properties` はリポジトリのどこにあってもその名前のファイルを全部
#    消す。このリポジトリの履歴にはその名前が8つのパスにある(下で確認させる)。
#    「backend/ のものだけ消す」は BFG では不可能だ — それが必要なら ops/21 を使う。
#
# 2) **BFG は HEAD コミットに触れない。**
#    現在のコミットに残っているファイルは保護されて消されない。つまり<b>作業ツリーを先に整理した後でのみ</b>
#    正しく動作する。このリポジトリはすでに整理済みで(HEAD に application.properties 0個)問題ない。
#    この順序を知らずに使うと「回したのにそのままだ」となる。
#
# 使い方:
#   ops/22-bfg-purge-history.sh --workdir /tmp/bfg
#   ops/22-bfg-purge-history.sh --workdir /tmp/bfg --dry-run
#
set -euo pipefail

OPS_DIR="$(cd "$(dirname "$0")" && pwd)"

WORKDIR=""
DRY_RUN=0
REPO_URL="${REPO_URL:-https://github.com/ruke79/ecommerce-msa.git}"
BFG_JAR="${BFG_JAR:-}"
BFG_VERSION="1.14.0"

# 削除するファイル名。**パスではなく名前**だ(§BFG の罠 1)。
DELETE_FILES="${DELETE_FILES:-application.properties}"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ── HEAD 完全性検査 ─────────────────────────────────────────────────────
#
# ⭐ この検査がこのスクリプトで最も重要かもしれない。
#
# 前提: **現在の HEAD はすでにきれいだ**(だからこのツールを回すのだ)。それなら整理後も
# HEAD のファイル内容は**一文字も変わってはならない。** 変わったならルールが拾いすぎたのであり、
# そのままプッシュすると**現在のコードが壊れたまま配備される。**
#
# 実際にこれで捕まえた: `jwtSecret: ${JWT_SECRET_KEY}` が17文字なので JWT ルール(16文字以上)に引っかかり
# `jwtSecret: ***REMOVED***` に変わった。資格情報スキャナーは `${...}` を無視するようになっていて
# **「再検査通過」と報告した。** プッシュしていたら全サービスが起動不能になっていただろう。
head_integrity_check() {
    local rewritten="$1"
    local original="$2"
    local changed=0

    while IFS= read -r f; do
        [ -z "$f" ] && continue
        local a b
        a=$(git -C "$original"  show "HEAD:$f" 2>/dev/null | git hash-object --stdin 2>/dev/null || echo x)
        b=$(git -C "$rewritten" show "HEAD:$f" 2>/dev/null | git hash-object --stdin 2>/dev/null || echo y)
        if [ "$a" != "$b" ]; then
            [ "$changed" = "0" ] && printf '\n  \033[0;31m🔴 현재 HEAD 의 파일이 바뀌었습니다 — 규칙이 과합니다\033[0m\n'
            printf '       %s\n' "$f"
            changed=$((changed + 1))
        fi
    done < <(git -C "$rewritten" ls-tree -r --name-only HEAD 2>/dev/null)

    if [ "$changed" != "0" ]; then
        return 1
    fi
    return 0
}

while [ $# -gt 0 ]; do
    case "$1" in
        --workdir) WORKDIR="$2"; shift 2 ;;
        --repo)    REPO_URL="$2"; shift 2 ;;
        --files)   DELETE_FILES="$2"; shift 2 ;;
        --dry-run) DRY_RUN=1; shift ;;
        -h|--help) sed -n '2,50p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "알 수 없는 옵션: $1" ;;
    esac
done

[ -n "$WORKDIR" ] || die "--workdir 이 필요합니다 (신선한 클론을 둘 빈 디렉터리)"

command -v git >/dev/null || die "git 이 필요합니다"
command -v java >/dev/null || die "java 가 필요합니다 (BFG 는 JVM 도구입니다)"

# ---------------------------------------------------------------- BFG の確保

if [ -z "$BFG_JAR" ]; then
    BFG_JAR="$WORKDIR/bfg-${BFG_VERSION}.jar"
fi

if [ ! -f "$BFG_JAR" ]; then
    log "BFG ${BFG_VERSION} 내려받기"
    mkdir -p "$(dirname "$BFG_JAR")"
    curl -fsSL -o "$BFG_JAR" \
        "https://repo1.maven.org/maven2/com/madgag/bfg/${BFG_VERSION}/bfg-${BFG_VERSION}.jar" \
        || die "BFG 내려받기 실패. 직접 받아 BFG_JAR=<경로> 로 지정하세요:
    https://rtyley.github.io/bfg-repo-cleaner/"
    info "$BFG_JAR"
fi
java -jar "$BFG_JAR" --version >/dev/null 2>&1 || die "BFG jar 를 실행할 수 없습니다: $BFG_JAR"

# ---------------------------------------------------------------- 失効の確認

cat <<'EOF'

  ────────────────────────────────────────────────────────────────────────
   자격증명을 이미 폐기·재발급했습니까?
  ────────────────────────────────────────────────────────────────────────

   docs/30 §3:
     [ ] AWS 액세스 키          IAM → 비활성화 후 삭제 (청구서·CloudTrail 먼저)
     [ ] Gmail 앱 비밀번호       Google 계정 → 앱 비밀번호 → 취소
     [ ] Google OAuth 시크릿    Cloud Console → 사용자 인증 정보 → 재설정
     [ ] GitHub OAuth 시크릿    Developer settings → OAuth Apps → 재생성
     [ ] PayPal 시크릿          Developer Dashboard → 앱 → 재생성
     [ ] JWT 서명 키            새 키 발급 후 배포
     [ ] DB 비밀번호            ops/01-rotate-db-password.sh

   이력에서 파일을 지워도 위 값들은 무효화되지 않습니다.

EOF

if [ "$DRY_RUN" = "0" ]; then
    printf "  전부 폐기했으면 'ROTATED' 를 입력하세요: "
    read -r answer
    [ "$answer" = "ROTATED" ] || die "중단했습니다. 폐기를 먼저 하세요."
fi

# ---------------------------------------------------------------- 1. ミラークローン

log "1/5  신선한 미러 클론"

[ -e "$WORKDIR/repo.git" ] && die "$WORKDIR/repo.git 이 이미 존재합니다. 빈 경로를 지정하세요."
mkdir -p "$WORKDIR"

git clone --no-local --mirror "$REPO_URL" "$WORKDIR/repo.git" || die "클론 실패: $REPO_URL"
info "커밋 $(git -C "$WORKDIR/repo.git" rev-list --count --all)개"

# 書き換え前の状態をもう一つ取っておく。5段階の HEAD 完全性検査がこれと照合する —
# 比較の基準がなければ「現在のコードがそのままか」を確認する方法がない。
git clone --no-local --mirror "$WORKDIR/repo.git" "$WORKDIR/original.git" >/dev/null 2>&1 \
    || die "비교용 클론 실패"

# ---------------------------------------------------------------- 2. 影響範囲

log "2/5  삭제 대상 확인 (BFG 는 이름으로 매칭한다)"

for name in $DELETE_FILES; do
    echo "  '$name' 이 이력에서 존재한 경로:"
    git -C "$WORKDIR/repo.git" log --all --pretty=format: --name-only 2>/dev/null \
        | grep -E "(^|/)${name}$" | sort -u | sed 's/^/      /'
done

echo
echo "  현재 HEAD 에 남아 있는 것 (BFG 가 보호해 지우지 못하는 것):"
STILL_IN_HEAD=0
for name in $DELETE_FILES; do
    found=$(git -C "$WORKDIR/repo.git" ls-tree -r --name-only HEAD 2>/dev/null \
            | grep -E "(^|/)${name}$" || true)
    if [ -n "$found" ]; then
        echo "$found" | sed 's/^/      🔴 /'
        STILL_IN_HEAD=1
    fi
done
[ "$STILL_IN_HEAD" = "0" ] && info "없음 — BFG 가 이력 전체에서 지울 수 있습니다"

if [ "$STILL_IN_HEAD" = "1" ]; then
    die "위 파일들이 현재 커밋에 남아 있습니다.
    BFG 는 HEAD 를 보호하므로 **이 상태로는 지워지지 않습니다.**
    먼저 그 파일들을 지우고 커밋·푸시한 뒤 다시 실행하세요."
fi

if [ "$DRY_RUN" = "1" ]; then
    log "--dry-run — 여기서 멈춥니다"
    echo "  클론은 $WORKDIR/repo.git 에 남아 있습니다."
    exit 0
fi

# ---------------------------------------------------------------- 3. ファイル削除

log "3/5  BFG — 파일 삭제"

for name in $DELETE_FILES; do
    java -jar "$BFG_JAR" --delete-files "$name" --no-blob-protection "$WORKDIR/repo.git" \
        || die "BFG --delete-files 실패: $name"
    info "삭제: $name"
done

# --no-blob-protection を使う理由: 上で HEAD に対象ファイルがないことをすでに確認した。
# 保護機能を有効にしておくと BFG が毎回「protected commit」警告を出して一部を飛ばすことがあり、
# 何が飛ばされたかは静かに過ぎる方なので「消したと思ったのに残っている」状態になる。

# ---------------------------------------------------------------- 4. 残った値の置換

log "4/5  BFG — 남은 값 치환"

# ファイル削除だけでは足りない。AWS キーは *.yml に、PayPal は .env にある —
# application.properties を消してもそれらはそのまま残る。
#
# 値ではなく**パターン**で置換する(ops/21 と同じ理由: 流出値をファイルに集めて書くと
# そのファイルがすべての秘密を一か所に収めた一覧になる)。
RULES="$WORKDIR/replacements.txt"
cat > "$RULES" <<'RULES_EOF'
regex:AKIA[0-9A-Z]{16}==>***REMOVED-AWS-ACCESS-KEY***
regex:GOCSPX-[A-Za-z0-9_\-]{10,}==>***REMOVED-GOOGLE-OAUTH-SECRET***
regex:Ov23[A-Za-z0-9]{10,}==>***REMOVED-GITHUB-OAUTH-CLIENT-ID***
regex:(?i)(mail\.password\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(client[-_.]secret\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(jwt[-_.]?secret\w*\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]{15,}==>$1***REMOVED***
regex:(?i)((?:spring\.)?datasource\.password\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(REACT_APP_PAYPAL[A-Z_]*[ \t]*=[ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(paypal[_a-z]*(?:secret|client[-_]secret)\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(cloudinary[a-z_]*(?:secret|key)\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
regex:(?i)(REACT_APP_[A-Z_]*(?:SECRET|PASSWORD|PRIVATE)[A-Z_]*[ \t]*=[ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>$1***REMOVED***
RULES_EOF
chmod 600 "$RULES"

# ⚠️ 後方参照が filter-repo と違う。BFG は Scala/Java の正規表現なので **$1** を使う。
#    filter-repo(Python)は \1 だ。ここに \1 を使うと置換文にリテラルの "\1" が埋め込まれ、
#    秘密は消えるが結果が壊れる — だから5段階の再検査が必ず必要だ。
# ⚠️ ここでは --no-blob-protection を**使わない。**
#
# BFG の既定の動作は「現在の HEAD にある blob には触れない」で、それがまさに我々の
# 望むものだ — HEAD はすでにきれいなので、整理の過程で**変わってはならない。**
#
# 最初この保護を切っていて、まさにその事故を起こした: `jwtSecret: ${JWT_SECRET_KEY}` が17文字なので
# JWT ルール(16文字以上)に引っかかり `jwtSecret:***REMOVED***` になった。資格情報スキャナーは ${...} を
# 無視するようになっていて「再検査通過」と報告し、そのままプッシュしていたら全サービスが起動不能に
# なっていただろう。保護を有効にすれば履歴の古い blob だけが置換され、現在のファイルはそのまま残る。
#
# BFG が「protected commit にまだ秘密がある」と警告することがあるが、我々の場合は誤検知だ
# (HEAD の値は ${...} プレースホルダーだ)。5段階の HEAD 完全性検査がそれを確定してくれる。
java -jar "$BFG_JAR" --replace-text "$RULES" "$WORKDIR/repo.git" \
    || die "BFG --replace-text 실패"
rm -f "$RULES"
info "치환 완료"

# ---------------------------------------------------------------- 5. 整理 + 再検査

log "5/5  참조 정리 + 재검사"

# BFG はオブジェクトを残しておく。reflog を期限切れにして GC して初めて実際に消える。
git -C "$WORKDIR/repo.git" reflog expire --expire=now --all
git -C "$WORKDIR/repo.git" gc --prune=now --aggressive >/dev/null 2>&1
info "GC 완료"

# ① HEAD がそのままか — 過剰な置換を捕まえる(上の関数のコメント参照)。
if head_integrity_check "$WORKDIR/repo.git" "$WORKDIR/original.git"; then
    info "HEAD 무결성 통과 — 현재 코드는 변경되지 않았습니다"
else
    die "정리 규칙이 현재 코드까지 바꿨습니다. 이 상태로 푸시하면 서비스가 망가집니다.
    규칙을 좁힌 뒤(예: \${...} 참조 제외) 다시 실행하세요."
fi

# ② 資格情報が残っているか
SCAN="$OPS_DIR/20-scan-history-secrets.sh"
if [ -x "$SCAN" ]; then
    if ( cd "$WORKDIR/repo.git" && "$SCAN" >/dev/null 2>&1 ); then
        info "재검사 통과 — 남은 자격증명 없음"
    else
        warn "재검사에서 아직 발견됨:"
        ( cd "$WORKDIR/repo.git" && "$SCAN" ) || true
        warn "규칙을 보강한 뒤 다시 실행하세요. 이 상태로 푸시하지 마세요."
    fi
else
    warn "ops/20 을 찾지 못해 재검사를 건너뜁니다 — 반드시 직접 재검사하세요"
fi

cat <<EOF

  ────────────────────────────────────────────────────────────────────────
   다음 단계 — 여기서부터는 되돌릴 수 없습니다
  ────────────────────────────────────────────────────────────────────────

   1. 결과 확인:

        cd $WORKDIR/repo.git
        git log --all --pretty=format: --name-only | grep application.properties | sort -u
        # 아무것도 안 나와야 합니다

   2. force-push (⚠️ 모든 커밋 SHA 가 바뀝니다):

        cd $WORKDIR/repo.git
        git push --force --all origin
        git push --force --tags origin

      ※ --mirror 클론이므로 origin 이 이미 설정돼 있습니다.
        \`git push --mirror\` 는 원격의 다른 참조까지 지우므로 쓰지 마세요.

   3. 기존 클론을 전부 버리고 다시 클론하세요.
      옛 클론에서 push 하면 지운 커밋이 **되살아납니다.**

   4. GitHub Support 에 GC 요청 — 이게 없으면 옛 SHA 로 계속 읽힙니다:

        https://support.github.com/contact
        "Please run garbage collection on ruke79/ecommerce-msa to purge
         unreachable objects containing leaked credentials."

   5. Settings → Code security → **Push protection** 을 켜세요.

EOF
