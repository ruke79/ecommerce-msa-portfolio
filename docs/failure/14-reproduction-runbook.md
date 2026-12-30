# 障害 14. 再現ランブック — シナリオを自分の手でもう一度起こす

> 作成日: 2026-12-27 · 状態: 📘 ランブック — **1 段階(PC)はこの日すべてのコマンドを走らせて確認** · 2 段階(実習クラスター)は記録された再現の手順をまとめたもの(この日にもう一度走らせてはいない)
>
> 関連: [01 障害の全体一覧](01-failure-catalog.md) · [02 テスト計画](02-recovery-test-plan.md) · [03 OWASP 対応表](03-owasp-mapping.md) · シナリオ F-04 ~ F-13 · AWS 検証クラスターで: [16](16-aws-verify-reproduction.md)

F-04 ~ F-13 は **何が起きて、どう直したか** を書く。この文書はそれを **読む人が自分の手でもう一度起こす方法** だ。シナリオごとに、どこで(PC · 実習クラスター) · どのコマンドで · 何が見えれば再現できたのか · どう元に戻すのかを書く。

---

## 0. 読み方

### 0-1. 再現の三つの段階

| 段階 | どこで | 必要なもの | 壊れるもの | この文書 |
|---|---|---|---|---|
| **1 — PC** | リポジトリを取得した任意のマシン | JDK 21 · Docker | なし(テストが起動したコンテナだけ) | §2 · §3 — **誰でもそのままできる** |
| **2 — 実習クラスター** | 本番と同じマニフェストを載せた k3s | 複数のノード · 実習データ | 実習クラスター | §4 — 手順と期待数値 |
| **3 — 本番** | — | — | 顧客 | §5 — **やらないこと** |

シナリオ 35 個のうち、1 段階でできるものが大部分だ。直した欠陥(🟧)は回帰テストがそのまま再現であり、そのテストを **元に戻して壊れるのを見ること**(§3)が欠陥そのものの再現だ。

### 0-2. 何を確認した文書か

| | 確認 |
|---|---|
| §2 のコマンド | 2026-12-27 にそのまま走らせた — コンテナなしのテスト 229 件(スキップ 15) · コンテナテスト 66 件 · 復元訓練 1 回、失敗 0 |
| §3 のミューテーションの例 | 同じ日に走らせた — 16 件中 6 件が失敗、元に戻した後は通過 |
| §4 の手順 | 記録された実習での再現(2026-10-22 ~ 12-25)で使った道具と順序。**この日にもう一度走らせてはいない** — 実習クラスターが止まっていた |
| §4 の「期待数値」 | その再現のときの実測値。同じ値が出るという保証ではなく **比べる基準** だ |

### 0-3. 安全装置

- 実習用の道具(`ops/53` · `ops/76 repro` · `ops/tools/pg-write-probe.sh` …)は、クラスターの `APP_PUBLIC_URL` が本番のアドレスであるか空であれば **自分で止まる。** この判定を迂回しない。
- ゲームデイの道具(`ops/43`)は `GAMEDAY_ENV` を必ず書かなければ走らず、ガイド付きは `production` で拒否する。
- 再現を始める前に `kubectl config current-context` を **声に出して読む。**
- 再現一つ = 注入一つ。二つを重ねない — 何が原因なのか分からなくなる。

---

## 1. 準備

### 1-1. PC(1 段階)

```bash
java -version            # 21
docker info | head -3    # デーモンが動いていなければならない — 止まっていれば: nohup dockerd &
export LANG=C.UTF-8 LC_ALL=C.UTF-8   # ロケールが空だと、スクリプトの出力を読むテストが壊れる
```

- コンテナが必要なテストは既定の実行から外れている。`-PcontainersOnly`(コンテナテストだけ)または `-PwithContainers`(両方)を付ける。
- 最初の実行は依存関係とイメージを取得するので長くかかる。リポジトリが `429`(リクエスト過多)で切れたら 1 分休んで同じコマンドをもう一度 — 取得したものは残っている。
- 結果は `<モジュール>/build/reports/tests/test/index.html`。

### 1-2. 実習クラスター(2 段階)

| 必要なもの | なぜ |
|---|---|
| ノード四つ以上(control-plane · db-node · data-node · state-node の役割ラベル) | ノードの喪失 · 分断の再現 |
| 本番と同じマニフェスト + 実習オーバーレイ | 本番と同じ形でなければ意味がない |
| デモアカウント(`ops/48`) · 商品(`ops/44`) | 負荷 · セッション |
| レート制限を外す(`./ops/53-load-k6.sh limits load`) | 外さないと負荷が準備段階で 429 で止まる |
| 観測スタック(Prometheus · Alertmanager · アラートの受信) | 「アラートが届いたか」が合格基準だ |
| ゲームデイの道具 | game-day ブランチの `ops/43-game-day.sh` · docs/67 |

終わったら必ず: `./ops/53-load-k6.sh limits default`。

### 1-3. 日誌

再現のたびに書く — これがなければ再現ではなく見物だ。

```
日付 · シナリオ id · クラスター(PC / 実習) · チェックアウトしたコミット
仮説:              (何が起きると信じているか)
注入:              (コマンド · 時刻 T0)
注入は有効だったか: (対象の準備状態 · 接続数 · 指標が実際に変わったか)
見たもの:          (時刻とともに)
アラート:          (名前 · 発火時刻 · チャンネルへの到着時刻 — なければ「なし」)
巻き戻し:          (コマンド · 正常復帰の時刻)
判定:              合格 / 不合格 / 無効
次に直すもの:
```

---

## 2. 1 段階 — PC で再現(テストで)

### 2-1. 一度に走らせる

**コンテナなしで**(約 3 分、229 件):

```bash
./gradlew --continue \
 :delivery-service:test --tests '*DeliveryControllerAuthorizationTest' --tests '*DeliveryOwnershipTest' \
 :order-service:test --tests '*OrderOwnershipTest' --tests '*KafkaPublisherWiringTest' --tests '*OrderStockShortageServiceTest' --tests '*RemainingUpstreamCircuitBreakerTest' \
 :coupon-service:test --tests '*CouponApplyOwnershipTest' \
 :cart-service:test --tests '*FeignTimeoutBindingTest' \
 :catalog-service:test --tests '*StockReservationServiceTest' --tests '*StockShortageOutboxTest' \
 :saga-projection:test --tests '*SagaDeserializationFailureTest' \
 :user-service:test --tests '*ReviewServiceTest' \
 :common:test --tests '*InternalEndpointGuardTest' --tests '*DependencyCheckGateTest' --tests '*SopsSecretsScriptTest' --tests '*K3sDatastoreScriptTest' --tests '*DltReplayScriptTest' --tests '*EnableBackupCronJobsTest' --tests '*GrpcUpstreamFailuresTest' --tests '*GrpcClientChannelsTest' --tests '*LedgerGuardTest' --tests '*ConfigurationGuardrailTest'
```

**コンテナで**(約 6 分 — そのうち 5 分がアラートルールのテスト、66 件):

```bash
./gradlew --continue -PcontainersOnly \
 :user-service:test --tests '*RefreshTokenRotationTest' --tests '*LoginAttemptServiceTest' --tests '*PendingTwoFactorTest' --tests '*TotpReplayGuardTest' --tests '*CurrentPasswordGuardTest' --tests '*LoginRiskGuardTest' \
 :common:test --tests '*RedisSentinelFailoverTest' --tests '*ShardedCacheRedisTest' --tests '*SloRulesPromtoolTest' \
 :order-service:test --tests '*PaymentOutboxClaimConcurrencyTest'
```

**復元訓練**(約 10 秒):

```bash
./ops/09-restore-drill.sh
```

### 2-2. シナリオ別 — 何が何を再現するか

| シナリオ | コマンド(上のまとまりからその行だけ) | 再現されるもの · 通過すれば確認されたこと | コンテナ |
|---|---|---|---|
| [F-A01-1](04-a01-access-control.md) 身元ヘッダー · IDOR | `:delivery-service:test --tests '*DeliveryControllerAuthorizationTest' --tests '*DeliveryOwnershipTest'` · `:order-service:test --tests '*OrderOwnershipTest'` · `:coupon-service:test --tests '*CouponApplyOwnershipTest'` | 他人の注文 · 配送 · クーポンを別のユーザー id で呼ぶと 404、管理者の経路を一般ユーザーで呼ぶと拒否 | — |
| [F-A01-2](04-a01-access-control.md) 内部 API | `:common:test --tests '*InternalEndpointGuardTest'` | 内部エンドポイントがすべて呼び出し元の検査を通る | — |
| [F-A02-1](05-a02-misconfiguration.md) 古い暗号文 | `:common:test --tests '*SopsSecretsScriptTest'` | クラスターにしかないキーがあれば適用を **拒否** する(`sops` · `age` がなければスキップ — インストールすれば実際の往復まで) | — |
| [F-A02-3](05-a02-misconfiguration.md) 適用されていない設定 | `:cart-service:test --tests '*FeignTimeoutBindingTest'` · `:common:test --tests '*ConfigurationGuardrailTest'` | タイムアウトが実際のクライアントに結び付く · 設定ガード全体 | — |
| [F-A02-4](05-a02-misconfiguration.md) 止まるバックアップ | `:common:test --tests '*EnableBackupCronJobsTest'` | バックアップ CronJob を有効にする道が `suspend` を元に戻さない | — |
| [F-A03-1](06-a03-supply-chain.md) 依存関係の CVE | `:common:test --tests '*DependencyCheckGateTest'` | 基準リストにない高い等級が出ればゲートが失敗する | — |
| [F-A06-2](09-a06-insecure-design.md) 在庫の競合 | `:catalog-service:test --tests '*StockReservationServiceTest' --tests '*StockShortageOutboxTest'` · `:order-service:test --tests '*OrderStockShortageServiceTest'` | 予約は全部か無か · 不足がアウトボックスに出て部分返金につながる | — |
| [F-A06-3](09-a06-insecure-design.md) 上限のないレスポンス | `:user-service:test --tests '*ReviewServiceTest'` | 古い経路は最新 100 件で切られる(メモリ超過そのものは §4-6) | — |
| [F-A06-4](09-a06-insecure-design.md) キャッシュとセッション | `-PcontainersOnly :common:test --tests '*ShardedCacheRedisTest'` | シャード数を変えるデプロイを三段階で行えば古い読み取り 0、一段階を飛ばすと **古い読み取りが出る**(テストの中で再現) | ✅ |
| [F-A07-1](10-a07-authentication.md) リフレッシュトークン | `-PcontainersOnly :user-service:test --tests '*RefreshTokenRotationTest'` | 実際の Redis に八つのスレッドが同時に更新 → 一つだけがローテーション · 再利用ならまとまり全体が切断 · 猶予 | ✅ |
| [F-A07-2](10-a07-authentication.md) 試行回数の競合 | `-PcontainersOnly :user-service:test --tests '*LoginAttemptServiceTest' --tests '*PendingTwoFactorTest' --tests '*TotpReplayGuardTest' --tests '*CurrentPasswordGuardTest' --tests '*LoginRiskGuardTest'` | 同時リクエストでも限度を超えられない | ✅ |
| [F-A08-1](11-a08-integrity.md) ポイズンメッセージ | `:saga-projection:test --tests '*SagaDeserializationFailureTest'` · `:common:test --tests '*DltReplayScriptTest'` | マーカーのない値はスキップし · 未知のスキーマフィンガープリントは **止まる** · 再処理の道具はバイトそのまま | — |
| [F-A08-3](11-a08-integrity.md) イベントの重複 | `-PcontainersOnly :order-service:test --tests '*PaymentOutboxClaimConcurrencyTest'` | 実際の PostgreSQL で二つのレプリカが同時にアウトボックスを読んでも、同じ行を二つが掴まない | ✅ |
| [F-A08-4](11-a08-integrity.md) 台帳 | `:common:test --tests '*LedgerGuardTest'` | 台帳のテーブルを書き換えたり消したりするコード · マイグレーションがない | — |
| [F-A09-2 · 3](12-a09-logging-alerting.md) アラート | `-PcontainersOnly :common:test --tests '*SloRulesPromtoolTest'` | 本番と同じ版の promtool で — 「この時系列がこう動けば、このアラートがこの時刻に鳴る」 | ✅ |
| [F-A10-2](13-a10-exceptional-conditions.md) Kafka の例外 | `:order-service:test --tests '*KafkaPublisherWiringTest'` · `:common:test --tests '*ConfigurationGuardrailTest'`(B-100) | 発行器がフレームワーク側の例外も一時的な失敗として捕まえる | — |
| [F-A10-3](13-a10-exceptional-conditions.md) Redis マスターの停止 | `-PcontainersOnly :common:test --tests '*RedisSentinelFailoverTest'` | コンテナでマスター · レプリカ · 監視を起動し、マスターを **止めた後** アプリのクライアントが新しいマスターに書き込むまで(約 4 秒) | ✅ |
| [F-A10-4](13-a10-exceptional-conditions.md) 下流の不能 | `:common:test --tests '*GrpcUpstreamFailuresTest' --tests '*GrpcClientChannelsTest'` · `:order-service:test --tests '*RemainingUpstreamCircuitBreakerTest'` | 下流の問題だけを失敗として数える · Pod が増えれば名前を解決し直して新しい Pod へ行く | — |
| [F-A10-5](13-a10-exceptional-conditions.md) クラスターストア | `:common:test --tests '*K3sDatastoreScriptTest'` | トークンがないか空のバックアップ · 壊れた DB は拒否する | — |
| [F-A10-6](13-a10-exceptional-conditions.md) データの削除 | `./ops/09-restore-drill.sh` | コンテナの PostgreSQL に 800 行 → ベースバックアップ → `DROP TABLE` → 消す直前の時刻へ復旧 → **800 / 800** | ✅ |

1 段階でできないもの: ノードの喪失 · ネットワーク分断 · 実際のブローカー停止中の注文 · 実際のメモリ超過 · デプロイの自動復帰 · アラートの **到着**。これらは §4。

---

## 3. 欠陥そのものを再現する — 直したものを元に戻してみる

§2 のテストが通過するのは「今は大丈夫だ」という意味だ。**欠陥が実在した** ことを見るには、直した行を元に戻し、同じテストが失敗するのを見る。

### 3-1. 順序

1. 書き換えるファイルを **リポジトリの外にコピー** しておく。
2. 一か所だけ変える(ミューテーションは一つずつ)。
3. **コンパイルを先に確認する** — コンパイルが壊れると、テストは古い結果を読んで通過に見える。
4. テストを走らせて失敗を見る。
5. コピーしておいたファイルで元に戻す → `git status` がきれいか → テストが再び通過するか。

⚠️ 元に戻すときに `git checkout -- <ディレクトリ>` を使わない — コミットしていない他の修正まで消える。ファイル一つずつ元に戻す。

### 3-2. 走らせてみた例 — リフレッシュトークンのローテーションを「増殖」に戻す([F-A07-1](10-a07-authentication.md))

ローテーションスクリプトから **古いキーを消す一行** を抜く。これが欠陥の元の形だ — 更新しても古いトークンが生きている。

```bash
F=user-service/src/main/java/com/project/userservice/repository/redis/RefreshTokenRepository.java
cp "$F" /tmp/RefreshTokenRepository.java.orig

# ローテーションスクリプトの DEL 一行を Lua のコメントに変える(行番号は grep で確認)
grep -n "redis.call('DEL', KEYS\[1\])" "$F"
sed -i "<その行番号>s/redis.call('DEL', KEYS\[1\])/-- mutated/" "$F"

./gradlew :user-service:compileJava                         # 0 で終わらなければならない
./gradlew -PcontainersOnly :user-service:test --tests '*RefreshTokenRotationTest'
#   期待: 16 tests completed, 6 failed — 再利用の検知 · 同時ローテーションのテストが壊れる

cp /tmp/RefreshTokenRepository.java.orig "$F" && git status --short   # 空でなければならない
./gradlew -PcontainersOnly :user-service:test --tests '*RefreshTokenRotationTest'   # 再び通過
```

### 3-3. 同じやり方で試す場所

以下は **どこを元に戻せばどのテストが鳴るか** の対応だ。行を探すことからがその欠陥を理解する作業なので、コマンドとしては書かなかった。3-2 を除く残りはこの日にもう一度走らせていない — 直すたびにミューテーションで確認したものだ。

| シナリオ | 元に戻すもの | 鳴るテスト |
|---|---|---|
| F-A07-2 | 回数を数える Lua 一回を「読んで → 上げる」の二回に | `LoginAttemptServiceTest` · `PendingTwoFactorTest` の同時リクエストのテスト |
| F-A10-2 | 発行器の `catch` からフレームワーク側の `KafkaException` を抜く | `ConfigurationGuardrailTest`(B-100) |
| F-A09-3 | アラートのカウンターを起動時に登録するメソッドを空にする | `ConfigurationGuardrailTest`(B-101) |
| F-A08-1 | アラート `SagaProjectionHalted` の式を `increase(…[15m]) > 0` に | `SloRulesPromtoolTest` |
| F-A10-3 | 監視ウォッチドッグ(`RedisSentinelWatchdog`)を切る | `RedisSentinelFailoverTest` — 90 秒以上古いマスターにつながる |
| F-A10-4 | 失敗の判定に `INVALID_ARGUMENT` を入れる · 名前の再解決を切る | `GrpcUpstreamFailuresTest` · `GrpcClientChannelsTest` |
| F-A06-4 | キャッシュライターを既定のビルダーに | `ConfigurationGuardrailTest`(B-122) |
| F-A01-1 | コントローラーから所有者の検査を抜く | `…OwnershipTest` |
| F-A08-3 | アウトボックスの先取りクエリから `SKIP LOCKED` を抜く | `PaymentOutboxClaimConcurrencyTest` |

---

## 4. 2 段階 — 実習クラスターで再現

各節の枠: **前提 → 注入 → 見るもの → 期待数値 → 巻き戻し**。期待数値は記録された再現の実測だ。

### 4-1. プライマリ DB ノードの喪失 — [F-A10-1](13-a10-exceptional-conditions.md)

**前提**: プライマリ `postgres`(db-node) + スタンバイ(`./ops/65-pg-standby.sh apply` → `check` がすべて通過)。⚠️ 受け取る **前に** プライマリとスタンバイの `max_connections` が同じかを見る — 違えば一時間受け取った後で起動に失敗する。

```bash
# プローブの準備(一度 — プライマリでスーパーユーザーとしてロール · スキーマ、そのパスワードで Secret。スクリプトの冒頭コメントを参照)
PGHOST=postgres.postgres.svc ./ops/tools/pg-write-probe.sh start p0    # コミットごとに連番、確認を受けた番号だけを記録
```

**注入**: ハイパーバイザーから db-node の VM を **強制的に落とす**(正常終了ではなく電源断)。この時刻が T0。

**見るもの**(別のターミナルで):

```bash
watch -n2 'kubectl get nodes; kubectl -n postgres get pods -o wide'   # ノードが「不明」になる時刻
./ops/65-pg-standby.sh check                                          # スタンバイが最後に受け取った位置
```

ノードの状態が変わった後(約 48 秒)、人が来たことにして:

```bash
./ops/65-pg-standby.sh promote          # プライマリがまだ準備状態なら拒否する — FORCE=1 はプライマリが確実に止まったときだけ
./ops/tools/pg-write-probe.sh stop p0
./ops/tools/pg-write-probe.sh report p0  # 確認 · 失敗の数、最も長い停止、失ったコミット
```

昇格の後は **必ず** WAL アーカイブを見る — 見逃すと新しいプライマリのディスクが埋まる:

```bash
PSQL="kubectl -n postgres exec deploy/postgres-standby -c postgres -- psql -X -U postgres -At"
$PSQL -c "select failed_count, last_failed_wal from pg_stat_archiver"
$PSQL -c "select pg_size_pretty(sum(size)) from pg_ls_waldir()"
```

| 期待数値(2026-12-19) | |
|---|---|
| 書き込み停止 | T0+3 秒 ~ 昇格の 1 秒後 |
| 失ったコミット | 0 / 確認 9,752(毎秒約 30 の書き込み) |
| アラート | **DB アラート 0** — これが今の欠陥だ。ルールを作った後は「鳴る」が合格 |

**巻き戻し**: 昇格は元に戻せない。VM をもう一度起動しても旧プライマリは 0 に固定されている — 旧プライマリの場所にスタンバイを **新しく受け取り**、二台に戻る。古いマニフェストの DB ブロックを適用しない。詳しい手順は [docs/130](../130-postgres-ha-runbook.md)。

### 4-2. Kafka ブローカー停止 — [F-A10-2](13-a10-exceptional-conditions.md)

**ブローカー一つの構成**(今の本番の形 — ゲームデイの道具):

```bash
git switch <game-day ブランチ>
./ops/43-game-day.sh plan kafka-pause                       # 仮説 · 見る信号 · 中断条件 — 何も変えない
kubectl -n ecommerce port-forward svc/gateway-server 18000:8000 &
GATEWAY=https://localhost:18000 GAMEDAY_ENV=staging HOLD=300 ./ops/43-game-day.sh run kafka-pause
```

その間、注文の負荷をかける(別のターミナル): `./ops/53-load-k6.sh order`。

終わった後、恒久的な失敗がないか:

```bash
kubectl -n postgres exec -i deploy/postgres -- psql -U product -d orderdb -tAc \
  "select event_type, outbox_status, count(*) from orders.payment_outbox_event
    where created_at > now() - interval '1 hour' group by 1, 2 order by 1, 2"
```

| 期待数値(2026-12-17) | |
|---|---|
| 注文 | 7,256 件 · 失敗 0 |
| アウトボックス | 0 → 1,017 行 → 復旧後約 42 秒で 0 |
| `FAILED` の行 | 0(1 回目は 3 — 直す前) |
| アラート | その再現のときは 5 分以内 **0** → その後 `KafkaUnreachable` を追加した。今は「5 分以内に鳴る」が合格 |

**ブローカー三つの構成**(`./ops/78-kafka-ha.sh apply-manifest` · `topics` の後、アプリが新しい三つにつながった状態で) — 注文の負荷をかけたまま:

```bash
./ops/78-kafka-ha.sh status                                   # 開始前: ブローカー 3 · クォーラム · レプリカ不足のパーティション 0

# ① ブローカー一つを停止(300 秒) — 期待: 書き込み継続 · アウトボックスの滞留なし · 注文の失敗 0
kubectl -n kafka scale sts kafka-ha-d --replicas=0 ; sleep 300 ; kubectl -n kafka scale sts kafka-ha-d --replicas=1

# ② 外側の二つを一緒に停止(180 秒) — 期待: 書き込み失敗 → アウトボックス約 624 行 → 復活させた後 30 秒で 0 · 顧客の失敗 0
kubectl -n kafka scale sts kafka-ha-d kafka-ha-s --replicas=0 ; sleep 180
kubectl -n kafka scale sts kafka-ha-d kafka-ha-s --replicas=1

./ops/78-kafka-ha.sh status                                   # 終わった後: レプリカ不足のパーティションが 0 に戻ったか
```

③ ネットワーク孤立(control-plane 側のブローカーの Kafka ポートだけを塞ぐ)は、ノードのファイアウォールルールで作る — 期待: 書き込み継続 · スプリットブレインなし。記録された再現では、この三つの場面をまとめた実習専用の道具を使った(記録は [docs/126](../126-kafka-three-broker-plan.md) §5)。

**巻き戻し**: ゲームデイの道具は自分で巻き戻す — 途中で切れたら `./ops/43-game-day.sh recover kafka-pause`。手で減らしたものは `--replicas=1` に戻し、`status` で確認する。

### 4-3. 共用 Redis マスターの停止 · 分断 — [F-A10-3](13-a10-exceptional-conditions.md)

⛔ ゲームデイの `redis-pause` は使わない — 引退待ちの古い Redis を減らすので、何も壊さずに合格が出る。

**前提**: `./ops/75-redis-sentinel.sh status` でマスター · レプリカ · 監視三つ · アプリの接続数を書き留めておく。プローブの負荷: `./ops/53-load-k6.sh browse` とログイン · カート。

**注入 ① — マスター Pod の削除**:

```bash
kubectl -n redis delete pod redis-ha-a-0      # T0
watch -n1 './ops/75-redis-sentinel.sh status' # 監視が知っているマスターが変わる時刻 · アプリの接続が新しいマスターへ移る時刻
```

**注入 ② — マスターが固まる**(プロセスは生きていて応答だけがない — 削除より悪い場合):

```bash
kubectl -n redis exec redis-ha-a-0 -c redis -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli DEBUG SLEEP 15'
#   パスワードは Pod の中の環境変数としてだけ — 外には出ない
```

⚠️ Redis コンテナの中で `timeout … redis-cli` のようなものを走らせない — 孤児プロセスがレプリケーションの同期を止めてしまう(実習で起きた)。

**注入 ③ — 分断**: 切り離す Pod に出ていく側の NetworkPolicy をかける(入ってくる側の拒否一つでは切れない — ポリシーは許可を足すだけだ)。40 秒後に消す。

| 期待数値(2026-12-16 ~ 17) | 監視に追従した側 | 古いマスターにつながった側 | 切り替え |
|---|---|---|---|
| ノード分断 | 喪失 0 | 喪失 0 | なし(過半数がないので投票しない) |
| 非対称分断 | 喪失 100 | 喪失 893 | 約 6 秒 |
| マスターの停止(15 秒) | 喪失 1 | 喪失 181 | 約 7 秒 |
| アプリ全体(プローブ 1,045 回) | 5xx 0 | — | 約 7 秒で七つのサービスすべてが新しいマスター |

合格の核心は、監視が昇格させたかどうかではなく **アプリが追従したかどうか** だ — `status` の「古いマスターに残ったアプリの接続」が 0 でなければならない。

**巻き戻し**: マスターが state-node 側へ移っていれば、静かな時間に `./ops/75-redis-sentinel.sh failback`。アラート `RedisMasterChanged` が届いたかを日誌に。

### 4-4. キャッシュの圧力でセッションが追い出される — [F-A06-4](09-a06-insecure-design.md)

同じ圧力を二つの形(キャッシュシャード切 · 入)にかける。

```bash
# 切 — CACHE_REDIS_SHARDS が空の値の状態で
./ops/76-cache-shards.sh repro prepare 4      # 共用 Redis の上限 = 今の使用量 + 4MB、追い出しのカウンター 0
USERS=100 PRODUCTS=<商品数> SPREAD=1 NAME_SEARCH=0.5 RATE=50 ./ops/53-load-k6.sh evict
./ops/76-cache-shards.sh repro report         # 共用の追い出し数
./ops/76-cache-shards.sh repro restore        # ← 必ず

# 入 — 実習の ConfigMap に CACHE_REDIS_SHARDS を入れ、catalog · cart を再起動した後に同じ三行
```

| 期待数値(2026-12-15) | セッションの残り | 共用の追い出し | 5xx |
|---|---|---|---|
| 切 | **0 / 100** | 33,203 | 35% |
| 入 | **100 / 100** | 0 | 4.7% |

切の状態で負荷の道具が 99 で終わるのが **再現の成功** だ。追い出しが 0 なら余裕(4)を減らすか時間を延ばす。429 は追い出しとして数えない — レート制限から見る。

**巻き戻し**: `repro restore` · ConfigMap の値 · `./ops/53-load-k6.sh limits default`。

### 4-5. ポイズンメッセージ — [F-A08-1](11-a08-integrity.md)

**種類 ① — マーカーのない値**(スキップする · 決済リクエスト側は DLT へ):

手順は game-day ブランチの docs/67 §9.2 にコマンド単位である。骨組み:

```bash
# 0) 開始前 — DLT の末尾オフセット · コンシューマーの遅延を書き留めておく
# 1) 壊れたメッセージ一件(Avro でない文字)をトピックに入れる — キーは注文のように数字
# 2) その一件だけが抜けてパーティションは進み続けるか — 正常な注文一件が決済まで行くか
./ops/56-dlt-replay.sh list order.DLT                 # ヘッダーが原因と元の位置を教えてくれる
./ops/56-dlt-replay.sh replay order.DLT <パーティション> <オフセット>          # 何を送るかだけ
APPLY=1 ./ops/56-dlt-replay.sh replay order.DLT <パーティション> <オフセット>  # 実際に — 壊れた内容のままなので再び DLT へ行く(再処理の道が回るかだけを見る)
```

**種類 ② — 未知のスキーマフィンガープリント**(読み取りモデルが **わざと止まる**):

マーカー二バイト + 未知のフィンガープリント八バイトを **バイトそのまま** 入れなければならない。コンソールプロデューサーは値を文字として扱うのでこれを作れず、記録された再現で使った道具は実習専用なのでリポジトリにない。クラスターなしで同じ動作を見る道は §2 の `SagaDeserializationFailureTest` だ。

| 期待数値(2026-12-22) | |
|---|---|
| 種類 ① | ログ「読めないレコードをスキップする」 · 遅延 0 · Pod はそのまま |
| 種類 ② | 2 秒以内に読み取りモデルの二つの Pod がどちらも準備 0/1 · コンシューマーグループが空 · カウンター 1 |
| 復旧 | スキップ 31 秒 · 巻き戻して読み直し 34 秒、遅延 0 |
| アラート | `SagaProjectionHalted` が **止まっている間ずっと** |

**巻き戻し**: [docs/131](../131-kafka-message-runbook.md) の二つの道(スキップ · 直した版の後で読み直し)。⚠️ 入れたレコードは保持期間のあいだトピックに残る — そのコンシューマーを最初から読み直させると、同じ位置で再び止まる。

### 4-6. 上限のないレスポンスでメモリ超過 — [F-A06-3](09-a06-insecure-design.md)

**前提**: 修正 **前** のイメージ(レビュー一覧に上限がない版)が動いていなければ欠陥は再現されない。修正後のイメージでは、同じ手順が「解消した」ことを確認する。

```bash
./ops/77-bulk-reviews.sh estimate     # 行数 · 容量 — クラスターに触れない
./ops/77-bulk-reviews.sh load         # 約 15 分(400 万)
./ops/77-bulk-reviews.sh status       # はしご(レビュー 0 · 10 · 100 · 1,000 · 上限)の商品 id

# はしごを一度に一つずつ — リクエストの間隔はレート制限より下に
for id in <はしごの商品 id 五つ>; do
  for i in $(seq 30); do
    curl -sk -o /dev/null -w '%{http_code} %{time_total} %{size_download}\n' \
      "https://<実習ゲートウェイ>/user-service/api/review/reviews/$id"; sleep 0.12
  done
done
kubectl -n ecommerce get pods -l app=user-service -w     # 再起動数 · OOMKilled
```

| 期待数値(2026-12-16 — 修正前) | |
|---|---|
| レビュー 5,000 件の商品 | p90 6,027ms · レスポンス 2.05MB |
| user-service | 二つの Pod が **1 秒差で OOMKilled**(上限 768Mi) |
| 顧客 | 匿名 30 回のうち 15 回が 500、約 6 秒 |

**巻き戻し**: `./ops/77-bulk-reviews.sh purge`(作ったものだけを消し、評価を元に戻す)。もう一度測るなら残しておく。

### 4-7. 誤ったデプロイの自動復帰 — [F-A08-2](11-a08-integrity.md)

コマンド単位の手順は game-day ブランチの docs/67 §9.1 にある。骨組み:

1. 今動いている版(`GOOD`)を書き留める。
2. **存在しないタグ** でデプロイする → クラスターに触れる前に止まるか。これは自動復帰までは行かない(ゲート 1 だけを確認)。
3. **存在するが起動しないイメージ** を作る — すべてのサービスは `GOOD` に新しいタグを付け直し、一つのサービスだけエントリポイントを `sleep infinity` に変えて準備状態に失敗させる。
4. そのタグでデプロイする(`time` を付けて)。期待: そのサービスのロールアウト失敗 → 「自動復帰 — 直前のバージョン」 → スモーク通過。**その間、古い Pod が受け続ける。**
5. すべての Deployment のイメージが `GOOD` か · `./ops/28-deploy.sh --report | tail -5` に失敗の一行と復帰があるか。

その間 `./ops/53-load-k6.sh browse` を走らせて、顧客側の失敗率を一緒に書き留める。

### 4-8. ノードのドレイン · クラスターストアの復元 — [F-A10-5](13-a10-exceptional-conditions.md)

```bash
# ストアのバックアップと点検 — サーバーノードで
sudo ./ops/79-k3s-datastore.sh backup
sudo ./ops/79-k3s-datastore.sh check <バックアップファイル>     # 完全性 · オブジェクト数
./ops/79-k3s-datastore.sh restore-steps             # 復元の順序を見せる(何も実行しない)

# ノードのドレイン — ドレイン前の確認は docs/132 のノード別の表
kubectl drain <ノード> --ignore-daemonsets --delete-emptydir-data
kubectl uncordon <ノード>
```

復元は **別のマシン** の同じ版の k3s で試す。そして一度は **間違ったトークン** で — サーバーが起動しないのを見る。

| 期待数値(2026-12-22) | |
|---|---|
| バックアップ | 1 秒 · 4.3MB |
| 復元 | API 7 秒 · オブジェクト数は同じ |
| 間違ったトークン | サーバーが起動しない |
| ドレイン(ブローカー一つ · Redis 二つ · アプリ九つ · イングレス) | 33 秒 · 入口が 30 秒途切れる |
| 巻き戻し | Redis 3 秒 · ブローカー 22 秒 · コンシューマーの遅延 0 |

### 4-9. アラートは届くか — [F-A09-1 · F-A09-4](12-a09-logging-alerting.md)

```bash
MODE=verify ./ops/17-configure-alert-receivers.sh    # 設定だけを点検
MODE=test   ./ops/17-configure-alert-receivers.sh    # テストアラートを撃つ — チャンネルに届いた時刻を書き留める

# 観測が死んだとき — ゲームデイの道具(維持時間 = アラートの for + 2 分)
GAMEDAY_ENV=staging ./ops/43-game-day.sh run collector-down
```

合格: テストアラートが **チャンネルに** 見える · `collector-down` でサービスの 5xx が 0 で、`OtelCollectorDown` が届く。

### 4-10. 下流サービスの不能 — [F-A10-4](13-a10-exceptional-conditions.md)

```bash
GATEWAY=https://localhost:18000 GAMEDAY_ENV=staging ./ops/43-game-day.sh run catalog-down
kubectl -n ecommerce logs -l app=order-service --since=10m | grep -c '<在庫予約不可のログ文言>'
```

期待(HTTP 転送 — 2026-10-22): 注文は予約なしで受け付けられる · そのログ 4 件 · 注文の 5xx 0。gRPC 転送に切り替えた後の再現(サーキットが開いて閉じること · Pod を増やしたときに呼び出しが分かれること)は **まだ一度もやっていない** — [02 テスト計画](02-recovery-test-plan.md) の `catalog-down`(grpc) · `grpc-scale-out`。

### 4-11. まだ再現手順がないもの

| シナリオ | 理由 |
|---|---|
| F-A01-3 · F-A05-2 | 計画段階 — 動的テストの道具と順序は [docs/137](../137-owasp-security-test-plan.md) |
| F-A04-2 · F-A04-3 | 計画段階 — 証明書の再発行 · キーの交換は [docs/134](../134-secret-rotation-runbook.md) の順序を実習で |
| F-A08-4 | 台帳が本番反映の前 — [docs/129](../129-ledger-runbook.md) |
| F-A02-1 · F-A04-1 · F-A07-3 | 本番の **手順** の事故だ。わざともう一度起こすことはしない — 防ぐ仕組み(§2 のテスト)を見る |
| F-A02-2 | 実習の前段の資格が無効になる条件をわざと作る方法をまとめていない — 診断の順序は [docs/03 §2.0](../03-architecture-and-reliability.md) |

---

## 5. 本番でやらないこと

| やらない | 理由 |
|---|---|
| §4 のどの注入も本番で | 本番のゲームデイは [02 テスト計画](02-recovery-test-plan.md) の順番とウィンドウに従う — この文書は実習用だ |
| プライマリ DB の昇格を「練習がてら」 | 元に戻せない |
| 実習の道具の本番判定を迂回 | その判定が最後の安全装置だ |
| Secret を手で復号して適用 | [F-A02-1](05-a02-misconfiguration.md) がそうして起きた |
| 古いマニフェストの DB ブロックの適用 | 古いノード · 古いデータに戻してしまう |
| 再現二つを一度に | 原因を切り分けられない |

---

## 6. 再現の後にやること

1. 日誌(§1-3)を埋める。「アラート」の欄が空なら、それが発見だ。
2. 結果が期待数値と違えば — どちらが正しいのかを突き詰める。構成が変わっていれば、シナリオ文書の数値に **日付を付けて** 新しい値を足す(古い値は消さない)。
3. 不合格なら: 直す → 元に戻すと失敗するテストを付ける(§3) → 同じ再現をもう一度やる。
4. シナリオの状態が変わっていれば([01](01-failure-catalog.md) の表記 · [03 §3](03-owasp-mapping.md) の数)一緒に直す。
5. 実習に残したもの(プローブのテーブル · 入れたレコード · 変えた上限 · ラベル)を日誌の最後に書く — 次の人がそれを障害と誤解する。

## 参考資料・書籍

- Casey Rosenthal · Nora Jones, *Chaos Engineering* (O'Reilly, 2020) — 仮説 · 爆発半径 · 実験の中断条件。
- Betsy Beyer ほか, *Site Reliability Engineering* (O'Reilly, 2016) — 17 章 "Testing for Reliability" · 28 章の災害ロールプレイ。
- Betsy Beyer ほか, *The Site Reliability Workbook* (O'Reilly, 2018) — 9 章 "Incident Response" · 10 章 "Postmortem Culture"。
- Michael T. Nygard, *Release It!*, 2nd ed. (Pragmatic Bookshelf, 2018) — 安定性のアンチパターンをテストであぶり出す。
- Titus Winters ほか, *Software Engineering at Google* (O'Reilly, 2020) — 14 章 "Larger Testing"(ミューテーションテスト · 災害復旧テスト)。
- Principles of Chaos Engineering — <https://principlesofchaos.org/>
