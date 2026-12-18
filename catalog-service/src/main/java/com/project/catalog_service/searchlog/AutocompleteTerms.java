package com.project.catalog_service.searchlog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.project.common.search.SearchTerms;

/**
 * 자동완성 사전의 원본 — 사전 표(catalog V26 {@code product.autocomplete_term})와 검색 기록의 제안 후보를 하나로(docs/105 §15).
 *
 * <p>autocomplete-service 가 내부 경로로 읽는다. 둘이 같은 검색어를 가지면 무게가 큰 쪽. 후보의 무게는 한 주 안의
 * 서로 다른 출처 수 × {@value #CANDIDATE_WEIGHT_PER_ORIGIN} — 사람이 실제로 찾은 검색어가 사전 낱말보다 앞에 서게.
 * 금칙어는 두 쪽 모두에 건다(사전 표에 잘못 들어간 낱말도 제안에 나오지 않게).
 *
 * <p>{@code version} 은 내용의 지문 — 같으면 autocomplete-service 가 다시 만들지 않는다.
 *
 * <p>[JA] 自動補完辞書の元 — 辞書表と検索ログの提案候補を一つに。同じ語なら重みの大きい方。禁止語は両方にかける。
 * {@code version} は内容の指紋で、同じなら autocomplete-service は作り直さない。
 */
@Service
public class AutocompleteTerms {

    static final int CANDIDATE_WEIGHT_PER_ORIGIN = 100;
    static final int MAX_TERMS = 200_000;

    /**
     * 한 줄 — {@code reading} 은 일본어 읽기(히라가나, catalog V27 — 없으면 null). autocomplete-service 가 그 접두사로도 찾게 한다(docs/105 §16).
     * [JA] 一行 — reading は日本語の読み(ひらがな、なければ null)。
     */
    public record Term(String term, String locale, int weight, String source, String reading) {
        public Term(String term, String locale, int weight, String source) {
            this(term, locale, weight, source, null);
        }
    }

    /** 응답. [JA] 応答。 */
    public record Snapshot(String version, List<Term> terms) {
    }

    private final Supplier<List<Term>> table;
    private final SearchSuggestionCandidates candidates;
    private final SearchBlocklist blocklist;
    private final int candidateDays;
    private final int candidateLimit;

    @Autowired
    public AutocompleteTerms(DataSource dataSource, SearchSuggestionCandidates candidates, SearchBlocklist blocklist,
            @Value("${catalog.autocomplete.candidate-days:7}") int candidateDays,
            @Value("${catalog.autocomplete.candidate-limit:2000}") int candidateLimit) {
        this(tableReader(dataSource), candidates, blocklist, candidateDays, candidateLimit);
    }

    AutocompleteTerms(Supplier<List<Term>> table, SearchSuggestionCandidates candidates, SearchBlocklist blocklist,
            int candidateDays, int candidateLimit) {
        this.table = table;
        this.candidates = candidates;
        this.blocklist = blocklist;
        this.candidateDays = candidateDays;
        this.candidateLimit = candidateLimit;
    }

    static Supplier<List<Term>> tableReader(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(30);
        return () -> jdbc.query("SELECT term, locale, weight, source, reading FROM product.autocomplete_term ORDER BY weight DESC, term LIMIT ?",
                (rs, i) -> new Term(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)), MAX_TERMS);
    }

    public Snapshot snapshot() {
        Map<String, Term> merged = new LinkedHashMap<>();
        for (Term t : table.get()) {
            add(merged, t);
        }
        for (SearchSuggestionCandidates.Candidate c : candidates.candidates(candidateDays, candidateLimit)) {
            long w = Math.min(Integer.MAX_VALUE, c.origins() * CANDIDATE_WEIGHT_PER_ORIGIN);
            add(merged, new Term(c.term(), "any", (int) w, "search-log"));
        }
        List<Term> terms = new ArrayList<>(merged.values());
        terms.sort((a, b) -> a.weight() != b.weight() ? Integer.compare(b.weight(), a.weight()) : a.term().compareTo(b.term()));
        return new Snapshot(fingerprint(terms), terms);
    }

    private void add(Map<String, Term> merged, Term t) {
        String n = SearchTerms.normalize(t.term());
        if (n == null || SearchTerms.personalDataShaped(n) || blocklist.blocks(n)) {
            return;
        }
        String reading = t.reading() == null ? null : SearchTerms.normalize(t.reading());
        Term norm = new Term(n, t.locale(), t.weight(), t.source(), reading);
        merged.merge(n, norm, (a, b) -> a.weight() >= b.weight() ? a : b);
    }

    static String fingerprint(List<Term> terms) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Term t : terms) {
                // 읽기가 바뀌어도 세대를 다시 만든다(읽기가 없는 줄은 읽기 열 없이 지문을 만든다 — 배포만으로 세대가 바뀌지 않게)
                // [JA] 読みが変わっても世代を作り直す(読みがない行は読み列なしで指紋を作る — デプロイだけで世代が変わらないように)
                String line = t.reading() == null ? t.term() + '\t' + t.weight() + '\n' : t.term() + '\t' + t.weight() + '\t' + t.reading() + '\n';
                md.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(md.digest(), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
