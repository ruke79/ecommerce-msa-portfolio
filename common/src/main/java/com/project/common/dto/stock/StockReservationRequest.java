package com.project.common.dto.stock;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 결제 전 재고 예약 요청 — order-service → catalog-service (docs/59).
 *
 * <p>주문 하나의 모든 줄을 <b>한꺼번에</b> 잡는다(전부 아니면 전무). 같은 주문으로 다시 부르면 기존 예약을 이어 붙인다
 * (만료만 늘린다) — 재시도·무통장 전환이 같은 호출이다.
 *
 * <p>[JA] 決済前の在庫予約リクエスト — order-service → catalog-service (docs/59)。
 * 注文一つの全行を<b>まとめて</b>押さえる(全部か無か)。同じ注文で再び呼ぶと既存の予約を引き継ぐ(期限だけ延ばす) — 再試行 · 銀行振込への切り替えが同じ呼び出しである。
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StockReservationRequest {

    private Long orderId;
    /** 예약을 유지할 시간(초). catalog 가 상한을 둔다. [JA] 予約を維持する時間(秒)。catalog が上限を設ける。 */
    private long ttlSeconds;
    private List<Line> lines;
    /**
     * 합성 고객 여정의 주문인가(docs/133 §5-4) — catalog 가 '합성 주문은 합성 상품만 · 합성 상품은 합성 주문만' 을 여기서 본다.
     * order 가 게이트웨이의 {@code User-Synthetic} 로 주문에 적어 둔 값이다. 기본 false — 옛 order 이미지의 요청은 진짜 주문으로 읽힌다.
     * [JA] 合成顧客の注文か — catalog が「合成注文は合成商品だけ · 合成商品は合成注文だけ」をここで判定する。既定 false。
     */
    private boolean synthetic;

    /** 재고 한 단위 — 상품·색상·사이즈. [JA] 在庫の一単位 — 商品 · 色 · サイズ。 */
    @Getter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        private Long productId;
        private Long colorId;
        private String size;
        private int qty;
    }
}
