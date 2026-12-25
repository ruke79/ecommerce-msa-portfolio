日本語

# 118. 合成リクエストを SLI から外す + 代わりのプローブ(search-canary)

2026-12-12 設計 · ユーザー承認(カナリアの照会二つ · 許可リストだけ · 目標は catalog-search と同じ)。課題一覧は docs/93 §0-5 ①、汚染の証拠は [docs/91 §7-4](91-slo-and-capacity.md)。

## 1. なぜ

- **SLO の数字を試験が決めている。** `catalog-search` の 7 日のリクエストの 99.7% が 12-06 の HPA 実験(74 万件)で、14 日の遅い塊はデプロイ · 私たちの測定だった(docs/91 §7-4)。SLI(`http_server_requests` · `spring_cloud_gateway_requests`)に客と試験を分けるタグがない。
- **印がばらばら。** `X-Synthetic` ヘッダーは `daily.js` だけが載せる。k6 の共通ヘッダー(`ops/k6/lib.js` の `BASE_HEADERS`)には印がなく、`limit-run.py` は `User-Agent: limit-run`、blackbox は `User-Agent: … site-probe`。`probe=` クエリは前段キャッシュを通り越すスイッチで、指標のタグではない(`EdgeCacheHeaders`)。
- **外すだけだと警報が六つ死ぬ。** 同じ門(毎秒 0.03 = 1 時間に約 108 件)が消費率の警報四つ(`SloErrorBudgetBurnFast` · `BurnSlow` · `SloLatencyBudgetBurnFast` · `BurnSlow` — `slo:requests:rate1h > 0.03`、critical 二つ · warning 二つ)と予算の警報二つ(`SloErrorBudgetHalfSpent` · `Exhausted` — `slo:requests:avg_rate14d > 0.03`)に掛かっている。客の検索はほぼ常にその下(12-08 のその時間は 32 件 — docs/91 §7-4。2026-12-16 に 37 → 32 へ訂正、37 は出どころがなかった)— 段階 4 の後 catalog-search は六つが事実上すべて消える。「なぜ警報が鳴らなかったか」を再び掘らないよう書いておく。
- **エラーを少なく数える。** 12-08 14:01 ~ 14:03 の 503 は 9 件(隔壁の計数器 0 → 9)だが `increase(http_server_requests…{status="503"})` は 4 — 503 の系列が事故の中で初めてでき、最初の値が増加に数えられない(B-101 と同じ罠)。

## 2. 設計 — 五段階(それぞれコミット一つ)

| 段階 | 何を | 本番への影響 |
|---|---|---|
| 1 | 印を一つに — すべての合成リクエストに `X-Synthetic: <名前>` | なし(ヘッダーだけ) |
| 2 | タグ — `traffic` = `customer` \| `synthetic`(許可リスト) | デプロイ — 系列は多くても二倍 |
| 3 | 代わりのプローブ — blackbox `search-canary` + SLO `search-canary` | 観測スタックの再作成 |
| 4 | 規則 — SLI のセレクターに `traffic!="synthetic"` | 観測スタックの再作成(3 と一緒か後) |
| 5 | 503 の過少集計 — 起動時に 5xx の系列を 0 で | デプロイ |

### 2-1. 印 — `X-Synthetic` ヘッダー

- 載せる所: k6 `BASE_HEADERS`(環境変数 `SYNTHETIC`、既定 `k6` — ops/53 のすべてのシナリオ · ops/68 の HPA 実験がこれに乗る)· `daily.js`(既に `daily-load`)· `ops/tools/limit-run.py`(`limit-run`)· `ops/tools/search-eval.py`(`search-eval` — ゴールデンセット 36 照会)· blackbox のモジュールすべて(`site-probe` · `search-canary`)。
- `probe=` を分類に使わない理由: `probe=` はキャッシュを通り越させる — `edge-cache.js` のようにキャッシュを測る試験はわざと載せない。ヘッダーはキャッシュキーを変えない。だから **ヘッダー = 分類、`probe=` = キャッシュ迂回** に分ける。
- ガード: `LoadK6ScriptTest` — k6 のリクエストヘッダーは `baseHeaders()` · `BASE_HEADERS` を通る、`BASE_HEADERS` に `X-Synthetic`。`limit-run.py` · `search-eval.py` · `blackbox.yml` のモジュールごとに `X-Synthetic`。
- シェルスクリプトの curl のスモーク · 事前点検(ops/03 · 06 · 12 · 13 · 14 · 48 · 66)は `X-Synthetic: ops` — 段階 2 で付けた(ops/53 の curl は Prometheus · Alertmanager · ES なので SLI の外)。

### 2-2. タグ — `traffic`

- 付ける所: common のサーブレット観測規約(`ServerRequestObservationConvention` — Java サービスすべて、order-create もきれいになる)· ゲートウェイの `GatewayTagsProvider`。
- 値は二つだけ: ヘッダーの値が許可リスト(`k6` · `daily-load` · `limit-run` · `search-eval` · `site-probe` · `search-canary` · `ops` · `daily-journey`)にあれば `synthetic`、なければ(ヘッダーなし · 他の値)`customer`。名前は指標に上げない(ログ · トレースで見る)。
- 偽装: 客がヘッダーを真似ると **自分のリクエストだけ** が SLI から外れる — 他人のエラーを隠したりエラーを水増ししたりはできない。受け入れる(秘密を混ぜるのは必要になったら)。

### 2-3. 代わりのプローブ — `search-canary`

- blackbox のジョブ `search-canary`(本番 `prometheus.oci.yml`)が Cloudflare 経由で 30 秒ごとに二つ: よくある名前検索一つ · 価格帯のフィルター検索一つ(P1 の普通の行 — 珍しい組み合わせは常に失敗して予算を食うだけ)。`?probe=search-canary` でキャッシュを通り越し、`X-Synthetic: search-canary` で客の SLI から外れる。
- 判定: 200 · JSON · `too_slow`(200 · 空の結果)も失敗(本文の正規表現)。
- SLO `search-canary`: catalog-search と同じ — 可用性 99% · 1 秒以内 95%。1 時間に 240 回なので 0.03 の門を常に超える — 予算の警報が生きる。
- 分担: 客の SLI は「実際の客の経路」、カナリアは「いつも同じ質問」。客が少ない日はカナリアが警報を受け持つ。
- 規則の形は `site-probe` の SLO に倣う(`probe_success` · `probe_duration_seconds > bool 1.0` の `[…:30s]` サブクエリ)。30 秒 × アドレス二つ = `rate1h` 0.0667 — 門を余裕で超える(`site-probe` は 0.0333 で閾値に張り付いている)。
- **即時の通知は別に**: 消費率の警報はすべて失敗しても `ratio_rate1h` が 14.4% を超えねばならず約 35 件 = 9 ~ 10 分かかる — `SiteProbeDown` のように `probe_success{job="search-canary"} == 0` が 3 分で鳴る警報を一緒に置く。
- 照会は**今通っている行に固定**する(価格帯は v2c で 1 秒以内に入った P1 の普通の行)。照会を変えると予算の推移が切れるので、変える日をこの文書に書き、その日から新しい SLO として見る。
- いつも同じ二つの照会なので分散が小さく**実質的に客の SLI より厳しい** — 最初の 2 週間は警報が出たらまず照会の選び方を疑う。
- ⚠️ **検索結果キャッシュ(Redis `search_cache` 60 分)** — 同じ照会は一時間に一度だけ DB まで行き、残りの 119 回はキャッシュが答える(2026-12-13 実装時に確認)。だからカナリアが測るのは**経路が生きているか(トンネル · ゲートウェイ · catalog · Redis) · キャッシュ経路の遅延**で、DB 検索が遅くなることはほぼ捉えられない(一時間に標本一つ) — それは客の SLI(4 段階の後)と `ops/70` · `limit-run` が見る。`probe` で結果キャッシュを飛ばすことはしない — 誰でもそのクエリで DB を直接叩けるようになる。

### 2-4. 規則

- slo グループの二つの指標のセレクターすべてに `traffic!="synthetic"` — `!=` はタグのない古い系列も選ぶのでデプロイの順序に関係ない。ops/70 の「客の数」点検も。
- ガード `SloRulesTest`(セレクターごとに条件)· promtool 試験(合成の系列を入れて外れるか)。
- 3 なしで 4 だけ入ると警報が先に死ぬ — 一緒か 3 の後。
- 過去の記録は再計算されない — 14 日窓の汚染は 12-20 頃(12-06 の塊)から抜ける。

### 2-5. 503 の過少集計

- 起動時に SLO の経路の 5xx 系列を 0 で作る(B-101 の方式): `/api/search` 503 · 500、注文作成 500 · 503 — **`traffic="customer"` まで同じに**。段階 2 がタグを足すので、タグなしで先に作ると `{status="503"}`(永遠に 0)と実際の `{status="503", traffic="customer"}`(事故中に生まれる)が別の系列になり過少集計がそのまま残る — `traffic!="synthetic"` は両方を選ぶので規則は通り、**静かに**直らない。だから順序は 2 → 5。
- 危険: タグ(`exception` · `outcome` · **`traffic`** …)が実際のリクエストと違うと別々になる → 「実際のリクエストが作ったタグすべて = 先に作ったタグ」を MockMvc の試験で — その試験は `traffic` を外す変異で必ず失敗を確かめる。
- だめなら代案: 0 から数える隔壁 · タイムアウトの計数器を SLI のエラー数と突き合わせる点検規則。
- 実装で確かめたこと(2026-12-15): `@ExceptionHandler` が処理した 503 とコントローラーが直接返した 503 はタグが同じ(`exception=none` · `error=none`) — タイマーは一本。だから前もって作れる。**処理されない例外の 500 は作れない** — `exception` に例外クラス名が入る。検索の 500 はそのため外した(検索の 503 はどちらも処理されたもの)。注文作成の 500 · 503 はコントローラーの catch が返すので入る。`uri` は手で書かずハンドラマッピングから読む — リクエストの `uri` タグがそのパターン文字列。ゲートウェイ(WebFlux)の SLO はこの段階の外。

## 3. 確認(本番反映後)

- ✅ `ops/70 run` を一回 → そのリクエストが `traffic="synthetic"` でだけ記録され、catalog-search の SLI が動かない(2026-12-15 17:27 の実行 — 30 分の増加量 `synthetic` 6,182 · `customer` 0)。
- `slo:requests:avg_rate14d{slo="search-canary"}` ≈ 0.067。
- カナリアの対象を間違ったアドレスに変えて警報が鳴るか → 戻す。
- 5 段階目: 起動直後の catalog · order に `status=~"5..", traffic="customer"` の系列が値 0 であるか(`http_server_requests_seconds_count`)。

## 4. 進行

| 段階 | 状態 |
|---|---|
| 1 印 | ✅ 2026-12-13 — k6 `BASE_HEADERS`(`SYNTHETIC`、既定 `k6`)· `autocomplete.js`(ヘッダーがまったくなかった)· `edge-cache.js` · 決済の Webhook · `limit-run.py` · blackbox の二つのモジュール。ガード `LoadK6ScriptTest`(すべての `http.*(` 呼び出しにヘッダー · 新しく作るヘッダーオブジェクトに印)、変異四つ |
| 2 タグ | ✅ 2026-12-13 コード · 本番反映 2026-12-12 ~23:03 UTC `a3a3133de1c7` — common `SyntheticTraffic`(許可リスト一つ · 値 `ops` を追加 — シェルスクリプト) · `TrafficTagAutoConfiguration`(サーブレットのサービスすべての `http.server.requests` · 既定のタグはそのまま · サービスが自前の規約を置くと退くのでガード) · gateway `TrafficTagsProvider`(ルートタイマー · ヘッダーはサービスへそのまま)。シェルの curl 七ファイル(ops/03 · 06 · 12 · 13 · 14 · 48 · 66)に `X-Synthetic: ops` — ops/53 の curl は Prometheus · Alertmanager · ES なので SLI の外。試験 `TrafficTagTest` 5 · `GatewayRouteMetricsTest` +1 · `LoadK6ScriptTest` +2(シェルの curl · 送る値 ⊂ 許可リスト)、変異七つ |
| 3 カナリア | ✅ 2026-12-13 コード · **本番反映 ~10:40 UTC**(チェックアウト `b2244dd97` → 観測スタック `up -d --force-recreate prometheus blackbox-exporter` — 対象二つ `probe_success` 1 · 0.05 ~ 0.07 秒(結果キャッシュの道) · 規則読み込み済み) — blackbox モジュール `http_search`(200 · JSON · `totalProducts` 1 以上 · `searchTimedOut` なら失敗 · `X-Synthetic: search-canary`) · Prometheus ジョブ `search-canary`(30 秒 · 対象二つ · `probe=search-canary`) · SLO `search-canary`(可用性 99% · 1 秒以内 95%) · 即時警報 `SearchCanaryDown`(3 分)。照会の固定(v2c `run-20261212T125125Z` の中央値近く): よくある名前 `search=home`(L061 283ms · 31 件) · 価格帯 `category=10&lowPrice=904&highPrice=904.99`(L046 235ms · 4 件)。試験 `SloRulesTest` +1 · promtool 二ケース、変異七つ。結果キャッシュの限界は §2-3 |
| 4 規則 | ✅ 2026-12-15 コード · **本番反映 2026-12-15(17:44 UTC に確認 — 再作成の時刻は記録なし)**(観測スタック `up -d --force-recreate prometheus` → 規則の条件 84 か所が読まれた; `ops/70 run`(17:27)を含む 30 分で catalog 検索リクエスト `synthetic` 6,182 · `customer` 0 — §3 の一行目を確認) — slo グループのサービス · ゲートウェイ指標のセレクター 84 か所すべて `traffic!="synthetic"`(サービス状態のアラート High5xxRate · HighP99Latency はそのまま — 合成リクエストの 5xx も本当の故障) · `ops/70` の顧客数の点検も顧客だけ。ガード `SloRulesTest` +1(セレクターごと · タグ名 · 値は `SyntheticTraffic` の定数 · 逆方向)、promtool 一件(顧客の検索 5% · 合成 503 が多い → アラートなし · SLI 0.05) — 直す前の規則なら速いアラート四つが鳴る、変異三つ |
| 5 503 | ✅ 2026-12-15 コード · **本番反映 2026-12-16 ~22:59 UTC `bd6a32837df0`**(今の本番 `256015e98f3d` にもある — 0 の系列が本番にできているかはまだ見ていない、§3) — common `@PrecreateErrorSeries` · `ErrorSeriesAutoConfiguration`(シングルトンがそろった後 · Web サーバーが受ける前に、ハンドラマッピングの実際のパターン · メソッドで `traffic="customer"` の 5xx タイマーを 0 で)、検索 503 · 注文作成 500 · 503 に印。試験 `ErrorSeriesTest` 4(実際の Boot フィルターを通った 503 · 500 が先に作ったタイマーと一本にまとまる · 印のガード · 誤用なら起動が止まる)、変異五つ(traffic · error タグを外す · uri の誤り · 検索の印を外す → 失敗; uri の先頭に `/` は Spring がすでに `/api/search` にまとめていて等価) |
