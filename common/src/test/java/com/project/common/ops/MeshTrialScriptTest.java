package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * 서비스 메시 실습 비교(ops/73 · docs/113) — 운영에는 절대 얹지 않고, 판을 고정하고, 순서(정책 → 주입 → 재시작)를 지키고,
 * 클러스터 안 TCP 인프라 · 서버가 먼저 말하는 포트는 프록시를 건너뛰는가.
 *
 * <p>[JA] サービスメッシュの実習比較 — 本番には絶対に載せず、版を固定し、順番(ポリシー → 注入 → 再起動)を守り、
 *      クラスタ内の TCP インフラ · サーバーが先に話すポートはプロキシを通さないか。
 */
@DisplayName("ops/73 서비스 메시(Linkerd) 실습 비교")
class MeshTrialScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean bashAvailable() {
        return Files.isExecutable(Path.of("/bin/bash")) || Files.isExecutable(Path.of("/usr/bin/bash"));
    }

    /** 가짜 kubectl — 부른 것을 적고 모양에 맞게 답한다. ／ [JA] 偽 kubectl — 呼び出しを記録し、形に合わせて答える。 */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "kubectl $a" >> "$CALLS"
            case "$a" in
              *"get configmap ecommerce-config"*) printf '%s' "$PUBLIC_URL" ;;
              *"get configmap mesh-trial"*) [ "$HAS_MARKER" = 1 ] ;;
              *"get deploy -o jsonpath"*) printf 'gateway-server\\ncatalog-service\\n' ;;
              *"get pods -o jsonpath"*) printf '%b' "$PODS" ;;
              "top pods -n ecommerce"*) printf '%b' "$TOP_APP" ;;
              "top pods -n linkerd"*) printf '%b' "$TOP_CP" ;;
              "apply -f -"|"delete -f - --ignore-not-found") cat >/dev/null ;;
              *"create configmap"*) echo "kind: ConfigMap" ;;
              "apply -f "*|"delete -f "*|"annotate "*|*"rollout "*|*"delete configmap"*) : ;;
              *) echo "unexpected: $a" >&2; exit 1 ;;
            esac
            """;

    private static final String FAKE_LINKERD = """
            #!/usr/bin/env bash
            echo "linkerd $*" >> "$CALLS"
            case "$*" in
              "version --client --short") echo "$CLI_VERSION" ;;
              "install --crds"|install|uninstall) echo "kind: Thing" ;;
              *) : ;;
            esac
            """;

    private record Run(int code, String out, List<String> calls) {}

    private Run run(String action, Map<String, String> env) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        for (Map.Entry<String, String> f : Map.of("kubectl", FAKE_KUBECTL, "linkerd", FAKE_LINKERD).entrySet()) {
            Path p = bin.resolve(f.getKey());
            Files.writeString(p, f.getValue());
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        }
        Path calls = tmp.resolve("calls-" + System.nanoTime());
        Files.writeString(calls, "");
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "./ops/73-mesh-trial.sh " + action)
                .directory(repoRoot().toFile()).redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        Map<String, String> base = new HashMap<>(Map.of(
                "PATH", bin + ":" + System.getenv("PATH"),
                "CALLS", calls.toString(),
                "PUBLIC_URL", "https://shop.lab",
                "HAS_MARKER", "1",
                "CLI_VERSION", "edge-25.1.1",
                "LINKERD_VERSION", "edge-25.1.1",
                "PODS", "gateway-server-a gateway-server linkerd-proxy\\ncatalog-service-b catalog-service linkerd-proxy\\n",
                "TOP_APP", "",
                "TOP_CP", "",
                "OUT_DIR", tmp.resolve("out").toString()));
        base.putAll(env);
        e.putAll(base);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out, Files.readAllLines(calls));
    }

    private static int first(List<String> calls, String needle) {
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @DisplayName("🔴 운영 클러스터(APP_PUBLIC_URL 이 운영 주소)면 설치 · 주입 · 삭제 모두 거절 — linkerd · apply 를 부르지 않는다")
    void refusesProduction() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        for (String action : List.of("install", "inject", "uninject", "uninstall")) {
            Run r = run(action, Map.of("PUBLIC_URL", "https://www.ysyproject.com"));
            assertThat(r.code()).as(action + "\n" + r.out()).isNotZero();
            assertThat(r.out()).contains("本番クラスタだ");
            assertThat(r.calls()).as(action).noneMatch(l -> l.startsWith("linkerd ") || l.contains(" apply ")
                    || l.contains("annotate") || l.contains("rollout"));
        }
        Run empty = run("install", Map.of("PUBLIC_URL", ""));
        assertThat(empty.code()).isNotZero();
        assertThat(empty.out()).contains("APP_PUBLIC_URL 이 비어 있다");
    }

    @Test
    @DisplayName("🔴 판 고정 — LINKERD_VERSION 이 비었거나 CLI 판과 다르면 설치하지 않는다")
    void pinsTheVersion() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run unset = run("install", Map.of("LINKERD_VERSION", ""));
        assertThat(unset.code()).isNotZero();
        assertThat(unset.out()).contains("LINKERD_VERSION 이 비었다");
        Run other = run("install", Map.of("CLI_VERSION", "edge-25.2.9"));
        assertThat(other.code()).isNotZero();
        assertThat(other.out()).contains("≠ LINKERD_VERSION");
        assertThat(other.calls()).noneMatch(l -> l.startsWith("linkerd install"));

        Run good = run("install", Map.of());
        assertThat(good.code()).as(good.out()).isZero();
        // CRD → 본체 → 점검 → 표시 ／ [JA] CRD → 本体 → 点検 → 印
        int crds = good.calls().indexOf("linkerd install --crds");
        int body = good.calls().indexOf("linkerd install");
        int check = good.calls().indexOf("linkerd check");
        int marker = first(good.calls(), "create configmap mesh-trial");
        assertThat(List.of(crds, body, check, marker)).as(String.join("\n", good.calls())).doesNotContain(-1).isSorted();
        assertThat(good.calls()).anyMatch(l -> l.contains("create configmap mesh-trial") && l.contains("version=edge-25.1.1"));
    }

    @Test
    @DisplayName("🔴 inject — 실습 정책 → 네임스페이스 주입(건너뛸 포트) → 재시작 순서 · 인프라와 메일 포트는 프록시를 건너뛴다")
    void injectKeepsOrderAndSkipsInfraPorts() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("inject", Map.of());
        assertThat(r.code()).as(r.out()).isZero();
        List<String> c = r.calls();
        int policy = first(c, "apply -f " + repoRoot().resolve("ops/mesh/linkerd-lab-policy.yaml"));
        int annotate = first(c, "annotate namespace ecommerce --overwrite linkerd.io/inject=enabled");
        int restart = first(c, "rollout restart deploy/gateway-server");
        int status = first(c, "rollout status deploy/catalog-service");
        assertThat(List.of(policy, annotate, restart, status)).as(String.join("\n", c)).doesNotContain(-1).isSorted();
        String skip = c.get(annotate);
        for (String port : List.of("5432", "6379", "9092", "27017", "9200", "25", "465", "587", "4318")) {
            assertThat(skip).as(port).matches(".*skip-outbound-ports=([0-9,]*,)?" + port + "(,[0-9,]*)?$");
        }
        assertThat(r.out()).contains("프록시 붙은 파드 2 / 2");
    }

    @Test
    @DisplayName("inject 는 install 표시가 없으면 거절 · uninstall 은 프록시가 남았으면 거절")
    void guardsTheSequence() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run noMarker = run("inject", Map.of("HAS_MARKER", "0"));
        assertThat(noMarker.code()).isNotZero();
        assertThat(noMarker.out()).contains("install 먼저");
        assertThat(noMarker.calls()).noneMatch(l -> l.contains("annotate"));

        Run proxied = run("uninstall", Map.of());
        assertThat(proxied.code()).isNotZero();
        assertThat(proxied.out()).contains("uninject 먼저");
        assertThat(proxied.calls()).noneMatch(l -> l.startsWith("linkerd uninstall"));

        Run clean = run("uninstall", Map.of("PODS", "gateway-server-a gateway-server\\n"));
        assertThat(clean.code()).as(clean.out()).isZero();
        assertThat(clean.calls()).anyMatch(l -> l.startsWith("linkerd uninstall"))
                .anyMatch(l -> l.contains("delete configmap mesh-trial"));
    }

    @Test
    @DisplayName("snapshot — 앱 · 프록시 · 제어면 CPU(m) · 메모리(Mi) 합(단위 m · 코어 · Mi · Gi)")
    void snapshotSumsAppProxyAndControlPlane() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run("snapshot p2-browse", Map.of(
                "TOP_APP", "gw-a gateway-server 120m 300Mi\\ngw-a linkerd-proxy 4m 12Mi\\ncat-b catalog-service 1 1Gi\\ncat-b linkerd-proxy 6m 14Mi\\n",
                "TOP_CP", "dest-x destination 3m 40Mi\\nid-y identity 2m 20Mi\\n"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readAllLines(tmp.resolve("out/p2-browse.tsv")))
                .containsExactly("kind\tcpu_m\tmem_mi", "app\t1120\t1324", "proxy\t10\t26", "control-plane\t5\t60");
        Run bad = run("'snapshot ../x'", Map.of());
        assertThat(bad.code()).isNotZero();
    }

    @Test
    @DisplayName("실습 정책 파일 — 같은 네임스페이스에서 4143 들어오기 · linkerd 제어면으로 나가기, kustomization 에는 없다(운영에 안 들어간다)")
    @SuppressWarnings("unchecked")
    void labPolicyIsAdditiveAndOutsideKustomization() throws Exception {
        String yaml = Files.readString(repoRoot().resolve("ops/mesh/linkerd-lab-policy.yaml"));
        int ingress4143 = 0;
        int egressLinkerd = 0;
        for (Object d : new Yaml().loadAll(yaml)) {
            Map<String, Object> m = (Map<String, Object>) d;
            assertThat(m.get("kind")).isEqualTo("NetworkPolicy");
            Map<String, Object> meta = (Map<String, Object>) m.get("metadata");
            assertThat(meta.get("namespace")).isEqualTo("ecommerce");
            String spec = m.get("spec").toString();
            if (spec.contains("Ingress") && spec.contains("port=4143")) {
                ingress4143++;
            }
            if (spec.contains("Egress") && spec.contains("linkerd") && spec.contains("port=8080")) {
                egressLinkerd++;
            }
        }
        assertThat(ingress4143).isEqualTo(1);
        assertThat(egressLinkerd).isEqualTo(1);
        try (var files = Files.walk(repoRoot().resolve("k8s"))) {
            assertThat(files.filter(p -> p.getFileName().toString().equals("kustomization.yaml")))
                    .allSatisfy(p -> assertThat(Files.readString(p)).doesNotContain("ops/mesh").doesNotContain("linkerd"));
        }
    }
}
