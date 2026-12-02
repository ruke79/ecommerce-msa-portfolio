#!/usr/bin/env bash
# 운영 액션 ㉙ — 클러스터 안 PostgreSQL 을 PITR 가능한 상태로 만든다
#
# ── 왜 ops/08 만으로는 안 되나 ──────────────────────────────────────────
#
# ops/08 은 **서버와 같은 머신에서 도는 것**을 전제로 쓰였다. 클러스터 안 PostgreSQL
# (k8s/90-dev-infra.yaml)에 대해서는 두 가지를 할 수 없다:
#
#   1. `archive_command` 의 목적지 디렉터리. 그 경로는 **파드 안**에 있어야 한다 —
#      archive_command 를 실행하는 것은 서버이지 스크립트가 아니다. 호스트에서
#      mkdir 해 봐야 서버는 그 경로를 모른다.
#
#   2. `pg_hba.conf` 의 replication 항목. pg_basebackup 은 일반 접속이 아니라
#      **replication 접속**을 쓰는데, initdb 가 만드는 기본 pg_hba 에는 로컬
#      (127.0.0.1/::1) 항목밖에 없다. 파드 밖에서 붙으면 이렇게 거절당한다:
#
#        FATAL: no pg_hba.conf entry for replication connection from host "10.42.0.x"
#
#      이건 파일이라 SQL(ALTER SYSTEM)로는 못 고친다. k8s/85-backup-cronjobs.yaml 의
#      머리말이 "실제로 이 매니페스트를 컨테이너에 돌려 보고서야 확인했다"고 적어 둔
#      바로 그 지점이다.
#
# 그래서 이 스크립트는 `kubectl exec` 로 **파드 안에서** 그 둘을 처리한다.
# 백업 자체는 여전히 ops/08 이 한다 — 여기서 다시 구현하지 않는다.
#
# ── ⚠️ WAL 아카이브를 어디에 두나 ───────────────────────────────────────
#
# 아카이브는 **전용 PVC**(`k8s/90` 의 `pg-wal-archive`, 파드의 `/var/lib/postgresql/wal_archive`)에 둔다.
# 🐛 2026-11-29 까지의 판은 그 경로를 데이터 볼륨 안이라고 적었지만, 데이터 PVC 는 `/var/lib/postgresql/data`
# 에만 마운트된다 — 그 경로는 **컨테이너 파일 시스템**이라 파드가 다시 뜨면 아카이브가 통째로 사라졌다(setup
# 자체가 재기동을 한다). 그래서 setup · drill 은 ARCHIVE_DIR 에 PVC 가 마운트되어 있지 않으면 아무것도 바꾸지 않는다.
# [JA] アーカイブは専用 PVC に置く。以前の既定パスはコンテナのファイルシステムで、Pod の再起動で消えていた。
#      ARCHIVE_DIR に PVC がマウントされていなければ setup · drill は何も変えない。
#
# 같은 디스크(local-path)이므로 **재해 복구로는 부족하다** — 디스크를 잃으면 원본과 아카이브가 같이 죽는다
# (그 경우는 데이터 노드 스탠바이 · 노드 밖 백업이 맡는다, docs/22 §2). 이것이 지키는 것은 '디스크는 멀쩡한데
# 데이터가 틀린' 사고 — DROP · 잘못된 UPDATE 를 몇 분 전으로 되돌리기다.
#
# WAL 은 gzip 으로 보관한다(archive_timeout 으로 일찍 닫힌 세그먼트는 16MB 의 대부분이 0 이라 잘 줄어든다).
# 정리는 `k8s/90` 의 CronJob `wal-archive-prune`(매일 04:20 UTC — 03:00 base backup 뒤): 최근 KEEP_DAYS 일
# 안의 base backup 중 가장 오래된 것이 필요로 하는 WAL 만 남긴다. 그 안에 base backup 이 하나도 없으면 지우지 않는다.
#
# ── 사용 ────────────────────────────────────────────────────────────────
#
#   ./ops/29-enable-pitr-in-cluster.sh                 # 점검만 (기본, 아무것도 바꾸지 않는다)
#   ACTION=setup ./ops/29-enable-pitr-in-cluster.sh    # 적용 + 재기동
#   ACTION=cronjobs ./ops/29-enable-pitr-in-cluster.sh # 백업 CronJob(k8s/85) 적용 + postgres-backup · restore-drill 켜기
#   ACTION=drill ./ops/29-enable-pitr-in-cluster.sh    # 클러스터 안 시점 복구 훈련(실습만 — 운영은 ALLOW_PROD=1)
#
# ── ACTION=cronjobs — 백업 CronJob 은 언제나 이것으로 적용한다 ─────────────
#
# k8s/85 는 postgres-backup · restore-drill 을 `suspend: true` 로 들고 있다(관리형 DB 에서는 성공할 수 없으므로
# 기본은 꺼 둔다 — 파일 머리말). 그래서 `kubectl patch … suspend:false` 로 켠 뒤 누가 `kubectl apply -f k8s/85…`
# 를 다시 하면 **아무 표시 없이 다시 꺼진다** — 적용 결과는 'configured' 한 줄뿐이고, 백업은 그날부터 멈춘다.
# 이 동작은 "적용"과 "켜기"를 한 명령으로 묶는다. 켜기 전에 pg_basebackup 이 거절당할 원인(원격 replication
# 항목 없음)을 확인하고, 없으면 아무것도 바꾸지 않는다 — 매일 03:00 에 조용히 실패하는 백업을 켜지 않는다.
# [JA] 運用アクション ㉙ — クラスター内の PostgreSQL を PITR 可能な状態にする。
#      ── なぜ ops/08 だけでは駄目か ── ops/08 はサーバーと同じマシンで動くことを前提に書かれた。クラスター内の PostgreSQL
#      (k8s/90-dev-infra.yaml)に対しては二つのことができない:
#        1. `archive_command` の宛先ディレクトリ。そのパスは Pod の中にある必要がある — archive_command を実行するのはサーバーで
#           あってスクリプトではない。ホストで mkdir してもサーバーはそのパスを知らない。
#        2. `pg_hba.conf` の replication 項目。pg_basebackup は通常の接続ではなく replication 接続を使うが、initdb が作る既定の
#           pg_hba にはローカル(127.0.0.1/::1)の項目しかない。Pod の外から繋ぐと "no pg_hba.conf entry for replication
#           connection" で拒否される。これはファイルなので SQL(ALTER SYSTEM)では直せない。k8s/85-backup-cronjobs.yaml の
#           冒頭が「実際にこのマニフェストをコンテナで動かしてみて初めて確認した」と書いたまさにその箇所である。
#      そこでこのスクリプトは `kubectl exec` で Pod の中からその二つを処理する。バックアップ自体は依然 ops/08 が行う — ここで再実装しない。
#      ── ⚠️ WAL アーカイブをどこに置くか ── 既定はデータボリュームの中(`PGDATA/../wal_archive`)である。災害復旧としては不十分 —
#      ディスクが死ぬと元データとアーカイブが一緒に死ぬ。それでも既定にした理由は、この値でも復元訓練(ops/09)のシナリオは正確に
#      再現できるからである: DROP TABLE の事故を起こし、事故直前の時点へ戻すこと。ディスクは無事でデータが間違っている場合が実際にはより多い。
#      本当の災害復旧をするなら ARCHIVE_DIR を別ボリューム(PVC)やオブジェクトストレージへ移す。そのときは Pod にそのボリュームを
#      マウントすることが先である。
#      ── 使い方 ── 引数なし = 点検のみ(既定、何も変えない)、ACTION=setup = 適用 + 再起動、ACTION=cronjobs = バックアップ
#      CronJob(k8s/85)の適用 + postgres-backup・restore-drill の有効化。
#      ── ACTION=cronjobs — バックアップ CronJob は常にこれで適用する ── k8s/85 は postgres-backup・restore-drill を
#      `suspend: true` で持っている(マネージド DB では成功しえないので既定は無効 — ファイル冒頭)。そのため `kubectl patch … suspend:false`
#      で有効にした後に誰かが `kubectl apply -f k8s/85…` をやり直すと、何の表示もなく再び無効になる — 適用結果は 'configured' の一行だけで、
#      バックアップはその日から止まる。この動作は「適用」と「有効化」を一つのコマンドにまとめる。有効にする前に pg_basebackup が拒否される
#      原因(リモートの replication 項目がない)を確かめ、なければ何も変えない — 毎日 03:00 に静かに失敗するバックアップを有効にしない。
#      PG_NS・PG_DEPLOY・ARCHIVE_DIR で対象を変えられ、YES=1 で再起動の確認プロンプトを省く。
#      終了コード: 0 = PITR 準備完了、1 = 準備できていない(または失敗)。
#   PG_NS=postgres PG_DEPLOY=postgres ARCHIVE_DIR=/var/lib/postgresql/wal_archive ...
# [JA] 適用と有効化を一つにまとめる。あとから apply すると suspend: true に戻るため、常にこれで適用する。
#   PG_NS=postgres PG_DEPLOY=postgres ARCHIVE_DIR=/var/lib/postgresql/wal_archive ...
#   YES=1 ...                                          # 재기동 확인 프롬프트 생략
#
# 종료 코드: 0 = PITR 준비 완료, 1 = 준비되지 않음(또는 실패)
set -uo pipefail

ACTION="${ACTION:-check}"
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_SUPERUSER="${PG_SUPERUSER:-postgres}"
ARCHIVE_DIR="${ARCHIVE_DIR:-/var/lib/postgresql/wal_archive}"
ARCHIVE_TIMEOUT="${ARCHIVE_TIMEOUT:-300}"   # RPO 상한(초) — 60 이면 바쁜 날 세그먼트가 분마다 하나(16MB)
# [JA] RPO の上限(秒) — 60 だと忙しい日はセグメントが毎分一つ(16MB)
PG_CONTAINER="${PG_CONTAINER:-postgres}"
PG_IMAGE="${PG_IMAGE:-mirror.gcr.io/postgres:16-alpine}"
ALLOW_PROD="${ALLOW_PROD:-0}"
DRILL_MAX_BYTES="${DRILL_MAX_BYTES:-16106127360}"   # 15GiB — drill 의 base backup(gzip) · 복구 파드의 풀린 사본이 같은 노드 디스크에 들어가야 한다
# [JA] 15GiB — drill の base backup(gzip)と復旧 Pod の展開コピーが同じノードのディスクに収まる必要がある
DRILL_TIMEOUT="${DRILL_TIMEOUT:-3600}"              # 복구 파드를 기다리는 상한(초) — 실습 productdb 21GB 는 풀기 · 재생에 수십 분
# [JA] 復旧 Pod を待つ上限(秒) — 実習の productdb 21GB は展開 · 再生に数十分
# 파드 네트워크. replication 을 허용할 대역이다. 기본은 k3s 의 기본 파드 CIDR.
# [JA] Pod ネットワーク。replication を許可する帯域だ。既定は k3s の既定 Pod CIDR。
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

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"

# 파드 안에서 psql 을 돌린다. -A -t 로 값만 받는다.
# [JA] Pod 内で psql を回す。-A -t で値だけを受け取る。
q() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- \
        psql -U "$PG_SUPERUSER" -At -c "$1" 2>/dev/null; }
sh_in() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- sh -c "$1"; }
# 바꾸는 SQL — 실패하면 멈춘다(🐛 2026-11-29 실습: 파드가 Pending 인데 q 가 오류를 삼켜 ALTER SYSTEM 이 ✅ 로 찍혔다)
# [JA] 変更する SQL — 失敗したら止める(2026-11-29 実習: Pod が Pending なのに q がエラーを飲み込み ALTER SYSTEM が ✅ と出た)
qx() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -At -v ON_ERROR_STOP=1 -c "$1" >/dev/null \
        || die "SQL 실패: $1"; }
# 지금 파드가 Ready 이고 SQL 에 답하는가 — 바꾸기 전에 본다
# [JA] 今の Pod が Ready で SQL に答えるか — 変更前に確かめる
pg_ready() { [ "$(q 'SELECT 1')" = "1" ]; }

kubectl -n "$PG_NS" get "deploy/$PG_DEPLOY" >/dev/null 2>&1 \
    || die "$PG_NS/$PG_DEPLOY 를 찾을 수 없습니다 (PG_NS·PG_DEPLOY 로 지정하세요)"

# pg_hba.conf 에 루프백이 아닌 replication 항목이 있는가 — 없으면 백업 Job 의 pg_basebackup 이 거절된다.
# [JA] pg_hba.conf にループバック以外の replication 項目があるか — なければバックアップ Job の pg_basebackup が拒否される。
hba_allows_remote_replication() {
    sh_in "grep -qE '^host[[:space:]]+replication[[:space:]]' \"\$PGDATA/pg_hba.conf\" 2>/dev/null \
                && grep -E '^host[[:space:]]+replication[[:space:]]' \"\$PGDATA/pg_hba.conf\" \
                   | grep -qv '127.0.0.1\\|::1'" 2>/dev/null
}

# ARCHIVE_DIR 에 PVC 가 마운트되어 있으면 그 claim 이름을 낸다(Deployment 명세 기준). 없으면 1.
# [JA] ARCHIVE_DIR に PVC がマウントされていればその claim 名を返す(Deployment 定義基準)。なければ 1。
archive_pvc() {
    local vol claim
    vol="$(kubectl -n "$PG_NS" get deploy "$PG_DEPLOY" -o jsonpath="{range .spec.template.spec.containers[?(@.name==\"$PG_CONTAINER\")].volumeMounts[?(@.mountPath==\"$ARCHIVE_DIR\")]}{.name}{end}" 2>/dev/null)"
    [ -n "$vol" ] || return 1
    claim="$(kubectl -n "$PG_NS" get deploy "$PG_DEPLOY" -o jsonpath="{.spec.template.spec.volumes[?(@.name==\"$vol\")].persistentVolumeClaim.claimName}" 2>/dev/null)"
    [ -n "$claim" ] || return 1
    echo "$claim"
}

# 아카이브 명령 — 같은 이름이 이미 있으면 **내용이 같을 때만** 성공(서버가 보낸 뒤 기록 전에 죽으면 같은 파일을
# 다시 보낸다 — 그때 실패하면 그 WAL 에서 영영 멈춰 pg_wal 이 디스크를 채운다), 다르면 실패(덮어쓰지 않는다).
# 쓰기는 .part 에 한 뒤 mv — 반쯤 쓴 파일이 완성본 이름으로 남지 않게.
# [JA] 同名が既にあれば内容が同じときだけ成功、違えば失敗(上書きしない)。.part に書いてから mv。
archive_command_value() {
    echo "if [ -f $ARCHIVE_DIR/%f.gz ]; then gzip -cd $ARCHIVE_DIR/%f.gz | cmp -s - %p; else gzip -c %p > $ARCHIVE_DIR/%f.gz.part && mv $ARCHIVE_DIR/%f.gz.part $ARCHIVE_DIR/%f.gz; fi"
}

# ---------------------------------------------------------------- 점검
# [JA] 点検

check() {
    echo "════ 클러스터 안 PostgreSQL PITR 준비 상태 ($PG_NS/$PG_DEPLOY) ════"

    local version wal_level archive_mode archive_command archive_timeout senders
    version="$(q 'SHOW server_version')"
    [ -n "$version" ] || die "psql 에 접속하지 못했습니다 — 파드가 Ready 인지 확인하세요"
    info "server_version = $version"

    wal_level="$(q 'SHOW wal_level')"
    archive_mode="$(q 'SHOW archive_mode')"
    archive_command="$(q 'SHOW archive_command')"
    archive_timeout="$(q 'SHOW archive_timeout')"
    senders="$(q 'SHOW max_wal_senders')"

    # wal_level=minimal 이면 WAL 에 복구용 정보가 아예 안 들어간다 — PITR 불가.
    # [JA] wal_level=minimal だと WAL に復旧用情報がまったく入らない — PITR 不可。
    case "$wal_level" in
        replica|logical) ok "wal_level = $wal_level" ;;
        *)               bad "wal_level = $wal_level (replica 이상이어야 합니다)" ;;
    esac

    [ "$archive_mode" = "on" ] \
        && ok "archive_mode = on" \
        || bad "archive_mode = $archive_mode — WAL 이 보관되지 않습니다"

    { [ -n "$archive_command" ] && [ "$archive_command" != "(disabled)" ]; } \
        && ok "archive_command = $archive_command" \
        || bad "archive_command 가 비어 있습니다"

    # archive_timeout=0 이면 WAL 세그먼트(16MB)가 다 찰 때까지 아카이브되지 않는다.
    # 한산한 시스템에서는 며칠이 걸릴 수 있고, 그만큼이 그대로 RPO 가 된다.
    # [JA] archive_timeout=0 だと WAL セグメント(16MB)が満杯になるまでアーカイブされない。
    #      閑散としたシステムでは数日かかることもあり、その分がそのまま RPO になる。
    [ "$archive_timeout" != "0" ] \
        && ok "archive_timeout = $archive_timeout (RPO 상한)" \
        || bad "archive_timeout = 0 — 세그먼트가 찰 때까지 아카이브되지 않습니다"

    [ "${senders:-0}" -ge 1 ] 2>/dev/null \
        && ok "max_wal_senders = $senders" \
        || bad "max_wal_senders = $senders — pg_basebackup 이 붙지 못합니다"

    # 아카이브가 **조용히 실패**하면 pg_wal 이 차올라 결국 디스크가 터진다.
    # 실패 수는 pg_stat_archiver 가 안다.
    # [JA] アーカイブが**黙って失敗**すると pg_wal が膨らみ、最終的にディスクがあふれる。
    #      失敗数は pg_stat_archiver が知っている。
    local failed last_failed
    failed="$(q 'SELECT failed_count FROM pg_stat_archiver')"
    last_failed="$(q "SELECT coalesce(last_failed_wal, '-') FROM pg_stat_archiver")"
    if [ -n "$failed" ] && [ "$failed" != "0" ]; then
        bad "아카이브 실패 $failed 건 (마지막 실패 WAL: ${last_failed:-?})"
    elif [ -n "$failed" ]; then
        ok "아카이브 실패 0 건"
    fi

    # pg_hba 의 replication 항목 — pg_basebackup 이 여기서 막힌다.
    # [JA] pg_hba の replication 項目 — pg_basebackup がここで止まる。
    if hba_allows_remote_replication; then
        ok "pg_hba.conf 에 원격 replication 항목이 있습니다"
    else
        bad "pg_hba.conf 에 원격 replication 항목이 없습니다 — pg_basebackup 이 거절됩니다"
    fi

    # 아카이브가 PVC 위인가 — 아니면 파드가 다시 뜰 때 사라진다
    # [JA] アーカイブは PVC 上か — でなければ Pod が再起動したときに消える
    local claim
    if claim="$(archive_pvc)"; then
        ok "아카이브 $ARCHIVE_DIR 는 PVC $claim"
    else
        bad "아카이브 $ARCHIVE_DIR 에 PVC 가 마운트되어 있지 않습니다 — 파드가 다시 뜨면 사라집니다(k8s/90 의 pg-wal-archive 를 먼저 적용)"
    fi

    # 마지막 아카이브가 archive_timeout 의 몇 배 넘게 오래되면 멈춘 것이다
    # [JA] 最後のアーカイブが archive_timeout の数倍より古ければ止まっている
    local age
    age="$(q "SELECT coalesce(extract(epoch FROM now() - last_archived_time)::int, -1) FROM pg_stat_archiver")"
    if [ "$archive_mode" = "on" ] && [ -n "$age" ]; then
        if [ "$age" -lt 0 ]; then info "아직 아카이브된 WAL 이 없습니다 — 켠 직후면 archive_timeout(${ARCHIVE_TIMEOUT}초) 안에 첫 WAL 이 온다, 그 뒤 다시 check"
        elif [ "$age" -gt $((ARCHIVE_TIMEOUT * 3)) ]; then bad "마지막 아카이브가 ${age}초 전 — 멈췄을 수 있습니다"
        else ok "마지막 아카이브 ${age}초 전"; fi
    fi

    # 아카이브 디렉터리
    # [JA] アーカイブディレクトリ
    if sh_in "test -d '$ARCHIVE_DIR' && test -w '$ARCHIVE_DIR'" 2>/dev/null; then
        local n
        n="$(sh_in "ls -1 '$ARCHIVE_DIR' 2>/dev/null | wc -l" 2>/dev/null | tr -d ' ')"
        ok "아카이브 디렉터리 $ARCHIVE_DIR (WAL ${n:-0} 개)"
    else
        bad "아카이브 디렉터리 $ARCHIVE_DIR 가 없거나 쓸 수 없습니다"
    fi

    echo
    echo "  통과 $pass · 실패 $fail"
    if [ "$fail" -gt 0 ]; then
        echo
        echo "  적용하려면:  ACTION=setup $0"
        echo "  (wal_level·archive_mode 변경은 **재기동**이 필요합니다 — 이 스크립트가 합니다)"
        return 1
    fi
    echo
    echo "  다음 단계:"
    echo "    1) 백업 자격증명 Secret 생성 (k8s/85-backup-cronjobs.yaml 머리말 참조)"
    echo "    2) kubectl -n ecommerce patch cronjob postgres-backup -p '{\"spec\":{\"suspend\":false}}'"
    echo "    3) 복원 훈련:  ACTION=drill $0   (컨테이너만으로는 ./ops/09-restore-drill.sh)"
    return 0
}

# ---------------------------------------------------------------- 적용
# [JA] 適用

setup() {
    echo "════ PITR 설정 적용 ($PG_NS/$PG_DEPLOY) ════"
    local claim
    claim="$(archive_pvc)" \
        || die "$ARCHIVE_DIR 에 PVC 가 마운트되어 있지 않습니다 — 아무것도 바꾸지 않았습니다. kubectl diff 로 먼저 본 뒤 kubectl apply -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=postgres"
    ok "아카이브 PVC: $claim"
    pg_ready || die "PostgreSQL 이 답하지 않습니다(파드가 Pending · 재기동 중?) — 아무것도 바꾸지 않았습니다. kubectl -n $PG_NS get pods"
    warn "이 작업은 PostgreSQL 파드를 **재기동**합니다. 그동안 모든 서비스의 DB 접속이 끊깁니다."
    if [ "$YES" != "1" ]; then
        printf '  계속할까요? [y/N] '
        read -r answer
        case "$answer" in y|Y|yes|YES) ;; *) echo "  취소했습니다."; exit 1 ;; esac
    fi

    # ① 설정. ALTER SYSTEM 은 postgresql.auto.conf 에 기록되어 재기동에도 남는다.
    #    archive_command 는 **실패하면 0 이 아닌 코드**를 돌려줘야 한다. 성공했다고
    #    거짓말하면 PostgreSQL 이 그 WAL 을 지워 버리고, 복구는 그 지점에서 끊긴다.
    #    `test ! -f` 로 덮어쓰기를 막는 것도 같은 이유다(이미 있는 파일을 덮으면
    #    이전 아카이브가 소리 없이 사라진다).
    # [JA] ① 設定。ALTER SYSTEM は postgresql.auto.conf に記録され再起動後も残る。archive_command は失敗したら 0 以外を返す必要がある — 成功と偽ると PostgreSQL がその WAL を消し、復旧はそこで途切れる。 `test ! -f` で上書きを防ぐのも同じ理由(既存ファイルを上書きすると以前のアーカイブが黙って消える)。
    qx "ALTER SYSTEM SET wal_level = 'replica'"
    qx "ALTER SYSTEM SET archive_mode = 'on'"
    qx "ALTER SYSTEM SET archive_command = '$(archive_command_value)'"
    qx "ALTER SYSTEM SET archive_timeout = '${ARCHIVE_TIMEOUT}s'"
    qx "ALTER SYSTEM SET max_wal_senders = '10'"
    ok "ALTER SYSTEM 적용 (postgresql.auto.conf)"

    # ② pg_hba — 파일이라 SQL 로는 못 고친다. 중복 추가를 막고 덧붙인다.
    # [JA] ② pg_hba — ファイルなので SQL では直せない。重複追加を防いで追記する。
    sh_in "grep -q 'ops/29 PITR' \"\$PGDATA/pg_hba.conf\" || \
           printf '%s\n' '' '# ops/29 PITR — pg_basebackup 용 replication 접속' \
             'host replication all $POD_CIDR scram-sha-256' >> \"\$PGDATA/pg_hba.conf\"" \
        || die "pg_hba.conf 를 고치지 못했습니다"
    ok "pg_hba.conf 에 replication 항목 추가 ($POD_CIDR)"

    # ③ 재기동. wal_level·archive_mode 는 reload 로는 적용되지 않는다.
    # [JA] ③ 再起動。wal_level · archive_mode は reload では反映されない。
    echo "  ▶ 파드 재기동 중…"
    kubectl -n "$PG_NS" rollout restart "deploy/$PG_DEPLOY" >/dev/null \
        || die "재기동에 실패했습니다"
    kubectl -n "$PG_NS" rollout status "deploy/$PG_DEPLOY" --timeout=300s >/dev/null \
        || die "재기동이 끝나지 않았습니다 — kubectl -n $PG_NS get pods 로 확인하세요"
    ok "재기동 완료"

    # ④ 아카이브 디렉터리 — 새 파드에 PVC 가 실제로 붙었는지 보고, 서버(postgres 사용자)가 쓰게 한다.
    # [JA] ④ アーカイブディレクトリ — 新しい Pod に PVC が実際に付いたか確かめ、サーバー(postgres ユーザー)が書けるようにする。
    sh_in "awk -v d='$ARCHIVE_DIR' '\$2==d{f=1} END{exit !f}' /proc/mounts && chown postgres:postgres '$ARCHIVE_DIR'" \
        || die "새 파드의 $ARCHIVE_DIR 가 마운트가 아닙니다 — archive_mode 는 켜졌으니 바로 고치세요(kubectl -n $PG_NS describe pod)"
    ok "아카이브 디렉터리: $ARCHIVE_DIR (마운트)"

    echo
    pass=0; fail=0
    check
}

# ---------------------------------------------------------------- 백업 CronJob
# [JA] バックアップ CronJob

cronjobs() {
    echo "════ 백업 CronJob 적용 + 켜기 ($APP_NS, k8s/85) ════"
    hba_allows_remote_replication \
        || die "pg_hba.conf 에 원격 replication 항목이 없습니다 — 켜면 postgres-backup 이 매일 거절됩니다. 먼저 ACTION=setup (또는 docs/22 §2 의 한 줄)"
    ok "pg_hba.conf 에 원격 replication 항목이 있습니다"

    kubectl apply -f "$ROOT/k8s/85-backup-cronjobs.yaml" || die "k8s/85 적용에 실패했습니다"
    # 매니페스트의 suspend: true 를 이 클러스터에서만 뒤집는다 — 다시 적용할 때도 이 동작을 쓴다(위 머리말).
    # [JA] マニフェストの suspend: true をこのクラスタでだけ反転する — 再適用するときもこの動作を使う(上の冒頭コメント)。
    local cj
    for cj in postgres-backup restore-drill; do
        kubectl -n "$APP_NS" patch cronjob "$cj" -p '{"spec":{"suspend":false}}' >/dev/null \
            || die "$cj 를 켜지 못했습니다"
        ok "$cj 켬"
    done
    kubectl -n "$APP_NS" get cronjob
}

# ---------------------------------------------------------------- 시점 복구 훈련(클러스터 안)
#
# ops/09 는 컨테이너 하나로 PITR 을 재현한다. 이것은 **이 클러스터의 실제 아카이브**로 한다:
#   훈련 DB(pitr_drill)에 100행 → base backup(-X none — WAL 은 아카이브에서만) → 50행 더 → 시각 T → DROP TABLE(사고)
#   → WAL 을 밀어내 아카이브에 닿을 때까지 기다림 → 임시 파드가 아카이브 PVC 를 읽어 T 로 복구 → 150행 · 사고 뒤 0 확인
# 운영 primary 는 훈련 DB 를 만들고 지울 뿐이다(복구는 임시 파드의 emptyDir 에서). 그래도 기본은 실습만 —
# base backup 이 클러스터 전체 크기라(실습 1,000만 상품은 수십 GB) DRILL_MAX_BYTES 를 넘으면 시작하지 않는다.
# [JA] このクラスターの実際のアーカイブで時点復旧を試す。本番 primary は訓練 DB を作って消すだけ。既定は実習のみ。
drill() {
    echo "════ 시점 복구 훈련 ($PG_NS/$PG_DEPLOY) ════"
    if [ "$ALLOW_PROD" != "1" ]; then
        kubectl get nodes -o name 2>/dev/null | grep -q 'server-node' \
            || die "실습 클러스터(server-node)가 아닙니다 — 운영에서 하려면 ALLOW_PROD=1(손님이 적은 시간에)"
    fi
    local claim
    claim="$(archive_pvc)" || die "$ARCHIVE_DIR 에 PVC 가 마운트되어 있지 않습니다 — 먼저 ACTION=setup"
    pg_ready || die "PostgreSQL 이 답하지 않습니다 — kubectl -n $PG_NS get pods"
    [ "$(q 'SHOW archive_mode')" = "on" ] || die "archive_mode 가 꺼져 있습니다 — 먼저 ACTION=setup"
    local size
    size="$(q 'SELECT sum(pg_database_size(datname))::bigint FROM pg_database')"
    [ -n "$size" ] || die "psql 에 접속하지 못했습니다"
    [ "$size" -le "$DRILL_MAX_BYTES" ] \
        || die "클러스터 크기 $((size / 1073741824))GiB > DRILL_MAX_BYTES — base backup 이 아카이브 PVC 를 채운다(데이터를 줄이거나 값을 올린다)"
    info "클러스터 크기 $((size / 1048576))MiB · 아카이브 PVC $claim"

    qd() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -d pitr_drill -At -v ON_ERROR_STOP=1 -c "$1"; }
    q "DROP DATABASE IF EXISTS pitr_drill" >/dev/null
    kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -- psql -U "$PG_SUPERUSER" -At -c "CREATE DATABASE pitr_drill" >/dev/null \
        || die "훈련 DB 를 만들지 못했습니다"
    qd "CREATE TABLE drill(id int PRIMARY KEY, phase text NOT NULL); INSERT INTO drill SELECT g, 'before-backup' FROM generate_series(1, 100) g" >/dev/null \
        || die "훈련 표를 만들지 못했습니다"
    ok "훈련 DB · 100행"

    echo "  ▶ base backup(-X none — WAL 은 아카이브에서만 온다) …"
    sh_in "rm -rf '$ARCHIVE_DIR/drill' && mkdir -p '$ARCHIVE_DIR/drill' && pg_basebackup -U '$PG_SUPERUSER' -D '$ARCHIVE_DIR/drill/base' -Ft -z -X none -c fast" \
        || die "base backup 실패"
    ok "base backup → $ARCHIVE_DIR/drill/base"

    qd "INSERT INTO drill SELECT g, 'after-backup' FROM generate_series(101, 150) g" >/dev/null || die "행을 더 넣지 못했습니다"
    local target seg
    target="$(q "SELECT now()::text")"
    sleep 2
    qd "DROP TABLE drill" >/dev/null || die "사고(DROP TABLE)를 내지 못했습니다"
    seg="$(q "SELECT pg_walfile_name(pg_current_wal_lsn())")"
    q "SELECT pg_switch_wal()" >/dev/null
    ok "목표 시각 T = $target · 그 뒤 DROP TABLE(WAL $seg)"

    local i last=""
    for i in $(seq 1 120); do
        last="$(q "SELECT coalesce(last_archived_wal, '') FROM pg_stat_archiver")"
        [ -n "$last" ] && [ ! "$last" \< "$seg" ] && break
        sleep 1
    done
    [ -n "$last" ] && [ ! "$last" \< "$seg" ] || die "사고가 든 WAL($seg)이 120초 안에 아카이브되지 않았습니다(마지막 $last)"
    ok "아카이브에 닿음(마지막 $last)"

    # 복구 서버는 primary 보다 작은 값이면 WAL 재생을 멈춘다(FATAL insufficient parameter settings —
    # 실습 primary 는 명령행 -c max_connections=300 이라 base backup 의 postgresql.conf 에 없다, 2026-11-29 첫 훈련).
    # [JA] 復旧サーバは primary より小さい値だと WAL 再生を止める — primary の現在値をそのまま渡す。
    local hot="" p v
    for p in max_connections max_worker_processes max_wal_senders max_prepared_transactions max_locks_per_transaction; do
        v="$(q "SHOW $p")"
        [ -n "$v" ] || die "primary 의 $p 를 읽지 못했습니다"
        hot="$hot$p = $v
"
    done

    local pod="pitr-drill-$(date -u +%H%M%S)"
    echo "  ▶ 임시 파드 $pod 가 아카이브로 T 까지 복구 …"
    kubectl -n "$PG_NS" apply -f - >/dev/null <<YAML || die "임시 파드를 만들지 못했습니다"
apiVersion: v1
kind: Pod
metadata: { name: $pod, labels: { app: pitr-drill } }
spec:
  restartPolicy: Never
  tolerations:   # 아카이브 PVC 가 있는 노드(실습은 테인트가 있는 데이터 노드)
  # [JA] アーカイブ PVC のあるノード(テイント付きのデータノードのことがある)
    - { key: ecommerce.io/data, operator: Exists, effect: NoSchedule }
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
            kill -0 \$P 2>/dev/null || { echo "DRILL postgres 가 끝났다 — 위 로그의 FATAL"; exit 1; }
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
    info "임시 파드 $phase"
    local log rows after rto
    log="$(kubectl -n "$PG_NS" logs "pod/$pod" 2>/dev/null)"
    rows="$(echo "$log" | sed -n 's/^DRILL rows=\([0-9]*\) .*/\1/p')"
    after="$(echo "$log" | sed -n 's/^DRILL rows=.* after=\([0-9]*\)/\1/p')"
    rto="$(echo "$log" | sed -n 's/^DRILL rto=\([0-9]*\)/\1/p')"
    [ "$rows" = "150" ] && [ "$after" = "50" ] && ok "T 로 복구: 150행(백업 뒤 50행 포함) · 사고 전 그대로 · RTO ${rto}초" \
        || { bad "복구 결과가 다릅니다(rows=${rows:-?} after=${after:-?}) — 로그: kubectl -n $PG_NS logs pod/$pod"
             echo "$log" | grep -E 'FATAL|DETAIL|HINT|DRILL' | tail -6 | sed 's/^/      /'; }

    # 치우기 — 실패했으면 임시 파드는 남긴다(로그)
    # [JA] 後片付け — 失敗したら一時 Pod は残す(ログ用)
    q "DROP DATABASE IF EXISTS pitr_drill" >/dev/null
    sh_in "rm -rf '$ARCHIVE_DIR/drill'" >/dev/null 2>&1
    [ "$fail" -eq 0 ] && kubectl -n "$PG_NS" delete pod "$pod" --wait=false >/dev/null 2>&1
    echo
    echo "  통과 $pass · 실패 $fail"
    [ "$fail" -eq 0 ]
}

case "$ACTION" in
    check)    check ;;
    setup)    setup ;;
    cronjobs) cronjobs ;;
    drill)    drill ;;
    *)        die "ACTION 은 check · setup · cronjobs · drill 입니다 (받은 값: $ACTION)" ;;
esac
