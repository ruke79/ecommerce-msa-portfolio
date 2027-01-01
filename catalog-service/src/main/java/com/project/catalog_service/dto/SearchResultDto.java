package com.project.catalog_service.dto;

import java.util.List;

import org.springframework.data.domain.Page;

import com.project.common.dto.CategoryDto;
import com.project.common.dto.ProductDetailsDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.SubCategoryDto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import lombok.AccessLevel;

@ToString
@Builder(toBuilder = true)
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class SearchResultDto {


    private Page<ProductDto> product;

    private List<CategoryDto> categories;

    private List<SubCategoryDto> subCategories;

    private List<String> colors;

    private List<String> brandsDB;

    private List<String> sizes;

    private List<ProductDetailsDto> details;


    private int totalProducts;

    /**
     * 짧은 이름 검색어(1 ~ 2 글자 — trigram 인덱스를 못 쓴다)가 시간 상한을 넘겨 다 찾지 못했다 — 화면은 '더 길게' 안내(503 이 아니다).
     * [JA] 短い名前検索語が時間上限を超えて探し切れなかった — 画面は「もっと長く」と案内。
     */
    private boolean searchTimedOut;

    /**
     * 시간 초과의 까닭 — {@code short_term}(1 ~ 2 글자 검색어 — 화면은 '더 길게') · {@code too_slow}(검색 상한 5초 — 화면은 '조건을 바꿔
     * 보세요' — 503 오류 화면이 아니다, docs/111 §3). [JA] 時間切れの理由。
     */
    private String timeoutReason;

    /**
     * 0건이라 검색어를 해석해 다시 찾았다(docs/103 단계 1) — 그 조건. 해석하지 않았으면 응답에 없다.
     * [JA] 0 件だったので検索語を解釈して探し直した — その条件。解釈していなければ応答に含まれない。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private com.project.catalog_service.understanding.QueryUnderstanding understood;


    

}
