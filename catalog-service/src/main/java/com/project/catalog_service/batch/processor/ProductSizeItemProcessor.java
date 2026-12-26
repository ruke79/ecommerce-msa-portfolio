package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.ProductSizeCsvDto;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.catalog_service.model.ProductSize;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;

@Component
@RequiredArgsConstructor
public class ProductSizeItemProcessor implements ItemProcessor<ProductSizeCsvDto, ProductSize> {

    private final ProductSkuRepository productSkuRepository;
    private final ImportIdMap ids;

    @Override
    public ProductSize process(ProductSizeCsvDto item) throws Exception {
        ProductSku sku = productSkuRepository.findById(ids.resolve(ImportIdMap.Kind.SKU, item.getSkuproduct_id(), "skuproduct_id"))
            .orElseThrow(() -> new IllegalArgumentException("Invalid skuproduct_id: " + item.getSkuproduct_id()));
        
        return ProductSize.builder()
            .size(item.getSize())
            .quantity(item.getQuantity())
            .price(new BigDecimal(item.getPrice()))
            .sku(sku)
            .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
            .build();
    }
}