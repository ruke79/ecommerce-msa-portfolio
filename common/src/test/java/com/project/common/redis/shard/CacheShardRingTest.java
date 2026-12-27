package com.project.common.redis.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * docs/120 §5 단위 ① ~ ③ · §12-5 — 콘시스턴트 해싱의 두 성질(DDIA 2판 7장: 고르게 · 적게 옮김)과 파이썬과 같은 주인.
 * [JA] 一様 · 移動が少ない · 重み · Python と同じ主(共通の試験ベクトル)。
 */
@DisplayName("CacheShardRing — 가중 HRW: 고르게 · 적게 옮김 · 무게 · 파이썬과 같은 주인")
class CacheShardRingTest {

    private static final int KEYS = 10_000;

    private static List<CacheShardRing.Shard> shards(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append("cache-redis-").append(i).append("@cache-redis-").append(i).append(".redis.svc.cluster.local:6379");
        }
        return CacheShardRing.parse(sb.toString());
    }

    private static Map<String, Integer> spread(CacheShardRing ring) {
        Map<String, Integer> count = new HashMap<>();
        for (int i = 0; i < KEYS; i++) {
            count.merge(ring.ownerOf("search_cache::q" + i).id(), 1, Integer::sum);
        }
        return count;
    }

    @Test
    @DisplayName("① 고르게 — 키 1만 · 샤드 3 → 각 33% ± 3")
    void uniform() {
        Map<String, Integer> c = spread(new CacheShardRing(shards(3)));
        assertThat(c).hasSize(3);
        c.values().forEach(v -> assertThat(v).isBetween(3_033, 3_633));
    }

    @Test
    @DisplayName("② 적게 옮김 — 3 → 4 에서 주인이 바뀐 키 20 ~ 30%, 바뀐 키는 모두 새 샤드로(% N 이면 약 75%)")
    void minimalMovement() {
        CacheShardRing before = new CacheShardRing(shards(3));
        CacheShardRing after = new CacheShardRing(shards(4));
        int moved = 0;
        for (int i = 0; i < KEYS; i++) {
            String k = "search_cache::q" + i;
            String a = before.ownerOf(k).id(), b = after.ownerOf(k).id();
            if (!a.equals(b)) {
                moved++;
                assertThat(b).as("옮긴 키는 새 샤드로만 — 옛 샤드끼리 오가지 않는다").isEqualTo("cache-redis-3");
            }
        }
        assertThat(moved).isBetween(2_000, 3_000);
    }

    @Test
    @DisplayName("③ 무게 2:1:1 → 50 : 25 : 25 ± 3")
    void weighted() {
        CacheShardRing ring = new CacheShardRing(CacheShardRing.parse(
                "a@a.svc:6379*2,b@b.svc:6379,c@c.svc:6379"));
        Map<String, Integer> c = spread(ring);
        assertThat(c.get("a")).isBetween(4_700, 5_300);
        assertThat(c.get("b")).isBetween(2_200, 2_800);
        assertThat(c.get("c")).isBetween(2_200, 2_800);
    }

    @Test
    @DisplayName("주소를 바꿔도 키는 옮지 않는다 — 정체는 id")
    void idNotAddress() {
        CacheShardRing a = new CacheShardRing(CacheShardRing.parse("s0@old-host:6379,s1@h1:6379"));
        CacheShardRing b = new CacheShardRing(CacheShardRing.parse("s0@new-host.redis.svc:6380,s1@h1:6379"));
        for (int i = 0; i < 1_000; i++) {
            assertThat(b.ownerOf("k" + i).id()).isEqualTo(a.ownerOf("k" + i).id());
        }
    }

    @Test
    @DisplayName("§12-5 시험 벡터 — murmur3(Guava 대조값) · 주인이 파이썬과 비트까지 같다")
    void sharedVectors() throws Exception {
        JsonNode v;
        try (InputStream in = getClass().getResourceAsStream("/cache-shard-vectors.json")) {
            v = com.project.common.json.PlainJson.MAPPER.readTree(in);
        }
        for (JsonNode h : v.get("hashes")) {
            assertThat(Long.toUnsignedString(CacheShardRing.Murmur3.hash64(h.get("key").asString("").getBytes(StandardCharsets.UTF_8))))
                    .as("murmur3 %s", h.get("key").asString("")).isEqualTo(h.get("murmur3_64").asString(""));
        }
        Map<String, CacheShardRing> rings = new HashMap<>();
        v.get("rings").properties().iterator().forEachRemaining(e -> rings.put(e.getKey(), new CacheShardRing(CacheShardRing.parse(e.getValue().asString("")))));
        int checked = 0;
        for (JsonNode c : v.get("cases")) {
            for (var e : c.get("owners").properties()) {
                assertThat(rings.get(e.getKey()).ownerOf(c.get("key").asString("")).id())
                        .as("%s / %s", e.getKey(), c.get("key").asString("")).isEqualTo(e.getValue().asString(""));
                checked++;
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(400);
    }

    @Test
    @DisplayName("설정 꼴 — 빈 값은 꺼짐 · 틀린 꼴 · 겹친 id · 무게 범위는 거절")
    void parse() {
        assertThat(CacheShardRing.parse("")).isEmpty();
        assertThat(CacheShardRing.parse(null)).isEmpty();
        assertThat(CacheShardRing.parse(" a@h:1 , b@h2:2*3 ")).extracting(CacheShardRing.Shard::weight).containsExactly(1, 3);
        assertThatThrownBy(() -> CacheShardRing.parse("h:6379")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CacheShardRing.parse("a@h:6379*0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CacheShardRing(CacheShardRing.parse("a@h:1,a@h2:2"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CacheShardRing(List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
