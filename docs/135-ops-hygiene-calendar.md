# 135. 運用の衛生 — 定期点検の暦 · 観測スタックの変更の適用

> 🌐 日本語

作成 2026-12-23(ユーザー — 「文書を全部調べてランブックのないものを全部埋めて」) · 状態 ✅ この文書の日程 · コマンドはマニフェスト · スクリプトから読んだもの · ⚠️ は実習で未検証
関連: 警報ランブック — [docs/124](124-alert-runbook.md) · バックアップ — [docs/15](15-backup-and-dr.md) · [docs/22](22-alerting-and-backup-automation.md) · 秘密の交換 — [docs/134](134-secret-rotation-runbook.md) · ノード · k3s データストア — [docs/132](132-node-maintenance-and-loss-runbook.md) · デプロイ — [docs/85](85-release-deploy-runbook.md)

## 0. なぜこの文書か

周期作業が 30 以上の文書に散らばっていた — 「四半期ごとに復元訓練」は警報ランブックの一行に、「保管鍵の訓練」は docs/57 §24-1 に、観測スタックを立て直すコマンドはデプロイのチェックリスト(docs/85 §9-3 · §10-3)の中にだけあった。そして全数調査で**失敗しても誰も知らせない自動作業が二つ**(週次の復元訓練 · ノード外へのバックアップ取得)見つかった。前者には警報を付け(§1-3)、後者は人が毎週見る(§1-2)。

## 1. 定期点検の暦

### 1-1. 自動で回るもの — 人がすることは「警報が鳴ったら」だけ

| いつ(UTC) | 何を | どこで | 失敗したら |
|---|---|---|---|
| 毎日 03:00 | PostgreSQL の base backup(`postgres-backup`) | k8s/85 — 有効にするのは `ACTION=cronjobs ./ops/29-enable-pitr-in-cluster.sh`(マニフェストは `suspend: true`) | `PostgresBackupStale`(48 時間) · `PostgresBackupMetricMissing` |
| 毎日 04:00 | MongoDB のダンプ(`mongo-backup`) | k8s/85 | `MongoBackupStale` · `MongoBackupEmpty` |
| 毎日 04:20 | WAL 保管の整理(`wal-archive-prune`) | k8s/90 — 本番は `ACTION=prune ./ops/29…`(主 DB の実際の保管 PVC で) | 整理が止まると保管 PVC が埋まり、結局 `PostgresWalArchivingFailing` |
| 月 05:00 | 復元訓練(`restore-drill`) — 最新の base backup を展開して起動し DB ごとのテーブル数 | k8s/85(同じ `ops/29` で有効に) | **`RestoreDrillStale`(8 日)** — 2026-12-23 追加(§1-3) |
| 毎日 06:30 · 07:00、日 08:00 | ノード外バックアップの取得 · デプロイ前バックアップの取得 · Google ドライブのコピー | **保管マシン**の systemd ユーザータイマー | ⚠️ **警報なし** — §1-2 の週次確認 |
| 毎日 20:00 | 本番トラフィック試験(`ops/70`) | 本番ノードのタイマー(docs/106) | `DailyLoadMissing` · `DailyLoadAborted` · `DailyLoadRegression` |
| 6 時間ごと(起動 30 秒後に初回) | アウトボックスのパーティション作成 · 保持 | order · pay · cart · user · delivery の中(docs/124) | `OutboxPartition*` · `OutboxRowsLandingInDefaultPartition`(六つ) |
| 毎日 | 決済元帳の照合 | order(docs/127) | `LedgerReconcileStale` · `LedgerReconcileMismatch` |
| 90 日 · 30 日前に更新 | サービスの身元証明書 | cert-manager(`ops/39`, k8s/96) — Reloader が再起動 | ⚠️ 期限切れの警報なし — §1-2 の四半期確認 |
| — | k3s サーバーのデータストアのバックアップ | **まだない** — `ops/79` はあり、周期は提案だけ(docs/132 §3) | — |

### 1-2. 人がすること

| 周期 | 何を | コマンド | 記録 · 次 |
|---|---|---|---|
| **週 1 回**(月) | ノード外バックアップが実際に取れたか — 警報がない | 保管マシンで `systemctl --user list-timers 'ecommerce-*'`(前回の実行時刻) → `journalctl --user -u ecommerce-backup-pull.service --since -8d \| tail -5`(デプロイ前 · Google ドライブも同じ要領、名前は `ecommerce-predeploy-pull` · `ecommerce-backup-gdrive`) | 失敗なら docs/22 §2 |
| **四半期** | 保管(オフライン)age 鍵の復旧訓練 | `./ops/62-secrets-sops.sh drill <保管鍵ファイル>`(docs/57 §24-1) | その表に日付。次は 2027-02 ごろ |
| **四半期** | 秘密の交換点検 | `./ops/62-secrets-sops.sh rotation` → ⏰ のキーは [docs/134](134-secret-rotation-runbook.md) §2 | 最初の ⏰ は 2027-02-17 ごろ |
| **四半期** | 資格情報が実際に通るか | `./ops/27-check-secret-drift.sh` | 終了 0 |
| **四半期** | 時点復旧(PITR)までできるか — 週次訓練は base backup を展開するだけ | `./ops/09-restore-drill.sh`(docs/124 `PostgresBackupStale`) | docs/15 |
| **四半期** | 証明書の期限 | `./ops/39-cert-manager.sh check`(サービスの身元 — Ready · 期限 · 次の更新) · `./ops/38-issue-service-identities.sh check`(手で発行しているなら) · CA は `ops/07`(10 年) | 期限 30 日以内ならそのスクリプトで |
| **四半期** | 実際の決済経路(sandbox) | docs/109 の ③ — 決済関連のデプロイ · 決済会社のキー交換の後にも | docs/109 |
| デプロイごと | 観測スタックはデプロイの**後**に | §2 | — |

### 1-3. 2026-12-23 に埋めたもの — 週次復元訓練の成功指標

`restore-drill` は失敗すると Job が Failed で残るだけだった — このクラスタは kube-state-metrics を置いていないので **Job の失敗を見る警報がない**。バックアップ CronJob と同じ方式で直した。

- 通過したらノードの `/var/lib/node_exporter/restore_drill.prom` に `ecommerce_restore_drill_last_success_timestamp` · `ecommerce_restore_drill_tables` を書く(node-exporter の textfile — バックアップ指標と同じディレクトリ · 同じ権限処理 `prepare-metrics`)。指標を書けなくても訓練は通過で終える。
- 警報 `RestoreDrillStale` — 8 日以上通過がなければ(warning、`for: 1h`)。指標がまったくなければ(訓練を有効にしていない)鳴らない。
- 確認: promtool テスト(`platform-rules.test.yml` — 9 日目なら鳴り、2 日前の通過なら静か) · 閾値を壊すと失敗 · 実習の API サーバーに `kubectl apply --dry-run=server` 通過。⚠️ 実習にはバックアップ CronJob がないので成功経路は回せていない — 本番に適用したあと、次の月曜 05:00 以降に `curl -sG localhost:9090/api/v1/query --data-urlencode 'query=ecommerce_restore_drill_last_success_timestamp'` で見る。

## 2. 観測スタックの変更の適用(本番ノード)

観測スタックはクラスタの外、本番ノードの docker compose。**いつも二つのファイル**(`docker-compose-observability.yml` + `docker-compose-observability.oci.yml`) — 基本ファイルだけで起動すると Prometheus が開発 PC の設定に戻り、サービスの指標が途切れて `ServiceDown` が鳴る。

| 替えたファイル | 作り直すコンテナ | 確認 |
|---|---|---|
| `observability/alert-rules.yml` · `prometheus.oci.yml` | `prometheus` | `curl -s localhost:9090/api/v1/rules \| python3 -c 'import json,sys; print(sum(len(g["rules"]) for g in json.load(sys.stdin)["data"]["groups"]))'` がリポジトリのルール数と同じ |
| `observability/blackbox.yml` | `blackbox-exporter`(+ `prometheus`) | `curl -s localhost:9090/api/v1/targets \| grep -c '"health":"up"'` |
| `observability/loki-rules/*` | `loki` | `curl -s localhost:3100/prometheus/api/v1/rules \| head -c 200` |
| `observability/alertmanager.yml` | `alertmanager` | `./ops/17-configure-alert-receivers.sh` で受信先を確認(docs/22) |
| `observability/grafana/…` のダッシュボード | なし — Grafana がファイルを読み直す(約 10 秒)。見えなければ同じ二つのファイルで `restart grafana` | 画面 |
| `otel-collector.yml` · `jaeger.yml` · `alloy-config.alloy` | そのコンテナ | `./ops/05-check-observability.sh` |

```bash
# 0) 替える前に — リポジトリでルールのテスト(ローカル · CI と同じコマンド)
docker run --rm -v "$PWD/observability:/o" --entrypoint promtool prom/prometheus:v2.53.0 check rules /o/alert-rules.yml
for t in observability/tests/*.yml; do docker run --rm -v "$PWD/observability:/o" --entrypoint promtool prom/prometheus:v2.53.0 test rules /o/tests/$(basename $t); done
# 1) 本番ノード — チェックアウトをそのコミットに合わせてから
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d --force-recreate prometheus
# 2) 確認 — 上の表。そして docker ps の STATUS が「Up 数秒」か(下の落とし穴)
```

- 🔴 **`--force-recreate` を抜くと何も起きない**(2026-11-19)。替わったのはマウントされたファイルだけなので compose はコンテナをそのままにする — `docker ps` が `Up 3 weeks` なら 3 週間前の設定。そしてこの Prometheus は `/-/reload` が無効(`Lifecycle API is not enabled`) — 読み直させる道は作り直すことだけ(docs/85 §9-3)。
- ⚠️ **新しい指標を見るルールは、その指標を出すイメージがデプロイされた後に** — 先に上げると `…MetricsMissing` が鳴る(docs/93 ③)。今回の `RestoreDrillStale` は指標がなければ鳴らないので順序は関係ない。
- 作り直す間(数秒)そのコンテナの収集 · 評価が空く — `for:` の長い警報は最初から数え直す。
- 指標エージェント(クラスタ内)は `ops/28` がデプロイの最後に再起動する — その行がなければ `kubectl -n ecommerce rollout restart deploy/metrics-agent`。

## 3. しないこと

- 観測スタックを基本ファイル一つで `up` — 本番の設定が消える。
- ルールファイルを直して `--force-recreate` なしで「適用された」と見なす。
- 警報のない自動作業(§1-1 の ⚠️)を「静かだから大丈夫」と見なす — 静かなのが正常か失敗か区別できない。

## 4. 残り

- **ノード外バックアップ取得の失敗警報** — 保管マシンには Prometheus がない。取得時刻を本番側の指標へ送り返すか(例: 本番ノードの textfile へ)、失敗時に Discord へ直接知らせる道のどちらか。
- **証明書の期限警報** — cert-manager の指標(`certmanager_certificate_expiration_timestamp_seconds`)を指標エージェントが集めるようにすれば警報にできる ⚠️ 未確認(今収集対象かは見ていない)。
- **k3s データストアのバックアップ周期**(docs/132 §3) — 入れたら §1-1 の表に一行 · 成功指標。
