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

command -v docker >/dev/null || { echo "ERROR: docker 가 필요합니다" >&2; exit 2; }

echo "════════════════════════════════════════════════════════════"
echo " nginx SSE 스트리밍 검증"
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
ok "SSE 오리진 기동 (1초 간격 × 5회)"

# ── ② リポジトリの設定で nginx を起動 ───────────────────────────────────────
docker run -d --name sse-nginx --network "$NET" -p 18081:8080 \
    -e GATEWAY_URL="http://sse-origin:8000" \
    -e NGINX_ENVSUBST_FILTER='^(GATEWAY_URL)$' \
    -v "$ROOT/frontend/nginx.conf:/etc/nginx/templates/default.conf.template:ro" \
    "$NGINX_IMAGE" >/dev/null
sleep 3

if ! docker exec sse-nginx nginx -t >/dev/null 2>&1; then
    bad "nginx 설정 문법 오류"
    docker exec sse-nginx nginx -t 2>&1 | sed 's/^/     /'
    exit 1
fi
ok "nginx 설정 문법 정상 (저장소의 frontend/nginx.conf)"

# テンプレートが実際に置換されたか — ${GATEWAY_URL} が残っているとプロキシが動作しない。
if docker exec sse-nginx grep -q 'GATEWAY_URL' /etc/nginx/conf.d/default.conf 2>/dev/null; then
    bad "envsubst 치환이 되지 않았다 — \${GATEWAY_URL} 이 그대로 남아 있다"
else
    ok "envsubst 치환 완료"
fi

# nginx 自体の変数が生き残ったか — フィルタがないと \$host まで消される。
if docker exec sse-nginx grep -qE 'proxy_set_header +Host +\$host' /etc/nginx/conf.d/default.conf 2>/dev/null; then
    ok "nginx 자체 변수(\$host)가 보존됨 — ENVSUBST_FILTER 가 동작한다"
else
    bad "nginx 자체 변수가 치환돼 사라졌다 — NGINX_ENVSUBST_FILTER 를 확인하세요"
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

echo "도착 시각 측정 (오리진은 1초 간격으로 보낸다)"
start="$(date +%s.%N)"
measure "http://localhost:18081/sse/notifications" "$WORK/timed.txt"

data_times=$(awk '/data:/ {print $1}' "$WORK/timed.txt")
count=$(wc -l <<<"$data_times" | tr -d ' ')

if [[ "$count" -lt 5 ]]; then
    bad "이벤트를 5건 받지 못했다 (받은 수: $count)"
    sed 's/^/     /' "$WORK/timed.txt" | head -10
else
    ok "이벤트 5건 수신"

    first="$(head -1 <<<"$data_times")"
    last="$(tail -1 <<<"$data_times")"
    first_delay="$(awk -v a="$first" -v b="$start" 'BEGIN{printf "%.2f", a-b}')"
    span="$(awk -v a="$last" -v b="$first" 'BEGIN{printf "%.2f", a-b}')"

    echo "     첫 이벤트까지: ${first_delay}초 · 첫~마지막 간격: ${span}초"

    # バッファリングされると最初のイベントがストリーム終了(約5秒)の時点になってやっと届く。
    if awk -v d="$first_delay" 'BEGIN{exit !(d < 2.5)}'; then
        ok "첫 이벤트가 즉시 도착 (${first_delay}초) — 버퍼링되지 않는다"
    else
        bad "첫 이벤트가 ${first_delay}초 뒤에 도착 — 버퍼링되고 있다"
    fi

    # イベントが時間にわたって散らばっていなければならない。一度に届くと span が 0 に近い。
    if awk -v s="$span" 'BEGIN{exit !(s > 2.5)}'; then
        ok "이벤트가 시간에 걸쳐 도착 (${span}초) — 한꺼번에 쏟아지지 않는다"
    else
        bad "이벤트가 ${span}초 안에 몰려 도착 — 버퍼에 모였다가 한 번에 나온 것이다"
    fi
fi
echo

# ── ④ 対照群: このテストは失敗を実際に捕まえるか ──────────────────────────────
# バッファリングを有効にした設定で同じ測定をする。ここで通ってしまうと上の通過は意味がない。
echo "대조군 — gzip 을 적용하면 이 테스트가 실패를 잡아내는가"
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
    ok "gzip 설정에서는 이벤트가 아예 도착하지 않았다 — 테스트가 차이를 잡아낸다"
else
    bfirst="$(head -1 <<<"$btimes")"
    bdelay="$(awk -v a="$bfirst" -v b="$start2" 'BEGIN{printf "%.2f", a-b}')"
    echo "     gzip 설정의 첫 이벤트까지: ${bdelay}초"
    if awk -v d="$bdelay" 'BEGIN{exit !(d > 2.5)}'; then
        ok "gzip 설정에서는 ${bdelay}초 지연 — 이 테스트가 차이를 잡아낸다"
    else
        bad "gzip 을 적용했는데도 즉시 도착했다 — 이 테스트는 실패를 잡아내지 못한다"
    fi
fi
echo

echo "════════════════════════════════════════════════════════════"
echo " 통과 $pass · 실패 $fail"
if [[ "$fail" -eq 0 ]]; then
    echo " ✅ nginx 를 통과하는 SSE 가 실제로 스트리밍된다"
else
    echo " ❌ SSE 가 정상 동작하지 않는다"
fi
echo "════════════════════════════════════════════════════════════"
exit $(( fail > 0 ? 1 : 0 ))
