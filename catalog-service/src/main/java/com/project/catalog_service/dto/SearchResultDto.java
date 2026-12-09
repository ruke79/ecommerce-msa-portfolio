package com.project.catalog_service.dto;

import java.util.List;
import java.util.Set;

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

    //private Set<ProductDto> products;
    private Page<ProductDto> product;

    private List<CategoryDto> categories;

    private List<SubCategoryDto> subCategories;

    private List<String> colors;

    private List<String> brandsDB;

    private List<String> sizes;

    private List<ProductDetailsDto> details;


    private int totalProducts;

    /**
     * 짧은 이름 검색어(1 ~ 2 글자 — trigram 인덱스를 못 쓴다)가 시간 상한을 넘겨 다 찾지 못했다 — 화면은 '더 길게' 안내(2026-11-28, 예전에는 503).
     * [JA] 短い名前検索語が時間上限を超えて探し切れなかった — 画面は「もっと長く」と案内。
     */
    private boolean searchTimedOut;

    /**
     * 시간 초과의 까닭 — {@code short_term}(1 ~ 2 글자 검색어 — 화면은 '더 길게') · {@code too_slow}(검색 상한 5초 — 화면은 '조건을 바꿔
     * 보세요'). 2026-12-06 전에는 too_slow 가 503 오류 화면이었다(docs/111 §3 — 가격 띠 20줄 중 19줄). [JA] 時間切れの理由。
     */
    private String timeoutReason;


    

}
