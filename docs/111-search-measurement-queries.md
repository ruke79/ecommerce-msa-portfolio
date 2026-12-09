# 111. 検索の測定 · 本番確認クエリ集

> 状態: ✅ 2026-12-04 — 名前検索 · フィルター検索の遅さを本番で突き止め(docs/106 §9)、直したことを確かめるのに使ったクエリ · スクリプト。次回もそのまま使えるようにまとめた。

検索が遅い · 503 のとき、**どこが遅いか · 直したものが本番で効いたか**を測るクエリです。すべて**読むだけ**です(EXPLAIN ANALYZE も SELECT のみ)。結果の読み方は [docs/106 §9](106-daily-prod-traffic-test.md) に回ごとに書いた。

## 0. 使う前に

- **バックアップの窓(02:00 〜 06:00 UTC、日本 11 〜 15 時)は避けます。** 03:00 の PostgreSQL バックアップがディスクを取り合い値が揺れます。
- 本番のコマンドは本番ノードで人が実行します。貼り付けるときにプロンプト文字(`❯` · `$`)が混ざらないように(2026-12-04 `J=... command not found`)。
- **キャッシュ三つを区別します。**
  - 前段(Cloudflare): `probe=` クエリを付けると通り抜けます(no-store)。
  - **Redis の検索キャッシュ(60 分)**: `probe=` では通り抜けません — 同じ条件は 2 回目からキャッシュが答えます。**初回の値**だけを見るか、測り直すなら `./ops/44-bulk-catalog.sh flush-cache`(メニューは残す)の後で。
  - PostgreSQL のバッファ(`shared_buffers`): 再起動 · 大きな読み込みの後の初回はディスク読み(`read=`)が混ざります — EXPLAIN は**二回**実行して二回目を見ます。
- 失敗した要求はキャッシュに入りません — 「最初は 503、押し直すと速い」はその間に一度成功した結果がキャッシュに入ったのかもしれません。

共通の変数(本番ノード):

```bash
P="kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -U postgres -d productdb"
```

## 1. 本番デプロイ後の確認(2026-12-04 夜 — catalog · frontend · user-service)

### 1-1. マイグレーション · インデックス · スイッチ

```bash
$P -Atc "select version, success from product.flyway_schema_history where version in ('30','31','32') order by installed_rank"
$P -Atc "select i.relname, x.indisvalid from pg_index x join pg_class i on i.oid = x.indexrelid where i.relname in ('idx_product_brand_lower','idx_product_filter_keys')"
$P -Atc "select tgname from pg_trigger where tgname like 'trg_product_%filter_keys'"
$P -Atc "select product.product_filter_keys(product_id) from product.product_details where name = 'Gender' limit 1"   # d:gender=… が入る(V32)
kubectl -n ecommerce get cm ecommerce-config -o jsonpath='{.data.CATALOG_SEARCH_FILTER_KEYS}{"\n"}'   # 채우기 전에는 false
```

期待: `30|t` · `31|t` · `32|t`、インデックス二つ `t`、トリガー三つ(`trg_product_sku_filter_keys` · `trg_product_size_filter_keys` · `trg_product_details_filter_keys`)、キー関数の結果に `d:gender=…`。

### 1-2. お客様と同じ要求 — 2026-12-04 の 503 の形五つ

画面と同じ形(`^値`、`|` で複数)で公開 API を呼びます。**初回の時間**が実際の値です(§0 Redis キャッシュ)。

```bash
C11='^#2e5a4e|^#39ff9c|^#4b8799|^#4d3722|^#58eb48|^#56a76b|^#6132b8|^#6838a0|^#75975e|^#799ba7|^#93de68'
s() { label=$1; shift; r=$(curl -s -o /dev/null -w "%{http_code} %{time_total}s" -G 'https://www.ysyproject.com/catalog-service/api/search' \
        --data-urlencode page=1 --data-urlencode pageSize=20 --data-urlencode "probe=m$RANDOM" "$@"); printf '%-24s %s\n' "$label" "$r"; }
s S1-색상11+브랜드        --data-urlencode "color=$C11" --data-urlencode 'brand=^Arbellu'
s S5-브랜드만             --data-urlencode 'brand=^Arbellu'
s S4-색상11+브랜드2+Men   --data-urlencode "color=$C11" --data-urlencode 'brand=^Arbellu|^Alvarez, Peterson and Hamilton' --data-urlencode 'gender=^Men'
s S4b-브랜드2+Men         --data-urlencode 'brand=^Arbellu|^Alvarez, Peterson and Hamilton' --data-urlencode 'gender=^Men'
s S2-색상11만             --data-urlencode "color=$C11"
# まれな重なり(実習でスイッチ無効 = 503) — カテゴリ id は本番の値で(例: 16 = 商品 5 万)
s S3-카테고리+사이즈+색상  --data-urlencode category=16 --data-urlencode 'size=^xs|^xxl' --data-urlencode 'color=^#2e5a4e|^#39ff9c|^#4b8799'
s S6-카테고리+Men         --data-urlencode category=16 --data-urlencode 'gender=^Men'
```

期待(修正後): S1 · S5 · S4 · S4b · S2 は 200 · 1 秒以内。S3 · S6 はスイッチ無効の間(埋め込み前)は遅いか 503 のことがある — 実習 1,000 万で 503、本番 200 万はその 1/5 なので、この値が埋め込み · 有効化を決める基準になる。503 なら §1-4 へ。

### 1-3. 性別フィルターが正確か(`Men` が `Women` に一致していたこと)

```bash
$P -c "select name, value, count(*) from product.product_details where value ilike '%men%' group by 1,2 order by 3 desc limit 10"
```

`Gender | Men` · `Gender | Women` の二つなら、以前の `ILIKE '%men%'` が両方に一致したという意味です。修正後の検索は `name = 'Gender' and lower(value) = 'men'` だけを見ます — 画面で性別 Men を選んだ結果に女性商品がないかを見ます。

### 1-4. 遅い検索 · 503 が残っているか

```bash
# catalog 의 검색 시간 초과(5초 상한) 수
kubectl -n ecommerce logs deploy/catalog-service --since=3h --tail=-1 | grep -c '검색 질의 시간 초과'
# 그 질의의 모양 — PostgreSQL 이 취소한 문장(값은 $n 자리표시, 어떤 필터가 몇 개인지가 보인다)
kubectl -n postgres logs deploy/postgres -c postgres --since=60m | grep -A1 -E 'canceling statement' | grep STATEMENT \
  | sed -E 's/^.*STATEMENT: +select (distinct )?p1_0.product_id.* from product.product p1_0/[\1]/; s/\$[0-9]+/?/g; s/ escape .!.//g' | sort | uniq -c | sort -rn
# 검색 격벽 거절(자리 없음 → 503) — Prometheus
curl -s --data-urlencode 'query=sum by (limit) (increase(catalog_search_bulkhead_rejected_total[1h]))' http://localhost:9090/api/v1/query | jq -r '.data.result[] | "\(.metric.limit) \(.value[1])"'
```

- Jaeger のトレースにはクエリ文字列がありません(`http.url` はパスだけ) — 条件は **PostgreSQL ログの取り消された文**で数えます。
- 画面側の重なった要求(メニューの連打)は、いま 250ms のまとめ送り · 前の要求の切断 · 503 の一回再送 · 直前の一覧の維持なので、拒否数は 0 近くのはずです。

### 1-5. フィルターキー(V31)の埋め込み — スイッチを有効にする前

```bash
$P -Atc "select count(*) filter (where filter_keys is null) as empty, count(*) from product.product where status <> 'DELETED'"
ALLOW_PROD=1 ./ops/69-autocomplete-data.sh filterkeys      # 백업 창 밖 · 묶음마다 디스크 점검 · VACUUM(다시 돌리면 이어서)
# 빈 칸 0 이면: ConfigMap CATALOG_SEARCH_FILTER_KEYS="true" → ./ops/28-deploy.sh local --config-only --restart catalog-service
```

埋め込みは商品行を一度ずつ書き直すので WAL と死んだ行が出ます(実習 1,000 万: 50 万行で約 4 分 — GIN インデックスの多い表なので重い)。本番 200 万はその 1/5。

- **WAL の量**: 商品 1 行に約 16KB(2026-12-04 実習 250 万行で約 40GB — PITR アーカイブが DB ノードのディスクを埋め PostgreSQL が追い出された)。本番 200 万なら**約 30GB**。本番はアーカイブが無効なので WAL はチェックポイントごとに再利用されるが、**スタンバイのスロット(`standby_oci2`、`max_slot_wal_keep_size` 10GB)**の遅れが 10GB を超えるとスロットが無効になりスタンバイを作り直すことになる。`ops/69` は束の前でスロットの遅れが 3GB(`NAMES_SLOT_LAG_GB`)を下回るまで待ち(600 秒)、それでも超えたら止まる(再実行で続きから)。
- 埋め込み中に別の画面で:

```bash
# スロットの遅れ · 状態(wal_status が lost ならスタンバイを作り直す — ops/65)
$P -c "select slot_name, active, wal_status, pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) as lag from pg_replication_slots"
# 埋め込みの前 · 後の WAL 位置 — 差がその作業の WAL 量
$P -Atc "select pg_current_wal_lsn()"                                  # 前: 値を控える
$P -Atc "select pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), '<前の値>'))"   # 後
```

- 有効にした後 §1-2 の S3 · S6 をもう一度 — 実習(250 万キー)で 0.07 秒 · 1.9 秒(冷え) / 0.48 秒(温まり)。戻すにはスイッチ false → `--config-only --restart catalog-service`(キー · トリガーは残っても無害)。

## 2. 再利用する測定クエリ

### 2-1. メモリー · バッファ — 検索がディスクを読んでいるか

```bash
$P -Atc "show shared_buffers" -c "show effective_cache_size"
$P -c "select relname, pg_size_pretty(pg_relation_size(relid)) heap, pg_size_pretty(pg_total_relation_size(relid)) total from pg_statio_user_tables where schemaname = 'product' order by pg_total_relation_size(relid) desc limit 8"
$P -c "select relname, heap_blks_read, heap_blks_hit, round(100.0 * heap_blks_hit / nullif(heap_blks_hit + heap_blks_read, 0), 1) hit_pct from pg_statio_user_tables where schemaname = 'product' order by heap_blks_read desc limit 8"
kubectl -n postgres top pod
```

2026-12-03 本番: `shared_buffers` 128MB(既定) · 上限 512Mi に商品ヒープ 979MB で、名前検索が毎回ディスク(ブロック ~1,000 個 · 0.7 秒) — 1GB · 3Gi 後は 25ms(docs/106 §9)。

### 2-2. 名前検索 — 検索語ごとにアプリと同じ計画で EXPLAIN

アプリ(SearchService)の二つのクエリそのまま — 先読み(`LIMIT 1001`、3 文字の塊があれば表走査 · 通常インデックス走査を切る)と、1000 件超なら一覧(`ORDER BY product_id DESC LIMIT 11`、ビットマップを切る)。検索語ファイルは毎日の試験のもの(`ops/k6/daily-terms.txt`)。本番ノードに heredoc で作ってから `bash /tmp/name-explain.sh` を**二回**(二回目がバッファを温めた値)。

```bash
cat > /tmp/name-explain.sh <<'NAMEEXPLAIN'
#!/usr/bin/env bash
# 이름 검색 SQL 을 검색어마다 EXPLAIN (ANALYZE, BUFFERS) — 앱과 같은 조건 · 같은 계획 고정. 읽기만. (docs/111 §2-2)
set -euo pipefail
TERMS=${1:-ops/k6/daily-terms.txt}
SQL=/tmp/name-explain.sql OUT=/tmp/name-explain.out
cond() { # $1 = 검색어(작은따옴표 · % · _ · ! 는 앱처럼 처리)
  local t=${1//\'/\'\'}; t=${t//!/!!}; t=${t//%/!%}; t=${t//_/!_}
  local lit="product.search_key('$t')"
  echo "p.status <> 'DELETED' and (product.search_key(p.name) like concat('%', $lit, '%') escape '!' or product.search_key(p.name_ko) like concat('%', $lit, '%') escape '!' or product.search_key(p.name_ja) like concat('%', $lit, '%') escape '!')"
}
{
  echo '\set ON_ERROR_STOP 1'
  grep -v '^#' "$TERMS" | sed '/^[[:space:]]*$/d' | while IFS= read -r term; do
    c=$(cond "$term")
    if echo "$term" | tr 'A-Z' 'a-z' | grep -Eq '[[:alnum:]]{3}'; then
      probe_cfg="select set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true) \\g /dev/null"
    else
      probe_cfg="select 1 \\g /dev/null"
    fi
    cat <<EOF
\\echo '=== $term'
begin;
$probe_cfg
\\echo '--- probe'
explain (analyze, buffers, timing off) select p.product_id from product.product p where $c limit 1001;
select count(*) > 1000 as many from (select p.product_id from product.product p where $c limit 1001) s \\gset
commit;
\\if :many
begin;
select set_config('enable_bitmapscan','off',true) \\g /dev/null
\\echo '--- list'
explain (analyze, buffers, timing off) select p.* from product.product p where $c order by p.product_id desc limit 11;
commit;
\\endif
EOF
  done
} > "$SQL"
echo ">>> 검색어 $(grep -c '^\\echo .===' "$SQL")개 — 하나씩(운영 DB 읽기만), 몇 분 걸립니다"
kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -q -U postgres -d productdb < "$SQL" > "$OUT"
awk '
  function flush() { if (term != "") printf "%-28s %7s %9s %8s %8s %9s %8s %8s\n", term, prows, pms, phit, pread, lms, lhit, lread }
  /^=== /        { flush(); term=substr($0,5); prows=pms=phit=pread=""; lms="-"; lhit=lread="-"; part=""; next }
  /^--- probe/   { part="p"; next }
  /^--- list/    { part="l"; next }
  /^ *Limit / && part=="p" && prows=="" { match($0,/rows=[0-9]+ loops/); prows=substr($0,RSTART+5,RLENGTH-11) }
  /Buffers: shared/ {
    h=""; r=""
    if (match($0,/hit=[0-9]+/)) h=substr($0,RSTART+4,RLENGTH-4)
    if (match($0,/read=[0-9]+/)) r=substr($0,RSTART+5,RLENGTH-5)
    if (part=="p" && phit=="") { phit=h==""?0:h; pread=r==""?0:r }
    if (part=="l" && lhit=="-") { lhit=h==""?0:h; lread=r==""?0:r }
  }
  /Execution Time/ { v=$3; if (part=="p") pms=v; else lms=v }
  END { flush() }
' "$OUT" > /tmp/name-explain.tsv
printf "%-28s %7s %9s %8s %8s %9s %8s %8s\n" 검색어 맞은수 먼저ms 먼저hit 먼저read 목록ms 목록hit 목록read
# 검색어에 공백이 있으므로 칸은 뒤에서 센다(NF-5 = 먼저ms, NF-2 = 목록ms)
awk '{ t=$(NF-5)+($(NF-2)=="-"?0:$(NF-2)); print t "\t" $0 }' /tmp/name-explain.tsv | sort -rn | head -25 | cut -f2-
awk '{ p=$(NF-5); t=p+($(NF-2)=="-"?0:$(NF-2)); n++; s+=t; ps+=p; pr+=$(NF-3); if (t>1000) a++; if (t>300) b++; if ($(NF-6)>1000) m++ } END { printf ">>> %d개 · 평균 %.0fms(먼저 읽기 %.0fms · read %.0f) · 300ms 넘음 %d · 1초 넘음 %d · 1000 넘게 맞음 %d  (원문: /tmp/name-explain.out)\n", n, s/n, ps/n, pr/n, b, a, m }' /tmp/name-explain.tsv
NAMEEXPLAIN
bash /tmp/name-explain.sh; bash /tmp/name-explain.sh
```

要約行 `>>> 200개 · 평균 …(먼저 읽기 …ms · read …)` の `read` が 0 に近ければバッファ内、数百ならディスクです。⚠️ 要約は列を**後ろから**数えます — 検索語に空白がある(前から数えると「一致数 1001」を時間として読む、2026-12-04)。

### 2-3. フィルター検索 — アプリと同じ計画スイッチで EXPLAIN

アプリはクエリごとにそのトランザクションの中だけプランナーの経路を切ります(`set_config(…, true)`)。同じ条件で測ってこそアプリと同じ計画です。

| アプリ | 切る経路 | いつ |
|---|---|---|
| `BITMAP_ONLY` | `enable_seqscan` · `enable_indexscan` | 先読み(名前 · ブランド · 詳細 · フィルターキー) |
| `BACKWARD_ONLY` | `enable_bitmapscan` | 一致の多い名前検索の一覧 |

```bash
C="lower(c.color) like '#2e5a4e%' or lower(c.color) like '#39ff9c%'"      # 앱은 lower(...) like '값%'
$P <<SQL
set statement_timeout = '20s';
begin;
select set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true) \g /dev/null
explain (analyze, buffers, timing off)
select p.product_id from product.product p
 where p.status <> 'DELETED'
   and exists (select 1 from product.product_sku s join product.product_color c on c.color_id = s.color_id where s.product_id = p.product_id and ($C))
   and lower(p.brand) like 'arbellu%' escape '!'
 limit 1001;
commit;
SQL
```

- **アプリが実際に送った文を使う** — 2026-12-04 最初の EXPLAIN はアプリと違い(`DISTINCT` · `lower` なし)、102ms で「遅くない」と誤って見た。文は §1-4 の PostgreSQL ログか、実習で `log_statement=all` で得る。
- 同じ条件の**一覧クエリ**(`order by p.product_id desc limit 21`、スイッチなし)も一緒に — まれな組み合わせはこちらが表の最後まで読む。

### 2-4. プランナーの推定は合っているか(計画が揺れるとき)

```bash
$P -c "explain select product_id from product.product where status <> 'DELETED' and lower(brand) like 'arbellu%' escape '!'"
$P -c "explain select 1 from product.product_details where name = 'Gender' and lower(value) = 'men'"
$P -Atc "select count(*) from product.product where status <> 'DELETED' and lower(brand) like 'arbellu%'"
```

`rows=` の推定と実際の数を比べます。2026-12-04 に見た落とし穴二つ:

- **前方一致(`LIKE '値%'`)はこの DB の照合順序(en_US)では統計で推定できない** — 0.5%(実習 5 万、実際 455)。インデックス(text_pattern_ops)は使うが推定は既定値。
- **二つの条件を独立に掛ける** — `name = 'Gender'` × `value = 'men'` が実際の 3 万を 166 〜 276 に(拡張統計 `CREATE STATISTICS (mcv)` でも 276)。それでアプリが起点を決める(ブランド id を先に — `SearchService.probeFilterMatches`)。

### 2-5. 実習で計画を比べる — 同じクエリをスイッチごとに

```bash
# run.sh <이름> <스위치 SQL> <질의> — EXPLAIN ANALYZE 의 시간 · 첫 줄 행 수만(VERBOSE=1 이면 계획 줄)
export KUBECONFIG=~/.kube/<実習の kubeconfig>
run() { out=$(printf "set statement_timeout='30s';\nbegin;\n%s\nexplain (analyze, buffers, timing off) %s;\ncommit;\n" "$2" "$3" \
          | kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -q -U postgres -d productdb 2>&1)
        printf '%-34s %10s ms  %s\n' "$1" "$(grep -oE 'Execution Time: [0-9.]+' <<<"$out" | awk '{print $3}')" "$(grep -m1 -oE 'actual rows=[0-9]+' <<<"$out")"
        [ -n "$VERBOSE" ] && grep -E 'Scan|Join|Loop|Limit|Sort|Hash|Agg' <<<"$out" | head -14; true; }
FL="select set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true);"
run "지금(목록)" "" "select p.product_id from product.product p where … order by p.product_id desc limit 21"
run "먼저 읽기"  "$FL" "select p.product_id from product.product p where … limit 1001"
```

同じクエリを**二回**実行して二回目(バッファを温めた後)を見ます。実習(1,000 万)は本番(200 万)の 5 倍 — 一致の割合が同じなら本番のほうが短い。

### 2-6. フィルターキー — アプリと同じ文 · 部分的な埋め込みの罠

スイッチを有効にするとアプリは色 · サイズ · 詳細を**キー条件だけ**で送る(価格がある時だけ SKU EXISTS も)。EXISTS とキーを両方入れて測るとプランナーが EXISTS 側から出発し、アプリと違う計画になる(2026-12-04 — 6 秒対 1.1 秒)。

```bash
$P <<'SQL'
set statement_timeout = '30s';
begin;
select set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true) \g /dev/null
-- 先読み(BITMAP_ONLY · LIMIT 1001): キー GIN とカテゴリインデックスの BitmapAnd が期待
explain (analyze, buffers, timing off)
select p.product_id from product.product p
 where p.status <> 'DELETED' and p.category_id = 16 and p.filter_keys && string_to_array('d:gender=men', chr(31)) limit 1001;
commit;
-- 1,001 以上ならアプリは新しい順の一覧(スイッチなし)
explain (analyze, buffers, timing off)
select p.product_id from product.product p
 where p.status <> 'DELETED' and p.category_id = 16 and p.filter_keys && '{d:gender=men}' order by p.product_id desc limit 21;
SQL
```

- **部分的な埋め込みの罠**: キーを一部だけ埋めた表(実習 — id 100 万 〜 350 万のみ)では新しい順の一覧がキーの無い上側の行をすべて通るので 18 秒 · 503 になる。埋め終えた表の値を見るには埋めた範囲で縛る(`and p.product_id <= 3500000` — 0.64 秒)。本番は埋め終えてからだけ有効にするので該当しない。
- キーが合っているか(トリガー · 埋め込み): `select product.product_filter_keys(id) = filter_keys from product.product where product_id = <id>` が `t`。

## 3. 記録

| 日付 | 何を測ったか | 結果 · 文書 |
|---|---|---|
| 2026-12-03 | 名前検索 200 語の EXPLAIN(§2-2) | 平均 596ms · 先読み 514ms · read 770 → メモリー(docs/106 §9) |
| 2026-12-04 | 同じもの、`shared_buffers` 1GB の後 | 平均 98ms · 25ms · read 0 |
| 2026-12-04 | 503 10 件の形(§1-4) · アプリの形の EXPLAIN(§2-3) · 推定(§2-4) | ブランド V30 · 先読み · ブランド起点 · 詳細の完全一致 · フィルターキー V31(docs/106 §9) |
| 2026-12-04 | 実習フィルターキー V31 · V32 有効(250 万キー) — HTTP の形 12 個 · §2-6 | まれな重なり 503 → 0.07 · 1.9 秒(冷え) / 0.06 · 0.48 秒 · 埋め込み WAL 16KB/商品(docs/106 §9) |
| 2026-12-04 11:33 UTC | 本番デプロイ(`87ddab5add7d`、タグ `prod/20261204-1133-87ddab5add7d` — アプリのコードは `5258fc282d68` と同じ)後 §1(スイッチ無効) | §1-1 V30 · 31 · 32 成功 · インデックス二つ有効 · トリガー三つ · キー関数に `d:gender=men` · スイッチ false。§1-2(HTTP 最初のリクエスト): S1 0.71 · S5 0.34 · S4 0.17 · S4b 0.25 · S2 0.27 秒 — すべて 200(以前 503 だった S1 · S4 を含む); **S3 · S6(カテゴリ 16) 503 · 5.2 秒** — スイッチ無効の想定どおり、キーを埋めて有効にすると閉じる(§1-5)。§1-3 Gender の値は Men 13,292 · Women 13,189 の二つだけ(結果商品の性別の集計は残り) |
| 2026-12-05 | 本番フィルターキー埋め(`ALLOW_PROD=1 ops/69 filterkeys`)の途中で WAL リスク点検(§1-5) | `archive_mode` **off** — WAL はアーカイブへ行かずチェックポイントごとに再利用(実習事故の経路なし)。`pg-wal-archive` PVC(20Gi · local-path) · CronJob `wal-archive-prune` は既にある(15 時間前に作成 — PITR の準備、`ACTION=setup` はしていない) · 使われていない。スロット `standby_oci2` reserved · 遅れ 35MB(待ち基準 3GB · 上限 10GB)。残るリスクはスロット · DB ボリュームの余裕だけ — どちらも ops/69 が守る |
