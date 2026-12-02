# 85. 묶음 릴리스 배포 런북 — 10-10 이후 쌓인 수정을 운영에 한 번에

[日本語](85-release-deploy-runbook.md) | **한국어**

> **상태(2026-10-24)** — **배포 끝: 운영은 `4415e498565c`** 입니다(1차 시도는 §7-1). 같은 날 뒤이은 배포(`6501d3fd8e60`)와 2026-10-25 · 26 의 후속 배포 넷(`dc25b0f8a920` · `61f546a8b125` · `d837605d7902` · `d68f0307e979`)에 이어, 2026-11-03 contract 릴리스(`7ef62043a98f` — §8-2)에 이어, 2026-11-19 `64b7c7a38cb2`(JRE 보안 수정) · 2026-11-20 `d8922fc53e0c`(대기 묶음 — 관리 포트 · 서버 인증서 · SMS 2FA)로 지금 운영은 **`d8922fc53e0c`** 입니다(§0 "후속 배포" · "contract 릴리스"). 남은 것은 §8. 이전 운영은 `b7c5053a45e8`(2026-10-10, [docs/72](72-model-refactor-deploy-runbook.ko.md))였습니다. 그 뒤 improve 에 커밋 260여 개가 쌓였습니다. 결제 · 쿠폰 · 아웃박스 결함 수정, 보안(신원 헤더 · Eureka 쓰기 · 보안 헤더), 주문 진행 타임라인(docs/76), 기능 플래그(docs/74), 부하 측정의 CPU 수정(docs/83), 장바구니 화면 오류 수정이 들어 있습니다.
> 📝 §9 는 **적용 끝**(2026-11-19 `64b7c7a38cb2`) · 그 뒤 대기 묶음도 2026-11-20 `d8922fc53e0c` 로 들어갔습니다(§0). 그 뒤 묶음은 2026-11-21 `df51456d317e` · 2026-11-23 `f5c04e958cb7` 로 들어갔고 **점검표는 [§10](#10-대기-묶음-2-점검표--적용-끝2026-11-21-df51456d317e--2026-11-23-f5c04e958cb7)** 입니다 — 다음 묶음도 §10-0(클러스터에 묻기)부터 시작합니다.
>
> **대상 버전**은 이 문서가 들어간 커밋 이후의 improve 최신 커밋입니다(파이프라인 초록, 12자리 SHA). 배포 전에 §0 의 표에 적습니다.
> 되돌릴 수 없는 마이그레이션(ROLLBACK-UNSAFE)은 없습니다. 그래서 **자동 복귀가 켜진 배포**입니다. 다만 user V18 은 중복 행을 지우므로 백업은 필수입니다(§3).

## 0. 기록

| 항목 | 값 |
|---|---|
| 대상 버전(12자리) | `4415e498565c`(1차 `eeecf0344023` 은 복귀 — §7-1) |
| 리허설 날짜 · 결과 | 2026-10-24 06:42 UTC · 운영 백업 사본 03:00 UTC(783MB) · 마이그레이션 `c22cd7bb5990` — **아홉 서비스 통과**(아래) |
| 사전 점검(§2) 날짜 | 2026-10-24 운영 — 출발 버전 그대로, 장바구니 · 배너 · 기획전 0, `pg_trgm` 없음(V21 이 만든다) |
| 백업 폴더(§3) | `~/backups/pre-eeecf0344023-20261024T070609Z` — 5.0G(물리 · 논리 · Mongo `chat` 7 · `migration_marker` 1 · `auto_sequence` 1) |
| 배포 시작 · 끝 · 걸린 시간 | 1차 2026-10-24 `eeecf0344023` — 스모크 3번(429 미발생)으로 자동 복귀(§7-1) · 2차 ~08:25 UTC `4415e498565c` — 끝(자동 복귀 없음) |
| 스모크 | 2차 통과 — 게이트웨이 유입 제한 데우기 941ms |
| 배포 직후 · 확인(§5 · §6) | 아웃박스 FAILED 0 · coupon-rollback · cart-empty DLT 0 · Redis 정리. 스키마 cart 7 · coupon 9 · order 28 · user 18 · catalog 22, 파드 재시작 0 · 메모리 4 ~ 501Mi, 게이트웨이 ClusterIP 8000, 보안 헤더 · font-awesome 0 · 목록 응답에 description 0 · LazyInitializationException 0, ops/05 모두 통과. payment.DLT · order.DLT 의 notification 그룹 6쌍은 배포 전(10-16 ~ 10-22) — 다시 보내지 않는다 |
| 후속 배포(2026-10-24 UTC 저녁) | `6501d3fd8e60` — 알림 NPE(§7-2) · NFKC(catalog V23, [docs/60 §14](60-i18n-audit.ko.md)) · 포트원 일본결제(리디렉션 복귀 · 구매자 이름 · 상점 정보 · 문구, [docs/49 §6](49-payment-providers.ko.md)) · 상품 목록 필터. frontend 이미지 · 번들의 채널 키 · 상점 정보 확인, `/browse` 정상, payment.DLT · order.DLT 8건 그대로(최근 10:32 UTC — 배포 전) · coupon-rollback · cart-empty 0. 배포 뒤 Stripe 새 주문 → "주문 접수" 메일 도착 · payment.DLT 8건 그대로(알림 NPE 수정 확인). 포트원 카드 결제는 결제창이 이니시스 테스트 서버(`devcbt.inicis.com/cbtauth`)로 넘어간 뒤 연결 시간 초과 — PC · 운영 인스턴스 모두 `curl` 15초 초과라 이니시스 쪽(포트원에 문의) |
| 후속 배포 2(2026-10-25 UTC 아침) | `dc25b0f8a920` — 포트원 `customData` 두 번 감쌈(order · frontend) · 체크아웃에서 포트원 숨김(`HIDDEN_METHODS`, 이니시스 회신까지) · 색상을 바꿔도 사이즈 유지 · 포트원 전화번호 숫자만([docs/49 §6](49-payment-providers.ko.md)). 마이그레이션 없음, 253초. 스모크 통과(429 11회), order-service · frontend 이미지 `dc25b0f8a920`, 체크아웃에 포트원 없음 · 색상을 바꿔도 사이즈 그대로, payment.DLT · order.DLT 8건 그대로(최근 2026-10-24 10:32 UTC — 배포 전). 되돌리기 대상 `6501d3fd8e60` |
| 후속 배포 3(2026-10-25 UTC 낮) | `61f546a8b125` — 필터 검색은 개수를 끝까지 세지 않는다(catalog, [docs/83 §2.8](83-load-test.ko.md)) · chat 후속(프로듀서 막힘 상한 5초 · 상담 알림 비동기 실패 · `user-created` earliest) · CSP 강제(frontend, [docs/57 §19](57-remaining-priorities.ko.md)). 마이그레이션 없음, 252초. 스모크 통과(429 15회). `/browse?category=16&price=4_` 와 가격 하한을 1씩 바꿔도 지연 없이 목록(배포 전에는 모두 503 — 개수 세기 42초), 응답 헤더 `content-security-policy` 강제(Report-Only 없음). 되돌리기 대상 `dc25b0f8a920` |
| 후속 배포 4(2026-10-26) | `d837605d7902` — 가격 하한 > 상한("4 ~ 0")은 DB 에 묻지 않고 0건 · 어떤 검색도 개수를 세지 않는다(하위 카테고리 lab equipment 가 늘 503 — 목록 16ms · 개수가 5초 넘음, [docs/83 §2.8](83-load-test.ko.md)). 마이그레이션 없음, 252초. 스모크 통과(429 19회). `subCategory=102` 200 · 0.35초(배포 전 503 · 5.7초), `category=16&lowPrice=4&highPrice=0` 200 · 0.99초. 배포 전 `VACUUM (PARALLEL 0, ANALYZE) product.product` · `product_subcategory`(병렬 VACUUM 은 `/dev/shm` 64MB 로 실패 — 파드에 shm 마운트 없음), 가시 페이지 97,679 / 97,715. 되돌리기 대상 `61f546a8b125` |
| 후속 배포 5(2026-10-26) | `d68f0307e979` — 다른 카테고리의 하위를 고른 조합은 0건 확정(화면은 상위도 바꾸고, 서버는 DB 에 묻지 않는다 — [docs/83 §2.8](83-load-test.ko.md)) · 신원 헤더 enforce(ConfigMap) · Eureka `eureka.server.my-url`(자기 복제 없앰). 마이그레이션 없음. 스모크 통과. `ops/37`: 모드 · 규칙 · 신원 헤더 모두 enforce, ① · ①-2 · ①-3 0, ② 403/200, 인증서 없이 `User-Role: ROLE_ADMIN` 은 403(②-2). 되돌리기 대상 `d837605d7902` |
| contract 릴리스(2026-11-03) | `7ef62043a98f` — order V29 · user V19 열 삭제(ROLLBACK-UNSAFE — `ops/28` 자동 복귀 꺼짐) · catalog V24 `DROP INDEX CONCURRENTLY` + chat Redis 팬아웃([docs/21 §2-1](21-horizontal-scaling.ko.md) — 운영은 `local` 이라 `k8s/70` 미적용 · chat 1개 그대로). 처음 대상 `50ef7995e94d` 는 CI 러너가 멈춰 있던 동안 이미지가 만들어지지 않았다 — 러너를 다시 띄운 뒤 빌드된 `7ef62043a98f`(릴리스 후보 초록 · 그 사이 코드 변경은 chat 뿐). 사전 점검: orderdb 의 30초 넘는 트랜잭션 1 = 10-24 연결이 끊긴 수동 `pg_dumpall`(9일 `idle in transaction` — 끊음, [docs/72 §3](72-model-refactor-deploy-runbook.ko.md)), 그 뒤 세 DB 0 · 출발 order 28 · user 18 · catalog 23. 배포 후: order 29 · user 19 · catalog 24 · 지운 열 0 · `idx_product_name_trgm` 0 · 무효 인덱스 0 · 재시작 0, `PUBSUB NUMSUB chat:stomp-fanout` 1 · 팬아웃 경고 0. 되돌리기 대상 `d68f0307e979`(지운 열을 쓰지 않는다 — `FORCE_UNSAFE_ROLLBACK=1`) |
| 기록 없던 배포(2026-11-12) | `4393c3ddfee1` — cart 재검토(V8) · Kafka 오프셋 earliest · order V30 처리 원장이 이때 운영에 들어갔다. **배포 기록의 "운영 버전" 이 `7ef62043a98f` 로 남아 있었다** — 2026-11-19 에 `ops/32 drift` 가 "cart V8 · order V30 은 적용됐는데 저장소에 파일이 없다" 로 잡아냈다(체크아웃이 운영보다 낡았던 것). 배포 기록은 늘 이 표에 남긴다 |
| JRE 보안 수정(2026-11-19 06:53 UTC) | **`64b7c7a38cb2`** — JRE `17.0.21_9` + `-XX:-UseBASE64Intrinsics`(CVE-2026-114938, B-113) · SLO 지표 다섯 · 앞단 캐시 표시 · 아웃박스 파티션 보존 · 관리자 폼. **마이그레이션 없음**(저장소 최대 = 적용된 값: cart 8 · order 30 · user 19 · coupon 9 · pay 7 · catalog 24) → 마이그레이션 리허설 생략, 자동 복귀 켬. 301초 · 스모크 통과 4/0(게이트웨이 health · 폴백 503 · 유입 제한 429 21회 · 카탈로그 200) · 파드 재시작 0. 확인: `java -version` **Temurin-17.0.21+9** · 세 서비스 명령줄에 그 옵션 · 사이트 200 · 아웃박스 보존 로그 1회. 되돌리기 대상 `4393c3ddfee1`. 배포 전 백업 `~/backups/pre-64b7c7a38cb2-20261119T062005Z`(물리 5.4G · 논리 318M · Mongo chat 7) |
| 대기 묶음 릴리스(2026-11-20 16:06 UTC) | **`d8922fc53e0c`** — 프론트 nginx `1.30.7`(B-114) · SMS 2단계 인증(user V20 · notification V12) · 보안 남은 일 ①~⑦(user V21) · user 아웃박스 묶음 발행 · **관리 포트 9180**(B-119) · **서버 인증서를 서비스마다**(B-121) · 실습 ES 문서. 배포 **전**: `ops/38`(eureka-server 신원 새로 · gateway · config-server 를 새 SAN 으로) → `ops/28` 이 그래도 멈췄다(cert-manager 가 맡은 열 개에 `metrics.ecommerce.svc.cluster.local` 이 없었다) → `ops/39 apply`(k8s/96 의 dnsNames 가 바뀌어 Certificate 열셋 재발급 · Reloader 가 차례로 재시작). 17초 · 스모크 통과 4/0(health 를 **관리 포트 19180** 으로 본다 · 429 10회) · 파드 16개 재시작 0. 확인: user **21** · notification **12** · cart 8 · coupon 9 · order 30 · catalog 24(이번 릴리스에 catalog 마이그레이션 없음 — ⚠️ `product.flyway_schema_history` 를 봐야 한다, `public` 의 5 는 옛 기록), nginx **1.30.7**, 파드 안 `https://localhost:9180/actuator/health` UP, `CN=order-service` + SAN 셋(metrics 이름 포함), `ops/37-check-mtls.sh` enforce · ① · ①-2 · ①-3 0 · 403/200/403, 사이트 200, DLT 늘지 않음. ⚠️ **배포 뒤 21분간 서비스 지표가 끊겼다** — 옛 지표 에이전트가 앱 포트를 긁어 404(`up=0` 11개)였고, `metrics-agent` 재적용 · 재시작으로 고쳤다(그 뒤 `count(up{job="spring-actuator"})` **11** · `up == 0` 0 · `ServiceDown` 없음 — ⚠️ 재시작 직후에 세면 옛 타깃의 `up=0` 이 5분 staleness 창에 남아 22 · DOWN 11 로 보인다)(B-119 의 "배포 **곧바로**" 가 이것이다 — `ops/28` 은 ConfigMap 이 이미 새 규칙이라 경고하지 않았다: **파드가 옛 설정을 쥐고 있는 경우를 보지 않는다**). 저널에 `ok` 두 줄(15:54 · 16:06 — 두 번 돌렸다, `--rollback` 은 253번째 줄이 같은 버전을 건너뛰어 `64b7c7a38cb2` 를 잡는다). `ops/62 drift`: 클러스터에만 `REACT_APP_PAYPAL_CLIENT_ID`(읽는 곳 없음 · B-51 위반이라 클러스터에서 지웠다) · `SPRING_DATA_REDIS_PASSWORD`(암호문에는 주석으로만 있었다 — 첫 `encrypt` 때 빠졌다, 넣는 일은 docs/57 §24-1). 되돌리기 대상 `64b7c7a38cb2` |
| 후속(2026-11-21 07:22 UTC) | `e6fc32f07520` — gateway 로그인 해제 로그 · 지표 등. **이 줄은 2026-11-23 에 뒤늦게 적었다** |
| 대기 묶음 2(2026-11-21 15:22 UTC) | **`df51456d317e`**(태그 `prod/20261121-1522-df51456d317e`) — §10-1 의 묶음 전부(신뢰성 1 ~ 3단계 · delivery V5 · 5단계 12 ~ 15 · Feign 브레이커 · 메일 아웃박스 · 필터 메뉴 · 7단계 · chat 출처 · 데모 계정 꺼짐). 배포 전 `ops/02` 를 빠뜨려 `delivery-resync.DLT` 가 없었다(2026-11-23 만듦). 원격 노드 NotReady 라 frontend 둘 다 Ampere. **관측 스택을 recreate 하지 않았다**(2026-11-23 에 함) |
| 문서 · ops 배포(2026-11-23 05:46 UTC) | **`f5c04e958cb7`**(태그 `prod/20261123-0546-f5c04e958cb7`) — 이미지 코드는 `df51456d317e` 와 같다. 확인: 이미지 14 · 재시작 0 · delivery 5 · user 21 · cart 8 · coupon 9 · order 30 · DLT 셋 0 · 지표 11 · 아웃박스 지연 다섯 · 원격 파드 → API 401 · 200 × 20. 뒤처리: `--force-recreate prometheus loki`(`HighP99Latency` 새 식 확인) · frontend 하나 지워 Ampere · 집으로 · 고아 `ops/28` 둘 끝냄 |
| catalog · cart 배포(2026-11-25 01:59 UTC) | **`60062dd5c688`**(태그 `prod/20261125-0159-60062dd5c688`) — catalog: 앞단 캐시 표시는 JSON 응답에만(`*/*` 에 고른 CBOR 는 no-store — `b07e60e79`) · ES 이름 검색을 관련도 순서로 · 안 쓰는 ES 조회 삭제, cart: 한 번의 구매에서 catalog 호출 7 → 5(`90e4d6d5e`) · 장바구니가 catalog 를 부르는 동안 DB 커넥션을 쥐지 않음(`a50b0ee2d`). **마이그레이션 없음.** ⚠️ 배포 전 백업을 빠뜨려 배포 뒤에 떴다(마이그레이션이 없어 되돌리기는 이미지만 — 전날 03:00 UTC 자동 백업도 있었다). 확인: 바깥에서 `Accept: */*` → `application/cbor` · `no-store`, 브라우저 Accept → JSON · `public, s-maxage=30`. 이어서 Cloudflare 캐시 규칙 켬(§9-4 — 식의 경로 앞 공백 사고, docs/91 §2-9) → MISS → HIT · `*/*` 도 캐시에서 JSON · 탐침 · 재고 BYPASS |
| catalog 배포(2026-11-26 11:04 UTC) | **`24d3bd9c8167`**(태그 `prod/20261126-1104-24d3bd9c8167`) — catalog: SKU → 색상 연관을 배치로(`@BatchSize(100)`, `24d3bd9c8`) — `/api/products/info` · `/api/cart/info` 가 SKU 마다 색상 SELECT 를 냈다(상품 20개: SQL 48 → 9 · 26 → 7; 실습 order 에서 catalog 요청당 CPU 6 ~ 15% 감소 — docs/91 §4-1-1) · ES 이름 검색 `cross_fields` + `AND`(운영은 ES 가 없어 영향 없음). **마이그레이션 없음.** 배포 전 백업(docs/72 §3, tmux) 뒤 `ops/28 local 24d3bd9c8167` — `latest` 는 체크아웃(`bd36c802`, 문서 · 실습 스크립트만 더 있음)이 달라 멈췄다 |
| 검색 화면 배포(2026-11-26 17:03 UTC) | **`ff79a3e91dc4`**(태그 `prod/20261126-1703-ff79a3e91dc4`) — 상품 목록 `/browse` 운영 녹화의 셋(`a0e2015fb`): 사이즈 · 색상 메뉴의 빈 값(NULL · '')을 catalog 메뉴 질의 · 화면 둘 다에서 뺀다(예전에는 이름 없는 체크박스 → `?size=null` 로 0건 · 메뉴가 빔) · 끊은 요청(axios `Request aborted`)은 오류 알림을 띄우지 않는다 · 옆 메뉴 고정은 카테고리 버튼 줄의 지금 위치로(버튼 위에 겹치던 것). catalog · frontend 이미지(그 밖은 코드 같음 — ops/53 판정 · docs/91 은 이미지 밖), 마이그레이션 없음. 배포 뒤 사용자가 운영 화면에서 검색 수정 확인 |
| JDK 21 · 검색 · 첫 힙 배포(2026-11-28 12:21 UTC) | **`82c1c75e228b`**(태그 `prod/20261128-1221-82c1c75e228b`, 296초, 직전 `ff79a3e91dc4`) — 모든 자바 서비스 JRE **17.0.21 → 21.0.13**(docs/75 — 실습 퇴행 점검 §6 뒤) · 첫 힙 = 최대 힙(`-XX:InitialRAMPercentage`, docs/92 §5-3-2) · catalog 홈 COUNT 제거 · 필터 메뉴 파드 메모리 캐시 · 짧은 이름 검색어 1초 상한 → 200 `searchTimedOut`(docs/91 §2-9-2) · frontend 검색창 수정(다른 세션 `b354cce43`) · 안내 문구. 마이그레이션 없음. 배포 전 백업 `pre-c0fdfb200737-20261128T084953Z`(같은 날 — 커밋 이름은 다르고 이미지 코드는 같다). 스모크 4 통과 · 0 실패(429 19/70), 배포 전 백업 정리 지움 2 · 남김 6 · 디스크 77%. 배포 뒤: 재시작 0 · 파드 메모리 454 ~ 616Mi(첫 힙 = 최대라 전보다 크다 — 768Mi 서비스는 하루 뒤 `OOMKilled` 확인) · gateway GC 정지 0(부하 없음). ✅ 파드 안 `java -version` **Temurin-21.0.13+9** · 엔트리포인트에 `-XX:InitialRAMPercentage`(배포 61분 뒤 user-service 파드). 남은 확인: 하루 뒤 재시작 · gateway Full GC · 일주일 뒤 `ops/61` 평시 GC 기준값 |
| 검색 기록 · 헤더 카테고리 배포(2026-11-29 01:14 UTC) | **`2107e61454c5`**(태그 `prod/20261129-0114-2107e61454c5`, 266초, 직전 `82c1c75e228b`) — catalog V25 · gateway · frontend: 검색 기록 수집(docs/103 단계 0 — `search-performed` 토픽) · 헤더 검색창 카테고리(`d126720e9`) · 휴대폰 검색창 · JDK 21 8시간 결과 문서. `ops/29` PITR 고침은 커밋에 들었지만 **운영에 적용하지 않았다**(스크립트만 — 실습 훈련 뒤). 스모크 4 통과 · 배포 전 백업 정리 지움 1 · 남김 6 · 디스크 75%. 배포 뒤 사용자가 휴대폰에서 카테고리 아래 선택이 1초 안에 보이는 것 확인. 남은 확인: `ops/02` 를 배포 전에 돌렸는지 · `catalog_search_log_events_total{result="accepted"}` 증가 · `product.search_term_daily` 0 아님 · JDK 21 하루 뒤(재시작 · `OOMKilled` · gateway Full GC) |

## 1. 무엇이 바뀌나

### 1-1. 스키마 — 모두 더하기만 한다(열 · 표 · 인덱스)

| 서비스 · DB | 마이그레이션 | 하는 일 | 되돌리기 |
|---|---|---|---|
| cart · `cartdb` | V6 · V7 | 처리 원장 `cart.processed_event`(장바구니 비우기 멱등) · `processed_at` 인덱스 | 이미지만 |
| catalog · `productdb` | V19 ~ V22 | `processed_at` 인덱스, `product(category_id, product_id)`, **`pg_trgm` 확장** + 살아 있는 상품 부분 인덱스 둘, 외래 키 열 인덱스 넷 | 이미지만 |
| coupon · `coupondb` | V6 ~ V9 | `used_order_id` · `payment_order_id` · `payment_until`(널 허용 열), `(user_id, status)` 인덱스 · 겹치던 `idx_coupon` 삭제, `processed_at` 인덱스 | 이미지만 |
| order · `orderdb` | V26 ~ V28 | `create_key`(멱등 키) + 부분 유니크, `payment_attempt` · `payment_attempt_until`, `order_product(order_id)` 인덱스 | 이미지만 |
| user · `userdb` | V17 · V18 | `scheduler_lock` 표, **리뷰 · 찜 중복 정리(행 삭제)** + 유니크 | 이미지만(지운 행은 백업에서) |

chat · pay · notification · delivery 의 스키마는 그대로입니다. 마지막 마이그레이션 커밋은 2026-10-20 이고, 2026-10-21 리허설(운영 사본)에서 아홉 서비스 모두 통과했습니다. 그때 catalog V18 → V22 가 19초, user V18 의 중복은 0 이었습니다.

### 1-2. 서비스 사이의 계약 — 순서가 있지만 ops/28 은 보장하지 않는다

`ops/28` 은 1단계에서 게이트웨이를 뺀 **모든 서비스를 한꺼번에** 올리고, 2단계에서 게이트웨이를 올립니다. 그래서 "coupon · cart 를 order 보다 먼저" 는 지켜지지 않습니다. 단일 노드라 롤링 창은 몇 분이고, 그 사이 생길 수 있는 일은 아래와 같습니다. **배포 직후(§5) 확인으로 대신합니다.**

| 바뀐 것 | 창 안에서 생길 수 있는 일 | 배포 직후 할 일 |
|---|---|---|
| `coupon-rollback` Avro v2(orderId) | 옛 coupon 파드가 v2 를 못 읽어 `coupon-rollback.DLT` 로 | DLT 를 원래 토픽으로 다시 보낸다(§5-2) |
| `cart-empty` Avro v3(orderId) | 옛 cart 파드가 못 읽어 `cart-empty.DLT` 로 | 같다 |
| order 아웃박스의 새 행 종류 `product-update` · `cart-empty` · `order-status` | 옛 order 파드의 릴레이가 모르는 종류라 FAILED | `STARTED` 로 되돌린다(§5-1) |
| 쿠폰 결제 잡기 `/api/coupon/internal/payment-claim` | 옛 coupon 이 404 → order 는 예전처럼 통과 | 없음 |
| 쿠폰 견적 본문(장바구니) | 옛 coupon 은 본문을 무시하고 예전처럼 읽는다 | 없음 |
| 쿠폰 `EXPIRED` 결과 | 옛 order 가 몰라 "쿠폰을 확인하지 못해" 로 막는다(잠깐) | 없음 |
| config-server 의 Bus 제거 + 매니페스트의 버스 끄기 env 삭제 | 옛 이미지에 새 매니페스트면 health DOWN — 이미지와 매니페스트가 같은 배포라 생기지 않는다 | 없음 |

### 1-3. 동작이 바뀌는 것(사용자 · 운영자가 알아챌 수 있는 것)

- **장바구니**: 장바구니가 없는 사용자의 오류 화면이 사라집니다.
- **로그인 · 계정**
  - 관리자 잠금 · 만료가 비밀번호와 소셜 로그인도 막습니다.
  - 2FA 켜기는 최근 로그인 10분 안에만 됩니다.
  - 로그인 실패 잠금은 Redis 로 옮겼습니다. 지금 잠긴 계정은 배포로 풀립니다.
  - 알림 설정 변경이 처음으로 DB 에 저장됩니다. 예전에 바꾼 줄 알던 설정은 기본값으로 보입니다.
- **가입 확인 메일 링크 · 소셜 로그인 시작**: 지금은 404 이고, 배포로 고쳐집니다.
- **주문 · 결제**
  - 이미 결제된 주문의 두 번째 결제를 거절합니다.
  - 주문당 결제창은 하나만 열립니다(다른 탭은 10분 동안 거절).
  - 무통장 입금 대기는 고객당 3건까지입니다.
  - 체크아웃 금액은 catalog 의 지금 값으로 다시 맞춥니다.
- **상품 목록 응답**: 카드 필드만 실립니다(설명 등은 상세에만). 첫 화면 구성은 파드 메모리에 30초 머뭅니다. 목록 · 검색 카드의 별점은 캐시 만료(30 · 60분)까지 옛 값입니다.
- **프론트엔드**: 보안 헤더가 붙습니다(CSP 는 Report-Only). Font Awesome CDN 을 뺐습니다.
- **로그**
  - 서비스 메서드마다의 `executed in N ms` 줄과 게이트웨이의 요청 경로 INFO 줄이 사라집니다.
  - JVM 기동 때 스토어 비밀번호가 로그에 찍히지 않습니다(`JAVA_TOOL_OPTIONS` 에서 뺐다).
- **메모리**: JVM 최대 힙이 컨테이너 한도의 25% → 50% 입니다.

## 2. 사전 점검 — 운영 DB, 읽기 전용

개수만 봅니다. 사용자 id · 이메일은 출력하지 않습니다.

```bash
# 운영 인스턴스에서 실행한다 — 실습 클러스터가 아니다(`hostname` · `kubectl config current-context` 로 먼저 본다).
# `!` 를 쓰지 않는다 — 대화형 bash 는 큰따옴표 안의 `!~` 를 이전 명령으로 바꾼다(history expansion).
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }
# 지금 적용된 버전 — 출발점(cart 5 · catalog 18 · coupon 5 · order 25 · user 16)이 아니면 멈춘다.
# catalog 의 이력은 product 스키마에 있다(public 의 V5 는 옛 기록).
for db in cartdb coupondb orderdb userdb chatdb paydb notificationdb deliverydb; do
  echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"

# cart: 주문이 막힐 장바구니 줄(수량 1 ~ 1000 밖) — 0 이어야 한다(2026-10-21 운영 0)
q cartdb "select count(*) from cart.cart_product where cart_id is not null and (qty < 1 or qty > 1000)"

# catalog: 배너 · 기획전 링크가 http(s) · '/…' 밖이면 화면이 막는다 — 0 이어야 한다
q productdb "select count(*) from content.banner where link_url is not null and link_url <> '' and not (link_url ~ '^(https?://|/)')"
q productdb "select count(*) from content.event  where link_url is not null and link_url <> '' and not (link_url ~ '^(https?://|/)')"

# catalog: pg_trgm 을 DB 소유자(product)가 만들 수 있는가 — 이미 있으면 바로 끝난다
q productdb "select extname from pg_extension where extname = 'pg_trgm'"
```

**리허설(권장)**: 그 사이 운영 데이터가 늘었으니, 가장 최근 운영 백업 사본으로 한 번 더 돌립니다.
— 그 사본을 올린 PostgreSQL 에 대상 버전의 Flyway 를 돌려 아홉 서비스 통과 · ROLLBACK-UNSAFE 없음 · user V18 중복 수를 봅니다.

**리허설 기록(2026-10-24, 운영 백업 03:00 UTC)** — 그 뒤 마이그레이션 파일은 바뀌지 않았으므로 대상 버전이 `c22cd7bb5990` 보다 뒤여도 이 결과가 그대로 맞습니다.

| 서비스 · DB | 버전 | 걸린 시간 | 건수가 바뀐 표 |
|---|---|---|---|
| cart · `cartdb` | V5 → V7 | 6.2초 | `cart.processed_event` 새 표(0) |
| catalog · `productdb` | V18 → V22 | 23.9초(Flyway 17.8초 — 인덱스) | 없음(이력 표만) |
| coupon · `coupondb` | V5 → V9 | 6.2초 | 없음 |
| order · `orderdb` | V25 → V28 | 6.2초 | 없음 |
| user · `userdb` | V16 → V18 | 6.2초 | `users.scheduler_lock` 새 표(0) — **V18 이 지운 중복 0줄** |
| chat · pay · notification · delivery | 그대로 | 각 6초 | 없음 |

- ROLLBACK-UNSAFE 없음, 실패한 이력 0. 6초대는 Flyway 컨테이너 기동이 대부분입니다.
- 장바구니 없는 줄 14개(수량 0, 2026-10-21 과 같다)는 아무도 읽지 않습니다 — 지우기는 선택.
- productdb 의 `public.flyway_schema_history`(V5)는 옛 기록입니다 — Flyway 는 `product` 의 것만 봅니다.

## 3. 배포 전 준비

### 3-1. 백업 — 필수

user V18 이 중복 리뷰 · 찜 행을 지웁니다. 매일 백업(03:00 UTC)과 별도로, 배포 직전에 하나 더 뜹니다. 명령은 [docs/72 §3](72-model-refactor-deploy-runbook.ko.md#3-백업--필수) 그대로입니다(물리 · 논리 · Mongo). 폴더는 `~/backups/pre-<대상 버전>-<시각>` 으로 하고, §0 에 적습니다.

### 3-2. 토픽 — `ops/02`

```bash
./ops/02-create-dlt-topics.sh
```
- `order-timeline` 을 **컴팩션**으로 만듭니다(docs/76 §3-1). 안 만들면 프로젝션이 delete 정책으로 자동 생성해, 보존 기간 뒤 타임라인이 사라집니다.
- saga-projection 의 입력 토픽(`order` · `payment` · `order-status`)이 없으면 만듭니다.
- 비밀이 실리는 `outgoing-mail` 에는 짧은 보존을 겁니다.

### 3-3. 서비스 신원 — `ops/38`

```bash
./ops/38-issue-service-identities.sh --only gateway-server   # 신원 헤더는 게이트웨이 CN 에서만(docs/57 §16)
./ops/38-issue-service-identities.sh --only config-server    # config-server 신원이 새로 생겼다 — 없으면 ops/28 이 멈춘다
```
(cert-manager 를 쓰면 ops/39.)

### 3-4. 지킬 것

- **대상 버전의 이미지가 GHCR 에 있어야 합니다.** CI 가 그 커밋의 파이프라인을 초록으로 끝냈는지 봅니다 — `ops/28` 도 첫 단계에서 이미지가 있는지 확인하고, 없으면 클러스터를 건드리기 전에 멈춥니다.
- 배포 중에는 관리자 작업(상품 · 쿠폰 · 공지 편집)을 멈춥니다. 옛 파드와 새 파드가 섞여 있습니다.
- 디스크 여유를 확인합니다. 전 서비스의 새 이미지를 받습니다: `df -h /`

## 4. 배포

인스턴스에서 손으로 합니다(운영 배포 러너 `oci-ampere` 는 아직 없습니다 — docs/72 §4-2).

```bash
cd ~/ecommerce-msa
git fetch origin main
git switch --detach <대상 버전>          # 매니페스트도 그 커밋의 것으로
./ops/28-deploy.sh --report              # 지난 배포의 환경 이름(local)과 직전 버전(b7c5053a45e8) 확인
./ops/28-deploy.sh local <대상 버전> --dry-run
./ops/28-deploy.sh local <대상 버전>
```

- 1단계에서 게이트웨이를 뺀 서비스가 다 뜨는 동안, 각 서비스가 자기 마이그레이션을 적용합니다. catalog 의 인덱스 생성은 운영 상품 수(200만)에서 수십 초입니다 — 2026-10-21 운영 사본 리허설에서 V18 → V22 가 19초. 기동 프로브(5분) 안이고, 그동안 상품 쓰기만 기다립니다.
- 2단계에서 게이트웨이를 올리고, 스모크(`ops/06`)를 돌립니다. 스모크가 실패하면 `b7c5053a45e8` 로 **자동 복귀**합니다(§7).
- 게이트웨이 Service 가 LoadBalancer → ClusterIP 로 바뀝니다(B-85). 바깥은 터널로만 들어옵니다.

## 5. 배포 직후 — 10분 안에

### 5-1. 아웃박스 — 옛 릴레이가 FAILED 로 찍은 새 종류의 행

(`q` 는 §2 의 함수입니다.)

```bash
q orderdb "SELECT event_type, count(*) FROM orders.payment_outbox_event WHERE outbox_status = 'FAILED' GROUP BY 1"
q orderdb "UPDATE orders.payment_outbox_event SET outbox_status = 'STARTED'
            WHERE event_type IN ('product-update', 'cart-empty', 'order-status') AND outbox_status = 'FAILED'"
```
다시 보내도 안전합니다. 받는 쪽(catalog · cart · saga-projection)이 eventId 로 중복을 거릅니다. 위 세 종류 밖의 FAILED 는 이번 배포와 무관합니다 — 그 행은 `OrderOutboxRowFailed` 경보로 따로 봅니다.

### 5-2. DLT — 롤링 창에 옛 파드가 못 읽은 메시지

```bash
for t in coupon-rollback.DLT cart-empty.DLT payment.DLT order.DLT; do ./ops/56-dlt-replay.sh list "$t"; done
# 파티션마다 최근 건 — 자리 · 키 · 원래 자리 · 실패한 그룹 · 예외. 이번 배포 시각의 것만 고른다.
./ops/56-dlt-replay.sh replay coupon-rollback.DLT <파티션> <오프셋|시작-끝>           # 무엇을 보낼지 보이기만
APPLY=1 ./ops/56-dlt-replay.sh replay coupon-rollback.DLT <파티션> <오프셋|시작-끝>   # 보낸다 — 바이트 그대로 · 원래 파티션
```
콘솔 도구로 다시 보내지 않습니다(Avro 가 깨진다). 원래 토픽의 **모든 컨슈머 그룹**이 다시 받습니다. 그래서 다시 보내는 것은 받는 쪽이 멱등인 `coupon-rollback` · `cart-empty`(처리 원장 · eventId)만입니다. `payment.DLT` · `order.DLT` 는 다시 보내지 않고 아래처럼 원인별로 처리합니다(결제 응답을 다시 보내면 다른 그룹이 한 번 더 처리할 수 있다 — ops/56 주석).
- `payment.DLT` 에 delivery 그룹 레코드가 있으면, 그 주문은 배송이 만들어지지 않은 것입니다. 관리자 배송 복구로 채웁니다(PAID · PROCESSING 주문만).
- `order.DLT`(결제 요청)에 레코드가 있으면, 그 주문은 결제가 시작되지 않았거나 결제됐는데 주문이 결제 전입니다. 경보 `OrderPaymentUnconfirmed` · order 로그 "결제 대사" 로 주문을 찾아 결제 제공자 콘솔과 맞춥니다.

### 5-3. Redis — 옛 영구 상품 캐시

products 캐시는 이제 30분 만료 · 키 접두사입니다. 옛 영구 키를 한 번 지웁니다(다음 조회가 다시 채운다).
```bash
kubectl -n redis exec deploy/redis -- sh -c 'export REDISCLI_AUTH="$REDIS_PASSWORD";
  redis-cli --scan --pattern "products::*" | xargs -r -n 200 redis-cli del >/dev/null; echo done'
```

## 6. 배포 후 확인

### 6-1. 스키마
```bash
for db in cartdb coupondb orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"
# 기대: cart 7 · coupon 9 · order 28 · user 18 · catalog 22 (chat · pay · notification · delivery 는 그대로)
```

### 6-2. 화면 — 한 바퀴

| 확인 | 기대 |
|---|---|
| 장바구니가 없는 계정으로 장바구니 열기 → 상품 담기 → 마지막 줄 빼기 | 오류 화면 없이 "비어 있음" |
| `https://www.ysyproject.com/user-service/registrationConfirm?token=x` | 실패 화면으로 리다이렉트(404 아님) |
| 소셜 로그인 시작 | 제공자 화면으로 간다 |
| 주문 → 카드(테스트) · PayPal(샌드박스) · 무통장 | 결제 완료, 주문 상세에 "진행 기록"(docs/76) |
| 위 결제 동안 브라우저 개발자 도구 콘솔 | CSP 위반 보고가 없다(있으면 그 출처를 정책에 더한다 — §8) |
| 홈 · 검색 · 기획전 카드 | 사진 · 가격 · 할인 · 재고 배지 · 색 견본이 예전처럼 |

### 6-3. 명령으로

```bash
kubectl -n ecommerce get pods                                         # 재시작 · OOMKilled 없음
kubectl -n ecommerce top pods                                         # 힙 50% — 한도에 닿는 서비스는 JVM_MAX_RAM_PERCENTAGE(예: 45)
kubectl -n ecommerce get svc gateway-server                           # ClusterIP · 포트 8000 만
curl -sI https://www.ysyproject.com/ | grep -iE 'x-frame-options|content-security-policy-report-only|strict-transport'
curl -s https://www.ysyproject.com/ | grep -c font-awesome            # 0
curl -s 'https://www.ysyproject.com/catalog-service/api/search?page=1&pageSize=1' | grep -c '"description"'   # 0 — 목록은 카드 필드만
for d in order-service cart-service; do kubectl -n ecommerce logs deploy/$d --since=30m | grep -c LazyInitializationException; done   # 0
kubectl -n ecommerce logs deploy/catalog-service --since=30m --tail=-1 | grep -cE '검색 질의 시간 초과|검색 연결 소켓 읽기 시간 초과'    # 0
./ops/05-check-observability.sh                                       # 서비스 지표 11개 up · node-textfile up
```

## 7. 실패하면

- **스모크 실패**: `ops/28` 이 `b7c5053a45e8` 로 자동 복귀합니다. 마이그레이션은 모두 더하기만 해서 옛 이미지가 그대로 뜹니다(리허설로 확인). 복귀 뒤에는 새 종류의 아웃박스 행(§5-1)이 옛 릴레이에 의해 FAILED 가 됩니다 — 다시 올릴 때 같은 UPDATE 를 합니다.
- **한 서비스만 뜨지 않음**(롤링이 멈춤): 옛 파드가 계속 돕니다. `ops/28` 이 출력한 기동 오류를 보고, 고친 이미지로 다시 배포합니다.
- **user V18 로 지운 행이 필요함**: §3-1 의 논리 덤프에서 그 표만 되살립니다.

### 7-1. 1차 시도(2026-10-24) — 스모크 3번 "429 미발생" 으로 자동 복귀

- **무엇**: 이미지 · 마이그레이션 · 2단계 게이트웨이까지 뜬 뒤, 스모크 3번(같은 손님의 동시 70발 → 429 가 하나라도)이 429 를 받지 못했다. 나머지(게이트웨이 health · 폴백 503 · 카탈로그 200)는 통과.
- **왜**: 이번 릴리스에서 게이트웨이의 Redis 명령 타임아웃이 60초(Lettuce 기본) → 500ms 가 됐다(B-84). 넘긴 유입 제한 명령은 **통과**(fail-open)다. 막 뜬 게이트웨이의 첫 명령들은 연결 · AUTH · 스크립트 적재(EVALSHA → NOSCRIPT → EVAL)를 함께 치르고, 전 서비스가 한꺼번에 뜬 단일 노드에서 그것이 상한을 넘었다. 예전에는 60초를 기다려 429 가 났다. 재현(실제 게이트웨이 + 실제 Redis, 개발 기계): 데우기 없이는 기동 직후 첫 70발 중 **57발이 통과**(버스트 40).
- **고친 것**: 게이트웨이가 readiness 전에 유입 제한 스크립트를 한 번 실행한다(`RateLimiterWarmup` — 손님과 겹치지 않는 키, Redis 에 닿지 못하면 경고만 하고 뜬다). 같은 재현에서 첫 70발 중 정확히 40발 통과 · 30발 429. 스모크 3번은 429 가 없으면 3초 뒤 한 번만 다시 쏘고, 결과마다 코드별 수를 남긴다(제한이 빠진 게이트웨이는 다시 쏴도 429 가 없다). 테스트 `RateLimiterLiveTest`(컨테이너 — 데우기를 빼면 실패).
- **같은 일은 손님에게도**: 배포 · 재시작 직후 몇 초는 유입 제한이 없었다. 운영 b7c5053 은 반대로 Redis 가 잠깐 끊기면 모든 요청이 최대 60초 멈춘다.
- **다시 배포할 때**: 대상 버전은 이 수정이 들어간 커밋(CI 초록). §2 · §3 은 다시 하지 않아도 된다(마이그레이션 파일 그대로 · 백업은 오늘) — §4 부터. 복귀가 남긴 아웃박스 FAILED 행은 §5-1 의 UPDATE 가 함께 처리한다.

### 7-2. 배포 뒤 발견(2026-10-24) — 주문 · 결제 안내 알림이 만들어지지 않았다

- **무엇**: `order.DLT` · `payment.DLT` 에 notification 그룹(`notification-order` · `notification-payment`)이 쌍으로 쌓였다 — 10-16 ~ 10-22 에 6쌍(b7c5053), 배포 뒤 Stripe 주문 2건으로 8쌍. `ops/56 list` 의 원인 사슬: `BatchListenerFailedException → NullPointerException`.
- **왜**: 알림 메일 제목을 지역 언어로 바꾸는 줄이 `Locale.forLanguageTag(locale)` 였다. 지역(`notification_preference.region`)은 **전화번호를 인증해야** 채워져서, 인증하지 않은 사용자는 `locale` 이 null → NPE. 그 줄이 메일 실패를 막는 try 밖이라 **알림 생성 전체**가 실패했다(메일 수신을 켠 사용자의 주문 · 결제 · 배송 · 쿠폰 · 재입고 안내 모두).
- **고친 것**: 지역을 모르면 제목은 그대로 · 메일 언어는 기본값, 메일 준비 전부를 try 안으로(알림은 메일과 상관없이 만든다), 경고 로그에 예외 메시지 대신 클래스 이름(`NotificationMailLocaleTest` — 되돌리면 실패). ~~다음 배포에 들어간다.~~ → ✅ 같은 날 `6501d3fd8e60` 으로 적용(§0 "후속 배포" — 새 주문의 "주문 접수" 메일 도착).
- **쌓인 DLT**: 다시 보내지 않는다(원래 토픽의 모든 그룹이 다시 받는다). 놓친 안내는 주문 8건 — 필요하면 관리자 공지로.

## 8. 며칠 뒤 — 관찰을 거친 다음 단계

| 언제 | 할 일 | 근거 |
|---|---|---|
| 배포 다음 날 | `SINCE=24h ./ops/37-check-mtls.sh` 의 ①-3 이 0 이면 `INTERNAL_AUTH_IDENTITY_MODE=enforce` → `ops/28 --config-only` + 백엔드 재시작 → ②-2 가 403 — ✅ 2026-10-26 ①-3 0(SINCE=24h) → ConfigMap enforce — 적용 끝(`d68f0307e979`, ②-2 403) | docs/57 §16 "신원 헤더" |
| 배포 다음 날 | `kubectl -n ecommerce logs deploy/eureka-server --since=24h \| grep -c '\[eureka write\]'` 가 0 이면 `EUREKA_WRITE_AUTH_MODE=enforce` → `--config-only --restart eureka-server` — 2026-10-26: 1건(서버의 자기 복제 `peerreplication/batch` — `my-url` 로 고침, docs/57 §16), 그 이미지(`d68f0307e979`, 2026-10-26) 배포 뒤 다시 하루 — ✅ 2026-10-30 0건 → ConfigMap enforce — 적용 끝(16:51 UTC `907b06ab` `--config-only --restart eureka-server`: 로그 `mode=ENFORCE (CA 읽음)` · 10분 `[eureka write]` 0 · 서비스 파드 재시작 0) | docs/57 §16 "Eureka 쓰기" |
| 결제 한 바퀴 뒤 | CSP 위반이 없으면 frontend nginx 의 `Content-Security-Policy-Report-Only` → `Content-Security-Policy`(다음 frontend 이미지) — ✅ 2026-10-25 콘솔 위반 0(카드 · PayPal · 무통장) → `61f546a8b125` 로 강제 적용 끝(응답 헤더 확인) | docs/57 §19 |
| 배포가 안정된 뒤 | `LOCAL_KEY_STORE_PASSWORD` 교체 — `./ops/59-rotate-store-password.sh` check → apply(스토어 비밀번호만 · 키 그대로 · 하나씩 재시작) → 하루 뒤 cleanup. 옛 비밀번호가 지난 로그에 남아 있다 — ✅ 2026-10-25 10:21 UTC apply(스토어 27 · 사본 14 · 13개 재시작 0 · ops/37 403/200), cleanup ✅ 2026-10-26(사본 21개 삭제 — Secret 14 · certs/ 6 · 20-secret.yaml). ⚠️ 모든 파드가 다시 떠서 identity · Eureka enforce 의 24시간 창은 10-26 11시 UTC 부터 | docs/57 §16 "스토어 비밀번호" |
| 1주일쯤 뒤 | contract 릴리스: order `order_address.order_id` · `orders.tax_price`, user `lock_expires_at` · `failed_login_attempts` 열 삭제(ROLLBACK-UNSAFE 선언) + catalog 옛 이름 인덱스(V21 `idx_product_name_trgm`) 삭제 — 2026-10-31 커밋(order V29 · user V19 · catalog V24), **적용 끝 2026-11-03 `7ef62043a98f`**(§0): 절차 §8-2 | docs/72 §7 |
| 배포 뒤 한 번 | 운영 b7c5053 기간에 경보 없이 지나갔을 수 있는 "파드마다 첫 건" — 로그의 '이중 결제' · DLT 토픽을 훑어본다 | B-101 |
| 판단 뒤(작업 여부를 정한 다음) | 드문 가격 필터 검색의 503 없애기 — 상품마다 화면 가격(상시 할인 · 기획전 적용)의 최저 · 최고를 열로 두고(사이즈 가격 · 할인 · 기획전이 바뀔 때 갱신) `(category_id, 최저가)` 인덱스로 후보를 먼저 좁힌다. 비용: 마이그레이션(열 · 인덱스 추가, 운영 200만 건 채우기) · 갱신 경로 · 테스트. 그 전까지는 맞는 상품이 아주 드문 가격대에서 5초 상한 503 — 화면은 "サーバーが一時的に応答していません" 안내(2026-10-26 운영 10분에 `검색 질의 시간 초과` 2건). 하한 > 상한 · 개수 세기는 `d837605d7902` 에서 이미 해결. 이행 계획 §8-1 | docs/83 §2.8 |
| 판단 뒤 | 드문 · 0건 조합의 일반 대책(2026-10-26 정리) — `LIMIT` 로 몇 줄만 받는 계획은 맞는 행이 드물면 카테고리를 끝까지 훑는다(5초 상한 → 503). 알려진 기법: ① 불가능한 조합은 DB 에 묻지 않는다(하한 > 상한 · 다른 상위의 하위 — `d837605d7902` · `d68f0307e979` 에서 적용 끝) ② 패싯 개수 — 필터 메뉴의 값마다 지금 조건에서의 건수를 미리 계산해 0건 값은 흐리게 · 숨김(쇼핑몰의 표준, 지금 `SearchFilterFacets` 는 값만) ③ 비정규화 열 + 복합 인덱스(위 행) ④ 역색인 검색 엔진(ES — 플래그 `catalog.search-engine`, 패싯 개수도 집계로 함께) ⑤ 시간 상한에 닿으면 503 대신 찾은 만큼 + "더 없음"(작은 변경 — ③ 전에 먼저 할 수 있다). PostgreSQL 보조 수단(드문 쪽 — 연결 표 `(subcategory_id, product_id)` — 에서 시작, `CREATE STATISTICS`, 부분 인덱스)은 ③ 을 대신하지 못한다. 권하는 순서 ⑤ → ③(또는 ④) → ② | docs/83 §2.8 |
| 판단 뒤 | 카테고리 트리 확장(2026-10-26 정리) — 지금은 두 단계 · 하위 하나만 고른다(상품에 최상위 `category_id`, 하위는 `product_subcategory` 인덱스) — 자식 수(10개 넘게)는 성능과 무관. 다중 선택을 넣을 때: 그룹 안은 OR · 그룹 사이는 AND, `subcategory_id = ANY(:ids)`(지금 인덱스 그대로), 서버는 다른 상위의 자식을 버리고 자식을 전부 고르면 상위 하나로 바꾼다, 화면은 자식이 10개를 넘으면 앞 몇 개 + "더 보기"(많으면 그룹 안 검색창 · 패싯 개수와 함께). 세 단계 이상: 매번 재귀 CTE + 긴 `IN (…)` 대신 상품에 조상 id 배열(`int[]` + GIN, `@> ARRAY[…]`) 또는 경로(`ltree` + GiST), 트리 자체는 materialized path · closure table(nested set 은 고치기가 비싸다). 상위–하위 판정(`subcategoryOutsideCategory`)은 "부모가 같은가" → "조상인가" 로, 트리(수백 행)는 메모리 캐시 · 관리자 변경 때 비운다 | — |

### 8-1. 이행 계획 — 무정지 스키마 변경(위 "판단 뒤" · "1주일쯤 뒤" 행)

근거: db_modeling 저장소 `sql-tuning-lab/docs/2003-오라일리-튜닝북-실습-매핑.md` 의 X-3(PostgreSQL 무정지 스키마 변경 — 1,000만 행 실측). 그 결론을 이 저장소의 두 작업에 맞춘 것이다.

**가격 범위 열(드문 가격대 503)** — expand 만 하고 contract 는 없다.

| 단계 | 무엇을 | X-3 근거 · 주의 |
|---|---|---|
| ① 열 추가 | catalog 새 마이그레이션: `product.product` 에 `min_price` · `max_price`(NULL 허용, 기본값 없음) | `ADD COLUMN` 은 카탈로그만 바꾼다(1,000만 행 35ms) — Flyway 로 그대로 |
| ② 새 쓰기 | 상품 · 사이즈 가격 · 상시 할인 · 기획전이 바뀌는 곳에서 앱이 두 열을 함께 갱신 | X-3 의 트리거 이중 쓰기 대신 앱 코드 — 기획전 할인은 메모리의 규칙(`EventPricing`)이라 트리거로는 계산할 수 없다 |
| ③ 채우기 | 200만 건을 1만 행 배치 UPDATE 로(ops 스크립트, 멱등 — NULL 인 행만) | 배치 1만에서 약 10만 행/초(X-3 ③) — 운영 장비는 더 느릴 수 있다. Flyway 안 한 트랜잭션으로 하지 않는다(기동 프로브 5분 · 거대한 dead tuple) |
| ④ 정리 | 채운 직후 `VACUUM (PARALLEL 0, ANALYZE) product.product` | 대량 갱신 직후의 DDL 은 autovacuum 뒤에서 `deadlock_timeout`(1초)만큼 막힌다(X-3 ③ — 1,034ms → 44ms). `PARALLEL 0` 은 postgres 파드의 `/dev/shm` 64MB 때문(§0 후속 배포 4) |
| ⑤ 인덱스 | `(category_id, min_price)` 를 `CREATE INDEX CONCURRENTLY` | 그 문장 하나만 담은 마이그레이션 — Flyway 11.7.2 는 `CONCURRENTLY` 를 알아보고 그 파일을 트랜잭션 밖에서 돌린다(`.sql.conf` 불필요 — catalog V24 · `ProductNameTrgmDropMigrationTest` 로 확인, 2026-10-31) — 일반 `CREATE INDEX` 는 만드는 동안 상품 쓰기를 막는다 |
| ⑥ 검색 전환 | `SearchService` 가 가격 조건을 두 열로 먼저 좁히고, 기존 EXISTS 는 그 안에서만 | 열이 비어 있는 동안(③ 전)은 예전 경로 — 기능 플래그 또는 "NULL 이면 예전 조건" |

**contract 릴리스(order · user 열 삭제)**

- `DROP COLUMN` 은 카탈로그만 바꾸지만 잠깐 `ACCESS EXCLUSIVE` 를 잡는다. PostgreSQL 의 락 대기열은 FIFO — 그 표에 긴 질의가 있으면 DDL 이 기다리는 동안 뒤의 읽기 · 쓰기가 모두 DDL 뒤에 줄을 선다.
- 짧은 `lock_timeout` + 재시도(gh-ost 방식)를 그대로 쓰지 않는다 — X-3 에서 29배 나빠졌다(실패한 시도마다 새 요청이 뒤에 쌓인다). 긴 질의가 없는 배포 창에 돌리고, 배포 직전 `pg_stat_activity` 에서 그 표의 오래 도는 질의가 없는지 본다.
- `ALTER COLUMN … TYPE` 같은 재작성은 읽기까지 막는다(1,000만 행 7.8초 중 98%) — 이 두 릴리스에는 없다. 생기면 섀도 열 + 배치 채우기 + RENAME 으로 나누고, RENAME 은 이미 열린 연결에서(새 연결 비용이 cutover 시간의 거의 전부 — X-3 마지막 절).
- 해당 없음: replica lag 쓰로틀(운영은 replica 없는 단일 PostgreSQL).

배포가 끝나면 남은 일 목록의 "다음 배포에 함께" 항목들을 "적용 끝" 으로 옮기고, 이 문서 맨 위 상태에 결과를 적습니다.

### 8-2. contract 릴리스 — 절차(2026-10-31 커밋 · 적용 끝 2026-11-03 `7ef62043a98f`)

무엇을 지우나 — 모두 지금 운영 이미지(`d68f0307e979`)가 쓰지 않는 것입니다(4415e498565c 묶음 릴리스부터).

| 서비스 | 마이그레이션 | 지우는 것 | 되돌리기 |
|---|---|---|---|
| order | V29 | `orders.order_address.order_id`(주소 → 주문 외래 키 · `idx_order_address` 가 함께) · `orders.orders.tax_price` | ROLLBACK-UNSAFE — 4415e498565c 뒤 이미지는 그대로 뜬다 |
| user | V19 | `users.users.lock_expires_at` · `failed_login_attempts`(잠금은 Redis) | ROLLBACK-UNSAFE — 같다 |
| catalog | V24 | `product.idx_product_name_trgm`(V21, `lower(name)` — 이름 검색은 V23 의 search_key 인덱스) | 인덱스만 — 되돌려도 뜬다 |

catalog 는 `DROP INDEX CONCURRENTLY` 입니다 — 보통의 `DROP INDEX` 는 상품 표에 ACCESS EXCLUSIVE 를 잡아, 필터 메뉴 계산(최대 600초) 뒤에 줄을 서면 그동안 상품 읽기가 모두 멈춥니다. order · user 의 `DROP COLUMN` 은 카탈로그만 바꾸지만 잠깐 ACCESS EXCLUSIVE 를 잡으므로, 그 표에 오래 열린 트랜잭션이 없을 때 돌립니다(§8-1 — 짧은 `lock_timeout` + 재시도는 쓰지 않는다).

**배포 전**

```bash
# 운영 인스턴스에서. q 는 §2 의 것.
# 1) 백업 창을 피한다 — postgres-backup(03:00 UTC, 약 3분)의 pg_dump 는 모든 표에 ACCESS SHARE 를 쥔다
date -u
# 2) 세 DB 에 30초 넘게 열린 트랜잭션 — 0 이어야 한다(질의 원문은 출력하지 않는다)
for db in orderdb userdb productdb; do
  echo "$db: $(q "$db" "select count(*) from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid() and xact_start < now() - interval '30 seconds'")"
done
# 2-1) 0 이 아니면 무엇인지 — 누가 · 어떤 상태로 · 얼마나(질의는 첫 단어만), 그리고 지울 표를 쥐었는지
q orderdb "select pid, usename, application_name, coalesce(host(client_addr),'local'), state,
  date_trunc('second', now()-xact_start), upper(split_part(ltrim(query),' ',1)), backend_xid is not null as wrote
  from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid()
  and xact_start < now() - interval '30 seconds'"
q orderdb "select c.relnamespace::regnamespace||'.'||c.relname, l.mode from pg_locks l join pg_class c on c.oid = l.relation
  where c.relnamespace = 'orders'::regnamespace and l.pid in (select pid from pg_stat_activity
  where datname = current_database() and pid <> pg_backend_pid() and xact_start < now() - interval '30 seconds')"
# 3) 지금 버전 — order 28 · user 18 · catalog 23
for db in orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"
```
- 2-1 의 판별(userdb 는 `users`, 표 잠금 질의의 스키마만 바꾼다):

  | 보이는 것 | 뜻 | 처리 |
  |---|---|---|
  | `postgres` · `pg_dump`(또는 `pg_dumpall`) · `local` · `idle in transaction` | 연결이 끊겨 멈춘 **수동 백업**(docs/72 §3 — 2026-11-02 에 9일짜리 하나) | `wrote` 가 f 면 `select pg_terminate_backend(<pid>)`. 그 백업 폴더의 `pg-all.sql.gz` 는 그 DB 부터 빠졌다 — 쓰지 않는다 |
  | `PostgreSQL JDBC Driver` · 서비스 pod 주소 · `idle in transaction` | 앱의 커넥션 누수 | 그 pid 를 끊고, 어느 서비스인지(`kubectl get pods -A -o wide`) 기록해 원인을 찾는다 |
  | `active` · 서비스 pod · SELECT | 스케줄러 등의 오래 도는 질의 | 끝나기를 기다리거나 끊는다 — 반복되면 그 작업 시각을 피한다 |
  | 03:00 UTC 무렵의 `pg_dump` | CronJob 백업(약 3분) | 끝나기를 기다린다 — 끊지 않는다 |

  표 잠금 질의에 지울 열의 표(`orders.orders` · `orders.order_address`, user 는 `users.users`)가 나오면 그대로 배포하지 않는다 — `DROP COLUMN` 이 그 뒤에서 기다리고, 그 표의 요청이 모두 그 뒤에 선다.
- 백업(필수): [docs/72 §3](72-model-refactor-deploy-runbook.ko.md#3-백업--필수) 그대로 — `tmux` 안에서, 끝에 `dump complete` 와 남은 덤프 세션 0 까지. 폴더는 `~/backups/pre-<대상 버전>-<시각>`. 지운 열의 값은 백업에만 남습니다.

**배포** — §4 와 같습니다(`git switch --detach <대상 버전>` → `./ops/28-deploy.sh local <대상 버전>`). `ops/28` 은 이 범위의 ROLLBACK-UNSAFE 를 알리고 **자동 복귀를 끕니다** — 스모크가 실패해도 그대로 멈춥니다. 되돌릴 때는 `FORCE_UNSAFE_ROLLBACK=1 ./ops/28-deploy.sh local --rollback`(직전 `d68f0307e979` 는 지운 열을 쓰지 않아 그대로 뜬다). 4415e498565c 보다 옛 이미지로 가야 하면 V29 · V19 파일의 ROLLBACK-UNSAFE 설명대로 열을 먼저 되살립니다(값은 돌아오지 않는다 — 백업).

**배포 후**

```bash
for db in orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done   # 29 · 19
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"                 # 24
q orderdb  "select count(*) from information_schema.columns where table_schema = 'orders' and ((table_name = 'orders' and column_name = 'tax_price') or (table_name = 'order_address' and column_name = 'order_id'))"   # 0
q userdb   "select count(*) from information_schema.columns where table_schema = 'users' and table_name = 'users' and column_name in ('lock_expires_at', 'failed_login_attempts')"  # 0
q productdb "select count(*) from pg_indexes where indexname = 'idx_product_name_trgm'"   # 0
q productdb "select count(*) from pg_index x join pg_class i on i.oid = x.indexrelid where not x.indisvalid"   # 0 — CONCURRENTLY 가 남긴 무효 인덱스 없음
kubectl -n ecommerce get pods   # 재시작 0
```
화면: 상품 이름 검색 · 로그인 · 주문 상세가 열리면 됩니다.

---

## 9. SLO 단계 0 · 대기 항목 점검표 — 적용 끝(2026-11-19 `64b7c7a38cb2`)

> **대상**: improve 최신 커밋 중 파이프라인이 초록인 것(12자리, §0 표에 적는다). 2026-11-15 기준 대기 항목은 아래 표 전부입니다. **되돌릴 수 없는 마이그레이션은 없습니다**(cart V8 · order V30 모두 더하기만) — 자동 복귀가 켜진 배포입니다. 단, 아웃박스 보존이 첫 주기에 **2026-07 파티션을 지웁니다**(§9-2 ③).

### 9-1. 실리는 것

| 항목 | 이미지 | 바뀌는 것 | 근거 |
|---|---|---|---|
| SLO 지표 | 모든 백엔드(common) | `http.server.requests` 에 0.3 · 1초 버킷, 모든 컨슈머 팩토리에 지연 지표 — 동작 변화 없음 | docs/91 §2 · §3 |
| SLO `gateway` | gateway | 라우트 타이머 `spring.cloud.gateway.requests`(0.3 · 1 · 2초 버킷) | docs/91 §2-7 |
| 앞단 캐시 표시 | catalog | 모든 API 응답에 `Cache-Control` — 공개 GET 열넷의 200 만 `public, max-age=0, s-maxage=30, …`, 나머지 `no-store`. Cloudflare 규칙을 켜기 전에는 동작 변화 없음 | docs/91 §2-9 |
| 아웃박스 보존 | order · pay · cart · user(common) | 이번 달 + 앞 3달만 남기고 모두 COMPLETED 인 달을 DETACH → DROP | docs/09 §4.6 |
| cart 재검토 | cart | V8 인덱스, cart-rollback NPE, 범위 밖 style 400 | docs/38 §2.5 |
| 오프셋 earliest | catalog · coupon · order · chat | 그룹이 있는 운영에서는 변화 없음, order V30 처리 원장 | docs/89 §2-1 · B-110 |
| 관리자 폼 | frontend | 상품 · 카테고리 등록이 타이핑한 값을 보낸다 | `AdminInput.jsx` |
| **JRE 보안 수정** | **모든 백엔드** | JRE `17.0.20.1` → `17.0.21_9`(10월 CPU) + 엔트리포인트 `-XX:-UseBASE64Intrinsics`(CVE-2026-114938 우회) — 동작 변화 없음, 가드 B-113 | docs/57 §20 |
| **nginx 보안 수정** | **frontend** | `nginx:1.27-alpine` → `1.30.7-alpine@sha256`(NGINX2Root · CVE-2026-123007) — 설정 그대로 · 동작 변화 없음, 가드 B-114 | docs/57 §21 |

### 9-2. 배포 전

```bash
# ⓪ 체크아웃이 지금 운영 버전인지 — ops/28 은 이 트리를 읽는다. 다르면 먼저 맞춘다(git switch --detach <운영 SHA>).
#    2026-11-19 에 두 번 걸렸다: ops/32 drift 가 '적용됐는데 저장소에 파일이 없다'(체크아웃이 9일 낡았다)로 잡아냈고,
#    같은 날 인스턴스에서 git switch <브랜치> + git pull 로 또 벗어났다. 운영에서 git pull 은 쓰지 않는다 — 필요한
#    파일만 git fetch + git show FETCH_HEAD:<경로> 로 꺼낸다(ops/45 머리 참고).
git -C ~/ecommerce-msa log --oneline -1
git -C ~/ecommerce-msa status -sb | head -3        # '## HEAD (no branch)' · 미커밋 변경 없음
# ① 게이트 — 대상 커밋의 CI 가 릴리스 후보까지 초록
# ② 긴 트랜잭션 0 · 03:00 UTC 백업 창을 피한다(§8-2 의 2-1)
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }
for db in cartdb orderdb paydb userdb productdb coupondb; do echo "$db: $(q "$db" "select count(*) from pg_stat_activity where state <> 'idle' and xact_start < now() - interval '30 seconds'")"; done
# ③ 아웃박스 2026-07 — 모두 COMPLETED 면 배포 뒤 첫 주기(기동 30초 뒤)에 지워진다. 남기려면 그 서비스에 OUTBOX_PARTITIONS_RETENTION_MONTHS=0
q orderdb "select coalesce(outbox_status,'NULL'), count(*) from orders.payment_outbox_event_2026_07 group by 1"
q paydb   "select coalesce(outbox_status,'NULL'), count(*) from pay.order_outbox_event_2026_07 group by 1"
q cartdb  "select coalesce(outbox_status,'NULL'), count(*) from cart.outbox_event_2026_07 group by 1"
q userdb  "select coalesce(outbox_status,'NULL'), count(*) from users.outbox_event_2026_07 group by 1"
```

④ 백업 — docs/72 §3(tmux 한 줄씩, 남은 덤프 0 확인). 기대 스키마: cart 7 → 8 · order 29 → 30.

### 9-3. 배포와 직후 확인

```bash
git switch --detach <SHA> && ./ops/28-deploy.sh local <SHA>
for db in cartdb coupondb orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
# JRE 판 · 우회 옵션 — 모든 백엔드가 17.0.21, 명령줄에 -XX:-UseBASE64Intrinsics (docs/57 §20 · B-113)
kubectl -n ecommerce exec deploy/order-service -- java -version 2>&1 | head -1
for d in order-service catalog-service gateway-server; do printf '%s: ' "$d"; kubectl -n ecommerce exec deploy/$d -- sh -c 'tr "\0" " " < /proc/1/cmdline' | grep -o '\-XX:-UseBASE64Intrinsics' || echo "없음 — B-113 위반"; done
kubectl -n ecommerce exec deploy/frontend -- nginx -v 2>&1                          # nginx/1.30.7 (docs/57 §21 · B-114)
# 기대: cart 8 · coupon 9 · order 30 · user 19 (catalog 24 그대로)
kubectl -n ecommerce get pods                                                        # 재시작 0
for d in order-service pay-service cart-service user-service; do echo "$d: $(kubectl -n ecommerce logs deploy/$d --since=10m | grep '아웃박스 파티션 보존' | tail -2)"; done
./ops/56-dlt-replay.sh list | grep -E 'cart-rollback|order\.DLT|payment\.DLT'      # 배포 전보다 늘지 않는다
# 앞단 캐시 표시 — 규칙을 켜기 전이라 cf-cache-status 는 DYNAMIC 이 맞다
curl -sI https://www.ysyproject.com/catalog-service/api/content/home | grep -iE '^cache-control|cf-cache-status'     # public, max-age=0, s-maxage=30, …
curl -sI 'https://www.ysyproject.com/catalog-service/api/content/home?probe=x' | grep -i '^cache-control'          # no-store
curl -sI 'https://www.ysyproject.com/catalog-service/api/stock?items=1' | grep -i '^cache-control'                   # no-store
```

**관측 스택**(운영 노드, 언제나 두 파일) — 새 규칙(slo 다섯 · slo-budget · kafka-consumer · `OutboxPartitionRetentionStalled` · `ChatFanoutPublishFailed`) · 탐침 · 대시보드:

```bash
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d --force-recreate blackbox-exporter prometheus
# 대시보드는 Grafana 가 파일을 다시 읽는다(약 10초). 안 보이면 같은 두 파일로 restart grafana
```

🔴 **`--force-recreate` 를 빼면 아무 일도 일어나지 않습니다**(2026-11-19 에 걸렸습니다). 바뀐 것은 마운트된
`alert-rules.yml` · `prometheus.oci.yml` · `blackbox.yml` 뿐이라 compose 는 컨테이너를 그대로 둡니다 — `docker ps` 가
**`prometheus Up 3 weeks`** 로 나오면 그 컨테이너는 **3주 전 설정**으로 돌고 있습니다. 그리고 이 Prometheus 는
`/-/reload` 가 막혀 있습니다(`Lifecycle API is not enabled`) — 다시 읽히는 방법은 **다시 만드는 것뿐**입니다.
증상은 "지표는 들어오는데 `slo:` 기록 규칙과 `site-probe` 가 빈 결과" 이고, 그러면 **SLO 경보 · 예산 경보 ·
`SiteProbeDown` · `OutboxPartitionRetentionStalled` · `ChatFanoutPublishFailed` 가 모두 꺼진 상태**입니다.

2026-11-19 `64b7c7a38cb2` 배포 뒤 실측(다시 만든 다음):

| 확인 | 값 |
|---|---|
| `count(http_server_requests_seconds_bucket{le="0.3"})` | 37 — 새 버킷 들어옴 |
| 게이트웨이 라우트 지표 | `catalog-service` · `user-service-public-read` · `user-service-public` — **처음으로 0 이 아니다**(docs/91 §2-7) |
| `count by (slo) (slo:sli_error:ratio_rate1h)` | 다섯(catalog-browse · catalog-search · gateway · order-create · site-probe) |
| `probe_success{job="site-probe"}` | 1 · 1(사이트 · catalog API) |
| 컨슈머 지연 | cart · saga-projection · notification · delivery · coupon … |
| GC 종류 | **`Copy` = SerialGC**(1 코어 파드의 예상대로 — docs/91 §4-3) |
| 디스크 | `/` 75%(72G/96G, 25G 여유) — 배포로 약 6G 늘었다 |

Prometheus 에서: `probe_success{job="site-probe"}` 둘 다 1 · `count(http_server_requests_seconds_bucket{le="0.3"}) > 0` · `count by (routeId) (spring_cloud_gateway_requests_seconds_bucket{le="2.0"})` 에 라우트들 · `count by (slo) (slo:sli_error:ratio_rate1h)` 다섯 · `count by (service) (kafka_consumer_fetch_manager_records_lag_max)` · GC 종류 `count by (service, gc) (jvm_gc_pause_seconds_count)`(Copy · MarkSweepCompact 면 SerialGC — 결과를 docs/91 §4-3 에 적는다). Grafana 의 `ecommerce-msa SLO` 가 열린다(JVM · GC 줄 포함).

**화면**: 관리자로 카테고리 하나 · 상품 하나를 실제로 등록한다(예전에는 '추가 실패'). 홈 · 상품 상세 · 검색 · 장바구니 · 주문 한 바퀴.

**디스크**(예산 창 30일 판단 — docs/91 §2-4): `df -h /` · `docker system df -v | grep -i prometheus` 를 docs/91 에 적는다.

### 9-4. Cloudflare 캐시 규칙 — 하루 이틀 안정을 본 뒤(사용자 작업)

1. Caching → Cache Rules → 새 규칙: **호스트** `www.ysyproject.com` 그리고 **URI 경로가 `/catalog-service/api/` 로 시작** → "Eligible for cache", **Edge TTL**: "Use cache-control header if present, bypass cache if not", **Browser TTL**: 원본을 따름.
2. 확인:

```bash
U=https://www.ysyproject.com/catalog-service/api/content/home
curl -sI $U | grep -i cf-cache-status; sleep 2; curl -sI $U | grep -i cf-cache-status     # MISS → HIT
curl -sI "$U?probe=x" | grep -i cf-cache-status                                            # HIT 가 아니다(BYPASS · DYNAMIC)
curl -sI 'https://www.ysyproject.com/catalog-service/api/stock?items=1' | grep -i cf-cache-status   # HIT 가 아니다
```

3. 하루 뒤: catalog 의 `http_server_requests` 요청 수 감소, `probe_success` 1 그대로, SLO 대시보드의 catalog 요청이 하한(초당 0.03) 아래로 가지 않았는지. 이상하면 **규칙을 끈다**(즉시 원래대로) — 서버 쪽 끄기는 `catalog.edge-cache.enabled=false`.

4. **규칙 식을 고칠 때 — 2026-11-25 사고의 순서**(docs/91 §2-9): 경로 값 앞에 공백 하나(`starts_with(http.request.uri.path, " /catalog-service/api/")`)가 들어가 규칙은 Active 인데 아무 요청에도 걸리지 않았다(늘 `DYNAMIC`). 고치려다 catalog 가 `Accept` 없음 · `*/*` 에 **CBOR** 로 답하는 것이 함께 드러나, 공백을 바로 지우지 못했다 — 캐시 키는 URL 뿐이라 봇 · 탐침의 CBOR 가 먼저 캐시되면 30초 동안 손님 브라우저도 CBOR 를 받아 첫 화면이 깨진다. 그래서 순서가 정해져 있다:
   1. **원본 먼저** — JSON 응답에만 public 을 다는 catalog(`b07e60e79` 이후, 운영 `60062dd5c688` 부터)가 운영에 있는지 본다. 공백 · 규칙은 그 뒤에만 고친다.
      ```bash
      U=https://www.ysyproject.com/catalog-service/api/content/home
      curl -s -o /dev/null -D - -H 'Accept: */*' "$U?probe=x" | grep -iE '^(content-type|cache-control)'   # cbor 면 no-store 여야 한다
      curl -s -o /dev/null -D - -H 'Accept: application/json' "$U?probe=x" | grep -iE '^(content-type|cache-control)'   # json · public, s-maxage=30
      ```
   2. **식 고치기** — Cache Rules 의 그 규칙 → Edit → 식 미리보기(Expression Preview)에서 값의 따옴표 안을 본다: `"/catalog-service/api/"` 로 **`"` 바로 뒤가 `/`** 여야 한다(필드 입력 칸은 앞뒤 공백을 그대로 넣는다 — 붙여 넣기면 특히). 호스트 값(`www.ysyproject.com`)도 같은 방법으로. 저장(Deploy).
   3. **바로 확인** — 위 2.의 MISS → HIT 두 줄, 그리고 `*/*` 도 캐시에서 JSON 인지:
      ```bash
      curl -s -o /dev/null -D - -H 'Accept: */*' "$U" | grep -iE '^(cf-cache-status|content-type)'   # HIT 이면 content-type 은 json
      ```
      여전히 `DYNAMIC` 이면 규칙이 걸리지 않은 것이다 — 식을 다시 본다(공백 · 호스트 철자 · 규칙 순서에서 위의 다른 규칙이 먼저 Bypass 하지 않는지). `HIT` 인데 cbor 면 **규칙을 바로 끄고** Caching → Configuration → Purge(Custom — 그 URL 들)로 비운 뒤 1.로 돌아간다.
   4. 탐침 · 재고가 HIT 가 아닌지(위 2.의 아래 두 줄)까지 본 뒤 끝. §0 의 그 배포 줄에 한 줄 적는다.

### 9-5. 끝나면

§0 표에 새 운영 버전을 적는다(적용 끝으로).


## 10. 대기 묶음 2 점검표 — 적용 끝(2026-11-21 `df51456d317e` · 2026-11-23 `f5c04e958cb7`)

> ✅ **2026-11-23 정리** — 출발점을 클러스터에 물어 확정했다: 이 묶음은 `df51456d317e`(2026-11-21 15:22 UTC)로 들어갔고, 지금 운영은 같은 이미지 코드의 `f5c04e958cb7`(2026-11-23 05:46 UTC)이다. §0 · 운영 기록 을 맞췄다. 10-4 도 끝: 사이트 · 7단계 · 원격 파드 401 · 아웃박스 지연 · eureka · 지표 11(명령), 상담 · 채팅 403 · 가입 메일 · 장바구니 순서 · '모두 읽음' 배지(사용자 손 확인, 2026-11-23). 필터 메뉴 완료 로그는 기동 5분 뒤 시작이라 그때 아직 없었다. 아래는 다음 묶음 때 같은 순서로 쓴다.
>
> (예전 머리말: 2026-11-23 시점에 운영 기록 `d8922fc53e0c` · 남은 일 목록 `e6fc32f07520` · §0 에 줄 없음으로 기록이 어긋났다 — 2026-11-12 와 같은 모양.)

### 10-0. 출발점 — 클러스터에 묻는다(5분)

```bash
# ① 지금 운영에 도는 버전
kubectl -n ecommerce get deploy gateway-server -o jsonpath='{.spec.template.spec.containers[0].image}'; echo
# ② 스키마 — 적용된 마이그레이션(ops/32 가 스키마를 한정해 읽는다)
./ops/32-db-migration.sh summary        # 아홉 서비스 · 대기 0
# ③ 체크아웃이 그 버전인지(ops/28 은 이 트리를 읽는다)
git -C ~/ecommerce-msa log --oneline -1 && git -C ~/ecommerce-msa status -sb | head -2
```

- ①의 태그 ≠ 운영 기록의 "운영 버전" 이면 **§9 와 이 문서 §0 을 먼저 고친다** — 그 줄이 낡으면 `--rollback` 대상과 GHCR 보관이 함께 틀어진다.
- ②에서 **delivery 스키마가 5** 면 신뢰성 2단계는 이미 운영에 있다(10-1 에서 빼고 확인 항목으로). **4** 면 이번 릴리스의 **유일한 마이그레이션**이다.

### 10-1. 실리는 것(운영 기록 기준)

| 묶음 | 이미지 · 매니페스트 | 마이그레이션 | 근거 |
|---|---|---|---|
| 상담 · 채팅 403(SockJS 출처 · Redisson 3.50.0 · CORS · 진행 막대) | chat · gateway · frontend | 없음 | 운영 기록 |
| 신뢰성 1단계 — 아웃박스 지연 지표 · 재고 fail-open 경보 · Loki `ErrorLogSurge` | common · order **+ 관측 스택** | 없음 | 남은 일 목록 ③ · [docs/99](99-alert-thresholds.ko.md) |
| 신뢰성 2단계 — delivery 상태 아웃박스 · 가입 메일 릴레이 | delivery · user | **delivery V5**(10-0 ②로 확인) | 남은 일 목록 ③ |
| 가입 메일 릴레이 `emailVerified` 고침 | user | 없음 | 운영 기록(11-21 배포 뒤 메일 0건) |
| 신뢰성 3단계 — chat 트랜잭션 경계 · 모두 읽음 · 패스키 카운터 · 장바구니 상한 | chat · notification · user · cart | 없음 | 남은 일 목록 ③ |
| 운영 상시 ERROR 둘 — eureka 자기 복제 · config-server 등록 | **k8s/30 매니페스트** + config-server | 없음 | docs/99 §4 |
| Feign 서킷 브레이커 1차 | cart · order | 없음 | [docs/101](101-feign-circuit-breakers.ko.md) |
| 비밀번호 재설정 메일 아웃박스 | user | 없음 | 운영 기록 4단계 ⑤ |
| 장바구니 줄 순서(`@OrderBy`) | cart | 없음 | 운영 기록 |
| 필터 메뉴 캐시 · `FacetWarmer` · `HighP99Latency` 제외 | catalog **+ 관측 스택** | 없음 | [docs/95 §5-1](95-prod-read-ceiling-hybrid.ko.md) |
| 공개 데모 계정 1 ~ 3단계(**운영은 끈 채**) | gateway · user · frontend · cart · notification · order · chat | 없음 | [docs/100](100-demo-accounts.ko.md) |
| 5단계 13 · 12 · 14 · 15(대량 등록 내결함성 · 받을 수 없는 주문 경보 · PayPal 웹훅 · 품절 취소) | catalog · order · delivery · notification | 없음 | 운영 기록 |
| 하이브리드 7단계 — 집 노드에 frontend | **`k8s-overlays/local`**(frontend 2) | 없음 | 하이브리드 구성 |

사실상 **전 서비스 이미지 + 매니페스트**다. 되돌릴 수 없는 것은 없다(delivery V5 는 더하기만) → **자동 복귀가 켜진 배포**.

### 10-2. 배포 전

```bash
# ⓪ 게이트 — CI 가 돌 수 있고 대상 커밋이 초록인가. 이 시간에 실습 ceiling 을 돌리지 않는다
V=$(./ops/tools/latest-green.sh); echo "$V"       # 12자리 — 이 값이 대상(docs/72 §3 ①)
# ① Kafka — 품절 취소의 DLT 토픽(5단계 15)
./ops/02-create-dlt-topics.sh                      # delivery-resync · delivery-resync.DLT — 2026-11-21 에 빠뜨렸다
# ② 긴 트랜잭션 0 · 03:00 UTC 백업 창 피하기(§8-2 2-1)
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -c "$2"; }
for db in cartdb orderdb paydb userdb productdb coupondb deliverydb; do
  echo "$db: $(q "$db" "select count(*) from pg_stat_activity where state <> 'idle' and xact_start < now() - interval '30 seconds'")"; done
# ③ 백업 — docs/72 §3(tmux 에서 한 줄씩, V 는 위 ①)
# ④ 리허설(delivery V5 가 이번이면 권장) — 운영 백업 사본에 마이그레이션을 미리 돌려 본다
```

### 10-3. 배포와 직후

```bash
git -C ~/ecommerce-msa fetch origin && git -C ~/ecommerce-msa switch --detach "$V"
./ops/28-deploy.sh local latest
# 스키마 — delivery 5(이번이면) · 나머지 그대로
for db in deliverydb userdb cartdb coupondb orderdb; do
  echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
kubectl -n ecommerce get pods -o wide | grep -v Completed     # 재시작 0 · frontend 둘, NODE 가 갈린다
kubectl -n ecommerce get endpoints frontend                   # 주소 둘(7단계)
./ops/56-dlt-replay.sh list | grep -E 'order\.DLT|payment\.DLT|delivery-resync'
```

⚠️ **관측 스택은 배포 뒤에 올린다** — 새 이미지보다 먼저 규칙을 올리면 `OutboxBacklogMetricsMissing` 이 울린다(남은 일 목록 ③):

```bash
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml \
  up -d --force-recreate prometheus loki        # /-/reload 는 꺼져 있다(§9-3)
curl -sG localhost:9090/api/v1/query --data-urlencode 'query=count by (service) (outbox_pending_oldest_age_seconds)'
curl -s localhost:3100/prometheus/api/v1/rules | head -c 200   # 그룹 셋
```

지표 에이전트는 `ops/28` 이 배포 끝에 알아서 재시작한다(B-119 · `MetricsAgentStaleScriptTest`) — 그 줄이 없으면 손으로 `rollout restart deploy/metrics-agent`.

### 10-4. 배포 뒤 확인

| 확인 | 기대 |
|---|---|
| 사이트 · 7단계 | `for i in $(seq 1 20); do curl -s -o /dev/null -w '%{http_code}\n' https://www.ysyproject.com/; done` 모두 200 · frontend 파드 둘이 다른 노드 |
| 원격 노드 파드 | 그 파드에서 `https://10.43.0.1:443/version` 이 **401**(docs/71-2 §3.2 4단계) |
| 상담 · 채팅 | 1:1 상담 한 줄 · 진행 막대 — 403 이 사라졌는지 |
| 가입 메일 | 가입 한 번 → 메일 도착 · `users.outbox_event` 의 `registration-mail` 이 COMPLETED |
| 아웃박스 지연 | `outbox_pending_oldest_age_seconds` 에 cart · order · pay · user(· delivery) |
| eureka · config-server | eureka 403 줄 0 · 등록부에 `CONFIG-SERVER` · `[eureka write]` 0 |
| 필터 메뉴 | catalog 로그 `필터 메뉴 미리 채우기: 카테고리 N · 늦음 0`(첫 회차는 카테고리 수 × 약 100초) |
| 장바구니 | 첫 상품의 수량을 바꿔도 자리가 그대로 |
| 알림 | '모두 읽음' 뒤 배지 0 |
| 지표 | `up{job="spring-actuator"}` 11 |

**데모 계정은 켜지 않는다** — 이미지만 올리고 `DEMO_ACCOUNTS_ENABLED` 는 false 그대로(켤 때 ConfigMap → `ops/28 --config-only --restart user-service`, docs/100).

### 10-5. 끝나면

- 이 문서 **§0 표에 이번 배포 줄** · **운영 기록의 "운영 버전"** 을 같은 값으로(10-0 의 어긋남을 되풀이하지 않는다).
- 남는 손일: PayPal 콘솔에 웹훅 URL · 이벤트 등록 → ConfigMap `PAYPAL_WEBHOOK_ID` → `--config-only --restart order-service`(5단계 14).
- 남은 일 목록 §1 의 해당 줄을 ✅ 로.
