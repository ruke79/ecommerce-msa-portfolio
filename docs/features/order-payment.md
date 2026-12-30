# カート · 注文 · 決済

[← 機能のまとめ](README.md)

ログインした人の機能です。金額と在庫は画面の値を信じず、サーバーが決め直します。担当は cart · order · pay · coupon です。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **カート** | サーバーに保存するので端末が変わっても同じ。1 行 1 ~ 1,000 個 | `/cart` | `GET /cart-service/api/cart/loadcart` · `PUT` · `PATCH` · `DELETE /cart-service/api/cart/items` | ✅ | [業務プロセス](../design/03-business-processes.md) |
| **クーポンを受け取る** | 会員登録で 10% クーポン(31 日)を渡す。企画展では対象の顧客層だけが受け取れる | `/event/:slug` | `POST /coupon-service/api/coupon/events/{slug}/claim` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **クーポンを使う** | 割引率はサーバーが決める。決済を始めるとその注文がクーポンを押さえ、ほかの注文は使えない | `/checkout` | `POST /coupon-service/api/coupon/applycoupon` | ✅ | [業務プロセス](../design/03-business-processes.md) |
| **注文を作る** | 配送先と決済手段を選ぶ。同じ冪等キーなら二度押しても注文は一つ | `/checkout` | `POST /order-service/api/order/create` | ✅ | [業務プロセス](../design/03-business-processes.md) · [シーケンス · 状態](../design/04-sequence-and-state.md) |
| **在庫を押さえる** | 注文すると 30 分間在庫を予約する。期限を過ぎると自動で戻り、決済の直前に押さえ直す | `/order/:id` | `POST /order-service/api/order/payment/stock-hold/{trackingId}` | ✅ | [決済前の在庫予約](../59-stock-reservation.md) |
| **カード(Stripe)** | Stripe の決済画面へ移動して戻る。戻れなくてもウェブフックが反映する | `/order/:id` | `POST /order-service/api/order/payment/stripe/session` · `/stripe/confirm` | 🧪 | [決済手段](../49-payment-providers.md) · [決済の検証](../35-payment-verification.md) |
| **PayPal** | 画面内のボタンで決済する。決済会社のコンソールで行った返金 · 紛争を受けるウェブフックはまだ登録していない | `/order/:id` | `POST /order-service/api/order/payment/paypal` | 🧪 | [決済手段](../49-payment-providers.md) |
| **銀行振込** | 口座と期限(48 時間)を案内し、管理者が入金を確かめると決済済みになる。期限を過ぎると注文を取り消す | `/order/:id` | `POST /order-service/api/order/payment/bank-transfer/start` · `/bank-transfer/cancel` | ✅ | [決済手段](../49-payment-providers.md) |
| **PortOne · 仮想口座** | コードはあるが決済画面につながらないため、チェックアウトで隠している | — | `POST /order-service/api/order/payment/portone/confirm` | ⏸ | [決済手段](../49-payment-providers.md) |
| **注文履歴** | 状態で絞り込み、スクロールで続きを読む | `/profile/orders` | `GET /order-service/api/order/orders/page` | ✅ | — |
| **注文詳細 · 進行の記録** | 金額 · 配送 · 状態が変わった時刻を順に見る。進行の記録は数秒遅れることがある | `/order/:id` | `GET /order-service/api/order/{orderId}` · `GET /saga-projection/api/saga/{orderId}` | ✅ | [注文の進行タイムライン](../76-order-status-read-model.md) |
| **購入の確定** | 配送完了のあとに本人が押すか、7 日過ぎると自動で確定する | `/order/:id` | `POST /order-service/api/order/{orderId}/confirm` | ✅ | [配送サービスの設計](../25-delivery-service-design.md) |
| **決済元帳 · 毎日の照合** | お金が動くたびに借方 · 貸方を同時に書き、毎日決済記録と照合して、ずれれば警報を出す | —(自動) | `GET /order-service/api/order/admin/ledger/…` | ✅ | [決済元帳の設計](../127-double-entry-ledger-plan.md) · [決済元帳のランブック](../129-ledger-runbook.md) |

## 知っておくこと

- 二つの決済会社は本番でもテストモード — 実際の請求はない。 → [決済手段](../49-payment-providers.md)
