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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 배포 전 백업 뜨기(ops/72-predeploy-backup.sh) — docs/72 §3 의 tmux 뒤 손 단계.
 *
 * <p>가짜 kubectl 이 pg_basebackup(tar) · pg_dumpall · mongodump · 남은 덤프 세션 수를 흉내 낸다. 지키는 것:
 * ① 다 통과하면 pre-&lt;V&gt;-&lt;UTC&gt;(ops/63 이 알아보는 이름) · 파일 다섯 · Mongo 임시 파드는 라벨 app=mongo-backup 으로 만들고 지운다
 * ② 끝까지 뜨지 못한 덤프('dump complete' 없음) · pg_basebackup 실패는 그 자리에서 멈추고 pre-* 를 남기지 않는다(failed-pre-…)
 * ③ Mongo 단계가 실패해도 임시 파드는 지운다 ④ tmux 밖 · 백업 시간대 · 잘못된 V · 남은 덤프 세션 · 디스크 부족은 뜨기 전에 거절
 * ⑤ running 은 gateway 이미지 태그 ⑥ verify 는 다 뜬 뒤 바뀐 파일을 잡는다.
 *
 * <p>[JA] 偽 kubectl で pg_basebackup · pg_dumpall · mongodump を真似る。成功時の名前 · 失敗時に pre-* を残さない · 一時 Pod の削除 ·
 * 事前の拒否 · running の解決 · verify を見る。
 */
@DisplayName("ops/72-predeploy-backup.sh — 배포 전 백업 뜨기 (docs/72 §3)")
class PredeployBackupTakeScriptTest {

    private static final String V = "7366de017278";
    private static final String TS = "20261205T101010Z";

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash"));
    }

    private record Run(int code, String out) {
    }

    /** 부른 kubectl 인자를 calls 에 한 줄씩 남기고, 인자 모양으로 흉내 낸다. FAKE_* 로 실패를 고른다. */
    // [JA] 呼ばれた kubectl の引数を calls に一行ずつ残し、引数の形で模倣する。FAKE_* で失敗を選ぶ。
    private static final String FAKE = """
            #!/usr/bin/env bash
            echo "$*" >> "$FAKE_DIR/calls"
            a="$*"
            case "$a" in
              *pg_stat_activity*)
                if [ -f "$FAKE_DIR/dumped" ]; then echo "${FAKE_LEFTOVER_AFTER:-0}"; else echo "${FAKE_LEFTOVER:-0}"; fi ;;
              *pg_database_size*) echo "${FAKE_DB_BYTES:-1048576}" ;;
              *pg_basebackup*)
                [ "${FAKE_BASE_FAIL:-}" = 1 ] && { echo 'pg_basebackup: error: connection lost' >&2; exit 1; }
                d=$(mktemp -d); echo label > "$d/backup_label"; head -c 200000 /dev/urandom > "$d/base"
                # 뒤가 잘린 스트림인데 종료 코드는 0 — backup_label 은 맨 앞이라 남는다
                # [JA] 後ろが切れたストリームだが終了コードは 0 — backup_label は先頭なので残る
                if [ "${FAKE_BASE_TRUNC:-}" = 1 ]; then tar -cf - -C "$d" backup_label base | head -c 50000
                else tar -cf - -C "$d" backup_label base; fi; rm -r "$d" ;;
              *pg_dumpall*)
                touch "$FAKE_DIR/dumped"
                echo 'CREATE DATABASE orderdb;'
                # 실제 pg_dumpall(16.15)의 끝 모양 — 끝 표시 뒤에 `--` · 빈 줄, 그 앞에 \\unrestrict(2026-12-07 운영에서 마지막 줄 비교가 거절)
                [ "${FAKE_DUMP_TRUNC:-}" = 1 ] || printf '%s\\n' '--' '' 'unrestrict-line K' '' '--' '-- PostgreSQL database cluster dump complete' '--' '' ;;
              *" run "*) : ;;
              *" wait "*) : ;;
              *mongodump*)
                [ "${FAKE_MONGO_FAIL:-}" = 1 ] && exit 2
                echo archive | gzip ;;
              *mongosh*) printf 'mongo chat.auto_sequence: 1\\nmongo chat.chat_message: 7\\n' ;;
              *" delete "*) : ;;
              *"get deploy gateway-server"*) printf 'ghcr.io/x/gateway-server:a35853e2a720' ;;
              *) echo "unexpected: $a" >&2; exit 9 ;;
            esac
            """;

    private Path backups() {
        return tmp.resolve("backups");
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        Path fake = tmp.resolve("fake-kubectl");
        Files.writeString(fake, FAKE, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwx------"));
        String[] cmd = Stream.concat(Stream.of("/bin/bash", repoRoot().resolve("ops/72-predeploy-backup.sh").toString()), Stream.of(args))
                .toArray(String[]::new);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> e = pb.environment();
        e.remove("TMUX");
        e.remove("STY");
        e.put("KUBECTL", fake.toString());
        e.put("FAKE_DIR", tmp.toString());
        e.put("BACKUP_ROOT", backups().toString());
        e.put("TMUX", "/tmp/tmux-0/default,1,0");
        e.put("UTC_HHMM", "1200");
        e.put("NOW_UTC", TS);
        // 시험 기계 디스크 사용률과 상관없이 — 압박 선 시험은 값을 따로 준다 ／ [JA] 試験機のディスク使用率に左右されないように
        e.put("PREDEPLOY_DISK_RESERVE_PCT", "0");
        e.put("PREDEPLOY_IMAGE_MARGIN_GIB", "0");
        e.putAll(env);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String calls() throws IOException {
        Path c = tmp.resolve("calls");
        return Files.exists(c) ? Files.readString(c) : "";
    }

    private List<String> names() throws IOException {
        if (!Files.isDirectory(backups())) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(backups())) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    @DisplayName("① 성공 — pre-<V>-<UTC> 에 파일 다섯, 임시 파드는 app=mongo-backup 으로 만들고 지운다, ops/63 이 그 이름을 알아본다")
    void takeWritesVerifiedFolderAndRemovesPod() throws Exception {
        assumeTrue(posix());
        Run r = run(Map.of(), "take", V);
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(names()).containsExactly("pre-" + V + "-" + TS);
        Path d = backups().resolve("pre-" + V + "-" + TS);
        try (Stream<Path> s = Files.list(d)) {
            assertThat(s.map(p -> p.getFileName().toString()).sorted().toList())
                    .containsExactly("SHA256SUMS", "backup-info.txt", "mongo.archive.gz", "pg-all.sql.gz", "pg-base.tar.gz");
        }
        assertThat(Files.readString(d.resolve("backup-info.txt"))).contains("version: " + V).contains("mongo chat.chat_message: 7")
                .contains("running_version: a35853e2a720");
        String calls = calls();
        assertThat(calls).contains("pg_basebackup -U postgres -D - -Ft -X fetch --checkpoint=fast")
                .contains("run mongo-backup-20261205t101010 ").contains("--labels=app=mongo-backup")
                .contains("\"labels\":{\"app\":\"mongo-backup\"}")
                .contains("delete pod mongo-backup-20261205t101010");
        // 비밀은 Secret 에서 파드의 환경 변수로만 — 명령줄에 주소가 없다
        // [JA] 秘密は Secret から Pod の環境変数にだけ — コマンド行にアドレスはない
        assertThat(calls).contains("\"secretKeyRef\":{\"name\":\"ecommerce-secrets\",\"key\":\"SPRING_DATA_MONGODB_CLIENT\"}");
        assertThat(calls).doesNotContain("-it ").doesNotContain(" -t ");
        assertThat(r.out()).contains("✅ デプロイ前バックアップ");

        // 같은 폴더를 ops/63 이 '배포 전 백업' 으로 센다(이름 모양이 맞다)
        // [JA] 同じフォルダを ops/63 が「デプロイ前バックアップ」と数える(名前の形が合う)
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", repoRoot().resolve("ops/63-predeploy-backups.sh").toString(), "list");
        pb.environment().put("PREDEPLOY_ROOT", backups().toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String list = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(list).contains("pre-" + V + "-" + TS);

        // verify — 그대로면 통과, 뜬 뒤 바뀌면 실패
        // [JA] verify — そのままなら通過、取った後に変わると失敗
        assertThat(run(Map.of(), "verify").code()).isZero();
        Files.writeString(d.resolve("backup-info.txt"), "x\n", java.nio.file.StandardOpenOption.APPEND);
        Run bad = run(Map.of(), "verify", d.toString());
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("SHA256SUMS が合わない");
    }

    @Test
    @DisplayName("② 끝까지 뜨지 못한 덤프 · pg_basebackup 실패 — 그 자리에서 멈추고 pre-* 를 남기지 않는다")
    void failuresStopAndNeverLeavePreFolder() throws Exception {
        assumeTrue(posix());
        Run trunc = run(Map.of("FAKE_DUMP_TRUNC", "1"), "take", V);
        assertThat(trunc.code()).isNotZero();
        assertThat(trunc.out()).contains("'dump complete' がない").contains("failed-pre-" + V);
        assertThat(names()).containsExactly("failed-pre-" + V + "-" + TS);
        assertThat(calls()).doesNotContain("mongodump");

        Files.delete(tmp.resolve("calls"));
        Run base = run(Map.of("FAKE_BASE_FAIL", "1", "NOW_UTC", "20261205T111111Z", "FAKE_LEFTOVER", "0"), "take", V);
        assertThat(base.code()).isNotZero();
        assertThat(base.out()).contains("pg_basebackup | gzip exit=1 0");
        assertThat(names()).noneMatch(n -> n.startsWith("pre-") || n.startsWith(".work"));
        assertThat(calls()).doesNotContain("pg_dumpall");
    }

    @Test
    @DisplayName("②-2 덤프 뒤 세션이 남았으면 실패 · 정리 안내")
    void leftoverAfterDumpFails() throws Exception {
        assumeTrue(posix());
        Run r = run(Map.of("FAKE_LEFTOVER_AFTER", "1"), "take", V);
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("ダンプセッションが 1 個残った").contains("pg_terminate_backend");
        assertThat(names()).noneMatch(n -> n.startsWith("pre-"));
    }

    @Test
    @DisplayName("③ Mongo 단계가 실패해도 임시 파드는 지운다")
    void mongoFailureStillDeletesPod() throws Exception {
        assumeTrue(posix());
        Run r = run(Map.of("FAKE_MONGO_FAIL", "1"), "take", V);
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("mongodump exit=2");
        assertThat(calls()).contains("delete pod mongo-backup-20261205t101010");
        assertThat(names()).containsExactly("failed-pre-" + V + "-" + TS);
    }

    @Test
    @DisplayName("④ tmux 밖 · 백업 시간대 · 잘못된 V · 남은 덤프 세션 · 디스크 부족 — 뜨기 전에 거절")
    void refusesBeforeTakingAnything() throws Exception {
        assumeTrue(posix());
        Map<String, String> noTmux = new HashMap<>();
        noTmux.put("TMUX", "");
        Run r1 = run(noTmux, "take", V);
        assertThat(r1.code()).isNotZero();
        assertThat(r1.out()).contains("tmux");

        Run r2 = run(Map.of("UTC_HHMM", "0300"), "take", V);
        assertThat(r2.code()).isNotZero();
        assertThat(r2.out()).contains("バックアップ · 整理の時間帯");

        Run r3 = run(Map.of(), "take", "<版>");
        assertThat(r3.code()).isNotZero();
        assertThat(r3.out()).contains("12 桁");

        Run r4 = run(Map.of("FAKE_LEFTOVER", "2"), "take", V);
        assertThat(r4.code()).isNotZero();
        assertThat(r4.out()).contains("すでにダンプセッションが 2 個").contains("pg_terminate_backend");

        Run r5 = run(Map.of("FAKE_DB_BYTES", "999999999999999999"), "take", V);
        assertThat(r5.code()).isNotZero();
        assertThat(r5.out()).contains("ディスクの空き");

        // 🔴 백업이 들어갈 자리는 있어도, 그 뒤 디스크 압박 선(남는 비율)에 닿으면 멈춘다(2026-12-11 전면 장애)
        // [JA] バックアップの場所はあっても、その後ディスク圧迫の線に届くなら止まる
        Run r6 = run(Map.of("PREDEPLOY_DISK_RESERVE_PCT", "100"), "take", V);
        assertThat(r6.code()).isNotZero();
        assertThat(r6.out()).contains("DiskPressure").contains("63-predeploy-backups.sh list");
        Run r7 = run(Map.of("PREDEPLOY_DISK_RESERVE_PCT", "0", "PREDEPLOY_IMAGE_MARGIN_GIB", "999999"), "take", V);
        assertThat(r7.code()).as("이미지 몫까지 빼면 남는 공간이 음수").isNotZero();
        assertThat(r7.out()).contains("DiskPressure");

        assertThat(calls()).doesNotContain("pg_basebackup").doesNotContain("pg_dumpall").doesNotContain(" run ");
        assertThat(names()).noneMatch(n -> n.contains("pre-"));
    }

    @Test
    @DisplayName("④-2 디스크 기준은 압축한 크기로 — DB 11GiB · 96GiB 디스크에서 여유 22GiB 는 통과, 20GiB 는 거절(남길 10% · 이미지 4GiB)")
    void diskNeedCountsCompressedBackup() throws Exception {
        assumeTrue(posix());
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path df = bin.resolve("df");
        Files.writeString(df, "#!/usr/bin/env bash\necho header\necho \"disk $((96 * 1048576)) 0 $((FAKE_FREE_GIB * 1048576)) 0% /\"\n");
        Files.setPosixFilePermissions(df, PosixFilePermissions.fromString("rwx------"));
        Map<String, String> env = new HashMap<>(Map.of("PATH", bin + ":" + System.getenv("PATH"), "FAKE_DB_BYTES", "11811160064",
                "PREDEPLOY_DISK_RESERVE_PCT", "10", "PREDEPLOY_IMAGE_MARGIN_GIB", "4", "FAKE_FREE_GIB", "22"));
        Run enough = run(env, "check");
        assertThat(enough.code()).as(enough.out()).isZero();
        env.put("FAKE_FREE_GIB", "20");
        Run tight = run(env, "check");
        assertThat(tight.code()).isNotZero();
        assertThat(tight.out()).contains("DiskPressure");
    }

    @Test
    @DisplayName("⑦ 물리 백업은 압축해 두고, 뒤가 잘린 것은 거절 · 2026-12-14 전의 압축 없는 폴더도 verify 가 검사한다")
    void baseIsCompressedAndTruncationIsCaught() throws Exception {
        assumeTrue(posix());
        Run trunc = run(Map.of("FAKE_BASE_TRUNC", "1"), "take", V);
        assertThat(trunc.code()).isNotZero();
        assertThat(trunc.out()).contains("最後まで読めない");
        assertThat(names()).containsExactly("failed-pre-" + V + "-" + TS);

        String ts2 = "20261205T111111Z";
        assertThat(run(Map.of("NOW_UTC", ts2), "take", V).code()).isZero();
        Path d = backups().resolve("pre-" + V + "-" + ts2);
        Path gz = d.resolve("pg-base.tar.gz");
        byte[] tar;
        try (var in = new java.util.zip.GZIPInputStream(Files.newInputStream(gz))) {
            tar = in.readAllBytes();
        }

        // 옛 폴더 모양 — pg-base.tar 만 있다 ／ [JA] 古いフォルダの形 — pg-base.tar だけ
        Files.delete(gz);
        Files.delete(d.resolve("SHA256SUMS"));
        Files.write(d.resolve("pg-base.tar"), tar);
        Run old = run(Map.of(), "verify", d.toString());
        assertThat(old.code()).as(old.out()).isZero();
        assertThat(old.out()).contains("pg-base.tar — backup_label 1");
        Files.write(d.resolve("pg-base.tar"), java.util.Arrays.copyOf(tar, 50_000));
        assertThat(run(Map.of(), "verify", d.toString()).code()).as("뒤가 잘린 옛 tar").isNotZero();
        Files.delete(d.resolve("pg-base.tar"));
        Run none = run(Map.of(), "verify", d.toString());
        assertThat(none.code()).isNotZero();
        assertThat(none.out()).contains("ない、または空のファイル: pg-base.tar.gz");
    }

    @Test
    @DisplayName("⑤ running — gateway 이미지 태그를 V 로, check 는 쓰지 않는다")
    void runningResolvesFromGatewayImageAndCheckWritesNothing() throws Exception {
        assumeTrue(posix());
        Run c = run(Map.of(), "check");
        assertThat(c.code()).as(c.out()).isZero();
        assertThat(calls()).doesNotContain("pg_basebackup");
        assertThat(names()).isEmpty();

        Run r = run(Map.of("SKIP_MONGO", "1"), "take", "running");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(names()).containsExactly("pre-a35853e2a720-" + TS);
        assertThat(calls()).doesNotContain("mongodump");
    }
}
