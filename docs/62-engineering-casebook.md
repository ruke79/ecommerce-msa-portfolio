# 62. 技術事例集 — 問題 · 対応 · 限界、そして参考にした本

> 作成日: 2026-09-27
>
> このリポジトリで直した問題のうち **技術的に重要なもの** を選び、事例ごとに次のことを書きました。
> - 基準にできる **オライリー（O'Reilly）の本1冊**
> - **問題**、**対応した内容**、**限界と改善点**
> - 詳しい根拠ドキュメント
>
> 📖 **本について。** 本は「こうしろと書いてあったからそうした」という意味ではありません。**同じ問題を一般化して説明した参考書** という意味です。
> 章番号は版によって異なるため、番号に確信が持てる本だけ番号を書き、残りはテーマで書きました。
>
> ⚠️ **限界** は、このドキュメントを書いた時点でコードと設定から確認したものです。リポジトリ全体の未解決項目のリストは [docs/54 §10](54-improvements-vs-practice.md) です。
>
> 🕰️ **状態（2026-11-14）** — 事例ごとの「限界」のうち、その後解消したものはその場に 🕰️ で書きました（§3 · §4 · §5 · §6 · §9 · §13 · §14 · §15 · §18 · §20）。今の未解決の作業は [docs/85 §8](85-release-deploy-runbook.md)。

## 目次

| # | 領域 | 事例 | 参考書 |
|---|---|---|---|
| 1 | 決済 | サーバーがブラウザの「決済した」を信じた | *Web Application Security* |
| 2 | 並行性 | 最後の1個を2人が決済した | *Designing Data-Intensive Applications* |
| 3 | メッセージング | レプリカを増やしたらイベントが2回ずつ出た | *Designing Data-Intensive Applications* |
| 4 | メッセージング | 1件の失敗がバッチを止め、再送が在庫を2回減らした | *Kafka: The Definitive Guide* |
| 5 | 分散トランザクション | 決済の後が空っぽだった Saga、そして12秒の遅延 | *Building Microservices* |
| 6 | レジリエンス | 設定したと思っていたタイムアウトが適用されていなかった | *Building Microservices* |
| 7 | 設定 | コンパイルは通るのに起動すると落ちる設定の欠陥29件 | *The Site Reliability Workbook* |
| 8 | 認可 | 身元ヘッダーの偽造と IDOR — クライアントが選んだ値を信じた | *Building Microservices* |
| 9 | ネットワークの信頼 | クラスター内なら誰でも内部 API を呼べた | *Zero Trust Networks* |
| 10 | シークレット | git 履歴に2年間残っていた資格情報 | *Building Secure and Reliable Systems* |
| 11 | 認証 | ソーシャルログイン — 有効にした瞬間に失敗していたはずの Google、そして Kakao・LINE | *Identity and Data Security for Web Development* |
| 12 | スキーマ進化 | ローリングデプロイ中に古いコードと新しいコードが同じ DB・トピックを使う | *Designing Data-Intensive Applications* |
| 13 | デプロイ | テストしたものとデプロイしたものが別のバイナリだった | *Building Microservices* |
| 14 | データ保護 | バックアップはあると信じていたが、復元してみたことがなかった | *Site Reliability Engineering* |
| 15 | 可観測性 | アラートがどこにも届かず、すべてのサービスが自分を `common` と名乗っていた | *Observability Engineering* |
| 16 | テスト | モック（mock）テストは通ったのに、本番で保存・参照が壊れた | *Software Engineering at Google* |
| 17 | フロントエンド | いいねが1から0に — 19桁の id を JS が丸めた | *JavaScript: The Definitive Guide* |
| 18 | データモデル | コンパイルも通りテストも通るのに、データが間違っていた — モデル層の点検 | *Designing Data-Intensive Applications* |
| 19 | イベント · 読み取りモデル | 状態は変わるのに「いつ・なぜ」はログだけだった — 状態変更イベントと読み取りモデル(CQRS) | *Designing Data-Intensive Applications* |
| 20 | 性能 | 実習では 1 秒、本番の 200 万商品では 42 秒 — フィルター検索の件数 | *PostgreSQL: Up and Running* |
| 21 | トランザクション | `@Transactional` が付いているのに一度も効いていなかった — private · `@PostConstruct` · 自己呼び出し | Spring Framework リファレンス(Data Access) |

---

## 1. サーバーがブラウザの「決済した」を信じた

**📖 参考書** — Andrew Hoffman, *Web Application Security*, 2nd ed. (O'Reilly, 2024). クライアントから来た値は信頼境界の外にあるという原則と、ビジネスロジックの欠陥を扱います。

**問題**
- 決済完了リクエストに含まれる決済 id と金額をサーバーがそのまま受け取り、注文を `PAID` に変えていました。
- ログインさえすれば、決済なしで注文を完了できました。
- 同じ決済 id を別の注文に使い回すことも防げていませんでした。

**対応した内容**
- サーバーが決済事業者の API を改めて照会します。状態、金額、通貨を **DB に保存された注文金額** と照合します。
- `(payment_provider, provider_payment_id)` のユニーク制約で決済 id の再利用を防ぎます。
- 設定が空なら決済を拒否します（fail closed）。
- 決済手段を1つのポートとして切り出し、共通ルールを1か所に集めました。手段は PayPal · Stripe · PortOne V1/V2 · 銀行振込 · バーチャル口座です。
- 部分返金は決済事業者側の残高照合（`checksum` / `currentCancellableAmount`）で、同じ返金が2回行われないようにしました。

**限界**
- 実際の API で確認したのは Stripe だけです（本番での決済と返金）。
- PayPal と PortOne はレスポンスフィールドのマッピングがドキュメント基準なので、形が違えば決済確認がすべて拒否されます。fail closed なのでお金が漏れることはありません。
- Stripe Checkout は決済手段が `card` に固定されています。

**改善点**
- 決済事業者のサンドボックスで回る契約テストを CI の受け入れステージに置きます。
- Webhook の再送と順序の入れ替わりを再現するテストを追加します。

→ [docs/35](35-payment-verification.md) · [docs/49](49-payment-providers.md)

---

## 2. 最後の1個を2人が決済した

**📖 参考書** — Martin Kleppmann, *Designing Data-Intensive Applications* (O'Reilly, 2017), 第7章 "Transactions"。書き込みスキュー（write skew）、ファントム、そして「競合の実体化（materializing conflicts）」によってロック対象を作る方法を扱います。

**問題**
- 決済から在庫減算までの間に在庫を押さえておくものがありませんでした。
- 2人が最後の1個を同時に決済すると両方とも成功し、遅いほうは後になって不足と判明しました。
- 減算が足りないと `null` で静かに終わり、注文は `PAID` のままでした。販売数は数量確認の前に増えていました。

**対応した内容**
- **予防:** 注文作成時に30分の **予約行** を作ります。本でいう「競合の実体化」です。
  - 残数は、実物から他の人の有効な予約を引いた値です。
  - すべて確保するか、1つも確保しないかです。SKU をソートしてロックし、デッドロックを避けます。
  - 決済による減算と同じトランザクションで予約を確定します。
  - 期限切れはジョブが解放します。銀行振込は入金期限まで延長します。
- **補償:** それでも足りなければ、SKU ロックのもとである分だけを割り当てます。不足分は同じトランザクションの Outbox で知らせ、order が自動で部分返金します。銀行振込は手動返金に回します。

**限界**
- catalog に届かなければ予約なしで進みます（fail-open）。そのときは補償側に頼ります。
- 予約が期限切れになった後に入ってきた決済とバーチャル口座の入金は、再び不足する可能性があります。

**改善点**
- 予約の期限切れ直前の決済を防ぐか延長するルールを設けます。
- fail-open の回数をメトリクスにしてアラートを出します。 🕰️ 2026-11-21 — 警報 `OrderStockHoldUnavailable`（15 分 3 件、カウンターは起動時に 0 · B-101）。

→ [docs/59](59-stock-reservation.md) · [docs/53](53-restock-and-sold-out.md)

---

## 3. レプリカを増やしたらイベントが2回ずつ出た

**📖 参考書** — *Designing Data-Intensive Applications*, 第11章 "Stream Processing"。二重書き込み（dual writes）の危険と、DB の変更をログとして送り出す方式（CDC）を扱います。

**問題**
- Outbox ポーラーがレプリカごとに同じ行を読んで同じイベントを発行していました。並行トランザクションのテストで再現し、重複は 100% でした。
- 決済の後 `PAID` になるまで約12秒かかっていました。Saga が遅いのではなく、**10秒のポーラーを2回** またいでいました。
- Outbox 行の `created_at` が `Asia/Seoul` でハードコードされていました。この値がパーティションキーなので、月の境目で行が別のパーティションに入っていました。

**対応した内容**
- `FOR UPDATE SKIP LOCKED` で行を先取りします。
- コミット直後にリレーを1回回します。シングルスレッドで、実行中に来たリクエストはまとめます。ポーラーはセーフティネットとして残しました。
- 時刻は UTC に統一し、回帰テストを付けました。

**限界**
- ~~Outbox の月次パーティションは 2027-01 までしか事前に作られておらず、自動で作る仕組みがありません。~~ → ✅ 2026-09-27 にパーティションジョブを入れました（下記）。
- Debezium コネクターの設定はリポジトリにありますが、本番ではポーリングリレーを使っています。

**改善点**
- ✅ **パーティションジョブ**（common `OutboxPartitionAutoConfiguration`）：6 時間ごとに、今月から 3 か月先までの足りないパーティションを作ります。
  - DEFAULT にその月の行がすでに入っていても作れます。空のテーブルを作り、行を移してから `ATTACH` します。そのまま `PARTITION OF` で作ると `updated partition constraint for default partition would be violated` で失敗します。
  - レプリカが複数あっても `pg_advisory_xact_lock` で 1 回だけ作ります。
  - メトリクス `outbox_partition_months_ahead` · `outbox_partition_default_rows` とアラート 3 件を置きました。設定の書き忘れはガード B-70 が捕まえます。
  - ⚠️ 2026-10-12 の点検で **3 件のアラートが一度も鳴り得なかった**ことが分かりました。メトリクスが `@ConditionalOnBean(MeterRegistry)` で条件付けされていましたが、この自動設定がアクチュエータのメトリクス自動設定より先に(アルファベット順)評価され、常に外れていました。さらに `months_ahead` は点検に成功したときの値をそのまま出しており、成功すれば常に 3、失敗すれば最後の値で止まり、一度も成功しなければ NaN でした。今は `MeterBinder` で登録し、残り月数は現在時刻を基準に毎回計算します(ジョブが止まると月ごとに 1 ずつ減る)。`last_success_seconds`(初期値は起動時刻)と指標なし(`absent`)のアラートを加え、`Error` 一回でジョブが永久に止まっていた点も防ぎました(`OutboxPartitionMetricsTest` · `OutboxPartitionMaintainerTest`)。
  - 実際の PostgreSQL 16 で検証しました（`OutboxPartitionMaintainerPostgresTest`）。
- ~~残り：古いパーティションの廃棄（保持ポリシー）は人が行います。~~ → ✅ 2026-11-14 同じジョブが消します — 保持期間（`retentionMonths`、既定 3 か月）より古く、終わっていない行がない月だけ DETACH → DROP、1 行でも残っていればその月は残して警告（[docs/09 §4.6](09-postgresql-partitioning-sharding.md)）。
- トラフィックが増えたら CDC への移行を検討します。

→ [docs/21](21-horizontal-scaling.md) · [docs/56](56-saga-latency.md) · [docs/09](09-postgresql-partitioning-sharding.md)

---

## 4. 1件の失敗がバッチを止め、再送が在庫を2回減らした

**📖 参考書** — Gwen Shapira ほか, *Kafka: The Definitive Guide*, 2nd ed. (O'Reilly, 2021). コンシューマーのオフセットコミット、再処理、厳密に1回（exactly-once）の範囲を扱います。

**問題**
- バッチリスナーで1つのレコードが失敗すると、バッチ全体がリトライされていました。毒入りのメッセージ1つがパーティションを止めていました。
- 再送された `product-update` は在庫をもう一度減らしていました。コンシューマーが冪等ではありませんでした。

**対応した内容**
- `BatchListenerFailedException` で失敗したレコードだけを DLT に隔離します。DLT の蓄積量と lag にアラートをかけました。
- イベント id に `processed_event` 台帳を設け、同じイベントを2回反映しないようにしました。
- トレースコンテキストが Kafka をまたいで引き継がれるようにしました。

**限界**
- 冪等台帳は **catalog と coupon にしか** ありません。他のコンシューマーは状態遷移の条件（すでに PAID なら無視など）に頼っています。
  - 🕰️ 2026-11-14: 台帳は今は 4 つ — catalog · coupon · **cart**（V6 — `cart-empty`）· **order**（V30 — `delivery-status`）、30 日を過ぎた行は `ProcessedEventPurger` が消す（[docs/12 §2](12-dlq-rollout-idempotency-alerts.md)）。それ以外は今も状態遷移の条件。
  - 🕰️ 2026-12-26: 22 のリスナーの全数調査（[docs/21 §3-1](21-horizontal-scaling.md)）— すべてに台帳 · ユニーク制約 · 状態条件 · 絶対値の代入のどれかがある。繰り返される、または失われていた 3 つを直した: `delivery-status` の握りつぶされたロック衝突（イベントを失う）· 返金済みの注文に届いた決済完了の再配信による誤警報 · 検索ログの二重計上（台帳は 5 つ目）。

**改善点**
- 副作用のあるすべてのコンシューマーに台帳か条件付き更新を適用し、それをガードテストで強制します。

→ [docs/11](11-observability-and-kafka-reliability.md) · [docs/12](12-dlq-rollout-idempotency-alerts.md)

---

## 5. 決済の後が空っぽだった Saga、そして12秒の遅延

**📖 参考書** — Sam Newman, *Building Microservices*, 2nd ed. (O'Reilly, 2021), 第6章 "Workflow"。Saga、オーケストレーションとコレオグラフィ、補償トランザクションを扱います。

**問題**
- 注文は `PAID` から先に進めませんでした。配送、購入確定、返品がありませんでした。
- ユーザーのアクセストークンが Saga のメッセージと Outbox 行に載って運ばれていました。

**対応した内容**
- order をオーケストレーターとして Saga をつなぎました: 決済 → 在庫 → 配送（delivery-service）→ 購入確定。
- 補償はクーポン復元、カート復元、部分返金です。
- トークンはすべての Saga メッセージから外し、すでに溜まっていた Outbox 行からも消しました（V15）。
- saga-projection（Kafka Streams）で進行状況を照会できるようにしました。

**限界**
- delivery-service には Outbox がありません。
- `TrackingPoller.poll` は1つのトランザクションの中で外部の配送業者を呼び出します。
  - 🕰️ 2026-10-15（D-M1 · M2）: ポーラーは短いトランザクションで先取り · リース（`delivery.polling.lease-minutes`、10 分）→ 配送業者の呼び出しはトランザクションの外 → 反映は箱ごと。Outbox は今もなく、状態イベントはコミット後に発行 · 失敗はアラート `DeliveryStatusPublishFailed`（D-M4）。

**改善点**
- delivery の発行を Outbox に移します。 🕰️ 2026-11-21 — 完了: `delivery.outbox_event`（V5、月次パーティション）· `DeliveryOutboxRelay`（一つの Pod だけ · ブローカーのエラーならそのまとまりを止めて次の周期 · 永続エラーはその行だけ FAILED）、試験 `DeliveryOutboxPostgresTest`。
- ポーリングを「照会（トランザクション外）→ 反映（短いトランザクション）」に分けます。

→ [docs/25](25-delivery-service-design.md) · [docs/37](37-transaction-boundary-audit.md) · [docs/56](56-saga-latency.md)

---

## 6. 設定したと思っていたタイムアウトが適用されていなかった

**📖 参考書** — *Building Microservices*, 2nd ed., 第12章 "Resiliency"。タイムアウト、リトライ、サーキットブレーカー、バルクヘッドを扱います。

**問題**
- Feign のタイムアウトを設定しましたが、Spring Cloud 4 でプロパティの接頭辞が変わっていたため **一度も適用されていませんでした。** 実際にはデフォルト値（接続10秒 · 読み取り60秒）で動いていました。
- 12個のモジュールのうち9個で、トランザクションの中で外部呼び出しをしていました。

**対応した内容**
- 新しい接頭辞に移し、プロパティが実際にバインドされるかを確認するテスト（`FeignTimeoutBindingTest`）を置きました。
- トランザクション境界を点検して推奨の順序を決め、優先度の高いものからトランザクションの外に移しました。
- 同種の落とし穴（Gateway 4.3 の `spring.cloud.gateway.server.webflux` への移動）もガードテストで防ぎました。

**限界**
- **Feign のサーキットブレーカーが適用されていません**（`spring.cloud.openfeign.circuitbreaker` なし）。ゲートウェイのルートにだけあります。
- `CartService.saveCart` は依然として `@Transactional` の中で Feign を呼んでいます。
  - 🕰️ 2026-10-15: `saveCart` は `NOT_SUPPORTED` — catalog の呼び出しを先に行い、保存だけ短いトランザクションで（order · cart · coupon は `open-in-view: false`、B-87）。Feign のサーキットブレーカーは今もない。

**改善点**
- Feign に Resilience4j のサーキットブレーカーとフォールバックを付けます。
- 残っているトランザクション内の呼び出しを [docs/37](37-transaction-boundary-audit.md) の順序どおりに外します。

→ [docs/37](37-transaction-boundary-audit.md)

---

## 7. コンパイルは通るのに起動すると落ちる設定の欠陥29件

**📖 参考書** — Betsy Beyer ほか, *The Site Reliability Workbook* (O'Reilly, 2018), 第14章 "Configuration Design and Best Practices" と第15章 "Configuration Specifics"。設定もコードと同じように検証すべきだという観点です。

**問題**
- 新しくクローンすると、サービスが1つも起動しませんでした（0 / 8）。例:
  - プロファイルファイル内の `spring.profiles.active`
  - PostgreSQL に MySQL Dialect
  - 原作者の PC のパス（`file:E:/…`）
  - `.p12` を `JKS` と宣言
  - 共有設定の `spring.application.name` のせいで、すべてのサービスが自分を `common` と報告
- テストは設定を読まないので、すべて通っていました。

**対応した内容**
- **設定ガードレールテスト（B-1 ~ B-69）** を作りました。設定ファイル、マニフェスト、コードを読んで、ルール違反をビルドで捕まえます。例:
  - 元に戻せないマイグレーションなのに `ROLLBACK-UNSAFE` の宣言がないもの
  - Feign が呼ぶ内部パスが mTLS のルールにないもの
  - 証明書の更新後の再起動アノテーションがないもの
- ガードごとに **元に戻して失敗するか** を確認しました。

**限界**
- 静的検査なので、実際のクラスターの値（Secret、オーバーレイ）は見られません。
- ルールが1つのファイル（`ConfigurationGuardrailTest`）に集まって大きくなりました。

**改善点**
- デプロイ直前にレンダリングしたマニフェスト（`kustomize build`）を同じルールで検査します。
- ルールを領域ごとのファイルに分けます。

→ [docs/14](14-boot-test-findings.md) · [docs/17](17-testing.md)

---

## 8. 身元ヘッダーの偽造と IDOR — クライアントが選んだ値を信じた

**📖 参考書** — *Building Microservices*, 2nd ed., 第11章 "Security"。ゲートウェイの背後の暗黙の信頼と「混乱した代理人（confused deputy）」問題を扱います。

**問題**
- クライアントが `User-Email` のような身元ヘッダーを直接送ると、サービスがそのまま信じていました。
- 4つのサービスで、リクエスト本文の id と email を使って他人の注文、カート、クーポン、配送先にアクセスできました（IDOR）。
- レートリミットのキーも、クライアントが変えられる `X-Forwarded-For` でした。

**対応した内容**
- ゲートウェイがクライアントの身元ヘッダーを **消し**、検証したトークンから書き直します。
- 身元は `User-Id`（トークンの uid）からだけ得ます。本文の身元フィールドはなくしました。
- 所有権の判定を1か所に集め、「他人のものをリクエストしたら拒否」を回帰テストで固定しました。
- ユーザー列挙を防ぐため、ログイン失敗の文言を1つに統一しました。アカウントロック（5回 / 15分）と 2FA はサーバーが強制します。
- 認証クッキーを `SameSite=Lax` と明示しました。クッキーで身元を運ぶリクエスト（リフレッシュのローテーション、2FA 確認、ログアウト）はすべて POST なので、他サイトから始まったリクエストにはクッキーが載りません。アクセストークンは `Authorization` ヘッダーで運ぶので CSRF の対象ではありません。以前は属性を書かずブラウザの既定値に任せていました（Safari・Firefox は None 扱い）。`Set-Cookie` ヘッダーをテストで固定しました（`CookieSameSiteTest`）。

**限界**
- `SameSite` は **サイト** 単位なので、同じドメインのサブドメインから来るリクエストは防げません。今はサブドメインを別の用途に使っていないので問題ありません。

**改善点**
- サブドメインを増やすことになれば、クッキーを使う POST に `Origin` ヘッダーの検査を加えます。

→ [docs/27](27-security-review.md) · [docs/41](41-api-security-applied.md) · [docs/54 §1](54-improvements-vs-practice.md)

---

## 9. クラスター内なら誰でも内部 API を呼べた

**📖 参考書** — Razi Rais ほか, *Zero Trust Networks*, 2nd ed. (O'Reilly, 2024). ネットワーク上の位置ではなく身元で判定し、ワークロードごとに資格情報を持たせるという原則です。

**問題**
- 内部専用 API は「身元ヘッダーがなければ内部呼び出し」と判定していました。クラスター内の Pod を1つ乗っ取るだけで、すべて呼べました。
- NetworkPolicy は 0 個でした。
- ゲートウェイの自動ルート（`/{SERVICE-ID}/**`）には JWT フィルターがありませんでした。

**対応した内容**
- サービス間の **mTLS** を導入しました。サービスごとに証明書を別々に持たせます（CN = サービス名、cert-manager が90日の寿命で自動更新し、Reloader が再起動）。
- 受け取る側の `InternalCallerFilter` が証明書で呼び出し元を判定します。観察モードで回してみた後、強制モードに切り替えました。
- パスごとの許可リスト（`INTERNAL_AUTH_PATH_RULES`）で「どのサービスがどの内部パスを呼べるか」まで見ます。これも観察段階を経て強制モードに切り替え、Feign・gRPC の呼び出しとルールが合っているかはガード（B-67・B-73）がビルドで照合します。
- NetworkPolicy はデフォルト拒否です。自動ルートは無効にしました。外部公開は Cloudflare Tunnel で行い、インバウンドポートは 0 個です。

**限界**
- サーバー証明書（`tls-keystore`）は依然としてサービス間で共有しており、手で管理しています。
- NetworkPolicy は受信側（ingress）だけで、送信側（egress）のルールがありません。
- Prometheus の収集が TLS 検証を省略しています。
  - 🕰️ 2026-10-20: 本番はクラスター内の `metrics-agent` が CA で検証してノードの Prometheus へ送る（B-95）。省略はローカル開発の `prometheus.yml` だけ。

**改善点**
- サーバー証明書も cert-manager に移し、egress の許可リストと Prometheus の CA 信頼を追加します。

→ [docs/57 §16·§18](57-remaining-priorities.md) · [docs/18](18-certificates.md)

---

## 10. git 履歴に2年間残っていた資格情報

**📖 参考書** — Heather Adkins ほか, *Building Secure and Reliable Systems* (Google/O'Reilly, 2020). シークレット管理、鍵のローテーション、侵害を前提とした復旧設計を扱います。

**問題**
- 公開リポジトリの履歴に AWS キー、Gmail のアプリパスワード、OAuth シークレット、DB パスワード（コネクター JSON 4つ）が残っていました。
- 履歴を消しても、フォーク、PR の参照（`refs/pull/*`）、キャッシュに残ります。

**対応した内容**
- **失効と再発行** を先に行いました。履歴の整理はその後でした。
- 失効の確認は値を比較するのではなく、**実際にログインして通らないかどうか** で行いました（`ops/34`）。
- シークレットは gitignore された Secret でだけ扱います。CI でコミット範囲をシークレットスキャンし、スクリプトは値を出力しないようにしました（長さや接頭辞だけ）。

**限界**
- GitHub Push Protection はリポジトリの設定次第です（コードで強制できません）。
- シークレットが k8s Secret（base64）に平文と同じ形で置かれています。

**改善点**
- Sealed Secrets、SOPS、または外部 KMS に移します。
- 定期的なローテーションを自動化します。

→ [docs/30](30-git-history-secret-exposure.md)

---

## 11. ソーシャルログイン — 有効にした瞬間に失敗していたはずの Google、そして Kakao・LINE

**📖 参考書** — Jonathan LeBlanc · Tim Messerschmidt, *Identity and Data Security for Web Development* (O'Reilly, 2016). OAuth 2.0 と OpenID Connect のフローとトークン検証を扱います。

**問題**
- 最初のコードは、クライアント id とシークレットが `"아이디"` / `"비밀번호"` でハードコードされていて、コールバックアドレスは localhost でした。
- 成功ハンドラーは `"google 12345"` をメールアドレスとして照会していたため、すべてのログインが `user_not_found` で終わっていました。
- それを直した後も、Google は動作しようがありませんでした。
  - Google の登録は `openid` scope なので **OIDC 経路** に進みます。
  - ところが ID トークン検証ライブラリ（`spring-security-oauth2-jose`）がなかったため、OIDC の処理器が登録されていませんでした。
  - OIDC 用のユーザーサービスも設定されていなかったため、アカウント連携のコードが呼ばれませんでした。
  - 本番で Google を有効にしたことがなかったため、表面化しませんでした。

**対応した内容**
- 資格情報のあるプロバイダーだけを登録し、ログイン画面はサーバーが返したリストどおりにボタンを描きます。
- PKCE をすべての登録に適用し、認可リクエストは Redis に保管します（`code_verifier` がブラウザに出ないように）。
- アカウント連携は **検証済みのメールアドレス** でだけ行います。Google は `email_verified`、GitHub は `/user/emails`、Kakao は `is_email_valid` と `is_email_verified` を確認します。
- OIDC 経路（`CustomOidcUserService`）が Spring の ID トークン検証を経た後、OAuth2 経路と **同じ連携ルール** を使います。
- LINE は ID トークンが ES256 なので、登録ごとにアルゴリズムを選びます。
- 2FA のアカウントは、ソーシャルログインの後にも 2FA を経ます（別の鍵で署名した保留トークン）。
- 失敗したら、許可した理由コードだけを持ってログイン画面に戻ります。

**限界**
- Google、Kakao、LINE のいずれも **実際のプロバイダーで最後まで試したことがありません。** 本番の Secret にまだ資格情報がありません。
- LINE はチャネルのメール権限が承認されないとログインできません。

**改善点**
- プロバイダーごとに本番で一度ずつ最後までログインしてみて、受け入れチェックリスト（[docs/34](34-acceptance-checklist.md)）に入れます。
- ソーシャルログインの失敗コード別のメトリクスを置きます。

→ [docs/33 ソーシャルログイン](33-deploy-runbook.md) · [docs/27](27-security-review.md)

---

## 12. ローリングデプロイ中に古いコードと新しいコードが同じ DB・トピックを使う

**📖 参考書** — *Designing Data-Intensive Applications*, 第4章 "Encoding and Evolution"。前方・後方互換性とスキーマ進化（Avro）を扱います。

**問題**
- 身元をメールアドレスから uid に変え、古い決済カラムを消し、決済メッセージのスキーマでフィールドを追加したり削除したりする必要がありました。
- ローリングデプロイ中は、古い Pod と新しい Pod が **同じ DB、同じトピック、同じ API** を同時に使います。一度に変えると、どちらか一方が壊れます。

**対応した内容**
- expand-contract で複数のリリースに分けました（デプロイトレイン R1~R5）。
  - 追加するときは「読み取りは新しいスキーマ、書き込みは古いスキーマ」から始めます。
  - 削除するときは「次のスキーマを先に」デプロイします。
- マイグレーションが自ら止まるようにしました。データガード、Flyway 履歴の時刻ガード、リリースマーカーを置きます。
- 元に戻せないマイグレーションは `ROLLBACK-UNSAFE` と宣言させるようにしました（B-54）。`ops/28` はそれをまたぐロールバックを拒否します。

**限界**
- 決済スキーマ移行の最終段階（C3 / R5）が残っています。古い Avro v1・v2 の履歴があり、`providerOf` の互換コードがそのままです。

**改善点**
- スキーマレジストリの互換性モードを CI で検査します。
- 残りの段階を終えて互換コードを消します。

→ [docs/55](55-zero-downtime-migrations.md) · [docs/20](20-schema-ownership.md)

---

## 13. テストしたものとデプロイしたものが別のバイナリだった

**📖 参考書** — *Building Microservices*, 2nd ed., 第7章 "Build" と第8章 "Deployment"。成果物を一度だけ作り、環境ごとに同じものをデプロイする原則を扱います。

**問題**
- テスト用とデプロイ用のイメージを別々にビルドしていました。
- イメージタグは人が選んだ数字で、デプロイとロールバックは人の記憶に頼っていました。

**対応した内容**
- コミットステージでイメージを **一度だけ** ビルドします（amd64 · arm64、タグ = コミット SHA）。同じイメージで統合 · 受け入れテストを回します。
- デプロイはスクリプト1つ（`ops/28-deploy.sh <環境> <バージョン>`）で行います。
  - イメージの存在を確認し、元に戻せないマイグレーションを検査します。
  - スモークゲートが失敗したら直前のバージョンに自動で戻し、デプロイ履歴を残します。
- パイプラインが緑なら、**人が承認した後に** 本番ノードのセルフホストランナーが同じスクリプトを実行します。
  - 🕰️ 2026-11-14: このリポジトリには本番デプロイ用ランナー（`oci-ampere`）がまだ登録されていない — Actions → deploy はデプロイジョブで止まり、本番デプロイはインスタンスで対象コミットに `git switch --detach` してから同じ `ops/28` を手で回す。

**限界**
- バックエンドが Ampere 1 台に集まっているので、カナリアやブルーグリーンがありません。本番オーバーレイは HPA を適用していません。
- セルフホストランナーは本番の資格情報を持ちます。そのためリポジトリは非公開でなければなりません。

**改善点**
- ノードを 2 台に増やし、トラフィックの一部を新バージョンに送るカナリアを置きます。
- デプロイ後のメトリクス（エラー率 · レイテンシ）で自動判定します。

→ [docs/36](36-deployment-pipeline.md)

---

## 14. バックアップはあると信じていたが、復元してみたことがなかった

**📖 参考書** — Betsy Beyer ほか, *Site Reliability Engineering* (O'Reilly, 2016), 第26章 "Data Integrity: What You Read Is What You Wrote"。「必要なのはバックアップではなく復元である」という観点です。

**問題**
- バックアップがなく、設計ドキュメントもありませんでした。
- バックアップスクリプトを作った後も cron が設定されていませんでした。

**対応した内容**
- データの等級ごとに RPO / RTO を決めました。
- PostgreSQL の PITR と MongoDB のバックアップを置き、**実際に `DROP TABLE` を実行した後、ポイントインタイムリカバリで戻して** 検証しました。
- バックアップの CronJob と週次の復元訓練ジョブを作りました。

**限界**
- バックアップがクラスター内の PVC にあります。クラスターが消えればバックアップも消えます。
- `postgres-backup` と `restore-drill` はデフォルト値が `suspend: true` なので、環境ごとに人が有効にしなければなりません。
  - 🕰️ 2026-11-14: 本番は 2026-10-13 に有効化（`ACTION=cronjobs ./ops/29` — 毎日 03:00 UTC · 月曜の復元訓練）。ノード外の保管は別の機械が取りに来る方式。最終成功時刻のアラート `PostgresBackupStale` · `PostgresBackupMetricMissing` は 2026-10-24 から動く（B-106、[docs/22 §2](22-alerting-and-backup-automation.md)）。

**改善点**（このリポジトリで最も後回しにした項目です）
- オブジェクトストレージに送ります。
- 最後に成功したバックアップの時刻にアラートをかけます。

→ [docs/15](15-backup-and-dr.md) · [docs/22](22-alerting-and-backup-automation.md)

---

## 15. アラートがどこにも届かず、すべてのサービスが自分を `common` と名乗っていた

**📖 参考書** — Charity Majors ほか, *Observability Engineering* (O'Reilly, 2022). トレースとログの相関、そして「アラートが実際に届くか」を扱います。

**問題**
- Alertmanager の受信チャンネルがプレースホルダーだったため、アラートが **どこにも届いていませんでした。**
- 共有設定の `spring.application.name` のせいで、すべてのサービスが自分を `common` と報告し、分散トレーシングが無力でした。
- SMS のログ送信器が **携帯電話の認証番号を平文で** 本番ログに残していました。
- トレース（Zipkin）には、ゲートウェイ · Feign のスパンの **URL クエリ（OAuth の `code` · 認証リンクの `token`）がそのまま** 保存されていました。

**対応した内容**
- アラートは「受け付けられた」ではなく「届けられた」をメトリクスで確認します（`ops/17`）。
- サービス名を正しました。Kafka をまたいでもトレースが引き継がれるようにし、Loki に集めたログの traceId からトレースへ行き来できるようにしました。
- トレースを OpenTelemetry デモの構成（OTLP → Collector → Jaeger · span_metrics）に移しました。Collector が **保存前に** クエリ · JWT · メールをマスクし、トレースから RED メトリクスを作り、レイテンシグラフの点（exemplar）からそのトレースへ飛べます。サービスのコードはベンダー中立 API だけを使っていたので変わっていません（[docs/63](63-opentelemetry.md)）。
- サンプリングは Collector がトレースの終了 **後に** 行います（テールサンプリング）— エラー · 遅いリクエスト · 注文/決済/配送はすべて、残りは 10%。RED メトリクスはサンプリングの **前** で数えるので、比率に関係なく正確です。トレースはファイル（badger）に 7 日残ります。
- マスキングは呼び出し側の裁量ではなく **出力段階** で行います。認証番号はログに残しません。

**限界**
- サンプリング決定（30 秒）の後に起きた非同期エラーはトレースに残りません（ログ · メトリクスには残ります）。
- トレースの保存（badger）とテールサンプリングは Collector が Ampere 1 台にあることを前提にしています。
- ログベースの ERROR 急増アラートがありません。 🕰️ 2026-11-21 — Loki `ErrorLogSurge`（5 分 20 行超 · 平常の 3 倍、基準はバックテスト — docs/99）、ルールファイルがすべて読まれるかは `LokiRulesLoadTest`。
  - 🕰️ 2026-11-14: テールサンプリングのエラー · 遅いトレースのポリシーには今は上限がある（B-102 — 200 · 100 スパン/秒）。SLO 消費率アラート 4 つ（`SloErrorBudgetBurnFast` など）ができた（[docs/91](91-slo-and-capacity.md)）。ERROR 急増アラートは今もない。
- 可観測性スタックがノードの compose で動いています。

**改善点**
- ノードが増えたら、トレース id ベースの loadbalancing エクスポーター + OpenSearch/ClickHouse 保存に移します。
- SLO ベースのアラート（エラーバジェットの消費率）に移行します。

→ [docs/11](11-observability-and-kafka-reliability.md) · [docs/22](22-alerting-and-backup-automation.md) · [docs/51](51-logging.md) · [docs/63](63-opentelemetry.md)

---

## 16. モック（mock）テストは通ったのに、本番で保存・参照が壊れた

**📖 参考書** — Titus Winters ほか, *Software Engineering at Google* (O'Reilly, 2020), 第13章 "Test Doubles"。「可能なら実際の実装を、次にフェイクを」という原則です。

**問題**
- **カートが保存されていませんでした。** 新しい行を `merge` で付けていましたが、PERSIST cascade は `merge` には適用されません。
- **レビューは保存されるのに読めませんでした。** エンティティにデフォルトコンストラクタがありませんでした。
- どちらもリポジトリをモックに置き換えたテストでは通っていました。

**対応した内容**
- リクエストごとに別のトランザクションを開き、次のリクエストで読み直す **実際の JPA テスト**（H2）を追加しました。
- デフォルトコンストラクタはガード（B-69）で強制します。
- 新サービスのチェックリストに「実際の DB で回る JPA テストを1つ以上」を入れました。

**限界**
- H2 は PostgreSQL ではありません。部分インデックス、`SKIP LOCKED`、jsonb のような方言の違いは、Testcontainers の統合テスト（CI）でしか捕まりません。

**改善点**
- リポジトリ層のテストを Testcontainers の PostgreSQL に移します。速度のために実行周期を分けます。

→ [docs/61 §1](61-adding-a-service.md) · [docs/17](17-testing.md)

---

## 17. いいねが1から0に — 19桁の id を JS が丸めた

**📖 参考書** — David Flanagan, *JavaScript: The Definitive Guide*, 7th ed. (O'Reilly, 2020), 第3章 "Types, Values, and Variables"。JS の数値は IEEE 754 倍精度なので、2^53 を超える整数は正確に表現されません。

**問題**
- レビューの id は TSID（18~19桁の `Long`）です。JSON の数値として送り出すと、ブラウザが末尾の桁を丸めていました。
- そのため、いいねのリクエストが **存在しない id** に送られ、画面の 1 が 0 に戻っていました。

**対応した内容**
- ブラウザに送る TSID は `ToStringSerializer` で文字列として送ります。
- 新サービスのチェックリストにルールとして入れました。

**限界**
- すべてのレスポンス DTO を全数調査したわけではありません。

**改善点**
- `Long` の id フィールドを持つレスポンス DTO を探し、文字列シリアライズを強制するガードを置きます（TSID の全数作業）。

→ [docs/61 §1-11](61-adding-a-service.md)

---

## 18. コンパイルも通りテストも通るのに、データが間違っていた — モデル層の点検

**📖 参考書** — Martin Kleppmann, *Designing Data-Intensive Applications* (O'Reilly, 2017), 第7章 "Transactions"。読んで・直して・書く 2 つのトランザクションの間で起きる **更新の消失（lost update）** と、それをアトミックな書き込み・条件付き更新で防ぐ話です。

**問題** — モデル（エンティティ）フォルダをサービスごとに読み直すと、エラーを出さずに **間違ったデータ** を作る欠陥が出てきました。
- **会員登録が DB で拒否されていました。** `User` の手書きコンストラクタが `@Builder.Default` の初期値（ランクなど）を飛ばし、NOT NULL に違反していました。Lombok は初期値をビルダーとデフォルトコンストラクタにしか移しません。
- **クーポンが「使用済み」にならず、再利用できました。** 決済応答のコンシューマーがヘッダー条件に引っかかり、状態変更まで届いていませんでした。
- **`BaseEntity` の `@Data`** が equals を監査フィールドで作り、同じ瞬間に作った詳細行が `Set` の中で 1 つにまとめられていました。
- **商品 Q&A が保存されず**（cascade が MERGE のみ）、**バリエーション登録は常に 500** でした（orphanRemoval のコレクションを丸ごと差し替え）。
- **既定の配送先の変更** が部分ユニークインデックスに引っかかり（Hibernate の flush 順序）、**期限切れトークンの掃除** は `Date` を `Instant` フィールドに渡して拒否され、**長いレビュー** は B-tree の行上限（2,704 バイト）を超えていました。
- **相談の担当割り当てが消えていました。** 顧客のメッセージがスレッドを読んだ後に担当者が条件付き UPDATE で引き受けると、メッセージ側のコミットが **全列** を読んだ時点の値（待機中・担当者なし）で書き戻していました。チャットの時刻は UTC の JVM で 9 時間早く、相談の本文がログに残っていました。
- 3 行目以降は **H2・モックのテストでは再現しませんでした。**

**対応した内容**
- コンストラクタは `this()` から始め、エンティティは `@Getter @Setter`（識別子による同値性）、コレクションは中身だけを入れ替え（`clear + addAll`）、cascade は `{PERSIST, MERGE}`。
- 割引価格は `common` の `Discount` 1 つで計算します。決済・返金の時刻はエンティティ自身が記録します。
- `SupportThread` に `@DynamicUpdate` — 変更した列だけを書きます。割り当て自体は元から条件付き UPDATE なので、同時割り当ては既に防げていました。
- **ガード** `EntityLombokGuardTest`（common）— 全サービスでエンティティの `@Data` を禁止し、`@Builder.Default` を持つエンティティのコンストラクタが `this()` から始まるかを確認します。
- 再現は **実際の PostgreSQL**（Testcontainers）で行いました。修正を元に戻すと失敗することを確認しています（`expected ACTIVE but was WAITING`、重複キー、`index row size 6024 exceeds … 2704` など）。

**2 次 — スキーマ変更・データ移行が必要で後回しにしたもの**(マイグレーションはすべて実際の PostgreSQL・MongoDB で確認)
- **カートがユーザーごとに二つ** — 初回の追加が同時に来ると両方が作り、以後そのユーザーのカート取得が常に例外でした。cart V5 が最新の一つにまとめ(無い行だけ移す)`user_id` をユニークに、作成は `INSERT … ON CONFLICT DO NOTHING`。行は SKU の**一覧上の位置**ではなく**色 id** でバリエーションを探します。
- **退会会員の名前が復活** — user-updated と user-deleted は別トピックで同時に処理されます。イベント処理は会員行を `SELECT … FOR UPDATE` で読みます。
- **チャット参加の重複** — chat V9 (ルーム, 会員)ユニーク + `ON CONFLICT DO NOTHING`。
- **会話のインデックス** — クエリと**同じ collation**(numericOrdering)の `{roomId, _id:-1}`。起動中の自動作成は大きなコレクションで起動を止めるので、バックグラウンドで作ります(explain で IXSCAN を確認)。
- **旧メッセージ時刻 +9 時間** — 修正版が最初に起動した時刻を基準として Mongo に一度記録し、それより前の文書を移しながら `tzFixed` を付けます(何度実行しても同じ)。ローリング中に旧 Pod が書いた文書は 15 分後の 2 回目の実行が拾います。
- **お知らせ本文がラージオブジェクト** — `@Lob` のせいで列には OID の番号だけ(実測 `16698`)、編集のたびにラージオブジェクトが捨てられていました。catalog V18 が本文へ移して解放します(**ROLLBACK-UNSAFE** — このデプロイでは自動ロールバックが無効になります)。
- **EAGER** — リポジトリ全体で最後の二つの to-one(商品 ↔ 下位カテゴリの連結)を LAZY + `@BatchSize` に。実測: 一覧の SQL は EAGER 6、LAZY のみ 11、LAZY + バッチ 7。
- **注文 ↔ 配送先の二重外部キー** — 注文 → 住所の一方向(order V25、expand)。**「税金 無料」表示** — 常に 0 の `taxPrice` を削除し「税込み」。**決済検索のインデックス** — pay V7 `tracking_id`。
- 整理: Redis のルームのコピー・Alarm エンティティ・`CouponStatus.EXPIRED`・全文コメントの `OrderService_RedisTemplate`。(`OrderCacheService` はデッドコードでは**ありませんでした** — 1 次点検の誤判断。)
- **ガード** `EntityMappingGuardTest`(common)— to-one は `fetch = LAZY`、`@Lob` 禁止。

**限界**
- ~~**次のリリース(contract)**: `order_address.order_id` とその外部キー・インデックス、`orders.tax_price` 列を削除します — 今回のバージョンが安定してから(ロールバックした旧イメージはその列を使います)。~~ → ✅ order V29（ROLLBACK-UNSAFE）、本番適用 2026-11-03 `7ef62043a98f`（[docs/85 §8-2](85-release-deploy-runbook.md)）。
- Redis の旧ルームハッシュは残っています — `DEL CHAT_ROOM` で消して構いません。
- お知らせの V18 は元に戻せません — 旧イメージは本文を OID として読もうとして失敗します。

**改善点**
- 読んで・直して・書くエンティティに `@Version`（楽観ロック）を置きます。`@DynamicUpdate` が防ぐのは **別の列** 同士の上書きだけです。 — 🕰️ 2026-12-27 入れました: 相談スレッド(chat V10)と通知設定(notification V13)。実 PostgreSQL で再現したのは三つ — 顧客が終了した相談を、その間の返却が待機列に戻す · 終了した相談に「返信が必要」が点く · 削除した電話番号が設定変更の全列 UPDATE で復活する。衝突は 409 で答え(共通ハンドラー)、相談メッセージは新しいトランザクションで三回まで見直します(顧客と相談員が同時に書いたというだけでメッセージを失わないように)。割り当て(`claim`)は条件付き UPDATE のまま — バージョンは上げません。
- リポジトリ層のテストを Testcontainers の PostgreSQL に移します（§16 と同じ結論）。

→ [docs/17](17-testing.md) · §16

---

## 19. 状態は変わるのに「いつ・なぜ」はログだけだった — 状態変更イベントと読み取りモデル(CQRS)

**📖 参考書** — Martin Kleppmann, *Designing Data-Intensive Applications* (O'Reilly, 2017), 11 章 "Stream Processing"。変更イベントのストリームから派生データ(読み取りモデル)を作る話と、イベントソーシング・CQRS をどこまで取り入れるかの話です。

**問題**
- 「イベントソーシング・CQRS は適用されているか」を点検しました。CQRS は二箇所(決済サーガのプロジェクション、ES 検索)に部分的に、イベントソーシングは無し。
- 注文状態は十箇所がそれぞれ `setOrderStatus` で上書きしていました。**いつ・何が**変えたかは三つの時刻(`paidCreatedAt` など)とログだけで、キャンセル・返金・配送キャンセルで戻った履歴はどこにもありませんでした。
- サーガのプロジェクションは決済リクエスト・レスポンスしか知らず「決済の後」を見せられず、ゲートウェイのルートが無く画面から使えませんでした。

**対処**
- 状態変更を `OrderStatusChanger` 一箇所に集め、**同じトランザクション**でアウトボックス行(`order-status`)を残します。既存の決済アウトボックス・リレーをそのまま使います。同じ状態への「変更」はイベントではありません。
- saga-projection が `order-status` を畳み込んで**注文進行タイムライン**(新レコード・新ストア・コンパクショントピック `order-timeline`)を作ります。サーガ状態のレコードを変えなかったのはスキーマ進化(旧フィンガープリント)を避けるための選択です。
- 畳み込み規則: eventId(アウトボックス行 id)で再発行を弾き、順序は到着ではなく**発生時刻**、上限 50。
- ゲートウェイのルート(JwtAuthorization) + 所有権 — **他人の注文は 404**。画面は注文詳細に「進行の記録」を描き、読み取りモデルが答えなければ(404・503)静かに隠します。
- **ガード** B-78 — `.setOrderStatus(`・`.markPaid(` を変更器の外で見つけたらビルドが赤くなります。B-38 は状態トピック二つを見ます。

**限界**
- イベントソーシングは依然として違います — 真実は order の DB、イベントは通知です。この規模ではそれが正しいと判断しました。
- ローリング中に**旧**リレーが新しい行を FAILED にすることがあります(未知のタイプ)。失うのは読み取りモデルの項目で、UPDATE 一行で蘇ります(docs/76 §3-2)。原則は二リリースです。
- 注文一覧(複数注文)の照会はまだ書き込みモデルです。

**改善点**
- 通知サービスが `order-status` を直接購読します。
- 顧客 id キーの二つ目のストアで「自分の注文の進行」一覧を作ります。

→ [docs/76](76-order-status-read-model.md)・[docs/77](77-event-sourcing-decision.md)(イベントソーシングを取り入れなかった理由と設計)・[docs/74](74-feature-flags.md)・§5

---

## 20. 実習では 1 秒、本番の 200 万商品では 42 秒 — フィルター検索の件数

**📖 参考書** — Regina Obe, Leo Hsu, *PostgreSQL: Up and Running*, 3rd ed. (O'Reilly, 2017), 9 章 "Query Performance Tuning"。`EXPLAIN (ANALYZE, BUFFERS)` で実際の行数 · 繰り返し回数 · 読んだブロックを見て、計画ではなく**照会の形**を直す話です。

**問題**
- 本番画面 `/browse?category=16&price=4_` が「読み込めませんでした」でした(2026-10-25)。価格の下限が 1 でも 4 でも 5.3 秒で 503、ログは `57014 canceling statement` — 検索の上限 5 秒に掛かっていました。
- 本番 DB には商品が **200 万**(カテゴリ 16 に 55,395 · SKU 340 万 · サイズ行 600 万 — デモデータ)ありました。文書は「本番の商品数なら 1 秒以内」と書いていました — 前提が違っていました。
- 同じ形の `EXPLAIN ANALYZE`: 遅いのは一覧ではなく**件数**でした。商品ごとに「合うサイズ行があるか」(EXISTS — SKU インデックス → サイズインデックス)を **55,395 回**、1 回 2.3ms(ランダム読み 11 万ブロック)— 42.9 秒。インデックスは正しく使われ(統計も正確)、仕事そのものが大きかったのです。一覧の 10 件は新しい順に走査して合う 10 件が見つかり次第止まるので速い。

**対応した内容**
- 価格 · 色 · サイズの条件があれば件数を最後まで数えず、**1 ページ + 1 件**だけ取ります — まだあれば `totalProducts` = 受け取った数 + 1(下限)、最後のページは正確な数。
- 画面がその数を何に使うかから見ました — 表示せず、無限スクロールの「まだあるか」(受け取った数 < total)にだけ使います。だから画面は変えていません。フィルターがない検索は従来どおり正確に数えます(インデックスだけの件数)。
  - 🕰️ 2026-10-26（`d837605d7902`）: サブカテゴリだけを選んだ検索も正確な件数が 5 秒を超えて常に 503 だった — 今は**どの検索も**件数を数えない（1 ページ + 1）。下限 > 上限 · 別カテゴリのサブカテゴリは DB に問い合わせず 0 件。
- 本物の PostgreSQL に 7 万件のカテゴリを入れたテスト — 1 ページ 11 · 2 ページ 21 · 最後のページ 70,000。従来どおり数えると 70,000 で失敗します。

**限界**
- 合うものがごく少ない条件(カテゴリの大半より高い下限)は一覧も最後まで走査します — やはり 503 です。
- 正確な「N 件」を画面に出したくなったら、この方式は合いません。

**改善できる点**
- 商品ごとに画面価格の範囲(常時割引 · 企画展を反映)を前もって持つ列 — 割引が変わるたびに更新が要り、仕事が大きい。
- 測定用のデータ規模を本番と合わせる — 実習の 100 万 · 1,000 万の測定(docs/83)はありましたが、本番 DB の実際の規模を確かめていませんでした。

→ [docs/83 §2.8](83-load-test.md) · `SearchSkuFilterScaleTest`

---

## 21. `@Transactional` が付いているのに一度も効いていなかった — private · `@PostConstruct` · 自己呼び出し

**📖 参考** — Spring Framework リファレンス、Data Access › Transaction Management ›「Using `@Transactional`」。プロキシ方式では **外からプロキシを通って入った呼び出しだけ** を横取りするという注意(自己呼び出し · 初期化コールバック)を、そのままコード全体に当ててみました。

**問題**
- 2026-11-03、九つのサービスの `@Transactional` **312 か所** を JavaParser ですべて読みました(2026-10-25 に package-private の `@Transactional` が Spring 6 の CGLIB で動くことは確認済みで、残りはプロキシがまったく届かない場所でした)。
- **private 6 か所**(cart の `getCartByUserId`、order の `OrderSaga` 五つ)— プロキシが横取りできません。**`@PostConstruct` 1 か所**(catalog の商品キャッシュのウォームアップ)— プロキシができる前に対象オブジェクトで直接呼ばれます。**受け側の設定を飛ばした自己呼び出し 9 か所** — 呼ぶ側にトランザクションがない、または NOT_SUPPORTED なのに、同じクラスの `@Transactional` メソッドを `foo()` で呼んでその設定が無視されていました(catalog 起動時の企画展割引の読み込み、coupon のクーポン一覧 · 見積もりの対象照会、pay のアウトボックス状態更新、cart のチェックアウト照会)。
- データが狂った所はありませんでした — どれもリポジトリ呼び出し一つ(自分のトランザクションで動く)か、書き込みがすでに TransactionTemplate · 入口のトランザクションの中でした。危険は **読む人がトランザクションがあると信じること** です: そのメソッドに書き込みを一つ足すと原子性がないのに、コードはあるように見えます。

**対処した内容**
- 効果のなかったアノテーションは消し、「トランザクションは呼ぶ側のもの」と書きました(private 六つ、ウォームアップ — 開いていたらかえってコネクション一つをずっと握っていた、coupon の内側の照会三つ)。
- トランザクションが必要な場所は **効く所へ** 移しました: catalog の `EventPricing.loadOnStartup` は読み取り専用の TransactionTemplate、coupon の `getCouponsNotUsed`(コントローラーが呼ぶ入口)に `readOnly`、pay の `updateOutboxStatus`(プロキシのメソッド参照で呼ばれる)に `@Transactional`。
- ガード **B-108**(`TransactionalProxyGuardTest`)— 全サービスのソースを解析し、① private · static · final ② `@PostConstruct` ③ 呼ぶ側にトランザクションがない、または受け側が別の伝播(REQUIRES_NEW など)を望む自己呼び出しを防ぎます。TransactionTemplate(`execute` · `inTransaction`)に渡したラムダ内の呼び出しと、単に参加する場合(readOnly の違いだけ)は止めません。直す前のコードで流すと上の 16 か所をそのまま見つけます。

**限界**
- 同じクラスの中だけを見ます — 別の Bean を経由する呼び出し、`self` 注入、継承で入ってくる場合は見ません。
- 名前 · 引数の数でメソッドを合わせます(型までは見ない)— 同名 · 同じ引数の数のオーバーロードがあれば最初のものとみなします。

**改善点**
- 呼ぶ側がすでにトランザクションの中にいる自己呼び出し(同じ設定 28 か所 · 受け側が readOnly だけ違う 11 か所 — 参加すると readOnly は無視される)はそのままにしました — 害はありませんが同じ誤解を招きうるので、そのクラスを直すときに一緒に整理します。

→ `TransactionalProxyGuardTest`(B-108) · `EventPricingTest.startupLoadRunsInReadOnlyTransaction`

---

## 22. デプロイ前の点検が嘘をついた — 暗黙の文脈(search_path · `$0/..`)が答えを決める

**📖 参考** — Regina Obe, Leo Hsu, *PostgreSQL: Up and Running*、Schemas · `search_path`。「表名だけを書くとどのスキーマを読むかは**接続したロール**が決める」という説明をデプロイ前の点検ツールに当ててみました。

**問題**
- `ops/32-db-migration.sh` は Flyway の履歴を `select … from flyway_schema_history` で読んでいました — スキーマを書かず `search_path` に任せていたのです。クエリは Pod の中で **postgres スーパーユーザー**として走るので `search_path` は `"$user", public`、`postgres` スキーマは無いため常に **public** を読んでいました。
- catalog は 2026-10-21 から `spring.flyway.default-schema: product` です(空の DB の二回目の起動が V1 からすべて再実行していた事故のため — [docs/83 §2.8](83-load-test.md))。したがって本当の履歴は `product` にあり、`public` にはそれ以前の古い記録(V5)が残っています。
- 結果: 本番で `./ops/32 summary` が catalog を**「適用 5 · リポジトリ 24 · 待ち 19 件」**、`pending` が**「V6 から全部適用される」**と言いました。デプロイ前に「このデプロイが DB を何に変えるか」を問う場所が嘘をついたのです — 無い危険を見てデプロイを止めるか、古い記録のチェックサムで `drift` が見当違いのファイルを指します。`repair` はもっと悪く、修飾しない `DELETE` は**別のスキーマの行**を消します。
- 同じ日に同じ種類をもう一度踏みました。`ops/62-secrets-sops.sh` を `/tmp` にコピーして回すと `cd "$(dirname "$0")/.."` がルートを `/` と決め、`.sops.yaml` を `/` に書き(`sudo` だったので成功しました)、リポジトリには何も生まれませんでした。平文 · 例のファイルもすべて `/` で探し「平文が無い」と言いました。

**対処**
- service の履歴スキーマを**設定から読みます**: `flyway_schema_of()` が `application-local.yml` → `application.yml` の順で `spring.flyway.default-schema` を探し(無ければ `public`)、`hist_of()` が修飾した名前を作ります。設定に書かれたものを読むので二重管理になりません — DB 名を jdbc URL から読むのと同じ原則です。
- `summary` · `info` · `pending` · `drift` · `repair` の**すべての**クエリを修飾しました。`repair` の `DELETE` も同じです。
- 同じ DB の**別の**スキーマに履歴表がもう一つあれば知らせます(`information_schema.tables`) — 本番 productdb の `public` 版のように古い記録が残っている場合です。消しません: 消す理由が無く、消す方が危険です。
- 同じ点検でもう一つ出ました: catalog が `適用 25 · リポジトリ 24` でした。本番 catalog は 2026-09-11 に Flyway **baseline** で始まり `V0 << Flyway Baseline >>` 行があるのに、それも数えて「適用済みマイグレーション」の基準が二つ(履歴の行数 vs リポジトリのファイル数)になっていました。baseline 行は数えず「この DB は baseline から始まった」と別に知らせます(チェックサムが無いので `drift` は元々スキップします)。
- テスト `DbMigrationScriptTest` 7 — 偽 `kubectl` の psql が **`search_path` を真似します**(修飾しない名前 = public 版)。productdb に `product` 24 行 + baseline 1 行 · `public` 5 行を置き、修飾を戻すと本番で見た「待ち 19 件」·「V6 から」が、baseline 除外を戻すと `適用 25` がそのまま返ります。最後のテストはソースに修飾の無い `from flyway_schema_history` が残っていないかを見ます。

**限界**
- `default-schema` を yml から文字として読みます — 環境変数で渡すと(`SPRING_FLYWAY_DEFAULT_SCHEMA`)見えません。いまのマニフェストにその変数はありません。
- `spring.flyway.schemas`(リストの最初の項目が既定スキーマになる場合)は見ません — このリポジトリでは使っていません。

**教訓** — ツールが「いまの状態」を問うなら、その答えを決める文脈は**ツールが握る**べきです。接続したロールが決める `search_path`、スクリプトの位置が決める作業ディレクトリのような暗黙のものに任せると、答えが間違っているのではなく**別の問いに答えている**ことになり、気づきにくくなります。デプロイ前の点検のように「何も無い」が正常な場所ではなおさらです。

→ `DbMigrationScriptTest` · `ops/32-db-migration.sh` の `flyway_schema_of` · `hist_of`

---

## 23. 同じ教訓を二度学べなかった — ポッドの中の錠、そして入れ子文書を数えた `docs.count`

**📖 参考** — Martin Kleppmann, *Designing Data-Intensive Applications*、8 章の分散ロックの節。「プロセス内の錠は、プロセスが二つあれば錠ではない」をこのリポジトリの二つのバッチに当ててみました。

**問題**
- 2026-11-20 の実習（商品 1,000 万）で全体再索引（`POST /api/products/sync`）を二度呼びました。重複実行の防止はコントローラーの `AtomicBoolean` 一つで、catalog のレプリカが **2 個**のため、ゲートウェイが別のポッドへ送った二度目の要求はそのまま通りました — ジョブ二つが **21 時間**一緒に走りました。
- そのコントローラーのコメントは既にその危険を書いていました: リーダー Bean がすべて `@StepScope` のないシングルトンなので「同じジョブが同時に二つ走ると**同じリーダーのインスタンス**を分けて読む」。さらに悪いことに、**同じ欠陥は一括インポートでは既に直っていました**（`ProductImportService` の `🐛 以前は AtomicBoolean だけでレプリカ 2 個…` → `ImportLock`、Redis）。教訓が一つの経路にだけ適用され、隣には移されていませんでした。
- 診断しながら私も間違えました。`_cat/indices` の `docs.count` が商品 1,000 万に対し **37,003,969** だったので「重複を 3.7 倍書いている」と読みました。違います — `ProductDocument` の `skus` · `subcategories` が `FieldType.Nested` で、**入れ子のオブジェクトは Lucene 文書として別に数えられます**: 10,000,000（親）＋ 17,003,969（SKU）＋ 10,000,000（下位分類）= 37,003,969 でぴたりと一致しました。親だけ数える `_count` は 10,000,000 でした。索引は正常でした。

**対処**
- `ReindexLock`（Redis `SET NX PX`、キー `catalog:product-reindex:lock`）— `ImportLock` と同じ構造。違いはリースが長いこと（既定 12 時間、`catalog.reindex.lock-lease`）: 再索引は商品 1,000 万 · SKU 1,700 万 · サイズ 3,000 万で数時間走ります。
- Redis に届かなければ**拒否**します（503）。防げないことを知らずに二つ目のジョブを立てる方が悪いからです。
- テスト: `ReindexLockTest`（二つのポッドの Bean が同じキーを使う · 取れなければ解放しない · インポートとは別のキー · リースは設定）· `ReindexGuardTest`（409 でジョブを立てない · Redis 故障なら 503 · 202 の後、終われば解放）。
- 運用の勘所: 検索が読むのは別名 `product-alias` **一つ**だけです（他の索引はバッチが書くが読むコードがない）。だからジョブが後段で止まって別名を切り替えられなくても、完成した商品索引に別名を手で付ければ検索はすぐ立ちます（`POST /_aliases`）— 数時間を回し直す必要はありませんでした。

**限界**
- ポッドが錠を持ったまま死ぬと、リース（12 時間）まで次の再索引が塞がれます。待たないならそのキーを消します（`DEL catalog:product-reindex:lock`）。リースを短くして更新する方が定石ですが、再索引は一日に何度も走るものではないので単純さを選びました。
- 錠は「二つのジョブが同時に走ること」だけを防ぎます。すでに乱れた索引は直しません — そのときは書きかけの索引を消して回し直します（別名を最後に切り替える設計なので削除が安全です）。

**教訓** — 同じ欠陥を直したなら、**同じ形の別の経路も一緒に見る**こと。そして数に驚いたときは、その数の**定義**を先に確かめること: ここでは計算がぴたりと合うことが「重複ではない」の証拠でした。

→ `ReindexLockTest` · `ReindexGuardTest` · `catalog-service` の `ReindexLock` · `ImportLock`

---

## 24. 注釈は「多くても数千件」と書いていたが、コードに上限はなかった — メモリに置く参照用データ

企画展の割引は DB の常時割引を上書きせず、**参照するときに重ねる**(上書きすると企画展が終わる
ときの復元が、その間の管理者の修正を消してしまう)。そこで進行中の割引をメモリに置き、1 分ごとに
入れ替えていた。クラス注釈にはこう書いてあった — 「進行中の企画展の対象は多くても数千件なので
全部メモリに置く」。

その一文は**仮定であって、強制された不変条件ではなかった。** 企画展は商品を一つずつ指定することも、
カテゴリをまるごと指定することもできる。カテゴリ指定は参照時に商品へ展開していた(そうしないと
企画展が始まった後に登録された商品が割引を受けない)が、その展開に上限がなかった。管理者が
カテゴリを一つ企画展に入れる**一度の保存**で、マップはそのカテゴリの商品数になる。本番の商品は
200 万件を超え、一つのカテゴリに 5 万件を超えるものもある。

本番の数値は静かだった — だから先送りせず、**状況を作って再現した**。catalog Pod と
同じ `-Xmx512m`(limits 1024Mi × `MaxRAMPercentage=50`)で更新経路を行単位に真似て測ると:

| | 対象 2,000,000 件 |
|---|---|
| 平常時の一組(`Map.copyOf` の結果) | 78MB |
| 更新の一瞬のピーク | **334MB — ヒープの 65%** |
| `before.equals(after)`(変化がなくても) | 52ms · 毎分 · Pod ごと |
| 毎分 DB から来る行 | 2,000,000 |

ピークが大きいのはマップ一つの大きさではなく、**入れ替えの瞬間に四組が同時に生きている**からだ —
前の組 · クエリの行リスト · 新しく作る HashMap · `Map.copyOf` の不変コピー。しかも Hibernate ·
コネクションプール · リクエスト処理のない空の JVM での値である。

レビューではこのマップを Redis に移す案が出た。しかし前提が違った — マップが持つのは商品数では
なく**企画展の対象数**であり、危険は着実な成長ではなく一度の保存だ。さらに Redis に移せば客が商品を
見るたびにネットワークホップが一つ増え(測ったばかりのスループットの天井に直に当たる)、キャッシュ
無効化に pub/sub が要るためガード B-124 に抵触する。

**答えはすでにコードの中にあった。** 検索の価格フィルターは以前から、展開前の規則(商品指定が数千個 ·
カテゴリが数個)を使って SQL 側で同じ割引を計算していた — 展開したマップは SQL に載せられなかった
からだ。つまり「展開せずに率を選ぶ道」が片方の経路にだけ既にあった。そこで展開をやめ、率の決定を
その規則一か所(`Rules.rateOf(productId, categoryId)`)に集めた。参照経路はどのみち商品のカテゴリを
知っている(`Product.category` は `nullable=false`)。

| | 修正前 | 修正後 |
|---|---|---|
| 平常時のヒープ | 78MB | 1MB 未満 |
| 更新のピーク | 334MB (65%) | 1MB 未満 |
| 更新ごとの比較 | 52ms | 約 80µs |
| 毎分の DB 行 | 2,000,000 | 0 |

**この設計が払う代償**は一つだ。カテゴリを渡さずに率を尋ねると、カテゴリ企画展の割引が**黙って**
抜ける — 例外も出ず、管理者は企画展を掛けたのに客は定価を見る。だから ① 商品 id だけを受ける旧
シグネチャは残さず(残せば誰かがそちらを呼ぶ)、② 率を得る四つの経路(画面 DTO · 決済金額 · 検索
索引 · 価格フィルター)がすべてカテゴリを持っているかをガードが固定する。

展開が残る場所は検索索引キュー一つだけだ。カテゴリ企画展が始まる · 終わると、そのカテゴリの商品の
画面価格がすべて変わるので再索引が要る。それもアプリのヒープには取り込まない — 変わった
**カテゴリ id** をイベントに載せ、キューが SQL 一文で入れる。

**教訓。** 注釈に書いた規模の仮定を、コードは守らない。メモリに参照用データを置くときは「何がこの
大きさを決めるのか」を問い、その答えが**利用者の入力**(管理者の一度の保存)であれば、上限を入れるか、
そもそも持たない道を探さなければならない。そして本番の数値が静かであることは先送りの理由ではなく、
**再現条件を決めるための材料**である。

→ `EventPricing` · `EventPricingWideCategoryTest` · `EventPricingCategoryGuardTest` ·
`SearchIndexQueue.enqueueByCategories` · ガード B-124(キャッシュ層)

---

## 参考書一覧

| 本 | 出版 | 事例 |
|---|---|---|
| Martin Kleppmann, *Designing Data-Intensive Applications* | O'Reilly, 2017 | 2 · 3 · 12 · 18 · 19 · 23 |
| Sam Newman, *Building Microservices*, 2nd ed. | O'Reilly, 2021 | 5 · 6 · 8 · 13 |
| Gwen Shapira, Todd Palino, Rajini Sivaram, Krit Petty, *Kafka: The Definitive Guide*, 2nd ed. | O'Reilly, 2021 | 4 |
| Andrew Hoffman, *Web Application Security*, 2nd ed. | O'Reilly, 2024 | 1 |
| Razi Rais, Christina Morillo, Evan Gilman, Doug Barth, *Zero Trust Networks*, 2nd ed. | O'Reilly, 2024 | 9 |
| Heather Adkins ほか, *Building Secure and Reliable Systems* | O'Reilly, 2020 | 10 |
| Jonathan LeBlanc, Tim Messerschmidt, *Identity and Data Security for Web Development* | O'Reilly, 2016 | 11 |
| Betsy Beyer ほか, *The Site Reliability Workbook* | O'Reilly, 2018 | 7 |
| Betsy Beyer ほか, *Site Reliability Engineering* | O'Reilly, 2016 | 14 |
| Charity Majors, Liz Fong-Jones, George Miranda, *Observability Engineering* | O'Reilly, 2022 | 15 |
| Titus Winters, Tom Manshreck, Hyrum Wright, *Software Engineering at Google* | O'Reilly, 2020 | 16 |
| David Flanagan, *JavaScript: The Definitive Guide*, 7th ed. | O'Reilly, 2020 | 17 |
| Regina Obe, Leo Hsu, *PostgreSQL: Up and Running*, 3rd ed. | O'Reilly, 2017 | 20 · 22 |
