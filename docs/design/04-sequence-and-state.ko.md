# 설계 04. 시퀀스 다이어그램 · 상태 다이어그램

[日本語](04-sequence-and-state.md) | **한국어**

> 작성일: 2026-11-29 · 상태: ✅ · 근거: `OrderService` · `OrderDataService` · `OrderSaga` · `OrderStatusChanger` · `OrderDeliveryStatusService` · pay `PaymentService` · catalog `StockReservation` · delivery `DeliveryStatus` · `Delivery.overallStatus` · coupon `CouponService` · chat `SupportThread` · gateway `JwtAuthorizationGatewayFilterFactory` — 코드에서 읽었다
>
> 관련: [01 유스케이스](01-use-cases.ko.md) · [02 클래스 다이어그램](02-class-diagrams.ko.md) · [03 업무 프로세스](03-business-processes.ko.md) · [76 주문 상태 읽기 모델](../76-order-status-read-model.ko.md) · [59 결제 전 재고 예약](../59-stock-reservation.ko.md)

## 0. 읽는 법

- 시퀀스의 실선 화살표 `->>` 는 동기 호출(HTTPS · gRPC), 점선 `-->>` 는 응답, `-)` 은 **Kafka 비동기 메시지**(라벨이 토픽)다.
- `Note` 의 `[tx]` 는 DB 트랜잭션 한 번, `[아웃박스]` 는 그 트랜잭션에 함께 쓰는 아웃박스 행이다 — 릴레이가 커밋 뒤(또는 10초 주기) Kafka 로 보낸다.

## 1. 시퀀스 — 주문 생성

```mermaid
sequenceDiagram
    autonumber
    actor C as 회원(화면)
    participant G as gateway
    participant O as order
    participant CR as cart
    participant CP as coupon
    participant K as catalog
    C->>G: POST /order-service/api/order/create<br/>Idempotency-Key
    G->>G: JWT 확인 · auth:cutoff 확인<br/>User-Id · User-Demo 헤더 씀
    G->>O: POST /api/order/create
    O->>O: 같은 키의 주문이 있나(create_key)
    alt 이미 있음
        O-->>C: 처음 만든 주문
    end
    O->>CR: GET /api/cart/checkout (Feign · 서킷 브레이커)
    CR-->>O: 고른 줄 · 지금 가격
    O->>CP: POST /api/coupon/internal/quote(장바구니 본문)
    CP-->>O: 할인 견적
    Note over O: [tx] Order NOT_PROCESSED + 줄 + 배송지<br/>[아웃박스] order-status(created)
    O->>K: gRPC Release(이 회원의 앞 주문 예약)
    O->>K: gRPC Reserve(orderId, 30분, 줄)
    alt HELD
        K-->>O: held · expiresAt
        O->>O: stockHoldUntil 기록
    else SHORT · REJECTED
        K-->>O: 부족 목록
        O->>O: 주문 삭제(discardUnplaced)
        O-->>C: 400
    else UNAVAILABLE(닿지 못함)
        O->>O: 예약 없이 진행(fail-open · 경보)
    end
    O-->>C: orderId
```

## 2. 시퀀스 — 결제와 사가(카드 결제)

```mermaid
sequenceDiagram
    autonumber
    actor C as 회원
    participant O as order
    participant CP as coupon
    participant K as catalog
    participant S as 결제사(Stripe)
    participant P as pay
    participant CR as cart
    participant D as delivery
    participant N as notification
    C->>O: POST /payment/stock-hold/{trackingId}<br/>Payment-Attempt
    O->>O: 결제창 하나 잠금(10분)
    O->>K: Reserve(30분 연장)
    O->>CP: POST /internal/payment-claim
    CP-->>O: CLAIMED
    C->>O: POST /payment/stripe/session
    O->>S: Checkout 세션 만들기
    O-->>C: 결제창 주소
    C->>S: 결제
    S-->>C: /order/{id}?stripe=success
    C->>O: POST /payment/stripe/confirm
    O->>S: 승인 조회(금액 · 통화 · 참조)
    Note over O: [tx] 행 잠금 · providerPaymentId<br/>[아웃박스] payment-request COMPLETED
    S--)O: (웹훅 checkout.session.completed — 같은 결제면 그대로)
    O-)P: order
    O-)N: order (주문 접수 알림)
    Note over P: [tx] Payment COMPLETED<br/>[아웃박스] payment
    P-)O: payment COMPLETED
    P-)CP: payment
    P-)D: payment
    P-)N: payment
    Note over O: [tx] OrderSaga.process → PAID<br/>[아웃박스] order-status · product-update · cart-empty
    Note over CP: [tx] 쿠폰 USED · usedOrderId<br/>처리 원장 payment-{paymentId}
    Note over D: [tx] Delivery + 상자 #1 PENDING<br/>[아웃박스] delivery-status
    O-)K: product-update
    Note over K: [tx] 차감 · 예약 COMMITTED · 처리 원장
    O-)CR: cart-empty
    Note over CR: [tx] 주문한 줄만 삭제 · 처리 원장
    D-)O: delivery-status PENDING
    Note over O: PAID → PROCESSING
```

- 결제 응답 `payment` 는 네 서비스가 **서로 다른 컨슈머 그룹**으로 각자 받는다 — 하나가 실패해도(재시도 → DLT) 다른 셋은 진행한다.
- 같은 이벤트가 두 번 와도 각 서비스의 처리 원장(`processed_event`)이 거른다. 처리 원장은 30일 뒤 지운다(`ProcessedEventPurger`).

## 3. 상태 — 주문(`OrderStatus`)

```mermaid
stateDiagram-v2
    [*] --> NOT_PROCESSED: 주문 생성
    NOT_PROCESSED --> PAID: 결제 응답 COMPLETED(사가)
    NOT_PROCESSED --> UNPAID: 무통장 시작 · 가상계좌 발급
    UNPAID --> PAID: 입금 확인(관리자 · 웹훅) → 결제 응답
    NOT_PROCESSED --> CANCELED: PayPal 창 닫음 · 결제 응답 CANCELED
    UNPAID --> CANCELED: 취소 · 입금 기한 지남
    PAID --> PROCESSING: 배송 PENDING
    PAID --> DISPATCHED: 배송 출발 계열
    PROCESSING --> DISPATCHED: 배송 출발 계열
    PAID --> DELIVERED: 배송 완료
    PROCESSING --> DELIVERED: 배송 완료
    DISPATCHED --> DELIVERED: 배송 완료
    PROCESSING --> PAID: 배송 취소
    DISPATCHED --> PAID: 배송 취소
    DELIVERED --> COMPLETED: 구매 확정(회원 · 7일 뒤 자동)
    PAID --> REFUNDED: 전액 환불
    PROCESSING --> REFUNDED: 전액 환불
    DISPATCHED --> REFUNDED: 전액 환불(관리자)
    DELIVERED --> REFUNDED: 전액 환불(관리자)
    COMPLETED --> REFUNDED: 전액 환불(관리자)
    CANCELED --> [*]
    REFUNDED --> [*]
    COMPLETED --> [*]
```

| 전이 | `source` | 근거 |
|---|---|---|
| → NOT_PROCESSED | `created` | `OrderDataService.createOrder` → `OrderStatusChanger.created` |
| NOT_PROCESSED · UNPAID → PAID | `payment-saga` | `OrderSaga.process`(`markPaid` — 결제 시각도) |
| NOT_PROCESSED → UNPAID | `bank-transfer` · `virtual-account` | `startBankTransfer` · `registerVirtualAccount` |
| → CANCELED | `customer` · `admin` · `payment-saga` · `deposit-expired` | `cancelPaypalPayment` · `OrderSaga.rollback` · `cancelUnpaid` · `expireUnpaid` |
| PAID → PROCESSING → DISPATCHED → DELIVERED | `delivery` | `OrderDeliveryStatusService.apply` — **앞으로만**(PAID 0 < PROCESSING 1 < DISPATCHED 2 < DELIVERED 3), 처리 원장 `delivery-status:<배송>:<상태>` |
| PROCESSING · DISPATCHED → PAID | `delivery-cancelled` | `revertToPaidOnCancel` — 다시 환불할 수 있게 |
| DELIVERED → COMPLETED | `customer` · `auto-confirm` | `OrderPurchaseConfirmationService` — `order-completed` 발행 |
| → REFUNDED | `customer` · `admin` · `provider` | `OrderDataService.refundOrder` · `recordExternalRefund` — **전액일 때만**, 일부 환불은 상태 그대로 |

- 모든 전이는 `OrderStatusChanger` 하나를 지나고 같은 트랜잭션에 `order-status` 아웃박스 행을 쓴다(같은 상태로의 '전이'는 행을 쓰지 않는다 — 가드 B-78).
- 회원이 직접 환불할 수 있는 것은 `PAID` · `PROCESSING` 뿐이다(`SELF_SERVICE_REFUNDABLE`). 결제된 상태 묶음은 `PAID_STATUSES` = PAID · PROCESSING · DISPATCHED · DELIVERED · COMPLETED.

## 4. 상태 — 재고 예약(`StockReservation.Status`)

```mermaid
stateDiagram-v2
    [*] --> HELD: Reserve(주문 생성 · 결제 시작 · 무통장 시작)
    HELD --> HELD: rehold — 기한 연장
    HELD --> COMMITTED: 결제 확정 차감(product-update)
    HELD --> RELEASED: Release(취소 · 앞 주문 대체)
    HELD --> RELEASED: 기한 지남(60초마다)
    COMMITTED --> [*]
    RELEASED --> [*]
```

- `HELD` 는 수량을 줄이지 않는다 — 살 수 있는 수 = `quantity` − 살아 있는 HELD. 실제 차감은 `COMMITTED` 와 같은 트랜잭션에서.

## 5. 상태 — 배송 상자(`DeliveryStatus`)와 주문 전체 상태

```mermaid
stateDiagram-v2
    [*] --> PENDING: 결제 완료로 배송 생성
    PENDING --> INFO_RECEIVED: 송장 등록
    INFO_RECEIVED --> PICKED_UP
    PICKED_UP --> IN_TRANSIT
    IN_TRANSIT --> CUSTOMS_HOLD: 해외
    CUSTOMS_HOLD --> CUSTOMS_CLEARED
    CUSTOMS_CLEARED --> IN_TRANSIT
    IN_TRANSIT --> OUT_FOR_DELIVERY
    OUT_FOR_DELIVERY --> ATTEMPT_FAILED: 부재
    ATTEMPT_FAILED --> OUT_FOR_DELIVERY: 재배달
    OUT_FOR_DELIVERY --> DELIVERED
    IN_TRANSIT --> EXCEPTION: 언제든
    EXCEPTION --> IN_TRANSIT: 정상 스캔
    EXCEPTION --> DELIVERED
    EXCEPTION --> RETURNED
    PENDING --> CANCELLED: 발송 전 취소
    INFO_RECEIVED --> CANCELLED: 발송 전 취소
    DELIVERED --> [*]
    RETURNED --> [*]
    CANCELLED --> [*]
```

- 규칙(`isProgressFrom`): 끝 상태(DELIVERED · RETURNED · CANCELLED)와 같은 상태는 바꾸지 않는다, EXCEPTION · RETURNED 로는 언제든, EXCEPTION 에서 IN_TRANSIT 이후로, ATTEMPT_FAILED → OUT_FOR_DELIVERY(재배달), 그 밖에는 순서상 뒤로만. 취소는 발송 전(PENDING · INFO_RECEIVED)만.
- 조회 주기는 상태마다 다르다(INFO_RECEIVED 6시간 · IN_TRANSIT 3시간 · OUT_FOR_DELIVERY 30분 · EXCEPTION 12시간) — `TrackingPoller` 가 60초마다 때가 된 상자를 리스(10분)로 잡고 택배사 호출은 트랜잭션 밖에서.
- **주문 전체 상태**(`Delivery.overallStatus()`): 상자 없음 → PENDING, 모두 CANCELLED → CANCELLED, EXCEPTION 단계 상자가 있으면 그 상태, 아니면 취소되지 않은 상자 중 **가장 뒤처진 것**. `delivery-status` 는 이 값이 바뀔 때만 나간다.

| 상자 상태 | 단계(stage) | 주문 상태 |
|---|---|---|
| PENDING | ORDERED | PROCESSING |
| INFO_RECEIVED · PICKED_UP · IN_TRANSIT · CUSTOMS_* · OUT_FOR_DELIVERY · ATTEMPT_FAILED · EXCEPTION | SHIPPED · IN_TRANSIT · CUSTOMS · EXCEPTION | DISPATCHED |
| DELIVERED | DELIVERED | DELIVERED |
| CANCELLED | CANCELLED | PAID 로 되돌림 |
| RETURNED | EXCEPTION | (무시) |

## 6. 상태 — 쿠폰

```mermaid
stateDiagram-v2
    state "NOT_USED" as NOT_USED {
        state "비어 있음" as Free
        state "결제 중(paymentOrderId · paymentUntil)" as Claimed
        [*] --> Free
        Free --> Claimed: payment-claim(이 주문)
        Claimed --> Free: 기한 지남 · 복구(coupon-rollback)
        Claimed --> Claimed: 같은 주문이 다시 claim
    }
    [*] --> NOT_USED: 발급(관리자 · 기획전 · 가입)
    NOT_USED --> USED: 결제 응답 COMPLETED(usedOrderId)
    USED --> NOT_USED: 복구 — 그 주문의 취소 · 전액 환불
```

- 저장되는 상태는 `NOT_USED` · `USED` 둘뿐이다. '결제 중'은 `paymentOrderId` · `paymentUntil` 칸, 만료는 `endDate` 로 계산(`isUsableAt`)한다 — EXPIRED 상태는 없다.
- 결제 중인 쿠폰으로 다른 주문의 견적 · 결제 시작은 거절(`IN_PAYMENT_ELSEWHERE`). 한 쿠폰으로 두 주문이 결제되면 `USED_BY_ANOTHER_ORDER` + 경보 `CouponDoubleUse`.

## 7. 상태 — 1:1 상담 스레드(`SupportThreadStatus`)

```mermaid
stateDiagram-v2
    [*] --> WAITING: 회원이 주제를 골라 엶
    WAITING --> ACTIVE: 상담원 claim
    ACTIVE --> WAITING: release(놓기)
    WAITING --> CLOSED: close
    ACTIVE --> CLOSED: close(회원 · 상담원)
    CLOSED --> [*]: 회원 평점(선택)
```

## 8. 상태 — 결제 기록 · 아웃박스 행 · 메일

```mermaid
stateDiagram-v2
    state "pay.Payment" as PAY {
        state "COMPLETED" as P_DONE
        state "CANCELED" as P_CANCEL
        [*] --> P_DONE: 결제 요청 COMPLETED
        P_DONE --> P_CANCEL: 결제 요청 CANCELED(전액 환불)
    }
    state "아웃박스 행(OutboxStatus)" as OB {
        state "STARTED" as O_START
        state "COMPLETED" as O_DONE
        state "FAILED" as O_FAIL
        [*] --> O_START: 상태 변경과 같은 트랜잭션
        O_START --> O_DONE: 브로커 ack
        O_START --> O_START: 일시 오류 — 묶음을 멈추고 다음 주기
        O_START --> O_FAIL: 영구 오류(너무 큼 · 직렬화) — 경보
    }
    state "notification.MailMessage(MailStatus)" as ML {
        state "PENDING" as M_PEND
        state "SENT" as M_SENT
        state "RETRYABLE" as M_RETRY
        state "FAILED" as M_FAIL
        [*] --> M_PEND
        M_PEND --> M_SENT
        M_PEND --> M_RETRY: 일시 실패
        M_RETRY --> M_SENT
        M_RETRY --> M_FAIL: 시도 상한
    }
```

- pay 는 `FAILED` 를 만들지 않는다(공통 열거형에는 있다). 아웃박스의 FAILED 행은 복구 쿼리로 `STARTED` 로 되돌려 다시 보낸다([docs/76 §3-2](../76-order-status-read-model.ko.md)).

## 9. 시퀀스 — 비밀번호 재설정과 세션 해제

```mermaid
sequenceDiagram
    autonumber
    actor A as 다른 기기(로그인 중)
    actor B as 사용자(재설정)
    participant G as gateway
    participant U as user
    participant R as Redis
    participant N as notification
    B->>U: POST /public/forgot-password
    Note over U: [tx][아웃박스] password-reset-mail
    U-)N: outgoing-mail(보낼 때 토큰 생성)
    N-->>B: 메일(재설정 링크)
    B->>U: POST /public/reset-password(token)
    Note over U: [tx] 토큰 확인 · 새 비밀번호 · markUsed
    U->>R: auth:cutoff:{uid} = 지금<br/>리프레시 묶음 모두 해제<br/>PUBLISH auth:session-revoked
    U-)N: security-alert
    A->>G: API(옛 액세스 토큰)
    G->>R: GET auth:cutoff:{uid} (300ms 상한)
    G-->>A: 401(iat 가 cutoff 보다 이름)
    A->>U: GET /api/token/refresh
    U-->>A: 401 · 쿠키 지움 → 로그인 화면
```
