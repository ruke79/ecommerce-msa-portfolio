# 124. 警報ランブック — 鳴ったら何をするか

警報を受けた人が**最初に開く一箇所**。しきい値の決め方は [docs/99](99-alert-thresholds.md)、SLO とエラーバジェットは [docs/91](91-slo-and-capacity.md)、通知設定は [docs/22](22-alerting-and-backup-automation.md)、復旧手順は [docs/15](15-backup-and-dr.md)、デプロイと戻しは [docs/85](85-release-deploy-runbook.md) · [docs/96](96-ops-scripts-by-scenario.md) にある。このドキュメントは**その間**をつなぐ — 鳴った →(ここ)→ 直した。

対象: `observability/alert-rules.yml` の **80 件**(critical 27 · warning 53)と `observability/loki-rules/`。規則を足す · 変えるときはこのドキュメントの該当行も一緒に直す(§8)。

---

## 1. 深刻度の意味と応答目標

docs/99 §1-1 の原則 — **症状には人を起こし、原因にはチケットを切る** — を、この運用形態(1 人 · 単一ノード)に合わせた値。

| | critical (27) | warning (53) |
|---|---|---|
| 意味 | 客が感じている、または金 · データが懸かっている | 原因側の信号。今は客に影響がない |
| 通知 | 専用 Discord チャンネル、30 分ごとに再送 | 通常チャンネル、4 時間ごと |
| 認知目標 | 起きていれば **15 分**、就寝中は**起きて最初の仕事** | その日のうち |
| 緩和目標 | **1 時間**以内に客への影響を止める(原因解決は後) | 定めない |
| 就寝中 | 下の**夜間例外**の 4 件だけ起きて見る | 見ない |

**夜間例外** — 1 時間遅れると取り返しがつかないもの:

- `PostgresWalArchivingFailing` — ディスクが埋まれば DB が止まり、PITR の区間も切れる。
- `PaymentDisputeOpened` — 証憑の期限がある(出荷を止めるかを先に決める)。
- `OrderDuplicatePayment` · `OrderPaymentForInactiveOrder` — 客の金が誤って動いている。

1 人運用なので当番表はない。**だからこそ**就寝中の基準を書いておく — 基準がなければ結局すべて朝に見ることになり、上の 4 件が遅れる。

---

## 2. 最初の 10 分 — すべての警報に共通

警報の名前を見る**前に**この 4 つをやる。時間の損失はたいてい原因追跡を急いで生まれる。

### ① 客が感じているか

- Grafana ダッシュボード **`ecommerce-msa SLO`**(docs/91 §2-8) — バーンレートと p99。
- `SiteProbeDown` · `SearchCanaryDown` が**一緒に**鳴ったか → 外から開けないという意味。サービス側の指標が無事でも、トンネル · Cloudflare · ゲートウェイ · frontend を先に見る。
- 誰も感じない警報(バックアップ · パーティション · トレース)は ② を飛ばして §4 へ。

### ② 今デプロイしたか

```bash
kubectl -n ecommerce get deploy -o wide          # イメージタグ
kubectl -n ecommerce rollout history deploy/<サービス>
```

デプロイから 10 分以内なら、**原因を探す前に戻す。**

```bash
./ops/28-deploy.sh prod --rollback               # 直前の成功バージョン
```

⚠️ `--rollback` は**イメージだけ**を戻す。マイグレーションは戻らない(docs/85 — `ROLLBACK-UNSAFE` 宣言のあるリリースは自動復帰が切られている)。スキーマが変わったデプロイなら、戻す前に docs/15 DR-4 を見る。

### ③ 範囲を絞る

| 症状 | 見る場所 |
|---|---|
| 一つのサービスだけ | `kubectl -n ecommerce logs deploy/<サービス> --since=15m`、そのサービスの p99 |
| 複数のサービスが同時 | ノード · 共用依存(PostgreSQL · Redis · Kafka)。`kubectl top nodes`、`kubectl -n ecommerce get pods` の再起動回数 |
| 外からだけ | cloudflared · gateway · 証明書。`probe_http_status_code` |
| 指標がそもそも無い | §6 |

### ④ 記録を始める

直してから書くと時刻がずれる。一行ずつメモ: **いつ / 何を見て / 何をして / どうなったか**。書式は §7。

---

## 3. デプロイ · 保守中のミュート

docs/99 §1-5 の「デプロイ中はミュート」を実際に掛ける方法。**ミュートを掛けないと 2 ヶ月で人が警報を無視するようになる** — 警報体系が死ぬ最もよくある経路だ。

Alertmanager は運用ノードの `127.0.0.1:9093` にしか開いていない(運用者専用)。先にトンネルを開く。

```bash
ssh -L 9093:127.0.0.1:9093 <運用ノード>
```

デプロイ枠 30 分のミュート — 客が感じるもの(SLO · 探針 · 5xx)は**ミュートから外す**:

```bash
curl -s -X POST http://127.0.0.1:9093/api/v2/silences -H 'Content-Type: application/json' -d '{
  "matchers": [{"name":"severity","value":"warning","isRegex":false,"isEqual":true}],
  "startsAt": "'"$(date -u +%FT%TZ)"'",
  "endsAt":   "'"$(date -u -d '+30 min' +%FT%TZ)"'",
  "createdBy": "deploy",
  "comment": "リリース <バージョン> のデプロイ枠"
}'
```

確認と早期解除:

```bash
curl -s http://127.0.0.1:9093/api/v2/silences | jq '.[] | select(.status.state=="active") | {id, comment, endsAt}'
curl -s -X DELETE http://127.0.0.1:9093/api/v2/silence/<id>
```

規則は 2 つ:

- **終了時刻を必ず入れる**(`endsAt`)。終わりのないミュートは忘れられる。
- デプロイが終わったら**待たずに消す**。残ったミュートは次の事故を隠す。

---

## 4. critical 27 — 警報ごとの手順

各節は 4 行: **意味 · 確認 · 対応 · 終わった条件**。警報の `description` にすでに書いてあることは繰り返さず、判断が分かれるところだけを書く。

### サービスが落ちた

#### ServiceDown

- **意味** — そのサービスのインスタンスが一つも 2 分間応答しない。客はその機能を使えない。
- **確認** — `kubectl -n ecommerce get pods -l app=<サービス>` の状態 · 再起動回数 → `kubectl -n ecommerce logs deploy/<サービス> --previous --tail=100`(落ちる直前のログ)。
- **対応** — 起動失敗(設定 · 秘密 · マイグレーション)ならログの最初の例外を直す。デプロイ直後なら §2-② の戻し。`OOMKilled` ならメモリ上限と `JvmHeapNearLimit` の履歴を一緒に見る。
- **終わった条件** — Pod が Ready、`./ops/06-smoke-test.sh` が通る、警報の解消通知。

#### ServiceMetricsMissing

- **意味** — 指標が**一つも**入ってこない。サービスが無事でも**他の警報がすべて黙る**(§6)。
- **確認** — `description` の 2 つ: metrics-agent の Pod とそのログ(remote write エラー)、ノードの Prometheus が `--web.enable-remote-write-receiver` で起動しているか(docs/63 §5)。`./ops/05-check-observability.sh`。
- **対応** — 収集経路を直す。直るまでは**警報を信じず**、スモークと探針で直接見る。
- **終わった条件** — `up{job="spring-actuator"}` が再び見える。

### 客が感じている

#### High5xxRate

- **意味** — 一つのサービスの 5xx が 5 分平均で 5% を超えた。
- **確認** — Jaeger でそのサービスの失敗トレース → 依存(DB · Redis · 他サービス · 外部プロバイダ)のどこで切れているか。`CircuitBreakerOpen` · `UpstreamCircuitOpen` が一緒なら下流が原因。
- **対応** — デプロイ直後なら戻す。下流が原因ならその警報へ移る。外部プロバイダなら §5 の `UpstreamCircuitOpen`。
- **終わった条件** — 比率が 5 分窓で 1% を下回る。

#### SiteProbeDown

- **意味** — 外からそのアドレスが 3 分連続で開けない。**サービス側の指標が無事でも客は入れない。**
- **確認** — まず `probe_http_status_code` でコード。ノードで `docker ps` の cloudflared、`kubectl -n ecommerce get pods -l app=gateway-server` · `-l app=frontend`。403 · チャレンジなら Cloudflare のボット遮断設定。
- **対応** — トンネルが落ちていれば再起動(docs/31)。証明書の期限切れなら `./ops/07-issue-certificates.sh` 系。ゲートウェイならその Pod。
- **終わった条件** — `probe_success` が 1、ブラウザで実際に一度開く。

#### SearchCanaryDown

- **意味** — 同じ検索が 3 分連続で失敗(200 · JSON · 結果 1 件以上 · タイムアウトでない)。バーンレート警報より**約 7 分早い**。
- **確認** — `SiteProbeDown` も一緒ならトンネル · ゲートウェイから(そちらが上位の原因)。catalog ログの「検索時間切れ」 · 「隔壁」、ES の状態。
- **対応** — ES 側なら `CatalogSearchEsFallback` も併せて見る(フォールバックで回っていれば客は遅いが開ける)。フォールバックも駄目なら catalog を再起動。
- **終わった条件** — カナリア復旧 + 人が検索を一度。

#### SloErrorBudgetBurnFast · SloLatencyBudgetBurnFast
<a id="sloerrorbudgetburnfast"></a><a id="slolatencybudgetburnfast"></a>

- **意味** — 14 日のバジェットの 4% を 1 時間で使う速さ。1h と 5m の窓が両方超えている = **今も続いている問題**。
- **確認** — どの SLO か(`catalog-browse` · `catalog-search` · `order-create` · `gateway` · `site-probe` · `search-canary`)→ 同じ時間帯の `High5xxRate` · `HighP99Latency` · 探針。
- **対応** — デプロイ直後なら戻しが**先**。そうでなければ症状の警報をたどる。この警報自体に直すものはない — 指す先へ行く。
- **終わった条件** — 5m 窓が先に下がり、1h 窓は遅れて追ってくる(待つ)。

#### SloErrorBudgetExhausted

- **意味** — 14 日のバジェットを使い切った。**ポリシーが発動する**(docs/91 §2-4): 機能デプロイを止め、安定化の修正だけ。
- **確認** — 過去 14 日のどの事象がバジェットを食ったか(ダッシュボードの消費区間)。
- **対応** — デプロイを止めること自体が対応。繰り返すなら docs/89 段階 1(データ層をノードの外へ)を前倒しする根拠に使う。
- **終わった条件** — 窓が過ぎてバジェットが回復するまで。急いで消さない。

### 金が懸かっている

> 下の 7 件は**コードで自動復旧しない。**人がプロバイダのコンソールで処理して初めて終わる。処理の前に §7 の記録を先に開く(金銭処理は記録が残らなければならない)。

#### OrderPaymentForInactiveOrder

- **意味** — 客は払ったのに、受ける注文がキャンセル · 返金済みか存在しない。設計上起きないはずのケース。
- **確認** — order ログ `결제를 받을 수 없는 주문` の orderId → プロバイダのコンソールでその決済。
- **対応** — **返金**。そしてなぜ注文が非アクティブだったか(キャンセル経路 · タイミング)を事後記録に残す。
- **終わった条件** — 返金の確認 + 客への案内。

#### OrderCancelForPaidOrder

- **意味** — 入金済みの注文に**決済キャンセル**応答が届いた。上の鏡である(あちらは受ける注文がないのに入金された)。order は数えるだけで注文を畳まない — 畳むと売上から静かに抜け、在庫 · クーポンはそのまま残る。
- **確認** — order ログ `결제 취소가 이미 결제된 주문` の orderId · status → プロバイダのコンソールでその決済の現在の状態。
- **対応** — コンソールで本当にキャンセル · 返金済みなら**管理画面で返金として処理する**(在庫 · クーポンの補償はその道を通る)。コンソールが正常ならキャンセル応答の側を疑い(再配信 · プロバイダの重複通知)、注文には触れない。
- **終わった条件** — 注文の状態とコンソールの決済状態が一致する。

#### OrderDuplicatePayment

- **意味** — すでに決済された注文に 2 回目の決済が付いた。
- **確認** — order ログ `이중 결제` に 2 つの決済参照が**両方**ある。
- **対応** — **2 回目**の決済をコンソールで返金。1 回目は触らない。
- **終わった条件** — 返金の確認。同じ注文で繰り返すなら、決済開始のロック(注文ごとに決済画面 1 つ)を疑う。

#### OrderPaymentUnconfirmed

- **意味** — 決済は記録されたのに 10 分以上、注文は決済前のまま。**客は払い、注文は見えない。**
- **確認** — order ログ `결제 대사` の orderId → ① `orders.payment_outbox_event` の `payment-request` 行の状態 ② pay-service のログ ③ `payment.DLT`。
- **対応** — アウトボックス行が FAILED なら `OrderOutboxRowFailed` の手順。DLT にあれば元のトピックへ再送(`ops/56-dlt-replay.sh`)。pay が受け取れていなければ pay 側のログ。
- **終わった条件** — その注文が決済完了に変わる。10 分以上直らないなら客への案内が先。

#### PaymentDisputeOpened

- **意味** — チャージバックの紛争が開いた。**期限がある**(夜間例外)。
- **確認** — order ログ `PayPal 분쟁` のキャプチャ id → 注文 · 配送の状態。
- **対応** — ① 出荷を止めるかを先に決める(まだ送っていなければ止める) ② プロバイダのコンソールで期限内に証憑を提出。
- **終わった条件** — コンソールで提出完了。結果は後から来る。

#### StockShortageRefundNotAutomatic

- **意味** — 在庫不足分を自動返金できなかった。銀行振込(送金が必要)か、注文が見つからなかった。
- **確認** — order ログ `수동 환불 필요` / `수동 확인 필요`(docs/53)。
- **対応** — 送金または手動返金。`unknown_order` ならなぜ見つからなかったかの方が重要 — 事後記録へ。
- **終わった条件** — 返金 · 送金の完了 + 客への案内。


#### LedgerUnbalanced

- **意味** — 決済元帳に借方 ≠ 貸方の取引 · 行のない取引がある。V31 のトリガーが防ぐことなので、**誰かがトリガーを切って(レプリケーションロール · 復元ツール)入れた** — 客のお金はそのままだが、帳簿を信じられない。
- **確認** — order ログ `원장 균형 점검` → 管理者 API `GET /api/order/admin/ledger/reconcile`(管理者トークン)の `balance`。最近の復元 · 手で入れた SQL があったか。
- **対応** — 元帳は直さない · 消さない(ガード B-125)。不均衡な取引は反対仕訳も不均衡なのでトリガーが拒否する — 足りない側だけを埋める仕訳を `ops/sql/ledger/post.sql` で(プレビュー → 適用)。手順 · 相手勘定は **[docs/129 §2](129-ledger-runbook.md)**。
- **終わった条件** — 次の照合(毎日 · または order 再起動の 5 分後)で 0。

#### LedgerReconcileMismatch

- **意味** — 注文表のお金(`total − refunded_amount`、配送完了なら前受金 0)と元帳のその注文の残高が違う。元帳を通らずに注文表だけが変わったお金の経路があるということ。
- **確認** — order ログ `원장 대사` の orderId · 金額(先頭 20 件)→ `GET /api/order/admin/ledger/orders/<id>` でその注文の仕訳 → プロバイダのコンソールの実際の返金 · 決済。
- **対応** — プロバイダ側が真実(判定表 · SQL は **[docs/129 §2](129-ledger-runbook.md)**)。元帳が誤りなら反対仕訳(`ops/sql/ledger/reverse.sql`)で、注文表が誤りならその経路を直す(B-125 のお金の経路の一覧に漏れたメソッドがないか)。客のお金が実際に少なく · 多く戻ったなら §4 の返金手順が先。
- **終わった条件** — 次の照合で 0、原因の経路を事後記録に。

### メッセージが消えた

#### KafkaDeadLetterPublished

- **意味** — 再試行で処理できなかったメッセージが DLT へ行った。**トピックごとに意味が違う。**
- **確認** — まず `topic` ラベル。`product-update` なら決済済み注文の**在庫差し引きが抜けている可能性**がある。`cart-empty` · `coupon-rollback` · `order` · `payment` もそれぞれ結果が違う。
- **対応** — 原因を直した**後に**再送する(`ops/56-dlt-replay.sh`)。直す前に再送すればまた DLT へ行く。再送はそのトピックの**すべてのグループ**がもう一度受け取る — トピックごとに戻してよいか · 戻さないなら何を手で合わせるかは **[docs/131 §2](131-kafka-message-runbook.md)**(`search-performed` は戻さない · `payment` はすでに返金済みの注文で誤警報)。
- **終わった条件** — DLT が空になり、そのトピックが意味する状態(在庫 · カート · クーポン)が合っている。

#### OrderOutboxRowFailed · PayOutboxRowFailed
<a id="orderoutboxrowfailed"></a><a id="payoutboxrowfailed"></a>

- **意味** — アウトボックス行を送れず**その行だけ** FAILED にした。そのメッセージは出ていない — 決済要求 · 注文ステータス · 在庫差し引き · カートを空にする のいずれか(`type` ラベル)。
- **確認** — ログ `아웃박스 행을 보낼 수 없다`(pay は `결제 응답 아웃박스 행을 보낼 수 없다`)の行 id → `orders.payment_outbox_event` · `pay.order_outbox_event`。
- **対応** — ローリングデプロイ中に古い Pod が知らない型に出会った場合(最も多い)、デプロイ完了後にその行を `STARTED` へ戻す(docs/85 の復旧クエリ)。壊れたペイロードなら手で合わせる。
- **終わった条件** — FAILED 行が 0、その注文の状態が合っている。

#### SagaProjectionHalted

- **意味** — 知らないスキーマのレコードで処理スレッドが止まった。サガ照会が更新されない(**注文自体は無事** — 読みモデルだけ)。
- **確認** — ローリングデプロイ中なら数分で新しい Pod が引き継ぐ。10 分を超えるならデプロイではなく**スキーマ進化の規則違反**(docs/55 §4·§5)。ログにトピック · パーティション · オフセット。**すべての Pod が同じレコードで止まり、自分では戻らない**(ラボ 2026-12-22)。
- **対応** — いちばん良いのは saga-projection をそのスキーマを知るイメージでデプロイすること(失うものなし)。待てないならそのオフセット 1 つを飛ばす — 手順は **[docs/131 §3](131-kafka-message-runbook.md)**(グループが `Empty` ならオフセットを動かして再起動、ラボ 34 秒)。アプリケーションリセットで畳み直さない(7 日より古い状態が消える、docs/131 §4)。
- **終わった条件** — 処理再開 + サガ照会が最新。

### 土台が揺れている

#### KafkaUnreachable

- **意味** — すべてのサービスのコンシューマー fetch が 2 分以上 0 — ブローカーがないか届かない。アウトボックスの行は積もってから出るので**失いはしない**が、その間サガ(決済 · 配送 · 在庫)が止まり、直接送るメッセージ(メール · セキュリティ通知)は失敗する。
- **確認** — `kubectl -n kafka get pod -o wide` · その Pod のイベント · ログ(OOM · ディスク · ノード)。たった今 Kafka をわざと止めたなら(ゲームデー `kafka-pause` · 整備)その時間だけ想定どおり。アウトボックス未送信の行数が増えているか(docs/67 `kafka-pause` のクエリ)。
- **対応** — ブローカーを生かす(`kubectl -n kafka rollout status deploy/kafka` · ノード · ディスク)。戻ればアウトボックスが自分で空にする(実習 P0: 300 秒停止の後 約 42 秒、docs/126 §5-1)。直接送ったメッセージの失敗はログで探し、必要なものだけ送り直す。
- **終わった条件** — fetch の回復 · アウトボックス未送信が開始前の水準 · FAILED 0 · コンシューマー遅延 0。繰り返すなら docs/126(ブローカー 3 台)を前倒しする根拠。

#### KafkaPartitionBelowMinIsr

- **意味** — ブローカー 3 台(docs/126)で ISR が 2(min.insync.replicas)未満のパーティションがある — そのトピックの `acks=all` 書き込みが `NOT_ENOUGH_REPLICAS` で拒否される。アウトボックス経由は溜まってから出るが、直接送るメッセージは失敗する。
- **確認** — `./ops/78-kafka-ha.sh status`(Pod · ブローカー · ISR 不足のパーティション)。ブローカー 2 台が同時に落ちたか(ノード · ディスク · OOM)、そのトピックだけ RF 1 か(`kafka-topics --describe --topic <トピック>` — `ops/02` が RF 不足を知らせる)。
- **対応** — ブローカーを戻す(`kubectl -n kafka get pod -l ecommerce.io/infra=kafka-ha -o wide` · そのノード)。RF 1 のトピックなら RF 3 で作り直すか再配置する(min ISR を 1 に下げるのは最後 — 失いうるという意味だ)。`unclean.leader.election` は有効にしない。
- **終わった条件** — 警報が消える · `KafkaPartitionUnderReplicated` も消える · アウトボックス未送信行が開始前の水準。

#### PostgresWalArchivingFailing

- **意味** — `archive_command` が失敗中。**2 つが同時に悪くなる** — pg_wal が溜まってディスクが埋まれば DB が止まり、PITR の復旧区間が切れる。夜間例外。
- **確認** — まずディスクの空き(`df -h`)、次に archive 失敗の理由(権限 · 宛先パス · 保管マシンへの接続)。コマンド(🕰️ 2026-12-23 追記):
  ```bash
  PSQL="kubectl -n postgres exec deploy/postgres -c postgres -- psql -X -U postgres -At"   # 昇格後なら deploy/postgres-standby
  $PSQL -c "select failed_count, last_failed_wal, last_failed_time from pg_stat_archiver"
  $PSQL -c "select pg_size_pretty(sum(size)) from pg_ls_waldir()"
  kubectl -n postgres logs deploy/postgres -c postgres --since=30m | grep -i 'archive command failed' | tail -3   # 失敗の理由
  ./ops/29-enable-pitr-in-cluster.sh                                  # 点検だけ — 保管パスに PVC が付いているか · 整理 CronJob が同じ PVC を見ているか
  ```
  よくある原因三つ: **昇格後**、保管 PVC が旧主にだけ付いている(docs/130 §1-1) · 整理 CronJob が別の PVC を見ていて保管 PVC が満杯(`ACTION=prune ./ops/29…`, 2026-12-08) · 保管 PVC 自体がない。
- **対応** — アーカイブ先を直す。ディスクが逼迫していれば空ける方が**先**(古いバックアップ · ログ)。`pg_wal` がディスクを埋める寸前なら、保管を一時的に止める道(PITR の鎖が切れる代償)が **[docs/130 §1-1](130-postgres-ha-runbook.md)** の ⓐ — 実習で 1,952MB → 96MB。直したあとは新しい base backup(`ops/08` またはバックアップ CronJob)で鎖を始め直す。
- **終わった条件** — `pg_stat_archiver` の失敗数がこれ以上増えない + ディスクの空きが回復。

#### PostgresBackupStale

- **意味** — 48 時間以上バックアップ成功の記録がない。C1(金銭)データの RPO 目標が崩れている状態。
- **確認** — `kubectl -n ecommerce get cronjob` とそのジョブのログ(docs/15 §2、docs/22 §3)。⚠️ `kubectl apply` だけではマニフェストの `suspend: true` で再び止まる — `ACTION=cronjobs ./ops/29-enable-pitr-in-cluster.sh` でのみ適用する。
- **対応** — ジョブを直し、**待たずに一度回す**。成功を目で見る。
- **終わった条件** — 新しいバックアップファイル + 指標の更新。四半期ごとに `./ops/09-restore-drill.sh` で復元まで確認。

#### RestoreDrillStale

- **意味** — 週次の復元訓練(`restore-drill`、月 05:00 UTC)が 8 日以上通っていない。バックアップファイルはあっても**復元できるかは誰も知らない**(2026-12-23 追加 — それ以前は訓練が失敗しても Job が Failed で残るだけだった)。
- **確認** — `kubectl -n ecommerce get cronjob restore-drill`(SUSPEND が True なら止まっている — 有効にするのは `ACTION=cronjobs ./ops/29-enable-pitr-in-cluster.sh`) · `kubectl -n ecommerce get pods -l app=restore-drill` · 失敗ポッドのログ(`kubectl -n ecommerce logs <そのポッド>` — 失敗ポッドは原因を見るために残す)。
- **対応** — ログ最後の `>>>` 行が止まったところ: 「バックアップディレクトリがありません」(バックアップ PVC · バックアップ自体 — `PostgresBackupStale` も見る) · 「テーブルがありません」(空のバックアップ — バックアップから) · 起動失敗(メモリ · ディスク)。直したら待たずに一回: `kubectl -n ecommerce create job --from=cronjob/restore-drill restore-drill-manual-$(date +%s)`。
- **終わった条件** — ログの最後に「복원 훈련 통과」(復元訓練通過) · 指標 `ecommerce_restore_drill_last_success_timestamp` の更新 · 警報が消える。定期点検の暦は [docs/135](135-ops-hygiene-calendar.md)。

#### PgStandbySlotLost

- **意味** — WAL の上限を超えてスロットが捨てられた。スタンバイはもう追いつけず、**今レプリカがない**。
- **確認** — なぜ遅れたか(スタンバイ停止 · ネットワーク · ディスク)。
- **対応** — `./ops/65-pg-standby.sh remove` → `prepare` → `apply` で取り直す。
- **終わった条件** — ストリーミング再開(`PgStandbyNotStreaming` の解消)。

#### OutboxPartitionMissingNextMonth

- **意味** — 翌月のパーティションがない。月が変わるとすべてのアウトボックス行が DEFAULT へ行く。
- **確認** — ジョブがなぜ作れなかったか — DB 権限 · 接続(`OutboxPartitionJobStale` と併せて見る)。ジョブは order · pay · cart · user · delivery の中で回る(起動 30 秒後、その後 6 時間ごと)。🕰️ 2026-12-23 追記:
  ```bash
  kubectl -n ecommerce logs deploy/<サービス> --since=7h | grep -E 'OutboxPartition(Maintainer|Job)' | tail -5
  #   正常(ログは韓国語): "아웃박스 파티션 점검. table=orders.payment_outbox_event, 미리 만든 달=3, 생성=[], DEFAULT 행=0"
  ```
- **対応** — 原因を先に直す。それから待たずに**そのサービスを再起動**する(`kubectl -n ecommerce rollout restart deploy/<サービス>`) — 30 秒後にジョブが回り、DEFAULT に入ったその月の行を新しいパーティションへ移して付ける(一つのトランザクション、レプリカが複数でも一回 — advisory lock)。上のログの `생성=[…]`(作成)にその月が見えればよい。
- **終わった条件** — `outbox_partition_months_ahead` ≥ 1、`OutboxRowsLandingInDefaultPartition` が出ない。

#### AlertDeliveryFailing

- **意味** — 警報を Discord へ送れていない。**これが鳴ること自体が幸運だ** — もっと悪くなれば何の音もしなくなる(§6)。
- **確認** — `docker logs alertmanager 2>&1 | grep 'Notify for alerts failed' | tail -3`。
- **対応** — アドレスファイル(`observability/secrets/webhook-url-*`)が無い · 権限(uid 65534)が違う · Webhook が消された、のいずれか。直した後 `sudo ./ops/17-configure-alert-receivers.sh MODE=test` で**到達まで**確認(docs/22 §1)。
- **終わった条件** — テストメッセージがチャンネルに見える。

---

## 5. warning 53 — グループごとの要旨

warning は**チケット**。その日のうちに見て、客への影響が見えたら critical として扱う。

| グループ | 警報 | 要旨 |
|---|---|---|
| `service-availability` | ServiceInstanceDown · CircuitBreakerOpen | Pod 一つだけ · サーキット一つだけ。他のインスタンスが受けている。繰り返すなら原因(OOM · プローブ)を見る |
| `request-health` | HighP99Latency | 遅くなった。トレースでどの区間か — DB · 外部呼び出し · GC |
| `jvm-health` | JvmHeapNearLimit · JvmGcOverheadHigh · JvmHeapAfterGcHigh | メモリ。docs/92 の測定シナリオと `ops/60-jvm-facts.sh` · `ops/61-gc-baseline.sh` |
| `stock-shortage`(決済 · 注文) | StockShortageOccurred · OrderStockHoldUnavailable · ExternalRefundNeedsReview · UpstreamCircuitOpen · CouponDoubleUse · DeliveryStatusPublishFailed | 金が懸かるものは §4 に上げてある。ここに残るのは**人が金額 · 品目を合わせる**もの — ログの orderId で注文を探し差額を決める |
| `stock-shortage`(検索) | CatalogSearchIndexFailing · IndexStalled · EsFallback · TimedOut | フォールバックで回れば客は遅いが開ける。ES の状態とインデックスジョブ |
| `stock-shortage`(チャット) | ChatMessagePublishFailed · ChatFanoutPublishFailed | Kafka へ送れなかったメッセージは保存 · 配信されていない · Redis ファンアウトの失敗は保存済みで、他の Pod の購読者だけがリアルタイムを逃した。chat-service のログ「채팅 메시지 발행 실패」 · 「STOMP 팬아웃 발행 실패」 → ブローカー · Redis の状態 |
| `auth-security` | RefreshTokenReuseDetected · GatewaySessionCutoffSkipped | トークンが複製されたという意味。ファミリーは既に切断済み(docs/68)。**1 件でも**人が見る · ゲートウェイがログイン解除の確認をスキップした(Redis に届かない — その間は解除済みアクセストークンが期限まで通る)。ゲートウェイのログの result · 共用 Redis |
| `saga-projection` | SagaProjectionSkippedRecords | 飛ばしたレコード。読みモデルだけに影響 |
| `outbox-health` | PublishLagging · BacklogMetricsMissing · PartitionRunwayShort · RetentionStalled · JobStale · MetricsMissing · RowsLandingInDefaultPartition | アウトボックスが滞る · パーティション運用が止まった。月が変わる前に処理する |
| `tracing-pipeline` | OtelCollectorDown · TraceExportToJaegerFailing · TracesRefusedByCollector · TailSamplingDroppedTooEarly | **観測だけ**への影響 — サービスは無事というのが設計の前提(ゲームデーの `collector-down` シナリオ、docs/67 §3.5) |
| `backup-health` | PostgresBackupMetricMissing · MongoBackupStale · MongoBackupEmpty | バックアップ側。Mongo は Atlas(`chat`) |
| `postgres-standby` | MetricsStale · NotStreaming · ReplayLagging · SlotRetainingWal | レプリケーション。`SlotRetainingWal` を放置すると `PgStandbySlotLost`(critical)になる — **ここで処理する** |
| `slo` | BurnSlow 2 件 · BudgetHalfSpent | 遅い消費。`HalfSpent` はポリシー上**大きなデプロイを延期する**信号(docs/91 §2-4) |
| `kafka-consumer` | KafkaConsumerLagHigh · KafkaPartitionUnderReplicated · KafkaBrokerMissing | コンシューマ遅延(docs/91 §3) · 3 台の複製不足(10 分) · ブローカーが 3 台未満(5 分) — `ops/78 status`(docs/126) |
| `daily-load` | Missing · Aborted · Regression | 毎日の負荷試験(docs/106)。`Regression` は性能回帰の早期信号 |
| `log-storm` | LogStormSuppressed | ロガー一つが毎秒の上限を超えて出し、超えた行を捨てた(他のロガー · サービスはそのまま)。Loki で `{service="…"} \|= "로그 폭주"` からロガーを探し、繰り返す例外 · ループを直す(docs/51 §4j) |
| `cache-tier` | CacheShardEvictFailures | 消せなかったキャッシュが寿命まで残る — **客に古い価格 · 在庫が見える可能性**。`./ops/76-cache-shards.sh status` → `flush`(docs/120 §6 · §12-3) |
| `redis-ha` | RedisMasterChanged · RedisReplicaDown · RedisSentinelQuorumLost | 共用 Redis の Sentinel(docs/119)。主が変わった → 古い主がなぜ止まったか · 主が状態ノードなら整備前に `ops/75 failback` · レプリカがない(主を失うと行き先がない) · Sentinel が二つ未満(自動切り替えできない) — `./ops/75-redis-sentinel.sh status` |
| `ledger` | LedgerEntriesMissing · LedgerReconcileStale | お金が動いたのに元帳がない — デプロイ後の埋め戻し前なら**埋め戻しをせよ**という意味([docs/129 §1](129-ledger-runbook.md))、埋めた後も残ればプロバイダが空の注文 · 元帳を呼ばないお金の経路。照合が 26 時間止まった — 上の三つが最後の値に留まる(ログ `원장 대사 실패`) |

---

## 6. 警報が静かなとき — 最も危ない状態

警報が鳴らないことと、問題がないことは違う。**「無い」ことを知らせる警報**がこのシステムの最後の防衛線だ。

| 警報 | これが出たら |
|---|---|
| `AlertDeliveryFailing` | 警報がチャンネルへ届かない |
| `ServiceMetricsMissing` | 指標が一つも無い → ほぼすべての警報が黙る |
| `PostgresBackupMetricMissing` · `OutboxBacklogMetricsMissing` · `OutboxPartitionMetricsMissing` · `PgStandbyMetricsStale` | その領域の警報が目を失う |

ところが**これらが届かないときは、これらも来ない。**だから人が定期的に直接見る:

```bash
sudo ./ops/17-configure-alert-receivers.sh MODE=test   # 到達確認(週 1 回)
./ops/05-check-observability.sh                        # 収集経路
```

docs/22 が記録した事故がまさにこれだ — **「設定されているように見える未設定」**で、警報がどこにも行っていなかった。

---

## 7. 事後記録 — 短く

critical が鳴ったら、直した後に 10 行を残す。書式はこの 6 行で足りる。

```
## YYYY-MM-DD <一行の題>
- 警報: <名前>(critical/warning)、最初に鳴った時刻 / 解消時刻
- 客への影響: <何が何分使えなかったか / 金が懸かったなら金額と件数>
- 原因: <一段落>
- 対応: <そのときやったこと>
- 再発防止: <コード · 設定 · ドキュメントの何を直したか — 直していなければ「なし」と書く>
```

置き場所: 事象は [docs/62 技術事例集](62-engineering-casebook.md)(欠陥と教訓)、運用の履歴は [docs/115 作業記録](115-work-log-archive.md)。**再発防止が「なし」の記録が溜まったら**、その警報はしきい値を直すか消す時期だ(§8)。

---

## 8. このドキュメントの直し方

- **警報を足したら**このドキュメントに行を足す。critical なら §4 に 4 行(意味 · 確認 · 対応 · 終わった条件)、warning なら §5 の表に 1 行。`runbook_url` の注釈も一緒に付ける。
- **月 1 回の衛生点検**(docs/99 §6) — 先月鳴った警報の一覧を見て、**対応せずに過ぎたもの**はしきい値を直すか消す。結果を docs/115 に 1 行で。
- critical 27 件は**すべて** promtool 単体テスト(`observability/tests/`)とこのドキュメントの居場所を持つ — ガード `SloRulesTest.everyCriticalAlertHasATestAndARunbook` が 3 つ(テスト · `runbook_url` · アンカー)をまとめて守る。critical を足すときはその 3 つを同じコミットに入れる。鳴るべきときに鳴るかは、このドキュメントより先だ。
- warning 53 件のうち 21 件(2026-12-16 の数え)はまだ promtool テストが無い — 客が感じる側から付ける(ガードは critical だけを強制する)。
