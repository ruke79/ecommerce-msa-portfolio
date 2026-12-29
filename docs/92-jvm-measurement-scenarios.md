# 92. JVM 測定シナリオ — 性能書二冊をこのシステムに

> 📝 **状態（2026-11-17）— 準備、測定前。** 性能書二冊の章別測定シナリオを、このシステム（バックエンド 13 個 · k3s · JDK 17 JRE イメージ）のサービス · ツール · コマンド · 判定に移した。負荷なしですぐ見る事実表 `ops/60-jvm-facts.sh`（§2）を足し、残りは既存の `ops/53` · `ops/58` · Prometheus で測る（§3 · §4）。**結果はまだ一つもない** — §5 の表は空である。
>
> ⚠️ **正直な告知**: この文書を書くにあたって測定はしていない。元になった二冊の「測定シナリオ」文書（別リポジトリ — 名前と番号だけで指す）も測定結果ではなく**計画**である。§2 の「予想」はマニフェストの上限と JDK の規則で計算した値で、1 コア · 768Mi → Serial · 384MB と 1Gi → 512MB だけが docs/91 §4-3 で同じ条件で確認されている。コードについての断定は grep で確かめたものだけを書き、見つけられなかったものは「確認できず」と書いた。判定は絶対値ではなく**方向 · 比率**で行う（docs/19 §0 · docs/83 §1 — 実習クラスターの数値はコアを分け合った値である）。

## 0. 要約

**なぜ**: docs/91 §4-3 が GC 測定の配線（天井表の GC 列 · 警報 · ダッシュボード）とロードマップ ①〜④ を立てた。そのロードマップは「GC を替えてみる」一本だが、二冊のシナリオにはその手前（JVM が何を選んだか）と横（JIT · スレッド · コネクション · ヒープ外メモリー · Kafka のリバランス）がまだある。この文書はそのシナリオを一つずつこのシステムに当て、**何をどのコマンドで測り、何で判定するか**を決める。docs/91 と重なる配線 · 指標の説明は繰り返さず、指すだけにする。

| 層 | 何を | ツール | この文書の行 | 状態 |
|---|---|---|---|---|
| ① 負荷なしですぐ | JVM がコンテナー上限を見て選んだもの — GC · ヒープ · スレッド · ForkJoin 並列度 · コードキャッシュ | `ops/60-jvm-facts.sh`（新）· Prometheus 一回 | F-1 〜 F-6（§2） | 6 — すべてすぐ可能 |
| ② 負荷中 | 天井の階段の遅延 · CPU か GC か · CPU の使い道 · 割り当て · 待ち · メモリー · リバランス | `ops/53 ceiling`（GC 列）· `ops/58` · `vmstat` · PromQL | L-1 〜 L-12（§3） | 12 — すべてすぐ可能（二つはツールの動作確認が要る） |
| ③ 比較実験 | 変数を一つだけ替えて同じ負荷で — GC · ヒープ · CPU 上限 · 暖機 · レプリカ · プール · 起動 | `ops/53`（`replicas` · `pool` · `jvm` · `STAGES`）· 新ツール | X-1 〜 X-16（§4） | 16 — すぐ可能 10 · 新ツールが必要 6 |
| 該当なし | このシステムに対象がない、またはすでに反映済み | — | N-1 〜 N-12（§4-4） | 書籍シナリオ 29 個 |

- 書籍の表記: **JP** = Scott Oaks *Java Performance* 第 2 版の測定シナリオ（S2-1 … S11-3、30 個）、**OC** = Evans · Gough *Optimizing Cloud Native Java* 第 2 版の測定シナリオ（1-1 … 15-3 · A-1 … B-3、48 個）。78 個すべてが下のどれか一行（または該当なし）に入っている — 索引は §4-5。
- 順序: ① → ② → ③。① が想定と違えば（例: 思っていたのと違う GC）② · ③ の解釈がすべて変わる。

---

## 1. 実習クラスターの準備

測定は本番ではなく実習クラスター（k3s — サーバー一台 · エージェント二台以上）で行う。始める前にノードがすべて Ready で、データ Pod · アプリ Pod が Running か、一時停止から起こした VM なら時計が合っているか（`timedatectl`）を見る。終わったら測定用の設定を必ず戻す: `./ops/53-load-k6.sh limits default` · `pool default` · `replicas default` · `jvm default`。

---

## 2. ① 負荷なし — 事実表（`ops/60-jvm-facts.sh`）

```bash
./ops/60-jvm-facts.sh                                  # バックエンド 13 個 — 結果 ~/.ecommerce-msa/jvm-facts/<UTC 時刻>/jvm-facts.md · raw/<サービス>.txt
./ops/60-jvm-facts.sh catalog-service gateway-server   # 選んだサービスだけ
ALLOW_PROD=1 ./ops/60-jvm-facts.sh catalog-service     # 本番 — 空いている時間にサービス一つずつ（下記）
```

**何をするか**: サービスごとに最も長く動いている Running Pod 一つの中で、そのコンテナーの上限 · イメージ · 環境変数のまま**二つ目の JVM** を `-XX:+PrintFlagsFinal -XshowSettings:system -version` で起動する。JRE イメージなので `jcmd` がなく、動いている JVM にはアタッチできないからである — 入力が同じならエルゴノミクスも同じ。エントリーポイント（`ops/Dockerfile.runtime`）と同じ `-XX:MaxRAMPercentage=${JVM_MAX_RAM_PERCENTAGE}` と `JAVA_OPTS` を渡すが、ファイルに書く · アタッチするオプション（`-Xlog` · JFR · エージェント · ダンプのパス）は外す（動いている JVM の gc.log を上書きしないように）。

**表の列 · 読み方**

| 列 | 意味 | 見るところ |
|---|---|---|
| 上限 CPU / メモリー | マニフェストの `limits` | 下の予想と同じか |
| 見えた CPU · 見えたメモリー · cgroup | `-XshowSettings:system` の Effective CPU Count · Memory Limit · Provider | 上限がそのまま JVM に見えているか（cgroup v2） |
| GC | `Use*GC` のうち true のもの | **見えた CPU < 2 なら Serial** — 停止中は一つのスレッドが全部片付ける |
| 最大ヒープ · 初期ヒープ | MaxHeapSize · InitialHeapSize | メモリー上限 × `MaxRAMPercentage` |
| GC スレッド 並列/並行 · JIT スレッド · コードキャッシュ | ParallelGCThreads/ConcGCThreads · CICompilerCount · ReservedCodeCacheSize | 1 コアではコンパイルスレッドがアプリと同じコアを分け合う（L-8） |
| 圧縮 oop | UseCompressedOops | ヒープが小さいので常に true（N-3） |
| ForkJoin 並列度 | 見えた CPU − 1（最小 1）— JDK の規則で計算 | 1 なら `parallelStream` · `CompletableFuture` の既定実行器は並列ではない（F-3） |
| JDK | 版 | `ops/Dockerfile.runtime` の固定版（B-98）と同じか |

**予想**（マニフェストから計算 — 測定前）:

| サービス | 上限 | GC | 最大ヒープ | 初期ヒープ | JIT スレッド | ForkJoin |
|---|---|---|---|---|---|---|
| catalog-service | 1000m / 1024Mi | Serial | 512M | ~16M（1/64） | 2 | 1 |
| 残り 12 個（gateway · user · cart · order · pay · coupon · chat · notification · delivery · saga-projection · eureka · config） | 1000m / 768Mi | Serial | 384M | ~12M（1/64） | 2 | 1 |

- 384M · 512M · Serial は docs/91 §4-3 が同じ条件で確認した値である。初期ヒープは `InitialRAMPercentage` の既定（1.5625%）で計算した値、JIT スレッド 2 は階層型コンパイルの下限と見た値なので表で確かめる。Serial なら GC スレッドの列は意味を持たない。
- 本番は `ops/28 local`（→ `external` → `prod` → ベース）なので同じ上限である（`external` は CPU の**要求**だけを 100m に下げる）。`k8s-overlays/oci`（2 OCPU 用 — 800m · 512Mi · `-XX:MaxRAMPercentage=60 -XX:+UseSerialGC`）を使えば最大ヒープは ~307M になる。
- 上限のない Pod なら JVM はノード（VM）の vCPU を見る — すると G1 になる。表の「見えた CPU」が 1 でなければ、まずその Pod の上限を見る。

**本番で動かすとき**: 二つ目の JVM は `-version` だけで終わるが（ヒープは予約だけ、実際に使うメモリーは数十 MB）、768Mi 上限の Pod の中で一瞬いっしょに動く。`ALLOW_PROD=1` のときだけ、空いている時間にサービス一つずつ。出力に秘密はない（`JAVA_TOOL_OPTIONS` はストアのパスだけ — B-83）。

**テスト**: `JvmFactsScriptTest`（5 — 1 コアなら Serial で `-Xlog` のファイルオプションを外す · 4 コアなら G1 · ForkJoin 3 · 本番は明示の許可 · Pod なし · 失敗しても他のサービスは続ける · サービス名の検査）。テスト環境の実際の JVM でプローブを動かす。

### 2-1. ① の行

| 行 | 書籍シナリオ | 何を · どうやって | 判定 | 状態 |
|---|---|---|---|---|
| F-1 | JP S5-1 · S3-1、OC 4-1 · 8-1 · 9-2 | 上限 → GC · ヒープ · 見えた CPU/メモリー — `ops/60` | 上の予想と同じなら終わり。違えばそのサービスの上限 · `JAVA_OPTS` · `JVM_MAX_RAM_PERCENTAGE` を見る | すぐ可能 |
| F-2 | JP S3-1（コンパイラースレッドの表）、OC 6-3（大きさ） | JIT スレッド · コードキャッシュの大きさ — `ops/60` の列 | 記録だけ（L-8 の基準） | すぐ可能 |
| F-3 | JP S9-2、OC 13-2 | ForkJoin 並列度 — `ops/60`。コード: `parallelStream` · `.parallel()` · `CompletableFuture.supplyAsync/runAsync` · `commonPool` の使用 0 件（grep、テスト外）。非同期はすべて自前の実行器（`SearchFilterFacets` · `AsyncMailConfig` · `StompFanoutConfig` など） | 並列度 1 · 使用箇所 0 なら「共通プールはこのシステムのボトルネックではない」。ライブラリー内の使用は確認できず | すぐ可能 |
| F-4 | OC B-2 | 実習 ↔ 本番が同じ決定をするか — 二つのクラスターで `ops/60`（本番は `ALLOW_PROD=1`） | GC · ヒープ · 見えた CPU が同じなら実習の**比率**を本番に持ち込める。アーキテクチャー（実習 amd64 · 本番 arm64）は違う — JIT のコードが違うので絶対値は持ち込まない | すぐ可能 |
| F-5 | OC 3-1 · B-1 | 有効にしているスイッチの点検 — `raw/<サービス>.txt` で出所が `{command line}` の行 | 理由を言えないスイッチがないこと（今明示しているのは `MaxRAMPercentage` · `ErrorFile` · `-CreateCoredumpOnCrash`、oci は `UseSerialGC`） | すぐ可能 |
| F-6 | JP S5-1（指標で突き合わせる）— docs/91 §4-3 ロードマップ ① | 今の GC の種類 · ヒープ · 平常時の GC 負担 — `count by (service, gc) (jvm_gc_pause_seconds_count)` · `max by (service) (jvm_memory_max_bytes{area="heap"})` · `max by (service) (jvm_gc_overhead)` | `gc` が `Copy` · `MarkSweepCompact` なら Serial — F-1 と同じであること。本番の値は docs/91 §4-3 に書く — 数日分の平均 · 最大は `PROM=http://localhost:9090 ./ops/61-gc-baseline.sh`（読むだけ、既定 7 日） | すぐ可能 |

---

## 3. ② 負荷中 — `ops/53 ceiling` · `ops/58` · 指標

共通の準備（docs/83 §3 · docs/91 §4）: `./ops/53-load-k6.sh smoke` → `limits load` → 測定 → `limits default`。サーバー側の列は `PROM` があって初めて出る（§1）。階段 · 判定 · GC 列は docs/91 §4 · §4-3 のとおり。

```bash
./ops/53-load-k6.sh limits load
PROM=$PROM ./ops/53-load-k6.sh ceiling browse                    # 結果 load-results/ceiling-browse-<時刻>/ceiling.md
PROM=$PROM CEILING_RATES=5,10,20,40 ./ops/53-load-k6.sh ceiling order
PROM=$PROM WHEN=rps:gateway-server:900 ./ops/58-cpu-profile.sh    # 別の窓 — その負荷に届いたら catalog · ゲートウェイのサンプル
./ops/53-load-k6.sh limits default
```

| 行 | 書籍シナリオ | 何を · どうやって（このシステム） | 判定 | 状態 |
|---|---|---|---|---|
| L-1 | OC 1-1、JP S2-3 | **肘 · 平均と裾** — `ceiling browse` の階段表（リクエスト/秒 · p99 · 5xx）とサービス別の GC 停止の最大 | p99 が折れる階段 = 天井（docs/91 §4）。折れた階段の p99 とその階段の GC 停止の最大が同じ桁なら、裾は GC の分（Serial の停止はそのまま遅延に足される） | すぐ可能 |
| L-2 | OC 7-3 · 10-3（窓に注意）— docs/91 ロードマップ ② | **CPU か GC かホストか** — ceiling.md の CPU · GC 負担 · GC 後ヒープの列 + 同じ階段でノード内の `vmstat 5` | CPU ≥ 0.8 かつ GC 負担 < 0.05 → リクエストあたりの仕事（L-3）。GC 負担 ≥ `CEILING_GC_OVERHEAD`（0.10）→ GC（X-2 · X-4）。GC 後ヒープ ≥ 90% → ヒープ不足（X-4）。`vmstat` の `st`（steal）が大きければホストのコアが足りない — その階段の結果はサーバーの天井ではない。`sy` が高ければ GC ではない（GC はユーザー空間）。GC 負担は 5 分窓なので、境目の階段は `CEILING_HOLD=5m` | すぐ可能 |
| L-3 | JP S3-3、OC 12-1 | **CPU をどこで使うか** — `ops/58`（async-profiler `itimer` — セーフポイントの偏りが少ない側）。まとまり · flat · inclusive | docs/83 の最後のプロファイル（catalog: JSON 17.6% · Tomcat 17.5% · Spring 16.2% · TLS 13.1%）と同じ段階で比べる — まとまりの順位が変われば、それが結果。ツール同士の比較（JP S3-3）はしない: 同じツールで前後だけを見る | すぐ可能 |
| L-4 | OC 1-2、JP S10-3（割り当て側） | **割り当てはどこで** — ceiling の Pod あたり割り当て MB/s 列 + `PROM=$PROM EVENT=alloc ./ops/58-cpu-profile.sh catalog-service gateway-server` | 割り当て MB/s が高いサービスの alloc サンプル上位が JSON · キャッシュ値の展開なら、docs/83 の CPU プロファイルと同じ場所。⚠️ `EVENT` は async-profiler のイベント名をそのまま渡す（検査は英小文字だけ）— `alloc` で動かしたことはなく、まとまりの表は CPU 基準で作ったものなので、**まず一度動かして表が出るか確認する** | すぐ可能（確認が要る） |
| L-5 | JP S3-2 | **ロック · モニター待ち** — JFR の代わりに `WHEN=now EVENT=lock ./ops/58-cpu-profile.sh <サービス>`（`jcmd` がなく、実行中に JFR を開始できない） | 上位の待ちが Hikari プール · ログの appender · 自前コードの `synchronized`（テスト外 15 行、grep）のどれか。⚠️ L-4 と同じく `lock` イベントで動かしたことはない | すぐ可能（確認が要る） |
| L-6 | JP S10-1 | **ワーカー数 = 同時にブロックしたリクエスト数** — `tomcat_threads_busy_threads` ÷ `tomcat_threads_config_max_threads`（既定 200、oci 50）· `hikaricp_connections_pending` · `http_server_requests_active_seconds_gcount`（docs/83 §4） | プール（Pod あたり 5、catalog はデータソース二つ）が先に埋まりスレッドが余っていれば、詰まりは DB コネクション（→ X-8）。両方埋まればスレッドの飽和。ゲートウェイ（WebFlux）には Tomcat の指標がない | すぐ可能 |
| L-7 | JP S10-2 | **サービス間 HTTP 接続の再利用** — Feign（JDK `HttpURLConnection`）の待機接続 64（`HttpKeepAlive`）· 応答を最後まで読む（`FeignResponseBody`）。`ceiling order` 中の `WHEN=now ./ops/58-cpu-profile.sh cart-service order-service` の TLS のまとまり | docs/83 2026-10-18: 直す前は cart の CPU の 23% が新しい TLS ハンドシェイク、直した後は 50 回の呼び出しで接続 1。TLS のまとまりがまた大きくなれば接続が捨てられている | すぐ可能 |
| L-8 | OC 6-3、JP S4-1（一部） | **JIT · コードキャッシュ** — `jvm_memory_used_bytes{area="nonheap", id=~"CodeHeap.*"}` · docs/84 §4 の C2 CPU 比率のループ（`kill -3` ダンプの `C2 CompilerThread0` の cpu/elapsed） | コードキャッシュの使用が F-2 の大きさに届かないこと。C2 の比率は正常で 0.2 〜 0.5%— 数十 % ならコンパイルの停滞（2026-10-20 user-service の 10 時間、docs/83 §2.8）。1 コアの Pod ではコンパイルがリクエストと同じコアを使う | すぐ可能 |
| L-9 | JP S8-1 · S8-2、OC 8-2（観察） | **ヒープ外メモリー · 上限までの余裕** — `kubectl -n ecommerce top pods` のメモリー vs `sum by (pod) (jvm_memory_committed_bytes)` · `jvm_buffer_memory_used_bytes{id="direct"}` | （コンテナーのメモリー − JVM の committed）がスレッドスタック · メタスペース以外のネイティブの分。768Mi 上限で残りが減っていくサービスが X-4 の対象。NMT は `jcmd` がなく使えない。ゲートウェイ（Netty）のダイレクトメモリーが JDK のバッファー指標に全部載るかは確認できず | すぐ可能 |
| L-10 | JP S7-1 | **リークの傾向** — 長時間実行（`mixed` 8 時間、docs/83）での `jvm_memory_usage_after_gc{area="heap",pool="long-lived"}` の傾き · 警報 `JvmHeapAfterGcHigh` | GC 後ヒープが時間とともに上がり続けるならリークの疑い。ヒストグラム二枚の差（JP S7-1 の方法）は `jmap` · `jcmd` がなくできない — 疑わしければ X-4 のように新ツール | すぐ可能 |
| L-11 | OC 14-1 | **リバランス = 分散 STW** — `order` の固定負荷（`STAGES`）中にコンシューマーのサービス一つを `kubectl -n ecommerce rollout restart deploy/notification-service`、`max by (service, topic) (kafka_consumer_fetch_manager_records_lag_max)` | 今の割り当て戦略は `RebalanceSettings` の第 1 段階（`kafka.rebalance.protocol` の既定 `eager` — yml に設定なし、`[cooperative-sticky, range]` を知っているがグループは eager）: 再起動の間そのグループの全パーティションの遅延がそろって上がれば eager のとおり。第 2 段階（cooperative）との比較は設定を変える必要があり新ツール（§6） | すぐ可能 |
| L-12 | OC 4-2 | **割り当てのバースト · 早期昇格** — `spike`（平常 → 20 秒で最高）の間の `rate(jvm_gc_memory_promoted_bytes_total[1m])` · `jvm_gc_pause_seconds_count{action="end of major GC"}` | 急増の直後に昇格バイトとフル GC の数がいっしょに跳ねれば早期昇格 — 若い世代は 384M ヒープの一部なので Serial ではそのまま停止。⚠️ 昇格の指標は Micrometer の `JvmGcMetrics` が出すと理解しているが、このリポジトリのルール · ダッシュボードは読んでいない — 出ているかをまず確認 | すぐ可能（確認が要る） |

---

## 4. ③ 比較実験 — 変数は一つだけ

### 4-1. 共通の規則

- **負荷**: 天井（§5 の L-1）の 80% で固定 — `RATE=<r> STAGES="1m:<r>,10m:<r>,30s:0" ./ops/53-load-k6.sh browse`（RATE は最も高い段階と同じに — docs/83 §3）。暖機は `smoke` と 1 分の段階。
- **繰り返し**: 基準 · 対象を**交互に** 5 回以上（JP S2-1 · OC 2-1）。片方をまとめて測ると、ホストの状態が変わったとき片方だけが損をする。
- **判定**: 前もって決める — p99 · Pod の CPU あたりのスループット（リクエスト/秒 ÷ 使ったコア）· GC 負担 · GC 停止の最大。Welch の t 検定で p < 0.1 かつ差が 10% 以上のとき「違う」。そうでなければ「結論なし」（同じ、ではない）。計算は標準ライブラリーの python 数行（JP S2-1 のもの）で足りるがリポジトリにない → 新ツール（§6）。
- **測定用の例外**: 設定を変えるのは `ops/53` のモード（`limits` · `bulkhead` · `pool` · `replicas` · `jvm`）だけ — 実習クラスターの判定 · 戻し · デプロイ前の点検（`ops/28 check_load_overrides`）が付いている。**`JAVA_OPTS` · `JVM_MAX_RAM_PERCENTAGE` · CPU 上限を手で `kubectl set env` しない** — `ops/53 jvm`（2026-11-17）でだけ変える: 元の値（JAVA_OPTS · ヒープ比率 · CPU 上限）を Deployment の注釈 `ecommerce.io/jvm-measure` に書いて一回のロールアウトで変え、`jvm default` がその値で戻す。もう一度 `load` すると元の値の上に新しく（重ねない）。残っていれば `ops/28` がデプロイ前に知らせる（設定は `ops/28` だけで、測定用の例外は `ops/53` のモードだけで）。変えた後に JVM が本当にそう選んだかは `ops/60-jvm-facts.sh <サービス>`。

### 4-2. すぐ可能なもの

| 行 | 書籍シナリオ | 対象 | 替える変数 | コマンド | 判定（方向 · 比率） |
|---|---|---|---|---|---|
| X-6 | OC 9-1 · 6-1、JP S4-1 | catalog · gateway | Pod が暖まっているか（新しい Pod vs 古い Pod） | 固定負荷中に `kubectl -n ecommerce rollout restart deploy/catalog-service` → Pod 別の `histogram_quantile(0.99, sum by (pod, le) (rate(http_server_requests_seconds_bucket{service="catalog-service"}[1m])))` · ゲートウェイの 5xx | 新しい Pod の p99 ÷ 暖まった Pod の p99 を 1 · 3 · 5 分で。1.2 を下回るまでの時間が「暖機時間」。readiness は health しか見ない（ゲートウェイの `RateLimiterWarmup` 以外に暖機なし）— その間の 5xx が大きければ readiness 前の暖機を判断する根拠 |
| X-7 | JP S9-1（アムダール） | catalog · gateway | レプリカ N | `./ops/53-load-k6.sh replicas load <N> catalog-service gateway-server` → `ceiling browse` → `replicas default` | 倍数 k = N/N₀ のときの天井の比 S。直列の割合 F ≈ (k/S − 1)/(k − 1)。docs/83では catalog 3 → 4 で +13% — ホストのコアを分け合っただけだった。エージェントが二つの今は L-2 の `st` も書く |
| X-8 | JP S10-1 の延長 | catalog | DB プール 5 → 10 | `./ops/53-load-k6.sh pool load 10` → `ceiling browse` → `pool default`（DB 接続の予算はスクリプトが先に数える） | `hikaricp_connections_pending` が 0 になり天井が上がればプールがボトルネック。CPU が先に埋まれば（2026-10-18 のように）プールではない |
| X-10 | OC B-3 | catalog | データの形 · 流入の形 | `SKEW=0.5` · `LONG_NAMES=1` で `ops/44` を入れ直す（docs/83 §2.5）/ `spike` | 同じ商品数の既定の形の回と比べる。先に折れる場所（件数カウント · フィルターメニュー · 深いページ · 応答の大きさ）が変わるか |
| X-2 | JP S5-2、OC 5-1 — docs/91 ロードマップ ③ | gateway · catalog | 1 コアでの GC: Serial（今）· Parallel · G1 | `./ops/53-load-k6.sh jvm load gateway-server catalog-service gc=parallel`（次の回は `gc=g1`、基準は `gc=serial`）→ §4-1 の固定負荷 → 終わったら `jvm default` | 書籍: 1 コア · CPU を使い切る仕事は Serial が最速で、G1 はバックグラウンドスレッドが計算を奪う。応答型（CPU 50%）では G1 の p99 が低かった。ここでは 80% 負荷なのでスループットは Serial ≥ 他、p99 は未定 — それを測る。ヒープは固定（同じ `MaxRAMPercentage`） |
| X-3 | JP S6-3 · S6-2、OC 5-2 | gateway · catalog | CPU 上限 1 → 2 コア（⚠️ 768Mi · 1Gi の上限では 2 コアでも Serial — G1 は 2 コア**かつ**メモリー 1792MB 以上、2026-12-01 確認 · docs/75 §7-1）、そして 2 コアで ZGC · Shenandoah | `jvm load gateway-server catalog-service cpu=2 gc=g1`（今の上限では `gc=g1` を書かないと G1 にならない）· `cpu=2 gc=z` · `cpu=2 gc=shenandoah`、比較対象の「1 コア二つ」は `replicas load 2`。上限だけを変えるので要求の予算はそのまま — ノードの実際の CPU は `kubectl top nodes`。G1 の巨大オブジェクトは `gclog=1` のログで | 問いは「1 コアの Pod 二つ vs 2 コアの Pod 一つ」— 同じ総コアで天井 · p99 · 停止の最大。G1 なら `-Xlog:gc+humongous` で巨大オブジェクト（リージョン 1MB なら 512KB 以上）· IHOP の並行モード失敗もいっしょに見る |
| X-4 | OC 8-2、JP S7-2 | catalog（1Gi）· 768Mi のサービス一つ | ヒープ比率 50 · 60 · 70% | `jvm load catalog-service heap=60` · `heap=70`（65 以上ならスクリプトが警告）— メモリ上限はそのまま | GC 負担 · GC 後ヒープが下がり `OOMKilled`（`kubectl get pods` の lastState）が 0 なら上げる根拠。イメージのコメントは「65% 以上なら 768Mi のサービスはコンテナー上限に先に届く」— 測定はない、これで確かめる。データは 100 万（2026-10-19 に 25% で catalog がヒープ不足を繰り返した条件、docs/83 §5）。ヒープの OOM はそのスレッドだけを終わらせ JVM は生きる（JP S7-2）— 今は `ExitOnOutOfMemoryError` がなく、liveness が殺した |
| X-5 | JP S5-3、OC 10-3 · 5-3 | gateway（GC 負担が跳ねた Pod、docs/83） | GC ログを有効に | `jvm load gateway-server gclog=1` — `-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:…`（一つのファイル、3 個 × 10MB でローテーション）→ `kubectl -n ecommerce cp <Pod>:/var/log/jvm/gc.log ./gc.log`（emptyDir — Pod を消す前に） | 指標（5 分窓 · 最大）とログの停止イベントを同じ時刻に並べ、窓が隠した偏り（毎分 1 件 vs 最後の 0.1 秒に 60 件）があるか。セーフポイントへの到達時間が GC 停止より長ければ GC ではなく止まるのが遅いスレッド |
| X-15 | (本の外 — docs/95 §5-2 ① · docs/91 §4-1-1) | gateway | バルクヘッドの同時数 25 → 50(待ち 0 のまま) | `./ops/53-load-k6.sh bulkhead load 50` → `ceiling browse` → `bulkhead default`、25 と交互に — 順序は §4-2-2 | 25 の天井の階段 · 5xx(バルクヘッド満杯)が 50 で消えて天井が上がればバルクヘッドが最初の限界。代わりに catalog の CPU · 接続待ち · p99 が上がれば次の限界はそれ。10-18 の実習では 100 が 25 より悪かった(catalog CPU 飽和 — docs/83 §5) |
| X-16 | (本の外 — 本番 2026-12-17 · docs/91 §4-3) | cart · order · user · catalog · gateway(長く動いた Pod) | ロールアウトの波(他のサービスを複数再起動)あり vs なし | `./ops/53-load-k6.sh jvm load <サービス…> gclog=1 cclog=1` → 6 時間寝かせる → `ops/tools/jvm-cpu-sampler.sh <フォルダ>` を付けたまま波 · 休みを交互に → `python3 ops/tools/gc-cpu-report.py <フォルダ>` — 順序は §4-2-4 | ① 波の間の CodeCache 停止が Real ≥ 2 × (User + Sys) で、その区間のスロットル ms が増えれば CPU 飢餓(ノードの奪い合い · 1 コア上限)。Real ≈ User + Sys なら GC の仕事が増えたもの — 別の仮説へ ② 波の開始 2 分以内の CodeCache GC の頻度が、平常時の同じ長さの窓の期待頻度より確かに高いか |

### 4-2-1. X-2 · X-3 の最初の実行計画 — order 天井の GC 停止（2026-11-25 決定）

**出発点**（[docs/91 §4-1-1](91-slo-and-capacity.md) order、`b07e60e792bd` · メモリ 2666）: 段 50（❌ p99 1,146ms）で catalog の GC 負担は **0.8%**（閾値 10%）なのに停止最大が **373ms**（Serial の全体 GC — order 369 · cart 299ms）、詰まった場所は CPU 77% · 接続待ち 92。仮説: GC を変えても**スループット（天井）はほぼ同じ**（GC が CPU をほとんど食わない）、**p99 は下がり得る**（数百 ms の停止がそのまま裾に加わる — 段 50 は SLO 1 秒を少し超えた）。

| 項目 | 値 |
|---|---|
| 負荷 | order **毎秒 45 固定**（通過 40 · 失敗 50 の間）· デモアカウント 200 — `USERS=200 RATE=45 STAGES=30s:45,5m:45,10s:0 ./ops/53-load-k6.sh order` |
| 維持 | **5 分** — `jvm_gc_overhead` が 5 分窓なので 3 分だと前の区間が混ざる（docs/91 §4-3） |
| 変えるもの | **catalog だけ**（詰まった場所）— order · cart はそのまま |
| 条件 | イメージ `b07e60e792bd` · Pod 3 固定 · メモリ 2666 · アンダーボルト Auto · 回ごとに `KEEP_FACETS=1 ops/44 flush-cache` → catalog の温め 6 分 → 温め負荷 |
| 変更 · 戻し | `./ops/53-load-k6.sh jvm load catalog-service gc=… gclog=1` → 測定 → `jvm default catalog-service`（Deployment の注釈で元の値に） |

回 — A-B-A で揺れを見る:

| 順 | catalog | 問い |
|---:|---|---|
| 1 | Serial（今 · 基準）— `gclog=1` だけ | 基準値 |
| 2 | `gc=parallel`（1 コア） | 1 コアでは Serial とほぼ同じはず — 確認 |
| 3 | `gc=g1`（1 コア） | バックグラウンドスレッドが CPU を奪いスループットが下がり停止が短くなるか |
| 4 | `cpu=2 gc=g1`（Pod 3 — `cpu=2` だけなら 768Mi では Serial のまま、docs/75 §7-1）— X-3 | コアを足すと p99 · CPU 待ちがどれだけ — ノードのコアの余裕は `kubectl top nodes` |
| 5 | Serial もう一度 | 1 と同じならその間の差を信じる |

見るもの: order_create p99 · p99.9 · 5xx · リクエスト/秒、catalog の CPU · 接続待ち · GC 負担 · 停止最大 · 割り当て MB/s · GC 後ヒープ、GC ログ（`kubectl -n ecommerce cp <Pod>:/var/log/jvm/gc.log` — Pod を消す前に）の維持 5 分の全体 GC 回数 · 停止分布（指標の最大一つが隠す集中、X-5）。

判定:
- G1（1 コア）の p99 が Serial より揺れ（1 vs 5）以上に低くスループット損失 ≤ 5% → 1 コア Pod に `-XX:+UseG1GC` の明示を検討（マニフェスト · `k8s-overlays/oci` の `-XX:+UseSerialGC` も）。
- 差が揺れより小さい → GC は原因ではない — catalog のリクエストあたりの仕事（商品関連の N+1 · JSON 直列化）を減らす方が次。
- `cpu=2` の利得が大きい → Pod あたりコアのサイズ見積もりの問題として [docs/89](89-scale-out-migration-plan.md) 段階 2 に回す。

時間: 回ごとに約 20 分（設定変更 · Pod 再起動 ~3 分 + catalog の温め 6 分 + 温め負荷 + 測定 5 分）× 5 = 約 1 時間 40 分。先にすること: order 天井の二回（docs/91 §4-1-1 の ①' · ②）を終え、その間ハードウェアのリセット（MCE）が再び起きないかを見る。結果は §5-3 の X-2 · X-3 の行と docs/91 §4-3。

### 4-2-2. X-15 の実行順序 — デスクトップ一台で(2026-11-27)

どこで何を回すか: **バルクヘッド · 設定の変更(`ops/53 bulkhead` · `jvm` · `pool` · `replicas`)は 実習ホストのリポジトリ**(`~/Documents/ecommerce-msa`)— ホストの既定の kubectl が実習サーバー(`10.30.164.112:6443`)を指す(`loadgen` には kubectl がない)。**天井(`ceiling`)は `loadgen`**。スクリプトは本番クラスターなら拒否する(`APP_PUBLIC_URL` の判定)。

```bash
# 0-0) 実習ホスト — CI ランナーの VM を止める(実習 VM と同じホスト CPU — 2026-11-28 gateway の H0 · H2 の階段 200 が CI の実行と重なり膨らんだ)。
# 0) 本番のリモートノードを下ろす(docs/95 §7-1)— 本番サーバーノードで drain、リモートノードで停止
kubectl drain webdev-system --ignore-daemonsets --delete-emptydir-data      # 本番ノード
sudo systemctl stop k3s-agent                                               # 実習ホスト
#    GNOME の「接続が切れました」のポップアップは flannel-wg が消えたもの — 自宅 LAN(enp6s0)はそのまま(2026-11-27 journal で確認)。
#    ポップアップを消すには /etc/NetworkManager/conf.d/k3s.conf に [keyfile] unmanaged-devices=interface-name:flannel*;interface-name:cni0;interface-name:veth*

# 1) 実習ホスト — 今の値
./ops/53-load-k6.sh bulkhead status                       # 既定(同時 25)

# 2) loadgen — 基準 B25。開始直前にホームを一回(0.x 秒か)— 休んだ後の最初のホームが 10 秒を超え setup が 504 で止まったことが二回(2026-11-27)
curl -sk -o /dev/null -w '%{http_code} %{time_total}s\n' -m 30 https://shop.lab/catalog-service/api/content/home
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse

# 3) 実習ホスト — 50 に(ゲートウェイの Pod が立ち直る)· 確認
./ops/53-load-k6.sh bulkhead load 50
./ops/53-load-k6.sh bulkhead status                       # 격벽 동시 50(出力そのまま — バルクヘッド同時 50)
#    ロールアウト完了 + 2 〜 3 分温めてから

# 4) loadgen — B50(開始直前にホームを一回、2) と同じ)

# 5) 実習ホスト — 必ず戻す
./ops/53-load-k6.sh bulkhead default
./ops/53-load-k6.sh bulkhead status                       # 既定(同時 25)

# 6) (任意)loadgen — B25 をもう一度: 25 同士の揺れ幅
```

- **キャッシュは消さない** — 三回が同じ温まった状態であるべき(バルクヘッドを変えても Redis の catalog キャッシュは残る)。最初に一度だけ消すとその回だけ冷えたキャッシュで始まり、フィルターメニューの再計算が DB に負荷を混ぜる。(order は違う — アカウントの状態が結果を変えるので回ごとに新しい `ID_OFFSET` の範囲、docs/91 §4-1-1。)
- **フィルターメニューの事前充填と重ねない** — catalog の Pod ごとに起動 5 分後 · 1 時間ごと(`FacetWarmer`)。時刻は `kubectl -n ecommerce logs -l app=catalog-service --since=3h --tail=-1 --prefix | grep '미리 채우기'` — 一回(約 20 分)がその分を避けるように始める(2026-11-27 は毎時 26 · 32 分、毎回 `0초`)。
- **判定の落とし穴** — ceiling の「バルクヘッドの残り」の候補は Prometheus の 15 秒ごとの取得の最小値なので、2 秒前後の瞬間的な満杯を見逃す(B25: 最小値 8/25 だがゲートウェイのログには `Bulkhead 'catalogServiceCircuitBreaker' is full` 239 件)。5xx の原因は `kubectl -n ecommerce logs -l app=gateway-server --since=20m --tail=-1 | grep 'Fallback triggered' | sed -E 's/.*Exception: ([A-Za-z.]+).*/\1/' | sort | uniq -c`。
- この行は §4-1 の「固定負荷 · 5 回交互」ではなく**天井の比較** — 回数が少ないので結論ではなく方向だけ。方向が出たら固定負荷(B25 の天井の 80%)で交互にもう一度。

### 4-2-3. X-2 の実行順序 — browse 版、catalog だけ(2026-11-28)

§4-2-1 の order 版より先に browse の天井で方向を見た。どこで何を動かすかは §4-2-2 と同じ(設定は 実習ホスト · 天井は `loadgen` · 本番リモートノードは下ろしたまま)。結果は §5-3-1。

```bash
# 0-0) 実習ホスト — CI ランナーの VM を止める(実習 VM と同じホスト CPU — 2026-11-28 gateway の H0 · H2 の階段 200 が CI の実行と重なり膨らんだ)。
# 一回 — G0 Serial(gclog=1 だけ) · G1 gc=parallel · G2 gc=g1 · G3 Serial もう一度(A-B-A)
./ops/53-load-k6.sh jvm load catalog-service gc=<parallel|g1> gclog=1     # Serial は gc= なしで gclog=1 だけ(1 コアなので JVM が Serial)
kubectl -n ecommerce get pods -l app=catalog-service -o wide              # ハッシュが変わったか · どのノード
./ops/60-jvm-facts.sh catalog-service                                      # GC 列
#    jvm load の後 10 分待つ(起動 5 分後のフィルターメニュー事前計算 · JIT)— 回ごとに同じに
curl -sk -o /dev/null -w '%{http_code} %{time_total}s\n' -m 30 https://shop.lab/catalog-service/api/content/home   # loadgen
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse                                                       # loadgen
#    終わったらすぐ — 次の jvm load の前に GC ログを取る(Pod が替わると消える)
mkdir -p gc-x2/<回> && for p in $(kubectl -n ecommerce get pods -l app=catalog-service -o name); do
  kubectl -n ecommerce cp ${p#pod/}:/var/log/jvm/gc.log gc-x2/<回>/${p#pod/}.log; done
grep -m1 -o 'Using [A-Za-z0-9 ]*' gc-x2/<回>/*.log                           # その回の GC か
# 最後に必ず
./ops/53-load-k6.sh jvm default catalog-service
```

- **落とし穴四つ(2026-11-28 に実際に踏んだ)**: ① `jvm load` を抜かして `rollout status` だけ見るとすぐ "successfully rolled out" — Pod のハッシュがそのままかで分かる。② GC ログを次の `jvm load` の後に取るともう新しい Pod のログ(Parallel の回のログをそうして失った — 取ったファイルの `Using G1` で判明)。③ 待ち時間を回ごとに同じに(G1 だけ 5 分だった)。④ ゲートウェイのコンテナログは階段 400 のフォールバック数万行でローテートされ、次の回が終わると前の回の行がない — 5xx の原因は Prometheus で: ゲートウェイの `increase(spring_cloud_gateway_requests_seconds_count{routeId=~"catalog.*",status="SERVICE_UNAVAILABLE"}[30s])` とサービス · Pod ごとの `increase(jvm_gc_pause_seconds_count{action=~".*major.*"}[30s])` を 15 秒間隔で並べる。
- 階段ごとの時刻は `loadgen` の `load-results/ceiling-*/steps.txt`(階段 · 開始 · 終了 epoch)— 維持区間は開始 + 30 秒から 3 分。
- **gateway 版**(§5-3-2): 同じ順序で `catalog-service` を `gateway-server` に — 基準(Serial)も **新しく立ち上げた Pod** で測り直す(長く動いた Pod はヒープがすでに広がっている)、`xms=1`(初期ヒープ = 最大)· 両方変えるときは `jvm load gateway-server catalog-service gc=g1 gclog=1`。503 の原因は `kubectl -n ecommerce logs <gateway Pod> --since=40m | grep 'Fallback triggered'` を秒単位で(階段 400 まで行かなかった回はログが残っている)。
- この行も X-15 と同じく**天井の比較**(4 回)— 判定は階段 200 の p99 · 5xx · 停止の分布で行い、天井の階段は 5xx の境界(0.1%)付近で裏返るので使わない(2026-11-27 の B25 は 0.119% で 100、同じイメージの G0 は 0.030% で 200)。

### 4-2-4. X-16 の実行順序 — ロールアウト中の CodeCache GC(2026-12-18 決定)

背景(本番、読み取りだけ — docs/91 §4-3): 7 日間で 1 秒を超えた停止七件はすべて 2026-12-17 朝のロールアウトの数分以内の `Pause Full (CodeCache GC Threshold)` だった(最大 1.7 秒、Serial · 1 コア)。同じ原因の平常時の停止は 0.23 〜 0.42 秒 — ロールアウト中だけ 3 〜 5 倍。三件は 6 時間以上動いた Pod が他サービスのロールアウト開始から 15 〜 52 秒後、四件は 06:31 UTC に起動した Pod が 06:39 のロールアウトから 1 〜 2.5 分後。本番にはコンテナのスロットル · ノード CPU の指標がない。1 分指標でさらに見たこと(2026-12-18): 停止前の 1 〜 2 分間コードキャッシュ(profiled)は増えておらず(cart 50.7MB → 停止後 41.5MB · order 56.2 → 48.4MB)、JIT のコンパイル時間は停止の**後**に跳ねた(cart 4,963ms/分 · order 864ms/分 — 普段は 3 〜 110)。GC が捨てたコードを再コンパイルしたもので停止の原因ではない — 「なぜその瞬間に閾値に届いたか」は 1 分指標では解けず、JVM のログで見る。

問い: **Q1** なぜ同じ GC がロールアウト中だけ 3 〜 5 倍長いのか(仮説: CPU の奪い合い) · **Q2** なぜ長く動いた Pod が他の Pod の起動の瞬間に閾値に届くのか。

| 段階 | やること |
|---|---|
| 0. 準備 | kubectl のコンテキスト · エージェントの `K3S_URL` が実習サーバーか(§1)。`./ops/60-jvm-facts.sh` で Serial · 1 コア · 本番と同じヒープか — 違えば合わせてから。同じ日に他の実習(docs/122 R4 の再測定など)を走らせない — 互いの CPU を汚す |
| 1. ログ | `./ops/53-load-k6.sh jvm load cart-service order-service user-service catalog-service gateway-server gclog=1 cclog=1` — gc.log に停止ごとの `User · Sys · Real`、codecache.log に閾値の行(debug) |
| 2. 標本 | `NODES="$(kubectl get nodes -l ecommerce.io/role=app -o jsonpath='{.items[*].metadata.name}')" NODE_EXEC="<ノードでコマンドを回す前置き>" ops/tools/jvm-cpu-sampler.sh ~/x16/<日付>` を最後まで付けておく — Pod ごとに cgroup の `cpu.stat` を 1 秒 · 二つのログを流し受け(ロールアウトが Pod を消しても残る) · ノードの `/proc/stat`(steal を含む) · `pods.tsv`(Pod → ノード) |
| 3. 寝かせる | 6 時間以上触らない — 本番の「6 時間以上動いた Pod」の条件。負荷は本番のように低く一定に(Pod あたり毎分数要求 — 本番は 4 〜 5)。この間の停止が平常の基準 |
| 4. 波 | 測る五つ以外のサービス(pay · coupon · notification · delivery · chat · saga-projection · autocomplete)を `kubectl -n ecommerce rollout restart` で一度に → 10 分 → もう一度(12-17 朝の 06:05 · 06:15 のように)。波の組と寝かせ(1 〜 2 時間)を**交互に 5 回以上**(§4-1)。波の時刻を `~/x16/<日付>/waves.txt` に書く |
| 5. 判定(事前に決める) | `python3 ops/tools/gc-cpu-report.py ~/x16/<日付>` — **Q1**: 波の 2 分以内の停止が「CPU 飢餓」(Real ≥ 2 × (User + Sys) · Real ≥ 50ms)で、スロットル ms · ノードの忙しさが一緒に上がり、平常時の停止は「GC の仕事」か。**Q2**: 波の 2 分以内の CodeCache GC 数 ÷ 平常時の同じ長さの窓の期待数、直前の閾値の行(threshold · aggressive と使用率)。どちらも基準に届かなければ「結論なし」(同じ、ではない) |
| 6. 緩和(原因が掴めた後だけ) | 一つずつ: ロールアウトの間隔 · 順序(`ops/28`) · `-XX:ReservedCodeCacheSize` · CPU 上限。再現しなければやらない。終わったら `./ops/53-load-k6.sh jvm default <サービス…>` |
| 7. 繰り返し · 中止 · 片付け(2026-12-23) | **波の一組**(4 の二回 — 時刻を書いて待つ): `W="pay-service coupon-service notification-service delivery-service chat-service saga-projection autocomplete-service"; wave(){ date -u +%FT%TZ >> ~/x16/<日付>/waves.txt; for s in $W; do kubectl -n ecommerce rollout restart deploy/$s; done; }; wave; sleep 600; wave` — 次の組は熟成(1 ~ 2 時間)の後、組ごとに `kubectl -n ecommerce get pods \| grep -v Running` が空か見てから。**中止**: 標本器は Ctrl+C(または `kill -INT <pid>`) — 終了処理が標本の接続(`kubectl exec` · ノードのコマンド)を切る(`kill -9` はその処理を飛ばす)。遠隔のループが残ったかは下の `pgrep` で。途中でやめてもそれまでのフォルダで 5 の判定が回る。**片付け**: `./ops/53-load-k6.sh jvm default cart-service order-service user-service catalog-service gateway-server` → `./ops/53-load-k6.sh jvm status` が空か · ノードに残ったループがないか ノードで `pgrep -af /proc/stat` · 結果フォルダ `~/x16/<日付>` は判定 · 記録の後に消してよい(元ログなので大きい) |

期間は一日(準備 · 寝かせ 6 時間 · 波 5 回)。標本器は読み取りだけで、本番クラスター(公開アドレスが本番)では exec 一つせずに拒否する(テスト `JvmCpuSamplerScriptTest`)。

### 4-3. 新ツールが必要なもの

| 行 | 書籍シナリオ | 対象 | 替える変数 | 今ないもの | 判定（方向 · 比率） |
|---|---|---|---|---|---|
| X-1 | JP S2-1、OC 2-1 | すべての比較 | — （判定の方法） | 回のまとまりの比較 — `ops/53 report` が複数回の p99 · スループットを集めて Welch の p を出すもの | §4-1 の規則 |
| X-9 | OC 6-2 · 8-3 | すべてのサービス | 起動: CDS/AppCDS · ベースイメージ | イメージを替えてビルド（`ops/Dockerfile.runtime` の一行 — B-98） | 基準線は今も読める: `application_ready_time_seconds`（サービス別）。startupProbe の予算 5 分 · HPA の遅れ（docs/83 spike）と比べて起動が縮む比率 |
| X-11 | OC 2-3 | browse · order | 応答の種類別の遅延 | k6 の要約をステータスコード別に — 今はエンドポイント（`name`）別だけなので、隔壁の速い 503 が全体の p99 を押し下げる | 2xx だけの p99 と全体の p99 を並べる。天井の判定は 5xx ≤ 0.1% で切るので、天井の階段では差が小さいはず |
| X-12 | JP S10-3 | user-service · coupon | `ObjectMapper` を呼び出しごとに作る vs 一つ | ログイン · トークン更新の k6 シナリオ（ログインは IP あたり毎秒 1 — `CLIENT_IPS` で分ける） | コードの事実（grep）: `AuthLoginFilter`（ログイン成功 · 失敗の応答ごと）· `RefreshTokenController` · `JwtAuthEntryPoint`（401 ごと）· `RedisOAuth2AuthorizationRequestRepository` · `CouponService`（メールアドレスで発行）が呼び出しごとに `new ObjectMapper()`。変えるかはこの測定の後 — `ops/58` でその経路の Jackson 初期化の分が見えたら |
| X-13 | JP S11-1 | catalog | JDBC バッチ（`hibernate.jdbc.batch_size` — 設定なし、grep） | アプリ経路の一括書き込みの測定（商品一括登録 `ProductImportService`）— `ops/44` は生成器で入れるのでアプリ経路ではない | 同じ件数でバッチの有無 · コミットの境界を分けて時間の比。書籍: 利得の大半は呼び出し回数を減らしたこと、コミット回数の差は雑音 |
| X-14 | OC 13-1 · 3-2、JP S6-3（世代別 ZGC）— docs/91 ロードマップ ④ | 全体（仮想スレッドは order の経路 — catalog · order · cart） | JDK 21 · 仮想スレッド | ✅ **2026-11-29 仮想スレッド B ↔ C 完了**(同じイメージ `7949625816d0` · order の経路 · B C B C と B C C B の二組) — 差なし(段 20 の p99 平均 B 904 · C 909ms、コネクション待ち 0 · pinning 0 行) → **既定はオフのまま**(docs/75 §5-4)。JDK 17 ↔ 21 は docs/75 §6(退行なし)。残り: 世代別 ZGC(2 コア)。以前の記録: 🔄 **2026-11-28: jdk21-build は凍結** — improve に JDK 21 を新たに入れた後 **同じコードで** JDK 17 対 21(そのブランチのイメージと比べると JDK の違いとブランチ間のコードの違いが混ざる)。以前の計画: jdk21-build ブランチのイメージを手で（`ops/19`、CI はデフォルトブランチだけ発行）— 2026-11-19 そのブランチで仮想スレッドを有効にした（`VIRTUAL_THREADS_ENABLED`、pinning 四か所を修正、そのブランチの docs/75 §5）。比較は三本: このブランチのイメージ（JDK 17）/ JDK 21 `jvm load … vt=0` / `vt=1 pinning=1` | A ↔ B は JDK の版、B ↔ C は仮想スレッド。見るもの: 天井 · p99 · CPU あたりの処理量 · Hikari の待ち（Tomcat の 200 の上限がなくなると増えうる）· GC 後ヒープ · ログの `monitors:`（pinning）。世代別 ZGC（2 コア以上）、`ops/58` の動的アタッチの警告（JEP 451） |

### 4-4. 該当なし — 理由

| 行 | 書籍シナリオ | 理由 |
|---|---|---|
| N-1 | JP S2-2 · S4-2 · S4-3、OC A-1 · A-2 · A-3 | マイクロベンチマーク · JIT の内部（デッドコード · 脱最適化 · インライン化 · ループカウンター）。このリポジトリに JMH はなく、判断がその単位から出てこない。サービスでは暖機（X-6）と JIT の結果（L-8）だけを見る |
| N-2 | JP S6-1 | `GCTimeRatio` · 停止目標 — Serial はこの目標を使わない。X-2 に Parallel を入れるとき `raw/` の値だけを書く |
| N-3 | JP S7-3 | 圧縮 oop の 32GB 境界 — 最大ヒープは 384 〜 512M |
| N-4 | JP S8-3 | `Inflater.end()` の書き忘れ — コードに `Inflater` · `Deflater` · GZIP ストリームの直接の使用なし（grep、テスト外） |
| N-5 | JP S9-3 | `ThreadPoolExecutor` のキューの規則 — コードで済む構造的な事実（docs/19 §0）。例: メール実行器（`AsyncMailConfig`）は core 2 · max 5 · キュー 100 なので、三つ目のスレッドはキュー 100 が埋まってから生まれ、その後は `CallerRunsPolicy`。フィルターメニューの実行器は固定サイズ · キュー 64 · `AbortPolicy` |
| N-6 | JP S11-2 · S11-3 | fetch size · L2 キャッシュ — `setFetchSize` · `defaultRowFetchSize` の設定なし（PgJDBC の既定）、ストリーミング読み取り（`Stream<…>` を返すリポジトリ）なし、Hibernate の二次キャッシュは使っていない（キャッシュは Redis · Pod のメモリー — docs/83） |
| N-7 | OC 7-1 · 7-2（JP S9-1 の偽共有の半分） | キャッシュライン · 偽共有 — ハードウェアの微視的な実験。リクエスト経路にスレッド同士で激しく更新する変数がない（`AtomicLong` などはカウンター · フラグが数か所） |
| N-8 | OC 4-3 · 15-1 · 15-2 · 15-3 | JDK 25 の機能（コンパクトヘッダー · AOT キャッシュ · FFM · ScopedValue）— イメージは JDK 17 |
| N-9 | OC 2-2 · 10-1 · 10-2 · 11-2 | すでに反映した測り方: 到着率（開いたモデル）+ 捨てた反復 1% の判定（docs/83 §2 · docs/91 §4）、ヒストグラムのバケットで SLO（百分位を平均しない — docs/91 §2）、テールサンプリング · `TRACING_SAMPLING_PROBABILITY=1.0`（B-72 · B-102）、ゲートウェイのタイマーの path タグ無効 · ヒストグラム無効（docs/91 §2-7） |
| N-10 | OC 3-3 | ディストリビューション間の差 — JRE イメージは版 + ダイジェスト一つに固定（B-98） |
| N-11 | OC 11-1 · 12-2 · 12-3 | Java エージェントなし（Micrometer Tracing + OTLP — 計装のコストは `ops/58` の「観測」のまとまりで見る）、JFR の常時記録なし、ヒープダンプ · ヒストグラムは `jcmd` · `jmap` がなく、ヒープに個人情報があるので本番では禁止（イメージはコアダンプも無効にしている） |
| N-12 | OC 13-3 · 14-2 · 14-3 | リクエスト経路に CAS の再試行ループなし、id は TSID を Pod 内で作る（DB の往復なし — 10 モジュール）、下流の障害の伝播はゲームデイの手順書（game-day ブランチ）の範囲 |

### 4-5. 索引 — 書籍シナリオ → この文書の行

| JP 章 | シナリオ → 行 |
|---|---|
| 2 性能テスト | S2-1 → X-1 · S2-2 → N-1 · S2-3 → L-1 |
| 3 ツール | S3-1 → F-1 · F-2 · S3-2 → L-5 · S3-3 → L-3 |
| 4 JIT | S4-1 → X-6（· L-8）· S4-2 → N-1 · S4-3 → N-1 |
| 5 GC 入門 | S5-1 → F-1 · F-6 · S5-2 → X-2 · S5-3 → X-5 |
| 6 GC アルゴリズム | S6-1 → N-2 · S6-2 → X-3 · S6-3 → X-3（· X-14） |
| 7 ヒープ | S7-1 → L-10 · S7-2 → X-4 · S7-3 → N-3 |
| 8 ネイティブメモリー | S8-1 → L-9 · S8-2 → L-9 · S8-3 → N-4 |
| 9 スレッド | S9-1 → X-7（偽共有は N-7）· S9-2 → F-3 · S9-3 → N-5 |
| 10 サーバー | S10-1 → L-6（· X-8）· S10-2 → L-7 · S10-3 → X-12（· L-4） |
| 11 DB | S11-1 → X-13 · S11-2 → N-6 · S11-3 → N-6 |

| OC 章 | シナリオ → 行 |
|---|---|
| 1 · 2 定義 · 方法論 | 1-1 → L-1 · 1-2 → L-4 · 2-1 → X-1 · 2-2 → N-9 · 2-3 → X-11 |
| 3 · 4 JVM · GC | 3-1 → F-5 · 3-2 → X-14 · 3-3 → N-10 · 4-1 → F-1 · 4-2 → L-12 · 4-3 → N-8 |
| 5 · 6 高度な GC · コード実行 | 5-1 → X-2 · 5-2 → X-3 · 5-3 → X-5 · 6-1 → X-6 · 6-2 → X-9 · 6-3 → L-8（· F-2） |
| 7 · 8 ハードウェア · クラウドスタック | 7-1 → N-7 · 7-2 → N-7 · 7-3 → L-2 · 8-1 → F-1 · 8-2 → X-4（· L-9）· 8-3 → X-9 |
| 9 · 10 デプロイ · 観測 | 9-1 → X-6 · 9-2 → F-1 · 10-1 → N-9 · 10-2 → N-9 · 10-3 → X-5（· L-2） |
| 11 · 12 計装 · プロファイル | 11-1 → N-11 · 11-2 → N-9 · 12-1 → L-3 · 12-2 → N-11 · 12-3 → N-11 |
| 13 · 14 並行性 · 分散 | 13-1 → X-14 · 13-2 → F-3 · 13-3 → N-12 · 14-1 → L-11 · 14-2 → N-12 · 14-3 → N-12 |
| 15 · 付録 | 15-1 〜 15-3 → N-8 · A-1 〜 A-3 → N-1 · B-1 → F-5 · B-2 → F-4 · B-3 → X-10 |

数: JP 30 = ① 3 · ② 8 · ③ 10 · 該当なし 9、OC 48 = ① 7 · ② 7 · ③ 14 · 該当なし 20（括弧内はいっしょに見る行 — 数えない）。

---

## 5. 結果の記録（測ったら埋める）

環境欄にはクラスター（実習クラスター · VM の大きさ）· ノード · k6 の場所（ホスト / 負荷 VM）· イメージのコミット · データ量を書く。元のフォルダーは `load-results/…` · `~/.ecommerce-msa/{jvm-facts,profiles}/…`。

### 5-1. ① 事実表（`ops/60`）

| 日付 · コミット · クラスター | サービス | GC | 最大ヒープ | 見えた CPU | JIT スレッド | コードキャッシュ | ForkJoin | 予想どおりか |
|---|---|---|---|---|---|---|---|---|
| — | catalog-service | — | — | — | — | — | — | （予想 Serial · 512M · 1 · 2 · 1） |
| — | gateway-server | — | — | — | — | — | — | （予想 Serial · 384M · 1 · 2 · 1） |
| — | 残り 11 個 | — | — | — | — | — | — | （予想 上と同じ） |
| 2026-12-17 · `256015e98f3d` · 本番（`ops/61` から — `ops/60` はまだ） | 本番（F-4） | Serial（12 サービスすべて） | 371M · catalog 495M | — | — | — | — | 予想どおり（384M · 512M から survivor 一つを引いた報告値） — 平時の GC 表は docs/91 §4-3 |

本番の平常時の GC（F-6 — GC 負担 · 停止 · 割り当て · GC 後ヒープ、数日分）は `ops/61-gc-baseline.sh` の表を docs/91 §4-3「本番の基準値」に — ここの GC 列と同じ種類かを見る。

### 5-2. ② 負荷中

| 行 | 日付 · コミット · 環境 | シナリオ · 階段 | 結果 | 判定 | 元 |
|---|---|---|---|---|---|
| L-1 | — | ceiling browse | — | — | — |
| L-2 | — | 〃 | — | — | — |
| L-3 | — | ops/58 | — | — | — |
| L-4 | — | ops/58 `EVENT=alloc` | — | — | — |
| L-5 | — | ops/58 `EVENT=lock` | — | — | — |
| L-6 | — | ceiling browse · order | — | — | — |
| L-7 | — | ceiling order · ops/58 | — | — | — |
| L-8 | — | mixed 8 時間 | — | — | — |
| L-9 | — | 〃 | — | — | — |
| L-10 | — | 〃 | — | — | — |
| L-11 | — | order 固定 + 再起動 | — | — | — |
| L-12 | — | spike | — | — | — |

天井そのもの（サービス別の Pod あたりリクエスト/秒）は docs/91 §4-1 に書く — ここには同じ回の JVM 側の解釈だけを書く。

### 5-3. ③ 比較実験

| 行 | 日付 · コミット · 環境 | 基準 → 対象 | 回数（基準/対象） | p99 | CPU あたりスループット | GC 負担 · 停止の最大 | p（Welch） | 判定 |
|---|---|---|---|---|---|---|---|---|
| X-6 | — | 暖まった → 新しい Pod | — | — | — | — | — | — |
| X-7 | — | N₀ → N | — | — | — | — | — | — |
| X-8 | — | プール 5 → 10 | — | — | — | — | — | — |
| X-10 | — | 既定 → SKEW/LONG_NAMES | — | — | — | — | — | — |
| X-2 | 2026-11-28 · 道具 `a0e2015fb7d` · 実習(catalog 3 だけ変更 · gateway 3 は Serial のまま、遅延なし)— browse 版 §4-2-3 · 詳細 §5-3-1 | Serial(G0 · G3) → Parallel(G1) · G1(G2) | 2 / 1 · 1 | 階段 200: Serial 48 · 55ms → Parallel **158ms** · G1 58ms | 同じ — 天井は階段 200 · 916.2 要求/秒(Parallel だけ 100)、階段 200 の catalog CPU 74 · 74 / 84 / 74% | 階段 200(ログ · 3 Pod · 3 分): Serial 停止合計 5.0 · 6.4 秒 · 最大 22 · 268ms(Full 0 · 3)→ G1 合計 3.3 秒 · 最大 48ms(Full 0) | — | **G1 は停止をなくしスループットは同じ、しかし階段 200 の p99 · 5xx はそのまま** — その 5xx は catalog ではなく gateway Pod の Serial Full GC(159 〜 239ms)と同じ枠(四回すべて)。Parallel は同じ集中を受け止められず 5xx 約 50 倍(待ち 5 分なので確定ではない)。→ マニフェストはそのまま、次は gateway の GC · order の固定負荷(§4-2-1) |
| X-2(gateway) | 2026-11-28 午後 · 道具 `a0e2015fb7d` · 同じ実習 — gateway を **新しく立ち上げた**回だけ、詳細 §5-3-2 | Serial(H0 · H2)→ G1(H1)· Serial + 初期ヒープ = 最大(H3)· G1 + catalog G1(H4) | 2 / 1 · 1 · 1 | 階段 200: Serial 2,268 · 244ms → G1 114 · xms 115 · 両方 G1 114ms | 同じ(916 要求/秒付近)— gateway CPU Serial 87 · 87 → G1 77 · xms **72** · H4 74% | gateway: Serial Full 11 · 7(最大 344 · 366ms)→ G1 · xms Full 0(最大 81 · 61ms) | — | **新しい gateway Pod の Serial は階段 200 でヒープを広げながら数秒ごとに Full GC**(初期ヒープ 12M → 181M)— G1 · 初期ヒープ = 最大のどちらでも消える。その後 catalog の Full GC(H1 · H3)→ catalog G1(H4)で消えると、残る 503 は GC ではなく **バルクヘッド 25 の瞬間的な満杯**。本番への提案(判断待ち)は §5-3-2。⚠️ H0 · H2 の階段 200 は CI と重なった — 原因はそのまま、大きさは膨らんだ → CI を止めて測り直し(H5 · H6): Serial の新しい Pod も 5xx 0.19 · 0.29% · p99 110 · 125ms(G1 · xms と同じ範囲)、Full GC 6 · 6 はそのまま(§5-3-2) |
| X-3 | — | 1 コア二つ → 2 コア一つ（G1 · Z · Shenandoah） | — | — | — | — | — | — |
| X-4 | — | ヒープ 50 → 60 · 70% | — | — | — | — | — | — |
| X-5 | — | GC ログ（指標の窓 vs イベント） | — | — | — | — | — | — |
| X-15 | 2026-11-27 · 道具 `a0e2015fb7d` · 実習(catalog · gateway 3、遅延なし) | バルクヘッド 25 → 50 | 1 / 1(+ 朝の L-A 25) | 階段 200: B25 45ms → B50 **154ms** | 同じ(どちらも天井は階段 100 · 458.2 要求/秒) | 階段 200: catalog CPU 64 → 63% · gateway 62 → 56% · 接続待ち 0 · 0、catalog GC 停止最大 270 → 303ms(Serial) | — | **50 でも天井はそのまま** — 階段 200 の 5xx 0.119 → 0.129%、どちらもバルクヘッド満杯(ゲートウェイのログ 239 · 260 件)。B50 の満杯は二回に固まり(11:11 · 11:13 JST)catalog の Serial 停止 238 · 265 · 303ms と同じ 15 秒の枠 — 停止の間に Pod あたり毎秒 333 要求が溜まり 50 も超える。枠を増やすと拒否の代わりに待ちになり p99 だけが延びる。→ バルクヘッドの値はそのまま、実習の最初の原因は catalog の長い GC 停止(X-2 · X-3 へ)。本番の A-1(docs/95 §5-2)は 503 の間の停止が 9 〜 28ms で原因が違った ⚠️ **2026-11-28 訂正(§5-3-1 — X-2)**: その集中(02:11 〜 02:14 UTC)の同じ枠に gateway 三 Pod の major GC もあった(02:11:45 〜 02:14:15)。catalog の Full GC がない回(X-2 G0)でも同じ集中が gateway の Full GC と一緒に起きた → 最初の原因は catalog ではなく **gateway の Serial Full GC** に訂正する |
| X-16 | — | ロールアウトの波 vs 平常(CodeCache 停止の CPU — §4-2-4) | — | — | — | — | — | — |
| X-9 · X-11 〜 X-14 | — | （新ツールの後） | — | — | — | — | — | — |


### 5-3-1. X-2 browse 版の詳細(2026-11-28)

条件: イメージ `a0e2015fb7d` · catalog 3(1 コア · 1Gi · 最大ヒープ 512M)· gateway 3(Serial · 最大ヒープ 384M、old 領域の最大 256MB — 21 時間同じ Pod、agent1 · agent3 · server-node)· バルクヘッド 25 · 遅延なし· キャッシュは消さない · 本番リモートノードは下ろした。変えたのは catalog の GC 一つ(`gclog=1` は全回)。G3 の catalog Pod は agent2 · agent3 · server-node。

| 回 | catalog GC | 開始(UTC)· `jvm load` 後 | 天井 | 階段 200 p99 · 5xx | 階段 200 catalog CPU · 接続待ち最大 | 階段 200 GC(ログ · 3 Pod · 維持 3 分) |
|---|---|---|---|---|---|---|
| G0 | Serial(11-27 02:25 から動く Pod) | 11-27 22:04 · — | 200 · 916.2 | 48ms · 0.030% | 74% · 0 | 757 回 · 合計 5.0 秒 · p99 17ms · 最大 22ms · Full 0 |
| G1 | Parallel | 22:38 · 5 分 | **100 · 458.2** | **158ms · 1.477%** | 84% · 17 | ログ喪失(§4-2-3 ②)— 指標で: minor 310 回 · 合計 3.45 秒 + **major 1 回(Ergonomics)0.48 秒** · 最大 439ms |
| G2 | G1 | 23:10 · 10 分 | 200 · 916.2 | 58ms · 0.026% | 74% · 2 | 362 回 · 合計 3.3 秒 · p99 23ms · 最大 48ms · Full 0 |
| G3 | Serial(新しい Pod) | 23:52 · 10 分 | 200 · 916.2 | 55ms · 0.015% | 74% · 1 | 868 回 · 合計 6.4 秒 · p99 22ms · 最大 268ms · Full 3(248 〜 268ms) |

読んだこと:
1. **G1 は長い停止をなくしスループットは同じ** — 階段 10 〜 400 を通して catalog の停止最大 26 〜 65ms(Serial は Full GC が混ざると 200 〜 345ms)、階段 200 の停止合計 · 回数も Serial の半分ほど(young 領域を大きく取る)。CPU · 要求/秒は Serial と同じ — 1 コアでの G1 バックグラウンドスレッドの取り分はこの負荷では見えなかった(本の予想と違う)。階段 400 の catalog 処理量は 1,003 対 Serial 1,074 · 1,151 だが、その階段は gateway CPU 99 〜 100% が先なので根拠として弱い。
2. **階段 200 の p99 · 5xx は catalog の GC と関係がない** — G0 はその階段で Full GC 0 回(最大 22ms)なのに 5xx 0.030%、G3 は Full 3 回で 0.015%、G2 は長い停止がないのに 0.026% — 三つとも揺れの範囲内。300ms の停止が 3 分に三、四回なら 1% の尻尾にはほとんど入らない。
3. **階段 200 の 5xx は gateway Pod の Full GC** — 四回とも 503 が 30 秒の一枠に固まり(G0 22:22:35 114 件 · G1 22:55:19 5,190 件 · G2 23:27:13 78 件 · G3 00:09:17 60 件 — ゲートウェイの `SERVICE_UNAVAILABLE`、catalog アプリの 5xx 0)、その枠ごとに **gateway `…-8652s`(agent3)の major GC 二回**(停止 159 〜 239ms)があった。同じ枠の catalog は最大遅延 0.06 〜 0.18 秒 · 接続待ち 0 〜 2 — catalog は無実。ゲートウェイの一 Pod が止まっている間に溜まった要求が解けて一斉に catalog へ出て、その Pod のバルクヘッド 25 を超える(その枠その Pod の残り枠最小 2/25)。三 Pod のうちその Pod だけが階段 200 で Full GC を起こした(残りは階段 400 で)— 階段 200 の gateway の GC 後ヒープ 59%。
4. **Parallel が悪かったこと** — 同じ gateway の Full GC(22:55)で 503 が他の回の約 50 倍。catalog が CPU 84% · 接続待ち 17 で余裕がなく集中を受け止められなかった(Parallel の停止最大 439ms)。待ち 5 分なので確定ではないが、選ぶ候補(Serial · G1)ではないので測り直さない。

判定: catalog を G1 にする根拠は「停止最大 300 → 50ms 未満 · スループット同じ」だけで、browse の SLO を分けるものではない — **マニフェストはそのまま**。catalog は order 経路(§4-2-1 — 階段 50 の停止 373ms)の固定負荷でもう一度見る。次の実験は **gateway の GC**: `./ops/53-load-k6.sh jvm load gateway-server gc=g1 gclog=1` で同じ browse の天井 — 階段 200 の 503 の集中が消えれば、実習の最初の限界は gateway の Serial Full GC。その次に X-15(バルクヘッド 50)をその上でもう一度。→ 実施した(§5-3-2): 原因は Serial そのものではなく **新しい Pod の小さい初期ヒープからヒープを広げること**だった。

GC ログの原本は 実習ホスト の `~/Documents/ecommerce-msa/gc-x2/G0 〜 G3`(リポジトリ外 — コミットしない; `G1/` は名前と違い G2 Pod の最初の 4 分)。

### 5-3-2. X-2 gateway 版 — 新しい Pod · Serial のヒープ拡張(2026-11-28 午後)

条件: §5-3-1 と同じイメージ · データ · バルクヘッド 25 · 遅延なし · キャッシュは消さない。変えたのは gateway の JVM(H4 だけ catalog も G1)。すべての回が `jvm load` で **gateway Pod を新しく立ち上げた後** 13 〜 14 分(H0 だけ 11 分)に開始 — §5-3-1 の gateway は 21 時間たった Pod でヒープがすでに広がりきっていた(なので基準も新しい Pod で測り直した)。gateway: 1 コア · 768Mi · 最大ヒープ 384M(イメージ既定 50%)· **初期ヒープ 12M**。`xms=1` は `ops/53 jvm load … xms=1`(この日に追加 — `-XX:InitialRAMPercentage` = 最大の割合、テスト `LoadK6ScriptTest`)。

| 回 | gateway | catalog | 開始(UTC) | 階段 200 p99 · 5xx(k6) | 503(gateway `/fallback`) | gateway CPU | gateway GC(ログ · 3 Pod · 維持 3 分) | catalog 停止最大 | 残る 503 の原因 |
|---|---|---|---|---|---|---|---|---|---|
| H0 ⚠️ CI | Serial | Serial | 01:06 | **2,268ms · 7.17%** | 14,460 | 87% | Full 11 · 100ms 以上 32 · 合計 13.9 秒 · 最大 344ms | 455ms | gateway の Full GC(三 Pod · 2 分以上) |
| H1 | G1 | Serial | 01:49 | 114ms · 0.158% | 160 | 77% | Full 0 · 合計 5.6 秒 · 最大 81ms | 373ms | catalog の Full GC 付近 |
| H2 ⚠️ CI | Serial | Serial | 02:43 | 244ms · 1.98% | 3,777 | 87% | Full 7 · 合計 9.0 秒 · 最大 366ms | 373ms | gateway の Full GC |
| H3 | Serial + `xms=1` | Serial | 03:26 | 115ms · 0.315% | **90** | **72%** | Full 0 · 合計 **2.6 秒** · 最大 61ms(ヒープ 371M で開始) | 359ms | catalog の Full GC 付近 |
| H4 | G1 | **G1** | 04:04 | 114ms · 0.158% | 236 | 74% | Full 0 · 最大 75ms | **54ms** | GC ではない — バルクヘッドの瞬間的な満杯 |

⚠️ **H0 · H2 の階段 200 は CI の実行と重なった**(2026-11-28 確認 — GitHub Actions の記録: H0 の判定区間 01:21:55 〜 01:24:55 に improve · game-day の二つ(01:21 〜 01:30)、H2 の 02:58:52 〜 03:01:52 に improve(02:47 〜 03:02)· game-day(02:50 〜 02:58))。CI ランナーは同じ 実習ホスト の VM でホスト CPU を分け合う — 条件表(§4-2-1)の「CI ランナー停止」をこの日は守らなかった。ほかの三回(H1 · H3 · H4)と catalog 版(G0 〜 G3)の判定区間は重ならなかった。なので **原因(初期ヒープ 12M からの拡張 → Full GC の連発)はそのまま**(Full GC は割り当てが作る — H0 は CI がなかった階段 100 ですでに Full GC 145 〜 166ms、CI がなかった H3 は Full GC 0)だが、**H0 · H2 の p99 · 5xx の大きさは CPU の競合で膨らんだ** — Serial と G1 · xms の差を数字で言うには CI を止めて Serial の新しい Pod をもう一度(H5)。

**測り直した結果 — H5 · H6(2026-11-28 夕方、CI ランナー停止 · 同じイメージ · 同じ k6(`a0e2015fb7d`)· gateway Serial + `gclog=1` の新しい Pod · ロールアウト後 13 〜 14 分)**:

| 回 | 開始(UTC) | 階段 200 p99 · 5xx(k6) | 503(gateway) | gateway CPU | gateway GC(ログ · 3 Pod · 3 分) | ヒープの大きさ |
|---|---|---|---:|---:|---|---|
| H5 | 05:57 | 110ms · 0.185% | 161 | 72% | Full 6(135 〜 315ms)· 合計 6.5 秒 · 100ms 以上 6 | 144 〜 150M |
| H6 | 06:40 | 125ms · 0.285% | 194 | 69% | Full 6(135 〜 206ms)· 合計 6.0 秒 · 100ms 以上 6 | 144 〜 158M |
| (H0 · H2 — CI と重なった) | | 2,268 · 244ms · 7.17 · 1.98% | 14,460 · 3,777 | 87 · 87% | Full 11 · 7 · 合計 13.9 · 9.0 秒 | 151 〜 191M |

- **原因はきれいな条件でも正しい**: 新しい Serial Pod は階段 200 でヒープが最大(384M)の半分にも届かないまま Pod ごとに Full GC 二回。503 が集中した 30 秒の枠がその Full GC と重なる — H5 06:12:29 〜 37 に三 Pod すべて Full GC → 06:12:42 の枠で 503 90 件、06:14:03 〜 25 → 06:14:42 の枠で 93 件 · H6 06:56:50 〜 06:57:27 → 06:57:45 の枠で 204 件。三 Pod が同じ時刻に立ち上がり同じ負荷を受けるので **Full GC もほぼ同じ瞬間**に起きる — だから集中する。
- **大きさは小さい**: 5xx 0.19 〜 0.29% · p99 110 〜 125ms — G1(H1)· 初期ヒープ = 最大(H3)と同じ範囲。午前の「503 2 分 · 5xx 7%」(H0)は CI の競合が Full GC の停止を延ばし重ねて数十倍に膨らませたもの(ホスト CPU が忙しいと同じことが大きくなる証拠でもある)。
- **初期ヒープ = 最大(H3)が依然として最もよい** — Full GC 0 · 停止合計 2.6 秒(Serial の約 40%)· gateway の 503 75(約半分)。k6 の 5xx では差が揺れの範囲内(traefik 側の 5xx が混ざる)。
- **結論の訂正**: 「新しい Pod の Serial だと 503 が大きく集中する」ではなく「**新しい Pod の Serial はセール負荷の最初の数分に三 Pod がほぼ一緒に Full GC(135 〜 315ms)して 503 が少し集中する — 初期ヒープ = 最大 · G1 ならその Full GC が消える**」。イメージの初期ヒープ = 最大(2026-11-28)はそのまま(損なし · 停止最大 300ms 台 → 60ms 台)。
- GC ログ: `gc-gw/H5` · `gc-gw/H6`(リポジトリ外)。

読んだこと:
1. **新しい gateway Pod + Serial = 階段 200 で Full GC の連発** — 初期ヒープ 12M から Serial がヒープを広げる間(H0 `…-4rjzc`: 98 → 127 → 163 → 181M、最大 384M の半分にも届かない)Full GC が続いた。広がりきっていない old 領域は young から上がってくるものですぐに埋まり、20 秒に Full GC 5 回(141 → 59M — 生きているのは 60 〜 75M だけ)もあった。低い階段(10 〜 100、14 分)は割り当てが少なくヒープがほとんど広がらなかった — **温める時間では防げない。** 本番のローリングデプロイ · HPA で Pod が増えた直後にセールの負荷が来ると同じことが起きる(長く動いている Pod では見えない — だから §5-3-1 の 21 時間の Pod は Full GC がまれだった)。
2. **G1(H1)· 初期ヒープ = 最大(H3)のどちらでも消える** — 原因は Serial そのものではなく「小さい初期ヒープからの拡張」。gateway 側の数字は H3 が最もよい(CPU 72% · 停止合計 2.6 秒 · 回数 267 — young が最初から大きく GC が半分)。H0 · H2 の Serial 同士の揺れは大きいが(5xx 7.17 · 1.98%)、どちらも G1 · xms とはっきり分かれる。
3. **その後に残るもの** — H1 · H3 の 503 は catalog の Serial Full GC(停止 359 〜 373ms)付近に集まり、catalog も G1(H4)なら六つの JVM の停止はすべて 75ms 未満。H4 の 503 は二回集中した(04:19:22 〜 24 — gateway 二つ、04:19:57 〜 59 — **三 Pod が同じ秒**、すべて `BulkheadFullException`): その秒の GC ログは停止 8 〜 23ms · safepoint の遅い到達なし、catalog の最大遅延 0.2 秒以内 · 接続待ち 0 → **共通の下流 · ホストの短い揺れ**と見る(未確認)。階段 200 の gateway Pod あたり 333 リクエスト/秒でバルクヘッド 25 は catalog 往復の平均 75ms 以内でなければならない — 余裕が薄く 100 〜 200ms の揺れ一回で埋まる。
4. **k6 の 5xx と gateway の 503 が違う** — H1 318 / 160 · H3 634 / 90 · H4 319 / 236。残りは gateway の手前(実習の traefik Ingress — 指標 · アクセスログなし、原因未確認)で、本番の経路(cloudflared → gateway)にはないホップ。なので k6 の 5xx% だけで回を並べない(H3 は k6 では H1 より悪いが gateway はより少なく拒否した)。

判定:
- ✅ **決定 · イメージに入れた(2026-11-28 — `ops/Dockerfile.runtime` のエントリポイント、テスト `RuntimeImageHeapTest`)** — 最初の提案: gateway(と 1 コア · Serial のサービス)に **初期ヒープ = 最大ヒープ**(`-XX:InitialRAMPercentage` を `JVM_MAX_RAM_PERCENTAGE` と同じに — `ops/Dockerfile.runtime` のエントリポイント一行)。GC の種類 · 最大ヒープ · メモリ上限はそのままなので OOM のリスクは同じで、違うのは起動直後から RSS が大きく見えることだけ。または G1 の明示(`-XX:+UseG1GC` — 1 コアでもスループットの損は見えなかった、§5-3-1)。二つのうち小さい変更は初期ヒープ。
- **実習の次の限界はバルクヘッドの余裕** — GC を直した上で X-15(バルクヘッド 25 対 50)をもう一度(昨日 50 で p99 だけ延びたのは Serial の停止が混ざったせいかもしれない)、Pod 数(X-7)。traefik の 5xx を見えるように(アクセスログ)してから比べる。
- GC ログの原本: 実習ホスト `~/Documents/ecommerce-msa/gc-gw/H0 〜 H4`(H4 は `gateway/` · `catalog/`、リポジトリ外)。

---

## 6. 残り(2026-11-28 整理し直し)

**測定は Spring Boot 4 に上げた後で一度**(🕰️ 2026-12-27: 作業ブランチは Boot 4.2.1 にマージ済み — 本番はまだ 3.5 版のイメージ、docs/104) — 今の版(3.5)で測るとバージョンアップ後に測り直しになる(Jackson 3 · Framework 7 · Tomcat · Netty が割り当て · GC の形を変える、[docs/104](104-spring-boot-4-upgrade-plan.md) · docs/93 §0-3 の 6)。下の「高」·「中」は商用前のチェックリストの「Boot 4 の上で測るもの」欄へ移す。

| 重要度 | 項目 | なぜ |
|---|---|---|
| **高 — 本番の原因(Boot 4 を待たない)** | X-16 ロールアウト中の CodeCache GC が 3 〜 5 倍(§4-2-4) | 本番 7 日間の 1 秒超えの停止七件がすべてロールアウトの数分以内 — 今の本番のデプロイ方法の問題で版上げとは関係ない |
| **高 — 規模の見積もり** | X-4 gateway のヒープ割合 · メモリ上限 | 階段 400 で両 JDK とも gateway の old 領域が埋まった(GC 後 80 〜 93% · 3 分に Full GC 17 〜 21 — [docs/75 §6](75-jdk21.md))— 次の限界 |
| **高 — 規模の見積もり** | X-15 バルクヘッド 25 対 50(GC を直した上で) | 階段 200 の残りの 503 はバルクヘッド 25 の瞬間的な満杯(§5-3-2 H4) |
| **高 — 規模の見積もり** | X-3 1 コア二つ対 2 コア一つ(G1 · Z · Shenandoah) | データセンターの Pod の大きさ |
| **高 — 正確さ** | 実習の traefik の手前で起きる 5xx を見えるように(アクセスログ · 指標) | k6 の 5xx の半分前後が gateway の外で — 回の比較をぼかす(§5-3-2) |
| ⏸ 保留(2026-12-29 ユーザー — AI 機能の後へ) | X-14 JDK 21 対 25 · 仮想スレッドの再計測(Boot 3 では完了: docs/75 §5 · §7) | Boot 4 の上で — docs/104 §5 の「決めること」2 |
| 中 | X-6 新しい Pod の温め(readiness の前)· `ExitOnOutOfMemoryError` を置くか(X-4 の判断) | ローリングデプロイ · HPA 直後の尻尾、OOM のときの動作 — 判断項目なので測定なしで決めることもできる |
| 中 — **今の版でやる** | F-6 本番の平時 GC 基準値 — 本番ノードで `PROM=http://localhost:9090 ./ops/61-gc-baseline.sh`(Prometheus を読むだけ) | JDK 21 デプロイ(2026-11-28 `82c1c75e228b`)の一週間後(2026-12-05 ごろ)に一度 — Boot 4 前後の比較の基準、結果は docs/91 §4-3 |
| 低(任意) | X-1 回のまとまりの比較(Welch)· X-7 レプリカ(ホスト一台なので意味が小さい)· X-8 プール · X-9 イメージ · X-10 データの偏り · X-11 〜 X-13 新しい k6 ツール | 結論を変える可能性が低い — 必要なときだけ |

**終わったもの**: 実習クラスターの起動 · ① 事実表 → ② 負荷中(§5-1 · §5-2)· `ops/53` の JVM 測定モード · X-2 catalog · gateway の GC 比較(§5-3-1 · §5-3-2)· X-5 GC ログ(同じ日に事実上)· 初期ヒープ = 最大ヒープ(イメージ — 2026-11-28 本番 `82c1c75e228b`)· JDK 17 対 21 の退行点検(docs/75 §6)· `ops/60` の初期ヒープ表示。
