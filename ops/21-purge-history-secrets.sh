#!/usr/bin/env bash
#
# git 履歴から認証情報の値を消す(git-filter-repo)。
#
# ══════════════════════════════════════════════════════════════════════════
#  ⚠️ 先に読むこと — このスクリプトは漏洩を **解決しない**
# ══════════════════════════════════════════════════════════════════════════
#
# 履歴を書き直しても、すでに漏れた値は **依然として有効である。** しかも消えもしない:
#
#   · GitHub は force-push 後も古いコミットオブジェクトを **SHA でアクセスできる状態で残す。**
#     つまり問題の URL はこのスクリプトを回してプッシュした後もそのまま開く。
#     実際に消すには GitHub Support に GC を依頼しなければならない(docs/30 §4)。
#   · フォークがあれば、そのオブジェクトはフォークネットワークに **永久に** 残る。GitHub はフォークを整理しない。
#   · すでにクローンした人、ミラー、キャッシュ、自動スクレイパーはみなコピーを持っている。
#     公開リポジトリの AKIA キーは通常プッシュ後 **数分以内に** 収集される。
#
# だから順序は必ずこうである:
#
#   1) 認証情報を **破棄・再発行** する          ← 本当の解決策(docs/30 §3)
#   2) このスクリプトで履歴を整理する            ← 後始末
#   3) GitHub Support に GC を依頼する          ← 古い SHA を実際に閉じる
#
# 1 を飛ばして 2 だけやると「片付けた感じ」が得られるだけで、リスクはそのままである。
#
# ══════════════════════════════════════════════════════════════════════════
#
# このスクリプトがすること:
#   · 値ではなく **パターン** で置換する — 秘密が新しいファイルとしてディスクに落ちない
#   · ファイルを消さない。値だけを ***REMOVED-*** に替える(履歴の構造はそのまま)
#   · 新しいクローンでだけ動く(filter-repo の要件であり、作業リポジトリを守る仕掛け)
#   · **プッシュしない。** force-push は元に戻せないので人が自分で行う
#
# 使い方:
#   ops/21-purge-history-secrets.sh --workdir /tmp/purge
#   ops/21-purge-history-secrets.sh --workdir /tmp/purge --dry-run
#
set -euo pipefail
# SECRET-SCANNER-SELF-EXCLUDE — このファイルは認証情報の **パターン** を含むので自分自身に引っかかる。
# パスではなく目印で除外する理由: 名前が変わっても、履歴の古い版を
# 検査するときもそのまま動かなければならないからである。


# ⚠️ cd する前に確定する。下で作業ディレクトリに移動するので、後で計算すると
#    相対パスが壊れて再検査の段階が丸ごと飛ばされる(実際に一度そうなった)。
OPS_DIR="$(cd "$(dirname "$0")" && pwd)"

WORKDIR=""
DRY_RUN=0
REPO_URL="${REPO_URL:-https://github.com/ruke79/ecommerce-msa.git}"

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ── HEAD の整合性検査 ────────────────────────────────────────────────────
#
# ⭐ この検査がこのスクリプトでいちばん重要かもしれない。
#
# 前提: **現在の HEAD はすでにきれいである**(だからこのツールを回す)。それなら整理後も
# HEAD のファイル内容は **一文字も変わってはならない。** 変わったなら規則が取りすぎたのであり、
# そのままプッシュすると **現在のコードが壊れたまま配備される。**
#
# 実際にこれで捕まえた: `jwtSecret: ${JWT_SECRET_KEY}` が 17 文字で JWT 規則(16 文字以上)に引っかかり
# `jwtSecret: ***REMOVED***` に変わった。認証情報スキャナーは `${...}` を無視するようになっていて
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
        --dry-run) DRY_RUN=1; shift ;;
        -h|--help) sed -n '2,45p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "알 수 없는 옵션: $1" ;;
    esac
done

[ -n "$WORKDIR" ] || die "--workdir 이 필요합니다 (신선한 클론을 둘 빈 디렉터리)"

# ---------------------------------------------------------------- 事前確認

command -v git >/dev/null || die "git 이 필요합니다"

if ! git filter-repo --version >/dev/null 2>&1; then
    die "git-filter-repo 가 필요합니다.

    설치:
      pip install git-filter-repo
      # 또는
      brew install git-filter-repo

    BFG 도 같은 일을 하지만 filter-repo 를 권합니다 — BFG 는 기본적으로 HEAD 커밋을
    건드리지 않아 '현재 파일에 남아 있으면 안 지워지는' 함정이 있습니다."
fi

# ---------------------------------------------------------------- 破棄の確認

cat <<'EOF'

  ────────────────────────────────────────────────────────────────────────
   자격증명을 이미 폐기·재발급했습니까?
  ────────────────────────────────────────────────────────────────────────

   docs/30 §3 체크리스트:
     [ ] AWS 액세스 키          IAM → 비활성화 후 삭제 (청구서 먼저 확인)
     [ ] Gmail 앱 비밀번호       Google 계정 → 앱 비밀번호 → 취소
     [ ] Google OAuth 시크릿    Cloud Console → 사용자 인증 정보 → 재설정
     [ ] GitHub OAuth 시크릿    Developer settings → OAuth Apps → 재생성
     [ ] PayPal 시크릿          Developer Dashboard → 앱 → 재생성
     [ ] JWT 서명 키            새 키 발급 후 배포 (기존 토큰 전부 무효)
     [ ] DB 비밀번호            ops/01-rotate-db-password.sh

   아직이라면 지금 중단하고 위를 먼저 하세요. 이력을 지우는 것은
   **유출된 값을 무효화하지 않습니다.**

EOF

if [ "$DRY_RUN" = "0" ]; then
    printf "  전부 폐기했으면 'ROTATED' 를 입력하세요: "
    read -r answer
    [ "$answer" = "ROTATED" ] || die "중단했습니다. 폐기를 먼저 하세요."
fi

# ---------------------------------------------------------------- 新しいクローン

log "1/4  신선한 클론"

# filter-repo は新しいクローンを要求する。作業中のリポジトリで回すと元に戻せない
# 状態に壊れうるし、reflog・stash のようなものが残っていると結果も信頼できない。
[ -e "$WORKDIR" ] && die "$WORKDIR 이 이미 존재합니다. 빈 경로를 지정하세요."

git clone --no-local --mirror "$REPO_URL" "$WORKDIR/repo.git" \
    || die "클론 실패: $REPO_URL"
info "미러 클론 완료 (모든 브랜치·태그 포함)"

cd "$WORKDIR/repo.git"
info "브랜치 $(git branch -a 2>/dev/null | wc -l | tr -d ' ')개 / 커밋 $(git rev-list --count --all)개"

# ---------------------------------------------------------------- 置換規則

log "2/4  치환 규칙 작성"

# ⭐ 値ではなく **パターン** を使う。
#
# 漏れた値をファイルに書き込む方式(よくある方法だ)では、そのファイル自体がすべての秘密を集めた
# 一覧になる。誤ってコミットされたりバックアップに載ったりすると、整理しようとしてかえって一か所に集めて漏らすことになる。
# パターン置換はそういうファイルを作らない。
#
# GitHub OAuth の **client id** も消す。厳密には client id は秘密ではないが、
# (a) どのみち secret を再発行すればそのアプリは作り直すか更新することになり、
# (b) 残しておくと整理を終えた後もスキャナーが赤いままで **本当の漏洩と区別がつかない。**
#     常に赤い警告は誰も見ない警告になる。
#
# ⚠️ 値は **行末まで** 食う([^\r\n]+)。最初は [^\s#]+ で書いて、実際の検証で捕まった:
#    Google のアプリパスワードは `abcd efgh ijkl mnop` のように **空白で区切られた四つの塊** で発行される。
#    最初の空白で止まるパターンは最初の塊だけを隠し、残りをそのまま残す —
#    "***REMOVED*** cubv ieio rodd" が履歴に残り、再検査はそれを通した。
#    部分的な置換は置換しないより悪い。消したと錯覚させるからである。
#
# 代償: YAML の行末コメント(`password: x  # 説明`)まで一緒に消える。すでに過ぎた履歴なので
#       受け入れられる損失であり、逆方向のミスよりはるかにましだ。
#
# 形式: regex:<パターン>==><置換>   (後方参照 \1 が使える)
RULES="$WORKDIR/replacements.txt"
cat > "$RULES" <<'RULES_EOF'
regex:AKIA[0-9A-Z]{16}==>***REMOVED-AWS-ACCESS-KEY***
regex:GOCSPX-[A-Za-z0-9_\-]{10,}==>***REMOVED-GOOGLE-OAUTH-SECRET***
regex:Ov23[A-Za-z0-9]{10,}==>***REMOVED-GITHUB-OAUTH-CLIENT-ID***
regex:(?i)(mail\.password\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(client[-_.]secret\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(jwt[-_.]?secret\w*\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]{15,}==>\1***REMOVED***
regex:(?i)((?:spring\.)?datasource\.password\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(REACT_APP_PAYPAL[A-Z_]*[ \t]*=[ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(paypal[_a-z]*(?:secret|client[-_]secret)\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(cloudinary[a-z_]*(?:secret|key)\s*[=:][ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
regex:(?i)(REACT_APP_[A-Z_]*(?:SECRET|PASSWORD|PRIVATE)[A-Z_]*[ \t]*=[ \t]*)(?!\$\{|REPLACE_ME|\*\*\*)[^\s\r\n][^\r\n]*==>\1***REMOVED***
RULES_EOF
chmod 600 "$RULES"
info "규칙 $(grep -c . "$RULES")개 ($RULES)"

warn "규칙에 걸리지 않는 비밀이 있을 수 있습니다. 실행 후 ops/20 으로 반드시 재검사하세요."

if [ "$DRY_RUN" = "1" ]; then
    log "--dry-run — 여기서 멈춥니다"
    echo
    echo "  실제로 돌리려면 --dry-run 을 빼고 다시 실행하세요."
    echo "  클론과 규칙 파일은 $WORKDIR 에 남아 있습니다."
    exit 0
fi

# ---------------------------------------------------------------- 書き換え

log "3/4  이력 재작성"

warn "모든 커밋 SHA 가 바뀝니다. 열려 있는 PR·태그·다른 사람의 클론이 전부 어긋납니다."

git filter-repo --replace-text "$RULES" --force \
    || die "filter-repo 실패"

info "재작성 완료"

# 規則ファイルは秘密そのものを含まないが(パターンなので)、残しておく理由もない。
rm -f "$RULES"

# ---------------------------------------------------------------- 確認

log "4/4  재검사"

# 書き換えたクローンを元のスキャナーでもう一度なめる。「回したから大丈夫だろう」は検証ではない。
SCAN="$OPS_DIR/20-scan-history-secrets.sh"
if [ -x "$SCAN" ]; then
    # ミラークローンの中で回す — ops/20 は現在のリポジトリを検査するので、書き換えの結果を見る。
    # (作業ツリーのない bare リポジトリなので --head は使えず、履歴モードが正しい。)
    if ( cd "$WORKDIR/repo.git" && "$SCAN" >/dev/null 2>&1 ); then
        info "재검사 통과 — 남은 자격증명 없음"
    else
        warn "재검사에서 아직 발견됨. 아래 목록을 보고 규칙을 보강한 뒤 다시 실행하세요:"
        ( cd "$WORKDIR/repo.git" && "$SCAN" ) || true
    fi
else
    warn "ops/20 을 찾지 못해 재검사를 건너뜁니다 — 반드시 직접 재검사하세요"
fi

# ---------------------------------------------------------------- 仕上げ

cat <<EOF

  ────────────────────────────────────────────────────────────────────────
   다음 단계 — 여기서부터는 되돌릴 수 없습니다
  ────────────────────────────────────────────────────────────────────────

   1. 결과를 직접 확인하세요:

        cd $WORKDIR/repo.git
        git log --oneline | head
        git show <옛-문제-커밋의-새-SHA>:backend/src/main/resources/application.properties

   2. force-push (⚠️ 되돌릴 수 없음):

        cd $WORKDIR/repo.git
        git remote add origin $REPO_URL
        git push --force --all origin
        git push --force --tags origin

   3. 협업자·자신의 모든 클론을 버리고 다시 클론하세요.
      옛 클론에서 push 하면 지운 커밋이 **되살아납니다.**

   4. GitHub Support 에 GC 를 요청하세요 — 이게 없으면 옛 SHA 로 계속 읽힙니다:

        https://support.github.com/contact
        "Please run garbage collection on ruke79/ecommerce-msa to purge
         unreachable objects containing leaked credentials."

   5. ops/20-scan-history-secrets.sh 를 새 클론에서 다시 돌려 확인하세요.

   ⚠️ force-push 전에 GitHub 설정에서 기본 브랜치를 확인하세요.

EOF
