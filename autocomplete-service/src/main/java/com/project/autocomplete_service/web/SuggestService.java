package com.project.autocomplete_service.web;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.project.autocomplete_service.config.AutocompleteProperties;
import com.project.autocomplete_service.engine.EngineSelector;
import com.project.autocomplete_service.engine.SuggestEngine;
import com.project.common.search.SearchTerms;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * 제안 한 번 — 정규화 → 엔진 고르기 → 파드 캐시 → 엔진. 엔진이 닿지 않으면 <b>빈 제안</b>(예외를 밖으로 내지 않는다, docs/105 §7).
 *
 * <p>지표 {@code autocomplete_suggest_seconds{engine,result}} — <b>엔진을 부른 시간만</b>(파드 캐시 적중은 빼고 — 엔진 비교가 캐시에
 * 가려지지 않게, docs/105 §14-4 ②). result 는 hit(제안 있음) · empty(없음) · error(엔진 실패 → 빈 제안). 손님이 겪는 시간은 게이트웨이
 * 라우트 지표(routeId=autocomplete-service)가 잰다. 파드 캐시 적중률은 {@code autocomplete_requests_total{engine,cache}}.
 * 경계 버킷은 SLO {@code autocomplete}(99% ≤ 100ms, docs/105 §7)에 맞춘다(application.yml 의 distribution.slo).
 *
 * <p>[JA] 提案一回 — 正規化 → エンジン選択 → Pod キャッシュ → エンジン。届かなければ空の提案(例外を外に出さない)。
 */
public class SuggestService {

    /** 응답. [JA] 応答。 */
    public record Result(String q, String engine, List<String> suggestions, boolean degraded) {
    }

    private static final Logger log = LoggerFactory.getLogger(SuggestService.class);

    private final AutocompleteProperties props;
    private final EngineSelector selector;
    private final MeterRegistry meters;
    private final Cache<String, List<String>> local;
    private volatile long lastWarn;

    public SuggestService(AutocompleteProperties props, EngineSelector selector, MeterRegistry meters) {
        this.props = props;
        this.selector = selector;
        this.meters = meters;
        this.local = Caffeine.newBuilder().maximumSize(20_000)
                .expireAfterWrite(props.localCacheTtl().toMillis(), TimeUnit.MILLISECONDS).build();
        for (SuggestEngine e : selector.deployed()) {
            for (String r : List.of("hit", "empty", "error")) {
                Timer.builder("autocomplete.suggest").tag("engine", e.name()).tag("result", r).register(meters);
            }
            for (String c : List.of("hit", "miss")) {
                meters.counter("autocomplete.requests", "engine", e.name(), "cache", c);
            }
        }
    }

    public Result suggest(String raw, int limit, String engineOverride) {
        String q = SearchTerms.normalize(raw);
        int n = Math.max(1, Math.min(limit, props.maxLimit()));
        if (q == null || SearchTerms.personalDataShaped(q)) {
            return new Result(q == null ? "" : q, "", List.of(), false);
        }
        SuggestEngine engine = selector.select(q, engineOverride);
        String key = engine.name() + '\u0000' + n + '\u0000' + q;
        List<String> cached = local.getIfPresent(key);
        if (cached != null) {
            meters.counter("autocomplete.requests", "engine", engine.name(), "cache", "hit").increment();
            return new Result(q, engine.name(), cached, false);
        }
        meters.counter("autocomplete.requests", "engine", engine.name(), "cache", "miss").increment();
        long start = System.nanoTime();
        try {
            List<String> out = engine.suggest(q, n);
            local.put(key, out);
            meters.timer("autocomplete.suggest", "engine", engine.name(), "result", out.isEmpty() ? "empty" : "hit")
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return new Result(q, engine.name(), out, false);
        } catch (RuntimeException e) {
            meters.timer("autocomplete.suggest", "engine", engine.name(), "result", "error")
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            long now = System.nanoTime();
            if (now - lastWarn > TimeUnit.MINUTES.toNanos(1)) {   // 엔진이 죽으면 요청마다 — 분마다 한 줄
            // [JA] エンジンが落ちると要求ごとに — 1 分に 1 行
                lastWarn = now;
                log.warn("자동완성 {} 엔진 실패 — 빈 제안으로 답한다: {}", engine.name(), e.toString());
            }
            return new Result(q, engine.name(), List.of(), true);   // 실패는 캐시에 넣지 않는다 — 엔진이 돌아오면 바로
            // [JA] 失敗はキャッシュに入れない — エンジンが戻ればすぐ
        }
    }
}
