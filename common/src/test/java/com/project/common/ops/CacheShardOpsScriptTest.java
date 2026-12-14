package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.project.common.redis.shard.CacheShardRing;

/**
 * ops/76 status · plan · retire-previous(docs/120 §6) — 캐시 샤드 수를 바꾸는 세 단계(§4-4)의 운영 쪽.
 *
 * <p>주인 계산은 파이썬(ops/tools/cache_shard_ring.py)이 하고, 앱은 자바 {@link CacheShardRing} 이 한다 — 둘이 다르면
 * retire-previous 가 앱이 아직 읽는 키(주인)를 지운다. 그래서 여기서 지워지는 키 = 자바 링으로 셈한 '주인 아님' 인지 본다.
 * 키 이름은 화면에 나오지 않아야 한다(장바구니 키에 사용자 id).
 * [JA] 削除されるキー = Java のリングで数えた「主でない」キーか確かめる。キー名は画面に出さない。
 */
@DisplayName("ops/76 status · plan · retire-previous — 캐시 샤드 운영(자바 링과 같은 주인 · 키 이름 없음)")
class CacheShardOpsScriptTest {

    private static final String S0 = "cache-redis-0@cache-redis-0.redis.svc.cluster.local:6379";
    private static final String S1 = "cache-redis-1@cache-redis-1.redis.svc.cluster.local:6379";

    @TempDir
    Path tmp;

    record Run(int code, String out) { }

    @BeforeEach
    void posix() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 아니다");
    }

    /** 키 200개 — 캐시 이름 접두사 꼴, 장바구니 꼴(사용자 id) 섞음. */
    // [JA] キー 200 個 — キャッシュ名の接頭辞の形、カートの形(ユーザー id)を混ぜる。
    private static List<String> keys() {
        return IntStream.range(0, 200)
                .mapToObj(i -> i % 4 == 0 ? "cart:user-" + i : "search_cache::q" + i)
                .collect(Collectors.toList());
    }

    /**
    // [JA] kubectl の模倣 — configmap はファイル cm.<キー>、exec deploy/<id> はそのシャードのキーファイルで SCAN · DBSIZE · INFO · UNLINK を真似る。
     * kubectl 흉내 — configmap 은 파일 cm.<키>, 롤아웃은 파일 rollout-fail 이 있으면 실패,
     * exec deploy/<id> 는 그 샤드의 키 파일(shard.<id>)로 SCAN · DBSIZE · INFO · 표준 입력의 UNLINK 를 흉내 낸다(지운 키는 파일에서 뺀다).
     */
    private void fakeKubectl() throws Exception {
        Path f = tmp.resolve("kubectl");
        Files.writeString(f, """
                #!/bin/bash
                d="%s"
                echo "CALL $*" >> "$d/kubectl.log"
                args=("$@")
                if [[ " $* " == *" get configmap "* ]]; then
                  key="${args[-1]#jsonpath=\\{.data.}"; key="${key%%\\}}"
                  [ -f "$d/cm.$key" ] && cat "$d/cm.$key"; exit 0
                fi
                if [[ " $* " == *" rollout status "* ]]; then
                  [ -f "$d/rollout-fail" ] && exit 1; exit 0
                fi
                dep=""; for a in "$@"; do case "$a" in deploy/*) dep="${a#deploy/}";; esac; done
                while [ "$#" -gt 0 ] && [ "$1" != rcli ]; do shift; done; shift
                file="$d/shard.$dep"
                [ -f "$file" ] || { echo "Error from server (NotFound)" >&2; exit 1; }
                case "$*" in
                  --scan*--pattern*) all="$*"; pat="${all#*--pattern }"; pat="${pat%%%% *}"; awk -v p="${pat%%\\*}" 'index($0, p) == 1' "$file" ;;
                  --scan*) cat "$file" ;;
                  DBSIZE) grep -c . "$file" || true ;;
                  "INFO memory") printf 'used_memory:2097152\\r\\nmaxmemory:134217728\\r\\n' ;;
                  "INFO stats") printf 'keyspace_hits:90\\r\\nkeyspace_misses:10\\r\\nevicted_keys:3\\r\\n' ;;
                  "")
                    while IFS= read -r line; do
                      echo "IN $dep $line" >> "$d/kubectl.log"
                      k="${line#UNLINK \\"}"; k="${k%%\\"}"
                      if grep -qxF -- "$k" "$file"; then grep -vxF -- "$k" "$file" > "$file.n"; mv "$file.n" "$file"; echo 1; else echo 0; fi
                    done ;;
                esac
                """.formatted(tmp), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private void shard(String id, List<String> keys) throws Exception {
        Files.writeString(tmp.resolve("shard." + id), keys.isEmpty() ? "" : String.join("\n", keys) + "\n");
    }

    private void configMap(String key, String value) throws Exception {
        Files.writeString(tmp.resolve("cm." + key), value);
    }

    private List<String> shardKeys(String id) throws Exception {
        return Files.readAllLines(tmp.resolve("shard." + id)).stream().filter(l -> !l.isEmpty()).toList();
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        String[] cmd = new String[args.length + 2];
        cmd[0] = "bash";
        cmd[1] = root.resolve("ops/76-cache-shards.sh").toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().remove("SHARDS");
        pb.environment().remove("EVICT_ALSO");
        pb.environment().remove("APPLY");
        pb.environment().putAll(env);
        pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** 자바 링으로 나눈 '샤드 id → 키'. */
    // [JA] Java のリングで分けた「シャード id → キー」。
    private static Map<String, List<String>> split(String spec, List<String> keys) {
        CacheShardRing ring = new CacheShardRing(CacheShardRing.parse(spec));
        Map<String, List<String>> by = new HashMap<>();
        for (String k : keys) {
            by.computeIfAbsent(ring.ownerOf(k).id(), x -> new ArrayList<>()).add(k);
        }
        return by;
    }

    @Test
    @DisplayName("🔴 status — 스위치가 비면 꺼짐, 켜지면 샤드마다 키 수 · 적중률 · 쫓겨남, 닿지 않는 샤드는 알리고 계속")
    void status() throws Exception {
        fakeKubectl();
        Run off = run(Map.of(), "status");
        assertThat(off.code()).as(off.out()).isZero();
        assertThat(off.out()).contains("キャッシュ層シャード オフ");

        configMap("CACHE_REDIS_SHARDS", S0);
        configMap("CACHE_REDIS_SHARDS_EVICT_ALSO", S0 + "," + S1);
        shard("cache-redis-0", keys());   // cache-redis-1 은 없다 — 닿지 않음
        // [JA] cache-redis-1 はない — 届かない
        Run on = run(Map.of(), "status");
        assertThat(on.code()).as(on.out()).isZero();
        assertThat(on.out()).contains("二つのリングの期間")
                .containsPattern("cache-redis-0\\s+200\\s+2\\.0\\s+128\\.0\\s+90\\.0%\\s+3")
                .containsPattern("cache-redis-1\\s+⚠️ 届かない")
                .doesNotContain("user-4", "q1\n");
    }

    @Test
    @DisplayName("🔴 plan — 옮길 몫은 자바 링과 같은 수, 키 이름은 출력하지 않고 세 단계를 안내한다")
    void planMatchesJavaRing() throws Exception {
        fakeKubectl();
        configMap("CACHE_REDIS_SHARDS", S0);
        shard("cache-redis-0", keys());
        Run r = run(Map.of(), "plan", S0 + "," + S1);
        assertThat(r.code()).as(r.out()).isZero();
        int moved = split(S0 + "," + S1, keys()).getOrDefault("cache-redis-1", List.of()).size();
        assertThat(moved).as("둘로 나누면 대략 절반").isBetween(60, 140);
        assertThat(r.out()).contains("キー 200 件中 移動 " + moved + " 件", "cache-redis-0 → cache-redis-1  " + moved)
                .contains("① CACHE_REDIS_SHARDS=今 · CACHE_REDIS_SHARDS_EVICT_ALSO=新", "retire-previous")
                .doesNotContain("user-", "search_cache::");

        Run none = run(Map.of(), "plan");
        assertThat(none.code()).isNotZero();
        Run bad = run(Map.of(), "plan", "cache-redis-1@10.0.0.1");
        assertThat(bad.code()).as(bad.out()).isNotZero();
        assertThat(bad.out()).contains("シャードの形ではない");
    }

    @Test
    @DisplayName("🔴 retire-previous — 건식은 세기만, APPLY=1 은 자바 링의 '주인 아님' 만 지운다(주인 키는 하나도 지우지 않음)")
    void retireRemovesExactlyNonOwners() throws Exception {
        fakeKubectl();
        // ② 단계: 지금 링 = 둘, 지우기도 = 옛 하나. 옛 샤드에는 모든 키가, 새 샤드에는 자기 몫 + 옛 주인 몫 일부(① 기간 흔적)
        // [JA] ② 段階: 今のリング = 二つ、削除も = 旧一つ。旧シャードには全キー、新シャードには自分の分 + 旧い主の分の一部(① の期間の跡)
        configMap("CACHE_REDIS_SHARDS", S0 + "," + S1);
        configMap("CACHE_REDIS_SHARDS_EVICT_ALSO", S0);
        List<String> all = keys();
        Map<String, List<String>> owners = split(S0 + "," + S1, all);
        List<String> onNew = new ArrayList<>(owners.get("cache-redis-1"));
        onNew.addAll(owners.get("cache-redis-0").subList(0, 5));   // 주인이 아닌 것 다섯
        // [JA] 主でないもの五つ
        shard("cache-redis-0", all);
        shard("cache-redis-1", onNew);
        int stray0 = owners.get("cache-redis-1").size();

        Run dry = run(Map.of(), "retire-previous");
        assertThat(dry.code()).as(dry.out()).isZero();
        assertThat(dry.out()).contains("乾式")
                .containsPattern("cache-redis-0\\s+キー\\s+200 · 主でない\\s+" + stray0)
                .containsPattern("cache-redis-1\\s+キー\\s+" + onNew.size() + " · 主でない\\s+5")
                .doesNotContain("user-", "search_cache::");
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).doesNotContain("UNLINK");
        assertThat(shardKeys("cache-redis-0")).hasSize(200);

        Run apply = run(Map.of("APPLY", "1"), "retire-previous");
        assertThat(apply.code()).as(apply.out()).isZero();
        assertThat(apply.out()).contains("削除 " + stray0, "削除 5", "③").doesNotContain("user-");
        assertThat(shardKeys("cache-redis-0")).containsExactlyInAnyOrderElementsOf(owners.get("cache-redis-0"));
        assertThat(shardKeys("cache-redis-1")).containsExactlyInAnyOrderElementsOf(owners.get("cache-redis-1"));
    }

    @Test
    @DisplayName("🔴 retire-previous 는 두 링 기간 · 롤아웃이 끝난 뒤에만 — 아니면 아무것도 지우지 않고 멈춘다")
    void retireRefusesOutsidePhaseTwo() throws Exception {
        fakeKubectl();
        configMap("CACHE_REDIS_SHARDS", S0 + "," + S1);
        shard("cache-redis-0", keys());
        shard("cache-redis-1", List.of());
        Run noAlso = run(Map.of("APPLY", "1"), "retire-previous");
        assertThat(noAlso.code()).isNotZero();
        assertThat(noAlso.out()).contains("二つのリングの期間(②)でだけ");

        configMap("CACHE_REDIS_SHARDS_EVICT_ALSO", S0);
        Files.writeString(tmp.resolve("rollout-fail"), "");
        Run rolling = run(Map.of("APPLY", "1"), "retire-previous");
        assertThat(rolling.code()).isNotZero();
        assertThat(rolling.out()).contains("ロールアウトが終わっていない");
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).doesNotContain("UNLINK");
        assertThat(shardKeys("cache-redis-0")).hasSize(200);
    }

    @Test
    @DisplayName("🔴 flush — 모든 샤드(두 링 포함)에서 '<이름>::*' 만 · 건식이 기본, 닿지 않는 샤드는 알리고 계속")
    void flushRemovesOnlyThatCacheOnEveryShard() throws Exception {
        fakeKubectl();
        configMap("CACHE_REDIS_SHARDS", S0);
        configMap("CACHE_REDIS_SHARDS_EVICT_ALSO", S0 + "," + S1 + ",cache-redis-2@cache-redis-2.redis.svc.cluster.local:6379");
        shard("cache-redis-0", List.of("products::1", "products::2", "products_cache::3", "search_cache::products::4", "carts::7"));
        shard("cache-redis-1", List.of("products::9", "products:x"));   // cache-redis-2 는 없다 — 닿지 않음
        // [JA] cache-redis-2 はない — 届かない

        Run dry = run(Map.of(), "flush", "products");
        assertThat(dry.code()).as(dry.out()).isZero();
        assertThat(dry.out()).contains("乾式").containsPattern("cache-redis-0\\s+キー\\s+2\\n").containsPattern("cache-redis-1\\s+キー\\s+1\\n")
                .containsPattern("cache-redis-2\\s+⚠️ 届かない").doesNotContain("products::1");
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).doesNotContain("UNLINK");

        Run apply = run(Map.of("APPLY", "1"), "flush", "products");
        assertThat(apply.code()).as(apply.out()).isZero();
        assertThat(apply.out()).contains("削除 2", "削除 1");
        assertThat(shardKeys("cache-redis-0")).containsExactly("products_cache::3", "search_cache::products::4", "carts::7");
        assertThat(shardKeys("cache-redis-1")).containsExactly("products:x");
    }

    @Test
    @DisplayName("🔴 flush — 샤드가 꺼져 있으면 공용 Redis 에서 '<이름>::*' 만(세션 · 잠금은 그대로), 이름에 별표 · 콜론은 거절")
    void flushOnSharedRedisAndRejectsPatterns() throws Exception {
        fakeKubectl();
        String session = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0";
        shard("redis", List.of("products::1", session, "lock:order:1", "products_cache::2"));
        Run apply = run(Map.of("APPLY", "1"), "flush", "products");
        assertThat(apply.code()).as(apply.out()).isZero();
        assertThat(apply.out()).containsPattern("共用 Redis\\s+キー\\s+1").contains("削除 1");
        assertThat(shardKeys("redis")).containsExactly(session, "lock:order:1", "products_cache::2");

        for (String bad : new String[] { "", "*", "products::*", "lock:order", "a b" }) {
            Run r = run(Map.of("APPLY", "1"), "flush", bad);
            assertThat(r.code()).as(bad + " → " + r.out()).isNotZero();
            assertThat(r.out()).contains("キャッシュ名を渡してください");
        }
        assertThat(shardKeys("redis")).hasSize(3);
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** 2026-12-14 운영: 안내대로 `--restart a b` 를 붙여 넣자 b 가 버전으로 읽혀 ops/28 이 거절했다 — 서비스마다 --restart 를 쓴다. */
    // [JA] 案内どおり `--restart a b` を貼ると b が版として読まれ ops/28 が拒否した — サービスごとに --restart を書く
    @Test
    @DisplayName("ops/28 안내 문구 — --restart 하나에 서비스 하나(둘을 붙이면 둘째가 버전으로 읽힌다)")
    void restartHintsRepeatTheFlagPerService() throws Exception {
        java.util.regex.Pattern two = java.util.regex.Pattern.compile("--restart\\s+[a-z][a-z0-9-]*\\s+[a-z][a-z0-9-]*-service");
        List<String> bad = new ArrayList<>();
        for (String dir : List.of("ops", "k8s", "k8s-overlays", "docs")) {
            try (java.util.stream.Stream<Path> files = Files.walk(repoRoot().resolve(dir))) {
                for (Path p : files.filter(Files::isRegularFile).filter(x -> x.toString().matches(".*\\.(sh|ya?ml|md)")).toList()) {
                    if (two.matcher(Files.readString(p)).find()) {
                        bad.add(repoRoot().relativize(p).toString());
                    }
                }
            }
        }
        assertThat(bad).isEmpty();
    }
}
