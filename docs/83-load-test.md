# 83. 負荷試験 — k6 シナリオ(閲覧・注文・急増)

> **状態(2026-10-17)** — シナリオ・実行器(`ops/53`)・ガードは入り、偽のゲートウェイ(https・テスト CA)で 4 つのシナリオが最後まで回る。
> **実習クラスタでの計測はまだ** — 結果は §5 の表に埋める。

> 🕰️ **状態(2026-11-14)— 上のバナーは 2026-10-17 のもの。** 実習クラスタでの計測は 2026-10-18 〜 10-24 に行った(§5 の表 ·「結論 — 実習クラスタの容量計測」)。その計測で直したもの(検索の時間上限 · 隔壁 · フィルターメニューをリクエストの外へ · ソケット上限 · 一覧のカードのフィールド · 在庫表示を一つの照会に · B-97 〜 B-99 · B-104 · B-105)は 2026-10-24 のまとめリリース(`4415e498565c`)で本番に入り、本番の商品 200 万で見えた件数カウントの 503 は 2026-10-25 〜 26 の後続デプロイで直した(§2.8 の終わり、[docs/85](85-release-deploy-runbook.md))。実習クラスタはこのとき デスクトップ一台の上の VM だった(そのマシンは 2026-10-30 ごろから使えない)。いまの SLO · 天井の計測は [docs/91](91-slo-and-capacity.md)。

[docs/19](19-local-performance-tuning.md) の `ops/14` は curl で GET のパスを一つ叩く。それではログイン → カート → 注文のような
書き込みの経路(在庫予約 gRPC・注文アウトボックス・Kafka・カートのキャッシュ)を測れない。ここでは画面と**同じアドレス・同じヘッダー**で
お客さまの流れを k6 で回し、結果とそのときの条件(イメージの版・レプリカ・ノード・HPA・流入制限)を一つのフォルダーに残す。

## 1. どこで測るか — 実習クラスタ

- **本番(OCI Ampere)では測らない。** Cloudflare トンネルとインターネット区間の遅延が混ざってコードではなく回線を測り、実際のお客さまの
  サイトを遅くする。`ops/53` は `GATEWAY` が `ysyproject.com` なら拒否する。
- 実習クラスタ(デスクトップ一台の上の VM — サーバー・エージェント・データノード、)の `https://shop.lab` に掛ける。
  負荷は `loadgen` VM から出す — 同じ VM から出すと k6 がサーバーの CPU を食う。
- **絶対値はこのクラスタでだけ意味がある。** 結果を書き写すときは「実習クラスタ(デスクトップ一台の上の VM)基準」を一緒に書く。意味があるのは
  同じ条件での**前後比較**と**どこで折れるか**だ(docs/19 §0)。

## 2. シナリオ — `ops/k6/`

| シナリオ | 1 反復 | 負荷の形(既定) | しきい値 |
|---|---|---|---|
| `browse` | 非会員: ホーム・バナー → カテゴリー一覧 1・2 ページ(フィルター付き)→ 商品詳細 | 到着率の階段 25% → 50% → 100%、最大 `RATE=100`/秒、各段 2 分 | 失敗 < 1%、p95 ホーム 800ms・一覧 1200ms・詳細 800ms |
| `order` | ログインしたデモユーザー: 商品詳細 → カート投入情報 → 投入 → チェックアウト保存 → チェックアウト・配送先 → 注文(Idempotency-Key)→ 注文詳細 → 銀行振込の案内 → 振込の取消・行の削除 | 30% → 100%、最大 `RATE=min(10, USERS)`/秒 | 失敗 < 1%、注文 p95 2s、投入 p95 1s、購入一回全体 p95 6s |
| `spike` | `browse` と同じ | 平常(最大の 10%)2 分 → 20 秒で最大(`RATE=200`)→ 3 分維持 → 引く → 3 分 | 失敗 < 2%、詳細 p99 3s |
| `smoke` | 閲覧一回・注文一回(アカウント一つ) | — | チェック 100%・429 なし |
| `mixed` | `browse` そのまま + ログインしたデモユーザーが毎秒 `REVIEW_RATE`(既定 1)回レビューを書く(画面と同じ multipart、`review_add`) | `browse` と同じ階段 · レビューはその間ずっと一定 | `browse` のもの + レビュー p95 3s |
| `contention` | ログインしたデモユーザー: カート追加 → チェックアウト(回の前)→ **同じ瞬間に**注文 → 振込案内 → 一緒に取消 | `USERS`(50)人が在庫 `STOCK` 個の一つの SKU に `ROUNDS`(3)回集中する | 受け付けた注文 ≤ 在庫(回ごと)· その他の拒否 · エラー 0 · 失敗 < 1%(在庫不足の 400 を除く) |

- **到着率(arrival-rate)で決める** — VU 数ではなくお客さまが来る速さ。VU 固定(閉じたモデル)は、サーバーが遅くなると負荷も一緒に減ってボトルネックを隠す。
- **応答が JSON かを常に見る**(`not_json`)。デモのイングレスが API をフロントへ送っていたころ(2026-10-17 以前)は、すべての API が
  `index.html` 200 で、ステータスコードだけを見るチェックは全部成功だった。開始前(setup)にホームが JSON でなければ、その理由を言って止まる。
- **429 は別に数える**(`rate_limited`) — 制限が働いたのか、サーバーが耐えられなかったのかを分けて読む。
- **注文の最後に振込を取り消す。** 振込待ちの注文はお客さま一人 3 件まで(`bank-transfer.max-pending-per-customer`)で、在庫を 49 時間押さえる —
  そのままだと同じアカウントの 4 回目の反復から 400 になり、何度か回すと在庫が尽きる。一回だけ見るなら `KEEP_ORDERS=1`。
- **ログインは開始前にゆっくり。** ログインの流入制限は IP ごとに毎秒 1・バースト 10 で、変えられない — `setup()` がアカウントごとに一回、10 人目以降は
  1.1 秒間隔でログインする(100 人で約 2 分)。429 を受けたら待って同じアカウントをもう一度。
- **一つのアカウントは一つの VU だけ**が使う(`maxVUs = USERS`)。リフレッシュトークンがローテーションするので、二つの VU が同じトークンで更新すると
  遅い方がそのログインを終わらせる。アクセストークンは 15 分 — 13 分を過ぎたらその VU が更新する。
- **SKU が一つの商品だけをカートに入れる。** 投入情報(catalog)は順序が保証されない Set から `skip(style)` で、カート(cart)は `skus.get(style)` で
  SKU を選ぶ — 両者が同じものを指すと確かなのは SKU が一つのときだけだ。

### 2.1 データ規模 × 到着率

トラフィック(到着率)とデータ量は**別の軸**だ。商品が増えると、インデックスの大きさ・PostgreSQL のキャッシュヒット・一覧のソートと件数の数え上げ・名前検索
(`LIKE '%…%'`、docs/19 §6.1 のフルスキャン)が変わる。そこで**同じ到着率で商品数だけを変えて** p95 をエンドポイントごとに比べる。

| 商品数 | 表 + インデックス(商品あたり 2,108 B、docs/19 §5.1) | 投入(実習 VM の推定) | 見るもの |
|---|---|---|---|
| 1 万 | 約 0.02 GiB | 1 分未満 | 基準線 |
| 100 万 | 約 2 GiB | 20〜30 分 | メモリの内側の端(`shared_buffers` 1.5 GB・キャッシュ 4 GB・Pod 6 Gi、デモのインフラ) |
| 1,000 万 | 約 20 GiB | 3〜5 時間 | **メモリの外** — ディスク読み込みが混ざる。深いページ・名前検索がどこで折れるか |
| ~~1 億~~ | 約 196 GiB(WAL の余裕までディスク約 300 GB) | 28〜46 時間 | 入れられない — data-node のディスクは 97 G |

**データ規模モード**(`PRODUCTS` を渡すと — browse・spike):

- 詳細は ops/44 で入れた範囲(`PRODUCT_ID_OFFSET`+1〜+`PRODUCTS`、既定のオフセット 1000000 = ops/44 の既定値)の**ランダムな商品 id**(`product_cold`)。
  ホームに出た数十件だけを読むと、いつもキャッシュ(Redis 30 分・PostgreSQL のバッファー)から返り、データの大きさが見えない。
- 一覧は 1〜`DEEP_PAGES`(既定 50)ページのうちランダム(`search_deep`)— OFFSET が大きいほどコストが増える。
- `NAME_SEARCH`(既定 0.2)の割合で名前検索(`name_search`)— 検索語は生成器の商品名の名詞だ(結果 0 件を測らないように、ガード)。
- 開始前に範囲の最初・最後の商品があるかを見る — なければ「遅い」ではなく「ない」を測ることになるので止まる。

```bash
for n in 10000 1000000 10000000; do
  PRODUCTS=$n PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load   # 続きから入れる(--resume)
  PRODUCTS=$n RATE=50 ./ops/53-load-k6.sh browse                                      # 同じ到着率
done
```

**キャッシュの外を測る選択肢 — `SPREAD=1`**(2026-10-19、`ops/k6/spread.js`)。上のモードの検索の組み合わせ(カテゴリ × 50 ページ · 名前検索語 16 個)は有限で、
数分後には `search_cache`(60 分)から返る — 100 万の回(§5)で検索のデータコストが見えたのは最初の 1 分半だけだった。`SPREAD=1` は:

- 深いページを 2 〜 1000 ページに(`DEEP_PAGES` 既定 1000 — カテゴリ 6 個で約 6,000 通り)、名前検索を 1 〜 `NAME_PAGES`(既定 50)ページに —
  1 ページ目だけフィルターメニューを受け取る(画面と同じ)。ページごとに件数(`count`)も回る。
- `FILTER_SEARCH`(既定 0)を与えるとその割合で**フィルター検索**(`filter_search`):同じカテゴリに価格帯(下限 0 〜 200 · 幅 20 〜 500)+ 半分は色 ·
  30% はサイズ — 値はその反復の 1 ページ目の応答のフィルターメニューから選ぶ。組み合わせはほぼ重ならない。
  ⚠️ 2026-10-19 まで価格 · 色 · サイズのフィルターは**カテゴリと関係なく**合う商品 id をすべてアプリに読み `IN (…)` で送っていた(価格帯は
  下限以上のサイズ行をすべて読んで割引価格をアプリで計算)— 最初の回(`104422Z`、§5)で catalog がヒープ不足で倒れ、今は DB の中の EXISTS だ
  (`SearchService.skuFilter`)。それでも既定は切り、`SPREAD` の回とは別に短く回す — フィルター検索一つが経路全体を崩したことがある。
- `PRODUCTS` なしでは始めない。結果表の商品欄は `1000000·넓힘` — キャッシュを測った回とは比べない。
- 回ごとに先に `ops/44 flush-cache` — 前の回の組み合わせが 60 分残る。k6 は開始時に組み合わせ数を出す(リクエスト数より少なければ大半はキャッシュ)。

```bash
PRODUCTS=1000000 RATE=50 SPREAD=1 ./ops/53-load-k6.sh browse                          # 検索のキャッシュ外のコスト
PRODUCTS=1000000 RATE=10 SPREAD=1 FILTER_SEARCH=0.3 STAGES=1m:10,2m:10,30s:0 ./ops/53-load-k6.sh browse   # フィルター検索だけ短く
```

- 商品数を増やすときは消さずに続きから入れる(ops/44 は同じ範囲の次の id から)。1,000 万はディスクの余裕を先に見る(ops/44 が点検する)。⚠️ 大きな投入には `FORCE=1` を使わない — ops/44 の `FORCE` はバックアップ時間帯(02〜06 UTC)だけでなく**ディスクの点検まで**飛ばす。その時間帯を避けて回す。
- **ユーザー数はこの軸ではない。** 会員数(users 表の大きさ)はログイン(メールのインデックスを一回)の速さをほとんど変えない — 大きさが
  効くのは管理者のユーザー検索・等級バッチ・クーポン一括発行のようなバッチだ。order の `USERS` は**同時ユーザーのプール**だ: 必要な
  数は「注文の到着率 × 購入一回の時間」(毎秒 20 × 約 6 秒 ≈ 120)— 200 なら毎秒 20、2,000 なら毎秒 100 まで。ログインが毎秒 1 なので
  2,000 人は準備だけで約 37 分、2 万人は約 6 時間だ。

### 2.2 書き込みが混ざる閲覧 — `mixed`

これまでの browse は**読むだけ**だった。実際のサイトではその間に書き込みが入り、その一つがキャッシュを大きく消す:レビューを書く · 直すと
user-service がその商品の平均評価を catalog に送り(`ReviewService.publishRating` → `PUT /api/product/rating`)、catalog の
`ProductService.updateRating` は `search_cache` とフィルターメニューのキャッシュ(`colors` · `sizes` · `details` · `brands_cache`)を**丸ごと**消していた
(`@CacheEvict(allEntries = true)`)。商品一つの評価が変わっても、すべてのカテゴリ · すべてのページの検索が次の要求で最初から計算された —
100 万商品でその一回は 0.2 〜 1.3 秒だった(§5)。毎日 18:40 UTC の評価の突き合わせ(`ReviewRatingReconciler`)もレビューのある商品ごとに同じ
呼び出しをする。🐛 2026-10-19 の最初の回でレビュー毎秒 1 件に失敗 **79.90%** — いまは評価がその商品のキャッシュだけを合わせ(`19803606`)、同じ条件で
**0.02%** だ(§5)。mixed はこの経路が再び広がらないかを見る回だ。

- デモアカウントは受け取った商品がなく、レビューは 403 だ(受け取った商品のみ — `review.require-purchase`、docs/57 §13)。計測の間だけ
  `./ops/53-load-k6.sh reviews open`(user-service に `REVIEW_REQUIRE_PURCHASE=false`、実習クラスタのみ · 再起動)→ 終わったら `reviews default`。
  開始時にレビューを一つ書いてみて 403 ならその案内とともに止まる。
- レビューは人 · 商品ごとに一つなので、同じ組み合わせをもう一度書くと修正だ — そのときも評価を送る。商品はデータ規模モードなら ops/44 範囲の
  ランダムな商品、そうでなければホームの商品。本文は `k6 리뷰` で始まる(デモ DB に残る — 商品の平均評価も変わる)。
- ログインは order と同じ(レビュー VU 数 = `REVIEW_RATE × 5`、`USERS` 以下)。同じアカウントを二つの VU が取り 13 分後の更新がずれたらログインし直す。
- 比べるのは**同じ条件の browse の回と** — レビューの書き込みだけを変える。`REVIEW_RATE` を 0.1 · 1 · 5 と変え、検索の p50 がキャッシュの回(~10ms)から
  キャッシュ外(§5 の 0.2 〜 1.3 秒)へどれだけ引きずられるかを見る。レビューの書き込み自体(`review_add`)の応答時間も一緒に。

```bash
./ops/53-load-k6.sh reviews open                                   # ホスト(kubectl がある所)で
PRODUCTS=1000000 RATE=50 ./ops/53-load-k6.sh browse                # 基準 — 書き込みなし(flush-cache の後)
PRODUCTS=1000000 RATE=50 REVIEW_RATE=1 ./ops/53-load-k6.sh mixed   # 同じ条件 + レビュー毎秒 1
./ops/53-load-k6.sh reviews default                                # 必ず戻す
```

### 2.3 在庫競合 — `contention`

browse は読むだけ、order は客ごとにホームの複数商品から一つを買い、**同じ SKU に注文が集中したことがない**。ショッピングモールで最も危険な
正確性の問題は売り越しだ — 在庫 20 個に注文 23 件が受け付けられると、三人の客からお金を受け取って物がない。

- **何を見るか**: 在庫の仮押さえ(docs/59)は SKU 行をロックし「実在庫 − 生きている仮押さえ」を数える。同じ SKU に集中するとロック待ちが長くなり、
  gRPC の期限(3 秒、`stock.grpc.deadline-ms`)を超えると order は**仮押さえなしで進める**(fail-open — `OrderStockHold.UNAVAILABLE`、
  `order_stock_hold_total{result="unavailable"}`)。その道が負荷の下で開くか — 受け付けた注文(振込案内まで進んだもの)が回ごとに在庫以下かを
  閾値にする。在庫不足の拒否(400「재고가 부족해 …」)は期待した結果なので失敗に数えない。
- **一回**(`ROUNDS`、既定 3): 準備(カート情報 → カート追加 → チェックアウト)は回の前に、開始時刻に全 VU が一緒に注文 → 注文詳細 →
  銀行振込案内、`HOLD_SECONDS`(20)後に一緒に振込取消 · 行の削除、`ROUND_GAP_SECONDS`(10)後に次の回。解放時刻の後に受け付けたものは
  「遅れ」— 前の客が戻した在庫なので売り越しではない。
- **在庫はホストで合わせる**: `./ops/53-load-k6.sh stock set <数> [商品 id]` — SKU が一つの商品(なければ選ぶ)の全サイズの数量を `<数>` に、
  元の値は `~/.ecommerce-msa/stock/<id>.saved`(0700)に、キャッシュを消して実行行を教える。実習クラスタのみ。途中で切れた回の振込待ちが
  残っていれば残数がその分少ない — `RELEASE_HELD=1` でその商品の生きている仮押さえを解放する。
- **読み方**: report が回ごとに「받아짐 N = 재고 · ← 초과 판매 k · (덜 팔림 k)」と書く。売り越しや売れ残りがあれば、その時の
  `order_stock_hold_total{result="unavailable"}` の増加 · catalog のロック待ち(「재고 예약 거절」· 期限切れのログ)を見る。
- 偽サーバー(在庫をロックせずに数えるもの)で試した: ロックするサーバーは受け付け 19 · 20(在庫 20、解放後の 4 件は遅れ)、ロックしないサーバーは
  22 · 21 → 閾値を超えた(exit 99)。

```bash
./ops/53-load-k6.sh stock set 20                                    # ホストで — 実行行を教える
CONTENTION_PRODUCT=<id> STOCK=20 USERS=50 ./ops/53-load-k6.sh contention   # 負荷 VM で
./ops/53-load-k6.sh stock restore <id>                              # 必ず戻す
```

### 2.4 注文履歴が大きい状態 — `ops/54-bulk-orders.sh`

order · contention は注文表がほぼ空のまま計測した。デモユーザー(ops/48)ごとに**終わった注文**を積み、注文 · 明細 · 配送先が数百万行の
状態を作る(`ops/tools/generate-demo-orders.py` — psql スクリプトを出し、ops/54 が PostgreSQL Pod に流し込む)。

- 作るもの: 注文(購入確定 62% · 配達完了 12% · 取消 12% · 返金 6% · 決済完了 · 処理中 · 発送)、配送先のコピー(V25 — 注文が指す)、
  明細 1 〜 3 行(商品 id は ops/44 の生成範囲 — `PRODUCTS` · `PRODUCT_ID_OFFSET`)。振込待ち · 決済前は作らない(振込待ちの上限
  3 件 · 在庫の仮押さえに掛かる)。決済 · 配送 · クーポン · 在庫 · 読みモデル(saga-projection)· アウトボックスには何も書かない。
- id は予約範囲(注文 · 配送先 8,000,000,000 〜、明細はその × 4 〜)、`tracking_id` は `demo-<注文 id>` — purge は範囲**かつ**その接頭辞だけを消す。
  客ごとに注文 id の順 = 時間の順(自分の注文一覧は注文 id の降順)。再実行しても同じ(束ごとにシード固定 · ON CONFLICT)。
- **実習クラスタでのみ** — 偽の注文が本番の売上 · 注文の集計を汚す(ops/48 は本番デモにも使うが、これは拒否する)。
- 実測(ローカル PG16 コンテナ): 注文 20 万 · 明細 40 万で 46 秒、209MB(注文あたり約 1,100B)。既定(客 10 万 × 20 = 注文 200 万)なら約 2.2GB。
- 🐛 この生成器で初めて見えたもの: **注文明細の `order_id` にインデックスがなかった** — 注文詳細の明細の読み取りが Parallel Seq Scan 27ms(明細 40 万、
  明細数に比例)、注文 2 万件の purge が 9 分 20 秒(消した注文ごとに外部キーの検査が明細表全体を走査した — catalog V22 と同じ欠陥)。
  order V28 がインデックスを足し、`ForeignKeyIndexMigrationTest`(order)がインデックスのない外部キーを防ぐ。

```bash
USERS=100000 ./ops/48-bulk-users.sh load                               # デモユーザー(なければ)
USERS=100000 ORDERS_PER_USER=20 PRODUCTS=10000000 ./ops/54-bulk-orders.sh load   # 注文 200 万
./ops/53-load-k6.sh order                                              # 負荷 VM で — 同じ条件で前後
USERS=100000 ORDERS_PER_USER=20 ./ops/54-bulk-orders.sh purge          # 終わったら
```

### 2.5 データの形 — 偏り · 長い名前(`SKEW` · `LONG_NAMES`)

生成器の既定の分布は最大の大分類が約 13%(1,000 万なら ~130 万)、名前は 40 字前後だ。実際の店は一つのカテゴリに集中したり名前が長かったり
する — そのとき先に折れる所(そのカテゴリの件数 · フィルターメニュー · 深いページ、トライグラム GIN · 一覧応答の大きさ)を見るために形を変える。

- `SKEW=0.5` — 商品の半分を一つの大分類に(既定は重みが最大のもの = books、`SKEW_CATEGORY=fashion` のように選ぶ)。0.5 ならそのカテゴリが
  約 56%(残り半分の分け前まで)。
- `LONG_NAMES=1` — 名前に修飾語 8 〜 12 個を足して 100 〜 180 字(name · slug 255 以内)。前の部分(ブランド · 形容詞 · 名詞 · モデル)はそのままで、
  browse の名前検索語が引き続き合う。
- **既定は以前と同じ商品だ** — 続きの投入(`--resume`)は束ごとに同じシードで作る。オプションを渡さなければ乱数を余分に使わない
  (`CatalogGeneratorShapeTest` が既定 3,000 件の名前 · カテゴリの指紋を固定する)。続けるときは同じ値を渡す — 違えば前後の束の形が変わる。
- 同じ商品数の既定の形の回と比べる(偏りは別のデータなので既存の 1,000 万に続けず、purge の後に新しく)。

```bash
PRODUCTS=10000000 ./ops/44-bulk-catalog.sh purge
PRODUCTS=10000000 SKEW=0.5 ./ops/44-bulk-catalog.sh load            # 一つのカテゴリに ~560 万
PRODUCTS=10000000 RATE=50 ./ops/53-load-k6.sh browse                 # 負荷 VM で — 既定の形の回と同じ条件
```

### 2.6 客の IP 複数 · 負荷 VM 複数 — `CLIENT_IPS` · `SPLIT`

ゲートウェイの流入制限のキーはログインユーザー → `CF-Connecting-IP` → ソケットのアドレスだ(`CustomUserKeyResolver`)。本番は Cloudflare のエッジが
`CF-Connecting-IP` を実際の客の IP で上書きするが、実習クラスタにはエッジがなく**すべての要求が Traefik Pod の IP 一つに見える** — 負荷 VM を
増やしてもゲートウェイにとっては客一人だ(だからこれまで `limits load` で制限を上げる必要があった)。

- `CLIENT_IPS=N` — VU ごとにテスト用の帯域(198.18.0.0/15、RFC 2544)のアドレスを `CF-Connecting-IP` に載せる。実習で本番と同じく客ごとにバケットが
  できるので、**制限を上げずに**既定の制限(IP あたり毎秒 20 · バースト 40)が客の分布でどう働くかを測る。このとき開始前の制限の確認
  (`limitsRaisedOrFail`)は飛ばす — 既定の制限そのままが目的だ。本番ではエッジが上書きして何も起きない(ops/53 は本番アドレスを拒否する)。
- `SPLIT=i/n` — 負荷 VM 一台の CPU が足りないとき。全体の `RATE` を n で割り VM ごとに `RATE/n`、デモアカウント(`ID_OFFSET + (i−1) × USERS`)·
  客の IP(`(i−1) × CLIENT_IPS` から)を重ねず、`START_AT=<UTC 時刻>` に一緒に始める。`STAGES` とは一緒に使わない。
- 合わせる: 他の VM の結果フォルダをこの機械の `OUT` の下にコピーして `./ops/53-load-k6.sh report merge <フォルダ> <フォルダ>` — 要求 · エラーの数は足し、
  失敗率は要求数で重み付け、**百分位は要約から合わせられない**ので VM のうち最も悪い値を書く(正確な合わせた百分位は `PROM_RW` で Prometheus から)。

```bash
CLIENT_IPS=500 RATE=50 PRODUCTS=10000000 ./ops/53-load-k6.sh browse        # 制限は既定のまま(limits default)
# 負荷 VM 二台 — 同じ時刻に
SPLIT=1/2 RATE=200 START_AT=2026-10-21T01:00:00Z CLIENT_IPS=500 ./ops/53-load-k6.sh browse   # VM 1
SPLIT=2/2 RATE=200 START_AT=2026-10-21T01:00:00Z CLIENT_IPS=500 ./ops/53-load-k6.sh browse   # VM 2
./ops/53-load-k6.sh report merge browse-…(VM 1) browse-…(VM 2)
```

### 2.7 Elasticsearch 検索 — `search es`

これまで一覧 · 検索はすべて PostgreSQL だった(`SEARCH_ENGINE=postgres`)。ES はデモのインフラにあるが(k8s/90 · デモのインフラの ES 上書き、
ヒープ 3g)エンジンは二つで決まる — `search.engine=es`(ES がこのデプロイにあるか、ConfigMap)とフラグ `catalog.search-engine`(検索語ごとに ES へ送る比率、
k8s/15 は 0%、docs/74)。

- `./ops/53-load-k6.sh search es` — 実習クラスタのみ。ES が起きているかを見て catalog に `SEARCH_ENGINE=es` を渡し、フラグファイルを切る
  (`FEATURE_FLAGS_FILE` が空ならコードの既定 = ES があれば ES = 100%)。ConfigMap は触らない。ES Pod の中で索引(`product-alias`)の
  文書数を数え、空なら再索引を案内する — 管理者アカウントで `POST /catalog-service/api/products/sync`(docs/13 §3、`ops/03` の 1 〜 4 段階 —
  そのスクリプトの `RUN_K8S_PATCH` は `kubectl patch configmap` なので使わない)。
- `search default` — 戻す。`SEARCH_ENGINE` は消して ConfigMap の値に、`FEATURE_FLAGS_FILE` は**消さずに**マニフェストの値で書き直す
  (マニフェストに直接書かれた値なので、消すとフラグが永久に切れる — `LoadK6ScriptTest` が k8s/41 の値と比べる)。
- ES は**検索語のある検索にだけ**使われる(`SearchEngineSelector` — 検索語がなければ PostgreSQL)。browse では `name_search` だけが変わるので
  `NAME_SEARCH` を上げる。負荷 VM には kubectl がないので `ENGINE=es` で回の記録にエンジンを書く。
- 1,000 万商品の索引は重い(nested を含む文書が数千万 — docs/19 §5.1)。まず 100 万で PostgreSQL の回と比べる。

```bash
./ops/53-load-k6.sh search es                                              # ホストで
ENGINE=es NAME_SEARCH=0.5 PRODUCTS=1000000 RATE=50 ./ops/53-load-k6.sh browse   # 負荷 VM で
ENGINE=postgres NAME_SEARCH=0.5 PRODUCTS=1000000 RATE=50 ./ops/53-load-k6.sh browse   # 同じ条件(search default の後)
./ops/53-load-k6.sh search default                                         # 必ず戻す
```

### 2.8 接続を数分握った照会 — 1,000 万の広げ · フィルター検索 (2026-10-20)

| 回次 | 条件 | 失敗 | 何が |
|---|---|---|---|
| `120709Z` | 1,000 万 · 到着率 50 · `SPREAD=1` | 10.33% | 開始 2 分と最高段階の終わり(初回充填の 9 分後)にプール 15 本が埋まり待ち 60 〜 70 · 接続待ち 5 秒(`acqMs` 5,000) |
| `132102Z` | 1,000 万 · 到着率 10 · `SPREAD=1 FILTER_SEARCH=1` | 95.04% | 最初から最後までプールが埋まった — フィルター検索(EXISTS)の照会 75 〜 195 秒 |
| `133811Z` | 1,000 万 · `mixed` 到着率 50 · レビュー毎秒 1 | 2.94% | 最初の 1 分だけプールが埋まった(キャッシュが空の 1 ページ目のフィルターメニュー) — その後は失敗 0 |

遅い照会のログ(`log_min_duration_statement = 1s`)の上位は **フィルター検索の EXISTS 照会 75 〜 195 秒**(一覧 · 件数、13:25 〜 13:31 — `132102Z`)と **フィルターメニューのサイズ DISTINCT 76 秒**(240 万商品のカテゴリの SKU × サイズをすべて結合)だった。原因は二つ。

1. **時間上限がなかった。** ゲートウェイは 10 秒で諦めるが、catalog の Tomcat スレッドと DB 接続は照会が終わるまで縛られた。Pod ごとに 5 本しかないプールで数本がこうして縛られるだけで、残りのリクエストは接続待ちの上限(5 秒)の末に失敗する — だから home · banners まで一緒に 5xx だった(仕切りがない)。
2. **フィルターメニューがリクエストの中で計算されていた。** キャッシュ(8 〜 10 分)が空か満了すると、1 ページ目の検索が 1 分を超える DISTINCT を直接回した。メニューは検索結果のキャッシュ(`search_cache`、60 分)にも入っていた。`120709Z` の二度目の崩れ(21:16)は 21:07 の初回充填の 9 分後 — その満了だ。

直したもの:
- **検索照会の時間上限** — `SearchService.searchProducts` のトランザクション時間上限 `catalog.search.query-timeout-seconds`(既定 5 秒、環境変数 `CATALOG_SEARCH_QUERY_TIMEOUT_SECONDS`)。超えると PostgreSQL で取り消され(接続はすぐ戻る)503 になる(`SearchController.isQueryTimeout` — SQLSTATE 57014 まで見る)。高い検索だけが失敗し、残りは生きる。
- **フィルターメニューはリクエストの外で** — `SearchFilterFacets.attach` が結果キャッシュの外でメニューを付ける。キャッシュ(`FacetEntry` — 値 + 計算時刻、24 時間)を読み、なければ、または 10 分(`catalog.facets.refresh-after`)過ぎていれば専用の実行器(`catalog.facets.threads`、既定 1 — Pod ごとにメニュー照会は接続 1 本まで)に任せる。リクエストは `catalog.facets.wait`(既定 1.5 秒)までしか待たず、終わらなければそのメニューだけ空で返る(次のリクエストが受け取る)。古い値はそのまま返しつつ裏で計算し直す。メニュー照会そのものの上限は `catalog.facets.query-timeout-seconds`(既定 600 秒 — `FacetQueries`)。
- 確認(`SearchFacetsTimeoutIntegrationTest`、実 PostgreSQL · Redis — 表をロックして終わらない照会を作る): 検索の 503 が 3 秒 · ロック待ちの照会 0 · 解けたら 200、メニュー照会は上限で取り消し、メニュー計算に 15 秒かかっても 1 ページ目は 1.3 秒で 200(そのメニューだけ空)· 終われば次のリクエストが Redis から受け取る。元に戻すと(上限二つ · 503 · 待ち · 付け)すべて失敗する。

直した後(同じ条件、catalog イメージだけ新しく — 測定器のコミット列は負荷 VM のチェックアウトなので `b2ebf3d0` のまま):

| 回次 | 条件 | 失敗 | 何が |
|---|---|---|---|
| `152705Z` | 1,000 万 · 到着率 50 · `SPREAD=1` | **0.01%**(10.33 · 0.72%) | 接続待ちはずっと 0 · 取得 0 〜 2ms、p95 26ms。最初の 1 分の検索 p95 1.7 秒 = メニュー待ちの上限(1.5 秒)に掛かりメニューだけ空の 1 ページ目、5xx 4 件は名前検索の 5 秒上限 |
| `145932Z` · `153851Z` | 1,000 万 · 到着率 10 · `SPREAD=1 FILTER_SEARCH=1` | **17.70 · 21.48%**(95.04%) | 照会が数分ぶら下がることはない(接続を握る時間は平均 ~1 秒)。それでもフィルター検索(件数 + 一覧 1 〜 4 秒)がプール 15 本を常に埋め、待ち 30 〜 46 · 取得 2 〜 3.5 秒 — product_cold の最大 5,033ms(= 接続待ちの上限 5 秒)、home · banners まで 5xx |

3. **仕切りがなかった。** 時間上限は照会一件の長さを切るだけで、高い検索が **いくつ同時に** 接続を握るかは止めない。そこで **検索の隔壁**(`SearchBulkhead`)を足した — Pod ごとに DB を使う検索は同時に `catalog.search.bulkhead.max-concurrent`(既定 3)、そのうち価格 · 色 · サイズのフィルター検索は `…max-concurrent-filtered`(既定 2)。席は `…wait`(既定 200ms)までしか待たず、得られなければ接続に触れずに 503 · `Retry-After: 2`。プール(5)の残り二本は home · banners · 商品側の分として常に残り、フィルターなしの検索は一席を常に使える。席はキャッシュを見た **後**、トランザクション(= 接続)を開く **前** に得る — `searchProducts` は `NOT_SUPPORTED` で、時間上限のトランザクションは隔壁の中の `TransactionTemplate` が開く。キャッシュに当たる検索は席を使わず、同じ検索の同時リクエストは単一計算(`sync = true`)が一つにまとめた後なので一席だ。指標 `catalog_search_bulkhead_rejected_total{limit="all|filtered"}`。
- 確認: `SearchBulkheadTest`(フィルター 2 · 全体 3 · 拒否はトランザクションを開かない · 失敗しても席を返す)、`SearchFacetsTimeoutIntegrationTest`(実 PostgreSQL — 表をロックしてフィルター検索 8 件を同時に: DB で待つのは 2 件、6 件はすぐ 503 · `Retry-After`、その間ほかのリクエストは 1 秒以内に接続を得る)。隔壁を無効にすると(席 1000)三つとも失敗する(DB に入った検索 3 · 拒否なし)。
- 測定で 503 は失敗として数える — これからはフィルター検索が集中すると **フィルター検索だけ** が 503 で、home · banners · 商品は生きているはずだ(エンドポイント別の 5xx で見る)。

残り: フィルター検索そのもの(価格 · サイズ · 色の EXISTS + 件数)は 1,000 万で 1 〜 4 秒。件数の上限(例:「1,000 件以上」 — `count(*) from (… limit 1001)`)と照会の形は次の段階。同じ条件で測り直す。

> 🕰️ 件数は上限ではなく**そもそも数えない**形で終わった — 2026-10-25 にフィルター検索から、10-26 からはどの検索も 1 ページ + 1(下の「本番(2026-10-25)」、本番 `61f546a8b125` · `d837605d7902`)。まれな価格帯での一覧の走査(照会の形)はまだ判断待ち([docs/85 §8](85-release-deploy-runbook.md))。

**8 時間の長時間実行**(`mixed-20261020T162922Z`、隔壁イメージ · 1,000 万 · 広げ · 到着率 40 · レビュー毎秒 1、`STAGES=5m:40,8h:40,2m:0`): リクエスト 607 万(毎秒 207.7)· 失敗 **0.25%** · home p95 19ms · product_cold 37 · レビュー書き込み 98。メモリは増え続けなかった(catalog 640Mi 前後 / 上限 1Gi)。閾値を超えたのは **検索 p95 1,513ms**(基準 1,200)だけ。

- **検索 p95 1.5 秒 = メニュー待ちの上限** — 🐛 フィルターメニューのキャッシュ四つ(brands · colors · sizes · details)が `RedisCacheConfig` の設定マップになく **既定 10 分**(散らして 8 〜 10 分)だった。この節の「キャッシュ 24 時間」は書いてあっただけだった。再計算の時刻(10 分)が来る前に値が Redis から消え、カテゴリごとに 8 〜 10 分に一度、1 ページ目がメニュー計算を 1.5 秒待って空のメニューで返った。キュー満杯のログ · 計算失敗は 0 — 先に `152705Z` 終わりの 1.7 秒を「再計算がキューに集中したため」と見たのは誤りで、同じ原因(満了)だった。今は `FACETS_TTL` 24 時間(散らし 20%)— `RedisCacheResilienceTest.facetCachesOutliveTheirRefresh`(戻すと失敗)。
- **測定器**: `deepSearchPath` が `includeFilters` を省き、サーバー既定(true)で深いページもメニューを付けて待っていた — 画面(`browse.jsx`)は 2 ページ目から `false`。今は `includeFilters=false`(LoadK6ScriptTest)。以前の回次の search_deep の応答時間はメニュー待ちを含む。
- **5xx 15,191 の内訳**: 隔壁の拒否(`limit="all"`)4,693 · フィルター 0 — 深いページ(広げ 1,000 ページの OFFSET)と名前検索。残り約 10,500 のうち **catalog Pod 一つの JVM クラッシュ**(17:47:56 UTC、`SIGSEGV` · `LinkResolver::runtime_resolve_virtual_method`、Temurin 17.0.20.1、終了コード 134)の間の分は多くて 4,000 ほど — Pod が抜けたのは 1 分余りだった(下のタイムライン)。それ以外の約 6,000 はまだ原因が分からない(次の回次でゲートウェイの 5xx を時間帯別に見る)。クラッシュ記録(`/app/hs_err_pid7.log`)はコンテナと一緒に消えた。
- **user-service の Pod 一つが CPU 上限(1000m)を使い切った** — スレッド一覧で `C2 CompilerThread0` の CPU が 29,893 秒 / Pod の寿命 31,121 秒(96%)、一つのメソッド(`FirstMatchingCompositeObservationHandler::onEvent`)をコンパイル中だった。JIT コンパイラが終わらない場合だ — 81 分後の二度目のスレッド一覧でも同じコンパイル番号(27495)で、その間 CPU を 4,855 秒さらに使った(確認)。他の二つの Pod は 3m。

そこで直したもの(2026-10-21):

- **JVM のクラッシュ記録が残る**(B-97): イメージが `-XX:ErrorFile=/var/log/jvm/hs_err_pid%p.log -XX:-CreateCoredumpOnCrash`、Java の Deployment 13 個はその経路に `emptyDir`(64Mi)— コンテナが再起動しても Pod が生きている間は残る。ログ(Loki)に送らない理由: 記録にレジスタ付近のメモリ内容(トークン · メールの断片)が入り得る。コアダンプ(ヒープ全体)は作らない。取り出し: `kubectl -n ecommerce exec <Pod> -- ls /var/log/jvm` → `kubectl -n ecommerce cp <Pod>:/var/log/jvm/hs_err_pid7.log ./hs_err.log`(Pod を消すと消える — 消す前に)。`RuntimeImageHeapTest` が実際の JVM を SIGSEGV で落とし、記録がそのディレクトリにできてコアがないことを確かめる。
- **JRE の版を固定**(B-98): `ops/Dockerfile.runtime` の `eclipse-temurin:17.0.20.1_1-jre-jammy@sha256:b3054a20…`(マルチアーキテクチャのダイジェスト)一か所 — ops/19 · ops/13 はその行を読み、E2E の既定値も同じ。この夜の JVM をそのまま固定した(測定がつながるように)。版を変えること(17.0.20_8 へ戻す · JDK 21)は別に決める。
- **ゲートウェイの再試行**(B-99、`RouteRetryTest`): WebSocket 以外のすべてのルートの最後(サーキットブレーカーの内側)に Retry — 接続失敗(`ConnectException` · `NoRouteToHostException`)だけ、GET だけ、別インスタンスへ 2 回まで。応答ステータス(5xx · 隔壁 503)は送り直さない(Retry の既定は 5xx を送り直す — `series` · `statuses` を空にした)。接続時間の上限 2 秒(`GATEWAY_CONNECT_TIMEOUT_MS`、既定 45 秒では消えた Pod の IP でサーキットブレーカーの 10 秒を先に使い切る)。確認: インスタンス二つ(一つは閉じたポート)に GET 10 回がすべて 200 · 503 は 6 回のリクエストにバックエンドも 6 回 · POST は閉じた側の分がそのまま失敗 — 戻すと(再試行を外す · series を消す · POST を足す)それぞれ失敗。
- クラッシュ時刻(02:47:56 KST)の catalog タイムライン: Pod 数 3 → 2 は 02:48:10 〜 02:48:40、catalog が処理したリクエストは毎秒 ~200 のまま — 失敗は catalog に届く前(ゲートウェイ)だった。再起動した Pod の暖機(02:49:10 〜 02:50:00)に接続待ち 5 〜 11 · home p95 ~350ms。

**二晩目**(2026-10-21、同じ mixed 8 時間 · 新イメージ): 5 時間 40 分で Java Pod 25 個の C2 コンパイラの CPU は Pod の年齢の 0.2 〜 0.5%(停止なし)。代わりに **gateway Pod 一つの JVM が 14:20:09 KST に終わった**(起動 2 時間 22 分後)— 今回は記録が残った(`/var/log/jvm/hs_err_pid7.log`、725KB):

- `SIGILL`(`ILL_ILLOPN`)— C2 がコンパイルした `org.springframework.util.MimeTypeUtils.parseMimeType` の中、Netty のイベントループ(`reactor-http-epoll-1`、リクエストヘッダーの読み取り)。x86 で C2 は「来ない」と見た場所に `ud2` を置き、それを実行するとちょうどこのシグナルになる — コンパイラがコードを誤って作った場合と見るのが最もありそう。
- **終了コードは 1**(134 ではない)— `-XX:-CreateCoredumpOnCrash` だと JVM は abort の代わりに 1 で終わる。判定は「終了コード 1 + `/var/log/jvm` に `hs_err_pid*.log`」。
- 二晩の JVM 障害三つ(catalog SIGSEGV 呼び出し解決 · user C2 コンパイル停止 · gateway SIGILL C2 コード)はサービスもメソッドも違うが、**版一つ(17.0.20.1)· JIT 領域** が同じ。同じ夜、JVM でない Pod(PostgreSQL · Redis · Kafka · Traefik)は再起動 0、ホストのカーネルログに MCE なし(ただし ECC のないメモリはログを残さない)。
- 本番(`b7c5053`、10-10 ビルド)も **すでに 17.0.20.1**(`java -version`、2026-10-21)— Docker Hub の `17-jre-jammy` の更新時刻(10-17)はタグを再プッシュした時刻で、版が入った日と読んだのは誤りだった。なので B-98 の固定は本番と同じ版(次のデプロイで版は変わらない)。
- 次: 実習だけ直前のパッチ `17.0.20_8`(`JRE_IMAGE=eclipse-temurin:17.0.20_8-jre-jammy@sha256:e85989f3…` でビルド — リポジトリはそのまま)で同じ条件を一晩二晩回して突き合わせる。17.0.20.1 は Oracle の案内で JDK 17 のセキュリティベースライン(8 月 18 日)とされているので、戻す決定はその結果で行う。
- **訂正(2026-10-21 夜)— JVM の版より実習ホストのメモリが先(memtest 待ち)**: VM の pstore(`/var/lib/systemd/pstore`)に **カーネルパニックが 5 日で 4 回、VM 3 台** に残っていた — agent2 10-17 `nft_chain_validate`(読んだポインタ `ffffffff809fa660` が同じモジュールのアドレスと見られる `ffffffffc09fa660` と **1 ビット(30 番)だけ違う**)· server-node 10-18 `xas_split` · agent1 10-19 `blk_mq_get_tag` · agent2 10-21 `rb_erase`(18:44 の `guest-reset` · `kernel.panic=10`)。ホストの Chrome も 10-18 · 10-21 に segfault。カーネルの版二つ · 無関係な領域四つ · ホストのプログラム · JVM 三つをまとめて説明するのはメモリのビットエラーだ。ホストは 32GB デュアルランク 4 枚を 3200MT/s で(Ryzen 5000 の 4 枚 · デュアルランクの公式サポートは 2666)、1 枚(`DIMM_B2`)だけ部品番号が違い、障害はメモリをほぼ使い切る長時間実行にだけ(111 / 125Gi · スワップ満杯)。なので 17.0.20_8 の比較は取りやめ、版の固定(17.0.20.1 = 本番)はそのまま。次: メモリを 2666 に下げて memtest86+ → エラー 0 なら長時間実行を再開(帯域が減るのでベースラインを取り直す)。10-17 以降の回次のクラッシュ · 再起動区間の失敗は環境のせい。
- ⚠️ 本番で `kubectl exec … java -version` は `Picked up JAVA_TOOL_OPTIONS` の行にストアのパスワードをそのまま出す(次のデプロイで止まる)。それまでは `… -- sh -c 'java -version 2>&1 | grep -v JAVA_TOOL_OPTIONS'`。
  🕰️ 2026-10-24 のまとめリリースで止まり(ストアのパスワードは環境変数 `JAVAX_NET_SSL_*_STORE_PASSWORD` — B-83)、露出した値は 2026-10-25 に替えた(ops/59、docs/57 §16)。

**二晩目の失敗 4.64% — 隔壁の席が死んだ DB 接続に縛られた**(mixed `030018Z`、5xx 28.2 万のうち search 12.6 万 · search_deep 12.7 万 · name_search 2.6 万、p95 205 〜 214ms = 隔壁の待ち 0.2 秒): 終了後のアイドル中も catalog の 3 Pod すべてで隔壁内のスレッドが **ちょうど 3**(席 3/3)、スレッドダンプでは 3 つとも同じ場所だった — 検索の件数カウント(`SearchService.search` → `fetchOne`)の PostgreSQL ソケット読み取り(`SSLSocketInputRecord.read` ← `PGStream.receiveChar`)、状態 RUNNABLE(`Net.poll`)。ES は 0%(フラグ es 0 · postgres 100)、Redis はコマンド上限 1 秒なので外れる。
- 原因: 照会の時間上限(5 秒)は PgJDBC が取り消し要求を **新しい接続で** 送るもので、照会を送った接続の相手が消えていると(VM のパニック · 再起動 — RST が来ない)答えが返らず、読み取りは起きない。データソースにソケット上限がなかった。その接続がいつ死んだかは残っていない(リーク検知ログ 0 — 数時間分のログは kubelet がすでにローテートした)— 同じ夜の agent2 のパニック · ホストメモリの件と合う。以降 DB を使う検索はすべて 0.2 秒後に 503、プール(5)にも 2 つしか残らず home · banners · 商品も数百件 5xx。
- 修正(2026-10-21): ① 検索トランザクションの接続にソケット読み取り上限 = 照会上限 + `catalog.search.network-timeout-grace`(5 秒 — 合計 10 秒、`SearchBulkhead`、`Connection.setNetworkTimeout`。プールに戻ると Hikari が元に戻す)。超えると PgJDBC がその接続を捨て(08006)Hikari がプールから外し、検索は 503 · ログ「검색 연결 소켓 읽기 시간 초과」。捨てた接続のロールバック失敗が元の原因を覆って 500 になっていたのも防いだ。② 両データソースに最後の安全網 `socketTimeout` 900 秒(`DB_SOCKET_TIMEOUT_SECONDS` — 最長の正常な照会、フィルターメニュー 600 秒より長く)。確認: `SearchDeadConnectionIntegrationTest` — 実 PostgreSQL の前の TCP 中継が照会の途中でその接続のバイトを捨てる(閉じない、取り消しは新しい接続で届く)→ 4 秒で 503 · 席 1 なのに次の検索は 200(修正を外すと 25 秒以内に終わらない)。
- 実習での再確認: `kubectl logs … --tail=-1 | grep -c '검색 연결 소켓 읽기 시간 초과'` とアイドル中のスレッドダンプ(隔壁内 0)。

**三晩目(メモリ 2666 の初日)— 失敗 0.27%・事件なし、残る塊はフィルターメニューの 3 ポッド同時更新**(mixed `150403Z`、8 時間で初めて閾値を通過、p95 41ms): 再起動・カーネルパニック・segfault 0。5xx 1.67 万のうち 9,115 は開始 30 分の空キャッシュの検索(隔壁 503 — 想定どおり)、次の塊が 15:30:45Z の 1 分 — ゲートウェイの `/fallback` 503 1,472(`catalog-service` ルート、ゲートウェイ 1 ポッドの catalog の席 25 が 0)。その瞬間 catalog の 3 ポッドの最長リクエストがそろって 6.1 〜 6.2 秒、GC・CPU・隔壁は平常だった。
- 原因: PostgreSQL の遅い照会ログ — 同じフィルターメニューの照会(ブランド `select distinct b.brand … category_id = 3` 22 秒・色 7 秒・サイズ 11 秒)が **3 つのバックエンドで同じパラメータ・同じ瞬間に** 終わっていた。メニューの値は Redis に計算時刻と一緒にあり、10 分(`refresh-after`)が過ぎた瞬間を全ポッドが同時に見て、ポッドごとに自分の実行器で同じ 1,000 万行の走査を流した — 3 つが同時に回る間 DB が遅くなり home の照会まで 6 秒。
- 修正(2026-10-22): メニューの計算はクラスタで一つのポッドだけ(`FacetRefreshClaim` — Redis `SET NX PX`、期限 = メニュー照会の上限 600 秒 + 1 分、自分のトークンだけ解放)。担当できなかったポッドは古い値をそのまま(なければメニューなし)返し、担当した直後にキャッシュがすでに新しければやり直さない。Redis に届かなければ従来どおりそのポッドで。`SearchFilterFacetsClaimTest`(ポッド二つがキャッシュ・担当を共有 — 古い・ないメニューともに照会は一度。担当を飛ばす・再確認を外す・解放しないとそれぞれ失敗)。
- 確認(2026-10-23、capacity-steps `001615Z` — 遅い照会をパラメータ付きで): 10 分ごとにカテゴリごとに一回ずつ、同じカテゴリが重なったことはない。同じ瞬間に終わる照会三つは別々のカテゴリを Pod が分担したもの(§5)。
- 一緒に見えたこと: 観測 VM のディスクが Jaeger(13G)で埋まり 05:36 KST から指標が途切れた(実習だけトレース保管 24 時間)。今日直したソケット上限は今夜は出番がなかった(0 件、アイドル中の隔壁内 0)。

**JDK 21 の夜(2026-11-28 〜 29、Temurin 21.0.13 · イメージ `c0fdfb200737`)— 失敗 0.0003% · 再起動 0 · クラッシュ記録 0 · C2 暴走なし**(`soak-20261128T154520Z`、三晩目と同じ条件 — mixed · 1,000 万 · 広げ · 到着率 40 · レビュー毎秒 1 · 8 時間): 反復 119 万 · リクエスト 607 万 · 5xx 19(home 9 · banners 4 · search_deep 3 · search 2 · product_cold 1、4xx 0)· 送れなかった反復 15 · 最大 VU 60、p95 13ms · p99 20ms · 最大 2.06 秒(レビュー書き込み p95 43ms)。
- イメージは三晩目と 1 か月違う(メニュー担当 · メニューキャッシュ 6 時間 · 事前充填 · 一覧応答の縮小 …)。失敗 0.27% → 0.0003% · p95 41 → 13ms の大半はアプリの修正で、**JDK だけの効果とは読まない**。この夜が答えたのは「JDK 21 で 8 時間もつか」である。
- 再起動 · `OOMKilled` 0、`/var/log/jvm` の hs_err 0(gateway の Pod 数が 2 ↔ 3 に変わったのは HPA)。JDK 17 最初の二晩の SIGSEGV(catalog)· SIGILL(gateway)はメモリ 2666 以後の三晩目から既に 0 — ホストメモリと訂正したことと合う。
- C2: Pod ごとのコンパイラスレッド CPU は最後の 4 時間で 1 時間あたり 0.2 〜 1.4 秒(catalog 0.9 〜 1.1 · user 1.4 · gateway 0.7 〜 0.8)— 1 コアの 0.04% 未満。10-21 の user-service で C2 コンパイル一つが 10 時間上限を使い切った形(17.0.20.1)はない。遅れて起動した gateway Pod(3 時間)だけ 1 時間 5 〜 8 秒 — 暖機中。
- GC(Serial、初期ヒープ = 最大 — catalog 494M · gateway · user 371M): Full GC は起動 30 分以内の Metadata · CodeCache 閾値が Pod ごとに 6 〜 8 回(各 0.05 〜 0.3 秒)、その後の 8 時間は catalog Pod ごとに 1 〜 2 回 · user 1 回 · gateway 0 回(すべて CodeCache 閾値、最長 0.41 秒)。GC 負担 0.1% 未満。Prometheus の「GC 後ヒープ」は catalog 0.29 → 0.83 · gateway 0.32 → 0.71 と上がったが **リークではない** — catalog `lmqv8` の 23:28 の Full GC が 443M → 92M(16:39 の 75M とほぼ同じ): Full GC なしで old 領域に溜まったゴミである。リークは young GC 後の値ではなく GC ログの Full GC 後の値で判定する。スレッド数 · non-heap も平ら。
- 次: JDK 25 は GC 試験としてのみ(2026-11-28 決定)· 本番 JDK 21 の 1 日後の再起動 · Full GC 確認(docs/85 §0)。

⚠️ ログを数えるとき `kubectl logs -l <セレクター>` は Pod ごとに **最後の 10 行だけ** を読む — `--tail=-1` を付ける(2026-10-20: 「검색 질의 시간 초과」3 · 'Connection is not available' 0 はこのため信用できなかった)。

**本番(2026-10-25) — フィルター検索の件数が 42 秒、価格フィルターが常に 503**: `/browse?category=16&price=4_` が「読み込めませんでした」。本番 DB の商品が **200 万**(カテゴリ 16 に 55,395 · SKU 340 万 · サイズ行 600 万 — デモデータ)で、「本番の商品数なら 1 秒以内」という前提が合っていなかった。下限 1 · 4 とも 5.3 秒で 503(ログ 57014 · 「検索照会の時間超過」)。同じ形の `EXPLAIN ANALYZE`: 一覧ではなく**件数**がカテゴリの商品ごとに EXISTS(sku → サイズのインデックス照会)を 55,395 回回して 42.9 秒(1 回 2.3ms、ランダム読み 11 万ブロック)。一覧の 10 件は合うものが見つかり次第止まるので速い。
- 修正: SKU 条件(価格 · 色 · サイズ)があれば件数を最後まで数えず、1 ページ + 1 件を取る — まだあれば `totalProducts` = 受け取った数 + 1、最後のページは正確な数。画面はこの数を表示せず、無限スクロールの「まだあるか」(browse.jsx `nextPageParam`: 受け取った数 < total)にだけ使う — 画面はそのまま。フィルターがなければ従来どおり正確に(インデックスだけの件数)。`SearchSkuFilterScaleTest`(7 万件のカテゴリ — 1 ページ 11 · 2 ページ 21 · 最後 70,000 · 越えたページ 70,000、従来どおり数えると 70,000 で失敗)。
- 限界: 合うものがごく少ない条件(カテゴリの大半より高い下限など)は一覧もカテゴリを最後まで走査する — 上限 5 秒 → 503 のまま。商品ごとに画面価格の範囲を前もって持つ列(企画展 · 常時割引が変わるときに更新)が次の段階。
- 同じ日のデプロイ後: 価格欄が「4 ~ 0」(上限欄のスピナーを押すと空欄が 0 になる)だと下限を 1 ずつ上げても常に 503 — 上の限界の最悪の場合(合うものが 0)。下限 > 上限 · 負の上限は DB に聞かず 0 件(`SearchService.emptyPriceRange`、`SearchServiceUnitTest`)— 画面は「条件に合う商品はありません」。
- 同じ日: サブカテゴリ(lab equipment — 商品 6,073 件)だけの検索も常に 503(5.7 秒)。`EXPLAIN ANALYZE` で一覧 10 件は 16.8ms(商品番号の逆順 + サブカテゴリのインデックスの Merge Semi Join、1,903 行で止まる)— 残る照会は正確な件数一つだった。件数は条件ごとに計画が違い、どの条件が安全か前もって分からないので**どの検索も件数を数えない**(1 ページ + 1 件 — 上の SKU 条件と同じ規則、検索ごとに照会が一つ減る)。`SearchServiceUnitTest.noSearchRunsACountQuery`(条件五つで件数照会 0 · 2 ページ 21)、コンテナの二つのテストのフィルターなしの件数も 11 · 最後のページは正確。
- 翌日(2026-10-26): カテゴリ(consumer electronics)を選んだまま横のメニューで**別カテゴリのサブカテゴリ**(food › dairy products)を押すと画面が `subCategory` だけを変えて二つの条件が AND — 合う商品は 0 なのに一覧の照会がそのカテゴリを最後まで走査して 5 秒後に 503(「サーバーが一時的に応答していません」、カテゴリのメニューも消える)。画面はサブカテゴリを押すと親もそのサブカテゴリの親に替え(`browse.jsx subCategoryChanges` — 親が変わるときにサブを消す規則の逆向き)、サーバーは別の親のサブ · 存在しないサブを DB に聞かず 0 件(`SearchService.subcategoryOutsideCategory`、親 id は `SubcategoryRepository.findParentCategoryId` 一回 — 古い画面 · ブックマーク URL への備え)。

## 3. 手順

```bash
# 0) デモのイングレスが API をゲートウェイへ送るか— 200 application/json
curl -sS --cacert ~/.ecommerce-msa/demo/certs/ca.crt https://shop.lab/catalog-service/api/content/home \
     -o /dev/null -w '%{http_code} %{content_type}\n'

# 1) データ — 商品 1 万・ユーザー 200(docs/79)
FORCE=1 PRODUCTS=10000 PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load
FORCE=1 USERS=200 ./ops/48-bulk-users.sh load

# 2) 同じ CPU を使うものを止める — CI ランナー
# 3) 点検
./ops/53-load-k6.sh smoke

# 4) 流入制限を一時的に上げる(計測のときだけ — 下記)
./ops/53-load-k6.sh limits load            # 毎秒 2000・バースト 4000

# 5) 計測 — 一つずつ、間に数分休む(HPA が縮み、キャッシュ・コネクションが落ち着くように)
RATE=100 ./ops/53-load-k6.sh browse
USERS=200 RATE=20 ./ops/53-load-k6.sh order
RATE=200 ./ops/53-load-k6.sh spike          # 別の窓で kubectl -n ecommerce get hpa -w

# 6) 戻す — 必ず
./ops/53-load-k6.sh limits default
```

**なぜ流入制限を上げるか。** 非ログインのリクエスト(カタログの読み取り)はバケットのキーが IP だ(`CustomUserKeyResolver`)。デモには Cloudflare がなく、
外からのリクエストはすべて Traefik の Pod の IP 一つに見え、そのバケット(毎秒 20・バースト 40)をすべてのお客さまが分け合う。そのまま測ると結果は
「毎秒 20 で 429」だけだ。そこでゲートウェイの既定の制限を環境変数で変えられるようにした(`GATEWAY_RATE_LIMIT_REPLENISH`・`_BURST`、
既定値はそのまま — `RateLimiterPlacementTest`)。

- `limits` は、このクラスタの `APP_PUBLIC_URL` が本番のアドレスなら拒否し、空でも拒否する。ログインの制限(毎秒 1)は変えられない。
- Deployment の env を直接変えること(`kubectl set env`)は、この計測だけに使う例外だ — 設定は本来 ops/28 でだけ変える。
  マニフェストにはこの変数を置かない(ガードが見る)。上げたままにすると ops/06 のスモークの「429 発生確認」が失敗する — それが戻していない合図だ。
  🐛 **配備もそのスモークを通る** — `kubectl set env` の値は apply で消えず配備の後も残り、上げたまま配備すると正常な配備が
  スモーク失敗で自動復帰した(2026-10-18 `a84e4acb`)。いまは ops/28 が適用前に止まり `limits default` を案内する(`check_load_overrides`、
  `DeployLoadOverrideScriptTest`)。残った `DB_POOL_SIZE`(`pool load`)は知らせるだけ。計測を続けるなら配備の後にもう一度 `limits load`。
  🐛 **ローリングは計測時のゲートウェイのログも消す** — `limits default` が Pod を入れ替え、キャッシュ後の回の 503 をフォールバックのログで数えられなかった(2026-10-18)。
  いまはゲートウェイの Pod を入れ替えるコマンド(`limits load`・`default`、ゲートウェイを含む `replicas`)が入れ替える前に Pod ごとのログ全体を
  `~/.ecommerce-msa/gateway-logs/<時刻>-<理由>/`(0700、`GATEWAY_LOG_DIR`)に残し、フォールバックの例外別の数(`summary.txt`)を出す。いつでも `./ops/53-load-k6.sh logs`。
- 上げた値で測った数値は「流入制限を除いたサービスの容量」だ。本番の実際のお客さまは IP ごとにバケットが別なので、この制限には掛からない。
- 🐛 **上げずに測ると開始前に止まる**(`limitsRaisedOrFail`、ops/k6/lib.js): browse · spike · order の setup が非ログインのリクエスト 60 個を一度に送り、
  429 が一つでも出れば計測しない。2026-10-18 の初回が既定値(毎秒 20)のまま走り、結果をすべて捨てた(§5)。smoke は上げる前の点検なので飛ばし、
  制限そのものを測るなら `ALLOW_RATE_LIMIT=1`。デモの k6 は loadgen で走り kubectl がない — `meta.txt` に `gateway_limits` がなければホストで `limits status` で確かめる。

**DB コネクションプールを変えて測り直す(`pool`)。** 初の有効な browse で先に詰まったのは catalog のプール(5)だった(§5)。プールだけを変えて同じ条件で測る:

```bash
./ops/53-load-k6.sh pool load 10                 # catalog-service の DB_POOL_SIZE 5 → 10(サービスは四番目の引数)
./ops/53-load-k6.sh smoke                        # 新しい Pod の暖機の後
RATE=100 ./ops/53-load-k6.sh browse              # 同じ段 · 同じデータ
./ops/53-load-k6.sh pool default                 # 戻す — 必ず
```

- `limits` と同じく本番クラスタ(APP_PUBLIC_URL)は拒否し、`kubectl set env` はこの計測だけの例外(マニフェストには入れない)。
- 変える前に DB 接続の予算を数える: PostgreSQL の今の接続数 + データソース数(そのサービス設定の `maximum-pool-size: ${DB_POOL_SIZE…}` の行数 — catalog は 2)×
  増やした分 × HPA の最大レプリカ ≤ `max_connections` − 20。読めなければ変えない。
- 変えるとそのサービスの Pod が起動し直す — 最初の 1 分は暖機なので smoke の後に測る。`meta.txt` の `db_pool`(kubectl のある機械で)と report が値を出す。

**レプリカを先に増やして測り直す(`replicas`)。** プールの実験で catalog · ゲートウェイとも CPU 上限(1 コア)に張り付いた(§5)。HPA は増やすが新しい Pod の起動 · 暖機が
100 の段より遅いので先に増やす:

```bash
./ops/53-load-k6.sh pool default                 # プールの実験を戻した後 — 一度に一つだけ変える
./ops/53-load-k6.sh replicas load                # catalog-service · gateway-server 2 → 3(数 · サービスは引数で)
./ops/53-load-k6.sh smoke
./ops/53-load-k6.sh browse
./ops/53-load-k6.sh replicas default             # HPA の最小 · 最大を k8s/70 の値へ — 負荷がなければ HPA が数分で減らす
```

- HPA があれば最小値も上げる(そのままだと負荷前の暇な間に HPA がまた減らす)。数が HPA の最大より大きければ最大も上げる。HPA のないサービスは戻すとき demo オーバーレイの数へ。
- 増やす前にスケジュール可能なノード(NoSchedule · NoExecute テイント · cordon を除く — データノードは数えない)の割り当て可能 − すでに取られた requests(終わった Pod を除く)に
  増やす Pod の CPU · メモリ requests が入るかを数える。requests は 250m でも実際は 1 コアまで使うので `kubectl top nodes` も出す — ノードがすでに忙しければ増やしても同じコアを分け合う。
- HPA の最小 · 最大を変える `kubectl patch hpa` · `kubectl scale` は `limits` · `pool` と同じ計測用の例外。次のデモのデプロイ(APPLY_HPA=1)も k8s/70 に戻す。
- `replicas max <数> [サービス…]` は **HPA の最大だけ**上げる(最小 · 今のレプリカはそのまま) — spike で HPA が追いつくまでのエラーを測るとき(`replicas load` は最小 = 最大 = 数に**固定**し、先に増えた状態で測る — 2026-11-24 から減らすときも最大をその数に。以前は大きい最大が残り、計測中に HPA が再び増やした)。
  requests の余裕は最大まで増えたときで数える(そのとき Pending なら HPA ではなくノードを測る)。HPA がない、または最小より小さい最大は拒否、戻すのは `replicas default`。

**実行器の環境変数。** `GATEWAY`(既定 `https://shop.lab`)・`CA_FILE`(デモ CA — 検証を切らずにこれを信頼する、`SSL_CERT_FILE`)・
`USERS`・`ID_OFFSET`(ops/48 と同じ番号)・`PASSWORD_FILE`(デモのパスワード — k6 の環境変数でだけ渡し、コマンドライン・結果ファイルにはない)・
`RATE`・`STAGES`(`長さ:目標,…`)・`OUT`(結果フォルダー)・`PROM_RW`(k6 の指標を Prometheus へ — obs-vm を `docker-compose-observability.lab.yml` の上書きで起動すれば受ける)・
`PROM`(Prometheus の照会アドレス、なければ `PROM_RW` から — レプリカを開始 · 計測中の最大 · 終了に `count by (service) (up{environment="$PROM_ENV"} == 1)` で読み、`meta.txt` の `replicas_start`・`replicas_max`・`replicas_end` に、`PROM_ENV` 既定 `demo`)。

**夜の回の後に続けて流す(`ops/57-load-queue.sh`)。** 長時間実行(mixed 8 時間)が終わる朝に人がいなくても次の測定が続く。
いま k6 が動いている機械(実習では loadgen)で `nohup ./ops/57-load-queue.sh run > ~/.ecommerce-msa/load-queue.out 2>&1 &` — その k6 が終わるまで
待ち(`pgrep -x k6`、60 秒ごと)、回ごとに 10 分休んで流す。`plan` が順番 · 時間の合計(約 2 時間 35 分)を、`status` がいまの段階 · ログの末尾を示す。

| 回 | シナリオ | 形 | 何を見るか |
|---|---|---|---|
| order-sustained | `order` RATE=5 | 5 分上げ · **毎秒 5 件を 55 分** · 5 分下げ | 注文の書き込み経路(在庫予約 · アウトボックス · Kafka · 振込案内 · 取消)を長く — 10-17 の order の回は途中で切れ、書き込みを長く測ったことがない。回の後にアウトボックスの STARTED · FAILED が残らないこと |
| capacity-steps | `browse` RATE=500 | 毎秒 100 → 200 → 300 → 400 → 500、段ごとに 10 分 | どの段で何が先に詰まるか(ゲートウェイのバルクヘッド · 検索のバルクヘッド · catalog のプール)· HPA が段ごとに追いつくか(spike の 20 秒の立ち上がりには遅れた — §5) |

- RATE は最も高い段と同じにする — シナリオは VU 数を RATE で決めるので、STAGES だけ上げると VU が足りず負荷側の限界を測ることになる。
- 閾値を超えて 99 で終わった回でも次の回へ進む(それも結果だ)。最後に `report` を保存し、`reviews default`・`limits default` で戻す(`CLEANUP=0` ならそのまま)。
- kubectl のない機械(loadgen)では回だけを流す — 流入制限は長時間実行のときにホストで上げたままを使い(下がっていれば回の開始前の確認が 429 で止まる)、
  回の間の状態 · 戻しはログ末尾のコマンドをホストで打つ。`stop` はキューだけを止める — 動いている k6 は最後まで行く。

## 4. 読み方 — 何を一緒に見るか

k6 の要約は「どれだけ遅かったか」しか言わない。**なぜ**は同じ時間のサーバーの指標にある(Grafana、obs-vm)。サービスの指標はクラスタ内のエージェントが送る(それ以前はデモのサービスの指標が観測 VM になかった)。`PROM_RW` を渡すと k6 の指標も同じ時間軸に来る。

| k6 で見えるもの | 一緒に見るもの | よくある原因 |
|---|---|---|
| ある段から p95 が階段のように跳ねる | `hikaricp_connections_pending`・`tomcat_threads_busy_threads`(÷ `tomcat_threads_config_max_threads`)・処理中のリクエスト数 `http_server_requests_active_seconds_gcount`(ヒストグラムを有効にした LongTaskTimer なので `_active_count` ではない) | DB コネクションプールの枯渇(プール 5 × レプリカ)・スレッドの飽和 |
| 注文だけが遅い・カート投入は大丈夫 | order の gRPC 在庫予約の遅延・catalog のロック待ち | 同じ SKU への集中(行ロック)— 商品数を増やすと解けるか |
| 注文は速いが後ろが詰まる | Kafka コンシューマーの遅延・`payment_outbox_event` の STARTED 行数 | アウトボックスのリレー・コンシューマーの処理量 |
| `rate_limited` が増える | その名前(`name` タグ) | 流入制限 — 上げていないか、ログインした一人のお客さまのバケット(毎秒 20) |
| 急増の直後だけ 5xx | HPA のレプリカ・新しい Pod の Ready 時刻・PostgreSQL の接続数 | 新しい Pod が準備前にトラフィック・コネクション総数が `max_connections` 付近(docs/19 §3) |
| `http_req_failed` は 0 なのに `checks` が低い | 失敗したチェックの名前 | 400(在庫・振込待ちの上限)— データの状態 |

> 🐛 `tomcat_threads_*` は Tomcat の MBean レジストリが有効なときだけ出る(Spring Boot の既定は無効)— 2026-10-18 の実習で空だったので共通設定(`application-common.yml`)で有効にした(`TomcatMetricsConfigTest`)。それ以前のイメージでは処理中のリクエスト数で見る。ゲートウェイ(WebFlux)に Tomcat の指標はない。

**CPU が上限に張り付いたとき — どこに使っているか(`ops/58-cpu-profile.sh`)。** 指標は「CPU 1.00」までしか言わない。kubectl のあるホストで、測定を始める前でも直後でも
`PROM=http://<obs-vm>:9090 ./ops/58-cpu-profile.sh` — ゲートウェイが毎秒 900 リクエストを超えた瞬間(capacity-steps の 200 段)から 20 秒後に 120 秒、catalog · ゲートウェイの
最も古い Pod でサンプルを取る(`WHEN=rps:gateway-server:1300` なら 300 段 · `WHEN=now` ならすぐ、サービスは引数で)。async-profiler 3.0(linux-x64)を一度取ってくる — コマンドはスクリプトの冒頭。
結果は `~/.ecommerce-msa/profiles/<時刻>/` の `<サービス>.txt`: **まとまり**(サンプルを葉に最も近い既知のまとまりへ — TLS · 暗号 · JSON · Netty · Reactor · JDBC · Redis · JWT · ゲートウェイ · ログ · 観測 · GC · JIT、JDK のフレームは呼んだ側へ)·
flat(葉のフレーム)· inclusive(そのメソッドの下の時間)。サンプル中に Pod が再起動すると結果はない — 再起動数を meta.txt に残す。

## 5. 結果の記録

計測のたびに一行 — 同じ条件(コミット・レプリカ・データ量)で直す前後を並べる。元データは `load-results/<シナリオ>-<時刻>/`
(`summary.json`・`summary.txt`・`meta.txt`)。

まとめて見る: `./ops/53-load-k6.sh report` — すべての回を時刻順に一行ずつ(コミット・到着率・商品数・毎秒リクエスト・失敗率・p95/p99・閾値)と
最新の回の要約(条件・レプリカ・429・送れなかった反復・エンドポイント別 avg/p50/p95/p99/max・HPA)。一行の表の `レプリカ`(레플리카)は catalog · ゲートウェイの計測中の最大(`3·3`)。`report <フォルダ>…` はその回、`report all` はすべて。
エンドポイント別の値は閾値を掛けた名前だけ出る(`--summary-export` がそれだけを残す)。
429 以外の失敗は 5xx · 4xx · 応答なし(タイムアウト · 切断)に分けて数え、エンドポイント別に出す(`errors_*`、エンドポイント別の値は `errorThresholds` —
常に通る閾値で要約に残す)。🐛 2026-10-18 以前は失敗率だけが残り、`cart_add` の 464 件 · browse の 1.06% が何か分からなかった。
loadgen のように kubectl のない機械の回は流入制限が「記録なし」と出る(以前は既定値と誤って読んでいた)— 429 が 0 なら上がっていた。
🐛 レプリカも同じだった — HPA(k8s/70、最小 2 · 最大 3)が計測中に増やし、loadgen には kubectl がないので、`a84e4acb` の回が 2 か 3 か Grafana から取り直して初めて分かった。
いまは `PROM`(または `PROM_RW`)を渡すと Prometheus から読んで残す(`LoadK6ScriptTest`)。読めなければ `replicas_note` を残し、計測はそのまま行う。

| 日付 | コミット | シナリオ | 商品数 | エラー < 1% での最大到着率 | p95 / p99(エンドポイント別) | ボトルネック(根拠の指標) | 直したもの | 直した後 |
|---|---|---|---|---|---|---|---|---|
| 2026-10-18 | `704c6c53` | browse(25 → 50 → 100 反復/秒) | 1 万 | **毎秒 50 反復(リクエスト ~250/秒)** — 5xx 0 · p95 31ms。100(リクエスト ~500/秒)でゲートウェイの 5xx 最大 30/秒(その段 ~6%)、回全体 1.06% | 全体 267 / 506ms · home 421 / 671 · search 234 / 451 · product 214 / 390(ほとんどは 100 の段と最初の 1 分の暖機) | **catalog の DB コネクション待ち** — `hikaricp_connections_pending` 0 → 30 · Tomcat の忙しいスレッド 2 → 46 · catalog p95 31 → 390ms がゲートウェイの 5xx と同じ 1 分(08:56:30 〜 57:45 JST)。catalog 自身は 5xx 0 — 失敗はゲートウェイが出した(5xx の積分 1,475 件 = 0.98%、k6 の 1.06% と合う)。プール 5 × レプリカ 2 | | |
| 2026-10-18 | `704c6c53` | browse + catalog プール 5 → 10(`pool load 10`) | 1 万 | 50 までは同じ、100 でゲートウェイの 503 最大 28/秒 — 回全体 **2.17%**(3,180 件、プール 5 の倍) | 全体 330 / 630ms · home 493 / 786 | **CPU — catalog · ゲートウェイとも上限(1 コア)に張り付いた**: 100 の段で `process_cpu_usage` catalog 0.98 〜 0.999 · ゲートウェイ 0.89 〜 0.97。コネクションは 10 個を使い切っても待ち 10 〜 24 — CPU が足りずスレッドがコネクションを長く握った結果(原因ではなく症状) | プール 5 → 10 | **悪化** — 飽和した CPU に同時実行だけが増えて応答が延び、バルクヘッド(25)がさらにあふれた。戻す。⚠️ **2026-10-19 訂正: この回はプールを変えられていなかった** — catalog のデータソースは `hikari.*`(`DB_POOL_SIZE`)を読まず、プールは前後とも Hikari 既定の 10 だった(spike の Pod 別指標 `hikaricp_connections_max` = 10)。`pool load` が変えたのは Pod の再起動 — 差は起動したばかりの JVM の分と見る。修正: プールの Bean が `hikari.*` を結び付ける(`CatalogDataSourcePools` · `CatalogDataSourcePoolsTest` — 最大 5 · 最小 2 · 待ち 5 秒 · リーク検知 20 秒、`DB_POOL_SIZE` が効く) |
| 2026-10-18 | `a94070e5` | browse + catalog · ゲートウェイのレプリカ 2 → 3(`replicas load`、プール 5) | 1 万 | **100 反復/秒(リクエスト ~500/秒)までエラー < 1% — 閾値を初めて通過**: 回全体 0.14%(5xx 205 件 · 4xx 0 · 429 0) | 全体 194 / 378ms · home 331 / 482 · search 159 / 300 · product 144 / 267 | 残った 5xx 205 件はエンドポイントに均等(search 87 · home 45 · product 38 · banners 35) | レプリカ 2 → 3 | 失敗 1.06% → **0.14%** · p95 267 → **194ms** · p99 506 → **378ms** · 送れなかった反復 48 → 33 — CPU のボトルネックに水平スケールが効いた |
| 2026-10-18 | `07155983` | browse + ゲートウェイのバルクヘッド 25 → 100(新しいイメージ、レプリカ 2 · プール 5) | 1 万 | 50 までは同じ — 100 で失敗は回全体 **1.71%**(5xx 2,572) | 全体 **814 / 1,498ms** · home 1,038 / 1,790 | 100 の段でバルクヘッドの残りスロット 100 → **0**、catalog の忙しいスレッド **128** · DB 待ち **113** · catalog p95 0.03 → **1.3 秒** — 上限を上げると CPU が詰まった catalog の中に列ができた | バルクヘッド 25 → 100 | **悪化**(失敗 1.06 → 1.71% · p95 267 → 814ms)→ 25 に戻し、値を根拠とともに設定に |
| 2026-10-18 | `a84e4acb` | browse — バルクヘッドを 25 に戻したイメージ(レプリカ catalog · ゲートウェイ 3 — 配備がかけ直した HPA、Prometheus の `up` で確認 · プール 5) | 1 万 | **100 反復/秒(リクエスト ~500/秒)までエラー < 1% — 閾値を通過**: 回全体 0.17%(5xx 260 · 4xx 0 · 429 0) | 全体 153 / 300ms · home 269 / 419 · search 107 / 235 · product 92 / 206 | 5xx はすべてゲートウェイのバルクヘッドの拒否(catalog の 5xx 0、積分 216 件)。ピーク(リクエスト 460 〜 500/秒、14:58:15 〜 15:00:15 JST)で catalog のスロットが一度 0 · すぐ 11 〜 19 に回復。catalog の DB 待ち最大 **11** · 忙しいスレッド **21** · catalog p95 ≤ 0.2 秒 — 上限 100 のとき(113 · 128 · 1.3 秒)と違い列ができなかった。最初の 1 分の p95 0.4 〜 0.68 秒は配備直後の暖機 | バルクヘッド 100 → 25 | 上限 100(1.71% · p95 814ms)よりずっと良く、レプリカ 3 の `a94070e5`(0.14% · p95 194ms)と同じ水準 — **上限 25 + 水平スケール**が合っている |
| 2026-10-18 | `a84e4acb` | browse `RATE=150` — キャッシュ前の基準(レプリカ catalog · ゲートウェイ 3 固定 `replicas load 3` · プール 5) | 1 万 | **約 100 反復/秒(リクエスト ~500/秒)で頭打ち** — 目標 150 でも catalog が処理したホームは毎秒 96 〜 99、回全体の失敗 **21.41%**(5xx 48,438 · 4xx 0 · 429 0 · 応答なし 0、パス別のリクエスト数に比例) | 全体 725 / 1,433ms · home 834 / 1,701 · product 651 / 1,250 · search 724 / 1,488 | **catalog の時間の 65% がホーム**(`a84e4acb` の RATE=100 の回、`http_server_requests_seconds_sum` のパス別積分: home 1,922 秒 · search 632 · product 236 · banners 169)。リクエストあたり home **27ms**(リクエスト ~125/秒) — search 5 · product 3 · banners 2ms の 5 〜 13 倍。ホーム一回がセクションの照会 + セクションごとのカテゴリ id の照会(DB) + セクションごとの商品一覧(Redis の逆直列化)を読み取りトランザクションの中で行っていた。RATE=150 では catalog の時間 7,484 秒 · home 平均 121ms(ピーク 246) · search 28ms(ピーク 93) — あふれた分がすべてのパスを遅くした | | |
| 2026-10-18 | `342a83ab` | browse `RATE=150` — トップ画面の構成のキャッシュ(`HomeViewCache` 30 秒、同じ条件 · レプリカ `3·3` を meta.txt で確認) | 1 万 | 目標 150 で catalog が処理したホームは毎秒 **146 〜 148**(前: 96 〜 99)。回全体の失敗 **4.53%**(5xx 10,281 · 4xx 0 · 429 0 · 応答なし 0) — まだ閾値(1%)を超える | 全体 **337 / 743ms** · home **371 / 801** · product 309 / 695 · search 348 / 770 | ホームのリクエストあたり **6.5ms**(負荷が低いとき 4ms、前: 27 〜 121) · キャッシュのヒット **99.87%**(miss 58 = Pod 3 × 30 秒ごと) · catalog の時間 7,484 → **1,285 秒(−83%)** · catalog の CPU のピーク 0.56 〜 0.9。**次のボトルネックはゲートウェイ** — 最後の段で `process_cpu_usage` 0.97 〜 1.0(1 コアの上限)、5xx は catalog に届く前(catalog が処理したホーム 43,267 + k6 のホームの 5xx 2,030 = ホーム全体) — **ゲートウェイのバルクヘッド**: ゲートウェイの 503 が 10,720 件(16:18:15 〜 18:45 に毎秒 157 · 165 · 120)、catalog のバルクヘッドの残り 25 → 0(16:17:45 〜 18:15)、サーキットブレーカーは一度も開かなかった(open · 拒否 · 失敗 0)。catalog の応答は 8 〜 10ms なのに、ゲートウェイの CPU が詰まって呼び出しがゲートウェイの中に留まった | トップ画面の構成を Pod のメモリに 30 秒(トランザクションの外 · 期限切れは一つのスレッドだけが作り直す · 在庫は応答ごと · 管理者のセクション変更はその Pod ですぐ消す、`CONTENT_HOME_CACHE_TTL`、指標 `catalog_home_cache_total`) | 失敗 21.41 → **4.53%** · p95 725 → **337ms** · p99 1,433 → **743ms** · 送れなかった反復 296 → 187 · 最大 VU 446 → 337 |
| 2026-10-18 | `342a83ab` | browse `RATE=150` + ゲートウェイのレプリカ 3 → 4(`replicas load 4 gateway-server`、catalog 3 — meta.txt `3·4`) | 1 万 | 回全体の失敗 **2.47%**(5xx 5,609 — ゲートウェイの 503 の積分 4,505) — まだ閾値を超える | 全体 313 / 732ms · home 360 / 823 · product 281 / 664 · search 324 / 752 | 4 Pod でもサーキットブレーカーはずっと閉じたまま(オープン · 拒否 · 失敗の集計 0)で、 503 は **75 → 150 へ上がる間とその後 1 分**(17:00:15 〜 17:01:45、最大 70/秒 · その間ゲートウェイの CPU 0.97 〜 0.995)に集中し、150 に留まった 17:02 からは毎秒 1 〜 7(リクエスト ~780/秒の 1% 未満) — 定常の容量より**上がる瞬間**の問題 | ゲートウェイ 3 → 4 | 失敗 4.53 → **2.47%** · p95 337 → 313ms · 送れなかった反復 187 → 127 — 増やした分は減ったが、上がる瞬間の 503 は残った |
| 2026-10-18 | `342a83ab`(イメージはそのまま、計測器 `1dd742b1`) | browse `RATE=150` · ゲートウェイ 4 — **同じ条件を温まった Pod でもう一度**(前の回を走った Pod、ローリングなし) · ピークの 90 秒に async-profiler(itimer) | 1 万 | **150 反復/秒(リクエスト ~780/秒)で失敗 0.04%**(5xx 84) — 閾値を通過 | 全体 **36 / 74ms** · home 40 / 80 · product 32 / 68 · search 38 / 77 | ゲートウェイの CPU のピーク 0.78 〜 0.93(前の回 0.97 〜 0.995) · 503 最大 0.9/秒。イメージ · レプリカ · 到着率が同じなのに 2.47% → 0.04% — **前の回の「上がる瞬間」の 503 は起動したばかりの JVM(JIT 前 · コネクション · TLS セッションなし)が 1 コアで払った分**だった。プロファイル(サンプル 6,421): **流入制限スクリプトの SHA 確認が 18.7%** — `DefaultRedisScript.getSha1` → `ResourceScriptSource.isModified` が要求ごとに jar 内の lua の更新時刻を見ようとクラスローダーで入れ子 jar を探し(`NestedJarFile.hasEntry` · `URL.<init>`)、`FileNotFoundException` を作る、しかもグローバルロックの中で。ほかに TLS サーバーのハンドシェイク ~9%(RSA-PSS 署名 6.8% · X25519 2% — Traefik → ゲートウェイの新しいコネクション)、要求ごとの `SSLPeerUnverifiedException`(SslInfo、1.8%)、指標 · トレース 5.2%、logback 3.8% | スクリプトを起動時に一度読んで文字列に固定(`RateLimiterScriptConfig` — SCG の Bean のソースだけを `StaticScriptSource` に、内容 · SHA1 はそのまま) | **冷えた Pod(配備直後、`3154b3b6`)で同じ条件**: 失敗 2.47 → **0.20%**(5xx 5,609 → 446) · p95 313 → **91ms** · p99 732 → **265ms** · 送れなかった反復 127 → 51 · 最大 VU 277 → 201 — **閾値を通過**(温まった Pod の 0.04% · 36ms との差が残りの暖機コスト) |
| 2026-10-18 | `3154b3b6` | browse `RATE=150` · `3·4` — 計測中 10 秒ごとにカーネルの接続指標(`/proc/net/snmp` の PassiveOpens · ActiveOpens、`/proc/net/tcp` の :8000) | 1 万 | 失敗 0.02%(5xx 47) — 閾値を通過 | 全体 45 / 89ms · home 51 / 98 | **Traefik がゲートウェイの Pod ごとにアイドル接続を 2 本しか残さなかった** — 暇なとき Traefik → :8000 の ESTABLISHED がちょうど 8(Pod 4 × 2)、ピークでも Pod ごとに 3 〜 19 なのに新しい接続は Pod ごとに毎秒 30 〜 60 · Traefik の合計で毎秒 ~220(ゲートウェイが受けた数の合計と同じ) — 接続 1 本が ~80ms · リクエスト ~3.5 個。ServersTransport に `maxIdleConnsPerHost` がなく Go の既定値(2)が掛かり、同時要求が 2 を超えるたびに新しい TLS 接続を開いて使うとすぐ閉じていた — プロファイルの TLS サーバーのハンドシェイク ~9% の正体 | ServersTransport `maxIdleConnsPerHost: 100`(デモだけ — 本番は cloudflared → ゲートウェイ、`DemoOverlayTest`) | 同じ条件(`browse-20261018T103855Z`、接続のサンプルと一緒に): ピークの新しい接続は Pod ごとに毎秒 30 〜 60 → **0.1 〜 5**(段が上がるときだけ)、Traefik の合計 ~220 → **~0 〜 5** · ESTABLISHED は同時要求の分だけ増えて維持(Pod ごとに 14 〜 62、Traefik 側の合計最大 133) — 接続を再利用している。失敗 **0.00%**(5xx 7) · p95 **42ms** · p99 **69ms** · 送れなかった反復 0 · 最大 VU 150 |
| (計測前) | | browse(データ規模) | 1,000 万 | | | | | |
| 2026-10-18 | `3b53b0d2` | order `USERS=200 RATE=20`(レプリカは既定 — HPA が cart · catalog · order · user を 2 → 3) | 1 万 | 20 購入/秒(リクエスト ~80/秒)で失敗 **1.66%**(4xx 795 — `cart_add` 786、5xx 106) — 閾値を超える(購入 1 回の p95 6.4 秒 > 6 秒 · `cart_add` p95 1,039 > 1,000ms) | 全体 665 / 1,582ms · cart_add 1,039 / 1,868 · order_create 1,220 / 1,955 · 購入 1 回 6,422 / 11,655 | ピーク(20:08:15 〜 20:10 JST)に **cart · order の CPU 0.95 〜 1.0**(Pod 3 個ずつ)、DB コネクション待ち cart 14 〜 15 · order 11 〜 21(プール 5)、p95 cart 1.2 秒 · order 1.25 秒 · ゲートウェイ 1.38 秒、ゲートウェイのバルクヘッドの残り cart 3 · order 9 → ゲートウェイの 503 ~0.85/秒が 1 分(5xx の大部分)。**リクエストあたりの CPU が大きい** — cart は ~93/秒を Pod 3 個が 1 コアずつ使ってリクエストあたり ~32ms、order ~74/秒 → ~40ms(ホーム 4ms の 8 〜 10 倍)。catalog は cart · order のサービス間呼び出しで毎秒 ~189(外からの要求の 2.4 倍)。そして**カート追加の失敗 786 件がすべて 400** — cart がどの例外でも 400 を返していた。残ったログの 536 件は**すべて同じ `NullPointerException`**(`getSize().equals(…)`): サイズが一つだけの商品("single" — カメラ · ヘッドホン · バッグ …)はサイズ名が空で、生成器の CSV `COPY` が引用符なしの空欄を **NULL** で入れていた(シードバッチは `''`)。負荷ではなく、その商品を選んだ反復のたびに失敗した | ① cart のサイズ比較三つを `normalize`(空 = null = `''`)に(`CartOneSizeTest`) ② 生成器 `COPY … FORCE_NOT_NULL (size)` — `''` で(`DemoCatalogSeedIntegrationTest`: NULL 0 · `''` あり) ③ 失敗応答: 直せる要求(`IllegalArgumentException`)だけ 400、それ以外は 503(`CartController.failure`、`CartFailureStatusTest`)。投入済みのデモデータは一度 `UPDATE product.product_size SET size = '' WHERE size IS NULL` + `ops/44 flush-cache` | (計測前 — 次は cart · order のリクエストあたりの CPU をプロファイルで) |
| 2026-10-18 | `3154b3b6` | order `USERS=200 RATE=20`(デモ DB の NULL サイズを `''` に直した後 — カート追加 4xx 786 → 7)· cart · order のプロファイル | 1 万 | 失敗 **6.33%**(5xx 2,257 — `order_create` 1,225 · 応答なし 370 · 送れなかった反復 623)— しきい値超え | 全体 1,128 / 4,467 · cart_add 1,659 / 4,538 · order_create 4,161 / 30,220 · 購入 1 回 7,339 / 10,914 | 反復がすべて注文まで進むと **order が先に埋まった** — 21:47:45 ~ 48:00 KST order の DB 接続待ち 54 ~ 57(プール 5)· p95 1 → 4.1 秒 · CPU 1.0 · ゲートウェイの order バルクヘッドの空き 0 → 503。**原因は負荷ではなくノード一つ** — 21:47:39 KST に **server-node VM(k3s サーバー · 4 vCPU · アプリも載る)がゲスト自身でリセット**した(ホストのハイパーバイザーの QMP `RESET` `guest-reset` 21:48:07、VM の中には終了 · クラッシュの記録なし、21:48:13 に新しいブート)。そのノードにあった**一つだけの CoreDNS** と order · cart · user · pay · eureka · saga の Pod が一緒に消え(`SandboxChanged` · `Unknown exit=255`)、クラスタ全体の名前解決が途切れた — 別ノードの order は再起動中に `UnknownHostException: postgres.postgres.svc.cluster.local` で `exit=1` — order の DB 待ち · p95 の急増もその直後(21:47:30 までは p95 0.84 秒)。liveness · ノードの OOM ではなかった。ホストは vCPU 42 / 24 スレッド · VM メモリ ~117 / 125 GiB の過割り当て、21:48:45 ~ 50:00 order の指標なし · ゲートウェイ 503 毎秒最大 20。**cart のプロファイル**(ピーク 90 秒、サンプル 4,213): Feign 33% · うち**新しい TLS ハンドシェイク 23%**(`HttpsClient.afterConnect` — すべて `CartService` の catalog 参照)、JIT コンパイル 37%(デプロイ 10 分後でまだ温まり中)、Hibernate 8% · 例外生成 6%(ほとんど TLS 接続の後始末) | サービス間呼び出しの待機中の接続: JDK `http.maxConnections` 既定 5 → 64(`HttpKeepAlive` — 実行リスナー、`HTTP_KEEPALIVE_MAX_CONNECTIONS`)。同じ形(HTTPS · 32 スレッド · 呼び出し間の指数分布の待ち · 1,600 呼び出し)で接続 234 → 32(`HttpKeepAliveTest` が別に起動した JVM で測る)— デモ Traefik の待機接続 2 個と同じ欠陥 | (計測前) |
| 2026-10-18 | `43ea80d6` | order `USERS=200 RATE=20` — server-node のテイント · CoreDNS 2 個· 待機接続 64 · cart 503 | 1 万 | 失敗 **1.09%**(5xx 539 — cart 側 535: 追加 159 · 削除 167 · 保存 113 · チェックアウト 96、`order_create` 4、応答なし 0)— しきい値超え(購入 1 回 p95 6.15 秒 > 6 秒 · `cart_add` p95 2,058ms) | 全体 1,135 / 2,010 · order_create 1,318 / 1,931 · 購入 1 回 6,151 / 7,303 | ノードのリセット · DNS 障害なし。残った失敗は cart(ピークで 503)。**ホストが天井** — vmstat のピークでアイドル 16 ~ 19% · VM 分 62 ~ 66% · 待ち行列 20 ~ 38(24 スレッド)、swap の入出力 0 → これ以上の RATE は ホストを測る。**order のプロファイル**(120 秒、サンプル 6,562): Hibernate 20% · JIT 25% · Feign 15% — うち **2/3 がまだ新しい TLS ハンドシェイク**(`getCart` → cart · `getColorsInfo` → catalog)、イメージに `HttpKeepAlive` があるのに。原因: Spring MVC の JSON は chunked で、**TLS の上では** Jackson が終端チャンクの前に閉じると JDK は接続をキャッシュに入れず捨てる(平文 HTTP は閉じるときに残りの終端チャンクを読んで生かす — だから HttpKeepAliveTest の Content-Length 応答では見えなかった)。ほかにログのマスキング正規表現 ~3% · Hikari のリーク検知(借りるたびに例外生成)~2% | 応答を最後まで読む Feign Capability(`FeignResponseBody` — 自動設定、すべての Feign クライアント): 本物の OpenFeign の配線 · HTTPS · chunked JSON 50 呼び出しで接続 **50 → 1**(`FeignResponseBodyTest`)。cart のプロファイルは今回のものではなかった(前のファイルが残っていた — スクリプト 2 版の `kubectl cp` は元がなくても 0 を返す) | (計測前) |
| 2026-10-18 | `8fd5bc00` | order `USERS=200 RATE=20` — Feign 応答を最後まで読む · 本計測の前にウォームアップ(`USERS=50 STAGES=1m:5,2m:10,30s:0`、失敗 0.13%) | 1 万 | 失敗 **0.25%**(5xx 4 · 4xx 150 = 振込案内 75 + その取り消し 75、応答なし 0)— **しきい値通過** | 全体 **77 / 281** · cart_add 85 / 298 · order_create 123 / 271 · 購入 1 回 **2,102** / 4,518 | 直前の回(`43ea80d6`)と同じ条件: 失敗 1.09 → 0.25% · p95 1,135 → 77ms · cart_add p95 2,058 → 85 · 購入 1 回 p95 6,151 → 2,102。ピーク 120 秒の CPU サンプル — order 6,562 → **4,040**(−38%)、cart 4,213(その前の回)→ **1,947**(−54%)。新しい TLS 接続は order 9.7% → **0.6%** · cart 23% → **2.5%**。ホストの vmstat の忙しい 20% 区間のアイドル 16 ~ 19% → **42%**(待ち行列の中央値 19)。残り: Hibernate(order 24 · cart 25%)· JIT コンパイル(温めても order 23 · cart 17%)· ログのマスキング正規表現(order 3.6%)· Hikari のリーク検知(order 3.4 · cart 2.2%)· 例外生成 4 ~ 7% | — | — (ウォームアップの分が混ざる — JIT は減ったが、サンプル数の減少の大半は新しい接続の減少) |
| 2026-10-19 | `8fd5bc00` | spike(`spike-20261018T151355Z` — 平常 20 → 20 秒で 200 反復/秒 · 3 分、レプリカ既定 = HPA 最小 2 · 最大 3) | 1 万 | ピーク(リクエスト ~1,000/秒)で頭打ち — 回全体の失敗 **21.35%**(5xx 39,728 · 4xx 0 · 429 0 · 応答なし 0、エンドポイント別のリクエスト数に比例)· 送れなかった反復 9,203 · 最大 VU 800 | 全体 3,554 / 6,481ms · product 3,470 / 5,882 | **ゲートウェイの CPU × HPA 最大 3** — 10 秒間隔の時間表(Prometheus、KST): catalog は平常の段で 2 → 3(00:15:15、ピーク前)。ピーク(00:16:25 〜 19:45)にゲートウェイの CPU 98 〜 100% · バルクヘッドの残り 0 〜 6 · 503 毎秒 130 〜 310(フォールバックの例外はすべて `BulkheadFullException` — タイムアウトの 504 は 0)。最初の 40 秒は catalog も詰まり(CPU 84 〜 94% · p95 ~100ms)、その後 catalog は CPU 33 〜 58% · p95 15 〜 30ms と余裕なのに 503 は続いた — 呼び出しがゲートウェイの中に留まった(ゲートウェイの p95 0.2 → 2.9 〜 4.2 秒)。ゲートウェイはピークの 60 秒後(00:17:15)にようやく 3 — 新しい Pod は CPU 26 〜 65%(残り二つは 100%)· その Pod の catalog の回路が 20 秒オープン · 指標の収集が一度抜けた(00:18:35 〜 55)。下げると 10 秒以内に 5xx 0 — 溜めずにすぐ切った(負荷遮断)。ホスト(vmstat)のアイドル ≥ 32% — ホストではなく **Pod あたり 1 コア × 最大 3** が天井: 暖まったゲートウェイ 4 つが ~780/秒で CPU 0.78 〜 0.93 だったので(上)1,000/秒には 5 〜 6 つ。フォールバックのログが 159 行だけなのは kubelet のログのローテーション(10Mi)と見られる — `kubectl logs` は最後のファイルだけ | 計測道具: HPA の最大だけ上げる `replicas max <数>`(最小 · レプリカは HPA に任せる — `replicas load` は最小も上げるので HPA が追いつくまでを測れなかった、`LoadK6ScriptTest`)· order は振込案内が成功した注文だけ取り消す(`8fd5bc00` の回の 4xx 150 = 上限に掛かったアカウント一つの案内 75 + その取消 75) | 下の二行(先に 6 · HPA 最大 6) |
| 2026-10-19 | `8fd5bc00` | spike — ゲートウェイを**先に 6**(`spike-20261018T154226Z`、`replicas load 6 gateway-server` の直後 · catalog は HPA 2 〜 3 のまま — ピーク開始時 2) | 1 万 | 失敗 **35.71%**(5xx 82,694 · 4xx 0 · 429 0) — 悪化。送れなかった反復 101 · 最大 VU 301 | 全体 694 / 1,637ms · product 696 / 1,508 | **ボトルネックが catalog へ移った** — ゲートウェイの CPU はピーク後半 32 〜 60%。catalog 2 つが CPU 100%(00:45:06 〜 56 KST)、3 つになった後(00:46:06)も 90 〜 95%。catalog の中(`VIEW=catalog`): Tomcat の忙しいスレッド 125 〜 170 · DB コネクションを待つスレッド 90 〜 140 · 取得まで 93 〜 689ms · 保持時間 2 → 22 〜 49ms — 処理量 ≈ 使用中のコネクション ÷ 保持時間(00:45: 20 ÷ 26ms ≈ 770 → 実測 660 〜 700、00:47:36: 10 ÷ 49ms ≈ 204 → 実測 193)。GC の停止は最悪の Pod で毎秒 80 〜 98ms。ゲートウェイ 6 × バルクヘッド 25 = catalog への同時 **150**(3 つのとき 75) — バルクヘッド 25 → 100 の実験と同じこと: 飽和した catalog の中に列ができて応答 0.5 〜 2.4 秒 → バルクヘッドが埋まり 503 毎秒最大 800。**00:47:16 〜 48:06(Pod 別 `VIEW=pods`)**: 起動したばかりの三つ目の Pod(00:46:10)が CPU 100% のままコネクションを **173 → 37ms** 保持し(暖まった Pod は 25ms)忙しいスレッド 151 · 待ち 139 で詰まり、**暖まった二つの Pod はリクエスト毎秒 13 〜 45 · CPU 5 〜 14% で遊んでいた** — ゲートウェイのバルクヘッドは catalog **サービス**一つに 25(インスタンスごとではない)なので、遅いインスタンスへの呼び出し(~2 秒)が枠を占め、速いインスタンスへの呼び出し(~10ms)まで拒否された。合計の「使用中 10 · CPU 36 〜 52%」は新しい Pod 一つだけが働いた値。プールは Pod あたり最大 10 — catalog は yml の `hikari.*` を読まない(下記) | — | — |
| 2026-10-19 | `8fd5bc00` | spike — ゲートウェイの **HPA 最大だけ 6**(`spike-20261018T155847Z`、`replicas max 6 gateway-server` — 最小 2 · catalog HPA 2 〜 3) | 1 万 | 失敗 **20.81%**(5xx 43,511 · 4xx 0 · 429 0) — 最大 3 のとき(21.35%)と同じ。送れなかった反復 4,603 · 最大 VU 800 | 全体 2,807 / 5,871ms · product 2,579 / 5,576 | **HPA は追いついたが遅く、次の天井は catalog の最大 3。** ピーク(01:01:00 KST)の後ゲートウェイ 2 → 3(01:02:07)→ 6(01:02:37) — 反応 ~65 秒 · 6 まで ~95 秒、catalog 2 → 3(01:02:27)。その前の 1 分は最初の回と同じ(ゲートウェイ 2 つ CPU 97 〜 100% · catalog 2 つ 91 〜 99% · 503 毎秒 130 〜 284)。新しいゲートウェイの Pod が入った 30 秒(01:02:17 〜 47)に処理量が毎秒 ~960 → **250 〜 320** に落ちた — 新しい Pod の CPU 24 〜 33% · ゲートウェイの p95 1.0 〜 3.5 秒 · その Pod の catalog の回路がオープン: 起動したばかりの JVM がすぐ自分の分を受けて遅く答え、k6 の VU がそこに縛られた(暖機の費用 — 上の browse の冷えた Pod 2.47% · 暖まった Pod 0.04% と同じもの)。その後 6 つではゲートウェイに余裕(最も低い Pod 55 〜 74%)なのに catalog 3 つが CPU 88 〜 97% · p95 0.3 → 0.85 秒 · 503 毎秒 163 〜 356 — catalog 3 つの容量(browse で ~780/秒を通過)がピーク ~1,000/秒より小さい。下げると 10 秒以内に 5xx 0 | — | — |
| 2026-10-19 | `4b720b13`(game-day のイメージ — improve `8f6d3632` と同じコード) | browse `RATE=150` — catalog のプールが yml どおり(最大 5 · 待機 2)· `3·5`(ゲートウェイの HPA 最大 6 が残り 5) | 1 万 | 失敗 **0.01%**(5xx 21 · 4xx 0 · 429 0) — 閾値を通過 | 全体 32 / 69ms · home 36 / 74 · product 29 / 65 · search 34 / 73 | プール 10 → 5 でもピーク(catalog ~800/秒)で使用中のコネクションの合計は最大 7(3 Pod × 5 = 15 のうち)· 待ち 0 · 保持 4 〜 5ms · catalog の CPU 70 〜 79% — プールは足りている。直前の回(`165013Z`)はデプロイ直後で setup で止まった(exit 107 — これまでと同じ冷えた Pod) | プールが yml どおり(`CatalogDataSourcePools`) | 前の基準(0.00 〜 0.07%、p95 42 〜 51ms)と同じ水準 — データ規模の計測の基準 |
| 2026-10-19 | `4b720b13` | browse データ規模 `PRODUCTS=10000 RATE=50` — catalog · ゲートウェイ **3 固定**(`replicas load 3`) | 1 万 | 失敗 **0.00%**(5xx 0) — 閾値を通過 | 全体 14 / 18ms · product_cold 16 / 21 · search_deep 11 / 15 · name_search 16 / 19 · search 12 / 16 · home 13 / 17 | catalog のピーク(~280/秒)CPU 29% · コネクション待ち 0 · 保持 3ms · サーバーの p95 product 11 〜 13 · search 7ms。固定する前の回(`171412Z`、0.34% · p99 555ms)は計測中にゲートウェイ 2 → 3 — 新しい Pod が CPU 100% の 30 秒に処理量 260 → 163 · ゲートウェイ p95 302ms、5xx 267 はゲートウェイの指標にほぼなく前段の Traefik が出したと見る | レプリカ固定 | データ規模の基準 |
| 2026-10-19 | `4b720b13` | browse データ規模 `PRODUCTS=1000000 RATE=50` · 3 固定(productdb 1,878 MB — product 660 · size 602 · sku 491 MB) | 100 万 | 失敗 **53.61%**(5xx 42,338 — search 10,161 · 他の経路ごとに ~7,500) — 崩れた | 全体 2,016 / 3,791ms · search 3,018 / 4,922 · product_cold 1,818 / 3,402 | 02:49:54 KST から search のサーバー p95 7 → **469ms**(CPU 20 〜 40% で余裕)· 02:52:24 到着率が上がるとプール 15 が埋まり待ち 30 〜 67 · 保持 150 〜 315ms · **GC 毎秒 370 〜 690ms** · home · banners まで p95 2 〜 5 秒 → ゲートウェイのバルクヘッド 503。**原因: 1 ページ目の検索のフィルターメニュー** — 色 · サイズ · 詳細がカテゴリの商品 id を全部読んで `IN (:ids)` に展開し、商品が 65,535 を超えるカテゴリ(100 万で fashion ~12 万 · books ~13 万 · electronics · home & kitchen ~8 万)は `PSQLException: PreparedStatement can have at most 65,535 parameters`(catalog のログ 96 件) — その検索は毎回失敗し、失敗は `search_cache` に残らずリクエストごとにやり直した。ブランドは DISTINCT なしで商品ごとに一行(~12 万文字列)、メニューのメソッドの `@Cacheable` は同じクラス内の呼び出しで一度も効いていなかった。商品 1 万ではカテゴリあたり数百で見えなかった | フィルターメニューを別 Bean の `SearchFilterFacets` に — id をアプリに持ち込まず DB 内で結合 + DISTINCT、カテゴリごとにキャッシュ(`brands_cache` を新設 · 10 分 · sync)、件数 · 一覧は詳細フィルターがあるときだけ詳細テーブルを結合(`SearchFilterFacetsScaleTest` — 本物の PostgreSQL に一カテゴリ 7 万件、以前のコードは本番と同じ `Given query has 70,000 parameters` で失敗 · `SearchFilterFacetsCacheTest`) | ヒープ · V20 と一緒に再計測(下の `browse-20261019T082436Z`):**0.00%** · p95 28ms — この修正単独の分は測っていない |
| 2026-10-19 | `8c716f3a`(フィルターメニュー修正のイメージ) | browse データ規模 `PRODUCTS=1000000 RATE=50` · 3 固定 — デプロイ · `flush-cache` の直後 | 100 万 | 失敗 **99.01%**(5xx 78,011) — catalog が計測中ずっと落ちては起きた(Pod 3 → 1 → 3 …、再起動 4 〜 6 回) | p95 17 · p99 **10,004ms**(ゲートウェイのタイムアウト) | catalog の**ヒープ 256MB**(`MaxHeapSize` 268435456 — `JAVA_OPTS` がなく JVM 既定 = コンテナ上限 1Gi の 25%)が埋まり `OutOfMemoryError: Java heap space` → GC 毎秒 774 〜 1,115ms → liveness 失敗で強制終了(exit 137)。割り当てプロファイル(RATE=10 · 45 秒)は合計 14.5MB — 一つのリクエストが大きなものを載せるのではなく**同時に処理中のリクエストが小さなヒープを埋めた**(デプロイ · キャッシュ消去の直後で全検索の組み合わせを最初から計算)。実行計画: カテゴリの件数 · ブランド DISTINCT が category_id を末尾列に持つ `idx_product` を丸ごと走査 — books(13 万)一回で 92,226 ページ(≈ 720MB)· 93 〜 105ms(一覧は主キー逆順で 0.9ms) | ① ランタイムイメージ `-XX:MaxRAMPercentage=50`(`JVM_MAX_RAM_PERCENTAGE`、全サービス — 768Mi はヒープ 192 → 384MB、catalog 1Gi は 256 → 512MB、`RuntimeImageHeapTest`)② catalog V20 `product(category_id, product_id)` インデックス(`ProductCategoryIndexMigrationTest` — V19 → V20 の実行計画) | 失敗 99.01 → **0.00%** · p99 10,004 → **37ms** · 再起動 0 · GC 毎秒 774 〜 1,115 → **1 〜 4ms**(次の行) |
| 2026-10-19 | `4b720b13`(計測機 — イメージはヒープ 50% · V20 入り、catalog の `MaxHeapSize` 536870912 を確認) | browse データ規模 `PRODUCTS=1000000 RATE=50` · 3 固定 — デプロイ · `flush-cache` の後 | 100 万 | 失敗 **0.00%**(5xx 0 · 4xx 0 · 429 0 · 応答なし 0、リクエスト 79,310) — **閾値を通過** | 全体 28 / 37ms · home 15 / 26 · search 14 / 22 · search_deep 14 / **121** · name_search 17 / 29 · product_cold **34 / 44** | catalog(ピーク ~300 リクエスト/秒)CPU 平均 12 〜 31% · コネクション待ち **0**(計測中ずっと) · 保持 5 〜 6ms · GC Pod ごとに毎秒 0 〜 4ms · **ヒープ使用率 19 〜 30%**(512MB の ~100 〜 150MB — 256MB なら 40 〜 60%)。search 経路のサーバー p95 は最初の 1 分半だけ 1,721 → 506 → 331 → 94ms(検索の組み合わせを初めて計算 — 1 ページ目 · 深いページ · 名前検索の `search_cache` が空)、17:26 から **7 〜 8ms**。1 万の基準(同条件)と比べて p95 14 → 28ms · product_cold 16 → **34ms**(ランダムな 100 万件 — Redis になく PostgreSQL のバッファを読む) · search_deep p99 15 → 121ms。⚠️ **この回はデータ量よりキャッシュを多く測った**:search · search_deep · name_search はカテゴリ ~20 × 50 ページ · 名前検索語 16 個がすべてで、最初の計算の後は `search_cache`(60 分)から返る — 100 万での件数 · `LIKE '%…%'` の値は最初の 1 分半(サーバー p95 0.3 〜 1.7 秒)だけ。二つの修正(ヒープ · インデックス)の分も分けて測っていない | — | — (次:キャッシュ外のコストを別に — 検索の組み合わせを広げるか最初の計算だけを測る、その次に 1,000 万) |
| 2026-10-19 | `9afdc415`(計測機 — イメージは前の回と同じ) | browse データ規模 `PRODUCTS=1000000 RATE=50 SPREAD=1`(深いページ 2 〜 1000 · 名前検索 1 〜 50 ページ) · catalog 3(時系列表 — `PROM` を渡さず meta にレプリカなし) · `flush-cache` の後 | 100 万 | 失敗 **0.00%**(5xx 0 · 4xx 0 · リクエスト 79,366) — 閾値を通過 | 全体 114 / 265ms · name_search **419 / 562**(p50 8) · search_deep **161 / 236**(p50 9) · product_cold 49 / 72 · search 14 / 20 · home 15 / 23 | **キャッシュ外のコストが初めて見えた** — サーバーの search 経路 p95 が計測の大半(19:02 〜 19:10 KST)で 100 〜 440ms(キャッシュの回 `082436Z` は 1 分半後に 7ms)、コネクション保持の平均 26 〜 46ms(キャッシュの回 5 〜 6ms)。時間は PostgreSQL の中だ — catalog CPU 8 〜 29% · コネクション待ち最大 2 · GC 毎秒 1 〜 4ms。広げても p50 が 8 〜 9ms で半分以上はキャッシュだった:平均から粗く逆算すると名前検索 ~20% · 深いページ ~25% が初めての組み合わせ(名前検索 16 × 50 = 800 通りを ~2,800 回で使い切り、19:10 からサーバー p95 8ms)。外れた一回の値:名前検索 **0.4 〜 0.56 秒** — 実行計画(`hoodie`、100 万):件数 **239ms**(`idx_product` を丸ごと Index Only Scan + `lower(name) LIKE` のフィルター、バッファ 565,387 ページ · Heap Fetches 100,700)+ 30 ページ目の一覧 **179ms**(Parallel Seq Scan 48,872 ページ)= ~420ms。前方ワイルドカードでインデックスで絞れない(docs/19 §6.1)。深いページ **0.16 〜 0.24 秒** — OFFSET 自体は原因ではない:最大のカテゴリ(13 万)の 900 ページ目(OFFSET 8,990)が `idx_product_category` の逆順で **7.5ms**(V20)。残りは同じ要求の件数 · フィルターメニュー · 商品変換と見る(次の実行計画) | — | (次:名前検索 `pg_trgm` が候補 · 深いページは件数の実行計画) |
| 2026-10-19 | `9afdc415`(計測機 — イメージは前の回と同じ) | browse データ規模 `PRODUCTS=1000000 RATE=10 SPREAD=1 FILTER_SEARCH=0.3 STAGES=1m:10,2m:10,30s:0` — フィルター検索(価格帯 · 色 · サイズ)を混ぜて短く | 100 万 | 失敗 **93.76%**(5xx 7,187 — 全経路 · 4xx 7) — 崩れた | 全体 p95 10,004ms(ゲートウェイのタイムアウト) · 送れなかった反復 296 | 開始 20 秒(19:44:42 KST)で GC 毎秒 73 → 109ms · CPU 34 → 52%、19:44:52 に catalog 3 → 1、19:46 〜 19:48 CPU 100% · 忙しいスレッド 30 · コネクション待ち 25、19:49 にやっと 3 つに — 直前の Pod のログに **`OutOfMemoryError: Java heap space` 11 件**(`PSQLException` 0 — バインド変数の上限の前にヒープが埋まった)。**原因:フィルター検索**(`SearchService.skuFilterIds`):候補 SKU を**カテゴリと関係なく全部**アプリに読んだ — 価格帯は下限以上のサイズ行すべて(100 万商品の数百万行)を `Object[]` で載せてキャンペーンのマップで割引価格を判定し、合う商品 id を `IN (…)` で送り直していた。毎秒 3 回で 512MB のヒープが 20 秒もたなかった。商品 1 万では数万行で見えなかった | 判定を DB の中へ — 相関サブクエリ `EXISTS (SKU ⋈ サイズ [⋈ 色] where 商品 = 外の商品 and 割引価格 between …)`、外の照会のカテゴリ条件と一緒に回る。割引価格の式はそのまま(`round(定価 × (100 − least(greatest(常時, キャンペーン), 100)) / 100, 2)`)、キャンペーンは展開前の規則(`EventPricing.rules()` — 商品指定 · カテゴリ指定)を高い率から CASE で(展開したマップはカテゴリ一つで 13 万件で載せられない)。サイズ · 色は正規表現(`~*`)ではなく値ごとの前方一致 LIKE(文字どおり · 大文字小文字を無視)。古い二つの照会は削除。`SearchSkuFilterScaleTest`(本物の PostgreSQL — 7 万件のカテゴリ · 常時 30% · 商品 50% · 商品 40% + カテゴリ 20% の重なり · 境界を含む · `L` が `XL` を選ばない;以前のコードは三つとも `Given query has 70,001 parameters`) · `SearchServiceUnitTest` · `EventPricingTest` | 失敗 93.76 → **0.00%**(次の行 `115055Z`) · catalog の再起動 0 · filter_search p95 1,086ms |
| 2026-10-19 | `9afdc415`(計測機 — イメージはフィルターを DB の中へ移したもの) | 同じ条件でもう一度 — `PRODUCTS=1000000 RATE=10 SPREAD=1 FILTER_SEARCH=0.3 STAGES=1m:10,2m:10,30s:0` · `flush-cache` の後 | 100 万 | 失敗 **0.00%**(リクエスト 9,313 · 5xx 0 · 4xx 0) — 閾値を通過 | 全体 382 / 853ms · filter_search **1,086 / 1,869**(p50 227) · name_search **1,290 / 1,964**(p50 418) · search_deep 369 / 463(p50 155) · product_cold 80 / 132 · search 25 / 64 · home 29 / 109 | メモリの問題は消えた — catalog の再起動 0 · GC 毎秒 6ms 以下 · CPU 11 〜 37%。時間は DB の中だ:コネクション保持の平均 50 〜 138ms(ピーク 20:52:15 〜 35 KST — 使用中 15 · サーバーの search p95 1.1 〜 1.26 秒)、コネクション待ちは最大 11ms。RATE=10 なのでほぼすべての検索が初めての組み合わせ — p50 がキャッシュ外の一回の値。name_search p50 418 は実行計画の合計(件数 239 + 一覧 179)と同じ。実行計画(カテゴリ 3 の件数)は 20.8ms(Index Only Scan · Heap Fetches 13,163)なのに search_deep の p50 は 155ms — ⚠️ その実行計画にはアプリの照会に常に付く `status <> 'DELETED'`(Product の `@SQLRestriction`)が抜けていた。条件を入れた実行計画で確かめた:カテゴリ 3 の件数 **102ms**(Bitmap Heap Scan — テーブル 46,010 ページを読み直して status を見る)、名前検索の件数 **178ms**(Parallel Seq Scan)。商品はすべて ACTIVE(100 万)— 条件が除く行はないのにコストだけがかかる | catalog **V21** — 生きている商品だけの部分インデックス二つ(条件はアプリの `status <> 'DELETED'` と文字どおり同じ):`(category_id, product_id)`(件数が Index Only Scan) · `gin (lower(name) gin_trgm_ops)`(`pg_trgm` — PostgreSQL 13 から信頼された拡張で DB 所有者 `product` が作れる)。db_modeling `training/ecommerce/DESIGN.md` §7 の原則 2 · 3(常に付く条件は部分インデックス · `LIKE '%…%'` はトライグラム)と同じ処方。`ProductLiveIndexesMigrationTest`(スーパーユーザーではない DB 所有者で Flyway、計測と同じ形 — 最大のカテゴリ 13% · 行幅 ~1.4KB;V20 は Bitmap Heap Scan · 名前は全件走査 → V21 は `Index Only Scan using idx_product_category_live` · `idx_product_name_trgm`、値を知らない汎用計画でも) | V21 の確認(次の二行 `132228Z` · `133825Z`):SPREAD の回 p95 114 → **65ms** · フィルター検索 p95 1,086 → **544ms** |
| 2026-10-19 | `94fb8595`(計測機 — イメージは V21 入り) | V21 の確認 ① — `PRODUCTS=1000000 RATE=50 SPREAD=1`(前の回 `100143Z` と同じ条件) · catalog は 2 → 3(HPA、22:23:58 KST — 固定していない) | 100 万 | 失敗 **0.00%**(リクエスト 79,335) — 閾値を通過 | 全体 **65 / 88ms**(前 114 / 265) · name_search **106 / 153**(前 419 / 562) · search_deep **78 / 98**(前 161 / 236) · product_cold 37 / 53(前 49 / 72) · search 15 / 26 · home 17 / 31 | キャッシュ外の一回の値が減った — サーバーの search 経路 p95 が計測の大半で 60 〜 99ms(前の回 100 〜 440ms)、コネクション保持の平均 7 〜 26ms(前 26 〜 46ms)。名前検索はトライグラムインデックスで ~4 倍、深いページは件数がインデックスだけを読んで ~2 倍。22:30:38 からサーバー p95 ~10ms — 組み合わせを使い切ってキャッシュから返る(前の回と同じ形)。catalog CPU 16 〜 58% · コネクション待ち最大 2ms · GC 毎秒 5ms 以下 | — | 前の回と比べて:p95 114 → 65 · name_search p95 419 → 106 · search_deep p95 161 → 78 |
| 2026-10-19 | `94fb8595` | V21 の確認 ② — `PRODUCTS=1000000 RATE=10 SPREAD=1 FILTER_SEARCH=0.3 STAGES=1m:10,2m:10,30s:0`(`115055Z` と同じ条件) · catalog **2**(前 3) | 100 万 | 失敗 **0.00%**(リクエスト 9,264) — 閾値を通過 | 全体 69 / 310ms(前 382 / 853) · filter_search **544 / 929**(p50 185 — 前 1,086 / 1,869 · p50 227) · name_search 12 / 18 · search_deep 13 / 73 | 比べられるのはフィルター検索だけ — 名前検索 · 深いページは p50 8ms で、①が 15 分前に埋めた `search_cache`(60 分)から返った(`flush-cache` なしで続けて回した;フィルター検索は価格帯がほぼ重ならず初めての組み合わせ)。サーバーの search 経路 p95 92 〜 259ms(大半がフィルター検索)、コネクション待ち 0 · CPU 4 〜 15%。フィルター検索の残りは件数 · 一覧の EXISTS — カテゴリの商品ごとに SKU · サイズ行を見るセミ結合(13 万件のカテゴリ) | — | filter_search p95 1,086 → 544 · p99 1,869 → 929。残りの候補:商品ごとに「表示価格」の最小 · 最大を持てば SKU 行を見ずに絞れる(書き込み · キャンペーン更新のコストが生じる — 測って決める) |
| 2026-10-19 | `94fb8595` | mixed の基準 — `PRODUCTS=1000000 RATE=50`(広げない、書き込みなし) · catalog 2 → **3**(HPA、23:03:54 KST — `replicas load 3` が効いていなかった) | 100 万 | 失敗 **0.25%**(5xx 196 — home 43 · banners 41 · search 40 · search_deep 40 · product_cold 27 · name_search 5、経路を選ばない) — 閾値を通過 | 全体 29 / 665ms · p50 9 · 経路ごとに p95 15 〜 36 · p99 529 〜 802 · max 3.4 〜 3.8 秒 | キャッシュが埋まった普段の形 — catalog サーバーの p95 search 6 〜 11ms · 詳細 22 〜 43 · コネクション待ち 0 · 保持 5 〜 7ms。5xx と p99 の裾は catalog 側の指標にない(catalog の経路別 p95 はずっと 11ms 以下)— 新しい catalog Pod が起きた 23:03:54 〜 23:04:24(CPU 42% · home95 7 → 11 · prod95 27 → 43)と同じ時なので、ゲートウェイが起きたばかりの Pod に送った呼び出しが遅れてバルクヘッド · タイムアウトで切られたと見る(spike の回 ②④ と同じ形 — ゲートウェイのログのフォールバック例外で確認) | — | (mixed と比べる基準 — レプリカを固定してもう一度) |
| 2026-10-19 | `94fb8595` | **mixed** — `PRODUCTS=1000000 RATE=50 REVIEW_RATE=1`(前の行の基準と同じ条件 + レビュー毎秒 1) · catalog **2**(HPA の最小 — 固定していない) | 100 万 | 失敗 **79.90%**(5xx 63,677 — すべての経路に均等:home 12,091 · search 12,403 · search_deep 12,367 · product_cold 12,430 · banners 11,896 · name_search 2,490) — 崩れた | 全体 p50 3 · p95 **2,332** · p99 3,938ms(基準 p95 29) · review_add p50 **1,611** · p95 3,232 | レビュー毎秒 1 件が catalog 全体を止めた。開始 10 秒で(23:17:25 KST)コネクション待ち 7 → 20 → **37 〜 47**(プール 5 × Pod 2 = 10 が最後まで埋まった) · コネクション取得まで平均 **1.0 〜 1.9 秒** · 保持 300 〜 450ms(基準 5 〜 7ms) · Tomcat の忙しいスレッド 50 〜 57、CPU は 7 〜 21% — 仕事ではなくコネクションを待っている。サーバー p95 は search 4 〜 7 秒 · home 2.3 〜 7 秒 · **banners 2.1 〜 4.2 秒**(DB を使っていなかった経路まで)。ゲートウェイのフォールバック 33,113 件がすべて `BulkheadFullException`(タイムアウト 1)。原因:レビューごとに user-service が呼ぶ `ProductService.updateRating` が `@CacheEvict(allEntries = true)` で `products` · `search_cache` · `products_by_category` · フィルターメニュー四つ(colors · sizes · details · brands — 評価と関係ない)を毎秒丸ごと消す → ホームのカード · 一覧 · 検索 · メニューが常にキャッシュ外 → すべての要求が DB に行きプール 10 を取り合う → キャッシュを埋め直す前に次のレビューがまた消す。レビューの書き込み自体も catalog の呼び出し(コミット後の同期)を待って 1.6 秒 | 評価は**その商品のキャッシュだけ**(`ProductService.updateRating`):id の詳細(`product`)は新しい値で置き換え、slug の詳細 · 名前の照会(`products` の `slug:` · `name:`)だけを消す。一覧 · 検索 · カテゴリ側の評価は期限(30 · 60 分)まで古い値 — 「評価 N 以上」フィルターもその分遅れる。フィルターメニュー四つは評価と関係なく触らない。`RatingCacheTest`(本物の Spring キャッシュプロキシ — 七つのキャッシュを埋めてから評価:一覧 · 検索 · メニュー · 他の商品はそのまま、その商品の詳細は合う;以前のアノテーションなら `search_cache` が空になって失敗) | 同じ条件(3 固定)で失敗 79.90 · 78.91 → **0.02%** · p95 3,340 → **28ms** · review_add p50 2,216 → **52ms**(下の `160904Z`) |
| 2026-10-19 | `94fb8595`(評価修正前のイメージ) | mixed の基準をもう一度 — `PRODUCTS=1000000 RATE=50` · catalog · ゲートウェイ **3 固定**(`replicas load 3`) | 100 万 | 失敗 **0.00%**(5xx 0) — 閾値を通過 | 全体 27 / 33ms · p50 9 · home 14 / 20 · search 12 / 18 · search_deep 13 / 60 · name_search 16 / 22 · product_cold 31 / 38 | キャッシュが埋まった普段の形 — catalog サーバー p95 search 7ms · 詳細 27ms · コネクション待ち 0 · 保持 5 〜 6ms · CPU 10 〜 28%。前の基準(`135834Z`)の 5xx 196 は計測中に 2 → 3 で起きた Pod の分だった — 固定すれば 0 | — | (mixed の基準) |
| 2026-10-19 | `94fb8595`(評価修正前のイメージ) | mixed をもう一度 — `REVIEW_RATE=1`、前の行と同じ条件(3 固定) | 100 万 | 失敗 **78.91%**(5xx 62,800 — 経路ごとに均等) — 崩れた | 全体 p95 **3,340** · p99 5,225ms · review_add p50 **2,216** · p95 4,157 | Pod を 3 つにしても同じ(2 つで 79.90%)— コネクション 15(5 × 3)がすべて埋まり、待ち 51 〜 71 · 取得まで 1.6 〜 2.7 秒 · 保持 400 〜 600ms(2 つのとき 300 〜 450 — DB を分け合う側が増えた) · CPU 6 〜 12%。Pod 数ではなくレビューごとにキャッシュを丸ごと消すことが原因だと確認 — 修正(`19803606`)はこのイメージにない | — | → 下の二行(修正のイメージ) |
| 2026-10-19 | 評価修正のイメージ(`19803606` — 負荷マシンのコミット列は `94fb8595`) | mixed の基準 — デプロイ後 `PRODUCTS=1000000 RATE=50` · 3 固定 | 100 万 | 失敗 **0.00%**(5xx 0) — 閾値を通過 | 全体 27 / 32ms · p50 9 · home 13 / 21 · search 12 / 18 · search_deep 12 / 19 · name_search 15 / 20 · product_cold 31 / 39 | 修正前のイメージの基準(`145058Z`、27 / 33ms)と同じ — 書き込みがなければこの修正は何も変えない。catalog サーバー p95 search 7ms · 詳細 27ms · コネクション待ち 0 · CPU 9 〜 30%。その前の `153133Z`(exit=107) · mixed `155154Z`(exit=141)は最後まで行かなかった試みなので除く | — | (mixed の基準) |
| 2026-10-19 | 評価修正のイメージ(`19803606`) | **mixed** — `REVIEW_RATE=1`、前の行と同じ条件(3 固定 · flush-cache の後) | 100 万 | 失敗 **0.02%**(5xx 13 — home 5 · product_cold 3 · banners 2 · search · search_deep · name_search 1 ずつ) · 送れなかった反復 34 · 最大 VU 89 — **閾値を通過** | 全体 28 / 60ms · p50 9 · search 13 / 37 · search_deep 12 / 48 · home 14 / 37 · product_cold 32 / 75 · **review_add 52(p50) / 66 / 551** · max 7.4 秒 | レビュー毎秒 1 件がもう catalog を止めない — 修正前の同じ条件 78.91%(p95 3,340 · コネクション待ち 51 〜 71)から、コネクション待ち 0 〜 2 · 保持 5 〜 6ms · 経路別サーバー p95 7 〜 28ms と基準の回と同じ形。レビューの書き込みは 52ms(catalog の呼び出しが商品一つのキャッシュだけを直す)。**残ったもの:20 秒の一回** — 01:15:14 〜 01:15:34 KST(16:15 UTC)Tomcat の忙しいスレッド 4 → 39 · コネクション使用中 14 · 待ち **22** · 取得まで 12 → 95ms · 保持 6 → 46ms · サーバー p95 home 1.0 · search 1.5 秒、その後すぐ元どおり。5xx 13 · max 7.4 秒 · 送れなかった反復 34 はこの区間の分と見る。レビューとは関係なく見える(レビューは最初から毎秒 1)。時刻が基準の回の開始(15:55:12 UTC)のちょうど 20 分後なのでコネクション寿命(`max-lifetime` 20 分)の一斉引退を疑ったが**違った** — `hikaricp_connections_creation_seconds_count`(30 秒の増加、16:13 〜 16:18)は 0 〜 4 でずっと均等で、16:15 に集まらない。postgres の定時チェックポイント(デモ `checkpoint_timeout=15min` — 16:00:24 · **16:15:24** · 16:30:24、この回の中ではこれ一つ)が同じ時に始まったが殺到が先だ — 16:15:14 の標本にすでに忙しいスレッド 39 · 待ち 22、チェックポイントは 10 秒後に始まり 252 秒かけてバッファ 1.3% だけを書いた。企画展スケジューラ(`EventScheduler` — 企画展の境目で `products` · `search_cache` など四つを丸ごと消す)でもない — catalog ログ(その後 61,923 行、INFO)にその時刻の企画展の開始 · 終了 · キャッシュ消去がない。**原因:同時に埋まった検索キャッシュが一緒に期限切れ** — 計測後の Redis の `search_cache` キー **48 個すべての期限が 17:15**(16:15 に一緒に埋め直され、その後一度もミスがなかった)。一度できた群れは毎時同じ秒に切れる — 最初の群れはキャッシュを丸ごと消した後(修正前の mixed `150532Z` が終わった 15:15 の 60 分後)。そして `sync` がなく、**あっても何もしていなかった** — Spring Data Redis 3.x の `RedisCache.get(key, loader)` はロックをライターに任せ、catalog のライターはロックしない側だ(本物の Redis で同じキーの同時ミス 16 → 計算 16 回、`CacheStampedeRedisTest`)— だから `SearchFilterFacets` の `sync = true` も名前だけだった | ① 寿命のばらつき — TTL のあるすべてのキャッシュ(products 30 分 · search_cache 60 分 · その他 10 分)をキーごとに最大 20% 短く(`RedisCacheConfig.jittered`):一周で群れがほどける ② キーごとに一度だけ計算 — マネージャが渡すキャッシュを `SingleFlightCache` で包み、`sync = true` の読み取りをキーごとにロック(Pod 内、別のキーは待たない、待つスレッドは DB コネクションを持たない) ③ `search_cache` · `products_by_category` に `sync = true`。同じキーの同時ミス 16 → 計算 1 回、Redis の実際の期限が 200 個で 6 分以上散る(`CacheStampedeRedisTest` · `SingleFlightCacheTest` · `RedisCacheResilienceTest` — 四つとも戻すと失敗) | flush-cache 直後の回で失敗 0.00% · p95 28 → 16ms · コネクション待ち 0(下の `082546Z`)— 60 分後の回は計測前 |
| 2026-10-20 | 期限のばらつき · キーごとに一度だけ計算 · V22 のイメージ(`b2ebf3d0`) | **mixed** — `PRODUCTS=1000000 RATE=50 REVIEW_RATE=1`、前の行と同じ条件 · purge の後 100 万を再投入 · flush-cache の直後 | 100 万 | 失敗 **0.00%**(5xx 0 · 4xx 0) · 送れなかった反復 0 · 最大 VU 55 — 閾値を通過 | 全体 **16 / 40ms** · p50 9 · search 13 / 19 · search_deep 13 / 41 · name_search 16 / 26 · home 14 / 22 · product_cold 19 / 26 · review_add 46(p50) / 65 / 95 · max 1.7 秒 | 前の回(`160904Z` — 28 / 60ms · 5xx 13 · 20 秒の殺到一回)より均等。殺到は開始 30 秒だけ — キャッシュを消し再投入したばかりの DB で最初の計算が冷たい(サーバー p95 search 1.0 秒 · 保持 62ms、17:26:16 KST から元どおり)、その後 10 分間コネクション待ち 0 · 保持 3ms(前の回 5 〜 6) · 経路別サーバー p95 6 〜 14ms。その前の `081821Z`(exit=107、要求 19/秒)は最後まで行かなかった試みなので除く | — | (60 分後に同じ条件でもう一回 — 開始の群れが 60 分後に一緒に切れないか) |
| 2026-10-20 | `b2ebf3d0` のイメージ | browse **基準** — `PRODUCTS=10000000 RATE=50`(広げない) · flush-cache の後 · レプリカ 3 | **1,000 万** | 失敗 **5.55%**(5xx 4,307 — 経路を選ばない: search 857 · search_deep 842 · banners 838 · home 823 · product_cold 772 · name_search 175、4xx 90 — product_cold) · 送れなかった反復 35 — 閾値を超えた | 全体 p50 9 · p95 16 · p99 641 · max 10.0 秒 · home p99 6.3 秒 | 失敗は**開始 2 分だけ**(18:47:27 〜 18:49:07 KST、catalog の要求は毎秒 7 〜 30): コネクション 15(5 × 3)が埋まり · 待ち 24 → 80 · **保持の平均 34.5 秒** · 取得まで 3.8 〜 5 秒 · サーバー p95 search 30 秒(クエリの時間制限) · banners 5.6 秒 — キャッシュ外の最初の計算が数十秒かかり、すべての経路が並んだ。18:49:17 から待ち 0 · サーバー p95 7 〜 20ms(100 万と同じ形)。疑い(**未確認**): `ops/44 load` は最後に ANALYZE だけで VACUUM をしない — visibility map が空で、V20 · V21 の件数(インデックスだけで読むはずのもの)が行ごとに表(8GB)を読み直す(最大のカテゴリ ~130 万)。100 万では表がメモリに収まり見えなかった。その前の `093132Z`(PRODUCTS=11000000、exit=107)は投入範囲(1,000 万)と違い、開始前の確認が止めた | — | → 下の行(VACUUM はすでに回っていた) |
| 2026-10-20 | `b2ebf3d0` のイメージ | browse の基準をもう一度 — 前の行と同じ条件(前の回の 20 分後) | 1,000 万 | 失敗 **0.00%** — 閾値を通過 | 全体 15 / 22ms · p50 9 · home 13 / 18 · search 12 / 16 · search_deep 12 / 16 · name_search 15 / 20 · product_cold 21 / 25 | 開始区間の殺到がない — 最初の行からサーバー p95 search 6 · home 11ms · コネクション待ち 0 · 保持 3 〜 4ms、最後まで 100 万と同じ形。自動 VACUUM は前の回の前にすでに回っていた(09:18 〜 09:28 UTC、インデックスだけで読める割合 product 82% · sku 98% · size 91%)— VACUUM の仮説ではない。残る二つ(**未確認**): (ア)前の回は投入直後で表 21GB がメモリになく、最初の計算ごとにディスクを読んだ(今回は温まっていた) · (イ)今回は検索キャッシュ(60 分)が残っていた → **(ア)の側** — 回の前に flush-cache をし(268 個)、1 秒を超えるクエリの記録(`log_min_duration_statement = 1s`)が空だった: キャッシュが空でも DB のページがメモリにあれば 1,000 万の最初の計算は 1 秒以内だ。本番で同じ状況は DB の再起動 · ノードの再起動の直後 | — | (確定: DB 再起動 + ノードのファイルキャッシュ消去 + flush-cache の後にもう一度 — その時の遅いクエリで何を温めるか) |
| 2026-10-22 | `915acbd5` イメージ(測定器 `c718f97f`) | browse `RATE=30`(既定 7 段 · 9 分 30 秒) — 夜の回の後の点検 · catalog · ゲートウェイ 3(HPA 最小 3 · 最大 3)· 流入制限を上げた状態 | ホームの商品のみ(データ規模モードではない) | 失敗 **0.03%**(5xx 13 — home 8 · product 3 · search 2、4xx 0)· 送れなかった反復 9 · 最大 VU 39 — 閾値を通過(リクエスト ~80/秒) | 全体 18 / 1,518ms · home 20 / 32 · product 14 / 21 · search 23 / 1,523 · 5xx 13 件はすべて最大 10 秒 | 平常の形 — p99 を押し上げたのはゲートウェイの時間制限(`GATEWAY_TIMEOUT` 10 秒)で切れた数件(時点はこの結果からは分からない)。4 分前の `000813Z`(同じ条件)はホームの応答が遅く(p95 971ms · 最大 4.6 秒、61 リクエスト中 18%)開始前の確認が止めた(exit 107)— 10-20 の 1,000 万の最初の回と同じく暖まる前の最初のリクエスト。結果フォルダーはホストの `load-results/` | — | — |
| 2026-10-22 | `915acbd5` イメージ(測定器 `5e3fc126`) | spike(`spike-20261022T005314Z` — 平常 20 → 200 反復/秒 · 8 分 40 秒)· catalog · ゲートウェイ **3 固定 · 暖まったまま**(HPA 最小 3 · 最大 3、前の browse を経た Pod) | ホームの商品のみ | 失敗 **9.08%**(5xx 21,059 — search 8,516 · banners 4,834 · product 3,896 · home 3,813: 反復ごとに search が 2 回なのでパスごとに 8 〜 10% と均等 · 4xx 0 · 429 0)· 送れなかった反復 35 · 最大 VU 235 — 閾値(2%)超え | 全体 225 / 485ms · 最大 2.9 秒 · product 194 / 308 | **暖まった前段 3 つの天井** — 10-19 の spike 三つ(HPA 2 〜 3: 21.35% · 先に 6: 35.71% · 最大だけ 6: 20.81%)より低い: ピーク前に catalog · ゲートウェイ 3 つずつがすでに暖まっていた(10-19 の「先に 6」は前段だけを増やしてボトルネックが catalog に移った — ゲートウェイ 6 × バルクヘッド 25 = catalog へ同時 150、catalog はピーク開始時に 2)。最大 2.9 秒 · タイムアウト(10 秒)0 — 溢れた分はバルクヘッドがすぐ 503 で切り、溜まらなかった。HPA が 3 に縛られて増えられなかったので、この回は「暖まった 3 つの容量」だ | — | 次: 何段目で詰まるか — ops/57 の capacity-steps(閲覧 100 → 500 反復/秒、段ごとに 10 分、§3) |
| 2026-10-22 | `915acbd5` イメージ(測定器 `915acbd5`) | mixed 8 時間(`mixed-20261022T101928Z` — 到着率 40 · レビュー毎秒 1 · 拡張、`STAGES=5m:40,8h:40,2m:0`)— 四晩目 | 1,000 万 | 失敗 **0.106%**(5xx 6,439 — search_deep 5,045 · name_search 1,271 · その他 123、4xx 0)· 送れなかった反復 8 · 最大 VU 113 — 閾値すべて通過(リクエスト毎秒 208) | 全体 25 / 173ms · home 18 / 32 · name_search 29 / 1,295 · search_deep 33 / 422 · レビュー書き込み 82 / 136 | 三晩目(0.27%)と **同じイメージ** — 減ったのは修正の効果ではない(`FacetRefreshClaim` はこのイメージにない)。残る 5xx は深いページ · 名前検索の隔壁 503 | — | 次の夜はメニュー担当の入ったイメージで |
| 2026-10-22 | `915acbd5` イメージ(測定器 `266ff2ec`) | order-sustained(`order-20261022T183704Z`、ops/57 — 毎秒 5 件 55 分) | ホームの商品のみ | 失敗 **0%**(購入 18,750 · 5xx 0 · 4xx 0)· 送れなかった反復 0 · 最大 VU 15 | 全体 54 / 80ms · `order_create` 86 / 113 · `cart_add` 40 / 46 | 書き込み経路を初めて 1 時間 — 在庫予約 · アウトボックス · Kafka · 振込案内 · 取消が詰まらなかった | — | — |
| 2026-10-22 | `915acbd5` イメージ(測定器 `266ff2ec`) | capacity-steps(`browse-20261022T195859Z`、ops/57 — 100 → 500 反復/秒、段ごとに 10 分)· catalog · ゲートウェイ 3(HPA 最小 3 · 最大 3) | ホームの商品のみ | 100 反復/秒(リクエスト ~500/秒)まで 503 0。**200 で catalog CPU 1.00 · ゲートウェイ 503 毎秒 200 〜 280**、300 で 600 〜 770。全体の失敗 **35.92%**(5xx 116.7 万、4xx 0)· 送れなかった反復 44.7 万 · 最大 VU 2,000(上限) | 全体 p95 6,041 / 12,500ms · 最大 36 秒 | catalog CPU(200 段)→ ゲートウェイ CPU(300 段)→ **ゲートウェイの liveness 失敗で再起動の連鎖**(下) | ゲートウェイのプローブ上限(B-103) | 次: B-103 · メニュー担当の入ったイメージで再測定 — 再起動なしに 503 だけで持ちこたえるか |
| 2026-10-22 | `915acbd5` イメージ(測定器 `266ff2ec`) | capacity-steps 再実行(`browse-20261022T222549Z`、同じ段) · catalog · ゲートウェイ 3(HPA 最小 3 · 最大 3) | ホームの商品のみ | 失敗 **34.69%**(5xx 92.4 万 — search 37.1 万 · banners 18.6 万 · product 18.4 万 · home 18.3 万、4xx 0)· 送れなかった反復 56.4 万 · 最大 VU 2,000(上限) | 全体 p95 8,613 / 16,281ms · 最大 43 秒 | **初回と同じ崩れ方** — ゲートウェイ 3 つすべてで liveness · readiness 失敗(k8s イベント、下の ⑤)、一つの Pod が 11 回再起動 · BackOff、終了時ゲートウェイ 2。ゲートウェイのフォールバック例外: 隔壁 5,502 · 回路オープン 4,523 · タイムアウト 64。フィルターメニューの DISTINCT が 10 分ごとに複数 Pod で同時に(ブランド最大 72 秒 × 2 · 17 秒 × 3) | B-103 · `FacetRefreshClaim`(このイメージにない) | 次: 二つの修正が入ったイメージで再測定 |
| 2026-10-23 | `c3ca5b65` イメージ(測定器 `266ff2ec`)— B-103 · メニュー担当 | capacity-steps(`browse-20261023T001615Z`、同じ段) · catalog · ゲートウェイ **2 → 3**(デプロイが HPA を 2 〜 3 に戻した — 前の 2 回は 3 固定) | ホームの商品のみ | 失敗 **30.34%**(5xx 129.1 万 — search 52.0 万 · banners 26.8 万 · home 25.2 万 · product 25.1 万、4xx 0)· 送れなかった反復 24.5 万 · 最大 VU 2,000 · 処理量 毎秒 1,091(前の 2 回 832 · 682) | 全体 p95 3,982 / 4,782ms · 最大 20.6 秒 | **ゲートウェイの再起動 0** — liveness 失敗 7(連続 6 に届かない)· readiness 失敗 22(一時的に外れて戻った)。メニューの DISTINCT は 10 分ごとにカテゴリごとに 1 回 — 同じカテゴリが重なったことはない(下)。残る失敗は容量(Pod あたり 1 コア) | — | 次: 3 固定 · 時刻付きの Pod 記録で同条件の比較 |
| 2026-11-28 | `c0fdfb200737` イメージ — **JDK 21**(21.0.13、Serial · 初期ヒープ = 最大) | mixed 8 時間(`soak-20261128T154520Z` — 三晩目と同じ条件) | 1,000 万 | 失敗 **0.0003%**(5xx 19、4xx 0)· 送れなかった反復 15 · 最大 VU 60 — 閾値すべて通過 | 全体 13 / 20ms · home 10 / 13 · name_search 12 / 67 · search_deep 12 / 19 · レビュー書き込み 43 / 52 | 再起動 · hs_err 0、C2 1 時間 ≤ 1.4 秒、起動後 8 時間の Full GC 0 〜 2(リークなし — §2.8「JDK 21 の夜」)。三晩目とイメージが違い JDK だけの比較ではない | — | JDK 25 は GC 試験 |

**capacity-steps(2026-10-22)の読み — 容量より先に崩れたのはプローブだった。** Grafana(15 秒間隔、KST)と k6 の進行行から:
① 100 反復/秒(~500 リクエスト/秒)は 503 0。200 段(20:16Z)に入るとすぐ catalog の CPU が 1.00(Pod あたり 1 コアの上限)に張り付き、catalog へのゲートウェイの隔壁(25)が 0 になってゲートウェイの 503 が毎秒 200 〜 280(リクエストの 20 〜 28%)— catalog 自身の 503 は 0、溢れた分を前段で切った。**きれいな容量は catalog 3 · ゲートウェイ 3 で 100 〜 200 反復/秒の間** だ。
② 300 段(20:27Z)でゲートウェイの CPU も 1.00 — 503 が毎秒 600 〜 770 に増え、ゲートウェイの処理量は ~1,500 リクエスト/秒で止まった(catalog は ~730 〜 880 を受けた)。
③ 20:32:30Z に k6 の VU が 260 → 2,000(上限)、20:33Z に p95 0.2 → 3.5 秒 · 504 が初めて出て、20:34Z からゲートウェイの `up` が 0 を繰り返した。ゲートウェイ Pod 一つ(agent2)は 8 回再起動 · 21:03Z から CrashLoopBackOff。OOM · hs_err なし、直前のログの末尾は Redis(流入制限)`EVALSHA` 500ms のタイムアウトと `BulkheadFullException` — プロセスは生きていて **kubelet が殺した**: liveness が `timeoutSeconds` 既定 1 秒 · 3 回(10 秒間隔)なので、トラフィックと同じ Netty イベントループ · 1 コアを分け合う `/actuator/health/liveness` が飽和中に 1 秒を超えると 30 秒で再起動 → 残る二つに分が集まってさらに飽和 → 次の再起動。同じ瞬間(20:32:11Z)に catalog の 3 Pod がブランドの DISTINCT(66 秒)を一緒に回していた — このイメージにはメニュー担当(`FacetRefreshClaim`)がない。
④ 修正(B-103): ゲートウェイの liveness は `periodSeconds` 15 · `timeoutSeconds` 5 · `failureThreshold` 6 — 90 秒のあいだ一度も 5 秒以内に答えられないときだけ殺す(イベントループが本当に止まった場合)。readiness は上限 3 秒 · 3 回 — 遅い Pod は殺さずにエンドポイントから一時的に外す。飽和は隔壁の 503 で耐え、再起動で広げない。ガード `frontTierProbesTolerateSaturation`(上限 ≥ 5 秒 · 無応答 ≥ 60 秒 · readiness 上限 > 1 秒 — 旧マニフェスト · 失敗回数 3 · readiness 1 秒に戻すと失敗)。
⑤ 殺した理由の直接の証拠 — 再実行した回(`222549Z`)の k8s イベント: ゲートウェイ 3 つすべてで `Liveness probe failed: … context deadline exceeded (Client.Timeout exceeded while awaiting headers)`、再起動直後に `Startup probe failed: … connection refused`(JVM 起動中)、続いて `Back-off restarting failed container` — プロセスは生きていて、kubelet がプローブで再起動した。kubelet の journal · containerd のログにはプローブ失敗が残らない(初回で見つからなかった理由)。イベントは 1 時間で消えるので、回が終わったらすぐ `kubectl -n ecommerce get events --sort-by=.lastTimestamp` を残す。readiness も 3 つ同時に失敗した — 3 つが同時に外れるとエンドポイントが空になるので、B-103 後の再測定では readiness が 3 つとも外れる瞬間があるかを見る(あれば readiness も飽和から切り離す)。観測 VM のディスクは Jaeger でまた埋まった(19G — エラー嵐のトレースは今は毎秒上限、B-102)。

**capacity-steps 三回目(2026-10-23、B-103 · メニュー担当のイメージ)の読み — 崩れは消え、容量だけが残った。** 同じ段で前の 2 回と比べると処理量 832 · 682 → **1,091 リクエスト/秒**、p99 12.5 · 16.3 → **4.8 秒**、最大 36 · 43 → 20.6 秒、送れなかった反復 44.7 万 · 56.4 万 → 24.5 万、ゲートウェイの再起動 8 · 11 → **0** — 開始レプリカが 2 · 2 でより不利だったのに。k8s イベント: liveness 失敗 7 回(Pod ごとに 1 〜 3 回、連続 6 回には届かず誰も殺されなかった — 旧 1 秒 · 3 回なら再起動されていた応答だ)、readiness 失敗 22 回(外れて数秒で戻った — 3 つが同時に外れたかは Pod 記録に時刻がなく確定できなかった)、HPA 2 → 3 の新しい catalog Pod は飽和の中で準備まで 56 秒(起動プローブの内)。
メニュー担当(`FacetRefreshClaim`): 遅い照会のログをパラメータ付きで見ると、回を通して 10 分ごとにカテゴリ(1 〜 5)ごとにブランド · 色 · サイズが **一回ずつ** 回り、同じカテゴリが重なったことはない(10-22 三晩目は同じパラメータが三つ)。同じ瞬間に終わるブランド照会三つ(00:48:21 · 01:09:22 · 01:19:52、各 30 〜 34 秒)は **別々のカテゴリ**(2 · 3 · 4)を Pod が分担したものだ。残るのは照会そのものの値段 — 1,000 万でブランドの DISTINCT がカテゴリごとに 24 〜 46 秒、10 分周期ごとにメニュー照会が合計約 5 分(5 秒を超えたものだけの合計)(本番の商品数では 1 秒以内)。残る 30% は容量だ — 200 反復/秒の段で catalog の CPU が先に上限(Pod あたり 1 コア)に届く(10-22 初回の ①)。
段ごと(Grafana 15 秒、段内の平均 — 処理量はゲートウェイが受けたリクエスト/秒 · 503 はゲートウェイが出したもの · レプリカ 3 · 3):

| 段 | 受けたリクエスト/秒 | 503/秒 | 成功/秒(= catalog) | ゲートウェイ p95 | catalog p95 | ゲートウェイ CPU | catalog CPU | catalog 接続待ち(最大) |
|---|---|---|---|---|---|---|---|---|
| 100 | 483 | 0 (0%) | 483 | 0.02 秒 | 0.01 秒 | 0.41 | 0.54 | 0 |
| 200 | 1,000 | 40 (4.0%) | 961 | 0.13 | 0.11 | 0.88 | **0.99** | 37 |
| 300 | 1,450 | 543 (37%) | 907 | 1.21 | 0.13 | **0.99** | 0.97 | 40 |
| 400 | 1,406 | 627 (45%) | 779 | 3.46 | 0.11 | 0.99 | 0.92 | 25 |
| 500 | 1,420 | 586 (41%) | 834 | 3.64 | 0.10 | 0.99 | 0.95 | 30 |

- **catalog の天井は成功 900 〜 960 リクエスト/秒(Pod あたり ~300)** — 200 段で CPU 0.99 · 接続待ちが生じ、溢れた 4% をゲートウェイの隔壁が 503 で切る。それより上は受けた分だけ切り、成功は増えない(400 段で少し減った — 過負荷の上乗せ)。
- **ゲートウェイの天井は受けたリクエスト ~1,450/秒(Pod あたり ~480)** — 300 段(09:52 KST)で CPU 1.00 に張り付くと、ゲートウェイの p95 だけが 0.2 → 3.5 秒に跳ね、catalog の p95 は 0.1 秒のまま: 遅さはゲートウェイ内の列(イベントループ)で、503 の大半は隔壁の即時拒否だ。400 · 500 段はゲートウェイがそれ以上受けられず、k6 が VU 上限(2,000)に詰まった(送れなかった反復)。このときプローブが 1 秒を超え、B-103 の前はここから再起動の連鎖が始まった。ゲートウェイの `up` は最後まで 3。
- 開始 90 秒(HPA 2 → 3、デプロイ直後の Pod)に 503 が毎秒 ~95 · 隔壁 0 — 暖まる前の最初のリクエスト(10-22 browse の開始前確認の失敗と同じ形)。
- 次の候補: Pod あたりの処理量 — catalog はリクエストあたりの CPU(ホーム · バナー · 検索 · 商品が一反復に四つ、検索は二回)、ゲートウェイはリクエストごとに TLS 二回(客 · catalog mTLS)· JWT · 流入制限の Redis 呼び出し。200 段で両サービスの CPU プロファイルを取り、どこに使っているかから見る(`ops/58-cpu-profile.sh`、§4)。

**CPU プロファイル(2026-10-23 12:22 KST の回 — 3 · 3 固定 · capacity-steps、`ops/58-cpu-profile.sh`)の読み — どこに使っているか。** 指標は前の回と同じ: catalog は 200 段で CPU 1.00 · 成功 ~1,000/秒、ゲートウェイは 3 つが最初から暖まっていたので 300 段(1,500/秒)を p95 0.2 秒で越え、400 段へ上がる 13:03 に飽和した(昨日の 2 → 3 の回は 300 段で)— ゲートウェイ 3 つの天井 ~1,500 〜 1,600/秒。再起動 0(B-103)。サンプルは 200 段(ゲートウェイ 907/秒)と 300 段(1,346/秒)で 120 秒ずつ、下は 300 段(catalog サンプル 10,918 · ゲートウェイ 10,051 — 200 段もまとまりの比率はほぼ同じ)。

| サービス | 塊 | 比率 | 何か → 直したもの |
|---|---|---|---|
| catalog | コントローラー別 | 検索 31% · ホーム 7.6% · 商品 6.4% · バナー 4.7% | 残りはリクエストごとの基本コスト(Tomcat · TLS · 指標) |
| catalog | Redis キャッシュ値の復元 | **13.6%** | うち 5.2% は同じ JSON を二度読む分 — Spring Data Redis 3.5 の汎用シリアライザが `@class` を探すためにバイト全体をまず木として読む → **一度で読むシリアライザ**(`SinglePassJsonRedisSerializer`、保存形式はそのまま — キャッシュは消さない) |
| catalog | 応答 JSON の書き出し | 17.6% | ホーム · バナーはメモリキャッシュにあっても毎回シリアライズ — 次の候補 |
| catalog | Hikari のリーク検出 | **3.9%** | 接続を借りるたびにスタックトレース付きの例外一つ(`ProxyLeakTask`)→ **既定オフ**(B-104、九サービスすべて — 有効化は `DB_LEAK_DETECTION_MS=20000`) |
| catalog | Redis 入出力 · ソケット書き込み | ~9% · 4.5% + 2.6% | Redis(Lettuce · Netty)· ゲートウェイへの TLS 応答 · PostgreSQL |
| ゲートウェイ | リクエストごとの INFO ログ | **4.7%**(ログ全体 7.7%) | `PreLoggingFilter` の `Original Request Path` — 行ごとにマスキングの正規表現 → **DEBUG**(パスはトレースに残る) |
| ゲートウェイ | リクエストごとの例外一つ | **2.6%** | ルートフィルターの `mutate()` が TLS 情報を複製するときに客のクライアント証明書を問い、無いので JDK が毎回 `SSLPeerUnverifiedException` を作り Spring が捨てる(spring-web 6.2.19)→ **問わない TLS 情報**(`NoPeerCertificateSslInfoFilter` — client-auth が無いか NONE のときだけ、https だけ) |
| ゲートウェイ | ソケット send · recv · writev | ~12% | 実際の入出力 |
| ゲートウェイ | 観測(指標 · トレース) | 7.7% | サンプリング 1.0 は B-72 — そのまま |

三つの修正を合わせると catalog ~9% · ゲートウェイ ~7% の CPU が減る(同じ段で測り直して確かめる)。残る大きな分は catalog の応答シリアライズ · キャッシュ復元(Pod メモリのキャッシュを Redis の前に置けば両方減るが、商品を直した後ほかの Pod に数秒遅れて見える — 決めていない)。

参考 — この表の塊を本で探す場所(章番号は版によって異なることがある — 目次の章 · 節の題で探すこと):

| 本 | 章 · 節 | この表のどこにつながるか |
|---|---|---|
| *Java Performance* 第 2 版 — Scott Oaks (O'Reilly, 2020) | 10 章 Java Servers — JSON Processing | キャッシュ値の復元 · 応答 JSON の書き出し — マッパーの再利用、木として読んでから再びオブジェクトとして読むコスト(二重パース) |
| 同書 | 12 章 Java SE API Tips — Exceptions · Logging | リーク検出 · TLS 証明書照会の例外 — 例外のコストの大半はスタックトレースの充填、スタックが深いほど高い · リクエストごとのログ |
| 同書 | 11 章 Database Performance Best Practices | JDBC · 接続プール(リーク検出が借りるたびに何を作るかは HikariCP README の `leakDetectionThreshold` が正確) |
| 同書 | 3 章 A Java Performance Toolbox | プロファイラ · サンプリング(`ops/58`、async-profiler itimer) |
| *Systems Performance* 第 2 版 — Brendan Gregg (Addison-Wesley, 2020、O'Reilly ラーニング収録) | 5 章 Applications · 6 章 CPUs | CPU プロファイル · フレームグラフの読み方 — flat · inclusive · まとまり |
| *Designing Data-Intensive Applications* — Martin Kleppmann (O'Reilly, 2017) | 4 章 Encoding and Evolution | キャッシュの保存形式を変えなかった理由 — ローリングデプロイ中に旧 · 新 Pod が互いに読む |

**直した後にもう一度(2026-10-23 19:48 KST の回 — `c3ca5b65` 以降の `271af0ca` イメージ · 3 · 3 固定 · 同じ段、`browse-20261023T104829Z`)。** k6: 処理量 毎秒 1,160 · 失敗 31.52% · p95 3,591 / p99 4,411ms · 送れなかった反復 19.2 万。再起動 0(時刻付きの Pod 記録 — ゲートウェイの ready が三つとも外れた瞬間もない。liveness 失敗 17 · readiness 失敗 44 は連続に届かなかった)。プロファイル(300 段、同じ 120 秒)で直した四つは消えた — ゲートウェイのリクエストログ 4.74 → 0.03% · TLS 証明書照会 2.70 → 0% · catalog の二重パース 5.73 → 0%(キャッシュ復元全体 15.0 → 10.4%)· リーク検出 4.17 → 0%(例外の生成 catalog 3.9 → 0.1%)。

| 段 | ゲートウェイ CPU 前 → 後 | catalog CPU 前 → 後 | 受けたリクエスト/秒 前 → 後 | 成功/秒 前 → 後 | catalog 接続待ち(平均)前 → 後 |
|---|---|---|---|---|---|
| 100 | 0.46 → **0.32** | 0.61 → **0.48** | 495 → 501 | 495 → 501 | 0 → 0 |
| 200 | 0.86 → **0.68** | 0.99 → 0.99 | 1,002 → 1,000 | 953 → 956 | 9 → **19** |
| 300 | 0.98 → **0.84** | 1.00 → 1.00 | 1,501 → 1,500 | 975 → 941 | 23 → **41** |
| 400 | 0.99 → 0.99 | 0.85 → 0.95 | 1,363 → **1,597** | 755 → **881** | — |

- ゲートウェイは同じ負荷で CPU を 21 〜 30% 少なく使い、400 段で 17% 多く受けた。
- catalog の成功の天井(~950/秒)はそのまま — CPU が安くなるとリクエストが DB 接続の前に並んだ(待ちが倍、プロファイルした Pod の CPU 91 → 76%)。接続を使うのはレスポンスごとの在庫照会(検索 · ホーム · 商品、その下の時間 9.7 · 5.6 · 4.4%)。次: このイメージ + 下の修正で `pool load 10`(10-18 は CPU が先に埋まりプールを増やすと悪化した — 今は条件が違う)。
- 新たに見えた塊: `ExecutionTimeLogger` — サービスパッケージのすべてのメソッド呼び出しごとに INFO 一行(catalog CPU 7.9%、七サービスに同じもの)→ **既定オフ**(B-105、有効化 `EXECUTION_TIME_LOG_ENABLED=true`)。実行時間はトレース(B-72)· HTTP 指標に残る。

**実行時間ログを切った後(2026-10-23 21:39 KST の回 — `60f0e5da` イメージ · 3 · 3 · プール 5 · 同じ段、`browse-20261023T123921Z`)。** k6: 失敗 31.52 → **22.98%**(5xx 142.6 万 → 102.1 万)、処理量 毎秒 1,160 → 1,137 · p95 3,591 → 3,791 / p99 4,411 → 4,428ms — 受けたリクエストは同程度で **成功したリクエストが 310 万 → 342 万(+10%)**。プロファイル(300 段)で catalog のログは 9.1 → 0.4%、同じ 120 秒で catalog のサンプル 9,149 → 9,800(CPU をより多く仕事に使った)。再起動 · BackOff 0、liveness 失敗 8 · readiness 失敗 19(連続には届かない)。次: 同じイメージで `pool load 10`。 段ごと(Grafana、段内の平均 — ログ有効 19:48 → 無効 21:39):

| 段 | 503/秒 | 成功/秒 | catalog CPU | catalog p95 | catalog 接続待ち | ゲートウェイ CPU |
|---|---|---|---|---|---|---|
| 200 | 44 → **11** (1.1%) | 956 → **990** | 0.99 → **0.88** | 133 → **40ms** | 19 → **2.7** | 0.68 → 0.83 |
| 300 | 559 → **316** | 941 → **1,184 (+26%)** | 1.00 → 0.99 | 224 → 140ms | 41 → 25 | 0.84 → 0.95 |
| 400 | 716 → 562 | 881 → 939 | 0.95 → 0.88 | — | 12 → 7 | 0.99 → **1.00** |
| 500 | 640 → 504 | 889 → 953 | 0.95 → 0.90 | — | 9 → 4 | 1.00 → 1.00 |

catalog は 200 段で初めて上限の下(0.88)にあり、300 段で成功が 26% 増えた。その上(400 · 500)では **ゲートウェイが先に埋まる**(CPU 1.00 · p95 3.2 〜 3.8 秒)— 受けるリクエストは 1,500 で止まり、成功は ~950 に下がる。VU が 2,000 まで増え、新しい接続の TLS ハンドシェイクがゲートウェイの CPU をさらに使う(プロファイルの flat に `ServerHandshakeContext`)。接続待ちが 300 段でも 25 なので、プール 10 はまだ見る価値がある。

**プール 10(2026-10-23 22:57 KST の回 — 同じイメージ · 3 · 3 · `pool load 10`、`browse-20261023T135745Z`)— 待ちは消えたが、多くは受けられなかった。** k6: 失敗 22.98 → **24.90%**(5xx 102.1 万 → 110.8 万)、処理量 1,137 → 1,141 · p95 3,791 → 3,765ms。PostgreSQL の接続は最大 ~63 / `max_connections` 300(測定中の catalog `active` 最大 12)。

| 段 | 成功/秒 プール 5 → 10 | 503/秒 | catalog CPU | catalog 接続待ち | catalog p95 |
|---|---|---|---|---|---|
| 100 | 491 → 485 | 0 → 3 | 0.45 → **0.54** | 0 → 0 | 10 → 15ms |
| 200 | 990 → 978 | 11 → 20 | 0.88 → **0.94** | 2.7 → 1.0 | 40 → 65ms |
| 300 | **1,184 → 1,046** | 316 → 451 | 0.99 → 1.00 | **25 → 7** | 140 → 128ms |
| 400 | 939 → 968 | 562 → 523 | 0.88 → 0.84 | 7 → 0.4 | 91 → 65ms |
| 500 | 953 → 969 | 504 → 519 | 0.90 → 0.83 | 4 → 0.1 | 81 → 60ms |

- 接続待ちはほぼ消えたが、待っていたリクエストが同時に DB の仕事をするようになり、catalog の CPU が低い段から高く(100 段 0.45 → 0.54)、300 段の成功はかえって 12% 減った。400 段より上はゲートウェイの天井でほぼ同じ。10-18 と同じ結論 — **プールは 5 のまま**(`pool default`)。待ちは 1 コアの catalog が仕事を並べる場所として残す。
- 一緒に見えたこと: 300 〜 400 段でクラスタ内 mongodb(チャット)の readiness コマンドが四回タイムアウト(ノードの CPU を分け合う — 測定対象外)。events 記録の `61m` の行は、1 時間 TTL で消えるイベントを `kubectl get -w` がもう一度出したもの(回の最中の出来事ではない)。
- 次: 成功の天井はいまゲートウェイ(~1,500/秒 · 400 段で CPU 1.00)と 300 段の catalog CPU。候補 — ゲートウェイの Pod 数 · CPU 上限、客側の接続の再利用(k6 の VU が増えるときの TLS ハンドシェイク)、catalog の応答 JSON 書き出し(21%)· Tomcat · TLS。

**ゲートウェイ 4(2026-10-24 00:22 KST の回 — 同じイメージ · ゲートウェイ 4 · catalog 3 · プール 5、`browse-20261023T152235Z`)— 天井が catalog に移った。** k6: 失敗 22.98 → **31.97%**(5xx 102.1 万 → 156.7 万)、処理量 1,137 → 1,279/秒 · p95 3,791 → 2,981ms。失敗率は悪化したが、ゲートウェイがより多く受けて送ったリクエストが増えたためだ — **成功したリクエストは 342 万 → 339 万で同じ**。再起動 0、4 つ目のゲートウェイ Pod は回の 3 分 41 秒前に起動して冷えていた(agent1)。段ごと(プール 5 · ゲートウェイ 3 → 4):

| 段 | 成功/秒 | ゲートウェイが受けたリクエスト/秒 | 503/秒 | catalog CPU | catalog コネクション待ち | catalog p95 | ゲートウェイ CPU |
|---|---|---|---|---|---|---|---|
| 100 | 491 → 498 | 500 | 0 → 1.5 | 0.45 → 0.44 | 0 → 0.5 | 10 → 11ms | 0.29 |
| 200 | 990 → 977 | 998 | 11 → 21 | 0.88 → 0.89 | 2.7 → 4.1 | 40 → 52ms | 0.83 → 0.67 |
| 300 | **1,184 → 1,095** | 1,500 | 316 → 405 | 0.99 → 0.99 | 25 → **38** | 140 → **211ms** | 0.95 → 0.92 |
| 400 | 939 → **1,048** | 1,500 → **2,000** | 562 → 952 | 0.88 → **0.98** | 7 → **54** | 91 → 277ms | 1.00 → 0.97 |
| 500 | 953 → 952 | 1,750 | 504 → 779 | 0.90 → 0.96 | 4 → 24 | 81 → 175ms | 1.00 → 1.00(p95 **3.6 秒**) |

- ゲートウェイの天井は ~1,500 → **~2,000/秒** に上がった(Pod あたり ~500/秒のまま)。しかし成功は catalog 3 つが出せる ~1,050 〜 1,100/秒で止まる — catalog CPU が 300 段から最後まで 0.96 〜 0.99。
- 300 段の成功が 8% 減った。ゲートウェイの catalog バルクヘッド(Pod あたり 25)が 300 段から底(残り枠の最小 0.1)で、同時呼び出しの上限が 75 → 100 に増えて catalog の中の列だけが長くなった(コネクション待ち 25 → 38、p95 140 → 211ms)。spike ③ と同じ形 — 飽和した後にさらに送っても処理量は増えず待ちだけが増える(リトルの法則: 1,095/秒で同時 100 なら 1 リクエストが ~90ms 滞在、75 なら ~63ms)。
- 500 段のゲートウェイ p95 3.6 秒はゲートウェイ自身の飽和(受けたリクエスト 1,750 · CPU 1.00)。冷えていた 4 つ目の Pod はその段で GC 負担 12% · 長い GC が増え、readiness が一度タイムアウト(連続ではない)。429 は 500 段だけ毎秒 19(流入制限 `limits load`)。
- プロファイル(catalog、1,314/秒 — 前の回の修正がすべて入っていることを確認: 一度で読むシリアライザ · リーク検出 0 · 実行時間ログ 0): JSON **22%**(応答の書き出し 17.6% · キャッシュ値の復元 11.7%)、Tomcat 17%、Spring 14%、TLS 13%、JPA 19.5%(包含)。ゲートウェイ(1,314/秒): Netty · Reactor 56%、バルクヘッド · サーキット · リトライのフィルター ~20%(包含)、下流接続 12.5%、TLS 7%。ゲートウェイ側のリクエストごとの例外 · ログは残っていない。
- 次: 天井は catalog の CPU。同じ条件で catalog を 4 に(`./ops/53-load-k6.sh replicas load 4 catalog-service`)— agent3 がすでに 85%(catalog · ゲートウェイ · cart など)なので、4 つ目の catalog がそのノードに載らないか見る。コード側の候補は catalog の応答 JSON 書き出し · キャッシュ値の復元(~29%)。

**応答 JSON の書き出し · キャッシュ値の復元を減らす(2026-10-24 — 上のプロファイル、catalog イメージ)。** 二つの塊をさらに分けた。
- 応答の書き出し(17.6%)の 41% はソケット · TLS へ送り出す分、34% は文字列の書き出し — 書く速さより **送る量** がコストだ。一覧(検索 · トップ · 企画展)は商品全体(説明 · 詳細 · Q&A · 分類 · 返品規定 · 送料 · サイズコード …)を載せていたが、カード(`ProductCard.jsx` · `util/stock.js` · `util/pricing.js`)と k6 が読むのは id · name · slug · status · skus(id · images · discount · color · sizes の size · price · quantity · onHold)だけ → **一覧の応答はその許可リストだけ**(`ProductCardResponses` — 応答の型でマッパーを選ぶ、商品詳細 · キャッシュの値はそのまま)。ローカル(検索結果 20 件、デモの形): 54KB → **33KB(−40%)**、書き出し 123 → **70µs(−44%)**。ゲートウェイもその分運ぶ量が減る。
- キャッシュ値の復元(11.7%)の **半分が `PageJacksonModule`** だった — 検索結果の `Page` をツリーで読んでから商品ごとにオブジェクトへ読み直していた(先に消した二重読みの内側)。→ パーサから直接読む(保存形式は同じ — キャッシュを消さない)。ローカル: 1 件 498 → **347µs(−30%)**。
- 検討して見送ったもの: Jackson Blackbird(アクセサ生成)— 書き出し −12 〜 16%、読み取りはほぼ同じで依存を足すほどではない。Pod 内の検索キャッシュ(Redis の前)— 復元をまるごと無くすが、他の Pod の変更がその分遅れて見える(別に決める)。
- 次: 同じ条件(ゲートウェイ 4 · catalog 4)でこのイメージで測り直す — catalog CPU の JSON の分と 300 · 400 段の成功/秒。

**catalog 4(2026-10-24 01:48 KST の回 — 前のイメージ `60f0e5da` · ゲートウェイ 4 · catalog 4 · プール 5、`browse-20261023T164842Z`)— 4 つ目は 13% しか増やさなかった。** k6: 失敗 31.97 → **27.30%**、成功したリクエスト 339 万 → **353 万(+4%)**。4 つ目の catalog は server-node(その時 35%)に載った。再起動 0。

| 段 | 成功/秒 3·3 → 4·3 → 4·4 | 503/秒(4·4) | catalog CPU(Pod 最大) | catalog コネクション待ち | catalog p95 |
|---|---|---|---|---|---|
| 300 | 1,184 → 1,095 → **1,237** | 263 | 0.99 → 0.99 → 0.98 | 25 → 38 → 36 | 140 → 211 → 197ms |
| 400 | 939 → 1,048 → **1,130** | 870 | 0.88 → 0.98 → 0.96 | 7 → 54 → 40 | 91 → 277 → 241ms |
| 500 | 953 → 952 → 904 | 641 | 0.90 → 0.96 → 0.89 | 4 → 24 → 16 | 81 → 175 → 172ms |

- catalog を 3 → 4(+33%)に増やしたのに 300 段の成功は +13%、400 段は +8% だけ。Pod あたりの処理は ~363 → ~308/秒に減り、最も忙しい Pod は依然として上限(0.98)。実習クラスタは VM 5 台がホスト 1 台のコアを分け合い k6 も同じホストにあるので、Pod を増やしてもホストの CPU を分けるだけだ — **Pod 数で上げる測定はここで止める。** 残る道はリクエスト一件の CPU(上の一覧応答 · Page 読みの修正)。
- 500 段はゲートウェイの飽和(CPU 1.00 · p95 4.4 秒)。回の直前に増やした 4 つ目のゲートウェイ Pod(agent1)だけが二回ともその段で GC 負担 12 〜 16% で、readiness 12 回 · liveness 2 回失敗(連続に届かず再起動 0 — B-103)。他の三つは 1.3 〜 1.4%。次の回でその Pod のメモリ · ノードも見る。
- プロファイル(catalog、1,354/秒): 塊の比率は 3 つのときと同じ(JSON 20% · Tomcat 18% · TLS 13%)— 同じ 120 秒でサンプル 10,748 → 9,430(Pod あたりの負荷が減った)。

**一覧応答 · Page 読みの修正後(2026-10-24 03:49 KST の回 — `45a3ccd7` イメージ(game-day、同じ修正)· 4 · 4 · プール 5、`browse-20261023T184906Z`)— 同じ CPU で 11% 多く。** k6: 失敗 27.30 → **19.39%**(5xx 131.3 万 → 94.4 万)、受けたリクエストは同じ(毎秒 1,247 → 1,248)で **成功したリクエスト 353 万 → 392 万(+11%)**。再起動 · liveness 失敗 0、readiness 失敗 13(ゲートウェイ 3 つに分散)。Pod はノードごとに catalog · ゲートウェイ一つずつ。プロファイルはこの回に残らなかった(ops/58 に `PROM` を渡さなかった)。段ごと(Grafana が観測 VM のディスク 100% で止まったので Prometheus から直接 — 段に留まる 10 分の平均、前のイメージ → 新しいイメージ):

| 段 | 成功/秒 | 503/秒 | catalog p95 | catalog コネクション待ち | バルクヘッド残り枠 | catalog CPU(最大) | ゲートウェイ p95 |
|---|---|---|---|---|---|---|---|
| 300 | 1,237 → **1,394 (+13%)** | 263 → 106 | 197 → **117ms** | 36 → 17.5 | 1.1 → 3.2 | 0.98 → 0.99 | 0.14 秒 |
| 400 | 1,130 → **1,266 (+12%)** | 870 → 644 | 241 → **155ms** | 40 → 25 | 0.4 → 0.6 | 0.96 → 0.95 | 0.97 秒 |
| 500 | 904 → **1,157 (+28%)** | 641 → 563 | 172 → **91ms** | 16 → 6 | 0.5 → 0.2 | 0.89 → 0.91 | 3.8 秒 |

- catalog CPU は同じ(300 段 0.99)なのに処理が増え応答が速くなった — リクエスト一件の CPU が減った。列に並ぶ時間が減りコネクション待ちも半分に。
- 天井: 300 · 400 段は依然 catalog の CPU、500 段はゲートウェイ(CPU 0.995 · p95 3.8 秒)。全体の p95 が 3,224 → 3,693ms に上がったのは 500 段のゲートウェイの待ち(以前はその分がバルクヘッドですぐ 503 だった)。
- またゲートウェイ Pod 一つだけ(今回は server-node の `cfmkw` — 前の二回の `7cvjg` と同じく **最後に起動した Pod**)500 段で GC 負担 17%、他の三つは 2 〜 4%。三回続けて同じ形なので Pod の問題ではなくその Pod に接続が偏る側を疑う(次: Pod ごとのリクエスト/秒 · ヒープ)。
- agent3 だけノード CPU 76 〜 82%(他のノード 38 〜 58%)— そのノードにクラスタの入口 traefik(客の TLS すべて)がある。
- 観測 VM: Grafana が止まった原因はディスク 100% — Jaeger ボリューム 22G(保管 24 時間だが負荷の回が集中した日)。ボリュームを空けて 25%。

**同じイメージでもう一度(2026-10-24 12:19 KST の回、`browse-20261024T031926Z`)— 再現した。** 失敗 **18.84%** · 成功したリクエスト **405 万**(前の回 392 万)。段ごとの成功/秒 300 · 400 · 500 = 1,417 · 1,337 · 1,225(前の回 1,394 · 1,266 · 1,157)、catalog p95 112 · 163 · 96ms。再起動 0。500 段で GC 負担が跳ねたゲートウェイ Pod は今回は agent3 の `scf7v`(17%)— 前の三つと違い最後に起動した Pod ではない。リクエストは 4 つの Pod に均等(前の回の Pod ごと 374 · 478 · 430/秒)— 偏りでも年齢でもなく、飽和段で Pod が一つずつ交代で経験する(未解決、再起動にはつながらない — B-103)。

最後のプロファイル(catalog、935/秒 — 新しいイメージ): JSON 17.6% · Tomcat 17.5% · Spring 16.2% · TLS 13.1% · Netty 11.6%。応答の書き出しの分は 17.2 → **11.9%**、キャッシュ値の復元の `readTree` は 2.3 → **0%**。残る最大の塊は **在庫表示**(`StockAvailability`、包含 **20%**)— 一覧 · 詳細の応答ごとに二つの照会(サイズごとの現在数量 · 有効な予約の合計)をそれぞれのトランザクションで PostgreSQL(TLS)へ送る(Hibernate 15% · ドライバ 10% · DB 側 TLS 8%、包含)。→ 二つの照会を一つにまとめた(2026-10-24、`ProductSizeRepository#liveAndHeld` — `UNION ALL`、値は同じ · SQL 一つ、`StockAvailabilityQueryTest`)。Pod 内 1 秒の在庫キャッシュは画面が 1 秒まで遅れる決定なのでやらなかった。

### 結論 — 実習クラスタの容量測定(2026-10-18 〜 10-24)

browse `capacity-steps`(毎秒 100 → 500 の到着率、段ごと 10 分、商品 1 万、応答上限 5 秒)で成功したリクエスト:

| 回 | 変えたもの | 成功したリクエスト | 失敗 | 何を学んだか |
|---|---|---|---|---|
| 10-23 00:16 | 3 · 3 · プール 5(基準) | ~310 万 | 30 〜 35% | ゲートウェイの liveness が負荷中の遅い応答で Pod を殺し再起動が広がった → B-103 |
| 10-23 19:48 | リクエストごとの例外 · ログ · リーク検出を止める(B-104) | 310 万 | 31.5% | ゲートウェイ CPU −21 〜 30% — しかし天井は catalog |
| 10-23 21:39 | メソッドごとの実行時間ログを止める(B-105) | **342 万 (+10%)** | 23.0% | catalog のログが CPU 9.1% だった |
| 10-23 22:57 | プール 10 | 339 万 | 24.9% | 待ちは消えたが同時に働くリクエストが増え CPU だけ多く使った → プール 5 |
| 10-24 00:22 | ゲートウェイ 4 | 339 万 | 32.0% | 天井が catalog へ — 同時呼び出しの上限だけ増え列が長くなった |
| 10-24 01:48 | catalog 4 | 353 万 (+4%) | 27.3% | Pod あたりの処理が減った — ホスト 1 台のコアを分けるだけ(Pod 数の測定はここで止める) |
| 10-24 03:49 · 12:19 | 一覧応答はカードのフィールドだけ · Page を一度で読む | **392 万 · 405 万 (+11 〜 15%)** | 19.4 · 18.8% | 同じ CPU でより多く — catalog p95 197 → 112 〜 117ms(300 段) |

- **天井**: 300 · 400 段(毎秒 1,500 〜 2,000 到着)は catalog の CPU(Pod あたり 1 コア)、500 段はゲートウェイ(CPU 1.00 · p95 3.6 〜 3.8 秒)。成功は毎秒 ~1,400 で止まる。
- **効いたのはすべてリクエスト一件の CPU を減らしたもの** — リクエストごとのログ · 例外 · 二重パース · 載せなくてよいバイト。コネクションプール · レプリカ · 同時呼び出し上限は、飽和した資源の前の列を変えただけ(リトルの法則)。
- **崩れ方は直した**: あふれればバルクヘッドがすぐ 503 · 再起動 0(B-103)· 観測が先に死なないように(B-102、観測 VM の標本 1%)。
- **残るもの**: 在庫表示の照会(20%)、飽和段でのゲートウェイ Pod 一つの GC 負担、ユーザーサービスの C2 コンパイル停止(§2.8)。本番(OCI 単一ノード)は実習よりコアが少なく同じ順で詰まる — これらの修正は次のデプロイに入る。
  🕰️ 在庫表示の照会は同じ日に一つにまとめ(`ProductSizeRepository#liveAndHeld`、すぐ上のプロファイルの節)、この節の修正はすべて 2026-10-24 のまとめリリース `4415e498565c` で本番に入った。ゲートウェイの GC 負担 · C2 コンパイル停止はまだ開いている。

**spike 三回(2026-10-19)の読み。** 平常の 10 倍を 20 秒で受ける spike は、この実習クラスタでは HPA だけでは吸収できない。
① HPA の反応(CPU 指標 → 判断 → Pod 起動)がピーク後 ~65 秒、最大まで ~95 秒 — 3 分のピークの半分がその前に過ぎる。
② 新しい JVM は準備でき次第自分の分を受けるが遅く、入った瞬間に全体の処理量を落とす(HPA 最大 6 の回の 30 秒)。
③ ゲートウェイだけ増やすと catalog への同時呼び出し(ゲートウェイ数 × バルクヘッド 25)が増え、飽和した catalog の中に列ができるだけ(先に 6 の回 — 35.71%)。
④ ゲートウェイのバルクヘッドは下流の**サービス**ごとに一つなので、起動したばかりの遅いインスタンスへの呼び出しが枠を占めると暖まったインスタンスも遊ぶ(先に 6 の回の 00:47 — 新しい catalog の Pod 一つだけが働いた)。
⑤ その次の天井は catalog 3 つ(Pod あたり 1 コア · DB プール 10 — yml の 5 は効いていなかった、直したイメージから 5)。良かった点: あふれた分は待たずにすぐ 503(バルクヘッド)· 回路のオープンは新しい Pod で短時間だけ ·
負荷が下がると 10 秒以内に正常 — 溜まって崩れない。次の候補: 新しい Pod を暖めてから受ける · catalog の最大とリクエストあたりの費用 · ピークが予想されるなら先に増やす(`replicas load`)。

**2026-10-18 browse(`704c6c53`、流入制限を上げた — 初の有効な回)の読み。** Grafana(15 秒間隔)で段ごとに: 25 反復/秒(リクエスト ~125/秒)と 50(~250/秒)はゲートウェイ · catalog の p95 が 30ms 台で平らだった。100(~500/秒)に上がると catalog の HikariCP 待ちが 0 → 26 〜 30、Tomcat の忙しいスレッド 2 → 46、catalog p95 31 → 390ms に跳ね、同じ 1 分にゲートウェイの 5xx が 毎秒最大 30 だった(catalog は 5xx 0 — ゲートウェイが出したエラー)。待ちが解けると(08:57:45)5xx も止んだ。最初の 1 分の p95 0.5 〜 0.67s は暖機(JIT · キャッシュ)。→ このデータ · レプリカ(catalog 2)で browse のエラー < 1% の上限は 50 〜 100 反復/秒の間、先に詰まるのは catalog の DB コネクションプール(5)。**直したもの — ゲートウェイのバルクヘッドを隠れた既定値ではなく測って決めた値に(2026-10-18)。** 最初は 100(Pod あたり ~250/秒 × 受け入れる応答 0.4 秒)に上げたが、同じ条件(レプリカ 2)で測り直すと悪かった: 失敗 1.06 → 1.71%、p95 267 → 814ms、p99 506 → 1,498ms。100 の段でバルクヘッドの残りスロットが 0 まで下がり、catalog の忙しいスレッド 128 · DB コネクション待ち 113 · catalog p95 1.3 秒 — CPU(1 コア)が先に詰まる下流で上限を上げると処理量は変わらず下流の中に列ができるだけで、遅延が延びるほど掛かっている呼び出しが増え(リトルの法則)、より大きな上限もいずれあふれる。だから上限は「下流が正常なときの応答時間」で決める: Pod あたり ~250/秒 × 正常時の応答 ~0.1 秒(p95 30ms 台の数倍)≈ **25**(待ち 0)— 結果として以前の既定値と同じだが、今は測って決めた値で、設定(`resilience4j.bulkhead.configs.default`、`GATEWAY_BULKHEAD_MAX_CONCURRENT`)と根拠が残る。容量が足りなければ上限ではなく Pod を増やす(レプリカ 3: 0.14%)。`GatewayBulkheadTest` が実際のコンテキストのサーキットブレーカーで同時呼び出しを掛け、変数で与えた上限(40)がそのまま掛かるか · 超えればすぐ止めるか · 指標(`resilience4j_bulkhead_max_allowed_concurrent_calls` · `resilience4j_bulkhead_available_concurrent_calls{name=…}`)を見て、既定値 25 · 待ち 0 は設定ファイルで見る — 設定を消すか既定値を 100 にすると失敗する。

**レプリカの実験(2026-10-18、`replicas load` — catalog · ゲートウェイ 2 → 3、プールは 5 に戻した)。** 同じ段(25 → 50 → 100 反復/秒)· 同じデータで失敗 1.06% → 0.14%(閾値 1% を初めて通過)、p95 267 → 194ms、p99 506 → 378ms。プールを大きくすると悪化し(2.17%)、Pod を増やすと良くなった — ボトルネックがコネクションではなく Pod あたりの CPU(1 コア)だったことと合う。変えた直後の smoke 一回(10% 失敗)と browse 二回(setup で停止、exit 107)は新しい Pod の暖機前だった — smoke を再び通ってから測った回が上の数値。残り: この回の CPU(3 Pod で 1.0 を下回ったか)と残った 5xx 205 件の時点、ゲートウェイのバルクヘッドを隠れた既定値(25)ではなく根拠のある値に。

**プールの実験(2026-10-18、`pool load 10`)— 仮説は外れた。** プールを 10 に増やすと(実際に 10 個を使い切った)100 反復/秒の段の 503 が 1,475 件 → 3,180 件に増えた。同じ 1 分に catalog の `process_cpu_usage` が 0.98 〜 0.999、ゲートウェイが 0.89 〜 0.97 — 両サービスとも CPU 上限(`limits.cpu` 1000m、JVM から見えるコア 1)に張り付いていた。コネクション待ちはプールが小さいからではなく、CPU が足りずリクエストがコネクションを長く握ったために生じ、プールを大きくすると同じコアで同時に走るリクエストが増えて一つずつが遅くなる。→ この実習クラスタで browse の上限を決めるのは **catalog とゲートウェイの CPU(Pod 2 個 × 1 コア)** だ。ゲートウェイもリクエスト ~250/秒で 1 コアを使い切る(入ってくる TLS · 出ていく TLS · 流入制限の Redis 呼び出し)。次: レプリカ(HPA 最大 3)を先に増やして同じ条件で — HPA はリクエスト(250m)比 70% なのですぐ増えるが、新しい Pod の起動 · 暖機(1 分以上)が 100 の段(2 分)より遅い。その回のレプリカ数は `count by (service) (up{job="spring-actuator", environment="demo"})` で時間軸で見る。

**5xx の正体 — ゲートウェイのバルクヘッド(同時呼び出し上限 25)。** ステータスコードはすべて 503(1,475 件、ほかの 4xx · 5xx は 0)、ゲートウェイのログの fallback 例外は
すべて `io.github.resilience4j.bulkhead.BulkheadFullException`(二つの Pod で 333 行 — ログが 503 の数より少ない理由は別に見る)。Spring Cloud CircuitBreaker 3.3 は
`resilience4j-bulkhead` がクラスパスにあるとサーキットブレーカーの名前ごとにセマフォのバルクヘッドを被せ、設定しなければ `maxConcurrentCalls` 25 · 待ち 0 —
こちらの設定(`resilience4j.circuitbreaker` · `timelimiter`)にバルクヘッドがなく、その既定値のままだった。リトルの法則でゲートウェイの Pod 一つが catalog に同時に掛ける呼び出し数 =
毎秒リクエスト(~250)× catalog の応答時間: 31ms のとき ~8、DB 待ちで 100 〜 390ms になると 25 を超え、あふれた分がすぐ 503(タイムアウトの 504 · サーキットの開放ではない)。
→ バルクヘッドは catalog が遅くなったとき待たせずにすぐ切る**負荷遮断**として働いた。先に直すのは catalog が遅くなった原因(DB コネクション待ち)で、
バルクヘッドは隠れた既定値の代わりに根拠のある値を設定に書く(Pod あたりの目標毎秒リクエスト × 許容する応答時間)。

**2026-10-18 の初回(`2ec90f02`、商品 1 万 · ユーザー 200)— 無効。** 流入制限が既定値(毎秒 20 · バースト 40)のままだった: Grafana で catalog が受けた
リクエストは browse · spike の間ずっと毎秒 20 〜 23 で、ゲートウェイは毎秒 433 〜 759 を受けていた。browse の失敗 138,046 件のうち 137,981 件、spike の 165,543 件のうち
164,696 件が 429 — サービスの容量ではなく制限値を測った。order も非ログインの catalog 経路(product · cart_info)の失敗がちょうど 429 の数(4,162)だった。
それでも読めたこと(測り直すときに確かめる):

- 制限に掛からなかったログイン経路(order · cart — ユーザーごとのバケット)は、order の到着率毎秒 20 で `order_create` p95 106ms · `cart_add` p95 105ms ·
  購入一回(7 段階)p95 2.0s、5xx 0、HikariCP 待ち 0。
- 429 を返す経路だけでもゲートウェイの手前が詰まった: browse の最高段(毎秒 100)で VU が 50 → 400(上限)に跳ね p99 2.1s · 最大 15s、
  spike(毎秒 200)は VU 800 の上限 · 送れなかった反復 11,370 · p95 3.9s、ゲートウェイの 5xx 最大毎秒 4.6。ゲートウェイの CPU · Redis(流入制限の保存先)·
  loadgen のどこかはこの回からは分からない — 制限を上げた再計測でゲートウェイの処理中リクエスト数 · 5xx と一緒に見る。
- `cart_add` の 429 以外の失敗 464 件(14%)は原因未確認 — 再計測でステータスコード別に見る。

## 6. 限界 — 正直に

- 実習クラスタは デスクトップ一台の上の VM だ — ノード間の遅延はデータセンターに近いが、ディスク・CPU は一台の機械を分け合う。
- お客さまの IP がすべて同じ(k6 一台)— 本番の IP ごとのバケット・キャッシュの分布とは違う。
- 決済は銀行振込(外部呼び出しなし)だけを測る。カード・PayPal はプロバイダーのサンドボックスの速さを測ることになる。
- 商品画像はプレースホルダー一枚だ(デモには画像ストレージがない)— 画像の転送量は測らない。
- 一覧は PostgreSQL 検索だ(`SEARCH_ENGINE=postgres`、k8s/10 — デモも変えない)。Elasticsearch の検索は測らない。
- データ規模モードの検索の組み合わせ(カテゴリ × ページ `DEEP_PAGES` · 名前検索語 16 個)は有限で、数分後には `search_cache`(60 分)から返る — 商品数の影響が最後まで見えるのはランダム id の詳細(`product_cold`)だけで、検索のデータコストはキャッシュを空にした後の最初の数分にしか見えない(2026-10-19 の 100 万の回)。

## 7. ガード

- `LoadK6ScriptTest` — シナリオのすべての API パスを画面(frontend/src)も呼び、先頭のセグメントがゲートウェイのルートだ・JSON の検査・データ規模モードの id 範囲 = ops/44・検索語は生成器の名前に・その変数を k6 へ渡す(数字だけ)・本番アドレスの拒否・
  パスワードは環境変数でだけ・k6 の終了コード(しきい値 99)を保つ・`limits` は本番クラスタで拒否・contention は回ごとに受け付けた注文 ≤ 在庫を閾値に、在庫不足の 400(本文が \uXXXX でも)を失敗に数えない・`stock` は実習クラスタでのみ、最初の値を残して戻す。
- `LoadQueueScriptTest` — キューはいまの k6 が終わってから始まる · 回の順番と RATE · 99 で終わっても次の回 · 戻し(`CLEANUP=0` ならそのまま)· kubectl のない機械は回だけ · 二つ目のキューは拒否。
- `CpuProfileScriptTest` — 本番クラスタ · 空の APP_PUBLIC_URL は入れる前に拒否 · 決めたリクエスト/秒を超えるまでサンプルを始めない · まとまりは葉に最も近い既知のまとまり(JDK は呼んだ側、Java のクラス名を GC · JIT と数えない)· Pod 内に結果がなければ古いファイルなしで失敗 · 負荷が来なければサンプルなしで止まる。
- `RateLimiterPlacementTest` — 既定の制限は環境変数でだけ変わり、ログインの制限はそのまま、マニフェストにはその変数がない。
- `DemoOverlayTest` — デモのイングレスがすべてのゲートウェイ接頭辞をゲートウェイへ(https・検証)。
