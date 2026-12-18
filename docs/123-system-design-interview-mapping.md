# 123. 『System Design Interview』 の技法とこのリポジトリの対応

> 🌐 日本語

作成 2026-12-16(ユーザー — このリポジトリと Alex Xu らの『System Design Interview』Vol.1 · Vol.2 の関連を調べて表に) · 状態 ✅ 調査の記録(コード変更なし)

## 0. 一行

本を**直接の根拠として挙げた箇所は 3 つ**だけです(§1)。残りの対応(§2)は、コードに同じ技法があるので**この調査で対応付けたもの**であり、本を見て作ったという記録があるわけではありません。

## 1. 本を直接挙げた箇所

| 場所 | 内容 |
|---|---|
| [docs/01](01-branch-issues.md) の冒頭 | 改善前の診断の参考資料として、Vol.1-2 のレート制限 · サーキットブレーカー、メッセージキュー、キャッシュ、決済システム、チャットシステム、監視 · アラートの章を挙げています。 |
| [docs/29](29-transactional-email.md) | Vol.2「分散メールサービス」の章の**送信側の半分**を notification-service に移しました。 |
| ルート README「関連プロジェクト」 | その章全体を実装した別リポジトリ `distributed-email-service` を指しています。 |

## 2. 技法 → サービスの対応表

| 本(巻 · 章) | 技法 | 適用したサービス | このリポジトリの実装 | 文書 |
|---|---|---|---|---|
| Vol.1 1 章 スケール | ステートレスな水平拡張 · キャッシュ · CDN · DB レプリケーション | 全サービス · catalog · インフラ | HPA(`k8s/70`)、エッジキャッシュのヘッダー(`EdgeCacheHeaders`)、PostgreSQL スタンバイ、Redis Sentinel 対応(`RedisEndpoints`) | [91](91-slo-and-capacity.md) · [119](119-redis-sentinel-design.md) |
| Vol.1 4 章 レートリミッター | トークンバケット + Redis | gateway-server | ルートごとに `RequestRateLimiter` を 1 つ(B-84)、専用 Redis、ユーザーキー `CustomUserKeyResolver` | [01](01-branch-issues.md) |
| Vol.1 5 章 コンシステントハッシュ | ノードが変わってもキーをあまり動かさない配置 | common → catalog · cart | `CacheShardRing` — リングではなく**重み付きランデブーハッシュ(HRW)**。目的は同じで、方式は変形です | [120](120-consistent-hashing-plan.md) |
| Vol.1 6 章 キーバリューストア | レプリケーション · 障害検知 · 自動切り替え | common(共用 Redis) | Sentinel 切り替え · 監視 `RedisSentinelWatchdog` — コードだけあり、本番の切り替えはまだです | [119](119-redis-sentinel-design.md) |
| Vol.1 7 章 ユニーク ID 生成 | Snowflake 系の時刻順 ID | user · cart · coupon · order · chat · notification | `@Tsid`(catalog のエンティティはコメントアウト — 使っていません) | — |
| Vol.1 10 章 通知システム | キュー経由の送信 · リトライ · 重複防止 · 受信設定 · チャネル別の送信器 | notification-service · user-service | `MailDispatcher` · `SmsDispatcher`、`RetryBackoff`、`NotificationPreference`、DLT、user の SSE プッシュ(`SseDispatcher`) | [29](29-transactional-email.md) |
| Vol.1 12 章 チャットシステム | WebSocket · サーバー間の配信 · 接続状態 · メッセージ保存 · カーソル取得 | chat-service | STOMP、`StompFanout`(Redis pub/sub で全 Pod へ — B-107)、`LiveSessionRegistry` · `SupportPresence`、MongoDB + Kafka、カーソルページ | [01](01-branch-issues.md) |
| Vol.1 13 章 検索オートコンプリート | 接頭辞ごとの上位 K を事前計算 · 定期的な再ビルド · キャッシュ | autocomplete-service · catalog-service | `TrieRedisEngine`(世代キーを全部書いてからポインタを一度に移す)、検索ログ → 用語の集計(`searchlog`)、応答のキャッシュヘッダー | [105](105-autocomplete.md) |
| Vol.2 4 章 分散メッセージキュー | パーティションキー · コンシューマーグループ · リトライ · DLQ · 配信保証 | Kafka を使う全サービス · saga-projection | サービスごとの `KafkaDltConfig`、処理履歴による重複排除(`ProcessedEvent` — coupon · cart · order)、Kafka Streams exactly-once | [11](11-observability-and-kafka-reliability.md) · [12](12-dlq-rollout-idempotency-alerts.md) |
| Vol.2 5 章 メトリクス監視 · アラート | 収集 → 保存 → ルール → アラート配信 | 全サービス · `observability/` | Prometheus remote write(B-95)、SLO バーンレートのアラート、Alertmanager → Discord(B-96)、Loki、テールサンプリングのトレース(B-102) | [91](91-slo-and-capacity.md) |
| Vol.2 7 章 ホテル予約 | 在庫の確保 · 同時実行制御 · 冪等な予約 | catalog-service(在庫) · order-service · coupon · cart | `StockReservation` + gRPC の確保、`@Version` の楽観ロック · 悲観ロック | [03](03-architecture-and-reliability.md) |
| Vol.2 8 章 分散メール | 送信キュー · 状態機械 · リトライ · アドレス検証 | notification-service | `MailMessage` · `MailStatus` · `OutgoingMailListener` · `SmtpMailSender` — 本を明記した唯一の実装 | [29](29-transactional-email.md) |
| Vol.2 11 章 決済システム | 冪等キー · PSP の Webhook · 照合 · 失敗時のリトライ | order-service · pay-service · delivery-service · user-service | 注文の冪等キー、PayPal · Stripe · PortOne の Webhook 検証、アウトボックスのリレー(`OrderOutboxScheduler`)、配送会社の Webhook — 決済の元帳 · 照合はまだない(設計 [127](127-double-entry-ledger-plan.md); `ReviewRatingReconciler` はレビュー評価の照合なのでここには入らない) | [76](76-order-status-read-model.md) · [108](108-delivery-traffic-test.md) · [127](127-double-entry-ledger-plan.md) |
| Vol.2 12 章 デジタルウォレット | 分散トランザクション(Saga) · イベントソーシング · CQRS | order · pay · catalog · coupon · saga-projection | 注文 → 決済 → 在庫の Saga と補償、アウトボックス、読み取りモデルを分けた `SagaTopology` | [03](03-architecture-and-reliability.md) · [38](38-code-review.md) |

## 3. このリポジトリにない章

URL 短縮 · Web クローラー · ニュースフィード · YouTube · Google Drive · 近接サービス · 近くの友達 · 地図 · 広告クリック集計 · S3 風のオブジェクトストレージ · リアルタイムのリーダーボード · 証券取引所は、対応する実装が見つかりませんでした。画像アップロードで S3 クライアントを使っていますが(catalog · user)、ストレージそのものを設計したわけではないので外しました。

## 4. 読むときの注意

- **章番号は本と照合していません。** 版によって違うことがあります。docs/29 は分散メールを「23 章」と呼んでいますが、2 巻を通して数えた番号と思われます(Vol.2 の中では 8 章)。
- **サーキットブレーカー · バルクヘッド**(gateway · catalog の `SearchBulkhead` · order · cart)は、docs/01 が本の章とまとめて書いていますが、本に独立した章がある技法ではないので表から外しました。
- **調査の深さ**: キーワード検索とクラスの冒頭コメントで確かめた程度です。実装が本の設計とどこまで同じかは、章ごとにさらに見る必要があります。
- 事例ごとに参考にした本(オライリー)は [docs/62 技術事例集](62-engineering-casebook.md)に別にあります。
