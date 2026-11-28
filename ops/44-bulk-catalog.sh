#!/usr/bin/env bash
# 운영 액션 ㊹ — 부하 테스트용 상품 대량 등록 · 확인 · 삭제 (docs/19 §5.1)
#
# ops/tools/generate-catalog-data.py 를 운영 노드에서 안전하게 돌리는 감싸개다. 손으로 하면 빠뜨리기 쉬운 것들을 대신 한다:
#
#   · 디스크 여유(표 + 인덱스 + WAL)와 백업 시간대(03:00~05:00 UTC)를 먼저 본다
#   · DB 를 port-forward 로 잠깐 열고, 끝나면(실패해도) 닫는다
#   · DB 비밀번호는 Secret 에서 읽어 생성기 프로세스의 환경 변수로만 넘긴다 — 화면 · 명령줄 · 셸 기록에 남지 않는다
#   · 끊겨도 다시 실행하면 이어서 넣는다(생성기 --resume)
#   · 적재 · 삭제 뒤 카탈로그 캐시를 비운다 — "products" 캐시는 만료가 없어서, 비우지 않으면 목록이 옛 상태로 남는다
#
# ── 사용 ────────────────────────────────────────────────────────────────
#
#   ./ops/44-bulk-catalog.sh estimate            # 행 수 · 용량 · 시간 추정만 (기본 200만 개)
#   ./ops/44-bulk-catalog.sh load                # 점검 → 적재(이어서) → 캐시 비우기 → 결과
#   ./ops/44-bulk-catalog.sh status              # 생성 범위에 들어간 상품 수 · 표 크기
#   ./ops/44-bulk-catalog.sh purge               # 생성 범위만 지우기 → VACUUM ANALYZE → 캐시 비우기
#   ./ops/44-bulk-catalog.sh flush-cache         # 카탈로그 캐시만 비우기
#   KEEP_FACETS=1 ./ops/44-bulk-catalog.sh flush-cache
#                                                  # 필터 메뉴 캐시(FACET_CACHES)는 남기고 상품 · 검색 결과만 — 천장 측정 회차 사이에.
#                                                  # 🐛 2026-11-24 실습(상품 1,000만): 통째로 비운 뒤 천장을 재니 첫 쪽 검색마다 메뉴를 1.5초
#                                                  # 기다려 p99 1,518ms · catalog CPU 87% — 운영은 FacetWarmer 가 메뉴를 늘 채워 둔다(그 상태를 잰다)
#
#   PRODUCTS=500000 ./ops/44-bulk-catalog.sh load   # 개수 바꾸기(purge 도 같은 값으로)
#   PRODUCTS=1000 PLACEHOLDER_IMAGE=/logo512.png ./ops/44-bulk-catalog.sh load
#                                                  # 이미지 저장소(S3)가 없는 데모 클러스터 — 시드 배치 잡 없이
#
# 환경 변수(기본값):
#   PRODUCTS=2000000  ID_OFFSET=1000000  TAXONOMY=dept  CHUNK=20000
#   PG_NS=postgres PG_SVC=postgres PG_DEPLOY=postgres PG_USER=product PG_DB=productdb LOCAL_PORT=15432
#   APP_NS=ecommerce SECRET=ecommerce-secrets SECRET_KEY=LOCAL_DB_PASSWORD
#   REDIS_NS=redis REDIS_DEPLOY=redis
#   STORAGE_DIR=/var/lib/rancher/k3s/storage   # local-path 가 PVC 를 두는 곳(디스크 여유를 여기서 잰다)
#   SKEW=0  SKEW_CATEGORY=  LONG_NAMES=0   # 데이터 모양(docs/83 §2.5): 상품의 SKEW 비율을 한 대분류에(기본: 가중치가 가장 큰 것),
#                        LONG_NAMES=1 이면 이름 100 ~ 180자. 이어 넣기는 같은 값으로(다르면 앞뒤 묶음의 모양이 달라진다)
#   PLACEHOLDER_IMAGE=   # 비우면 시드 배치 잡이 만든 색상 · 이미지 URL 이 있어야 한다. 주면(/경로 · http(s)) 색상이 비었을 때
#                        # 시드 CSV 에서 넣고 모든 SKU 이미지를 이 주소로 — 데모(S3 없음)는 프론트가 내보내는 /logo512.png
#   FORCE=1   백업 시간대 · 디스크 경고를 무시     YES=1   purge 확인을 묻지 않음
#
# ⚠️ 2천만 개 같은 큰 값은 운영 노드에 넣지 않는다 — 디스크 60~90GB, PostgreSQL 파드 메모리 512Mi(docs/19 §5.1).
#
# [JA] 運用アクション ㊹ — 負荷テスト用商品の大量登録・確認・削除(docs/19 §5.1)
#      ops/tools/generate-catalog-data.py を運用ノードで安全に回すラッパーだ。手でやると漏らしやすいことを代わりに行う:
#      ディスク余裕(テーブル + インデックス + WAL)とバックアップ時間帯(03:00~05:00 UTC)を先に見る・DB を port-forward で一時的に開け、終われば(失敗しても)閉じる・
#      DB パスワードは Secret から読み生成器プロセスの環境変数でのみ渡す — 画面・コマンドライン・シェル履歴に残らない・途切れても再実行すれば続きから入れる(生成器 --resume)・
#      投入・削除の後にカタログキャッシュを空にする — "products" キャッシュは期限がないので、空にしないと一覧が古い状態のまま残る。
#      ── 使い方は上記(estimate = 行数・容量・時間の推定のみ(既定 200 万個)、load = 点検 → 投入(続きから) → キャッシュ削除 → 結果、status = 生成範囲に入った商品数・テーブルサイズ、
#      purge = 生成範囲だけ削除 → VACUUM ANALYZE → キャッシュ削除、flush-cache = カタログキャッシュだけ削除。PRODUCTS で個数を変える(purge も同じ値で)、
#      PLACEHOLDER_IMAGE はイメージストレージ(S3)のないデモクラスタ向け — シードバッチジョブなしで)。
#      環境変数(既定値): STORAGE_DIR = local-path が PVC を置く場所(ディスク余裕をここで測る)。SKEW・SKEW_CATEGORY・LONG_NAMES = データの形(docs/83 §2.5):
#      商品の SKEW 比率を一つの大分類に(既定: 重みが最大のもの)、LONG_NAMES=1 なら名前 100 ~ 180 文字。続きの投入は同じ値で(違うと前後のバッチの形が変わる)。
#      PLACEHOLDER_IMAGE = 空ならシードバッチジョブが作った色・画像 URL が必要。指定すると(/パス・http(s))色が空のとき
#      シード CSV から入れ、すべての SKU 画像をこのアドレスに — デモ(S3 なし)はフロントが配信する /logo512.png。
#      FORCE=1 = バックアップ時間帯・ディスク警告を無視、YES=1 = purge の確認を尋ねない。
#      ⚠️ 2 千万個のような大きな値は運用ノードに入れない — ディスク 60~90GB、PostgreSQL Pod のメモリ 512Mi(docs/19 §5.1)。
set -euo pipefail

PRODUCTS="${PRODUCTS:-2000000}"
ID_OFFSET="${ID_OFFSET:-1000000}"
TAXONOMY="${TAXONOMY:-dept}"
CHUNK="${CHUNK:-20000}"
PG_NS="${PG_NS:-postgres}"
PG_SVC="${PG_SVC:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-productdb}"
LOCAL_PORT="${LOCAL_PORT:-15432}"
APP_NS="${APP_NS:-ecommerce}"
SECRET="${SECRET:-ecommerce-secrets}"
SECRET_KEY="${SECRET_KEY:-LOCAL_DB_PASSWORD}"
REDIS_NS="${REDIS_NS:-redis}"
REDIS_DEPLOY="${REDIS_DEPLOY:-redis}"
STORAGE_DIR="${STORAGE_DIR:-/var/lib/rancher/k3s/storage}"
PLACEHOLDER_IMAGE="${PLACEHOLDER_IMAGE:-}"

# 상품당 표 + 인덱스 바이트 — 생성기의 MEASURED["bytes_per_product"] 와 같은 값(로컬 50만 개 실측)
# [JA] 商品あたりのテーブル + インデックスのバイト数 — 生成器の MEASURED["bytes_per_product"] と同じ値(ローカル 50 万個の実測)
BYTES_PER_PRODUCT=2108
# 카탈로그가 쓰는 캐시 이름(@Cacheable). 키는 "<이름>::<키>" 다.
# 필터 메뉴(SearchFilterFacets — 카테고리마다, 1,000만 상품에서 계산이 카테고리당 수 분)는 따로 — KEEP_FACETS=1 이면 남긴다.
# [JA] カタログが使うキャッシュ名(@Cacheable)。キーは "<名前>::<キー>" だ。
# [JA] フィルターメニュー(SearchFilterFacets — カテゴリごと、1,000 万商品でカテゴリあたり数分の計算)は別 — KEEP_FACETS=1 なら残す。
FACET_CACHES="colors_cache sizes_cache details_cache brands_cache"
CACHES="products product products_by_category search_cache $FACET_CACHES"

HERE="$(cd "$(dirname "$0")" && pwd)"
GEN="$HERE/tools/generate-catalog-data.py"
PF_PID=""

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }

cleanup() {
    if [ -n "$PF_PID" ] && kill -0 "$PF_PID" 2>/dev/null; then
        kill "$PF_PID" 2>/dev/null || true
        wait "$PF_PID" 2>/dev/null || true
    fi
}
trap cleanup EXIT INT TERM

need() { command -v "$1" >/dev/null || die "$1 이 필요합니다"; }

psql_in() {
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 "$@"
}

gen() {
    python3 "$GEN" --products "$PRODUCTS" --id-offset "$ID_OFFSET" "$@"
}

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# DB 를 잠깐 연다. 끝나면 trap 이 닫는다.
# [JA] DB を一時的に開く。終われば trap が閉じる。
open_db() {
    need kubectl
    port_open "$LOCAL_PORT" && die "127.0.0.1:$LOCAL_PORT 를 이미 누가 쓰고 있다 — LOCAL_PORT 를 바꿔 다시"
    kubectl -n "$PG_NS" port-forward "svc/$PG_SVC" "$LOCAL_PORT:5432" >/dev/null 2>&1 &
    PF_PID=$!
    for _ in $(seq 1 30); do
        port_open "$LOCAL_PORT" && return 0
        kill -0 "$PF_PID" 2>/dev/null || die "port-forward 가 바로 끝났다 — kubectl -n $PG_NS get svc $PG_SVC 확인"
        sleep 0.5
    done
    die "port-forward 가 15초 안에 열리지 않았다"
}

dsn() { echo "host=127.0.0.1 port=$LOCAL_PORT dbname=$PG_DB user=$PG_USER sslmode=require"; }

# 비밀번호는 이 함수의 출력으로만 지나간다 — 변수에 담아 echo 하거나 명령줄 인자로 넘기지 않는다.
# [JA] パスワードはこの関数の出力としてだけ通る — 変数に入れて echo したりコマンドライン引数で渡したりしない。
db_password() {
    kubectl -n "$APP_NS" get secret "$SECRET" -o "jsonpath={.data.$SECRET_KEY}" | base64 -d
}

run_gen_db() {
    local pw
    pw="$(db_password)" || die "Secret $APP_NS/$SECRET 의 $SECRET_KEY 를 읽지 못했다"
    [ -n "$pw" ] || die "Secret $APP_NS/$SECRET 의 $SECRET_KEY 가 비어 있다"
    PGPASSWORD="$pw" gen --copy "$(dsn)" "$@"
}

check_python() {
    need python3
    [ -f "$GEN" ] || die "$GEN 이 없다"
    python3 -c 'import psycopg2' 2>/dev/null \
        || die "psycopg2 가 없다 — Ubuntu 는 sudo apt-get install -y python3-psycopg2 (pip --user 는 24.04 에서 externally-managed 로 막힌다), 그 밖은 pip install --user psycopg2-binary"
}

check_window() {
    local h
    h=$(date -u +%H)
    # 백업 CronJob: 03:00 · 04:00 매일, 05:00 월요일(k8s/85). 적재와 겹치면 둘 다 느려지고 덤프가 반쯤 찬 표를 담는다.
    # [JA] バックアップ CronJob: 03:00・04:00 毎日、05:00 月曜(k8s/85)。投入と重なると両方遅くなり、ダンプが半分埋まったテーブルを取り込む。
    if [ "$h" -ge 2 ] && [ "$h" -lt 6 ]; then
        [ "${FORCE:-0}" = "1" ] && { warn "백업 시간대(02~06 UTC)지만 FORCE=1 — 진행"; return; }
        die "지금은 백업 시간대 근처다(02~06 UTC, 한국 11~15시). 그 뒤에 다시, 또는 FORCE=1"
    fi
}

check_disk() {
    local dir need_kb free_kb
    dir="$STORAGE_DIR"; [ -d "$dir" ] || dir=/
    # 표 + 인덱스 × 1.5(적재 중 WAL · 체크포인트 여유)
    # [JA] テーブル + インデックス × 1.5(投入中の WAL・チェックポイントの余裕)
    need_kb=$(( PRODUCTS * BYTES_PER_PRODUCT * 3 / 2 / 1024 ))
    free_kb=$(df -Pk "$dir" | awk 'NR==2 {print $4}')
    echo "  디스크($dir): 남은 $(( free_kb / 1024 / 1024 )) GiB · 필요 약 $(( need_kb / 1024 / 1024 + 1 )) GiB"
    if [ "$free_kb" -lt "$need_kb" ]; then
        [ "${FORCE:-0}" = "1" ] && { warn "디스크가 모자랄 수 있지만 FORCE=1 — 진행"; return; }
        die "디스크가 모자란다 — PRODUCTS 를 줄이거나 공간을 비운 뒤 다시"
    fi
    # 다 쓰고 나서도 10% 는 남기자 — 꽉 찬 노드는 kubelet 이 파드를 쫓아낸다(디스크 압박 축출)
    # [JA] 使い切った後も 10% は残そう — 満杯のノードは kubelet が Pod を追い出す(ディスク圧迫による退避)
    local total_kb
    total_kb=$(df -Pk "$dir" | awk 'NR==2 {print $2}')
    if [ $(( free_kb - need_kb )) -lt $(( total_kb / 10 )) ]; then
        [ "${FORCE:-0}" = "1" ] || die "적재 뒤 디스크 여유가 10% 아래로 떨어진다 — 노드가 파드를 축출할 수 있다. FORCE=1 로 무시"
        warn "적재 뒤 디스크 여유가 10% 아래 — FORCE=1"
    fi
}

flush_cache() {
    local caches="$CACHES" c
    if [ "${KEEP_FACETS:-0}" = "1" ]; then
        caches=""
        for c in $CACHES; do case " $FACET_CACHES " in *" $c "*) ;; *) caches="$caches${caches:+ }$c" ;; esac; done
        info "필터 메뉴 캐시는 남긴다(KEEP_FACETS=1 — $FACET_CACHES)"
    fi
    info "카탈로그 캐시 비우기 ($caches)"
    # 비밀번호는 파드 안의 환경 변수(REDIS_PASSWORD)를 그대로 쓴다 — 밖으로 꺼내지 않는다.
    # 🐛 2026-11-24 실습: 검색 결과 키에는 공백이 있다("search_cache::SimpleKey [SearchParamsRequest(search=…, …)]").
    #    예전에는 `xargs -n 500 redis-cli del` 이 공백에서 키를 잘라 지우지 못했고, "지운 캐시 키" 는 찾은 수였다 — 천장 회차 사이에
    #    검색 결과 캐시가 그대로 남았다. 이제 줄 단위(NUL)로 넘기고, DEL 이 돌려준 수를 세고, 남은 키가 있으면 실패로 끝낸다.
    #    [JA] 検索結果のキーには空白がある — 以前は xargs が空白で切って消せず、表示は見つけた数だった。行単位で渡し、
    #    DEL の戻り値を数え、残れば失敗。
    kubectl -n "$REDIS_NS" exec "deploy/$REDIS_DEPLOY" -- sh -c '
        export REDISCLI_AUTH="$REDIS_PASSWORD"
        deleted=0; left=0
        for c in '"$caches"'; do
            redis-cli --scan --pattern "$c::*" > /tmp/keys.$$
            if [ -s /tmp/keys.$$ ]; then
                d=$(tr "\n" "\0" < /tmp/keys.$$ | xargs -0 -n 200 redis-cli del | awk "{s += \$1} END {print s + 0}")
                deleted=$((deleted + d))
            fi
            left=$((left + $(redis-cli --scan --pattern "$c::*" | wc -l)))
        done
        rm -f /tmp/keys.$$
        echo "  지운 캐시 키: $deleted · 남은 키: $left"
        [ "$left" -eq 0 ] || { echo "  남은 캐시 키가 있다 — 그 사이 요청이 다시 채웠거나 지우지 못했다" >&2; exit 3; }'
}

status() {
    local lo=$(( ID_OFFSET + 1 )) hi=$(( ID_OFFSET + PRODUCTS ))
    info "생성 범위 id $lo ~ $hi ($PG_DB)"
    psql_in -v lo="$lo" -v hi="$hi" <<'SQL'
SELECT count(*) AS "들어간 상품", min(product_id) AS "처음 id", max(product_id) AS "마지막 id"
  FROM product.product WHERE product_id BETWEEN :lo AND :hi;
SELECT c.relname AS "표",
       to_char(c.reltuples::bigint, 'FM999,999,999') AS "행(추정)",
       pg_size_pretty(pg_total_relation_size(c.oid)) AS "표 + 인덱스"
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname = 'product' AND c.relname IN ('product', 'product_sku', 'product_size', 'product_subcategory')
 ORDER BY pg_total_relation_size(c.oid) DESC;
SELECT pg_size_pretty(pg_database_size(current_database())) AS "productdb 전체";
SQL
}

cmd_estimate() {
    need python3
    python3 "$GEN" --products "$PRODUCTS" --estimate
}

cmd_load() {
    info "점검 — 상품 $PRODUCTS 개, 분류 $TAXONOMY"
    check_python
    need kubectl
    check_window
    check_disk
    open_db
    info "적재 — 끊기면 같은 명령을 다시 실행하면 이어서 넣는다"
    local extra=()
    [ -n "$PLACEHOLDER_IMAGE" ] && extra+=(--placeholder-image "$PLACEHOLDER_IMAGE")
    if [ -n "${SKEW:-}" ] && [ "$SKEW" != "0" ]; then
        [[ "$SKEW" =~ ^(0(\.[0-9]+)?|1(\.0+)?)$ ]] || die "SKEW 는 0 ~ 1 의 수"
        extra+=(--skew "$SKEW")
        [ -n "${SKEW_CATEGORY:-}" ] && extra+=(--skew-category "$SKEW_CATEGORY")
    fi
    [ "${LONG_NAMES:-0}" = "1" ] && extra+=(--long-names)
    run_gen_db --taxonomy "$TAXONOMY" --chunk "$CHUNK" --resume --yes ${extra[@]+"${extra[@]}"}
    flush_cache
    status
    echo
    echo "  다음: 부하 측정  ./ops/14-load-test.sh"
    echo "        끝나면    PRODUCTS=$PRODUCTS ./ops/44-bulk-catalog.sh purge"
}

cmd_purge() {
    local lo=$(( ID_OFFSET + 1 )) hi=$(( ID_OFFSET + PRODUCTS ))
    check_python
    need kubectl
    if [ "${YES:-0}" != "1" ]; then
        echo "상품 id $lo ~ $hi 와 그 SKU · 사이즈 · 분류 연결을 지운다(원래 상품은 남는다)."
        local answer=""
        read -r -p "계속하려면 yes 를 입력: " answer || true
        [ "$answer" = "yes" ] || die "취소했다"
    fi
    open_db
    run_gen_db --purge --yes
    info "VACUUM ANALYZE — 지운 공간을 재사용할 수 있게(디스크로 돌려받으려면 VACUUM FULL — 표를 잠근다)"
    psql_in -c "VACUUM ANALYZE product.product, product.product_sku, product.product_size, product.product_subcategory"
    flush_cache
    status
}

case "${1:-}" in
    estimate)    cmd_estimate ;;
    load)        cmd_load ;;
    status)      need kubectl; status ;;
    purge)       cmd_purge ;;
    flush-cache) need kubectl; flush_cache ;;
    *) sed -n '2,34p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
