# 112. Elasticsearch 商品検索の設計 — フィルター · ファセット件数 · 並べ替え · フォールバック

> 状態(2026-12-31): **本番 100%** — 10%(12-29) → 50%(12-30) → 100%(12-31)、フォールバック 0 · 索引失敗 0(docs/85 §0)。
>
> 状態(2026-12-04): **P1 実装 — いつでも切り替え可能**(§13)。ES 経路(条件 · 順序 · ページを ES で、カードは主キー) · キュー(V33) · リレー · 世代再索引 · 要求ごとのフォールバック · アラートがコードにある。本番は ES がなく(`SEARCH_ENGINE=postgres`)フラグ 0% — 動作の変化なし。残り: メニュー件数(P2) · 並べ替え · カーソル(P3) · カードを ES から · 突き合わせ · 実習負荷(P4)。本番の置き場所はデータノードに決めた(§8 — `ops/71`)。
> 根拠: PostgreSQL 経路の残る限界とその測定は [docs/106 §9](106-daily-prod-traffic-test.md)、測定クエリは [docs/111](111-search-measurement-queries.md)、以前の ES 作業は [docs/13 §3](13-secrets-dbha-es-search.md) · [docs/07](07-catalog-search-improvements.md) · [docs/50 §7](50-browse-analysis.md)。

---

## 0. 要約

- **何を**: 商品一覧 · フィルター · 名前検索を ES の 1 回のクエリで — フィルターは SKU 行単位(nested)、メニューの件数は集計(aggregation)、選んだ条件は `post_filter`、並べ替えはサーバーで、ページは `search_after`。カードに必要なフィールドは ES ドキュメントから直接取り出し、PostgreSQL `IN` のハイドレーションをなくす(在庫だけ今どおり 1 クエリ)。
- **真実は PostgreSQL のまま。** ES は作り直せる読み取りモデル — 索引は同じトランザクションの小さなキュー行(アウトボックス) → リレーが bulk で、1 日 1 回の突き合わせ、全体再索引は新しい世代のインデックス + エイリアスを一度に切り替え。
- **フォールバック**: ES が失敗したらそのリクエストは今の PostgreSQL 経路(フィルターキー)。機能フラグ `catalog.search-engine` の割合で本番に入れる。
- **出発点**: このブランチの ES は**名前検索の id 候補(≤ 1,000)だけ**を返す。フィルター · nested · キュー · 突き合わせは分かれたES ロードマップのブランチ(2026-11-05、既定ブランチより 457 コミット遅れ · コミット二つ)にすでにある — それを移し(マイグレーション番号 V25 → V33)、この文書の差分を足す。
- **決めること(ユーザー)**: 本番 ES を置く場所(§8) · 本番のフィルターキー埋め(WAL 約 30GB)を ES の前にやるか(§10)。

## 1. なぜ — 商用ショッピングモール基準で残るもの

docs/106 §9 の評価で、PostgreSQL 経路では高くつくかできないもの五つ:

| # | 限界 | 商用基準 | ES では |
|---|---|---|---|
| 1 | フィルターキー埋め — 商品行を書き直して WAL 16KB/商品(本番 200 万 ≈ 30GB、スタンバイスロット上限 10GB) | 索引は元の書き込みに負担をかけない | 索引は DB の外 — DB の書き込みはキュー行一つ(数十バイト) |
| 2 | メニューに件数がない · 選んだ条件で他のメニューが絞られない | 「赤 (120)」 · 0 件の組み合わせは選ぶ前に分かる | `terms` 集計 + `post_filter`(disjunctive faceting) |
| 3 | 冷えたバッファで 1 〜 2 秒(SLO `catalog-search` 95% ≤ 1 秒の境界) · まれな組み合わせはまだ計画に頼る | p95 数百 ms、組み合わせに関係なく同程度 | 転置索引の積集合 — まれな組み合わせほど速い(実測: ES 自体 2 〜 5ms、docs/13 §3) |
| 4 | 並べ替えが新着順だけ(画面のおすすめ · 人気 · 新商品 · 売れ筋 `sort` をサーバーが**無視**)、深いページは後ろ向きの走査 | 価格 · 人気 · 評価の並べ替え、無限スクロールが深くても同じ速さ | 並べ替えフィールド + `search_after` |
| 5 | 名前検索の質 — trigram · 2 文字片、関連度なし | 形態素 · 関連度 · 誤字 | nori · kuromoji(設定にすでにある) · 関連度 · ファジー |

今の PostgreSQL 経路の 503 の形は 2 秒以内に閉じ(実習、キー有効)、本番デプロイ(2026-12-04 `87ddab5add7d`)後のお客様画面の 503 はまれな重なり(カテゴリ + サイズ + 色 · カテゴリ + 性別 — キーを埋めて有効にすると閉じる)だけが残った。ES は 503 を閉じるためではなく、**2 · 4 · 5 と 1 のコスト**のためである。

## 2. 今あるもの

### 2-1. 既定ブランチ(このリポジトリの本番コード)

| 部分 | あるもの | 足りないもの |
|---|---|---|
| ドキュメント `ProductDocument` | 名前 · 説明 · ブランドの韓/英/日マルチフィールド(nori `decompound_mode: mixed` · kuromoji · standard)、`category`(名前 keyword)、nested `subcategories` · `skus`(sku · color text · price · discount)、rating · shipping · createdAt | サイズ · 色 keyword · ブランド keyword · 詳細 · 表示価格 · カテゴリ id。`price` は最初のサイズの定価一つ |
| クエリ `EsProductSearchService` | `multi_match` `cross_fields` + `AND`(名前^3 · ブランド^2 · 説明)、`_source` は productId だけ、`track_total_hits: false` | フィルター · 集計 · 並べ替えなし — id 候補 1,000 個を PostgreSQL `IN` へ |
| エンジン選択 | `SearchEngineSelector` — フラグ `catalog.search-engine`(既定 0% · デモ 100%)、検索語のハッシュで分ける、検索語がなければ PostgreSQL。ES 失敗なら LIKE へ(警告ログ) | フィルターだけの検索は ES に行けない |
| 全体再索引 | `indexingJob`(Spring Batch 8 ステップ → `aliasRollOverStep`)、`POST /api/products/sync` · Redis `ReindexLock`、`ops/03` | 商品以外の七つのインデックスは動的マッピング · エイリアスを替えない。実測 1,000 万: 実習ノード約 3 分 · 別の実習ホスト(catalog 1 コア) 1 時間 51 分(docs/13 §3) |
| 増分索引 | `ProductIndexService` — 保存後の同期書き込み(失敗したら警告 1 行) | 在庫 · 企画展価格 · 手で直した DB は反映されない、キュー · 突き合わせなし |
| インフラ | `k8s/90` ES 9.5.8(2026-12-27 — その前は 8.15.5) 単一ノード · nori/kuromoji プラグイン · ヒープ 1g · セキュリティ無効、デモの上書きはデータノード · ヒープ 3g | 本番にはない |

### 2-2. 分かれたES ロードマップのブランチ(R-C1 〜 R-C4、そのブランチの docs/07 §5)

- ドキュメント: `pid`(long) · `categoryId` · `subcategoryIds` · `details`(keyword) · `brand.raw` · **`variants` nested(サイズ行ごとに size · color · price · shownPrice)** · `eventRate` · `updatedMillis`。
- クエリ `EsSearchQuery` — PostgreSQL `buildSearchPredicate` と同じ意味(サイズ · 色は前方一致、ブランド · 詳細は wildcard)、関連度 → 新着の並べ替え、1 ページ + 1、結果ウィンドウ 10,000 を超える深さは PostgreSQL。
- 索引: 同じトランザクションの `search_index_queue` 行 → `SearchIndexRelay`(2 秒 · リース 2 分 · `SKIP LOCKED` · トランザクション外の bulk · 5 秒 × 2ⁿ 最大 1 時間) · `SearchIndexReconciler`(毎日 05:20 UTC · 1 ポッド — `updatedMillis` · 抜けたドキュメント · ES にだけあるドキュメント · 企画展率)。企画展ルールの変更 · 再索引中の変更もキューへ。
- アラート `CatalogSearchIndexFailing` · `CatalogSearchIndexStalled` · `CatalogSearchEsFallback`、テスト `EsSearchRoadmapIntegrationTest`(コンテナ) など。
- メニュー(ファセット)は PostgreSQL のままだった。

### 2-3. オートコンプリートのエイリアス方式(手本)

`autocomplete-service` の `EsSuggestEngine` — 世代インデックス `ac-suggest-<時刻>` を明示的な設定 · マッピング · `_meta`(版 · 作成時刻 · 件数)で作って bulk → `_refresh` → `_aliases` 1 回(古いものを外す + 新しいものを付ける) → 古い世代を削除。catalog バッチのエイリアス切り替え(最初のインデックス一つだけ外して消す)よりきれい — 商品インデックスもこの方式で。

## 3. 範囲

**やる**: 一覧 · フィルター · 名前検索を ES 1 回で · メニュー件数 · 選んだ条件ごとのメニュー · 並べ替え四つ(新着 · 価格の安い/高い · 人気 · 評価) · `search_after` ページ · カードを ES から · キュー索引 · 突き合わせ · 世代再索引 · フォールバック · 指標 · アラート · 実習測定 · 本番の割合切り替え。

**やらない(後回し)**: オートコンプリートを ES completion に(docs/105 §13 — 別) · ベクトル · 意味検索(docs/103) · パーソナライズ · 検索記録による関連度学習(docs/103 段階 0 の記録を使うのは次) · 複数ノード ES · ホーム · 商品詳細(PostgreSQL + キャッシュのまま)。

## 4. インデックス

1 商品 = 1 ドキュメント。エイリアス `products-read`(検索) · `products-write`(リレー) — 再索引中は二つが別の世代を指すことがある(§6-3)。

### 4-1. 設定

| 項目 | 値 | 理由 |
|---|---|---|
| シャード · レプリカ | 1 · 0 | 単一ノード · 本番 200 万ドキュメント(nested を含め約 700 万 — 1,000 万で 3,700 万、docs/13 §3) — シャード一つで十分、作り直せるのでレプリカなし |
| `refresh_interval` | 普段 1s · 全体再索引中 -1 → 終わったら 1s + `_refresh` | 索引遅延の目標(§6) |
| アナライザー | `korean_analyzer`(nori mixed) · `japanese_analyzer`(kuromoji) · standard — `es-settings.json`、どちらも `cjk_width` · `lowercase`(2027-01-01 — なかったため言語を混ぜた検索が 0 件だった、docs/103 §3) | |
| ノーマライザー | `lc` = lowercase + NFKC(`icu_normalizer` がなければ lowercase だけ — アプリが先に NFKC をかける、docs/60 §14) | メニューの値 · フィルターキーと同じ小文字の完全一致 |
| `dynamic` | `strict` | 知らないフィールドは索引失敗として表に出す(今は動的マッピングが黙って作る — CAT-9) |
| `_meta` | マッピングの版 · 作成時刻 · 元の件数 | 突き合わせ · エイリアス切り替え前の点検 |

### 4-2. フィールド

| フィールド | 型 | 使う所 | 元 |
|---|---|---|---|
| `pid` | long | 並べ替えの末尾(同値の決着) · `search_after` · 突き合わせ | `product.product_id` |
| `status` | keyword | `DELETED` は索引しない · `SOLD_OUT` は残す(今の PostgreSQL と同じ) | |
| `name` · `description` · `brand` | text(韓/日/英マルチフィールド) | 名前検索(今の `SEARCH_FIELDS` のまま) | |
| `nameKo` · `nameJa` | text(nori · kuromoji) | 韓国語 · 日本語の名前の別名(catalog V27、docs/105 §16) — 今は PostgreSQL だけが見る | |
| `brandKey` | keyword(`lc`) | ブランドフィルター · メニュー集計 | |
| `categoryId` · `subcategoryIds` | long · long[] | カテゴリ · 下位フィルター · カテゴリ集計 | |
| `details` | keyword[](`lc`、`名前=値` — `style=organic cotton`) | 詳細フィルター(性別 · スタイル · 素材) · メニュー集計 | V32 の `d:` キーと同じ形 |
| `variants` | **nested** — サイズ行ごとに `color`(keyword `lc`) · `size`(keyword `lc`) · `price`(scaled_float 100) · `shownPrice`(scaled_float 100) · `skuId` | 色 · サイズ · 価格を**同じ行で** · 価格の並べ替え(nested sort min/max) · 色 · サイズ集計(`reverse_nested` で商品数) | `product_sku × product_size × product_color` |
| `colorKeys` · `sizeKeys` | keyword[](`lc`) | 色だけ · サイズだけを選んだ検索(nested なし — 安い) | V31 の `c:` · `s:` と同じ値 |
| `minShownPrice` · `maxShownPrice` | scaled_float | 価格の並べ替え(nested の並べ替えより安い) · 価格帯の集計 | variants から |
| `eventRate` | byte | 突き合わせ(企画展率が変わったか) | `EventPricing.Rules.rateOf` |
| `rating` · `shipping` | float | 評価 ≥ · 送料 ≤ · 評価の並べ替え | |
| `sold` | long | 人気 · 売れ筋の並べ替え | サイズ行の販売の合計(`updateSoldValue`) — **キューに入れる周期は §6-2** |
| `createdAt` | date | 新商品の並べ替え(今の「新着」は `pid` 順 — 同じ) | |
| `card` | object、`enabled: false`(保存だけ、索引しない) | カード応答 — `ProductCardResponses` の許可リスト(id · name · slug · status · skus の id · images · discount · color · sizes(size · price)) | 応答の形のまま |
| `updatedMillis` | long | 突き合わせ · 古い書き込みのふるい(外部バージョン) | キュー行の時刻 |

- **表示価格(`shownPrice`)** = `round(price × (100 − min(max(常時割引, 企画展率), 100)) / 100, 2)` — PostgreSQL の検索式 · カードの `eventPricing.apply` と同じ式(ロードマップブランチの `EventPricing.Rules.rateOf`)。企画展ルールが変わったらその商品 · カテゴリのドキュメントをキューへ(§6-2)。
- **在庫は入れない** — 注文ごとに変わり、ドキュメントを書き直し続けることになる。カードの在庫は今どおり応答ごとに `ProductSizeRepository#liveAndHeld` の 1 クエリ。品切れ商品を除くフィルターが必要になったら `inStock` boolean を状態が**変わったときだけ**入れる。
- **`variants` の大きさ**: 本番のデモデータで商品あたりのサイズ行の数(実習 1,000 万でサイズ 2,950 万 — 商品あたり約 3)なので、nested ドキュメントは商品の約 3 〜 4 倍。インデックスの大きさは実習で測る(§9 P4)。

## 5. クエリ

### 5-1. 条件 — PostgreSQL 経路と同じ意味

| 条件 | 今の PostgreSQL | ES |
|---|---|---|
| 検索語 | `search_key` LIKE + V29 の 2 文字片 | `multi_match` `cross_fields` `AND`(名前^3 · 別名^3 · ブランド^2 · 説明) — 関連度 |
| カテゴリ · 下位 | id の一致 · リンクの EXISTS | `term categoryId` · `term subcategoryIds`(別の上位の下位は 0 件 — 今どおり問い合わせない) |
| ブランド | 小文字の前方一致 | `terms brandKey`(完全一致 — 画面はメニューの値を送る。フィルターキーも同じ決定、`b6c166719`) |
| 色 · サイズ(価格なし) | キー `&&` または SKU EXISTS | `terms colorKeys` · `terms sizeKeys`、両方なら `variants` nested の同じ行 |
| 価格(+ 色 · サイズ) | SKU EXISTS — 定価の事前ふるい + 表示価格 | `variants` nested: `range shownPrice`(+ 同じ行の color · size) |
| 詳細 | `name = ? and lower(value) = ?` の EXISTS · キー `d:` | `terms details`(項目内は OR · 項目同士は AND — 今と同じ) |
| 評価 · 送料 | `≥` · `≤`(分からない送料は外れる) | `range`(フィールドなしは外れる) |
| 状態 | `<> 'DELETED'` | 索引しない |

すべて `bool.filter`(スコアなし · キャッシュされる)。検索語だけ `must`。

### 5-2. メニュー件数 — disjunctive faceting

お客様が「赤」を選ぶと結果は赤だけだが、**色メニューは他の色の件数も**見せないと選んだものを変えられない。方法:

```
query       = 検索語 + カテゴリ + 下位(メニューの範囲を決める条件)
post_filter = 選んだブランド · 色 · サイズ · 詳細 · 価格 · 評価(結果だけを絞る)
aggs:
  brand   : filter(選んだもののうち「ブランド以外」すべて) → terms brandKey
  color   : filter(… 「色以外」すべて) → nested variants → terms color → reverse_nested(商品数)
  size    : 同じ形
  details : filter(… 「その項目以外」すべて) → terms details(項目の接頭辞 `gender=` などで画面が分ける)
  price   : filter(… 「価格以外」すべて) → range minShownPrice(画面の価格欄の分)
```

- 件数は商品数(色 · サイズは `reverse_nested`)。`terms` の `size` はメニューが見せる分だけ(ブランド 50 · 色 50 · サイズ 30 · 詳細は項目ごとに 20) — 精度の警告(`doc_count_error_upper_bound`)はシャードが一つなので 0。
- **最初のページだけ**集計を付ける(`includeFilters` — 今と同じ約束)。次のページは `size` だけ。
- 選んだ条件と関係ないカテゴリ単位のメニュー(今の `SearchFilterFacets` の 6 時間キャッシュ · 事前埋め · 1 ポッド計算)は ES 経路では要らない — PostgreSQL フォールバックのときだけ使う。

### 5-3. 並べ替え · ページ

| `sort`(画面がすでに送っている) | ES の並べ替え | 末尾 |
|---|---|---|
| なし · `recommended` | 検索語があれば `_score` desc、なければ `pid` desc | `pid` desc |
| `newest` | `pid` desc(= 今の「新着」) | |
| `price_asc` · `price_desc`(新規) | `minShownPrice` asc · `maxShownPrice` desc — 価格フィルターがあれば nested sort(該当行だけ) | `pid` desc |
| `popular` · `topSelling` | `sold` desc | `pid` desc |
| `rating`(新規) | `rating` desc | `pid` desc |

- ページは **`search_after`**: 応答に次ページのカーソル(最後のドキュメントの並べ替え値 — base64)を載せ、画面は次のリクエストで `cursor` として返す。`page` だけが来たら(古い画面 · リンク) 先頭 10,000 以内は `from` · その外は 400。無限スクロールなので PIT(point in time)は使わない — スクロール中に新商品が挟まると 1 行重なったり抜けたりすることがある(商用ショッピングモールでよくある動作、並べ替えの末尾 `pid` で同じ行の繰り返しはない)。
- 件数: `track_total_hits: 10000` — 画面は「1 万件以上」まで正確な数を見せられる(今は「1 ページ + 1」)。最初のページだけ。
- PostgreSQL 経路でも `sort` を受けるかは別(§10) — フォールバックのとき順序が新着順に変わるのは許容。

### 5-4. 応答

- カードは `_source.card` から(ハイドレーションなし) — 同じ `SearchResultDto` の形。在庫(`quantity` · `onHold`)だけ `liveAndHeld` の 1 クエリで埋める。
- 価格はドキュメントの `shownPrice` ではなく、応答時に今どおり `eventPricing.apply` — 企画展が変わった直後のドキュメント遅延が画面の価格に見えないように(フィルター · 並べ替えだけがドキュメントの値)。
- 2026-11-20 のデモ実測で ES 自体 2 〜 5ms · 応答 0.7 〜 2.8 秒だったのは PostgreSQL `IN` のハイドレーション + メニュー計算だった(docs/13 §3) — どちらもこの設計からなくなる。
- 検索結果キャッシュ(Redis `search_cache` 60 分)は ES 経路では短く(30 秒)するか切る — 索引遅延が目標内ならキャッシュのほうが鮮度を損なう。前段(Cloudflare) 30 秒はそのまま。

### 5-5. 時間上限 · 隔壁

- ES クエリの上限 800ms(`timeout` + クライアントの読み取り 1 秒)、接続 300ms。超えるか失敗したらそのリクエストは PostgreSQL 経路へ(§7)。
- ES 経路は DB コネクションを持たないので検索隔壁(`SearchBulkhead` — ポッドごとに 3 · フィルター 2)の外。代わりに ES の同時リクエスト上限(ポッドごとに 16)とサーキットブレーカー(common `UpstreamCircuitBreakers` — 接続 · タイムアウト · 5xx だけを数える)。

## 6. 同期

### 6-1. キュー(アウトボックス) — ロードマップブランチを移す

- 表 `product.search_index_queue(product_id, reason, enqueued_at, attempts, next_at, lease_until)` — **V33**(ロードマップの V25 はこのブランチの `V25__search_log` とぶつかる)。商品 · SKU · サイズ · 色 · 詳細 · 下位リンク · カテゴリ名が変わるトランザクションで `product_id` を 1 行(同じ商品は一つにまとめる — `ON CONFLICT DO UPDATE enqueued_at`)。
- 書き込みコスト: 行数十バイト + インデックス一つ — フィルターキーの商品行の書き直し(16KB)とは比べものにならない。
- `SearchIndexRelay`: 2 秒ごと · 一度に 500 · `SKIP LOCKED` のリース · トランザクションの外で PostgreSQL からドキュメントを作り直し(`SearchDocumentLoader` — 商品 500 個をクエリ四つで) `products-write` に bulk · 成功した行を削除 · 失敗は 5 秒 × 2ⁿ(最大 1 時間)。ドキュメントは常に**元データから作り直す**(イベントの内容を信じない — 順序 · 重複に強い)。
- 指標: キューの長さ · 最も古い行の年齢 · bulk 失敗 · 索引遅延(`enqueued_at` → bulk 成功)。

### 6-2. 何がキューに入るか

| 変わるもの | 入れる所 | 備考 |
|---|---|---|
| 商品の登録 · 修正 · 削除 · 状態 | `ProductService` の書き込みメソッド(今 `ProductIndexService` を呼ぶ 5 か所) | 削除はドキュメント削除 |
| SKU · サイズ · 色 · 詳細 · 下位リンク | 同じトランザクション | 管理画面 · 一括登録(`ImportFaultTolerance` のチャンクごと) |
| 企画展ルール | `EventPricing.refresh` が変わった商品 · カテゴリを見つけたらその商品をまとめて | カテゴリ一つなら数万行 — まとめて INSERT … SELECT |
| 販売数(`sold`) | **注文ごとには入れない** — 1 時間ごとに `sold` が変わった商品だけ | 人気順は 1 時間遅れてよい |
| 在庫 | 入れない(§4-2) | |
| デモ生成器 · `ops/69` のような大量 SQL | 入れずに、終わったら全体再索引 | キューのあふれ防止 |

### 6-3. 全体再索引 — 世代 + エイリアス

1. 新しいインデックス `products-<時刻>`(明示的な設定 · マッピング · `_meta`、`refresh_interval: -1`)を作り、`products-write` を**両方の世代**に(リレーが古い · 新しい両方に書く — 再索引中に変わったものが新しい世代から抜けないように)。
2. バッチが keyset で商品を読んで bulk(今の `indexingJob` の商品ステップ一つで — 商品以外の七つのインデックスは使わないのでなくす)。
3. 終わり: `refresh_interval: 1s` · `_refresh` → 件数の点検(`_count` = 生きている商品数 ± キューの長さ) → `_aliases` 1 回(`products-read` を新しい世代へ、`products-write` から古い世代を外す) → 古い世代を削除(一つは残して戻せるように — 次の再索引で消す)。
4. 時間: 本番 200 万なら実習の実測(1,000 万で 1 時間 51 分、catalog 1 コア)の 1/5 ≈ 22 分 — サイズ行の読み取りが最も長い。その間、検索は古い世代で正常。

### 6-4. 突き合わせ

ロードマップの `SearchIndexReconciler` のまま(毎日 05:20 UTC · 1 ポッド · Redis `SET NX`) — `updatedMillis` の比較 · PostgreSQL にだけある商品 · ES にだけあるドキュメント · 企画展率の違いをキューへ。ずれの数を指標に(`catalog_search_index_drift`) — 0 でなければ原因(キューに入れ漏らした経路)を探す。

## 7. フォールバック · 一貫性

- **リクエストごとのフォールバック**: ES のタイムアウト · 接続失敗 · 5xx · サーキットが開いている → 同じリクエストを PostgreSQL 経路で(フィルターキーのスイッチが有効ならまれな組み合わせも 2 秒以内)。応答ヘッダー `X-Search-Engine: es|postgres`(前段キャッシュのキーには入れない) · カウンター `catalog.search.es.fallback` · アラート `CatalogSearchEsFallback`(5 分で 5% 以上)。
- **フォールバックで変わるもの**: メニュー件数なし(カテゴリメニューのキャッシュ) · 並べ替えは新着順 · ページは `page`。画面は応答に件数がなければ今の形で描く。
- **書いた直後の読み取り**: 管理者が商品を直した直後、一覧に古い値が 1 〜 5 秒見えることがある — 管理画面 · 商品詳細は PostgreSQL なので影響なし。
- **ES がまるごとないとき**: フラグを 0% に戻せば終わり(`--config-only`、再起動なし — フラグは ConfigMap の監視)。

## 8. インフラ · 容量 — **A に決定(2026-12-04 ユーザー)**

本番 Ampere(4 OCPU / 24GB)は CPU requests がほぼいっぱい(3.8 〜 4.0)で、データノード(A1 2 OCPU / 12GB、テイント `ecommerce.io/data`)はスタンバイ専用と決めた(2026-11-29 — HPA 実験との兼用は選ばなかった、docs/107)。

| 案 | ES の場所 | 良い点 | 悪い点 |
|---|---|---|---|
| **A** | データノードにスタンバイと一緒に(ヒープ 2g · 上限 4Gi · CPU requests 500m) | 新しいコストなし、実習の上書きがすでにこの形 | スタンバイのディスク · メモリと取り合う — 再索引 · 大きな bulk のときスタンバイの再生遅延、ノード一つが死ぬと両方 |
| **B** | 新しい A1 ノード(2 OCPU / 8 〜 12GB) | 隔離 · スタンバイと無関係 | コスト(無料枠の外なら)、ノードがもう一つ |
| **C** | マネージドの Elastic Cloud | 運用負担なし · スナップショット · アップグレード | コスト · 外部接続(egress ポリシー · 遅延) — Amazon OpenSearch は ES 8 クライアントが拒否(docs/90 §1-1) |

- **決定(2026-12-04): A — データノード。** 配置は `k8s-overlays/es-data-node`(k8s/90 の ES ブロック + データノード · ヒープ 2g · 上限 4Gi · CPU 要求 500m · PVC 20Gi · セキュリティ有効 · 入ってくる接続は catalog · autocomplete の 9200 だけ)、手作業は `ops/71-es-data-node.sh`(`check` → `secret` → `apply` → `status`)。アプリはアカウント `search_app`(ロール `search-app-role.json` — `products-*` · `ac-suggest*` だけ、クラスターは monitor)で接続する(Secret `ecommerce/es-client` — なければ認証なし、実習 · デモ)。権限が足り、その外は 403 かはセキュリティ有効の ES コンテナ試験二つ(catalog `EsSearchAppRoleIntegrationTest` · autocomplete `EsSuggestEngineSecuredTest`)。再索引 · 大きな bulk の間はスタンバイの再生遅延(アラート `postgres-standby`)を一緒に見て、問題が見えたら B へ。
- 当初の推奨: **A で実習測定**(§9 P4 — スタンバイの再生遅延 · メモリ) → 問題が見えたら B。大きさの見込み: ドキュメント 200 万(nested 約 700 万) · インデックス数 GB — 実習で 1,000 万で測って割る。
- セキュリティ: クラスタ内の ES はセキュリティ無効(`xpack.security.enabled=false`) — 本番に上げるとき TLS · 基本認証(basic ライセンスは無料)を有効にし、catalog · autocomplete だけが入れるように NetworkPolicy(k8s/95 · 97 に ES 名前空間の規則)。秘密は SOPS(ops/62)。
- スナップショットはしない — PostgreSQL から 22 分で作り直せる。
- `vm.max_map_count ≥ 262144` をそのノードに(ops/45 の準備段階)。

## 9. 段階

| 段階 | やること | 終わりの基準 |
|---|---|---|
| **P0** 基準線 | 実習 1,000 万(フィルターキーを全部埋めて有効)で PostgreSQL 経路の形 12 個 · k6 browse 混合の p95 · 名前検索の品質サンプル 50 個 | docs/111 §3 に表 |
| **P1** 移植 | ロードマップブランチの二つのコミットを既定ブランチへ(V33 · 衝突の整理) + §4 のマッピング改編(keyword 完全一致 · `colorKeys` · `minShownPrice` · `card` · `sold` · エイリアス二つ) + 世代再索引(§6-3) | コンテナテスト — 同じ条件で PostgreSQL 経路と ES 経路の結果 id の集合が同じ(性質テスト — ランダムな組み合わせ 200 個)、変異確認 |
| **P2** メニュー件数 | §5-2 の集計 · `post_filter` · 画面の件数表示 · 0 件の値を薄く | テスト: 選んだ色に関係なく色メニューの件数が同じ · 件数 = その値をさらに選んだ結果の数 |
| **P3** 並べ替え · ページ | サーバーが `sort` を受ける · `search_after` カーソル · 画面の無限スクロールがカーソルで | 深いページ(500 ページ目)の遅延が最初のページと同じ |
| **P4** 実習負荷 · ゲームデイ | k6 browse(メニューの連続選択を含む) · 再索引時間 · 索引遅延 · ES を殺す(フォールバック) · データノードに同居させたときのスタンバイ再生遅延 | §11 の基準すべて |
| **P5** 本番 | ES の場所(§8) · 再索引 → フラグ 10% → 50% → 100%(1 日ずつ、毎日のトラフィック試験 docs/106 と比較) | SLO `catalog-search` を 99.5% → 99.9% に(docs/91) |
| **P6** 後 | オートコンプリート completion(docs/105 §13) · 検索記録で同義語 · 関連度(docs/103) · ベクトル | 別 |

## 10. 決めること

1. **ES の場所**(§8 A · B · C)。
2. **本番のフィルターキー埋め**(WAL 約 30GB · スタンバイ保護あり — docs/111 §1-5)を ES の前にやるか: やれば ES がないときのフォールバックもまれな組み合わせで 2 秒以内 · 今残る 503(S3 · S6 の形)がすぐ閉じる。やらなければその 503 は ES 100% まで残り、フォールバックのときも残る。→ **推奨: やる**(ES は P5 まで数週間、フォールバックはずっと使う)。
3. PostgreSQL 経路でも `sort` を受けるか — 価格の並べ替えは PostgreSQL では高い(表示価格が式)。推奨: フォールバックは新着順だけ。
4. カテゴリメニューのキャッシュ(`SearchFilterFacets` · `FacetWarmer`)を ES 100% の後も残すか — フォールバック用に残し、事前埋めの周期を延ばす。

## 11. 成功の基準(商用基準、実習 1,000 万 · 本番 200 万)

| 項目 | 基準 |
|---|---|
| 検索応答(サーバー、最初のページ + メニュー件数) | p95 ≤ 300ms · p99 ≤ 800ms(温まった状態)、冷えた最初のリクエスト ≤ 1 秒 — 組み合わせに関係なく |
| 503 · タイムアウト | 0(フォールバックを含む) |
| 索引遅延(キュー → 検索可能) | p95 ≤ 5 秒 · 最大 60 秒 |
| 突き合わせのずれ | 0(あればその経路を直す) |
| 全体再索引(本番 200 万) | ≤ 30 分 · その間も検索は正常 |
| フォールバック | ES を殺すと 1 秒以内に PostgreSQL へ · アラート |
| 結果の同等性 | 同じ条件の結果集合が PostgreSQL 経路と同じ(並べ替え · メニュー件数を除く) |

## 12. テスト · ガード

- コンテナ(ES 8.15.5 — 🕰️ 2026-12-27 からテストの既定イメージは 9.5.8、`EsTestImage` + 同じ名前の standard アナライザー — ロードマップの `es-settings-test.json`): 条件ごとの結果 · nested の同じ行(赤 S + 青 M の商品が「赤 M」に当たらない) · メニュー件数 · 並べ替え · カーソル · エイリアス切り替え中の検索 · キュー → ドキュメント · 突き合わせ。
- 同等性の性質テスト: ランダムな組み合わせ → 二つの経路の id 集合を比較(PostgreSQL 側は最後まで読む)。
- ガード: ドキュメントのフィールド = マッピング(strict) · カードのフィールド = `ProductCardResponses` の許可リスト(同じリストから作る) · キューに入れない商品書き込み経路の禁止(リポジトリの save を呼ぶサービスメソッドがキューも呼ぶか — ロードマップブランチのガードを移す)。
- 形態素の品質(nori · kuromoji)はテスト用 ES にプラグインがないので実習でサンプルで(P0 の 50 個)。

## 13. 実装状態 · 切り替え(2026-12-04 — P1)

本番のフィルターキー埋め(docs/111 §1-5)が走っている間に「いつでも切り替えられるように」作った部分。基準: **比率一つで行き来でき、ES がどんな状態でも客は結果を受け取る。**

### 13-1. あるもの

| 部分 | クラス · ファイル | 意味 |
|---|---|---|
| インデックス | `search/ProductSearchIndex` · `es/products-mapping.json` | 世代 `products-g<UTC>` · エイリアス `products-read` · `products-write`(再索引中は二世代 — エイリアスを解いてインデックスごとに bulk) · `dynamic: strict` · ノーマライザー `lc` |
| 文書 | `search/SearchDocuments` · `SearchDocumentLoader` | §4-2 のフィールド(`nameKo/Ja` 別名を含む。`card` はまだない — 下記)。照会四つ |
| 書き込み順 | 外部バージョン = 読む**直前**の DB 時刻(µs) | 後で読んだ方が勝つ — 再索引バッチとリレーが重なっても古い文書が新しい文書を上書きしない(409 = 成功)。`updated_at` に頼らない(SKU · サイズだけ変わるとそのままのため) |
| キュー | V33 `product.search_index_queue` · `SearchIndexQueue` | 商品の登録 · 修正 · 状態 · 評価の同じトランザクションに一行、企画展の割引が変わった商品(`EventPricing.DiscountsChanged`) |
| リレー | `SearchIndexRelay` | 2 秒 · 500 件 · `SKIP LOCKED` リース · トランザクション外 bulk · 5 秒 × 2ⁿ(最大 1 時間) |
| 再索引 | `SearchIndexRebuilder` · `POST /api/products/sync`(管理者、Redis ロック) | 新世代 → 書きエイリアス二つ → keyset 500 件ずつ → 文書数 ≥ 元 × 0.99 → エイリアスを一度に → 旧世代は一つだけ残す。失敗ならその世代を消す |
| クエリ | `EsProductQuery` · `EsCatalogSearch` | §5-1 の意味(フィルターキー有効の PostgreSQL と同じ) · 順序は関連度(検索語) → 商品番号の降順 · 接続 300ms · 応答 1 秒 · ES 内 800ms · サーキットブレーカー `catalog-es-search` |
| フォールバック | `SearchService.searchViaEs` → null → `searchProducts`(PostgreSQL) | 索引なし · タイムアウト · サーキット open · 結果窓 10,000 を超える深いページ。応答ヘッダー `X-Search-Engine: es | postgres | postgres-fallback`、カウンター `catalog_search_es_fallback_total{reason}` |
| 選択 | `SearchEngineSelector` · フラグ `catalog.search-engine` | **フィルターだけの検索も**分ける(以前は検索語だけ)。鍵 = ページを除いた条件 — 同じ検索は常に同じエンジン |
| キャッシュ | — | ES 経路は結果キャッシュを使わない(§5-4)。フォールバック · PostgreSQL は従来のキャッシュのまま |
| アラート | `CatalogSearchIndexFailing` · `CatalogSearchIndexStalled` · `CatalogSearchEsFallback`(10 分で 5% 超 · 5 件以上、深いページを除く) | promtool `es-search-rules.test.yml` |

以前の「名前検索の候補 id 1,000 件だけ ES → PostgreSQL IN」経路(`EsProductSearchService` · 保存直後の同期書き込み `ProductIndexService`)は消した。旧バッチ(`indexingJob` · `product-alias`)はコードに残っているが誰も呼ばない — 次の整理対象。

### 13-2. テスト

- `EsCatalogSearchIntegrationTest`(コンテナ — ES 8.15.5(🕰️ 今の既定は 9.5.8) · PostgreSQL · Redis): 索引前は null(フォールバック) · 再索引 · **ランダムな条件 200 個で ES と PostgreSQL(フィルターキー有効)の結果の商品 · 順序が同じ**(検索語なしの条件) · Men ≠ Women · 意味のない検索語は 0 件 · キュー → リレー(色の変更 · 削除) · 外部バージョン · 世代の切り替え。変異三つを捕まえる(色 + サイズを別の行で · 詳細の項目名を無視 · 外部バージョンを外す)。
- 単体: `EsProductQueryTest`(クエリの形 · 文書フィールド ⊂ マッピング · 画面価格の式) · `SearchServiceUnitTest`(ES の順序どおり · 隔壁 · トランザクション外 · フォールバックのカウンター) · `SearchEngineSelectorTest`(フィルター検索の分割 · ページ無視 · PostgreSQL だけキャッシュ) · `SearchEngineFallbackControllerTest`(ヘッダー · フォールバック) · `ReindexGuardTest` · `EnableEsSearchScriptTest`(新世代への切り替わりを待つ)。

### 13-3. 切り替えの順序(実習 → 本番)

1. **ES を置く** — データノード(§8 A): `ALLOW_PROD=1 ./ops/71-es-data-node.sh check` → `secret` → `apply`(バックアップの窓の外)。**版は 9.5.8**(2026-12-27 — `k8s/90` · テストの既定イメージ · `catalog.search.es-server-major` の既定 9。実習で 8.15 と結果が同じことを確認、docs/104 §2-2)。本番の 2026-12-27 の `check`: Pod はなく古いノードに 5Gi の PVC だけが残って ❌ — インデックスは PostgreSQL から作り直すので `CONFIRM=1 ALLOW_PROD=1 ./ops/71-es-data-node.sh remove` の後に `apply`(8.15 のデータは 9 が読めない — 消して新しく、が正しい)。次に `SEARCH_ENGINE=es` → `ops/28 <環境> --config-only --restart catalog-service`。この時点で検索はそのまま(フラグ 0%)。
2. **再索引** `./ops/03-enable-es-search.sh`(ゲートウェイ · 管理者トークン) — 読みエイリアスが新世代に変われば終わり。本番 200 万で約 22 分の見込み(§6-3)。
3. **比率** `k8s-overlays/local/feature-flags.yaml`(本番 — ベースの k8s/15 は 0% のまま) の `catalog.search-engine` を 10 → 50 → 100(検索語もフィルターもない一覧は比率に関係なく PostgreSQL — キャッシュのない ES へ送るとスループットが崩れる、docs/139 §7-1)(`ops/28 --config-only`、再起動なし · 1 分前後)。日ごとに `X-Search-Engine` · `catalog_search_es_seconds` · フォールバックのカウンター · 毎日のトラフィック試験(docs/106)を見る。
4. **戻す** — 比率 0(最も速い)。ES が丸ごと落ちてもサーキットが 30 秒間 ES を呼ばないので要求ごとに待たない。

比率を上げても安全な理由: 索引がなければ(2 の前)ES 経路は 404 → フォールバック、ES が遅ければ 1 秒 → フォールバック、失敗が溜まればサーキット → フォールバック。客に見える違いは**順序**(検索語があれば関連度)だけ。

### 13-4. まだのもの(次)

- **カードを ES から**(§5-4 の `card`) — 今は ES が返した番号で PostgreSQL の主キーを一ページ(ページサイズ + 1)読む。以前のデモの 0.7 〜 2.8 秒は候補 1,000 件の IN + メニュー計算で、どちらもなくなったので、実習 P4 でこの読み込みの分を測って決める。
- メニュー件数(P2) · `sort` · `search_after`(P3) · 突き合わせ(ロードマップの `SearchIndexReconciler`) · `sold` の毎時キュー · 旧バッチの整理。
- CSV 一括登録(`ProductImportService` のバッチ書き込み)はキューを通らない — 終わった後に再索引を一回(§6-2 の「大量 SQL」と同じ)。
- **バケット比較の突き合わせ**(2026-12-16 dkv の検討から — 今やる段階ではない、ES 切り替え · §6-4 の突き合わせの後): 商品 id の範囲をバケット(例: 1 万件)に分け、両側(PostgreSQL · ES)でバケットごとに `(id, updated)` のハッシュ · 件数を作って比べ、違うバケットだけ文書単位に降りてキューに入れる(Merkle 木の比較を一段で)。§6-4 の文書ごとの比較はコストが商品数に比例し、こちらはずれの量に比例する。理由: R4(docs/122)が毎日の全再索引をなくし、ES · DB の評点のずれを偶然直していた経路が消えた — 今はキューの再試行 · 全再索引だけ。切り替え後に §6-4 のずれ指標が 0 でない日が多いか、突き合わせ時間が長ければそのとき決める。

