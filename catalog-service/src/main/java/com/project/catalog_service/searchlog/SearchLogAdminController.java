package com.project.catalog_service.searchlog;

import com.project.common.audit.AdminAudited;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 검색 기록 조회 · 금칙어 — 관리자만. 경로가 {@code /api/content/admin/} 아래라 게이트웨이(JWT, GET 도)와
 * AdminWriteInterceptor(ROLE_ADMIN, GET 도)가 그대로 막는다.
 *
 * <p>⚠️ 0건률은 <b>JS 를 돌리는 손님 기준</b>이다 — 광고 차단기는 비컨을 막고 봇은 JS 를 돌리지 않는다. 전체 검색의 0건률로 읽지 않는다
 * (docs/103 §3). 응답의 {@code population} 이 그 말을 싣는다.
 *
 * <p>[JA] 検索ログの照会 · 禁止語 — 管理者のみ。ゼロ件率は「JS を動かす客」基準 — 全検索のゼロ件率として読まない。
 */
@RestController
@RequestMapping("/api/content/admin/search-log")
@RequiredArgsConstructor
public class SearchLogAdminController {

    private final SearchLogStore store;
    private final SearchSuggestionCandidates candidates;
    private final SearchBlocklist blocklist;

    /** 기간 합계 · 0건률 · 많이 찾은 검색어 · 0건이 많은 검색어. [JA] 期間の合計 · ゼロ件率 · 上位語 · ゼロ件の多い語。 */
    @GetMapping("/summary")
    public Map<String, Object> summary(@RequestParam(defaultValue = "7") int days, @RequestParam(defaultValue = "20") int limit) {
        int d = clamp(days, 1, 90);
        int n = clamp(limit, 1, 100);
        LocalDate since = LocalDate.now(ZoneOffset.UTC).minusDays(d - 1L);
        SearchLogStore.Totals totals = store.totals(since);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("since", since.toString());
        out.put("searches", totals.searches());
        out.put("zeroResults", totals.zeroResults());
        out.put("zeroRate", totals.searches() == 0 ? 0.0 : (double) totals.zeroResults() / totals.searches());
        out.put("population", "js-clients");
        out.put("top", store.top(since, n, false));
        out.put("topZero", store.top(since, n, true));
        return out;
    }

    /** 자동완성 제안 후보 — 출처 N 개 이상 · 금칙어 밖 · 상품 있음. [JA] 自動補完の提案候補。 */
    @GetMapping("/candidates")
    public Map<String, Object> candidates(@RequestParam(defaultValue = "30") int days, @RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("minOrigins", candidates.minOrigins());
        out.put("candidates", candidates.candidates(clamp(days, 7, 90), clamp(limit, 1, 200)));
        return out;
    }

    @GetMapping("/blocklist")
    public List<String> blocklist() {
        return store.blockedTerms();
    }

    /** 본문 {@code {"term": "...", "reason": "..."}}. [JA] 本文 {"term", "reason"}。 */
    @PostMapping("/blocklist")
    @AdminAudited(action = "SEARCH_BLOCK", target = "#body?.get('term')")
    public ResponseEntity<Void> block(@RequestBody Map<String, String> body) {
        String term = SearchLogTerms.normalize(body.get("term"));
        if (term == null) {
            return ResponseEntity.badRequest().build();
        }
        String reason = body.get("reason");
        store.block(term, reason == null ? null : reason.substring(0, Math.min(reason.length(), 200)));
        blocklist.invalidate();
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/blocklist")
    @AdminAudited(action = "SEARCH_UNBLOCK", target = "#term")
    public ResponseEntity<Void> unblock(@RequestParam String term) {
        String t = SearchLogTerms.normalize(term);
        boolean removed = t != null && store.unblock(t);
        blocklist.invalidate();
        return removed ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
