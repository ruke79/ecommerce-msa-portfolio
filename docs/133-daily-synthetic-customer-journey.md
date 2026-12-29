# 133. 毎日の合成顧客ジャーニー — 設計

> 🌐 日本語

作成 2026-12-23(ユーザー — 「AI Agent を使って … 毎日 会員登録/退会、商品検索、購入、支払いから、取消(支払い段階、配送段階(不可も含む))、レビュー書きの段階を実行」→「docs/133 設計から」) · 状態 📝 設計 · §9 の七つをすべて推奨案で決定(2026-12-23) · **P0 再現 完了(2026-12-24 — コンテナ試験、§7-1 · §7-2)** · **P1-1 身元 · メール · P1-2 メールボックス · P1-3 商品 · 注文の規則 · P1-4 決済 完了(2026-12-24、§7-3)** · **P1-5 配送 · 検索ログ · ガード B-127 完了(2026-12-25) → P1 完了** · **P2 実行器 コード · 試験 完了(2026-12-25、§7-4 — 実習での実行は P3 で)** · **P3 実習リハーサル 完了(2026-12-29、§7-5)** — 次は P4 本番
先行文書: [docs/106](106-daily-prod-traffic-test.md)(毎日の読み取り負荷 — この文書はその **書き込み版**) · [docs/100](100-demo-accounts.md)(デモアカウント — アカウント表示 · クレーム · ゲートウェイヘッダーの先例) · [docs/118](118-synthetic-traffic-separation.md)(合成リクエストの分離 — ヘッダー `X-Synthetic`) · [docs/127](127-double-entry-ledger-plan.md)(元帳 — 合成注文も仕訳する) · [docs/108](108-delivery-traffic-test.md)(模擬配送業者 `SIMULATED`) · [docs/49](49-payment-providers.md)(返金ルール)

## 0. 一行

本番(www.ysyproject.com)で **毎日、決めた範囲の乱数の数だけ** 合成顧客が 登録 → 検索 → 購入 · 決済 → 取消(決済段階 · 配送段階 · **拒否されるべき取消**) → レビュー → 退会 を行う。本体は **決まったスクリプト**(クラスター内 k6 Job — docs/106 と同じ枠)で、LLM エージェントは失敗の要約 · 画面点検を手伝う **任意の段階** である。本番データに書くので、まず **合成の表示 · 遮断の仕組み**(お金 · メール · 在庫 · 評価 · 集計)を入れ、実習で「塞ぐ前は汚れる → 塞いだ後は 0」を測ってから本番に載せる。

## 1. なぜ

- docs/106 の毎日の試験は **読むだけ**(ホーム · 一覧 · 検索 · 詳細 · オートコンプリート)。客の少ない本番では **登録 · 決済 · 返金 · 配送 · レビュー · 退会の経路が何日も一度も通らない** — デプロイがこの経路を壊しても、次の客が来るまで分からない。
- これらの経路は複数のサービス · Kafka サーガ · アウトボックス · 元帳(docs/127)が絡む。単体 · コンテナ試験が通っても **本番の設定 · 本番のデータの形** でだけ壊れるものがある(docs/62 の事例多数)。
- 特に **拒否されるべき取消**(配送が始まった注文のセルフ返金 · 発送後の配送取消)はルールが緩む退行を捕まえる — 拒否が成功に変われば、それが失敗である。

## 2. 一日の数 — ユーザーが決めた範囲

| 段階 | 一日の範囲 | 引き方 · 制約 |
|---|---|---|
| 登録 | 0 ~ 50 | 一様乱数。合成アカウントの上限(§5-6)を超えればその分減らす |
| 退会 | 0 ~ 10 | 一様乱数。**N 日(既定 7)を過ぎた合成アカウント** から — 作ったばかりのアカウントがすぐ消えるとレビュー · 配送段階に使うアカウントがない。候補数を超えない |
| 商品検索 | 1 ~ 100 | 一様乱数。検索語は docs/106 §1 の固定リスト(オートコンプリート辞書の上位 200)から — **本物の商品を読むだけ** |
| 購入 | 1 ~ 20 | 一様乱数。結末ごとに分ける — §3 の表 |
| レビュー | 0 ~ 20 | 一様乱数。**受け取った注文(DELIVERED · COMPLETED)がある合成アカウント · 合成商品** のみ(レビューは購入確認 — `ReviewService` → order `hasReceived`)。足りなければその分減らし「不足」として残す(失敗ではない) |

- 乱数は **その日のシード**(`YYYYMMDD` + リポジトリ外の秘密の塩)で引き、結果 JSON にシード · 引いた数 · 減らした理由を残す — 同じ日を再実行すれば同じ計画になる(再現)。
- 配送は一日で終わらない(模擬配送業者の 1 段階 = 本番 6 時間 — §5-5)。そのため **今日のレビュー · 配送段階の取消は昨日以前の注文** を使う — ジャーニーは「一日一人」ではなく **日をまたぐ注文の集まり** である。

## 3. シナリオ — 段階と期待結果

購入 1 ~ 20 件を次の結末に分ける(比率は §9 ⑥ — 推奨案)。

| 結末 | 推奨比率 | 流れ(API — 画面が呼ぶものと同じ) | 期待 |
|---|---|---|---|
| A. 最後まで | 40% | カートに入れる → 注文 → 合成決済(§5-2) → `PAID` → 配送作成(`PROCESSING`) → 模擬送り状(§5-5) → `DISPATCHED` → `DELIVERED` → 翌日以降に購入確定 `POST /api/order/{id}/confirm` → `COMPLETED` | 各状態に到達 · 元帳の仕訳(決済 · 売上認識 — docs/127 §4) |
| B. 決済前の取消 | 15% | 注文 → 決済段階でやめる(合成決済の「取消」— 銀行振込なら `payment/bank-transfer/cancel`) | `CANCELED` · 元帳の仕訳 **なし** · 在庫の戻し |
| C. 決済後 · 発送前の返金 | 20% | `PAID` または `PROCESSING` で `POST /api/order/refund` | `REFUNDED` · 返金の仕訳 · 配送の取消 |
| D. 発送前の配送取消 → 返金 | 10% | `PROCESSING` で `POST /api/deliveries/order/{id}/cancel` → 注文が `PAID` に戻る(`OrderDeliveryStatusService` の唯一の後戻り) → 返金 | 配送 `CANCELLED` · 注文 `PAID` → `REFUNDED` |
| E. **発送後の取消 — 拒否** | 15% | `DISPATCHED` で ① 配送取消 ② セルフ返金 | ① **409** `cancelled:false` ② **400**「配送が始まった注文はここでは返金できません」— **両方とも拒否なら合格**。注文状態はそのまま · 仕訳なし。その注文はそのまま配達完了まで進む(A と同じ終わり) |

その他の段階:

| 段階 | 流れ | 期待 |
|---|---|---|
| 登録 | `POST /api/auth/public/register`(合成キー — §5-1) → 確認メールを **合成メールボックス**(§5-3)から読んで確認リンクを開く → ログイン | アカウント有効 · `sign_up_method='synthetic'` · SMTP に出たメール 0 |
| 検索 | 名前 · カテゴリ · フィルター検索、結果の最初の商品の詳細 | 200 · 結果 > 0 — 本物の商品を読む(書かない) |
| レビュー | 受け取った合成商品にレビュー(星 · 本文 — 固定文のリスト) | 200(コード — §7-4) · その商品の集計にだけ反映 |
| 退会 | 最近のログイン → `POST /api/user/withdrawal` | 申請状態 · 猶予後にバッチが匿名化(`…@deleted.invalid` — `WithdrawalService`) |

- **判定は段階ごとに応答コード + その後の状態**(注文状態を読み直す · 元帳の取引数 — docs/127 の管理者照会)で行う。「200 が来た」だけで合格としない。
- ⚠️ 結末 B · C · E の流れは P2 でコードに合わせて直した — 表は設計時のもの、実際の実行器は [§7-4](#7-4-p2-の結果--実行器2026-12-25)。
- サーガ · アウトボックスは非同期なので、状態の確認は **待ち(最大 60 秒 · 2 秒間隔)** で — 60 秒を超えれば「遅い」として残し(失敗とは別に数える)、5 分を超えれば失敗。

## 4. なぜスクリプトが本体でエージェントは補助か

| | LLM エージェントがブラウザを直接操作 | 決まったスクリプト + 一日の数を乱数 |
|---|---|---|
| 再現 | 同じ指示でも道が変わる — 昨日と比べられない | 同じシードなら同じ計画 · 同じ判定 |
| 判定 | 「できたようだ」 | 段階ごとのコード · 状態 · 元帳 |
| 費用 · 時間 | 登録 50 · 購入 20 なら画面が数百 — 毎日トークン費用 | 数分 · 追加費用なし |
| 本番の安全 | 見当違いのボタン(本物の商品 · 本物の決済)を押しうる | 呼ぶ API が決まっている · ガードで縛る |
| 得意なこと | 画面崩れ · 文言 · 失敗原因の要約 | 退行のシグナル |

そこで **本体 = スクリプト**、エージェント = §7 P5 の任意段階: ① 失敗があった日に、結果 JSON · その時刻のログ(Loki) · トレース id を読んで原因候補を要約し Discord へ(判定は人 — docs/03 §2.0 の順序) ② 週 1 回、ブラウザでジャーニーを一つ歩いて画面を撮り、崩れを見る。エージェントには秘密 · 個人情報を渡さない(合成アカウントのみ · ログはすでにマスキング)。

## 5. 遮断の仕組み — 本番に書く前に必要なもの

### 5-1. 合成アカウントは外から作れてはならない — 合成キー

⚠️ 最も重要な点: 合成アカウントが受ける特権(合成決済 · メールボックス · 模擬配送業者)は **ユーザーが決められる値(メールのドメイン · ヘッダー)から出てはならない**。`x@synthetic.invalid` で誰でも登録して合成決済で品物を受け取れれば、そのまま無料の注文である。

- 実行器は秘密の **合成キー** をヘッダー `X-Synthetic-Key` に載せる(値は `k8s/20-secret` — SOPS。スクリプトは長さ · 接頭辞だけ出力)。
- user-service の登録: キーが合うときだけ `sign_up_method='synthetic'`(docs/100 の `demo` と同じ列 — **スキーマ変更なし**) · メールは `synthetic<N>@synthetic.invalid`。キーなしの `.invalid` ドメインの登録は **400**(今は塞いでいない — §6 の最初の再現対象)。
- トークン: `JwtUtils` が `user.isSynthetic()` ならクレーム `synthetic=true`(デモの `demo` クレームと同じ道)。ゲートウェイ `JwtAuthorization` が検証済みクレームからだけ `User-Synthetic: true` を付け、**外から来た `User-Synthetic` は消す**(今 `User-Id` · `User-Role` · `User-Demo` を消す行に加える)。
- スイッチ `SYNTHETIC_JOURNEY_ENABLED`(既定 `false`) — オフならキーも拒否、合成決済 · メールボックス · 模擬送り状もすべてオフ。スイッチ一つで全部止まる。
- 指標: `X-Synthetic: daily-journey` を `SyntheticTraffic.ALLOWED` に加える — SLI · ゲートウェイ SLO から外れる(docs/118 §2-2 · docs/91 §7-4)。

### 5-2. お金 — 本物のお金が動かない決済

本番で有効な決済は銀行振込(`BANK_TRANSFER_ENABLED`) · PayPal(`PAYPAL_ENV: sandbox`)。三つから選ぶ(§9 ①):

| 案 | 決済 · 取消 · 返金 | 問題 |
|---|---|---|
| **(推奨) 合成決済プロバイダー `SYNTHETIC`** | 合成アカウントだけが選べるプロバイダー。決済確認は常に成功 · 返金も成功(外部呼び出しなし)。セルフ返金のルール(`SELF_SERVICE_REFUNDABLE` = PAID · PROCESSING)を **本物のカード決済の客と同じ道** で通る | 本番コードに決済プロバイダーが一つ増える —「合成でない客が選べば 403」·「合成の客は合成商品だけ」をガードで縛る必要がある |
| 銀行振込 | 注文 → `UNPAID` · 決済前の取消は客の API でできる。入金確認は管理者 API(`/admin/deposit-confirmed`) | 実行器に **管理者権限** が要る。そして銀行振込のセルフ返金は常に拒否(`OrderDataService` — 口座への送金は人が)— 結末 C · D を通れない |
| PayPal sandbox | ブラウザで sandbox 購入者が承認 | 外部(paypal.com)の画面に依存する · 遅く壊れやすい · 後で live に変えたらすぐ外す必要がある |

元帳(docs/127): 合成注文も **同じように仕訳する** — むしろ毎日、元帳の均衡 · 冪等を本番で確かめることになる。勘定名のプロバイダー欄が `SYNTHETIC` なので(`pg_receivable:SYNTHETIC`)、売上 · 精算の報告ではその欄だけ除けばよい。元帳は消さない(積むだけ — B-125) — 合成注文の仕訳も残る。

### 5-3. メール · SMS — 外に出さない、確認リンクはメールボックスから

- 今の確認メールは user のアウトボックス → notification → SMTP(Gmail)。`.invalid` ドメインを除外しない(デモアカウントは登録を通らないのでメールがないだけ)— 合成登録が 50 なら Gmail が 50 通を送ろうとして返送される(送信上限 · 評判)。
- notification `MailSender` の手前で **宛先が `.invalid` ドメインなら SMTP に送らない**(合成 · デモ · 退会匿名化のアドレスすべて — もともと受け取れないアドレス)。合成ドメインなら代わりに **合成メールボックス** に入れる: Redis のリスト一つ(宛先ごと · 最新 20 通 · TTL 1 時間 · 件名 + 本文のリンクだけ)、読み取りはゲートウェイの公開ルート一つ + 秘密のキー(`X-Synthetic-Key` — 違えば 404)。実行器は認証前でトークンがなくサービス証明書もないので `InternalCallGuard` では届かない(P1-2 で変更、§7-3)。
- メールボックスには確認トークンが入る — 合成アカウントのトークンだけで、1 時間後に消える。ログ · 指標には残さない。
- SMS: 合成アカウントは電話番号 · 2FA を使わない。それでも notification の SMS の手前にも同じフィルター(合成アカウントなら送らない — Solapi は件ごとの費用)。
- プッシュ · クーポン発行 · イベント通知: 合成アカウントはセグメント(`/user/segments`)から外す — キャンペーンのクーポンが合成アカウントに行かないように。

### 5-4. 在庫 · 商品 — 合成商品

- 本物の商品を買うと、客が見る在庫 · 品切れ(docs/53)が変わり、レビューが本物の評価を変える。そこで **合成商品**(既定 3 個 · SKU 数個)を置く。
- 合成商品は一覧 · 検索(PostgreSQL · ES) · オートコンプリート · ホーム · おすすめ · サイトマップ · エッジキャッシュの一覧に **出ず**、id で詳細だけ開ける。表示は catalog の商品の列一つ(例: `synthetic boolean default false` — マイグレーション一つ、拡張だけなので戻しても安全)または隠しカテゴリ(§9 ③)。
- ルール(order): **合成の客は合成商品だけ · 合成商品は合成の客だけ** が注文できる — 本物の客が id を知って合成商品を注文する道も塞ぐ。ガードで縛る(§8)。
- 在庫は毎日の実行前に補充する(合成商品のみ) — 実装は catalog のスケジューラ `SyntheticRestockJob`(20:45 UTC)。実行器は内部呼び出しの証明書を持たず、内部エンドポイントを呼べない(§7-3 P1-3)。

### 5-5. 配送 — 模擬配送業者を合成注文だけに

- 配送状態は `delivery-status` トピック → `OrderDeliveryStatusService` が注文に反映する(`PROCESSING` → `DISPATCHED` → `DELIVERED`)。送り状の登録は管理者 API で、追跡は 17TRACK。
- delivery-service にはすでに **模擬配送業者** `SimulatedCarrierAdapter`(`SIMULATED` — 送り状の接頭辞で 正常 · 配達失敗 · 紛失 · 国際 を選ぶ、1 段階 6 時間)がある。本番は `DELIVERY_SIMULATED_ENABLED: "false"`。
- 変えること: 模擬配送業者を **合成注文だけに** 有効にする — 合成注文の配送が作られたら delivery-service が自分で `SIM-…` の送り状を付ける(実行器に管理者権限を渡さない)。本物の注文には `SIMULATED` を選べない(管理画面の一覧にも出ない)。
- 結末 A の注文が `DELIVERED` に届くまで約 1 日(6 時間 × 4 段階)— §2 の「日をまたぐ注文」はそのため。ときどき(§9 ⑥) `SIMFAIL-`(配達失敗のあと完了)も混ぜてその経路も通る。
- 17TRACK の一日の上限を使わない(模擬送り状は 17TRACK に登録しない)。

### 5-6. 溜まるもの · 消すもの

| 何 | 一日 | 整理 |
|---|---|---|
| 合成アカウント | +0 ~ 50、−0 ~ 10(退会) | 上限(既定 300) — 超えればその日の登録数を減らす。退会の猶予が終わったアカウントはバッチが匿名化(今のまま) |
| 注文 · 配送 · レビュー | 1 ~ 20 · 0 ~ 20 | 消さない(元帳は積むだけ — 注文を消すと元帳と食い違う)。1 年で約 7,300 行 — 小さい |
| メールボックス | — | TTL 1 時間 |
| 指標 | 段階 × 結果 | 名前は固定 · 値は少数(成功 · 失敗 · 遅い · 不足) |

### 5-7. 集計から外す

合成は「客」ではない — 売上 · 注文数 · 登録数 · 人気商品 · レビュー集計 · 管理者ダッシュボード · saga-projection の客の指標から外す。**どこが注文 · ユーザーを集めて読んでいるかの一覧が先** である(P0 — §7)。外す基準は、アカウントの表示(`sign_up_method='synthetic'`) · プロバイダー(`SYNTHETIC`) · 商品の表示の三つのうち、その場所で見えるもの。

## 6. 実行形態 · 安全装置

- **どこで**: クラスター内 k6 Job(`ops/tools/k6-job.sh` — docs/106 §4 と同じ) → ゲートウェイの ClusterIP。シナリオ `ops/k6/journey.js`、ラッパー `ops/80-daily-journey.sh`(plan · run · report · timer-on · timer-off)。計画(その日の数 · 結末)はラッパーがシードで作って k6 に渡す。
- **いつ**: 毎日 1 回、客が少なく他の窓(バックアップ 02:45 ~ 05:15 UTC · オートコンプリートのビルド 02 ~ 06 UTC · docs/106 の 20:00 UTC 読み取り負荷)と重ならない時刻 — 推奨 21:00 UTC(日 · 韓 06:00)。負荷が目的ではないので **ゆっくり**: 段階の間 0.5 ~ 2 秒、登録は 1 秒に 1 件未満(登録経路の流入制限 `replenishRate 1` — ゲートウェイ)。
- **開始前のスキップ**(docs/106 §3 と同じ五つ) — デプロイ中 · firing のアラート · 客が多い · 直近 2 回が停止 · バックアップの窓。加えて、スイッチがオフ · 合成商品の在庫補充の失敗。
- **途中停止**: 連続失敗 5 · 5xx 3 · 元帳の均衡エラー(管理者照会が 0 でなければ) — その場で止め、結果は「停止」。
- **ミュートなし**: この試験は負荷が小さく遅延アラートに触れない。決済 · DLT · 元帳のアラートは本物の事故と同じように鳴るべきである。
- **結果**: ノードの `~/loadtest/journey/<日付>.json`(シード · 計画 · 段階ごとの結果 · トレース id) + textfile 指標 `synthetic_journey_step_total{step,outcome}` · `synthetic_journey_last_success_timestamp` → アラート `SyntheticJourneyFailed`(期待どおりでない段階が一つでも — **拒否を期待した段階が成功しても**) · `SyntheticJourneyMissing`(26 時間成功なし)。promtool の試験も一緒に。

## 7. 段階

| 段階 | 何 | 終わりの基準 |
|---|---|---|
| **P0 再現(実習)** | 今のコードのまま実習クラスターでジャーニーを流し、汚れを先に見せる — `.invalid` の登録がキーなしで通る · SMTP で返送メール · 本物の商品の在庫が減る · 評価が変わる · 売上集計に混ざる。注文 · ユーザーを集めて読む場所の一覧(§5-7) | 汚れの項目ごとに数値(何通 · 何個 · 何点) |
| **P1 表示 · 遮断** | §5-1 キー · クレーム · ゲートウェイヘッダー · スイッチ、§5-3 メールのフィルター · メールボックス、§5-4 合成商品 · 注文ルール、§5-2 合成決済、§5-5 模擬送り状の自動付与、§5-7 集計からの除外、ガード(§8) | 戻すと失敗する試験 · 変異確認 |
| **P2 実行器** | `ops/80` · `ops/k6/journey.js` · 計画生成器(シード) · 結果 JSON · 指標 · アラート二つ · 試験(`DailyJourneyScriptTest`) | 実習で一周 — コード · 試験 ✅ 2026-12-25(§7-4)、実習での実行は P3 の最初の実行で |
| **P3 実習リハーサル** | P0 と同じ実行で汚れ 0 を確認 · 3 日連続(日をまたぐ注文 — レビュー · 結末 E まで) | 汚れ 0 · 期待結果 100% — ✅ 2026-12-29(§7-5) |
| **P4 本番** | 小さな数(登録 1 · 購入 1 · レビュー 0)で手動実行 → 3 日後に範囲全体 → タイマー | 1 週間アラートなし |
| **P5 エージェント(任意)** | 失敗した日の要約(§4 ①) · 週 1 回の画面点検(§4 ②) | ユーザーの判断 |

### 7-1. P0 の結果 — コンテナ試験で再現(2026-12-24)

実習クラスターの代わりに **コンテナ試験** で行った(ユーザーの決定 — クラウドセッションからは実習の kubeconfig を読めなかった)。試験は **今の(塞がれていない)挙動** を期待値として書く — P1 で塞いだら期待値を反転し、そのまま「戻すと失敗する試験」として使う。変異確認: `EmailAddresses.isValid` が `.invalid` を拒否するように変えると、コンパイル 0 · ⑤ 失敗 → 元に復旧。

| # | 汚れ | 数値 | 試験 |
|---|---|---|---|
| ① | キーなしで `…@synthetic.invalid` が登録の検証を通る | `@Email` だけ — 違反 0 | user `SyntheticSignupPollutionTest` |
| ② | `.invalid` の登録でも確認メールのアウトボックス行を書く | 登録 1 → メール行 1 | 同じ試験 |
| ③ | 合成アカウントが普通の客と同じ | `sign_up_method='email'` · ROLE_USER | 同じ試験 |
| ④ | `.invalid` を「送れるアドレス」と判定 | `synthetic.invalid` · 退会匿名化の `deleted.invalid` どちらも真 | notification `SyntheticMailPollutionTest` |
| ⑤ | 一日の上限 50 人の確認メールがすべて送信器(本番は SMTP)へ | 50 / 50 通 · すべて SENT — 返送 50 | 同じ試験 |
| ⑥ | 合成注文が本物の売上勘定に | 純売上 4100: 100 → **200** · PG 未収金 `1100-PORTONE` 190(95 × 2) | order `SyntheticOrderPollutionIntegrationTest`(コンテナ) |
| ⑦ | 購入集計(ランク · PURCHASED セグメントの入力)が合成客を購入者として数える | 顧客 2 / 2 | 同じ試験 |
| ⑧ | 注文表に合成 · 試験 · デモの列がない | 0 列 | 同じ試験 |
| ⑨ | 合成レビューが本物の商品の評価を — **`sign_up_method='synthetic'` の印があっても** | 本物四つの 5.0 → 1 点四つで **3.0** · 分布 1 点 4 · 5 点 4 | user `SyntheticReviewPollutionTest`(コンテナ) |
| ⑩ | 合成注文が本物の商品の最後の在庫を確保する | 在庫 2 → 合成が 2 確保 → 本物の客の 1 個の注文が品切れ | catalog `SyntheticStockPollutionTest` |
| ⑪ | catalog は誰が買ったか知らない | 予約要求(HTTP DTO · gRPC `ReserveRequest`) · 減算イベント `ProductUpdateRequest` に客のフィールド 0 · `Product` に合成 · 非表示の列 0 | 同じ試験 |

**読み取ったこと — 印だけでは塞がらない(⑨)**: 評価のクエリは書き手を見ない。アカウントに印を付けても集計ごとに結合 · 条件を足す必要があり、一つでも漏れれば漏れる。だから §5-4 の「合成客は合成商品だけ」が本当の遮断である — レビュー · 在庫 · 販売数 · 評価がすべて合成商品にだけ積もる。集計からの除外(§5-7)は商品 id で除けないもの(登録数 · セグメント · 売上)だけに。

### 7-2. 集めて読む場所の一覧(§5-7 — 2026-12-24 コード全数)

| サービス | 場所 | 計算 | 除く値 | P1 で |
|---|---|---|---|---|
| user | `SegmentService`(:59 · 67 · 70 · 74) · `/user/segments` | NEW · EXISTING · PURCHASED · ランクの顧客群 | `sign_up_method` | 合成アカウントはセグメントから外す(§5-3) |
| user | `CustomerTierScheduler` → `CustomerTierService` · `UserRepository.updateTier` · `demoteStale` | ランク · 累計注文数 | `sign_up_method` | 合成はランク計算の外 |
| user | `ReviewRepository.countByRating` · `averageRatingByProduct` → `ReviewService.publishRating` · `ReviewRatingReconciler` | 評価の分布 · 平均 → catalog | 商品 id(合成商品) | 合成商品だけなので本物の商品はそのまま |
| user | `ReviewLikeRepository`(:45) | レビューのいいね数 | `user_id` → `sign_up_method` | ジャーニーにいいねはない — しない |
| order | `aggregatePurchases` · `/internal/purchase-stats` | 顧客ごとの購入集計(ランクの入力) | `payment_provider` | `SYNTHETIC` を外す |
| order | `UnconfirmedPaymentWatch`(:46) | 未確認決済のゲージ(警報) | `payment_provider` | `SYNTHETIC` はすぐ確定なので積もらないことを試験で |
| order | `LedgerReconciliation` · `/admin/ledger/accounts` · `LedgerReconcileJob` | 勘定残高 · 照合ゲージ | PG 未収金だけプロバイダー別(`1100-SYNTHETIC`) — 売上 4100 · 4200 はプロバイダーの区別なし | 売上報告は注文との結合で `SYNTHETIC` を外す · 照合は合成も閉じなければならない |
| catalog | `RatingBatchService` · `/api/product/rating` | `product.rating` の反映 | 商品 id | 元(user)が合成商品だけ |
| catalog | `ProductService.updateSoldValue`(product-update) | SKU の販売数 `sold` | 商品 id だけ | 合成商品だけ |
| catalog | `SearchDocuments` · `SearchService` · `EsProductQuery` | ES の `sold` · `rating` · 評価フィルタ | 商品 id | 合成商品は索引しない(§5-4) |
| catalog | `SearchLogIngest` → `SearchLogStore.totals` · `top` · `popular` → オートコンプリート | 検索数 · 上位検索語 · オートコンプリート候補 | **なし** — 出所の列なし · `X-Synthetic` を読まない | 合成ジャーニーの検索はビーコンを送らない、または `X-Synthetic` があれば書かない(P1 に追加) → ✅ P1-5: 許可リストの値の `X-Synthetic` なら書かない |
| coupon | `UserMessageListener`(user-created) | 登録クーポンの発行 | イベントにない | 合成アカウントは user-created に印 · クーポン発行を飛ばす(P1 に追加) |
| coupon | `CouponService.claimEventCoupon` | 企画クーポンの顧客群 | user のセグメント | セグメントから外れれば一緒に外れる |
| frontend | `browse.jsx` `sortProducts` | 人気 · 評価 · 販売数の順 | 商品 id | 合成商品は一覧にない |

確認したがないもの: 管理者の統計ダッシュボード · 注文数 · 売上 · 登録数の Prometheus 業務カウンター · おすすめ · saga-projection の複数注文の集計(注文一つ単位の状態だけ)。デモアカウント(docs/100)も **集計から外す場所がない** — 先例は管理者の返金画面の「デモ」表示(`@demo.invalid`)一つ。退会の匿名化はメールを `@deleted.invalid` で上書きするので、**退会した合成アカウントはメールのドメインで区別できない** — 基準は `sign_up_method`(匿名化が触らない)。

P0 で新たに出た P1 の仕事: 検索ログ · 登録クーポン(上の表の「追加」二つ)。

### 7-3. P1 の進行

P1 は切れ端ごとにコミットする — 一つ終わったら、その切れ端の P0 再現試験の期待値を反転して「戻すと失敗する試験」として置く。

| 切れ端 | 何を | 状態 |
|---|---|---|
| **P1-1 身元 · メール** | §5-1 キー · クレーム · ゲートウェイのヘッダー · スイッチ · 指標の名前、§5-3 の `.invalid` フィルタ | ✅ 2026-12-24 |
| **P1-2 メールボックス** | §5-3 合成メールボックス(Redis · キーで読む) · SMS フィルタ · セグメントから外す · 登録 · イベントクーポンを飛ばす | ✅ 2026-12-24 |
| **P1-3 商品 · 注文の規則** | §5-4 商品の列 `synthetic` · 一覧 · 検索 · サジェスト · 索引から隠す · 「合成の客は合成商品だけ」(カート · 仮押さえ · 予約なしでは進めない) · 注文の印 · 在庫の補充 | ✅ 2026-12-24 |
| **P1-4 決済** | §5-2 `SYNTHETIC` プロバイダー · 元帳 `1100-SYNTHETIC` · 購入集計から外す · 決済 · 登録イベントのスキーマをレコードごとに選ぶ | ✅ 2026-12-24 |
| **P1-5 配送 · 検索ログ · ガード** | §5-5 模擬送り状の自動 · 検索ビーコン · B-127 | ✅ 2026-12-25 |

**P1-1 (2026-12-24)** — こう塞ぐ:

- user `SyntheticSignupPolicy`: キー(`X-Synthetic-Key` = `SYNTHETIC_JOURNEY_KEY`、32 文字以上 · 固定時間の比較) + スイッチ(`SYNTHETIC_JOURNEY_ENABLED`、既定 `false`) + ドメイン `synthetic.invalid` の三つがすべて合うときだけ合成登録(`sign_up_method='synthetic'`)。キーなしの `.invalid` は 400(`/public/register` · 古い `/public/signup` の両方) · キーで本物のアドレスに合成の印を付けられない · 普通のアドレスはそのまま。
- トークンのクレーム `synthetic=true`(合成アカウントだけ) → ゲートウェイが検証済みのクレームからだけ `User-Synthetic: true` · 外から来た値は `JwtAuthorization` · `IdentityHeaderScrubFilter` の二か所で消す。
- notification: `EmailAddresses.isUndeliverable`(`.invalid` — 合成 · デモ · 退会匿名化)はキューに入れず、既に入った行も送信器を呼ばずに `FAILED`(`undeliverable-domain`)で閉じる。形式検査(`isValid`)と分けた理由: 形式の誤りはリスナーが DLT へ送るが、このアドレスは正常な状態である。
- 指標: `X-Synthetic: daily-journey` を許可リストに(docs/118 §2-2)。
- 設定: k8s/10 `SYNTHETIC_JOURNEY_ENABLED: "false"` · 例の Secret `SYNTHETIC_JOURNEY_KEY: ""`(本番の暗号文には有効にするときに入れる)。

P0 の期待値の反転: §7-1 ① ~ ⑤ — キーなしの `.invalid` 登録は 400 · アカウント · メール行 0 · 合成は `synthetic` で表示 · `.invalid` 50 通のうち送信器 0(本物のアドレス 1 通はそのまま)。試験 user `SyntheticSignupPollutionTest` 9 · notification `SyntheticMailPollutionTest` 3 · gateway `SyntheticHeaderTest` 2。**変異 13 すべて検出**(登録拒否二つ · ポリシーのスイッチ · ドメイン · 反対方向 · 印 · クレーム · ゲートウェイ三つ · メールのキュー · 送信 · ドメイン判定の拡大 — すべてコンパイル 0 · 試験失敗 · 復旧確認)。

**P1-2 (2026-12-24)** — 合成アカウントのメール · SMS · クーポン:

- **合成メールボックス**(notification `SyntheticMailbox`): スイッチが有効で宛先が `synthetic.invalid` ならメール行はキューに入り、送信器が同じテンプレートで描いてから SMTP の代わりに Redis のリスト(`synthetic:mailbox:<アドレス>` · 最新 20 通 · TTL 1 時間 · 件名 + 本文のリンクだけ)に置く — 行は `SENT`(`synthetic-mailbox`) · リンク(params)は消す。Redis が失敗したら再試行(SMTP へ漏れない)。スイッチが切れていれば合成アドレスも他の `.invalid` と同じく閉じる。
- **読み取り**: `GET /notification-service/api/notifications/public/synthetic-mailbox?to=` — ゲートウェイの公開ルート(`order: -1` · GET だけ · JWT なし、17TRACK Webhook と同じ形) + ヘッダー `X-Synthetic-Key`(違う · ない · 無効 · 短いキーは 404、合成以外のアドレスは 400)。仕様(docs/api)には載せない(`OpenApiSpecTest.staff`)。
- キーの判定は common `SyntheticJourney` 一つに(user の登録ポリシー · notification のメールボックスが共用)。
- **SMS**: `User-Synthetic: true` の携帯認証リクエストは 400 — ソラピ 0 件(合成アカウントは番号 · 2FA を使わない)。
- **顧客層**: `SegmentService` は合成アカウントに空のリスト — 新規 · 購入 · 等級のどれにも入らない。顧客層 `ALL` のイベントは顧客層を問わないので、coupon のイベント受け取りも `User-Synthetic` なら `NOT_ELIGIBLE`。
- **加入クーポン**: user-created に `synthetic`(Avro v3 — v2 を `avro-history/` に、古いレコード · JSON は false) → coupon が加入クーポンを飛ばす。
- 併せて修正: P1-1 で入れた定数が `@Value("${notification.mail.retention-days}")` とそのフィールドの間に挟まり、設定が束縛されていなかった(既定値 180 なので動作は同じだった) — 戻して試験で縛った。

試験: notification `SyntheticMailboxTest` 7 · gateway `RouteMatchingTest` +1 · common `UserCreatedSyntheticSchemaTest` 3 · user `SyntheticAudienceTest` 2 · coupon `SyntheticCouponTest` 2。**変異 21 すべて検出**(メールボックスのスイッチ · 20 通 · TTL · 送信の分岐 · 再試行 · キューの両方向 · 読み取りのキー · アドレス · キーの長さ · SMS · 設定の束縛 · 顧客層 · イベントの印 · Avro の両方向 · 加入クーポン · イベント · ルートの順序 · メソッド · パスの拡大)。

**P1-3 (2026-12-24)** — 合成商品 · 注文の規則:

- **商品の印**: `product.product.synthetic`(catalog V36 — `NOT NULL DEFAULT false`、列の追加だけ)。エンティティに常時有効の Hibernate フィルター(`Product.REAL_ONLY_FILTER` · `autoEnabled`)を付け、**クエリで読むすべての場所**から外れる — 一覧 · 検索(QueryDSL) · slug の詳細 · `findAllById` · 件数。新しい一覧クエリを作っても手を入れずに隠れる(漏らす場所がない)。id で一件読む経路(`findById` — 詳細 `/api/{productId}` · 在庫 · 管理)はそのまま。
- **ネイティブクエリ**(フィルターが届かない)は直接: 検索語サジェストの候補 · ES 再索引のバッチ · 生きている商品数に `synthetic = false`。ES の文書はリレーがクエリで商品を読むので、合成商品は「無い商品」— 印を付けると文書が消える(削除と同じ経路)。`ops/69` の名前サンプル · 別名の元データからも外す。
- 🐛 **件数の集計が表全体を読むようになった**(2026-12-29 本番で判明): フィルターの `synthetic` 列はどのインデックスにもない。以前は `status <> 'DELETED'` の部分インデックス(`idx_product_category_live`)だけを読んで数えていた COUNT が、商品表全体を読む(50 万行の実験で 2,087 → 83,334 ページ)。商品 200 万件の本番で管理者の商品一覧が COUNT を 2 回出し、ゲートウェイの 10 秒を超えた(504)→ 一覧は `List` に、全体件数は統計の推定値に変えた。**`Product` を数えるクエリを新しく作らない** — 数える必要があれば `synthetic` を含むインデックスが先。大きい表で計画を測らずに常時有効の条件を足したことが原因。
- 🐛 **在庫補充も同じ問題だった → V38**(2026-12-29): `restockSynthetic` が数個の合成商品を探すために商品表全体を読む。さらに V36 が足した列には統計がなく、プランナーが半分を合成と見て SKU · サイズの表まで丸ごと読んでいた(商品 50 万 · サイズ 300 万の実験で 1.2 秒 → 統計だけで 0.15 秒 → インデックスも足して 1ms 未満)。V38 が両方を入れる — `ANALYZE product.product (synthetic)` · 部分インデックス `idx_product_synthetic`(`WHERE synthetic`)。スイッチが切れているので本番で表面化したことはない。同じ実験で、フィルターが掛かる他の照会(一覧 · 名前 · ブランド · 価格 · フィルターキー · slug · id の束)は条件の前後で読む量が同じで、ES 再索引の商品数の数え上げだけが表全体を読む(再索引ごとに一度なのでそのまま)。テスト `ProductSyntheticIndexMigrationTest`(コンテナ)、変異 2。
- **やらなかったこと — フィルターメニュー**(ブランド · 色 · サイズ · 詳細の値): インデックスだけを読むよう合わせたクエリ(docs/83 §5)なので、商品行の条件を足すと実行計画が変わる。メニューは商品ではなく値だけを見せるので、**合成商品は本物の商品に既にあるブランド · 色 · サイズの値で作る**(P2 のシード規則) — 削除した商品の値がメニューに残るのと同じ性質。
- **「合成の客は合成商品だけ · 合成商品は合成の客だけ」— 三重**:
  1. カート — cart が catalog に問う二つの照会(`/api/cart/info` · `/api/products/info`)が `User-Synthetic` を受け取る(cart · order の Feign が客のリクエストの値をそのまま渡す)。本物の客にとって合成商品は、合成の客にとって本物の商品は「無い商品」で、カートに入らない — 注文はカートからしか作られない。
  2. 仮押さえ — 注文に印(order V32 `orders.synthetic` — 作成時の `User-Synthetic`、在庫を押さえる前に書く)を置き、在庫の仮押さえ要求に載せる(HTTP DTO · gRPC `ReserveRequest.synthetic = 4`)。catalog `StockReservationService` が食い違う組に在庫 0 と答え、注文は品切れで終わる。
  3. 合成注文は **予約なしでは進めない** — catalog に到達できない、または仮押さえ機能が無効なら `REJECTED`(判定する場所が仮押さえだけなので)。本物の注文は従来どおり予約なしで進む(docs/59)。
- **レビュー**(§7-1 ⑨): レビューは購入確認が必要(`review.require-purchase` 既定 `true`) — 合成の客は合成商品しか買わないので、本物の商品の評価には届かない。別途は塞いでいない(そのスイッチを切ると再び開く)。
- **印を付ける · 在庫**: 管理者 `PATCH /api/product/{id}/synthetic?value=`(売れたことのある商品は拒否 — 本物の客が買った商品が一覧から消える) · 在庫は `SyntheticRestockJob`(毎日 20:45 UTC · スイッチ `SYNTHETIC_JOURNEY_ENABLED` · 既定 100 個 — 足すのではなく揃えるので Pod ごとに回っても同じ) · 手動は管理者 `POST /api/product/synthetic/restock?quantity=`(1 ~ 1000)。クエリは `synthetic` の商品だけを直す。
- 残したもの: 合成商品の id の詳細は誰にでも開く(設計どおり) · 注文の印を購入集計 · 元帳の報告が読むのは P1-4(完了) · 古いイメージと混ざって動くデプロイ中は、古い catalog が合成商品を隠さない — 合成商品の印は新しいイメージが出揃ってから付ける。

P0 の期待値の反転: §7-1 ⑧(注文表に印の列) · ⑩(合成注文は本物の在庫を押さえられない) · ⑪(仮押さえ要求 · 商品に区別する値)。試験 catalog `SyntheticProductVisibilityTest`(コンテナ — 実際の PostgreSQL · Hibernate) 9 · `SyntheticStockPollutionTest` 4 · `SyntheticRestockJobTest` 3 · `ProductControllerTest` +1 · order `OrderStockHoldTest` +4 · `OrderCreateStockHoldTest` +2 · `OrderCreateAddressValidationTest` +1 · order · cart `FeignSyntheticHeaderTest` 各 3。**変異 31 すべて検出**(仮押さえの規則を無効 · 片方向ずつ二つ · gRPC 変換の両方向 · 照会ヘッダー二つ · 在庫のスイッチ · 仮押さえ要求の印 · 予約なしでは進めない(無効 · 機能オフ · 本物の注文まで止める) · 注文の印(無効 · 全部に付ける) · 注文ヘッダーの両方向 · Feign 四つ · フィルターを外す · 常時有効を切る · 合成の客の照会二つ · 再索引のバッチ · 商品数 · サジェスト候補 · 在庫クエリ · 数量の範囲 · 売れた商品 · 実 DB での仮押さえの規則)。確認できていないもの: 実際の ES で文書が消えること(リレーが読めないところまで確認) · サービス間をつなぐ端から端(ゲートウェイ → cart → catalog → order)は P2 の実行器で。

**P1-4 (2026-12-24)** — 合成決済:

- **プロバイダー `SYNTHETIC`**(order `payment/synthetic/SyntheticPaymentGateway`): 外部呼び出しがなく、お金は動かない。それ以外は本物の決済と**同じ道** — `recordPayment` の共通規則(注文の持ち主 · 参照の一意 · 元帳 · 決済アウトボックス → pay-service → saga → `PAID`)をそのまま通る。だから旅が運用の経路を毎日確かめる。スイッチ(`SYNTHETIC_JOURNEY_ENABLED`)が切れていれば確認を拒否する。
- **参照はサーバーが作る**: `synthetic-<trackingId>`。確認の経路 `POST /api/order/payment/synthetic/confirm` は本文の参照を読まない · 合成の客(`User-Synthetic`)でなければ 404 · 顧客向け API 仕様には載せない。ゲートウェイは参照から注文を取り出して返すので、ある注文の参照を別の注文に付けられない(共通規則の注文参照の照合)。
- **双方向の規則 — 合成注文 ⇔ `SYNTHETIC`**(`SyntheticPayments`): 本物の注文に合成決済が付けばお金なしで決済され、合成注文に本物のプロバイダーが付けば外部呼び出し · 管理者の入金確認が旅に混ざる。止める場所は四つ — 注文の作成(選んだ手段と `User-Synthetic` が食い違えば 400 · カートも読まない) · 決済の記録(プロバイダーを呼ぶ前) · 銀行振込の案内 · 入金確認。設計の 403 ではなく、ほかの「対応していない決済手段」と同じ 400 で答える(経路があるかを教えない)。
- **元帳**: 仕訳は本物の注文と同じで、お金が入った先だけ `1100-SYNTHETIC`(order V34 — 勘定の行ひとつ)。PG 精算の照合(P3)はプロバイダーごとの勘定を見るので混ざらない。売上 · 前受金の勘定にはプロバイダーの区別がないため、管理者の勘定残高照会(`/api/order/admin/ledger/accounts`)が `synthetic_balance`(注文の印で分けた合成の分)を一緒に返す — 顧客の売上 = `balance − synthetic_balance`。毎日の照合(`LedgerReconcileJob`)は合成注文も見る(ずれれば鳴る — それが旅の役目だ)。
- **購入集計**(等級 · `PURCHASED` セグメント · キャンペーン): `aggregatePurchases` は `orders.synthetic = false` だけを数える。
- **pay-service**: `PaymentType.SYNTHETIC` · V8 が決済手段の CHECK を広げる(ガード B-55 — 忘れると最初の合成決済の保存が失敗する)。
- **返金**: カード決済の客と同じ道(自分で返金 — 銀行振込のようには止めない)。ゲートウェイは受け付けたと答え、返金参照を返金キーから作る。元帳も同じ仕訳。
- **⚠️ スキーマを変えるデプロイの穴 — 今回見つけて塞いだ**: トピックの Avro はレコードごとに書き込みスキーマの指紋を載せ、消費者は知らない指紋を読めず DLT へ送る。`PaymentRequest` の enum に値を足すと指紋が変わるので、ローリングデプロイ中、**古い pay-service は新しい order が書いた決済をすべて読めない**(注文が確定しない)。P1-2 の `user-created` v3(`synthetic` フィールド)にも同じ穴があった(運用デプロイ前)。直したこと: 書き込みスキーマを**レコードごとに**選ぶ(`AvroMapping.encoderFor`) — 通常の決済は前のスキーマ v4 のまま(バイトが前のリリースと同じ)、合成決済だけ v5 · 通常の登録は v2、合成の登録だけ v3。合成レコードはスイッチを入れた後にしか生まれないので、**スイッチはすべての Pod が新しいイメージになってから入れる**。次のリリースで `encoderFor` の前スキーマの枝を消す(そのときはすべての消費者が新しい指紋を知っている)。
- 残したもの: 止まった決済の監視(`UnconfirmedPaymentWatch`)は合成決済も見る(同じ道なので止まれば鳴るべきだ) · 無料の注文(0 円)は合成注文も決済なしで確定する従来の道のまま。

P0 の期待値の反転: §7-1 ⑥(合成注文は `1100-SYNTHETIC` · 報告に合成の分) · ⑦(購入集計に合成の客がいない)。試験 order `SyntheticPaymentTest` 11 · `OrderCreateStockHoldTest` +1 · `OrderCreateAddressValidationTest` +1 · `SyntheticOrderPollutionIntegrationTest`(コンテナ — ⑥⑦ を反転) · common `PaymentRequestSchemaEvolutionTest` +4 · `UserCreatedSyntheticSchemaTest` +1 · pay `PayServiceApplicationTests` +1(コンテナ)。変異 23(規則の両方向 · スイッチ · 参照の結び付け · 確認の経路 · スキーマ選択の両方向 · 集計 · 報告 · 勘定の行 · CHECK)はすべて検出。

**P1-5 (2026-12-25)** — 配送 · 検索ログ · ガード:

- **印が来る道**: 注文の印(`orders.synthetic`)を order の内部応答 `OrderShippingDto.synthetic` が載せ、delivery が配送を作るときに `delivery.delivery.synthetic`(delivery V7 — 追加のみ)へ写す。決済イベントに載ってきた値では立てない(イベントの住所で配送を作る道には印がない)。この値を知らない古い order の応答は本物の注文として読まれる — 混在して動くデプロイ中は合成注文の配送が送り状待ちで残るだけ(スイッチは全 Pod が新しいイメージになってから入れる — P1-4 と同じ順序)。
- **自分で付ける**(`SyntheticDeliveryPolicy` · `DeliveryService.attachSimulatedTracking`): 旅のスイッチが入っていて配送が合成なら、作った直後に模擬の送り状を付ける。管理者が登録するときと同じ順序(作成 `PENDING` を先に知らせ、付けた後に注文全体の状態の変化を知らせる)なので、注文 · 通知が見るイベントは本番と同じ。番号は注文番号で決める — `SIM-<注文>-<箱>`、注文番号が 10 の倍数なら `SIMFAIL-`(配達失敗の後に完了 — §9 ⑥ の「ときどき」を十に一つに)。実行器に管理者権限を渡さない。
- **両側の規則 — 模擬の宅配会社 ⇔ 合成の配送**(手で登録する送り状 `registerTracking`): 本番(開発スイッチ `DELIVERY_SIMULATED_ENABLED=false`)で本物の注文の配送に `SIMULATED` を登録すると 409 — 品物が出ていないのに配達完了 · 購入確定 · 売上認識まで進む。合成の配送に実際の宅配会社を登録しても 409 — 17TRACK に登録されて一日の上限を使う。開発 PC · 実習(開発スイッチが有効)は従来どおり誰にでも使える。
- **アダプター · 一覧**: 模擬アダプターのビーンは開発スイッチ**または**旅のスイッチが有効なら立つ(本番でもポーラーが合成の送り状を進める — 一段階 6 時間)。送り状登録画面の宅配会社一覧(`GET /api/deliveries/carriers`)には開発スイッチが有効な場所でだけ `SIMULATED` が出る — 宅配会社の表の行を本番で無効にしておかなくてよい。名前の検索(自分の配送の宅配会社名)は絞らない。
- **検索ログ**(§7-2 の「追加」): ビーコン `POST /api/search-log` はヘッダー `X-Synthetic` が許可リストの値(docs/118 — `daily-journey` · `k6` …)なら記録せず 204 — 捨てた件数だけカウンター `catalog.search_log.events{result="synthetic"}` に残す。形の検査は客と同じく先に行う(旅がビーコンの形も確かめる)。客がヘッダーを真似ても自分の検索が外れるだけ — ビーコンを送らないのと同じ。印を `User-Synthetic` ではなく `X-Synthetic` で見る理由: ビーコンのルートはログインなしで通り(JWT フィルターの前)身元ヘッダーがなく、ここで得られるのは特権ではなく「数えないこと」だから。
- **ガード B-127 `SyntheticJourneyGuardTest`**(common、7): ① スイッチはコード · マニフェストのどこでも既定 `false`、鍵は Secret だけ ② `User-Synthetic` はゲートウェイが検証済みクレームからだけ書き、外の値は二か所で消す ③ サービスはそのヘッダーを作らない — 受けた値を渡す Feign 設定二つだけ ④ 鍵を読むのは登録ポリシー · メールボックスの二つ、比較は `SyntheticJourney.keyMatches` だけ ⑤ 合成決済の確認は合成の客以外 404 · 注文の印を立てるのは作成経路だけ ⑥ 模擬の送り状は規則を通る二か所だけ · 印は order の答えからだけ · 本番マニフェストの開発スイッチは無効 ⑦ 旅の検索は記録の前に外す。
- 残したもの: 合成の配送の配達完了後の自動購入確定 · 売上認識は本物の注文と同じ道(元帳は `1100-SYNTHETIC` で分かれる — P1-4) · 紛失(`SIMEXC-`) · 国際(`SIMINTL-`)の筋書きは自動では混ぜない(管理者が合成の配送に手で付け直すことはできる) · 配送一覧 · 送り状待ち一覧(管理者)には合成の配送も出る(自分で付くので待ちには残らない)。

試験 delivery `SyntheticDeliveryTest` 14 · `SplitShipmentTrackingJpaTest` +1(コンテナ — V7 · 実際の PostgreSQL に印と送り状) · order `OrderShippingInfoServiceTest` +1 · catalog `SearchLogControllerTest` +1 · `SearchLogIngestTest` +1 · common `SyntheticJourneyGuardTest` 7。変異 39(実装 26 · ガード 13 — 逆方向を含む)すべて検出。

### 7-4. P2 の結果 — 実行器(2026-12-25)

**作ったもの**

| ファイル | 役割 |
|---|---|
| `ops/80-daily-journey.sh` | `plan` · `run` · `report` · `timer-on` · `timer-off` · `ack` — 点検 → 計画 → k6 Job → 判定 → その日のファイル · 状態 · 指標 |
| `ops/tools/journey_plan.py` | 計画(その日のシードで数 · 結末を引き、状態に合わせて減らす) · 判定(結果行 ↔ 計画) · 記録(その日のファイル · `runs.jsonl` · textfile 指標) |
| `ops/k6/journey.js` · `journey-plan.js` | シナリオ(VU 一つが計画を順に一度) · 判定規則(純粋関数 — node で試験) |
| `ops/tools/run-preflight.sh` | 開始前点検五つ — `ops/70` から取り出して二つが共有する(コピーしない) |
| `ops/tools/k6-job.sh` | `K6_SECRET_ENV`(Secret のキーを `secretKeyRef` で — 値は Job 仕様に無い) · `K6_EXTRA_FILES`(その日の計画をシナリオの隣に) |
| `observability/alert-rules.yml` `synthetic-journey` | `SyntheticJourneyFailed` · `SyntheticJourneyMissing` + promtool 試験 |

**計画** — シード = SHA-256(`YYYYMMDD` + ソルト)の先頭 16 文字。ソルトは `~/loadtest/journey/salt`(初回に作る · 600 · 出力しない)。乱数は SHA-256(シード · 名前 · 番号)で引く — Python の版が変わっても同じ日は同じ計画で、名前ごとに流れが別なので登録数を手で減らしても購入の引きは変わらない。減らした理由は計画に残る: `cap`(合成アカウント 300) · `candidates`(退会 — 7 日を過ぎ、追う注文 · まだ書いていないレビューが無いアカウントだけ) · `no-products` · `no-accounts` · `no-received-orders` · `only`(手で与えた小さな数 — 範囲内だけ)。

**状態が日をまたぐ** — `state.json` に合成アカウント(アドレス · 作成日 · 退会日)と注文(番号 · 結末 · 段階 · 拒否を見たか · レビューを書いたか)。パスワードは無い — k6 が鍵とアドレスから作る(SHA-256)。そのため **鍵を替えるとそれ以前のアカウントではログインできない** — 鍵を回すときは `state.json` を空にする(残ったアカウントは §5-6 の整理が担う)。

**設計(§3)と変わった所 — コードを読んで合わせた**

| 設計 | コード | 実行器 |
|---|---|---|
| 結末 C: `PAID` · `PROCESSING` で返金 | 合成配送は作成直後に送り状が付き(P1-5)、注文が数秒で `DISPATCHED` になる | 決済直後にすぐ返金し、400(すでに発送段階)なら配送取消 → `PAID` → 返金(結末 D の道)へ |
| 結末 E: `DISPATCHED` で配送取消が 409 | 配送取消は `PENDING` · `INFO_RECEIVED` まで受理される — 拒否は運送会社の集荷後(`PICKED_UP`)から | 「拒否を期待」はその注文の配送が `PICKED_UP` を過ぎた日に行う(模擬運送会社の一歩は 6 時間 — 通常は翌日) |
| 結末 B: 合成決済の「取消」 | 決済前の取消は `payment/paypal/cancel`(名前と違い提供者を選ばない — `bank-transfer/cancel` は `UNPAID` だけ) | その経路を使う |
| レビュー 201 | 200(レビュー一覧) | 200 · 201 を合格に |
| 合成商品の探し方 | 一覧 · 検索から隠れる — ゲートウェイ経由では探す道が無い | 管理者が印を付けた商品 id を `products.txt`(一行に一つ)で渡す |

**判定** — 段階ごとに結果を一行(`JOURNEY <パーセントエンコードした JSON>` — ログ形式で引用符が壊れないように)残し、終了後に計画と突き合わせる。**計画にあるのに行が無い段階は失敗**(黙って抜けたものを成功に数えない)。結果は四つ — 成功 `ok` · 失敗 `failed` · 遅い `slow`(60 秒超) · 不足 `short`(レビューを書ける受け取り済み注文が無い — 失敗ではない)。発送後の配送取消が 409 · 返金が 400 で **なければ** 失敗。

**停止** — k6 の中で連続失敗 5 · 5xx 三つなら残りの段階をしない(`aborted`)。終了後に `order_ledger_unbalanced > 0` なら段階がすべて合格でも `failed`。二回続けて失敗すれば人が `ack` するまで動かない。アラートは黙らせない。

**スキップ** — スイッチが `true` でない · 鍵が無いか 32 文字未満 · 今日すでに動いた(同じ名前でまた登録しないよう一日一回) + `ops/70` と同じ五つ。

**指標** — `synthetic_journey_step_total{step,outcome}`(積み上がる — すべての行を 0 から置く) · `synthetic_journey_last_outcome{result}` · `synthetic_journey_last_run_failed_steps` · `synthetic_journey_last_success_timestamp` · `synthetic_journey_last_run_timestamp_seconds{result}`。スキップは「最後の結果」を変えない — 失敗は次の成功までアラートに残る。

**確かめたこと**

- 試験 `DailyJourneyScriptTest` 12(偽の kubectl · k6) + promtool `synthetic-journey-rules.test.yml`(コンテナ) — 同じシード → 同じ計画 · 400 日間で範囲外の数 0 · 結末の比率 ±4%p · 減らし五つ · 抜けた行 = 失敗 · 拒否の判定 · 鍵は `secretKeyRef` でだけ。変異 32 個はすべて検出。
- **模擬ゲートウェイ + 本物の k6(0.54.0)で四日分**(このリポジトリの契約を読んで作った模擬サーバー — リポジトリには入れていない): 初日 登録 3 · 購入 12(A 4 · B 3 · C 3 · D 1 · E 1)すべて期待どおり → 集荷後の日に E が 409 · 400 で拒否 → 配達後の日に購入確定 5 · レビュー → 退会。発送後も返金を受理するサーバーに替えるとその注文五つが `failed`、鍵が違えば登録五回の失敗後に `aborted`。
- (2026-12-25 当時 — P3 で終わった、§7-5) ⚠️ **終わりの基準「実習で一周」はまだ** — この作業をした場所からは実習クラスターに届かなかった。模擬サーバーが見たのはシナリオの文法 · 流れ · 判定で、実サービスの応答の形 · 非同期の遅れ · 登録ルートの流入制限は P3 の最初の実行で見る。

**しなかったこと**

- 開始前の「在庫補充の失敗」点検(§6) — `SyntheticRestockJob` が失敗を指標に出さないので見るものが無い。在庫が無ければカート投入が 409 で失敗し、その日に現れる。
- 結果ファイルの trace id(§6) — 失敗した段階の時刻 · 注文番号で探す。
- 元帳の仕訳を注文ごとに確認(§3 — 管理者照会) — 実行器に管理者権限を与えない(§10)。終了後の不均衡指標と毎日の照合(docs/127 P2)が見る。
- 検索ビーコン — 送らない(P1-5 のふるいは試験が守る)。

**実習での動かし方(P3)**

```bash
# 一度だけ — 合成商品 id(管理者が PATCH /api/product/{id}/synthetic?value=true で印を付けたもの)
mkdir -p ~/loadtest/journey && printf '%s\n' <商品 id> <商品 id> > ~/loadtest/journey/products.txt
```

```bash
K6_AVOID_ROLES= TEXTFILE_DIR=- ONLY="signups=1,purchases=1,searches=3,reviews=0,withdrawals=0" ./ops/80-daily-journey.sh run
```

```bash
./ops/80-daily-journey.sh report
```

### 7-5. P3 の結果 — 実習リハーサル(2026-12-29)

実習クラスター(イメージ `a058dacf1312` + 直した user-service · 商品 1 千万 · 顧客 12 万)で `DATE` により日を進めて回した。模擬配送の一歩は 6 時間 → 1 分に縮めた(終わった後に戻した)。

| 日(`DATE`) | 登録 · 検索 · 購入 | 日をまたいだ注文 · レビュー · 退会 | 結果 |
|---|---|---|---|
| 12-30 | 3 · 10 · 8(A 4 · B 2 · C 1 · E 1) | — | 失敗 0 |
| 12-31 | 3 · 10 · 10(A 2 · C 4 · D 1 · E 3) | 5 · 5 · — | 失敗 0 |
| 01-01 | 3 · 10 · 8(A 3 · B 1 · C 1 · E 3) | 5 · 5 · — | 失敗 0 |
| 01-08 | 1 · 3 · 2(A 1 · D 1) | 6 · 5 · 4 | 失敗 0 |

**汚れ 0** — 前後で測った本物の商品数 · 評価の合計 · 販売数 · 検索語の集計 · 注文数 · 金額 · 顧客の購入集計 · クーポン数がすべて同じ。元帳は `1100-SYNTHETIC` だけ、不均衡 0。途中(二日目の後)に見たメール 115 通はすべて合成メールボックス。合成商品五つは ES の索引から消えた(404 — §7-3 P1-3 で確認できなかったもの)。

**見つけて直したもの**

- 🐛 **合成顧客が合成商品をカートに入れられなかった(400)** — パスワードログインのトークンにだけ `synthetic` の印がなかった(更新したトークンにはあった)。そのためゲートウェイが普通の顧客として渡した。単体試験は更新側のメソッドしか見ていなかった。`JwtUtils.generateToken` が印を必ず受け取るように変えた(公開デモの印も)。**P4 の前にこの修正が本番に出る必要がある。**
- 🐛 k6 Pod が配置されないと 4 分後に「要約を受け取れなかった」だけが残った — 理由を示して止める(`k6-job.sh`)。実習はアプリノードしかないので `K6_AVOID_ROLES=` で回す。
- 管理者の印付け(`PATCH …/synthetic`)には強いログインが要る(docs/141) — 実習では `ADMIN_TWO_FACTOR_REQUIRED=false` を一時的に入れて戻した。本番ではパスキーでログインする。
- `ack` の安全装置が実際に働いた — 前の二つの失敗の後、次の実行を飛ばした。

**このリハーサルが見ていないもの**: 実際の暦の 3 日(一日を数分に縮めた) · `PICKED_UP` 状態での取消拒否(歩みが速く既に `DELIVERED` だった — 拒否はすべて合格) · タイマー · 指標ファイル · アラート(`TEXTFILE_DIR=-`) — P4 で見る。

### 7-6. P4 — 本番で有効にする順序

ユーザーが本番サーバーの `~/ecommerce-msa` で行う。本物の顧客のデータには触れないが、**本番 DB に合成の会員 · 注文が残る**(注文は消さない — §5-6)。02:00 ~ 06:00 UTC は実行器が自分でスキップする。

**① 鍵** — 値は画面 · コマンドラインに残らない。すでにあれば変えない(変えると以前の合成アカウントでログインできなくなる)。

```bash
n=$(kubectl -n ecommerce get secret ecommerce-secrets -o jsonpath='{.data.SYNTHETIC_JOURNEY_KEY}' | base64 -d | wc -c)
if [ "$n" -eq 0 ]; then
  python3 -c 'import json, secrets; print(json.dumps({"stringData": {"SYNTHETIC_JOURNEY_KEY": secrets.token_hex(32)}}))' \
    | kubectl -n ecommerce patch secret ecommerce-secrets --type merge --patch-file /dev/stdin
fi
kubectl -n ecommerce get secret ecommerce-secrets -o jsonpath='{.data.SYNTHETIC_JOURNEY_KEY}' | base64 -d | wc -c   # 64
```

暗号文(`k8s/20-secret.enc.yaml`)にはこのキーがまだ無い — `ops/62 apply` は引き続き禁止(クラスターだけにあるキーなので拒否もされる)。暗号文を `from-cluster` で作り直すときに一緒に入る。

**② スイッチ** — `k8s-overlays/local/synthetic-journey.yaml`。五つのサービスが再起動する。

```bash
./ops/28-deploy.sh local --config-only --restart user-service --restart notification-service \
  --restart catalog-service --restart order-service --restart delivery-service
```

**③ 合成商品三つ** — 一度も売れておらず、レビューが無く、在庫のある商品に管理者(パスキーでログイン)が印を付ける。印を付けた商品は一覧 · 検索から消える。戻すには `value=false`(在庫数は毎日 100 に揃えられ、元の数には戻らない)。

**④ 最初の実行は登録 1 · 購入 1 · 検索 3** → `report` で確認 → 三日間、一日一回同じ数で → 範囲全体 → `timer-on`(毎日 21:00 UTC)。

```bash
ONLY="signups=1,purchases=1,searches=3,reviews=0,withdrawals=0" ./ops/80-daily-journey.sh run
```

**止める** — `./ops/80-daily-journey.sh timer-off` が先。スイッチも切るなら、オーバーレイの行をコメントにして ② のコマンドをもう一度実行する。切れば合成の登録 · 決済 · 模擬の送り状がすべて止まる。

## 8. 試験(ガード)

- **B-127 `SyntheticJourneyGuardTest`**(common — 実装済み 2026-12-25、§7-3 P1-5): 合成の特権(合成決済 · メールボックス · 模擬送り状 · 在庫補充)はすべて `User-Synthetic`(ゲートウェイが検証済みクレームからだけ書く)または内部呼び出しからのみ · ゲートウェイは外からの `User-Synthetic` を消す · 登録の `synthetic` 表示はキー確認の後だけ · `SYNTHETIC` プロバイダーは合成の客だけ · 合成商品は合成の客だけ · マニフェストの `SYNTHETIC_JOURNEY_ENABLED` は既定 `false`。
- 単体 · コンテナ: キーなしの `.invalid` 登録 400 · 本物の客の `SYNTHETIC` 決済 403 · 本物の客の合成商品の注文を拒否 · 合成の客の本物の商品の注文を拒否 · `.invalid` 宛ての SMTP 0 · メールボックスの TTL · 模擬送り状は合成注文だけ · 合成商品が検索 · オートコンプリート · ホームにない · 合成注文の元帳の均衡。
- 実行器: シードが同じなら計画が同じ · 範囲(§2)外の数が出ない · 制約(退会候補 · レビュー候補 · アカウント上限)で減らした数 · 拒否を期待した段階が 200 なら失敗と数える。

## 9. 決めること(推奨案)

> ✅ **2026-12-23 ユーザー — 七つすべて推奨案で決定**(下の表の「推奨」列が決定)。次は §7 P0(実習で汚れを先に再現)。

| # | 質問 | 推奨 |
|---|---|---|
| ① | 決済の道 | **合成決済プロバイダー `SYNTHETIC`**(§5-2) — セルフ返金 · 配送取消後の返金を本物の客と同じ道で通る。銀行振込は管理者権限 · 返金不可で結末 C · D が抜ける |
| ② | 確認メール | **合成メールボックス**(Redis · 1 時間 · 内部エンドポイント) — 確認リンクの経路まで通る。代案は合成アカウントだけ確認を飛ばす内部経路(より単純だが確認の経路を通らない) |
| ③ | 合成商品の表示 | **商品の列 `synthetic`**(拡張マイグレーション一つ) — 隠しカテゴリは検索 · ES · オートコンプリート · おすすめごとに「そのカテゴリを除く」を覚えておく必要がある |
| ④ | 実行時刻 | **21:00 UTC** — docs/106 の 20:00 読み取り負荷の後 · バックアップの窓の前 |
| ⑤ | 合成アカウントの上限 · 退会対象 | **上限 300 · 7 日を過ぎたアカウントから退会** |
| ⑥ | 結末の比率 | **A 40 · B 15 · C 20 · D 10 · E 15(%)**、A の 10% は `SIMFAIL-` の送り状 |
| ⑦ | LLM エージェント | **P5 で任意** — 本体はスクリプト。有効にするなら、まず失敗した日の要約だけ |

## 10. しないこと

- 負荷の測定(それは docs/106 · docs/91) · 本物の決済プロバイダーの呼び出し · 本物の商品への書き込み · 合成データの削除(元帳と食い違う) · 実行器への管理者権限の付与。
