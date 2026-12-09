# 108. 配送トラフィック試験 — 計画

> 🗓️ 2026-12-03 作成 — 計画のみ(実装なし)。今の負荷ツールは決済の前で止まる: `ops/k6/order.js` は銀行振込を開始してから**キャンセル**し
> (顧客あたり入金待ち 3 件 · 在庫が約 49 時間確保される)、配送は一度も作られない — `ops/k6` · `ops/53` · `e2e-tests` のどこにも配送の負荷がない。
> 関連: [25 配送設計](25-delivery-service-design.md) · [83 負荷測定](83-load-test.md) · [91 SLO · 容量](91-slo-and-capacity.md) ·
> [106 毎日のトラフィック試験](106-daily-prod-traffic-test.md) · [109 実決済トラフィック試験](109-real-payment-traffic-test.md) · [56 サガ遅延](56-saga-latency.md)

## 0. 要約

| | 決めたこと(案) |
|---|---|
| なぜ | 決済の後の道 — 決済完了 → 配送作成 → 送り状 · 宅配照会 → 状態イベント → 注文状態 · 通知 → 自動購入確定 — は**負荷を一度も受けたことがない**。セールのように決済が集中したとき、どこで詰まるか(配送作成 Feign · ポーラー · アウトボックス · コンシューマ)が分からない |
| 何を | 注文 → 銀行振込の開始 → **管理者の入金確認**(外部呼び出しなしで PAID になる唯一の道) → 配送作成待ち → 管理者の送り状登録(`SIM-` 番号 — シミュレーション宅配) → 配送完了までの状態伝播 |
| どこで | **実習環境のみ**。本番は注文 · 在庫 · 配送 · 通知メールが残る — `ops/53` の `PROD_READONLY` ガードがそのまま止める |
| どれだけ | 段階別(§2): スモーク 1 件 → 定常 毎秒 1 · 30 分 → 集中 毎秒 10 · 3 分 → 溜まった配送 1 万件のポーリング |
| 何を測るか | 入金確認 → 配送作成の遅延 · 宅配段階 → 注文状態反映の遅延 · アウトボックス最古行の年齢 · コンシューマ遅延 · DLT · ポーラーのスループット |
| 止める | DLT 1 件以上 · アウトボックス最古行 > 300 秒 · 注文 5xx > 1% · DB コネクション待ち > 0 が 1 分 |
| 後始末 | 試験注文は専用アカウント(`demo%07d@demo.invalid`) · 入金者名 `부하시험` で印を付ける — 後始末ツールは実装項目(§6) |

## 1. 道と測る場所

```
k6 ─ POST /order/create (cash, Idempotency-Key)
   ─ POST /order/payment/bank-transfer/start          → UNPAID
   ─ POST (管理者) …/bank-transfer/deposit-confirmed    → PAID ── 注文アウトボックス → pay → トピック payment
                                                                      │
        delivery-service PaymentCompletedListener(バッチ) ◀────────────┘ ① 配送作成(order へ Feign: 住所 · 品目)
   ─ GET  (管理者) /api/deliveries/order/{orderId}  … できるまでポーリング            ← ① 遅延
   ─ POST (管理者) /api/deliveries/order/{orderId}/tracking  {SIM-…}            → DISPATCHED · ポーリング開始
        TrackingPoller(FOR UPDATE SKIP LOCKED · 束 20 · 60 秒) → SimulatedCarrierAdapter 段階
        → delivery.outbox_event → トピック delivery-status → order DeliveryStatusKafkaListener ② 注文状態
   ─ GET  /order/{orderId} … DELIVERED までポーリング                                  ← ② 遅延
        (ORDER_AUTO_CONFIRM_DAYS=0 なら次の毎時の周期で COMPLETED — ③)
```

| 測るもの | どこで | 基準(案) |
|---|---|---|
| ① 入金確認 → 配送作成 | k6 ユーザー指標 `delivery_created_ms` | p95 < 10 秒(アウトボックスのリレー 10 秒周期 + コンシューマ) |
| ② 宅配段階 → 注文状態 | k6 `status_propagated_ms`(シミュレーション段階の時刻基準) | p95 < ポーリング周期 + 20 秒 |
| アウトボックス | `outbox_pending_oldest_age_seconds{table=orders.payment_outbox_event · pay.order_outbox_event · delivery.outbox_event}` | < 60 秒(アラート `OutboxPublishLagging` は 300 秒) |
| コンシューマ遅延 | `kafka_consumer_fetch_manager_records_lag_max{group=delivery-payment · order-delivery-status}` | 段階終了 1 分以内に 0 |
| DLT | `kafka_dlt_records_total` | 0 |
| ポーラー | 1 周期に照会した送り状数 · `nextPollAt` を過ぎた送り状数(SQL) | 溜まった配送 ÷ (束 20 × Pod 数) 周期で一巡 |
| 注文書き込み | `order_create` p95 · 5xx · Hikari 待ち | 既存 SLO(order-create 99% ≤ 1 秒) |

## 2. 段階

| 段階 | 形 | 見るもの |
|---|---|---|
| A スモーク | 1 件を最初から最後まで(シミュレーション段階 60 秒) | 道がつながるか · 通知メール(実習のメールはログ送信器) |
| B 定常 | 毎秒 1 · 30 分(1,800 件) | ① ② の p95 · アウトボックス · 遅延が平らか |
| C 集中 | 毎秒 10 · 3 分(1,800 件) — セールの集中 | 決済応答 · 配送作成 Feign(order へ)が詰まるか · `delivery-payment` のバッチサイズ · DLT |
| D 溜まったポーリング | 配送 1 万件が同時に DISPATCHED | ポーラー一巡の時間 — 今の設定(束 20 · 60 秒 · リース 10 分)だと Pod 1 つで毎分 20 件なので 1 万件の一巡に約 8 時間: **最初に現れる限界と見る** |
| E 揺さぶり(任意) | B の最中に Kafka 停止 1 分 · delivery Pod 再起動 · order Pod 再起動 | アウトボックスがまた流れるか · 重複した状態イベント · 処理台帳(order V30) — game-day と同じ方式 |

## 3. 安全装置

- 開始前: 実習クラスタか(本番ノード · アドレスなら拒否 — `ops/53` の判定そのまま) · `DELIVERY_SIMULATED_ENABLED=true` · シミュレーション段階が短いか(既定の 6 時間では試験が終わらない — 60 秒を推奨) · 管理者トークンがあるか · 試験商品の在庫が段階の合計より多いか · DLT が 0 から始まるか。
- 実行中の停止: §0 の四つ — k6 `abortOnFail` + 指標確認(アウトボックスの年齢 · DLT は Prometheus を読む別の監視、`ops/53` のサイレンス · 判定方式)。
- 終了後: `ops/56 list` で DLT 0 · 試験注文の状態分布(PAID に留まったもの = 配送作成の失敗) · 溜まった配送の後始末。

## 4. 実習の準備(ユーザー · 一度だけ)

1. 実習 ConfigMap: `DELIVERY_SIMULATED_ENABLED=true` · `DELIVERY_SIMULATED_STEP_MS=60000` · (D 段階のみ) `DELIVERY_POLL_INTERVAL_MS` はそのまま、終わったら戻す — `ops/28 --config-only --restart delivery-service`。
2. 管理者アカウント 1 つ(実習) — k6 が標準入力でパスワードを受け取る(コマンドライン · 会話は禁止)。
3. 試験商品: 在庫を十分に置いた商品を数個(実習専用 — `ops/44` で)。
4. 試験アカウント: `ops/48-bulk-users.sh`(今の order シナリオと同じアカウント) · 流入制限の引き上げ(`limitsRaisedOrFail`)。

## 5. 決めること

| 何を | 選択肢 | 推奨 |
|---|---|---|
| 送り状登録を誰が | ① k6 が管理者 API ② delivery に試験専用の「自動送り状」スイッチ | ① — コード変更なしで、管理者の経路も一緒に測る |
| D 段階のポーラー | 今の設定でまず限界を測る → その後に束 · Pod 数を変えて再測定 | まずそのまま測る |
| 試験注文の後始末 | 消す(注文 · 配送 · アウトボックス) / 残す(注文テーブルが大きくなる) | 後始末ツールで消す — 実習でも注文テーブルの大きさが測定に影響する |
| 自動購入確定 | `ORDER_AUTO_CONFIRM_DAYS=0` で ③ まで / 外す | B でだけ一度 |

## 6. 実装項目

1. `ops/k6/delivery.js` — 上の道 · ユーザー指標二つ(`delivery_created_ms` · `status_propagated_ms`) · 管理者ログイン一度(`setup`) · しきい値。
2. `ops/53 delivery` — 実習のみ(本番なら `PROD_READONLY` が拒否) · 段階 A 〜 D の形 · 結果 `load-results/delivery-<UTC>/`。
3. 後始末: `ops/53 delivery-purge` — 試験アカウント · `부하시험` 入金者名の注文 · 配送 · アウトボックス行。
4. 試験: `LoadK6ScriptTest`(本番拒否 · 段階の形 · 標準入力のパスワード) · k6 スクリプトの構文。
5. 結果は docs/83 · docs/91 §4-1 の表に配送の行として。

## 7. 初回実行の後に見ること

- D のポーラーの限界が実際の本番で問題か: 本番は一日の注文数が小さいので今は問題ではない。セール · デモアカウント公開(docs/100)の前に数字で決める。
- 配送作成が order を Feign で呼ぶ — order が遅いと配送が詰まって DLT に行く(約 3 分の再試行)。C でその境界を見る。
