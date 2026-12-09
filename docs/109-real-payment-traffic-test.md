# 109. 実決済トラフィック試験 — 計画

> 🛠️ 2026-12-06 **決定(§4) · ① 実装済み(§6)** — PG モック(WireMock、`ops/pg-mock`) · `ops/53 paymock` · `payment` · `payment-report`。ES 切り替えの前に実習で回す。
> 🗓️ 2026-12-03 作成 — 計画のみ(実装なし)。今の負荷試験は金が動かない — `ops/k6/order.js` は銀行振込を開始してからキャンセルし、
> カード · PayPal · PortOne の決済は一度も自動で回ったことがない(偽のカード決済器はない — `DisabledPaypalOrderVerifier` は検証を飛ばすだけで返金はできない)。
> 関連: [35 決済検証](35-payment-verification.md) · [49 決済手段](49-payment-providers.md) · [70 決済のアトミック性](70-2fa-secret-and-payment-atomicity.md) ·
> [108 配送トラフィック試験](108-delivery-traffic-test.md) · [100 デモアカウント](100-demo-accounts.md) · [85 デプロイ手順書](85-release-deploy-runbook.md)

## 0. 要約

| | 決めたこと(案) |
|---|---|
| なぜ | 決済は失敗すると金がかかる — 二重決済 · 決済されたのに注文は決済前 · 返金漏れ。その防御(冪等キー · `Payment-Attempt` · 行ロック · 決済突合 · アラート)は単体 · コンテナ試験だけで、**実際の決済会社と同時に複数件**を回したことがない |
| 大原則 | **負荷は決済会社のテスト環境(sandbox · test mode)でのみ**。実際の金(live)は**負荷ではなく数件の確認** — 決済会社の規約が live の負荷を禁じ、実決済の手数料は返金しても戻らないところがある |
| 三つの層 | ① 自分たちのサーバーだけを攻める(決済会社の応答 · Webhook を署名して真似る) ② sandbox で端から端まで(ブラウザ自動化、同時 1 〜 3) ③ 本番 live 数件 + 即返金(人が見守る) |
| どこで | ① ② 実習 · ③ 本番(ユーザーの判断 · 人が実行) |
| 何を測るか | 決済確定の遅延 · Webhook 処理 · 二重決済 0 · 決済突合アラート 0 · 返金反映 · アウトボックス · DLT |
| 止める | `OrderDuplicatePayment` · `OrderPaymentUnconfirmed` · `OrderPaymentForInactiveOrder` · DLT のどれか一つでも → その場で止めて人が確認 |

## 1. 層ごとに

### ① サーバーだけを攻める — 実習、決済会社の呼び出しなし

- **目的**: 決済会社ではなく**自分たち側**(order の決済確定 · Webhook · サガ · pay · アウトボックス)に集中したときを見る。決済会社のレート制限 · 規約と無関係に毎秒数十まで。
- **方法(案)**: 決済会社の応答を真似る試験専用の決済器 — 実習プロファイルでだけ有効になる「偽カード」手段を order に置くか(コード)、決済会社の Webhook を自分たちの試験用シークレット(実習の `whsec_` · PortOne V2 の Webhook シークレット)で署名して送り Webhook の経路だけを攻めるか(コードなし — ただし確定の経路が決済会社 API を再照会するとその部分は塞がる)。**§4 で決める**。
- **揺さぶり**: 同じ決済の Webhook 二回 · 確定と Webhook が同時 · 別タブでの二つ目の決済開始(`Payment-Attempt`) — 二重決済アラートが 0 で、注文が一度だけ PAID になるか。

### ② sandbox で端から端まで — 実習、決済会社のテスト環境

| 手段 | テスト環境 | 自動化 |
|---|---|---|
| Stripe | `sk_test_` キー(接頭辞がテストと本番を分ける — 設定に別のスイッチはない) · テストカード | Checkout の決済画面をブラウザ自動化(Playwright)で — Stripe は決済画面の完了を API で代行できない |
| PayPal | `PAYPAL_ENV=sandbox`(実習 · デモの既定) · sandbox 購入者アカウント | 購入者の承認画面をブラウザ自動化で |
| PortOne(イニシス日本決済) | テストチャネル(JPPG) | 決済画面がイニシスのテストサーバー `devcbt.inicis.com` で接続タイムアウト(docs/49 §6 — IP 許可リスト) — **解消されるまでは外す** |
| 銀行振込 | 決済会社なし | k6 — 入金確認は管理者 API(docs/108 と同じ道) |

- 形: 同時 1 〜 3 · 手段ごとに 50 件 · うち 10 件は返金(管理者返金 → 決済会社 → Webhook → 注文 REFUNDED)。
- 決済会社のテスト環境のレート制限を超えないように(例: Stripe のテストモードは毎秒数十リクエスト) — ここで測るのはスループットではなく**正確さ · 最後までの遅延**。

### ③ 本番 live 数件 — ユーザーが実行

- 手段ごとに 1 〜 3 件 · 最小金額の試験専用商品(客の一覧に見えないように) · 決済直後に管理者返金 → 決済会社コンソールで返金を確認 · 注文 · pay · 通知メールを確認。
- 行うとき: 決済関連のデプロイの後 · 決済会社のキー · Webhook の交換の後 · 四半期に一度。
- 費用: 決済会社によっては返金しても手数料が残る — 件数 × 最小金額 × 手数料率を事前に書いておく。

## 2. 測るもの · 基準(案)

| 測るもの | どこで | 基準 |
|---|---|---|
| 決済確定の遅延(画面が閉じる → 注文 PAID) | ブラウザ自動化の時刻 · 注文履歴 | p95 < 5 秒 |
| Webhook 処理 | order ログ · 決済会社コンソールの Webhook 再試行数 | 再試行 0 |
| 二重決済 | `order_duplicate_payment_total` | 0 |
| 決済突合 | `order_payment_unconfirmed`(アラート `OrderPaymentUnconfirmed`) | 0 |
| 返金反映 | 管理者返金 → REFUNDED · pay CANCELED · 通知 | すべて |
| アウトボックス · DLT | `outbox_pending_oldest_age_seconds` · `kafka_dlt_records_total` | < 60 秒 · 0 |

## 3. 安全装置

- 本番(③)は**自動では回らない** — スクリプトがあっても本番なら件数の上限(手段ごとに 3) · 金額の上限 · 人の確認(y) · 返金までを一つの束に、決済会社のキーが live か(`sk_live_` など)を画面に知らせる。
- 実習 · デモ(①②)は live キーなら開始を拒否する(デモの設定はすでに PayPal sandbox のみ · live の Stripe キーを拒否する)。
- 秘密(決済会社のキー · Webhook シークレット · テストカード · sandbox アカウントのパスワード)はコマンドライン · 会話 · コミットに書かない — 標準入力か実習の Secret。

## 4. 決めること

| 何を | 選択肢 | 推奨 |
|---|---|---|
| ① の決済の真似 | (ア) 実習専用の偽カード手段(order コード · 本番イメージにも入るがスイッチで無効) (イ) Webhook の署名の真似だけ(コードなし、確定の経路の一部は測れない) | ✅ **2026-12-06 決定 — (ウ) PG モック**: 実習の order-service の `STRIPE_API_BASE_URL` だけを WireMock に(本番コードそのまま · 本物の接続コードが負荷を受ける)+ k6 が署名した Webhook。業界標準(負荷は PG を呼ばない — 速度制限 · 約款 · 費用)。stripe-mock は固定応答で当方の金額照合を通らないので使わない |
| ② に使う手段 | Stripe · PayPal · 銀行振込(PortOne はテストサーバーが解消された後) | ✅ **カード(Stripe test)** — 決済画面(Checkout)は API で完了できないので Playwright がテストカードを入れる、ケース(3DS · 拒否 · 返金)を埋めるためだけ(数十件 · 同時 1 〜 3 — Stripe はホスト型決済画面の自動化を推奨しない、開始前に文書確認)。PayPal は購入者のログインが必要 — 人が一度ログインした状態(storageState、リポジトリ外)で数件 |
| ③ をやるか · いつ | 決済関連のデプロイごと / 四半期ごと / やらない | ✅ **本番は sandbox(Stripe test · PayPal sandbox)** — ③ は「live 確認」ではなく「本番 sandbox 確認」(本番 Webhook 登録 · サーバーのキーとフロントの client id が同じ環境 · egress · メール): 手段ごとに決済 1 + 全額返金 · Webhook 到着、決済関連のデプロイごと(費用 0)。ケース全体は ① ② — ③ は固定セット、設定に触れたデプロイだけそのケース 1 件を足す。**実決済(live)は docs/110 §3-1** — オープン時に許可リスト + 手段ごとに決済 1 · 即時返金 |
| ブラウザ自動化ツール | Playwright(フロントの試験にすでにあるか確認) / k6 browser | ✅ Playwright(② だけ — ① はブラウザなし) |

## 5. 段階

| 段階 | やること | 終わりの条件 |
|---|---|---|
| 1 | §4 の決定 · 本番で有効な決済手段の確認 | 表を埋める |
| 2 | ① の実装(Webhook 署名の真似 k6 · 揺さぶり三つ) · 実習で実行 | 二重決済 0 · アラート 0 |
| 3 | ② の自動化(手段ごとに 50 件 · 返金 10) · 実習 | すべての注文の決済 · 返金が決済会社コンソールと合う |
| 4 | ③ のチェックリスト · 本番で数件(ユーザー) | 返金まで確認 · 手数料を記録 |
| 5 | 結果を docs/35 · docs/49 · docs/91 に | — |

## 6. ① 実装(2026-12-06) — PG モック + カード決済の負荷

| 場所 | 何 |
|---|---|
| `ops/pg-mock/mappings/stripe-*.json` | WireMock のマッピング三つ — セッション作成(セッション id = `cs_mock_<金額>_<通貨>_<trackingId>` — 状態なしで照会が同じ金額 · 注文参照を返す) · 照会(常に paid) · 返金(要求金額のまま)。遅延 lognormal 中央 120 〜 200ms。**`sk_test_` キーにだけ応答する**(live キーなら 404 — 実習設定のミスでも決済が「成功」しない) |
| `ops/pg-mock/pg-mock.yaml` | Deployment · Service `pg-mock`(ecommerce 名前空間 · 8080 — k8s/95 の同一名前空間で許可されたポートなのでポリシーを直さない · リクエスト記録オフ) |
| `ops/53 paymock on\|off\|status` | 実習のみ — マッピングの ConfigMap · モック → order-service の `STRIPE_API_BASE_URL` をそちらへ(再起動)、off はアドレスを消して下ろす |
| `ops/k6/payment.js` · `payment-plan.js` | カート → 注文(stripe) → 在庫確保の更新(`Payment-Attempt`) → セッション → 確定経路(復帰 40 · Webhook 20 · 同時 30 · Webhook 二回 + 復帰 10 %) → 決済済みまでの時間(`payment_paid_ms`) → 返金 10%。揺さぶり: 別ウィンドウの決済開始 5%(400 であるべき) · 誤った署名の Webhook 5%(400 であるべき)。判定: 決済の消失 · 別ウィンドウの通過 · 誤署名の通過 0 |
| `ops/53 payment` | 実習 · order-service がモックを向いているときだけ(本物の Stripe なら k6 の前に止まる)、Webhook の秘密は実習の `stripe-test.env` から k6 の環境変数でだけ |
| `ops/53 payment-report` | モック決済の注文(`cs_mock_`)の状態 · PAID に二回変わった注文(あれば終了 1) · 決済が付かなかったカード注文 |

- 試験: `StripeMockContractTest`(コンテナ — リポジトリのマッピングを載せた WireMock に**本物の `StripeCheckoutGateway`**: セッション → 照会(金額 · 注文参照) → 返金 → Webhook 経路、JPY · USD 小数、live キー拒否 — 変異: 金額を壊すと失敗) · `LoadK6ScriptTest` +5(署名 = StripeWebhookVerifier の規則 · 経路の比率 · ガード · paymock · 報告 — 変異三つ)。
- **失敗の真似(同日追加)** — `paymock on slow`: `ops/pg-mock/faults` も載せ、注文参照の末尾 0 〜 3(約 25%)のセッション照会を 1 〜 7 秒に(order の読み取り上限 5 秒 → その一部がタイムアウト — その都度なので再試行すると大抵通る)。5xx · 429 も当方のコードでは同じ経路(`RestClientException` → 決済確認の失敗)なので遅延一つでその経路を通る。k6 は Stripe のように 2xx を受けるまで Webhook を再送する(2 · 4 · 8 · 8 … 秒 — 実際は三日)、「return」経路も決済済みが見えなければ Webhook が来る(Stripe は登録された Webhook を必ず送る)、返金はもう一度。判定は **決済の消失 0** だけ(確定 · Webhook · 返金の失敗 · 遅延しきい値は失敗の真似でないときだけ) — `ops/53` がモックのマッピングを見て `FAULTS` を渡す。試験 `StripeMockContractTest` +1(その分だけ遅く、待てば同じ答え — 変異: 末尾の範囲) · `LoadK6ScriptTest` 補強(変異: slow が faults を載せなければ失敗)。
- この試験が明らかにしうること(実習前のメモ): 確定がタイムアウトなら画面は「反映が遅れている」だけを見せ、確定をやり直さない(`StripeReturn.jsx`) — その後は Webhook だけ。Webhook のセッション照会の失敗は `PaymentVerificationException`(DomainException) → **400** で、コントローラーのコメントは「400 なら Stripe は再試行しない」と書いている — Stripe は 2xx 以外なら再送すると理解しているので結果は同じかもしれないが、一時的な失敗(PG の遅延)を恒久的な失敗に分類するのは正しくない。実習の結果で確認してから直す(一時的な失敗 → 500)。
- まだのもの: PayPal のマッピング — ② の後。

### 6-1. 実行(実習 — ユーザー)

```bash
# 一度だけ: 実習の Stripe キーファイル(本物の Stripe を呼ばないので値は形式だけ — sk_test_… · whsec_…)、アプリ Secret に載せる
#   ~/.ecommerce-msa/demo/stripe-test.env  →  STRIPE_SECRET_KEY=sk_test_loadmock  STRIPE_WEBHOOK_SECRET=whsec_<任意 32 文字>
# 実習の Secret に STRIPE_ENABLED=true とテストキーを載せる
./ops/53-load-k6.sh paymock on                  # モック + order-service のアドレス
./ops/53-load-k6.sh limits load
USERS=200 ./ops/53-load-k6.sh payment           # 既定の階段(最高毎秒 10) · RATE · STAGES で変える
./ops/53-load-k6.sh payment-report load-results/payment-<UTC>
./ops/53-load-k6.sh limits default
./ops/53-load-k6.sh paymock off                 # 必ず — 有効のままだと実習の Stripe 決済が常に「成功」
```

### 6-2. 初回実行の結果(2026-12-07 — 実習)

条件: 既定の段階(最高毎秒 10 · 7 分 30 秒)、客 200、order Pod 3 · プール 5、ゲートウェイのバルクヘッド Pod あたり 25。

| 回 | イメージ | 注文作成の成功 | 決済済みまで p95 · p99 | 決済の消失 · PAID 二回 · 誤署名の通過 |
|---|---|---:|---|---|
| ① 正常 | `b6c166719058` | 100% | 0.88 · 4.35 秒(Webhook 再送 31) | 0 · 0 · 0 |
| ② 障害の模倣(slow) | `b6c166719058` | **56%** | 55.9 秒 · 1 分 29 秒 | 42 · 0 · 9(→ 下記、実際は 5xx) |
| ③ slow · 照会をトランザクション外(最初の修正) | order `b73e10af8b44` | 49% | 57.8 秒 · 1 分 25 秒 | 30 · 0 · 0 |
| ④ slow · 短い読み取りもトランザクション内 | order `db1bc20f1bc4` | 84% | — | 8 · 0 · 0 |
| ⑤ slow · 決済経路のバルクヘッド分離 | + gateway `afdc9d9a428a` | **100%** | 44.4 秒 · 1 分 12 秒 | 66 · 0 · 0 |
| ⑥ 正常(回帰確認) | ⑤ と同じ | 100% | **0.85 · 0.96 秒**(再送 0) | 0 · 0 · 0 |

- 🐛 **決済記録が注文行をロックしたまま決済会社を呼んでいた**(`OrderDataService.recordPayment` 全体が `@Transactional`): 決済会社が数秒遅れると order のプール 5 がその待ちで全部埋まり(待ち 22 〜 24)、決済と無関係な注文作成 · 照会が失敗した — 本番でも Stripe · PayPal · ポートワンのどれかが遅れた瞬間に同じことが起きる。修正: 短い読み取り専用トランザクションで反映済み · 取消 · 他人の注文を除外 → トランザクション外で照会 → 短いトランザクションで読み直してロックし、同じ検査 + 照合 · 記録(OrderCacheService · OrderDataService の `recordPayment` は NOT_SUPPORTED)。⚠️ 最初の修正(③)は前段の読み取りをトランザクションのない派生クエリで呼び、Hibernate がその接続を照会の終わりまで離さなかった — 負荷中 orderdb の接続 15 本がすべて `idle` で 5 秒ずつ(`pg_stat_activity`)、偽のトランザクションマネージャーの単体試験では見えなかった → 実プールのコンテナ試験 `PaymentVerifyConnectionReleaseTest`(照会中に使用中の接続 0、変異で 1) · 単体 `PaymentVerifyOutsideTransactionTest`。
- 🐛 **ゲートウェイのバルクヘッド 1 つを注文全体で共有していた**: 遅い確定 · Webhook が `orderServiceCircuitBreaker` の席を持ち、注文作成 · 照会まで `BulkheadFullException` 503(1,889 回)。決済会社を呼ぶ経路(セッション · 確定 · PayPal · ポートワン確定 · 返金)と Webhook 3 つを `orderPaymentCircuitBreaker` へ(catalog 検索のバルクヘッドと同じ方式、`RouteMatchingTest`)。⑤ で注文作成 · 照会の失敗 0 — 決済会社の障害が決済経路の中に閉じ込められる。その代わり決済のバルクヘッド(Pod あたり 25 × 2)が遅い確定 · Webhook 再送で埋まり、セッション作成の 53% が即 503、k6 の Webhook 再送の窓(約 60 秒)の中で決済済みにならなかった注文 66 — 実際の Stripe は 3 日間再送するので消失ではないが、**決済バルクヘッドの大きさ · order の決済会社読み取り上限(5 秒) · 客の画面の再試行** は判断が残る(実際の決済会社の遅延分布を見てから)。
- 🐛 試験ツール: 「誤署名の通過」が 400 以外のすべての応答を数え、過負荷の 5xx 9 件がセキュリティ欠陥に見えた(署名検証は DB の前 — 通過はなかった) → 2xx だけを通過、それ以外は `bad_signature_other`。
- 残る警告(欠陥ではない): サガの「既に過ぎた状態」の無視(`Order with ID … not found`、回ごとに 14 〜 101 — 同じ決済応答が状態が進んだ後に届く)、正常回の返金 · 二重決済の警報 0。
