# 107. HPA 実験 — アプリノードを点けている間だけ全サービス HPA

> 2026-11-29 決定(ユーザー): スループット · レイテンシを大きく改善した今が HPA を実際に回してみる時。性能の数字より **HPA · PDB が実際に動くこと**を見る。
> データノードはスタンバイ専用のまま、**新しいアプリノード(OCI A1 4 OCPU / 24GB)** を同じ VCN に付け、実験の時だけ点ける。
> ツール `ops/68-hpa-trial.sh` · マニフェスト `k8s/70-autoscaling.yaml` · ガード `AutoscalingManifestTest` · 試験 `HpaTrialScriptTest`。

## 1. なぜ新しいノードか — 詰まるのは CPU requests

スケジューラと HPA は実使用量ではなく **requests** を見る(HPA の 70% も requests の 70%)。

| | CPU requests | メモリ requests |
|---|---|---|
| 今の本番(Ampere 4 OCPU · ほぼ全部 1 個) | 約 3.8 〜 4.0 — **ほぼ満杯** | 約 6 〜 7Gi / 24G |
| 全サービス HPA 最小 2(k8s/70 — 対象 11、chat は最小 1) | +約 2.5 → Ampere 一台では **Pending** | +約 3.9Gi — 入る |
| 最大 3 まで | +約 5.5 | +約 8Gi |

- 足りないのはメモリではなく CPU。観測スタック(Docker の Prometheus · Loki · Jaeger 2G · Grafana)は k8s の requests の外でノードのメモリを使う。
- **データノード**(2 OCPU / 12GB)はテイント `ecommerce.io/data` でスタンバイだけ — アプリの場所ではない。兼用は 2026-11-29 に検討して選ばなかった(最小 2 が入らず、昇格時は DB と同じ 2 OCPU を分け合う)。
- **自宅ノード**は kubelet(10250)がサーバーから届かず `kubectl top` が `<unknown>` — HPA はそのノードの Pod を判断できない。frontend(自宅ノード許可)の三つ目がそこに行くと、HPA はその Pod の指標なしで計算する(増やす時は 0%、減らす時は 100% とみなす — 保守的)。
- 新しいアプリノード 4 OCPU を足せば Ampere 4 + アプリノード 4 = 8 OCPU — 最小 2(約 6.5)は余裕を持って、最大 3(約 9.5)は一部 Pending(それも観察対象)。

## 2. 費用 — 点けた時間だけ

- OCI は VM の OCPU · メモリを **実行中の間だけ秒単位で**請求する(最小 1 分)。**停止(Stop)した A1 VM は請求しない。**
- 停止してもブートボリュームは請求される — Always Free のブロックストレージ合計 200GB の内なら 0。削除(Terminate)時にブートボリュームを残す選択肢があるので確認する。
- A1 の公示価格(概算 — 公式の価格表 · Cost Estimator で確認): OCPU 時間あたり $0.01 · GB 時間あたり $0.0015 → 4 OCPU / 24GB は時間あたり約 $0.076、ひと月点けっぱなしで約 $55。実験が一日数時間なら数ドル。
- ⚠️ 無料枠は 2 OCPU / 12GB(docs/31) — 本番 Ampere(4 / 24)とデータノード(2 / 12)だけですでに超える。アカウントが PAYG か · 今請求が出ているかをコンソールの Billing で先に見る。**Budget アラート**($10 · $30 · $60 のように)を掛けてから始める(docs/33 §②)。
  - 2026-11-29 確認(ユーザー): アカウントは **PAYG**(Billing → Upgrade and Manage Payment)。11-20 〜 29 の実際の請求は **$2.33**(Ampere 4/24 + データノード 2/12 を点けたまま) — 上の「無料枠 2 / 12」とはあまり合わない(その枠ならデータノードだけで十日に数ドルを超える)。A1 の Always Free 分と単価は OCI の原文で確かめるまで「確認が必要」 — Cost Analysis のサービス別の金額で見る。
- 毎日のトラフィック試験(ops/70、20:00 UTC)は `hpa-trial` の印があれば自分でスキップする(docs/106 §8) — 実験をその時間にしても重ならない。

## 3. 最初に一度 — アプリノードを作る · 付ける

1. OCI コンソール: データノードと**同じ VCN · サブネット · セキュリティリスト**(ノード間通信 · kubelet 10250 · WireGuard 51820 がすでに開いている)に A1.Flex 4 OCPU / 24GB、Ubuntu arm64、ブートボリュームは小さく(合計 200GB の内)。A1 が取れなければ §3-1(x86 E5.Flex)。⚠️ セキュリティリストだけでは開かない — アプリノード · Ampere の**インスタンス内の iptables** も開ける(§3-2、join の前に)。
2. Ampere(サーバー)で参加ファイル — トークンは画面に出ない(0600 ファイル):
   ```bash
   ./ops/45-multinode.sh join-file --server-url https://<Ampere のプライベート IP>:6443 --node-ip <アプリノードのプライベート IP> --role app --out /tmp/join-app.sh
   ```
   ファイルをアプリノードに移して実行し、**消す**(トークン = クラスターの Secret を読める権限)。
3. Ampere で:
   ```bash
   ./ops/45-multinode.sh prepare <アプリノード> --role app
   ./ops/45-multinode.sh check
   kubectl top node                              # アプリノードに数字が出ること(<unknown> なら 10250 が届かない)
   ```
4. (任意) 外向き通信のポリシーを展開し直す — `ops/35` は適用時のノード IP で `__NODE_IP__` を展開する: `./ops/35-network-policy.sh egress-apply`。
   ⚠️ それでもアプリノードの Pod の**トレースは抜ける** — Pod は自分のノード(HOST_IP)の 4318 に送るが、コレクター(観測スタック)は Ampere にしかない。データノード · 自宅ノードと同じ限界(リクエストの失敗ではない — エクスポートを捨てるだけ)。

### 3-1. A1 が取れない時 — x86 `VM.Standard.E5.Flex` 2 OCPU / 24GB (2026-11-30)

- 2026-11-30 東京(AD 一つ)で A1 4 / 24 を `ops/26` で 109 回叩いたが「容量なし」で、一度受理された要求(42 回目)は VM の準備が失敗した — コンソール "A problem occurred while provisioning the virtual machine"、インスタンス TERMINATED · ブートボリュームは外れたまま残った。今は `ops/26` はこの場合に再試行せず止まる(そのままだと成功時にインスタンスが二つになり、残るブートボリュームが溜まる)。
- **x86 でもよい**: CI のイメージは `linux/amd64,linux/arm64` の二アーキテクチャ(`build.yml`)で、自宅ノードがすでに x86 なのでクラスターは今も二アーキテクチャ(`ops/45 check` のアーキテクチャ行)。
- **大きさ**: k8s は vCPU で数える — A1 は 1 OCPU = 1 vCPU、AMD(E5)は 1 OCPU = 2 vCPU。なので **E5.Flex 2 OCPU / 24GB** が A1 4 / 24 とほぼ同じ席(allocatable)。
- **費用**: A1 より高い(おおよそ時間あたり $0.1 前後 — 単価は Cost Estimator で確認)。停止すれば OCPU · メモリは請求されないので、実験時だけ点ける方式(§2)はそのまま。ブートボリュームは停止 · 取り外しに関係なく請求される — 小さく(50GB) · 合計 200GB の内。
- **作る**: イメージは x86_64 Ubuntu 24.04(`OCI_SHAPE=VM.Standard.E5.Flex ./ops/26-oci-launch-retry.sh --list-images` — aarch64 は付かない):
  ```bash
  OCI_SHAPE=VM.Standard.E5.Flex OCI_OCPUS=2 OCI_MEMORY_GB=24 OCI_BOOT_GB=50 \
  OCI_IMAGE_OCID=<x86_64 イメージ> OCI_DISPLAY_NAME=app-node ./ops/26-oci-launch-retry.sh
  ```
  E5 もなければ `VM.Standard.E4.Flex`(同じ大きさ)。付ける手順(上の 2 ~ 4)は同じ。
- 準備失敗が残したもの: TERMINATED インスタンスは消せない(コンソールで灰色) — 一覧から自然に消える。外れたブートボリュームは Block Storage → Boot Volumes で名前 · 作成時刻を確かめて Terminate — 一覧は `./ops/26-oci-launch-retry.sh --list-orphan-volumes`(どこにも付いていないものだけ · 合計 GB · 削除はせず削除コマンドだけ示す)。

### 3-2. ファイアウォールは二重 — セキュリティリスト + インスタンスの iptables (2026-11-30)

OCI コンソールのセキュリティリスト(①)が開いていても、OCI の Ubuntu イメージが**インスタンスの中に入れてある iptables(②)** が 22 番以外をすべて `REJECT --reject-with icmp-host-prohibited` で弾く(docs/31 §4)。①だけ開けると join がサーバーに届かないか、Ready でも `kubectl top` が `<unknown>` · ノード間の Pod 通信不可 · `kubectl logs` · `exec` が止まる。2026-11-30 アプリノードを付けるとき、アプリノード · Ampere の**両方**が塞がっていた。**参加ファイルを実行する前に**両方を手で開ける。

表記: `<サブネット CIDR>` · `<アプリノードのプライベート IP>` · `<データノードのプライベート IP>` · `<自宅のグローバル IP>` — 実際の値はこの文書 · 会話に書かない(コンソール · `ip -4 -br addr` で確かめる)。

**(ア) アプリノード — 入ってくるもの二行**

| 規則 | 誰のため |
|---|---|
| `-s <サブネット CIDR> -j ACCEPT` | 同じサブネットの Ampere(サーバー) · データノード → kubelet 10250 · WireGuard 51820 · Pod の通信 |
| `-p udp -s <自宅のグローバル IP> --dport 51820 -j ACCEPT` | 自宅ノード → WireGuard。flannel wireguard は**すべてのノードが互いに直接トンネル**を張るので、自宅ノードもこのノードに直接入ってくる |

```bash
sudo iptables -S INPUT     # REJECT が何行目か — OCI の既定は 5 行目(一番上の -P 行は数えない)
sudo iptables -I INPUT 5 -s <サブネット CIDR> -j ACCEPT
sudo iptables -I INPUT 6 -p udp -s <自宅のグローバル IP> --dport 51820 -j ACCEPT
sudo iptables -S INPUT     # 二行が REJECT のすぐ上
```

- `-A` で付けると REJECT の**後ろ**になり、決して届かない死んだ規則になる(docs/71-2 の落とし穴) — 常に `-I <REJECT の位置>`。
- 自宅側は 51820/udp 一つだけ開ける — インターネットのアドレスなので丸ごと開けるとノードが露出する。サブネットは OCI 内のプライベート帯域なので丸ごと。

**(イ) Ampere(サーバー) — アプリノードのアドレス三行**

サーバーはノードのアドレスごとにポートを別々に開ける(データノード · 自宅ノードと同じ形 — 10250 · 51820 · 6443)。2026-11-30 の Ampere にはデータノードの三行 · 自宅ノードの二行だけで、アプリノードはなかった。データノードの行のすぐ後ろに同じ形で:

```bash
sudo iptables -S INPUT | grep -nE "6443|10250|51820|REJECT"
#  grep の番号は -S 出力の行番号なので、一番上の -P 行の分だけ一つ大きい — grep が 3 〜 5 なら実際の規則番号は 2 〜 4
sudo iptables -I INPUT 5 -s <アプリノードのプライベート IP>/32 -p tcp -m tcp --dport 6443  -j ACCEPT
sudo iptables -I INPUT 5 -s <アプリノードのプライベート IP>/32 -p udp -m udp --dport 51820 -j ACCEPT
sudo iptables -I INPUT 5 -s <アプリノードのプライベート IP>/32 -p tcp -m tcp --dport 10250 -j ACCEPT
sudo iptables -S INPUT | grep -nE "<アプリノードのプライベート IP>|REJECT"    # 三つが REJECT より上
```

- 同じ位置(5)に逆順で入れるので、結果は 10250 · 51820 · 6443 の順になる。
- 6443 がないとアプリノードの join がサーバーに届かない。

**(ウ) 再起動後も — 保存ファイルにその行だけ**

`netfilter-persistent save` は使わない — 今のメモリの規則を丸ごと保存し、k3s · flannel がその都度作る規則(`KUBE-*` · `FLANNEL-*`)まで固定されてしまう。バックアップしてからその行だけ入れる:

```bash
# アプリノード — INPUT の REJECT 行の前に(FORWARD の REJECT 行はそのまま)
sudo cp /etc/iptables/rules.v4 /etc/iptables/rules.v4.bak-$(date +%Y%m%d)
sudo sed -i "/^-A INPUT -j REJECT --reject-with icmp-host-prohibited/i -A INPUT -s <サブネット CIDR> -j ACCEPT\n-A INPUT -p udp -s <自宅のグローバル IP> --dport 51820 -j ACCEPT" /etc/iptables/rules.v4
sudo grep -n -B3 "INPUT -j REJECT" /etc/iptables/rules.v4

# Ampere — データノードの最後の行(6443)の後ろに。先にその行がファイルにあるか見る
sudo grep -n "<データノードのプライベート IP>" /etc/iptables/rules.v4
sudo cp /etc/iptables/rules.v4 /etc/iptables/rules.v4.bak-$(date +%Y%m%d)
sudo sed -i '/^-A INPUT -s <データノードのプライベート IP>\/32 -p tcp -m tcp --dport 6443 -j ACCEPT/a -A INPUT -s <アプリノードのプライベート IP>/32 -p tcp -m tcp --dport 10250 -j ACCEPT\n-A INPUT -s <アプリノードのプライベート IP>/32 -p udp -m udp --dport 51820 -j ACCEPT\n-A INPUT -s <アプリノードのプライベート IP>/32 -p tcp -m tcp --dport 6443 -j ACCEPT' /etc/iptables/rules.v4
sudo grep -n "<アプリノードのプライベート IP>" /etc/iptables/rules.v4      # 三行
```

- sed は合う行がなければ**何も入れずに黙って終わる** — 入れた後 grep で行数を見る(`rules.v4` は root しか読めない — `sudo grep`)。データノードの行がファイルになければ(別の方法で保たれているなら)、先にその方法を探す。
- sed のアドレス内の `/` は `\/` と書く。

**(エ) セキュリティリスト — 送信元ポートは All**

Ampere → アプリノード 10250 の受信規則は**送信元ポート All · 宛先ポート 10250**。送信元ポートに 10250 を書くと kubelet への接続(送信元ポートは任意)と合わず、`kubectl top` · `ops/68 check` で止まる(2026-11-30 その場で直した)。

**(オ) 確認 — 入れて 1 分ほど後、Ampere で**

```bash
kubectl get nodes -L ecommerce.io/role          # アプリノード Ready
./ops/45-multinode.sh prepare <アプリノード> --role app
./ops/68-hpa-trial.sh check                     # アプリノードの行にそのノードだけ
kubectl top node                                # アプリノードに数字
```

アプリノードで二つの規則にパケットがかかっているか: `sudo iptables -L INPUT -n -v --line-numbers | head -10`(その行の `pkts` が 0 でない)。

**`ops/68 check` が「指標がない」で止まる時**(2026-11-30 — アプリノードは Ready · テイントなしまで通った): Ampere → アプリノードの kubelet(10250)の方向である。まず Ampere から届くか:

```bash
timeout 5 bash -c "</dev/tcp/<アプリノードのプライベート IP>/10250" && echo 10250-OK || echo 10250-FAIL
```

- **FAIL** なら塞がる場所は二つ — ① セキュリティリストの 10250 規則(送信元ポートが 10250 なら (エ) のとおり All に) ② アプリノードの iptables に `-s <サブネット CIDR> -j ACCEPT` が REJECT より上にない((ア))。直してから上のコマンドをもう一度。
- **OK** なのに指標がなければ、付いてから 1 〜 2 分以内かもしれない — 少し後で `kubectl top node`、それでも `<unknown>` なら metrics-server のログを見る。
- ⚠️ **保存ファイルは位置だけ見て入れ忘れやすい** — 2026-11-30 Ampere で `grep` でデータノードの行の位置だけ確かめ、(ウ) の `cp` + `sed` を抜かした。メモリの規則だけだと、Ampere を再起動した瞬間にアプリノードがまた切れる。`sudo grep -n "<アプリノードのプライベート IP>" /etc/iptables/rules.v4` が三行(データノードの行のすぐ後ろ)かまで見る。

- **自宅のグローバル IP が変わったら**、アプリノードの 51820 の行をメモリ · ファイルの両方で新しいアドレスに(Ampere の自宅ノードの行も — docs/71-2「自宅のグローバル IP が変わったら」)。
- **アプリノードを作り直してプライベート IP が変わったら**、Ampere の三行も新しいアドレスに、古い行はメモリ(`sudo iptables -D INPUT …` — 入れた時と同じ引数)とファイルから消す。

## 4. 実験一回 — 点ける → 測る → 消す

```bash
# OCI コンソールでアプリノードを Start → Ready まで 1 〜 2 分
./ops/68-hpa-trial.sh check        # アプリノード Ready · テイントなし · 指標 · CPU の空き表(変更しない)
./ops/68-hpa-trial.sh up           # uncordon → 点検 → 印(ConfigMap hpa-trial) → k8s/70 適用 → 最小数を待つ → ノードごとの Pod 数
```

測る(例):
- `kubectl -n ecommerce get hpa -w` で見ながらクラスター内の負荷 — `PROD_READONLY=1 K6=ops/tools/k6-job.sh … ./ops/53-load-k6.sh ceiling browse`(docs/91 §4-2、02:45 〜 05:15 UTC は拒否 · 到着率の上限)。
- 増える時点(behavior: 60 秒見てから一つずつ) · 減る時点(5 分後に 2 分に一つずつ) · 増えた Pod のノード(topologySpread — `../multinode`)。
- PDB: 実際に一度 drain — 2 個のものは一つずつしか退避されないか、サイトの 200 が続くか(`ops/28` のスモークの形 · 外部プローブ)。
- 結果は docs/91 §4-1(天井表)に「アプリノード + HPA」の行で。

実験中のデプロイは **`ops/28` そのまま** — 印(ConfigMap `hpa-trial`)を見て k8s/70 を合わせ直し、HPA 対象の replicas を**今の値に固定**する。local overlay の `replicas: 1` をそのまま書くとデプロイのたびに増えた Pod が消えてまた立ち上がり、prod overlay のように replicas を消すと `kubectl apply` が前回の適用記録と比べてそのフィールドを消し、最初の一回は 1 になる — どちらも避ける。

```bash
./ops/68-hpa-trial.sh down         # 下の順番 → 最後に「OCI コンソールで Stop」の案内
# OCI コンソールでアプリノードを Stop
```

`down` の順番 — 一つでも入れ替わるとサイトが切れる(試験 `HpaTrialScriptTest` が順番を見る):

| 順 | すること | 抜けると |
|---|---|---|
| ① cordon | アプリノードに新しい Pod が行かないように | 下の再配置がまたアプリノードに行く |
| ② HPA 削除(PDB は残す) | 減らしても戻さないように | 減らすと 15 秒後に HPA が戻す |
| ③ アプリノードの Pod に `pod-deletion-cost=-1000` → overlay の数に減らす | 増えた Pod(たいていアプリノード)から消す | Ampere 側が消えてアプリノード側が残る |
| ④ それでもアプリノードに残る Deployment は `rollout restart` | 実験中の再起動で移った 1 個のもの(eureka など)を切らずに Ampere へ | drain の退避が 1 個のものを切る(JVM 起動の間) |
| ⑤ drain | 残り(DaemonSet 以外)を空ける | 止めると 5 分間 NotReady の Pod へのリクエストが失敗 |
| ⑥ PDB · 印の削除 | 実験前の状態(本番 local には HPA · PDB がない) | 印が残ると次の `ops/28` が HPA を戻す |

- `Recreate` の Deployment(postgres など)は ④ で再起動しない — アプリノードにあってはいけないものなので警告だけ。
- 印なしの `down` は拒否する(prod overlay のように HPA が本来ある クラスターの HPA を消さないため)。どうしても必要なら `FORCE=1`。

## 5. 変えたもの(2026-11-29)

- `k8s/70`: すべての HPA に `behavior` — 増やすのは 60 秒見てから一つずつ(60 秒ごと) · 減らすのは 300 秒見てから一つずつ(120 秒ごと)。requests 250m の 70% は 175m で、JVM 起動 · キャッシュ暖機だけで超えていた。chat-service の PDB が二重に書かれていたのを一つに(ガード: 同じ種類 · 名前の禁止、HPA 対象ごとに同名の PDB 一つ、eureka · config · saga-projection を除外)。
- `ops/28`: 印(`hpa-trial`)があれば local でも k8s/70 を適用し、HPA 対象の replicas を今の値に固定(`hpa_replica_pins` — prod は触らない)。`APPLY_HPA=1` も同じ固定。
- `ops/68-hpa-trial.sh`: check · up · status · down。

## 6. 戻す · やめる

- 一回の実験を終える: `ops/68 down` → Stop。
- アプリノードをなくす: `ops/68 down` → `./ops/45-multinode.sh remove <アプリノード>` → OCI で Terminate(ブートボリュームも削除を選ぶ) → Ampere のアプリノードの三行をメモリ · `rules.v4` から消す(§3-2 (イ) · (ウ))。
- 残りの確認: `kubectl -n ecommerce get hpa,pdb`(空であること) · `kubectl -n ecommerce get configmap hpa-trial`(ないこと)。
