# 설계 01. 유스케이스

[日本語](01-use-cases.md) | **한국어**

> 작성일: 2026-11-29 · 상태: ✅ · 근거: 각 서비스의 컨트롤러 · 게이트웨이 라우트(`gateway-server/src/main/resources/application-local.yml`) · 프론트 라우트(`frontend/src/App.jsx`) · `@Scheduled` 작업 — 코드에서 읽었다
>
> 관련: [02 클래스 다이어그램](02-class-diagrams.ko.md) · [03 업무 프로세스](03-business-processes.ko.md) · [04 시퀀스 · 상태](04-sequence-and-state.ko.md)

## 0. 범위와 읽는 법

- 시스템 경계는 **쇼핑몰 전체**(게이트웨이 뒤의 마이크로서비스 열둘 + 화면)다. 서비스 사이 내부 호출(`/internal/` · gRPC · Kafka)은 유스케이스가 아니라 그 유스케이스를 이루는 단계로 본다 — [03](03-business-processes.ko.md) · [04](04-sequence-and-state.ko.md) 에 있다.
- 경로는 게이트웨이 기준으로 `/<서비스>/api/…` 다(아래 표는 서비스 이름을 앞에 적는다).
- 지금 운영에서 막혀 있는 것도 표에 남기고 **비고**에 적었다 — 코드는 있지만 꺼져 있는 것(데모 계정 · ES 검색 · SMS 발송 · 포트원 결제창)이다.

## 1. 액터

| 액터 | 종류 | 무엇으로 구별하나 |
|---|---|---|
| 손님(비로그인) | 주 액터 · 사람 | 토큰 없음 — 게이트웨이 라우트가 JWT 를 요구하지 않는 경로만 |
| 회원 | 주 액터 · 사람 | 액세스 토큰(`ROLE_USER`) — 게이트웨이가 `User-Id` 헤더를 쓴다(신원은 그 헤더에서만) |
| 데모 회원 | 회원의 특수화 | 토큰 `demo=true` — 게이트웨이 `DemoAccessPolicy` 가 계정 · 보안 쓰기를 403, 주문 · 채팅에 상한([docs/100](../100-demo-accounts.ko.md)) |
| 상담원 | 주 액터 · 사람 | `ROLE_SUPPORT`(또는 관리자) — 상담 데스크 |
| 관리자 | 주 액터 · 사람 | `ROLE_ADMIN` — 서비스마다 검사(user `@PreAuthorize`, catalog `AdminWriteInterceptor`, notification `AdminOnlyInterceptor`, order · coupon · delivery `InternalCallGuard.isAdmin`) |
| 결제사(Stripe · PayPal · 포트원/KG이니시스) | 보조 액터 · 외부 시스템 | 결제창 · 승인 API · 웹훅(서명 검증, JWT 없음) |
| 택배사(우체국 · 시뮬레이터) | 보조 액터 · 외부 시스템 | `CarrierAdapter` — delivery 가 조회한다 |
| 메일 · SMS 발송 | 보조 액터 · 외부 시스템 | SMTP · HTTP SMS(운영 SMS 는 `logging` — 실제로 나가지 않는다) |
| 소셜 로그인 공급자 | 보조 액터 · 외부 시스템 | Google · GitHub · Facebook · Kakao · LINE(자격 증명이 있는 것만 화면에) |
| 시간(스케줄러) | 주 액터 · 시스템 | `@Scheduled` 작업 — §3-7 |

```mermaid
flowchart LR
    guest(["👤 손님"])
    member(["👤 회원"])
    demo(["👤 데모 회원"])
    agent(["👤 상담원"])
    admin(["👤 관리자"])
    timer(["⏰ 시간"])
    psp[["결제사"]]
    carrier[["택배사"]]
    mail[["메일 · SMS"]]
    idp[["소셜 로그인"]]

    demo -.->|특수화| member
    member -.->|특수화| guest

    subgraph SYS["ecommerce-msa"]
        direction TB
        subgraph BUY["쇼핑"]
            UC1(("상품 둘러보기 · 검색"))
            UC2(("장바구니 관리"))
            UC3(("주문 · 결제"))
            UC4(("주문 조회 · 구매 확정"))
            UC5(("반품 · 환불 요청"))
            UC6(("배송 조회 · 주소 변경"))
        end
        subgraph ACC["계정"]
            UC7(("가입 · 메일 인증"))
            UC8(("로그인 · 2단계 인증"))
            UC9(("비밀번호 재설정"))
            UC10(("보안 설정 · 기기 · 패스키"))
            UC11(("탈퇴"))
        end
        subgraph ENG["참여"]
            UC12(("리뷰 · 찜"))
            UC13(("쿠폰 받기 · 쓰기"))
            UC14(("알림 · 재입고 알림"))
            UC15(("채팅 · 1:1 상담"))
        end
        subgraph OPS["운영"]
            UC16(("상품 · 재고 · 카테고리 관리"))
            UC17(("콘텐츠 · 기획전 · 공지"))
            UC18(("주문 · 환불 · 입금 처리"))
            UC19(("배송 · 송장 관리"))
            UC20(("회원 · 쿠폰 관리"))
            UC21(("상담 데스크"))
        end
        UC22(("정기 작업"))
    end

    guest --> UC1
    guest --> UC7
    guest --> UC8
    guest --> UC9
    member --> UC2
    member --> UC3
    member --> UC4
    member --> UC5
    member --> UC6
    member --> UC10
    member --> UC11
    member --> UC12
    member --> UC13
    member --> UC14
    member --> UC15
    agent --> UC21
    admin --> UC16
    admin --> UC17
    admin --> UC18
    admin --> UC19
    admin --> UC20
    admin --> UC21
    timer --> UC22
    UC3 --- psp
    UC5 --- psp
    UC18 --- psp
    UC6 --- carrier
    UC22 --- carrier
    UC7 --- mail
    UC8 --- mail
    UC9 --- mail
    UC14 --- mail
    UC8 --- idp
```

> Mermaid 에는 UML 유스케이스 도표가 없어 flowchart 로 그렸다 — 둥근 노드가 유스케이스, 바깥 사각형이 시스템 경계, 점선 화살표가 액터 특수화(데모 회원 ⊂ 회원 ⊂ 손님 — 아래 액터는 위 액터의 유스케이스를 모두 한다)다.

## 2. 유스케이스 목록

| ID | 유스케이스 | 주 액터 | 주요 경로 | 비고 |
|---|---|---|---|---|
| UC1 | 상품 둘러보기 · 검색 | 손님 | catalog `GET /api/content/home` · `/api/product/{slug}` · `/api/search` · `/api/category/categories`, autocomplete `GET /api/suggest` | 운영 검색은 DB(ES 없음), 공개 GET 은 앞단 캐시 30초([docs/91 §2-9](../91-slo-and-capacity.ko.md)) |
| UC2 | 장바구니 관리 | 회원 | cart `GET /api/cart/loadcart` · `PUT/PATCH/DELETE /api/cart/items` · `POST /api/cart/savecart` | 수량 1 ~ 1000, 요청 100줄 상한 |
| UC3 | 주문 · 결제 | 회원 | order `POST /api/order/create`(`Idempotency-Key`) → `payment/{stripe,paypal,portone,bank-transfer}/…` | 포트원은 체크아웃에서 숨김(`HIDDEN_METHODS`), 데모는 결제 전 주문 3건 |
| UC4 | 주문 조회 · 구매 확정 | 회원 | order `GET /api/order/orders` · `/{orderId}` · `POST /{orderId}/confirm`, saga-projection `GET /api/saga/{orderId}` | 진행 타임라인은 읽기 모델 |
| UC5 | 반품 · 환불 요청 | 회원 | order `POST /api/order/refund` | 관리자는 같은 경로로 전액 환불 |
| UC6 | 배송 조회 · 주소 변경 · 취소 | 회원 | delivery `GET /api/deliveries/order/{orderId}` · `PATCH …/address` · `POST …/cancel` | 발송 전만 |
| UC7 | 가입 · 메일 인증 | 손님 | user `POST /api/auth/public/register` · `GET /registrationConfirm` · `POST /public/resend-verification` | 메일은 아웃박스 → 릴레이 |
| UC8 | 로그인 · 2단계 인증 | 손님 | user `POST /api/auth/public/signin` · `verify-2fa` · `2fa/sms` · `passkey/login` · `/oauth2/**` · `verify-login-check`, `GET /api/token/refresh` | SMS 코드는 운영에서 도착하지 않는다 |
| UC9 | 비밀번호 재설정 | 손님 | user `POST /api/auth/public/forgot-password` · `reset-password` | 다른 기기 로그인을 모두 끊는다 |
| UC10 | 보안 설정 | 회원 | user `enable-2fa` · `2fa/recovery-codes` · `sms-2fa/*` · `/api/user/passkeys` · `profile/devices` · `sessions/revoke-all` · `update-password` | 데모는 403 |
| UC11 | 탈퇴 | 회원 | user `POST/DELETE /api/user/withdrawal` | 유예 뒤 `WithdrawalProcessor` 가 지운다 |
| UC12 | 리뷰 · 찜 | 회원 | user `POST /api/review/add/{productId}`(구매한 상품만) · `like` · `PUT /api/user/wishlist` | 리뷰 쓰기는 데모 403 |
| UC13 | 쿠폰 받기 · 쓰기 | 회원 | coupon `GET /api/coupon/coupons` · `POST /applycoupon` · `/events/{slug}/claim` | 결제 중에는 그 주문이 쿠폰을 잡는다 |
| UC14 | 알림 · 재입고 알림 · 알림 설정 | 회원 | notification `GET/PATCH /api/notifications…` · `restock-subscriptions` · `preferences` · `phone/verification`, user `GET /api/sse` | |
| UC15 | 채팅 · 1:1 상담 | 회원 | chat `/api/chat/room(s)` · STOMP `/chat/**` · `/api/chat/support/threads/mine` · `…/rating` | 데모 10분 20개 |
| UC16 | 상품 · 재고 · 카테고리 관리 | 관리자 | catalog `POST/PUT/PATCH/DELETE /api/product…` · `/api/category/*` · `/api/content/admin/stock` · `product-import` | 화면 `/admin/product` · `/admin/stock` · `/admin/import` |
| UC17 | 콘텐츠 · 기획전 · 공지 · 전체 알림 | 관리자 | catalog `/api/content/admin/{home-sections,banners,notices,events}` · `search-log/*`, notification `/api/notifications/admin/broadcasts` | 검색 기록 화면은 없음(API 만) |
| UC18 | 주문 · 환불 · 입금 처리 | 관리자 | order `GET /api/order/admin/orders` · `POST admin/return-received` · `admin/deposit-confirmed` · `refund` | |
| UC19 | 배송 · 송장 관리 | 관리자 | delivery `GET /api/deliveries/admin` · `POST admin/order/{orderId}` · `POST order/{orderId}/tracking` | |
| UC20 | 회원 · 쿠폰 관리 | 관리자 | user `/api/admin/*`(역할 · 잠금 · 만료 · 비밀번호), coupon `POST /add` · `DELETE /delete` | 쿠폰 수정 `PUT /update` 는 501(미구현), 회원 · 쿠폰 화면은 없음 |
| UC21 | 상담 데스크 | 상담원 | chat `GET /api/chat/support/desk/threads` · `claim` · `note` · `release` | 남의 스레드 놓기는 관리자만 |
| UC22 | 정기 작업 | 시간 | §3-7 | |
| — | 결제 결과 통지 | 결제사 | order `POST /api/order/payment/{stripe,paypal,portone}/webhook` | UC3 · UC5 · UC18 의 확장 |

## 3. 주요 유스케이스 명세

### 3-1. UC3 주문 · 결제(카드 — Stripe)

| 항목 | 내용 |
|---|---|
| 주 액터 | 회원 · 보조: Stripe |
| 사전 조건 | 로그인. 장바구니에 고른 줄이 있다(`savecart`). 배송지가 있다 |
| 사후 조건(성공) | 주문 `PAID`, 재고 예약 `COMMITTED` 와 실제 차감, 쿠폰 `USED`(쓴 경우), 장바구니의 그 줄 삭제, 결제 기록(pay), 배송 생성, 알림 '결제 완료' |
| 사후 조건(실패) | 주문은 결제 전으로 남거나 취소, 재고 예약은 풀리거나 만료, 쿠폰은 다시 쓸 수 있다 |
| 기본 흐름 | ① 회원이 체크아웃에서 주문을 누른다 — 화면이 시도마다 `Idempotency-Key` 를 싣는다 ② order 가 장바구니 · 가격을 catalog 의 **지금 값**으로 다시 정하고(본문의 금액을 믿지 않는다) 쿠폰 견적을 받아 주문을 만든다(`NOT_PROCESSED`) ③ order 가 재고를 예약한다(gRPC, 기한 `stockHoldUntil`) ④ 회원이 결제를 시작한다 — 쿠폰을 이 주문이 잡고(`payment-claim`), 탭마다 `Payment-Attempt` 키로 결제창을 하나로 제한 ⑤ Stripe Checkout 세션으로 이동 · 결제 ⑥ 돌아오면 `stripe/confirm`(또는 웹훅)으로 결제를 기록 ⑦ order 아웃박스 → pay 가 결제 기록 → 결제 응답 → order 사가가 `PAID` 로 바꾸고 후속 이벤트(재고 차감 · 장바구니 비우기 · 쿠폰 사용 · 배송 생성)를 아웃박스로 보낸다 |
| 대안 흐름 | 3a. 같은 `Idempotency-Key` 재요청 → 처음 만든 주문을 돌려준다 · 3b. 재고 예약 서비스에 닿지 못함 → 예약 없이 진행(fail-open, 경보 `OrderStockHoldUnavailable`), 요청이 거절(400)이면 주문 거절 · 4a. 다른 탭의 결제창이 살아 있음 → 400 · 4b. 쿠폰을 다른 주문이 잡았거나 기간이 지남 → 결제 시작 거절 · 6a. 이미 결제된 주문의 두 번째 결제 → 거절 + 경보 `OrderDuplicatePayment` · 7a. 결제 확정 차감에서 재고 부족 → 있는 것만 보내고 나머지 부분 환불(품절 취소, [docs/53](../53-restock-and-sold-out.ko.md)) · 7b. 결제됐는데 10분 넘게 결제 전 → 경보 `OrderPaymentUnconfirmed` |
| 근거 | `OrderController` · `OrderService` · `OrderSaga` · `OrderStatusChanger` · `StripeCheckoutGateway` · pay `PaymentService` |

다른 결제 수단은 ⑤ ~ ⑥ 만 다르다 — PayPal(화면 SDK 캡처 → `payment/paypal`), 포트원(리디렉션 복귀 → `portone/confirm`), 무통장 입금(`bank-transfer/start` → 입금 안내 → 관리자 `deposit-confirmed` 또는 가상계좌 웹훅, 기한이 지나면 `BankTransferService.expire` 가 취소). 업무 흐름은 [03 §2](03-business-processes.ko.md).

### 3-2. UC5 반품 · 환불 요청

| 항목 | 내용 |
|---|---|
| 주 액터 | 회원(관리자는 전액 환불) · 보조: 결제사 |
| 사전 조건 | 자기 주문이다(남의 주문은 404). 환불 가능 금액(`remainingRefundable()`)이 남아 있다. 무통장 입금 주문은 회원이 환불할 수 없다 |
| 사후 조건 | 발송 전(`PAID` · `PROCESSING`)이면 회원이 직접 환불 — 재고도 바로 복원. 발송 뒤에는 관리자만 환불하고 `awaitingReturn` 이 켜진다 — 관리자가 반품 수령(`admin/return-received`)을 확인하면 재입고(또는 폐기 `discardedQty`). 전액이면 주문 `REFUNDED` + pay `CANCELED` + 쿠폰 복구, 일부면 금액 · 줄 수량만(상태 그대로) |
| 기본 흐름 | ① 회원이 줄 · 수량을 골라 환불을 요청 ② order 가 줄마다 남은 수량(`remainingToRefund`)과 금액(`RefundPricing`)을 계산 ③ 결제사 환불 API(`RefundingGateway` — 멱등 키 `refundKey`) ④ `OrderRefund` 기록, 아웃박스로 재고 복원(`product-update`) · 알림(`order-refunded`) |
| 대안 흐름 | 1a. 발송 뒤 회원 요청 → 거절(관리자에게) · 3a. 무통장 입금 주문 → 자동 환불하지 않는다 — 관리자가 처리 · 3b. 결제사 콘솔에서 먼저 환불(PayPal 웹훅) → `recordExternalRefund`, 같은 환불 id 는 건너뛴다 · 3c. 분쟁 개시 웹훅 → 경보 `PaymentDisputeOpened` |
| 근거 | `OrderController.refund` · `RefundPricing` · `OrderSaga.compensateRefund` · `PaypalWebhookService` |

### 3-3. UC8 로그인 · 2단계 인증

| 항목 | 내용 |
|---|---|
| 주 액터 | 손님 · 보조: 메일, SMS, 소셜 로그인 공급자 |
| 사전 조건 | 계정이 있고 `canSignIn()`(잠금 · 만료 · 탈퇴 아님) |
| 사후 조건 | 액세스 토큰(짧은 수명) + 리프레시 쿠키(묶음 `rt:fam`), 처음 보는 기기면 `KnownDevice` 기록 · 보안 알림 |
| 기본 흐름 | ① 이메일 · 비밀번호(또는 패스키 · 소셜) ② 2단계 인증이 켜져 있으면(`requiresTwoFactor()`) 대기 토큰을 주고 TOTP · SMS · 복구 코드 중 하나를 받는다 ③ 처음 보는 기기면 메일 확인 코드(`verify-login-check`) ④ 토큰 발급 |
| 대안 흐름 | 1a. 비밀번호가 틀림 → 실패 횟수(Redis), 넘으면 잠금 · 1b. 유출된 비밀번호(HIBP) → 로그인은 되고 변경 권고 · 4a. 액세스 토큰 만료 → `GET /api/token/refresh` 로 회전(재사용 감지 시 묶음 해제, [docs/68](../68-refresh-token-rotation.ko.md)) · 4b. 비밀번호 변경 · 재설정 · 잠금 · 탈퇴 뒤 → 게이트웨이가 `auth:cutoff:<uid>` 보다 이른 토큰을 401 |
| 근거 | user `SecurityConfig` · `AuthController` · `RefreshTokenController` · `DeviceRecognitionService` · gateway `JwtAuthorizationGatewayFilterFactory` |

### 3-4. UC6 배송 조회 · 주소 변경

| 항목 | 내용 |
|---|---|
| 주 액터 | 회원 · 보조: 택배사 |
| 사전 조건 | 결제된 자기 주문(결제 완료 이벤트로 `Delivery` 가 만들어져 있다) |
| 기본 흐름 | ① 주문 화면이 배송 · 상자 · 추적 이벤트를 읽는다 ② 주소 변경은 `canChangeAddress()`(발송 전 상자만)일 때 `AddressChange` 를 남기고 바꾼다 |
| 대안 흐름 | 2a. 이미 발송 → 409 · 취소도 발송 전만 |
| 근거 | `DeliveryController` · `Delivery` · `TrackingPoller` |

### 3-5. UC15 1:1 상담 / UC21 상담 데스크

| 항목 | 내용 |
|---|---|
| 주 액터 | 회원 / 상담원 |
| 기본 흐름 | ① 회원이 주제(`SupportTopic`)를 골라 스레드를 연다(`WAITING`) ② 상담원이 데스크 대기열에서 `claim`(`ACTIVE`, `agentId`) ③ STOMP 로 대화 — 메시지는 Mongo, 미리보기 · `awaitingReply` 는 스레드에 ④ 한쪽이 닫는다(`CLOSED`) ⑤ 회원이 평점 |
| 대안 흐름 | 2a. 상담원이 놓음(`release`) → 다시 `WAITING` · 3a. 상담원 답변에 회원이 오프라인 → 알림(60초에 한 번) |
| 근거 | `SupportApiController` · `SupportThread` · `SupportService` · `SupportReplyNotifier` |

### 3-6. UC16 상품 대량 등록

| 항목 | 내용 |
|---|---|
| 주 액터 | 관리자 |
| 기본 흐름 | ① CSV 를 올린다(`POST /api/content/admin/product-import`) ② Spring Batch 가 청크(10)마다 상품 · SKU · 사이즈 저장, 이미지는 S3 ③ 상태 화면이 진행을 읽는다 |
| 대안 흐름 | 2a. 다른 파드가 등록 중 → 잠금(`catalog:product-import:lock`)으로 거절 · 2b. 모르는 id · 깨진 줄 → `skip-limit`(100)까지 건너뜀 · 2c. 이미지 업로드 실패 → 3번 재시도, 건너뛰지 않는다 |
| 근거 | `ProductImportService` · `ImportFaultTolerance` · `ImportLock` |

### 3-7. UC22 정기 작업(시간 액터)

| 서비스 | 작업 | 주기 | 하는 일 |
|---|---|---|---|
| order | `BankTransferService.expire` | 1시간 | 입금 기한이 지난 무통장 주문 취소 |
| order | `OrderPurchaseConfirmationService.autoConfirmSweep` | 1시간 | 배송 완료 주문 자동 구매 확정(`COMPLETED`) |
| order | `UnconfirmedPaymentWatch` | 5분 | 결제 대사 — 확인 안 된 결제 경보 |
| order · pay · user · delivery | 아웃박스 릴레이 | 수 초 | 아웃박스 행을 Kafka 로 |
| catalog | `StockReservationExpiry` | 60초 | 기한 지난 재고 예약 `RELEASED` |
| catalog | `EventScheduler` | 주기 | 기획전 시작 · 종료(`SCHEDULED` → `ACTIVE` → `ENDED`) |
| catalog | `FacetWarmer` | 1시간 | 검색 필터 메뉴 미리 채우기 |
| delivery | `TrackingPoller` | 60초 | 택배사 조회 → 상자 상태 전진 |
| user | `CustomerTierScheduler` | 매일 19:10 UTC | 회원 등급 다시 계산 |
| user | `WithdrawalProcessor` · `UnverifiedAccountCleanup` | 1시간 | 탈퇴 유예 끝 · 인증 안 된 계정 삭제 |
| user · cart | `DemoAccountReset` · `DemoCartReset` | 매일 19:00 · 19:05 UTC | 데모 계정 초기화 |
| notification | `MailDispatcher` · `SmsDispatcher` | 5초 | 대기 중인 메일 · SMS 발송, 재시도 |
| 여러 서비스 | `ProcessedEventCleanup` · `OutboxPartitionMaintainer` | 매일 · 주기 | 멱등 원장 정리 · 아웃박스 월 파티션 만들기 · 지우기 |

## 4. 화면 ↔ 유스케이스

| 화면(`App.jsx`) | 가드 | 유스케이스 |
|---|---|---|
| `/` · `/browse` · `/product/:slug` · `/event` · `/notice` | 공개 | UC1 |
| `/signin` · `/register` · `/forgot` · `/reset-password` | 공개 | UC7 · UC8 · UC9 |
| `/cart` · `/checkout` · `/order/:id` | 로그인 | UC2 · UC3 · UC4 · UC5 · UC6 |
| `/profile` · `/profile/{address,orders,payment,security}` | 로그인 | UC4 · UC10 · UC11 |
| `/chat` · `/support` | 로그인 | UC15 |
| `/support/desk` | 상담원 · 관리자 | UC21 |
| `/admin/{category,product,allproducts,stock,import}` | 관리자 | UC16 |
| `/admin/{banner,notice,broadcast,event,home}` | 관리자 | UC17 |
| `/admin/refund` · `/admin/delivery` | 관리자 | UC18 · UC19 |

회원 · 쿠폰 · 검색 기록 관리(UC20 · UC17 일부)는 API 만 있고 화면이 없다.
