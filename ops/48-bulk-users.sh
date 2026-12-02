#!/usr/bin/env bash
# 運用アクション ㊽ — 本番デモ · 負荷テスト用ユーザーの大量生成 · 確認 · 削除(docs/79)
#
# ops/tools/generate-demo-users.py が出した SQL を PostgreSQL Pod の psql へ流し込む。作ったアカウントは**実際にログインできる**
# (enabled · BCrypt $2a$10$ · ROLE_USER)。一人ごとに user-created のアウトボックス行を同じトランザクションに書くので、ウェルカムクーポン · チャット会員の
# 複製が通常の登録と同じ経路でできる(docs/47 · docs/48)。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
# 行数 · 容量 · イベントがすべて出るまで(既定 10 万人)
# 確認 → パスワード準備 → バッチごとの投入(再実行すると続きから) → 結果
# デモユーザー · 配送先 · イベント(STARTED/COMPLETED/FAILED) · クーポン · チャット複製
# 発行失敗(FAILED)で止まったデモの user-created を再び STARTED に
#   GATEWAY=https://<ゲートウェイ> ./ops/48-bulk-users.sh login-check   # 標本の数人が実際にログインできるか(毎秒 1 回 — ログイン制限)
#     GATEWAY は $GATEWAY/user-service/api/auth/public/signin がゲートウェイに届くアドレス(docs/79 §0):
#       本番(推奨)  GATEWAY=https://www.ysyproject.com — トンネルが /user-service/… をゲートウェイへ、証明書は正常(403 なら Cloudflare のボット遮断 → 下)
#       本番ノード   kubectl -n ecommerce port-forward svc/gateway-server 8000:8000 の後 GATEWAY=https://localhost:8000 INSECURE=1
#                   (ゲートウェイは ClusterIP · 8000 · 内部 CA 証明書 — 名前が localhost と合わない)
#       実習        そのクラスターのゲートウェイ Ingress のアドレス(自己署名なら INSECURE=1)
# デモユーザー · その痕跡 · クーポン · チャット複製だけを消す
#
# 人数を変える(purge · status も同じ値で)
#
# 環境変数(既定値):
#   USERS=100000  ID_OFFSET=7000000000  CHUNK=5000
#   PG_NS=postgres PG_DEPLOY=postgres PG_USER=product USER_DB=userdb COUPON_DB=coupondb CHAT_DB=chatdb
#   PASSWORD_FILE=~/.ecommerce-msa/demo-users.password   # デモのパスワード(0600、リポジトリ外)。なければランダムに作る
#   DEMO_PASSWORD=…        # 自分で決めるなら(ファイルの代わりに)。画面には長さだけが出る
#   NO_ADDRESSES=1  NO_EVENTS=1   # 配送先 · user-created を抜く(イベントを抜くとクーポン · チャット複製がない — docs/47)
#   SAMPLE=5  INSECURE=0          # login-check の標本数 · 証明書検査を切る(実習クラスターの自己署名 · 本番ノードの localhost port-forward だけ — 公開アドレスには使わない)
#   FORCE=1   バックアップ時間帯(03:00~05:00 UTC)の警告を無視     YES=1   確認を尋ねない
#
# 🔒 デモアカウントはすべて同じパスワードだ。公開サイト(本番)に作るとそのパスワード一つで数万アカウントに入れる — 本番
#    クラスターではデモが終わり次第 purge する。パスワードは画面 · コマンドライン · シェル履歴に残さない(ファイル 0600 · stdin)。
#    メールは demo<番号>@demo.invalid — メールはどこにも届かない(RFC 2606)。
set -euo pipefail

USERS="${USERS:-100000}"
ID_OFFSET="${ID_OFFSET:-7000000000}"
CHUNK="${CHUNK:-5000}"
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
USER_DB="${USER_DB:-userdb}"
COUPON_DB="${COUPON_DB:-coupondb}"
CHAT_DB="${CHAT_DB:-chatdb}"
PASSWORD_FILE="${PASSWORD_FILE:-$HOME/.ecommerce-msa/demo-users.password}"
SAMPLE="${SAMPLE:-5}"
DOMAIN="demo.invalid"

HERE="$(cd "$(dirname "$0")" && pwd)"
GEN="$HERE/tools/generate-demo-users.py"

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }
need() { command -v "$1" >/dev/null || die "$1 이 필요합니다"; }

gen() {
    local extra=()
    [ "${NO_ADDRESSES:-0}" = "1" ] && extra+=(--no-addresses)
    [ "${NO_EVENTS:-0}" = "1" ] && extra+=(--no-events)
    python3 -I "$GEN" --users "$USERS" --id-offset "$ID_OFFSET" --chunk "$CHUNK" ${extra[@]+"${extra[@]}"} "$@"
}

# psql を PostgreSQL Pod 内で — SQL は stdin で(ops/42 · ops/47 と同じ)。DB パスワードは不要だ。
psql_db() {   # psql_db <db> [psql 引数…]
    local db="$1"; shift
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -X -q -U "$PG_USER" -d "$db" -v ON_ERROR_STOP=1 "$@"
}

confirm() {   # confirm <質問>
    [ "${YES:-0}" = "1" ] && return 0
    printf '  %s [y/N] ' "$1" >&2
    local a; read -r a
    [ "$a" = "y" ] || [ "$a" = "Y" ] || die "그만둡니다"
}

check_window() {
    local h; h=$(date -u +%H)
    if [ "$h" = "03" ] || [ "$h" = "04" ]; then
        [ "${FORCE:-0}" = "1" ] || die "백업 시간대(03:00~05:00 UTC)다 — 끝난 뒤에, 또는 FORCE=1"
        warn "백업 시간대지만 FORCE=1 — 그대로 간다"
    fi
}

# アプリと同じ BCrypt(強度 10、接頭辞なし)で — ops/30 と同じ方法。平文は stdin だけを通る。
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

bcrypt_hash() {
    local jar workdir rc
    jar=$(crypto_jar)
    [ -n "$jar" ] || die "spring-security-crypto 의 클래스 jar 를 찾지 못했다(-sources · -javadoc 은 제외) — 먼저 ./gradlew :user-service:bootJar 로 의존성을 받는다"
    need java
    workdir=$(mktemp -d)
    cat > "$workdir/Bc.java" <<'JAVA'
import org.springframework.security.crypto.bcrypt.BCrypt;
import java.io.*;
public class Bc {
    public static void main(String[] args) throws Exception {
        String pw = new BufferedReader(new InputStreamReader(System.in)).readLine();
        if (pw == null || pw.isEmpty()) { System.err.println("입력이 없다"); System.exit(1); }
        String hash = BCrypt.hashpw(pw, BCrypt.gensalt(10));
        if (!BCrypt.checkpw(pw, hash)) { System.err.println("자체 검증 실패"); System.exit(1); }
        System.out.println(hash);
    }
}
JAVA
    java -cp "$jar" "$workdir/Bc.java"
    rc=$?
    rm -rf "$workdir"
    return $rc
}

# デモパスワード — DEMO_PASSWORD があればそれ、なければファイル、ファイルもなければランダムに作ってファイルに置く(リポジトリ外、0600)。
demo_password() {
    if [ -n "${DEMO_PASSWORD:-}" ]; then
        printf '%s' "$DEMO_PASSWORD"
        return
    fi
    if [ ! -f "$PASSWORD_FILE" ]; then
        local dir; dir="$(dirname "$PASSWORD_FILE")"
        mkdir -p "$dir" && chmod 700 "$dir"
        if git -C "$dir" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
            die "저장소 안에는 비밀번호 파일을 만들지 않는다: $dir — PASSWORD_FILE 을 저장소 밖으로"
        fi
        (umask 077; LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 16 > "$PASSWORD_FILE"; printf '!9' >> "$PASSWORD_FILE")
        echo "  데모 비밀번호를 새로 만들었다 → $PASSWORD_FILE (0600)" >&2
    fi
    [ "$(stat -c '%a' "$PASSWORD_FILE" 2>/dev/null || stat -f '%Lp' "$PASSWORD_FILE")" = "600" ] \
        || die "$PASSWORD_FILE 의 권한이 600 이 아니다 — chmod 600 후 다시"
    cat "$PASSWORD_FILE"
}

range_sql() { echo "user_id BETWEEN $ID_OFFSET AND $((ID_OFFSET + USERS - 1)) AND email LIKE '%@$DOMAIN'"; }

existing() {
    psql_db "$USER_DB" -At -c "SELECT count(*) FROM users.users WHERE $(range_sql)" | tr -d '[:space:]'
}

cmd_estimate() {
    need python3
    gen --estimate
}

cmd_load() {
    need kubectl; need python3
    [ -f "$GEN" ] || die "$GEN 이 없다"
    check_window
    info "대상: $(kubectl config current-context 2>/dev/null || echo '?') · $PG_NS/$PG_DEPLOY · $USER_DB"
    gen --estimate | sed 's/^/    /'
    local have; have="$(existing)" || die "users.users 를 읽지 못했다 — PG_NS · PG_DEPLOY · USER_DB 확인"
    info "이 범위에 이미 있는 데모 사용자: $have 명"
    confirm "데모 사용자 $USERS 명을 만든다(같은 비밀번호). 공개 운영이면 데모가 끝나면 purge 한다 — 진행할까?"

    local pw hash
    pw="$(demo_password)" || die "데모 비밀번호를 준비하지 못했다"
    [ "${#pw}" -ge 8 ] || die "데모 비밀번호는 8자 이상"
    hash="$(printf '%s\n' "$pw" | bcrypt_hash)" || die "해시를 만들지 못했다"
    unset pw
    case "$hash" in \$2a\$10\$*) ;; *) die "예상과 다른 해시 형식: ${hash:0:7}…" ;; esac
    info "비밀번호 해시 준비(BCrypt 10) — 평문은 어디에도 넘기지 않았다"

    local chunks=$(( (USERS + CHUNK - 1) / CHUNK ))
    # 続きから: 満杯のバッチは飛ばす(バッチ SQL 自体も ON CONFLICT DO NOTHING なので再投入しても同じ)。
    local first=$(( have / CHUNK ))
    local i
    for i in $(seq "$first" $((chunks - 1))); do
        DEMO_PASSWORD_HASH="$hash" gen --chunk-index "$i" | psql_db "$USER_DB" >/dev/null \
            || die "묶음 $i 실패 — 같은 명령으로 다시 실행하면 이어서 넣는다"
        printf '\r    묶음 %d/%d' $((i + 1)) "$chunks"
    done
    echo
    psql_db "$USER_DB" -c "ANALYZE users.users; ANALYZE users.shipping_address;" >/dev/null
    cmd_status
    echo "  이벤트(user-created)는 user-service 의 폴러가 보낸다 — 레플리카당 10초에 100건. 빨리 비우려면 docs/79 §4."
}

cmd_status() {
    need kubectl
    info "데모 사용자 (id $ID_OFFSET … $((ID_OFFSET + USERS - 1)), @$DOMAIN)"
    psql_db "$USER_DB" <<SQL
SELECT (SELECT count(*) FROM users.users WHERE $(range_sql)) AS "사용자",
       (SELECT count(*) FROM users.shipping_address a JOIN users.users u USING (user_id)
         WHERE $(range_sql | sed 's/user_id/u.user_id/; s/email/u.email/')) AS "배송지";
SELECT o.outbox_status AS "user-created", count(*)
  FROM users.outbox_event o
 WHERE o.event_type = 'user-created'
   AND o.aggregate_id IN (SELECT user_id::text FROM users.users WHERE $(range_sql))
 GROUP BY 1 ORDER BY 1;
SQL
    local lo="$ID_OFFSET" hi=$((ID_OFFSET + USERS - 1))
    printf '  웰컴 쿠폰(coupon): '
    psql_db "$COUPON_DB" -At -c "SELECT count(*) FROM coupon.coupon WHERE user_id BETWEEN $lo AND $hi" 2>/dev/null || echo "(읽지 못함)"
    printf '  채팅 회원(chat)  : '
    psql_db "$CHAT_DB" -At -c "SELECT count(*) FROM chat.member WHERE member_id BETWEEN $lo AND $hi" 2>/dev/null || echo "(읽지 못함)"
}

cmd_retry_failed() {
    need kubectl
    # ポーラーは発行失敗を FAILED として残し再び拾わない(UserOutboxScheduler) — デモ範囲のものだけを復活させる。
    psql_db "$USER_DB" <<SQL
UPDATE users.outbox_event SET outbox_status = 'STARTED'
 WHERE outbox_status = 'FAILED' AND event_type = 'user-created'
   AND aggregate_id IN (SELECT user_id::text FROM users.users WHERE $(range_sql));
SQL
}

cmd_login_check() {
    need curl
    [ -n "${GATEWAY:-}" ] || die "GATEWAY=https://<게이트웨이> 가 필요하다"
    local pw; pw="$(demo_password)" || die "데모 비밀번호가 없다 — load 를 먼저"
    local tls=(); [ "${INSECURE:-0}" = "1" ] && tls=(-k)
    local ok=0 n i idx email code
    info "표본 $SAMPLE 명 로그인 — 게이트웨이의 로그인 제한(초당 1회)에 맞춰 1.2초 간격. 토큰은 출력하지 않는다"
    for i in $(seq 1 "$SAMPLE"); do
        idx=$(( (RANDOM * 32768 + RANDOM) % USERS ))
        email=$(printf 'demo%07d@%s' "$idx" "$DOMAIN")
        # パスワードは本文(stdin)でのみ — コマンドラインに載せない。応答本文 · ヘッダ(ACCESS)は捨てる。
        code=$(printf '%s\n%s\n' "$email" "$pw" \
            | python3 -I -c 'import json,sys; e,p=sys.stdin.read().split("\n")[:2]; print(json.dumps({"email":e,"password":p}))' \
            | curl -sS ${tls[@]+"${tls[@]}"} -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
                   --data-binary @- "$GATEWAY/user-service/api/auth/public/signin" || echo 000)
        printf '    %-28s %s\n' "$email" "$code"
        [ "$code" = "200" ] && ok=$((ok + 1))
        sleep 1.2
    done
    n="$SAMPLE"
    info "성공 $ok/$n — 429 면 로그인 제한, 401 이면 비밀번호 파일이 load 때와 다르다"
    [ "$ok" = "$n" ]
}

cmd_purge() {
    need kubectl; need python3
    local have; have="$(existing)"
    info "지울 데모 사용자: $have 명 (id $ID_OFFSET … $((ID_OFFSET + USERS - 1)), @$DOMAIN 만)"
    warn "이 사용자들이 낸 주문(orderdb)은 남는다 — 주문 이력은 지우지 않는다"
    confirm "데모 사용자와 그 흔적(배송지 · 기기 · 알림 · 리뷰 · 아직 안 나간 이벤트), 쿠폰 · 채팅 복제본을 지운다 — 진행할까?"
    gen --purge | psql_db "$USER_DB" || die "users 삭제 실패 — 아무것도 지우지 않았다(한 트랜잭션)"
    gen --purge-replicas coupon | psql_db "$COUPON_DB" || warn "쿠폰 복제본을 지우지 못했다"
    gen --purge-replicas chat | psql_db "$CHAT_DB" || warn "채팅 복제본을 지우지 못했다"
    cmd_status
}

case "${1:-estimate}" in
    estimate)     cmd_estimate ;;
    load)         cmd_load ;;
    status)       cmd_status ;;
    retry-failed) cmd_retry_failed ;;
    login-check)  cmd_login_check ;;
    purge)        cmd_purge ;;
    -h|--help)    sed -n '2,32p' "$0" | sed 's/^# \{0,1\}//' ;;
    *)            die "알 수 없는 동작: $1 (estimate | load | status | retry-failed | login-check | purge)" ;;
esac
