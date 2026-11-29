# 📚 ecommerce-msa 문서

[日本語](README.md) | **한국어**

설계 판단과 장애 대응의 기록입니다. **무엇을 만들었나** 보다 **왜 그렇게 정했고, 어떻게 깨졌고, 어떻게 고쳤나** 를 남깁니다.

- 문서 번호는 바뀌지 않습니다. 코드 주석이 `docs/51 §4h` 처럼 번호로 가리키기 때문입니다. 52 · 64 번은 결번이고, 67(게임데이) · 78(CDC) · 97 번은 갈래 브랜치(`game-day` · `cdc-standby`)에만 있습니다(75 JDK 21 은 2026-11-28 부터 기본 브랜치에도).
- **상태** 칸은 이렇게 읽습니다.
  - ✅ **현행** — 지금 코드와 맞습니다.
  - 🟡 **일부 낡음** — 뼈대는 맞지만 뒤에 바뀐 곳이 있습니다. 무엇이 바뀌었는지 문서 맨 위 상태 표시에 적어 두었습니다.
  - 🕰️ **이전 기록** — 그 시점의 진단이나 작업 기록입니다. 지금 상태는 표시된 후속 문서에 있습니다.

## 처음 읽는다면

| 시간 | 순서 |
|---|---|
| 5분 | [62 기술 사례집](62-engineering-casebook.ko.md) — 중요한 사례 23개를 문제 · 처리 · 한계와 참고서로 |
| 15분 | 위에 더해 [54 개선 총정리와 실무 기준](54-improvements-vs-practice.ko.md) → [00 전/후 종합 색인](00-before-after.ko.md)(이력) |
| 주제별 | 아래 표에서 관심 영역을 고릅니다 |
| 운영자 | [33 배포 런북](33-deploy-runbook.ko.md) → [36 배포 파이프라인](36-deployment-pipeline.ko.md) → [34 인수 체크리스트](34-acceptance-checklist.ko.md) → [96 운영 스크립트 — 시나리오별](96-ops-scripts-by-scenario.ko.md) · [운영 스크립트 목록](../ops/README.ko.md) |
| 설계부터 | [D-01 유스케이스](design/01-use-cases.ko.md) → [D-02 클래스](design/02-class-diagrams.ko.md) → [D-03 업무 프로세스](design/03-business-processes.ko.md) → [D-04 시퀀스 · 상태](design/04-sequence-and-state.ko.md) |
| 개발자 | [61 새 서비스 추가 체크리스트](61-adding-a-service.ko.md) → [17 테스트 전략](17-testing.ko.md) → [55 무중단 마이그레이션](55-zero-downtime-migrations.ko.md) |

---

## 0. 설계 명세

소프트웨어 공학의 표준 산출물(유스케이스 · 클래스 · 업무 흐름 · 시퀀스 · 상태)을 **지금 코드에서** 읽어 Mermaid 로 그렸습니다. 아래 번호 문서들이 "왜 · 어떻게 고쳤나" 라면, 이 네 편은 "지금 무엇이 어떻게 생겼나" 입니다. 번호는 `docs/design/` 안에서 따로 셉니다.

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| D-01 | [유스케이스](design/01-use-cases.ko.md) | 액터 열(회원 · 데모 · 상담원 · 관리자 · 결제사 · 택배사 · 시간 …) · 유스케이스 도표 · 22개 목록과 경로 · 주요 명세(주문 · 결제, 환불, 로그인, 배송, 상담, 대량 등록, 정기 작업) · 화면 대응 | ✅ |
| D-02 | [클래스 다이어그램](design/02-class-diagrams.ko.md) | 서비스 지도(집합 루트 · 서비스 사이 id 참조) · 서비스별 엔티티 · 열거형 · 도메인 메서드 · 주요 컴포넌트(표 수준은 [69 ERD](69-erd.ko.md)) | ✅ |
| D-03 | [업무 프로세스](design/03-business-processes.ko.md) | 주문 → 결제 → 재고 → 배송 → 구매 확정, 결제 수단별, 재고 예약 · 품절 취소, 반품 · 환불, 가입 · 메일 인증, 로그인 · 세션 해제, 보상 표 | ✅ |
| D-04 | [시퀀스 · 상태 다이어그램](design/04-sequence-and-state.ko.md) | 주문 생성 · 결제 사가 · 비밀번호 재설정 시퀀스, 주문 · 재고 예약 · 배송 상자 · 쿠폰 · 상담 · 결제 · 아웃박스 · 메일 상태 | ✅ |

## 1. 개요 · 총정리

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 62 | [기술 사례집](62-engineering-casebook.ko.md) | 사례 23개 — 문제 · 처리 · 한계 · 개선할 점, 사례마다 참고서 1권 | ✅ |
| 00 | [전/후 종합 색인](00-before-after.ko.md) | 발견한 결함(B-1~29 · FE · CAT …)과 해결을 한 표로 | 🟡 |
| 54 | [개선 총정리 — 실무 기준과 비교](54-improvements-vs-practice.ko.md) | 영역별로 무엇이 부족했고 지금은 어떤가, 아직 부족한 것, 교훈 10가지 | 🟡 |
| 03 | [아키텍처와 신뢰성](03-architecture-and-reliability.ko.md) | 구조도 · 사가 흐름 · 장애 시나리오 F-1~9 와 대응 | 🟡 |
| 38 | [전체 코드 리뷰](38-code-review.ko.md) | 백엔드 · 프론트 · CDC 전수 리뷰. 운영에서 깨져 있던 10건과 고치는 순서 | 🕰️ |
| 57 | [남은 우선순위를 닫은 기록](57-remaining-priorities.ko.md) | 예외 문구 누출 · 토큰 수명 단위 착오 · 별점 덮어쓰기 · mTLS 서비스별 신원 · 스토어 비밀번호 교체(ops/59, §16 — 2026-10-25 운영 적용) · 보안 헤더와 CSP 강제(§19) · JRE · nginx 취약점 수정(§20 · §21) 등 | 🟡 |
| 01 | [개선 이전의 문제 분석](01-branch-issues.ko.md) | 착수 전 진단 — 근거 파일 · 라인 포함 | 🕰️ |
| 02 | [개선 내역](02-improvements.ko.md) | 01 에 대한 첫 번째 수정과 로드맵 | 🕰️ |

## 2. 결제 · 주문 · 재고

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 35 | [결제 검증](35-payment-verification.ko.md) | 서버가 브라우저의 "결제했다" 를 믿었다 — 재조회 · 금액 대조 · 재사용 차단 · fail closed | 🟡 |
| 49 | [결제수단 확장](49-payment-providers.ko.md) | 결제 포트, Stripe · 포트원 V1/V2 · 무통장 · 가상계좌, 통화, 환불 · 부분 환불 · 반품, 포트원 이니시스 일본결제(리디렉션 복귀 · 상점 정보 · `customData` — 이니시스 테스트 서버 접속 대기로 체크아웃에서 숨김, §6) | ✅ |
| 59 | [결제 전 재고 예약](59-stock-reservation.ko.md) | 마지막 1개 이중 판매 → 30분 예약, 전부 아니면 전무, 남은 수량 표시 | ✅ |
| 53 | [품절과 재입고](53-restock-and-sold-out.ko.md) | 운영자에게 품절 경보, 손님에게 재입고 알림, 초과 판매 자동 부분 환불 | ✅ |
| 56 | [결제 사가 지연](56-saga-latency.ko.md) | 12초 = 10초 폴러 두 번 → 커밋 직후 릴레이 | ✅ |
| 47 | [주문 생성 400 이 보이지 않던 것](47-order-create-failure-visibility.ko.md) | 로그 없는 catch, null → NPE 문구가 화면에 | 🕰️ |
| 98 | [주문 · 배송 · 반품 처리 흐름 — 화면 안내](98-order-delivery-return-screens.ko.md) · [페이지판](98-order-delivery-return-screens.ko.html) | 실습 화면 27장으로 흐름을 — 장바구니 → 체크아웃 → Stripe 결제 대기(재고 30분), 관리자의 송장 등록(테스트 배송의 접두사 각본), 주문자의 배송 취소(집화 전만) → 환불, 발송된 주문의 반품 입고와 환불은 따로인 버튼(부분 환불 · 반품 대기), 그 밖의 관리 화면(재고 · 홈 섹션 · 배너 · 공지 · 일괄 알림 · 특집) | ✅ |

## 3. 메시징 · 사가 · 정합성

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 11 | [관측성 스택과 Kafka DLQ](11-observability-and-kafka-reliability.ko.md) | Prometheus · Grafana · Zipkin, 레코드 단위 DLQ 의 첫 적용(2026-07 기록 — 맨 위 표에 지금: OTel + Jaeger · 경보 · DLQ 8개 서비스 · 멱등, 63 · 51 · 12 · 91) | 🕰️ |
| 12 | [DLQ 확산 · 컨슈머 멱등성 · 경보](12-dlq-rollout-idempotency-alerts.ko.md) | 재고 이중 차감을 막는 멱등 원장, 경보 규칙, 대시보드 코드화 | 🕰️ |
| 21 | [수평 확장](21-horizontal-scaling.ko.md) | 레플리카를 늘리자 아웃박스 이중 발행 — `SKIP LOCKED`, 늘리면 깨지는 서비스 | 🟡 |
| 48 | [사용자 복제](48-user-replication-debt.ko.md) | 한 이벤트 · 세 소비자 · 세 가지 실패 → 복제 제거 · 아웃박스 · 대사 배치 | 🟡 |
| 37 | [트랜잭션 안의 외부 호출](37-transaction-boundary-audit.ko.md) | 12개 모듈 중 9개. Feign 타임아웃이 적용되지 않던 것 | 🟡 |

## 4. 데이터 · 스키마 · 백업

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 20 | [스키마 소유권](20-schema-ownership.ko.md) | `ddl-auto: update` → Flyway + `validate`, 빈 DB · 레거시 DB 양쪽 검증 | ✅ |
| 69 | [ERD — 실제 스키마](69-erd.ko.md) | 깨진 이미지 첨부 대신 마이그레이션을 적용한 DB 에서 자동 생성(Mermaid), 서비스 사이 논리 참조 개요, `ops/tools/gen-erd.py --check` | ✅ |
| 55 | [무중단 마이그레이션](55-zero-downtime-migrations.ko.md) | expand-contract, 배포 열차, 스스로 멈추는 마이그레이션 | ✅ |
| 09 | [PostgreSQL 파티셔닝 · 샤딩](09-postgresql-partitioning-sharding.ko.md) | 아웃박스 월 파티션 · 오래된 달 자동 정리와 샤딩 단계 설계(DDL 포함) — P0 · P1 끝, P2 부터는 89 | 🟡 |
| 15 | [백업 · 재해복구](15-backup-and-dr.ko.md) | 등급별 RPO/RTO, PITR — `DROP TABLE` 을 실제로 되돌려 검증 | 🟡 |
| 22 | [경보 전달과 백업 자동화](22-alerting-and-backup-automation.ko.md) | 수신자가 플레이스홀더라 경보가 어디로도 가지 않던 것, 백업 CronJob | ✅ |
| 42 | [배치 점검](42-batch-review.ko.md) | 멱등하지 않은데 재실행되는 임포트 잡, 스케줄 작업 8개의 레플리카 안전성 | ✅ |

## 5. 보안 · 인증

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 27 | [보안 리뷰](27-security-review.ko.md) | IDOR · 인증 없는 쓰기 · actuator 노출 · 헤더 위조, 되돌려 확인한 회귀 테스트 | 🟡 |
| 30 | [git 이력 자격증명 유출](30-git-history-secret-exposure.ko.md) | 이력을 지워도 해결되지 않는 이유, 폐기 우선순위, 실측 확인 | 🟡 |
| 41 | [API 보안 점검](41-api-security-applied.ko.md) | 『API Security in Action』 랩 17종과 대조 — 레이트리밋 키 스푸핑 · 쿠폰 BOLA | 🟡 |
| 18 | [인증서 · 키스토어](18-certificates.ko.md) | 발급 → 스토어 변환 → 주입, 하드코딩 경로 제거, 게이트웨이 TLS 검증 | 🟡 |
| 46 | [다중 로그인 판정](46-multiple-login-detection.ko.md) | 이름이 Redis 였던 HashMap — 거짓 양성과 거짓 음성 | ✅ |
| 68 | [리프레시 토큰 회전 · 재사용 감지](68-refresh-token-rotation.ko.md) | 갱신해도 옛 토큰이 14일간 살아 있던 버그, Lua 비교 후 삭제, 묶음(fam) · 재사용이면 묶음 끊기, 동시 갱신 유예, 로그아웃 = 묶음 끊기, 경보 · 사용자 알림, 모든 기기에서 로그아웃, 긴 연결(채팅 · 알림)을 로그인에 묶기, 토큰은 해시로만 저장 | ✅ |
| 70 | [2FA 비밀 노출 · 결제 원자성](70-2fa-secret-and-payment-atomicity.ko.md) | 관리자 목록이 전원의 TOTP 비밀을 응답 · 평문 저장 → DTO · 저장 암호화(키 표시 · 기동 백필), 결제와 아웃박스를 한 트랜잭션으로 | ✅ |

## 6. 배포 · 인프라 · 운영

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 36 | [배포 파이프라인](36-deployment-pipeline.ko.md) | 한 번 빌드한 이미지를 SHA 태그로, 스크립트 하나로 배포, 승인 후 자동 배포 | 🟡 |
| 33 | [배포 런북](33-deploy-runbook.ko.md) | 맥 · 리눅스 · OCI Ampere 1대로 올리는 순서와 자주 막히는 곳, 소셜 로그인 설정 | 🟡 |
| 34 | [인수 체크리스트](34-acceptance-checklist.ko.md) | 배포한 것을 사람이 끝까지 눌러 보는 경로, 실패를 어디서 보나 | 🟡 |
| 72 | [모델 리팩토링 2차 배포 런북](72-model-refactor-deploy-runbook.ko.md) | 자동 복귀가 꺼지는 배포(ROLLBACK-UNSAFE) — 사전 점검 쿼리 · 백업 · 배포 중 공지 편집 금지 · 배포 후 확인 · 실패 시 앞으로 고치기 · 다음 릴리스의 contract | ✅ |
| 73 | [주문 ↔ 배송지 expand → contract](73-order-address-expand-contract.ko.md) | 이중 외래 키를 두 릴리스로 — V25(한 방향 · 주문 쪽 유니크) → V26(열 삭제, ROLLBACK-UNSAFE), 롤링 중 옛 · 새 파드, 스스로 멈추는 시간 · 데이터 가드, 실제 PostgreSQL 마이그레이션 테스트 | ✅ |
| 74 | [기능 플래그 — 1단계](74-feature-flags.ko.md) | OpenFeature + 파일 공급자(flagd 형식, 재시작 없이 반영), search.engine 을 검색어 비율로 전환, 평가 결과를 스팬 · span_metrics 로, 캐시 키에 엔진, B-76 | ✅ |
| 75 | [JDK 21 빌드](75-jdk21.ko.md) | 툴체인 · CI · JRE 이미지를 17 → 21, sourceCompatibility 에서 툴체인으로, B-77(어디서나 같은 메이저) — 2026-11-28 기본 브랜치에 1단계(가상 스레드는 2단계, jdk21-build 는 동결) | 🟡 |
| 76 | [주문 상태 이벤트와 진행 타임라인](76-order-status-read-model.ko.md) | CQRS 를 주문 진행 조회로 — OrderStatusChanger(한 곳 + 같은 트랜잭션의 아웃박스), order-status → saga-projection 의 OrderTimeline(eventId 중복 제거 · 발생 순 · 상한), 게이트웨이 조회는 남의 주문 404, 화면 "진행 기록", B-78 | ✅ |
| 77 | [이벤트 소싱 — 적용하지 않은 이유와 설계](77-event-sourcing-decision.ko.md) | 결정 기록 — 지금은 "DB 가 진실, 이벤트는 알림"(CDC 쪽). Kleppmann · Richardson · Vernon · Young · Fowler 를 근거로 약속과 대가, Order 37 필드 · 23 클래스의 숫자, 한다면 Order 집합체부터 PostgreSQL 이벤트 표 + 동기 프로젝션으로 네 릴리스, 다시 볼 신호 | ✅ |
| 79 | [운영 데모용 사용자 대량 생성](79-demo-users.ko.md) | 실제로 로그인되는 데모 계정 수십만 명 — `ops/48`(예약 id 범위 · `@demo.invalid` · 같은 BCrypt 해시 · `ROLE_USER`), 같은 트랜잭션의 user-created(쿠폰 · 채팅 복제본), 가입일 8일~2년 전(재조정기 회피), 1KB/명 · 10만 명 17초, 이벤트 흘리는 시간, 로그인 부하 주의(인증 경로 제한 · 다중 로그인 · 실패 집계), purge 는 범위 그리고 도메인만 | ✅ |
| 83 | [부하 시험 — k6 시나리오](83-load-test.ko.md) | 화면과 같은 주소 · 헤더로 조회 · 주문(로그인 → 담기 → 주문 → 무통장 입금 → 취소) · 급증 · 점검 — `ops/53`. 실습 클러스터에서만(운영 거절), 도착률 모델, JSON 검사(index.html 200 을 성공으로 보지 않는다), 429 따로, 로그인은 시작 전에 천천히 · 계정 하나에 VU 하나(리프레시 회전), 데모의 IP 하나 버킷 때문에 측정 동안만 유입 제한을 올린다(`limits`), 같이 볼 서버 지표 · 결과 기록 표 · 한계 | 🟡 |
| 85 | [묶음 릴리스 배포 런북](85-release-deploy-runbook.ko.md) | 운영 b7c5053(10-10) 이후 쌓인 수정을 한 번에 — 더하기만 하는 마이그레이션(cart · catalog · coupon · order · user), `ops/28` 이 보장하지 않는 순서(coupon · cart → order)를 배포 직후 확인으로 대신(아웃박스 FAILED 행 · DLT 다시 보내기), 사전 점검 · 리허설 · 백업 · 토픽 · 신원, 화면 한 바퀴, 며칠 뒤 observe → enforce · 2026-10-24 `4415e498565c` 배포 끝, 후속 `6501d3fd8e60`(10-24) · `dc25b0f8a920`(10-25, §0) | ✅ |
| 86 | [자체 데이터센터 운영 — 하드웨어 · 네트워크 구성안](86-self-hosted-datacenter.ko.md) | 판단 자료(결정 아님) — 서버 약 12대(k3s 서버 3 · 워커 3 · 데이터 노드 3 · 관측 · 백업 · 선택 CI), 데이터 계층은 k8s 밖 베어메탈(Patroni · KRaft 3 · Mongo 레플리카 셋 · Redis Sentinel), Cloudflare Tunnel 유지(인바운드 0) · VLAN 다섯 · 이그레스 허용 목록, 하드웨어로 풀리지 않는 레포 작업 8가지와 순서 · 랙 배치도 · 망 구성도가 있는 페이지판 [86 HTML](86-self-hosted-datacenter.ko.html) | ✅ |
| 87 | [AWS 에서 수백만 명 규모로 — 구성 상정안](87-aws-at-scale.ko.md) · [페이지판](87-aws-at-scale.ko.html) | 판단 자료(결정 아님) — 가입자 300만 · 행사 피크 초당 5,000 ~ 10,000 가정, 읽기는 CloudFront 에서 끝내기(catalog 파드당 ~350/초), EKS 3 AZ · Aurora · MSK · ElastiCache · OpenSearch(드문 필터 503), Eureka · chat 단일 해소, 설계 5가지 · 월 비용 짐작 · 순서(docs/86 §3 공통) | ✅ |
| 88 | [페더레이션(기능 분할)의 네 가지 단점](88-federation-tradeoffs.ko.md) | 분석 기록 — 큰 표엔 무력(productdb · 드문 필터, 대책은 질의 모양 — 파티셔닝 · 복제본이 아님), 앱이 DB 를 고름(catalog `@Primary` · 안 쓰는 metadb), 조인 대신 호출 · 복제 · 사가 · 읽기 모델, 커넥션 140 · B-32, 다른 세션 분석의 정정 기록 | ✅ |
| 89 | [단일 노드에서 수백만 명으로 — 단계별 이행 계획](89-scale-out-migration-plan.ko.md) | 판단 자료(결정 아님) — 86 · 87 의 목표까지 지금 노드 한 대에서 옮겨 가는 순서: 0 SLO · 측정 → 1 데이터 계층을 노드 밖으로(Kafka → Redis → PG → WAL) → 2 멀티 노드 · Eureka 제거 · 풀러 → 3 CDN · ES · 읽기 복제본 → 4 파티션 · 재고 핫스팟 → 5 운영 체계. 단계마다 들어가는 조건 · 무정지 순서 · 되돌리기, 새 클러스터에서 건너뛰는 `latest` 컨슈머 8곳 · `Cache-Control` 부재 · 시퀀스 | ✅ |
| 91 | [SLO 와 용량 측정 — 이행 단계 0](91-slo-and-capacity.ko.md) | docs/89 단계 0 의 레포 쪽: SLO 다섯(catalog-browse · catalog-search · order-create · 게이트웨이 모든 라우트 gateway · 바깥 탐침 site-probe — 지금 99.5%(검색 99%) → 목표 99.9%)을 기록 규칙 · 다중 창 소진율 경보로(promtool 시험), 14일 오류 예산과 규칙(절반 · 소진 경보), 처리량 목표(초당 1,000 → 5,000), blackbox-exporter 탐침, 정확한 0.3 · 1.0 초 버킷, 없던 Kafka 컨슈머 지연 지표, 계단으로 천장을 찾는 `ops/53 ceiling`, Grafana SLO 대시보드(slo.json). 실측 · 노드 밖 감시는 남음 | 🟡 |
| 92 | [JVM 측정 시나리오 — 성능 책 두 권을 이 시스템에](92-jvm-measurement-scenarios.ko.md) | 계획(측정 전) — Java Performance 2판 · Optimizing Cloud Native Java 2판의 측정 시나리오 78개를 이 시스템에: ① 부하 없이 `ops/60-jvm-facts.sh`(파드마다 JVM 이 고른 GC · 힙 · JIT 스레드 · 코드 캐시 · ForkJoin 병렬도 — 1 코어면 Serial) ② 부하 중 `ops/53 ceiling`(GC 열) · `ops/58`(CPU · 할당 · 락) · vmstat ③ 변수 하나의 비교(GC · 힙 비율 · CPU 한도 · 데움 · 레플리카 · 풀), 해당 없음 29개는 이유와 함께. 실습 클러스터 깨우는 순서 · 시계 확인, 새 도구 필요 10행 | 🟡 |
| 96 | [운영 스크립트 — 시나리오별 사용법](96-ops-scripts-by-scenario.ko.md) | `ops/` 의 스크립트를 번호가 아니라 할 일(처음 세우기 · 배포 · 마이그레이션 · 백업 · 비밀 교체 · 유출 · 보안 경계 · 장애 · 부하 · 실습)로 묶어 순서와 명령을 · 실습 점검표(아직 실제 클러스터에서 돌리지 않은 스크립트) · 번호 → 시나리오 부록 | ✅ |
| 61 | [새 서비스 추가 체크리스트](61-adding-a-service.ko.md) | 등록해야 하는 곳 전부와 빠지면 조용히 틀어지는 것 | ✅ |
| 31 | [환경 분리 · OCI Ampere · Cloudflare Tunnel](31-kustomize-oci-tunnel.ko.md) | kustomize 오버레이, arm64, 인바운드 포트 0 | 🟡 |
| 32 | [인프라 외부화](32-external-managed-infra.ko.md) | 관리형 무료 티어로 뺄 수 있는 것과 없는 것 | ✅ |
| 23 | [운영 인프라 선택](23-infrastructure-decision.ko.md) | 의존성이 실제로 쓰는 기능을 근거로 한 비교 | 🕰️ |
| 13 | [시크릿 · DB HA · ES 검색 전환](13-secrets-dbha-es-search.ko.md) | 로테이션 런북, PostgreSQL 복제 실검증 | 🟡 |
| 08 | [k3s 매니페스트](08-k3s-deployment.ko.md) | 첫 매니페스트 기록 | 🕰️ |

## 7. 관측성 · 성능

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 63 | [OpenTelemetry](63-opentelemetry.ko.md) | OTel 데모의 구성 — OTLP · Collector · Jaeger · span_metrics · exemplar, 추적의 자격 증명 가림 | ✅ |
| 65 | [사이즈 단위 SKU](65-size-level-sku.ko.md) | SKU 를 색상에서 사이즈 한 줄로, 규칙은 DB 함수 한 곳, 장바구니 → 주문 → 포장 목록 기록, 관리자 등록 사이즈의 부모 누락 버그 | ✅ |
| 66 | [gRPC 시범 적용 — 재고 예약](66-grpc-stock-reservation.ko.md) | order → catalog 재고 예약을 gRPC 로(HTTP 와 나란히, 설정으로 전환), mTLS 판정 재사용, 기한 전파, 동등성 테스트, B-73 | ✅ |
| 51 | [로깅](51-logging.ko.md) | 인증번호 로그 누출, 출력 단계 마스킹, JSON 로그 · Loki, 추적 왕복 | 🟡 |
| 99 | [경보 기준은 어떻게 잡나](99-alert-thresholds.ko.md) | 실무 원칙(증상은 호출 · 원인은 warning, 실데이터 분포 · 평소 대비 + 바닥 · 백테스트 · 레벨 위생)과 ERROR 로그 경보의 실측 — 운영 Loki 7일, 후보 셋 백테스트(`and` 함정 → `unless`), 기준 아래 숨은 상시 ERROR(eureka 자기 복제 403 · config-server 하트비트) | ✅ |
| 100 | [공개 데모 계정 — 가입 없이 둘러보기](100-demo-accounts.ko.md) | 로그인 화면 버튼 · 계정 묶음(Redis 로 차례) · 게이트웨이가 데모 토큰의 계정 · 자격 · 리뷰 · 인증 SMS 쓰기를 403, 스키마 변경 없음(`sign_up_method = 'demo'`), 매일 초기화 · 주문 상한은 다음 단계 | 🟡 |
| 101 | [서비스 간 Feign 호출 — 서킷 브레이커 정책](101-feign-circuit-breakers.ko.md) | Feign 34개의 정책 표, 같은 스레드 · 원래 예외 그대로의 브레이커(Spring Cloud 방식을 쓰지 않는 이유 셋), 1차 cart→catalog · order→catalog · order→coupon, 조사에서 드러난 500 · NPE · 안 쓰는 메서드 | 🟡 |
| 103 | [AI 검색 도입 계획](103-ai-search-plan.ko.md) | 측정(검색 로그 · 골든 질의 셋 · 0건률)부터 → LLM 질의 이해(검색어 → 필터, structured outputs · 허용 목록 검증 · 1.5초 · 서킷 브레이커 · 결과 캐시) → 하이브리드(pgvector · RRF) → 재정렬 → 대화형; 단계마다 플래그로 끄면 지금 검색 그대로, 정할 것 다섯 | ✅ |
| 104 | [Spring Boot 4 판 올림 계획](104-spring-boot-4-upgrade-plan.ko.md) | 3.5 무료 지원 종료(원문 확인 필요) → 판 올림을 GC 튜닝 앞에: 전제 확인표 · 깨질 곳(Framework 7 · Jackson 3 76 파일 · Spring Cloud · Hibernate · 시험 도구 · Gradle 9) · 순서(브랜치 → 컨테이너 → 실습 통째로 → 운영) · 되돌리기(캐시 · 메시지 직렬화) · 정할 것 넷 | 🟡 |
| 105 | [검색어 자동완성 — ecommerce-msa 에 얹는 경로](105-autocomplete.ko.md) | AI 검색(103)보다 먼저 — 0건률을 구조적으로 없애고 검색 로그를 쌓아 준다; 새 서비스 하나 + 집계 CronJob, 콜드 스타트 사전 → `search-performed` 로그, ⚠️ Redis 축출 정책(세션을 밀어낼 수 있다) · 일본어 읽기(IME) · 앞단 캐시가 최대 레버; **§13 ES 기반**(completion suggester · `kuromoji_readingform` · 데이터 노드 2 OCPU·12GB) — ES 를 기본 엔진으로 쓰면 Trie · Redis 세대가 사라진다; **§14 두 엔진 비교**(같은 입력 · 같은 입구 · 플래그, Trie 는 데이터 노드의 전용 Redis — 품질 · 장애 · 운영 손일로 정하고 지는 쪽을 지운다) | 🟡 |
| 106 | [운영 매일 자동 트래픽 시험 — 계획](106-daily-prod-traffic-test.ko.md) | 손님이 적어 지표가 쌓이지 않는다 — 클러스터 안 k6 Job(`ops/53 PROD_READONLY` · `k6-job.sh`)로 매일 20:00 UTC 읽기만 초당 20 · 10분(홈 · 목록 · 필터 · 검색 · 상세 · 자동완성), 시작 전 점검 다섯(배포 · 경보 · 손님 · 연속 멈춤 · 백업 창) · `abortOnFail` · 지연 경보만 묵음, 결과 textfile → `DailyLoadRegression` · `DailyLoadMissing`; Actions 예약 · 클러스터 CronJob 은 쓰지 않는다(운영 자격증명 · RBAC). 2026-11-29 단계 1 구현 — `ops/70-daily-load.sh` · `ops/53 daily` · 경보 그룹 `daily-load`(§8), 운영 적용은 단계 2 부터 | 🟡 |
| 107 | [HPA 실험 — 앱 노드를 켠 동안만 전 서비스 HPA](107-hpa-trial-app-node.ko.md) | Ampere 는 CPU requests 가 거의 가득 — 최소 2 는 +약 2.5 CPU 라 새 앱 노드(A1 4 OCPU / 24GB, 정지 중엔 OCPU · 메모리 청구 없음)를 실험 때만 켠다; `ops/68 up`(점검 · 표시 · k8s/70) · `down`(cordon → HPA 삭제 → 앱 노드 파드부터 줄이기 → 재배치 → drain → PDB 삭제), 실험 중 `ops/28` 은 replicas 를 지금 값으로 고정; k8s/70 에 behavior · chat PDB 중복 삭제 | 🟡 |
| 16 | [사가 E2E · 관측성 실증](16-saga-e2e-and-observability-verification.ko.md) | 실제 인프라로 검증 — 채팅 저장과 ES 검색은 한 번도 동작한 적 없었다 | 🕰️ |
| 19 | [로컬 성능 튜닝](19-local-performance-tuning.ko.md) | N+1 · 커넥션 풀 총합 초과 실측, 구조적 사실은 빌드로 고정 | 🟡 |

## 8. 기능 설계

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 25 | [배송 서비스 설계](25-delivery-service-design.ko.md) | 분할 · 국제 배송, 택배사 어댑터, 상태별 폴링 | 🟡 |
| 58 | [고객센터 채팅](58-customer-support-chat.ko.md) | 역할 하나로 상담원, 상담 스레드, 서버가 강제하는 권한, 1:1 화면 · 문의 유형 · 만족도 · 내부 메모 · 반납 | ✅ |
| 29 | [트랜잭션 메일](29-transactional-email.ko.md) | 발신 파이프라인을 notification-service 로, 확인 링크는 자격증명 | 🟡 |
| 24 | [SMS 알림 · 2단계 인증](24-sms-notifications.ko.md) | 한국 · 일본 번호, 중복 발송 3중 방어, 인증번호 남용 방지, SMS 2단계 인증(§10) · 남은 일 총정리(§9) | 🟡 |
| 44 | [공지 · 알림 · 이벤트](44-notice-notification-event-gap.ko.md) | 이미 있는 것과 실제로 빠진 것 | 🟡 |
| 39 | [상품 등록 절차](39-product-registration.ko.md) | 첫 화면에 상품이 나오기까지 | ✅ |
| 45 | [다국어(일본어)](45-internationalization.ko.md) | 의존성 없는 i18n, 1차 범위 | 🟡 |
| 60 | [다국어 전수 조사](60-i18n-audit.ko.md) | 화면 문구 1,091곳 · 서버 문구 약 290개, 가드 테스트, 일본어 입력의 전각 · 반각 — 찾기 · 식별용 값만 NFKC(§14) | ✅ |

## 9. 검색

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 50 | [`/browse` 정밀 분석](50-browse-analysis.ko.md) | "맞는 게 없다" 가 "제한이 없다" 로 뒤집히던 필터, 추천 · 시맨틱 검색 순서 | ✅ |
| 06 | [catalog 검색 문제 분석](06-catalog-search-issues.ko.md) | ES 를 쓰지 않던 검색, 캐시 무효화 | 🕰️ |
| 07 | [catalog 검색 개선](07-catalog-search-improvements.ko.md) | 06 에 대한 수정과 ES 전환 설계 | 🕰️ |

## 10. 프론트엔드

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 40 | [프론트엔드 결함 목록](40-frontend-bug-list.ko.md) | 사용자 결과 기준 P0~P2 20건과 수정 기록 | 🕰️ |
| 26 | [프론트엔드 전면 리뷰](26-frontend-review-and-refactor.ko.md) | 결함 24건 — PayPal 이중 캡처, `querykey` 오타 | 🕰️ |
| 43 | [데이터 로딩 전략](43-loading-strategy-review.ko.md) | loader · React Query · useEffect 를 한 기준으로 | 🕰️ |
| 28 | [프론트엔드 테스트 도입](28-frontend-test-suite.ko.md) | 도입 직후 잡힌 버그 2건 | 🕰️ |
| 04 | [프론트엔드 문제 분석](04-frontend-issues.ko.md) | 토큰 저장 · 리프레시 큐 · 로그 누출 | 🕰️ |
| 05 | [프론트엔드 개선](05-frontend-improvements.ko.md) | 04 에 대한 수정 | 🕰️ |

## 11. 테스트

| # | 문서 | 내용 | 상태 |
|---|---|---|---|
| 17 | [테스트 전략](17-testing.ko.md) | 단위와 Testcontainers 분리, 설정 가드레일 | 🟡 |
| 14 | [실제 기동 테스트](14-boot-test-findings.ko.md) | 새 클론에서 0/8 기동 — 기동 불가 결함 발견과 수정 | 🕰️ |
| 10 | [품질 하드닝](10-quality-hardening.ko.md) | 핵심 경로 테스트 · OpenAPI · HPA/PDB | 🕰️ |

---

그 밖의 문서: [운영 스크립트](../ops/README.ko.md) · [k8s 매니페스트](../k8s/README.ko.md) · [프론트엔드](../frontend/README.ko.md)
