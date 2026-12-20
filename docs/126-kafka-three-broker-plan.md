# 126. Kafka ブローカー 3 台 — 設計 · 切り替え計画

> 🌐 日本語

作成 2026-12-17（ユーザー — 「Kafka 3 の設計文書から」、本番反映はバルクヘッド · 天井測定の後） · 状態 📝 設計（§6 決定済み 2026-12-17 · コードなし）

> 🕰️ **2026-12-20 週次点検**: 「コードなし」は作成当時 — 同じ日から重ね合わせ `k8s-overlays/kafka-ha`(+ ミラー `kafka-ha-mirror.yaml`) · `ops/78`(status · topics · apply-manifest · cutover-check · tail · mirror-start · mirror-stop · retire-…) · `ops/02` の RF 3 · min ISR 2 · アラート `KafkaUnreachable` · `KafkaPartitionUnderReplicated` · `KafkaBrokerMissing` が入り、実習 P0 · P1(P1-1 ~ P1-4)は完了(§5)。本番はまだブローカー一つ — 切り替えは §4-5 のランブックでユーザーが窓で。
先行文書: [docs/89 §2-1](89-scale-out-migration-plan.md)（ブローカー 3 · RF 3 — 方法の骨組み） · [docs/121 §5 · §6 ③ · §7 順番 7 · §8](121-node-placement-plan.md)（置き場所 · 順序 · 変わる所） · [docs/119](119-redis-sentinel-design.md)（同じ形の先行作業 — オーバーレイ · 段階スクリプト · 実習リハーサル） · [docs/86 §3-1](86-self-hosted-datacenter.md) · [docs/12](12-dlq-rollout-idempotency-alerts.md)（DLT）

## 0. 一行

ブローカー兼コントローラー **一つ**（Ampere、RF 1）を **Ampere · データノード · 状態ノードに一つずつ — ブローカー兼 KRaft コントローラー 3 · RF 3 · `min.insync.replicas=2`** にする。今のクラスタを広げず、**新しいクラスタを横に立てて一つの窓で移る**（§3） — 旧クラスタは数日残す。本番の切り替えはバルクヘッド · 天井測定（docs/93 §0-6 ③）の**後** — ブローカー 3 + `acks=all` は書き込み遅延を変え、天井の基準線を濁す（docs/121 §7）。

## 1. 今

| 項目 | 値 | どこ |
|---|---|---|
| 形 | Deployment `kafka`（ns `kafka`） · `replicas: 1` · `Recreate` · イメージ `cp-kafka:7.6.1`（Kafka 3.6） | `k8s/90-dev-infra.yaml` |
| 役割 | `broker,controller` 一プロセス · クォーラム `1@localhost:9093`（静的） · `CLUSTER_ID` 固定 | 〃 |
| 複製 | トピック RF 1（`ops/02` 既定 `REPLICATION=1`） · `__consumer_offsets` RF 1 · トランザクションログ RF 1 · min ISR 1 | 〃 · `ops/02` |
| 保存 · 資源 | local-path 5Gi（Ampere） · ヒープ 512m · 要求 200m / 512Mi · 上限 1Gi | 〃 |
| リスナー | PLAINTEXT 9092（クラスタ内） — アプリは `KAFKA_SECURITY_PROTOCOL: "PLAINTEXT"`（prod が使う external オーバーレイ） | `k8s-overlays/external` |
| クライアントのアドレス | `KAFKA_URL: "kafka.kafka.svc.cluster.local:9092"` — 全サービスがプロデューサー · コンシューマーともにこの一つ | `k8s/10` · `application-common.yml` |
| プロデューサー | ほとんど `acks=all`（catalog · coupon · delivery · order · pay · user）、検索ログだけ `acks=1`（失ってよいもの） | 各 `KafkaProducerConfig` |
| Streams | saga-projection `REPLICATION_FACTOR_CONFIG = -1` = **ブローカーの既定値に従う** | `KafkaStreamsConfig` |
| メッセージの保護 | 注文 · 決済 · 配送などはアウトボックス（行が残って後で出る） — 直接送る所（メール · セキュリティ通知 · 加入ライフサイクル · 検索ログ · chat）は失敗するとその場で失うか再試行 | docs/89 §3 の表 |

**失うと何が起きるか**: ブローカー Pod が死ぬか Ampere のディスクが壊れると — アウトボックスの行は残って再送されるが、**まだ読まれていないメッセージ · コンシューマーオフセット · DLT が一緒に消える**（RF 1）。Pod の再起動（Recreate）の間、すべての発行が止まる — ゲームデー `kafka-pause`（docs/67）が測るのはまさにそれ。

## 2. 目標の形

| ノード | Pod | node.id | 役割 |
|---|---|---|---|
| Ampere（control-plane） | `kafka-ha-a-0` | 1 | broker,controller |
| データノード（`ecommerce.io/data`） | `kafka-ha-d-0` | 2 | broker,controller |
| 状態ノード（`ecommerce.io/state`） | `kafka-ha-s-0` | 3 | broker,controller |

- **ノードごとに StatefulSet 一つ**（`replicas: 1`） — docs/119 と同じ理由: 一つの StatefulSet は序数ごとにノードを変えられない。ヘッドレス Service `kafka-ha` → Pod ごとの固定名 `kafka-ha-a-0.kafka-ha.kafka.svc.cluster.local`。広告アドレス · クォーラムの投票者はこの名前（Pod IP ではない）。
- **同じネームスペース `kafka`** — ネットワークポリシー（k8s/95 · 97）がネームスペース単位なのでそのまま通る。すべてのオブジェクトに `ecommerce.io/infra: kafka-ha`（ops はそのラベルでだけ描画 · 比較 · 適用 — docs/119 の `redis-ha` と同じ形）。
- **クォーラム** `1@kafka-ha-a-0…:9093,2@kafka-ha-d-0…:9093,3@kafka-ha-s-0…:9093` — 過半数 2。新しい `CLUSTER_ID`（旧と別に — 旧クラスタのブローカーが誤って参加できないように）。
- **ブローカーの既定値**: `default.replication.factor=3` · `min.insync.replicas=2` · `offsets.topic.replication.factor=3` · `transaction.state.log.replication.factor=3` · `transaction.state.log.min.isr=2` · `auto.create.topics.enable=false` · `unclean.leader.election.enable=false`。`default.replication.factor=3` は saga-projection Streams の内部トピック（RF -1）を 3 で作らせる役目 — 抜けるとそれだけ RF 1 で残り、静かに単一障害点になる。
- **保存**: ノードごとに local-path 10Gi（今 5Gi — 保持 7 日 · DLT 14 日、今の使用量を P0 で測って決める）。ノードのディスク: 状態ノードのブロック 50GB を Redis 複製 · キャッシュシャードと共に使う。
- **資源**: Pod ごとにヒープ 512m · 要求 200m / 768Mi · 上限 1Gi（今と同じヒープ — コントローラーの分は小さい）。3 ノード合計で要求 +2Gi。
- **イメージ**: 旧と**同じ版**（`cp-kafka:7.6.1`）。版上げ（動的クォーラム · Kafka 4）は別に — この作業で変わるものを「ノード 3」一つに絞る。
- **ネットワーク**: ノード間の通信は flannel WireGuard トンネルの中（docs/107） — ブローカー間 PLAINTEXT をそのまま置く。自宅ノードには何も置かない（遠い RTT · 信頼できるノードではない — docs/121 §1）。
- **Service `kafka`**: 旧 Deployment を指したまま置く。新しいアドレスは `KAFKA_URL` に三つの名前をカンマで（ブートストラップ一つが死んでもつながるように）。

### 2-1. 場合ごとの表

| 場合 | 結果 | 客への影響 |
|---|---|---|
| 状態 · データノード一つが死ぬ | ISR 2 → `acks=all` の書き込み継続 · そのノードがリーダーだったパーティションは数秒でリーダー移動 · コントローラー過半数 2 維持 | なし（数秒の発行遅延） |
| Ampere のブローカー Pod だけ再起動 | 上と同じ — **今はこれが「すべての発行停止」** | なし |
| Ampere ごと死ぬ | 外の二つが過半数 · ISR 2 — クラスタは立つ。アプリも Ampere にあり一緒に死ぬ（docs/121 §5） | アプリが死んだのが原因 — Kafka は復旧時に待たせない |
| Ampere がネットワークで孤立 | 外の二つがコントローラー過半数 · Ampere のブローカーは ISR の外 → Ampere のアプリの `acks=all` 書き込み失敗（`NotEnoughReplicas`） → アウトボックスの行が残り、ネットワークが戻ると出る | 孤立の間サガが止まる — 分裂なし |
| 外の二つが同時に死ぬ | ISR 1 < 2 → 書き込み失敗 · コントローラー過半数なし | サガ停止（アウトボックスが守る） — 一つを戻せば回る |
| 直接送る所（メール · セキュリティ通知 …）の書き込み失敗 | その場で再試行の後に失敗ログ | 今（ブローカー一つ）より失敗する場合が減る |

`min.insync.replicas=2` を選んだ理由: 1 だと一ノードだけが受けたメッセージがそのノードと共に消えうる（RF 3 の意味がない）。3 だとノード一つが死ぬだけで書き込みが止まる。

## 3. なぜ新しいクラスタか — 今のものを広げない理由

| 道 | どうやって | 詰まる所 |
|---|---|---|
| **A. 新クラスタ + 一つの窓で切り替え**（推奨 — docs/89 §2-1） | 新しい 3 台を横に立て、トピックを先に作ってから `KAFKA_URL` を変える | 切り替えの瞬間の「尻尾」（§4-3） · コンシューマーオフセットが新しく始まる — B-110（すべて earliest）と処理台帳はこのために先に済ませてある |
| B. 今のものにブローカー二つを足して再配置 | broker 専用の二つを加え `kafka-reassign-partitions` で RF 3 | クォーラムが静的 `1@localhost` — 7.6（Kafka 3.6）はコントローラーを増やせない（動的クォーラム KIP-853 は 3.9 から · 旧い静的クォーラムを変える道は版によって違う — 実装時に確認）。**コントローラーが Ampere の一つのまま残り**、その Pod が再起動するとリーダー移動 · メタデータ変更が止まる。広告アドレス `kafka.kafka.svc` が Service なのでブローカー 3 台では使えない — 変えるにはどのみち全台再起動 |
| C. マネージド（Confluent · Aiven …） | external オーバーレイのコメントブロック | 常時無料がない（docs/32 §3） — 範囲外 |

B は切り替えの窓がないという利点があるが、コントローラーの単一障害点が残り「ノード一つを落としても立つ」（docs/89 段階 1 の完了条件）を満たせない。A を選ぶ。

## 4. 切り替え

### 4-1. 準備（本番に触れない — 測定中でも可能、push だけ遅らせる）

1. ✅ オーバーレイ `k8s-overlays/kafka-ha`（2026-12-17 — StatefulSet 3 · ヘッドレス（Ready 前でも名前が引ける） · PVC テンプレート 10Gi · ラベル、ガード `KafkaHaManifestTest` 五つ = 下の ④ の ① · ② · ⑤ + 同じ版 · CLUSTER_ID） — 基本 kustomization に入れない（適用は段階スクリプトでだけ — docs/119 と同じ）。
2. ✅（2026-12-17 — MirrorMaker 2 のミラーは P1 の後、試験 `KafkaHaScriptTest` 9） 段階スクリプト `ops/78-kafka-ha.sh`: `status`（クォーラム · ブローカー 3 · ISR の足りないパーティション · 旧クラスタのグループ遅延） · `apply-manifest`（ラベルでだけ） · `topics`（旧クラスタのトピック · パーティション数 · ポリシーを読み、新クラスタに RF 3 で — 中で `ops/02` を `REPLICATION=3`） · `cutover-check`（旧 DLT 0 · 旧グループ遅延 0 · 新クラスタの ISR すべて 3） · `tail`（切り替え後に旧クラスタに残った尻尾 — §4-3） · `retire-previous`（旧 Deployment を 0 に — 消さない）。✅ 尻尾ミラー（2026-12-17、§5-3 — 重ねがけ `kafka-ha-mirror.yaml` · 試験 `KafkaHaScriptTest` +5 · `KafkaHaManifestTest` +1）: `mirror-start`（cutover-check の前 — 前回の記録があれば `RESET_MIRROR=1`） · `cutover-check` がミラーの稼働を見る · `tail` がミラーが尻尾を移しきったか判定 · `mirror-stop`（旧 kafka が静かで移しきったときだけ 0） · `retire-previous` はミラー停止後だけ。
3. ✅（2026-12-17 — 3 台を指せば既定 RF 3 · min ISR 2、試験 `DltTopicsScriptTest` +2、ラボの新しい 3 台で「RF すべて ≥ 3」） `ops/02`: `REPLICATION=3` のときトピックごとに `min.insync.replicas=2` を一緒にかける · 既存トピックの RF が望む値と違えば知らせる（RF は `kafka-configs` では直せない — 再配置が必要）。
4. ガード（新 — 番号は実装時）: ① `kafka-ha` オーバーレイのブローカー既定値が §2 の一覧（特に `default.replication.factor=3` · `min.insync.replicas=2` · `auto.create.topics.enable=false`） ② ノードごとに StatefulSet 一つ · nodeSelector · テイント許容が §2 の表 ③ `KAFKA_URL` が 3 台なら三つの名前すべて · 旧 Service 名と混ぜない ④ `acks=all` でないプロデューサーは許可リスト（検索ログ）だけ ⑤ Streams の `REPLICATION_FACTOR_CONFIG` は -1（ブローカー既定）か 3。
5. 観測: Kafka 指標（JMX — ブローカーの under-replicated · offline パーティション · ISR の縮小 · アクティブコントローラー数）をノードの Prometheus へ。**収集ポートは B-119 ガードから決める**（docs/119 §5 と同じ問題 — 9180 は metrics-agent だけ）。警報: `UnderReplicatedPartitions > 0` 10 分 · `OfflinePartitions > 0` 即時 · アクティブコントローラー ≠ 1 · **ブローカーなし** — ✅ `KafkaUnreachable`（critical、2026-12-17 — 全コンシューマーの fetch の合計が 2 分 0 · for 2m。ブローカー数に関係なく今の本番にも使う。P0-1: それまでは 5 分の停止で警報 0、§5-1）。✅ 収集（2026-12-17）: JMX の代わりに **kafka-exporter 一つ**（ポート名 `metrics` 9308 — cp-kafka に JMX エージェントがなくイメージを変えない道、アクティブコントローラー数はないのでクォーラムは `ops/78 status`） · 警報 `KafkaPartitionBelowMinIsr`（critical、ISR < 2 が 1 分 — 書き込み失敗） · `KafkaPartitionUnderReplicated`（10 分） · `KafkaBrokerMissing`（5 分）、ラボ P1-2 で指標を確認（§5-2）。

### 4-2. 本番の順序（ユーザーが実行 — バルクヘッド · 天井測定の後）

| 段階 | 何を | 戻し |
|---|---|---|
| K0 | デプロイ前バックアップ（`ops/72`） · 測定 · DB 作業と重ならない窓 · 警報 0 | — |
| K1 | `ops/78 apply-manifest` — 新しい 3 台を立てる（アプリは旧クラスタのまま） · `status` でクォーラム 3 · ブローカー 3 | `retire-new`（新しい 3 台を 0 に） |
| K2 | `ops/78 topics` — 旧トピック · パーティション数そのままで RF 3 · min ISR 2 · コンパクショントピックのポリシー確認 | 新トピックを消す — アプリはまだ使わない |
| K3 | 旧 DLT の整理（`ops/56 list` → 必要なものを再送 → 空に） — 新クラスタへは移さない（docs/89 §2-1 ③） | — |
| K4 | `ops/78 mirror-start`（尻尾ミラー — latest からなので記録の前に） → コミット: `k8s/10` の `KAFKA_URL` を三つの名前に → `ops/78 cutover-check`（旧グループ遅延 0） → **すぐ** `ops/28 local --config-only` + Kafka を使う Java サービスをすべて再起動 | `KAFKA_URL` を戻して同じ再起動 — **新クラスタにだけあるメッセージが生まれるまでに限る**（§4-4） |
| K5 | `ops/78 tail` — 切り替え中に旧クラスタへ入った尻尾をミラーが移しきったか（§4-3） → `mirror-stop` · `status` で新クラスタのグループがすべてつながったか | — |
| K6 | 一日見守る — サガ · メール · 通知 · saga-projection の再構築（Streams の状態は新クラスタで earliest から作り直す） | — |
| K7 | `ops/78 retire-previous` — 旧 Deployment 0（PVC は残す） · 数日後に消すか決める | 旧 Deployment 1 · `KAFKA_URL` を戻す |

### 4-3. 切り替えの瞬間の尻尾

サービスごとに `KAFKA_URL` 一つをプロデューサー · コンシューマーが共に使う。再起動はサービスごとに順に回るので、短い間 **「プロデューサーはまだ旧クラスタ · そのトピックのコンシューマーはもう新クラスタ」** という隙間ができる — その隙間に旧クラスタへ書かれたメッセージは誰も読まない。

| 道 | どうやって | 代価 |
|---|---|---|
| **① ミラーで尻尾を移す**（推奨） | K4 の直前に MirrorMaker 2（同じイメージの `connect-mirror-maker`）を旧 → 新、`IdentityReplicationPolicy`（トピック名そのまま） · 元のコンシューマーは **latest から**（過去 7 日を送り直さない） · オフセット同期オフ。K5 で旧クラスタに新しい書き込みがなくミラー遅延 0 なら止める | 隙間の間に旧コンシューマーがすでに読んだメッセージが新クラスタでもう一度読まれる（分単位） — 処理台帳 · 冪等処理が受ける（docs/89 §2-1 ①）。**台帳のないグループ**（メール送信など）は同じメールが二度行きうる → P0 でグループ一覧を見直して減らす |
| ② ミラーなし · 尻尾は手で | K5 で旧クラスタのグループ遅延を見て、残ったメッセージを送り直す | 値がバイナリ（Avro など）のトピックはコンソールツールでそのまま移しにくい · アウトボックスでないメッセージは作り直せない |

客の少ない窓なら尻尾は 0 〜 数件 — それでも「0 だと信じる」代わりに `tail` が数えて見せる。

### 4-4. 戻しの限界

切り替え後に新クラスタだけで出たメッセージ（アウトボックスの行がすでに PUBLISHED）は旧クラスタへ作り直せない — **戻しは新クラスタのグループ遅延が 0 のときだけ**。戻した後、旧クラスタのグループのオフセットは切り替え前の位置なので、その間に旧クラスタへ入ったものだけを読む。一日過ぎたら、戻すより前へ直す。

### 4-5. 本番ランブック — コマンド単位(2026-12-18、ユーザーが実行)

バルクヘッド · 天井の測定が終わり(2026-12-18、docs/91 §4-2-1)本番切り替えの前提が解けた。ラボのリハーサル(§5-6 のツール)と同じ順序を本番のコマンドに移したもの — ラボのツールはラボのクラスターでしか動かないので、本番では以下を手で打つ。すべて本番ノードのチェックアウトのルートで。

**A. 窓の前(いつでも — アプリに触れない)**

```bash
# A1) 本番チェックアウトを移す — いまは 256015e98 + 手で入れた Sentinel の三つの値(k8s/10)
git status --short                      # ' M k8s/10-configmap.yaml' 一つだけのはず
git diff k8s/10-configmap.yaml          # SPRING_DATA_REDIS_SENTINEL_* の三行だけ — ほかがあれば止まる
git stash && git fetch -q origin && git switch --detach <improve の最新コミット>
grep -n 'SENTINEL\|GATEWAY_BULKHEAD\|KAFKA_URL' k8s/10-configmap.yaml
#   SENTINEL 三行(コミットにある)· BULKHEAD なし · KAFKA_URL は旧 "kafka.kafka.svc.cluster.local:9092" — 合っていれば git stash drop
git diff --stat 256015e98 HEAD -- k8s/ k8s-overlays/external   # このランブックを書いた時点: k8s/10(Sentinel · 値の変化なし)· k8s/97 · metrics-agent

# A2) 観測 — 新しい 3 台の指標 · 警報が切り替えの前に立っていること
./ops/35-network-policy.sh egress-apply                         # k8s/97 — kafka-exporter 9308 の許可(叩いてみて塞がれば戻す)
kubectl apply -f k8s-overlays/external/metrics-agent.yaml && kubectl -n ecommerce rollout restart deploy/metrics-agent   # kafka-ha の収集ジョブ
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d --force-recreate prometheus
curl -s localhost:9090/api/v1/rules | grep -o 'Kafka[A-Za-z]*' | sort -u   # KafkaUnreachable · KafkaPartitionBelowMinIsr · …UnderReplicated · KafkaBrokerMissing

# A3) 空き — 三つのノードに Pod ごとの要求 768Mi(+ Ampere にミラー 384Mi · exporter)
kubectl describe node <各ノード> | sed -n '/Allocated resources/,/Events/p'   # memory requests に 1.2Gi の余裕
#   状態ノードのディスク: そのノードで df -h /var/lib/rancher/k3s/storage — 10Gi の PVC 一つ + Redis の複製 · キャッシュシャード(docs/107 §3-3)
```

**B. 窓(約 40 分 — 02:45 ~ 05:15 UTC の外 · お客様の少ない時間 · 警報 0 · デプロイ · 測定 · DB 作業なし · その間 push なし)**

```bash
# K0) デプロイ前バックアップ — 戻す地点
./ops/72-predeploy-backup.sh check && ./ops/72-predeploy-backup.sh take running

# K1) 新しい 3 台を立てる — アプリは旧 kafka のまま
./ops/78-kafka-ha.sh apply-manifest      # 差分を見せて尋ねる(ラベル kafka-ha だけ)
./ops/78-kafka-ha.sh status              # クォーラム [1,2,3] · ブローカー 3 · ISR 不足 0 — でなければここで retire-new

# K2) トピック — 旧のまま(パーティション数 · 設定)RF 3 · min ISR 2、DLT まで
./ops/78-kafka-ha.sh topics
KUBE_WORKLOAD=pod/kafka-ha-a-0 ./ops/02-create-dlt-topics.sh
./ops/78-kafka-ha.sh status              # 「RF すべて ≥ 3」

# K3) 旧 DLT — 新しい 3 台へは移さない
./ops/56-dlt-replay.sh list <トピック>.DLT   # 残っていれば送り直すかを決めて空にする(cutover-check が旧 DLT 0 を見る)

# K4) 切り替え — ミラー(尻尾)→ 確認 → すぐにアプリ再起動
./ops/78-kafka-ha.sh mirror-start        # 前回のミラーの記録があると言われたら RESET_MIRROR=1
git fetch -q origin && git switch --detach <切り替えコミット>   # KAFKA_URL を三つの名前にしたコミット — 窓の直前に作って push する(下)
grep -n 'KAFKA_URL\|SENTINEL' k8s/10-configmap.yaml     # KAFKA_URL 三つの名前 · SENTINEL 三行
./ops/78-kafka-ha.sh cutover-check       # 旧グループの遅れ 0 · 旧 DLT 0 · ミラー稼働 · 新しい 3 台の ISR 3 — 通ればすぐ次の行
./ops/28-deploy.sh local --config-only --restart cart-service --restart catalog-service --restart chat-service \
  --restart coupon-service --restart order-service --restart pay-service --restart user-service \
  --restart delivery-service --restart notification-service --restart saga-projection
kubectl -n ecommerce exec deploy/order-service -- printenv KAFKA_URL   # 三つの名前

# K5) 尻尾 — 切り替え中に旧 kafka に入ったものをミラーが移し終えたか
./ops/78-kafka-ha.sh tail                # 「ミラーがすべて新しい 3 台に移した」または尻尾 0
./ops/78-kafka-ha.sh mirror-stop         # 旧 kafka が 30 秒静かで移し終えたときだけ 0 に
./ops/78-kafka-ha.sh status              # 新しい 3 台のグループがすべて付いた · 遅れ 0 · アプリの KAFKA_URL 三つの名前
```

- **切り替えコミット**: `k8s/10` の `KAFKA_URL` 一行だけを変えたコミットを**窓の直前に**作って push する(言っていただければそのときの improve の上に)。前もって improve に入れない — その間に誰かが `ops/28 --config-only` を回すと窓の外で切り替わる。イメージは変えない(設定だけ)。
- **戻し(窓の中 — §4-4 の限界の中でだけ)**: 新しい 3 台のグループの遅れが 0 のとき `git switch --detach <K4 の前のコミット>` で前のチェックアウト → K4 と同じ `ops/28` 再起動 → `printenv KAFKA_URL` が旧アドレス → 必要なら `mirror-stop` · `retire-new`。ラボの戻しは ~4 分(§5-6)。
- お客様側の確認: 窓の間サイト · 外部プローブ 200、警報(`KafkaUnreachable` など)0、アウトボックスは再起動の間少し溜まって 0(ラボの溜まり最大 1 ~ 数件)。ラボの ops/28 再起動時の 5xx 数件は Kafka と関係ないロールアウトの分だった(§5-6 の判定)。

**C. 窓の後**

| いつ | 何を |
|---|---|
| その日 | 切り替えコミットを improve に入れ、運用記録 · この文書に結果を書く |
| 一日(K6) | サガ · メール · 通知 · saga-projection の再構築(Streams の状態は新しい 3 台で earliest から)· `ops/78 status` · Kafka 警報 0 |
| 一週間以内(K7) | `./ops/78-kafka-ha.sh retire-previous` — 旧 Deployment 0 · PVC は残す(§6 ⑤: 一週間後に PVC を消すか) |
| その後 | game-day の `kafka-pause` を「ブローカー一つ」に(§8)· docs/89 §2-1 · docs/121 §7 · docs/124 の更新 |

## 5. 試験 · 実習（P0 · P1）

「先回り」の原則どおり — 本番が暇でも**実習クラスタで問題が見えることを先に再現**し、同じ再現で解けることを測る。

| 順番 | 何を | 合格 |
|---|---|---|
| P0-1 | 今の形（ブローカー一つ）でゲームデー `kafka-pause`（ブローカー 300 秒停止） + 注文の流れ | 基準 — 止まっている間に未送信の行が積もりサガが止まる（今の限界を数字で） |
| P0-2 | 今の使用量 — トピックごとのサイズ · 一日の増加量 · グループ一覧（台帳あり / なし） | §2 の保存サイズ · §4-3 ① の「台帳のないグループ」一覧 |
| P1-1 | 実習に新しい 3 台 · K1 〜 K5 のリハーサル（ミラー含む） — 注文を流しながら切り替え | 失ったメッセージ 0 · 二重処理は台帳が止めたものだけ · 尻尾の数 |
| P1-2 | 新しい 3 台でブローカー一つ停止（データ · 状態ノードの位置） | サガが最後まで — docs/89 段階 1 の完了条件 |
| P1-3 | Ampere の位置のブローカー停止 · 外の二つ停止 · ネットワーク孤立（可能なら） | §2-1 の表どおり · 分裂なし |
| P1-4 | 書き込み遅延 — 同じ注文負荷で RF 1 対 RF 3 + `acks=all` の発行 p99 | 増えた分を記録（天井測定の後、本番の基準線に足す） |

コンテナ試験（Testcontainers）: ブローカー 3 台のクラスタで一つを止めても `acks=all` の発行 · 消費が続くか — `@Tag("containers")`。


### 5-1. P0 の結果（2026-12-17、実習クラスタ — サーバー 1 · データノード 1 · エージェント 3、ブローカーはデータノード、アプリはサービスごとに 2 Pod）

**P0-1 — ブローカー一つでの `kafka-pause`（09:29 〜 09:36 UTC）**: 注文負荷（`ops/53 order` — 銀行振込、毎秒 1 件 · 11 分）の最中にゲームデー `kafka-pause`（kafka replicas 0 · 300 秒）。

| 見たもの | 値 |
|---|---|
| 注文作成 | **続く** — リクエスト 7,256 失敗 0 · checks 14,390 / 14,390 · `order_create` p99 163ms |
| アウトボックス未送信（注文 → 決済） | 300 秒で 0 → **1,017**（約 3.4 行/秒 — 注文一つに行が複数） · 決済 → 注文 0（銀行振込なので決済イベントなし） |
| 戻した後 | ブローカー Ready 21 秒 · アウトボックス 0 までさらに 21 秒（計 約 42 秒） · FAILED 0 · サービス再起動 0 · 残ったコンシューマー遅延 0 |
| サガ | 止まっている間、次の段階へ進むイベントがアウトボックスに積もり、戻した後に出た — 注文ごとの段階は個別に見ていない（銀行振込なので決済 · 配送の段階まで進まない流れ） |
| 信号 | **5 分の間に鳴った警報なし** — Kafka がなくなったことを直接見る警報がない。最も早いのは `OutboxPublishLagging`（最古の行 > 300 秒 · for 10m） → 早くても約 15 分 |

読み: アウトボックスのおかげで**失ったものはない** — 今の形の代価は「止まった時間だけサガが止まる」と「15 分間だれも気づかない」。ブローカー 3 台なら同じこと（Pod 一つの再起動）が数秒のリーダー移動になる — P1-2 で同じ負荷で測る。警報を一つ §4-1 ⑤ に足す: **ブローカーなし**（アクティブコントローラー 0 または収集失敗 2 分） — ブローカー 3 台になる前にも役に立つ（今の本番にも）。

**P0-2 — 今の使用量 · トピック · グループ（実習）**

- 全体 **679MB** · トピック 59 · パーティション 209。大きいもの: `order-timeline` 311MB · その Streams changelog 258MB · repartition 45MB · `order-saga-state` 25MB — ほとんど saga-projection。残りは 1MB 未満。RF 3 ならブローカーごとに全部を一揃い → **10Gi で十分**（§6 ④ そのまま）。
- **主要トピック 31 個がパーティション 1 — ブローカーの自動作成**（`order` · `payment` · `cart-empty` · `outgoing-mail` …）。`ops/02` が作るのは DLT（パーティション 3） · 状態トピック · `SOURCE_TOPICS`（order · payment · order-status）だけで、実習ではアプリが先に起動して自動作成が勝った（docs/89 の「注文トピック パーティション 3」と違う — **本番の値は本番で確認**）。新クラスタは `auto.create.topics.enable=false` なので → `ops/78 topics` は**旧クラスタにあるすべてのトピック**（DLT · Streams 内部を含む）をそのパーティション数 · ポリシーのまま移す · 切り替え後の新トピックは `ops/02` でだけ（ガード候補 ⑥: コードのトピック名 = `ops/02` が作る一覧）。
- コンシューマーグループ 32 個 · すべて遅延 0。「台帳のないグループ」（§4-3 ①）の洗い出しは P1-1 リハーサルの前にコードから（グループ → リスナー → 処理台帳 / 冪等かどうか）。

実習側の設定変更: ゲートウェイの流入制限 `ops/53 limits load`（2000 / 4000 — 負荷スクリプトが既定値を拒む） — 実習にそのまま置く。

### 5-2. P1 結果(2026-12-17、ラボクラスタ — 新しい 3 台はサーバー · データノード · 状態ラベルのノード、アプリはサービスごとに 2 Pod)

**K1 · K2**: `ops/78 apply-manifest` — 3 ブローカー · クォーラム [1,2,3] · ブローカー 3。最初に同時に起動したとき 1 台が 1 回再起動(互いの名前がまだ DNS になく、クォーラムを約 70 秒待って諦め → 2 回目でつながった、害なし)。`ops/78 topics` — 57 個を 75 秒で、コンパクション設定そのまま · RF 3 · min ISR 2。`ops/02`(KUBE_WORKLOAD=pod/kafka-ha-a-0) — 「RF すべて ≥ 3」。

**P1-1 — 注文負荷(毎秒 1 件)中の切り替え(11:54 〜 12:12 UTC)**

| 見たもの | 値 |
|---|---|
| `cutover-check` | 負荷中は **12 回すべて失敗** — saga-projection の遅延が常に数件(Streams 内部 `…-repartition` 5 〜 11 · 元の `order-status` 2): commit 間隔ぶん残り 0 になれない → 修正: Streams 内部トピックは判定から外し、許容値 `LAG_MAX`(既定 0 — 静かな窓)を置く。本当の判定は切り替え後の `tail`(旧グループ遅延 0 · 尻尾 0) |
| 注文 | リクエスト 8,566 失敗 0 · checks 17,010 / 17,010 · 5xx 0 · 窓内の注文 764 件すべて CANCELED(シナリオどおり) · アウトボックス未送信 最大 1 · FAILED 0 |
| 新しい 3 台 | グループ 28 個すべて遅延 0 · ISR 不足 0 |
| 🐛 尻尾 | **order-status 1,859 · order-timeline 212 · order-completed 200** — 下のミスで order の Pod 一つが約 10 分旧 kafka に残って書いた。新しい 3 台へ移った saga-projection(旧側の遅延 1,545) · notification(`order-completed` 200)はそれを読めなかった。`order-completed` は**自動購入確定スケジューラが直接送ったもの**(アウトボックスではない) — お客様への通知 200 件が抜け、作り直せない |
| `tail` の修正 | ブローカー内部(`__consumer_offsets` 319 · `__transaction_state` 516) · Streams 内部トピックを尻尾として数えていた → 除く |

- ⚠️ ミス: `ops/28 demo --config-only` は ConfigMap **全体**をチェックアウトの値で上書きする — 今日本番に入れた Sentinel の 3 値までラボに入り、Sentinel を止めているラボで cart · catalog · chat · user · order の新 Pod が起動失敗(旧 Pod が残りお客様のエラーは 0)。ラボの値(Sentinel 3 行を除く)で再適用し 3 分 28 秒で完了。本番ではチェックアウト = 本番の値なのでこれは起きないが、**ロールアウトが詰まり旧 Pod が残る時間がそのまま尻尾になる**ことを示した。
- 読み: 尻尾は「再起動の数分」ではなく「旧アドレスで書く Pod が一つでも残る時間」だけ生まれる。直接送るメッセージ(スケジューラ · メール · セキュリティ通知)はアウトボックスのように出し直されない → 本番 K4 の前に ① ミラー(MirrorMaker 2, §4-3 ①)を入れ、② 窓の間は自動購入確定のようなスケジューラを止めるかその時刻を避ける。ラボは新しい 3 台につないだままにする(旧 kafka は尻尾があり `retire-previous` が拒否する)。

**P1-2 — 新しい 3 台でデータノード位置のブローカーを 300 秒停止(12:14 〜 12:24 UTC、注文負荷 毎秒 1 件)**

| 見たもの | 値 |
|---|---|
| 注文 | リクエスト 5,925 失敗 0 · checks 11,728 / 11,728 · 5xx 0 · 窓内の注文 524 件すべて CANCELED · アウトボックス未送信 最大 1 · FAILED 0 |
| アプリ | order · pay · notification · saga-projection · cart のログに Kafka エラー行 0 · 再起動 0 |
| 指標(exporter) | ブローカー 3 → 2 · 複製不足のパーティション 209(全部) · **ISR < 2 のパーティション 0**(書き込みは止まらない) · fetch 合計は 0 にならない(`KafkaUnreachable` は静か — 正しい) |
| 戻し | Ready 21 秒 · 1 秒後に複製不足 0 · グループ遅延 0 |

P0-1(ブローカー 1 台 · 同じ 300 秒)ではアウトボックスが 1,017 まで溜まりサーガが止まった — 3 台ではお客様側に変化がない。警報: `KafkaBrokerMissing`(5 分)は 300 秒停止なら境界 · `KafkaPartitionUnderReplicated`(10 分)は鳴らないのが正しい(ラボの Prometheus は規則ファイルが旧版なので発火は見ず、式を直接問い合わせた)。

P1-3 は §5-4 · P1-4 は §5-5 — P1 終わり。

### 5-3. ミラーを入れた P1-1 のやり直し(2026-12-17、ラボ — 同じ負荷: 注文毎秒 1 件 13 分)

先に**戻し**(§4-4): ミラー 0 → ラボの ConfigMap(Sentinel の 3 行を除く · 旧アドレス)で `ops/28 demo --config-only` + 十サービス再起動 — 3 分 47 秒 · rc 0、旧コンシューマーが前回の尻尾をすべて読み旧グループ遅延 0。

| 段階 | 結果 |
|---|---|
| ミラー設定の実測 | 探針トピックに 5 件 → ミラー → 3 件: 新しい 3 台には **3 件だけ**(latest から — 過去を書き直さない) · 記録のキー `["MirrorSourceConnector",{…"topic":…,"partition":…}]` 値 `{"offset":<最後のレコード>}` |
| 🐛 ミラー設定二つ | ① イメージの `connect-mirror-maker` が存在しない場所の log4j 設定を探し**ログが一行も出なかった** → ConfigMap に標準出力の設定 ② 記録周期 `offset.flush.interval.ms` は接頭辞なしでも `old->new.` でもワーカーに入らず 60 秒のまま → **`new.`(対象クラスタ)接頭辞**で 5 秒 |
| 🐛 `mirror-start` | ミラーは 2 分以内に 106 パーティションを移し始めたのに 180 秒待ちが失敗 — `kubectl logs \| grep -q` が最初の一致で切り kubectl が SIGPIPE で失敗、`pipefail` が判定を反転(短い試験ログでは見えない) → 最後まで読む、試験の偽ログを 20 万行に(変異 `grep -q` の失敗を確認)。実行スクリプトにも確認 12 回失敗の後に切り替えへ進む欠陥があり、記録は切り替え開始 29 秒後(最初の再起動の前)に手で取った — ミラーはその 3 分前から動いていた |
| 切り替え(4 分 18 秒) | リクエスト 8,567 · 失敗 2(5xx 2 — カート追加 · 注文作成が一回ずつ、再起動中の Pod が接続を切った `Connection reset by peer` — ラボの `ops/28` がサービスごとに Pod を二つに増やさず再起動するモードのため、Kafka とは無関係) · 窓内の注文 763 件すべて CANCELED · アウトボックス未送信 最大 1 · FAILED 0 |
| 尻尾 | **321(order-status 211 · order-timeline 110) — ミラーがすべて新しい 3 台へ移した**(`tail` 3 回 · 旧レコードの探針でトランザクションマーカーを確認)。初回(ミラーなし)の 2,271 · 欠落と比べて |
| `mirror-stop` | 旧 kafka 30 秒間新しい書き込みなし → 尻尾移しきり → ミラー 0 |
| 新しい 3 台のグループ | 28 個すべて遅延 0 — ミラーで来たメッセージまで読んだ · 旧側に残った遅延 saga-projection 55 はミラーが移したもので捨ててよい |

読み:
- ミラーを立てた後 · 切り替え前に旧 kafka へ書かれたメッセージは新しい 3 台で**もう一度**読まれる(今回ミラー開始 ~15:56 → 最後の再起動 16:05、約 9 分ぶん) — 今回の注文 763 件はすべて一つの状態で終わり新グループ遅延 0。通知の `order-completed` は `sourceEventId` UNIQUE で一つだけ作る → 直接送るスケジューラーのメッセージもミラーが移すので**切り替え窓の間スケジューラーを別に止めない**(§5-2 の対策二つのうち一つで足りる)。本番では `mirror-start` を K4 の直前に — ミラーが長く動くほど二度読まれる量が増える。
- ミラーを止めて立て直すと前回の記録の位置から続ける → `mirror-start` は記録が残っていれば拒否し `RESET_MIRROR=1` ならその記録トピックを消す(戻しの後にもう一度切り替えるとき)。

### 5-4. P1-3 の結果(2026-12-17 23:45 ~ 12-18 00:16 UTC、ラボ — 新しい 3 台、段階ごとに注文負荷毎秒 1 件を別々に)

段階ごとに事前点検(ブローカー 3 台 Ready · 複製不足 0 · アプリ準備)を通ってから始めた。

| | ① Ampere 位置(a) 300 秒停止 | ② 外の二つ(d · s) 180 秒同時停止 | ③ Ampere 位置の Kafka ネットワーク孤立 ~235 秒 |
|---|---|---|---|
| コントローラー | 1 → 2(epoch 36 → 37)、15 秒以内に見えた | a が「リーダー 1 · epoch 38」と答えたまま過半数なし(下) | 1 → 3(epoch 38 → 40、選挙二回) |
| 指標(exporter) | ブローカー 2 · 複製不足 243(全部) · **ISR < 2 0** | ブローカー 1 · **ISR < 2 243(全部)** — `KafkaPartitionBelowMinIsr` が鳴る場面 | ブローカー 2 · 複製不足 243 · **ISR < 2 0** |
| 書き込み | 続く | **すべて失敗** — order アウトボックス STARTED 0 → **624**(3 分) · 戻して 30 秒以内に 0 | 続く(外の二つが ISR) |
| お客様 | 要求 6,585 失敗 0 · 窓内の注文 584 件すべて CANCELED | 要求 5,265 失敗 0 · 注文 464 件すべて CANCELED(サガは戻した後に完了) | 要求 5,265 失敗 0 · 注文 464 件すべて CANCELED |
| アウトボックスの溜まり最大 · FAILED | 1 · 0 | 624 · 0 | 0 · 0 |
| アプリ | 再起動 0 · グループ遅延 0 | 再起動 0 · エラーは order アウトボックス中継の「次にまた」(120 秒失効バッチ)だけ | 再起動 0 · サーバーノードのポッドのコンシューマーがコーディネーターを失いリバランス(cart · delivery · catalog INFO/WARN) · order 送信の再試行 2 |
| 戻し | Ready 20 秒 · 複製不足 0 22 秒 | Ready 21 秒 · 0 23 秒 | ルール削除後、複製不足 0 10 秒 |
| `KafkaUnreachable` | 静か(fetch 合計 > 0) | 静か(a からの読み取りは続く) | 静か |

- **分裂なし(③)**: 孤立を解いた後 a が切り詰めた(truncate)のは `__cluster_metadata` 1 · `__consumer_offsets` 10 パーティション — 孤立の間に一人で足したがコミットされなかったもの(min ISR 2 なので応答も出ていない)。**業務トピックは一つも切られなかった** — 応答済みの書き込みは失っていない。
- **Kafka 3.6 の孤立したコントローラーリーダーは退かない**(② の a · ③ の a): 過半数を失っても自分がリーダーだと答える(check-quorum がない版)。メタデータは過半数なしにコミットされないので害はないが、**孤立したブローカーに `kafka-metadata-quorum describe` を聞くと誤ったリーダーを見る** — 判定は外の二つに聞く — リハーサルの道具は d → s → a の順で聞き、`ops/78 status` は既定が a(`NEW_POD`)なので a が孤立 · 停止しているときは `NEW_POD=kafka-ha-d-0 ./ops/78-kafka-ha.sh status`。
- **② は §2-1 の「外の二つが同時に死ぬ」どおり**: 書き込み失敗 → アウトボックスが守る → 一つだけ戻しても回る。お客様の HTTP は失敗しなかった(注文受付は DB · アウトボックスまで — サガだけ 3 分止まる)。
- **③ の限界**: ラボのアプリはサービスごとに 2 ポッドが複数ノードに散らばり、サーバーノードのポッドだけが孤立した — 本番はアプリがほぼ Ampere にあるので孤立 = Ampere アプリの書き込み失敗(§2-1) → ② と同じ形(アウトボックスが受ける)。このラボが示したのはクラスター側(外の二つが過半数 · 分裂なし · 戻し 10 秒)。
- 道具の最初の版の傷: 孤立後の「20 秒待ち」の間、孤立した a に聞くコマンドがタイムアウトを待ち、事故の長さが 180 秒 → 約 235 秒になった — 判定には支障なし。

### 5-5. P1-4 の結果 — 発行遅延 RF 1 対 RF 3(2026-12-18 01:28 ~ 02:07 UTC、ラボ)

条件: 注文負荷毎秒 1 件(8 分)の間、ブローカーのないアプリノードの測定クライアント(ブローカーと同じイメージ)から `kafka-producer-perf-test` — `acks=all` · 冪等 · `linger.ms=0` · 512 バイト · 毎秒 50 件 · 3 分 × 2 回、探針トピックはパーティション 3(新しい 3 台 RF 3 · min ISR 2 / 旧 kafka RF 1)。順序: 新しい 3 台 → `rollback` → 旧 kafka → `cutover` で新しい 3 台へ戻す。

| | 旧 kafka(RF 1) | 新しい 3 台(RF 3 · min ISR 2 · `acks=all`) | 増えた分 |
|---|---|---|---|
| p50 | 1 ms | 3 ms | +2 ms |
| p95 | 2 ms | 4 ~ 5 ms | +2 ~ 3 ms |
| **p99** | **3 ms** | **9 ms** | **+6 ms** |
| p99.9 | 16 ~ 17 ms | 16 ~ 123 ms | 一回だけ跳ねた |
| 平均 | 1.26 ~ 1.29 ms | 3.17 ~ 3.24 ms | +1.9 ms |
| 最大 | 238 ~ 265 ms | 255 ~ 341 ms | 両方とも最初の接続 · メタデータ |
| アプリ KafkaTemplate 平均(order · user) | 1.6 · 2.2 ms | 3.1 · 5.4 ms | +1.5 · +3.2 ms |
| お客様 | 要求 5,925 失敗 0 · 窓内の注文 524 件すべて CANCELED | 同じ | — |

- 増えたのはフォロワー一つが受け取るまでの往復(min ISR 2 — ノード間一ホップ)。**p99 +6ms はお客様の要求時間に直接は乗らない** — 発行はアウトボックス中継が要求の外で行う(注文受付は DB · アウトボックスまで)。サガ一周(k6 `purchase_duration` p50 1.2 ~ 1.3 秒)で発行数回 × 2 ~ 3ms はこの負荷では見分けられなかった。
- アプリの最大(旧側 order 198 · user 893ms)と注文作成 p99(旧側 260ms)は、旧側の測定が `rollback` の再起動直後だったための冷えた JVM · 最初の接続のせい — RF の比較には使わない(比較の基準は perf-test)。
- 最初の試みは 01:20 ~ 01:26 に同じホストの別の VM が動いたため止めて最初から測り直した — その値は使わない。
- ラボの値 — 本番はノードが別の機械で間が WireGuard トンネルなので、フォロワーの往復がその RTT 分さらに乗る。本番の基準線に足す値は「ラボ +6ms(p99) + 本番ノード間 RTT の差」 — 天井測定の後に本番ノード間で同じ形で測り直す。
- 付記: 道具版 `cutover` の最初の実行 — `mirror-start` · `cutover-check` 一回目で通過 · 切り替え 3 分 37 秒 · 尻尾 476(トピック 2)すべてミラーが移した · `mirror-stop` · 要求 8,578 失敗 0 · 注文 765 件すべて CANCELED。


## 6. 決めること（ユーザー） — ✅ 2026-12-17 五つとも推奨案どおり

1. ✅ **道 A（新クラスタ + 一つの窓で切り替え）** にするか — 推奨。B はコントローラーの単一障害点が残る（§3）。
2. ✅ **尻尾: ① ミラー（MirrorMaker 2）** にするか — 推奨。② は手で。→ 実装 · ラボ ✅（2026-12-17、§5-3）。
3. ✅ **同じ版（7.6.1）** で移り、版上げは別に — 推奨。
4. ✅ **保存 10Gi**（P0-2 で見直す） · 状態ノードのディスクを Redis · キャッシュと分け合う。
5. ✅ **旧クラスタを残す期間** — 一週間（推奨、戻しは §4-4 の限界の中でだけ）の後に PVC を消すか。

## 7. 順序 · 残り

docs/121 §7 順番 7 — バルクヘッド · 天井測定（順番 6）の後。今できること: この文書（✅ 2026-12-17） → §6 の決定 → P0 実習 · オーバーレイ · `ops/78` · ガード · 指標ポート（測定の窓には push しない） → P1 リハーサル → 本番 K0 〜 K7。 🕰️ 2026-12-18: バルクヘッド · 天井の測定が終わり → 本番の前提が解けた · コマンド単位のランブック §4-5(窓はユーザーが決める)。

## 8. 変わる所（実装時）

- 新規: `k8s-overlays/kafka-ha` · `ops/78-kafka-ha.sh` · 試験（スクリプト · ガード · コンテナ）。
- 修正: `k8s/10` `KAFKA_URL`（K4） · `ops/02`（min ISR · RF の警告） · ネットワークポリシーはネームスペース単位なのでそのまま（実装時に確認 — ブローカー間 9092 · 9093） · 観測オーバーレイ（JMX 収集 · 警報） · ゲームデー `kafka-pause` を「ブローカー一つ」に（game-day ブランチ）。
- 文書: docs/89 §2-1 の進行 · docs/121 §7 · docs/91 §7（ノード一つが死んでも立つ — SLO の表） · docs/124（警報ランブックに新しい警報）。
- そのまま: `k8s/90-dev-infra.yaml` の旧 Kafka ブロック（消さない — 他のインフラと一緒にある、旧いものは K7 で 0 にするだけ）。
