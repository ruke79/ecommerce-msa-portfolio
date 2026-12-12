# 119. 共用 Redis の冗長化 — Sentinel 設計

日本語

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
   ┌───────────────┬───────────────┬──────────────────┐
   │ Ampere        │ データノード    │ 自宅ノード(投票のみ) │
   │ sentinel-0    │ sentinel-1    │ sentinel-2       │
   │ redis-ha-0 ◀──┼── redis-ha-1  │  (Redis なし)     │
   │  (最初の主)     │  (最初のレプリカ) │                  │
   └───────────────┴───────────────┴──────────────────┘
   アプリ → sentinel 三つに「ecommerce の主は?」→ その主へ接続
```

| 項目 | 決め | 理由 |
|---|---|---|
| Redis | StatefulSet `redis-ha` 2 個(ポッドごとに PVC)— 0 は Ampere、1 はデータノード(`ecommerce.io/data` 許容 + ノード指定) | 主 · レプリカが同じノードだとノード障害で一緒に落ちる |
| Sentinel | StatefulSet `redis-sentinel` 3 個 — Ampere · データノード · 自宅ノード(`ecommerce.io/remote` 許容)に一つずつ(ポッド反親和 + ノード指定) | クォーラム 2 — ノード一つを失っても投票できる。自宅ノードには Redis を置かず票だけ(WAN 遅延は投票に関係ない) |
| マスター名 | `ecommerce` | アプリ `spring.data.redis.sentinel.master` |
| アドレス | ヘッドレス Service のポッド DNS(`redis-ha-0.redis-ha.redis.svc.cluster.local`)+ `sentinel resolve-hostnames yes` · `announce-hostnames yes` | ポッド IP は再起動ごとに変わる — Sentinel が IP を覚えると古い IP を主として知らせる |
| 検知 · 切り替え | `down-after-milliseconds 5000` · `failover-timeout 60000` · `parallel-syncs 1` | 検知 5 秒 + 投票 · 昇格数秒 — 目標 30 秒以内 |
| 永続化 | 両 Redis とも AOF(今と同じ) | どちらが起き直してもデータがある |
| メモリ | 両 Redis 同じ `maxmemory 256mb` · `volatile-lru` · limits 384Mi | レプリカが主より小さいと昇格直後に追い出す |
| パスワード | `requirepass` = `masterauth` = 今の `redis-auth` · Sentinel も同じパスワード(`requirepass` · `sentinel auth-pass`) | アプリは `spring.data.redis.password` · `spring.data.redis.sentinel.password` の両方に同じ Secret |
| イメージ | 正確な版 + ダイジェスト(例: `redis:7.4.x-alpine@sha256:…`)— Redis · Sentinel 同じイメージ | 主 · レプリカ · Sentinel の版がずれないように(B-98 と同じ理由) |
| 優先度 | 両 Redis `replica-priority 100` | レプリカが一つなので選ぶものがない |
| 戻し(failback) | **自動ではしない** — データノードが主のままでよい(同じ VCN、遅延 1ms 未満) | Ampere に戻したければ静かな時間に `SENTINEL FAILOVER ecommerce`(ops/75 `failback`) |

### 3-1. 分断(split brain)— 判断が必要

Ampere が他の二ノードと切れ、インターネットとはつながっている場合: データノード · 自宅ノードの Sentinel 二つがデータノードのレプリカを昇格させる。ところが客のリクエストは相変わらず Ampere のトンネル → Ampere のアプリに来て、Ampere の Sentinel(少数)は古い主を知らせるので**アプリは古い主に書き続ける**。つながると古い主はレプリカに降り、その間の書き込みを捨てる(リフレッシュトークン · ログイン失敗の計数)。

| 選択 | 効果 | 代価 |
|---|---|---|
| A. そのまま(提案) | 切れている間 Ampere 側は動き続ける · つながるときその間の書き込みを失う | その間にログインした客は再ログイン |
| B. `min-replicas-to-write 1` · `min-replicas-max-lag 10` | 古い主が 10 秒後に書き込みを拒否 — 失う書き込みが 10 秒分に減る | **レプリカが落ちるかデータノードが止まるだけで**主が書き込みを拒否 = ログイン停止。データノード一台に Redis の可用性が縛られる(2026-11-30 データノード 14 時間停止があった) |

データノードが止まることは VCN が分断されることよりずっと多かったので **A** — 2026-12-13 利用者の決定(§9 ①)。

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

- **共通ヘルパー一つ**: `common` に `RedisConnectionConfigurations.from(RedisProperties)` — `sentinel.master` があれば `RedisSentinelConfiguration`(ノード · パスワード · Sentinel パスワード)、なければ今の `RedisStandaloneConfiguration`。三サービスはこれだけを呼ぶ(TLS · RESP3 のクライアントオプションはそのまま)。開発 PC · 実習は設定がないので今と同じ。
- **ガード(新しい B 番号)**: 共用 Redis を使うモジュールの `src/main` に `new RedisStandaloneConfiguration` がない(ヘルパー外)— 手作りのファクトリがまたできると Sentinel を黙って無視する。流入制限 · autocomplete の専用ファクトリは許可リスト。
- **pub/sub**: `RedisMessageListenerContainer` は接続が切れると購読し直す — Sentinel 接続なら問い直すとき新しい主へ行く。**コンテナ試験で確かめる**(§7)。切り替え数秒のメッセージは失う(pub/sub は元々そう — チャット履歴は Mongo にあり、画面は取り直すときに埋まる)。
- **コマンドの時間上限**: 今の値のまま。切り替え中(~10 秒)のコマンドは時間切れ → 各サービスの Redis 障害時の動作(流入制限は通過 · キャッシュは飛ばす · ログインはエラー)がその数秒出る — game-day `redis-pause` で既に見た動作。
- ConfigMap: `SPRING_DATA_REDIS_SENTINEL_MASTER=ecommerce` · `SPRING_DATA_REDIS_SENTINEL_NODES=redis-sentinel-0.redis-sentinel.redis.svc.cluster.local:26379,…-1…,…-2…` — 空なら単一(今)。`SPRING_DATA_REDIS_HOST` は残す(戻し用 · `ops/35` の事前点検が読む — その点検に Sentinel のアドレスも入れる)。

## 5. マニフェスト · ネットワーク · 観測

- **マニフェスト**: `k8s/90-dev-infra.yaml` の古いブロックは新クラスタ(ops/13)用に残し、本番はオーバーレイ `k8s-overlays/redis-sentinel/`(postgres-db-node と同じ形 — `ops/75 diff` · `apply-manifest` でのみ)。設定ファイルは ConfigMap から initContainer が `/data` にコピー(Sentinel は自分の設定ファイルを書き換える — 読み取り専用マウントだと起動失敗)。
- **ネットワークポリシー**: 今のポリシーはポートを区別しないので 26379 も開いている — そのまま。自宅ノードの Sentinel は `redis` 名前空間なので自名前空間の許可で届く。ガード `EgressPolicyGuardTest` は変わらない。
- **観測**: Sentinel が主を替えたら Discord で知る必要がある。各 Redis · Sentinel ポッドに `redis_exporter` サイドカー(ポート名 `management` — B-119 · 指標エージェントが集める規則そのまま)→ 警報三つ: `RedisMasterChanged`(主の役のポッドが替わった — 情報)· `RedisReplicaDown`(接続レプリカ 0 が 5 分 — 一台で動いている)· `RedisSentinelQuorumLost`(見える Sentinel < 2)。promtool 試験も一緒に(SloRulesPromtoolTest と同じ方式)。
- **バックアップ**: この機会に `ops/72` に Redis は入れない(失ってよいデータ — §1-1)。代わりにレプリカがそのまま写しになる。

## 6. 切り替えの順序

無停止は目標ではない — **数分間 Redis の書き込みがエラーになること**を受け入れ、代わりに黙ってデータが分かれることは防ぐ。

| 段階 | 作業 | 客への影響 | 戻し |
|---|---|---|---|
| 1 | コード(共通ヘルパー · 三サービス · ガード · コンテナ試験)をデプロイ — Sentinel 設定が空なので動作はそのまま | なし | 次のデプロイ |
| 2 | `ops/75 apply-manifest` — `redis-ha-0`(Ampere)· `redis-ha-1`(データノード)· Sentinel 三つを古い `redis` の横に立てる。`redis-ha-0` は**古い `redis` のレプリカ**として始める(`REPLICAOF redis.redis.svc 6379`)· `redis-ha-1` は `redis-ha-0` のレプリカ。Sentinel はまだ監視しない | なし(古い `redis` が主のまま) | 新しい StatefulSet を消す |
| 3 | `ops/75 status` — キー数 · `master_repl_offset` が古いものと揃うまで | なし | — |
| 4 | **窓(静かな時間 · 計測 · DB 作業がないとき)**: ① `redis-ha-0` を `REPLICAOF NO ONE`(主へ)② 古い `redis` を `REPLICAOF redis-ha-0` に — 古いアドレスで書くアプリは **`READONLY` エラー**を受ける(黙って分かれない)③ Sentinel に `SENTINEL MONITOR ecommerce redis-ha-0… 6379 2` ④ `ops/28 local --config-only --restart <user · cart · catalog · order · chat · notification · gateway>` — chat は全ポッドを一度に(ファンアウトのチャネルが分かれないように — docs/89 §2-2 ③) | ④ のローリング再起動の数分、まだ古いアドレスのポッドの書き込みがエラー(ログイン · カート追加の一部失敗) | ConfigMap を戻して同じ再起動 · 古い `redis` を `REPLICAOF NO ONE` |
| 5 | 確認 — `ops/75 status`(アプリの接続がすべて新しい主 · 古い `redis` の接続 0)· `ops/28` スモーク · ログイン · チャット二窓 | — | 4 と同じ |
| 6 | game-day 試験(§7)— 主を実際に落とす | 試験中の数十秒 | — |
| 7 | 1 週間後に古い `redis` Deployment を 0 に · 2 週間後に削除(PVC `redis-data` はもう一か月残す) | なし | 1 に戻す |

- 4 の ② が要 — ローリング再起動の間に古いアドレスへ行くポッドが古い Redis に書くと、その書き込みは新しい主にない。古い方をレプリカに降ろせばその書き込みがエラーになって表に出る。
- ops/28 のデプロイロック(`deploy-running.sh`)をそのまま使う — 他のデプロイと重ならない。

## 7. 試験 · game-day

**単体 · コンテナ(`@Tag("containers")`)**
- 共通ヘルパー: `sentinel.master` があれば Sentinel 設定 · なければ単一 · パスワード二つ。
- ガード: 共用 Redis モジュールに手作りの単一ファクトリなし · マニフェスト(Sentinel 三つが互いに別ノード · クォーラム 2 · `announce-hostnames` · 両 Redis の `maxmemory` が同じ · `masterauth` あり · イメージのダイジェストが同じ)。
- **実際の切り替え**(Testcontainers — 主 · レプリカ · Sentinel 三つ): 主を止める → ① Lettuce が新しい主につなぎ直す時間 ② 複数キー Lua(ログイン失敗スクリプト一つ)が新しい主で動く ③ `RedisMessageListenerContainer` が購読し直し、切り替え後の発行を受け取る。

**game-day**(`ops/43` — ゲームデイのブランチ)
- 新しい場面 `redis-failover`: 主ポッドに `DEBUG SLEEP 60`(Redis 7 は `enable-debug-command local` が必要 — ポッド内の `kubectl exec` だけ許可)— ポッドが生きているので StatefulSet が立て直さず、Sentinel の判定を本当に試せる。二つ目の場面は主ポッドの削除。
- 測るもの: 主が替わるまでの時間(Sentinel ログ `+switch-master`)· ログイン · カート · チャット(二窓)が戻るまで · その間の 5xx 数。
- **完了条件**(docs/93 §0-4): 主を落としてもログイン · カート · チャットが **30 秒以内に**戻る。
- 古い場面 `redis-pause`(Deployment 0)は Sentinel 後に意味が変わる — StatefulSet を 0 にすると両方落ちる。`redis-all-down` に名前を変え「すべて失ったときの動作」として残す。

## 8. 資源

| ノード | 足すもの | メモリ(limits) |
|---|---|---|
| Ampere | Sentinel 一つ(+ 今の Redis が `redis-ha-0` に替わる) | +64Mi |
| データノード(12GB — PG スタンバイ · 流入制限 · 自動補完 Redis、ES 予定) | Redis レプリカ + Sentinel | +384Mi +64Mi |
| 自宅ノード | Sentinel | +64Mi |

データノードに ES を載せるとき(docs/112 §8)この分を引いてヒープを決める。ディスク: PVC 2Gi をもう一つ(データノード)。

## 9. 利用者の決定(2026-12-13 決定)

1. 分断への備え(§3-1)— ✅ **A そのまま**(`min-replicas-to-write` を置かない — データノードが止まっても Redis の書き込みは止まらない)。代価(切れている間の書き込みをつながるとき失う)は受け入れる。
2. 切り替え後に主を Ampere に戻すか — ✅ **手でのみ**(`ops/75 failback`、静かな時間)。データノードが主のままでよい。
3. 順序 — ✅ **Sentinel を ES 切り替えより先に**(docs/93 §0-4 の順序を変えた)。ES はデータノードで Sentinel 分(+448Mi)を引いたメモリでヒープを決める。

## 10. 進捗

| 段階 | 状態 |
|---|---|
| 設計(この文書) | ✅ 2026-12-13 · 決定三つ同日 |
| 1 コード · ガード · コンテナ試験 | ⬜ |
| 2 〜 5 マニフェスト · ops/75 · 切り替え | ⬜ |
| 6 game-day | ⬜ |
| 7 古い Redis の整理 | ⬜ |
