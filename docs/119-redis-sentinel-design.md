# 119. 共用 Redis の冗長化 — Sentinel 設計

日本語

> 🕰️ **2026-12-13 週次点検**: 下の「コード · マニフェストなし」は設計当時 — 1 段階のコード(`common` `RedisEndpoints` · `RedisSentinelWatchdog` · ガード B-123 `RedisEndpointGuardTest`)は同じ日に入り、本番版 `a3a3133de1c7`(2026-12-12 ~23:03 UTC)にある(Sentinel 設定なし — 単一のまま)。マニフェスト(`k8s-overlays/redis-sentinel` · `ops/75`)はまだない — §10。
>
> 2026-12-13 · 状態 📝 設計(コード · マニフェストなし)。決定は docs/93 §0-4(2026-12-12 — Cluster ではなく Sentinel、対象は `redis` 一つ)、背景は [docs/89 §2-2](89-scale-out-migration-plan.md) · [docs/91 §7](91-slo-and-capacity.md) ④(月 0.999 の条件)。

## 0. 一行で

共用 Redis は Ampere のポッド一つ · PVC 一つ。そのポッドが止まるとログイン · カート · チャットのファンアウトが一緒に止まる。**主一つ + レプリカ一つ + Sentinel 三つ**に変え、主が落ちても数十秒でレプリカが主になり、アプリがそちらへ追従するようにする。容量の問題ではないのでシャーディング(Cluster)はしない。

## 1. 今

| 項目 | 値 |
|---|---|
| マニフェスト | `k8s/90-dev-infra.yaml` の `redis` ブロック(ラベル `ecommerce.io/infra=redis`)— Deployment `replicas: 1` · `Recreate` · PVC `redis-data` 2Gi(RWO) |
| イメージ | `mirror.gcr.io/redis:7-alpine`(版が浮いている) |
| 設定 | `--requirepass` · `--appendonly yes` · `--maxmemory 256mb` · `volatile-lru`(limits 384Mi の ~2/3 — ガード `RedisMemoryLimitTest`) |
| ノード | Ampere(ノード指定なし — データノード · DB ノードはテイントで塞がれている) |
| アプリの接続 | ConfigMap `SPRING_DATA_REDIS_HOST=redis.redis.svc.cluster.local` · `_PORT=6379`、Secret `SPRING_DATA_REDIS_PASSWORD`、TLS なし |
| ネットワークポリシー | k8s/95 `redis` 名前空間の受信 = 自名前空間 + `ecommerce`(ポート制限なし)、k8s/97 送信 = インフラ名前空間一覧に `redis`(ポート制限なし) |
| バックアップ | なし — `ops/72`(デプロイ前バックアップ)は PostgreSQL のみ、AOF は PVC にだけある |
| 観測 | なし — Redis の指標収集がない(アプリ側の Lettuce 指標 · エラーログだけ) |

同じ名前空間の `ratelimit-redis`(永続化なし · なければ通過)· 別名前空間の `autocomplete-redis`(辞書を詰め直す)は**今回の対象ではない**(docs/93 §0-4)。

### 1-1. 何に使うか — 失うと何が起きるか

| サービス | 用途 | 複数キー Lua | pub/sub | 主が替わる瞬間に失うと |
|---|---|---|---|---|
| user | ログイン失敗ロック · リスク判定(`LoginAttemptService` · `LoginRiskGuard`)· リフレッシュトークン(`RefreshTokenRepository`)· 現在のパスワード確認 · 2FA 待ち(`PendingTwoFactor`)· TOTP 再利用防止(`TotpReplayGuard`) | 6 ファイル | セッション失効(`SessionRevocation`)· 通知 | 失敗回数を数秒分数え損ねる(セキュリティ — 短く)· その数秒に発行したリフレッシュトークンが消えその客は再ログイン · 同じ TOTP コードをもう一度通せる窓 |
| cart | カートのキャッシュ | — | — | 詰め直る(真実は DB) |
| catalog | 検索 · フィルタメニューのキャッシュ · 取り込み · 再索引ロック(`ImportLock` · `ReindexLock`)· メニュー再計算の引き受け(`FacetRefreshClaim`) | 3 ファイル | — | キャッシュは詰め直る · ロックが外れると同じ作業が二度走りうる(冪等で結果は同じ — 負荷だけ) |
| order | キャッシュ | — | — | 詰め直る |
| chat | ファンアウト(`chat:stomp-fanout` — B-107)· 相談返信の通知(`SupportReplyNotifier`) | 1 ファイル | ファンアウト · セッション失効 | 切り替え数秒のチャットメッセージが他ポッドの購読者に届かない(pub/sub は元々保存しない) |
| notification | 携帯の認証番号(`PhoneVerification`) | — | — | その数秒に送った認証番号が消え再要求 |
| gateway | (流入制限は `ratelimit-redis` — `GATEWAY_RATE_LIMITER_REDIS_HOST` が空なら共用) | 流入制限スクリプト(`{id}` ハッシュタグ) | — | 通過(fail-open) |

**結論**: 失ってはならないものはない — どれも詰め直るか · 再要求か · 数秒分のセキュリティ計数。だから**非同期レプリケーション**(Redis の既定)で足り、書き込みごとにレプリカを待つ `WAIT` は入れない。

## 2. なぜ Sentinel か(Cluster でない理由)

- 問題は**一台が落ちると止まる**(可用性)で容量ではない — メモリ上限 256MB に達したのは実習の検索キャッシュ暴走(2026-12-02)だけで、それは上限 · LRU で防いだ。
- Cluster は主三つ + レプリカ三つを互いに別の信頼できるノードに広げる必要がある — 信頼できるノードは Ampere · 同じ VCN のデータノードの二つだけ(自宅ノードは WAN · 落ちうる)。
- Cluster では複数キー Lua(上表の 10 ファイル)のキーが同じスロットでなければならず、`@CacheEvict(allEntries)` の `SCAN`(B-122)は主ノードごとに回す必要がある — すべての箇所を見直すことになる。Sentinel は**アプリ側が単一 Redis と同じ**(Lua · SCAN · pub/sub そのまま)。

## 3. 目標の形

```
                Sentinel ×3 (クォーラム 2)
   ┌─────────────────────────┬───────────────────┐
   │ Ampere                  │ 状態ノード          │
   │ sentinel-a-0 · a-1      │ sentinel-s-0      │
   │ redis-ha-0 ◀────────────┼── redis-ha-1      │
   │  (最初の主)               │  (最初のレプリカ)     │
   └─────────────────────────┴───────────────────┘
   アプリ → sentinel 三つに「ecommerce の主は?」→ その主へ接続
   (自宅ノードには何も置かない — §3-1)
```

> **2026-12-13 決定 5 — レプリカ · Sentinel 一つはデータノードではなく状態ノード(`infra-node`、docs/121 §6 ②)。** データノードは ES の分として残す。下の §3-1 · §3-3 の「データノード」はその位置(Ampere 外の同じ VCN の OCI ノード一つ)と読む — ケースごとの判断 · 分断への備えは同じ(状態ノードもトンネルアドレスが私設で、自宅ノードとは絡まない)。

| 項目 | 決め | 理由 |
|---|---|---|
| Redis | StatefulSet `redis-ha` 2 個(ポッドごとに PVC)— 0 は Ampere、1 は状態ノード(`ecommerce.io/state` 許容 + `nodeSelector: ecommerce.io/state=true`) | 主 · レプリカが同じノードだとノード障害で一緒に落ちる |
| Sentinel | 3 個 — **Ampere 二つ**(StatefulSet `redis-sentinel-a`、ノード指定)+ **状態ノード一つ**(`redis-sentinel-s`、`ecommerce.io/state` 許容 + ノード指定)。データディレクトリは `emptyDir`(メモリ) | クォーラム 2 · 選出の過半 2 — 場合ごとの表は §3-1。自宅ノードは使わない: よく止まり(そのとき Ampere の主ポッドが落ちると票が一つだけ → 切り替え不可)、WAN で `down-after` を測ると揺れだけで誤った「主が落ちた」判定が出る(2026-12-13 レビュー)。ディスクの外に置く理由: 11-30 のように Ampere のディスクが止まると、ディスクに設定を書き直す Sentinel も一緒に止まる |
| マスター名 | `ecommerce` | アプリ `spring.data.redis.sentinel.master` |
| アドレス | ヘッドレス Service のポッド DNS(`redis-ha-0.redis-ha.redis.svc.cluster.local`)+ `sentinel resolve-hostnames yes` · `announce-hostnames yes` | ポッド IP は再起動ごとに変わる — Sentinel が IP を覚えると古い IP を主として知らせる |
| 検知 · 切り替え | `down-after-milliseconds 5000` · `failover-timeout 60000` · `parallel-syncs 1` | 検知 5 秒 + 投票 · 昇格数秒 — 目標 30 秒以内 |
| 永続化 | 両 Redis とも AOF(今と同じ) | どちらが起き直してもデータがある |
| メモリ | 両 Redis 同じ `maxmemory 256mb` · `volatile-lru` · limits 384Mi | レプリカが主より小さいと昇格直後に追い出す |
| パスワード | `requirepass` = `masterauth` = 今の `redis-auth` · Sentinel も同じパスワード(`requirepass` · `sentinel auth-pass`) | アプリは `spring.data.redis.password` · `spring.data.redis.sentinel.password` の両方に同じ Secret |
| イメージ | 正確な版 + ダイジェスト(例: `redis:7.4.x-alpine@sha256:…`)— Redis · Sentinel 同じイメージ | 主 · レプリカ · Sentinel の版がずれないように(B-98 と同じ理由) |
| 優先度 | 両 Redis `replica-priority 100` | レプリカが一つなので選ぶものがない |
| Sentinel の再起動 | initContainer が生きている Sentinel に `SENTINEL get-master-addr-by-name ecommerce` を聞き、**今の主**で設定を書く — 誰も答えないときだけ `redis-ha-0` | メモリのディレクトリなので再起動すると書き直した設定が消える — 最初の設定(主 = `redis-ha-0`)で起きると切り替え後の古い主を監視する |
| 戻し(failback) | **自動ではしない** — データノードが主のままでよい(同じ VCN、遅延 1ms 未満)· §3-3 | Ampere に戻したければ静かな時間に `SENTINEL FAILOVER ecommerce`(ops/75 `failback`) |

### 3-1. 場合ごとの表 · 分断(split brain)

Sentinel が Ampere 二つ + データノード一つなので、**過半(2)は常に Ampere 側**にある。

| 場合 | 残る票 | 結果 |
|---|---|---|
| Ampere の主ポッドの障害(クラッシュ · OOM · 追い出し · PVC · `DEBUG SLEEP`) | 3 | データノードのレプリカを昇格 ✓ |
| データノード停止(主は Ampere) | 2(Ampere) | 切り替えなし — 主がそのまま働く · `RedisReplicaDown` |
| データノード停止(先の切り替えで主がデータノード) | 2(Ampere) | Ampere の `redis-ha-0` を昇格 ✓ — 手で戻さなくてもデータノードが止まれば自ずと戻る |
| Ampere ↔ データノードの切断 | Ampere 2 · データ 1 | データノード側は過半がなく**昇格できない** → 分断なし。主がデータノードにあれば Ampere 側が `redis-ha-0` を昇格 — アプリ(すべて Ampere)はデータノードに届かないので、そちらに書かれたものはない。実測(§7-1 S1): 昇格なし · 失った書き込み 0 · つないだ後約 2 秒でレプリカのリンク up |
| Ampere ノードごと喪失 | 1 | 切り替えなし — このときはトンネル · アプリも一緒に落ちてサイトは既に止まる(docs/89 段階 1 · 2 の前は受けるアプリがない) |
| Ampere のディスク停止(11-30 の形 — アプリは生きている) | 3(Sentinel はメモリのディレクトリ) | 主が Ampere ならレプリカを昇格 ✓ · 主が既にデータノードなら影響なし |

最初の設計(Ampere · データノード · 自宅ノードに一つずつ)では、Ampere が他の二ノードと切れるとデータノード · 自宅ノードの二つがレプリカを昇格し、客のリクエストは相変わらず Ampere に来て**アプリが古い主に書き続ける**分断が起きた(つながるとその書き込みを捨てる)。今の配置では上の表のとおりその経路がない。~~残る分断は、Ampere の Sentinel ポッド二つが一緒に落ちたまま切断が重なる場合だけ。~~ — 誤り(2026-12-16 訂正): そのときは Sentinel が一つしか残らず過半(2)がないので誰も昇格しない。ノード単位で切れる限り分断はない。**書き込みを失う経路は二つ** — ① 主が Sentinel · レプリカとだけ切れ、アプリとは届く非対称な分断(ネットワークポリシーの誤り · 主ポッドのネットワーク異常) ② 主が数秒止まって目覚める(CPU 飢餓 · ディスク停止 · `DEBUG SLEEP`) — どちらも実測は §7-1。

| 選択 | 効果 | 代価 |
|---|---|---|
| A. そのまま(提案) | 切れている間 Ampere 側は動き続ける · つながるときその間の書き込みを失う | その間にログインした客は再ログイン |
| B. `min-replicas-to-write 1` · `min-replicas-max-lag 10` | 古い主が 10 秒後に書き込みを拒否 — 失う書き込みが 10 秒分に減る | **レプリカが落ちるかデータノードが止まるだけで**主が書き込みを拒否 = ログイン停止。データノード一台に Redis の可用性が縛られる(2026-11-30 データノード 14 時間停止があった) |

データノードが止まることは VCN が分断されることよりずっと多かったので **A** — 2026-12-13 利用者の決定(§9 ①)。Sentinel を Ampere 側の過半に置いたことで、B が防ごうとした分断そのものがまれになった。

### 3-2. レプリカを別ノードに置く値打ち(+448Mi)

レビュー(2026-12-13):「Ampere が落ちればトンネル · アプリも落ちるので、ノード分散は docs/89 段階 1 · 2 の後でないと値打ちがない — 今防げるポッド障害は同じノードのレプリカでも防げる。」ノード**ごと**の喪失はそのとおり(上の表)。しかし**アプリは生きていて Ampere のディスクだけが問題**の障害がある — 2026-11-30 共用 Redis の AOF がディスクで止まりゲートウェイも一緒に止まった。本番ディスクは今も 69%(デプロイ前バックアップがディスク圧迫の線に掛かったことがある、12-11)。同じノードのレプリカは同じディスクを使うのでこれを防げない。だからデータノードのレプリカを既定にする。

代案: ES をすることになりデータノードのメモリが足りなければレプリカを Ampere へ(別 PVC · 同じディスク — ポッド障害だけ防ぐ)。決定は ES の判断と一緒に(§9 ③)。

### 3-3. 手で戻す — 気をつけること

- 主がどこにあるか常に見える: 警報 `RedisMasterChanged`(情報)· `ops/75 status` の最初の行。
- **データノードの保守(OCI の再起動など)の前**に主がデータノードなら `ops/75 failback` で先に Ampere へ — しなくても Ampere の Sentinel 二つが移すが(§3-1)、そうすると計画した保守が計画外の数秒の書き込みエラーになる。保守手順(docs/114 · ops/45 のノード作業)にこの一行を入れる。
- 自動の戻しを置かない理由: 戻しも切り替えなので数秒の書き込みエラー · 非同期数秒分の損失がある(自動なら客のいる時間に)、障害の原因(OOM · ディスク)が残るノードに主を戻して障害を繰り返しうる。データノードが主である代価はコマンドごとに VCN 一ホップ(1ms 未満)だけ。

### 3-4. 2 段階の実装で変わったこと(2026-12-16 — 実習で見つけたことを含む)

| 項目 | 設計(上) | 実装 | 理由 |
|---|---|---|---|
| StatefulSet | `redis-ha` 一つに 2 個 | `redis-ha-a`(Ampere) · `redis-ha-s`(状態ノード)の二つ、Pod `redis-ha-a-0` · `redis-ha-s-0` | StatefulSet 一つでは順番ごとにノードを変えられない — Sentinel も `-a`(2) · `-s`(1) |
| イメージ | `redis:7.4.x-alpine@sha256` | `redis:7.4.12-alpine@sha256:7f7d…` · `redis_exporter:v1.100.0@sha256:726d…`(どちらも arm64 あり) | 7.4.13 以上はミラーにない(2026-12-16 確認) |
| 切り替え印 | なし | キー `redis-ha:cutover`(値 = 切り替え時刻)— `ops/75 cutover` が新しい主に書き、複製で広がる | 切り替え前は二つの Redis が空の主で立っている — Sentinel がそれを「主」として監視すると旧 redis を追う鎖を乱す。印のある主だけを受ける |
| Sentinel 再起動 | 誰も答えなければ `redis-ha-0` | 他の Sentinel → 印のある主 → 見つかるまで 5 秒ごと(Init に留まる)。印のある主が二つなら待つ(人が決める) | 推測で最初の主を書くと切り替え後に旧主を監視する |
| Redis の起動 | 引数だけ(`replicaof` なし) | 起動スクリプト `redis-start.sh` — Sentinel が知る主が自分でなければ最初から `--replicaof <主>` | 🐛 実習: 再起動した旧主が AOF を持って単独の主として立ち、Sentinel が下げるまで(~10 秒)に受けた書き込みを失った(INCR 90 回 → 89)— 直した後は 0(一度は READONLY として表に出た) |
| 切り替え ④ の ①②(§6) | 新しい主を昇格 → 旧を複製に | **旧 redis の書き込み停止(`CLIENT PAUSE … WRITE`)** → 新しい主が同じオフセットまで → 昇格 · 印 → 旧を `replica-priority 0` · 複製に → 解除 | 昇格と降格の間に旧が受けた書き込みが新しい主にない隙間をなくす — 止めた書き込みは解除後 READONLY として表に出る。追いつかなければ(10 秒)解除して何も変えない |
| 旧 redis の昇格候補 | — | `replica-priority 0`(rollback で 100 に) | 🐛 実習: Sentinel が旧 redis も新しい主の複製として数え(「複製 2」)、新しい主が死ぬと旧を上げうる |
| 指標ポート(§5) | (ア) · (イ)を 2 段階で | **(イ)** — exporter のポート名 `metrics`(9121)、エージェントのジョブ `redis-ha` · `redis-sentinel`、外向きポリシー `egress-metrics-agent` に redis 名前空間のその Pod · 9121 を一行、読み取り権限(Role)は重ねがけ側 | B-119(9180 = Java の管理ポート)を広げない · external の重ねがけは名前空間を ecommerce に上書きするので redis の Role を置けない |
| 警報の等級 | `RedisMasterChanged` は情報 | warning(Discord) | Alertmanager の経路は warning · critical の二つだけ |
| `ops/75` の待ち | — | 変更系のコマンドは一時的な「印のある主が二つ」を `SETTLE`(20 秒)まで待つ · failback は旧主が複製(リンク up)になるまで | 🐛 実習: failback 直後の数秒(目覚めた旧主を Sentinel が下げる前)を rollback が分断と見て止まり、旧 redis が複製のまま実習アプリが約 2 分 READONLY |

## 4. アプリ側

Spring Boot は `spring.data.redis.sentinel.master` · `.nodes` · `.password` があれば Sentinel 接続を作る — **Boot 自動構成を使うサービスは設定だけで済む**。接続ファクトリを手で作った箇所はその設定を無視するので直す必要がある。

| サービス | 接続ファクトリ | やること |
|---|---|---|
| user | `RedisSslConfig` — `RedisStandaloneConfiguration` を直接 | 直す |
| catalog | `RedisCacheConfig` — 直接 | 直す |
| order | `RedisCacheConfig` — 直接 | 直す |
| cart · chat | `RedisSslConfig` がコメントアウト — Boot 自動構成 | 設定だけ |
| notification · gateway(共用) | Boot 自動構成 | 設定だけ |
| gateway の流入制限 · autocomplete | 専用 Redis(対象外) | そのまま |

- **共通ヘルパー一つ**: `common` の `RedisEndpoints.from(environment)`(2026-12-13 実装)— `spring.data.redis.sentinel.master` があれば `RedisSentinelConfiguration`(ノード · パスワード · Sentinel パスワード)、なければ今の `RedisStandaloneConfiguration`。マスター名があるのにノードがないかポートがなければ起動を止める(黙って単一に落ちないように)。三サービスはこれだけを呼ぶ(TLS · RESP3 のクライアントオプションはそのまま)。開発 PC · 実習は設定がないので今と同じ。
- **ガード B-123**(`RedisEndpointGuardTest`): 共用 Redis を使うモジュールの `src/main` に `new RedisStandaloneConfiguration` · `new RedisSentinelConfiguration` がない(ヘルパー外)· 三サービスは `RedisEndpoints.from(environment)` · マニフェストに空の `SPRING_DATA_REDIS_SENTINEL_*` がない— 手作りのファクトリがまたできると Sentinel を黙って無視する。流入制限 · autocomplete の専用ファクトリは許可リスト。
- 🐛 **止まった主にアプリが張り付く → 監視(`RedisSentinelWatchdog`)**(2026-12-13 コンテナ試験 `RedisSentinelFailoverTest`): 主を止めると(プロセス · TCP は生きたまま — `DEBUG SLEEP` · 応答しないノード)Sentinel は数秒でレプリカを昇格したのに、**アプリは 90 秒ずっと古い主でタイムアウトし続けた**(75 回失敗)。Lettuce は接続が切れたときだけ Sentinel に主を問い直す — 止まった主は接続を切らず、pub/sub の接続はコマンドもないのでタイムアウトすらない。修正: Sentinel 設定があれば自動構成(`RedisSentinelWatchdogAutoConfiguration`)が監視を置く — 1 秒(`ecommerce.redis.sentinel.watch-interval`)ごとに Sentinel に主を聞き、替われば Sentinel を知るすべての接続ファクトリの接続を捨て(`resetConnection` — 次のコマンドが問い直す)購読コンテナを再起動する。結果: **停止 → 最初の書き込み 4.2 秒(失敗 4 回)**· 複数キー Lua が新しい主で · pub/sub はすぐ受け直す。コマンドごとに PING する `validateConnection` は往復が二つになり pub/sub を直せないので捨てた。
- **pub/sub**: 監視が購読コンテナを再起動し新しい主で購読し直す(上)。切り替え数秒のメッセージは失う(pub/sub は元々そう — チャット履歴は Mongo にあり、画面は取り直すときに埋まる)。
- **コマンドの時間上限**: 今の値のまま。切り替え中(~10 秒)のコマンドは時間切れ → 各サービスの Redis 障害時の動作(流入制限は通過 · キャッシュは飛ばす · ログインはエラー)がその数秒出る — game-day `redis-pause` で既に見た動作。
- ConfigMap: `SPRING_DATA_REDIS_SENTINEL_MASTER=ecommerce` · `SPRING_DATA_REDIS_SENTINEL_NODES=redis-sentinel-0.redis-sentinel.redis.svc.cluster.local:26379,…-1…,…-2…` — **有効にする窓(§6 段階 4)で値と一緒に入れる · 空の値で先に置かない**: Boot 自動構成(cart · chat · notification · gateway)は空のマスター名で起動が壊れる(`RedisEndpointsTest` で確認 — 単一に退かない、ガード B-123)。`SPRING_DATA_REDIS_HOST` は残す(戻し用 · `ops/35` の事前点検が読む — その点検に Sentinel のアドレスも入れる)。

## 5. マニフェスト · ネットワーク · 観測

- **マニフェスト**: `k8s/90-dev-infra.yaml` の古いブロックは新クラスタ(ops/13)用に残し、本番はオーバーレイ `k8s-overlays/redis-sentinel/`(postgres-db-node と同じ形 — `ops/75 diff` · `apply-manifest` でのみ)。設定ファイルは ConfigMap から initContainer が `/data` にコピー(Sentinel は自分の設定ファイルを書き換える — 読み取り専用マウントだと起動失敗)。
- **ネットワークポリシー**: 今のポリシーはポートを区別しないので 26379 も開いている — そのまま。Sentinel はすべて `redis` 名前空間なので自名前空間の許可で互いに届く。ガード `EgressPolicyGuardTest` は変わらない。
- **観測**: Sentinel が主を替えたら Discord で知る必要がある。各 Redis · Sentinel ポッドに `redis_exporter` サイドカー → 警報三つ: `RedisMasterChanged`(主の役のポッドが替わった — 情報)· `RedisReplicaDown`(接続レプリカ 0 が 5 分 — 一台で動いている)· `RedisSentinelQuorumLost`(見える Sentinel < 2)。promtool 試験も一緒に(SloRulesPromtoolTest と同じ方式)。**ポートはマニフェストを書く前にガードから見る**: 指標エージェントはポート名 `management` だけを集め、B-119(`ManagementPortGuardTest`)は 9180 を指標エージェント専用 · k8s/95 の同じ名前空間の許可をアプリのポート一覧(= containerPort)に縛る — Java の Deployment を前提にした規則なので、(ア)サイドカーを `management` と名付けガードが `redis` 名前空間の StatefulSet を受けるよう広げるか、(イ)既定ポート 9121 を使いエージェントの規則に `redis` 名前空間を一行足す。段階 2 の最初のコミットでガード側を先に決める。
- **バックアップ**: この機会に `ops/72` に Redis は入れない(失ってよいデータ — §1-1)。代わりにレプリカがそのまま写しになる。

## 6. 切り替えの順序

無停止は目標ではない — **数分間 Redis の書き込みがエラーになること**を受け入れ、代わりに黙ってデータが分かれることは防ぐ。

| 段階 | 作業 | 客への影響 | 戻し |
|---|---|---|---|
| 1 | コード(共通ヘルパー · 三サービス · ガード · コンテナ試験)をデプロイ — Sentinel 設定が空なので動作はそのまま | なし | 次のデプロイ |
| 2 | `ops/75 apply-manifest` — `redis-ha-0`(Ampere)· `redis-ha-1`(データノード)· Sentinel 三つを古い `redis` の横に立てる。`redis-ha-0` は**古い `redis` のレプリカ**として始める(`REPLICAOF redis.redis.svc 6379` — `masterauth` が古い `requirepass` と同じ `redis-auth` なのでつながる)· `redis-ha-1` は `redis-ha-0` のレプリカ。Sentinel はまだ監視しない | なし(古い `redis` が主のまま) | 新しい StatefulSet を消す |
| 3 | `ops/75 status` — キー数 · `master_repl_offset` が古いものと揃うまで | なし | — |
| 4 | **窓(静かな時間 · 計測 · DB 作業がないとき)**: ① `redis-ha-0` を `REPLICAOF NO ONE`(主へ)② 古い `redis` に `CONFIG SET masterauth <同じパスワード>` → `REPLICAOF redis-ha-0` — 古いアドレスで書くアプリは **`READONLY` エラー**を受ける(黙って分かれない)。古いポッドは引数に `masterauth` がなく、`CONFIG SET` がないと同期は失敗するが `READONLY` はそれでも出る — 目的は同期ではなく書き込みを止めること③ Sentinel に `SENTINEL MONITOR ecommerce redis-ha-0… 6379 2` ④ `ops/28 local --config-only --restart <user · cart · catalog · order · chat · notification · gateway>` — chat は全ポッドを一度に(ファンアウトのチャネルが分かれないように — docs/89 §2-2 ③) | ④ のローリング再起動の数分、まだ古いアドレスのポッドの書き込みがエラー(ログイン · カート追加の一部失敗) | ConfigMap を戻して同じ再起動 · 古い `redis` を `REPLICAOF NO ONE` |
| 5 | 確認 — `ops/75 status`(アプリの接続がすべて新しい主 · 古い `redis` の接続 0 — **古い方のレプリケーション同期は判定に使わない**: `masterauth` を忘れても 4 の目的は果たせる)· `ops/28` スモーク · ログイン · チャット二窓 | — | 4 と同じ |
| 6 | game-day 試験(§7)— 主を実際に落とす | 試験中の数十秒 | — |
| 7 | 1 週間後に古い `redis` Deployment を 0 に · 2 週間後に削除(PVC `redis-data` はもう一か月残す) | なし | 1 に戻す |

- 4 の ② が要 — ローリング再起動の間に古いアドレスへ行くポッドが古い Redis に書くと、その書き込みは新しい主にない。古い方をレプリカに降ろせばその書き込みがエラーになって表に出る。
- ops/28 のデプロイロック(`deploy-running.sh`)をそのまま使う — 他のデプロイと重ならない。

## 7. 試験 · game-day

**単体 · コンテナ(`@Tag("containers")`)**
- 共通ヘルパー: `sentinel.master` があれば Sentinel 設定 · なければ単一 · パスワード二つ。
- ガード: 共用 Redis モジュールに手作りの単一ファクトリなし · マニフェスト(Sentinel 二つは Ampere · 一つはデータノード · 自宅ノードにはなし · クォーラム 2 · Sentinel のデータは emptyDir · `announce-hostnames` · 両 Redis の `maxmemory` が同じ · `masterauth` あり · イメージのダイジェストが同じ)。
- **実際の切り替え**(Testcontainers — 主 · レプリカ · Sentinel 三つ): 主を止める → ① Lettuce が新しい主につなぎ直す時間 ② 複数キー Lua(ログイン失敗スクリプト一つ)が新しい主で動く ③ `RedisMessageListenerContainer` が購読し直し、切り替え後の発行を受け取る。

**game-day**(`ops/43` — ゲームデイのブランチ)
- 新しい場面 `redis-failover`: 主ポッドに `DEBUG SLEEP 60`(Redis 7 は `enable-debug-command local` が必要 — ポッド内の `kubectl exec` だけ許可)— ポッドが生きているので StatefulSet が立て直さず、Sentinel の判定を本当に試せる。二つ目の場面は主ポッドの削除。
- 測るもの: 主が替わるまでの時間(Sentinel ログ `+switch-master`)· ログイン · カート · チャット(二窓)が戻るまで · その間の 5xx 数。
- **完了条件**(docs/93 §0-4): 主を落としてもログイン · カート · チャットが **30 秒以内に**戻る。
- 古い場面 `redis-pause`(Deployment 0)は Sentinel 後に意味が変わる — StatefulSet を 0 にすると両方落ちる。`redis-all-down` に名前を変え「すべて失ったときの動作」として残す。

### 7-1. 分断 · 停止の実測(2026-12-16、実習クラスタ)

dkv(キーバリューストア設計の学習リポジトリ)の分断シナリオを私たちの構成に合わせて移した。切り替え済みの実習(主 `redis-ha-a-0` · レプリカ `redis-ha-s-0` · Sentinel 三つ)に書き手を二つ付け(毎秒約 17 · 16 回の `SET`、キーごとに番号)、シナリオの後で **OK を受けたのに今の主にないキー = 失った書き込み** を数えた。
- `stuck` — 古い主に付いたままのアプリ(最悪側、Sentinel を知らないクライアント)
- `follow` — 書くたびに Sentinel に主を尋ねるアプリ(最良側)。実際のアプリ(Lettuce + 監視 `RedisSentinelWatchdog`)は `+switch-master` の約 4 秒後に新しい主へ移る(§4 `RedisSentinelFailoverTest`) — 両者の間

分断は NetworkPolicy の**外向き**で作る — ポリシーは許可を足すだけなので(本番 redis 名前空間の `allow-ecommerce-only` はすべてのポッドを選ぶ)、内向きの拒否一つでは切れない。切るポッドに `ipBlock 0.0.0.0/0 except <相手 IP>/32` を掛け、確立済みの接続はポリシーが切らないので `CLIENT KILL ADDR` で切った(k3s では kube-router がポリシーを執行する)。

| シナリオ | 作り方 | 結果 | 失った書き込み stuck / follow |
|---|---|---|---|
| S1 ノード分断(主は Ampere) | Ampere 三つ ↔ 状態ノード二つの外向き接続を 40 秒遮断 | 状態ノードの Sentinel は `+sdown` だけ — 過半がなく `odown` · 投票なし、**切り替えなし**。つないだ後約 2 秒でレプリカ up | **0 / 0** |
| S2 非対称な分断 | 主だけを Sentinel 三つ · レプリカと切る(アプリは届く)40 秒 | 約 6 秒で s-0 昇格。古い主はつないだ後も**約 10 秒**主のまま残り、その後レプリカに | **893(約 50 秒分) / 100(約 6 秒分)** |
| S3 主の停止 | 主に `DEBUG SLEEP 15` | 約 7 秒で s-0 昇格(`odown` 3/2)。目覚めた古い主が**約 10 秒**主のまま | **181(約 10 秒分) / 1**(止まる前に送り、目覚めたときに処理されたもの) |

読み方:
- 古い主がレプリカに下がるまでの**約 10 秒**は、Sentinel がダウンしたインスタンスに INFO を 10 秒ごとに送る周期 — その間、古い主に書くクライアントは黙って失う。だから **B-123(共用 Redis のアドレスは `RedisEndpoints` からだけ — 手で作った単一アドレス禁止)** が損失を「切り替えまでの数秒」に抑える仕掛けだ。Sentinel を知らず `redis-ha-a-0` を直接指すクライアントは S2 で分断中ずっと失う。
- Sentinel に従うアプリが失うのは、S2 では「分断 → 昇格」の約 6 秒(+ Lettuce が移る数秒)、S3 では止まる瞬間に送っていたものだけ。失うのは §1-1 のその数秒分(その間に発行 · 更新したリフレッシュトークン → 再ログイン、ログイン失敗のカウント、送った認証番号 → 再要求、他のポッドへ届かなかったチャットいくつか)。
- 選択 B(`min-replicas-to-write 1`)なら、S3 の古い主は目覚めたときレプリカが 0 なので書き込みをすぐ拒否して 181 → 0、S2 は `min-replicas-max-lag` 10 秒後から拒否する。代償は §3-1 のとおり(レプリカが死ぬだけで書き込み拒否) — 決定 A は変えない。この数値は決め直すときの根拠。

🐛 実験ツールで見つけた罠 — Redis コンテナに `kubectl exec` で孤児プロセスを作らない: 最初の書き手は busybox の `timeout 2 redis-cli` を Redis コンテナの中で回した。`timeout` の監視子プロセスが孤児になって PID 1 の `redis-server` に引き取られ、Redis は**子(AOF 書き直し · BGSAVE)が動いているときだけ `waitpid(-1)` を cron 一回(100ms)に一つずつ**刈り取る。ゾンビ 2,796 個がたまり、自分の AOF 子の終了に 126 秒気づかず、その間レプリカの全同期(ディスクレス BGSAVE)が先送りされて failback が `failover-timeout`(60 秒)まで延びた(ops/75 は 30 秒で諦めた)。ゾンビが抜けた後の failback は 18 秒。本番で起こりうる経路: 毎秒十回を超えて exec する診断ループ · `&` で起動したもの · busybox `timeout`。exec プローブ(`redis-cli ping | grep`)は sh が子を刈り取るので問題ない。`redis-start.sh` の `timeout 3` は `exec` 前の五回までなので残す。

実習に残したもの: どのポッドも選ばないポリシー三つ(`ecommerce.io/experiment=redis-partition` — 消すもの) · 実験キー `pt:*`(2 時間で失効)。次: 同じシナリオを、アプリ(Lettuce)まで Sentinel に切り替えたリハーサルで再び — game-day のシナリオ `redis-partition` · `redis-stall` の候補。

## 8. 資源

| ノード | 足すもの | メモリ(limits) |
|---|---|---|
| Ampere | Sentinel 二つ(+ 今の Redis が `redis-ha-0` に替わる) | +128Mi |
| 状態ノード(12GB — 2026-12-13 参加、まだ空 · 後で `cache-redis-1` · Kafka ブローカー一つ、docs/121 §3) | Redis レプリカ + Sentinel | +384Mi +64Mi |
| データノード | なし(ES の分として残す) | — |
| 自宅ノード | なし | — |

ディスク: PVC 2Gi をもう一つ(状態ノード — ブロックボリューム 50GB を `/var/lib/rancher/k3s/storage` に、docs/107 §3-3)。

## 9. 利用者の決定(2026-12-13 決定)

1. 分断への備え(§3-1)— ✅ **A そのまま**(`min-replicas-to-write` を置かない — データノードが止まっても Redis の書き込みは止まらない)。代価(切れている間の書き込みをつながるとき失う)は受け入れる。
2. 切り替え後に主を Ampere に戻すか — ✅ **手でのみ**(`ops/75 failback`、静かな時間)。データノードが主のままでよい · データノードの保守の前には先に戻す(§3-3)。
3. 順序 — ✅ **ES はするかどうかを文書で先に閉じ、実装は Sentinel を先に**(docs/93 §0-4 の順序を変えた)。二つはコードでは縛られないがデータノードのメモリで縛られる — ES をしなければレプリカはデータノード(§3-2)、するなら ES のヒープから Sentinel 分(+448Mi)を引くかレプリカを Ampere へ。
4. Sentinel の配置 — ✅ **Ampere 二つ + データノード一つ**(2026-12-13 レビューを反映 — 最初の設計の自宅ノード Sentinel を外した、§3 · §3-1)。
5. レプリカ · Sentinel 一つの位置 — ✅ **状態ノード**(2026-12-13 利用者 — docs/121 §6 の推奨どおり。4 の「データノード」を替える — 3 の ES メモリの縛りも解ける)。

## 10. 進捗

| 段階 | 状態 |
|---|---|
| 設計(この文書) | ✅ 2026-12-13 · 決定三つ同日 · レビュー反映(Sentinel 配置 · `masterauth` · 指標ポート · 戻し手順)同日 |
| 1 コード · ガード · コンテナ試験 | ✅ 2026-12-13 — `RedisEndpoints` · 監視 · B-123 · 切り替え試験(停止 → 書き込み 4.2 秒)、本番反映 2026-12-12 ~23:03 UTC `a3a3133de1c7`(Sentinel 設定なし — 単一のまま) |
| 2 〜 5 マニフェスト · ops/75 · 切り替え | 🟡 2026-12-16 — 重ねがけ `k8s-overlays/redis-sentinel` · `ops/75`(status · seed · cutover · rollback · failback · diff · apply-manifest)· 警報三つ · 指標ジョブ · ガード `RedisSentinelManifestTest` · 試験 `RedisSentinelScriptTest` · promtool。実習リハーサル(アプリは旧アドレスのまま — §10-1)。**本番: まだ何も上げていない** — 次: 実習でアプリまで Sentinel へ(ConfigMap · 再起動)→ 本番 apply-manifest · seed → 窓で cutover |
| 6 game-day | ⬜ |
| 7 古い Redis の整理 | ⬜ |

### 10-1. 実習リハーサル(2026-12-16、実習クラスタ)

ノード一つ(`agent1`)に `ecommerce.io/state=true` ラベルだけ(テイントなし)を付けて状態ノードとし、旧 `redis` · アプリはそのまま新しいオブジェクトだけを立てた。

| 試験 | 結果 |
|---|---|
| 配置 | `redis-ha-a-0` · Sentinel 二つ → サーバーノード、`redis-ha-s-0` · Sentinel 一つ → 状態ノード |
| 印の前 | Sentinel 三つとも Init で待つ(空の主二つを監視しない) |
| 主の停止(`DEBUG SLEEP 40`) | 切り替え **6.6 秒**(`+sdown` → `+odown` 3/2 → `+switch-master`)、目覚めた旧主は新しい主の複製に · 切り替え後に書いたキーも受けた |
| Sentinel 三つを同時に再起動 · 全部 0 → 戻す | すべて**今の主**(切り替え後の s-0)を見つけた — 他の Sentinel から · 誰もいないときは印で |
| 手での戻し(`SENTINEL FAILOVER`) | 昇格 0.8 秒、旧主が複製として付くまで数秒 |
| 主 Pod の再起動中に 1 秒ごとに INCR 90 回 | 直す前: エラー 0 · **失った書き込み 1**(再起動した旧主が単独の主)→ 起動スクリプト後: **失った書き込み 0** · READONLY 1 回(表に出た) |
| 指標 | エージェントの対象五つ(`redis-ha` 二つ · `redis-sentinel` 三つ)すべて up — `redis_sentinel_master_ok_sentinels` 3 · `ok_slaves` 1 · `ckquorum` OK |
| `ops/75` | fresh → seed(キー 1,087 · オフセット一致)→ cutover **3 秒** →(候補除外の確認 — 旧 redis `slave-priority 0`)→ 主の停止 → s-0 昇格 → failback → rollback → 旧 redis が主(書き込み OK · `replica-priority 100`) |

実習アプリは旧アドレスを使っているので、cutover 〜 rollback の間(二回合わせて約 4 分 — うち一回は上の 🐛 で約 2 分長引いた)は Redis の書き込みが READONLY だった。実習の新しいオブジェクト(StatefulSet 四つ · Service 二つ · ConfigMap · Role)と `agent1` のラベルは残した — 次のリハーサル(アプリまで Sentinel へ)に使う。最初の名前 `redis-sentinel-init` の ConfigMap も実習に残っている(消すもの)。
