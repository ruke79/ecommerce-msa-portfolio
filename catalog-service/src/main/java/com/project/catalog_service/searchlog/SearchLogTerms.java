package com.project.catalog_service.searchlog;

import com.project.common.search.SearchTerms;


/**
 * 검색 기록에 남길 검색어의 모양 — 정규화와 '남기지 않을 것' 판정.
 *
 * <p>정규화는 이름 비교({@code product.search_key} — NFKC + 소문자, catalog V23)와 같은 규칙에 공백 접기 · 앞 100자.
 * 빌드 쪽과 조회 쪽의 정규화가 갈리면 "집계에는 있는데 키가 달라 못 찾는" 버그가 된다(docs/105 §1) — 이 한 곳만 쓴다.
 *
 * <p>개인정보 꼴(이메일 · 전화번호 · 카드 번호처럼 숫자 9개 이상만인 것)은 버린다 — 손님이 검색창에 붙여 넣은 연락처가
 * 집계 표 · 제안에 남지 않게. 그래서 숫자만 9자리 이상인 상품 코드(JAN 13자리 등)도 세지 않는다.
 *
 * <p>[JA] 検索ログに残す検索語の形 — 正規化(名前比較と同じ NFKC + 小文字、空白の畳み込み、先頭 100 文字)と、
 * 個人情報の形(メール · 電話番号 · 数字 9 桁以上だけのもの)を捨てる判定。
 */
public final class SearchLogTerms {

    /** 표의 {@code varchar(100)} 과 같다 — PostgreSQL 은 글자(코드 포인트)로 센다. [JA] 表の varchar(100) と同じ — PostgreSQL は文字(コードポイント)で数える。 */
    public static final int MAX_LENGTH = SearchTerms.MAX_LENGTH;

    private SearchLogTerms() {
    }

    /** 비교용 모양으로. 비었거나 제어 문자가 있으면 null — 규칙은 common {@link SearchTerms} 한 곳(자동완성과 같다).
     *  [JA] 比較用の形に — 規則は common の SearchTerms 一か所(自動補完と同じ)。 */
    public static String normalize(String raw) {
        return SearchTerms.normalize(raw);
    }

    /** 이메일 · 전화번호 꼴인가 — 남기지 않는다. [JA] メール · 電話番号の形か — 残さない。 */
    public static boolean personalDataShaped(String term) {
        return SearchTerms.personalDataShaped(term);
    }
}
