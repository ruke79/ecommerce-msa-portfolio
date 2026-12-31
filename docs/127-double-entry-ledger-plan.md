# 127. 決済の複式簿記元帳 — 設計

> 🌐 日本語

作成 2026-12-18（ユーザー — 「決済サービスに複式簿記がまだ未実装のようだが」→「docs/127 の設計文書から」） · 状態 🔨 P1 コード完了（2026-12-18 — §8 の六つすべて推奨案で決定、結果 §9-1） · P1-1 の埋め戻し · P2 の毎日の照合のコード完了（2026-12-19 — §9-2 · §9-3）· 本番反映 · 埋め戻し完了（2026-12-31 — 51 件、照合 0、[docs/129 §5](129-ledger-runbook.md)） · P3 の精算照合はまだ
先行文書: [docs/49](49-payment-providers.md)（提供者 · 決済確認 · 返金のルール） · [docs/53](53-restock-and-sold-out.md)（在庫不足の自動返金） · [docs/76](76-order-status-read-model.md)（注文状態は `OrderStatusChanger` だけで） · [docs/123](123-system-design-interview-mapping.md)（Vol.2 11 章 決済システム · 12 章 電子ウォレット）

## 0. 一行

お金が動く四つの場所（決済確認 · 自分たちの返金 · 提供者コンソールの返金 · 銀行振込の入金確認）で、**同じトランザクションで仕訳を積む**元帳を作る。元帳は**積むだけ**（更新 · 削除禁止 — 誤りは反対仕訳で）、**取引ごとに借方合計 = 貸方合計**をアプリと DB の両方で守る。推奨の置き場所は決済サービス（pay）ではなく **order-service の中の `ledger` スキーマ**（§3 — お金が動く瞬間が order のトランザクションの中にある）。売上は決済ではなく**配送完了で認識**する（それまでは前受金、§4-2）。PG 手数料 · 精算入金 · 為替差は PG 精算の照合（P3）で入れる。

## 1. 今

| どこ | 何を記録するか | 足りないもの |
|---|---|---|
| pay-service `pay.payment` | 決済一件 = 一行（`amounts` · `payment_status` COMPLETED / CANCELED / FAILED · 通貨列なし） | 返金ならその行を CANCELED で**上書き**する（`Payment.markCanceled`）。いつ いくら出たかの履歴がない。**部分返金は来ない** — order が CANCELED を送るのは残り数量が 0 になるときだけ（`OrderDataService.refundOrder` · `recordExternalRefund`） |
| order-service `orders.orders` | `total`（店舗通貨） · `total_before_discount` · `shipping_price` · `refunded_amount` · `refunded_charged_amount` · 請求通貨 `currency` · `charged_amount` · `fx_rate`（V6 · V9） | 累計値だけ — 時点ごとの残高を作り直せない。クーポン割引は `total_before_discount − total` を計算して初めて見える |
| order-service `orders.order_refund`（V9） | 返金一件 = 一行 — 店舗通貨 `amount` · 請求通貨 `charged_amount` · `currency` · 品目 JSON · 返金参照 | 決済側の相手勘定がない（何から抜けたお金か） |
| 提供者の呼び出し | order-service `payment/` — PayPal · Stripe · PortOne（仮想口座を含む） · 銀行振込（状態機械、`BankTransferService`） | PG 手数料を読む所がない（PayPal `seller_receivable_breakdown` · Stripe balance transaction を使っていない）。精算入金の記録なし |
| 紛争 · チャージバック | `PaypalWebhookService` — 紛争はログ · 指標（`order.payment.dispute`）だけ、お金が実際に抜けたチャージバックは `recordExternalRefund` | チャージバック手数料なし |

**だから今は答えられない質問**: ある日の時点で PG から受け取るお金（未収金）はいくらか · 売上 − 返金 − 割引 = 純売上はいくらか · 配送前でまだ売上ではないお金（前受金）はいくらか · PG の精算明細と自分たちの記録は合っているか。

⚠️ docs/123 の Vol.2 11 章の行が「再照合」を `ReviewRatingReconciler` と対応させていたが、それはレビュー評価の照合で決済の照合ではない — 決済の照合はこの文書の P2 · P3（同じコミットでその行を直した）。

## 2. 目標 — 何を保証するか

1. **積むだけ** — `ledger_entry` · `ledger_transaction` は INSERT のみ。UPDATE · DELETE は DB トリガーが拒否する。訂正は反対仕訳（逆仕訳）をもう一つ積む。
2. **貸借一致** — 取引一つの借方合計 = 貸方合計（通貨ごと）。アプリが書く前に確かめ、DB の遅延制約トリガー（`DEFERRABLE INITIALLY DEFERRED`）がコミット時にもう一度確かめる — アプリ側の確認を忘れたコードもコミットで止まる。
3. **冪等** — 取引ごとに冪等キー（`source_key`、一意制約）。同じ出来事が二度来ても一度だけ積む（Webhook の再送 · リトライ · 自動返金のリトライ）。
4. **原子性** — 仕訳はお金の状態を変える**まさにそのトランザクション**で書く。「注文は返金されたのに元帳にはない」が起きない（だから §3 で order を勧める）。
5. **注文ごとに閉じる** — すべての返金が終わった注文の PG 未収金残高はちょうど 0。部分返金の丸めの端数は最後の返金（「残り全部」、`remainingRefundable`）が片付けるので、元帳は**注文が保存した金額をそのまま**使う（元帳で計算し直さない）。

やらないこと: 税務帳簿 · 付加価値税の申告 · 財務諸表。これは**運用の照合と質問に答えるための管理元帳**だ。クーポン原価 · 商品原価（売上原価）も扱わない — 在庫単価がない。

## 3. 置き場所 — どのサービスに置くか

| 案 | 形 | 長所 | 短所 |
|---|---|---|---|
| **A. pay-service** | order がお金が動くたびに新しいイベント（または `PaymentRequest` v4 — Avro 履歴 `common/src/main/resources/avro-history`）をアウトボックスで送り、pay が受けて仕訳 | 名前どおり決済サービスに元帳。order がこれ以上大きくならない | 原子性が崩れる — 元帳が order より**遅れる**（アウトボックス · Kafka の遅延、ブローカー停止中は滞留）。部分返金 · 配送完了 · 銀行振込の入金確認をすべて新しいイベントで運ぶ必要がある。イベントを一つ漏らすと黙ってずれる → 照合が**必須** |
| **B. order-service の `ledger` スキーマ**（推奨） | 同じ DB · 同じトランザクション。`ledger` パッケージ一つ（`LedgerPoster` · 勘定表 · 仕訳ルール）、注文側は `poster.post(...)` を一行ずつ | 原子性そのまま（§2-4）。金額 · 通貨 · 為替レート · 品目がすべて既にここにある。新しいイベント · Avro の版上げなし | order が会計まで知る。後で切り出すならその時イベントに変える必要がある — だから**スキーマとパッケージを分けて**境界を先に引いておく（他のパッケージが `ledger` 表を直接読まない — ガード） |
| C. 新しい ledger-service | すべてのお金のイベントを受ける独立サービス | 境界が最もきれい | A の短所すべて + サービスが一つ（Pod · デプロイ · イメージ · 指標）増える。今の規模には大きい |

**推奨 B。** このリポジトリのルール（真実は order の DB）と同じ方向だ。pay-service は今どおり「決済の記録 · 応答」をし、元帳には触れない。Alex Xu Vol.2 11 章の元帳も「決済サービスが PSP の応答を受けた後に」書くが、このリポジトリで PSP の応答を受けるのは order だ。

## 4. 勘定と仕訳

### 4-1. 勘定表（最初は十）

| コード | 名前 | 種類 | 増える側 | 意味 |
|---|---|---|---|---|
| 1100 | PG 未収金 · `<提供者>` | 資産 | 借方 | 提供者が承認したがまだ精算入金されていないお金 — 提供者ごとの補助勘定（PAYPAL · STRIPE · PORTONE） |
| 1110 | 銀行振込の口座 | 資産 | 借方 | 管理者が入金を確認したお金（既に自分たちの口座にある） |
| 1200 | 銀行（精算入金） | 資産 | 借方 | P3 — PG の精算が入ったお金 |
| 2100 | 前受金 | 負債 | 貸方 | 決済済みだがまだ配送完了前の注文のお金（返すかもしれないお金） |
| 4100 | 商品売上 | 収益 | 貸方 | 配送完了で認識 |
| 4200 | 配送料収益 | 収益 | 貸方 | 〃 |
| 4900 | 売上割引（クーポン） | 収益の控除 | 借方 | 〃 — 割引を売上から引かず別に見せる |
| 4950 | 売上戻り | 収益の控除 | 借方 | 配送完了**後**の返金（返品） |
| 5100 | PG 手数料 | 費用 | 借方 | P3 |
| 5200 | 為替差損益 | 費用（負なら利益） | 借方 | P3 — 請求通貨の精算額と店舗通貨の帳簿の差 |

金額は**店舗通貨**（`payment.base-currency`、今は USD）で積む。請求通貨 · 請求額 · 為替レートは仕訳行の参考列（`charged_amount` · `charged_currency` · `fx_rate`）として一緒に残す — 注文に固定された値（`Order.fxRate`）をそのまま。貸借一致の検査は店舗通貨の金額だけで行う（§8 ②）。

### 4-2. 出来事ごとの仕訳

`T` = `total`、`B` = `total_before_discount`、`S` = `shipping_price`、割引 `D = B − T`、商品分 `M = B − S`（`OrderPricing.Amounts.merchandise`）。クーポンが総額より大きく `T = 0` でも `M + S − D = T` で貸借が合う。

| # | 出来事 | 今のコードの位置 | 借方 | 貸方 |
|---|---|---|---|---|
| E1 | カード · PG の決済確認 | `OrderDataService.recordPayment`（アウトボックスに COMPLETED を書く所） | PG 未収金 · 提供者 `T` | 前受金 `T` |
| E2 | 銀行振込の入金確認（管理者） | `BankTransferService.confirmDeposit` → `OrderDataService.confirmDeposit` | 銀行振込の口座 `T` | 前受金 `T` |
| E2' | PortOne 仮想口座の入金（Webhook） | `PortOnePaymentService` の決済完了 → `recordPayment` | PG 未収金 · PORTONE `T` | 前受金 `T` |
| E3 | 配送完了（売上認識） | `OrderStatusChanger` が `DELIVERED` に変える所（`OrderDeliveryStatusService.apply`） | 前受金 `T − R₀` · 売上割引 `D'` | 商品売上 `M'` · 配送料収益 `S'` |
| E4 | 返金 — 配送完了**前** | `refundOrder`（顧客 · 管理者 · 在庫不足の自動返金 `OrderStockShortageService`） | 前受金 `r` | PG 未収金 · 提供者 `r` |
| E5 | 返金 — 配送完了**後**（返品） | 〃 | 売上戻り `r` | PG 未収金 · 提供者 `r` |
| E6 | 提供者コンソールの返金 · チャージバック | `recordExternalRefund`（PayPal Webhook など） | E4 または E5 と同じ | 〃 |
| E7 | 銀行振込注文の返金 | `refundOrder` — 管理者だけ、**口座に送金した後**に記録する（顧客が呼ぶと拒否、自動返金なし） | 前受金 または 売上戻り `r` | 銀行振込の口座 `r` |
| E8 | PG 精算入金（P3） | 精算照合バッチ | 銀行 `n` · PG 手数料 `f` · 為替差 `x` | PG 未収金 · 提供者 `g`（`n + f + x = g`） |

- `r` はその返金が注文に残した店舗通貨の金額（`OrderRefund.amount` — `RefundPricing.storeAmount` または外部返金の換算額）そのまま。
- **E3 の `R₀`** = 配送完了前に既に返金された金額。配送完了時には残った前受金だけを売上に移す。商品 · 配送料 · 割引の配分（`M'` · `S'` · `D'`）は §8 ④ のルールで行い、**最後の行が端数を受ける**（`M' + S' − D' = T − R₀` がちょうど合うように）。全額が配送前に返金されていれば E3 は積まない。
- 決済前の取り消し（PayPal 承認の取り消し · 入金期限切れ）はお金が動いていないので仕訳なし。
- PayPal の**紛争オープン**はまだお金が抜けていない — 仕訳なし（今どおりアラートだけ）。お金が抜けたら E6。
- 売上認識を配送完了（`DELIVERED`）にするか購入確定（`COMPLETED`）にするかは §8 ③。

### 4-3. 注文一つ — 例

店舗通貨 USD · PortOne（KRW 請求） · 商品 100 + 配送 5 − クーポン 10 = 95。配送前に商品一つ 30 を部分返金、その後配送完了。

| 出来事 | 借方 | 貸方 | PG 未収金残高 | 前受金残高 |
|---|---|---|---|---|
| E1 | PG 未収金 · PORTONE 95 | 前受金 95 | 95 | 95 |
| E4 | 前受金 30 | PG 未収金 · PORTONE 30 | 65 | 65 |
| E3 | 前受金 65 · 売上割引 6.67 | 商品売上 66.67 · 配送料収益 5 | 65 | 0 |

（E3 の配分は §8 ④ の推奨案 — 配送料 5 を先に、残りの純商品分 60 を元の比率（割引 10 / 商品 100）で戻して商品 66.67 · 割引 6.67。借方 71.67 = 貸方 71.67。）精算入金（E8）まで来ると PG 未収金 65 が 0 になる。

## 5. 表

```sql
-- order-service、スキーマ ledger（V31 — 次の番号） — ⚠️ 実装は下の表の形に従うが置き場所が違う（すぐ下の「実装」）
ledger.account(code PK, name, kind, normal_side, provider NULL, active)
ledger.transaction(
  transaction_id bigint PK,          -- TSID
  source_key varchar(120) UNIQUE,    -- 冪等キー: 'pay:<orderId>' · 'refund:<orderRefundId>' · 'deliver:<orderId>' · 'settle:<提供者>:<精算 id>' · 'reverse:<元の取引 id>'
  kind varchar(30),                  -- PAYMENT · REFUND · RECOGNIZE · SETTLEMENT · REVERSAL · BACKFILL
  order_id bigint NULL, occurred_at timestamptz, recorded_at timestamptz, reverses bigint NULL)
ledger.entry(
  entry_id bigint PK, transaction_id FK, account_code FK,
  side char(1) CHECK (side IN ('D','C')), amount numeric(19,2) CHECK (amount > 0),
  currency char(3),                  -- 店舗通貨
  charged_amount numeric(19,2) NULL, charged_currency char(3) NULL, fx_rate numeric NULL)
```

**実装（V31、2026-12-18）**: 新しいスキーマは作らず `orders` スキーマに `ledger_account` · `ledger_transaction` · `ledger_entry`（新しいスキーマは本番 DB アカウントの CREATE 権限に頼ることになる）。`transaction_id` · `entry_id` は identity（TSID ではない — ブラウザに送らない）、店舗通貨 `currency` は取引（`ledger_transaction`）に一つ、請求通貨 · 為替レートは行ごとの参考列。勘定は十二（`1100-PAYPAL` · `1100-STRIPE` · `1100-PORTONE` · 1110 · 1200 · 2100 · 4100 · 4200 · 4900 · 4950 · 5100 · 5200 — 1200 · 5100 · 5200 は P3 で使う）。ビューは `orders.ledger_balance_by_order` 一つ（勘定ごとは P2 で）。

- **貸借一致トリガー**: `entry` に `CONSTRAINT TRIGGER … DEFERRABLE INITIALLY DEFERRED` — コミット時にその取引の `sum(D) = sum(C)` を確かめ、違えば例外。
- **積むだけトリガー**: `transaction` · `entry` の UPDATE · DELETE を拒否（`BEFORE UPDATE OR DELETE … RAISE`）。アプリの DB アカウントから権限を外すことも併せて検討（アプリが Flyway と同じアカウントなら権限だけでは防げない — トリガーが本線）。
- 残高は保存しない — 勘定 · 注文ごとの合計はビュー（`ledger.balance_by_account` · `ledger.balance_by_order`）で。行が増えたらその時に日次スナップショット表を足す。
- 金額は常に正 + `side` — 負の金額を置かない（符号と借方 · 貸方の両方が意味を持つと間違えやすい）。

## 6. コードの形

- **実装の名前（2026-12-18）**: `LedgerPoster` は `OrderLedger` になった — 出来事ごとのメソッド三つ `paid(order)` · `refunded(order, refund)` · `delivered(order)`、中で `post(LedgerTransaction)`。呼ぶ所は `poster.post(...)` の代わりにその一行。
- `com.project.order_service.ledger` — `LedgerPoster.post(LedgerTransaction)`: 貸借一致を確認 → 既に同じ `source_key` なら何もしない（`ON CONFLICT DO NOTHING` で 0 行なら飛ばす — 処理台帳 `ProcessedEventLedger` と同じ形） → INSERT。`@Transactional(propagation = MANDATORY)` — 呼び出し側のトランザクションの外で呼ぶとすぐ失敗（原子性 §2-4 をコードで強制）。
- `LedgerRules` — 出来事（E1 〜 E7）ごとに注文 · 返金の値を受けて仕訳行を作る純粋関数。金額を計算し直さず注文が保存した値を使う。
- 呼ぶ所（一行ずつ）: `recordPayment` · 銀行振込の入金確認 · PortOne 仮想口座の入金 · `refundOrder` · `recordExternalRefund` · `DELIVERED` への遷移。遷移は `OrderStatusChanger` 一か所で掛けられる（このクラスが既に状態変更とアウトボックスを一つのトランザクションに束ねている — docs/76）。
- ガード **B-125**（`common` の `LedgerGuardTest`、2026-12-18 — ④ 後のマイグレーション（V32 〜）が元帳を更新 · 削除したりトリガーを外したりしない · V31 のトリガー · `MANDATORY` も見る）: ① `ledger` 表を書くコードは `ledger` パッケージの中だけ ② そのパッケージに UPDATE · DELETE のクエリなし ③ 上の呼ぶ所の一覧のメソッドが `LedgerPoster` を呼ぶ（お金の経路を新しく作って元帳を漏らすことを防ぐ — 一覧はガードの中に置く）。

## 7. 照合

| 段階 | 何と何 | ずれたら |
|---|---|---|
| P2 内部照合（毎日） | 注文ごとに `total − refunded_amount` = 元帳のその注文の（PG 未収金 · 銀行振込の口座）純増 − 精算分。配送完了の注文は前受金残高 0 | 指標 `ledger_reconcile_mismatch` · アラート · ずれた注文 id のログ（金額だけ、個人情報なし） — 直すのは人が逆仕訳で |
| P2 貸借一致の点検（毎日） | 全体の借方合計 = 貸方合計 · 取引ごとの一致（トリガーが防ぐが、トリガーを外して入れた行を探す） | アラート |
| P3 PG 精算の照合 | 提供者の精算報告（Stripe balance transactions · PayPal 取引レポート · PortOne 精算明細）の一件ごとの金額 · 手数料 ↔ PG 未収金 | 精算仕訳 E8 + ずれの一覧。精算報告にだけある件（コンソールで直接決済など）は人が |

## 8. 決めること（ユーザー）

**決定（2026-12-18 ユーザー — 「推奨案で決定」）**: ① 〜 ⑥ すべて下の「推奨」列のとおり。

| # | 質問 | 推奨 | 他の案 |
|---|---|---|---|
| ① | 元帳の置き場所 | **B — order-service の `ledger` スキーマ**（§3） | A pay-service（イベント · 照合が必須） · C 新しいサービス |
| ② | 通貨 | **店舗通貨一つで積み、請求通貨は参考列** — 為替差は精算（P3）で一度に | 通貨ごとの勘定 · 貸借一致も通貨ごと（多通貨元帳 — 為替の再評価まで必要） |
| ③ | 売上認識の時点 | **配送完了（`DELIVERED`）** — それまでは前受金 | 決済時点（単純だが配送前の返金が売上を削る） · 購入確定（`COMPLETED` — 自動確定まで数日遅れる） |
| ④ | E3 の商品 · 配送料 · 割引の配分 | **配送料が先**（配送前の返金は商品分から — `RefundPricing` が配送料を最後の返金で片付けるのと同じ順序）、割引は商品分の比率、端数は商品売上 | 残りの比率で三つとも比例 |
| ⑤ | 既存注文の埋め戻し | **する** — P1 の最後に `BACKFILL` 取引で（元の時刻を `occurred_at` に、`source_key` は出来事のキーと同じ形なので後でリアルタイムの仕訳と重ならない） | 新しい注文からだけ（それ以前の注文は照合から外す必要がある） |
| ⑥ | PG 手数料 · 精算（P3） | **P3 に回す** — 提供者の API · レポートごとに別 · 外向きのアドレス（egress ポリシー k8s/97 の public グループ）も見る | P1 で決済応答の手数料だけ一緒に（PayPal のキャプチャ応答にはある · PortOne にはない — 提供者ごとに形が変わる） |

## 9. 順序

| 段階 | 何を | 終了条件 |
|---|---|---|
| P0 | この文書 · §8 の決定 | ユーザーの決定 |
| P0-1 | **まず再現**（先回り） — 今のデータで答えられないことを試験で: 部分返金二つ + 配送完了の注文一つで「前受金残高」 · 「注文の PG 未収金残高」を問うと答えがない（今の表では時点残高を作り直せない）ことを試験文書として残す | 失敗する試験（元帳なし） |
| P1 | 表 · トリガー（V31） · `LedgerPoster` · `LedgerRules` · 呼ぶ所 E1 〜 E7 · ガード B-125 | 試験: 出来事ごとの貸借一致 · 冪等（二度呼んで一度） · トランザクション外の呼び出しの失敗 · UPDATE/DELETE の拒否（Testcontainers PostgreSQL） · 注文一つの全生涯（§4-3）が閉じる · **変異**: 呼ぶ所を一つずつ消すと試験が失敗 · 貸借一致トリガーを外すと試験が失敗 |
| P1-1 | 既存注文の埋め戻し（⑤） | 埋めた後 P2 の内部照合のずれが 0（本番のコピー · 実習） |
| P2 | 毎日の内部照合 · 貸借一致の点検 · 指標 · アラート（promtool 試験） · 管理者向け照会 API（勘定残高 · 注文の元帳） | アラートの試験 · わざとずらした行を照合が見つける |
| P3 | PG 精算の照合 · 手数料 · 為替差 · 銀行勘定 | 提供者一つ（Stripe テストモード）から |

本番への反映は他のデプロイと同じ道（`ops/72` デプロイ前バックアップ → `ops/28`）。マイグレーションは表を**足すだけ**なので戻しても安全（`ROLLBACK-UNSAFE` なし）。


### 9-1. P1 の結果（2026-12-18）

- **V31** `orders.ledger_*` の三表 · 積むだけのトリガー二つ（`BEFORE UPDATE OR DELETE` → 例外） · 貸借一致の遅延制約トリガー二つ（行の借方 = 貸方 · 行のない取引の禁止、コミット時） · ビュー `ledger_balance_by_order`。
- **コード** `ledger` パッケージ — `LedgerLine` · `LedgerTransaction`（作る時に貸借一致 · 空の取引を拒否） · `LedgerAccounts`（提供者 → `1100-<提供者>`、銀行振込 → 1110） · `LedgerRules`（純粋関数: 決済 `pay:<注文>` · 返金 `refund:<返金 id>` · 認識 `deliver:<注文>` — 送料が先、商品 = 純商品分 × (B − S) / (T − S) を HALF_UP で丸め、割引が端数を受ける） · `OrderLedger`（`@Transactional(MANDATORY)` · `ON CONFLICT (source_key) DO NOTHING`）。
- **呼ぶ所**: E1 · E2' `OrderDataService.recordVerifiedPayment`（PayPal · Stripe · PortOne · 仮想口座はすべてこの短いトランザクションに来る） · E2 `confirmDeposit` · E4 · E5 · E7 `refundOrder` · E6 `recordExternalRefund` · E3 `OrderStatusChanger.change` の `DELIVERED` **または `COMPLETED`**（配送完了なしで購入確定が来る経路も — 同じキーなので一度だけ）。
- **元帳以前の注文**: `pay:` 仕訳のない注文の返金 · 配送完了は積まずにログだけ残す（P1-1 の埋め戻しがまとめて — 半分だけの元帳が照合を乱さないように）。
- 🐛 **統合試験が見つけた落とし穴**: 既に管理されている `Order` を `saveAndFlush` すると MERGE が伝わり、新しい `OrderRefund` は**コピー**が保存され手元のオブジェクトの id は null のまま → `refund:<null>` で仕訳しようとして例外 → 提供者は既にお金を返したのに返金トランザクションが丸ごと巻き戻るところだった。`OrderLedger` が注文の返金一覧から同じ参照 · 金額の保存済みの行を探して使う（試験が「元のオブジェクトの id は null」も一緒に確かめる）。
- **試験**: `LedgerRulesTest` 7（§4-3 の 95 → 30 返金 → 配送完了 65 = 商品 66.67 · 送料 5 · 割引 6.67 · 返品 4950 · 丸め 7.78 · 0 円注文） · 呼ぶ所四つ（PayPal 決済 · 銀行振込は一度 · 返金二つ · 配送完了 / 購入確定） · `OrderLedgerIntegrationTest` 4（コンテナ — 注文一つの全生涯の残高 65 / 0 / 66.67 / 5 / 6.67 · 同じキー二度で一度 · トランザクション外の呼び出しの失敗 · 元帳以前の注文を飛ばす · 不一致のコミット · UPDATE · DELETE を DB が拒否） · ガード `LedgerGuardTest` 4。
- **変異（すべて失敗で捕まった）**: 呼ぶ所五つを一つずつ消す · 返品の借方勘定を入れ替える · 返金 id の探索を切る · V31 の貸借検査を切る（`IF false`） · ガード側 — パッケージ外での表名 · パッケージ内の UPDATE · `MANDATORY` → `REQUIRED` · V32 でトリガーを消す。
- P0-1（元帳がないことを示す試験）は別に残さなかった — 統合試験の残高の問い（前受金 · 注文の PG 未収金）がその答え。
- 残り: 本番反映（次のデプロイ — 新しいトピックなし） → P1-1 の埋め戻し → P2 の照合。

### 9-2. P1-1 埋め戻し — コード完了（2026-12-19、本番の実行はデプロイ後）

- **`OrderLedger.backfill(注文)`** — 決済仕訳のない注文一つを最初から: 決済（元の時刻 `paid_created_at`、空なら注文の作成時刻）→ 返金行ごと（配送完了の前なら前受金 · 後なら売上戻り）→ **V9 以前の返金**（累計返金額 − 返金行の合計 > 0 なら差額一件 `refund:legacy:<注文>` — V9 は古い全額返金の注文に `refunded_amount = total` だけを入れ、返金行は作らなかった）→ 売上認識（配送完了の時刻 `delivered_created_at` → なければ `completed_at`）。取引の種類はすべて `BACKFILL`、冪等キーはリアルタイムと同じ形（`pay:` · `refund:` · `deliver:`）— 後でリアルタイムの仕訳と重ならない。
- 🐛 **設計中に見つけた罠**: `LedgerRules.recognize` は**今の**累計返金額を引く — リアルタイムではその瞬間の値で正しいが、配送後の返品まで済んだ古い注文にそのまま使うと、返品が認識で一度 · 売上戻りで一度、二度引かれる。埋め戻しは**配送完了までの返金額**を渡す（`recognize(order, refundedBefore, …)`）。
- **決済済みの注文** = `paid_created_at` あり · 決済後の状態（PAID ~ COMPLETED）· 返金額 > 0 のどれか（決済時刻が空の古い注文も拾う）。決済プロバイダが空の注文は飛ばし、照合に「元帳なし」として残す。
- **`LedgerBackfillJob`**（スイッチ `LEDGER_BACKFILL_ENABLED=true` のときだけ — 既定オフ）— 候補を id 順に 200 件ずつ、**注文ごとに一つのトランザクション**で注文行を `FOR UPDATE` でロックして埋める。一件が失敗してもその注文だけ戻して次へ。10 分ごとに見直すが、埋め終われば質疑一回。
- **すれ違い防止**: リアルタイムの返金 · 配送完了（`refunded` · `delivered`）も「決済仕訳があるか」を見る**前に**同じ注文行をロックする — ロックしないと「埋め戻しはその返金を見ていないのに、リアルタイムは埋め戻し前なので飛ばした」で一件が漏れる。そのトランザクションはどのみちその行を更新するので、ロックを少し前倒しするだけ。
- **`LedgerReconciliation`**（P2 の毎日の照合も同じ質疑を使う）— 決済済みの注文ごとに入金先（`1100-*` · `1110`）の残高 = `total − refunded_amount`、前受金（`2100`）= 配送完了なら 0 · そうでなければ同じ値、お金が動いた注文なのに元帳がなければ「元帳なし」。**P1-1 の終了条件 = この質疑が 0 行**（プロバイダのない注文を除く）。
- **テスト**: `LedgerRulesTest` +2（認識は配送前の返金だけ · 古い返金）· `LedgerBackfillIntegrationTest` 4（コンテナ — 古い注文六つ: 決済のみ · 配送前 30 → 配送 → 返品 20 · V9 以前の全額返金 · 未決済 · プロバイダなし · 返金行二つで全額 → 埋め戻し前の照合で五つ → 埋めた後はプロバイダなしの一つだけ、純商品売上 60（返品は一度だけ）· 元の時刻 · すべて BACKFILL · 二度目も同じ / 埋めた後のリアルタイム返金が続く / 埋めた注文に再度呼ぶと ALREADY / 別のトランザクションが行を持つとリアルタイムの `delivered` · `refunded` が待つ）。README バックエンド +2。
- **変異（10 — すべて失敗で捕まった）**: 認識に今の累計 · 古い返金を外す · ALREADY の確認を外す · 返金をすべて配送前に · 元の時刻を無視 · 種類をそのまま · 照合の「元帳なし」判定を外す · 候補から返金額の条件を外す · `delivered` のロックを外す · `refunded` のロックを外す。
- **本番の手順（デプロイ後 — ユーザー）**: ① デプロイ（V31 · このコミットを含む）② 照合の質疑で今のずれを数える（`LedgerReconciliation.MISMATCHES` を `psql` で — 予想: 元帳以前の決済済み注文すべて）③ k8s/10 に `LEDGER_BACKFILL_ENABLED: "true"` を足して `ops/28 local --config-only --restart order-service` ④ 1 分後のログ `원장 채우기 — {FILLED=…}` ⑤ ② をもう一度 — 0 行（プロバイダのない注文は別に見る）⑥ 行を消して同じ `--config-only`（付けたままでも 10 分ごとに質疑一回だが、残す理由がない）。
- 時刻の前提: 注文表の `LocalDateTime` は UTC として書く（コンテナ JVM のタイムゾーン — イメージ · マニフェストに TZ なし）。

### 9-3. P2 毎日の照合 · 均衡点検 — コード完了（2026-12-19、本番反映前）

- **`LedgerReconcileJob`** — 起動 5 分後に一度、その後 24 時間ごと（`ledger.reconcile.check-ms`）に二つの質疑を回し、ゲージ四つを出す。直さない — 数える。ずれた注文は先頭 20 件の id · 金額だけをログ（`원장 대사`）。
  - `order_ledger_reconcile_mismatch` — 元帳はあるのに注文表と違う注文（§9-2 の照合質疑）
  - `order_ledger_reconcile_missing` — お金が動いたのに元帳がない注文
  - `order_ledger_unbalanced` — 借方 ≠ 貸方の取引 + 行のない取引 +（借方合計 ≠ 貸方合計なら 1）
  - `order_ledger_reconcile_last_success_seconds` — 最終成功。**起動時は起動時刻** — 最初から失敗し続けても 26 時間後に鳴るように
  - 初回前の三つの数は **NaN**（0 だと「知らない」が「合っている」に見える）。失敗した回は何の値も変えない（半分だけ回った値を残さない）。
- **警報四つ**（グループ `ledger`、promtool `ledger-rules.test.yml`）: `LedgerUnbalanced` · `LedgerReconcileMismatch` は critical（お金の記録が誤り — docs/124 §4、夜間例外ではない）、`LedgerEntriesMissing` · `LedgerReconcileStale`（26 時間）は warning。ゲージが一日中残るので `for` なしで max。
  - ⚠️ **デプロイ直後に `LedgerEntriesMissing` が鳴る** — 元帳以前の決済済み注文すべて。これが「§9-2 の埋め戻しをせよ」の合図（埋めれば次の照合で消える — 待ちたくなければ埋めた後に order を再起動すると 5 分後に照合）。
- **管理者照会 API**（読み取りのみ、`User-Role` 管理者 — 注文の管理者一覧と同じ判定）: `GET /api/order/admin/ledger/accounts`（勘定ごとの残高 — 勘定の正常側が正）· `/orders/{orderId}`（その注文の取引 · 行、時刻順）· `/reconcile`（今の照合 · 均衡 — 注文 id は文字列（TSID））。画面はない（必要なら次に）。
- 発見: V31 の均衡トリガーは**取引行にも**掛かっていて、行のない取引もコミット時に拒否される — 行のない取引 · 片側の行はトリガーを切って（`session_replication_role = replica` · 復元ツール）入れたときだけ生じる。均衡点検はその場合を捕まえる。
- **テスト**: `LedgerReconcileIntegrationTest` 3（コンテナ — 埋めた直後 0 → 注文表だけを変えた返金 · 配送完了なのに認識なし · 埋めた後に生じた元帳なしの注文をそれぞれ見つけ金額が合う / トリガーを切って入れた行のない取引 · 片側の行 → 問題 3 · ゲージ · 管理者 API が同じ数 · 管理者でなければ 403 / 勘定残高の符号 · 注文の仕訳の順序）· `LedgerReconcileJobTest` 3（初回前 NaN · 一回 · 失敗は何も変えない）· promtool 1（NaN · 0 は静か · 一つでもあれば · 26 時間停止 · 毎日上がれば静か）。README バックエンド +3（コンテナ · promtool は数の外）。
- **変異**: Java 8（片側の行を見ない · 空の取引を見ない · 合計を無視 · 前受金の判定を外す · ゲージを変えない · 管理者検査を外す · 残高の符号を借方固定 · 金額比較を外す）· 警報式 4（`>= 0` · `> 5` · しきい値 52 時間 · `unless`）— すべてテストが捕まえた。
- 本番の手順: 次のデプロイ（V31 · P1-1 · P2 を一緒に）→ `LedgerEntriesMissing` を確認 → §9-2 の埋め戻し → 次の照合で四つとも 0。残り: P3 PG 精算照合（§7）。

## 10. 参考

- Alex Xu · Sahn Lam『System Design Interview Vol.2』11 章（決済システム — 元帳 · 照合 · 冪等） · 12 章（電子ウォレット — イベントソーシング · 積むだけの記録）。
- Martin Kleppmann『Designing Data-Intensive Applications』11 章（イベントログ · 不変の記録） · 12 章（エンドツーエンドの正しさ — 冪等キー）。
- Martin Fowler, *Analysis Patterns* 6 章（Account · Transaction · Posting Rule） — §6 の `LedgerRules` が Posting Rule。
- 会計基準: 収益認識は「顧客に支配が移った時」（IFRS 15 · 企業会計基準第 29 号） — §8 ③ の根拠。この元帳は管理元帳なので基準書をすべては追わない（§2）。
