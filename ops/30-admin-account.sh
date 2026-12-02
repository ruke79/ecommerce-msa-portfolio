#!/usr/bin/env bash
# 運用アクション ㉚ — 管理者アカウントのブートストラップ (最初の管理者・パスワード再設定・有効化)
#
# ── なぜスクリプトか ───────────────────────────────────────────────────
#
# 「管理者を作るには管理者が必要だ」という循環がある。`AdminController` はクラス全体が
# {@code @PreAuthorize("hasRole('ROLE_ADMIN')")} なので、管理者が 0 人だと API では管理者を
# 作れない。登録フォームで role を受け取っていた経路は**セキュリティ修正でふさがれた** — 以前はリクエスト
# 本文に "admin" の一行があれば管理者になれた(UserServiceImpl のコメント参照)。
#
# 実務でもこの循環は UI ではなく**デプロイ経路**で断ち切る: Grafana の
# GF_SECURITY_ADMIN_PASSWORD、Keycloak の KEYCLOAK_ADMIN、Django の createsuperuser。
# 公開 URL に「管理者登録画面」を置かないのが要点だ — どんな招待コードで隠しても
# いずれ漏れ、その画面自体が恒久的な攻撃面になる。
#
# このスクリプトはそのうち CLI 系だ。二人目の管理者からはこれを使わず、既存の管理者が
# 画面で昇格させるべきだ(監査記録が残る経路がそちらだ)。
#
# ── パスワードをどう扱うか ─────────────────────────────────────────────
#
#   · 引数で受け取らない。argv は `ps` で他のユーザーに見え、シェル履歴にも残る。
#   · 画面に表示しない(read -s)。
#   · ハッシュは**アプリが使うのと同じ BCrypt** で作る(spring-security-crypto、
#     BCryptPasswordEncoder の既定値 = strength 10)。他のツールで作ったハッシュを入れると
#     ログインだけが静かに失敗し、原因が画面に現れない。
#   · 平文はどこにも記録しない — ログ・ファイル・一時ファイルすべて。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/30-admin-account.sh status                    # アカウント・ロール・有効化状態 (既定)
#   ./ops/30-admin-account.sh promote  <メール>          # ROLE_ADMIN へ昇格 + 有効化
#   ./ops/30-admin-account.sh password <メール>          # パスワード再設定(対話入力)
#   ./ops/30-admin-account.sh enable   <メール>          # 有効化・ロック解除のみ
#
#   PG_NS=postgres PG_DEPLOY=postgres PG_USER=product PG_DB=userdb   # 既定値
#
# ⚠️ 昇格・再設定のあとは必ず**ログアウト → 再ログイン**すること。すでに発行された JWT には古いロールが
#    埋め込まれていて、画面は開くのに保存するときだけ 403 になる(AdminWriteInterceptor が
#    User-Role ヘッダで判定する)。症状が原因を隠す典型的な例だ。
set -uo pipefail

ACTION="${1:-status}"
EMAIL="${2:-}"

PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-userdb}"

ok()   { echo "  ✅ $1"; }
info() { echo "  ℹ️  $1"; }
warn() { echo "  ⚠️  $1" >&2; }
die()  { echo "ERROR: $1" >&2; exit 1; }

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"
command -v java    >/dev/null || die "java 가 필요합니다 (해시 생성에 씁니다)"

# psql を Pod の中で回す。SQL は stdin で、値は -v で渡す。
#
# 値を SQL 文字列に連結しない理由: メールに単一引用符が入ると文が壊れ、
# 最悪の場合インジェクションになる。psql の :'name' は値を正しく引用してくれる。
psql_in() {
    local extra=()
    [ -n "${EMAIL:-}" ] && extra+=(-v "email=$EMAIL")
    [ -n "${HASH:-}"  ] && extra+=(-v "hash=$HASH")
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- \
        psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 "${extra[@]}" "$@"
}

require_email() {
    [ -n "$EMAIL" ] || die "이메일을 지정하세요:  $0 $ACTION <이메일>"
}

# ---------------------------------------------------------------- 状態

status() {
    echo "════ 계정 상태 ($PG_NS/$PG_DEPLOY → $PG_DB) ════"
    # ⚠️ トークンテーブル名の誤字(verfication)はエンティティ・マイグレーションに一緒に埋め込まれていて
    #    実際の名前がそうなっている。直すには両方を一緒に移す必要がある。
    psql_in <<'SQL'
SELECT u.user_id,
       u.email,
       u.enabled,
       u.account_non_locked AS 잠금해제,
       -- 2FA 가 켜져 있으면 로그인이 1단계에서 멈추고 코드를 요구한다. SMS·메일이 닿지
       -- 않는 환경에서는 그 지점에서 영영 막히는데, 화면에는 "로그인 실패"로만 보인다.
       u.is_two_factor_enabled AS 이중인증,
       COALESCE(r.role_name, '(없음)') AS 역할,
       (SELECT count(*) FROM users.verfication_token t WHERE t.user_id = u.user_id) AS 미인증토큰
  FROM users.users u
  LEFT JOIN users.roles r ON r.role_id = u.role_id
 ORDER BY u.user_id;
SQL
    echo
    echo "  ROLE_ADMIN 이 하나도 없으면:  $0 promote <이메일>"
}

# ---------------------------------------------------------------- 昇格

promote() {
    require_email
    # ロール行がなければ昇格させる対象そのものがない。V3 マイグレーションが入れる。
    local roles
    roles=$(psql_in -At -c "SELECT count(*) FROM users.roles WHERE role_name = 'ROLE_ADMIN'" 2>/dev/null)
    [ "${roles:-0}" = "1" ] || die "users.roles 에 ROLE_ADMIN 행이 없습니다 — V3 마이그레이션이 적용됐는지 확인하세요"

    # 昇格と一緒にアカウントを開く。認証メールを受け取れなかったアカウントが enabled=false のまま残っていると
    # ロールだけ上げてもログインそのものがふさがれる。
    EMAIL="$EMAIL" psql_in <<'SQL'
UPDATE users.users
   SET role_id = (SELECT role_id FROM users.roles WHERE role_name = 'ROLE_ADMIN'),
       enabled = true,
       account_non_locked = true,
       account_non_expired = true,
       credentials_non_expired = true
 WHERE email = :'email'
RETURNING user_id, email, enabled, role_id;
SQL
}

# ---------------------------------------------------------------- 有効化

enable_account() {
    require_email
    EMAIL="$EMAIL" psql_in <<'SQL'
UPDATE users.users
   SET enabled = true,
       account_non_locked = true,
       account_non_expired = true,
       credentials_non_expired = true
 WHERE email = :'email'
RETURNING user_id, email, enabled;
SQL
}

# ---------------------------------------------------------------- パスワード

# アプリと同じ BCrypt でハッシュを作る。BCryptPasswordEncoder のコンストラクタは commons-logging を
# 引き込むので、依存のない低レベルの BCrypt クラスを直接使う(結果は同じ $2a$10$ 形式)。
# spring-security-crypto の**クラス** jar — Gradle キャッシュには IDE が取得した -sources・-javadoc jar も同じ名前の前半で存在する。
# 🐛 以前: find | head -1 がそれを拾うとクラスがなく "package org.springframework.security.crypto.bcrypt does not exist" で
#    ハッシュを作れなかった(2026-10-17、IDE のあるマシン)。版が複数あれば最も新しいもの、BCrypt.class を含むものだけ。
crypto_jar() {
    local j
    find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'spring-security-crypto-*.jar' \
            ! -name '*-sources.jar' ! -name '*-javadoc.jar' ! -name '*-tests.jar' 2>/dev/null | sort -rV \
        | while read -r j; do
            if command -v unzip >/dev/null 2>&1; then
                unzip -Z1 "$j" 2>/dev/null | grep -qx 'org/springframework/security/crypto/bcrypt/BCrypt.class' || continue
            elif command -v jar >/dev/null 2>&1; then
                jar tf "$j" 2>/dev/null | grep -qx 'org/springframework/security/crypto/bcrypt/BCrypt.class' || continue
            fi
            echo "$j"; break
        done
}

bcrypt_hash() {   # stdin で平文を受け取り stdout にハッシュを出す
    local jar workdir
    jar=$(crypto_jar)
    [ -n "$jar" ] || die "spring-security-crypto 의 클래스 jar 를 찾지 못했습니다(-sources · -javadoc 은 제외) — 먼저 ./gradlew :user-service:bootJar 로 의존성을 받으세요"

    workdir=$(mktemp -d)
    cat > "$workdir/Bc.java" <<'JAVA'
import org.springframework.security.crypto.bcrypt.BCrypt;
import java.io.*;
public class Bc {
    public static void main(String[] args) throws Exception {
        String pw = new BufferedReader(new InputStreamReader(System.in)).readLine();
        if (pw == null) { System.err.println("입력이 없습니다"); System.exit(1); }
        String hash = BCrypt.hashpw(pw, BCrypt.gensalt(10));
        if (!BCrypt.checkpw(pw, hash)) { System.err.println("자체 검증 실패"); System.exit(1); }
        System.out.println(hash);
    }
}
JAVA
    # ソースにパスワードは入らないが(stdin で受け取る)一時物は残さない。
    java -cp "$jar" "$workdir/Bc.java"
    local rc=$?
    rm -rf "$workdir"
    return $rc
}

set_password() {
    require_email

    local pw1 pw2 hash
    printf '  새 비밀번호: ' >&2; read -rs pw1; echo >&2
    printf '  다시 입력  : ' >&2; read -rs pw2; echo >&2
    [ "$pw1" = "$pw2" ] || die "두 입력이 다릅니다"
    [ -n "$pw1" ] || die "비어 있습니다"
    # 長さだけ見る。複雑さの方針はアプリ(会員登録の検証)が決めることで、ここで再定義すると
    # 二か所の規則が食い違う。
    [ "${#pw1}" -ge 8 ] || die "8자 이상이어야 합니다"

    hash=$(printf '%s\n' "$pw1" | bcrypt_hash) || die "해시 생성에 실패했습니다"
    unset pw1 pw2
    case "$hash" in
        \$2a\$10\$*) ;;
        *) die "예상과 다른 해시 형식입니다: ${hash:0:7}…" ;;
    esac

    # ハッシュは psql 変数(-v)で渡るので kubectl の argv には入る。平文ではなく
    # **ハッシュ**であり、どのみち DB に保存される値なのでそのままにする — 平文だけは argv に決して載せない。
    # 🔒 password_changed_at を一緒に設定する(V10)。
    #
    #    アプリのパスワード変更・再設定はこの値を設定し、RefreshTokenController がこれより前に
    #    発行されたリフレッシュトークンを拒否する。ここで抜かすとこの経路だけで**既存セッションが生き残り**
    #    アプリと動作が分かれる — アカウントを盗まれて管理者が代わりにパスワードを変えてあげる場面が
    #    まさにこのスクリプトを使う状況なのでなおさらだ。
    #
    #    アクセストークンは署名だけで検証されるので残りの寿命(既定 15 分)の間は生きている。
    EMAIL="$EMAIL" HASH="$hash" psql_in <<'SQL'
UPDATE users.users
   SET password = :'hash',
       password_changed_at = now(),
       credentials_non_expired = true
 WHERE email = :'email'
RETURNING user_id, email, '비밀번호 변경됨' AS 결과;
SQL
}

case "$ACTION" in
    status)   status ;;
    promote)  promote;  warn "로그아웃 → 재로그인해야 새 역할이 토큰에 실립니다" ;;
    password) set_password; ok "완료 — 새 비밀번호로 로그인하세요" ;;
    enable)   enable_account ;;
    *)        die "ACTION 은 status | promote | password | enable 입니다 (받은 값: $ACTION)" ;;
esac
