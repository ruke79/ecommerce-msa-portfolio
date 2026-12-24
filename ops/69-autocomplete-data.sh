#!/usr/bin/env bash
# 運用アクション 69 — 自動補完の辞書 · 商品説明を Amazon ESCI から入れる + Trie 専用 Redis (docs/105 §15)
#
# ESCI(Shopping Queries Dataset、Apache-2.0 — github.com/amazon-science/esci-data、parquet は git-lfs)から二つを抽出して入れる。
# 抽出は ops/tools/esci-data.py(外部パッケージなし — parquet_lite)、このスクリプトはクラスター側だけを行う。
#
#   ① 自動補完の辞書 → product.autocomplete_term(catalog V26)。ESCI の実際の検索語のうち **商品名にそのまま含まれるもの**
#      (名前検索が商品を見つけるもの)とカタログの語(名詞 · '形容詞 名詞' · ブランド)。autocomplete-service が 10 分以内に指紋が
#      変わったのを見て Trie · ES の世代を作り直す。
#   ② 商品説明 → product.product.description。カテゴリごとに同じ数(既定 200 万 / 20 = 10 万)を選んだ標本に ESCI の同じ商品種類の
#      実際の説明 · 箇条書き(ブランドはこの商品のブランドに置き換える)、なければ Python が作った説明。バッチごとに一トランザクション。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#   ESCI=~/Documents/esci-data ./ops/69-autocomplete-data.sh prepare   # 標本(カテゴリごとに同じ数) · カテゴリ名を WORK に
#   ./ops/69-autocomplete-data.sh seed          # 辞書を作って(なければ)入れる — catalog · esci 由来だけを置き換える(manual はそのまま)
#   ./ops/69-autocomplete-data.sh describe      # 説明を作って(なければ)バッチで入れる → カタログキャッシュ削除(ops/44、メニューは残す)
#   ./ops/69-autocomplete-data.sh details       # 標本商品のスペック(product_details) · 問答(product_qa)を ESCI と同じ種類の箇条書きで — 再実行しても
#                                               #   その商品の古い行を消して入れる(二重無し)。標本 × 約 10行(ESCI が無ければ構造行 · 生成文のみ)
#   ./ops/69-autocomplete-data.sh names         # 商品名の韓国語 · 日本語の別名(name_ko · name_ja、catalog V27)を全商品に — 語の表
#                                               #   ops/tools/catalog-i18n.tsv で「ブランド 形容詞 名詞 モデル」を訳す(ESCI 不要、docs/105 §16)
#   ./ops/69-autocomplete-data.sh ngrams        # 既存商品の名前 2文字断片(name_ngrams, catalog V29)を埋める — 全部埋めた後に検索スイッチ
#                                               #   CATALOG_SEARCH_NAME_NGRAMS=true(docs/105 §16-1)
#   ./ops/69-autocomplete-data.sh filterkeys-check   # 読み取りのみ — 空欄 · SKU があるのに空配列 · 無作為 2,000個がキー関数と同じか(FILTERKEYS_VERIFY)
#   ./ops/69-autocomplete-data.sh filterkeys    # 既存商品のフィルタキー(filter_keys — 色 · サイズ · 同じ SKU の組, catalog V31)を埋める —
#                                               #   埋め終えたら検索スイッチ CATALOG_SEARCH_FILTER_KEYS=true(docs/106 §9). FILTERKEYS_ALL=1 なら埋めた欄も数え直す
#   ./ops/69-autocomplete-data.sh pricerange-check   # 読むだけ — 価格のあるサイズがあるのに空欄 · 無作為 2,000 件が計算と同じか(PRICERANGE_VERIFY)
#   ./ops/69-autocomplete-data.sh pricerange    # 既存商品の表示価格の範囲(min_price · max_price、catalog V34)を埋める — 埋め終えてから検索スイッチ
#                                               #   CATALOG_SEARCH_PRICE_RANGE=true(docs/85 §8-1)。PRICERANGE_ALL=1 なら埋めた列も計算し直す
#   ./ops/69-autocomplete-data.sh redis-secret  # Trie 専用 Redis のパスワード(autocomplete · ecommerce の二つのネームスペースに同じ値) — 長さだけ出力
#   ./ops/69-autocomplete-data.sh redis-apply   # k8s/90 の autocomplete-redis ブロックだけ apply(-l) → ロールアウト待ち
#   ./ops/69-autocomplete-data.sh status        # 辞書の行数(由来別) · 説明が ESCI の商品数 · Redis · 世代
#
# 環境変数(既定値):
#   ESCI=~/Documents/esci-data   WORK=~/esci-work   TOTAL=2000000(説明の標本数)   BATCH_IDS=500000(一トランザクションの id 幅)
#   PG_NS=postgres PG_DEPLOY=postgres PG_CONTAINER=postgres PG_SUPERUSER=postgres PG_DB=productdb
#   ALLOW_PROD=1  実習(server-node ノード)でないクラスターでも — 本番は客の少ない時間、デプロイ前のバックアップの後(説明は数 GB の WAL)
#   NAMES_BATCH_IDS=100000 · NAMES_MIN_FREE_GB=10 · NAMES_STOP_FREE_GB=6 · NAMES_STOP_FREE_PCT=15   names のバッチ幅 · 開始時の空き · 停止する空き（DB ボリューム — GB と %）
#   NAMES_VACUUM_EVERY=5   names が変わった束いくつごとに VACUUM するか(VACUUM は全インデックスを最後まで走査する — 本番 200万で束一つ約 10分の大半;
#                          2026-12-03 実習 1,000万 · 200万行: 1 → 47分 · 5 → 31分)
#   NAMES_SLOT_LAG_GB=3 · NAMES_SLOT_LAG_WAIT_S=600   束の前でレプリケーションスロット(スタンバイ)の遅れがこれ未満になるまで待つ · 超えれば止まる
#   NAMES_REPLAY_LAG_GB=5   同じ箇所でスタンバイの再生遅れ(pg_stat_replication.replay_lsn)も — スロットは「受け取った」位置なので再生の遅れが見えない
#   ROTATE=1      redis-secret が既存のパスワードを変える(変えたら autocomplete-redis · autocomplete-service を再起動)
#   FORCE=1       バックアップ時間帯(02:45 ~ 05:15 UTC)でも
#
# 🔒 パスワードは出力しない(長さだけ) · コマンドラインに載せない(ファイルで kubectl に)。🔴 本番 DB に書くのはユーザーが行う(ALLOW_PROD=1)。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-${ACTION:-status}}"
ESCI="${ESCI:-$HOME/Documents/esci-data}"
WORK="${WORK:-$HOME/esci-work}"
TOTAL="${TOTAL:-2000000}"
BATCH_IDS="${BATCH_IDS:-500000}"
NAMES_BATCH_IDS="${NAMES_BATCH_IDS:-100000}"   # names のバッチ — バッチごとに VACUUM して死んだ行の領域を次のバッチが再利用する
NAMES_MIN_FREE_GB="${NAMES_MIN_FREE_GB:-10}"   # names を始める DB ボリュームの余裕(GB)
NAMES_STOP_FREE_GB="${NAMES_STOP_FREE_GB:-6}"  # バッチの間にこれを下回ると止まる（再実行すると続きから）
NAMES_VACUUM_EVERY="${NAMES_VACUUM_EVERY:-5}"  # 変わった束いくつごとに VACUUM するか(1 = 束ごと) — 最後には必ず一回. ディスクが厳しければ 1
NAMES_STOP_FREE_PCT="${NAMES_STOP_FREE_PCT:-15}" # 空き率（%）がこれを下回っても止まる — kubelet はノードディスクの割合（k3s 既定 nodefs 5% · イメージ GC 85%）で退去させる
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_CONTAINER="${PG_CONTAINER:-postgres}"
PG_SUPERUSER="${PG_SUPERUSER:-postgres}"
PG_DB="${PG_DB:-productdb}"
ALLOW_PROD="${ALLOW_PROD:-0}"
ROTATE="${ROTATE:-0}"
FORCE="${FORCE:-0}"
AC_NS=autocomplete
APP_NS=ecommerce
SECRET=autocomplete-redis-auth
PER_CATEGORY_MAX=$(( TOTAL / 19 + 1 ))   # 最小のカテゴリが足りなければ残りが多めに出す — 余裕をもって抽出し、ツールが正確に TOTAL に合わせる

pass=0; fail=0
ok()   { echo "  ✅ $1"; pass=$((pass+1)); }
bad()  { echo "  ❌ $1"; fail=$((fail+1)); }
info() { echo "  ℹ️  $1"; }
die()  { echo "ERROR: $1" >&2; exit 1; }

command -v kubectl >/dev/null || die "kubectl が必要です"
psql_in() { kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- \
                psql -U "$PG_SUPERUSER" -d "$PG_DB" -At -v ON_ERROR_STOP=1 "$@"; }
# 一文だけ — 標準入力を渡さない(-i なし)。上の psql_in は COPY のように入力を流すときだけ。
q() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- \
          psql -U "$PG_SUPERUSER" -d "$PG_DB" -At -v ON_ERROR_STOP=1 -c "$1"; }

lab_or_allowed() {
    [ "$ALLOW_PROD" = "1" ] && return 0
    kubectl get nodes -o name 2>/dev/null | grep -q 'server-node' \
        || die "実習クラスタ(server-node)ではありません — 本番で行うなら ALLOW_PROD=1(客の少ない時間、デプロイ前バックアップの後)"
}

outside_backup_window() {
    [ "$FORCE" = "1" ] && return 0
    # BACKUP_WINDOW_NOW(HHMM, UTC) は試験用 — 時刻で試験の結果が変わらないように(2026-12-02 03時 UTC に names 試験が窓拒否で失敗)
    local hm; hm=$((10#${BACKUP_WINDOW_NOW:-$(date -u +%H%M)}))
    if [ "$hm" -ge 245 ] && [ "$hm" -lt 515 ]; then
        die "バックアップ窓(02:45 ~ 05:15 UTC)です — 終わった後に(FORCE=1 なら無視)"
    fi
}

tool() { python3 -I "$ROOT/ops/tools/esci-data.py" "$@"; }
tool_i18n() { python3 -I "$ROOT/ops/tools/catalog-i18n.py" "$@"; }

need_esci() {
    local f="$ESCI/shopping_queries_dataset/shopping_queries_dataset_products.parquet"
    [ -f "$f" ] || die "ESCI がありません: $f (ESCI=<esci-data のパス>)"
    [ "$(head -c 4 "$f")" = "PAR1" ] || die "$f は git-lfs ポインタです — 'git lfs pull' で実際の parquet を取得する(約 1.1GB)"
}

# ── prepare ─────────────────────────────────────────────────────────────
prepare() {
    echo "════ 標本 · カテゴリ ($PG_NS/$PG_DEPLOY → $WORK) ════"
    lab_or_allowed
    mkdir -p "$WORK"
    # カテゴリごとに同じ順序のハッシュで選ぶ — 同じ DB ならやり直しても同じ標本(乗算ハッシュ · 商品 id)
    q "\copy (SELECT product_id, category_id, name, brand FROM (SELECT product_id, category_id, name, brand,
              row_number() OVER (PARTITION BY category_id ORDER BY (product_id * 2654435761) % 4294967296) rn
              FROM product.product WHERE status <> 'DELETED' AND NOT synthetic) t WHERE rn <= $PER_CATEGORY_MAX ORDER BY category_id, rn) TO STDOUT" \
        > "$WORK/sample.tsv" || die "標本を抽出できませんでした"
    q "SELECT category_id || '|' || category_name FROM product.category ORDER BY 1" > "$WORK/categories.tsv"
    ok "標本 $(wc -l < "$WORK/sample.tsv") 行 · カテゴリ $(wc -l < "$WORK/categories.tsv") 個"
}

# ── seed ────────────────────────────────────────────────────────────────
seed() {
    echo "════ 自動補完辞書 → product.autocomplete_term ════"
    lab_or_allowed
    [ "$(q "SELECT to_regclass('product.autocomplete_term') IS NOT NULL")" = "t" ] \
        || die "product.autocomplete_term がありません — catalog V26 を含むイメージを先にデプロイする"
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'autocomplete_term' AND column_name = 'reading'")" = "1" ] \
        || die "product.autocomplete_term.reading がありません — catalog V27 を含むイメージを先にデプロイする(docs/105 §16)"
    # ツール · 語の表が辞書ファイルより新しければ作り直す(日本語の ESCI 検索語は語の表の日本語別名に含まれていないと残らない)
    local f
    for f in "$ROOT/ops/tools/esci-data.py" "$ROOT/ops/tools/catalog-i18n.py" "$ROOT/ops/tools/catalog-i18n.tsv"; do
        [ -s "$WORK/seed.tsv" ] && [ "$f" -nt "$WORK/seed.tsv" ] || continue
        if [ -f "$ESCI/shopping_queries_dataset/shopping_queries_dataset_examples.parquet" ]; then
            info "$(basename "$f") が変わったので辞書ファイルを作り直す"; rm -f "$WORK/seed.tsv"; break
        fi
        info "$(basename "$f") が変わったが ESCI がないので古い辞書ファイルを使う — 日本語 ESCI の検索語は抜ける(ESCI=<パス> でもう一度)"; break
    done
    if [ ! -s "$WORK/seed.tsv" ]; then
        need_esci
        [ -s "$WORK/sample.tsv" ] || prepare
        tool seed --esci "$ESCI" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" --out "$WORK/seed.tsv"
    fi
    # 韓国語 · 日本語(name_ko · name_ja の語 — 日本語は読みとともに)。標本があれば英語と同じ重み
    if [ -s "$WORK/sample.tsv" ]; then
        tool_i18n terms --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" --out "$WORK/seed-i18n.tsv"
    else
        tool_i18n terms --out "$WORK/seed-i18n.tsv"
    fi
    local n; n="$(wc -l < "$WORK/seed.tsv")"
    [ "$n" -gt 0 ] || die "辞書が空です"
    n=$(( n + $(wc -l < "$WORK/seed-i18n.tsv") ))
    # 一トランザクション: 受け取った行で置き換え、catalog · esci 由来で今回ない行は消す(manual · search-log には触れない)
    {
        echo "BEGIN;"
        echo "CREATE TEMP TABLE s (term varchar(100), locale varchar(8), weight integer, source varchar(16), reading varchar(100)) ON COMMIT DROP;"
        echo "COPY s (term, locale, weight, source) FROM STDIN;"
        cat "$WORK/seed.tsv"
        echo '\.'
        echo "COPY s (term, locale, weight, source, reading) FROM STDIN;"
        cat "$WORK/seed-i18n.tsv"
        echo '\.'
        echo "DELETE FROM product.autocomplete_term t WHERE t.source IN ('catalog', 'esci')
                AND NOT EXISTS (SELECT 1 FROM s WHERE s.term = t.term AND s.locale = t.locale);"
        echo "INSERT INTO product.autocomplete_term(term, locale, weight, source, reading)
                SELECT DISTINCT ON (term, locale) term, locale, weight, source, reading FROM s ORDER BY term, locale, weight DESC
              ON CONFLICT (term, locale) DO UPDATE SET weight = EXCLUDED.weight, source = EXCLUDED.source, reading = EXCLUDED.reading,
                updated_at = now()
                WHERE product.autocomplete_term.source <> 'manual';"
        echo "COMMIT;"
    } | psql_in >/dev/null || die "辞書を入れられませんでした(トランザクション — 変更なし)"
    ok "辞書 $n 行 → $(q "SELECT string_agg(source || ' ' || c, ' · ' ORDER BY source) FROM (SELECT source, count(*) c FROM product.autocomplete_term GROUP BY 1) x")"
    info "autocomplete-service が 10 分以内に指紋の変化を見て作り直す(バックアップ窓の外) — すぐ見るならその Pod を再起動"
}

# ── describe ────────────────────────────────────────────────────────────
describe() {
    echo "════ 商品説明 → product.product.description (標本 $TOTAL) ════"
    lab_or_allowed
    outside_backup_window
    if [ ! -s "$WORK/desc.tsv" ]; then
        need_esci
        [ -s "$WORK/sample.tsv" ] || prepare
        tool describe --esci "$ESCI" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" \
            --total "$TOTAL" --out "$WORK/desc.tsv"
    fi
    local n; n="$(wc -l < "$WORK/desc.tsv")"
    info "説明 $n 行 — 待機テーブルに載せる"
    q "DROP TABLE IF EXISTS product.esci_description_stage;
       CREATE UNLOGGED TABLE product.esci_description_stage (product_id bigint PRIMARY KEY, description varchar(1000) NOT NULL)" >/dev/null
    { echo "COPY product.esci_description_stage FROM STDIN;"; cat "$WORK/desc.tsv"; echo '\.'; } | psql_in >/dev/null \
        || die "待機テーブルに載せられませんでした"
    local lo hi max done_rows=0 r
    lo="$(q "SELECT min(product_id) FROM product.esci_description_stage")"
    max="$(q "SELECT max(product_id) FROM product.esci_description_stage")"
    # id の幅ごとに一トランザクション — 長いトランザクション一つで表全体をロックしない。途切れてもやり直せば同じ値で上書きするだけ(冪等)
    while [ "$lo" -le "$max" ]; do
        hi=$(( lo + BATCH_IDS - 1 ))
        r="$(q "WITH u AS (UPDATE product.product p SET description = s.description FROM product.esci_description_stage s
                 WHERE s.product_id = p.product_id AND s.product_id BETWEEN $lo AND $hi
                   AND p.description IS DISTINCT FROM s.description RETURNING 1) SELECT count(*) FROM u")" \
            || die "バッチ $lo ~ $hi 失敗 — 再実行すれば続きから(同じ値は飛ばす)"
        done_rows=$(( done_rows + r ))
        printf '  … id %s ~ %s : %s 行 (累計 %s)\n' "$lo" "$hi" "$r" "$done_rows"
        lo=$(( hi + 1 ))
    done
    q "DROP TABLE product.esci_description_stage" >/dev/null
    ok "説明 $done_rows 行を変更(同じ値は飛ばした)"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    if KEEP_FACETS=1 "$ROOT/ops/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1; then
        ok "カタログキャッシュを空にした(フィルタメニューは残す — ops/44 KEEP_FACETS=1)"
    else
        bad "キャッシュを空にできませんでした — KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache"
    fi
    info "ES 商品インデックスの説明は次の再インデックスで変わる(名前検索 · 自動補完は説明を使わない)"
}

# ── details ─────────────────────────────────────────────────────────────
# 標本商品(prepare の sample.tsv — カテゴリごとに同数, TOTAL)のスペック(product_details) · Q&A(product_qa)を ESCI と同種の箇条書きで
# (esci-data.py details). 待機表(UNLOGGED) → id 幅ごとに一トランザクション: その標本商品の古いスペック · Q&A を消して新しいものを入れる(再実行しても
# 二重にならない) → ANALYZE → キャッシュ消去. id は identity 列が作る(シーケンス補正不要). 行数 = 標本 × 約 10(200万なら約 2,000万 ·
# 数 GB · WAL も — 本番はユーザーが: ディスク · デプロイ前バックアップ · バックアップ窓の外 · ALLOW_PROD=1).
details() {
    echo "════ 商品スペック · Q&A → product.product_details · product_qa (標本 $TOTAL) ════"
    lab_or_allowed
    outside_backup_window
    if [ ! -s "$WORK/details.tsv" ]; then
        [ -s "$WORK/sample.tsv" ] || prepare
        local esci_arg=()
        if [ -f "$ESCI/shopping_queries_dataset/shopping_queries_dataset_products.parquet" ]; then
            esci_arg=(--esci "$ESCI")
        else
            info "ESCI がない($ESCI) — 構造行 · 生成文のみ(ESCI=<パス> で作り直すなら $WORK/details.tsv を消す)"
        fi
        tool details "${esci_arg[@]}" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" \
            --total "$TOTAL" --out "$WORK/details.tsv" --qa-out "$WORK/qa.tsv"
    fi
    start_guard
    info "スペック $(wc -l < "$WORK/details.tsv") 行 · Q&A $(wc -l < "$WORK/qa.tsv") 行 — 待機テーブルに載せる"
    q "DROP TABLE IF EXISTS product.esci_details_stage, product.esci_qa_stage;
       CREATE UNLOGGED TABLE product.esci_details_stage (product_id bigint NOT NULL, name varchar(255) NOT NULL, value varchar(255) NOT NULL);
       CREATE UNLOGGED TABLE product.esci_qa_stage (product_id bigint NOT NULL, question varchar(255) NOT NULL, answer varchar(255) NOT NULL)" >/dev/null
    { echo "COPY product.esci_details_stage FROM STDIN;"; cat "$WORK/details.tsv"; echo '\.';
      echo "COPY product.esci_qa_stage FROM STDIN;"; cat "$WORK/qa.tsv"; echo '\.'; } | psql_in >/dev/null \
        || die "待機テーブルに載せられませんでした"
    q "CREATE INDEX ON product.esci_details_stage (product_id); CREATE INDEX ON product.esci_qa_stage (product_id)" >/dev/null
    local lo max inserted
    lo="$(q "SELECT coalesce(min(product_id), 0) FROM product.esci_details_stage")"
    max="$(q "SELECT coalesce(max(product_id), -1) FROM product.esci_details_stage")"
    # 一文(データを変える CTE 四つ) = 一トランザクション — その束の標本商品だけ消して入れる(管理者が入れた他の商品のスペックはそのまま)
    # フィルタキーのトリガー(V31 · V32)はこの文で切る(set_config … true — このトランザクションのみ) — 商品ごとに詳細行の数だけ商品を書き直すことになる.
    # キーは下で束ごとに一回数え直す.
    batch_update "$lo" "$max" "WITH off AS (SELECT set_config('product.filter_keys_trigger', 'off', true) AS v),
             ids AS (SELECT DISTINCT product_id FROM product.esci_details_stage, off WHERE product_id BETWEEN :lo AND :hi),
             dd AS (DELETE FROM product.product_details d USING ids WHERE d.product_id = ids.product_id RETURNING 1),
             qd AS (DELETE FROM product.product_qa q USING ids WHERE q.product_id = ids.product_id RETURNING 1),
             di AS (INSERT INTO product.product_details (product_id, name, value, createdAt, version)
                    SELECT product_id, name, value, now(), 0 FROM product.esci_details_stage WHERE product_id BETWEEN :lo AND :hi RETURNING 1),
             qi AS (INSERT INTO product.product_qa (product_id, question, answer, createdAt, version)
                    SELECT product_id, question, answer, now(), 0 FROM product.esci_qa_stage WHERE product_id BETWEEN :lo AND :hi RETURNING 1)
             SELECT (SELECT count(*) FROM di) + (SELECT count(*) FROM qi)" "product.product_details, product.product_qa"
    if [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'filter_keys'")" = "1" ]; then
        # 既に埋めたキー(空欄は ops/69 filterkeys が)のみ — 変わった詳細を反映.
        inserted=$BATCH_DONE; BATCH_DONE=0
        batch_update "$lo" "$max" "WITH u AS (UPDATE product.product p SET filter_keys = product.product_filter_keys(p.product_id)
                     WHERE p.product_id IN (SELECT DISTINCT product_id FROM product.esci_details_stage WHERE product_id BETWEEN :lo AND :hi)
                       AND p.filter_keys IS NOT NULL RETURNING 1) SELECT count(*) FROM u"
        info "フィルタキー数え直し $BATCH_DONE 商品"
        BATCH_DONE=$inserted
    fi
    q "DROP TABLE product.esci_details_stage, product.esci_qa_stage" >/dev/null
    q "ANALYZE product.product_details, product.product_qa" >/dev/null && info "ANALYZE product_details · product_qa"
    ok "スペック · Q&A $BATCH_DONE 行投入 — スペックのある商品 $(q "SELECT count(DISTINCT product_id) FROM product.product_details") · Q&A $(q "SELECT count(*) FROM product.product_qa")"
    if KEEP_FACETS=1 "$ROOT/ops/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1; then
        ok "カタログキャッシュ消去(商品詳細 · 検索 — フィルタメニューは残す: Style · Material メニューは次の更新(最大 6時間) または ops/44 flush-cache)"
    else
        bad "キャッシュを空にできませんでした — KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache"
    fi
}

# ── names ───────────────────────────────────────────────────────────────
# すべての生きている商品の名前を語の表で訳して name_ko · name_ja に(catalog V27 — インデックス含む)。標本ではなく全部 — 200 万なら
# エクスポート約 150MB · 別名ファイル約 200MB(WORK、終われば消す)、バッチ UPDATE の WAL は数 GB(説明と同じ — デプロイ前のバックアップの後 · 客の少ない時間)。
# 読めなかった名前はそのまま NULL。再実行すると同じ値は飛ばす(冪等)。
# 🐛 2026-12-02 実習(1,000 万): 50 万行のバッチを VACUUM なしで続けて置き換えると表 · GIN が膨らみ続け(死んだ行 + 新しいインデックス項目)WAL アーカイブ(PITR)まで
#   溜まって DB ノードのディスクが 92% → kubelet が PostgreSQL Pod を追い出した(disk-pressure — 新しい Pod も起動できない)。今はバッチは 10 万 · バッチごとに VACUUM
#   (死んだ行の領域を次のバッチが再利用する) · 開始前とバッチごとに DB ボリュームの余裕を見る(足りなければ止まる — 再実行で続きから)。
db_free_gb() {   # PGDATA があるファイルシステムの『空きGB 空き%』（切り捨て）— local-path ならノードのディスク
    kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- sh -c 'df -Pk "${PGDATA:-/var/lib/postgresql/data}" | awk "NR==2 {print int(\$4/1048576), int(\$4*100/\$2)}"'
}
# 🐛 2026-12-02 実習 2 回目: GB（6G）だけを見ていた — 160G のノードで空き 12G（7%）のとき kubelet が先に PostgreSQL を退去させた（PITR アーカイブ 55G）。
#    ノードの退去ラインは割合なので、ディスクが大きいほど GB の線は遅れる — 両方を見る。

# id 幅(NAMES_BATCH_IDS)ごとに一トランザクションで UPDATE(SQL の :lo · :hi を差し替える — 'SELECT count(*)' で変えた行数を返す必要がある) ·
# 束ごとに DB ボリュームの空きを見て足りなければ止まる · 変わった束 NAMES_VACUUM_EVERY 個ごとに VACUUM, 余れば最後に一回. 変えた行数は BATCH_DONE.
# 途切れたり止まった後に再実行すると既に変わった行は SQL の条件が飛ばす(names · ngrams が共用する).
# レプリケーションスロットが追いつくか — 束 UPDATE の WAL がスタンバイ(本番 standby_oci2 · max_slot_wal_keep_size 10GB)より速いとスロットの遅れが
# その上限を超えた瞬間スロットが無効(lost)になりスタンバイは作り直しになる(docs/111 §1-5 — フィルタキー埋めは商品一行に WAL 約 16KB,
# 本番 200万なら約 30GB). 束の前で最も遅れたスロットが NAMES_SLOT_LAG_GB 未満になるまで待ち(NAMES_SLOT_LAG_WAIT_S まで),
# それでも超えれば止まる(再実行すると続きから). スロットがなければ(実習 · スタンバイなし) 0.
NAMES_SLOT_LAG_GB="${NAMES_SLOT_LAG_GB:-3}"
NAMES_SLOT_LAG_WAIT_S="${NAMES_SLOT_LAG_WAIT_S:-600}"
# 再生遅れ — スロットはスタンバイが「受け取った」位置なので受け取るだけで再生が遅れるのは見えない. 🐛 2026-12-09 本番 ngrams: スロットの遅れは
# ずっと ~112MB なのにスタンバイの再生は 36GB(47分) 遅れてスタンバイの pg_wal が 37.5GB(ディスク 9.5 → 47GB — 空き 83GB で持ちこたえた), 終了後の再生約
# 8MB/s で 80分. 再生が遅れている間にスタンバイを昇格するとその分を失う. 束の前で再生遅れも NAMES_REPLAY_LAG_GB 未満になるまで待つ.
NAMES_REPLAY_LAG_GB="${NAMES_REPLAY_LAG_GB:-5}"
slot_lag_mb() {
    local v; v="$(q "SELECT coalesce(max(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) / 1048576, 0)::bigint FROM pg_replication_slots WHERE restart_lsn IS NOT NULL")" || return 1
    echo "${v:-0}"
}
replay_lag_mb() {   # スタンバイがなければ(実習) 0
    local v; v="$(q "SELECT coalesce(max(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)) / 1048576, 0)::bigint FROM pg_stat_replication WHERE replay_lsn IS NOT NULL")" || return 1
    echo "${v:-0}"
}
wait_for_slots() {
    local lo="$1" lag rlag waited=0
    while :; do
        lag="$(slot_lag_mb)" || die "レプリケーションスロットの遅れを測れなかった — 再実行すると続きから"
        rlag="$(replay_lag_mb)" || die "スタンバイの再生遅れを測れなかった — 再実行すると続きから"
        [ "$lag" -lt $(( NAMES_SLOT_LAG_GB * 1024 )) ] && [ "$rlag" -lt $(( NAMES_REPLAY_LAG_GB * 1024 )) ] && return 0
        if [ "$waited" -ge "$NAMES_SLOT_LAG_WAIT_S" ]; then
            [ "$lag" -lt $(( NAMES_SLOT_LAG_GB * 1024 )) ] \
                || die "レプリケーションスロットが ${lag}MB 遅れ ≥ ${NAMES_SLOT_LAG_GB}GB が ${NAMES_SLOT_LAG_WAIT_S}秒 — 止まる(id $lo から残り). スタンバイの状態(ops/65 check)を見て再実行すると続きから"
            die "スタンバイの再生が ${rlag}MB 遅れ ≥ ${NAMES_REPLAY_LAG_GB}GB が ${NAMES_SLOT_LAG_WAIT_S}秒 — 止まる(id $lo から残り). 受け取った WAL がスタンバイのディスクに溜まり, その間に昇格するとその分を失う — ops/65 check の replay_lag が減ったら再実行すると続きから"
        fi
        info "レプリケーションスロット ${lag}MB · スタンバイ再生 ${rlag}MB 遅れ — 追いつくまで待つ(${waited}秒)"
        sleep 10; waited=$(( waited + 10 ))
    done
}

BATCH_DONE=0
batch_update() {
    local lo="$1" max="$2" sql="$3" vac="${4:-product.product}" hi r changed=0 t0 free pct stmt
    while [ "$lo" -le "$max" ]; do
        wait_for_slots "$lo"
        read -r free pct <<<"$(db_free_gb)" || die "DB ボリュームの空きを測れませんでした(df) — 再実行すれば続きから"
        { [ "$free" -ge "$NAMES_STOP_FREE_GB" ] && [ "${pct:-0}" -ge "$NAMES_STOP_FREE_PCT" ]; } \
            || die "DB ボリュームの空き ${free}G(${pct}%) < ${NAMES_STOP_FREE_GB}G · ${NAMES_STOP_FREE_PCT}% — 止まる(id $lo から残り)。ディスクを増やすか WAL アーカイブを整理した後に再実行すれば続きから"
        hi=$(( lo + NAMES_BATCH_IDS - 1 ))
        t0=$SECONDS
        stmt="${sql//:lo/$lo}"
        r="$(q "${stmt//:hi/$hi}")" \
            || die "バッチ $lo ~ $hi 失敗 — 再実行すれば続きから(同じ値は飛ばす)"
        BATCH_DONE=$(( BATCH_DONE + r ))
        # PARALLEL 0 — 並列 VACUUM はインデックスごとにワーカーが /dev/shm を使うが postgres ポッドの /dev/shm は 64MB(マウントなし)なので
        # 'could not resize shared memory segment … No space left on device' で失敗する(2026-12-02 本番 names — 実習は通った).
        # VACUUM は変わった束 NAMES_VACUUM_EVERY 個ごと — その間の死んだ行は次の VACUUM まで残る(空きの点検は束ごとにそのまま)
        [ "$r" -gt 0 ] && changed=$(( changed + 1 ))
        if [ "$r" -gt 0 ] && [ $(( changed % NAMES_VACUUM_EVERY )) -eq 0 ]; then
            q "VACUUM (PARALLEL 0) $vac" >/dev/null || die "VACUUM 失敗 — 再実行すると続きから"
        fi
        printf '  … id %s ~ %s : %s 行 (累計 %s · 空き %sG %s%% · %ss)\n' "$lo" "$hi" "$r" "$BATCH_DONE" "$free" "$pct" "$(( SECONDS - t0 ))"
        lo=$(( hi + 1 ))
    done
    if [ $(( changed % NAMES_VACUUM_EVERY )) -ne 0 ]; then   # 最後の VACUUM の後に変わった束が残っている
        q "VACUUM (PARALLEL 0) $vac" >/dev/null || die "最後の VACUUM 失敗 — 変えた行は入った, 手で VACUUM (PARALLEL 0) $vac"
    fi
}

# 束 UPDATE を始めてよいか — DB ボリュームの空き(GB · %) · PITR 案内 · NAMES_VACUUM_EVERY の値(names · ngrams が共用する).
start_guard() {
    local free pct; read -r free pct <<<"$(db_free_gb)" || die "DB ボリュームの空きを測れませんでした(df)"
    [ -n "$pct" ] || die "DB ボリュームの空きを測れませんでした(df)"
    { [ "$free" -ge "$NAMES_MIN_FREE_GB" ] && [ "$pct" -ge "$NAMES_STOP_FREE_PCT" ]; } || [ "$FORCE" = "1" ] \
        || die "DB ボリュームの空き ${free}G(${pct}%) < ${NAMES_MIN_FREE_GB}G · ${NAMES_STOP_FREE_PCT}% — バッチ UPDATE の WAL · 死んだ行がディスクを埋めると kubelet が PostgreSQL を退去させる(ディスクを増やすか NAMES_MIN_FREE_GB)"
    [ "$(q "SHOW archive_mode")" = "on" ] && info "WAL アーカイブ(PITR)が有効 — 変えた行の分だけアーカイブも増える(整理 CronJob · ボリュームの空きを見る)"
    [[ "$NAMES_VACUUM_EVERY" =~ ^[1-9][0-9]*$ ]] || die "NAMES_VACUUM_EVERY は 1 以上の整数 — 受け取った値: $NAMES_VACUUM_EVERY"
    info "DB ボリュームの空き ${free}G(${pct}%) — 束 ${NAMES_BATCH_IDS} · 変わった束 ${NAMES_VACUUM_EVERY}個ごとに VACUUM · ${NAMES_STOP_FREE_GB}G か ${NAMES_STOP_FREE_PCT}% 未満なら止まる"
}

# 既存商品の 2文字片配列(catalog V29 name_ngrams)を埋める — 新商品 · 名前 · 別名が変わった商品はトリガーが埋める. 空欄(NULL)だけ変える
# (再実行すると続きから). 埋め終えてから検索スイッチを入れる — 先に入れると空欄の商品が名前検索から漏れる(docs/105 §16-1).
ngrams() {
    echo "════ 商品名 2文字片 → product.product.name_ngrams ════"
    lab_or_allowed
    outside_backup_window
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'name_ngrams'")" = "1" ] \
        || die "product.product.name_ngrams がない — catalog V29 を含むイメージを先にデプロイする(docs/105 §16-1)"
    start_guard
    local lo max left
    lo="$(q "SELECT coalesce(min(product_id), 0) FROM product.product WHERE name_ngrams IS NULL")"
    max="$(q "SELECT coalesce(max(product_id), -1) FROM product.product WHERE name_ngrams IS NULL")"
    batch_update "$lo" "$max" "WITH u AS (UPDATE product.product SET name_ngrams = product.product_name_ngrams(name, name_ko, name_ja)
                 WHERE product_id BETWEEN :lo AND :hi AND name_ngrams IS NULL RETURNING 1) SELECT count(*) FROM u"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    left="$(q "SELECT count(*) FROM product.product WHERE status <> 'DELETED' AND name_ngrams IS NULL")"
    if [ "$left" = "0" ]; then
        ok "片 $BATCH_DONE 行埋めた — 空欄 0. 検索スイッチ: ConfigMap CATALOG_SEARCH_NAME_NGRAMS=\"true\" → ops/28 --config-only --restart catalog-service"
    else
        bad "片 $BATCH_DONE 行埋めた — まだ空欄 $left (スイッチを入れない — 再実行すると続きから)"
        exit 1
    fi
}

# 既存商品のフィルタキー(catalog V31 filter_keys)を埋める — SKU · サイズが変わった商品はトリガーが埋める. 空欄(NULL)だけ変える(再実行すると続きから,
# FILTERKEYS_ALL=1 なら全部やり直し — 色名を変えた後). 束の中で一文(商品ごとに関数を呼ばず SKU · サイズを一度に集めて). 埋め終えたら検索スイッチ.
filterkeys() {
    echo "════ 色 · サイズのフィルタキー → product.product.filter_keys ════"
    lab_or_allowed
    outside_backup_window
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'filter_keys'")" = "1" ] \
        || die "product.product.filter_keys がない — catalog V31 を含むイメージを先にデプロイする(docs/106 §9)"
    start_guard
    local lo max left only="AND p.filter_keys IS NULL" only_min="WHERE filter_keys IS NULL"
    if [ "${FILTERKEYS_ALL:-0}" = "1" ]; then only=""; only_min=""; info "FILTERKEYS_ALL=1 — 埋めた欄も数え直す"; fi
    lo="$(q "SELECT coalesce(min(product_id), 0) FROM product.product $only_min")"
    max="$(q "SELECT coalesce(max(product_id), -1) FROM product.product $only_min")"
    # キーは product.product_filter_keys(V31 · V32)と同じ — 商品ごとに関数を呼ばず束の SKU · サイズ · 詳細を一度に集める
    batch_update "$lo" "$max" "WITH k AS (SELECT product_id, array_agg(DISTINCT key ORDER BY key) AS keys FROM (
                   SELECT s.product_id, x.key
                   FROM product.product_sku s
                   LEFT JOIN product.product_color c ON c.color_id = s.color_id
                   LEFT JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id
                   CROSS JOIN LATERAL unnest(array_remove(ARRAY[
                       CASE WHEN c.color IS NOT NULL THEN 'c:' || lower(c.color) END,
                       CASE WHEN coalesce(z.size, '') <> '' THEN 's:' || lower(z.size) END,
                       CASE WHEN c.color IS NOT NULL AND coalesce(z.size, '') <> '' THEN 'cs:' || lower(c.color) || '|' || lower(z.size) END],
                       NULL)) AS x(key)
                   WHERE s.product_id BETWEEN :lo AND :hi
                   UNION ALL
                   SELECT d.product_id, 'd:' || lower(d.name) || '=' || lower(d.value)
                   FROM product.product_details d
                   WHERE d.product_id BETWEEN :lo AND :hi AND d.name IN ('Style', 'Material', 'Gender') AND coalesce(d.value, '') <> ''
                 ) a GROUP BY product_id),
               u AS (UPDATE product.product p SET filter_keys = coalesce(k.keys, '{}')
                       FROM product.product p2 LEFT JOIN k ON k.product_id = p2.product_id
                      WHERE p.product_id = p2.product_id AND p2.product_id BETWEEN :lo AND :hi $only RETURNING 1)
             SELECT count(*) FROM u"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    info "フィルタキー $BATCH_DONE 行埋めた"
    filterkeys_check
}

# 埋めたキーは正しいか — 空欄(NULL) 0 · SKU があるのに空配列 0 · 無作為 FILTERKEYS_VERIFY(2000)個の保存キー = キー関数(V31 · V32).
# 🐛 2026-12-05 本番レビュー: 以前の判定は NULL だけ数えた — 何らかの理由で '{}' で上書きされると「空欄 0」で成功と出し(再実行しても NULL だけ直して飛ばす),
#    スイッチを入れると色 · サイズ · 詳細フィルタが 503 の代わりに「静かな 0件」になる. 読み取りのみ — filterkeys-check で単独でも.
filterkeys_check() {
    local left empty mismatch n="${FILTERKEYS_VERIFY:-2000}"
    left="$(q "SELECT count(*) FROM product.product WHERE status <> 'DELETED' AND filter_keys IS NULL")"
    empty="$(q "SELECT count(*) FROM product.product p WHERE p.status <> 'DELETED' AND cardinality(p.filter_keys) = 0 AND EXISTS (SELECT 1 FROM product.product_sku s WHERE s.product_id = p.product_id)")"
    mismatch="$(q "SELECT count(*) FROM (SELECT product_id, filter_keys FROM product.product WHERE status <> 'DELETED' ORDER BY random() LIMIT $n) t WHERE t.filter_keys IS DISTINCT FROM product.product_filter_keys(t.product_id)")"
    info "空欄(NULL) $left · SKU があるのに空配列 $empty · 無作為 $n 個中キー関数と不一致 $mismatch"
    if [ "$left" = "0" ] && [ "$empty" = "0" ] && [ "$mismatch" = "0" ]; then
        ok "フィルタキー正常. 検索スイッチ: ConfigMap CATALOG_SEARCH_FILTER_KEYS=\"true\"(本番は k8s-overlays/local/search-filter-keys.yaml) → ops/28 --config-only --restart catalog-service"
    else
        bad "フィルタキーが空か誤っている — スイッチを入れない(入っていれば切る — 静かな 0件). NULL だけなら再実行すると続きから, 空配列 · 不一致なら FILTERKEYS_ALL=1 で全部やり直し"
        exit 1
    fi
}

# 既存商品の表示価格の範囲(catalog V34 min_price · max_price)を埋める — SKU 割引 · サイズ価格が変わった商品はトリガーが埋める。空欄(NULL)だけ
# 変える(再実行で続きから、PRICERANGE_ALL=1 なら違う値も — トリガーを切って入れた後)。価格のあるサイズがない商品は NULL のまま(飛ばす)。
# 束の中で 1 文(商品ごとに関数を呼ばず SKU · サイズを一度に集めて — 式は product.shown_price)。埋め終えてから検索スイッチ。
pricerange() {
    echo "════ 表示価格の範囲 → product.product.min_price · max_price ════"
    lab_or_allowed
    outside_backup_window
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name IN ('min_price', 'max_price')")" = "2" ] \
        || die "product.product.min_price · max_price がありません — catalog V34 を含むイメージを先に配備する(docs/85 §8-1)"
    start_guard
    local lo max only="AND p.min_price IS NULL" only_min="WHERE min_price IS NULL"
    if [ "${PRICERANGE_ALL:-0}" = "1" ]; then only="AND (p.min_price, p.max_price) IS DISTINCT FROM (r.lo, r.hi)"; only_min=""; info "PRICERANGE_ALL=1 — 埋めた列も計算し直す"; fi
    lo="$(q "SELECT coalesce(min(product_id), 0) FROM product.product $only_min")"
    max="$(q "SELECT coalesce(max(product_id), -1) FROM product.product $only_min")"
    batch_update "$lo" "$max" "WITH r AS (SELECT s.product_id, min(product.shown_price(z.price, s.discount)) AS lo, max(product.shown_price(z.price, s.discount)) AS hi
                   FROM product.product_sku s JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id
                  WHERE s.product_id BETWEEN :lo AND :hi AND z.price IS NOT NULL GROUP BY s.product_id),
               u AS (UPDATE product.product p SET min_price = r.lo, max_price = r.hi FROM r
                      WHERE p.product_id = r.product_id $only RETURNING 1)
             SELECT count(*) FROM u"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    info "価格範囲 $BATCH_DONE 行を埋めた"
    pricerange_check
}

# 埋めた範囲は正しいか — 価格のあるサイズがあるのに空欄 0 · 最低 > 最高 0 · 無作為 PRICERANGE_VERIFY(2000)件の保存値 = 計算(product.shown_price)。
# 空欄が残ったまま有効にすると、その商品が価格フィルターから「黙って」漏れる。読むだけ — pricerange-check で単独でも。
pricerange_check() {
    local left inverted mismatch n="${PRICERANGE_VERIFY:-2000}"
    left="$(q "SELECT count(*) FROM product.product p WHERE p.status <> 'DELETED' AND p.min_price IS NULL AND EXISTS (SELECT 1 FROM product.product_sku s JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id WHERE s.product_id = p.product_id AND z.price IS NOT NULL)")"
    inverted="$(q "SELECT count(*) FROM product.product WHERE min_price > max_price")"
    mismatch="$(q "SELECT count(*) FROM (SELECT product_id, min_price, max_price FROM product.product WHERE status <> 'DELETED' ORDER BY random() LIMIT $n) t
                    LEFT JOIN LATERAL (SELECT min(product.shown_price(z.price, s.discount)) AS lo, max(product.shown_price(z.price, s.discount)) AS hi
                                         FROM product.product_sku s JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id
                                        WHERE s.product_id = t.product_id AND z.price IS NOT NULL) r ON true
                   WHERE (t.min_price, t.max_price) IS DISTINCT FROM (r.lo, r.hi)")"
    info "価格があるのに空欄 $left · 最低 > 最高 $inverted · 無作為 $n 件のうち計算と違う $mismatch"
    if [ "$left" = "0" ] && [ "$inverted" = "0" ] && [ "$mismatch" = "0" ]; then
        ok "価格範囲は正しい。検索スイッチ: ConfigMap CATALOG_SEARCH_PRICE_RANGE=\"true\" → ops/28 --config-only --restart catalog-service"
    else
        bad "価格範囲が空か誤り — スイッチを有効にしない(有効なら無効にする — 合う商品が漏れる)。空欄だけなら再実行で続きから、違いがあれば PRICERANGE_ALL=1 で全部やり直す"
        exit 1
    fi
}

names() {
    echo "════ 商品名の別名 → product.product.name_ko · name_ja ════"
    lab_or_allowed
    outside_backup_window
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name IN ('name_ko', 'name_ja')")" = "2" ] \
        || die "product.product.name_ko · name_ja がありません — catalog V27 を含むイメージを先にデプロイする(docs/105 §16)"
    start_guard
    mkdir -p "$WORK"
    q "\copy (SELECT product_id, category_id, name, coalesce(brand, '') FROM product.product WHERE status <> 'DELETED' AND NOT synthetic ORDER BY product_id) TO STDOUT" \
        > "$WORK/products-all.tsv" || die "商品を書き出せませんでした"
    q "SELECT category_id || '|' || category_name FROM product.category ORDER BY 1" > "$WORK/categories.tsv"
    tool_i18n names --products "$WORK/products-all.tsv" --categories "$WORK/categories.tsv" --out "$WORK/names.tsv"
    rm -f "$WORK/products-all.tsv"
    local n; n="$(wc -l < "$WORK/names.tsv")"
    [ "$n" -gt 0 ] || die "移した名前がありません — 生成器の形('ブランド 形容詞 名詞 モデル')の商品がない"
    info "別名 $n 行 — 待機テーブルに載せる"
    q "DROP TABLE IF EXISTS product.name_i18n_stage;
       CREATE UNLOGGED TABLE product.name_i18n_stage (product_id bigint PRIMARY KEY, name_ko varchar(255) NOT NULL, name_ja varchar(255) NOT NULL)" >/dev/null
    { echo "COPY product.name_i18n_stage FROM STDIN;"; cat "$WORK/names.tsv"; echo '\.'; } | psql_in >/dev/null \
        || die "待機テーブルに載せられませんでした"
    local lo max
    lo="$(q "SELECT min(product_id) FROM product.name_i18n_stage")"
    max="$(q "SELECT max(product_id) FROM product.name_i18n_stage")"
    batch_update "$lo" "$max" "WITH u AS (UPDATE product.product p SET name_ko = s.name_ko, name_ja = s.name_ja FROM product.name_i18n_stage s
                 WHERE s.product_id = p.product_id AND s.product_id BETWEEN :lo AND :hi
                   AND (p.name_ko IS DISTINCT FROM s.name_ko OR p.name_ja IS DISTINCT FROM s.name_ja) RETURNING 1) SELECT count(*) FROM u"
    q "DROP TABLE product.name_i18n_stage" >/dev/null
    rm -f "$WORK/names.tsv"
    ok "別名 $BATCH_DONE 行変更(同じ値は飛ばす) — 生きている商品 $(q "SELECT count(*) FROM product.product WHERE status <> 'DELETED'") 中 name_ko $(q "SELECT count(name_ko) FROM product.product WHERE status <> 'DELETED'")"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    # 以前 0 件でキャッシュされた韓国語 · 日本語の検索結果を消す(フィルターメニューは残す)
    if KEEP_FACETS=1 "$ROOT/ops/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1; then
        ok "カタログキャッシュを空にした(フィルタメニューは残す — ops/44 KEEP_FACETS=1)"
    else
        bad "キャッシュを空にできませんでした — KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache"
    fi
    info "自動補完辞書の韓国語 · 日本語は seed が入れる(名前と同じ語 — ./ops/69-autocomplete-data.sh seed)"
}

# ── Trie 専用 Redis ───────────────────────────────────────────────────────
redis_secret() {
    echo "════ Trie 専用 Redis パスワード ($AC_NS · $APP_NS / $SECRET) ════"
    lab_or_allowed
    kubectl get ns "$AC_NS" >/dev/null 2>&1 || kubectl create ns "$AC_NS" >/dev/null
    local have; have="$(kubectl -n "$AC_NS" get secret "$SECRET" -o jsonpath='{.data.password}' 2>/dev/null || true)"
    if [ -n "$have" ] && [ "$ROTATE" != "1" ]; then
        # すでにある — ecommerce 側のコピーだけ合わせる(同じ値)
        local copy; copy="$(kubectl -n "$APP_NS" get secret "$SECRET" -o jsonpath='{.data.password}' 2>/dev/null || true)"
        if [ "$copy" = "$have" ]; then ok "すでにある · 二つの名前空間が同じ(長さ $(printf '%s' "$have" | base64 -d | wc -c))"; return; fi
    fi
    local tmp; tmp="$(mktemp)"; chmod 600 "$tmp"
    if [ -n "$have" ] && [ "$ROTATE" != "1" ]; then
        printf '%s' "$have" | base64 -d > "$tmp"
    else
        # 48 バイト → base64 64 文字 — '+ / =' を除いても 40 文字が残る(32 バイトだと 44 文字で、2,000 回中 68 回が 39 文字以下だった、2026-12-01)
        head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 40 > "$tmp"
    fi
    local ns
    for ns in "$AC_NS" "$APP_NS"; do
        kubectl -n "$ns" create secret generic "$SECRET" --from-file=password="$tmp" --dry-run=client -o yaml \
            | kubectl apply -f - >/dev/null || { shred -u "$tmp" 2>/dev/null || rm -f "$tmp"; die "$ns/$SECRET を作れませんでした"; }
    done
    ok "$SECRET — $AC_NS · $APP_NS に同じ値(長さ $(wc -c < "$tmp"))"
    shred -u "$tmp" 2>/dev/null || rm -f "$tmp"
    if [ "$ROTATE" = "1" ]; then
        info "変えた — kubectl -n $AC_NS rollout restart deploy/autocomplete-redis && kubectl -n $APP_NS rollout restart deploy/autocomplete-service"
    fi
}

redis_apply() {
    echo "════ Trie 専用 Redis (k8s/90 の ecommerce.io/infra=autocomplete-redis だけ) ════"
    lab_or_allowed
    kubectl -n "$AC_NS" get secret "$SECRET" >/dev/null 2>&1 || die "$AC_NS/$SECRET がありません — 先に redis-secret"
    kubectl get nodes -l ecommerce.io/data=true -o name | grep -q . || die "データノード(ecommerce.io/data=true)がありません — Pod が Pending で止まる"
    # -l でこのブロックだけ — ノード配置(nodeSelector · tolerations)がブロックの中にある。
    # 🔴 他のインフラ(postgres など)はこうして apply しない(2026-11-29 の事故 — 他ブロックのノード配置を消す)。
    kubectl apply -f "$ROOT/k8s/90-dev-infra.yaml" -l ecommerce.io/infra=autocomplete-redis >/dev/null || die "apply 失敗"
    kubectl -n "$AC_NS" rollout status deploy/autocomplete-redis --timeout=180s >/dev/null \
        && ok "autocomplete-redis Ready ($(kubectl -n "$AC_NS" get pod -l app=autocomplete-redis -o jsonpath='{.items[0].spec.nodeName}'))" \
        || bad "ロールアウト失敗 — kubectl -n $AC_NS describe pod -l app=autocomplete-redis"
    info "入ってくる接続のポリシー(k8s/95 allow-autocomplete-service-only)は ./ops/35-network-policy.sh apply で"
}

# ── status ──────────────────────────────────────────────────────────────
status() {
    echo "════ 自動補完データ ════"
    if [ "$(q "SELECT to_regclass('product.autocomplete_term') IS NOT NULL" 2>/dev/null)" = "t" ]; then
        info "辞書: $(q "SELECT coalesce(string_agg(source || ' ' || c, ' · ' ORDER BY source), '空') FROM (SELECT source, count(*) c FROM product.autocomplete_term GROUP BY 1) x")"
    else
        info "辞書テーブルなし(catalog V26 以前)"
    fi
    info "説明: ESCI 形(ブランドの後に箇条書き •)の商品 $(q "SELECT count(*) FROM product.product WHERE description LIKE '%•%'") 個"
    if [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'name_ko'" 2>/dev/null)" = "1" ]; then
        info "名前の別名: $(q "SELECT 'name_ko ' || count(name_ko) || ' · name_ja ' || count(name_ja) || ' / 生きている商品 ' || count(*) FROM product.product WHERE status <> 'DELETED'")"
        if [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'name_ngrams'" 2>/dev/null)" = "1" ]; then
            info "名前 2文字片: 空欄 $(q "SELECT count(*) FROM product.product WHERE status <> 'DELETED' AND name_ngrams IS NULL") (0 でないと検索スイッチを入れない)"
        fi
    else
        info "名前の別名の列なし(catalog V27 以前)"
    fi
    if kubectl -n "$AC_NS" get deploy autocomplete-redis >/dev/null 2>&1; then
        info "Redis: $(kubectl -n "$AC_NS" get deploy autocomplete-redis -o jsonpath='{.status.readyReplicas}/{.spec.replicas}') Ready"
    else
        info "Redis: なし(redis-secret → redis-apply)"
    fi
}

case "$ACTION" in
    prepare)      prepare ;;
    seed)         seed ;;
    describe)     describe ;;
    names)        names ;;
    ngrams)       ngrams ;;
    filterkeys)   filterkeys ;;
    details)      details ;;
    filterkeys-check) lab_or_allowed; filterkeys_check ;;
    pricerange)   pricerange ;;
    pricerange-check) lab_or_allowed; pricerange_check ;;
    redis-secret) redis_secret ;;
    redis-apply)  redis_apply ;;
    status)       status ;;
    *)            die "ACTION は prepare · seed · describe · details · names · ngrams · filterkeys · filterkeys-check · pricerange · pricerange-check · redis-secret · redis-apply · status です (受け取った値: $ACTION)" ;;
esac
echo
echo "  合格 $pass · 失敗 $fail"
[ "$fail" -eq 0 ]
