# 120. コンシステントハッシュ — Redis キャッシュ層の水平拡張の実装計画

> 🌐 日本語

作成 2026-12-13 · 改訂 2026-12-13(ユーザー — キャッシュを複数ノードに分け、後で増やすことに備える) · 状態 📝 計画(コードなし)

## 0. 一行

Redis を **二つの層** に分ける。
- **状態層**: ロック · 複数キーの Lua · pub/sub · トークン · 認証番号 — 失ってはいけないもの、キー同士が絡むもの。Sentinel のプライマリ一つにそのまま置く(docs/119)。分けない。
- **キャッシュ層**: Spring Cache の値 · カートキャッシュ — 失っても DB から埋め直せて、一度にキー一つずつしか読み書きしないもの。独立した Redis N 台に **クライアント側のコンシステントハッシュ(ランデブーハッシュ)** で分ける。

シャードを N → N+1 に増やすと、キーの約 **1/(N+1)** だけ持ち主が変わる(`% N` なら約 N/(N+1))。その分だけ一度空になってまた埋まる。サイズを変える瞬間の **古い値** は「二つのリングの期間」(§4-4)で防ぐ。

### 0-1. いま「二つのノードに分かれている」こととの違い

いまの Redis は **役割ごとに** 三つある — 共用 `redis`(Ampere) · `ratelimit-redis`(データノード優先) · `autocomplete-redis`(データノード)。だから二つのノードにまたがっている。しかし **同じキャッシュのキー空間を分けたわけではない** — catalog · cart のキャッシュはすべて共用 `redis` 一つに、ロック · Lua · pub/sub と一緒に入っている。この文書は、そのキャッシュ部分を切り出して **キー単位で** 分ける計画である。

## 1. キャッシュ層に入るもの · 残るもの(全数)

| モジュール | 何 | アクセス | 層 |
|---|---|---|---|
| catalog | Spring Cache — `search_cache`(60 分) · `products`(30 分、ばらし付き) · フィルタメニュー四つ `brands/colors/sizes/details_cache`(48 時間) · ~~`product_cache` · `products_cache`(寿命なし)~~ — 使われておらず 2026-12-13 に削除(C0) · その他(`RedisCacheConfig`)— `@Cacheable` など 42 か所 · `allEntries = true` 13 か所 · `SingleFlightCache` で包む | キー一つの get/put/del · 名前全体の削除(`SCAN 500`、B-122) | **キャッシュ層** |
| cart | カートキャッシュ(`CartService` — `RedisTemplate` の get/set/delete) | キー一つ | **キャッシュ層** |
| order | `RedisCacheConfig` のキャッシュ四つ(`orderList` …)— `@Cacheable` 0 か所(2026-11-30 に取り除いた、docs/91 §4-1-1) | — | ✅ 2026-12-13 削除(C0 — `@EnableCaching` · `RedisCacheManager`、ガードは `OrderCacheClearScanTest`) |
| catalog | `ImportLock` · `ReindexLock` · `FacetRefreshClaim`(SET NX) · `SearchBulkhead` · `SearchLogIngest`(SET NX · 週ごとのソルト) · `SearchIndexQueue` の合図 · `SearchOriginHasher` | ロック · 複数キー | 状態層 |
| user · notification · chat · gateway | トークン · ロック · Lua 6 ファイル · 認証番号 · ファンアウトの pub/sub · セッション失効 · 流入制限(専用) | 複数キー · pub/sub | 状態層(流入制限は専用のまま) |

フィルタメニューは **値がキャッシュ層**、「誰が計算するか」(`FacetRefreshClaim`)は **状態層** — 二つはキーを共有しないので分かれてよい。

## 2. 方式の選択

| 方式 | 長所 | 短所 | 判定 |
|---|---|---|---|
| **クライアント側コンシステントハッシュ(共通ライブラリ)** | シャードは互いを知らない独立した Redis — 複製 · クラスタバスなし · ノード二つから · アプリの中で指標 · ブレーカー | すべての Pod が同じシャード一覧を見る必要がある(§4-4) · 増やすときその分は空にする(キャッシュなので構わない) | ✅ **採用** |
| Redis Cluster(スロット 16384) | 増やすときキーを移してくれる(値が生き残る) · 標準 | プライマリ最低三つ(レプリカ込みで六つ)— 信頼できるノードは二つ(docs/119 §2) · クラスタ対応クライアント · キャッシュには「移す」必要がない | ❌ いまではない — キャッシュ層がプライマリ三つを超えるほど大きくなったら見直す |
| プロキシ(Envoy redis proxy · twemproxy、ketama) | アプリはアドレス一つ | ホップが一つ · プロキシ自体の冗長化 · 運用部品が一つ増える | ❌ |
| 一台を大きくする(垂直) | いちばん簡単 | ノードのメモリが限界 · ノード一つがキャッシュ全体を持つ | いまの大きさならこれで足りるかもしれない — C0 の計測が決める |

**リングではなくランデブー(HRW)**: シャードが 2 〜 16 なら、キーごとに `max over shards of hash(shardId ‖ key)` の O(N) 計算はほとんどかからない。仮想ノードなしで均等で、重み(メモリが違うノード)は重み付き HRW(`-w / ln(h)`)で与える。リング(ketama、ノードあたり点 160)はシャードが数百になったら見直す — インターフェース(`ShardRing`)の裏に隠して差し替えられるようにする。

## 3. 目標の形

```
                       ┌─ 状態層: redis (Sentinel — プライマリ Ampere · レプリカ データノード、docs/119)
catalog · cart の Pod ─┤
   (ShardRing: HRW)    └─ キャッシュ層: cache-redis-0 (Ampere)
                                       cache-redis-1 (データノード)
                                       cache-redis-2 … (アプリノード · 次のノード — 増やすとき)
```

- キャッシュシャード: StatefulSet `cache-redis`(名前空間 `redis`)— Pod ごとに独立(複製なし) · 永続化オフ(`--save "" --appendonly no`) · `maxmemory-policy allkeys-lru`(キャッシュだけなので全キーが捨てる候補 — いまの共用の `volatile-lru` とは違う) · 同じ Secret のパスワード · ノードごとに一つ(`podAntiAffinity`) · ノード指定はオーバーレイで。
- **シャード id は名前**(`cache-redis-0` …)— IP ではない。Pod が立ち直っても同じ名前なら同じ取り分(空で起動するが持ち主は同じ)。
- アプリの設定: `CACHE_REDIS_SHARDS=cache-redis-0.cache-redis.redis.svc.cluster.local:6379,…`(順序は無関係 · 名前がそのまま id)、空なら **共用 Redis 一つ**(いまと同じ — スイッチ)。

## 4. アプリ側の設計

### 4-1. 共通(`common`)

- `CacheShardRing` — シャード一覧 → `ownerOf(byte[] key)`。ハッシュは murmur3_128 の先頭 64 ビット(Guava なしで自前 — Python のツールと同じ値になるように。`ops/76` が同じ計算をする)。
- `CacheShards` — シャードごとの `LettuceConnectionFactory`(コマンド 1 秒 · 接続 1 秒 — いまの catalog と同じ) · シャードごとの **ブレーカー**(連続 5 回タイムアウトで 30 秒オープン — オープン中そのシャードは即「なし」と答える。リクエストごとに 1 秒待つのを防ぐ)。
- 自動設定 `CacheShardsAutoConfiguration` — `CACHE_REDIS_SHARDS` があるときだけ。状態層の接続(`RedisEndpoints`)には触れない。

### 4-2. catalog — `ShardedRedisCacheWriter implements RedisCacheWriter`

| 操作 | 動作 |
|---|---|
| `get` · `put` · `putIfAbsent` · `remove` | **シリアライズしたキー全体のバイト**(キャッシュ名の接頭辞を含む)で持ち主のシャード一つへ — キャッシュ名単位では分けない(そうすると `search_cache` 一つが一つのシャードに集まる) |
| `clean(name, pattern)`(`allEntries = true`) | **すべてのシャード**(+ 二つのリングの期間なら前のシャード)で `SCAN 500` + 削除 — B-122 をシャードごとに |
| `retrieve`(非同期) | 同じ持ち主 |
| シャード障害 · ブレーカーオープン | get はなし(→ DB)、put · remove は捨てて数える — 既存の `CacheErrorHandler`(`RedisCacheResilienceTest`)と同じ約束 |

`SingleFlightCache` · 寿命のばらし(`jittered`)はその上でそのまま動く(ライターだけを替える)。

### 4-3. cart

`CartService` の `RedisTemplate` 三か所を `CartCacheStore`(get · set · delete)一つにまとめ、その中で `CacheShards.templateFor(key)`。カートは正が DB なので、シャードが空でも作り直す。

### 4-4. サイズを変える瞬間 — 二つのリングの期間

ローリングデプロイ中は、古い一覧の Pod と新しい一覧の Pod が混ざる。その間にこういうことが起きうる。
1. 新しい Pod がキー K を新しい持ち主 B に書く。
2. 古い Pod が商品を直し、K を **古い持ち主 A からだけ** 消す。
3. B の古い K が寿命(60 分 · 48 時間 · 寿命なし)まで残る。

| 仕掛け | 内容 |
|---|---|
| `CACHE_REDIS_SHARDS_PREVIOUS` | 変える直前の一覧。あれば **削除(`remove` · `clean`)は二つのリングの持ち主の両方に**、読み書きは新しいリングだけ |
| 順序 | ① 新しいシャードを立てる(アプリは知らない) ② ConfigMap に `PREVIOUS`=古い一覧 · `SHARDS`=新しい一覧 → `ops/28 --config-only --restart catalog-service cart-service` ③ ロールアウトが終わったら `ops/76 retire-previous` — 古いシャードを走査し **持ち主が変わったキーを消す**(古いコピーの片付け) ④ `PREVIOUS` を空にする |
| 戻す | 同じ順序を逆に(`PREVIOUS`=新しい一覧 · `SHARDS`=古い一覧) |
| 寿命のないキャッシュ | ✅ なし — `product_cache` · `products_cache` は使われていなかったので寿命を付けずに削除した(2026-12-13 C0、試験 `RedisCacheResilienceTest.noPermanentCaches`)。本番 Redis に残ったキーは `ops/76 inventory` で見て消す |

### 4-5. やらないこと

- **障害シャードの自動除外(auto-eject)** — 外れている間その取り分が別のシャードへ行き、戻ってくると古い値がまた見える。障害シャードはブレーカーで「なし」とだけ答える(その取り分 1/N は DB へ)。
- キャッシュ層での Lua · ロック · pub/sub — ガードで防ぐ(下の B-124)。
- シャードの複製 — キャッシュなので失ってよい。複製を付けるくらいなら Cluster を見直す。

## 5. ガード · 試験

- **ガード B-124**(`CacheTierGuardTest`): ① `RedisCacheManager` のライターとカートキャッシュは `CacheShards` 経由だけ ② `CacheShards` の接続で `execute(RedisScript…)` · `SET NX` のロック · `convertAndSend` · `subscribe` 禁止 ③ 寿命のない `RedisCacheConfiguration` 禁止 ④ マニフェストの `CACHE_REDIS_SHARDS` の値は名前の形(IP 禁止)。
- 単体: ① 分布 — キー 1 万 · シャード 3 → 各 33% ± 3 ② 移動 — 3 → 4 で持ち主が変わったキーが 20 〜 30%(**変異**: `% N` にすると約 75% → 失敗) ③ 重み 2:1 → 66 : 33 ± 3 ④ 二つのリングの期間の `remove` が両方の持ち主に(変異: 新しいリングだけ消す → 失敗) ⑤ `clean` がすべてのシャードに ⑥ ブレーカー — タイムアウト 5 回の後そのシャードは即なし · 30 秒後に再び ⑦ スイッチが空なら共用 Redis 一つ。
- コンテナ(`ShardedCacheRedisTest`): 本物の Redis 三つ — ① シャード二つで埋める → 三つに増やす → 古い Pod · 新しい Pod をまねたライター二つが混ざって削除 → **古い値を読むこと 0**(変異: `PREVIOUS` を無視 → 失敗) ② `retire-previous` の後、古いシャードに残る「持ち主でないキー」0 ③ シャード一つを止める → catalog 検索は 200(キャッシュなし) · リクエストごとに 1 秒ではなくブレーカーの後すぐ。
- `ops/76` の試験(`CacheShardsScriptTest`): Python 側の HRW が Java と同じ持ち主を出す(固定キー 100 個)。

## 6. 運用ツール · 観測

- `ops/76-cache-shards.sh`: `status`(シャードごとのキー数 · `used_memory` · `keyspace_hits/misses` · evicted) · `plan <新しい一覧>`(キーを標本で走査して移る取り分を見積もる) · `retire-previous` · `flush <キャッシュ名>`(全シャード)— 実習の外は `ALLOW_PROD=1`、パスワードは長さだけ。
- 指標: `cache_shard_requests_total{shard,op,result=hit|miss|error|open}` · `cache_shard_circuit_state{shard}` — 警報 `CacheShardDown`(ブレーカーオープン 5 分) · `CacheShardSkew`(一つのシャードの取り分 > 平均 × 1.5、1 時間)。
- Spring Cache の統計(`enableStatistics`)でキャッシュ名ごとのヒット率 — 増やす前後を比べる基準。

## 7. 段階

| 段階 | 何を | 終わりの基準 |
|---|---|---|
| **C0 棚卸し · 整理** — コード ✅ 2026-12-13(使われていない永久キャッシュ二つ · order のキャッシュマネージャー削除、`ops/76 inventory`) · 本番の棚卸し ⬜ | 共用 Redis のキャッシュの取り分を測る(`ops/76 inventory` — 名前の接頭辞ごとのキー数 · `MEMORY USAGE` の標本) · 寿命のない二つのキャッシュに寿命 · order のキャッシュ設定の残骸を削除 | キャッシュが共用メモリの何 % か · 名前ごとの大きさを §8 に。**キャッシュが共用の半分以上か、ノードメモリの上限に近づいたとき** C1 が急ぎになる |
| **C1 キャッシュ層を切り出す(N=1)** | `common` の `CacheShards` · `ShardedRedisCacheWriter` · `CartCacheStore` · ガード B-124 · 試験 · `cache-redis` のマニフェスト(シャード一つ、Ampere) · スイッチを空のままデプロイ → 値を入れて catalog · cart を再起動 | 状態層(Sentinel の対象)が軽くなる — **Sentinel 第 2 段階の前にやれば複製 · 切り替えが小さくなる** |
| **C2 N=2** | 状態ノードに `cache-redis-1`(2026-12-13 — docs/121 §3) · 二つのリングの期間の順序(§4-4) | キーの取り分 50 ± 5% · ヒット率が一日以内に以前の値 |
| C3 実習で増やす | 実習で負荷中に 2 → 3 → 2(`ops/53 ceiling browse`) | ヒット率の下落 ≈ 1/3 · 回復時間 · 古い値 0(`ops/76 retire-previous` の結果) · 5xx が増えない |
| C4 本番で増やす | 必要なとき(警報 `CacheShardSkew` · メモリ)アプリノードなどに三つ目 | C3 と同じ |

**順序(docs/93 §0-6 と)**: 計測の順序を濁さないように — C0 は読むだけなのでいつでも。C1 は Sentinel 第 2 段階の **すぐ前**(状態層を減らしてから複製を付ける)が合う。決めるのはユーザー(§9)。

## 8. 計測の記録

(C0 のあとに埋める)

## 9. ユーザーが決めること

1. ✅ C1 を Sentinel 第 2 段階の**前に**(2026-12-13 ユーザー — docs/121 §6 ⑥)。
2. キャッシュシャードのメモリ — シャードごとの `maxmemory`(提案: Ampere 256MB · 状態ノード 256MB、C0 の計測の後で調整)。
3. 三つ目のシャードの場所 — アプリノード(実験のときだけ点ける、docs/107)は常時ではないので合わない。常時のノードができたとき。

## 10. リクエストルーティングのコンシステントハッシュ(二番目の優先)

同じ HRW を **リクエストを送る側** にも使える — キャッシュ層とは独立なので別に決める。

- **ゲートウェイ → catalog 検索**: 同じ検索条件(並べ替えたクエリ · `page` · `probe` を除く)を同じ Pod に送り、Pod メモリキャッシュ(`SearchFilterFacets.local` 60 秒 · カテゴリ名 10 分)のヒットを上げる — `ReactorServiceInstanceLoadBalancer` を catalog だけに · 負荷上限(1 位が平均 × 1.25 を超えたら 2 位) · Retry(B-99)は 2 位へ · スイッチ `GATEWAY_CATALOG_HASH_ROUTING`。ただしメニュー計算はすでにクラスタで一つの Pod(`FacetRefreshClaim`)なので、減らせるのは Redis 往復だけ — **検索 p50 で Redis の分 ≥ 15% かつメニュー local miss ≥ 50% のときだけ** 作る(キャッシュ層を分けると Redis の分が減り、閾値はさらに遠くなる)。
- **chat SockJS 固定**: xhr フォールバックのパスの `{セッション}` 部分をキーに — chat を常時 2 以上にするときだけ(docs/21 §2-1)。

## 11. その他、入れないと決めたこと

| 場所 | 理由 |
|---|---|
| 状態層(Sentinel)を分ける | 複数キーの Lua(10 ファイル) · pub/sub · ロック — 問題は可用性で容量ではない(docs/119 §2) |
| PostgreSQL のシャーディング | 「一つのサービスの書き込みが DB 一台を超えたとき」(docs/09 §5.1)— やるときもリングではなくディレクトリ表 + Citus のハッシュ範囲(docs/09 §5.4 · 5.5)。データの移動は運用者が決めること |
| Kafka の独自パーティショナー | 既定の `murmur2 % パーティション数` はコンシステントではない — 増やすと大半の注文キーが別パーティションへ行き、順序が分かれうる。しかし独自パーティショナーは Kafka Streams の共同パーティショニング(saga-projection)とずれる。いまどおり `RAISE_PARTITIONS=1` · 客の少ない時間に(docs/108 §8-3-6)、**増やす前に生産を一度空ける(ドレイン)** という一行を `ops/02` の冒頭に足す |
| saga-projection のクエリ · オートコンプリート · 前段キャッシュ | キー → 場所をすでに Kafka Streams · Redis 一か所 · Cloudflare が決めている |
