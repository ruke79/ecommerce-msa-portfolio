#!/usr/bin/env bash
# 警報の受信チャネル設定 + **実際に届くことの証明**。
#
# なぜ必要か
# -----------
# このリポジトリには警報ルールが9種あり、発火まで実測した(docs/12)。ところが受信チャネルが
# プレースホルダーのコメントだったので**警報がどこにも行っていなかった。** ダッシュボードは緑でルールも
# よく回るが、明け方にサービスが落ちても誰も気づかない。最も悪い種類の「設定済みに見える
# 未設定」だ。
#
# このスクリプトがやること:
#   ① Webhook URL をコミットされないファイルに書く(URL 自体が認証手段なので設定ではなく秘密だ)
#   ② k8s を使うなら同じ値で Secret を作る
#   ③ Alertmanager の設定を再読み込みし、文法を検証する
#   ④ **テスト警報を実際に押し込んで**チャネルに届くかを確認する — これが核心だ。
#      設定ファイルがもっともらしいことと、通知が届くことは別の問題だ。
#
# チャネルは Discord だ(2026-10-20 — observability/alertmanager.yml の discord_configs、Alertmanager 0.28+)。
# Discord: サーバー設定 → 連携サービス → ウェブフック → 新しいウェブフック → チャネルを選ぶ →「ウェブフック URL をコピー」。
#
# 使い方 — アドレスをコマンドラインに書かない(シェル履歴 · ps に残る)。空にしておくと尋ねる(入力は画面に表示されない):
#   sudo ./ops/17-configure-alert-receivers.sh          # root でないと秘密ファイルを Alertmanager(uid 65534)が読めるようにできない
#   (warning チャネルを別にするなら二つ目の質問に別のアドレス、同じチャネルなら Enter)
#
#   MODE=verify ./ops/17-configure-alert-receivers.sh      # 設定だけを点検 (URL 不要)
#   MODE=test   ./ops/17-configure-alert-receivers.sh      # テスト警報を発射
#   K8S=1 NAMESPACE=observability ./ops/17-configure-alert-receivers.sh   # Secret も作成

set -euo pipefail

MODE="${MODE:-configure}"
ALERTMANAGER_URL="${ALERTMANAGER_URL:-http://localhost:9093}"
SECRET_DIR="${SECRET_DIR:-observability/secrets}"
K8S="${K8S:-0}"
NAMESPACE="${NAMESPACE:-observability}"
# prom/alertmanager コンテナが動く UID。シークレットファイルを読めなければならない。
ALERTMANAGER_UID="${ALERTMANAGER_UID:-65534}"
CURL_OPTS=(-sS --max-time 10)
[[ "${INSECURE:-0}" == "1" ]] && CURL_OPTS+=(-k)

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

pass=0; fail=0
ok()   { echo "  ✅ $*"; pass=$((pass+1)); }
bad()  { echo "  ❌ $*"; fail=$((fail+1)); }
note() { echo "     $*"; }

echo "════════════════════════════════════════════════════════════"
echo " 경보 수신 채널 — 모드: $MODE"
echo "════════════════════════════════════════════════════════════"
echo

# ── ① Webhook URL をファイルに ─────────────────────────────────────────────────
if [[ "$MODE" == "configure" ]]; then
    if [[ -z "${WEBHOOK_CRITICAL:-}" && -t 0 ]]; then
        read -rsp "  critical 채널의 Discord 웹후크 URL: " WEBHOOK_CRITICAL; echo
        read -rsp "  warning 채널의 Discord 웹후크 URL (같으면 Enter): " WEBHOOK_WARNING; echo
    fi
    if [[ -z "${WEBHOOK_CRITICAL:-}" ]]; then
        echo "ERROR: WEBHOOK_CRITICAL 이 필요합니다 — 터미널에서 실행하면 묻습니다." >&2
        exit 2
    fi
    WEBHOOK_WARNING="${WEBHOOK_WARNING:-$WEBHOOK_CRITICAL}"

    # 🔒 アドレス自体が秘密だ — 長さ · 先頭部分だけを出力する。
    # 🐛 2026-10-20 より前は Slack のアドレスを例に挙げていたが、受信設定が webhook_configs(Alertmanager JSON)だったので Slack · Discord が形式で拒否した。
    for url in "$WEBHOOK_CRITICAL" "$WEBHOOK_WARNING"; do
        if [[ ! "$url" =~ ^https://(discord|discordapp)\.com/api/webhooks/[0-9]+/[A-Za-z0-9_-]+$ ]]; then
            echo "ERROR: Discord 웹후크 URL 형식이 아닙니다(길이 ${#url}, 앞부분 '${url:0:30}')" >&2
            # 例のアドレスを文字どおりには書かない — 秘密スキャン(ops/20)がウェブフックのアドレスとして検出する
            echo "       Discord 의 '웹후크 URL 복사' 그대로(api/webhooks/<숫자>/<토큰>) — 뒤에 /slack · ?wait= 를 붙이지 않습니다." >&2
            exit 2
        fi
    done

    mkdir -p "$SECRET_DIR"
    if [[ ! -w "$SECRET_DIR" ]]; then
        # Docker が存在しないディレクトリを root 所有で作ってしまった場合(本番 2026-09-24)
        echo "ERROR: $SECRET_DIR 에 쓸 수 없습니다(소유자 $(stat -c %U "$SECRET_DIR")) — sudo 로 다시 실행하세요." >&2
        exit 2
    fi
    printf '%s' "$WEBHOOK_CRITICAL" > "$SECRET_DIR/webhook-url-critical"
    printf '%s' "$WEBHOOK_WARNING"  > "$SECRET_DIR/webhook-url-warning"

    # ⚠️ 権限を 600 にすると**コンテナが読めない。** prom/alertmanager イメージは
    #    nobody(65534)で動くからだ。最初このスクリプトをそう作ったところ、設定点検は
    #    すべて緑なのに配信だけが静かに失敗していた:
    #      "notify retry canceled ... open /etc/alertmanager/secrets/...: permission denied"
    #    そこでグループ読み取り(640)を与え、コンテナの UID を所有者に指定する。それでも
    #    world-readable ではない。k8s では Secret がこの問題を代わりに処理する。
    chmod 640 "$SECRET_DIR"/webhook-url-*
    if [[ "$(id -u)" == "0" ]]; then
        chown "$ALERTMANAGER_UID:$ALERTMANAGER_UID" "$SECRET_DIR"/webhook-url-* 2>/dev/null || true
        ok "웹후크 URL 을 $SECRET_DIR/ 에 기록 (640, uid $ALERTMANAGER_UID — critical 길이 ${#WEBHOOK_CRITICAL})"
    else
        bad "root 가 아니라 소유자를 uid $ALERTMANAGER_UID 로 바꾸지 못했다 — Alertmanager 가 읽지 못한다(permission denied)"
        note "sudo chown $ALERTMANAGER_UID:$ALERTMANAGER_UID $SECRET_DIR/webhook-url-*  또는 sudo 로 다시 실행"
    fi

    # gitignore の安全装置。値がコミットされるとチャネルが公開されるのと同じだ。
    if git -C "$ROOT" check-ignore -q "$SECRET_DIR/webhook-url-critical" 2>/dev/null; then
        ok "$SECRET_DIR/ 가 gitignore 되어 있다"
    else
        bad "$SECRET_DIR/ 가 gitignore 되지 않았다 — 커밋되면 채널이 공개된다"
        note ".gitignore 에 'observability/secrets/' 를 추가하세요"
    fi

    if [[ "$K8S" == "1" ]]; then
        command -v kubectl >/dev/null || { echo "ERROR: kubectl 이 필요합니다" >&2; exit 2; }
        kubectl create secret generic alertmanager-secrets \
            --namespace "$NAMESPACE" \
            --from-file="webhook-url-critical=$SECRET_DIR/webhook-url-critical" \
            --from-file="webhook-url-warning=$SECRET_DIR/webhook-url-warning" \
            --dry-run=client -o yaml | kubectl apply -f -
        ok "k8s Secret alertmanager-secrets 를 $NAMESPACE 에 적용"
    fi
    echo
fi

# ── ② 設定状態の点検 ─────────────────────────────────────────────────────────
echo "설정 점검"

if [[ -s "$SECRET_DIR/webhook-url-critical" ]]; then
    ok "critical 채널 파일 존재"
else
    bad "critical 채널이 설정되지 않았다 — 서비스 다운·백업 정지 경보가 아무 데도 가지 않는다"
fi
if [[ -s "$SECRET_DIR/webhook-url-warning" ]]; then
    ok "warning 채널 파일 존재"
else
    bad "warning 채널이 설정되지 않았다"
fi

# 以前の状態(コメントアウトされたプレースホルダー)に戻っていないかを見る。
if grep -qE '^\s*#.*hooks\.slack\.com/services/XXX' observability/alertmanager.yml 2>/dev/null; then
    bad "alertmanager.yml 이 플레이스홀더 주석 상태다"
fi
if grep -q 'url_file:' observability/alertmanager.yml; then
    ok "alertmanager.yml 이 URL 을 파일에서 읽는다 (값이 커밋되지 않는다)"
else
    bad "alertmanager.yml 에 url_file 이 없다 — URL 이 설정에 직접 박혀 있지 않은지 확인하세요"
fi

# 実行中なら Alertmanager 自身に問い合わせる。
if curl "${CURL_OPTS[@]}" -o /dev/null "$ALERTMANAGER_URL/-/healthy" 2>/dev/null; then
    ok "Alertmanager 응답 ($ALERTMANAGER_URL)"

    # 設定を読み直させ、受け入れられたかを確認する。
    if curl "${CURL_OPTS[@]}" -X POST -o /dev/null -w '' "$ALERTMANAGER_URL/-/reload" 2>/dev/null; then
        ok "설정 재적재 요청 성공"
    fi

    receivers="$(curl "${CURL_OPTS[@]}" "$ALERTMANAGER_URL/api/v2/receivers" 2>/dev/null || echo '')"
    if grep -q 'critical' <<<"$receivers" && grep -q 'warning' <<<"$receivers"; then
        ok "리시버 등록 확인: critical, warning"
    else
        bad "리시버가 등록되지 않았다 (응답: ${receivers:-없음})"
        note "url_file 이 가리키는 파일이 컨테이너 안에 마운트됐는지 확인하세요"
    fi
else
    note "Alertmanager 가 응답하지 않아 런타임 점검은 건너뜁니다 ($ALERTMANAGER_URL)"
    note "docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d alertmanager"
fi
echo

# ── ③ 実際の到達試験 ─────────────────────────────────────────────────────────
if [[ "$MODE" == "test" || "$MODE" == "configure" ]]; then
    echo "도달 시험 — 테스트 경보를 실제로 밀어 넣는다"

    if ! curl "${CURL_OPTS[@]}" -o /dev/null "$ALERTMANAGER_URL/-/healthy" 2>/dev/null; then
        note "Alertmanager 가 없어 건너뜁니다"
    else
        # 短く終わるよう endsAt を近い未来にする — 残って通知が送られ続けると困る。
        ends="$(date -u -d '+2 minutes' '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null \
                || date -u -v+2M '+%Y-%m-%dT%H:%M:%SZ')"
        # 回ごとに違うラベル — 🐛 2026-10-20 本番: 同じラベル(service=ops-17)の二回目の試験は一回目と同じ警報にまとめられ、
        #    repeat_interval(30分)内なので再送されなかった(「配信の試み自体がなかった」)。グループキー(alertname · service)が新しければ group_wait の後すぐ送られる。
        run_id="$(date -u +%Y%m%dT%H%M%SZ)"
        payload=$(cat <<JSON
[{
  "labels": {
    "alertname": "AlertPipelineTest",
    "severity": "critical",
    "service": "ops-17-$run_id"
  },
  "annotations": {
    "summary": "경보 전달 경로 시험 — 이 메시지가 보이면 채널이 살아 있습니다",
    "description": "ops/17-configure-alert-receivers.sh 가 발사했습니다. 2분 뒤 자동 해소됩니다."
  },
  "endsAt": "$ends"
}]
JSON
)
        # 配信メトリクスは Alertmanager が起動してからの累積だ — この試験の前の値を基準に差分だけを見る。
        # 🐛 2026-10-20 本番: アドレスファイルを作る前に Alertmanager を新しく起動したため、すでに鳴っていた警報4件が失敗として積もり、
        #    試験警報は Discord に届いたのに累積の失敗数のせいで「配信失敗」と判定した。
        discord_counts() {   # 「試行 失敗」 — 再起動後の累積
            local m; m="$(curl "${CURL_OPTS[@]}" "$ALERTMANAGER_URL/metrics" 2>/dev/null || echo '')"
            awk '/^alertmanager_notifications_total\{.*integration="discord"/ {t+=$NF}
                 /^alertmanager_notifications_failed_total\{.*integration="discord"/ {f+=$NF}
                 END {printf "%d %d", t+0, f+0}' <<<"$m"
        }
        read -r base_total base_failed <<<"$(discord_counts)"
        if [[ "$base_failed" -gt 0 ]]; then
            note "이 시험 전에 쌓인 전달 실패 ${base_failed}건(시도 ${base_total}) — 판정에서 뺀다(주소 파일이 생기기 전의 것일 수 있다)"
        fi

        if curl "${CURL_OPTS[@]}" -X POST -H 'Content-Type: application/json' \
                -d "$payload" -o /dev/null "$ALERTMANAGER_URL/api/v2/alerts"; then
            ok "테스트 경보 전송"
        else
            bad "테스트 경보 전송 실패"
        fi

        sleep 3
        active="$(curl "${CURL_OPTS[@]}" "$ALERTMANAGER_URL/api/v2/alerts" 2>/dev/null || echo '')"
        if grep -q 'AlertPipelineTest' <<<"$active"; then
            ok "Alertmanager 가 경보를 수용했다"
        else
            bad "경보가 활성 목록에 없다"
        fi

        # ⚠️ ここで止まってはいけない。「受け入れられた」と「配信された」は別の話だ — 実際にこのスクリプトを
        # 最初に回したとき、上の検査はすべて通ったのに Webhook は permission denied で失敗していた。
        # Alertmanager 自身のメトリクスで配信の成功/失敗を確認する。チャネルにアクセスする必要がない。
        echo "     전달 결과를 기다리는 중 (critical group_wait 10s)..."
        delivered=0; failed=0
        for _ in $(seq 1 12); do
            sleep 5
            read -r now_total now_failed <<<"$(discord_counts)"
            delivered=$((now_total - base_total)); failed=$((now_failed - base_failed))
            [[ "$delivered" -gt 0 ]] && break
        done

        if [[ "$delivered" -gt 0 && "$failed" -eq 0 ]]; then
            ok "Discord 전달 성공 (이 시험 동안 시도 $delivered · 실패 0) — 채널에 '경보 전달 경로 시험' 이 보여야 한다"
        elif [[ "$failed" -gt 0 ]]; then
            bad "Discord 전달 실패 (이 시험 동안 시도 $delivered · 실패 $failed)"
            note "Alertmanager 로그에 원인이 있습니다:"
            note "  docker logs alertmanager 2>&1 | grep 'Notify for alerts failed'"
            note "가장 흔한 원인 두 가지:"
            note "  · 시크릿 파일 권한 — 컨테이너는 uid $ALERTMANAGER_UID 로 돈다 (permission denied)"
            note "  · 웹훅 URL 이 틀렸거나 컨테이너 네트워크에서 닿지 않는다"
        else
            bad "전달 시도 자체가 없었다 — 라우팅이 리시버에 닿지 않는다"
        fi
    fi
    echo
fi

echo "════════════════════════════════════════════════════════════"
echo " 통과 $pass · 실패 $fail"
if [[ "$fail" -eq 0 ]]; then
    echo " ✅ 경보 전달 경로가 설정되었습니다"
else
    echo " ❌ 경보가 도달하지 않는 상태입니다 — 장애가 나도 아무도 모릅니다"
fi
echo "════════════════════════════════════════════════════════════"
exit $(( fail > 0 ? 1 : 0 ))
