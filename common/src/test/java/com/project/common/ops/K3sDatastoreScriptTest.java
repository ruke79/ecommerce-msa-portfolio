package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * k3s 서버 데이터 저장소 백업(docs/132 §3) — ops/79-k3s-datastore.sh.
 *
 * <p>지키는 것: ① 묶음에 state.db · token · meta.txt 가 있고 디렉터리 700 · 파일 600 ② 토큰 값은 출력하지 않는다
 * ③ 살아 있는 키만 센다(kine 은 키마다 가장 큰 id 가 지금 값, deleted=1 은 지운 키) ④ KEEP 개만 남긴다
 * ⑤ 내장 etcd · 토큰 없음은 거절 ⑥ check 는 토큰이 빈 묶음 · 망가진 DB 를 복원에 쓸 수 있다고 하지 않는다
 * ⑦ 복원 순서가 옛 WAL 을 지운다(남기면 사본 위에 옛 쓰기가 다시 얹힌다).
 * [JA] 束に state.db · token · meta.txt · 700/600 · トークンを出力しない · 生きているキーだけ数える · KEEP 個だけ残す ·
 *      内蔵 etcd · トークンなしは拒否 · check は空トークン · 壊れた DB を使えると言わない · 復元手順が古い WAL を消す。
 */
@DisplayName("ops/79-k3s-datastore.sh — k3s 저장소 백업 · 점검 (docs/132 §3)")
class K3sDatastoreScriptTest {

    private static final String TOKEN = "K10secret-token-value-for-test::server:abc";

    @TempDir
    Path tmp;

    private Path k3s;
    private Path backups;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private record Run(int code, String out) {
    }

    private static Run exec(Map<String, String> env, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private static boolean python() {
        try {
            return exec(Map.of(), List.of("python3", "-c", "import sqlite3")).code() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** kine 표 — 시크릿 둘(하나는 지움) · 같은 키의 옛 값 · 네임스페이스 하나. */
    // [JA] kine 表 — Secret 2 つ(1 つは削除) · 同じキーの古い値 · Namespace 1 つ。
    private static void kineDb(Path db) throws Exception {
        String py = """
                import sqlite3, sys
                d = sqlite3.connect(sys.argv[1])
                d.execute("PRAGMA journal_mode=WAL")
                d.execute("CREATE TABLE kine (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, created INTEGER, deleted INTEGER, create_revision INTEGER, prev_revision INTEGER, lease INTEGER, value BLOB, old_value BLOB)")
                rows = [("/registry/namespaces/shop", 0), ("/registry/secrets/shop/db", 0), ("/registry/secrets/shop/db", 0),
                        ("/registry/secrets/shop/old", 0), ("/registry/secrets/shop/old", 1)]
                for n, dl in rows:
                    d.execute("INSERT INTO kine (name, created, deleted, create_revision, prev_revision, lease, value) VALUES (?,0,?,0,0,0,?)", (n, dl, b"v"))
                d.commit()
                """;
        assertThat(exec(Map.of(), List.of("python3", "-c", py, db.toString())).code()).isZero();
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && python(), "bash · python3(sqlite3) 가 필요하다");
        k3s = Files.createDirectories(tmp.resolve("server/db")).getParent();
        kineDb(k3s.resolve("db/state.db"));
        Files.writeString(k3s.resolve("token"), TOKEN);
        backups = tmp.resolve("backups");
    }

    private Run script(Map<String, String> extra, String... args) throws Exception {
        Map<String, String> env = new HashMap<>(Map.of("K3S_DIR", k3s.toString(), "BACKUP_DIR", backups.toString()));
        env.putAll(extra);
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/79-k3s-datastore.sh").toString()));
        cmd.addAll(List.of(args));
        return exec(env, cmd);
    }

    private List<Path> archives() throws Exception {
        try (Stream<Path> s = Files.list(backups)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".tar.gz")).sorted().toList();
        }
    }

    @Test
    @DisplayName("백업 — 묶음 셋 · 700/600 · 살아 있는 키만 · 토큰은 출력하지 않는다")
    void backup() throws Exception {
        Run r = script(Map.of(), "backup");

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("整合性        ok").containsPattern("生きているキー  2\\b")
                .containsPattern("Secret\\s+1\\b").containsPattern("Namespace\\s+1\\b").doesNotContain(TOKEN);
        List<Path> a = archives();
        assertThat(a).hasSize(1);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(a.get(0)))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(backups))).isEqualTo("rwx------");
        Run list = exec(Map.of(), List.of("tar", "-tzf", a.get(0).toString()));
        assertThat(list.out().lines().sorted().toList()).containsExactly("meta.txt", "state.db", "token");
        try (Stream<Path> s = Files.list(backups)) {
            assertThat(s.filter(p -> p.getFileName().toString().startsWith(".work-"))).as("작업 디렉터리가 남지 않는다").isEmpty();
        }

        Run check = script(Map.of(), "check", a.get(0).toString());
        assertThat(check.code()).as(check.out()).isZero();
        assertThat(check.out()).contains("復元に使えます").doesNotContain(TOKEN);
    }

    @Test
    @DisplayName("KEEP — 오래된 것부터 지우고 KEEP 개만 남긴다")
    void keep() throws Exception {
        Files.createDirectories(backups);
        for (String old : List.of("k3s-20200101T000000Z.tar.gz", "k3s-20200102T000000Z.tar.gz", "k3s-20200103T000000Z.tar.gz")) {
            Files.writeString(backups.resolve(old), "old");
        }

        Run r = script(Map.of("KEEP", "2"), "backup");

        assertThat(r.code()).as(r.out()).isZero();
        List<String> left = archives().stream().map(p -> p.getFileName().toString()).toList();
        assertThat(left).hasSize(2).contains("k3s-20200103T000000Z.tar.gz")
                .doesNotContain("k3s-20200101T000000Z.tar.gz", "k3s-20200102T000000Z.tar.gz");
    }

    @Test
    @DisplayName("거절 — 내장 etcd 저장소 · 토큰 없음 · KEEP 0")
    void refuses() throws Exception {
        Files.createDirectories(k3s.resolve("db/etcd/member"));
        Run etcd = script(Map.of(), "backup");
        assertThat(etcd.code()).isEqualTo(64);
        assertThat(etcd.out()).contains("k3s etcd-snapshot save");
        Files.delete(k3s.resolve("db/etcd/member"));

        Files.delete(k3s.resolve("token"));
        Run noToken = script(Map.of(), "backup");
        assertThat(noToken.code()).isEqualTo(64);
        assertThat(noToken.out()).contains("サーバートークンがありません");
        Files.writeString(k3s.resolve("token"), TOKEN);

        Run keep0 = script(Map.of("KEEP", "0"), "backup");
        assertThat(keep0.code()).isEqualTo(64);
        assertThat(Files.exists(backups)).as("거절하면 아무것도 만들지 않는다").isFalse();
    }

    @Test
    @DisplayName("check — 토큰이 빈 묶음 · 망가진 DB 는 복원에 쓸 수 있다고 하지 않는다")
    void checkRejects() throws Exception {
        Path w = Files.createDirectories(tmp.resolve("w"));
        Files.copy(k3s.resolve("db/state.db"), w.resolve("state.db"));
        Files.writeString(w.resolve("token"), "");
        Files.writeString(w.resolve("meta.txt"), "taken_utc=x\n");
        Path emptyToken = tmp.resolve("empty-token.tar.gz");
        assertThat(exec(Map.of(), List.of("tar", "-C", w.toString(), "-czf", emptyToken.toString(), "state.db", "token", "meta.txt")).code()).isZero();
        Run r1 = script(Map.of(), "check", emptyToken.toString());
        assertThat(r1.code()).isEqualTo(64);
        assertThat(r1.out()).contains("トークンが空です").doesNotContain("復元に使えます");

        Files.writeString(w.resolve("token"), TOKEN);
        Files.write(w.resolve("state.db"), "this is not a sqlite database at all, just text".repeat(200).getBytes(StandardCharsets.UTF_8));
        Path broken = tmp.resolve("broken.tar.gz");
        assertThat(exec(Map.of(), List.of("tar", "-C", w.toString(), "-czf", broken.toString(), "state.db", "token", "meta.txt")).code()).isZero();
        Run r2 = script(Map.of(), "check", broken.toString());
        assertThat(r2.code()).isNotZero();
        assertThat(r2.out()).doesNotContain("復元に使えます");
    }

    @Test
    @DisplayName("restore-steps — 옛 WAL · SHM 을 지우고 토큰을 함께 넣는다 · 실행은 하지 않는다")
    void restoreSteps() throws Exception {
        Run r = script(Map.of(), "restore-steps");
        assertThat(r.code()).isZero();
        assertThat(r.out()).contains("state.db-wal", "state.db-shm", "server/token", "INSTALL_K3S_SKIP_START=true");
        assertThat(Files.exists(backups)).isFalse();
    }
}
