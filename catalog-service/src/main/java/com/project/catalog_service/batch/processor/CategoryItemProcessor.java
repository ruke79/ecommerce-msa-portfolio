package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.CategoryCsvDto;
import com.project.catalog_service.model.Category;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;

@Component
@lombok.RequiredArgsConstructor
public class CategoryItemProcessor implements ItemProcessor<CategoryCsvDto, Category> {

    private final ImportIdMap ids;
    
    @Override
    public Category process(CategoryCsvDto item) throws Exception {
        // CSV 의 category_id 는 DB id 가 아니다 — 저장된 뒤 대응표에 적힌다(ImportIdMap).
        // [JA] CSV の category_id は DB の id ではない — 保存後に対応表へ書かれる。
        return ids.expect(item.getCategory_id(), Category.builder()
                .categoryName(item.getCategory_name())
                .slug(item.getSlug())
                .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
                .build());
    }
}
