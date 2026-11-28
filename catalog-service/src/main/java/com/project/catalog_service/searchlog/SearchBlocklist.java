package com.project.catalog_service.searchlog;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 금칙어 — 그 낱말을 <b>포함하는</b> 검색어는 제안 후보에서 빠진다. 1분 동안 파드 메모리에 두고 읽는다.
 *
 * <p>search-autocomplete-system 의 필터 층({@code FilterService} · {@code BlocklistTerm}, Mongo)을 옮겼다 — 저장은 PostgreSQL
 * {@code product.search_blocklist}(catalog V25), 관리자 화면 · API 로 고치면 다음 후보 계산부터 반영된다. 원본의 데모 시드
 * ({@code testblockedterm} · {@code spamword})는 가져오지 않았다 — 운영 표에 자리표시 낱말이 남는다.
 * 원본처럼 읽지 못하면 빈 목록으로 넘어가지 않는다 — 예외가 그대로 나가 후보 계산이 실패한다(걸러지지 않은 제안이 나가지 않게).
 *
 * <p>[JA] 禁止語 — その語を含む検索語は提案候補から外れる。search-autocomplete-system のフィルタ層を PostgreSQL に移した
 * (デモのシードは持ってこない)。読めなければ空の一覧で進まない — 例外のまま候補計算が失敗する。
 */
@Slf4j
@Component
public class SearchBlocklist {

    static final Duration CACHE = Duration.ofMinutes(1);

    private final SearchLogStore store;
    private final Clock clock;
    private volatile List<String> terms;
    private volatile Instant loadedAt = Instant.EPOCH;

    @Autowired
    public SearchBlocklist(SearchLogStore store) {
        this(store, Clock.systemUTC());
    }

    SearchBlocklist(SearchLogStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** 그 검색어가 금칙어를 포함하는가. [JA] その語が禁止語を含むか。 */
    public boolean blocks(String term) {
        for (String blocked : current()) {
            if (term.contains(blocked)) {
                return true;
            }
        }
        return false;
    }

    /** 관리자가 고친 뒤 바로 반영. [JA] 管理者の編集後すぐに反映。 */
    public void invalidate() {
        loadedAt = Instant.EPOCH;
    }

    private List<String> current() {
        Instant now = clock.instant();
        if (terms == null || now.isAfter(loadedAt.plus(CACHE))) {
            terms = store.blockedTerms().stream().map(SearchLogTerms::normalize).filter(t -> t != null).toList();
            loadedAt = now;
        }
        return terms;
    }
}
