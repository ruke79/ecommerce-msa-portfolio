# 設計 02. クラス図 — サービス別のドメインモデル

> 作成日: 2026-11-29 · 状態: ✅ · 根拠: 各サービス `src/main` の JPA エンティティ · Mongo ドキュメント · 列挙型(コードから読み取った — 手で推測した関係はない)
>
> 関連: [01 ユースケース](01-use-cases.md) · [03 業務プロセス](03-business-processes.md) · [04 シーケンス · 状態](04-sequence-and-state.md) · [69 ERD — 実際のスキーマ](../69-erd.md) · [05 DB リレーションの決定](05-relationship-decisions.md)

## 0. 読み方

- **表(カラム · インデックス · FK)は [docs/69 ERD](../69-erd.md) が原本だ** — マイグレーションを適用した PostgreSQL から自動で抽出する(`ops/tools/gen-erd.py`)。この文書はその上の**オブジェクトモデル**(エンティティ · 列挙型 · ドメインメソッド · サービスコンポーネント)だけを描く。カラムを一つずつ写さず、ドメインの理解に必要なフィールドだけを書いた。
- 線 — `*--` は同じサービス内の JPA 関連(前側が集約ルート)、`..>` は**サービス間の id 参照**(DB が別なので FK も JPA 関連もない — 整合性はサガ · アウトボックス · 突き合わせバッチが保つ)。
- to-one 関連はすべて LAZY(ガード `EntityMappingGuardTest`)、エンティティに `@Data` はない(`EntityLombokGuardTest`)。
- 共通の慣例: id はほとんど TSID の `Long`(`@Tsid` — ブラウザには文字列)、サービスごとに自前の `BaseEntity`(`version` · `createdAt/By` · `updatedAt/By`)。アウトボックス · 処理台帳の表は `Persistable<String>` で `isNew()` を自分で管理する(INSERT の前に SELECT しないように)。

## 1. サービスマップ — 集約ルートとサービス間の参照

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
    Order ..> Coupon : couponApplied(名前)
    StockReservation ..> Order : orderId
    Payment ..> Order : orderId · trackingId
    Delivery ..> Order : orderId · orderProductId
    Notification ..> User : recipientId
    SupportThread ..> User : customerId · agentId
    OrderSagaState ..> Order : orderId(Kafka キー)
```

| サービス | 集約ルート | スキーマ | ストア |
|---|---|---|---|
| user-service | `User` | `users` | PostgreSQL + Redis(リフレッシュトークン) |
| catalog-service | `Product` · `Category` · `StockReservation` · `Event` | `product` · `content` | PostgreSQL (+ 任意で Elasticsearch) |
| cart-service | `Cart` | `cart` | PostgreSQL + Redis キャッシュ |
| coupon-service | `Coupon` | `coupon` | PostgreSQL |
| order-service | `Order` | `orders` | PostgreSQL |
| pay-service | `Payment` | `pay` | PostgreSQL |
| delivery-service | `Delivery` | `delivery` | PostgreSQL |
| notification-service | `Notification` · `MailMessage` | `notification` | PostgreSQL |
| chat-service | `ChatRoom` · `SupportThread` | `chat` | PostgreSQL + MongoDB(メッセージ) |
| saga-projection | `OrderSagaState` · `OrderTimeline` | — | Kafka Streams の状態ストア(読み取りモデル — 真実は order の DB) |
| autocomplete-service | — | — | 専用 Redis(Trie) · ES(completion) |

## 2. 共通の型(common)

`common` には JPA エンティティがない — サービス間でやり取りする**列挙型 · メッセージ DTO · Avro スキーマ**だけを置く。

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

- その他の列挙型: `PaymentType`(PAYPAL · STRIPE · PORTONE · CREDIT_CARD · CASH) · `OrderApprovalStatus` · `AudienceSegment`(ALL · NEW_USER · … · TIER_VIP — 特集の対象) · `MessageType`(chat) · `TokenStatus` · `OperationStatus`。
- Avro(`common/src/main/avro`): `OrderSagaState`(phase = `SagaPhase` REQUESTED · COMPLETED · FAILED · CANCELED · ORPHAN_RESPONSE) · `OrderTimeline` · `OrderTimelineEntry` — saga-projection が作る(§10)。
- `OutboxStatus` は user-service に同じ形のコピー(`userservice.message.OutboxStatus`)がもう一つある。
- `AggregateRoot<ID>` とその下位の `order-service domain/entity/OrderEntity` は以前のヘキサゴナルの試みの POJO で、JPA ではない — 実際の注文エンティティは `model/Order` だ。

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

- 注文の状態は **`OrderStatusChanger` でのみ**変える — 同じトランザクションで `order-status` アウトボックスの行を書く(B-78、[docs/76](../76-order-status-read-model.md))。
- `OrderProduct` の数量カラムが四つ(返金 · 返品 · 再入庫 · 欠品)あるのは、一部返金 · 一部の欠品キャンセルを行ごとに数えられるようにするためだ([docs/53](../53-restock-and-sold-out.md))。
- `PaymentOutboxEvent` は `payment_outbox_event` 表一つに、決済リクエスト · 状態 · カートを空にする · 在庫の引き落とし · 配送の再同期の行を `eventType` で一緒に入れる(月パーティション — [docs/09](../09-postgresql-partitioning-sharding.md))。`orders.processed_event` はエンティティなしでネイティブ SQL(`ProcessedEventLedger`)で書く。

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
    PaymentOutboxScheduler ..> PaymentOutboxEvent : リレー
```

- 決済手段は `PaymentGateway`(+ 返金可能な `RefundingGateway` · 決済画面の `HostedCheckoutGateway`)の実装を `PaymentGateways` が選ぶ — 手段を足すときに注文の流れを直さない。
- 在庫引当は `StockReservationPort` — 既定は gRPC(`StockReservationGrpcService`)、代替は Feign。上流の Feign 呼び出しは `UpstreamCircuitBreakers` が包む([docs/101](../101-feign-circuit-breakers.md))。
- Kafka: 受信側は `PaymentResponseKafkaListener`(payment) · `DeliveryStatusKafkaListener`(delivery-status) · `StockShortageKafkaListener`(stock-shortage)、送信側はトピックごとのパブリッシャー(order-status · order-completed · order-refunded · cart-empty · cart-rollback · coupon-rollback · delivery-resync · product-update)。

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
    Coupon "1" .. "0..*" CouponTarget : couponId(JPA 関連なし)
    Cart "1" *-- "0..*" CartProduct : cartProducts(@OrderBy cartproductId)
```

- **pay**: `Payment` は `(orderId, trackingId)` がユニーク — 同じ注文の決済リクエストが再び来ても 1 行(ユニーク違反は「処理済み」)。決済応答は `OrderOutboxEvent` アウトボックスで(`OrderOutboxScheduler`)。受信側は `PaymentRequestKafkaListener`(order トピック)。
- **coupon**: クーポンはユーザーごとに 1 枚ずつ発行される(`userId`)。`paymentOrderId` · `paymentUntil` は決済開始から確定まで**その注文がクーポンを押さえておく**カラム、`usedOrderId` は使った注文(coupon V6 · V7)。`CouponTarget.targetValue` は catalog の categoryId · productId。受信側は `PaymentResponseConsumer` · `CouponRollbackConsumer` · `UserCreatedConsumer`、処理台帳は `ProcessedEvent`。
- **cart**: ユーザーごとにカートは一つ(`user_id` がユニーク — `CartOnePerUserMigrationTest`)。行の順序は `@OrderBy("cartproductId ASC")`(TSID = 入れた順)。エンティティにドメインメソッドはなく、ルールは `CartService` に(数量 1 〜 1000 · リクエストは 100 行まで)。受信側は `CartEmptyConsumer` · `CartRollbackConsumer` · `CouponUseConsumer`。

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

- **SKU はサイズ単位**だ — 在庫 · 価格 · `skuCode` が `ProductSize` にある(`ProductSku` は色一つのまとまり、[docs/65](../65-size-level-sku.md))。カート · 注文の `skuCode` が指すのもこの行だ。
- `ProductSubcategory` は商品 ↔ サブカテゴリの多対多のための**明示的な連結エンティティ**だ(バージョンカラムを別に持つ)。
- `StockReservation` は決済前の在庫引当([docs/59](../59-stock-reservation.md)) — 状態遷移は [04 §4](04-sequence-and-state.md)。`StockShortage` は決済確定の引き落としが足りないときに書く、アウトボックス兼記録(→ order `stock-shortage`)。
- コンテンツ(`content` スキーマ、BaseEntity なし): `Event`(特集 — `EventStatus` DRAFT · SCHEDULED · ACTIVE · ENDED、対象は `AudienceSegment`、商品 · カテゴリの割引率は `@ElementCollection`) · `Banner` · `Notice` · `HomeSection`。
- Elasticsearch のドキュメント(`document/`、`createIndex=false`)は表ごとの平らな射影(`ProductDocument` · `ProductSkuDocument` …)だ — 真実は PostgreSQL、ES は任意(本番にはない、[docs/13](../13-secrets-dbha-es-search.md))。
- 検索 · 在庫のコンポーネント: `SearchEngineSelector` → `SearchService`(DB) | `EsProductSearchService`、`SearchBulkhead`(バルクヘッド) · `SearchFilterFacets` · `FacetWarmer`; `StockReservationService` · `StockReservationExpiry` · `StockReservationGrpcService`。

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

- セキュリティ用の表(`KnownDevice` · `PasskeyCredential` · `TwoFactorRecoveryCode` · `ReviewLike`)は JPA 関連なしで `userId` だけを持つ — ユーザーのグラフを読むときに付いてこないように。
- 機微な値は原文を置かない: 端末トークンは SHA-256(`tokenHash`)、リカバリーコードは HMAC(`codeHash`)、IP はマスキング。リフレッシュトークンは Redis(`@RedisHash`、14 日) — ファミリー · 失効の印(`rt:fam` · `rt:revoked`)とゲートウェイの `auth:cutoff:<uid>` も Redis だ([docs/57 §22](../57-remaining-priorities.md))。
- アウトボックス `OutboxEvent` には登録(`user-created`) · ライフサイクルのイベントと**メールの行**(`registration-mail` · `password-reset-mail` — トークン · メールアドレスなし、送るときに `RegistrationMailRelay` がトークンを作る)が一緒に入る。
- Kafka リスナーはない(送信のみ): `user-created` · `user-updated` · `user-deleted` · `outgoing-mail` · `security-alert`。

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

- 注文一つ = `Delivery` 一つ、分割配送なら `Shipment`(箱)が複数。注文に知らせる状態は `overallStatus()` — **最も遅れている箱**(分割配送で箱一つの到着によって注文が DELIVERED にならないように — レビュー D-H1)。
- `DeliveryStatus` は 12 個(PENDING · INFO_RECEIVED · PICKED_UP · IN_TRANSIT · CUSTOMS_HOLD · CUSTOMS_CLEARED · OUT_FOR_DELIVERY · ATTEMPT_FAILED · DELIVERED · EXCEPTION · RETURNED · CANCELLED) — 綴りが `CANCELLED` で、注文の `CANCELED` と違う。遷移は [04 §5](04-sequence-and-state.md)。
- `DeliveryEvent.dedupKey` で配送業者の照会結果の同じスキャンを一度だけ記録する。アウトボックス(`delivery.outbox_event`)はエンティティなしで `DeliveryOutbox`(JdbcTemplate) · `DeliveryOutboxRelay`。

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

- 個人宛ての通知(`Notification`)と全体のお知らせ(`BroadcastNotification` + 人ごとの既読 `BroadcastRead`)を分けた — お知らせ一つをユーザー数だけコピーしない。
- メール · SMS は行がリトライの状態を持つ(`MailStatus` · `SmsStatus` PENDING → SENT | RETRYABLE → FAILED、`RetryBackoff`)。`PhoneVerification.purpose` で番号登録のコードとログインの二段階認証コードを分ける(V12)。
- `sourceEventId` が Kafka の再配信に対する冪等キーだ。受信するトピックが最も多いサービスだ — `NotificationEventListener` の 10 トピック · `BroadcastEventListener` · `RestockEventListener` · `OutgoingMailListener`。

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
    ChatMessage ..> ChatRoom : roomId(値)
```

- `ChatMember.id` は user-service の userId をそのまま使う(生成しない — `user-created` · `user-updated` · `user-deleted` を受けて合わせる、退会は `anonymize()`)。
- メッセージ本文は MongoDB(`chat` コレクション)、ルーム · 参加 · 相談スレッドは PostgreSQL。相談の状態 `SupportThreadStatus` WAITING → ACTIVE → CLOSED([04 §7](04-sequence-and-state.md))。
- 購読者に送るのは `StompFanout` 一か所(Redis pub/sub ですべてのポッドへ — B-107)。

## 10. saga-projection — 読み取りモデル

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

- JPA はない — Kafka Streams(`SagaTopology`)が `order` · `payment` トピックを合わせて `order-saga-state-store` を、`order-status` を集めて `order-timeline-store` を作り、`GET /api/saga/{orderId}` が `OrderSagaView` で答える。**真実ではない** — 真実は order の DB。
