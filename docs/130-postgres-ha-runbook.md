# 130. PostgreSQL 主 DB ランブック — 主が落ちたとき · 高可用性クラスタへ移すとき · 移した後

> 🌐 日本語

作成 2026-12-22(ユーザー — 「ランブックも一緒に書いて」) · 状態 ✅ §1 · §2 · §3 はラボで試したコマンドだけ · ⚠️ 印はラボ未検証
設計 · 測定: [docs/125](125-postgres-ha-cluster-plan.md)(特に §10-2) · アラートの最初の行: [docs/124](124-alert-runbook.md) · バックアップ · 復旧全般: [docs/15](15-backup-and-dr.md) · 計画的な主 DB の入れ替え(今の形): `ops/74-pg-switchover.sh`

## 0. 今どの形か — まず選ぶ

| 形 | どこ | 主が落ちたら | 節 |
|---|---|---|---|
| **A. 今の本番** — Deployment `postgres`(DB ノード) + 非同期スタンバイ `postgres-standby`(データノード) | 本番 | **人が** `ops/65 promote` | §1 |
| **B. 高可用性クラスタ(CloudNativePG)** — メンバー三つ · 同期 `ANY 1` · 自動昇格 | ラボ(`pg-ha` 名前空間) · 本番は docs/125 P3 以降 | オペレーターが約 1 分で | §3 |
| A → B へ移す | 本番 P3 · P4 | — | §2 |

```
kubectl -n postgres get deploy,svc                          # A なら postgres · postgres-standby の Deployment
kubectl get clusters.postgresql.cnpg.io -A 2>/dev/null      # B なら Cluster が見える
```

---

## 1. 形 A — 主 DB が落ちた(今の本番)

docs/15 DR-2 が指していた `ops/promote-replica.sh` は昔の docker 時代(`postgres-replica`)のもの — **使わない**。今は `ops/65-pg-standby.sh`。

| 段階 | コマンド · すること | 判断 |
|---|---|---|
| ① 本当に落ちたか | `kubectl -n postgres get pods -o wide` · `kubectl get nodes` · `./ops/65-pg-standby.sh check` | DB ノードが `NotReady` · `postgres` Pod の Ready 0。ノードは生きていて Pod だけ再起動中なら**待つ**(昇格は戻せない) |
| ② スタンバイがどれだけ遅れているか | `check` の複製の行 · スタンバイで `select pg_last_wal_receive_lsn(), pg_last_xact_replay_timestamp()` | 非同期なので最後の数秒は失いうる(P0 実測 0 — docs/125 §10-1)。決定記録に時刻を残す |
| ③ 昇格 | `./ops/65-pg-standby.sh promote` | 旧 `postgres` がまだ Ready なら拒否する(分裂防止)。ノードが Unknown になるまで約 48 秒(P0)。**`FORCE=1` は旧主が確実に止まったときだけ** |
| ④ アプリ | することなし — Service `postgres` がスタンバイを指し、アプリのプールが繋ぎ直す | 数分間エラーログ · `ops/06` スモーク |
| ⑤ **WAL アーカイブを確認する** | 下の §1-1 | 見落とすとデータノードのディスクが埋まる |
| ⑥ しないこと | `k8s/90` の postgres ブロックを apply しない(Service が旧主に戻る) · 旧主の Deployment を 1 に戻さない | 旧主を再利用するならスタンバイとして取り直す(`ops/65 apply` の形) |

### 1-1. 昇格後の WAL アーカイブ — ⚠️ 見落としやすい落とし穴(ラボで起きた)

本番の `archive_command` は `ops/29 setup` が `ALTER SYSTEM` で入れた — データディレクトリの `postgresql.auto.conf` にあるので**スタンバイもそのまま受け継ぐ**。ところがアーカイブ先(PVC `pg-db-wal-archive`)は旧主の Pod にしか付いていない。昇格するとアーカイブが**失敗し続け**、失敗した WAL は消されないので `pg_wal` が際限なく溜まる(ラボ: 7,941 回失敗 · 1.7GB — docs/125 §10-2 ⑤)。

```
PSQL="kubectl -n postgres exec deploy/postgres-standby -c postgres -- psql -X -U postgres -At"
$PSQL -c "select failed_count, last_failed_wal, last_failed_time from pg_stat_archiver"
$PSQL -c "select pg_size_pretty(sum(size)) from pg_ls_waldir()"
```

`failed_count` が増えているならどちらか:

| 選択 | すること | 代償 |
|---|---|---|
| **ⓐ アーカイブを一時的に止める**(ラボで確認) | `$PSQL -c "ALTER SYSTEM SET archive_command = '/bin/true'" -c "select pg_reload_conf()"` → 数分後に `$PSQL -c "checkpoint"` | ラボ: `pg_wal` 1,952MB → 96MB。**ここから時点復旧(PITR)の鎖が切れる** — 戻すときは新しいベースバックアップから鎖が始まる |
| ⓑ アーカイブ先を新しい主に付ける ⚠️ ラボ未検証 | 新しい主のノードにアーカイブ用 PVC を作って付け、`ops/29` で設定し直す | マニフェスト · 再起動が必要 — 障害中は ⓐ でまずディスクを守り、昼に |

どちらでも最後に**新しいベースバックアップ**(`ops/08` またはバックアップ CronJob)と `ops/29` の点検。そして**新しいスタンバイ**(旧主のノードが戻ればそこに)で再び二台になるまでは「スタンバイなし」の状態だ。

---

## 2. A → B へ移す — 複製クラスタとして追わせてから切り替え(docs/125 P3 · P4)

ラボで一度最後まで行った(docs/125 §10-2)。本番の形に合わせた違いは ⚠️ で。

### 2-1. 準備 — 一つでも欠けると途中で止まる

| # | 何 | 確認 · コマンド | 欠けると |
|---|---|---|---|
| 1 | **イメージ = 今の主と同じ alpine のダイジェスト** · uid/gid 70 | マニフェストの `imageName` · `postgresUID/GID` | glibc のイメージだと text インデックスの順序がずれる(照合順序 — docs/125 §10-2 ①) |
| 2 | 元に **`streaming_replica` ロール + pg_rewind の関数四つ** | 下の SQL | 二つ目のメンバーが「role does not exist」で止まる(ラボ 27 分) · フェイルオーバー後に旧主が戻れない |
| 3 | 元の `ALTER SYSTEM` の値が付いてくる | 最初のメンバーが起きた後、`show archive_command` が `/controller/manager wal-archive …` か | 元のローカルパスが CNPG のアーカイブを上書きする → 下の 2-2 |
| 4 | ネットワークポリシー ⚠️ 本番だけ | k8s/95 に cnpg-system → インスタンス 8000 · インスタンス → k8s API · インスタンス → オブジェクトストレージ | ラボにはポリシーがなく再現できない — 本番の初回適用でオペレーターのログの接続失敗を見る |
| 5 | 元で重い質疑をしない | 初回取得(ラボ 40GB 約 7 分)の間 | ラボ: 512Mi の元が OOM → 取得が切れた(再試行で回復) |

```sql
-- 元(今の主)で、スーパーユーザーで一度 [KO] 원본(지금의 주)에서 한 번
CREATE ROLE streaming_replica WITH LOGIN REPLICATION;   -- パスワードなし — メンバー間は証明書
GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_dir(text, boolean, boolean) TO streaming_replica;
GRANT EXECUTE ON FUNCTION pg_catalog.pg_stat_file(text, boolean) TO streaming_replica;
GRANT EXECUTE ON FUNCTION pg_catalog.pg_read_binary_file(text) TO streaming_replica;
GRANT EXECUTE ON FUNCTION pg_catalog.pg_read_binary_file(text, bigint, bigint, boolean) TO streaming_replica;
```

### 2-2. 元の `ALTER SYSTEM` の値を消す(最初のメンバーが起きた後)

CNPG は `postgresql.auto.conf` を読み取り専用にする — 一時的に開けて閉じる。

```
kubectl -n <ns> patch cluster <名前> --type merge -p '{"spec":{"postgresql":{"enableAlterSystem":true}}}'
# メンバーごとに: kubectl -n <ns> exec <メンバー> -c postgres -- psql -U postgres -c "ALTER SYSTEM RESET ALL" -c "select pg_reload_conf()"
kubectl -n <ns> patch cluster <名前> --type merge -p '{"spec":{"postgresql":{"enableAlterSystem":false}}}'
```

`archive_command` は再読み込みですぐ、`wal_level` などは再起動で — `supervised` なら主で「User must issue a supervised switchover」で止まる → 計画切り替え(§3-2)を一回。終わったらメンバーすべてで `select count(*) from pg_file_settings where sourcefile like '%auto.conf'` が 0。

### 2-3. 切り替えの窓

ラボ実測: 旧主の書き込み停止 → 追いつき 1.4 秒 → 昇格 2.6 秒 → アプリ 9 つのローリング再起動 200 秒。失ったコミット 0。

| 段階 | コマンド | 次へ進む条件 |
|---|---|---|
| ① 旧主の書き込み停止 | `ops/74` の ② と同じ — `ALTER SYSTEM SET default_transaction_read_only = on` + `pg_reload_conf()` → 書き込みトランザクションを終わらせる(`pg_terminate_backend` — `backend_xid is not null`) | 新しい書き込みトランザクションが「読み取り専用」エラー |
| ② 追いつき | 旧主で `select pg_current_wal_lsn()` → `pg_stat_replication` のその複製(`application_name`)が `replay_lsn >= その値` | true |
| ③ 複製クラスタを終える | `kubectl -n <ns> patch cluster <名前> --type merge -p '{"spec":{"replica":{"enabled":false}}}'` | 指定の主で `select pg_is_in_recovery()` = f |
| ④ **主がどこか確認** | `kubectl cnpg status <名前> -n <ns>` の Primary instance · Status | ラボではこの瞬間にオペレーターが別のメンバーへフェイルオーバーをかけた(競合 — 小さなクラスタ三回では再現せず)。意図したメンバーでなければ ⑤ でそのメンバーへ |
| ⑤ 再起動 · 位置決め | `archive_mode` が `always → on` なので再起動が残る(`supervised` なら「Waiting for user action」)。`kubectl cnpg promote <名前> <望むメンバー> -n <ns>` を一回 | 状態「Cluster in healthy state」 · Primary = 望むメンバー。**アプリはまだ旧主なので影響 0** — 必ず ⑥ の前に |
| ⑥ アプリのアドレス | `k8s/10` の `POSTGRES_HOST` を `<名前>-rw.<ns>.svc.cluster.local` に → `ops/28 … --config-only --restart` で DB を使う 9 サービス | ローリング完了 |
| ⑦ 確認 | `ops/06` スモーク · 注文一件 → 新しい主にその注文のアウトボックス行 | エラー 0 |
| 戻し方 | 旧主は読み取り専用で数日残す。戻すなら `POSTGRES_HOST` を戻し、旧主で `ALTER SYSTEM RESET default_transaction_read_only` — **ただし ⑥ の後に新しい主に書いたものは旧主にない** | — |

---

## 3. 形 B — 高可用性クラスタを運用しながら

`kubectl cnpg` プラグインを使う(ダイジェスト · チェックサムを確認した版)。フラグはプラグイン名の**後ろ**に(`kubectl cnpg status pg -n pg-ha --context …`)。

### 3-1. 状態を見る

```
kubectl cnpg status <名前> -n <ns>      # Primary · メンバーごとの LSN · 役割(sync/async) · Continuous Backup(アーカイブ OK · 待ちの WAL)
```

### 3-2. 計画切り替え(保守 · ノードを空ける · 再起動の整理)

```
kubectl cnpg promote <名前> <新しい主のメンバー> -n <ns>
```

ラボ実測(アプリ 9 つが接続したまま): **書き込み停止 11.2 秒 · 失ったコミット 0**、order ログの接続エラー 3 行。客の少ない時間に。

### 3-3. 主ノードが落ちた — 自動

| 時刻(ラボ) | 起きること | 人がすること |
|---|---|---|
| T0 〜 +38 秒 | ノード NotReady の猶予(40 秒) — オペレーターはまだ主が生きているとみなす | なし。客の書き込みは失敗 |
| +38 秒 | 「Failing over」 — 旧主を unhealthy に · `-rw` から外す | なし |
| +54 秒 | 主リース(15 秒)が切れて新しい主が昇格 | なし |
| **+62 秒** | 書き込みが戻る(失ったコミット 0) | `kubectl cnpg status` で新しい主を確認 |
| ノードが戻ったら | 旧主が `pg_rewind` で巻き戻して同期複製へ | 「Standby (pg_rewind)」で止まるならログの `permission denied for function pg_read_binary_file` → §2-1 の GRANT |

**「約 1 分」が下限だ** — 猶予(クラスタ全体の値)とリース(縮めると分裂の危険)を縮めない。

### 3-4. 主と複製だけが切れた — 自動では解けない

形: 主ノードで複製 · サーバー側の経路だけが切れ、Pod → k8s API は通る(ラボ ②-a)。オペレーターは主を健康とみなして昇格しない。同期コミットは複製を待って止まり、40 秒後にノード NotReady で `-rw` からも外れる。**切れている間ずっと書き込みが止まる**(ラボ 270 秒ずっと)。失ったコミットは 0、分裂もない。

| 段階 | すること |
|---|---|
| 気づく | 客の書き込み失敗 · 複製遅延アラート · `kubectl cnpg status` で複製二つが遅れる + 主ノード NotReady |
| まず | **ネットワークを直す**(ノードのファイアウォール · VCN · WireGuard)。戻れば自然に解ける |
| 長引くなら ⚠️ ラボ未検証 | 主ノードを止めれば(VM 停止) §3-3 の自動昇格になる — ラボ ① で 62 秒。ノードを止めるとそのノードの他の Pod も止まる |

### 3-5. 複製が二つとも落ちた

`dataDurability: preferred` なので、オペレーターが 15 〜 30 秒で同期リストを空にして**非同期で書き続ける**(ラボの書き込み停止 24 秒 · 失ったコミット 0)。その間に書いたデータは**主一台にだけ**ある — その間に主まで失えば失う。複製を戻すのが最優先。戻れば自然に同期へ。

### 3-6. メンバーを一つ一時的に下ろすとき(保守)

```
kubectl cnpg fencing on <名前> <メンバー> -n <ns>    # そのメンバーの PostgreSQL だけ止める — ノードの他の Pod はそのまま
kubectl cnpg fencing off <名前> <メンバー> -n <ns>
```

主を下ろすなら、先に §3-2 で主を移す。

**k3s サーバー(API)の保守と重ねない** — 動いている主は API サーバーがなくても書き続けるが(ラボ 3 分 · 失敗 0)、その間に主が一度でも落ちると API が戻るまで立ち上がれず、複製も昇格しない(docs/125 §10-2 の事故)。サーバーノードを再起動する日は DB 側の保守 · フェンシングをしない。

---

## 4. アーカイブ · バックアップ · 復元(形 B)

| 何 | コマンド | ラボ |
|---|---|---|
| WAL アーカイブの確認 | `kubectl cnpg status` の「Working WAL archiving: OK」 · 「WALs waiting to be archived」 | OK(昇格直後に `.history` が一回失敗、その後は正常) |
| ベースバックアップ | 下の `Backup` リソース(`target: prefer-standby` — 複製から取って主の負荷を減らす) | 64 分 · 39.6GB → 約 10GB(gzip 一コアがボトルネック) |
| 復元訓練 | 新しい名前の Cluster を `bootstrap.recovery` で同じストレージから(`k8s-overlays/postgres-ha-lab/40-restore-drill.yaml` — メンバー一つ、元のクラスタには触れない)。終わったら基準として残した行数 · 最後の時刻を元と比べる。元の `max_connections` などは同じに(小さいと WAL 再生が止まる) | 合格 — データが元と一致。時間は測れなかった(docs/125 §10-2) |

```yaml
apiVersion: postgresql.cnpg.io/v1
kind: Backup
metadata: { name: <名前>-base-<日付>, namespace: <ns> }
spec:
  cluster: { name: <名前> }
  method: plugin
  target: prefer-standby
  pluginConfiguration: { name: barman-cloud.cloudnative-pg.io }
```

## 5. アラートにまだないもの

docs/125 §7 に書いたアラートは**まだルールがない**: 主 DB の停止(P0 でアラート 0 — docs/125 §10-1) · 同期候補 0(§3-5 の「主一台にだけ」) · アーカイブ失敗(§1-1 の落とし穴) · 昇格の発生。本番の Cluster を上げるときに一緒に入れる。それまでは客 · 合成リクエストの SLO アラートが最初の合図だ。

## 6. 検証の状態

| 節 | ラボで | 備考 |
|---|---|---|
| §1 ③ 昇格 | P0(2026-12-19) — `ops/65 promote` · 失ったコミット 0 · ノード Unknown まで 48 秒 | 本番では一度もしていない |
| §1-1 ⓐ | 2026-12-22 — `pg_wal` 1,952MB → 96MB | ⓑ は未検証 |
| §2 | 2026-12-21 — 準備五つ · 2-2 · 切り替え ① 〜 ⑦ | ネットワークポリシー(2-1 ④)は本番にしかなく未検証 |
| §3-2 · 3-3 · 3-4 · 3-5 · 3-6 | 2026-12-21 — docs/125 §10-2 の表 | 3-4 の「ノードを止める」は未検証(① と同じ結果を予想) |
| §4 | 2026-12-22 — アーカイブ · ベースバックアップ · 復元訓練(データ一致) | 復元時間は本番 P2 の最初の訓練で |
| §3-6 の API 保守 | 2026-12-22 — k3s サーバー 3 分停止 · 書き込み失敗 0 | 停止中に主が落ちる場合は事故でしか見ていない(再現せず) |
