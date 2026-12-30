# 143. AWS 本番 — いまの本番の形のまま EC2 + k3s へ(Terraform)

> 🌐 日本語

作成 2026-12-30 · 状態 🟡 **ファイル · 検証まで**(`terraform validate` · モックプロバイダのテスト · ガードテスト) — **apply はしていない**(AWS アカウント · 費用は利用者の判断)。コード `ops/aws-prod/` · テスト `AwsProdTerraformTest` · `AwsProdVerifyScriptTest`。予算(月 $80)に合わせて**検証モード**(§6 — 月 100 時間だけ立てて消す)を加えた。

> ⚠️ **実際に立てたことはない** — この文書 · `ops/aws-prod/` は設計 · ファイル · モックプロバイダとガードテストまでの結果。最初の apply で初めて確かめるものは §4 の ❌ 行。ポートフォリオにもその状態のまま載せる(2026-12-30)。

> 📌 **決定(2026-12-30): 検証までにとどめる — 本番は OCI のままで、AWS へは移さない。** 予算(月 $80)では §6 の検証モードだけができる(つけっぱなしなら §1 の見積りで月 $530 ~ 580)。だからデータ移行 · 切り替えの計画は書かず、検証用の AWS には本番の Secret(メール · SMS · 決済 Webhook)· 本番の Cloudflare トンネルを入れない(客が二か所に分かれないように)。

## 0. 一行で

本番 OCI の k3s クラスタ(サーバー + DB · データ · 状態ノード + 必要なときのアプリノード)を、**同じ役割 · 同じラベル · 同じテイント**で AWS ソウル(Graviton arm64)に作る。マニフェスト · オーバーレイ · `ops/28` のデプロイは変えない — Terraform はその下の機械だけを作る。

## 1. 何を作るか

### 1-1. 役割 → インスタンス(初期値)

| 役割(ops/45) | 本番 OCI | AWS 初期値 | データ EBS | ラベル · テイント |
|---|---|---|---|---|
| server(control-plane) — アプリ · Kafka · Redis 主 · Sentinel 2 · 観測 | Ampere 4 OCPU · 24GB | `r7g.xlarge`(4 vCPU · 32 GiB) | 100 GiB | (control-plane — マニフェストは `node-role.kubernetes.io/control-plane` で選ぶ) |
| db — 主 DB(docs/114) | A1 | `r7g.large`(2 · 16) | 150 GiB | `ecommerce.io/role=db` · `ecommerce.io/db=true` · テイント `ecommerce.io/db=true:NoSchedule` |
| data — スタンバイ · ES(docs/112) | A1 | `r7g.large` | 150 GiB | `role=data` · `ecommerce.io/data=true` · テイント `ecommerce.io/data=true:NoSchedule` |
| state — Redis 複製 · Sentinel 1 · キャッシュシャード · Kafka 1(docs/121) | A1 2/12 | `m7g.large`(2 · 8) | 50 GiB | `role=state` · `ecommerce.io/state=true` · テイント `ecommerce.io/state=true:NoSchedule` |
| app(任意、`app_nodes` 0 ~ 4) — HPA(docs/107) | 実験のときだけ | `c7g.xlarge` | なし | `role=app` · テイントなし |

- ラベル · テイントの値は `ops/45` の変数と同じ(テストが ops/45 を読んで突き合わせる)。本番では data のテイントは参加後に `prepare` が掛けるが、ここでは参加した瞬間に掛ける — 最終形は同じで、テイントのない数秒にアプリのポッドが広がらない(db · state と同じ理由)。
- サイズは本番 OCI と比べた**初期値**。apply の前に `kubectl describe nodes` の要求合計(本番)と価格をもう一度見る。

### 1-2. ネットワーク — 外から入る道は 0

- VPC `10.40.0.0/16`(k3s 10.42/10.43 と重ならない) · 公開サブネット 1 つ · **単一 AZ**(本番 OCI も 1 か所 — 複数 AZ はノード間の料金 · 遅延が増え、主 DB の昇格が手動なので得るものが少ない。docs/91 §7 の 99.5% の線はそのまま)。
- NAT ゲートウェイなし — ノードは自動の公開 IP で**外へ出るだけ**(イメージ · パッケージ · Cloudflare トンネル · 決済 · メール)。
- セキュリティグループ 1 つ: 受信は**同じセキュリティグループだけ**(6443 · 10250 · 8472/udp · ポッド)、外のルール 0 — SSH なし(管理は SSM Session Manager) · 80/443 なし(客は Cloudflare Tunnel、B-85) · EIP · ロードバランサーなし。ポッド単位の制御はそのまま k8s/95 · k8s/97。
- ノードの私設 IP は固定(`cidrhost` — サーバー .10、db .11、data .12、state .13、アプリ .20 ~) — 作り直してもサーバーのアドレスは同じ。

### 1-3. 費用の見積り(オンデマンド · ソウル · 2026-12 時点の概算 — apply 前に料金計算ツールで再確認)

| 項目 | 月 |
|---|---|
| インスタンス 4 台(r7g.xlarge + r7g.large × 2 + m7g.large) | 約 $450 ~ 480 |
| EBS gp3(ルート 40 × 4 + データ 450 GiB) | 約 $55 |
| スナップショット(増分 · 7 日) | 約 $10 ~ 30 |
| 公開 IPv4 × 4 | 約 $15 |
| **合計** | **約 $530 ~ 580**(1 年の Savings Plan なら約 30 ~ 40% 安い) |

本番 OCI は 2026-12 に月 SGD 16 前後だった(ほぼ無料枠) — AWS に移す理由は費用ではない。アプリノードは 1 台あたり約 $120/月なので HPA 実験のときだけ増やす。

## 2. 設計

### 2-1. ファイル

| ファイル | 内容 |
|---|---|
| `versions.tf` | aws `~> 6.0` · 既定タグ |
| `variables.tf` | リージョン · 名前 · VPC · k3s の版(`v1.30.4+k3s1` — ops/23 と同じ) · `nodes`(4 つすべて · Graviton のみ · db/data/state はデータ EBS ≥ 20) · `app_nodes` · スナップショット保持 |
| `network.tf` | VPC · IGW · サブネット · 経路 |
| `security.tf` | セキュリティグループ 1 つ · ノード IAM(SSM + トークンのパラメータ 1 つ) |
| `nodes.tf` | AMI(SSM 公開パラメータ · Ubuntu 24.04 arm64) · サーバー · エージェント(for_each) · データ EBS · 接続 |
| `snapshots.tf` | DLM 毎日 04:00 UTC · 保持 7 |
| `outputs.tf` | インスタンス id · 次にやること |
| `templates/k3s-node.sh.tftpl` | 起動スクリプト(サーバー · エージェント共通) |
| `terraform.tfvars.example` | 例(コピーして `terraform.tfvars` — コミットしない) |

### 2-2. ノードの起動スクリプト(初回起動に 1 回)

1. データ EBS をボリューム id(nvme のシリアル)で探し、**k3s より先に** `/var/lib/rancher/k3s/storage`(local-path — PVC の場所)に載せる。ファイルシステムが既にあれば作らない(古いボリュームを新しいインスタンスに付けた場合)。
2. カーネル値 — ops/23 の 3/6 と同じ(`vm.max_map_count` がないと ES が死ぬ)。
3. k3s の設定ファイル(`/etc/rancher/k3s/config.yaml`、0600): ノード名 `<name>-<役割>` · 私設 IP · イメージ GC の閾値(ops/23 と同じ) · サーバーは `advertise-address` · `servicelb` オフ(traefik · metrics-server はオンのまま) · エージェントはラベル · テイント。
4. サーバー: インストール → Ready → トークンを SSM へ / エージェント: トークンを読んで設定ファイルへ → サーバーの 6443 に届いたらインストール。

ログは `/var/log/k3s-node-init.log` — トークンは長さだけ出す。

### 2-3. 参加トークン — 状態ファイルの外

- Terraform がトークンを作ると(`random_password` など)**状態ファイルに平文で残る**。そこでサーバーが初回起動に自分のトークンを SSM SecureString `/<name>/k3s/<サーバー id>/token` に直接書く(`--value file://…` — コマンドラインに値を展開しない)。サーバーの IAM はその名前 1 つに `PutParameter`、エージェントは `GetParameter` だけ。
- エージェントはトークンを設定ファイル(0600)に入れ、シェル変数を消す — `K3S_TOKEN` 環境変数 · コマンドラインは使わない。
- そのパラメータは Terraform の管理外 — destroy の後に手で消す(§5)。

### 2-4. 作り直さない

- インスタンスは `ignore_changes = [ami, user_data]` — 新しい AMI · スクリプトの変更でノード(= DB · Kafka · Redis がいる場所)を作り直さない。版の更新 · 設定変更はノードの中で。意図して作り直すときだけ `-replace`。
- データ EBS に `prevent_destroy` は使わない — Terraform はその値を変数にできず、検証モードの destroy まで止める。代わりに削除時の最終スナップショット(`final_snapshot`、本番の既定 true · 検証 false)。
- IMDSv2 のみ · ホップ 1(ポッドからインスタンスロールの資格情報に届かない) · ルート · データボリュームは暗号化。

### 2-5. ノード外のコピー

DLM が `Snapshot = <name>-daily` タグのデータ EBS を毎日 04:00 UTC(postgres-backup 03:00 の後)に撮り、7 個残す。クラッシュ一貫のコピーである — 復旧の第一は今まで通り pg_basebackup · WAL アーカイブ(ops/29) · デプロイ前バックアップ(ops/72)で、これは「ノード · ボリュームを丸ごと失ったとき」の最後のコピー(本番 OCI でバックアップのノード外保管がしていた役割)。

## 3. 手順(apply すると決めたら)

### 3-1. 作る

```bash
cd ops/aws-prod
cp terraform.tfvars.example terraform.tfvars   # サイズ · アプリノード数を直す
terraform init
terraform plan -out aws-prod.tfplan
terraform apply aws-prod.tfplan
```

### 3-2. 確認 · kubeconfig

```bash
aws ssm start-session --region ap-northeast-2 --target <server_instance_id>
sudo tail -n 30 /var/log/k3s-node-init.log
sudo k3s kubectl get nodes -L ecommerce.io/role
```

6443 は外に開いていない — 作業 PC からは SSM のポートフォワードで:

```bash
aws ssm start-session --region ap-northeast-2 --target <server_instance_id> \
  --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["6443"],"localPortNumber":["16443"]}'
```

kubeconfig(`/etc/rancher/k3s/k3s.yaml`、0600)は SSM セッションの中で取り出し、アドレスを `https://127.0.0.1:16443` に変える — 会話 · コミットに貼らない。

### 3-3. その上に載せる — 本番 OCI と同じ順(docs/33 §6 ~ §10)

本番 OCI の `ops/23`(ホスト準備 · k3s インストール)は起動スクリプトが代わりにした。残りは同じ:

1. 観測スタック(サーバーノードの docker compose — 常に 2 ファイル `-f docker-compose-observability.yml -f docker-compose-observability.oci.yml`)。
2. 証明書 · 秘密(docs/33 §7 · `ops/62 apply` — **新しいクラスタなので `from-cluster` はない**: 暗号文から始めるが、`sops -d | kubectl apply` を手でしない)。
3. トピック + DLT(`ops/02`、RF はブローカー数に合わせる) → インフラのオーバーレイ: `postgres-db-node`(ops/74 render · diff · apply-manifest — 新しいクラスタでも `k8s/90` の postgres ブロックは古い形なので使わない) · `redis-sentinel`(ops/75) · `kafka-ha`(ops/78) · `es-data-node`(ops/71) · `tunnel-spread`。
4. デプロイ `ops/28-deploy.sh local latest`(イメージは同じ GHCR の arm64 — ビルドし直す必要なし)。
5. Cloudflare Tunnel — **新しいコネクタ**(docs/33 §9)。資格情報はコミットしない。本番 OCI と同じトンネルにコネクタを足すと客が二つのクラスタに分かれる — 切り替えの窓のときだけ。

### 3-4. データの移行 — この文書の外

主 DB · Mongo(Atlas のまま) · Redis(キャッシュ · セッションは捨ててよい) · Kafka(アウトボックスが送り直す)。主 DB はデプロイ前バックアップ(ops/72)を新しい db ノードに復元 → 短い書き込み停止の窓で最後の WAL → トンネル切り替え、になるはず — やるときに別の計画(移行リハーサルの形)として書く。

## 4. 検証したこと · していないこと(2026-12-30)

| 何を | 結果 |
|---|---|
| `terraform init -backend=false` · `validate` · `fmt -check`(1.9.8) | ✅ |
| モックプロバイダの `terraform test`(リポジトリ外のコピー) 5 件 | ✅ 既定値(エージェント 3 · ボリューム 4 · 固定 IP · db のテイント · ボリュームのデバイスパス) · アプリノード 2 + サーバーボリューム 0 · x86 拒否 · 役割の欠け拒否 · 検証モード(DLM 0 · 予算 1 · 最終スナップショットなし · タイマー 10 時間) |
| (最初の版)コピーで `prevent_destroy` を付けたまま | ボリューム削除の計画が拒否される — だから検証モードでは `final_snapshot` に替えた |
| `AwsProdTerraformTest` 6 | ✅ — 変異 15 個すべてを失敗として検出(SSH 受信 · db テイント削除 · ホップ 2 · エージェントの PutParameter · トークンをコマンドラインに · prevent_destroy 削除 · `${TOKEN}` · echo にトークン · 毎回 mkfs · servicelb オン · random_password · アプリノードのテイント · ボリュームを k3s の後に · `max_map_count` 削除 · for 指示子の破損) |
| 検証モードの変異 15 個(2026-12-30) | ✅ すべて検出 — prevent_destroy の復活 · final_snapshot 削除 · トークン名の固定 · put の再試行なし · タイマーが poweroff でない · DLM 常時オン · 予算メールの既定値 · tfstate.d の無視を削除 · `-auto-approve` · 上限チェックなし · 起動中でも up · default ワークスペース許可 · 記録を apply の後に · 月境界で切らない · ワークスペースを選ばない |
| `./gradlew :common:test` 全体 | ⚠️ この環境ではできない — Maven Central が 429(リクエスト過多)。上のテスト(6 + 3)は JUnit コンソールで個別に実行した |
| `terraform apply` · 実際の起動 | ❌ していない — snap の aws-cli · nvme シリアルのパス · トークン待ちは実インスタンスで初めて確かめられる(初回 apply で §3-2 のログを見る) |

## 5. 削除 · 注意

- 本番で `terraform destroy` する前にデプロイ前バックアップ(ops/72)をノードの外へ — データボリュームに保護はなく、残るのは最終スナップショット(`final_snapshot = true`)だけ。
- destroy の後に手で: SSM パラメータ `/<name>/k3s/<サーバー id>/token`(Terraform の外 — `terraform output token_parameter` が名前を示す、`verify.sh down` は消す) · DLM が残したスナップショット(保持数だけ残る)。
- 状態ファイル · `terraform.tfvars` · 計画ファイルはコミットしない(`.gitignore` — アカウント · インスタンス情報)。
- このディレクトリを apply しても本番 OCI は変わらない — トンネルを移すまで客は OCI に行く。

## 6. 検証モード — 月 100 時間だけ立てて消す(2026-12-30 ユーザー — 予算 月 $80)

常時起動だと月 約 $530 ~ 580(§1)なので、**起動した時間だけ**払う。1 時間 約 $0.7(ソウル定価の概算 — インスタンス 4 台 + ルート · データ EBS · パブリック IPv4) → 100 時間 ≈ $70。データ EBS は削除後は料金がない(最終スナップショットを切るので)。

| 何 | どうやって |
|---|---|
| 変数 | `verify.tfvars.example` → `verify.tfvars`(コミットしない) — `final_snapshot = false` · `daily_snapshots = false` · `max_runtime_hours = 10` · `budget_monthly_usd = 80` · `budget_email`(アドレスはこのファイルだけ) |
| 状態 | Terraform ワークスペース `verify`(`terraform.tfstate.d/` — コミットしない) — 本番の状態(default)と混ざらない |
| 立てる | `./ops/aws-prod/verify.sh up` — 今月(UTC)の使用時間が上限(`HOURS_LIMIT`、既定 100)内で、起動中でないときだけ apply(確認は terraform が聞く)。開始時刻を apply の**前に**記録 |
| 消す | `./ops/aws-prod/verify.sh down` — トークンパラメータ削除 → destroy → 終了時刻を**成功の後に**記録(時間は保守的に数える) |
| 見る | `./ops/aws-prod/verify.sh status` — 今月の時間 · 概算金額 · 起動中か |
| 忘れたとき | 各ノードの起動スクリプト先頭の systemd タイマーが起動から `max_runtime_hours` 時間で電源を切る(stop — インスタンス料金が止まる、EBS · IPv4 は残る → それでも `down`) |
| 最後の網 | AWS 予算(`aws_budgets_budget`) — 実績 80% · 予測 100% でメール |

- 記録ファイル(`~/.ecommerce-msa/aws-prod-verify-hours.log`)はその機械のものだけ — 別の PC で立てた時間は分からない(そのときは予算アラート · Cost Explorer)。
- 立て直すたびにサーバー id が変わり、トークンパラメータ名も変わる — 前の回のトークンをエージェントが読まない。
- 回ごとにクラスターが新しくできる — その上のデプロイ(docs/33 §6 ~ §10)も回ごと。残すもの(測定結果)は消す前に外へ。
- この検証クラスターで回す障害の再現(ノード強制停止 · ネットワーク孤立 · EBS 喪失 · 移行のリハーサル)は [F-16](failure/16-aws-verify-reproduction.md)。

## 7. 低価格の実験 — ノード 4 台の形はそのまま、QoS だけ下げて Spot の回収を障害として受ける(2026-12-30 ユーザー)

> **目的は障害対応の訓練 — 本番の移行ではない。** 本番は OCI ですでに動き、検証済み。AWS はその形を別の機材に立て、障害をわざと(または Spot の回収でひとりでに)起こす場所。常時は起動しない — 数日立てて記録し、消す。

| | 検証モード(§6)| 低価格の実験(この節)|
|---|---|---|
| インスタンス | r7g · m7g オンデマンド(本番と同じ大きさの目安)| `t4g.xlarge` · `t4g.large` · `t4g.medium` × 2、**すべて Spot** |
| 障害の起こし方 | 人が注入(F-16)| 人が注入 + **AWS が Spot を回収**(いつ来るか分からない — 本物の事故と同じ条件)|
| 1 時間あたりの目安 | 約 $0.70 | 約 $0.15 ~ 0.18(Spot の価格は上下する — 使う前にコンソールの Spot 価格履歴で再確認)|
| 一か月起動し続けた場合(上限の計算用)| 約 $530 ~ 580 | 約 $115 ~ 135 — 予算アラート $130 |

**下げた QoS**(わざと受けるもの):
- バースト型 CPU — クレジットは `standard`(`burstable_credits`)。長く忙しいと vCPU ごとのベースライン性能に縛られる — 料金は増えない。`unlimited` を選ぶと超過分を別に払い、上限が崩れる。
- メモリ — サーバー 16GB(本番 OCI は 24GB)。サービスのメモリ上限 · 複製数を減らさないと起動しない。data ノードは 4GB なので ES は立てない(検索は PostgreSQL)。
- 負荷試験の数値は本番 OCI と比べない — クレジット次第で同じ負荷でも結果が変わる。このプロファイルで測るのは**復旧**(停止時間 · 失った書き込み · 警報の到着)。

**Spot の回収 = そのノードの障害**: 永続リクエスト + 回収時は**停止**(`instance_interruption_behavior = "stop"`)— ルート · データ EBS と私設 IP が残り、空きが出れば同じインスタンスが再び起動する。だから回収は F-16 のノード喪失(A1 ~ A3)と同じ形 — data · state の回収は設計が耐え、db の回収は人が昇格するまで書き込みが止まり、server の回収は全体が止まる。回収 2 分前の予告は EC2 メタデータ · EventBridge で来る — それを警報として受けるかが、この実験で決めること。

```bash
cp ops/aws-prod/lowcost.tfvars.example ops/aws-prod/lowcost.tfvars
```

```bash
VARS=lowcost.tfvars TF_VERIFY_WORKSPACE=lowcost HOURLY_USD=0.18 HOURS_LIMIT=720 ./ops/aws-prod/verify.sh up
```

```bash
VARS=lowcost.tfvars TF_VERIFY_WORKSPACE=lowcost HOURLY_USD=0.18 HOURS_LIMIT=720 ./ops/aws-prod/verify.sh down
```

消した後、永続 Spot リクエストが残っていないかを見る(残ると新しいインスタンスをまた起動する):

```bash
aws ec2 describe-spot-instance-requests --region ap-northeast-2 --filters Name=state,Values=open,active --query 'SpotInstanceRequests[].SpotInstanceRequestId'
```

空の一覧であること。残ったものは `aws ec2 cancel-spot-instance-requests --spot-instance-request-ids <id>` で消す。

- 確かめたこと(2026-12-30): `terraform validate` · `fmt` 通過、テスト `AwsProdLowCostTest` 2(ミューテーション 13 すべて検出)。**apply はしていない** — 永続 Spot リクエストを destroy が一緒に消すか、`max_runtime_hours` タイマーの電源断が永続 Spot で「停止」として残るかは最初の apply で見る。
- ノードの大きさはオーバーレイの要求が入る分で決めた(主 DB の要求 6Gi → db 8GB)。サーバー 16GB にアプリ · Kafka · Redis · 観測がすべて載るかは実測前。
