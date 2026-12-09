package com.project.autocomplete_service.dictionary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.autocomplete_service.config.AutocompleteProperties;
import com.project.autocomplete_service.engine.EngineSelector;
import com.project.autocomplete_service.engine.FakeEngine;
import com.project.autocomplete_service.engine.SuggestEngine;
import com.project.autocomplete_service.engine.TrieRedisEngine;
import com.project.autocomplete_service.source.CatalogTermsClient;

import dev.openfeature.sdk.OpenFeatureAPI;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("SuggestionBuilder — 지문이 바뀔 때 · 빈 엔진 · 백업 창 · 잠금 · 엔진 하나의 실패")
class SuggestionBuilderTest {

    private static final AutocompleteProperties PROPS = new AutocompleteProperties(10, 10, 30, Duration.ofSeconds(1),
            new AutocompleteProperties.Redis(true, "x", 1, "", false, Duration.ofSeconds(1), 0.4, Duration.ofDays(1)),
            new AutocompleteProperties.Es(true, "", "ac-suggest", Duration.ofSeconds(1), true, "", ""),
            new AutocompleteProperties.Build(true, Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMinutes(1), 2, 6));

    private final FakeEngine trie = new FakeEngine("trie", true);
    private final FakeEngine es = new FakeEngine("es", true);
    private final AtomicInteger reads = new AtomicInteger();
    private String version = "v1";

    private SuggestionBuilder builder(int hourUtc, boolean lock) {
        TrieRedisEngine lockHolder = mock(TrieRedisEngine.class);
        when(lockHolder.tryLock(anyString(), any())).thenReturn(lock);
        Clock clock = Clock.fixed(Instant.parse("2026-11-29T00:00:00Z").plus(Duration.ofHours(hourUtc)), ZoneOffset.UTC);
        return new SuggestionBuilder(PROPS, () -> {
            reads.incrementAndGet();
            return new CatalogTermsClient.Snapshot(version, List.of(new CatalogTermsClient.Term("laptop", "en", 5, "catalog")));
        }, new EngineSelector(OpenFeatureAPI.getInstance().getClient("none"), List.of(trie, es)), lockHolder,
                new SimpleMeterRegistry(), clock);
    }

    @Test
    @DisplayName("빈 엔진은 만들고, 같은 지문이면 다시 만들지 않고, 지문이 바뀌면 다시 만든다")
    void buildsOnEmptyAndOnVersionChangeOnly() {
        SuggestionBuilder b = builder(10, true);
        assertThat(b.runOnce()).containsExactlyInAnyOrder("trie", "es");
        assertThat(b.runOnce()).isEmpty();
        version = "v2";
        assertThat(b.runOnce()).containsExactlyInAnyOrder("trie", "es");
        assertThat(trie.builds).containsExactly("v1", "v2");
    }

    @Test
    @DisplayName("🔴 백업 창(UTC 2 ~ 6시)에는 세대가 있는 엔진을 다시 만들지 않는다 — 빈 엔진만 채운다")
    void quietWindowOnlyFillsEmptyEngines() {
        trie.generation = new SuggestEngine.Generation("old", "v0", Instant.parse("2026-11-28T00:00:00Z"), 1);
        assertThat(builder(3, true).runOnce()).containsExactly("es");
        assertThat(trie.builds).isEmpty();

        es.generation = new SuggestEngine.Generation("old", "v0", Instant.parse("2026-11-28T00:00:00Z"), 1);
        assertThat(builder(3, true).runOnce()).isEmpty();
        assertThat(reads).as("창 안 · 빈 엔진 없음 — 원본도 읽지 않는다").hasValue(1);
    }

    @Test
    @DisplayName("🔴 검색어 0 개인 세대(사전을 넣기 전에 만든 것)는 빈 엔진 — 백업 창 안에서도 새 사전으로 다시 만든다")
    void zeroTermGenerationCountsAsEmpty() {
        trie.generation = new SuggestEngine.Generation("old", "v0", Instant.parse("2026-11-29T02:30:00Z"), 0);
        es.generation = new SuggestEngine.Generation("old", "v0", Instant.parse("2026-11-29T02:30:00Z"), 0);
        assertThat(builder(3, true).runOnce()).containsExactlyInAnyOrder("trie", "es");
    }

    @Test
    @DisplayName("🔴 잠금을 못 잡으면(다른 파드가 만드는 중) 원본을 읽지도 만들지도 않는다")
    void noLockNoBuild() {
        assertThat(builder(10, false).runOnce()).isEmpty();
        assertThat(reads).hasValue(0);
        assertThat(trie.builds).isEmpty();
    }

    @Test
    @DisplayName("한 엔진이 실패해도 다른 엔진은 만든다 — 실패한 쪽은 지금 세대 그대로")
    void oneEngineFailureDoesNotStopTheOther() {
        es.failBuild = new IllegalStateException("es down");
        assertThat(builder(10, true).runOnce()).containsExactly("trie");
        assertThat(es.generation).isNull();
    }

    @Test
    @DisplayName("지문이 같아도 maxAge(24시간)보다 오래된 세대는 다시 만든다")
    void rebuildsOldGenerations() {
        trie.generation = new SuggestEngine.Generation("old", "v1", Instant.parse("2026-11-27T00:00:00Z"), 1);
        es.generation = new SuggestEngine.Generation("old", "v1", Instant.parse("2026-11-29T09:00:00Z"), 1);
        assertThat(builder(10, true).runOnce()).containsExactly("trie");
    }
}
