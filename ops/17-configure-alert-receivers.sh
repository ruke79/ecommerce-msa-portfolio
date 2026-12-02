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
echo " 警報受信チャンネル — モード: $MODE"
echo "════════════════════════════════════════════════════════════"
echo

# ── ① Webhook URL をファイルに ─────────────────────────────────────────────────
if [[ "$MODE" == "configure" ]]; then
    if [[ -z "${WEBHOOK_CRITICAL:-}" && -t 0 ]]; then
        read -rsp "  critical チャンネルの Discord ウェブフック URL: " WEBHOOK_CRITICAL; echo
        read -rsp "  warning チャンネルの Discord ウェブフック URL (同じなら Enter): " WEBHOOK_WARNING; echo
    fi
    if [[ -z "${WEBHOOK_CRITICAL:-}" ]]; then
        echo "ERROR: WEBHOOK_CRITICAL が必要です — ターミナルで実行すると尋ねます。" >&2
        exit 2
    fi
    WEBHOOK_WARNING="${WEBHOOK_WARNING:-$WEBHOOK_CRITICAL}"

    # 🔒 アドレス自体が秘密だ — 長さ · 先頭部分だけを出力する。
    # 🐛 2026-10-20 より前は Slack のアドレスを例に挙げていたが、受信設定が webhook_configs(Alertmanager JSON)だったので Slack · Discord が形式で拒否した。
    for url in "$WEBHOOK_CRITICAL" "$WEBHOOK_WARNING"; do
        if [[ ! "$url" =~ ^https://(discord|discordapp)\.com/api/webhooks/[0-9]+/[A-Za-z0-9_-]+$ ]]; then
            echo "ERROR: Discord ウェブフック URL の形式ではありません(長さ ${#url}、先頭部分 '${url:0:30}')" >&2
            # 例のアドレスを文字どおりには書かない — 秘密スキャン(ops/20)がウェブフックのアドレスとして検出する
            echo "       Discord の「ウェブフックURLをコピー」そのまま(api/webhooks/<数字>/<トークン>) — 後ろに /slack · ?wait= を付けません。" >&2
            exit 2
        fi
    done

    mkdir -p "$SECRET_DIR"
    if [[ ! -w "$SECRET_DIR" ]]; then
        # Docker が存在しないディレクトリを root 所有で作ってしまった場合(本番 2026-09-24)
        echo "ERROR: $SECRET_DIR に書き込めません(所有者 $(stat -c %U "$SECRET_DIR")) — sudo で再実行してください。" >&2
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
        ok "ウェブフック URL を $SECRET_DIR/ に記録 (640, uid $ALERTMANAGER_UID — critical の長さ ${#WEBHOOK_CRITICAL})"
    else
        bad "root ではないので所有者を uid $ALERTMANAGER_UID に変更できなかった — Alertmanager が読めない(permission denied)"
        note "sudo chown $ALERTMANAGER_UID:$ALERTMANAGER_UID $SECRET_DIR/webhook-url-*  または sudo で再実行"
    fi

    # gitignore の安全装置。値がコミットされるとチャネルが公開されるのと同じだ。
    if git -C "$ROOT" check-ignore -q "$SECRET_DIR/webhook-url-critical" 2>/dev/null; then
        ok "$SECRET_DIR/ は gitignore されている"
    else
        bad "$SECRET_DIR/ が gitignore されていない — コミットされるとチャンネルが公開される"
        note ".gitignore に 'observability/secrets/' を追加してください"
    fi

    if [[ "$K8S" == "1" ]]; then
        command -v kubectl >/dev/null || { echo "ERROR: kubectl が必要です" >&2; exit 2; }
        kubectl create secret generic alertmanager-secrets \
            --namespace "$NAMESPACE" \
            --from-file="webhook-url-critical=$SECRET_DIR/webhook-url-critical" \
            --from-file="webhook-url-warning=$SECRET_DIR/webhook-url-warning" \
            --dry-run=client -o yaml | kubectl apply -f -
        ok "k8s Secret alertmanager-secrets を $NAMESPACE に適用"
    fi
    echo
fi

# ── ② 設定状態の点検 ─────────────────────────────────────────────────────────
echo "設定点検"

if [[ -s "$SECRET_DIR/webhook-url-critical" ]]; then
    ok "critical チャンネルファイルあり"
else
    bad "critical チャンネルが設定されていない — サービスダウン・バックアップ停止の警報がどこにも届かない"
fi
if [[ -s "$SECRET_DIR/webhook-url-warning" ]]; then
    ok "warning チャンネルファイルあり"
else
    bad "warning チャンネルが設定されていない"
fi

# 以前の状態(コメントアウトされたプレースホルダー)に戻っていないかを見る。
if grep -qE '^\s*#.*hooks\.slack\.com/services/XXX' observability/alertmanager.yml 2>/dev/null; then
    bad "alertmanager.yml がプレースホルダーのコメント状態だ"
fi
if grep -q 'url_file:' observability/alertmanager.yml; then
    ok "alertmanager.yml が URL をファイルから読む (値がコミットされない)"
else
    bad "alertmanager.yml に url_file がない — URL が設定に直接埋め込まれていないか確認してください"
fi

# 実行中なら Alertmanager 自身に問い合わせる。
if curl "${CURL_OPTS[@]}" -o /dev/null "$ALERTMANAGER_URL/-/healthy" 2>/dev/null; then
    ok "Alertmanager 応答 ($ALERTMANAGER_URL)"

    # 設定を読み直させ、受け入れられたかを確認する。
    if curl "${CURL_OPTS[@]}" -X POST -o /dev/null -w '' "$ALERTMANAGER_URL/-/reload" 2>/dev/null; then
        ok "設定再読み込みリクエスト成功"
    fi

    receivers="$(curl "${CURL_OPTS[@]}" "$ALERTMANAGER_URL/api/v2/receivers" 2>/dev/null || echo '')"
    if grep -q 'critical' <<<"$receivers" && grep -q 'warning' <<<"$receivers"; then
        ok "レシーバー登録確認: critical, warning"
    else
        bad "レシーバーが登録されていない (応答: ${receivers:-なし})"
        note "url_file が指すファイルがコンテナ内にマウントされているか確認してください"
    fi
else
    note "Alertmanager が応答しないのでランタイム点検はスキップします ($ALERTMANAGER_URL)"
    note "docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d alertmanager"
fi
echo

# ── ③ 実際の到達試験 ─────────────────────────────────────────────────────────
if [[ "$MODE" == "test" || "$MODE" == "configure" ]]; then
    echo "到達試験 — テスト警報を実際に送り込む"

    if ! curl "${CURL_OPTS[@]}" -o /dev/null "$ALERTMANAGER_URL/-/healthy" 2>/dev/null; then
        note "Alertmanager がないのでスキップします"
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
    "summary": "警報配信経路の試験 — このメッセージが見えればチャンネルは生きています",
    "description": "ops/17-configure-alert-receivers.sh が発報しました。2 分後に自動解消されます。"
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
            note "この試験の前に溜まった配信失敗 ${base_failed} 件(試行 ${base_total}) — 判定から除く(アドレスファイルができる前のものかもしれない)"
        fi

        if curl "${CURL_OPTS[@]}" -X POST -H 'Content-Type: application/json' \
                -d "$payload" -o /dev/null "$ALERTMANAGER_URL/api/v2/alerts"; then
            ok "テスト警報送信"
        else
            bad "テスト警報送信失敗"
        fi

        sleep 3
        active="$(curl "${CURL_OPTS[@]}" "$ALERTMANAGER_URL/api/v2/alerts" 2>/dev/null || echo '')"
        if grep -q 'AlertPipelineTest' <<<"$active"; then
            ok "Alertmanager が警報を受け付けた"
        else
            bad "警報がアクティブ一覧にない"
        fi

        # ⚠️ ここで止まってはいけない。「受け入れられた」と「配信された」は別の話だ — 実際にこのスクリプトを
        # 最初に回したとき、上の検査はすべて通ったのに Webhook は permission denied で失敗していた。
        # Alertmanager 自身のメトリクスで配信の成功/失敗を確認する。チャネルにアクセスする必要がない。
        echo "     配信結果を待機中 (critical group_wait 10s)..."
        delivered=0; failed=0
        for _ in $(seq 1 12); do
            sleep 5
            read -r now_total now_failed <<<"$(discord_counts)"
            delivered=$((now_total - base_total)); failed=$((now_failed - base_failed))
            [[ "$delivered" -gt 0 ]] && break
        done

        if [[ "$delivered" -gt 0 && "$failed" -eq 0 ]]; then
            ok "Discord 配信成功 (この試験中の試行 $delivered · 失敗 0) — チャンネルに「警報配信経路の試験」が見えるはずだ"
        elif [[ "$failed" -gt 0 ]]; then
            bad "Discord 配信失敗 (この試験中の試行 $delivered · 失敗 $failed)"
            note "Alertmanager のログに原因があります:"
            note "  docker logs alertmanager 2>&1 | grep 'Notify for alerts failed'"
            note "最もよくある原因二つ:"
            note "  · シークレットファイルの権限 — コンテナは uid $ALERTMANAGER_UID で動く (permission denied)"
            note "  · ウェブフック URL が間違っているか、コンテナネットワークから届かない"
        else
            bad "配信の試行自体がなかった — ルーティングがレシーバーに届かない"
        fi
    fi
    echo
fi

echo "════════════════════════════════════════════════════════════"
echo " 合格 $pass · 失敗 $fail"
if [[ "$fail" -eq 0 ]]; then
    echo " ✅ 警報配信経路が設定されました"
else
    echo " ❌ 警報が届かない状態です — 障害が起きても誰も気づきません"
fi
echo "════════════════════════════════════════════════════════════"
exit $(( fail > 0 ? 1 : 0 ))
