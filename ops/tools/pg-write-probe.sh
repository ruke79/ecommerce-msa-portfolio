#!/usr/bin/env bash
# PostgreSQL 書き込みプローブ — 障害再現で「書き込みが止まった時間」と「失ったコミット」を測る(docs/125 §10 · docs/129)。ラボ専用。
#
#   PGHOST=<アドレス> ops/tools/pg-write-probe.sh start <名前>   # アプリノードにポッド一つ — コミットごとに連番一つ、確認された番号だけ ack と出す
#   ops/tools/pg-write-probe.sh stop <名前>                  # 書き込みを止める(ポッドは 1 時間後に自分で終わる — report はその前に)
#   ops/tools/pg-write-probe.sh report <名前>                # ack · fail の数、最長の停止(秒)、失ったコミット(ack なのに表にない番号)
#
#   環境: PROBE_NODE(ノード一つに固定 — 孤立の再現で届くアプリノードへ、既定はアプリ役のどのノードでも) · PROBE_NS(既定 pg-ha) · PROBE_SECRET(既定 pg-probe — キー username · password) · PGDATABASE(既定 postgres)
#        PROBE_IMAGE(既定はラボの主 DB と同じ postgres:16-alpine ダイジェスト) · PGHOST(start に必須)
#
#   準備(一度 — 主で、スーパーユーザーで): CREATE ROLE ha_probe LOGIN PASSWORD '…'; CREATE SCHEMA probe AUTHORIZATION ha_probe;
#   そしてそのパスワードで Secret pg-probe(username=ha_probe)。パスワードは画面 · リポジトリに置かない。
#
#   判定: 失敗した番号は結果が分からない(コミットされたかも) — 失ったコミットの数から除く。「失ったコミット」= ack を受けたのに今の主にない番号。
#   停止 = 隣り合う二つの ack の間の最長の間隔(ポッドの /proc/uptime — 壁時計ではなく単調時計)。
set -euo pipefail

PROBE_NS="${PROBE_NS:-pg-ha}"
PROBE_SECRET="${PROBE_SECRET:-pg-probe}"
PGDATABASE="${PGDATABASE:-postgres}"
PROBE_IMAGE="${PROBE_IMAGE:-mirror.gcr.io/postgres:16-alpine@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d}"
APP_NS="${APP_NS:-ecommerce}"
PROBE_NODE="${PROBE_NODE:-}"

die() { echo "🔴 $*" >&2; exit 1; }

cmd="${1:-}"; name="${2:-}"
[ -n "$cmd" ] && [ -n "$name" ] || die "使い方: $0 start|stop|report <名前>"
[[ "$name" =~ ^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$ ]] || die "名前は小文字 · 数字 · - で 32 文字まで: $name"
pod="pgprobe-$name"

# 実習クラスターだけ — ops/53 の lab_cluster_or_die と同じ判定(APP_PUBLIC_URL が本番のアドレスなら拒否)
command -v kubectl >/dev/null 2>&1 || die "kubectl が必要"
url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
    || die "ecommerce-config を読めなかった — kubectl コンテキストが実習クラスタか"
case "$url" in
    *ysyproject.com*) die "本番クラスタだ(APP_PUBLIC_URL=$url) — 障害再現はラボだけで(docs/83 §1)" ;;
    "") die "APP_PUBLIC_URL が空 — 実習クラスターか確かめられない" ;;
esac

case "$cmd" in
start)
    [ -n "${PGHOST:-}" ] || die "PGHOST が必要(例: pg-rw.pg-ha.svc.cluster.local)"
    [[ "$PGHOST" =~ ^[a-z0-9.-]+$ ]] || die "PGHOST がおかしい: $PGHOST"
    kubectl -n "$PROBE_NS" get secret "$PROBE_SECRET" >/dev/null 2>&1 || die "Secret $PROBE_NS/$PROBE_SECRET がない(冒頭コメントの準備)"
    kubectl -n "$PROBE_NS" get pod "$pod" >/dev/null 2>&1 && die "ポッド $pod がもうある — 別の名前で"
    selector="ecommerce.io/role: app"
    if [ -n "$PROBE_NODE" ]; then
        [[ "$PROBE_NODE" =~ ^[a-z0-9.-]+$ ]] || die "PROBE_NODE がおかしい: $PROBE_NODE"
        selector="kubernetes.io/hostname: $PROBE_NODE"
    fi
    kubectl -n "$PROBE_NS" apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $pod
  labels: { app: pg-write-probe }
spec:
  restartPolicy: Never
  nodeSelector: { $selector }
  containers:
    - name: probe
      image: $PROBE_IMAGE
      env:
        - { name: PGHOST, value: "$PGHOST" }
        - { name: PGDATABASE, value: "$PGDATABASE" }
        - { name: PGCONNECT_TIMEOUT, value: "2" }
        - { name: PGSSLMODE, value: "require" }
        - { name: PGUSER, valueFrom: { secretKeyRef: { name: $PROBE_SECRET, key: username } } }
        - { name: PGPASSWORD, valueFrom: { secretKeyRef: { name: $PROBE_SECRET, key: password } } }
      resources: { requests: { cpu: 20m, memory: 32Mi }, limits: { memory: 128Mi } }
      command: ["/bin/sh", "-c"]
      args:
        - |
          psql -v ON_ERROR_STOP=1 -qc "create table if not exists probe.ha_probe(seq bigint primary key, at timestamptz not null default clock_timestamp())" || exit 1
          i=\$(psql -Atc "select coalesce(max(seq),0) from probe.ha_probe"); i=\$((i+1))
          read up _ < /proc/uptime; echo "start \$i \$(date +%s) \$up"
          while [ ! -f /tmp/stop ]; do
            if timeout 3 psql -qAtc "insert into probe.ha_probe(seq) values (\$i)" >/dev/null 2>&1; then
              read up _ < /proc/uptime; echo "ack \$i \$(date +%s) \$up"
            else
              read up _ < /proc/uptime; echo "fail \$i \$(date +%s) \$up"; sleep 0.2
            fi
            i=\$((i+1))
          done
          read up _ < /proc/uptime; echo "stop \$i \$(date +%s) \$up"
          sleep 3600
EOF
    kubectl -n "$PROBE_NS" wait --for=condition=Ready "pod/$pod" --timeout=120s >/dev/null || die "ポッドが起動しなかった: $pod"
    sleep 3
    kubectl -n "$PROBE_NS" logs "$pod" | grep -q '^ack ' || die "最初の ack がない — kubectl -n $PROBE_NS logs $pod"
    echo "✅ $pod → $PGHOST (書き込み開始)"
    ;;
stop)
    kubectl -n "$PROBE_NS" exec "$pod" -- touch /tmp/stop
    echo "✅ $pod 書き込み停止 — report は 1 時間以内に"
    ;;
report)
    log="$(kubectl -n "$PROBE_NS" logs "$pod")"
    acks="$(printf '%s\n' "$log" | awk '$1=="ack"{print $2}')"
    [ -n "$acks" ] || die "ack が一つもない"
    # head で先頭行だけ読むと printf が SIGPIPE(141)で死に、pipefail · set -e が黙って終わらせる(ラボで report 行が一度抜けた) — 入力を全部読む awk で。
    lo="$(printf '%s\n' "$acks" | awk 'NR==1')"; hi="$(printf '%s\n' "$acks" | awk 'END{print}')"
    have="$(kubectl -n "$PROBE_NS" exec "$pod" -- psql -Atc "select seq from probe.ha_probe where seq between $lo and $hi")" \
        || die "今の主に届かなかった — 失ったコミットは数えられない"
    lost="$(comm -23 <(printf '%s\n' "$acks" | sort) <(printf '%s\n' "$have" | sort) | wc -l | tr -d ' ')"
    printf '%s\n' "$log" | awk -v lost="$lost" '
        $1=="ack"  { n++; if (prev != "") { g = $4 - prev; if (g > gap) { gap = g; gapEnd = $3 } } prev = $4 }
        $1=="fail" { f++; if (firstFail == "") firstFail = $3; lastFail = $4 }
        END {
            printf "ack %d · fail %d · 最長の停止 %.2f秒(終わり %s, epoch) · 最初の失敗 %s · 失ったコミット %d\n", n, f, gap, gapEnd, (firstFail == "" ? "-" : firstFail), lost
            # 最後の ack の後も失敗が続いたなら、その停止は二つの ack の間として捕まらない — 別に知らせる
            if (lastFail != "" && lastFail > prev) printf "⚠️ 最後の ack の後 %.2f秒の間失敗だけ — 書き込みが戻らないまま終わった\n", lastFail - prev
        }'
    ;;
*) die "知らないコマンド: $cmd" ;;
esac
