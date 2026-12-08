# 116. common の分割計画 — インフラ · EC 契約

> 📝 **状態(2026-12-08) — 計画のみ。コードは変えていない。** このリポジトリのモジュールを EC の外(SNS · ストリーミング · 一般の Web サービス)で再利用するには、まず `common` に混ざった EC ドメインを外す必要がある(評価 — docs/117 §0)。何をどこへ移し、どの順で、何で後戻りを防ぐかを決める。

## 0. 要約

| | 決めたこと(案) |
|---|---|
| 何を | `common` を二つに — **`common`(インフラ · プラットフォーム契約、名前はそのまま)** と **新モジュール `ec-contracts`(注文 · カート · 商品 · クーポン · 決済 · 在庫の契約)** |
| どう | **パッケージ名はそのまま、ファイルだけ移す** — import が一行も変わらず、EC サービスは依存を一行(`implementation project(':ec-contracts')`)足すだけ |
| 守り | ガード `CommonInfraPurityTest` — `common` のソースが EC 契約のパッケージ · クラスを参照したら失敗 |
| リスク | 低い — バイトコード · シリアライズの形(Avro · JSON · Kafka ヘッダー `__TypeId__`)が同じ(クラス名 · パッケージそのまま)。イメージ · デプロイ順の制約なし |
| 規模 | ファイル約 90 の移動 · 依存 8 モジュール · `AggregateKeyPartitioner` の接頭辞を設定へ · ガード 1 |

## 1. 今 — 何が混ざっているか

`common/src/main` の 172 ファイルのうち EC 用語が出るのは 83。ただし大半は**コメントの例**(インフラのファイルが「例: order のアウトボックス」と書く)。実際のコードが EC に結びつくのは:

| パッケージ | ファイル | 実際の結合 | 行き先 |
|---|---|---|---|
| `dto/cart` · `dto/catalog` · `dto/order` · `dto/stock` · `dto/request` · ルートの `CartDto` · `Product*Dto` · `CategoryDto` · `SubCategoryDto` | 約 37 | サービス間の REST · Feign · gRPC の形 | `ec-contracts` |
| `message/dto` のうち注文 · 決済 · 在庫 · クーポン · カートのイベント | 約 9 | Kafka メッセージの形 | `ec-contracts` |
| `constants/OrderStatus` · `OrderApprovalStatus` · `PaymentStatus` · `PaymentType` · `PaymentProvider` · `constants/coupon/*` · `constants/event/*` | 9 | ドメインの状態 | `ec-contracts` |
| `kafka/avro/*Mapping`(PaymentRequest · PaymentResponse · CouponUse · CouponRollback · CartRollback · CartEmpty · ProductUpdate) · `AvroMappings` · `AvroSchemaHistory` の EC 項目 | 約 10 | Avro スキーマ ↔ DTO | `ec-contracts`(デコーダの枠 `AvroDecoders` · `SpecificRecordJson` · `AvroJsonTextDeserializer` は `common`) |
| `grpc/StockReservationMapping` | 1 | 在庫予約 gRPC | `ec-contracts` |
| `pricing/Discount` | 1 | 割引計算 | `ec-contracts` |
| `kafka/AggregateKeyPartitioner` | 1 | キー接頭辞 `order-` · `payment-` · `product-` がコードに | `common` に残し、**接頭辞を設定**(`kafka.partitioner.aggregate-prefixes`、既定値 = 今の一覧)へ |

`common` に**残るもの**(サービスの種類と無関係): `outbox` · `kafka`(リトライ · DLT · 信頼パッケージ · コンシューマー指標 · トランザクション送信) · `idempotency` · `featureflag` · `feign`(サーキットブレーカー · 応答の読み切り · keep-alive) · `security` · `logging`(マスク) · `i18n` · `exception` · `response` · `util` · `text`(NFKC) · `search/SearchTerms` · `config` · `context` · `domain`(TSID など) — そして**プラットフォーム契約**: `dto/chat` · `dto/notification` · `SharedUserDto` · `message/dto` のユーザー · 通知 · チャットのイベント · `constants/chat` · `AlarmEnum` · `TokenStatus` · `FileType` · `OperationStatus` · `StatusMessages` の共通行。

> `StatusMessages` は共通の文言と EC の文言が一つのファイルにある — 二つに分ける(`StatusMessages` · `EcStatusMessages`)。

## 2. なぜパッケージ名をそのままにするか

- JPMS(module-info)を使っていないので、一つのパッケージが二つの jar に分かれても動く。
- import · `@JsonTypeInfo` · Kafka ヘッダー `__TypeId__`(B-115 の信頼パッケージ一覧) · Avro 名が**そのまま** — ローリングデプロイ中に古い Pod と新しい Pod が同じメッセージを読める。デプロイ順の制約なし。
- 名前の変更(`com.project.ec.contracts…`)は第 2 段階で別に — その時は信頼パッケージ一覧 · `__TypeId__` の互換(旧名の別名)が要り、デプロイが二回要る。**しなくても再利用には支障がない**(新サービスは `ec-contracts` に依存しなければよい)。

## 3. 順序

1. **調査表の確定** — ファイルごとに「残す · 移す · 分ける」を表に。EC 契約を試す `common` の試験も一緒に移す(試験数は同じ — README の数は変わらない)。
2. **モジュール作成** — `settings.gradle` に `ec-contracts`、`build.gradle` は `java-library` + `api project(':common')`。ビルドキャッシュの入力(`repoPathsReadByTests`)に新モジュール。
3. **移動** — `git mv`(履歴を保つ)。`StatusMessages` の分割 · `AggregateKeyPartitioner` の設定化。
4. **依存** — EC サービス八つ(catalog · cart · order · pay · coupon · delivery · saga-projection · user — user は注文数 · 購入統計 DTO を使う)に `implementation project(':ec-contracts')`。chat · notification · autocomplete · gateway · eureka · config には足さない — **コンパイルが失敗すればそれが隠れた結合**で、調査表に戻る。
5. **ガード** — `CommonInfraPurityTest`: `common/src/main` のどのファイルも `ec-contracts` へ移したクラス名を参照しない + `common` 側に新しい EC 契約ファイルを禁止。変異: 一ファイルを戻すと失敗。
6. **確認** — 全モジュールの `test` · コンテナ試験(Kafka シリアライズ — `KafkaTrustedPackagesTest` · Avro 往復) · 実習でイメージ一つのローリング。
7. **文書** のガード一覧 · README のモジュール表 · docs/README。

## 4. しないこと

- `common` をさらに細かく(outbox · kafka · security を別 jar に) — 使う側がいつも一緒に使う。必要になった時に。
- 公開ライブラリとして発行 — 再利用の対象はこのリポジトリ内の新サービスなので、同じ Gradle ビルドで足りる。
- サービスコードの EC 結合(例: notification の「注文受付」メールテンプレート)はこの計画の外 — イベント種類 · テンプレートを設定へ出す作業(docs/117 §3)。

## 5. 戻す

ファイル移動と依存追加だけなので、コミットを戻せば終わる。本番への影響なし(形 · 名前が同じ)。
