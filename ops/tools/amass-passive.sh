#!/usr/bin/env bash
#
# 外側の攻撃面 — 自分のドメインのサブドメインを **パッシブにだけ** 集める(OWASP Amass、docs/137 §0 · §5 の決定 2026-12-25)。
#
# 使い方:
#   ./ops/tools/amass-passive.sh <ドメイン>        # 例: 本番サイトのルートドメイン
#   ./ops/tools/amass-passive.sh <ドメイン> --diff  # 集めずに最後の二回を比べるだけ
#
# 何を見るか: 公開された情報源(証明書の透明性ログ · DNS データの集計など)に残った名前 — **私たちが知らない名前**(消したつもりのデモ ·
#   古いサーバー · 実習のアドレスが公開 DNS に残ったもの)と **前回から変わったもの**。新しく見える名前は docs/27 の表に書いて片付ける。
# しないこと(交戦規則、docs/137 §0): 能動的な列挙(-active: ゾーン転送 · 証明書を直接取る) · 総当たり(-brute · -alts) ·
#   ポートスキャン · 他人のドメイン。このスクリプトはそういう引数を受けない — 渡す方法がない。
# 結果はリポジトリの外(既定 ~/.ecommerce-msa/amass/日付)に — ホスト名の一覧なのでコミット · 会話にそのまま載せない(数だけ)。
# ドメインは最初の一回 ~/.ecommerce-msa/amass-domains(0600)に書いたものだけ — 打ち間違いで他人のドメインを調べないように。
#
# 環境変数: AMASS_IMAGE(owaspamass/amass:v5.1.3) · AMASS_TIMEOUT(分、30) · AMASS_OUT(~/.ecommerce-msa/amass)
set -euo pipefail
DOMAIN="${1:-}"
MODE="${2:-}"
AMASS_IMAGE="${AMASS_IMAGE:-owaspamass/amass:v5.1.3}"
AMASS_TIMEOUT="${AMASS_TIMEOUT:-30}"
AMASS_OUT="${AMASS_OUT:-$HOME/.ecommerce-msa/amass}"
ALLOW="${AMASS_ALLOW:-$HOME/.ecommerce-msa/amass-domains}"

die() { printf '\033[0;31m❌ %s\033[0m\n' "$*" >&2; exit 1; }

[ -n "$DOMAIN" ] || { sed -n '2,20p' "$0"; exit 1; }
case "$MODE" in ""|--diff) ;; *) die "引数はドメイン一つと --diff だけ — 能動 · 総当たりのオプションは受けない(docs/137 §0)" ;; esac
printf '%s' "$DOMAIN" | grep -Eq '^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$' || die "ドメインの形ではない: $DOMAIN"

if ! grep -qxF "$DOMAIN" "$ALLOW" 2>/dev/null; then
    printf '%s は許可一覧(%s)にない。自分のドメインなら yes を入力して加える: ' "$DOMAIN" "$ALLOW"
    read -r a; [ "$a" = yes ] || die "やめた"
    mkdir -p "$(dirname "$ALLOW")"; ( umask 077; printf '%s\n' "$DOMAIN" >> "$ALLOW" )
fi

names_of() { sort -u "$1/names.txt" 2>/dev/null; }

diff_last() {
    local runs; runs=$(ls -1d "$AMASS_OUT/$DOMAIN"/*/ 2>/dev/null | tail -2)
    [ "$(echo "$runs" | grep -c .)" -ge 2 ] || { echo "比べる前回の実行がない(初回)"; return; }
    local a b; a=$(echo "$runs" | sed -n 1p); b=$(echo "$runs" | sed -n 2p)
    echo "比較: $(basename "$a") → $(basename "$b")"
    echo "  新しく見える $(comm -13 <(names_of "$a") <(names_of "$b") | wc -l) 個 · 消えた $(comm -23 <(names_of "$a") <(names_of "$b") | wc -l) 個"
    echo "  一覧: comm -13 $a/names.txt $b/names.txt"
}

if [ "$MODE" = --diff ]; then diff_last; exit 0; fi

command -v docker >/dev/null || die "docker がない"
RUN="$AMASS_OUT/$DOMAIN/$(date -u +%Y%m%dT%H%M%SZ)"
( umask 077; mkdir -p "$RUN" )
echo "パッシブ列挙 — $DOMAIN (最大 ${AMASS_TIMEOUT} 分、結果 $RUN)"
# enum は既定がパッシブだ(-passive は「既定値なので」廃止)。-active · -brute · -p を渡さない。
docker run --rm -u "$(id -u):$(id -g)" -v "$RUN":/data "$AMASS_IMAGE" \
    enum -d "$DOMAIN" -dir /data -timeout "$AMASS_TIMEOUT" >"$RUN/enum.log" 2>&1 || echo "⚠️ enum が 0 でない値で終わった — $RUN/enum.log"
docker run --rm -u "$(id -u):$(id -g)" -v "$RUN":/data "$AMASS_IMAGE" \
    subs -d "$DOMAIN" -dir /data -names 2>/dev/null | sort -u > "$RUN/names.txt" || true
chmod 600 "$RUN"/*.txt "$RUN"/*.log 2>/dev/null || true
echo "名前 $(wc -l < "$RUN/names.txt") 個 — $RUN/names.txt (自分で開いて見る、会話に貼らない)"
diff_last
