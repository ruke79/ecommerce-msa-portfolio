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

**(ウ-2) 新しいノードの FORWARD — Pod 帯域の二行(2026-12-07 DB ノード)**

OCI のイメージは FORWARD にも `-A FORWARD -j REJECT --reject-with icmp-host-prohibited` を入れている — k3s が参加した後もその REJECT が `FLANNEL-FWD` より**上**に残り、トンネルで入ってきた他ノードの Pod のパケットが捨てられる(ハンドシェイク · `kubectl top` は通り、`ops/45 check` のノード間 Pod 通信だけ失敗 — 2026-12-07 db-node)。Ampere は最初に `ops/23` が同じことをした(ルールは消さず Pod 帯域だけ許可):

```bash
sudo iptables -I FORWARD <REJECT の位置> -s 10.42.0.0/16 -j ACCEPT
sudo iptables -I FORWARD <REJECT の位置 + 1> -d 10.42.0.0/16 -j ACCEPT
sudo sed -i '/^-A FORWARD -j REJECT --reject-with icmp-host-prohibited/i -A FORWARD -s 10.42.0.0/16 -j ACCEPT\n-A FORWARD -d 10.42.0.0/16 -j ACCEPT' /etc/iptables/rules.v4
sudo sh -c 'iptables-restore --test < /etc/iptables/rules.v4'
```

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

### 3-3. 状態ノードを参加させて分かったこと(2026-12-13 — docs/121、A1 2/12)

同じサブネットの OCI ノードをもう一つ参加させるときの落とし穴三つ。参加の順序は上と同じ(`ops/45 db-disk` → (가) · (다-2) → (나) · (다) → `join-file --role state` → `ops/45 check`)。

- **iptables を `-A` で足すと REJECT の後ろに入り、何の効果もない** — Ampere の新ノード三行が REJECT の下に付き、エージェントが 6443 に届かず `failed to get CA certs: … 127.0.0.1:6444 … connection reset by peer` を繰り返した(6444 はエージェント内のローカルプロキシ — サーバーに届かないと切る)。`sudo iptables -D INPUT <入れたときと同じ引数>` で消し、`-I INPUT <REJECT の位置>` で入れ直す。位置は `iptables -S` の grep 番号 − 1(先頭の `-P` 行は規則番号ではない)。
- **パブリック IP を外すと、そのノードはインターネットへ出る道がない** — このサブネットの経路はインターネットゲートウェイなので、パブリック IP のあるインスタンスだけが出られる(DB ノードも OCI 上はパブリック IP がある — Kubernetes の EXTERNAL が `<none>` なのは `--node-external-ip` を渡していないだけ)。外すと ① リモート(自宅)ノードとのトンネル ② **イメージの取得**が一緒に切れる(`curl ifconfig.me` が空行)。エフェメラルのパブリック IP で足りる — そのアドレスはどこにも書かない(ファイアウォールは私設アドレスで、参加に `--external-ip` なし)。パブリック IP がないときにノード内を見るには、Ampere で `kubectl debug node/<ノード> -it --profile=sysadmin --image=mirror.gcr.io/library/busybox:1.36`(`ops/45 check` がそのイメージを取得済み)→ `chroot /host bash`、終わったら `node-debugger-…` Pod を消す。
- **リモートノード → 私設トンネルアドレスのノードは「既知の限界」** — DB · 状態ノードの flannel トンネルアドレス(public-ip アノテーション)は私設なので、自宅ノードからは先に開けない。相手が先に送ると WireGuard がパブリックアドレスを覚えるが、エージェント再起動 · ピア再設定のたびに私設に戻り、同じ設定で ✓ · ✗ が入れ替わった(四回で自宅 → DB ✓ ✗ ✗ ✗)。リモートノードにはそれらのノードを呼ぶ Pod がない(frontend だけ — remote テイント)ので影響はない — `ops/45 check` はその方向だけを警告で知らせ、失敗に数えない(逆方向 · パブリックトンネルアドレスのノードへの失敗はそのまま失敗)。リモートノードに DB · Redis · Kafka を呼ぶ Pod を載せるなら、まずこの限界を解く(そのノードに `--node-external-ip <パブリック>` + Ampere · データノードにそのパブリックアドレスの 51820 — エフェメラルなら変わるたびに)。
- DB ノードの `k3s-agent` を再起動しても主 DB の Pod はそのまま(`RESTARTS 0` · AGE そのまま — コンテナはエージェントと別に生きる)。それでもわざとはしない — トンネルを結び直すならリモートノード側を再起動する。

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
- PDB が本当に止めるか(⑥ の drain では見えない — アプリノードに同じ Deployment の Pod が一つずつしかない、§7): 2 個のものを一つ選び、2 Pod に順に eviction — 1 つ目 201 · 2 つ目 429(`Cannot evict pod as it would violate the pod's disruption budget`)。1 つ目だけ再起動するので途切れない。
  `for p in $(kubectl -n ecommerce get pods -l app=catalog-service -o name | cut -d/ -f2); do printf '{"apiVersion":"policy/v1","kind":"Eviction","metadata":{"name":"%s","namespace":"ecommerce"}}' "$p" | kubectl create --raw /api/v1/namespaces/ecommerce/pods/$p/eviction -f - && echo "$p 退避" || echo "$p 拒否"; done`
- 結果は docs/91 §4-1(天井表)に「アプリノード + HPA」の行で — 最初の実験は §7。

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
| ④ それでもアプリノードに残る Deployment は `rollout restart`(③ が消したばかりの — 削除中の Pod は除く、2026-11-30) | 実験中の再起動で移った 1 個のもの(eureka など)を切らずに Ampere へ | drain の退避が 1 個のものを切る(JVM 起動の間) |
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

## 7. 最初の実験(2026-11-30、本番 · アプリノード x86 E5 2 OCPU)

> **3 回目の準備(2026-12-06 — 最後までやると決めた)**: H1 流入制限専用 Redis — 本番オーバーレイ `k8s-overlays/local/ratelimit-redis.yaml` で値を入れ、`ops/28` はその Service に準備済みの Pod がなければデプロイを止める(`check_ratelimit_redis` — 順序: `apply -l ecommerce.io/infra=ratelimit-redis` → Ready → デプロイまたは `--config-only --restart gateway-server`)· H2 keep-alive — ゲートウェイの接続一本に要求 1000(`server.netty.max-keep-alive-requests`、`GATEWAY_MAX_KEEP_ALIVE_REQUESTS`)— 超えたら Connection: close で新しい接続がポッドを選び直す(試験 `GatewayKeepAliveTest`)· H3 目標(実測で — **済み**: 2 回目 60 分 Pod あたり catalog 〜167 リクエスト/秒 · 平均 0.19 〜 0.33 コア(requests の 〜94%、Ampere の Pod は最大 1.0 = 上限)、gateway 196 · 265 · 34 リクエスト/秒 · 0.37 · 0.24 · 0.09 コア → gateway · catalog の目標 70 → **120%**(Pod 平均 0.3 コア ≈ 200 リクエスト/秒で増やす、requests はそのまま — Ampere の空き)、他のサービスは browse で負荷 0 なので根拠なし · 70 のまま、最小 2 · 最大 3 のまま(2 回目と比べるため) — ガード `AutoscalingManifestTest` +1。ついで: **同じリクエストに Ampere の Pod がアプリノードの Pod の 〜2 倍の CPU**(100 リクエスト/秒あたり 0.20 対 0.11 — docs/114 の根拠の一つ)) · H4 開始時の集中(コードなしで `CEILING_RAMP=3m` — 2 回目は 30 秒) · H5 アプリノードのトレース(任意に — トレースが抜けるだけでリクエストは失敗しない) · H6 PDB が止める場面(2 回目の前の退去試験で見た — 3 回目にもう一度)。3 回目の間 Ampere のディスク · DB の CPU も測る — プライマリを切り離すかを決める根拠([docs/114 §2](114-db-node-separation-plan.md))。


条件: Ampere(A1 4 OCPU) + アプリノード(E5 2 OCPU = 物理 2 コア × HT → allocatable 4000m)、`ops/68 up` の後 HPA 最小 2 · 最大 3 · 目標 requests 250m の 70%。負荷はすべてクラスター内の k6 Job · `ceiling browse`(docs/91 §4-2)。

| 回 | 条件 | 結果 |
|---|---|---|
| ① 基準 | アプリノードなし · Pod 1 | 天井 **段 20(94.5 リクエスト/秒)** — 段 50 で 5xx 0.217%、ゲートウェイの `BulkheadFullException` 174 件(catalog バルクヘッド 25) |
| ③ アプリノード + HPA | gateway · catalog 3 | **段 200 まですべて通過** — 945.6 リクエスト/秒 · p99 122ms · 5xx 0.068% · catalog 接続待ち 17 |
| ⑤ 長時間 | 段 100 · 60 分 | ゲートウェイ 177 万リクエスト(毎秒 ~500) · **5xx 0.017%(295 件)** · 300ms 以内 99.986% · 再起動 0 · gateway CPU 最大 50% · catalog 34% |
| ⑥ drain | アプリノードを drain(HPA を点けたまま) | 外形監視 131 回すべて 200 · 追い出した Pod 10 個は Ampere の複製が受けている間に再起動 |
| ⑦ down | `ops/68 down` | HPA · PDB · 印なし · 個数は元通り(frontend 2 · 他 1) · サイト 200 |

読み取ったこと:
- **増えたのは CPU ではなくバルクヘッドの席。** ゲートウェイのバルクヘッドは Pod ごとに同時 25 なので Pod 3 で 75 — 天井が 10 倍になった分の大半はこれ。⑤ でも CPU は半分以下だった。
- **HPA は 1 時間ずっと最大 3 に張り付いた。** 目標が requests 250m の 70%(175m)なので、実際の余裕(CPU 50% 以下)よりずっと早く「足りない」と見る — 正式に点けるときは requests か目標を実測で決め直す。
- **後から起きたゲートウェイ Pod はほとんど遊んでいた。** ⑤ の Pod ごとのリクエスト/秒: 261 · 236 · **4**。k6 の keep-alive 接続は、Service が接続を張るときにだけ Pod を選ぶので、HPA が増やした Pod に新しい接続が行かない(catalog はゲートウェイがリクエストごとに選ぶので 162 〜 169 と均等)。本番の客は cloudflared の接続を通るので同じ偏りがありうる。
- **⑤ の 5xx は 2 つの瞬間(12:45:23 · 27、13:21:18)に集中** — 残り 58 分は 0。原因の連鎖: 共用 Redis が 0.3 〜 0.6 秒止まる(ゲートウェイのレート制限 `EVALSHA` 最大 0.32 · 0.62 秒 — 3 つのゲートウェイ Pod が同じ瞬間 · Redis と同じノードの Pod も) → その間に並んだリクエストが一斉に catalog へ → ゲートウェイごとにバルクヘッド 25 を超える → 503。catalog は 5xx 0 · GC 停止 10 〜 30ms · 接続待ち 0(その瞬間)、ノード間経路でもない。Redis が止まった理由は残った — 2 秒未満なので SLOWLOG · fsync 警告 · `aof_delayed_fsync` のどこにも残らない。次の測定は `CONFIG SET latency-monitor-threshold 100` を掛けて `LATENCY LATEST` で種類を見る。同じことは HPA なしでも客が多ければ本番で起きる。
- 共用 Redis は AOF と RDB を両方点けていて、レート制限キーの書き込み(毎秒 ~500)が「60 秒 1 万件」を満たす間、RDB スナップショットが毎分走った(今回の原因ではない — 保存時刻が事象と 9 · 29 秒ずれる)。処方の候補: レート制限専用 · 永続化なしの Redis(`autocomplete-redis` の形 — `auth:cutoff` は user と同じ Redis でなければならないので、レート制限にだけ別の接続) · 共用 Redis の `--save ""` · バルクヘッドの短い待ち(最後 — 本当の過負荷も隠す)。
- **2 回目(16:14 〜 17:15 UTC — 同じ日にもう一度 `up`、段 100 · 60 分 · `K6_TIMEOUT_SECONDS=4500`)**: 5xx **0.102%(k6 1,183 件) — SLO を少し超えた**。分単位で三つの塊:
  - **開始の集中(16:15 〜 16:16、5xx の ~55%)** — HPA 最小 2 のまま、いきなり毎秒 100(~500 リクエスト/秒)で始め、catalog の一つは PDB 確認で起き直したばかりの Pod だった: バルクヘッド 2 × 25 · 温まっていない catalog(接続待ち 31 · GC 451ms)。gateway · catalog が 3 になったのは 16:16:00(`up` 基準 — 負荷開始 ~16:14:15 から約 1 分 45 秒: behavior 60 秒の観察 + Pod 起動)。1 回目は ③ の直後ですでに 3 から始まったのでこの集中がなかった。**客が急に増えると HPA が追いつくまでの 1 〜 2 分は壊れる** — 最小個数 · 反応時間が急増を受け止める限界。
  - **Redis のディスク停止 2 回(16:20 〜 16:23 · 16:46)** — レイテンシモニター(`latency-monitor-threshold 100`)が捉えた: `aof-write` 100 〜 230ms が 16:19 〜 16:22 に約 70 回 · 16:45:00 〜 18 に最大 **734ms**(`aof-write-alone` — Redis 自身の fsync ではないのに `write()` が止まった = 別の何かがディスクを握っていた)。同じ分のゲートウェイ `EVALSHA` 最大 220 〜 240 · **776ms**、5xx ~310 · 585。1 回目の原因連鎖の再現。ディスクを握った側は見つかっていない — PostgreSQL の checkpoint(5 分ごとに数バッファ · 0.6 秒) · Prometheus · Loki の圧縮 · フィルタメニュー(キャッシュ — 0 秒)はその時刻になかった。次はノードの 1 秒間隔 `/proc/diskstats` · `pidstat -d`。
  - catalog の GC 停止 477ms(16:25)では 5xx 0 — GC は原因ではない。開始の集中を除くと ~0.05% で 1 回目と同じ絵。
- **処方(コード — 本番適用待ち)**: 流入制限だけを**永続化なしの専用 Redis** へ — `k8s/90` `ratelimit-redis`(名前空間 redis · 同じ Secret · データノード優先 · `--save "" --appendonly no` · 64mb LRU)、ゲートウェイ `RateLimiterRedisConfig`(ConfigMap `GATEWAY_RATE_LIMITER_REDIS_HOST` があるときだけ — 空なら今まで通り共用、タイムアウト · スクリプト · Lettuce 指標は共用と同じ、ログイン解除確認は常に共用)。順序: gateway イメージを配備 → `kubectl apply -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=ratelimit-redis` → Ready → ConfigMap の値 `ratelimit-redis.redis.svc.cluster.local` → `ops/28 --config-only --restart gateway-server` → ゲートウェイのログ `유입 제한은 전용 Redis(…)` · 共用 Redis に `request_rate_limiter.*` キーが新しくできないこと。戻すには値を空にして同じコマンド。試験 `RateLimiterRedisConfigTest` · `RateLimiterDedicatedRedisTest`(コンテナ — 二つの Redis でキーの位置、変異確認)。
- **PDB の確認(2 回目の前)**: catalog の 2 Pod に eviction を順に — 1 つ目は退避 · 2 つ目は `TooManyRequests: Cannot evict pod as it would violate the pod's disruption budget`、`ALLOWED DISRUPTIONS 0` → 新しい Pod の Ready 後に 1。selector · `maxUnavailable: 1` が実際の Pod で動く。
- **⑥ は PDB が「止める」場面を見ていない**(→ 上の 2 回目の前の確認で埋めた)。 Deployment ごとにアプリノードの Pod が一つだけだったので、同時に追い出しても `maxUnavailable: 1` を超えなかった(拒否イベント 0)。確かめたのは「ノード一つを空けても別ノードの複製が受けて無停止」まで。PDB 自体は次の実験で、2 個のものの 2 Pod に eviction API を順に送り、2 つ目が 429 になるかを見る(§4)。
- ツール: 60 分の維持は k6 Job の時間上限(既定 3600 秒)で切れて要約なしに終わった(負荷は最後まで回った — 数字は Prometheus から)。`ops/53 ceiling` は今、段の長さ + 10 分(最小 3600)を渡す。アプリノードの Pod のトレースは抜ける(コレクター `10.0.0.206:4318` 接続拒否 — §3 で述べた通り)。

### 7-1. 3 回目(2026-12-06 15:03 〜 16:07 UTC — H1 〜 H6 適用後、段 100 · 上げ 3 分 · 維持 60 分)

| | 2 回目(11-30) | **3 回目** |
|---|---|---|
| リクエスト/秒 · p99 | ~500 · — | **488.7 · 28ms** |
| 5xx | 0.102%(1,183 件 — SLO 超過) | **0.000%** |
| catalog コネクション待ち(最大) | 31 | 6 |
| catalog GC 停止(最大) | 477ms | 546ms(5xx 0) |
| Pod(最大) | gateway · catalog 3 | gateway · catalog 3 · 他 2(最小) — gateway · catalog は Pod あたり ~167 リクエスト/秒 · CPU 平均 32 · 37% |

- **SLO 内 — 2 回目の三つの塊がすべて消えた**: 開始の集中(H4 上げ 3 分)、共用 Redis のディスク停止(H1 流入制限専用 Redis)、keep-alive の偏り(H2)。測定中に catalog Pod を一つ退避(H6 — 三つのうち一つ 201 · 二つ 429 `disruption budget`)し、新 Pod が起動した後も 5xx 0。
- **ディスク · DB(docs/114 §2 — Ampere で iostat · pidstat 5 秒)**: 平均 `%util` 13 〜 15% · `w_await` 2.3ms、postgres CPU 平均 0.31 コア(最大 0.70)、DB 接続(アプリ Hikari の合計)最大 45 — `max_connections` 100 のまま。ディスクが 84 〜 90% の瞬間は二回(15:07 〜 15:10 · 15:47 〜 15:51、読み取り 1.5 〜 1.7GB/分 — 書き込みは小さい): **フィルターメニューの事前計算**(`FacetWarmer`)が新しい catalog Pod(HPA 拡張 15:04 · 退避後 15:41)の起動 5 分後に走り、その間に 6 時間(`catalog.facets.refresh-after`)を過ぎたメニューを再計算した(ログ `필터 메뉴 계산 2 〜 11 秒` · 同時刻の pidstat の読み取り上位は postgres)。欠陥ではない — 毎時の回が常に 277 〜 450 秒(Pod ごと)なのも同じ理由: キーごとに計算時刻が散らばり、毎時約 1/6 が 6 時間を超える。二つの瞬間も客の 5xx 0 · p99 28ms。Redis の追い出し 0(4.78MB / 256MB)。
- 同じ瞬間 postgres の CPU 待ちが実行の ~2 倍(Ampere 4 コアを JVM 起動 · メニュー計算と分け合う)— 短い集中、客への影響なし。
- ツール(今回直した): ① `ops/53 ceiling` の本番サイレンスが「段の数 × 5 + 30 分」で、維持 60 分に 35 分 — 手でもう一つ掛けた → 段ごとに(上げ + 維持 + 100 秒)+ 30 分 ② k6 Job がアプリノードに載った — 測定の終わる前に `down` すると測定が消える → `ops/tools/k6-job.sh` が `ecommerce.io/role=app` のノードを避ける(`K6_AVOID_ROLES`)。試験 `LoadK6ScriptTest` +2(変異二つ)。③ `kubectl get hpa -w` の記録(`hpa3-hpa.log`)は残せなかった — Pod 数は ceiling 表の最大値だけ。
- **結論**: アプリノード + HPA(gateway · catalog 目標 120%)で段 100(~490 リクエスト/秒)を一時間 SLO 内。プライマリを切り離す根拠はない — docs/114 の判定 **C**。

### 7-2. 次の実験 — バルクヘッド 25 対 50(2026-12-18 計画、まだ行っていない)

**なぜ**: 2026-12-18 の本番の測定(docs/91 §4-2-1)はアプリノードなしで gateway · catalog 1 Pod だった — 天井は 25 · 50 とも段 80(約 354 リクエスト/秒)で、50 は列を catalog のコネクション待ちに移すだけで悪かった(段 80 の p99 51 → 206ms)。ラボ(gateway 2 · catalog 2 → 3)では段 160 で 50 が明らかに良かった(5xx 1.9% → 0.004%)。つまり 50 が得かどうかは **catalog に受け手の Pod があるか**次第で、本番でその条件はこの実験だけだ。バルクヘッドは Pod ごとなので 25 でも gateway 3 Pod なら枠は 75(§7) — 問うのは「Pod が複数のとき Pod あたり 50 のほうが良いか」だ。

```bash
# 条件: 02:45 ~ 05:15 UTC の外 · 警報 0 · DB 作業なし · 測る間 push なし
./ops/68-hpa-trial.sh up
kubectl -n ecommerce get hpa gateway-server catalog-service      # 両方 3 になるまで — 増えている最中に測ると回ごとに Pod 数が違う

# 段: 11-30 は 25 で段 200 を越えた — 上限(既定 200)を上げないと天井が見えない(PROD_MAX_RATE は明示しないと上がらない)
M="PROD_READONLY=1 PROD_MAX_RATE=300 K6=ops/tools/k6-job.sh GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000 CLIENT_IPS=2000 PROM=http://localhost:9090 ALERTMANAGER=http://localhost:9093 CEILING_RATES=40,80,120,160,200,250,300 CEILING_HOLD=2m"

# 1) H25
env $M ./ops/53-load-k6.sh ceiling browse

# 2) 50 へ — そのときの本番チェックアウトの k8s/10 に一行を手で足す(バルクヘッド 50 は 2026-12-18 にリポジトリから消した)
#      GATEWAY_BULKHEAD_MAX_CONCURRENT: "50"      ← GATEWAY_RATE_LIMITER_REDIS_HOST の行の下
./ops/28-deploy.sh local --config-only --restart gateway-server  # 実験の目印があれば HPA の数をいまの値に固定する(§5)
for p in $(kubectl -n ecommerce get pods -l app=gateway-server -o name); do   # 数回のリクエストの後 — 三つの Pod すべて 50
  kubectl -n ecommerce exec $p -- sh -c 'curl -sk https://localhost:9180/actuator/prometheus' | grep '^resilience4j_bulkhead_max_allowed'; done
#    3 分温めてから

# 3) H50 — 1) と同じコマンド
env $M ./ops/53-load-k6.sh ceiling browse

# 4) 戻し → H25 再び: 手で足した行を消して同じ ops/28 → 三つの Pod 25 → 3 分 → 1) と同じコマンド
# 5) ./ops/68-hpa-trial.sh down → OCI コンソールで Stop
```

- **25 → 50 → 25 再び** で測る — 12-18 に catalog を再起動しないまま三回測ると old 領域が 46 → 96% まで溜まり、三回目の段 120 で全体 GC 548ms が出た(順序の効果)。二つの 25 が近いときだけ 50 との差を信じる。
- 比べるもの: 同じ段の p99 · 5xx · catalog のコネクション待ち · バルクヘッドの残り、天井の段。catalog のプールは Pod ごとに 5 なので 3 Pod なら 15 — 50 が待ちを増やすなら次の限界は DB プールだ。
- 判定: 50 が天井より下の段で悪くならず天井が上がれば「アプリノードを点けるときだけ 50」。そのとき `k8s/10` に入れるとアプリノードが消えている普段(1 Pod)にまた悪くなる(12-18)ので、**`ops/68 up` が 50 · `down` が 25 に変えるよう**ツールを直す。同じか悪ければ 25 のまま — この節に結果だけ書く。
- 時間: 測定一回が段 7 × 2 分 30 秒 ≈ 20 分、三回とアプリノードの起動 · 停止で約 1 時間 30 分。
