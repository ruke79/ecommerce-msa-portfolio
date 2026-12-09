package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 주 DB 노드의 스탠바이(k8s/92) ↔ 전환 스크립트(ops/74) — 둘이 같은 이름 · 같은 값을 써야 전환이 맞는다.
 *
 * <p>ops/74 는 Deployment postgres 의 템플릿을 이 파일의 PVC · 노드 · 메모리로 바꾼다. PVC 이름이 어긋나면 새 주 DB 가 빈 PVC 로
 * 뜨고(initdb — 데이터 0), 메모리가 어긋나면 전환 순간 상한이 달라진다. 라벨이 postgres Service 와 겹치면 앱의 쓰기가 스탠바이로 간다.
 * [JA] k8s/92 と ops/74 が同じ名前 · 値を使うこと。PVC 名がずれると新しい主 DB が空の PVC で起動する(データ 0)。
 */
@DisplayName("주 DB 노드 스탠바이(k8s/92) ↔ 전환(ops/74) — 같은 PVC · 노드 · 메모리 · 슬롯")
class PostgresDbNodeManifestTest {

    private static final String MANIFEST = "k8s/92-postgres-db-node.yaml";

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String path) throws IOException {
        return Files.readString(repoRoot().resolve(path), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> find(String yaml, String kind, String name) {
        for (Object doc : new Yaml().loadAll(yaml)) {
            if (doc instanceof Map<?, ?> m && kind.equals(m.get("kind"))
                    && name.equals(((Map<String, Object>) m.get("metadata")).get("name"))) {
                return (Map<String, Object>) m;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> podSpec() throws IOException {
        Map<String, Object> d = find(read(MANIFEST), "Deployment", "postgres-db");
        assertThat(d).isNotNull();
        return (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) d.get("spec")).get("template")).get("spec");
    }

    /** ops/74 의 기본값 — `NAME="${NAME:-값}"` */
    // [JA] ops/74 のデフォルト値 — `NAME="${NAME:-値}"`
    private static String scriptDefault(String name) throws IOException {
        Matcher m = Pattern.compile("(?m)^" + name + "=\"\\$\\{" + name + ":-([^}]*)}\"").matcher(read("ops/74-pg-switchover.sh"));
        assertThat(m.find()).as("ops/74 의 " + name + " 기본값").isTrue();
        return m.group(1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> container(Map<String, Object> spec) {
        return ((List<Map<String, Object>>) spec.get("containers")).get(0);
    }

    @Test
    @DisplayName("🔴 PVC 두 이름이 ops/74 가 Deployment postgres 에 넣는 이름과 같다 — 다르면 새 주 DB 가 빈 PVC 로 뜬다")
    void pvcNamesMatchTheSwitchover() throws IOException {
        String yaml = read(MANIFEST);
        assertThat(find(yaml, "PersistentVolumeClaim", scriptDefault("NEW_PVC"))).isNotNull();
        assertThat(find(yaml, "PersistentVolumeClaim", scriptDefault("NEW_ARCHIVE_PVC"))).isNotNull();
        assertThat(yaml).contains("claimName: " + scriptDefault("NEW_PVC"));
        assertThat(scriptDefault("NEW")).isEqualTo("postgres-db");
    }

    @Test
    @DisplayName("🔴 라벨 app=postgres-db — postgres Service(app=postgres)와 겹치지 않는다 · DB 노드에만 · Recreate")
    @SuppressWarnings("unchecked")
    void ownLabelAndDbNodeOnly() throws IOException {
        Map<String, Object> d = find(read(MANIFEST), "Deployment", "postgres-db");
        Map<String, Object> spec = (Map<String, Object>) d.get("spec");
        assertThat(((Map<String, Object>) spec.get("strategy")).get("type")).isEqualTo("Recreate");
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec.get("template"))
                .get("metadata")).get("labels");
        assertThat(labels).containsEntry("app", "postgres-db").doesNotContainEntry("app", "postgres");
        Map<String, Object> pod = podSpec();
        assertThat((Map<String, Object>) pod.get("nodeSelector")).containsEntry(scriptDefault("DB_LABEL"), "true");
        assertThat(pod.get("tolerations").toString()).contains("key=" + scriptDefault("DB_LABEL")).contains("NoSchedule");
        assertThat(read(MANIFEST)).doesNotContain("ecommerce.io/data");
    }

    @Test
    @DisplayName("메모리 · shared_buffers 가 ops/74 의 전환 뒤 값과 같다 — 스탠바이 때 이미 그 크기로 뜨는지 본다")
    @SuppressWarnings("unchecked")
    void memoryMatchesTheSwitchover() throws IOException {
        Map<String, Object> c = container(podSpec());
        Map<String, Object> res = (Map<String, Object>) c.get("resources");
        assertThat(((Map<String, Object>) res.get("limits")).get("memory")).isEqualTo(scriptDefault("MEM_LIMIT"));
        assertThat(((Map<String, Object>) res.get("requests")).get("memory")).isEqualTo(scriptDefault("MEM_REQ"));
        assertThat((List<String>) c.get("args")).contains("shared_buffers=" + scriptDefault("SB"), "effective_cache_size=" + scriptDefault("ECS"));
    }

    @Test
    @DisplayName("슬롯 · application_name 이 받기 · 스트리밍 · ops/65 TARGET=db · ops/74 에서 같다")
    void slotAndAppNameAgree() throws IOException {
        String yaml = read(MANIFEST);
        String ops65 = read("ops/65-pg-standby.sh");
        assertThat(yaml).contains("{ name: SLOT, value: standby_db }", "primary_slot_name=standby_db", "application_name=standby-db");
        assertThat(ops65).contains("SLOT=\"${SLOT:-standby_db}\"", "APP_NAME=\"${APP_NAME:-standby-db}\"", "PVC=\"${PVC:-pg-db-data}\"",
                "k8s/92-postgres-db-node.yaml");
        assertThat(scriptDefault("NEW_APP")).isEqualTo("standby-db");
    }

    @Test
    @DisplayName("이미지가 primary 와 같다 · 비밀번호는 passfile(메모리) — -R 없음 · kustomization 밖")
    void sameImageNoPasswordOnDiskOutsideKustomization() throws IOException {
        String yaml = read(MANIFEST);
        Matcher m = Pattern.compile("image: (mirror\\.gcr\\.io/postgres:\\S+)").matcher(read("k8s/90-dev-infra.yaml"));
        assertThat(m.find()).isTrue();
        assertThat(yaml).contains("image: " + m.group(1)).doesNotContain("pg_basebackup -R").doesNotContain("password=");
        assertThat(read("k8s/kustomization.yaml")).doesNotContain("92-postgres-db-node");
    }
    /** 받기 initContainer 의 스크립트 — PGDATA 를 시험 디렉터리로, pg_basebackup 은 부르면 실패하는 가짜로 바꿔 sh 로 돌린다. */
    // [JA] 受け取り initContainer のスクリプト — PGDATA を試験ディレクトリに、pg_basebackup は呼ぶと失敗する偽物に差し替えて sh で回す。
    @SuppressWarnings("unchecked")
    private static Process runBasebackupInit(String manifest, Path pgdata) throws IOException {
        Map<String, Object> d = null;
        for (Object doc : new Yaml().loadAll(read(manifest))) {
            if (doc instanceof Map<?, ?> m && "Deployment".equals(m.get("kind"))) {
                d = (Map<String, Object>) m;
            }
        }
        assertThat(d).as(manifest).isNotNull();
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) d.get("spec")).get("template")).get("spec");
        String script = null;
        for (Map<String, Object> c : (List<Map<String, Object>>) spec.get("initContainers")) {
            if ("basebackup".equals(c.get("name"))) {
                script = ((List<String>) c.get("args")).get(0);
            }
        }
        assertThat(script).as(manifest + " 의 basebackup").isNotNull().contains("D=/var/lib/postgresql/data");
        script = script.replace("D=/var/lib/postgresql/data", "D='" + pgdata + "'")
                .replace("su-exec postgres ", "")
                .replace("chown postgres:postgres", "true");
        String fake = "pg_basebackup() { echo CALLED_BASEBACKUP; exit 9; }\nSLOT=s\n";
        return new ProcessBuilder("sh", "-c", fake + script).redirectErrorStream(true).start();
    }

    @Test
    @DisplayName("🔴 받다가 끊긴 PGDATA(PG_VERSION 만 있고 global/pg_control 없음)는 건너뛰지 않고 멈춘다 — 끝까지 받은 것만 건너뛴다(k8s/91 · 92)")
    void interruptedBasebackupIsNotSkipped() throws Exception {
        // 2026-12-07 운영: 끊긴 받기를 PG_VERSION 만 보고 '이미 받음' — 본 컨테이너가 postgresql.conf 없이 10시간 CrashLoopBackOff
        // [JA] 2026-12-07 本番: 途切れた受け取りを PG_VERSION だけ見て『受け取り済み』— 本体コンテナが postgresql.conf なしで 10時間 CrashLoopBackOff
        for (String manifest : List.of("k8s/91-postgres-standby.yaml", MANIFEST)) {
            Path partial = Files.createTempDirectory("pgdata-partial");
            Files.writeString(partial.resolve("PG_VERSION"), "16\n");
            Process p = runBasebackupInit(manifest, partial);
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as(manifest + " 끊긴 데이터: " + out).isEqualTo(1);
            assertThat(out).contains("받다가 끊긴 데이터").doesNotContain("건너뛴다").doesNotContain("CALLED_BASEBACKUP");
            assertThat(partial.resolve("PG_VERSION")).as("지우지 않는다").exists();

            Path complete = Files.createTempDirectory("pgdata-complete");
            Files.writeString(complete.resolve("PG_VERSION"), "16\n");
            Files.createDirectories(complete.resolve("global"));
            Files.write(complete.resolve("global/pg_control"), new byte[] {1, 2, 3});
            p = runBasebackupInit(manifest, complete);
            out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as(manifest + " 끝까지 받은 데이터: " + out).isZero();
            assertThat(out).contains("건너뛴다").doesNotContain("CALLED_BASEBACKUP");
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 첫 받기가 끝까지 간다 — 받기 컨테이너 상한 ≥ 1Gi · 진행 기한 ≥ ops/65 APPLY_TIMEOUT(k8s/91 · 92)")
    void basebackupHasRoomAndTime() throws IOException {
        // 2026-12-07 운영 db-node: 256Mi 에서 받기가 두 번 끊겼고(받는 쪽 프로세스가 죽음), 기본 진행 기한 600초에 apply 의 기다림도 끝났다
        // [JA] 2026-12-07 本番 db-node: 256Mi で受け取りが二度途切れ(受け取り側プロセスが死んだ)、デフォルトの進行期限 600秒で apply の待ちも終わった
        Matcher t = Pattern.compile("APPLY_TIMEOUT=\"\\$\\{APPLY_TIMEOUT:-(\\d+)s}\"").matcher(read("ops/65-pg-standby.sh"));
        assertThat(t.find()).isTrue();
        int applyTimeout = Integer.parseInt(t.group(1));
        for (String manifest : List.of("k8s/91-postgres-standby.yaml", MANIFEST)) {
            for (Object doc : new Yaml().loadAll(read(manifest))) {
                if (!(doc instanceof Map<?, ?> m) || !"Deployment".equals(m.get("kind"))) {
                    continue;
                }
                Map<String, Object> spec = (Map<String, Object>) m.get("spec");
                assertThat(spec.get("progressDeadlineSeconds")).as(manifest + " progressDeadlineSeconds").isInstanceOf(Integer.class);
                assertThat((Integer) spec.get("progressDeadlineSeconds")).as(manifest).isGreaterThanOrEqualTo(applyTimeout);
                Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) spec.get("template")).get("spec");
                for (Map<String, Object> c : (List<Map<String, Object>>) pod.get("initContainers")) {
                    if ("basebackup".equals(c.get("name"))) {
                        String limit = (String) ((Map<String, Object>) ((Map<String, Object>) c.get("resources")).get("limits")).get("memory");
                        assertThat(limit).as(manifest + " basebackup 상한").matches("([1-9]\\d*)Gi");
                    }
                }
            }
        }
    }
}
