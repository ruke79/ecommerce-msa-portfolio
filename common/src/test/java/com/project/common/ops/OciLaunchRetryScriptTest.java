package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 🐛 ops/26 — 생성 요청은 받아들여졌는데 VM 준비가 실패하면(2026-11-30 앱 노드, docs/107 §3-1) 재시도하지 않고 멈춘다.
 *
 * <p>예전에는 이것도 '예상치 못한 오류' 로 계속 두드렸다 — 나중에 성공하면 인스턴스가 둘이 되고, 실패마다 떨어진 부트 볼륨이 남는다.
 * 가짜 {@code oci} 를 PATH 앞에 두고 launch 가 몇 번 불리는지 센다.
 *
 * <p>[JA] 作成要求が受理されたのに VM の準備が失敗したら再試行せず止まる。偽の oci で launch の回数を数える。
 */
@DisplayName("ops/26 OCI 발사 재시도 — VM 준비 실패는 멈춘다")
class OciLaunchRetryScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean onPath(String cmd) {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(":")) {
            if (Files.isExecutable(Path.of(dir, cmd))) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("🔴 'Failed to wait until … RUNNING' 이면 launch 한 번으로 멈추고 인스턴스 id 를 알린다")
    void provisioningFailureStops() throws Exception {
        assumeTrue(onPath("bash") && onPath("jq"), "bash · jq 필요");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path count = tmp.resolve("launches");
        Path oci = bin.resolve("oci");
        Files.writeString(oci, """
                #!/usr/bin/env bash
                case "$*" in
                  *"availability-domain list"*) echo '{"data":[{"name":"AD-1"}]}' ;;
                  *"instance launch"*)
                    echo x >> "%s"
                    echo '{"data":{"id":"ocid1.instance.oc1.fake","lifecycle-state":"TERMINATED"}}'
                    echo "Action completed. Waiting until the resource has entered state: ('RUNNING',)" >&2
                    echo "Failed to wait until the resource entered the specified state. Outputting last known resource state" >&2
                    exit 2 ;;
                  *) echo '{"data":[]}' ;;
                esac
                """.formatted(count), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(oci, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path key = Files.writeString(tmp.resolve("id.pub"), "ssh-ed25519 AAAA test\n");

        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/26-oci-launch-retry.sh").toString())
                .redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("HOME", tmp.toString());
        pb.environment().put("OCI_TENANCY_OCID", "ocid1.tenancy.fake");
        pb.environment().put("OCI_COMPARTMENT_OCID", "ocid1.compartment.fake");
        pb.environment().put("OCI_SUBNET_OCID", "ocid1.subnet.fake");
        pb.environment().put("OCI_IMAGE_OCID", "ocid1.image.fake");
        pb.environment().put("OCI_SSH_PUBLIC_KEY", key.toString());
        pb.environment().put("OCI_RETRY_INTERVAL", "1");
        pb.environment().put("OCI_MAX_ATTEMPTS", "2");   // 되돌리면 두 번 두드리고 끝난다 / [JA] 戻すと二回叩いて終わる
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();

        assertThat(p.exitValue()).as(out).isNotZero();
        assertThat(Files.readAllLines(count)).as("launch 횟수\n" + out).hasSize(1);
        assertThat(out).contains("ocid1.instance.oc1.fake").contains("TERMINATED").contains("Boot Volumes");
    }

    private Process run(Path bin, String... args) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of("bash",
                repoRoot().resolve("ops/26-oci-launch-retry.sh").toString()));
        cmd.addAll(java.util.List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("HOME", tmp.toString());
        pb.environment().put("OCI_TENANCY_OCID", "ocid1.tenancy.fake");
        pb.environment().put("OCI_COMPARTMENT_OCID", "ocid1.compartment.fake");
        return pb.start();
    }

    private Path fakeOci(String attachments) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin2"));
        Path oci = bin.resolve("oci");
        Files.writeString(oci, """
                #!/usr/bin/env bash
                case "$*" in
                  *"availability-domain list"*) echo '{"data":[{"name":"AD-1"}]}' ;;
                  *"boot-volume list"*) cat <<'J'
                {"data":[
                 {"id":"ocid1.bootvolume.used","display-name":"ampere (Boot Volume)","lifecycle-state":"AVAILABLE","size-in-gbs":100,"time-created":"2026-07-31"},
                 {"id":"ocid1.bootvolume.orphan","display-name":"app-node (Boot Volume)","lifecycle-state":"AVAILABLE","size-in-gbs":50,"time-created":"2026-11-30"},
                 {"id":"ocid1.bootvolume.gone","display-name":"old","lifecycle-state":"TERMINATED","size-in-gbs":50,"time-created":"2026-01-01"}]}
                J
                  ;;
                  *"boot-volume-attachment list"*) %s ;;
                  *) echo '{"data":[]}' ;;
                esac
                """.formatted(attachments), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(oci, PosixFilePermissions.fromString("rwxr-xr-x"));
        return bin;
    }

    @Test
    @DisplayName("🔴 --list-orphan-volumes — 붙은 볼륨 · 지난 연결(DETACHED) · TERMINATED 를 가르고, 지우지 않는다")
    void listsOnlyOrphanBootVolumes() throws Exception {
        assumeTrue(onPath("bash") && onPath("jq"), "bash · jq 필요");
        // 'orphan' 은 예전 연결이 DETACHED 로만 남았다 — 연결 기록이 있다고 붙은 것이 아니다
        // [JA] orphan は過去の接続が DETACHED で残るだけ — 接続履歴があっても付いているわけではない
        Path bin = fakeOci("""
                echo '{"data":[{"boot-volume-id":"ocid1.bootvolume.used","lifecycle-state":"ATTACHED"},                {"boot-volume-id":"ocid1.bootvolume.orphan","lifecycle-state":"DETACHED"}]}'""");
        Process p = run(bin, "--list-orphan-volumes");
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(out).contains("ocid1.bootvolume.orphan").doesNotContain("ocid1.bootvolume.used")
                .doesNotContain("ocid1.bootvolume.gone").contains("合計 150GB").contains("切り離されたもの 1 個 50GB");
        assertThat(Files.readString(bin.resolve("oci"))).doesNotContain("delete");
    }

    @Test
    @DisplayName("🔴 --list-orphan-volumes — 연결 목록을 읽지 못하면 멈춘다(붙은 볼륨을 떨어진 것으로 보이게 하지 않는다)")
    void stopsWhenAttachmentsUnreadable() throws Exception {
        assumeTrue(onPath("bash") && onPath("jq"), "bash · jq 필요");
        Path bin = fakeOci("echo 'ServiceError 500' >&2; exit 1");
        Process p = run(bin, "--list-orphan-volumes");
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isNotZero();
        assertThat(out).doesNotContain("ocid1.bootvolume.used");
    }
}
