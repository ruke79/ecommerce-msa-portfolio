#!/usr/bin/env bash
# 運用アクション ⑪ — DB ポートの外部公開点検 (docs/13 §1 チェックリスト 5 番の実行版)
#
# 背景: コネクタ JSON に DB ホスト名がコミットされていた。ファイルからは削除したが(docs/18 §6.1)
#       **git 履歴の公開は取り消せない** — そのアドレスを知る人はすでに存在すると仮定しなければならない。
#       残る問いは一つだけだ: 「そのホストの DB ポートが公衆網から開いているか?」
#
# ⚠️ このスクリプトは必ず**外部の視点**で実行して初めて意味がある。
#     - 社内網/VPN の中で動かすと「開いている」と出ても外部公開ではない場合があり、
#     - DB と同じホストで動かすと常に開いているように見える。
#     スマホのテザリング、自宅回線、無料のクラウドシェルなど、インフラの外のどこかで実行すること。
#
# 使い方:
#   DB_HOST=<そのホスト> ./ops/11-check-db-exposure.sh
#   DB_PORTS="5432,5435,27017,6379,9200,29092" ...   # 点検するポート一覧(既定値に全ストレージを含む)
#   TIMEOUT=5 ...
#
# 終了コード: 0 = すべて閉じている(良好)、1 = 1 つでも開いている(要対処)、2 = 判断不能
set -uo pipefail

DB_HOST="${DB_HOST:?DB_HOST 를 지정하세요 (git 이력에 노출됐던 그 호스트)}"
# このリポジトリが実際に使うストレージのポートすべてが既定値である。
# 公開事故は 1 つのポートで終わらない — 同じファイアウォールのミスは大抵隣のポートにもある。
DB_PORTS="${DB_PORTS:-5432,5435,27017,6379,9200,29092,8761}"
TIMEOUT="${TIMEOUT:-5}"

open=0; closed=0; unknown=0

echo ">>> 점검 대상: $DB_HOST  (외부 시점에서 실행 중인지 다시 확인하세요)"
echo ">>> 현재 위치의 공인 IP: $(curl -s --max-time 5 https://ifconfig.me 2>/dev/null || echo '확인 불가')"
echo

IFS=',' read -ra PORTS <<< "$DB_PORTS"
for port in "${PORTS[@]}"; do
    port="$(echo "$port" | tr -d '[:space:]')"
    # bash の /dev/tcp はどこにでもある。nc/nmap がなくても動く。
    if timeout "$TIMEOUT" bash -c "exec 3<>/dev/tcp/$DB_HOST/$port" 2>/dev/null; then
        exec 3<&- 3>&- 2>/dev/null
        echo "  🔴 $port  열려 있음 — 외부에서 TCP 연결이 성립합니다"
        open=$((open+1))
    else
        # 拒否(即時失敗)とタイムアウト(フィルタリング/ドロップ)を区別する必要はない — どちらも「閉じている」だ。
        echo "  ✅ $port  닫힘/필터링됨"
        closed=$((closed+1))
    fi
done

echo
if [ "$open" -gt 0 ]; then
    cat <<ACTION
결론: 🔴 ${open}개 포트가 공인망에 열려 있습니다.

지금 해야 할 일 (순서대로):
 1. 방화벽/보안그룹에서 해당 포트를 **차단하거나 허용 IP 를 화이트리스트로 제한**
    - 클라우드: 보안그룹 인바운드 규칙에서 0.0.0.0/0 제거
    - 자체 호스트: ufw deny <port> / iptables, 또는 라우터 포트포워딩 제거
 2. 차단 후 이 스크립트를 다시 돌려 닫혔는지 확인
 3. 그 포트가 열려 있던 기간의 DB 접속 로그 점검:
      PostgreSQL: log_connections=on 이었다면 pg_log 에서 낯선 IP 검색
 4. 아직 안 했다면 비밀번호 로테이션(ops/01) — 포트가 열려 있었다면 더는 선택이 아닙니다
ACTION
    exit 1
else
    echo "결론: ✅ 점검한 ${closed}개 포트 전부 외부에서 닫혀 있습니다."
    echo "      (단, 이 결과는 '지금, 이 위치에서' 의 사실입니다. 방화벽 변경 후에는 재점검하세요.)"
fi
