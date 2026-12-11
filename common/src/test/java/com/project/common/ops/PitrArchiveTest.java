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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/29 PITR — WAL 아카이브가 파드가 다시 떠도 남는 곳(PVC)에 있고, 같은 WAL 을 다시 보내도 멈추지 않는가.
 *
 * <p>2026-11-29 전의 ops/29 는 아카이브를 {@code /var/lib/postgresql/wal_archive} 에 두었는데 그 경로에는 볼륨이 없었다 —
 * 컨테이너 파일 시스템이라 setup 의 재기동 · 축출 때마다 아카이브가 사라졌다. 아카이브 명령도 {@code test ! -f … && cp} 라
 * 서버가 보낸 뒤 기록 전에 죽으면 같은 WAL 을 다시 보낼 때 영영 실패해 pg_wal 이 디스크를 채울 수 있었다.
 *
 * <p>[JA] WAL アーカイブが PVC 上にあるか、同じ WAL の再送で止まらないかを、偽の kubectl と実際のシェルで確かめる。
 */
@DisplayName("ops/29 PITR — 아카이브는 PVC 위 · 같은 WAL 재전송은 성공 · 다른 내용은 덮어쓰지 않음")
class PitrArchiveTest {

    private static final String ARCHIVE_DIR = "/var/lib/postgresql/wal_archive";

    @TempDir
    Path tmp;

    private Path bin;
    private Path calls;

    private record Run(int code, String out) {
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash"));
    }

    @BeforeEach
    void fakeKubectl() throws Exception {
        assumeTrue(posix(), "bash · POSIX 가 없다");
        bin = Files.createDirectories(tmp.resolve("bin"));
        calls = tmp.resolve("calls.log");
        Files.writeString(calls, "");
        // Deployment 명세의 마운트 · claim 질의는 환경 변수로 답하고, 노드 목록은 NODES, 나머지는 기록만 하고 성공한다.
        // [JA] Deployment 定義のマウント · claim の問い合わせは環境変数で答え、ノード一覧は NODES、残りは記録だけして成功する。
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, String.join("\n",
                "#!/bin/sh",
                "echo \"kubectl $*\" >> '" + calls + "'",
                "case \"$*\" in",
                "    *'get cronjob wal-archive-prune'*) echo \"$PRUNE_CLAIM\" ;;",
                // 동시 실행 — 떠 있는 복구 파드는 DRILL_PODS, 훈련 DB 가 이미 있으면 CREATE 가 실패(DRILL_DB_EXISTS=1)
                // [JA] 同時実行 — 起動中の復旧ポッドは DRILL_PODS、訓練 DB が既にあれば CREATE が失敗(DRILL_DB_EXISTS=1)
                "    *'get pods -l app=pitr-drill'*) printf '%s' \"$DRILL_PODS\" ;;",
                "    *'CREATE DATABASE pitr_drill'*) if [ \"$DRILL_DB_EXISTS\" = 1 ]; then echo 'ERROR:  database \"pitr_drill\" already exists' >&2; exit 1; fi ;;",
                "    *'SELECT 1'*) [ \"$PG_UP\" = 0 ] || echo 1 ;;",
                // drill 끝까지 — 아카이브 켜짐 · 작은 클러스터 · 사고 WAL 이 아카이브됨 · primary 의 큰 max_connections
                // [JA] drill を最後まで — アーカイブ有効 · 小さいクラスタ · 事故 WAL がアーカイブ済み · primary の大きな max_connections
                "    *'SHOW server_version'*) [ \"$PG_UP\" = 0 ] || echo 16.4 ;;",
                "    *'SHOW archive_mode'*) echo on ;;",
                "    *pg_database_size*) echo 1048576 ;;",
                "    *'SELECT now()'*) echo '2026-11-29 01:57:41.489811+00' ;;",
                // 마지막 아카이브 나이(ARCHIVE_AGE) · 기다리는 .ready 수와 가장 오래된 것의 나이(READY — '개수 초') — 아래 줄보다 먼저
                // [JA] 最後のアーカイブの古さ(ARCHIVE_AGE)· 待っている .ready の数と最も古いものの古さ(READY — '個数 秒')— 下の行より先に
                "    *pg_ls_archive_statusdir*) echo \"$READY\" ;;",
                "    *'now() - last_archived_time'*) echo \"$ARCHIVE_AGE\" ;;",
                "    *pg_walfile_name*|*last_archived_wal*) echo 000000010000001800000012 ;;",
                "    *'SHOW max_connections'*) echo 300 ;;",
                "    *'SHOW max_'*) echo 10 ;;",
                "    *'apply -f -'*) cat > '" + tmp.resolve("pod.yaml") + "' ;;",
                "    *status.phase*) echo Succeeded ;;",
                "    *'logs pod/'*) printf 'DRILL rto=3\\nDRILL rows=150 after=50\\n' ;;",
                "    *'get deploy'*volumeMounts*) echo \"$MOUNT_VOL\" ;;",
                "    *'get deploy'*persistentVolumeClaim*) echo \"$CLAIM\" ;;",
                "    *'get nodes -o name'*) printf '%s\\n' $NODES ;;",
                "esac",
                "exit 0") + "\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Run run(String action, Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/29-enable-pitr-in-cluster.sh").toString())
                .redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("ACTION", action);
        pb.environment().put("YES", "1");
        pb.environment().putAll(env);
        Process p = pb.start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    private List<String> kubectlCalls() throws IOException {
        return Files.readAllLines(calls);
    }

    private static int indexOf(List<String> lines, String needle) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @DisplayName("🔴 setup — 아카이브 경로에 PVC 가 없으면 ALTER SYSTEM · 재기동을 하지 않는다")
    void setupRefusesWithoutArchivePvc() throws Exception {
        Run r = run("setup", Map.of("MOUNT_VOL", "", "CLAIM", ""));

        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("PVC がマウントされていない");
        assertThat(kubectlCalls()).noneMatch(l -> l.contains("ALTER SYSTEM") || l.contains("rollout restart"));
    }

    @Test
    @DisplayName("🔴 setup — PostgreSQL 이 답하지 않으면(파드 Pending) ALTER SYSTEM · 재기동을 하지 않는다")
    void setupRefusesWhenPostgresDoesNotAnswer() throws Exception {
        // 2026-11-29 실습: 덧씌우기 없이 apply 해 파드가 Pending — 예전 판은 오류를 삼키고 ALTER SYSTEM 을 ✅ 로 찍었다
        // [JA] 2026-11-29 実習: 上書きなしで apply して Pod が Pending — 旧版はエラーを飲み込み ALTER SYSTEM を ✅ と出した
        Run r = run("setup", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-wal-archive", "PG_UP", "0"));

        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("PostgreSQL が応答しません");
        assertThat(kubectlCalls()).noneMatch(l -> l.contains("ALTER SYSTEM") || l.contains("rollout restart"));
    }

    @Test
    @DisplayName("setup — PVC 가 있으면 gzip · 같은 내용 확인 아카이브 명령을 넣고 그 뒤에 재기동한다")
    void setupWritesIdempotentGzipArchiveCommand() throws Exception {
        run("setup", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-wal-archive"));

        List<String> c = kubectlCalls();
        int cmd = indexOf(c, "ALTER SYSTEM SET archive_command");
        int restart = indexOf(c, "rollout restart deploy/postgres");
        assertThat(cmd).as(String.join("\n", c)).isNotNegative();
        assertThat(c.get(cmd)).contains("gzip -c %p").contains("cmp -s").contains(ARCHIVE_DIR + "/%f.gz");
        assertThat(restart).as("재기동이 설정 뒤에 와야 한다").isGreaterThan(cmd);
    }

    @Test
    @DisplayName("🔴 drill — 실습 클러스터(server-node)가 아니면 훈련 DB · base backup 을 만들지 않는다")
    void drillRefusesOutsideTheLab() throws Exception {
        Map<String, String> env = new HashMap<>(Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-wal-archive"));
        env.put("NODES", "node/instance-20260731-2216 node/instance-20261123-1641");
        Run r = run("drill", env);

        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("ALLOW_PROD=1");
        assertThat(kubectlCalls()).noneMatch(l -> l.contains("CREATE DATABASE") || l.contains("pg_basebackup"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 drill — 복구 파드는 primary 의 max_connections 등 다섯 값을 받는다(작으면 WAL 재생이 FATAL)")
    void drillPassesPrimaryHotStandbySettings() throws Exception {
        // 2026-11-29 첫 실습 훈련: primary 는 명령행 -c max_connections=300, 복구 서버는 기본 100 —
        // "recovery aborted because of insufficient parameter settings" 로 첫 WAL 에서 멈췄다
        // [JA] 2026-11-29 最初の実習訓練: primary はコマンドラインの -c max_connections=300、復旧サーバーは既定 100 — 最初の WAL で "insufficient parameter settings" により止まった
        Map<String, String> env = new HashMap<>(Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-wal-archive"));
        env.put("NODES", "node/server-node node/data-node");
        Run r = run("drill", env);
        assertThat(r.code()).as(r.out()).isZero();

        Map<String, Object> pod = new org.yaml.snakeyaml.Yaml().load(Files.readString(tmp.resolve("pod.yaml")));
        Map<String, Object> c = ((List<Map<String, Object>>) ((Map<String, Object>) pod.get("spec")).get("containers")).get(0);
        String hot = ((List<Map<String, Object>>) c.get("env")).stream()
                .filter(e -> "HOT".equals(e.get("name"))).map(e -> (String) e.get("value")).findFirst().orElse("");
        assertThat(hot).contains("max_connections = 300").contains("max_worker_processes = 10")
                .contains("max_wal_senders = 10").contains("max_prepared_transactions = 10").contains("max_locks_per_transaction = 10");
        String args = String.join("\n", (List<String>) c.get("args"));
        assertThat(args).contains("printf '%s' \"$HOT\" >> $D/postgresql.auto.conf");
        assertThat(args.indexOf("$HOT")).as("auto.conf 에 붙인 뒤 서버를 띄운다").isLessThan(args.indexOf("postgres -D $D"));
    }

    @Test
    @DisplayName("🔴 drill — 다른 훈련의 복구 파드가 떠 있으면 훈련 DB · base backup 을 건드리지 않는다")
    void drillRefusesWhileAnotherDrillPodRuns() throws Exception {
        // 2026-12-09 운영: 두 터미널에서 1분 차이로 돌려 서로의 훈련 DB · drill/ 을 지웠다 — 둘 다 실패
        // [JA] 2026-12-09 本番: 二つの端末で 1分差で回し、互いの訓練 DB · drill/ を消した — 両方失敗
        Map<String, String> env = new HashMap<>(Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive"));
        env.put("ALLOW_PROD", "1");
        env.put("DRILL_PODS", "pod/pitr-drill-113537");
        Run r = run("drill", env);

        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("別の時点復旧訓練が実行中").contains("pitr-drill-113537");
        assertThat(kubectlCalls()).noneMatch(l -> l.contains("DATABASE") || l.contains("pg_basebackup") || l.contains("rm -rf"));
    }

    @Test
    @DisplayName("🔴 drill — 훈련 DB 가 이미 있으면(다른 훈련 · 끊긴 훈련) 지우지 않고 멈춘다 — 이름이 잠금")
    void drillRefusesWhenDrillDatabaseExists() throws Exception {
        Map<String, String> env = new HashMap<>(Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive"));
        env.put("ALLOW_PROD", "1");
        env.put("DRILL_DB_EXISTS", "1");
        Run r = run("drill", env);

        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("訓練 DB pitr_drill を作れなかった");
        assertThat(kubectlCalls()).as("남의 훈련 DB 를 지우거나 base backup 을 덮지 않는다")
                .noneMatch(l -> l.contains("DROP DATABASE") || l.contains("pg_basebackup") || l.contains("rm -rf"));
    }

    /** 스크립트의 아카이브 명령을 그대로 꺼내 %p · %f 를 채워 실제 sh 로 돌린다(PostgreSQL 이 하는 것처럼). */
    // [JA] スクリプトのアーカイブコマンドをそのまま取り出し %p · %f を埋めて実際の sh で動かす(PostgreSQL と同じように)。
    private int archive(String template, Path dir, Path segment) throws Exception {
        String cmd = template.replace("$ARCHIVE_DIR", dir.toString())
                .replace("%p", segment.toString()).replace("%f", segment.getFileName().toString());
        Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return p.exitValue();
    }

    @Test
    @DisplayName("🔴 아카이브 명령 — 같은 WAL 재전송은 성공(멈추면 pg_wal 이 디스크를 채운다) · 다른 내용은 실패하고 덮어쓰지 않는다")
    void archiveCommandIsIdempotentAndNeverOverwrites() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
        String script = Files.readString(repoRoot().resolve("ops/29-enable-pitr-in-cluster.sh"));
        Matcher m = Pattern.compile("archive_command_value\\(\\) \\{\\n\\s+echo \"(.*)\"\\n\\}").matcher(script);
        assertThat(m.find()).as("archive_command_value 함수").isTrue();
        String template = m.group(1);

        Path archive = Files.createDirectories(tmp.resolve("archive"));
        Path wal = Files.createDirectories(tmp.resolve("pg_wal")).resolve("000000010000000000000003");
        Files.write(wal, "first".repeat(1000).getBytes(StandardCharsets.UTF_8));

        assertThat(archive(template, archive, wal)).as("첫 전송").isZero();
        assertThat(archive(template, archive, wal)).as("같은 내용 재전송").isZero();

        Files.write(wal, "other".repeat(1000).getBytes(StandardCharsets.UTF_8));
        assertThat(archive(template, archive, wal)).as("다른 내용 — 실패해야 한다").isNotZero();

        Process p = new ProcessBuilder("sh", "-c", "gzip -cd " + archive.resolve(wal.getFileName() + ".gz")).start();
        String kept = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(kept).as("처음 보관본이 그대로").startsWith("firstfirst");
        try (var files = Files.list(archive)) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(n -> n.endsWith(".part"));
        }
    }

    @Test
    @DisplayName("🔴 k8s/90 — 아카이브 경로는 라벨 붙은 PVC(운영은 -l 로 적용) · 정리 CronJob 은 같은 PVC 를 -x .gz 로 · 복구는 gunzip")
    void manifestAndScriptAgree() throws Exception {
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"));
        String script = Files.readString(repoRoot().resolve("ops/29-enable-pitr-in-cluster.sh"));

        assertThat(script).contains("ARCHIVE_DIR=\"${ARCHIVE_DIR:-" + ARCHIVE_DIR + "}\"");
        assertThat(infra).contains("- { name: wal-archive, mountPath: " + ARCHIVE_DIR + " }")
                .contains("- { name: wal-archive, persistentVolumeClaim: { claimName: pg-wal-archive } }");
        // PVC 에 라벨이 없으면 운영의 apply -l 이 PVC 를 만들지 않아 postgres 파드가 Pending 으로 멈춘다
        // [JA] PVC にラベルがないと本番の apply -l が PVC を作らず、postgres Pod が Pending で止まる
        assertThat(infra).containsPattern("name: pg-wal-archive\\n  namespace: postgres\\n  labels: \\{ ecommerce\\.io/infra: postgres \\}");
        assertThat(infra).containsPattern("name: wal-archive-prune\\n  namespace: postgres\\n  labels: \\{ ecommerce\\.io/infra: postgres \\}");
        assertThat(infra).contains("pg_archivecleanup -x .gz").contains("A=" + ARCHIVE_DIR);
        // 실습의 아카이브 PVC 는 테인트가 있는 데이터 노드에 있다 — 정리 CronJob · 복구 파드가 허용하지 않으면 Pending
        // [JA] アーカイブ PVC がテイント付きのデータノードにあると、整理 CronJob · 復旧 Pod が許容しない限り Pending
        String prune = infra.substring(infra.indexOf("name: wal-archive-prune"));
        assertThat(prune.substring(0, prune.indexOf("\n---"))).contains("- { key: ecommerce.io/data, operator: Exists, effect: NoSchedule }");
        assertThat(prune.substring(0, prune.indexOf("\n---"))).contains("- { key: ecommerce.io/db, operator: Exists, effect: NoSchedule }");
        assertThat(script).contains("  tolerations:   # アーカイブ PVC があるノード").contains("    - { key: ecommerce.io/data, operator: Exists, effect: NoSchedule }")
                .contains("    - { key: ecommerce.io/db, operator: Exists, effect: NoSchedule }");
        assertThat(script).contains("restore_command = 'gunzip -c $ARCHIVE_DIR/%f.gz > %p'");
        // 복구 파드는 아카이브 PVC 를 같은 경로에 붙이고 거기서 base backup 을 푼다
        // [JA] 復旧 Pod はアーカイブ PVC を同じパスにマウントし、そこで base backup を展開する
        assertThat(script).contains("- { name: archive, mountPath: $ARCHIVE_DIR, readOnly: true }")
                .contains("tar -xzf $ARCHIVE_DIR/drill/base/base.tar.gz")
                .contains("pg_basebackup -U '$PG_SUPERUSER' -D '$ARCHIVE_DIR/drill/base'");
    }

    @Test
    @DisplayName("🔴 prune — k8s/90 에서 정리 CronJob 하나만 꺼내 claimName 을 주 DB 의 실제 아카이브 PVC 로 적용(DB 노드 전환 뒤 pg-db-wal-archive)")
    void pruneAppliesOnlyCronJobWithLiveClaim() throws Exception {
        Run r = run("prune", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive", "PRUNE_CLAIM", "pg-db-wal-archive"));
        assertThat(r.code()).as(r.out()).isZero();
        String applied = Files.readString(tmp.resolve("pod.yaml"));
        assertThat(applied).contains("kind: CronJob").contains("  name: wal-archive-prune")
                .contains("claimName: pg-db-wal-archive }").doesNotContain("claimName: pg-wal-archive")
                .doesNotContain("kind: Deployment").doesNotContain("kind: PersistentVolumeClaim").doesNotContain("kind: Service")
                .contains("- { key: ecommerce.io/db, operator: Exists, effect: NoSchedule }");
        assertThat(applied.split("\n^kind: ", -1)).hasSize(1);
        assertThat(r.out()).contains("pg-db-wal-archive");
    }

    @Test
    @DisplayName("🔴 prune — 적용 뒤 CronJob 의 claimName 이 다르면 실패 · 아카이브 PVC 가 없으면 적용하지 않음")
    void pruneVerifiesAndRefuses() throws Exception {
        Run r = run("prune", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive", "PRUNE_CLAIM", "pg-wal-archive"));
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("期待 pg-db-wal-archive");
        Files.writeString(calls, "");
        Run none = run("prune", Map.of("MOUNT_VOL", "", "CLAIM", ""));
        assertThat(none.code()).isNotZero();
        assertThat(kubectlCalls()).noneMatch(l -> l.contains("apply -f -"));
    }

    @Test
    @DisplayName("🔴 check — 정리 CronJob 이 다른 PVC 를 보면 실패로 센다(새 아카이브를 아무도 지우지 않는다)")
    void checkFlagsPruneOnOtherPvc() throws Exception {
        Run r = run("check", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive", "PRUNE_CLAIM", "pg-wal-archive"));
        assertThat(r.out()).contains("❌ 整理 CronJob は PVC pg-wal-archive を見ている").contains("ACTION=prune");
        Run same = run("check", Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive", "PRUNE_CLAIM", "pg-db-wal-archive"));
        assertThat(same.out()).contains("✅ 整理 CronJob wal-archive-prune も PVC pg-db-wal-archive");
    }

    @Test
    @DisplayName("🔴 check — 마지막 아카이브가 오래돼도 기다리는 세그먼트(.ready)가 없거나 갓 생긴 것뿐이면 실패가 아니다, 오래된 .ready 가 있으면 실패")
    void checkTellsIdleFromStalled() throws Exception {
        // 2026-12-09 운영: 3,480초 ❌ — 전환 뒤 쓰기 0. 2026-12-11 운영: 3,517초 ❌ — 쓰는 위치가 세그먼트 중간(한가함)이었고,
        // 바로 뒤 채우기의 몰림을 따라잡던 순간(.ready 11개 · 몇 초 뒤 0). 예전 판정(지금 위치의 파일 ≤ 마지막 아카이브)은 둘 다 멈춤으로 봤다.
        // [JA] 2026-12-09 本番: 3,480 秒 ❌ — 切り替え後に書き込み 0。2026-12-11 本番: 3,517 秒 ❌ — 書く位置がセグメントの途中(暇)で、
        //      直後の埋めの集中に追いついている瞬間(.ready 11 個 · 数秒後に 0)。以前の判定(今の位置のファイル ≤ 最後のアーカイブ)は両方を停止と見た。
        Map<String, String> env = new HashMap<>(Map.of("MOUNT_VOL", "wal-archive", "CLAIM", "pg-db-wal-archive",
                "PRUNE_CLAIM", "pg-db-wal-archive", "ARCHIVE_AGE", "3517"));
        env.put("READY", "0 -1");
        Run idle = run("check", env);
        assertThat(idle.out()).contains("✅ 最後のアーカイブ 3517秒前 — 待っているセグメント 0").doesNotContain("止まっている");

        env.put("READY", "11 4");
        Run catchingUp = run("check", env);
        assertThat(catchingUp.out()).contains("✅ アーカイブが追いついている途中 — 待っているセグメント 11個、最も古いもの 4秒").doesNotContain("止まっている");

        env.put("READY", "11 3400");
        Run stalled = run("check", env);
        assertThat(stalled.out()).contains("❌ アーカイブが止まっている可能性がある — 待っているセグメント 11個、最も古いもの 3400秒");
        assertThat(stalled.code()).as(stalled.out()).isNotZero();

        env.put("ARCHIVE_AGE", "120");
        Run fresh = run("check", env);
        assertThat(fresh.out()).contains("✅ 最後のアーカイブ 120 秒前");
    }
}
