# 104. Spring Boot 4 へのバージョンアップ計画

> 🗓️ 2026-11-28 作成 · 2026-12-25 原文の確認 · 試しのコンパイル(§1-1 · §2-1) — **コードは作業ブランチに統合済み(2026-12-27、§2-2 — 単体 · コンテナテスト通過 · 実習の計測まで。本番はまだ)。** 順序は docs/93 §0-3。関連: [docs/75](75-jdk21.md)(JDK 21 — 第 1 段階完了)· [docs/92](92-jvm-measurement-scenarios.md)(GC 測定 — Boot 4 の上でもう一度)· [docs/91 §2-5](91-slo-and-capacity.md)(スループット目標)。

## 0. 一行の要約

**Spring Boot 3.5 系の無償サポートが終わっているなら(2026-06-30 · 最後の無償パッチ 3.5.16 — このリポジトリが使う版)、セキュリティパッチのない版の上にいる。** だから GC · 仮想スレッドのチューニングよりバージョンアップが先。JDK 21(docs/75 第 1 段階)は Boot 4 にもそのまま引き継がれるので先に終えた。GC · 仮想スレッド · JDK 25 の比較は **Boot 4 の上で一度だけ** 測る(3.5 で測るとバージョンアップ後に捨てることになる)。

## 1. まず確認 — このドキュメントの前提(原文で)

この環境では spring.io · endoflife.date の原文を開けなかった。下はユーザーが 2026-11-28 に貼った別の回答とリポジトリの版番号から立てた **仮定** — バージョンアップの前に原文で確かめてこの節を直す。

| 仮定 | リポジトリ | 確認する所 |
|---|---|---|
| Boot 3.5 の無償サポート 2026-06-30 終了 · 最後の無償パッチ 3.5.16 | `build.gradle` の Boot **3.5.16** — 版番号は合う | spring.io のサポート期間 · endoflife.date |
| Boot 3.5 は Java 17 〜 25 | — | Boot 3.5 のシステム要件 |
| 今サポートされているのは Boot 4.x(4.1 · 4.2) | — | 同上 |
| JDK 25 のビルドは Gradle 9.1 以上 | Gradle **8.14.3** | Gradle の互換表 |
| Boot 4 に合う Spring Cloud の版(今は **2025.0.3** — Boot 3.5 用) | `springCloudVersion` | Spring Cloud のリリース表 |

### 1-1. 確認結果(2026-12-25 — spring.io のサポート期間 API · Maven Central の原文)

仮定は正しかった。**3.5 の無償サポートは 2026-06-30 に終わり、公開版の最後は 3.5.16**(有償版は 3.5.19 まで出た) — だから docs/137 P1 の Spring 系 CVE は公開版では直せない。

| 系列 | 初リリース | 無償サポート終了 | 最新の公開版 | 組み合わせ |
|---|---|---|---|---|
| Boot 3.5 (今) | 2025-05-31 | **2026-06-30(終了)** | 3.5.16 | Cloud 2025.0.3 |
| Boot 4.0 | 2025-11-30 | 2026-12-31 | 4.0.11 | Cloud 2025.1.6 |
| Boot 4.1 | 2026-06-30 | 2027-07-31 | 4.1.4 | — |
| **Boot 4.2 (目標)** | 2026-11-30 | **2027-12-31** | **4.2.1** | **Cloud 2026.0.1**(そのビルドが Boot 4.2.1 を使う) |

- **目標: Boot 4.2.1 + Spring Cloud 2026.0.1** — 無償サポートが最も長い。4.0 は一週間後に無償サポートが終わる。
- 4.2.1 の BOM が選ぶもの: Framework 7.1.1 · Jackson 3.1.9 · Hibernate 7.4 · Tomcat 11.0 · Netty 4.2 · Kafka 4.4 · Testcontainers 2.0.5 · JUnit 6.1 · Mockito 5.24。
- 一緒に上げるもの(Maven Central の最新): Redisson 3.50 → 4.9 · springdoc 2.8 → 3.3 · Avro 1.11 → 1.12 · resilience4j 2.4(boot4 モジュールあり)。Querydsl 5.0 が Hibernate 7 と合うかはテストが決める(だめなら OpenFeign のフォーク 7.x)。
- Gradle は 8.14.3 のままコンパイルまで通った(下)。JDK 25 に行くときだけ 9.x。

## 2. 変わるもの — このリポジトリで壊れそうな所(予想 · 要確認)

| まとまり | 何が変わるか(予想) | このリポジトリの大きさ | 見る所 |
|---|---|---|---|
| Spring Framework 7 · Boot 4 | 自動設定モジュールの分割 · 一部プロパティ名 · なくなった API | 14 サービス · common の自動設定 | 起動 · `@AutoConfiguration` · ガードが読む yml キー(ConfigurationGuardrailTest) |
| Jackson 3 | パッケージ · 既定値の変更(databind は新パッケージ、アノテーションはそのままと言われる) | `com.fasterxml.jackson.databind` を使う main ソース **76 ファイル** · CBOR 変換器(EdgeCacheHeaders のコメント)· Kafka JSON · Redis キャッシュの直列化 | キャッシュに残った JSON の互換(デプロイ中に古い Pod · 新しい Pod が同じ Redis)· Feign · CBOR |
| Spring Cloud(Boot 4 用の版) | Gateway のプロパティ接頭辞 · フィルター · サーキットブレーカー設定、OpenFeign · Eureka · Config | gateway のルート(ガード B-84 · B-99 · RouteRetryTest)· Feign 9 か所 · Eureka TLS(B-86) | ゲートウェイのルートのテスト · バルクヘッド · 流入制限 |
| Hibernate · Spring Data | クエリ · フェッチ · バッチの動作 | Querydsl(jakarta)· `@BatchSize` · N+1 ガード(ProductQueryCountTest) | コンテナテストすべて |
| テストツール | Testcontainers(1.21.4 → Boot 4 BOM の版)· Mockito · JUnit | コンテナテスト · `@MockBean`(なくなるかもしれない — `@MockitoBean`) | 単体 3,072 · コンテナ |
| その他のライブラリ | Redisson · Kafka · gRPC 1.84 · Avro · resilience4j · OpenFeature · Micrometer | 版ごとの Boot 4 対応 | 各ライブラリのリリースノート |
| ビルド | Gradle 9.x · Spring の依存管理プラグイン | `build.gradle` · `gradle.properties`(ビルドキャッシュ · 並列)· CI | CI の緑 · `BuildCacheInputsGuardTest` |

### 2-1. 試しのコンパイル(2026-12-25 — 捨てる作業コピー、コミットしない)

版だけ上げて(Boot 4.2.1 · Cloud 2026.0.1 · Testcontainers 2.0.5 · Redisson 4.9 · springdoc 3.3、Tomcat · Netty の上書きを削除)`compileJava compileTestJava --continue` を回した。前の層が止めると後ろの層が見えないので、直しながら回し直した。

| 層 | 止めたもの | 直し方(実際に試したもの) |
|---|---|---|
| 依存関係 | `spring-boot-starter-aop` がない · `spring-cloud-starter-gateway` がない · Testcontainers のモジュール名(`postgresql` → `testcontainers-postgresql` など) | `spring-boot-starter-aspectj` · Gateway は `spring-cloud-starter-gateway-server-webflux`(未試験) · 名前の変更 |
| common 1 | `ConfigurableBootstrapContext`(→ `org.springframework.boot.bootstrap`) · `DataSourceAutoConfiguration`(→ `boot.jdbc.autoconfigure`、モジュール `spring-boot-jdbc`) · `AutoConfigureMockMvc`(→ `boot.webmvc.test.autoconfigure`、モジュール `spring-boot-webmvc-test`) | import の変更 + モジュールの追加 |
| common 2 | `RedisCacheWriter` の `remove` · `clean` → `evict` · `clear`(Spring Data Redis 4) — `ShardedRedisCacheWriter` | 新しい名前の二つのメソッドが旧いものを呼ぶ |
| サービス | **123 か所**(catalog 98 · user 5 · order 4 · saga-projection 4 · その他 1〜2) | 下 |

- サービス層のほとんどは **パッケージの移動** — 機械的に直せる。
  - Spring Batch 6(catalog の取り込みバッチ): `org.springframework.batch.item.*` などのパッケージが移った — 98 か所の大半。
  - Boot のモジュール分割: `boot.web.client`(RestTemplateBuilder) · `boot.actuate.health`(HealthIndicator) · `boot.autoconfigure.web.servlet` · `boot.autoconfigure.orm.jpa`(JpaProperties) · `boot.autoconfigure.kafka` · `boot.web.embedded.tomcat` · `MultipartConfigFactory`。
- コードを変える必要があるもの: Kafka の `ListenableFuture`(なくなった → `CompletableFuture`) · `ResponseEntity` のあいまいさ二か所(cart · coupon — 同名の import の衝突)。
- **まだ見ていない層**: テストのコンパイル(サービスのテスト)、Jackson 3(`com.fasterxml.jackson.databind` → `tools.jackson.databind` — main 81 · test 111 ファイル。common は Jackson 2 の import のままコンパイルできた — Jackson 2 がまだクラスパスにあるということなので、どこから来るか · そのままにするかを決める)、起動 · 動作。
- **規模の見込み**: コンパイルまで 1〜2 日(機械的)、Jackson 3 · キャッシュ · Kafka の直列化の互換 2〜3 日、コンテナテスト · 実習一周 2 日 — **約 1 週間**。

### 2-2. 実際の更新(2026-12-25 着手 · 2026-12-27 作業ブランチに統合 — 本番にはまだない)

Boot 4.2.1 · Spring Cloud 2026.0.1 · JDK 21。**単体テスト 3,774(失敗 26 → 0) · コンテナテスト 390(失敗 111 → 0)。** Jackson は **2 のまま** 上げた(第 1 段階) — Jackson 3 は別に行う。

**コンパイルは通るが本番で壊れたはずのもの**(テストが見つけた順):

| 何が | 上げていたら | 直した所 | 見つけたテスト |
|---|---|---|---|
| 手で作った `RestClient` が Jackson 3 の変換器を選ぶ | 決済代行 · 為替の応答がすべて読めない | `Jackson2Http.json`(クライアント 5 つ) | PortOneV2PaymentGatewayTest ほか |
| OTLP の出力キーが `management.opentelemetry.tracing.export.otlp.*` に | トレースが黙って止まる | `application-common.yml` · デモオーバーレイの環境変数 | OtlpTracingExportTest |
| Batch がメモリ(既定) · JDBC に分かれた | 再インデックス · 取り込みの履歴が DB に残らない | catalog `starter-batch-jdbc` | CatalogServiceApplicationTests |
| 自動設定が技術ごとのモジュールに分かれた(Kafka · Flyway · JDBC · Redis …) | リスナー · マイグレーションが黙って動かない | サービスごとに `spring-boot-kafka` · `spring-boot-flyway` など | 起動テスト |
| 登録された SSL バンドルを起動時にすべて読む(SSL メトリクス) | **catalog が起動できない** — パスが誤りで一度も読まれていなかった ES バンドル | `application-local.yml` からバンドルを削除 | catalog のコンテナテスト 21 件 |
| `AsyncTaskExecutor` の Bean が一つだけなら STOMP チャネルに使う | **チャット全体が止まる** — その一つが 1 スレッドのファンアウト実行器 | `@Bean(autowireCandidate = false)` | ChatStompIntegrationTest |
| Redisson(`redisson-spring-data-42`)の購読がスレッドを握る | チャットのメッセージが保存だけされて届かない | 購読の実行器を分ける(`setSubscriptionExecutor`) | ChatStompIntegrationTest |
| Spring Data Redis 4 の `nonLockingRedisCacheWriter` は書き込み · 削除が非同期 | `@CacheEvict` 直後に古い値を読む(古い読み取り 213) | `RedisCacheWriter.create(… immediateWrites())` | ShardedCacheRedisTest · CacheStampedeRedisTest |
| ES クライアントが 9.x(`compatible-with=9`)、サーバーは 8.15 | **検索 · 再インデックスがすべて 400** | `EsServerCompatibility`(`catalog.search.es-server-major`、既定 8 — 🕰️ 2026-12-27 から既定 9: リポジトリのサーバー版を 9.5.8 に上げた) | EsCatalogSearchIntegrationTest |
| Security 7 は機密クライアントにも PKCE が既定 | 動作の変化(ソーシャルログインの要求に `code_challenge`) — 実習でプロバイダごとに確認 | テストのみ | PkceAuthorizationRequestResolverTest |

- **ES は橋である。** 9.x クライアント · 8.x サーバーは Elastic が保証する組み合わせではない。使う API(検索 · エイリアス · インデックス作成 · バルク)は 8.15 サーバーの結合テストが守る。ES 切り替え(docs/112)を有効にする前にサーバーを 9 に上げれば、この設定を消す。
- **Jackson 3 に移るとき形が変わるフィールド**(springdoc 3 が DTO を Jackson 3 の規則で読むため仕様に先に現れた — 実際の応答は Jackson 2 なのでそのまま): `isPaid` · `isEnabled` · `isAccountNonExpired` · `isAccountNonLocked` · `isCredentialsNonExpired` · `isTwoFactorEnabled`(Lombok の `boolean isXxx`)、および Jackson 2 の `JsonNode` フィールド。
- **設定キー**: yml の `spring.*` · `management.*` · `server.*` を Boot 4 のメタデータと照合した — 名前が変わったのは OTLP だけ。Jackson 2 の設定は `spring.jackson2.*`(このリポジトリは使っていない)。
- **実習クラスタ(2026-12-25 — タグ `dadb1b5b1bb9`、イメージ 15 個)**: ローリングデプロイ · スモーク通過(ゲートウェイ · レートリミッター · カタログ閲覧)、`ops/53 smoke` の閲覧 · 注文の一周 34/34(ログイン → 閲覧 → カート → チェックアウト → 注文 → 銀行振込の案内 → 取り消し)。デプロイ後のアプリログの ERROR はトレース出力の失敗だけ(観測 VM が止まっている — 新しい OTLP キーで出力を**試みている**ということでもある)。ローリング中は旧版(3.5) · 新版が同じ Redis · Kafka を使い、再起動 · デシリアライズのエラーはなかった(どちらも Jackson 2 なので予想どおり)。
  - 最初の 2 回は失敗して自動で戻ったが、どちらも**実習環境**が原因だった: ① アプリ DB に切り替え演習(ops/74)の書き込み停止(`default_transaction_read_only = on`)が残り、catalog の V36 マイグレーションが拒否された ② 実習の Redis が Sentinel 切り替え前(`fresh`)で、今のマニフェストの Sentinel アドレスがなかった。書き込み停止を解き、ops/75 の `seed` · `cutover` の後に通過。
- **実習での手動確認(2026-12-25、同じタグ)**
  - チャット: ログイン → 相談スレッド → SockJS WebSocket · STOMP CONNECT → 購読 → 送信 → 0.5 秒で受信 → 履歴に保存 → クローズ(ゲートウェイ経由)。
  - ソーシャルログイン: 実習にはプロバイダのキーがない(仮の値を入れて確かめ、元に戻した)。五つのプロバイダ(google · github · facebook · kakao · line)すべてでリダイレクトに `code_challenge` が**一回** · S256 — このアプリは 3.5 でも `withPkce()` で全部に送っていたので、プロバイダが受け取るものは変わらない。コールバックは Redis の認可リクエストを読み戻してトークン交換まで進んだ(偽のキーなので拒否 — `invalid_token_response`、知らない state は `authorization_request_not_found`)。**本物のプロバイダとのログイン完了は本番デプロイ直後に確かめる。**
  - 再インデックス · ES 検索(サーバー 8.15.5 · クライアント 9.x + §2-2 のヘッダーの橋): `ops/03` で全体の再インデックス — 商品 1,000 万(nested を含め 4,011 万ドキュメント · 12GB)64 分 · 失敗 0 · エイリアス `products-read` · `products-write` が新しい世代へ。その後、検索の応答ヘッダー `X-Search-Engine: es`(韓国語 · 英語の検索語、0 件の検索語を含む) · catalog のログに ES のエラー · フォールバックなし。
- **PostgreSQL ↔ ES の検索比較**(2026-12-26、商品 1,000 万 · 同じ実習): 限界の組み合わせ 52 行で PostgreSQL は 20 行が 5 秒の上限、ES はすべて 140ms 以内 · フィルターの結果は同じ · nDCG@10 0.37 対 0.49。本番の規模(200 万)の PostgreSQL は基準内なので**切り替えは急がない** — 手順 · 数値は improve の docs/139。
- **ES サーバー 9 の試験**(2026-12-26 — クライアント 9.5.7 · サーバー 9.5.8、**試験の時点では検証のみ — リポジトリの ES の版は 2026-12-27 に 9.5.8 へ上げた(ユーザーの決定: 検索に AI 機能を付けるので本番の検索を ES へ移す — 本番には動いている ES がないので新しく 9 で、docs/112 §13-3)**):
  - コンテナテスト: `ES_TEST_IMAGE=elasticsearch:9.5.8 ./gradlew :catalog-service:test :autocomplete-service:test -PcontainersOnly --tests '*Es*'` — 13 件通過(catalog 8 · autocomplete 5、セキュリティを有効にしたアプリ用アカウント `search_app` の経路を含む)。テストのサーバーイメージは `EsTestImage` が選ぶ(既定 8.15.5 — 🕰️ 2026-12-27 から既定 9.5.8) — catalog はイメージのメジャーバージョンを `catalog.search.es-server-major` に渡す。
  - 実習での更新(データを残したまま): **8.15 から 9 へ直接は行けない — 8.19 を経由する。** 8.15.5 → 8.19.26(91 秒 · `_migration/deprecations` 0 件) → 9.5.8(111 秒 · Lucene 10)。イメージ 2 つ(本体 · プラグインの初期コンテナ)を一緒に変えると、nori · kuromoji は初期コンテナが新しい版で入れ直す。8.15 で作ったインデックス 9 個はそのまま読める。**下げる道はない** — 戻すにはデータを空にして再インデックス。
  - 順序: **サーバーが先、アプリの設定は後** — サーバーが 9 でアプリがまだ `compatible-with=8` を送っても検索は 200 · `X-Search-Engine: es`(9 サーバーの 8 互換モード)。その後 `CATALOG_SEARCH_ES_SERVER_MAJOR=9`(または `EsServerCompatibility` を消す)。
  - 結果は同じか(8.15 の計測と比較): 限界の組み合わせ 52 行 — フィルター 39 行の 1 ページ目が同じ · 違い 0、名前の行の重なり 24/24、タイムアウト 0、p50 56ms · p95 127ms(8.15: 58 · 123)。ゴールデンセット 200 件 — 変わった検索語 0 · nDCG@10 0.49 · エラー 0。
  - 9 での全体の再インデックス(`ops/03`): 1,000 万(4,011 万ドキュメント · 11GB)70 分 · 失敗 0 · エイリアス 2 つが新しい世代へ(8.15 は 64 分)。新しい世代で測り直してもフィルター 39 行が同じ · ゴールデンセットの変わった検索語 0。再インデックス中は 2 世代が並ぶのでディスクが 80% → 85%(ES の低い水位線) — 本番では古い世代を消す余裕を先に見る。
  - 見ていないもの: オートコンプリートの ES エンジンは実習で無効(Trie)なのでコンテナテストのみ。本番の ES はまだ検索に使われていないので、本番では 8.19 を経由せず**新しく 9 で起動して再インデックス**するほうが簡単(その経路はコンテナテストが見たものと同じ)。
- **実習での計測**(2026-12-26、タグ `dadb1b5b1bb9` · JDK 21 · 1 コアの Pod · Serial · 初期ヒープ = 最大 · 仮想スレッド無効 · 流入制限を緩和 — 3.5 の基準と同じ条件。ホストのメモリ圧迫 `some avg` は各回の前後とも 0.00%):
  - **browse の天井**(gateway · catalog 3、PostgreSQL の検索経路 — 基準は [docs/75 §7-1](75-jdk21.md) 2026-12-01): 段 200 を通過(916 リクエスト/秒) · 400 で崩れる — **基準と同じ。** 段 200 の p99 39ms(基準 54 · 70) · 5xx 0(基準はゲートウェイの 503 が 95 · 164 件) · gateway CPU 61%(63 · 61) · catalog 58%(59 ~ 62) · gateway の GC 停止の最大 26ms(289 · 210) · Pod あたりの割り当て gateway 60 · catalog 60MB/s(54 · 65)。400 で詰まる場所も同じ — gateway CPU 86% · GC 後のヒープ 93%。
  - **order の天井**(6 サービスを 3 · アカウント 200 · 回ごとに新しい区間、段 40,50,60,70 — 基準は [docs/91 §4-1-1](91-slo-and-capacity.md) 2026-11-30): 2 回とも段 50 を通過(502 リクエスト/秒) · 60 で崩れる — **基準と同じ。** `order_create` の p99 段 40: 180 · 123ms(基準 208 · 102)、50: 295 · 214(348 · 193)、60: 1,447 · 1,405 · 5xx 0.19 · 0.16%(1,040 · 1,249 · 0.5%)。60 で詰まる場所も同じ — catalog の接続待ち 105 · 102(基準 68 ~ 99) · CPU 69%。
  - 読み方: 日付 · データ量が違う(その間に商品テーブルの 3 列を埋め、DB のメモリを本番の値に上げた)ので「悪くなっていない」までが結論。仮想スレッド · JDK 21 対 25 は**本番デプロイの後**(ユーザーの決定、2026-12-26 — 11 月の計測では差がなかった)。
  - 🐛 最初の browse の回は段 50 で崩れた(p99 679ms) — Boot 4 ではなく**検索経路**: 実習はフラグ 100% でカテゴリー一覧まで ES へ行き、ES 経路は結果をキャッシュしない(ES の Pod が 4 コア)。直しは下。
- **条件のない一覧は PostgreSQL へ**(2026-12-26): 検索語もフィルターもない一覧(カテゴリー · サブカテゴリーだけ、または全体)はフラグを評価せず PostgreSQL — `SearchEngineSelector.isPlainListing`、スイッチ `catalog.search.es.plain-listing-to-postgres`(既定 true)。PostgreSQL はこの一覧を索引の先頭数行で答え、結果キャッシュ(60 分)が受ける。本番はフラグ 0% なので変わらない。
  - **計測値**(2026-12-26、データ規模モード `PRODUCTS=10000000 SPREAD=1` — 名前検索 20%、段 50,100,150、回ごとに 10 分のウォームアップ、catalog のタグ `90e3ee325346`。同じ日 · 同じ温まったキャッシュで 4 回を続けて):

    | 回 | catalog | 検索経路 | 通過した段 | 段 150 の p99 | 名前検索の p99(50 · 100 · 150) | catalog CPU |
    |---|---|---|---|---:|---|---:|
    | A | Boot 3.5(`2ad04fc2cd86`) | すべて PostgreSQL | 150(714 リクエスト/秒) | 44ms | 1,264 · 849 · 45ms | 43 ~ 44% |
    | B | Boot 4 | すべて PostgreSQL | 150(714 リクエスト/秒) | 48ms | 39 · 21 · 42ms | 39 ~ 44% |
    | C | Boot 4 | ES 100% + 分離あり | 150(715 リクエスト/秒) | 76ms | 87 · 76 · 139ms | 43 ~ 48% |
    | D | Boot 4 | ES 100% + 分離なし | **最初の段 50 で崩れる** | (50 で 1,554ms · 5xx 1.7%) | 6,281ms | 63% · 接続待ち 69 |

    - A = B — **Boot 4 はこの経路でも 3.5 と同じ。** A の名前検索が前の段で遅いのはキャッシュが埋まる間(B は A が埋めたキャッシュを受けた)。
    - C は通過、D は崩れる — **分離ルールが ES 切り替えの前提**。条件のない一覧までキャッシュのない ES へ送ると毎秒 236 リクエストで崩れる。
    - ES の名前検索はキャッシュなしで p99 76 ~ 139ms、SLO の内側。PostgreSQL の 21 ~ 45ms はキャッシュヒットの値(負荷の検索語の種類が限られる)なのでエンジンの比較ではない — エンジン同士の比較は [docs/139](139-search-engine-comparison-runbook.md)。
    - ⚠️ ウォームアップなしで段 100 から始めた最初の組は 3 経路とも崩れた(5xx 2 ~ 13%) — 空のキャッシュで広く散らした組み合わせが一度に DB · ES へ行ったもの。このモードは低い段から上げる。
- **まだ**: 本番(6)。

### 2-3. Jackson 3 — まず対照から(2026-12-27、第 1 段階)

Jackson 3 はコンパイルが通ったまま**応答の形だけ**を変える。そのため移す前に「どこが変わるか」を先に測った — テストフィクスチャ
`JacksonParity`(common の `testFixtures`)が一つのモジュールの全型をサンプル値で埋め(長い整数は 2^53 + 1)、Boot が作る Jackson 2 · Jackson 3 の
マッパーでそれぞれ書き、互いの出力を読ませる。12 モジュールの結果:

| 設定 | 形が違う | 順序だけ違う | Jackson 3 が読めない |
|---|---:|---:|---:|
| Boot 既定の Jackson 3 | (common のみ計測)7 | 16 | 4 |
| `spring.jackson.use-jackson2-defaults=true` | 16 | 1 | 28 |
| その上に下の三つ + コード修正 | **0** | 1 | 7 |

**Boot の「Jackson 2 の既定値」スイッチだけでは同じにならない。** 残る差の原因は四つ:

| 原因 | 何が変わるか | 直し方 |
|---|---|---|
| Jackson 2 databind のアノテーション(`@JsonSerialize(using = ToStringSerializer)`)を Jackson 3 は読まない | **長い id が文字列 → 数値** — ブラウザが末尾を失う(チャットの `senderId` · 相談スレッド · レビュー · 返金リクエスト · サガ照会の 7 型) | `@JsonFormat(shape = STRING)`(アノテーションのパッケージ — 両方が読む)。今の応答はそのまま |
| 下線 · 数字で始まる名前 | カート行の `_uid` が**応答から消える** · `2faEnabled` | `@JsonProperty` で名前を明記 |
| スイッチがコンストラクター引数名の検出を切る(Boot 3 の Jackson 2 には ParameterNamesModule があった) | アノテーションなしのコンストラクターで読んでいた 24 型が読めない | `spring.jackson.mapper.detect-parameter-names=true` |
| Lombok の `@Builder` だけの型のコンストラクターはパッケージプライベート · コンストラクター引数を前に並べる | 読めない 12 · 順序 17 | `spring.jackson.visibility.creator=non_private` · `spring.jackson.mapper.sort-creator-properties-first=false` |

- **移行先の設定**は `Jackson3Defaults.PROPERTIES` 一か所(スイッチ + 上の三つ — 対照テストの `JacksonParity.TARGET` もその値を読む)。
- **ガード**: モジュールごとに `JacksonParityTest`(12 個)— 新しい DTO が変わると、その型と二つの出力を示して失敗する。意図して残した差 8 件は理由とともに
  一覧に(JSON から読まないエンティティ 6 · 応答専用 1 · 順序のみ 1)— もう出ない項目も失敗。main ソースでの Jackson 2 databind アノテーションは禁止。
- API 仕様: カート行の `get_uid` が `_uid` に直った(仕様の生成器は既に Jackson 3 の規則で読んでいた — 実際の応答は一貫して `_uid`)。
- ミューテーション 8 件(アノテーション · 名前を戻す 3 · 設定 3 · 古い一覧 · ソースのガード)をすべて検出。9 件目(サガ照会の `long` から表記を外す)は生き残った — 両方が同じく数値で出すので対照の役目ではない(文字列かどうかは `SagaIdsAsStringTest` が見る)。

#### 2-3-1. 第 2 段階 (イ) — HTTP · STOMP · Feign の変換器を Jackson 3 に(2026-12-27)

外とやり取りする JSON の変換器を Boot の Jackson 3 マッパー(`JsonMapper`)一つに切り替えた。サービスコードが注入を受ける `ObjectMapper`
(Jackson 2 — アウトボックス · Kafka · キャッシュ)はそのまま — (ロ)で移す。

| 変えたもの | どう変えたか |
|---|---|
| `Jackson2Defaults`(HTTP 変換器に Jackson 2 を選ばせていたスイッチ) · `application-common.yml` の `preferred-json-mapper: jackson2` | 消して **`Jackson3Defaults`** — 第 1 段階で見つけた四つを最も低い優先度で載せる(yml でなく EnvironmentPostProcessor — テストのスライスにも載る、サービスの設定 · 環境変数で上書きできる) |
| catalog の商品カード応答(`ProductCardResponses` — 応答型ごとに別のマッパー) | `JacksonJsonHttpMessageConverter#registerMappersForType` · マッパーの複製は `rebuild()` |
| chat `StompFanout`(他の Pod へ送る本文) | 変換器からマッパーを取り出せない(protected)ので、Boot が STOMP 変換器を作る**同じ `JsonMapper` Bean** を注入 |
| パスキー登録(`@RequestBody JsonNode`) | Jackson 3 の `JsonNode` に — Jackson 2 のツリー型は Jackson 3 の変換器が知らず、**リクエストごとに失敗**する(コンパイルは通る) |
| Feign | コード変更なし — OpenFeign 5 は Boot のクライアント変換器カスタマイザーに従い、同じ `JsonMapper` を使う(テストで確認) |

- **ガード**(common `JacksonParityTest`): main のソース · 設定に Jackson 2 の変換器(`MappingJackson2…Converter`) · `preferred-json-mapper` を禁止 · 本文を Jackson 2 のツリー型で受けるエンドポイントを禁止。
- **テスト**: `ServiceObjectMapperTest` — サーバー変換器一覧の JSON 変換器は Jackson 3 一つ · 移行前のマッパーと同じ文字 · Feign も同じマッパー ·
  `spring.factories` の登録と上書き。chat `WebSocketWiringTest` — STOMP 変換器が Jackson 3 で、注入マッパーと同じ JSON。`StompFanoutTest` — サービスのマッパーで書く。
- 全単体テストで壊れたのは一つだけ(chat の配線テスト — `JsonMapper` Bean の無いコンテキスト) — 第 1 段階の対照が差を先に無くしていたため。
- 変異 7(登録の削除 · 引数名設定の除去 · yml に Jackson 2 優先を復活 · パスキー本文を Jackson 2 ツリーに · カード用マッパーを登録しない ·
  ファンアウトが自前のマッパー)すべて検出 — 最後のものは最初は生き残り(レコードは二つのマッパーが同じ順で出す)、宣言順の異なる本文でテストを足した。

#### 2-3-2. 第 2 段階 (ロ) — サービスコードの `ObjectMapper` → `JsonMapper`(2026-12-27)

サービスコード(アウトボックス本文 · Kafka の文字列本文 · 決済代行 · Webhook · ログイン本文)が使うマッパー · ツリー · 例外を Jackson 3(`tools.jackson`)に移した —
main 66 · test 108 ファイル。**コンパイルはそのまま通るのに値 · 例外が変わる所**を先に測り(二つの版に同じ文書を与えてメソッドごとに比較)、その表で置換規則を決めた。

| Jackson 2 | Jackson 3 | 移した規則 |
|---|---|---|
| `asInt()` · `asLong()` · `asDouble()` · `asBoolean()` — 数値でなければ 0 · false | **例外**(`JsonNodeException`) | 既定値を渡す形 `asInt(0)` · `asLong(0L)` · `asDouble(0.0)` · `asBoolean(false)` |
| `asText()` — オブジェクト · 配列なら空文字、null なら文字列 `"null"` | オブジェクト · 配列は**例外**、null は空文字 | `asString("")`(null は空文字 — 唯一変わる値、`"null"` と比べるコードは無かった) |
| `textValue()` — 文字列でなければ null | **例外** | `stringValue(null)` |
| `new ObjectMapper()` — 未知のフィールドを**拒否** · null → プリミティブ 0 | 未知のフィールドを**無視** · null → プリミティブを**拒否** | `PlainJson.MAPPER`(`builderWithJackson2Defaults()` — 一つを共有) |
| `JsonProcessingException` は `IOException`(checked) | `JacksonException` は `RuntimeException` | `catch (IOException)` でパースエラーを捕まえていた所に `JacksonException` を追加 |
| `isTextual` · `fields` · `fieldNames` · `findValuesAsText` | `isString` · `properties` · `propertyNames` · `findValuesAsString` | 名前だけ |

- 🐛 **表が見つけたもの**: ログインフィルターは本文を読みながら `catch (IOException)` で「リクエスト形式が正しくありません」(400)を返していた — Jackson 3 では壊れた本文が
  その catch を素通りして **500** になる(コンパイルも既存テストも通る)。ES の応答 · 為替の応答を読む三か所も同じ形だった。
- 🐛 **(イ)で見落としたもの**: パスキー登録の `@RequestBody` を Jackson 3 の `JsonNode` に変えたとき `docs/api/user-service.json` を作り直していなかった
  (仕様の `JsonNode` が Jackson 2 ツリーの getter 二十数個 → 空オブジェクト) — その間 user-service の `OpenApiSpecTest` は失敗していた。今回作り直した。
- **Feign の最後まで読む処理**(docs/83 §5): Jackson 3 の変換器は自分で最後まで読むので、それが無くても接続を再利用する(50 回で接続 1)。他のデコーダー · バージョンアップに備えた
  安全網として残し、`FeignResponseBodyTest` は二つの変換器を別々に測る。
- 注入されるマッパーは Boot の `JsonMapper` Bean(= HTTP 応答と同じ規則、`Jackson3Defaults`) — 移行前の Jackson 2 の Bean と同じ JSON を出し、読むことは第 1 段階の
  モジュールごとの `JacksonParityTest` が見る(デプロイ中、古い Pod が書いたアウトボックス行 · トピック本文を新しい Pod が読む)。
- **ガード**(common `JacksonParityTest`): main で Jackson 2 を使うファイルは一覧の八つだけ(Redis シリアライザー六つ · OAuth2 認可リクエスト · ログのマスク — 増えても減っても失敗) ·
  ツリーの読み取りは既定値を渡す形だけ(`asInt()` · `asText(` · `textValue()` … を禁止)。`PlainJsonTest` が上の表の規則を固定する — Jackson を上げて規則が変われば先に失敗する。
- `Jackson2Http`(決済代行 · 為替クライアントの Jackson 2 変換器)は消した。

#### 2-3-3. 第 3 段階 — Redis の値シリアライザー(2026-12-27)

デプロイ · ロールバック中は**旧 Pod(Jackson 2)と新 Pod(Jackson 3)が同じ Redis のキーを読む**(キャッシュは最大 60 分、カートのキャッシュ · Pod 間通知も)。
まず二つの版のシリアライザーが、実際に書く値で同じバイト列を書き、互いに読めるかを測った(探針試験 — 5 か所 × 実際に持つ型)。

| 見たもの | 結果 |
|---|---|
| 書くバイト列 — カート(`CartDto`) · 商品(`ProductDto` · 一覧) · バナー(`List<BannerSlot>`) · メニュー一覧 · 注文(日付は文字列) · 通知(時刻は配列) | 同じ |
| **Jackson 3 の既定値のマッパーが Jackson 2 の書いた商品を読む** | ❌ `Cannot map null into type int` — プリミティブの位置の `null` を拒否する。キャッシュのエラーハンドラーが飲み込むので **500 ではなく、キャッシュが黙って効かなくなる**(毎リクエストが DB へ) |
| 検索結果の `Page` を Jackson 3 で書く | プロパティがアルファベット順(`content, empty, first, …`) — 読み取りは名前で行うので害は無いが、保存形式が版ごとに変わる |
| `Page` を Jackson 3 で読む | ❌ `PageJacksonModule` が Jackson 2 のモジュールなのでコンストラクターを見つけられない |
| 版と無関係(両方の版) | `final` 型(レコード)には `@class` が付かない · 許可リストは `java.lang.Long` の要素を拒否する(キャッシュが持つ値には無い) |

**直したこと** — キャッシュ名に版の接頭辞は付けない(保存形式を同じにして、キャッシュを空にする必要を無くす):

- 5 か所のシリアライザーを Jackson 3 版(`GenericJacksonJsonRedisSerializer` · `JacksonJsonRedisSerializer`)へ。マッパーは **Jackson 2 の頃の既定値から始める**
  (`configureForJackson2` · `builderWithJackson2Defaults` — プリミティブの null の許容 · プロパティの順序 · 日付の形がそのまま)。
- 共用キャッシュマッパーは **Bean ではない**(`RedisConfig.cacheJsonMapper()`) — `JsonMapper` の Bean がもう一つあると Boot の自動設定のマッパーが引いてしまう。
- catalog: `PageJacksonModule` を Jackson 3 へ(ストリーミングのまま) · 一度だけ読むシリアライザーも Jackson 3 版の上に(Spring Data Redis の Jackson 3
  シリアライザーも型を探すためにバイト列を二度読む — 数えるパーサーの試験で 2 → 1) · `products` キャッシュと RedisTemplate のシリアライザーをキャッシュ用の
  一つにまとめた(保存バイト列は同じで、以前は無かった許可リストの検証器も一緒に受ける)。
- order · user(Pod 間通知 `sse`)も同じ方式 — 通知は時刻が配列で出る形のまま。

**試験** — Jackson 2 を外した後も残るものと、そのとき消すものを分けた:

- **固定したバイト列**(残る): Jackson 2 の Pod が実際に書いた値 6 つ(`catalog-service/src/test/resources/redis-jackson2/`) · カート · 注文 · 通知の文字列 —
  新しいシリアライザーが読み、書き直すと**同じバイト列**(検索結果の `Page` だけは内容で比べる — ゲッターだけのプロパティの順序は JVM のリフレクション順で、両方の版とも実行ごとに変わり得る)。
- **互いに読む**(第 5 段階で消す): 移行前のシリアライザーを試験コードにそのまま置き(`Jackson2EraCache` など)、旧 Pod が新しい値を、新 Pod が古い値を読めるか。
- **ガード**(`JacksonParityTest`): main に Jackson 2 版の Redis シリアライザーは禁止 · Redis シリアライザーを置くファイルは Jackson 2 の既定値から始める ·
  Jackson 2 が残る main のファイルは 3 つ(`RedisConfig` の注入用マッパー Bean · OAuth2 認可リクエスト · ログのマスク)。
- 変異 10(一つずつ · コンパイル確認 · 復元確認): Jackson 3 の既定値へ(catalog · common · order · user) · `Page` モジュールを外す · 二度読み · 許可リストを開く
  (catalog · common) · 日付を配列に · カートに素のマッパー — すべて失敗。

#### 2-3-4. 第 4 段階 — Kafka の JSON · OAuth2 認可リクエスト(2026-12-27)

トピックと DLT(14 日保管)には旧 Pod が書いた JSON が残り、ログインの途中でデプロイされると Redis の認可リクエストを別の版が取り出す。メッセージ DTO 9 つと
認可リクエストで、まず二つの版を比べた(探針試験)。

| 見たもの | Jackson 3 の既定値(Spring のシリアライザーをマッパーなしで) | Jackson 2 の頃の既定値から始める |
|---|---|---|
| 型ヘッダー `__TypeId__` | 同じ | 同じ |
| 書くバイト列 | 4 つが違う — `CartEmptyRequest` · `ProductUpdateRequest` · `CouponRollbackRequest` は順序、`PaymentRequest` は日付(配列 → 文字列) | 9 つとも同じ |
| `{"qty":null}`(プリミティブの位置の null) | ❌ 拒否 → 再試行の末に DLT | 読む(0) |
| 値の後ろに文字が続くレコード | ❌ 拒否 | 読む |
| 認可リクエスト(PKCE `code_verifier` を含む) | 互いに読めるが保存順が違う | 保存文字列まで同じ |
| 許可リスト外の `@class` | 拒否 | 拒否 |

**直したこと**

- Kafka の JSON は一か所だけで作る — 読み取り `MessageJson.deserializer(型)`(信頼パッケージ B-115 もここで)、書き込み `MessageJsonSerializer`(プロデューサー設定が
  シリアライザーをクラスで受けるのでクラスにする)。マッパーは Jackson 2 の頃の既定値から始める。9 モジュールの DLT テンプレートとプロデューサー設定、
  `AvroDtoDeserializer` の JSON 側が使う。
- 認可リクエストの保存は `SecurityJacksonModules` + `builderWithJackson2Defaults` で — OAuth2 クライアントのモジュールは `getModules` がクラスパスから見つける。

**試験**(+24) — 固定した文字列(DTO 9 つ · 認可リクエスト — 残る) · Jackson 2 と互いに読む(第 5 段階で消す) · 以前読めた形を読み続ける · 許可リスト外の `@class` は
作らない · ガード `kafkaJsonGoesThroughMessageJson`(Spring のシリアライザーを直接使うと鳴る)。変異 10 はすべて失敗 — 最初は許可リストを全開にした変異が通った:
試験に使った `JEditorPane` が、許可されても別の理由で作れないクラスだった → 作りやすいクラスに替え、生成されたかを見る。実際の Kafka · Redis で 38 件(在庫サガ · DLT
再処理 · トランザクションプロデューサー · アウトボックス · メール · 認可リクエストの保存)合格。

#### 2-3-5. 第 5 段階 — Jackson 2 を外す(2026-12-27)

| 何を | どのように |
|---|---|
| 直接の依存 | ルートの `spring-boot-jackson2` · common の `jackson-datatype-jsr310` · テストの `jackson-databind` を消した。ガード `buildFilesDoNotDependOnJackson2` — ビルドファイルに戻ると鳴る |
| Jackson 2 の `objectMapper` Bean | `RedisConfig` から消した — このクラスは Bean を持たない補助(`cacheJsonMapper()`)になった。サービスのマッパーは Boot の `JsonMapper` 一つ |
| 「互いに読む」試験 · `Jackson2EraCache` | 消した。その試験が比べていた Jackson 2 の出力は**固定した文字列として残した** — 注文キャッシュ 1 件 · `Page` の 3 つの形(`redis-jackson2/` に追加) · HTTP 応答の注文 1 件 · 旧プロデューサーの決済 JSON。消す直前に実際の Jackson 2 で取り出したもの |
| モジュールごとの対照試験 `JacksonParityTest`(11) · `JacksonParity` | 消した — 比べる Jackson 2 が無い。サービスのマッパーをテストに渡す部分だけ `ServiceJson`(testFixtures)として残した。common のソースガードは `JacksonGuardTest` に改名 |
| API 仕様の生成(`OpenApiSpec`) | サービスと同じ Jackson 3 の自動設定で — コミット済みの仕様 `docs/api/*.json` は一文字も変わらない |

**残る Jackson 2** — 消せなかったものと理由:

- **`spring-boot-jackson2` は本番のクラスパスに残る。** Eureka クライアント(Spring Cloud Netflix 5.1.1)が自分の転送に Jackson 2 の変換器を使い、このモジュールを連れてくる。
  そのため Boot の Jackson 2 自動設定は今も動き、`jackson2ObjectMapper` の Bean が一つできる — 私たちのコードは注入せず(ガード: main ソースに Jackson 2 禁止)、
  HTTP · Feign の変換器はそれがあっても Jackson 3 一つ(`ServiceObjectMapperTest` がその自動設定を一緒に起動して確かめる)。無理に外す(exclude)と Eureka への登録が
  壊れ得るので、実際の Eureka で確かめるまではしない — Spring Cloud が外せば自然に消える。
- jar としてだけ残るもの: logstash エンコーダー 7.4(ログのマスク `SensitiveValueMasker` がそのインターフェースの Jackson 2 の型を受ける — main で Jackson 2 を使う唯一のファイル) ·
  jjwt-jackson · java-jwt · Avro · Eureka · AWS SDK · swagger-core(テスト)。

**試験** — 消したもの 21(互いに読む 6 · モジュール対照 12 · 旧 Bean 3) · 足したもの 6(固定した文字列 3 · マッパー Bean は一つ · コンストラクターだけの型の読み取り · ビルドガード) — バックエンド 4,018 → 4,003(マージ後 4,010)。変異 7 つはすべて失敗
(直接の依存 2 · `Jackson3Defaults` の値 3 · Feign を最後まで読む · 注文キャッシュのマッパー)。Feign の試験は Jackson 2 の変換器の代わりに「閉じ括弧で止まるデコーダー」で同じ不具合を作る。

## 3. 順序 — サービスごとに、戻せるように

1. **原文の確認**(§1)— 直す版番号の表をこのドキュメントに確定する。
2. **ブランチで一度にコンパイルが通るように** — Boot · Cloud · Gradle の版を上げてコンパイルエラーをなくす(動作は変えずに)。単体テスト 3,072 · ガードが緑になるまで。
3. **コンテナテストすべて** — DB · Kafka · Redis · Mongo · ES の経路(統合ステージ `-PcontainersOnly`)。
4. **実習クラスターに丸ごと**— サイト一周(ログイン · 検索 · カート · 注文 · 決済 · チャット)、スモーク、そして **Redis キャッシュ · Kafka メッセージの旧版 · 新版の互換**(ローリング中は二つの版が一緒に動く)。
5. **実習の測定**— browse · order の天井、GC(docs/92 X-2 · X-3 · X-14)、仮想スレッド(docs/75 §5 を移した後)、JDK 21 対 25。
6. **本番** — デプロイ前のバックアップ · リハーサル、一度に(サービスごとに分けると二つの版の Jackson · Feign が混ざる — 先に実習で混ざり方を見る)。

## 4. 戻し方

スキーマ変更をこのバージョンアップに混ぜない(ROLLBACK-SAFE のまま)— そうすれば戻しはイメージ一つ(`ops/28 --rollback`)。注意するのは **キャッシュ · メッセージの直列化**: 新しい版が書いた Redis の値 · Kafka のメッセージを古い版が読めなければ、戻した後にキャッシュを消す(`ops/44 flush-cache`)· DLT を見る。この二つを第 4 段で先に試す。

## 5. 決めること(ユーザー)

1. Boot 4 のどの系 — **推奨 4.2**(無償サポート 2027-12-31、§1-1)。4.0 は 2026-12-31 に終わる。
2. JDK — 21 のまま vs 25(Boot 4 の上で GC を比べた後、docs/92 X-14)。
3. 時期 — docs/93 §0-3 の順序で AI 検索(docs/103)· 二文字インデックス · チェックリストとの前後。
4. バージョンアップの間ほかの機能作業を止めるか(衝突 · テスト時間)。
