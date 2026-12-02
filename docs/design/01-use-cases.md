# 設計 01. ユースケース

**日本語** | [한국어](01-use-cases.ko.md)

> 作成日: 2026-11-29 · 状態: ✅ · 根拠: 各サービスのコントローラー · ゲートウェイのルート(`gateway-server/src/main/resources/application-local.yml`) · フロントのルート(`frontend/src/App.jsx`) · `@Scheduled` ジョブ — コードから読み取った
>
> 関連: [02 クラス図](02-class-diagrams.md) · [03 業務プロセス](03-business-processes.md) · [04 シーケンス · 状態](04-sequence-and-state.md)

## 0. 範囲と読み方

- システム境界は**ショッピングモール全体**(ゲートウェイの背後にある 12 のマイクロサービス + 画面)だ。サービス間の内部呼び出し(`/internal/` · gRPC · Kafka)はユースケースではなく、そのユースケースを構成する段階とみなす — [03](03-business-processes.md) · [04](04-sequence-and-state.md) にある。
- パスはゲートウェイ基準で `/<サービス>/api/…` だ(下の表はサービス名を先頭に書く)。
- 今の本番で止まっているものも表に残し、**備考**に書いた — コードはあるが無効になっているもの(デモアカウント · ES 検索 · SMS 送信 · ポートワン決済画面)だ。

## 1. アクター

| アクター | 種類 | 何で区別するか |
|---|---|---|
| ゲスト(未ログイン) | 主アクター · 人 | トークンなし — ゲートウェイのルートが JWT を要求しないパスのみ |
| 会員 | 主アクター · 人 | アクセストークン(`ROLE_USER`) — ゲートウェイが `User-Id` ヘッダーを書く(身元はそのヘッダーからのみ) |
| デモ会員 | 会員の特化 | トークン `demo=true` — ゲートウェイの `DemoAccessPolicy` がアカウント · セキュリティの書き込みを 403、注文 · チャットに上限([docs/100](../100-demo-accounts.md)) |
| オペレーター | 主アクター · 人 | `ROLE_SUPPORT`(または管理者) — 相談デスク |
| 管理者 | 主アクター · 人 | `ROLE_ADMIN` — サービスごとに検査(user `@PreAuthorize`、catalog `AdminWriteInterceptor`、notification `AdminOnlyInterceptor`、order · coupon · delivery `InternalCallGuard.isAdmin`) |
| 決済代行会社(Stripe · PayPal · ポートワン/KG イニシス) | 副アクター · 外部システム | 決済画面 · 承認 API · Webhook(署名検証、JWT なし) |
| 配送業者(韓国郵便 · シミュレーター) | 副アクター · 外部システム | `CarrierAdapter` — delivery が照会する |
| メール · SMS 送信 | 副アクター · 外部システム | SMTP · HTTP SMS(本番の SMS は `logging` — 実際には送られない) |
| ソーシャルログインのプロバイダー | 副アクター · 外部システム | Google · GitHub · Facebook · Kakao · LINE(資格情報があるものだけ画面に出る) |
| 時間(スケジューラー) | 主アクター · システム | `@Scheduled` ジョブ — §3-7 |

```mermaid
flowchart LR
    guest(["👤 ゲスト"])
    member(["👤 会員"])
    demo(["👤 デモ会員"])
    agent(["👤 オペレーター"])
    admin(["👤 管理者"])
    timer(["⏰ 時間"])
    psp[["決済代行会社"]]
    carrier[["配送業者"]]
    mail[["メール · SMS"]]
    idp[["ソーシャルログイン"]]

    demo -.->|特化| member
    member -.->|特化| guest

    subgraph SYS["ecommerce-msa"]
        direction TB
        subgraph BUY["ショッピング"]
            UC1(("商品の閲覧 · 検索"))
            UC2(("カートの管理"))
            UC3(("注文 · 決済"))
            UC4(("注文照会 · 購入確定"))
            UC5(("返品 · 返金の依頼"))
            UC6(("配送照会 · 住所変更"))
        end
        subgraph ACC["アカウント"]
            UC7(("登録 · メール認証"))
            UC8(("ログイン · 二段階認証"))
            UC9(("パスワード再設定"))
            UC10(("セキュリティ設定 · 端末 · パスキー"))
            UC11(("退会"))
        end
        subgraph ENG["参加"]
            UC12(("レビュー · お気に入り"))
            UC13(("クーポンの受け取り · 使用"))
            UC14(("通知 · 再入荷通知"))
            UC15(("チャット · 1:1 相談"))
        end
        subgraph OPS["運営"]
            UC16(("商品 · 在庫 · カテゴリの管理"))
            UC17(("コンテンツ · 特集 · お知らせ"))
            UC18(("注文 · 返金 · 入金の処理"))
            UC19(("配送 · 送り状の管理"))
            UC20(("会員 · クーポンの管理"))
            UC21(("相談デスク"))
        end
        UC22(("定期ジョブ"))
    end

    guest --> UC1
    guest --> UC7
    guest --> UC8
    guest --> UC9
    member --> UC2
    member --> UC3
    member --> UC4
    member --> UC5
    member --> UC6
    member --> UC10
    member --> UC11
    member --> UC12
    member --> UC13
    member --> UC14
    member --> UC15
    agent --> UC21
    admin --> UC16
    admin --> UC17
    admin --> UC18
    admin --> UC19
    admin --> UC20
    admin --> UC21
    timer --> UC22
    UC3 --- psp
    UC5 --- psp
    UC18 --- psp
    UC6 --- carrier
    UC22 --- carrier
    UC7 --- mail
    UC8 --- mail
    UC9 --- mail
    UC14 --- mail
    UC8 --- idp
```

> Mermaid には UML のユースケース図がないので flowchart で描いた — 丸いノードがユースケース、外側の四角がシステム境界、点線の矢印がアクターの特化(デモ会員 ⊂ 会員 ⊂ ゲスト — 下位のアクターは上位のアクターのユースケースをすべて行う)だ。

## 2. ユースケース一覧

| ID | ユースケース | 主アクター | 主なパス | 備考 |
|---|---|---|---|---|
| UC1 | 商品の閲覧 · 検索 | ゲスト | catalog `GET /api/content/home` · `/api/product/{slug}` · `/api/search` · `/api/category/categories`、autocomplete `GET /api/suggest` | 本番の検索は DB(ES なし)、公開 GET はエッジキャッシュ 30 秒([docs/91 §2-9](../91-slo-and-capacity.md)) |
| UC2 | カートの管理 | 会員 | cart `GET /api/cart/loadcart` · `PUT/PATCH/DELETE /api/cart/items` · `POST /api/cart/savecart` | 数量 1 〜 1000、リクエストは 100 行まで |
| UC3 | 注文 · 決済 | 会員 | order `POST /api/order/create`(`Idempotency-Key`) → `payment/{stripe,paypal,portone,bank-transfer}/…` | ポートワンはチェックアウトで非表示(`HIDDEN_METHODS`)、デモは決済前の注文 3 件まで |
| UC4 | 注文照会 · 購入確定 | 会員 | order `GET /api/order/orders` · `/{orderId}` · `POST /{orderId}/confirm`、saga-projection `GET /api/saga/{orderId}` | 進行タイムラインは読み取りモデル |
| UC5 | 返品 · 返金の依頼 | 会員 | order `POST /api/order/refund` | 管理者は同じパスで全額返金 |
| UC6 | 配送照会 · 住所変更 · キャンセル | 会員 | delivery `GET /api/deliveries/order/{orderId}` · `PATCH …/address` · `POST …/cancel` | 発送前のみ |
| UC7 | 登録 · メール認証 | ゲスト | user `POST /api/auth/public/register` · `GET /registrationConfirm` · `POST /public/resend-verification` | メールはアウトボックス → リレー |
| UC8 | ログイン · 二段階認証 | ゲスト | user `POST /api/auth/public/signin` · `verify-2fa` · `2fa/sms` · `passkey/login` · `/oauth2/**` · `verify-login-check`、`GET /api/token/refresh` | SMS コードは本番では届かない |
| UC9 | パスワード再設定 | ゲスト | user `POST /api/auth/public/forgot-password` · `reset-password` | 他の端末のログインをすべて切る |
| UC10 | セキュリティ設定 | 会員 | user `enable-2fa` · `2fa/recovery-codes` · `sms-2fa/*` · `/api/user/passkeys` · `profile/devices` · `sessions/revoke-all` · `update-password` | デモは 403 |
| UC11 | 退会 | 会員 | user `POST/DELETE /api/user/withdrawal` | 猶予の後 `WithdrawalProcessor` が削除する |
| UC12 | レビュー · お気に入り | 会員 | user `POST /api/review/add/{productId}`(購入した商品のみ) · `like` · `PUT /api/user/wishlist` | レビューの書き込みはデモ 403 |
| UC13 | クーポンの受け取り · 使用 | 会員 | coupon `GET /api/coupon/coupons` · `POST /applycoupon` · `/events/{slug}/claim` | 決済中はその注文がクーポンを押さえる |
| UC14 | 通知 · 再入荷通知 · 通知設定 | 会員 | notification `GET/PATCH /api/notifications…` · `restock-subscriptions` · `preferences` · `phone/verification`、user `GET /api/sse` | |
| UC15 | チャット · 1:1 相談 | 会員 | chat `/api/chat/room(s)` · STOMP `/chat/**` · `/api/chat/support/threads/mine` · `…/rating` | デモは 10 分 20 件 |
| UC16 | 商品 · 在庫 · カテゴリの管理 | 管理者 | catalog `POST/PUT/PATCH/DELETE /api/product…` · `/api/category/*` · `/api/content/admin/stock` · `product-import` | 画面 `/admin/product` · `/admin/stock` · `/admin/import` |
| UC17 | コンテンツ · 特集 · お知らせ · 全体通知 | 管理者 | catalog `/api/content/admin/{home-sections,banners,notices,events}` · `search-log/*`、notification `/api/notifications/admin/broadcasts` | 検索ログの画面はない(API のみ) |
| UC18 | 注文 · 返金 · 入金の処理 | 管理者 | order `GET /api/order/admin/orders` · `POST admin/return-received` · `admin/deposit-confirmed` · `refund` | |
| UC19 | 配送 · 送り状の管理 | 管理者 | delivery `GET /api/deliveries/admin` · `POST admin/order/{orderId}` · `POST order/{orderId}/tracking` | |
| UC20 | 会員 · クーポンの管理 | 管理者 | user `/api/admin/*`(ロール · ロック · 有効期限 · パスワード)、coupon `POST /add` · `DELETE /delete` | クーポン修正 `PUT /update` は 501(未実装)、会員 · クーポンの画面はない |
| UC21 | 相談デスク | オペレーター | chat `GET /api/chat/support/desk/threads` · `claim` · `note` · `release` | 他人のスレッドを手放せるのは管理者のみ |
| UC22 | 定期ジョブ | 時間 | §3-7 | |
| — | 決済結果の通知 | 決済代行会社 | order `POST /api/order/payment/{stripe,paypal,portone}/webhook` | UC3 · UC5 · UC18 の拡張 |

## 3. 主なユースケースの仕様

### 3-1. UC3 注文 · 決済(カード — Stripe)

| 項目 | 内容 |
|---|---|
| 主アクター | 会員 · 副: Stripe |
| 事前条件 | ログイン済み。カートに選んだ行がある(`savecart`)。配送先がある |
| 事後条件(成功) | 注文 `PAID`、在庫引当 `COMMITTED` と実際の引き落とし、クーポン `USED`(使った場合)、カートの該当行を削除、決済記録(pay)、配送作成、通知「決済完了」 |
| 事後条件(失敗) | 注文は決済前のまま残るかキャンセル、在庫引当は解放されるか期限切れ、クーポンは再び使える |
| 基本フロー | ① 会員がチェックアウトで注文を押す — 画面が試行ごとに `Idempotency-Key` を載せる ② order がカート · 価格を catalog の**今の値**で決め直し(本文の金額を信じない)、クーポンの見積もりを受けて注文を作る(`NOT_PROCESSED`) ③ order が在庫を引き当てる(gRPC、期限 `stockHoldUntil`) ④ 会員が決済を始める — クーポンをこの注文が押さえ(`payment-claim`)、タブごとの `Payment-Attempt` キーで決済画面を一つに制限 ⑤ Stripe Checkout セッションへ移動 · 決済 ⑥ 戻ると `stripe/confirm`(または Webhook)で決済を記録 ⑦ order のアウトボックス → pay が決済を記録 → 決済応答 → order のサガが `PAID` に変え、後続イベント(在庫の引き落とし · カートを空にする · クーポン使用 · 配送作成)をアウトボックスで送る |
| 代替フロー | 3a. 同じ `Idempotency-Key` の再リクエスト → 最初に作った注文を返す · 3b. 在庫引当サービスに届かない → 引当なしで進む(fail-open、アラート `OrderStockHoldUnavailable`)、リクエストが拒否(400)なら注文を拒否 · 4a. 別タブの決済画面が生きている → 400 · 4b. クーポンを別の注文が押さえている、または期間切れ → 決済開始を拒否 · 6a. 決済済みの注文への 2 回目の決済 → 拒否 + アラート `OrderDuplicatePayment` · 7a. 決済確定の引き落としで在庫不足 → ある分だけ送り残りを一部返金(欠品キャンセル、[docs/53](../53-restock-and-sold-out.md)) · 7b. 決済されたのに 10 分以上決済前のまま → アラート `OrderPaymentUnconfirmed` |
| 根拠 | `OrderController` · `OrderService` · `OrderSaga` · `OrderStatusChanger` · `StripeCheckoutGateway` · pay `PaymentService` |

他の決済手段は ⑤ 〜 ⑥ だけが違う — PayPal(画面の SDK でキャプチャ → `payment/paypal`)、ポートワン(リダイレクトで復帰 → `portone/confirm`)、銀行振込(`bank-transfer/start` → 入金案内 → 管理者の `deposit-confirmed` またはバーチャル口座の Webhook、期限を過ぎると `BankTransferService.expire` がキャンセル)。業務の流れは [03 §2](03-business-processes.md)。

### 3-2. UC5 返品 · 返金の依頼

| 項目 | 内容 |
|---|---|
| 主アクター | 会員(管理者は全額返金) · 副: 決済代行会社 |
| 事前条件 | 自分の注文である(他人の注文は 404)。返金可能額(`remainingRefundable()`)が残っている。銀行振込の注文は会員が返金できない |
| 事後条件 | 発送前(`PAID` · `PROCESSING`)なら会員が直接返金 — 在庫もすぐ戻す。発送後は管理者だけが返金し、`awaitingReturn` が立つ — 管理者が返品受領(`admin/return-received`)を確認すると再入庫(または廃棄 `discardedQty`)。全額なら注文 `REFUNDED` + pay `CANCELED` + クーポン復旧、一部なら金額 · 行の数量だけ(状態はそのまま) |
| 基本フロー | ① 会員が行 · 数量を選んで返金を依頼 ② order が行ごとの残り数量(`remainingToRefund`)と金額(`RefundPricing`)を計算 ③ 決済代行会社の返金 API(`RefundingGateway` — 冪等キー `refundKey`) ④ `OrderRefund` を記録、アウトボックスで在庫を戻し(`product-update`) · 通知(`order-refunded`) |
| 代替フロー | 1a. 発送後の会員の依頼 → 拒否(管理者へ) · 3a. 銀行振込の注文 → 自動返金しない — 管理者が処理 · 3b. 決済代行会社のコンソールで先に返金(PayPal Webhook) → `recordExternalRefund`、同じ返金 id はスキップ · 3c. 紛争開始の Webhook → アラート `PaymentDisputeOpened` |
| 根拠 | `OrderController.refund` · `RefundPricing` · `OrderSaga.compensateRefund` · `PaypalWebhookService` |

### 3-3. UC8 ログイン · 二段階認証

| 項目 | 内容 |
|---|---|
| 主アクター | ゲスト · 副: メール、SMS、ソーシャルログインのプロバイダー |
| 事前条件 | アカウントがあり `canSignIn()`(ロック · 期限切れ · 退会でない) |
| 事後条件 | アクセストークン(短い寿命) + リフレッシュ Cookie(ファミリー `rt:fam`)、初めて見る端末なら `KnownDevice` を記録 · セキュリティ通知 |
| 基本フロー | ① メール · パスワード(またはパスキー · ソーシャル) ② 二段階認証が有効なら(`requiresTwoFactor()`)待機トークンを渡し、TOTP · SMS · リカバリーコードのいずれかを受け取る ③ 初めて見る端末ならメールの確認コード(`verify-login-check`) ④ トークン発行 |
| 代替フロー | 1a. パスワードが違う → 失敗回数(Redis)、超えるとロック · 1b. 漏洩したパスワード(HIBP) → ログインはでき、変更を勧める · 4a. アクセストークンの期限切れ → `GET /api/token/refresh` でローテーション(再利用を検知したらファミリーを失効、[docs/68](../68-refresh-token-rotation.md)) · 4b. パスワード変更 · 再設定 · ロック · 退会の後 → ゲートウェイが `auth:cutoff:<uid>` より前のトークンを 401 |
| 根拠 | user `SecurityConfig` · `AuthController` · `RefreshTokenController` · `DeviceRecognitionService` · gateway `JwtAuthorizationGatewayFilterFactory` |

### 3-4. UC6 配送照会 · 住所変更

| 項目 | 内容 |
|---|---|
| 主アクター | 会員 · 副: 配送業者 |
| 事前条件 | 決済済みの自分の注文(決済完了イベントで `Delivery` が作られている) |
| 基本フロー | ① 注文画面が配送 · 箱 · 追跡イベントを読む ② 住所変更は `canChangeAddress()`(発送前の箱のみ)のとき `AddressChange` を残して変える |
| 代替フロー | 2a. 発送済み → 409 · キャンセルも発送前のみ |
| 根拠 | `DeliveryController` · `Delivery` · `TrackingPoller` |

### 3-5. UC15 1:1 相談 / UC21 相談デスク

| 項目 | 内容 |
|---|---|
| 主アクター | 会員 / オペレーター |
| 基本フロー | ① 会員がトピック(`SupportTopic`)を選んでスレッドを開く(`WAITING`) ② オペレーターがデスクの待ち行列から `claim`(`ACTIVE`、`agentId`) ③ STOMP で会話 — メッセージは Mongo、プレビュー · `awaitingReply` はスレッドに ④ どちらかが閉じる(`CLOSED`) ⑤ 会員が評価 |
| 代替フロー | 2a. オペレーターが手放す(`release`) → 再び `WAITING` · 3a. オペレーターの返信時に会員がオフライン → 通知(60 秒に 1 回) |
| 根拠 | `SupportApiController` · `SupportThread` · `SupportService` · `SupportReplyNotifier` |

### 3-6. UC16 商品の一括登録

| 項目 | 内容 |
|---|---|
| 主アクター | 管理者 |
| 基本フロー | ① CSV をアップロードする(`POST /api/content/admin/product-import`) ② Spring Batch がチャンク(10)ごとに商品 · SKU · サイズを保存、画像は S3 ③ 状態画面が進捗を読む |
| 代替フロー | 2a. 別のポッドが登録中 → ロック(`catalog:product-import:lock`)で拒否 · 2b. 未知の id · 壊れた行 → `skip-limit`(100)までスキップ · 2c. 画像アップロードの失敗 → 3 回リトライ、スキップしない |
| 根拠 | `ProductImportService` · `ImportFaultTolerance` · `ImportLock` |

### 3-7. UC22 定期ジョブ(時間アクター)

| サービス | ジョブ | 周期 | 内容 |
|---|---|---|---|
| order | `BankTransferService.expire` | 1 時間 | 入金期限を過ぎた銀行振込の注文をキャンセル |
| order | `OrderPurchaseConfirmationService.autoConfirmSweep` | 1 時間 | 配送完了の注文を自動で購入確定(`COMPLETED`) |
| order | `UnconfirmedPaymentWatch` | 5 分 | 決済の突き合わせ — 確認されていない決済のアラート |
| order · pay · user · delivery | アウトボックスのリレー | 数秒 | アウトボックスの行を Kafka へ |
| catalog | `StockReservationExpiry` | 60 秒 | 期限切れの在庫引当を `RELEASED` |
| catalog | `EventScheduler` | 周期 | 特集の開始 · 終了(`SCHEDULED` → `ACTIVE` → `ENDED`) |
| catalog | `FacetWarmer` | 1 時間 | 検索フィルターメニューの事前計算 |
| delivery | `TrackingPoller` | 60 秒 | 配送業者に照会 → 箱の状態を進める |
| user | `CustomerTierScheduler` | 毎日 19:10 UTC | 会員ランクの再計算 |
| user | `WithdrawalProcessor` · `UnverifiedAccountCleanup` | 1 時間 | 退会猶予の終了 · 未認証アカウントの削除 |
| user · cart | `DemoAccountReset` · `DemoCartReset` | 毎日 19:00 · 19:05 UTC | デモアカウントの初期化 |
| notification | `MailDispatcher` · `SmsDispatcher` | 5 秒 | 待機中のメール · SMS の送信、リトライ |
| 複数のサービス | `ProcessedEventCleanup` · `OutboxPartitionMaintainer` | 毎日 · 周期 | 冪等台帳の整理 · アウトボックスの月パーティションの作成 · 削除 |

## 4. 画面 ↔ ユースケース

| 画面(`App.jsx`) | ガード | ユースケース |
|---|---|---|
| `/` · `/browse` · `/product/:slug` · `/event` · `/notice` | 公開 | UC1 |
| `/signin` · `/register` · `/forgot` · `/reset-password` | 公開 | UC7 · UC8 · UC9 |
| `/cart` · `/checkout` · `/order/:id` | ログイン | UC2 · UC3 · UC4 · UC5 · UC6 |
| `/profile` · `/profile/{address,orders,payment,security}` | ログイン | UC4 · UC10 · UC11 |
| `/chat` · `/support` | ログイン | UC15 |
| `/support/desk` | オペレーター · 管理者 | UC21 |
| `/admin/{category,product,allproducts,stock,import}` | 管理者 | UC16 |
| `/admin/{banner,notice,broadcast,event,home}` | 管理者 | UC17 |
| `/admin/refund` · `/admin/delivery` | 管理者 | UC18 · UC19 |

会員 · クーポン · 検索ログの管理(UC20 · UC17 の一部)は API だけがあり、画面はない。
