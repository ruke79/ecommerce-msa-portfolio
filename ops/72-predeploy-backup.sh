#!/usr/bin/env bash
# 運用アクション 72 — デプロイ前の手動バックアップを取る(docs/72 §3 の tmux 以降の手作業を一度に): PostgreSQL 物理(pg_basebackup) · 論理(pg_dumpall)
#                · MongoDB Atlas chat(mongodump) → ~/backups/pre-<V>-<UTC>/
#
# なぜ: 手で一行ずつ進めていた段階で事故が二つ起きた(docs/72 §3 2026-11-02) — ① `<版>` の山括弧がリダイレクトとして読まれ、名前の空のフォルダにダンプ 0 バイト
#     ② ストリームの切れた pg_dumpall が `idle in transaction` のまま 9 日残り、orders の表すべてに ACCESS SHARE を持っていた。このスクリプトは
#     段階ごとに結果を確かめ(exit · backup_label · `dump complete` · gzip -t · 残ったダンプセッション 0)、一つでもずれたらその場で止まる。
#
#   ./ops/72-predeploy-backup.sh check               # 事前点検だけ(書かない): tmux · バックアップ時間帯 · DB に届く · 残ったダンプセッション 0 · ディスク
#   ./ops/72-predeploy-backup.sh take latest         # V = ops/tools/latest-green.sh(ops/28 … latest が選ぶそのコミット — 推奨)
#   ./ops/72-predeploy-backup.sh take running        # V = いま本番で動いている版(gateway-server のイメージタグ — 戻す地点)
#   ./ops/72-predeploy-backup.sh take 7366de017278   # V を直接(12 桁の小文字 16 進のみ)
#   ./ops/72-predeploy-backup.sh verify [フォルダ]    # 取り終えたフォルダを再検査(既定: 最も新しい pre-*) — ノード外へ移す前 · 復元の前
#
# 守ること
#   · tmux(または screen)の中でのみ — 外なら拒否(ALLOW_NO_TMUX=1 で通す)。切れてもダンプは最後まで受け手を持つ
#   · バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC — postgres-backup 03:00 · mongo 04:00 · 月 05:00 復元訓練)は拒否
#   · 開始前に残ったダンプセッション(application_name pg_dump · pg_dumpall · pg_basebackup)があれば拒否 — まずそれを片付ける(下の案内)
#   · ディスクの空き ≥ DB サイズ × 0.5 + 2GiB(物理 gzip -1 ≈ 25% · 論理 gzip ≈ 7%、2026-12-14 実測 11.1G → 2.8G · 0.8G)
#   · 取っている間は隠しフォルダ .work-pre-…(ノード外の取得 · ops/63 は pre-* だけを見る — 取りかけを受け取ったり残したりしない)、
#     全部通ったら pre-<V>-<UTC> に名前を変える。失敗 · 中断(Ctrl-C)なら failed-pre-… で残し(消さない — 見てから消す)終了 1
#   · Mongo の一時 Pod は実行ごとに名前が違い(mongo-backup-<UTC>)、ラベル app=mongo-backup(出ていく接続のポリシー egress-mongo-atlas — Atlas 27017 のみ)、
#     どう終わっても消す(trap)
#   · 秘密は画面 · ファイルに出ない — PostgreSQL は Pod 内のローカル接続、Atlas のアドレスは Secret を一時 Pod の環境変数にだけ
#
# 結果フォルダ: pg-base.tar.gz(2026-12-14 より前のフォルダは無圧縮の pg-base.tar — verify は両方を見る) · pg-all.sql.gz · mongo.archive.gz · backup-info.txt(版 · 時刻 · サイズ · コレクションごとの文書数) · SHA256SUMS
# 次: ノード外の写しは保管マシンの取得(毎日)、整理は ops/63(ops/28 が本番デプロイ成功の後)。
#
# 環境変数: BACKUP_ROOT=~/backups · KUBECTL=kubectl · PG_NS=postgres · PG_DEPLOY=postgres · PG_USER=postgres · APP_NS=ecommerce
#            MONGO_IMAGE=mirror.gcr.io/mongo:7 · MONGO_SECRET=ecommerce-secrets · MONGO_KEY=SPRING_DATA_MONGODB_CLIENT · SKIP_MONGO=
#            ALLOW_NO_TMUX= · LATEST_GREEN=ops/tools/latest-green.sh · UTC_HHMM · NOW_UTC(試験が差し替える)
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-}"
BACKUP_ROOT="${BACKUP_ROOT:-$HOME/backups}"
KUBECTL="${KUBECTL:-kubectl}"
PG_NS="${PG_NS:-postgres}" PG_DEPLOY="${PG_DEPLOY:-postgres}" PG_USER="${PG_USER:-postgres}" APP_NS="${APP_NS:-ecommerce}"
MONGO_IMAGE="${MONGO_IMAGE:-mirror.gcr.io/mongo:7}"
MONGO_SECRET="${MONGO_SECRET:-ecommerce-secrets}" MONGO_KEY="${MONGO_KEY:-SPRING_DATA_MONGODB_CLIENT}"
LATEST_GREEN="${LATEST_GREEN:-$REPO/ops/tools/latest-green.sh}"
# バックアップ · 新イメージの後にも残すべきディスクの割合(%)とイメージ分(GiB) — 下の「ディスク圧迫の線」
DISK_RESERVE_PCT="${PREDEPLOY_DISK_RESERVE_PCT:-10}" IMAGE_MARGIN_GIB="${PREDEPLOY_IMAGE_MARGIN_GIB:-4}"
DUMP_SESSIONS_SQL="select count(*) from pg_stat_activity where application_name ~ '^pg_(dump|dumpall|basebackup)'"
DUMP_COMPLETE='-- PostgreSQL database cluster dump complete'
# 終了の印は最後の行ではない — 実際の pg_dumpall(16.15)は `-- … dump complete` の後に `--` · 空行で終わり, その前に `\unrestrict <キー>`
# (16.10 から)が来る. 🐛 2026-12-07 本番: 最後の行だけ比べて最後まで取れたダンプ(exit 0 0)を「途切れた」として拒否した(試験の偽物がその行で終わっていた).
dump_complete() { [ "$(zcat "$1" 2>/dev/null | tail -n 5 | grep -cxF -- "$DUMP_COMPLETE")" -ge 1 ]; }

die()  { printf '⛔ %s\n' "$*" >&2; exit 1; }
ok()   { printf '  ✅ %s\n' "$*"; }
step() { printf '\n>>> %s\n' "$*"; }

usage() { sed -n '11,15p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

psql_q() { "$KUBECTL" -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c postgres -- psql -U "$PG_USER" -tAX -c "$1"; }

dump_sessions() {
    local n
    n="$(psql_q "$DUMP_SESSIONS_SQL" | tr -d '[:space:]')" || return 1
    [[ "$n" =~ ^[0-9]+$ ]] || return 1
    printf '%s' "$n"
}

stuck_hint() {
    cat >&2 <<EOF
   残ったダンプセッションは受け手なしに表の ACCESS SHARE を持つ(docs/72 §3 2026-11-02)。バックアップ時間帯の外で確かめて切る(ダンプは読むだけ — 切っても失うものはない):
     $KUBECTL -n $PG_NS exec deploy/$PG_DEPLOY -c postgres -- psql -U $PG_USER -c "select pid, datname, application_name, state, now() - xact_start as age from pg_stat_activity where application_name ~ '^pg_(dump|dumpall|basebackup)'"
     $KUBECTL -n $PG_NS exec deploy/$PG_DEPLOY -c postgres -- psql -U $PG_USER -c "select pg_terminate_backend(pid) from pg_stat_activity where application_name ~ '^pg_(dump|dumpall|basebackup)'"
EOF
}

# ── 事前点検 — DB には読み取りの問い合わせ二つ(残ったダンプセッション · DB サイズ)だけ
preflight() {
    if [ -z "${TMUX:-}" ] && [ -z "${STY:-}" ] && [ "${ALLOW_NO_TMUX:-}" != 1 ]; then
        die "tmux(または screen)の中で流す — 切れるとダンプが受け手なしに残る(docs/72 §3): tmux new -A -s backup の後に同じコマンド(通すには ALLOW_NO_TMUX=1)"
    fi
    local hhmm="${UTC_HHMM:-$(date -u +%H%M)}"
    if [ "$((10#$hhmm))" -ge 245 ] && [ "$((10#$hhmm))" -le 515 ]; then
        die "バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC — postgres-backup 03:00 · mongo 04:00 · 月 05:00 復元訓練)だ — 避けてもう一度"
    fi
    local n
    n="$(dump_sessions)" || die "PostgreSQL に届かなかった($KUBECTL -n $PG_NS exec deploy/$PG_DEPLOY) — kubectl が本番クラスタを指しているか"
    if [ "$n" != 0 ]; then
        printf '⛔ すでにダンプセッションが %s 個ある — まずそれを片付ける\n' "$n" >&2; stuck_hint; exit 1
    fi
    ok "tmux · 時間帯 · 残ったダンプセッション 0"
    local db_bytes free_kb need_kb
    db_bytes="$(psql_q 'select sum(pg_database_size(datname)) from pg_database' | tr -d '[:space:]')"
    [[ "$db_bytes" =~ ^[0-9]+$ ]] || die "DB サイズを読めなかった: [$db_bytes]"
    mkdir -p "$BACKUP_ROOT"
    free_kb="$(df -Pk "$BACKUP_ROOT" | awk 'NR==2 {print $4}')"
    # 物理 · 論理とも圧縮して合計は DB サイズの約 1/3 — 圧縮率が落ちても入るよう半分で見積もる(2026-12-14 までは無圧縮で × 1.3)
    need_kb=$(( db_bytes / 1024 / 2 + 2 * 1024 * 1024 ))
    if [ "$free_kb" -lt "$need_kb" ]; then
        die "ディスクの空き $((free_kb / 1024 / 1024))GiB < 必要 $((need_kb / 1024 / 1024))GiB(DB $((db_bytes / 1024 / 1024))MiB × 0.5 + 2GiB) — 古いバックアップは ./ops/63-predeploy-backups.sh list"
    fi
    # ディスク圧迫の線 — バックアップが入る場所だけ見ても足りない。🐛 2026-12-11: バックアップ(12GiB)の後に新イメージを取ると
    # サーバーが DiskPressure(87%)になり kubelet が**古い Pod まで**追い出し、新しい Pod は taint で立てず Java サービスがすべて
    # 0/1(全面障害 — 古いバックアップ 2 つを消して解いた)。バックアップ + イメージ分を引いた後もディスクの DISK_RESERVE_PCT% が残ること。
    local size_kb after_kb
    size_kb="$(df -Pk "$BACKUP_ROOT" | awk 'NR==2 {print $2}')"
    after_kb=$(( free_kb - need_kb - IMAGE_MARGIN_GIB * 1024 * 1024 ))
    if [ $(( after_kb * 100 )) -lt $(( size_kb * DISK_RESERVE_PCT )) ]; then
        die "バックアップ · 新イメージ(${IMAGE_MARGIN_GIB}GiB)の後に残る容量 $(( after_kb / 1024 / 1024 ))GiB < ディスクの ${DISK_RESERVE_PCT}%($(( size_kb * DISK_RESERVE_PCT / 100 / 1024 / 1024 ))GiB) — このままではノードが DiskPressure で Pod を追い出す(2026-12-11 の全面障害)。古いバックアップ: ./ops/63-predeploy-backups.sh list → ノード外の写しを確かめて消してから再実行"
    fi
    ok "ディスクの空き $((free_kb / 1024 / 1024))GiB ≥ 必要 $((need_kb / 1024 / 1024))GiB(DB $((db_bytes / 1024 / 1024))MiB) · 後に残る容量 $(( after_kb / 1024 / 1024 ))GiB ≥ ${DISK_RESERVE_PCT}%"
    DB_BYTES="$db_bytes"
}

# ── V を決める — 手で書き写さない
running_version() {
    "$KUBECTL" -n "$APP_NS" get deploy gateway-server -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*://'
}

resolve_version() {
    local v
    case "$1" in
        latest)  v="$("$LATEST_GREEN")" || die "最も新しい緑のコミットが見つからなかった(上の latest-green のメッセージ) — 版を直接与えてください" ;;
        running) v="$(running_version)" || die "本番で動いている版を読めなかった(gateway-server のイメージ)" ;;
        *)       v="$1" ;;
    esac
    [[ "$v" =~ ^[0-9a-f]{12}$ ]] || die "V は 12 桁の小文字 16 進(latest · running · SHA): [$v]"
    printf '%s' "$v"
}

# ── フォルダの検査 — take の最後と verify が同じものを見る
# 物理バックアップが最後まで読めて backup_label があるか。backup_label は tar の先頭なので、その行だけ数えると**後ろが切れた**ファイルも通る —
# tar の終了コードも見る(圧縮は tar が判別する)。
base_ok() {
    local list
    list="$(tar -tf "$1" 2>/dev/null)" || return 1
    [ "$(grep -c '^backup_label$' <<<"$list")" = 1 ]
}

verify_dir() {
    local d="$1" bad=0 f base=pg-base.tar.gz
    # 2026-12-14 より前に取ったフォルダは無圧縮の pg-base.tar
    [ -e "$d/$base" ] || [ ! -e "$d/pg-base.tar" ] || base=pg-base.tar
    for f in "$base" pg-all.sql.gz; do
        [ -s "$d/$f" ] || { echo "  ❌ ない、または空のファイル: $f"; bad=1; }
    done
    if [ -s "$d/$base" ]; then
        if base_ok "$d/$base"; then ok "$base — backup_label 1"
        else echo "  ❌ $base に backup_label がない(または tar が壊れている)"; bad=1; fi
    fi
    if [ -s "$d/pg-all.sql.gz" ]; then
        if gzip -t "$d/pg-all.sql.gz" 2>/dev/null && dump_complete "$d/pg-all.sql.gz"; then ok "pg-all.sql.gz — gzip · 'dump complete'"
        else echo "  ❌ pg-all.sql.gz が壊れているか最後まで取れていない('dump complete' なし) — このダンプは使わない"; bad=1; fi
    fi
    if [ -e "$d/mongo.archive.gz" ]; then
        if [ -s "$d/mongo.archive.gz" ] && gzip -t "$d/mongo.archive.gz" 2>/dev/null; then ok "mongo.archive.gz — gzip"
        else echo "  ❌ mongo.archive.gz が空か壊れている"; bad=1; fi
    elif ! grep -q '^mongo: skipped' "$d/backup-info.txt" 2>/dev/null; then
        echo "  ❌ mongo.archive.gz がない"; bad=1
    fi
    if [ -f "$d/SHA256SUMS" ]; then
        if (cd "$d" && sha256sum --quiet -c SHA256SUMS >/dev/null 2>&1); then ok "SHA256SUMS 一致"
        else echo "  ❌ SHA256SUMS が合わない — 取った後に変わった"; bad=1; fi
    fi
    return "$bad"
}

# ── take ────────────────────────────────────────────────────────────────────────────────────────────────────────
WORK="" FINAL="" MONGO_POD="" DONE=0

cleanup() {
    local rc=$?
    if [ -n "$MONGO_POD" ]; then
        "$KUBECTL" -n "$APP_NS" delete pod "$MONGO_POD" --ignore-not-found --wait=false >/dev/null 2>&1 \
            && echo "  · 一時 Pod $MONGO_POD を消した" \
            || echo "  ⚠️ 一時 Pod $MONGO_POD を消せなかった — $KUBECTL -n $APP_NS delete pod $MONGO_POD" >&2
    fi
    if [ "$DONE" != 1 ] && [ -n "$WORK" ] && [ -d "$WORK" ]; then
        # 失敗 · 中断 — pre-* の名前を付けない(受け取り · 整理 · 復元が成功したバックアップとみなさないように)。消さない — 見てから消す
        local failed="$BACKUP_ROOT/failed-${FINAL##*/}"
        mv "$WORK" "$failed" 2>/dev/null || failed="$WORK"
        printf '\n⛔ バックアップ失敗 · 中断 — 残したフォルダ %s(使わない · 確認後に rm -r)\n' "$failed" >&2
        local n
        if n="$(dump_sessions 2>/dev/null)" && [ "$n" != 0 ]; then
            printf '⛔ 残ったダンプセッション %s 個\n' "$n" >&2; stuck_hint
        fi
        [ "$rc" != 0 ] || rc=1
    fi
    exit "$rc"
}

take() {
    local v ts
    v="$(resolve_version "${1:-}")"
    echo ">>> デプロイ前バックアップ V=$v (本番: $(running_version 2>/dev/null || echo '?'))"
    step "事前点検"
    preflight
    ts="${NOW_UTC:-$(date -u +%Y%m%dT%H%M%SZ)}"
    [[ "$ts" =~ ^20[0-9]{6}T[0-9]{6}Z$ ]] || die "時刻の形がおかしい: [$ts]"
    FINAL="$BACKUP_ROOT/pre-$v-$ts"
    WORK="$BACKUP_ROOT/.work-pre-$v-$ts"
    [ ! -e "$FINAL" ] && [ ! -e "$WORK" ] || die "すでにある: $FINAL"
    trap cleanup EXIT
    trap 'exit 130' INT TERM
    mkdir "$WORK"
    local t0=$SECONDS st

    # このノードで圧縮する(DB ノードの CPU は使わない)。gzip -1 · nice — 同じノードの顧客リクエストを優先。無圧縮では一組 12G で、
    # 二組残すだけでディスク 82% だった(2026-12-14)。
    step "① PostgreSQL 物理バックアップ(pg_basebackup — 全体をその時点に)"
    set +e
    "$KUBECTL" -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c postgres -- \
        pg_basebackup -U "$PG_USER" -D - -Ft -X fetch --checkpoint=fast | nice gzip -1 > "$WORK/pg-base.tar.gz"
    st="${PIPESTATUS[*]}"
    set -e
    [ "$st" = "0 0" ] || die "pg_basebackup | gzip exit=$st"
    base_ok "$WORK/pg-base.tar.gz" || die "pg-base.tar.gz に backup_label がない(または最後まで読めない)"
    ok "pg-base.tar.gz $(du -h "$WORK/pg-base.tar.gz" | cut -f1) — backup_label 1"

    step "② PostgreSQL 論理ダンプ(pg_dumpall — 表一つを戻すとき)"
    set +e
    "$KUBECTL" -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c postgres -- pg_dumpall -U "$PG_USER" | gzip > "$WORK/pg-all.sql.gz"
    st="${PIPESTATUS[*]}"
    set -e
    [ "$st" = "0 0" ] || die "pg_dumpall | gzip exit=$st"
    gzip -t "$WORK/pg-all.sql.gz" || die "pg-all.sql.gz が壊れている"
    dump_complete "$WORK/pg-all.sql.gz" \
        || die "pg-all.sql.gz の最後に 'dump complete' がない — 途中で切れた(pg_dumpall は DB 名の順 — 後ろの DB が抜ける)"
    ok "pg-all.sql.gz $(du -h "$WORK/pg-all.sql.gz" | cut -f1) — 'dump complete'"
    local n
    n="$(dump_sessions)" || die "残ったダンプセッションを確かめられなかった"
    [ "$n" = 0 ] || die "ダンプが終わったのにダンプセッションが ${n} 個残った"
    ok "残ったダンプセッション 0"

    local mongo_info
    if [ "${SKIP_MONGO:-}" = 1 ]; then
        step "③ MongoDB — 飛ばした(SKIP_MONGO=1)"
        mongo_info="mongo: skipped (SKIP_MONGO=1)"
    else
        step "③ MongoDB Atlas chat(mongodump — 一時 Pod、Atlas のアドレスは Secret から環境変数にだけ)"
        MONGO_POD="mongo-backup-$(printf '%s' "$ts" | tr 'TZ' 't-' | tr -d '-')"
        local overrides
        overrides="$(printf '{"metadata":{"labels":{"app":"mongo-backup"}},"spec":{"activeDeadlineSeconds":3600,"containers":[{"name":"mongo-backup","image":"%s","command":["sleep","1800"],"env":[{"name":"MONGO_URI","valueFrom":{"secretKeyRef":{"name":"%s","key":"%s"}}}]}]}}' \
            "$MONGO_IMAGE" "$MONGO_SECRET" "$MONGO_KEY")"
        "$KUBECTL" -n "$APP_NS" run "$MONGO_POD" --image="$MONGO_IMAGE" --restart=Never --labels=app=mongo-backup \
            --overrides="$overrides" >/dev/null || die "一時 Pod を作れなかった"
        "$KUBECTL" -n "$APP_NS" wait --for=condition=Ready "pod/$MONGO_POD" --timeout=180s >/dev/null \
            || die "一時 Pod が 180 秒以内に Ready にならない($KUBECTL -n $APP_NS describe pod $MONGO_POD — イメージ · Secret)"
        set +e
        "$KUBECTL" -n "$APP_NS" exec "$MONGO_POD" -- sh -c 'mongodump --uri="$MONGO_URI" --db=chat --archive --gzip --quiet' \
            > "$WORK/mongo.archive.gz"
        st=$?
        set -e
        [ "$st" = 0 ] || die "mongodump exit=$st"
        [ -s "$WORK/mongo.archive.gz" ] && gzip -t "$WORK/mongo.archive.gz" || die "mongo.archive.gz が空か壊れている"
        ok "mongo.archive.gz $(du -h "$WORK/mongo.archive.gz" | cut -f1)"
        mongo_info="$("$KUBECTL" -n "$APP_NS" exec "$MONGO_POD" -- sh -c 'mongosh "$MONGO_URI" --quiet --eval "const d=db.getSiblingDB(\"chat\"); d.getCollectionNames().sort().forEach(c => print(\"mongo chat.\" + c + \": \" + d.getCollection(c).estimatedDocumentCount()))"' \
            || echo 'mongo: counts unavailable')"
        printf '%s\n' "$mongo_info" | sed 's/^/  · /'
    fi

    step "④ 記録 · 検査"
    {
        echo "version: $v"
        echo "taken_utc: $ts"
        echo "running_version: $(running_version 2>/dev/null || echo '?')"
        echo "pg_database_bytes: $DB_BYTES"
        echo "seconds: $((SECONDS - t0))"
        printf '%s\n' "$mongo_info"
    } > "$WORK/backup-info.txt"
    (cd "$WORK" && sha256sum pg-base.tar.gz pg-all.sql.gz $( [ -f mongo.archive.gz ] && echo mongo.archive.gz ) backup-info.txt > SHA256SUMS)
    verify_dir "$WORK" || die "検査失敗"
    mv "$WORK" "$FINAL"
    DONE=1
    printf '\n✅ デプロイ前バックアップ %s — %s · %d 秒\n' "$FINAL" "$(du -sh "$FINAL" | cut -f1)" "$((SECONDS - t0))"
    echo "   次: デプロイ(ops/28)。ノード外の写しは保管マシンの取得、整理は ops/63(ops/28 が本番デプロイ成功の後)。"
}

latest_dir() {
    find "$BACKUP_ROOT" -mindepth 1 -maxdepth 1 -type d -name 'pre-*' 2>/dev/null | awk -F- '{print $NF" "$0}' | sort | tail -n 1 | cut -d' ' -f2-
}

case "$ACTION" in
    check)
        step "事前点検(書かない)"
        preflight
        echo "✅ 取れる — ./ops/72-predeploy-backup.sh take latest|running|<SHA12>"
        ;;
    take)
        [ -n "${2:-}" ] || die "V がない — take latest | take running | take <SHA12>"
        take "$2"
        ;;
    verify)
        d="${2:-$(latest_dir)}"
        [ -n "$d" ] && [ -d "$d" ] || die "検査するフォルダがない: [${2:-$BACKUP_ROOT/pre-*}]"
        echo ">>> 検査 $d"
        verify_dir "$d" || die "検査失敗 — このバックアップは使わない"
        echo "✅ 検査通過"
        ;;
    *) usage ;;
esac
