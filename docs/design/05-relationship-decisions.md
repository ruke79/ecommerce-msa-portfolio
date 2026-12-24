# 設計 05. DB リレーションの決定 — 関係ごとになぜその形なのか

> 作成日: 2026-12-24 · 状態: ✅ · 根拠: 各サービスの `@Entity` · Flyway マイグレーション(cart V5 · order V25 · V29 · catalog V4 · pay V2) · `stock_reservation.proto` · ガード `EntityMappingGuardTest` · `EntityLombokGuardTest` — コードから読み取った
>
> 関連: [02 クラス図](02-class-diagrams.md)(エンティティ · 関連) · [69 ERD](../69-erd.md)(テーブル · 列 · 関係図) · [59 決済前の在庫引当](../59-stock-reservation.md) · [65 サイズ単位の SKU](../65-size-level-sku.md)

## 0. 読み方

D-02 はエンティティが**どう**つながっているか、docs/69 はテーブルが**どう**できているかを描く。この文書はその間を埋める。関係ひとつひとつを**なぜ**その形に決めたのか、別の形をなぜ選ばなかったのかを書く。新しいテーブルや関連を作るときは §1 の順に問い、§2 〜 §6 で同じケースを探す。

## 1. 関係を決める順序

```mermaid
flowchart TD
    Q1{2 つのエンティティは同じサービスの DB にあるか?}
    Q1 -- いいえ --> X[FK · JPA 関連なしで id の値だけ持つ<br/>整合性はアウトボックス → Kafka → 受信側の遷移で §2]
    Q1 -- はい --> Q2{相手はいくつか?}
    Q2 -- 1 つ --> Q3{その 1 つを他の行も指せるか?}
    Q3 -- はい --> M1[N:1 — @ManyToOne<br/>例: ProductSku → ProductColor §3]
    Q3 -- いいえ --> O1[1:1 — FK + UNIQUE<br/>例: Order → OrderAddress §3]
    Q2 -- 複数 --> Q4{両側とも複数か?}
    Q4 -- いいえ --> N1[1:N — 子が FK を持つ<br/>例: Order → OrderProduct]
    Q4 -- はい --> NM[N:M — 連結エンティティ<br/>例: ProductSubcategory §3]
    X --> Q5
    M1 --> Q5
    O1 --> Q5
    N1 --> Q5
    NM --> Q5
    Q5{指す先の値が後で変わってもこの行はそのままであるべきか?}
    Q5 -- はい --> S[値をコピーしてスナップショット列に §4]
    Q5 -- いいえ --> R[id だけ持つ]
    S --> Q6{同時に書き換える書き込みがあるか?}
    R --> Q6
    Q6 --> L[ロック · 一意性 · 冪等 §5]
```

## 2. 境界 — サービスをまたぐ参照

| 観点 | 決定 | 根拠 · 例 |
| --- | --- | --- |
| DB を分けるか | サービスごとにスキーマ 1 つ — `users` · `product` · `cart` · `orders` · `pay` · `coupon` · `delivery` | あるサービスが他サービスのテーブルを直接読み書きしない |
| またぐ参照 | FK · JPA 関連なしで **id の値だけ** | `Order.customerId` · `Payment.orderId` · `Coupon.usedOrderId` · `Delivery.orderId` · `ShipmentItem.orderProductId` · `Review.productId` · `Cart.userId` · `StockReservation.orderId` |
| またぐ参照の整合性 | DB ではなくメッセージで合わせる | アウトボックス → Kafka → 受信側の状態遷移(docs/16)。相手の行がないこともあると考えて読む |
| 読み取りモデル | 真実ではない | saga-projection は注文状態を集めて見せるだけで、真実は order の DB(docs/76) |
| またぐ参照にもかける制約 | 値に UNIQUE はかける | `cart.user_id` UNIQUE `uq_cart_user`(cart V5 — ユーザーごとにカート 1 つ) · `delivery.order_id` UNIQUE(注文ごとに配送 1 つ) |

同じサービスの中でも、集約ルートが違えば JPA 関連を置かない所がある。`CouponTarget` は `couponId` の値だけを持つ(D-02 §4)。

## 3. 個数 — 1:1 · 1:N · N:M

| 関係 | 形 | なぜその形か · 選ばなかったもの |
| --- | --- | --- |
| Order → OrderAddress | 1:1、FK は `orders.order_address_id`、UNIQUE `uq_orders_order_address` | 住所は注文ごとに新しく作るコピーだ。以前は住所側が `order_id` を持っていたが、V25 で注文が住所を指す形に変え、V29(contract)で古い列を消した — expand → contract の 2 リリース |
| Order → OrderProduct · OrderRefund | 1:N、子が `order_id` FK | 返金は 1 つの注文に何度も起こりうる(部分返金)。行ごとに `refundedQty` · `returnedQty` · `restockedQty` · `discardedQty` · `shortQty` の数を持つ |
| Product → ProductSku → ProductSize | 1:N:N | 商品 1 つに色ごとの SKU、SKU 1 つにサイズごとの在庫 · 価格 |
| ProductSku → ProductColor | **N:1**(`@ManyToOne`) | `@OneToOne` に変えない。JPA の規約上 `@OneToOne` の所有側 FK には UNIQUE が付くが、データでは 1 つの色を複数の SKU が指す(catalog V4、docs/19 §5.1)。UNIQUE がないので `color_id` のインデックスは別に明示する |
| Product ↔ Subcategory | N:M、**連結エンティティ** `ProductSubcategory` | `@ManyToMany` の隠れた連結テーブルの代わりに行を直接持つ — 自分の `@Version` を置け、列を増やせ、DDL は Flyway が決める |
| Coupon → CouponTarget | 1:N、別エンティティ(`couponId` の値) | `@ElementCollection` は Hibernate が期待する DDL にスキーマが縛られる。`ddl-auto: validate` + Flyway 構成なので 1 文字ずれても起動しない。対象の値は文字列なので、ブランド · タグのような新しい対象でもスキーマを変えなくてよい |
| Delivery → Shipment → ShipmentItem · DeliveryEvent | 1:N:N | 1 つの注文が複数の送り状に分かれうる(`sequenceNo`)。送り状の追跡履歴は `DeliveryEvent` に積む |
| User → ShippingAddress · Review | 1:N | 住所録 · レビューはユーザーサービスの中なので FK を使う。レビューが指す商品は catalog なので `productId` の値だけ |

## 4. コピーするか — スナップショット列

| 何を | どこにコピーするか | なぜ |
| --- | --- | --- |
| 商品名 · 画像 · サイズ · SKU コード · 価格 | `OrderProduct`(と `productId` · `colorId`) | 商品が後で変わっても、過去の注文は買ったときのまま残るべきだ。SKU コードは注文時点の `product_size.sku_code`(docs/65) |
| 配送先 | `OrderAddress`(住所録 `ShippingAddress` とは別テーブル) | 住所録を直しても消しても、出した注文の配送先は変わらない。代わりに本文の値を使うので `OrderAddressDto` の検証(+ `@Valid`)を通す — 長さ 255 |
| 商品名 · 画像 · 価格 | `CartProduct` | カート画面を catalog を呼ばずに描く。決済前の金額はサーバーがもう一度決める |
| 受取人 · 住所 | `Delivery` | 配送サービスが注文 DB なしで送り状を出す。変更履歴は `AddressChange` |

コピー**しない**ものも決めてある。

- **金額の真実はサーバーにある。** 本文の金額 · SKU は信じない。金額は `BigDecimal` で、通貨の列が別にある。
- **在庫のキーは(商品、色、サイズ名)だ。** SKU コードは記録であってキーではない(`stock_reservation.proto`)。`StockReservation` もこの 3 つと `orderId` を持つ。

## 5. 同時に書き換えるとき — ロック · 一意性 · 冪等

| 状況 | 方法 | 例 |
| --- | --- | --- |
| 同じ在庫を複数の注文が押さえる | 悲観ロック `FOR UPDATE` + ロック順序の固定 + `lock_timeout` | `StockReservationService` — 行を決まった順にロックしてデッドロックを防ぐ |
| 同じ行をときどき同時に書き換える | 楽観ロック `@Version`、衝突したら再試行 | `BaseEntity`(cart · order · catalog) · `ProductSubcategory` · `Delivery` · `Shipment` |
| 同じリクエスト · メッセージが 2 回来る | 一意性で冪等に | `orders.trackingId` UNIQUE · `payment(order_id, tracking_id)` UNIQUE · `delivery.order_id` UNIQUE · `shipment(carrier_code, tracking_number)` UNIQUE · `processed_event.event_id` PK(受信メッセージの台帳) |
| 複数 Pod のスケジューラーが同じ行を取る | `SKIP LOCKED` · advisory lock · リース行 | アウトボックスのリレー · 配送追跡ポーラー |

## 6. マッピング規則 — ガードが守るもの

- to-one 関連はすべて `LAZY`、`@Lob` 禁止 — `EntityMappingGuardTest`。
- エンティティに `@Data` 禁止、`@Builder.Default` があるエンティティのコンストラクタは `this()` — `EntityLombokGuardTest`。`@Data` の `toString` · `equals` · `hashCode` は関連をたどって遅延ロードを起こす。
- PK は TSID(`@Tsid`) — 時間順に並ぶ 64 ビットの値。ブラウザへは文字列で送る(JavaScript の整数精度 2^53)。
- 状態の値は `@Enumerated(EnumType.STRING)`。順序番号で保存すると、enum の順序を変えたときにデータが壊れる。
- スキーマは Flyway が持つ(`ddl-auto: validate`)。適用済みのマイグレーションファイルは直さない。列の削除 · 名前変更は expand → contract の 2 リリースに分ける(例: order V25 → V29)。
