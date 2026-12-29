package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * ops/36 · Redis 비밀번호 교체 — 가짜 kubectl 위에서. Redis 파드마다 "받아 주는 비밀번호" 목록을 둔다.
 *
 * <p>확인하는 것: redis 네임스페이스에서 redis-auth 를 읽는 Redis <b>전부</b>(옛 redis · redis-ha 의 파드마다 · cache-redis)가
 * Secret 의 새 값을 받는다 — 2026-12-23 실습에서 옛 redis 만 바뀌고 나머지는 새 값을 거절했다(WRONGPASS) · 데이터 Redis 를
 * 센티널보다 먼저 재시작 · 복제 수 0 · 다른 Secret 을 읽는 것은 건드리지 않음 · 하나라도 실패하면 Secret 을 바꾸지 않음 ·
 * 🔒 새 값이 출력에 나오지 않는다. Sentinel 도 새 값(auth-pass · sentinel-pass 포함) · Sentinel 이 주를 알면 복제 → 전환 → 옛 주.
 *
 * [JA] redis-auth を読む Redis すべてが新しい値を受ける、データの Redis をセンチネルより先に再起動、レプリカ 0 と別の Secret は
 * 触らない、一つでも失敗すれば Secret を替えない、新しい値を出力しない。Sentinel も新しい値、主を知れば複製 → 切り替え → 旧主。
 */
@DisplayName("ops/36 · Redis 비밀번호 교체")
class RedisPasswordRotationScriptTest {

    static final String OLD = "OldRedisPassword1234567890";

    @TempDir
    Path tmp;

    private Path script;
    private Path state;
    private Path bin;
    private final JsonMapper json = com.project.common.json.PlainJson.MAPPER;

    private record Run(int code, String out) {}

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean toolsAvailable() {
        try {
            Process p = new ProcessBuilder("bash", "-c", "command -v python3 && command -v openssl && command -v base64").start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /**
     * 가짜 kubectl — 이 스크립트가 쓰는 명령만. state/secrets.json(네임스페이스/이름 → data), state/redis.json(파드 → 받는 비밀번호),
     * state/targets.txt(redis 네임스페이스의 deploy,statefulset jsonpath 출력), state/pods.json(재시작 → 그 파드들).
     * [JA] このスクリプトが使うコマンドだけの偽 kubectl。
     */
    private static final String FAKE_KUBECTL = String.join("\n",
            "#!/usr/bin/env python3",
            "import base64, json, os, sys",
            "st = os.environ['FAKE_STATE']",
            "def load(n): return json.load(open(os.path.join(st, n)))",
            "def save(n, o): json.dump(o, open(os.path.join(st, n), 'w'))",
            "def log(n, line): open(os.path.join(st, n), 'a').write(line + '\\n')",
            "a = sys.argv[1:]; ns = 'default'",
            "if a[:1] == ['-n']: ns, a = a[1], a[2:]",
            "log('calls.log', ns + ' ' + ' '.join(a))",
            "secrets = load('secrets.json'); redis = load('redis.json')",
            "def opt(flag):",
            "    for x in a:",
            "        if x.startswith(flag): return x[len(flag):]",
            "    return None",
            "if a[:2] == ['get', 'secret']:",
            "    s = secrets.get(ns + '/' + a[2])",
            "    if s is None: sys.exit(1)",
            "    jp = opt('jsonpath=')",
            "    if jp is None and '-o' in a: jp = a[a.index('-o') + 1].replace('jsonpath=', '')",
            "    if jp and jp.startswith('{.data.'): print(s.get(jp[len('{.data.'):-1], ''), end='')",
            "elif a[:2] == ['get', 'deploy,statefulset']:",
            "    print(open(os.path.join(st, 'targets.txt')).read(), end='')",
            "elif a[:2] == ['get', 'deploy']:",
            "    print('\\n'.join(load('ecommerce-deploys.json')))",
            "elif a[:1] == ['exec']:",
            "    pod = a[2]; inp = sys.stdin.read(); cmd = a[-1]",
            "    if pod in json.loads(os.environ.get('FAKE_ACL_FAIL', '[]')): print('ERR fake'); sys.exit(0)",
            "    if pod not in redis: sys.exit('no pod ' + pod)",
            "    mf = os.path.join(st, 'master.txt')",
            // Sentinel 의 명령 — 주(master.txt) · auth-pass · 전환 · 복제 상태 ／ [JA] Sentinel のコマンド — 主 · auth-pass · 切り替え · 複製の状態
            "    if inp.startswith('SENTINEL get-master-addr-by-name'):",
            "        if os.path.exists(mf): print(open(mf).read().strip() + '\\r\\n6379\\r')",
            "        sys.exit(0)",
            "    if inp.startswith('SENTINEL SET'):",
            "        log('sentinel-pass.log', pod)",
            // 다른 Sentinel 이 아직 모르는 값으로 붙으면 그 연결은 다시 맺어지지 않는다(2026-12-29 실습) ／ [JA] 相手がまだ知らない値でつなぐと、その接続は戻らない
            "        v = inp.split('sentinel-pass ')[1].strip(); iso = load('isolated.json') if os.path.exists(os.path.join(st, 'isolated.json')) else []",
            "        bad = [p for p in redis if p.startswith('redis-sentinel') and v not in redis[p]]",
            "        save('isolated.json', [p for p in iso if p != pod] + ([pod] if bad else [])); print('OK\\nOK'); sys.exit(0)",
            "    if inp.startswith('SENTINEL CKQUORUM'):",
            "        iso = load('isolated.json') if os.path.exists(os.path.join(st, 'isolated.json')) else []",
            "        print('NOQUORUM 1 usable Sentinels. Not enough' if pod in iso else 'OK 3 usable Sentinels. Quorum'); sys.exit(0)",
            "    if inp.startswith('SENTINEL FAILOVER'):",
            // FAKE_NOGOOD 번은 막 재시작한 복제를 받지 않는다(실습 2026-12-25) ／ [JA] 再起動直後の複製を受けない回数
            "        nf = os.path.join(st, 'nogood.txt'); n = int(open(nf).read()) if os.path.exists(nf) else int(os.environ.get('FAKE_NOGOOD', '0'))",
            "        if n > 0: open(nf, 'w').write(str(n - 1)); print('NOGOODSLAVE No suitable replica to promote'); sys.exit(0)",
            "        log('restarted.log', 'redis FAILOVER'); open(mf, 'w').write(os.environ.get('FAKE_FAILOVER_TO', 'redis-ha-s-0.redis-ha.redis.svc.cluster.local')); print('OK'); sys.exit(0)",
            "    if inp.startswith('INFO replication'):",
            "        print('role:slave\\r\\nmaster_link_status:up\\r'); sys.exit(0)",
            "    if '$(cat)' in cmd:",
            "        print('PONG' if inp in redis[pod] else 'WRONGPASS invalid username-password pair')",
            "    elif inp.startswith('ACL SETUSER default >'):",
            "        redis[pod].append(inp[len('ACL SETUSER default >'):].rstrip('\\n')); save('redis.json', redis); print('OK')",
            "    else: sys.exit('fake exec: ' + cmd)",
            "elif a[:2] == ['patch', 'secret']:",
            "    patch = json.loads(sys.stdin.read())",
            "    secrets[ns + '/' + a[2]].update(patch['data']); save('secrets.json', secrets)",
            "elif a[:2] == ['rollout', 'restart']:",
            "    log('restarted.log', ns + ' ' + a[2])",
            "    if ns == 'redis':",
            "        new = base64.b64decode(secrets['redis/redis-auth']['password']).decode()",
            "        for pod in load('pods.json').get(a[2], []): redis[pod] = [new]",
            "        save('redis.json', redis)",
            "elif a[:1] == ['logs']:",
            "    print('# +sdown master ecommerce redis-ha-a-0')",
            "elif a[:2] == ['rollout', 'status']:",
            "    if ns == 'ecommerce' and os.environ.get('FAKE_SURPRISE'): open(os.path.join(st, 'master.txt'), 'w').write(os.environ['FAKE_SURPRISE'])",
            "    pass",
            "else:",
            "    sys.exit('fake kubectl: ' + ' '.join(a))",
            "");

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    @BeforeEach
    void cluster() throws Exception {
        assumeTrue(toolsAvailable(), "python3 · openssl · base64 가 없다");
        Path ops = Files.createDirectories(tmp.resolve("repo/ops"));
        script = ops.resolve("36-rotate-redis-password.sh");
        Files.copy(repoRoot().resolve("ops/36-rotate-redis-password.sh"), script);
        bin = Files.createDirectories(tmp.resolve("bin"));
        Files.writeString(bin.resolve("kubectl"), FAKE_KUBECTL);
        bin.resolve("kubectl").toFile().setExecutable(true);
        state = Files.createDirectories(tmp.resolve("state"));

        ObjectNode secrets = json.createObjectNode();
        secrets.putObject("ecommerce/ecommerce-secrets").put("SPRING_DATA_REDIS_PASSWORD", b64(OLD)).put("LOCAL_DB_PASSWORD", b64("db"));
        secrets.putObject("redis/redis-auth").put("password", b64(OLD));
        json.writeValue(state.resolve("secrets.json").toFile(), secrets);
        json.writeValue(state.resolve("ecommerce-deploys.json").toFile(), List.of("cart-service", "eureka-server", "frontend", "gateway-server"));

        // 실습 클러스터와 같은 모양 — 옛 redis · 캐시 샤드 · HA 쌍(파드 둘) · 센티널(redis-auth 를 읽지만 데이터가 아니다) ·
        // 복제 수 0 인 것 · 이름만 비슷한 다른 Secret(x-redis-auth)을 읽는 것.
        // [JA] 実習クラスタと同じ形 — 旧 redis · キャッシュ · HA の 2 ポッド · センチネル · レプリカ 0 · 名前だけ似た別の Secret。
        Files.writeString(state.resolve("targets.txt"), String.join("\n",
                "Deployment/cache-redis-0 1 redis=redis-auth,;",
                "Deployment/redis 1 redis=redis-auth,;",
                "Deployment/other-redis 1 redis=x-redis-auth,;",
                "StatefulSet/redis-ha-a 2 redis=,redis-auth,;exporter=redis-auth,;",
                "StatefulSet/redis-off 0 redis=redis-auth,;",
                "StatefulSet/redis-sentinel 3 sentinel=redis-auth,;",
                ""));
        json.writeValue(state.resolve("pods.json").toFile(), Map.of(
                "deployment/redis", List.of("deploy/redis"),
                "deployment/cache-redis-0", List.of("deploy/cache-redis-0"),
                "statefulset/redis-ha-a", List.of("redis-ha-a-0", "redis-ha-a-1"),
                "statefulset/redis-ha-s", List.of("redis-ha-s-0"),
                "statefulset/redis-sentinel", List.of("redis-sentinel-0", "redis-sentinel-1", "redis-sentinel-2")));
        json.writeValue(state.resolve("redis.json").toFile(), Map.of(
                "deploy/redis", List.of(OLD), "deploy/cache-redis-0", List.of(OLD),
                "redis-ha-a-0", List.of(OLD), "redis-ha-a-1", List.of(OLD), "redis-ha-s-0", List.of(OLD),
                "redis-sentinel-0", List.of(OLD), "redis-sentinel-1", List.of(OLD), "redis-sentinel-2", List.of(OLD),
                "deploy/other-redis", List.of("x")));
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(concat(List.of("bash", script.toString()), args)).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE_STATE", state.toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private static List<String> concat(List<String> head, String... tail) {
        List<String> all = new java.util.ArrayList<>(head);
        all.addAll(List.of(tail));
        return all;
    }

    private String secret(String key, String field) throws IOException {
        JsonNode s = json.readTree(state.resolve("secrets.json").toFile()).get(key);
        return new String(Base64.getDecoder().decode(s.get(field).asString("")), StandardCharsets.UTF_8);
    }

    private JsonNode redis() throws IOException {
        return json.readTree(state.resolve("redis.json").toFile());
    }

    private List<String> restarted() throws IOException {
        Path f = state.resolve("restarted.log");
        return Files.exists(f) ? Files.readAllLines(f) : List.of();
    }

    @Test
    @DisplayName("redis-auth 를 읽는 Redis 전부가 새 값을 받는다 — 옛 redis 만이 아니라 HA 파드마다 · 캐시 샤드도")
    void everyRedisTakesTheNewPassword() throws Exception {
        Run r = run(Map.of());

        assertThat(r.code()).as(r.out()).isZero();
        String next = secret("ecommerce/ecommerce-secrets", "SPRING_DATA_REDIS_PASSWORD");
        assertThat(next).isNotEqualTo(OLD).hasSizeGreaterThanOrEqualTo(32);
        assertThat(secret("redis/redis-auth", "password")).isEqualTo(next);
        JsonNode redis = redis();
        for (String pod : List.of("deploy/redis", "deploy/cache-redis-0", "redis-ha-a-0", "redis-ha-a-1")) {
            // 재시작 뒤에는 새 값만 — 옛 값은 더 통하지 않는다 ／ [JA] 再起動後は新しい値だけ
            assertThat(redis.get(pod).get(0).asString("")).as(pod).isEqualTo(next);
            assertThat(redis.get(pod)).as(pod).hasSize(1);
        }
        assertThat(redis.get("deploy/other-redis").get(0).asString("")).isEqualTo("x");
        assertThat(r.out()).doesNotContain(next).doesNotContain(OLD);
    }

    @Test
    @DisplayName("재시작 — 서비스 다음 데이터 Redis, 센티널은 맨 뒤. 복제 수 0 · 다른 Secret 을 읽는 것은 재시작하지 않는다")
    void restartOrder() throws Exception {
        Run r = run(Map.of());

        assertThat(r.code()).as(r.out()).isZero();
        List<String> redisRestarts = restarted().stream().filter(l -> l.startsWith("redis ")).map(l -> l.substring(6)).toList();
        assertThat(redisRestarts).containsExactly("deployment/cache-redis-0", "deployment/redis",
                "statefulset/redis-ha-a", "statefulset/redis-sentinel");
        List<String> all = restarted();
        assertThat(all.indexOf("ecommerce deploy/gateway-server")).isLessThan(all.indexOf("redis deployment/redis"));
        // Redis 를 쓰지 않는 것은 재시작하지 않는다 — eureka 를 재시작하면 gateway 가 경로를 잃었다(2026-12-23 실습, 42초)
        // [JA] Redis を使わないものは再起動しない — eureka の再起動で gateway が経路を失った
        assertThat(all).contains("ecommerce deploy/cart-service")
                .doesNotContain("ecommerce deploy/eureka-server", "ecommerce deploy/frontend");
    }

    @Test
    @DisplayName("SKIP_DEPLOYS=\"\" 면 ecommerce 의 Deployment 를 전부 재시작한다")
    void skipNothing() throws Exception {
        Run r = run(Map.of("SKIP_DEPLOYS", ""));

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(restarted()).contains("ecommerce deploy/eureka-server", "ecommerce deploy/frontend");
    }

    @Test
    @DisplayName("한 파드라도 새 비밀번호를 더하지 못하면 Secret 을 바꾸지 않고 아무것도 재시작하지 않는다")
    void oneFailureChangesNothing() throws Exception {
        Run r = run(Map.of("FAKE_ACL_FAIL", "[\"redis-ha-a-1\"]"));

        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("redis-ha-a-1").contains("Secret はそのまま");
        assertThat(secret("ecommerce/ecommerce-secrets", "SPRING_DATA_REDIS_PASSWORD")).isEqualTo(OLD);
        assertThat(secret("redis/redis-auth", "password")).isEqualTo(OLD);
        assertThat(restarted()).isEmpty();
    }

    @Test
    @DisplayName("--keep-old — Redis 는 재시작하지 않고, 옛 값과 새 값이 모두 통한다. 할 명령을 Redis 마다 알린다")
    void keepOld() throws Exception {
        Run r = run(Map.of(), "--keep-old");

        assertThat(r.code()).as(r.out()).isZero();
        String next = secret("redis/redis-auth", "password");
        assertThat(restarted()).noneMatch(l -> l.startsWith("redis "));
        for (String pod : List.of("deploy/redis", "deploy/cache-redis-0", "redis-ha-a-0", "redis-ha-a-1")) {
            assertThat(redis().get(pod).toString()).as(pod).contains(OLD).contains(next);
        }
        assertThat(r.out()).contains("rollout restart statefulset/redis-ha-a").contains("rollout restart deployment/cache-redis-0");
    }

    @Test
    @DisplayName("Sentinel 도 새 값을 받는다 — 앱이 ③ 뒤 새 값으로 묻는다. auth-pass · sentinel-pass 도 새 값으로, Sentinel 마다")
    void sentinelsTakeTheNewPassword() throws Exception {
        Run r = run(Map.of());

        assertThat(r.code()).as(r.out()).isZero();
        String next = secret("redis/redis-auth", "password");
        JsonNode redis = redis();
        for (String pod : List.of("redis-sentinel-0", "redis-sentinel-1", "redis-sentinel-2")) {
            assertThat(redis.get(pod).toString()).as(pod).contains(next).doesNotContain(OLD);
        }
        assertThat(Files.readAllLines(state.resolve("sentinel-pass.log")))
                .containsExactly("redis-sentinel-0", "redis-sentinel-1", "redis-sentinel-2");
        // Secret 을 바꾸기 전에 — calls.log 에서 Sentinel 의 SET 이 patch 보다 먼저 ／ [JA] Secret を替える前に
        String calls = Files.readString(state.resolve("calls.log"));
        assertThat(calls.indexOf("redis-sentinel-2 -c sentinel")).isLessThan(calls.indexOf("patch secret"));
        assertThat(r.out()).doesNotContain(next).doesNotContain(OLD);
    }

    @Test
    @DisplayName("Sentinel 이 주를 알면 — 복제 → SENTINEL FAILOVER → 옛 주 → Sentinel. 주는 한 번만 넘어간다(docs/134 §3-2)")
    void sentinelHaRestartsReplicaFirstAndFailsOverOnce() throws Exception {
        Files.writeString(state.resolve("targets.txt"), String.join("\n",
                "Deployment/cache-redis-0 1 redis=redis-auth,;",
                "Deployment/redis 1 redis=redis-auth,;",
                "StatefulSet/redis-ha-a 1 redis=redis-auth,;exporter=redis-auth,;",
                "StatefulSet/redis-ha-s 1 redis=redis-auth,;exporter=redis-auth,;",
                "StatefulSet/redis-sentinel 3 sentinel=redis-auth,;",
                ""));
        Files.writeString(state.resolve("master.txt"), "redis-ha-a-0.redis-ha.redis.svc.cluster.local");

        Run dry = run(Map.of(), "--dry-run");
        assertThat(dry.out()).as(dry.out()).contains("SENTINEL FAILOVER(主 redis-ha-a-0 を移す)");

        // 🐛 실습(2026-12-25): 막 재시작한 복제를 Sentinel 이 몇 초 동안 받지 않아 FAILOVER 가 NOGOODSLAVE — 다시 묻는다
        // [JA] 🐛 実習: 再起動直後の複製を Sentinel が数秒受けず FAILOVER が NOGOODSLAVE — 聞き直す
        Run r = run(Map.of("FAKE_NOGOOD", "1"));

        assertThat(r.code()).as(r.out()).isZero();
        List<String> redisRestarts = restarted().stream().filter(l -> l.startsWith("redis ")).map(l -> l.substring(6)).toList();
        // 🐛 같은 실습: 전환 뒤 옛 redis 를 재시작하자 낡은 데이터의 주(old-master)가 됐다 — Sentinel 모드에서는 건너뛴다
        // [JA] 切り替え後の旧 redis は再起動しない(old-master になった)
        assertThat(redisRestarts).containsExactly("deployment/cache-redis-0", "statefulset/redis-ha-s", "FAILOVER",
                "statefulset/redis-ha-a", "statefulset/redis-sentinel");
        assertThat(r.out()).contains("主 → redis-ha-s-0").contains("ops/75-redis-sentinel.sh failback")
                .contains("Sentinel が複製を受けるまで 2 秒").contains("旧 redis(deployment/redis)は再起動しなかった");
    }

    @Test
    @DisplayName("🔴 Sentinel 은 모두가 새 값을 받게 된 뒤에만 서로 새 값으로 붙는다 — 하나씩 함께 바꾸면 서로를 놓치고 돌아오지 않는다")
    void sentinelsNeverLoseEachOther() throws Exception {
        Run r = run(Map.of("QUORUM_WAIT", "2"));

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("互いに見える(3)");
        assertThat(Files.readString(state.resolve("isolated.json"))).isEqualTo("[]");
    }

    @Test
    @DisplayName("도중에 주가 저절로 넘어가면 Sentinel 의 기록을 보인다 — 넘어가지 않으면 말하지 않는다")
    void surpriseFailoverLeavesEvidence() throws Exception {
        Files.writeString(state.resolve("master.txt"), "redis-ha-a-0.redis-ha.redis.svc.cluster.local");
        assertThat(run(Map.of(), "--keep-old").out()).doesNotContain("予定外の切り替え");

        Run r = run(Map.of("FAKE_SURPRISE", "redis-ha-s-0.redis-ha.redis.svc.cluster.local"), "--keep-old");

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("redis-ha-a-0 → redis-ha-s-0").contains("redis-sentinel-0: # +sdown master");
    }

    @Test
    @DisplayName("--finish 는 서로를 놓친 Sentinel 을 다시 붙인 뒤에 재시작한다")
    void finishReconnectsSentinels() throws Exception {
        Files.writeString(state.resolve("isolated.json"), "[\"redis-sentinel-0\"]");

        Run r = run(Map.of("QUORUM_WAIT", "2"), "--finish", "cart-service");

        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(state.resolve("isolated.json"))).isEqualTo("[]");
        assertThat(restarted()).contains("ecommerce deploy/cart-service");
    }

    @Test
    @DisplayName("Sentinel 하나라도 새 값을 받지 못하면 Secret 을 바꾸지 않는다")
    void sentinelFailureChangesNothing() throws Exception {
        Run r = run(Map.of("FAKE_ACL_FAIL", "[\"redis-sentinel-1\"]"));

        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("redis-sentinel-1").contains("Secret はそのまま");
        assertThat(secret("redis/redis-auth", "password")).isEqualTo(OLD);
        assertThat(restarted()).isEmpty();
    }

    @Test
    @DisplayName("redis-auth 를 읽는 Redis 가 하나도 없으면(관리형) 아무것도 바꾸지 않는다")
    void noRedisInCluster() throws Exception {
        Files.writeString(state.resolve("targets.txt"), "Deployment/other-redis 1 redis=x-redis-auth,;\n");

        Run r = run(Map.of());

        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("マネージド Redis");
        assertThat(secret("redis/redis-auth", "password")).isEqualTo(OLD);
    }

    @Test
    @DisplayName("--finish — Secret 의 새 값이 Redis 마다 통하는지 먼저 본다. 하나라도 거절하면 재시작하지 않는다")
    void finishChecksEveryRedis() throws Exception {
        // ② 까지 끝난 상태: Secret 은 새 값, 옛 redis 만 새 값을 안다 ／ [JA] ② まで終わった状態、旧 redis だけ新しい値を知る
        ObjectNode secrets = (ObjectNode) json.readTree(state.resolve("secrets.json").toFile());
        ((ObjectNode) secrets.get("ecommerce/ecommerce-secrets")).put("SPRING_DATA_REDIS_PASSWORD", b64("NewPasswordAAAAAAAAAAAAAAAAAAAAAA"));
        ((ObjectNode) secrets.get("redis/redis-auth")).put("password", b64("NewPasswordAAAAAAAAAAAAAAAAAAAAAA"));
        json.writeValue(state.resolve("secrets.json").toFile(), secrets);
        ObjectNode redis = (ObjectNode) redis();
        redis.putArray("deploy/redis").add(OLD).add("NewPasswordAAAAAAAAAAAAAAAAAAAAAA");
        json.writeValue(state.resolve("redis.json").toFile(), redis);

        Run r = run(Map.of(), "--finish", "cart-service");

        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("deploy/cache-redis-0").contains("通らない");
        assertThat(restarted()).isEmpty();
    }
}
