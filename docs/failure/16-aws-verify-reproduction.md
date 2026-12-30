# 障害 16. AWS 検証クラスターの再現ランブック — 本番と同じ形を AWS に立て、障害をわざと起こす

> 作成日: 2026-12-30 · 状態: 📘 ランブック — **計画 · コマンドはまだ回していない**(AWS に立てたことはない)。結果の欄(⬜)は回した後に埋める — 作った数は入れない。
>
> 関連: [14 再現ランブック](14-reproduction-runbook.md)(実習クラスター版 — この文書はその §4 を AWS に移したもの)· [02 テスト計画](02-recovery-test-plan.md) · [docs/143 AWS 本番 Terraform](../143-aws-prod-terraform.md) §6 検証モード · [docs/144 RDS フェイルオーバー比較](../144-rds-failover-comparison.md)

**この文書の目的は障害対応の訓練 — 本番の移行ではない。** 本番は OCI ですでに動き検証済みで、AWS へは移さない(2026-12-30 の決定 — docs/143)。もっと安く数日立てて Spot の回収まで障害として受けるなら、低価格の実験プロファイル(docs/143 §7 — 同じノード 4 台 · t4g · すべて Spot)で同じシナリオを回す。代わりに docs/143 の**検証モード**(月 100 時間だけ立てて消す)で、本番と同じノード 4 台(server · db · data · state)を AWS ソウルに立て、[F-14](14-reproduction-runbook.md) §4 の障害を**別のクラウド · 別の機材で**もう一度起こす。同じ結果になるか、違うならなぜか — それがこの文書の残すもの。

---

## 0. 読み方

### 0-1. F-14 と何が違うか

| | F-14 §4(実習クラスター)| この文書(AWS 検証クラスター)|
|---|---|---|
| 機械 | 自宅の実習 VM | EC2(Graviton)— `ops/aws-prod/` |
| ノードを落とす | ハイパーバイザーで電源断 | `aws ec2 stop-instances --force`(OS の終了を待たない)|
| ネットワークを切る | ノードのファイアウォール規則 | 同じ — ノードのファイアウォール規則(SSM で)。セキュリティグループは使わない(§0-3)|
| ディスク | なし | データ EBS の強制切り離し → スナップショットから復元(§A5)|
| 費用 · 時間 | 0 · いつでも | 1 時間あたり約 $0.7 · 一度消すと立て直しに 2 ~ 3 時間(§1-4)|

### 0-2. 安全装置

- このクラスターには**本番の Secret を入れない** — メール · SMS · 決済 Webhook が実際に出ないように。本番の Cloudflare トンネルもつながない(客が二か所に分かれる)。入口は SSM のポート転送だけ。
- `APP_PUBLIC_URL` は本番でない値(`https://shop.lab` など)にする — 実習ツール(`ops/53` · `pg-write-probe.sh` …)は本番のアドレスなら自分で止まる。その判定を回避しない。
- 本番データのコピーを載せない — 個人情報がついてくる。商品 · デモアカウント · 合成の客だけ。
- 始める前に `kubectl config current-context` が **AWS 検証クラスター**(SSM ポート転送 `127.0.0.1:16443`)かを読み上げる。OCI 本番のコンテキストでこの文書のコマンドを打たない。
- 再現一つ = 注入一つ(F-14 §0-3 と同じ)。

### 0-3. セキュリティグループでネットワークを切らない理由

AWS のセキュリティグループは接続を追跡する — AWS の文書によれば、規則を消したりセキュリティグループを替えたりしても、**すでに追跡中の接続はすぐには切れないことがある。** すると「切ったのにそのまま動く」無効な注入になる。ノードがすべて一つのサブネットにあるので、ネットワーク ACL(サブネットの境界でだけ評価される)でもノード間を切れない。だから F-14 · docs/125 と同じく**ノードの中のファイアウォール規則**で切り、戻しは時間が来たら自動で解けるよう予約する(SSM の外向き接続も切れるので手では戻せない)。

---

## 1. 準備

### 1-1. 立てる — docs/143 §6

```bash
cp ops/aws-prod/verify.tfvars.example ops/aws-prod/verify.tfvars
```

`verify.tfvars` で `daily_snapshots = true`(§A5 にスナップショットが要る)· `max_runtime_hours`(今回の長さ、例: 10)を決める。

```bash
./ops/aws-prod/verify.sh up
```

```bash
./ops/aws-prod/verify.sh status
```

### 1-2. kubectl — SSM のポート転送(docs/143 §3-2)

```bash
terraform -chdir=ops/aws-prod output -json agent_instance_ids
```

役割 → インスタンス id の表が出る。以下の `<server>` · `<db>` · `<data>` · `<state>` はこの値(`server_instance_id` の出力が `<server>`)。

```bash
aws ssm start-session --region ap-northeast-2 --target <server> --document-name AWS-StartPortForwardingSession --parameters '{"portNumber":["6443"],"localPortNumber":["16443"]}'
```

kubeconfig は SSM のセッションの中で取り出し、アドレスを `https://127.0.0.1:16443` に変える — 会話 · コミットに貼らない。

```bash
kubectl get nodes -L ecommerce.io/role
```

ノード 4 台が Ready で、役割のラベルが付いていること。

### 1-3. その上に載せる — docs/143 §3-3 の順序、変わるところだけ

| 段階 | 本番と違うこと |
|---|---|
| 秘密 | 本番の暗号文を使わない。`k8s/20-secret.example.yaml` の**すべてのキー**を新しい値で埋めた実習 Secret(デモクラスターと同じやり方 — 抜けたキーは「既定値で黙って起動」になる)。メール · SMS · 決済のキーは空 · テスト値 |
| 設定 | `APP_PUBLIC_URL` を実習のアドレスに(§0-2)。SMS · 実決済のスイッチは切ったまま |
| インフラ | `postgres-db-node`(ops/74)· `redis-sentinel`(ops/75)· `kafka-ha`(ops/78)— 本番と同じ。スタンバイは `ops/65 apply`(§A1 が使う — 受け取りの**前に** `max_connections` が同じか)|
| 観測 · 警報 | 観測スタックは同じ。Alertmanager の受信先は**本番でないテスト用 Discord チャンネル**の Webhook |
| データ | 商品 · デモアカウント · 流入制限を外す(`./ops/53-load-k6.sh limits load`)— F-14 §1-2 と同じ |
| 入口 | トンネルなし — `kubectl -n ecommerce port-forward svc/gateway-server 18000:8000` |

### 1-4. 時間 · 費用 — 一度立てたらまとめて

`verify.sh down` はクラスターを丸ごと消す — 次の回は §1-3 を最初からやり直す(2 ~ 3 時間)。だから**一度立てた枠にシナリオをまとめる。**壊れにくいものから:

| 順 | シナリオ | 目安の時間 | 備考 |
|---|---|---|---|
| — | §1 準備 | 2 ~ 3 時間 | 最初に一度 |
| A0 | 警報が届くか | 15 分 | 他のシナリオの「警報」の欄に意味を持たせるため先に |
| A2 | 状態ノードの喪失 | 30 分 | |
| A4 | ノードのネットワーク孤立 | 30 分 | |
| A1 | 主 DB ノードの喪失 | 1 ~ 1.5 時間 | スタンバイの受け取りを含む |
| A5 | データ EBS の喪失 → スナップショットから復元 | 1 時間 | A1 の後なので主の位置が変わっている |
| A6 | 移行のリハーサル(バックアップ復元 → 切り替え → 戻し)| 1.5 ~ 2 時間 | 任意 |
| A3 | サーバーノードの喪失 | 30 分 | いちばん大きく壊れる — 最後 |

全部で約 9 ~ 11 時間(約 $7 ~ 8)— 月 100 時間の上限の 1 割ほど。`max_runtime_hours` はそれより長くとる(時間が来るとノードは自分で電源を切る)。

### 1-5. 日誌

F-14 §1-3 の枠をそのまま使い、いちばん上に `クラスター: AWS 検証(<日付> の回)· インスタンスの大きさ` を足す。

---

## 2. シナリオ

各節の枠: **前提 → 注入 → 見るもの → 期待(実習クラスターの実測)→ AWS の結果(⬜)→ 戻し**。

### A0. 警報が届くか — [F-A09-1](12-a09-logging-alerting.md)

```bash
MODE=test ./ops/17-configure-alert-receivers.sh
```

合格: テスト警報が**テスト用チャンネルに**見える。⚠️ いまは「主 DB 停止」の警報規則がない([F-02](02-recovery-test-plan.md) 順 1)— A1 の警報の欄は、規則が入ってはじめて合否を分ける。規則がなければ A1 の警報の欄に「規則なし」と書く。

| 結果 | ⬜ |
|---|---|

### A1. 主 DB ノードの喪失 — [F-A10-1](13-a10-exceptional-conditions.md) · F-14 §4-1

**前提**: 主 `postgres`(db ノード)+ スタンバイ(data ノード、`./ops/65-pg-standby.sh check` が通る)。書き込みプローブ:

```bash
PGHOST=postgres.postgres.svc ./ops/tools/pg-write-probe.sh start a1
```

**注入**(T0 を記録する):

```bash
aws ec2 stop-instances --region ap-northeast-2 --instance-ids <db> --force
```

**見るもの**: `watch -n2 'kubectl get nodes; kubectl -n postgres get pods -o wide'` — ノードが NotReady になる時刻。その後、人が来たとみなして 5 分待ってから:

```bash
./ops/65-pg-standby.sh promote
```

```bash
./ops/tools/pg-write-probe.sh stop a1
```

```bash
./ops/tools/pg-write-probe.sh report a1
```

昇格の後に WAL のアーカイブを見る(F-14 §4-1 の二つのクエリ — 見落とすと新しい主のディスクが埋まる)。

| | 実習(2026-12-19)| AWS |
|---|---|---|
| ノード NotReady まで | 48 秒 | ⬜ |
| 書き込み停止 | 昇格の 1 秒後まで(306 秒 — 人を待った時間)| ⬜ |
| 失ったコミット | 0 / 9,752 | ⬜ |
| DB の警報 | 0(規則なし)| ⬜ |

**戻し**: 昇格は戻せない。`aws ec2 start-instances --instance-ids <db>` で起動しても古い主は 0 に縛られている — 古い主の位置にスタンバイを新しく受け取る(docs/130)。EC2 を止めて起動すると公開 IP は変わり、私設 IP はそのまま — k3s は私設 IP でつながるので再び参加する。

### A2. 状態ノードの喪失 — [F-A10-3](13-a10-exceptional-conditions.md)

状態ノードには Redis の複製 · Sentinel 1 つ · キャッシュシャード · Kafka ブローカー 1 つがある(docs/121)。仮説: Sentinel の過半数(サーバーノードに 2 つ)は残り Redis の主はそのまま · Kafka は 3 つのうち 2 つで書き込み継続 · キャッシュシャードはブレーカーが開いて DB から読む — **客の 5xx 0**。

**前提**: `./ops/75-redis-sentinel.sh status` · `./ops/78-kafka-ha.sh status` を控える。負荷 `./ops/53-load-k6.sh browse` と注文 `./ops/53-load-k6.sh order` を別の端末で。

```bash
aws ec2 stop-instances --region ap-northeast-2 --instance-ids <state> --force
```

300 秒後:

```bash
aws ec2 start-instances --region ap-northeast-2 --instance-ids <state>
```

| | 実習 | AWS |
|---|---|---|
| Redis の主の交代 | ないはず(複製だけ失う)| ⬜ |
| Kafka の書き込み · アウトボックスの滞留 | ブローカー 1 つ停止: 書き込み継続 · 滞留なし(docs/126 §5-2)| ⬜ |
| キャッシュシャード | ブレーカーが開く → ヒット率 0 · 5xx 0 のはず | ⬜ |
| 客の 5xx | 0 のはず | ⬜ |
| ノードが戻った後 | 複製の再同期 · 複製不足パーティション 0 | ⬜ |

### A3. サーバーノードの喪失 — 既知の単一障害点

サーバーノードには k3s API · アプリの大半 · Redis の主 · Sentinel 2 つ · 観測がある。**仮説: すべて止まる** — Sentinel 3 つのうち 2 つを失い過半数がないので昇格せず、k3s API がないので他のノードのポッドも再配置されない。この再現は「止まる」ことを確かめるのではなく、**立ち直るまでの時間**(RTO)を測るもの — docs/91 §7 の「月 99.5%」の線の根拠がこの 1 台。

```bash
aws ec2 stop-instances --region ap-northeast-2 --instance-ids <server> --force
```

5 分後:

```bash
aws ec2 start-instances --region ap-northeast-2 --instance-ids <server>
```

SSM のポート転送を開き直し(サーバーを止めると切れる)、`kubectl get nodes` が戻る時刻 · ゲートウェイの health が 200 になる時刻 · Redis の主が同じ位置か · アウトボックスが 0 に戻る時刻を書く。

| | AWS |
|---|---|
| k3s API の復帰(起動後)| ⬜ |
| ゲートウェイ 200 の復帰 | ⬜ |
| Redis の主 | ⬜ |
| アウトボックス 0 | ⬜ |
| 失った注文 · コミット | ⬜ |

### A4. ノードのネットワーク孤立 — F-14 §4-2 ③ · docs/125 ②-b

state ノードをネットワークから切り離す(電源は入れたまま)。規則は 270 秒後に**自分で解ける** — SSM も切れるので手では解けない。

```bash
aws ssm send-command --region ap-northeast-2 --instance-ids <state> --document-name AWS-RunShellScript --parameters '{"commands":["systemd-run --on-active=270 /bin/sh -c \"iptables -D INPUT -j DROP; iptables -D OUTPUT -j DROP; iptables -D FORWARD -j DROP; iptables -D INPUT -i lo -j ACCEPT; iptables -D OUTPUT -o lo -j ACCEPT\"","iptables -I INPUT 1 -j DROP","iptables -I INPUT 1 -i lo -j ACCEPT","iptables -I OUTPUT 1 -j DROP","iptables -I OUTPUT 1 -o lo -j ACCEPT","iptables -I FORWARD 1 -j DROP"]}'
```

⚠️ `systemd-run` の予約の行が遮断の行より**前に**あること — 順序が逆だとノードは孤立したままになる(そのときはインスタンスを止めて起動する — iptables の規則は再起動で消える)。遮断はチェーンの**先頭に**入れる(`-I … 1`)— 末尾に足すと k3s が入れた許可規則が先に当たって切れない。戻すときは入れた行だけを消す — 保存した規則を丸ごと戻すと、その間に kube-proxy が変えた規則を上書きする。

| | 実習 | AWS |
|---|---|---|
| Kafka の書き込み(ブローカー 1 つ孤立)| 継続 · 分裂なし(docs/126 §5-4)| ⬜ |
| Redis | 複製 · 監視 1 つを失う — 主はそのまま | ⬜ |
| ノード NotReady の後のそのノードのポッド | 他のノードへ移らない(state のテイント)| ⬜ |
| 解けた後 | 再同期 | ⬜ |

### A5. データ EBS の喪失 → スナップショットから復元 — 新しく試すもの

実習クラスターにはなかった障害 — 主 DB のデータディスクが消えたとき、**スナップショットからどれだけの時間で · どれだけ失って**戻るか。(A1 の後なら、いまの主があるノードのボリュームを対象にする。)

**前提**: スナップショットが一つ要る — DLM の毎日のスナップショットがまだなければ手で:

```bash
aws ec2 create-snapshot --region ap-northeast-2 --volume-id <データボリューム> --description "f16-a5"
```

スナップショットの後で書き込みプローブを始め、数分書かせる(スナップショット後の書き込みは失うはず — その量を測る)。

**注入**:

```bash
aws ec2 detach-volume --region ap-northeast-2 --volume-id <データボリューム> --force
```

**復元**: スナップショットから同じ AZ に新しいボリューム → 取り付け → ノードで同じパスにマウント(起動スクリプトが書いた `/etc/fstab` の行 — デバイス名は nvme なので変わりうる、UUID でつながるかを見る)→ postgres のポッドを再起動。

```bash
aws ec2 create-volume --region ap-northeast-2 --snapshot-id <スナップショット> --availability-zone <ノードの AZ> --volume-type gp3
```

```bash
aws ec2 attach-volume --region ap-northeast-2 --volume-id <新しいボリューム> --instance-id <ノード> --device /dev/sdf
```

| | AWS |
|---|---|
| 強制切り離しの後に postgres が見せたもの | ⬜ |
| 復元まで(切り離し → 書き込み復帰)| ⬜ |
| 失ったコミット(スナップショット後の書き込み)| ⬜ |
| WAL アーカイブからその後を戻せたか | ⬜(アーカイブが同じディスクなら一緒に失う — それも発見)|

### A6. 移行のリハーサル — バックアップ復元 → 切り替え → 戻し(任意)

本番を移さないと決めたので(docs/143)、移行計画の文書は書かない。代わりに**移すならこの順序でできる**ことを検証クラスターの中で一度やり、時間だけを残す — 本番データなしで、このクラスターの実習データで。

1. 元の役: いまの主 DB(実習データ + 注文負荷中)。デプロイ前バックアップ(`ops/72`)をとる。
2. 新しい位置: data ノードに、そのバックアップを復元した二つ目の PostgreSQL(オーバーレイと同じ形、別の名前)。
3. 書き込み停止の枠: アプリの書き込みを止める(注文負荷を止め、書き込むサービスを 0 に)→ 最後の WAL を新しい位置に適用 → 行数 · 最後の注文 id を比べる。
4. 切り替え: アプリの DB アドレスを新しい位置に(`ops/28 --config-only`)→ 書き込むサービスを戻す → プローブ · 注文負荷で確かめる。
5. 戻し: 同じ順序を逆に — 古い位置はその間の書き込みを持たないので、**戻しにも書き込み停止と逆方向のコピーが要る**ことを確かめる。

| | AWS |
|---|---|
| バックアップ · 復元の時間(データの大きさとともに)| ⬜ |
| 書き込み停止の枠 | ⬜ |
| 行数 · 最後の id の一致 | ⬜ |
| 戻しの枠 | ⬜ |

本番の移行を検討し直すことになったら、この表がその計画の出発点になる。

---

## 3. 終わらせる

```bash
./ops/53-load-k6.sh limits default
```

```bash
./ops/aws-prod/verify.sh down
```

`status` で「落ちている」と今月使った時間を確かめる。A5 で手で作ったスナップショット · ボリュームは destroy が知らないリソース — 別に消す:

```bash
aws ec2 describe-snapshots --region ap-northeast-2 --owner-ids self --filters Name=description,Values=f16-a5 --query 'Snapshots[].SnapshotId'
```

```bash
aws ec2 describe-volumes --region ap-northeast-2 --filters Name=status,Values=available --query 'Volumes[].VolumeId'
```

## 4. 再現の後にすること

F-14 §6 と同じ — 日誌を埋め、結果が実習と違えばどちらが正しいかを詰め、この文書の ⬜ を**日付を付けて**埋める。シナリオの状態が変われば [01](01-failure-catalog.md) · [03 §3](03-owasp-mapping.md) も一緒に直す。AWS でだけ見えたもの(EBS のデバイス名 · 公開 IP の変化 · SSM が切れる時点)は docs/143 §4 の ❌ の行にも移す。

## 参考資料 · 書籍

- Casey Rosenthal · Nora Jones, *Chaos Engineering* (O'Reilly, 2020) — 仮説 · 爆発半径 · 中断条件。
- AWS の文書 — Amazon EC2 セキュリティグループの接続追跡(Security group connection tracking)· EBS ボリュームの強制切り離し · AWS Fault Injection Service。
