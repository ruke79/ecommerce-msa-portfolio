# 139. 検索エンジン比較ランブック — PostgreSQL 検索と ES 検索を同じデータ · 同じクエリで測る

> 🌐 日本語

作成 2026-12-26(ユーザー — 「直接比較したい … 後で実行できるようランブックも作って」) · 状態 ✅ 実習(商品 1,000 万 · Boot 4)で最初から最後まで実行したコマンド · §7 にその結果
関連: PostgreSQL 検索の最終測定 — [docs/111](111-search-measurement-queries.md) · ES 切り替えの設計と成功基準 — [docs/112 §11](112-es-product-search-design.md) · ゴールデンセット — [docs/103](103-ai-search-plan.md) · Boot 4 — [docs/104](104-spring-boot-4-upgrade-plan.md)

## 0. いつこの文書を開くか

| 状況 | すること |
|---|---|
| ES 切り替え(フラグ `catalog.search-engine` を上げる)を決める前 | §1 ~ §6 すべて |
| ES サーバーの版 · インデックスのマッピング · 検索クエリのコードを変えた後 | §2 · §4 · §5 (PostgreSQL 側は前回の結果を使う — 一覧 · データが同じ場合のみ) |
| 商品数が大きく増えた(いま本番 200 万) | §1 ~ §6 — PostgreSQL 側がどこで限界に届くかが変わる |

**比較が公平であるために — 今回 3 回ずれた(§8)**

1. PostgreSQL 検索のスイッチ 3 つ(`CATALOG_SEARCH_NAME_NGRAMS` · `FILTER_KEYS` · `PRICE_RANGE`)が**本番と同じく有効で**、その列が**すべて · 正しく**埋まっている。
2. DB Pod のメモリが本番の主 DB と同じ(上限 12Gi · `shared_buffers=4GB` · `effective_cache_size=10GB` — `k8s/92`)。
3. 限界一覧は**列を埋め終えてから**作る(正解件数を `filter_keys` から数える)。
4. 二つのエンジンを**同じページサイズ**で測る。

能動的な測定は実習クラスタだけで行う。本番で測るときは docs/111 の手順(客の少ない時間 · バックアップ時間帯の外)に従う。

## 1. 準備 — 実習 DB を本番と同じ条件に

```bash
kubectl config use-context "$LAB_CONTEXT"      # 実習クラスタのコンテキスト名 — 本番でないことを kubectl config current-context で見る
export PG_DEPLOY=postgres-standby            # 実習のアプリ DB(昇格済み) — 既定値 postgres は 0/0 でスクリプトが止まる
K="kubectl -n postgres exec deploy/$PG_DEPLOY -c postgres -- psql -U postgres -d productdb -At"

# ① ディスク · WAL — 埋める作業は表を 3 回書き直す(1,000 万で空き 44G → 34G、表 16G → 25G)
kubectl -n postgres exec deploy/$PG_DEPLOY -c postgres -- df -h /var/lib/postgresql/data
$K -c "select name, setting from pg_settings where name in ('archive_mode','archive_command','max_wal_size')" \
   -c "select count(*) from pg_replication_slots"
#   archive_command が /bin/true でスロットが 0 なら WAL は溜まらない。本当に保管中なら本番のように WAL 数十 GB を見込む(docs/111 §1-5)。

# ② メモリ — 上限 · shared_buffers が本番の値か
kubectl -n postgres get deploy $PG_DEPLOY -o jsonpath='{.spec.template.spec.containers[0].resources}{"\n"}'
$K -c "show shared_buffers"
```

② が 512Mi · 128MB なら(待機サーバー用マニフェストのまま)合わせる — DB が一度再起動する(Recreate):

```bash
kubectl -n postgres get deploy $PG_DEPLOY -o yaml > ~/.ecommerce-msa/postgres-standby.before.yaml      # 戻すときに見る
kubectl -n postgres patch deploy $PG_DEPLOY --type=json -p '[
{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"-c"},
{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"shared_buffers=4GB"},
{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"-c"},
{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"effective_cache_size=10GB"},
{"op":"replace","path":"/spec/template/spec/containers/0/resources","value":{"limits":{"memory":"12Gi"},"requests":{"cpu":"100m","memory":"6Gi"}}},
{"op":"add","path":"/spec/template/spec/volumes/-","value":{"name":"dshm","emptyDir":{"medium":"Memory","sizeLimit":"1Gi"}}},
{"op":"add","path":"/spec/template/spec/containers/0/volumeMounts/-","value":{"name":"dshm","mountPath":"/dev/shm"}}]' \
 && kubectl -n postgres rollout status deploy/$PG_DEPLOY --timeout=420s \
 && $K -c "show shared_buffers" -c "select pg_is_in_recovery()"      # 4GB · f
```

## 2. 列を埋める — フィルターキー → 価格範囲 → 2 文字断片

```bash
./ops/69-autocomplete-data.sh filterkeys-check     # 読むだけ — 通れば ③ まで飛ばす
./ops/69-autocomplete-data.sh filterkeys \
 && ./ops/69-autocomplete-data.sh pricerange && ./ops/69-autocomplete-data.sh pricerange-check \
 && ./ops/69-autocomplete-data.sh ngrams
```

- 10 万行の束ごとにディスクの空きを見て、6G か 15% を下回れば自分で止まる(再実行で続きから)。
- 実測(実習 1,000 万、6 コア · 32G ノード): フィルターキー 750 万行 3 時間 27 分 · 価格範囲 1,000 万行 約 6 時間 · 2 文字断片 1,000 万行 約 7 時間半(合わせてほぼ 1 日)。セッションが切れても動くよう `nohup` か `tmux` の中で。
- バックアップ時間帯(02:45 ~ 05:15 UTC)には開始を拒否する。

**`filterkeys` が「キー関数と違う N」で失敗したら** — 以前に埋めた行が古い(今回: id 350 万以下に詳細キー `d:material=…` が無かった。詳細を入れる前に埋めた値)。どの区間かを見てから古い行だけを空に戻し、もう一度実行する(`FILTERKEYS_ALL=1` は全部を書き直し、さらに数時間かかる):

```bash
# どの id 区間が違うか(100 万単位)
$K -c "with t as (select product_id, filter_keys fk, product.product_filter_keys(product_id) fn from product.product tablesample system (0.03) where status<>'DELETED')
       select width_bucket(product_id,0,11000000,11), count(*), count(*) filter (where fk is distinct from fn) from t group by 1 order by 1"
# その区間で違う行だけ NULL に — 50 万行ずつ · 束ごとに VACUUM(区間は上の結果に合わせる)
for lo in 0 500000 1000000 1500000 2000000 2500000 3000000; do hi=$((lo+500000))
  $K -v ON_ERROR_STOP=1 -c "UPDATE product.product SET filter_keys = NULL WHERE product_id > $lo AND product_id <= $hi AND status <> 'DELETED' AND filter_keys IS DISTINCT FROM product.product_filter_keys(product_id)" \
   && $K -c "VACUUM (PARALLEL 0) product.product" || break
done
./ops/69-autocomplete-data.sh filterkeys           # NULL だけ埋める → 検証まで
```

## 3. ES 側の準備 — 再インデックス

```bash
kubectl -n elasticsearch port-forward svc/elasticsearch 19200:9200 &      # 別の端末で
GATEWAY=https://shop.lab INSECURE=1 ./ops/03-enable-es-search.sh          # 管理者トークンが要る(実習: デモアカウントに ROLE_ADMIN — ops/30、PG_DEPLOY を渡したまま)
curl -s localhost:19200/_cat/aliases?v                                    # products-read · products-write → 新しい世代
```

実測: 1,000 万商品(nested を含む文書 4,011 万 · 12GB) 64 分 · 失敗 0。インデックスは 3 つの列(PostgreSQL 検索専用)を使わないので、埋めた後に再インデックスはしなかった。

## 4. 限界一覧 · 遅延 — 二つのエンジンを同じページサイズで

エンジンは実習 catalog の環境変数で選ぶ(実習のフラグ `catalog.search-engine` は 100%):

```bash
E="kubectl -n ecommerce"
PGON="SEARCH_ENGINE=postgres CATALOG_SEARCH_NAME_NGRAMS=true CATALOG_SEARCH_FILTER_KEYS=true CATALOG_SEARCH_PRICE_RANGE=true"
which() { curl -s --cacert ~/.ecommerce-msa/demo/certs/ca.crt -o /dev/null -D - "https://shop.lab/catalog-service/api/search?search=bag&probe=x" | grep -i x-search-engine; }

export CA=~/.ecommerce-msa/demo/certs/ca.crt SSL_CERT_FILE=~/.ecommerce-msa/demo/certs/ca.crt BASE=https://shop.lab
export D=~/loadtest/limit-set-lab SET=~/loadtest/limit-set-lab/limit-set.tsv PAGE_SIZE=24

# ① 一覧 — §2 が終わってから。読むだけ、商品表を 2 回全部(1,000 万で約 10 分)
OUT_DIR=$D python3 -I ops/tools/limit-set.py

# ② PostgreSQL — スイッチ 3 つ有効。一度温めてから(別のページサイズ)測る
$E set env deploy/catalog-service $PGON && $E rollout status deploy/catalog-service && which     # postgres
PAGE_SIZE=26 OUT=$D/run-pg-warmup.jsonl python3 -I ops/tools/limit-run.py run >/dev/null \
 && OUT=$D/run-pg.jsonl python3 -I ops/tools/limit-run.py run

# ③ ES — 上書きした SEARCH_ENGINE だけ外す(ConfigMap の es に)
$E set env deploy/catalog-service SEARCH_ENGINE- && $E rollout status deploy/catalog-service && which   # es
OUT=$D/run-es.jsonl python3 -I ops/tools/limit-run.py run

# ④ 比較 — フィルター行(same=yes)は最初のページの商品 id が順序まで同じか、名前の行は件数 · 重なりだけ
python3 -I ops/tools/limit-run.py compare $D/run-pg.jsonl $D/run-es.jsonl
```

- 検索結果キャッシュのキーにページサイズが入り、60 分生きる — 同じ日に測り直すなら `PAGE_SIZE` を変える(22 → 24 → 26)。**二つのエンジンは同じ値で。** 違うと `compare` がフィルター行を「違う」と出す。
- 測定ツールはバックアップ時間帯(02:45 ~ 05:15 UTC)に拒否する。実習にはその時間のバックアップが無い — 実習でだけ `UTC_HHMM=0600` で通す。**本番では使わない。**
- 「見つからず」= 5 秒の上限を超えた 200(`searchTimedOut`)。失敗として数える。

## 5. 品質 — ゴールデンセット 200 件

```bash
G=~/loadtest/search-eval
# PostgreSQL 経路のとき(§4 ②)                       ES 経路のとき(§4 ③)
OUT=$G/run-pg.jsonl python3 ops/tools/search-eval.py run      # …  OUT=$G/run-es.jsonl python3 ops/tools/search-eval.py run
python3 ops/tools/search-eval.py compare $G/run-pg.jsonl $G/run-es.jsonl
```

ページサイズが 50 に固定なので、**同じエンジンを 60 分以内に 2 回実行すると 2 回目はキャッシュが答える**(品質は同じで遅延だけ意味が無い — 遅延は §4 で見る)。

## 6. 判定

| 基準(docs/112 §11) | 見る場所 |
|---|---|
| 最初のリクエスト p95 ≤ 300ms · p99 ≤ 800ms(温まった後) | §4 の `db` 回 |
| 503 · 見つからず 0 | §4 のコード · 見つからずの列 |
| フィルター結果が PostgreSQL 経路と同じ | §4 ④ の「同じ N · 違う 0」 |
| 品質が悪くならない | §5 の nDCG@10 · 0 件率 · recall@50 · false_hit 0 |

限界一覧は**わざと選んだ最悪**(最後まで走査する組み合わせ)である。客の普通のリクエストがこれほど遅いという意味ではなく、そのエンジンが耐える端がどこかを見る。片方のエンジンが「見つからず」の行は結果を比べられない — 元の表で直接数える(§8 ① のクエリ)。

## 7. 結果 — 2026-12-26 実習(商品 1,000 万 · Boot 4.2.1 · ES 8.15.5 · PostgreSQL 16)

条件: DB Pod 12Gi · `shared_buffers` 4GB / ES Pod 6Gi · ヒープ 3g(ノード 1 つ) / catalog Pod 2 つ / スイッチ 3 つ有効 · 列の検証通過 / 限界一覧 52 行 · ページサイズ 24 · 一度に 1 件。

**遅延 — 最初のリクエスト(`db` 回)、種類ごとの中央値 / 最大(ms)**

| 種類(行数) | PostgreSQL | ES |
|---|---|---|
| K1 色 × サイズ(2) | 89 / 89 | 91 / 91 |
| D0 ブランド × 詳細 0 件(5) | 156 / 299 | 26 / 32 |
| D1 ブランド × 詳細(10) | 290 / 540 | 80 / 108 |
| P0 価格帯 0 件(6) | **5 行 見つからず** | 34 / 40 |
| P1 価格帯 1 ~ 5 件(10) | **10 行 見つからず** | 59 / 99 |
| NC 名前 1,001 件以上(5) | 868 / 1,154 | 122 / 138 |
| N0 よくある 2 語を逆順(5) | **5 行 見つからず** | 78 / 101 |
| NX よくある語 × 珍しいカテゴリ(3) | 856 / 1,279 | 64 / 70 |
| C 対照群(6) | 1,064 / 1,638 | 75 / 93 |
| **全 52 行** | p50 1,111 · p95 5,034 · **見つからず 20** | p50 71 · p95 122 · 最大 138 · **見つからず 0** |

- フィルター行の最初のページ: 両方のエンジンが答えた 24 行 **同じ 24 · 違う 0**。
- PostgreSQL の価格帯: 絞り込みの段だけを別に測ると(カテゴリ 3 · 130 万商品 · 該当 3)ディスクから初回 129 秒、温まった後 4.8 秒 — カテゴリを丸ごと走査する(`idx_product_category_live` の逆順 + フィルター · バッファ 107 万枚)。本番 200 万では同じ種類が 1 秒未満だった(docs/111) — **データが 5 倍になると上限を超えた。**
- メモリを合わせる前(512Mi · 128MB)の回も見つからず 19 行でほぼ同じだった — 遅いのはメモリではなく走査する量である。
- 補足: 埋める作業で表が膨らんでいた(ヒープ 7.5G → 13G · 死んだ行 0)。`VACUUM FULL` の後は PostgreSQL 側が少し良くなる可能性がある — 測っていない。

**品質 — ゴールデンセット 200 件(エラー 0 · false_hit 0、両方とも)**

| | PostgreSQL | ES |
|---|---|---|
| nDCG@10 | 0.37 | 0.49 |
| 0 件率 | 61% | 43% |
| recall@50 | 0.38 | 0.67 |
| 普通の検索語 nDCG | 0.98 | 0.99 |
| 同義語 | 0.48 | 0.56 |
| 言語混在 | 0.20 | 0.57 |
| 誤字 | 0.07 | 0.20 |
| 自然文の条件 | 0.00 | 0.18 |
| 意味 | 0.00 | 0.16 |

**読み方**

- 本番の規模(200 万)では PostgreSQL が基準内である(docs/111 — 82 行で最大 0.65 秒)。遅延だけでは今すぐ ES に行く理由が無いという当時の結論は、その規模ではいまも正しい。
- 1,000 万では PostgreSQL が価格帯 · 逆順の名前で 5 秒の上限を超え、ES は全行 140ms 未満である。**商品が増えれば ES が必要になる** — 余裕は 5 倍より小さい。
- 品質は普通の検索語で同じ、言語混在 · 同義語 · 誤字で ES が良い。誤字 · 自然文の条件 · 意味検索は ES に行っても低い(クエリ理解 — docs/103 の次の段階の役目)。
- フィルター結果は同じである — 切り替えの同等性の基準を満たす。

原文: `~/loadtest/limit-set-lab2/`(`limit-set.tsv` · `run-pg-4g.jsonl` · `run-es-4g.jsonl` · メモリを合わせる前の `run-pg.jsonl` · `run-es.jsonl`)、`~/loadtest/search-eval/run-pg-v2c-boot4-1000man.jsonl` · `run-es-boot4-1000man.jsonl`。

### 7-1. 負荷の下で — スループットはキャッシュが分ける(2026-12-26)

§7 の表は **1 回のリクエスト**にかかる時間で、ここは**同時にどれだけ受けられるか**。データ規模モード(`PRODUCTS=10000000 SPREAD=1` — 名前検索 20%)の browse の天井、段 50 · 100 · 150、回ごとに 10 分のウォームアップ、catalog 3 Pod(1 コア)、PostgreSQL 側のスイッチ 3 つは無効。

| 検索経路 | 通過した段 | 段 150 の p99 | 名前検索の p99(50 · 100 · 150) |
|---|---|---:|---|
| すべて PostgreSQL(結果キャッシュ 60 分) | 150(714 リクエスト/秒) | 48ms | 39 · 21 · 42ms(キャッシュヒット) |
| ES 100% + 条件のない一覧は PostgreSQL | 150(715 リクエスト/秒) | 76ms | 87 · 76 · 139ms(キャッシュなし) |
| ES 100% · 一覧まで ES | **最初の段 50 で崩れる** | (50 で 1,554ms · 5xx 1.7%) | 6,281ms |

- **ES 経路は結果をキャッシュしない**(docs/112 §5-4 — インデックスの変更がすぐ見えるように)。そのため最も多いリクエストである「条件のない一覧」まで ES へ送るとリクエストごとに ES を叩き、ES の Pod の CPU が先に埋まる。
- 直しはエンジンを**分けること** — 検索語もフィルターもない一覧はフラグに関係なく PostgreSQL(`SearchEngineSelector.isPlainListing`、スイッチ `catalog.search.es.plain-listing-to-postgres` 既定 true)。PostgreSQL はこの一覧を索引の先頭数行で答え、キャッシュが受ける。検索語 · フィルターが付いたリクエストだけ ES。
- 分けた後の ES の名前検索はキャッシュなしでも SLO の内側。PostgreSQL の数値はキャッシュヒットなので、2 つの列をエンジンの速さとして比べない(負荷の検索語の種類が限られる — エンジン同士は §7 の表)。
- 同じ組で catalog を Boot 3.5 に替えた回も段 150 を同じ値で通過した — フレームワークの版とは無関係(docs/104 §2-2)。
- ⚠️ このモードをウォームアップなしで高い段から始めるとどの経路でも崩れる(空のキャッシュ)。低い段から上げる。
- 本番は前段にエッジキャッシュ(30 秒)があるので、同じリクエストが ES まで届く数はさらに少ない — ここの値はそのキャッシュを通さない値。

## 8. 今回踏んだ落とし穴

| # | 起きたこと | 見分け方 · 避け方 |
|---|---|---|
| ① | 限界一覧の正解件数が間違っていた(期待 0 なのに ES 16 件) — `filter_keys` が 25% しか埋まっていないまま一覧を作った。ES が正しかった | 一覧は §2 の後に。疑わしければ元の表で数える: `select count(distinct p.product_id) from product.product p join product.product_sku s using (product_id) join product.product_color c on c.color_id=s.color_id join product.product_size z on z.skuproduct_id=s.skuproduct_id where p.category_id=… and lower(c.color)=… and lower(z.size)=… and p.status<>'DELETED'` |
| ② | スイッチを切った PostgreSQL と比べた(48 行中 30 行 見つからず) | catalog Pod で `env \| grep CATALOG_SEARCH` — 3 つとも `true` |
| ③ | DB Pod が 512Mi · 128MB だった | §1 ② |
| ④ | ページサイズの違う 2 回を `compare` — フィルター行が「違う」 | 二つのエンジンで同じ `PAGE_SIZE` |
| ⑤ | 以前に埋めたフィルターキーが古かった(詳細キー無し) | §2 の戻して埋め直す手順 |
| ⑥ | `ops/30` · `ops/69` が止まったように見えた | 実習は `PG_DEPLOY=postgres-standby` |
| ⑦ | 同じエンジンでゴールデンセットをもう一度実行すると p95 36ms | キャッシュが答えた — 遅延は §4 で |

## 9. 終わった後 — 実習をどう残すか

- いまの実習: ES サーバー 9.5.8(`CATALOG_SEARCH_ES_SERVER_MAJOR=9`、docs/104 §2-2) · catalog は ES 経路(条件のない一覧は PostgreSQL — §7-1) · スイッチ 3 つ有効(Deployment の env で上書き) · DB は 12Gi / 4GB · 列 3 つ埋め済み。
- PostgreSQL 経路にするなら `kubectl -n ecommerce set env deploy/catalog-service SEARCH_ENGINE=postgres`。上書きをすべて外すなら名前の後ろに `-`(`CATALOG_SEARCH_FILTER_KEYS-` …) — 列は埋まっているので有効のままでもよい。
- DB メモリを戻すなら、保管した `~/.ecommerce-msa/postgres-standby.before.yaml` の `args` · `resources` · `volumes` でもう一度 patch する(DB ノードは 32G なのでそのままでもよい)。
- 次に実習へデプロイするとcatalog の上書き env はマニフェストの値に戻ることがある — 比較をやり直すときは §4 の `which` · ② の確認から。
