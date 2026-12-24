package com.project.catalog_service.searchlog;

import com.project.catalog_service.service.SearchService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 자동완성 제안 후보 — 검색 기록에서 <b>남에게 보여도 되는</b> 검색어만 고른다(docs/103 §3 · docs/105 §3 의 신뢰 경계).
 *
 * <ol>
 *   <li>서로 다른 출처 N 개 이상(한 주 안에서, {@code catalog.search-log.min-origins} 기본 5) — 혼자서는 사전에 못 올린다.</li>
 *   <li>금칙어를 포함하지 않는다({@link SearchBlocklist}).</li>
 *   <li>이름 검색이 인덱스를 쓰는 검색어(글자 · 숫자 3개 이상 이어짐 — {@link SearchService#shortNameTerm}) — 한두 글자는 제안할 값이 없다.</li>
 *   <li><b>서버가 다시 찾아 살아 있는 상품이 있다</b> — 화면이 보낸 결과 수는 믿지 않는다. 오염시키려면 실제로 상품이 걸리는
 *       검색어여야 하므로 쓰레기 문자열은 저절로 떨어진다. 한 검색어 2초 상한, 넘으면 빼고 넘어간다.</li>
 * </ol>
 *
 * <p>[JA] 自動補完の提案候補 — 検索ログから他人に見せてよい語だけを選ぶ: 異なる出所 N 個以上 · 禁止語なし · 3 文字以上続く語 ·
 * サーバーが探し直して生きた商品がある(画面の件数は信じない)。
 */
@Slf4j
@Service
public class SearchSuggestionCandidates {

    /** 후보 한 줄. [JA] 候補の一行。 */
    public record Candidate(String term, long searches, long origins) {
    }

    private final SearchLogStore store;
    private final SearchBlocklist blocklist;
    private final Predicate<String> hasProducts;
    private final int minOrigins;
    private final Clock clock;

    @Autowired
    public SearchSuggestionCandidates(SearchLogStore store, SearchBlocklist blocklist, DataSource dataSource,
            @Value("${catalog.search-log.min-origins:5}") int minOrigins) {
        this(store, blocklist, productMatcher(dataSource), minOrigins, Clock.systemUTC());
    }

    SearchSuggestionCandidates(SearchLogStore store, SearchBlocklist blocklist, Predicate<String> hasProducts,
            int minOrigins, Clock clock) {
        this.store = store;
        this.blocklist = blocklist;
        this.hasProducts = hasProducts;
        this.minOrigins = Math.max(1, minOrigins);
        this.clock = clock;
    }

    public int minOrigins() {
        return minOrigins;
    }

    public List<Candidate> candidates(int days, int limit) {
        LocalDate since = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(days - 1L);
        List<Candidate> out = new ArrayList<>();
        // 뒤의 거름에서 빠질 몫까지 넉넉히 읽는다. [JA] 後のふるいで落ちる分まで多めに読む。
        for (SearchLogStore.Popular p : store.popular(since, minOrigins, limit * 3)) {
            if (out.size() >= limit) {
                break;
            }
            if (blocklist.blocks(p.term()) || SearchService.shortNameTerm(p.term()) || !hasProducts.test(p.term())) {
                continue;
            }
            out.add(new Candidate(p.term(), p.searches(), p.origins()));
        }
        return out;
    }

    /**
     * 이름 검색과 같은 비교(product.search_key — 이름 · 한국어 · 일본어 별칭, catalog V23 · V27)로 살아 있는 상품이 하나라도 있는가 — 2초 상한.
     * 별칭을 보지 않으면 한국어 · 일본어 검색어는 상품이 있어도 후보에서 빠진다(docs/105 §16).
     * [JA] 名前検索と同じ比較(product.search_key — 名前 · 韓国語 · 日本語の別名、catalog V23 · V27)で生きている商品が一つでもあるか — 上限 2 秒。別名を見ないと韓国語 · 日本語の検索語は商品があっても候補から落ちる(docs/105 §16)。
     */
    public static Predicate<String> productMatcher(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(2);
        return term -> {
            try {
                String like = SearchService.likeLiteral(term);
                return Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM product.product WHERE status <> 'DELETED' AND synthetic = false
                                       AND (product.search_key(name) LIKE '%' || product.search_key(?) || '%' ESCAPE '!'
                                            OR product.search_key(name_ko) LIKE '%' || product.search_key(?) || '%' ESCAPE '!'
                                            OR product.search_key(name_ja) LIKE '%' || product.search_key(?) || '%' ESCAPE '!'))
                        """, Boolean.class, like, like, like));
            } catch (DataAccessException e) {
                log.debug("제안 후보 상품 확인 실패 — 뺀다: {}", e.getClass().getSimpleName());
                return false;
            }
        };
    }
}
