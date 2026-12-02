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

    /**
     * 사전 한 줄 — {@code reading} 은 일본어 읽기(히라가나, 없으면 null). 표는 검색어의 접두사에 더해 읽기 · 가타카나를 히라가나로 바꾼
     * 꼴의 접두사로도 그 검색어를 낸다 — 일본 손님은 변환 전(きゃ · そうじ)에 친다(docs/105 §8 · §16).
     * [JA] 辞書の一行 — reading は日本語の読み(ひらがな)。読み · カタカナをひらがなにした形の接頭辞でもその語を出す。
     */
    public record Entry(String term, int weight, String reading) {
        public Entry(String term, int weight) {
            this(term, weight, null);
        }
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
            String reading = e.reading() == null ? null : SearchTerms.normalize(e.reading());
            merged.merge(n, new Entry(n, e.weight(), reading), (a, b) -> a.weight() >= b.weight() ? a : b);
        }
        List<Entry> sorted = new ArrayList<>(merged.values());
        sorted.sort(ORDER);
        Map<String, List<String>> prefixes = new HashMap<>();
        for (Entry e : sorted) {
            String t = e.term();
            for (String key : keysOf(e)) {
                int cps = key.codePointCount(0, key.length());
                for (int n = 1; n <= Math.min(cps, maxPrefix); n++) {
                    String p = key.substring(0, key.offsetByCodePoints(0, n));
                    if (p.endsWith(" ")) {
                        continue;
                    }
                    List<String> top = prefixes.computeIfAbsent(p, k -> new ArrayList<>(2));
                    // 검색어와 그 읽기가 같은 접두사로 시작하면(가나 · 숫자) 한 번만
                    // [JA] 検索語とその読みが同じ接頭辞で始まるなら(かな · 数字)一度だけ
                    if (top.size() < topK && !top.contains(t)) {
                        top.add(t);
                    }
                }
            }
        }
        return new PrefixTable(Collections.unmodifiableList(sorted), prefixes);
    }

    /** 그 검색어를 찾게 할 꼴 — 검색어 · 읽기 · 가타카나를 히라가나로 바꾼 검색어(같으면 하나). [JA] その検索語を見つけさせる形 — 検索語 · 読み · カタカナをひらがなにした検索語(同じなら一つ)。 */
    static List<String> keysOf(Entry e) {
        List<String> keys = new ArrayList<>(3);
        keys.add(e.term());
        for (String k : new String[] {e.reading(), hiragana(e.term())}) {
            if (k != null && !k.isEmpty() && !keys.contains(k)) {
                keys.add(k);
            }
        }
        return keys;
    }

    /**
     * 가타카나 → 히라가나(ァ U+30A1 ~ ヶ U+30F6 을 0x60 내림, 장음 ー · 그 밖의 글자는 그대로). 한자는 바꾸지 못한다 — 그 읽기는 사전의
     * reading 이 준다. [JA] カタカナ → ひらがな(長音 ー · ほかの文字はそのまま)。漢字の読みは辞書の reading。
     */
    public static String hiragana(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u30A1' && c <= '\u30F6') {
                if (b == null) {
                    b = new StringBuilder(s);
                }
                b.setCharAt(i, (char) (c - 0x60));
            }
        }
        return b == null ? s : b.toString();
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
        return filter(top, prefix, limit, maxPrefix);
    }

    static String keyOf(String prefix, int maxPrefix) {
        int cps = prefix.codePointCount(0, prefix.length());
        return cps <= maxPrefix ? prefix : prefix.substring(0, prefix.offsetByCodePoints(0, maxPrefix));
    }

    /**
     * 키의 목록에서 접두사에 맞는 것만 — 접두사가 키 길이(maxPrefix) 안이면 키가 곧 접두사라 모두 맞는다(읽기로 들어온 검색어는 글자가
     * 접두사로 시작하지 않는다). 더 길면 검색어 · 그 히라가나 꼴의 앞을 본다(읽기는 Trie 값에 없어 30 글자 넘는 읽기 접두사는 놓친다).
     * [JA] キーのリストから接頭辞に合うものだけ — 接頭辞がキー長(maxPrefix)以内ならキーがそのまま接頭辞なので全部合う(読みで入った検索語は文字が接頭辞で始まらない)。長ければ検索語 · そのひらがな形の先頭を見る(読みは Trie の値にないので 30 文字を超える読みの接頭辞は取りこぼす)。
     */
    public static List<String> filter(List<String> top, String prefix, int limit, int maxPrefix) {
        boolean exactKey = prefix.codePointCount(0, prefix.length()) <= maxPrefix;
        List<String> out = new ArrayList<>(Math.min(limit, top.size()));
        for (String t : top) {
            if (exactKey || t.startsWith(prefix) || hiragana(t).startsWith(prefix)) {
                out.add(t);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }
}
