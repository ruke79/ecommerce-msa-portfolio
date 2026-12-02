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
#   ./ops/69-autocomplete-data.sh redis-secret  # Trie 전용 Redis 비밀번호(autocomplete · ecommerce 두 네임스페이스에 같은 값) — 길이만 출력
#   ./ops/69-autocomplete-data.sh redis-apply   # k8s/90 의 autocomplete-redis 블록만 apply(-l) → 롤아웃 대기
#   ./ops/69-autocomplete-data.sh status        # 사전 줄 수(출처별) · 설명이 ESCI 인 상품 수 · Redis · 세대
#
# 환경 변수(기본값):
#   ESCI=~/Documents/esci-data   WORK=~/esci-work   TOTAL=2000000(설명 표본 수)   BATCH_IDS=500000(한 트랜잭션의 id 폭)
#   PG_NS=postgres PG_DEPLOY=postgres PG_CONTAINER=postgres PG_SUPERUSER=postgres PG_DB=productdb
#   ALLOW_PROD=1  실습(server-node 노드)이 아닌 클러스터에서도 — 운영은 손님이 적은 시간, 배포 전 백업 뒤(설명은 수 GB 의 WAL)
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
    if [ ! -s "$WORK/seed.tsv" ]; then
        need_esci
        [ -s "$WORK/sample.tsv" ] || prepare
        tool seed --esci "$ESCI" --sample "$WORK/sample.tsv" --categories "$WORK/categories.tsv" --out "$WORK/seed.tsv"
    fi
    local n; n="$(wc -l < "$WORK/seed.tsv")"
    [ "$n" -gt 0 ] || die "사전이 비었습니다"
    # 한 트랜잭션: 받은 줄로 바꾸고, catalog · esci 출처인데 이번에 없는 줄은 지운다(manual · search-log 는 건드리지 않는다)
    # [JA] 一トランザクション: 受け取った行で置き換え、catalog · esci 由来で今回ない行は消す(manual · search-log には触れない)
    {
        echo "BEGIN;"
        echo "CREATE TEMP TABLE s (term varchar(100), locale varchar(8), weight integer, source varchar(16)) ON COMMIT DROP;"
        echo "COPY s FROM STDIN;"
        cat "$WORK/seed.tsv"
        echo '\.'
        echo "DELETE FROM product.autocomplete_term t WHERE t.source IN ('catalog', 'esci')
                AND NOT EXISTS (SELECT 1 FROM s WHERE s.term = t.term AND s.locale = t.locale);"
        echo "INSERT INTO product.autocomplete_term(term, locale, weight, source)
                SELECT DISTINCT ON (term, locale) term, locale, weight, source FROM s ORDER BY term, locale, weight DESC
              ON CONFLICT (term, locale) DO UPDATE SET weight = EXCLUDED.weight, source = EXCLUDED.source, updated_at = now()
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
    redis-secret) redis_secret ;;
    redis-apply)  redis_apply ;;
    status)       status ;;
    *)            die "ACTION 은 prepare · seed · describe · redis-secret · redis-apply · status 입니다 (받은 값: $ACTION)" ;;
esac
echo
echo "  통과 $pass · 실패 $fail"
[ "$fail" -eq 0 ]
