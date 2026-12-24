# 5 分で確かめる — 主張と、それを確かめる場所を 1 枚に

**日本語** | [English](INTERVIEW-GUIDE.en.md)

この 1 枚は「主張 → それを確かめる場所」だけを並べたものです。説明は [README](README.md)、判断の理由は [docs/62 技術事例集](docs/62-engineering-casebook.md) にあります。
すべてのリンクはこのリポジトリの中か、本番サイト https://www.ysyproject.com です。

---

## 1. 5 分 — ブラウザとターミナルだけで

| 確かめること | やり方 | 期待する結果 |
|---|---|---|
| **本番で動いている** | https://www.ysyproject.com を開く（商品 200 万件はデモデータ） | トップ · 検索 · 商品詳細が開く |
| **入口は Cloudflare トンネル 1 本、セキュリティヘッダーあり** | `curl -sI https://www.ysyproject.com/ \| grep -iE 'x-frame-options\|content-security-policy\|strict-transport'` | `DENY` · CSP（`frame-ancestors 'none'`）· HSTS — 設定は [`frontend/nginx.conf`](frontend/nginx.conf) |
| **各サービスの actuator は外から見えない** | `curl -s -o /dev/null -w '%{http_code}\n' https://www.ysyproject.com/catalog-service/actuator/env` | `404` — [`InternalEndpointBlockFilter.java`](gateway-server/src/main/java/com/project/gatewayserver/filter/InternalEndpointBlockFilter.java)（`%61ctuator` · `//actuator` の回避も閉じる — [テスト](gateway-server/src/test/java/com/project/gatewayserver/filter/InternalEndpointBlockFilterTest.java)） |
| **公開の読み取り API はエッジでキャッシュ、ほかは `no-store`** | `curl -sI 'https://www.ysyproject.com/catalog-service/api/content/home' \| grep -i cache-control` | `public, max-age=0, s-maxage=30, …` — [`EdgeCacheHeaders.java`](catalog-service/src/main/java/com/project/catalog_service/config/EdgeCacheHeaders.java) · [テスト](catalog-service/src/test/java/com/project/catalog_service/config/EdgeCacheHeadersTest.java) |

> 公開デモアカウント（[docs/100](docs/100-demo-accounts.md)）は実装済みですが、本番ではまだ無効です。会員登録すると本物の確認メールが届きます。

---

## 2. 30 分 — 主張とコード · テストの対応

README の主な事例を、**直したコード**と**元に戻すと失敗するテスト**に結びつけた表です。

| 主張 | コード | テスト | 記録 |
|---|---|---|---|
| ブラウザの「支払った」を信じず、決済会社に再照会して **DB の金額**と照合する | [`HttpPaypalOrderVerifier.java`](order-service/src/main/java/com/project/order_service/payment/HttpPaypalOrderVerifier.java) · [`StripeCheckoutGateway.java`](order-service/src/main/java/com/project/order_service/payment/stripe/StripeCheckoutGateway.java) | [`PaypalPaymentVerificationTest`](order-service/src/test/java/com/project/order_service/payment/PaypalPaymentVerificationTest.java) · [`PaymentVerifyOutsideTransactionTest`](order-service/src/test/java/com/project/order_service/payment/PaymentVerifyOutsideTransactionTest.java) | [docs/35](docs/35-payment-verification.md) |
| Webhook 署名は HMAC の定数時間比較 | [`StripeWebhookVerifier.java`](order-service/src/main/java/com/project/order_service/payment/stripe/StripeWebhookVerifier.java) | [`StripeWebhookVerifierTest`](order-service/src/test/java/com/project/order_service/payment/stripe/StripeWebhookVerifierTest.java) | [docs/49](docs/49-payment-providers.md) |
| 金額はサーバーが決める（本文の価格を読まない） | — | [`CartServerAuthoritativeTest`](cart-service/src/test/java/com/project/cart_service/service/CartServerAuthoritativeTest.java) | [docs/27](docs/27-security-review.md) |
| 最後の 1 個を 2 人が買えない — 在庫予約（全部か無か · SKU 順ロック） | [`StockReservationService.java`](catalog-service/src/main/java/com/project/catalog_service/service/StockReservationService.java) · [gRPC](catalog-service/src/main/java/com/project/catalog_service/grpc/StockReservationGrpcService.java) | [`StockReservationServiceTest`](catalog-service/src/test/java/com/project/catalog_service/service/StockReservationServiceTest.java) · [`StockReservationGrpcServerTest`](catalog-service/src/test/java/com/project/catalog_service/grpc/StockReservationGrpcServerTest.java) | [docs/59](docs/59-stock-reservation.md) |
| レプリカ 2 台でもイベントを二重発行しない（`FOR UPDATE SKIP LOCKED`） | [`PaymentOutboxRepository.java`](order-service/src/main/java/com/project/order_service/outbox/repository/jpa/PaymentOutboxRepository.java) | [`PaymentOutboxClaimConcurrencyTest`](order-service/src/test/java/com/project/order_service/outbox/PaymentOutboxClaimConcurrencyTest.java) · [`PaymentOutboxRelayOnCommitTest`](order-service/src/test/java/com/project/order_service/outbox/PaymentOutboxRelayOnCommitTest.java) | [docs/21](docs/21-horizontal-scaling.md) · [docs/56](docs/56-saga-latency.md) |
| 他人の資源は 403 ではなく 404（IDOR） | — | [`OrderOwnershipTest`](order-service/src/test/java/com/project/order_service/service/OrderOwnershipTest.java) · [`AddressOwnershipTest`](user-service/src/test/java/com/project/userservice/service/AddressOwnershipTest.java) · [`CouponApplyOwnershipTest`](coupon-service/src/test/java/com/project/coupon_service/service/CouponApplyOwnershipTest.java) | [docs/27](docs/27-security-review.md) |
| ログアウト · パスワード変更の直後からアクセストークンが 401 | — | [`JwtSessionCutoffTest`](gateway-server/src/test/java/com/project/gatewayserver/filter/JwtSessionCutoffTest.java) · [`JwtAccessTokenTypeTest`](gateway-server/src/test/java/com/project/gatewayserver/filter/JwtAccessTokenTypeTest.java) | [docs/57](docs/57-remaining-priorities.md) |
| サービス間は mTLS · 証明書の CN で呼び出し元を判定 | [`InternalCallerFilter.java`](common/src/main/java/com/project/common/security/InternalCallerFilter.java) | [`InternalCallerFilterTest`](common/src/test/java/com/project/common/security/InternalCallerFilterTest.java) · [`InternalEndpointGuardTest`](common/src/test/java/com/project/common/config/InternalEndpointGuardTest.java) | [docs/18](docs/18-certificates.md) |
| 遅い検索がホームまで巻き込まない（同時実行の上限） | [`SearchBulkhead.java`](catalog-service/src/main/java/com/project/catalog_service/service/SearchBulkhead.java) | [`SearchBulkheadTest`](catalog-service/src/test/java/com/project/catalog_service/service/SearchBulkheadTest.java) | [docs/83](docs/83-load-test.md) |
| Kafka を越えてトレースがつながる（Outbox 経由） | [`OutboxTraceContext.java`](common/src/main/java/com/project/common/outbox/OutboxTraceContext.java) | [`OutboxTraceContextTest`](common/src/test/java/com/project/common/outbox/OutboxTraceContextTest.java) | [docs/63](docs/63-opentelemetry.md) |
| 注文 Saga（決済 → 在庫 → 補償） | [`OrderSaga.java`](order-service/src/main/java/com/project/order_service/saga/OrderSaga.java) | [`OrderSagaProcessTest`](order-service/src/test/java/com/project/order_service/saga/OrderSagaProcessTest.java) · [e2e-tests/](e2e-tests/) | [docs/16](docs/16-saga-e2e-and-observability-verification.md) |

### 「起動して初めてわかる欠陥」を捕まえる設定ガードレール

設定ファイルとコードを読んで、ビルドの段階で落とすテストです（B-1 〜 B-126、どれも元に戻して失敗することを確認済み）。

- [`ConfigurationGuardrailTest`](common/src/test/java/com/project/common/config/ConfigurationGuardrailTest.java) — 本体。各テストの `@DisplayName` の先頭が `B-番号` です（表示名は韓国語 — コード内のコメントには `[JA]` の日本語訳があります）
- [`EdgeRoutingGuardTest`](common/src/test/java/com/project/common/config/EdgeRoutingGuardTest.java) — `LoadBalancer` · `NodePort` · `hostPort` の禁止（入口はトンネルだけ）
- [`SloRulesTest`](common/src/test/java/com/project/common/config/SloRulesTest.java) — ヒストグラムの境界と警報ルールの `le` がずれていないか
- [`ReadmeTestCountTest`](common/src/test/java/com/project/common/config/ReadmeTestCountTest.java) — README に書いたテスト数が実際の数と合っているか

---

## 3. 手元で — テストを自分で回す

Java 21 と Docker があれば動きます（[README の実行](README.md#実行)）。

```bash
git clone https://github.com/ruke79/ecommerce-msa-portfolio.git && cd ecommerce-msa-portfolio
./gradlew :common:test                       # ガードレール一式（数分）
./gradlew :order-service:test                # 決済 · Saga · Outbox
./gradlew test -PwithContainers              # Testcontainers（PostgreSQL · Kafka · Redis）を含む全部
```

API 仕様（10 サービス · 144 エンドポイント、コードから生成しずれるとテストが失敗）は [docs/128](docs/128-api-documentation.md) と [`docs/api/`](docs/api/) にあります。

---

## 4. 数字の出どころ

| 数字 | 出どころ |
|---|---|
| 8 時間の混在負荷で失敗 最大 4.64% → 0.0003%（ラボ） | [docs/83](docs/83-load-test.md) |
| 1 リクエストの CPU を削って成功リクエスト +31% | [docs/83](docs/83-load-test.md) · [docs/62](docs/62-engineering-casebook.md) |
| 本番の毎日の読み取り試験 エラー 0 / 10,801 · p99 27ms（2026-12-04） | [docs/106](docs/106-daily-prod-traffic-test.md) |
| HPA 実験で読み取り天井 94.5 → 945.6 req/s | [docs/107](docs/107-hpa-trial-app-node.md) |
| SLO 5 本 · 14 日のエラーバジェット · 約束できる線は月 99.5% | [docs/91](docs/91-slo-and-capacity.md) · ルール [`observability/alert-rules.yml`](observability/alert-rules.yml) |

---

## 5. 正直に — まだできていないこと

- **客の経路の大半はまだ OCI Ampere 1 台**です。主 DB は別ノードに移しましたが、昇格は手動です（[docs/91 §7](docs/91-slo-and-capacity.md)）
- **実際にお金が動くのは銀行振込だけ**。Stripe · PayPal はテストモードです
- **動いているシステムへの動的点検（DAST）はまだ計画段階**です。依存ライブラリの既知の脆弱性（CVE）点検は 2026-12-24 に初回を実施し、直せるものは版を上げました。Spring 系など、公開版ではまだ直せないものが残っています（[docs/137](docs/137-owasp-security-test-plan.md)）
- 全体の一覧は [docs/54 §10](docs/54-improvements-vs-practice.md)

---

## 6. 話を聞いていただけるなら

| テーマ | 入口 |
|---|---|
| どこで AI を使い、どこを自分で決めたか | [README「なぜ作ったのか」](README.md#なぜ作ったのか) |
| 一番悩んだ判断 | [docs/62](docs/62-engineering-casebook.md) · [docs/23 インフラの判断](docs/23-infrastructure-decision.md) · [docs/77 イベントソーシングを採らなかった理由](docs/77-event-sourcing-decision.md) |
| 『System Design Interview』の技法との対応 | [docs/123](docs/123-system-design-interview-mapping.md) |
| ここから先の拡張（SNS など） | [docs/117](docs/117-platform-reuse-sns.md) · [docs/89 スケールアウト計画](docs/89-scale-out-migration-plan.md) |
