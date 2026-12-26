# ecommerce-msa

**日本語** | [English](README.en.md)

Spring Cloud ベースのマイクロサービス EC サイトです。**実際に本番運用しています。**
機能を作った記録よりも、**壊れていたものをどう見つけ、なぜそう直し、どう再発を防いだか**を残すことを重視しました。

🌐 **本番サイト** — https://www.ysyproject.com （k3s 6 ノード：OCI 5 台〔アプリ · 主 DB · DB スタンバイ · Redis レプリカ · HPA 実験用〕＋ 自宅 1 台〔frontend〕 · Cloudflare Tunnel）

🧭 **5 分で確かめる** — 主張と、それを確かめる場所（本番での確認コマンド · コード · テスト）だけを 1 枚に: [INTERVIEW-GUIDE.md](INTERVIEW-GUIDE.md)

---

## なぜ作ったのか

クラウドの技術で、**商用に耐える水準の Web サービス**を作る。
その過程を記録に残して、開発者として伸びる。これが始めた動機です。

もう一つ、確かめたかったことがあります。
**AI によるコーディングと、これまでの開発経験から来る判断を組み合わせたときに、
開発の速さと費用がどう変わるのか**です。
生成されたものをそのまま使うのではなく、どこを受け入れてどこを捨てるかは自分で決める。
その形を、実際に運用まで持っていく規模で試したいと思いました。

「作れる」と「運用できる」は別だと考えています。
だから作るところで止めず、**本番に出して、壊れて、直して、また出すところまで**を
一人でやっています。

記録を重く見るのは、ゲーム業界にいた頃からの習慣です。
オンラインゲームのクライアント開発では、何をどう変えて描画がどれだけ速くなったのかを
数字で残さないと、次の判断ができません。
見ている対象が GPU から DB に変わっても、やり方は同じです。

2015年から韓国の公的機関で11年、最近6年間は仕様書の残っていないシステムのソースを読み解く側にいました。
引き継ぐ側から見ると、残っていてほしいのは機能の一覧ではなく、
**なぜそう直したのか**のほうです。
**その11年のあいだも、エンジニアとしての見方は変わっていません。**

### 進め方

```
作る  →  壊れているものを探す  →  原因を特定する  →  直す
              （レビュー・負荷試験・障害注入）              ↓
                                            元に戻すと失敗する試験を付ける
                                                        ↓
記録に残す  ←  測る  ←  本番に出す  ←──────────────┘
```

- **「直した」と言う前に、元に戻して失敗することを確認します。** 直したつもりの修正が、
  実は何も変えていなかったことが何度もありました
- **測っていないことは「未検証」と書きます。** 推測と測定結果を同じ文体で書かない
- **測定そのものを疑います。** 自分の計測を100倍読み違えていたこと、CI と時間が重なった
  測定を無効にして取り直したことが、記録に残っています

測ったことと、測り方を間違えていたことは記事にしています
（[Zenn](https://zenn.dev/ruke79)）。

---

## 目標と現在地

目標は **「小規模でも商用に耐える EC サイト」** です。
機能が一通り動くことではなく、**お金を受け取って、壊れたら気づいて、戻せる**ところまでを自分で持つことを基準にしています。

### できていること

- **本番で動いています** — 独自ドメイン・HTTPS・インバウンドポート 0（Cloudflare Tunnel）
- 会員（メール認証・2FA・パスキー・アクセストークンの即時失効）、商品・検索・カート、
  注文（Saga・在庫予約・冪等キー）、返金・返品、分割配送・国際配送
- 決済の経路は4つ実装済み（PayPal・Stripe・PortOne・銀行振込）
- **運用** — SLO 5 本とエラーバジェット、障害の種類ごとのアラート、
  毎日のバックアップと復元訓練、スモークが通らなければ自動で戻るデプロイ
- **セキュリティ** — サービス間 mTLS、外向き接続の NetworkPolicy、本番 Secret は SOPS の暗号文

### まだできていないこと

商用に必要で、いま欠けているものを正直に並べます。

| | いまの状態 |
|---|---|
| **実際の決済** | Stripe・PayPal はテストモード。実際にお金が動くのは銀行振込だけです |
| **法定ページ** | 特定商取引法に基づく表記・利用規約・プライバシーポリシー・返品/返金規定がありません。フッターの「利用規約」「プライバシーポリシー」は**リンクのない文字**です（`frontend/src/pages/Footer.jsx`） |
| **配送業者** | シードされているのは韓国の4社だけです（`V3__seed_carriers.sql`）。本番は JPY・日本決済なので噛み合っていません |
| **売る商品** | ありません。本番の商品 200 万件はデモデータです |
| **事業者登録・決済事業者の審査** | 技術ではなく事業側の話です |

### どこで線を引いているか

「実際に売る」には事業者登録・商品・決済事業者の審査が要ります。これはコードの外です。
技術側で閉じられるのは **「契約さえあればすぐ切り替えられる状態」** までで、
そこが上の表の最初の3行です。いまはその手前にいます。

---

## 3分で見るなら

**① 図** — [アーキテクチャ](#アーキテクチャ)（Mermaid 1枚）

**② 直した3件**（詳しくは[主な事例](#主な事例--問題--原因--解決--検証)）

| | Before → After |
|---|---|
| ログインさえすれば、**支払わずに注文が完了した** | 認可の穴。直したうえで、戻すと失敗するテストを付けました |
| 商品 1,000 万件で**検索が落ち、ホームまで 5xx になった** | 8時間の混在負荷で失敗 **最大 4.64% → 0.0003%**（ラボ）。本番の毎日の読み取り試験も 2026-12-04 に **エラー 0 / 10,801 · p99 27ms** で通りました |
| 負荷試験 43 回。サーバーもコネクションプールも増やして効かず | 1リクエストの CPU を削る修正だけが効いた。成功リクエスト **310万 → 405万件（+31%）** |

**③ なぜそう決めたか** — [docs/62 技術事例集](docs/62-engineering-casebook.md)（事例23件）·
[docs/23 インフラの判断](docs/23-infrastructure-decision.md)

**④ コードとテストへの直リンク**

| 見たいもの | ファイル |
|---|---|
| 検索が他の画面を巻き込まないための同時実行の制限 | [`SearchBulkhead.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/service/SearchBulkhead.java) |
| 同じキーの再計算を1回にまとめる（`sync = true` が効かなかったので自分で書いた） | [`SingleFlightCache.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/config/redis/SingleFlightCache.java) |
| 在庫予約（gRPC · 期限の伝播） | [`StockReservationGrpcService.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/grpc/StockReservationGrpcService.java) |
| 注文の状態は1か所でしか変えない（同じトランザクションで Outbox に書く） | [`OrderStatusChanger.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/order-service/src/main/java/com/project/order_service/service/OrderStatusChanger.java) |
| **コネクションを握ったまま外部を呼んでいないか**を見るテスト | [`CartConnectionHoldTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/CartConnectionHoldTest.java) |
| **金額はサーバーが決める**（本文の値を信じない）ことを見るテスト | [`CartServerAuthoritativeTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/service/CartServerAuthoritativeTest.java) |
| **外部呼び出しの回数**を数えるテスト | [`CartCatalogCallCountTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/service/CartCatalogCallCountTest.java) |

測ったことと、測り方を間違えていたことは記事にしています — [Zenn](https://zenn.dev/ruke79)

---

## ひと目でわかる

| | |
|---|---|
| 構成 | Spring Boot アプリ **13 個**（ドメイン 10 + ゲートウェイ・Eureka・Config）+ React 18 SPA |
| 運用 | k3s 6 ノード — OCI Ampere（arm64 · サーバー · アプリ · Kafka · Redis プライマリ · Sentinel 2 つ）· DB ノード（PostgreSQL 主 DB — 2026-12-08 から）· 同じ VCN のデータノード（PostgreSQL スタンバイ）· 状態ノード（2026-12-13 参加 — 2026-12-17 から Redis レプリカ · Sentinel 1 つ、キャッシュシャード · Kafka 用）· アプリノード（HPA 実験のときだけ）· 自宅のリモートノード（frontend だけ、k3s 内蔵 WireGuard）· **インバウンドポート 0**（Cloudflare Tunnel）· サービス間 **mTLS**（サービスごとの証明書、cert-manager で自動更新） |
| セキュリティ | サービス間 mTLS · 身元ヘッダー enforce · **アクセストークンの即時失効**（ログアウト · パスワード変更の直後から 401）· 二段階認証（TOTP · SMS）とリカバリーコード · actuator は**管理ポートに分離** · 外向き接続の NetworkPolicy · 本番 Secret は **SOPS の暗号文**でリポジトリに |
| 可観測性 | **SLO 5 つ**（可用性 · レイテンシ）と 14 日のエラーバジェット警報 · サイト外からの監視 · トレースから作る RED ダッシュボード · GC · コンシューマー遅延の指標 · critical 警報 26 個のランブック（[docs/124](docs/124-alert-runbook.md)） |
| テスト | バックエンド **3,668 件** · フロントエンド **1,167 件** · 設定ガードレール **B-1 〜 B-73 · B-75 · B-76 · B-77 · B-78 · B-80 〜 B-108 · B-110 ~ B-127**（元に戻して失敗することを確認した回帰ガード） |
| デプロイ | GitHub Actions — コミット SHA タグのイメージを**一度だけ**ビルド（amd64・arm64）→ 統合・受け入れテスト → **承認** → 本番ノードのランナーがデプロイ。スモーク失敗時は**自動ロールバック** |
| 決済 | PayPal · Stripe · PortOne V1/V2 · 銀行振込 · バーチャル口座、部分返金 |
| 多言語 | 韓国語 · 日本語（画面の文言 1,091 箇所、サーバー応答の文言 約 290 件） |
| ドキュメント | 設計・障害分析 **124 本**（[docs/](docs/README.md)）· 設計仕様 **5 本**（ユースケース · クラス · 業務プロセス · シーケンス/状態 · DB リレーションの決定 — [docs/design/](docs/design/01-use-cases.md)）· 運用スクリプト **69 本**（[ops/](ops/README.md)） |

---

## アーキテクチャ

```mermaid
flowchart TB
    B["Browser"] -->|HTTPS| CF["Cloudflare Tunnel<br/>インバウンドポート 0"]
    CF --> FE["React 18 SPA<br/>(nginx)"]
    CF --> GW["API Gateway<br/>JWT 検証 · 身元ヘッダーの書き換え · Rate Limit · Circuit Breaker"]

    subgraph Platform[" "]
        EUREKA["Eureka"]
        CONFIG["Config Server"]
    end

    subgraph Services["ドメインサービス — 相互に mTLS（サービスごとの証明書 · パスごとの許可リスト）"]
        USER["user<br/>認証 · 2FA · レビュー"]
        CATALOG["catalog<br/>商品 · 検索 · 在庫予約"]
        CART["cart"]
        ORDER["order<br/>Saga オーケストレータ · 返金"]
        PAY["pay"]
        COUPON["coupon"]
        CHAT["chat<br/>STOMP · カスタマーサポート"]
        NOTI["notification<br/>SMS · メール"]
        DELIVERY["delivery<br/>配送追跡"]
        PROJ["saga-projection<br/>Kafka Streams"]
    end

    GW --> USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY & PROJ

    KAFKA{{"Kafka<br/>Transactional Outbox · DLT"}}
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY <--> KAFKA
    KAFKA --> PROJ

    PG[("PostgreSQL<br/>サービスごとの DB · Flyway")]
    ES[("Elasticsearch<br/>nori")]
    MONGO[("MongoDB")]
    REDIS[("Redis")]
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY --> PG
    CATALOG --> ES
    CHAT --> MONGO
    GW & USER & CATALOG & CART --> REDIS

    ORDER -->|"決済確認 · 返金"| PSP["PayPal · Stripe · PortOne"]
    DELIVERY --> CARRIER["配送業者 API"]
    NOTI --> SMTP["SMS · SMTP"]
```

- **同期の照会は OpenFeign、状態の変更は Kafka。** 複数サービスにまたがる決済は order が Saga で調整し、
  イベントは Transactional Outbox（`FOR UPDATE SKIP LOCKED` + コミット直後のリレー）で
  「DB には書けたのにイベントが出ていない」を防ぎます。
  在庫予約とクーポン見積もりは設定ひとつで gRPC（mTLS · 期限の伝播）でも呼べ（既定は HTTP）、gRPC 側もサーキットブレーカーの後ろにあり、Pod ごとに呼び出しを分けるロードバランシングも備えました（本番はまだ HTTP — [docs/66](docs/66-grpc-stock-reservation.md)）。
- **身元はゲートウェイが検証したトークンからだけ取る。** クライアントが送った `User-Id` などのヘッダーは消して書き直します。
  リクエスト本文の id・email は身元として使いません。
- **可観測性** — OpenTelemetry（OTLP → OTel Collector → Jaeger · span_metrics）· Prometheus · Grafana · Alertmanager · Loki。OpenTelemetry デモと同じ構成で、ログの traceId · レイテンシグラフの点（exemplar）からトレースへ、トレースからログ · RED メトリクスへ往復できます。トレースに載る資格情報（URL のクエリ · JWT · メール）は保存前に Collector が消します（[docs/63](docs/63-opentelemetry.md)）。

---

## 観測 — トレースから作る RED ダッシュボード

![Grafana — ecommerce-msa Tracing RED(span_metrics)](docs/images/tracing-red-dashboard.webp)

実習クラスタに長時間の負荷(毎秒 ~210 リクエスト、2026-10-22)をかけた 6 時間です。サービスごとに指標を埋め込まず、**トレースのスパンから
リクエスト率 · エラー率 · レイテンシ(RED)を作ります** — OpenTelemetry Collector の spanmetrics → Prometheus([docs/63](docs/63-opentelemetry.md))。

- **リクエスト率** — ゲートウェイ · catalog が毎秒 211 で平らで、書き込みのサービス(注文 · 決済 · クーポン …)は毎秒 0.5 前後です
- **エラー率** — サーバースパン基準で最大 0.03%(開始直後のウォームアップ)、その後は 0 付近です
- **p95 レイテンシ** — 点(exemplar)をクリックすると、そのリクエストのトレースが Jaeger で開きます。エラー · 遅いトレース · お金が動いたトレースはすべて残します(テールサンプリング)
- **Kafka の発行 · 消費** — 同じ画面でイベントの流れまで見られます

---

## 主な事例 — 問題 → 原因 → 解決 → 検証

### 1. 💳 ログインさえすれば、支払わずに注文が完了した

- **原因:** サーバーがブラウザの「支払った」をそのまま信じていました。
- **解決:** 決済会社の API をサーバーから再照会し、**DB に保存した金額**と通貨を突き合わせます。決済 id はユニーク制約で再利用を防ぎます。設定が空なら決済を拒否します（fail closed）。
- **拡張:** 決済手段を 1 つのポートに切り出し、PayPal · Stripe · PortOne V1/V2 · 銀行振込 · バーチャル口座を載せました。部分返金は決済会社側の残高照合（`checksum` / `currentCancellableAmount`）で、**同じ返金が二度出ない**ようにしています。
- **検証:** Stripe は本番で決済と返金まで確認しました。
- → [docs/35](docs/35-payment-verification.md) · [docs/49](docs/49-payment-providers.md)

### 2. 📦 最後の 1 個を 2 人が決済できた

- **原因:** 決済から在庫の引き当てまでの間、在庫を押さえるものがありませんでした。
- **予防:** 注文作成時に 30 分間在庫を予約します。
  - すべて押さえるか、何も押さえないかのどちらかです。SKU をソートしてからロックし、デッドロックを避けます。
  - 決済の引き当てと**同じトランザクションで**確定します。
  - 銀行振込は入金期限まで予約を延長します。
- **補償:** それでも足りなければ、不足分だけ自動で部分返金し、アラートを送ります。銀行振込は手動返金に回します。
- → [docs/59](docs/59-stock-reservation.md) · [docs/53](docs/53-restock-and-sold-out.md)

### 3. 🔁 レプリカを 2 台にしたら、イベントが 100% 重複発行された

- **原因:** Outbox のポーラーがレプリカごとに同じ行を読んでいました。同時トランザクションのテストで再現しました。
- **解決:** `FOR UPDATE SKIP LOCKED` で行を取り合わないようにしました。
- **その後見つけたこと:** 決済から `PAID` になるまで約 12 秒かかっていました。Saga が遅いのではなく、**10 秒間隔のポーラーを 2 回**またいでいたのが原因です。
  - 間隔を縮めるのではなく、コミット直後にリレーを 1 回走らせ、ポーラーは安全網として残しました。
- → [docs/21](docs/21-horizontal-scaling.md) · [docs/56](docs/56-saga-latency.md)

### 4. 🧯 新しくクローンすると、サービスが 1 つも起動しなかった（0 / 8）

- **原因:** コンパイルもレビューも通るのに、起動すると落ちる欠陥が 29 件ありました。
  - MySQL Dialect で PostgreSQL の DDL を生成していた。
  - 元の作者の PC のパス（`file:E:/…`）がハードコードされていた。
  - パーティションキーのタイムゾーンが `Asia/Seoul` に固定されていた。
- **解決:** すべて直し、**設定ガードレールテスト**を作りました。いまは B-127 まであり、どれも元に戻して失敗することを確認しています。
- **いちばん多かった欠陥は「設定済みに見えて、実は効いていない」ものでした。**
  - Feign のタイムアウトが、Spring Cloud 4 で変わったプレフィックスのせいで**適用されておらず**、デフォルト（接続 10 秒 · 読み取り 60 秒）で動いていた。
  - アラートの受信先がプレースホルダーのままで、アラートがどこにも届いていなかった。
- → [docs/14](docs/14-boot-test-findings.md) · [docs/37](docs/37-transaction-boundary-audit.md) · [docs/22](docs/22-alerting-and-backup-automation.md)

### 5. 🔒 4 サービスの IDOR、ヘッダー偽装、git 履歴に残った資格情報

- **原因:** クライアントが選べる値を、身元・金額・レートリミットのキーとして使っていました。IDOR、無料注文、制限の回避はすべてこの 1 つの根から来ていました。
- **解決:**
  - 判定を 1 箇所にまとめ、「他人のものを要求したら拒否」をテストで固定しました。
  - git 履歴の資格情報は、履歴を消しても解決しません。**失効させたうえで、実際にログインして通らないこと**を確かめました。
  - サービス間の呼び出しは、**サービスごとの証明書（CN = サービス名）**で判定します。観察モードで動かしてから強制モードに切り替えました。「どのサービスがどの内部パスを呼べるか」を決めるパスごとの許可リストと身元ヘッダーも、観察モードで違反 0 を確かめてから強制にしました（2026-10-26）。
  - NetworkPolicy は受信をデフォルト拒否、外向きはサービスごとに必要な先だけを開けます（2026-11-23 本番適用）。
- → [docs/27](docs/27-security-review.md) · [docs/30](docs/30-git-history-secret-exposure.md) · [docs/54](docs/54-improvements-vs-practice.md)

### 6. 🚚 テストしたバイナリと、デプロイしたバイナリが別物だった

- **原因:** テスト用とデプロイ用に、イメージを別々にビルドしていました。
- **解決:** コミットステージで**一度だけ**ビルドし、そのイメージで統合・受け入れテストまで回します。
  - タグはコミット SHA です。
  - デプロイは 1 本のスクリプト（`ops/28-deploy.sh`）で行い、環境は引数で渡します。人が手でデプロイしても CI がデプロイしても同じ経路です。
  - 戻せないマイグレーションを挟む場合はロールバックを拒否します。
  - スキーマ変更は expand-contract で複数リリースに分け、無停止で入れます。
- → [docs/36](docs/36-deployment-pipeline.md) · [docs/55](docs/55-zero-downtime-migrations.md)

### 7. 🧪 モックのテストは通るのに、本番で壊れた

- **症状:**
  - カートに入れても保存されなかった。`merge` には PERSIST のカスケードが効きません。
  - レビューは保存できるのに読み出せなかった。エンティティにデフォルトコンストラクタがありませんでした。
  - いいねが 1 から 0 に戻った。JS が 19 桁の TSID の末尾を丸め、存在しない id でリクエストしていました。
- **解決:** リクエストごとに別のトランザクションを開く**実 JPA テスト**を加え、デフォルトコンストラクタはガード（B-69）で、ブラウザに出す id は文字列でのシリアライズで固定しました。
- → [docs/61](docs/61-adding-a-service.md) §1

---

## サービス構成

| サービス | 役割 | ストレージ |
|---|---|---|
| gateway-server | JWT 検証、**ログアウト済みトークンの即時拒否**、身元ヘッダーの書き換え、レートリミット、サーキットブレーカー、内部エンドポイント（actuator・API 仕様）の遮断 | Redis |
| user-service | 会員登録（メール認証）、ログイン（アカウントロック · 2FA（TOTP · SMS）· リカバリーコード · リフレッシュトークンのローテーション · 多重ログイン検知 · 漏えいパスワードの変更勧告）、レビュー | PostgreSQL · Redis |
| catalog-service | 商品、検索（nori 形態素解析）、在庫予約、再入荷通知 | PostgreSQL · Elasticsearch · Redis |
| cart-service | サーバー基準のカート（端末間で同期） | PostgreSQL · Redis |
| order-service | 注文、**Saga オーケストレータ**、決済確認、返金・返品、購入確定 | PostgreSQL |
| pay-service | 決済記録、Outbox | PostgreSQL |
| coupon-service | クーポンの発行、見積もり、使用 | PostgreSQL |
| chat-service | 友だちチャット、カスタマーサポート（STOMP） | PostgreSQL · MongoDB |
| notification-service | SMS（韓国・日本の番号 · 二段階認証コード）、トランザクションメール、通知 | PostgreSQL |
| delivery-service | 分割配送、国際配送（通関）、配送追跡（17TRACK — 状態ごとのポーリング + 署名検証付き Webhook） | PostgreSQL |
| saga-projection | Saga のイベントを Kafka Streams で集め、注文の進み具合を照会 | Kafka Streams の状態ストア |
| autocomplete-service | 検索語の自動補完 — Trie(専用 Redis) · ES(completion) の二つのエンジンをフラグで比較、辞書は catalog(ESCI の検索語 · カタログの語 · 検索ログの候補) | 専用 Redis · Elasticsearch(派生物のみ) |
| eureka-server · config-server | サービスディスカバリ · 設定 | — |

---

## 機能 — EC サイトとして何ができるか

| 領域 | できること |
|---|---|
| **探す** | カテゴリ · サブカテゴリの階層 · 絞り込み（価格帯 · 色 · サイズ · ブランド · スタイル）· 形態素解析による名前検索（nori）· 企画展 · 再入荷通知 · レビューと評価 · お気に入り |
| **カート** | サーバー基準なので端末をまたいで同じ中身。チェックアウトの時点で**価格と在庫を取り直す**ので、カートに入れた時の値段で決済されることはありません |
| **注文** | Saga オーケストレーションで在庫予約 · クーポン · 決済 · 配送を調整し、失敗したら補償。**冪等キー**で二重注文を防ぎ、**注文ごとに決済窓は一つ**（別タブで開き直しても二重決済にならない）· クーポンは決済を始めた注文が排他的に握ります |
| **決済** | PayPal · Stripe · PortOne V1/V2 · 銀行振込 · バーチャル口座。部分返金 · 返品 · 購入確定。二重決済は拒否したうえで**警報**を出します（お金は人が確認して戻す） |
| **配送** | 分割配送（箱ごとの状態）· 国際配送（通関）· 配送追跡（17TRACK — 状態ごとのポーリング + 署名検証付き Webhook）· **品切れの一部キャンセル**（あるものだけ送り、残りを返金） |
| **会員** | メール認証 · ソーシャルログイン · 二段階認証（TOTP · SMS）· リカバリーコード · パスキー（WebAuthn）· 多重ログイン検知 · 漏えいパスワードの変更勧告 · **ログアウトした瞬間からアクセストークンが 401** |
| **接客** | 友だちチャットと 1:1 カスタマーサポート（STOMP）。Pod を増やしても全員に届くよう Redis で配信します |
| **管理** | 商品の一括登録（CSV + 画像、途中で失敗しても落とさず続ける）· バナー · 企画展 · 注文と返金の管理 · 在庫 |
| **多言語** | 韓国語 · 日本語。画面の文言だけでなくサーバーの応答も。日本語入力は NFKC で正規化します（検索 · メール · 電話番号） |

---

## 技術スタック

- **Back End** — Java 21（Temurin 21.0.13 — 2026-11-28 に 17 から、docs/75）· Spring Boot 3.5 · Spring Cloud 2025.0（Gateway · OpenFeign · Eureka · Config）·
  Spring Security · Spring Batch · Kafka · Kafka Streams · PostgreSQL · Flyway · Elasticsearch（nori）·
  MongoDB · Redis（Redisson）· Testcontainers
- **Front End** — React 18 · React Query v5 · Redux Toolkit · Tailwind CSS · Material UI · Webpack 5 ·
  Jest + Testing Library
- **Infra** — k3s · kustomize · cert-manager · Cloudflare Tunnel · GitHub Actions · GHCR（amd64 · arm64）·
  OpenTelemetry（Collector · Jaeger）· Prometheus · Grafana · Alertmanager · Loki · blackbox-exporter ·
  NetworkPolicy（内向き · 外向き）· SOPS + age · k6

---

## テストと品質の仕組み

- **バックエンド 3,668 件** — 単体テストと実 JPA テスト（H2）です。CI の統合ステージでは、Testcontainers（PostgreSQL · Kafka · Redis など）と Saga の E2E がさらに走ります。
- **フロントエンド 1,167 件** — 画面の動作テストのほかに、コードの構造を検査するガードがあります。
  - 画面にハードコードされた文言がないか（構文木で探します）
  - import パスが webpack と jest で同じように解決されるか
- **設定ガードレール（B-1 〜 B-73 · B-75 · B-76 · B-77 · B-78 · B-80 〜 B-108 · B-110 〜 B-127）** — 設定ファイルとコードを読み、「起動して初めてわかる欠陥」をビルドの段階で捕まえます。例:
  - 戻せないマイグレーションなのに `ROLLBACK-UNSAFE` の宣言がない
  - Feign が呼ぶ内部パスが mTLS の許可ルールにない
  - 証明書の更新後にサービスを再起動させるアノテーションが抜けている
  - 外部を必要としないサービスのコードに外部アドレスが現れた · どの外向き接続ポリシーにも入らない Pod がある（B-117）
  - コミットした Secret の暗号文に平文の値が混ざっている（B-118）· actuator がアプリのポートで開いている（B-119）· 共用 Redis のアドレスを手で作り Sentinel 設定を無視している（B-123）· キャッシュがセッションと同じ共用 Redis に戻る道 — 二つ目のキャッシュマネージャ · カートの直接書き込み · 寿命なしキャッシュ · IP アドレスのシャード（B-124）· 決済の複式簿記元帳を書き換える · お金が動く経路が仕訳を漏らす（B-125）
- **SLO ルールのテスト** — 警報 · 記録ルールを promtool で試験し、ヒストグラムの境界とルールの `le` がずれていないかをガードが見ます。
- **CI のシークレットスキャン** — 入れてから消したシークレットまで、コミット範囲単位で探します。

---

## 検証用データセット — 商品 200 万件と Amazon ESCI

商品データは実際の販売データではなく、自前の Python 生成器で作ったデモです — 本番 DB（www.ysyproject.com）に **200 万件**、実習クラスタに 1,000 万件。実習ではそのうち **200 万件に Amazon Shopping Queries Dataset（ESCI）の実際の文章**（説明 · 仕様 · Q&A）を重ね、文章のない 200 万件と並べて、検索 · 自動補完 · 多言語検索を本物に近い文章で測っています。

| データ | 出典 · ライセンス | 量 | 道具 | 適用 |
|---|---|---|---|---|
| 商品の骨格（カテゴリ · 名前 · SKU · サイズ · 色 · 価格） | 自前の生成器 `ops/tools/generate-catalog-data.py`（百貨店式の分類 · 名前は「ブランド 形容詞 名詞 型番」） | 商品 200 万 · 大分類 20 · 小分類 約 120 · サイズ行は 1 商品あたり約 3 | 生成器の `--copy`（PostgreSQL へ直接 COPY） | 本番 200 万 · 実習 1,000 万 |
| 商品説明 | ESCI（us）の**同じ商品の種類**の実際の説明 · 箇条書き — ブランド名はこの商品のブランドに置き換え、1,000 字で語の境界まで、付属品は除く | ESCI 1,928,268 件 · 生成 71,732 件（ESCI にその種類がない名詞） | `esci-data.py describe` · `ops/69 describe` | 実習（本番は任意） |
| 仕様 · Q&A | ESCI の箇条書きを「名前: 値」で 1 商品 5 〜 15 行 · Q&A は 0 〜 3 件（85% は 0） | 実習の 200 万件: 仕様 1,908.9 万行 · Q&A 37.3 万件 | `esci-data.py details` · `ops/69 details` | 実習（本番は ESCI なしの構造行 · 生成文 1,363 万行） |
| 韓国語 · 日本語の名前の別名 | 生成器の語 566 個を訳した語表（韓国語 · 日本語 · 日本語の読み） | 生きている全商品の `name_ko` · `name_ja` | `ops/tools/catalog-i18n.tsv` · `ops/69 names` | 本番 · 実習 |
| 自動補完の辞書 | ESCI の検索語のうち商品名にそのまま入るもの 501 · 日本語の別名に入る日本の Amazon 検索語 + カタログの語（英 · 韓 · 日） | 6,145 行（英語）+ 韓国語 · 日本語 | `esci-data.py seed` · `ops/69 seed` | 本番 · 実習 |

- **ESCI**: [amazon-science/esci-data](https://github.com/amazon-science/esci-data) — Apache-2.0、商品 約 180 万 · 検索語 約 13 万（us · es · jp）。parquet は pip のない作業 PC でも読めるよう、標準ライブラリだけの読み取り器 `ops/tools/parquet_lite.py` で読みます。
- **実習の比べ方**: 1,000 万件のうち id 1,000,001 〜 3,000,000 の 200 万件に ESCI の仕様を入れ、3,000,001 〜 の 200 万件（同じ生成器の分布）は入れずに、二つを交互に測ります。仕様の分だけ詳細の応答 +55% · catalog の CPU +14 〜 16%（[docs/83 §2.9](docs/83-load-test.md)）。
- 個人情報はありません。ユーザー · 注文のデモデータも生成器です。

**インデックス**

| どこ | 設定 | 何のため |
|---|---|---|
| PostgreSQL · 名前検索 | `pg_trgm` GIN — `search_key(name)`（NFKC + 小文字）· `search_key(name_ko)` · `search_key(name_ja)` の三つを BitmapOr（V23 · V27） | 英 · 韓 · 日のどれで打っても同じ商品 |
| PostgreSQL · 2 文字の語 | `name_ngrams` GIN（V29） | trigram が絞れない `가방` · `財布` |
| PostgreSQL · 一覧 · 絞り込み | `(category_id, product_id)` · 生きている商品の部分インデックス（V20 · V21）· カテゴリ + ブランド（V28 · V30）· 色 · サイズ · 詳細の `filter_keys` 配列 GIN（V31 · V32） | カテゴリ一覧 · フィルター検索を最後まで走査しない |
| Elasticsearch · 商品 | シャード 1 · レプリカ 0 · `korean_analyzer`（nori、`decompound_mode: mixed`）· `japanese_analyzer`（kuromoji）· standard の多言語フィールド · 正規化 `lc` · `dynamic: strict` · 色 · サイズ · 価格は nested · 世代 + 別名 `products-read` / `products-write`（[docs/112 §4](docs/112-es-product-search-design.md)） | 形態素 · 関連度 — PostgreSQL と同じ問い合わせで比べる |
| 自動補完 | Trie（専用 Redis — 検索語 · 読み · カタカナをひらがなにした形の接頭辞）と ES completion（別名 `ac-suggest`） | ひらがな入力（変換前）でも候補が出る |

**目的**
- 生成した名前だけでは説明が短く、インデックス · 詳細画面の重さが実際と違う — 本物の文章の長さと分布で検索の費用を測る。
- 多言語検索 — 韓国語 · 日本語の別名と日本の Amazon 検索語で、ハングル · ひらがな · カタカナ · 漢字の入力を試す。
- PostgreSQL と Elasticsearch を、同じ商品 · 同じ問い合わせ（`ops/tools/limit-set.py` の固定リスト）で比べる。

**限界**: 訳は人が検収していません（生成器の語の組み合わせなので不自然な組み合わせもそのまま）。ESCI の箇条書きが種類とずれることがあります。Q&A は ESCI になく、仕様から作った短い形だけです。詳しくは [docs/105 §15-2 · §16](docs/105-autocomplete.md)。

## セキュリティ点検 — 外部攻撃者の視点で 5 領域

公開経路は Cloudflare トンネル → ゲートウェイ（ClusterIP）の 1 本だけです。その入口から悪用できる経路を 5 領域に分けてコードと設定を点検しました。**致命的 · 高リスクの外部悪用経路はありませんでした。** 各領域の主な防御は次のとおりです。

- **① エッジ（ゲートウェイ）** — JWT は署名を実際に検証し（`alg=none` · HS/RS 混同を拒否）、アクセストークン以外（リフレッシュ）を Bearer として弾きます。クライアントが送った `User-*` 偽装ヘッダーは二重に除去してから検証済みの値だけを書き、`/internal/` · actuator · swagger は外部から到達できません（管理ポート 9180 · ルートフィルタ）。CORS はワイルドカードなし、レート制限キーは偽装できません。
- **② 認可 · IDOR** — 身元は本文の id · email ではなくゲートウェイの `User-Id` だけ、他人の資源は 403 ではなく 404、管理者判定は**デコード済みパス**（`%61dmin` · `;x=1` 回避は閉）。リフレッシュトークンのアクセス流用 · ロールクレーム偽装は遮断し、役割は DB から読みます。
- **③ インジェクション · 逆直列化 · SSRF** — SQL は全てバインド（QueryDSL · 名前付きパラメータ、文字列連結ゼロ）、Kafka の JSON は信頼パッケージの許可リスト（`*` 禁止 · ガード B-115）、外向きの接続先は全て固定設定で本文由来の URL はありません。リンク · 画像 URL はスキーム検証（`javascript:` · 内部ホスト拒否）。SpEL · テンプレートインジェクションの経路なし。
- **④ 秘密情報 · インフラ露出** — Secret は SOPS + age の暗号文が原本（平文は非コミット）、外部入口は ClusterIP の 1 本のみで `LoadBalancer` · `NodePort` · `hostPort` はガード（B-85）で禁止、JVM オプションに秘密を載せず（stderr に出さない）、サービス間は mTLS。config-server はパスワードなしで設定 · 復号 API を拒否します。
- **⑤ 決済 · Webhook** — 金額 · 割引 · 送料はサーバーが自分の DB から算出し、本文の金額 · 価格は読みません。Webhook は HMAC 署名を**定数時間比較**し（Stripe · PortOne V2）、確認時はプロバイダに再照会して金額 · 通貨 · 所有者 · 注文の一致を検証、クーポンは悲観ロックで二重使用を遮断します。

点検で残ったのはいずれも**軽微な堅牢化項目**（クラスタ内部に限られる既知の論点 · 観測スタックの app 層認証 · Webhook 再送の重複排除など）で、外部から悪用できるものではありません。コードのコメントは防御とその経緯を日本語併記で残しています（[docs/27](docs/27-security-review.md) · [docs/57](docs/57-remaining-priorities.md)）。

---

## 正直に — まだ足りないもの

- **客の経路はまだ Ampere 1 台にあります。** 2026-12-08、PostgreSQL の主 DB を同じ VCN の DB ノードへ移しました（旧主 DB の最後の WAL まで受け取ってから昇格 — 書き込み停止は切り替えの瞬間だけ）。それでも k3s サーバー · アプリ 13 個（ほとんど 1 個ずつ）· Kafka · 共用 Redis · トンネル · 観測スタックは Ampere にあり、Ampere が落ちるとサイト全体が止まります。DB ノードが落ちると、データノードのスタンバイを手で昇格するまで書き込みが止まります（RPO 数秒）。しかも主 DB が落ちたという警報がまだありません — 2026-12-19 の実習再現で DB の警報は 0 で、いまはお客様 · 合成リクエストの SLO 警報だけが頼りです（[docs/125 §10-1](docs/125-postgres-ha-cluster-plan.md)）。そのため SLO は月 99.5%（検索 99%）までしか約束せず、99.9% は外部監視 · 昇格リハーサル · アプリノード常時化 · Kafka · Redis の切り離しの後に置いています。コストを優先した判断です（[docs/91 §7](docs/91-slo-and-capacity.md) · [docs/114 §4-6](docs/114-db-node-separation-plan.md) · [docs/23](docs/23-infrastructure-decision.md) · `k8s/91`）。
- **HPA は本番で実験しましたが、常時は有効にしていません。** アプリノード（x86 2 OCPU）を付けて gateway · catalog を 3 まで広げると、本番の読み取り天井は毎秒 94.5 → 945.6 リクエスト（p99 122ms）まで上がりました — 伸びたのは CPU ではなくバルクヘッドの枠です。2 回目は開始直後の集中 · 共用 Redis の AOF 書き込み停止（最大 734ms）· keep-alive の偏りで 5xx 0.102% と SLO を少し超え、その 3 つを直した 3 回目（2026-12-06 — 立ち上げ 3 分 · 流入制限専用 Redis · CPU 目標 120%）は毎秒約 490 リクエストを 60 分間 5xx 0.000% · p99 28ms で守りました（測定中に catalog の Pod を 1 つ退避させても 0）。アプリノードなしのいまの本番の天井はステップ 80 · 毎秒約 354 リクエスト（2026-12-18 — 11-23 の 174.6 から倍）で、最初の限界は catalog の Pod 1 つ（1 コア CPU 95% · DB プール 5）のため、ゲートウェイのバルクヘッド 25 → 50 はかえって悪化し（ステップ 80 の p99 51 → 206ms）25 のままにしました（[docs/91 §4-2-1](docs/91-slo-and-capacity.md)）。常時にしない理由: アプリノードの常時起動（月 約 $55）は 99.9% へ向かう段階として残してあり、アプリノードのトレースが抜けます（[docs/107 §7](docs/107-hpa-trial-app-node.md)）。
- **毎日の本番トラフィック試験が本番の弱点を見つけ、2026-12-04 に初めて基準を通りました。** 初回の自動実行（2026-11-30）で、catalog の接続プール 3 = 検索バルクヘッド 3 のため遅い検索 3 件がプールを丸ごと握り、ホーム · 商品まで約 1 分 503 になりました。閉じるまでに5つ直しています — バルクヘッド = min(設定, プール − 2)、catalog だけプール 5、サブカテゴリに無い値は DB に聞かない、ブランドを前方一致にしてインデックスに乗せる（同じ組み合わせが 8.2 秒 → 20ms）、名前検索の実行計画をそのクエリの間だけ固定（ラボ 1,000 万件 · 検索語 200 個で p95 4.03 → 0.35 秒）。最後まで残った「本番だけラボの4倍遅い」原因は **postgres Pod のメモリ上限 512Mi · `shared_buffers` 128MB** でした — 商品テーブル 979MB がバッファにも Pod のページキャッシュにも乗らず、`EXPLAIN (ANALYZE, BUFFERS)` が読んだブロックのほぼ全部をディスクから取っていました。3Gi · 1GB にしたところ、計測区間のエラー 1.93% → **0%（0 / 10,801）**· p99 1.35 秒 → **27ms**（名前検索の失敗 13% → 0 · p95 53ms）。実行計画は一文字も変えていません。自動タイマーはまだ戻していません — 通ったのは手で回した1回で、別件（通知の SSE が閉じるたびに出る偽の 500）を直したあと、アラートを黙らせずにもう一度通ったら戻します。検索には長く SLO 外の行が残っていました — 同じ限界クエリ 70 行で測った基準線（v2a、2026-12-09 · 主 DB を DB ノードへ移した後）は 210 リクエストすべて 200 で、価格帯の 503（第 1 部で 20 行中 19 行）はなくなりましたが、狭い価格帯（中央値 1.03 · 最大 3.7 秒）とよくある名前 × カテゴリ（1.14 秒）が SLO（95% ≤ 1 秒）の外です。2 文字の断片（v2b）は 2026-12-10 に有効にしましたが、断片の条件が 2 文字以上のすべての名前検索に付いたため、よくある名前（中央値 0.44 秒 → 5 回中 3 回が 5 秒上限）と 2 文字の語（韓国語 18/18 が上限）がかえって悪化し、すぐ戻しました。条件を 3 文字の組がない語だけに付けるよう直して 2026-12-11 に再び有効にし、2 文字の語の見つからない 36/36 → 0/36、よくある名前は 3 回測って悪化なしでした。その測定で同じ語が 0.4 · 0.8 秒に分かれた原因は PostgreSQL の JIT コンパイル（カスタムプランの推定コストがしきい値を超え、コンパイル約 0.6 秒）だったため、catalog の接続プールで JIT を切り（2026-12-11 デプロイ）、2 文字の語は 0.15 〜 0.41 秒、狭い価格帯も 10 行中 7 行が約 1 秒ずつ縮みました。残った狭い価格帯は価格範囲の列（v2c）を 2026-12-12 に本番で有効にして解きました — 82 行すべて初回リクエストが 1 秒未満（最も遅い行 5.1 → 0.62 秒）· 503 0 · 件数違い 0 で、限界クエリに SLO 外の行は残りませんでした。しかし本番の SLO 指標は判定に使えません — catalog 検索 SLI の 7 日間のリクエストの 99.7% が試験トラフィック（12-06 の HPA 実験）だったため、合成リクエストに印（`X-Synthetic` · `traffic` タグ）を付けて SLI から外す作業を始めました（印は 2026-12-12 に本番デプロイ · SLI から外すルールは 2026-12-15 に本番反映 — その後 `ops/70` 1 回分の検索リクエスト 6,182 件はすべて合成としてだけ記録され SLI に入りませんでした、[docs/118](docs/118-synthetic-traffic-separation.md)）。ES に切り替えるかどうかは、並び順 · 関連度など残る根拠で別に決めます（[docs/106 §9](docs/106-daily-prod-traffic-test.md) · [docs/111 §2-8 · §3](docs/111-search-measurement-queries.md) · [docs/62 §20](docs/62-engineering-casebook.md)）。
- **本番のバックアップ · PITR は訓練まで済みましたが、ノード外の保管はまだ一か所だけです。** PostgreSQL · MongoDB のバックアップ CronJob が毎日、復元訓練が毎週回り、ノード外の写しは別の機械が毎日取りに来ます（30 日）。PITR（WAL アーカイブ）は 2026-12-08、主 DB を DB ノードへ移したのと同じ窓で本番に有効にし、12-09 に新しい主 DB での初回バックアップ（base 1.87GB）· アーカイブ整理 CronJob の新しいボリュームへの付け替え · 週次の復元訓練 · 本番での時点復旧訓練（指定時刻まで WAL を再生 · DROP TABLE 前のまま · 復旧サーバー起動 → 昇格 3 秒）をすべて通過しました。Google ドライブへの週 1 回の写し（age 暗号化）は初回設定が残り、オブジェクトストレージへの保管はまだです。週次の復元訓練は、失敗しても知らせるものがありませんでした — 2026-12-23 に成功の指標と警報（8 日を超えて合格がなければ）をコードに入れましたが、本番で鳴る経路はまだ確認しておらず、ノード外の写しの取得失敗にはまだ警報がないため、毎週人が見ます（[docs/135](docs/135-ops-hygiene-calendar.md)）。クラスタ自体のデータストア（k3s サーバーの state.db — マニフェスト · Secret · どのボリュームがどのノードにあるか）は 2026-12-22 までバックアップがありませんでした — サーバーを止めないバックアップツールを作り、実習で復元まで確認しましたが（API の準備 7 秒 · オブジェクト数 · ボリュームとノードの紐づきが一致）、本番で定期実行にすることとノード外へ移すことはまだです（[docs/132 §3 · §4](docs/132-node-maintenance-and-loss-runbook.md) · [docs/22 §2](docs/22-alerting-and-backup-automation.md) · [docs/15](docs/15-backup-and-dr.md)）。
- **PortOne は決済画面まで届いていません。** Stripe · PayPal（サンドボックス）· 銀行振込は本番で一通り確認しました。PortOne（KG イニシス日本決済）はイニシスのテストサーバーにつながらず（IP 許可リスト — 問い合わせ中）、チェックアウトで隠しています（[docs/49 §6](docs/49-payment-providers.md)）。実際の API 応答を開いて、`customData` が二重に包まれる欠陥を見つけて直しました。fail closed なので、対応が間違っていてもお金が漏れることはありません。
- **外向き接続ポリシーの手での確認が残っています。** 本番 Secret は SOPS の暗号文が原本で、初回のローテーション点検と保管鍵の復旧訓練は 2026-11-21 に済ませました（次は 2027-02 ごろ）。外向き接続のポリシーは 2026-11-23 に本番に入り、決済 · メール · ソーシャルログインの手での確認が残っています。鍵ごとの替え方はランブックにまとめ、その実習（2026-12-23）で、Redis パスワードの交換ツールがレプリカ · キャッシュシャードを古いパスワードのまま残すことと、eureka の再起動で検索が 42 秒途切れることを見つけて直しました — 2026-12-25 には Sentinel に切り替えた実習環境でもう一度回し、Sentinel に新しいパスワードを入れていなかったことと、プライマリが 2 回切り替わることを直しました（切り替え 1 回 · アプリのエラー 0）。同じ日に本番でも交換しました — チェックアウトを更新する前のコマンドが失敗したのに次のコマンドがそのまま動いて旧版のツールが実行され、Sentinel が新しいパスワードを受け取れず、5 つのサービスの新しい Pod が起動できませんでした。古い Pod が受け続けたので客の経路は途切れず、復旧してから新版で最後まで終えました。途中で予定外のプライマリ切り替えが 1 回あり、原因はまだ分かっていません（[docs/134 §3-4](docs/134-secret-rotation-runbook.md)）（[docs/57 §23 · §24 · §26](docs/57-remaining-priorities.md)）。
- **SMS の二段階認証はまだ使えません。** SOLAPI の送信を実装し、キー · 発信番号を入れて 2026-12-17 に本番で有効にしましたが、最初の送信が `403 OverseasAccessBlocked` で止められました — SOLAPI の海外 IP 遮断が API にもかかり、本番サーバーの外向き IP が海外と判定されます。2026-12-24 に送り直した韓国の番号も同じ 403 でした — 受けていたのは海外の**番号へ**送る権限で、海外の**サーバーから**送るのに要る「海外 IP 送信の例外許可」はまだ申請前でした（名前の似た 2 つの承認 — docs/24 §9-1 の落とし穴）。その例外を API キーを発行したアカウントから 2026-12-24 に申請し、承認（7 営業日以内）を待っています —承認後に韓国 · 日本の番号で 1 件ずつ確認します。その応答に載る IP はログ · 送信結果で伏せるよう直しました（[docs/24 §9-1 · §10](docs/24-sms-notifications.md)）。それまでは TOTP とリカバリーコードです。
- **可観測性で残っているもの:** 観測経路の TLS 信頼設定、トレースのサンプリング率（今は 1.0）の調整、アプリノードのトレース（Collector が Ampere にしかない）です。
- **セキュリティ点検は依存関係のチェック · 結果の管理まで進み、動的点検はまだです。** 依存ライブラリの既知の脆弱性（CVE）は OWASP Dependency-Check で点検して直し（2026-12-24）、毎週 · 依存関係を変える PR ごとに回し直して、**基準一覧にない CVSS 7 以上があれば失敗**する CI ワークフローを作りました（2026-12-25 — CI での初回実行はまだ）。残る高い点数は公開版で直せない Spring 系（Spring Boot 4 へのバージョンアップで — [docs/104](docs/104-spring-boot-4-upgrade-plan.md)）· 開発ツールだけです。結果は DefectDojo に集めます。WAF は実習で検知モードの試行をして（攻撃 6 個を検知 · 誤検知三つ · 約 5ms）、本番は前にある Cloudflare の WAF を使うことにしました（ルールの設定はまだ）。動いているシステムへの動的点検（DAST）はまだです — 能動的な点検は実習クラスタだけで行います（[docs/137](docs/137-owasp-security-test-plan.md)）。
- **config-server には設定リポジトリを接続していません。** 設定 · 復号 API はパスワードなしでは拒否するようになりました。管理エンドポイントは外部経路から除外しています。

全体の一覧と、閉じた項目の根拠は [docs/54 §10](docs/54-improvements-vs-practice.md) にあります。

---

## これから

| 進行中 · 計画 | いまの状態 |
|---|---|
| **検索の自動補完** — Trie（専用 Redis）と Elasticsearch の completion を切り替えて比べる。辞書は Amazon ESCI（Apache-2.0）から | 実習クラスタで動作。本番投入の手順まで用意（[docs/105](docs/105-autocomplete.md)） |
| **検索ログから提案を作る** — ゼロ件の検索語を集め、候補を出す。IP は週ごとの鍵で HMAC にして原文を残さない | 収集は本番に入れたところ（[docs/103](docs/103-ai-search-plan.md)） |
| **ベクトルを混ぜた検索** — 名前検索（キーワード）に、多言語埋め込みで近い商品を混ぜる。保存先は PostgreSQL の `pgvector` | 計画 — コードはまだない。最初の埋め戻しのコストだけを実習で測った（2026-12-22、ベクトル 200 万 · 384 次元）: ボトルネックは埋め込みで、名前だけなら約 1.1 時間 · 名前 + 説明は約 6.8 時間、保存 + HNSW 索引は約 7GB · 索引の作成は 7 分 30 秒、検索の p95 は 2 〜 3ms（200 万のベクトルは実際の埋め込み 2 万にノイズを足して作ったもの）。本番ノード（ARM）での埋め込み速度は未検証（[docs/103 §3](docs/103-ai-search-plan.md)） |
| **行動ログ** — どの商品を見て何をカートに入れたかを、ユーザー id なしの匿名セッションで集める。レコメンドの原料で、最初の用途はモデルなしの集計だけで作る「一緒に見た商品」 | 設計のみ（2026-12-25）— コードはまだない。合成ジャーニーなど優先順位が上のものの後に実装（[docs/138](docs/138-behavior-log-plan.md)） |
| **Elasticsearch の本番導入** — いまの本番は PostgreSQL の全文検索。機能フラグで比率を変えて切り替える | 検索全体(条件 · 順序 · ページ)を ES で行う経路 · 索引キュー · 世代再索引 · 要求ごとの PostgreSQL フォールバックまで実装 — 比率一つでいつでも切り替え(2026-12-04)。本番にはまだ ES を置いていません — PostgreSQL の 2 文字の断片（2026-12-11）と価格範囲の列（v2c、2026-12-12）で限界クエリは SLO 内に収まり、切り替えるかどうかは並び順 · 関連度など残る根拠で文書で先に決めます（実装は Redis Sentinel の後 —[docs/111 §2-8](docs/111-search-measurement-queries.md) · [docs/112](docs/112-es-product-search-design.md)） |
| **Redis の冗長化（Sentinel）** — 1 台だった `redis`（ログイン失敗ロック · チャットのファンアウト · カート · キャッシュ）をプライマリ · レプリカ + Sentinel 3 つに。問題は容量ではなく 1 台が落ちると止まることなので Cluster は使わない | ES 切り替えより先に行うと決定（2026-12-13）。設計 — プライマリ（Ampere）· レプリカ（状態ノード）· Sentinel 3 つ（Ampere 2 · 状態ノード 1）（[docs/119](docs/119-redis-sentinel-design.md)）。第 1 段階のアプリのコード — 共用 Redis の接続先を一つのヘルパーにまとめ（ガード B-123）、プライマリが変わると接続 · 購読を張り直す監視を加え、コンテナ試験でプライマリを止めてから最初の書き込みまで 4.2 秒（監視なしでは 90 秒間ずっと古いプライマリにつながっていた）— 2026-12-12 に本番デプロイ（Sentinel の設定なし — いまは単一のまま）。第 2 段階（マニフェスト · `ops/75` · 警報 3 つ）の実習リハーサル（2026-12-16）— プライマリを止めると 6.6 秒で切り替わり、プライマリの Pod 再起動中に失った書き込みは 0。アプリまで切り替えた実習リハーサル（2026-12-17）— 1 回目で cart · chat が手作りの Redisson クライアントのせいで古いプライマリに残るのを見つけ Redisson も同じヘルパーに直し、2 回目は 7 サービスすべてが新しいプライマリ · プライマリを止めると 6.6 〜 7.4 秒で全サービスが追従 · プローブ 1,045 回で 5xx 0。**2026-12-17 本番切り替え** — 新しい Redis 2 つ · Sentinel 3 つを横に立てて古い `redis` のデータを受けてから時間枠で切り替え（その前に一度、意図せず切り替わって戻した）、7 サービスを再起動したあと Redisson の修正を含むイメージをデプロイして、アプリの接続はすべて新しいプライマリへ移りました（プライマリ Ampere · レプリカ 状態ノード）。次は古い `redis` の引退 — 実習での検証は完了（2026-12-24: 古い redis を再起動すると警報なしで古い二つ目のプライマリになるため、0 に減らすのが安全で必要）、本番でも 0 に減らしました（2026-12-24）。この `redis` を直接指していたツール 4 つも、Sentinel が知る現在のプライマリを使うように変え、12-31 ごろまで見守ってからマニフェストから外します（[docs/136 §3](docs/136-state-layer-finish-runbook.md)） |
| **Kafka ブローカー 3 台** — いまのブローカー 1 台（RF 1）を Ampere · データノード · 状態ノードに 1 台ずつ（ブローカー兼 KRaft コントローラー · RF 3 · min ISR 2）に。いまのものを広げず、新しいクラスターを横に立てて一つの時間枠で移す | 設計（2026-12-17 — [docs/126](docs/126-kafka-three-broker-plan.md)）。実習 — ブローカー 1 台を 300 秒止めると注文は続く（失敗 0）が、アウトボックスが 1,017 行たまりサーガが止まり、鳴った警報はなかった → 警報 `KafkaUnreachable` を追加。3 台ではブローカー 1 台を 300 秒止めても注文の失敗 0 · アウトボックスの滞留なし。切り替えリハーサル 1 回目は古いブローカーに残った Pod が書いた末尾 2,271 件を新しいクラスターが読めず、ミラー（MirrorMaker 2）を入れてやり直し — 末尾 321 件をすべて移した。Ampere 側のブローカーを止めてもネットワークから切り離しても書き込みは続き、分断（スプリットブレイン）もなく、外側の 2 台を同時に止めると書き込みは失敗するがアウトボックスが受け止め（624 行）、復旧後 30 秒で空になった（お客様側の失敗 0）。発行の p99 は 3 → 9ms（`acks=all` — アウトボックスの中継がリクエストの外で送るため、お客様のリクエスト時間には直接乗らない）。隔壁 · 天井の測定が終わり（2026-12-18）本番切り替えの前提が整い、コマンド単位のランブックを用意した — 時間枠はユーザーが決める |
| **主 DB の高可用性** — DB · データ · 状態ノードに PostgreSQL のメンバーを 1 つずつ（プライマリ 1 + 同期候補 2 · 自動昇格）。シャーディング · 分散 SQL はしない | 計画（2026-12-17 — [docs/125](docs/125-postgres-ha-cluster-plan.md)）。ツールは CloudNativePG · 同期のクォーラムは `ANY 1`（レプリカが 2 つともなければ非同期で続ける）に決定（2026-12-18）。いまの形での実習再現（2026-12-19）— DB ノードの VM を突然止めると、人が来て昇格するまで書き込みが止まり（昇格の 1 秒後に復帰）、失ったコミットは 0 / 9,752 だったが、主 DB が落ちたという警報は一つも鳴らなかった。CloudNativePG 3 メンバーの実習（2026-12-21 〜 22）— 同じ障害で人手なしに約 1 分（62.5 秒）で自動昇格、計画切り替えは 11 秒、レプリカ 2 つが止まると 24 秒後に非同期で継続し、すべての再現で失ったコミットは 0 · 同期コミットのコストは 1 コミットあたり約 0.5ms。ただしプライマリとレプリカの間だけが切れると自動では切り替わらず、切れている間ずっと（270 秒）書き込みが止まった。バックアップ → 復元訓練ではデータが元と一致し、移行 · 障害時の手順はランブックにした（[docs/130](docs/130-postgres-ha-runbook.md)）。本番はまだ従来の形で、主 DB 停止の警報は本番クラスタを立てるときに一緒に入れる |
| **決済の複式簿記元帳** — 注文サービスの中に追記のみの元帳（更新 · 削除 · 借方 ≠ 貸方のコミットは DB トリガーが拒否）を置き、お金が動く 5 つの経路（決済確認 · 銀行振込の入金 · 返金 · 外部返金 · 配送完了/購入確定）が同じトランザクションで仕訳する | コード完了（2026-12-18 〜 19）— 元帳 · ガード B-125、既存注文の埋め戻し（スイッチは既定でオフ）、毎日の照合 · 貸借チェックと警報 4 つ（critical 2 つ）。本番反映は次のデプロイ → 埋め戻し → 照合 0、その次に PG の精算照合（[docs/127](docs/127-double-entry-ledger-plan.md)）。埋め戻し · 警報の判定 · 反対仕訳のランブックと SQL ツールを用意した（[docs/129](docs/129-ledger-runbook.md)） |
| **キャッシュ層の切り離し（一貫性ハッシュ）** — 共用の `redis` 1 台にセッション · ロックとキャッシュが同居すると、キャッシュが膨らむと `volatile-lru` が寿命付きのセッションまで追い出す。キャッシュだけを専用の Redis シャードへ移し、シャード数を変えても移るキーが少ないよう重み付き HRW リングでシャードを選ぶ | 本番の棚卸しは共用 3.9MB / 256MB でまだ何も起きていないが、待たずに再現から — コンテナ試験（上限だけ 2MB）でキャッシュの圧力によりセッション 300 個中 298 個が追い出された。コード完了（リング · シャード別ライター · サーキットブレーカー · ガード B-124）· 2026-12-13 に本番デプロイ（スイッチは空のまま）、12-14 に最初のキャッシュシャード `cache-redis-0` を立て、**2026-12-15 に本番でスイッチを入れた**（シャードのキー 519 · 3.3MB / 128MB · 追い出し 0）。同じ日の実習再現（実際のアプリ · ログインセッション 100 個、同じ負荷）では、オフはセッション 0/100 残存 · 共用の追い出し 33,203、オンは 100/100 残存 · 0。次はシャード上限の調整（[docs/120](docs/120-consistent-hashing-plan.md)） |
| **レビューの大量シード** — レビューの多い商品の経路を実習 400 万 · 本番 40 万件のレビューで測る | 実習に 400 万件を投入（15 分）すると、レビュー 5,000 件の商品の一覧リクエストで user-service の Pod 2 つがコンテナのメモリ上限（768Mi）で落ち、評価の再集計は 1 回 67 分でした。レビュー一覧をサーバー側のページ分割（総数 · 平均 · 分布は集計）に、評価の再集計をバッチ + 変わった行だけに変えたコードは完了（2026-12-16）。デプロイ · 再測定が残り（Sentinel の本番切り替えの次）、本番シードは ES 切り替えの比較の後（[docs/122](docs/122-review-seed-plan.md)） |
| **PITR（WAL アーカイブ）** — 任意の時点への復旧 | 本番で有効（2026-12-08、主 DB の切り替えと同じ窓）— 12-09 に新しいアーカイブの整理 · 本番での時点復旧訓練を通過（[docs/15 §2.4](docs/15-backup-and-dr.md) · [docs/114 §4-6](docs/114-db-node-separation-plan.md)） |
| **SMS 二段階認証の有効化** | コード · 画面 · SOLAPI 接続は完了、2026-12-17 に本番で有効にしたが海外 IP 遮断（403）— 海外 IP 送信の例外を 2026-12-24 に申請 · 承認待ち（[docs/24 §9-1](docs/24-sms-notifications.md)） |
| **公開デモアカウント** — 誰でも触れるアカウント。書き込みはゲートウェイで制限し、毎日初期化 | 実装済み、本番ではまだ無効（[docs/100](docs/100-demo-accounts.md)） |
| **Spring Boot 4 への更新** | 目標を Boot 4.2.1 + Spring Cloud 2026.0.1 に決め、試しのコンパイルで壊れる箇所を確認（2026-12-25 — サービス層で 123 か所、大半はパッケージの移動）。いま使っている 3.5 の無償サポートは 2026-06-30 に終わっている。Jackson 3 · 起動 · 動作はまだ見ておらず、コードはまだない（[docs/104](docs/104-spring-boot-4-upgrade-plan.md)） |
| **本番で毎日、読み取りだけの負荷をかける** — デプロイ中 · 警報が鳴っている間 · 客が多い時間 · バックアップの窓は自分で避ける。5xx や p99 が閾値を超えたらその場で止める | 実行する側はできており、毎日のタイマーは止めたまま回ごとに手で回しています（[docs/106](docs/106-daily-prod-traffic-test.md)） |
| **毎日の合成顧客ジャーニー** — 会員登録 → 検索 → 購入 · 決済 → 取り消し（決済段階 · 配送段階 · 拒否されるべき取り消し）→ レビュー → 退会を、本番で毎日ランダムな件数だけ回す。読み取りの負荷が通らない書き込み経路の回帰を、客より先に見つける | 実装中 — 本番データの汚染を防ぐ仕組みから。コンテナ試験で汚染を先に再現し（2026-12-24 — 合成注文が純売上を 2 倍に · 合成レビューが評価を 5.0 → 3.0 に）、秘密の鍵でだけ作れる合成アカウント · 外に出ないメールの受信箱 · 合成商品 · 合成決済 · 合成配送にだけ付く模擬送り状 · 検索履歴のふるい分け · ガード B-127 までコードが完了（2026-12-25、スイッチは既定でオフ）。その日のシードで計画を立て、k6 で回して判定する実行ツール（`ops/80`）と警報 2 つも作ったが、これまでに回したのはモックサーバーだけ。次は実習クラスターでのリハーサルで、本番ではまだ動いていない（[docs/133](docs/133-daily-synthetic-customer-journey.md)） |
| **HPA（水平オートスケール）の実験** — いまの本番ノードは CPU の空きがないので、実験のときだけアプリ用ノードを足して試す | 3 回実験 — 3 回目は 60 分 5xx 0.000% · p99 28ms。常時化はアプリノードの常時起動（docs/89 段階 2）の後（[docs/107](docs/107-hpa-trial-app-node.md)） |

---

## ドキュメントの読み方

1. [**docs/62 — 技術事例集**](docs/62-engineering-casebook.md): 重要な事例 24 件を、問題 · 対応 · 限界 · 改善点と、参考にしたオライリーの本でまとめました。
2. [**docs/54 — 改善点と実務の基準**](docs/54-improvements-vs-practice.md): 領域ごとに何が足りず、いまどうなっているか。それと教訓 10 項目。
3. [**docs/00 — 前後の総合索引**](docs/00-before-after.md): 引き継いだ時点から何をどう直したかの履歴索引です（2026-07 時点の数値を含みます）。
4. [**docs/128 — API 仕様（OpenAPI）**](docs/128-api-documentation.md): 10 サービス · 144 エンドポイントの仕様をコードから生成します（ずれるとテストが失敗）。仕様の JSON と閲覧ページは `docs/api/` にあります。
5. 関心のあるテーマ — 決済 [35](docs/35-payment-verification.md)・[49](docs/49-payment-providers.md) ·
   在庫 [59](docs/59-stock-reservation.md) · デプロイ [36](docs/36-deployment-pipeline.md)・[55](docs/55-zero-downtime-migrations.md) ·
   セキュリティ [27](docs/27-security-review.md)・[30](docs/30-git-history-secret-exposure.md) ·
   可観測性 [11](docs/11-observability-and-kafka-reliability.md)・[51](docs/51-logging.md)・[63](docs/63-opentelemetry.md) ·
   負荷測定 [83](docs/83-load-test.md) · 本番リリース [85](docs/85-release-deploy-runbook.md) ·
   SLO · 容量 [91](docs/91-slo-and-capacity.md) · セキュリティの残り [57](docs/57-remaining-priorities.md) · 運用スクリプト（状況別）[96](docs/96-ops-scripts-by-scenario.md)
6. 全体の一覧 — [docs/README.md](docs/README.md)
7. **コードを読むなら** — コードのコメントは韓国語で書かれていますが、**すべての韓国語コメントの直後に
   `[JA]` で始まる日本語訳を付けています**（Java · JS · シェル · YAML · Dockerfile すべて）。入口としては、アウトボックスと Kafka 越しのトレース
   （`common/.../outbox/OutboxTraceContext.java`）、サービス間 mTLS の判定（`common/.../security/InternalCallerFilter.java`）、
   決済 Saga（`order-service/.../saga/OrderSaga.java`）、Webhook 署名検証（`.../payment/stripe/StripeWebhookVerifier.java`）、
   在庫の仮押さえ（`catalog-service/.../service/StockReservationService.java`）、トレースの Collector 設定（`observability/otel-collector.yml`）がおすすめです。

---

## 実行

```bash
# 0. 証明書 — 全サービスが HTTPS で起動するので最初に必要です（ローカル CA、オフライン）
./ops/07-issue-certificates.sh
set -a; source ./certs/certs.env; set +a

# 1. バックエンド（Java 21）
./gradlew test                    # 単体テスト
./gradlew test -PwithContainers   # Testcontainers の統合テストも含める（Docker が必要）

# 2. フロントエンド
cd frontend && npm ci && npm test && npm start
```

- **本番デプロイ（k3s）は [docs/33 デプロイ手順書](docs/33-deploy-runbook.md)に従います。** デプロイは `./ops/28-deploy.sh <環境> <バージョン>` の 1 本で行います（イメージ確認 → マイグレーション検査 → スモーク → 失敗時はロールバック）。
- **シークレットはリポジトリにありません。** `k8s/20-secret.example.yaml` をコピーして値を入れます（`20-secret.yaml` は gitignore 済み）。
- **新しいサービスを追加するときは** [docs/61 のチェックリスト](docs/61-adding-a-service.md)に従います。

---

## 開発の経緯

| 期間 | 内容 |
|---|---|
| 2024.07 〜 2024.09 | 初期開発、基本機能。フロントエンドは [full-amazon-clone](https://github.com/no2ehi/full-amazon-clone) を fork し、Next.js → React に移行 |
| 2025.01 〜 2025.03 | マイクロサービスへ移行 |
| 2025.08 〜 2025.10 | Elasticsearch の導入、mTLS、マルチステージビルド |
| 2025.10 〜 2026.09 | **信頼性 · セキュリティ · 運用 · 品質** — 上の主な事例。配送 · 通知 · カスタマーサポート · 在庫予約 · 多言語 · 決済手段の拡張、OCI への本番デプロイと CI/CD |
| 2026.10 | **規模 · 運用** — 実習クラスタで商品 100 万 · 1,000 万の負荷測定とゲームデイ（[docs/83](docs/83-load-test.md)）、サービスごとのレビュー修正をまとめた本番の一括リリース（[docs/85](docs/85-release-deploy-runbook.md)）、日本語入力の NFKC · 日本決済、CSP の強制、ストアのパスワード交換ツール（ops/59） |
| 2026.11 | **SLO · セキュリティ強化** — SLO 5 つとエラーバジェット · 外部監視（[docs/91](docs/91-slo-and-capacity.md)）、JVM · GC の測定シナリオ（[docs/92](docs/92-jvm-measurement-scenarios.md)）、JRE · nginx のセキュリティ修正、アクセストークンの即時失効 · 二段階認証のリカバリーコード · SMS 二段階認証、Kafka デシリアライズの信頼パッケージ制限、actuator の管理ポート分離、外向き接続の NetworkPolicy、SOPS 暗号文の Secret、コードコメントの日本語併記。下旬: PostgreSQL スタンバイ（RPO 数秒）· 自宅リモートノードのハイブリッド · 外向き接続の本番適用 · 公開デモアカウント（[docs/100](docs/100-demo-accounts.md)）· Feign サーキットブレーカー（[docs/101](docs/101-feign-circuit-breakers.md)）· フィルターメニューの事前計算 · 本番の読み取り天井の測定|
| 2026.12 | **DB ノード · 配送** — PostgreSQL の主 DB を DB ノードへ移し本番 PITR を有効化 · 時点復旧訓練を通過（[docs/114](docs/114-db-node-separation-plan.md)）、HPA 3 回目で 60 分 SLO 内（[docs/107 §7](docs/107-hpa-trial-app-node.md)）、配送追跡を 17TRACK に（署名検証付き Webhook · モックサーバーでの配送試験 A ~ E 通過 — [docs/108 §8-3](docs/108-delivery-traffic-test.md)）、ES 検索経路（フラグの比率 · PostgreSQL フォールバック — [docs/112](docs/112-es-product-search-design.md)）、検索の限界クエリを ES なしで SLO 内に（2 文字の断片 · JIT オフ · 価格範囲の列 — [docs/111 §3](docs/111-search-measurement-queries.md)）、マルチノードでの SLO 再評価（[docs/91 §7](docs/91-slo-and-capacity.md)）、キャッシュ層シャードを本番で有効化（[docs/120](docs/120-consistent-hashing-plan.md)）· Redis Sentinel の本番切り替え（[docs/119](docs/119-redis-sentinel-design.md)）· Kafka ブローカー 3 台の設計 · 実習（[docs/126](docs/126-kafka-three-broker-plan.md)）· 警報ランブック（[docs/124](docs/124-alert-runbook.md)）· 決済の複式簿記元帳（コード — [docs/127](docs/127-double-entry-ledger-plan.md)）· 主 DB の高可用性（CloudNativePG）の実習（[docs/125 §10-2](docs/125-postgres-ha-cluster-plan.md)）· Kafka メッセージのランブック（DLT 再処理の判定 — [docs/131](docs/131-kafka-message-runbook.md)）· ノード保守 · 喪失のランブックと k3s データストアのバックアップ · 復元の実習（[docs/132](docs/132-node-maintenance-and-loss-runbook.md)） · 秘密の交換 · 運用衛生 · 状態層の仕上げのランブック（[docs/134](docs/134-secret-rotation-runbook.md) · [135](docs/135-ops-hygiene-calendar.md) · [136](docs/136-state-layer-finish-runbook.md)）· クーポン見積もりの gRPC（既定は HTTP）と gRPC のサーキットブレーカー · ロードバランシング（[docs/66 §11](docs/66-grpc-stock-reservation.md)）· 依存ライブラリの脆弱性点検 · DefectDojo · WAF の実習での試行（[docs/137](docs/137-owasp-security-test-plan.md)）· 合成顧客ジャーニーの汚染防止と実行ツール（コード — [docs/133 §7](docs/133-daily-synthetic-customer-journey.md)） |

## ERD

コア EC ドメインのサービス間の参照です。実線は同じ DB 内の FK、点線はサービス間の論理参照（DB が別なので FK はありません）。

```mermaid
erDiagram
    USERS {
        bigint user_id PK
        varchar email UK
    }
    REVIEW {
        bigint review_id PK
        bigint user_id FK
        bigint product_id
    }
    WISHLIST {
        bigint wish_item_id PK
        bigint user_id FK
        bigint product_id
    }
    PRODUCT {
        bigint product_id PK
        bigint category_id FK
    }
    PRODUCT_SKU {
        bigint skuproduct_id PK
        bigint product_id FK
        bigint color_id FK
    }
    PRODUCT_SIZE {
        bigint size_id PK
        bigint skuproduct_id FK
        varchar sku_code
        int quantity
    }
    STOCK_RESERVATION {
        bigint reservation_id PK
        bigint order_id
        bigint product_id
        int qty
    }
    CART {
        bigint cart_id PK
        bigint user_id
    }
    CART_PRODUCT {
        bigint cartproduct_id PK
        bigint cart_id FK
        bigint product_id
        varchar sku_code
    }
    ORDERS {
        bigint order_id PK
        bigint customer_id
        varchar order_status
    }
    ORDER_PRODUCT {
        bigint order_product_id PK
        bigint order_id FK
        bigint product_id
        varchar sku_code
    }
    PAYMENT {
        bigint payment_id PK
        bigint order_id UK
        bigint customer_id
    }
    USERS ||--o{ REVIEW : "user_id"
    USERS ||--o{ WISHLIST : "user_id"
    PRODUCT ||--o{ PRODUCT_SKU : "product_id"
    PRODUCT_SKU ||--o{ PRODUCT_SIZE : "skuproduct_id"
    CART ||--o{ CART_PRODUCT : "cart_id"
    ORDERS ||--o{ ORDER_PRODUCT : "order_id"
    USERS ||..o{ CART : "user_id"
    USERS ||..o{ ORDERS : "customer_id"
    USERS ||..o{ PAYMENT : "customer_id"
    PRODUCT ||..o{ REVIEW : "product_id"
    PRODUCT ||..o{ WISHLIST : "product_id"
    PRODUCT ||..o{ CART_PRODUCT : "product_id"
    PRODUCT ||..o{ ORDER_PRODUCT : "product_id"
    PRODUCT_SIZE ||..o{ ORDER_PRODUCT : "sku_code"
    PRODUCT ||..o{ STOCK_RESERVATION : "product_id"
    ORDERS ||..o{ STOCK_RESERVATION : "order_id"
    ORDERS ||..o| PAYMENT : "order_id"
```

> サービスごとの全テーブル・全カラムは [docs/69 ERD](docs/69-erd.md) にあります。Flyway マイグレーションを実際に適用した DB から
> `ops/tools/gen-erd.py` で生成するので、スキーマと食い違いません。

## 関連プロジェクト

[**distributed-email-service**](https://github.com/ruke79/distributed-email-service) —
『System Design Interview』Vol.2 第 23 章を実装した別リポジトリです（Cassandra · Elasticsearch · MinIO · k6）。
このリポジトリには、そのうち**送信パイプラインのパターンだけ**を移植し、新しいインフラは増やしていません（[docs/29](docs/29-transactional-email.md)）。
