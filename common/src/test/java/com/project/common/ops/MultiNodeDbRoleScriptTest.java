package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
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
 * ops/45 의 주 DB 노드(docs/114 B) — 붙는 순간 전용 테인트, 블록 볼륨은 빈 디스크만 지운다.
 *
 * <p>2026-12-07 데이터 노드에 다른 노드의 부트 볼륨을 잠깐 붙였다(같은 라벨 cloudimg-rootfs) — 장치 이름을 잘못 주면 그런
 * 디스크가 지워질 수 있어 db-disk 는 파티션 · 파일 시스템 · 마운트가 하나라도 있으면 거절한다.
 * [JA] 主 DB ノード — 参加と同時に専用テイント、ブロックボリュームは空ディスクだけを初期化する。
 */
@DisplayName("ops/45 --role db · db-disk — 주 DB 노드")
class MultiNodeDbRoleScriptTest {

    @TempDir
    Path tmp;

    record Run(int code, String out) { }

    @BeforeEach
    void posix() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 아니다");
    }

    private Path exe(String name, String body) throws Exception {
        Path f = tmp.resolve(name);
        Files.writeString(f, "#!/bin/sh\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
        return f;
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        String[] cmd = new String[args.length + 2];
        cmd[0] = "bash";
        cmd[1] = root.resolve("ops/45-multinode.sh").toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** lsblk 흉내 — 한 디스크의 TYPE · 자식 수 · FSTYPE · MOUNTPOINT · SIZE. */
    private Path fakeLsblk(String type, int names, String fstype, String mount, long size) throws Exception {
        String body = """
                case "$*" in
                  *FSTYPE*) echo "%3$s" ;;
                  *TYPE*) echo "%1$s" ;;
                  *-dbno*SIZE*) echo %2$d ;;
                  *MOUNTPOINT*) echo "%4$s" ;;
                  *NAME*) i=0; while [ $i -lt %5$d ]; do echo sdb; i=$((i+1)); done ;;
                esac
                """.formatted(type, size, fstype, mount, names);
        return exe("lsblk", body);
    }

    private Map<String, String> diskEnv(Path lsblk) throws Exception {
        Path log = tmp.resolve("sudo.log");
        Path sudo = exe("fakesudo", """
                echo "$*" >> "%s"
                case "$1" in
                  blkid) echo 1111-2222 ;;
                  findmnt) echo /dev/sdb ;;
                  tee) cat >> "$3" ;;
                esac
                """.formatted(log));
        Path fstab = tmp.resolve("fstab");
        if (!Files.exists(fstab)) {
            Files.writeString(fstab, "LABEL=cloudimg-rootfs / ext4 defaults 0 1\n");
        }
        return Map.of("LSBLK", lsblk.toString(), "SUDO", sudo.toString(),
                "DB_DISK_TARGET", tmp.resolve("storage").toString(), "FSTAB", fstab.toString());
    }

    private String sudoLog() throws Exception {
        Path log = tmp.resolve("sudo.log");
        return Files.exists(log) ? Files.readString(log) : "";
    }

    private static final long GIB_100 = 100L * 1024 * 1024 * 1024;

    @Test
    @DisplayName("🔴 join-file --role db — 붙는 순간 ecommerce.io/db 테인트 · 라벨, 데이터 노드 라벨은 없다")
    void joinFileTaintsAtJoin() throws Exception {
        Path token = tmp.resolve("node-token");
        Files.writeString(token, "K10secret-token\n");
        exe("sudo", "exec \"$@\"\n");   // PATH 앞자리 — 토큰 읽기는 `sudo cat`(가드 MultiNodeManifestTest 가 그 글자를 본다)
        Path out = tmp.resolve("join-db.sh");
        Run r = run(Map.of("TOKEN_FILE", token.toString()),
                "join-file", "--server-url", "https://10.0.0.9:6443", "--node-ip", "10.0.0.4", "--role", "db", "--out", out.toString());
        assertThat(r.code()).as(r.out()).isZero();
        String script = Files.readString(out);
        assertThat(script).contains("--node-label ecommerce.io/role=db", "--node-label ecommerce.io/db=true",
                "--node-taint ecommerce.io/db=true:NoSchedule").doesNotContain("ecommerce.io/data");
        assertThat(r.out()).doesNotContain("K10secret-token").contains("db-disk");
    }

    @Test
    @DisplayName("db-disk — --yes 없으면 계획만(지우지 않는다)")
    void planOnlyWithoutYes() throws Exception {
        Run r = run(diskEnv(fakeLsblk("disk", 1, "", "", GIB_100)), "db-disk", "/dev/sdb");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("계획", "100GiB", "--yes");
        assertThat(sudoLog()).isEmpty();
    }

    @Test
    @DisplayName("db-disk --yes — mkfs · fstab(UUID · nofail) · 마운트 확인")
    void formatsAndMounts() throws Exception {
        Map<String, String> env = diskEnv(fakeLsblk("disk", 1, "", "", GIB_100));
        Run r = run(env, "db-disk", "/dev/sdb", "--yes");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(sudoLog()).contains("mkfs.ext4 -q -L ecommerce-db -m 1 /dev/sdb", "mount " + env.get("DB_DISK_TARGET"));
        assertThat(Files.readString(Path.of(env.get("FSTAB"))))
                .contains("UUID=1111-2222 " + env.get("DB_DISK_TARGET") + " ext4 defaults,noatime,nofail 0 2");
    }

    @Test
    @DisplayName("🔴 db-disk — 파티션 · 파일 시스템 · 마운트 · 파티션 이름 · 작은 디스크는 거절하고 아무것도 지우지 않는다")
    void refusesNonBlankDisks() throws Exception {
        // 다른 노드의 부트 볼륨 모양(파티션 셋) — 2026-12-07 실제로 데이터 노드에 붙어 있었다
        Run parts = run(diskEnv(fakeLsblk("disk", 4, "", "", GIB_100)), "db-disk", "/dev/sdb", "--yes");
        assertThat(parts.code()).isNotZero();
        assertThat(parts.out()).contains("파티션이 있습니다");

        Run fs = run(diskEnv(fakeLsblk("disk", 1, "ext4", "", GIB_100)), "db-disk", "/dev/sdb", "--yes");
        assertThat(fs.code()).isNotZero();
        assertThat(fs.out()).contains("이미 파일 시스템");

        Run mounted = run(diskEnv(fakeLsblk("disk", 1, "", "/mnt/data", GIB_100)), "db-disk", "/dev/sdb", "--yes");
        assertThat(mounted.code()).isNotZero();

        Run partName = run(diskEnv(fakeLsblk("part", 1, "", "", GIB_100)), "db-disk", "/dev/sdb1", "--yes");
        assertThat(partName.code()).isNotZero();

        Run small = run(diskEnv(fakeLsblk("disk", 1, "", "", 10L * 1024 * 1024 * 1024)), "db-disk", "/dev/sdb", "--yes");
        assertThat(small.code()).isNotZero();
        assertThat(small.out()).contains("20GiB");

        assertThat(sudoLog()).doesNotContain("mkfs");
    }

    @Test
    @DisplayName("db-disk — local-path 자리에 이미 무엇이 있으면(조인 뒤) 거절")
    void refusesNonEmptyTarget() throws Exception {
        Map<String, String> env = diskEnv(fakeLsblk("disk", 1, "", "", GIB_100));
        Path target = Path.of(env.get("DB_DISK_TARGET"));
        Files.createDirectories(target.resolve("pvc-123"));
        Run r = run(env, "db-disk", "/dev/sdb", "--yes");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("비어 있지 않습니다");
        assertThat(sudoLog()).doesNotContain("mkfs");
    }
}
