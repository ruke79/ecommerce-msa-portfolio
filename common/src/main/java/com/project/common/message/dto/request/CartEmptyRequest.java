package com.project.common.message.dto.request;

import java.io.Serializable;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;


@Getter
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public class CartEmptyRequest implements Serializable {
    Long userId;
    boolean emptyCart;
    // 사용자 액세스 토큰은 싣지 않는다(docs/54 §10.1). cart 는 캐시 키가 사용자 id 라 user-service 를 부를 일이 없다.
    // [JA] 利用者のアクセストークンは載せない(docs/54 §10.1)。cart はキャッシュキーが利用者 id なので user-service を呼ぶ必要がない。
    /**
    /**
     * 뺄 품목. 비어 있으면 전부 비운다(옛 발행자 호환).
     *
     * <p>주문의 품목만 싣는다(OrderSaga.publishCartEmptyState) — "이 사용자의 장바구니를 비워라" 면 이벤트가 결제 뒤
     * 비동기로 도착하는 사이에 손님이 새로 담은 물건까지 지운다.
     * [JA] 取り除く品目。空なら全部空にする(古い発行者との互換)。注文の品目だけを載せる(OrderSaga.publishCartEmptyState) — "このユーザーのカートを空にせよ" だと
     *      イベントが決済後に非同期で届く間に客が新しく入れた物まで消す。
     */
    java.util.List<CartEmptyItem> items = new java.util.ArrayList<>();

    /**
     * 결제된 주문 — cart 는 {@code cart-empty-<orderId>} 로 한 번만 뺀다. 없으면 재전달될 때 주문하지 않은 수량(그 사이 다시
     * 담은 같은 상품)까지 빠진다. 옛 발행자의 메시지는 null — 그때는 거르지 않는다.
     */
    // [JA] 決済された注文 — cart は一度だけ取り除く。なければ再配信で注文していない数量まで抜ける。
    Long orderId;

    public CartEmptyRequest(Long userId, boolean emptyCart) {
        this(userId, emptyCart, new java.util.ArrayList<>(), null);
    }

    public CartEmptyRequest(Long userId, boolean emptyCart, java.util.List<CartEmptyItem> items) {
        this(userId, emptyCart, items, null);
    }

    public java.util.List<CartEmptyItem> getItems() {
        return items == null ? java.util.List.of() : items;
    }
}
