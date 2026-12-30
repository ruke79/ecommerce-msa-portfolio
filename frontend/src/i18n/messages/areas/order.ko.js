/**
 * 한국어 문구 — 영역 "order" (docs/60 §2). 키 앞머리는 영역의 화면 이름으로 한다.
 *
 * <p>영역마다 파일을 나눈 이유: 한 파일(ko.js)에 모두 모으면 여러 사람이 동시에 고칠 때 늘 충돌한다. 합치는 곳은 ../ko.js 이고,
 * 같은 키가 두 파일에 있으면 i18n.test.jsx 가 실패한다.
 *
 * <p>⚠️ 영어로 남아 있던 문구("Cart"·"*First Name"·"Save Address" 등)는 한국어 화면에서 지금 보이는 글자를
 * 그대로 옮겼다 — 테스트가 그 글자로 요소를 찾는다. 한국어로 다듬는 것은 테스트와 함께 따로 한다.
 *
 * <p>[JA] 韓国語文言 — 領域 "order"(docs/60 §2)。キーの接頭辞は領域の画面名にする。
 * 領域ごとにファイルを分けた理由: 一ファイル(ko.js)に全部集めると複数人が同時に直すとき常に衝突する。まとめる所は ../ko.js で、
 * 同じキーが二つのファイルにあると i18n.test.jsx が失敗する。
 * ⚠️ 英語で残っていた文言("Cart"・"*First Name"・"Save Address" など)は韓国語画面で今見えている文字を
 * そのまま移した — テストがその文字で要素を探す。韓国語に整えるのはテストと一緒に別途行う。
 */
const order = {
    // ── 결제 화면(checkout) — 배송지 ─────────────────────────────────────
    // [JA] ── 決済画面(checkout) — 配送先 ──
    "checkout.address.section_title": "배송 정보",
    "checkout.address.loading": "배송지를 불러오는 중…",
    "checkout.address.editing": "배송지를 수정하고 있습니다 — {{firstname}} {{lastname}}, {{address}}",
    "checkout.address.country": "*국가",
    "checkout.address.first_name": "*성",
    "checkout.address.last_name": "*이름",
    "checkout.address.state": "*시/도",
    "checkout.address.city": "*시/군/구",
    "checkout.address.zip_code": "*우편번호",
    "checkout.address.phone": "*전화번호",
    "checkout.address.address1": "*주소",
    "checkout.address.address2": "*상세 주소",
    "checkout.address.select_none": "선택 안 함",
    "checkout.address.update": "배송지 수정",
    "checkout.address.save": "배송지 저장",
    "checkout.address.cancel": "취소",
    "checkout.address.edit_aria": "배송지 수정",
    "checkout.address.delete_aria": "배송지 삭제",
    "checkout.address.active": "사용 중",
    "checkout.address.add_new": "새 배송지 추가",
    "checkout.address.error.firstname_required": "성을 입력해 주세요.",
    "checkout.address.error.firstname_max": "성은 20자를 넘을 수 없습니다.",
    "checkout.address.error.lastname_required": "이름을 입력해 주세요.",
    "checkout.address.error.lastname_max": "이름은 20자를 넘을 수 없습니다.",
    "checkout.address.error.phone_required": "전화번호를 입력해 주세요.",
    "checkout.address.error.phone_min": "전화번호는 3자 이상이어야 합니다.",
    "checkout.address.error.phone_max": "전화번호는 20자를 넘을 수 없습니다.",
    "checkout.address.error.state_required": "시/도를 입력해 주세요.",
    "checkout.address.error.state_min": "시/도는 2자 이상이어야 합니다.",
    "checkout.address.error.state_max": "시/도는 60자를 넘을 수 없습니다.",
    "checkout.address.error.city_required": "시/군/구를 입력해 주세요.",
    "checkout.address.error.city_min": "시/군/구는 2자 이상이어야 합니다.",
    "checkout.address.error.city_max": "시/군/구는 60자를 넘을 수 없습니다.",
    "checkout.address.error.zip_required": "우편번호를 입력해 주세요.",
    "checkout.address.error.zip_min": "우편번호는 2자 이상이어야 합니다.",
    "checkout.address.error.zip_max": "우편번호는 30자를 넘을 수 없습니다.",
    "checkout.address.error.address1_required": "기본 주소를 입력해 주세요.",
    "checkout.address.error.address1_min": "기본 주소는 5자 이상이어야 합니다.",
    "checkout.address.error.address1_max": "기본 주소는 100자를 넘을 수 없습니다.",
    "checkout.address.error.address2_min": "상세 주소는 5자 이상이어야 합니다.",
    "checkout.address.error.address2_max": "상세 주소는 100자를 넘을 수 없습니다.",
    "checkout.address.error.country_required": "국가를 입력해 주세요.",
    "checkout.address.error.country_min": "국가는 2자 이상이어야 합니다.",
    "checkout.address.error.country_max": "국가는 40자를 넘을 수 없습니다.",

    // ── 결제 화면 — 장바구니 요약 · 결제수단 · 쿠폰 ──────────────────────
    // [JA] ── 決済画面 — カート要約・決済手段・クーポン ──
    "checkout.cart.title": "장바구니",
    "checkout.cart.one_item": "1개",
    "checkout.cart.items": "{{count}}개",
    "checkout.cart.subtotal": "상품 금액",
    "checkout.payment.title": "결제 수단",
    "checkout.coupon.apply_failed": "쿠폰을 적용하지 못했습니다.",
    "checkout.error.create_failed": "주문을 생성하지 못했습니다. 다시 시도해 주세요.",
    "checkout.coupon_picker.empty": "사용할 수 있는 쿠폰이 없습니다.",
    "checkout.coupon_picker.owned": "보유 쿠폰 {{count}}장",
    "checkout.coupon_picker.expired": "사용 기간이 지났습니다",
    "checkout.coupon_picker.none": "쿠폰 사용 안 함",
    "checkout.coupon_picker.scope.category": "일부 카테고리",
    "checkout.coupon_picker.scope.product": "일부 상품",
    "checkout.coupon_picker.scope_count": "{{count}}개",
    "checkout.coupon_picker.no_limit": "기간 제한 없음",
    "checkout.coupon_picker.until": "{{date}}까지",

    // ── 결제수단(checkout/paymentMethods) — 상표(PayPal·Stripe)는 이름을 번역하지 않는다 ──
    // [JA] ── 決済手段(checkout/paymentMethods) — 商標(PayPal・Stripe)は名前を翻訳しない ──
    "payment.method.paypal.description": "PayPal 계정이 없어도 신용카드·체크카드로 결제할 수 있습니다.",
    "payment.method.stripe.description": "카드 결제. Stripe 결제 페이지로 이동했다가 돌아옵니다.",
    "payment.method.portone.name": "신용카드 (KG이니시스 · 포트원)",
    "payment.method.portone.description": "신용카드로 결제합니다. KG이니시스 결제창(일본어)이 열리고, 끝나면 이 화면으로 돌아옵니다.",
    "payment.method.credit_card.name": "신용카드",
    "payment.method.credit_card.description": "카드사 직접 연동은 PG 계약이 필요합니다. 포트원을 이용해 주세요.",
    "payment.method.cash.name": "무통장입금",
    "payment.method.cash.description": "주문 뒤 안내받은 계좌로 기한 안에 입금하면, 확인 후 결제가 완료됩니다.",

    // ── 주문 상세의 결제(order/Payment) ─────────────────────────────────
    // [JA] ── 注文詳細の決済(order/Payment) ──
    "payment.title": "결제",
    "payment.paypal_loading": "불러오는 중…",
    "payment.charge_amount": "결제 금액",
    "payment.charge_basis": "(주문 총액 {{total}} 기준)",
    "payment.portone.card": "신용카드",
    "payment.portone.vbank": "가상계좌 (무통장입금)",
    "payment.portone.opening": "결제창을 여는 중…",
    "payment.portone.issue_vbank": "가상계좌 발급받기",
    "payment.portone.pay": "신용카드로 결제하기 (KG이니시스)",
    "payment.portone.order_name": "주문 {{id}}",
    "payment.stripe.redirecting": "결제 페이지로 이동 중…",
    "payment.stripe.pay": "카드로 결제하기 (Stripe)",
    "payment.unavailable": "이 결제수단은 아직 사용할 수 없습니다.",
    "payment.confirm_delayed": "결제 확인이 지연되고 있습니다. 잠시 후 새로고침해 주세요 — 결제가 되었다면 자동으로 반영됩니다.",
    "payment.error.record_failed": "결제는 처리되었지만 주문에 반영하지 못했습니다. 고객센터로 문의해 주세요.",
    "payment.error.cancel_failed": "결제 취소를 처리하지 못했습니다.",
    "payment.error.no_checkout_url": "결제 페이지 주소를 받지 못했습니다.",
    "payment.error.start_failed": "결제를 시작하지 못했습니다. 잠시 후 다시 시도해 주세요.",
    "payment.error.portone_not_configured": "포트원이 설정되지 않았습니다 (REACT_APP_PORTONE_STORE_ID).",
    "payment.error.channel_key_missing": "포트원 채널 키(REACT_APP_PORTONE_CHANNEL_KEY)가 설정되지 않았습니다.",
    "payment.error.not_completed": "결제가 완료되지 않았습니다.",
    // 포트원 결제창의 실패 — PG 문구를 알아보고 다시 말한다(util/portoneError · docs/60 §12)
    // [JA] ポートワン決済ウィンドウの失敗 — PG の文言を判別して言い直す(util/portoneError · docs/60 §12)
    "payment.portone.error.canceled": "결제를 취소했습니다. 다시 결제하려면 버튼을 눌러 주세요.",
    "payment.portone.error.timeout": "결제 시간이 초과되었습니다. 다시 시도해 주세요.",
    "payment.portone.error.insufficient": "잔액이 부족하거나 카드 한도를 넘었습니다. 다른 카드나 결제 수단을 이용해 주세요.",
    "payment.portone.error.card": "카드 정보를 확인할 수 없습니다. 카드 번호·유효기간·비밀번호를 확인해 주세요.",
    "payment.portone.error.auth": "본인 인증에 실패했습니다. 다시 시도해 주세요.",
    "payment.portone.error.generic_code": "결제사에서 결제를 완료하지 못했습니다. (오류 코드: {{code}})",

    // ── 무통장입금 · 가상계좌(order/BankTransfer) ────────────────────────
    // [JA] ── 銀行振込・仮想口座(order/BankTransfer) ──
    "bank_transfer.intro": "입금자명을 적고 안내를 받으세요. 안내에 적힌 계좌로 기한 안에 입금하면 확인 뒤 결제가 완료됩니다.",
    "bank_transfer.depositor": "입금자명",
    "bank_transfer.depositor_placeholder": "입금자명 (통장에 찍힐 이름)",
    "bank_transfer.starting": "안내를 만드는 중…",
    "bank_transfer.start": "입금 안내 받기",
    "bank_transfer.started": "입금 안내를 받았습니다. 기한 안에 입금해 주세요.",
    "bank_transfer.waiting_vbank": "가상계좌 입금 대기 중",
    "bank_transfer.waiting": "입금 대기 중",
    "bank_transfer.bank": "은행",
    "bank_transfer.account": "계좌",
    "bank_transfer.holder": "예금주",
    "bank_transfer.amount": "입금액",
    "bank_transfer.deadline": "기한",
    "bank_transfer.hint_portone": "입금하면 포트원이 자동으로 확인해 결제 완료로 바뀝니다. 기한이 지나면 계좌가 닫히고 주문이 취소됩니다.",
    "bank_transfer.hint": "입금이 확인되면 결제 완료로 바뀝니다(영업시간 내 처리). 기한이 지나면 주문이 자동으로 취소됩니다.",
    "bank_transfer.cancel": "입금 전 주문 취소",
    "bank_transfer.canceled": "주문이 취소되었습니다.",
    "bank_transfer.error.load": "입금 안내를 불러오지 못했습니다.",
    "bank_transfer.error.depositor_required": "입금자명을 입력해 주세요.",
    "bank_transfer.error.start": "입금 안내를 만들지 못했습니다.",
    "bank_transfer.error.cancel": "취소하지 못했습니다.",

    // ── 주문 상세(pages/order) ──────────────────────────────────────────
    // [JA] ── 注文詳細(pages/order) ──
    "order.detail.title": "주문 상세",
    "order.detail.processing": "처리 중…",
    "order.detail.back": "돌아가기",
    "order.customer.title": "주문자 정보",
    "order.customer.shipping_address": "배송지",
    "order.customer.billing_address": "청구지",

    // ── 결제 전 재고 예약(order/StockHoldNotice) ─────────────────────────
    // [JA] ── 決済前の在庫予約(order/StockHoldNotice) ──
    "stock_hold.before": "주문하신 상품의 재고를",
    "stock_hold.after": "까지 잡아 두었습니다. 이 시간 안에 결제해 주세요.",
    "stock_hold.expired": "재고 보관 시간({{time}})이 지났습니다. 지금 결제할 수는 있지만 재고가 보장되지 않습니다 — 결제 뒤 재고가 모자라면 모자란 수량만큼 환불됩니다.",

    // ── Stripe 복귀(order/StripeReturn) ─────────────────────────────────
    // [JA] ── Stripe 復帰(order/StripeReturn) ──
    "stripe_return.canceled": "결제를 취소했습니다. 다시 시도할 수 있습니다.",
    "stripe_return.confirming": "결제를 확인하는 중입니다…",
    "stripe_return.confirmed": "결제가 확인됐습니다.",

    // ── 구매 확정(order/ConfirmPurchaseButton) ───────────────────────────
    // [JA] ── 購入確定(order/ConfirmPurchaseButton) ──
    "purchase_confirm.completed": "구매가 확정된 주문입니다.",
    "purchase_confirm.completed_at": "확정 시각: {{time}}",
    "purchase_confirm.auto": "배송 완료 후 확정 기한이 지나 자동으로 확정되었습니다.",
    "purchase_confirm.question": "상품을 잘 받으셨나요? 구매를 확정하면 주문이 마무리됩니다.",
    "purchase_confirm.hint": "확정하지 않아도 배송 완료 후 일정 기간이 지나면 자동으로 확정됩니다. 문제가 있으면 확정 대신 고객센터로 문의해 주세요.",
    "purchase_confirm.button": "구매 확정",
    "purchase_confirm.ask": "구매를 확정할까요?",
    "purchase_confirm.irreversible": "확정 후에는 되돌릴 수 없습니다.",
    "purchase_confirm.confirm": "확정",
    "purchase_confirm.done": "구매가 확정되었습니다.",
    "purchase_confirm.failed": "구매 확정을 처리하지 못했습니다.",

    // ── 환불(order/RefundButton · ItemQtyPicker) ─────────────────────────
    // [JA] ── 返金(order/RefundButton · ItemQtyPicker) ──
    "refund.done": "환불이 완료된 주문입니다.",
    "refund.reference": "환불 참조: {{id}}",
    "refund.awaiting_return": "반품 접수 중 — 상품이 도착하면 처리가 마무리됩니다.",
    "refund.return_received": "반품 입고 완료",
    "refund.delivered_hint": "배송이 완료된 주문의 환불은 반품 절차로 진행됩니다. 고객센터로 문의해 주세요.",
    "refund.shipped_hint": "배송이 시작된 주문은 여기서 환불할 수 없습니다. 고객센터로 문의해 주세요.",
    "refund.cash_hint": "무통장입금 주문의 환불은 환불 계좌를 확인한 뒤 처리됩니다. 고객센터로 문의해 주세요.",
    "refund.partial_so_far": "지금까지 환불 {{amount}} — 남은 품목만 더 환불할 수 있습니다.",
    "refund.request_rest": "나머지 환불 요청",
    "refund.request": "주문 취소 · 환불 요청",
    "refund.confirm_before": "결제하신",
    "refund.confirm_after": "중 고른 수량만큼 결제 수단으로 돌려드립니다. 전부 고르면 전액입니다.",
    "refund.qty_label": "환불 수량",
    "refund.partial_hint": "일부만 환불하면 금액은 할인을 나눠 뺀 단가로 정해지고 배송비는 돌려드리지 않습니다.",
    "refund.reason_placeholder": "사유 (선택)",
    "refund.reason_label": "환불 사유",
    "refund.confirm": "환불 확정",
    "refund.success": "환불이 처리되었습니다.",
    "refund.reauth.reason": "관리자 계정이라 환불 전에 다시 로그인해야 합니다. 로그인한 뒤 10분 안에 처리해 주세요.",
    "refund.reauth.action": "로그아웃하고 다시 로그인",
    "refund.error.no_qty": "환불할 수량을 골라 주세요.",
    "refund.error.failed": "환불을 처리하지 못했습니다.",
    "refund.qty_remaining": "(남은 {{count}})",

    // ── 배송 추적(delivery/DeliveryTracker) ──────────────────────────────
    // [JA] ── 配送追跡(delivery/DeliveryTracker) ──
    "delivery.stage.ordered": "주문 완료",
    "delivery.stage.shipped": "발송",
    "delivery.stage.in_transit": "배송 중",
    "delivery.stage.international": "국제 운송",
    "delivery.stage.customs": "통관",
    "delivery.stage.delivered": "배달 완료",
    "delivery.loading": "배송 정보를 불러오는 중…",
    "delivery.pending": "배송 준비 중입니다. 발송되면 송장번호가 등록됩니다.",
    "delivery.reordered": "취소하신 주문 #{{id}} 의 재주문입니다.",
    "delivery.cancel": "배송 취소",
    "delivery.headline.cancelled": "배송이 취소되었습니다",
    "delivery.headline.problem": "배송에 문제가 발생했습니다",
    "delivery.headline.contact": "고객센터에 문의해 주세요.",
    "delivery.headline.delivered": "배달이 완료되었습니다",
    "delivery.headline.today": "오늘 도착 예정입니다",
    "delivery.headline.customs_hold": "통관이 진행 중입니다",
    "delivery.headline.customs_hint": "추가 서류나 관세 납부가 필요할 수 있습니다.",
    "delivery.headline.preparing": "배송 준비 중",
    "delivery.headline.shipped": "발송되었습니다",
    "delivery.headline.in_transit": "배송 중입니다",
    "delivery.headline.customs": "통관 진행 중입니다",
    "delivery.estimated": "{{month}}월 {{day}}일 ({{weekday}}) 도착 예정",
    "delivery.progress_label": "배송 진행 상황",
    "delivery.package": "패키지 {{seq}}/{{total}}",
    "delivery.info": "배송 정보",
    "delivery.details": "배송 상세 보기",
    "delivery.carrier_lookup": "택배사에서 조회",
    "delivery.address": "배송지",
    "delivery.change": "변경",
    "delivery.cannot_change": "발송 후에는 변경할 수 없습니다",
    "delivery.memo": "요청사항: {{memo}}",
};

export default order;
