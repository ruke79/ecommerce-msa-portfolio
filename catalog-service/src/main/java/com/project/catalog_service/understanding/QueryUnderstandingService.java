package com.project.catalog_service.understanding;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.project.common.feign.UpstreamCircuitBreakers;
import com.project.common.search.SearchTerms;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * 검색어의 해석 — 캐시(Redis 24시간) → 하루 상한 → 동시 상한 → 서킷 → 모델(1.5초) → 검증(docs/103 단계 1).
 *
 * <p><b>어떤 실패도 검색을 깨지 않는다</b>: 비어 있는 답을 돌려주고 부르는 쪽은 원래 결과로 답한다. 실패는 캐시하지 않는다(다음 사람이 다시 시도).
 * '상점에 없는 물건' 이라는 답은 캐시한다 — 그것도 답이다.
 *
 * <p>하루 상한은 Redis 를 셀 수 없으면 <b>부르지 않는다</b> — 세지 못하는 채 부르면 상한이 없는 것과 같다(돈이 드는 호출).
 * 전자우편 · 전화번호처럼 보이는 검색어와 긴 글은 바깥으로 보내지 않는다. 로그 · 지표에 검색어를 남기지 않고, 캐시 키는 해시다.
 *
 * <p>[JA] 検索語の解釈。どの失敗も検索を壊さない(空を返し、呼び出し側は元の結果で答える)。失敗はキャッシュしないが「店にない物」という答えはする。
 *      1 日の上限は Redis で数えられなければ呼ばない(お金のかかる呼び出し)。メール · 電話番号に見える検索語と長文は外に送らない。
 */
@Slf4j
@Service
public class QueryUnderstandingService {

    public static final String METRIC = "catalog.query.understanding";
    public static final String BREAKER = "gemini-query-understanding";
    static final String CACHE_PREFIX = "catalog:query-understanding:v1:";
    static final String DAILY_PREFIX = "catalog:query-understanding:calls:";
    static final Duration CACHE_TTL = Duration.ofHours(24);
    private static final Pattern LONG_NUMBER = Pattern.compile("(?:\\d[ \\-.()]*){8,}");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final QueryInterpreter interpreter;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final UnderstandingParser parser = new UnderstandingParser(UnderstandingParser.catalogTypes());
    private final CircuitBreaker breaker;
    private final Semaphore slots;
    private final long dailyLimit;
    private final Clock clock;

    @Autowired
    public QueryUnderstandingService(QueryInterpreter interpreter, StringRedisTemplate redis, MeterRegistry meters,
            @Value("${catalog.query-understanding.daily-limit:1000}") long dailyLimit,
            @Value("${catalog.query-understanding.max-concurrent:4}") int maxConcurrent) {
        this(interpreter, redis, meters, dailyLimit, maxConcurrent, Clock.systemUTC());
    }

    QueryUnderstandingService(QueryInterpreter interpreter, StringRedisTemplate redis, MeterRegistry meters, long dailyLimit,
            int maxConcurrent, Clock clock) {
        this.interpreter = interpreter;
        this.redis = redis;
        this.meters = meters;
        this.dailyLimit = dailyLimit;
        this.slots = new Semaphore(maxConcurrent);
        this.clock = clock;
        // 모델 쪽의 모든 실패를 센다(402 · 403 같은 4xx 도 — 키 · 결제가 막히면 부를수록 손님만 기다린다).
        // [JA] モデル側の失敗はすべて数える(402 · 403 も — 鍵 · 支払いが止まれば呼ぶほど客が待つだけ)。
        this.breaker = UpstreamCircuitBreakers.breaker(BREAKER,
                CircuitBreakerConfig.from(UpstreamCircuitBreakers.defaultConfig()).recordException(t -> true).build(), meters);
    }

    /**
     * 부를 수 있는가(키가 있다) — 없으면 기능 플래그도 평가하지 않는다.
     * [JA] 呼べるか(キーがある) — なければ機能フラグも評価しない。
     */
    public boolean available() {
        return interpreter.available();
    }

    /**
     * @param mayCall false 면 캐시만 본다 — 이어지는 쪽(2쪽부터)은 첫 쪽이 해석한 검색만 같은 조건으로 잇는다.
     *                [JA] false ならキャッシュだけ見る(2 ページ目以降)。
     */
    public Optional<QueryUnderstanding> understand(String rawTerm, boolean mayCall) {
        String term = SearchTerms.normalize(rawTerm);
        if (!interpreter.available() || rawTerm.length() > SearchTerms.MAX_LENGTH || !sendable(term)) {
            return Optional.empty();
        }
        String key = CACHE_PREFIX + hash(term);
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                count("cached");
                return Optional.of(JSON.readValue(cached, QueryUnderstanding.class));
            }
        } catch (RuntimeException e) {
            count("redis_error");
            return Optional.empty();
        }
        return mayCall ? call(term, key) : Optional.empty();
    }

    private Optional<QueryUnderstanding> call(String term, String key) {
        if (!slots.tryAcquire()) {
            count("busy");
            return Optional.empty();
        }
        Timer.Sample sample = Timer.start(meters);
        String outcome = "error";
        try {
            if (breaker.getState() == CircuitBreaker.State.OPEN) {
                outcome = "circuit_open";   // 열려 있으면 하루 몫을 쓰지 않는다. [JA] 開いている間は 1 日の枠を使わない。
                return Optional.empty();
            }
            if (!underDailyLimit()) {
                outcome = "daily_limit";
                return Optional.empty();
            }
            QueryUnderstanding understood = breaker.executeSupplier(() -> parser.parse(interpreter.interpret(term)));
            outcome = understood.productTypes().isEmpty() ? "nothing" : "understood";
            remember(key, understood);
            return Optional.of(understood);
        } catch (CallNotPermittedException e) {
            outcome = "circuit_open";
            return Optional.empty();
        } catch (RuntimeException e) {
            outcome = "timeout".equals(e.getMessage()) ? "timeout" : "error";
            log.warn("검색어 해석 실패 — 원래 결과로 답한다 ({}: {})", e.getClass().getSimpleName(), e.getMessage());
            return Optional.empty();
        } finally {
            slots.release();
            sample.stop(Timer.builder(METRIC).tag("outcome", outcome).register(meters));
        }
    }

    private boolean underDailyLimit() {
        String key = DAILY_PREFIX + LocalDate.now(clock);
        Long used = redis.opsForValue().increment(key);
        if (used != null && used == 1L) {
            redis.expire(key, Duration.ofDays(2));
        }
        return used != null && used <= dailyLimit;
    }

    private void remember(String key, QueryUnderstanding understood) {
        try {
            redis.opsForValue().set(key, JSON.writeValueAsString(understood), CACHE_TTL);
        } catch (RuntimeException e) {
            log.warn("검색어 해석을 캐시하지 못했다 ({})", e.getClass().getSimpleName());
        }
    }

    private void count(String outcome) {
        meters.counter(METRIC + ".skipped", "outcome", outcome).increment();
    }

    /**
     * 바깥으로 보내도 되는 검색어인가 — 검색 기록의 규칙({@link SearchTerms#personalDataShaped})보다 엄격하다: 글 속에 섞인 전화번호 ·
     * 주문 번호(숫자 8개 이상)와 {@code @} 도 보내지 않는다. [JA] 外に送ってよい検索語か — 検索ログの規則より厳しい。
     */
    static boolean sendable(String term) {
        return term != null && !SearchTerms.personalDataShaped(term) && term.indexOf('@') < 0 && !LONG_NUMBER.matcher(term).find();
    }

    static String hash(String term) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(term.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
