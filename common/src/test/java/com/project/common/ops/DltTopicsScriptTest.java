package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/02 · DLT 토픽 — 살아 있는 확인 링크가 흐르는 토픽(outgoing-mail)은 본 토픽과 DLT 모두 보존 1시간(docs/29 §5.3).
 *
 * <p>예전에는 DLT 를 모두 14일로 만들어, 처리에 실패한 메일 요청의 확인 링크가 DLT 에 2주 남았다. DRY_RUN 으로 실행해 명령을 본다.
 *
 * <p>[JA] ops/02 · DLT トピック — 生きた確認リンクが流れるトピックは本トピック・DLT とも保持 1 時間。DRY_RUN で実行してコマンドを見る。
 */
@DisplayName("ops/02 · DLT 토픽 — 비밀이 흐르는 토픽의 보존")
class DltTopicsScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** ops/02 를 DRY_RUN 으로 — 브로커 없이 낼 명령만 본다. */
    // [JA] ops/02 を DRY_RUN で — ブローカーなしで出すコマンドだけを見る。
    private String dryRun(boolean skipState) throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 없다");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        for (String name : new String[] {"kafka-topics.sh", "kafka-configs.sh"}) {
            Path f = bin.resolve(name);
            Files.writeString(f, "#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/02-create-dlt-topics.sh").toString());
        pb.environment().put("DRY_RUN", "1");
        pb.environment().put("SKIP_STATE", skipState ? "1" : "0");
        pb.environment().put("KAFKA_BIN", bin.toString());
        pb.environment().put("BOOTSTRAP", "localhost:9092");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        return out;
    }

    @Test
    @DisplayName("🔴 saga-projection 의 입력 토픽을 상태 토픽보다 먼저, 브로커 기본 파티션으로 만든다 — 없으면 Streams 가 ERROR 로 멈춘다")
    void sagaSourceTopicsAreCreatedFirst() throws Exception {
        // 새 클러스터에서 주문이 0 건이면 order · payment 가 없다 — Streams 는 MissingSourceTopicException 으로 내려가 돌아오지 않는다
        // [JA] 新しいクラスタで注文 0 件なら order・payment がない — Streams は落ちて戻らない
        String out = dryRun(false);
        for (String t : List.of("order", "payment", "order-status")) {
            Matcher m = Pattern.compile("(?m)^\\[DRY_RUN\\] .*--create --if-not-exists --topic " + Pattern.quote(t) + " (.*)$").matcher(out);
            assertThat(m.find()).as("%s 생성 명령", t).isTrue();
            assertThat(m.group(1)).as("자동 생성과 같은 브로커 기본 파티션").doesNotContain("--partitions");
        }
        assertThat(out.indexOf("--topic order --replication-factor"))
                .as("상태 토픽은 order 의 파티션 수를 본뜬다 — 입력이 먼저")
                .isLessThan(out.indexOf("--topic order-saga-state"));
    }

    @Test
    @DisplayName("ops/02 의 SOURCE_TOPICS 기본값 = saga-projection.topics 의 order · payment · order-status")
    void sourceTopicsMatchSagaProjection() throws Exception {
        String yml = Files.readString(repoRoot().resolve("saga-projection/src/main/resources/application-local.yml"));
        String script = Files.readString(repoRoot().resolve("ops/02-create-dlt-topics.sh"));
        Matcher d = Pattern.compile("SOURCE_TOPICS=\"\\$\\{SOURCE_TOPICS:-([^}]+)\\}\"").matcher(script);
        assertThat(d.find()).as("ops/02 의 SOURCE_TOPICS 기본값").isTrue();
        List<String> defaults = List.of(d.group(1).trim().split("\\s+"));
        for (String key : List.of("order", "payment", "order-status")) {
            Matcher m = Pattern.compile("(?m)^    " + Pattern.quote(key) + ": (\\S+)").matcher(yml);
            assertThat(m.find()).as("saga-projection.topics.%s", key).isTrue();
            assertThat(defaults).as("앱의 saga-projection.topics.%s", key).contains(m.group(1));
        }
    }

    @Test
    @DisplayName("🔴 outgoing-mail.DLT 는 1시간으로 만들고, 이미 있는 outgoing-mail · .DLT 에도 1시간을 건다 — 다른 DLT 는 14일")
    void secretTopicsAreShortLived() throws Exception {
        String out = dryRun(true);

        assertThat(out).containsPattern("--topic outgoing-mail\\.DLT .*retention\\.ms=3600000")
                .containsPattern("--topic order\\.DLT .*retention\\.ms=1209600000")
                .contains("--entity-name outgoing-mail --add-config retention.ms=3600000",
                        "--entity-name outgoing-mail.DLT --add-config retention.ms=3600000");
    }

    /**
     * 브로커 흉내 — kafka-topics · kafka-configs 인자를 기록하고(configs 는 앞에 "CFG"), --describe 는 STUB_PARTS("토픽=수 …")의 수와
     * STUB_RF("토픽=RF …", 없으면 1)의 복제 계수를 낸다. 실제 모드로 돈다. env 에 KUBE_WORKLOAD 가 있으면 가짜 kubectl 로(kube 모드).
     * [JA] ブローカーの真似 — 引数を記録し、--describe は STUB_PARTS の数と STUB_RF の複製係数を返す。KUBE_WORKLOAD があれば偽 kubectl で。
     */
    private record Run(int exit, String out, String calls) {}

    private Run stubRun(String stubParts, String... env) throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 없다");
        Path bin = Files.createDirectories(tmp.resolve("bin2"));
        Path log = tmp.resolve("calls.log");
        Files.deleteIfExists(log);
        String topics = "#!/bin/bash\n"
                + "echo \"$*\" >> '" + log + "'\n"
                + "if [[ \" $* \" == *' --describe '* ]]; then\n"
                + "  t=''; prev=''; for a in \"$@\"; do [ \"$prev\" = --topic ] && t=\"$a\"; prev=\"$a\"; done\n"
                + "  rf=1; for kv in $STUB_RF; do [ \"${kv%%=*}\" = \"$t\" ] && rf=\"${kv##*=}\"; done\n"
                + "  for kv in $STUB_PARTS; do [ \"${kv%%=*}\" = \"$t\" ] && echo \"Topic: $t PartitionCount: ${kv##*=} ReplicationFactor: $rf\" && exit 0; done\n"
                + "  exit 1\n"
                + "fi\n"
                + "exit 0\n";
        Files.writeString(bin.resolve("kafka-topics.sh"), topics, StandardCharsets.UTF_8);
        Files.writeString(bin.resolve("kafka-configs.sh"), "#!/bin/sh\necho \"CFG $*\" >> '" + log + "'\nexit 0\n", StandardCharsets.UTF_8);
        // kube 모드 — exec <워크로드> -- <명령…> 을 이 기계에서 그대로 돌린다 / [JA] exec の後ろをそのまま実行
        Files.writeString(bin.resolve("kubectl"), "#!/bin/bash\n"
                + "case \" $* \" in *' get '*) exit 0 ;; esac\n"
                + "while [ $# -gt 0 ] && [ \"$1\" != -- ]; do shift; done; shift; exec \"$@\"\n", StandardCharsets.UTF_8);
        for (String name : new String[] {"kafka-topics.sh", "kafka-configs.sh", "kubectl"}) {
            Files.setPosixFilePermissions(bin.resolve(name), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/02-create-dlt-topics.sh").toString());
        pb.environment().put("SKIP_STATE", "1");
        boolean kube = false;
        for (int k = 0; k + 1 < env.length; k += 2) {
            kube |= env[k].equals("KUBE_WORKLOAD");
        }
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().remove("REPLICATION");
        pb.environment().remove("MIN_ISR");
        pb.environment().remove("KUBE_WORKLOAD");
        if (!kube) {
            pb.environment().put("KAFKA_BIN", bin.toString());
        }
        pb.environment().put("BOOTSTRAP", "localhost:9092");
        pb.environment().put("STUB_PARTS", stubParts);
        pb.environment().putIfAbsent("STUB_RF", "");
        pb.environment().remove("RAISE_PARTITIONS");
        for (int k = 0; k + 1 < env.length; k += 2) {
            pb.environment().put(env[k], env[k + 1]);
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        String calls = Files.exists(log) ? Files.readString(log) : "";
        return new Run(p.exitValue(), out, calls);
    }

    @Test
    @DisplayName("🔴 delivery-status 는 파티션 3 — 없으면 그 수로 만들고, 적으면 RAISE_PARTITIONS=1 일 때만 늘린다(DLT 먼저) — 파티션 1 이면 order 의 배송 이벤트를 한 스레드만 읽었다")
    void deliveryStatusPartitions() throws Exception {
        // 2026-12-08 실습 D: 자동 생성된 delivery-status 가 파티션 1 — order 파드가 셋이어도 한 스레드, 송장 → DISPATCHED p95 17.5초
        // [JA] 2026-12-08 実習 D: 自動作成された delivery-status がパーティション 1 — order ポッドが三つでも 1 スレッド、送り状 → DISPATCHED p95 17.5秒
        Run missing = stubRun("");
        assertThat(missing.exit()).as(missing.out()).isZero();
        assertThat(missing.calls()).contains("--create --if-not-exists --topic delivery-status.DLT --partitions 3",
                "--create --if-not-exists --topic delivery-status --partitions 3");
        assertThat(missing.calls().indexOf("--topic delivery-status --partitions 3"))
                .as("DLT 를 먼저").isGreaterThan(missing.calls().indexOf("--topic delivery-status.DLT --partitions 3"));

        Run shortNoRaise = stubRun("delivery-status=1 delivery-status.DLT=3");
        assertThat(shortNoRaise.exit()).as(shortNoRaise.out()).isZero();
        assertThat(shortNoRaise.calls()).doesNotContain("--alter --topic");
        assertThat(shortNoRaise.out()).contains("delivery-status パーティション 1 < 3", "RAISE_PARTITIONS=1");

        Run raise = stubRun("delivery-status=1 delivery-status.DLT=1", "RAISE_PARTITIONS", "1");
        assertThat(raise.exit()).as(raise.out()).isZero();
        assertThat(raise.calls()).contains("--alter --topic delivery-status.DLT --partitions 3", "--alter --topic delivery-status --partitions 3");
        assertThat(raise.calls().indexOf("--alter --topic delivery-status --partitions"))
                .isGreaterThan(raise.calls().indexOf("--alter --topic delivery-status.DLT --partitions"));

        Run enough = stubRun("delivery-status=6 delivery-status.DLT=6", "RAISE_PARTITIONS", "1");
        assertThat(enough.calls()).doesNotContain("--alter --topic").doesNotContain("--topic delivery-status --partitions");

        Run bad = stubRun("", "SCALE_TOPICS", "delivery-status");
        assertThat(bad.exit()).isNotZero();
        assertThat(bad.out()).contains("<トピック>:<パーティション数>");
    }

    @Test
    @DisplayName("🔴 브로커 셋(kafka-ha)을 가리키면 기본 RF 3 · 토픽마다 min.insync.replicas=2 — RF 1 이면 셋의 min ISR 2 와 겹쳐 acks=all 이 처음부터 실패")
    void brokerSetDefaultsToRf3AndMinIsr2() throws Exception {
        Run ha = stubRun("", "KUBE_WORKLOAD", "pod/kafka-ha-a-0");
        assertThat(ha.exit()).as(ha.out()).isZero();
        assertThat(ha.out()).contains("kubectl exec — kafka/pod/kafka-ha-a-0");
        assertThat(ha.calls()).containsPattern("--topic order\\.DLT --partitions 3 --replication-factor 3 .*--config min\\.insync\\.replicas=2")
                .containsPattern("--topic delivery-status --partitions 3 --replication-factor 3 --config min\\.insync\\.replicas=2")
                .doesNotContain("--replication-factor 1");

        // 지금 운영(브로커 하나)은 그대로 — RF 1 · min ISR 을 걸지 않는다 / [JA] 今の 1 台はそのまま
        Run single = stubRun("", "KUBE_WORKLOAD", "deploy/kafka");
        assertThat(single.exit()).as(single.out()).isZero();
        assertThat(single.calls()).contains("--replication-factor 1").doesNotContain("min.insync.replicas");
    }

    @Test
    @DisplayName("🔴 이미 있는 토픽 — RF 가 모자라면 알리기만(min ISR 을 걸면 그 토픽 쓰기가 멈춘다) · RF 가 맞으면 min ISR 을 건다 · MIN_ISR > RF 는 거절")
    void existingTopicsReplicationCheck() throws Exception {
        Run r = stubRun("delivery-status=3 delivery-status.DLT=3 order.DLT=3", "REPLICATION", "3",
                "STUB_RF", "delivery-status=1 delivery-status.DLT=3 order.DLT=3");
        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(r.out()).contains("delivery-status の RF 1 < 3");
        assertThat(r.calls()).contains("CFG --bootstrap-server localhost:9092 --alter --entity-type topics --entity-name order.DLT --add-config min.insync.replicas=2",
                        "--entity-name delivery-status.DLT --add-config min.insync.replicas=2")
                .doesNotContain("--entity-name delivery-status --add-config min.insync.replicas");

        Run noFix = stubRun("order.DLT=3", "REPLICATION", "3", "STUB_RF", "order.DLT=3", "FIX_CONFIGS", "0");
        assertThat(noFix.calls()).doesNotContain("--add-config min.insync.replicas");

        Run bad = stubRun("", "REPLICATION", "1", "MIN_ISR", "2");
        assertThat(bad.exit()).isNotZero();
        assertThat(bad.out()).contains("MIN_ISR=2 > REPLICATION=1");
        assertThat(bad.calls()).isEmpty();
    }
}
