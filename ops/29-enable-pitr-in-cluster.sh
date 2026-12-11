#!/usr/bin/env bash
# 運用アクション ㉙ — クラスター内の PostgreSQL を PITR 可能な状態にする
#
# ── なぜ ops/08 だけでは駄目か ──────────────────────────────────────────
#
# ops/08 は**サーバーと同じマシンで動くこと**を前提に書かれた。クラスター内の PostgreSQL
# (k8s/90-dev-infra.yaml)に対しては二つのことができない:
#
#   1. `archive_command` の宛先ディレクトリ。そのパスは **Pod の中**にある必要がある —
#      archive_command を実行するのはサーバーであってスクリプトではない。ホストで
#      mkdir してもサーバーはそのパスを知らない。
#
#   2. `pg_hba.conf` の replication 項目。pg_basebackup は通常の接続ではなく
#      **replication 接続**を使うが、initdb が作る既定の pg_hba にはローカル
#      (127.0.0.1/::1)の項目しかない。Pod の外から繋ぐとこう拒否される:
#
#        FATAL: no pg_hba.conf entry for replication connection from host "10.42.0.x"
#
#      これはファイルなので SQL(ALTER SYSTEM)では直せない。k8s/85-backup-cronjobs.yaml の
#      冒頭が「実際にこのマニフェストをコンテナで動かしてみて初めて確認した」と書いた
#      まさにその箇所である。
#
# そこでこのスクリプトは `kubectl exec` で **Pod の中から**その二つを処理する。
# バックアップ自体は依然 ops/08 が行う — ここで再実装しない。
#
# ── ⚠️ WAL アーカイブをどこに置くか ───────────────────────────────────────
#
# アーカイブは**専用 PVC**(`k8s/90` の `pg-wal-archive`、Pod の `/var/lib/postgresql/wal_archive`)に置く。
# 🐛 2026-11-29 までの版はそのパスをデータボリューム内と書いていたが、データ PVC は `/var/lib/postgresql/data`
# にしかマウントされない — そのパスは**コンテナのファイルシステム**なので、Pod が再起動するとアーカイブが丸ごと消えた(setup
# 自体が再起動を行う)。そのため setup · drill は ARCHIVE_DIR に PVC がマウントされていなければ何も変えない。
#
# 同じディスク(local-path)なので**災害復旧としては不十分**だ — ディスクを失うと元データとアーカイブが一緒に死ぬ
# (その場合はデータノードのスタンバイ · ノード外バックアップが受け持つ、docs/22 §2)。これが守るのは「ディスクは無事なのに
# データが間違っている」事故 — DROP · 誤った UPDATE を数分前に戻すことだ。
#
# WAL は gzip で保管する(archive_timeout で早めに閉じたセグメントは 16MB の大部分が 0 なのでよく縮む)。
# 整理は `k8s/90` の CronJob `wal-archive-prune`(毎日 04:20 UTC — 03:00 の base backup の後): 直近 KEEP_DAYS 日
# 以内の base backup のうち最も古いものが必要とする WAL だけを残す。その範囲に base backup が一つもなければ消さない。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
# 点検のみ(既定、何も変えない)
# 適用 + 再起動
# バックアップ CronJob(k8s/85)の適用 + postgres-backup · restore-drill の有効化
# クラスター内の時点復旧訓練(実習のみ — 本番は ALLOW_PROD=1)
#   ACTION=prune ./ops/29-enable-pitr-in-cluster.sh    # 整理 CronJob(k8s/90 の wal-archive-prune)のみ — claimName を主 DB の実際のアーカイブ PVC に
#
# ── ACTION=prune — 整理 CronJob は主 DB が使うアーカイブ PVC を見なければならない ──────
#
# 🐛 2026-12-08 主 DB を DB ノードへ移した後(docs/114 §4-6) アーカイブは pg-db-wal-archive に溜まるのに整理 CronJob は古い
# pg-wal-archive を見ていた — 新しいアーカイブは誰も消さず 20Gi を満たすと archive_command が失敗し pg_wal が
# ディスクを満たす。k8s/90 の postgres ブロックは本番に apply できないので(古いノード · 古い PVC) この動作がその CronJob 文書一つだけ
# 取り出し claimName を Deployment の実際のアーカイブ PVC に変えて適用する。check は両者が違えば失敗と数える。
#
# ── ACTION=cronjobs — バックアップ CronJob は常にこれで適用する ─────────────
#
# k8s/85 は postgres-backup · restore-drill を `suspend: true` で持っている(マネージド DB では成功しえないので
# 既定は無効 — ファイル冒頭)。そのため `kubectl patch … suspend:false` で有効にした後に誰かが `kubectl apply -f k8s/85…`
# をやり直すと**何の表示もなく再び無効になる** — 適用結果は 'configured' の一行だけで、バックアップはその日から止まる。
# この動作は「適用」と「有効化」を一つのコマンドにまとめる。有効にする前に pg_basebackup が拒否される原因(リモートの replication
# 項目がない)を確かめ、なければ何も変えない — 毎日 03:00 に静かに失敗するバックアップを有効にしない。
#   PG_NS=postgres PG_DEPLOY=postgres ARCHIVE_DIR=/var/lib/postgresql/wal_archive ...
# 再起動の確認プロンプトを省略
#
# 終了コード: 0 = PITR 準備完了、1 = 準備できていない(または失敗)
set -uo pipefail

ACTION="${ACTION:-check}"
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_SUPERUSER="${PG_SUPERUSER:-postgres}"
ARCHIVE_DIR="${ARCHIVE_DIR:-/var/lib/postgresql/wal_archive}"
ARCHIVE_TIMEOUT="${ARCHIVE_TIMEOUT:-300}"   # RPO の上限(秒) — 60 だと忙しい日はセグメントが毎分一つ(16MB)
PG_CONTAINER="${PG_CONTAINER:-postgres}"
PG_IMAGE="${PG_IMAGE:-mirror.gcr.io/postgres:16-alpine}"
ALLOW_PROD="${ALLOW_PROD:-0}"
DRILL_MAX_BYTES="${DRILL_MAX_BYTES:-16106127360}"   # 15GiB — drill の base backup(gzip) · 復旧 Pod の展開コピーが同じノードのディスクに収まる必要がある
DRILL_TIMEOUT="${DRILL_TIMEOUT:-3600}"              # 復旧 Pod を待つ上限(秒) — 実習の productdb 21GB は展開 · 再生に数十分
# Pod ネットワーク。replication を許可する帯域だ。既定は k3s の既定 Pod CIDR。
POD_CIDR="${POD_CIDR:-10.42.0.0/16}"
YES="${YES:-0}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP_NS="${APP_NS:-ecommerce}"

pass=0; fail=0
ok()   { echo "  ✅ $1"; pass=$((pass+1)); }
bad()  { echo "  ❌ $1"; fail=$((fail+1)); }
info() { echo "  ℹ️  $1"; }
warn() { echo "  ⚠️  $1" >&2; }
die()  { echo "ERROR: $1" >&2; exit 1; }

command -v kubectl >/dev/null || die "kubectl が必要です"

# Pod 内で psql を回す。-A -t で値だけを受け取る。
q() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- \
        psql -U "$PG_SUPERUSER" -At -c "$1" 2>/dev/null; }
sh_in() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- sh -c "$1"; }
# 変更する SQL — 失敗したら止める(🐛 2026-11-29 実習: Pod が Pending なのに q がエラーを飲み込み ALTER SYSTEM が ✅ と出た)
qx() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -At -v ON_ERROR_STOP=1 -c "$1" >/dev/null \
        || die "SQL 失敗: $1"; }
# 今の Pod が Ready で SQL に答えるか — 変更前に確かめる
pg_ready() { [ "$(q 'SELECT 1')" = "1" ]; }

kubectl -n "$PG_NS" get "deploy/$PG_DEPLOY" >/dev/null 2>&1 \
    || die "$PG_NS/$PG_DEPLOY が見つかりません (PG_NS·PG_DEPLOY で指定してください)"

# pg_hba.conf にループバック以外の replication 項目があるか — なければバックアップ Job の pg_basebackup が拒否される。
hba_allows_remote_replication() {
    sh_in "grep -qE '^host[[:space:]]+replication[[:space:]]' \"\$PGDATA/pg_hba.conf\" 2>/dev/null \
                && grep -E '^host[[:space:]]+replication[[:space:]]' \"\$PGDATA/pg_hba.conf\" \
                   | grep -qv '127.0.0.1\\|::1'" 2>/dev/null
}

# ARCHIVE_DIR に PVC がマウントされていればその claim 名を返す(Deployment 定義基準)。なければ 1。
archive_pvc() {
    local vol claim
    vol="$(kubectl -n "$PG_NS" get deploy "$PG_DEPLOY" -o jsonpath="{range .spec.template.spec.containers[?(@.name==\"$PG_CONTAINER\")].volumeMounts[?(@.mountPath==\"$ARCHIVE_DIR\")]}{.name}{end}" 2>/dev/null)"
    [ -n "$vol" ] || return 1
    claim="$(kubectl -n "$PG_NS" get deploy "$PG_DEPLOY" -o jsonpath="{.spec.template.spec.volumes[?(@.name==\"$vol\")].persistentVolumeClaim.claimName}" 2>/dev/null)"
    [ -n "$claim" ] || return 1
    echo "$claim"
}

# アーカイブコマンド — 同名が既にあれば**内容が同じときだけ**成功(サーバーが送った後、記録前に死ぬと同じファイルを
# 再送する — そのとき失敗するとその WAL で永久に止まり pg_wal がディスクを埋める)、違えば失敗(上書きしない)。
# 書き込みは .part にしてから mv — 書きかけのファイルが完成版の名前で残らないように。
archive_command_value() {
    echo "if [ -f $ARCHIVE_DIR/%f.gz ]; then gzip -cd $ARCHIVE_DIR/%f.gz | cmp -s - %p; else gzip -c %p > $ARCHIVE_DIR/%f.gz.part && mv $ARCHIVE_DIR/%f.gz.part $ARCHIVE_DIR/%f.gz; fi"
}

# ---------------------------------------------------------------- 点検

check() {
    echo "════ クラスタ内 PostgreSQL PITR 準備状態 ($PG_NS/$PG_DEPLOY) ════"

    local version wal_level archive_mode archive_command archive_timeout senders
    version="$(q 'SHOW server_version')"
    [ -n "$version" ] || die "psql に接続できませんでした — Pod が Ready か確認してください"
    info "server_version = $version"

    wal_level="$(q 'SHOW wal_level')"
    archive_mode="$(q 'SHOW archive_mode')"
    archive_command="$(q 'SHOW archive_command')"
    archive_timeout="$(q 'SHOW archive_timeout')"
    senders="$(q 'SHOW max_wal_senders')"

    # wal_level=minimal だと WAL に復旧用情報がまったく入らない — PITR 不可。
    case "$wal_level" in
        replica|logical) ok "wal_level = $wal_level" ;;
        *)               bad "wal_level = $wal_level (replica 以上でなければなりません)" ;;
    esac

    [ "$archive_mode" = "on" ] \
        && ok "archive_mode = on" \
        || bad "archive_mode = $archive_mode — WAL が保管されません"

    { [ -n "$archive_command" ] && [ "$archive_command" != "(disabled)" ]; } \
        && ok "archive_command = $archive_command" \
        || bad "archive_command が空です"

    # archive_timeout=0 だと WAL セグメント(16MB)が満杯になるまでアーカイブされない。
    # 閑散としたシステムでは数日かかることもあり、その分がそのまま RPO になる。
    [ "$archive_timeout" != "0" ] \
        && ok "archive_timeout = $archive_timeout (RPO 上限)" \
        || bad "archive_timeout = 0 — セグメントが埋まるまでアーカイブされません"

    [ "${senders:-0}" -ge 1 ] 2>/dev/null \
        && ok "max_wal_senders = $senders" \
        || bad "max_wal_senders = $senders — pg_basebackup が接続できません"

    # アーカイブが**黙って失敗**すると pg_wal が膨らみ、最終的にディスクがあふれる。
    # 失敗数は pg_stat_archiver が知っている。
    local failed last_failed
    failed="$(q 'SELECT failed_count FROM pg_stat_archiver')"
    last_failed="$(q "SELECT coalesce(last_failed_wal, '-') FROM pg_stat_archiver")"
    if [ -n "$failed" ] && [ "$failed" != "0" ]; then
        bad "アーカイブ失敗 $failed 件 (最後に失敗した WAL: ${last_failed:-?})"
    elif [ -n "$failed" ]; then
        ok "アーカイブ失敗 0 件"
    fi

    # pg_hba の replication 項目 — pg_basebackup がここで止まる。
    if hba_allows_remote_replication; then
        ok "pg_hba.conf にリモート replication の項目があります"
    else
        bad "pg_hba.conf にリモート replication の項目がありません — pg_basebackup が拒否されます"
    fi

    # アーカイブは PVC 上か — でなければ Pod が再起動したときに消える
    local claim
    if claim="$(archive_pvc)"; then
        ok "アーカイブ $ARCHIVE_DIR は PVC $claim"
    else
        bad "アーカイブ $ARCHIVE_DIR に PVC がマウントされていません — Pod が再作成されると消えます(k8s/90 の pg-wal-archive を先に適用)"
    fi

    # 整理 CronJob が同じ PVC を見ているか — 違えば新しいアーカイブは誰も消さない(ACTION=prune 冒頭)
    if [ -n "${claim:-}" ]; then
        local pclaim
        pclaim="$(kubectl -n "$PG_NS" get cronjob wal-archive-prune -o jsonpath='{.spec.jobTemplate.spec.template.spec.volumes[0].persistentVolumeClaim.claimName}' 2>/dev/null)"
        if [ -z "$pclaim" ]; then bad "整理 CronJob wal-archive-prune が無い — ACTION=prune $0"
        elif [ "$pclaim" != "$claim" ]; then bad "整理 CronJob は PVC $pclaim を見ている — アーカイブは $claim(新しいアーカイブを誰も消さない): ACTION=prune $0"
        else ok "整理 CronJob wal-archive-prune も PVC $claim"; fi
    fi

    # 最後のアーカイブが archive_timeout の数倍より古いとき — 停止か暇かを「アーカイブを待つ満杯のセグメント(.ready)」で分ける。
    # archive_timeout は書いたものがあるときだけセグメントを切り替え、暇な DB の小さな記録(スタンバイスナップショット · チェックポイント)では切り替えない — 書く位置が
    # セグメントの途中に留まったまま最後のアーカイブがいつまでも古くなる。🐛 2026-12-11 本番: 3,517秒 ❌ — 以前の判定(今の位置のファイル ≤ 最後のアーカイブ、
    # 2026-12-09 のセグメント境界だけを当てた)が暇を停止と見た。実際には 14:56 の後に満杯のセグメントが無く、15:55 の埋めの集中に
    # ちょうど追いついている瞬間だった(.ready 11 個 · 数秒後に 0)。停止 = 古い .ready がある(アーカイバがそれを越えられない)。
    local age ready ready_n ready_age
    age="$(q "SELECT coalesce(extract(epoch FROM now() - last_archived_time)::int, -1) FROM pg_stat_archiver")"
    if [ "$archive_mode" = "on" ] && [ -n "$age" ]; then
        if [ "$age" -lt 0 ]; then info "まだアーカイブされた WAL がありません — 有効にした直後なら archive_timeout(${ARCHIVE_TIMEOUT} 秒) 以内に最初の WAL が来る、その後もう一度 check"
        elif [ "$age" -gt $((ARCHIVE_TIMEOUT * 3)) ]; then
            ready="$(q "SELECT count(*) || ' ' || coalesce(extract(epoch FROM now() - min(modification))::int, -1) FROM pg_ls_archive_statusdir() WHERE name LIKE '%.ready'")"
            read -r ready_n ready_age <<<"$ready"
            if [ "${ready_n:-}" = "0" ]; then ok "最後のアーカイブ ${age}秒前 — 待っているセグメント 0(その後満杯のセグメントが無い — 書き込みが少ない、停止ではない)"
            elif [ -n "${ready_age:-}" ] && [ "$ready_age" -ge 0 ] && [ "$ready_age" -le $((ARCHIVE_TIMEOUT * 3)) ]; then
                ok "アーカイブが追いついている途中 — 待っているセグメント ${ready_n}個、最も古いもの ${ready_age}秒(書き込みの集中 — 停止ではない)"
            else bad "アーカイブが止まっている可能性がある — 待っているセグメント ${ready_n:-?}個、最も古いもの ${ready_age:-?}秒 · 最後のアーカイブ ${age}秒前(kubectl -n $PG_NS logs deploy/$PG_DEPLOY | grep -i archive)"; fi
        else ok "最後のアーカイブ ${age} 秒前"; fi
    fi

    # アーカイブディレクトリ
    if sh_in "test -d '$ARCHIVE_DIR' && test -w '$ARCHIVE_DIR'" 2>/dev/null; then
        local n
        n="$(sh_in "ls -1 '$ARCHIVE_DIR' 2>/dev/null | wc -l" 2>/dev/null | tr -d ' ')"
        ok "アーカイブディレクトリ $ARCHIVE_DIR (WAL ${n:-0} 個)"
    else
        bad "アーカイブディレクトリ $ARCHIVE_DIR がないか書き込めません"
    fi

    echo
    echo "  合格 $pass · 失敗 $fail"
    if [ "$fail" -gt 0 ]; then
        echo
        echo "  適用するには:  ACTION=setup $0"
        echo "  (wal_level·archive_mode の変更は **再起動** が必要です — このスクリプトが行います)"
        return 1
    fi
    echo
    echo "  次の段階:"
    echo "    1) バックアップ認証情報 Secret の作成 (k8s/85-backup-cronjobs.yaml の冒頭を参照)"
    echo "    2) kubectl -n ecommerce patch cronjob postgres-backup -p '{\"spec\":{\"suspend\":false}}'"
    echo "    3) 復元訓練:  ACTION=drill $0   (コンテナだけなら ./ops/09-restore-drill.sh)"
    return 0
}

# ---------------------------------------------------------------- 適用

setup() {
    echo "════ PITR 設定の適用 ($PG_NS/$PG_DEPLOY) ════"
    local claim
    claim="$(archive_pvc)" \
        || die "$ARCHIVE_DIR に PVC がマウントされていない — 何も変えていない。kubectl diff で先に見た後 kubectl apply -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=postgres — ⚠️ ただし主 DB を DB ノードへ移した後(ops/74 · 本番 2026-12-08~)は k8s/90 の postgres を apply しない(古いノード · 古い PVC = 古いデータに戻る): その時は kubectl -n $PG_NS get deploy $PG_DEPLOY -o yaml の wal-archive ボリュームを見る"
    ok "アーカイブ PVC: $claim"
    pg_ready || die "PostgreSQL が応答しません(Pod が Pending · 再起動中?) — 何も変えていません。kubectl -n $PG_NS get pods"
    warn "この作業は PostgreSQL の Pod を **再起動** します。その間すべてのサービスの DB 接続が切れます。"
    if [ "$YES" != "1" ]; then
        printf '  続けますか? [y/N] '
        read -r answer
        case "$answer" in y|Y|yes|YES) ;; *) echo "  取り消しました。"; exit 1 ;; esac
    fi

    # ① 設定。ALTER SYSTEM は postgresql.auto.conf に記録され再起動後も残る。
    #    archive_command は**失敗したら 0 以外のコード**を返す必要がある。成功したと
    #    偽ると PostgreSQL がその WAL を消してしまい、復旧はその地点で途切れる。
    #    `test ! -f` で上書きを防ぐのも同じ理由だ(既にあるファイルを上書きすると
    #    以前のアーカイブが黙って消える)。
    qx "ALTER SYSTEM SET wal_level = 'replica'"
    qx "ALTER SYSTEM SET archive_mode = 'on'"
    qx "ALTER SYSTEM SET archive_command = '$(archive_command_value)'"
    qx "ALTER SYSTEM SET archive_timeout = '${ARCHIVE_TIMEOUT}s'"
    qx "ALTER SYSTEM SET max_wal_senders = '10'"
    ok "ALTER SYSTEM 適用 (postgresql.auto.conf)"

    # ② pg_hba — ファイルなので SQL では直せない。重複追加を防いで追記する。
    sh_in "grep -q 'ops/29 PITR' \"\$PGDATA/pg_hba.conf\" || \
           printf '%s\n' '' '# ops/29 PITR — pg_basebackup 用 replication 接続' \
             'host replication all $POD_CIDR scram-sha-256' >> \"\$PGDATA/pg_hba.conf\"" \
        || die "pg_hba.conf を直せませんでした"
    ok "pg_hba.conf に replication 項目を追加 ($POD_CIDR)"

    # ③ 再起動。wal_level · archive_mode は reload では反映されない。
    echo "  ▶ Pod 再起動中…"
    kubectl -n "$PG_NS" rollout restart "deploy/$PG_DEPLOY" >/dev/null \
        || die "再起動に失敗しました"
    kubectl -n "$PG_NS" rollout status "deploy/$PG_DEPLOY" --timeout=300s >/dev/null \
        || die "再起動が終わりませんでした — kubectl -n $PG_NS get pods で確認してください"
    ok "再起動完了"

    # ④ アーカイブディレクトリ — 新しい Pod に PVC が実際に付いたか確かめ、サーバー(postgres ユーザー)が書けるようにする。
    sh_in "awk -v d='$ARCHIVE_DIR' '\$2==d{f=1} END{exit !f}' /proc/mounts && chown postgres:postgres '$ARCHIVE_DIR'" \
        || die "新しい Pod の $ARCHIVE_DIR がマウントではありません — archive_mode は有効になったのですぐに直してください(kubectl -n $PG_NS describe pod)"
    ok "アーカイブディレクトリ: $ARCHIVE_DIR (マウント)"

    echo
    pass=0; fail=0
    check
}

# ---------------------------------------------------------------- バックアップ CronJob

cronjobs() {
    echo "════ バックアップ CronJob の適用 + 有効化 ($APP_NS, k8s/85) ════"
    hba_allows_remote_replication \
        || die "pg_hba.conf にリモート replication の項目がありません — 有効にすると postgres-backup が毎日拒否されます。先に ACTION=setup (または docs/22 §2 の一行)"
    ok "pg_hba.conf にリモート replication の項目があります"

    kubectl apply -f "$ROOT/k8s/85-backup-cronjobs.yaml" || die "k8s/85 の適用に失敗しました"
    # マニフェストの suspend: true をこのクラスターでだけ反転する — 再適用するときもこの動作を使う(上の冒頭コメント)。
    local cj
    for cj in postgres-backup restore-drill; do
        kubectl -n "$APP_NS" patch cronjob "$cj" -p '{"spec":{"suspend":false}}' >/dev/null \
            || die "$cj を有効にできませんでした"
        ok "$cj 有効"
    done
    kubectl -n "$APP_NS" get cronjob
}

# ---------------------------------------------------------------- 時点復旧訓練(クラスター内)
#
# ops/09 はコンテナ一つで PITR を再現する。これは**このクラスターの実際のアーカイブ**で行う:
#   訓練 DB(pitr_drill)に 100 行 → base backup(-X none — WAL はアーカイブからのみ) → さらに 50 行 → 時刻 T → DROP TABLE(事故)
#   → WAL を押し出してアーカイブに届くまで待つ → 一時 Pod がアーカイブ PVC を読んで T へ復旧 → 150 行 · 事故後 0 を確認
# 本番 primary は訓練 DB を作って消すだけだ(復旧は一時 Pod の emptyDir で)。それでも既定は実習のみ —
# base backup がクラスター全体の大きさなので(実習の 1,000 万商品は数十 GB)DRILL_MAX_BYTES を超えると開始しない。
drill() {
    echo "════ 時点復旧の訓練 ($PG_NS/$PG_DEPLOY) ════"
    if [ "$ALLOW_PROD" != "1" ]; then
        kubectl get nodes -o name 2>/dev/null | grep -q 'server-node' \
            || die "実習クラスタ(server-node)ではありません — 本番で行うなら ALLOW_PROD=1(客の少ない時間に)"
    fi
    local claim
    claim="$(archive_pvc)" || die "$ARCHIVE_DIR に PVC がマウントされていません — 先に ACTION=setup"
    pg_ready || die "PostgreSQL が応答しません — kubectl -n $PG_NS get pods"
    [ "$(q 'SHOW archive_mode')" = "on" ] || die "archive_mode が無効です — 先に ACTION=setup"
    local size
    size="$(q 'SELECT sum(pg_database_size(datname))::bigint FROM pg_database')"
    [ -n "$size" ] || die "psql に接続できませんでした"
    [ "$size" -le "$DRILL_MAX_BYTES" ] \
        || die "クラスタのサイズ $((size / 1073741824))GiB > DRILL_MAX_BYTES — base backup がアーカイブ PVC を埋める(データを減らすか値を上げる)"
    info "クラスタのサイズ $((size / 1048576))MiB · アーカイブ PVC $claim"

    # 同時実行を防ぐ(2026-12-09 本番: 二つの端末で 1 分差で回し、後の実行が前の実行の訓練 DB を DROP · drill/ を rm -rf —
    # 前の実行の復旧ポッドが後の実行の base backup(T より遅く終了)を読み 'stop point is before consistent recovery point')。
    # 訓練 DB 名がロックだ — 事前に消さず CREATE のみ(既にあれば PostgreSQL がアトミックに拒否)、起動中の復旧ポッドも見る。
    local busy
    busy="$(kubectl -n "$PG_NS" get pods -l app=pitr-drill --field-selector=status.phase!=Succeeded,status.phase!=Failed -o name 2>/dev/null)"
    [ -z "$busy" ] || die "別の時点復旧訓練が実行中だ(復旧ポッド $(echo $busy)) — 終わった後にもう一度"
    qd() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -d pitr_drill -At -v ON_ERROR_STOP=1 -c "$1"; }
    kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -At -v ON_ERROR_STOP=1 -c "CREATE DATABASE pitr_drill" >/dev/null \
        || die "訓練 DB pitr_drill を作れなかった — 既にあれば別の訓練が実行中か(ps · pitr-drill ポッド) 前回の訓練が途切れて残ったもの: どちらでもなければ psql -c 'DROP DATABASE pitr_drill' の後にもう一度"
    qd "CREATE TABLE drill(id int PRIMARY KEY, phase text NOT NULL); INSERT INTO drill SELECT g, 'before-backup' FROM generate_series(1, 100) g" >/dev/null \
        || die "訓練テーブルを作れませんでした"
    ok "訓練 DB · 100 行"

    echo "  ▶ base backup(-X none — WAL はアーカイブからだけ来る) …"
    sh_in "rm -rf '$ARCHIVE_DIR/drill' && mkdir -p '$ARCHIVE_DIR/drill' && pg_basebackup -U '$PG_SUPERUSER' -D '$ARCHIVE_DIR/drill/base' -Ft -z -X none -c fast" \
        || die "base backup 失敗"
    ok "base backup → $ARCHIVE_DIR/drill/base"

    qd "INSERT INTO drill SELECT g, 'after-backup' FROM generate_series(101, 150) g" >/dev/null || die "行を追加できませんでした"
    local target seg
    target="$(q "SELECT now()::text")"
    sleep 2
    qd "DROP TABLE drill" >/dev/null || die "事故(DROP TABLE)を起こせませんでした"
    seg="$(q "SELECT pg_walfile_name(pg_current_wal_lsn())")"
    q "SELECT pg_switch_wal()" >/dev/null
    ok "目標時刻 T = $target · その後 DROP TABLE(WAL $seg)"

    local i last=""
    for i in $(seq 1 120); do
        last="$(q "SELECT coalesce(last_archived_wal, '') FROM pg_stat_archiver")"
        [ -n "$last" ] && [ ! "$last" \< "$seg" ] && break
        sleep 1
    done
    [ -n "$last" ] && [ ! "$last" \< "$seg" ] || die "事故を含む WAL($seg)が 120 秒以内にアーカイブされませんでした(最後 $last)"
    ok "アーカイブに到達(最後 $last)"

    # 復旧サーバーは primary より小さい値だと WAL 再生を止める(FATAL insufficient parameter settings —
    # 実習の primary はコマンドラインの -c max_connections=300 なので base backup の postgresql.conf にない、2026-11-29 最初の訓練)。
    local hot="" p v
    for p in max_connections max_worker_processes max_wal_senders max_prepared_transactions max_locks_per_transaction; do
        v="$(q "SHOW $p")"
        [ -n "$v" ] || die "primary の $p を読めませんでした"
        hot="$hot$p = $v
"
    done

    local pod="pitr-drill-$(date -u +%H%M%S)"
    echo "  ▶ 一時 Pod $pod がアーカイブで T まで復旧 …"
    kubectl -n "$PG_NS" apply -f - >/dev/null <<YAML || die "一時 Pod を作れませんでした"
apiVersion: v1
kind: Pod
metadata: { name: $pod, labels: { app: pitr-drill } }
spec:
  restartPolicy: Never
  tolerations:   # アーカイブ PVC があるノード(実習はテイントのあるデータノード、本番は DB ノード)
    - { key: ecommerce.io/data, operator: Exists, effect: NoSchedule }
    - { key: ecommerce.io/db, operator: Exists, effect: NoSchedule }
  containers:
    - name: restore
      image: $PG_IMAGE
      command: ["sh", "-c"]
      args:
        - |
          set -eu
          D=/restore/data; mkdir -p \$D
          tar -xzf $ARCHIVE_DIR/drill/base/base.tar.gz -C \$D
          chown -R postgres:postgres /restore; chmod 700 \$D
          cat >> \$D/postgresql.auto.conf <<'CONF'
          ssl = off
          archive_mode = off
          listen_addresses = ''
          restore_command = 'gunzip -c $ARCHIVE_DIR/%f.gz > %p'
          recovery_target_time = '$target'
          recovery_target_action = 'promote'
          CONF
          printf '%s' "\$HOT" >> \$D/postgresql.auto.conf
          sed -i 's/^ *//' \$D/postgresql.auto.conf
          touch \$D/recovery.signal
          s=\$(date +%s)
          su-exec postgres postgres -D \$D -k /tmp &
          P=\$!
          until [ "\$(su-exec postgres psql -h /tmp -U postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null)" = f ]; do
            kill -0 \$P 2>/dev/null || { echo "DRILL postgres が終了した — 上のログの FATAL"; exit 1; }
            sleep 1
          done
          echo "DRILL rto=\$((\$(date +%s) - s))"
          echo "DRILL rows=\$(su-exec postgres psql -h /tmp -U postgres -d pitr_drill -Atc 'select count(*) from drill') after=\$(su-exec postgres psql -h /tmp -U postgres -d pitr_drill -Atc "select count(*) from drill where phase='after-backup'")"
      env:
        - name: HOT
          value: |
$(printf '%s' "$hot" | sed 's/^/            /')
      volumeMounts:
        - { name: archive, mountPath: $ARCHIVE_DIR, readOnly: true }
        - { name: restore, mountPath: /restore }
      resources:
        requests: { cpu: 100m, memory: 256Mi }
        limits: { memory: 512Mi }
  volumes:
    - { name: archive, persistentVolumeClaim: { claimName: $claim, readOnly: true } }
    - { name: restore, emptyDir: {} }
YAML
    local phase=""
    for i in $(seq 1 $((DRILL_TIMEOUT / 5))); do
        phase="$(kubectl -n "$PG_NS" get pod "$pod" -o jsonpath='{.status.phase}' 2>/dev/null)"
        case "$phase" in Succeeded|Failed) break ;; esac
        sleep 5
    done
    info "一時 Pod $phase"
    local log rows after rto
    log="$(kubectl -n "$PG_NS" logs "pod/$pod" 2>/dev/null)"
    rows="$(echo "$log" | sed -n 's/^DRILL rows=\([0-9]*\) .*/\1/p')"
    after="$(echo "$log" | sed -n 's/^DRILL rows=.* after=\([0-9]*\)/\1/p')"
    rto="$(echo "$log" | sed -n 's/^DRILL rto=\([0-9]*\)/\1/p')"
    [ "$rows" = "150" ] && [ "$after" = "50" ] && ok "T に復旧: 150 行(バックアップ後の 50 行を含む) · 事故前のまま · RTO ${rto} 秒" \
        || { bad "復旧結果が違います(rows=${rows:-?} after=${after:-?}) — ログ: kubectl -n $PG_NS logs pod/$pod"
             echo "$log" | grep -E 'FATAL|DETAIL|HINT|DRILL' | tail -6 | sed 's/^/      /'; }

    # 後片付け — 失敗したら一時 Pod は残す(ログ用)
    q "DROP DATABASE IF EXISTS pitr_drill" >/dev/null
    sh_in "rm -rf '$ARCHIVE_DIR/drill'" >/dev/null 2>&1
    [ "$fail" -eq 0 ] && kubectl -n "$PG_NS" delete pod "$pod" --wait=false >/dev/null 2>&1
    echo
    echo "  合格 $pass · 失敗 $fail"
    [ "$fail" -eq 0 ]
}

# k8s/90 から CronJob wal-archive-prune 文書一つだけ取り出し claimName を変える(他の文書は出さない)。
prune_manifest() {
    awk -v RS='\n---\n' -v ORS='\n' '/\nkind: CronJob\nmetadata:\n  name: wal-archive-prune\n/' "$ROOT/k8s/90-dev-infra.yaml" \
        | sed -E "s/(persistentVolumeClaim: \{ claimName: )[a-z0-9-]+( \})/\1$1\2/"
}

prune() {
    echo "════ WAL アーカイブ整理 CronJob — 主 DB のアーカイブ PVC へ ($PG_NS) ════"
    local claim m got
    claim="$(archive_pvc)" || die "$ARCHIVE_DIR に PVC がマウントされていません — 先に ACTION=setup"
    m="$(prune_manifest "$claim")"
    [ "$(printf '%s\n' "$m" | grep -c '^kind: ')" = 1 ] && printf '%s\n' "$m" | grep -q "^  name: wal-archive-prune$" \
        || die "k8s/90 から wal-archive-prune 一つだけを取り出せなかった — 何も適用していない"
    printf '%s\n' "$m" | grep -q "claimName: $claim }" || die "claimName を $claim に変えられなかった"
    printf '%s\n' "$m" | kubectl apply -f - || die "適用に失敗した"
    got="$(kubectl -n "$PG_NS" get cronjob wal-archive-prune -o jsonpath='{.spec.jobTemplate.spec.template.spec.volumes[0].persistentVolumeClaim.claimName}')"
    [ "$got" = "$claim" ] || die "適用後の claimName が $got — 期待 $claim"
    ok "wal-archive-prune → PVC $claim (次回実行 04:20 UTC)"
}

case "$ACTION" in
    check)    check ;;
    setup)    setup ;;
    cronjobs) cronjobs ;;
    drill)    drill ;;
    prune)    prune ;;
    *)        die "ACTION は check · setup · cronjobs · drill · prune だ (受け取った値: $ACTION)" ;;
esac
