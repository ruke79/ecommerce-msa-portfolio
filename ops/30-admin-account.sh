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

command -v kubectl >/dev/null || die "kubectl が必要です"
command -v java    >/dev/null || die "java が必要です (ハッシュ生成に使います)"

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
    [ -n "$EMAIL" ] || die "メールアドレスを指定してください:  $0 $ACTION <メール>"
}

# ---------------------------------------------------------------- 状態

status() {
    echo "════ アカウント状態 ($PG_NS/$PG_DEPLOY → $PG_DB) ════"
    # ⚠️ トークンテーブル名の誤字(verfication)はエンティティ・マイグレーションに一緒に埋め込まれていて
    #    実際の名前がそうなっている。直すには両方を一緒に移す必要がある。
    psql_in <<'SQL'
SELECT u.user_id,
       u.email,
       u.enabled,
       u.account_non_locked AS ロック解除,
       -- 2FA が有効ならログインが 1 段階目で止まりコードを求める。SMS·メールが届かない
       -- 環境ではそこで永遠に止まるが、画面には "ログイン失敗" としか見えない。
       u.is_two_factor_enabled AS 二要素認証,
       COALESCE(r.role_name, '(なし)') AS 役割,
       (SELECT count(*) FROM users.verfication_token t WHERE t.user_id = u.user_id) AS 未認証トークン
  FROM users.users u
  LEFT JOIN users.roles r ON r.role_id = u.role_id
 ORDER BY u.user_id;
SQL
    echo
    echo "  ROLE_ADMIN が一つもなければ:  $0 promote <メール>"
}

# ---------------------------------------------------------------- 昇格

promote() {
    require_email
    # ロール行がなければ昇格させる対象そのものがない。V3 マイグレーションが入れる。
    local roles
    roles=$(psql_in -At -c "SELECT count(*) FROM users.roles WHERE role_name = 'ROLE_ADMIN'" 2>/dev/null)
    [ "${roles:-0}" = "1" ] || die "users.roles に ROLE_ADMIN の行がありません — V3 マイグレーションが適用されたか確認してください"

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
    [ -n "$jar" ] || die "spring-security-crypto のクラス jar が見つかりませんでした(-sources · -javadoc は除外) — 先に ./gradlew :user-service:bootJar で依存関係を取得してください"

    workdir=$(mktemp -d)
    cat > "$workdir/Bc.java" <<'JAVA'
import org.springframework.security.crypto.bcrypt.BCrypt;
import java.io.*;
public class Bc {
    public static void main(String[] args) throws Exception {
        String pw = new BufferedReader(new InputStreamReader(System.in)).readLine();
        if (pw == null) { System.err.println("入力がありません"); System.exit(1); }
        String hash = BCrypt.hashpw(pw, BCrypt.gensalt(10));
        if (!BCrypt.checkpw(pw, hash)) { System.err.println("自己検証失敗"); System.exit(1); }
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
    printf '  新しいパスワード: ' >&2; read -rs pw1; echo >&2
    printf '  もう一度入力    : ' >&2; read -rs pw2; echo >&2
    [ "$pw1" = "$pw2" ] || die "二つの入力が違います"
    [ -n "$pw1" ] || die "空です"
    # 長さだけ見る。複雑さの方針はアプリ(会員登録の検証)が決めることで、ここで再定義すると
    # 二か所の規則が食い違う。
    [ "${#pw1}" -ge 8 ] || die "8 文字以上でなければなりません"

    hash=$(printf '%s\n' "$pw1" | bcrypt_hash) || die "ハッシュ生成に失敗しました"
    unset pw1 pw2
    case "$hash" in
        \$2a\$10\$*) ;;
        *) die "想定と違うハッシュ形式です: ${hash:0:7}…" ;;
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
RETURNING user_id, email, 'パスワード変更済み' AS 結果;
SQL
}

case "$ACTION" in
    status)   status ;;
    promote)  promote;  warn "ログアウト → 再ログインで新しいロールがトークンに載ります。2 段階認証かパスキーでログインすると管理者になります(docs/141)" ;;
    password) set_password; ok "完了 — 新しいパスワードでログインしてください" ;;
    enable)   enable_account ;;
    *)        die "ACTION は status | promote | password | enable です (受け取った値: $ACTION)" ;;
esac
