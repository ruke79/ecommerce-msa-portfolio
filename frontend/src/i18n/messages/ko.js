/**
 * 한국어 문구 — <b>기준 언어</b>.
 *
 * <p>새 문구는 언제나 여기에 먼저 넣는다. {@code ja.js} 에 없는 키는 이 값으로 떨어지므로
 * (fallback), 번역이 늦어도 화면이 비지 않는다. 반대로 여기 없는 키는 어느 언어에도 없다.
 *
 * <p>키는 <b>화면·기능</b>으로 묶는다({@code auth.*}, {@code common.*}). 문구 자체를 키로
 * 쓰지 않는 이유: 한국어 문구를 다듬을 때마다 모든 언어 파일의 키가 깨진다.
 *
 * <p>[JA] 韓国語文言 — <b>基準言語</b>。
 * 新しい文言は常にここに先に入れる。{@code ja.js} に無いキーはこの値にフォールバックするので
 * (fallback)、翻訳が遅れても画面が空にならない。逆にここに無いキーはどの言語にも無い。
 * キーは <b>画面・機能</b>でまとめる({@code auth.*}, {@code common.*})。文言自体をキーに
 * しない理由: 韓国語の文言を整えるたびに全言語ファイルのキーが壊れる。
 */
import shell from "./areas/shell.ko";
import shop from "./areas/shop.ko";
import order from "./areas/order.ko";
import user from "./areas/user.ko";
import admin1 from "./areas/admin1.ko";
import admin2 from "./areas/admin2.ko";

const ko = {
    // ── 채팅 시스템 문구(util/chatNotice) ─────────────────────────────────
    // [JA] ── チャットのシステム文言(util/chatNotice) ──
    "chat.notice.entered": "{{name}} 님이 입장했습니다.",
    "chat.notice.left": "{{name}} 님이 나갔습니다.",
    "chat.notice.agent_joined": "상담원 {{name}} 님이 연결되었습니다.",
    "chat.notice.closed_by_customer": "고객님이 상담을 종료했습니다.",
    "chat.notice.closed_by_agent": "상담원이 상담을 종료했습니다.",
    "chat.notice.released": "상담원이 바뀝니다. 잠시만 기다려 주세요.",
    "chat.name.support_team": "고객지원팀",
    "chat.name.withdrawn": "탈퇴한 사용자",
    "chat.name.member": "회원",
    "chat.name.member_n": "회원 {{id}}",

    // ── 상태 코드 이름표(util/statusLabel) ───────────────────────────────
    // [JA] ── 状態コードのラベル(util/statusLabel) ──
    "status.order.NOT_PROCESSED": "결제 대기",
    "status.order.PAID": "결제 완료",
    "status.order.UNPAID": "입금 대기",
    "status.order.PROCESSING": "상품 준비 중",
    "status.order.DISPATCHED": "발송 완료",
    "status.order.DELIVERED": "배달 완료",
    "status.order.CANCELED": "주문 취소",
    "status.order.COMPLETED": "구매 확정",
    "status.order.REFUNDED": "환불 완료",
    "status.delivery.PENDING": "접수 대기",
    "status.delivery.INFO_RECEIVED": "송장 등록",
    "status.delivery.PICKED_UP": "집하",
    "status.delivery.IN_TRANSIT": "배송 중",
    "status.delivery.CUSTOMS_HOLD": "통관 보류",
    "status.delivery.CUSTOMS_CLEARED": "통관 완료",
    "status.delivery.OUT_FOR_DELIVERY": "배달 출발",
    "status.delivery.ATTEMPT_FAILED": "배달 실패",
    "status.delivery.DELIVERED": "배달 완료",
    "status.delivery.EXCEPTION": "배송 이상",
    "status.delivery.RETURNED": "반송",
    "status.delivery.CANCELLED": "배송 취소",
    "status.batch.COMPLETED": "완료",
    "status.batch.STARTING": "시작 중",
    "status.batch.STARTED": "진행 중",
    "status.batch.STOPPING": "중지 중",
    "status.batch.STOPPED": "중지됨",
    "status.batch.FAILED": "실패",
    "status.batch.ABANDONED": "포기됨",
    "status.batch.UNKNOWN": "알 수 없음",

    // ── 공통 ────────────────────────────────────────────────────────────
    // [JA] ── 共通 ──
    "common.cancel": "취소",
    "common.save": "저장",
    "common.email": "이메일",
    "common.password": "비밀번호",
    "common.back_to_signin": "로그인 화면으로 돌아가기",
    "common.sending": "보내는 중…",

    // ── 언어 전환 ───────────────────────────────────────────────────────
    // [JA] ── 言語切り替え ──
    "lang.label": "언어",
    "lang.ko": "한국어",
    "lang.ja": "日本語",

    // ── 로그인 ──────────────────────────────────────────────────────────
    // [JA] ── ログイン ──
    "auth.signin.title": "로그인",
    "auth.signin.submit": "로그인",
    "auth.signin.need_help": "도움이 필요하신가요?",
    "auth.signin.forgot_password": "비밀번호를 잊으셨나요?",
    "auth.signin.no_verification_mail": "가입 확인 메일을 못 받으셨나요?",
    "auth.signin.verified": "메일 인증이 완료되었습니다. 로그인해 주세요.",

    // 로그인 성공 뒤 서버가 코드로 알려 주는 결과. 서버는 표시 언어를 모르므로
    // 문구는 여기서 고른다(LoginResponse 주석).
    // [JA] ログイン成功後にサーバーがコードで知らせる結果。サーバーは表示言語を知らないので
    //      文言はここで選ぶ(LoginResponse のコメント)。
    "auth.signin.result.login_success": "로그인되었습니다.",
    "auth.signin.result.demo": "데모 계정으로 로그인했습니다.",
    "auth.signin.password_breached": "이 비밀번호는 다른 사이트에서 유출된 비밀번호 목록에 있습니다. 내 정보 › 보안에서 비밀번호를 바꿔 주세요.",
    "auth.signin.result.multi_login":
        "다른 기기에서 로그인되어 있어 이전 접속을 종료했습니다.",

    // ── 가입 ────────────────────────────────────────────────────────────
    // [JA] ── 登録 ──
    "auth.register.title": "회원가입",

    // ── 확인 메일 재발송 ────────────────────────────────────────────────
    // [JA] ── 確認メール再送 ──
    "auth.resend.email_label": "가입에 사용한 이메일",
    "auth.resend.submit": "재발송",
    "auth.resend.sent": "확인 메일을 다시 보냈습니다. 메일함(스팸함 포함)을 확인해 주세요.",
    "auth.resend.rate_limited": "요청이 너무 잦습니다. 잠시 후 다시 시도해 주세요.",
    "auth.resend.failed": "요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.",

    // ── 가입 확인 실패 ──────────────────────────────────────────────────
    // [JA] ── 登録確認の失敗 ──
    "auth.verify_failed.expired.title": "링크의 유효기간이 지났습니다",
    "auth.verify_failed.expired.detail":
        "가입 확인 링크는 24시간 동안만 쓸 수 있습니다. 아래에서 새 링크를 받아 주세요.",
    "auth.verify_failed.invalid.title": "링크를 확인할 수 없습니다",
    "auth.verify_failed.invalid.detail":
        "주소가 잘못 전달됐거나 이미 사용된 링크일 수 있습니다. 새 링크를 받아 다시 시도해 주세요.",
    "auth.verify_failed.fallback.title": "메일 인증을 완료하지 못했습니다",
    "auth.verify_failed.fallback.detail": "아래에서 확인 메일을 다시 받아 주세요.",
    "auth.verify_failed.doc_title": "메일 인증",

    // ── 비밀번호 재설정 ─────────────────────────────────────────────────
    // [JA] ── パスワード再設定 ──
    "auth.reset.doc_title": "비밀번호 재설정",
    "auth.reset.title": "새 비밀번호 설정",
    "auth.reset.new_password": "새 비밀번호",
    "auth.reset.confirm_password": "새 비밀번호 확인",
    "auth.reset.submit": "비밀번호 변경",
    "auth.reset.submitting": "변경하는 중…",
    "auth.reset.too_short": "비밀번호는 {{min}}자 이상이어야 합니다.",
    "auth.reset.mismatch": "두 비밀번호가 일치하지 않습니다.",
    "auth.reset.no_token": "링크가 올바르지 않습니다. 비밀번호 찾기를 다시 요청해 주세요.",
    "auth.reset.go_forgot": "비밀번호 찾기로 이동",
    "auth.reset.done": "비밀번호가 변경되었습니다.",
    "auth.reset.failed":
        "비밀번호를 변경하지 못했습니다. 비밀번호 찾기를 다시 요청해 주세요.",

    // ── 상품 목록 ───────────────────────────────────────────────────────
    // [JA] ── 商品一覧 ──
    "browse.home": "홈",
    "browse.title": "상품 찾기",
    "browse.sort_by": "정렬",
    "browse.price": "가격",
    "browse.price.min": "최소",
    "browse.price.max": "최대",
    "browse.filter.free_shipping": "무료 배송",
    "browse.filter.rating_and_up": "이상",
    "browse.price_range.under": "{{max}}$ 이하 상품 보기",
    "browse.price_range.between": "{{min}}$ ~ {{max}}$ 상품 보기",
    "browse.price_range.over": "{{min}}$ 이상 상품 보기",
    "browse.understood.title": "다음 조건으로 찾았어요",
    "browse.understood.exact": "검색어 그대로 찾기",
    "browse.understood.more": "외 {{count}}종",
    "browse.understood.price_under": "{{max}}$ 이하",
    "browse.understood.price_over": "{{min}}$ 이상",
    "browse.understood.price_between": "{{min}}$ ~ {{max}}$",
    "browse.understood.color.red": "빨강",
    "browse.understood.color.blue": "파랑",
    "browse.understood.color.green": "초록",
    "browse.understood.color.yellow": "노랑",
    "browse.understood.color.orange": "주황",
    "browse.understood.color.purple": "보라",
    "browse.understood.color.pink": "분홍",
    "browse.understood.color.brown": "갈색",
    "browse.understood.color.black": "검정",
    "browse.understood.color.white": "흰색",
    "browse.understood.color.gray": "회색",

    // 정렬 옵션. value 는 서버로 가는 값이라 번역하지 않는다 — 이름만 번역한다.
    // [JA] 並べ替えオプション。value はサーバーへ行く値なので翻訳しない — 名前だけ翻訳する。
    "browse.sort.recommend": "추천순",
    "browse.sort.popular": "인기순",
    "browse.sort.newest": "신상품순",
    "browse.sort.topSelling": "판매량순",
    "browse.sort.topReviewed": "리뷰 많은순",
    "browse.sort.priceLowToHight": "낮은 가격순",
    "browse.sort.priceHighToLow": "높은 가격순",

    // ── 상품 상세 ───────────────────────────────────────────────────────
    // [JA] ── 商品詳細 ──
    "product.breadcrumb_label": "현재 위치",
    "product.reviews": "리뷰 {{count}}개",
    "product.select_size": "사이즈를 선택하세요",
    "product.select_color": "색상을 선택하세요",
    "product.stock_left": "재고 {{count}}개",
    "product.on_hold": "다른 고객이 결제 중인 재고입니다. 결제되지 않으면 곧 다시 구매할 수 있어요.",
    "account.hello": "안녕하세요, {{name}}님",
    "account.hello_guest": "안녕하세요, 로그인해 주세요",
    "account.title": "계정 및 목록",
    "account.signed_in_as": "로그인한 계정",
    "account.profile": "내 계정",
    "account.signout": "로그아웃",
    "account.signing_out": "로그아웃 중…",
    "account.signin": "로그인",
    "account.new_customer": "처음 오셨나요?",
    "account.register": "회원가입",
    "account.menu.shopping": "쇼핑",
    "account.menu.account": "내 정보",
    "account.menu.events": "이벤트",
    "account.menu.notices": "공지사항",
    "account.cart": "장바구니",
    "account.orders_top": "반품·교환",
    "account.orders_bottom": "주문 내역",
    "card.stock.sold_out": "품절",
    "card.stock.on_hold": "결제 진행 중",
    "card.stock.low": "{{count}}개 남음",
    "cart.stock.discontinued": "판매가 종료된 상품입니다. 장바구니에서 빼 주세요.",
    "cart.stock.sold_out": "품절되었습니다.",
    "cart.stock.on_hold": "다른 고객이 결제 중인 재고입니다. 잠시 뒤 다시 확인해 주세요.",
    "cart.stock.short": "남은 수량이 {{count}}개입니다. 수량을 줄여 주세요.",
    "cart.stock.blocked": "지금 재고로 주문할 수 없는 상품이 있습니다: {{names}}. 수량을 고치거나 선택을 해제해 주세요.",
    "product.add_to_cart": "장바구니에 담기",
    "product.loading": "처리 중…",
    "product.wishlist": "위시리스트",
    "product.details": "상세 정보",
    "product.questions": "문의",
    "product.not_found": "상품 정보를 찾을 수 없습니다.",
    "product.sku": "상품 번호 {{sku}}",

    // 담기 실패 사유 — 사용자가 다음에 무엇을 할지 알 수 있어야 한다.
    // [JA] カート追加失敗の理由 — ユーザーが次に何をすべきか分からなければならない。
    "product.error.select_size": "사이즈를 먼저 선택해 주세요.",
    "product.error.out_of_stock": "품절된 상품입니다.",
    "product.restock.subscribe": "재입고 알림 받기",
    "product.restock.subscribed": "재입고 알림 신청됨 · 취소",
    "product.restock.hint": "선택한 옵션은 품절입니다. 다시 입고되면 알림으로 알려 드립니다.",
    "product.restock.login": "로그인하면 재입고 알림을 받을 수 있습니다.",
    "product.restock.error": "재입고 알림을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.",
    "product.error.too_many": "재고보다 많은 수량입니다. 수량을 줄여 주세요.",
    "product.wishlist.added": "위시리스트에 담았습니다.",
    "product.wishlist.failed": "위시리스트에 담지 못했습니다.",

    // ── 배송·재고 안내 ──────────────────────────────────────────────────
    // [JA] ── 配送・在庫案内 ──
    "shipping.free": "무료 배송",
    "shipping.fee": "배송비 {{amount}}",
    "shipping.no_import_fees": "별도의 수입 수수료가 없습니다",
    "shipping.in_stock": "재고 있음",
    "shipping.sold_out": "품절",
    "shipping.secure": "안전한 결제",
    "shipping.ships_from": "판매·발송",
    "shipping.returns": "반품",
    "shipping.returns_policy": "수령 후 30일 이내 반품·환불·교환 가능",


    // ── 장바구니 ────────────────────────────────────────────────────────
    // [JA] ── カート ──
    "cart.empty.title": "장바구니가 비어 있습니다",
    "cart.empty.shop_now": "쇼핑하러 가기",
    "cart.empty.signin": "로그인 / 회원가입",
    "cart.item_summary": "선택한 상품 ({{count}})",
    "cart.select_items": "전체 선택",
    "cart.summary.title": "주문 요약",
    "cart.summary.subtotal": "상품 금액",
    "cart.summary.shipping": "배송비",
    "cart.summary.total": "합계",
    "cart.summary.continue": "주문서로 이동",
    "cart.payment_methods": "결제 수단",
    "cart.buyer_protection": "구매자 보호",
    "cart.buyer_protection.detail":
        "상품이 설명과 다르거나 배송되지 않으면 전액 환불해 드립니다.",

    // ── 주문서(체크아웃) ────────────────────────────────────────────────
    // [JA] ── 注文書(チェックアウト) ──
    "checkout.summary.title": "주문 요약",
    "checkout.merchandise": "상품 금액",
    "checkout.coupon.new_price": "할인 후 금액",
    "checkout.coupon.scoped": "대상 상품 {{count}}건 {{subtotal}} 에 적용 — {{amount}} 할인",
    "checkout.coupon.amount": "{{amount}} 할인",
    "checkout.shipping": "배송비",
    "checkout.total": "합계",
    "checkout.place_order": "주문하기",
    "checkout.placing": "주문 처리 중…",
    "checkout.loading": "불러오는 중…",
    "checkout.coupon.applying": "쿠폰 적용 중…",
    "checkout.coupon.applied": "쿠폰 적용",
    "checkout.error.no_payment": "결제 수단을 선택해 주세요.",
    "checkout.error.no_address": "배송지를 선택해 주세요.",

    // ── 주문 상세 ───────────────────────────────────────────────────────
    // [JA] ── 注文詳細 ──
    "order.breadcrumb.orders": "주문 내역",
    "order.payment_status": "결제 상태",
    "order.status": "주문 상태",
    "order.total.subtotal": "상품 금액",
    "order.total.coupon": "쿠폰 적용",
    "order.total.tax": "세금",
    "order.total.included": "포함",
    "order.total.to_pay": "결제 금액",
    "order.total.refunded": "환불",
    "order.progress.title": "주문 진행",
    "order.progress.payment": "결제",
    "order.progress.confirmed": "주문 확정",
    "order.progress.preparing": "상품 준비",
    "order.progress.shipping": "발송 완료",
    "order.progress.delivered": "배송 완료",
    "order.progress.settling": "결제가 확인됐습니다. 주문을 확정하는 중입니다…",
    "order.progress.settle_timeout": "결제는 확인됐지만 주문 확정이 늦어지고 있습니다. 잠시 후 새로고침해 주세요. 결제가 두 번 되지는 않습니다.",
    "order.progress.awaiting_payment": "결제를 기다리고 있습니다.",
    "order.progress.awaiting_deposit": "입금을 기다리고 있습니다.",
    "order.progress.preparing_hint": "주문이 확정됐습니다. 상품을 준비하고 있습니다.",
    "order.progress.completed_hint": "구매가 확정된 주문입니다. 이용해 주셔서 감사합니다.",
    "order.timeline.title": "진행 기록",
    "order.timeline.stale": "최근 변경이 아직 반영되지 않았을 수 있습니다.",
    "order.timeline.source.created": "주문 생성",
    "order.timeline.source.payment-saga": "결제 확인",
    "order.timeline.source.delivery": "배송",
    "order.timeline.source.delivery-cancelled": "배송 취소",
    "order.timeline.source.customer": "고객 요청",
    "order.timeline.source.admin": "관리자",
    "order.timeline.source.bank-transfer": "무통장입금",
    "order.timeline.source.virtual-account": "가상계좌",
    "order.timeline.source.deposit-expired": "입금 기한 만료",
    "order.timeline.source.auto-confirm": "자동 확정",
    "order.progress.canceled": "취소된 주문입니다.",
    "order.progress.refunded": "환불된 주문입니다.",


    // ── 프로필 ──────────────────────────────────────────────────────────
    // [JA] ── プロフィール ──
    "profile.title": "내 프로필",
    "profile.name": "이름",
    "profile.name_placeholder": "표시할 이름",
    "profile.email_fixed": "이메일은 계정 식별자라 변경할 수 없습니다.",
    "profile.change_photo": "사진 변경",
    "profile.uploading": "올리는 중…",
    "profile.remove_photo": "사진 삭제",
    "profile.photo_hint": "PNG · JPG · GIF · WEBP, 5MB 이하",
    "profile.saving": "저장 중…",
    "profile.saved": "저장되었습니다.",
    "profile.retry": "다시 시도",
    "profile.loading": "불러오는 중…",
    "profile.error.load": "프로필을 불러오지 못했습니다.",
    "profile.error.save": "저장하지 못했습니다.",
    "profile.error.upload": "이미지를 올리지 못했습니다.",
    "profile.error.remove": "이미지를 지우지 못했습니다.",
    "profile.signup_method": "가입 방식",
    "profile.signup_method.email": "이메일",
    "profile.two_factor": "2단계 인증",
    "profile.two_factor.on": "사용 중",
    "profile.two_factor.off": "사용 안 함",
    "profile.joined_at": "가입일",

    // 사이드바. link/filter 값은 URL 을 만들므로 번역하지 않는다 — 아래 주석 참조.
    // [JA] サイドバー。link/filter の値は URL を作るので翻訳しない — 下のコメント参照。
    "profile.menu.account": "내 계정",
    "profile.menu.my_profile": "내 프로필",
    "profile.menu.addresses": "배송지",
    "profile.menu.payment": "결제 수단",
    "profile.menu.security": "계정 보안",
    "profile.menu.orders": "주문 내역",
    "profile.menu.orders.all": "전체 주문",
    "profile.menu.orders.paid": "결제 완료",
    "profile.menu.orders.unpaid": "미결제",
    "profile.menu.orders.processing": "처리 중",
    "profile.menu.orders.unprocessed": "접수됨",
    "profile.menu.orders.dispatched": "배송 중",
    "profile.menu.orders.delivered": "배송 완료",
    "profile.menu.orders.completed": "구매 확정",
    "profile.menu.orders.cancelled": "취소됨",

    // ── 프로필 하위 화면 ────────────────────────────────────────────────
    // [JA] ── プロフィールのサブ画面 ──
    "profile.addresses.title": "배송지 관리",
    "profile.orders.title": "주문 내역",
    "profile.payment.title": "결제 수단",
    "profile.security.title": "계정 보안",
    "profile.security.current_password": "현재 비밀번호",
    "profile.security.new_password": "새 비밀번호",
    "profile.security.confirm_password": "새 비밀번호 확인",
    "profile.security.error.current_required": "현재 비밀번호를 입력해 주세요.",
    "profile.security.error.new_required": "새 비밀번호를 입력해 주세요.",
    "profile.security.error.mismatch": "비밀번호가 일치하지 않습니다.",
    "profile.security.error.failed": "비밀번호를 변경하지 못했습니다.",


    // ── 고객센터 채팅(docs/58) ────────────────────────────────────────────
    // [JA] ── カスタマーセンターチャット(docs/58) ──
    "support.title": "1:1 고객 상담",
    "support.team": "고객지원팀",
    "support.intro": "주문·배송·환불 등 궁금한 점을 고객지원팀에 바로 물어보세요.",
    "support.start": "상담 시작하기",
    "support.new": "새로 문의하기",
    "support.close": "상담 종료",
    "support.close_confirm": "상담을 종료할까요?",
    "support.status.WAITING": "상담원 연결 대기 중",
    "support.status.ACTIVE": "상담 중",
    "support.status.CLOSED": "종료된 상담",
    "support.agent": "상담원 {{name}}",
    "support.waiting_hint": "곧 상담원이 연결됩니다. 먼저 문의 내용을 남겨 주세요.",
    "support.closed_hint": "상담이 종료되었습니다. 더 궁금한 점이 있으면 새로 문의해 주세요.",
    "support.placeholder": "메시지를 입력하세요",
    "support.send": "보내기",
    "support.load_more": "이전 대화 더 보기",
    "support.empty": "아직 대화가 없습니다.",
    "support.connecting": "채팅 서버에 연결하는 중…",
    "support.error": "상담을 불러오지 못했습니다. 잠시 뒤 다시 시도해 주세요.",
    "support.desk.title": "상담 데스크",
    "support.desk.view.WAITING": "대기",
    "support.desk.view.MINE": "내 담당",
    "support.desk.view.ACTIVE": "전체 상담 중",
    "support.desk.view.CLOSED": "종료",
    "support.desk.claim": "상담 맡기",
    "support.desk.awaiting_reply": "답변 필요",
    "support.desk.empty": "해당하는 상담이 없습니다.",
    "support.desk.select": "왼쪽 목록에서 상담을 고르세요.",
    "support.desk.readonly": "맡은 상담원만 답할 수 있습니다.",
    "support.desk.customer": "고객 {{name}}",
    "support.desk.new_thread": "새 문의가 도착했습니다.",
    "support.desk.new_message": "{{name}} 님의 새 메시지",
    "support.desk.enable_notifications": "브라우저 알림 켜기",
    "support.today": "오늘",
    "support.new_messages": "새 메시지 {{n}}",
    "support.enter_hint": "Enter 보내기 · Shift+Enter 줄바꿈",
    "support.loading": "불러오는 중",
    "support.connected": "실시간 연결됨",
    "support.queue": "대기 순번 {{n}}번째",
    "support.empty_customer": "문의 내용을 먼저 남겨 주시면 상담원이 확인하고 답변드립니다.",
    "support.start_title": "무엇을 도와드릴까요?",
    "support.start_desc": "문의 유형을 고르면 담당 상담원이 더 빨리 확인할 수 있습니다.",
    "support.topic.pick": "문의 유형",
    "support.topic.all": "전체 유형",
    "support.topic.filter": "문의 유형으로 거르기",
    "support.topic.ORDER": "주문",
    "support.topic.DELIVERY": "배송",
    "support.topic.PAYMENT": "결제·환불",
    "support.topic.PRODUCT": "상품",
    "support.topic.ACCOUNT": "회원·계정",
    "support.topic.OTHER": "기타",
    "support.rating.question": "상담은 만족스러우셨나요?",
    "support.rating.stars": "별 {{n}}개",
    "support.rating.comment": "한 줄 의견을 남겨 주세요 (선택)",
    "support.rating.submit": "평가 보내기",
    "support.rating.thanks": "평가해 주셔서 감사합니다.",
    "support.history.title": "지난 상담",
    "support.history.empty": "지난 상담이 없습니다.",
    "support.history.back": "현재 상담",
    "support.history.title_of": "{{date}} 상담",
    "support.history.readonly": "지난 상담은 읽기만 할 수 있습니다.",
    "support.guide.title": "상담 안내",
    "support.guide.hours": "운영 시간: 평일 09:00–18:00 (주말·공휴일 휴무)",
    "support.guide.reply": "운영 시간 밖에 남긴 문의는 다음 영업일에 순서대로 답변드립니다.",
    "support.guide.privacy": "카드 번호·비밀번호는 채팅에 적지 마세요.",
    "support.quick.title": "빠른 답변",
    "support.quick.greet.label": "첫인사",
    "support.quick.greet.text": "안녕하세요, {{name}} 님. 고객지원팀입니다. 무엇을 도와드릴까요?",
    "support.quick.check.label": "확인 중",
    "support.quick.check.text": "확인해 보겠습니다. 잠시만 기다려 주세요.",
    "support.quick.order_no.label": "주문번호 요청",
    "support.quick.order_no.text": "정확한 확인을 위해 주문번호를 알려 주시겠어요? 마이페이지 > 주문 내역에서 확인하실 수 있습니다.",
    "support.quick.wait.label": "시간 필요",
    "support.quick.wait.text": "확인에 시간이 조금 걸리고 있습니다. 확인되는 대로 바로 안내드리겠습니다.",
    "support.quick.resolved.label": "처리 완료",
    "support.quick.resolved.text": "요청하신 내용 처리가 완료되었습니다. 더 궁금하신 점이 있으신가요?",
    "support.quick.closing.label": "마무리",
    "support.quick.closing.text": "이용해 주셔서 감사합니다. 좋은 하루 보내세요.",
    "support.desk.summary_waiting": "대기 {{n}}",
    "support.desk.summary_reply": "답변 필요 {{n}}",
    "support.desk.search": "고객·내용 검색",
    "support.desk.back": "목록으로",
    "support.desk.release": "반납",
    "support.desk.release_confirm": "이 상담을 반납하고 대기 목록으로 돌릴까요? 고객에게는 상담원이 바뀐다고 안내됩니다.",
    "support.desk.released_thread": "반납된 상담이 대기 목록으로 돌아왔습니다.",
    "support.desk.info": "상담 정보",
    "support.desk.info_empty": "상담을 고르면 정보가 보입니다.",
    "support.desk.info_close": "상담 정보 닫기",
    "support.desk.section_customer": "고객",
    "support.desk.field_name": "이름",
    "support.desk.field_past": "지난 상담",
    "support.desk.past_n": "{{n}}건",
    "support.desk.section_thread": "상담",
    "support.desk.field_topic": "유형",
    "support.desk.field_opened": "문의 시작",
    "support.desk.field_assigned": "배정",
    "support.desk.field_closed": "종료",
    "support.desk.section_rating": "고객 평가",
    "support.desk.section_note": "내부 메모",
    "support.desk.note_private": "🔒 상담원끼리만 봅니다. 고객에게는 보이지 않습니다.",
    "support.desk.note_placeholder": "다음 상담원에게 남길 내용 (확인한 주문, 안내한 내용 등)",
    "support.desk.note_updated": "{{at}} 저장",
    "support.desk.note_save": "메모 저장",
    "support.desk.note_saved": "저장했습니다.",

};

/** 합치기 전의 조각 — 같은 키가 두 조각에 있으면 안 된다(i18n.test.jsx). */
// [JA] まとめる前の断片 — 同じキーが二つの断片にあってはならない(i18n.test.jsx)。
export const PARTS = { base: ko, shell, shop, order, user, admin1, admin2 };

export default { ...ko, ...shell, ...shop, ...order, ...user, ...admin1, ...admin2 };
