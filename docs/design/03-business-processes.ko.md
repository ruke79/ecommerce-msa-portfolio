# 설계 03. 업무 프로세스

[日本語](03-business-processes.md) | **한국어**

> 작성일: 2026-11-29 · 상태: ✅ · 근거: order · pay · catalog · cart · coupon · delivery · user 서비스의 코드(사가 · 아웃박스 · 리스너 · `@Scheduled`) — 코드에서 읽었다
>
> 관련: [01 유스케이스](01-use-cases.ko.md) · [02 클래스 다이어그램](02-class-diagrams.ko.md) · [04 시퀀스 · 상태](04-sequence-and-state.ko.md) · [03(본편) 아키텍처와 신뢰성](../03-architecture-and-reliability.ko.md) · [76 주문 상태 읽기 모델](../76-order-status-read-model.ko.md)

## 0. 읽는 법

- 업무 흐름을 활동 도표로 그린다 — Mermaid 에는 BPMN 이 없어 `flowchart` 를 쓰고, 단계마다 **맡는 쪽**(👤 사람 또는 서비스 이름)을 노드 앞에 적거나 `subgraph` 를 레인으로 쓴다.
- 선 — 실선 `-->` 는 같은 레인 안의 다음 단계 또는 **동기 호출**(HTTPS Feign · gRPC), 굵은 선 `==>` 는 **비동기 메시지**(Kafka, 라벨이 토픽), 점선 `-.->` 은 예외 · 보상 경로.
- 서비스의 상태 변경과 보낼 메시지는 **같은 트랜잭션의 아웃박스 행**으로 묶여 있다(라벨 `[아웃박스]`). 예외: `coupon-rollback` · `cart-rollback` · `order-completed` · `order-refunded` 는 커밋 뒤 직접 보낸다(최선 노력 — 실패는 로그).
- 모든 리스너 토픽에는 `<토픽>.DLT` 가 있다 — 일시 오류는 약 3분(1 · 2 · 4 · 8 · 16 · 30초 …) 재시도 뒤 DLT 로, 경보 `KafkaDeadLetterPublished`(`common/.../kafka/DltRetryPolicy`).

## 1. 주문에서 구매 확정까지(카드 결제 — 정상 흐름)

```mermaid
flowchart TB
    s1["👤 회원 — 체크아웃에서 주문"]
    s2["order — 장바구니 읽기(cart) · 쿠폰 견적(coupon)<br/>주문 생성 NOT_PROCESSED [아웃박스 order-status]"]
    s3["catalog — 재고 예약 HELD(gRPC, 30분)"]
    s4["👤 회원 — 결제 시작"]
    s5["order — 결제창 하나 잠금 · 재고 예약 연장<br/>coupon — payment-claim(이 주문이 쿠폰을 잡음)"]
    s6["👤 회원 ↔ 결제사 — 결제창에서 결제"]
    s7["order — 결제사 승인 검증 · 기록<br/>[아웃박스 payment-request]"]
    s8["pay — 결제 기록 COMPLETED [아웃박스 payment]"]
    f1["order — 사가: PAID<br/>[아웃박스 product-update · cart-empty · order-status]"]
    f2["coupon — USED"]
    f3["delivery — 배송 · 상자 #1 PENDING<br/>[아웃박스 delivery-status]"]
    f4["notification — 결제 완료 알림"]
    g1["catalog — 차감 · 예약 COMMITTED"]
    g2["cart — 주문한 줄만 삭제"]
    g3["order — PROCESSING"]
    h1["👤 관리자 — 송장 번호 등록<br/>delivery — 택배사 조회(60초마다)"]
    h2["order — DISPATCHED → DELIVERED"]
    h3{"구매 확정"}
    h4["order — COMPLETED<br/>order-completed"]

    s1 --> s2 --> s3 --> s4 --> s5 --> s6 --> s7
    s7 ==>|order| s8
    s8 ==>|payment| f1
    s8 ==>|payment| f2
    s8 ==>|payment| f3
    s8 ==>|payment| f4
    f1 ==>|product-update| g1
    f1 ==>|cart-empty| g2
    f3 ==>|delivery-status| g3
    g3 --> h1
    h1 ==>|delivery-status| h2
    h2 --> h3
    h3 -->|"👤 회원이 누름"| h4
    h3 -->|"⏰ 배송 완료 7일 뒤 자동"| h4
```

| 단계 | 동기 · 비동기 | 근거 |
|---|---|---|
| 주문 생성 | 동기 — 장바구니(Feign) · 쿠폰 견적(Feign) · DB 트랜잭션 · 재고 예약(gRPC 또는 HTTP) | `OrderService.createOrder`(트랜잭션 없음 — 원격 호출을 커넥션 밖에서) · `OrderDataService.createOrder` |
| 결제 시작 | 동기 — `POST /payment/stock-hold/{trackingId}` | `OrderService.renewCheckoutHold` · `OrderCouponClaim.claim` |
| 결제 기록 | 동기 — 결제사 승인 조회 → 한 트랜잭션에 `providerPaymentId` + 아웃박스 | `OrderDataService.recordPayment` |
| 결제 응답 | 비동기 — `order` → pay → `payment` | pay `PaymentService.persistPayment` |
| 후속 | 비동기 — `payment` 를 order · coupon · delivery · notification 이 **각자** 받는다 | `OrderSaga.process` · `PaymentResponseConsumer` · `PaymentCompletedListener` |
| 배송 | 비동기 — `delivery-status` 는 주문 전체 상태(가장 뒤처진 상자)가 바뀔 때만 | `DeliveryStatusPublisher` · `OrderDeliveryStatusService.apply` |
| 구매 확정 | 동기(회원) 또는 정기 작업(`autoConfirmSweep` — 1시간마다, 배송 완료 7일 뒤) | `OrderPurchaseConfirmationService` |

**규칙 — 금액 · SKU 는 서버가 정한다**: 주문 생성은 화면이 보낸 금액을 쓰지 않고 장바구니를 catalog 의 지금 가격으로 다시 계산한다. 배송지는 본문 그대로지만 `OrderAddressDto` 검증을 거친다.

## 2. 결제 수단별 흐름

```mermaid
flowchart LR
    start(["결제 시작<br/>stock-hold"]) --> m{"결제 수단"}
    m -->|Stripe| s1["Checkout 세션 만들기"] --> s2["Stripe 결제창"] --> s3{"복귀 또는 웹훅"}
    s3 -->|"stripe/confirm"| rec
    s3 -->|"stripe/webhook<br/>checkout.session.completed"| rec
    m -->|PayPal| pp1["화면 SDK 가 주문 · 캡처"] --> pp2["payment/paypal"] --> rec
    pp1 -.->|창 닫음| ppc["paypal/cancel<br/>→ CANCELED · 재고 해제 · 쿠폰 복구"]
    m -->|"포트원(KG이니시스)"| po1["리디렉션 결제"] --> po2{"portone/confirm"}
    po2 -->|결제됨| rec
    po2 -->|가상계좌 발급| va["UNPAID<br/>가상계좌 정보 저장"]
    va -->|입금 웹훅| rec
    m -->|무통장 입금| bt1["bank-transfer/start<br/>UNPAID · 입금 기한 48시간<br/>재고 · 쿠폰을 기한+1시간 잡음"]
    bt1 --> bt2{"입금?"}
    bt2 -->|"관리자 deposit-confirmed"| rec
    bt2 -.->|"기한 지남(1시간마다 확인)"| btx["CANCELED<br/>재고 해제 · 쿠폰 복구"]
    bt2 -.->|"회원 · 관리자 취소"| btx
    rec["recordPayment<br/>① 주인 확인 ② 행 잠금 ③ 같은 결제면 그대로<br/>④ 결제사 승인 검증 · 금액 · 통화 일치<br/>⑤ 다른 결제가 이미 있으면 거절 + 이중 결제 경보<br/>[아웃박스 payment-request COMPLETED]"]
    rec ==>|order| pay[["pay-service"]]
```

- 모든 수단이 `OrderDataService.recordPayment` 하나로 모인다 — 복귀와 웹훅이 둘 다 와도 두 번째는 같은 결제라 그대로 돌아간다(멱등).
- 결제 시작 때 탭마다 `Payment-Attempt` 키 — 다른 탭의 결제창이 살아 있는 동안(`order.payment-attempt.window-minutes`, 10분) 두 번째 결제창을 막는다.
- 포트원은 지금 체크아웃에서 숨겨져 있다(`checkout/Payment.jsx` 의 `HIDDEN_METHODS`), 무통장 입금은 회원당 입금 대기 3건까지.
- 대사: `UnconfirmedPaymentWatch`(5분마다) — 결제가 기록됐는데 10분 넘게 결제 전이면 경보 `OrderPaymentUnconfirmed`. 취소 · 환불된 주문에 결제가 도착하면 경보 `OrderPaymentForInactiveOrder`(사람이 결제사 콘솔에서 환불).

## 3. 재고 — 예약 · 차감 · 품절 취소

```mermaid
flowchart TB
    subgraph O["order-service"]
        o1["주문 생성"]
        o2["결제 시작 · 무통장 시작"]
        o3["취소 · 입금 기한 지남"]
        o4["PAID — [아웃박스 product-update]"]
        o5["품절 기록: 줄마다 shortQty<br/>[아웃박스 delivery-resync]"]
        o6{"무통장?"}
        o7["부족분만 부분 환불<br/>(전부면 REFUNDED)"]
        o8["MANUAL — 사람이 처리"]
    end
    subgraph K["catalog-service"]
        k1["Reserve: 모든 줄 HELD<br/>또는 아무것도 잡지 않고 부족 목록"]
        k2["Release: HELD → RELEASED"]
        k3["기한 지난 예약 RELEASED<br/>(60초마다)"]
        k4["차감(수량 −, 판매 +)<br/>예약 COMMITTED · 처리 원장"]
        k5["부족 → stock_shortage 행<br/>(2초마다 발행)"]
    end
    subgraph D["delivery-service"]
        d1["발송 전 상자를 배정 수로 줄임<br/>빈 상자 취소 · 송장 붙은 상자는 수동 확인"]
    end
    subgraph N["notification-service"]
        n1["'일부 상품 품절 취소' 알림"]
    end
    o1 -->|"gRPC Reserve"| k1
    k1 -.->|"SHORT · REJECTED → 주문 삭제 · 400"| o1
    o2 -->|"Reserve(연장)"| k1
    o3 -->|Release| k2
    k1 --> k3
    o4 ==>|product-update| k4
    k4 -.->|부족| k5
    k5 ==>|stock-shortage| o5
    o5 --> o6
    o6 -->|아니오| o7
    o6 -->|예| o8
    o5 ==>|delivery-resync| d1
    o7 ==>|order-refunded| n1
```

- 예약은 `product_size.quantity` 를 줄이지 않는다 — 살 수 있는 수 = 수량 − 살아 있는 HELD 합. 실제 차감은 결제 뒤 한 번(`product-update`, 이벤트 id `order-<id>` 로 중복 제거).
- 재고 예약 서비스에 닿지 못하면 **예약 없이 진행**한다(fail-open — 경보 `OrderStockHoldUnavailable`). 그 대신 결제 확정 차감이 부족을 잡아 품절 취소로 간다.
- 품절 취소는 대형 쇼핑몰의 방식대로 '있는 것만 보내고 나머지 환불'이다([docs/53](../53-restock-and-sold-out.ko.md)).

## 4. 반품 · 환불

```mermaid
flowchart TB
    start(["환불 요청<br/>POST /api/order/refund"]) --> who{"주문 상태"}
    who -->|"PAID · PROCESSING(발송 전)"| pre["회원 또는 관리자<br/>줄 · 수량 선택"]
    who -->|"DISPATCHED · DELIVERED · COMPLETED"| post["관리자만"]
    who -.->|"무통장 입금 주문"| bt["회원은 불가 — 관리자"]
    pre --> calc
    post --> calc
    calc["금액 계산(RefundPricing — 마지막 환불이 남은 전부)<br/>결제사 환불(멱등 키 refundKey)<br/>OrderRefund 기록 · 줄 refundedQty"]
    calc --> full{"전액?"}
    full -->|예| r1["REFUNDED<br/>[아웃박스 payment-request CANCELED]<br/>→ pay CANCELED → 배송 취소<br/>쿠폰 복구(coupon-rollback)"]
    full -->|아니오| r2["상태 그대로 · 금액만"]
    r1 --> ship{"발송 전이었나?"}
    r2 --> ship
    ship -->|예| rs["바로 재입고<br/>[아웃박스 product-update restock]"]
    ship -->|아니오| wait["awaitingReturn = true<br/>(관리자 목록 '반품 대기')"]
    wait --> recv["관리자: 반품 수령<br/>admin/return-received"]
    recv --> rq{"재입고?"}
    rq -->|예| rs
    rq -->|아니오| disc["discardedQty"]
    r1 ==>|order-refunded| ntf[["알림"]]
    r2 ==>|order-refunded| ntf
```

- 반품 '신청 → 승인' 상태 기계는 코드에 없다 — 환불이 먼저고, 발송 뒤 환불은 물건이 돌아오기를 `awaitingReturn` 으로 기다린다.
- 결제사 콘솔에서 먼저 환불하면 PayPal 웹훅(`PAYMENT.CAPTURE.REFUNDED`)이 같은 흐름에 들어온다(`recordExternalRefund` — 같은 환불 id 는 건너뜀). 분쟁(`CUSTOMER.DISPUTE.*`)은 상태를 바꾸지 않고 경보 `PaymentDisputeOpened` 만.
- 발송 전 · 중의 배송 취소(`delivery-status CANCELLED`)는 주문을 `PAID` 로 되돌려 다시 환불할 수 있게 한다.

## 5. 가입 · 메일 인증

```mermaid
flowchart LR
    subgraph G["👤 손님"]
        g1["가입 양식 제출"]
        g2["메일의 링크 누름"]
        g3["재발송 요청"]
    end
    subgraph U["user-service"]
        u1["유출 비밀번호 확인(HIBP, 트랜잭션 밖)"]
        u2["한 트랜잭션: 계정 생성<br/>[아웃박스 user-created · registration-mail(언어만)]"]
        u3["메일 릴레이(10초마다)<br/>이미 인증이면 건너뜀<br/>보낼 때 토큰 생성"]
        u4["토큰 확인 → emailVerified<br/>→ /signin?verified=1"]
        u5["인증 안 된 계정 정리(1시간마다)"]
    end
    subgraph NT["notification-service"]
        n1["메일 행 PENDING → SMTP 발송<br/>실패면 RETRYABLE 재시도"]
    end
    subgraph CP["coupon · chat"]
        x1["가입 쿠폰 발급 · 채팅 회원 생성"]
    end
    g1 --> u1 --> u2 --> u3
    u3 ==>|outgoing-mail| n1
    u2 ==>|user-created| x1
    n1 --> g2 --> u4
    g3 --> u3
    u2 -.-> u5
```

- 아웃박스 행에는 원문 토큰도 이메일도 없다 — 토큰은 릴레이가 **보낼 때** 만든다. 보내지 못하면 그 트랜잭션이 롤백되고 다음 주기에 새 토큰으로 다시.
- 재발송 응답은 주소가 있든 없든 같다(계정 존재를 알리지 않는다). 비밀번호 재설정 메일도 같은 릴레이(`password-reset-mail` 행)를 쓴다.

## 6. 로그인 · 2단계 인증 · 세션 해제

```mermaid
flowchart TB
    s(["로그인"]) --> how{"방법"}
    how -->|비밀번호| pw["비밀번호 확인<br/>실패 횟수 Redis — 넘으면 잠금"]
    how -->|소셜| oa["OAuth2 공급자"]
    how -->|패스키| pk["WebAuthn 서명 확인<br/>서명 카운터는 늘기만"]
    pw --> tf{"2단계 인증 켬?"}
    oa --> tf
    tf -->|예| pend["대기 쿠키(파생 키)<br/>TOTP · SMS · 복구 코드 중 하나<br/>시도 횟수 제한 — 넘으면 429"]
    tf -->|아니오| risk{"처음 보는 기기 · 위험?"}
    pend --> issue
    risk -->|예| mailc["메일 확인 코드"] --> issue
    risk -->|아니오| issue
    pk --> issue
    issue["액세스 토큰 + 리프레시 쿠키(묶음)<br/>기기 기록 · 새 기기면 security-alert<br/>유출 비밀번호면 변경 권고"]
    issue --> use(["API 사용"])
    use --> exp{"액세스 토큰 만료"} --> rf["/api/token/refresh — 회전<br/>재사용 감지 → 묶음 전체 해제"]
    rf --> use
    cut["비밀번호 변경 · 재설정 · 잠금 · 탈퇴 · 모든 기기 로그아웃"] --> cutoff["Redis auth:cutoff:{uid} = 지금<br/>리프레시 묶음 모두 해제<br/>auth:session-revoked 발행"]
    cutoff -.->|"게이트웨이: 그보다 이른 토큰 401"| use
    cutoff -.->|"SSE · 채팅 연결 끊음(4401)"| use
```

- 게이트웨이의 해제 확인은 Redis GET 하나(300ms 상한, 실패하면 통과 — 계수기 `gateway_session_cutoff_total{result}`). 근거 [docs/57 §22](../57-remaining-priorities.ko.md) · [docs/68](../68-refresh-token-rotation.ko.md).
- 패스키 로그인에는 따로 2단계 인증 단계가 없다(패스키 자체가 소유 + 생체 · PIN).
- 운영의 SMS 발송기는 `logging` 이라 SMS 코드가 실제로 도착하지 않는다 — 공급자 연결 전까지 SMS 2단계 인증은 켤 수 없다([docs/24](../24-sms-notifications.ko.md)).

## 7. 보상(사가의 되돌리기) 한눈에

| 일어난 일 | 상태 | 되돌리는 것 | 방식 |
|---|---|---|---|
| PayPal 창 닫음 | NOT_PROCESSED → CANCELED | 재고 해제 · 쿠폰 복구 | 동기 Release · `coupon-rollback`(직접) |
| 무통장 취소 · 기한 지남 | UNPAID → CANCELED | 재고 해제 · 쿠폰 복구(가상계좌는 먼저 닫음) | 같음 |
| 결제 응답 CANCELED(결제 전 주문) | NOT_PROCESSED → CANCELED | 장바구니 합계 · 쿠폰 · 재고 | `cart-rollback` · `coupon-rollback` · Release — pay 가 FAILED 를 내지 않아 실제로는 드물다 |
| 전액 환불 | → REFUNDED | 쿠폰 복구 · 재입고 · 결제 취소 · 배송 취소 | `coupon-rollback` · 아웃박스 `product-update restock` · `payment-request CANCELED` |
| 결제 확정 차감 부족 | 상태 그대로(전부면 REFUNDED) | 부족분 환불 · 상자 줄임 | `stock-shortage` → 부분 환불 · `delivery-resync` |
| 배송 취소(발송 전) | PROCESSING · DISPATCHED → PAID | 환불 가능 상태로 | `delivery-status CANCELLED` |
