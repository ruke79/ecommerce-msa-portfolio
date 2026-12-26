package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.ProductQACsvDto;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductQA;
import com.project.catalog_service.repository.jpa.data.ProductRepository;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class ProductQAItemProcessor implements ItemProcessor<ProductQACsvDto, ProductQA> {
    
    private final ProductRepository productRepository;
    private final ImportIdMap ids;
    
    @Override
    public ProductQA process(ProductQACsvDto item) throws Exception {
        Product product = productRepository.findById(ids.resolve(ImportIdMap.Kind.PRODUCT, item.getProduct_id(), "product_id"))
            .orElseThrow(() -> new IllegalArgumentException("Invalid product_id: " + item.getProduct_id()));
        
        return ProductQA.builder()
            .question(item.getQuestion())
            .answer(item.getAnswer())
            .product(product)
            .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
            .build();
    }
}
