# 136. 状態層の移行の仕上げランブック — ES 切り替え · キャッシュシャード · 旧 Redis の整理 · レビューのシード

> 🌐 日本語

作成 2026-12-23(ユーザー — 「文書を全部調べてランブックのないものを全部埋めて」) · 状態 📝 この文書は散らばった手順を一か所に集め、順序を決める · 新しい手順(§3 旧 Redis の整理)は ✅ 実習で検証 2026-12-24(§3-1 — 推定を一つ直した)
関連: ES — [docs/112](112-es-product-search-design.md) §13 · Sentinel — [docs/119](119-redis-sentinel-design.md) · キャッシュシャード — [docs/120](120-consistent-hashing-plan.md) · レビュー — [docs/122](122-review-seed-plan.md) · 秘密の交換 — [docs/134](134-secret-rotation-runbook.md) · 警報 — [docs/124](124-alert-runbook.md)

## 0. 今(2026-12-23)

| 何 | 本番 | 実習 |
|---|---|---|
| 商品検索エンジン | PostgreSQL(`SEARCH_ENGINE=postgres`、ES なし) — コードはいつでも切り替え可能(docs/112 §13) | `SEARCH_ENGINE=es` |
| 共用 Redis | **Sentinel へ切り替え済み**(2026-12-17 — 主 `redis-ha-a-0` · 複製 `redis-ha-s-0` · Sentinel 3)。旧 `redis` は **0 レプリカ**(2026-12-24 — §3 ①、見守り ② は 12-31 まで) | `ops/75 status` = **fresh**(切り替え前 — `redis-ha` の二つは空の主、Sentinel 0、アプリは旧 `redis` に 133 接続) |
| キャッシュシャード | **C1 有効**(2026-12-15 — シャード `cache-redis-0` 一つ、`k8s-overlays/local/cache-shards.yaml`) | 同じ |
| レビュー | シードしていない | 400 万 |

残りは四つ — この文書は**障害対応の試験ではなく移行を終える手順**(障害対応は docs/124 · game-day は docs/119 §7)。

## 1. 順序 — 互いに結びついているもの

1. **ES 切り替えの比較**(docs/93 §0-4)を先に — その後に**レビューのシード**。シード後の最初の評価の再調整(18:40 UTC)がデモ商品の評価をレビュー平均で上書きし、「評価 N 以上」 · 評価順の結果が基準線のときと変わる(docs/122 §7)。
2. **旧 Redis の整理 ①(0 に減らす)** を**本番の最初の Redis パスワード交換(`ops/36`)の前に** — §3 の ⚠️。
3. キャッシュシャードを増やすのはいつでも(ほかの三つと結びつかない)。

## 2. ES 切り替え — チェックリスト(手順は docs/112 §13-3)

| 段階 | コマンド | 次へ進む条件 | 止める条件 · 戻し |
|---|---|---|---|
| ① ES を置く | `ALLOW_PROD=1 ./ops/71-es-data-node.sh check` → `secret` → `apply`(バックアップ窓 03:00 ~ 05:00 UTC の外) → `SEARCH_ENGINE=es` + `ops/28 <環境> --config-only --restart catalog-service` | ES ポッド Ready · 応答ヘッダー `X-Search-Engine: postgres`(まだ比率 0) | ES が起動しなければ `SEARCH_ENGINE=postgres` に戻して同じ `ops/28` |
| ② 再索引 | `./ops/03-enable-es-search.sh` | 読み取りエイリアスが新しい世代 · 文書数 ≥ 元 × 0.99(ツールが確認) · 警報 `CatalogSearchIndexFailing` · `…Stalled` が静か | 失敗ならその世代を捨てる(ツールが) — お客様への影響なし |
| ③ 比率 10 | `k8s-overlays/local/feature-flags.yaml`(本番 — ベースの k8s/15 は 0% のまま) の `catalog.search-engine` → `ops/28 --config-only`(再起動なし · 1 分前後) | 一日: `CatalogSearchEsFallback` が静か · `catalog_search_es_seconds` p95 · 毎日のトラフィック試験(`ops/70`)に回帰なし | **比率 0**(最速) |
| ④ 50 → 100 | 同じコマンド | 同じ条件を一日ずつ | 比率 0 |
| ⑤ 比較の記録 | docs/93 §0-4 — その後レビューのシード(§4) | — | — |

- ES が丸ごと落ちてもサーキット(30 秒)がリクエストごとに待たせず PostgreSQL へフォールバックする — 比率を上げてもお客様に見える違いは**順序**(検索語があれば関連度)だけ(docs/112 §13-3)。
- しないこと: 再索引(②)の前に比率を上げる(全部フォールバック — 害はないが比較が無意味) · ES を状態ノード以外に置く(§8 A で決定)。

## 3. 旧 Redis の整理(Sentinel 第 7 段階 — docs/119 §10 ⬜) ⚠️ 新しい手順

**なぜ今問題か** — 本番の旧 `redis` は切り替えのとき `ops/75 cutover` が新しい主の複製にしておいた状態(昇格候補ではない `replica-priority 0`)。その設定は**ランタイムの値**だ — マニフェスト(k8s/90)は `masterauth` · `replicaof` なしで `--appendonly yes` で起動する。だからそのポッドが再起動すると(ノード整備 · `ops/36` のパスワード交換 — 今は `redis-auth` を読む Redis を**全部**再起動する) **マーカー(`redis-ha:cutover`)を持つ主がもう一つ**立つ(実習で確認 2026-12-24、§3-1)。アプリは Sentinel 経由でつながるのでお客様への影響はない。⚠️ ところが**誰も気づかない** — `ops/75 status` と Sentinel の主探しは `redis-ha-a-0` · `s-0` だけを見るので「切り替え済み」のままで、Sentinel は旧ポッドの古い IP を `sdown` にするだけで新しいポッドを知らず、`RedisReplicaDown` は正常な複製(s-0)があるので鳴らない。その主は再起動直前の AOF の古いデータを書き込み可能なまま持ち、旧アドレスで書くもの(③ のツール · k8s/10 の `SPRING_DATA_REDIS_HOST` の代替値)とその状態での `ops/75 rollback` が古いデータを使う — rollback は再起動後の書き込みを失う。

**戻しの窓を閉じる決定** — 旧 Redis をなくすと `ops/75 rollback`(旧いものを再び主に)がなくなる。切り替え(2026-12-17)後に `RedisMasterChanged` が人の操作以外で鳴っておらず、`ops/75 status` の「旧 redis のアプリ接続」が 0 なら、ユーザーが決める。

| 段階 | コマンド(本番ノード、ユーザー) | 確認 |
|---|---|---|
| ⓪ 前提 | `./ops/75-redis-sentinel.sh status` | 段階 **切り替え済み** · 旧 redis のアプリ接続 **0**(あればそのサービスのイメージが Redisson ヘルパー以前 — docs/119 §10 の 2 回目)。段階が **old-master** なら旧 redis が再起動して単独の主(§3-1) — 引退させるのでそのまま ① へ進んでよい(戻しの窓を残すなら先に `./ops/75-redis-sentinel.sh reattach-old`) |
| ① 0 に(戻せる) | `kubectl -n redis scale deploy/redis --replicas=0` | `ops/75 status` が同じ主 · 複製 1 · Sentinel 3 · 警報が静か。`ops/36` は 0 レプリカを飛ばすようになる(dry-run の対象一覧)。✅ **本番 2026-12-24** — status は切り替え済み · 「旧 redis: 届かない」 · s-0 のリンク up · Sentinel 3 つが同じ主、`ops/36 --dry-run` の ① · ④ から `deploy/redis` が外れた。Sentinel の「複製 2」は止まった旧 redis を覚えているだけ(害なし — `RedisReplicaDown` は正常な複製の数を見る) — ④ の後に `SENTINEL RESET ecommerce` で消す。0 にする前の段階(old-master だったか)は見ていない |
| ② 一週間見守る(本番 〜2026-12-31) | — | アプリログの `redis.redis.svc` 接続エラー 0(`kubectl -n ecommerce logs … \| grep -c 'redis.redis.svc'`) · 毎日のトラフィック試験に回帰なし |
| ③ ツールの既定値を変える(リポジトリにコミット) | 下の表 | ガード · テスト — ✅ 2026-12-24(ops/27 · 34 · 35 · 76、テスト `CacheInventoryScriptTest` +1 · 実習で Sentinel あり · なし) |
| ④ マニフェストから外す(リポジトリにコミット → ユーザーが適用) | k8s/90 の `redis` Deployment · Service · PVC `redis-data`(PVC は最後 — 消した後は戻すデータがない) | `ops/75` の `OLD` を使う動作(seed · rollback)が「なし」と知らせて止まるか |

③ で直すもの(2026-12-23 全数 — `grep -rn 'deploy/redis\|redis\.redis\.svc' ops k8s k8s-overlays`):

| どこ | 今 | 変えるもの |
|---|---|---|
| `ops/27-check-secret-drift.sh` | 既定 `REDIS_HOST=redis.redis.svc…` · 案内に `rollout restart deploy/redis` | 新しい主(Sentinel に聞くか `redis-ha-a-0.redis-ha…`) — それまでは `REDIS_HOST=` で上書き — ✅ 2026-12-24 — Sentinel 三つに今の主を聞き、なければ旧 redis(上書き変数はそのまま) |
| `ops/34-verify-leaked-passwords.sh` | `deploy/redis` 固定 | 新しい主のポッド — ✅ 2026-12-24 — Sentinel 三つに今の主を聞き、なければ旧 redis(上書き変数はそのまま) |
| `ops/35-network-policy.sh` | 許可 · 遮断の確認一覧に `redis.redis.svc…:6379` | 新しい主 · 複製 · Sentinel(26379) — ✅ 2026-12-24 — Sentinel 三つに今の主を聞き、なければ旧 redis(上書き変数はそのまま) |
| `ops/76-cache-shards.sh` | `REDIS_TARGET=deploy/redis`(共用 Redis の在庫 · `flush` の無効時の経路) | 新しい主 — それまでは `REDIS_TARGET=pod/redis-ha-a-0` — ✅ 2026-12-24 — Sentinel 三つに今の主を聞き、なければ旧 redis(上書き変数はそのまま) |
| `k8s/10-configmap.yaml` | `SPRING_DATA_REDIS_HOST: redis.redis.svc…` | そのまま — Sentinel の値があればアプリはこの値を使わない(`RedisEndpoints` · `RedissonEndpoints`、ガード B-123)。消すと Sentinel の値が抜けた日に `localhost` へ行く。④ の後はこの値の指す先がないというコメントだけ |
| `ops/36-rotate-redis-password.sh` | — | 直すものなし(`redis-auth` を読むものを探す) |

### 3-1. 実習での検証(2026-12-24)

実習を本番と同じに(`ops/75 seed` → `cutover` → ConfigMap の値三つ → 七つ再起動 202 秒 — 旧 redis のアプリ接続 0)してから:

| 試験 | 結果 |
|---|---|
| 旧 redis の再起動(`rollout restart deploy/redis`、1 レプリカのまま) | 単独の**主** · マーカーあり · キー 4,210(再起動直前の写し) · `replica-priority 100`(候補外しが解ける)。2 分間 `ops/75 status` = **切り替え済み**(分岐ではない)、Sentinel のログは旧 IP の `+sdown slave` 一つだけ — **静かな二つ目の主** |
| ① 0 に | `ops/75 status` は同じ主 · 複製 1 · Sentinel 三つ、`ops/36 --dry-run` の ① パスワード対象 · ④ 再起動対象から `deploy/redis` が外れる(1 のときは両方にある) |
| アプリ | 七つのサービスの 15 分のログに `redis.redis.svc` · `READONLY` · 接続失敗 0、ゲートウェイ経由のカテゴリ取得 20 回すべて 200 |
| 戻し | §6 の順序に一段抜けていた — `scale --replicas=1` で立った旧 redis は上のとおり古い主なので、そのまま `ops/75 rollback` するとその間の書き込みを失う。先に新しい主の複製につないだ(§6) → リンク 6 秒 → rollback → ConfigMap を戻して再起動 → seeded → 二つの Redis を `REPLICAOF NO ONE` で fresh |

結論: ① は今やっても安全で、やる理由は推定より強い — 残しておくと再起動一回で何の警報もなく古い主ができる。

## 4. レビューのシード — 本番(docs/122 §7)

前提: §2 ⑤ が終わり · docs/122 §6 の R4 修正がデプロイ済み。

1. `./ops/72-predeploy-backup.sh` デプロイ前バックアップ(docs/85) — 戻しは `ops/77 purge`(シードが作ったものだけ)で、バックアップはそれすら失敗したとき。
2. `./ops/77-bulk-reviews.sh estimate` → `load`(40 万 — バッチ · 再生の遅れを監視、遅れが大きくなれば止めて待つ)。
3. 計測 — `ops/70 run` · はしご五つ(docs/122 §9 の表) · 次の 18:40 UTC の評価再調整の回の時間。
4. 残すか · `purge` するかは計測の後にユーザーが決める。

## 5. キャッシュシャード — 運用中にすること(docs/120)

| すること | コマンド | 知っておくこと |
|---|---|---|
| 状態 | `./ops/76-cache-shards.sh status` | シャードごとのキー数 · メモリ · ヒット率 · 追い出し |
| シャードが一つ落ちた | 何もしなくてよい — 遮断器(連続 5 回タイムアウト → 30 秒)がそのシャードを「なし」と答え、その分は DB へ | 落ちていた間の削除は捨てられる → 戻ったシャードに古い値が寿命まで(検索 60 分 · メニュー 48 時間)。警報 `CacheShardEvictFailures` が鳴っていたら `./ops/76-cache-shards.sh flush <そのキャッシュ>`(乾式 → `APPLY=1`) |
| シャードを増やす · 減らす | `./ops/76-cache-shards.sh plan '<新しい一覧>'` が三段階のコマンドを出す — ① `SHARDS`=旧 · `EVICT_ALSO`=新 ② `SHARDS`=新 · `EVICT_ALSO`=旧 → `retire-previous`(乾式 → `APPLY=1`) ③ `EVICT_ALSO` を空に | 一段階ごとにロールアウトが終わってから次へ(旧設定のポッドは旧リングしか知らないため — docs/120 §4-4) |
| 無効にする | `CACHE_REDIS_SHARDS` を空 → `ops/28 --config-only --restart <キャッシュを使うサービス>` | キャッシュは共用 Redis に戻る(冷たい起動) |

## 6. 実習の状態 · 戻し

- 実習の Sentinel は **fresh** のままにしておく — 本番と同じにするなら `ops/75 seed` → `cutover` → ConfigMap の値三つ + `ops/28 demo --config-only --restart <七つ>`(docs/119 §10 の 2 回目の順序)。戻しは `ops/75 rollback` + ConfigMap を戻して再起動。
- 実習で §3 を先に試すとき: 上の切り替え → §3 ① → `ops/75 status` · アプリのプローブ → `ops/36` の dry-run で旧 `redis` が外れるか → 戻しは `scale --replicas=1` → ⚠️ **旧 redis を新しい主の複製につなぎ直す** `./ops/75-redis-sentinel.sh reattach-old`(masterauth · 候補外し · 今の主へ `REPLICAOF` → リンク up まで — この状態なら status は **old-master**、rollback は拒む) → `ops/75 rollback` → ConfigMap を戻して再起動。つながないと再起動した旧 redis の古いデータに戻る(§3-1)。

## 7. 残り

- ~~`ops/75` が旧 redis も見る~~ ✅ 2026-12-24 — 段階 **old-master**(切り替え後に旧 redis が単独の主): status が知らせ `rollback` は拒み、`reattach-old` が今の主の複製につなぎ直す。試験 `RedisSentinelScriptTest`(三つ追加) · 実習(再起動 → old-master → rollback 拒否 → reattach-old → cutover → rollback、実習アプリの READONLY 窓 24 秒)。
- ✅ `ops/36` が Sentinel 運用で主を二回替える問題(docs/134 §3-2) — 修正(2026-12-25): 複製を先に · `SENTINEL FAILOVER` · 旧主の順、Sentinel にも新しい値、旧 `redis` は再起動しない。実習で主の切り替え一回 · アプリのエラー 0。
