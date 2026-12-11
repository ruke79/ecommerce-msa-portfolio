#!/usr/bin/env bash
# 名前検索の実行計画 — 検索語ごとにアプリ(SearchService)と同じ SQL · 同じプランナー固定で EXPLAIN (ANALYZE, BUFFERS) を回し
# どの検索語が DB でどれだけかかりディスクをどれだけ読むかを一つの表に (docs/106 §9 — 2026-12-03 名前検索 503 の原因調査)。
#
# アプリと合わせたもの(SearchService — 変わったらこのファイルも):
#   · 条件 — product.search_key(name · name_ko · name_ja) like '%検索語%' escape '!' 三つの OR、削除した商品を除く(nameMatches)
#   · 先読み — 順序なしの limit 1001(NAME_PROBE_LIMIT + 1)、三文字以上なら表走査 · 通常のインデックス走査を切る(BITMAP_ONLY)
#   · 一覧 — 一致が 1000 を超えるときだけ order by product_id desc limit 11、ビットマップ · 表走査を切る(BACKWARD_ONLY — 2026-12-10 9c44b2866
#     から表走査も)。超えなければアプリにも一覧クエリはない
#   · NGRAMS=1 — 2 文字断片スイッチ(CATALOG_SEARCH_NAME_NGRAMS)を有効にしたアプリ: 3 文字の並びがなく 2 文字の並びがある語に
#     name_ngrams @> name_bigrams(search_key(検索語)) を加え、先読みもビットマップ固定(indexableNameTerm)。スイッチを有効にする前に
#     本番の計画を先に見る(docs/111 §3 — v2b の初回はこの条件がありふれた語にも付き、表走査で 5 秒上限)
#   · 文字数は NFKC + 小文字の後に文字 · 数字が続く数(shortNameTerm · hasBigram) — python3(grep の [[:alnum:]] は C ロケールでハングル · 漢字を数えられない)
#   · プランナースイッチは set_config(…, true) — そのトランザクションの中だけ
#
# 使い方(本番ノード — kubectl が本番クラスタを指すとき、リポジトリのルートで):
#   ./ops/tools/name-search-explain.sh                         # 毎日のテストの検索語 200(ops/k6/daily-terms.txt)
#   ./ops/tools/name-search-explain.sh my-terms.txt            # 一行に検索語一つ(# 行 · 空行は無視)
#   TIMEOUT_MS=5000 ./ops/tools/name-search-explain.sh         # クエリごとの上限(既定 15000) — 超えたらその検索語は ⏱ で残し次へ
#   NGRAMS=1 ./ops/tools/name-search-explain.sh terms.txt      # 2 文字断片スイッチを有効にしたアプリの SQL(有効にする前の下見)
#
# 🔒 安全: 読むだけ — セッションが default_transaction_read_only = on(書き込み文は DB が拒否)。それでもクエリを**実際に回す**(EXPLAIN ANALYZE) —
#    検索語ごとに先読み二回(計画 · 数え) + ありふれた語は一覧一回。バックアップ · 整理の時間帯(02:45 〜 05:15 UTC)は拒否する(ops/53 と同じ)。
#    statement_timeout がないと計画が外れた検索語一つが数十秒 DB を握る(SearchService のコメント — 30秒超えの記録)。
#
# 結果: OUT_DIR(既定 /tmp)に name-explain.sql(送った SQL) · .out(psql の原文 — 計画そのまま) · .tsv(表)、画面には遅い順 25行と要約。
#   読み方 — read が大きければその時間はディスク待ち(すぐもう一度回して hit に変わればキャッシュのせい)、二回目も遅ければ原文で
#   先読み = Bitmap Heap Scan · BitmapOr、一覧 = Index Scan Backward かを見る。
#
# 環境変数: TIMEOUT_MS=15000 · NGRAMS=0 · OUT_DIR=/tmp · KUBECTL=kubectl · PG_NS=postgres · PG_DEPLOY=postgres · PG_USER=postgres · DB=productdb
#           UTC_HHMM(テストが差し替える)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TERMS=${1:-$ROOT/ops/k6/daily-terms.txt}
TIMEOUT_MS=${TIMEOUT_MS:-15000}
NGRAMS=${NGRAMS:-0}
OUT_DIR=${OUT_DIR:-/tmp}
KUBECTL=${KUBECTL:-kubectl}
PG_NS=${PG_NS:-postgres} PG_DEPLOY=${PG_DEPLOY:-postgres} PG_USER=${PG_USER:-postgres} DB=${DB:-productdb}
SQL=$OUT_DIR/name-explain.sql OUT=$OUT_DIR/name-explain.out TSV=$OUT_DIR/name-explain.tsv

die() { echo "⛔ $*" >&2; exit 1; }
[[ "$TIMEOUT_MS" =~ ^[1-9][0-9]*$ ]] || die "TIMEOUT_MS は正の整数(ms): [$TIMEOUT_MS]"
[[ "$NGRAMS" =~ ^[01]$ ]] || die "NGRAMS は 0 または 1: [$NGRAMS]"
command -v python3 >/dev/null || die "python3 がない — 検索語の文字数をアプリと同じに数えられない"
[ -r "$TERMS" ] || die "検索語ファイルを読めなかった: $TERMS"
hhmm="${UTC_HHMM:-$(date -u +%H%M)}"
if [ "$((10#$hhmm))" -ge 245 ] && [ "$((10#$hhmm))" -le 515 ]; then
    die "バックアップ · 整理の時間帯(02:45 〜 05:15 UTC — postgres-backup 03:00 · mongo 04:00 · 台帳整理 04:40 〜)だ — 避けてもう一度"
fi

# アプリと同じ条件 — 検索語の ' は SQL リテラルで二つ、! % _ は like のエスケープ(escape '!')
cond() {
    local t=${1//\'/\'\'}; t=${t//!/!!}; t=${t//%/!%}; t=${t//_/!_}
    local lit="product.search_key('$t')"
    echo "p.status <> 'DELETED' and (product.search_key(p.name) like concat('%', $lit, '%') escape '!' or product.search_key(p.name_ko) like concat('%', $lit, '%') escape '!' or product.search_key(p.name_ja) like concat('%', $lit, '%') escape '!')"
}

# 検索語ごとに「続く文字 · 数字の最長」(NFKC + 小文字 — SearchService.longestLetterRun) — タブの後に検索語
letter_runs() {
    python3 -c '
import sys, unicodedata
for line in sys.stdin:
    t = line.rstrip("\n")
    if not t.strip() or t.startswith("#"):
        continue
    k = unicodedata.normalize("NFKC", t).lower().strip()
    run = best = 0
    for ch in k:
        run = run + 1 if ch.isalnum() else 0
        best = max(best, run)
    print(f"{best}\t{t}")
' < "$1"
}

{
    # ON_ERROR_STOP を入れない — タイムアウト一つで残りの検索語を捨てないように(そのトランザクションは commit が rollback で終わる)
    echo 'set default_transaction_read_only = on;'
    echo "set statement_timeout = $TIMEOUT_MS;"
    letter_runs "$TERMS" | while IFS=$'\t' read -r runs term; do
        c=$(cond "$term")
        shown=${term//\'/\'\'}   # psql \echo '…' の中のシングルクォートは二つに(it's · men's — 忘れるとその検索語が表から消える)
        indexable=$(( runs >= 3 ))
        if [ "$NGRAMS" = 1 ] && [ "$runs" = 2 ]; then
            # アプリの name_ngrams_match — 検索語をそのまま search_key に(like エスケープなし、' だけ二つに)
            c="$c and p.name_ngrams @> product.name_bigrams(product.search_key('${term//\'/\'\'}'))"
            indexable=1
        fi
        if [ "$indexable" = 1 ]; then
            probe_cfg="select set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true) \\g /dev/null"
        else
            probe_cfg="select 1 \\g /dev/null"
        fi
        # many は検索語ごとに f に — 先読みがタイムアウトで終わると \gset が回らず前の検索語の値が残る
        cat <<EOF
\\echo '=== $shown'
\\set many f
begin;
$probe_cfg
\\echo '--- probe'
explain (analyze, buffers, timing off) select p.product_id from product.product p where $c limit 1001;
select count(*) > 1000 as many from (select p.product_id from product.product p where $c limit 1001) s \\gset
commit;
\\if :many
begin;
select set_config('enable_bitmapscan','off',true), set_config('enable_seqscan','off',true) \\g /dev/null
\\echo '--- list'
explain (analyze, buffers, timing off) select p.* from product.product p where $c order by p.product_id desc limit 11;
commit;
\\endif
EOF
    done
} > "$SQL"
n_terms=$(grep -c '^\\echo .===' "$SQL" || true)
[ "$n_terms" -gt 0 ] || die "検索語がない: $TERMS"
[ "$NGRAMS" = 1 ] && echo ">>> NGRAMS=1 — 2 文字断片スイッチを有効にしたアプリの SQL(2 文字の語に name_ngrams 条件)"
echo ">>> 検索語 ${n_terms}個 — 一つずつ(DB 読むだけ · クエリごとに上限 ${TIMEOUT_MS}ms)、数分かかります"
# 2>&1 — psql のエラー(タイムアウト)も同じファイルに順に残し、どの検索語 · どのクエリだったかを見分ける
"$KUBECTL" -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -c postgres -- psql -X -q -U "$PG_USER" -d "$DB" < "$SQL" > "$OUT" 2>&1 \
    || die "psql が終われなかった — $OUT の末尾を見る"

awk -v to="$TIMEOUT_MS" '
  function flush() { if (term != "") printf "%-28s %7s %9s %8s %8s %9s %8s %8s %s\n", term, prows, pms, phit, pread, lms, lhit, lread, note }
  /^=== /        { flush(); term=substr($0,5); prows=pms=phit=pread=""; lms="-"; lhit=lread="-"; part=""; note=""; next }
  /^--- probe/   { part="p"; next }
  /^--- list/    { part="l"; next }
  /canceling statement due to statement timeout/ {
    # タイムアウト — かかった時間は上限以上だ。並べ替え · 合計に上限の値で入れ、備考に表示
    if (part=="p" && pms=="") { pms=to; prows="?"; phit=pread="?"; note=note "⏱先読 " }
    else if (part=="l" && lms=="-") { lms=to; lhit=lread="?"; note=note "⏱一覧 " }
    next
  }
  /ERROR:/ && !/current transaction is aborted/ { note=note "ERR "; next }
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
' "$OUT" > "$TSV"

printf "%-28s %7s %9s %8s %8s %9s %8s %8s %s\n" 検索語 一致数 先読ms 先読hit 先読read 一覧ms 一覧hit 一覧read 備考
# 検索語に空白があって列番号がずれる — 数値の列は後ろから数える(最後の数値列 = 一覧read、先読ms はその五つ前)
awk '{ n=NF; while (n>0 && $n !~ /^(-|\?|[0-9.]+)$/) n--; t=$(n-5)+($(n-2)=="-"?0:$(n-2)); print t "\t" $0 }' "$TSV" | sort -rn | head -25 | cut -f2-
awk -v to="$TIMEOUT_MS" -v out="$OUT" '{ n=NF; while (n>0 && $n !~ /^(-|\?|[0-9.]+)$/) n--; t=$(n-5)+($(n-2)=="-"?0:$(n-2)); c++; if (t>1000) a++; if (t>300) b++; s+=t; if (/⏱/) x++; if (/ERR/) e++ }
  END { printf ">>> %d個 · 平均 %.0fms · 300ms 超え %d · 1秒超え %d · タイムアウト(%dms) %d · エラー %d  (原文: %s)\n", c, (c ? s/c : 0), b, a, to, x, e, out }' "$TSV"
