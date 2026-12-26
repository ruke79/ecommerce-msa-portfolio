package com.project.catalog_service.batch.processor;

import com.project.catalog_service.dto.data.CategoryCsvDto;
import com.project.catalog_service.model.Category;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;

@Component
public class CategoryItemProcessor implements ItemProcessor<CategoryCsvDto, Category> {
    
    @Override
    public Category process(CategoryCsvDto item) throws Exception {
        return Category.builder()
                .categoryName(item.getCategory_name())
                .slug(item.getSlug())
                .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
                .build();
    }
}
