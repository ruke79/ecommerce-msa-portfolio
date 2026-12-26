    package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.ProductColorCsvDto;
import com.project.catalog_service.model.ProductColor;
import com.project.catalog_service.service.ImageService;

import lombok.RequiredArgsConstructor;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ProductColorItemProcessor implements ItemProcessor<ProductColorCsvDto, ProductColor> {


    private final ImageService imageService;
    private final ImportIdMap ids;

    @Override
    public ProductColor process(ProductColorCsvDto item) throws Exception {
        
        // CSV 의 color_image 를 S3 로 올리고 URL 을 받는다. 실패는 삼키지 않는다 — 삼키면 자격 증명이 죽어도 잡이
        // 성공으로 끝나고 색상 견본이 전부 빈 상품이 남는다(ImageService.uploadClasspathImage 주석 참조).
        // [JA] CSV の color_image を S3 に上げて URL を得る。失敗は握りつぶさない — 握りつぶすと資格情報が死んでもジョブが
        //     成功で終わり、色見本が全部空の商品が残る(ImageService.uploadClasspathImage のコメント参照)。
        String imageUrl = null;
        if (item.getColor_image() != null && !item.getColor_image().isBlank()) {
            imageUrl = imageService.uploadClasspathImage(item.getColor_image());
        }


        return ids.expect(item.getColor_id(), ProductColor.builder()
                .color(item.getColor())
                .colorImage(imageUrl) // 업로드된 이미지 URL 설정 [JA] アップロードされた画像 URL を設定
                .version(0L)
                .build());
    }
    
    
}