package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import tools.jackson.databind.json.JsonMapper;
import com.project.catalog_service.searchlog.SearchLogIngest.Entry;
import com.project.catalog_service.searchlog.SearchLogIngest.Result;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;

@DisplayName("검색 비컨 받기 — 세션당 10분 한 표 · 개인정보 꼴 버림 · 출처 없으면 세지 않음")
class SearchLogIngestTest {

    private final Map<String, String> redisStore = new HashMap<>();
    private final List<String> sent = new ArrayList<>();
    private final SearchOriginHasher origins = mock(SearchOriginHasher.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final JsonMapper json = com.project.common.json.PlainJson.MAPPER;
    private SearchLogIngest ingest;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(i -> redisStore.putIfAbsent(i.getArgument(0), i.getArgument(1)) == null);
        when(origins.hash(anyString())).thenAnswer(i -> SearchLogIngest.sha256(i.getArgument(0)));
        when(kafka.send(eq(SearchLogTopics.TOPIC), anyString(), anyString())).thenAnswer(i -> {
            sent.add(i.getArgument(2));
            return CompletableFuture.completedFuture(null);
        });
        ingest = new SearchLogIngest(origins, redis, kafka, json, new SimpleMeterRegistry(),
                Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("같은 세션 · 같은 출처가 같은 검색어를 되풀이해도 한 번 — 다른 세션은 따로 센다")
    void oneVotePerSessionWindow() throws Exception {
        assertThat(ingest.accept("session-aaaa", List.of(new Entry("Dress", 3)), "203.0.113.7")).containsEntry(Result.ACCEPTED, 1);
        assertThat(ingest.accept("session-aaaa", List.of(new Entry(" dress ", 3)), "203.0.113.7")).containsEntry(Result.DUPLICATE, 1);
        assertThat(ingest.accept("session-bbbb", List.of(new Entry("dress", 0)), "203.0.113.7")).containsEntry(Result.ACCEPTED, 1);
        assertThat(sent).hasSize(2);
        SearchPerformedEvent first = json.readValue(sent.get(0), SearchPerformedEvent.class);
        assertThat(first.term()).isEqualTo("dress");
        assertThat(first.zero()).isFalse();
        assertThat(json.readValue(sent.get(1), SearchPerformedEvent.class).zero()).isTrue();
        // 🔴 레코드마다 id — 컨슈머가 재전달을 거르는 열쇠(SearchLogStore). 검색마다 다르다
        // [JA] 🔴 レコードごとに id — コンシューマが再配信を弾く鍵(SearchLogStore)。検索ごとに異なる
        assertThat(first.id()).hasSize(36).isNotEqualTo(json.readValue(sent.get(1), SearchPerformedEvent.class).id());
        // 값에 IP · 세션 id 가 없다 — 출처 해시뿐
        // [JA] 値に IP · セッション id がない — 出所ハッシュだけ
        assertThat(sent).noneMatch(s -> s.contains("session-") || s.contains("203.0.113.7"));
    }

    @Test
    @DisplayName("한 통 안의 같은 검색어 · 빈 검색어 · 이메일 꼴은 보내지 않는다")
    void filtersInsideOneBeacon() {
        Map<Result, Integer> r = ingest.accept("session-aaaa", List.of(new Entry("bag", 1), new Entry("BAG", 1),
                new Entry("  ", 1), new Entry(null, 1), new Entry("me@example.com", 0)), "203.0.113.7");
        assertThat(r).containsEntry(Result.ACCEPTED, 1).containsEntry(Result.DUPLICATE, 1)
                .containsEntry(Result.INVALID, 2).containsEntry(Result.PERSONAL, 1);
        assertThat(sent).hasSize(1);
    }

    @Test
    @DisplayName("출처(소금)를 얻지 못하면 아무것도 보내지 않는다")
    void noOriginNothingSent() {
        when(origins.hash(anyString())).thenReturn(null);
        assertThat(ingest.accept("session-aaaa", List.of(new Entry("bag", 1)), "203.0.113.7")).containsEntry(Result.UNAVAILABLE, 1);
        verify(kafka, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("브로커가 없어 send() 가 바로 던져도(Spring KafkaException, B-100) 비컨 요청은 실패하지 않는다")
    void brokerDownIsCountedNotThrown() {
        when(kafka.send(anyString(), anyString(), anyString())).thenThrow(new KafkaException("no broker"));
        assertThat(ingest.accept("session-aaaa", List.of(new Entry("bag", 1), new Entry("hat", 1)), "203.0.113.7"))
                .containsEntry(Result.PUBLISH_FAILED, 2);
        verify(kafka, times(2)).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("합성 요청의 비컨은 버린 수만 센다(result=synthetic) — 아무것도 보내지 않고 표도 남기지 않는다")
    void syntheticBeaconsAreOnlyCounted() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SearchLogIngest counted = new SearchLogIngest(origins, mock(StringRedisTemplate.class), kafka, json, meters,
                Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC));

        counted.skipSynthetic(3);

        assertThat(meters.get("catalog.search_log.events").tag("result", "synthetic").counter().count()).isEqualTo(3.0);
        assertThat(meters.get("catalog.search_log.events").tag("result", "accepted").counter().count()).isZero();
        assertThat(sent).isEmpty();
        assertThat(redisStore).isEmpty();
    }
}
