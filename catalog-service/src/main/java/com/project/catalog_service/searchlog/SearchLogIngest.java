package com.project.catalog_service.searchlog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * 검색 비컨 한 통을 받아 세어도 되는 검색만 {@code search-performed} 로 보낸다(docs/103 §3 단계 0).
 *
 * <p>왜 서버가 아니라 화면이 보내나: 검색 1 · 2쪽은 Cloudflare 가 30초 앞단 캐시로 답한다(docs/91 §2-9) — 서버가 세면 자주 찾는
 * 검색어일수록 적게 센다. 그래서 화면이 결과를 받은 뒤 모아 보내고(캐시 밖 POST), 여기서 믿을 수 없는 값을 거른다.
 *
 * <p>신뢰 경계 — 브라우저가 보낸 것은 위조할 수 있고, 그 결과물(자동완성 제안)은 모든 손님에게 보인다(autocomplete poisoning):
 * <ol>
 *   <li>검색어는 정규화 · 개인정보 꼴은 버림({@link SearchLogTerms}).</li>
 *   <li>출처는 서버가 정한다 — 손님 IP 의 주간 해시({@link SearchOriginHasher}). 세션 id 는 화면이 만든 난수라 출처가 아니다.</li>
 *   <li>한 표: (주, 검색어, 출처, 세션) 마다 10분에 한 번 — Redis SET NX. 같은 검색을 되풀이해도 한 번.</li>
 *   <li>제안 후보는 서로 다른 출처 N 개 이상 · 금칙어 밖 · 서버가 다시 찾아 상품이 있는 검색어만 — 그 판정은 읽는 쪽
 *       ({@link SearchSuggestionCandidates}).</li>
 * </ol>
 * Redis · Kafka 에 닿지 못하면 버린다(분석용 — 검색을 막지 않는다). 검색어 값은 로그에 찍지 않는다.
 *
 * <p>[JA] 検索ビーコン一通を受け、数えてよい検索だけを search-performed に送る。画面が送るのは、検索の 1 · 2 ページ目を Cloudflare が
 * 30 秒キャッシュで返すため — サーバーで数えるとよく探される語ほど少なく数える。信頼境界: 出所はサーバーが決める(IP の週ハッシュ)、
 * 一票は (週, 語, 出所, セッション) ごとに 10 分に一回、提案候補の判定は読む側。Redis · Kafka に届かなければ捨てる。語の値はログに出さない。
 */
@Slf4j
@Service
public class SearchLogIngest {

    static final String VOTE_KEY = "catalog:search-log:vote:";
    static final Duration VOTE_WINDOW = Duration.ofMinutes(10);

    /** 계수기 {@code catalog_search_log_events_total{result=…}}. [JA] カウンターの結果ラベル。 */
    public enum Result { ACCEPTED, DUPLICATE, INVALID, PERSONAL, UNAVAILABLE, PUBLISH_FAILED, SYNTHETIC }

    /** 화면이 보낸 검색 하나 — 검색어와 화면이 본 결과 수. [JA] 画面が送った検索一件。 */
    public record Entry(String q, Integer results) {
    }

    private final SearchOriginHasher origins;
    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<Result, Counter> counters = new EnumMap<>(Result.class);

    @Autowired
    public SearchLogIngest(SearchOriginHasher origins, StringRedisTemplate redis,
            @Qualifier("searchLogKafkaTemplate") KafkaTemplate<String, String> kafka,
            ObjectMapper json, MeterRegistry meters) {
        this(origins, redis, kafka, json, meters, Clock.systemUTC());
    }

    SearchLogIngest(SearchOriginHasher origins, StringRedisTemplate redis, KafkaTemplate<String, String> kafka,
            ObjectMapper json, MeterRegistry meters, Clock clock) {
        this.origins = origins;
        this.redis = redis;
        this.kafka = kafka;
        this.json = json;
        this.clock = clock;
        for (Result r : Result.values()) {
            counters.put(r, Counter.builder("catalog.search_log.events")
                    .description("검색 비컨의 검색 — 보냄 · 거름 · 실패")
                    .tag("result", r.name().toLowerCase())
                    .register(meters));
        }
    }

    /** 비컨 한 통. 결과마다 센 수를 돌려준다(시험용). [JA] ビーコン一通。結果ごとの数を返す(試験用)。 */
    public Map<Result, Integer> accept(String sessionId, List<Entry> entries, String clientIp) {
        Map<Result, Integer> outcome = new EnumMap<>(Result.class);
        String origin = origins.hash(clientIp);
        Instant now = clock.instant();
        Set<String> seen = new HashSet<>();
        for (Entry e : entries) {
            Result r = one(e, sessionId, origin, now, seen);
            outcome.merge(r, 1, Integer::sum);
            counters.get(r).increment();
        }
        return outcome;
    }

    /**
     * 합성 요청(시험 · 탐침 · 매일 합성 고객 여정 — 머리 {@code X-Synthetic}, docs/118)의 비컨은 세지 않는다(docs/133 §7-2).
     * 검색 수 · 상위 검색어 · 자동완성 후보는 손님의 검색으로만 만든다. 몇 건을 버렸는지만 계수기에 남긴다.
     * 손님이 머리를 흉내 내면 자기 검색만 빠진다 — 비컨을 보내지 않는 것과 같다(남의 표를 지우거나 더하지 못한다).
     * [JA] 合成リクエストのビーコンは数えない。検索数 · 上位の語 · サジェスト候補は客の検索だけで作る。捨てた件数だけカウンターに残す。
     */
    public void skipSynthetic(int entries) {
        counters.get(Result.SYNTHETIC).increment(Math.max(0, entries));
    }

    private Result one(Entry e, String sessionId, String origin, Instant now, Set<String> seen) {
        String term = e == null ? null : SearchLogTerms.normalize(e.q());
        if (term == null) {
            return Result.INVALID;
        }
        if (SearchLogTerms.personalDataShaped(term)) {
            return Result.PERSONAL;
        }
        if (origin == null) {
            return Result.UNAVAILABLE;
        }
        if (!seen.add(term)) {
            return Result.DUPLICATE;
        }
        String week = SearchOriginHasher.weekOf(now).toString();
        try {
            Boolean first = redis.opsForValue().setIfAbsent(
                    VOTE_KEY + sha256(week + '\n' + term + '\n' + origin + '\n' + sessionId), "1", VOTE_WINDOW);
            if (!Boolean.TRUE.equals(first)) {
                return Result.DUPLICATE;
            }
        } catch (RuntimeException ex) {
            return Result.UNAVAILABLE;
        }
        boolean zero = e.results() != null && e.results() <= 0;
        String payload;
        try {
            payload = json.writeValueAsString(new SearchPerformedEvent(term, origin, zero, now.toEpochMilli(),
                    java.util.UUID.randomUUID().toString()));
        } catch (JsonProcessingException ex) {
            return Result.INVALID;
        }
        try {
            // 키 = 검색어 — 같은 검색어는 같은 파티션(집계가 한 컨슈머에 모인다). [JA] キー = 検索語 — 同じ語は同じパーティションへ。
            kafka.send(SearchLogTopics.TOPIC, term, payload).whenComplete((ok, failure) -> {
                if (failure != null) {
                    counters.get(Result.PUBLISH_FAILED).increment();
                    log.debug("검색 기록 전송 실패: {}", failure.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException ex) {
            // 브로커가 없으면 send() 가 Spring KafkaException 을 바로 던진다(B-100) — 버린다. [JA] ブローカーがなければ即例外 — 捨てる。
            return Result.PUBLISH_FAILED;
        }
        return Result.ACCEPTED;
    }

    static String sha256(String value) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
