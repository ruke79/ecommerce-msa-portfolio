# 106. 本番の毎日の自動トラフィック試験 — 計画

**日本語** | [한국어](106-daily-prod-traffic-test.ko.md)

> 🗓️ 2026-11-29 作成 — **計画文書である。まだ動いていない。** 実行ツール(`ops/53 PROD_READONLY` · `ops/tools/k6-job.sh`)はすでにあり
> (docs/91 §4-2、2026-11-15)、この文書はそれを**毎日同じ形で · 人なしで**回す計画 — 何を · いつ · どう止めるか · 結果をどこに。
> 関連: [91 SLO · 容量](91-slo-and-capacity.md) · [95 本番の読み取り天井](95-prod-read-ceiling-hybrid.md) · [105 §11 効果の測定](105-autocomplete.md) ·
> [83 負荷測定](83-load-test.md) · [22 アラート · バックアップ](22-alerting-and-backup-automation.md) · [85 デプロイ手順書](85-release-deploy-runbook.md)

## 0. 要約

| | 決めたこと |
|---|---|
| なぜ | 本番は客が少なく SLO · 遅延の指標が溜まらない — **退行(遅くなること)をデプロイ翌朝に知りたい**。自動補完(docs/105 §11)のように客がいないと測れないものも、合成トラフィックで経路を常に通す |
| 何を | **読み取りだけ**(ホーム · 一覧 · フィルター · 名前検索 · 商品詳細 · 自動補完)、ログインなし、書き込み · 決済 · メールなし |
| どこから | **クラスタ内の k6 Job**(`ops/tools/k6-job.sh`)→ ゲートウェイの ClusterIP。Cloudflare を通らない(一つの IP の流入制限だけを測ることになる — docs/91 §4-2) |
| どれだけ | 到着率固定 **毎秒 20 · 10 分**(一日 12,000 リクエスト) — 天井(docs/95 A)ではなく**いつも同じ小さな負荷**での p95 · p99 · エラー |
| いつ | 毎日 **20:00 UTC**(日本 05:00 · 韓国 05:00 — 客が最も少ない)· バックアップの窓(02:45 〜 05:15 UTC)· 自動補完ビルドの窓の外 |
| 止める | k6 のしきい値(`abortOnFail`)— 5xx > 1% または p99 > 2 秒が 1 分続けばその場で停止。開始前: デプロイ中 · アラート発火中 · 実際の客が多い · 前の実行の停止が 2 回ならスキップ |
| 結果 | ノードの `~/loadtest/daily/<日付>.json` + Prometheus の textfile 指標 → アラート `DailyLoadRegression`(p99 が 7 日の中央値の 1.3 倍)· `DailyLoadMissing`(26 時間成功なし) |
| 誰が有効にするか | ユーザー(本番ノード) — §5 の段階どおり。止めるのはタイマー一つ |

## 1. 何を送るか — シナリオ

`ops/k6/` の既存シナリオ(browse · 検索)をそのまま使い、比率だけを決める。**ある日の数字が他の日と比べられなければならないので、比率 · 検索語の一覧 · 商品 id の標本は固定**(ファイルとしてコミット — 変えたらその日から新しい基準線)。

| リクエスト | 比率 | 経路 | なぜ |
|---|---|---|---|
| ホーム | 25% | `/catalog-service/api/content/home` | SLO `catalog-browse` |
| カテゴリー一覧 | 25% | `/catalog-service/api/search?category=…&page=1` | 最も多い客の経路 |
| フィルター(価格 · 色) | 10% | `…/api/search?category=…&lowPrice=…` | 2026-10-25 の 503 はここだった(docs/83 §2.8) |
| 名前検索 | 15% | `…/api/search?search=…` | SLO `catalog-search` · 短い検索語の上限(docs/91 §2-9-2) |
| 商品詳細 | 15% | `/catalog-service/api/product/…` | 商品キャッシュ · SKU のバッチ |
| 自動補完 | 10% | `/autocomplete-service/api/suggest?q=…` — 接頭辞 1 〜 4 文字 | docs/105 §11 — 客がいなくても経路を常に通す · SLO `autocomplete`(99% ≤ 100ms) |

- 検索語 · 接頭辞は **自動補完辞書(docs/105 §15)の上位 200 個の固定一覧**から — 人が実際に打つ形で、結果が 0 件ではない。
- すべてのリクエストにヘッダー `X-Synthetic: daily-load` とクエリ `probe=daily-load`。前段キャッシュの表示は `probe` があれば `no-store`(catalog `EdgeCacheHeaders` · autocomplete のコントローラ — すでにそうなっている) — オリジンを測るのが目的である。
- **検索ログ(docs/103 §3)を汚さない**: ログはブラウザのビーコンでだけ入り、k6 はビーコンを送らない — 合成の検索が自動補完の候補にならない(試験で縛る — §6)。

## 2. いつ · どれだけ

- **20:00 UTC** 一日一回 · 10 分。避ける窓: バックアップ(02:45 〜 05:15 UTC · docs/22)· 自動補完ビルドの静かな窓(02 〜 06 UTC · docs/105 §15)· デプロイ(人がする時間 — デプロイ中ならスキップ、§3)。
- **毎秒 20**: 本番の読み取り天井(docs/95 A、測定前の推定 ≈ 90 · docs/91 §2-5-1)の 1/4 以下 — 客が一緒に来ても余裕がある。天井の測定はこの試験ではない(docs/95 — 手で、結果は §4-1 の表)。
- 最初の 1 分はウォームアップとして捨てる(JIT · コネクションプール — docs/92 §4-1)。残りの 9 分の p95 · p99 · エラー率 · サービスごとの CPU · GC を残す。

## 3. 安全装置 — いつ始めないか · いつ止めるか

開始前(ラッパースクリプト — §4)のどれか一つでも当てはまれば **スキップしてその理由を結果に残す**(失敗ではない — アラート `DailyLoadMissing` はスキップが 26 時間続いたときだけ):

1. `ops/28` が動いている(flock)· 直近 30 分以内にデプロイタグ `prod/…` ができた
2. Alertmanager に firing のアラートがある(すでに具合の悪いシステムに負荷を載せない)
3. 実際の客が多い — 直近 10 分のゲートウェイのリクエスト数が毎秒 5 を超える(合成 20 + 客 5 が基準線と変わる)
4. 直近 2 回の実行が「停止」(下)で終わった — 人が見るまで再実行しない
5. バックアップ · ビルドの窓の中である(`ops/53 PROD_READONLY` がすでに 02:45 〜 05:15 を拒否する)

実行中(k6 のしきい値 · `abortOnFail: true` · `delayAbortEval: 60s`):

- `http_req_failed` > 1% · または `http_req_duration` の p99 > 2,000ms が 1 分続けば **その場で止める** — 結果は「停止」、原因の判定は人が(docs/03 §2.0 の順序)
- Alertmanager のサイレンスは `ops/53 PROD_READONLY` が開始時にかけ、終われば解除する(かけられなければ始めない) — 合成負荷で `HighP99Latency` が明け方に鳴らないように。**サイレンスは遅延アラートだけ** — `ServiceDown` · DLT · 決済のアラートはサイレンスの外(本物の事故を隠さないように)
- k6 Job は `activeDeadlineSeconds: 900` · リソース上限(500m · 512Mi) — 止まれなかった k6 が残らないように

## 4. 実行の形

```
本番ノード(systemd ユーザータイマー daily-load.timer、20:00 UTC)
  └ ops/70-daily-load.sh            ← 新しく作る: §3 の開始前点検 · 結果の整理 · textfile 指標
      └ PROD_READONLY=1 ops/53-load-k6.sh daily   ← 新しいプロファイル 'daily'(§1 の比率 · 毎秒 20 · 10 分 · しきい値)
          └ ops/tools/k6-job.sh      ← クラスタ内の k6 Job(すでにある — イメージの版を固定 · Job の後始末)
```

- **GitHub Actions の予約実行は使わない** — 本番ランナー(`oci-ampere`)は本番の資格情報を持ち、デプロイは手でだけ(B-75)。予約ワークフローがそのランナーで動けば「人が押したものだけが本番に届く」が崩れる。ノードのタイマーはそのノードでだけ動く。
- **CronJob(クラスタ内)も使わない** — k6 Job を作る側がクラスタ内だと Job 作成権限(ServiceAccount + RBAC)をもう一つ開ける必要があり、§3 の点検(ops/28 の flock · Alertmanager · ノードの Prometheus)はノードにある。
- 結果ファイル: `~/loadtest/daily/<UTC 日付>.json`(k6 の要約 + サービスごとの CPU · GC · スキップ · 停止の理由) — 90 日保管、ノード外の保管はバックアップの取得(docs/22 §2)に載せない(小さいのでノードに置く)。
- 指標(node-exporter の textfile、docs/63 §5 · B-106 — すでに本番にある): `daily_load_last_run_timestamp_seconds{result="ok|skipped|aborted"}` · `daily_load_p99_seconds{route}` · `daily_load_error_ratio` · `daily_load_requests_total`。
- アラート(`observability/alert-rules.yml` のグループ `daily-load` — promtool の試験と一緒に): `DailyLoadMissing`(ok が 26 時間なし、warning)· `DailyLoadRegression`(p99 > 7 日の中央値 × 1.3 が二日 — warning、デプロイ翌朝に見る)· `DailyLoadAborted`(停止、warning)。

## 5. 段階

| 段階 | すること | 終わった条件 |
|---|---|---|
| 0 | 実習で同じプロファイル — `ops/53 daily`(実習は PROD_READONLY なし)を一週間(docs/92 §4-1) | 日ごとの p99 の揺れ幅(基準線のノイズ) — 1.3 倍のしきい値がノイズより大きいか |
| 1 | `ops/70` · `ops/53 daily` · 試験(§6)をコミット | CI 緑 |
| 2 | 本番で手で一回(ユーザー、客が少ない時間) — `./ops/70-daily-load.sh run` | 結果ファイル · 指標 · サイレンスのかけ外し |
| 3 | タイマーを有効に — `./ops/70-daily-load.sh timer`(ユーザー) | 三日連続 ok |
| 4 | アラートを載せる(観測スタック `--force-recreate prometheus`、docs/85 §9-3) | `DailyLoadMissing` をわざと一回(タイマーを一日止める) |
| 5 | 二週間後に基準線を確定 — docs/91 §4 の表に「毎日の試験」の行 | 表 |

## 6. 試験(ガード)

- `DailyLoadScriptTest`(偽の kubectl · curl): §3 の五つの条件ごとにスキップして理由を残す · 遅延アラートだけをサイレンス · 結果ファイルと textfile 指標の形 · 秘密の値を出力しない。
- `LoadK6ScriptTest` に `daily` プロファイル: 書き込みメソッド(POST · PUT · PATCH · DELETE)なし · すべてのリクエストに `probe=` · 検索ビーコンの経路(`/api/search-log`)なし · 比率の合計 100 · しきい値が `abortOnFail`。
- promtool の試験 `daily-load-rules.test.yml`: 三つのアラートの発火 · 非発火。

## 7. 決めること

1. **SLO に合成トラフィックを入れるか** — 今の計画は入れる(ゲートウェイの指標が客と区別できない)。外すならゲートウェイのルート指標に `X-Synthetic` のタグ(コード変更) — 段階 5 で決める
2. 時刻(20:00 UTC)と長さ(10 分) — 日本の客が増えれば前倒しする
3. 外の経路(Cloudflare を含む)も毎日見るか — 今は外のプローブ(`site-probe`、1 分ごと)が担う。前段の命中率は週ごとに手で(docs/91 §2-9)
4. 自動補完の比率(10%) — エンジン比較(docs/105 §14-5 段階 5)の間は `engine=` を半分ずつ付けて二つのエンジンの p99 を毎日一緒に残すか
