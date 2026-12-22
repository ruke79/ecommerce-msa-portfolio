#!/usr/bin/env bash
# 運用アクション 79 — k3s サーバーのデータストア(SQLite state.db)のバックアップ · 点検 · 復元の手順 (docs/132)
#
# クラスタは k3s サーバー 1 台(Ampere)で、その状態(すべてのマニフェスト · Secret · PVC がどのノードにあるか)は
# /var/lib/rancher/k3s/server/db/state.db の 1 ファイルである。これを失うとノード · ディスクが無事でもクラスタを作り直す
# ことになる(PVC と PV のつながりを手で戻す必要がある)。2026-12-22 までこのファイルのバックアップがなかった。
#
# サーバーは止めない — SQLite のオンラインバックアップ(python3 の sqlite3.backup)が書き込み中のファイルからも一時点のコピーを作る。
# ファイルを cp すると WAL(state.db-wal)にある最近の書き込みを逃すか、書きかけのページを持ってくる。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   sudo ./ops/79-k3s-datastore.sh backup              # k3s サーバーで — $BACKUP_DIR/k3s-<UTC 時刻>.tar.gz (state.db のコピー · token · バージョン)
#   sudo ./ops/79-k3s-datastore.sh check <ファイル>     # 整合性 · オブジェクト数(Namespace · Deployment · Secret · PVC · PV)
#   ./ops/79-k3s-datastore.sh restore-steps            # 復元の手順を見せる(何も実行しない)
#
#   環境変数:
#     K3S_DIR=/var/lib/rancher/k3s/server     k3s サーバーのディレクトリ
#     BACKUP_DIR=/var/backups/k3s             バックアップを置く場所(700 · ファイル 600)
#     KEEP=7                                  残すバックアップの数(古いものから消す)
#     PYTHON=python3                          sqlite3 モジュールがある Python
#
# ── 知っておくこと ──────────────────────────────────────────────────────
#
#   · バックアップファイルには**すべての Secret が平文(base64)で**入り、サーバートークンもある — 本番の秘密すべてと同じ。ノードの外へ移すときは
#     暗号化して移す(age — docs/132 §3)。このスクリプトはトークン · 値を出力しない。
#   · 同じノードにだけ置くと、そのノードを失うとき一緒に失う — バックアップの目的はノード外のコピーである。
#   · 内蔵 etcd(サーバー 3 台)に変えたら、このスクリプトではなく `k3s etcd-snapshot save` を使う — そのときは拒否する。
#   · 復元は同じ k3s のバージョン · 同じトークンで行う(トークンが違うとデータストア内の証明書の束を解けず、サーバーが起動しない)。
set -euo pipefail

K3S_DIR="${K3S_DIR:-/var/lib/rancher/k3s/server}"
BACKUP_DIR="${BACKUP_DIR:-/var/backups/k3s}"
KEEP="${KEEP:-7}"
PYTHON="${PYTHON:-python3}"

die() { echo "✗ $*" >&2; exit 64; }
usage() { sed -n '/^# ── 使い方/,/^# ── 知っておくこと/p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 64; }

need_python() {
    "$PYTHON" -c 'import sqlite3' 2>/dev/null || die "sqlite3 モジュールがある Python がありません: $PYTHON (PYTHON=… で指定)"
}

# コピー 1 つを点検する: 整合性 · 生きているキーの数 · 種類別の数。値は読まない。
inspect_db() {
    "$PYTHON" - "$1" <<'PY'
import sqlite3, sys
db = sqlite3.connect(sys.argv[1])
ok = db.execute("PRAGMA integrity_check").fetchone()[0]
print(f"  整合性        {ok}")
if ok != "ok":
    sys.exit(65)
# kine: キーごとに最大の id の行が今の値。deleted=1 なら消されたキー。
live = db.execute("""SELECT k.name FROM kine k
    JOIN (SELECT name, MAX(id) AS id FROM kine GROUP BY name) m ON m.id = k.id
    WHERE k.deleted = 0""").fetchall()
names = [r[0] for r in live]
print(f"  生きているキー  {len(names)}")
for label, prefix in [("Namespace", "/registry/namespaces/"), ("Deployment", "/registry/deployments/"),
                      ("StatefulSet", "/registry/statefulsets/"), ("Secret", "/registry/secrets/"),
                      ("PVC", "/registry/persistentvolumeclaims/"), ("PV", "/registry/persistentvolumes/"),
                      ("ノード", "/registry/minions/")]:
    print(f"  {label:<12}  {sum(1 for n in names if n.startswith(prefix))}")
PY
}

ACTION="${1:-}"
case "$ACTION" in
backup)
    DB="$K3S_DIR/db/state.db"
    [ -d "$K3S_DIR/db/etcd/member" ] && die "内蔵 etcd のデータストアです — 'k3s etcd-snapshot save' を使ってください($K3S_DIR/db/etcd/member)"
    [ -f "$DB" ] || die "k3s サーバーの SQLite データストアがありません: $DB (k3s サーバーのノードで sudo で実行)"
    [ -f "$K3S_DIR/token" ] || die "サーバートークンがありません: $K3S_DIR/token"
    [[ "$KEEP" =~ ^[1-9][0-9]*$ ]] || die "KEEP は 1 以上の整数: $KEEP"
    need_python
    install -d -m 700 "$BACKUP_DIR"
    STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
    WORK="$(mktemp -d "$BACKUP_DIR/.work-XXXXXX")"
    trap 'rm -rf "$WORK"' EXIT
    START=$(date +%s)
    "$PYTHON" - "$DB" "$WORK/state.db" <<'PY'
import sqlite3, sys
src = sqlite3.connect(sys.argv[1], timeout=30)
dst = sqlite3.connect(sys.argv[2])
src.backup(dst)          # 書き込み中でも一時点のコピー(WAL を含む)
dst.close(); src.close()
PY
    install -m 600 "$K3S_DIR/token" "$WORK/token"
    { echo "taken_utc=$STAMP"
      echo "k3s_version=$(k3s --version 2>/dev/null | head -1 || echo unknown)"
      echo "host=$(hostname)"
    } > "$WORK/meta.txt"
    echo "▶ コピーの点検"
    inspect_db "$WORK/state.db" || die "コピーの整合性の点検が失敗しました — 保存していません"
    OUT="$BACKUP_DIR/k3s-$STAMP.tar.gz"
    (umask 077; tar -C "$WORK" -czf "$OUT" state.db token meta.txt)
    chmod 600 "$OUT"
    echo "✓ $OUT ($(du -h "$OUT" | cut -f1), $(( $(date +%s) - START ))秒)"
    # 古いものから KEEP 個だけ残す
    mapfile -t ALL < <(ls -1 "$BACKUP_DIR"/k3s-*.tar.gz 2>/dev/null | sort)
    if [ "${#ALL[@]}" -gt "$KEEP" ]; then
        for old in "${ALL[@]:0:${#ALL[@]}-KEEP}"; do rm -f "$old"; echo "  削除(KEEP=$KEEP): $(basename "$old")"; done
    fi
    echo "⚠ このファイルにはすべての Secret とサーバートークンがあります — ノードの外へは暗号化して移してください(docs/132 §3)。" ;;
check)
    F="${2:-}"; [ -n "$F" ] || usage
    [ -f "$F" ] || die "ファイルがありません: $F"
    need_python
    WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
    tar -C "$WORK" -xzf "$F" state.db token meta.txt || die "バックアップの束ではありません(state.db · token · meta.txt): $F"
    [ -s "$WORK/token" ] || die "トークンが空です — このバックアップでは復元できません"
    sed 's/^/  /' "$WORK/meta.txt"
    inspect_db "$WORK/state.db" || die "整合性の点検に失敗: $F"
    echo "✓ 復元に使えます(トークンあり · 整合性 ok)" ;;
restore-steps)
    cat <<'EOF'
復元の手順(docs/132 §4 — 同じ k3s のバージョン · 同じトークン):
  1. 新しいサーバー(または戻したサーバー)に、バックアップの meta.txt と同じバージョンの k3s を入れるが、まだ起動しない
     (INSTALL_K3S_SKIP_START=true · 元と同じサーバーオプション — ops/23 のインストール行)。
  2. sudo systemctl stop k3s   # 動いていたら
  3. sudo install -d -m 700 /var/lib/rancher/k3s/server/db
     sudo tar -C /tmp/k3s-restore -xzf <バックアップ>      # 先に mkdir -m 700 /tmp/k3s-restore
     sudo install -m 600 /tmp/k3s-restore/state.db /var/lib/rancher/k3s/server/db/state.db
     sudo rm -f /var/lib/rancher/k3s/server/db/state.db-wal /var/lib/rancher/k3s/server/db/state.db-shm
     sudo install -m 600 /tmp/k3s-restore/token /var/lib/rancher/k3s/server/token
  4. sudo systemctl start k3s && kubectl get nodes
  5. サーバーのアドレスが変わったら、エージェントごとに /etc/systemd/system/k3s-agent.service.env の K3S_URL を直して再起動する。
  6. バックアップの後に変わったもの(その間のデプロイ · Secret 交換)を適用し直す — バックアップの時刻は meta.txt。
  7. sudo rm -rf /tmp/k3s-restore   # 秘密が入っている
EOF
    ;;
*) usage ;;
esac
