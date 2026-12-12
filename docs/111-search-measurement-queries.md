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

画面と同じ形(`^値`、`|` で複数)で公開 API を呼びます。**ステータスコード · 時間だけを見ない — 商品数を数える**(キーが間違っていれば「速い 200 · 0 件」)。三つを守る:

- `Accept: application/json` — なければ CBOR で答える(EdgeCacheHeaders)。商品数は `product.content` の長さ(フィールド名は `id`)。
- **Redis 検索キャッシュ(60 分)を避ける** — `probe=` では素通りしない。同じ条件を二回測るならページサイズを変える(20 · 21 — 同じ照会、別のキャッシュキー)。🐛 2026-12-05 本番: 二回目を同じページサイズで測り 0.07 〜 0.16 秒を「温かい DB」と記録したが、キャッシュだった可能性がある(§3)。
- 再起動直後の一回目は JVM · バッファが立ち上がったばかりの値 — 別に記録する。

```bash
C11='^#2e5a4e|^#39ff9c|^#4b8799|^#4d3722|^#58eb48|^#56a76b|^#6132b8|^#6838a0|^#75975e|^#799ba7|^#93de68'
m() { label=$1; ps=$2; shift 2
  curl -s -H 'Accept: application/json' -w '\n%{http_code} %{time_total}' -G 'https://www.ysyproject.com/catalog-service/api/search' \
    --data-urlencode page=1 --data-urlencode pageSize=$ps --data-urlencode "probe=m$RANDOM" "$@" \
  | python3 -c 'import sys,json; *b,t=sys.stdin.read().rsplit("\n",1); c,s=t.split(); d=json.loads(b[0]) if c=="200" else {}; print("%-24s %s %ss products %s · total %s"%(sys.argv[1],c,s,len(d.get("product",{}).get("content",[])),d.get("totalProducts")))' "$label"; }
for ps in 20 21; do   # 二回とも DB(ページサイズが違いキャッシュキーが違う)
  m S1 $ps --data-urlencode "color=$C11" --data-urlencode 'brand=^Arbellu'
  m S5 $ps --data-urlencode 'brand=^Arbellu'
  m S4 $ps --data-urlencode "color=$C11" --data-urlencode 'brand=^Arbellu|^Alvarez, Peterson and Hamilton' --data-urlencode 'gender=^Men'
  m S4b $ps --data-urlencode 'brand=^Arbellu|^Alvarez, Peterson and Hamilton' --data-urlencode 'gender=^Men'
  m S2 $ps --data-urlencode "color=$C11"
  m S3 $ps --data-urlencode category=16 --data-urlencode 'size=^xs|^xxl' --data-urlencode 'color=^#2e5a4e|^#39ff9c|^#4b8799'
  m S6 $ps --data-urlencode category=16 --data-urlencode 'gender=^Men'
done
```

フィルターキーを有効にしたら応答より先にキー自体を見る — `ALLOW_PROD=1 ./ops/69-autocomplete-data.sh filterkeys-check`(空欄 · SKU があるのに空配列 · 無作為 2,000 件がキー関数と同じか、読み取りだけ)。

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

- **WAL の量**: 商品 1 行に約 16KB(2026-12-04 実習 250 万行で約 40GB — PITR アーカイブが DB ノードのディスクを埋め PostgreSQL が追い出された)。本番 200 万なら**約 30GB**。リスクは二つ。
  - **スタンバイのスロット**(`standby_oci2`、`max_slot_wal_keep_size` 10GB) — 遅れが 10GB を超えるとスロットが無効になり、スタンバイを作り直すことになる。
  - **PITR アーカイブ** — ⚠️ 2026-12-08 に主 DB を DB ノードへ移すとき本番の PITR を有効にした(`pg-db-wal-archive` 20Gi、docs/114 §4-6)。**アーカイブが無効だという古い説明はもう当たらない** — 変えた行のぶんアーカイブも増え、20Gi が埋まると `archive_command` が失敗して `pg_wal` が PGDATA を埋める(実習の事故と同じ経路)。埋める前に、整理 CronJob が**主 DB の実際のアーカイブ PVC** を見ているか確かめる — `ACTION=check ./ops/29-enable-pitr-in-cluster.sh`(二つが違えば失敗として数える)・違えば `ACTION=prune`(docs/114 §4-6 ②)。
- **`ops/69` が守るもの**(`names` と `ngrams` が同じ `NAMES_*` を使う): 10 万 id(`NAMES_BATCH_IDS`)ずつ 1 トランザクションで・変わった束 5 個(`NAMES_VACUUM_EVERY`)ごとに VACUUM・束の前でスロットの遅れが 3GB(`NAMES_SLOT_LAG_GB`)を下回るまで待ち、600 秒たっても下がらなければ止まる・DB ボリュームの余裕が 6GB(`NAMES_STOP_FREE_GB`)か 15%(`NAMES_STOP_FREE_PCT`)を下回れば止まる。どちらで止まっても**再実行すれば続きから**やる。アーカイブ PVC 自体は見ない — `archive_mode=on` なら案内を 1 行出すだけだ(そこは上の `check` の役目)。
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

### 2-7. 限界組み合わせ一覧 — PostgreSQL の最終測定 · ES 比較に同じ一覧（2026-12-06）

`ops/tools/limit-set.py` は本番 DB を**読むだけ**で、PostgreSQL 検索がカテゴリーを最後まで走査する組み合わせを選び、固定一覧 `limit-set.tsv` に残します。ES へ移した後も一覧を取り直さず、**このファイルのまま**両エンジンを比べます。

```bash
# 本番ノード · リポジトリのルート · 客の少ない時間（バックアップ · 整理 02:45 〜 05:15 UTC は自ら拒否）
python3 -I ops/tools/limit-set.py                 # → ~/loadtest/limit-set/limit-set.tsv · limit-set.raw/（送った SQL · 原文）
PER_CLASS=6 python3 -I ops/tools/limit-set.py     # 系統ごとの個数（既定 10）
```

- セッションは `default_transaction_read_only = on` · 集計一つの上限 `AGG_TIMEOUT_MS`（10 分）· 件数一つ `QUERY_TIMEOUT_MS`（20 秒）。**商品表を二回まるごと読む**（キー集計 · 価格集計 — 本番 200 万でそれぞれ数十秒 〜 数分）。フィルターメニューの事前計算と同じ重さなので、毎日の試験 · デプロイと重ねない。
- 系統（アプリと同じ意味 — フィルターキー有効）: **K0** 色 × サイズ（同じ SKU）が両方そのカテゴリーのメニューにあるのに 0 · **K1** 1 〜 20 · **R1** そのカテゴリーで 1 〜 5 個だけの色 · サイズ（ほかでは多い）· **D0 / D1** ブランド（前方一致）× 詳細 0 / 1 〜 20 · **P0 / P1** 価格 1 単位の帯が範囲内なのに 0 / 1 〜 5（企画展割引を除く）· **N1 · NC · N0 · NX** 名前 まれ · 多い（1,001+）· 多い二語を逆にして 0 · 多い語 × 最も少ないカテゴリー · **C** 対照群。
- 列: `id · class · category · expect（正解件数 — 1001 はそれ以上、⏱ は数えるのが上限を超えた）· same · query（そのまま `/catalog-service/api/search?` の後に）· why`。`same=yes` は両エンジンの結果が**同じでなければならない**行（フィルター — docs/112 §5-1）、`no` は名前検索（ES は語の一致 · 関連度で意味が違う — 件数 · 最初のページの重なりだけ見る）。
- K0 · P0 · N0 は 1,001 件の上限もなく最後まで走査する形なので、**0 件が正しいのに遅い**のが正常 — この行が PostgreSQL の限界で、ES で閉じるべき行。メニュー判定で既に閉じた形（メニューにない値）は一覧に入れない。
- 試験 `LimitSetScriptTest`（偽 kubectl — 変異: ブランドを完全一致にする · タイムアウトを 0 と数えると失敗）。

測定 · 比較 — `ops/tools/limit-run.py`（同じ一覧を公開 API で、客と同じ形で）:

```bash
python3 -I ops/tools/limit-run.py run                          # 行ごとに db（最初の要求）· cache（同じページサイズ — Redis 結果キャッシュ）· db2（ページサイズ +1 — 温まったバッファ）
PAGE_SIZE=22 python3 -I ops/tools/limit-run.py run             # 同じ日にもう一度 — キャッシュキーにページサイズが入る（60 分過ぎれば空に戻る）
python3 -I ops/tools/limit-run.py compare <pg.jsonl> <es.jsonl>   # フィルター行は最初のページの id が順序まで同じか（違えば終了 1）、名前の行は重なりだけ
EXTRA=ops/tools/limit-set-bigram.tsv python3 -I ops/tools/limit-run.py run   # 固定一覧の後に足す行(v2b の 2 文字 — ':' で複数、id が重なれば拒否)
```

- 一度に一つ · 要求の間 0.5 秒（検索バルクヘッドを埋めない）· `probe=limit-run` · `Accept: application/json`。結果 `~/loadtest/limit-set/run-<UTC>.jsonl` と系統 × 回の表（200 · 503 · 中央 · p95 · 最大 · 件数違い — 正解件数と受け取った数が食い違う行）。
- 試験 `LimitRunScriptTest`（JDK の HTTP サーバー — 変異: 順序なしで比較 · 件数違いを数えないと失敗）。

### 2-8. PG ベースライン v2 — v2a → 2 文字断片の充填 → v2b(2026-12-08 決定)

第 1 部のベースライン(§3 2026-12-05 23:39 — 70 行)と v2 の間で**変わるものは二つ**: ① 主 DB を DB ノードへ(docs/114) ② 2 文字断片を有効化(`CATALOG_SEARCH_NAME_NGRAMS`、docs/105 §16)。一度に測ると名前検索の行の差をどちらに帰すか決められない — 二回に分けて測る。

1. **v2a** — DB ノード切り替えの後、充填の**前**(スイッチ無効): `limit-run.py run` で 70 行全部。第 1 部と違うのは DB ノード — そしてその間のアプリの検索変更(タイムアウト 200 · フィルターメニュー周期 · 0 件判定、§3 v2a 行)。✅ 2026-12-09 12:24 UTC(§3)。
2. **充填** — 客の少ない時間 · バックアップ窓の外で `ALLOW_PROD=1 ./ops/69-autocomplete-data.sh ngrams`(空欄 0 まで — 商品 200 万行の UPDATE · VACUUM、数 GB の WAL をスタンバイが追う — §1-5 のスロット遅れを見る)。**その前に** `ACTION=check ./ops/29-enable-pitr-in-cluster.sh` で整理 CronJob が主 DB のアーカイブ PVC を見ているか確かめる(§1-5 — 2026-12-08 から本番 PITR 有効 · 充填した WAL はアーカイブに 8 日残る) → ConfigMap `CATALOG_SEARCH_NAME_NGRAMS: "true"` → `./ops/28-deploy.sh local --config-only --restart catalog-service`。✅ 充填 2026-12-09 13:09 UTC 開始 · 14:11 には終わっていた(空欄 0 / 2,000,250、§3) — ⚠️ 実際の WAL は「数 GB」ではなかった: アーカイブ圧縮版 20.7GB · スタンバイの再生が 36GB(47 分)遅れ。スイッチ · v2b はスタンバイが追いついた後(`ops/65 check` の replay_lag)。
3. **v2b** — 同じ `limit-set.tsv` の 70 行そのまま(一覧は引き直さない) + 2 文字の検索語を数行(韓国語 · 日本語 — 例 `가방` · `財布`、docs/105 §16 ④)。二つの結果を `compare` で。準備(2026-12-09): 2 文字の行はリポジトリの `ops/tools/limit-set-bigram.tsv`(12 行 — 韓国語 BK 6 · 日本語 BJ 6、商品名辞書 `catalog-i18n.tsv` の 2 文字名詞 10 + 辞書に無いかもしれない客の言葉 `가방` · `財布`、正解件数は空 — 件数違いから外れる)、スイッチは `k8s-overlays/local/search-name-ngrams.yaml`(kustomization の行はコメント — 他の `--config-only` が先に有効にしないように)。当日(v2a と同じ 12 時台 UTC):
   ```bash
   # ① リポジトリ: kustomization の '# - path: search-name-ngrams.yaml' のコメントを外してコミット · push → CI 緑
   # ② 本番ノード: チェックアウトをそのコミットへ → スイッチ有効
   ./ops/28-deploy.sh local --config-only --restart catalog-service
   # ③ 有効にした直後に測る(冷たい初回が db 回) — 70 行 + 2 文字 12 行
   EXTRA=ops/tools/limit-set-bigram.tsv python3 -I ops/tools/limit-run.py run
   python3 -I ops/tools/limit-run.py compare ~/loadtest/limit-set/run-20261209T122426Z.jsonl ~/loadtest/limit-set/run-<v2b>.jsonl
   ```
   その前にスタンバイが追いついたか(`ops/65 check` の replay_lag)を見る — 充填後に再生が 47 分遅れた(§3 — Prometheus で見直すと最大 78 分 · 40.3GB、警報 `PgStandbyReplayLagging` は 13:22 〜 15:26 UTC に firing)。

⚠️ **v2a は「DB 切り替え後 · 充填前」という狭い窓でしか測れない。** 充填が商品 200 万行をすべて UPDATE · VACUUM するので、窓を逃すとスイッチを無効にしてもその状態には戻らない(行の新版 · 表の配置 · 統計が変わる)。切り替えの窓が終わったら充填より v2a を先に。

**一度に一つだけ変えた比較の鎖** — 隣り合う二つだけを比べる:

| 比較 | 変わったもの |
|---|---|
| 第 1 部(2026-12-05) → v2a | DB ノード(docs/114) |
| v2a → v2b | 2 文字断片(V29 · スイッチ) |
| v2b → v2c | 価格範囲の列(docs/85 §8-1 — `min_price` · `max_price` · `(category_id, min_price)` で先に絞り、EXISTS はその中だけ)。2026-12-10 コード完了(catalog V34 · 企画展は列の外) — 順序: V34 を含むイメージを配備 → `ALLOW_PROD=1 ops/69 pricerange`(12-17 以降か DB ボリュームの余裕を見てから)→ `pricerange-check` 通過 → スイッチファイル(`CATALOG_SEARCH_PRICE_RANGE: "true"`、その時に作る)→ `--config-only --restart catalog-service` → v2c(12 時台 UTC)。配備 · 埋めが表を変えるので v2b との差にはその分も混ざる — フィルター行(対照群)で見る |
| v2c → ES | 検索エンジン(docs/112 — 同じ `limit-set.tsv` · `compare`) — **v2c でも SLO 外の行が残るときだけ** |

**ES は条件付き(2026-12-09 v2a を見て決めた)**: v2a で SLO(95% ≤ 1 秒)外は P1(狭い価格帯 — 中央 1.03 · 最大 3.7 秒、2 回目も同じで SKU EXISTS の計算分)と NX(よくある名前 × カテゴリ 1.14 秒)だけで、第 1 部の価格帯 503 は DB ノード移行でなくなった。P1 はサブクエリを減らす価格列がまさに狙う形で、ES は索引同期 · 再索引 · 障害モードを丸ごと足す — 「1 〜 4 秒」ではその代価が高い。価格列だけでは正確でない(サイズ価格 100 · 300 の商品は 200 の帯に範囲だけで掛かる) — 絞った後 EXISTS で確定、P0(0 件が正解)がその正確さを見る。NX は 2 文字断片が狙うものではない(下の「読み方」) — v2b · v2c を見て残ればそのとき別に見る。v2b · v2c は v2a と**同じ時間帯(12 時台 UTC)**に — 時刻差の交絡を減らす。

避けること: ① ES の結果を第 1 部の数字と直接比べる(変数が二つ混ざる) ② 2 文字断片と ES を同じ窓で有効にする(どちらの分か分けられない) ③ DB 切り替えを v2 の後に回す(PostgreSQL をもう一度測ることになる)。この順序は DB ノード分離の決定(docs/114 — HPA 3 回目の判定から出た運用上の決定)に従ったもの — 測定のために運用の決定を遅らせない。PostgreSQL と ES を同じインフラで比べるには DB 切り替え → PG v2 → ES の順序しかない。

読み方:
- **フィルター行(K · R · D · P · C)は対照群** — スイッチと無関係。v2a ↔ v2b が同じなら名前の行の差は 2 文字断片の分。フィルター行も変わったなら、充填が表を丸ごと書き直した影響(行の新版 · VACUUM · バッファ) — その分を引いて読む。
- **名前の行(N1 · NC · N0 · NX)は 2 文字の検索語がなくても変わりうる** — スイッチを有効にすると 2 文字以上の**すべての**名前検索に `name_ngrams` 条件が付く(`SearchService` の `hasBigram`)。70 行の名前検索語は英字 4 文字以上だけ(`limit-set.py` — 2 文字 · 韓国語 · 日本語なし)。
- **2 文字検索が閉じた根拠は v2b の 2 文字の行だけ** — 第 1 部の 70 行では言えない。閉じたなら PostgreSQL の GIN(V29)の分で、ES の分ではない。
- ES へ行く理由は第 1 部で二つ(価格帯 20 行中 19 行が 503 · 名前検索が SLO の外 — NC 中央 0.87 秒 · NX 2.1 秒)。2 文字断片は 2 文字の語を見つけるためで、よくある名前 × カテゴリの速度のためではない — 名前の行が SLO 内かは v2b を見て決める。
- 結果は §3 に v2a · v2b の二行で(本番バージョン · スイッチ · 原文 jsonl のパス)。

## 3. 記録

| 日付 | 何を測ったか | 結果 · 文書 |
|---|---|---|
| 2026-12-03 | 名前検索 200 語の EXPLAIN(§2-2) | 平均 596ms · 先読み 514ms · read 770 → メモリー(docs/106 §9) |
| 2026-12-04 | 同じもの、`shared_buffers` 1GB の後 | 平均 98ms · 25ms · read 0 |
| 2026-12-04 | 503 10 件の形(§1-4) · アプリの形の EXPLAIN(§2-3) · 推定(§2-4) | ブランド V30 · 先読み · ブランド起点 · 詳細の完全一致 · フィルターキー V31(docs/106 §9) |
| 2026-12-04 | 実習フィルターキー V31 · V32 有効(250 万キー) — HTTP の形 12 個 · §2-6 | まれな重なり 503 → 0.07 · 1.9 秒(冷え) / 0.06 · 0.48 秒 · 埋め込み WAL 16KB/商品(docs/106 §9) |
| 2026-12-04 11:33 UTC | 本番デプロイ(`87ddab5add7d`、タグ `prod/20261204-1133-87ddab5add7d` — アプリのコードは `5258fc282d68` と同じ)後 §1(スイッチ無効) | §1-1 V30 · 31 · 32 成功 · インデックス二つ有効 · トリガー三つ · キー関数に `d:gender=men` · スイッチ false。§1-2(HTTP 最初のリクエスト): S1 0.71 · S5 0.34 · S4 0.17 · S4b 0.25 · S2 0.27 秒 — すべて 200(以前 503 だった S1 · S4 を含む); **S3 · S6(カテゴリ 16) 503 · 5.2 秒** — スイッチ無効の想定どおり、キーを埋めて有効にすると閉じる(§1-5)。§1-3 Gender の値は Men 13,292 · Women 13,189 の二つだけ(結果商品の性別の集計は残り) |
| 2026-12-05 | 本番フィルターキー埋め(`ALLOW_PROD=1 ops/69 filterkeys`)の途中で WAL リスク点検(§1-5) | `archive_mode` **off** — WAL はアーカイブへ行かずチェックポイントごとに再利用(実習事故の経路なし)。`pg-wal-archive` PVC(20Gi · local-path) · CronJob `wal-archive-prune` はあるが使われていない — PostgreSQL のメモリ適用(2026-12-04 ~01:10 UTC、`apply -l ecommerce.io/infra=postgres`、docs/106 §9)が同じラベルの二つ(2026-11-29 の ops/29 修正で k8s/90 に入ったもの)を一緒に作った(`ACTION=setup` はしていない)。`k8s/85` のバックアップ CronJob はラベルの外で触れていない — postgres-backup · mongo-backup `suspend` false · 12-04 03:00 · 04:00 UTC 成功(ラベルなしで k8s/85 を丸ごと apply したときだけ `suspend: true` で止まる)。スロット `standby_oci2` reserved · 遅れ 35MB(待ち基準 3GB · 上限 10GB)。残るリスクはスロット · DB ボリュームの余裕だけ — どちらも ops/69 が守る |
| 2026-12-05 | 本番フィルターキー埋め完了 → スイッチ有効(本番だけ — `k8s-overlays/local/search-filter-keys.yaml`、ベース k8s/10 は false) | 生きている商品 2,000,250 · 空欄 0 · 約 2 時間(束 10 万: 最初の三つ 15 〜 17 分 — 冷たいキャッシュ · 最初の VACUUM、その後 2 〜 8 分) · DB ボリュームの余裕 18G のまま(19 → 18%) · スロット遅れ数十 MB。有効化後の §1-2(冷たい最初の要求 · 二回目)の結果は次の行 |
| 2026-12-05 | 本番スイッチ有効化後の §1-2(`6fe6cfdca` の `--config-only --restart catalog-service`、イメージは `87ddab5add7d` のまま) | **再起動直後の一回目**: S1 0.75 · S5 0.55 · S4 0.36 · **S4b 503 0.15 秒** · **S2 2.33 · S3 2.46 秒** · S6 0.13 秒。**二回目(Pod 4 分)**: 七つすべて 200 · 0.07 〜 0.16 秒(S3 0.08 · S6 0.07 — 以前は 503 · 5.2 秒)。一回目の遅さ · 速い 503 は JVM · バッファが立ち上がったばかりの再起動直後(照会タイムアウトのログ 0 · 二回目の S4b 200 · `Retry-After` なし) — 普段の冷たいバッファではない。⚠️ 訂正(同日): 二回目は同じページサイズで Redis 検索キャッシュが答えた可能性がある · 商品数も数えていない — 「温かい DB 0.1 秒」は根拠なし、上の測定ブロック(JSON · 件数 · ページサイズ 20 · 21)で測り直す。判断(保留): S3 · S6 の 503 は閉じた。再起動直後数十秒の遅さは残る — 起動時に検索をいくつか温めるのは候補(今はしない) |
| 2026-12-05 | 本番フィルターキー **確認完了**(新しい測定ブロック — JSON · 件数 · ページサイズ 20 · 21、`filterkeys-check` と同じ照会) | キー: `filled` 2,000,250 · NULL 0 · SKU があるのに空配列 0 · 無作為 2,000 件でキー関数と違う 0 · GIN 61MB。応答: S1 6 件 · S2 20 / 21 件(0.06 〜 0.24 秒、二回とも DB)。S3 · S6 · S4b 0 件 — 元の表で数えても 0(カテゴリ 16 には性別の値がまったくない · Arbellu · Alvarez に Men なし): **有効化前の 503 の正体は一致する商品が 0 の組み合わせがカテゴリを最後まで走査していたこと**、今は 0 件を 0.06 秒で。一致が多い組み合わせ(カテゴリ 1 + Men — Men 13,292 件はすべてカテゴリ 1): 最初のページ 100 件が DB の正解(最新順 100)と**順序まで同じ**、1.14 秒(この組み合わせの最初の要求) → 0.24 秒(二回目)。同じ日の毎日の試験(ops/70 run 17:18 UTC): 測定 9 分 10,800 件 **エラー 0% · p99 68ms**(価格フィルター p99 45ms · 名前検索 259ms) — ただしウォームアップ 1 分に 5xx 88 件(価格フィルター 43 · 名前検索 44、最大 6.5 秒): catalog 再起動後にその照会が初めて回る瞬間 → 起動時の検索ウォームアップを次の作業に |
| 2026-12-05 09:10 UTC | 本番デプロイ(`7366de017278`、タグ `prod/20261205-0910-7366de017278` — 起動時の検索ウォームアップ · SQL インジェクション点検、直前 `57403399ebc1`)後の確認 · `rollout restart` 直後に `DEPLOY_QUIET_MINUTES=0 ops/70 run` | デプロイ: V33 `33\|t` · `postgres true` · `x-search-engine: postgres`。ウォームアップ: 17 件 · **失敗 2** · 22 〜 27 秒 → Eureka UP · 45 秒 — 失敗は SQLState 57014(検索 5 秒上限、どの検索かはログになかった → 失敗ごとに一行)。毎日の試験(09:27): **停止** — 1 分で 5xx 268(トップ 57 · 商品 28 · 検索 70 · フィルター 64 · 名前 49 · オートコンプリート 0) · 測定エラー 4.6% · p99 3.3 秒 · 名前検索の中央値 1.72 秒。連鎖(指標 · ログ): catalog CPU ≤ 0.44 · **プール 5/5 が約 1 分 · 待ち最大 16** · catalog 検索バルクヘッドの拒否 ~70 → トップ · 商品も接続を待って遅れる → ゲートウェイ `catalogServiceCircuitBreaker` のバルクヘッド(25 · catalog のルート三つが共有)`BulkheadFullException` ~200。フィルターメニューの事前計算は無関係(09:27:02 · 0 秒)。原因二つ: ① catalog の `open-in-view` が有効(起動警告 1 行 — B-87 から漏れていた): 検索が結果の後フィルターメニューを 1.5 秒まで待つ間も接続を持ち「検索 3 + トップ · 商品 2」が守られない ② ゲートウェイが検索とトップ · 商品を一つのバルクヘッドに。⚠️ 訂正: 上の行の「測定エラー 0% · p99 68ms」は同じ検索語 200 個が Redis の結果キャッシュに残っていたおかげだった可能性がある — キャッシュが空の名前検索のコスト(中央値 1.7 秒)が残るボトルネック、根本は ES 切り替え(docs/112)。修正(コード): open-in-view オフ(トランザクション外の遅延ロード二つ — サブカテゴリ一覧は join fetch · エンティティを返していた試験用 `/api/search/category` は削除) · ゲートウェイの検索専用バルクヘッド `catalogSearchCircuitBreaker` · ウォームアップ失敗を一行 — デプロイ後に同じ順序(再起動 → `ops/70 run`)でもう一度 |
| 2026-12-05 | SQL インジェクション修正の確認(`curl …/api/search?category=%25&includeFilters=true`) | メニューは閉じたが**本文が 503**(「検索に時間がかかり中断」、二回) — 知らない名前の比較(`lower(category_name) = '%'`)に合う商品が 0 で一覧が 200 万を最後まで走査した(5 秒)。任意の文字で 5 秒の検索 · バルクヘッド一席 → 検索本文も名前の表で番号に、知らない名前は DB なしで 0 件(次のデプロイ) |
| 2026-12-05 11:22 UTC | 本番デプロイ `a35853e2a720`(open-in-view オフ · 知らないカテゴリ名は 0 件 · ゲートウェイの検索専用バルクヘッド)+ 警報 `1478a8524`(観測スタック)の後 `rollout restart` → `DEPLOY_QUIET_MINUTES=0 ops/70 run` | デプロイ確認: 起動警告 `open-in-view` 0 行 · `category=%25` 200 · 0.29 秒(前は 5 秒 503) · サブカテゴリ一覧 `parentName` 200 · ウォームアップ 17 件 · 失敗 2 — **カテゴリ 2 · 3 + サイズ M · 5.0 秒**(失敗の一行で初めて見えた)。一回目は `AlertDeliveryFailing` でスキップ — デプロイ時の ServiceDown 九つ(ローリング中の新 Pod up 0)が Discord 429 で破棄 → ルール · 束ねを修正。毎日の試験 **通過**: 測定 9 分 10,801 件エラー 0% · p99 107ms(フィルター 55ms · 名前 319ms)、トップ · 商品の 5xx 0(09:27 回は 57 · 28)、ゲートウェイ `BulkheadFullException` 0(前は ~200)。残り: ウォームアップ 1 分の検索 5xx 144(フィルター 67 · 名前 77 · 最大 6.5 秒) — 再起動 20 分後で JVM は温かかった、結果キャッシュが空の検索コスト。測定 0% は同じ検索語 200 個がキャッシュに入った後なので客の多様な検索語には楽観的 — 次: カテゴリ 2 · 3 + サイズ M の計画確認、根本は ES。k6 の最初の要求一つがゲートウェイ `connection refused`(二回目 — 開始の瞬間の一件、客の経路外) |
| 2026-12-05 | ウォームアップ失敗(カテゴリ 2 · 3 + サイズ M · 5 秒)の原因 — 本番 EXPLAIN(READ ONLY · 30 秒上限) | 二つのカテゴリ(16 万 · 26 万)に `s:m` の商品が **0 個**。先読み(ビットマップのみ)は GIN を使わず `idx_product_category` だけで 16 万を読みキーを比べて 13.9 秒(read 69,499 · lossy 25,015)、逆順読みも最後まで 13.6 秒 — よくあるキーの仮説は外れ、**0 件の組み合わせの最後まで走査**(S3 · S6 と同じ種類)。修正: 選んだ値がそのカテゴリのメニュー値(フィルターメニューのキャッシュ)になければ DB なしで 0 件 — サブカテゴリだけにあった判定をカテゴリへ(次のデプロイ)。メニュー値にある値同士のまれな重なりは残る(根本は ES) |
| 2026-12-05 23:16 UTC | 本番デプロイ `40c89ff740cb`（コードは `1fd863a92` — メニューにない値の 0 件判定をカテゴリーへ · 大文字小文字なし）後の確認 | カテゴリー 3 + サイズ M 200 · 0.27 秒 · 0 件（前 5 秒 503）。**カテゴリー 2 + M はそのまま 5 秒 503** — そのメニューの `Medium` が '^M' の前方一致で判定を通った（検索は `s:m` と完全一致のキーだけ探す）→ フィルターキー有効なら判定も完全一致（次のデプロイ、`SearchServiceUnitTest.filterKeysJudgeExactValues` · 変異）。**カテゴリー 3 + paperback（17 万 — 多い値）最初の二回 5 秒 503、三回目 0.54 秒** — 同じクエリは psql で 92ms · 0.2ms、503 の時刻（23:21:12 · :34）が起動 5 分後のフィルターメニュー事前計算の開始（23:21:10 — 計算キューが満杯）と重なる: メニュー計算が DB を占めている間の検索遅延とみる（次の仕事 — 測定はその窓を避ける）。限界組み合わせ一覧（§2-7）70 個 — 価格帯の数え上げ ⏱ 9（20 秒上限） |
| 2026-12-05 23:39 UTC | **PostgreSQL 最終 — 限界組み合わせ 70 行**（§2-7 `limit-run.py run`、本番 `40c89ff740cb`、ページサイズ 20/21 · 一度に一つ）— ES 移行前の基準線 | フィルターキー系統 K0 · K1 · D0 · D1 · C 36 行: 三回とも 200、最初の要求の中央 0.12 〜 0.34 秒 · p95 0.65 秒（C 一つ 1.4 秒）、**件数違い 0** — メニュー値どうしの 0 件 · まれな重なりは閉じた。**価格帯 P0 · P1 20 行のうち 19 行が 5 秒 503 — 三回とも**（失敗はキャッシュされない; 価格はキーがなく SKU EXISTS）— 狭い価格帯は 0 個でも 5 個でも 503、残る最大の限界。名前 0 件 N0 は最初の要求 5 行のうち 503 三つ · 温めた後はすべて 200（最大 1.6 秒）、多い名前 NC 中央 0.87 秒 · 多い名前 × カテゴリー NX 2.1 秒（最大 2.8 秒）— 検索 SLO（95% ≤ 1 秒）の外。結果キャッシュの回は成功した行 0.04 〜 0.07 秒。原文は本番ノード `~/loadtest/limit-set/run-20261205T233931Z.jsonl`。⚠️ 23:21 のメニュー事前計算の後の計算がその時まで続いていたかは不明（次の行）— N0 の 503 はその影響かもしれない、価格の 503 は三回同じで限界そのもの |
| 2026-12-05 | デプロイ 5 分後の paperback 503 の原因 — フィルターメニューの事前計算 | 要約は `カテゴリー 20 · サブカテゴリー 104 · 遅れ 0 · 0 秒` だが同じ瞬間に「計算キューが満杯」24 行: 事前計算がリクエストと同じ `lookup` を使い、古い（6 時間超）メニューは古い値をすぐ受け取り再計算は裏に積むだけだった — 約 500 個を一度に積んで 64 枠のキューが溢れ（残りは捨てる — 毎時一部だけ更新）、受け付けた計算がスレッド一つでその後続いた。修正: 事前計算は計算が終わるまで一つずつ待つ（`warmEntry`）· 1 秒を超えたメニュー計算は INFO `필터 메뉴 계산 Nms cache= key=` — 次のデプロイ後にその行と検索 503 の時刻を合わせて見る |
| 2026-12-06 | 検索上限を超えた検索 — 503 のエラー画面 → 200「見つけられない」(本番適用済み `9eca2de0367b`) | PostgreSQL 最終の 503(価格帯 19/20 · 名前 0 件の最初の要求)は客にはエラー画面だった。今は照会の時間切れ(5 秒)は 200 · 空 · `searchTimedOut` · `timeoutReason=too_slow`(キャッシュしない)— 画面は「価格の範囲を広げるか、条件を変えてもう一度」。**失敗は隠さない**: 計数器 `catalog_search_timed_out_total{reason}`(起動時 0)· 警報 `CatalogSearchTimedOut`(10 分 10 件、promtool)、k6 の `ok()` は `search_timed_out` と `errors_5xx` に一緒に(毎日の試験の停止判定は以前の 503 と同じ)、`limit-run` は「못찾음」欄 · `compare` では比較不可。503 が 200 になって SLO catalog-search の 5xx から抜けた分はその計数器で見る。ES フォールバック(PostgreSQL)も同じ道。ソケット読み取り上限(死んだ接続 — 取り消しの返事も来ない)はインフラ障害なので 503 のまま(初版 `8edb5e87c` はこれまで 200 にして CI のコンテナ試験三つが失敗 — 修正 `SearchShortTermControllerTest.deadConnectionStays503` · 質問上限の試験二つは 200 · too_slow に) |
| 2026-12-06 | デプロイ `9eca2de0367b`(〜11:05 UTC)後の確認 | ウォームアップ 17 個 · **失敗 0**(前 2) · カテゴリー 2 · 3 + サイズ M **200 · 0.10 · 0.12 秒**(前はカテゴリー 2 が 503 5.1 秒) · 狭い価格帯(カテゴリー 8 · 301 〜 301.99) **200 · searchTimedOut · too_slow · 5.1 秒**(前 503 — 速さはそのまま、価格列 · ES の役目) · 事前計算 `カテゴリー 20 · 下位 104 · 遅れ 0 · 507 秒`(前 0 秒) · キュー溢れ 0 行(前 24) · 下位カテゴリーのメニュー計算 1 〜 2 秒が `필터 메뉴 계산 Nms` で見える · ゲートウェイの流入制限は専用 Redis · HPA なし(平常) |
| 2026-12-09 12:24 UTC | **PG 基準線 v2a — 限界組み合わせ 70 行**(§2-8 ①、同じ `limit-set.tsv` · `limit-run.py run`、本番 `977115546aaa` · 主 DB = DB ノード(docs/114 — バッファ 4GB · 上限 12Gi) · 2 文字断片 **オフ**(`name_ngrams` 空 2,000,250/2,000,250)) — 1 部と比較 | **210 リクエストすべて 200 · 見つけられない 0 · 件数違い 0。** フィルターキー系 K · D · C 36 行の初回中央 0.09 〜 0.12 秒 · p95 ≤ 0.21 秒(1 部 0.12 〜 0.34 · 0.65 秒、C 1.4 秒)。**価格帯 P0 · P1 20 行: 1 部 19 行 5 秒 503 → 20 行すべて最後まで応答**(件数正確) — P0 初回中央 0.56 · 最大 2.0 秒、**P1 中央 1.03 · 最大 3.7 秒**(db2 も同じ — 冷たいキャッシュではなく SKU EXISTS の計算分)。名前: N0 503 3/5 → 0、中央 0.47 · 最大 0.62 秒 / NC 中央 0.87 → 0.44 秒(db2 0.29) / **NX 2.1 → 1.14 秒(最大 2.8 → 1.39 秒)**。結果キャッシュ回 0.04 〜 0.07 秒のまま。読み方: 速くなった分は DB ノード(バッファ · ページキャッシュが表を載せる) — 1 部後のアプリの検索変更(タイムアウト 200 · フィルターメニュー再計算 24 時間 · 0 件判定)は最後まで応答した問い合わせを速くしない(見つけられない 0)。残る SLO(95% ≤ 1 秒)外: **P1 · NX** — ES へ行く理由は「503」から「1 〜 4 秒」に縮んだ。⚠️ 1 部との違い: アプリ版(上の三つ) · 時刻(1 部 23:39 · v2a 12:24 UTC) · 同日の時点復旧訓練の base backup(9GB × 3)が DB ノードのページキャッシュを揺らした可能性。原文 本番ノード `~/loadtest/limit-set/run-20261209T122426Z.jsonl` |
| 2026-12-09 13:09 UTC | 本番の 2 文字断片の充填(`ALLOW_PROD=1 ops/69 ngrams`、§2-8 ② — スイッチは無効のまま) | **空欄 0 / 2,000,250** · 13:21 に 140 万まで · 14:11 には終わっていた。最後まで出た出力(利用者が 12-10 に貼付): id 100 万未満は 250 行だけ(1 秒)、100 万 〜 300 万の 20 束は束(10 万行)ごとに **120 〜 251 秒 · 平均約 170 秒 → 全体で約 57 分**(~14:06 終了)、ops/69 が見る DB ボリュームの余裕 **87G(89%) → 65G(66%)** — 約 22G の大半は同じボリュームのアーカイブ。アーカイブ有効で初の大量充填: WAL 約 13MB/s · アーカイブ圧縮版 5.5MB → **20.7GB**(予想 6 〜 7GB の三倍 — GIN `name_ngrams` の更新) · 失敗 0 · DB ノード使用 8.9 → 32.7GB(余裕 64GB) · pg_wal 1.1 〜 1.6GB。**複製スロットの遅れはずっと ~112MB なのにスタンバイの再生は 36GB · 47 分遅れ** — スロットは「受信」位置なので再生の遅れが見えない: スタンバイの pg_wal 37.5GB(ディスク 9.5 → 47GB、余裕 83GB で持ちこたえた)、終了後の再生は約 8MB/s · 80 分。その間に昇格すればその分を失う。修正: ops/69 は束の前に再生の遅れ(`pg_stat_replication.replay_lsn`)も `NAMES_REPLAY_LAG_GB`(5GB)未満まで待ち、超えたら止まる。**次の大量充填(価格列 — v2c の前)はこのアーカイブが 8 日保管から外れる 12-17 以降に**、さもなくば始める前にボリュームの余裕を見る — 同じ規模をもう一度埋めると余裕は約 43G(45%)に下がり、ops/69 の停止線(6G · 15%)からは遠いがアーカイブ · スタンバイも一緒に増える |
| 2026-12-10 13:31 UTC | **PG v2b — 70 行 + 2 文字 12 行**(§2-8 ③、本番 `977115546aaa` のまま · スイッチ `CATALOG_SEARCH_NAME_NGRAMS` を有効(`411d75041` → `--config-only --restart catalog-service`)した直後 · ⚠️ 12 時台 UTC の枠外) — **失敗 → スイッチを戻した**(`f83c66cb9`) | 対照群 K · D · C は v2a と同じ(初回の中央 0.10 ~ 0.20 秒)。P0 · P1 は db 回だけ見つからず 2 · 3(db2 は 0 — 再起動直後の冷えた分)。**名前の行が悪化: NC は v2a 中央 0.44 秒 · 見つからず 0 → 3 回とも 3/5 が見つからず(中央 5.2 ~ 5.4 秒、db2 も — 冷えたキャッシュではない)**、N0 db 中央 1.32 秒(v2a 0.47)。**2 文字語: BK(韓国語)18/18 · BJ(日本語)8/18 が見つからず** — 2 文字断片が狙った行が閉じなかった。原因の推定: スイッチを有効にすると **2 文字以上のすべての名前検索** に `name_ngrams @> name_bigrams(…)` が付く(`SearchService` `hasBigram`) — よくある英単語も断片 GIN で数十万行を絞り、辞書の 2 文字語は一致する商品が多い(実行計画で確認する)。次: 断片条件は trigram で引けない検索語(3 文字の並びなし)だけに · 2 文字語の多い一致は新しい順の 1 ページで止める → 実習で再現 → 再び有効にして v2b。原文は本番ノード `~/loadtest/limit-set/run-20261210T133140Z.jsonl` |
| 2026-12-11 11:00 · 11:40 UTC | **PG v2b 再実施 — 70 行 + 2 文字 12 行**(§2-8 ③、本番 `a3685368d4bf` — 断片条件は 3 文字の並びがない 2 文字語だけ(`9c44b2866`)。スイッチ無効 ① `run-20261211T110043Z`(ページ 20)→ 有効化(`780f47055` → `--config-only --restart catalog-service`、11:30)→ ③ `run-20261211T114057Z`(**ページ 22** — 最初の ③ `run-20261211T113345Z` はページ 20 のため 70 行が ① の結果キャッシュ(60 分)から返った、2 文字行だけ有効)— **成功 · スイッチは有効のまま** | **2 文字語: 見つからない 36/36 → 0/36**、db 中央 BK 1.09 → 0.40 秒 · BJ 1.57 → 0.37 秒、最大 0.86 秒(① は短い検索語の上限 1 秒で「もっと長く」)。最初の ③(再起動 3 分後)は db 中央 BK 0.77 · BJ 0.52 · 1 秒超 5/24(寝袋 · 緑茶 · 口紅、最大 1.57)。財布 は 0 件が正解(断片条件なしで最後まで数えて 0)。**3 回目 `run-20261211T124129Z`(12:41、ページ 24 — 再起動 70 分後)**: BK db 中央 0.78 · BJ 0.39 · 最大 0.85 秒 · 1 秒超 0 — コールドスタートではない: 同じ語が測定ごとに **0.35 ~ 0.41 秒か 0.74 ~ 0.86 秒** の二つの値に分かれる(백팩 0.33 → 0.75 · 小説 0.23 → 0.75)。同時刻の DB 実行計画(NGRAMS=1)は一覧 0.64 ~ 0.72 秒 · すべて hit(午前と同じ)なのに 小説 は DB 77ms · アプリ 0.75 秒 — アプリの問い合わせが別の計画で走ることがある → **原因確定(12:55 UTC、プリペアドステートメントで同じ問い合わせ): JIT コンパイル** — カスタム計画(検索語を見て一致商品を 9 件と低く見積もり推定コスト 137 万)は `jit_inline` · `jit_optimize` の閾値(500,000)を超えてコンパイル 600 ~ 650ms(並列 3 の合計)が乗り、汎用計画(27 万)はインライン · 最適化を飛ばす — 読んだブロック · 除外行は同じ(13,514 · 4,860)。同じカスタム計画で `jit = off` なら 백팩 515 → 58ms · 小説 426 → 40ms。接続の計画キャッシュがカスタムか汎用かで 0.8 · 0.4 秒に分かれていた。修正: catalog の二つのプールに `connection-init-sql: SET jit = off`(デプロイ後に測り直す)。本番 DB に `pg_stat_statements` はない。**名前の行は 2 回測り直して悪化しなかった**: NC db 中央 0.40 → 0.45 → 0.40 · N0 1.26 → 0.72 → 0.69 · NX 0.58 → 0.58 → 0.57 秒(③ の NC +13% は対照群 D1 +15% と同じ大きさ — ノイズ)、一致商品の重なりはすべて同じ(12-10 の NC 5 秒上限なし)。対照群 K · D · C は同じ(C の「違う」はページ 20 対 22)。P0 · P1 はそのまま(P0 db 見つからない 1 → 2 · P1 1 → 1、P1 db 中央 2.3 → 2.4 秒)— v2c の対象。有効化前の実行計画(`ops/tools/name-search-explain.sh NGRAMS=1`、10:05): 2 文字の先読み 4.2 ~ 9.7 秒 → 16 ~ 57ms · 一覧 0.64 ~ 0.82 秒 |
| 2026-12-11 15:25 UTC | **JIT 無効化デプロイ後 — 70 行 + 2 文字 12 行**(本番 `3ee9598bafd6` — catalog の二つのプールで `SET jit = off`、15:06 デプロイ · 再起動約 20 分後、ページ 26)`run-20261211T152505Z` 対 JIT 有効 `run-20261211T124129Z`(ページ 24)| **2 文字語の 0.8 秒の群れが消えた**: BK 0.75 ~ 0.85 → **0.15 ~ 0.32 秒** · BJ 0.37 ~ 0.78(二つの値)→ 0.17 ~ 0.41 秒、最大 0.85 → 0.41 秒(本棚 · 寝袋 · 緑茶 · 口紅 の 0.3 ~ 0.4 秒は説明できない)。**価格帯 P1 も縮んだ** — 10 行中 7 行(L043 3.96 → 2.38 · L044 2.72 → 1.62 · L045 2.66 → 1.71 · L049 1.96 → 1.21 秒): 推定コストが大きい問い合わせで JIT の分が約 1 秒ずつあった。L031(P0)は 5 秒上限 → 4.26 秒で見つかる、L041(P1)は依然上限 — v2c の対象。⚠️ 対照群 D0 · K1 が 20 ~ 30% 遅かった(0.10 → 0.13 · 0.11 → 0.135 秒)— 閾値未満で JIT と関係ない経路、再起動 20 分後 · 別の時間帯の 1 回なので次の回で見直す。NC +5 ~ 15% · N0 −5 ~ −20% · NX 同じ、名前の一致の重なりは同じ |
| 2026-12-11 ~16:10 ~ 17:40 UTC | 本番の価格範囲の埋め(`ALLOW_PROD=1 ops/69 pricerange` — スイッチは無効のまま、12-17 を待たない: 開始前の DB ノードのボリューム余裕 65.2G · スタンバイ 80.7G)| **空欄 0 · 最低 > 最高 0 · 無作為 2,000 件中 計算と違う 0**(1,900,000 行 + 先に走った一束 100,250)。商品 id は 1 ~ 250 · 1,000,001 ~ 3,000,000 — 前の空き区間は束ごとに 0 秒。一束(10 万行)の WAL 約 1.6GB(行あたり ~16KB)。最後にボリューム余裕 41G(42%)· スタンバイの再生が約 7GB 遅れて束の前で待った(5GB の線、追いつき約 10MB/s)。開始前の `ops/29 check` の「アーカイブ停止」❌ は誤警報(暇 → 埋めの集中に追いつく瞬間 — `.ready` 基準に直した)。スイッチのファイル `k8s-overlays/local/search-price-range.yaml`(kustomization の行はコメント — v2c の時間帯に外す)|
| 2026-12-12 12:18 · 12:51 UTC | **v2c — 価格範囲の列のスイッチを有効化**(`CATALOG_SEARCH_PRICE_RANGE=true`、12:14 ごろ `ops/28 local --config-only --restart catalog-service` · 本番版 `3ee9598bafd6` のまま)70 行 + 2 文字 12 行 — 再起動直後 `run-20261212T121830Z`(ページ 28)· 約 35 分後 `run-20261212T125125Z`(ページ 30)、比較対象 `run-20261211T152505Z` | **成功 · スイッチは有効のまま。** 二回とも 246 リクエストが 200 · 503 0 · 件数違い 0。35 分後の回の最初のリクエスト(db): **P0** 0.6 〜 4.3 秒 → **0.12 〜 0.62 秒**(中央 0.18)· **P1** 1.1 〜 5.1 秒(L041 は上限 — 見つからず)→ **0.18 〜 0.44 秒**(L041 は 0.44 秒で見つかる)· 対照群 K · D は同程度か速い · 名前 NC 0.36 〜 0.58 → 0.26 〜 0.30 秒 · N0 · NX 0.26 〜 0.65 秒 · 2 文字 BK · BJ 0.16 〜 0.50 秒 — **82 行すべて最初のリクエストが 1 秒未満(最大 NX 0.65 秒)**。再起動直後の回は P0 の 5 行が v2b より 0.3 〜 1.0 秒遅かった(最大 3.56 秒 · db2 は 0.54 秒未満)— 新しいインデックスがまだメモリになかったため、35 分後には消えた → **再起動直後の最初のリクエストは判定に使わない**(v2b と同じく約 20 分後)。compare の C の「違う 6」はページの大きさ(26 → 28 · 30)だけの違い — 先頭 26 件は同じ。§2-8 の基準(v2c でも SLO 外が残るときだけ ES)では SLO 外の行は残らなかった。 |
| 2026-12-12 | 12-09 の 2 文字断片充填の再生遅れ · WAL の大きさの事後確認(本番 Prometheus · アーカイブの `pg_waldump --stats=record`、読むだけ) | **警報は鳴っていた** — `pg_standby_replay_lag_bytes` 最大 40.3GB(14:08)· `_seconds` 最大 4,696 秒 ≈ 78 分(15:26)· スロット保持 最大 772MB(13:59)· `configured` 1 · タイマー 271 点欠けなし、`PgStandbyReplayLagging` pending 13:12 → firing 13:22 〜 15:26。作業中はスロットだけを見ていた — スタンバイは時間どおり受け取っており(スロットは小さい)、遅れたのは再生だった。**WAL の 85 〜 93% は全ページイメージ(FPI)** — 13:15 の標本 `Gin/INSERT` 73%(ほぼ FPI)· 13:20 の標本(20 個)`Btree/VACUUM` の FPI 88% · 13:45 の標本 `Gin/INSERT` 47%;「アーカイブ 3 倍 = GIN レコード」という仮説は半分だけ正しい — チェックポイント後の最初の変更の全ページイメージが支配し、それを GIN 挿入と B-tree VACUUM が交互に作った。次の大きな充填の前の候補: `wal_compression`(lz4 · zstd)· チェックポイント間隔。ノードの CPU · ディスク指標は本番にない(node-exporter は textfile だけ、B-106)— 再生が CPU か I/O かは次の充填で測る。 |
| 2026-12-12 13:08 〜 13:49 UTC | **v2c の限界の確認** — ① catalog の再起動(`--restart catalog-service`、110 秒)直後の 82 行 `run-20261212T131140Z`(ページ 32)② 同時負荷 `ops/70 run`(13:39 〜 13:49、毎秒 20 · 10 分、`daily-20261212T133903Z`)③ 本番 SLO の基準線 | ① **アプリの再起動は原因ではない** — 再起動直後でも P0 の最初のリクエスト最大 0.53 秒(12:18 の回の 3.56 秒は新しい価格範囲インデックスを初めて読んだ一回)、82 行の最大 N0 0.83 秒 · db2 ≈ db(残る 0.2 〜 0.8 秒は計算)· 指標でも — `slo:slow:increase1h{slo="catalog-search"}` 13 〜 14 時の区間(この回 + ops/70)**0**。残るリスクは PostgreSQL の再起動 · 昇格 → autoprewarm(docs/93 §0-5 ②)② **合格** — 測定 10,800 件 エラー 0 · p99 全体 33ms(12-05 107ms)· 名前 174ms · フィルタ 35ms · 検索 16ms;温めの最初のリクエスト 1 件がゲートウェイで `connection refused`(1 / 12,004 — `daily_load_error_ratio` 0% は測定区間だけ、docs/93 §0-5 ④)· 珍しい組み合わせの同時負荷は未測定(§0-5 ⑥)③ **判定に使えない** — SLI の 99.7% が HPA 実験、時間平均 93.9% は測定の回の成績表(docs/91 §7-4)。結論: v2c を維持 · 遅延のために ES へ行く理由はない。ops/70 は 12-07 11:57 UTC に Ctrl+Z で止まったまま残った `ops/28 local latest`(イメージ確認の段階 — 適用前、同じ日 12:07 に再実行したデプロイがタグ `prod/20261207-1207-806a80da4f19`)を「デプロイ中」と見て一度スキップした(`runs.jsonl`: `13:35:49Z skipped deploy: ops/28 이 돌고 있다` → 整理後 `13:49:13Z ok · p99 33ms`)— `kill -KILL` で整理。 |
