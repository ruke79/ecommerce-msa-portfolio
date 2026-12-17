#!/usr/bin/env bash
# 運用アクション ② — トピックの事前作成: DLT 25種(下の TOPICS — docs/12 §1 の 2026-07 の一覧から増えた) + コンパクションの状態トピック(docs/38 §1.17)
#
# ブローカーが auto.create.topics.enable=false の場合 DLT の発行が失敗するので、あらかじめ作る。
# (auto-create が有効でも、パーティション/保存ポリシーを明示的に管理する方が安全だ)
#
# ── なぜコンパクショントピックがここに入り込んだか ──────────────────────
#
# saga-projection(Kafka Streams)の出力 `order-saga-state` は**注文ごとに最新状態ひとつ**を
# 収めるトピックだ。そのためには `cleanup.policy=compact` でなければならないが、Streams はシンクトピック
# (`to()`)を作らない — 内部トピック(変更ログ・リパーティション)だけを自分で作る。だから誰も
# 作らなければ**ブローカーが自動生成し、その既定ポリシーは `delete`** だ。症状がないことが問題だ:
# トピックはでき、レコードもよく積もり、retention.ms(既定7日)が過ぎて初めて過去の注文の状態が
# 静かに消える。その時プロジェクションを最初から作り直すと古い注文が抜ける。
#
# もっと厄介な順序がひとつある。**アプリが先に起動するとトピックはすでに存在する。** その後でこのスクリプトを
# `--if-not-exists` で回すと「成功」で終わり、ポリシーは依然として delete だ。だからここでは
# 存在の有無だけを見ずに **cleanup.policy を実際に読んで確認し、違えば kafka-configs で
# 直す**(FIX_CONFIGS=0 なら警告だけ)。トピック作成と違ってこれは既存トピックへの変更なので、
# 何を変えたかを常に出力する。
#
# ── 実行場所を自分で見つける ───────────────────────────────────────────
#
# 以前は `kafka-topics.sh` が PATH にあるか、KAFKA_BIN・KAFKA_CONTAINER(docker)のどちらかで
# なければならなかった。ところがこのプロジェクトの実際の配備先は **k8s** で、そこでは三つとも
# 当てはまらない — Pod の中には docker がなく、ローカルの PATH にも Kafka CLI がない。
# docs/33 を書いていて見つけた: ランブックが「このスクリプトを使え」と書いておきながら実際には動作しなかった。
#
# しかもコマンド名が配布版ごとに違う:
#   · Apache Kafka 配布版   kafka-topics.sh
#   · Confluent イメージ      kafka-topics      (.sh なし) ← k8s/90-dev-infra.yaml が使うもの
#
# 今は実行方式を指定しなければ **kubectl → docker → ローカル PATH の順に自分で探す。**
# そしてどちらでも二つの名前を両方試す。
#
# 使い方:
#   ./ops/02-create-dlt-topics.sh                       # 自分で探す (k8s 優先)
#   ./ops/02-create-dlt-topics.sh --check               # 何を使うかの診断だけ
#
#   KUBE_NAMESPACE=kafka KUBE_WORKLOAD=deploy/kafka \   # k8s を明示
#     ./ops/02-create-dlt-topics.sh
#   KAFKA_CONTAINER=kafka1 ./ops/02-create-dlt-topics.sh            # docker を明示
#   KAFKA_BIN=/opt/kafka/bin BOOTSTRAP=localhost:29092 ./ops/02-... # ローカル CLI を明示
#
#   COMMAND_CONFIG=/path/client-ssl.properties          # SSL/SASL ブローカー
#   PARTITIONS=3 REPLICATION=1 RETENTION_MS=1209600000(14日) EXTRA_TOPICS="foo bar"
#   REPLICATION — 空なら 3 台(KUBE_WORKLOAD が kafka-ha)は 3、それ以外は 1(docs/126 §4-1 ③)
#   MIN_ISR — 空なら REPLICATION ≥ 3 のとき 2(トピックごとの min.insync.replicas)、それ以外は掛けない(ブローカー既定値)
#   STATE_TOPICS="order-saga-state order-timeline" STATE_PARTITIONS=<n>   # 空なら order トピックと同じ数に合わせる
#   FIX_CONFIGS=0 → 既存トピックの誤ったポリシーを直さず警告だけ
#   SKIP_STATE=1  → 状態トピック · saga-projection の入力トピックには触れない (DLT のみ)
#   SOURCE_TOPICS="order payment order-status"   # saga-projection の入力 — なければブローカー既定のパーティション数で作る
#   SCALE_TOPICS="delivery-status:3"  → スループットトピックの最小パーティション(本トピック · DLT) — 無ければその数で作り、少なければ警告のみ
#   RAISE_PARTITIONS=1 → 既存のスループットトピックが少なければ増やす(元に戻せない — 客の少ない時間, docs/108 §8-3-6)
#   DRY_RUN=1 → コマンドだけ出力
set -euo pipefail

PARTITIONS="${PARTITIONS:-3}"
KUBE_WORKLOAD="${KUBE_WORKLOAD:-deploy/kafka}"
# 複製係数 — 3 台(k8s-overlays/kafka-ha)に RF 1 で作ると、そのトピックはブローカー一つが落ちると読み書きが止まり、3 台の既定
# min.insync.replicas=2 と重なって acks=all の書き込みが最初から NOT_ENOUGH_REPLICAS で失敗する。だから 3 台を指せば既定 3。
case "$KUBE_WORKLOAD" in *kafka-ha*) REPLICATION="${REPLICATION:-3}" ;; *) REPLICATION="${REPLICATION:-1}" ;; esac
if [ -z "${MIN_ISR:-}" ] && [ "$REPLICATION" -ge 3 ]; then MIN_ISR=2; fi
MIN_ISR="${MIN_ISR:-}"
RETENTION_MS="${RETENTION_MS:-1209600000}"   # 14日 — DLT は再処理の猶予期間だけ保存
# 🔒 生きた秘密(登録確認 · パスワード再設定リンク)が流れるトピック — 本トピックと DLT の両方を短く(docs/29 §5.3)。以前は DLT も
# 14日で、処理に失敗したメール要求の確認リンクが DLT に2週間残った(値は原本のまま · デシリアライズ失敗なら例外ヘッダにも)。
SECRET_TOPICS="${SECRET_TOPICS:-outgoing-mail}"
SECRET_RETENTION_MS="${SECRET_RETENTION_MS:-3600000}"   # 1時間 — トークン寿命(24時間)より短く
DRY_RUN="${DRY_RUN:-0}"
FIX_CONFIGS="${FIX_CONFIGS:-1}"
SKIP_STATE="${SKIP_STATE:-0}"
CHECK_ONLY=0

# saga-projection の出力トピック群。名前は saga-projection/src/main/resources/application-local.yml
# の saga-projection.topics.state · .timeline と同じでなければならない — ずれるとプロジェクションは自分で作った(delete ポリシーの)
# トピックに書き、このスクリプトは誰も書かないトピックをコンパクションにする。どちらも静かだ。
# ConfigurationGuardrailTest(B-38)が値を照合する。order-timeline は注文進行のタイムライン(docs/76)。
STATE_TOPICS="${STATE_TOPICS:-order-saga-state order-timeline}"
# saga-projection(Kafka Streams)の入力トピック。名前は saga-projection.topics.order · payment · order-status と同じ
# (DltTopicsScriptTest が照合)。下の「saga-projection 入力トピック」の理由を参照。
SOURCE_TOPICS="${SOURCE_TOPICS:-order payment order-status}"
# 状態トピックが倣う入力トピック。パーティション数をこれに合わせる(下の理由を参照)。
STATE_SOURCE_TOPIC="${STATE_SOURCE_TOPIC:-order}"

KUBE_NAMESPACE="${KUBE_NAMESPACE:-kafka}"

[ "${1:-}" = "--check" ] && CHECK_ONLY=1

# エラーハンドラが配線されたコンシューマートピックの全体 (docs/12 §1)
#
# ⚠️ この一覧はリポジトリの @KafkaListener トピックと**正確に一致しなければならない**。抜けたトピックは
#    普段は何の症状もない — DLT は処理失敗が起きたときにしか使われないからだ。そこで本当に
#    poison message がひとつ入ってくると DeadLetterPublishingRecoverer が存在しないトピックに書こうとして
#    失敗し、そのパーティションが詰まる。つまり**DLQ を入れた理由だったまさにその障害**がそのまま起きる。
#    outgoing-mail と user-presence が実際にそうして抜けていた(二つのリスナーはこの一覧より
#    後にできた)。ConfigurationGuardrailTest B-41 が二つの一覧を照合する。
TOPICS=(order payment product-update user-created cart-empty cart-rollback coupon-use coupon-rollback chat
        outgoing-mail user-presence delivery-status coupon-issued notice-published event-started security-alert
        order-completed order-refunded product-stock user-updated user-deleted stock-shortage support-reply delivery-resync
        search-performed)
for t in ${EXTRA_TOPICS:-}; do TOPICS+=("$t"); done

info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

[[ "$REPLICATION" =~ ^[1-9][0-9]*$ ]] || die "REPLICATION=$REPLICATION — 1 以上の数"
if [ -n "$MIN_ISR" ]; then
    [[ "$MIN_ISR" =~ ^[1-9][0-9]*$ ]] || die "MIN_ISR=$MIN_ISR — 1 以上の数"
    # min ISR > RF なら acks=all の書き込みは常に失敗 · = RF ならブローカー一つ落ちるだけで書き込みが止まる
    [ "$MIN_ISR" -le "$REPLICATION" ] || die "MIN_ISR=$MIN_ISR > REPLICATION=$REPLICATION — acks=all の書き込みが常に失敗する"
    [ "$MIN_ISR" -lt "$REPLICATION" ] || warn "MIN_ISR=$MIN_ISR = REPLICATION — ブローカー一つ落ちるだけでそのトピックの書き込みが止まる"
fi
# 新しく作るトピックごとに付ける設定
ISR_CFG=()
[ -z "$MIN_ISR" ] || ISR_CFG=(--config "min.insync.replicas=$MIN_ISR")

# ---------------------------------------------------------------- 実行方式の決定

MODE=""       # kube | docker | local
CLI=""        # kafka-topics | kafka-topics.sh

# Pod/コンテナの中にどの名前であるかを確認する。配布版ごとに違う。
detect_cli() {  # detect_cli <実行プレフィックス...>
    for name in kafka-topics kafka-topics.sh; do
        if "$@" sh -c "command -v $name" >/dev/null 2>&1; then
            CLI="$name"; return 0
        fi
    done
    return 1
}

if [ -n "${KAFKA_BIN:-}" ]; then
    MODE=local
    for name in kafka-topics.sh kafka-topics; do
        [ -x "$KAFKA_BIN/$name" ] && CLI="$KAFKA_BIN/$name" && break
    done
    [ -n "$CLI" ] || die "KAFKA_BIN=$KAFKA_BIN に kafka-topics(.sh) がありません"

elif [ -n "${KAFKA_CONTAINER:-}" ]; then
    MODE=docker
    detect_cli docker exec "$KAFKA_CONTAINER" \
        || die "コンテナ $KAFKA_CONTAINER の中で kafka-topics(.sh) が見つかりませんでした"

elif command -v kubectl >/dev/null 2>&1 \
        && kubectl -n "$KUBE_NAMESPACE" get "$KUBE_WORKLOAD" >/dev/null 2>&1; then
    MODE=kube
    detect_cli kubectl -n "$KUBE_NAMESPACE" exec "$KUBE_WORKLOAD" -- \
        || die "$KUBE_NAMESPACE/$KUBE_WORKLOAD の中で kafka-topics(.sh) が見つかりませんでした"

elif command -v kafka-topics.sh >/dev/null 2>&1 || command -v kafka-topics >/dev/null 2>&1; then
    MODE=local
    CLI=$(command -v kafka-topics.sh 2>/dev/null || command -v kafka-topics)

else
    die "Kafka CLI が見つかりませんでした。次のいずれかが必要です:

    · k8s   — kubectl がクラスタを指し $KUBE_NAMESPACE/$KUBE_WORKLOAD があること
              (違う場合は KUBE_NAMESPACE / KUBE_WORKLOAD で指定)
    · docker— KAFKA_CONTAINER=<コンテナ名>
    · ローカル — KAFKA_BIN=/opt/kafka/bin または PATH に kafka-topics(.sh)"
fi

# ブートストラップアドレスの既定値は実行場所によって違う。Pod/コンテナの**中**で動く場合
# ブローカーは localhost で、外で動く場合は外部に公開されたアドレスでなければならない。
case "$MODE" in
    kube|docker) BOOTSTRAP="${BOOTSTRAP:-localhost:9092}" ;;
    local)       BOOTSTRAP="${BOOTSTRAP:-localhost:29092}" ;;
esac

kafka_topics() {
    case "$MODE" in
        kube)   kubectl -n "$KUBE_NAMESPACE" exec "$KUBE_WORKLOAD" -- "$CLI" "$@" ;;
        docker) docker exec "$KAFKA_CONTAINER" "$CLI" "$@" ;;
        local)  "$CLI" "$@" ;;
    esac
}

# kafka-configs は kafka-topics と同じ配布版に並んで入っていて、名前の規則も同じだ
# (Apache は .sh が付き Confluent は付かない)。だから別に検出せず名前だけを替える —
# ローカルモードの絶対パス(/opt/kafka/bin/kafka-topics.sh)もそのまま合う。
CFG_CLI="${CLI//kafka-topics/kafka-configs}"

kafka_configs() {
    case "$MODE" in
        kube)   kubectl -n "$KUBE_NAMESPACE" exec "$KUBE_WORKLOAD" -- "$CFG_CLI" "$@" ;;
        docker) docker exec "$KAFKA_CONTAINER" "$CFG_CLI" "$@" ;;
        local)  "$CFG_CLI" "$@" ;;
    esac
}

printf '\n\033[1;36m▶ 実行方式\033[0m\n'
case "$MODE" in
    kube)   info "kubectl exec — $KUBE_NAMESPACE/$KUBE_WORKLOAD" ;;
    docker) info "docker exec — $KAFKA_CONTAINER" ;;
    local)  info "ローカル CLI — $CLI" ;;
esac
info "コマンド: $CLI"
info "ブローカー: $BOOTSTRAP"

if [ "$CHECK_ONLY" = "1" ]; then
    printf '\n  診断のみ実行しました (--check)。作成するには --check なしで実行してください。\n'
    exit 0
fi

CFG_ARGS=(--bootstrap-server "$BOOTSTRAP")
[ -n "${COMMAND_CONFIG:-}" ] && CFG_ARGS+=(--command-config "$COMMAND_CONFIG")

# ---------------------------------------------------------------- 作成

printf '\n\033[1;36m▶ DLT トピック %d 種\033[0m\n' "${#TOPICS[@]}"

is_secret() { case " $SECRET_TOPICS " in *" $1 "*) return 0 ;; esac; return 1; }

for t in "${TOPICS[@]}"; do
    DLT="${t}.DLT"
    keep="$RETENTION_MS"
    is_secret "$t" && keep="$SECRET_RETENTION_MS"
    ARGS=(--create --if-not-exists --topic "$DLT"
          --partitions "$PARTITIONS" --replication-factor "$REPLICATION"
          --config "retention.ms=$keep" ${ISR_CFG[@]+"${ISR_CFG[@]}"})
    if [ "$DRY_RUN" = "1" ]; then
        echo "[DRY_RUN] $CLI ${CFG_ARGS[*]} ${ARGS[*]}"
    else
        kafka_topics "${CFG_ARGS[@]}" "${ARGS[@]}" >/dev/null || die "$DLT 作成失敗"
        info "$DLT"
    fi
done

if [ "$DRY_RUN" != "1" ]; then
    printf '\n\033[1;36m▶ 作成確認\033[0m\n'
    CREATED=$(kafka_topics "${CFG_ARGS[@]}" --list | grep -c "\.DLT$" || true)
    info "$CREATED 個の .DLT トピックがブローカーにあります"
    [ "$CREATED" -ge "${#TOPICS[@]}" ] \
        || warn "期待(${#TOPICS[@]})より少ないです — 上の一覧を確認してください"
fi

# ------------------------------------------------- スループットトピックのパーティション数 (docs/108 §8-3-6)

# 本トピックはサービスが最初に送る時にブローカー既定値(num.partitions — 実習 · 本番とも 1)で作られる。パーティションが 1 ならコンシューマ
# グループのポッドが何個でも 1 ポッドの 1 スレッドしか読まない — HPA が order を 3 つに増やしても配送イベントのスループットは同じだった。
# 🐛 2026-12-08 実習 D: order の delivery-status 処理が毎秒約 90 件で詰まり、送り状 → 注文 DISPATCHED p95 2.7 → 17.5秒。
# キーは注文番号なので増やした後も 1 注文のイベントは 1 パーティションだ。ただし **増やす瞬間** 処理中だった注文の前 · 後のイベントが
# 別パーティションに分かれうるので、既存トピックは RAISE_PARTITIONS=1 の時だけ増やす(客の少ない時間 — 実習が先)。減らすことは
# Kafka にはできない。DLT を先に合わせる — 失敗レコードは同じ番号の DLT パーティションへ行くので DLT が少ないとそのレコードが詰まる。
SCALE_TOPICS="${SCALE_TOPICS:-delivery-status:3}"
RAISE_PARTITIONS="${RAISE_PARTITIONS:-0}"

partition_count() {  # partition_count <トピック> — 無ければ空値
    kafka_topics "${CFG_ARGS[@]}" --describe --topic "$1" 2>/dev/null \
        | sed -n 's/.*PartitionCount: *\([0-9][0-9]*\).*/\1/p' | head -1 || true
}

ensure_partitions() {  # ensure_partitions <トピック> <最小パーティション数>
    local name="$1" want="$2" have
    if [ "$DRY_RUN" = "1" ]; then
        echo "[DRY_RUN] 無ければ: $CLI ${CFG_ARGS[*]} --create --if-not-exists --topic $name --partitions $want --replication-factor $REPLICATION"
        echo "[DRY_RUN] 少なければ(RAISE_PARTITIONS=1): $CLI ${CFG_ARGS[*]} --alter --topic $name --partitions $want"
        return 0
    fi
    have="$(partition_count "$name")"
    if [ -z "$have" ]; then
        kafka_topics "${CFG_ARGS[@]}" --create --if-not-exists --topic "$name" --partitions "$want" \
            --replication-factor "$REPLICATION" ${ISR_CFG[@]+"${ISR_CFG[@]}"} >/dev/null || die "$name 作成失敗"
        info "$name 作成 — パーティション $want"
    elif [ "$have" -ge "$want" ]; then
        info "$name パーティション $have (≥ $want)"
    elif [ "$RAISE_PARTITIONS" = "1" ]; then
        kafka_topics "${CFG_ARGS[@]}" --alter --topic "$name" --partitions "$want" >/dev/null || die "$name パーティション増加失敗"
        warn "$name パーティション $have → $want に **増やした**(元に戻せない) — コンシューマグループがリバランスする"
    else
        warn "$name パーティション $have < $want — 客の少ない時間に RAISE_PARTITIONS=1 で再実行すれば増やす(docs/108 §8-3-6)"
        SCALE_SHORT=1
    fi
}

SCALE_SHORT=0
printf '\n\033[1;36m▶ スループットトピックのパーティション\033[0m\n'
for spec in $SCALE_TOPICS; do
    t="${spec%%:*}"; want="${spec##*:}"
    [[ "$spec" == *:* && "$want" =~ ^[1-9][0-9]*$ ]] || die "SCALE_TOPICS の '$spec' — <トピック>:<パーティション数>"
    ensure_partitions "$t.DLT" "$want"
    ensure_partitions "$t" "$want"
done

# ------------------------------------------------- 秘密が流れるトピックの保存 (docs/29 §5.3)

# 既存のトピックにも掛ける — --create --if-not-exists は既存トピックの設定を変えない。本トピックはサービスが最初に送るときに
# できるので、まだなければ警告だけをし、最初の送信の後にこのスクリプトを再実行する。
printf '\n\033[1;36m▶ 秘密が流れるトピック — 保持 %s ms\033[0m\n' "$SECRET_RETENTION_MS"
for t in $SECRET_TOPICS; do
    for name in "$t" "$t.DLT"; do
        ALTER=(--alter --entity-type topics --entity-name "$name" --add-config "retention.ms=$SECRET_RETENTION_MS")
        if [ "$DRY_RUN" = "1" ]; then
            echo "[DRY_RUN] $CFG_CLI ${CFG_ARGS[*]} ${ALTER[*]}"
        elif kafka_configs "${CFG_ARGS[@]}" "${ALTER[@]}" >/dev/null 2>&1; then
            info "$name — retention.ms=$SECRET_RETENTION_MS"
        else
            warn "$name の保持を変更できなかった — まだないトピックなら初回送信後に再実行"
        fi
    done
done

# ------------------------------------------------- saga-projection 入力トピック

# 本トピックは普通サービスが最初に送るときにブローカーが自動で作る。ところが Kafka Streams は入力トピックがないと
# MissingSourceTopicException で処理スレッドを落とし(SHUTDOWN_CLIENT → ERROR)、トピックが後でできても自分では
# 戻ってこない — Pod は再起動0回で Running なのに readiness だけが永遠に DOWN だ。
# 🐛 新しいクラスタ(デモ · 再構築)で注文が一件もないとき saga-projection のロールアウトがタイムアウトした(2026-10-16)。
# だからここで先に作る。--partitions を与えない — 自動生成と同じブローカー既定値(num.partitions)なので、
# すでに運用中のクラスタのトピックと形が同じになる。すでにあれば --if-not-exists でそのままにする。
if [ "$SKIP_STATE" != "1" ]; then
    printf '\n\033[1;36m▶ saga-projection 入力トピック\033[0m\n'
    for t in $SOURCE_TOPICS; do
        SRC_ARGS=(--create --if-not-exists --topic "$t" --replication-factor "$REPLICATION" ${ISR_CFG[@]+"${ISR_CFG[@]}"})
        if [ "$DRY_RUN" = "1" ]; then
            echo "[DRY_RUN] $CLI ${CFG_ARGS[*]} ${SRC_ARGS[*]}"
        else
            kafka_topics "${CFG_ARGS[@]}" "${SRC_ARGS[@]}" >/dev/null || die "$t 作成失敗"
            info "$t (なければブローカーのデフォルトパーティションで作った)"
        fi
    done
fi

# ------------------------------------------------- コンパクションの状態トピック (docs/38 §1.17)

# saga-projection の出力に必要な設定。三つとも理由がある:
#
#   cleanup.policy=compact        注文ごとに最新状態ひとつ。これが抜けると retention.ms が過ぎた
#                                 過去の注文が静かに消える。
#   segment.ms                    コンパクションは**アクティブセグメントに触れない。** 低トラフィックのトピックで
#                                 既定値(segment.bytes=1GB, segment.ms=7日)だと一つのセグメントが
#                                 何週間も開いたままで、その間重複キーがそのまま積もる —
#                                 「コンパクションを有効にしたのになぜ減らないのか」のほぼ唯一の原因だ。
#   min.cleanable.dirty.ratio     既定 0.5 は「重複が半分にならないと掃除しない」。状態トピックは
#                                 注文あたり2~3回の更新なので、その比率になかなか届かない。
STATE_CONFIGS=("cleanup.policy=compact" "segment.ms=86400000" "min.cleanable.dirty.ratio=0.1")
STATE_CONFIG_CSV=$(IFS=,; echo "${STATE_CONFIGS[*]}")

provision_state_topic() {
    local STATE_TOPIC="$1"
if [ "$DRY_RUN" = "1" ]; then
    # ブローカーを読まない(既存トピックの有無によって実際のコマンドが分かれるので両方を見せる)。
    printf '\n\033[1;36m▶ コンパクション状態トピック %s\033[0m\n' "$STATE_TOPIC"
    echo "[DRY_RUN] なければ: $CLI ${CFG_ARGS[*]} --create --if-not-exists --topic $STATE_TOPIC --partitions ${STATE_PARTITIONS:-<$STATE_SOURCE_TOPIC と同じ>} --replication-factor $REPLICATION --config ${STATE_CONFIGS[0]} --config ${STATE_CONFIGS[1]} --config ${STATE_CONFIGS[2]}"
    echo "[DRY_RUN] あれば: $CFG_CLI ${CFG_ARGS[*]} --alter --entity-type topics --entity-name $STATE_TOPIC --add-config $STATE_CONFIG_CSV"

else
    printf '\n\033[1;36m▶ コンパクション状態トピック %s\033[0m\n' "$STATE_TOPIC"

    # パーティション数は入力トピックに合わせる。今は単純なシンクなので違っても動作するが、このトピックを KTable として
    # 読み直して order/payment と結合しようとした瞬間に**コパーティショニング**が要求される(Streams はパーティション
    # 数が違うと TopologyException で拒否する)。DLT の既定値 3 をそのまま使うと入力が1の今
    # すでにずれる。
    DETECTED=$(kafka_topics "${CFG_ARGS[@]}" --describe --topic "$STATE_SOURCE_TOPIC" 2>/dev/null \
                | sed -n 's/.*PartitionCount: *\([0-9][0-9]*\).*/\1/p' | head -1) || DETECTED=""
    if [ -n "$DETECTED" ]; then
        STATE_PARTITIONS="${STATE_PARTITIONS:-$DETECTED}"
        info "入力トピック $STATE_SOURCE_TOPIC のパーティション数: $DETECTED"
    else
        STATE_PARTITIONS="${STATE_PARTITIONS:-1}"
        warn "$STATE_SOURCE_TOPIC がまだ見つかりません(アプリ起動前) — パーティション $STATE_PARTITIONS で作ります"
    fi

    if kafka_topics "${CFG_ARGS[@]}" --list 2>/dev/null | grep -qFx "$STATE_TOPIC"; then
        # すでにある — アプリが先に起動して**ブローカーが自動生成**した可能性が高く、その既定ポリシーは delete だ。
        # --if-not-exists で済ませると「成功」に見えながらポリシーはそのままなので、実際の値を読む。
        # --all はブローカーの既定値まで見せる(動的設定だけを見ると自動生成トピックは空行が出る)。
        #
        # ⚠️ 正規表現を**行頭に固定**しなければならない。出力の一行はこうなっている:
        #     cleanup.policy=compact sensitive=false synonyms={DYNAMIC_TOPIC_CONFIG:cleanup.policy=compact, DEFAULT_CONFIG:log.cleanup.policy=delete}
        #   前に `.*` を置くと貪欲マッチが**synonyms の中の最後の値**(ブローカー既定値 delete)を捕まえ、
        #   すでに compact のトピックも毎回「delete → compact に変えた」と報告する。スタブのブローカーで
        #   再実行のシナリオを回してみて初めて明らかになった。
        POLICY=$(kafka_configs "${CFG_ARGS[@]}" --describe --all --entity-type topics --entity-name "$STATE_TOPIC" 2>/dev/null \
                  | sed -n 's/^[[:space:]]*cleanup\.policy=\([a-z,]*\).*/\1/p' | head -1) || POLICY=""

        CURRENT_PARTS=$(kafka_topics "${CFG_ARGS[@]}" --describe --topic "$STATE_TOPIC" 2>/dev/null \
                         | sed -n 's/.*PartitionCount: *\([0-9][0-9]*\).*/\1/p' | head -1) || CURRENT_PARTS=""
        if [ -n "$CURRENT_PARTS" ] && [ -n "$DETECTED" ] && [ "$CURRENT_PARTS" != "$DETECTED" ]; then
            warn "$STATE_TOPIC のパーティション $CURRENT_PARTS ≠ $STATE_SOURCE_TOPIC の $DETECTED — 今は無害ですが、このトピックを結合に使うなら揃える必要があります(パーティションは減らせないので再作成が必要です)"
        fi

        if [ "$POLICY" = "compact" ]; then
            info "$STATE_TOPIC はすでにあり cleanup.policy=compact — 手を加えません"
        elif [ "$FIX_CONFIGS" != "1" ]; then
            warn "$STATE_TOPIC の cleanup.policy=${POLICY:-確認不可} — FIX_CONFIGS=1 で再実行すると直します"
        else
            kafka_configs "${CFG_ARGS[@]}" --alter --entity-type topics --entity-name "$STATE_TOPIC" \
                --add-config "$STATE_CONFIG_CSV" >/dev/null || die "$STATE_TOPIC 設定変更失敗"
            warn "$STATE_TOPIC の cleanup.policy を ${POLICY:-確認不可} → compact に**変更しました**(既存トピックの変更)"
            warn "delete ポリシーですでに削除された過去の状態は戻りません — 必要ならプロジェクションを再構築してください(saga-projection の SAGA_APPLICATION_ID 変更またはコンシューマグループのオフセットリセット)"
        fi
    else
        ARGS=(--create --if-not-exists --topic "$STATE_TOPIC"
              --partitions "$STATE_PARTITIONS" --replication-factor "$REPLICATION" ${ISR_CFG[@]+"${ISR_CFG[@]}"})
        for c in "${STATE_CONFIGS[@]}"; do ARGS+=(--config "$c"); done
        kafka_topics "${CFG_ARGS[@]}" "${ARGS[@]}" >/dev/null || die "$STATE_TOPIC 作成失敗"
        info "$STATE_TOPIC 作成 — パーティション $STATE_PARTITIONS, $STATE_CONFIG_CSV"
    fi

    printf '\n  Streams 内部トピック(リパーティション・変更ログ)は saga-projection が自分で作る — 手を加えないでください。\n'
    printf '  変更ログはすでにコンパクションで、名前は <SAGA_APPLICATION_ID>-<ストア名>-changelog です。\n'
fi
}

if [ "$SKIP_STATE" = "1" ]; then
    printf '\n  SKIP_STATE=1 — %s には触れません\n' "$STATE_TOPICS"
else
    for st in $STATE_TOPICS; do
        provision_state_topic "$st"
    done
fi

# ------------------------------------------------- 複製係数 · min ISR の確認 (docs/126 §4-1 ③)

# --create --if-not-exists は既存トピック(アプリが先に起動して自動作成したものを含む)の RF を変えない — RF は kafka-configs でも
# 直せず再配置(kafka-reassign-partitions)が要る。だから違えば知らせるだけ。min ISR は RF が望む値以上の
# トピックにだけ掛ける — RF 1 のトピックに min ISR 2 を掛けるとそのトピックの書き込みがすぐ止まる。
replication_of() {  # replication_of <トピック> — なければ空
    kafka_topics "${CFG_ARGS[@]}" --describe --topic "$1" 2>/dev/null \
        | sed -n 's/.*ReplicationFactor: *\([0-9][0-9]*\).*/\1/p' | head -1 || true
}
RF_SHORT=0
if [ "$DRY_RUN" != "1" ]; then
    printf '\n\033[1;36m▶ 複製係数 %s · min ISR %s\033[0m\n' "$REPLICATION" "${MIN_ISR:-ブローカー既定値}"
    managed=()
    for t in "${TOPICS[@]}"; do managed+=("$t.DLT"); done
    for spec in $SCALE_TOPICS; do managed+=("${spec%%:*}"); done
    if [ "$SKIP_STATE" != "1" ]; then for t in $SOURCE_TOPICS $STATE_TOPICS; do managed+=("$t"); done; fi
    for name in "${managed[@]}"; do
        rf="$(replication_of "$name")"
        [ -n "$rf" ] || continue
        if [ "$rf" -lt "$REPLICATION" ]; then
            warn "$name の RF $rf < $REPLICATION — kafka-configs では直せない(再配置か新クラスタに作り直す — docs/126 §4-2)"
            RF_SHORT=$((RF_SHORT + 1))
        elif [ -n "$MIN_ISR" ] && [ "$FIX_CONFIGS" = "1" ]; then
            kafka_configs "${CFG_ARGS[@]}" --alter --entity-type topics --entity-name "$name" \
                --add-config "min.insync.replicas=$MIN_ISR" >/dev/null || die "$name の min.insync.replicas の変更に失敗"
        fi
    done
    if [ "$RF_SHORT" = 0 ]; then info "RF すべて ≥ $REPLICATION${MIN_ISR:+ · min.insync.replicas=$MIN_ISR}"; fi
fi

if [ "$DRY_RUN" != "1" ]; then
    printf '\n  DLT 滞留の監視を忘れないでください (docs/12 §1): トピックサイズ・コンシューマラグの警報\n'
fi
