package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/78 — 공용 Kafka 를 브로커 셋으로(docs/126 §4-2). 가짜 kubectl 이 옛 kafka · 새 셋(kafka-ha)의 토픽 · 오프셋 · 그룹 · 앱 ConfigMap 을
 * 파일로 흉내 낸다. 보는 것: 옛 토픽을 모두 같은 파티션 수 · RF 3 으로(내부 토픽 · 있는 것 제외, min ISR 은 옮기지 않음), 전환 전 확인의
 * 다섯 조건과 기록, 기록 뒤 꼬리 세기(파티션 1 과 10 의 짝), 옛 것 · 새 것을 0 으로 내리는 조건, 매니페스트는 그 라벨로만.
 * 실제 브로커로는 실습 클러스터에서 status · cutover-check(읽기만)를 돌렸다 — 토픽 57 · DLT 빔 · 그룹 지연 0(2026-12-17).
 * [JA] ops/78 — 偽の kubectl が旧 kafka と新しい 3 台のトピック · オフセット · グループ · ConfigMap を真似る。トピックのコピー · 切り替え前の
 *      確認五つと記録 · 尻尾の数え方 · 旧/新を 0 にする条件 · マニフェストはラベルでだけ。
 */
@DisplayName("ops/78 — Kafka 브로커 셋 전환: 토픽 옮기기 · 전환 전 확인 · 꼬리 · 내리기")
class KafkaHaScriptTest {

    @TempDir
    Path tmp;
    Path fake;
    Path stateDir;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /**
     * 상태 파일(없으면 기본값): old_topics · new_topics(kafka-topics --describe 꼴) · old_end · old_begin(topic:part:off) · old_groups
     * (kafka-consumer-groups --describe 꼴) · brokers(3) · under(0) · app_url · new_down(있으면 새 셋 파드 Pending).
     * 새 셋의 --create 는 new_topics 에 줄을 더하고 create.log 에 인자를 남긴다. scale · apply 는 order.log.
     * [JA] 状態ファイル(なければ既定値): 旧/新のトピック(describe の形) · 旧の末尾/先頭オフセット · 旧グループ · ブローカー数 · ISR 不足 ·
     *      アプリの URL · new_down。新への --create は new_topics に行を足し create.log に引数を残す。scale · apply は order.log。
     */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "kubectl $a" >> "$FAKE/kubectl.log"
            v() { cat "$FAKE/$1" 2>/dev/null || printf '%s' "$2"; }
            o() { echo "$1" >> "$FAKE/order.log"; }
            case "$a" in
              *"get pod kafka-ha-"*) [ -e "$FAKE/new_down" ] && echo Pending || echo Running ;;
              *"get configmap ecommerce-config"*) v app_url 'kafka.kafka.svc.cluster.local:9092' ;;
              *"exec deploy/kafka -c kafka -- env KAFKA_HEAP_OPTS=-Xmx128m KAFKA_JMX_OPTS= "*)
                case "$a" in
                  *"kafka-topics --bootstrap-server localhost:9092 --describe"*) v old_topics '' ;;
                  *"kafka-consumer-groups"*) v old_groups '' ;;
                  *"kafka-get-offsets"*"--time -1"*) v old_end '' ;;
                  *"kafka-get-offsets"*"--time -2"*) v old_begin '' ;;
                  *) echo "unexpected old: $a" >&2; exit 1 ;;
                esac ;;
              *"exec kafka-ha-a-0 -c kafka -- env KAFKA_HEAP_OPTS=-Xmx128m KAFKA_JMX_OPTS= "*)
                case "$a" in
                  *"--under-replicated-partitions"*) n="$(v under 0)"; for i in $(seq 1 "$n"); do printf '\\tTopic: t\\tPartition: %s\\n' "$i"; done ;;
                  *"kafka-topics --bootstrap-server localhost:9092 --create "*)
                    echo "${a#*--create }" >> "$FAKE/create.log"
                    t="$(sed -E 's/.*--topic ([^ ]+).*/\\1/' <<< "$a")"; p="$(sed -E 's/.*--partitions ([0-9]+).*/\\1/' <<< "$a")"
                    printf 'Topic: %s\\tTopicId: x\\tPartitionCount: %s\\tReplicationFactor: 3\\tConfigs: \\n' "$t" "$p" >> "$FAKE/new_topics" ;;
                  *"kafka-topics --bootstrap-server localhost:9092 --describe"*) v new_topics '' ;;
                  *"kafka-broker-api-versions"*) n="$(v brokers 3)"; for i in $(seq 1 "$n"); do echo "kafka-ha-x-0:9092 (id: $i rack: null) -> ("; done ;;
                  *"describe --status"*) printf 'ClusterId: z\\nLeaderId: 1\\nCurrentVoters: [1,2,3]\\n' ;;
                  *) echo "unexpected new: $a" >&2; exit 1 ;;
                esac ;;
              *"diff -l ecommerce.io/infra=kafka-ha -f "*) o diff; exit "${FAKE_DIFF_RC-0}" ;;
              *"apply -l ecommerce.io/infra=kafka-ha -f "*) o apply ;;
              *"rollout status sts/"*) o "rollout-${a##*sts/}" ;;
              *"scale deploy/kafka --replicas=0"*) o old-0 ;;
              *"scale sts/kafka-ha-"*"--replicas=0"*) t="${a#*scale sts/}"; o "new-0-${t%% *}" ;;
              *) echo "unexpected: $a" >&2; exit 1 ;;
            esac
            """;

    private static String topicLine(String name, int parts, String configs) {
        return "Topic: " + name + "\tTopicId: x\tPartitionCount: " + parts + "\tReplicationFactor: 1\tConfigs: " + configs + "\n"
                + "\tTopic: " + name + "\tPartition: 0\tLeader: 1\tReplicas: 1\tIsr: 1\n";
    }

    private record Run(int code, String out) { }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")), "bash 가 없다");
        fake = Files.createDirectories(tmp.resolve("fake"));
        stateDir = tmp.resolve("state");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, FAKE_KUBECTL);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwx------"));
    }

    private void state(String name, String content) throws Exception {
        Files.writeString(fake.resolve(name), content, StandardCharsets.UTF_8);
    }

    private String file(String name) throws Exception {
        Path p = fake.resolve(name);
        return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
    }

    /** args 중 "KEY=VALUE" 꼴은 환경 변수로. [JA] "KEY=VALUE" は環境変数に。 */
    private Run run(String... args) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(repoRoot().resolve("ops/78-kafka-ha.sh").toString()));
        Map<String, String> extra = new java.util.HashMap<>();
        for (String a : args) {
            if (a.matches("[A-Z_]+=.*")) {
                extra.put(a.substring(0, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
            } else {
                cmd.add(a);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        env.put("FAKE", fake.toString());
        env.put("STATE_DIR", stateDir.toString());
        env.put("YES", "1");
        env.putAll(extra);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** 모든 조건이 맞는 옛 · 새 상태 — 토픽 둘, DLT 빔, 지연 0. [JA] すべて満たす状態。 */
    private void healthy() throws Exception {
        String topics = topicLine("order", 1, "") + topicLine("order.DLT", 3, "retention.ms=1209600000");
        state("old_topics", topics + topicLine("__consumer_offsets", 50, "compression.type=producer"));
        state("new_topics", topics);
        state("old_end", "order:0:120\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        state("old_begin", "order:0:0\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        state("old_groups", "GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID\n"
                + "payment-request order 0 120 120 0 - - -\n"
                // Streams 내부 토픽 — 부하 중 늘 몇 건 남는다(실습 P1-1), 판정에서 뺀다 / [JA] Streams 内部トピック — 判定から除く
                + "saga-projection saga-projection-timeline-by-order-repartition 0 2591932 2591939 7 - - -\n");
    }

    @Test
    @DisplayName("topics — 옛 토픽을 모두 같은 파티션 수 · RF 3 · 토픽 설정 그대로(min ISR 은 옮기지 않음) · 내부 토픽 · 있는 것은 건너뜀")
    void topicsCopiesEveryOldTopic() throws Exception {
        state("old_topics", topicLine("order", 1, "")
                + topicLine("order-saga-state", 1, "cleanup.policy=compact,min.insync.replicas=1")
                + topicLine("order.DLT", 3, "retention.ms=1209600000")
                + topicLine("__consumer_offsets", 50, "compression.type=producer"));
        state("new_topics", topicLine("order.DLT", 3, ""));

        Run r = run("topics");

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("作成 2 · 既存 1 · パーティション数違い 0");
        String created = file("create.log");
        assertThat(created).contains("--topic order --partitions 1 --replication-factor 3\n")
                .contains("--topic order-saga-state --partitions 1 --replication-factor 3 --config cleanup.policy=compact\n")
                .doesNotContain("min.insync.replicas").doesNotContain("__consumer_offsets").doesNotContain("--topic order.DLT");
    }

    @Test
    @DisplayName("topics — 새 셋에 같은 이름 · 다른 파티션 수가 있으면 알리고 실패, 새 셋이 다 뜨지 않았으면 시작하지 않는다")
    void topicsWarnsOnMismatchAndNeedsNewUp() throws Exception {
        state("old_topics", topicLine("order", 3, ""));
        state("new_topics", topicLine("order", 1, ""));
        Run mismatch = run("topics");
        assertThat(mismatch.code()).isNotZero();
        assertThat(mismatch.out()).contains("order — 新しい 3 台にすでにあり、パーティション数が違う(旧 3 · 新 1)");
        assertThat(file("create.log")).isEmpty();

        state("new_down", "");
        Run down = run("topics");
        assertThat(down.code()).isNotZero();
        assertThat(down.out()).contains("新しい 3 台がすべて立っていない");
    }

    @Test
    @DisplayName("cutover-check — 다섯 조건이 맞으면 옛 끝 오프셋을 적는다")
    void cutoverCheckPassesAndRecords() throws Exception {
        healthy();
        Run r = run("cutover-check");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("DLT は空").contains("グループ遅延 ≤ 0").contains("ブローカー 3").contains("ISR 不足のパーティション 0")
                .contains("旧トピックがすべて新しい 3 台に").contains("通過");
        assertThat(Files.readString(stateDir.resolve("old-end-offsets.txt"))).contains("order:0:120");
    }

    @Test
    @DisplayName("cutover-check — Streams 내부 토픽(repartition · changelog)의 지연은 빼지만 같은 그룹의 원천 토픽 지연은 막는다")
    void streamsInternalLagIgnored() throws Exception {
        healthy();
        state("old_groups", file("old_groups") + "saga-projection order 0 100 120 20 - - -\n");
        Run r = run("cutover-check");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("グループ遅延が残っている(許容 0): saga-projection=20");

        // 손님이 흐르는 창 — 허용치 안이면 넘기고 진짜 판정은 tail(실습 P1-1) / [JA] 許容値内なら通す
        Run tolerated = run("cutover-check", "LAG_MAX=20");
        assertThat(tolerated.code()).as(tolerated.out()).isZero();
        assertThat(tolerated.out()).contains("グループ遅延 ≤ 20");
    }

    @Test
    @DisplayName("cutover-check — DLT 남음 · 그룹 지연 · 브로커 둘 · ISR 모자람 · 없는 토픽을 모두 알리고 기록하지 않는다")
    void cutoverCheckFailsOnEachCondition() throws Exception {
        healthy();
        state("old_end", "order:0:120\norder.DLT:0:9\norder.DLT:1:0\norder.DLT:2:0\n");
        state("old_groups", "GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID\n"
                + "payment-request order 0 100 120 20 - - -\n");
        state("brokers", "2");
        state("under", "1");
        state("new_topics", topicLine("order", 1, ""));

        Run r = run("cutover-check");

        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("DLT にメッセージが残っている: order.DLT=2").contains("グループ遅延が残っている(許容 0): payment-request=20")
                .contains("登録ブローカー 2").contains("ISR 不足のパーティション 1").contains("新しい 3 台にないトピック: order.DLT")
                .contains("切り替え前の確認に失敗");
        assertThat(stateDir.resolve("old-end-offsets.txt")).doesNotExist();
    }

    @Test
    @DisplayName("cutover-check · tail — 옛 오프셋을 못 읽으면 '비었다' 로 보이지 않고 멈춘다")
    void unreadableOffsetsStop() throws Exception {
        healthy();
        state("old_end", "");
        Run r = run("cutover-check");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("旧 kafka のオフセットを読めなかった").doesNotContain("DLT は空");
    }

    @Test
    @DisplayName("tail — 기록 뒤 옛 kafka 에 쓰인 메시지를 토픽마다 센다(파티션 1 과 10 을 섞지 않는다 · 기록 뒤 생긴 토픽도) · 없으면 0")
    void tailCountsMessagesAfterRecord() throws Exception {
        healthy();
        state("old_end", "order:0:120\norder:1:5\norder:10:50\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        state("old_begin", "order:0:0\norder:1:0\norder:10:0\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        assertThat(run("cutover-check").code()).isZero();

        Run none = run("tail");
        assertThat(none.code()).as(none.out()).isZero();
        assertThat(none.out()).contains("尻尾 0");

        // 기록 뒤 옛 클러스터에 새로 생긴 토픽(전환 중 자동 생성)의 메시지도 꼬리다 — 기록에 없다고 빠지면 안 된다
        // [JA] 記録の後に旧クラスタで新しくできたトピック(切り替え中の自動作成)のメッセージも尻尾 — 記録にないからと漏れてはいけない
        state("old_end", "order:0:123\norder:1:5\norder:10:51\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\nlate:0:3\n"
                // 브로커 · Streams 내부 토픽은 꼬리가 아니다(실습 P1-1 — __consumer_offsets 319 · __transaction_state 516 이 섞였다)
                // [JA] ブローカー · Streams の内部トピックは尻尾ではない(ラボ P1-1 — __consumer_offsets 319 · __transaction_state 516 が混じった)
                + "__consumer_offsets:0:9\nsaga-projection-x-changelog:0:5\n");
        Run some = run("tail");
        assertThat(some.code()).isNotZero();
        assertThat(some.out()).contains("order 4").contains("late 3").doesNotContain("order.DLT")
                .doesNotContain("__consumer_offsets").doesNotContain("changelog");
    }

    @Test
    @DisplayName("retire-previous — 앱이 새 셋을 가리키고 꼬리가 0 일 때만 옛 kafka 를 0 으로")
    void retirePreviousNeedsSwitchAndNoTail() throws Exception {
        healthy();
        assertThat(run("cutover-check").code()).isZero();

        Run beforeSwitch = run("retire-previous");
        assertThat(beforeSwitch.code()).isNotZero();
        assertThat(beforeSwitch.out()).contains("まだ旧 kafka");

        state("app_url", "kafka-ha-a-0.kafka-ha.kafka.svc.cluster.local:9092,kafka-ha-d-0.kafka-ha.kafka.svc.cluster.local:9092");
        state("old_end", "order:0:121\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        Run withTail = run("retire-previous");
        assertThat(withTail.code()).isNotZero();
        assertThat(withTail.out()).contains("尻尾が残っている");
        assertThat(file("order.log")).doesNotContain("old-0");

        state("old_end", "order:0:120\norder.DLT:0:7\norder.DLT:1:0\norder.DLT:2:0\n");
        Run done = run("retire-previous");
        assertThat(done.code()).as(done.out()).isZero();
        assertThat(file("order.log")).contains("old-0");
    }

    @Test
    @DisplayName("retire-new — 앱이 아직 옛 kafka 일 때만 새 셋 셋을 0 으로")
    void retireNewOnlyBeforeSwitch() throws Exception {
        state("app_url", "kafka-ha-a-0.kafka-ha.kafka.svc.cluster.local:9092");
        Run onNew = run("retire-new");
        assertThat(onNew.code()).isNotZero();
        assertThat(onNew.out()).contains("新しい 3 台を指している");

        state("app_url", "kafka.kafka.svc.cluster.local:9092");
        Run r = run("retire-new");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).contains("new-0-kafka-ha-a").contains("new-0-kafka-ha-d").contains("new-0-kafka-ha-s");
    }

    @Test
    @DisplayName("apply-manifest — 그 라벨로만 비교 · 적용하고 셋의 롤아웃을 기다린다")
    void applyManifestByLabelOnly() throws Exception {
        Run r = run("apply-manifest");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").split("\n")).containsExactly("diff", "apply", "rollout-kafka-ha-a --timeout=600s",
                "rollout-kafka-ha-d --timeout=600s", "rollout-kafka-ha-s --timeout=600s");
        assertThat(file("kubectl.log")).doesNotContain("apply -k").doesNotContain("deploy/kafka");
    }
}
