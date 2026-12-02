package com.project.autocomplete_service.dictionary;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import com.project.autocomplete_service.config.AutocompleteProperties;
import com.project.autocomplete_service.engine.EngineSelector;
import com.project.autocomplete_service.engine.PrefixTable;
import com.project.autocomplete_service.engine.SuggestEngine;
import com.project.autocomplete_service.engine.TrieRedisEngine;
import com.project.autocomplete_service.source.CatalogTermsClient;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 사전 다시 만들기 — catalog 의 원본 지문({@code version})이 바뀌었거나, 엔진이 비었거나(전용 Redis 는 영속화를 끈다 — 파드가 다시
 * 뜨면 빈다), 세대가 {@code maxAge} 보다 오래되면(docs/105 §14-3 '매일 한 번' + 바뀔 때).
 *
 * <ul>
 *   <li>여러 파드 가운데 하나만 — 전용 Redis 의 잠금(SET NX PX). Redis 가 없으면 ES 도 만들지 않는다(두 파드가 겹쳐 만들지 않게).</li>
 *   <li>백업 창(UTC {@code quietStartUtc} ~ {@code quietEndUtc} 시)에는 만들지 않는다 — 데이터 노드에서 스탠바이 WAL 재생 · 백업과
 *       IO 를 다투지 않게(docs/105 §13-2). 단 엔진이 <b>비었으면</b> 창 안에서도 만든다(빈 제안이 몇 시간 이어지지 않게).</li>
 *   <li>엔진 하나가 실패해도 다른 엔진은 만든다 — 실패한 엔진은 지금 세대 그대로(빈 제안이 아니다).</li>
 *   <li>지표: {@code autocomplete_build_total{engine,result}} · {@code autocomplete_generation_age_seconds{engine}}(세대가 없으면 NaN).</li>
 * </ul>
 *
 * <p>[JA] 辞書の作り直し — 元の指紋が変わった · エンジンが空 · 世代が古いとき。複数 Pod のうち一つだけ(専用 Redis のロック)。
 * バックアップの窓では作らない(ただしエンジンが空なら作る)。一つのエンジンが失敗しても他は作る。
 */
public class SuggestionBuilder {

    private static final Logger log = LoggerFactory.getLogger(SuggestionBuilder.class);

    private final AutocompleteProperties props;
    private final Supplier<CatalogTermsClient.Snapshot> source;
    private final EngineSelector engines;
    private final TrieRedisEngine lockHolder;
    private final MeterRegistry meters;
    private final Clock clock;
    private final String owner = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, Instant> builtAt = new ConcurrentHashMap<>();

    public SuggestionBuilder(AutocompleteProperties props, Supplier<CatalogTermsClient.Snapshot> source, EngineSelector engines,
            TrieRedisEngine lockHolder, MeterRegistry meters, Clock clock) {
        this.props = props;
        this.source = source;
        this.engines = engines;
        this.lockHolder = lockHolder;
        this.meters = meters;
        this.clock = clock;
        for (SuggestEngine e : engines.deployed()) {
            Gauge.builder("autocomplete.generation.age", builtAt, m -> {
                Instant t = m.get(e.name());
                return t == null ? Double.NaN : Duration.between(t, clock.instant()).toSeconds();
            }).tag("engine", e.name()).baseUnit("seconds")
                    .description("자동완성 세대의 나이 — NaN 이면 이 파드가 아직 세대를 보지 못했다").register(meters);
            for (String result : List.of("built", "skipped", "failed")) {
                Counter.builder("autocomplete.build").tag("engine", e.name()).tag("result", result).register(meters);
            }
        }
    }

    @Scheduled(initialDelayString = "${autocomplete.build.initial-delay:30s}",
            fixedDelayString = "${autocomplete.build.check-interval:10m}")
    public void scheduled() {
        if (!props.build().enabled()) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("자동완성 사전 빌드 확인 실패 — 다음 주기에 다시: {}", e.toString());
        }
    }

    /** 한 번 — 만든 엔진 이름 목록. [JA] 一回 — 作ったエンジン名の一覧。 */
    public List<String> runOnce() {
        List<SuggestEngine> targets = engines.deployed();
        List<SuggestEngine> due = new ArrayList<>();
        boolean anyEmpty = false;
        for (SuggestEngine e : targets) {
            SuggestEngine.Generation g;
            try {
                g = e.current();
            } catch (RuntimeException ex) {
                log.warn("자동완성 {} 세대를 읽지 못함: {}", e.name(), ex.toString());
                continue;
            }
            // 검색어 0 개인 세대도 '빈' 엔진이다 — 🐛 2026-11-29 실습: 사전을 넣기 전에 뜬 파드가 빈 세대를 만들었고, 사전을 넣은 뒤에는
            // 백업 창이라 '세대가 있는 엔진은 다시 만들지 않는다' 에 걸려 06:00 UTC 까지 빈 제안이었다.
            // [JA] 検索語 0 個の世代も「空」— 辞書投入前の空の世代がバックアップの窓で作り直されなかった。
            if (g == null || g.terms() == 0) {
                anyEmpty = true;
                due.add(e);
            } else {
                if (g.builtAt() != null) {
                    builtAt.put(e.name(), g.builtAt());
                }
                due.add(e);   // 지문 비교는 원본을 읽은 뒤
                // [JA] 指紋の比較は元データを読んだ後
            }
        }
        if (due.isEmpty()) {
            return List.of();
        }
        int hour = clock.instant().atZone(ZoneOffset.UTC).getHour();
        boolean quiet = hour >= props.build().quietStartUtc() && hour < props.build().quietEndUtc();
        if (quiet && !anyEmpty) {
            return List.of();
        }
        if (!lockHolder.tryLock(owner, props.build().lockTtl())) {
            return List.of();
        }
        List<String> built = new ArrayList<>();
        try {
            CatalogTermsClient.Snapshot snap = source.get();
            List<PrefixTable.Entry> entries = new ArrayList<>(snap.terms().size());
            for (CatalogTermsClient.Term t : snap.terms()) {
                entries.add(new PrefixTable.Entry(t.term(), t.weight(), t.reading()));
            }
            PrefixTable table = null;
            for (SuggestEngine e : due) {
                SuggestEngine.Generation g = safeCurrent(e);
                boolean stale = g == null || g.version() == null || !g.version().equals(snap.version())
                        || g.builtAt() == null || g.builtAt().plus(props.build().maxAge()).isBefore(clock.instant());
                if (!stale) {
                    count(e, "skipped");
                    continue;
                }
                if (quiet && g != null && g.terms() > 0) {
                    continue;   // 창 안 — 빈 엔진만 만든다
                    // [JA] 窓の中 — 空のエンジンだけ作る
                }
                if (table == null) {
                    table = PrefixTable.build(entries, props.topK(), props.maxPrefix());
                }
                try {
                    SuggestEngine.Generation ng = e.build(table, snap.version());
                    builtAt.put(e.name(), ng.builtAt());
                    count(e, "built");
                    built.add(e.name());
                } catch (RuntimeException ex) {
                    count(e, "failed");
                    log.warn("자동완성 {} 세대 만들기 실패 — 지금 세대 그대로: {}", e.name(), ex.toString());
                }
            }
        } finally {
            lockHolder.unlock(owner);
        }
        return built;
    }

    private static SuggestEngine.Generation safeCurrent(SuggestEngine e) {
        try {
            return e.current();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void count(SuggestEngine e, String result) {
        meters.counter("autocomplete.build", "engine", e.name(), "result", result).increment();
    }
}
