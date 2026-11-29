# 設計 04. シーケンス図 · 状態図

**日本語** | [한국어](04-sequence-and-state.ko.md)

> 作成日: 2026-11-29 · 状態: ✅ · 根拠: `OrderService` · `OrderDataService` · `OrderSaga` · `OrderStatusChanger` · `OrderDeliveryStatusService` · pay `PaymentService` · catalog `StockReservation` · delivery `DeliveryStatus` · `Delivery.overallStatus` · coupon `CouponService` · chat `SupportThread` · gateway `JwtAuthorizationGatewayFilterFactory` — コードから読み取った
>
> 関連: [01 ユースケース](01-use-cases.md) · [02 クラス図](02-class-diagrams.md) · [03 業務プロセス](03-business-processes.md) · [76 注文状態の読み取りモデル](../76-order-status-read-model.md) · [59 決済前の在庫引当](../59-stock-reservation.md)

## 0. 読み方

- シーケンスの実線矢印 `->>` は同期呼び出し(HTTPS · gRPC)、点線 `-->>` は応答、`-)` は **Kafka の非同期メッセージ**(ラベルはトピック)である。
- `Note` の `[tx]` は DB トランザクション一回、`[アウトボックス]` はそのトランザクションで一緒に書くアウトボックス行である — リレーがコミット後(または 10 秒周期)に Kafka へ送る。

## 1. シーケンス — 注文作成

```mermaid
sequenceDiagram
    autonumber
    actor C as 会員(画面)
    participant G as gateway
    participant O as order
    participant CR as cart
    participant CP as coupon
    participant K as catalog
    C->>G: POST /order-service/api/order/create<br/>Idempotency-Key
    G->>G: JWT 確認 · auth:cutoff 確認<br/>User-Id · User-Demo ヘッダーを書く
    G->>O: POST /api/order/create
    O->>O: 同じキーの注文があるか(create_key)
    alt 既にある
        O-->>C: 最初に作った注文
    end
    O->>CR: GET /api/cart/checkout (Feign · サーキットブレーカー)
    CR-->>O: 選んだ行 · 現在価格
    O->>CP: POST /api/coupon/internal/quote(カート本文)
    CP-->>O: 割引見積
    Note over O: [tx] Order NOT_PROCESSED + 行 + 配送先<br/>[アウトボックス] order-status(created)
    O->>K: gRPC Release(この会員の前の注文の引当)
    O->>K: gRPC Reserve(orderId, 30分, 行)
    alt HELD
        K-->>O: held · expiresAt
        O->>O: stockHoldUntil を記録
    else SHORT · REJECTED
        K-->>O: 不足リスト
        O->>O: 注文削除(discardUnplaced)
        O-->>C: 400
    else UNAVAILABLE(届かない)
        O->>O: 引当なしで進める(fail-open · アラート)
    end
    O-->>C: orderId
```

## 2. シーケンス — 決済とサガ(カード決済)

```mermaid
sequenceDiagram
    autonumber
    actor C as 会員
    participant O as order
    participant CP as coupon
    participant K as catalog
    participant S as 決済代行会社(Stripe)
    participant P as pay
    participant CR as cart
    participant D as delivery
    participant N as notification
    C->>O: POST /payment/stock-hold/{trackingId}<br/>Payment-Attempt
    O->>O: 決済画面を一つにロック(10分)
    O->>K: Reserve(30分延長)
    O->>CP: POST /internal/payment-claim
    CP-->>O: CLAIMED
    C->>O: POST /payment/stripe/session
    O->>S: Checkout セッション作成
    O-->>C: 決済画面の URL
    C->>S: 決済
    S-->>C: /order/{id}?stripe=success
    C->>O: POST /payment/stripe/confirm
    O->>S: 承認照会(金額 · 通貨 · 参照)
    Note over O: [tx] 行ロック · providerPaymentId<br/>[アウトボックス] payment-request COMPLETED
    S--)O: (Webhook checkout.session.completed — 同じ決済ならそのまま)
    O-)P: order
    O-)N: order (注文受付の通知)
    Note over P: [tx] Payment COMPLETED<br/>[アウトボックス] payment
    P-)O: payment COMPLETED
    P-)CP: payment
    P-)D: payment
    P-)N: payment
    Note over O: [tx] OrderSaga.process → PAID<br/>[アウトボックス] order-status · product-update · cart-empty
    Note over CP: [tx] クーポン USED · usedOrderId<br/>処理済み台帳 payment-{paymentId}
    Note over D: [tx] Delivery + 箱 #1 PENDING<br/>[アウトボックス] delivery-status
    O-)K: product-update
    Note over K: [tx] 引き落とし · 引当 COMMITTED · 処理済み台帳
    O-)CR: cart-empty
    Note over CR: [tx] 注文した行だけ削除 · 処理済み台帳
    D-)O: delivery-status PENDING
    Note over O: PAID → PROCESSING
```

- 決済応答 `payment` は四つのサービスが**それぞれ別のコンシューマーグループ**で受け取る — 一つが失敗しても(リトライ → DLT)残りの三つは進む。
- 同じイベントが二回来ても、各サービスの処理済み台帳(`processed_event`)が弾く。処理済み台帳は 30 日後に消す(`ProcessedEventPurger`)。

## 3. 状態 — 注文(`OrderStatus`)

```mermaid
stateDiagram-v2
    [*] --> NOT_PROCESSED: 注文作成
    NOT_PROCESSED --> PAID: 決済応答 COMPLETED(サガ)
    NOT_PROCESSED --> UNPAID: 銀行振込開始 · バーチャル口座発行
    UNPAID --> PAID: 入金確認(管理者 · Webhook) → 決済応答
    NOT_PROCESSED --> CANCELED: PayPal 画面を閉じる · 決済応答 CANCELED
    UNPAID --> CANCELED: キャンセル · 入金期限切れ
    PAID --> PROCESSING: 配送 PENDING
    PAID --> DISPATCHED: 配送出発系
    PROCESSING --> DISPATCHED: 配送出発系
    PAID --> DELIVERED: 配達完了
    PROCESSING --> DELIVERED: 配達完了
    DISPATCHED --> DELIVERED: 配達完了
    PROCESSING --> PAID: 配送キャンセル
    DISPATCHED --> PAID: 配送キャンセル
    DELIVERED --> COMPLETED: 購入確定(会員 · 7日後に自動)
    PAID --> REFUNDED: 全額返金
    PROCESSING --> REFUNDED: 全額返金
    DISPATCHED --> REFUNDED: 全額返金(管理者)
    DELIVERED --> REFUNDED: 全額返金(管理者)
    COMPLETED --> REFUNDED: 全額返金(管理者)
    CANCELED --> [*]
    REFUNDED --> [*]
    COMPLETED --> [*]
```

| 遷移 | `source` | 根拠 |
|---|---|---|
| → NOT_PROCESSED | `created` | `OrderDataService.createOrder` → `OrderStatusChanger.created` |
| NOT_PROCESSED · UNPAID → PAID | `payment-saga` | `OrderSaga.process`(`markPaid` — 決済時刻も) |
| NOT_PROCESSED → UNPAID | `bank-transfer` · `virtual-account` | `startBankTransfer` · `registerVirtualAccount` |
| → CANCELED | `customer` · `admin` · `payment-saga` · `deposit-expired` | `cancelPaypalPayment` · `OrderSaga.rollback` · `cancelUnpaid` · `expireUnpaid` |
| PAID → PROCESSING → DISPATCHED → DELIVERED | `delivery` | `OrderDeliveryStatusService.apply` — **前進のみ**(PAID 0 < PROCESSING 1 < DISPATCHED 2 < DELIVERED 3)、処理済み台帳 `delivery-status:<配送>:<状態>` |
| PROCESSING · DISPATCHED → PAID | `delivery-cancelled` | `revertToPaidOnCancel` — 改めて返金できるように |
| DELIVERED → COMPLETED | `customer` · `auto-confirm` | `OrderPurchaseConfirmationService` — `order-completed` を発行 |
| → REFUNDED | `customer` · `admin` · `provider` | `OrderDataService.refundOrder` · `recordExternalRefund` — **全額のときだけ**、一部返金は状態そのまま |

- すべての遷移は `OrderStatusChanger` 一つを通り、同じトランザクションで `order-status` アウトボックス行を書く(同じ状態への「遷移」は行を書かない — ガード B-78)。
- 会員が自分で返金できるのは `PAID` · `PROCESSING` だけだ(`SELF_SERVICE_REFUNDABLE`)。決済済みの状態のまとまりは `PAID_STATUSES` = PAID · PROCESSING · DISPATCHED · DELIVERED · COMPLETED。

## 4. 状態 — 在庫引当(`StockReservation.Status`)

```mermaid
stateDiagram-v2
    [*] --> HELD: Reserve(注文作成 · 決済開始 · 銀行振込開始)
    HELD --> HELD: rehold — 期限延長
    HELD --> COMMITTED: 決済確定の引き落とし(product-update)
    HELD --> RELEASED: Release(キャンセル · 前の注文の置き換え)
    HELD --> RELEASED: 期限切れ(60秒ごと)
    COMMITTED --> [*]
    RELEASED --> [*]
```

- `HELD` は数量を減らさない — 買える数 = `quantity` − 生きている HELD。実際の引き落とし(在庫減算)は `COMMITTED` と同じトランザクションで行う。

## 5. 状態 — 配送の箱(`DeliveryStatus`)と注文全体の状態

```mermaid
stateDiagram-v2
    [*] --> PENDING: 決済完了で配送作成
    PENDING --> INFO_RECEIVED: 送り状登録
    INFO_RECEIVED --> PICKED_UP
    PICKED_UP --> IN_TRANSIT
    IN_TRANSIT --> CUSTOMS_HOLD: 海外
    CUSTOMS_HOLD --> CUSTOMS_CLEARED
    CUSTOMS_CLEARED --> IN_TRANSIT
    IN_TRANSIT --> OUT_FOR_DELIVERY
    OUT_FOR_DELIVERY --> ATTEMPT_FAILED: 不在
    ATTEMPT_FAILED --> OUT_FOR_DELIVERY: 再配達
    OUT_FOR_DELIVERY --> DELIVERED
    IN_TRANSIT --> EXCEPTION: いつでも
    EXCEPTION --> IN_TRANSIT: 正常スキャン
    EXCEPTION --> DELIVERED
    EXCEPTION --> RETURNED
    PENDING --> CANCELLED: 発送前キャンセル
    INFO_RECEIVED --> CANCELLED: 発送前キャンセル
    DELIVERED --> [*]
    RETURNED --> [*]
    CANCELLED --> [*]
```

- ルール(`isProgressFrom`): 終端状態(DELIVERED · RETURNED · CANCELLED)と同じ状態は変えない、EXCEPTION · RETURNED へはいつでも、EXCEPTION からは IN_TRANSIT 以降へ、ATTEMPT_FAILED → OUT_FOR_DELIVERY(再配達)、それ以外は順序上の前進のみ。キャンセルは発送前(PENDING · INFO_RECEIVED)だけ。
- 照会周期は状態ごとに異なる(INFO_RECEIVED 6 時間 · IN_TRANSIT 3 時間 · OUT_FOR_DELIVERY 30 分 · EXCEPTION 12 時間) — `TrackingPoller` が 60 秒ごとに時期が来た箱をリース(10 分)で確保し、配送業者の呼び出しはトランザクションの外で行う。
- **注文全体の状態**(`Delivery.overallStatus()`): 箱なし → PENDING、すべて CANCELLED → CANCELLED、EXCEPTION 段階の箱があればその状態、そうでなければキャンセルされていない箱のうち**最も遅れているもの**。`delivery-status` はこの値が変わったときだけ出る。

| 箱の状態 | 段階(stage) | 注文状態 |
|---|---|---|
| PENDING | ORDERED | PROCESSING |
| INFO_RECEIVED · PICKED_UP · IN_TRANSIT · CUSTOMS_* · OUT_FOR_DELIVERY · ATTEMPT_FAILED · EXCEPTION | SHIPPED · IN_TRANSIT · CUSTOMS · EXCEPTION | DISPATCHED |
| DELIVERED | DELIVERED | DELIVERED |
| CANCELLED | CANCELLED | PAID に戻す |
| RETURNED | EXCEPTION | (無視) |

## 6. 状態 — クーポン

```mermaid
stateDiagram-v2
    state "NOT_USED" as NOT_USED {
        state "空き" as Free
        state "決済中(paymentOrderId · paymentUntil)" as Claimed
        [*] --> Free
        Free --> Claimed: payment-claim(この注文)
        Claimed --> Free: 期限切れ · 復元(coupon-rollback)
        Claimed --> Claimed: 同じ注文が再度 claim
    }
    [*] --> NOT_USED: 発行(管理者 · キャンペーン · 会員登録)
    NOT_USED --> USED: 決済応答 COMPLETED(usedOrderId)
    USED --> NOT_USED: 復元 — その注文のキャンセル · 全額返金
```

- 保存される状態は `NOT_USED` · `USED` の二つだけだ。「決済中」は `paymentOrderId` · `paymentUntil` カラム、期限切れは `endDate` で計算する(`isUsableAt`) — EXPIRED 状態はない。
- 決済中のクーポンでの別注文の見積 · 決済開始は拒否する(`IN_PAYMENT_ELSEWHERE`)。一つのクーポンで二つの注文が決済されたら `USED_BY_ANOTHER_ORDER` + アラート `CouponDoubleUse`。

## 7. 状態 — 1:1 相談スレッド(`SupportThreadStatus`)

```mermaid
stateDiagram-v2
    [*] --> WAITING: 会員がテーマを選んで開く
    WAITING --> ACTIVE: オペレーターが claim
    ACTIVE --> WAITING: release(手放す)
    WAITING --> CLOSED: close
    ACTIVE --> CLOSED: close(会員 · オペレーター)
    CLOSED --> [*]: 会員の評価(任意)
```

## 8. 状態 — 決済記録 · アウトボックス行 · メール

```mermaid
stateDiagram-v2
    state "pay.Payment" as PAY {
        state "COMPLETED" as P_DONE
        state "CANCELED" as P_CANCEL
        [*] --> P_DONE: 決済リクエスト COMPLETED
        P_DONE --> P_CANCEL: 決済リクエスト CANCELED(全額返金)
    }
    state "アウトボックス行(OutboxStatus)" as OB {
        state "STARTED" as O_START
        state "COMPLETED" as O_DONE
        state "FAILED" as O_FAIL
        [*] --> O_START: 状態変更と同じトランザクション
        O_START --> O_DONE: ブローカー ack
        O_START --> O_START: 一時エラー — バッチを止めて次の周期
        O_START --> O_FAIL: 恒久エラー(大きすぎる · シリアライズ) — アラート
    }
    state "notification.MailMessage(MailStatus)" as ML {
        state "PENDING" as M_PEND
        state "SENT" as M_SENT
        state "RETRYABLE" as M_RETRY
        state "FAILED" as M_FAIL
        [*] --> M_PEND
        M_PEND --> M_SENT
        M_PEND --> M_RETRY: 一時的な失敗
        M_RETRY --> M_SENT
        M_RETRY --> M_FAIL: 試行上限
    }
```

- pay は `FAILED` を作らない(共通の列挙型にはある)。アウトボックスの FAILED 行は復旧クエリで `STARTED` に戻して送り直す([docs/76 §3-2](../76-order-status-read-model.md))。

## 9. シーケンス — パスワード再設定とセッション解除

```mermaid
sequenceDiagram
    autonumber
    actor A as 別の端末(ログイン中)
    actor B as ユーザー(再設定)
    participant G as gateway
    participant U as user
    participant R as Redis
    participant N as notification
    B->>U: POST /public/forgot-password
    Note over U: [tx][アウトボックス] password-reset-mail
    U-)N: outgoing-mail(送るときにトークン生成)
    N-->>B: メール(再設定リンク)
    B->>U: POST /public/reset-password(token)
    Note over U: [tx] トークン確認 · 新しいパスワード · markUsed
    U->>R: auth:cutoff:{uid} = 現在時刻<br/>リフレッシュファミリーをすべて解除<br/>PUBLISH auth:session-revoked
    U-)N: security-alert
    A->>G: API(古いアクセストークン)
    G->>R: GET auth:cutoff:{uid} (上限 300ms)
    G-->>A: 401(iat が cutoff より前)
    A->>U: GET /api/token/refresh
    U-->>A: 401 · クッキー削除 → ログイン画面
```
