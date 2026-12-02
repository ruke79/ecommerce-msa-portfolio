#!/usr/bin/env bash
# 運用アクション 56 — DLT 再処理: DLT に隔離されたレコードを元のトピックへバイトそのままで入れ直す (docs/11 §3)
#
# 原因を直した後(イメージ配備 · データ修正)、そのレコードを再処理させる道だ。2026-10-22 の実習ゲームデイ
# (poison-message, docs/67 §9.2)で「文書だけを見て再処理」がコンソールツールではできなかった — 値を行単位の文字として扱い
# Avro(バイナリ)の値が壊れる。このスクリプトは ops/tools/DltReplay.java を Kafka Pod に入れ、その Pod の Java · kafka-clients
# で動かす(cp-kafka 7.6 = Java 11、単一ファイル実行) — この機械に Java · Kafka ツールがなくてもよい。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/56-dlt-replay.sh list order.DLT                 # パーティションごとに最近20件: 位置 · キー · サイズ · 元の位置 · 失敗したグループ · 例外
#   ./ops/56-dlt-replay.sh replay order.DLT 0 5           # 0番パーティションのオフセット 5 — 何を送るかを見せるだけ
#   ./ops/56-dlt-replay.sh replay order.DLT 0 5-9         # 5 ~ 9
#   APPLY=1 ./ops/56-dlt-replay.sh replay order.DLT 0 5   # 実際に送る
#
#   環境変数:
#     APPLY=1            送る(なければ見せるだけ)
#     TO=<トピック>          元のトピック(ヘッダ kafka_dlt-original-topic)の代わりにこのトピックへ
#     LIMIT=20           list のパーティションごとの件数
#     KAFKA_NS=kafka · KAFKA_DEPLOY=kafka   Kafka Pod(k8s/90-dev-infra)
#     KAFKA_EXEC="…"     その Pod の中でコマンドを動かす前置き(既定 kubectl -n $KAFKA_NS exec -i deploy/$KAFKA_DEPLOY --)
#     BOOTSTRAP=localhost:9092   Pod の中から見たブローカー
#
# ── 知っておくこと ──────────────────────────────────────────────────────
#
#   · 元のトピックの**すべてのコンシューマーグループ**が再び受け取る — 失敗したグループ(list の「グループ」)だけではない。例: order.DLT の決済リクエストを
#     入れ直すと notification · saga-projection ももう一度読む。このリポジトリのコンシューマーは eventId · 処理台帳で弾く
#     (docs/12 §2) — 新しいコンシューマーを作るならまずそれを確認する。
#   · 原因を直さずに入れると同じ位置に再び隔離される(list に「すでに一度入れ直したもの」と表示される)。
#   · 値は出力しない(個人情報)。DLT レコードは消さない — 保存期間(14日、docs/12)が過ぎれば消える。
#   · 同じレコードを二度送らないよう、送った位置(→ オフセット)を日誌に書く。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
TOOL="$HERE/tools/DltReplay.java"
KAFKA_NS="${KAFKA_NS:-kafka}"
KAFKA_DEPLOY="${KAFKA_DEPLOY:-kafka}"
read -r -a EXEC <<< "${KAFKA_EXEC:-kubectl -n $KAFKA_NS exec -i deploy/$KAFKA_DEPLOY --}"
BOOTSTRAP="${BOOTSTRAP:-localhost:9092}"
REMOTE=/tmp/DltReplay.java

die() { echo "✗ $*" >&2; exit 64; }

usage() { sed -n '/^# ── 사용/,/^# ── 알아/p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 64; }

run_tool() {
    [ -f "$TOOL" ] || die "도구가 없습니다: $TOOL"
    "${EXEC[@]}" sh -c "cat > $REMOTE" < "$TOOL" || die "Kafka 파드에 도구를 넣지 못했습니다 — ${EXEC[*]}"
    # tools-log4j: クライアントのログは警告だけ stderr へ(cp-kafka のツール設定) — 標準出力はこのツールの結果だけ
    "${EXEC[@]}" java -Dlog4j.configuration=file:/etc/kafka/tools-log4j.properties -cp '/usr/share/java/kafka/*' "$REMOTE" "$@"
}

ACTION="${1:-}"
case "$ACTION" in
list)
    [ -n "${2:-}" ] || usage
    run_tool list "$BOOTSTRAP" "$2" "${LIMIT:-20}" ;;
replay)
    [ -n "${2:-}" ] && [[ "${3:-}" =~ ^[0-9]+$ ]] && [[ "${4:-}" =~ ^[0-9]+(-[0-9]+)?$ ]] || usage
    case "$2" in *.DLT) ;; *) [ -n "${TO:-}" ] || die "DLT 토픽(….DLT)이 아닙니다: $2 — 정말이면 TO=<보낼 토픽>" ;; esac
    from="${4%%-*}"; to="${4##*-}"
    if [ "${APPLY:-0}" = "1" ]; then
        echo "▶ 보낸다: $2:$3 $from ~ $to → ${TO:-원래 토픽}"
    else
        echo "▶ 보이기만 한다(APPLY=1 이면 보낸다): $2:$3 $from ~ $to → ${TO:-원래 토픽}"
    fi
    run_tool replay "$BOOTSTRAP" "$2" "$3" "$from" "$to" "${APPLY:-0}" "${TO:--}"
    if [ "${APPLY:-0}" = "1" ]; then
        echo "  원래 토픽의 모든 컨슈머 그룹이 다시 받습니다 — 일지에 보낸 자리를 적으세요."
    fi ;;
*)
    usage ;;
esac
