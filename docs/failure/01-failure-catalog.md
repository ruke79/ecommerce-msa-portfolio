# 障害 01. 全障害一覧 — 何が壊れうるか、どこに書いてあるか

> 作成日: 2026-12-25 · 状態: ✅ 一覧 · シナリオごとに検証状態が異なる(下の表の「状態」列) · 根拠: 事例集([docs/62](../62-engineering-casebook.md)) · ランブック([docs/124](../124-alert-runbook.md) · [129](../129-ledger-runbook.md) ~ [136](../136-state-layer-finish-runbook.md)) · 実習記録([docs/119](../119-redis-sentinel-design.md) §7-1 · [125](../125-postgres-ha-cluster-plan.md) §10-1 · [126](../126-kafka-three-broker-plan.md) §5) · アラートルール(`observability/alert-rules.yml`)
>
> 関連: [02 障害復旧テスト計画](02-recovery-test-plan.md) · [03 OWASP 対応表](03-owasp-mapping.md) · [docs/137 OWASP セキュリティテスト計画](../137-owasp-security-test-plan.md)

このセット(`docs/failure/`、番号 **F-01 ~ F-16**)は、散らばっていた事故記録 · 実習結果 · ランブックを **一本の筋として読めるように** 編み直したものだ。既存の番号付き文書の代わりにはならない — 手順の原本は今も各ランブックであり、ここは **何が壊れたか → なぜ → どう直したか → 何が残ったか** を一つのシナリオにまとめる。

## 0. 読み方

| いま必要なもの | どこへ |
|---|---|
| アラートが鳴った — いますぐ何をするか | [docs/124 アラートランブック](../124-alert-runbook.md) §2(最初の 10 分) → アラート別の手順 |
| 5xx が出ている — どこが原因か | [docs/03 §2.0](../03-architecture-and-reliability.md)(外から内へ 1 ホップずつ、コードは最後) |
| こういう障害が前にあったか · そのときどうしたか | この文書の §2 の一覧 → シナリオ(F-04 ~ F-13) |
| 次に何をわざと壊してみるか | [02 障害復旧テスト計画](02-recovery-test-plan.md) |
| セキュリティ点検項目と障害がどうつながるか | [03 OWASP 対応表](03-owasp-mapping.md) |

### 0-1. 文書構成

| 番号 | 文書 | 内容 |
|---|---|---|
| F-01 | 全障害一覧(この文書) | 層別の障害一覧 · 検証状態 · アラート · ランブックの場所 |
| F-02 | [障害復旧テスト計画](02-recovery-test-plan.md) | 現在の構成を基準にしたテスト計画 — 終わったテスト · 古くなったシナリオ · 新しいシナリオ · 日程 · 合格基準 |
| F-03 | [OWASP 対応表](03-owasp-mapping.md) | OWASP Top 10 2025 の項目 ↔ 障害シナリオ ↔ 統制 · ガード · アラート · 空白 |
| F-04 | [A01 アクセス制御の不備](04-a01-access-control.md) | 身元ヘッダーの偽造 · IDOR · 内部 API |
| F-05 | [A02 セキュリティ設定の不備](05-a02-misconfiguration.md) | 古い暗号文の適用 · 前段のキャッシュ · 適用されなかった設定 · 止まるバックアップ |
| F-06 | [A03 ソフトウェアサプライチェーンの不備](06-a03-supply-chain.md) | 依存関係の CVE · ランタイムイメージ |
| F-07 | [A04 暗号化の不備](07-a04-cryptographic.md) | パスワード交換の事故 · 証明書 · 変えてはいけない鍵 |
| F-08 | [A05 インジェクション](08-a05-injection.md) | 入力で作る過負荷 · 壊れた入力(計画) |
| F-09 | [A06 安全でない設計](09-a06-insecure-design.md) | 決済の信頼 · 在庫の競合 · 上限のない応答 · 共有 Redis の `KEYS` |
| F-10 | [A07 認証の不備](10-a07-authentication.md) | リフレッシュトークンの再利用 · 試行回数の競合 · 履歴に残った資格情報 |
| F-11 | [A08 ソフトウェア・データの完全性の不備](11-a08-integrity.md) | ポイズンメッセージ · 別のバイナリ · イベントの重複 · 台帳 |
| F-12 | [A09 セキュリティログ・アラートの不備](12-a09-logging-alerting.md) | 届かないアラート · 死んでいるのに静か · 数えられなかった最初の失敗 · 観測のダウン |
| F-13 | [A10 例外処理の不備](13-a10-exceptional-conditions.md) | プライマリ DB · Kafka · Redis · 下流サービス · ノード · データ削除 |
| F-14 | [再現ランブック](14-reproduction-runbook.md) | シナリオを自分の手でもう一度起こす方法 — PC(テスト · ミューテーション) · 実習クラスター · 本番でやらないこと |

### 0-2. 状態の表記

| 表記 | 意味 | 処理結果の読み方 |
|---|---|---|
| 🟥 本番 | 本番で実際に起きた事故 | 記録された事実 |
| 🟧 欠陥 | レビュー · 点検 · 測定で見つけて修正した欠陥(事故に広がる前) | 修正した内容と回帰テスト |
| 🟦 実習 | 実習クラスター · コンテナテストでわざと再現 | 実習の数値 — 本番の数値ではない |
| ⬜ 計画 | まだ壊してみていない | **予想** にすぎない — テスト計画(F-02)の対象 |

⬜ には作り上げた結果を書かない。「こうなると見ている」と「こうなった」を混ぜると、文書全体が信じられなくなる。

### 0-3. シナリオの六つの欄

すべてのシナリオは同じ形だ: **状況**(何が見えたか) → **原因分析**(なぜ) → **解決過程**(何をどの順で) → **処理結果**(数値 · 残った影響) → **ポストモーテム**(うまくいったこと · 運がよかったこと · 直したこと · 残ったこと) → **参考資料・書籍**。

ポストモーテムには誰のせいかを書かない([docs/124 §7](../124-alert-runbook.md))。人が間違ったコマンドを打ったのなら、問うべきは「なぜそのコマンドが通ったのか」だ。

## 1. 現在の構成(2026-12-25) — 何がどこに結び付いているか

障害の範囲は配置が決める。詳しくは [docs/121](../121-node-placement-plan.md) · [docs/132 §0](../132-node-maintenance-and-loss-runbook.md)。

| ノード(役割) | 結び付いているもの | 失うと |
|---|---|---|
| control-plane(k3s サーバー) | クラスターストア · Kafka ブローカー(一つ) · 共用 Redis マスター · Sentinel 二つ · traefik · 観測スタック · アプリの大部分 | クラスター全体 — API がなければ死んだポッドは再び立ち上がれない |
| db-node | PostgreSQL プライマリ DB · WAL アーカイブ · base backup | 書き込み · 読み取りのすべて — 人が昇格するまで |
| data-node | PostgreSQL スタンバイ(非同期) · オートコンプリート Redis · レート制限 Redis | 昇格先 · オートコンプリート · レート制限 |
| state-node | 共用 Redis レプリカ · Sentinel 一つ · キャッシュシャード | Redis 二重化の片側 · キャッシュ |
| app-node · リモートノード | アプリのレプリカ · frontend | ほかのノードへ移っていく |

前段は Cloudflare トンネル → ゲートウェイ(ClusterIP)だ。外に開いたポートはない(ガード B-85)。

**一台に集まっているもの**(= 現在の単一障害点): k3s サーバー · Kafka ブローカー · 観測スタック · traefik はすべて control-plane 一台だ。プライマリ DB は昇格が手動だ。だから約束できる線は月 99.5% である([docs/91 §7](../91-slo-and-capacity.md))。

## 2. 全障害一覧

### 2-1. リクエスト経路 · 前段

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| E-1 | トンネル(cloudflared)の切断 | サイトが開かない | `SiteProbeDown` | ⬜ | [docs/124 §4](../124-alert-runbook.md) · F-02 §4 |
| E-2 | 前段が古いアドレスへ送る(イングレスのキャッシュ) | API だけ 502、画面は 200 | (実習の前段には指標なし) | 🟦 | [F-A02-2](05-a02-misconfiguration.md) |
| E-3 | ゲートウェイの過負荷 · liveness による再起動 | 断続的な 5xx | `High5xxRate` · `SloErrorBudgetBurnFast` | 🟧 | [docs/91](../91-slo-and-capacity.md)(B-103) |
| E-4 | レート制限 Redis の不能 | リクエストが遅くなるか詰まる | `High5xxRate` | ⬜ | F-02 §4 |
| E-5 | 検索が遅い · タイムアウト | 検索 503 | `SearchCanaryDown` · `CatalogSearchTimedOut` | 🟧 | [docs/124 §4](../124-alert-runbook.md) · [F-A05-1](08-a05-injection.md) |

### 2-2. アプリケーション

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| S-1 | 下流サービス(catalog · coupon)の不能 | 注文が遅くなるか拒否される | `UpstreamCircuitOpen` · `OrderStockHoldUnavailable` | 🟦 | [F-A10-4](13-a10-exceptional-conditions.md) |
| S-2 | 誤ったデプロイ(起動しないイメージ) | なし(自動復帰) | デプロイスクリプトのスモーク | 🟧 | [F-A08-2](11-a08-integrity.md) |
| S-3 | メモリ超過(OOMKilled) | そのサービスの 5xx | `ServiceInstanceDown` · `JvmHeapNearLimit` | 🟦 | [F-A06-3](09-a06-insecure-design.md) |
| S-4 | 設定が適用されない(タイムアウト · スイッチ) | 遅い失敗 | なし(ガードがビルドで) | 🟧 | [F-A02-3](05-a02-misconfiguration.md) |
| S-5 | 最後の在庫を二人が決済 | 不足 · 部分返金 | `StockShortageOccurred` | 🟧 | [F-A06-2](09-a06-insecure-design.md) |
| S-6 | 決済なしで注文完了 | (損害) | `OrderPaymentUnconfirmed` | 🟧 | [F-A06-1](09-a06-insecure-design.md) |
| S-7 | 他人の注文 · 配送の照会 | (情報露出) | なし(回帰テスト) | 🟧 | [F-A01-1](04-a01-access-control.md) |
| S-8 | ログイン防御の迂回(同時リクエスト) | (アカウント乗っ取りの試み) | `RefreshTokenReuseDetected` | 🟧 | [F-A07-2](10-a07-authentication.md) |

### 2-3. メッセージ · イベント

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| M-1 | Kafka ブローカーの停止 | 注文はできるが次の段階が遅れる | `KafkaUnreachable` · `OutboxPublishLagging` | 🟦 | [F-A10-2](13-a10-exceptional-conditions.md) · [docs/131](../131-kafka-message-runbook.md) |
| M-2 | ポイズンメッセージ → DLT | その一件だけ処理されない | `KafkaDeadLetterPublished` | 🟦 | [F-A08-1](11-a08-integrity.md) |
| M-3 | 読み取りモデルの停止 | 注文状態の画面が古い | `SagaProjectionHalted` | 🟦 | [F-A08-1](11-a08-integrity.md) |
| M-4 | アウトボックスの行が恒久的に失敗 | 決済後に注文が変わらない | `OrderOutboxRowFailed` · `PayOutboxRowFailed` | 🟦 | [F-A10-2](13-a10-exceptional-conditions.md) |
| M-5 | イベントの重複 · 再送 | 在庫が二度引かれる | (冪等台帳が防ぐ) | 🟧 | [F-A08-3](11-a08-integrity.md) |
| M-6 | アウトボックスのパーティション不足 | 発行の停止 | `OutboxPartitionMissingNextMonth` | 🟧 | [docs/124 §4](../124-alert-runbook.md) |

### 2-4. データ · 状態

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| D-1 | プライマリ DB ノードの喪失 | 書き込み · 読み取りがすべて失敗 | **DB アラートなし** — SLO アラートだけ | 🟦 | [F-A10-1](13-a10-exceptional-conditions.md) · [docs/130](../130-postgres-ha-runbook.md) |
| D-2 | 誤ってデータを削除 | そのデータがない | なし | 🟦 | [F-A10-6](13-a10-exceptional-conditions.md) · [docs/15](../15-backup-and-dr.md) |
| D-3 | バックアップの停止 · WAL 保管の失敗 | なし(復旧不能が隠れている) | `PostgresBackupStale` · `PostgresWalArchivingFailing` | 🟧 | [F-A02-4](05-a02-misconfiguration.md) |
| D-4 | スタンバイが追い付けない | なし | `PgStandbyReplayLagging` · `PgStandbySlotLost` | 🟥 | [docs/124 §4](../124-alert-runbook.md) |
| D-5 | 共用 Redis マスターの停止 · 分断 | ログイン · カート · チャットが数秒止まる | `RedisMasterChanged` · `RedisSentinelQuorumLost` | 🟦 | [F-A10-3](13-a10-exceptional-conditions.md) |
| D-6 | 共有 Redis を `KEYS` が塞ぐ | 注文経路が遅くなる | `HighP99Latency` | 🟧 | [F-A06-4](09-a06-insecure-design.md) |
| D-7 | 台帳の不均衡 · 照合の不一致 | なし(金の記録が間違っている) | `LedgerUnbalanced` · `LedgerReconcileMismatch` | ⬜ | [F-A08-4](11-a08-integrity.md) · [docs/129](../129-ledger-runbook.md) |
| D-8 | キャッシュの圧力でセッションが追い出される | ログアウトされる | `CacheShardEvictFailures` | 🟦 | [docs/120 §8-1](../120-consistent-hashing-plan.md) |

### 2-5. 基盤 · ノード

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| N-1 | エージェントノードの喪失 | そのノードに結び付いているものだけ | `ServiceInstanceDown` | 🟦 | [F-A10-5](13-a10-exceptional-conditions.md) · [docs/132](../132-node-maintenance-and-loss-runbook.md) |
| N-2 | k3s サーバーの喪失 | 全体 | `SiteProbeDown`(外からだけ) | 🟦 | [F-A10-5](13-a10-exceptional-conditions.md) |
| N-3 | ディスクが満杯 | DB · ログ · トレースが止まる | (ノード指標) | ⬜ | F-02 §4 |
| N-4 | サービス証明書の不一致 · 期限切れ | 内部呼び出しが 403 · UNAUTHENTICATED | `High5xxRate` | ⬜ | [F-A04-2](07-a04-cryptographic.md) |

### 2-6. 運用手順 · シークレット

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| O-1 | 古い暗号文を手で適用 | なし(古いポッドが持ちこたえる) | なし | 🟥 | [F-A02-1](05-a02-misconfiguration.md) |
| O-2 | パスワード交換中に古い版のスクリプト | なし(ローリングが持ちこたえる) | ロールアウト失敗 | 🟥 | [F-A04-1](07-a04-cryptographic.md) · [docs/134](../134-secret-rotation-runbook.md) |
| O-3 | 履歴に残った資格情報 | (侵害の可能性) | シークレットスキャン | 🟥 | [F-A07-3](10-a07-authentication.md) |
| O-4 | 脆弱な依存関係 · イメージ | (侵害の可能性) | CI の依存関係ゲート | 🟧 | [F-A03-1 · 2](06-a03-supply-chain.md) |
| O-5 | 変えてはいけない鍵を変える | 2FA ユーザー全員がログイン不可 | `High5xxRate` | ⬜ | [F-A04-3](07-a04-cryptographic.md) |

### 2-7. 観測

| # | 障害 | 顧客に見えるもの | アラート | 状態 | シナリオ · ランブック |
|---|---|---|---|---|---|
| V-1 | アラートがチャンネルに届かない | なし — **すべての障害が静かになる** | `AlertDeliveryFailing` | 🟥 | [F-A09-1](12-a09-logging-alerting.md) |
| V-2 | 死んでいるのにアラートがない | 障害が長引く | (ないことが問題) | 🟦 | [F-A09-2](12-a09-logging-alerting.md) |
| V-3 | 最初の失敗が数えられない | 障害が長引く | (ないことが問題) | 🟦 | [F-A09-3](12-a09-logging-alerting.md) |
| V-4 | 観測スタック(Collector)のダウン | なし | `OtelCollectorDown` | 🟦 | [F-A09-4](12-a09-logging-alerting.md) |

## 3. 共通手順 — どの障害でも

1. **顧客が感じているかから**([docs/124 §2 ①](../124-alert-runbook.md)) — 外部プローブ · SLO ダッシュボード。感じていなければ急がない。
2. **直前にデプロイ · 設定変更があったか** — あったなら原因候補の 1 番であり、巻き戻しが最も速い復旧だ。
3. **外から内へ**([docs/03 §2.0](../03-architecture-and-reliability.md)) — トンネル → ゲートウェイ → サービス → ストア。コードは最後。
4. **記録を始める** — 時刻 · 見たもの · 打ったコマンド。ポストモーテムの材料はその瞬間にしかない。
5. **復旧が先、原因はその次** — ただし復旧の前に証拠(ログ · ポッドの状態 · 指標の画面)を残す。再起動は証拠を消す。
6. **本番に渡すコマンドの束は `&&` でつなぐ** — 前の段階が失敗したら後ろが走らないように([F-A04-1](07-a04-cryptographic.md) はこれで起きた)。

## 4. この文書の直し方

- 新しい事故 · 実習が生じたら §2 の一覧に一行、該当する OWASP 文書(F-04 ~ F-13)にシナリオを一つ。状態の表記は正直に。
- ⬜ を実際に壊してみたら 🟦 に変えて **数値を入れる**。予想と違ったことが最も価値のある行だ。
- 手順が変わったら原本のランブック(docs/124 · 129 ~ 136)を先に直し、ここは指し示すだけにする — 同じ手順を二か所に書かない。
- ホスト名 · アドレス · アカウントは書かない。役割名(`db-node`)かプレースホルダー(`<サーバー IP>`)で。
