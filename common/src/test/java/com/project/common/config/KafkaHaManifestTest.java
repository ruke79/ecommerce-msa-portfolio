package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Kafka 브로커 셋 덧씌우기(k8s-overlays/kafka-ha, docs/126 §2 · §4-1 ④) — 배치 · 정족수 · 복제 기본값이 설계와 맞는지.
 *
 * <p>노드마다 StatefulSet 하나(Ampere · 데이터 · 상태 노드), 정족수 투표자는 세 파드의 고정 이름, 광고 주소는 자기 이름.
 * 복제 기본값 — 특히 {@code default.replication.factor=3}: saga-projection Streams 는 내부 토픽 RF 를 -1(브로커 기본)로 두므로,
 * 빠뜨리면 그 토픽만 RF 1 로 남아 조용히 단일 장애점이 된다. 자동 생성 끔(실습 P0-2 — 주요 토픽 31개가 자동 생성이었다).
 * 이미지는 옛 브로커와 같은 판(docs/126 §6 ③), CLUSTER_ID 는 옛 것과 다르다.
 * [JA] Kafka 3 台の重ねがけ — 配置 · クォーラム · 複製の既定値が設計どおりか。default.replication.factor=3 は Streams の内部トピック
 *      (RF -1 = ブローカー既定)を 3 にする役目。自動作成オフ。イメージは旧と同じ版、CLUSTER_ID は旧と別。
 */
@DisplayName("Kafka 브로커 셋 덧씌우기 — 배치 · 정족수 · 복제 기본값 · 이미지(docs/126)")
class KafkaHaManifestTest {

    private static final String MANIFEST = "k8s-overlays/kafka-ha/kafka-ha.yaml";
    private static final String OLD = "k8s/90-dev-infra.yaml";
    private static final String DOMAIN = "kafka-ha.kafka.svc.cluster.local";

    /** StatefulSet → (node.id, nodeSelector 키, 테인트 허용 키 — 없으면 null). [JA] 配置の表(docs/126 §2)。 */
    private static final Map<String, Object[]> PLACEMENT = new LinkedHashMap<>();
    static {
        PLACEMENT.put("kafka-ha-a", new Object[] {"1", "node-role.kubernetes.io/control-plane", null});
        PLACEMENT.put("kafka-ha-d", new Object[] {"2", "ecommerce.io/data", "ecommerce.io/data"});
        PLACEMENT.put("kafka-ha-s", new Object[] {"3", "ecommerce.io/state", "ecommerce.io/state"});
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String path) throws IOException {
        return Files.readString(repoRoot().resolve(path), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> docs(String path) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object d : new Yaml().loadAll(read(path))) {
            if (d instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> m(Object o, String key) {
        return (Map<String, Object>) ((Map<String, Object>) o).get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o, String key) {
        Object v = ((Map<String, Object>) o).get(key);
        return v == null ? List.of() : (List<Map<String, Object>>) v;
    }

    private static Map<String, Object> find(List<Map<String, Object>> all, String kind, String name) {
        return all.stream().filter(d -> kind.equals(d.get("kind")) && name.equals(m(d, "metadata").get("name")))
                .findFirst().orElseThrow(() -> new AssertionError(kind + " " + name + " 가 없다"));
    }

    private static Map<String, Object> podSpec(Map<String, Object> workload) {
        return m(m(m(workload, "spec"), "template"), "spec");
    }

    private static Map<String, Object> kafka(Map<String, Object> podSpec) {
        return list(podSpec, "containers").stream().filter(c -> "kafka".equals(c.get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("kafka 컨테이너가 없다"));
    }

    private static Map<String, String> env(Map<String, Object> container) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> e : list(container, "env")) {
            out.put((String) e.get("name"), e.get("value") == null ? null : String.valueOf(e.get("value")));
        }
        return out;
    }

    @Test
    @DisplayName("노드마다 StatefulSet 하나 — Ampere · 데이터 · 상태 노드, node.id 1 · 2 · 3, 헤드리스 kafka-ha")
    void oneStatefulSetPerNode() throws IOException {
        List<Map<String, Object>> all = docs(MANIFEST);
        assertThat(all.stream().filter(d -> "StatefulSet".equals(d.get("kind"))).map(d -> m(d, "metadata").get("name")))
                .as("StatefulSet 은 표의 셋뿐 — 집 노드 · DB 노드에는 두지 않는다(docs/126 §2)")
                .containsExactlyInAnyOrderElementsOf(PLACEMENT.keySet());
        for (Map.Entry<String, Object[]> p : PLACEMENT.entrySet()) {
            Map<String, Object> sts = find(all, "StatefulSet", p.getKey());
            assertThat(m(sts, "spec").get("replicas")).as(p.getKey() + " replicas — 순번마다 노드를 다르게 둘 수 없다").isEqualTo(1);
            assertThat(m(sts, "spec").get("serviceName")).as(p.getKey() + " serviceName").isEqualTo("kafka-ha");
            Map<String, Object> spec = podSpec(sts);
            assertThat(m(spec, "nodeSelector")).as(p.getKey() + " nodeSelector").containsEntry((String) p.getValue()[1], "true");
            String taint = (String) p.getValue()[2];
            List<Map<String, Object>> tol = list(spec, "tolerations");
            if (taint == null) {
                assertThat(tol).as(p.getKey() + " — Ampere 에는 테인트가 없다").isEmpty();
            } else {
                assertThat(tol).as(p.getKey() + " — 그 노드의 테인트를 견딘다")
                        .anySatisfy(t -> assertThat(t).containsEntry("key", taint).containsEntry("effect", "NoSchedule"));
            }
            assertThat(env(kafka(spec))).as(p.getKey() + " node.id").containsEntry("KAFKA_NODE_ID", (String) p.getValue()[0]);
            assertThat(spec.get("enableServiceLinks")).as(p.getKey() + " — KAFKA_PORT 주입을 끈다(cp-kafka 가 설정 port 로 읽고 죽는다)")
                    .isEqualTo(false);
        }
        Map<String, Object> svc = find(all, "Service", "kafka-ha");
        assertThat(m(svc, "spec").get("clusterIP")).as("헤드리스 — 파드마다 고정 이름").isEqualTo("None");
        assertThat(m(svc, "spec").get("publishNotReadyAddresses"))
                .as("준비 전에도 이름이 풀려야 컨트롤러끼리 정족수를 만든다 — readiness 는 정족수 뒤에 열린다").isEqualTo(true);
    }

    @Test
    @DisplayName("정족수 · 광고 주소 — 세 파드의 고정 이름, id 가 StatefulSet 과 맞고, CLUSTER_ID 는 셋이 같고 옛 것과 다르다")
    void quorumAndAddresses() throws IOException {
        List<Map<String, Object>> all = docs(MANIFEST);
        String expectedVoters = String.join(",",
                "1@kafka-ha-a-0." + DOMAIN + ":9093", "2@kafka-ha-d-0." + DOMAIN + ":9093", "3@kafka-ha-s-0." + DOMAIN + ":9093");
        String clusterId = null;
        for (String name : PLACEMENT.keySet()) {
            Map<String, String> env = env(kafka(podSpec(find(all, "StatefulSet", name))));
            assertThat(env).as(name + " 정족수 투표자").containsEntry("KAFKA_CONTROLLER_QUORUM_VOTERS", expectedVoters);
            assertThat(env).as(name + " — 브로커 겸 컨트롤러").containsEntry("KAFKA_PROCESS_ROLES", "broker,controller");
            assertThat(env.get("KAFKA_ADVERTISED_LISTENERS")).as(name + " 광고 주소는 자기 고정 이름 — Service(kafka)를 광고하면 브로커 셋을 못 쓴다")
                    .isEqualTo("PLAINTEXT://$(POD_NAME)." + DOMAIN + ":9092");
            assertThat(env).as(name + " — POD_NAME 이 광고 주소보다 먼저 있어야 $(POD_NAME) 이 풀린다").containsKey("POD_NAME");
            assertThat(new ArrayList<>(env.keySet()).indexOf("POD_NAME"))
                    .isLessThan(new ArrayList<>(env.keySet()).indexOf("KAFKA_ADVERTISED_LISTENERS"));
            if (clusterId == null) {
                clusterId = env.get("CLUSTER_ID");
            }
            assertThat(env.get("CLUSTER_ID")).as(name + " CLUSTER_ID — 셋이 같다").isEqualTo(clusterId).isNotBlank();
        }
        Matcher old = Pattern.compile("name: CLUSTER_ID, value: \"([^\"]+)\"").matcher(read(OLD));
        assertThat(old.find()).as("k8s/90 의 옛 CLUSTER_ID").isTrue();
        assertThat(clusterId).as("새 CLUSTER_ID 는 옛 것과 달라야 옛 브로커가 잘못 붙지 못한다").isNotEqualTo(old.group(1));
    }

    @Test
    @DisplayName("복제 기본값 — default RF 3 · min ISR 2 · 오프셋 · 트랜잭션 로그 RF 3 · 자동 생성 끔 · unclean 끔")
    void replicationDefaults() throws IOException {
        List<Map<String, Object>> all = docs(MANIFEST);
        for (String name : PLACEMENT.keySet()) {
            assertThat(env(kafka(podSpec(find(all, "StatefulSet", name)))))
                    .as(name + " — docs/126 §2 의 목록")
                    .containsEntry("KAFKA_DEFAULT_REPLICATION_FACTOR", "3")
                    .containsEntry("KAFKA_MIN_INSYNC_REPLICAS", "2")
                    .containsEntry("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "3")
                    .containsEntry("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "3")
                    .containsEntry("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "2")
                    .containsEntry("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
                    .containsEntry("KAFKA_UNCLEAN_LEADER_ELECTION_ENABLE", "false");
        }
    }

    @Test
    @DisplayName("이미지는 옛 브로커와 같은 판 · 모든 객체에 kafka-ha 라벨 · kustomization 없음")
    void sameImageLabelsAndNoKustomization() throws IOException {
        List<Map<String, Object>> all = docs(MANIFEST);
        Map<String, Object> oldKafka = docs(OLD).stream()
                .filter(d -> "Deployment".equals(d.get("kind")) && "kafka".equals(m(d, "metadata").get("name")))
                .findFirst().orElseThrow(() -> new AssertionError("k8s/90 의 kafka Deployment 가 없다"));
        Object oldImage = kafka(podSpec(oldKafka)).get("image");
        for (String name : PLACEMENT.keySet()) {
            assertThat(kafka(podSpec(find(all, "StatefulSet", name))).get("image"))
                    .as(name + " — 이 일에서 바뀌는 것은 '노드 셋' 하나(docs/126 §6 ③), 판 올림은 따로").isEqualTo(oldImage);
        }
        for (Map<String, Object> d : all) {
            assertThat(m(m(d, "metadata"), "labels")).as(d.get("kind") + " " + m(d, "metadata").get("name")
                    + " — ops/78 은 이 라벨로만 비교 · 적용한다").containsEntry("ecommerce.io/infra", "kafka-ha");
            assertThat(m(d, "metadata")).as("네임스페이스는 옛 것과 같은 kafka — 망 정책이 네임스페이스 단위").containsEntry("namespace", "kafka");
        }
        assertThat(Files.exists(repoRoot().resolve("k8s-overlays/kafka-ha/kustomization.yaml")))
                .as("kustomization.yaml 이 있으면 apply -k 로 단계를 건너뛸 수 있다 — 적용은 ops/78 로만").isFalse();
    }

    @Test
    @DisplayName("saga-projection Streams 의 내부 토픽 RF 는 -1(브로커 기본) 또는 3 — 1 · 2 는 브로커 셋에서도 단일 장애점")
    void streamsReplicationFactor() throws IOException {
        String src = read("saga-projection/src/main/java/com/project/saga_projection/config/KafkaStreamsConfig.java");
        Matcher rf = Pattern.compile("REPLICATION_FACTOR_CONFIG\\s*,\\s*(-?\\d+)").matcher(src);
        assertThat(rf.find()).as("KafkaStreamsConfig 의 REPLICATION_FACTOR_CONFIG").isTrue();
        assertThat(rf.group(1)).as("-1 이면 브로커의 default.replication.factor(3)를 따른다").isIn("-1", "3");
    }

    @Test
    @DisplayName("지표 — kafka-exporter 하나가 세 브로커에 붙고 포트 이름 metrics(9308, 관리 포트 9180 아님) · 이미지 판 + 다이제스트 · 에이전트 작업 · 망 정책 · Role 이 같은 이름을 쓴다")
    void exporterIsScrapedByName() throws IOException {
        List<Map<String, Object>> all = docs(MANIFEST);
        Map<String, Object> dep = find(all, "Deployment", "kafka-ha-exporter");
        Map<String, Object> spec = podSpec(dep);
        assertThat(m(m(m(dep, "spec"), "template"), "metadata")).extracting(md -> m(md, "labels"))
                .satisfies(l -> assertThat((Map<String, Object>) l).containsEntry("app", "kafka-ha-exporter"));
        assertThat(m(dep, "spec")).as("같은 수가 겹쳐 나오지 않게 하나").containsEntry("replicas", 1);
        List<Map<String, Object>> cs = list(spec, "containers");
        assertThat(cs).hasSize(1);
        Map<String, Object> c = cs.get(0);
        assertThat((String) c.get("image")).as("정확한 판 + 다이제스트").matches("mirror\\.gcr\\.io/danielqsj/kafka-exporter:v\\d+\\.\\d+\\.\\d+@sha256:[0-9a-f]{64}");
        @SuppressWarnings("unchecked")
        List<String> args = (List<String>) c.get("args");
        List<String> servers = args.stream().filter(a -> a.startsWith("--kafka.server=")).map(a -> a.substring(15)).toList();
        assertThat(servers).as("세 브로커의 고정 이름 — 하나만이면 그 브로커가 내려갈 때 지표도 사라진다")
                .containsExactlyInAnyOrder(PLACEMENT.keySet().stream().map(n -> n + "-0." + DOMAIN + ":9092").toArray(String[]::new));
        assertThat(args).contains("--web.listen-address=:9308");
        assertThat(list(c, "ports")).as("에이전트는 포트 이름 metrics 만 긁는다(B-119 — 9180 은 자바 관리 포트)")
                .containsExactly(Map.of("name", "metrics", "containerPort", 9308));
        Map<String, Object> role = find(all, "Role", "metrics-agent-pods");
        assertThat(role.toString()).contains("pods").contains("list").doesNotContain("secrets");
        assertThat(find(all, "RoleBinding", "metrics-agent-pods").toString()).contains("name=metrics-agent, namespace=ecommerce");

        for (String agent : List.of("k8s-overlays/external/metrics-agent.yaml")) {
            String a = read(agent);
            int at = a.indexOf("- job_name: kafka-ha");
            assertThat(at).as(agent + " 의 작업 kafka-ha").isPositive();
            int next = a.indexOf("- job_name:", at + 5);
            String job = a.substring(at, next < 0 ? a.length() : next);
            assertThat(job).as(agent).contains("names: [kafka]").contains("regex: kafka-ha-exporter").contains("regex: metrics")
                    .contains("regex: Running");
        }
        String egress = read("k8s/97-network-policy-egress.yaml");
        assertThat(egress).as("metrics-agent 의 나가는 연결 — 그 파드 · 그 포트만")
                .containsPattern("kubernetes\\.io/metadata\\.name: kafka \\}\\s+podSelector:\\s+matchLabels: \\{ app: kafka-ha-exporter \\}\\s+ports:\\s+- \\{ protocol: TCP, port: 9308 \\}");
        String rules = read("observability/alert-rules.yml");
        for (String alert : List.of("KafkaPartitionBelowMinIsr", "KafkaPartitionUnderReplicated", "KafkaBrokerMissing")) {
            int at = rules.indexOf("- alert: " + alert);
            assertThat(at).as(alert).isPositive();
            assertThat(rules.substring(at, rules.indexOf("annotations:", at))).as(alert + " — 작업 이름이 에이전트와 같아야 지표를 본다")
                    .contains("{job=\"kafka-ha\"}");
        }
    }

    @Test
    @DisplayName("꼬리 거울(MirrorMaker 2) — 다른 라벨 · 같은 이미지 · 이름 그대로 한 방향 · latest · read_committed · 그룹 · 설정을 옮기지 않음 · 기록 주기 5초 · ops/78 과 같은 이름")
    void tailMirror() throws IOException {
        String path = "k8s-overlays/kafka-ha/kafka-ha-mirror.yaml";
        List<Map<String, Object>> all = docs(path);
        for (Map<String, Object> d : all) {
            assertThat(m(m(d, "metadata"), "labels")).as(d.get("kind") + " — apply-manifest(kafka-ha 라벨)가 거울까지 띄우지 않게 따로")
                    .containsEntry("ecommerce.io/infra", "kafka-ha-mirror");
            assertThat(m(d, "metadata")).containsEntry("namespace", "kafka");
        }
        Map<String, Object> dep = find(all, "Deployment", "kafka-ha-mirror");
        assertThat(m(dep, "spec")).as("둘이 돌면 같은 기록을 두고 다툰다").containsEntry("replicas", 1)
                .containsEntry("strategy", Map.of("type", "Recreate"));
        Map<String, Object> c = list(podSpec(dep), "containers").get(0);
        assertThat(c.get("image")).as("브로커와 같은 이미지의 connect-mirror-maker")
                .isEqualTo(kafka(podSpec(find(docs(MANIFEST), "StatefulSet", "kafka-ha-a"))).get("image"));
        assertThat(env(c)).as("이미지의 기본 log4j 경로가 없어 로그가 한 줄도 안 나왔다(실습)").containsKey("KAFKA_LOG4J_OPTS");

        Map<String, String> props = new LinkedHashMap<>();
        for (String line : ((String) m(find(all, "ConfigMap", "kafka-ha-mirror"), "data").get("mm2.properties")).split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && !line.trim().startsWith("#")) {
                props.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        assertThat(props.get("old.bootstrap.servers")).isEqualTo("kafka.kafka.svc.cluster.local:9092");
        assertThat(props.get("new.bootstrap.servers").split(",")).as("세 브로커의 고정 이름")
                .containsExactlyInAnyOrder(PLACEMENT.keySet().stream().map(n -> n + "-0." + DOMAIN + ":9092").toArray(String[]::new));
        assertThat(props).as("이름 그대로(앱이 같은 이름을 읽는다) · 한 방향(되돌아오는 고리 없음)")
                .containsEntry("replication.policy.class", "org.apache.kafka.connect.mirror.IdentityReplicationPolicy")
                .containsEntry("old->new.enabled", "true").containsEntry("new->old.enabled", "false")
                .as("latest — 과거 7일을 새 셋에 다시 쓰면 새 그룹(earliest)이 모두 다시 처리한다 · 트랜잭션 토픽은 커밋된 것만")
                .containsEntry("old->new.consumer.auto.offset.reset", "latest")
                .containsEntry("old->new.consumer.isolation.level", "read_committed")
                .as("토픽은 ops/78 topics 가 RF 3 · 설정째 만든다 · 그룹 오프셋은 새 셋에서 새로(docs/126 §4-2)")
                .containsEntry("sync.topic.configs.enabled", "false").containsEntry("sync.group.offsets.enabled", "false")
                .containsEntry("emit.checkpoints.enabled", "false")
                .as("옛 클러스터(RF 1)에 거울의 토픽을 만들지 않는다").containsEntry("offset-syncs.topic.location", "target")
                .as("워커 설정은 대상 접두사로만 들어간다(접두사 없이는 60초) — tail · mirror-stop 이 이 기록을 읽는다")
                .containsEntry("new.offset.flush.interval.ms", "5000");
        assertThat(props.get("topics.exclude")).as("브로커 · Streams 내부 · 거울 자신").contains("__.*").contains(".*-repartition")
                .contains(".*-changelog").contains("mm2-.*");

        String script = read("ops/78-kafka-ha.sh");
        assertThat(script).as("ops/78 이 같은 라벨 · 이름 · 기록 토픽(mm2-offsets.<원천 별칭>.internal)을 쓴다")
                .contains("MIRROR_LABEL=\"ecommerce.io/infra=kafka-ha-mirror\"").contains("MIRROR_DEPLOY=\"deploy/kafka-ha-mirror\"")
                .contains("MIRROR_OFFSETS=\"mm2-offsets.old.internal\"").contains("k8s-overlays/kafka-ha/kafka-ha-mirror.yaml");
    }
}
