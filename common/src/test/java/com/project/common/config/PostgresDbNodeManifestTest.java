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
}
