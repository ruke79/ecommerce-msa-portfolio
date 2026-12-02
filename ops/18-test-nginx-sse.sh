#!/usr/bin/env bash
# nginx を通過する SSE が**実際にストリーミングされるか**を検証する。
#
# なぜこのテストが必要か
# -----------------------
# nginx の既定設定は SSE を静かに壊す。接続は張られ、HTTP 200 が返り、エラーもない。
# イベントだけが届かず、ストリームが切れるときにそれまでの分が一度に押し寄せる。
#
# だから「受け取った内容」だけを確認するテストは**バッファリングを捕まえられない** — 最後まで待てば結局
# 全部届くからだ。捕まえるには**到着時刻**を見なければならない。このスクリプトはサーバーが1秒間隔で
# 送るイベントがクライアントにも1秒間隔で届くかを測る。
#
# 検証方法
#   ① 1秒間隔でイベントを送る SSE オリジンを起動する
#   ② 実際の nginx をリポジトリの設定(frontend/nginx.conf)で起動する
#   ③ 最初のイベントまでの時間とイベント間の間隔を測る → バッファリングされると全部最後に集まる
#   ④ **対照群**: バッファリングを有効にした設定で同じ測定をし、このテストが失敗を実際に
#      捕まえるかを確認する (失敗しないテストはテストではない)
#
# 使い方:  ./ops/18-test-nginx-sse.sh

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

NGINX_IMAGE="${NGINX_IMAGE:-nginx:1.30.7-alpine@sha256:bef154735288bc38d99fac41ae63730684bcc661503673a04a0f9bc526ba8598}"
PY_IMAGE="${PY_IMAGE:-python:3.12-alpine}"
NET="sse-test-net"
WORK="$(mktemp -d)"

pass=0; fail=0
ok()  { echo "  ✅ $*"; pass=$((pass+1)); }
bad() { echo "  ❌ $*"; fail=$((fail+1)); }

cleanup() {
    docker rm -f sse-origin sse-nginx sse-nginx-buffered >/dev/null 2>&1 || true
    docker network rm "$NET" >/dev/null 2>&1 || true
    rm -rf "$WORK"
}
trap cleanup EXIT

command -v docker >/dev/null || { echo "ERROR: docker が必要です" >&2; exit 2; }

echo "════════════════════════════════════════════════════════════"
echo " nginx SSE ストリーミング検証"
echo "════════════════════════════════════════════════════════════"
echo

docker network create "$NET" >/dev/null 2>&1 || true

# ── ① SSE オリジン ───────────────────────────────────────────────────────────
# 1秒間隔で5個のイベントを送る。ゲートウェイ/user-service の SSE エンドポイントを模倣する。
cat > "$WORK/origin.py" <<'PY'
import http.server, socketserver, time, sys

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        if not self.path.startswith("/sse"):
            self.send_response(404); self.end_headers(); return

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "keep-alive")
        # アップストリームがこのヘッダを返すと、nginx は**設定と無関係に**その応答のバッファリングを切る。
        # 実務では設定と合わせて二重にしておくが、対照群ではこれを外さなければならない —
        # そうしないと proxy_buffering on にしてもバッファリングが起きず、
        # 「テストがバッファリングを捕まえるか」を確認できない。(実際にその罠を踏んだ。)
        if not self.path.startswith("/sse-raw/"):
            self.send_header("X-Accel-Buffering", "no")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()

        for i in range(1, 6):
            payload = f"id: {i}\nevent: tick\ndata: {{\"seq\": {i}}}\n\n".encode()
            chunk = f"{len(payload):X}\r\n".encode() + payload + b"\r\n"
            try:
                self.wfile.write(chunk)
                self.wfile.flush()
            except BrokenPipeError:
                return
            time.sleep(1)
        try:
            self.wfile.write(b"0\r\n\r\n"); self.wfile.flush()
        except BrokenPipeError:
            pass

    def log_message(self, *a):
        pass

socketserver.ThreadingTCPServer.allow_reuse_address = True
with socketserver.ThreadingTCPServer(("", 8000), Handler) as srv:
    srv.serve_forever()
PY

docker run -d --name sse-origin --network "$NET" \
    -v "$WORK/origin.py:/origin.py:ro" \
    "$PY_IMAGE" python3 /origin.py >/dev/null
sleep 2
ok "SSE オリジン起動 (1 秒間隔 × 5 回)"

# ── ② リポジトリの設定で nginx を起動 ───────────────────────────────────────
docker run -d --name sse-nginx --network "$NET" -p 18081:8080 \
    -e GATEWAY_URL="http://sse-origin:8000" \
    -e NGINX_ENVSUBST_FILTER='^(GATEWAY_URL)$' \
    -v "$ROOT/frontend/nginx.conf:/etc/nginx/templates/default.conf.template:ro" \
    "$NGINX_IMAGE" >/dev/null
sleep 3

if ! docker exec sse-nginx nginx -t >/dev/null 2>&1; then
    bad "nginx 設定の構文エラー"
    docker exec sse-nginx nginx -t 2>&1 | sed 's/^/     /'
    exit 1
fi
ok "nginx 設定の構文正常 (リポジトリの frontend/nginx.conf)"

# テンプレートが実際に置換されたか — ${GATEWAY_URL} が残っているとプロキシが動作しない。
if docker exec sse-nginx grep -q 'GATEWAY_URL' /etc/nginx/conf.d/default.conf 2>/dev/null; then
    bad "envsubst の置換がされていない — \${GATEWAY_URL} がそのまま残っている"
else
    ok "envsubst 置換完了"
fi

# nginx 自体の変数が生き残ったか — フィルタがないと \$host まで消される。
if docker exec sse-nginx grep -qE 'proxy_set_header +Host +\$host' /etc/nginx/conf.d/default.conf 2>/dev/null; then
    ok "nginx 自身の変数(\$host)が保持された — ENVSUBST_FILTER が動作している"
else
    bad "nginx 自身の変数が置換されて消えた — NGINX_ENVSUBST_FILTER を確認してください"
fi
echo

# ── ③ 到着時刻の測定 ─────────────────────────────────────────────────────────
# curl で受けながら各行の到着時刻を記録する。バッファリングされると全部最後に集まる。
measure() {
    local url="$1" out="$2" extra="${3:-}"
    # shellcheck disable=SC2086
    curl -sN --max-time 20 $extra "$url" 2>/dev/null \
        | while IFS= read -r line; do
              printf '%s %s\n' "$(date +%s.%N)" "$line"
          done > "$out" || true
}

echo "到着時刻の測定 (オリジンは 1 秒間隔で送る)"
start="$(date +%s.%N)"
measure "http://localhost:18081/sse/notifications" "$WORK/timed.txt"

data_times=$(awk '/data:/ {print $1}' "$WORK/timed.txt")
count=$(wc -l <<<"$data_times" | tr -d ' ')

if [[ "$count" -lt 5 ]]; then
    bad "イベントを 5 件受け取れなかった (受信数: $count)"
    sed 's/^/     /' "$WORK/timed.txt" | head -10
else
    ok "イベント 5 件受信"

    first="$(head -1 <<<"$data_times")"
    last="$(tail -1 <<<"$data_times")"
    first_delay="$(awk -v a="$first" -v b="$start" 'BEGIN{printf "%.2f", a-b}')"
    span="$(awk -v a="$last" -v b="$first" 'BEGIN{printf "%.2f", a-b}')"

    echo "     最初のイベントまで: ${first_delay} 秒 · 最初~最後の間隔: ${span} 秒"

    # バッファリングされると最初のイベントがストリーム終了(約5秒)の時点になってやっと届く。
    if awk -v d="$first_delay" 'BEGIN{exit !(d < 2.5)}'; then
        ok "最初のイベントが即座に到着 (${first_delay} 秒) — バッファリングされていない"
    else
        bad "最初のイベントが ${first_delay} 秒後に到着 — バッファリングされている"
    fi

    # イベントが時間にわたって散らばっていなければならない。一度に届くと span が 0 に近い。
    if awk -v s="$span" 'BEGIN{exit !(s > 2.5)}'; then
        ok "イベントが時間をかけて到着 (${span} 秒) — 一度にどっと届かない"
    else
        bad "イベントが ${span} 秒以内にまとめて到着 — バッファに溜まってから一度に出たものだ"
    fi
fi
echo

# ── ④ 対照群: このテストは失敗を実際に捕まえるか ──────────────────────────────
# バッファリングを有効にした設定で同じ測定をする。ここで通ってしまうと上の通過は意味がない。
echo "対照群 — gzip を適用するとこのテストが失敗を検出するか"
# ⚠️ 最初は `proxy_buffering on` を対照群に使ったが**再現しなかった** — nginx 1.27 は
#    少量のチャンクをそのまま流し、最初のイベントが0.02秒で届いた。HTTP/1.0 も同じだった。
#    実際に SSE を殺すのは **gzip** だった(12秒間一件も届かない)。
#    対照群は再現するものにしておいてこそ意味がある。
cat > "$WORK/buffered.conf" <<'CONF'
server {
    listen 8080;
    location /sse-raw/ {
        proxy_pass http://sse-origin:8000;
        proxy_http_version 1.1;
        # SSE 応答に gzip を適用する — 圧縮はブロックを満たさないと出力が出ないので、ストリームが止まる。
        # リポジトリの設定にも server レベルの `gzip on` があり、誰かが gzip_types に
        # text/event-stream を追加すればそのまま再現するシナリオだ。
        gzip on;
        gzip_types text/event-stream;
        gzip_proxied any;
        gzip_min_length 0;
    }
}
CONF
docker run -d --name sse-nginx-buffered --network "$NET" -p 18082:8080 \
    -v "$WORK/buffered.conf:/etc/nginx/conf.d/default.conf:ro" \
    "$NGINX_IMAGE" >/dev/null
sleep 3

start2="$(date +%s.%N)"
measure "http://localhost:18082/sse-raw/notifications" "$WORK/timed-buffered.txt" "-H Accept-Encoding:gzip"
btimes=$(awk '/data:/ {print $1}' "$WORK/timed-buffered.txt")

if [[ -z "$btimes" ]]; then
    ok "gzip 設定ではイベントがまったく到着しなかった — テストが違いを検出する"
else
    bfirst="$(head -1 <<<"$btimes")"
    bdelay="$(awk -v a="$bfirst" -v b="$start2" 'BEGIN{printf "%.2f", a-b}')"
    echo "     gzip 設定の最初のイベントまで: ${bdelay} 秒"
    if awk -v d="$bdelay" 'BEGIN{exit !(d > 2.5)}'; then
        ok "gzip 設定では ${bdelay} 秒遅延 — このテストが違いを検出する"
    else
        bad "gzip を適用したのに即座に到着した — このテストは失敗を検出できない"
    fi
fi
echo

echo "════════════════════════════════════════════════════════════"
echo " 合格 $pass · 失敗 $fail"
if [[ "$fail" -eq 0 ]]; then
    echo " ✅ nginx を通過する SSE が実際にストリーミングされる"
else
    echo " ❌ SSE が正常に動作しない"
fi
echo "════════════════════════════════════════════════════════════"
exit $(( fail > 0 ? 1 : 0 ))
