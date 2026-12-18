package com.project.common.dto.catalog.response;

/**
 * 상품(SKU) 생성 결과 — POST /api/product 의 응답.
 *
 * <p>엔티티를 직렬화하지 않고 필요한 세 값만 명시적으로 준다 — 엔티티는 지연 로딩 프록시가
 * 직렬화 시점에 터질 수 있고, 화면이 다음 단계(같은 상품에 색상 변형 이어서 등록)에 쓰는
 * {@code productId} 는 @JsonBackReference 에 잘린다.
 * [JA] 商品(SKU)作成結果 — POST /api/product の応答。エンティティをシリアル化せず必要な三つの値だけを明示的に返す — エンティティは
 *      遅延ロードのプロキシがシリアル化時に落ちうるし、画面が次の段階(同じ商品に色違いを続けて登録)で使う {@code productId} は @JsonBackReference で切られる。
 */
public record ProductCreatedResponse(String sku, Long productId, String slug) {
}
