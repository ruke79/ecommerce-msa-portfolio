# 設計 03. 業務プロセス

> 作成日: 2026-11-29 · 状態: ✅ · 根拠: order · pay · catalog · cart · coupon · delivery · user サービスのコード(サガ · アウトボックス · リスナー · `@Scheduled`) — コードから読み取った
>
> 関連: [01 ユースケース](01-use-cases.md) · [02 クラス図](02-class-diagrams.md) · [04 シーケンス · 状態](04-sequence-and-state.md) · [03(本編) アーキテクチャと信頼性](../03-architecture-and-reliability.md) · [76 注文状態の読み取りモデル](../76-order-status-read-model.md)

## 0. 読み方

- 業務の流れをアクティビティ図で描く — Mermaid には BPMN がないので `flowchart` を使い、ステップごとに**担当**(👤 人またはサービス名)をノードの先頭に書くか、`subgraph` をレーンとして使う。
- 線 — 実線 `-->` は同じレーン内の次のステップまたは**同期呼び出し**(HTTPS Feign · gRPC)、太線 `==>` は**非同期メッセージ**(Kafka、ラベルはトピック)、点線 `-.->` は例外 · 補償の経路。
- サービスの状態変更と送るメッセージは**同じトランザクションのアウトボックス行**で束ねられている(ラベル `[アウトボックス]`)。例外: `coupon-rollback` · `cart-rollback` · `order-completed` · `order-refunded` はコミット後に直接送る(ベストエフォート — 失敗はログ)。
- すべてのリスナートピックには `<トピック>.DLT` がある — 一時的なエラーは約 3 分(1 · 2 · 4 · 8 · 16 · 30 秒 …)リトライしたのち DLT へ、アラート `KafkaDeadLetterPublished`(`common/.../kafka/DltRetryPolicy`)。

## 1. 注文から購入確定まで(カード決済 — 正常フロー)

```mermaid
flowchart TB
    s1["👤 会員 — チェックアウトで注文"]
    s2["order — カート読み取り(cart) · クーポン見積(coupon)<br/>注文作成 NOT_PROCESSED [アウトボックス order-status]"]
    s3["catalog — 在庫引当 HELD(gRPC, 30分)"]
    s4["👤 会員 — 決済開始"]
    s5["order — 決済画面を一つにロック · 在庫引当の延長<br/>coupon — payment-claim(この注文がクーポンを確保)"]
    s6["👤 会員 ↔ 決済代行会社 — 決済画面で決済"]
    s7["order — 決済代行会社の承認を検証 · 記録<br/>[アウトボックス payment-request]"]
    s8["pay — 決済記録 COMPLETED [アウトボックス payment]"]
    f1["order — サガ: PAID<br/>[アウトボックス product-update · cart-empty · order-status]"]
    f2["coupon — USED"]
    f3["delivery — 配送 · 箱 #1 PENDING<br/>[アウトボックス delivery-status]"]
    f4["notification — 決済完了の通知"]
    g1["catalog — 引き落とし · 引当 COMMITTED"]
    g2["cart — 注文した行だけ削除"]
    g3["order — PROCESSING"]
    h1["👤 管理者 — 送り状番号の登録<br/>delivery — 配送業者に照会(60秒ごと)"]
    h2["order — DISPATCHED → DELIVERED"]
    h3{"購入確定"}
    h4["order — COMPLETED<br/>order-completed"]

    s1 --> s2 --> s3 --> s4 --> s5 --> s6 --> s7
    s7 ==>|order| s8
    s8 ==>|payment| f1
    s8 ==>|payment| f2
    s8 ==>|payment| f3
    s8 ==>|payment| f4
    f1 ==>|product-update| g1
    f1 ==>|cart-empty| g2
    f3 ==>|delivery-status| g3
    g3 --> h1
    h1 ==>|delivery-status| h2
    h2 --> h3
    h3 -->|"👤 会員が押す"| h4
    h3 -->|"⏰ 配達完了の7日後に自動"| h4
```

| ステップ | 同期 · 非同期 | 根拠 |
|---|---|---|
| 注文作成 | 同期 — カート(Feign) · クーポン見積(Feign) · DB トランザクション · 在庫引当(gRPC または HTTP) | `OrderService.createOrder`(トランザクションなし — リモート呼び出しをコネクションの外で) · `OrderDataService.createOrder` |
| 決済開始 | 同期 — `POST /payment/stock-hold/{trackingId}` | `OrderService.renewCheckoutHold` · `OrderCouponClaim.claim` |
| 決済記録 | 同期 — 決済代行会社の承認照会 → 一つのトランザクションで `providerPaymentId` + アウトボックス | `OrderDataService.recordPayment` |
| 決済応答 | 非同期 — `order` → pay → `payment` | pay `PaymentService.persistPayment` |
| 後続 | 非同期 — `payment` を order · coupon · delivery · notification が**それぞれ**受け取る | `OrderSaga.process` · `PaymentResponseConsumer` · `PaymentCompletedListener` |
| 配送 | 非同期 — `delivery-status` は注文全体の状態(最も遅れている箱)が変わったときだけ | `DeliveryStatusPublisher` · `OrderDeliveryStatusService.apply` |
| 購入確定 | 同期(会員)または定期ジョブ(`autoConfirmSweep` — 1 時間ごと、配達完了の 7 日後) | `OrderPurchaseConfirmationService` |

**ルール — 金額 · SKU はサーバーが決める**: 注文作成は画面が送った金額を使わず、カートを catalog の現在価格で計算し直す。配送先は本文のままだが `OrderAddressDto` の検証を通る。

## 2. 決済手段別のフロー

```mermaid
flowchart LR
    start(["決済開始<br/>stock-hold"]) --> m{"決済手段"}
    m -->|Stripe| s1["Checkout セッション作成"] --> s2["Stripe 決済画面"] --> s3{"復帰または Webhook"}
    s3 -->|"stripe/confirm"| rec
    s3 -->|"stripe/webhook<br/>checkout.session.completed"| rec
    m -->|PayPal| pp1["画面の SDK が注文 · キャプチャ"] --> pp2["payment/paypal"] --> rec
    pp1 -.->|画面を閉じる| ppc["paypal/cancel<br/>→ CANCELED · 在庫解放 · クーポン復元"]
    m -->|"ポートワン(KGイニシス)"| po1["リダイレクト決済"] --> po2{"portone/confirm"}
    po2 -->|決済済み| rec
    po2 -->|バーチャル口座発行| va["UNPAID<br/>バーチャル口座情報を保存"]
    va -->|入金 Webhook| rec
    m -->|銀行振込| bt1["bank-transfer/start<br/>UNPAID · 入金期限48時間<br/>在庫 · クーポンを期限+1時間確保"]
    bt1 --> bt2{"入金?"}
    bt2 -->|"管理者 deposit-confirmed"| rec
    bt2 -.->|"期限切れ(1時間ごとに確認)"| btx["CANCELED<br/>在庫解放 · クーポン復元"]
    bt2 -.->|"会員 · 管理者のキャンセル"| btx
    rec["recordPayment<br/>① 所有者確認 ② 行ロック ③ 同じ決済ならそのまま<br/>④ 決済代行会社の承認検証 · 金額 · 通貨の一致<br/>⑤ 別の決済が既にあれば拒否 + 二重決済アラート<br/>[アウトボックス payment-request COMPLETED]"]
    rec ==>|order| pay[["pay-service"]]
```

- すべての手段が `OrderDataService.recordPayment` 一つに集まる — 復帰と Webhook が両方来ても、二つ目は同じ決済なのでそのまま返る(冪等)。
- 決済開始時にタブごとの `Payment-Attempt` キー — 別タブの決済画面が生きている間(`order.payment-attempt.window-minutes`、10 分)は二つ目の決済画面を止める。
- ポートワンは今チェックアウトで隠している(`checkout/Payment.jsx` の `HIDDEN_METHODS`)。銀行振込は会員あたり入金待ち 3 件まで。
- 突き合わせ: `UnconfirmedPaymentWatch`(5 分ごと) — 決済が記録されたのに 10 分を超えて決済前のままならアラート `OrderPaymentUnconfirmed`。キャンセル · 返金済みの注文に決済が届いたらアラート `OrderPaymentForInactiveOrder`(人が決済代行会社のコンソールで返金する)。逆に**決済済みの注文に決済キャンセルが届いたら**アラート `OrderCancelForPaidOrder` — 注文には触れない(畳むと売上から静かに抜け、在庫 · クーポンは残る)。

## 3. 在庫 — 引当 · 引き落とし · 欠品キャンセル

```mermaid
flowchart TB
    subgraph O["order-service"]
        o1["注文作成"]
        o2["決済開始 · 銀行振込開始"]
        o3["キャンセル · 入金期限切れ"]
        o4["PAID — [アウトボックス product-update]"]
        o5["欠品記録: 行ごとに shortQty<br/>[アウトボックス delivery-resync]"]
        o6{"銀行振込?"}
        o7["不足分だけ部分返金<br/>(全部なら REFUNDED)"]
        o8["MANUAL — 人が処理"]
    end
    subgraph K["catalog-service"]
        k1["Reserve: すべての行を HELD<br/>または何も確保せず不足リスト"]
        k2["Release: HELD → RELEASED"]
        k3["期限切れの引当を RELEASED<br/>(60秒ごと)"]
        k4["引き落とし(数量 −, 販売 +)<br/>引当 COMMITTED · 処理済み台帳"]
        k5["不足 → stock_shortage 行<br/>(2秒ごとに発行)"]
    end
    subgraph D["delivery-service"]
        d1["発送前の箱を割り当て数まで減らす<br/>空の箱はキャンセル · 送り状付きの箱は手動確認"]
    end
    subgraph N["notification-service"]
        n1["'一部商品の欠品キャンセル' 通知"]
    end
    o1 -->|"gRPC Reserve"| k1
    k1 -.->|"SHORT · REJECTED → 注文削除 · 400"| o1
    o2 -->|"Reserve(延長)"| k1
    o3 -->|Release| k2
    k1 --> k3
    o4 ==>|product-update| k4
    k4 -.->|不足| k5
    k5 ==>|stock-shortage| o5
    o5 --> o6
    o6 -->|いいえ| o7
    o6 -->|はい| o8
    o5 ==>|delivery-resync| d1
    o7 ==>|order-refunded| n1
```

- 引当は `product_size.quantity` を減らさない — 買える数 = 数量 − 生きている HELD の合計。実際の引き落とし(在庫減算)は決済後に一度だけ(`product-update`、イベント id `order-<id>` で重複除去)。
- 在庫引当サービスに届かなければ**引当なしで進める**(fail-open — アラート `OrderStockHoldUnavailable`)。その代わり決済確定時の引き落としが不足を捉え、欠品キャンセルに進む。
- 欠品キャンセルは大手 EC のやり方どおり「あるものだけ送り、残りは返金」である([docs/53](../53-restock-and-sold-out.md))。

## 4. 返品 · 返金

```mermaid
flowchart TB
    start(["返金リクエスト<br/>POST /api/order/refund"]) --> who{"注文状態"}
    who -->|"PAID · PROCESSING(発送前)"| pre["会員または管理者<br/>行 · 数量を選ぶ"]
    who -->|"DISPATCHED · DELIVERED · COMPLETED"| post["管理者のみ"]
    who -.->|"銀行振込の注文"| bt["会員は不可 — 管理者"]
    pre --> calc
    post --> calc
    calc["金額計算(RefundPricing — 最後の返金が残り全部)<br/>決済代行会社で返金(冪等キー refundKey)<br/>OrderRefund 記録 · 行の refundedQty"]
    calc --> full{"全額?"}
    full -->|はい| r1["REFUNDED<br/>[アウトボックス payment-request CANCELED]<br/>→ pay CANCELED → 配送キャンセル<br/>クーポン復元(coupon-rollback)"]
    full -->|いいえ| r2["状態はそのまま · 金額だけ"]
    r1 --> ship{"発送前だったか?"}
    r2 --> ship
    ship -->|はい| rs["すぐ再入庫<br/>[アウトボックス product-update restock]"]
    ship -->|いいえ| wait["awaitingReturn = true<br/>(管理者一覧 '返品待ち')"]
    wait --> recv["管理者: 返品受領<br/>admin/return-received"]
    recv --> rq{"再入庫?"}
    rq -->|はい| rs
    rq -->|いいえ| disc["discardedQty"]
    r1 ==>|order-refunded| ntf[["通知"]]
    r2 ==>|order-refunded| ntf
```

- 返品の「申請 → 承認」の状態機械はコードにない — 返金が先で、発送後の返金は品物が戻るのを `awaitingReturn` で待つ。
- 決済代行会社のコンソールで先に返金すると、PayPal Webhook(`PAYMENT.CAPTURE.REFUNDED`)が同じフローに入ってくる(`recordExternalRefund` — 同じ返金 id はスキップ)。紛争(`CUSTOMER.DISPUTE.*`)は状態を変えず、アラート `PaymentDisputeOpened` だけ。
- 発送前 · 発送中の配送キャンセル(`delivery-status CANCELLED`)は注文を `PAID` に戻し、改めて返金できるようにする。

## 5. 会員登録 · メール認証

```mermaid
flowchart LR
    subgraph G["👤 訪問者"]
        g1["登録フォームを送信"]
        g2["メールのリンクを押す"]
        g3["再送リクエスト"]
    end
    subgraph U["user-service"]
        u1["漏えいパスワードの確認(HIBP, トランザクション外)"]
        u2["一つのトランザクション: アカウント作成<br/>[アウトボックス user-created · registration-mail(言語のみ)]"]
        u3["メールリレー(10秒ごと)<br/>既に認証済みならスキップ<br/>送るときにトークン生成"]
        u4["トークン確認 → emailVerified<br/>→ /signin?verified=1"]
        u5["未認証アカウントの整理(1時間ごと)"]
    end
    subgraph NT["notification-service"]
        n1["メール行 PENDING → SMTP 送信<br/>失敗なら RETRYABLE で再試行"]
    end
    subgraph CP["coupon · chat"]
        x1["登録クーポン発行 · チャット会員作成"]
    end
    g1 --> u1 --> u2 --> u3
    u3 ==>|outgoing-mail| n1
    u2 ==>|user-created| x1
    n1 --> g2 --> u4
    g3 --> u3
    u2 -.-> u5
```

- アウトボックス行には生のトークンもメールアドレスもない — トークンはリレーが**送るときに**作る。送れなければそのトランザクションはロールバックされ、次の周期に新しいトークンでやり直す。
- 再送の応答はアドレスの有無にかかわらず同じだ(アカウントの存在を知らせない)。パスワード再設定メールも同じリレー(`password-reset-mail` 行)を使う。

## 6. ログイン · 二段階認証 · セッション解除

```mermaid
flowchart TB
    s(["ログイン"]) --> how{"方法"}
    how -->|パスワード| pw["パスワード確認<br/>失敗回数は Redis — 超えるとロック"]
    how -->|ソーシャル| oa["OAuth2 プロバイダー"]
    how -->|パスキー| pk["WebAuthn 署名確認<br/>署名カウンターは増える一方"]
    pw --> tf{"二段階認証オン?"}
    oa --> tf
    tf -->|はい| pend["待機クッキー(派生キー)<br/>TOTP · SMS · リカバリーコードのいずれか<br/>試行回数制限 — 超えると 429"]
    tf -->|いいえ| risk{"初めての端末 · リスクあり?"}
    pend --> issue
    risk -->|はい| mailc["メール確認コード"] --> issue
    risk -->|いいえ| issue
    pk --> issue
    issue["アクセストークン + リフレッシュクッキー(ファミリー)<br/>端末記録 · 新しい端末なら security-alert<br/>漏えいパスワードなら変更を勧告"]
    issue --> use(["API 利用"])
    use --> exp{"アクセストークン期限切れ"} --> rf["/api/token/refresh — ローテーション<br/>再利用検知 → ファミリー全体を解除"]
    rf --> use
    cut["パスワード変更 · 再設定 · ロック · 退会 · 全端末ログアウト"] --> cutoff["Redis auth:cutoff:{uid} = 現在時刻<br/>リフレッシュファミリーをすべて解除<br/>auth:session-revoked 発行"]
    cutoff -.->|"ゲートウェイ: それより前のトークンは 401"| use
    cutoff -.->|"SSE · チャット接続を切る(4401)"| use
```

- ゲートウェイの解除確認は Redis GET 一回(上限 300ms、失敗したら通す — カウンター `gateway_session_cutoff_total{result}`)。根拠 [docs/57 §22](../57-remaining-priorities.md) · [docs/68](../68-refresh-token-rotation.md)。
- パスキーログインには別途二段階認証のステップがない(パスキー自体が所持 + 生体 · PIN)。
- 本番の SMS 送信器は `logging` なので SMS コードは実際には届かない — プロバイダー接続までは SMS 二段階認証をオンにできない([docs/24](../24-sms-notifications.md))。

## 7. 補償(サガの巻き戻し)一覧

| 起きたこと | 状態 | 巻き戻すもの | 方式 |
|---|---|---|---|
| PayPal 画面を閉じた | NOT_PROCESSED → CANCELED | 在庫解放 · クーポン復元 | 同期 Release · `coupon-rollback`(直接) |
| 銀行振込のキャンセル · 期限切れ | UNPAID → CANCELED | 在庫解放 · クーポン復元(バーチャル口座は先に閉じる) | 同じ |
| 決済応答 CANCELED(決済前の注文) | NOT_PROCESSED · **UNPAID** → CANCELED | カート合計 · クーポン · 在庫 | `cart-rollback` · `coupon-rollback` · Release — pay が FAILED を出さないので実際にはまれ |
| 決済応答 CANCELED(**決済済み**の注文) | そのまま | 何も — 数えるだけ | アラート `OrderCancelForPaidOrder`(人が決済代行会社のコンソールで確認し、返金なら管理画面) |
| 全額返金 | → REFUNDED | クーポン復元 · 再入庫 · 決済取消 · 配送キャンセル | `coupon-rollback` · アウトボックス `product-update restock` · `payment-request CANCELED` |
| 決済確定時の引き落としで不足 | 状態はそのまま(全部なら REFUNDED) | 不足分の返金 · 箱を減らす | `stock-shortage` → 部分返金 · `delivery-resync` |
| 配送キャンセル(発送前) | PROCESSING · DISPATCHED → PAID | 返金可能な状態へ | `delivery-status CANCELLED` |
