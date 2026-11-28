# 91. SLO と容量測定 — 移行段階 0

**日本語** | [한국어](91-slo-and-capacity.ko.md)

> 📝 **状態（2026-11-14）— SLO · バジェットの規則 · スループット目標を決めて適用、実測は残り。** [docs/89](89-scale-out-migration-plan.md) 段階 0（目標と測定）のリポジトリ側の作業です。SLO 四つ（§2）を記録ルール · バーンレート警報に、14 日のエラーバジェットとその規則（§2-4）、段階別のスループット目標（§2-5）、客側の経路を見る外部プローブ（§2-6）、コンシューマー遅延の指標（§3）、天井を測る `ops/53 ceiling`（§4）。残るのは実習クラスターでの天井測定とノード外の監視です（§6）。
>
> 📝 **2026-11-15 追加 — 五つ目の SLO `gateway`（§2-7）と Grafana の SLO ダッシュボード（§2-8）。** ゲートウェイのルートタイマー（`spring.cloud.gateway.requests`）は Spring Cloud Gateway 4.3 で既定で無効なので、これまでありませんでした — サーキットブレーカーのフォールバック 503 · 接続失敗 · 下流のタイムアウトはどの指標にも数えられていませんでした。次のデプロイ（gateway イメージ + common）から出ます。

## 0. 要約

| | 何を | どこ |
|---|---|---|
| SLO 五つ | `catalog-browse`（ホーム · 詳細）· `catalog-search`（一覧 · フィルター · 名前検索）· `order-create`（注文作成）· `gateway`（ゲートウェイを通るすべてのルート）· `site-probe`（外部プローブ）— 今（ノード一台）の値と段階 1 · 2 後の目標 | `observability/alert-rules.yml` の `slo` グループ |
| ゲートウェイのルートタイマー | `spring.cloud.gateway.requests`（routeId · httpStatusCode）— **4.3 は既定で無効なのでなかった**、境界バケットは 0.3 · 1 · 2 秒だけ | gateway `application-local.yml` の `spring.cloud.gateway.server.webflux.metrics` · `application-common.yml` |
| 遅延の境界バケット | ヒストグラムに**正確な** 0.3 · 1.0 秒の境界 — 既定のバケットにはなく「300ms 以内の割合」を数えられなかった | `application-common.yml` の `management.metrics.distribution.slo` |
| バーンレート警報 | 多窓の四つ — 速い（1h · 5m、14.4 倍、critical）· 遅い（6h · 30m、6 倍、warning）、リクエストが少なければ鳴らない | `slo` グループ · promtool テスト |
| 14 日のエラーバジェット | バジェット使用率 · 半分（warning）· 使い切り（critical）の警報とそのときの規則 | `slo-budget` グループ |
| スループット目標 | 段階 2 の終わりに毎秒 1,000 · 段階 3 の終わりに毎秒 5,000 | §2-5 · `ops/53 ceiling` の `CEILING_TARGET_RPS` |
| 外部プローブ | 本番ノードの blackbox-exporter が Cloudflare 経由で最初の画面 · ホーム API を 30 秒ごとに、警報 `SiteProbeDown` | `docker-compose-observability.oci.yml` · `observability/blackbox.yml` · `prometheus.oci.yml` |
| コンシューマー遅延 | **これまで指標がなかった** — すべてのコンシューマーファクトリーに Micrometer リスナー、警報 `KafkaConsumerLagHigh` | common `KafkaConsumerMetricsAutoConfiguration` · `kafka-consumer` グループ |
| SLO ダッシュボード | Grafana `ecommerce-msa SLO` — 残りのバジェット · バーンレート · ゲートウェイのルート · プローブ · コンシューマー遅延 | `observability/grafana/provisioning/dashboards/slo.json`（§2-8） |
| 天井の測定 | 到着率の階段ごとに SLO を見て、破れた階段で止まる — サービス別の Pod あたりリクエスト/秒 · CPU · DB 接続待ち · Kafka 遅延、スループット目標と比べる | `./ops/53-load-k6.sh ceiling browse|order|mixed` |

---

## 1. なぜ今

docs/89 は「数字なしで次の段階を選ぶと、機材 · マネージドの大きさを当て推量で決めることになる」としました。段階 0 を始めてみると、数字を出すツールから空いていました。

- **SLO がリポジトリのどこにもなかった**（docs/86 §0）。あったのはサービス別の 5xx 5% · p99 3 秒の警報だけ — 「目標をどれだけ使っているか」ではなく「大きく壊れたか」しか見ない。
- **p99 300ms を数えられなかった。** `percentiles-histogram` の既定のバケットには 0.3 · 1.0 秒の境界がなく、`le="0.3"` の時系列がない（`SloRulesTest` が確認）—「300ms 以内の割合」は近似値（`histogram_quantile`）でしか出なかった。
- **コンシューマー遅延の指標がなかった。** Spring Boot は自分の自動設定のコンシューマーファクトリーにだけ Micrometer リスナーを付けるが、このリポジトリのサービスはすべてファクトリーを自前で作る（`KafkaConsumerConfig` · `KafkaDltConfig`）。
- **サービス側の指標は客側の経路を見ない** — Cloudflare · トンネル · ゲートウェイ · フロントが詰まっても catalog の 5xx は 0 だ。
- **ゲートウェイはルートを知らなかった**（2026-11-15 に発見）— Spring Cloud Gateway 4.3 はルートタイマーが既定で無効で、ゲートウェイの `http.server.requests` はルートのリクエストの `uri` がすべて `UNKNOWN` だ。サーキットブレーカーのフォールバック（`/fallback` 503）· 接続失敗 · 下流のタイムアウトはバックエンドに届かないので、サービス側の指標にもない。
- **`ops/53` は一度に一つの形の負荷**をかけていた — 天井を探すには、人が到着率を変えながら何度も回し、Grafana で数字を書き写す必要があった。

---

## 2. SLO

| SLO | SLI の対象 | 可用性 今 → 目標 | 遅延 | 根拠（docs/83 の実測など） |
|---|---|---|---|---|
| `catalog-browse` | catalog の GET — ホーム · 商品詳細 · バナー · お知らせ · 企画展（`/api/search*` · 管理者 · 内部 · actuator を除く） | **99.5% → 99.9%** | **99% が 300ms 以内** | 実測 p99 22 〜 25ms（商品 1,000 万、キャッシュ外の詳細を含む）— 本番の機材 · キャッシュ外まで余裕 |
| `catalog-search` | catalog の GET `/api/search*` — カテゴリー一覧 · フィルター · 名前検索 | **99.0% → 99.5%**（ES 後 99.9%） | **95% が 1 秒以内** | フィルターの組み合わせを広げた 8 時間の回で p95 1,513ms · 本番 200 万のまれなフィルターの組み合わせは 5 秒上限で 503（docs/83 §2.8）— ES まで残る限界 |
| `order-create` | order の `POST /api/order/create` | **99.5% → 99.9%** | **99% が 1 秒以内** | 実測 p99 113ms（毎秒 5 件 55 分）— 在庫の競合 · クーポン · カート呼び出しの余裕 |
| `gateway` | ゲートウェイを通るすべてのルート（`chat-service-ws` を除く、§2-7） | **99.5% → 99.9%** | **99% が 2 秒以内** | サービス側が見られないフォールバック 503 · 接続失敗 · 504 · ゲートウェイ自身の時間（JWT · 流入制限）。境界 2 秒はすべてのルートを一つの SLO で見るため（検索は 5% が 1 秒を超えてよい） |
| `site-probe` | 外部プローブ — 最初の画面 · ホーム API（§2-6） | **99.5% → 99.9%** | **99% が 2 秒以内** | Cloudflare · トンネル · ゲートウェイ · フロントまで一度に |

- **今 → 目標**: 今は PostgreSQL · Redis · Kafka が `replicas: 1` でノードが一台なので（docs/89 §0）、ノードの再起動 · PG Pod の作り直し一つがそのまま全停止です。99.9%（14 日で約 20 分）はメンテナンス一回でバジェットを使い切ります — 最初から掛けると初月から「バジェットなし」で始まります。99.5%（14 日で約 1.7 時間）はノード一台で守れる線です。docs/89 段階 1 · 2 を終えたら目標値に上げます（ルールのコメントに書きました）。
- **検索を分けた理由**: カテゴリー一覧の画面も `/api/search` を使います。まれなフィルターの組み合わせの 503 は既知の限界ですが、一つの SLO に混ぜると、それが**商品 · ホームのバジェットまで食います**。検索の遅延目標はテールが長いので 99% ではなく 95% です（境界の 1 秒はすでにあるバケット）。
- **エラーは 5xx だけ**です。4xx は客側（誤ったリクエスト · 在庫不足 · 他人のリソース · 流入制限の 429）なのでバジェットから外します。
- **サービス側 SLO の遅延はサービス側の時間**です（`http.server.requests`）。ゲートウェイの時間 · フォールバックは `gateway` が、Cloudflare · トンネル · 回線の時間は `site-probe` が見ます。
- **数字を変える場所は一か所**: `alert-rules.yml` の `slo:objective:availability` · `slo:objective:latency` の二行（SLO ごと）。ルールは生成して貼ったので、SLO を足したりセレクターを変えたりするときは同じ形で四つ（窓）× 二つ（SLI）を一緒に直します。遅延の**境界**を変えるときは `application-common.yml` の `slo` バケット · ルールの `le` · `ops/53` の `CEILING_P99_MS` の既定値も — ガード `SloRulesTest` が照合します。

### 2-1. 記録ルール

SLO ごと、窓四つ（5m · 30m · 1h · 6h）ごとに:

| 記録名 | サービス側 SLO · `gateway` | `site-probe` |
|---|---|---|
| `slo:sli_error:ratio_rate<窓>` | 5xx / 全体 — 5xx がなければ 0（`or vector(0)`） | 1 − プローブ成功の割合 |
| `slo:sli_slow:ratio_rate<窓>` | 1 −（境界以内 / 全体）— 5xx も数える | プローブ時間 > 2 秒の割合 |
| `slo:requests:rate1h` | 1 時間平均の毎秒リクエスト — 警報の下限 | 毎秒のプローブ数（対象二つ × 30 秒 = 0.067） |
| `slo:requests:increase1h` · `slo:errors:increase1h` · `slo:slow:increase1h` | 1 時間の増分 — 14 日のバジェットが足し合わせる（§2-4） | 同じ意味のプローブ数 |
| `slo:objective:availability` · `slo:objective:latency{threshold_seconds}` | 目標（定数） | 同じ |

### 2-2. バーンレート警報

| 警報 | 条件（両方） | 意味（14 日バジェット基準） | 等級 |
|---|---|---|---|
| `SloErrorBudgetBurnFast` · `SloLatencyBudgetBurnFast` | 1h · 5m の割合 > 14.4 × バジェット | 14 日バジェットの約 4% を 1 時間で — 今も続く大きな問題 | critical |
| `SloErrorBudgetBurnSlow` · `SloLatencyBudgetBurnSlow` | 6h · 30m の割合 > 6 × バジェット | 約 11% を 6 時間で — ゆっくり漏れる問題 | warning |

- 長い窓が「十分たくさん使った」、短い窓が「今も使っている」— 終わった事故で一時間ずっと鳴りません（Google SRE workbook 5 章の多窓 · 多バーンレート）。
- **リクエストが少なければ鳴りません**: `slo:requests:rate1h > 0.03`（1 時間に約 100 件）。今の本番のように客が少ないと、一、二件の失敗がバジェットを使い切ったように見えます — そうした失敗は既存の `High5xxRate` とプローブ（`SiteProbeDown`）が見ます。

### 2-3. テスト

- `observability/tests/slo-rules.test.yml`（promtool、1 分間隔）: browse 10% の 5xx で速い · 遅い · 2 分以内はまだ · 0.05% はバジェット内 · 毎秒 0.01 なら 33% 失敗でも静か · 注文の半分が 1 秒を超えると遅延の速い、10% なら遅延の遅いだけ · 管理者 · actuator はどこにも入らず、`/api/search` は search だけ · search の 40% が 1 秒を超えると遅延の遅いだけ · search 8% の 5xx は search の遅いだけ（browse のバジェットは 0）· プローブ一つが失敗すると `SiteProbeDown`（3 分）と site-probe の速い · プローブ失敗割合の値 · プローブが 3 秒なら遅延の速い · コンシューマー遅延 1,500 が 10 分 · gateway: フォールバック 503 が 10% なら gateway のエラーの速い · `chat-service-ws` が 2 秒を超えても遅延バジェットは 0 · 429 · 401 が半分でも静か · 10% が 2 秒を超えると遅延の遅いだけ。
- `observability/tests/slo-budget.test.yml`（promtool、指標は 10 分間隔 15 日 · 評価はグループと同じ 5 分 — 違うとグループの評価順が揺れて警報がときどき抜けた）: 0.4% の 5xx が 15 日ならバジェット 80% — 半分だけ、0.6% なら 120% — 使い切り（半分も）、リクエストが少なければ静か。
- 実行: `SloRulesPromtoolTest`（コンテナ — 本番と同じ `prom/prometheus:v2.53.0`。Docker Hub が塞がっていれば `PROMETHEUS_IMAGE=mirror.gcr.io/prom/prometheus:v2.53.0`）。
- `SloRulesTest` — バケット `le="0.3"` · `le="1.0"` が公開されるか（既定のバケットだけではない）、SLO ごとに目標の境界をその SLO の遅延 SLI が読むか、SLO 四つの目標 · SLI · 増分 · 警報、browse が検索を外しているか、14 日の窓 < 本番 Prometheus の保持、プローブの配線（版 · ポートなし · TLS 検証 · 本番アドレス · モジュール · 30 秒）、gateway（ルートタイマーの `le="2.0"` バケット · 境界バケットだけ · ゲートウェイ設定の `metrics.enabled` · ルールが外すルートがゲートウェイにある SockJS · WebSocket のルートだけか）、ダッシュボード（読む記録ルール · 警報名が alert-rules.yml にあるか）。
- gateway `GatewayRouteMetricsTest` — 実際のゲートウェイのコンテキストで偽の catalog の 200 · 503 を通し、`spring.cloud.gateway.requests{routeId, httpStatusCode}` と 2 秒のバケットができるか。
- 変異の確認: リクエスト下限の削除 · 境界 `le` · `or vector(0)` の削除 · 管理者経路を含める · 検索を browse に · 半分の基準を 0.9 に · バジェットの下限の削除 · プローブ失敗割合の反転 · `SiteProbeDown` の `for` の削除 → promtool テストが失敗、yml の境界 250ms · プローブにポート → `SloRulesTest` が失敗。gateway（2026-11-15）: 外すルートの削除 · 4xx をエラーに → promtool が失敗、`metrics.enabled: false` · ゲートウェイのバケット行の削除 · 外すルート名の誤り · ルールの `le` 1.5 → `SloRulesTest` が失敗、`metrics.enabled: false` · バケット行の削除 → `GatewayRouteMetricsTest` が失敗。

### 2-4. 14 日のエラーバジェットと規則

- **窓は 14 日**です。本番 Prometheus の保持が 15 日（`--storage.tsdb.retention.time=15d`）なので 30 日のバジェットは数えられません。30 日にするには保持を 31 日に上げる必要があり、TSDB がおよそ倍になります — 先に `docker system df -v` で prometheus ボリュームの大きさとディスクの余裕（docs/63 §5 のディスク事故）を見て決めます。ガードは「窓 < 保持」を守ります。
- バジェット使用率 `slo:budget_used:ratio14d{slo, budget="error"|"latency"}` =（14 日の悪いリクエスト / 全体）/（1 − 目標）。重い `sum_over_time` なのでグループ `slo-budget` は 5 分ごとに回ります。
- **規則**（警報がその規則を知らせる）:

| バジェット使用 | 警報 | すること |
|---|---|---|
| 50% 以上 | `SloErrorBudgetHalfSpent`（warning、1 時間） | 大きなデプロイ（スキーマ変更 · まとめリリース — docs/85）は原因を直すまで延期する。`slo:sli_*:ratio_rate6h` でどの日に使ったかを見て、そのときのデプロイ · 事故の記録を探す |
| 100% 以上 | `SloErrorBudgetExhausted`（critical、1 時間） | 機能のデプロイを止めて安定化の修正だけ。繰り返すなら docs/89 段階 1（データ層をノードの外へ）を前倒しする根拠 |

- 14 日平均のリクエストが毎秒 0.03 未満なら鳴りません（上と同じ理由）。

### 2-5. スループット目標

| いつ | 目標 | 根拠 · 確認 |
|---|---|---|
| docs/89 段階 2 の終わり（アプリのマルチノード） | **平時ピーク毎秒 1,000 リクエスト**を上の SLO 内で | docs/87 §0 の平時ピークの仮定。今の実習の天井（catalog Pod 三つで約 1,100）とほぼ同じなのですぐ測れる — `ceiling browse`（既定 `CEILING_TARGET_RPS=1000`） |
| docs/89 段階 3 の終わり（読みを前段へ） | **セールのピーク毎秒 5,000 リクエスト** | CDN キャッシュ · ES が読み取りを受ける前提（docs/87 §3-1） |
| その後 | 毎秒 10,000 | 段階 3 の測定を見て決める |

### 2-6. 外部プローブ（`site-probe`）

- 本番ノードの観測の上書き（`docker-compose-observability.oci.yml`）に `blackbox-exporter`（v0.25.0、ポート公開なし）、本番 Prometheus のジョブ `site-probe` が 30 秒ごとに呼ぶ（`prometheus.oci.yml` — 開発 PC の設定にはない、B-95 の比較から外した）。
- 対象は二つ — `https://www.ysyproject.com/`（モジュール `http_page`: 200 · TLS · 本文に `<div id="root">`）、`https://www.ysyproject.com/catalog-service/api/content/home?probe=site-probe`（モジュール `http_api`: 200 · `Content-Type: application/json` · 本文が JSON）。状態コードだけを見ると、Cloudflare のエラー · チャレンジ画面やフロントに漏れた API（index.html 200）も成功になる。TLS は検証する。
- 警報 `SiteProbeDown` — 対象一つが 3 分連続で失敗（critical）。バーンレート警報は `slo="site-probe"` で同じルールに乗る。
- ⚠️ **限界**: プローブは本番ノードから出る — **ノードが丸ごと落ちると Prometheus · Alertmanager · プローブが一緒に落ちて何も鳴らない。** その場合はノード外の監視（Cloudflare Health Checks · 外部の稼働監視サービスなど）が別に要る（§6）。また Cloudflare のボット対策がプローブを止めると 403 · チャレンジで失敗する — `probe_http_status_code` を見て、そうならその経路をボットのルールから外す。

### 2-7. ゲートウェイ（`gateway`）

- **SLI**: `spring_cloud_gateway_requests_seconds{service="gateway-server", routeId!="chat-service-ws"}` — ゲートウェイの `GatewayMetricsFilter` がルートを通ったリクエストごとに残す（タグ `routeId` · `routeUri` · `httpStatusCode` · `httpMethod` · `outcome`）。エラーは `httpStatusCode=~"5.."`、遅延は `le="2.0"` を超えた割合。
- **有効化**: `spring.cloud.gateway.server.webflux.metrics.enabled: true`（gateway `application-local.yml` — 4.3 は既定 false）。path タグは有効にしない（リクエスト経路ごとに時系列）。バケットは `application-common.yml` の `slo` に `spring.cloud.gateway.requests: 300ms,1s,2s` — **percentiles-histogram は有効にしない**（ルート × 状態コード × メソッドごとにバケット 70 余りになる）。そのためこのタイマーでは p99 を近似できない — ルート別の p99 はサービス側の `http_server_requests` と Jaeger で見る。
- **見るもの**: サービス側 SLO が見られないもの — サーキットブレーカーのフォールバック（`/fallback` 503、バルクヘッド · 回路オープン · 10 秒の時間上限）、接続失敗（Retry を使い切った後）、下流のタイムアウト、ゲートウェイ自身の時間（JWT 検査 · 流入制限の Redis）。範囲はすべてのルート — カート · クーポン · ユーザー · 決済 Webhook まで初めて SLO に入る。
- **外したもの**: `chat-service-ws`（`/chat-service/chat/**` — SockJS の xhr-streaming · WebSocket は接続が終わるまで一つのリクエストなので遅延バジェットを使い切る）。ガード `SloRulesTest` が、外すルートがゲートウェイにありその経路かを見る — ルート名を変えたとき黙って SLO に入らないように。4xx（流入制限 429 · 認証 401 · 403）はほかの SLO と同じくバジェットの外。
- **境界 2 秒 · 99%**: すべてのルートを一つの SLO で見るので、いちばん緩いサービス SLO に合わせた — `catalog-search` は 5% が 1 秒を超えてよいので、1 秒の境界だと検索の多い日にゲートウェイのバジェットを食う。可用性はほかの SLO と同じく今 99.5% → 目標 99.9%。
- **重なり**: バックエンドの 5xx はサービス側 SLO と `gateway` の両方で数える（同じ事故に警報二つ）。警報の束（`slo` ラベル）が違うので両方届くが、`gateway` にだけ届くなら原因はゲートウェイ側（フォールバック · 接続 · 時間上限）だ。

### 2-8. ダッシュボード（Grafana `ecommerce-msa SLO`）

- ファイル `observability/grafana/provisioning/dashboards/slo.json`（uid `slo`、フォルダー `ecommerce-msa`）— 観測スタックの Grafana がプロビジョニングで読む。変数 `slo`（`label_values(slo:objective:availability, slo)`、複数 · すべて）。
- パネル: 14 日のエラー · 遅延バジェットの残り（stat — 50% で黄 · 0 で赤、規則は §2-4）、目標 · 1 時間平均のリクエスト（警報の下限 0.03）、エラー · 遅延のバーンレート（1h · 5m をバジェットで割った値 — 14.4 · 6 の線）、6 時間のエラー · 遅い割合（バジェットをどの日に使ったか）、鳴っている SLO · プローブ · コンシューマーの警報の表、ゲートウェイのルート別リクエスト · 5xx 割合 · 2 秒を超えた割合 · 2xx 以外の状態コード、プローブの成功 · 時間 · 状態コード、サービス · トピック別のコンシューマー遅延。
- パネルは記録ルール（`slo:*`）を読む — ルール名を変えるとパネルが空になる。ガード `SloRulesTest` が、ダッシュボードの読む `slo:*` の名前 · 警報名が alert-rules.yml にあるかを見る。2026-11-15 に Prometheus v2.53.0 · Grafana 11.1.0 でクエリ 20 個がすべてエラーなく回ることとプロビジョニングを確認した（偽の指標）。

### 2-9. 前段キャッシュ（CDN）— サーバーが印を付け、Cloudflare は従うだけ（2026-11-15）

> ✅ **適用（2026-11-25、本番 `60062dd5c688`）** — Cloudflare のキャッシュ規則（ホスト `www.ysyproject.com` · パスが `/catalog-service/api/` で始まる · Edge TTL は元の Cache-Control）を有効化した。確認: ブラウザの Accept のホームが MISS → HIT（age 2 · 4 秒）、探針（`?probe=`）· 在庫は BYPASS、カート（ログイン）は規則の外。有効化で見えた二つ:
> - **規則の式のパスの前の空白** — `starts_with(http.request.uri.path, " /catalog-service/api/")` で、Active なのにどの要求にも掛からなかった（`cf-cache-status: DYNAMIC`）。空白を消すとすぐ HIT。
> - **CBOR** — catalog は Accept がないか `*/*` だと `application/cbor` で答える（aws-java-sdk について来た `jackson-dataformat-cbor` → Spring の CBOR 変換器が JSON の前）。前段のキャッシュキーは URL だけなので、ボット · 探針の CBOR が先にキャッシュされると 30 秒間お客のブラウザも CBOR を受けて画面が壊れ得た → `EdgeCacheHeaders` が JSON の応答だけ public（`b07e60e79` — このデプロイに含む）。今は `*/*` の要求もキャッシュから JSON を受ける。`*/*` に CBOR で答える動作自体は残った（キャッシュ · お客への影響なし — 整理は任意）。
> - 一日後に見るもの（docs/85 §9-4 の 3）: catalog `http_server_requests` の減少 · `probe_success` 1 · SLO ダッシュボードの catalog 要求が下限（毎秒 0.03）を下回らないか。

- **なぜここで**: スループット目標（§2-5）の段階 3（毎秒 5,000）は、読みの大半を前段が受ける前提だ（docs/89 §4）。サイトはすでに Cloudflare の後ろなので CDN を別に付ける必要はない — 止めていたのは**オリジンが何の印も付けていない**ことだった（静的ファイル `/static/` だけ 1 年 `immutable`）。
- **印**（catalog `EdgeCacheHeaders`）: catalog のすべての API 応答は既定で `Cache-Control: no-store`、下の公開 GET が **200** で答えるときだけ `public, max-age=0, s-maxage=30, stale-while-revalidate=30`。
  - 対象は十四（ゲートウェイの書き換え後の経路）: `/api/content/{home, banners, notices, notices/{id}, events, events/{slug}}` · `/api/category/{categories, product/allsubcategories, product/subcategories}` · `/api/product/{frontpage, products, {slug}}` · `/api/search` · `/api/search/category`。どれも `User-Id` · Cookie · 言語を見ない（ガードがコントローラーのシグネチャで見る）。
  - 外すもの: サービス間の照会（`/api/{id}` · `products/info` · `cart/*` · `stock` · `color*`）、管理者（`/api/content/admin/**`）、内部（`/api/internal/**`）、企画展のクーポン提案、POST、エラー（まれなフィルターの 503 を 30 秒間みんなに返さないように）、`probe` クエリ付きのリクエスト。
  - `max-age=0` — ブラウザーはこれまでどおり毎回取得する（管理者の修正 · 在庫が再読み込みですぐ見える）。`s-maxage=30` — 前段だけ 30 秒（最初の画面の Pod メモリーキャッシュ `HomeViewCache` と同じ大きさ）。在庫表示はその分遅れることがある — 注文 · 決済はサーバーが在庫を見直す。
  - 止める: `catalog.edge-cache.enabled=false`（すべて no-store）、寿命は `catalog.edge-cache.s-maxage` · `stale-while-revalidate`。
- **Cloudflare の規則**（デプロイ後 · 利用者の作業 — docs/85 §9-4）: Cache Rules を一つ — ホストが `www.ysyproject.com` で経路が `/catalog-service/api/` で始まれば「Eligible for cache」、Edge TTL は「オリジンの Cache-Control に従い、なければバイパス」、Browser TTL はオリジンに従う。規則を止めればすぐ元どおり。
- **SLO への影響**
  - キャッシュから出た応答はサービス側 SLI（`http_server_requests`）と `gateway` SLI に残らない — 規則を有効にした後、その SLI は「キャッシュを通り過ぎたリクエスト」だけを見る（リクエスト数が減り、リクエストの下限 0.03 を下回ることがある）。
  - 外部プローブの API 対象は `?probe=site-probe` でキャッシュを通り過ぎる — クエリが違えば前段のキャッシュキーも違い、オリジンはそのリクエストに no-store を付ける。外すとオリジンが落ちてもキャッシュの 200 でプローブが成功する（ガードが対象の `probe=` を見る）。
  - `stale-while-revalidate` — 期限切れ直後は古い応答を返しながら裏で取り直す。オリジンが少し遅くても客は待たない。
- **テスト**: catalog `EdgeCacheHeadersTest`（7）— 一覧の GET 200 は public 一行、一覧外 · POST · エラー · プローブ · 本文のない応答は no-store、止めれば no-store、寿命の設定、**一覧の経路が実在する GET で、そのハンドラーがヘッダー · Cookie · リクエストオブジェクト · Principal · Locale を読まないこと**、管理者 · 内部 · 在庫 · カート · サービス照会は一覧外、`WebMvcConfig` の登録。`SloRulesTest` — API プローブ対象の `probe=`。変異の確認: 在庫を一覧に · エラーも public · プローブも public · 既定の no-store を削除 · 登録を削除 · POST も public → `EdgeCacheHeadersTest` が失敗、プローブ対象の `?probe=` を削除 → `SloRulesTest` が失敗。

#### 2-9-1. ヒット率の計測 — ノート PC 1 台 + モデル（2026-11-27）

- **なぜ**: 規則を有効にした後の Cloudflare ダッシュボード（1 日）は Hit 20 · Revalidated 8.2k · Expired 6.41k だった。受け取ったログ（2,000 行 · 8 時間）の 96% は自前の外部プローブ（30 秒ごとに `/` · `?probe=` 付きホーム — 設計どおり dynamic · bypass）で、客のリクエストは数回だけだった。30 秒以内に同じアドレスが同じデータセンターへもう一度来て初めて HIT なので、**今のトラフィックでは 5,000 リクエスト/秒のヒット率は分からない**。Revalidated はオリジンが 304 で答えたもの — オリジンへリクエストが行く（catalog には ETag がなく、frontend nginx 側）。
- **なぜ 5,000 を直接送らないか**: 外れたリクエスト（詳細 · 検索のロングテール）はオリジンへ行き、本番オリジンの天井は 174.6（§4-1）· IP 1 つなので流入制限（毎秒 20 · バースト 40 — 外れたリクエストだけがゲートウェイに届く）· データセンター 1 か所しか見えず実際より良く出る · 回線。だから**低い到着率で URL 種別ごとのヒット率を測り、5,000 はモデルで計算する**。
- **測る** — `ops/k6/edge-cache.js`（ノート PC の k6、ops/53 の外 — クラスター内の k6 Job は Cloudflare を通らない）:
  ```bash
  RATES=10,25,50 HOLD=10m PRODUCTS=<本番の商品数> PRODUCT_ID_OFFSET=<最初の id − 1> k6 run ops/k6/edge-cache.js
  ```
  種別（`edge-plan.js` CLASSES · 既定の比重 `DEFAULT_MIX`）: ホーム · バナー · カテゴリー一覧（アドレス 1）· 検索 1 · 2 ページ（カテゴリーごと）· 深いページ 3 〜 `DEEP_PAGES`（50）· 人気商品（ホーム · カテゴリー 1 ページ目から `HOT` 200 件、Zipf `ZIPF` 1.0）· ロングテールの詳細（`PRODUCTS` の範囲 — なければ外す）。到着率ごとに先頭の `WARM`（1 分）は数えない。リクエストごとに `cf-cache-status` を種別 · 到着率のタグで数え、`edge-cache-summary.json` へ。
- **安全装置**（`edge-plan.js`）: 到着率 ≤ `EDGE_MAX_RATE`（既定 50、上げても 100 まで）、計測全体が本番バックアップ時間帯（02:45 〜 05:15 UTC）と重なれば始めない、403（ボット遮断）20 · 429 100 · 5xx 50 で自ら止まる、`CF-Connecting-IP` · `probe=` を載せない、Accept は JSON（`*/*` は CBOR — キャッシュ外）。hit · stale · updating だけを前段から出たものと数える — revalidated · expired はオリジン。
- **計算する** — `ops/tools/edge-cache-model.py`: アドレス 1 つがデータセンター 1 か所に毎秒 λ で来ればヒット率は λT/(1+λT)（T = s-maxage 30 秒、stale-while-revalidate は入れない — 保守的）。`--measured edge-cache-summary.json` なら、まず測った値とモデル（P=1）を種別ごとに並べ、その回の宇宙（カテゴリー · 人気商品 · 商品数）で `--rate`（5,000）を `--pops`（1 · 3 · 6）× `--zipf` で計算する。`--uncacheable`（0.10 — ログイン · カート · 注文 · 在庫 · SSE）は常にオリジン。オリジンが `--ceiling`（174.6）を超えれば終了コード 3。
- **既定の仮定での最初の計算（2026-11-27、計測前）**: 5,000 リクエスト/秒でヒット率 77 〜 80% · **オリジン 985 〜 1,128 リクエスト/秒 = 本番天井の 5.6 〜 6.5 倍**。ホーム · カテゴリー · 1 ページ目 · 人気商品はほぼ 100%、ロングテールの詳細は 0 〜 1%、深いページは 70 〜 93% — オリジンに残るものの大半はキャッシュ外のリクエスト（500）とロングテール（450）。前段キャッシュだけでは埋まらない — オリジン側（docs/89 段階 1 · 2）の大きさはこのオリジンのリクエスト/秒で決める。計測結果はこの行の下に。

- **最初の計測（2026-11-27、MacBook · 自宅回線 · 本番 `ff79a3e91dc4`、`PRODUCTS=2000000 PRODUCT_ID_OFFSET=1000000` — デモ商品 1,000,001 〜 3,000,000 で隙間なし · 元の商品 1 〜 250）**: 試し（毎秒 10 · 3 分）も本計測（10 → 25 → 50 · 各 10 分）も 403 · 429 · 5xx で止まらなかった。測ったヒット率（前段から出た割合）vs モデル（データセンター 1 か所）:

  | 種別 | 10 測定 / モデル | 25 測定 / モデル | 50 測定 / モデル |
  |---|---|---|---|
  | home | 98.3 / 98.4 | 99.3 / 99.3 | 99.3 / 99.7 |
  | banners | 96.8 / 96.8 | 98.7 / 98.7 | 99.0 / 99.3 |
  | categories | 94.2 / 93.8 | 97.4 / 97.4 | 98.1 / 98.7 |
  | search（1 ページ目） | 68.2 / 69.2 | 84.9 / 84.9 | 91.7 / 91.8 |
  | search2（2 ページ目） | 61.3 / 60.0 | 78.8 / 78.9 | 87.6 / 88.2 |
  | search_deep | 3.0 / 3.0 | 7.5 / 7.2 | 13.4 / 13.5 |
  | product_hot | 45.5 / 49.3 | 63.4 / 63.2 | 73.3 / 73.0 |
  | product_tail | 0.0 / 0.0 | 0.0 / 0.0 | 0.0 / 0.0 |

  - **モデル λT/(1+λT) は Cloudflare と合う** — 25 · 50 ではすべての種別が 0.6 ポイント以内（10 の人気商品 −3.8 は標本 1,056 の揺れ）。だから 5,000 の計算（上の行）をこのモデルで信じて使う。`stale-while-revalidate` の効果は見えない（あれば測定値がモデルより高い）— モデルから外したのは正しい。
  - 残る仮定は三つ — キャッシュ外のリクエストの割合（10% — 測り方は §2-9-2）、客が分かれるデータセンターの数、オリジンの天井（174.6、11-23 のイメージ）。オリジンに残るリクエストの高い形（ロングテールの詳細 · 深いページ）で測った天井は §4-1-2。
  - **Cloudflare のダッシュボードで突き合わせ**（Logs → HTTP requests、同じ時間帯）: Hit 36,354（67%）· Expired 9,124（17%）· Miss 6,335（12%）· Dynamic 1,201 · Bypass 718 · None 159 · Revalidated 11（合計 ≈ 5.4 万）— k6 の前段応答 70.7%（31,701 / 44,854、到着率ごとに先頭 1 分を除く）と合う（ダッシュボードにはウォームアップ 1 分 · プローブ · HTML · クローラーが余分に入る）。`Stale` · `Updating` 0 — Cloudflare の `stale-while-revalidate` は今回も見えなかった。Mitigated 0 — ノート PC 1 台の毎秒 50 はボット遮断にかからなかった。
  - 🐛 本計測の終わり（1782 秒）にノート PC の DNS が一瞬失敗し、応答のないリクエストが `none` として混ざった（50 の標本に数十件）— 今は status 0 をヒット率に入れない（テスト `EdgeCacheToolTest`）。
- **テスト**: `EdgeCacheToolTest`（4）— 種別 · 既定の比重が k6 とモデルで同じ、計画の点検（上限 · 100 · バックアップ時間帯 · 日付またぎ · revalidated はオリジン）、k6 モジュールの偽物で node 上で setup → リクエスト → 要約 → モデル（WARM 除外 · ヘッダー · 停止の閾値 · 宇宙）、モデルの式 · データセンター · 終了コード。変異の確認 9 通り（バックアップ時間帯 · revalidated をヒット · 100 超の拒否 · WARM · Accept · 403 で停止 · データセンターの分割 · 終了コード）はすべて失敗 — `Math.min` の上限は 100 超の拒否行と重なり、それだけでは失敗しない。

#### 2-9-2. キャッシュ外のリクエストの割合 — ブラウザーの HAR で（2026-11-27）

- **なぜ**: モデルの `--uncacheable`（0.10）はオリジンに残るリクエストのうち最大の項（5,000 で 500 リクエスト/秒）なのに仮定だった。客がほとんどいないので本番の指標では測れない — 客の流れ一つをブラウザーで一周記録すれば、ページ一つが呼ぶリクエストの構成は人数に関係なく同じだ。
- **記録**: 本番サイトで開発者ツール → Network → **Preserve log** を有効 → 流れ一つ（例: 見るだけ · ログインしてカートに入れ注文まで · チャット相談）→ **Save all as HAR**。流れごとにファイル一つ。⚠️ HAR には Cookie · トークン · 住所などの個人情報がそのまま入る — コミットしない（`.gitignore` の `*.har`）· 共有しない · 使い終わったら消す。
- **計算** — `ops/tools/har-cacheable.py`:
  ```bash
  python3 ops/tools/har-cacheable.py browse.har:8 buyer.har:2 --json har-summary.json
  ```
  `ファイル:比重` の比重はその流れの客の割合（なければ 1）。出力の `--uncacheable <値>` をそのままモデルに入れる。
  - 判定は応答ヘッダーそのまま（本番の実際の動作）: API リクエスト（サイトのホスト · 最初の区切りが `*-service` · `saga-projection`）だけを数え、**前段で受けられる** = 200 · `public` · 前段の寿命 > 0（`s-maxage`、なければ `max-age` — Cloudflare の規則はオリジンに従う）、それ以外はキャッシュ外。SSE · SockJS は「長く開く」として別に（リクエストは一つだが接続を握る — 接続の上限は別の測定）。ブラウザーのキャッシュから出たもの · HTML · 静的ファイル · 外部ホストは数えない。
  - キャッシュ外の経路を流れの比重で混ぜた割合（オリジンに何が残るか — 経路の数字 · 長い名前は `{id}` · `{slug}` にまとめて出す、クエリ · ヘッダーの値は出さない）と、前段で受けられるリクエストをモデルの種別（home · banners · categories · search · search2 · search_deep · product …）に分けた割合 — モデルの `DEFAULT_MIX` と比べてみる。
  - `cf-cache-status` が一つもなければ Cloudflare を通らない記録（実習 · port-forward）だと知らせる、API のない HAR は終了コード 2。
- **テスト**: `HarCacheableToolTest`（4）— 流れ二つをまねた HAR（リクエストごとにトークン · Cookie を載せる）で判定 · 比重平均 · 出力にトークン · Cookie · 商品名 · クエリがない · `.gitignore` の `*.har` · Cloudflare 外の警告。変異の確認 10 通り（エラーも前段可 · 寿命を見ない · max-age の代替なし · s-maxage を優先しない · ブラウザーキャッシュを数える · SockJS · 比重を無視 · id をそのまま · 外部ホスト · gitignore）はすべて失敗。

---

## 3. Kafka コンシューマー遅延

- common の `KafkaConsumerMetricsAutoConfiguration` がすべてのコンシューマーファクトリーに `MicrometerConsumerListener` を付けます — ファクトリーの Bean ならそれに、リスナーコンテナファクトリーの Bean ならその中のファクトリーに（ほとんどのサービスは `new DefaultKafkaConsumerFactory` をコンテナファクトリーに直接渡します）。すでに付いていれば足しません。無効にするには `ecommerce.kafka.consumer-metrics.enabled=false`。
- 見る指標: `kafka_consumer_fetch_manager_records_lag_max`（クライアントごとにパーティション中で最大の遅延）。トピック · パーティション別は `kafka_consumer_fetch_manager_records_lag`。
- 警報 `KafkaConsumerLagHigh`: サービス · トピックごとに 1,000 件が 10 分（warning）。負荷測定中ならそれが結果です。
- テスト `KafkaConsumerMetricsTest` — コンテナファクトリーの中 · ファクトリーの Bean · すでに付いているもの（一つだけ）· 無効化。変異の確認: コンテナファクトリーの分岐の削除 · 重複確認の削除 → 失敗。

---

## 4. 天井の測定 — `ops/53 ceiling`

```bash
# 実習クラスター（本番アドレスは拒否）。先に流入制限を上げる（docs/83 §3）— でなければ天井は毎秒 20 の 429 になる
./ops/53-load-k6.sh limits load
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse          # 全リクエストの p99 ≤ 300ms · スループット目標 1,000 と比べる
PROM=http://<obs-vm>:9090 CEILING_RATES=5,10,20,40 ./ops/53-load-k6.sh ceiling order   # order_create の p99 ≤ 1 秒
./ops/53-load-k6.sh limits default
```

- **階段** `CEILING_RATES`（既定 10,20,50,100,200,400 — 毎秒の反復）、階段ごとに `CEILING_RAMP`（30s）で上げて `CEILING_HOLD`（3m）維持。階段ごとにこのスクリプトを一回ずつ呼び直すので、検査 · `meta.txt` は通常の回と同じです。
- **判定**（k6 の要約）: p99 ≤ `CEILING_P99_MS` · 5xx の割合 ≤ `CEILING_MAX_5XX`（0.1% — 目標可用性 99.9% のバジェット。天井は段階 2 · 3 の大きさを決めるので目標値で測る）。browse は一覧 · 検索のリクエストも 300ms で見るので `catalog-search`（95% が 1 秒）より厳しい — 保守的な天井です。破れた階段で止まり、**その前の階段が天井**です。捨てられた反復（`dropped_iterations`）が 1% を超えたら負荷機が先に足りないので止まり、「サーバーの天井はまだ分からない」と書きます — 負荷 VM を増やします（ceiling は `SPLIT` と一緒に使いません）。
- **事前チェック — ES 索引**（browse · mixed、2026-11-23）: 名前検索が ES に向かう構成（`SEARCH_ENGINE=es` かつフラグ `catalog.search-engine` の es 比率 > 0、または `ops/53 search es` でフラグファイルを空にした配備）なのにエイリアス `product-alias` が空なら、k6 を呼ぶ前に止まります。索引が無いと catalog は警告一行とともに PostgreSQL `LIKE` にフォールバックし、その遅延が天井になります — 実習（商品 1,000 万）で再索引を忘れたまま測ると、catalog CPU 20% の最初の階段（10）が名前検索の p99 2.4 秒のせいで p99 490ms で破れました（他のリクエストはすべて p99 60ms 未満）。名前検索の比率は browse.js と同じく `NAME_SEARCH`、無ければデータ規模モード（`PRODUCTS`）で 0.2。索引の文書数が `PRODUCTS` より少なければ警告のみ。再索引は `ops/03-enable-es-search.sh`（docs/13 §3）、名前検索なしで測るなら `NAME_SEARCH=0`、飛ばすなら `CEILING_ES_CHECK=0`。フラグが読めなければ確かめる側に倒します。 テスト `LoadK6ScriptTest` +1（空の索引なら k6 の前に拒否 · mixed も · 配備 env が ConfigMap に優先 · フラグファイルを空にすれば ES · 索引があれば通過 · 商品数より少なければ警告 · `NAME_SEARCH=0` · postgres · es 0% · スキップ · 規模モードでなければ確認なし · フラグが読めなければ確認）— 変異 7 種（呼び出し削除 · mixed 除外 · フラグファイル分岐 · 配備 env 無視 · 読めなければスキップ · 規模モードの既定値 · エンジン確認削除）すべて失敗。
- **スループット目標**: `CEILING_TARGET_RPS`（browse · mixed の既定 1,000 — §2-5）— ceiling.md の冒頭に「超える · 届かない（目標の何 %）· まだ分からない」を書きます。
- **サーバー側**（`PROM` があれば階段の**維持区間** — setup · 上げ · 下げを除く、2026-11-24）: サービス別のリクエスト/秒 · Pod 数（→ **Pod あたりリクエスト/秒**）· CPU 平均 · DB 接続待ちの最大 · Kafka 遅延の最大。「詰まった場所の候補」は CPU 80% 以上 · 待ち > 0 · 遅延 > 1,000。
- 結果: `load-results/ceiling-<シナリオ>-<時刻>/ceiling.md`（階段の表 + サービス別の表）、階段ごとの回のフォルダーは `steps/<階段>/`。
- テスト `LoadK6ScriptTest`（偽の k6 · 偽の Prometheus）: 200 で止まり 400 は回さない · スループット目標との比較（届かない · 超える · order はなし）· order は order_create の p99 · 5xx · 負荷機不足 · 本番アドレス · STAGES · SPLIT · 減っていく階段の拒否。変異の確認: 止まらない · 負荷機の判定の削除 → 失敗。

### 4-1. 天井の表（段階 0 の完了条件 — 測ったら埋める）

| サービス | Pod あたりリクエスト/秒（SLO 内） | 先に詰まった場所 | シナリオ · 階段 | 日付 · コミット · 環境 |
|---|---|---|---|---|
| catalog-service | **174.6**(Pod 1、段 40 — CPU 35% · p99 16ms) | 違う — 段 80(369 リクエスト/秒)でも CPU 67% · DB プール待ち 0 · エラー 0 | browse · 5,10,20,40,80 | 2026-11-23 06:31 UTC · `f5c04e958cb7` · 本番(OCI Ampere 1 ノード + リモート 1 — frontend のみ) |
| gateway-server | **174.6**(Pod 1、段 40 — CPU 32%) | **catalog のバルクヘッド**(`catalogServiceCircuitBreaker` 同時 25 · 待ち 0) — 段 80 で満杯 460 件 → 5xx 0.813%。GC ではない(docs/95 §5-2) | browse · 5,10,20,40,80 | 2026-11-23 06:31 UTC · `f5c04e958cb7` · 本番(OCI Ampere) |
| order-service | **≈ 67**(Pod 3、段 50 — 維持区間 CPU 50 〜 55% · order_create p99 408 〜 577ms · 5xx 0、4 回) | **ゲートウェイの order バルクヘッド**(`orderServiceCircuitBreaker` Pod あたり同時 25 · 待ち 0)— 段 60 は 4 回のうち 2 回だけ通過(5xx 0.001 〜 0.750%)、あふれた分が 5xx。その後ろに catalog の接続待ち 12 〜 33 · Serial GC の停止 ~350ms | order · 40,50,60,70 · **きれいなアカウント** 200 | 2026-11-26 12:20 〜 15:55 UTC · `24d3bd9c8167` · 実習(§4-1-1)— 以前の値(≈ 53 · 段 50 で catalog の CPU、11-24 `a50b0ee2d031`)は古いアカウント状態 |
| cart-service | **≈ 67**(Pod 3、段 40 — CPU 52% · 接続待ち 0) | 違う — cart の接続保持(§4-1-1 ⑤)を直した後は待ち 0 | order · 40,50 | 2026-11-24 16:26 UTC · `a50b0ee2d031` · 実習 |

参考までに、これまでの実習の回では catalog の Pod 一つが約 350 リクエスト/秒、ボトルネックは CPU（JSON シリアライズ）でした（docs/83 · docs/89 §0 #9）— そのときは SLO なしで「しきい値通過」で判定していました。実習クラスターの絶対値はコアを分け合った値なので、大きさの見積もりには比率 · ボトルネックの順序だけを使います（docs/83）。

### 4-1-1. 実習の天井（2026-11-23 〜 24）

条件: 実習ホスト（メモリ DDR4 128GB = 32GB 2R × 4 を **3200** — 公式 2666 超え、測定後 2666 に下げる）· 実習クラスター（VM）（エージェント 3 · データノード 1）· 商品 **1,000 万**（id 1,000,001 〜 11,000,000）· ES 再索引（docs/13）· レプリカ**固定**（`replicas load 3` — HPA 最小 = 最大、ゲートウェイ 3）· 流入制限を上げる · 1 コア Pod なので GC はすべて Serial。絶対値はコアを分け合った値（docs/83）— 比率 · 詰まった場所の順序で読む。

**browse**（`PRODUCTS=10000000 SPREAD=1`、段 100,150,200,250,300 · 30s 上げ + 3m 維持）

| catalog Pod | 名前検索 | 天井（通過した段 · リクエスト/秒 · p99） | 最初に崩れた段 | 詰まった場所 | 回 |
|---:|---|---|---|---|---|
| 3 | 0 | **150 · 686.9 · 29ms** | 200 · 914.7 · 5xx 0.218% | catalog CPU 88% · 接続待ち 19 | `20261124T000730Z` · `25b626c67e2c` |
| 4 | 0 | **200 · 914.0 · 57ms** | 250 · 1,134.1 · 5xx 5.37% | catalog CPU 87% · 待ち 42 | `20261123T224808Z` · `25b626c67e2c` |
| 5 | 0 | **200 · 913.7 · 65ms** | 250 · 1,142.6 · 5xx 0.291% | ゲートウェイの catalog バルクヘッドの瞬間的なあふれ（catalog CPU 80% · ゲートウェイ CPU 72% · 403/秒/Pod） | `20261123T233830Z` · `25b626c67e2c`（前半 HPA 3 → 5 — 段 200 · 250 のみ） |
| 3 | 0.2 · 修正前 | **なし** — 段 100 で 5xx 1.1 〜 16.7% | 100 | ES 名前検索が常に失敗し PostgreSQL `LIKE` へフォールバック（下の ③） | `20261124T002028Z` ほか |
| 3 | **0.2 · 修正後** | **150 · 714.3 · 36ms** | 200 · 948.6 · 5xx 15.5% | catalog CPU 89% · 待ち 54 — 名前検索 0 と同じ段 | `20261124T144651Z` · `c5515a063f18` |

- **天井を決めるのは catalog の CPU** — 1 コア Pod 一つが ~280 〜 320 リクエスト/秒で埋まる。catalog 3 → 4 で一段、4 → 5 は同じ段（ゲートウェイのバルクヘッド · CPU が次の限界）。目標 1,000 リクエスト/秒は段 200（~914）と 250（~1,140）の間。
- **5xx はすべてゲートウェイのバルクヘッド**（`BulkheadFullException`、Pod あたり同時 25 · 待ち 0）— catalog 自身の 5xx は 0。catalog が詰まるとゲートウェイがすぐ切る（設計どおり）。段 200 の瞬間的なあふれは Serial の**全体 GC 停止**（catalog 最大 387ms · order 343ms、Pod ごとに 30 〜 60 分に一度）と重なる — 次の実験は §4-3 の GC 比較。

**order**（`USERS=200`、デモアカウントごとにログイン — 段ごとに setup ≈ 4 分、数字は維持区間）

| 段 | リクエスト/秒（ゲートウェイ） | order_create p99 · 5xx | catalog CPU · 待ち | cart の待ち | 判定 |
|---:|---:|---|---|---|---|
| 40（修正前、アカウント 100） | 440 | 150ms · 0 | 52% · 0 | 0 | 通過 |
| 60（修正前） | 554 | 908ms · 6.08%（カートの経路のみ） | 87% · 17 | **40** | ❌ cart |
| 40（修正後 `a50b0ee2d031`） | 441 | 463ms · 0 | 72% · 13 | 0 | 通過 |
| 50（修正後） | 517 | 1,227ms · 1.86% | **85 〜 91% · 107** | 0 | ❌ catalog の CPU |

**order — cart → catalog の呼び出しを減らす前 · 後（2026-11-25、メモリ 2666）** — 同じ段 40,50,60,70 · デモアカウント 200 · Pod 3 固定 · 同じ k6 スクリプト（`b07e60e79`）。この日からメモリを公式の **2666** に下げた（上の表は 3200）。cart が注文一回で catalog を呼ぶ回数（コード上）7 → 5（`90e4d6d5e` — 追加の応答 · チェックアウトの色）。

| 回 | BIOS · イメージ | 段 | catalog リクエスト/秒（注文 1 回あたり） | catalog CPU · 待ち | cart CPU | order_create p99 · 5xx | 判定 |
|---|---|---:|---:|---|---:|---|---|
| ② 修正前 | アンダーボルト Auto · `a50b0ee2d031` | 40 | 575.8（14.4） | 65% · 10 | 47% | 474ms · 0 | 通過 |
| | | 50 | 693.3（13.9） | 79% · 80 | 49% | 1,051ms · 1.04% | ❌ catalog |
| ①' 修正後 | アンダーボルト Auto · `b07e60e792bd` | 40 | **531.1（13.3）** | **58%** · 5 | 40% | **336ms** · 0 | 通過 |
| | | 50 | 642.0（12.8） | 79% · 105 | 45% | 1,395ms · 1.01% | ❌ catalog |
| （① 修正後、参考） | アンダーボルト · `b07e60e792bd` | 40 · 50 | — | 59% · 13 / 77% · 92 | 40 · 45% | 426ms · 0 / 1,146ms · 0.47% | 通過 / ❌ |

回: ② `ceiling-order-20261125T010613Z` · ①' `ceiling-order-20261125T001054Z`（PROM を抜かしたのでサーバー側は同じ維持区間で後から問い直した — それで生まれた `ceiling rejudge`）· ① `ceiling-order-20261124T230730Z`。

- **cart の修正で catalog の負荷が減った** — 同じ条件で catalog のリクエストが約 8% ↓（注文 1 回あたり 14.4 → 13.3 — コード上の 7 → 5 はカートキャッシュが空の経路で、実際の流れでは一部が元からキャッシュに逃げていたと見る）、段 40 の catalog CPU 65% → 58%（約 11% ↓）· p99 474 → 336ms · cart CPU 47 → 40%。
- **天井はそのまま段 40** — 段 50 は両方とも catalog CPU 79% · 接続待ち 80 〜 105 で SLO（p99 1 秒 · 5xx 0.1%）を超えた。失敗した段同士の p99 の差（1,051 vs 1,395）は揺れの範囲。次の天井は catalog のリクエストあたりの仕事（商品関連の N+1 · `/api/products/info` の重い商品 DTO）· GC 停止（Serial 全体 GC 350ms 前後 — [docs/92 §4-2-1](92-jvm-measurement-scenarios.md)）· catalog の Pod 数。
- 「負荷機が先に足りなかった」（①）は負荷 VM の CPU ではなく **VU 上限（= アカウント 200）** — 応答が遅くなり一反復が平均 3.2 秒 · p95 5.1 秒になると VU 200 で毎秒 50 を満たせなかった（サーバーが遅くなった結果なので判定は同じ）。
- 3200 · アンダーボルト（上の表）の修正前の段 40 catalog CPU 72% vs 2666 · Auto 65% — メモリの速度よりアンダーボルトのクロックの差と見えるが、これだけでは分けられない。
- ⚠️ ① の測定の 1 分後（2026-11-24 23:23:39 UTC）ホストがハードウェアエラーでリセットした — `Previous system reset reason [0x08000800]: an uncorrected error caused a data fabric sync flood event` · MCE Bank 5（CPU の実行ユニット）。メモリ 2666 でも起きたので CPU 側と見て BIOS のアンダーボルトを Auto に戻した — その後 ①' · ② の二回（各 30 分余り）はリセットなしで終わった。

**本番ビルド · 新ビルド — 同じ条件で browse · order（2026-11-26、メモリ 2666 · アンダーボルト Auto）** — 本番 `60062dd5c688` と新ビルド `24d3bd9c8167`（catalog SKU → 色のバッチ `24d3bd9c8`）を同じ状態で順に（再起動なし）: Pod 六つ（catalog · gateway · order · cart · coupon · user）3 固定 · 流入制限 2000/4000 · 回ごとに `KEEP_FACETS=1 flush-cache` → ウォームアップ 3 分 → 天井、k6 スクリプト `24d3bd9c816`（両ビルド同じ）。

| シナリオ | 段 | ビルド | catalog リクエスト/秒 | catalog CPU · 待ち | p99 | 5xx | 判定 |
|---|---:|---|---:|---|---:|---:|---|
| browse（名前検索 0.2） | 100 | 本番 | 521.5 | 50% · 0 | 78ms | 0.006% | 通過 |
| | | 新 | 518.6 | 43% · 0 | 49ms | 0.007% | 通過 |
| | 150 | 本番 | 782.7 | 61% · 0 | 56ms | 0.029% | 通過 |
| | | 新 | 778.6 | 61% · 1 | 53ms | 0.053% | 通過 |
| | 200 | 本番 | 1,037.3 | 84% · 13 | 96ms | 0.118% | ❌ 5xx |
| | | 新 | 1,037.3 | 88% · 25 | 136ms | 0.289% | ❌ 5xx |
| order（アカウント 200） | 40 | 本番 | 528.9 | 56% · 6 | 438ms | 0 | 通過 |
| | | 新 | 531.1 | **53%** · 10 | 581ms | 0.001% | 通過 |
| | 50 | 本番 | 664.2 | 73% · 10 | 324ms | 0 | 通過 |
| | | 新 | 664.4 | **67%** · 6 | 377ms | 0 | 通過 |
| | 60 | 本番 | 707.2 | 89% · 89 | 1,180ms | 1.36% | ❌ catalog |
| | | 新 | **732.6** | **78%** · 90 | 1,153ms | 1.14% | ❌ 接続待ち |

回: browse 本番 `ceiling-browse-20261126T005531Z` · 新 `ceiling-browse-20261126T020613Z`、order 本番 `ceiling-order-20261126T011616Z` · 新 `ceiling-order-20261126T023926Z`。

- **browse は揺れの範囲** — 天井は両方とも段 150（714 リクエスト/秒）。catalog CPU の差は段ごとに向きが違う（−7 · 0 · +4 ポイント）。トップ画面 · 検索カードは大半が Redis キャッシュから出るので、今回の修正はキャッシュを外れたリクエストだけを減らす。段 200 の 5xx は両ビルドともすべての経路に均等（経路ごとに 0.1 〜 0.3%）— catalog が飽和したときゲートウェイのバルクヘッドがあふれる形で、新コードの特定経路の欠陥ではない。
- **order は catalog のリクエストあたりの CPU が減った** — CPU ÷ catalog リクエスト/秒で段 40 · 50 · 60 で 6 · 8 · 15% ↓、段 60 はリクエストを多く受けながら（707 → 733/秒）CPU 89 → 78%。三段が同じ向きで、負荷が大きいほど差が広がるので揺れではなく修正の効果と見る（カート · チェックアウトが呼ぶ `/api/products/info` · `/api/cart/info` が SKU ごとに出していた色の SELECT）。
- **天井はそのまま段 50** — 新ビルドの段 60 は CPU に余裕（78%）があるのに接続待ち 90 で本番ビルドと同じ。次の限界は catalog の DB 接続（データソースあたりプール 5 · 接続を長く握るクエリ · Serial GC 停止 最大 330ms の間に縛られる）と見る — `ops/53 pool` でプールの大きさを変えて段 60 を測り直せば分けられる（検索バルクヘッドの数と一緒に）。
- ⚠️ **同じコードでも段 50 は境界線** — 11-25 の ①'（`b07e60e792bd`、order 経路のコードは `60062dd5c688` と同じ）は段 50 で catalog 79% · 待ち 105 で失敗、11-26 の本番ビルドは 73% · 10 で通過。反復あたりのリクエスト数は同じ（段 40 反復 8,014 回にリクエスト約 88,000 — 反復あたり 11.0）。11-25 はハードウェアのリセット · 再起動の直後で DB が冷えていた（ウォームアップ最初のリクエストが 504）— だからビルドの比較は同じ日 · 同じ状態の二回でだけ行う。

**order — きれいなアカウントで 4 回（2026-11-26 12:20 〜 15:55 UTC、新ビルド `24d3bd9c8167` · k6 `11c5890f65e`）** — 上の A/B と同じ条件（6 サービスの Pod 3 固定 · アカウント 200 · 段 40,50,60,70）で、**回ごとにまだ使っていないアカウント区間**（`ID_OFFSET`）。下の「隠れた変数」を見つけた後の測定。数字は `ceiling rejudge`（新しい判定 — ゲートウェイの候補）の結果。

| 回 | アカウント | 段 50 p99 · 5xx | 段 60 p99 · 5xx | 段 60 ゲートウェイ → order 5xx · バルクヘッドの残り枠 | 段 70 | 天井 |
|---|---|---|---|---|---|---|
| `ceiling-order-20261126T122045Z` | 201 〜 400 | 577ms · 0 | 377ms · 0.001% | 0 · — | 996ms · 0.563% — order 5xx 731 · 残り枠 0/25 · VU 上限（必要 210） | 60 |
| `…124940Z` | 401 〜 600 | 408ms · 0 | 558ms · 0.006% | 9 · — | 915ms · 0.799% — order 5xx 1,035 · 残り枠 0/25 · VU 上限（必要 218） | 60 |
| `…144728Z` | 601 〜 800 | 411ms · 0 | 688ms · **0.291%** | **404 · 1/25** | （回していない） | 50 |
| `…153821Z` | 1201 〜 1400（ウォームアップ 1401 〜 1600） | 420ms · 0 | 748ms · **0.750%** | **1,007 · 1/25** | （回していない） | 50 |

- **order の天井は「段 50 は安定 · 60 は境界」** — 段 50 は 4 回とも 5xx 0 · p99 ≤ 577ms。段 60 は 2 回通過 · 2 回失敗。
- **5xx はすべてゲートウェイの order バルクヘッド** — ゲートウェイのログ `BulkheadFullException: Bulkhead 'orderServiceCircuitBreaker' is full` の数 = k6 の 5xx の数（144728Z 段 60: 383 · 388）、失敗したチェックも order 経路だけ（`order_create` · `order_detail` · 振込案内の開始 · 取り消し — カート · catalog は 0）。ゲートウェイ Pod あたり order へ同時 25 · 待ち 0（×3 = 75）— order のリクエスト ~234/秒で平均応答が ~320ms を超えた瞬間に埋まる。p99 は SLO の内側（688 · 748ms）なのに、バルクヘッドが遅い応答をそのまま 503 に変える。その後ろで order の応答を遅らせるもの: order の Serial GC の停止（最大 380ms）· 注文作成が待つ catalog（接続待ち 12 〜 33）· cart。**上の A/B の「次の限界は catalog の接続」は訂正する** — 表の候補が接続待ちしか見せていなかった（A/B 2 回のゲートウェイのログは確認していない）。
- **段 70 の dropped は負荷 VM ではなく VU 上限** — VU 200 を使い切り、反復が 3.0 〜 3.1 秒（必要 VU 210 · 218）。5xx はサーバー側。
- **段 40 が段 50 より遅い**（694 · 685 · 817 · 817ms vs 577 · 408 · 411 · 420ms）— サーバー側の注文作成 p99 も段 40 の 3 分間ずっと 0.6 〜 0.8 秒で一様（跳ねではない）。最初の段がウォームアップの延長の役をしている（原因は切り分けていない）— 回の比較は段 50 から。
- ⚠️ **同じ条件なのに段 60 が回ごとに悪くなった**（5xx 0.001 → 0.006 → 0.291 → 0.750%）— 候補は回ごとにたまる注文（回あたり数万件 · orderdb が大きくなる）と、夕方の間のホストの状態。確認していない。

**隠れた変数 — アカウントの状態（2026-11-26 確認）**: 上の A/B（`011616Z` · `023926Z`）とそれ以前の order の回は、すべてアカウント 1 〜 200 だった。途中で切った回が残したもの:
- **振込待ち（`UNPAID`）の注文** — 顧客あたり 3 件まで（`bank-transfer.max-pending-per-customer`、期限 48 時間 · 期限切れのジョブは毎時）で、3 件たまったアカウントは振込案内が 400 — A/B の段ごとに 563 〜 1,037 件（反復の 7 〜 10%）。ウォームアップで `bank_transfer_start ✗ 84%` として表れた（その時のアカウント 1 〜 200: 1 件 66 · 2 件 42 · 3 件 24）。
- **カートの行** — アカウント 1 〜 200 にカート 179 · 行 926（最大 14）、201 〜 400 は行 161（最大 4）。
- そのため **反復一回が catalog を呼ぶ回数が 13.3**（A/B 段 40: 531 ÷ 40）**vs きれいなアカウント 11.0**（439 ÷ 40、4 回とも）。同じビルドが古いアカウントでは段 50、きれいなアカウントでは段 60 を（境界として）通過した — **A/B の比較そのものは有効**（2 回が同じアカウント状態 — 新ビルドの方が 400 が多かったのに、リクエストあたりの CPU が減った）、天井の絶対値は上の表を使う。
- 行の数が catalog の呼び出しを増やす経路は、コードで確認していない。

**測定で直したもの**（2026-11-23 〜 24 — 無効な回を作った原因とともに）:

1. **レプリカが測定中に変わる** — デプロイがデモの値（HPA 2 〜 3）に戻す; `replicas load` は減らすとき大きい最大を残していた（→ `175304f81` 最小 = 最大 = 数）。`replicas status [サービス…]`（`c3184b0d0`）。
2. **新しい Pod · デプロイ直後は温まる前** — catalog は起動 6 分（FacetWarmer の初回）後、再起動 · デプロイ直後は名前検索の経路も一度温めてから（再起動直後の最初の回は同じイメージで段 100 の 5xx 8.8%、温めた後は 0）。`replicas load` が測れる時刻を知らせる（`541c6106c`）。
3. **名前検索 — ES が常に失敗して `LIKE` へフォールバック** — 索引の `createdAt` が日付だけ（デモの生成器が午前 0 時 · Spring Data ES が `date_optional_time` で時刻を省く）で、結果を `ProductDocument`（LocalDateTime）に変える際に失敗。最初の修正 `FetchSourceFilter(true, {productId}, null)`（`25b626c67`）は Spring Data ES 5.5 が `fetchSource` があると includes を捨てるため効果なし → `c5515a063` 受け取る型を productId 一つに（コンテナ試験）。ES 呼び出しは検索のバルクヘッド · トランザクションの外で（`95e920a7d`）、時間の指標 `catalog_search_es_seconds`（負荷中の平均 92ms）。⚠️ 文書全体を `ProductDocument` で読む他のコードは、午前 0 時の商品があれば同じ理由で失敗する。
4. **キャッシュの削除** — 全体の `flush-cache` はフィルターメニューまで消し、最初のページの検索ごとに 1.5 秒（p99 1,518ms）→ `KEEP_FACETS=1`（`cfa06b607`）。そして検索結果のキーに空白があり `xargs` が切って**消せていなかった**（表示は見つけた数）→ `38289af7c`。そのため 11-23 · 24 の「消してから開始」した browse の回（上の表の名前検索 0 の 3 行）は、実際には前の回の検索結果キャッシュを引き継いでいた — キャッシュが本当に空の名前検索 0.2 の回（`144651Z`）も同じ天井なので結論は同じ。
5. **cart が catalog を呼ぶ間 DB 接続を握っていた** — `findByUserId`（宣言した照会メソッド）はトランザクションがなく、`NOT_SUPPORTED` 区間でも EntityManager がメソッドの終わりまで束ねられ Hibernate が接続を離さなかった（HOLD）→ プール 5 が遠隔待ちで埋まりカートの経路全体が 5xx（スレッドダンプ — 接続待ち 1,104 · SQL 実行 18）。`a50b0ee2d` 読み取りトランザクションに（コンテナ試験 `CartConnectionHoldTest` — 修正前 [1, 1, 1]、後 0）。
6. **ceiling のサーバー側の数字は維持区間だけ**（`b41e02408`）— 以前は k6 実行全体で、order のログイン setup に薄められていた（段 50 の表 38% · 308/秒 → 実際 85 〜 91% · ~680/秒）。
7. **order は回ごとに新しいアカウント区間**（2026-11-26）— 切った回 · 失敗した取り消しが振込待ちの注文（3 件の上限 → 400）とカートの行を残す。実習には負荷用アカウントが 10 万あるので `ID_OFFSET` を 200 ずつずらす、**ウォームアップも測定とは別の区間**（ウォームアップも注文を作る）。測定前の点検（実習の顧客 id = 7,000,000,000 + 番号）:
   `select n, count(*) from (select customer_id, count(*) n from orders.orders where order_status='UNPAID' and customer_id between 7000001201 and 7000001400 group by 1) t group by 1;`（orderdb — 空であること）· `select count(cp.*) from cart.cart c join cart.cart_product cp using (cart_id) where c.user_id between 7000001201 and 7000001400;`（cartdb — 0）。注文の状態を SQL で直さない（`OrderStatusChanger`）— 使った区間は飛ばす。2026-11-26 終了時点で 1 〜 800 · 1201 〜 1400 は汚れている、1001 〜 1200 · 1401 〜 1600 はウォームアップに使った。
8. **ceiling の判定 — dropped を二つに · ゲートウェイの候補**（`866169b2d`）— 到着率 × 反復平均 ≥ 最大 VU なら「VU 上限（USERS を上げるかサーバーを見る）」、そうでなければ「負荷 VM を増やす」; 5xx が破れたら（または VU 上限 + p99）見出しはサーバーの天井。詰まった所の候補にゲートウェイのルート別 5xx · バルクヘッドの残り枠（上限の 10% 以下）。上の 4 回は `ceiling rejudge` で判定し直した。
9. **loadgen の `origin` は VM の中のバンドルファイル**（`/home/ubuntu/ecommerce-msa.bundle`）— `git pull` だけでは新しいコミットが来ない。ホストでバンドルを作り直してそのパスへ移してから pull、**測定中は pull しない**（bash は実行中のスクリプトを少しずつ読む — ファイルが変わると違う行から読む）。

次の改善候補: cart → catalog の呼び出し数（注文一回で catalog ~14 回、うち `/api/products/info` が最多 — 2026-11-25 cart の分 7 → 5: カート追加の応答が今受けた商品を再び問うていたもの · チェックアウトが商品情報の SKU の色があるのに色を別に問うていたもの、テスト `CartCatalogCallCountTest` · 再測定は次のデプロイ後）· GC 比較（§4-3）· ゲートウェイのバルクヘッドの大きさ · catalog の商品関連の N+1 — 2026-11-25 修正: コレクションは既にバッチで、残っていたのは SKU → 色（LAZY ManyToOne）が SKU ごとに SELECT 一つ（`/api/products/info` 商品 20 · SKU 40 で SQL 48 → 9、`/api/cart/info` 26 → 7 — `ProductColor` に `@BatchSize`、テスト `ProductQueryCountTest` の商品を入れたガード — 以前のガードはテスト DB に商品が 0 件で空のまま通っていた；実習で測定（2026-11-26、上の表）: order の catalog リクエストあたり CPU 6 〜 15% ↓ · browse は揺れの範囲 · 天井はそのまま段 50 — 次の限界は catalog の接続待ち → きれいなアカウントで測り直すと段 60 が境界で、5xx はゲートウェイの order バルクヘッド（上の 4 回））。次: 測定の時だけゲートウェイのバルクヘッドの上限（`GATEWAY_BULKHEAD_MAX_CONCURRENT` 25 → 50）を上げ、バルクヘッドの後ろのサーバーの天井（catalog の接続 · GC）を測る · 回ごとに悪くなった原因（orderdb の大きさ）。

### 4-1-2. オリジンに残る形で測った天井 — `BROWSE_MIX`（2026-11-27）

- **なぜ**: 上の天井（browse）は 1 反復 = ホーム → バナー → 一覧 1 · 2 ページ → 詳細だ。前段キャッシュを有効にした後にオリジンへ来るのはその形ではない — ホーム · バナー · 1 ページ目 · 人気商品は前段がほぼ全部受け（§2-9-1 の実測 · モデル）、ロングテールの詳細 · 深いページだけが残る。リクエスト一つがより高いので、本当のオリジンの天井は browse の天井より低いはずだ — 5,000 に必要なオリジンの Pod 数はこの天井で計算する。
- **オプション**: `BROWSE_MIX`（`ops/k6/browse-mix.js`）— 与えると 1 反復 = 比重で選んだリクエスト**一つ**。種別は `home` · `banners` · `search`（1 ページ目）· `search2`（2 ページ目）· `search_deep`（2 〜 `DEEP_PAGES`）· `name_search` · `filter_search`（価格帯）· `product`（ホームの商品）· `product_cold`（`PRODUCTS` の範囲）。既定の `origin` = `product_cold:81,search_deep:14,product:3,search:1,search2:1`（§2-9-1 のモデルで 5,000 リクエスト/秒 · データセンター 3 か所 · キャッシュ外 10% のときオリジンに残る catalog のリクエスト — ロングテール ≈ 449 · 深いページ ≈ 79 · 人気 ≈ 19 · 一覧 1 · 2 ページ ≈ 4、合計 ≈ 551）。🐛 最初の版（2026-11-27）は `54 : 44 : 2` — 深いページを ≈ 370 と手で数え間違えた。今はテスト `EdgeCacheToolTest` が比重をモデルと種別ごとに 2 ポイント以内に縛る。キャッシュ外のリクエスト（ログイン · カート · 注文）は browse の外なので入れない — その分は order の天井で見る。
  - ⚠️ **到着率の意味が変わる** — 以前の browse は反復/秒（リクエスト約 5 つ）、`BROWSE_MIX` はリクエスト/秒。段をその分大きくする。
  - `search_deep` · `filter_search` · `product_cold` は `PRODUCTS` が必要（なければ k6 が始まらない）。`NAME_SEARCH` は使われない — ES 索引の確認（ceiling）は比重に `name_search` があるときだけ。
  - ops/53 は名前一つか `種別:比重,…` だけを受け（それ以外は拒否）meta.txt に `browse_mix=` を残す、`report` は商品の欄に `·比重` を付けて以前の browse の回と比べないようにする。
- **実習で**（商品 1,000 万 — §4-1-1 の条件、深いページはモデルと同じく 50）:
  ```bash
  BROWSE_MIX=origin PRODUCTS=10000000 DEEP_PAGES=50 NAME_SEARCH=0 CEILING_RATES=100,200,300,400,600,800 PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse
  ```
  結果はこの節の表に（リクエスト/秒 · Pod あたり · 詰まった所）。本番の読み取り天井（§4-2）も同じ変数を足せばオリジンの形で測る（`PROD_MAX_RATE` 200 はそのまま）。
- **最初の計測（2026-11-27 15:06 UTC、コミット `72ed138c` · 実習クラスター、ノート PC から SSH トンネル· 商品 1,000 万 · `DEEP_PAGES=50` · catalog · gateway 3）** — ⚠️ **古い `origin`（深いページ 44% — モデルの約 3 倍）で測った**。深いページは DB を使う高いリクエストなので、下の天井は実際のオリジンの形より悲観的だ — 直した `origin` で測り直す。

  | 段 | リクエスト/秒 | p99 | 5xx | catalog Pod あたり · CPU · 接続待ち |
  |---:|---:|---:|---:|---|
  | 100 | 91.9 | 59ms | 0 | 33.9 · 25% · 0 |
  | 200 | 183.5 | 42ms | 0 | 66.9 · 22% · 0 |
  | 300 | 275.1 | 21ms | 0 | 100.3 · 25% · 0 |
  | 400 | **366.6** | 22ms | 0 | 132.8 · 33% · 0 |
  | 600 | 549.8 | 42ms | **0.144%** ❌ | 200.1 · 51% · **8** |

  - **天井 = 段 400（366.6 リクエスト/秒 · catalog Pod あたり ≈ 133）**。破れた段も p99 は 42ms — 遅くなったのではなく**速い拒否**（5xx）だ。catalog CPU 51% · 接続待ち 8 — CPU ではなく **DB 側**（プール 5 · 検索バルクヘッド Pod ごとに 3）が先に埋まる。browse の天井（§4-1-1、Pod あたり ≈ 229 · CPU 88% で破れた）とは詰まる所が違う。ゲートウェイの GC 停止最大 242ms（Serial）もその段だけ。
  - 確認: その回の `sum(increase(catalog_search_bulkhead_rejected_total[30m]))` = **0** — 検索バルクヘッドではない。
- **直した `origin` で測り直し（2026-11-27 15:52 UTC、`ceiling-browse-20261127T155159Z` · コミット `67ca9fab` · 同じ条件）— この節の代表値**:

  | 段 | リクエスト/秒 | p99 | 5xx | catalog Pod あたり · CPU · 接続待ち | 詰まった所の候補 |
  |---:|---:|---:|---:|---|---|
  | 100 | 91.9 | 45ms | 0 | 33.1 · 16% · 0 | - |
  | 200 | 183.5 | 40ms | 0 | 66.6 · 24% · 0 | - |
  | 300 | 275.1 | 68ms | 0 | 99.6 · 38% · 0 | - |
  | 400 | **366.6** | 80ms | 0.029% | 133.9 · 41% · 1 | ゲートウェイ → catalog 5xx 25 |
  | 600 | 549.8 | **630ms** ❌ | **2.330%** ❌ | 194.5 · 60% · 2 | **ゲートウェイの catalog バルクヘッド残り 0/25** · 5xx 3,047 |

  - **天井 = 段 400（366.6 リクエスト/秒 · catalog Pod あたり ≈ 134）**— 古い比重と同じ段。詰まった所は CPU（60%）ではなく**同時処理数**: ゲートウェイの catalog バルクヘッド（Pod ごと 25 · 待ち 0、Pod 3 = 75）を 600 リクエスト/秒があふれないには一件あたり平均 ≈ 125ms 以内である必要があるが、ロングテールの詳細は常に Redis の外（DB）で、Serial GC の停止（ゲートウェイ最大 298 · 253ms、catalog 282ms）が重なった瞬間に枠が一度に埋まる — X-15（docs/92 §5-3、browse）と同じ形。バルクヘッドを大きくしても拒否が待ちになるだけ（X-15）なので、次のてこは **GC の停止（X-2 · X-3）**とロングテール詳細のリクエストあたりの DB 往復。
  - **browse の天井の ≈ 53%**（§4-1-1 catalog 3: 段 150 · 686.9）— オリジンに残るリクエストのほうが高い。本番の browse 天井 174.6 × 0.53 ≈ **90 リクエスト/秒**が本番のオリジン形 catalog 天井の推定 — §2-9-1 のモデルで 5,000 のときオリジンに残る catalog ≈ 551（データセンター 3 か所）はその約 6 倍（キャッシュ外 ≈ 500 は user · cart · order の分として別に）。
  - 負荷機（MacBook · SSH トンネル）は足りなかったことはない — すべての段で dropped なし。
- **テスト**: `LoadK6ScriptTest` +2 — 比重の解釈（`origin` · 規模モード外 · 知らない種別 · 合計 0 の拒否 · 選び方の割合）· browse は比重があればリクエスト一つで終わる、ops/53 が k6 に渡す · meta · report の `·比重` · 名前/比重以外の拒否 · ES 確認の割合。変異の確認: 規模の検査 · origin の比重 · 以前の順序も回す · 渡さない · 検証を外す · report の区別を外す — すべて失敗。

### 4-1-3. 接続の上限 — 通知 SSE を開いたまま（2026-11-27）

- **なぜ**: リクエスト/秒の天井はリクエストが短く終わる前提だ。ログインした客はページにいる間、通知 SSE（`/user-service/api/sse`）を一つ握る — 客が増えると「開いた接続数」がリクエスト/秒より先にゲートウェイ（Netty · バックエンドの接続プール · メモリー）· user-service（Tomcat の接続 — 既定 8,192 · SseEmitter のメモリー）· cloudflared を押しうる。SSE のルート（`user-service-auth`）にはバルクヘッド · 時間上限がなく、止めるのは接続の資源だけだ。docs/89 · 91 にこの軸の計測がなかった。
- **シナリオ** — `ops/k6/connections.js`（計画 · 判定は `connections-plan.js`）:
  - setup: デモアカウント `USERS` + プローブ VU の分（最低 20）でログイン — SSE はログインセッション（sessionId）ごとに一つ（`NotificationService.userEmitters`）なので接続 N 本 = アカウント N 個、VU 番号 = アカウント（剰余で回すと二つの接続が一つのアカウントを分け合い、互いに追い出す）。
  - hold: VU 一つ = SSE 一つ、`RAMP`（2m）の間に 0 → `USERS` · `HOLD`（5m）の間握る。終わらないリクエストなので k6 の時間上限で終了時刻に切る。終了時刻の 5 秒前より早く終われば `sse_dropped`、4xx · 5xx なら `sse_rejected`。`RAMP + HOLD` ≤ 14 分 — アクセストークン 15 分の中で終わらないと、サーバーの再認証要求を接続上限と読み違える、接続の前に（年齢 + 残り時間）が超えればトークンを更新する。
  - probe: 増やした後 `HOLD` の間 `PROBE_RATE`（5）リクエスト/秒でホーム · 商品詳細（ログインなし）— 開いた接続が普通のリクエストを遅くするか。判定 `sse_rejected` · `sse_dropped` 0 · probe p99 ≤ `PROBE_P99_MS`（300）· 失敗 < 0.1%。
- **実行**（実習だけ — 本番は ops/53 が拒否する。アカウントは ops/48 で事前に — 接続数 + プローブの分）:
  ```bash
  USERS=500 RAMP=2m HOLD=5m PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh connections
  ```
  500 → 1,000 → 2,000 … と上げ、初めて破れる数が上限。サーバー側は同じ時間に `tomcat_connections_current_connections{service="user-service"}` · ゲートウェイ · user-service の Pod のメモリー · CPU · 再起動を見る。アカウントのログインは長い（アカウントごとに約 1 秒 — `LOGIN_IPS` が IP を分ける）: 2,000 なら setup が数十分、回の間にアカウント区間（`ID_OFFSET`）をずらさなくてよい（SSE は注文 · カートを残さない）。
  - k6 は終了時刻に SSE ごとに `request timeout` の警告を一行ずつ出す — 正常（切る方法がそれだ）。
- **最初の計測（2026-11-27 15:35 UTC、`connections-20261127T153455Z` · 実習クラスター、ノート PC から SSH トンネル· user-service · gateway 3）** — **SSE 500 本: 合格**。`sse_rejected` 0 · `sse_dropped` 0（増やす 2 分 · 握る 5 分の間、一本も切れない — 握った時間 平均 360 秒 · 最大 420 秒）· プローブ 1,501 件 p99 34.67ms · 失敗 0（接続を開く前後で差なし）。`http_req_failed` 19.6%（500/2,551）は終了時刻に k6 が切った SSE 500 本 — 正常。受信データ 40MB（SSE のハートビート）。サーバー側の数字（Tomcat の接続 · Pod のメモリー）はこの回では一緒に取っていない — 次の回（1,000 · 2,000）で同じ時間帯の `max_over_time(tomcat_connections_current_connections{service="user-service"}[10m])` · ゲートウェイ · user-service の `container_memory_working_set_bytes` を一緒に見る。
- **テスト**: `LoadK6ScriptTest` +2 — 計画（既定値 · 上限 · トークンの窓 · プローブ分のアカウント · 更新の判断 · 終わりの判定）· スクリプトの VU 番号 = アカウント、ops/53 がパスワード · `RAMP` · `HOLD` · プローブを渡し meta に残す · 形が違えば拒否 · 本番は拒否。ログイン setup の上限ガードは「ログインするアカウント数」に広げた（connections は `PLAN.sessions`）。変異の確認 8 通りはすべて失敗。

### 4-2. 本番の読み取り天井（2026-11-15 — 準備済み、実行は本番ノードで）

実習クラスターの数値はコアを分け合った値なので比率としてだけ使う。**今の本番が SLO 内で毎秒何リクエストを受けられるか**は本番ノードでしか出ない — だから読み取り（非会員の browse）だけを、クラスター内から、上限を付けて測る。

| 何を | なぜ |
|---|---|
| **browse だけ** | order · mixed · contention は注文 · 在庫 · クーポン · レビューを本番 DB に残す。大量ユーザー（`ops/48`）も要らない |
| **クラスター内からゲートウェイへ直接**（`https://gateway-server.ecommerce.svc.cluster.local:8000`） | Cloudflare を通るとエッジが `CF-Connecting-IP` を上書きし、一つの IP の流入制限（毎秒 20）だけを測ることになる。クラスター内ではゲートウェイがそのヘッダーを信じるので、**客の IP の模倣（`CLIENT_IPS`）でバケットが分かれる** — 本番の制限設定は変えない |
| **k6 を Job で**（`K6=ops/tools/k6-job.sh`） | ノードからはクラスターのアドレスが引けない。Job は `grafana/k6:0.54.0`（arm64 あり）· CPU 1 · 1Gi、シナリオは ConfigMap、TLS は `tls-keystore` の公開 CA（`ca.crt`）だけで検証。同じネームスペースなので NetworkPolicy（k8s/95）も通す |
| **上限** | 到着率 ≤ `PROD_MAX_RATE`（既定 200 反復/秒）、SLO が破れた最初の階段で止まる（ceiling） |
| **時間** | 02:45 〜 05:15 UTC（バックアップ 03:00 · Mongo 04:00 · 台帳の整理 04:40 〜）は拒否。客が一番少ない時間に |
| **警報** | 計測の間 Alertmanager のサイレンス（SLO · プローブ · 5xx · p99 · 遅延 · サーキットブレーカー）を自分で掛け、終わったら外す。掛けられなければ止まる（手で掛けたなら `SILENCED=1`） |
| **サーバー指標** | 本番の Prometheus（ノードの `localhost:9090`）には `environment` ラベルがない — セレクターは `job="spring-actuator"`（`PROM_MATCH` で変えられる） |

```bash
# 本番ノードで — リポジトリを計測するコミットに合わせてから（git switch --detach <SHA>）、kubectl のコンテキストは本番
PROD_READONLY=1 K6=ops/tools/k6-job.sh \
GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000 CLIENT_IPS=2000 \
PROM=http://localhost:9090 ALERTMANAGER=http://localhost:9093 \
CEILING_RATES=5,10,20,40,80,160 CEILING_HOLD=2m \
  ./ops/53-load-k6.sh ceiling browse
./ops/53-load-k6.sh report        # 結果: load-results/ceiling-browse-<時刻>/ceiling.md
```

- 本番クラスター（ConfigMap の `APP_PUBLIC_URL` が本番アドレス）では**このモードでしか**動かない — `PROD_READONLY=1` がないか、上の条件を一つでも破ると k6 を呼ぶ前に止まる。通常の回（`RATE=` 一つ）も同じ条件で、サイレンスを掛ける。
- データ規模モードでキャッシュの外まで見るには `PRODUCTS=<本番の商品数> PRODUCT_ID_OFFSET=<最初の id>`（本番はデモ生成器の 200 万 — id の範囲を先に確認）· `SPREAD=1`。なければホームに出た商品だけを読み、ほとんどキャッシュから出る — それも「本番の読み取り天井」の一面だ。
- 解釈: k6 Job はサーバーと同じノードの CPU 1 つを使う — 天井はその分保守的だ（ceiling.md のサービス別 CPU で見る）。トンネル · Cloudflare の時間は入らない（それは `site-probe` が見る）。
- テスト: `LoadK6ScriptTest` — 本番での拒否 8 種 · サイレンスを一度掛けて外す · 指標のセレクター · サイレンス失敗 · `k6-job.sh`（版固定 · 公開 CA だけ · 非 root · 終了コード · 後片付け · 秘密の拒否）。変異の確認 5 種。

### 4-3. GC — 測定の配線（2026-11-15）

- **なぜ**: 文書に GC の測定計画がなかった（docs/19 の「GC チューニング — 持続的な負荷が必要」の一行）。実習の飽和段階でゲートウェイの Pod 一つが GC 負担 12 〜 17% だったという観測（docs/83）は Grafana で手で見たもので、`ops/53` には GC の指標が一つもなかった。
- **Pod が使う GC**: マニフェストの CPU 上限は 1 コア · メモリー 768Mi（catalog 1Gi）。**JDK 17 はコアが 2 未満だと G1 ではなく SerialGC を選ぶ**（同じ条件で確認 — 1 コア · 768Mi → SerialGC · ヒープ 384MB、1Gi → SerialGC · 512MB、2 コア → G1）。`k8s-overlays/oci`（2 OCPU 用）は `-XX:+UseSerialGC` を明示している。SerialGC は一つのスレッドが全部止めて片付けるので、GC の停止がそのままテール遅延に足される。本番がどちらかはデプロイ後に `count by (service, gc) (jvm_gc_pause_seconds_count)` で見る — `gc` が `Copy` · `MarkSweepCompact` なら Serial、`G1 …` なら G1。
- **指標**（Micrometer がすでに出している — コード変更なし）: `jvm_gc_overhead`（直近 5 分のうち GC 停止の割合、0 〜 1）· `jvm_gc_pause_seconds_{count,sum,max}`（ラベル `gc` · `action` · `cause`）· `jvm_gc_memory_allocated_bytes_total`（割り当て）· `jvm_memory_usage_after_gc{area="heap",pool="long-lived"}`（GC 後の長寿命領域の使用率）。
- **`ops/53 ceiling`**: サービス別の表に **GC の種類 · GC 負担（最大）· GC 停止（最大 ms）· Pod あたり割り当て MB/s · GC 後のヒープ（最大）** の列、詰まり候補に **GC 負担 ≥ `CEILING_GC_OVERHEAD`（0.10）** · **GC 後のヒープ ≥ 90%**。GC 負担は直近 5 分の窓なので、階段（維持 3 分）が短いと前の階段の分が混ざる — 境目の階段は `CEILING_HOLD=5m` で測り直す。
- **警報**（`jvm-health` グループ）: `JvmGcOverheadHigh`（サービスの GC 負担 > 10% が 10 分）· `JvmHeapAfterGcHigh`（GC 後のヒープ > 90% が 15 分 — 使用中のヒープを見る `JvmHeapNearLimit` と違い、GC 直前のゴミを数えない）。
- **ダッシュボード**: `ecommerce-msa SLO` の「JVM · GC」行 — GC の種類の表 · GC 負担 · GC 後のヒープ · 停止の最大 · Pod あたりの割り当て速度。警報の表に二つの警報も。
- **GC ログ**（有効にしない — 必要なときにそのサービスだけ）: `JAVA_OPTS` に `-Xlog:gc*:file=/var/log/jvm/gc.log:time,uptime,level,tags:filecount=3,filesize=10m` — `/var/log/jvm` はすでに emptyDir（B-97）なのでコンテナが立ち直っても残る。取り出しは `kubectl -n ecommerce cp <Pod>:/var/log/jvm/gc.log ./gc.log`。
- **テスト**: `LoadK6ScriptTest` +2（GC の列 · 候補 — Copy · MarkSweepCompact を Serial に、割り当て ÷ Pod · しきい値の設定と検査）、promtool `observability/tests/jvm-rules.test.yml`（GC 負担 10 分前は静か · 過ぎれば鳴る · 一瞬跳ねた GC は静か · GC 後のヒープ 15 分 · 既存の `JvmHeapNearLimit` も）、`SloRulesTest` が `jvm-health` のすべての警報が promtool テストにあるかを見る。変異の確認: GC 候補 · 種類の対応 · しきい値の検査 · しきい値の無視 · GC 後ヒープ候補の削除 → `LoadK6ScriptTest` が失敗、警報のしきい値 0.2 · `for` 1 分 · GC 後ヒープ 0.99 → promtool が失敗、警報名の変更 → `SloRulesTest` が失敗。
- **次**（ロードマップ）: ① デプロイ後に本番の GC の種類 · ヒープ · 平常時の GC 負担をこの節に書く → ② 実習の天井（§4-1）で階段ごとに GC の列から「CPU か GC か」を分ける → ③ 天井の 80% の固定負荷で、ゲートウェイ · catalog の Serial（1 コア）· Parallel（1 コア）· G1（2 コア）· ヒープ 50/60/70% を比べる（p99 · Pod の CPU あたりのスループット · GC 負担 · 停止の最大、割り当ての多い所は `ops/58` の割り当てモード）— ゲートウェイの Pod 一つだけ跳ねた GC 負担（docs/83）もここで → ④ JDK 21 の Generational ZGC は jdk21-build ブランチを取り込むときに。
- **ツール**（2026-11-17）: ロードマップ ① は `ops/60-jvm-facts.sh`（Pod ごとに JVM が選んだ GC · ヒープ · スレッド）、③ の設定変更は `./ops/53-load-k6.sh jvm load <サービス…> gc=… heap=… cpu=… gclog=1` → `jvm default`（元の値を Deployment の注釈に置いて戻す — 手で `kubectl set env` しない）。シナリオ · 判定は [docs/92](92-jvm-measurement-scenarios.md) §4-2 X-2 〜 X-5。
- **本番の基準値 — ロードマップ ①（2026-11-17、ツール準備 · 値は本番ノードで実行した後）**: 一度取った `jvm_gc_overhead` は「直近 5 分」なので平常時ではない — 数日分の平均 · 最大を見る。`ops/61-gc-baseline.sh` は Prometheus を**読むだけ**のツール（Pod · クラスターに何もしない）なので、本番ノードでそのまま動かす:

  ```bash
  PROM=http://localhost:9090 ./ops/61-gc-baseline.sh
  ```

  窓は既定 7 日（`WINDOW=24h` など、保持 15 日なので 14d まで）、選択子は `MATCH`（既定 `job="spring-actuator"` — ops/53 の `PROM_MATCH` と同じ）。結果 `~/.ecommerce-msa/gc-baseline/<時刻>/gc-baseline.md`（表）· `raw/<列>.json`（応答そのまま）。列: GC の種類（Pod ごとに違えば「混在」）· 最大ヒープ · GC 負担の平均 / 最大 · GC 停止の最大 · Pod あたり GC 回数/分 · Pod あたり割り当て MB/s · リクエストあたり割り当て KB · GC 後ヒープの最大、「注目点」に GC 負担の最大 ≥ 10%（警報のしきい値）· GC 後ヒープ ≥ 90% · 停止 ≥ 500ms。GC の種類は `ALLOW_PROD=1 ./ops/60-jvm-facts.sh`（docs/92 F-4）の事実表と同じであること。テスト `GcBaselineScriptTest`（+4 — 表の計算 · 混在 · 窓と選択子 · 入力検査 · 失敗時の終了; 変異の確認: Pod での割り算 · Serial の対応 · 窓の上限 · 選択子の検査 · 全失敗の終了 · しきい値）。

  | 日付 · 窓 · 本番コミット | サービス | Pod | GC | 最大ヒープ | GC 負担 平均 / 最大 | 停止 最大 ms | Pod あたり割り当て MB/s | リクエストあたり割り当て KB | GC 後ヒープ 最大 | メモ |
  |---|---|---:|---|---:|---:|---:|---:|---:|---:|---|
  | — | （実行したら `gc-baseline.md` の行を移す） | | | | | | | | | |

---

- **本番の GC の種類 — 実測済み(2026-11-19、`64b7c7a38cb2` デプロイ後)**: `count by (service, gc) (jvm_gc_pause_seconds_count)`
  が全サービスで **`Copy`** です — つまり **SerialGC**(`Copy` + `MarkSweepCompact` が Serial の 2 つのコレクター名)。
  1 コア · 768Mi の Pod で JVM が Serial を選ぶという §4-3 の前提が本番で確認されました。ディスクは `/` 75%(25G 空き)—
  予算ウィンドウを 30 日に延ばす判断(§2-4)の根拠値です。次は `ops/61-gc-baseline.sh` で数日の平均 · 最大を取り、この表を
  埋めることです。

## 5. 適用 · 確認

- **イメージ**: バケット · コンシューマー指標は common なので、次のデプロイのすべてのバックエンドイメージに入ります（動作の変化なし — 指標が増えるだけ。バケットは `http.server.requests` の時系列ごとに二つ）。ゲートウェイのルートタイマー（§2-7）は gateway イメージ — ルート × 状態コード × メソッドごとに時系列六つ（バケット四つ · count · sum）。
- **ダッシュボード**（§2-8）: Grafana のファイルプロビジョニングはフォルダーを定期的に読み直すので（既定 10 秒）、このコミット以降に switch すれば現れる — 再起動は要らない。見えなければ `docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml restart grafana`。
- **観測スタック**（本番ノード、二ファイル）: `docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d blackbox-exporter prometheus` — プローブのコンテナが新しく立ち、Prometheus が新しいルール · ジョブを読みます。
- **確認**（Prometheus）:
  - `probe_success{job="site-probe"}` の二行が 1 — 0 なら `probe_http_status_code` で理由（403 なら Cloudflare のボット対策、§2-6）
  - デプロイ後 `count(http_server_requests_seconds_bucket{le="0.3"})` > 0
  - `slo:sli_error:ratio_rate1h` に SLO 四つ（客がいなければサービス側の遅延 SLI は空のことがある）
  - 15 分後に `slo:budget_used:ratio14d`（最初はデータが短く大きく揺れる — 14 日たまる前の半分の警報はリクエストの下限が止める）
  - `count by (service) (kafka_consumer_fetch_manager_records_lag_max)` に Kafka を使うサービス
  - デプロイ後 `count by (routeId) (spring_cloud_gateway_requests_seconds_bucket{le="2.0"})` にルート · `slo:sli_error:ratio_rate1h{slo="gateway"}`
  - GC（§4-3）: `count by (service, gc) (jvm_gc_pause_seconds_count)`（Serial か G1 か）· `max by (service) (jvm_memory_max_bytes{area="heap"})` · `max by (service) (jvm_gc_overhead)` を §4-3 に書く

---

## 6. 残り

1. **天井の測定** — 実習クラスターで `ceiling browse` · `ceiling order` — 2026-11-24 に最初の結果（§4-1-1）。残り: メモリ 2666 で基準の回を一つやり直す · order は catalog の CPU の次の段（cart → catalog の呼び出しを減らした後）。本番の読み取り天井は §4-2（準備済み — 本番ノードで実行）。その表が docs/89 段階 2 · 3 · 4 の大きさを決める。
2. **ノード外の監視** — ノードが丸ごと落ちると今の警報は何も鳴らない（§2-6）。Cloudflare Health Checks や外部の稼働監視サービスを一つ置くのはアカウント · 費用の判断なので、まだしていない。
3. **バジェットの窓を 30 日に** — 保持を 31 日に上げるか（ディスクを確認した後、§2-4）。
4. **目標値に上げる** — docs/89 段階 1 · 2 を終えたら `slo:objective:availability` をコメントの目標に。
5. ~~**ダッシュボード**~~ — 済み（2026-11-15、§2-8）。ゲートウェイの SLI も（§2-7）。
6. **前段キャッシュの規則を有効にする** — サーバー側の印は済み（§2-9）。デプロイ後に Cloudflare の規則を有効にし、`cf-cache-status: HIT` を見る（docs/85 §9-4）。
7. **GC** — 測定の配線は済み（§4-3）。本番の GC の種類の記録（`ops/61` 準備済み — 本番ノードで実行）→ 天井の表の GC 列 → GC の比較実験（§4-3「次」）。
