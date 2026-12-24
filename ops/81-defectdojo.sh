#!/usr/bin/env bash
#
# 運用アクション 81 — DefectDojo(セキュリティ点検の結果を一か所に、docs/137 P5)をこのホストで起動し、結果を上げる。本番クラスタとは関係ない。
#
# 使い方:
#   ./ops/81-defectdojo.sh up                 # 秘密の値を作り(最初の一回、0600 のファイル)起動する — http://127.0.0.1:8080
#   ./ops/81-defectdojo.sh status             # コンテナ · Web の応答 · トークンファイルの有無
#   ./ops/81-defectdojo.sh token              # admin の API トークンをファイル(0600)に — 画面に出さない
#   ./ops/81-defectdojo.sh import <種類> <ファイル> [エンゲージメント]
#        種類: odc(Dependency-Check XML) · npm(npm audit --json) · cyclonedx(SBOM) · nettacker(JSON) · zap(XML)
#        同じエンゲージメント · 同じ種類で上げ直すと再インポート — 消えたものは閉じられる(close_old_findings)
#   ./ops/81-defectdojo.sh down               # 止める(データのボリュームは残る)
#   ./ops/81-defectdojo.sh purge              # 止めてボリュームまで消す(確認する) — 結果を docs/27 に移した後に
#
# 最初の admin パスワードは初回起動時に initializer のログに一度だけ出る — 自分で見て変える:
#   docker compose -p defectdojo logs initializer | grep 'Admin password'
#
# 環境変数: DOJO_DIR(原本のリポジトリ、既定 security-lab/DefectDojo) · DD_PORT(8080) · DOJO_ENV(秘密のファイル) · DOJO_TOKEN(トークンファイル)
#   · DOJO_PRODUCT(ecommerce-msa) · DOJO_URL(http://127.0.0.1:$DD_PORT)
# 🔒 秘密の値(DD_SECRET_KEY · DD_CREDENTIAL_AES_256_KEY · DB パスワード(DD_DATABASE_URL を含む) · API トークン)は 0600 のファイルだけに — コマンドライン · 画面 · リポジトリにない。
#   原本 compose の既定値(公開された値)は使わない。Web は 127.0.0.1 にだけ開く(ops/defectdojo/compose.local.yml)。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-status}"
DOJO_DIR="${DOJO_DIR:-/mnt/elements/git/security-lab/DefectDojo}"
DD_PORT="${DD_PORT:-8080}"
DOJO_ENV="${DOJO_ENV:-$HOME/.ecommerce-msa/defectdojo.env}"
DOJO_TOKEN="${DOJO_TOKEN:-$HOME/.ecommerce-msa/defectdojo.token}"
DOJO_PRODUCT="${DOJO_PRODUCT:-ecommerce-msa}"
DOJO_URL="${DOJO_URL:-http://127.0.0.1:$DD_PORT}"
export DD_PORT

die() { printf '\033[0;31m❌ %s\033[0m\n' "$*" >&2; exit 1; }
ok()  { printf '\033[0;32m✅ %s\033[0m\n' "$*"; }

dc() {
    [ -f "$DOJO_DIR/docker-compose.yml" ] || die "DefectDojo の原本がない: $DOJO_DIR — DOJO_DIR で教える"
    docker compose -p defectdojo --env-file "$DOJO_ENV" -f "$DOJO_DIR/docker-compose.yml" -f "$ROOT/ops/defectdojo/compose.local.yml" "$@"
}

# 原本ソースの版でイメージを固定する — latest はソースとイメージがずれうる
dojo_version() {
    sed -n 's/^__version__ = "\(.*\)"/\1/p' "$DOJO_DIR/dojo/__init__.py" 2>/dev/null | head -1
}

# アプリはパスワードを DD_DATABASE_URL から読む(原本の既定値は公開された値) — DB パスワードから作る。値は画面に出さない。
ensure_db_url() {
    grep -q '^DD_DATABASE_URL=' "$DOJO_ENV" && return
    local pw; pw="$(sed -n 's/^DD_DATABASE_PASSWORD=//p' "$DOJO_ENV")"
    [ -n "$pw" ] || die "$DOJO_ENV に DD_DATABASE_PASSWORD がない"
    printf 'DD_DATABASE_URL=postgresql://defectdojo:%s@postgres:5432/defectdojo\n' "$pw" >> "$DOJO_ENV"
    unset pw
}

make_env() {
    [ -f "$DOJO_ENV" ] && { ensure_db_url; return; }
    mkdir -p "$(dirname "$DOJO_ENV")"
    local v; v="$(dojo_version)"
    ( umask 077
      { printf 'DD_SECRET_KEY=%s\n' "$(openssl rand -hex 32)"
        printf 'DD_CREDENTIAL_AES_256_KEY=%s\n' "$(openssl rand -hex 16)"
        printf 'DD_DATABASE_PASSWORD=%s\n' "$(openssl rand -hex 24)"
        [ -z "$v" ] || printf 'DJANGO_VERSION=%s\nNGINX_VERSION=%s\n' "$v" "$v"
      } > "$DOJO_ENV" )
    ensure_db_url
    ok "秘密の値のファイルを作った(0600): $DOJO_ENV${v:+ · イメージの版 $v}"
}

http_code() { curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$1" || true; }

cmd_up() {
    command -v docker >/dev/null || die "docker がない"
    make_env
    dc up -d
    echo "初回起動はマイグレーションに数分かかる — Web が答えるまで待つ(最大 10 分)"
    local i
    for i in $(seq 1 120); do
        [ "$(http_code "$DOJO_URL/login")" = 200 ] && { ok "DefectDojo — $DOJO_URL"; break; }
        sleep 5
    done
    [ "$(http_code "$DOJO_URL/login")" = 200 ] || die "10 分以内に答えない — docker compose -p defectdojo logs initializer uwsgi"
    echo "初回なら admin のパスワード: docker compose -p defectdojo logs initializer | grep 'Admin password'  (自分で見て、ログイン後に変える)"
    echo "次: $0 token"
}

cmd_status() {
    [ -f "$DOJO_ENV" ] && echo "秘密の値のファイル: あり($DOJO_ENV)" || echo "秘密の値のファイル: なし — $0 up"
    [ -f "$DOJO_TOKEN" ] && echo "API トークンファイル: あり" || echo "API トークンファイル: なし — $0 token"
    [ -f "$DOJO_ENV" ] && dc ps --format 'table {{.Service}}\t{{.State}}\t{{.Status}}' 2>/dev/null || true
    echo "Web $DOJO_URL/login → $(http_code "$DOJO_URL/login")"
}

cmd_token() {
    mkdir -p "$(dirname "$DOJO_TOKEN")"
    # トークンはコンテナの中で作り、ファイルでだけ受け取る
    local t
    t="$(dc exec -T uwsgi python3 manage.py shell -c \
        "from django.contrib.auth.models import User; from rest_framework.authtoken.models import Token; print(Token.objects.get_or_create(user=User.objects.get(username='admin'))[0].key)" \
        2>/dev/null | tail -1 | tr -d '\r')"
    [ "${#t}" -ge 32 ] || die "トークンを受け取れなかった — $0 status でコンテナが動いているか"
    ( umask 077; printf 'Authorization: Token %s\n' "$t" > "$DOJO_TOKEN" )
    unset t
    ok "API トークンをファイルに(0600): $DOJO_TOKEN"
}

scan_type() {
    case "$1" in
        odc)       echo "Dependency Check Scan" ;;
        npm)       echo "NPM Audit v7+ Scan" ;;
        cyclonedx) echo "CycloneDX Scan" ;;
        nettacker) echo "Nettacker Scan" ;;
        zap)       echo "ZAP Scan" ;;
        *) die "知らない種類: $1 (odc · npm · cyclonedx · nettacker · zap)" ;;
    esac
}

cmd_import() {
    local kind="${2:-}" file="${3:-}" eng="${4:-$(date -u +%Y-%m)}"
    [ -n "$kind" ] && [ -n "$file" ] || die "使い方: $0 import <種類> <ファイル> [エンゲージメント]"
    [ -f "$file" ] || die "ファイルがない: $file"
    [ -f "$DOJO_TOKEN" ] || die "API トークンファイルがない — $0 token"
    local st; st="$(scan_type "$kind")"
    # reimport-scan + auto_create_context — 製品 · エンゲージメント · テストがなければ作り、あればそのテストに上げ直す(重複なし)
    local out code
    out="$(curl -sS --max-time 600 -w '\n%{http_code}' -H @"$DOJO_TOKEN" \
        -F "scan_type=$st" -F "file=@$file" \
        --form-string "product_type_name=ecommerce" --form-string "product_name=$DOJO_PRODUCT" \
        --form-string "engagement_name=$eng" --form-string "test_title=$st" \
        -F auto_create_context=true -F close_old_findings=true -F minimum_severity=Info -F active=true -F verified=false \
        "$DOJO_URL/api/v2/reimport-scan/")" || die "上げられなかった — $0 status"
    code="${out##*$'\n'}"
    case "$code" in
        200|201) ok "上げた: $st → $DOJO_PRODUCT / $eng ($(printf '%s' "${out%$'\n'*}" | python3 -c 'import json,sys; d=json.load(sys.stdin); s=d.get("statistics",{}).get("after",{}).get("total",{}); print("有効 %s 件" % s.get("active","?"))' 2>/dev/null || echo 応答を確認))" ;;
        *) die "HTTP $code — $(printf '%s' "${out%$'\n'*}" | head -c 300)" ;;
    esac
}

cmd_down() { dc stop; ok "止めた(ボリュームは残った — 再び: $0 up)"; }

cmd_purge() {
    printf 'ボリューム(DB · アップロードしたファイル)まで消す — 取り込んだ結果が消える。続けるなら purge を入力: '
    local a; read -r a; [ "$a" = purge ] || die "やめた"
    dc down -v
    ok "消した(秘密の値のファイル $DOJO_ENV は残した — 要らなければ自分で消す)"
}

case "$ACTION" in
    up) cmd_up ;;
    status) cmd_status ;;
    token) cmd_token ;;
    import) cmd_import "$@" ;;
    down) cmd_down ;;
    purge) cmd_purge ;;
    -h|--help|help) sed -n '2,24p' "$0" ;;
    *) die "知らない動作: $ACTION (up · status · token · import · down · purge)" ;;
esac
