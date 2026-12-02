package com.project.autocomplete_service.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.project.common.search.SearchTerms;

/**
 * 사전(검색어 · 무게) → 접두사마다 상위 K — 두 엔진이 같은 입력을 받는다(docs/105 §14-1).
 *
 * <p>Trie 는 이 표를 그대로 세대 키로 쓰고, ES 는 {@link #terms()} 를 completion 문서로 넣는다(ES 는 접두사 표를 스스로 만든다).
 * 정규화는 common {@link SearchTerms#normalize} 하나 — 조회 쪽도 같은 함수로 접두사를 만든다(docs/105 §1 의 경고).
 *
 * <p>순서: 무게가 큰 것 → 짧은 것 → 글자 순. 같은 입력이면 늘 같은 표다(세대를 다시 만들어도 제안이 흔들리지 않게).
 * 접두사는 코드 포인트 단위 · 최대 {@code maxPrefix} 글자 · 공백으로 끝나는 접두사는 만들지 않는다(정규화가 끝 공백을 지운다).
 *
 * <p>[JA] 辞書 → 接頭辞ごとの上位 K。Trie はこの表をそのまま世代キーに、ES は terms() を completion 文書に。順序は重み → 短さ → 文字順。
 */
public final class PrefixTable {

    /** 사전 한 줄. [JA] 辞書の一行。 */
    public record Entry(String term, int weight) {
    }

    private static final Comparator<Entry> ORDER = Comparator.comparingInt(Entry::weight).reversed()
            .thenComparingInt(e -> e.term().length())
            .thenComparing(Entry::term);

    private final List<Entry> terms;
    private final Map<String, List<String>> prefixes;

    private PrefixTable(List<Entry> terms, Map<String, List<String>> prefixes) {
        this.terms = terms;
        this.prefixes = prefixes;
    }

    /** 정규화 · 중복 합치기(무게가 큰 쪽) · 개인정보 꼴 버리기 뒤 표를 만든다. [JA] 正規化 · 重複の統合(重みが大きい方) · 個人情報らしい形の破棄の後に表を作る。 */
    public static PrefixTable build(List<Entry> raw, int topK, int maxPrefix) {
        Map<String, Entry> merged = new LinkedHashMap<>();
        for (Entry e : raw) {
            String n = SearchTerms.normalize(e.term());
            if (n == null || e.weight() <= 0 || SearchTerms.personalDataShaped(n)) {
                continue;
            }
            merged.merge(n, new Entry(n, e.weight()), (a, b) -> a.weight() >= b.weight() ? a : b);
        }
        List<Entry> sorted = new ArrayList<>(merged.values());
        sorted.sort(ORDER);
        Map<String, List<String>> prefixes = new HashMap<>();
        for (Entry e : sorted) {
            String t = e.term();
            int cps = t.codePointCount(0, t.length());
            for (int n = 1; n <= Math.min(cps, maxPrefix); n++) {
                String p = t.substring(0, t.offsetByCodePoints(0, n));
                if (p.endsWith(" ")) {
                    continue;
                }
                List<String> top = prefixes.computeIfAbsent(p, k -> new ArrayList<>(2));
                if (top.size() < topK) {
                    top.add(t);
                }
            }
        }
        return new PrefixTable(Collections.unmodifiableList(sorted), prefixes);
    }

    /** 무게 순서의 사전. [JA] 重み順の辞書。 */
    public List<Entry> terms() {
        return terms;
    }

    public Map<String, List<String>> prefixes() {
        return prefixes;
    }

    /**
     * 조회 — 접두사 키가 maxPrefix 보다 길면 maxPrefix 글자 키에서 앞이 맞는 것만. 표 없이 키 하나로 답하는 Trie 와 같은 규칙이라
     * 시험이 두 엔진의 기대값으로 쓴다.
     * [JA] 照会 — 接頭辞キーが maxPrefix より長ければ maxPrefix 文字のキーから先頭が合うものだけ。表なしでキー一つで答える Trie と同じ規則なので、テストが両エンジンの期待値に使う。
     */
    public static List<String> lookup(Map<String, List<String>> prefixes, String prefix, int limit, int maxPrefix) {
        List<String> top = prefixes.getOrDefault(keyOf(prefix, maxPrefix), List.of());
        return filter(top, prefix, limit);
    }

    static String keyOf(String prefix, int maxPrefix) {
        int cps = prefix.codePointCount(0, prefix.length());
        return cps <= maxPrefix ? prefix : prefix.substring(0, prefix.offsetByCodePoints(0, maxPrefix));
    }

    static List<String> filter(List<String> top, String prefix, int limit) {
        List<String> out = new ArrayList<>(Math.min(limit, top.size()));
        for (String t : top) {
            if (t.startsWith(prefix)) {
                out.add(t);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }
}
