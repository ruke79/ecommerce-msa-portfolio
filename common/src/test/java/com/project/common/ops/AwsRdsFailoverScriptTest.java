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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * RDS 장애 전환 비교(docs/144)의 두 스크립트 — 호스트 탐침 ops/tools/pg-write-probe-host.sh · 작업 PC 의 ops/aws-rds-failover/run.sh.
 *
 * <p>지키는 것: ① 호스트 탐침의 셈법이 파드 판(docs/125 — 비교 상대)과 같다 — 넣는 문장 · 시간 상한 · 실패 뒤 쉼 · report 의 awk
 * ② RDS 주소가 아니면 쓰지 않는다 ③ 잃은 커밋 · 가장 긴 멈춤을 실제로 돌려 센다(가짜 psql) ④ run.sh failover 는 Multi-AZ · available 일 때만
 * ⑤ 탐침 이름은 SSM 으로 보내기 전에 거른다(원격 셸 명령에 들어간다).
 * [JA] ホスト版の数え方はポッド版と同じ · RDS 以外には書かない · 失ったコミット · 最長停止を実際に数える · failover は Multi-AZ · available だけ · 名前は SSM 送信前に絞る。
 */
@DisplayName("RDS 장애 전환 비교 — 호스트 탐침 · run.sh (docs/144)")
class AwsRdsFailoverScriptTest {

    @TempDir
    Path tmp;

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return Files.isExecutable(Path.of("/bin/bash")) && !System.getProperty("os.name").toLowerCase().contains("win");
    }

    private record Run(int code, String out) {
    }

    private Run run(Map<String, String> env, Path cwd, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    private Path exe(Path bin, String name, String body) throws Exception {
        Path f = bin.resolve(name);
        Files.writeString(f, body);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
        return f;
    }

    /** 고리 몸통(따옴표 벗김) — 두 판에서 같은지 본다. */
    // [JA] ループ本体 — 二つの版で同じか見る。
    private static String loop(String s) {
        Matcher m = Pattern.compile("while \\[ ! -f [^]]+]; do\\n([\\s\\S]*?)\\n\\s*done").matcher(s);
        assertThat(m.find()).isTrue();
        return m.group(1).replace("\\$", "$").lines().map(String::trim).reduce("", (a, b) -> a + b + "\n");
    }

    private static String reportAwk(String s) {
        Matcher m = Pattern.compile("awk -v lost=\"\\$lost\" '\\n([\\s\\S]*?)\\}'").matcher(s);
        assertThat(m.find()).isTrue();
        return m.group(1).lines().map(String::trim).filter(l -> !l.startsWith("#")).reduce("", (a, b) -> a + b + "\n");
    }

    @Test
    @DisplayName("셈법이 파드 판(docs/125 의 비교 상대)과 같다 — 쓰기 고리 · report 의 awk")
    void sameCountingAsPodProbe() throws Exception {
        String pod = Files.readString(root().resolve("ops/tools/pg-write-probe.sh"));
        String host = Files.readString(root().resolve("ops/tools/pg-write-probe-host.sh"));
        assertThat(loop(host)).isEqualTo(loop(pod));
        assertThat(loop(host)).contains("timeout 3 psql -qAtc \"insert into probe.ha_probe(seq) values ($i)\"").contains("sleep 0.2");
        assertThat(reportAwk(host)).isEqualTo(reportAwk(pod));
        assertThat(host).contains("PGCONNECT_TIMEOUT=\"${PGCONNECT_TIMEOUT:-2}\"").contains("PGSSLMODE=\"${PGSSLMODE:-require}\"");
        assertThat(pod).contains("{ name: PGCONNECT_TIMEOUT, value: \"2\" }").contains("{ name: PGSSLMODE, value: \"require\" }");
    }

    /** 가짜 psql — insert 는 FAIL_FROM ~ FAIL_TO 번째 시도에서 실패(그 사이가 '전환'), 성공한 번호는 표에 적는다. LOSE 번호는 ack 뒤 표에서 사라진다(잃은 커밋 흉내). */
    // [JA] 偽の psql — FAIL_FROM ~ FAIL_TO 回目の insert は失敗、成功した番号は表に書く。LOSE の番号は ack 後に表から消える。
    private static final String FAKE_PSQL = """
            #!/usr/bin/env bash
            sql="${@: -1}"
            case "$sql" in
              *"insert into probe.ha_probe"*)
                n=$(( $(cat "$STATE/tries" 2>/dev/null || echo 0) + 1 )); echo $n > "$STATE/tries"
                if [ "$n" -ge "$FAIL_FROM" ] && [ "$n" -le "$FAIL_TO" ]; then exit 2; fi
                seq=$(echo "$sql" | sed 's/.*values (\\([0-9]*\\)).*/\\1/')
                [ "$seq" = "$LOSE" ] || echo "$seq" >> "$STATE/table"
                [ "$n" -ge "$STOP_AT" ] && touch "$PROBE_DIR/t1.stop"
                exit 0 ;;
              *"coalesce(max(seq),0)"*) echo 0 ;;
              *"select seq from probe.ha_probe"*) cat "$STATE/table" ;;
              *) exit 0 ;;
            esac
            """;

    private Map<String, String> probeEnv(Path bin, Path state, String host) {
        Map<String, String> env = new HashMap<>(Map.of("PATH", bin + ":" + System.getenv("PATH"), "STATE", state.toString(),
                "PROBE_DIR", tmp.resolve("probe").toString(), "PROBE_ENV_FILE", tmp.resolve("none.env").toString(),
                "PGPASSWORD", "x", "PGHOST", host));
        env.putAll(Map.of("FAIL_FROM", "6", "FAIL_TO", "9", "STOP_AT", "20", "LOSE", "-"));
        return env;
    }

    @Test
    @DisplayName("호스트 탐침 — 실패 넷 · 잃은 커밋 0 을 세고, ack 뒤 사라진 번호는 잃은 커밋 1 로 센다")
    void hostProbeCounts() throws Exception {
        assumeTrue(posix());
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path state = Files.createDirectories(tmp.resolve("state"));
        exe(bin, "psql", FAKE_PSQL);
        String script = root().resolve("ops/tools/pg-write-probe-host.sh").toString();
        Map<String, String> env = probeEnv(bin, state, "rds-failover-pg.abc123.ap-northeast-2.rds.amazonaws.com");

        Run start = run(env, tmp, "bash", script, "start", "t1");
        assertThat(start.code()).as(start.out()).isZero();
        assertThat(start.out()).contains("✅ t1 →");
        Path log = tmp.resolve("probe/t1.log");
        for (int i = 0; i < 100 && !Files.readString(log).contains("\nstop "); i++) {
            Thread.sleep(100);
        }
        Run stop = run(env, tmp, "bash", script, "stop", "t1");
        assertThat(stop.code()).as(stop.out()).isZero();
        Run rep = run(env, tmp, "bash", script, "report", "t1");
        assertThat(rep.code()).as(rep.out()).isZero();
        // 시도 20번 — 6 ~ 9 번째 실패 넷, 나머지 ack 열여섯, 표에 모두 있다
        // [JA] 試行 20 回 — 6 ~ 9 回目の失敗 4、残り ack 16、表にすべてある
        assertThat(rep.out()).contains("ack 16 · fail 4").contains("失ったコミット 0");
        assertThat(run(env, tmp, "bash", script, "start", "t1").out()).contains("既にある");

        // ack 뒤 번호 하나가 사라지면(비동기 승격의 손실 흉내) 1
        // [JA] ack 後に番号が一つ消えたら(非同期昇格の損失のまね) 1
        Path state2 = Files.createDirectories(tmp.resolve("state2"));
        Map<String, String> env2 = probeEnv(bin, state2, "rds-failover-pg.abc123.ap-northeast-2.rds.amazonaws.com");
        env2.put("PROBE_DIR", tmp.resolve("probe2").toString());
        env2.put("LOSE", "3");
        String fake2 = FAKE_PSQL.replace("$PROBE_DIR/t1.stop", "$PROBE_DIR/t2.stop");
        exe(bin, "psql", fake2);
        assertThat(run(env2, tmp, "bash", script, "start", "t2").code()).isZero();
        Path log2 = tmp.resolve("probe2/t2.log");
        for (int i = 0; i < 100 && !Files.readString(log2).contains("\nstop "); i++) {
            Thread.sleep(100);
        }
        assertThat(run(env2, tmp, "bash", script, "report", "t2").out()).contains("失ったコミット 1");
    }

    @Test
    @DisplayName("호스트 탐침 — RDS 엔드포인트가 아니면 쓰지 않는다(운영 DB 는 클러스터 안 이름 · 사설 주소)")
    void hostProbeRefusesNonRds() throws Exception {
        assumeTrue(posix());
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path state = Files.createDirectories(tmp.resolve("state"));
        exe(bin, "psql", FAKE_PSQL);
        String script = root().resolve("ops/tools/pg-write-probe-host.sh").toString();
        for (String host : new String[] { "postgres.postgres.svc.cluster.local", "10.0.0.5", "evil.rds.amazonaws.com.example.org", "" }) {
            Run r = run(probeEnv(bin, state, host), tmp, "bash", script, "start", "t9");
            assertThat(r.code()).as(host).isNotZero();
            assertThat(r.out()).as(host).containsAnyOf("RDS エンドポイントだけ", "PGHOST が要る");
        }
        assertThat(Files.exists(state.resolve("tries"))).as("한 줄도 쓰지 않았다").isFalse();
        Run bad = run(probeEnv(bin, state, "x.rds.amazonaws.com"), tmp, "bash", script, "start", "a;b");
        assertThat(bad.out()).contains("名前は");
    }

    /** 가짜 aws · terraform — 부른 인자를 적고, describe 는 STATUS · MULTI 를 낸다. */
    // [JA] 偽の aws · terraform — 呼んだ引数を記録し、describe は STATUS · MULTI を返す。
    private static final String FAKE_AWS = """
            #!/usr/bin/env bash
            echo "aws $*" >> "$CALLS"
            case "$*" in
              *"describe-db-instances"*"[DBInstanceStatus,MultiAZ]"*) printf '%s\\t%s\\n' "$STATUS" "$MULTI" ;;
              *"ssm send-command"*) echo cmd-1 ;;
              *"get-command-invocation"*"--query Status"*) echo Success ;;
              *"get-command-invocation"*) printf 'ack 10 · fail 2\\t\\n' ;;
              *) exit 0 ;;
            esac
            """;
    private static final String FAKE_TF = """
            #!/usr/bin/env bash
            echo "terraform $*" >> "$CALLS"
            case "$*" in
              "output -raw rds_identifier") printf rds-failover-pg ;;
              "output -raw probe_instance_id") printf i-0abc ;;
              *) exit 0 ;;
            esac
            """;

    @Test
    @DisplayName("run.sh — failover 는 Multi-AZ · available 일 때만 --force-failover · probe 이름은 SSM 전에 거른다")
    void runSh() throws Exception {
        assumeTrue(posix());
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path calls = tmp.resolve("calls.log");
        exe(bin, "aws", FAKE_AWS);
        exe(bin, "terraform", FAKE_TF);
        String script = root().resolve("ops/aws-rds-failover/run.sh").toString();
        Map<String, String> env = new HashMap<>(Map.of("PATH", bin + ":" + System.getenv("PATH"), "CALLS", calls.toString(),
                "STATUS", "available", "MULTI", "False"));

        Run single = run(env, tmp, "bash", script, "failover");
        assertThat(single.code()).isNotZero();
        assertThat(single.out()).contains("Multi-AZ ではない");
        env.put("MULTI", "True");
        env.put("STATUS", "rebooting");
        assertThat(run(env, tmp, "bash", script, "failover").out()).contains("いまの状態が rebooting");
        assertThat(Files.readString(calls)).doesNotContain("reboot-db-instance");

        env.put("STATUS", "available");
        Run ok = run(env, tmp, "bash", script, "failover");
        assertThat(ok.code()).as(ok.out()).isZero();
        assertThat(ok.out()).contains("T0=");
        assertThat(Files.readString(calls)).contains("rds reboot-db-instance --region ap-northeast-2 --db-instance-identifier rds-failover-pg --force-failover");

        Run p = run(env, tmp, "bash", script, "probe", "report", "t1");
        assertThat(p.code()).as(p.out()).isZero();
        assertThat(p.out()).contains("ack 10 · fail 2");
        assertThat(Files.readString(calls)).contains("/usr/local/bin/pg-write-probe-host report t1").contains("--instance-ids i-0abc");

        List<String> before = Files.readAllLines(calls);
        for (String bad : new String[] { "t1;reboot", "$(id)", "T1", "" }) {
            Run r = run(env, tmp, "bash", script, "probe", "start", bad);
            assertThat(r.code()).as(bad).isNotZero();
        }
        assertThat(new ArrayList<>(Files.readAllLines(calls))).as("SSM 으로 보내지 않았다").isEqualTo(before);
        assertThat(run(env, tmp, "bash", script, "probe", "rm", "t1").out()).contains("使い方:");
        assertThat(run(env, tmp, "bash", script, "up").out()).contains("terraform.tfvars がない");
    }
}
