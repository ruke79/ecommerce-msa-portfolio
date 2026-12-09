package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/74 — 계획된 주 DB 바꾸기(Ampere → 주 DB 노드, docs/114 §4). 잃는 쓰기 없이: 쓰기 멈춤 → 지연 0 → 옛 주 DB 깨끗이 멈춤 →
 * 새 스탠바이 멈춤 → 같은 이름 postgres 의 템플릿을 DB 노드 · 새 PVC 로 → 승격. 되돌리기는 승격 전까지만.
 * 가짜 kubectl 이 두 postgres 의 상태를 파일로 흉내 낸다.
 * [JA] 計画的な主 DB 交代 — 書き込み停止 → 遅延 0 → 旧主 DB をきれいに停止 → 新スタンバイ停止 → テンプレート変更 → 昇格。戻しは昇格前まで。
 */
@DisplayName("ops/74 — 주 DB 바꾸기: 순서 · 지연 0 · 되돌리기 경계 · 한 번만")
class PgSwitchoverScriptTest {

    @TempDir
    Path tmp;
    Path fake;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /**
     * 상태 파일: nodesel(템플릿이 DB 노드) · p_rec(주 DB 복구 중 t/f) · n_rec · readonly · p_gone · n_gone · n_replicas · dslot · n_deleted.
     * 바꾸는 명령은 순서를 보려고 order.log 에 한 줄씩.
     * [JA] 状態ファイル: nodesel(テンプレートが DB ノード) · p_rec(主 DB リカバリ中 t/f) · n_rec · readonly · p_gone · n_gone · n_replicas · dslot · n_deleted。
     *      変更コマンドは順序を見るため order.log に一行ずつ。
     */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "kubectl $a" >> "$FAKE/kubectl.log"
            f() { [ -e "$FAKE/$1" ]; }
            o() { echo "$1" >> "$FAKE/order.log"; }
            case "$a" in
              *"exec deploy/postgres-db "*)
                f n_gone && { echo "no pod" >&2; exit 1; }
                case "$a" in
                  *"pg_is_in_recovery"*) cat "$FAKE/n_rec" 2>/dev/null || echo t ;;
                  *"from pg_replication_slots"*) f dslot && echo 1; true ;;
                  *"pg_create_physical_replication_slot"*) touch "$FAKE/dslot"; o slot ;;
                  *"pg_last_wal_receive_lsn"*) echo "0/5000100" ;;
                  *"pg_last_wal_replay_lsn"*) echo "${FAKE_REPLAY-0/5000100}" ;;
                  *) echo "unexpected new sql: $a" >&2; exit 1 ;;
                esac ;;
              *"exec deploy/postgres "*)
                f p_gone && { echo "no pod" >&2; exit 1; }
                case "$a" in
                  *"pg_is_in_recovery"*) cat "$FAKE/p_rec" 2>/dev/null || echo f ;;
                  *"ALTER SYSTEM SET default_transaction_read_only"*) touch "$FAKE/readonly"; o freeze ;;
                  *"ALTER SYSTEM RESET default_transaction_read_only"*) rm -f "$FAKE/readonly"; o unfreeze ;;
                  *"pg_reload_conf"*) echo t ;;
                  *"show default_transaction_read_only"*) if f readonly && ! f nodesel; then echo on; else echo off; fi ;;
                  *"count(pg_terminate_backend"*) o terminate; echo 0 ;;
                  *"from pg_stat_activity"*) echo "${FAKE_WRITERS-0}" ;;
                  *"CHECKPOINT"*) echo CHECKPOINT ;;
                  *"pg_current_wal_lsn()"*) echo "0/5000000" ;;
                  *"replay_lsn >="*) echo "${FAKE_CAUGHT-true}" ;;
                  *"select state from pg_stat_replication"*) echo "${FAKE_REPL-streaming}" ;;
                  *"select state ||"*) echo "streaming,0" ;;
                  *"pg_promote"*) echo f > "$FAKE/p_rec"; o promote; echo t ;;
                  *"active::text from pg_replication_slots"*) echo "${FAKE_SLOT_ACTIVE-true}" ;;
                  *) echo "unexpected sql: $a" >&2; exit 1 ;;
                esac ;;
              *"get deploy postgres -o jsonpath={.spec.template.spec.nodeSelector"*) f nodesel && echo true; true ;;
              *"get svc postgres -o jsonpath={.spec.selector.app}"*) echo "${FAKE_SVC-postgres}" ;;
              *"get deploy postgres -o jsonpath={.status.readyReplicas}"*) f p_gone && echo 0 || echo 1 ;;
              *"get deploy postgres -o jsonpath={.spec.replicas}"*) f p_gone && echo 0 || echo 1 ;;
              *"get deploy postgres-db -o jsonpath={.spec.replicas}"*) cat "$FAKE/n_replicas" 2>/dev/null || echo 1 ;;
              *"get deploy postgres -o json"*) echo '{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"postgres","resourceVersion":"42","uid":"u"},"spec":{"replicas":1,"template":{"spec":{"nodeSelector":{"ecommerce.io/data":"true"},"containers":[{"name":"postgres","args":["-c","max_connections=300","-c","shared_buffers=1GB","-c","work_mem=16MB"]}]}}},"status":{"readyReplicas":1}}' ;;
              *"get deploy postgres-standby"*) [ -z "${FAKE_NO_DATA_STANDBY:-}" ] ;;
              *"get deploy postgres-db"*) f n_deleted && exit 1; true ;;
              *"get nodes -l ecommerce.io/db=true --no-headers"*) printf '%s\\n' "${FAKE_DB_NODE-db-node Ready <none> 1d v1.30}" ;;
              *"get pods -l app=postgres-db --no-headers"*) f n_gone || echo "postgres-db-x 1/1 Running" ;;
              *"get pods -l app=postgres --no-headers"*)
                f p_gone || echo "postgres-x 1/1 Running"
                # 예전에 죽은 잔해 — phase 로 거르지 않으면 늘 남는다(2026-12-07 실습)
                if [ -n "${FAKE_OLD_ERROR_POD:-}" ]; then case "$a" in *"status.phase!=Failed"*) ;; *) echo "postgres-old 0/1 Error" ;; esac; fi ;;
              *"scale deploy/postgres --replicas=0"*) touch "$FAKE/p_gone"; o stop-old ;;
              *"scale deploy/postgres --replicas=1"*) rm -f "$FAKE/p_gone"; o start-old ;;
              *"scale deploy/postgres-db --replicas=0"*) touch "$FAKE/n_gone"; echo 0 > "$FAKE/n_replicas"; o stop-new ;;
              *"scale deploy/postgres-db --replicas=1"*) rm -f "$FAKE/n_gone"; echo 1 > "$FAKE/n_replicas"; o start-new ;;
              *"patch deploy postgres --type json -p "*)
                printf '%s' "${a#*-p }" > "$FAKE/nodesel.json"
                case "$a" in *'"path":"/spec/template/spec/nodeSelector","value":{"ecommerce.io/db":"true"}'*) touch "$FAKE/nodesel" ;; esac; o nodesel ;;
              *"patch deploy postgres --type strategic -p "*)
                printf '%s' "${a#*-p }" > "$FAKE/patch.json"
                # 운영 k3s v1.30 처럼: 맵 안의 "$patch": "replace" 는 함께 넣은 키까지 지운다(2026-12-08) — nodeSelector 가 빈다
                case "$a" in *'"$patch": "replace"'*|*'"$patch":"replace"'*) rm -f "$FAKE/nodesel" ;; esac
                echo t > "$FAKE/p_rec"; rm -f "$FAKE/p_gone"; o patch ;;
              *"replace -f -"*) cat > "$FAKE/replaced.json"; rm -f "$FAKE/nodesel" "$FAKE/p_gone"; echo f > "$FAKE/p_rec"; o replace ;;
              *"rollout status deploy/postgres "*) echo ok ;;
              *"delete deploy postgres-db"*) touch "$FAKE/n_deleted"; o delete-new ;;
              # 새 모양 매니페스트 — 그리기는 진짜 kubectl(REAL_KUBECTL) 또는 render.yaml, diff 의 답은 FAKE_DIFF_RC
              *"kustomize "*) if [ -n "${REAL_KUBECTL:-}" ]; then exec "$REAL_KUBECTL" "$@"; fi; cat "$FAKE/render.yaml" ;;
              *"diff -l ecommerce.io/infra=postgres -f "*) o diff; exit "${FAKE_DIFF_RC-0}" ;;
              *"apply -l ecommerce.io/infra=postgres -f "*) o apply-manifest ;;
              *) echo "unexpected: $a" >&2; exit 1 ;;
            esac
            """;

    private record Run(int code, String out) { }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/flock")), "bash · flock 이 없다");
        fake = Files.createDirectories(tmp.resolve("fake"));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, FAKE_KUBECTL);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwx------"));
    }

    private Run run(String action, Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/74-pg-switchover.sh").toString(), action)
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()));
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", fake.toString());
        pb.environment().put("LOCK_FILE", tmp.resolve("sw.lock").toString());
        pb.environment().put("STATE_DIR", tmp.resolve("state").toString());
        pb.environment().put("YES", "1");
        pb.environment().put("SETTLE", "0");
        pb.environment().put("NOW_HOUR", "12");
        pb.environment().put("LAG_WAIT", "4");
        pb.environment().put("FREEZE_WAIT", "4");
        pb.environment().put("STOP_WAIT", "4");
        pb.environment().remove("FORCE");
        pb.environment().remove("ALLOW_BACKUP_WINDOW");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(90, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private Run run(String action) throws Exception {
        return run(action, Map.of());
    }

    private String file(String name) throws Exception {
        Path f = fake.resolve(name);
        return Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : "";
    }

    @Test
    @DisplayName("🔴 run — 쓰기 멈춤 → 슬롯 → 옛 주 DB 멈춤 → 새 스탠바이 멈춤 → 템플릿 → 승격 순서, 두 번째는 할 것 없음")
    void runInOrderThenNothing() throws Exception {
        Run r = run("run");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").lines().toList()).containsExactly("freeze", "slot", "stop-old", "stop-new", "nodesel", "patch", "promote");
        assertThat(Files.exists(tmp.resolve("state/postgres-before.json"))).as("되돌리기의 기준").isTrue();
        String patch = file("patch.json").replace(" ", "");
        assertThat(file("nodesel.json").replace(" ", "")).as("nodeSelector 는 JSON 패치로 맵 통째로")
                .contains("\"op\":\"add\"", "\"path\":\"/spec/template/spec/nodeSelector\"", "\"value\":{\"ecommerce.io/db\":\"true\"}");
        assertThat(patch).contains("\"claimName\":\"pg-db-data\"", "\"claimName\":\"pg-db-wal-archive\"",
                "shared_buffers=4GB", "\"memory\":\"12Gi\"", "\"key\":\"ecommerce.io/db\"");
        // 지금 템플릿의 다른 인자는 지킨다 · 두 값만 바꾼다 · 옛 노드 조건은 통째로 버린다(2026-12-07 실습 리허설 준비)
        // [JA] 今のテンプレートの他の引数は守る · 二つの値だけ変える · 古いノード条件は丸ごと捨てる(2026-12-07 実習リハーサル準備)
        assertThat(patch).contains("max_connections=300", "work_mem=16MB")
                .doesNotContain("shared_buffers=1GB").doesNotContain("$patch").doesNotContain("nodeSelector").doesNotContain("ecommerce.io/data");
        assertThat(r.out()).contains("ops/29", "finish");

        Files.delete(fake.resolve("order.log"));
        Run again = run("run");
        assertThat(again.code()).as(again.out()).isZero();
        assertThat(again.out()).contains("既に替えた");
        assertThat(file("order.log")).isEmpty();
    }

    @Test
    @DisplayName("🔴 새 스탠바이가 따라오지 못하면 쓰기를 다시 열고 아무것도 옮기지 않는다")
    void lagAbortsAndUnfreezes() throws Exception {
        Run r = run("run", Map.of("FAKE_CAUGHT", "false"));
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("追いつけなかった");
        assertThat(file("order.log").lines().toList()).containsExactly("freeze", "unfreeze");
    }

    @Test
    @DisplayName("🔴 옛 주 DB 를 멈춘 뒤 새 쪽의 받은 위치 ≠ 재생 위치면 템플릿을 바꾸지 않는다")
    void replayMustEqualReceiveBeforePatch() throws Exception {
        Run r = run("run", Map.of("FAKE_REPLAY", "0/4FFFF00"));
        assertThat(r.code()).isNotZero();
        assertThat(file("order.log")).doesNotContain("patch").doesNotContain("promote");
    }

    @Test
    @DisplayName("시작 조건 — Service 가 app=postgres 가 아니거나 · 복제가 streaming 이 아니거나 · 백업 창이면 쓰기를 멈추지 않는다")
    @SuppressWarnings("unchecked")
    void preconditionsBeforeFreeze() throws Exception {
        Map<String, String>[] cases = new Map[] {
            Map.of("FAKE_SVC", "postgres-standby"), Map.of("FAKE_REPL", "catchup"), Map.of("NOW_HOUR", "03"), Map.of("FAKE_DB_NODE", "")
        };
        for (Map<String, String> env : cases) {
            Run r = run("run", env);
            assertThat(r.code()).as(env + "\n" + r.out()).isNotZero();
            assertThat(file("order.log")).as(env.toString()).isEmpty();
        }
    }

    @Test
    @DisplayName("🔴 rollback(승격 전) — 저장한 템플릿을 resourceVersion 없이 덮고 · 쓰기를 열고 · 새 스탠바이를 다시 1")
    void rollbackBeforePromote() throws Exception {
        // run 이 템플릿까지 바꾼 뒤 멈춘 상태를 만든다: 승격 확인에서 끊는다
        // [JA] run がテンプレートまで変えてから止まった状態を作る: 昇格確認で切る
        Run partial = run("run", Map.of("FAKE_REPLAY", "0/5000100"));
        assertThat(partial.code()).isZero();
        // 승격 전 상태로 되돌려 놓는다(가짜) — 템플릿은 DB 노드 · 복구 중
        // [JA] 昇格前の状態に戻しておく(偽物) — テンプレートは DB ノード · リカバリ中
        Files.writeString(fake.resolve("p_rec"), "t\n");
        Files.delete(fake.resolve("order.log"));
        Run r = run("rollback");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").lines().toList()).containsExactly("stop-old", "replace", "unfreeze", "start-new");
        assertThat(file("replaced.json")).contains("\"name\": \"postgres\"").doesNotContain("resourceVersion").doesNotContain("status");
        assertThat(Files.exists(tmp.resolve("state/postgres-before.json"))).as("다음 run 이 옛 판을 다시 쓰지 않게 치운다").isFalse();
    }

    @Test
    @DisplayName("🔴 rollback(승격 뒤) — 그 뒤의 쓰기를 잃으니 거절(FORCE=1 만)")
    void rollbackAfterPromoteRefused() throws Exception {
        assertThat(run("run").code()).isZero();
        Files.delete(fake.resolve("order.log"));
        Run r = run("rollback");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("既に昇格した");
        assertThat(file("order.log")).isEmpty();
    }

    @Test
    @DisplayName("rollback(쓰기 멈춤 뒤 · 템플릿 전) — 옛 주 DB 를 다시 1 · 쓰기 열기")
    void rollbackBeforePatch() throws Exception {
        Files.createFile(fake.resolve("p_gone"));
        Files.createFile(fake.resolve("readonly"));
        Map<String, String> env = new HashMap<>();
        Run r = run("rollback", env);
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").lines().toList()).containsExactly("start-old", "unfreeze");
    }

    @Test
    @DisplayName("finish — 데이터 노드 스탠바이 슬롯 active 확인 · postgres-db Deployment 만 지운다(PVC 는 주 DB 의 데이터)")
    void finishDeletesOnlyTheDeployment() throws Exception {
        assertThat(run("finish").code()).as("run 전에는 거절").isNotZero();
        assertThat(run("run").code()).isZero();
        Files.delete(fake.resolve("order.log"));
        Run r = run("finish");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").lines().toList()).containsExactly("delete-new");
        assertThat(file("kubectl.log")).doesNotContain("delete pvc").doesNotContain("delete -f");
    }

    @Test
    @DisplayName("데이터 노드 스탠바이가 없으면 새 쪽에 슬롯을 만들지 않는다 — 아무도 쓰지 않는 슬롯은 WAL 을 끝없이 붙잡는다")
    void noDataStandbyNoSlot() throws Exception {
        Run r = run("run", Map.of("FAKE_NO_DATA_STANDBY", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log").lines().toList()).containsExactly("freeze", "stop-old", "stop-new", "nodesel", "patch", "promote");
        assertThat(run("finish", Map.of("FAKE_NO_DATA_STANDBY", "1")).code()).isZero();
    }

    @Test
    @DisplayName("🔴 예전에 죽은 Error 파드가 남아 있어도 옛 주 DB 가 멈춘 것을 안다(2026-12-07 실습 리허설 — 쓰기를 멈춘 채 3분 기다리다 끊겼다)")
    void staleErrorPodsDoNotBlockTheStop() throws Exception {
        Run r = run("run", Map.of("FAKE_OLD_ERROR_POD", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).contains("promote");
    }

    // ---------------------------------------------------------------- 새 모양 매니페스트(k8s/90 + k8s-overlays/postgres-db-node)
    // [JA] 新しい形のマニフェスト(k8s/90 + k8s-overlays/postgres-db-node)

    private static final String NEW_SHAPE = "claimName: pg-db-data\nclaimName: pg-db-wal-archive\necommerce.io/db: \"true\"\n";

    private static String scriptDefault(String script, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(name + "=\"\\$\\{" + name + ":-([^}]*)\\}\"").matcher(script);
        assertThat(m.find()).as(name + " 기본값").isTrue();
        return m.group(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 덧씌우기 postgres-db-node 의 값 = ops/74 가 전환 때 넣는 값(노드 · PVC · 버퍼 · 메모리 · cpu · /dev/shm), 정리 CronJob 도 새 아카이브")
    void overlayMatchesSwitchoverDefaults() throws Exception {
        String script = Files.readString(repoRoot().resolve("ops/74-pg-switchover.sh"));
        Path dir = repoRoot().resolve("k8s-overlays/postgres-db-node");
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> dep = yaml.load(Files.readString(dir.resolve("patch-postgres.yaml")));
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) dep.get("spec")).get("template")).get("spec");
        String label = scriptDefault(script, "DB_LABEL");
        assertThat((Map<String, Object>) spec.get("nodeSelector")).containsEntry(label, "true");
        assertThat((List<Map<String, Object>>) spec.get("tolerations")).singleElement()
                .satisfies(t -> assertThat(t).containsEntry("key", label).containsEntry("value", "true").containsEntry("effect", "NoSchedule"));
        Map<String, Object> c = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((List<String>) c.get("args")).contains("shared_buffers=" + scriptDefault(script, "SB"),
                "effective_cache_size=" + scriptDefault(script, "ECS"));
        Map<String, Map<String, Object>> res = (Map<String, Map<String, Object>>) c.get("resources");
        assertThat(res.get("requests")).containsEntry("memory", scriptDefault(script, "MEM_REQ"));
        assertThat(script).contains("\"requests\": {\"cpu\": \"" + res.get("requests").get("cpu") + "\"");
        assertThat(res.get("limits")).containsEntry("memory", scriptDefault(script, "MEM_LIMIT"));
        String vols = spec.get("volumes").toString();
        assertThat(vols).contains("claimName=" + scriptDefault(script, "NEW_PVC"))
                .contains("claimName=" + scriptDefault(script, "NEW_ARCHIVE_PVC")).contains("sizeLimit=1Gi");
        assertThat(script).contains("\"sizeLimit\": \"1Gi\"");
        assertThat(Files.readString(dir.resolve("patch-wal-archive-prune.yaml")))
                .contains("claimName: " + scriptDefault(script, "NEW_ARCHIVE_PVC") + " }");
        // k8s/90 의 postgres 네임스페이스 PVC(옛 자리)는 모두 덧씌우기가 뺀다
        // [JA] k8s/90 の postgres ネームスペース PVC(古い場所)はすべてオーバーレイが外す
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"));
        for (String old : List.of("pg-data", "pg-wal-archive")) {
            assertThat(infra).contains("name: " + old + "\n");
            assertThat(dir.resolve("patch-delete-" + old + ".yaml")).content().contains("$patch: delete").contains("name: " + old + "\n");
        }
    }

    @Test
    @DisplayName("render — 진짜 kustomize 로 그리면 주 DB 는 DB 노드 · 새 PVC, 옛 PVC 는 없다(kubectl 이 있을 때)")
    void renderWithRealKustomize() throws Exception {
        Path real = java.util.stream.Stream.of(System.getenv("PATH").split(":")).map(d -> Path.of(d, "kubectl"))
                .filter(Files::isExecutable).findFirst().orElse(null);
        assumeTrue(real != null, "kubectl 이 없다");
        Run r = run("render", Map.of("REAL_KUBECTL", real.toString()));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("claimName: pg-db-data").contains("claimName: pg-db-wal-archive")
                .contains("ecommerce.io/db: \"true\"").contains("shared_buffers=4GB")
                .doesNotContain("claimName: pg-data\n").doesNotContain("claimName: pg-wal-archive\n").doesNotContain("name: pg-data\n");
    }

    @Test
    @DisplayName("🔴 apply-manifest — 전환 전(주 DB 가 DB 노드에 없다)이면 그리지도 적용하지도 않는다 — 빈 PVC 로 뜬다")
    void applyManifestRefusesBeforeSwitchover() throws Exception {
        Files.writeString(fake.resolve("render.yaml"), NEW_SHAPE);
        Run r = run("apply-manifest", Map.of("FAKE_DIFF_RC", "1"));
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("切替前");
        assertThat(file("order.log")).doesNotContain("apply-manifest").doesNotContain("diff");
    }

    @Test
    @DisplayName("🔴 diff · apply-manifest — 그린 결과가 옛 PVC(pg-data)를 물면 적용하지 않는다")
    void renderedOldPvcIsRefused() throws Exception {
        Files.writeString(fake.resolve("nodesel"), "");
        Files.writeString(fake.resolve("render.yaml"), NEW_SHAPE + "claimName: pg-data\n");
        Run r = run("apply-manifest", Map.of("FAKE_DIFF_RC", "1"));
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("旧 PVC");
        assertThat(file("order.log")).doesNotContain("apply-manifest");
    }

    @Test
    @DisplayName("apply-manifest — 승격 뒤 · 차이가 있을 때만 ecommerce.io/infra=postgres 만 적용, 차이가 없으면 적용하지 않는다")
    void applyManifestOnlyWhenDiffers() throws Exception {
        Files.writeString(fake.resolve("nodesel"), "");
        Files.writeString(fake.resolve("render.yaml"), NEW_SHAPE);
        Run same = run("apply-manifest", Map.of("FAKE_DIFF_RC", "0"));
        assertThat(same.code()).as(same.out()).isZero();
        assertThat(same.out()).contains("適用するものがない");
        assertThat(file("order.log")).doesNotContain("apply-manifest");

        Run differs = run("apply-manifest", Map.of("FAKE_DIFF_RC", "1"));
        assertThat(differs.code()).as(differs.out()).isZero();
        assertThat(file("order.log")).contains("apply-manifest");
        assertThat(file("kubectl.log")).contains("apply -l ecommerce.io/infra=postgres -f ");
    }
}
