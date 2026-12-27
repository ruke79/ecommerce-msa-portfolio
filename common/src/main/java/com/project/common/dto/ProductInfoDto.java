package com.project.common.dto;

import java.util.List;



import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;

@Data
// 복사는 toBuilder() 로 — Lombok 이 모든 필드를 옮기므로 필드를 더해도 복사에서 빠지지 않는다.
// [JA] コピーは toBuilder() で — Lombok が全フィールドを移すので、フィールドを足してもコピーから漏れない。
@Builder(toBuilder = true)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public class ProductInfoDto {

    private String id;

    private int style;

    private String name;

    private String description;

    private String brand;

    private String slug;

    /** 스타일(색상 변형) 코드 — {@code product_sku.sku}. 재고 단위가 아니다. [JA] スタイル(色バリエーション)コード — {@code product_sku.sku}。在庫単位ではない。 */
    private String sku;

    /**
     * 고른 사이즈 한 줄의 SKU — 재고를 따로 세는 단위의 코드(예: {@code FAS-100042-XL}, catalog V17).
     * 사이즈 없는 상품은 스타일 코드와 같다. 아직 코드가 없는 옛 행이면 null.
     *
     * <p>[JA] 選んだサイズ一行の SKU — 在庫を別に数える単位のコード(例: {@code FAS-100042-XL}、catalog V17)。
     * サイズのない商品はスタイルコードと同じ。まだコードがない古い行なら null。
     */
    private String skuCode;

    private String shipping;

    private List<String> images;

    private ProductColorDto color;

    private String size;

    private String category;    
    private List<String> subCategories;

    private String price;

    private String priceBefore;

    private int qty;

    private int quantity;   

    /** 실물 중 다른 주문이 결제 전 예약으로 잡아 둔 수(docs/59 §5). {@code quantity} 는 이미 뺀 값이다. 0 이면 싣지 않는다. [JA] 実物のうち他の注文が決済前予約で押さえている数(docs/59 §5)。{@code quantity} はすでに差し引いた値である。0 なら載せない。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    private int onHold;

    private List<ProductDetailsDto> details; 
        
    private List<ProductQADto> questions;
        
    private int discount;     
    
    // 이름을 적어 둔다 — Jackson 3 은 밑줄로 시작하는 필드에서 속성 이름을 다르게 뽑아 "_uid" 가 응답에서 사라진다(docs/104 §2-3).
    // [JA] 名前を明記する — Jackson 3 は下線で始まるフィールドの名前の導き方が違い、"_uid" が応答から消える。
    @com.fasterxml.jackson.annotation.JsonProperty("_uid")
    private String _uid;

}
