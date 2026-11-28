# 104. Spring Boot 4 판 올림 계획

[日本語](104-spring-boot-4-upgrade-plan.md) | **한국어**

> 🗓️ 2026-11-28 작성 — **계획 문서다. 코드는 아직 없다.** 순서는 [docs/93 §0-3](93-remaining-work.ko.md). 관련: [docs/75](75-jdk21.ko.md)(JDK 21 — 1단계 끝) · [docs/92](92-jvm-measurement-scenarios.ko.md)(GC 측정 — Boot 4 위에서 다시) · [docs/91 §2-5](91-slo-and-capacity.ko.md)(처리량 목표).

## 0. 한 줄 요약

**Spring Boot 3.5 줄의 무료 지원이 끝났다면(2026-06-30 · 마지막 무료 패치 3.5.16 — 이 저장소가 쓰는 판) 보안 패치가 없는 판 위에 있다.** 그래서 GC · 가상 스레드 튜닝보다 판 올림이 먼저다. JDK 21(docs/75 1단계)은 Boot 4 에도 그대로 이어지므로 먼저 끝냈고, GC · 가상 스레드 · JDK 25 비교는 **Boot 4 위에서 한 번만** 잰다(3.5 에서 재면 판 올림 뒤 버려진다).

## 1. 확인부터 — 이 문서의 전제(원문으로)

이 환경에서는 spring.io · endoflife.date 원문을 열지 못했다. 아래는 사용자가 2026-11-28 붙여 준 다른 답과 저장소의 판 번호로 세운 **가정**이다 — 판 올림 전에 원문으로 확인해 이 절을 고친다.

| 가정 | 저장소 | 확인할 곳 |
|---|---|---|
| Boot 3.5 무료 지원 2026-06-30 종료 · 마지막 무료 패치 3.5.16 | `build.gradle` 의 Boot **3.5.16** — 판 번호가 맞다 | spring.io 지원 기간 · endoflife.date |
| Boot 3.5 는 Java 17 ~ 25 | — | Boot 3.5 시스템 요구 사항 |
| 지금 지원되는 줄은 Boot 4.x(4.1 · 4.2) | — | 같은 곳 |
| JDK 25 빌드는 Gradle 9.1 이상 | Gradle **8.14.3** | Gradle 호환표 |
| Boot 4 에 맞는 Spring Cloud 판(지금 **2025.0.3** — Boot 3.5 용) | `springCloudVersion` | Spring Cloud 릴리스 표 |

## 2. 바뀌는 것 — 이 저장소에서 깨질 곳(예상 · 확인 필요)

| 묶음 | 무엇이 바뀌나(예상) | 이 저장소의 크기 | 볼 곳 |
|---|---|---|---|
| Spring Framework 7 · Boot 4 | 자동 설정 모듈 분리 · 일부 속성 이름 · 사라진 API | 14 서비스 · common 자동 설정 | 기동 · `@AutoConfiguration` · 가드가 읽는 yml 키(ConfigurationGuardrailTest) |
| Jackson 3 | 패키지 · 기본값 변경(databind 는 새 패키지, 어노테이션은 그대로로 알려짐) | `com.fasterxml.jackson.databind` 를 쓰는 main 소스 **76 파일** · CBOR 변환기(EdgeCacheHeaders 주석) · Kafka JSON · Redis 캐시 직렬화 | 캐시에 남은 JSON 의 호환(배포 중 옛 파드 · 새 파드가 같은 Redis) · Feign · CBOR |
| Spring Cloud(Boot 4 용 판) | Gateway 속성 접두사 · 필터 · 서킷 브레이커 설정, OpenFeign · Eureka · Config | gateway 라우트(가드 B-84 · B-99 · RouteRetryTest) · Feign 9 곳 · Eureka TLS(B-86) | 게이트웨이 라우트 시험 · 격벽 · 유입 제한 |
| Hibernate · Spring Data | 쿼리 · 페치 · 배치 동작 | Querydsl(jakarta) · `@BatchSize` · N+1 가드(ProductQueryCountTest) | 컨테이너 시험 전부 |
| 시험 도구 | Testcontainers(1.21.4 → Boot 4 BOM 의 판) · Mockito · JUnit | 컨테이너 시험 · `@MockBean`(사라질 수 있음 — `@MockitoBean`) | 단위 3,072 · 컨테이너 |
| 그 밖 라이브러리 | Redisson · Kafka · gRPC 1.84 · Avro · resilience4j · OpenFeature · Micrometer | 판마다 Boot 4 지원 여부 | 각 라이브러리 릴리스 노트 |
| 빌드 | Gradle 9.x · Spring 의존성 관리 플러그인 | `build.gradle` · `gradle.properties`(빌드 캐시 · 병렬) · CI | CI 초록 · `BuildCacheInputsGuardTest` |

## 3. 순서 — 서비스별로, 되돌릴 수 있게

1. **원문 확인**(§1) — 고칠 판 번호표를 이 문서에 확정한다.
2. **브랜치에서 한 번에 컴파일되게** — Boot · Cloud · Gradle 판을 올리고 컴파일 오류를 없앤다(동작 변경 없이). 단위 시험 3,072 · 가드가 초록일 때까지.
3. **컨테이너 시험 전부** — DB · Kafka · Redis · Mongo · ES 경로(통합 단계 `-PcontainersOnly`).
4. **실습 클러스터에 통째로** — 사이트 한 바퀴(로그인 · 검색 · 장바구니 · 주문 · 결제 · 채팅), 스모크, 그리고 **Redis 캐시 · Kafka 메시지의 옛 판 · 새 판 호환**(롤링 중 두 판이 같이 돈다).
5. **실습 측정** — browse · order 천장, GC(docs/92 X-2 · X-3 · X-14), 가상 스레드(docs/75 §5 를 옮긴 뒤), JDK 21 대 25.
6. **운영** — 배포 전 백업 · 리허설, 한 번에(서비스마다 나누면 두 판의 Jackson · Feign 이 섞인다 — 먼저 실습에서 섞임을 본다).

## 4. 되돌리기

스키마 변경을 이 판 올림에 섞지 않는다(ROLLBACK-SAFE 유지) — 그러면 되돌리기는 이미지 하나(`ops/28 --rollback`). 주의할 것은 **캐시 · 메시지의 직렬화**다: 새 판이 쓴 Redis 값 · Kafka 메시지를 옛 판이 읽지 못하면 되돌린 뒤 캐시를 비운다(`ops/44 flush-cache`) · DLT 를 본다. 이 둘을 4 단계에서 먼저 시험한다.

## 5. 정할 것(사용자)

1. Boot 4 의 어느 줄(4.1 · 4.2 — 원문의 지원 기간으로).
2. JDK — 21 그대로 vs 25(Boot 4 위에서 GC 비교 뒤, docs/92 X-14).
3. 시기 — docs/93 §0-3 의 순서에서 AI 검색(docs/103) · 두 글자 인덱스 · 점검표와의 앞뒤.
4. 판 올림 동안 다른 기능 작업을 멈출지(충돌 · 시험 시간).
