# 66. gRPC の試行適用 — 在庫予約(order → catalog)

> 🕰️ **状態(2026-11-14) — gRPC サーバー(catalog 9095)は本番に入った(2026-10-01 のコミット `a813ae314f8c` にすでに入っており、docs/72 の事前点検(2026-10-09)の時点で本番はそのバージョン)。伝送は今も `STOCK_RPC_TRANSPORT: "http"`(`k8s/10-configmap.yaml`) — gRPC への切り替え(§6)と計測(§10)はしていない。** その後変わったこと: 要求の拒否はもう予約なしで進まない(§3)、catalog が呼び出し側の期限でロック待ちを打ち切る(§5)、catalog のマニフェストは 2 つ + HPA(§10)。
>
> 作成日: 2026-09-28 · 状態: ✅ 適用(デプロイ待ち · 伝送の既定値は http)
>
> 関連: [59 決済前の在庫予約](59-stock-reservation.md) · [57 §16 サービス間 mTLS](57-remaining-priorities.md) ·
> [63 OpenTelemetry](63-opentelemetry.md) · [55 無停止の移行](55-zero-downtime-migrations.md)

## 0. 要約

| | 前 | 後 |
|---|---|---|
| 在庫予約の呼び出し | Feign(HTTP/1.1 · JSON) `/api/internal/stock/reservations` | そのまま残し、**gRPC(HTTP/2 · protobuf)** を横に追加 |
| 選び方 | — | ConfigMap `STOCK_RPC_TRANSPORT` = `http`(既定) · `grpc` |
| 契約 | Java DTO(暗黙的) | `common/src/main/proto/stock_reservation.proto` — スキーマが真実 |
| 呼び出し元判定 | HTTP フィルター(mTLS の CN + パスルール) | gRPC インターセプターが **同じ判定オブジェクト · 同じルール** を使う |
| 時間制限 | クライアントの読み取り制限 5 秒(サーバーは知らない) | 呼び出しごとに **期限 3 秒 — サーバーへ伝播**(サーバー側の処理がキャンセルされる) |
| トレース | Feign → Tomcat | gRPC クライアント → サーバーの span が親子でつながる |
| ガード | B-67(Feign のパスルール) | **B-73** — proto サービス ↔ パスルール、サーバーポート ↔ マニフェスト ↔ 呼び出し先、スイッチの値 |

**性能の向上は期待していない。**バックエンドが 1 ノード · サービスごとに 1 つ · トラフィックは少なく、遅延の大半は DB(悲観的ロック)である。
今回の試行の価値は、① proto で契約を固定し、② 期限を伝播し、③ 運用できる水準(mTLS · 判定 · トレース · ガード · 戻し方)で一度きちんとやってみることにある。

## 1. なぜこの呼び出しか

サービス間の同期呼び出し(Feign 12 個)のうちこれを選んだ理由:

- **内部専用** — ブラウザ · ゲートウェイに現れない。変えても画面に影響がない。
- **コマンドが 2 つ** — `Reserve` · `Release`。契約が小さい。
- **gRPC の長所が実際に効く場所** — 決済画面の手前の呼び出しなので期限に意味があり、「不足」と「失敗」を区別する必要がある。
- **中核の経路なので測りやすい** — トレース(docs/63)で前後をすぐ比較できる。

選ばなかったもの: ブラウザ側(gRPC-Web プロキシが一枚増える)、決済会社の Webhook(相手が HTTP)、決済 Saga · 在庫引き当てのイベント(あえて非同期 — Kafka を同期呼び出しに変えると障害が波及する)、チャット(WebSocket が適切)。

## 2. 構成

```
order-service                                     catalog-service
┌─────────────────────────────┐                   ┌──────────────────────────────────────────┐
│ OrderStockHold              │                   │ :8081 Tomcat  InternalCallerFilter ──┐    │
│   └ StockReservationPort    │                   │                 └ InternalStockController │
│       ├ Feign   (http) ─────┼── HTTPS :8081 ──▶ │                        │               │    │
│       └ Grpc    (grpc) ─────┼── h2 mTLS :9095 ▶ │ :9095 Netty                            │    │
│           期限 3s · トレース  │                   │   Observation → InternalCallerGrpcInterceptor
└─────────────────────────────┘                   │     └ StockReservationGrpcService        │    │
                                                  │              ▼                ▼          │    │
                                                  │        StockReservationService.reserve() ◀┘    │
                                                  └──────────────────────────────────────────┘
```

2 つの入口が **同じサービスメソッド** に届く — ロックの順序 · 全部か無か · 延長のルールは 1 つである。違うのは伝送とエラーの形だけだ。

| コード | 役割 |
|---|---|
| `common/src/main/proto/stock_reservation.proto` | 契約 |
| `common/.../grpc/StockReservationMapping` | DTO ↔ proto 変換(サーバー · クライアント共用) |
| `common/.../grpc/GrpcTls` | 身元キーストア + 内部 CA で SslContext |
| `common/.../security/InternalCallerGrpcInterceptor` | 呼び出し元判定(HTTP フィルターの判定を再利用) |
| `catalog/.../grpc/StockGrpcServerConfig` · `StockReservationGrpcService` | サーバーの組み立て · 入口 |
| `order/.../stock/StockReservationPort` · `FeignStockReservationPort` · `GrpcStockReservationPort` · `StockReservationTransportConfig` | 伝送の抽象化 · スイッチ |

## 3. 契約 — proto のルール

- **フィールド番号は変えず、再利用もしない。**消したフィールドは `reserved` で残す。新しいフィールドは新しい番号でのみ — 古いクライアントは知らないフィールドを無視する(Avro のスキーマ進化と同じ原則、docs/38 §1.16)。
- **「足りない」はエラーではなく結果である** — `held=false` + `shortages`。ステータスコードは呼び出し自体の失敗にだけ使う。HTTP も不足なら 200 だ。このルールが 2 つの伝送の **同等性** を生む。
- **proto3 には null がない。**既定値の解釈を `StockReservationMapping` の 1 か所で決める: id 0 → null(実際の id は 1 以上)、サイズの空文字列はそのまま(サイズのない商品の名前であり予約キー)、期限 0 → なし。
- 生成物はコミットしない(`build/generated`)。protoc は Gradle プラグインがプラットフォームごとに取得する(x86 の CI · aarch64 の本番ビルド)。

| 状況 | gRPC | (HTTP では) |
|---|---|---|
| 不足 | OK + `held=false` | 200 + `held=false` |
| 不正なリクエスト | `INVALID_ARGUMENT` | 400 |
| 証明書なし(enforce) | `UNAUTHENTICATED` | 403(ANONYMOUS に変わって拒否) |
| パスルール違反(rules enforce) | `PERMISSION_DENIED` | 403 |
| その他のサーバー失敗 | `INTERNAL`(メッセージなし) | 500(メッセージなし) |
| 期限超過 · 接続失敗 | `DEADLINE_EXCEEDED` · `UNAVAILABLE` | 読み取り制限 · 接続エラー |

order は例外(ステータスコードが何であれ)を HTTP の失敗と同じく **「catalog に届かない」→ 予約なしで進む** と扱う(決済後の不足分返金が受け止める — docs/59)。

> 🕰️ 2026-10-15 から(2026-10-24 本番): **要求の拒否**(gRPC `INVALID_ARGUMENT` · HTTP 400 · 422)は予約なしで進まず注文を拒否する(`OrderStockHold.isRejection` → `REJECTED`、カウンター `order_stock_hold_total{result="rejected"}`)。届かない(期限切れを含む)ときだけ予約なしで進むが、catalog が遅れて押さえた可能性があるので新しい注文の予約を一度解放する(`OrderService` — 以前はその幽霊予約が 30 分残った)。

## 4. セキュリティ — mTLS と呼び出し元判定

**gRPC ポートはサーブレットフィルターの外にある。**`InternalCallerFilter` は Tomcat の前でしか動かない。インターセプターがなければ、クラスター内の任意の Pod が 9095 で在庫を押さえられる — HTTP が塞いだものを横の扉が開けてしまう。

- **判定は複製していない。**インターセプターは HTTP フィルター **Bean のオブジェクト** を受け取り、`callerOf(chain)` · `policyViolation(caller, path)` を呼ぶ。モード · 内部 CA · 許可主体 · パスルールが一揃いである。
- **パスルールがそのまま合う。**gRPC メソッドの HTTP/2 パスは `/ecommerce.stock.v1.StockReservation/Reserve` なので、ConfigMap の `INTERNAL_AUTH_PATH_RULES` に `/ecommerce.stock.v1.StockReservation/=order-service` を 1 つ足せばよい。
- **HTTP との違い** — 身元ヘッダー(User-*)を見ない(gRPC ポートはゲートウェイの後ろにない)。遮断するときは即座に切る(後ろで再判定する認可層がない)。
- **TLS** — サービスの身元証明書(k8s/96、CN=サービス、dnsNames に `catalog-service.ecommerce.svc.cluster.local`、サーバー · クライアント兼用)をそのまま使う。信頼するのは **内部 CA ひとつだけ**(JVM デフォルトのトラストストアの公開 CA は使わない)。
- **鍵は PKCS#12 から読む。**cert-manager の `tls.key` は RSA なら PKCS#1 だが、Netty の PEM 読み込みは PKCS#8 しか受けない(BouncyCastle が必要)。同じ Secret の `keystore.p12` は JVM がすでに読んでいるファイルである(`JAVA_TOOL_OPTIONS` の `javax.net.ssl.keyStore`) — 新しい環境変数は不要だった。
- サーバーはクライアント証明書を **要求するが強制しない**(OPTIONAL)。TLS 層で切ると、observe 段階で「誰が証明書なしで呼んでいるか」が見えない。判定はインターセプターがモードに従って行う。
- **enforce なのに TLS がなければサーバーを起動しない**(ERROR ログ)。catalog 全体を落とすことではない — HTTP の入口はそのまま動く。
- NetworkPolicy は変えていない — 同じ名前空間内はすでに許可されており(`allow-same-namespace`)、9095 は Ingress · ゲートウェイへ出さない。

## 5. 期限(deadline)

HTTP の読み取り制限は **クライアントだけ** があきらめる — サーバーは最後まで処理して結果を捨てる。gRPC の期限はリクエストに載って **サーバーへ伝播する**。catalog は期限が過ぎると `Context` がキャンセルされ、その呼び出しをそれ以上抱えない。

- 既定 3 秒(`STOCK_GRPC_DEADLINE_MS`) — Feign の読み取り制限(5 秒)より短く。決済画面の手前で長く引き止めない。
- テスト(`GrpcStockReservationPortTest.deadlinePropagatesAndOrderProceeds`)が「order は UNAVAILABLE で進む + catalog 側の Context がキャンセルされる」を一緒に確かめる。

> 🕰️ 訂正(2026-10-15): 上の「`Context` がキャンセルされ、それ以上抱えない」は最初の実装では事実ではなかった — サーバーが Context を見ず、期限切れの呼び出しもロックを待ち続けた。今は `StockReservationGrpcService.remainingBudget` が残りの期限 − 200ms(最大 5 秒、期限がなければ `StockReservationService.DEFAULT_LOCK_TIMEOUT` の 5 秒)をロック待ちの上限として渡し、超えたら(55P03) `DEADLINE_EXCEEDED` を返す(予約はロールバック)。テストは `StockReservationGrpcServerTest` の `lockWaitIsBoundedByTheCallersDeadline` · `lockWaitClassification` · `remainingBudget`。

## 6. 切り替え手順(運用)

```bash
# 0. 新しいイメージ(catalog · order)をデプロイする — 伝送はまだ http。catalog で gRPC サーバーが起動する。
kubectl -n ecommerce logs deploy/catalog-service | grep "재고 예약 gRPC 서버"
#    期待: 재고 예약 gRPC 서버: port=9095 tls=true mode=enforce
#    「띄우지 않는다」が見えたら、先にキーストア · CA のパスを直す(切り替えない)

# 1. 切り替え — k8s/10-configmap.yaml の STOCK_RPC_TRANSPORT を "grpc" にして
./ops/28-deploy.sh <env> --config-only --restart order-service
kubectl -n ecommerce logs deploy/order-service | grep "재고 예약 전송"      # 期待: 재고 예약 전송: grpc (기한 3000ms)

# 2. 確認 — 注文を 1 つ作ってみる
kubectl -n ecommerce logs deploy/catalog-service | grep "\[mTLS caller\].*StockReservation"   # caller=order-service
kubectl -n ecommerce logs deploy/order-service | grep "재고 예약(gRPC) 실패"                   # 出てはいけない
#    Jaeger: サービス order-service → span "ecommerce.stock.v1.StockReservation/Reserve" の下に catalog の同名 span
#    Prometheus: grpc_server_seconds_count (catalog) — ラベルにサービス · メソッド · ステータスコード

# 3. 戻す — 同じ方法で "http" に。進行中の予約の意味は変わらない(同じサービスメソッド)。
```

失敗ログのステータスコードが原因を切り分ける: `UNAUTHENTICATED` · `PERMISSION_DENIED` → 証明書 · パスルール、`UNAVAILABLE` → 接続(ポート · Service · DNS)、`DEADLINE_EXCEEDED` → catalog が遅い(DB のロック待ちなど)。

## 7. 観測

- **トレース** — Micrometer Observation のインターセプターをサーバーでは **最も外側** に置く(拒否された呼び出しもトレースに残る)。OTel ブリッジが `traceparent` を gRPC メタデータで渡して受け取る → order の CLIENT span と catalog の SERVER span が 1 つのトレースの親子になる(テストで固定)。span 名は gRPC メソッド名である。
- **メトリクス** — `grpc.server` · `grpc.client` のタイマー(ステータスコードのタグ付き)が actuator を経て Prometheus へ行く。テールサンプリング · span_metrics(docs/63)はそのまま適用される。
- **ログ** — 判定は HTTP と同じ文字列(`[mTLS caller]` · `[mTLS rule]` · `[mTLS observe]`)に `gRPC /…` のパスが付く。失敗は order 側の `재고 예약(gRPC) 실패 — status=…`。

## 8. ガード B-73

gRPC は 4 つの端が合わないとつながらない。1 つでもずれると、**テストはすべて緑のまま** 本番でだけ切れる(単体テストは in-process · 任意ポートで動く)。

1. proto のサービスごとに `INTERNAL_AUTH_PATH_RULES` に `/パッケージ.サービス/` のルール
2. catalog の gRPC ポートの既定値 = Deployment の containerPort = Service のポート(名前 `grpc`)
3. `STOCK_GRPC_TARGET` = `dns:///catalog-service.ecommerce.svc.cluster.local:<そのポート>` — サーバー証明書の dnsNames とも合う名前
4. `STOCK_RPC_TRANSPORT` ∈ {http, grpc} — それ以外なら order は起動しない(タイプミスが黙って http にならないように — コードも起動を止める)

ルールを外し、スイッチをタイプミスに変えて、2 つの違反がどちらも捕まることを確認した。

## 9. 検証

| テスト | 何を |
|---|---|
| `InternalCallerGrpcInterceptorTest`(common, 7) | **実際の Netty · TLS** 上の判定 — 許可サービスは通過 · 別サービスは PERMISSION_DENIED · 証明書なしは UNAUTHENTICATED · 別 CA は拒否 · observe · rules-observe · off |
| `StockReservationGrpcServerTest`(catalog, 6 — 🕰️ 今は 9: ロック待ちの期限三つ、§5) | 本番の組み立てそのまま — 同じサービスメソッド · 不足は結果 · エラーの対応付け(内部メッセージなし) · パスルール · **トレースの親子** · TLS がなければ起動しない |
| `GrpcStockReservationPortTest`(order, 5) | **HTTP ↔ gRPC の同等性**(確保 · 不足) · **期限の伝播** · 失敗のステータスコード · スイッチ |
| コンテナ起動(catalog · order) | 実際のアプリでサーバーが起動し(テストはポート 0)、order は既定の http |
| B-73 | §8 |

証明書は JDK の `keytool` で作る(`TestPki` — common の testFixtures): 内部 CA、その CA が署名したサービスの身元(PKCS#12、SAN=localhost)、別 CA の偽物。

## 10. 限界と次

- **ロードバランシング。**gRPC は HTTP/2 の接続 1 本を長く使う。ClusterIP Service の後ろでは接続が **最初につながった Pod に固定** され、catalog を複数に増やしても負荷が分散しない。今は 1 つなので問題ない(🕰️ 今のマニフェストは `replicas: 2`(`k8s/41`) + HPA(`k8s/70`) — 伝送が http なのでまだ問題ではないが、gRPC に切り替える前にこれを先にやる)。増やすときは headless Service + クライアントの `round_robin` ポリシー(またはメッシュ · L7 プロキシ)が必要になる。→ 🕰️ **2026-12-25 にやった(§11-9 — 二つの宛先をまとめて)**。
- **プローブ。**k8s のプローブは 8081(actuator)しか見ない。gRPC サーバーが起動しなかった場合(§4 の enforce + TLS なし)はログにしか現れない — gRPC health サービス(`grpc.health.v1`)や actuator のメトリクスを付けられる。
- **証明書の更新。**サーバーの SslContext は起動時に一度作る。cert-manager が証明書を更新すると Reloader が Pod を再起動するので(k8s/41 のコメント)今は正しい — 再起動なしで替えるには、キーマネージャーをファイル監視にする必要がある。
- **測定はまだ。**切り替え後に Jaeger · Prometheus で p50/p95 を HTTP と比べてここに書く。
- **次の候補** — order → coupon の見積もり(`/api/coupon/internal/quote`): 金額がかかる内部呼び出しで、契約が小さい。今回の部品(判定 · TLS · 変換パターン · ガード)をそのまま使える。 → 🕰️ **2026-12-23 に実施した(§11)**。

## 11. 二つ目の適用 — クーポン見積(order → coupon)

> 作成日: 2026-12-23 · 状態: ✅ コード(伝送の既定値は http — 運用の切り替えはしていない)

§10 の「次の候補」をそのまま実施した。今回の部品(判定 · TLS · 変換パターン · ライフサイクル · ガード)は**新しく作らずに**使った —
`GrpcTls` · `InternalCallerGrpcInterceptor` はそのまま、サーバーのライフサイクルは catalog の入れ子クラスから
`common/.../grpc/GrpcServerLifecycle` へ出して両方で共用する。

### 11-1. なぜこの呼び出しか

- **金額のかかった内部呼び出し** — 割引後の総額がそのまま注文総額になり、決済検証は決済額とその値を照合する(docs/40 #10)。
  契約をスキーマで固定する値打ちが最も大きい場所だ。
- **コマンド一つ** — `Quote`。契約が小さい。
- **期限に意味がある** — 決済画面の手前であり、対象の制約があるクーポンでは coupon が catalog へカテゴリをもう一度問い合わせる。
  order が諦めた見積のためにその往復を足さない。
- **「適用されなかった」と「失敗」は違う** — 期間切れ · 対象商品なし · 他の注文が決済中は**結果**(理由をお客様に見せる)、
  届かないのは**失敗**(注文を拒否する)。在庫の「不足 ≠ エラー」と同じ形だ。

クーポンの**使用処理**(`/applycoupon` · `payment-claim`)は移していない — 見積だけだ。

### 11-2. 契約

`common/src/main/proto/coupon_quote.proto` — `ecommerce.coupon.v1.CouponQuote/Quote`。

| | 在庫予約と同じ | 違う | 
|---|---|---|
| フィールド番号 | 変えない · 消したものは `reserved` | — |
| 失敗ではない結果 | 不足 = `held=false` | **適用されず = `message` が空でない** |
| 金額 | (なし) | **文字列**(`BigDecimal.toPlainString()`) — Avro の金額と同じ規則(`PaymentRequest.avsc`) |
| null | id 0 → null | 金額の空文字列 → null · `product_id` の空文字列 → null |

**金額を文字列で運ぶ理由。** proto3 に十進数がない。`double` で送ると `6.00` が往復で `6.0000000000000001` になったり `6` に
縮んだりする — その値が注文総額であり、決済検証は決済額と総額が同じかだけを見るので、末尾が揺れると決済が止まる(不一致)か
誤った金額が請求される。`sint64` で「銭単位」にする道もあるが、通貨ごとに小数桁が違う(docs/85 多通貨)ためスキーマに桁を固定する
ことになる。文字列なら桁を固定せず損失もない — Avro 側で既に使っている規則なので、同じ規則に合わせた。

**カートは計算が読むものだけを運ぶ** — 合計 · 行の `product_id` · `price` · `qty`。名前 · 画像 · サイズ · SKU · 色 · 送料 ·
スタイルは `CouponService.computeQuote` が読まない(送料は割引の対象外 — `CouponCalculator`)。
HTTP は本文ごと送るので、計算が新しいフィールドを読み始めると**gRPC の経路だけが静かに別の金額**になる — そのため、カートの DTO に
フィールドが増えるとガード B-73 ⑤ が鳴る(§11-5)。

### 11-3. 構成

```
order-service                                 coupon-service
┌──────────────────────────┐                 ┌───────────────────────────────────────┐
│ OrderPricing             │                 │ :8183 Tomcat  InternalCallerFilter ─┐  │
│   └ CouponQuotePort      │                 │                 └ CouponController   │
│       ├ Feign  (http) ───┼── HTTPS :8183 ▶ │                        │             │  │
│       └ Grpc   (grpc) ───┼── h2 mTLS :9095▶│ :9095 Netty                          │  │
│           期限 3s · 追跡  │                 │   Observation → InternalCallerGrpcInterceptor
└──────────────────────────┘                 │     └ CouponQuoteGrpcService          │  │
                                             │              ▼              ▼        │  │
                                             │        CouponService.quote(…) ◀──────┘  │
                                             └───────────────────────────────────────┘
```

| コード | 役割 |
|---|---|
| `common/src/main/proto/coupon_quote.proto` | 契約 |
| `common/.../grpc/CouponQuoteMapping` | DTO ↔ proto 変換(サーバー · クライアント共用 — 金額と null の解釈が一か所) |
| `common/.../grpc/GrpcServerLifecycle` | サーバーのライフサイクル(開く · 進行中の呼び出しを待って閉じる) — **catalog と共用** |
| `coupon/.../grpc/CouponQuoteGrpcServerConfig` · `CouponQuoteGrpcService` | サーバーの組み立て · 入口 |
| `order/.../coupon/CouponQuotePort` · `FeignCouponQuotePort` · `GrpcCouponQuotePort` · `CouponQuoteTransportConfig` | 伝送の抽象化 · スイッチ |

`OrderPricing` は伝送を知らない — 失敗はどちらでも「クーポンを確認できなかった → 注文を拒否」だ(金額を決められないのに注文を作らない)。

| 状況 | gRPC | (HTTP では) |
|---|---|---|
| 適用されず(期間 · 対象なし · 他の注文が決済中) | OK + `message` | 200 + `message` |
| ユーザー id なし · クーポン名なし · 金額が数値でない | `INVALID_ARGUMENT` | (該当なし — 本文がそのまま行く) |
| 証明書なし(enforce) · 経路規則違反 | `UNAUTHENTICATED` · `PERMISSION_DENIED` | 403 |
| その他のサーバー失敗 | `INTERNAL`(メッセージなし) | 500 |
| 期限超過 · 接続失敗 | `DEADLINE_EXCEEDED` · `UNAVAILABLE` | 読み取り制限 · 接続エラー |

### 11-4. 設定

```yaml
COUPON_RPC_TRANSPORT: "http"      # http(既定) | grpc — それ以外の値なら order が起動しない
COUPON_GRPC_TARGET: "dns:///coupon-service.ecommerce.svc.cluster.local:9095"
COUPON_GRPC_DEADLINE_MS: "3000"
```

切り替え · 戻しの手順は §6 と同じ(値を直して `ops/28 --config-only`)。経路規則に
`/ecommerce.coupon.v1.CouponQuote/=order-service` を追加し、coupon のマニフェスト(`k8s/45`)に `grpc` ポート 9095 を
コンテナと Service の両方へ追加した。サーバー証明書(`k8s/96` `tls-id-coupon-service`)の dnsNames は既に
`coupon-service.ecommerce.svc.cluster.local` を持っているのでそのまま合う。

### 11-5. ガード B-73 の拡張

②③④(ポート ↔ マニフェスト ↔ 呼び出し先 ↔ スイッチ)は**サーバーごと**に回るようになった — 在庫予約(catalog) · クーポン見積(coupon)。
①(proto のサービスごとの経路規則)はもともと `common/src/main/proto` を丸ごと走査するので、新しい proto が自動的に引っかかった。
⑤ を新しく付けた: `CartDto` · `CartProductDto` のフィールド一覧が変わると鳴る — 新しいフィールドを見積計算が読み始めたのに proto が
知らなければ、gRPC の経路だけが別の金額で計算するからだ(§11-2)。

### 11-6. 検証

| テスト | 何を |
|---|---|
| `CouponQuoteMappingTest`(common, 5) | **金額が末尾まで往復する**(小数二桁 · `6.00` · 大きい数 — 指数表記の禁止) · 金額なしは null(0 ではない) · 数値でなければ拒否 · カートなし · 空の値 |
| `CouponQuoteGrpcServerTest`(coupon, 6) | 本番と同じ組み立て(**実際の Netty · mTLS**) — 同じサービスメソッド · 適用されずは結果 · エラーの対応付け(内部メッセージなし) · 経路規則 · 諦められた呼び出しでは計算を始めない · TLS がなければ未起動 |
| `GrpcCouponQuotePortTest`(order, 6) | **HTTP ↔ gRPC の同等性**(適用 · 拒否、末尾まで) · coupon が受け取るカート · **期限の伝播** · ステータスコード · スイッチ |

### 11-7. 限界(切り替え前に決めること)

- ✅ **サーキットブレーカー — やった(2026-12-23、① + ②)**。① 判定を共用で足し(`common/.../grpc/GrpcUpstreamFailures`)
  ② 二つの gRPC ポートをその判定で包んだ — クーポン見積 `order-coupon-grpc` · 在庫予約 `order-catalog-grpc`(伝送スイッチは
  どちらも `http` なのでまだ使われないが、どちらを入れても同じ穴だった)。詳しくは下の §11-8。
- ✅ **ロードバランシング — やった(2026-12-25)**。§10 と同じ問題だが、**二つの宛先がどちらも 2 個 + HPA(最大 3)**だ。
  headless Service + `round_robin` + 名前の引き直しで直した — 詳しくは下の §11-9。サーバー証明書の dnsNames にもその名前を
  足した(B-121)。
- **計測はまだ** — 切り替え後に Jaeger · Prometheus で HTTP と比べてここに書く。

### 11-8. サーキットブレーカー(2026-12-23)

HTTP の経路は最初から `order-coupon` ブレーカーの後ろにあったが、gRPC の経路はそうではなかった — 判定
(`UpstreamCircuitBreakers.isUpstreamFailure`)が Feign · ソケットの例外しか知らず、`StatusRuntimeException` を知らなかったためだ。
**伝送スイッチは今どちらも `http` である**(本番 ConfigMap — `STOCK_RPC_TRANSPORT` · `COUPON_RPC_TRANSPORT`) — どちらを入れても同じ穴が開くので、二つまとめて直した。⚠️ この節を書いたとき「在庫予約は本番ですでに gRPC」と書いたが**誤りだった**(2026-12-25 訂正) — 冒頭 · §6 の通り在庫予約の切り替えもまだである。

**① 判定をどこに置くか** — `UpstreamCircuitBreakers` の中ではなく `common/.../grpc/GrpcUpstreamFailures` に置いた。そのクラスは
Feign を使うモジュールならすべて読む(cart · order · catalog)。そこに `io.grpc` 型を書くと、gRPC がランタイムのクラスパスに
ないモジュールで**ブレーカーが失敗を数えようとした瞬間**に `NoClassDefFoundError` になる。そこで gRPC を使うモジュールだけが
読むパッケージに置き、`UpstreamCircuitBreakers.defaultConfig(Predicate)` で二つの判定を `or` で束ねる。

| | ステータスコード |
|---|---|
| 数える(相手が不調) | `UNAVAILABLE`(接続失敗 · Pod なし) · `DEADLINE_EXCEEDED`(遅い) · `RESOURCE_EXHAUSTED`(= 429) · `INTERNAL`(サーバー例外 = 500) · `UNKNOWN` · `DATA_LOSS` |
| 数えない(正常な拒否) | `INVALID_ARGUMENT` · `NOT_FOUND` · `PERMISSION_DENIED` · `UNAUTHENTICATED` · `FAILED_PRECONDITION` · `ABORTED` · `OUT_OF_RANGE` · `ALREADY_EXISTS` · `UNIMPLEMENTED`(古い Pod — HTTP の 404 の位置) · `CANCELLED` |

HTTP 側の規則(5xx · 429 · 接続失敗 · タイムアウトだけを数える)をステータスコードに移したものだ。証明書 · 経路規則が違って
`UNAUTHENTICATED` が続くときは、ブレーカーが開いても良くならない — すべての呼び出しが同じように拒否されるだけで、待ちがない。

**② 包む場所** — ポートを作る場所(`CouponQuoteTransportConfig` · `StockReservationTransportConfig`)で
`GrpcUpstreamFailures.withBreaker(...)` で包む。ポートのクラスの中ではなく外なのは、伝送スイッチが http ならブレーカーも
要らず(そのときは Feign クライアントがすでにブレーカーの後ろ — 二重に数えない)、名前をその場で決めるからだ。

**名前は HTTP と別に** — `order-coupon` ↔ `order-coupon-grpc`、`order-catalog` ↔ `order-catalog-grpc`。同名だと状態指標
`upstream.circuit.state` の同じタグに二つ登録され、**先に作った側(HTTP)しか見えない**(Micrometer は同じ id なら先のものを返す)。
アラート `UpstreamCircuitOpen` は `max by (service, name)` なので名前を選ばず、新しい名前でもそのまま鳴る。

**⚠️ メタデータのメソッドはブレーカーを通さない** — プロキシはインターフェースの**すべての**メソッドを包む。`transport()` まで
包むと、開いている間にそれを呼ぶ側が `CallNotPermittedException` を受け取るが、`OrderStockHold` は**失敗を記録する catch の中で**
`transport()` を呼ぶ — そこで落ちると本当の失敗が隠れ、「予約なしで進む」はずだった道が切れる。そこで
`@NotUpstreamCall`(アノテーション — メソッド名の文字列で除くと、名前を変えたときに黙って再び包まれる)を付けたメソッドは
そのまま通る。

**開いたあと何が変わるか** — 結果は同じで(クーポン見積の失敗 → 注文を拒否、在庫予約の失敗 → 予約なしで進む)**待ちが消える**:
期限 3 秒 × 注文ごと → 即時。条件は Feign と同じ(直近 20 回のうち 10 回以上 · 失敗率 50% → 30 秒開く → 半開き 3 回)。

**テスト 7 件**(`GrpcUpstreamFailuresTest`) — コードごとの判定 · 原因の連鎖 · 繰り返す UNAVAILABLE で開く(開いたあとは相手を
呼びもしない) · INVALID_ARGUMENT では開かない · Feign の判定も生きている · 状態指標 · メタデータの通過。伝送スイッチの
テスト二つに「gRPC のポートはプロキシの後ろ」を足した。ミューテーション 7 件で確認(コードを抜く · コードを足す ·
連鎖を切る · フィルタを抜く · 包みを抜く二つ · 足した判定を無視)。

### 11-9. ロードバランシング(2026-12-25)

**症状。**gRPC は HTTP/2 の接続 1 本を長く使い、その上に呼び出しを多重化する。普通の ClusterIP Service の後ろでは、その接続が
**最初につながった Pod ひとつに固定される** — 宛先が 2 個 + HPA(最大 3)でも 1 つの Pod しか働かない。HTTP(Feign)では呼び出し
ごとに接続を選ぶので無かった問題である。だから切り替える前にこれを先にやった(§11-7)。在庫予約も同じ条件なのでまとめて直した。

**直したもの三つ** — ひとつでも欠けると静かに半分になる:

| 何 | どこ | 欠けると |
| --- | --- | --- |
| headless Service(`clusterIP: None`) | `k8s/41` · `k8s/45` の `<サービス>-grpc` | DNS が Service のアドレスひとつしか返さない — 方針を設定しても分けるものが無い |
| クライアントの方針 `round_robin` | `GrpcClientChannels.balanced`(二つの伝送設定が共に使う) | 既定の `pick_first` — アドレスが複数でも最初のものに固定 |
| 証明書の dnsNames | `k8s/96` の `<サービス>-grpc` · その FQDN | すべての呼び出しが証明書の検証で壊れる — 検証は **Pod のアドレスではなくチャネルの authority**(宛先のホスト名)で行う |

**⚠️ 増えた Pod は自動では入ってこない。**grpc-java(1.84)の DNS リゾルバは定期的に引き直さない — 引き直すのは接続が切れて
LB 方針が要求したときだけである。そのため **減った Pod はすぐ** 外れるが(接続が切れる)、**HPA が増やした Pod は何も切れないので
永遠にトラフィックを受け取らない** — 増やす理由は負荷を分けることなのに分かれない。`GrpcClientChannels.rediscover` が周期
(既定 60 秒、`*.grpc.refresh-ms`、0 なら切る)ごとにチャネルを idle に送り、**次の呼び出しで名前を引き直させる**。進行中の
呼び出しは影響を受けない(`enterIdle` の契約)。代償はその周期の最初の呼び出し 1 本に接続確立(mTLS のハンドシェイク)が付くこと —
クラスタ内なので数 ms 〜 数十 ms、期限 3 秒に比べれば小さい。この Bean は **伝送が grpc のときだけ** 作る
(`@ConditionalOnProperty`) — http でも作ると使わないチャネルを起こし、Netty のスレッドが立つ。

**ガード** — B-73 ⑥ がサーバーごとに四つをまとめて見る: 宛先が headless の名前を指すか · その Service がマニフェストに
`clusterIP: None` であるか · k8s/96 の dnsNames にその FQDN があるか · 伝送設定が `balanced(…)` と `rediscover(…)` を使うか。

**テスト 4 件**(`GrpcClientChannelsTest` — 実際の Netty サーバー二つ + 二つのアドレスを返すネームリゾルバで headless を模倣):
10 回呼んで両方が受け取る · **方針なしでは片方しか受け取らない(対照 — 直したいその症状)** · ティッカーがチャネルを idle に送り
そのあとも呼び出せる · 切ればティッカーが無い · 閉じればティッカーのスレッドが消える(デーモンである)。二つのポートのテストには
条件アノテーションの検査を足した。変異 9 件で確認(headless を外す · 旧名 · dnsNames を外す · 方針を設定しない · `pick_first` ·
idle に送らない · 0 でもティッカー · 条件を外す · デーモンでない)。

**残り。**切り替え後の計測(§11-7) — 一つの Pod への寄りが解けたかは Pod ごとの `grpc.server.calls` で見る。メッシュ(docs/113)
を入れればこの三つはメッシュが肩代わりする。
