# 管理者

[← 機能のまとめ](README.md)

管理者の役割は、2 段階認証かパスキーでログインしたときだけ付きます。状態を変える操作はすべて監査ログに残り、お金 · 権限に関わる操作(⏱)はログインから 10 分以内だけできます。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **商品の登録 · 編集 · 取り下げ** | 商品を一つずつ作り、直す。書きかけは一時保存される | `/admin/product` · `/admin/allproducts` | `GET /catalog-service/api/content/admin/products` | ✅ | [商品登録の手順](../39-product-registration.md) |
| **商品の一括登録** | CSV と写真でまとめて。壊れた行は 100 件まで飛ばす | `/admin/import` | `POST /catalog-service/api/content/admin/product-import` | ✅ | [商品登録の手順](../39-product-registration.md) · [バッチの点検](../42-batch-review.md) |
| **カテゴリー** | カテゴリー · サブカテゴリーを作る | `/admin/category` | — | ✅ | [商品登録の手順](../39-product-registration.md) |
| **在庫** | サイズごとに数量を直す。品切れになれば警報が出る | `/admin/stock` | `GET /catalog-service/api/content/admin/stock` | ✅ | [品切れと再入荷](../53-restock-and-sold-out.md) |
| **ホームの構成 · バナー · お知らせ · 企画展** | トップページの商品のまとまり、期間付きのバナーと企画展、対象の顧客層 | `/admin/home` · `/admin/banner` · `/admin/notice` · `/admin/event` | `/catalog-service/api/content/admin/…` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **全員への通知** | 全会員に通知を送り、取り下げる | `/admin/broadcast` | `POST /notification-service/api/notifications/admin/broadcasts` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **注文 · 返金 · 入金の確認 ⏱** | 注文を探す、一部 · 全額の返金、返品の受け入れ、銀行振込の入金確認 | `/admin/refund` | `GET /order-service/api/order/admin/orders` | ✅ | [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) · [管理者ログイン](../141-admin-two-factor-and-recent-login.md) |
| **配送 · 送り状** | 送り状を登録すると発送になる。一つの注文を複数の箱に分けられる | `/admin/delivery` | `GET /delivery-service/api/deliveries/admin` | ✅ | [配送サービスの設計](../25-delivery-service-design.md) · [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) |
| **会員の管理 ⏱** | 役割 · ロック · 期限 · パスワード。**API だけで画面がない**(役割 · パスワードだけ ⏱) | — | `/user-service/api/admin/…` | 🔧 | [管理者ログイン](../141-admin-two-factor-and-recent-login.md) |
| **クーポンの発行 ⏱** | 作る · 消す。**API だけで画面がない**。編集は対応しない(消して作り直す) | — | `POST /coupon-service/api/coupon/add` | 🔧 | [管理者ログイン](../141-admin-two-factor-and-recent-login.md) |
| **検索語の統計 · 除外** | よく探された語 · 自動補完から外す語。**API だけで画面がない** | — | `/catalog-service/api/content/admin/search-log/…` | 🔧 | [検索語の自動補完](../105-autocomplete.md) |
| **監査ログ** | 誰が · いつ · 何を · 結果を、サービスごとに書き換えられない表に残す。照会は SQL で行う | —(自動) | — | ✅ | [管理者の監査ログ](../140-admin-audit-log.md) |

## 知っておくこと

- 管理者が今使える強いログインはパスキーだけ — 認証アプリは登録画面がなく、SMS はまだ送れない。 → [管理者ログイン](../141-admin-two-factor-and-recent-login.md)
