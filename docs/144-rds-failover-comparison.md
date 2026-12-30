# 144. RDS Multi-AZ のフェイルオーバー — 自作の高可用性と同じプローブで比べる(Terraform)

> 🌐 日本語

作成 2026-12-30 · 状態 🟡 **ファイル · 検証まで**(`terraform validate` · モックプロバイダーのテスト · ガードテスト) — **apply していない · 未測定**(AWS アカウント · 費用はユーザーが決める)。コード `ops/aws-rds-failover/` · プローブ `ops/tools/pg-write-probe-host.sh` · テスト `AwsRdsFailoverTerraformTest` · `AwsRdsFailoverScriptTest`。

> ⚠️ **まだ測っていない** — §2 の表の RDS の欄は空。埋めるのは §3 の手順で実際に回した後。作った数は入れない。

## 0. ひとこと

主 DB が突然落ちたとき、**マネージドの RDS PostgreSQL Multi-AZ** が書き込みを何秒止め、コミットをいくつ失うかを、自作の高可用性(docs/125 — 手動昇格 306 秒 · CloudNativePG 62.5 秒)を測った**同じ数え方の書き込みプローブ**で測る。作るのはその測定に要るものだけ — VPC(AZ 2 つ)· RDS Multi-AZ · プローブの EC2 1 台。

**なぜ `ops/aws-lab` ではなく新しいディレクトリか**: aws-lab の RDS は ECS の catalog と結びついていて、その catalog は GHCR にない分岐ブランチのイメージを起動する(docs/90 §1-7)。DB の切り替えだけを測るなら ALB · ECS · 検索 · S3 は要らず(時間あたりの費用が数倍)、プローブを置く場所もない。だから DB 1 つとプローブ 1 つだけを作る小さなスタックに分けた — 分岐ブランチのコードに結びつかないので、ポートフォリオにもそのまま載せる。

## 1. 何を作るか

| リソース | 値 | 理由 |
|---|---|---|
| VPC | `10.50.0.0/16` — 公開サブネット 1 つ(プローブ)· 私設サブネット 2 つ(RDS、AZ 2 つ)· NAT なし | Multi-AZ のサブネットグループには AZ が 2 つ要る。NAT ゲートウェイは時間あたりの料金が RDS より高い |
| RDS | PostgreSQL 16 · `db.t4g.micro` · gp3 20GB · **Multi-AZ**(DB インスタンス — 同期待機は読めない)· 非公開 · 暗号化 | 本番の主 DB と同じメジャー版。切り替え時間は大きさより検知 · DNS で決まるので最小で |
| パスワード | `manage_master_user_password = true` — RDS が Secrets Manager に作る | 状態ファイルに値がない。プローブは書く直前に読み、環境変数だけで渡す |
| プローブ EC2 | `t4g.small`(nano · micro は拒否 — §4-1)· Amazon Linux 2023 arm64 · IMDSv2 · SSM だけで管理(SSH · 鍵なし)| 同じリージョン · 別の AZ でありうるアプリの位置 |
| セキュリティグループ | 外からの受信ルール **0** — RDS の 5432 はプローブの SG からだけ | |
| 安全網 | ① 作成から `max_runtime_hours`(既定 8、1 ~ 24 — 切れない)で **RDS の停止予約**(EventBridge Scheduler → `rds:StopDBInstance`、止める権限だけ)② プローブは起動から同じ時間で**電源を切る**(systemd タイマー — インストールより先)③(任意)月の予算アラート | 忘れても 1 日分の料金で終わる。止めた RDS は 7 日後に AWS が自動で起動する — 終わったら必ず `down` |

費用の見積り(ソウル、2026-12 の公開価格でのおおよそ — apply 前にコンソールの価格で確かめ直す): RDS `db.t4g.micro` Multi-AZ 約 $0.05/時 + ストレージ(Multi-AZ で 2 つ分)· プローブ `t4g.small` · 公開 IPv4 · シークレット 1 つを足して**約 $0.09/時** — 1 回(作成 20 分 · 測定 1 ~ 2 時間 · 削除 10 分)約 $0.2、余裕をみて 5 回回しても $1 ほど。月 $80 の予算(docs/143 §6)にはほとんど届かない。

## 2. 何を比べるか

同じ数え方(§2-1)で測った自作側の結果(docs/125 §10-1 · §10-2、実習)と RDS の欄を並べる。

| 障害 | 自作側 — 書き込み停止 · 失ったコミット | RDS Multi-AZ — 書き込み停止 · 失ったコミット |
|---|---|---|
| 主ノードの突然の停止 — 手動昇格(P0、非同期スタンバイ)| **306 秒**(人が来るまで — 昇格コマンドの 1 秒後)· 0 / 9,752 | — |
| 主ノードの突然の停止 — 自動(P1 CloudNativePG ①、`ANY 1` 同期)| **62.5 秒**(ノード NotReady の猶予 40 秒 + 主のリース 15 秒が下限)· 0 | ⬜ `reboot --force-failover`(§3)— 未測定 |
| 計画切り替え(P1 ④、アプリ 9 つ接続のまま)| **11.2 秒** · 0 | ⬜ 同じコマンドが計画切り替えにも近い — 未測定 |
| 主側のネットワークだけ切断(P1 ②-a)| 切れている間ずっと(270 秒)— フェイルオーバーなし | このスタックでは再現しない(AZ 1 つのネットワークだけを切る方法がない — §5)|

AWS が文書に書いている値は Multi-AZ DB インスタンスで「通常 60 ~ 120 秒」、Multi-AZ DB クラスター(読める待機 2 つ)で「通常 35 秒未満」— この文書はその値を信じず、上のプローブで測り直す。測るもの: ① 書き込み停止(最長の ack 間隔)② 失ったコミット(同期待機なので 0 のはず)③ AWS のイベントが記す切り替えの開始 · 終了と、プローブが見た停止の差(DNS が変わるまでの時間)④ 切り替え後に主 AZ と待機 AZ が入れ替わったか。

### 2-1. 数え方が同じということ

ホスト版プローブ `ops/tools/pg-write-probe-host.sh` は、ポッド版 `ops/tools/pg-write-probe.sh`(docs/125 が使ったもの)から Kubernetes だけを抜いたもの — **書き込みループ(コミットごとに新しい接続で連番 1 つ · `timeout 3` · 失敗後 0.2 秒休む)と report の awk(最長の ack 間隔 · 失ったコミット = ack なのに今の主にない番号)が一字一句同じかをテストが見る**(`AwsRdsFailoverScriptTest.sameCountingAsPodProbe`)。接続の上限 2 秒 · `sslmode=require` も同じ。だから二つの表の数字を並べられる。違うのは位置だけ — 自作側のプローブはアプリノードのポッド、RDS 側は同じ VPC の EC2。

## 3. 手順(apply すると決めたとき)

```bash
cp ops/aws-rds-failover/terraform.tfvars.example ops/aws-rds-failover/terraform.tfvars
```

```bash
./ops/aws-rds-failover/run.sh up
```

terraform が計画を見せて確認を求める(Multi-AZ の RDS は 15 ~ 25 分)。終わったら、プローブ EC2 の起動スクリプトが psql を入れるまで 2 ~ 3 分待つ。

```bash
./ops/aws-rds-failover/run.sh status
```

`available True <主 AZ> <待機 AZ>` であること。

```bash
./ops/aws-rds-failover/run.sh probe start t1
```

60 秒ほど書かせてから(基準の書き込み速度を見るため)切り替える — `run.sh` は Multi-AZ · available でなければ拒否する。

```bash
./ops/aws-rds-failover/run.sh failover
```

`T0=<epoch>` を控える。`status` が再び `available` になり、主 AZ · 待機 AZ が入れ替わったのを見てから、さらに 2 分書かせる。

```bash
./ops/aws-rds-failover/run.sh probe stop t1
```

```bash
./ops/aws-rds-failover/run.sh probe report t1
```

```bash
./ops/aws-rds-failover/run.sh events 60
```

report の「最長の停止(終わり epoch)」と「最初の失敗」を、T0 · イベントの 'Multi-AZ instance failover started / completed' の時刻と合わせて §2 の表に書く。同じ回を 2、3 回(プローブの名前だけ変えて)回してばらつきも書く。

```bash
./ops/aws-rds-failover/run.sh down
```

## 4. 検証 — apply せずにしたこと

| 何 | 結果 |
|---|---|
| `terraform fmt` · `validate`(AWS プロバイダー 6.75)| ✅ |
| モックプロバイダーの `terraform test` 4 つ(作業ディレクトリの外のコピー — コミットしない)| ✅ 既定値で apply(Multi-AZ · 非公開 · 予算なし · テンプレートの値 · Scheduler の `at(…)` の形)· 予算オン · 上限 48 時間の拒否 · k3s の帯域の拒否 |
| ガード `AwsRdsFailoverTerraformTest` 5 | ✅ RDS の形 · 受信 0 · 安全網 2 つ · プローブスクリプトの搭載 · gitignore |
| スクリプト `AwsRdsFailoverScriptTest` 4 | ✅ ポッド版と同じ数え方 · 偽の psql で失敗 4 · 失ったコミット 0 / 1 · RDS 以外のアドレスの拒否 · run.sh の切り替え条件 · 名前の絞り込み |
| 変異 24 | ✅ すべて失敗として捕まった — Multi-AZ オフ · 公開 · 手書きのパスワード · 自動マイナー更新 · 5432 を帯域で開く · SSH ルール · シークレットのワイルドカード · 上限 48 · 停止の代わりに削除の権限 · 予約時刻をまた延ばす · タイマー抜け · 起動スクリプトがシークレットを読む · IMDSv1 · tfvars の無視を外す · サブネット 1 つ · プローブの時間上限 · 失敗後の休み · 失ったコミットの数え方を逆に · RDS アドレスの検査なし · 接尾辞の固定なし · Multi-AZ の検査 · 状態の検査 · `--force-failover` 抜け · 名前の絞り込みなし |
| ❌ 初回の apply で確かめる | Scheduler の `aws-sdk:rds:stopDBInstance` ターゲット · プローブの IAM が RDS の作ったシークレット(既定の KMS キー)を読めるか |

### 4-1. AWS なしで行ったリハーサル(2026-12-30)

起動スクリプトとプローブをリポジトリのファイルのまま、Amazon Linux 2023 のコンテナと本物の PostgreSQL 16 を 2 台(同期レプリケーション · TLS)で動かした。**RDS の値ではない** — 測る道具が正しく数えるかを見ただけなので、§2 の表には入れない。

| 何を | 結果 |
|---|---|
| `postgresql16` パッケージ | ✅ ソウルリージョンの AL2023 arm64 リポジトリにある(16.16)|
| 起動スクリプト | ✅ 最後まで通過 — 電源オフのタイマーが先、psql の導入、プローブと `/etc/pg-probe.env`(systemd は偽物)|
| **導入に必要なメモリ** | ❌ → 修正。`dnf install postgresql16` は 350 · 400 · 450 · 550MB の上限ですべて OOM(rc 137)、650MB から通過。当初の既定値 `t4g.nano`(512MB)なら psql が入らず、測定を始められない → 既定を `t4g.small`(2GB)に · nano · micro は plan で拒否 |
| 切り替えのリハーサル | ✅ 主を `docker kill` → 12 秒後に待機を昇格 → 1 秒以内に名前の指すアドレスを変更。途切れた約 13 秒に対し、プローブは **13.54 秒** · ack 739 · 失敗 7 · 失ったコミット 0 |

測定の目盛り: 失敗 1 回が最大 3 秒(`timeout 3`)なので、プローブが見た停止は実際よりその分長くなりうる — 自作側を測ったプローブも同じ上限なので、比較に偏りはない。

## 5. 注意 · 限界

- **DNS のキャッシュ** — RDS の切り替えは、エンドポイントの DNS を待機に向け直すこと。プローブはコミットごとに新しく接続するが、EC2 のリゾルバーがキャッシュを長く持つと停止が長く見える — 測定に出たら、アプリ(JVM の DNS キャッシュ · Hikari)も同じ目に遭うということなので、それとして書く。
- **`reboot --force-failover` は「突然の停止」ではない** — AWS が主を再起動しながら引き渡す。ハイパーバイザーで VM を止めた P0 · ① とまったく同じ障害ではない(AZ 障害は客が作れない)。だから表では同じ行に置くが、障害の名前も書き添える。AWS FIS(障害注入サービス)の RDS の動作も結局同じ再起動。
- ネットワークだけを切る再現(②-a · ②-b)はしない — RDS の主ホストには手が届かない。
- RDS は本番の方向ではない — 本番の主 DB は OCI の DB ノードで、高可用性は CloudNativePG(docs/125)で進める。この比較は「マネージドならどれだけ速いか · いくらか」という問いに同じ数え方で答えるためのもの。

## 6. 次

- ユーザーが決める: apply するか · 回数。
- 測ったら §2 の表 · §4 の ❌ の行を埋め、docs/125 §10 の終わりにこの文書への一行を足す。
