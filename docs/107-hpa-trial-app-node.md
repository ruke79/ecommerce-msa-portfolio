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

1. OCI コンソール: データノードと**同じ VCN · サブネット · セキュリティリスト**(ノード間通信 · kubelet 10250 · WireGuard 51820 がすでに開いている)に A1.Flex 4 OCPU / 24GB、Ubuntu arm64、ブートボリュームは小さく(合計 200GB の内)。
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
- アプリノードをなくす: `ops/68 down` → `./ops/45-multinode.sh remove <アプリノード>` → OCI で Terminate(ブートボリュームも削除を選ぶ)。
- 残りの確認: `kubectl -n ecommerce get hpa,pdb`(空であること) · `kubectl -n ecommerce get configmap hpa-trial`(ないこと)。
