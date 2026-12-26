package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.ProductCsvDto;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;

@Component
@RequiredArgsConstructor
public class ProductItemProcessor implements ItemProcessor<ProductCsvDto, Product> {

    private final CategoryRepository categoryRepository;
    private final ImportIdMap ids;

    @Override
    public Product process(ProductCsvDto item) throws Exception {
        Category category = categoryRepository.findById(ids.resolve(ImportIdMap.Kind.CATEGORY, item.getCategory_id(), "category_id"))
            .orElseThrow(() -> new IllegalArgumentException("Invalid category_id: " + item.getCategory_id()));
        
        return ids.expect(item.getProduct_id(), Product.builder()
            .name(item.getName())
            .description(item.getDescription())
            .brand(item.getBrand())
            .slug(item.getSlug())
            .category(category)
            .refundPolicy(item.getRefund_policy())
            .rating(item.getRating())
            .shipping(new BigDecimal(item.getShipping()))
            .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
            .build());
    }
}
