package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * k8s/70-autoscaling.yaml — HPA 마다 출렁임 막기(behavior) · 짝이 되는 PDB 하나 · 늘리면 안 되는 서비스 제외 (docs/107).
 *
 * <p>2026-11-29 앱 노드를 켠 동안만 전 서비스 HPA 를 켜는 실험(ops/68)을 준비하며 본 것: chat-service 의 PDB 가 두 번 적혀
 * 있었고(적용은 성공한다 — 뒤의 것이 이긴다, 고치는 사람이 한쪽만 고치면 조용히 되돌려진다), behavior 가 없어 requests 250m 의
 * 70%(175m)를 JVM 기동만으로 넘겨 재시작마다 3개로 튀었다가 5분 뒤 줄어드는 꼴이었다.
 *
 * <p>[JA] k8s/70 — HPA ごとに揺れ止め(behavior) · 対になる PDB 一つ · 増やしてはいけないサービスの除外。chat の PDB が二重に
 *      書かれていて、behavior がなく JVM 起動だけで 3 個に跳ねていた。
 */
@DisplayName("k8s/70 — HPA 마다 behavior · PDB 하나 · 늘리면 안 되는 서비스 제외")
class AutoscalingManifestTest {

    /** 늘리면 조용히 깨지는 것(B-34 — eureka 의 피어 설정) · 늘릴 이유가 없는 것. */
    // [JA] 増やすと黙って壊れるもの(B-34 — eureka のピア設定)· 増やす理由のないもの。
    private static final Set<String> MUST_NOT_SCALE = Set.of("eureka-server", "config-server", "saga-projection");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String relative) throws IOException {
        return Files.readString(repoRoot().resolve(relative), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> docs() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object d : new Yaml().loadAll(read("k8s/70-autoscaling.yaml"))) {
            if (d instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o, String key) {
        return (Map<String, Object>) ((Map<String, Object>) o).get(key);
    }

    private static String name(Map<String, Object> doc) {
        return (String) map(doc, "metadata").get("name");
    }

    private static List<Map<String, Object>> ofKind(String kind) throws IOException {
        return docs().stream().filter(d -> kind.equals(d.get("kind"))).toList();
    }

    /**
     * 읽기 경로(gateway · catalog)의 HPA 목표는 실측으로 정했다(docs/107 §7 H3) — 2026-11-30 2회차에 파드당 ~167 요청/초가 평균 0.23코어
     * (requests 250m 의 ~94%)라 70% 목표면 내내 최대에 붙었다. 목표를 requests 의 100% 아래로 되돌리면 같은 꼴이다. 상한(limit 1000m = 400%)을
     * 넘는 목표는 늘리기 전에 CPU 제한에 걸린다.
     * [JA] 読み取り経路の HPA 目標は実測で決めた — 70% だと常に最大に張り付いた。100% 未満に戻すと同じ形になる。
     */
    @Test
    @DisplayName("🔴 gateway · catalog 의 CPU 목표는 실측(파드당 ~167 요청/초 = requests 의 ~94%)보다 위 · 상한(400%) 아래")
    void readPathTargetsFollowMeasurement() throws IOException {
        for (Map<String, Object> hpa : ofKind("HorizontalPodAutoscaler")) {
            String n = name(hpa);
            if (!List.of("gateway-server", "catalog-service").contains(n)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> metric = ((List<Map<String, Object>>) map(hpa, "spec").get("metrics")).get(0);
            Object util = map(map(metric, "resource"), "target").get("averageUtilization");
            assertThat(util).as(n + " averageUtilization").isInstanceOf(Integer.class);
            assertThat((Integer) util).as(n + " — 100% 아래면 평소 부하에서 내내 최대(docs/107 §7 H3)").isGreaterThan(100).isLessThan(400);
        }
    }

    @Test
    @DisplayName("🔴 같은 (종류, 이름)이 두 번 없다 — 2026-11-29 chat-service PDB 가 두 번 적혀 있었다")
    void noDuplicateObjects() throws IOException {
        List<String> keys = docs().stream().map(d -> d.get("kind") + "/" + name(d)).toList();
        assertThat(keys).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("🔴 HPA 마다 behavior — 늘리기 60초 이상 지켜본 뒤 하나씩, 줄이기 300초 이상 지켜본 뒤")
    @SuppressWarnings("unchecked")
    void everyHpaHasDampedBehavior() throws IOException {
        List<Map<String, Object>> hpas = ofKind("HorizontalPodAutoscaler");
        assertThat(hpas).isNotEmpty();
        for (Map<String, Object> hpa : hpas) {
            Map<String, Object> behavior = map(hpa.get("spec"), "behavior");
            assertThat(behavior).as(name(hpa) + " 에 behavior 가 없다").isNotNull();
            Map<String, Object> up = (Map<String, Object>) behavior.get("scaleUp");
            Map<String, Object> down = (Map<String, Object>) behavior.get("scaleDown");
            assertThat(up).as(name(hpa) + " scaleUp").isNotNull();
            assertThat(down).as(name(hpa) + " scaleDown").isNotNull();
            assertThat((Integer) up.get("stabilizationWindowSeconds")).as(name(hpa) + " 늘리기 지켜보기").isGreaterThanOrEqualTo(60);
            assertThat((Integer) down.get("stabilizationWindowSeconds")).as(name(hpa) + " 줄이기 지켜보기").isGreaterThanOrEqualTo(300);
            List<Map<String, Object>> upPolicies = (List<Map<String, Object>>) up.get("policies");
            assertThat(upPolicies).as(name(hpa) + " 늘리기 정책").isNotEmpty()
                    .allSatisfy(p -> {
                        assertThat(p.get("type")).isEqualTo("Pods");
                        assertThat((Integer) p.get("value")).isEqualTo(1);
                    });
        }
    }

    @Test
    @DisplayName("HPA 대상마다 같은 이름의 PDB 가 정확히 하나 · 그 PDB 는 그 앱을 고르고 maxUnavailable 1")
    @SuppressWarnings("unchecked")
    void everyHpaTargetHasOnePdb() throws IOException {
        Set<String> targets = new TreeSet<>();
        for (Map<String, Object> hpa : ofKind("HorizontalPodAutoscaler")) {
            Map<String, Object> ref = map(hpa.get("spec"), "scaleTargetRef");
            assertThat(ref.get("kind")).isEqualTo("Deployment");
            assertThat(ref.get("name")).as("HPA 이름 = 대상 Deployment 이름(ops/68 · ops/28 이 그렇게 읽는다)").isEqualTo(name(hpa));
            targets.add((String) ref.get("name"));
        }
        Set<String> pdbs = new TreeSet<>();
        for (Map<String, Object> pdb : ofKind("PodDisruptionBudget")) {
            Map<String, Object> spec = (Map<String, Object>) pdb.get("spec");
            assertThat(spec.get("maxUnavailable")).as(name(pdb)).isEqualTo(1);
            assertThat(map(map(spec, "selector"), "matchLabels").get("app")).as(name(pdb)).isEqualTo(name(pdb));
            pdbs.add(name(pdb));
        }
        assertThat(pdbs).isEqualTo(targets);
    }

    @Test
    @DisplayName("늘리면 안 되는 서비스(eureka · config · saga-projection)는 HPA 대상이 아니다")
    void forbiddenTargetsAreExcluded() throws IOException {
        Set<String> names = new TreeSet<>();
        for (Map<String, Object> hpa : ofKind("HorizontalPodAutoscaler")) {
            names.add(name(hpa));
        }
        assertThat(names).doesNotContainAnyElementsOf(MUST_NOT_SCALE);
    }

    @Test
    @DisplayName("scaleTargetRef 는 한 줄 흐름 꼴 — ops/68 의 manifest_hpas 가 그 줄을 읽는다")
    void scaleTargetRefIsOneLine() throws IOException {
        long refs = read("k8s/70-autoscaling.yaml").lines().filter(l -> l.startsWith("  scaleTargetRef:")).count();
        long oneLine = read("k8s/70-autoscaling.yaml").lines()
                .filter(l -> l.matches("  scaleTargetRef: \\{ apiVersion: apps/v1, kind: Deployment, name: [a-z-]+ }")).count();
        assertThat(refs).isEqualTo(ofKind("HorizontalPodAutoscaler").size()).isEqualTo(oneLine);
    }
}
