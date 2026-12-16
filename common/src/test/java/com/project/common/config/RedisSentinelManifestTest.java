package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 공용 Redis Sentinel 덧씌우기(k8s-overlays/redis-sentinel, docs/119 §3 · §5) — 배치 · 설정 · 지표가 설계와 맞는지.
 *
 * <p>Redis 하나 · Sentinel 둘은 Ampere(control-plane), Redis 하나 · Sentinel 하나는 상태 노드 — 집 · 데이터 · DB 노드에는 없다(§3-1).
 * 두 Redis 는 옛 redis 와 같은 비밀번호(requirepass = masterauth)와 같은 메모리 상한이어야 옛 것의 복제로 붙고 승격 뒤 바로 쫓아내지
 * 않는다. Sentinel 설정은 메모리에(디스크가 멈춰도 돈다), 전환 표지 이름은 세 스크립트(Sentinel 초기화 · Redis 시작 · ops/75)가 같다.
 * 지표는 redis_exporter 의 포트 이름 metrics(9121) — 자바의 관리 포트 규칙(B-119 · 9180)과 따로, 에이전트 작업 · 나가는 정책 · 읽기 권한이 함께.
 * [JA] Sentinel の重ねがけ — 配置 · 設定 · 指標が設計どおりか。二つの Redis は旧 redis と同じパスワード · メモリ上限、Sentinel の設定は
 *      メモリ、切り替え印の名前は三つのスクリプトで同じ、指標は exporter のポート名 metrics(9121)。
 */
@DisplayName("Redis Sentinel 덧씌우기 — 배치 · 비밀번호 · 메모리 · 표지 · 지표(docs/119)")
class RedisSentinelManifestTest {

    private static final String MANIFEST = "k8s-overlays/redis-sentinel/redis-sentinel.yaml";
    private static final String CONTROL_PLANE = "node-role.kubernetes.io/control-plane";
    private static final String STATE = "ecommerce.io/state";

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

    private static Map<String, Object> find(String kind, String name) throws IOException {
        return docs(MANIFEST).stream().filter(d -> kind.equals(d.get("kind")) && name.equals(m(d, "metadata").get("name")))
                .findFirst().orElseThrow(() -> new AssertionError(kind + " " + name + " 가 없다"));
    }

    private static Map<String, Object> podSpec(String sts) throws IOException {
        return m(m(m(find("StatefulSet", sts), "spec"), "template"), "spec");
    }

    private static Map<String, Object> container(Map<String, Object> spec, String name) {
        List<Map<String, Object>> all = new ArrayList<>(list(spec, "initContainers"));
        all.addAll(list(spec, "containers"));
        return all.stream().filter(c -> name.equals(c.get("name"))).findFirst().orElseThrow(() -> new AssertionError(name));
    }

    private static String env(Map<String, Object> c, String name) {
        return list(c, "env").stream().filter(e -> name.equals(e.get("name"))).findFirst()
                .map(e -> e.containsKey("value") ? String.valueOf(e.get("value")) : String.valueOf(e.get("valueFrom")))
                .orElse(null);
    }

    private static String script(String key) throws IOException {
        return String.valueOf(m(find("ConfigMap", "redis-ha-scripts"), "data").get(key));
    }

    @Test
    @DisplayName("🔴 배치 — Redis 하나 · Sentinel 둘은 Ampere, Redis 하나 · Sentinel 하나는 상태 노드(허용 포함), 다른 노드에는 없다")
    void placement() throws IOException {
        for (String sts : List.of("redis-ha-a", "redis-sentinel-a")) {
            assertThat(podSpec(sts).get("nodeSelector")).as(sts).isEqualTo(Map.of(CONTROL_PLANE, "true"));
            assertThat(list(podSpec(sts), "tolerations")).as(sts + " — 다른 노드로 새지 않게 허용 없음").isEmpty();
        }
        for (String sts : List.of("redis-ha-s", "redis-sentinel-s")) {
            assertThat(podSpec(sts).get("nodeSelector")).as(sts).isEqualTo(Map.of(STATE, "true"));
            assertThat(list(podSpec(sts), "tolerations")).as(sts)
                    .containsExactly(Map.of("key", STATE, "operator", "Equal", "value", "true", "effect", "NoSchedule"));
        }
        assertThat(read(MANIFEST)).doesNotContain("ecommerce.io/data").doesNotContain("ecommerce.io/db").doesNotContain("ecommerce.io/remote");
        // 정족수 2 · 선출 과반 2 — Ampere 에 둘(상태 노드가 꺼져도 전환), 모두 셋
        // [JA] 定足数 2 · 選出の過半 2 — Ampere に二つ(状態ノードが落ちても切り替え)、合計三つ
        assertThat(m(find("StatefulSet", "redis-sentinel-a"), "spec").get("replicas")).isEqualTo(2);
        assertThat(m(find("StatefulSet", "redis-sentinel-s"), "spec").get("replicas")).isEqualTo(1);
        assertThat(m(find("StatefulSet", "redis-ha-a"), "spec").get("replicas")).isEqualTo(1);
        assertThat(m(find("StatefulSet", "redis-ha-s"), "spec").get("replicas")).isEqualTo(1);
        for (String sts : List.of("redis-sentinel-a", "redis-sentinel-s")) {
            assertThat(env(container(podSpec(sts), "find-master"), "QUORUM")).isEqualTo("2");
        }
    }

    @Test
    @DisplayName("🔴 두 Redis — 옛 redis 와 같은 비밀번호(requirepass = masterauth = redis-auth) · 같은 maxmemory · limits · volatile-lru · AOF")
    @SuppressWarnings("unchecked")
    void redisMatchesTheOldOne() throws IOException {
        // 옛 k8s/90 redis — 같은 값이어야 옛 것의 복제로 붙고(비밀번호) 승격 뒤 바로 쫓아내지 않는다(메모리)
        // [JA] 旧 k8s/90 の redis — 同じ値でなければ旧の複製として付けず(パスワード)、昇格直後に追い出す(メモリ)
        Map<String, Object> oldDeploy = docs("k8s/90-dev-infra.yaml").stream()
                .filter(d -> "Deployment".equals(d.get("kind")) && "redis".equals(m(d, "metadata").get("name"))
                        && "redis".equals(m(d, "metadata").get("namespace")))
                .findFirst().orElseThrow();
        Map<String, Object> old = list(m(m(m(oldDeploy, "spec"), "template"), "spec"), "containers").get(0);
        for (String sts : List.of("redis-ha-a", "redis-ha-s")) {
            Map<String, Object> c = container(podSpec(sts), "redis");
            List<String> args = (List<String>) c.get("args");
            String joined = String.join(" ", args);
            assertThat(joined).as(sts).contains("--requirepass $(REDIS_PASSWORD)").contains("--masterauth $(REDIS_PASSWORD)")
                    .contains("--maxmemory $(REDIS_MAXMEMORY)").contains("--maxmemory-policy volatile-lru")
                    .contains("--appendonly yes").contains("--replica-announce-ip $(POD_FQDN)")
                    .doesNotContain("replicaof").doesNotContain("min-replicas-to-write");
            assertThat(env(c, "REDIS_PASSWORD")).isEqualTo(env(old, "REDIS_PASSWORD")).contains("redis-auth");
            assertThat(env(c, "REDIS_MAXMEMORY")).isEqualTo(env(old, "REDIS_MAXMEMORY"));
            assertThat(m(m(c, "resources"), "limits").get("memory")).isEqualTo(m(m(old, "resources"), "limits").get("memory"));
            assertThat(c.get("command")).as(sts + " — 뜰 때마다 지금의 주를 묻는 시작 스크립트")
                    .isEqualTo(List.of("sh", "/scripts/redis-start.sh"));
        }
        assertThat(podSpec("redis-ha-a").get("containers")).isEqualTo(podSpec("redis-ha-s").get("containers"));
    }

    @Test
    @DisplayName("🔴 이미지 — Redis · Sentinel · 초기화는 정확한 판 + 다이제스트 하나, exporter 도 다이제스트")
    void imagesPinnedAndShared() throws IOException {
        Set<String> redis = new LinkedHashSet<>();
        Set<String> exporter = new LinkedHashSet<>();
        for (String sts : List.of("redis-ha-a", "redis-ha-s", "redis-sentinel-a", "redis-sentinel-s")) {
            List<Map<String, Object>> all = new ArrayList<>(list(podSpec(sts), "initContainers"));
            all.addAll(list(podSpec(sts), "containers"));
            for (Map<String, Object> c : all) {
                ("exporter".equals(c.get("name")) ? exporter : redis).add(String.valueOf(c.get("image")));
            }
        }
        assertThat(redis).hasSize(1);
        assertThat(redis.iterator().next()).matches(".*/redis:\\d+\\.\\d+\\.\\d+-alpine@sha256:[0-9a-f]{64}");
        assertThat(exporter).hasSize(1);
        assertThat(exporter.iterator().next()).matches(".*/redis_exporter:v\\d+\\.\\d+\\.\\d+@sha256:[0-9a-f]{64}");
    }

    @Test
    @DisplayName("🔴 Sentinel — 설정은 메모리(emptyDir Memory) · 이름으로 기억(resolve · announce-hostnames) · 감지 5초 · min-replicas 없음(결정 A)")
    void sentinelConfig() throws IOException {
        for (String sts : List.of("redis-sentinel-a", "redis-sentinel-s")) {
            Map<String, Object> data = list(podSpec(sts), "volumes").stream().filter(v -> "data".equals(v.get("name"))).findFirst().orElseThrow();
            assertThat(m(data, "emptyDir")).as(sts).containsEntry("medium", "Memory");
            assertThat(env(container(podSpec(sts), "find-master"), "MASTER_NAME")).isEqualTo("ecommerce");
        }
        assertThat(script("sentinel-init.sh")).contains("sentinel resolve-hostnames yes").contains("sentinel announce-hostnames yes")
                .contains("down-after-milliseconds $MASTER_NAME 5000").contains("sentinel auth-pass $MASTER_NAME")
                .contains("sentinel sentinel-pass").contains("requirepass");
        assertThat(read(MANIFEST)).doesNotContain("min-replicas-to-write");
    }

    @Test
    @DisplayName("🔴 전환 표지 — Sentinel 초기화 · Redis 시작 · ops/75 가 같은 키, 표지 없는 주는 받지 않는다 · 이름 목록 = StatefulSet")
    void cutoverMarkAndNamesAgree() throws IOException {
        String ops = read("ops/75-redis-sentinel.sh");
        Matcher mark = Pattern.compile("(?m)^MARK=\"([^\"]+)\"").matcher(ops);
        assertThat(mark.find()).isTrue();
        for (String key : List.of("sentinel-init.sh", "redis-start.sh")) {
            assertThat(script(key)).as(key).contains("MARK=\"" + mark.group(1) + "\"").contains("EXISTS \"$MARK\"");
        }
        // 이름 목록 — StatefulSet 이름 × 수(파드 이름)와 같아야 서로를 찾는다
        // [JA] 名前の一覧 — StatefulSet 名 × 数(Pod 名)と同じでないと互いを見つけられない
        String sentinels = "redis-sentinel-a-0 redis-sentinel-a-1 redis-sentinel-s-0";
        assertThat(script("sentinel-init.sh")).contains("for s in " + sentinels + ";");
        assertThat(script("redis-start.sh")).contains("for s in " + sentinels + ";").contains("for r in redis-ha-a-0 redis-ha-s-0;");
        assertThat(script("sentinel-init.sh")).contains("for r in redis-ha-a-0 redis-ha-s-0;");
        assertThat(ops).contains("SENTINELS=\"" + sentinels + "\"").contains("A=\"redis-ha-a-0\"").contains("S=\"redis-ha-s-0\"")
                .contains("MASTER_NAME=\"${MASTER_NAME:-ecommerce}\"");
        // Redis 시작 — 주가 자기가 아니면 복제로(다시 뜬 옛 주가 혼자 주로 쓰기를 받지 않게, 2026-12-16 실습)
        // [JA] Redis の起動 — 主が自分でなければ複製として(再起動した旧主が単独の主として書き込みを受けないように、2026-12-16 実習)
        assertThat(script("redis-start.sh")).contains("--replicaof \"$MASTER\" 6379").contains("exec docker-entrypoint.sh \"$@\"");
    }

    @Test
    @DisplayName("🔴 모든 객체는 redis 네임스페이스 · ecommerce.io/infra=redis-ha — ops/75 가 그 라벨로만 비교 · 적용한다")
    void labelsAndNamespace() throws IOException {
        for (Map<String, Object> d : docs(MANIFEST)) {
            Map<String, Object> meta = m(d, "metadata");
            assertThat(meta.get("namespace")).as(d.get("kind") + " " + meta.get("name")).isEqualTo("redis");
            assertThat(m(meta, "labels")).as(d.get("kind") + " " + meta.get("name")).containsEntry("ecommerce.io/infra", "redis-ha");
        }
        assertThat(read("ops/75-redis-sentinel.sh")).contains("LABEL=\"ecommerce.io/infra=redis-ha\"");
    }

    @Test
    @DisplayName("🔴 지표 — exporter 포트 이름 metrics(9121) · 관리 포트(9180) 없음, 두 에이전트의 작업 · 나가는 정책 · 읽기 권한이 함께")
    @SuppressWarnings("unchecked")
    void metricsWiring() throws IOException {
        for (String sts : List.of("redis-ha-a", "redis-ha-s", "redis-sentinel-a", "redis-sentinel-s")) {
            Map<String, Object> exp = container(podSpec(sts), "exporter");
            assertThat(list(exp, "ports")).as(sts).containsExactly(Map.of("name", "metrics", "containerPort", 9121));
        }
        String code = read(MANIFEST).lines().filter(l -> !l.strip().startsWith("#")).reduce("", (a, b) -> a + b + "\n");
        assertThat(code).doesNotContain("9180").doesNotContain("name: management");
        for (String agent : List.of("k8s-overlays/external/metrics-agent.yaml")) {
            Map<String, Object> cm = docs(agent).stream().filter(d -> "ConfigMap".equals(d.get("kind"))).findFirst().orElseThrow();
            String tmpl = String.valueOf(m(cm, "data").values().iterator().next());
            Map<String, Object> prom = new Yaml().load(tmpl.replace("__HOST_IP__", "127.0.0.1"));
            for (String job : List.of("redis-ha", "redis-sentinel")) {
                Map<String, Object> j = ((List<Map<String, Object>>) prom.get("scrape_configs")).stream()
                        .filter(s -> job.equals(s.get("job_name"))).findFirst().orElseThrow(() -> new AssertionError(agent + " " + job));
                assertThat(String.valueOf(j.get("kubernetes_sd_configs"))).contains("names=[redis]");
                assertThat(String.valueOf(j.get("relabel_configs"))).as(agent + " " + job)
                        .contains("regex=" + job + ",").contains("regex=metrics,").contains("regex=Running,");
            }
        }
        // 나가는 정책 — 에이전트는 redis 네임스페이스의 그 파드 · 9121 만
        // [JA] 外向きポリシー — エージェントは redis 名前空間のその Pod · 9121 だけ
        Map<String, Object> egress = docs("k8s/97-network-policy-egress.yaml").stream()
                .filter(d -> "egress-metrics-agent".equals(m(d, "metadata").get("name"))).findFirst().orElseThrow();
        String rules = String.valueOf(m(egress, "spec").get("egress"));
        assertThat(rules).contains("{kubernetes.io/metadata.name=redis}")
                .contains("values=[redis-ha, redis-sentinel]").contains("port=9121");
        // 읽기 권한 — external 오버레이는 네임스페이스를 ecommerce 로 덮어써서 덧씌우기에 둔다
        // [JA] 読み取り権限 — external の重ねがけは名前空間を ecommerce に上書きするので重ねがけ側に置く
        Map<String, Object> rb = find("RoleBinding", "metrics-agent-pods");
        assertThat(list(rb, "subjects")).containsExactly(Map.of("kind", "ServiceAccount", "name", "metrics-agent", "namespace", "ecommerce"));
        assertThat(String.valueOf(list(find("Role", "metrics-agent-pods"), "rules"))).contains("pods").contains("list");
    }
}
