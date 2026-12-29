package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/75 — 공용 Redis 를 Sentinel 셋 뒤로(docs/119 §6). 가짜 kubectl 이 옛 redis · redis-ha-a-0 · redis-ha-s-0 · Sentinel 의 상태를
 * 파일로 흉내 낸다. 보는 것: 전환 순서(쓰기 멈춤 → 따라잡음 → 새 주 · 표지 → 옛 것 후보 제외 · 복제 → 풂), 못 따라잡으면 아무것도
 * 바꾸지 않음, 전환 뒤 seed 거절, 되돌림은 Sentinel 을 먼저 0, 잠깐의 '주 둘' 은 기다리고 오래가면 멈춤, failback 은 옛 주가 복제가
 * 될 때까지. 실제 Redis 로는 2026-12-16 실습 클러스터에서 같은 순서를 돌렸다(docs/119 §10).
 * [JA] ops/75 — 偽の kubectl が三つの Redis と Sentinel の状態をファイルで真似る。切り替え順序 · 追いつかなければ何も変えない ·
 *      切り替え後の seed 拒否 · 戻しは Sentinel を先に 0 · 一時的な「主が二つ」は待ち、長引けば止まる。
 */
@DisplayName("ops/75 — Redis Sentinel 전환: 순서 · 잃는 쓰기 없음 · 되돌림 · 갈라짐에서 멈춤")
class RedisSentinelScriptTest {

    @TempDir
    Path tmp;
    Path fake;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /**
     * 상태 파일(없으면 기본값): old_role(master) · old_host · old_off(100) · old_prio(100) · a_role(master) · a_host · a_off · a_mark ·
     * s_role(master) · s_host · s_mark · s_demote(failover 뒤 s 가 복제가 되기까지 INFO 횟수) · split_for(그 횟수만큼 s 를 표지 있는 주로) ·
     * sent_a(2) · sent_s(1) · old_gone(있으면 옛 redis 0 레플리카). 바꾸는 명령은 order.log 에 한 줄씩.
     * [JA] 状態ファイル(なければ既定値) — old_gone があれば旧 redis は 0 レプリカ。変更系のコマンドは order.log に一行ずつ。
     */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "kubectl $a" >> "$FAKE/kubectl.log"
            v() { cat "$FAKE/$1" 2>/dev/null || echo "$2"; }
            put() { echo "$2" > "$FAKE/$1"; }
            o() { echo "$1" >> "$FAKE/order.log"; }
            OLDH=redis.redis.svc.cluster.local
            AH=redis-ha-a-0.redis-ha.redis.svc.cluster.local
            SH=redis-ha-s-0.redis-ha.redis.svc.cluster.local
            # 잠깐의 갈라짐 — s 가 그 횟수만큼 표지 있는 주로 보인다
            split_tick() { local n; n="$(v split_for 0)"; if [ "$n" -gt 0 ]; then put split_for $((n - 1)); return 0; fi; return 1; }
            info() {   # info <role> <host> <link> <off>
              echo "# Replication"; echo "role:$1"
              [ "$1" = slave ] && { echo "master_host:$2"; echo "master_link_status:$3"; echo "slave_repl_offset:$4"; }
              echo "master_repl_offset:$4"; echo "connected_slaves:1"
            }
            cmd="${a#* rc }"
            # 옛 redis 가 0 레플리카 — exec 가 실패한다 / [JA] 旧 redis が 0 レプリカ — exec が失敗する
            case "$a" in *"exec deploy/redis "*) [ -e "$FAKE/old_gone" ] && { echo "error: no running pods" >&2; exit 1; } ;; esac
            case "$a" in
              *"get pod redis-sentinel-"*)
                case "$a" in *"redis-sentinel-a-"*) n="$(v sent_a 2)" ;; *) n="$(v sent_s 1)" ;; esac
                [ "$n" -gt 0 ] && echo Running; true ;;
              *"get pod redis-ha-"*) [ -e "$FAKE/no_ha" ] || echo Running ;;
              *"get pods -o jsonpath="*) v pod_ips '' ;;
              *"get sts redis-sentinel-a -o jsonpath={.spec.replicas}"*) v sent_a 2 ;;
              *"get sts redis-sentinel-s -o jsonpath={.spec.replicas}"*) v sent_s 1 ;;
              *"scale sts/redis-sentinel-a sts/redis-sentinel-s --replicas=0"*) put sent_a 0; put sent_s 0; o sentinels-0 ;;
              *"scale sts/redis-sentinel-a --replicas=2"*) put sent_a 2; o sentinel-a-2 ;;
              *"scale sts/redis-sentinel-s --replicas=1"*) put sent_s 1; o sentinel-s-1 ;;
              *"wait --for=delete pod -l app=redis-sentinel"*) [ "$(v sent_a 2)" = 0 ] || { echo "sentinels still up" >&2; exit 1; } ;;
              *"rollout status"*) echo ok ;;
              *"diff -l ecommerce.io/infra=redis-ha -f "*) o diff; exit "${FAKE_DIFF_RC-0}" ;;
              *"apply -l ecommerce.io/infra=redis-ha -f "*) o apply ;;
              *"exec deploy/redis -- "*"masterauth"*) o old-masterauth ;;
              *"exec deploy/redis -- "*)
                case "$cmd" in
                  "INFO replication") info "$(v old_role master)" "$(v old_host '')" up "$(v old_off 100)" ;;
                  "INFO clients") echo "connected_clients:7" ;;
                  "CLIENT LIST") v client_list '' ;;
                  DBSIZE) echo 10 ;;
                  "CLIENT PAUSE "*) o old-pause ;;
                  "CLIENT UNPAUSE") o old-unpause ;;
                  "CONFIG SET replica-priority "*) put old_prio "${cmd##* }"; o "old-priority-${cmd##* }" ;;
                  "REPLICAOF NO ONE") put old_role master; o old-master ;;
                  "REPLICAOF $AH 6379") put old_role slave; put old_host "$AH"; o old-replica-of-a ;;
                  "DEL redis-ha:cutover") o old-del-mark ;;
                  *) echo "unexpected old: $cmd" >&2; exit 1 ;;
                esac ;;
              *"exec redis-ha-a-0 -c redis -- "*)
                case "$cmd" in
                  "INFO replication") info "$(v a_role master)" "$(v a_host '')" "$(v a_link up)" "$(v a_off 100)" ;;
                  "EXISTS redis-ha:cutover") v a_mark 0 ;;
                  DBSIZE) echo 10 ;;
                  LASTSAVE) echo 1798531811 ;;
                  "REPLICAOF $SH 6379") put a_role slave; put a_host "$SH"; o a-replica-of-s ;;
                  "REPLICAOF $OLDH 6379") put a_role slave; put a_host "$OLDH"; put a_off "${FAKE_A_OFF:-$(v old_off 100)}"; o a-replica-of-old ;;
                  "REPLICAOF NO ONE") put a_role master; put a_host ''; o a-master ;;
                  "SET redis-ha:cutover "*) put a_mark 1; put s_mark 1; o a-mark ;;
                  *) echo "unexpected a: $cmd" >&2; exit 1 ;;
                esac ;;
              *"exec redis-ha-s-0 -c redis -- "*)
                case "$cmd" in
                  "INFO replication")
                    n="$(v s_demote 0)"
                    if [ "$n" -gt 0 ]; then put s_demote $((n - 1)); [ "$n" = 1 ] && { put s_role slave; put s_host "$AH"; }; fi
                    info "$(v s_role master)" "$(v s_host '')" up 100 ;;
                  "EXISTS redis-ha:cutover") if split_tick; then echo 1; else v s_mark 0; fi ;;
                  DBSIZE) echo 10 ;;
                  LASTSAVE) echo 1798531825 ;;
                  "REPLICAOF $AH 6379") put s_role slave; put s_host "$AH"; o s-replica-of-a ;;
                  *) echo "unexpected s: $cmd" >&2; exit 1 ;;
                esac ;;
              *"logs redis-ha-"*) echo "* Connection with replica redis-ha-s-0.redis-ha lost." ;;
              *"-c sentinel -- "*)
                [ -e "$FAKE/sent_down" ] && { echo "container not found" >&2; exit 1; }
                case "$cmd" in
                  # 둘째 줄(포트)을 늦게 — 첫 줄만 읽고 닫는 파이프(head -1)면 SIGPIPE 로 스크립트가 141 로 죽는다(2026-12-16 전체 실행에서 한 번)
                  # [JA] 二行目(ポート)を遅らせる — 一行目だけ読んで閉じるパイプ(head -1)なら SIGPIPE でスクリプトが 141 で死ぬ
                  "SENTINEL get-master-addr-by-name ecommerce")
                    if [ "$(v a_role master)" = master ] && [ "$(v a_mark 0)" = 1 ]; then echo "$AH"; else echo "$SH"; fi; sleep 0.3; echo 6379 ;;
                  "SENTINEL master ecommerce") printf 'ip\\n%s\\nnum-slaves\\n1\\nnum-other-sentinels\\n2\\n' "$AH" ;;
                  "SENTINEL FAILOVER ecommerce") put a_role master; put a_host ''; put s_demote "${FAKE_DEMOTE:-3}"; o failover ;;
                  *) echo "unexpected sentinel: $cmd" >&2; exit 1 ;;
                esac ;;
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

    private void state(String... kv) throws Exception {
        for (int i = 0; i < kv.length; i += 2) {
            Files.writeString(fake.resolve(kv[i]), kv[i + 1] + "\n");
        }
    }

    private Run run(String action, String... env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/75-redis-sentinel.sh").toString(), action)
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()));
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", fake.toString());
        pb.environment().put("LOCK_FILE", tmp.resolve("ops75.lock").toString());
        pb.environment().put("YES", "1");
        pb.environment().put("SYNC_WAIT", "6");
        pb.environment().put("SETTLE", "4");
        Map<String, String> extra = new HashMap<>();
        for (int i = 0; i < env.length; i += 2) {
            extra.put(env[i], env[i + 1]);
        }
        pb.environment().putAll(extra);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(90, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String file(String name) throws Exception {
        Path f = fake.resolve(name);
        return Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : "";
    }

    /** seed 된 모양 — a-0 이 옛 redis 를 따라가고 s-0 이 a-0 을 따라간다. */
    // [JA] seed 済みの形 — a-0 が旧 redis を追い、s-0 が a-0 を追う。
    private void seeded() throws Exception {
        state("a_role", "slave", "a_host", "redis.redis.svc.cluster.local", "a_off", "100",
                "s_role", "slave", "s_host", "redis-ha-a-0.redis-ha.redis.svc.cluster.local");
    }

    /** 전환된 모양 — a-0 이 표지 있는 주, 옛 redis 는 a-0 의 복제(후보 제외). */
    // [JA] 切り替え済みの形 — a-0 が印のある主、旧 redis は a-0 の複製(候補除外)。
    private void cutOver() throws Exception {
        state("a_role", "master", "a_mark", "1", "s_role", "slave", "s_host", "redis-ha-a-0.redis-ha.redis.svc.cluster.local",
                "s_mark", "1", "old_role", "slave", "old_host", "redis-ha-a-0.redis-ha.redis.svc.cluster.local", "old_prio", "0");
    }

    @Test
    @DisplayName("🔴 seed — 새로 뜬 두 Redis 를 a-0 ← 옛 redis, s-0 ← a-0 으로, 단계가 seeded 가 된다")
    void seedChainsBothReplicas() throws Exception {
        Run r = run("seed");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).isEqualTo("a-replica-of-old\ns-replica-of-a\n");
        assertThat(run("status").out()).contains("段階: seeded");
    }

    @Test
    @DisplayName("🔴 cutover — 쓰기 멈춤 → 따라잡음 → a-0 주 · 표지 → 옛 redis 후보 제외 · a-0 의 복제 → 풂, 다음 단계(ConfigMap · ops/28)를 알린다")
    void cutoverOrder() throws Exception {
        seeded();
        Run r = run("cutover");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).isEqualTo(String.join("\n",
                "old-pause", "a-master", "a-mark", "old-masterauth", "old-priority-0", "old-replica-of-a", "old-unpause", "") );
        assertThat(file("old_prio")).isEqualTo("0\n");
        assertThat(r.out()).contains("SPRING_DATA_REDIS_SENTINEL_MASTER=ecommerce")
                .contains("redis-sentinel-a-0.redis-sentinel.redis.svc.cluster.local:26379")
                .contains("--config-only").contains("--restart chat-service");
        assertThat(run("status").out()).contains("段階: cutover").contains("主: redis-ha-a-0");
    }

    @Test
    @DisplayName("🔴 cutover — a-0 이 따라잡지 못하면 쓰기 멈춤을 풀고 아무것도 바꾸지 않는다(잃는 쓰기 없음)")
    void cutoverAbortsWhenReplicaLags() throws Exception {
        seeded();
        state("a_off", "90");
        Run r = run("cutover");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("追いつけなかった");
        assertThat(file("order.log")).isEqualTo("old-pause\nold-unpause\n");
        assertThat(file("a_role")).isEqualTo("slave\n");
    }

    @Test
    @DisplayName("🔴 cutover 뒤 seed 는 거절 — 새 주의 데이터를 옛 것으로 덮지 않는다 · 두 번째 cutover 는 할 것 없음")
    void seedRefusedAfterCutover() throws Exception {
        cutOver();
        Run r = run("seed");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("段階が cutover");
        assertThat(run("cutover").out()).contains("すでに切り替え済み");
        assertThat(file("order.log")).isEmpty();
    }

    @Test
    @DisplayName("🔴 rollback — Sentinel 을 먼저 0, 그다음 옛 redis 를 주로(후보 되돌림 · 표지 지움) · 두 Redis 를 그 복제로")
    void rollbackStopsSentinelsFirst() throws Exception {
        cutOver();
        Run r = run("rollback");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).isEqualTo(String.join("\n",
                "sentinels-0", "old-master", "old-priority-100", "old-del-mark", "a-replica-of-old", "s-replica-of-a", ""));
        assertThat(run("status").out()).contains("段階: seeded");
    }

    @Test
    @DisplayName("🔴 잠깐의 '주 둘'(전환 직후 깨어난 옛 주) 은 기다렸다 진행, SETTLE 이 지나도 둘이면 아무것도 바꾸지 않고 멈춘다")
    void transientSplitWaitsPersistentSplitStops() throws Exception {
        cutOver();
        state("s_role", "master", "split_for", "2");
        Files.writeString(fake.resolve("s_demote"), "3\n");
        Run ok = run("rollback");
        assertThat(ok.code()).as(ok.out()).isZero();

        Files.delete(fake.resolve("order.log"));
        cutOver();
        state("s_role", "master", "s_host", "", "s_demote", "0");
        Run stop = run("rollback");
        assertThat(stop.code()).isNotZero();
        assertThat(stop.out()).contains("段階が split");
        assertThat(file("order.log")).isEmpty();
    }

    /** 전환 뒤 옛 redis 가 재시작돼 혼자 주로 뜬 모양(2026-12-24 실습 — 복제 설정은 런타임 값이라 사라진다). ／ [JA] 切り替え後に旧 redis が再起動して単独の主になった形(複製設定はランタイムの値なので消える)。 */
    private void oldRestartedAsMaster() throws Exception {
        cutOver();
        state("old_role", "master", "old_host", "", "old_prio", "100");
    }

    @Test
    @DisplayName("🔴 전환 뒤 옛 redis 가 혼자 주면 status 가 old-master 로 알리고, rollback 은 아무것도 바꾸지 않고 거절한다(낡은 데이터로 되돌리지 않는다)")
    void oldMasterAfterCutoverBlocksRollback() throws Exception {
        oldRestartedAsMaster();
        Run st = run("status");
        assertThat(st.out()).contains("段階: old-master").contains("reattach-old");
        Run r = run("rollback");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("reattach-old");
        assertThat(file("order.log")).isEmpty();
    }

    @Test
    @DisplayName("🔴 reattach-old — masterauth → 후보 제외 → 지금 주의 복제, 그 뒤 단계는 cutover 이고 rollback 이 다시 된다")
    void reattachOldMakesItReplicaAgain() throws Exception {
        oldRestartedAsMaster();
        Run r = run("reattach-old");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(file("order.log")).isEqualTo(String.join("\n", "old-masterauth", "old-priority-0", "old-replica-of-a", ""));
        assertThat(run("status").out()).contains("段階: cutover");
        Files.delete(fake.resolve("order.log"));
        Run back = run("rollback");
        assertThat(back.code()).as(back.out()).isZero();
    }

    @Test
    @DisplayName("🔴 두 노드가 함께 재시작돼 갈라지면 — KEEP 없이는 비교만, KEEP 이면 다른 쪽을 그 복제로. Sentinel 이 고른 주가 있으면 그쪽만, 갈라짐이 아니면 거절")
    void resolveSplitKeepsWhatThePersonChose() throws Exception {
        state("a_role", "master", "a_mark", "1", "s_role", "master", "s_mark", "1", "sent_down", "1");
        Run look = run("resolve-split");
        assertThat(look.code()).as(look.out()).isZero();
        assertThat(look.out()).contains("何も変えていない");
        assertThat(run("resolve-split", "KEEP", "redis-ha-x-0").code()).isNotZero();
        assertThat(file("order.log")).isEmpty();

        Run keepS = run("resolve-split", "KEEP", "redis-ha-s-0");
        assertThat(keepS.code()).as(keepS.out()).isZero();
        assertThat(file("order.log")).isEqualTo("a-replica-of-s\n");
        assertThat(run("resolve-split", "KEEP", "redis-ha-s-0").code()).as("이미 하나").isNotZero();

        state("a_role", "master");
        assertThat(run("resolve-split", "KEEP", "redis-ha-a-0").code()).isZero();
        assertThat(file("order.log")).endsWith("s-replica-of-a\n");

        // Sentinel 이 이미 하나를 골랐으면(다른 하나는 모르는 주로 남음) 앱이 쓰는 쪽만 살릴 수 있다 ／ [JA] Sentinel が既に選んでいればアプリが使う側だけ残せる
        Files.delete(fake.resolve("sent_down"));
        Files.delete(fake.resolve("order.log"));
        state("s_role", "master");
        Run other = run("resolve-split", "KEEP", "redis-ha-s-0");
        assertThat(other.code()).isNotZero();
        assertThat(other.out()).contains("アプリが今使う redis-ha-a-0");
        assertThat(file("order.log")).isEmpty();
        assertThat(run("resolve-split", "KEEP", "redis-ha-a-0").code()).isZero();
        assertThat(file("order.log")).isEqualTo("s-replica-of-a\n");
    }

    @Test
    @DisplayName("옛 redis 가 0 레플리카(은퇴 ①)면 단계는 cutover 그대로 · reattach-old 는 할 것 없음")
    void oldScaledToZeroIsPlainCutover() throws Exception {
        cutOver();
        state("old_gone", "1");
        Run st = run("status");
        assertThat(st.out()).contains("段階: cutover").contains("旧 redis: 届かない");
        Run r = run("reattach-old");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("やることはない");
        assertThat(file("order.log")).isEmpty();
    }

    @Test
    @DisplayName("🔴 failback — 주가 s-0 일 때만, 끝은 a-0 주 · s-0 이 복제(링크 up)가 된 뒤 — 승격만 보고 끝내지 않는다")
    void failbackWaitsForOldMasterDemotion() throws Exception {
        state("a_role", "slave", "a_host", "redis-ha-s-0.redis-ha.redis.svc.cluster.local", "a_mark", "1",
                "s_role", "master", "s_mark", "1", "old_role", "slave");
        Run r = run("failback", "FAKE_DEMOTE", "3");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("主 redis-ha-a-0 · redis-ha-s-0 はその複製");
        assertThat(file("s_role")).isEqualTo("slave\n");
        assertThat(file("order.log")).isEqualTo("failover\n");

        Run again = run("failback");
        assertThat(again.out()).contains("戻すものはない");
    }

    @Test
    @DisplayName("status 의 앱 연결 — redis 네임스페이스 파드 · 루프백 · 복제 링크는 빼고 센다, 셀 수 없으면 '?'(0 으로 보이지 않게)")
    void statusCountsOnlyAppClients() throws Exception {
        cutOver();
        // 2026-12-17 운영 모양: Sentinel 둘 · 복제 링크 · probe(127.0.0.1) · 파드 자신 — 그리고 앱 둘
        // [JA] 2026-12-17 本番の形: Sentinel 二つ · 複製リンク · probe · 自分自身 — そしてアプリ二つ
        state("pod_ips", "10.0.0.10 10.0.0.11 10.0.0.12 ",
                "client_list", String.join("\n",
                        "id=1 addr=10.0.0.10:40000 laddr=10.0.0.10:6379 fd=8 name= age=9 idle=0 flags=N db=0 cmd=ping",
                        "id=2 addr=10.0.0.11:41000 laddr=10.0.0.10:6379 fd=9 name=sentinel-cmd age=99 idle=0 flags=N db=0 cmd=ping",
                        "id=3 addr=127.0.0.1:42000 laddr=127.0.0.1:6379 fd=10 name= age=1 idle=0 flags=N db=0 cmd=client|list",
                        "id=4 addr=::1:42001 laddr=::1:6379 fd=11 name= age=1 idle=0 flags=N db=0 cmd=ping",
                        "id=5 addr=10.0.9.9:43000 laddr=10.0.0.10:6379 fd=12 name= age=500 idle=1 flags=M db=0 cmd=ping",
                        "id=6 addr=10.0.3.7:44000 laddr=10.0.0.10:6379 fd=13 name= age=60 idle=3 flags=N db=0 cmd=get",
                        "id=7 addr=10.0.3.8:44001 laddr=10.0.0.10:6379 fd=14 name= age=60 idle=3 flags=N db=0 cmd=set"));
        Run r = run("status");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("アプリ接続 2(全体 7)");

        state("client_list", "");
        assertThat(run("status").out()).contains("アプリ接続 ?(全体 7)");
    }

    @Test
    @DisplayName("비밀번호는 파드 안 환경 변수로만 — redis-cli -a · 비밀번호 출력 없음, 키 이름 · 값은 세기만")
    void passwordStaysInPod() throws Exception {
        String script = Files.readString(repoRoot().resolve("ops/75-redis-sentinel.sh"), StandardCharsets.UTF_8);
        assertThat(script).doesNotContain("redis-cli -a").doesNotContain("--pass").doesNotContain("echo \"$REDIS_PASSWORD")
                .doesNotContain("KEYS ").doesNotContain("--scan");
        assertThat(script).contains("REDISCLI_AUTH=\"$REDIS_PASSWORD\"");
    }
}
