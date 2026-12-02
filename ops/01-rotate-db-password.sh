#!/usr/bin/env bash
# 運用アクション ① — DB パスワードのローテーション(docs/13 §1 ランブックの実行版)
#
# 背景: 以前のコミットで DB パスワードが平文で露出し、git 履歴に永久に残っている。
#       ファイルから消したのは再発防止にすぎない — 唯一の実質的な解決はこのローテーションである。
#
# 使い方:
#   PGHOST=<DBホスト> PGPORT=5435 PGADMIN_USER=postgres TARGET_ROLE=product \
#     ./ops/01-rotate-db-password.sh
#   (新しいパスワードはプロンプトで安全に入力する。NEW_PASSWORD env でも注入できる)
#   DRY_RUN=1  → 実際には変更せず、実行するコマンドだけ出力
set -euo pipefail

PGHOST="${PGHOST:?PGHOST を指定してください (例: localhost)}"
PGPORT="${PGPORT:-5435}"
PGADMIN_USER="${PGADMIN_USER:-postgres}"
TARGET_ROLE="${TARGET_ROLE:-product}"
DRY_RUN="${DRY_RUN:-0}"

if [ -z "${NEW_PASSWORD:-}" ]; then
    read -r -s -p "新しいパスワード($TARGET_ROLE): " NEW_PASSWORD; echo
    read -r -s -p "再入力: " NEW_PASSWORD2; echo
    [ "$NEW_PASSWORD" = "$NEW_PASSWORD2" ] || { echo "ERROR: パスワード不一致"; exit 1; }
fi
[ ${#NEW_PASSWORD} -ge 12 ] || { echo "ERROR: 12 文字以上を推奨します"; exit 1; }

echo ">>> 対象: role '$TARGET_ROLE' @ $PGHOST:$PGPORT"
if [ "$DRY_RUN" = "1" ]; then
    echo "[DRY_RUN] psql -h $PGHOST -p $PGPORT -U $PGADMIN_USER -c \"ALTER ROLE $TARGET_ROLE WITH PASSWORD '****'\""
else
    read -r -p "本当にローテーションしますか? サービス再起動まで認証失敗が発生します (yes を入力): " ok
    [ "$ok" = "yes" ] || { echo "キャンセルしました"; exit 1; }
    # :'var' バインディングでシェルエスケープ/SQL インジェクションなしに安全に渡す。
    # ⚠️ SQL は stdin で渡す — psql の -v 変数置換は stdin/-f で読むスクリプトでのみ
    # 動作し、-c のコマンド文字列では動作しない(-c で書くとリテラルの ':' のまま残り
    # 'syntax error at or near ":"' になる。コンテナのリハーサルで実際に捕まったバグである)。
    psql -h "$PGHOST" -p "$PGPORT" -U "$PGADMIN_USER" -v ON_ERROR_STOP=1 \
         -v role="$TARGET_ROLE" -v pw="$NEW_PASSWORD" \
         <<< "ALTER ROLE :\"role\" WITH PASSWORD :'pw';"
    echo "OK: パスワード変更完了"
    # 新しいパスワードでログインを検証
    PGPASSWORD="$NEW_PASSWORD" psql -h "$PGHOST" -p "$PGPORT" -U "$TARGET_ROLE" -d postgres -tAc "SELECT 1" >/dev/null \
        && echo "OK: 新しいパスワードでのログイン検証成功"
fi

cat <<'CHECKLIST'

>>> 残りの伝播チェックリスト (順番に):
 1. 各サービスの環境変数 LOCAL_DB_PASSWORD を交換 (compose env / systemd / CI シークレット)
 2. k8s 使用時:  kubectl -n ecommerce create secret generic ecommerce-secrets \
                    --from-literal=LOCAL_DB_PASSWORD='<新しい値>' ... --dry-run=client -o yaml | kubectl apply -f -
                  その後 kubectl -n ecommerce rollout restart deploy
 3. Kafka Connect ワーカーの /etc/kafka-connect/secrets/connect-secrets.properties の db-password を交換
    → コネクタ再起動 (POST /connectors/<name>/restart)
 4. Redis が同じパスワードを使っていたなら(設定上 LOCAL_DB_PASSWORD を再利用) requirepass も一緒にローテーション
 5. リポジトリからはホスト名を外したが(コネクタ JSON → connect-secrets の db-host) **すでに公開された git
    履歴は戻せない。** その DB ホストが公衆網で 5435 ポートを開けていないか、ファイアウォール/セキュリティグループを
    必ず点検すること — ポートがインターネットに開いていれば、パスワードのローテーションは時間稼ぎにすぎない。
 6. (任意) MySQL 併用環境なら同じアカウントもローテーション
CHECKLIST
