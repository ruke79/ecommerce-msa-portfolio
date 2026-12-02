# 설계 02. 클래스 다이어그램 — 서비스별 도메인 모델

[日本語](02-class-diagrams.md) | **한국어**

> 작성일: 2026-11-29 · 상태: ✅ · 근거: 각 서비스 `src/main` 의 JPA 엔티티 · Mongo 문서 · 열거형(코드에서 읽었다 — 손으로 짐작한 관계 없음)
>
> 관련: [01 유스케이스](01-use-cases.ko.md) · [03 업무 프로세스](03-business-processes.ko.md) · [04 시퀀스 · 상태](04-sequence-and-state.ko.md) · [69 ERD — 실제 스키마](../69-erd.ko.md)

## 0. 읽는 법

- **표(열 · 인덱스 · FK)는 [docs/69 ERD](../69-erd.ko.md) 가 원본이다** — 마이그레이션을 적용한 PostgreSQL 에서 자동으로 뽑는다(`ops/tools/gen-erd.py`). 이 문서는 그 위의 **객체 모델**(엔티티 · 열거형 · 도메인 메서드 · 서비스 컴포넌트)만 그린다. 열을 하나하나 옮기지 않고 도메인을 이해하는 데 필요한 필드만 적었다.
- 선 — `*--` 는 같은 서비스 안의 JPA 연관(앞쪽이 집합 루트), `..>` 는 **서비스 사이의 id 참조**(DB 가 달라 FK 도 JPA 연관도 없다 — 정합성은 사가 · 아웃박스 · 대사 배치가 맞춘다).
- 모든 to-one 연관은 LAZY(가드 `EntityMappingGuardTest`), 엔티티에 `@Data` 는 없다(`EntityLombokGuardTest`).
- 공통 관례: id 는 대부분 TSID `Long`(`@Tsid` — 브라우저로는 문자열), 서비스마다 자기 `BaseEntity`(`version` · `createdAt/By` · `updatedAt/By`). 아웃박스 · 처리 원장 표는 `Persistable<String>` 으로 `isNew()` 를 직접 관리한다(INSERT 전에 SELECT 하지 않게).

## 1. 서비스 지도 — 집합 루트와 서비스 사이 참조

```mermaid
classDiagram
    direction LR
    class User["user · User"]
    class Product["catalog · Product"]
    class StockReservation["catalog · StockReservation"]
    class Cart["cart · Cart"]
    class Coupon["coupon · Coupon"]
    class Order["order · Order"]
    class Payment["pay · Payment"]
    class Delivery["delivery · Delivery"]
    class Notification["notification · Notification"]
    class SupportThread["chat · SupportThread"]
    class OrderSagaState["saga-projection · OrderSagaState"]

    Cart ..> User : userId
    Cart ..> Product : productId · colorId
    Coupon ..> User : userId
    Coupon ..> Order : usedOrderId · paymentOrderId
    Order ..> User : customerId
    Order ..> Product : productId · skuCode
    Order ..> Coupon : couponApplied(이름)
    StockReservation ..> Order : orderId
    Payment ..> Order : orderId · trackingId
    Delivery ..> Order : orderId · orderProductId
    Notification ..> User : recipientId
    SupportThread ..> User : customerId · agentId
    OrderSagaState ..> Order : orderId(Kafka 키)
```

| 서비스 | 집합 루트 | 스키마 | 저장소 |
|---|---|---|---|
| user-service | `User` | `users` | PostgreSQL + Redis(리프레시 토큰) |
| catalog-service | `Product` · `Category` · `StockReservation` · `Event` | `product` · `content` | PostgreSQL (+ 선택 Elasticsearch) |
| cart-service | `Cart` | `cart` | PostgreSQL + Redis 캐시 |
| coupon-service | `Coupon` | `coupon` | PostgreSQL |
| order-service | `Order` | `orders` | PostgreSQL |
| pay-service | `Payment` | `pay` | PostgreSQL |
| delivery-service | `Delivery` | `delivery` | PostgreSQL |
| notification-service | `Notification` · `MailMessage` | `notification` | PostgreSQL |
| chat-service | `ChatRoom` · `SupportThread` | `chat` | PostgreSQL + MongoDB(메시지) |
| saga-projection | `OrderSagaState` · `OrderTimeline` | — | Kafka Streams 상태 저장소(읽기 모델 — 진실은 order DB) |
| autocomplete-service | — | — | 전용 Redis(Trie) · ES(completion) |

## 2. 공통 타입(common)

`common` 에는 JPA 엔티티가 없다 — 서비스 사이에서 오가는 **열거형 · 메시지 DTO · Avro 스키마**만 둔다.

```mermaid
classDiagram
    class OrderStatus {
        <<enumeration>>
        NOT_PROCESSED
        UNPAID
        PAID
        PROCESSING
        DISPATCHED
        DELIVERED
        COMPLETED
        CANCELED
        REFUNDED
    }
    class PaymentStatus {
        <<enumeration>>
        COMPLETED
        CANCELED
        FAILED
    }
    class PaymentProvider {
        <<enumeration>>
        PAYPAL
        STRIPE
        PORTONE
        BANK_TRANSFER
    }
    class OutboxStatus {
        <<enumeration>>
        STARTED
        COMPLETED
        FAILED
    }
    class CouponStatus {
        <<enumeration>>
        NOT_USED
        USED
    }
    class CouponScope {
        <<enumeration>>
        ALL
        CATEGORY
        PRODUCT
    }
    class CustomerTier {
        <<enumeration>>
        BASIC
        SILVER
        GOLD
        VIP
    }
    class PaymentRequest {
        <<message>>
    }
    class PaymentResponse {
        <<message>>
    }
    class CartEmptyRequest {
        <<message>>
    }
    class CouponRollbackRequest {
        <<message>>
    }
    class ProductUpdateRequest {
        <<message>>
    }
    class UserCreatedRequest {
        <<message>>
    }
```

- 그 밖의 열거형: `PaymentType`(PAYPAL · STRIPE · PORTONE · CREDIT_CARD · CASH) · `OrderApprovalStatus` · `AudienceSegment`(ALL · NEW_USER · … · TIER_VIP — 기획전 대상) · `MessageType`(chat) · `TokenStatus` · `OperationStatus`.
- Avro(`common/src/main/avro`): `OrderSagaState`(phase = `SagaPhase` REQUESTED · COMPLETED · FAILED · CANCELED · ORPHAN_RESPONSE) · `OrderTimeline` · `OrderTimelineEntry` — saga-projection 이 만든다(§10).
- `OutboxStatus` 는 user-service 에 같은 모양의 사본(`userservice.message.OutboxStatus`)이 하나 더 있다.
- `AggregateRoot<ID>` 와 그 하위 `order-service domain/entity/OrderEntity` 는 예전 헥사고날 시도의 POJO 로 JPA 가 아니다 — 실제 주문 엔티티는 `model/Order` 다.

## 3. order-service

```mermaid
classDiagram
    class Order {
        Long orderId
        String trackingId
        Long customerId
        OrderStatus orderStatus
        PaymentProvider paymentProvider
        String providerPaymentId
        BigDecimal total
        BigDecimal totalBeforeDiscount
        BigDecimal shippingPrice
        String couponApplied
        String currency
        BigDecimal chargedAmount
        BigDecimal refundedAmount
        LocalDateTime depositDeadline
        LocalDateTime stockHoldUntil
        boolean awaitingReturn
        markPaid(at)
        hasVirtualAccount() boolean
        remainingRefundable() BigDecimal
    }
    class OrderProduct {
        Long orderProductId
        Long productId
        Long colorId
        String skuCode
        String size
        int qty
        BigDecimal price
        int refundedQty
        int returnedQty
        int restockedQty
        int shortQty
        remainingToRefund() int
        remainingToReturn() int
        allocatedQty() int
        pendingRestock() int
    }
    class OrderAddress {
        Long orderAddressId
        String firstname
        String lastname
        String address1
        String city
        String zipCode
        String country
        String phoneNumber
    }
    class OrderRefund {
        Long orderRefundId
        String refundRef
        BigDecimal amount
        BigDecimal chargedAmount
        String reason
        String items
    }
    class PaymentOutboxEvent {
        String id
        String aggregateId
        String eventType
        String payload
        OutboxStatus outboxStatus
        String traceContext
    }
    Order "1" *-- "1..*" OrderProduct : orderedProducts
    Order "1" *-- "0..1" OrderAddress : shippingAddress
    Order "1" *-- "0..*" OrderRefund : refunds
```

- 주문 상태는 **`OrderStatusChanger` 로만** 바꾼다 — 같은 트랜잭션에 `order-status` 아웃박스 행을 쓴다(B-78, [docs/76](../76-order-status-read-model.ko.md)).
- `OrderProduct` 의 수량 칸이 넷(환불 · 반품 · 재입고 · 품절)인 것은 부분 환불 · 부분 품절 취소를 줄마다 셀 수 있게 하려는 것이다([docs/53](../53-restock-and-sold-out.ko.md)).
- `PaymentOutboxEvent` 는 `payment_outbox_event` 표 하나에 결제 요청 · 상태 · 장바구니 비우기 · 재고 차감 · 배송 재동기화 행을 `eventType` 으로 함께 담는다(월 파티션 — [docs/09](../09-postgresql-partitioning-sharding.ko.md)). `orders.processed_event` 는 엔티티 없이 네이티브 SQL(`ProcessedEventLedger`)로 쓴다.

```mermaid
classDiagram
    class OrderService
    class OrderStatusChanger {
        change(order, next, source)
        markPaid(order, at)
        created(order)
    }
    class OrderSaga {
        process(PaymentResponse)
        rollback(order)
        compensateRefund(order)
        compensateCancel(order)
        restock(order)
    }
    class PaymentGateway {
        <<interface>>
    }
    class RefundingGateway {
        <<interface>>
    }
    class StockReservationPort {
        <<interface>>
    }
    class GrpcStockReservationPort
    class FeignStockReservationPort
    class PaymentOutboxScheduler
    OrderService --> OrderStatusChanger
    OrderService --> StockReservationPort
    OrderService --> PaymentGateway
    OrderSaga --> OrderStatusChanger
    PaymentGateway <|.. StripeCheckoutGateway
    PaymentGateway <|.. PaypalPaymentGateway
    PaymentGateway <|.. PortOneV2PaymentGateway
    PaymentGateway <|.. BankTransferGateway
    RefundingGateway <|.. StripeCheckoutGateway
    StockReservationPort <|.. GrpcStockReservationPort
    StockReservationPort <|.. FeignStockReservationPort
    PaymentOutboxScheduler ..> PaymentOutboxEvent : 릴레이
```

- 결제 수단은 `PaymentGateway`(+ 환불 가능 `RefundingGateway` · 결제창 `HostedCheckoutGateway`) 구현을 `PaymentGateways` 가 고른다 — 수단을 더할 때 주문 흐름을 고치지 않는다.
- 재고 예약은 `StockReservationPort` — 기본 gRPC(`StockReservationGrpcService`), 대체 Feign. 상류 Feign 호출은 `UpstreamCircuitBreakers` 가 감싼다([docs/101](../101-feign-circuit-breakers.ko.md)).
- Kafka: 받는 쪽 `PaymentResponseKafkaListener`(payment) · `DeliveryStatusKafkaListener`(delivery-status) · `StockShortageKafkaListener`(stock-shortage), 보내는 쪽은 토픽마다 발행기(order-status · order-completed · order-refunded · cart-empty · cart-rollback · coupon-rollback · delivery-resync · product-update).

## 4. pay-service · coupon-service · cart-service

```mermaid
classDiagram
    class Payment {
        Long paymentId
        Long orderId
        Long customerId
        String trackingId
        BigDecimal amounts
        PaymentProvider paymentProvider
        String providerPaymentId
        PaymentType paymentType
        PaymentStatus paymentStatus
        markCanceled()
    }
    class OrderOutboxEvent {
        String id
        String eventType
        String payload
        OutboxStatus outboxStatus
    }
    class Coupon {
        Long couponId
        Long userId
        String name
        int discount
        LocalDateTime startDate
        LocalDateTime endDate
        CouponStatus couponStatus
        CouponScope scope
        Long usedOrderId
        Long paymentOrderId
        LocalDateTime paymentUntil
        isUsableAt(when) boolean
        inPaymentByAnotherOrder(orderId, now) boolean
        clearPayment()
    }
    class CouponTarget {
        Long couponTargetId
        Long couponId
        CouponScope targetType
        String targetValue
    }
    class Cart {
        Long cartId
        Long userId
        BigDecimal cartTotal
        BigDecimal totalAfterDiscount
    }
    class CartProduct {
        Long cartproductId
        Long productId
        Long colorId
        String skuCode
        String size
        int style
        int qty
        BigDecimal price
        BigDecimal shipping
        boolean selected
    }
    Coupon "1" .. "0..*" CouponTarget : couponId(JPA 연관 없음)
    Cart "1" *-- "0..*" CartProduct : cartProducts(@OrderBy cartproductId)
```

- **pay**: `Payment` 는 `(orderId, trackingId)` 유니크 — 같은 주문의 결제 요청이 다시 와도 한 줄(유니크 위반은 '이미 처리됨'). 결제 응답은 `OrderOutboxEvent` 아웃박스로(`OrderOutboxScheduler`). 받는 쪽 `PaymentRequestKafkaListener`(order 토픽).
- **coupon**: 쿠폰은 사용자마다 한 장씩 발급된다(`userId`). `paymentOrderId` · `paymentUntil` 은 결제 시작부터 확정까지 **그 주문이 쿠폰을 잡아 두는** 칸, `usedOrderId` 는 쓴 주문(coupon V6 · V7). `CouponTarget.targetValue` 는 catalog 의 categoryId · productId. 받는 쪽 `PaymentResponseConsumer` · `CouponRollbackConsumer` · `UserCreatedConsumer`, 처리 원장 `ProcessedEvent`.
- **cart**: 사용자당 장바구니 하나(`user_id` 유니크 — `CartOnePerUserMigrationTest`). 줄 순서는 `@OrderBy("cartproductId ASC")`(TSID = 담은 순서). 엔티티에 도메인 메서드는 없고 규칙은 `CartService` 에(수량 1 ~ 1000 · 요청 100줄 상한). 받는 쪽 `CartEmptyConsumer` · `CartRollbackConsumer` · `CouponUseConsumer`.

## 5. catalog-service

```mermaid
classDiagram
    class Category {
        Long categoryId
        String categoryName
        String slug
    }
    class Subcategory {
        Long subcategoryId
        String subcategoryName
        String slug
    }
    class Product {
        Long productId
        String name
        String description
        String brand
        String slug
        String status
        float rating
        BigDecimal shipping
        replaceDetails()
        replaceQuestions()
    }
    class ProductSubcategory {
        Long id
    }
    class ProductSku {
        Long skuproductId
        String sku
        List~String~ images
        int discount
        int sold
    }
    class ProductColor {
        Long colorId
        String color
        String colorImage
    }
    class ProductSize {
        Long sizeId
        String size
        int quantity
        BigDecimal price
        String skuCode
    }
    class ProductDetails {
        String name
        String value
    }
    class ProductQA {
        String question
        String answer
    }
    class StockReservation {
        Long id
        Long orderId
        Long productId
        Long colorId
        String size
        int qty
        Status status
        Instant expiresAt
        rehold(qty, expiresAt, now)
        commit(now)
        release(now)
    }
    class StockReservationStatus["StockReservation.Status"] {
        <<enumeration>>
        HELD
        COMMITTED
        RELEASED
    }
    class StockShortage {
        String eventId
        Long orderId
        String payload
        LocalDateTime publishedAt
        markPublished()
    }
    Category "1" *-- "0..*" Subcategory
    Category "1" o-- "0..*" Product
    Product "1" *-- "0..*" ProductSubcategory
    Subcategory "1" o-- "0..*" ProductSubcategory
    Product "1" *-- "1..*" ProductSku
    ProductSku "0..*" --> "0..1" ProductColor : color
    ProductSku "1" *-- "1..*" ProductSize : sizes
    Product "1" *-- "0..*" ProductDetails
    Product "1" *-- "0..*" ProductQA
    StockReservation --> StockReservationStatus
```

- **SKU 는 사이즈 단위**다 — 재고 · 가격 · `skuCode` 가 `ProductSize` 에 있다(`ProductSku` 는 색상 하나의 묶음, [docs/65](../65-size-level-sku.ko.md)). 장바구니 · 주문의 `skuCode` 가 가리키는 것도 이 줄이다.
- `ProductSubcategory` 는 상품 ↔ 하위 카테고리 다대다를 위한 **명시적 연결 엔티티**다(버전 칸을 따로 갖는다).
- `StockReservation` 은 결제 전 재고 예약([docs/59](../59-stock-reservation.ko.md)) — 상태 전이는 [04 §4](04-sequence-and-state.ko.md). `StockShortage` 는 결제 확정 차감이 모자랄 때 쓰는 아웃박스 겸 기록(→ order `stock-shortage`).
- 콘텐츠(`content` 스키마, BaseEntity 없음): `Event`(기획전 — `EventStatus` DRAFT · SCHEDULED · ACTIVE · ENDED, 대상 `AudienceSegment`, 상품 · 카테고리 할인율은 `@ElementCollection`) · `Banner` · `Notice` · `HomeSection`.
- Elasticsearch 문서(`document/`, `createIndex=false`)는 표마다 평평한 투영(`ProductDocument` · `ProductSkuDocument` …)이다 — 진실은 PostgreSQL, ES 는 선택(운영은 없음, [docs/13](../13-secrets-dbha-es-search.ko.md)).
- 검색 · 재고 컴포넌트: `SearchEngineSelector` → `SearchService`(DB) | `EsProductSearchService`, `SearchBulkhead`(격벽) · `SearchFilterFacets` · `FacetWarmer`; `StockReservationService` · `StockReservationExpiry` · `StockReservationGrpcService`.

## 6. user-service

```mermaid
classDiagram
    class User {
        Long userId
        String username
        String email
        String password
        boolean emailVerified
        boolean enabled
        boolean accountNonLocked
        boolean isTwoFactorEnabled
        boolean smsTwoFactorEnabled
        CustomerTier tier
        long lifetimeOrderCount
        String signUpMethod
        LocalDateTime withdrawalRequestedAt
        canSignIn() boolean
        requiresTwoFactor() boolean
        hasPurchased() boolean
        tierOrBasic() CustomerTier
    }
    class Role {
        Long roleId
        AppRole roleName
    }
    class AppRole {
        <<enumeration>>
        ROLE_USER
        ROLE_ADMIN
        ROLE_SUPPORT
    }
    class ShippingAddress {
        String address1
        String zipCode
        String phoneNumber
        boolean active
        applyFrom(AddressDto)
    }
    class WishItem {
        Long productId
        String style
    }
    class Review {
        Long productId
        float rating
        String review
        String fit
    }
    class ReviewStyle {
        String color
        String image
    }
    class VerificationToken {
        String token
        Date expiryDate
        refresh(rawToken, ttl)
    }
    class PasswordResetToken {
        String token
        Instant expiryDate
        boolean used
        markUsed()
    }
    class KnownDevice {
        Long userId
        String tokenHash
        String lastIp
        touch()
    }
    class PasskeyCredential {
        Long userId
        String credentialId
        long signCount
    }
    class TwoFactorRecoveryCode {
        Long userId
        String codeHash
        LocalDateTime usedAt
    }
    class RefreshToken {
        <<RedisHash>>
        String sessionId
        String userId
        String token
    }
    class OutboxEvent {
        String eventType
        OutboxStatus outboxStatus
        markCompleted()
        markFailed()
    }
    User "0..*" --> "1" Role
    Role --> AppRole
    User "1" *-- "0..*" ShippingAddress
    User "1" *-- "0..*" WishItem
    User "1" *-- "0..*" Review : reviewedBy
    Review "1" *-- "1" ReviewStyle
    User "1" -- "0..1" VerificationToken
    User "1" -- "0..*" PasswordResetToken
    User "1" .. "0..*" KnownDevice : userId
    User "1" .. "0..*" PasskeyCredential : userId
    User "1" .. "0..*" TwoFactorRecoveryCode : userId
```

- 보안용 표(`KnownDevice` · `PasskeyCredential` · `TwoFactorRecoveryCode` · `ReviewLike`)는 JPA 연관 없이 `userId` 만 갖는다 — 사용자 그래프를 읽을 때 딸려 오지 않게.
- 민감 값은 원문을 두지 않는다: 기기 토큰은 SHA-256(`tokenHash`), 복구 코드는 HMAC(`codeHash`), IP 는 마스킹. 리프레시 토큰은 Redis(`@RedisHash`, 14일) — 묶음 · 해제 표시(`rt:fam` · `rt:revoked`)와 게이트웨이의 `auth:cutoff:<uid>` 도 Redis 다([docs/57 §22](../57-remaining-priorities.ko.md)).
- 아웃박스 `OutboxEvent` 에는 가입(`user-created`) · 생애 주기 이벤트와 **메일 행**(`registration-mail` · `password-reset-mail` — 토큰 · 이메일 없음, 보낼 때 `RegistrationMailRelay` 가 토큰을 만든다)이 함께 들어간다.
- Kafka 리스너는 없다(보내기만): `user-created` · `user-updated` · `user-deleted` · `outgoing-mail` · `security-alert`.

## 7. delivery-service

```mermaid
classDiagram
    class Delivery {
        Long deliveryId
        Long orderId
        Long customerId
        String recipientName
        String postalCode
        String addressLine1
        Long version
        addShipment(international) Shipment
        overallStatus() DeliveryStatus
        canChangeAddress() boolean
        changeAddress(...)
        syncShippableQuantities(map)
        cancel()
    }
    class Shipment {
        Long shipmentId
        int sequenceNo
        String carrierCode
        String trackingNumber
        DeliveryStatus status
        LocalDateTime estimatedAt
        boolean international
        LocalDateTime nextPollAt
        int pollFailures
        assignTracking()
        advanceTo(next, occurredAt)
        cancel()
        leaseUntil()
    }
    class ShipmentItem {
        Long orderProductId
        Long productId
        int quantity
        String skuCode
    }
    class DeliveryEvent {
        DeliveryStatus status
        LocalDateTime occurredAt
        String location
        String dedupKey
    }
    class AddressChange {
        Long changedBy
        String previousAddress
        String newAddress
    }
    class Carrier {
        String carrierCode
        String nameKo
        boolean supportsTracking
        trackingUrlFor(trackingNumber) String
    }
    class CarrierAdapter {
        <<interface>>
    }
    Delivery "1" *-- "1..*" Shipment : shipments
    Delivery "1" *-- "0..*" AddressChange
    Shipment "1" *-- "1..*" ShipmentItem : items
    Shipment "1" *-- "0..*" DeliveryEvent : events
    Shipment ..> Carrier : carrierCode
    CarrierAdapter <|.. KoreaPostCarrierAdapter
    CarrierAdapter <|.. SimulatedCarrierAdapter
```

- 주문 하나 = `Delivery` 하나, 분할 배송이면 `Shipment`(상자)가 여럿. 주문에 알리는 상태는 `overallStatus()` — **가장 뒤처진 상자**(분할 배송에서 상자 하나 도착으로 주문이 DELIVERED 가 되지 않게 — 리뷰 D-H1).
- `DeliveryStatus` 는 12개(PENDING · INFO_RECEIVED · PICKED_UP · IN_TRANSIT · CUSTOMS_HOLD · CUSTOMS_CLEARED · OUT_FOR_DELIVERY · ATTEMPT_FAILED · DELIVERED · EXCEPTION · RETURNED · CANCELLED) — 철자가 `CANCELLED` 로 주문의 `CANCELED` 와 다르다. 전이는 [04 §5](04-sequence-and-state.ko.md).
- `DeliveryEvent.dedupKey` 로 택배사 조회 결과의 같은 스캔을 한 번만 적는다. 아웃박스(`delivery.outbox_event`)는 엔티티 없이 `DeliveryOutbox`(JdbcTemplate) · `DeliveryOutboxRelay`.

## 8. notification-service

```mermaid
classDiagram
    class Notification {
        Long notificationId
        Long recipientId
        NotificationType type
        String title
        boolean read
        SmsStatus smsStatus
        int smsAttempts
        String sourceEventId
        markRead()
        recordSmsAttempt()
        scheduleSmsRetry()
        giveUpSms()
    }
    class BroadcastNotification {
        Long broadcastId
        NotificationType type
        LocalDateTime startsAt
        LocalDateTime endsAt
    }
    class BroadcastRead {
        Long broadcastId
        Long recipientId
        LocalDateTime readAt
        boolean dismissed
    }
    class NotificationPreference {
        Long userId
        String phoneE164
        boolean phoneVerified
        boolean smsEnabled
        boolean emailEnabled
        shouldSendSms(type) boolean
        shouldSendEmail(type) boolean
    }
    class MailMessage {
        String toEmail
        MailKind kind
        MailStatus status
        int attempts
        LocalDateTime nextAttemptAt
        recordAttempt()
        scheduleRetry()
        giveUp()
        canRetry(max) boolean
    }
    class PhoneVerification {
        Long userId
        String codeHash
        int attempts
        boolean consumed
        Purpose purpose
        recordFailedAttempt()
        consume()
    }
    class RestockSubscription {
        Long userId
        Long productId
        String size
        LocalDateTime notifiedAt
        markNotified(at)
    }
    class MailSender {
        <<interface>>
    }
    class SmsSender {
        <<interface>>
    }
    BroadcastNotification "1" .. "0..*" BroadcastRead : broadcastId
    MailSender <|.. SmtpMailSender
    MailSender <|.. LoggingMailSender
    SmsSender <|.. HttpSmsSender
    SmsSender <|.. LoggingSmsSender
```

- 개인 알림(`Notification`)과 전체 공지(`BroadcastNotification` + 사람마다 읽음 `BroadcastRead`)를 나눴다 — 공지 하나를 사용자 수만큼 복사하지 않는다.
- 메일 · SMS 는 행이 재시도 상태를 갖는다(`MailStatus` · `SmsStatus` PENDING → SENT | RETRYABLE → FAILED, `RetryBackoff`). `PhoneVerification.purpose` 로 번호 등록 코드와 로그인 2단계 코드를 나눈다(V12).
- `sourceEventId` 가 Kafka 재전달의 멱등 키다. 받는 토픽이 가장 많은 서비스다 — `NotificationEventListener` 열 토픽 · `BroadcastEventListener` · `RestockEventListener` · `OutgoingMailListener`.

## 9. chat-service

```mermaid
classDiagram
    class ChatMember {
        Long id
        String nickname
        MemberRole role
        applyProfile()
        anonymize()
    }
    class ChatRoom {
        Long id
        String roomUid
        String roomName
    }
    class ParticipantChatRoom {
        Long id
    }
    class SupportThread {
        Long id
        Long customerId
        Long agentId
        SupportThreadStatus status
        SupportTopic topic
        boolean awaitingReply
        Short rating
        close(now)
        rate(score, comment, now)
        release()
        recordMessage(content, fromCustomer, now)
    }
    class ChatMessage {
        <<MongoDocument>>
        String id
        MessageType type
        String roomId
        Long senderId
        String content
    }
    ChatMember "1" *-- "0..*" ParticipantChatRoom
    ChatRoom "1" o-- "0..*" ParticipantChatRoom
    ChatMessage ..> ChatRoom : roomId(값)
```

- `ChatMember.id` 는 user-service 의 userId 를 그대로 쓴다(생성하지 않는다 — `user-created` · `user-updated` · `user-deleted` 를 받아 맞춘다, 탈퇴는 `anonymize()`).
- 메시지 본문은 MongoDB(`chat` 컬렉션), 방 · 참여 · 상담 스레드는 PostgreSQL. 상담 상태 `SupportThreadStatus` WAITING → ACTIVE → CLOSED([04 §7](04-sequence-and-state.ko.md)).
- 구독자에게 보내는 곳은 `StompFanout` 하나(Redis pub/sub 으로 모든 파드에 — B-107).

## 10. saga-projection — 읽기 모델

```mermaid
classDiagram
    class OrderSagaState {
        <<Avro>>
        long orderId
        SagaPhase phase
        String paymentId
        String paymentStatus
        int requestCount
        int responseCount
    }
    class OrderTimeline {
        <<Avro>>
        long orderId
        String status
        int eventCount
    }
    class OrderTimelineEntry {
        <<Avro>>
        String eventId
        String previousStatus
        String status
        String source
    }
    class OrderSagaView {
        <<record>>
    }
    OrderTimeline "1" *-- "0..*" OrderTimelineEntry : entries
    OrderSagaView ..> OrderSagaState
    OrderSagaView ..> OrderTimeline
```

- JPA 가 없다 — Kafka Streams(`SagaTopology`)가 `order` · `payment` 토픽을 합쳐 `order-saga-state-store`, `order-status` 를 모아 `order-timeline-store` 를 만들고 `GET /api/saga/{orderId}` 가 `OrderSagaView` 로 답한다. **진실이 아니다** — 진실은 order 의 DB.
