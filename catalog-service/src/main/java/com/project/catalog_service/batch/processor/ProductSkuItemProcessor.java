package com.project.catalog_service.batch.processor;

import com.project.catalog_service.batch.ImportIdMap;
import com.project.catalog_service.dto.data.ProductSkuCsvDto;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductColor;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.repository.jpa.data.ProductColorRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.service.ImageService;

import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.stereotype.Component;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class ProductSkuItemProcessor implements ItemProcessor<ProductSkuCsvDto, ProductSku> {

    private final ProductRepository productRepository;
    private final ProductColorRepository productColorRepository;
    private final ImageService imageService;
    private final ImportIdMap ids;

    @Override
    public ProductSku process(ProductSkuCsvDto item) throws Exception {
        Product product = productRepository.findById(ids.resolve(ImportIdMap.Kind.PRODUCT, item.getProduct_id(), "product_id"))
            .orElseThrow(() -> new IllegalArgumentException("Invalid product_id: " + item.getProduct_id()));
        ProductColor color = productColorRepository.findById(ids.resolve(ImportIdMap.Kind.COLOR, item.getColor_id(), "color_id"))
            .orElseThrow(() -> new IllegalArgumentException("Invalid color_id: " + item.getColor_id()));

        // ⚠️ 업로드 실패를 삼키지 않는다. 삼키면 자격 증명이 폐기된 상태에서도 잡이 **성공으로**
        //    끝나고, images 가 빈 SKU 가 그대로 저장된다. 증상은 등록이 아니라 첫 화면에서
        //    나타난다 — 이미지가 없는 상품 카드는 깨진다. 자세한 이유는 ImageService.uploadClasspathImage.
        // [JA] ⚠️ アップロード失敗を握りつぶさない。握りつぶすと資格情報が失効していてもジョブが成功で終わり、images が空の SKU が保存される。
        //     症状は登録ではなく最初の画面で出る — 画像のない商品カードは崩れる。詳しくは ImageService.uploadClasspathImage。
        List<String> imageUrls = new ArrayList<>();
        if (item.getImages() != null && !item.getImages().isEmpty()) {
            imageUrls = Arrays.stream(item.getImages().split(","))
                    .map(String::trim)
                    .filter(path -> !path.isEmpty())
                    .map(imageService::uploadClasspathImage)
                    .collect(Collectors.toList());
        }

        return ids.expect(item.getSkuproduct_id(), ProductSku.builder()
            .sku(item.getSku())
            .images(imageUrls)
            // CSV DTO 는 Integer(널 가능)인데 엔티티는 primitive int 라, 빈 셀 하나가
            // 언박싱 NPE 를 일으켜 임포트 잡 전체를 죽인다. 엔티티 기본값과 동일하게 0 으로 채운다
            // (docs/14 B-15).
            // [JA] CSV DTO は Integer(null 可)なのにエンティティは primitive int なので、空のセル 1 つが
            //      アンボクシングの NPE を起こしてインポートジョブ全体を殺した。エンティティの既定値と同じく 0 で埋める
            //      (docs/14 B-15)。
            .discount(item.getDiscount() != null ? item.getDiscount() : 0)
            .sold(item.getSold() != null ? item.getSold() : 0)
            .color(color)
            .product(product)
            .version(0L) // 초기 버전 설정 [JA] 初期バージョン設定
            .build());
    }
}
