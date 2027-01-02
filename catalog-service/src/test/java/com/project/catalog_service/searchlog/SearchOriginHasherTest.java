package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;

@DisplayName("검색 기록 출처 — IP 의 주간 HMAC, 소금은 Redis 에서 모든 파드가 같이")
class SearchOriginHasherTest {

    /** SET NX · GET 만 흉내 내는 Redis — 두 파드가 같은 저장소를 본다. [JA] SET NX · GET だけを真似る Redis — 二つの Pod が同じ保存先を見る。 */
    @SuppressWarnings("unchecked")
    private static StringRedisTemplate redis(Map<String, String> store) {
        StringRedisTemplate t = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(t.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(i -> store.putIfAbsent(i.getArgument(0), i.getArgument(1)) == null);
        when(ops.get(anyString())).thenAnswer(i -> store.get((String) i.getArgument(0)));
        return t;
    }

    private static Clock at(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }

    @Test
    @DisplayName("같은 주 · 같은 IP 는 파드가 달라도 같은 해시, 다른 IP 는 다르다 — IP 원문은 없다")
    void samePodsSameWeekSameHash() {
        Map<String, String> store = new HashMap<>();
        SearchOriginHasher podA = new SearchOriginHasher(redis(store), at("2026-11-25T10:00:00Z"));
        SearchOriginHasher podB = new SearchOriginHasher(redis(store), at("2026-11-29T23:00:00Z"));
        String a = podA.hash("203.0.113.7");
        // 🐛 예전에는 doesNotContain("203") — 무작위 소금의 16진수 32자에 '203' 이 우연히 들 확률이 약 0.7% 라 가끔 실패했다
        //    (2026-12-04 CI 47266158335, 화면만 바꾼 커밋). 보려던 것은 'IP 원문이 남지 않는다' — 원문 전체 · 16진수만.
        // [JA] 🐛 以前は doesNotContain("203") — ランダムな塩の 16 進数 32 文字に '203' が偶然入る確率が約 0.7% で、時々失敗した
        //      (2026-12-04 CI 47266158335、画面だけ変えたコミット)。見たかったのは「IP の原文が残らない」こと — 原文全体 · 16 進数だけ。
        assertThat(a).hasSize(32).matches("[0-9a-f]{32}").doesNotContain("203.0.113.7");
        assertThat(podB.hash("203.0.113.7")).isEqualTo(a);
        assertThat(podA.hash("203.0.113.8")).isNotEqualTo(a);
        assertThat(store).containsOnlyKeys(SearchOriginHasher.SALT_KEY + "2026-11-23");
    }

    @Test
    @DisplayName("🔴 IPv6 한 회선(/64)은 주소를 바꿔도 출처 하나 — 이웃 회선은 다르다")
    void ipv6LineIsOneOrigin() {
        SearchOriginHasher hasher = new SearchOriginHasher(redis(new HashMap<>()), at("2026-11-25T10:00:00Z"));
        String line = hasher.hash("2001:db8:1:2::1");
        assertThat(hasher.hash("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).isEqualTo(line);
        assertThat(hasher.hash("2001:db8:1:3::1")).isNotEqualTo(line);
    }

    @Test
    @DisplayName("주가 바뀌면 같은 IP 도 다른 해시 — 주를 넘어 한 사람을 잇지 않는다")
    void nextWeekDifferentHash() {
        Map<String, String> store = new HashMap<>();
        String thisWeek = new SearchOriginHasher(redis(store), at("2026-11-29T23:59:59Z")).hash("203.0.113.7");
        String nextWeek = new SearchOriginHasher(redis(store), at("2026-11-30T00:00:01Z")).hash("203.0.113.7");
        assertThat(nextWeek).isNotEqualTo(thisWeek);
        assertThat(SearchOriginHasher.weekOf(Instant.parse("2026-11-30T00:00:01Z"))).isEqualTo(LocalDate.of(2026, 11, 30));
    }

    @Test
    @DisplayName("Redis 에 닿지 못하면 null — 파드마다 다른 소금으로 세지 않는다")
    @SuppressWarnings("unchecked")
    void noSaltNoHash() {
        StringRedisTemplate t = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(t.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), eq(SearchOriginHasher.SALT_TTL)))
                .thenThrow(new RedisConnectionFailureException("down"));
        assertThat(new SearchOriginHasher(t, at("2026-11-25T10:00:00Z")).hash("203.0.113.7")).isNull();
    }

    @Test
    @DisplayName("IP 는 CF-Connecting-IP → X-Forwarded-For 첫 항목 → 연결 주소 (게이트웨이 유입 제한 키와 같은 순서)")
    void clientIpOrder() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("10.42.0.9");
        assertThat(SearchOriginHasher.clientIp(r)).isEqualTo("10.42.0.9");
        r.addHeader("X-Forwarded-For", "198.51.100.1, 10.42.0.1");
        assertThat(SearchOriginHasher.clientIp(r)).isEqualTo("198.51.100.1");
        r.addHeader("CF-Connecting-IP", " 203.0.113.7 ");
        assertThat(SearchOriginHasher.clientIp(r)).isEqualTo("203.0.113.7");
    }
}
