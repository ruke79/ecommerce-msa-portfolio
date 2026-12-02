# ecommerce-msa

[日本語](README.md) | **한국어**

Spring Cloud 기반 마이크로서비스 이커머스입니다. **실제로 운영 중인** 사이트이고, 기능을 만든 기록보다
**깨진 것을 어떻게 찾았고, 왜 그렇게 고쳤고, 어떻게 다시 깨지지 않게 했는지**를 남기는 데 무게를 뒀습니다.

🌐 **운영 사이트** — https://www.ysyproject.com (OCI Ampere arm64 · k3s · Cloudflare Tunnel)

---

## 왜 만들었나

클라우드 기술로 **상용화 가능한 수준의 웹 서비스**를 만든다.
그 과정을 기록으로 남겨 개발자로서 성장한다. 이것이 시작한 동기입니다.

확인하고 싶었던 것이 하나 더 있습니다.
**AI 코딩과, 지금까지의 개발 경험에서 오는 판단을 함께 썼을 때
개발 속도와 비용이 어떻게 달라지는가**입니다.
생성된 것을 그대로 쓰지 않고, 무엇을 받아들이고 무엇을 버릴지는 제가 정합니다.
그 방식을 실제로 운영까지 끌고 가는 규모에서 시험해 보고 싶었습니다.

"만들 수 있다"와 "운영할 수 있다"는 다르다고 생각합니다.
그래서 만드는 데서 멈추지 않고, **운영에 올리고, 깨지고, 고치고, 다시 올리는 데까지**
혼자 합니다.

기록을 무겁게 보는 것은 게임업계에 있던 때부터 몸에 밴 습관입니다.
온라인게임 클라이언트 개발에서는 무엇을 어떻게 바꿔서 렌더링이 얼마나 빨라졌는지를
숫자로 남기지 않으면 다음 판단을 할 수 없습니다.
보는 대상이 GPU 에서 DB 로 바뀌어도 방식은 같습니다.

그 뒤 한국의 공공기관에서 11년간 사양서가 남아 있지 않은 시스템의 소스를 읽어내는 쪽에 있었습니다.
넘겨받는 쪽에서 보면 남아 있어야 하는 것은 기능 목록이 아니라
**왜 그렇게 고쳤는가** 쪽입니다.
**그 11년 동안에도 엔지니어로서의 시각은 바뀌지 않았습니다.**

### 진행 방식

```
만든다  →  깨진 것을 찾는다  →  원인을 짚는다  →  고친다
              (리뷰 · 부하시험 · 장애주입)                  ↓
                                            되돌리면 실패하는 시험을 붙인다
                                                        ↓
기록에 남긴다  ←  측정한다  ←  운영에 올린다  ←──────────┘
```

- **"고쳤다"고 하기 전에 되돌려서 실패하는지 확인합니다.** 고친 줄 알았던 수정이
  실은 아무것도 바꾸지 않았던 적이 여러 번 있습니다
- **측정하지 않은 것은 "미검증"이라고 적습니다.** 추측과 측정 결과를 같은 문체로 쓰지 않습니다
- **측정 자체를 의심합니다.** 제 계측을 100배 잘못 읽은 일, CI와 시간이 겹친 측정을
  무효로 하고 다시 잰 일이 기록에 남아 있습니다

측정한 것과, 측정 방법을 틀렸던 것은 기사로 공개하고 있습니다
（[Zenn](https://zenn.dev/ruke79)）。

---

## 한눈에 보기

| | |
|---|---|
| 구성 | Spring Boot 애플리케이션 **13개**(도메인 10 + 게이트웨이·Eureka·Config) + React 18 SPA |
| 운영 | k3s 세 노드 — OCI Ampere(arm64 · 서버 · 상태 전부) · 같은 VCN 의 데이터 노드(PostgreSQL 스탠바이) · 집 원격 노드(frontend 만, k3s 내장 WireGuard) · **인바운드 포트 0개**(Cloudflare Tunnel) · 서비스 간 **mTLS**(서비스별 인증서, cert-manager 자동 갱신) |
| 보안 | 서비스 간 mTLS · 신원 헤더 enforce · **액세스 토큰 즉시 폐기**(로그아웃 · 비밀번호 변경 뒤 바로 401) · 2단계 인증(TOTP · SMS)과 복구 코드 · actuator 는 **관리 포트로 분리** · 나가는 연결 NetworkPolicy · 운영 Secret 은 **SOPS 암호문**으로 저장소에 |
| 관측 | **SLO 다섯**(가용성 · 지연)과 14일 오류 예산 경보 · 사이트 바깥 탐침 · 추적에서 뽑은 RED 대시보드 · GC · 컨슈머 지연 지표 |
| 테스트 | 백엔드 **3,026개** · 프론트엔드 **1,151개** · 설정 가드레일 **B-1 ~ B-73 · B-75 · B-76 · B-77 · B-78 · B-80 ~ B-108 · B-110 ~ B-121**(되돌려서 실패하는지 확인한 회귀 가드) |
| 배포 | GitHub Actions — 커밋 SHA 태그 이미지를 **한 번만** 빌드(amd64·arm64) → 통합·인수 테스트 → **승인** → 운영 노드 러너가 배포, 스모크 실패 시 **자동 롤백** |
| 결제 | PayPal · Stripe · 포트원 V1/V2 · 무통장입금 · 가상계좌, 부분 환불 |
| 다국어 | 한국어 · 일본어(화면 문구 1,091곳, 서버 응답 문구 약 290개) |
| 문서 | 설계·장애 분석 **93편**([docs/](docs/README.ko.md)) · 설계 명세 **4편**(유스케이스 · 클래스 · 업무 프로세스 · 시퀀스/상태 — [docs/design/](docs/design/01-use-cases.ko.md)) · 운영 스크립트 **58개**([ops/](ops/README.ko.md)) |

---

## 아키텍처

```mermaid
flowchart TB
    B["Browser"] -->|HTTPS| CF["Cloudflare Tunnel<br/>인바운드 포트 0"]
    CF --> FE["React 18 SPA<br/>(nginx)"]
    CF --> GW["API Gateway<br/>JWT 검증 · 신원 헤더 재작성 · Rate Limit · Circuit Breaker"]

    subgraph Platform[" "]
        EUREKA["Eureka"]
        CONFIG["Config Server"]
    end

    subgraph Services["도메인 서비스 — 서로 mTLS (서비스별 인증서 · 경로별 허용 목록)"]
        USER["user<br/>인증 · 2FA · 리뷰"]
        CATALOG["catalog<br/>상품 · 검색 · 재고 예약"]
        CART["cart"]
        ORDER["order<br/>사가 오케스트레이터 · 환불"]
        PAY["pay"]
        COUPON["coupon"]
        CHAT["chat<br/>STOMP · 고객센터"]
        NOTI["notification<br/>SMS · 메일"]
        DELIVERY["delivery<br/>배송 추적"]
        PROJ["saga-projection<br/>Kafka Streams"]
    end

    GW --> USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY & PROJ

    KAFKA{{"Kafka<br/>Transactional Outbox · DLT"}}
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY <--> KAFKA
    KAFKA --> PROJ

    PG[("PostgreSQL<br/>서비스별 DB · Flyway")]
    ES[("Elasticsearch<br/>nori")]
    MONGO[("MongoDB")]
    REDIS[("Redis")]
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY --> PG
    CATALOG --> ES
    CHAT --> MONGO
    GW & USER & CATALOG & CART --> REDIS

    ORDER -->|"결제 확인 · 환불"| PSP["PayPal · Stripe · 포트원"]
    DELIVERY --> CARRIER["택배사 API"]
    NOTI --> SMTP["SMS · SMTP"]
```

- **동기 조회는 OpenFeign, 상태 변경은 Kafka.** 여러 서비스에 걸친 결제는 order 가 사가로 조율하고,
  이벤트는 Transactional Outbox(`FOR UPDATE SKIP LOCKED` + 커밋 직후 릴레이)로 "DB 에는 썼는데 이벤트는 없다"를 막습니다.
- **신원은 게이트웨이가 검증한 토큰에서만.** 클라이언트가 보낸 `User-Id` 같은 헤더는 지우고 다시 씁니다.
  요청 본문의 id·email 은 신원으로 쓰지 않습니다.
- **관측** — OpenTelemetry(OTLP → OTel Collector → Jaeger · span_metrics) · Prometheus · Grafana · Alertmanager · Loki. OpenTelemetry 데모와 같은 구성으로, 로그의 traceId · 지연 그래프의 점(exemplar)에서 추적으로, 추적에서 로그 · RED 지표로 왕복합니다. 추적에 실리는 자격 증명(URL 쿼리 · JWT · 이메일)은 저장 전에 Collector 가 지웁니다([docs/63](docs/63-opentelemetry.ko.md)).

---

## 관측 — 추적에서 뽑은 RED 대시보드

![Grafana — ecommerce-msa Tracing RED(span_metrics)](docs/images/tracing-red-dashboard.webp)

실습 클러스터에 장시간 부하(초당 ~210 요청, 2026-10-22)를 건 6시간입니다. 서비스마다 지표를 따로 심지 않고 **추적 스팬에서
요청률 · 오류율 · 지연(RED)을 뽑습니다** — OpenTelemetry Collector 의 spanmetrics → Prometheus([docs/63](docs/63-opentelemetry.ko.md)).

- **요청률** — 게이트웨이 · catalog 가 초당 211 로 평평하고, 쓰기 서비스(주문 · 결제 · 쿠폰 …)는 초당 0.5 안팎입니다
- **오류율** — 서버 스팬 기준 최대 0.03%(시작 직후의 데움), 그 뒤로는 0 근처입니다
- **p95 지연** — 점(exemplar)을 누르면 그 요청의 추적이 Jaeger 에서 열립니다. 오류 · 느린 추적 · 돈이 오간 추적은 모두 남깁니다(꼬리 샘플링)
- **Kafka 발행 · 소비** — 같은 화면에서 이벤트 흐름까지 봅니다

---

## 핵심 사례 — 문제 → 원인 → 해결 → 검증

### 1. 💳 로그인만 하면 결제 없이 주문이 완료됐다

- **원인:** 서버가 브라우저의 "결제했다"를 그대로 믿었습니다.
- **해결:** 결제사 API 를 서버에서 다시 조회하고, **DB 에 저장된 금액**과 통화를 대조합니다. 결제 id 는 유니크 제약으로 재사용을 막았습니다. 설정이 비면 결제를 거부합니다(fail closed).
- **확장:** 결제수단을 포트 하나로 뽑아 PayPal · Stripe · 포트원 V1/V2 · 무통장 · 가상계좌를 붙였습니다. 부분 환불은 결제사의 잔액 대조(`checksum` / `currentCancellableAmount`)로 **같은 환불이 두 번 나가지 않게** 했습니다.
- **검증:** Stripe 는 운영에서 결제와 환불까지 확인했습니다.
- → [docs/35](docs/35-payment-verification.ko.md) · [docs/49](docs/49-payment-providers.ko.md)

### 2. 📦 마지막 1개를 두 사람이 결제했다

- **원인:** 결제에서 차감까지 사이에 재고를 붙드는 것이 없었습니다.
- **예방:** 주문을 만들 때 30분간 재고를 예약합니다.
  - 전부 잡거나 하나도 잡지 않습니다. SKU 를 정렬해서 잠가 교착을 피합니다.
  - 결제 차감과 **같은 트랜잭션에서** 확정합니다.
  - 무통장입금은 입금 기한까지 예약을 연장합니다.
- **보상:** 그래도 모자라면 부족분만큼 자동으로 부분 환불하고 경보를 보냅니다. 무통장입금은 수동 환불로 넘깁니다.
- → [docs/59](docs/59-stock-reservation.ko.md) · [docs/53](docs/53-restock-and-sold-out.ko.md)

### 3. 🔁 레플리카를 2개로 늘리자 이벤트가 100% 중복 발행됐다

- **원인:** 아웃박스 폴러가 레플리카마다 같은 행을 읽었습니다. 동시 트랜잭션 테스트로 재현했습니다.
- **해결:** `FOR UPDATE SKIP LOCKED` 로 행을 선점하게 했습니다.
- **이어서 발견한 것:** 결제 뒤 `PAID` 가 되기까지 약 12초가 걸렸습니다. 사가가 느린 게 아니라 **10초짜리 폴러를 두 번** 건너고 있었습니다.
  - 폴링 간격을 줄이는 대신 커밋 직후 릴레이를 한 번 돌리고, 폴러는 안전망으로 남겼습니다.
- → [docs/21](docs/21-horizontal-scaling.ko.md) · [docs/56](docs/56-saga-latency.ko.md)

### 4. 🧯 새로 클론하면 서비스가 하나도 뜨지 않았다(0 / 8)

- **원인:** 컴파일도 리뷰도 통과하는데 실행하면 죽는 결함이 29건 있었습니다.
  - MySQL Dialect 로 PostgreSQL DDL 을 만들고 있었습니다.
  - 원저자 PC 경로(`file:E:/…`)가 하드코딩돼 있었습니다.
  - 파티션 키 시간대가 `Asia/Seoul` 로 고정돼 있었습니다.
- **해결:** 전부 고치고 **설정 가드레일 테스트**를 만들었습니다. 지금 B-121 까지 있고, 모두 되돌려서 실패하는지 확인했습니다.
- **가장 흔한 결함은 "설정된 것처럼 보이는 미설정"이었습니다.**
  - Feign 타임아웃이 Spring Cloud 4 에서 바뀐 접두사 때문에 **적용되지 않아** 기본값(연결 10초 · 읽기 60초)으로 돌고 있었습니다.
  - 경보 수신자가 플레이스홀더라 경보가 어디로도 가지 않았습니다.
- → [docs/14](docs/14-boot-test-findings.ko.md) · [docs/37](docs/37-transaction-boundary-audit.ko.md) · [docs/22](docs/22-alerting-and-backup-automation.ko.md)

### 5. 🔒 4개 서비스의 IDOR, 헤더 위조, git 이력에 남은 자격증명

- **원인:** 클라이언트가 고를 수 있는 값을 신원·금액·레이트리밋 키로 쓰고 있었습니다. IDOR, 무료 주문, 제한 우회가 모두 이 한 뿌리였습니다.
- **해결:**
  - 판정을 한 곳에 모으고, "남의 것을 요청하면 거절"을 테스트로 고정했습니다.
  - git 이력에 남은 자격증명은 이력을 지우는 것으로 끝나지 않습니다. **폐기한 뒤 실제로 로그인해서 통하지 않는지** 확인했습니다.
  - 서비스 간 호출은 **서비스별 인증서(CN = 서비스 이름)** 로 판정합니다. 관찰 모드로 먼저 돌린 뒤 강제 모드로 바꿨습니다. "어느 서비스가 어느 내부 경로를 부를 수 있는가" 를 정한 경로별 허용 목록과 신원 헤더도 관찰 모드에서 위반 0 을 확인한 뒤 강제로 올렸습니다(2026-10-26).
  - NetworkPolicy 는 들어오는 연결 기본 거부, 나가는 연결은 서비스마다 필요한 곳만 엽니다(2026-11-23 운영 적용).
- → [docs/27](docs/27-security-review.ko.md) · [docs/30](docs/30-git-history-secret-exposure.ko.md) · [docs/54](docs/54-improvements-vs-practice.ko.md)

### 6. 🚚 테스트한 바이너리와 배포한 바이너리가 달랐다

- **원인:** 테스트용과 배포용으로 이미지를 따로 빌드하고 있었습니다.
- **해결:** 커밋 스테이지에서 **한 번만** 빌드하고, 그 이미지로 통합·인수 테스트까지 돌립니다.
  - 태그는 커밋 SHA 입니다.
  - 배포는 스크립트 하나(`ops/28-deploy.sh`)이고 환경은 인자로 받습니다. 사람이 배포하든 CI 가 배포하든 같은 경로입니다.
  - 되돌릴 수 없는 마이그레이션이 끼어 있으면 롤백을 거부합니다.
  - 스키마 변경은 expand-contract 로 여러 릴리스에 나눠 무중단으로 넣습니다.
- → [docs/36](docs/36-deployment-pipeline.ko.md) · [docs/55](docs/55-zero-downtime-migrations.ko.md)

### 7. 🧪 목(mock) 테스트는 통과했는데 운영에서 깨졌다

- **증상:**
  - 장바구니에 담아도 저장되지 않았습니다. `merge` 에는 PERSIST cascade 가 적용되지 않습니다.
  - 리뷰는 저장되는데 읽을 수 없었습니다. 엔티티에 기본 생성자가 없었습니다.
  - 좋아요가 1 에서 0 으로 돌아갔습니다. JS 가 19자리 TSID 의 끝자리를 반올림해 없는 id 로 요청하고 있었습니다.
- **해결:** 요청마다 트랜잭션을 따로 여는 **실제 JPA 테스트**를 추가하고, 기본 생성자는 가드(B-69)로, 브라우저로 나가는 id 는 문자열 직렬화로 고정했습니다.
- → [docs/61](docs/61-adding-a-service.ko.md) §1

---

## 서비스 구성

| 서비스 | 역할 | 저장소 |
|---|---|---|
| gateway-server | JWT 검증, **로그인 해제된 토큰 즉시 거절**, 신원 헤더 재작성, 레이트리밋, 서킷 브레이커, 내부 엔드포인트(actuator·API 명세) 차단 | Redis |
| user-service | 가입(메일 인증), 로그인(계정 잠금 · 2FA(TOTP · SMS) · 복구 코드 · 리프레시 토큰 회전 · 다중 로그인 감지 · 유출 비밀번호 권고), 리뷰 | PostgreSQL · Redis |
| catalog-service | 상품, 검색(nori 형태소 분석), 재고 예약, 재입고 알림 | PostgreSQL · Elasticsearch · Redis |
| cart-service | 서버 기준 장바구니(기기 간 동기화) | PostgreSQL · Redis |
| order-service | 주문, **사가 오케스트레이터**, 결제 확인, 환불·반품, 구매 확정 | PostgreSQL |
| pay-service | 결제 기록, 아웃박스 | PostgreSQL |
| coupon-service | 쿠폰 발급, 견적, 사용 | PostgreSQL |
| chat-service | 친구 채팅, 고객센터 상담(STOMP) | PostgreSQL · MongoDB |
| notification-service | SMS(한국·일본 번호 · 2단계 인증 코드), 트랜잭션 메일, 알림 | PostgreSQL |
| delivery-service | 분할 배송, 국제 배송(통관), 택배사 어댑터, 상태별 폴링 | PostgreSQL |
| saga-projection | 사가 이벤트를 Kafka Streams 로 모아 주문 진행 상황 조회 | Kafka Streams 상태 저장소 |
| autocomplete-service | 검색어 자동완성 — Trie(전용 Redis) · ES(completion) 두 엔진을 플래그로 비교, 사전은 catalog(ESCI 검색어 · 카탈로그 낱말 · 검색 기록 후보) | 전용 Redis · Elasticsearch(파생물만) |
| eureka-server · config-server | 서비스 디스커버리 · 설정 | — |

---

## 기능 — EC 사이트로서 무엇을 할 수 있나

| 영역 | 할 수 있는 것 |
|---|---|
| **찾기** | 카테고리 · 하위 카테고리 계층 · 좁히기(가격대 · 색 · 사이즈 · 브랜드 · 스타일) · 형태소 분석 이름 검색(nori) · 기획전 · 재입고 알림 · 리뷰와 평점 · 찜 |
| **장바구니** | 서버 기준이라 기기가 바뀌어도 같은 내용. 체크아웃 시점에 **가격과 재고를 다시 가져오므로**, 담을 때의 값으로 결제되지 않습니다 |
| **주문** | Saga 오케스트레이션으로 재고 예약 · 쿠폰 · 결제 · 배송을 조율하고, 실패하면 보상. **멱등 키**로 이중 주문을 막고, **주문당 결제창은 하나**(다른 탭에서 다시 열어도 이중 결제가 되지 않습니다) · 쿠폰은 결제를 시작한 주문이 배타적으로 잡습니다 |
| **결제** | PayPal · Stripe · PortOne V1/V2 · 무통장 입금 · 가상계좌. 부분 환불 · 반품 · 구매 확정. 이중 결제는 거절한 뒤 **경보**를 냅니다(돈은 사람이 확인하고 되돌립니다) |
| **배송** | 분할 배송(상자별 상태) · 국제 배송(통관) · 택배사 어댑터 · 상태별 폴링 · **품절 일부 취소**(있는 것만 보내고 나머지는 환불) |
| **회원** | 메일 인증 · 소셜 로그인 · 2단계 인증(TOTP · SMS) · 복구 코드 · 패스키(WebAuthn) · 다중 로그인 감지 · 유출 비밀번호 변경 권고 · **로그아웃한 순간부터 액세스 토큰이 401** |
| **접객** | 친구 채팅과 1:1 상담(STOMP). 파드를 늘려도 모두에게 닿도록 Redis 로 전달합니다 |
| **관리** | 상품 일괄 등록(CSV + 이미지, 중간에 실패해도 멈추지 않고 계속) · 배너 · 기획전 · 주문과 환불 관리 · 재고 |
| **다국어** | 한국어 · 일본어. 화면 문구뿐 아니라 서버 응답까지. 일본어 입력은 NFKC 로 정규화합니다(검색 · 메일 · 전화번호) |

---

## 기술 스택

- **Back End** — Java 21(Temurin 21.0.13 — 2026-11-28 17 에서, docs/75) · Spring Boot 3.5 · Spring Cloud 2025.0(Gateway · OpenFeign · Eureka · Config) ·
  Spring Security · Spring Batch · Kafka · Kafka Streams · PostgreSQL · Flyway · Elasticsearch(nori) ·
  MongoDB · Redis(Redisson) · Testcontainers
- **Front End** — React 18 · React Query v5 · Redux Toolkit · Tailwind CSS · Material UI · Webpack 5 ·
  Jest + Testing Library
- **Infra** — k3s · kustomize · cert-manager · Cloudflare Tunnel · GitHub Actions · GHCR(amd64 · arm64) ·
  OpenTelemetry(Collector · Jaeger) · Prometheus · Grafana · Alertmanager · Loki · blackbox-exporter ·
  NetworkPolicy(들어오는 · 나가는 연결) · SOPS + age · k6

---

## 테스트와 품질 장치

- **백엔드 3,026개** — 단위 테스트와 실제 JPA 테스트(H2)입니다. CI 통합 단계에서는 Testcontainers(PostgreSQL · Kafka · Redis 등)와 사가 E2E 가 더 돕니다.
- **프론트엔드 1,151개** — 화면 동작 테스트 외에 코드 구조를 검사하는 가드가 있습니다.
  - 화면에 박힌 문구가 없는지(구문 트리로 찾습니다)
  - import 경로가 webpack 과 jest 에서 같게 풀리는지
- **설정 가드레일(B-1 ~ B-73 · B-75 · B-76 · B-77 · B-78 · B-80 ~ B-108 · B-110 ~ B-121)** — 설정 파일과 코드를 읽어 "실행해야 드러나는 결함"을 빌드에서 잡습니다. 예:
  - 되돌릴 수 없는 마이그레이션인데 `ROLLBACK-UNSAFE` 선언이 없는 것
  - Feign 이 부르는 내부 경로가 mTLS 허용 규칙에 없는 것
  - 인증서 갱신 뒤 서비스를 재시작하게 하는 주석이 빠진 것
  - 바깥이 필요 없는 서비스의 코드에 바깥 주소가 생긴 것 · 어느 나가는 연결 정책에도 들지 않는 파드(B-117)
  - 커밋된 Secret 암호문에 평문 값이 섞인 것(B-118) · actuator 가 앱 포트로 열린 것(B-119)
- **SLO 규칙 시험** — 경보 · 기록 규칙을 promtool 로 시험하고, 히스토그램 경계와 규칙의 `le` 가 어긋나지 않는지 가드가 봅니다.
- **CI 비밀 스캔** — 넣었다가 지운 비밀까지 커밋 범위 단위로 찾습니다.

---

## 보안 점검 — 외부 공격자 관점 5개 영역

공개 경로는 Cloudflare 터널 → 게이트웨이(ClusterIP) 하나뿐입니다. 그 입구에서 악용할 수 있는 길을 5개 영역으로 나눠 코드와 설정을 점검했습니다. **외부에서 악용할 수 있는 치명적 · 고위험 경로는 없었습니다.** 영역별 주요 방어는 다음과 같습니다.

- **① 엣지(게이트웨이)** — JWT 는 서명을 실제로 검증하고(`alg=none` · HS/RS 혼동 거부), 액세스 토큰이 아닌 것(리프레시)을 Bearer 로 받지 않습니다. 클라이언트가 보낸 `User-*` 위조 헤더는 두 번 제거한 뒤 검증된 값만 쓰고, `/internal/` · actuator · swagger 는 외부에서 닿지 않습니다(관리 포트 9180 · 라우트 필터). CORS 는 와일드카드 없음, 레이트리밋 키는 위조할 수 없습니다.
- **② 인가 · IDOR** — 신원은 본문의 id · email 이 아니라 게이트웨이의 `User-Id` 뿐, 남의 자원은 403 이 아니라 404, 관리자 판정은 **디코딩된 경로**(`%61dmin` · `;x=1` 우회는 닫힘). 리프레시 토큰의 액세스 유용 · 역할 클레임 위조는 막고, 역할은 DB 에서 읽습니다.
- **③ 인젝션 · 역직렬화 · SSRF** — SQL 은 모두 바인딩(QueryDSL · 이름 붙은 파라미터, 문자열 연결 0), Kafka JSON 은 신뢰 패키지 허용 목록(`*` 금지 · 가드 B-115), 나가는 연결 대상은 모두 고정 설정이라 본문에서 온 URL 이 없습니다. 링크 · 이미지 URL 은 스킴 검증(`javascript:` · 내부 호스트 거부). SpEL · 템플릿 인젝션 경로 없음.
- **④ 비밀 정보 · 인프라 노출** — Secret 은 SOPS + age 암호문이 원본(평문 비커밋), 외부 입구는 ClusterIP 하나뿐이고 `LoadBalancer` · `NodePort` · `hostPort` 는 가드(B-85)로 금지, JVM 옵션에 비밀을 싣지 않고(stderr 노출 없음), 서비스 간은 mTLS. config-server 는 비밀번호 없이는 설정 · 복호 API 를 거절합니다.
- **⑤ 결제 · Webhook** — 금액 · 할인 · 배송비는 서버가 자기 DB 로 산출하고 본문의 금액 · 가격은 읽지 않습니다. Webhook 은 HMAC 서명을 **상수 시간 비교**하고(Stripe · PortOne V2), 확인 때 프로바이더에 다시 조회해 금액 · 통화 · 소유자 · 주문 일치를 검증하며, 쿠폰은 비관 잠금으로 이중 사용을 막습니다.

점검에서 남은 것은 모두 **가벼운 견고화 항목**(클러스터 내부에 한정된 알려진 논점 · 관측 스택의 앱 계층 인증 · Webhook 재전송 중복 제거 등)으로, 외부에서 악용할 수 있는 것은 아닙니다. 코드 주석에 방어와 그 경위를 한국어 · 일본어로 남겼습니다([docs/27](docs/27-security-review.ko.md) · [docs/57](docs/57-remaining-priorities.ko.md)).

---

## 정직하게 — 아직 부족한 것

- **상태는 아직 노드 한 대에 있습니다.** 컨트롤 플레인 · PostgreSQL primary · Kafka · Redis 가 모두 Ampere 한 대입니다. 2026-11-23 같은 VCN 의 데이터 노드에 PostgreSQL 스탠바이를 붙여 RPO 를 24시간에서 수 초로 줄였지만, 승격은 손으로 합니다. Ampere 가 죽으면 승격할 때까지 쓰기가 멈추고 Kafka · Redis 는 함께 멈춥니다. 집 원격 노드는 frontend 만 받습니다. 비용 때문에 내린 결정입니다([docs/23](docs/23-infrastructure-decision.ko.md) · `k8s/91`).
- **백업은 매일 돌지만 PITR 은 아직입니다.** PostgreSQL · MongoDB 백업 CronJob 이 매일, 복원 훈련이 매주 돌고, 노드 밖 사본은 다른 기계가 매일 받아 갑니다(30일). 구글 드라이브 주 1회 사본(age 암호화)은 도구만 있고 첫 설정이 남았습니다. PITR(WAL 아카이빙)과 오브젝트 스토리지 보관은 아직입니다([docs/22 §2](docs/22-alerting-and-backup-automation.ko.md) · [docs/15](docs/15-backup-and-dr.ko.md)).
- **포트원은 결제창까지 가지 못했습니다.** Stripe · PayPal(샌드박스) · 무통장은 운영에서 한 바퀴 확인했습니다. 포트원(KG이니시스 일본결제)은 이니시스 테스트 서버에 연결되지 않아(IP 허용 목록 — 문의 중) 체크아웃에서 숨겨 두었습니다([docs/49 §6](docs/49-payment-providers.ko.md)). 실제 API 응답을 열어 보다 `customData` 가 두 번 감싸이는 결함을 찾아 고쳤습니다. fail closed 라서 매핑이 틀려도 돈이 새지는 않습니다.
- **비밀 관리의 운영 절차는 이제 시작입니다.** 운영 Secret 은 SOPS 암호문이 원본이 됐지만(2026-11-19), 분기마다의 보관 키 복구 훈련 · 교체 점검은 아직 한 바퀴도 돌지 않았습니다([docs/57 §24](docs/57-remaining-priorities.ko.md)). 나가는 연결 정책은 2026-11-23 운영에 들어갔고(§23 · §26), 결제 · 메일 · 소셜 로그인의 손 확인이 남았습니다.
- **SMS 2단계 인증은 켤 수 없습니다.** 코드 · 화면은 있지만 운영 SMS 발송기가 아직 로그만 남기는 구현이라, 공급자를 연결한 뒤부터 씁니다([docs/24 §9 · §10](docs/24-sms-notifications.ko.md)). 그동안은 TOTP 와 복구 코드입니다.
- **운영 DB 에는 상품이 200만 개(데모 데이터) 있습니다.** 필터 검색의 개수 세기는 없앴지만, 맞는 상품이 아주 드문 조건은 목록이 카테고리를 끝까지 훑어 503 이 납니다([docs/62 §20](docs/62-engineering-casebook.ko.md)).
- **관측 스택에 남은 것:** 관측 경로의 TLS 신뢰 설정과 추적 샘플링(지금 1.0) 조정입니다.
- **config-server 에는 설정 저장소를 연결하지 않았습니다.** 설정 · 복호화 API 는 이제 비밀번호 없이는 거절합니다. 관리 엔드포인트는 외부 경로에서 제외했습니다.

전체 목록과 닫힌 항목의 근거는 [docs/54 §10](docs/54-improvements-vs-practice.ko.md)에 있습니다.

---

## 앞으로

| 진행 중 · 계획 | 지금 상태 |
|---|---|
| **검색어 자동완성** — Trie(전용 Redis)와 Elasticsearch completion 을 바꿔 가며 비교. 사전은 Amazon ESCI(Apache-2.0) | 실습 클러스터에서 동작. 운영 투입 절차까지 준비([docs/105](docs/105-autocomplete.ko.md)) |
| **검색 기록에서 제안 만들기** — 0건 검색어를 모아 후보를 낸다. IP 는 주간 키로 HMAC 해 원문을 남기지 않는다 | 수집은 운영에 들어간 참([docs/103](docs/103-ai-search-plan.ko.md)) |
| **Elasticsearch 운영 도입** — 지금 운영은 PostgreSQL 전문 검색. 기능 플래그로 비율을 바꿔 전환 | 플래그와 구현은 있고, 운영에는 아직 ES 를 두지 않았습니다([docs/13](docs/13-secrets-dbha-es-search.ko.md)) |
| **PITR(WAL 아카이빙)** — 임의 시점 복구 | 스크립트와 복구 훈련까지 준비, 운영 적용은 재기동을 수반해 대기([docs/15 §2.4](docs/15-backup-and-dr.ko.md)) |
| **SMS 2단계 인증 켜기** | 코드 · 화면은 있고, 공급자 연결 대기([docs/24 §9](docs/24-sms-notifications.ko.md)) |
| **공개 데모 계정** — 누구나 만져 볼 수 있는 계정. 쓰기는 게이트웨이에서 제한하고 매일 초기화 | 구현 끝, 운영에서는 아직 꺼 둠([docs/100](docs/100-demo-accounts.ko.md)) |
| **Spring Boot 4 로 올리기** | 영향 범위 조사까지([docs/104](docs/104-spring-boot-4-upgrade-plan.ko.md)) |
| **운영에서 매일 읽기 전용 부하를 건다** — 배포 중 · 경보가 울리는 동안 · 손님이 많은 시간 · 백업 창은 스스로 피한다. 5xx 나 p99 가 기준을 넘으면 그 자리에서 멈춘다 | 실행하는 쪽은 되어 있고, 운영 첫 설정이 남았습니다([docs/106](docs/106-daily-prod-traffic-test.ko.md)) |
| **HPA(수평 오토스케일) 실험** — 지금 운영 노드는 CPU 여유가 없어, 실험할 때만 앱 노드를 붙여 시험한다 | 올리고 내리는 스크립트와 가드까지([docs/107](docs/107-hpa-trial-app-node.ko.md)) |

---

## 문서 읽는 순서

1. [**docs/62 — 기술 사례집**](docs/62-engineering-casebook.ko.md): 중요한 사례 23개를 문제 · 처리 · 한계 · 개선할 점과 참고한 오라일리 책으로 정리했습니다.
2. [**docs/54 — 개선 사항과 실무 기준**](docs/54-improvements-vs-practice.ko.md): 영역별로 무엇이 부족했고 지금은 어떤지, 그리고 교훈 10가지.
3. [**docs/00 — 전/후 종합 색인**](docs/00-before-after.ko.md): 넘겨받은 시점부터 무엇을 어떻게 고쳤는지의 이력 색인입니다(2026-07 시점 수치를 포함합니다).
4. 관심 있는 주제 — 결제 [35](docs/35-payment-verification.ko.md)·[49](docs/49-payment-providers.ko.md) ·
   재고 [59](docs/59-stock-reservation.ko.md) · 배포 [36](docs/36-deployment-pipeline.ko.md)·[55](docs/55-zero-downtime-migrations.ko.md) ·
   보안 [27](docs/27-security-review.ko.md)·[30](docs/30-git-history-secret-exposure.ko.md) ·
   관측 [11](docs/11-observability-and-kafka-reliability.ko.md)·[51](docs/51-logging.ko.md)·[63](docs/63-opentelemetry.ko.md) ·
   부하 측정 [83](docs/83-load-test.ko.md) · 운영 릴리스 [85](docs/85-release-deploy-runbook.ko.md) ·
   SLO · 용량 [91](docs/91-slo-and-capacity.ko.md) · 보안 남은 일 [57](docs/57-remaining-priorities.ko.md) · 운영 스크립트(상황별) [96](docs/96-ops-scripts-by-scenario.ko.md)
5. 전체 목록 — [docs/README.ko.md](docs/README.ko.md)
6. **코드를 읽는다면** — 코드 주석은 한국어로 썼고, **모든 한국어 주석 바로 아래에 `[JA]` 로 시작하는
   일본어 번역을 붙였습니다**(Java · JS · 셸 · YAML · Dockerfile 모두). 입구로는 아웃박스와 Kafka 를 건너는 추적(`common/.../outbox/OutboxTraceContext.java`),
   서비스 간 mTLS 판정(`common/.../security/InternalCallerFilter.java`), 결제 사가(`order-service/.../saga/OrderSaga.java`),
   웹훅 서명 검증(`.../payment/stripe/StripeWebhookVerifier.java`), 재고 예약(`catalog-service/.../service/StockReservationService.java`),
   추적 Collector 설정(`observability/otel-collector.yml`)을 권합니다.

---

## 실행

```bash
# 0. 인증서 — 모든 서비스가 HTTPS 로 기동하므로 먼저 필요합니다(로컬 CA, 오프라인)
./ops/07-issue-certificates.sh
set -a; source ./certs/certs.env; set +a

# 1. 백엔드 (Java 21)
./gradlew test                    # 단위 테스트
./gradlew test -PwithContainers   # Testcontainers 통합 테스트 포함 (Docker 필요)

# 2. 프론트엔드
cd frontend && npm ci && npm test && npm start
```

- **운영 배포(k3s)는 [docs/33 배포 런북](docs/33-deploy-runbook.ko.md)을 따릅니다.** 배포는 `./ops/28-deploy.sh <환경> <버전>` 하나로 합니다(이미지 확인 → 마이그레이션 검사 → 스모크 → 실패 시 롤백).
- **비밀은 저장소에 없습니다.** `k8s/20-secret.example.yaml` 을 복사해 값을 넣습니다(`20-secret.yaml` 은 gitignore).
- **새 서비스를 추가할 때는** [docs/61 체크리스트](docs/61-adding-a-service.ko.md)를 따릅니다.

---

## 개발 이력

| 기간 | 내용 |
|---|---|
| 2024.07 ~ 2024.09 | 초기 개발, 기본 기능. 프론트엔드는 [full-amazon-clone](https://github.com/no2ehi/full-amazon-clone) 을 fork 해 Next.js → React 로 옮김 |
| 2025.01 ~ 2025.03 | 마이크로서비스로 전환 |
| 2025.08 ~ 2025.10 | Elasticsearch 도입, mTLS, 멀티 스테이지 빌드 |
| 2025.10 ~ 2026.09 | **신뢰성 · 보안 · 운영 · 품질** — 위의 핵심 사례들. 배송 · 알림 · 고객센터 · 재고 예약 · 다국어 · 결제수단 확장, OCI 운영 배포와 CI/CD |
| 2026.10 | **규모 · 운영** — 실습 클러스터에서 상품 100만 · 1,000만 부하 측정과 게임데이([docs/83](docs/83-load-test.ko.md)), 서비스별 리뷰 수정을 모은 운영 묶음 릴리스([docs/85](docs/85-release-deploy-runbook.ko.md)), 일본어 입력 NFKC · 일본결제, CSP 강제, 스토어 비밀번호 교체 도구(ops/59) |
| 2026.11 | **SLO · 보안 강화** — SLO 다섯과 오류 예산 · 바깥 탐침([docs/91](docs/91-slo-and-capacity.ko.md)), JVM · GC 측정 시나리오([docs/92](docs/92-jvm-measurement-scenarios.ko.md)), JRE · nginx 보안 수정, 액세스 토큰 즉시 폐기 · 2단계 인증 복구 코드 · SMS 2단계 인증, Kafka 역직렬화 신뢰 패키지 제한, actuator 관리 포트 분리, 나가는 연결 NetworkPolicy, SOPS 암호문 Secret, 코드 주석 일본어 병기. 하순: PostgreSQL 스탠바이(RPO 수 초) · 집 원격 노드 하이브리드 · 나가는 연결 운영 적용 · 공개 데모 계정([docs/100](docs/100-demo-accounts.ko.md)) · Feign 서킷 브레이커([docs/101](docs/101-feign-circuit-breakers.ko.md)) · 필터 메뉴 미리 채우기 · 운영 읽기 천장 측정 |

## ERD

핵심 커머스 도메인의 서비스 사이 참조입니다. 실선은 같은 DB 안의 FK, 점선은 서비스 사이의 논리 참조(DB 가 달라 FK 가 없습니다)입니다.

```mermaid
erDiagram
    USERS {
        bigint user_id PK
        varchar email UK
    }
    REVIEW {
        bigint review_id PK
        bigint user_id FK
        bigint product_id
    }
    WISHLIST {
        bigint wish_item_id PK
        bigint user_id FK
        bigint product_id
    }
    PRODUCT {
        bigint product_id PK
        bigint category_id FK
    }
    PRODUCT_SKU {
        bigint skuproduct_id PK
        bigint product_id FK
        bigint color_id FK
    }
    PRODUCT_SIZE {
        bigint size_id PK
        bigint skuproduct_id FK
        varchar sku_code
        int quantity
    }
    STOCK_RESERVATION {
        bigint reservation_id PK
        bigint order_id
        bigint product_id
        int qty
    }
    CART {
        bigint cart_id PK
        bigint user_id
    }
    CART_PRODUCT {
        bigint cartproduct_id PK
        bigint cart_id FK
        bigint product_id
        varchar sku_code
    }
    ORDERS {
        bigint order_id PK
        bigint customer_id
        varchar order_status
    }
    ORDER_PRODUCT {
        bigint order_product_id PK
        bigint order_id FK
        bigint product_id
        varchar sku_code
    }
    PAYMENT {
        bigint payment_id PK
        bigint order_id UK
        bigint customer_id
    }
    USERS ||--o{ REVIEW : "user_id"
    USERS ||--o{ WISHLIST : "user_id"
    PRODUCT ||--o{ PRODUCT_SKU : "product_id"
    PRODUCT_SKU ||--o{ PRODUCT_SIZE : "skuproduct_id"
    CART ||--o{ CART_PRODUCT : "cart_id"
    ORDERS ||--o{ ORDER_PRODUCT : "order_id"
    USERS ||..o{ CART : "user_id"
    USERS ||..o{ ORDERS : "customer_id"
    USERS ||..o{ PAYMENT : "customer_id"
    PRODUCT ||..o{ REVIEW : "product_id"
    PRODUCT ||..o{ WISHLIST : "product_id"
    PRODUCT ||..o{ CART_PRODUCT : "product_id"
    PRODUCT ||..o{ ORDER_PRODUCT : "product_id"
    PRODUCT_SIZE ||..o{ ORDER_PRODUCT : "sku_code"
    PRODUCT ||..o{ STOCK_RESERVATION : "product_id"
    ORDERS ||..o{ STOCK_RESERVATION : "order_id"
    ORDERS ||..o| PAYMENT : "order_id"
```

> 서비스별 전체 표 · 컬럼은 [docs/69 ERD](docs/69-erd.ko.md) 에 있습니다. Flyway 마이그레이션을 실제로 적용한 DB 에서
> `ops/tools/gen-erd.py` 로 생성하므로 스키마와 어긋나지 않습니다.

## 관련 프로젝트

[**distributed-email-service**](https://github.com/ruke79/distributed-email-service) —
『System Design Interview』 Vol.2 23장을 구현한 별도 저장소입니다(Cassandra · Elasticsearch · MinIO · k6).
이 저장소에는 그중 **발신 파이프라인 패턴만** 옮겼고, 새 인프라는 늘리지 않았습니다([docs/29](docs/29-transactional-email.ko.md)).
