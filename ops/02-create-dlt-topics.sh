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
#   STATE_TOPICS="order-saga-state order-timeline" STATE_PARTITIONS=<n>   # 空なら order トピックと同じ数に合わせる
#   FIX_CONFIGS=0 → 既存トピックの誤ったポリシーを直さず警告だけ
#   SKIP_STATE=1  → 状態トピック · saga-projection の入力トピックには触れない (DLT のみ)
#   SOURCE_TOPICS="order payment order-status"   # saga-projection の入力 — なければブローカー既定のパーティション数で作る
#   DRY_RUN=1 → コマンドだけ出力
set -euo pipefail

PARTITIONS="${PARTITIONS:-3}"
REPLICATION="${REPLICATION:-1}"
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
KUBE_WORKLOAD="${KUBE_WORKLOAD:-deploy/kafka}"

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
    [ -n "$CLI" ] || die "KAFKA_BIN=$KAFKA_BIN 에 kafka-topics(.sh) 가 없습니다"

elif [ -n "${KAFKA_CONTAINER:-}" ]; then
    MODE=docker
    detect_cli docker exec "$KAFKA_CONTAINER" \
        || die "컨테이너 $KAFKA_CONTAINER 안에서 kafka-topics(.sh) 를 찾지 못했습니다"

elif command -v kubectl >/dev/null 2>&1 \
        && kubectl -n "$KUBE_NAMESPACE" get "$KUBE_WORKLOAD" >/dev/null 2>&1; then
    MODE=kube
    detect_cli kubectl -n "$KUBE_NAMESPACE" exec "$KUBE_WORKLOAD" -- \
        || die "$KUBE_NAMESPACE/$KUBE_WORKLOAD 안에서 kafka-topics(.sh) 를 찾지 못했습니다"

elif command -v kafka-topics.sh >/dev/null 2>&1 || command -v kafka-topics >/dev/null 2>&1; then
    MODE=local
    CLI=$(command -v kafka-topics.sh 2>/dev/null || command -v kafka-topics)

else
    die "Kafka CLI 를 찾지 못했습니다. 아래 중 하나가 필요합니다:

    · k8s   — kubectl 이 클러스터를 가리키고 $KUBE_NAMESPACE/$KUBE_WORKLOAD 가 있을 것
              (다르면 KUBE_NAMESPACE / KUBE_WORKLOAD 로 지정)
    · docker— KAFKA_CONTAINER=<컨테이너명>
    · 로컬  — KAFKA_BIN=/opt/kafka/bin 또는 PATH 에 kafka-topics(.sh)"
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

printf '\n\033[1;36m▶ 실행 방식\033[0m\n'
case "$MODE" in
    kube)   info "kubectl exec — $KUBE_NAMESPACE/$KUBE_WORKLOAD" ;;
    docker) info "docker exec — $KAFKA_CONTAINER" ;;
    local)  info "로컬 CLI — $CLI" ;;
esac
info "명령: $CLI"
info "브로커: $BOOTSTRAP"

if [ "$CHECK_ONLY" = "1" ]; then
    printf '\n  진단만 수행했습니다 (--check). 생성하려면 --check 없이 실행하세요.\n'
    exit 0
fi

CFG_ARGS=(--bootstrap-server "$BOOTSTRAP")
[ -n "${COMMAND_CONFIG:-}" ] && CFG_ARGS+=(--command-config "$COMMAND_CONFIG")

# ---------------------------------------------------------------- 作成

printf '\n\033[1;36m▶ DLT 토픽 %d종\033[0m\n' "${#TOPICS[@]}"

is_secret() { case " $SECRET_TOPICS " in *" $1 "*) return 0 ;; esac; return 1; }

for t in "${TOPICS[@]}"; do
    DLT="${t}.DLT"
    keep="$RETENTION_MS"
    is_secret "$t" && keep="$SECRET_RETENTION_MS"
    ARGS=(--create --if-not-exists --topic "$DLT"
          --partitions "$PARTITIONS" --replication-factor "$REPLICATION"
          --config "retention.ms=$keep")
    if [ "$DRY_RUN" = "1" ]; then
        echo "[DRY_RUN] $CLI ${CFG_ARGS[*]} ${ARGS[*]}"
    else
        kafka_topics "${CFG_ARGS[@]}" "${ARGS[@]}" >/dev/null || die "$DLT 생성 실패"
        info "$DLT"
    fi
done

if [ "$DRY_RUN" != "1" ]; then
    printf '\n\033[1;36m▶ 생성 확인\033[0m\n'
    CREATED=$(kafka_topics "${CFG_ARGS[@]}" --list | grep -c "\.DLT$" || true)
    info "$CREATED 개의 .DLT 토픽이 브로커에 있습니다"
    [ "$CREATED" -ge "${#TOPICS[@]}" ] \
        || warn "기대(${#TOPICS[@]})보다 적습니다 — 위 목록을 확인하세요"
fi

# ------------------------------------------------- 秘密が流れるトピックの保存 (docs/29 §5.3)

# 既存のトピックにも掛ける — --create --if-not-exists は既存トピックの設定を変えない。本トピックはサービスが最初に送るときに
# できるので、まだなければ警告だけをし、最初の送信の後にこのスクリプトを再実行する。
printf '\n\033[1;36m▶ 비밀이 흐르는 토픽 — 보존 %s ms\033[0m\n' "$SECRET_RETENTION_MS"
for t in $SECRET_TOPICS; do
    for name in "$t" "$t.DLT"; do
        ALTER=(--alter --entity-type topics --entity-name "$name" --add-config "retention.ms=$SECRET_RETENTION_MS")
        if [ "$DRY_RUN" = "1" ]; then
            echo "[DRY_RUN] $CFG_CLI ${CFG_ARGS[*]} ${ALTER[*]}"
        elif kafka_configs "${CFG_ARGS[@]}" "${ALTER[@]}" >/dev/null 2>&1; then
            info "$name — retention.ms=$SECRET_RETENTION_MS"
        else
            warn "$name 의 보존을 바꾸지 못했다 — 아직 없는 토픽이면 첫 발송 뒤 다시 실행"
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
    printf '\n\033[1;36m▶ saga-projection 입력 토픽\033[0m\n'
    for t in $SOURCE_TOPICS; do
        SRC_ARGS=(--create --if-not-exists --topic "$t" --replication-factor "$REPLICATION")
        if [ "$DRY_RUN" = "1" ]; then
            echo "[DRY_RUN] $CLI ${CFG_ARGS[*]} ${SRC_ARGS[*]}"
        else
            kafka_topics "${CFG_ARGS[@]}" "${SRC_ARGS[@]}" >/dev/null || die "$t 생성 실패"
            info "$t (없으면 브로커 기본 파티션으로 만들었다)"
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
    printf '\n\033[1;36m▶ 컴팩션 상태 토픽 %s\033[0m\n' "$STATE_TOPIC"
    echo "[DRY_RUN] 없으면: $CLI ${CFG_ARGS[*]} --create --if-not-exists --topic $STATE_TOPIC --partitions ${STATE_PARTITIONS:-<$STATE_SOURCE_TOPIC 와 동일>} --replication-factor $REPLICATION --config ${STATE_CONFIGS[0]} --config ${STATE_CONFIGS[1]} --config ${STATE_CONFIGS[2]}"
    echo "[DRY_RUN] 있으면: $CFG_CLI ${CFG_ARGS[*]} --alter --entity-type topics --entity-name $STATE_TOPIC --add-config $STATE_CONFIG_CSV"

else
    printf '\n\033[1;36m▶ 컴팩션 상태 토픽 %s\033[0m\n' "$STATE_TOPIC"

    # パーティション数は入力トピックに合わせる。今は単純なシンクなので違っても動作するが、このトピックを KTable として
    # 読み直して order/payment と結合しようとした瞬間に**コパーティショニング**が要求される(Streams はパーティション
    # 数が違うと TopologyException で拒否する)。DLT の既定値 3 をそのまま使うと入力が1の今
    # すでにずれる。
    DETECTED=$(kafka_topics "${CFG_ARGS[@]}" --describe --topic "$STATE_SOURCE_TOPIC" 2>/dev/null \
                | sed -n 's/.*PartitionCount: *\([0-9][0-9]*\).*/\1/p' | head -1) || DETECTED=""
    if [ -n "$DETECTED" ]; then
        STATE_PARTITIONS="${STATE_PARTITIONS:-$DETECTED}"
        info "입력 토픽 $STATE_SOURCE_TOPIC 의 파티션 수: $DETECTED"
    else
        STATE_PARTITIONS="${STATE_PARTITIONS:-1}"
        warn "$STATE_SOURCE_TOPIC 을 아직 찾지 못했습니다(앱 기동 전) — 파티션 $STATE_PARTITIONS 로 만듭니다"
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
            warn "$STATE_TOPIC 의 파티션 $CURRENT_PARTS ≠ $STATE_SOURCE_TOPIC 의 $DETECTED — 지금은 무해하지만 이 토픽을 조인에 쓰려면 맞춰야 합니다(파티션은 줄일 수 없어 재생성이 필요합니다)"
        fi

        if [ "$POLICY" = "compact" ]; then
            info "$STATE_TOPIC 이미 있고 cleanup.policy=compact — 손대지 않습니다"
        elif [ "$FIX_CONFIGS" != "1" ]; then
            warn "$STATE_TOPIC 의 cleanup.policy=${POLICY:-확인 불가} — FIX_CONFIGS=1 로 다시 실행하면 고칩니다"
        else
            kafka_configs "${CFG_ARGS[@]}" --alter --entity-type topics --entity-name "$STATE_TOPIC" \
                --add-config "$STATE_CONFIG_CSV" >/dev/null || die "$STATE_TOPIC 설정 변경 실패"
            warn "$STATE_TOPIC 의 cleanup.policy 를 ${POLICY:-확인 불가} → compact 로 **변경했습니다**(기존 토픽 변경)"
            warn "delete 정책으로 이미 삭제된 과거 상태는 돌아오지 않습니다 — 필요하면 프로젝션을 재구축하세요(saga-projection 의 SAGA_APPLICATION_ID 변경 또는 컨슈머 그룹 오프셋 리셋)"
        fi
    else
        ARGS=(--create --if-not-exists --topic "$STATE_TOPIC"
              --partitions "$STATE_PARTITIONS" --replication-factor "$REPLICATION")
        for c in "${STATE_CONFIGS[@]}"; do ARGS+=(--config "$c"); done
        kafka_topics "${CFG_ARGS[@]}" "${ARGS[@]}" >/dev/null || die "$STATE_TOPIC 생성 실패"
        info "$STATE_TOPIC 생성 — 파티션 $STATE_PARTITIONS, $STATE_CONFIG_CSV"
    fi

    printf '\n  Streams 내부 토픽(리파티션·변경 로그)은 saga-projection 이 스스로 만든다 — 손대지 마세요.\n'
    printf '  변경 로그는 이미 컴팩션이고, 이름은 <SAGA_APPLICATION_ID>-<저장소 이름>-changelog 입니다.\n'
fi
}

if [ "$SKIP_STATE" = "1" ]; then
    printf '\n  SKIP_STATE=1 — %s 는 건드리지 않습니다\n' "$STATE_TOPICS"
else
    for st in $STATE_TOPICS; do
        provision_state_topic "$st"
    done
fi

if [ "$DRY_RUN" != "1" ]; then
    printf '\n  DLT 적재 모니터링을 잊지 마세요 (docs/12 §1): 토픽 크기·컨슈머 랙 경보\n'
fi
