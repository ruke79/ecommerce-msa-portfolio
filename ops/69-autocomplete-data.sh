#!/usr/bin/env bash
# 운영 액션 69 — 자동완성 사전 · 상품 설명을 Amazon ESCI 에서 넣는다 + Trie 전용 Redis (docs/105 §15)
#
# ESCI(Shopping Queries Dataset, Apache-2.0 — github.com/amazon-science/esci-data, parquet 은 git-lfs)에서 둘을 뽑아 넣는다.
# 뽑기는 ops/tools/esci-data.py(외부 패키지 없음 — parquet_lite), 이 스크립트는 클러스터 쪽만 한다.
#
#   ① 자동완성 사전 → product.autocomplete_term(catalog V26). ESCI 의 실제 검색어 가운데 **상품 이름에 그대로 들어 있는 것**
#      (이름 검색이 상품을 찾는 것)과 카탈로그 낱말(명사 · '형용사 명사' · 브랜드). autocomplete-service 가 10분 안에 지문이
#      바뀐 것을 보고 Trie · ES 세대를 다시 만든다.
#   ② 상품 설명 → product.product.description. 카테고리마다 같은 수(기본 200만 / 20 = 10만)를 고른 표본에 ESCI 의 같은 상품 종류의
#      실제 설명 · 글머리(브랜드는 이 상품의 브랜드로 바꾼다), 없으면 파이썬이 만든 설명. 묶음마다 한 트랜잭션.
#
# ── 사용 ────────────────────────────────────────────────────────────────
#   ESCI=~/Documents/esci-data ./ops/69-autocomplete-data.sh prepare   # 표본(카테고리마다 같은 수) · 카테고리 이름을 WORK 에
#   ./ops/69-autocomplete-data.sh seed          # 사전을 만들고(없으면) 넣는다 — catalog · esci 출처만 바꾼다(manual 은 그대로)
#   ./ops/69-autocomplete-data.sh describe      # 설명을 만들고(없으면) 묶음으로 넣는다 → 카탈로그 캐시 비우기(ops/44, 메뉴는 남김)
#   ./ops/69-autocomplete-data.sh names         # 상품 이름의 한국어 · 일본어 별칭(name_ko · name_ja, catalog V27)을 모든 상품에 — 낱말 표
#                                               #   ops/tools/catalog-i18n.tsv 로 '브랜드 형용사 명사 모델' 을 옮긴다(ESCI 불필요, docs/105 §16)
#   ./ops/69-autocomplete-data.sh redis-secret  # Trie 전용 Redis 비밀번호(autocomplete · ecommerce 두 네임스페이스에 같은 값) — 길이만 출력
#   ./ops/69-autocomplete-data.sh redis-apply   # k8s/90 의 autocomplete-redis 블록만 apply(-l) → 롤아웃 대기
#   ./ops/69-autocomplete-data.sh status        # 사전 줄 수(출처별) · 설명이 ESCI 인 상품 수 · Redis · 세대
#
# 환경 변수(기본값):
#   ESCI=~/Documents/esci-data   WORK=~/esci-work   TOTAL=2000000(설명 표본 수)   BATCH_IDS=500000(한 트랜잭션의 id 폭)
#   PG_NS=postgres PG_DEPLOY=postgres PG_CONTAINER=postgres PG_SUPERUSER=postgres PG_DB=productdb
#   ALLOW_PROD=1  실습(server-node 노드)이 아닌 클러스터에서도 — 운영은 손님이 적은 시간, 배포 전 백업 뒤(설명은 수 GB 의 WAL)
#   NAMES_BATCH_IDS=100000 · NAMES_MIN_FREE_GB=10 · NAMES_STOP_FREE_GB=6   names 의 묶음 폭 · 시작 여유 · 멈출 여유(DB 볼륨, GB)
#   ROTATE=1      redis-secret 이 있는 비밀번호를 바꾼다(바꾸면 autocomplete-redis · autocomplete-service 를 재시작)
#   FORCE=1       백업 창(02:45 ~ 05:15 UTC)에도
#
# 🔒 비밀번호는 출력하지 않는다(길이만) · 명령줄에 싣지 않는다(파일로 kubectl 에). 🔴 운영 DB 에 쓰는 것은 사용자가 한다(ALLOW_PROD=1).
# [JA] 自動補完の辞書 · 商品説明を ESCI から入れる + Trie 専用 Redis。抽出は ops/tools/esci-data.py、ここはクラスタ側だけ。
#      実習以外は ALLOW_PROD=1。パスワードは長さだけを出す。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-${ACTION:-status}}"
ESCI="${ESCI:-$HOME/Documents/esci-data}"
WORK="${WORK:-$HOME/esci-work}"
TOTAL="${TOTAL:-2000000}"
BATCH_IDS="${BATCH_IDS:-500000}"
NAMES_BATCH_IDS="${NAMES_BATCH_IDS:-100000}"   # names 의 묶음 — 묶음마다 VACUUM 해 죽은 줄 자리를 다음 묶음이 다시 쓴다
# [JA] names のバッチ — バッチごとに VACUUM して死んだ行の領域を次のバッチが再利用する
NAMES_MIN_FREE_GB="${NAMES_MIN_FREE_GB:-10}"   # names 를 시작할 DB 볼륨 여유(GB)
# [JA] names を始める DB ボリュームの余裕(GB)
NAMES_STOP_FREE_GB="${NAMES_STOP_FREE_GB:-6}"  # 묶음 사이에 이 아래면 멈춘다(다시 돌리면 이어서) — kubelet 이 10% · 5G 아래에서 파드를 쫓아낸다
# [JA] バッチの合間にこれを下回れば止まる(再実行で続きから) — kubelet は 10% · 5G を下回ると Pod を追い出す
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
PER_CATEGORY_MAX=$(( TOTAL / 19 + 1 ))   # 가장 작은 카테고리가 모자라면 나머지가 더 낸다 — 넉넉히 뽑고 도구가 정확히 TOTAL 로 맞춘다
# [JA] 最小のカテゴリが足りなければ残りが多めに出す — 余裕をもって抽出し、ツールが正確に TOTAL に合わせる

pass=0; fail=0
ok()   { echo "  ✅ $1"; pass=$((pass+1)); }
bad()  { echo "  ❌ $1"; fail=$((fail+1)); }
info() { echo "  ℹ️  $1"; }
die()  { echo "ERROR: $1" >&2; exit 1; }

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"
psql_in() { kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- \
                psql -U "$PG_SUPERUSER" -d "$PG_DB" -At -v ON_ERROR_STOP=1 "$@"; }
# 한 문장 — 표준 입력을 넘기지 않는다(-i 없이). 위 psql_in 은 COPY 처럼 입력을 흘릴 때만.
# [JA] 一文だけ — 標準入力を渡さない(-i なし)。上の psql_in は COPY のように入力を流すときだけ。
q() { kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- \
          psql -U "$PG_SUPERUSER" -d "$PG_DB" -At -v ON_ERROR_STOP=1 -c "$1"; }

lab_or_allowed() {
    [ "$ALLOW_PROD" = "1" ] && return 0
    kubectl get nodes -o name 2>/dev/null | grep -q 'server-node' \
        || die "실습 클러스터(server-node)가 아닙니다 — 운영에서 하려면 ALLOW_PROD=1(손님이 적은 시간, 배포 전 백업 뒤)"
}

outside_backup_window() {
    [ "$FORCE" = "1" ] && return 0
    local hm; hm=$((10#$(date -u +%H%M)))
    if [ "$hm" -ge 245 ] && [ "$hm" -lt 515 ]; then
        die "백업 창(02:45 ~ 05:15 UTC)입니다 — 끝난 뒤에(FORCE=1 이면 무시)"
    fi
}

tool() { python3 -I "$ROOT/ops/tools/esci-data.py" "$@"; }
tool_i18n() { python3 -I "$ROOT/ops/tools/catalog-i18n.py" "$@"; }

need_esci() {
    local f="$ESCI/shopping_queries_dataset/shopping_queries_dataset_products.parquet"
    [ -f "$f" ] || die "ESCI 가 없습니다: $f (ESCI=<esci-data 경로>)"
    [ "$(head -c 4 "$f")" = "PAR1" ] || die "$f 가 git-lfs 포인터입니다 — 'git lfs pull' 로 실제 parquet 를 받는다(약 1.1GB)"
}

# ── prepare ─────────────────────────────────────────────────────────────
prepare() {
    echo "════ 표본 · 카테고리 ($PG_NS/$PG_DEPLOY → $WORK) ════"
    lab_or_allowed
    mkdir -p "$WORK"
    # 카테고리마다 같은 순서의 해시로 고른다 — 같은 DB 면 다시 해도 같은 표본(곱셈 해시 · 상품 id)
    # [JA] カテゴリごとに同じ順序のハッシュで選ぶ — 同じ DB ならやり直しても同じ標本(乗算ハッシュ · 商品 id)
    q "\copy (SELECT product_id, category_id, name, brand FROM (SELECT product_id, category_id, name, brand,
              row_number() OVER (PARTITION BY category_id ORDER BY (product_id * 2654435761) % 4294967296) rn
              FROM product.product WHERE status <> 'DELETED') t WHERE rn <= $PER_CATEGORY_MAX ORDER BY category_id, rn) TO STDOUT" \
        > "$WORK/sample.tsv" || die "표본을 뽑지 못했습니다"
    q "SELECT category_id || '|' || category_name FROM product.category ORDER BY 1" > "$WORK/categories.tsv"
    ok "표본 $(wc -l < "$WORK/sample.tsv") 줄 · 카테고리 $(wc -l < "$WORK/categories.tsv")개"
}

# ── seed ────────────────────────────────────────────────────────────────
seed() {
    echo "════ 자동완성 사전 → product.autocomplete_term ════"
    lab_or_allowed
    [ "$(q "SELECT to_regclass('product.autocomplete_term') IS NOT NULL")" = "t" ] \
        || die "product.autocomplete_term 이 없습니다 — catalog V26 이 든 이미지를 먼저 배포한다"
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'autocomplete_term' AND column_name = 'reading'")" = "1" ] \
        || die "product.autocomplete_term.reading 이 없습니다 — catalog V27 이 든 이미지를 먼저 배포한다(docs/105 §16)"
    # 도구 · 낱말 표가 사전 파일보다 새것이면 다시 만든다(일본어 ESCI 검색어는 낱말 표의 일본어 별칭에 들어 있어야 남는다)
    # [JA] ツール · 語の表が辞書ファイルより新しければ作り直す(日本語 ESCI 検索語は語の表の日本語別名に含まれていないと残らない)
    local f
    for f in "$ROOT/ops/tools/esci-data.py" "$ROOT/ops/tools/catalog-i18n.py" "$ROOT/ops/tools/catalog-i18n.tsv"; do
        [ -s "$WORK/seed.tsv" ] && [ "$f" -nt "$WORK/seed.tsv" ] || continue
        if [ -f "$ESCI/shopping_queries_dataset/shopping_queries_dataset_examples.parquet" ]; then
            info "$(basename "$f") 가 바뀌어 사전 파일을 다시 만든다"; rm -f "$WORK/seed.tsv"; break
        fi
        info "$(basename "$f") 가 바뀌었지만 ESCI 가 없어 옛 사전 파일을 쓴다 — 일본어 ESCI 검색어는 빠진다(ESCI=<경로> 로 다시)"; break
    done
    if [ ! -s "$WORK/seed.tsv" ]; then
        need_esci
        [ -s "$WORK/sample.tsv" ] || prepare
        tool seed --esci "$ESCI" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" --out "$WORK/seed.tsv"
    fi
    # 한국어 · 일본어(name_ko · name_ja 의 낱말 — 일본어는 읽기와 함께). 표본이 있으면 영어와 같은 무게
    # [JA] 韓国語 · 日本語(name_ko · name_ja の語 — 日本語は読みとともに)。標本があれば英語と同じ重み
    if [ -s "$WORK/sample.tsv" ]; then
        tool_i18n terms --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" --out "$WORK/seed-i18n.tsv"
    else
        tool_i18n terms --out "$WORK/seed-i18n.tsv"
    fi
    local n; n="$(wc -l < "$WORK/seed.tsv")"
    [ "$n" -gt 0 ] || die "사전이 비었습니다"
    n=$(( n + $(wc -l < "$WORK/seed-i18n.tsv") ))
    # 한 트랜잭션: 받은 줄로 바꾸고, catalog · esci 출처인데 이번에 없는 줄은 지운다(manual · search-log 는 건드리지 않는다)
    # [JA] 一トランザクション: 受け取った行で置き換え、catalog · esci 由来で今回ない行は消す(manual · search-log には触れない)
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
    } | psql_in >/dev/null || die "사전을 넣지 못했습니다(트랜잭션 — 바뀐 것 없음)"
    ok "사전 $n 줄 → $(q "SELECT string_agg(source || ' ' || c, ' · ' ORDER BY source) FROM (SELECT source, count(*) c FROM product.autocomplete_term GROUP BY 1) x")"
    info "autocomplete-service 가 10분 안에 지문이 바뀐 것을 보고 다시 만든다(백업 창 밖) — 바로 보려면 그 파드를 재시작"
}

# ── describe ────────────────────────────────────────────────────────────
describe() {
    echo "════ 상품 설명 → product.product.description (표본 $TOTAL) ════"
    lab_or_allowed
    outside_backup_window
    if [ ! -s "$WORK/desc.tsv" ]; then
        need_esci
        [ -s "$WORK/sample.tsv" ] || prepare
        tool describe --esci "$ESCI" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" \
            --total "$TOTAL" --out "$WORK/desc.tsv"
    fi
    local n; n="$(wc -l < "$WORK/desc.tsv")"
    info "설명 $n 줄 — 대기 테이블에 싣는다"
    q "DROP TABLE IF EXISTS product.esci_description_stage;
       CREATE UNLOGGED TABLE product.esci_description_stage (product_id bigint PRIMARY KEY, description varchar(1000) NOT NULL)" >/dev/null
    { echo "COPY product.esci_description_stage FROM STDIN;"; cat "$WORK/desc.tsv"; echo '\.'; } | psql_in >/dev/null \
        || die "대기 테이블에 싣지 못했습니다"
    local lo hi max done_rows=0 r
    lo="$(q "SELECT min(product_id) FROM product.esci_description_stage")"
    max="$(q "SELECT max(product_id) FROM product.esci_description_stage")"
    # id 폭마다 한 트랜잭션 — 긴 트랜잭션 하나로 표 전체를 잠그지 않는다. 끊겨도 다시 돌리면 같은 값으로 덮을 뿐(멱등)
    # [JA] id の幅ごとに一トランザクション — 長いトランザクション一つで表全体をロックしない。途切れてもやり直せば同じ値で上書きするだけ(冪等)
    while [ "$lo" -le "$max" ]; do
        hi=$(( lo + BATCH_IDS - 1 ))
        r="$(q "WITH u AS (UPDATE product.product p SET description = s.description FROM product.esci_description_stage s
                 WHERE s.product_id = p.product_id AND s.product_id BETWEEN $lo AND $hi
                   AND p.description IS DISTINCT FROM s.description RETURNING 1) SELECT count(*) FROM u")" \
            || die "묶음 $lo ~ $hi 실패 — 다시 실행하면 이어서(같은 값은 건너뛴다)"
        done_rows=$(( done_rows + r ))
        printf '  … id %s ~ %s : %s 줄 (누적 %s)\n' "$lo" "$hi" "$r" "$done_rows"
        lo=$(( hi + 1 ))
    done
    q "DROP TABLE product.esci_description_stage" >/dev/null
    ok "설명 $done_rows 줄 바꿈(같은 값은 건너뜀)"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    if KEEP_FACETS=1 "$ROOT/ops/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1; then
        ok "카탈로그 캐시 비움(필터 메뉴는 남김 — ops/44 KEEP_FACETS=1)"
    else
        bad "캐시를 비우지 못했습니다 — KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache"
    fi
    info "ES 상품 색인의 설명은 다음 재색인에서 바뀐다(이름 검색 · 자동완성은 설명을 쓰지 않는다)"
}

# ── names ───────────────────────────────────────────────────────────────
# 모든 살아 있는 상품의 이름을 낱말 표로 옮겨 name_ko · name_ja 에(catalog V27 — 인덱스 포함). 표본이 아니라 전부 — 200만이면
# 내보내기 약 150MB · 별칭 파일 약 200MB(WORK, 끝나면 지운다), 묶음 UPDATE 의 WAL 은 수 GB(설명과 같다 — 배포 전 백업 뒤 · 손님이 적은 시간).
# 읽지 못한 이름은 그대로 NULL. 다시 돌리면 같은 값은 건너뛴다(멱등). [JA] 全商品の名前を単語表で訳して name_ko · name_ja に。
# 🐛 2026-12-02 실습(1,000만): 50만 줄 묶음을 VACUUM 없이 이어 바꾸자 표 · GIN 이 계속 부풀고(죽은 줄 + 새 인덱스 항목) WAL 아카이브(PITR)까지
#   쌓여 DB 노드 디스크가 92% → kubelet 이 PostgreSQL 파드를 쫓아냈다(disk-pressure — 새 파드도 못 뜸). 이제 묶음은 10만 · 묶음마다 VACUUM
#   (죽은 줄 자리를 다음 묶음이 다시 쓴다) · 시작 전과 묶음마다 DB 볼륨 여유를 본다(모자라면 멈춤 — 다시 돌리면 이어서).
# [JA] 実習で表 · GIN が膨らみ WAL アーカイブも溜まって DB ノードのディスクが埋まり、PostgreSQL Pod が追い出された。今は 10 万ずつ ·
#      毎回 VACUUM · 開始前と毎回ボリュームの余裕を見る(足りなければ止まる — 再実行で続きから)。
db_free_gb() {   # PGDATA 가 든 파일 시스템의 여유(GB, 내림) — local-path 면 노드 디스크다
# [JA] PGDATA を含むファイルシステムの余裕(GB、切り捨て) — local-path ならノードのディスクだ
    kubectl -n "$PG_NS" exec "deploy/$PG_DEPLOY" -c "$PG_CONTAINER" -- sh -c 'df -Pk "${PGDATA:-/var/lib/postgresql/data}" | awk "NR==2 {print int(\$4/1048576)}"'
}

names() {
    echo "════ 상품 이름 별칭 → product.product.name_ko · name_ja ════"
    lab_or_allowed
    outside_backup_window
    [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name IN ('name_ko', 'name_ja')")" = "2" ] \
        || die "product.product.name_ko · name_ja 가 없습니다 — catalog V27 이 든 이미지를 먼저 배포한다(docs/105 §16)"
    local free; free="$(db_free_gb)" || die "DB 볼륨 여유를 재지 못했습니다(df)"
    [ "$free" -ge "$NAMES_MIN_FREE_GB" ] || [ "$FORCE" = "1" ] \
        || die "DB 볼륨 여유 ${free}G < ${NAMES_MIN_FREE_GB}G — 묶음 UPDATE 의 WAL · 죽은 줄이 디스크를 채우면 kubelet 이 PostgreSQL 을 쫓아낸다(디스크를 늘리거나 NAMES_MIN_FREE_GB)"
    [ "$(q "SHOW archive_mode")" = "on" ] && info "WAL 아카이브(PITR)가 켜져 있다 — 바꾼 줄만큼 아카이브도 는다(정리 CronJob · 볼륨 여유를 본다)"
    info "DB 볼륨 여유 ${free}G — 묶음 ${NAMES_BATCH_IDS} · 묶음마다 VACUUM · ${NAMES_STOP_FREE_GB}G 아래면 멈춘다"
    mkdir -p "$WORK"
    q "\copy (SELECT product_id, category_id, name, coalesce(brand, '') FROM product.product WHERE status <> 'DELETED' ORDER BY product_id) TO STDOUT" \
        > "$WORK/products-all.tsv" || die "상품을 내보내지 못했습니다"
    q "SELECT category_id || '|' || category_name FROM product.category ORDER BY 1" > "$WORK/categories.tsv"
    tool_i18n names --products "$WORK/products-all.tsv" --categories "$WORK/categories.tsv" --out "$WORK/names.tsv"
    rm -f "$WORK/products-all.tsv"
    local n; n="$(wc -l < "$WORK/names.tsv")"
    [ "$n" -gt 0 ] || die "옮긴 이름이 없습니다 — 생성기 모양('브랜드 형용사 명사 모델')의 상품이 없다"
    info "별칭 $n 줄 — 대기 테이블에 싣는다"
    q "DROP TABLE IF EXISTS product.name_i18n_stage;
       CREATE UNLOGGED TABLE product.name_i18n_stage (product_id bigint PRIMARY KEY, name_ko varchar(255) NOT NULL, name_ja varchar(255) NOT NULL)" >/dev/null
    { echo "COPY product.name_i18n_stage FROM STDIN;"; cat "$WORK/names.tsv"; echo '\.'; } | psql_in >/dev/null \
        || die "대기 테이블에 싣지 못했습니다"
    local lo max hi done_rows=0 r
    lo="$(q "SELECT min(product_id) FROM product.name_i18n_stage")"
    max="$(q "SELECT max(product_id) FROM product.name_i18n_stage")"
    # id 폭마다 한 트랜잭션 · 바뀐 줄이 있으면 VACUUM — 끊기거나 멈춘 뒤 다시 돌리면 처음부터 내보내되 이미 바뀐 줄은 건너뛴다
    # [JA] id 幅ごとに一トランザクション · 変わった行があれば VACUUM — 途切れたり止まった後に再実行すると最初からエクスポートするが、既に変わった行は飛ばす
    while [ "$lo" -le "$max" ]; do
        free="$(db_free_gb)" || die "DB 볼륨 여유를 재지 못했습니다(df) — 다시 실행하면 이어서"
        [ "$free" -ge "$NAMES_STOP_FREE_GB" ] \
            || die "DB 볼륨 여유 ${free}G < ${NAMES_STOP_FREE_GB}G — 멈춘다(id $lo 부터 남음). 디스크를 늘리거나 WAL 아카이브 정리 뒤 다시 실행하면 이어서"
        hi=$(( lo + NAMES_BATCH_IDS - 1 ))
        r="$(q "WITH u AS (UPDATE product.product p SET name_ko = s.name_ko, name_ja = s.name_ja FROM product.name_i18n_stage s
                 WHERE s.product_id = p.product_id AND s.product_id BETWEEN $lo AND $hi
                   AND (p.name_ko IS DISTINCT FROM s.name_ko OR p.name_ja IS DISTINCT FROM s.name_ja) RETURNING 1) SELECT count(*) FROM u")" \
            || die "묶음 $lo ~ $hi 실패 — 다시 실행하면 이어서(같은 값은 건너뛴다)"
        done_rows=$(( done_rows + r ))
        [ "$r" -gt 0 ] && { q "VACUUM product.product" >/dev/null || die "VACUUM 실패 — 다시 실행하면 이어서"; }
        printf '  … id %s ~ %s : %s 줄 (누적 %s · 여유 %sG)\n' "$lo" "$hi" "$r" "$done_rows" "$free"
        lo=$(( hi + 1 ))
    done
    q "DROP TABLE product.name_i18n_stage" >/dev/null
    rm -f "$WORK/names.tsv"
    ok "별칭 $done_rows 줄 바꿈(같은 값은 건너뜀) — 살아 있는 상품 $(q "SELECT count(*) FROM product.product WHERE status <> 'DELETED'") 중 name_ko $(q "SELECT count(name_ko) FROM product.product WHERE status <> 'DELETED'")"
    q "ANALYZE product.product" >/dev/null && info "ANALYZE product.product"
    # 예전에 0건으로 캐시된 한국어 · 일본어 검색 결과를 지운다(필터 메뉴는 남김)
    # [JA] 以前 0 件でキャッシュされた韓国語 · 日本語の検索結果を消す(フィルターメニューは残す)
    if KEEP_FACETS=1 "$ROOT/ops/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1; then
        ok "카탈로그 캐시 비움(필터 메뉴는 남김 — ops/44 KEEP_FACETS=1)"
    else
        bad "캐시를 비우지 못했습니다 — KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache"
    fi
    info "자동완성 사전의 한국어 · 일본어는 seed 가 넣는다(이름과 같은 낱말 — ./ops/69-autocomplete-data.sh seed)"
}

# ── Trie 전용 Redis ───────────────────────────────────────────────────────
# [JA] ── Trie 専用 Redis
redis_secret() {
    echo "════ Trie 전용 Redis 비밀번호 ($AC_NS · $APP_NS / $SECRET) ════"
    lab_or_allowed
    kubectl get ns "$AC_NS" >/dev/null 2>&1 || kubectl create ns "$AC_NS" >/dev/null
    local have; have="$(kubectl -n "$AC_NS" get secret "$SECRET" -o jsonpath='{.data.password}' 2>/dev/null || true)"
    if [ -n "$have" ] && [ "$ROTATE" != "1" ]; then
        # 이미 있다 — ecommerce 쪽 사본만 맞춘다(같은 값)
        # [JA] すでにある — ecommerce 側のコピーだけ合わせる(同じ値)
        local copy; copy="$(kubectl -n "$APP_NS" get secret "$SECRET" -o jsonpath='{.data.password}' 2>/dev/null || true)"
        if [ "$copy" = "$have" ]; then ok "이미 있다 · 두 네임스페이스가 같다(길이 $(printf '%s' "$have" | base64 -d | wc -c))"; return; fi
    fi
    local tmp; tmp="$(mktemp)"; chmod 600 "$tmp"
    if [ -n "$have" ] && [ "$ROTATE" != "1" ]; then
        printf '%s' "$have" | base64 -d > "$tmp"
    else
        # 48바이트 → base64 64자 — '+ / =' 를 지워도 40자가 남는다(32바이트면 44자라 2,000번 중 68번이 39자 이하였다, 2026-12-01)
        # [JA] 48 バイト → 64 文字。32 バイトでは記号を除くと 40 文字に足りないことがあった(約 3%)。
        head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 40 > "$tmp"
    fi
    local ns
    for ns in "$AC_NS" "$APP_NS"; do
        kubectl -n "$ns" create secret generic "$SECRET" --from-file=password="$tmp" --dry-run=client -o yaml \
            | kubectl apply -f - >/dev/null || { shred -u "$tmp" 2>/dev/null || rm -f "$tmp"; die "$ns/$SECRET 를 만들지 못했습니다"; }
    done
    ok "$SECRET — $AC_NS · $APP_NS 에 같은 값(길이 $(wc -c < "$tmp"))"
    shred -u "$tmp" 2>/dev/null || rm -f "$tmp"
    if [ "$ROTATE" = "1" ]; then
        info "바꿨다 — kubectl -n $AC_NS rollout restart deploy/autocomplete-redis && kubectl -n $APP_NS rollout restart deploy/autocomplete-service"
    fi
}

redis_apply() {
    echo "════ Trie 전용 Redis (k8s/90 의 ecommerce.io/infra=autocomplete-redis 만) ════"
    lab_or_allowed
    kubectl -n "$AC_NS" get secret "$SECRET" >/dev/null 2>&1 || die "$AC_NS/$SECRET 가 없습니다 — 먼저 redis-secret"
    kubectl get nodes -l ecommerce.io/data=true -o name | grep -q . || die "데이터 노드(ecommerce.io/data=true)가 없습니다 — 파드가 Pending 으로 멈춘다"
    # -l 로 이 블록만 — 노드 배치(nodeSelector · tolerations)가 블록 안에 있다.
    # 🔴 다른 인프라(postgres 등)는 이렇게 apply 하지 않는다(2026-11-29 사고 — 다른 블록의 노드 배치를 지운다).
    # [JA] -l でこのブロックだけ。他のインフラ(postgres など)はこうして apply しない(2026-11-29 の事故 — 他ブロックのノード配置を消す)。
    kubectl apply -f "$ROOT/k8s/90-dev-infra.yaml" -l ecommerce.io/infra=autocomplete-redis >/dev/null || die "apply 실패"
    kubectl -n "$AC_NS" rollout status deploy/autocomplete-redis --timeout=180s >/dev/null \
        && ok "autocomplete-redis Ready ($(kubectl -n "$AC_NS" get pod -l app=autocomplete-redis -o jsonpath='{.items[0].spec.nodeName}'))" \
        || bad "롤아웃 실패 — kubectl -n $AC_NS describe pod -l app=autocomplete-redis"
    info "들어오는 연결 정책(k8s/95 allow-autocomplete-service-only)은 ./ops/35-network-policy.sh apply 로"
}

# ── status ──────────────────────────────────────────────────────────────
status() {
    echo "════ 자동완성 데이터 ════"
    if [ "$(q "SELECT to_regclass('product.autocomplete_term') IS NOT NULL" 2>/dev/null)" = "t" ]; then
        info "사전: $(q "SELECT coalesce(string_agg(source || ' ' || c, ' · ' ORDER BY source), '비었음') FROM (SELECT source, count(*) c FROM product.autocomplete_term GROUP BY 1) x")"
    else
        info "사전 표 없음(catalog V26 전)"
    fi
    info "설명: ESCI 모양(브랜드 뒤 글머리 •)인 상품 $(q "SELECT count(*) FROM product.product WHERE description LIKE '%•%'")개"
    if [ "$(q "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' AND table_name = 'product' AND column_name = 'name_ko'" 2>/dev/null)" = "1" ]; then
        info "이름 별칭: $(q "SELECT 'name_ko ' || count(name_ko) || ' · name_ja ' || count(name_ja) || ' / 살아 있는 상품 ' || count(*) FROM product.product WHERE status <> 'DELETED'")"
    else
        info "이름 별칭 열 없음(catalog V27 전)"
    fi
    if kubectl -n "$AC_NS" get deploy autocomplete-redis >/dev/null 2>&1; then
        info "Redis: $(kubectl -n "$AC_NS" get deploy autocomplete-redis -o jsonpath='{.status.readyReplicas}/{.spec.replicas}') Ready"
    else
        info "Redis: 없음(redis-secret → redis-apply)"
    fi
}

case "$ACTION" in
    prepare)      prepare ;;
    seed)         seed ;;
    describe)     describe ;;
    names)        names ;;
    redis-secret) redis_secret ;;
    redis-apply)  redis_apply ;;
    status)       status ;;
    *)            die "ACTION 은 prepare · seed · describe · names · redis-secret · redis-apply · status 입니다 (받은 값: $ACTION)" ;;
esac
echo
echo "  통과 $pass · 실패 $fail"
[ "$fail" -eq 0 ]
