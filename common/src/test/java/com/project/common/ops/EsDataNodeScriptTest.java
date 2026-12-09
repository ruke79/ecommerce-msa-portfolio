package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/71 — ES 를 데이터 노드에(docs/112 §8 A안). 가짜 kubectl 로: 운영 보호 · 점검(남은 자리 · vm.max_map_count) · 비밀번호는 길이만 ·
 * 적용은 ES 넷 + 정책만(-l) · 백업 창 거절 · 역할은 저장소 파일 그대로. 실제 보안 켠 ES 에서 그 역할의 권한은 catalog
 * {@code EsSearchAppRoleIntegrationTest} · autocomplete {@code EsSuggestEngineSecuredTest}(컨테이너)가 본다.
 * [JA] ops/71 — ES をデータノードに。偽の kubectl で: 本番保護 · 点検 · パスワードは長さだけ · 適用は ES の分だけ · バックアップ窓の拒否。
 */
@DisplayName("ops/71 — ES 를 데이터 노드에(점검 · 비밀 · 적용)")
class EsDataNodeScriptTest {

    @TempDir Path tmp;

    private record Run(int code, String out) {
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static Path realKubectl() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(":")) {
            Path p = Path.of(dir, "kubectl");
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        return null;
    }

    @BeforeEach
    void fakeKubectl() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash")));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path real = realKubectl();
        // MODE 들: CLUSTER(lab · prod) · MMC(vm.max_map_count) · USED_MEM(데이터 노드에 잡힌 메모리 요청) · SECRETS(있음 1)
        // [JA] MODE たち: CLUSTER(lab · prod) · MMC(vm.max_map_count) · USED_MEM(データノードに確保されたメモリ要求) · SECRETS(あり 1)
        String fake = """
                #!/bin/bash
                echo "kubectl $*" >> "$FAKE/calls.log"
                case "$*" in
                  "kustomize "*) exec "$REAL_KUBECTL" "$@" ;;
                  "get nodes -o name") [ "${CLUSTER:-lab}" = lab ] && echo node/server-node || echo node/instance-oci ;;
                  "get nodes -l ecommerce.io/data=true -o jsonpath="*) echo data-1 ;;
                  "get nodes -l ecommerce.io/data=true -o name") echo node/data-1 ;;
                  *"jsonpath={.status.allocatable.cpu}"*) echo 2 ;;
                  *"jsonpath={.status.allocatable.memory}"*) echo 12000Mi ;;
                  "get pods -A --field-selector"*) echo "cpu=100m mem=${USED_MEM:-1024Mi}"; echo "cpu=50m mem=512Mi" ;;
                  *"jsonpath={.spec.template.spec.containers[0].resources.requests.cpu}"*) echo 200m ;;
                  *"jsonpath={.spec.template.spec.containers[0].resources.requests.memory}"*) echo 768Mi ;;
                  *"get deploy elasticsearch"*) [ "${PVC:-none}" = old ] && echo ok || exit 1 ;;
                  *"get pod -l app=elasticsearch -o jsonpath={.items[0].spec.nodeName}"*) echo instance-ampere ;;
                  *"get pvc es-data -o jsonpath={.spec.resources.requests.storage}"*) echo 5Gi ;;
                  *"get pvc es-data -o jsonpath={.spec.volumeName}"*) echo pvc-old ;;
                  *"get pv pvc-old"*) echo instance-ampere ;;
                  *"get pvc es-data"*) [ "${PVC:-none}" = old ] && exit 0 || exit 1 ;;
                  "run es-mmc-check"*) echo "${MMC:-262144}" ;;
                  *"get secret"*"jsonpath"*) exit 1 ;;
                  *"get secret"*) [ "${SECRETS:-0}" = 1 ] && exit 0 || exit 1 ;;
                  "get ns"*) exit 0 ;;
                  *"create secret generic"*)
                    for a in "$@"; do case "$a" in --from-file=*) f="${a#*=}"; f="${f#*=}"; cat "$f" >> "$FAKE/secret-values.log"; echo >> "$FAKE/secret-values.log" ;; esac; done
                    echo "kind: Secret" ;;
                  "apply -f -") cat > /dev/null ;;
                  "apply -l "*) for a in "$@"; do [ -f "$a" ] && cp "$a" "$FAKE/applied.yaml"; done ;;
                  *"rollout status"*) exit 0 ;;
                  *"jsonpath={.items[0].spec.nodeName}"*) echo data-1 ;;
                  *"exec -i"*) cat > "$FAKE/role.json" ;;
                  *"exec deploy/elasticsearch"*) echo analysis-kuromoji; echo analysis-nori ;;
                  *) exit 0 ;;
                esac
                """;
        Path k = bin.resolve("kubectl");
        Files.writeString(k, fake, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(k, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(tmp.resolve("calls.log"), "");
        if (real != null) {
            Files.writeString(tmp.resolve("real"), real.toString());
        }
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = "bash";
        cmd[1] = repoRoot().resolve("ops/71-es-data-node.sh").toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", tmp.toString());
        Path real = realKubectl();
        pb.environment().put("REAL_KUBECTL", real == null ? "/bin/false" : real.toString());
        pb.environment().put("BACKUP_WINDOW_NOW", "1200");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String file(String name) throws IOException {
        Path f = tmp.resolve(name);
        return Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : "";
    }

    @Test
    @DisplayName("🔴 운영 클러스터는 ALLOW_PROD=1 없이 아무것도 하지 않는다")
    void refusesProdWithoutAllow() throws Exception {
        for (String action : new String[] { "check", "secret", "apply" }) {
            Run r = run(Map.of("CLUSTER", "prod"), action);
            assertThat(r.code()).as(action + ": " + r.out()).isEqualTo(2);
            assertThat(r.out()).contains("ALLOW_PROD=1");
        }
        assertThat(file("calls.log")).doesNotContain("create secret", "apply -l");
    }

    @Test
    @DisplayName("🔴 점검 — 남은 메모리가 ES 요청(3Gi)보다 적거나 vm.max_map_count 가 262144 아래면 멈추고, 고치는 명령을 알린다")
    void checkFailsOnRoomOrMaxMapCount() throws Exception {
        Run good = run(Map.of());
        assertThat(good.code()).isEqualTo(2);   // 인자 없음 → 사용법
        // [JA] 引数なし → 使い方
        Run ok = run(Map.of(), "check");
        assertThat(ok.code()).as(ok.out()).isZero();
        assertThat(ok.out()).contains("✅ 点検合格", "10464Mi");

        Run lowMem = run(Map.of("USED_MEM", "9500Mi"), "check");
        assertThat(lowMem.code()).as(lowMem.out()).isEqualTo(2);
        assertThat(lowMem.out()).contains("メモリ", "Pending");

        Run lowMmc = run(Map.of("MMC", "65530"), "check");
        assertThat(lowMmc.code()).as(lowMmc.out()).isEqualTo(2);
        assertThat(lowMmc.out()).contains("vm.max_map_count 65530 < 262144", "sysctl.d/99-elasticsearch.conf");
    }

    @Test
    @DisplayName("🔴 비밀번호는 길이만 출력하고, elastic(관리자) 비밀번호는 ecommerce 네임스페이스에 두지 않는다")
    void secretPrintsOnlyLengths() throws Exception {
        Run r = run(Map.of(), "secret");
        assertThat(r.code()).as(r.out()).isZero();
        String[] values = file("secret-values.log").lines().filter(l -> !l.isBlank()).toArray(String[]::new);
        // es-credentials: elastic · app, es-client: username · app
        assertThat(values).hasSize(4);
        assertThat(values[0]).hasSize(40).matches("[A-Za-z0-9]+");
        assertThat(values[1]).hasSize(40).isNotEqualTo(values[0]);
        assertThat(values[2]).isEqualTo("search_app");
        assertThat(values[3]).as("앱 쪽은 앱 계정 비밀번호").isEqualTo(values[1]);
        for (String v : new String[] { values[0], values[1] }) {
            assertThat(r.out()).doesNotContain(v);
        }
        assertThat(r.out()).contains("長さ 40");
        assertThat(file("calls.log")).contains("-n ecommerce create secret generic es-client --from-file=username=")
                .doesNotContain("es-client --from-file=elastic-password");
    }

    @Test
    @DisplayName("🔴 적용 — 비밀이 없으면 멈춘다 · 백업 창에는 거절 · ES 넷과 정책만(-l) · 역할은 저장소 파일 그대로 · 렌더에 데이터 노드 · 보안")
    void applyOnlyElasticsearch() throws Exception {
        Run noSecret = run(Map.of(), "apply");
        assertThat(noSecret.code()).isEqualTo(2);
        assertThat(noSecret.out()).contains("先に secret");

        Map<String, String> window = new HashMap<>(Map.of("SECRETS", "1"));
        window.put("BACKUP_WINDOW_NOW", "0300");
        Run inWindow = run(window, "apply");
        assertThat(inWindow.code()).isEqualTo(2);
        assertThat(inWindow.out()).contains("バックアップ窓");

        assumeTrue(realKubectl() != null, "kubectl(kustomize) 이 없다");
        Run r = run(Map.of("SECRETS", "1"), "apply");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("calls.log")).contains("apply -l ecommerce.io/infra=elasticsearch -f");
        String applied = file("applied.yaml");
        assertThat(applied).contains("ecommerce.io/data: \"true\"", "-Xms2g -Xmx2g", "name: allow-search-clients-only",
                "es-credentials", "storage: 20Gi");
        assertThat(applied).containsPattern("name: xpack.security.enabled\\s+value: \"true\"");
        assertThat(file("role.json")).isEqualTo(Files.readString(repoRoot().resolve("k8s-overlays/es-data-node/search-app-role.json")));
        assertThat(r.out()).contains("アプリアカウント search_app", "SEARCH_ENGINE=es", "ops/03");
    }

    @Test
    @DisplayName("🔴 예전 PVC(5Gi · 다른 노드)가 있으면 점검이 알리고 apply 는 적용 전에 멈춘다 · 다른 노드의 ES 요청은 남은 자리에 더하지 않는다(2026-12-05 운영)")
    void oldPvcStopsBeforeApply() throws Exception {
        Run c = run(Map.of("PVC", "old"), "check");
        assertThat(c.code()).as(c.out()).isEqualTo(2);
        assertThat(c.out()).contains("PVC es-data がすでにある — サイズ 5Gi(望むもの 20Gi) · ノード instance-ampere", "remove")
                .contains("ノード instance-ampere · 要求 200m · 768Mi(データノードの分ではない")
                .contains("10464Mi").doesNotContain("11232Mi");

        Run a = run(Map.of("PVC", "old", "SECRETS", "1"), "apply");
        assertThat(a.code()).as(a.out()).isEqualTo(2);
        assertThat(a.out()).contains("適用前に止めた");
        assertThat(file("calls.log")).doesNotContain("apply -l");
    }
}
