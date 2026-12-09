# 106. 本番の毎日の自動トラフィック試験 — 計画

> 🗓️ 2026-11-29 作成 — 実行ツール(`ops/53 PROD_READONLY` · `ops/tools/k6-job.sh`)はすでにあり
> (docs/91 §4-2、2026-11-15)、この文書はそれを**毎日同じ形で · 人なしで**回す計画 — 何を · いつ · どう止めるか · 結果をどこに。
> 🛠️ 2026-11-29 **段階 1 完了(実装 · 試験)** — `ops/70-daily-load.sh` · `ops/53 daily` · `ops/k6/daily.js` · アラートグループ `daily-load`(§8)。本番ではまだ動いていない — 段階 2 からユーザー。
> 関連: [91 SLO · 容量](91-slo-and-capacity.md) · 95 本番の読み取り天井 · [105 §11 効果の測定](105-autocomplete.md) ·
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
2. Alertmanager に firing のアラートがある(すでに具合の悪いシステムに負荷を載せない) — info · `Watchdog` · `SloErrorBudgetHalfSpent` は見ない(14 日予算の半分は数日 〜 2 週間鳴る「大きなデプロイを延ばす」信号で、2026-11-29 の本番初回がそれでスキップした — 使い切った `SloErrorBudgetExhausted` は止める)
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
| 1 ✅ | `ops/70` · `ops/53 daily` · 試験(§6)をコミット(2026-11-29、§8) | CI 緑 |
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

## 8. 実装(2026-11-29 — 段階 1)

| 部品 | 何 |
|---|---|
| `ops/k6/daily.js` | 二つのシナリオ — `warmup`(1 分、捨てる)· `measure`(9 分、`startTime: 1m`)。到着率固定(`constant-arrival-rate`、`RATE` 既定 20)。停止のしきい値二つは `{scenario:measure}` だけ · `abortOnFail` · `delayAbortEval: 60s`。種類ごとの p95 · p99 · 数を要約に残す「常に通る」しきい値(k6 はしきい値を掛けた部分指標だけを要約に書く) |
| `ops/k6/daily-plan.js` | 比率(§1 の表 — 合計 100)· アドレス組み立て — k6 モジュールのない純粋関数で、試験が node で動かす。すべてのアドレスに `probe=daily-load`、ヘッダー `X-Synthetic: daily-load`(daily.js) |
| `ops/k6/daily-terms.txt` | 名前検索語 200 — 自動補完辞書(ops/69 seed)の重み上位 · 3 文字以上 · 重複なし(辞書には同じ語が catalog · esci の二行ある — 最初の版で `ssd` が二回、試験が捕まえた)。接頭辞は `autocomplete-prefixes.txt` のまま |
| `ops/53 daily` | 本番は `PROD_READONLY=1` でだけ(browse · daily)· 長さ固定(`DURATION` · `WARMUP` を拒否)· サイレンスは**遅延アラートだけ**(`HighP99Latency` · `SloLatencyBudgetBurnFast/Slow`、30 分) — 天井測定のサイレンス(SLO · 5xx · プローブ · 回路)とは違う。どこでも `CLIENT_IPS ≥ 100`(一つの IP だと毎秒 20 が流入制限と同じ)· `--quiet`(タイマーの journal に進捗行ではなく要約) |
| `ops/70-daily-load.sh` | `run` · `timer` · `timer-off` · `status` · `ack`。§3 の点検五つ — ⑤ の窓は **02:00 〜 06:00 UTC**(バックアップ 02:45 〜 05:15 と自動補完ビルドの静かな窓をまとめて)、① は ops/28 のプロセス · 30 分以内の `prod/…` タグ · 準備のできていない Deployment、本番で Prometheus · Alertmanager に届かなければ ② · ③ はスキップ。結果は `ok` · `skipped` · `aborted`(k6 99)· `failed`(ツール · 要約なし) — 停止 · 失敗は終了コード 1(タイマーの状態に見える) |
| 結果 | `~/loadtest/daily/<UTC 日付>.json`(その日の最後の実行 — 同じ日のスキップは実行結果を上書きしない)· `runs.jsonl`(すべての実行、④ と `ack` が読む)· `runs/`(ops/53 の元の結果)、90 日 |
| 指標 | `daily_load.prom` — `daily_load_last_run_timestamp_seconds{result}`(結果ごとの最後の時刻、前のファイルから引き継ぐ)· `daily_load_last_outcome{result}` · `daily_load_p99_seconds{route}`(all + 種類六つ)· `daily_load_error_ratio` · `daily_load_requests_total` — 数値三つは**最後の成功実行の値**(スキップ · 停止は変えない)。ディレクトリが root のものならファイル一つだけを自分のものに(`timer` がコマンドを教える) |
| アラート | `observability/alert-rules.yml` の `daily-load` — `DailyLoadMissing`(成功が 26 時間なし)· `DailyLoadAborted`(最後が aborted · failed)· `DailyLoadRegression`(p99 > 7 日の中央値 × 1.3 が 25 時間 = 二回の実行 · 50ms 未満の経路は見ない)。promtool の試験 `observability/tests/daily-load-rules.test.yml` |
| タイマー | ユーザーユニット `daily-load.service` · `.timer`(`OnCalendar=*-*-* 20:00:00 UTC` · `Persistent=false` — 逃した日を別の時刻にまとめて回さない)· linger |

⚠️ 自動補完のないクラスター(本番は autocomplete-service のデプロイ前 — ゲートウェイにその経路がない): setup が接頭辞を一つ問い、200 でなければ `suggest` を抜いて残りの比率で回る(抜かなければリクエストの 10% が失敗して毎日止まる)。その日の結果の routes · 指標には `suggest` がない — 0 件の種類は残さない(p99 0 が基準線に混ざらないように)。実習でその確認アドレスだけを存在しないアドレスに変えた写しで、測定区間の失敗 0 · suggest 0 件を見た。

🐛 実装中に見つかったこと: `ops/tools/k6-job.sh` がシナリオの ConfigMap に `*.js` だけを載せ、接頭辞ファイルを `open()` する `autocomplete.js` はクラスター内 Job では動けなかった(実習の比較 · §15-5 はローカル k6 で見えなかった) → `*.txt` も載せる(LoadK6ScriptTest)。

実習での確認(2026-11-29 10:42 UTC、イメージ `83cabd46c970`、短く — ウォームアップ 10 秒 + 測定 30 秒): ローカル k6(shop.lab イングレス経由)· クラスター内 Job(本番と同じ経路)の両方が `ok` · 失敗 0。Job 側の測定 600 リクエストの p99 133ms(name_search が最も遅い)、種類別 p99 — home 15 · search 13 · filter_search 21 · product 17 · suggest 7ms。一週間の基準線(段階 0)はまだ。

試験: `DailyLoadScriptTest`(16 — 点検五つの九つの場合(HPA 実験の印を含む) · 無害な状態 · 停止二回と ack · ツール失敗 · 同じ日のスキップ · タイマー · 本番の読み取りモード)、`LoadK6ScriptTest` +2(daily は読み取りだけ · probe · 比率 · abortOnFail / 本番のサイレンスは遅延だけ · 長さ固定 · 模倣必須)· k6-job の `*.txt`、promtool `SloRulesPromtoolTest` +1(コンテナ)。変異: 点検四つ · ack · 時刻の引き継ぎ · 数値の上書き · PROD_READONLY · サイレンス · 模倣 · `*.txt` を一つずつ戻して失敗を確認。

## 9. 本番の初回実行(2026-11-30 20:00 UTC) — 中止 · 原因 · 修正

**結果**: `aborted` · エラー 63.33%(測定区間 30 件中 19)· p99 192ms。暖機を含め 1,227 件中 503 が 551 件(45%)、4xx 0。自動補完は本番にないので抜いて回った(正常)。

**原因 — 試験が本番の本当の弱点を見せた**(20:00:30 〜 20:01:30、Prometheus 15 秒 · catalog ログ · Jaeger):

1. DB を使う検索の一部が本番データ(商品 200 万)で 5 秒上限を超えた — catalog「検索照会の時間超過 — 503」(`57014`)が 3 〜 6 秒ごと、`/api/search` 最大 5.2 秒。トレース 6 件すべて `/api/search`(クエリ文字列がトレースにないため価格帯 · 名前検索は分けられなかった)。
2. **本番プール 3 = 検索の隔壁の席 3** — 本番 `local` オーバーレイが引き継ぐ `k8s-overlays/external` の `DB_POOL_SIZE: "3"` だが `SearchBulkhead` の席は「プール 5 のうち 3」の前提で 3。遅い検索 3 つがプールを丸ごと握り `catalog-data` 使用中 3 · **待ち 18 〜 21** → トップ 3.85 秒 · 商品詳細 3.89 秒(普段は数十 ms)。
3. それらのリクエストがゲートウェイの隔壁(ポッドごと 25 — ゲートウェイ · catalog ともポッド 1 つ)を 0 まで埋めた → その後のリクエストは種類に関係なく `BulkheadFullException` の 503。約 1 分間、実際のお客さまにも同じ 503 だったはず。

この隔壁が防ぐはずのこと(検索が home · 商品まで引きずり下ろす、docs/83 §2.8)は、プール 3 では一度も防がれていなかった — 実習はプール 5 なので見えなかった。

**試験ツールの欠陥**: `delayAbortEval: '60s'` は測定区間ではなく**試験開始**から数える — 暖機 1 分が終わった直後、測定の最初の 30 件(2 秒)で判定した(1 件の失敗で 3.3%)。今回は本当の障害なので結論は同じ。

**修正(2026-12-01)**:

| | 何 | 状態 |
|---|---|---|
| ① | `SearchBulkhead` の席 = min(設定, プール − 2) · 最低 1 — プールは `spring.datasource-data.hikari.maximum-pool-size`、残す 2 つはフィルターメニュー計算(ポッドごと 1 · 最大 600 秒)と home · 商品の分。本番プール 3 → 検索 1(フィルター検索 1)、起動ログ `검색 격벽: 동시 1 — …` | コード済み(`SearchBulkheadTest` +2、変異 2)· デプロイ待ち |
| 試験 | 判定の遅延 = 暖機 + 60 秒(`daily-plan.js` `abortDelay`) | コード済み(`LoadK6ScriptTest`、変異 1) |
| ② | 本番 catalog のプール 3 → 5(catalog だけ — external のパッチは全サービスにかかる、`max_connections` の余裕を確認してから) | コード済み(2026-12-02 — `k8s-overlays/local/catalog-db-pool.yaml`: catalog の Deployment にだけ env `DB_POOL_SIZE=5`、データソースが二つで Pod あたり接続 6 → 10 · `CatalogDbPoolOverlayTest` +3、変異二つ)· デプロイ待ち |
| ③ | 検索の時間上限 5 秒 → 2 〜 3 秒、価格帯の列 + `(category_id, 最低価格)` インデックス(docs/85 §8-1)、名前検索は ES | **記録のみ** — 判断待ち |

**A 回の最初の試み(2026-12-01 14:22 UTC、`59476f71a` デプロイ後 · `ack` 後)はスキップ** — 点検 ② がこの試験自身のアラート `DailyLoadAborted`(前回の中止の指標)を「鳴っているアラート」と見た。止まった翌日の自動実行も同じ理由で抜けていたはず。いまは ② が `DailyLoad*` を見ない — 中止の連続は ④(直前 2 回 · `ack`)が受け持つ(`DailyLoadScriptTest` +1、変異一つ)。スキップも指標の結果を `skipped` に変えるので、そのアラートは数分後に解ける — 直した版が本番の checkout になければ、その後もう一度 `run`。

**A 回の結果(2026-12-01 14:25 UTC、プール 3 · 検索の席 1 · 自動補完はまだ応答せず外れた)** — `aborted` · 測定区間のエラー 24.62%(294/1194)· 約 2 分で中止:

| 種類 | 基準(11-30) | A |
|---|---|---|
| home | 3.85 秒 · 503 | **エラー 0** · p99 558ms |
| 商品詳細 | 3.89 秒 · 503 | **エラー 0** · p99 559ms |
| カテゴリー一覧の検索 | 503 | 失敗 11%(72/659)· p99 407ms |
| 名前検索 | 503 | **失敗 83%**(319/388)· p95 2.39 秒 · 最大 5.15 秒 |
| 価格帯フィルター検索 | 503 | **失敗 90%**(256/284) |

① は狙いどおり home · 商品を守った(プールを検索が丸ごと握らない · ゲートウェイのバルクヘッドが空にならない)。代わりに DB を使う検索が Pod に 1 席で、名前検索(ES なしで 200 万 — 数百 ms 〜 5 秒)がその席を握る間、ほかの名前 · フィルター検索は 200ms(`catalog.search.bulkhead.wait`)待って 503 — 失敗の中央値 207ms がその待ち。一覧検索はほぼキャッシュ。開始直後にゲートウェイの `connection refused` 1 件(14:26:02、原因未確認)。次は B(②、catalog だけプール 5 → 席 3)— 名前検索が数秒の間は三席でも足りないかもしれず、根本は ③。

**本番 503 — サブカテゴリにないサイズ(2026-12-02)**: 客の画面で左メニューのサイズを押すとすぐ 503。原因が二つ重なった — ① メニューが**カテゴリ全体**のサイズ · 色を見せ、靴(サブ)で M を選べた。その 0 件の組み合わせは `ORDER BY product_id DESC LIMIT 21` + 商品ごとの `EXISTS` で最新の商品から最後まで走査し 5 秒の上限で 503(本番ログ 13 件 02:27 〜 02:32 UTC、実習 1,000 万で再現 — shoes + `^M` 5.2 秒 · `^250` 0.19 秒)② 本番のフィルター検索の席が 1(プール 3、A 回)なので、その 5 秒の間ほかの客のフィルター検索も 0.2 〜 0.5 秒で 503(`Retry-After: 2`)。修正: サブカテゴリのサイズ · 色の一覧をフィルターメニューのようにキャッシュ(`sizes_cache` · `colors_cache` の `sub:<id>`、FacetWarmer がカテゴリの後に満たす — 実習 1,000 万でサブ一つ約 10 秒)→ サブを選べばメニューはそのサブの値、検索は選んだ値がその一覧に一つもなければ(一覧が分かるときだけ — `KnownSubcategoryValues`)DB に聞かず 0 件(`SearchService.skuValuesOutsideSubcategory`、価格の下限 > 上限 · 別カテゴリのサブと同じやり方)。試験 SearchServiceUnitTest +2 · FacetWarmerTest +1 · 変異三つ。**ブランド · 詳細も同じ欠陥**(実習の全数点検 2026-12-02 — リクエスト 11,177 件のうち、メンズ衣料 + そのサブにないブランド二つだけ 5 秒 503、ほかはすべて 200 · p95 0.094 秒)→ メニュー四つともサブの値(`brands_cache` · `details_cache` の `sub:<id>`)、検索はブランド · 詳細の値がそのサブに一つもなければ 0 件 — 比較は検索と同じ大文字小文字なしの部分一致(詳細三つは OR)、試験 +1 · 変異二つ。再点検(リクエスト 3,709 — メモリー不足でサブ 7 個で停止)で**サブの中の珍しいブランド**(メニューにはあるが数個だけ)が 0.7% 503 · 2 〜 4 秒 — ILIKE '%値%' でインデックスなしに最新商品から数万行(8.2 秒)→ catalog V28 `(category_id, lower(brand) text_pattern_ops)` · ブランドの比較を大文字小文字なしの**前方一致**に(メニューの値は正確な名前 · 画面は `^値`)— 同じ組み合わせ 20ms · ほか三つ 136 · 401ms · ないブランド 0.3ms、試験 `SearchBrandIndexTest`(コンテナ)· 変異二つ(前方 → 部分は単体試験が捕まえる)。残り: サブの中でも珍しい組み合わせ(あるが数個だけ)は今も最後まで走査する — docs/85 §8。

**測定の順序**(ユーザーと決めた): 基準(プール 3 · 席 3 — この初回)→ A(① デプロイ · プール 3 · 席 1)→ B(② — プール 5 · 席 3)。① はプール 5 では min(3, 3) = 3 で何もしないので、B がそのまま「② だけ」かつ「① + ②」。回ごとに客の少ない時間に手で `./ops/70-daily-load.sh run`(タイマーは `timer-off` — 失敗している間は実際のお客さまも 503;直前 2 回中止なら先に `ack`)。比べるもの: 結果 json の種類別 p99 · エラー、その 10 分の `hikaricp_connections_pending{pool="catalog-data"}` · ゲートウェイ `resilience4j_bulkhead_available_concurrent_calls` の最小値 · catalog `catalog_search_bulkhead_rejected_total`。
