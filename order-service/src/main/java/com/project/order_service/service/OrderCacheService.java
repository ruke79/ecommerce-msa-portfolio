package com.project.order_service.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.common.constants.PaymentStatus;
import com.project.common.constants.PaymentType;
import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;
import com.project.common.dto.ProductColorDto;
import com.project.common.dto.order.OrderAddressDto;
import com.project.common.dto.order.OrderDto;
import com.project.common.dto.order.OrderedProductDto;
import com.project.common.dto.order.request.OrderRequest;
import com.project.common.dto.request.PaypalPaymentRequest;
import com.project.common.message.dto.request.PaymentRequest;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.client.CartServiceClient;
import com.project.order_service.client.CatalogServiceClient;
import com.project.order_service.mapper.OrderAddressMapper;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderAddress;
import com.project.order_service.model.OrderProduct;
import com.project.order_service.outbox.PaymentOutboxHelper;
import com.project.order_service.repository.jpa.OrderAddressRepository;
import com.project.order_service.repository.jpa.OrderProductRepository;
import com.project.order_service.repository.jpa.OrderRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;


/**
 * 주문 읽기 · 쓰기의 얇은 겹 — Redis 캐시를 두지 않는다(docs/91 §4-1-1). 조회는 인덱스(주문 id · 고객 id)로 DB 에서 바로 한다.
 *
 * <p>주문 쓰기마다 {@code allEntries} 로 비우는 캐시는 공유 Redis 의 키 전체를 훑고(KEYS 는 Redis 를 막고, SCAN 은 쓰기 한 번에
 * 왕복 수백 번), 누구의 쓰기든 모든 손님의 캐시를 지워 거의 적중하지 않는다. 상세 캐시는 옛 상태를 보여 줄 수 있다(docs/25 §11.12).
 * 캐시를 다시 넣으려면 그 손님의 키만 지울 수 있는 모양(예: 손님마다 세대 번호)으로 — {@code allEntries} 는 order-service 가드가 막는다.
 *
 * <p>[JA] Redis キャッシュを置かない。照会はインデックスで DB から直接。allEntries で消すキャッシュは共有 Redis の全キーを走査し、
 * 誰の書き込みでも全員のキャッシュを消すのでほとんど当たらない。戻すならその客のキーだけを消せる形で。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderCacheService {

    private final OrderDataService orderDataService;
    /**
     * 조회 화면의 색상 — <b>트랜잭션 밖에서만</b> 부른다(아래 조회들은 @Transactional 이 없다). 트랜잭션 안에서
     * 부르면 catalog 가 느린 동안 DB 커넥션(풀 5개)을 쥐고 기다린다. [JA] 色は必ずトランザクションの外で呼ぶ。
     */
    private final CatalogServiceClient catalogServiceClient;

    private OrderDto toView(Order order) {
        return order == null ? null : OrderService.convertToOrderDto(order, OrderService.fetchColors(List.of(order), catalogServiceClient));
    }

    private Page<OrderDto> toView(Page<Order> page) {
        java.util.Map<String, ProductColorDto> colors = OrderService.fetchColors(page.getContent(), catalogServiceClient);
        return page.map(order -> OrderService.convertToOrderDto(order, colors));
    }
    
    @Transactional(readOnly = true)
    public List<Order> getOrdersByCustomerId(Long customerId) {
       return orderDataService.getOrdersByCustomerId(customerId);
    }

    /**
     * 새 주문 저장 + 관련 캐시 무효화.
     *
     * <p>⚠️ <b>여기서부터 트랜잭션이다.</b> 장바구니와 금액은 이미 정해진 값으로 받는다 —
     * 원격 호출은 {@code OrderService.createOrder} 가 트랜잭션 밖에서 끝냈다(docs/37 #5).
     * 이 자리에 Feign 호출을 다시 넣으면 DB 커넥션을 쥔 채 다른 서비스를 기다리게 된다.
     * <p>[JA] 新しい注文の保存 + 関連キャッシュの無効化。
     * ⚠️ <b>ここからトランザクションである。</b>カートと金額は既に決まった値で受け取る —
     * リモート呼び出しは {@code OrderService.createOrder} がトランザクションの外で済ませた(docs/37 #5)。
     * この場所に Feign 呼び出しを再び入れると、DB コネクションを握ったまま他のサービスを待つことになる。
     */
    @Transactional
    public Order createOrder(OrderRequest request, CartDto latestCart, OrderPricing.Amounts amounts,
            Long customerId) {
        return orderDataService.createOrder(request, latestCart, amounts, customerId);
    }

    /** 멱등 키를 실은 주문 생성(V26). 같은 고객 · 같은 키가 동시에 오면 늦은 쪽의 커밋이 유니크 제약으로 실패한다. */
    // [JA] 冪等キーを載せた注文作成(V26)。同じ顧客 · 同じキーが同時に来ると、遅い側のコミットがユニーク制約で失敗する。
    @Transactional
    public Order createOrder(OrderRequest request, CartDto latestCart, OrderPricing.Amounts amounts,
            Long customerId, String createKey) {
        return orderDataService.createOrder(request, latestCart, amounts, customerId, createKey);
    }

    @Transactional(readOnly = true)
    public Order findByCreateKey(Long customerId, String createKey) {
        return orderDataService.findByCreateKey(customerId, createKey);
    }

    // 키에 요청자 id 가 들어가는 이유: 소유권 검사가 결과를 가른다 — 남의 요청이 내 캐시 항목을 받으면 안 된다.
    // [JA] キーに要求者 id が入る理由: 所有権の検査が結果を分ける — 他人の要求が自分のキャッシュ項目を受け取ってはならない。
    public OrderDto getOrder(Long orderId, Long requesterId, String filter) {
       return toView(orderDataService.loadOrder(orderId, requesterId, filter));
    }

    /** 색상은 목록 전체에 한 번 부른다 — 주문마다 부르지 않는다. */
    // [JA] 色は一覧全体で一度だけ呼ぶ — 注文ごとに呼ばない。
    public List<OrderDto> getOrders(Long customerId, String filter) {
        List<Order> orders = orderDataService.loadOrders(customerId, filter);
        if (orders == null) {
            return null;
        }
        java.util.Map<String, ProductColorDto> colors = OrderService.fetchColors(
                orders.stream().filter(java.util.Objects::nonNull).toList(), catalogServiceClient);
        List<OrderDto> result = new ArrayList<>(orders.size());
        for (Order o : orders) {
            result.add(o == null ? null : OrderService.convertToOrderDto(o, colors));
        }
        return result;
    }

    /**
     * 주문 목록 — 커서 페이징.
     *
     * <p>주문 목록은 방금 한 주문이 보여야 하는 화면이다 — 이 클래스에는 이제 캐시가 없다(클래스 주석).
     * [JA] 注文一覧 — カーソルページング。注文一覧はたった今の注文が見えるべき画面だ — このクラスにはもうキャッシュがない(クラスコメント)。
     */
    public Page<OrderDto> getOrdersPage(Long customerId, String filter, Long cursor, int size) {
        return toView(orderDataService.loadOrdersPage(customerId, filter, cursor, size));
    }

         // 페이지별로 주문 목록을 조회하는 새로운 메서드
         // [JA] ページごとに注文一覧を取得する新しいメソッド
    public Page<OrderDto> getOrdersByCustomerIdWithPagination(Long customerId, int page, int size) {
        return toView(orderDataService.loadOrdersByCustomerIdWithPagination(customerId, page, size));
    }

        // --- 점진적 로딩(커서 기반 페이징) 메서드 추가 ---
        // [JA] --- 段階的ロード(カーソルベースのページング)メソッド追加 ---
    /**
    /**
    /**
    /**
     * 고객 ID로 주문 목록을 커서 기반으로 조회합니다 (점진적 로딩).
     * <p>[JA] 顧客 ID で注文一覧をカーソルベースで照会する (段階的ロード)。
     * @param customerId 조회할 고객의 ID
     *                   [JA] 照会する顧客の ID
     * @param cursorId 마지막으로 조회한 주문의 ID (첫 페이지 조회 시 null)
     *                 [JA] 最後に照会した注文の ID (最初のページの照会時は null)
     * @param size 페이지당 주문 개수
     *             [JA] ページあたりの注文数
     * @return OrderDto 목록과 다음 커서 ID
     *         [JA] OrderDto 一覧と次のカーソル ID
     */
    public Page<OrderDto> getOrdersByCustomerIdWithCursor(Long customerId, Long cursorId, int size) {
        return toView(orderDataService.loadOrdersByCustomerIdWithCursor(customerId, cursorId, size));
    }
    

    // 결제 완료 처리 메서드
    // [JA] 決済完了処理のメソッド
    /**
    /**
    /**
    /**
     * 확인된 결제를 반영한다 — 제공자와 무관하게. 규칙은 OrderDataService 가 갖는다.
     * [JA] 確認済みの決済を反映する — 決済代行会社に関係なく。ルールは OrderDataService が持つ。
     *
     *
     *
     *
     */
    // 🔴 트랜잭션을 열지 않는다 — 열면 그 커넥션을 쥔 채 아래가 결제사를 부른다(OrderDataService.recordPayment 주석).
    // [JA] トランザクションを開かない — 開くとその接続を持ったまま決済会社を呼ぶ。
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void recordPayment(String trackingId, PaymentProvider provider, String providerPaymentId,
            Long requesterId) {
        orderDataService.recordPayment(trackingId, provider, providerPaymentId, requesterId);
    }

    /** 주문 취소. 목록·상세 캐시가 옛 상태를 계속 보여 주면 취소가 안 된 것처럼 보인다. */
    // [JA] 注文取消。一覧・詳細キャッシュが古い状態を見せ続けると、取消できていないように見える。
    @Transactional
    /** 추적 번호로 주문 — 캐시 없이(방금 바뀐 상태를 봐야 한다). */
    // [JA] 追跡番号で注文 — キャッシュなしで(今変わった状態を見なければならない)。
    public Order getOrderByTrackingId(String trackingId) {
        return orderDataService.getOrderByTrackingId(trackingId);
    }

    /** 재고가 모자라 성립하지 않은 주문을 지운다(docs/59). [JA] 在庫不足で成立しなかった注文を消す(docs/59)。 */
    public boolean discardUnplaced(Long orderId) {
        return orderDataService.discardUnplaced(orderId);
    }

    /** 결제 시작 — 이 주문의 결제창을 하나로(V27). 화면에 보이는 값이 아니라 캐시를 비우지 않는다. */
    // [JA] 決済開始 — この注文の決済画面を一つに(V27)。画面に見える値ではないのでキャッシュを空にしない。
    public void startPaymentAttempt(String trackingId, String attempt, java.time.Duration window) {
        orderDataService.startPaymentAttempt(trackingId, attempt, window);
    }

    /** 합성 고객 여정의 주문 표지(V32). 화면에 보이는 값이 아니라 캐시를 비우지 않는다. [JA] 合成顧客の旅の注文の印(V32)。画面に出る値ではないのでキャッシュを消さない。 */
    public void markSynthetic(Long orderId) {
        orderDataService.markSynthetic(orderId);
    }

    /** 재고 예약의 만료 시각(docs/59). [JA] 在庫引当の期限時刻(docs/59)。 */
    public void recordStockHold(Long orderId, java.time.LocalDateTime holdUntil) {
        orderDataService.recordStockHold(orderId, holdUntil);
    }

    /** 같은 고객의 앞선 결제 전 주문의 예약을 새 주문에 넘긴다(docs/59 §4). [JA] 同じ顧客の先行する決済前注文の引当を新しい注文へ引き継ぐ(docs/59 §4)。 */
    public java.util.List<Long> supersedeStockHolds(Long customerId, Long keepOrderId, java.time.LocalDateTime now) {
        return orderDataService.supersedeStockHolds(customerId, keepOrderId, now);
    }

    public void cancelPaypalPayment(PaypalPaymentRequest request, Long requesterId) {
        orderDataService.cancelPaypalPayment(request, requesterId);
    }

    /**
     * 관리자 목록. <b>캐시하지 않는다</b> — 환불 직후 관리자가 보는 화면이 옛 상태를
     * 보여 주면 같은 주문을 또 환불하려 든다(서버는 멱등하지만 화면이 거짓말한다).
     * <p>[JA] 管理者一覧。<b>キャッシュしない</b> — 返金直後に管理者が見る画面が古い状態を
     * 見せると同じ注文をまた返金しようとする(サーバは冪等だが画面が嘘をつく)。
     */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<com.project.common.dto.order.AdminOrderSummaryDto>
            listOrdersForAdmin(String status, String trackingId, int page, int size) {
        return orderDataService.listOrdersForAdmin(status, trackingId, page, size);
    }

    /** 환불. 규칙은 OrderDataService 가 갖는다. 캐시를 비우는 이유는 결제 반영과 같다. */
    // [JA] 返金。ルールは OrderDataService が持つ。キャッシュを空にする理由は決済反映と同じ。
    @Transactional
    public com.project.order_service.model.Order refundOrder(String trackingId, Long requesterId,
            boolean admin, String reason,
            java.util.List<com.project.common.dto.request.OrderItemQtyRequest> items) {
        return orderDataService.refundOrder(trackingId, requesterId, admin, reason, items);
    }

    // ── 무통장입금 (docs/49 §11) — 상태가 바뀌므로 결제 반영과 같은 범위를 비운다 ──
    // [JA] ── 銀行振込 (docs/49 §11) — 状態が変わるので決済反映と同じ範囲を空にする ──

    @Transactional
    public com.project.order_service.model.Order startBankTransfer(String trackingId, Long requesterId,
            String depositorName, int deadlineHours) {
        return orderDataService.startBankTransfer(trackingId, requesterId, depositorName, deadlineHours);
    }

    @Transactional
    public com.project.order_service.model.Order registerVirtualAccount(String trackingId, String paymentRef,
            com.project.order_service.payment.portone.VirtualAccount va, Long requesterId, int fallbackDeadlineHours) {
        return orderDataService.registerVirtualAccount(trackingId, paymentRef, va, requesterId, fallbackDeadlineHours);
    }

    @Transactional
    public com.project.order_service.model.Order confirmDeposit(String trackingId, String depositReference) {
        return orderDataService.confirmDeposit(trackingId, depositReference);
    }

    @Transactional
    public com.project.order_service.model.Order cancelUnpaid(String trackingId, Long requesterId, boolean admin) {
        return orderDataService.cancelUnpaid(trackingId, requesterId, admin);
    }

    @Transactional
    public List<com.project.order_service.model.Order> expireUnpaid(LocalDateTime now) {
        return orderDataService.expireUnpaid(now);
    }

    /** 반품 입고. 고객 상세가 "반품 접수 중" 을 보여 주므로 상세 캐시를 비운다. */
    // [JA] 返品入庫。顧客の詳細が「返品受付中」を見せるので詳細キャッシュを空にする。
    @Transactional
    public com.project.order_service.model.Order receiveReturn(String trackingId, boolean restock,
            java.util.List<com.project.common.dto.request.OrderItemQtyRequest> items) {
        return orderDataService.receiveReturn(trackingId, restock, items);
    }
}
