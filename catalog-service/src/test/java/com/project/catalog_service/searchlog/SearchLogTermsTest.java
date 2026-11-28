package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("검색 기록 검색어 — 정규화 · 개인정보 꼴")
class SearchLogTermsTest {

    @Test
    @DisplayName("NFKC · 소문자 · 공백 접기 — 이름 비교(product.search_key)와 같은 모양")
    void normalizesLikeTheNameComparison() {
        assertThat(SearchLogTerms.normalize("  ＴＳＨＩＲＴ　 ｼｬﾂ ")).isEqualTo("tshirt シャツ");
        assertThat(SearchLogTerms.normalize("Red\t  Dress")).isEqualTo("red dress");
        assertThat(SearchLogTerms.normalize("   ")).isNull();
        assertThat(SearchLogTerms.normalize(null)).isNull();
        assertThat(SearchLogTerms.normalize("a\u0000b")).isNull();
    }

    @Test
    @DisplayName("앞 100자(코드 포인트)까지 — 표의 varchar(100)")
    void cutsAtOneHundredCodePoints() {
        String emoji = "😀".repeat(150);
        String cut = SearchLogTerms.normalize(emoji);
        assertThat(cut.codePointCount(0, cut.length())).isEqualTo(SearchLogTerms.MAX_LENGTH);
    }

    @Test
    @DisplayName("이메일 · 전화번호 · 숫자만 9자리 이상은 개인정보 꼴 — 상품 이름 · 사이즈 숫자는 아니다")
    void personalDataShapes() {
        assertThat(SearchLogTerms.personalDataShaped("someone@example.com")).isTrue();
        assertThat(SearchLogTerms.personalDataShaped("문의 a.b@c.co.jp 로")).isTrue();
        assertThat(SearchLogTerms.personalDataShaped("010-1234-5678")).isTrue();
        assertThat(SearchLogTerms.personalDataShaped("+81 90 1234 5678")).isTrue();
        assertThat(SearchLogTerms.personalDataShaped("4111 1111 1111 1111")).isTrue();
        assertThat(SearchLogTerms.personalDataShaped("iphone 15 pro 256")).isFalse();
        assertThat(SearchLogTerms.personalDataShaped("2024")).isFalse();
        assertThat(SearchLogTerms.personalDataShaped("dress")).isFalse();
    }
}
