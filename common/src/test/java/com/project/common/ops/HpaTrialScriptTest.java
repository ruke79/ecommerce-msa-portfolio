package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * HPA 실험(ops/68) — 앱 노드를 켠 동안만 전 서비스 HPA, 끌 때는 사이트를 끊지 않는 순서. 그리고 그동안의 ops/28 배포가 HPA 와
 * 다투지 않는가(docs/107).
 *
 * <p>순서가 틀리면 조용히 끊긴다: HPA 를 지우기 전에 줄이면 HPA 가 되올리고, cordon 전에 재배치하면 파드가 다시 앱 노드로 가고,
 * drain 전에 PDB 를 지우면 2개짜리가 한꺼번에 축출된다. ops/28 이 local 의 replicas(1)를 그대로 적으면 배포마다 늘어난 파드가
 * 지워졌다 다시 뜬다.
 *
 * <p>[JA] HPA 実験 — アプリノードを点けている間だけ全サービス HPA、消す時はサイトを切らない順番。その間の ops/28 が HPA と
 *      争わないか。順番を間違えると静かに切れる。
 */
@DisplayName("ops/68 HPA 실험 · 그동안의 ops/28")
class HpaTrialScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean bashAvailable() {
        return Files.isExecutable(Path.of("/bin/bash")) || Files.isExecutable(Path.of("/usr/bin/bash"));
    }

    /** 렌더한 local 오버레이의 모양(kubectl kustomize 출력 꼴). ／ [JA] レンダーした local overlay の形。 */
    private static final String RENDERED = """
            apiVersion: v1
            kind: Service
            metadata:
              name: gateway-server
            spec:
              ports:
              - port: 8000
            ---
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              labels:
                app: gateway-server
              name: gateway-server
              namespace: ecommerce
            spec:
              replicas: 1
              template:
                spec:
                  containers:
                  - name: gateway-server
            ---
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              name: frontend
            spec:
              replicas: 2
            ---
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              name: catalog-service
            spec:
              template: {}
            """;

    /** 가짜 kubectl — 부른 것을 적고, 모양에 맞게 답한다. ／ [JA] 偽 kubectl — 呼び出しを記録し、形に合わせて答える。 */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "$a" >> "$CALLS"
            case "$a" in
              *"get configmap hpa-trial -o jsonpath"*) echo "2026-11-29T00:00:00Z" ;;
              *"get configmap hpa-trial"*) [ "$MARKER" = 1 ] ;;
              *"create configmap hpa-trial"*) echo "kind: ConfigMap" ;;
              "apply -f -") cat >/dev/null ;;
              kustomize*) printf '%s\\n' "$RENDERED" ;;
              *"get nodes -l ecommerce.io/role=app"*) printf '%b' "$APP_NODES" ;;
              *"get nodes -o jsonpath"*) printf 'ampere\\napp-1\\n' ;;
              *"get node "*"Ready"*) echo True ;;
              *"get node "*"unschedulable"*) [ "$CORDONED" = 1 ] && echo true || true ;;
              *"get node "*"taints"*) [ -n "${TAINT:-}" ] && printf '%s=NoSchedule\\n' "$TAINT" || true ;;
              *"get node ampere -o jsonpath={.status.allocatable.cpu}"*) echo 4 ;;
              *"get node app-1 -o jsonpath={.status.allocatable.cpu}"*) echo 4 ;;
              "top node "*) [ "$TOP_OK" = 1 ] && echo "app-1 120m 3% 2Gi 9%" || echo "app-1 <unknown> <unknown>" ;;
              *"get pods -A --field-selector spec.nodeName=ampere"*"requests.cpu"*) echo "250m 250m 1 100m" ;;
              *"get pods -A --field-selector spec.nodeName=app-1"*"requests.cpu"*) echo "" ;;
              *"get pods -A --field-selector spec.nodeName=app-1"*"ownerReferences"*) printf 'ecommerce ReplicaSet eureka-server-5d4f7 \\necommerce ReplicaSet cart-service-7c9 2026-11-30T17:20:00Z\\npostgres ReplicaSet postgres-6b9 \\nkube-system DaemonSet svclb-x \\n' ;;
              *"get hpa -o jsonpath"*) printf 'Deployment gateway-server\\nDeployment frontend\\n' ;;
              *"get deploy gateway-server -o jsonpath={.spec.replicas}"*) echo 3 ;;
              *"get deploy frontend -o jsonpath={.spec.replicas}"*) echo 2 ;;
              *"get deploy "*"-o jsonpath={.spec.replicas}"*) echo 2 ;;
              *"-o jsonpath={.spec.strategy.type}"*) case "$a" in *postgres*) echo Recreate ;; *) echo RollingUpdate ;; esac ;;
              *"get deploy "*"readyReplicas"*) echo 2 ;;
              *"get deploy "*"requests.cpu"*) echo "250m " ;;
              *"get pods --field-selector spec.nodeName=app-1 -o name"*) printf 'pod/gateway-server-abc-1\\n' ;;
              *"status.phase=Pending -o name"*) : ;;
              *"get pods"*|*"get hpa"*) : ;;
              cordon*|uncordon*|drain*|*" annotate "*|*" scale "*|*"rollout "*|*"delete "*|"apply -f "*) : ;;
              *) echo "unexpected: $a" >&2; exit 1 ;;
            esac
            """;

    private record Run(String out, List<String> calls) {}

    private Run run(String body, Map<String, String> env) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, FAKE_KUBECTL);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwx------"));
        Path calls = tmp.resolve("calls-" + System.nanoTime());
        Files.writeString(calls, "");
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", body).directory(repoRoot().toFile()).redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        e.put("PATH", bin + ":" + System.getenv("PATH"));
        e.put("CALLS", calls.toString());
        e.put("RENDERED", RENDERED);
        e.put("MARKER", "1");
        e.put("APP_NODES", "app-1\\n");
        e.put("TOP_OK", "1");
        e.put("CORDONED", "0");
        e.put("YES", "1");
        e.put("LOCK_FILE", tmp.resolve("lock").toString());
        e.put("UP_TIMEOUT", "5");
        e.putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(out, Files.readAllLines(calls));
    }

    private static int first(List<String> calls, String needle) {
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- ops/68 의 읽기 함수
    // [JA] ---- ops/68 の読み取り関数

    @Test
    @DisplayName("manifest_hpas 가 k8s/70 의 HPA 를 YAML 그대로 읽는다(이름 · 최소 · 최대)")
    @SuppressWarnings("unchecked")
    void manifestHpasMatchesYaml() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        List<String> expected = new ArrayList<>();
        for (Object d : new Yaml().loadAll(Files.readString(repoRoot().resolve("k8s/70-autoscaling.yaml")))) {
            if (d instanceof Map<?, ?> m && "HorizontalPodAutoscaler".equals(m.get("kind"))) {
                Map<String, Object> spec = (Map<String, Object>) m.get("spec");
                Map<String, Object> ref = (Map<String, Object>) spec.get("scaleTargetRef");
                expected.add(ref.get("name") + " " + spec.get("minReplicas") + " " + spec.get("maxReplicas"));
            }
        }
        Run r = run("MANIFEST=k8s/70-autoscaling.yaml; eval \"$(sed -n '/^manifest_hpas() {/,/^}/p' ops/68-hpa-trial.sh)\"; manifest_hpas",
                Map.of());
        assertThat(r.out().lines().toList()).isEqualTo(expected).hasSizeGreaterThan(5);
    }

    @Test
    @DisplayName("overlay_replicas — Deployment 만, replicas 가 없으면 1")
    void overlayReplicasParsesRenderedOverlay() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("eval \"$(sed -n '/^overlay_replicas() {/,/^}/p' ops/68-hpa-trial.sh)\"; printf '%s\\n' \"$RENDERED\" | overlay_replicas",
                Map.of());
        assertThat(r.out().lines().toList()).containsExactly("gateway-server 1", "frontend 2", "catalog-service 1");
    }

    @Test
    @DisplayName("cpu_m — 250m · 1 · 0.5 · 빈 값")
    void cpuToMillicores() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("eval \"$(sed -n '/^cpu_m() {/,/^}/p' ops/68-hpa-trial.sh)\"; cpu_m 250m; cpu_m 1; cpu_m 0.5; cpu_m ''", Map.of());
        assertThat(r.out().lines().toList()).containsExactly("250", "1000", "500", "0");
    }

    // ---------------------------------------------------------------- ops/68 up · down

    @Test
    @DisplayName("🔴 down — cordon → HPA 삭제 → 앱 노드 파드 표시 → 줄이기 → 재배치 → drain → PDB · 표시 삭제 순서")
    void downKeepsTheSafeOrder() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("./ops/68-hpa-trial.sh down", Map.of());
        assertThat(r.out()).as(r.out()).doesNotContain("unexpected:").doesNotContain("ERROR");
        List<String> c = r.calls();
        int cordon = first(c, "cordon app-1");
        int delHpa = first(c, "delete hpa gateway-server");
        int annotate = first(c, "annotate pod/gateway-server-abc-1 controller.kubernetes.io/pod-deletion-cost=-1000");
        int scale = first(c, "scale deploy gateway-server --replicas=1");
        int restart = first(c, "rollout restart deploy/eureka-server");
        int drain = first(c, "drain app-1");
        int delPdb = first(c, "delete -f");
        int delMarker = first(c, "delete configmap hpa-trial");
        assertThat(List.of(cordon, delHpa, annotate, scale, restart, drain, delPdb, delMarker)).as(String.join("\n", c))
                .doesNotContain(-1).isSorted();
        // 오버레이 값으로: frontend 는 2 → 2(줄이지 않음), 오버레이에 replicas 가 없는 catalog 는 1
        // [JA] オーバーレイの値へ: frontend は 2 → 2(減らさない)、オーバーレイに replicas のない catalog は 1
        assertThat(c).noneMatch(l -> l.contains("scale deploy frontend"));
        assertThat(c).anyMatch(l -> l.contains("scale deploy catalog-service --replicas=1"));
        // Recreate(postgres)는 재시작하지 않는다 — 재시작이 곧 끊김
        // [JA] Recreate(postgres)は再起動しない — 再起動すなわち切断
        assertThat(c).noneMatch(l -> l.contains("rollout restart deploy/postgres"));
        // 🐛 2026-11-30: ③ 이 막 지운(Terminating — deletionTimestamp) 앱 노드 파드는 ④ 의 재시작 대상이 아니다
        // [JA] 🐛 2026-11-30: ③ が消したばかりの(Terminating — deletionTimestamp)アプリノードの Pod は ④ の再起動対象ではない
        assertThat(c).as("지워지는 중인 cart 파드로 Ampere 의 cart 를 재시작하지 않는다")
                .noneMatch(l -> l.contains("rollout restart deploy/cart-service"));
        assertThat(r.out()).contains("Stop");
    }

    @Test
    @DisplayName("down — 실험 표시가 없으면 멈춘다(prod 오버레이의 HPA 를 지우지 않게) · FORCE=1 이면 진행")
    void downRefusesWithoutMarker() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("./ops/68-hpa-trial.sh down; echo rc=$?", Map.of("MARKER", "0"));
        assertThat(r.out()).contains("실험 표시").contains("rc=1");
        assertThat(r.calls()).noneMatch(l -> l.startsWith("cordon") || l.contains("delete hpa"));

        Run forced = run("./ops/68-hpa-trial.sh down; echo rc=$?", Map.of("MARKER", "0", "FORCE", "1"));
        assertThat(forced.out()).as(forced.out()).contains("rc=0");
        assertThat(forced.calls()).anyMatch(l -> l.contains("delete hpa gateway-server"));
    }

    @Test
    @DisplayName("🔴 up — uncordon → 점검 → 표시 → k8s/70 적용 순서, 표시가 HPA 보다 먼저(그 사이 배포가 replicas 를 1 로 되돌리지 않게)")
    void upMarksBeforeApplying() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("./ops/68-hpa-trial.sh up; echo rc=$?", Map.of("CORDONED", "1"));
        assertThat(r.out()).as(r.out()).contains("rc=0").doesNotContain("unexpected:");
        List<String> c = r.calls();
        int uncordon = first(c, "uncordon app-1");
        int top = first(c, "top node app-1");
        int marker = first(c, "create configmap hpa-trial");
        int apply = first(c, "/k8s/70-autoscaling.yaml");
        assertThat(List.of(uncordon, top, marker, apply)).as(String.join("\n", c)).doesNotContain(-1).isSorted();
        assertThat(c.get(apply)).startsWith("apply -f ");
        assertThat(r.out()).contains("최소 개수까지 더 필요");
    }

    @Test
    @DisplayName("up — 앱 노드의 지표가 없으면(집 노드처럼 10250 이 안 닿음) HPA 를 켜지 않는다 · 테인트가 있어도")
    void upRefusesWithoutMetricsOrWithTaint() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run noTop = run("./ops/68-hpa-trial.sh up; echo rc=$?", Map.of("TOP_OK", "0"));
        assertThat(noTop.out()).contains("지표가 없다").contains("rc=1");
        assertThat(noTop.calls()).noneMatch(l -> l.contains("create configmap") || l.startsWith("apply -f "));

        Run tainted = run("./ops/68-hpa-trial.sh up; echo rc=$?", Map.of("TAINT", "ecommerce.io/data"));
        assertThat(tainted.out()).contains("테인트").contains("rc=1");
        assertThat(tainted.calls()).noneMatch(l -> l.startsWith("apply -f "));

        Run none = run("./ops/68-hpa-trial.sh check; echo rc=$?", Map.of("APP_NODES", ""));
        assertThat(none.out()).contains("앱 노드가 없다").contains("rc=1");
    }

    // ---------------------------------------------------------------- ops/28 이 실험 중 HPA 와 다투지 않는가
    // [JA] ---- ops/28 が実験中に HPA と取り合わないか

    private Run pins(Map<String, String> env) throws Exception {
        String body = "set -uo pipefail; NS=ecommerce; ENVIRONMENT=${ENVIRONMENT:-local}; "
                + "eval \"$(sed -n '/^hpa_trial_on() {/p; /^hpa_replica_pins() {/,/^}/p' ops/28-deploy.sh)\"; "
                + "hpa_replica_pins; echo \"done rc=$?\"";
        return run(body, env);
    }

    @Test
    @DisplayName("🔴 ops/28 — 실험 표시가 있으면 HPA 대상의 replicas 를 지금 값으로 고정한다(local 의 1 로 되돌리지 않게)")
    void deployPinsReplicasDuringTrial() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = pins(Map.of());
        assertThat(r.out()).as(r.out()).contains("gateway-server 3").contains("frontend 2").contains("done rc=0");
    }

    @Test
    @DisplayName("ops/28 — 표시가 없으면 · prod 면 고정하지 않는다 · APPLY_HPA=1 이면 표시 없이도 고정")
    void deployPinsOnlyWhenTrialOrForced() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        assertThat(pins(Map.of("MARKER", "0")).out()).doesNotContain("gateway-server").contains("done rc=0");
        assertThat(pins(Map.of("ENVIRONMENT", "prod")).out()).doesNotContain("gateway-server").contains("done rc=0");
        assertThat(pins(Map.of("MARKER", "0", "APPLY_HPA", "1")).out()).contains("gateway-server 3");
        assertThat(pins(Map.of("APPLY_HPA", "0")).out()).doesNotContain("gateway-server");
    }

    @Test
    @DisplayName("ops/28 write_overlay — 고정 값이 생성 오버레이의 replicas 로 들어간다")
    void writeOverlayCarriesPins() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Path dir = tmp.resolve("deploy/local");
        String body = "set -uo pipefail; NS=ecommerce; ENVIRONMENT=local; OVERLAY=k8s-overlays/local; RUNNING_TAGS=''; "
                + "IMAGE_NAMES='ghcr.io/o/ecommerce-msa/gateway-server'; "
                + "eval \"$(sed -n '/^info() {/p' ops/28-deploy.sh)\"; "
                + "eval \"$(sed -n '/^write_overlay() {/,/^}/p; /^hpa_trial_on() {/p; /^hpa_replica_pins() {/,/^}/p' ops/28-deploy.sh)\"; "
                + "write_overlay '" + dir + "' abc123 && cat '" + dir + "/kustomization.yaml'";
        Run r = run(body, Map.of());
        assertThat(r.out()).as(r.out())
                .contains("replicas:\n  - name: gateway-server\n    count: 3\n  - name: frontend\n    count: 2")
                .contains("newTag: \"abc123\"");
        Run off = run(body, Map.of("MARKER", "0"));
        assertThat(off.out()).as(off.out()).doesNotContain("replicas:");
    }
}
