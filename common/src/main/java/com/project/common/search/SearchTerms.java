package com.project.common.search;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 검색어의 비교용 모양 — NFKC · 소문자 · 공백 접기 · 앞 100자. 이 시스템에서 검색어를 맞추는 곳은 모두 이 함수를 쓴다.
 *
 * <p>catalog 의 검색 기록(SearchLogTerms) · 자동완성 사전(autocomplete-service 의 빌드 · 조회)이 같은 규칙이어야 한다 —
 * 빌드 쪽과 조회 쪽의 정규화가 갈리면 "사전에는 있는데 키가 달라 못 찾는" 버그가 된다(docs/105 §1). 상품 이름 비교
 * ({@code product.search_key} — NFKC + 소문자, catalog V23)와도 같다. ESCI 에서 사전을 만드는 파이썬 도구
 * ({@code ops/tools/esci-data.py normalize})도 같은 규칙이다 — 시험 {@code SearchTermsTest} 가 둘을 견준다.
 *
 * <p>[JA] 検索語の比較用の形 — NFKC · 小文字 · 空白の畳み込み · 先頭 100 文字。検索ログ · 自動補完辞書のビルドと照会 ·
 * ESCI から辞書を作る Python ツールが同じ規則を使う(ずれると「辞書にあるのにキーが違って見つからない」バグになる)。
 */
public final class SearchTerms {

    /** catalog 집계 표의 {@code varchar(100)} 과 같다 — PostgreSQL 은 글자(코드 포인트)로 센다. [JA] catalog 集計表の varchar(100) と同じ — PostgreSQL は文字(コードポイント)で数える。 */
    public static final int MAX_LENGTH = 100;

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern NUMBER_LIKE = Pattern.compile("^[+\\d\\s().\\-]+$");

    private SearchTerms() {
    }

    /** 비교용 모양으로. 비었거나 제어 문자가 있으면 null. [JA] 比較用の形に。空や制御文字なら null。 */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = WHITESPACE.matcher(Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
        if (s.isEmpty() || s.codePoints().anyMatch(Character::isISOControl)) {
            return null;
        }
        if (s.codePointCount(0, s.length()) > MAX_LENGTH) {
            s = s.substring(0, s.offsetByCodePoints(0, MAX_LENGTH)).strip();
        }
        return s;
    }

    /** 이메일 · 전화번호 꼴인가 — 남기지도 제안하지도 않는다. [JA] メール · 電話番号の形か。 */
    public static boolean personalDataShaped(String term) {
        if (EMAIL.matcher(term).find()) {
            return true;
        }
        long digits = term.chars().filter(Character::isDigit).count();
        return digits >= 9 && NUMBER_LIKE.matcher(term).matches();
    }
}
