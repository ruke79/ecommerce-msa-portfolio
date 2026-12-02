# 91. SLO 와 용량 측정 — 이행 단계 0

[日本語](91-slo-and-capacity.md) | **한국어**

> 📝 **상태(2026-11-14) — SLO · 예산 규칙 · 처리량 목표를 정해 적용, 실측은 남음.** [docs/89](89-scale-out-migration-plan.ko.md) 단계 0(목표와 측정)의 레포 쪽 작업입니다. SLO 넷(§2)을 기록 규칙 · 소진율 경보로, 14일 오류 예산과 그 규칙(§2-4), 단계별 처리량 목표(§2-5), 손님 쪽 길을 보는 바깥 탐침(§2-6), 컨슈머 지연 지표(§3), 천장을 재는 `ops/53 ceiling`(§4). 남은 것은 실습 클러스터에서의 천장 측정과 노드 밖 감시입니다(§6).
>
> 📝 **2026-11-15 추가 — 다섯 번째 SLO `gateway`(§2-7)와 Grafana SLO 대시보드(§2-8).** 게이트웨이의 라우트 타이머(`spring.cloud.gateway.requests`)는 Spring Cloud Gateway 4.3 에서 기본 꺼짐이라 지금까지 없었습니다 — 회로 차단 폴백 503 · 연결 실패 · 다운스트림 시간 초과는 어느 지표에도 세어지지 않았습니다. 다음 배포(gateway 이미지 + common)부터 나옵니다.

## 0. 요약

| | 무엇 | 어디 |
|---|---|---|
| SLO 다섯 | `catalog-browse`(홈 · 상세) · `catalog-search`(목록 · 필터 · 이름 검색) · `order-create`(주문 생성) · `gateway`(게이트웨이를 지난 모든 라우트) · `site-probe`(바깥 탐침) — 지금(노드 한 대)의 값과 단계 1 · 2 뒤의 목표 | `observability/alert-rules.yml` 의 `slo` 그룹 |
| 게이트웨이 라우트 타이머 | `spring.cloud.gateway.requests`(routeId · httpStatusCode) — **4.3 은 기본 꺼짐이라 없었다**, 경계 버킷 0.3 · 1 · 2초만 | gateway `application-local.yml` 의 `spring.cloud.gateway.server.webflux.metrics` · `application-common.yml` |
| 지연 경계 버킷 | 히스토그램에 **정확한** 0.3 · 1.0 초 경계 — 기본 버킷에는 없어 "300ms 안의 비율" 을 셀 수 없었다 | `application-common.yml` 의 `management.metrics.distribution.slo` |
| 소진율 경보 | 다중 창 넷 — 빠름(1h · 5m, 14.4배, critical) · 느림(6h · 30m, 6배, warning), 요청이 적으면 울리지 않음 | `slo` 그룹 · promtool 시험 |
| 14일 오류 예산 | 예산 사용률 · 절반(warning) · 소진(critical) 경보와 그때의 규칙 | `slo-budget` 그룹 |
| 처리량 목표 | 단계 2 끝 초당 1,000 · 단계 3 끝 초당 5,000 | §2-5 · `ops/53 ceiling` 의 `CEILING_TARGET_RPS` |
| 바깥 탐침 | 운영 노드의 blackbox-exporter 가 Cloudflare 를 거쳐 첫 화면 · 홈 API 를 30초마다, 경보 `SiteProbeDown` | `docker-compose-observability.oci.yml` · `observability/blackbox.yml` · `prometheus.oci.yml` |
| 컨슈머 지연 | **지금까지 지표가 없었다** — 모든 컨슈머 팩토리에 Micrometer 리스너, 경보 `KafkaConsumerLagHigh` | common `KafkaConsumerMetricsAutoConfiguration` · `kafka-consumer` 그룹 |
| SLO 대시보드 | Grafana `ecommerce-msa SLO` — 남은 예산 · 소진율 · 게이트웨이 라우트 · 탐침 · 컨슈머 지연 | `observability/grafana/provisioning/dashboards/slo.json`(§2-8) |
| 천장 재기 | 도착률 계단마다 SLO 를 보고 깨지는 계단에서 멈춘다 — 서비스별 파드당 요청/초 · CPU · DB 커넥션 대기 · Kafka 지연, 처리량 목표와 견줌 | `./ops/53-load-k6.sh ceiling browse|order|mixed` |

---

## 1. 왜 지금

docs/89 는 "숫자 없이 다음 단계를 고르면 장비 · 관리형의 크기를 짐작으로 정하게 된다" 고 했습니다. 단계 0 을 시작해 보니 숫자를 낼 도구부터 비어 있었습니다.

- **SLO 가 레포 어디에도 없었다**(docs/86 §0). 있던 것은 서비스별 5xx 5% · p99 3초 경보뿐 — "목표를 얼마나 쓰고 있나" 가 아니라 "크게 터졌나" 만 본다.
- **p99 300ms 를 셀 수 없었다.** `percentiles-histogram` 의 기본 버킷에는 0.3 · 1.0 초 경계가 없어 `le="0.3"` 시계열이 없다(`SloRulesTest` 가 확인) — "300ms 안의 비율" 은 근삿값(`histogram_quantile`)으로만 나왔다.
- **컨슈머 지연 지표가 없었다.** Spring Boot 는 자기 자동 설정의 컨슈머 팩토리에만 Micrometer 리스너를 다는데, 이 레포의 서비스는 모두 팩토리를 직접 만든다(`KafkaConsumerConfig` · `KafkaDltConfig`).
- **서비스 쪽 지표는 손님 쪽 길을 보지 않는다** — Cloudflare · 터널 · 게이트웨이 · 프론트가 막혀도 catalog 의 5xx 는 0 이다.
- **게이트웨이는 라우트를 몰랐다**(2026-11-15 발견) — Spring Cloud Gateway 4.3 은 라우트 타이머가 기본 꺼짐이고, 게이트웨이의 `http.server.requests` 는 라우트 요청의 `uri` 가 모두 `UNKNOWN` 이다. 회로 차단 폴백(`/fallback` 503) · 연결 실패 · 다운스트림 시간 초과는 백엔드에 닿지 않으므로 서비스 쪽 지표에도 없다.
- **`ops/53` 은 한 번에 한 모양의 부하**를 걸었다 — 천장을 찾으려면 사람이 도착률을 바꿔 가며 여러 번 돌리고 Grafana 에서 숫자를 옮겨 적어야 했다.

---

## 2. SLO

| SLO | SLI 대상 | 가용성 지금 → 목표 | 지연 | 근거(docs/83 실측 등) |
|---|---|---|---|---|
| `catalog-browse` | catalog GET — 홈 · 상품 상세 · 배너 · 공지 · 기획전(`/api/search*` · 관리자 · 내부 · actuator 제외) | **99.5% → 99.9%** | **99% 가 300ms 안** | 실측 p99 22 ~ 25ms(1,000만 상품, 캐시 밖 상세 포함) — 운영 장비 · 캐시 밖까지 여유 |
| `catalog-search` | catalog GET `/api/search*` — 카테고리 목록 · 필터 · 이름 검색 | **99.0% → 99.5%**(ES 뒤 99.9%) | **95% 가 1초 안** | 필터 조합을 넓힌 8시간 회차 p95 1,513ms · 운영 200만의 드문 필터 조합은 5초 상한 503(docs/83 §2.8) — ES 전까지 남는 한계 |
| `order-create` | order `POST /api/order/create` | **99.5% → 99.9%** | **99% 가 1초 안** | 실측 p99 113ms(초당 5건 55분) — 재고 경합 · 쿠폰 · 장바구니 호출의 여유 |
| `gateway` | 게이트웨이를 지난 모든 라우트(`chat-service-ws` 제외, §2-7) | **99.5% → 99.9%** | **99% 가 2초 안** | 서비스 쪽이 못 보는 폴백 503 · 연결 실패 · 504 · 게이트웨이 자신의 시간(JWT · 유입 제한). 경계 2초는 모든 라우트를 한 SLO 로 보기 때문(검색은 5% 가 1초를 넘어도 된다) |
| `site-probe` | 바깥 탐침 — 첫 화면 · 홈 API(§2-6) | **99.5% → 99.9%** | **99% 가 2초 안** | Cloudflare · 터널 · 게이트웨이 · 프론트까지 한 번에 |

- **지금 → 목표**: 지금은 PostgreSQL · Redis · Kafka 가 `replicas: 1` 이고 노드가 한 대라(docs/89 §0) 노드 재부팅 · PG 파드 재생성 하나가 곧 전체 정지입니다. 99.9%(14일에 약 20분)는 유지보수 한 번에 예산을 다 씁니다 — 처음부터 걸면 첫 달부터 "예산 없음" 으로 시작합니다. 99.5%(14일에 약 1.7시간)는 노드 한 대에서 지킬 수 있는 선입니다. docs/89 단계 1 · 2 를 마치면 목표 값으로 올립니다(규칙 주석에 적었습니다).
- **검색을 따로 둔 이유**: 카테고리 목록 화면도 `/api/search` 를 씁니다. 드문 필터 조합의 503 은 이미 알려진 한계인데, 한 SLO 에 섞으면 그것이 **상품 · 홈의 예산까지 먹습니다**. 검색의 지연 목표는 꼬리가 길어 99% 가 아니라 95% 입니다(경계 1초는 이미 있는 버킷).
- **오류는 5xx 만**입니다. 4xx 는 손님 쪽(잘못된 요청 · 재고 부족 · 남의 자원 · 유입 제한 429)이라 예산에서 뺍니다.
- **서비스 쪽 SLO 의 지연은 서비스 쪽 시간**입니다(`http.server.requests`). 게이트웨이의 시간 · 폴백은 `gateway` 가, Cloudflare · 터널 · 망 시간은 `site-probe` 가 봅니다.
- **숫자를 바꾸는 곳은 한 곳**: `alert-rules.yml` 의 `slo:objective:availability` · `slo:objective:latency` 두 줄(SLO 마다). 규칙은 생성해서 붙였으므로 SLO 를 더하거나 선택자를 바꿀 때는 같은 모양으로 넷(창) × 둘(SLI) 을 함께 고칩니다. 지연 **경계**를 바꾸면 `application-common.yml` 의 `slo` 버킷 · 규칙의 `le` · `ops/53` 의 `CEILING_P99_MS` 기본값도 — 가드 `SloRulesTest` 가 맞춰 봅니다.

### 2-1. 기록 규칙

SLO 마다, 창 넷(5m · 30m · 1h · 6h)마다:

| 기록 이름 | 서비스 쪽 SLO · `gateway` | `site-probe` |
|---|---|---|
| `slo:sli_error:ratio_rate<창>` | 5xx / 전체 — 5xx 가 없으면 0(`or vector(0)`) | 1 − 탐침 성공 비율 |
| `slo:sli_slow:ratio_rate<창>` | 1 − (경계 안 / 전체) — 5xx 도 센다 | 탐침 시간 > 2초 인 비율 |
| `slo:requests:rate1h` | 1시간 평균 초당 요청 — 경보의 하한 | 초당 탐침 수(대상 둘 × 30초 = 0.067) |
| `slo:requests:increase1h` · `slo:errors:increase1h` · `slo:slow:increase1h` | 1시간 증가분 — 14일 예산이 더한다(§2-4) | 같은 뜻의 탐침 수 |
| `slo:objective:availability` · `slo:objective:latency{threshold_seconds}` | 목표(상수) | 같음 |

### 2-2. 소진율 경보

| 경보 | 조건(둘 다) | 뜻(14일 예산 기준) | 등급 |
|---|---|---|---|
| `SloErrorBudgetBurnFast` · `SloLatencyBudgetBurnFast` | 1h · 5m 비율 > 14.4 × 예산 | 14일 예산의 약 4% 를 1시간에 — 지금도 계속되는 큰 문제 | critical |
| `SloErrorBudgetBurnSlow` · `SloLatencyBudgetBurnSlow` | 6h · 30m 비율 > 6 × 예산 | 약 11% 를 6시간에 — 천천히 새는 문제 | warning |

- 긴 창이 "충분히 많이 썼다", 짧은 창이 "지금도 쓰고 있다" — 끝난 사고로 한 시간씩 울리지 않습니다(Google SRE workbook 5장의 다중 창 · 다중 소진율).
- **요청이 적으면 울리지 않습니다**: `slo:requests:rate1h > 0.03`(시간당 약 100건). 지금 운영처럼 손님이 적으면 한두 건의 실패가 예산을 다 쓴 것처럼 보입니다 — 그런 실패는 기존 `High5xxRate` 와 탐침(`SiteProbeDown`)이 봅니다.

### 2-3. 시험

- `observability/tests/slo-rules.test.yml`(promtool, 1분 간격): browse 10% 5xx 에서 빠름 · 느림 · 2분 안에는 아직 · 0.05% 는 예산 안 · 초당 0.01 이면 33% 실패여도 조용 · 주문 절반이 1초를 넘으면 지연 빠름, 10% 면 지연 느림만 · 관리자 · actuator 는 어디에도, `/api/search` 는 search 에만 · search 40% 가 1초를 넘으면 지연 느림만 · search 8% 5xx 는 search 의 느림만(browse 의 예산은 0) · 탐침 하나가 실패하면 `SiteProbeDown`(3분) 과 site-probe 빠름 · 탐침 실패 비율 값 · 탐침이 3초면 지연 빠름 · 컨슈머 지연 1,500 이 10분 · gateway: 폴백 503 10% 면 gateway 의 오류 빠름 · `chat-service-ws` 가 2초를 넘어도 지연 예산은 0 · 429 · 401 이 절반이어도 조용 · 10% 가 2초를 넘으면 지연 느림만.
- `observability/tests/slo-budget.test.yml`(promtool, 지표 10분 간격 15일 · 평가는 그룹과 같은 5분 — 다르면 그룹 평가 순서가 흔들려 경보가 가끔 빠졌다): 0.4% 5xx 가 15일이면 예산 80% — 절반만, 0.6% 면 120% — 소진(절반도), 요청이 적으면 조용.
- 실행: `SloRulesPromtoolTest`(컨테이너 — 운영과 같은 `prom/prometheus:v2.53.0`, Docker Hub 가 막히면 `PROMETHEUS_IMAGE=mirror.gcr.io/prom/prometheus:v2.53.0`).
- `SloRulesTest` — 버킷 `le="0.3"` · `le="1.0"` 이 노출되는지(기본 버킷만으로는 없다), SLO 마다 목표의 경계를 그 SLO 의 지연 SLI 가 읽는지, SLO 넷의 목표 · SLI · 증가분 · 경보, browse 가 검색을 빼는지, 14일 창 < 운영 Prometheus 보존, 탐침 배선(판 · 포트 없음 · TLS 검증 · 운영 주소 · 모듈 · 30초), gateway(라우트 타이머의 `le="2.0"` 버킷 · 경계 버킷만 · 게이트웨이 설정의 `metrics.enabled` · 규칙이 빼는 라우트가 게이트웨이에 있는 SockJS · WebSocket 라우트뿐인지), 대시보드(읽는 기록 규칙 · 경보 이름이 alert-rules.yml 에 있는지).
- gateway `GatewayRouteMetricsTest` — 실제 게이트웨이 컨텍스트로 가짜 catalog 의 200 · 503 을 지나 보내고, `spring.cloud.gateway.requests{routeId, httpStatusCode}` 와 2초 버킷이 생기는지.
- 변이 확인: 요청 하한 제거 · 경계 `le` · `or vector(0)` 제거 · 관리자 경로 포함 · 검색을 browse 에 · 절반 기준 0.9 · 예산 하한 제거 · 탐침 실패율 뒤집기 · `SiteProbeDown` 의 `for` 제거 → promtool 시험 실패, yml 경계 250ms · 탐침에 포트 → `SloRulesTest` 실패. gateway(2026-11-15): 빼는 라우트 제거 · 4xx 를 오류로 → promtool 실패, `metrics.enabled: false` · 게이트웨이 버킷 줄 삭제 · 빼는 라우트 이름 틀림 · 규칙 `le` 1.5 → `SloRulesTest` 실패, `metrics.enabled: false` · 버킷 줄 삭제 → `GatewayRouteMetricsTest` 실패.

### 2-4. 14일 오류 예산과 규칙

- **창은 14일**입니다. 운영 Prometheus 보존이 15일(`--storage.tsdb.retention.time=15d`)이라 30일 예산은 셀 수 없습니다. 30일로 가려면 보존을 31일로 올려야 하는데 TSDB 가 대략 두 배가 됩니다 — 먼저 `docker system df -v` 로 prometheus 볼륨 크기와 디스크 여유(docs/63 §5 의 디스크 사고)를 보고 정합니다. 가드는 "창 < 보존" 을 지킵니다.
- 예산 사용률 `slo:budget_used:ratio14d{slo, budget="error"|"latency"}` = (14일 나쁜 요청 / 전체) / (1 − 목표). 무거운 `sum_over_time` 이라 그룹 `slo-budget` 은 5분마다 돕니다.
- **규칙**(경보가 그 규칙을 알린다):

| 예산 사용 | 경보 | 할 일 |
|---|---|---|
| 50% 이상 | `SloErrorBudgetHalfSpent`(warning, 1시간) | 큰 배포(스키마 변경 · 묶음 릴리스 — docs/85)는 원인을 고칠 때까지 미룬다. `slo:sli_*:ratio_rate6h` 로 어느 날 썼는지 보고 그때의 배포 · 사고 기록을 찾는다 |
| 100% 이상 | `SloErrorBudgetExhausted`(critical, 1시간) | 기능 배포를 멈추고 안정화 수정만. 되풀이되면 docs/89 단계 1(데이터 계층을 노드 밖으로)을 앞당기는 근거 |

- 14일 평균 요청이 초당 0.03 아래면 울리지 않습니다(위와 같은 이유).

### 2-5. 처리량 목표

| 언제 | 목표 | 근거 · 확인 |
|---|---|---|
| docs/89 단계 2 끝(앱 멀티 노드) | **평시 피크 초당 1,000 요청**을 위 SLO 안에서 | docs/87 §0 의 평시 피크 가정. 지금 실습 천장(catalog 파드 셋 ~1,100)과 거의 같아 바로 잴 수 있다 — `ceiling browse`(기본 `CEILING_TARGET_RPS=1000`) |
| docs/89 단계 3 끝(읽기를 앞단으로) | **행사 피크 초당 5,000 요청의 읽기 몫** — 앞단 몫(≈ 2,820)은 앞단이, **catalog 원본 ≈ 420 요청/초**를 SLO 안에서 | CDN 캐시 · ES 가 읽기를 받는다는 전제(docs/87 §3-1). 나머지 캐시 밖 ≈ 1,760 은 단계 2 · 4 의 조건 — 몫은 §2-5-1(2026-11-28 실측으로 나눴다) |
| 그 뒤 | 초당 10,000 | 단계 3 의 측정을 보고 정한다 |

#### 2-5-1. 5,000 의 원본 예산 — 앞단이 받는 몫과 원본에 남는 몫(2026-11-28)

5,000 은 '모두 앞단이 받는다' 가 아니다. 앞단 적중률 모델(§2-9-1 — 11-27 Cloudflare 실측과 도착률 25 · 50 에서 종류마다 0.6%p 안)로 나누면, 원본이 받아야 하는 몫이 따로 남는다. 아래는 데이터센터 3곳 · **캐시 밖 35.2%(2026-11-28 운영 HAR 실측 — §2-9-2, 처음 가정은 10%)** 의 값이다 — 데이터센터 1 ~ 6곳이면 원본 합은 2,119 ~ 2,247 요청/초(가정 10% 때는 985 ~ 1,128).

| 몫 | 요청/초 | 누가 받나 | 지금 천장 | 모자람 | 맡는 단계 |
|---|---:|---|---|---|---|
| 앞단(홈 · 배너 · 카테고리 · 목록 1 · 2쪽 · 인기 상품 · 깊은 쪽 일부) | ≈ 2,820(가정 10% 때 ≈ 3,950) | Cloudflare(`s-maxage=30`) | — (원본 부하 없음) | 없음 — 이미 적용(2026-11-25) | 단계 3 ✅ |
| catalog 원본(긴 꼬리 상세 · 깊은 쪽 · 인기 · 목록 — 앞단 가능한 것 중 빗나간 것) | **≈ 420**(가정 10% 때 ≈ 551) | catalog · DB | 실습 원본 모양 366.6(§4-1-2, catalog 3) → 운영 추정 ≈ 90(운영 browse 174.6 × 0.53) | **약 6배** | 단계 3(+ 단계 2 의 파드 수) |
| 캐시 밖 — 실측 35.2%(가장 큰 것: 리뷰 목록 ≈ 635 · 이름 검색 503 ≈ 240 · 안 읽은 알림 수 ≈ 180 · 토큰 갱신 ≈ 150 · 장바구니 ≈ 90 — §2-9-2) | **≈ 1,760**(가정 10% 때 ≈ 500) | user · notification · cart · order · catalog | 재지 않음 — order 천장은 browse 보다 훨씬 낮다(§4-1-1) | 알 수 없음(**가장 크다**) | 단계 2 · 4 — 리뷰 목록은 앞단으로 옮길 수 있다(아래) |
| 합 | 5,000 | | | | |

- **읽는 법**: 단계 3 의 전제 'CDN 이 읽기를 받는다' 는 catalog 의 앞단 몫에서는 성립한다(§2-9-1). 5,000 을 막는 것은 원본에 남는 두 몫 — catalog 원본을 약 6배로 올리는 것과, 앞단이 원래 받을 수 없는 캐시 밖 500.
- **⚠️ catalog 원본 천장의 '약 6배' 는 GC 수정 전 숫자다** — §4-1-2 의 천장(계단 600 에서 게이트웨이 catalog 격벽 0/25)은 그 순간 gateway · catalog 의 Serial 정지 250 ~ 300ms 와 겹쳤다. 2026-11-28 실습(docs/92 §5-3-1 · X-2 gateway 판)에서 gateway 는 G1 이나 Serial + 첫 힙 = 최대 힙(`ops/53 jvm load … xms=1`)으로 정지 최대 60 ~ 80ms, catalog 는 G1 으로 50ms 아래였다 → 원본 모양 천장을 그 설정으로 다시 잰다.
- **실습 천장의 5xx 일부는 gateway 앞(traefik Ingress)에서 생긴다**(2026-11-28 — k6 의 5xx 가 gateway 의 `/fallback` 503 의 2 ~ 7배, traefik 은 지표 · 접근 로그가 없어 원인 미확인). 운영 경로는 cloudflared → gateway 라 traefik 이 없다 — 실습 천장은 그만큼 비관적일 수 있다.
- **남은 가정**(불확실성이 큰 순):

  | 가정 | 지금 값 | 재는 법 | 상태 |
  |---|---|---|---|
  | 캐시 밖 요청 몫 | ~~10%~~ → **35.2%**(2026-11-28 실측 — 둘러보기 8 : 구매 2) | 브라우저 HAR(§2-9-2) | ✅ 쟀다 — 흐름 비중(8 : 2)이 남은 가정 |
  | 긴 꼬리 상세의 분포 | 상품 200만 균등(적중 0%) | 운영 접근 기록의 상품별 조회 분포 | 균등이라 원본을 크게 잡는 쪽(위쪽 끝) |
  | 데이터센터 수 | 1 · 3 · 6 | 리전마다 부하기 | 도구만 · 실행 전 |
- **줄일 수 있는 캐시 밖**(2026-11-28 HAR): ① **리뷰 목록**(`/user-service/api/review/reviews/{id}`, 12.7%) — 응답에 로그인한 사람의 `likedByMe` 가 섞여 캐시할 수 없다. 공개 목록(앞단) + '내가 누른 좋아요' 따로(로그인만)로 나누면 캐시 밖이 약 22% 로 → 원본 합 1,548 ~ 1,684 요청/초(모델). ② **이름 검색 503**(`/api/search?search=`, 4.8% — 운영에서 503 · no-store 두 번) — 두 글자 검색어의 전체 훑기 · 고침 1단계 끝(§2-9-2). ✅ **결정(2026-11-28)**: 리뷰 목록은 나누지 않는다 — 앞단 30초면 새 리뷰 · 좋아요가 늦게 보인다 · **사용자 경험 우선, 그 부하는 원본 증설로 받는다**(캐시 밖 35% 그대로). ③ 안 읽은 알림 수(3.6% — 화면이 주기적으로 묻는다면 SSE 로 대신할 수 있다) · 토큰 갱신(3.0%).
- **다음 측정(싼 것부터)**: ① ~~HAR 로 캐시 밖 몫~~ ✅ ② GC 수정(gateway `xms=1` 또는 G1 · catalog G1) 위에서 원본 모양 천장(§4-1-2 의 명령) ③ AWS 여러 대로 데이터센터 수. 결과가 나오면 이 표의 숫자를 고친다(`edge-cache-model.py --uncacheable <HAR 값> --pops <잰 수>`).
- ✅ **정함(2026-11-28)**: 5,000 을 몫으로 나눠 단계마다의 끝난 조건으로 — 단계 3(읽기를 앞단으로) = 앞단 몫은 앞단이 받고 **catalog 원본 ≈ 420 요청/초를 SLO 안에서**, 단계 2 · 4 = **캐시 밖 ≈ 1,760 요청/초를 SLO 안에서**(order 천장과 함께), 셋을 합쳐 5,000. 예전 정의('단계 3 끝 = 5,000')는 앞단이 받을 수 없는 쓰기 · 로그인 경로까지 단계 3 에 얹었다. §2-5 표 · docs/89 §4 를 함께 고쳤다. 몫의 숫자는 이 표가 새 측정으로 바뀌면 따라 바뀐다.

### 2-6. 바깥 탐침(`site-probe`)

- 운영 노드의 관측 덧씌우기(`docker-compose-observability.oci.yml`)에 `blackbox-exporter`(v0.25.0, 포트 공개 없음), 운영 Prometheus 의 작업 `site-probe` 가 30초마다 부른다(`prometheus.oci.yml` — 개발 PC 설정에는 없다, B-95 비교에서 뺐다).
- 대상 둘 — `https://www.ysyproject.com/`(모듈 `http_page`: 200 · TLS · 본문에 `<div id="root">`), `https://www.ysyproject.com/catalog-service/api/content/home?probe=site-probe`(모듈 `http_api`: 200 · `Content-Type: application/json` · 본문이 JSON). 상태 코드만 보면 Cloudflare 오류 · 챌린지 화면이나 프론트로 샌 API(index.html 200)도 성공이 된다. TLS 는 검증한다.
- 경보 `SiteProbeDown` — 대상 하나가 3분 연속 실패(critical). 소진율 경보는 `slo="site-probe"` 로 같은 규칙을 탄다.
- ⚠️ **한계**: 탐침은 운영 노드에서 나간다 — **노드가 통째로 죽으면 Prometheus · Alertmanager · 탐침이 함께 죽어 아무것도 울리지 않는다.** 그 경우는 노드 밖 감시(Cloudflare Health Checks · 외부 가동 감시 서비스 등)가 따로 필요하다(§6). 또 Cloudflare 의 봇 차단이 탐침을 막으면 403 · 챌린지로 실패한다 — `probe_http_status_code` 를 보고, 그러면 그 경로를 봇 규칙에서 뺀다.

### 2-7. 게이트웨이(`gateway`)

- **SLI**: `spring_cloud_gateway_requests_seconds{service="gateway-server", routeId!="chat-service-ws"}` — 게이트웨이의 `GatewayMetricsFilter` 가 라우트를 지난 요청마다 남긴다(태그 `routeId` · `routeUri` · `httpStatusCode` · `httpMethod` · `outcome`). 오류는 `httpStatusCode=~"5.."`, 지연은 `le="2.0"` 을 넘은 비율.
- **켜기**: `spring.cloud.gateway.server.webflux.metrics.enabled: true`(gateway `application-local.yml` — 4.3 은 기본 false). path 태그는 켜지 않는다(요청 경로마다 시계열). 버킷은 `application-common.yml` 의 `slo` 에 `spring.cloud.gateway.requests: 300ms,1s,2s` — **percentiles-histogram 은 켜지 않는다**(라우트 × 상태 코드 × 메서드마다 버킷 70여 개가 된다). 그래서 이 타이머로는 p99 를 근사할 수 없다 — 라우트별 p99 는 서비스 쪽 `http_server_requests` 와 Jaeger 로 본다.
- **보는 것**: 서비스 쪽 SLO 가 못 보는 것 — 회로 차단 폴백(`/fallback` 503, 격벽 · 회로 열림 · 10초 시간 상한), 연결 실패(Retry 를 다 쓴 뒤), 다운스트림 시간 초과, 게이트웨이 자신의 시간(JWT 검사 · 유입 제한의 Redis). 범위는 모든 라우트 — 장바구니 · 쿠폰 · 사용자 · 결제 웹훅까지 처음으로 SLO 안에 들어온다.
- **뺀 것**: `chat-service-ws`(`/chat-service/chat/**` — SockJS 의 xhr-streaming · WebSocket 은 연결이 끝날 때까지 한 요청이라 지연 예산을 다 쓴다). 가드 `SloRulesTest` 가 빼는 라우트가 게이트웨이에 있고 그 경로인지 본다 — 라우트 이름을 바꾸면 조용히 SLO 에 들어오지 않게. 4xx(유입 제한 429 · 인증 401 · 403)는 다른 SLO 처럼 예산 밖.
- **경계 2초 · 99%**: 모든 라우트를 한 SLO 로 보므로 가장 느슨한 서비스 SLO 에 맞췄다 — `catalog-search` 는 5% 가 1초를 넘어도 되므로 1초 경계면 검색이 많은 날 게이트웨이 예산을 먹는다. 가용성은 다른 SLO 와 같이 지금 99.5% → 목표 99.9%.
- **겹침**: 백엔드의 5xx 는 서비스 쪽 SLO 와 `gateway` 에 함께 센다(같은 사고에 경보 둘). 경보 묶음(`slo` 라벨)이 달라 둘 다 오지만, `gateway` 에만 오면 원인이 게이트웨이 쪽(폴백 · 연결 · 시간 상한)이다.

### 2-8. 대시보드(Grafana `ecommerce-msa SLO`)

- 파일 `observability/grafana/provisioning/dashboards/slo.json`(uid `slo`, 폴더 `ecommerce-msa`) — 관측 스택의 Grafana 가 프로비저닝으로 읽는다. 변수 `slo`(`label_values(slo:objective:availability, slo)`, 여럿 · 전체).
- 패널: 14일 오류 · 지연 예산 남음(stat — 50% 노랑 · 0 빨강, 규칙 §2-4), 목표 · 1시간 평균 요청(경보 하한 0.03), 오류 · 지연 소진율(1h · 5m 를 예산으로 나눈 값 — 14.4 · 6 선), 6시간 오류 · 느림 비율(예산을 어느 날 썼나), 울리는 SLO · 탐침 · 컨슈머 경보 표, 게이트웨이 라우트별 요청 · 5xx 비율 · 2초 넘은 비율 · 2xx 밖 상태 코드, 탐침 성공 · 시간 · 상태 코드, 서비스 · 토픽별 컨슈머 지연.
- 패널은 기록 규칙(`slo:*`)을 읽는다 — 규칙 이름을 바꾸면 패널이 빈다. 가드 `SloRulesTest` 가 대시보드가 읽는 `slo:*` 이름 · 경보 이름이 alert-rules.yml 에 있는지 본다. 2026-11-15 에 Prometheus v2.53.0 · Grafana 11.1.0 으로 쿼리 20개가 모두 오류 없이 도는 것과 프로비저닝을 확인했다(가짜 지표).

### 2-9. 앞단 캐시(CDN) — 서버가 표시하고 Cloudflare 는 따르기만(2026-11-15)

> ✅ **적용(2026-11-25, 운영 `60062dd5c688`)** — Cloudflare 캐시 규칙(호스트 `www.ysyproject.com` · 경로 `/catalog-service/api/` 로 시작 · Edge TTL 은 원본의 Cache-Control) 을 켰다. 확인: 브라우저 Accept 의 홈이 MISS → HIT(age 2 · 4초), 탐침(`?probe=`) · 재고는 BYPASS, 장바구니(로그인)는 규칙 밖. 켜면서 드러난 둘:
> - **규칙 식의 경로 앞 공백** — `starts_with(http.request.uri.path, " /catalog-service/api/")` 라 Active 인데 아무 요청에도 걸리지 않았다(`cf-cache-status: DYNAMIC`). 공백을 지우자 바로 HIT.
> - **CBOR** — catalog 는 Accept 가 없거나 `*/*` 면 `application/cbor` 로 답한다(aws-java-sdk 를 따라 온 `jackson-dataformat-cbor` → Spring 의 CBOR 변환기가 JSON 앞). 앞단 캐시 키는 URL 뿐이라, 봇 · 탐침의 CBOR 가 먼저 캐시되면 30초 동안 손님 브라우저도 CBOR 를 받아 화면이 깨질 수 있었다 → `EdgeCacheHeaders` 가 JSON 응답에만 public(`b07e60e79` — 이 배포에 포함). 이제 `*/*` 요청도 캐시에서 JSON 을 받는다. `*/*` 에 CBOR 로 답하는 동작 자체는 남았다(캐시 · 손님 영향 없음 — 정리는 선택).
> - 하루 뒤 볼 것(docs/85 §9-4 의 3): catalog `http_server_requests` 감소 · `probe_success` 1 · SLO 대시보드의 catalog 요청이 하한(초당 0.03) 아래로 가지 않는지.

- **왜 여기서**: 처리량 목표(§2-5)의 단계 3(초당 5,000)은 읽기의 대부분을 앞단이 받는다는 전제다(docs/89 §4). 사이트는 이미 Cloudflare 뒤라 CDN 을 따로 붙일 필요는 없다 — 막고 있던 것은 **원본이 아무 표시도 하지 않는다**는 것이었다(정적 파일 `/static/` 만 1년 `immutable`).
- **표시**(catalog `EdgeCacheHeaders`): catalog 의 모든 API 응답은 기본 `Cache-Control: no-store`, 아래 공개 GET 이 **200** 으로 답할 때만 `public, max-age=0, s-maxage=30, stale-while-revalidate=30`.
  - 대상 열넷(게이트웨이 재작성 뒤 경로): `/api/content/{home, banners, notices, notices/{id}, events, events/{slug}}` · `/api/category/{categories, product/allsubcategories, product/subcategories}` · `/api/product/{frontpage, products, {slug}}` · `/api/search` · `/api/search/category`. 모두 `User-Id` · 쿠키 · 언어를 보지 않는다(가드가 컨트롤러 시그니처로 본다).
  - 빼는 것: 서비스 사이 조회(`/api/{id}` · `products/info` · `cart/*` · `stock` · `color*`), 관리자(`/api/content/admin/**`), 내부(`/api/internal/**`), 기획전 쿠폰 제안, POST, 오류(드문 필터 503 을 30초 동안 모두에게 주지 않게), `probe` 쿼리가 붙은 요청.
  - `max-age=0` — 브라우저는 지금처럼 매번 받는다(관리자가 고친 것 · 재고가 새로고침에 바로 보인다). `s-maxage=30` — 앞단만 30초(첫 화면 파드 메모리 캐시 `HomeViewCache` 와 같은 크기). 재고 표시는 그만큼 늦을 수 있다 — 주문 · 결제는 서버가 재고를 다시 본다.
  - 끄기: `catalog.edge-cache.enabled=false`(모두 no-store), 수명은 `catalog.edge-cache.s-maxage` · `stale-while-revalidate`.
- **Cloudflare 규칙**(배포 뒤 · 사용자 작업 — docs/85 §9-4): Cache Rules 하나 — 호스트 `www.ysyproject.com` 이고 경로가 `/catalog-service/api/` 로 시작하면 "Eligible for cache", Edge TTL 은 "원본의 Cache-Control 을 따르고 없으면 우회", Browser TTL 은 원본을 따름. 규칙을 끄면 바로 원래대로.
- **SLO 에 주는 영향**
  - 캐시에서 나간 응답은 서비스 쪽 SLI(`http_server_requests`)와 `gateway` SLI 에 남지 않는다 — 규칙을 켠 뒤 그 SLI 는 "캐시를 지나친 요청" 만 본다(요청 수가 줄어 요청 하한 0.03 아래로 갈 수 있다).
  - 바깥 탐침의 API 대상은 `?probe=site-probe` 로 캐시를 지나친다 — 쿼리가 다르면 앞단의 캐시 키도 다르고, 원본은 그 요청에 no-store 를 단다. 빼면 원본이 죽어도 캐시의 200 으로 탐침이 성공한다(가드가 대상의 `probe=` 를 본다).
  - `stale-while-revalidate` — 만료 직후에는 옛 응답을 주며 뒤에서 새로 받는다. 원본이 잠깐 느려도 손님은 기다리지 않는다.
- **시험**: catalog `EdgeCacheHeadersTest`(7) — 목록 GET 200 은 public 한 줄, 목록 밖 · POST · 오류 · 탐침 · 본문 없는 응답은 no-store, 끄면 no-store, 수명 설정, **목록의 경로가 실제 GET 이고 그 핸들러가 헤더 · 쿠키 · 요청 객체 · Principal · Locale 을 읽지 않음**, 관리자 · 내부 · 재고 · 장바구니 · 서비스 조회는 목록 밖, `WebMvcConfig` 등록. `SloRulesTest` — API 탐침 대상의 `probe=`. 변이 확인: 재고를 목록에 · 오류도 public · 탐침도 public · 기본 no-store 제거 · 등록 제거 · POST 도 public → `EdgeCacheHeadersTest` 실패, 탐침 대상의 `?probe=` 제거 → `SloRulesTest` 실패.

#### 2-9-1. 적중률 측정 — 노트북 한 대 + 모델(2026-11-27)

- **왜**: 규칙을 켠 뒤 Cloudflare 대시보드(하루)는 Hit 20 · Revalidated 8.2k · Expired 6.41k 였다. 받은 로그(2,000줄 · 8시간)의 96% 는 우리 바깥 탐침(30초마다 `/` · `?probe=` 홈 — 설계대로 dynamic · bypass)이고 손님 요청은 몇 번뿐이었다. 30초 안에 같은 주소가 같은 데이터센터로 다시 와야 HIT 라 **지금 트래픽으로는 5,000 요청/초의 적중률을 알 수 없다**. Revalidated 는 원본이 304 로 답한 것 — 원본에 요청이 간다(catalog 는 ETag 가 없어 frontend nginx 쪽).
- **왜 5,000 을 직접 보내지 않나**: 빗나간 요청(상세 · 검색의 긴 꼬리)은 원본으로 가고 운영 원본 천장은 174.6(§4-1) · IP 하나라 유입 제한(초당 20 · 버스트 40 — 빗나간 요청만 게이트웨이에 닿는다) · 데이터센터 한 곳만 보여 실제보다 좋게 나온다 · 회선. 그래서 **낮은 도착률에서 주소 종류별 적중률을 재고, 5,000 은 모델로 계산**한다.
- **잰다** — `ops/k6/edge-cache.js`(노트북의 k6, ops/53 밖 — 클러스터 안 k6 Job 은 Cloudflare 를 지나지 않는다):
  ```bash
  RATES=10,25,50 HOLD=10m PRODUCTS=<운영 상품 수> PRODUCT_ID_OFFSET=<첫 id − 1> k6 run ops/k6/edge-cache.js
  ```
  종류(`edge-plan.js` CLASSES · 기본 비중 `DEFAULT_MIX`): 홈 · 배너 · 카테고리 목록(주소 1) · 검색 1 · 2쪽(카테고리마다) · 깊은 쪽 3 ~ `DEEP_PAGES`(50) · 인기 상품(홈 · 카테고리 첫 쪽에서 `HOT` 200 개, Zipf `ZIPF` 1.0) · 긴 꼬리 상세(`PRODUCTS` 범위 — 없으면 뺀다). 도착률마다 앞 `WARM`(1분)은 세지 않는다. 요청마다 `cf-cache-status` 를 종류 · 도착률 태그로 세어 `edge-cache-summary.json` 에.
- **안전장치**(`edge-plan.js`): 도착률 ≤ `EDGE_MAX_RATE`(기본 50, 올려도 100 까지), 측정 전체가 운영 백업 시간대(02:45 ~ 05:15 UTC)와 겹치면 시작하지 않음, 403(봇 차단) 20 · 429 100 · 5xx 50 이면 스스로 멈춤, `CF-Connecting-IP` · `probe=` 를 싣지 않음, Accept 는 JSON(`*/*` 는 CBOR — 캐시 밖). hit · stale · updating 만 앞단에서 나간 것으로 센다 — revalidated · expired 는 원본.
- **계산한다** — `ops/tools/edge-cache-model.py`: 주소 하나가 데이터센터 하나에 초당 λ 로 오면 적중률 λT/(1+λT)(T = s-maxage 30초, stale-while-revalidate 는 넣지 않는다 — 보수적). `--measured edge-cache-summary.json` 이면 먼저 잰 값과 모델(P=1)을 종류마다 나란히 놓고, 그 회차의 우주(카테고리 · 인기 상품 · 상품 수)로 `--rate`(5,000)를 `--pops`(1 · 3 · 6) × `--zipf` 로 계산한다. `--uncacheable`(0.10 — 로그인 · 장바구니 · 주문 · 재고 · SSE)은 늘 원본. 원본이 `--ceiling`(174.6)을 넘으면 종료 코드 3.
- **기본 가정의 첫 계산(2026-11-27, 측정 전)**: 5,000 요청/초에서 적중률 77 ~ 80% · **원본 985 ~ 1,128 요청/초 = 운영 천장의 5.6 ~ 6.5배**. 홈 · 카테고리 · 첫 쪽 · 인기 상품은 거의 100%, 긴 꼬리 상세는 0 ~ 1%, 깊은 쪽은 70 ~ 93% — 원본에 남는 것의 대부분은 캐시 밖 요청(500)과 긴 꼬리(450). 앞단 캐시만으로는 메워지지 않는다 — 원본 쪽(docs/89 단계 1 · 2)의 크기는 이 원본 요청/초로 정한다. 측정 결과는 이 줄 아래에.

- **첫 측정(2026-11-27, 맥북 · 집 회선 · 운영 `ff79a3e91dc4`, `PRODUCTS=2000000 PRODUCT_ID_OFFSET=1000000` — 데모 상품 1,000,001 ~ 3,000,000 빈틈 없음 · 원래 상품 1 ~ 250)**: 시험(초당 10 · 3분)과 본 측정(10 → 25 → 50 · 각 10분) 모두 403 · 429 · 5xx 로 멈추지 않았다. 잰 적중률(앞단에서 나간 몫) vs 모델(데이터센터 1곳):

  | 종류 | 10 잰 / 모델 | 25 잰 / 모델 | 50 잰 / 모델 |
  |---|---|---|---|
  | home | 98.3 / 98.4 | 99.3 / 99.3 | 99.3 / 99.7 |
  | banners | 96.8 / 96.8 | 98.7 / 98.7 | 99.0 / 99.3 |
  | categories | 94.2 / 93.8 | 97.4 / 97.4 | 98.1 / 98.7 |
  | search(1쪽) | 68.2 / 69.2 | 84.9 / 84.9 | 91.7 / 91.8 |
  | search2(2쪽) | 61.3 / 60.0 | 78.8 / 78.9 | 87.6 / 88.2 |
  | search_deep | 3.0 / 3.0 | 7.5 / 7.2 | 13.4 / 13.5 |
  | product_hot | 45.5 / 49.3 | 63.4 / 63.2 | 73.3 / 73.0 |
  | product_tail | 0.0 / 0.0 | 0.0 / 0.0 | 0.0 / 0.0 |

  - **모델 λT/(1+λT) 이 Cloudflare 와 맞는다** — 25 · 50 에서 모든 종류가 0.6%p 안(10 의 인기 상품 −3.8 은 표본 1,056 의 흔들림). 그래서 5,000 의 계산(위 줄)을 이 모델로 믿고 쓴다. `stale-while-revalidate` 효과는 보이지 않는다(있으면 잰 값이 모델보다 높다) — 모델에서 뺀 것이 맞다.
  - 남은 가정은 셋 — 캐시 밖 요청 몫(10% — 재는 법은 §2-9-2), 손님이 나뉘는 데이터센터 수, 원본 천장(174.6, 11-23 이미지). 원본에 남는 요청의 비싼 모양(긴 꼬리 상세 · 깊은 쪽)으로 잰 천장은 §4-1-2.
  - **Cloudflare 대시보드로 교차 확인**(Logs → HTTP requests, 같은 시간대): Hit 36,354(67%) · Expired 9,124(17%) · Miss 6,335(12%) · Dynamic 1,201 · Bypass 718 · None 159 · Revalidated 11(합 ≈ 5.4만) — k6 의 앞단 응답 70.7%(31,701 / 44,854, 도착률마다 앞 1분 제외)와 맞는다(대시보드에는 데움 1분 · 탐침 · HTML · 크롤러가 더 들어 있다). `Stale` · `Updating` 0 — Cloudflare 의 `stale-while-revalidate` 는 이번에도 보이지 않았다. Mitigated 0 — 노트북 한 대 초당 50 은 봇 차단에 걸리지 않았다.
  - 🐛 본 측정 끝(1782초)에 노트북 DNS 가 잠깐 실패해 응답 없는 요청이 `none` 으로 섞였다(50 의 표본에 몇십 건) — 이제 status 0 은 적중률에 넣지 않는다(시험 `EdgeCacheToolTest`).
- **시험**: `EdgeCacheToolTest`(4) — 종류 · 기본 비중이 k6 와 모델에서 같다, 계획 점검(상한 · 100 · 백업 시간대 · 자정 넘김 · revalidated 는 원본), k6 모듈 가짜로 node 에서 setup → 요청 → 요약 → 모델(WARM 제외 · 머리 · 멈춤 임계값 · 우주), 모델 식 · 데이터센터 · 종료 코드. 변이 확인 9가지(백업 시간대 · revalidated 적중 · 100 초과 거절 · WARM · Accept · 403 멈춤 · 데이터센터 나눔 · 종료 코드) 모두 실패 — `Math.min` 상한은 100 초과 거절 줄과 겹쳐 그것만으로는 실패하지 않는다.

#### 2-9-2. 캐시 밖 요청 몫 — 브라우저 HAR 로(2026-11-27)

- **왜**: 모델의 `--uncacheable`(0.10)이 원본에 남는 요청 가운데 가장 큰 항(5,000 에서 500 요청/초)인데 가정이었다. 손님이 거의 없어 운영 지표로는 잴 수 없다 — 손님 흐름 하나를 브라우저로 한 바퀴 기록하면, 페이지 하나가 부르는 요청 구성은 사람 수와 상관없이 같다.
- **기록**: 운영 사이트에서 개발자 도구 → Network → **Preserve log** 켜기 → 흐름 하나(예: 둘러보기만 · 로그인해서 담고 주문까지 · 채팅 상담) → **Save all as HAR**. 흐름마다 파일 하나. ⚠️ HAR 에는 쿠키 · 토큰 · 주소 같은 개인정보가 그대로 들어 있다 — 커밋하지 않고(`.gitignore` 의 `*.har`) · 공유하지 않고 · 다 쓰면 지운다.
- **계산** — `ops/tools/har-cacheable.py`:
  ```bash
  python3 ops/tools/har-cacheable.py browse.har:8 buyer.har:2 --json har-summary.json
  ```
  `파일:비중` 의 비중은 그 흐름의 손님 비율(없으면 1). 출력의 `--uncacheable <값>` 을 모델에 그대로 넣는다.
  - 판정은 응답 머리 그대로(운영의 실제 동작): API 요청(사이트 호스트 · 첫 조각 `*-service` · `saga-projection`)만 세고, **앞단 가능** = 200 · `public` · 앞단 수명 > 0(`s-maxage`, 없으면 `max-age` — Cloudflare 규칙은 원본을 따른다), 그 밖은 캐시 밖. SSE · SockJS 는 '오래 열림' 으로 따로(요청은 하나지만 연결을 쥔다 — 연결 상한은 다른 측정). 브라우저 캐시에서 나온 것 · HTML · 정적 파일 · 바깥 호스트는 세지 않는다.
  - 캐시 밖 경로를 흐름 비중으로 섞은 몫(원본에 무엇이 남나 — 경로의 숫자 · 긴 이름은 `{id}` · `{slug}` 로 묶어 찍는다, 쿼리 · 머리 값은 찍지 않는다)과, 앞단 가능 요청을 모델 종류(home · banners · categories · search · search2 · search_deep · product …)로 나눈 몫 — 모델의 `DEFAULT_MIX` 와 견줘 본다.
  - `cf-cache-status` 가 하나도 없으면 Cloudflare 를 지나지 않은 기록(실습 · port-forward)이라고 알린다, API 가 없는 HAR 은 종료 코드 2.
- **첫 측정(2026-11-28, 운영 · 사용자 브라우저 — 둘러보기 `browse.har` · 구매 `buyer.har`, 비중 8 : 2)**: **캐시 밖 35.2%**(둘러보기 24.2% · 구매 78.8%, API 각 33). 처음 계산은 52.1% 였다 — 🐛 도구가 200 만 앞단 몫으로 세어, 브라우저(max-age=0)의 다시 묻기에 Cloudflare 가 앞단에서(HIT) 답한 **304** 를 캐시 밖으로 셌다(search · home · banners · 상품이 캐시 밖 목록에). 고침: 200 · 304(시험 +1, 변이 확인). 그 가운데 검색 503 두 건은 원본 오류라 도구가 이제 따로 센다(`(오류 503)` 경로 · '뺀 몫' 줄 · JSON `uncacheable_without_errors`) — 뺀 몫 **31.2%**(둘러보기 6/31 · 구매 26/33, 손 계산). 캐시 밖 경로(비중으로 섞은 몫 — 5,000 이면 × 5,000 요청/초):

  | 경로 | 몫 | 왜 캐시 밖 | 줄일 수 있나 |
  |---|---:|---|---|
  | `GET /user-service/api/review/reviews/{id}` | **12.7%** | 응답에 로그인한 사람의 `likedByMe` | ✅ 공개 목록(앞단) + 내 좋아요 따로 — 캐시 밖 ≈ 22% 로 |
  | `GET /catalog-service/api/search?search=…`(이름 검색) | 4.8% | **503 · no-store**(둘러보기에서 두 번, 5.05초 — 검색 시간 상한) — 오류 | ✅ 원인 · 고침: 일본어 **두 글자** 검색어 — trigram 인덱스는 세 글자 묶음이라 `%財布%` 를 거르지 못해 상품을 끝까지 훑었다(실습 1,000만: `財布` 30초 넘음 · `シャツ` 1.7ms · `wool` 9ms). 언어와 무관 — 세 글자가 이어지지 않는 검색어 모두(`靴` · `가방` · `tv`), 드문 · 없는 검색어일수록. 1단계(2026-11-28): 그런 검색어는 짧은 상한(`catalog.search.short-term-timeout-seconds`, 1초) · 넘으면 503 대신 200 · 빈 결과 · `searchTimedOut` → 화면 '더 길게(세 글자 이상)'(`SearchService.shortNameTerm` · `SearchBulkhead.runShortTerm`). 2단계: 두 글자 인덱스(bigram) |
  | `GET /notification-service/api/notifications/unread-count` | 3.6% | 사용자마다 | 화면이 주기적으로 묻는다면 SSE 로 |
  | `GET /user-service/api/token/refresh` | 3.0% | 인증 | — |
  | 장바구니(`loadcart` · `items` · catalog `cart/{id}` · `stock`) | 3.6% | 사용자 · 재고 | — |
  | 로그인 · 프로필 · OAuth 공급자 · 데모 로그인 | 2.4% | 인증(공급자 목록 · 데모 로그인 GET 은 공개 — 작은 후보) | — |

  - 앞단 가능 요청의 종류: search 33.9% · product 13.9% · home · banners 각 6.1% · search2 · search_deep 각 2.4% — 모델의 `DEFAULT_MIX` 보다 search 가 크다(화면이 필터를 고칠 때마다 다시 묻는다).
  - 남은 가정: 흐름 비중 8 : 2(둘러보기 : 구매)와 흐름 하나씩의 표본. 원본 예산은 §2-5-1.
- **시험**: `HarCacheableToolTest`(6) — 흐름 둘을 흉내 낸 HAR(요청마다 토큰 · 쿠키를 싣는다)로 판정 · 비중 평균 · 출력에 토큰 · 쿠키 · 상품 이름 · 쿼리 없음 · `.gitignore` 의 `*.har` · Cloudflare 밖 경고. 변이 확인 10가지(오류도 앞단 가능 · 수명 안 봄 · max-age 대체 없음 · s-maxage 우선 안 함 · 브라우저 캐시 셈 · SockJS · 비중 무시 · id 그대로 · 바깥 호스트 · gitignore) 모두 실패. 2026-11-28 +1 — 304(앞단의 다시 묻기 답)도 앞단 몫 · no-store 304 는 캐시 밖(되돌리면 실패). +1 — 5xx 를 따로 세고 뺀 몫(분모에서도 뺀다 — 변이 둘: 세지 않음 · 분모 그대로, 모두 실패).


## 3. Kafka 컨슈머 지연

- common 의 `KafkaConsumerMetricsAutoConfiguration` 이 모든 컨슈머 팩토리에 `MicrometerConsumerListener` 를 답니다 — 팩토리 빈이면 그것에, 리스너 컨테이너 팩토리 빈이면 그 안의 팩토리에(대부분의 서비스는 `new DefaultKafkaConsumerFactory` 를 컨테이너 팩토리에 바로 넘깁니다). 이미 달려 있으면 더하지 않습니다. 끄려면 `ecommerce.kafka.consumer-metrics.enabled=false`.
- 볼 지표: `kafka_consumer_fetch_manager_records_lag_max`(클라이언트마다 파티션 중 가장 큰 지연). 토픽 · 파티션별로는 `kafka_consumer_fetch_manager_records_lag`.
- 경보 `KafkaConsumerLagHigh`: 서비스 · 토픽마다 1,000 건이 10분(warning). 부하 측정 중이면 그것이 결과입니다.
- 시험 `KafkaConsumerMetricsTest` — 컨테이너 팩토리 안 · 팩토리 빈 · 이미 달린 것(하나만) · 끄기. 변이 확인: 컨테이너 팩토리 분기 제거 · 중복 확인 제거 → 실패.

---

## 4. 천장 재기 — `ops/53 ceiling`

```bash
# 실습 클러스터(운영 주소는 거절). 유입 제한을 먼저 올린다(docs/83 §3) — 아니면 천장은 초당 20 의 429 다
./ops/53-load-k6.sh limits load
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse          # 전체 요청 p99 ≤ 300ms · 처리량 목표 1,000 과 견줌
PROM=http://<obs-vm>:9090 CEILING_RATES=5,10,20,40 ./ops/53-load-k6.sh ceiling order   # order_create p99 ≤ 1초
./ops/53-load-k6.sh limits default
```

- **계단** `CEILING_RATES`(기본 10,20,50,100,200,400 — 초당 반복), 계단마다 `CEILING_RAMP`(30s) 올리고 `CEILING_HOLD`(3m) 유지. 계단마다 이 스크립트를 한 번씩 다시 부르므로 검사 · `meta.txt` 는 보통 회차와 같습니다.
- **판정**(k6 요약): p99 ≤ `CEILING_P99_MS` · 5xx 비율 ≤ `CEILING_MAX_5XX`(0.1% — 목표 가용성 99.9% 의 예산; 천장은 단계 2 · 3 의 크기를 정하므로 목표 값으로 잰다). browse 는 목록 · 검색 요청도 300ms 로 보므로 `catalog-search`(95% 가 1초)보다 엄격합니다 — 보수적인 천장입니다. 깨진 계단에서 멈추고 **그 앞 계단이 천장**입니다. 버린 반복(`dropped_iterations`)이 1% 를 넘으면 부하기가 먼저 모자란 것이라 멈추고 "서버 천장은 아직 모른다" 고 적습니다 — 부하 VM 을 늘립니다(ceiling 은 `SPLIT` 과 함께 쓰지 않습니다).
- **사전 점검 — ES 색인**(browse · mixed, 2026-11-23): 이름 검색이 ES 로 가는 구성(`SEARCH_ENGINE=es` 이고 플래그 `catalog.search-engine` 의 es 비율 > 0, 또는 `ops/53 search es` 로 플래그 파일을 비운 배포)인데 별칭 `product-alias` 가 비었으면 k6 를 부르기 전에 멈춥니다. 색인이 없으면 catalog 는 경고 한 줄과 함께 PostgreSQL `LIKE` 로 폴백하고, 그 지연이 천장이 됩니다 — 실습(상품 1,000만)에서 재색인을 빠뜨린 채 재니 catalog CPU 20% 인 첫 계단(10)이 이름 검색 p99 2.4초 때문에 p99 490ms 로 깨졌습니다(다른 요청은 모두 p99 60ms 아래). 이름 검색 비율은 browse.js 와 같이 `NAME_SEARCH`, 없으면 데이터 규모 모드(`PRODUCTS`)에서 0.2. 색인 문서가 `PRODUCTS` 보다 적으면 경고만. 재색인은 `ops/03-enable-es-search.sh`(docs/13 §3), 이름 검색 없이 재려면 `NAME_SEARCH=0`, 건너뛰려면 `CEILING_ES_CHECK=0`. 플래그를 읽지 못하면 확인하는 쪽으로 갑니다. 시험 `LoadK6ScriptTest` +1(빈 색인이면 k6 전 거절 · mixed 도 · 배포 env 가 ConfigMap 보다 앞섬 · 플래그 파일을 비우면 ES · 색인이 있으면 통과 · 상품 수보다 적으면 경고 · `NAME_SEARCH=0` · postgres · es 0% · 건너뛰기 · 규모 모드가 아니면 확인 없음 · 플래그를 못 읽으면 확인) — 변이 7가지(호출 제거 · mixed 빼기 · 플래그 파일 분기 · 배포 env 무시 · 못 읽으면 건너뜀 · 규모 모드 기본값 · 엔진 확인 제거) 모두 실패.
- **처리량 목표**: `CEILING_TARGET_RPS`(browse · mixed 기본 1,000 — §2-5) — ceiling.md 머리에 "넘는다 · 못 미친다(목표의 몇 %) · 아직 모른다" 를 적습니다.
- **서버 쪽**(`PROM` 이 있으면 계단의 **유지 구간** — setup · 올림 · 내림 제외, 2026-11-24): 서비스별 요청/초 · 파드 수(→ **파드당 요청/초**) · CPU 평균 · DB 커넥션 대기 최대 · Kafka 지연 최대. "막힌 곳 후보" 는 CPU 80% 이상 · 대기 > 0 · 지연 > 1,000.
- 결과: `load-results/ceiling-<시나리오>-<시각>/ceiling.md`(계단 표 + 서비스별 표), 계단마다의 회차 폴더는 `steps/<계단>/`.
- 시험 `LoadK6ScriptTest`(가짜 k6 · 가짜 Prometheus): 200 에서 멈추고 400 은 돌리지 않는다 · 처리량 목표와 견줌(못 미침 · 넘음 · order 는 없음) · order 는 order_create p99 · 5xx · 부하기 모자람 · 운영 주소 · STAGES · SPLIT · 줄어드는 계단 거절. 변이 확인: 멈추지 않기 · 부하기 판정 제거 → 실패.

### 4-1. 천장 표(단계 0 의 끝난 조건 — 측정하면 채운다)

| 서비스 | 파드당 요청/초(SLO 안) | 먼저 막힌 곳 | 시나리오 · 계단 | 날짜 · 커밋 · 환경 |
|---|---|---|---|---|
| catalog-service | **174.6**(파드 1, 계단 40 — CPU 35% · p99 16ms) | 아니다 — 계단 80(369 요청/초)에서도 CPU 67% · DB 풀 대기 0 · 오류 0 | browse · 5,10,20,40,80 | 2026-11-23 06:31 UTC · `f5c04e958cb7` · 운영(OCI Ampere 1 노드 + 원격 1 — frontend 만) |
| gateway-server | **174.6**(파드 1, 계단 40 — CPU 32%) | **catalog 격벽**(`catalogServiceCircuitBreaker` 동시 25 · 대기 0) — 계단 80 에서 가득 참 460건 → 5xx 0.813%. GC 아님(docs/95 §5-2) | browse · 5,10,20,40,80 | 2026-11-23 06:31 UTC · `f5c04e958cb7` · 운영(OCI Ampere) |
| order-service | **≈ 67**(파드 3, 계단 50 — 유지 구간 CPU 50 ~ 55% · order_create p99 408 ~ 577ms · 5xx 0, 네 회차) | **게이트웨이 order 격벽**(`orderServiceCircuitBreaker` 파드당 동시 25 · 대기 0) — 계단 60 은 네 회차 중 둘만 통과(5xx 0.001 ~ 0.750%), 넘친 만큼 5xx. 그 뒤에 catalog 커넥션 대기 12 ~ 33 · Serial GC 정지 ~350ms | order · 40,50,60,70 · **깨끗한 계정** 200 | 2026-11-26 12:20 ~ 15:55 UTC · `24d3bd9c8167` · 실습(§4-1-1) — 예전 값(≈ 53 · 계단 50 에서 catalog CPU, 11-24 `a50b0ee2d031`)은 옛 계정 상태 |
| cart-service | **≈ 67**(파드 3, 계단 40 — CPU 52% · 커넥션 대기 0) | 아니다 — cart 의 커넥션 쥐기(§4-1-1 ⑤)를 고친 뒤 대기 0 | order · 40,50 | 2026-11-24 16:26 UTC · `a50b0ee2d031` · 실습 |

참고로 지금까지의 실습 회차에서 catalog 파드 하나는 ~350 요청/초, 병목은 CPU(JSON 직렬화)였습니다(docs/83 · docs/89 §0 #9) — 그때는 SLO 없이 "임계값 통과" 로 판정했습니다. 실습 클러스터의 절대값은 코어를 나눠 쓴 값이라 크기 산정에는 비율 · 병목의 순서만 씁니다(docs/83).

### 4-1-1. 실습 천장(2026-11-23 ~ 24)

> ⚠️ **2026-11-28 부터 browse 의 2쪽 요청이 화면과 같아졌다**(`includeFilters=false` — 그 전에는 빠져 서버 기본값으로 2쪽에도 필터 메뉴를 붙였다: Redis GET 넷 · 최대 1.5초 대기, 시험 `LoadK6ScriptTest`). 이 절 · docs/83 · docs/92 X-2 · X-15 의 browse 천장은 그 전의 더 무거운 요청으로 쟀다 — 새 회차와 견줄 때는 이 차이를 먼저 적는다. `BROWSE_MIX`(§4-1-2) · 깊은 쪽은 이미 false 였다.

조건: 실습 호스트(메모리 DDR4 128GB = 32GB 2R × 4 를 **3200** — 공식 2666 초과, 측정 뒤 2666 으로 내린다) · 실습 클러스터(VM)(에이전트 3 · 데이터 노드 1) · 상품 **1,000만**(id 1,000,001 ~ 11,000,000) · ES 재색인(docs/13) · 레플리카 **고정**(`replicas load 3` — HPA 최소 = 최대, 게이트웨이 3) · 유입 제한 올림 · 1 코어 파드라 GC 는 모두 Serial. 절대값은 코어를 나눠 쓴 값이다(docs/83) — 비율 · 막힌 곳의 순서로 읽는다.

**browse**(`PRODUCTS=10000000 SPREAD=1`, 계단 100,150,200,250,300 · 30s 올림 + 3m 유지)

| catalog 파드 | 이름 검색 | 천장(통과 계단 · 요청/초 · p99) | 처음 깨진 계단 | 막힌 곳 | 회차 |
|---:|---|---|---|---|---|
| 3 | 0 | **150 · 686.9 · 29ms** | 200 · 914.7 · 5xx 0.218% | catalog CPU 88% · 커넥션 대기 19 | `20261124T000730Z` · `25b626c67e2c` |
| 4 | 0 | **200 · 914.0 · 57ms** | 250 · 1,134.1 · 5xx 5.37% | catalog CPU 87% · 대기 42 | `20261123T224808Z` · `25b626c67e2c` |
| 5 | 0 | **200 · 913.7 · 65ms** | 250 · 1,142.6 · 5xx 0.291% | 게이트웨이 catalog 격벽 순간 넘침(catalog CPU 80% · 게이트웨이 CPU 72% · 403/초/파드) | `20261123T233830Z` · `25b626c67e2c`(앞부분 HPA 3 → 5 — 계단 200 · 250 만) |
| 3 | 0.2 · 고치기 전 | **없음** — 계단 100 에서 5xx 1.1 ~ 16.7% | 100 | ES 이름 검색이 늘 실패해 PostgreSQL `LIKE` 폴백(아래 ③) | `20261124T002028Z` 외 |
| 3 | **0.2 · 고친 뒤** | **150 · 714.3 · 36ms** | 200 · 948.6 · 5xx 15.5% | catalog CPU 89% · 대기 54 — 이름 검색 0 과 같은 계단 | `20261124T144651Z` · `c5515a063f18` |

- **천장을 정하는 것은 catalog CPU** — 1 코어 파드 하나가 ~280 ~ 320 요청/초에서 찬다. catalog 3 → 4 에 한 계단, 4 → 5 는 같은 계단(게이트웨이 격벽 · CPU 가 다음 한계). 목표 1,000 요청/초는 계단 200(~914)과 250(~1,140) 사이.
- **5xx 는 모두 게이트웨이 격벽**(`BulkheadFullException`, 파드당 동시 25 · 대기 0) — catalog 자체 5xx 0. catalog 가 막히면 게이트웨이가 바로 끊는다(설계대로). 계단 200 의 순간 넘침은 Serial **전체 GC 정지**(catalog 최대 387ms · order 343ms, 파드마다 30 ~ 60분에 한 번)와 맞물린다 — 다음 실험은 §4-3 GC 비교.

**order**(`USERS=200`, 데모 계정마다 로그인 — 계단마다 setup ≈ 4분, 숫자는 유지 구간)

| 계단 | 요청/초(게이트웨이) | order_create p99 · 5xx | catalog CPU · 대기 | cart 대기 | 판정 |
|---:|---:|---|---|---|---|
| 40(고치기 전, 계정 100) | 440 | 150ms · 0 | 52% · 0 | 0 | 통과 |
| 60(고치기 전) | 554 | 908ms · 6.08%(장바구니 경로만) | 87% · 17 | **40** | ❌ cart |
| 40(고친 뒤 `a50b0ee2d031`) | 441 | 463ms · 0 | 72% · 13 | 0 | 통과 |
| 50(고친 뒤) | 517 | 1,227ms · 1.86% | **85 ~ 91% · 107** | 0 | ❌ catalog CPU |

**order — cart → catalog 호출 줄이기 전 · 뒤(2026-11-25, 메모리 2666)** — 같은 사다리 40,50,60,70 · 데모 계정 200 · 파드 3 고정 · 같은 k6 스크립트(`b07e60e79`). 이 날부터 메모리를 공식 **2666** 으로 내렸다(위의 표는 3200). cart 가 주문 한 번에 catalog 를 부르는 수(코드 기준) 7 → 5(`90e4d6d5e` — 담기 응답 · 체크아웃 색상).

| 회차 | BIOS · 이미지 | 계단 | catalog 요청/초(주문 1회당) | catalog CPU · 대기 | cart CPU | order_create p99 · 5xx | 판정 |
|---|---|---:|---:|---|---:|---|---|
| ② 수정 전 | 언더볼트 Auto · `a50b0ee2d031` | 40 | 575.8(14.4) | 65% · 10 | 47% | 474ms · 0 | 통과 |
| | | 50 | 693.3(13.9) | 79% · 80 | 49% | 1,051ms · 1.04% | ❌ catalog |
| ①' 수정 뒤 | 언더볼트 Auto · `b07e60e792bd` | 40 | **531.1(13.3)** | **58%** · 5 | 40% | **336ms** · 0 | 통과 |
| | | 50 | 642.0(12.8) | 79% · 105 | 45% | 1,395ms · 1.01% | ❌ catalog |
| (① 수정 뒤, 참고) | 언더볼트 · `b07e60e792bd` | 40 · 50 | — | 59% · 13 / 77% · 92 | 40 · 45% | 426ms · 0 / 1,146ms · 0.47% | 통과 / ❌ |

회차: ② `ceiling-order-20261125T010613Z` · ①' `ceiling-order-20261125T001054Z`(PROM 을 빠뜨려 서버 쪽은 같은 유지 구간으로 나중에 다시 물었다 — 그래서 생긴 `ceiling rejudge`) · ① `ceiling-order-20261124T230730Z`.

- **cart 수정은 catalog 부하를 줄였다** — 같은 조건에서 catalog 요청이 약 8% ↓(주문 1회당 14.4 → 13.3 — 코드에서 센 7 → 5 는 장바구니 캐시가 빈 경로라, 실제 흐름에서는 일부가 원래 캐시로 빠졌던 것으로 본다), 계단 40 의 catalog CPU 65% → 58%(약 11% ↓) · p99 474 → 336ms · cart CPU 47 → 40%.
- **천장은 그대로 계단 40** — 계단 50 은 둘 다 catalog CPU 79% · 커넥션 대기 80 ~ 105 로 SLO(p99 1초 · 5xx 0.1%)를 넘었다. 실패 계단끼리의 p99 차이(1,051 vs 1,395)는 흔들림 안. 다음 천장은 catalog 의 요청당 일(상품 연관 N+1 · `/api/products/info` 의 무거운 상품 DTO) · GC 정지(Serial 전체 GC 350ms 안팎 — [docs/92 §4-2-1](92-jvm-measurement-scenarios.ko.md)) · catalog 파드 수.
- "부하기가 먼저 모자랐다"(①)는 부하 VM 의 CPU 가 아니라 **VU 상한(= 계정 200)** — 응답이 느려져 반복 하나가 평균 3.2초 · p95 5.1초가 되자 VU 200 으로 초당 50 을 못 맞췄다(서버가 느려진 결과라 판정은 같다).
- 3200 · 언더볼트(위의 표)의 수정 전 계단 40 catalog CPU 72% vs 2666 · Auto 65% — 메모리 속도보다 언더볼트의 클럭 차이로 보이지만 이것만으로는 가르지 못한다.
- ⚠️ ① 측정 1분 뒤(2026-11-24 23:23:39 UTC) 호스트가 하드웨어 오류로 리셋됐다 — `Previous system reset reason [0x08000800]: an uncorrected error caused a data fabric sync flood event` · MCE Bank 5(CPU 실행 유닛). 메모리 2666 에서도 났으므로 CPU 쪽으로 보고 BIOS 언더볼트를 Auto 로 되돌렸다 — 그 뒤 ①' · ② 두 회차(각 30분 남짓)는 리셋 없이 끝났다.

**운영 빌드 · 새 빌드 — 같은 조건에서 browse · order(2026-11-26, 메모리 2666 · 언더볼트 Auto)** — 운영 `60062dd5c688` 과 새 빌드 `24d3bd9c8167`(catalog SKU → 색상 배치 `24d3bd9c8`) 을 같은 상태에서 차례로(재부팅 없음): 파드 여섯(catalog · gateway · order · cart · coupon · user) 3 고정 · 유입 제한 2000/4000 · 회차마다 `KEEP_FACETS=1 flush-cache` → 데움 3분 → 천장, k6 스크립트 `24d3bd9c816`(두 빌드 같음).

| 시나리오 | 계단 | 빌드 | catalog 요청/초 | catalog CPU · 대기 | p99 | 5xx | 판정 |
|---|---:|---|---:|---|---:|---:|---|
| browse(이름 검색 0.2) | 100 | 운영 | 521.5 | 50% · 0 | 78ms | 0.006% | 통과 |
| | | 새 | 518.6 | 43% · 0 | 49ms | 0.007% | 통과 |
| | 150 | 운영 | 782.7 | 61% · 0 | 56ms | 0.029% | 통과 |
| | | 새 | 778.6 | 61% · 1 | 53ms | 0.053% | 통과 |
| | 200 | 운영 | 1,037.3 | 84% · 13 | 96ms | 0.118% | ❌ 5xx |
| | | 새 | 1,037.3 | 88% · 25 | 136ms | 0.289% | ❌ 5xx |
| order(계정 200) | 40 | 운영 | 528.9 | 56% · 6 | 438ms | 0 | 통과 |
| | | 새 | 531.1 | **53%** · 10 | 581ms | 0.001% | 통과 |
| | 50 | 운영 | 664.2 | 73% · 10 | 324ms | 0 | 통과 |
| | | 새 | 664.4 | **67%** · 6 | 377ms | 0 | 통과 |
| | 60 | 운영 | 707.2 | 89% · 89 | 1,180ms | 1.36% | ❌ catalog |
| | | 새 | **732.6** | **78%** · 90 | 1,153ms | 1.14% | ❌ 커넥션 대기 |

회차: browse 운영 `ceiling-browse-20261126T005531Z` · 새 `ceiling-browse-20261126T020613Z`, order 운영 `ceiling-order-20261126T011616Z` · 새 `ceiling-order-20261126T023926Z`.

- **browse 는 흔들림 안** — 천장은 둘 다 계단 150(714 요청/초). catalog CPU 차이는 계단마다 방향이 다르다(−7 · 0 · +4포인트). 첫 화면 · 검색 카드는 대부분 Redis 캐시에서 나가 이번 수정은 캐시를 빗나간 요청만 줄인다. 계단 200 의 5xx 는 두 빌드 모두 모든 경로에 고르게(경로마다 0.1 ~ 0.3%) — catalog 가 포화될 때 게이트웨이 격벽이 넘치는 모양, 새 코드의 특정 경로 결함 아님.
- **order 는 catalog 의 요청당 CPU 가 줄었다** — CPU ÷ catalog 요청/초로 계단 40 · 50 · 60 에서 6 · 8 · 15% ↓, 계단 60 은 요청을 더 받으면서(707 → 733/초) CPU 89 → 78%. 세 계단이 같은 방향이고 부하가 클수록 차이가 커져 흔들림이 아니라 수정 효과로 본다(장바구니 · 체크아웃이 부르는 `/api/products/info` · `/api/cart/info` 가 SKU 마다 내던 색상 SELECT).
- **천장은 그대로 계단 50** — 새 빌드의 계단 60 은 CPU 에 여유(78%)가 있는데 커넥션 대기 90 으로 운영 빌드와 같다. 다음 한계는 catalog 의 DB 커넥션(데이터소스당 풀 5 · 커넥션을 오래 쥐는 질의 · Serial GC 정지 최대 330ms 동안 묶임)으로 본다 — `ops/53 pool` 로 풀 크기를 바꿔 계단 60 을 다시 재면 가른다(검색 격벽 수와 함께).
- ⚠️ **같은 코드로도 계단 50 은 경계선** — 11-25 ①'(`b07e60e792bd`, order 경로 코드는 `60062dd5c688` 과 같다)은 계단 50 에서 catalog 79% · 대기 105 로 실패, 11-26 운영 빌드는 73% · 10 으로 통과. 반복당 요청 수는 같다(계단 40 반복 8,014번에 요청 약 88,000개 — 반복당 11.0). 11-25 는 하드웨어 리셋 · 재부팅 직후라 DB 가 차가웠다(데움 첫 요청 504) — 그래서 빌드 비교는 같은 날 · 같은 상태의 두 회차로만 한다.

**order — 깨끗한 계정으로 네 번(2026-11-26 12:20 ~ 15:55 UTC, 새 빌드 `24d3bd9c8167` · k6 `11c5890f65e`)** — 위 A/B 와 같은 조건(파드 여섯 3 고정 · 계정 200 · 계단 40,50,60,70)에서 **회차마다 아직 쓰지 않은 계정 구간**(`ID_OFFSET`). 아래 '숨은 변수' 를 찾은 뒤의 측정이다. 숫자는 `ceiling rejudge`(새 판정 — 게이트웨이 후보) 결과.

| 회차 | 계정 | 계단 50 p99 · 5xx | 계단 60 p99 · 5xx | 계단 60 게이트웨이 → order 5xx · 격벽 남은 자리 | 계단 70 | 천장 |
|---|---|---|---|---|---|---|
| `ceiling-order-20261126T122045Z` | 201 ~ 400 | 577ms · 0 | 377ms · 0.001% | 0 · — | 996ms · 0.563% — order 5xx 731 · 격벽 0/25 · VU 상한(필요 210) | 60 |
| `…124940Z` | 401 ~ 600 | 408ms · 0 | 558ms · 0.006% | 9 · — | 915ms · 0.799% — order 5xx 1,035 · 격벽 0/25 · VU 상한(필요 218) | 60 |
| `…144728Z` | 601 ~ 800 | 411ms · 0 | 688ms · **0.291%** | **404 · 1/25** | (돌지 않음) | 50 |
| `…153821Z` | 1201 ~ 1400(데움 1401 ~ 1600) | 420ms · 0 | 748ms · **0.750%** | **1,007 · 1/25** | (돌지 않음) | 50 |

- **order 천장은 "계단 50 안정 · 60 은 경계"** — 계단 50 은 네 번 모두 5xx 0 · p99 ≤ 577ms. 계단 60 은 둘 통과 · 둘 실패.
- **5xx 는 모두 게이트웨이 order 격벽** — 게이트웨이 로그 `BulkheadFullException: Bulkhead 'orderServiceCircuitBreaker' is full` 의 수 = k6 의 5xx 수(144728Z 계단 60: 383 · 388), 실패 검사도 order 경로만(`order_create` · `order_detail` · 입금 안내 시작 · 취소 — 장바구니 · catalog 0). 게이트웨이 파드당 order 로 동시 25 · 대기 0(×3 = 75) — order 요청 ~234/초에서 평균 응답이 ~320ms 를 넘는 순간 찬다. p99 는 SLO 안(688 · 748ms)인데 격벽이 늦은 응답을 바로 503 으로 바꾼다. 그 뒤에 order 응답을 늦추는 것: order 의 Serial GC 정지(최대 380ms) · 주문 생성이 기다리는 catalog(커넥션 대기 12 ~ 33)·cart. **위 A/B 의 "다음 한계는 catalog 커넥션" 은 고친다** — 표의 후보가 커넥션 대기만 보여 줬던 것이다(A/B 두 회차의 게이트웨이 로그는 확인하지 않았다).
- **계단 70 의 dropped 는 부하 VM 이 아니라 VU 상한** — VU 200 을 모두 썼고 반복이 3.0 ~ 3.1초(필요 VU 210 · 218). 5xx 는 서버 쪽.
- **계단 40 이 계단 50 보다 느리다**(694 · 685 · 817 · 817ms vs 577 · 408 · 411 · 420ms) — 서버 쪽 order 생성 p99 도 계단 40 의 3분 내내 0.6 ~ 0.8초로 고르다(튐이 아니다). 첫 계단이 데움의 연장 노릇을 한다(원인은 가르지 않았다) — 회차 비교는 계단 50 부터.
- ⚠️ **같은 조건인데 계단 60 이 회차마다 나빠졌다**(5xx 0.001 → 0.006 → 0.291 → 0.750%) — 후보는 회차마다 쌓이는 주문(회차당 수만 건 · orderdb 가 커진다)과 저녁 사이 호스트 상태. 확인하지 않았다.

**숨은 변수 — 계정 상태(2026-11-26 확인)**: 위 A/B(`011616Z` · `023926Z`)와 그 전의 order 회차는 모두 계정 1 ~ 200 이었다. 중간에 끊긴 회차가 남긴 것:
- **입금 대기(`UNPAID`) 주문** — 고객당 3건까지(`bank-transfer.max-pending-per-customer`, 기한 48시간 · 만료 작업 매시간)라 3건 찬 계정은 입금 안내가 400 — A/B 계단마다 563 ~ 1,037건(반복의 7 ~ 10%). 데움에서 `bank_transfer_start ✗ 84%` 로 드러났다(그때 계정 1 ~ 200: 1건 66 · 2건 42 · 3건 24).
- **장바구니 줄** — 계정 1 ~ 200 에 장바구니 179 · 줄 926(최대 14), 201 ~ 400 은 줄 161(최대 4).
- 그래서 **반복 하나가 catalog 를 부르는 수가 13.3**(A/B 계단 40: 531 ÷ 40) **vs 깨끗한 계정 11.0**(439 ÷ 40, 네 회차 모두). 같은 빌드가 옛 계정에서는 계단 50, 깨끗한 계정에서는 계단 60 을 (경계로) 통과했다 — **A/B 비교 자체는 유효**(두 회차가 같은 계정 상태 — 새 빌드 쪽이 400 이 더 많았는데도 요청당 CPU 가 줄었다), 천장의 절댓값은 아래 표를 쓴다.
- 줄 수가 catalog 호출을 늘리는 경로는 코드로 확인하지 않았다.

**측정에서 고친 것**(2026-11-23 ~ 24 — 무효 회차를 만든 원인과 함께):

1. **레플리카가 측정 중 바뀐다** — 배포가 데모 값(HPA 2 ~ 3)으로 되돌린다; `replicas load` 는 줄일 때 큰 최대를 남겼다(→ `175304f81` 최소 = 최대 = 수). `replicas status [서비스…]`(`c3184b0d0`).
2. **새 파드 · 배포 직후는 데움 전** — catalog 는 기동 6분(FacetWarmer 첫 회차) 뒤, 재부팅 · 배포 직후에는 이름 검색 경로도 한 번 데운 뒤(재부팅 직후 첫 회차는 같은 이미지로 계단 100 에서 5xx 8.8%, 데운 뒤 0). `replicas load` 가 잴 수 있는 시각을 알린다(`541c6106c`).
3. **이름 검색 — ES 가 늘 실패해 `LIKE` 로 폴백** — 색인의 `createdAt` 이 날짜만(데모 생성기가 자정 · Spring Data ES 가 `date_optional_time` 으로 시각을 생략)이라 결과를 `ProductDocument`(LocalDateTime)로 바꾸다 실패. 첫 고침 `FetchSourceFilter(true, {productId}, null)`(`25b626c67`)은 Spring Data ES 5.5 가 `fetchSource` 가 있으면 includes 를 버려 효과 없음 → `c5515a063` 받는 타입을 productId 하나로(컨테이너 시험). ES 호출은 검색 격벽 · 트랜잭션 밖에서(`95e920a7d`), 시간 지표 `catalog_search_es_seconds`(부하 중 평균 92ms). ⚠️ 문서 전체를 `ProductDocument` 로 읽는 다른 코드는 자정 상품이 있으면 같은 이유로 실패한다.
4. **캐시 비우기** — 전체 `flush-cache` 는 필터 메뉴까지 지워 첫 쪽 검색마다 1.5초(p99 1,518ms) → `KEEP_FACETS=1`(`cfa06b607`). 그리고 검색 결과 키에 공백이 있어 `xargs` 가 잘라 **지우지 못했다**(표시는 찾은 수) → `38289af7c`. 그래서 11-23 · 24 의 "비우고 시작" browse 회차(위 표의 이름 검색 0 세 줄)는 실제로 앞 회차의 검색 결과 캐시를 물려받았다 — 캐시가 정말 빈 이름 검색 0.2 회차(`144651Z`)도 같은 천장이라 결론은 같다.
5. **cart 가 catalog 를 부르는 동안 DB 커넥션을 쥐었다** — `findByUserId`(선언한 조회 메서드)는 트랜잭션이 없어 `NOT_SUPPORTED` 구간에서도 EntityManager 가 메서드 끝까지 묶이고 Hibernate 가 커넥션을 놓지 않았다(HOLD) → 풀 5 가 원격 대기로 차 장바구니 경로 전체 5xx(스레드 덤프 — 커넥션 대기 1,104 · SQL 실행 18). `a50b0ee2d` 읽기 트랜잭션으로(컨테이너 시험 `CartConnectionHoldTest` — 고치기 전 [1, 1, 1], 뒤 0).
6. **ceiling 의 서버 쪽 숫자는 유지 구간만**(`b41e02408`) — 예전에는 k6 실행 전체라 order 의 로그인 setup 에 희석됐다(계단 50 표 38% · 308/초 → 실제 85 ~ 91% · ~680/초).
7. **order 는 회차마다 새 계정 구간**(2026-11-26) — 끊긴 회차 · 실패한 취소가 입금 대기 주문(3건 상한 → 400)과 장바구니 줄을 남긴다. 실습에는 부하용 계정이 10만 개라 `ID_OFFSET` 을 200 씩 옮긴다, **데움도 측정과 다른 구간**(데움도 주문을 만든다). 측정 전 점검(실습 고객 id = 7,000,000,000 + 번호):
   `select n, count(*) from (select customer_id, count(*) n from orders.orders where order_status='UNPAID' and customer_id between 7000001201 and 7000001400 group by 1) t group by 1;`(orderdb — 비어야 한다) · `select count(cp.*) from cart.cart c join cart.cart_product cp using (cart_id) where c.user_id between 7000001201 and 7000001400;`(cartdb — 0). 주문 상태를 SQL 로 고치지 않는다(`OrderStatusChanger`) — 쓴 구간은 건너뛴다. 2026-11-26 끝 기준으로 1 ~ 800 · 1201 ~ 1400 은 더러움, 1001 ~ 1200 · 1401 ~ 1600 은 데움에 씀.
8. **ceiling 판정 — dropped 를 둘로 · 게이트웨이 후보**(`866169b2d`) — 도착률 × 반복 평균 ≥ 최대 VU 면 "VU 상한(USERS 를 올리거나 서버를 본다)", 아니면 "부하 VM 을 늘린다"; 5xx 가 깨졌으면(또는 VU 상한 + p99) 머리말은 서버 천장. 막힌 곳 후보에 게이트웨이 라우트별 5xx · 격벽 남은 자리(상한의 10% 이하). 위 네 회차는 `ceiling rejudge` 로 다시 판정했다.
9. **loadgen 의 `origin` 은 VM 안의 번들 파일**(`/home/ubuntu/ecommerce-msa.bundle`) — `git pull` 만으로는 새 커밋이 오지 않는다. 호스트에서 번들을 다시 만들어 그 경로로 옮긴 뒤 pull, **측정 중에는 pull 하지 않는다**(bash 는 도는 스크립트를 조금씩 읽는다 — 파일이 바뀌면 엉뚱한 줄부터 읽는다).

다음 개선 후보: cart → catalog 호출 수(주문 한 번에 catalog ~14번, 그중 `/api/products/info` 가 가장 많다 — 2026-11-25 cart 몫 7 → 5: 담기 응답이 방금 받은 상품을 다시 묻던 것 · 체크아웃이 상품 정보의 SKU 색상을 두고 색상을 따로 묻던 것, 시험 `CartCatalogCallCountTest` · 다시 재기는 다음 배포 뒤) · GC 비교(§4-3) · 게이트웨이 격벽 크기 · catalog 의 상품 연관 N+1 — 2026-11-25 고침: 컬렉션은 이미 배치였고 남은 것은 SKU → 색상(LAZY ManyToOne)이 SKU 마다 SELECT 하나(`/api/products/info` 상품 20 · SKU 40 에 SQL 48 → 9, `/api/cart/info` 26 → 7 — `ProductColor` 에 `@BatchSize`, 시험 `ProductQueryCountTest` 의 상품을 심은 가드 — 예전 가드는 시험 DB 에 상품이 0건이라 빈 채로 통과했다; 실습 재기(2026-11-26, 위의 표): order 의 catalog 요청당 CPU 6 ~ 15% ↓ · browse 는 흔들림 안 · 천장은 그대로 계단 50 — 다음 한계는 catalog 커넥션 대기 → 깨끗한 계정으로 다시 재니 계단 60 이 경계이고 5xx 는 게이트웨이 order 격벽(위 네 회차)). 다음: 측정 때만 게이트웨이 격벽 상한(`GATEWAY_BULKHEAD_MAX_CONCURRENT` 25 → 50)을 올려 격벽 뒤의 서버 천장(catalog 커넥션 · GC)을 잰다 · 회차마다 나빠진 원인(orderdb 크기).

**order 경로가 회차마다 느려진 원인 — order 캐시 비우기(2026-11-30, `87fd61f0d` → `eee415995`)** — 11-29 가상 스레드 비교에서 order 경로가 11-26 보다 크게 느리고 회차마다 나빠졌다(계단 40 p99 1,133 → 1,693ms). DB 는 바쁘지 않았다(커넥션 쥐는 시간 몇 ms · `idle in transaction` 뿐), 다른 서비스 호출도 5 ~ 40ms. 부하 중 스레드 덤프에서 주문 생성 · 입금 안내 · 취소 스레드가 모두 `LettuceKeyCommands.keys` ← `BatchStrategies$Keys.cleanCache` 에서 기다렸다 — 주문 쓰기마다 `@CacheEvict(allEntries = true)` 로 캐시 다섯 개를 비웠고 기본 작성기는 `KEYS <이름>::*` 로 **공유 Redis 키 전체**(4만 7천 — 부하 계정의 로그인 기록 `rt:fam` · `rt:user` · `auth:pw-ok` 가 TTL 약 10일로 쌓인다)를 훑는다. `KEYS` 223만 번 · 평균 1.5ms(부하 중 11 ~ 14ms) · Redis 시간 3,459초(GET 4,700만 번은 147초). 키가 쌓일수록 회차마다 느려졌다.
- ① `SCAN`(catalog 와 같은 수정, `87fd61f0d`) — **더 나빠졌다**: Redis 는 막히지 않지만 쓰기 한 번에 캐시 다섯 × SCAN 약 100 왕복 → 계단 40 p99 9,693 · 8,960ms · 5xx 13%(게이트웨이 order 격벽 25 가득), 두 회차 SCAN 865만 번. 범위를 좁히지 않는 한 비우기 방식으로는 풀리지 않는다.
- ② **order 의 Redis 캐시를 걷어 냄**(`eee415995`) — 비우기가 누구의 쓰기든 모든 손님의 캐시를 지워 적중할 틈이 없었다(목록 캐시 넷은 하루 읽힘 0, 상세 캐시는 옛 상태를 보인 사고도 — docs/25 §11.12). 조회는 인덱스로 DB 에서 바로. 같은 조건(파드 여섯 3 · 계정 200 · 회차마다 새 구간 · 계단 40,50,60,70) 두 회차:

| | 계단 40 p99 | 계단 50 p99 | 계단 60 | 막힌 곳 |
|---|---:|---:|---|---|
| 11-26(`24d3bd9c8167`, 네 회차) | 694 ~ 817ms | 408 ~ 577ms 통과 | 둘만 통과 | 게이트웨이 order 격벽 · catalog 커넥션 |
| 11-29(`7949625816d0`, 가상 스레드 끔 두 회차) | 1,133 · 1,614ms ❌ | - | - | (KEYS) |
| 11-30 ① SCAN(`87fd61f0dd9a`) | 9,693 · 8,960ms ❌ 5xx 13% | - | - | SCAN 왕복 |
| **11-30 ② 캐시 없음(`eee4159954e4`)** | **208 · 102ms** | **348 · 193ms 통과** | 1,040 · 1,249ms · 5xx 0.5% ❌ | catalog CPU 83 ~ 86% · catalog 커넥션 대기 68 ~ 99 · 게이트웨이 격벽 |

  천장은 다시 계단 50(≈ 500 요청/초)이고 다음 한계는 catalog(CPU · 커넥션 풀 5)다. 두 번째 회차가 첫 회차보다 빨랐다(키는 5만 → 5만 7천으로 늘었는데) — 회차마다 나빠지던 흐름이 사라졌다. 측정 중 `KEYS` · `SCAN` 호출은 0. 가드 B-122(allEntries 를 쓰면 SCAN 작성기) · order `OrderCacheClearScanTest`(캐시 주석 없음). ⚠️ catalog 도 결제 차감 · 복원마다 allEntries 비우기 다섯(SCAN) — 같은 모양이라 키가 늘면 같은 일이 난다(다음 후보).

### 4-1-2. 원본에 남는 모양으로 잰 천장 — `BROWSE_MIX`(2026-11-27)

- **왜**: 위 천장(browse)은 반복 한 번 = 홈 → 배너 → 목록 1 · 2쪽 → 상세다. 앞단 캐시를 켠 뒤 원본에 오는 것은 그 모양이 아니다 — 홈 · 배너 · 첫 쪽 · 인기 상품은 앞단이 거의 다 받고(§2-9-1 실측 · 모델) 긴 꼬리 상세 · 깊은 쪽만 남는다. 요청 하나가 더 비싸므로 진짜 원본 천장은 browse 천장보다 낮을 것이다 — 5,000 에 필요한 원본 파드 수는 이 천장으로 계산한다.
- **옵션**: `BROWSE_MIX`(`ops/k6/browse-mix.js`) — 주면 반복 한 번 = 비중대로 고른 요청 **하나**. 종류는 `home` · `banners` · `search`(1쪽) · `search2`(2쪽) · `search_deep`(2 ~ `DEEP_PAGES`) · `name_search` · `filter_search`(가격대) · `product`(홈 상품) · `product_cold`(`PRODUCTS` 범위). 미리 정한 `origin` = `product_cold:81,search_deep:14,product:3,search:1,search2:1`(§2-9-1 모델의 5,000 요청/초 · 데이터센터 3곳 · 캐시 밖 10% 에서 원본에 남는 catalog 요청 — 긴 꼬리 ≈ 449 · 깊은 쪽 ≈ 79 · 인기 ≈ 19 · 목록 1 · 2쪽 ≈ 4, 합 ≈ 551). 🐛 첫 판(2026-11-27)은 `54 : 44 : 2` — 깊은 쪽을 ≈ 370 으로 손으로 잘못 셌다. 이제 시험 `EdgeCacheToolTest` 가 비중을 모델과 종류마다 2%p 안으로 묶는다. 캐시 밖 요청(로그인 · 장바구니 · 주문)은 browse 밖이라 넣지 않는다 — 그 몫은 order 천장으로 본다.
  - ⚠️ **도착률의 뜻이 바뀐다** — 예전 browse 는 반복/초(요청 약 5개), `BROWSE_MIX` 는 요청/초. 계단을 그만큼 크게 준다.
  - `search_deep` · `filter_search` · `product_cold` 는 `PRODUCTS` 가 있어야 한다(없으면 k6 가 시작하지 않는다). `NAME_SEARCH` 는 쓰이지 않는다 — ES 색인 확인(ceiling)은 비중에 `name_search` 가 있을 때만.
  - ops/53 은 이름 하나 또는 `종류:비중,…` 만 받고(그 밖은 거절) meta.txt 에 `browse_mix=` 를 남긴다, `report` 는 상품 칸에 `·비중` 을 붙여 예전 browse 회차와 견주지 않게 한다.
- **실습에서**(상품 1,000만 — §4-1-1 조건, 깊은 쪽은 모델과 같게 50):
  ```bash
  BROWSE_MIX=origin PRODUCTS=10000000 DEEP_PAGES=50 NAME_SEARCH=0 CEILING_RATES=100,200,300,400,600,800 PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse
  ```
  결과는 이 절의 표에(요청/초 · 파드당 · 막힌 곳). 운영 읽기 천장(§4-2)도 같은 변수를 더하면 원본 모양으로 잰다(`PROD_MAX_RATE` 200 은 그대로).
- **첫 측정(2026-11-27 15:06 UTC, 커밋 `72ed138c` · 실습 클러스터, 노트북에서 SSH 터널 · 상품 1,000만 · `DEEP_PAGES=50` · catalog · gateway 3)** — ⚠️ **옛 `origin`(깊은 쪽 44% — 모델의 약 3배)로 쟀다**. 깊은 쪽은 DB 를 쓰는 비싼 요청이라 아래 천장은 실제 원본 모양보다 비관적이다 — 고친 `origin` 으로 다시 잰다.

  | 계단 | 요청/초 | p99 | 5xx | catalog 파드당 · CPU · 커넥션 대기 |
  |---:|---:|---:|---:|---|
  | 100 | 91.9 | 59ms | 0 | 33.9 · 25% · 0 |
  | 200 | 183.5 | 42ms | 0 | 66.9 · 22% · 0 |
  | 300 | 275.1 | 21ms | 0 | 100.3 · 25% · 0 |
  | 400 | **366.6** | 22ms | 0 | 132.8 · 33% · 0 |
  | 600 | 549.8 | 42ms | **0.144%** ❌ | 200.1 · 51% · **8** |

  - **천장 = 계단 400(366.6 요청/초 · catalog 파드당 ≈ 133)**. 깨진 계단도 p99 는 42ms — 느려져서가 아니라 **빠른 거절**(5xx)이다. catalog CPU 51% · 커넥션 대기 8 — CPU 가 아니라 **DB 쪽**(풀 5 · 검색 격벽 파드마다 3)이 먼저 찬다. browse 천장(§4-1-1, 파드당 ≈ 229 · CPU 88% 에서 깨짐)과 막힌 곳이 다르다. 게이트웨이 GC 정지 최대 242ms(Serial)도 그 계단에서만.
  - 확인: 그 회차의 `sum(increase(catalog_search_bulkhead_rejected_total[30m]))` = **0** — 검색 격벽이 아니다.
- **고친 `origin` 으로 다시(2026-11-27 15:52 UTC, `ceiling-browse-20261127T155159Z` · 커밋 `67ca9fab` · 같은 조건) — 이 절의 대표값**:

  | 계단 | 요청/초 | p99 | 5xx | catalog 파드당 · CPU · 커넥션 대기 | 막힌 곳 후보 |
  |---:|---:|---:|---:|---|---|
  | 100 | 91.9 | 45ms | 0 | 33.1 · 16% · 0 | - |
  | 200 | 183.5 | 40ms | 0 | 66.6 · 24% · 0 | - |
  | 300 | 275.1 | 68ms | 0 | 99.6 · 38% · 0 | - |
  | 400 | **366.6** | 80ms | 0.029% | 133.9 · 41% · 1 | 게이트웨이 → catalog 5xx 25 |
  | 600 | 549.8 | **630ms** ❌ | **2.330%** ❌ | 194.5 · 60% · 2 | **게이트웨이 catalog 격벽 남은 자리 0/25** · 5xx 3,047 |

  - **천장 = 계단 400(366.6 요청/초 · catalog 파드당 ≈ 134)** — 옛 비중과 같은 계단. 막힌 곳은 CPU(60%)가 아니라 **동시 처리 수**: 게이트웨이 catalog 격벽(파드당 25 · 대기 0, 파드 3 = 75)을 600 요청/초가 넘치지 않으려면 요청 하나가 평균 ≈ 125ms 안이어야 하는데, 긴 꼬리 상세는 늘 Redis 밖(DB)이고 Serial GC 정지(게이트웨이 최대 298 · 253ms, catalog 282ms)가 겹치는 순간 자리가 한꺼번에 찬다 — X-15(docs/92 §5-3, browse)와 같은 모양. 격벽을 키우면 거절이 기다림이 될 뿐(X-15)이라 다음 지렛대는 **GC 정지(X-2 · X-3)** 와 긴 꼬리 상세의 요청당 DB 왕복.
  - **browse 천장의 ≈ 53%**(§4-1-1 catalog 3: 계단 150 · 686.9) — 원본에 남는 요청이 더 비싸다. 운영 browse 천장 174.6 × 0.53 ≈ **90 요청/초**가 운영의 원본 모양 catalog 천장 추정 — §2-9-1 모델의 5,000 에서 원본에 남는 catalog ≈ 551(데이터센터 3곳)은 그 약 6배(캐시 밖 요청 ≈ 500 은 user · cart · order 몫으로 따로).
  - 부하기(맥북 · SSH 터널)는 모자라지 않았다 — 모든 계단 dropped 없음.
- **시험**: `LoadK6ScriptTest` +2 — 비중 해석(`origin` · 규모 모드 밖 · 모르는 종류 · 합 0 거절 · 고르기의 비율) · browse 가 비중이면 요청 하나로 끝남, ops/53 이 k6 에 넘김 · meta · report `·비중` · 이름/비중 밖 거절 · ES 확인 몫. 변이 확인: 규모 검사 · origin 비중 · 예전 순서도 돎 · 안 넘김 · 검증 뺌 · report 구분 뺌 — 모두 실패.

### 4-1-3. 연결 상한 — 알림 SSE 를 열어 둔 채(2026-11-27)

- **왜**: 요청/초 천장은 요청이 짧게 끝난다는 전제다. 로그인한 손님은 페이지에 있는 동안 알림 SSE(`/user-service/api/sse`) 하나를 쥔다 — 손님 수가 늘면 '열린 연결 수' 가 요청/초보다 먼저 게이트웨이(Netty · 백엔드 연결 풀 · 메모리) · user-service(Tomcat 연결 — 기본 8,192 · SseEmitter 메모리) · cloudflared 를 누를 수 있다. SSE 라우트(`user-service-auth`)에는 격벽 · 시간 상한이 없어 막는 것은 연결 자원뿐이다. docs/89 · 91 에 이 축의 측정이 없었다.
- **시나리오** — `ops/k6/connections.js`(계획 · 판정은 `connections-plan.js`):
  - setup: 데모 계정 `USERS` + 탐침 VU 몫(최소 20) 로그인 — SSE 는 로그인 세션(sessionId)마다 하나(`NotificationService.userEmitters`)라 연결 N 개 = 계정 N 개, VU 번호 = 계정(나머지로 돌리면 두 연결이 한 계정을 나눠 서로 밀어낸다).
  - hold: VU 하나 = SSE 하나, `RAMP`(2m) 동안 0 → `USERS` · `HOLD`(5m) 동안 쥔다. 끝나지 않는 요청이라 k6 시간 상한으로 끝 시각에 끊는다. 끝 시각 5초 전보다 일찍 끝나면 `sse_dropped`, 4xx · 5xx 면 `sse_rejected`. `RAMP + HOLD` ≤ 14분 — 액세스 토큰 15분 안에 끝나야 서버의 재인증 요구를 연결 상한으로 잘못 읽지 않는다, 연결 전에 (나이 + 남은 시간)이 넘으면 토큰을 갱신한다.
  - probe: 늘린 뒤 `HOLD` 동안 `PROBE_RATE`(5) 요청/초로 홈 · 상품 상세(로그인 없음) — 열린 연결이 보통 요청을 늦추는지. 판정 `sse_rejected` · `sse_dropped` 0 · probe p99 ≤ `PROBE_P99_MS`(300) · 실패 < 0.1%.
- **실행**(실습만 — 운영은 ops/53 이 거절한다. 계정은 ops/48 로 미리 — 연결 수 + 탐침 몫):
  ```bash
  USERS=500 RAMP=2m HOLD=5m PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh connections
  ```
  500 → 1,000 → 2,000 … 으로 올려 처음 깨지는 수가 상한. 서버 쪽은 같은 시간에 `tomcat_connections_current_connections{service="user-service"}` · 게이트웨이 · user-service 파드의 메모리 · CPU · 재시작을 본다. 계정 로그인이 길다(계정마다 약 1초 — `LOGIN_IPS` 가 IP 를 나눈다): 2,000 개면 setup 이 수십 분이라 회차 사이에 계정 구간(`ID_OFFSET`)을 옮기지 않아도 된다(SSE 는 주문 · 장바구니를 남기지 않는다).
  - k6 는 끝 시각에 SSE 마다 `request timeout` 경고를 한 줄씩 찍는다 — 정상(끊는 방법이 그것이다).
- **첫 측정(2026-11-27 15:35 UTC, `connections-20261127T153455Z` · 실습 클러스터, 노트북에서 SSH 터널 · user-service · gateway 3)** — **SSE 500 개: 통과**. `sse_rejected` 0 · `sse_dropped` 0(늘리기 2분 · 쥐기 5분 내내 한 개도 끊기지 않음 — 쥔 시간 평균 360초 · 최대 420초) · 탐침 1,501건 p99 34.67ms · 실패 0(연결을 열기 전후 차이 없음). `http_req_failed` 19.6%(500/2,551)는 끝 시각에 k6 가 끊은 SSE 500 개다 — 정상. 받은 데이터 40MB(SSE 하트비트). 서버 쪽 숫자(Tomcat 연결 · 파드 메모리)는 이 회차에 함께 받지 않았다 — 다음 회차(1,000 · 2,000)에서 같은 시간대의 `max_over_time(tomcat_connections_current_connections{service="user-service"}[10m])` · 게이트웨이 · user-service 의 `container_memory_working_set_bytes` 를 함께 본다.
- **시험**: `LoadK6ScriptTest` +2 — 계획(기본값 · 상한 · 토큰 창 · 탐침 몫 계정 · 갱신 판단 · 끝 판정) · 스크립트의 VU 번호 = 계정, ops/53 이 비밀번호 · `RAMP` · `HOLD` · 탐침을 넘기고 meta 에 남김 · 꼴이 틀리면 거절 · 운영 거절. 로그인 setup 상한 가드는 '로그인하는 계정 수' 로 넓혔다(connections 는 `PLAN.sessions`). 변이 확인 8가지 모두 실패.

### 4-2. 운영 읽기 천장(2026-11-15 — 준비 끝, 실행은 운영 노드에서)

실습 클러스터의 수치는 코어를 나눠 쓴 값이라 비율로만 쓴다. **지금 운영이 SLO 안에서 초당 몇 요청을 받나**는 운영 노드에서만 나온다 — 그래서 읽기(비회원 browse)만, 클러스터 안에서, 상한을 두고 잰다.

| 무엇 | 왜 |
|---|---|
| **browse 만** | order · mixed · contention 은 주문 · 재고 · 쿠폰 · 리뷰를 운영 DB 에 남긴다. 대량 사용자(`ops/48`)도 필요 없다 |
| **클러스터 안에서 게이트웨이로 바로**(`https://gateway-server.ecommerce.svc.cluster.local:8000`) | Cloudflare 를 거치면 엣지가 `CF-Connecting-IP` 를 덮어써 한 IP 의 유입 제한(초당 20)만 잰다. 클러스터 안에서는 게이트웨이가 그 헤더를 믿으므로 **손님 IP 흉내(`CLIENT_IPS`)로 버킷이 나뉜다** — 운영 제한 설정을 바꾸지 않는다 |
| **k6 를 Job 으로**(`K6=ops/tools/k6-job.sh`) | 노드에서는 클러스터 주소가 풀리지 않는다. Job 은 `grafana/k6:0.54.0`(arm64 있음) · CPU 1 · 1Gi, 시나리오는 ConfigMap, TLS 는 `tls-keystore` 의 공개 CA(`ca.crt`)만으로 검증. 같은 네임스페이스라 NetworkPolicy(k8s/95)도 연다 |
| **상한** | 도착률 ≤ `PROD_MAX_RATE`(기본 200 반복/초), SLO 가 깨지는 첫 계단에서 멈춘다(ceiling) |
| **시간** | 02:45 ~ 05:15 UTC(백업 03:00 · Mongo 04:00 · 원장 정리 04:40 ~)는 거절. 손님이 가장 적은 시간에 |
| **경보** | 측정 동안 Alertmanager 묵음(SLO · 탐침 · 5xx · p99 · 지연 · 회로 차단기)을 스스로 걸고 끝나면 푼다. 못 걸면 멈춘다(손으로 걸었으면 `SILENCED=1`) |
| **서버 지표** | 운영 Prometheus(노드 `localhost:9090`)에는 `environment` 라벨이 없다 — 선택자는 `job="spring-actuator"`(`PROM_MATCH` 로 바꿀 수 있다) |

```bash
# 운영 노드에서 — 저장소를 측정할 커밋으로 맞춘 뒤(git switch --detach <SHA>), kubectl 컨텍스트는 운영
PROD_READONLY=1 K6=ops/tools/k6-job.sh \
GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000 CLIENT_IPS=2000 \
PROM=http://localhost:9090 ALERTMANAGER=http://localhost:9093 \
CEILING_RATES=5,10,20,40,80,160 CEILING_HOLD=2m \
  ./ops/53-load-k6.sh ceiling browse
./ops/53-load-k6.sh report        # 결과: load-results/ceiling-browse-<시각>/ceiling.md
```

- 운영 클러스터(ConfigMap 의 `APP_PUBLIC_URL` 이 운영 주소)에서는 **이 모드로만** 돈다 — `PROD_READONLY=1` 이 없거나 위 조건 하나라도 어기면 k6 를 부르기 전에 멈춘다. 보통 회차(`RATE=` 하나)도 같은 조건이고 묵음을 건다.
- 데이터 규모 모드로 캐시 밖까지 보려면 `PRODUCTS=<운영 상품 수> PRODUCT_ID_OFFSET=<첫 id>`(운영은 데모 생성기의 200만 — id 범위를 먼저 확인) · `SPREAD=1`. 없으면 홈에 나온 상품만 읽어 대부분 캐시에서 나온다 — 그것도 "운영의 읽기 천장" 의 한 면이다.
- 해석: k6 Job 은 서버와 같은 노드의 CPU 1 개를 쓴다 — 천장은 그만큼 보수적이다(ceiling.md 의 서비스별 CPU 로 본다). 터널 · Cloudflare 시간은 빠진다(그것은 `site-probe` 가 본다).
- 시험: `LoadK6ScriptTest` — 운영에서 거절 8가지 · 묵음을 한 번 걸고 푼다 · 지표 선택자 · 묵음 실패 · `k6-job.sh`(판 고정 · 공개 CA 만 · 비루트 · 종료 코드 · 정리 · 비밀 거절). 변이 확인 5가지.

### 4-3. GC — 측정 배선(2026-11-15)

- **왜**: 문서에 GC 측정 계획이 없었다(docs/19 의 "GC 튜닝 — 지속 부하가 필요" 한 줄). 실습 포화 단계에서 게이트웨이 파드 하나가 GC 부담 12 ~ 17% 였다는 관측(docs/83)은 Grafana 에서 손으로 본 것이고, `ops/53` 에는 GC 지표가 하나도 없었다.
- **파드가 쓰는 GC**: 매니페스트의 CPU 한도는 1 코어 · 메모리 768Mi(catalog 1Gi)다. **JDK 17 은 코어가 2 미만이면 G1 대신 SerialGC 를 고른다**(같은 조건으로 확인 — 1 코어 · 768Mi → SerialGC · 힙 384MB, 1Gi → SerialGC · 512MB, 2 코어 → G1). `k8s-overlays/oci`(2 OCPU 용)는 `-XX:+UseSerialGC` 를 명시한다. SerialGC 는 한 스레드가 전부 멈추고 치우므로 GC 정지가 그대로 꼬리 지연에 더해진다. 운영이 어느 쪽인지는 배포 뒤 `count by (service, gc) (jvm_gc_pause_seconds_count)` 로 본다 — `gc` 가 `Copy` · `MarkSweepCompact` 면 Serial, `G1 …` 이면 G1.
- **지표**(Micrometer 가 이미 낸다 — 코드 변경 없음): `jvm_gc_overhead`(지난 5분 중 GC 정지 비율, 0 ~ 1) · `jvm_gc_pause_seconds_{count,sum,max}`(라벨 `gc` · `action` · `cause`) · `jvm_gc_memory_allocated_bytes_total`(할당) · `jvm_memory_usage_after_gc{area="heap",pool="long-lived"}`(GC 뒤 오래 사는 영역의 사용 비율).
- **`ops/53 ceiling`**: 서비스별 표에 **GC 종류 · GC 부담(최대) · GC 정지(최대 ms) · 파드당 할당 MB/s · GC 뒤 힙(최대)** 열, 막힌 곳 후보에 **GC 부담 ≥ `CEILING_GC_OVERHEAD`(0.10)** · **GC 뒤 힙 ≥ 90%**. GC 부담은 지난 5분 창이라 계단(유지 3분)이 짧으면 앞 계단의 몫이 섞인다 — 경계 계단은 `CEILING_HOLD=5m` 로 다시 잰다.
- **경보**(`jvm-health` 그룹): `JvmGcOverheadHigh`(서비스의 GC 부담 > 10% 가 10분) · `JvmHeapAfterGcHigh`(GC 뒤 힙 > 90% 가 15분 — 쓰는 중의 힙을 보는 `JvmHeapNearLimit` 와 달리 GC 직전의 쓰레기를 세지 않는다).
- **대시보드**: `ecommerce-msa SLO` 의 "JVM · GC" 줄 — GC 종류 표 · GC 부담 · GC 뒤 힙 · 정지 최대 · 파드당 할당 속도. 경보 표에 두 경보도.
- **GC 로그**(켜지 않는다 — 필요할 때 그 서비스만): `JAVA_OPTS` 에 `-Xlog:gc*:file=/var/log/jvm/gc.log:time,uptime,level,tags:filecount=3,filesize=10m` — `/var/log/jvm` 은 이미 emptyDir(B-97)이라 컨테이너가 다시 떠도 남는다. 꺼내기는 `kubectl -n ecommerce cp <파드>:/var/log/jvm/gc.log ./gc.log`.
- **시험**: `LoadK6ScriptTest` +2(GC 열 · 후보 — Copy · MarkSweepCompact 를 Serial 로, 할당 ÷ 파드 · 문턱 설정과 검사), promtool `observability/tests/jvm-rules.test.yml`(GC 부담 10분 전은 조용 · 지나면 울림 · 잠깐 튄 GC 는 조용 · GC 뒤 힙 15분 · 기존 `JvmHeapNearLimit` 도), `SloRulesTest` 가 `jvm-health` 의 모든 경보가 promtool 시험에 있는지 본다. 변이 확인: GC 후보 · 종류 매핑 · 문턱 검사 · 문턱 무시 · GC 뒤 힙 후보 제거 → `LoadK6ScriptTest` 실패, 경보 문턱 0.2 · `for` 1분 · GC 뒤 힙 0.99 → promtool 실패, 경보 이름 바꿈 → `SloRulesTest` 실패.
- **다음**(로드맵): ① 배포 뒤 운영의 GC 종류 · 힙 · 평시 GC 부담을 이 절에 적는다 → ② 실습 천장(§4-1)에서 계단마다 GC 열로 "CPU 냐 GC 냐" 를 가른다 → ③ 천장의 80% 고정 부하로 게이트웨이 · catalog 의 Serial(1 코어) · Parallel(1 코어) · G1(2 코어) · 힙 50/60/70% 를 견준다(p99 · 파드 CPU 당 처리량 · GC 부담 · 정지 최대, 할당이 많은 곳은 `ops/58` 의 할당 모드) — 게이트웨이 한 파드만 튀던 GC 부담(docs/83)도 여기서 → ④ JDK 21 의 Generational ZGC 는 jdk21-build 브랜치를 합칠 때.
- **도구**(2026-11-17): 로드맵 ① 은 `ops/60-jvm-facts.sh`(파드마다 JVM 이 고른 GC · 힙 · 스레드), ③ 의 설정 변경은 `./ops/53-load-k6.sh jvm load <서비스…> gc=… heap=… cpu=… gclog=1` → `jvm default`(원래 값을 Deployment 주석에 두고 되돌린다 — 손으로 `kubectl set env` 하지 않는다). 시나리오 · 판정은 [docs/92](92-jvm-measurement-scenarios.ko.md) §4-2 X-2 ~ X-5.
- **운영 GC 종류 — 실측 끝(2026-11-19, `64b7c7a38cb2` 배포 뒤)**: `count by (service, gc) (jvm_gc_pause_seconds_count)` 가
  모든 서비스에서 **`Copy`** 입니다 — 즉 **SerialGC**(`Copy` + `MarkSweepCompact` 가 Serial 의 두 수집기 이름). 1 코어 ·
  768Mi 파드에서 JVM 이 Serial 을 고른다는 §4-3 의 전제가 운영에서 확인됐습니다. 디스크는 `/` 75%(25G 여유) — 예산 창을
  30일로 늘리는 판단(§2-4)의 근거 값입니다. 다음은 `ops/61-gc-baseline.sh` 로 며칠 평균 · 최대를 받아 이 표를 채우는 것.
- **운영 기준값 — 로드맵 ①(2026-11-17, 도구 준비 · 값은 운영 노드에서 실행한 뒤)**: 한 번 찍은 `jvm_gc_overhead` 는 "지난 5분" 이라 평시가 아니다 — 며칠의 평균 · 최대를 본다. `ops/61-gc-baseline.sh` 는 Prometheus 를 **읽기만** 하는 도구(파드 · 클러스터에 아무것도 하지 않는다)라 운영 노드에서 그대로 돈다:

  ```bash
  PROM=http://localhost:9090 ./ops/61-gc-baseline.sh
  ```

  창은 기본 7일(`WINDOW=24h` 등, 보존 15일이라 14d 까지), 선택자는 `MATCH`(기본 `job="spring-actuator"` — ops/53 의 `PROM_MATCH` 와 같다). 결과 `~/.ecommerce-msa/gc-baseline/<시각>/gc-baseline.md`(표) · `raw/<열>.json`(응답 그대로). 열: GC 종류(파드마다 다르면 '섞임') · 최대 힙 · GC 부담 평균 / 최대 · GC 정지 최대 · 파드당 GC 횟수/분 · 파드당 할당 MB/s · 요청당 할당 KB · GC 뒤 힙 최대, '눈여겨볼 것' 에 GC 부담 최대 ≥ 10%(경보 문턱) · GC 뒤 힙 ≥ 90% · 정지 ≥ 500ms. GC 종류는 `ALLOW_PROD=1 ./ops/60-jvm-facts.sh`(docs/92 F-4)의 사실 표와 같아야 한다. 시험 `GcBaselineScriptTest`(+4 — 표 계산 · 섞임 · 창과 선택자 · 입력 검사 · 실패 종료; 변이 확인: 파드 나눗셈 · Serial 매핑 · 창 상한 · 선택자 검사 · 전부 실패 종료 · 문턱).

  | 날짜 · 창 · 운영 커밋 | 서비스 | 파드 | GC | 최대 힙 | GC 부담 평균 / 최대 | 정지 최대 ms | 파드당 할당 MB/s | 요청당 할당 KB | GC 뒤 힙 최대 | 메모 |
  |---|---|---:|---|---:|---:|---:|---:|---:|---:|---|
  | — | (실행하면 `gc-baseline.md` 의 줄을 옮긴다) | | | | | | | | | |

---

## 5. 적용 · 확인

- **이미지**: 버킷 · 컨슈머 지표는 common 이라 다음 배포의 모든 백엔드 이미지에 들어갑니다(동작 변화 없음 — 지표만 늘어난다. 버킷은 `http.server.requests` 시계열마다 둘). 게이트웨이 라우트 타이머(§2-7)는 gateway 이미지 — 라우트 × 상태 코드 × 메서드마다 시계열 여섯(버킷 넷 · count · sum).
- **대시보드**(§2-8): Grafana 의 파일 프로비저닝은 폴더를 주기적으로 다시 읽으므로(기본 10초) 이 커밋 이후로 switch 하면 나타난다 — 재시작은 필요 없다. 보이지 않으면 `docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml restart grafana`.
- **관측 스택**(운영 노드, 두 파일): `docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d blackbox-exporter prometheus` — 탐침 컨테이너가 새로 뜨고 Prometheus 가 새 규칙 · 작업을 읽습니다.
- **확인**(Prometheus):
  - `probe_success{job="site-probe"}` 두 줄이 1 — 0 이면 `probe_http_status_code` 로 이유(403 이면 Cloudflare 봇 차단, §2-6)
  - 배포 뒤 `count(http_server_requests_seconds_bucket{le="0.3"})` > 0
  - `slo:sli_error:ratio_rate1h` 에 SLO 넷(손님이 없으면 서비스 쪽 지연 SLI 는 비어 있을 수 있다)
  - 15분 뒤 `slo:budget_used:ratio14d`(처음에는 데이터가 짧아 크게 흔들린다 — 14일이 쌓이기 전 절반 경보는 요청 하한이 막는다)
  - `count by (service) (kafka_consumer_fetch_manager_records_lag_max)` 에 Kafka 를 쓰는 서비스
  - 배포 뒤 `count by (routeId) (spring_cloud_gateway_requests_seconds_bucket{le="2.0"})` 에 라우트들 · `slo:sli_error:ratio_rate1h{slo="gateway"}`
  - GC(§4-3): `count by (service, gc) (jvm_gc_pause_seconds_count)`(Serial 인지 G1 인지) · `max by (service) (jvm_memory_max_bytes{area="heap"})` · `max by (service) (jvm_gc_overhead)` 를 §4-3 에 적는다

---

## 6. 남은 것

1. **천장 측정** — 실습 클러스터에서 `ceiling browse` · `ceiling order` — 2026-11-24 첫 결과(§4-1-1). 남은 것: 메모리 2666 으로 기준 회차 하나 다시 · order 는 catalog CPU 다음 계단(cart → catalog 호출 줄이기 뒤). 운영의 읽기 천장은 §4-2(준비 끝 — 운영 노드에서 실행). 그 표가 docs/89 단계 2 · 3 · 4 의 크기를 정한다.
2. **노드 밖 감시** — 노드가 통째로 죽으면 지금의 경보는 아무것도 울리지 않는다(§2-6). Cloudflare Health Checks 나 외부 가동 감시 서비스 하나를 두는 것은 계정 · 비용 판단이라 아직 하지 않았다.
3. **예산 창 30일** — 보존을 31일로 올릴지(디스크 확인 뒤, §2-4).
4. **목표 값으로 올리기** — docs/89 단계 1 · 2 를 마치면 `slo:objective:availability` 를 주석의 목표로.
5. ~~**대시보드**~~ — 끝(2026-11-15, §2-8). 게이트웨이 SLI 도(§2-7).
6. **앞단 캐시 규칙 켜기** — 서버 표시는 끝(§2-9). 배포 뒤 Cloudflare 규칙을 켜고 `cf-cache-status: HIT` 를 본다(docs/85 §9-4).
7. **GC** — 측정 배선은 끝(§4-3). 운영의 GC 종류 기록(`ops/61` 준비 끝 — 운영 노드에서 실행) → 천장 표의 GC 열 → GC 비교 실험(§4-3 '다음').
