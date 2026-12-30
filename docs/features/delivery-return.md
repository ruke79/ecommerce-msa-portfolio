# 配送 · 返品 · 返金

[← 機能のまとめ](README.md)

決済された注文が届き、戻ってくるまでです。担当は delivery と order です。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **配送の確認** | 箱ごとの状態と移動の記録を見る。国際配送の通関の段階も見える | `/order/:id` | `GET /delivery-service/api/deliveries/order/{orderId}` | ✅ | [配送サービスの設計](../25-delivery-service-design.md) · [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) |
| **配送会社の追跡** | 17TRACK に送り状を登録して状態を受け取る。ウェブフックと定期照会を併用する。模擬の配送会社は合成注文にだけ使う | —(自動) | `POST /delivery-service/api/deliveries/carrier-webhook/17track` | ✅ | [配送トラフィック試験(17TRACK)](../108-delivery-traffic-test.md) |
| **配送の取り消し** | 発送前だけできる | `/order/:id` | `POST /delivery-service/api/deliveries/order/{orderId}/cancel` | ✅ | [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) |
| **配送先の変更** | 発送前だけできる。**API だけで画面がない** | — | `PATCH /delivery-service/api/deliveries/order/{orderId}/address` | 🔧 | [配送サービスの設計](../25-delivery-service-design.md) |
| **返金の申し込み** | 行 · 数量を選んで一部だけ返金できる。金額はサーバーが決める。発送後は管理者が処理する | `/order/:id` | `POST /order-service/api/order/refund` | ✅ | [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) |
| **返品の受け入れ** | 管理者が戻った数量を確かめ、在庫に戻すか廃棄する | `/admin/refund` | `POST /order-service/api/order/admin/return-received` | ✅ | [注文 · 配送 · 返品の画面案内](../98-order-delivery-return-screens.md) |
| **品切れの一部取り消し** | 決済後に在庫が足りなければ、ある分だけ送って残りを返金する | —(自動) | — | ✅ | [品切れと再入荷](../53-restock-and-sold-out.md) |

## 知っておくこと

- 銀行振込の注文は自動で返金しない — 管理者が口座へ送ってから処理する。 → [決済手段](../49-payment-providers.md)
