#!/usr/bin/env bash
#
# 運用アクション ㊼ — 共用 Kafka をブローカー兼 KRaft コントローラー 3 台へ(docs/126 §4-2 K1 〜 K7)。マニフェストは k8s-overlays/kafka-ha。
#
# 使い方:
#   ./ops/78-kafka-ha.sh render           # マニフェストそのまま(重ねがけはファイル一つ — kustomize なし)
#   ./ops/78-kafka-ha.sh diff             # ↔ クラスタ(ecommerce.io/infra=kafka-ha)
#   ./ops/78-kafka-ha.sh apply-manifest   # K1 — 差分を見せて尋ねる — そのラベルだけ。旧 kafka には触れない
#   ./ops/78-kafka-ha.sh status           # 新しい 3 台(Pod · クォーラム · ブローカー · ISR 不足のパーティション · トピック数) · 旧(トピック数 · グループ遅延) · アプリの KAFKA_URL
#   ./ops/78-kafka-ha.sh topics           # K2 — 旧クラスタのトピックをすべて新しい 3 台へ(同じパーティション数 · RF 3 · トピック設定そのまま)。あるものは飛ばす
#   ./ops/78-kafka-ha.sh mirror-start     # K3 の終わり — 尻尾ミラー(MirrorMaker 2、kafka-ha-mirror.yaml)を立て、移し始めを待つ
#   ./ops/78-kafka-ha.sh cutover-check    # K4 の直前 — ミラーが動く · 旧 DLT 空 · 旧グループ遅延 0(LAG_MAX) · 新ブローカー 3 · ISR 不足 0 ·
#                                         #   旧トピックがすべて新に。通れば旧クラスタの末尾オフセットを記録する(tail の基準)
#   ./ops/78-kafka-ha.sh tail             # K5 — その後旧クラスタに書かれたメッセージ(尻尾)をトピックごとに数える · ミラーが移しきったか · 旧グループ遅延
#   ./ops/78-kafka-ha.sh mirror-stop      # K5 の終わり — 旧 kafka に QUIET 秒新しい書き込みがなくミラーが尻尾を移しきったらミラーを 0 に
#   ./ops/78-kafka-ha.sh retire-previous  # K7 — 旧 kafka を 0 に(消さない · PVC 残す)。アプリが新 · 尻尾を移しきった · ミラー停止のときだけ
#   ./ops/78-kafka-ha.sh retire-new       # 戻し — 新しい 3 台を 0 に。アプリがまだ旧 kafka を指すときだけ
#
# アプリ側の変更(k8s/10 の KAFKA_URL を新しい 3 台の名前に)はこのスクリプトでは行わない — 切り替えコミット(K4) → ops/28 --config-only + 再起動。
# 尻尾ミラー(docs/126 §4-3 ①): ミラーは latest から移す — だから cutover-check の記録より先に立てる(cutover-check がミラーの稼働を見る)。
# ミラーなしなら NO_MIRROR=1(尻尾は手で — §4-3 ②)。
#
# 環境変数: NS(kafka) · OLD(deploy/kafka) · NEW_POD(kafka-ha-a-0) · APP_NS(ecommerce) · YES=1(確認の質問を飛ばす)
#   · STATE_DIR(末尾オフセットの記録、既定 ~/.ecommerce-msa/kafka-ha) · CLI_HEAP(Pod 内 CLI のヒープ、既定 -Xmx128m)
#   · NO_MIRROR=1(ミラーなし) · MIRROR_WAIT(移し始めを待つ秒、180) · QUIET(mirror-stop が旧 kafka の静かさを見る秒、30)
#   · RESET_MIRROR=1(mirror-start — 前回のミラーの記録を消して latest から)
# 🔒 メッセージの中身は読まない — トピック名 · オフセット · 数だけ。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-status}"
NS="${NS:-kafka}"
OLD="${OLD:-deploy/kafka}"
NEW_POD="${NEW_POD:-kafka-ha-a-0}"
APP_NS="${APP_NS:-ecommerce}"
MANIFEST="${MANIFEST:-$ROOT/k8s-overlays/kafka-ha/kafka-ha.yaml}"
LABEL="ecommerce.io/infra=kafka-ha"
MIRROR_MANIFEST="${MIRROR_MANIFEST:-$ROOT/k8s-overlays/kafka-ha/kafka-ha-mirror.yaml}"
MIRROR_LABEL="ecommerce.io/infra=kafka-ha-mirror"
MIRROR_DEPLOY="deploy/kafka-ha-mirror"
# ミラー(MirrorMaker 2)が新しい 3 台に残す「どこまで移したか」の記録 — Connect のオフセットトピック(mm2-offsets.<元>.internal)
MIRROR_OFFSETS="mm2-offsets.old.internal"
NEW_STS="kafka-ha-a kafka-ha-d kafka-ha-s"
NEW_PODS="kafka-ha-a-0 kafka-ha-d-0 kafka-ha-s-0"
NEW_HOST_PART="kafka-ha.kafka.svc.cluster.local"
STATE_DIR="${STATE_DIR:-$HOME/.ecommerce-msa/kafka-ha}"
SNAPSHOT="$STATE_DIR/old-end-offsets.txt"
CLI_HEAP="${CLI_HEAP:--Xmx128m}"
BS="localhost:9092"

say()  { printf '>>> %s\n' "$*"; }
ok()   { printf '  ✅ %s\n' "$*"; }
bad()  { printf '  ❌ %s\n' "$*"; }
warn() { printf '  ⚠️  %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

kc() { kubectl -n "$NS" "$@"; }
# Pod 内の Kafka CLI — コンテナの KAFKA_HEAP_OPTS(ブローカーのヒープ 512m)を引き継ぐと上限 1Gi でブローカーと一緒に OOM になる(k8s/90 実測)。
kx()     { local p="$1"; shift; kc exec "$p" -c kafka -- env KAFKA_HEAP_OPTS="$CLI_HEAP" KAFKA_JMX_OPTS= "$@"; }
kx_old() { kx "$OLD" "$@"; }
kx_new() { kx "$NEW_POD" "$@"; }

confirm() {
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "確認の質問に答える端末がない — 変えるなら YES=1 で明示する"
    local a
    read -r -p "  $1 — 進めますか? [y/N] " a
    case "$a" in y|Y) ;; *) die "中止する" ;; esac
}

pod_up() { [ "$(kc get pod "$1" -o jsonpath='{.status.phase}' 2>/dev/null || true)" = Running ]; }
new_up() { local p; for p in $NEW_PODS; do pod_up "$p" || return 1; done; }
# アプリの KAFKA_URL(ConfigMap) — 新しい 3 台を指しているか
app_url() { kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.KAFKA_URL}' 2>/dev/null || true; }
app_on_new() { case "$(app_url)" in *"$NEW_HOST_PART"*) return 0 ;; *) return 1 ;; esac; }

# トピック一覧 — 'Topic: <名前> … PartitionCount: <n> … Configs: <k=v,…>' の行だけ(パーティション行は除く)、内部(__*)は除く。
# 出力: 名前<TAB>パーティション数<TAB>設定(カンマ区切り、なければ空)
topic_table() {
    awk -F'\t' '
        $1 ~ /^Topic: / && $0 ~ /PartitionCount:/ {
            name = ""; parts = ""; conf = ""
            for (i = 1; i <= NF; i++) {
                f = $i; gsub(/^[ \t]+|[ \t]+$/, "", f)
                if (f ~ /^Topic: /) name = substr(f, 8)
                else if (f ~ /^PartitionCount: /) parts = substr(f, 17)
                else if (f ~ /^Configs: ?/) { conf = f; sub(/^Configs: ?/, "", conf) }
            }
            if (name != "" && name !~ /^__/) printf "%s\t%s\t%s\n", name, parts, conf
        }'
}
old_topics() { kx_old kafka-topics --bootstrap-server "$BS" --describe 2>/dev/null | topic_table; }
new_topics() { kx_new kafka-topics --bootstrap-server "$BS" --describe 2>/dev/null | topic_table; }

# グループ遅延の合計 — 'GROUP TOPIC PARTITION CURRENT LOG-END LAG …' の LAG(数字だけ)。出力: グループ<TAB>遅延
# Kafka Streams の内部トピック(<アプリ id>-…-repartition · -changelog)は数えない — 負荷が流れる間は commit 間隔(既定 30 秒)ぶん常に数件残り
# 0 にならない(ラボ P1-1: 12 回すべて saga-projection=5 〜 11 で失敗)。新クラスタの Streams は元トピックから作り直す。INTERNAL_LAG=1 で含める。
group_lag() {
    awk -v internal="${INTERNAL_LAG:-0}" '
         internal != "1" && $2 ~ /-(repartition|changelog)$/ { next }
         NF >= 6 && $1 != "GROUP" && $6 ~ /^[0-9]+$/ { lag[$1] += $6; seen[$1] = 1 }
         NF >= 6 && $1 != "GROUP" { seen[$1] = 1 }
         END { for (g in seen) printf "%s\t%d\n", g, lag[g] + 0 }' | sort
}
old_group_lag() { kx_old kafka-consumer-groups --bootstrap-server "$BS" --describe --all-groups 2>/dev/null | group_lag; }

# 末尾オフセット — 'topic:partition:offset' の行。--time -1 = 末尾、-2 = 先頭。
old_offsets() { kx_old kafka-get-offsets --bootstrap-server "$BS" --time "$1" 2>/dev/null | grep -E '^[^:]+:[0-9]+:[0-9]+$' || true; }

# 新しい 3 台 — クォーラムの投票者 · 登録ブローカー数 · ISR 不足のパーティション数
new_voters()  { kx_new kafka-metadata-quorum --bootstrap-server "$BS" describe --status 2>/dev/null | sed -n 's/^CurrentVoters:[[:space:]]*//p' | sed -n 1p; }
new_leader()  { kx_new kafka-metadata-quorum --bootstrap-server "$BS" describe --status 2>/dev/null | sed -n 's/^LeaderId:[[:space:]]*//p' | sed -n 1p; }
new_brokers() { kx_new kafka-broker-api-versions --bootstrap-server "$BS" 2>/dev/null | grep -c '(id: ' || true; }
new_under()   { kx_new kafka-topics --bootstrap-server "$BS" --describe --under-replicated-partitions 2>/dev/null | grep -c 'Partition:' || true; }

# join の組み合わせは列で並べた入力が要る — 行全体で並べると 'a/1:5' と 'a/10:3' の順が join とずれて組を逃す。
ksort() { LC_ALL=C sort -t: -k1,1; }

# ブローカー内部(__*) · Streams 内部(-repartition · -changelog) — 移す対象ではない(新クラスタで自ら作り直される、ラボ P1-1)
not_internal() { awk -F: -v internal="${INTERNAL_LAG:-0}" '{ split($1, a, "/"); if (a[1] ~ /^__/ || (internal != "1" && a[1] ~ /-(repartition|changelog)$/)) next; print }'; }

# ミラー — Pod が準備でき「移し始め(replicating … old->new)」のログがあるか
mirror_ready_replicas() { kc get "$MIRROR_DEPLOY" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true; }
mirror_replicating() {
    [ "$(mirror_ready_replicas)" = 1 ] || return 1
    # grep -q は最初の一致で終わり kubectl logs が SIGPIPE で失敗、pipefail が判定を「いいえ」に反転する — 最後まで読む(ラボ P1-1 やり直し: ミラーは移しているのに 180 秒待ちが失敗)
    kc logs "$MIRROR_DEPLOY" --tail=-1 2>/dev/null | grep 'replicating .* old->new' >/dev/null
}
# ミラーが移した最後のレコードのオフセット — 'topic/part:offset'(キーごとの最後の値)。キー '["MirrorSourceConnector",{"cluster":"old","partition":0,"topic":"order"}]'
# · 値 '{"offset":123}'。メッセージの中身ではなくミラー自身の記録。
mirror_offsets() {
    kx_new kafka-console-consumer --bootstrap-server "$BS" --topic "$MIRROR_OFFSETS" --from-beginning --timeout-ms 8000 \
        --property print.key=true --property key.separator='|' 2>/dev/null \
    | awk -F'|' '{ t = ""; p = ""; o = ""
          if (match($1, /"topic":"[^"]*"/)) t = substr($1, RSTART + 9, RLENGTH - 10)
          if (match($1, /"partition":[0-9]+/)) p = substr($1, RSTART + 12, RLENGTH - 12)
          if (match($2, /"offset":[0-9]+/)) o = substr($2, RSTART + 9, RLENGTH - 9)
          if (t != "" && p != "" && o != "") last[t "/" p] = o }
        END { for (k in last) print k ":" last[k] }' | ksort
}
# 旧クラスタのそのパーティションでオフセット <from> 以上のコミット済みレコードがあるか — read_committed で一つだけ、値は出さない(オフセットだけ)。
# 末尾オフセットにはトランザクションのマーカー(サガの戻し · saga-projection はトランザクションで書く)が挟まり「末尾 - 1」がレコードとは限らず、オフセットの計算では決められない。
old_has_record_from() {
    local tp="$1" from="$2"
    kx_old kafka-console-consumer --bootstrap-server "$BS" --topic "${tp%/*}" --partition "${tp##*/}" --offset "$from" \
        --max-messages 1 --timeout-ms "${PROBE_MS:-4000}" --isolation-level read_committed \
        --property print.offset=true --property print.value=false 2>/dev/null | grep '^Offset:' >/dev/null
}

cmd_render() { cat "$MANIFEST"; }

cmd_diff() {
    [ -f "$MANIFEST" ] || die "マニフェストがない: $MANIFEST"
    local rc=0
    kubectl diff -l "$LABEL" -f "$MANIFEST" || rc=$?
    # kubectl diff: 0 = 同じ · 1 = 違う · それ以外 = エラー
    [ "$rc" -le 1 ] || die "kubectl diff 失敗(rc=$rc)"
    return 0
}

cmd_apply_manifest() {
    [ -f "$MANIFEST" ] || die "マニフェストがない: $MANIFEST"
    say "差分(そのラベルだけ — 旧 kafka には触れない)"
    cmd_diff
    confirm "新しい 3 台を $NS に立てる(アプリは旧 kafka のまま)"
    kubectl apply -l "$LABEL" -f "$MANIFEST"
    local s
    for s in $NEW_STS; do kc rollout status "sts/$s" --timeout=600s; done
    ok "新しい 3 台が立った — 次: ./ops/78-kafka-ha.sh status → topics"
}

cmd_status() {
    local p n=0 voters leader brokers under url
    say "新しい 3 台(kafka-ha)"
    for p in $NEW_PODS; do pod_up "$p" && n=$((n + 1)); done
    echo "  Pod Running: $n/3"
    if [ "$n" -gt 0 ] && pod_up "$NEW_POD"; then
        voters="$(new_voters)"; leader="$(new_leader)"; brokers="$(new_brokers)"; under="$(new_under)"
        echo "  クォーラムの投票者: ${voters:-?} · リーダー: ${leader:-?} · 登録ブローカー: ${brokers:-?} · ISR 不足のパーティション: ${under:-?}"
        echo "  トピック: $(new_topics | wc -l | tr -d ' ')"
    fi
    if [ "$(mirror_ready_replicas)" = 1 ]; then
        echo "  尻尾ミラー: $(mirror_replicating && echo '移している(old->new)' || echo '立ったがまだ移していない')"
    else
        echo "  尻尾ミラー: 動いていない"
    fi
    say "旧 kafka($OLD)"
    echo "  トピック: $(old_topics | wc -l | tr -d ' ')"
    echo "  グループ遅延の合計: $(old_group_lag | awk -F'\t' '{ s += $2 } END { print s + 0 }')"
    url="$(app_url)"
    say "アプリの KAFKA_URL: $(app_on_new && echo '新しい 3 台' || echo '旧 kafka')"
    [ -f "$SNAPSHOT" ] && echo "  末尾オフセットの記録: $SNAPSHOT($(wc -l < "$SNAPSHOT" | tr -d ' ') 行)"
    [ -n "$url" ] || warn "ecommerce-config の KAFKA_URL を読めなかった"
}

cmd_topics() {
    new_up || die "新しい 3 台がすべて立っていない — apply-manifest · status が先"
    local old new name parts conf made=0 skipped=0 differ=0 args have
    old="$(old_topics)"; new="$(new_topics)"
    [ -n "$old" ] || die "旧 kafka のトピックを読めなかった"
    while IFS=$'\t' read -r name parts conf; do
        [ -n "$name" ] || continue
        have="$(awk -F'\t' -v t="$name" '$1 == t { print $2 }' <<< "$new")"
        if [ -n "$have" ]; then
            if [ "$have" != "$parts" ]; then
                warn "$name — 新しい 3 台にすでにあり、パーティション数が違う(旧 $parts · 新 $have) — 手で見る"
                differ=$((differ + 1))
            fi
            skipped=$((skipped + 1)); continue
        fi
        args=(kafka-topics --bootstrap-server "$BS" --create --topic "$name" --partitions "$parts" --replication-factor 3)
        if [ -n "$conf" ]; then
            local kv
            IFS=',' read -r -a kvs <<< "$conf"
            for kv in "${kvs[@]}"; do
                # min.insync.replicas はブローカーの既定値(2)に従う — 旧クラスタの 1 を移さない
                case "$kv" in min.insync.replicas=*|"") continue ;; esac
                args+=(--config "$kv")
            done
        fi
        kx_new "${args[@]}" >/dev/null
        made=$((made + 1))
    done <<< "$old"
    ok "作成 $made · 既存 $skipped · パーティション数違い $differ"
    [ "$differ" = 0 ] || return 1
}

cmd_cutover_check() {
    local fail=0 dlt lag brokers under missing
    say "尻尾ミラー"
    if [ "${NO_MIRROR:-}" = 1 ]; then
        warn "NO_MIRROR=1 — ミラーなし。尻尾は tail で数え手で移す(docs/126 §4-3 ②)"
    elif mirror_replicating; then
        ok "ミラーが移している(old->new)"
    else
        # ミラーは latest から移す — 記録の後に立てるとその間に書かれた尻尾は誰も移さない
        bad "ミラーが動いていない — mirror-start が先(記録より先に立っている必要がある)"; fail=1
    fi
    say "旧 kafka"
    # オフセットが読めなければ(CLI 失敗) 下の DLT · 尻尾の判定がすべて「空」に見える — 先に止める
    [ -n "$(old_offsets -1)" ] || die "旧 kafka のオフセットを読めなかった($OLD) — kubectl exec · kafka-get-offsets を確認"
    # DLT に残ったメッセージ = 末尾 - 先頭(保持で消えた分は先頭が上がる)
    dlt="$(LC_ALL=C join -t: -j1 <(old_offsets -1 | awk -F: '$1 ~ /\.DLT$/ { print $1"/"$2":"$3 }' | ksort) \
                        <(old_offsets -2 | awk -F: '$1 ~ /\.DLT$/ { print $1"/"$2":"$3 }' | ksort) \
           | awk -F: '{ d = $2 - $3; if (d > 0) { split($1, a, "/"); n[a[1]] += d } } END { for (t in n) printf "%s=%d ", t, n[t] }')"
    if [ -n "$dlt" ]; then bad "DLT にメッセージが残っている: $dlt— ops/56 list で整理(docs/126 §4-2 K3)"; fail=1; else ok "DLT は空"; fi
    # LAG_MAX — お客様が流れる窓では commit 間隔ぶん常に数件残る(ラボ P1-1: order-status 2 · 内部トピック 7)。そのときは小さな許容値で通し
    # 本当の判定は切り替え後の tail(旧グループ遅延 0 · 尻尾 0)が行う。既定 0 — 静かな窓。
    lag="$(old_group_lag | awk -F'\t' -v max="${LAG_MAX:-0}" '$2 > max { printf "%s=%s ", $1, $2 }')"
    if [ -n "$lag" ]; then bad "グループ遅延が残っている(許容 ${LAG_MAX:-0}): $lag"; fail=1; else ok "グループ遅延 ≤ ${LAG_MAX:-0}"; fi
    say "新しい 3 台"
    if ! new_up; then
        bad "新しい 3 台の Pod がすべて立っていない"; fail=1
    else
        brokers="$(new_brokers)"; under="$(new_under)"
        if [ "$brokers" = 3 ]; then ok "ブローカー 3"; else bad "登録ブローカー ${brokers:-?}(3 であるべき)"; fail=1; fi
        if [ "$under" = 0 ]; then ok "ISR 不足のパーティション 0"; else bad "ISR 不足のパーティション ${under:-?}"; fail=1; fi
        missing="$(LC_ALL=C join -t$'\t' -v1 <(old_topics | cut -f1 | LC_ALL=C sort) <(new_topics | cut -f1 | LC_ALL=C sort) | tr '\n' ' ')"
        if [ -n "$missing" ]; then bad "新しい 3 台にないトピック: $missing— topics が先"; fail=1; else ok "旧トピックがすべて新しい 3 台に"; fi
    fi
    [ "$fail" = 0 ] || die "切り替え前の確認に失敗 — 上の ❌ を直してからもう一度"
    mkdir -p "$STATE_DIR"
    old_offsets -1 > "$SNAPSHOT"
    ok "通過 — 旧の末尾オフセットを記録した($SNAPSHOT, $(wc -l < "$SNAPSHOT" | tr -d ' ') 行)。すぐ KAFKA_URL 切り替えコミット → ops/28 --config-only + 再起動 → tail"
}

# 尻尾のパーティション — 記録の後に旧クラスタへ書かれたもの。出力: 'topic/part:今の末尾:記録した末尾'(今の末尾 > 記録した末尾だけ)
tail_partitions() {
    [ -f "$SNAPSHOT" ] || die "末尾オフセットの記録がない — cutover-check が先($SNAPSHOT)"
    [ -n "$(old_offsets -1)" ] || die "旧 kafka のオフセットを読めなかった($OLD) — 尻尾を数えられない"
    # -a1 -e 0: 記録にないトピック · パーティション(記録の後に旧クラスタで新しくできたもの)も 0 から数える — 組だけ数えるとそのメッセージが尻尾から漏れる
    LC_ALL=C join -t: -a1 -e 0 -o 0,1.2,2.2 <(old_offsets -1 | awk -F: '{ print $1"/"$2":"$3 }' | ksort) \
        <(awk -F: '{ print $1"/"$2":"$3 }' "$SNAPSHOT" | ksort) \
        | not_internal | awk -F: '$2 > $3'
}

# 尻尾 = トピックごとの数。入力 tail_partitions · 出力: トピック<TAB>数
tail_counts() { awk -F: '{ split($1, a, "/"); n[a[1]] += $2 - $3 } END { for (t in n) printf "%s\t%d\n", t, n[t] }' | sort; }

# ミラーが移しきれていない尻尾のパーティション — ミラーの最後のオフセットが「末尾 - 1」以上なら移した。そうでなければその後(または記録した末尾から)にコミット済みレコードが
# 旧クラスタに残っているか一つだけ見る — なければ残りの枠はトランザクションのマーカーだけ。入力 tail_partitions · 出力は同じ形(移せていないものだけ)。
tail_unmirrored() {
    local parts mirrored tp end snap m from
    parts="$(cat)"
    [ -n "$parts" ] || return 0
    if [ "${NO_MIRROR:-}" = 1 ]; then printf '%s\n' "$parts"; return 0; fi
    mirrored="$(mirror_offsets)"
    while IFS=: read -r tp end snap m; do
        [ -n "$tp" ] || continue
        if [ -n "$m" ] && [ "$m" -ge $((end - 1)) ]; then continue; fi
        from="$snap"
        if [ -n "$m" ] && [ $((m + 1)) -gt "$from" ]; then from=$((m + 1)); fi
        old_has_record_from "$tp" "$from" && printf '%s:%s:%s\n' "$tp" "$end" "$snap"
    done < <(LC_ALL=C join -t: -a1 -o 0,1.2,1.3,2.2 <(printf '%s\n' "$parts" | ksort) <(printf '%s\n' "$mirrored"))
    return 0
}

cmd_tail() {
    local parts t left lag
    parts="$(tail_partitions)"
    t="$(tail_counts <<< "$parts")"
    if [ -z "$parts" ]; then
        ok "尻尾 0 — 記録の後に旧 kafka へ書かれたメッセージはない"
    else
        left="$(tail_unmirrored <<< "$parts")"
        if [ -z "$left" ]; then
            ok "尻尾 $(awk -F'\t' '{ s += $2 } END { print s + 0 }' <<< "$t")(トピック $(wc -l <<< "$t" | tr -d ' ')) — ミラーがすべて新しい 3 台へ移した(オフセット数 · トランザクションのマーカーを含む)"
            awk -F'\t' '{ printf "      %s %s\n", $1, $2 }' <<< "$t"
        else
            bad "記録の後に旧 kafka へ書かれたメッセージ(尻尾):"
            awk -F'\t' -v left="$(awk -F: '{ split($1, a, "/"); print a[1] }' <<< "$left" | sort -u | tr '\n' ' ')" '
                BEGIN { n = split(left, l, " "); for (i = 1; i <= n; i++) miss[l[i]] = 1 }
                { printf "      %s %s%s\n", $1, $2, ($1 in miss) ? " — 新しい 3 台へ移せていない" : "" }' <<< "$t"
            if [ "${NO_MIRROR:-}" = 1 ]; then
                echo "    — ミラーなし(NO_MIRROR=1): まだ旧アドレスに書く Pod があるか · そのメッセージを手で移すか(docs/126 §4-3 ②)"
            else
                echo "    — ミラーがまだ追いついている途中(記録周期 数秒) · 止まっていないか(kubectl -n $NS logs $MIRROR_DEPLOY) · ミラーが記録の後に立っていないか"
            fi
        fi
    fi
    lag="$(old_group_lag | awk -F'\t' '$2 > 0 { printf "%s=%s ", $1, $2 }')"
    [ -z "$lag" ] || warn "旧 kafka のグループ遅延: $lag"
    [ -z "$parts" ] || [ -z "$left" ]
}

cmd_mirror_start() {
    [ -f "$MIRROR_MANIFEST" ] || die "ミラーのマニフェストがない: $MIRROR_MANIFEST"
    new_up || die "新しい 3 台がすべて立っていない — apply-manifest · status が先"
    # ミラーは latest から — アプリがもう新しい 3 台ならその間に旧 kafka へ書かれた尻尾はミラーに見えない
    app_on_new && die "アプリの KAFKA_URL がもう新しい 3 台だ — ミラーは切り替え(K4)の前に立てる(latest から移す)"
    local missing
    # ミラーはトピック設定(コンパクション · 保持)を移さない — 新しい 3 台にないトピックをミラーが既定値で作らないよう topics が先
    missing="$(LC_ALL=C join -t$'\t' -v1 <(old_topics | cut -f1 | LC_ALL=C sort) <(new_topics | cut -f1 | LC_ALL=C sort) | tr '\n' ' ')"
    [ -z "$missing" ] || die "新しい 3 台にないトピック: $missing— topics が先"
    # 前回の記録が残っていればミラーは latest ではなくその位置から続けて移す — 止まっていた間に旧 kafka へ書かれたもの(旧コンシューマーが
    # 処理済みのもの)を新しい 3 台にもう一度書く。動いていないときだけ見る(動いていればもう移している)。
    if [ "$(kc get "$MIRROR_DEPLOY" -o jsonpath='{.spec.replicas}' 2>/dev/null || true)" != 1 ] && [ -n "$(mirror_offsets)" ]; then
        [ "${RESET_MIRROR:-}" = 1 ] || die "前回のミラーの記録($MIRROR_OFFSETS)が残っている — その位置から続けて移すとその間に書かれたものを新しい 3 台にもう一度書く。RESET_MIRROR=1 ならその記録を消して latest から"
        confirm "前回のミラーの記録トピック $MIRROR_OFFSETS を新しい 3 台から消す"
        kx_new kafka-topics --bootstrap-server "$BS" --delete --topic "$MIRROR_OFFSETS" >/dev/null
        ok "前回の記録を消した"
    fi
    confirm "尻尾ミラー(旧 kafka → 新しい 3 台、latest から)を立てる"
    kubectl apply -l "$MIRROR_LABEL" -f "$MIRROR_MANIFEST"
    kc rollout status "$MIRROR_DEPLOY" --timeout=300s
    local waited=0
    until mirror_replicating; do
        [ "$waited" -lt "${MIRROR_WAIT:-180}" ] || die "ミラーが ${MIRROR_WAIT:-180} 秒以内に移し始めなかった — kubectl -n $NS logs $MIRROR_DEPLOY"
        sleep 5; waited=$((waited + 5))
    done
    ok "ミラーが移している(old->new) — 次: cutover-check"
}

cmd_mirror_stop() {
    app_on_new || die "アプリの KAFKA_URL はまだ旧 kafka — 切り替え(K4)の後だけ"
    local a b changed
    a="$(old_offsets -1 | awk -F: '{ print $1"/"$2":"$3 }' | not_internal | ksort)"
    [ -n "$a" ] || die "旧 kafka のオフセットが読めなかった($OLD)"
    say "旧 kafka に ${QUIET:-30} 秒間新しい書き込みがないか"
    # ミラーの記録周期より長く見る — 終わった書き込みの最後のレコードまで記録に入る
    sleep "${QUIET:-30}"
    b="$(old_offsets -1 | awk -F: '{ print $1"/"$2":"$3 }' | not_internal | ksort)"
    changed="$(LC_ALL=C join -t: -a2 -e 0 -o 0,1.2,2.2 <(printf '%s\n' "$a") <(printf '%s\n' "$b") \
               | awk -F: '$2 != $3 { split($1, t, "/"); print t[1] }' | sort -u | tr '\n' ' ')"
    [ -z "$changed" ] || die "旧 kafka にまだ書く Pod がある: $changed— ロールアウトが終わったか · 旧アドレスを握る Pod(status · tail)"
    ok "新しい書き込みなし"
    cmd_tail || die "ミラーが尻尾を移しきれていない — ミラーを止めない"
    confirm "ミラー($MIRROR_DEPLOY)を 0 に(消さない)"
    kc scale "$MIRROR_DEPLOY" --replicas=0
    ok "ミラー 0 — 次: retire-previous"
}

cmd_retire_previous() {
    app_on_new || die "アプリの KAFKA_URL はまだ旧 kafka — 切り替え(K4)の後だけ"
    cmd_tail || die "尻尾が残っている — 移すか捨てるか決めてから"
    # ミラーが動いていれば旧 kafka を下げた瞬間ミラーがエラーで回る — 先に mirror-stop(静かさ · 移しきりを見る)
    [ "$(kc get "$MIRROR_DEPLOY" -o jsonpath='{.spec.replicas}' 2>/dev/null || true)" != 1 ] || die "ミラーがまだ動いている — mirror-stop が先"
    confirm "旧 kafka($OLD)を 0 に(PVC は残す — 戻すなら 1)"
    kc scale "$OLD" --replicas=0
    ok "旧 kafka 0 — 戻し: kubectl -n $NS scale $OLD --replicas=1 + KAFKA_URL を戻す(docs/126 §4-4)"
}

cmd_retire_new() {
    app_on_new && die "アプリの KAFKA_URL が新しい 3 台を指している — 先に KAFKA_URL を戻す"
    confirm "新しい 3 台を 0 に(PVC は残す)"
    local s
    for s in $NEW_STS; do kc scale "sts/$s" --replicas=0; done
    ok "新しい 3 台 0"
}

case "$ACTION" in
    render)           cmd_render ;;
    diff)             cmd_diff ;;
    apply-manifest)   cmd_apply_manifest ;;
    status)           cmd_status ;;
    topics)           cmd_topics ;;
    mirror-start)     cmd_mirror_start ;;
    cutover-check)    cmd_cutover_check ;;
    tail)             cmd_tail ;;
    mirror-stop)      cmd_mirror_stop ;;
    retire-previous)  cmd_retire_previous ;;
    retire-new)       cmd_retire_new ;;
    help|-h|--help)   sed -n '2,31p' "$0" ;;
    *) die "不明な動作: $ACTION (render · diff · apply-manifest · status · topics · mirror-start · cutover-check · tail · mirror-stop · retire-previous · retire-new)" ;;
esac
