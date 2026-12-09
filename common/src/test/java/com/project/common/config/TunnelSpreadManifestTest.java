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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 터널(cloudflared) 두 번째 파드가 Ampere 밖 — 데이터 노드 — 에 갈 수 있는가 (docs/91 §7, 2026-12-08).
 *
 * <p>운영 터널은 하나(Ampere)였다. 베이스는 레플리카 2 · 노드마다 따로였지만 운영 오버레이가 1 로 줄였고, 다른 노드는 모두 테인트가 있어
 * 두 번째가 갈 자리가 없었다. 어긋나도 kustomize build 는 성공한다 — 두 파드가 Ampere 에 함께 뜨거나(테인트 키가 틀리면) 하나만 남고,
 * Ampere 가 꺼질 때에야 드러난다.
 *
 * <p>[JA] トンネルの二つ目の Pod が Ampere の外 — データノード — に行けるか。ずれても kustomize build は成功し、Ampere が落ちて初めて分かる。
 */
@DisplayName("터널 두 번째 파드 — 데이터 노드 테인트만 허용 · 운영 오버레이 2 · 노드마다 따로")
class TunnelSpreadManifestTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String relative) throws IOException {
        return Files.readString(repoRoot().resolve(relative), StandardCharsets.UTF_8);
    }

    /** ops/45 의 테인트 키 — 컴포넌트와 같은 글자여야 한다. */
    private static String taintKey(String var) throws IOException {
        Matcher m = Pattern.compile("(?m)^" + var + "=\"([^\"]+)\"").matcher(read("ops/45-multinode.sh"));
        assertThat(m.find()).as("ops/45 의 " + var).isTrue();
        return m.group(1);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> patchOps() throws IOException {
        Map<String, Object> component = new Yaml().load(read("k8s-overlays/tunnel-spread/kustomization.yaml"));
        assertThat(component.get("kind")).isEqualTo("Component");
        List<Map<String, Object>> ops = new ArrayList<>();
        for (Map<String, Object> p : (List<Map<String, Object>>) component.get("patches")) {
            Map<String, Object> target = (Map<String, Object>) p.get("target");
            assertThat(target.get("name")).as("이 컴포넌트는 cloudflared 만 고친다").isEqualTo("cloudflared");
            ops.addAll(new Yaml().load((String) p.get("patch")));
        }
        return ops;
    }

    @Test
    @DisplayName("🔴 데이터 노드 테인트(ops/45 와 같은 키)를 허용한다 — DB · 집 노드 테인트는 허용하지 않는다")
    @SuppressWarnings("unchecked")
    void toleratesOnlyTheDataNode() throws IOException {
        String data = taintKey("DATA_TAINT");
        List<String> tolerated = new ArrayList<>();
        for (Map<String, Object> op : patchOps()) {
            if ("/spec/template/spec/tolerations".equals(op.get("path"))) {
                for (Map<String, Object> t : (List<Map<String, Object>>) op.get("value")) {
                    tolerated.add((String) t.get("key"));
                    assertThat(t.get("effect")).isEqualTo("NoSchedule");
                }
            }
        }
        assertThat(tolerated).containsExactly(data)
                .doesNotContain(taintKey("DB_TAINT"), taintKey("REMOTE_TAINT"));
    }

    @Test
    @DisplayName("데이터 노드를 선호한다(같은 키의 nodeAffinity)")
    void prefersTheDataNode() throws IOException {
        String data = taintKey("DATA_TAINT");
        assertThat(patchOps()).anySatisfy(op -> {
            assertThat(op.get("path")).isEqualTo("/spec/template/spec/affinity/nodeAffinity");
            assertThat(op.toString()).contains("key=" + data).contains("preferredDuringSchedulingIgnoredDuringExecution");
        });
    }

    @Test
    @DisplayName("🔴 운영 오버레이가 이 컴포넌트를 쓰고 cloudflared 를 2 로 둔다")
    void productionOverlayRunsTwo() throws IOException {
        String local = read("k8s-overlays/local/kustomization.yaml");
        assertThat(local).containsPattern("(?m)^  - \\.\\./tunnel-spread\\s*$");
        Matcher m = Pattern.compile("(?m)^  - \\{ name: cloudflared, count: (\\d+) }").matcher(local);
        assertThat(m.find()).isTrue();
        assertThat(Integer.parseInt(m.group(1))).as("cloudflared 레플리카").isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("베이스는 노드마다 따로(호스트 안티어피니티) · 배포 중에도 최소 하나(maxUnavailable 0)")
    void baseSpreadsAndKeepsOneDuringRollout() throws IOException {
        String base = read("k8s-overlays/prod/cloudflared.yaml");
        String deployment = base.substring(base.indexOf("kind: Deployment"));
        assertThat(deployment).contains("podAntiAffinity").contains("topologyKey: kubernetes.io/hostname")
                .containsPattern("maxUnavailable: 0\\b")
                .as("베이스에 tolerations 가 생기면 컴포넌트의 add 가 덮어쓴다 — 컴포넌트로 옮긴다").doesNotContain("tolerations:");
    }
}
