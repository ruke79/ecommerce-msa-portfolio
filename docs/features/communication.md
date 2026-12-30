# 通知 · メール · 相談

[← 機能のまとめ](README.md)

お客様に知らせ、お客様が尋ねるための機能です。担当は notification と chat です。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **通知一覧** | 注文 · 決済 · 配送 · 再入荷 · クーポン · セキュリティ · お知らせなど 14 種類。既読 · すべて既読 · 削除 | ヘッダーのベル | `GET /notification-service/api/notifications` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **メール** | 会員登録の確認 · パスワード再設定 · ログイン確認と、注文 · 配送の通知。失敗すれば送り直す | —(自動) | — | ✅ | [トランザクションメール](../29-transactional-email.md) |
| **SMS** | 韓国 · 日本の番号。日本の番号には認証コードだけを送る。送信会社の海外 IP の承認待ち | `/profile/security` | `POST /notification-service/api/notifications/phone/verification` | ⏸ | [SMS と 2 段階認証](../24-sms-notifications.md) |
| **通知の受信設定** | メール · SMS を受け取るか選ぶ。**API だけで画面がない** | — | `GET` · `PATCH /notification-service/api/notifications/preferences` | 🔧 | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **1:1 の相談** | テーマ(注文 · 配送 · 決済 · 商品 · アカウント · その他)を選んで担当者と話す。終わったら評価、過去の相談も見られる | `/support` | `POST /chat-service/api/chat/support/threads/mine` | ✅ | [カスタマーサポートのチャット](../58-customer-support-chat.md) |
| **相談デスク** | 担当者が待っている相談を引き受け、メモを残し、手放す | `/support/desk` | `GET /chat-service/api/chat/support/desk/threads` | ✅ | [カスタマーサポートのチャット](../58-customer-support-chat.md) |
| **チャットルーム** | 会員どうしで部屋を作って話す。メッセージは 1,000 文字まで | `/chat` | `GET /chat-service/api/chat/rooms` · WebSocket | ✅ | [カスタマーサポートのチャット](../58-customer-support-chat.md) |
| **お知らせ** | ログインなしで見られる | `/notice` | `GET /catalog-service/api/content/notices` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **多言語** | 韓国語 · 日本語。画面 · サーバーのエラー文 · メールがそろって変わる | すべての画面 | — | ✅ | [多言語対応](../45-internationalization.md) |
