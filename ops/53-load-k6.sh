#!/usr/bin/env bash
# 운영 액션 53 — k6 부하 시나리오: 조회 · 주문 · 급증 (docs/83)
# [JA] 運用アクション — k6 負荷シナリオ: 閲覧 · 注文 · 急増(docs/83)
#
# ops/14(curl, GET 하나)로는 로그인 → 장바구니 → 주문 같은 쓰기 경로를 잴 수 없다. 이 스크립트는 ops/k6/ 의 시나리오를
# 화면과 같은 API · 같은 헤더로 돌리고, 결과(요약 · 그때의 이미지 판 · 설정)를 한 폴더에 남긴다 — 고치기 전후를 같은 조건으로
# 비교하려고.
#
# ── 사용 ────────────────────────────────────────────────────────────────
#
#   ./ops/53-load-k6.sh browse                 # 비회원 조회: 홈 → 카테고리 목록 → 상품 상세 (계단식 도착률)
#   ./ops/53-load-k6.sh order                  # 데모 사용자 로그인 → 장바구니 → 체크아웃 → 주문 → 무통장 입금 안내
#   ./ops/53-load-k6.sh spike                  # 조회를 짧게 몰아 HPA 가 늘어나는 동안의 오류를 본다
#   ./ops/53-load-k6.sh smoke                  # 조회 · 주문을 한 번씩 — 본 측정 전에 경로 · 계정 · 데이터 · 인증서 확인
#   CLIENT_IPS=2000 ./ops/53-load-k6.sh daily  # 매일 트래픽 시험(docs/106) — 읽기만 · 초당 20 · 데움 1분 + 측정 9분 · 5xx > 1% 나 p99 > 2초면 그 자리에서 멈춤.
#                                              # 보통은 ops/70-daily-load.sh run 이 부른다(시작 전 점검 · 결과 · 지표). 운영은 PROD_READONLY=1 로(아래) — 묵음은 지연 경보만
#   ./ops/53-load-k6.sh mixed                  # browse + 로그인 사용자의 리뷰 쓰기(초당 REVIEW_RATE) — 리뷰마다 catalog 의 별점 갱신(docs/83 §2.2)
#   ./ops/53-load-k6.sh contention             # 재고 경합: USERS 명이 재고 STOCK 개인 한 상품을 같은 순간에 주문 — 받아진 주문 ≤ STOCK(docs/83 §2.3)
#
#   ./ops/53-load-k6.sh stock set <수> [상품 id]   # 경합할 상품의 재고를 맞춘다(없으면 SKU 하나인 상품을 고른다) — 실습 클러스터만,
#                                              # 원래 수량을 ~/.ecommerce-msa/stock/ 에 남기고 contention 의 실행 줄을 알려 준다
#   ./ops/53-load-k6.sh stock show <상품 id>    # 사이즈마다 수량 · 살아 있는 예약
#   ./ops/53-load-k6.sh stock restore <상품 id> # 원래 수량으로 되돌린다. 측정이 끝나면 꼭
#
#   ./ops/53-load-k6.sh search es              # 이름 검색을 Elasticsearch 로 100%(catalog 재시작) — 실습 클러스터만, ES 색인 문서 수를 센다
#   ./ops/53-load-k6.sh search default         # 되돌린다(SEARCH_ENGINE = ConfigMap 값, 플래그 파일 다시). 측정이 끝나면 꼭
#   ./ops/53-load-k6.sh search status          # 지금 엔진 · ES 상태 · 색인 문서 수
#
#   ./ops/53-load-k6.sh reviews open           # 리뷰의 '받은 상품만' 확인을 잠깐 끈다(user-service 재시작) — 실습 클러스터만, mixed 앞에
#   ./ops/53-load-k6.sh reviews default        # 되돌린다(받은 상품만). 측정이 끝나면 꼭
#   ./ops/53-load-k6.sh reviews status         # 지금 값
#
#   ./ops/53-load-k6.sh limits load [초당 [버스트]]   # 게이트웨이 기본 유입 제한을 잠깐 올린다(기본 2000 · 4000) — 실습 클러스터만
#   ./ops/53-load-k6.sh limits default         # 되돌린다(20 · 40). 측정이 끝나면 꼭 — 올린 채면 ops/06 스모크의 429 확인이 실패한다
#   ./ops/53-load-k6.sh limits status          # 지금 값
#
#   ./ops/53-load-k6.sh bulkhead load [동시 수]   # 게이트웨이 격벽(회로마다 · 파드마다 동시 호출 상한)을 잠깐 바꾼다(기본 50, 5 ~ 200 — 운영값 25) — 실습 클러스터만,
#                                              # 대기는 0 그대로(gateway application-local.yml — 이벤트 루프를 막는다). 확인은 resilience4j_bulkhead_max_allowed_concurrent_calls
#   ./ops/53-load-k6.sh bulkhead default       # 되돌린다(25). 측정이 끝나면 꼭(ops/28 이 남은 것을 알린다)
#   ./ops/53-load-k6.sh bulkhead status        # 지금 값
#
#   ./ops/53-load-k6.sh pool load [크기 [서비스]]  # 서비스의 DB 커넥션 풀을 잠깐 키운다(기본 10 · catalog-service) — 실습 클러스터만,
#                                              # DB 의 max_connections 안에 드는지 먼저 센다. 파드가 다시 뜬다(데움 1분)
#   ./ops/53-load-k6.sh pool default [서비스]   # 되돌린다(DB_POOL_SIZE 없음 = 5)
#   ./ops/53-load-k6.sh pool status            # 지금 값(서비스마다)
#
#   ./ops/53-load-k6.sh outbox load [간격ms [묶음]]   # user-service 아웃박스 폴러를 잠깐 빠르게(기본 1000ms · 묶음 100, 묶음 ≤ 1000) — 실습 클러스터만,
#                                              # ops/48 로 넣은 데모 사용자의 user-created 를 빨리 흘린다(docs/79 §4). 파드가 다시 뜬다
#   ./ops/53-load-k6.sh outbox default         # 되돌린다(10000ms · 100). 다 나간 뒤에 — 흘리는 동안은 측정하지 않는다
#   ./ops/53-load-k6.sh outbox status          # 지금 값 · 밀린 user-created(STARTED · FAILED) · 지금 속도로 남은 시간
#
#   ./ops/53-load-k6.sh replicas load [수 [서비스…]]  # 레플리카를 그 수로 고정한다(기본 3 · catalog-service gateway-server) — 실습 클러스터만,
#                                              # HPA 최소 = 최대 = 수(늘리기 · 줄이기 모두), 노드에 CPU · 메모리 요청 여유가 있는지 먼저 센다
#   ./ops/53-load-k6.sh replicas default [서비스…]   # 되돌린다(HPA 최소 · 최대는 k8s/70, HPA 없는 서비스는 demo 오버레이 값)
#   ./ops/53-load-k6.sh replicas max <수> [서비스…]   # HPA 최대만 올린다(최소 · 지금 레플리카 그대로 — 늘리는 것은 HPA) — spike 에서
#                                              # HPA 가 따라가는 동안을 잴 때. 요청 여유는 최대까지 늘었을 때로 센다. 되돌리기는 replicas default
#   ./ops/53-load-k6.sh replicas status [서비스…]    # 지금 레플리카 · 준비 · HPA(기본 catalog-service gateway-server — 2026-11-24 전에는
#                                              # 이름을 줘도 그 둘만 보였다: order 측정 전에 cart · coupon · user 를 확인할 수 없었다)
#
#   ./ops/53-load-k6.sh jvm load [서비스…] [gc=serial|parallel|g1|z|shenandoah] [heap=25~75] [cpu=1|2|1500m …] [gclog=1] [xms=1] [vt=0|1] [pinning=1] [coh=1] [jfr=1]
#                                              # coh=1 — Compact Object Headers(-XX:+UseCompactObjectHeaders, JDK 25 의 제품 기능 JEP 519). 파드의 JRE 가
#                                              #   25 아래면 거절한다(21 은 모르는 옵션으로 JVM 이 뜨지 않는다) — JRE 25 이미지는 docs/75 §7
#                                              # JVM 측정용 설정을 잠깐(docs/92 §4-3 X-2 ~ X-5) — 실습 클러스터만. 기본 서비스 catalog-service
#                                              # gateway-server. 원래 값(JAVA_OPTS · JVM_MAX_RAM_PERCENTAGE · CPU 한도)을 Deployment 주석에 적어 두고
#                                              # 바꾼다(한 번의 롤아웃). 다시 load 하면 원래 값 위에 새로 — 겹쳐 쌓지 않는다. 확인은 ops/60-jvm-facts.sh
#                                              # xms=1 — 첫 힙 = 최대 힙(-XX:InitialRAMPercentage = heap 비율, 없으면 이미지 기본 50).
#                                              # 🐛 2026-11-28 실습: 새로 뜬 gateway(Serial · 첫 힙 12M)가 계단 200 에서 힙을 늘리며 Full GC 를
#                                              # 몇 초마다 — 503 2분(docs/92 §5-3-2). 그 원인이 힙 늘리기인지 가른다
#   ./ops/53-load-k6.sh jvm default [서비스…]   # 주석의 원래 값으로 되돌리고 주석을 지운다. 측정이 끝나면 꼭(ops/28 이 남은 것을 알린다)
#   ./ops/53-load-k6.sh jvm status             # 측정용 JVM 설정이 걸린 서비스와 지금 값
#   ./ops/53-load-k6.sh jvm startup [서비스…]  # 파드마다 JRE 판 · 컨테이너 시작 → Ready 초 · Spring 'Started … in N seconds'(읽기만 — 운영도 된다)
#                                              #   JDK 판 비교(docs/75 §7)의 기동 · 데우기 시간, HPA 로 늘어난 파드가 손님을 받기까지(docs/107 §7)
#
#   ./ops/53-load-k6.sh logs                   # 게이트웨이 파드의 로그를 지금 남긴다(~/.ecommerce-msa/gateway-logs, 폴백 예외별 수) — limits · replicas 가 바꾸기 전에도
#
#   ./ops/53-load-k6.sh report                 # 결과 모아 보기: 모든 회차 한 줄씩 + 가장 최근 회차의 요약
#   ./ops/53-load-k6.sh report <폴더|이름>...   # 그 회차들의 요약(엔드포인트별 응답 시간 · 실패율 · 조건)
#   ./ops/53-load-k6.sh report all             # 모든 회차의 요약
#   ./ops/53-load-k6.sh report merge <폴더>…    # 부하 VM 여러 대(SPLIT)의 같은 회차를 합쳐 본다(다른 VM 의 폴더를 이 기계로 복사해 와서)
#
#   운영 읽기 천장(docs/91 §4-2) — 운영 노드에서, 클러스터 안 k6 Job(ops/tools/k6-job.sh)이 게이트웨이로 바로(Cloudflare 를 거치지 않는다):
#     PROD_READONLY=1 K6=ops/tools/k6-job.sh GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000 CLIENT_IPS=2000 \
#       PROM=http://localhost:9090 CEILING_RATES=5,10,20,40,80 ./ops/53-load-k6.sh ceiling browse
#     운영 클러스터(APP_PUBLIC_URL 이 운영 주소)에서는 이 모드로만 돈다: browse 만 · 클러스터 안 주소 · 손님 IP 흉내 ·
#     도착률 ≤ PROD_MAX_RATE · 백업 시간대(02:45 ~ 05:15 UTC) 거절 · 측정 동안 Alertmanager 묵음(끝나면 푼다)
#
#   ./ops/53-load-k6.sh ceiling browse         # 천장 찾기(docs/91 §4 · docs/89 단계 0): 도착률을 계단(CEILING_RATES)으로 올리며 계단마다 browse 를
#                                              # 한 번씩 돌리고, SLO(p99 · 5xx 비율)가 깨지는 계단에서 멈춘다 → ceiling.md: 계단마다 요청/초 · p99 · 5xx ·
#                                              # 서비스별 파드당 요청/초 · CPU · DB 커넥션 대기 · Kafka 지연 · GC(종류 · 부담 · 정지 · 할당 · GC 뒤 힙) · 막힌 곳 후보. order · mixed 도 같다
#
#   RATE=200 ./ops/53-load-k6.sh browse        # 최고 도착률(초당 반복) 바꾸기
#   STAGES="1m:50,3m:50,1m:0" ./ops/53-load-k6.sh order   # 단계를 직접(길이:목표 도착률, 쉼표로)
#   PRODUCTS=1000000 RATE=50 ./ops/53-load-k6.sh browse   # 데이터 규모 모드 — ops/44 로 넣은 범위 전체에서 상세 · 깊은 쪽 · 이름 검색
#
# 환경 변수(기본값):
#   GATEWAY=https://shop.lab        # 데모 클러스터 입구. 운영 주소(ysyproject.com)는 거절한다
#   CA_FILE=~/.ecommerce-msa/demo/certs/ca.crt   # 데모 CA — 검증을 끄지 않고 이 CA 를 믿는다(SSL_CERT_FILE)
#   USERS=100  ID_OFFSET=0          # order 가 쓰는 데모 계정 demo<번호>@demo.invalid 범위(ops/48 과 같은 번호)
#   LOGIN_IPS=<USERS>               # setup 의 로그인만 계정마다 다른 손님 IP(198.18.128.0 ~) — 로그인 경로 제한(초당 1 · IP)을 IP 마다 나눠
#                                   #   계단마다 ~4분이던 로그인이 사라진다. 0 이면 예전처럼 한 IP · 초당 1(2026-11-25)
#   PASSWORD_FILE=~/.ecommerce-msa/demo-users.password   # 데모 비밀번호(ops/48). 화면 · 명령줄에 나오지 않는다
#   RATE · STAGES · DURATION        # 부하 모양(시나리오 기본값은 ops/k6/<시나리오>.js 맨 위)
#   ALLOW_RATE_LIMIT=1              # 유입 제한을 올리지 않은 채 돌린다(제한 자체를 잴 때) — 없으면 시작 전 확인이 429 에서 멈춘다
#   PRODUCTS  PRODUCT_ID_OFFSET=1000000  DEEP_PAGES=50  NAME_SEARCH=0.2   # browse · spike 의 데이터 규모 모드(docs/83 §2.1)
#   SPREAD=1  NAME_PAGES=50  FILTER_SEARCH=0   # 데이터 규모 모드에서 검색 조합을 넓혀 캐시 밖을 잰다(깊은 쪽 기본 1000) · 필터 검색 비율
#   BROWSE_MIX=origin | 'product_cold:81,search_deep:14,product:3'   # browse 의 반복 한 번 = 비중대로 요청 하나(ops/k6/browse-mix.js,
#                                    docs/91 §4-1-2) — origin = 앞단 캐시 뒤 원본에 남는 모양. 도착률이 요청/초가 된다(계단을 그만큼 크게)
#   RAMP=2m  HOLD=5m  PROBE_RATE=5  PROBE_P99_MS=300   # connections(연결 상한, docs/91 §4-1-3) — USERS = 열어 둘 SSE 수. 계정은
#                                    USERS + 탐침 VU 몫(최소 20) · RAMP + HOLD ≤ 14분(액세스 토큰 15분), 실습만
#   REVIEW_RATE=1                   # mixed 의 리뷰 쓰기(초당) — 계정은 USERS · ID_OFFSET 에서(리뷰 VU 수만큼 로그인)
#   CONTENTION_PRODUCT  STOCK  ROUNDS=3  HOLD_SECONDS=20  ROUND_GAP_SECONDS=10   # contention(stock set 이 알려 준다, USERS 기본 50)
#   RELEASE_HELD=1                  # stock set 이 그 상품의 살아 있는 예약도 푼다(중간에 끊긴 회차의 입금 대기)
#   CLIENT_IPS=0                    # 손님 IP 흉내(docs/83 §2.6): VU 마다 CF-Connecting-IP(198.18.0.0/15) — 유입 제한이 손님마다(limits load 없이)
#   ENGINE=es                       # 회차 기록에 검색 엔진을 적는다(부하 VM 에는 kubectl 이 없다 — search es 를 했으면)
#   SPLIT=i/n  START_AT=<UTC 시각>   # 부하 VM n 대 중 i 번째: RATE(전체)를 n 으로 나누고 계정 · 손님 IP 를 겹치지 않게, START_AT 에 함께 시작
#   OUT=./load-results              # 결과 폴더 — <시나리오>-<UTC 시각>/ 아래 summary.json · summary.txt · meta.txt
#   PROM_RW=http://<obs-vm>:9090/api/v1/write   # 주면 k6 지표를 Prometheus 로도(그라파나에서 서버 지표와 같은 시간축)
#   PROM=http://<obs-vm>:9090  PROM_ENV=demo     # 레플리카(시작 · 측정 중 최대 · 끝)를 Prometheus 에서 읽어 meta.txt 에(없으면 PROM_RW 에서)
#   K6=k6                          # k6 실행 파일(https://grafana.com/docs/k6/latest/set-up/install-k6/) — 클러스터 안 Job 으로는 K6=ops/tools/k6-job.sh
#   PROD_READONLY=1  PROD_MAX_RATE=200  ALERTMANAGER=http://localhost:9093  SILENCED=1   # 운영 읽기 천장(위) — SILENCED=1 은 묵음을 손으로 걸었을 때만
#   PROM_MATCH='environment="demo"'   # 서버 지표 선택자(기본은 PROM_ENV 로, 운영 읽기에서는 job="spring-actuator" — 운영 지표에는 environment 라벨이 없다)
#   CEILING_RATES=10,20,50,100,200,400  CEILING_HOLD=3m  CEILING_RAMP=30s   # ceiling 의 계단(초당 반복) · 계단마다 유지 · 올리는 시간
#   ceiling 은 PROM 이 없으면 시작하지 않는다(서버 쪽 숫자 없이 k6 쪽만 남기려면 CEILING_NO_PROM=1)
#   PROM=… ./ops/53-load-k6.sh ceiling rejudge <결과 폴더>   # 끝난 ceiling 의 서버 쪽 숫자를 그 계단들의 유지 구간으로 Prometheus 에 다시 묻는다
#                                                            # (PROM 을 빠뜨린 회차 — 원래 ceiling.md · ceiling.jsonl 은 .orig 로 남긴다)
#   CEILING_P99_MS  CEILING_MAX_5XX=0.001   # ceiling 의 SLO(docs/91 §2) — p99 기본은 browse · mixed 300(catalog-browse 경계 — 목록 · 검색도
#                                  # 이 기준이라 보수적) · order 1000(order-create — order_create 요청만). 5xx 비율은 목표 가용성 99.9% 의 예산
#   CEILING_TARGET_RPS             # 처리량 목표(요청/초, docs/91 §2-5) — browse · mixed 기본 1000(평시 피크), order 는 없음. 천장과 견준다
#   CEILING_GC_OVERHEAD=0.10       # 막힌 곳 후보로 적는 GC 부담(jvm_gc_overhead, 0 ~ 1) — 1 코어 파드는 SerialGC(docs/91 §4-3)
#   CEILING_ES_CHECK=0             # browse · mixed 의 사전 점검을 건너뛴다 — 기본은 이름 검색이 ES 로 가는데(SEARCH_ENGINE=es · 플래그 es > 0)
#                                  # 색인 product-alias 가 비었으면 k6 전에 멈춘다(그대로 재면 PostgreSQL 폴백의 지연이 천장이 된다)
#
# 🔒 데모 계정은 모두 같은 비밀번호다 — 파일에서 읽어 k6 의 환경 변수로만 넘긴다(ps 에 보이는 명령줄 인자가 아니다).
#    결과 파일에는 비밀번호 · 토큰을 쓰지 않는다.
# ⚠️ 절대 수치는 이 실습 클러스터(데스크톱 한 대 위 VM)에서만 뜻이 있다. 이력서 · 문서에는 "실습 클러스터 기준" 을 함께 적는다.
#    측정 중에는 CI 러너를 멈춘다 — 같은 CPU 를 나눠 쓴다.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
K6_DIR="$HERE/k6"
K6="${K6:-k6}"
GATEWAY="${GATEWAY:-https://shop.lab}"
CA_FILE="${CA_FILE:-$HOME/.ecommerce-msa/demo/certs/ca.crt}"
USERS="${USERS:-100}"
ID_OFFSET="${ID_OFFSET:-0}"
PASSWORD_FILE="${PASSWORD_FILE:-$HOME/.ecommerce-msa/demo-users.password}"
OUT="${OUT:-./load-results}"
APP_NS="${APP_NS:-ecommerce}"

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 1; }   # 머리 주석 전체 ／ [JA] 冒頭コメント全体

SCENARIO="${1:-}"
case "$SCENARIO" in
    browse|daily|order|spike|smoke|mixed|contention|connections|limits|bulkhead|pool|outbox|replicas|jvm|reviews|stock|search|logs|report|ceiling) ;;
    *) usage ;;
esac

# ── 유입 제한 — 측정하는 동안만 ──────────────────────────────────────────
#
# 비로그인 요청(카탈로그 읽기)은 버킷 키가 IP 다. 데모에는 Cloudflare 가 없어 모든 바깥 요청이 Traefik 파드 IP 하나로 보이고,
# 그 버킷(초당 20 · 버스트 40)을 모든 손님이 나눠 쓴다 — 그대로 재면 결과는 "초당 20 에서 429" 뿐이다. 그래서 측정하는 동안만
# 게이트웨이의 기본 제한을 올린다(GATEWAY_RATE_LIMIT_*, gateway application-local.yml — 기본값은 그대로). 로그인 제한(초당 1)은
# 바꿀 수 없다. 운영 클러스터에는 하지 않는다: 이 클러스터의 APP_PUBLIC_URL 이 운영 주소면 거절한다.
# [JA] ── 流入制限 — 計測の間だけ ── 非ログインの要求(カタログ読み取り)はバケットのキーが IP である。デモには Cloudflare がなく、
#      すべての外部要求が Traefik Pod の IP 一つに見え、そのバケット(毎秒 20・バースト 40)を全客が分け合う — そのまま測ると結果は
#      「毎秒 20 で 429」だけになる。そこで計測の間だけゲートウェイの既定の制限を上げる(GATEWAY_RATE_LIMIT_*、gateway
#      application-local.yml — 既定値はそのまま)。ログイン制限(毎秒 1)は変えられない。本番クラスタにはしない: このクラスタの
#      APP_PUBLIC_URL が本番アドレスなら拒否する。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# [JA] 計測の間だけゲートウェイの既定の流入制限を上げる。本番クラスタでは拒否する。ログイン制限は変えられない。
# 실습 클러스터인가 — 측정용 예외(kubectl set env)를 운영에 걸지 않는다. 이 클러스터의 APP_PUBLIC_URL 이 운영 주소거나 비어 있으면 멈춘다.
lab_cluster_or_die() {   # lab_cluster_or_die <무엇을 바꾸려는지> ／ [JA] lab_cluster_or_die <何を変えようとしているか>
    command -v kubectl >/dev/null 2>&1 || die "kubectl 이 필요하다"
    local url
    url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config 를 읽지 못했다 — kubectl 컨텍스트가 실습 클러스터인지"
    case "$url" in
        *ysyproject.com*) die "운영 클러스터다(APP_PUBLIC_URL=$url) — $1 은 바꾸지 않는다" ;;
        "") die "APP_PUBLIC_URL 이 비어 있다 — 실습 클러스터(데모 오버레이)인지 확인할 수 없다" ;;
    esac
    PUBLIC_URL="$url"
}

# ── 운영 읽기 천장(docs/91 §4-2) ─────────────────────────────────────────────
#
# 운영 클러스터에는 읽기만, 클러스터 안에서, 상한을 두고. 운영 노드는 한 대라(데이터 계층까지) 천장을 넘기면 사이트 전체가 같이 느려진다 —
# 그래서 계단은 낮게 시작하고 SLO 가 깨지는 첫 계단에서 멈추는 ceiling 으로 잰다. 쓰기 시나리오(order · mixed · contention)는 운영
# 데이터(주문 · 재고 · 쿠폰)를 남기므로 거절한다. Cloudflare 를 거치면 엣지가 CF-Connecting-IP 를 덮어써 한 IP 의 유입 제한(초당 20)만 잰다 —
# 클러스터 안에서 게이트웨이로 바로 보내고 손님 IP 흉내(CLIENT_IPS)로 버킷을 나눈다(운영 제한 설정은 바꾸지 않는다).
# [JA] ── 本番の読み取り天井(docs/91 §4-2) ── 本番クラスタには読み取りだけ、クラスター内から、上限付きで。本番ノードは一台なので
#      (データ層まで)天井を超えるとサイト全体が一緒に遅くなる — そこで階段は低く始め、SLO が破れる最初の段で止まる ceiling で測る。
#      書き込みシナリオ(order・mixed・contention)は本番データ(注文・在庫・クーポン)を残すので拒否する。Cloudflare を経由すると
#      エッジが CF-Connecting-IP を上書きし、一つの IP の流入制限(毎秒 20)しか測れない — クラスター内からゲートウェイへ直接送り、
#      客の IP の模倣(CLIENT_IPS)でバケットを分ける(本番の制限設定は変えない)。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
# [JA] 本番は読み取りだけ、クラスター内から、上限付きで。書き込みシナリオは本番データを残すので拒否する。
cluster_public_url() {   # 지금 kubectl 컨텍스트의 APP_PUBLIC_URL(못 읽으면 빈 값) ／ [JA] 今の kubectl コンテキストの APP_PUBLIC_URL(読めなければ空)
    command -v kubectl >/dev/null 2>&1 || return 0
    kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null || true
}
is_prod_url() { case "${1:-}" in *ysyproject.com*) return 0 ;; esac; return 1; }

prod_readonly_guard() {   # prod_readonly_guard <시나리오> <이번에 걸 최고 도착률> ／ [JA] prod_readonly_guard <シナリオ> <今回かける最高到着率>
    local scenario="$1" rate="$2" host hhmm
    [ "${PROD_READONLY:-}" = "1" ] || die "운영 클러스터다 — 부하는 PROD_READONLY=1 의 읽기 천장으로만(docs/91 §4-2)"
    case "$scenario" in
        browse) ;;
        daily) [ -z "${DURATION:-}" ] && [ -z "${WARMUP:-}" ] || die "운영의 daily 는 길이가 고정이다(데움 1분 + 측정 9분 — docs/106 §2) — DURATION · WARMUP 을 빼고" ;;
        *) die "운영에서는 browse · daily(읽기)만 — $scenario 는 운영 데이터(주문 · 재고 · 쿠폰 · 리뷰)를 남긴다" ;;
    esac
    host="$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')"
    case "$host" in
        gateway-server|gateway-server.*.svc|gateway-server.*.svc.cluster.local) ;;
        *) die "운영 읽기는 클러스터 안 게이트웨이로만(GATEWAY=https://gateway-server.$APP_NS.svc.cluster.local:8000) — 지금 $host. Cloudflare 를 거치면 한 IP 의 유입 제한만 잰다" ;;
    esac
    [ "$(basename "$K6")" = "k6-job.sh" ] || die "운영 읽기는 클러스터 안 Job 으로(K6=ops/tools/k6-job.sh) — 노드에서는 클러스터 주소가 풀리지 않고, 노드의 k6 는 서버와 CPU 를 다툰다"
    [[ "${CLIENT_IPS:-0}" =~ ^[0-9]+$ ]] && [ "${CLIENT_IPS:-0}" -ge 100 ] \
        || die "운영 읽기는 손님 IP 흉내로(CLIENT_IPS ≥ 100) — 운영 유입 제한(초당 20 / IP)을 바꾸지 않는다"
    [[ "$rate" =~ ^[1-9][0-9]*$ ]] || die "운영 읽기는 도착률을 정수로 정한다(RATE 또는 CEILING_RATES)"
    [ "$rate" -le "${PROD_MAX_RATE:-200}" ] || die "도착률 $rate > PROD_MAX_RATE(${PROD_MAX_RATE:-200}) — 운영은 한 대다, 상한을 올리려면 PROD_MAX_RATE 로 명시"
    hhmm="${UTC_HHMM:-$(date -u +%H%M)}"
    if [ "$((10#$hhmm))" -ge 245 ] && [ "$((10#$hhmm))" -le 515 ]; then
        die "백업 · 정리 시간대(02:45 ~ 05:15 UTC — postgres-backup 03:00 · mongo 04:00 · 원장 정리 04:40 ~)다 — 피해서 다시"
    fi
}

# Alertmanager 묵음 — 측정 동안만. 만들면 PROD_SILENCE_ID, 끝나면(EXIT) 푼다. 못 만들면 SILENCED=1(손으로 걸었다) 없이는 멈춘다.
# [JA] Alertmanager のサイレンス — 計測の間だけ。作れたら PROD_SILENCE_ID、終われば(EXIT)解除する。作れなければ SILENCED=1(手でかけた)なしでは止まる。
PROD_SILENCE_ID=""
# 천장 측정은 넘는 것이 목적이라 SLO · 5xx · 탐침까지 묵음, 매일 시험(daily)은 지연 경보만 — 오류 · 탐침 · ServiceDown · DLT · 결제는
# 묵음 밖(합성 부하가 진짜 사고를 가리지 않게, docs/106 §3). [JA] 天井測定は SLO · 5xx まで、毎日の試験は遅延アラートだけをサイレンス。
SILENCE_CEILING='Slo.*|SiteProbeDown|High5xxRate|HighP99Latency|KafkaConsumerLagHigh|CircuitBreakerOpen'
SILENCE_DAILY='HighP99Latency|SloLatencyBudgetBurnFast|SloLatencyBudgetBurnSlow'
prod_silence_start() {   # prod_silence_start <분> [경보 이름 정규식]
# [JA] prod_silence_start <分> [アラート名の正規表現]
    local minutes="$1" matcher="${2:-$SILENCE_CEILING}" am="${ALERTMANAGER:-http://localhost:9093}" body comment
    if [ "$matcher" = "$SILENCE_DAILY" ]; then comment="매일 트래픽 시험(docs/106) — 지연 경보만"; else comment="운영 읽기 천장 측정(docs/91 §4-2)"; fi
    body="$(python3 -I -c '
import json, sys, datetime
m = int(sys.argv[1]); now = datetime.datetime.now(datetime.timezone.utc)
print(json.dumps({"matchers": [{"name": "alertname", "isRegex": True, "isEqual": True, "value": sys.argv[2]}],
    "startsAt": now.isoformat(), "endsAt": (now + datetime.timedelta(minutes=m)).isoformat(),
    "createdBy": "ops/53 prod-readonly", "comment": sys.argv[3]}))' "$minutes" "$matcher" "$comment")"
    PROD_SILENCE_ID="$(curl -fsS --max-time 10 -X POST -H 'Content-Type: application/json' -d "$body" "$am/api/v2/silences" 2>/dev/null \
        | python3 -I -c 'import json,sys; print(json.load(sys.stdin).get("silenceID",""))' 2>/dev/null || true)"
    if [ -n "$PROD_SILENCE_ID" ]; then
        info "Alertmanager 묵음 $PROD_SILENCE_ID — ${minutes}분($matcher), 끝나면 푼다"
        trap prod_silence_end EXIT
    elif [ "${SILENCED:-}" = "1" ]; then
        warn "Alertmanager($am)에 묵음을 만들지 못했다 — SILENCED=1(손으로 걸었다)로 진행"
    else
        die "Alertmanager($am)에 묵음을 만들지 못했다 — 운영 노드에서 ALERTMANAGER=http://localhost:9093, 또는 손으로 걸고 SILENCED=1"
    fi
}
prod_silence_end() {
    [ -n "$PROD_SILENCE_ID" ] || return 0
    curl -fsS --max-time 10 -X DELETE "${ALERTMANAGER:-http://localhost:9093}/api/v2/silence/$PROD_SILENCE_ID" >/dev/null 2>&1 \
        && info "묵음 $PROD_SILENCE_ID 를 풀었다" || warn "묵음 $PROD_SILENCE_ID 를 풀지 못했다 — Alertmanager 화면에서 Expire"
    PROD_SILENCE_ID=""
}

# 서버 지표 선택자 — 실습은 environment 라벨, 운영 노드의 Prometheus 는 environment 가 없다(metrics-agent 가 붙이지 않는다)
# [JA] サーバー指標のセレクター — 実習は environment ラベル、運用ノードの Prometheus には environment がない(metrics-agent が付けない)
prom_match() {
    if [ -z "${PROM_MATCH:-}" ]; then
        if [ "${PROD_READONLY:-}" = "1" ]; then PROM_MATCH='job="spring-actuator"'; else PROM_MATCH="environment=\"${PROM_ENV:-demo}\""; fi
    fi
    [[ "$PROM_MATCH" =~ ^[a-z_]+=\"[a-z0-9_.-]+\"$ ]] || die "PROM_MATCH 는 라벨=\"값\" 하나(예 job=\"spring-actuator\")"
}

prod_confirm() {   # 운영이다 — YES=1 이 아니면 묻는다 ／ [JA] 運用である — YES=1 でなければ尋ねる
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "운영 부하 — 확인할 터미널이 없다. YES=1 로 명시"
    local a; read -r -p "  운영 클러스터에 읽기 부하를 건다($1). 진행할까? [y/N] " a
    [[ "$a" =~ ^[yY]$ ]] || die "그만둔다"
}

# ── 게이트웨이 로그 — 파드가 바뀌기 전에 ─────────────────────────────────
#
# 🐛 2026-10-18: 캐시 후 회차의 503 10,281건이 무엇인지(벌크헤드 · 회로 차단기 · 시간 초과) 폴백 로그로 세려 했는데 0 이었다 — 측정이 끝나고
# 부른 `limits default` 의 롤링이 측정 때의 게이트웨이 파드를 지워 로그가 함께 사라졌다(지표로 벌크헤드임은 알았지만 예외 종류 · 메시지는 없었다).
# 그래서 게이트웨이 파드를 바꾸는 명령(limits load · default, replicas 의 게이트웨이)은 바꾸기 **전에** 파드마다 로그 전체를 남긴다 — `logs` 로 언제든.
# 폴백 로그(FallbackController: "Fallback triggered. Exception: <클래스>: …")를 예외별로 센 요약도 함께. 로그에는 토큰 · 이메일이 없지만(보안 경로 로그 규칙)
# 운영자 기계의 0700 폴더에만 둔다.
# [JA] ── ゲートウェイのログ — Pod が入れ替わる前に ── 🐛 2026-10-18: キャッシュ後の回の 503 10,281 件が何か(バルクヘッド・
#      サーキットブレーカー・タイムアウト)をフォールバックログで数えようとしたら 0 だった — 計測後に呼んだ `limits default` の
#      ローリングが計測時のゲートウェイ Pod を消し、ログも一緒に消えた(指標でバルクヘッドだとは分かったが、例外の種類・メッセージはなかった)。
#      そこでゲートウェイ Pod を変えるコマンド(limits load・default、replicas のゲートウェイ)は変える前に Pod ごとにログ全体を残す —
#      `logs` でいつでも。フォールバックログ(FallbackController: "Fallback triggered. Exception: <クラス>: …")を例外別に数えた要約も一緒に。
#      ログにトークン・メールはないが(セキュリティ経路のログ規則)、運用者の機械の 0700 フォルダーにだけ置く。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
# [JA] ゲートウェイの Pod を入れ替える前にログを残す — 以前は limits default のローリングで計測時の Pod とログが消え、503 の内訳を数えられなかった。
GATEWAY_LOG_DIR="${GATEWAY_LOG_DIR:-$HOME/.ecommerce-msa/gateway-logs}"
save_gateway_logs() {   # save_gateway_logs <이유> ／ [JA] save_gateway_logs <理由>
    local pods p dir f old
    pods="$(kubectl -n "$APP_NS" get pods -l app=gateway-server -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null || true)"
    if [ -z "$pods" ]; then
        warn "게이트웨이 파드가 없다 — 로그를 남기지 않는다"
        return 0
    fi
    dir="$GATEWAY_LOG_DIR/$(date -u +%Y%m%dT%H%M%SZ)-$1"
    old="$(umask)"; umask 077
    mkdir -p "$dir"
    for p in $pods; do
        for f in "" previous; do   # 재시작한 컨테이너는 앞 로그도 ／ [JA] 再起動したコンテナは前のログも
            kubectl -n "$APP_NS" logs "$p" ${f:+--previous} --tail=-1 --timestamps > "$dir/$p${f:+.$f}.log" 2>/dev/null || true
            if [ -s "$dir/$p${f:+.$f}.log" ]; then gzip -f "$dir/$p${f:+.$f}.log"; else rm -f "$dir/$p${f:+.$f}.log"; fi
        done
    done
    {
        echo "reason=$1 saved_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ) pods=$(echo $pods)"
        for f in "$dir"/*.log.gz; do
            [ -e "$f" ] || continue
            echo "== $(basename "$f" .log.gz) 줄 $(gzip -dc "$f" | wc -l | tr -d ' ') · 폴백 $(gzip -dc "$f" | grep -c 'Fallback triggered' || true)"
            gzip -dc "$f" | grep -o 'Fallback triggered\. Exception: [A-Za-z0-9_.$]*' | sed 's/.*Exception: //' | sort | uniq -c | sort -rn | sed 's/^/   /' || true
        done
        echo "== 모든 파드 — 폴백 예외별"
        for f in "$dir"/*.log.gz; do [ -e "$f" ] && gzip -dc "$f"; done | grep -o 'Fallback triggered\. Exception: [A-Za-z0-9_.$]*' \
            | sed 's/.*Exception: //' | sort | uniq -c | sort -rn | sed 's/^/   /' || true
    } > "$dir/summary.txt"
    umask "$old"
    info "게이트웨이 로그를 남겼다($1, 파드 $(echo $pods | wc -w | tr -d ' ')개): $dir"
    sed -n '/^== 모든 파드/,$p' "$dir/summary.txt"
}

cmd_limits() {
    lab_cluster_or_die "유입 제한"
    local url="$PUBLIC_URL"
    case "${2:-status}" in
        load|default) save_gateway_logs "limits-${2}" ;;
    esac
    case "${2:-status}" in
        load)
            local r="${3:-2000}" b="${4:-}"
            [ -n "$b" ] || b=$(( r * 2 ))
            [[ "$r" =~ ^[1-9][0-9]*$ && "$b" =~ ^[1-9][0-9]*$ ]] || die "초당 · 버스트는 1 이상의 정수"
            [ "$b" -ge "$r" ] || die "버스트는 초당 이상"
            info "게이트웨이 기본 유입 제한 → 초당 $r · 버스트 $b ($url) — 끝나면 ./ops/53-load-k6.sh limits default"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH="$r" GATEWAY_RATE_LIMIT_BURST="$b" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        default)
            info "게이트웨이 기본 유입 제한 → 기본값(초당 20 · 버스트 40)"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH- GATEWAY_RATE_LIMIT_BURST- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        status)
            local cur
            cur="$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep '^GATEWAY_RATE_LIMIT_' || true)"
            if [ -n "$cur" ]; then echo "$cur"; else echo "기본값(초당 20 · 버스트 40)"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "limits" ]; then
    cmd_limits "$@"
    exit 0
fi

# ── 게이트웨이 격벽 — 측정하는 동안만 ──────────────────────────────────────
#
# 격벽(resilience4j bulkhead, 회로 차단기 이름마다 · 게이트웨이 파드마다)의 동시 호출 상한은 GATEWAY_BULKHEAD_MAX_CONCURRENT(기본 25 —
# 2026-10-18 실습에서 25 · 100 을 재서 정함, docs/83 §5). 2026-11-23 운영 읽기 천장(docs/95 §5-2)은 이 25 가 막았다(CPU · 풀 · 디스크는 여유)
# — 다른 상한을 실습에서 번갈아 재려고 둔다(docs/92 §4-1: 설정은 ops/53 모드로만). 대기(max-wait-duration)는 0 그대로 — 대기는 부른
# 스레드(Netty · Lettuce 이벤트 루프)를 막는다. 운영 클러스터는 거절한다. 게이트웨이 파드가 다시 뜨므로 그 전 로그를 남긴다(limits 와 같다).
# [JA] 計測の間だけゲートウェイのバルクヘッド(同時呼び出し上限)を変える。待ちは 0 のまま。本番クラスタでは拒否する。
BULKHEAD_DEFAULT=25   # gateway-server application-local.yml 의 ${GATEWAY_BULKHEAD_MAX_CONCURRENT:25}(가드 LoadK6ScriptTest)
# [JA] gateway-server の application-local.yml の ${GATEWAY_BULKHEAD_MAX_CONCURRENT:25}(ガード LoadK6ScriptTest)
cmd_bulkhead() {
    lab_cluster_or_die "게이트웨이 격벽"
    local action="${2:-status}" n cur
    case "$action" in
        load)
            n="${3:-50}"
            [[ "$n" =~ ^[1-9][0-9]*$ ]] && [ "$n" -ge 5 ] && [ "$n" -le 200 ] \
                || die "동시 수는 5 ~ 200 — 그보다 크면 하류(catalog 1 코어) 안에 줄만 선다(docs/83 §5: 100 이 25 보다 나빴다)"
            save_gateway_logs "bulkhead-load"
            info "게이트웨이 격벽 → 동시 $n (기본 $BULKHEAD_DEFAULT · 대기 0 그대로, $PUBLIC_URL) — 게이트웨이 파드가 다시 뜬다"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT="$n" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            echo "  확인:   max(resilience4j_bulkhead_max_allowed_concurrent_calls{service=\"gateway-server\"}) = $n"
            echo "  끝나면: ./ops/53-load-k6.sh bulkhead default — 기준($BULKHEAD_DEFAULT)과 번갈아 잰다(docs/92 §4-1)"
            ;;
        default)
            save_gateway_logs "bulkhead-default"
            info "게이트웨이 격벽 → 기본값(동시 $BULKHEAD_DEFAULT) — 게이트웨이 파드가 다시 뜬다"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        status)
            cur="$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | sed -n 's/^GATEWAY_BULKHEAD_MAX_CONCURRENT=//p' || true)"
            if [ -n "$cur" ]; then echo "격벽 동시 $cur (측정용 — 되돌리기: ./ops/53-load-k6.sh bulkhead default)"; else echo "기본값(동시 $BULKHEAD_DEFAULT)"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "bulkhead" ]; then
    cmd_bulkhead "$@"
    exit 0
fi

# ── 리뷰 자격 — 측정하는 동안만 ─────────────────────────────────────────
#
# 리뷰는 받은 상품만 쓸 수 있다(review.require-purchase, 기본 켬 — docs/57 §13). 데모 계정은 받은 상품이 없어 mixed 의 리뷰가 모두 403 이다.
# 측정하는 동안만 끈다(REVIEW_REQUIRE_PURCHASE=false — 시연 환경을 위해 둔 스위치). user-service 가 다시 뜬다. 운영 클러스터는 거절한다.
# [JA] ── レビュー資格 — 計測の間だけ ── レビューは受け取った商品にだけ書ける(review.require-purchase、既定で有効 — docs/57 §13)。
#      デモアカウントは受け取った商品がないので mixed のレビューがすべて 403 になる。計測の間だけ切る(REVIEW_REQUIRE_PURCHASE=false —
#      デモ環境のために置いたスイッチ)。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
# [JA] 計測の間だけレビューの「受け取った商品のみ」確認を切る。user-service が再起動する。本番クラスタでは拒否する。
cmd_reviews() {
    lab_cluster_or_die "리뷰 자격"
    case "${2:-status}" in
        open)
            info "리뷰 자격 확인 끔 — 데모 계정이 아무 상품에나 리뷰를 쓴다($PUBLIC_URL). 끝나면 ./ops/53-load-k6.sh reviews default"
            kubectl -n "$APP_NS" set env deploy/user-service REVIEW_REQUIRE_PURCHASE=false >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        default)
            info "리뷰 자격 확인 → 기본값(받은 상품만)"
            kubectl -n "$APP_NS" set env deploy/user-service REVIEW_REQUIRE_PURCHASE- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        status)
            local cur
            cur="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep '^REVIEW_REQUIRE_PURCHASE=' || true)"
            if [ -n "$cur" ]; then echo "$cur"; else echo "기본값(받은 상품만)"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "reviews" ]; then
    cmd_reviews "$@"
    exit 0
fi

# ── 경합할 상품의 재고 — 측정하는 동안만 ──────────────────────────────────
#
# contention 은 재고가 작은 상품 하나에 손님을 몰아야 뜻이 있다(재고 100 에 손님 50 이면 경합이 아니다). 그 상품의 SKU 하나 · 모든 사이즈의
# 수량을 <수> 로 맞추고 원래 값을 운영자 기계(0700)에 남긴다 — stock restore 가 되돌린다. 운영 클러스터는 거절한다.
# 남은 수 = 수량 − 살아 있는 예약(docs/59) — 앞 회차가 중간에 끊겨 입금 대기가 남았으면 그만큼 적다(RELEASE_HELD=1 로 푼다).
# [JA] ── 競合させる商品の在庫 — 計測の間だけ ── contention は在庫の少ない商品一つに客を集めてこそ意味がある(在庫 100 に客 50 では
#      競合ではない)。その商品の SKU 一つ・全サイズの数量を <数> に合わせ、元の値を運用者の機械(0700)に残す — stock restore が戻す。
#      本番クラスタでは拒否する。残数 = 数量 − 生きている予約(docs/59) — 前の回が途中で切れて入金待ちが残っていればその分少ない
#      (RELEASE_HELD=1 で解く)。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
# [JA] 競合させる商品の在庫を計測の間だけ合わせる。元の数量を残し stock restore で戻す。本番クラスタでは拒否する。
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-productdb}"
STOCK_DIR="${STOCK_DIR:-$HOME/.ecommerce-msa/stock}"
pg() {   # pg <SQL> — 값만(머리말 없이) ／ [JA] pg <SQL> — 値だけ(ヘッダーなし)
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -tA -c "$1"
}
stock_show() {   # stock_show <상품 id> ／ [JA] stock_show <商品 id>
    pg "SELECT 'size ' || s.size_id || ' (' || coalesce(nullif(s.size, ''), '-') || ') 수량 ' || s.quantity
          || ' · 예약 ' || coalesce((SELECT sum(r.qty) FROM product.stock_reservation r WHERE r.product_id = k.product_id
               AND r.color_id = k.color_id AND r.size = s.size AND r.status = 'HELD' AND r.expires_at > now()), 0)
          FROM product.product_size s JOIN product.product_sku k ON k.skuproduct_id = s.skuproduct_id
         WHERE k.product_id = $1 ORDER BY s.size_id"
}
cmd_stock() {
    lab_cluster_or_die "재고"
    local n pid skus held saved
    case "${2:-}" in
        set)
            n="${3:-}"; pid="${4:-}"
            [[ "$n" =~ ^[1-9][0-9]{0,3}$ ]] || die "수는 1 ~ 9999"
            if [ -z "$pid" ]; then
                pid="$(pg "SELECT p.product_id FROM product.product p JOIN product.product_sku k ON k.product_id = p.product_id
                            WHERE p.status = 'ACTIVE' GROUP BY p.product_id HAVING count(*) = 1 ORDER BY p.product_id LIMIT 1")"
                [ -n "$pid" ] || die "SKU 하나인 상품이 없다 — 상품 id 를 직접"
            fi
            [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "상품 id 는 숫자"
            skus="$(pg "SELECT count(*) FROM product.product_sku WHERE product_id = $pid")"
            [ "$skus" = "1" ] || die "상품 $pid 의 SKU 가 ${skus:-0}개 — 하나인 상품만(담기 · 장바구니가 같은 SKU 를 고르는 것이 확실하다)"
            mkdir -p "$STOCK_DIR"; chmod 700 "$STOCK_DIR"
            saved="$STOCK_DIR/$pid.saved"
            if [ ! -f "$saved" ]; then   # 두 번 set 해도 처음 값을 지킨다 ／ [JA] 二度 set しても最初の値を守る
                pg "SELECT s.size_id || '=' || s.quantity FROM product.product_size s
                      JOIN product.product_sku k ON k.skuproduct_id = s.skuproduct_id WHERE k.product_id = $pid" > "$saved"
            fi
            pg "UPDATE product.product_size s SET quantity = $n FROM product.product_sku k
                 WHERE s.skuproduct_id = k.skuproduct_id AND k.product_id = $pid" >/dev/null
            held="$(pg "SELECT coalesce(sum(qty), 0) FROM product.stock_reservation
                         WHERE product_id = $pid AND status = 'HELD' AND expires_at > now()")"
            if [ "${held:-0}" != "0" ]; then
                if [ "${RELEASE_HELD:-0}" = "1" ]; then
                    pg "UPDATE product.stock_reservation SET status = 'RELEASED', updated_at = now()
                         WHERE product_id = $pid AND status = 'HELD'" >/dev/null
                    info "살아 있는 예약 ${held}개를 풀었다(RELEASE_HELD=1)"
                else
                    warn "살아 있는 예약이 ${held}개 — 남은 수는 $n − $held. 풀려면 RELEASE_HELD=1 로 다시"
                fi
            fi
            "$HERE/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1 || warn "캐시를 비우지 못했다 — ./ops/44-bulk-catalog.sh flush-cache"
            info "상품 $pid 의 재고 → $n (원래 값: $saved)"
            stock_show "$pid"
            echo
            echo "  부하 VM 에서:  CONTENTION_PRODUCT=$pid STOCK=$n USERS=50 ./ops/53-load-k6.sh contention"
            echo "  끝나면:        ./ops/53-load-k6.sh stock restore $pid"
            ;;
        show)
            pid="${3:-}"; [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "상품 id 는 숫자"
            stock_show "$pid"
            ;;
        restore)
            pid="${3:-}"; [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "상품 id 는 숫자"
            saved="$STOCK_DIR/$pid.saved"
            [ -f "$saved" ] || die "$saved 가 없다 — stock set 을 하지 않았거나 이미 되돌렸다"
            local kv sid q
            while IFS= read -r kv; do
                sid="${kv%%=*}"; q="${kv#*=}"
                [[ "$sid" =~ ^[0-9]+$ && "$q" =~ ^-?[0-9]+$ ]] || die "$saved 의 줄이 이상하다: $kv"
                pg "UPDATE product.product_size SET quantity = $q WHERE size_id = $sid" >/dev/null
            done < "$saved"
            rm -f "$saved"
            "$HERE/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1 || warn "캐시를 비우지 못했다 — ./ops/44-bulk-catalog.sh flush-cache"
            info "상품 $pid 의 재고를 되돌렸다"
            stock_show "$pid"
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "stock" ]; then
    cmd_stock "$@"
    exit 0
fi

# ── user-service 아웃박스 폴러 — 데모 사용자를 흘리는 동안만 ─────────────────────
#
# ops/48 은 사용자 행과 user-created 아웃박스 행을 SQL 로 넣는다 — 커밋 직후 릴레이(relay-on-commit)를 거치지 않아 폴러만 보낸다.
# 폴러는 레플리카당 10초에 100건(UserOutboxScheduler)이라 10만 명이면 약 2.8시간, 300만 명이면 약 83시간이다(docs/79 §4).
# 줄이는 것은 주로 **쉬는 간격**이다. 폴러는 트랜잭션 하나에서 묶음을 잠그고(FOR UPDATE SKIP LOCKED) 모두 보낸 뒤 ack 를 함께 기다린다
# (2026-11-20 — 예전에는 한 건씩 기다려 트랜잭션이 묶음 × 왕복, 브로커가 죽으면 묶음 × 10초였다). 이제 트랜잭션은 왕복 한 번 · 최악 기한
# (publish-timeout-ms 10초) 한 번이지만, 묶음이 크면 여전히 그만큼 많은 행을 잠그고 엔티티를 메모리에 올리며, 실패하면 그 묶음 전체가
# FAILED(자동 재시도 없음)나 재발행이 된다. 그래서 묶음은 1000 이하, 간격은 200ms 이상(더 짧으면 빈 조회만 는다). 운영 클러스터는 거절한다.
# [JA] ── user-service のアウトボックスのポーラー — デモユーザーを流す間だけ ── ops/48 はユーザー行と user-created のアウトボックス行を
#      SQL で入れる — コミット直後のリレー(relay-on-commit)を通らないのでポーラーだけが送る。ポーラーはレプリカあたり 10 秒に 100 件
#      (UserOutboxScheduler)なので、10 万人なら約 2.8 時間、300 万人なら約 83 時間である(docs/79 §4)。
#      縮めるのは主に休む間隔である。ポーラーは一つのトランザクションで束をロックし(FOR UPDATE SKIP LOCKED)すべて送った後に ack を
#      まとめて待つ(2026-11-20 — 以前は一件ずつ待ち、トランザクションが束 × 往復、ブローカーが死ぬと束 × 10 秒だった)。今はトランザクションは
#      往復一回・最悪で期限(publish-timeout-ms 10 秒)一回だが、束が大きければ依然その分多くの行をロックしエンティティをメモリに載せ、失敗すると
#      その束全体が FAILED(自動再試行なし)か再発行になる。そこで束は 1000 以下、間隔は 200ms 以上(もっと短いと空の照会が増えるだけ)。
#      本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
# [JA] 計測用に user-service のアウトボックスのポーラー間隔を縮める。バッチは 1000 まで(1 トランザクションでロックしてまとめて ack を待つ — ロック・メモリ・失敗の範囲)。本番クラスタでは拒否する。
OUTBOX_DEFAULT_DELAY_MS=10000   # user-service application-local.yml 의 APP_OUTBOX_FIXED_DELAY_MS 기본값(가드 LoadK6ScriptTest) ／ [JA] user-service application-local.yml の APP_OUTBOX_FIXED_DELAY_MS の既定値(ガード LoadK6ScriptTest)
OUTBOX_DEFAULT_BATCH=100        # 같은 파일의 APP_OUTBOX_BATCH_SIZE 기본값 ／ [JA] 同じファイルの APP_OUTBOX_BATCH_SIZE の既定値
outbox_env() {   # outbox_env <이름> → user-service Deployment 에 적힌 값(없으면 빈 값) ／ [JA] outbox_env <名前> → user-service Deployment に書かれた値(なければ空)
    kubectl -n "$APP_NS" get deploy user-service -o jsonpath="{.spec.template.spec.containers[0].env[?(@.name==\"$1\")].value}" 2>/dev/null || true
}
outbox_backlog() {   # 밀린 user-created — "상태 건수" 줄(못 읽으면 빈 값) ／ [JA] 滞留した user-created — 「状態 件数」の行(読めなければ空)
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -X -U "$PG_USER" -d "${USER_DB:-userdb}" -v ON_ERROR_STOP=1 -tA -F ' ' -c \
        "SELECT outbox_status, count(*) FROM users.outbox_event WHERE event_type = 'user-created' AND outbox_status IN ('STARTED', 'FAILED') GROUP BY 1 ORDER BY 1" \
        2>/dev/null || true
}
cmd_outbox() {
    lab_cluster_or_die "아웃박스 폴러"
    local action="${2:-status}" delay batch reps
    case "$action" in
        load)
            delay="${3:-1000}"; batch="${4:-$OUTBOX_DEFAULT_BATCH}"
            [[ "$delay" =~ ^[1-9][0-9]*$ ]] && [ "$delay" -ge 200 ] && [ "$delay" -le "$OUTBOX_DEFAULT_DELAY_MS" ] \
                || die "간격은 200 ~ $OUTBOX_DEFAULT_DELAY_MS ms — 더 짧으면 빈 조회만 는다"
            [[ "$batch" =~ ^[1-9][0-9]*$ ]] && [ "$batch" -le 1000 ] \
                || die "묶음은 1 ~ 1000 — 묶음 하나가 트랜잭션 하나의 잠금 · 메모리 · 실패 범위다(브로커가 죽으면 그 묶음 전체가 FAILED). 빨리 하려면 간격을 줄인다"
            reps="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"
            [[ "$reps" =~ ^[0-9]+$ ]] || reps=1
            info "user-service 아웃박스 폴러: ${delay}ms 마다 묶음 $batch (기본 ${OUTBOX_DEFAULT_DELAY_MS}ms · $OUTBOX_DEFAULT_BATCH, $PUBLIC_URL) — 파드가 다시 뜬다"
            info "  최대 속도 ≈ 레플리카 $reps × $batch 건 / (${delay}ms + 묶음 왕복) — 묶음을 모두 보낸 뒤 ack 를 함께 기다린다"
            kubectl -n "$APP_NS" set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS="$delay" APP_OUTBOX_BATCH_SIZE="$batch" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            echo "  다 나갔는지:  ./ops/53-load-k6.sh outbox status   (또는 ./ops/48-bulk-users.sh status — 쿠폰 · 채팅 회원 수 = 사용자 수)"
            echo "  끝나면:       ./ops/53-load-k6.sh outbox default   — 흘리는 동안은 측정하지 않는다(coupon · chat 컨슈머도 같이 바쁘다)"
            ;;
        default)
            info "user-service 아웃박스 폴러 → 기본값(${OUTBOX_DEFAULT_DELAY_MS}ms · 묶음 $OUTBOX_DEFAULT_BATCH) — 파드가 다시 뜬다"
            kubectl -n "$APP_NS" set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS- APP_OUTBOX_BATCH_SIZE- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        status)
            local d b started=0 failed=0 st n
            d="$(outbox_env APP_OUTBOX_FIXED_DELAY_MS)"; b="$(outbox_env APP_OUTBOX_BATCH_SIZE)"
            echo "폴러: 간격 ${d:-$OUTBOX_DEFAULT_DELAY_MS}ms$([ -n "$d" ] || echo '(기본)') · 묶음 ${b:-$OUTBOX_DEFAULT_BATCH}$([ -n "$b" ] || echo '(기본)')"
            while read -r st n; do
                case "$st" in STARTED) started="$n" ;; FAILED) failed="$n" ;; esac
            done < <(outbox_backlog)
            reps="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"
            [[ "$reps" =~ ^[1-9][0-9]*$ ]] || reps=1
            echo "밀린 user-created: STARTED $started · FAILED $failed"
            if [ "$started" -gt 0 ] 2>/dev/null; then
                # 쉬는 간격만 센 하한 — 묶음마다의 왕복(ack)은 빠져 있다
                # [JA] 休止間隔だけを数えた下限 — バッチごとの往復(ack)は含まない
                echo "  지금 설정으로 남은 시간 ≥ 약 $(( started * ${d:-$OUTBOX_DEFAULT_DELAY_MS} / (${b:-$OUTBOX_DEFAULT_BATCH} * reps) / 60000 ))분(레플리카 $reps, 발행 시간 제외)"
            fi
            [ "$failed" -gt 0 ] 2>/dev/null && echo "  FAILED 는 다시 보내지 않는다 — 데모 범위는 ./ops/48-bulk-users.sh retry-failed"
            [ -n "$d$b" ] && echo "  측정 전에 되돌린다: ./ops/53-load-k6.sh outbox default"
            return 0
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "outbox" ]; then
    cmd_outbox "$@"
    exit 0
fi

# ── 검색 엔진 — 측정하는 동안만 ──────────────────────────────────────────
#
# 엔진은 둘이 정한다(SearchEngineSelector, docs/74): search.engine=es(ES 가 이 배포에 있는가 — SEARCH_ENGINE, ConfigMap)와
# 플래그 catalog.search-engine(있다면 검색어마다 ES 로 보낼 비율 — k8s/15 는 0%). 측정하는 동안만 catalog 에 SEARCH_ENGINE=es 를 주고
# 플래그 파일을 끈다(FEATURE_FLAGS_FILE 을 비우면 코드의 기본값 = ES 가 있으면 ES) — ConfigMap 은 건드리지 않는다(ops/28 --config-only 규칙).
# 되돌릴 때 FEATURE_FLAGS_FILE 은 지우지 않고 매니페스트 값(k8s/41)으로 다시 쓴다 — 매니페스트에 직접 적힌 값이라 지우면 플래그가 영영 꺼진다.
# ES 는 검색어가 있는 검색(name_search)에만 쓰인다 — 카테고리 목록 · 필터는 늘 PostgreSQL 이다. 운영 클러스터는 거절한다.
# [JA] ── 検索エンジン — 計測の間だけ ── エンジンは二つで決まる(SearchEngineSelector、docs/74): search.engine=es(ES がこのデプロイに
#      あるか — SEARCH_ENGINE、ConfigMap)とフラグ catalog.search-engine(あれば検索語ごとに ES へ送る比率 — k8s/15 は 0%)。計測の間だけ
#      catalog に SEARCH_ENGINE=es を与えフラグファイルを切る(FEATURE_FLAGS_FILE を空にするとコードの既定値 = ES があれば ES) —
#      ConfigMap には触れない(ops/28 --config-only の規則)。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値(k8s/41)で書き直す —
#      マニフェストに直接書かれた値なので、消すとフラグが永遠に切れる。ES は検索語のある検索(name_search)にだけ使われる — カテゴリ一覧・
#      フィルターは常に PostgreSQL である。本番クラスタでは拒否する。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
# [JA] 計測の間だけ名前検索を ES 100% にする。ConfigMap は触らない。戻すとき FEATURE_FLAGS_FILE は消さずマニフェストの値に戻す。
ES_NS="${ES_NS:-elasticsearch}"
FLAGS_FILE_DEFAULT="/app/flags/flags.json"   # k8s/41-catalog-service.yaml 의 FEATURE_FLAGS_FILE(가드 LoadK6ScriptTest) ／ [JA] k8s/41-catalog-service.yaml の FEATURE_FLAGS_FILE(ガード LoadK6ScriptTest)
es_count() {   # 별칭 product-alias 의 문서 수(없으면 빈 값) — ES 파드 안의 curl(데모는 보안을 끈 단일 노드, k8s/90) ／ [JA] エイリアス product-alias のドキュメント数(なければ空) — ES Pod 内の curl(デモはセキュリティを切った単一ノード、k8s/90)
    kubectl -n "$ES_NS" exec deploy/elasticsearch -- curl -s --max-time 10 "http://localhost:9200/product-alias/_count" 2>/dev/null \
        | python3 -I -c 'import json, sys
try:
    print(json.load(sys.stdin).get("count", ""))
except Exception:
    print("")' 2>/dev/null || true
}
es_ready() {
    kubectl -n "$ES_NS" get deploy elasticsearch -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true
}

# 🐛 2026-11-23: 실습(상품 1,000만)에서 ceiling browse 가 첫 계단(10)에서 p99 490ms 로 멈췄다 — catalog CPU 20% 인데.
#    ES 에 색인이 없었다(재색인을 하지 않은 클러스터). 데모는 이름 검색을 ES 100% 로 보내고(SEARCH_ENGINE=es · 플래그),
#    색인이 없으면 catalog 는 경고 한 줄과 함께 PostgreSQL LIKE 로 폴백한다 — 이름 검색만 p95 1.05초 · p99 2.4초가 되어
#    전체 p99 를 끌어올렸다. 잰 것은 천장이 아니라 폴백이었다. 이제 이름 검색이 ES 로 가는 구성이면 k6 전에 색인을 본다.
# [JA] 名前検索が ES に向かう構成なら、k6 の前に索引(product-alias)を確かめる。無ければ PostgreSQL へのフォールバックを測ってしまう。
name_search_share() {   # browse.js 와 같은 기본값 — NAME_SEARCH, 없으면 데이터 규모 모드(PRODUCTS > 0)에서 0.2, 아니면 0 [JA] browse.js と同じ既定 — NAME_SEARCH、なければデータ規模モード(PRODUCTS > 0)で 0.2、そうでなければ 0
    # BROWSE_MIX 면 NAME_SEARCH 는 쓰이지 않는다 — 비중에 name_search 가 있을 때만(1 = 있음, 몫은 묻지 않는다)
    # [JA] BROWSE_MIX なら NAME_SEARCH は使わない — 比重に name_search があるときだけ(1 = ある、割合は問わない)
    if [ -n "${BROWSE_MIX:-}" ]; then
        if [[ ",$BROWSE_MIX" =~ ,name_search:[0-9]*[1-9] ]]; then printf '1'; else printf '0'; fi
    elif [ -n "${NAME_SEARCH:-}" ]; then printf '%s' "$NAME_SEARCH"
    elif [ "${PRODUCTS:-0}" -gt 0 ] 2>/dev/null; then printf '0.2'
    else printf '0'; fi
}
name_search_uses_es() {   # 0 = 이름 검색이 ES 로 간다(또는 모른다 — 보수적으로 확인한다), 1 = PostgreSQL 로 간다고 확실하다
    # [JA] 0 = 名前検索が ES に行く(または分からない — 保守的に確認する)、1 = PostgreSQL に行くと確実
    local env engine flags_file flags
    env="$(kubectl -n "$APP_NS" get deploy catalog-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' 2>/dev/null || true)"
    # 배포 env 가 ConfigMap 보다 앞선다(ops/53 search es 가 거기에 쓴다)
    # [JA] デプロイの env が ConfigMap より優先する(ops/53 search es がそこに書く)
    engine="$(sed -n 's/^SEARCH_ENGINE=//p' <<< "$env" | tail -1)"
    [ -n "$engine" ] || engine="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.SEARCH_ENGINE}' 2>/dev/null || true)"
    [ "$engine" = "es" ] || return 1
    # FEATURE_FLAGS_FILE 을 비우면 코드 기본값 = ES 가 있으면 ES(ops/53 search es)
    # [JA] FEATURE_FLAGS_FILE を空にするとコードの既定値 = ES があれば ES(ops/53 search es)
    if grep -qx 'FEATURE_FLAGS_FILE=' <<< "$env"; then return 0; fi
    flags="$(kubectl -n "$APP_NS" get configmap feature-flags -o jsonpath='{.data.flags\.json}' 2>/dev/null || true)"
    # es 비율이 0 이라고 읽힐 때만 PostgreSQL — 읽지 못하면 확인하는 쪽으로
    # [JA] es の比率が 0 と読めたときだけ PostgreSQL — 読めなければ確認する側に
    python3 -I -c '
import json, sys
try:
    f = json.loads(sys.argv[1])["flags"]["catalog.search-engine"]
except Exception:
    sys.exit(0)
if f.get("state") != "ENABLED":
    sys.exit(0)
frac = ((f.get("targeting") or {}).get("fractional"))
if isinstance(frac, list):
    es = sum(w for v, w in frac if v == "es")
else:
    es = 1 if f.get("defaultVariant") == "es" else 0
sys.exit(0 if es > 0 else 1)' "$flags"
}
ceiling_es_guard() {   # browse · mixed 의 ceiling 전에 — 이름 검색이 ES 로 가는데 색인이 비었으면 멈춘다(CEILING_ES_CHECK=0 이면 건너뜀)
    # [JA] browse · mixed の ceiling の前に — 名前検索が ES に行くのに索引が空なら止まる(CEILING_ES_CHECK=0 なら飛ばす)
    [ "${CEILING_ES_CHECK:-1}" = "0" ] && return 0
    local share count
    share="$(name_search_share)"
    python3 -I -c 'import sys; sys.exit(0 if float(sys.argv[1]) > 0 else 1)' "$share" 2>/dev/null || return 0
    command -v kubectl >/dev/null 2>&1 || { warn "kubectl 이 없다 — ES 색인(product-alias)을 확인하지 못했다(loadgen 이면 호스트에서 ./ops/53-load-k6.sh search status)"; return 0; }
    name_search_uses_es || return 0
    count="$(es_count)"
    if [ -z "$count" ] || [ "$count" = "0" ]; then
        die "이름 검색(NAME_SEARCH=$share)이 ES 로 가는데 색인 product-alias 가 비었다(문서 ${count:-없음}) — 이대로면 catalog 가 PostgreSQL LIKE 로 폴백해 그 지연을 천장으로 잰다.
       재색인: ./ops/03-enable-es-search.sh(docs/13 §3) — 끝나면 product-alias/_count 가 상품 수와 같아야 한다.
       이름 검색 없이 재려면 NAME_SEARCH=0 · 확인을 건너뛰려면 CEILING_ES_CHECK=0"
    fi
    if [ "${PRODUCTS:-0}" -gt 0 ] 2>/dev/null && [ "$count" -lt "$PRODUCTS" ] 2>/dev/null; then
        warn "색인 문서 $count < PRODUCTS $PRODUCTS — 색인 밖 상품은 이름 검색에 나오지 않는다(재색인 뒤 상품을 더 넣었나)"
    fi
    info "ES 색인 product-alias: 문서 $count (이름 검색 비율 $share)"
}
cmd_search() {
    lab_cluster_or_die "검색 엔진"
    local ready count
    case "${2:-status}" in
        es)
            ready="$(es_ready)"
            [ "${ready:-0}" -ge 1 ] 2>/dev/null || die "Elasticsearch 가 떠 있지 않다($ES_NS/elasticsearch ready=${ready:-0}) — 데모 인프라의 ES(k8s/90 · 데모 인프라의 ES 덧씌우기)부터"
            info "이름 검색 → Elasticsearch 100%(catalog 재시작) — 끝나면 ./ops/53-load-k6.sh search default"
            kubectl -n "$APP_NS" set env deploy/catalog-service SEARCH_ENGINE=es FEATURE_FLAGS_FILE= >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/catalog-service --timeout=600s
            count="$(es_count)"
            if [ -z "$count" ] || [ "$count" = "0" ]; then
                warn "색인(product-alias)이 비었다 — 관리자 계정으로 POST /catalog-service/api/products/sync 를 한 번(docs/13 §3, ops/03 의 1 ~ 4단계 · RUN_K8S_PATCH 는 쓰지 않는다). 비어 있으면 ES 검색이 0건이다"
            else
                info "색인 문서 수: $count — 상품 수와 견준다(PRODUCTS=… ./ops/44-bulk-catalog.sh status)"
            fi
            echo "  부하 VM 에서: ENGINE=es NAME_SEARCH=0.5 PRODUCTS=… ./ops/53-load-k6.sh browse   (ES 는 검색어가 있는 검색만)"
            ;;
        default)
            info "검색 엔진 → 기본값(SEARCH_ENGINE = ConfigMap, 플래그 파일 $FLAGS_FILE_DEFAULT)"
            kubectl -n "$APP_NS" set env deploy/catalog-service SEARCH_ENGINE- FEATURE_FLAGS_FILE="$FLAGS_FILE_DEFAULT" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/catalog-service --timeout=600s
            ;;
        status)
            kubectl -n "$APP_NS" get deploy catalog-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep -E '^(SEARCH_ENGINE|FEATURE_FLAGS_FILE)=' || true
            echo "elasticsearch ready=$(es_ready) · 색인 문서 수=$(es_count)"
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "search" ]; then
    cmd_search "$@"
    exit 0
fi

# ── DB 커넥션 풀 — 측정하는 동안만 ────────────────────────────────────────
#
# 2026-10-18 browse 의 첫 유효 회차: 100 반복/초에서 catalog 의 HikariCP 대기가 0 → 30, catalog p95 31 → 390ms, 그만큼 게이트웨이의
# 벌크헤드(동시 25)가 넘쳐 503 이었다(docs/83 §5). 풀(DB_POOL_SIZE, 기본 5)이 병목인지는 풀만 바꿔 같은 조건으로 다시 재야 안다.
# 데이터소스 수(catalog 는 2개) × 크기 × HPA 최대 레플리카만큼 DB 연결이 늘 수 있으니, 바꾸기 전에 max_connections 안에 드는지 센다.
# [JA] ── DB コネクションプール — 計測の間だけ ── 2026-10-18 browse の最初の有効な回: 毎秒 100 反復で catalog の HikariCP 待ちが 0 → 30、
#      catalog p95 が 31 → 390ms、その分ゲートウェイのバルクヘッド(同時 25)があふれて 503 だった(docs/83 §5)。プール(DB_POOL_SIZE、既定 5)が
#      ボトルネックかどうかは、プールだけを変えて同じ条件で測り直さないと分からない。データソース数(catalog は 2 個)× サイズ × HPA 最大レプリカの
#      分だけ DB 接続が増えうるので、変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
# [JA] 計測の間だけ DB コネクションプールを大きくする。変える前に max_connections に収まるかを数える。本番クラスタでは拒否する。
POOL_DEFAULT=5
pool_now() {   # pool_now <deploy> → 지금 크기(설정 없으면 기본값) ／ [JA] pool_now <deploy> → 今のサイズ(設定がなければ既定値)
    local v
    v="$(kubectl -n "$APP_NS" get deploy "$1" -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}' 2>/dev/null)"
    echo "${v:-$POOL_DEFAULT}"
}
# warm_notice <서비스…> — 새 파드가 데워질 때까지 기다릴 시각을 계산해 알린다(가장 늦게 뜬 파드 기준).
# catalog 는 기동 5분 뒤 FacetWarmer 첫 회차(catalog.facets.warm.initial-delay-ms 300000)가 돌고 끝나야 한다 → 6분,
# 다른 서비스는 JIT · 캐시 1분. 🐛 2026-11-24 실습: 예전 안내 "처음 1분 · smoke 한 번 뒤에 잰다" 를 따라 새 catalog
# 파드 둘이 뜬 지 2분 반 만에 천장을 재 계단 100 부터 5xx — smoke 의 요청 한두 건으로는 데워지지 않는다.
# 바꾸기: WARM_SECONDS(모든 서비스에 같은 값).
# [JA] 新しい Pod が温まるまで待つ時刻を計算して知らせる(catalog は起動 5 分後の FacetWarmer 初回が終わるまで → 6 分、他は 1 分)。
warm_notice() {
    local d secs ts t latest=0 latest_svc="" until_s now
    for d in "$@"; do
        if [ -n "${WARM_SECONDS:-}" ]; then secs="$WARM_SECONDS"
        elif [ "$d" = "catalog-service" ]; then secs=360
        else secs=60; fi
        while IFS= read -r ts; do
            [ -n "$ts" ] || continue
            t="$(date -u -d "$ts" +%s 2>/dev/null)" || continue
            if [ $(( t + secs )) -gt "$latest" ]; then latest=$(( t + secs )); latest_svc="$d"; fi
        done < <(kubectl -n "$APP_NS" get pods -l "app=$d" -o jsonpath='{range .items[*]}{.status.startTime}{"\n"}{end}' 2>/dev/null || true)
    done
    now="$(date -u +%s)"
    if [ "$latest" -eq 0 ]; then
        info "데움: 파드 기동 시각을 읽지 못했다 — 새 파드면 catalog 는 6분(FacetWarmer 첫 회차 뒤), 다른 서비스는 1분 뒤에 잰다"
    elif [ "$latest" -le "$now" ]; then
        info "데움: 가장 늦은 파드도 이미 데워졌다($(date -u -d "@$latest" +%H:%M:%S) UTC 지남) — smoke 한 번(경로 확인) 뒤 바로 잴 수 있다"
    else
        until_s=$(( latest - now ))
        info "데움: 새 파드($latest_svc)는 $(date -u -d "@$latest" +%H:%M:%S) UTC 이후에 잰다 — 남은 $(( until_s / 60 ))분 $(( until_s % 60 ))초" \
             "(catalog 는 기동 5분 뒤 '필터 메뉴 미리 채우기' 줄이 나온 뒤 · smoke 는 경로 확인일 뿐 데우지 않는다)"
    fi
}

cmd_pool() {
    lab_cluster_or_die "DB 커넥션 풀"
    local action="${2:-status}" size svc
    case "$action" in
        load)    size="${3:-10}"; svc="${4:-catalog-service}" ;;
        default) svc="${3:-catalog-service}" ;;
        status)  ;;
        *) usage ;;
    esac
    if [ "$action" = "status" ]; then
        kubectl -n "$APP_NS" get deploy -o name 2>/dev/null | sed 's#.*/##' | while read -r d; do
            local v
            v="$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}' 2>/dev/null)"
            [ -n "$v" ] && echo "$d DB_POOL_SIZE=$v"
        done
        echo "(목록에 없는 서비스는 기본값 $POOL_DEFAULT)"
        return 0
    fi
    [[ "$svc" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "서비스 이름이 이상하다: $svc"
    kubectl -n "$APP_NS" get deploy "$svc" >/dev/null 2>&1 || die "그런 Deployment 가 없다: $svc"
    if [ "$action" = "default" ]; then
        info "$svc DB 커넥션 풀 → 기본값($POOL_DEFAULT) — 파드가 다시 뜬다"
        kubectl -n "$APP_NS" set env "deploy/$svc" DB_POOL_SIZE- >/dev/null
        kubectl -n "$APP_NS" rollout status "deploy/$svc" --timeout=600s
        return 0
    fi
    [[ "$size" =~ ^[1-9][0-9]?$ ]] || die "크기는 1 ~ 99"

    # 예산 — 데이터소스 수는 그 서비스 설정의 maximum-pool-size 줄 수(catalog 는 2), 레플리카는 HPA 최대(없으면 지금 수)
    # [JA] 予算 — データソース数はそのサービス設定の maximum-pool-size の行数(catalog は 2)、レプリカは HPA の最大(なければ今の数)
    local yml="$HERE/../$svc/src/main/resources/application-local.yml" pools maxrep now add max used
    pools="$(grep -c 'maximum-pool-size: ${DB_POOL_SIZE' "$yml" 2>/dev/null || true)"
    [ "${pools:-0}" -ge 1 ] || die "$svc 의 설정에 DB_POOL_SIZE 를 쓰는 풀이 없다($yml) — DB 를 쓰지 않는 서비스다"
    maxrep="$(kubectl -n "$APP_NS" get hpa "$svc" -o jsonpath='{.spec.maxReplicas}' 2>/dev/null || true)"
    [ -n "$maxrep" ] || maxrep="$(kubectl -n "$APP_NS" get deploy "$svc" -o jsonpath='{.spec.replicas}')"
    now="$(pool_now "$svc")"
    add=$(( pools * (size - now) * maxrep ))
    max="$(kubectl -n "${PG_NS:-postgres}" exec deploy/postgres -- psql -U postgres -tAc 'show max_connections' 2>/dev/null | tr -d '[:space:]' || true)"
    used="$(kubectl -n "${PG_NS:-postgres}" exec deploy/postgres -- psql -U postgres -tAc 'select count(*) from pg_stat_activity' 2>/dev/null | tr -d '[:space:]' || true)"
    [[ "$max" =~ ^[0-9]+$ && "$used" =~ ^[0-9]+$ ]] \
        || die "PostgreSQL 에서 max_connections · 지금 연결 수를 읽지 못했다(kubectl -n ${PG_NS:-postgres} exec deploy/postgres -- psql …) — 예산을 모르면 바꾸지 않는다"
    info "예산: 지금 연결 $used / max_connections $max · 늘 수 있는 연결 $pools 풀 × ($size − $now) × 최대 레플리카 $maxrep = $add"
    [ $(( used + add )) -le $(( max - 20 )) ] \
        || die "모자란다 — $used + $add > $max − 20(여유: 운영 도구 · 생성기 · superuser 예약). 크기를 줄이거나 max_connections 를 올린다(데모 인프라의 postgres 덧씌우기)"

    info "$svc DB 커넥션 풀 $now → $size ($PUBLIC_URL) — 파드가 다시 뜬다. 끝나면 ./ops/53-load-k6.sh pool default $svc"
    kubectl -n "$APP_NS" set env "deploy/$svc" DB_POOL_SIZE="$size" >/dev/null
    kubectl -n "$APP_NS" rollout status "deploy/$svc" --timeout=600s
    warm_notice "$svc"
}
if [ "$SCENARIO" = "pool" ]; then
    cmd_pool "$@"
    exit 0
fi

# ── 레플리카 — 측정하는 동안만 ────────────────────────────────────────────
#
# 2026-10-18 풀 실험: 100 반복/초에서 catalog · 게이트웨이 모두 CPU 상한(1 코어)에 붙었다(docs/83 §5). HPA 가 늘리긴 하지만(요청 250m 의 70%)
# 새 파드의 기동 · 데움이 100 단계(2분)보다 늦다 — 그래서 미리 늘려 같은 조건으로 잰다. HPA 가 있으면 최소값을 함께 올린다(그대로 두면
# 부하가 없는 동안 HPA 가 다시 줄인다). 늘리기 전에 스케줄 가능한 노드(NoSchedule 테인트 · cordon 제외)의 요청 여유를 센다.
# [JA] ── レプリカ — 計測の間だけ ── 2026-10-18 のプール実験: 毎秒 100 反復で catalog・ゲートウェイともに CPU 上限(1 コア)に張り付いた
#      (docs/83 §5)。HPA は増やしはするが(requests 250m の 70%)、新しい Pod の起動・ウォームアップが 100 の段(2 分)より遅い — そこで先に
#      増やして同じ条件で測る。HPA があれば最小値も一緒に上げる(そのままだと負荷のない間に HPA がまた減らす)。増やす前にスケジュール可能な
#      ノード(NoSchedule テイント・cordon を除く)の requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
# [JA] 計測の間だけレプリカを先に増やす。HPA の最小値も上げる。増やす前にノードの requests の余裕を数える。本番クラスタでは拒否する。
REPLICA_DEFAULT_SVCS="catalog-service gateway-server"
hpa_manifest() {   # hpa_manifest <deploy> → "최소 최대" (k8s/70 에 없으면 빈 값) ／ [JA] hpa_manifest <deploy> → "最小 最大"(k8s/70 になければ空)
    python3 -I - "$HERE/../k8s/70-autoscaling.yaml" "$1" <<'PY'
import re, sys
for doc in open(sys.argv[1], encoding="utf-8").read().split("\n---"):
    if "kind: HorizontalPodAutoscaler" in doc and re.search(r"^\s+name:\s*" + re.escape(sys.argv[2]) + r"\s*$", doc, re.M):
        lo = re.search(r"minReplicas:\s*(\d+)", doc); hi = re.search(r"maxReplicas:\s*(\d+)", doc)
        if lo and hi:
            print(lo.group(1), hi.group(1))
        break
PY
}
overlay_replicas() {   # overlay_replicas <deploy> → demo 오버레이의 count (없으면 1) ／ [JA] overlay_replicas <deploy> → demo オーバーレイの count(なければ 1)
    local n
    n="$(grep -oE "\{ *name: *$1, *count: *[0-9]+ *\}" "$HERE/../k8s-overlays/lab/kustomization.yaml" 2>/dev/null | grep -oE '[0-9]+ *\}$' | tr -dc '0-9')"
    echo "${n:-1}"
}
cmd_replicas() {
    lab_cluster_or_die "레플리카"
    local action="${2:-status}" n svcs d
    case "$action" in
        load)    n="${3:-3}"; shift $(( $# < 3 ? $# : 3 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        max)     n="${3:-}"; shift $(( $# < 3 ? $# : 3 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        default) shift $(( $# < 2 ? $# : 2 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        status)  shift $(( $# < 2 ? $# : 2 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        *) usage ;;
    esac
    for d in $svcs; do
        [[ "$d" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "서비스 이름이 이상하다: $d"
        kubectl -n "$APP_NS" get deploy "$d" >/dev/null 2>&1 || die "그런 Deployment 가 없다: $d"
    done
    # 줄이면 파드가 지워진다(default 는 HPA 가 몇 분 뒤에) — 게이트웨이면 그 전에 로그를 남긴다
    # [JA] 減らすと Pod が消える(default は HPA が数分後に) — ゲートウェイならその前にログを残す
    if [ "$action" != "status" ] && [ "$action" != "max" ] && [[ " $svcs " == *" gateway-server "* ]]; then
        save_gateway_logs "replicas-$action"
    fi
    if [ "$action" = "status" ]; then
        for d in $svcs; do
            echo "$d 레플리카 $(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.replicas}') · 준비 $(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true) · HPA(최소 최대) $(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || echo 없음)"
        done
        return 0
    fi
    if [ "$action" = "default" ]; then
        for d in $svcs; do
            local mm
            mm="$(hpa_manifest "$d")"
            if [ -n "$mm" ] && kubectl -n "$APP_NS" get hpa "$d" >/dev/null 2>&1; then
                info "$d HPA → 최소 ${mm% *} · 최대 ${mm#* }(k8s/70) — 부하가 없으면 HPA 가 몇 분 안에 줄인다"
                kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"minReplicas\":${mm% *},\"maxReplicas\":${mm#* }}}" >/dev/null
            else
                info "$d 레플리카 → $(overlay_replicas "$d")(demo 오버레이)"
                kubectl -n "$APP_NS" scale "deploy/$d" --replicas="$(overlay_replicas "$d")" >/dev/null
            fi
        done
        return 0
    fi
    [[ "$n" =~ ^[1-9]$ ]] || die "레플리카 수는 1 ~ 9"
    if [ "$action" = "max" ]; then
        # 최대만 — HPA 가 없으면 늘릴 주체가 없고, 최소보다 작은 최대는 HPA 가 거절한다
        # [JA] 最大だけ — HPA がなければ増やす主体がなく、最小より小さい最大は HPA が拒否する
        for d in $svcs; do
            local mm
            mm="$(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || true)"
            [ -n "$mm" ] || die "$d 에 HPA 가 없다 — max 는 HPA 의 최대만 바꾼다(레플리카를 정하려면 replicas load)"
            [ "$n" -ge "${mm% *}" ] || die "$d 최대 $n 이 HPA 최소 ${mm% *} 보다 작다"
        done
    fi

    # 예산 — 늘릴 파드의 요청(CPU · 메모리) ≤ 스케줄 가능한 노드의 할당 가능 − 이미 잡힌 요청
    # (max 는 HPA 가 최대까지 늘렸을 때 — 그때 Pending 이면 HPA 가 따라가는 것이 아니라 노드가 막는 것을 잰다)
    # [JA] 予算 — 増やす Pod の要求(CPU · メモリ) ≤ スケジュール可能なノードの割り当て可能量 − すでに確保された要求
    #      (max は HPA が最大まで増やしたとき — そこで Pending なら HPA が追随するのではなくノードが詰まるのを測る)
    local need
    need="$(for d in $svcs; do
        printf '%s %s %s\n' "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.replicas}')" \
            "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].resources.requests.cpu}')" \
            "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].resources.requests.memory}')"
    done)"
    kubectl get nodes,pods -A -o json 2>/dev/null | python3 -I -c '
import json, sys
n, need = int(sys.argv[1]), [l.split() for l in sys.argv[2].strip().splitlines()]
def cpu(v):
    v = str(v or "0"); return float(v[:-1]) if v.endswith("m") else float(v) * 1000
def mem(v):
    v = str(v or "0")
    for u, k in (("Ki", 1 / 1024), ("Mi", 1), ("Gi", 1024), ("K", 1 / 1000), ("M", 1), ("G", 1000)):
        if v.endswith(u): return float(v[: -len(u)]) * k
    return float(v) / (1024 * 1024)
items = json.load(sys.stdin)["items"]
nodes = {}
for o in items:
    if o.get("kind") != "Node": continue
    spec = o.get("spec", {})
    if spec.get("unschedulable") or any(t.get("effect") in ("NoSchedule", "NoExecute") for t in spec.get("taints") or []): continue
    a = o["status"]["allocatable"]; nodes[o["metadata"]["name"]] = [cpu(a.get("cpu")), mem(a.get("memory"))]
for o in items:
    if o.get("kind") != "Pod" or o.get("spec", {}).get("nodeName") not in nodes: continue
    if o.get("status", {}).get("phase") in ("Succeeded", "Failed"): continue
    for c in o["spec"].get("containers", []):
        r = (c.get("resources") or {}).get("requests") or {}
        nodes[o["spec"]["nodeName"]][0] -= cpu(r.get("cpu")); nodes[o["spec"]["nodeName"]][1] -= mem(r.get("memory"))
free_c = sum(v[0] for v in nodes.values()); free_m = sum(v[1] for v in nodes.values())
add_c = sum(max(0, n - int(cur)) * cpu(c) for cur, c, m in need); add_m = sum(max(0, n - int(cur)) * mem(m) for cur, c, m in need)
print(f">>> 예산: 스케줄 가능한 노드 {len(nodes)}대의 요청 여유 CPU {free_c:.0f}m · 메모리 {free_m:.0f}Mi / 더할 요청 CPU {add_c:.0f}m · 메모리 {add_m:.0f}Mi")
sys.exit(0 if nodes and add_c <= free_c and add_m <= free_m else 3)
' "$n" "$need" || die "노드의 요청 여유가 모자라거나 읽지 못했다 — 늘린 파드가 Pending 으로 남는다(kubectl describe node 의 Allocated resources)"
    kubectl top nodes 2>/dev/null | sed 's/^/    /' || true
    echo "    (요청 여유와 별개로 노드의 실제 CPU 가 이미 높으면 늘려도 같은 코어를 나눠 쓴다 — 위 top 을 함께 본다)"

    if [ "$action" = "max" ]; then
        # [JA] HPA の最大だけ上げる(最小 · 今のレプリカはそのまま) — spike で HPA が追いつくまでを測る。
        for d in $svcs; do
            info "$d HPA 최대 → $n (최소 · 지금 레플리카 그대로 — 늘리는 것은 HPA, $PUBLIC_URL) — 끝나면 ./ops/53-load-k6.sh replicas default"
            kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"maxReplicas\":$n}}" >/dev/null
        done
        return 0
    fi

    for d in $svcs; do
        local mm max
        mm="$(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || true)"
        if [ -n "$mm" ]; then
            # 🐛 2026-11-24 실습: 예전에는 최대가 n 보다 크면 그대로 뒀다 — 5 → 'load 3' 이 최소 3 · 최대 5 가 되어 천장 측정의
            #    첫 계단에서 HPA 가 3 → 5 로 늘렸다(새 파드 둘 · 측정 무효). load 는 '그 수로 고정'(최소 = 최대 = n), HPA 가 따라가는
            #    동안을 재려면 replicas max. [JA] load は「その数に固定」(最小 = 最大 = n)。
            info "$d HPA 최소 · 최대 ${mm% *} · ${mm#* } → $n · $n (고정) · 레플리카 → $n ($PUBLIC_URL) — 끝나면 ./ops/53-load-k6.sh replicas default"
            kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"minReplicas\":$n,\"maxReplicas\":$n}}" >/dev/null
        else
            info "$d 레플리카 → $n (HPA 없음)"
        fi
        kubectl -n "$APP_NS" scale "deploy/$d" --replicas="$n" >/dev/null
    done
    for d in $svcs; do kubectl -n "$APP_NS" rollout status "deploy/$d" --timeout=600s; done
    # shellcheck disable=SC2086
    warm_notice $svcs
}
if [ "$SCENARIO" = "replicas" ]; then
    cmd_replicas "$@"
    exit 0
fi

# ── JVM 설정 — 측정하는 동안만(docs/92 §4-3) ─────────────────────────────────
#
# 책 두 권의 비교 실험(GC 종류 · CPU 한도 · 힙 비율 · GC 로그)은 JAVA_OPTS · JVM_MAX_RAM_PERCENTAGE · CPU 한도를 바꿔야 한다. 손으로
# `kubectl set env` 하면 원래 값을 잃고, 배포(ops/28)의 apply 는 env 를 지우지 않아 남는다 — 그래서 이 모드로만. 바꾸기 전에 원래 값을
# Deployment 주석 ecommerce.io/jvm-measure 에 적고(JAVA_OPTS 는 base64 — 공백 · 따옴표), default 가 그 값으로 되돌린다. 롤아웃은 한 번
# (pause → 바꾸기 → resume). 1 코어(지금 한도)면 JDK 17 은 Serial 을 고른다 — gc= 는 그 선택을 뒤집고, cpu=2 만으로는 G1 이
# 아니다 — 2 코어 + 메모리 1792MB 이상이어야 JVM 이 G1 을 고른다(768Mi · 1Gi 한도면 Serial 그대로 → cpu=2 gc=g1, docs/75 §7-1). 메모리 한도는 바꾸지 않는다(heap= 은 그 안의 비율만).
# vt=0|1 은 가상 스레드 스위치(env VIRTUAL_THREADS_ENABLED — common application-common.yml, 기본 끔 · 2026-11-29 부터 기본 브랜치 이미지도 읽는다,
# docs/75 §5). pinning=1 은 -Djdk.tracePinnedThreads=short — 가상 스레드가 캐리어를 붙잡은 채 막히면 파드 로그에 스택을 남긴다(JDK 21).
# [JA] JVM 計測用の設定(GC · CPU 上限 · ヒープ比率 · GC ログ)を計測の間だけ。元の値は Deployment の注釈に残し、default がそれで戻す。
JVM_ANNOTATION="ecommerce.io/jvm-measure"
JVM_IMAGE_HEAP_PERCENT=50   # ops/Dockerfile.runtime 의 ENV JVM_MAX_RAM_PERCENTAGE — 바꾸면 여기도(시험 LoadK6ScriptTest 가 맞춰 본다) [JA] ops/Dockerfile.runtime の ENV JVM_MAX_RAM_PERCENTAGE — 変えたらここも(試験 LoadK6ScriptTest が照らし合わせる)
JVM_GC_LOG="-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:time,uptime,level,tags:filecount=3,filesize=10m"
# jfr=1 — JFR 'profile' 설정(할당 표본 jdk.ObjectAllocationSample · 메서드 표본 · 잠금)을 기동부터 계속. 기록소는 /tmp/jfr(컨테이너 쓰기 영역):
# /var/log/jvm 은 64Mi emptyDir 라 넘치면 파드가 쫓겨난다. 조각(chunk)을 4MB 마다 닫아, 측정 구간이 끝난 뒤 닫힌 조각만 꺼내 그 구간의 사건만 센다
# — JRE 이미지에는 jcmd 가 없어 덤프를 부를 수 없다. 꺼내기: kubectl exec <파드> -- tar -C /tmp/jfr -cf - . > rec.tar (docs/75 §7)
# [JA] jfr=1 — JFR の profile 設定を起動から。記録所は /tmp/jfr(/var/log/jvm は 64Mi で溢れると Pod が追い出される)。4MB ごとにチャンクを閉じる。
JVM_JFR="-XX:FlightRecorderOptions=repository=/tmp/jfr,maxchunksize=4m -XX:StartFlightRecording=name=measure,settings=profile,maxsize=256m,maxage=2h"
jvm_state() {   # jvm_state <deploy> → 다섯 줄: JAVA_OPTS(base64 · 없으면 -) · 힙 비율 · CPU 한도 · 가상 스레드 · 주석
# [JA] jvm_state <deploy> → 五行: JAVA_OPTS(base64 · なければ -)· ヒープ比率 · CPU 上限 · 仮想スレッド · 注釈
    kubectl -n "$APP_NS" get deploy "$1" -o json 2>/dev/null | python3 -I -c '
import base64, json, sys
d = json.load(sys.stdin); c = d["spec"]["template"]["spec"]["containers"][0]
env = {e["name"]: e.get("value", "") for e in c.get("env") or [] if "valueFrom" not in e}
print(base64.b64encode(env.get("JAVA_OPTS", "").encode()).decode() or "-")
print(env.get("JVM_MAX_RAM_PERCENTAGE") or "-")
print(((c.get("resources") or {}).get("limits") or {}).get("cpu") or "-")
print(env.get("VIRTUAL_THREADS_ENABLED") or "-")
print((d["metadata"].get("annotations") or {}).get("ecommerce.io/jvm-measure") or "-")'
}
jvm_field() { tr ';' '\n' <<<"$1" | sed -n "s/^$2=//p"; }   # jvm_field <주석> <이름> ／ [JA] jvm_field <アノテーション> <名前>
b64d() { [ "$1" = "-" ] && return 0; printf '%s' "$1" | base64 -d; }
jvm_apply() {   # jvm_apply <deploy> <JAVA_OPTS|""> <힙|-> <cpu|-> <가상 스레드|-> — 한 번의 롤아웃 ／ [JA] jvm_apply <deploy> <JAVA_OPTS|""> <ヒープ|-> <cpu|-> <仮想スレッド|-> — 1 回のロールアウト
    local d="$1" opts="$2" heap="$3" cpu="$4" vt="${5:--}"
    kubectl -n "$APP_NS" rollout pause "deploy/$d" >/dev/null
    if [ -n "$opts" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "JAVA_OPTS=$opts" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" JAVA_OPTS- >/dev/null; fi
    if [ "$heap" != "-" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "JVM_MAX_RAM_PERCENTAGE=$heap" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" JVM_MAX_RAM_PERCENTAGE- >/dev/null; fi
    [ "$cpu" = "-" ] || kubectl -n "$APP_NS" set resources "deploy/$d" --limits="cpu=$cpu" >/dev/null
    if [ "$vt" != "-" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "VIRTUAL_THREADS_ENABLED=$vt" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" VIRTUAL_THREADS_ENABLED- >/dev/null; fi
    kubectl -n "$APP_NS" rollout resume "deploy/$d" >/dev/null
}
# jvm_startup <서비스…> — 읽기만. 컨테이너 시작(startedAt) → Ready(조건의 lastTransitionTime) 초 · Spring 이 적은 기동 초 · JRE 판.
# 파드의 startTime 이 아니라 컨테이너 startedAt — 이미지 받기 · 스케줄 대기를 빼고 JVM 기동 + 데우기(RateLimiterWarmup 등 readiness 전 일)만.
# [JA] コンテナ開始 → Ready の秒 · Spring の起動秒 · JRE の版(読むだけ)。イメージ取得 · スケジュール待ちは除く。
jvm_startup() {
    local d p
    printf '%-44s %-10s %8s %10s  %s\n' "파드" "JRE" "→Ready" "Spring" "노드"
    for d in "$@"; do
        kubectl -n "$APP_NS" get pods -l "app=$d" -o json 2>/dev/null | python3 -I -c '
import json, sys
from datetime import datetime
def t(s): return datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ")
for p in json.load(sys.stdin).get("items", []):
    cs = (p.get("status", {}).get("containerStatuses") or [{}])[0]
    started = ((cs.get("state") or {}).get("running") or {}).get("startedAt")
    ready = next((c.get("lastTransitionTime") for c in p.get("status", {}).get("conditions") or []
                  if c.get("type") == "Ready" and c.get("status") == "True"), None)
    secs = f"{int((t(ready) - t(started)).total_seconds())}s" if started and ready else "-"
    print(p["metadata"]["name"], secs, p.get("spec", {}).get("nodeName", "-"))' | while read -r p secs node; do
            local jre spring
            # </dev/null — kubectl exec 가 while 의 표준 입력(남은 파드 줄)을 먹지 않게
            # [JA] </dev/null — kubectl exec が while の標準入力(残りの Pod 行)を食べないように
            jre="$(kubectl -n "$APP_NS" exec "$p" -- java -version </dev/null 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -1)"
            spring="$(kubectl -n "$APP_NS" logs "$p" --tail=-1 </dev/null 2>/dev/null | sed -n 's/.*Started [A-Za-z]* in \([0-9.]*\) seconds.*/\1s/p' | head -1)"
            printf '%-44s %-10s %8s %10s  %s\n' "$p" "${jre:--}" "$secs" "${spring:--}" "$node"
        done
    done
}
cmd_jvm() {
    local action="${2:-status}" gc="" heap="" cpu="" gclog="" xms="" vt="" pinning="" coh="" jfr="" svcs="" a d
    if [ "$action" = "startup" ]; then
        shift $(( $# < 2 ? $# : 2 ))
        # shellcheck disable=SC2086
        jvm_startup ${*:-$REPLICA_DEFAULT_SVCS}
        return 0
    fi
    lab_cluster_or_die "JVM 설정"
    case "$action" in load|default|status) ;; *) usage ;; esac
    shift $(( $# < 2 ? $# : 2 ))
    for a in "$@"; do
        case "$a" in
            gc=*)    gc="${a#gc=}" ;;
            heap=*)  heap="${a#heap=}" ;;
            cpu=*)   cpu="${a#cpu=}" ;;
            gclog=*) gclog="${a#gclog=}" ;;
            xms=*)   xms="${a#xms=}" ;;
            vt=*)    vt="${a#vt=}" ;;
            pinning=*) pinning="${a#pinning=}" ;;
            coh=*)   coh="${a#coh=}" ;;
            jfr=*)   jfr="${a#jfr=}" ;;
            *=*)     die "모르는 설정: $a (gc= · heap= · cpu= · gclog= · xms= · vt= · pinning= · coh= · jfr=)" ;;
            *)       svcs="$svcs $a" ;;
        esac
    done
    if [ "$action" = "status" ]; then
        kubectl -n "$APP_NS" get deploy -o name 2>/dev/null | sed 's#.*/##' | while read -r d; do
            local st ann
            st="$(jvm_state "$d")"; ann="$(sed -n 5p <<<"$st")"
            [ "$ann" = "-" ] && continue
            echo "$d 측정용 JVM 설정: JAVA_OPTS='$(b64d "$(sed -n 1p <<<"$st")")' JVM_MAX_RAM_PERCENTAGE=$(sed -n 2p <<<"$st") cpu=$(sed -n 3p <<<"$st") VIRTUAL_THREADS_ENABLED=$(sed -n 4p <<<"$st") (원래: heap=$(jvm_field "$ann" heap) cpu=$(jvm_field "$ann" cpu) vt=$(jvm_field "$ann" vt))"
        done
        echo "(목록에 없는 서비스는 매니페스트 값 — 되돌리기: ./ops/53-load-k6.sh jvm default <서비스>)"
        return 0
    fi
    svcs="${svcs# }"; svcs="${svcs:-$REPLICA_DEFAULT_SVCS}"
    for d in $svcs; do
        [[ "$d" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "서비스 이름이 이상하다: $d"
        kubectl -n "$APP_NS" get deploy "$d" >/dev/null 2>&1 || die "그런 Deployment 가 없다: $d"
    done
    if [ "$action" = "load" ]; then
        [ -n "$gc$heap$cpu$gclog$xms$vt$pinning$coh$jfr" ] || die "바꿀 것이 없다 — gc= · heap= · cpu= · gclog=1 · xms=1 · vt= · pinning=1 · coh=1 · jfr=1 중 하나 이상"
        [ -z "$jfr" ] || [[ "$jfr" =~ ^[01]$ ]] || die "jfr 은 0 · 1"
        [ -z "$gc" ] || [[ "$gc" =~ ^(serial|parallel|g1|z|shenandoah)$ ]] || die "gc 는 serial · parallel · g1 · z · shenandoah"
        [ -z "$heap" ] || { [[ "$heap" =~ ^[0-9]+$ ]] && [ "$heap" -ge 25 ] && [ "$heap" -le 75 ]; } || die "heap 은 25 ~ 75(%)"
        [ -z "$cpu" ] || [[ "$cpu" =~ ^([1-4]|[1-9][0-9]{2,3}m)$ ]] || die "cpu 는 1 ~ 4 또는 밀리코어(예 1500m)"
        [ -z "$gclog" ] || [[ "$gclog" =~ ^[01]$ ]] || die "gclog 는 0 · 1"
        [ -z "$xms" ] || [[ "$xms" =~ ^[01]$ ]] || die "xms 는 0 · 1(1 = 첫 힙 = 최대 힙)"
        [ -z "$vt" ] || [[ "$vt" =~ ^[01]$ ]] || die "vt 는 0 · 1(가상 스레드 끔 · 켬)"
        [ -z "$pinning" ] || [[ "$pinning" =~ ^[01]$ ]] || die "pinning 은 0 · 1"
        [ -z "$coh" ] || [[ "$coh" =~ ^[01]$ ]] || die "coh 는 0 · 1(Compact Object Headers)"
        # Compact Object Headers 는 JDK 25 의 제품 기능 — 21 은 모르는 옵션이라 JVM 이 뜨지 않는다(롤아웃이 멈춘다). 바꾸기 전에 파드의 판을 본다.
        # [JA] COH は JDK 25 の製品機能 — 21 では未知のオプションで JVM が起動しない。変える前に Pod の版を見る。
        if [ "$coh" = "1" ]; then
            for d in $svcs; do
                local jv
                jv="$(kubectl -n "$APP_NS" exec "deploy/$d" -- java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
                [ "${jv:-0}" -ge 25 ] 2>/dev/null \
                    || die "$d 의 JRE 가 ${jv:-?} 이다 — Compact Object Headers(coh=1)는 JRE 25 부터(21 은 모르는 옵션으로 JVM 이 뜨지 않는다). JRE 25 이미지로 먼저 배포한다(docs/75 §7)"
            done
        fi
        [ -z "$heap" ] || [ "$heap" -lt 65 ] || warn "heap=$heap — 이미지 주석: 65% 이상이면 768Mi 서비스는 컨테이너 한도(OOMKilled)에 먼저 닿을 수 있다. 측정 뒤 kubectl get pods 의 재시작 · lastState 를 본다"
    fi
    [[ " $svcs " == *" gateway-server "* ]] && save_gateway_logs "jvm-$action"
    for d in $svcs; do
        local st ann o_opts o_heap o_cpu o_vt opts new_vt
        st="$(jvm_state "$d")" || die "$d 의 지금 설정을 읽지 못했다"
        [ "$(wc -l <<<"$st")" -ge 5 ] || die "$d 의 지금 설정을 읽지 못했다"
        ann="$(sed -n 5p <<<"$st")"
        if [ "$action" = "default" ]; then
            if [ "$ann" = "-" ]; then info "$d 측정용 JVM 설정 없음 — 그대로"; continue; fi
            o_opts="$(b64d "$(jvm_field "$ann" java_opts)")"; o_heap="$(jvm_field "$ann" heap)"; o_cpu="$(jvm_field "$ann" cpu)"; o_vt="$(jvm_field "$ann" vt)"
            info "$d JVM 설정 → 원래 값(JAVA_OPTS='${o_opts}' heap=$o_heap cpu=$o_cpu vt=${o_vt:--}) — 파드가 다시 뜬다"
            jvm_apply "$d" "$o_opts" "${o_heap:--}" "${o_cpu:--}" "${o_vt:--}"
            kubectl -n "$APP_NS" annotate "deploy/$d" "$JVM_ANNOTATION-" >/dev/null
            continue
        fi
        # 원래 값 — 이미 측정 중이면 주석의 것(겹쳐 쌓지 않는다)
        # [JA] 元の値 — すでに計測中ならアノテーションのもの(重ねて積まない)
        if [ "$ann" = "-" ]; then
            ann="java_opts=$(sed -n 1p <<<"$st");heap=$(sed -n 2p <<<"$st");cpu=$(sed -n 3p <<<"$st");vt=$(sed -n 4p <<<"$st")"
        fi
        o_opts="$(b64d "$(jvm_field "$ann" java_opts)")"; o_heap="$(jvm_field "$ann" heap)"; o_cpu="$(jvm_field "$ann" cpu)"; o_vt="$(jvm_field "$ann" vt)"
        case "$vt" in 1) new_vt=true ;; 0) new_vt=false ;; *) new_vt="${o_vt:--}" ;; esac
        opts="$o_opts"
        if [ -n "$gc" ]; then
            opts="$(tr ' ' '\n' <<<"$opts" | { grep -vE '^-XX:[+-]Use[A-Za-z]*GC$' || true; } | tr '\n' ' ')"
            case "$gc" in
                serial) opts="$opts -XX:+UseSerialGC" ;; parallel) opts="$opts -XX:+UseParallelGC" ;; g1) opts="$opts -XX:+UseG1GC" ;;
                z) opts="$opts -XX:+UseZGC" ;; shenandoah) opts="$opts -XX:+UseShenandoahGC" ;;
            esac
        fi
        [ "$gclog" = "1" ] && opts="$opts $JVM_GC_LOG"
        # 첫 힙 = 최대 힙 — 비율은 이번 heap= · 원래 JVM_MAX_RAM_PERCENTAGE · 이미지 기본(ops/Dockerfile.runtime 의 ENV, 50) 순.
        # JAVA_OPTS 가 엔트리포인트에서 -XX:MaxRAMPercentage 뒤에 오므로 같은 비율을 숫자로 적는다(변수는 펼쳐지지 않는다).
        # [JA] 最初のヒープ = 最大ヒープ — 比率は今回の heap= · 元の JVM_MAX_RAM_PERCENTAGE · イメージ既定(50)の順。JAVA_OPTS はエントリポイントで -XX:MaxRAMPercentage の後に来るので同じ比率を数字で書く(変数は展開されない)。
        if [ "$xms" = "1" ]; then
            local xpct="${heap:-$o_heap}"; [ -n "$xpct" ] && [ "$xpct" != "-" ] || xpct="$JVM_IMAGE_HEAP_PERCENT"
            opts="$(tr ' ' '\n' <<<"$opts" | { grep -vE '^-XX:InitialRAMPercentage=' || true; } | tr '\n' ' ') -XX:InitialRAMPercentage=$xpct"
        fi
        [ "$pinning" = "1" ] && opts="$opts -Djdk.tracePinnedThreads=short"
        [ "$coh" = "1" ] && opts="$opts -XX:+UseCompactObjectHeaders"
        [ "$jfr" = "1" ] && opts="$opts $JVM_JFR"
        opts="$(sed -E 's/^ +| +$//g; s/ +/ /g' <<<"$opts")"
        kubectl -n "$APP_NS" annotate --overwrite "deploy/$d" "$JVM_ANNOTATION=$ann" >/dev/null
        info "$d JVM 측정 설정: JAVA_OPTS='$opts' heap=${heap:-$o_heap} cpu=${cpu:-$o_cpu} vt=$new_vt ($PUBLIC_URL) — 끝나면 ./ops/53-load-k6.sh jvm default $d"
        jvm_apply "$d" "$opts" "${heap:-$o_heap}" "${cpu:-$o_cpu}" "$new_vt"
    done
    for d in $svcs; do kubectl -n "$APP_NS" rollout status "deploy/$d" --timeout=600s; done
    if [ "$action" = "load" ]; then
        [ -z "$cpu" ] || info "CPU 한도만 바뀐다(요청은 그대로 — 스케줄 예산은 그대로다). 노드의 실제 CPU 는 kubectl top nodes 로 함께 본다"
        [ "$gclog" != "1" ] || info "GC 로그: kubectl -n $APP_NS cp <파드>:/var/log/jvm/gc.log ./gc.log (emptyDir — 파드를 지우기 전에)"
        [ -z "$vt" ] || info "가상 스레드 vt=$vt — JDK 21 이미지(jdk21-build)만 읽는다. JDK 17 이미지에서는 아무 일도 없다(이미지 판: ./ops/60-jvm-facts.sh 의 JDK 열)"
        [ "$jfr" != "1" ] || info "JFR 기록: kubectl -n $APP_NS exec <파드> -- tar -C /tmp/jfr -cf - . > rec.tar — 닫힌 조각(*.jfr)만 읽힌다(4MB 마다 닫힌다)"
        [ "$pinning" != "1" ] || info "pinning 기록: kubectl -n $APP_NS logs <파드> | grep -B2 -A12 'monitors:' (캐리어를 붙잡은 채 막힌 가상 스레드의 스택)"
        info "JVM 이 정말 그렇게 골랐는지: ./ops/60-jvm-facts.sh $svcs"
        # shellcheck disable=SC2086
        warm_notice $svcs
    fi
}
if [ "$SCENARIO" = "jvm" ]; then
    cmd_jvm "$@"
    exit 0
fi
if [ "$SCENARIO" = "logs" ]; then
    lab_cluster_or_die "게이트웨이 로그"
    save_gateway_logs manual
    exit 0
fi

# ── 결과 모아 보기 ───────────────────────────────────────────────────────
#
# 회차마다 summary.txt(k6 화면 그대로 — 진행 막대까지 길다) · meta.txt 를 따로 열지 않아도 되게 summary.json · meta.txt 에서
# 기록에 쓰는 값만 뽑는다(docs/83 §5). 엔드포인트별 응답 시간은 임계값을 건 이름만 summary.json 에 있다(k6 --summary-export).
# [JA] ── 結果をまとめて見る ── 回ごとの summary.txt(k6 の画面そのまま — 進行バーまで長い)・meta.txt を別々に開かなくてよいように、
#      summary.json・meta.txt から記録に使う値だけを抜き出す(docs/83 §5)。エンドポイント別の応答時間は、閾値をかけた名前だけが
#      summary.json にある(k6 --summary-export)。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
# [JA] 結果をまとめて見る — summary.json と meta.txt から記録に使う値だけを出す。
cmd_report() {
    command -v python3 >/dev/null 2>&1 || die "python3 가 필요하다"
    [ -d "$OUT" ] || die "결과 폴더가 없다: $OUT (OUT=<폴더> 로 바꿀 수 있다)"
    shift
    python3 -I - "$OUT" "$@" <<'PY'
import json, os, re, sys, unicodedata

out, picks = sys.argv[1], sys.argv[2:]
# 이름은 <시나리오>-<UTC 시각> — 시각 순으로(이름순이면 "가장 최근" 이 시나리오 이름에 따라 바뀐다)
# [JA] 名前は <シナリオ>-<UTC 時刻> — 時刻順に(名前順だと「最新」がシナリオ名によって変わる)
runs = sorted((d for d in os.listdir(out)
               if os.path.isdir(os.path.join(out, d)) and os.path.exists(os.path.join(out, d, "meta.txt"))),
              key=lambda d: (d.rsplit("-", 1)[-1], d))
if not runs:
    sys.exit(f"{out} 에 회차가 없다")

def meta(d):
    m, extra = {}, []
    with open(os.path.join(out, d, "meta.txt"), encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith(("deploy ", "node ", "hpa ")):
                extra.append(line)
                continue
            if line.startswith(("gateway_limits=", "db_pool=", "replicas_")):   # 값 안에 = 이 있다(이름=값 여럿) ／ [JA] 値の中に = がある(名前=値が複数)
                k, v = line.split("=", 1)
                m[k] = v.strip()
                continue
            for k, v in re.findall(r"(\w+)=(.*?)(?= \w+=|$)", line):
                m[k] = v.strip()
    return m, extra

def summary(d):
    p = os.path.join(out, d, "summary.json")
    if not os.path.exists(p):
        return {}
    with open(p, encoding="utf-8") as f:
        return json.load(f).get("metrics", {})

def width(t):
    return sum(2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in t)

def L(t, n):   # 한글은 두 칸 — 표가 어긋나지 않게 ／ [JA] ハングルは 2 桁 — 表がずれないように
    t = str(t)
    return t + " " * max(0, n - width(t))

def R(t, n):
    t = str(t)
    return " " * max(0, n - width(t)) + t

def num(x, digits=0):
    return "-" if x is None else f"{x:,.{digits}f}"

def pct(x):
    return "-" if x is None else f"{x * 100:.2f}%"

KEY = ("catalog-service", "gateway-server")   # 측정에서 늘리는 둘 — 늘 보인다 ／ [JA] 測定で増やす 2 つ — 常に表示する

def counts(v):
    return dict(x.split("=", 1) for x in (v or "").split() if "=" in x)

def replicas(m, extra):
    """서비스 → (시작, 최대, 끝). Prometheus(replicas_*) 가 없으면 kubectl 의 deploy 줄(시작만)."""
    st, mx, en = (counts(m.get(k)) for k in ("replicas_start", "replicas_max", "replicas_end"))
    if st or mx or en:
        return "Prometheus", {s: (st.get(s, "?"), mx.get(s, "?"), en.get(s, "?")) for s in sorted({*st, *mx, *en})}
    dep = {}
    for line in extra:
        mm = re.match(r"deploy (\S+) replicas=(\d+)", line)
        if mm:
            dep[mm.group(1)] = (mm.group(2),)
    return ("kubectl", dep) if dep else (None, {})

def key_max(m, extra):   # 한 줄 표의 "catalog·gateway" 최대(없으면 -) ／ [JA] 1 行の表の「catalog・gateway」の最大(なければ -)
    _, r = replicas(m, extra)
    return "·".join(r[k][1 if len(r[k]) > 1 else 0] if k in r else "?" for k in KEY) if r else "-"

def products(m):   # 검색 조합을 넓힌 회차(SPREAD=1) · 비중 회차(BROWSE_MIX)는 따로 보이게 — 같은 상품 수라도 견줄 수 없다 [JA] 検索の組み合わせを広げた回(SPREAD=1) · 比重の回(BROWSE_MIX)は別に見えるように — 同じ商品数でも比べられない
    p = m.get("products", "?")
    if m.get("spread") == "1":
        p = f"{p}·넓힘"
    return f"{p}·비중" if m.get("browse_mix") else p

def verdict(m):
    return {"0": "통과", "99": "넘음"}.get(m.get("exit"), f"exit={m.get('exit', '?')}")

def overview():
    print(" ".join([L("회차", 34), L("커밋", 9), R("도착률", 6), R("상품", 10), R("요청/초", 8), R("실패", 7),
                    R("p95", 7), R("p99", 7), R("레플리카", 8)]) + "  임계값")
    for d in runs:
        m, extra = meta(d)
        s = summary(d)
        dur = s.get("http_req_duration", {})
        print(" ".join([L(d, 34), L(m.get("git", "?"), 9), R(m.get("rate", "?"), 6), R(products(m)[:10], 10),
                        R(num(s.get("http_reqs", {}).get("rate"), 1), 8), R(pct(s.get("http_req_failed", {}).get("value")), 7),
                        R(num(dur.get("p(95)")), 7), R(num(dur.get("p(99)")), 7), R(key_max(m, extra), 8)]) + f"  {verdict(m)}")

def detail(d):
    m, extra = meta(d)
    s = summary(d)
    print(f"\n── {d} " + "─" * max(4, 60 - len(d)))
    print(f"  커밋 {m.get('git', '?')} · 도착률 {m.get('rate', '?')} · 단계 {m.get('stages', '?')} · 사용자 {m.get('users', '?')}"
          f" · 상품 {m.get('products', '?')} · 임계값 {verdict(m)}")
    if "review_rate" in m:
        print(f"  리뷰 쓰기: 초당 {m['review_rate']} — 리뷰마다 catalog 의 별점 갱신(updateRating — 그 상품의 캐시만)")
    if "contention_product" in m:
        contention(m, summary(d))
    if m.get("engine"):
        print(f"  검색 엔진: {m['engine']}(ENGINE 으로 적음 — 이름 검색만 이 엔진, 카테고리 목록 · 필터는 PostgreSQL)")
    if m.get("client_ips"):
        print(f"  손님 IP 흉내: {m['client_ips']}개(CF-Connecting-IP 198.18.0.0/15, 시작 번호 {m.get('client_ip_offset', '0')}) — 유입 제한은 손님마다")
    if m.get("split"):
        print(f"  부하 VM 나눔: {m['split']} — 전체 도착률 {m.get('total_rate', '?')} 중 이 VM {m.get('rate', '?')}"
              + (f" · 시작 {m['start_at']}" if m.get("start_at") else "") + " (report merge 로 합친다)")
    if m.get("spread") == "1" or m.get("filter_search", "0") not in ("0", ""):
        print(f"  검색 조합: 넓힘={m.get('spread', '0')} · 깊은 쪽 {m.get('deep_pages', '?')} · 이름 검색 쪽 {m.get('name_pages', '?')}"
              f" · 필터 검색 비율 {m.get('filter_search', '0')}")
    # 🐛 loadgen 에는 kubectl 이 없어 이 줄이 meta.txt 에 없다 — 없는 것을 "기본값" 으로 읽으면 안 된다
    # [JA] 🐛 loadgen には kubectl がなく、この行は meta.txt にない — ないものを「既定値」と読んではいけない
    if "db_pool" in m:
        print("  DB 커넥션 풀: " + (m["db_pool"] or "모두 기본값(5)"))
    if "gateway_limits" not in m:
        print("  게이트웨이 유입 제한: 기록 없음(이 기계에 kubectl 이 없다 — 429 가 0 이면 올라가 있었다)")
    else:
        print(f"  게이트웨이 유입 제한: {m['gateway_limits'] or '기본값(20 · 40)'}")
    src, r = replicas(m, extra)
    if src == "Prometheus":
        shown = [s for s, v in r.items() if s in KEY or any(x != "1" for x in v)]
        rest = len(r) - len(shown)
        print("  레플리카(시작 → 측정 중 최대 → 끝): " + " · ".join(f"{s} {' → '.join(r[s])}" for s in shown)
              + (f" · 나머지 {rest}개는 1" if rest else ""))
    elif src == "kubectl":
        shown = [s for s, v in r.items() if s in KEY or v[0] != "1"]
        print("  레플리카(시작, kubectl — 측정 중 HPA 가 늘린 것은 모른다): " + " · ".join(f"{s} {r[s][0]}" for s in shown))
    for k, v in m.items():
        if k == "replicas_note":
            print(f"  레플리카: {v}")
    if src is None and "replicas_note" not in m:
        print("  레플리카: 기록 없음(PROM=http://<obs-vm>:9090 을 주면 Prometheus 에서 읽는다)")
    if not s:
        print("  summary.json 이 없다 — k6 가 끝까지 돌지 못했다(summary.txt 를 본다)")
        return
    c = lambda k, f="count": s.get(k, {}).get(f)
    print(f"  요청 {num(c('http_reqs'))} (초당 {num(c('http_reqs', 'rate'), 1)}) · 실패 {pct(c('http_req_failed', 'value'))}"
          f" · 검사 {pct(c('checks', 'value'))} · 429 {num(c('rate_limited') or 0)} · HTML {num(c('not_json') or 0)}"
          f" · 못 보낸 반복 {num(c('dropped_iterations') or 0)} · 최대 VU {num(c('vus_max', 'value'))}")
    e = {"5xx": c("errors_5xx") or 0, "4xx": c("errors_4xx") or 0, "응답 없음": c("errors_no_response") or 0}
    print("  오류(429 제외): " + " · ".join(f"{k} {num(v)}" for k, v in e.items()))
    per = []
    for k, v in sorted(s.items()):
        mm = re.match(r"errors_(5xx|4xx)\{name:(.+)\}$", k)
        if mm and (v.get("count") or 0) > 0:
            per.append(f"{mm.group(2)} {mm.group(1)} {num(v['count'])}")
    if per:
        print("    엔드포인트별: " + " · ".join(per))
    rows = [("전체", s.get("http_req_duration"))]
    rows += sorted((k[len("http_req_duration{name:"):-1], v) for k, v in s.items() if k.startswith("http_req_duration{name:"))
    if "purchase_duration" in s:
        rows.append(("구매 한 번(purchase)", s["purchase_duration"]))
    print("  " + L("응답 시간(ms)", 22) + " " + " ".join(R(h, 8) for h in ("avg", "p50", "p95", "p99", "max")))
    for name, v in rows:
        if v and (v.get("max") or 0) > 0:   # 표본이 없는 이름(데이터 규모 모드 밖의 search_deep 등)은 0 뿐이다 ／ [JA] 標本のない名前(データ規模モード外の search_deep など)は 0 しかない
            print("    " + L(name, 20) + " " + " ".join(R(num(v.get(k)), 8) for k in ("avg", "p(50)", "p(95)", "p(99)", "max")))
    for line in extra:
        if line.startswith("hpa "):
            print(f"  {line}")

def contention(m, s):
    """재고 경합 — 회차마다 받아진 주문 · 재고 부족 거절 · 늦음, 받아진 것이 재고를 넘으면 초과 판매."""
    stock = int(m["stock"]) if m.get("stock", "").isdigit() else None
    print(f"  재고 경합: 상품 {m.get('contention_product', '?')} · 재고 {m.get('stock', '?')} · 사용자 {m.get('users', '?')}"
          f" · 회차 {m.get('rounds', '?')} · 붙잡는 시간 {m.get('hold_seconds', '?')}초")
    cnt = lambda k: int((s.get(k) or {}).get("count") or 0)
    for r in range(int(m["rounds"]) if m.get("rounds", "").isdigit() else 0):
        a = cnt(f"contention_accepted{{round:{r}}}")
        flag = "" if stock is None else (f" ← 초과 판매 {a - stock}" if a > stock else (f" (덜 팔림 {stock - a})" if a < stock else " = 재고"))
        print(f"    회차 {r}: 받아짐 {a}{flag} · 재고 부족 거절 {cnt(f'contention_short_create{{round:{r}}}')}"
              f" · 늦음 {cnt(f'contention_late{{round:{r}}}')}")
    print(f"    입금 안내에서의 재고 부족 {cnt('contention_short_start')} · 그 밖의 거절 {cnt('contention_refused')} · 오류 {cnt('contention_errors')}"
          "  (덜 팔리거나 초과면 order 의 order_stock_hold_total{result=\"unavailable\"} 를 본다 — 예약 없이 간 주문)")

def resolve(x):
    name = os.path.basename(os.path.normpath(x))
    if name not in runs:
        sys.exit(f"그런 회차가 없다: {x} ({out})")
    return name

def merge(names):
    """부하 VM 여러 대의 같은 회차 — 횟수는 더하고, 실패율은 요청 수로 가중, 백분위는 합칠 수 없어 VM 마다 · 가장 나쁜 값."""
    if len(names) < 2:
        sys.exit("report merge 에는 회차 폴더가 둘 이상 필요하다(다른 VM 의 폴더를 OUT 아래로 복사해 와서)")
    rows = []
    for d in names:
        m, _ = meta(d)
        rows.append((d, m, summary(d)))
    print(" ".join([L("회차(VM)", 34), L("나눔", 6), R("요청", 9), R("요청/초", 8), R("실패", 7), R("p95", 7), R("p99", 7)]) + "  임계값")
    reqs = rate = failed = 0
    errs = {"5xx": 0, "4xx": 0, "응답 없음": 0, "429": 0}
    for d, m, s in rows:
        n = (s.get("http_reqs") or {}).get("count") or 0
        f = ((s.get("http_req_failed") or {}).get("value") or 0) * n
        reqs += n
        rate += (s.get("http_reqs") or {}).get("rate") or 0
        failed += f
        for k, key in (("5xx", "errors_5xx"), ("4xx", "errors_4xx"), ("응답 없음", "errors_no_response"), ("429", "rate_limited")):
            errs[k] += (s.get(key) or {}).get("count") or 0
        dur = s.get("http_req_duration") or {}
        print(" ".join([L(d, 34), L(m.get("split", "-"), 6), R(num(n), 9), R(num((s.get("http_reqs") or {}).get("rate"), 1), 8),
                        R(pct(f / n if n else None), 7), R(num(dur.get("p(95)")), 7), R(num(dur.get("p(99)")), 7)]) + f"  {verdict(m)}")
    worst = lambda k: max(((s.get("http_req_duration") or {}).get(k) or 0) for _, _, s in rows)
    splits = sorted({m.get("split", "-") for _, m, _ in rows})
    print(f"\n  합계: 요청 {num(reqs)} (초당 {num(rate, 1)} — 같은 시간에 돈 VM 의 합) · 실패 {pct(failed / reqs if reqs else None)}"
          f" · 오류 " + " · ".join(f"{k} {num(v)}" for k, v in errs.items()))
    print(f"  p95 · p99(VM 중 가장 나쁜 값 — 백분위는 요약에서 합칠 수 없다): {num(worst('p(95)'))} · {num(worst('p(99)'))}ms")
    if len(splits) != len(rows) or "-" in splits:
        print("  ⚠️  나눔 값(split)이 겹치거나 없다 — 같은 회차의 VM 들인지 확인(SPLIT=1/2 · 2/2 …)")

if picks[:1] == ["merge"]:
    merge([resolve(x) for x in picks[1:]])
elif not picks:
    overview()
    detail(runs[-1])
elif picks == ["all"]:
    overview()
    for d in runs:
        detail(d)
else:
    for d in map(resolve, picks):
        detail(d)
PY
}
if [ "$SCENARIO" = "report" ]; then
    cmd_report "$@"
    exit 0
fi

# ── 천장 찾기(docs/91 §4 · docs/89 단계 0) ────────────────────────────────────────
#
# 도착률을 계단으로 올리며 계단마다 이 스크립트를 한 번씩 다시 부른다(같은 검사 · 같은 meta.txt). 계단이 끝날 때마다 k6 요약으로 SLO 를
# 보고(p99 · 5xx 비율 — 목표는 observability/alert-rules.yml 의 slo 그룹과 같다), Prometheus 가 있으면 그 계단 동안의 서버 쪽 숫자를
# 남긴다: 서비스별 요청/초 · 파드 수(→ 파드당) · CPU · DB 커넥션 대기 · Kafka 컨슈머 지연. SLO 가 깨진 계단에서 멈춘다 — 그 앞 계단이 천장.
# 부하기가 도착률을 못 맞추면(dropped_iterations) 멈춘다 — 두 경우를 가른다: VU 가 모두 쓰였고 반복이 길어졌으면(도착률 × 반복 평균 ≥ 최대 VU)
# 서버가 느려져 VU 상한에 걸린 것(VU 를 올린다 · 5xx 나 p99 도 깨졌으면 그대로 서버 천장), 아니면 부하기 자체가 모자란 것(부하 VM 을 늘린다 —
# SPLIT 은 ceiling 과 함께 쓰지 않는다). 막힌 곳 후보에는 게이트웨이 라우트별 5xx · 격벽(bulkhead)의 남은 자리도 — 5xx 를 직접 만든 곳.
# [JA] dropped は二つに分ける — VU を使い切り反復が延びた(サーバーが遅い → VU 上限)か、負荷機そのものが足りないか。
#      ゲートウェイのルート別 5xx · バルクヘッドの残り枠も候補に出す。
# [JA] 天井探し — 到着率を階段で上げ、階段ごとにこのスクリプトを一回ずつ呼ぶ。k6 の要約で SLO(p99 · 5xx)を見て、Prometheus があれば
#      その間のサービス別リクエスト/秒 · Pod 数 · CPU · DB 接続待ち · Kafka 遅延を残す。SLO が破れた階段で止まる — その前が天井。
cmd_ceiling() {
    shift
    local scenario="${1:-}"
    if [ "$scenario" = "rejudge" ]; then
        cmd_ceiling_rejudge "${2:-}"
        return
    fi
    case "$scenario" in
        browse|mixed) : "${CEILING_P99_MS:=300}"; CEILING_METRIC="http_req_duration"; : "${CEILING_TARGET_RPS:=1000}" ;;
        order)        : "${CEILING_P99_MS:=1000}"; CEILING_METRIC="http_req_duration{name:order_create}" ;;
        *) die "ceiling <browse|order|mixed> — 천장을 잴 시나리오" ;;
    esac
    [ -z "${STAGES:-}" ] || die "ceiling 은 STAGES 를 직접 만든다 — CEILING_RATES · CEILING_HOLD · CEILING_RAMP 로"
    [ -z "${SPLIT:-}" ] || die "ceiling 은 SPLIT 과 함께 쓰지 않는다 — 계단마다 판정하려면 한 부하기의 요약이 전부여야 한다"
    # 운영에는 걸지 않는다 — 계단마다 다시 부르는 쪽도 거절하지만, 폴더를 만들기 전에
    # [JA] 運用にはかけない — 段ごとに呼び直す側も拒否するが、フォルダを作る前に
    case "$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')" in
        ysyproject.com|*.ysyproject.com) die "운영 주소에는 부하를 걸지 않는다 — 실습 클러스터(GATEWAY=https://shop.lab)에서 잰다(docs/71 §1 · docs/91 §4)" ;;
    esac
    local rates="${CEILING_RATES:-10,20,50,100,200,400}" hold="${CEILING_HOLD:-3m}" ramp="${CEILING_RAMP:-30s}"
    local max5xx="${CEILING_MAX_5XX:-0.001}"
    # 🐛 2026-11-25 실습: 명령 앞의 오타(`epdnPROM=…`)로 PROM 이 빠져 order 천장 회차가 경고 한 줄과 함께 서버 쪽 숫자 없이 끝났다
    #    (30분 측정 — 나중에 손으로 다시 물었다). 이제 없으면 시작하지 않는다 — 되살리기는 `ceiling rejudge`.
    # [JA] PROM がなければ始めない — 打ち間違いで PROM が抜け、30 分の測定がサーバー側の数字なしで終わった。復元は ceiling rejudge。
    [ -n "${PROM:-${PROM_RW:-}}" ] || [ "${CEILING_NO_PROM:-}" = "1" ] \
        || die "PROM 이 없다 — 서버 쪽 숫자(CPU · 커넥션 대기 · GC)가 천장의 '막힌 곳' 이다. PROM=http://<obs-vm>:9090 을 주거나, k6 쪽만이면 CEILING_NO_PROM=1"
    [[ "$rates" =~ ^[1-9][0-9]*(,[1-9][0-9]*)*$ ]] || die "CEILING_RATES 는 쉼표로 나눈 양의 정수(예 10,20,50)"
    # 운영 묵음을 걸기 전에 — 여기서 멈추면 걸어 둔 묵음이 남는다
    # [JA] 本番のサイレンスをかける前に — ここで止まるとかけたサイレンスが残る
    case "$scenario" in browse|mixed) ceiling_es_guard ;; esac
    local prod_url; prod_url="$(cluster_public_url)"
    if is_prod_url "$prod_url" || [ "${PROD_READONLY:-}" = "1" ]; then
        prod_readonly_guard "$scenario" "${rates##*,}"
        local n_steps; n_steps="$(tr ',' '\n' <<< "$rates" | wc -l)"
        prod_confirm "ceiling $scenario · 계단 $rates"
        prod_silence_start $(( n_steps * 5 + 30 ))
    fi
    [[ "$hold" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$ramp" =~ ^[1-9][0-9]*[sm]$ ]] || die "CEILING_HOLD · CEILING_RAMP 는 30s · 3m 모양"
    [[ "$CEILING_P99_MS" =~ ^[1-9][0-9]*$ ]] || die "CEILING_P99_MS 는 양의 정수(ms)"
    [[ "$max5xx" =~ ^0(\.[0-9]+)?$ ]] || die "CEILING_MAX_5XX 는 0 ~ 1 미만의 비율(예 0.001)"
    [ -z "${CEILING_TARGET_RPS:-}" ] || [[ "$CEILING_TARGET_RPS" =~ ^[1-9][0-9]*$ ]] || die "CEILING_TARGET_RPS 는 양의 정수(요청/초)"
    [[ "${CEILING_GC_OVERHEAD:-0.10}" =~ ^0\.[0-9]*[1-9][0-9]*$ ]] || die "CEILING_GC_OVERHEAD 는 0 과 1 사이 소수(예 0.10)"
    command -v python3 >/dev/null 2>&1 || die "python3 가 필요하다"

    local stamp dir prev="" r t0 t1 step
    stamp="$(date -u +%Y%m%dT%H%M%SZ)"
    dir="$OUT/ceiling-$scenario-$stamp"
    mkdir -p "$dir/steps"
    local prom="${PROM:-${PROM_RW:-}}"; prom="${prom%/api/v1/write}"
    { echo "scenario=$scenario rates=$rates hold=$hold ramp=$ramp"
      echo "slo_p99_ms=$CEILING_P99_MS slo_metric=$CEILING_METRIC slo_max_5xx=$max5xx target_rps=${CEILING_TARGET_RPS:-}"
      echo "git=$(git -C "$HERE/.." rev-parse --short HEAD 2>/dev/null || echo '?') prom=${prom:-없음} prom_env=${PROM_ENV:-demo}"; } > "$dir/ceiling.meta"
    info "천장 찾기 $scenario — 계단 $rates (계단마다 $ramp 올리고 $hold 유지) · SLO p99 ≤ ${CEILING_P99_MS}ms · 5xx ≤ $max5xx (결과: $dir)"
    [ -n "$prom" ] || warn "PROM 이 없다 — 서버 쪽 숫자(파드당 요청/초 · CPU · 커넥션 대기 · Kafka 지연) 없이 k6 쪽만 남긴다"

    # k6 Job(ops/tools/k6-job.sh)의 시간 상한 — 계단 하나(올리기 + 유지 + 내림 10초) + 여유 10분(파드 기동 · setup · 마무리), 최소 3600.
    # 🐛 2026-11-30 운영 HPA 소크(CEILING_HOLD=60m): 상한이 기본 3600초라 유지 60분 + 올리기 · 마무리에서 Job 이 끊겨(요약 없음 · exit 1)
    #    한 시간 부하가 '측정 무효' 로 끝났다. 직접 준 K6_TIMEOUT_SECONDS 는 그대로. 로컬 k6 는 이 값을 읽지 않는다.
    # [JA] k6 Job の時間上限 — 段 1 つ(上げ + 維持 + 下げ 10 秒)+ 余裕 10 分、最小 3600。既定 3600 で 60 分維持の Job が切れた(2026-11-30)。
    local job_timeout="${K6_TIMEOUT_SECONDS:-}"
    if [ -z "$job_timeout" ]; then
        job_timeout=$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 + 600 ))
        [ "$job_timeout" -ge 3600 ] || job_timeout=3600
    fi

    IFS=',' read -r -a steps <<< "$rates"
    for r in "${steps[@]}"; do
        if [ -n "$prev" ] && [ "$r" -le "$prev" ]; then die "CEILING_RATES 는 커지는 순서여야 한다($prev → $r)"; fi
        prev="$r"
        t0="$(date -u +%s)"
        set +e
        CEILING_STEP=1 K6_TIMEOUT_SECONDS="$job_timeout" OUT="$dir/steps/$r" RATE="$r" STAGES="$ramp:$r,$hold:$r,10s:0" bash "$0" "$scenario" > "$dir/steps/$r.log" 2>&1
        local rc=$?
        set -e
        t1="$(date -u +%s)"
        step="$(ls -d "$dir/steps/$r/$scenario"-* 2>/dev/null | tail -1 || true)"
        if [ -z "$step" ] || [ ! -f "$step/summary.json" ]; then
            tail -5 "$dir/steps/$r.log" >&2 || true
            die "계단 $r 이 요약 없이 끝났다(exit $rc) — $dir/steps/$r.log"
        fi
        echo "$r $t0 $t1 $rc $step" >> "$dir/steps.txt"
        # 🔴 부하가 실제로 돌지 않은 계단은 '통과' 가 아니다 — k6 의 0(임계값 통과) · 99(임계값 넘음)만 측정이다. 2026-11-21 운영 첫 측정에서
        #    k6 가 setup 에서 107 로 멈췄는데(요청 1개 · 반복 0) 계단마다 'p99 0ms · 통과' 로 적혔다. [JA] 負荷が回らなかった段は「通過」ではない。
        case "$rc" in
            0|99) ;;
            *) tail -5 "$dir/steps/$r.log" >&2 || true
               die "계단 $r — k6 가 $rc 로 끝났다(부하가 돌지 않았다, 측정 무효) — $dir/steps/$r.log" ;;
        esac
        if [ "$(python3 -I -c 'import json,sys; print(int((json.load(open(sys.argv[1])).get("metrics",{}).get("iterations") or {}).get("count") or 0))' "$step/summary.json" 2>/dev/null || echo 0)" = "0" ]; then
            die "계단 $r — 반복이 0 이다(부하가 돌지 않았다, 측정 무효) — $dir/steps/$r.log"
        fi
        if ! ceiling_judge "$dir" "$r" "$step" "$t0" "$t1" "$prom" "$max5xx" "$(duration_seconds "$hold")" \
                "$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 ))"; then
            break
        fi
    done
    ceiling_table "$dir"
}

# duration_seconds <k6 기간> — 30s · 3m · 1m30s · 2h → 초(모르는 꼴이면 0)
# [JA] duration_seconds <k6 の期間> — 30s · 3m · 1m30s · 2h → 秒(知らない形なら 0)
duration_seconds() {
    local d="$1" total=0 n u
    [[ "$d" =~ ^([0-9]+[hms])+$ ]] || { echo 0; return; }
    while [[ "$d" =~ ^([0-9]+)([hms])(.*)$ ]]; do
        n="${BASH_REMATCH[1]}"; u="${BASH_REMATCH[2]}"; d="${BASH_REMATCH[3]}"
        case "$u" in h) total=$(( total + n * 3600 )) ;; m) total=$(( total + n * 60 )) ;; s) total=$(( total + n )) ;; esac
    done
    echo "$total"
}

# ceiling_judge <폴더> <계단> <회차 폴더> <시작> <끝> <PROM> <5xx 상한> — 한 줄을 ceiling.tsv 에. SLO 가 깨졌거나 부하기가 모자라면 1
# [JA] ceiling_judge <フォルダ> <段> <回のフォルダ> <開始> <終了> <PROM> <5xx 上限> — 1 行を ceiling.tsv に。SLO が破れたか負荷生成側が足りなければ 1
ceiling_judge() {
    local dir="$1" r="$2" step="$3" t0="$4" t1="$5" prom="$6" max5xx="$7" hold_s="${8:-0}" load_s="${9:-0}" w q te
    # 서버 쪽 숫자는 계단의 **유지 구간**만 — k6 가 끝난 시각에서 내림(10s)을 뺀 순간까지 hold 길이.
    # 🐛 2026-11-24 실습: 예전에는 k6 실행 전체(t0 ~ t1)였다 — order 는 계단마다 계정 로그인 setup(200 계정 ≈ 4분, 부하 0)이
    #    섞여 CPU · 요청/초가 절반 아래로 희석됐다(계단 50: 표 catalog CPU 38% · 308/초, 실제 유지 구간 88 ~ 91% · ~680/초).
    #    [JA] サーバー側の数字は段の維持区間だけ — 以前は k6 実行全体で、order はログイン setup(負荷 0)が混ざって半分以下に薄まった。
    if [ "$hold_s" -ge 60 ] 2>/dev/null; then
        w="$hold_s"; te=$(( t1 - 10 ))
    else
        w=$(( t1 - t0 )); [ "$w" -ge 60 ] || w=60; te="$t1"
    fi
    : > "$dir/prom-$r.txt"
    if [ -n "$prom" ]; then
        prom_match
        local sel="$PROM_MATCH"
        for q in "rps|sum by (service) (rate(http_server_requests_seconds_count{$sel}[${w}s]))" \
                 "pods|max_over_time((count by (service) (up{$sel} == 1))[${w}s:15s])" \
                 "cpu|max by (service) (avg_over_time(process_cpu_usage{$sel}[${w}s]))" \
                 "pending|max by (service) (max_over_time(hikaricp_connections_pending{$sel}[${w}s]))" \
                 "lag|max by (service) (max_over_time(kafka_consumer_fetch_manager_records_lag_max{$sel}[${w}s]))" \
                 "gc|max by (service) (max_over_time(jvm_gc_overhead{$sel}[${w}s]))" \
                 "pause|max by (service) (max_over_time(jvm_gc_pause_seconds_max{$sel}[${w}s]))" \
                 "alloc|sum by (service) (rate(jvm_gc_memory_allocated_bytes_total{$sel}[${w}s]))" \
                 "oldgen|max by (service) (max_over_time(jvm_memory_usage_after_gc{$sel,area=\"heap\",pool=\"long-lived\"}[${w}s]))" \
                 "gctype|count by (service, gc) (jvm_gc_pause_seconds_count{$sel})" \
                 "gw5xx|sum by (routeId) (increase(spring_cloud_gateway_requests_seconds_count{$sel,httpStatusCode=~\"5..\"}[${w}s]))" \
                 "bhmin|min by (name) (min_over_time(resilience4j_bulkhead_available_concurrent_calls{$sel}[${w}s]))" \
                 "bhmax|max by (name) (max_over_time(resilience4j_bulkhead_max_allowed_concurrent_calls{$sel}[${w}s]))"; do
            printf '%s\t' "${q%%|*}" >> "$dir/prom-$r.txt"
            curl -fsS --max-time 10 -G "$prom/api/v1/query" --data-urlencode "query=${q#*|}" --data-urlencode "time=$te" 2>/dev/null \
                | tr -d '\n' >> "$dir/prom-$r.txt" || true
            echo >> "$dir/prom-$r.txt"
        done
    fi
    python3 -I - "$dir" "$r" "$step" "$max5xx" "$CEILING_P99_MS" "$CEILING_METRIC" "${CEILING_GC_OVERHEAD:-0.10}" "$load_s" <<'PY'
import json, re, sys
d, r, step, max5xx, p99max, metric, gcmax, load_s = sys.argv[1:9]
# GC 종류 — jvm_gc_pause 의 gc 라벨에서(1 코어 파드는 JVM 이 SerialGC 를 고른다, docs/91 §4-3)
# [JA] GC の種類 — jvm_gc_pause の gc ラベルから(1 コアの Pod では JVM が SerialGC を選ぶ、docs/91 §4-3)
GC_KIND = (("G1 ", "G1"), ("Copy", "Serial"), ("MarkSweepCompact", "Serial"), ("PS ", "Parallel"), ("ZGC", "ZGC"), ("Shenandoah", "Shenandoah"))
s = json.load(open(f"{step}/summary.json", encoding="utf-8")).get("metrics", {})
reqs = (s.get("http_reqs") or {}).get("count") or 0
rps = (s.get("http_reqs") or {}).get("rate") or 0
# 요청/초는 부하 구간(올림 + 유지 + 내림)으로 나눈다 — k6 의 rate 는 setup(로그인)까지 포함한 전체 시간으로 나눠 order 에서 희석됐다
# [JA] 要求/秒は負荷区間(上げ + 維持 + 下げ)で割る — k6 の rate は setup(ログイン)まで含む全時間で割るため order で薄まっていた
if int(load_s or 0) > 0 and reqs:
    rps = reqs / int(load_s)
e5 = sum((v or {}).get("count") or 0 for k, v in s.items() if re.match(r"errors_5xx\{name:.+\}$", k))
ratio5 = e5 / reqs if reqs else 0
p99 = (s.get(metric) or {}).get("p(99)")
dropped = (s.get("dropped_iterations") or {}).get("count") or 0
iters = (s.get("iterations") or {}).get("count") or 0
vus = s.get("vus_max") or {}
vmax = vus.get("max") or vus.get("value") or 0
iter_ms = (s.get("iteration_duration") or {}).get("avg") or 0
srv = {}
# 게이트웨이 쪽 — 라우트별 5xx(유지 구간의 수) · 격벽별 남은 자리 최소 / 상한. 🐛 2026-11-26 실습: order 천장 세 회차의 5xx 가 모두
# 게이트웨이 격벽 orderServiceCircuitBreaker(파드당 25 · 대기 0)의 거절이었는데 표의 후보는 catalog 커넥션 대기뿐이라 원인을 잘못 짚었다.
# [JA] ゲートウェイ側 — ルート別 5xx · バルクヘッドの残り枠。三回の 5xx は全部バルクヘッド拒否だったが、候補は catalog 接続待ちだけだった。
gw5xx, bhmin, bhmax = {}, {}, {}
try:
    for line in open(f"{d}/prom-{r}.txt", encoding="utf-8"):
        key, _, body = line.rstrip("\n").partition("\t")
        try:
            res = json.loads(body)["data"]["result"]
        except Exception:
            continue
        if key in ("gw5xx", "bhmin", "bhmax"):
            label = "routeId" if key == "gw5xx" else "name"
            for x in res:
                v = float(x["value"][1])
                if x["metric"].get(label) and v == v:
                    {"gw5xx": gw5xx, "bhmin": bhmin, "bhmax": bhmax}[key][x["metric"][label]] = v
            continue
        for x in res:
            name = x["metric"].get("service", "?")
            if key == "gctype":
                gc = x["metric"].get("gc", "")
                kind = next((k for p, k in GC_KIND if gc.startswith(p)), gc or "?")
                kinds = srv.setdefault(name, {}).setdefault("gctype", [])
                if kind not in kinds:
                    kinds.append(kind)
                continue
            v = float(x["value"][1])
            if v == v:   # NaN 은 버린다 ／ [JA] NaN は捨てる
                srv.setdefault(name, {})[key] = v
except FileNotFoundError:
    pass
why = []
p99_bad = p99 is not None and p99 > float(p99max)
if p99 is None:
    why.append(f"{metric} 의 p(99) 가 요약에 없다")
elif p99_bad:
    why.append(f"p99 {p99:.0f}ms > {p99max}ms")
e5_bad = ratio5 > float(max5xx)
if e5_bad:
    why.append(f"5xx {ratio5:.3%} > {float(max5xx):.3%}")
short = iters and dropped / (iters + dropped) > 0.01
# VU 상한 — 리틀의 법칙: 필요한 VU = 도착률 × 반복 평균. 최대 VU 를 다 썼고 그만큼 필요했다면 부하기가 아니라 반복(서버)이 느려진 것.
# 🐛 2026-11-26 실습: 계단 70 에서 VU 200 이 모두 쓰이고 반복이 3.1초(필요 217)였는데 "부하 VM 을 늘린다" 고 안내했다 — 두 회차 연속.
# [JA] VU 上限 — 必要 VU = 到着率 × 反復平均。VU を使い切っていれば負荷機ではなく反復(サーバー)が遅い。
need = int(r) * iter_ms / 1000.0
vu_cap = bool(short) and vmax > 0 and need >= 0.95 * vmax
if short and vu_cap:
    why.append(f"VU 상한에 걸렸다(dropped {dropped:.0f} · 최대 VU {vmax:.0f} 모두 사용 · 반복 평균 {iter_ms / 1000:.1f}s × {r}/초 = 필요 {need:.0f})"
               " — 부하 VM 이 아니라 반복이 느려졌다: VU 상한(order · mixed 는 USERS)을 올리거나 서버를 본다")
elif short:
    why.append(f"부하기가 도착률을 못 맞췄다(dropped {dropped:.0f}) — 부하 VM 을 늘린다")
# 서버 천장으로 볼 것: 5xx 는 늘 서버 쪽, p99 는 VU 상한일 때만(부하기 자체가 모자라면 k6 쪽 지연이 섞인다)
# [JA] サーバーの天井と見るもの: 5xx は常にサーバー側、p99 は VU 上限のときだけ(負荷生成器が足りないと k6 側の遅延が混ざる)
server_bad = e5_bad or (p99_bad and (vu_cap or not short))
# 막힌 곳 후보 — CPU 0.8 이상 · 커넥션 대기 > 0 · Kafka 지연 > 1000 · GC 부담 ≥ CEILING_GC_OVERHEAD(0.10) · GC 뒤 힙 ≥ 90%
# (GC 부담은 JVM 의 GC 정지 시간 ÷ 지난 5분 — 계단이 짧으면 앞 계단의 몫이 섞인다. GC 뒤 힙은 오래 사는 영역의 사용 비율)
# [JA] 詰まりどころの候補 — CPU 0.8 以上・接続待ち > 0・Kafka 遅延 > 1000・GC 負担 ≥ CEILING_GC_OVERHEAD(0.10)・GC 後ヒープ ≥ 90%(GC 負担は JVM の GC 停止時間 ÷ 直近 5 分 — 段が短いと前の段の分が混ざる。GC 後ヒープは長寿命領域の使用率)
hints = []
for route, n in sorted(gw5xx.items()):
    if n >= 1:
        hints.append(f"게이트웨이 → {route} 5xx {n:.0f}건")
for name, lo in sorted(bhmin.items()):
    hi = bhmax.get(name) or 0
    if hi > 0 and lo <= hi * 0.1:
        hints.append(f"게이트웨이 격벽 {name} 남은 자리 최소 {lo:.0f}/{hi:.0f}")
for name, v in sorted(srv.items()):
    if v.get("cpu", 0) >= 0.8:
        hints.append(f"{name} CPU {v['cpu']:.0%}")
    if v.get("pending", 0) > 0:
        hints.append(f"{name} 커넥션 대기 {v['pending']:.0f}")
    if v.get("lag", 0) > 1000:
        hints.append(f"{name} Kafka 지연 {v['lag']:.0f}")
    if v.get("gc", 0) >= float(gcmax):
        hints.append(f"{name} GC 부담 {v['gc']:.0%}")
    if v.get("oldgen", 0) >= 0.9:
        hints.append(f"{name} GC 뒤 힙 {v['oldgen']:.0%}")
row = {"rate": int(r), "rps": rps, "p99": p99, "e5": ratio5, "ok": not why, "why": why, "hints": hints, "srv": srv,
       "step": step.rsplit("/", 1)[-1], "short": bool(short), "vu_cap": vu_cap, "server_bad": bool(server_bad),
       "gw5xx": gw5xx, "bulkhead": {k: [bhmin[k], bhmax.get(k)] for k in bhmin}}
with open(f"{d}/ceiling.jsonl", "a", encoding="utf-8") as f:
    f.write(json.dumps(row, ensure_ascii=False) + "\n")
print(f">>> 계단 {r}: 요청/초 {rps:.1f} · p99 {('%.0f' % p99) if p99 is not None else '?'}ms · 5xx {ratio5:.3%} → "
      + ("통과" if not why else "멈춤 — " + " · ".join(why)) + (("  (후보: " + ", ".join(hints) + ")") if hints else ""))
sys.exit(0 if not why else 1)
PY
}

# ceiling rejudge <폴더> — 끝난 ceiling 의 서버 쪽 숫자를 steps.txt 의 계단 시각(유지 구간)으로 Prometheus 에 다시 묻고 ceiling.md 를 새로 만든다.
# k6 쪽(p99 · 5xx · 요청/초)은 계단마다의 summary.json 그대로 — 판정은 같고 '막힌 곳 후보' · 서비스별 표가 채워진다. 원래 ceiling.md ·
# ceiling.jsonl 은 처음 한 번 .orig 로 남긴다. Prometheus 보존 기간(실습 15일) 안이어야 한다.
# [JA] 終わった ceiling のサーバー側の数字を段の時刻(維持区間)で Prometheus に問い直し、ceiling.md を作り直す。元は .orig に残す。
cmd_ceiling_rejudge() {
    local dir="${1%/}"
    [ -n "$dir" ] && [ -f "$dir/steps.txt" ] && [ -f "$dir/ceiling.meta" ] \
        || die "ceiling rejudge <결과 폴더> — steps.txt · ceiling.meta 가 있는 ceiling 결과 폴더(예 ./load-results/ceiling-order-…)"
    local prom="${PROM:-${PROM_RW:-}}"; prom="${prom%/api/v1/write}"
    [ -n "$prom" ] || die "PROM 이 필요하다 — 그 시각의 지표가 남아 있는 Prometheus(PROM=http://<obs-vm>:9090)"
    command -v python3 >/dev/null 2>&1 || die "python3 가 필요하다"
    local meta="$dir/ceiling.meta" hold ramp max5xx r t0 t1 rc step st
    hold="$(sed -n 's/.* hold=\([^ ]*\).*/\1/p' "$meta" | head -1)"; ramp="$(sed -n 's/.* ramp=\([^ ]*\).*/\1/p' "$meta" | head -1)"
    CEILING_P99_MS="$(sed -n 's/^slo_p99_ms=\([0-9]*\).*/\1/p' "$meta")"
    CEILING_METRIC="$(sed -n 's/.* slo_metric=\([^ ]*\).*/\1/p' "$meta")"
    max5xx="$(sed -n 's/.* slo_max_5xx=\([^ ]*\).*/\1/p' "$meta")"
    : "${PROM_ENV:=$(sed -n 's/.* prom_env=\([^ ]*\).*/\1/p' "$meta")}"
    [[ "$hold" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$ramp" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$CEILING_P99_MS" =~ ^[1-9][0-9]*$ ]] && [ -n "$CEILING_METRIC" ] \
        && [[ "$max5xx" =~ ^0(\.[0-9]+)?$ ]] || die "$meta 를 읽지 못했다(hold · ramp · slo_p99_ms · slo_metric · slo_max_5xx)"
    local f; for f in ceiling.md ceiling.jsonl; do
        [ -f "$dir/$f" ] && [ ! -f "$dir/$f.orig" ] && cp "$dir/$f" "$dir/$f.orig"
    done
    : > "$dir/ceiling.jsonl"
    sed -i -E "s#^(git=[^ ]*) prom=.*#\1 prom=$prom prom_env=${PROM_ENV:-demo} rejudged=$(date -u +%Y%m%dT%H%M%SZ)#" "$meta"
    info "다시 묻기 — $dir (유지 $hold · Prometheus $prom)"
    while read -r r t0 t1 rc step; do
        [ -n "$r" ] || continue
        st="$dir/steps/$r/$(basename "$step")"   # steps.txt 의 경로는 그때의 작업 폴더 기준 — 폴더 안에서 다시 찾는다 [JA] steps.txt のパスはその時の作業フォルダ基準 — フォルダの中で探し直す
        [ -f "$st/summary.json" ] || die "계단 $r 의 요약이 없다 — $st/summary.json"
        ceiling_judge "$dir" "$r" "$st" "$t0" "$t1" "$prom" "$max5xx" "$(duration_seconds "$hold")" \
            "$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 ))" || true
    done < "$dir/steps.txt"
    ceiling_table "$dir"
}

# ceiling_table <폴더> — ceiling.md(계단마다 한 줄 + 서비스별 파드당 요청/초 · CPU · 대기 · 지연)
# [JA] ceiling_table <フォルダ> — ceiling.md(段ごとに 1 行 + サービス別の Pod あたりリクエスト/秒 · CPU · 待ち · レイテンシ)
ceiling_table() {
    python3 -I - "$1" <<'PY'
import json, sys
d = sys.argv[1]
meta = dict(kv.split("=", 1) for line in open(f"{d}/ceiling.meta", encoding="utf-8") for kv in line.split())
rows = [json.loads(l) for l in open(f"{d}/ceiling.jsonl", encoding="utf-8")] if __import__("os").path.exists(f"{d}/ceiling.jsonl") else []
passed = [x for x in rows if x["ok"]]
last = rows[-1] if rows else None
if not rows:
    head = "계단을 하나도 돌리지 못했다"
elif last["ok"]:
    head = f"모든 계단 통과 — 천장은 {last['rate']} 보다 위다(CEILING_RATES 를 더 올린다)"
elif last.get("short") and not last.get("server_bad") and last.get("vu_cap"):
    head = f"VU 상한에 먼저 걸렸다 — 계단 {last['rate']} (VU 를 올려 다시 · 서버 천장은 아직 모른다)"
elif last.get("short") and not last.get("server_bad"):
    head = f"부하기가 먼저 모자랐다 — 계단 {last['rate']} (서버 천장은 아직 모른다)"
elif passed:
    head = f"천장: 계단 {passed[-1]['rate']} 통과 · {last['rate']} 에서 SLO 깨짐 — 요청/초 {passed[-1]['rps']:.1f}"
else:
    head = f"첫 계단 {last['rate']} 부터 SLO 깨짐 — 더 낮은 계단부터(CEILING_RATES)"
out = [f"# 천장 — {meta.get('scenario')} ({d.rsplit('/', 1)[-1]})", "",
       f"- 커밋 `{meta.get('git')}` · 계단 {meta.get('rates')} · 계단마다 {meta.get('ramp')} 올림 + {meta.get('hold')} 유지",
       f"- SLO: `{meta.get('slo_metric')}` p99 ≤ {meta.get('slo_p99_ms')}ms · 5xx ≤ {float(meta.get('slo_max_5xx', 0)):.2%} (docs/91 §2)",
       f"- **{head}**"]
target = meta.get("target_rps")
if target and rows:
    best = passed[-1]["rps"] if passed else 0
    if last["ok"]:
        out.append(f"- 처리량 목표 {int(target):,} 요청/초(docs/91 §2-5): 마지막 계단까지 {best:.1f} — " + ("넘는다" if best >= int(target) else "아직 모른다(계단을 더 올린다)"))
    elif last.get("short") and not last.get("server_bad"):
        out.append(f"- 처리량 목표 {int(target):,} 요청/초(docs/91 §2-5): 부하기가 먼저 모자라 견줄 수 없다")
    else:
        out.append(f"- 처리량 목표 {int(target):,} 요청/초(docs/91 §2-5): 천장 {best:.1f} — " + ("넘는다" if best >= int(target) else f"못 미친다(목표의 {best / int(target):.0%})"))
out += ["",
       "| 계단(초당 반복) | 요청/초 | p99 ms | 5xx | 판정 | 막힌 곳 후보 |", "|---:|---:|---:|---:|---|---|"]
for x in rows:
    out.append(f"| {x['rate']} | {x['rps']:.1f} | {('%.0f' % x['p99']) if x['p99'] is not None else '?'} | {x['e5']:.3%} | "
               + ("통과" if x["ok"] else "❌ " + " · ".join(x["why"])) + f" | {', '.join(x['hints']) or '-'} |")
svc = sorted({s for x in rows for s in x["srv"]})
if svc:
    out += ["", "## 서비스별(계단마다 — 그 계단의 유지 구간 동안 평균 · 최대, setup · 올림 · 내림 제외)", "",
            "| 계단 | 서비스 | 파드 | 요청/초 | 파드당 요청/초 | CPU(평균) | 커넥션 대기(최대) | Kafka 지연(최대) "
            "| GC | GC 부담(최대) | GC 정지(최대 ms) | 파드당 할당 MB/s | GC 뒤 힙(최대) |",
            "|---:|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---:|"]
    f = lambda v, fmt: (fmt % v) if v is not None else "-"
    for x in rows:
        for s in svc:
            v = x["srv"].get(s)
            if not v:
                continue
            pods = v.get("pods")
            per = v["rps"] / pods if v.get("rps") is not None and pods else None
            alloc = v["alloc"] / pods / 1048576 if v.get("alloc") is not None and pods else None
            pct = lambda k: v[k] * 100 if v.get(k) is not None else None
            out.append(f"| {x['rate']} | {s} | {f(pods, '%.0f')} | {f(v.get('rps'), '%.1f')} | {f(per, '%.1f')} | "
                       f"{f(pct('cpu'), '%.0f%%')} | {f(v.get('pending'), '%.0f')} | {f(v.get('lag'), '%.0f')} | "
                       f"{' · '.join(v.get('gctype') or []) or '-'} | {f(pct('gc'), '%.1f%%')} | "
                       f"{f(v['pause'] * 1000 if v.get('pause') is not None else None, '%.0f')} | {f(alloc, '%.1f')} | {f(pct('oldgen'), '%.0f%%')} |")
out += ["", "> 실습 클러스터 기준 — 코어를 나눠 쓴 값이라 절대값으로 쓰지 않는다(docs/83). 표는 docs/91 §4 의 천장 표로 옮긴다."]
open(f"{d}/ceiling.md", "w", encoding="utf-8").write("\n".join(out) + "\n")
print("\n".join(out))
PY
}
if [ "$SCENARIO" = "ceiling" ]; then
    cmd_ceiling "$@"
    exit 0
fi

# 운영에는 걸지 않는다 — 터널 · 인터넷 지연이 섞여 코드가 아니라 선을 재고, 실제 손님의 사이트를 느리게 한다.
# [JA] 本番には掛けない — トンネルとインターネットの遅延が混ざり、実際の利用者のサイトを遅くする。
host="$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')"
case "$host" in
    ysyproject.com|*.ysyproject.com) die "운영 주소($host)에는 부하를 걸지 않는다 — 실습 클러스터(GATEWAY=https://shop.lab)에서 잰다(docs/83)" ;;
    "") die "GATEWAY 에서 호스트를 읽지 못했다: $GATEWAY" ;;
esac
[[ "$GATEWAY" == https://* ]] || die "GATEWAY 는 https:// 여야 한다(게이트웨이는 TLS 만 받는다)"

command -v "$K6" >/dev/null 2>&1 || die "k6 가 없다 — 설치(root 없이, 판 고정):
    mkdir -p ~/.local/bin && curl -fsSL https://github.com/grafana/k6/releases/download/v0.54.0/k6-v0.54.0-linux-amd64.tar.gz \\
      | tar xz -C ~/.local/bin --strip-components=1 k6-v0.54.0-linux-amd64/k6 && export PATH=~/.local/bin:\$PATH
  (또는 K6=<경로>, 패키지는 https://grafana.com/docs/k6/latest/set-up/install-k6/)"
[ -f "$K6_DIR/$SCENARIO.js" ] || die "$K6_DIR/$SCENARIO.js 가 없다"
[[ "$USERS" =~ ^[1-9][0-9]*$ ]] || die "USERS 는 1 이상의 정수"
[[ "$ID_OFFSET" =~ ^[0-9]+$ ]] || die "ID_OFFSET 은 0 이상의 정수"

# 손님 IP 흉내 · 부하 VM 나누기(docs/83 §2.6) — 계산은 ops/k6/clients.js 와 같다
# [JA] 客の IP の模倣 · 負荷 VM の分割(docs/83 §2.6) — 計算は ops/k6/clients.js と同じ
[ -z "${ENGINE:-}" ] || [[ "$ENGINE" =~ ^(es|postgres)$ ]] || die "ENGINE 은 es 또는 postgres(회차 기록용 이름표)"
CLIENT_IPS="${CLIENT_IPS:-0}"
[[ "$CLIENT_IPS" =~ ^[0-9]+$ ]] && [ "$CLIENT_IPS" -le 65536 ] || die "CLIENT_IPS 는 0 ~ 65536"
# daily 는 어디서나 손님 IP 흉내로 — 한 IP 면 초당 20 이 유입 제한(IP 마다 초당 20)과 같아 429 를 잰다. 실습 · 운영이 같은 모양이어야 기준선을 견준다.
# [JA] daily はどこでも客 IP の模倣で — 一つの IP だと毎秒 20 が流入制限と同じで 429 を測る。
[ "$SCENARIO" != "daily" ] || [ "$CLIENT_IPS" -ge 100 ] || die "daily 는 손님 IP 흉내로(CLIENT_IPS ≥ 100, 보통 2000) — 한 IP 면 유입 제한(초당 20)을 잰다"
[ "$SCENARIO" != "daily" ] || [ -z "${STAGES:-}" ] || die "daily 는 STAGES 를 받지 않는다 — 도착률은 RATE(기본 20)"

SPLIT_PART=1; SPLIT_OF=1; TOTAL_RATE="${RATE:-}"
if [ -n "${SPLIT:-}" ]; then
    [[ "$SPLIT" =~ ^([1-9][0-9]?)/([1-9][0-9]?)$ ]] || die "SPLIT 은 i/n (예 1/2)"
    SPLIT_PART="${BASH_REMATCH[1]}"; SPLIT_OF="${BASH_REMATCH[2]}"
    [ "$SPLIT_PART" -le "$SPLIT_OF" ] && [ "$SPLIT_OF" -le 16 ] || die "SPLIT 은 1 ≤ i ≤ n ≤ 16"
    [ -z "${STAGES:-}" ] || die "SPLIT 은 STAGES 와 함께 쓰지 않는다 — 전체 RATE 로(VM 마다 RATE/n)"
    [[ "${RATE:-}" =~ ^[1-9][0-9]*$ ]] || die "SPLIT 에는 전체 RATE(정수)가 필요하다 — VM 마다 RATE/n"
    [ $(( RATE % SPLIT_OF )) -eq 0 ] || die "SPLIT 의 RATE($RATE)는 n($SPLIT_OF)으로 나누어떨어져야 한다"
    RATE=$(( RATE / SPLIT_OF ))
    ID_OFFSET=$(( ID_OFFSET + (SPLIT_PART - 1) * USERS ))   # 데모 계정을 VM 마다 따로(리프레시 토큰이 회전한다) ／ [JA] デモアカウントを VM ごとに分ける(リフレッシュトークンがローテーションする)
fi
# 운영 클러스터 — 읽기 천장 모드로만(docs/91 §4-2)
# [JA] 運用クラスタ — 読み取り天井モードでのみ(docs/91 §4-2)
RUN_PUBLIC_URL="$(cluster_public_url)"
if is_prod_url "$RUN_PUBLIC_URL" || [ "${PROD_READONLY:-}" = "1" ]; then
    if [ "${CEILING_STEP:-}" != "1" ]; then
        [ -z "${STAGES:-}" ] || die "운영 읽기는 STAGES 를 받지 않는다 — RATE 로(또는 ceiling 으로)"
        [ -z "${SPLIT:-}" ] || die "운영 읽기는 SPLIT 과 함께 쓰지 않는다"
    fi
    prod_readonly_guard "$SCENARIO" "${RATE:-}"
    if [ "${CEILING_STEP:-}" != "1" ]; then
        prod_confirm "$SCENARIO · 도착률 $RATE"
        if [ "$SCENARIO" = "daily" ]; then
            prod_silence_start 30 "$SILENCE_DAILY"   # 10분 + 소진율 창이 가라앉을 때까지
            # [JA] 10 分 + 消費率の窓が落ち着くまで
        else
            prod_silence_start 45
        fi
    fi
fi
CLIENT_IP_OFFSET=$(( (SPLIT_PART - 1) * CLIENT_IPS ))
[ $(( CLIENT_IP_OFFSET + CLIENT_IPS )) -le 65536 ] || die "CLIENT_IPS × n 이 65536 을 넘는다"
if [ -n "${START_AT:-}" ]; then
    START_EPOCH="$(date -u -d "$START_AT" +%s 2>/dev/null)" || die "START_AT 을 읽지 못했다 — 예 2026-10-20T11:00:00Z"
    [ "$START_EPOCH" -gt "$(date -u +%s)" ] || die "START_AT($START_AT)이 이미 지났다"
fi

# 인증서 — 검증을 끄지 않는다. 데모 CA 가 있으면 그것을 믿게 한다(k6 는 Go — SSL_CERT_FILE 을 읽는다).
# [JA] 証明書 — 検証は切らない。デモ CA があればそれを信頼させる(k6 は Go — SSL_CERT_FILE を読む)。
if [ -f "$CA_FILE" ]; then
    export SSL_CERT_FILE="$CA_FILE"
else
    warn "CA_FILE($CA_FILE)이 없다 — 시스템 신뢰 저장소로 검증한다(데모 CA 면 인증서 오류로 멈춘다)"
fi

# smoke 는 계정 하나로 한 번
# [JA] smoke はアカウント 1 つで 1 回
[ "$SCENARIO" = "smoke" ] && USERS=1

# 데모 비밀번호 — 로그인하는 시나리오만. 길이만 알린다.
# [JA] デモのパスワード — ログインするシナリオだけ。長さだけを知らせる。
if [ "$SCENARIO" = "order" ] || [ "$SCENARIO" = "smoke" ] || [ "$SCENARIO" = "mixed" ] || [ "$SCENARIO" = "contention" ] \
   || [ "$SCENARIO" = "connections" ]; then
    [ -f "$PASSWORD_FILE" ] || die "$PASSWORD_FILE 이 없다 — 먼저 USERS=$USERS ./ops/48-bulk-users.sh load"
    DEMO_PASSWORD="$(cat "$PASSWORD_FILE")"
    [ -n "$DEMO_PASSWORD" ] || die "$PASSWORD_FILE 이 비어 있다"
    export DEMO_PASSWORD
    info "데모 계정 demo$(printf '%07d' "$ID_OFFSET") ~ demo$(printf '%07d' $((ID_OFFSET + USERS - 1))) · 비밀번호 ${#DEMO_PASSWORD}자"
fi

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
dir="$OUT/$SCENARIO-$stamp"
mkdir -p "$dir"

# 레플리카 — Prometheus 에서 읽는다. loadgen 에는 kubectl 이 없어 아래 deploy · hpa 줄이 비고, HPA 가 측정 중에 늘린 것은
# kubectl 로도 시작 시점만 보인다(2026-10-18: 0.17% 회차가 레플리카 2 인지 3 인지 CSV 를 다시 뽑아야 알았다). 파드 수 = 그 서비스의
# 살아 있는 스크레이프 대상 수(up == 1). 시작 · 측정 중 최대(15초 간격) · 끝을 남긴다.
# [JA] レプリカ数を Prometheus から読む — loadgen には kubectl がなく、HPA が計測中に増やした数も残らなかった。開始 · 計測中の最大 · 終了。
PROM="${PROM:-${PROM_RW:-}}"
PROM="${PROM%/api/v1/write}"
PROM_ENV="${PROM_ENV:-demo}"
[[ "$PROM_ENV" =~ ^[a-z0-9-]+$ ]] || die "PROM_ENV 는 영소문자 · 숫자 · - 만"
prom_match   # PROM_MATCH
UP="count by (service) (up{$PROM_MATCH} == 1)"
prom_counts() {   # prom_counts <PromQL> → "서비스=수 …" (응답이 없거나 결과가 비면 실패) ／ [JA] prom_counts <PromQL> → "サービス=数 …"(応答がないか結果が空なら失敗)
    curl -fsS --max-time 10 -G "$PROM/api/v1/query" --data-urlencode "query=$1" 2>/dev/null | python3 -I -c '
import json, sys
r = json.load(sys.stdin)
rows = sorted((x["metric"].get("service", "?"), round(float(x["value"][1]))) for x in r["data"]["result"]) if r.get("status") == "success" else []
if not rows:
    sys.exit(1)
print(" ".join("%s=%d" % row for row in rows))'
}
replicas_line() {   # replicas_line <키> <PromQL> → meta.txt 한 줄 ／ [JA] replicas_line <キー> <PromQL> → meta.txt の 1 行
    local v
    if v="$(prom_counts "$2")"; then
        echo "$1=$v"
    else
        warn "레플리카를 Prometheus($PROM)에서 읽지 못했다 — up{$PROM_MATCH} 가 있는지"
        echo "replicas_note=Prometheus($PROM)에서 읽지 못했다($1)"
    fi
}

# 그때의 조건 — 전후 비교의 근거. 비밀은 없다(이미지 판 · 레플리카 · 노드).
# [JA] そのときの条件 — 前後比較の根拠。秘密はない(イメージの版 · レプリカ · ノード)。
{
    echo "scenario=$SCENARIO"
    echo "gateway=$GATEWAY"
    echo "started_utc=$stamp"
    echo "git=$(git -C "$HERE/.." rev-parse --short HEAD 2>/dev/null || echo '?')"
    echo "users=$USERS id_offset=$ID_OFFSET rate=${RATE:-default} stages=${STAGES:-default} duration=${DURATION:-default}"
    echo "products=${PRODUCTS:-홈 상품만} product_id_offset=${PRODUCT_ID_OFFSET:-1000000} deep_pages=${DEEP_PAGES:-default} name_search=${NAME_SEARCH:-default}"
    echo "spread=${SPREAD:-0} name_pages=${NAME_PAGES:-default} filter_search=${FILTER_SEARCH:-0}"
    echo "browse_mix=${BROWSE_MIX:-}"
    [ "$SCENARIO" != "connections" ] || echo "connections=$USERS ramp=${RAMP:-2m} hold=${HOLD:-5m} probe_rate=${PROBE_RATE:-5} probe_p99_ms=${PROBE_P99_MS:-300}"
    [ "$SCENARIO" != "mixed" ] || echo "review_rate=${REVIEW_RATE:-1}"
    [ "$CLIENT_IPS" = "0" ] || echo "client_ips=$CLIENT_IPS client_ip_offset=$CLIENT_IP_OFFSET"
    [ -z "${ENGINE:-}" ] || echo "engine=$ENGINE"
    [ "$SPLIT_OF" = "1" ] || echo "split=$SPLIT_PART/$SPLIT_OF total_rate=$TOTAL_RATE start_at=${START_AT:-}"
    [ "$SCENARIO" != "contention" ] || echo "contention_product=${CONTENTION_PRODUCT:-?} stock=${STOCK:-?} rounds=${ROUNDS:-3} hold_seconds=${HOLD_SECONDS:-20}"
    if command -v kubectl >/dev/null 2>&1 && kubectl -n "$APP_NS" get deploy >/dev/null 2>&1; then
        echo "context=$(kubectl config current-context 2>/dev/null || echo '?')"
        kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}deploy {.metadata.name} replicas={.spec.replicas} image={.spec.template.spec.containers[0].image}{"\n"}{end}' 2>/dev/null || true
        kubectl get nodes --no-headers 2>/dev/null | awk '{print "node", $1, $2}' || true
        echo "gateway_limits=$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value} {end}' 2>/dev/null \
            | tr ' ' '\n' | grep '^GATEWAY_RATE_LIMIT_' | tr '\n' ' ' || true)"
        echo "db_pool=$(kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"="}{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}{" "}{end}' 2>/dev/null \
            | tr ' ' '\n' | grep -E '=[0-9]+$' | tr '\n' ' ' || true)"
        echo "jvm_measure=$(kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"|"}{.metadata.annotations.ecommerce\.io/jvm-measure}{" "}{end}' 2>/dev/null \
            | tr ' ' '\n' | grep -F '|java_opts=' | cut -d'|' -f1 | tr '\n' ' ' || true)"
        kubectl -n "$APP_NS" get hpa --no-headers 2>/dev/null | awk '{print "hpa", $1, $3, $4, $5, $6}' || true
    else
        echo "kubectl=없음(클러스터 정보 없이)"
    fi
    [ -z "$PROM" ] || replicas_line replicas_start "$UP"
} > "$dir/meta.txt"

args=(run --summary-export "$dir/summary.json"
      -e GATEWAY="$GATEWAY" -e USERS="$USERS" -e ID_OFFSET="$ID_OFFSET" -e SCENARIO="$SCENARIO")
[ -n "${RATE:-}" ] && args+=(-e RATE="$RATE")
[ -n "${STAGES:-}" ] && args+=(-e STAGES="$STAGES")
[ -n "${DURATION:-}" ] && args+=(-e DURATION="$DURATION")
[ "${ALLOW_RATE_LIMIT:-}" = "1" ] && args+=(-e ALLOW_RATE_LIMIT=1)
[ "$CLIENT_IPS" -gt 0 ] && args+=(-e CLIENT_IPS="$CLIENT_IPS" -e CLIENT_IP_OFFSET="$CLIENT_IP_OFFSET")
# 로그인만 계정마다 다른 손님 IP — 로그인 뒤 요청은 사용자 키라 측정 조건은 같다(clients.js loginPlan). [JA] ログインだけアカウントごとの IP。
LOGIN_IPS="${LOGIN_IPS:-$USERS}"
[[ "$LOGIN_IPS" =~ ^[0-9]+$ ]] && [ "$LOGIN_IPS" -le 32768 ] || die "LOGIN_IPS 는 0 ~ 32768"
args+=(-e LOGIN_IPS="$LOGIN_IPS")
[ "$SPLIT_OF" -gt 1 ] && args+=(-e SPLIT="$SPLIT_PART/$SPLIT_OF")
# connections(연결 상한, docs/91 §4-1-3) — 늘리기 · 쥐기 길이와 탐침. 뜻 · 상한은 k6 가 본다(connections-plan.js).
# [JA] connections(接続上限, docs/91 §4-1-3) — 増やし · 保持の長さとプローブ。意味 · 上限は k6 が見る(connections-plan.js)。
for v in RAMP HOLD WARMUP; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+[sm]?$ ]] || die "$v 는 '90s' · '5m' 꼴"
        args+=(-e "$v=${!v}")
    fi
done
for v in PROBE_RATE PROBE_P99_MS; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v 는 정수"
        args+=(-e "$v=${!v}")
    fi
done
if [ -n "${BROWSE_MIX:-}" ]; then
    # 이름 하나 또는 '종류:비중,…' 만 — 종류 · 비중의 뜻은 k6 가 본다(browse-mix.js). [JA] 名前か「種類:比重,…」だけ。
    [[ "$BROWSE_MIX" =~ ^[a-z_]+(:[0-9]+(\.[0-9]+)?)?(,[a-z_]+:[0-9]+(\.[0-9]+)?)*$ ]] || die "BROWSE_MIX 는 origin 또는 '종류:비중,…'"
    args+=(-e "BROWSE_MIX=$BROWSE_MIX")
fi
for v in PRODUCTS PRODUCT_ID_OFFSET DEEP_PAGES NAME_SEARCH SPREAD NAME_PAGES FILTER_SEARCH REVIEW_RATE \
         CONTENTION_PRODUCT STOCK ROUNDS HOLD_SECONDS ROUND_GAP_SECONDS; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "$v 는 숫자"
        args+=(-e "$v=${!v}")
    fi
done
if [ -n "${PROM_RW:-}" ]; then
    export K6_PROMETHEUS_RW_SERVER_URL="$PROM_RW"
    export K6_PROMETHEUS_RW_TREND_STATS="${K6_PROMETHEUS_RW_TREND_STATS:-p(50),p(95),p(99),max}"
    args+=(-o experimental-prometheus-rw --tag "testid=$SCENARIO-$stamp")
fi
# daily 는 타이머(journal)로 돈다 — 1초마다의 진행 줄 대신 요약만(-q). [JA] daily はタイマーで回る — 進捗行を出さず要約だけ。
if [ "$SCENARIO" = "daily" ]; then args+=(--quiet); fi
args+=("$K6_DIR/$SCENARIO.js")

info "시나리오 $SCENARIO → $GATEWAY  (결과: $dir)"
if [ -n "${START_EPOCH:-}" ]; then
    info "START_AT $START_AT 까지 기다린다($(( START_EPOCH - $(date -u +%s) ))초) — 다른 부하 VM 과 함께 시작"
    sleep $(( START_EPOCH - $(date -u +%s) ))
fi
# 종료 코드는 tee 가 아니라 k6 의 것 — 임계값(thresholds)을 넘으면 99
# [JA] 終了コードは tee ではなく k6 のもの — 閾値(thresholds)を超えると 99
t0="$(date +%s)"
set +e
"$K6" "${args[@]}" 2>&1 | tee "$dir/summary.txt"
rc="${PIPESTATUS[0]}"
set -e
if [ -n "$PROM" ]; then
    secs=$(( $(date +%s) - t0 + 30 ))   # 마지막 스크레이프까지 ／ [JA] 最後のスクレイプまで
    [ "$secs" -ge 60 ] || secs=60
    { replicas_line replicas_max "max_over_time(($UP)[${secs}s:15s])"
      replicas_line replicas_end "$UP"; } >> "$dir/meta.txt"
fi
echo "exit=$rc" >> "$dir/meta.txt"
case "$rc" in
    0)  info "임계값 통과 — $dir" ;;
    99) warn "임계값을 넘었다(오류율 · p95) — 그 단계의 서버 지표를 본다(docs/83 §4). 결과: $dir" ;;
    *)  warn "k6 가 $rc 로 끝났다 — $dir/summary.txt" ;;
esac
exit "$rc"
