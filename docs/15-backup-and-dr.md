# バックアップ・災害復旧（DR）設計

> 🕰️ **状態（2026-11-14）— 2026-07-27 の設計 · 2026-07-28 の実測の記録。** 本番はクラスター内の CronJob（`k8s/85-backup-cronjobs.yaml`、マニフェストの既定は `suspend: true`）で動く — 2026-10-13 に `ACTION=cronjobs ./ops/29-enable-pitr-in-cluster.sh` で `postgres-backup`（毎日 03:00 UTC）· `restore-drill`（月 05:00）を有効にし、`mongo-backup`（04:00、Atlas の `chat`）はもとから毎日動く。ノード外の保管は別の機械が毎日読み取り専用で受け取り、30 日置く（2026-10-13 から、2026-11-05 に保管用の機械を移した — docs/22 §2）。**PITR（WAL アーカイブ）は本番でまだ有効にしていない。** 今の手順は [docs/22 §2](22-alerting-and-backup-automation.md) · [docs/72 §3](72-model-refactor-deploy-runbook.md)。

> 作成日: 2026-07-27
> 背景: 最終点検（G5）で「今回の作業で**一度も扱わなかった領域**」に分類した項目。
> 関連: [レプリケーション/HA](13-secrets-dbha-es-search.md) ・ [パーティショニング](09-postgresql-partitioning-sharding.md) ・ [運用スクリプト](../ops/README.md)

## 0. 現在の状態

| ストア | バックアップ | 復旧手順 | 状態 |
|---|---|---|---|
| PostgreSQL（論理 DB 8 個） | ✅ [ops/08](../ops/08-backup-postgres.sh) base backup + WAL アーカイブ | ✅ [ops/09](../ops/09-restore-drill.sh) PITR — **実測で検証済み** | 🟢 |
| MongoDB（チャットメッセージ） | ✅ [ops/10](../ops/10-backup-mongo.sh) mongodump + 復元照合 | ✅ 同じスクリプトの `ACTION=restore` | 🟢 |
| Redis（セッション・リフレッシュトークン・キャッシュ） | ❌ なし | — | 🟠 |
| Elasticsearch（商品インデックス） | ❌ なし | （再インデックス可能） | 🟡 |
| Kafka（イベントログ） | ❌ なし | — | 🟠 |
| 証明書/キーストア | ✅ いつでも再発行可能 | ✅ [ops/07](../ops/07-issue-certificates.sh) | 🟢 |

> 2026-07-28 更新。この文書はもともと**設計**だけを扱っており、上の表はすべて ❌ だった。
> 今はスクリプトがあり、**PostgreSQL は実際に復旧まで試した**（§0.1）。
> ただし、スクリプトがあることと、皆さんの本番 DB に cron が設定されていることは別の話である — §6 を見ること。

### 0.1 実測 — 事故を起こして元に戻した

`ops/09-restore-drill.sh` は説明ではなく実行である。アーカイブを有効にした PostgreSQL 16 を起動し、
注文データを投入し、base backup を取り、さらにデータを投入し、**`DROP TABLE orders` で事故を起こした後**、
base backup + WAL で事故直前の時点に戻す。このリポジトリで実際に実行した結果:

```
>>> 4/7  백업 이후 주문 300건 추가 → 이 시점까지 복구되어야 한다
    목표 시각 T = 2026-07-28 03:48:22.830766+00
    T 시점 상태: 800건, 합계 170400000.00
>>> 5/7  사고 재현 — DROP TABLE orders
    사고 후 상태: 1건 (쓰레기 데이터)
>>> 7/7  검증
    OK   행 수 800 = T 시점과 일치
    OK   합계 170400000.00 = T 시점과 일치
    OK   원래 스키마(4개 컬럼) 복원 — DROP TABLE 이 되돌려졌다
    OK   사고 이후 쓰레기 데이터 없음
    RTO(실측) : 3초 / 사용한 WAL 6개
```

この訓練が**トートロジーではない**理由: base backup 時点では 500 件、事故後は 1 件だった。
結果が 800 件ということは、WAL 再生が実際に行われ（500→800）、ちょうど目標時刻で止まったという
ことである（800≠1）。止まるのが早すぎても遅すぎても、この検査は失敗する。

RTO 3 秒はデータ 46MB 基準である — 本番規模の RTO ではないが、**手順が動作するという事実**は
規模に関係なく証明される。実際の RTO は本番データで同じスクリプトを実行して測定すること。

MongoDB も同じ方法で確認した: 290 個のドキュメントをダンプして空のインスタンスに復元し、件数を照合 —
`OK 문서 수 일치 — 이 덤프는 복원 가능합니다`。

**レプリケーション（replication）はバックアップではない。** [docs/13 §2](13-secrets-dbha-es-search.md) で追加したストリーミングレプリケーションは*ノード障害*を防ぐが、`DROP TABLE`・誤ったマイグレーション・ランサムウェアは**レプリカにも即座に伝播**する。元に戻すにはポイントインタイムリカバリ（PITR）が必要である。

## 1. 何を失ってはならないか — データ等級

復旧目標はデータごとに異なるべきである。すべてを同じに扱うとコストばかりかさみ、肝心なものを見落とす。

| 等級 | データ | 失うと | RPO（許容損失） | RTO（復旧時間） |
|---|---|---|---|---|
| **C1 金銭** | `orders.*`, `pay.payment`, Outbox 4 種 | 売上紛争・精算不能・法的問題 | **≤ 5 分** | ≤ 1 時間 |
| **C2 アカウント** | `users.*`, `coupon.coupon` | ログイン不能、クーポン消失 | ≤ 1 時間 | ≤ 4 時間 |
| **C3 コンテンツ** | `product.*`（商品/カタログ）、MongoDB チャット | カタログ喪失、会話履歴の損失 | ≤ 24 時間 | ≤ 8 時間 |
| **C4 派生** | Elasticsearch インデックス、Redis キャッシュ | なし — **再生成可能** | バックアップ不要 | 再インデックス/ウォーミング |

> **C4 はバックアップしない。** ES インデックスは `POST /api/products/sync` による再インデックスで、Redis キャッシュはウォームアップで復元される。
> ただし Redis の**リフレッシュトークン**は例外 — 消失すると全ユーザーの再ログインが発生する（致命的ではないが認識が必要）。

## 2. PostgreSQL — PITR（中核）

C1（金銭）データの RPO 5 分を満たすには、**日次ダンプでは不十分**である。WAL アーカイブに基づく PITR が唯一の答えである。

### 2.1 構成
```
[プライマリ] --WAL ストリーミング--> [スタンバイ]        (ノード障害対策, docs/13 §2)
     └------- WAL アーカイブ ---> [オブジェクトストレージ(S3 など)]  (ポイントインタイムリカバリ対策, この文書)
     └------- 週次 base backup -> [オブジェクトストレージ]
```

- **pgBackRest** を推奨（増分・並列・検証を内蔵）。代替: WAL-G、barman。
- 保持: base backup 週 1 回 + WAL 連続 → **直近 14 日の任意の時点**に復旧可能。
- WAL アーカイブの周期を `archive_timeout = 60s` にすると、**最悪 RPO ≈ 60 秒**。

### 2.2 なぜパーティショニングがバックアップを助けるのか
[docs/09](09-postgresql-partitioning-sharding.md) で Outbox を月次パーティションにしたおかげで、古いパーティションは `DETACH` した後**バックアップ対象から除外**できる。バックアップのサイズと復旧時間が、データの総量ではなく**アクティブな区間に比例**するようになる。

### 2.3 k8s 環境
[CloudNativePG](../k8s/80-postgres-cnpg.yaml.example) はバックアップ/PITR を宣言的にサポートする:
```yaml
spec:
  backup:
    barmanObjectStore:
      destinationPath: s3://your-bucket/ecommerce-pg
      s3Credentials: { ... }
      wal: { compression: gzip }
    retentionPolicy: "14d"
```

### 2.4 クラスター内 PostgreSQL の PITR — `ops/29`(2026-11-29 修正)

本番 · 実習の PostgreSQL(`k8s/90`)は CNPG ではなく Deployment 一つ。PITR は `ops/29` が有効にする。

- 🐛 **修正前の欠陥**: アーカイブのパス `/var/lib/postgresql/wal_archive` にボリュームがなかった(データ PVC は `/var/lib/postgresql/data` だけ)— コンテナのファイルシステムなので `setup` の再起動 · 退避のたびにアーカイブが消えた。アーカイブコマンド(`test ! -f … && cp`)は同じ WAL を再送すると永遠に失敗し `pg_wal` がディスクを埋めうる、整理もなかった。本番で有効にする前に見つけた。
- 今: アーカイブは専用 PVC `pg-wal-archive`(ラベル `ecommerce.io/infra: postgres` — 本番は `apply -l` で適用)、gzip · 同じ内容なら再送成功 · 違えば失敗(上書きしない)· `.part` に書いて mv、`archive_timeout` 300 秒(RPO 上限)。`setup` はそのマウントがないか PostgreSQL が応答しなければ何も変えない。適用: 本番は `kubectl diff -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=postgres` で変わるのがマウント · PVC · CronJob だけかを見てから apply。整理は CronJob `wal-archive-prune`(毎日 04:20 UTC — 直近 8 日の base backup のうち最古のものが要る WAL だけを残し、印がなければ消さない)。`check` は PVC · 最後のアーカイブの経過 · 失敗数を見る。
- 訓練 `ACTION=drill`(実習のみ — 本番は `ALLOW_PROD=1`): 訓練 DB に 100 行 → base backup(`-X none` — WAL はアーカイブからのみ)→ 50 行 → 時刻 T → `DROP TABLE` → 一時 Pod がアーカイブで T まで復旧 → 150 行 · バックアップ後 50 行を確認 · RTO。クラスターの大きさが `DRILL_MAX_BYTES`(15GiB)を超えると始めない。
  - 2026-11-29 初回の実習訓練: 復旧サーバが最初の WAL で `FATAL: recovery aborted because of insufficient parameter settings`(`max_connections = 100` < primary の 300 — 実習の primary はコマンドラインの `-c max_connections=300` なので base backup の `postgresql.conf` にない)。今は primary の `max_connections` · `max_worker_processes` · `max_wal_senders` · `max_prepared_transactions` · `max_locks_per_transaction` をそのまま復旧 Pod の `postgresql.auto.conf` に付け、サーバが落ちたら待たずにすぐ失敗する(以前は 900 秒待ってから RTO 906 秒と表示した)。
- 同じディスクなのでディスク喪失は防げない — それはデータノードのスタンバイ(`ops/65`)· ノード外バックアップ(docs/22 §2)が担う。試験 `PitrArchiveTest`。

## 3. その他のストア

| ストア | 方式 | 周期 | 備考 |
|---|---|---|---|
| MongoDB | `mongodump` → オブジェクトストレージ、または Replica Set + oplog ベースの PITR | 1 日 1 回（+oplog） | C3 |
| Redis | RDB スナップショット（任意） | 1 日 1 回 | キャッシュは不要。**リフレッシュトークンのためだけに**検討 |
| Kafka | トピックのレプリケーション係数 ≥3 + 必要に応じて MirrorMaker2 | 常時 | Outbox が原本なので、**Kafka 自体のバックアップの優先度は低い** |
| 証明書/キーストア | **バックアップしない — 再発行が答えである**（[ops/07](../ops/07-issue-certificates.sh)） | — | 秘密鍵のバックアップは漏洩面を広げるだけである。発行手順がスクリプトで再現可能ならバックアップする理由がない（[docs/18](18-certificates.md)） |
| 設定（コード） | git | 常時 | ただし `k8s/20-secret.yaml` は gitignore — **別途バックアップが必要** |

## 4. 復旧シナリオ別の手順

### DR-1. 誤ってデータを削除（最もよくある）
`DELETE`/`DROP` がレプリカにも伝播した状態。
1. 事故時刻を特定（監査ログ・アプリケーションログ）。
2. **新しいインスタンス**に base backup を復元 → `recovery_target_time = '事故直前'` で PITR。
3. 復旧したデータから**該当テーブルだけ**を抽出して本番に反映（全体のロールバックでは、その間の正常な取引まで失う）。
4. C1 データなら Outbox/Saga の状態の整合性を確認（注文・決済状態の不一致を点検）。

### DR-2. プライマリノード障害
→ バックアップではなく**レプリケーションの failover** の領域 — 手順は **[docs/130](130-postgres-ha-runbook.md)**（今の本番: `ops/65-pg-standby.sh promote` + 昇格後の WAL アーカイブ確認 · 高可用性クラスタへ移した後: 自動）。~~`ops/promote-replica.sh`（docs/13 §2）~~ は昔の docker 時代の `postgres-replica` 用 — 使わない（2026-12-22）。

### DR-3. リージョン/クラスター全体の喪失
> 🕰️ 2026-12-22: クラスタのデータストア(k3s サーバーの state.db + トークン)は `ops/79-k3s-datastore.sh` でバックアップ · 復元する — ラボで復元し、オブジェクト · PV のノードとの結び付きが同じことを確かめた。サーバー 1 台を失った場合(ノードのディスクは残る)は最初から作らず、データストアを戻す — **[docs/132 §3 · §4](132-node-maintenance-and-loss-runbook.md)**。

1. 新規環境のプロビジョニング — [`k8s/`](../k8s/README.md) マニフェストでアプリケーション層を再構築。
2. PostgreSQL: オブジェクトストレージの base backup + WAL で復元（**ここが RTO の大部分**）。
3. MongoDB の復元、Kafka トピックの再作成（`ops/02-create-dlt-topics.sh`）。
4. Elasticsearch: バックアップの代わりに**再インデックス**（`ops/03-enable-es-search.sh`）。
5. シークレットの復元 → サービス起動 → `ops/06-smoke-test.sh` で検証。

### DR-4. 誤ったマイグレーションのデプロイ
Flyway 導入（[docs/09 P0](09-postgresql-partitioning-sharding.md)）以降、スキーマ変更はバージョン管理されている。
- 破壊的マイグレーション（DROP/ALTER）は**デプロイ前のスナップショット**が必須。
- 元に戻せない変更は PITR でしか復旧できない → 危険なマイグレーションの前後で base backup を強制する手順を設けること。

## 5. 必ず守るべき原則

1. **復元をテストしていないバックアップはバックアップではない。** → `ops/09-restore-drill.sh` を CI の週次スケジュールに設定した（`.github/workflows/build.yml` の `restore-drill` ジョブ）。人の記憶に頼らない。
2. **バックアップは本番とは異なる障害ドメインに置く** — 同じアカウント/リージョン/ディスクに置くと同時に失う。`BACKUP_ROOT` をオブジェクトストレージのマウントや別ボリュームに指定すること。
3. **バックアップの成功/失敗を監視する。** 黙って止まったバックアップが最も危険である → `observability/alert-rules.yml` の `backup-health` グループ:
   - `PostgresBackupStale` — 48 時間以内に成功なし
   - `PostgresBackupMetricMissing` — メトリクス自体がない（= 一度も成功したことがない）。「アラートが鳴らない = 正常」という錯覚を防ぐ
   - `PostgresWalArchivingFailing` — archive_command の失敗。放置すると `pg_wal` がディスクを埋めて DB が止まる
   - `MongoBackupStale`
   ops/08・10 の `METRICS_DIR` が node_exporter の textfile メトリクスを書き込む。

   > 🕰️ 今: `backup-health` は五つ — 上の四つ ＋ `MongoBackupEmpty`（ダンプが 1KB 未満）。本番ノードで `.prom` を読む node-exporter は 2026-10-24 から動いている（B-106 — それまではなく、`PostgresBackupMetricMissing` · `PostgresBackupStale` は鳴りようがなかった）。
4. **RPO/RTO を文書ではなく訓練結果で検証する。** → §0.1 に実測値を記載した。本番データで再測定して更新すること。

## 6. 導入順序 — 現在地

| 段階 | 内容 | 状態 |
|---|---|---|
| **1** | PostgreSQL base backup + WAL アーカイブ | ✅ [ops/08](../ops/08-backup-postgres.sh) — `ACTION=check` でサーバーの準備状態を点検、`ACTION=setup` で適用 |
| **2** | 復元訓練 1 回 + RTO 実測 | ✅ [ops/09](../ops/09-restore-drill.sh) — §0.1 |
| **3** | バックアップ失敗アラート | ✅ `backup-health` アラート 4 種 |
| **4** | MongoDB バックアップ | ✅ [ops/10](../ops/10-backup-mongo.sh) — ダンプ後に空のインスタンスへ復元し、ドキュメント数の照合まで |
| **5** | 定期訓練の定例化 | ✅ CI 週次スケジュール（`restore-drill`） |
| **6** | シークレット管理ツール（Vault/SOPS）への移行 | ❌ 残り — `k8s/20-secret.yaml` は依然としてリポジトリ外で手動管理 |
| **7** | オブジェクトストレージ連携（pgBackRest/WAL-G） | ❌ 残り — 現在のスクリプトはローカル/マウントパス基準。増分・並列バックアップが必要な規模なら pgBackRest に置き換え |

> ⚠️ **スクリプトがあることと、バックアップが動いていることは違う。** このリポジトリ内で検証したのは
> *手順が動作する*という事実である。皆さんの本番 DB に cron を設定し、`ACTION=check` が緑であることを
> 確認するまでは、実際のデータは依然としてバックアップされていない状態である。

> 🕰️ 今（2026-11-14）: 段階 3 のアラートは 5 種（§5）。本番の PostgreSQL は毎日のバックアップ · 週次の復元訓練が動いている（2026-10-13 から、実測 821MB · 3 分、訓練の DB 9 個 · 1 分 52 秒 — docs/22 §2）。段階 7（オブジェクトストレージ）はそのまま残り、代わりにノード外の保管は別の機械の rsync の受け取りで行う（docs/22 §2）。PITR は本番でまだ無効（`ACTION=setup ./ops/29` — 再起動が必要）。段階 6 はそのまま。
