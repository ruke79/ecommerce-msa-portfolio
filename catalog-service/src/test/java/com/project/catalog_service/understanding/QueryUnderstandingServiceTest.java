package com.project.catalog_service.understanding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("검색어 해석 — 캐시 · 하루 상한 · 동시 상한 · 서킷, 어떤 실패도 검색을 깨지 않는다")
class QueryUnderstandingServiceTest {

    private static final String SHOES = "{\"productTypes\":[\"Running Shoes\"],\"colors\":[\"Red\"],\"sizes\":[],\"priceMin\":null,\"priceMax\":37}";

    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final List<String> asked = new ArrayList<>();
    private volatile java.util.function.Function<String, String> model = t -> SHOES;
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final QueryInterpreter interpreter = new QueryInterpreter() {
        @Override
        public boolean available() {
            return true;
        }

        @Override
        public String interpret(String term) {
            synchronized (asked) {
                asked.add(term);
            }
            return model.apply(term);
        }
    };

    @BeforeEach
    void redis() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> store.get((String) i.getArgument(0)));
        when(ops.increment(anyString())).thenAnswer(i -> Long.valueOf(store.merge(i.getArgument(0), "1",
                (a, b) -> String.valueOf(Long.parseLong(a) + 1))));
        org.mockito.Mockito.doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(ops).set(anyString(), anyString(), any(Duration.class));
    }

    private QueryUnderstandingService service(long daily, int concurrent) {
        return new QueryUnderstandingService(interpreter, redis, meters, daily, concurrent,
                Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("🔴 같은 검색어(대소문자 · 공백만 다른 것)는 한 번만 묻는다 — 키에 검색어가 드러나지 않는다")
    void cached() {
        QueryUnderstandingService s = service(10, 2);
        assertThat(s.understand("Red  Shoes", true).orElseThrow().productTypes()).containsExactly("Running Shoes");
        assertThat(s.understand(" red shoes ", true).orElseThrow()).satisfies(u -> {
            assertThat(u.colorFamilies()).containsExactly("Red");
            assertThat(u.priceMax()).isEqualByComparingTo("37");
            assertThat(u.priceMin()).isNull();
        });
        assertThat(asked).containsExactly("red shoes");
        assertThat(store.keySet()).noneMatch(k -> k.contains("shoes"));
    }

    @Test
    @DisplayName("🔴 '상점에 없는 물건' 은 기억하고, 실패는 기억하지 않는다")
    void whatIsRemembered() {
        QueryUnderstandingService s = service(10, 2);
        model = t -> "{\"productTypes\":[]}";
        assertThat(s.understand("unicorn", true).orElseThrow().productTypes()).isEmpty();
        s.understand("unicorn", true);
        assertThat(asked).hasSize(1);

        model = t -> {
            throw new GeminiQueryInterpreter.InterpreterFailure("timeout");
        };
        assertThat(s.understand("shoes", true)).isEmpty();
        model = t -> SHOES;
        assertThat(s.understand("shoes", true)).isPresent();
        assertThat(meters.get(QueryUnderstandingService.METRIC).tag("outcome", "timeout").timer().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 이어지는 쪽(mayCall=false)은 캐시만 본다")
    void laterPagesNeverCall() {
        QueryUnderstandingService s = service(10, 2);
        assertThat(s.understand("shoes", false)).isEmpty();
        assertThat(asked).isEmpty();
        s.understand("shoes", true);
        assertThat(s.understand("shoes", false)).isPresent();
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("🔴 하루 상한을 넘으면 부르지 않는다")
    void dailyLimit() {
        QueryUnderstandingService s = service(2, 2);
        for (String t : new String[] { "a1", "a2", "a3", "a4" }) {
            s.understand(t, true);
        }
        assertThat(asked).containsExactly("a1", "a2");
    }

    @Test
    @DisplayName("🔴 Redis 가 없으면 부르지 않는다 — 세지 못하면 상한이 없는 것과 같다")
    void redisDown() {
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        assertThat(service(10, 2).understand("shoes", true)).isEmpty();
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("🔴 모델이 계속 실패하면 서킷이 열려 더 부르지 않고, 하루 몫도 쓰지 않는다")
    void breaker() {
        QueryUnderstandingService s = service(1000, 2);
        model = t -> {
            throw new GeminiQueryInterpreter.InterpreterFailure("status 402");
        };
        for (int i = 0; i < 30; i++) {
            assertThat(s.understand("term " + i, true)).isEmpty();
        }
        assertThat(asked).hasSize(10);
        assertThat(store.get(QueryUnderstandingService.DAILY_PREFIX + "2027-01-01")).isEqualTo("10");
    }

    @Test
    @DisplayName("🔴 동시 상한 — 자리가 없으면 기다리지 않고 원래 결과로")
    void concurrencyLimit() throws Exception {
        QueryUnderstandingService s = service(10, 1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        model = t -> {
            inside.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SHOES;
        };
        Thread first = new Thread(() -> s.understand("first", true));
        first.start();
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(s.understand("second", true)).isEmpty();
        release.countDown();
        first.join(5000);
        model = t -> SHOES;
        assertThat(s.understand("third", true)).as("자리를 돌려준다").isPresent();
        assertThat(asked).containsExactly("first", "third");
    }

    @Test
    @DisplayName("🔴 전자우편 · 전화번호 · 긴 번호 · 긴 글은 바깥으로 보내지 않는다 — 사이즈 · 가격은 보낸다")
    void personalDataStaysInside() {
        for (String no : new String[] { "someone@example.com", "010-1234-5678", "주문 20270101123456", "a".repeat(101), " " }) {
            assertThat(service(10, 2).understand(no, true)).as(no).isEmpty();
        }
        assertThat(asked).isEmpty();
        for (String yes : new String[] { "나이키 270 러닝화", "50000원 이하 가방", "30000 ~ 50000원 운동화" }) {
            assertThat(QueryUnderstandingService.sendable(yes)).as(yes).isTrue();
        }
    }
}
