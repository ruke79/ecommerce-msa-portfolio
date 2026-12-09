# 114. PostgreSQL のプライマリをアプリのノードから切り離す — 計画

> 🗓️ 2026-12-06 作成 — 計画。2026-12-07 B に決定 · DB ノード(A1 2 OCPU / 16GB)作成 · `ops/45 --role db` · `db-disk`(§4-0)。やるかどうかは HPA 3 回目([docs/107 §7](107-hpa-trial-app-node.md))の数字で決め、やるなら **PG ベースライン v2 の前**に行う(PostgreSQL · ES の比較を同じインフラで — [docs/111](111-search-measurement-queries.md) · [112](112-es-product-search-design.md))。
> 関連: [22 バックアップ](22-alerting-and-backup-automation.md) · [13 §2 レプリケーション · 昇格](13-secrets-dbha-es-search.md) · [15 バックアップ · DR](15-backup-and-dr.md) · [89 規模拡張](89-scale-out-migration-plan.md) · [86 自前データセンター](86-self-hosted-datacenter.md) · 97 CDC 障害試験(同じ再起動に `wal_level` を入れるか)。

## 0. 要約

| | 決めたこと(案) |
|---|---|
| なぜ | プライマリがアプリ 13 個 · Kafka · Redis · 観測スタックと**一つのノード(Ampere)**で CPU · ディスク · メモリを分け合う — CPU requests はほぼ満杯、同じディスクの書き込み停止、DB のメモリ上限 3Gi(§1) |
| やるか | **やる — B(2026-12-07 利用者の決定)**: HPA 3 回目の判定は C(DB · ディスクはボトルネックではなかった、§2)だったが、本番と同じ構成で試験するには(PG ベースライン v2 · ES 比較 · オープン前 docs/110)プライマリがアプリから離れている必要がある — 運用経験の面でデータノードを大きくする代わりにノードを増やす。順序は配送 · 決済の実習 → 切り替えリハーサル → 本番切り替え(§8) |
| どうやって | 推奨 **B — 新しい DB ノードにプライマリ**、スタンバイはデータノードのまま、ES の場所(データノード)もそのまま(§3) |
| いつ | HPA 3 回目 → 決定 → 実習リハーサル → 本番切り替え(+ PITR の再起動を同じ窓に) → **PG ベースライン v2**(v2a → 2 文字断片の充填 → v2b、docs/111 §2-8) → 配送 · 決済の実習 → 17TRACK → ES(§8) |
| 停止 | 計画された切り替え一回 — 書き込み停止数分(§4)。客の少ない時間 · バックアップ窓(02:00 〜 06:00 UTC)の外 |
| 戻し | 新しいプライマリで書き込みを再開する**前まで**だけ旧プライマリに戻る。再開後は前へ直す(§4-4) |

## 1. 今 · 根拠

| ノード | 大きさ | 載っているもの |
|---|---|---|
| Ampere | A1 4 OCPU / 24GB(無料枠すべて) | k3s サーバー · アプリ 13 個 · **PostgreSQL プライマリ**(上限 3Gi · `shared_buffers` 1GB · `effective_cache_size` 2GB、k8s/90) · Kafka · Redis · 観測スタック(docker) · バックアップ PVC · WAL アーカイブ PVC(local-path = このディスク) |
| データノード | A1 2 OCPU / 12GB(テイント `ecommerce.io/data`) | PostgreSQL スタンバイ(docs/22 · `ops/65`) · オートコンプリートの Redis · 流入制限の Redis(2026-12-06 デプロイ) · **ES の予定地**(docs/112 §8 A) |
| アプリノード | 4 vCPU / 24GB | HPA 実験のときだけ起動(docs/107) |
| 自宅ノード | — | frontend 1 個(docs/102) |

根拠(すでに測ったもの):
- **CPU**: Ampere の CPU requests 3.8 〜 4.0 / 4(docs/107 §1) — DB は requests の外の実際の使用量でアプリと競う。
- **ディスク**: HPA 2 回目(2026-11-30)に共用 Redis の `write()` が最大 734ms 止まった(`aof-write-alone` — 別の何かがディスクを握った、犯人は不明、docs/107 §7)。同じディスクに PG · Kafka · Loki · Prometheus · docker イメージ、使用率 91%(2026-12-05)。
- **メモリ**: バッファが冷たいとフィルター検索 1 〜 2 秒(docs/111 §3 · README「正直に」) — DB 上限 3Gi で `shared_buffers` をこれ以上大きくする余地がない。

測っていないもの: この三つのうちどれが天井を止めているか。だから §2 で先に測る。

## 2. やるかを決める — HPA 3 回目で一緒に測るもの

本番の node-exporter は textfile 専用なので(B-106)ディスクの指標がない — 長時間実行(階段 100 · 60 分)の間、Ampere で手で残す。

```bash
sudo apt-get install -y sysstat                     # なければ
iostat -dx 5  > ~/hpa3-iostat.log  &                # デバイスごとの %util · r_await · w_await
pidstat -d 5  > ~/hpa3-pidstat-d.log &              # プロセスごとのディスク書き込み(誰がディスクを握ったか)
pidstat -u 5 -C postgres > ~/hpa3-pidstat-pg.log &  # PostgreSQL プロセスの CPU
# DB 接続数(1 分ごと) — max_connections 100、2026-12-06 Pod 1 個ずつで 52: HPA でアプリの接続が倍近く → 100 付近になりうる
while sleep 60; do date -u +%T; kubectl -n postgres exec deploy/postgres -c postgres -- psql -U postgres -Atc \
  "SELECT usename, count(*) FROM pg_stat_activity GROUP BY 1 ORDER BY 2 DESC"; done > ~/hpa3-pgconn.log 2>&1 &
# 終わったら: kill %1 %2 %3
```

同じ時間帯を Prometheus で(クエリは docs/107 §7 · docs/91 §4-1 の天井表と同じもの): catalog の `hikaricp_connections_pending` · サービス別 p99 · 5xx、Redis のレイテンシーモニター(`LATENCY LATEST`)。

判定(案):

| 見えるもの | 意味 | 決定 |
|---|---|---|
| 5xx · p99 が崩れた瞬間にディスク `%util` ≥ 80% か `w_await` ≥ 50ms、その瞬間の `pidstat -d` の上位に postgres | ディスクを DB が握る | **B** |
| catalog の接続待ち > 0 が続き、postgres の CPU が 1 コアを超えて張り付く | DB の CPU | **B** |
| ディスクを握るのが Loki · Prometheus · docker | DB ではなく観測スタック | DB はそのままにして**観測スタックを移す**(この文書の外 — 別に計画) |
| どれでもなく 3 回目が SLO 内 | 今のボトルネックではない | **C** — ES 比較までそのまま、オープン前(docs/110)にもう一度 |

**3 回目の結果 — 判定 C(2026-12-06、[docs/107 §7-1](107-hpa-trial-app-node.md))**: 段 100 · 60 分 5xx 0.000% · p99 28ms(SLO 内)。上の表の四つのどの行にも当たらない — ディスク平均 `%util` 13 〜 15% · `w_await` 2.3ms、postgres CPU 平均 0.31 コア(最大 0.70、1 コアを超えて張り付いたことはない)、catalog コネクション待ち最大 6(短く)、DB 接続最大 45(アプリ Hikari の合計 — `max_connections` は上げない)。ディスクが 84 〜 90% の二つの瞬間(15:07 · 15:47、読み取り)は客の負荷ではなく**フィルターメニューの再計算**(新しい catalog Pod の `FacetWarmer` — 6 時間過ぎたメニュー、毎時の回ごとにその分)で、その時も 5xx 0。DB を切り離してもその読み取りは新ノードのディスクへ移るだけで消えない → **DB はそのまま、メニュー再計算を軽く**(2026-12-07 決定 — 周期 6 → 24 時間 · Redis の寿命 24 → 48 時間、デプロイ待ち · PG ベースライン v2 の前に; 根本は ES 集計 docs/112 P2)。PITR `ACTION=setup`(再起動)は切り替えの窓がなくなったので別の窓で(客の少ない時間 · デプロイ前バックアップの後)。見直すとき: オープン前(docs/110)または ES 比較の後。

## 3. 選択肢

| | 方法 | 良い点 | 引っかかる点 |
|---|---|---|---|
| A | スタンバイを昇格して**データノードをプライマリに**、Ampere をスタンバイに | 新しいノードなし | 2 OCPU / 12GB にプライマリ + ES(予定) — ES を別の場所に移す必要があり、Ampere がスタンバイなので Ampere のディスク競合は残る |
| **B(推奨)** | **新しい DB ノード**にプライマリ、スタンバイはデータノードのまま | 隔離が一番きれい · ES の場所そのまま · Ampere から DB の CPU · ディスク · メモリが抜ける | 費用(Ampere が無料枠を使い切っているので新しいノードは有料 — 価格は OCI の価格表で確認) · ノードを一つ多く管理 |
| C | ES 比較まで今のまま | 比較の条件が変わらない · 作業なし | §1 のボトルネックを抱えたまま |
| (参考) | マネージド PostgreSQL(OCI Database with PostgreSQL) | バックアップ · 昇格を任せられる | 費用 · 拡張(pg_trgm など)と Flyway の所有者の確認 · 今のツール(ops/65 · ops/29)をやり直し — 今回の範囲外 |

B の新しいノード(案):
- A1.Flex **2 OCPU / 16GB**(DB 上限 12Gi · `shared_buffers` 4GB を狙う — 商品表 979MB · インデックスがメモリに入るように)、同じ VCN · サブネット(遅延 〜0.2ms)。
- **データはブートボリュームではなく別に付けたブロックボリューム**(性能レベルを別に選べ、ノードを作り直してもボリュームは残る) — local-path のパスをそのボリュームに。
- テイント · ラベル `ecommerce.io/db`(アプリが載らないように — データノードの `ecommerce.io/data` と同じ形)。
- ファイアウォール二重(セキュリティリスト + インスタンスの iptables)は docs/107 §3-2 と同じ順序。

## 4. 切り替え手順(B) — 計画されたプライマリの交代

`ops/65 promote` は**障害用**(プライマリが Ready なら拒否する)。計画された切り替え(switchover)には新しいコマンドが要る(§5)。

### 4-0. DB ノードの準備(2026-12-07 — ノード作成済み · 参加前)

- **A1(arm64)のみ** — 物理レプリケーション(ストリーミング · `pg_basebackup`)は同じアーキテクチャ同士でしかできない(Ampere · データノードは arm64)。コンソールは A1 の空きがないと形を E5(x86)に変えてしまう — 上限(A1 残りコア 244 · メモリ 1,630GB)は問題ではなく、東京 A1 の**空き**不足だった。`ops/26-oci-launch-retry.sh`(`OCI_OCPUS=2 OCI_MEMORY_GB=16 OCI_DISPLAY_NAME=db-node`、データノードと同じサブネット · Ubuntu 24.04 Minimal aarch64)で確保できた。
- データ用ブロックボリューム(100GB · VPU 10)を db-node に付ける(paravirtualized — iSCSI コマンド不要)。
- ファイアウォール二重 — docs/107 §3-2 のとおり: db-node はサブネット · 自宅 51820/udp の二行、Ampere は db-node のプライベート IP の 10250 · 51820 · 6443 の三行(データノードの行の直後)、メモリと `/etc/iptables/rules.v4` の両方。保存ファイルを直したら `sudo sh -c 'iptables-restore --test < /etc/iptables/rules.v4'`(リダイレクトは sudo の外なので `sudo iptables-restore --test < …` は Permission denied)。⚠️ 変数が空のまま `sed` を回して `-A INPUT -s  -j ACCEPT` が保存ファイルに入った(2026-12-07) — そのまま再起動すると `iptables-restore` がファイル全体を拒否する。バックアップに戻し、値を `echo` で見てからやり直す。
- db-node 内でボリュームを local-path の場所に(参加の**前** — k3s がその場所を使い始めると拒否される):
  ```bash
  ./ops/45-multinode.sh db-disk /dev/sdb          # 点検 · 計画のみ
  ./ops/45-multinode.sh db-disk /dev/sdb --yes    # ext4 ラベル ecommerce-db → /var/lib/rancher/k3s/storage (fstab UUID · noatime · nofail)
  ```
  ディスク全体 · パーティションなし · ファイルシステム署名なし · マウントなし · 20GiB 以上 · 場所が空 — 一つでも外れれば消さない(同じ日にデータノードへ別ノードのブートボリュームを一時的に付けた — ラベルが同じ `cloudimg-rootfs` でデバイス名を取り違えやすい)。
- Ampere で `join-file --role db`(参加と同時に `ecommerce.io/db=true:NoSchedule` テイント · ラベル — データノードの `ecommerce.io/data` と別キーなので、データノード向けインフラ(スタンバイ · 流入制限 Redis · 自動補完 Redis · ES)も来ない) → db-node で実行 · 削除 → `prepare db-node --role db` → `check`。
- SSH: 他のノードと同じ鍵にそろえる(作成時に別の公開鍵を入れたら、停止したノードからブートボリュームを外して別ノードに付け `authorized_keys` に一行 — 2026-12-07; ⚠️ `volume-attachment detach` の `--wait-for-state` は作業状態 `SUCCEEDED` で、`DETACHED` ではない)。

### 4-1. 事前(停止なし)

1. 新しいノードを作って join(§4-0、役割 `db`)。
2. 新しいノードに**二つ目のスタンバイ**(ストリーミング · 自分のスロット) — プライマリに追いつかせておく。データノードのスタンバイはそのまま。
3. デプロイ前のバックアップ · ノード外のコピーを確認(docs/72 §3)。
4. 実習で同じ順序を一度(§6)。

### 4-2. 切り替え(書き込み停止数分)

| 順序 | すること | 確認 |
|---|---|---|
| ① | 書くサービスを止める — 注文 · 決済 · カート · ユーザー · クーポン · 配送 · 通知 · catalog の書き込み(方法は §5 — 読み取りだけ開けておくか) | アウトボックス STARTED 0 · 接続の書き込みトランザクション 0 |
| ② | 新しいスタンバイの遅延 0(`pg_stat_replication` の replay_lsn = プライマリの現在の LSN) | 0 バイト |
| ③ | 新しいノードを昇格 | `pg_is_in_recovery = f` |
| ④ | Service `postgres` を新しいノードへ(アプリの設定は Service 名のまま — 変えるものなし) | アプリ再起動 · Hikari 再接続 · サービスの health · 指標 11 up |
| ⑤ | データノードのスタンバイが**新しいプライマリに従うように**(接続情報 · スロット · 新しいタイムライン) — 追従できなければ作り直す(`pg_basebackup`) | `pg_stat_replication` にデータノード |
| ⑥ | 書き込みを再開 · スモーク(`ops/28` のスモークの形 · 注文一件) | サイト 200 · 注文 · 決済 · アウトボックスの流れ |

### 4-3. 同じ窓に入れるもの(再起動を一回に)

- **PITR `ACTION=setup`**(先送りしていた再起動 — `archive_mode`、docs/15 §2.4): 新しいプライマリを最初に起動するときに有効にする。WAL アーカイブの PVC は新しいノード(ブロックボリューム)に。
- **バックアップ CronJob**(k8s/85 — `ACTION=cronjobs ./ops/29` でだけ)の PVC · ノード選択を新しいノードに。ノード外の取得はアドレスだけ。
- **`wal_level=logical`**(CDC — docs/97): 本番で CDC を有効にする計画がそのときあれば一緒に。なければ入れない(WAL が増える)。
- スタンバイ監視(`postgres-standby` アラート · `pg_standby.prom`)の対象の名前。
- **`max_connections`**(今は 100 · 既定値 — 2026-12-06 接続 52): HPA 3 回目の最大接続数(§2 `hpa3-pgconn.log`)が 90 を超えたら上げる(再起動が必要なのでこの窓に)。スタンバイも同じ値以上でないと復旧 · 複製が止まる(docs/15 §2.4 — 訓練の `insufficient parameter settings`)。
- 2026-12-06 のディスク: Ampere 96G のうち空き 16G · DB 8.98GB — PITR 訓練(`ACTION=drill`)は DB 分を一時的に展開するので、その前にデプロイ前バックアップを整理(ノード外のコピーを確認後 `MIN_AGE_DAYS=1 ops/63 prune`、〜15G)。

### 4-4. 戻し

- **⑥(書き込み再開)の前**: Service を旧プライマリ(Ampere)に戻して書き込みを開く — 旧プライマリは ① から書き込みがないので失うものはない。だから旧プライマリは確認が終わるまで**消しも起動もしない**(プライマリ二つ — スプリットブレイン)。
- **⑥ の後**: 戻すとその後の書き込みを失う — 前へ直す。本当に戻す必要があれば、新しいプライマリを元に Ampere にスタンバイを作り直し、計画された切り替えを逆に。

## 4-5. ツールでの手順(2026-12-07 — k8s/92 · ops/74)

§4-2 の表は最初の計画。実際のツールは **Service を変えない** — 同じ名前の Deployment `postgres` を DB ノード · 新しい PVC へ移す。だから Service `postgres`(セレクター app=postgres) · アプリ設定 · `deploy/postgres` を呼ぶ運用スクリプト(ops/29 · 32 · 34 · 48 · 53 · 57 · 69 · 72 · limit-set · name-search-explain)はそのまま。

| 順序 | コマンド | 停止 |
|---|---|---|
| 事前 | `TARGET=db ./ops/65-pg-standby.sh prepare` → `apply` → `check` — DB ノードに二つ目のスタンバイ(`postgres-db` · スロット `standby_db` · PVC `pg-db-data` · 上限 12Gi · `shared_buffers` 4GB)。初回の受け取り約 9GB | なし |
| 事前 | `./ops/74-pg-switchover.sh check` — 複製 streaming · 遅延 · DB ノード Ready | なし |
| 切り替え | `./ops/74-pg-switchover.sh run`: ① 元のテンプレートを保存(`~/.ecommerce-msa/pg-switchover/`) ② 書き込み停止(`default_transaction_read_only` · 60 秒で終わらない書き込みトランザクションは切る) ③ CHECKPOINT 後の LSN まで新スタンバイが再生(追いつかなければ書き込みを再開して止まる) ④ データノードのスタンバイのスロット `standby_oci2` を新側に先に ⑤ 旧主 DB を 0(fast shutdown — 最後の WAL まで送る) · 新側の受信 = 再生を確認 ⑥ 新スタンバイを 0 ⑦ Deployment `postgres` のテンプレート → DB ノード · `pg-db-data` · `pg-db-wal-archive` · 12Gi · `/dev/shm` 1Gi(まだ復旧中) ⑧ 昇格 = 書き込み再開 | 書き込みだけ ②〜⑧(数分)、読み取りは ⑤〜⑦ の間止まる |
| 確認 | スモーク(サイト · 注文一件 · health · 指標 11) → `./ops/74-pg-switchover.sh finish`(データノードのスタンバイのスロット active · `postgres-db` の Deployment だけ削除 — PVC は主 DB のデータ) | なし |
| 同じ窓 | `ACTION=setup ./ops/29-enable-pitr-in-cluster.sh`(PITR — 再起動一回) | 数十秒 |
| 後 | k8s/90 の postgres ブロックを新しい形でコミット(それまではそのブロックを apply しない — 旧ノード · 旧 PVC = 旧データ) · 一日後に旧 PVC(`pg-data` · `pg-wal-archive`)を整理 | なし |

- **戻しの境界は ⑧(昇格)**: その前なら `./ops/74-pg-switchover.sh rollback` — 保存したテンプレートで旧主 DB を再起動し書き込みを開く(新スタンバイは 1 に戻す)。昇格後は拒否(FORCE=1 のみ) — 前へ直す。
- 段階はファイルではなくクラスターから読む(テンプレートが DB ノードか · 復旧中か) — 途中で切れても `run` をもう一度回せば続きから、済んだ段階は二度としない。
- ノード間の Pod 通信が先 — 2026-12-07 参加直後の `ops/45 check` で db-node だけ行き来できなかった: WireGuard のハンドシェイクは成功、OCI イメージの FORWARD REJECT が `FLANNEL-FWD` の上にあった → Pod 帯域の二行(docs/107 §3-2 (ウ-2))。これが解けるまでは `apply` の初回受け取りからできない。
- 試験: `PgSwitchoverScriptTest`(8 — 順序 · 遅延失敗 · 受信 ≠ 再生 · 開始条件 · 戻し三つ · finish) · `PostgresDbNodeManifestTest`(5 — PVC · ノード · メモリ · スロットが ops/74 · ops/65 と同じ) · `PgStandbyScriptTest` +2(TARGET=db)。

## 4-6. 運用での切替結果(2026-12-08 12:1x 〜 12:35 UTC — ユーザーが運用ノードで、段階ごとに判定)

| 段階 | 結果 |
|---|---|
| `check` | before · DB ノード Ready · 新スタンバイ streaming · 遅延 0 バイト |
| `run` | 書き込み停止 → 開いた書き込み 0 → 再生 ≥ `19/E3000F88` → スロット `standby_oci2` を新側に → 旧主 DB 0 → **受信 = 再生 = `19/E3001000`**(旧主 DB の最後の WAL) → 新スタンバイ 0 → テンプレート → 昇格・書き込み再開。新主 DB Pod 開始 12:13:10 UTC |
| スモーク | Pod 異常 0 · メトリクス 12 up · アプリの接続エラーは切替の瞬間だけ(1 分窓で 8 サービス 0) · サイト 200 · 検索 0.49 秒 · **注文 1 件(12:20:29 UTC · 振込案内 12:22:37) — 新主 DB(`pg_is_in_recovery = f`)にそのアウトボックス行** |
| `finish` | 🐛 最初は「段階 before」で拒否 — 下記。直した後、データノードのスタンバイのスロット active · `postgres-db` Deployment 削除(PVC は残す) |
| PITR | `ACTION=setup ./ops/29` — アーカイブ PVC `pg-db-wal-archive` · 合格 9 · 失敗 0 · 再起動後もデータノードのスタンバイは streaming |

- 🐛 **テンプレートの nodeSelector が空になった** — `run` の strategic パッチが nodeSelector を `{"$patch": "replace", "ecommerce.io/db": "true"}` で送ったが、k3s v1.30 は一緒に入れたキーまで消した。段階は nodeSelector で読むので `before` → `finish` 拒否。Pod は local-path PV のノード条件で db-node に起動した(データの危険なし)。運用は手で JSON パッチ(`op add /spec/template/spec/nodeSelector`、再起動 1 回) → `check` promoted → `finish`。修正: nodeSelector は JSON パッチでマップごと(旧主 DB 0 のときに先に — Pod は 1 回だけ起動) · 変更後にテンプレートを読み直し、違えば昇格前に止める。試験 `PgSwitchoverScriptTest`(偽 kubectl が運用と同じく `$patch` でキーを消す — 旧方式なら 6 件失敗)。
- **後片付け — 2026-12-09 に六つすべて完了**(以下はその記録): ① ✅ k8s/90 の postgres ブロックは旧形のまま(新クラスタ ops/13 用 — 運用・実習にそのまま apply 禁止、ブロック冒頭 ⛔) · 運用の新しい形はオーバーレイ `k8s-overlays/postgres-db-node`(ノード · テイント許容 · バッファ 4GB · キャッシュ 10GB · 500m / 6Gi · 上限 12Gi · /dev/shm 1Gi · PVC 二つ · 整理 CronJob の PVC · 旧 PVC を除く — 値は ops/74 の既定値、試験が照合)、描画・比較・適用は `ops/74 render | diff | apply-manifest`(適用は昇格後 · バックアップ窓の外 · 差分を見せて尋ねる · そのラベルだけ、2026-12-09) — 運用と `kubectl diff` **差分なし**(旧形だと pg-data · 3Gi · 1GB に戻る差分が出る) ② `wal-archive-prune` CronJob が旧 `pg-wal-archive` を見ている — 新アーカイブ(`pg-db-wal-archive`、db-node)は整理されない: PVC と許容(ecommerce.io/db)を直す → ツール `ACTION=prune ./ops/29-enable-pitr-in-cluster.sh`(k8s/90 からその CronJob だけを取り出し claimName を主 DB の実際のアーカイブ PVC に、check は食い違いを失敗と数える · 復旧訓練 Pod も db 許容、2026-12-09) — ✅ 適用 12-09 03:10 UTC(適用前の check が運用でまさにこれを捕まえた)、04:20 初回 db-node · 30 → 5 個 ③ ✅ 12-09 03:00 UTC の `postgres-backup` 新主 DB で成功(base 1.87GB · 6 分) ④ ✅ 旧 PVC(`pg-data` 9.5GB · `pg-wal-archive` 空、Ampere)削除 12-09 04:50 UTC — ディスク 91 → 81%。PC へは移さない(切り替えは書き込み損失なしで新主 DB · スタンバイ · base backup に全てあり、PGDATA は arm64 なので x86 の PC では起動できない)。ノード外のコピーは毎日取る(12-09 の base まで) ⑤ 復元訓練 — ✅ 週次 `restore-drill` を手で一回(12-09 11:13 UTC、`create job --from=cronjob/restore-drill`): 12-09 03:00 のバックアップ(新主 DB の初 base — timeline 2 · redo 19/FB000028)が復元され DB 11 個 · ユーザーテーブル 128 個を読めた。✅ 時点復旧訓練 `ALLOW_PROD=1 ACTION=drill ./ops/29`(新版 — 一時フォルダ、12-09 11:56 UTC): base backup 約 5 分 → T まで WAL 再生 · 150 行(バックアップ後の 50 行を含む) · DROP TABLE 前のまま · RTO 3 秒(復旧サーバ起動 → 昇格)、通過 5 · 失敗 0。その前の二回は二つの端末で 1 分差で同時に走らせ互いの訓練 DB · drill/ を消して失敗('stop point is before consistent recovery point') → drill の同時実行を防止(訓練 DB 名がロック — 事前に DROP せず CREATE のみ · 走っている pitr-drill Pod があれば拒否) ⑥ ✅ PG 基準線 v2a(docs/111 §2-8 · §3 — 12-09 12:24 UTC、2 文字断片の埋め込み前): 210 リクエストすべて 200 · 価格帯 503 19 行 → 0 · 名前 NX 2.1 → 1.14 秒。

## 5. 作るもの(決定の後) — 2026-12-07 §4-5 として作った(書き込み停止は (イ) DB の `default_transaction_read_only` だけ、ゲートウェイの 503 は入れていない)

| 何 | 内容 |
|---|---|
| `ops/65 switchover` | §4-2 の ①②③⑤ — 遅延 0 を待ち、プライマリが書き込み中なら拒否、旧プライマリを止めたまま置く(戻しの場所) · flock · 済んだ段階はやり直さない(ops/65 の他のコマンドと同じ規則) |
| 書き込み停止の方法 | (ア) 書く Deployment を 0 に · (イ) DB を `default_transaction_read_only` に(アプリは読み取りだけ — 書き込み要求はエラー) · (ウ) ゲートウェイで書き込み経路を 503。推奨 (イ)+(ウ) — 客の閲覧はそのまま(§7 決めること) |
| k8s/90 · k8s/91 | プライマリのノード選択(`ecommerce.io/db`) · ブロックボリュームの local-path のパス · 上限 · `shared_buffers`、二つ目のスタンバイのマニフェスト |
| ガード | プライマリは `ecommerce.io/db` ノードだけ · スタンバイと同じノード禁止 · バックアップ PVC がプライマリと同じノード |
| 文書 | docs/22(バックアップのパス) · docs/15(PITR) · docs/85(デプロイ前の確認) |

## 6. 実習リハーサル

- 実習の `data-node` を新しい DB ノードの役、`server-node` が今の Ampere の役。同じ順序(§4)を書き込み負荷(`ops/53 order` · `ops/48 load`)の間に一度、書き込み停止の時間 · 失った書き込み 0(注文数 · アウトボックス) · 戻し(⑥ の前)を測る。
- 実習も同じホストに本番のリモートノードがあるので、負荷の間は docs/97 §1-1 のようにそのノードを空ける · 同じホストのほかの負荷を止める。

### 6-1. 実習リハーサルの結果(2026-12-07 01:09 〜 01:18 UTC、実習)

準備: agent3 を空けてディスク 24 → 100GB · `ops/45 prepare agent3 --role db` · 実習レジストリ VM 起動(空けた Pod がイメージを取れなかった)。実習の主 DB は data-node · 35GB · `max_connections=300`。スタンバイは k8s/92 を実習の大きさに(上限 6Gi · 実習主 DB と同じ引数) — `TARGET=db ops/65 prepare → apply` **35GB の受け取り 7 分**。書き込みプローブ: クラスター内の Pod が 0.2 秒ごとに番号付きで INSERT し、コミット確認を受けた番号を新しい主 DB と突き合わせる。前後に `ops/53 smoke`(注文一周)。

| 回 | 内容 | 書き込み停止 | 確認済みの書き込みのうち消えたもの |
|---|---|---|---|
| 1 | ⑤(旧主 DB 停止)で止まる → rollback | 189 秒 — 🐛 下の ① | 0 / 423 |
| 1b | ⑦(テンプレート変更 · 復旧中)まで → 昇格を拒否 → rollback(元のテンプレート · 新スタンバイを 1 に — 再受け取りなしで同じタイムラインを継続) | 21 秒 | 0 / 268 |
| 2 | 最後まで — `run` **11 秒**(書き込み停止 → 昇格)、新しい主 DB は agent3 · タイムライン 2 · `max_connections` 300 のまま → `finish` | **11 秒**(read-only 2 · 接続失敗 7) | 0(三回の合計 541) |

- 前後のスモーク 34/34 · 失敗 0。アプリ Pod の再起動 0(リハーサル中)。アプリの DB エラーは切り替えの瞬間(01:17:05 〜 13)だけ、その後は Hikari が古い接続を捨てる WARN のみ。
- リハーサルが見つけた欠陥 — 四つとも本番にも当てはまり、直して試験(`PgSwitchoverScriptTest` 10): ① Pod の停止を数えるとき以前に死んだ `Error` Pod まで数え、書き込みを止めたまま 180 秒待って切れた → 終わった Pod は数えない ② テンプレート変更が引数を丸ごと替え `max_connections=300` などを失うところだった → 二つの値だけ替える ③ 旧 nodeSelector(`ecommerce.io/data`)が残り置き場がなくなるところだった → 丸ごと置き換え ④ データノードのスタンバイがないのにスロットを作るところだった(WAL を際限なく抱える) → あるときだけ。おまけ: 戻した後は元のテンプレートのファイルを片付ける(次の run が古い版を再利用した)。
- ⚠️ 実習は今 **主 DB が agent3(pg-db-data)**。旧 `pg-data`(data-node)は古いデータ — 実習で `90-dev-infra` の postgres を再 apply するとそちらに戻る(本番 §4-5 の k8s/90 コミットと同じ罠)。戻すなら同じツールで逆向きに(data-node にスタンバイ → `ops/74`)。

## 7. 決めること

| 何 | 選択肢 | 推奨 |
|---|---|---|
| やるか | §2 の判定 | 3 回目の数字で |
| 新しいノードの大きさ | 2 OCPU / 12GB · **2 / 16GB** · 4 / 24GB | 2 / 16GB — DB はメモリが先、CPU は 3 回目の postgres の CPU を見て |
| データボリューム | ブートボリューム · **ブロックボリューム** | ブロックボリューム(性能レベル · ノードと別) |
| 書き込み停止 | (ア) · (イ) · (ウ) | (イ)+(ウ) — 閲覧は開けておく |
| `wal_level=logical` | 同じ窓に · 後で | 本番 CDC の計画がそのときなければ後で |
| 旧プライマリ(Ampere) | 消す · 三つ目のスタンバイ | 確認(一日)の後に消す — スタンバイはデータノード一つで足りる、Ampere のメモリ · ディスクを取り戻す |

## 8. 順序

1. デプロイ(流入制限の専用 Redis · 検索の修正 — 2026-12-06 待ち分)
2. HPA 3 回目(docs/107 §7) — **§2 を一緒に測る**
3. 決定(この文書の §2 · §7)
4. (B なら) ツール(§5) → 実習リハーサル(§6) → 本番切り替え(§4、PITR を同じ窓に)
5. PG ベースライン v2(docs/111 §2-8 — **v2a**(切り替え後 · 2 文字断片の充填前) → `ops/69 ngrams` 充填 · スイッチ有効 → **v2b**(同じ 70 行 + 2 文字の検索語): 変わるもの二つ(DB ノード · 2 文字断片)を分けて測る; ⚠️ v2a は切り替え後 · 充填前にしか測れない — 充填を先にすると戻せない) → 配送 · 決済の実習(docs/108 · 109) → 17TRACK アダプター → ES 切り替え · 比較(docs/112)
