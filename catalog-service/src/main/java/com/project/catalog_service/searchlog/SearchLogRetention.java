package com.project.catalog_service.searchlog;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 검색 기록 보존 — 매일 04:35 UTC 에 {@code catalog.search-log.retention-days}(기본 90일)이 지난 날짜 · 주를 지운다.
 * 모든 파드가 돌아도 같은 결과(조건 DELETE)라 잠금을 두지 않는다.
 *
 * <p>[JA] 検索ログの保存 — 毎日、保存日数(既定 90 日)を過ぎた日付 · 週を消す。全 Pod が回っても同じ結果なのでロックは置かない。
 */
@Slf4j
@Component
public class SearchLogRetention {

    private final SearchLogStore store;
    private final int retentionDays;
    private final Clock clock;

    @Autowired
    public SearchLogRetention(SearchLogStore store, @Value("${catalog.search-log.retention-days:90}") int retentionDays) {
        this(store, retentionDays, Clock.systemUTC());
    }

    SearchLogRetention(SearchLogStore store, int retentionDays, Clock clock) {
        if (retentionDays < 7) {
            throw new IllegalArgumentException("catalog.search-log.retention-days 는 7 이상 — 한 주의 출처를 다 세기 전에 지운다");
        }
        this.store = store;
        this.retentionDays = retentionDays;
        this.clock = clock;
    }

    LocalDate cutoff() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(retentionDays);
    }

    @Scheduled(cron = "${catalog.search-log.retention.cron:0 35 4 * * *}", zone = "UTC")
    public void run() {
        try {
            int removed = store.purgeBefore(cutoff());
            log.info("검색 기록 보존: {} 전 {}줄 지움", cutoff(), removed);
        } catch (RuntimeException e) {
            log.warn("검색 기록 보존 실패 — 다음 날 다시: {}", e.toString());
        }
    }
}
