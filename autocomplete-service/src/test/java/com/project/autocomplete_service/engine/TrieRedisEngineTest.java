package com.project.autocomplete_service.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.autocomplete_service.config.AutocompleteProperties;

/**
 * 실제 Redis(전용 인스턴스와 같은 설정 — noeviction · 영속화 끔 · 비밀번호)로 Trie 세대를 만들고 바꾼다.
 * [JA] 実際の Redis(専用インスタンスと同じ設定)で Trie の世代を作って切り替える。
 */
@Tag("containers")
@Testcontainers
@DisplayName("Trie 엔진(전용 Redis) — 세대를 다 쓴 뒤 한 번에 바꾸고 · 옛 세대를 지우고 · 넘치면 쓰지 않는다")
class TrieRedisEngineTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", "testpw", "--maxmemory", "64mb",
                    "--maxmemory-policy", "noeviction", "--save", "", "--appendonly", "no");

    private TrieRedisEngine engine;

    private static AutocompleteProperties props(double share) {
        return new AutocompleteProperties(10, 10, 30, Duration.ofSeconds(1),
                new AutocompleteProperties.Redis(true, redis.getHost(), redis.getMappedPort(6379), "testpw", false,
                        Duration.ofSeconds(2), share, Duration.ofDays(1)),
                new AutocompleteProperties.Es(false, "", "ac-suggest", Duration.ofSeconds(1), true, "", ""),
                new AutocompleteProperties.Build(true, Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMinutes(1), 2, 6));
    }

    private static PrefixTable table(String... termWeight) {
        List<PrefixTable.Entry> in = new ArrayList<>();
        for (int i = 0; i < termWeight.length; i += 2) {
            in.add(new PrefixTable.Entry(termWeight[i], Integer.parseInt(termWeight[i + 1])));
        }
        return PrefixTable.build(in, 10, 30);
    }

    @BeforeEach
    void setUp() {
        engine = new TrieRedisEngine(props(0.4));
        for (String g : engine.generations()) {
            engine.dropGeneration(g);
        }
        engine.unlock("x");
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    @Test
    @DisplayName("빈 엔진은 빈 제안 · 세대 없음, 만든 뒤에는 무게 순서로 · 원본 지문과 함께")
    void buildThenSuggest() {
        assertThat(engine.suggest("la", 5)).isEmpty();
        engine.build(table("laptop", "50", "lamp", "90", "gaming laptop", "70"), "v1");

        assertThat(engine.suggest("la", 5)).containsExactly("lamp", "laptop");
        assertThat(engine.suggest("ga", 5)).containsExactly("gaming laptop");
        assertThat(engine.current().version()).isEqualTo("v1");
        assertThat(engine.current().terms()).isEqualTo(3);
    }

    @Test
    @DisplayName("🔴 새 세대는 다 쓴 뒤 ac:current 를 옮긴다 · 바로 앞 세대 하나만 남기고 더 옛 세대는 지운다")
    void swapsAtomicallyAndKeepsOnlyPrevious() throws Exception {
        SuggestEngine.Generation g1 = engine.build(table("alpha", "1"), "v1");
        Thread.sleep(5);
        SuggestEngine.Generation g2 = engine.build(table("beta", "1"), "v2");
        Thread.sleep(5);
        SuggestEngine.Generation g3 = engine.build(table("gamma", "1"), "v3");

        assertThat(engine.generations()).containsExactlyInAnyOrder(g2.id(), g3.id());
        assertThat(engine.generations()).doesNotContain(g1.id());
        Thread.sleep(5100);   // 파드 메모리의 세대 id(5초)가 지난 뒤에도 새 세대
        // [JA] Pod メモリの世代 id(5 秒)が過ぎた後も新しい世代
        assertThat(engine.suggest("g", 5)).containsExactly("gamma");
        assertThat(engine.suggest("b", 5)).isEmpty();
    }

    @Test
    @DisplayName("🔴 예상 크기가 maxmemory × 몫을 넘으면 쓰지 않는다 — 지금 세대 그대로(noeviction 에서 반쪽 세대를 만들지 않게)")
    void refusesWhenGenerationWouldNotFit() {
        engine.build(table("keep", "1"), "v1");
        TrieRedisEngine tiny = new TrieRedisEngine(props(0.000001));
        try {
            assertThatThrownBy(() -> tiny.build(table("new one", "1"), "v2")).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maxmemory");
            assertThat(tiny.current().version()).isEqualTo("v1");
            assertThat(tiny.generations()).hasSize(1);
        } finally {
            tiny.close();
        }
    }

    @Test
    @DisplayName("빌드 잠금은 한 파드만 — 놓으면 다른 파드가 잡는다, 남의 잠금은 놓지 않는다")
    void lockIsExclusive() {
        assertThat(engine.tryLock("a", Duration.ofSeconds(30))).isTrue();
        assertThat(engine.tryLock("b", Duration.ofSeconds(30))).isFalse();
        engine.unlock("b");
        assertThat(engine.tryLock("b", Duration.ofSeconds(30))).isFalse();
        engine.unlock("a");
        assertThat(engine.tryLock("b", Duration.ofSeconds(30))).isTrue();
        engine.unlock("b");
    }
}
