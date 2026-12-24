# 104. Spring Boot 4 へのバージョンアップ計画

> 🗓️ 2026-11-28 作成 · 2026-12-25 原文の確認 · 試しのコンパイル(§1-1 · §2-1) — **計画のドキュメント。コードはまだない。** 順序は docs/93 §0-3。関連: [docs/75](75-jdk21.md)(JDK 21 — 第 1 段階完了)· [docs/92](92-jvm-measurement-scenarios.md)(GC 測定 — Boot 4 の上でもう一度)· [docs/91 §2-5](91-slo-and-capacity.md)(スループット目標)。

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
