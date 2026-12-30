/**
 * 일본어 문구 — 영역 "order" (docs/60 §2). 키 앞머리는 영역의 화면 이름으로 한다.
 *
 * <p>영역마다 파일을 나눈 이유: 한 파일(ko.js)에 모두 모으면 여러 사람이 동시에 고칠 때 늘 충돌한다. 합치는 곳은 ../ja.js 이고,
 * 같은 키가 두 파일에 있으면 i18n.test.jsx 가 실패한다.
 *
 * <p>배송지의 firstname 은 한국어 안내가 "성"이라 부르는 칸이다(AddShipping 주석) — 일본어도 姓 으로 맞춘다.
 * 그래야 "{firstname} {lastname}" 이 "山田 太郎" 순서로 보인다.
 *
 * <p>[JA] 日本語文言 — 領域 "order"(docs/60 §2)。キーの接頭辞は領域の画面名にする。
 * 領域ごとにファイルを分けた理由: 一ファイル(ko.js)に全部集めると複数人が同時に直すとき常に衝突する。まとめる所は ../ja.js で、
 * 同じキーが二つのファイルにあると i18n.test.jsx が失敗する。
 * 配送先の firstname は韓国語の案内が「姓」と呼ぶ欄だ(AddShipping のコメント) — 日本語も 姓 に合わせる。
 * そうすると "{firstname} {lastname}" が「山田 太郎」の順に見える。
 */
const order = {
    // ── 결제 화면(checkout) — 배송지 ─────────────────────────────────────
    // [JA] ── 決済画面(checkout) — 配送先 ──
    "checkout.address.section_title": "お届け先情報",
    "checkout.address.loading": "お届け先を読み込んでいます…",
    "checkout.address.editing": "お届け先を編集しています — {{firstname}} {{lastname}}、{{address}}",
    "checkout.address.country": "*国・地域",
    "checkout.address.first_name": "*姓",
    "checkout.address.last_name": "*名",
    "checkout.address.state": "*都道府県",
    "checkout.address.city": "*市区町村",
    "checkout.address.zip_code": "*郵便番号",
    "checkout.address.phone": "*電話番号",
    "checkout.address.address1": "*住所1",
    "checkout.address.address2": "*住所2",
    "checkout.address.select_none": "選択してください",
    "checkout.address.update": "お届け先を更新する",
    "checkout.address.save": "お届け先を保存する",
    "checkout.address.cancel": "キャンセル",
    "checkout.address.edit_aria": "お届け先を編集",
    "checkout.address.delete_aria": "お届け先を削除",
    "checkout.address.active": "選択中",
    "checkout.address.add_new": "新しいお届け先を追加",
    "checkout.address.error.firstname_required": "姓を入力してください。",
    "checkout.address.error.firstname_max": "姓は20文字以内で入力してください。",
    "checkout.address.error.lastname_required": "名を入力してください。",
    "checkout.address.error.lastname_max": "名は20文字以内で入力してください。",
    "checkout.address.error.phone_required": "電話番号を入力してください。",
    "checkout.address.error.phone_min": "電話番号は3文字以上で入力してください。",
    "checkout.address.error.phone_max": "電話番号は20文字以内で入力してください。",
    "checkout.address.error.state_required": "都道府県を入力してください。",
    "checkout.address.error.state_min": "都道府県は2文字以上で入力してください。",
    "checkout.address.error.state_max": "都道府県は60文字以内で入力してください。",
    "checkout.address.error.city_required": "市区町村を入力してください。",
    "checkout.address.error.city_min": "市区町村は2文字以上で入力してください。",
    "checkout.address.error.city_max": "市区町村は60文字以内で入力してください。",
    "checkout.address.error.zip_required": "郵便番号を入力してください。",
    "checkout.address.error.zip_min": "郵便番号は2文字以上で入力してください。",
    "checkout.address.error.zip_max": "郵便番号は30文字以内で入力してください。",
    "checkout.address.error.address1_required": "住所を入力してください。",
    "checkout.address.error.address1_min": "住所は5文字以上で入力してください。",
    "checkout.address.error.address1_max": "住所は100文字以内で入力してください。",
    "checkout.address.error.address2_min": "建物名・部屋番号は5文字以上で入力してください。",
    "checkout.address.error.address2_max": "建物名・部屋番号は100文字以内で入力してください。",
    "checkout.address.error.country_required": "国・地域を入力してください。",
    "checkout.address.error.country_min": "国・地域は2文字以上で入力してください。",
    "checkout.address.error.country_max": "国・地域は40文字以内で入力してください。",

    // ── 결제 화면 — 장바구니 요약 · 결제수단 · 쿠폰 ──────────────────────
    // [JA] ── 決済画面 — カート要約・決済手段・クーポン ──
    "checkout.cart.title": "カート",
    "checkout.cart.one_item": "1点",
    "checkout.cart.items": "{{count}}点",
    "checkout.cart.subtotal": "小計",
    "checkout.payment.title": "お支払い方法",
    "checkout.coupon.apply_failed": "クーポンを適用できませんでした。",
    "checkout.error.create_failed": "注文を作成できませんでした。もう一度お試しください。",
    "checkout.coupon_picker.empty": "ご利用いただけるクーポンはありません。",
    "checkout.coupon_picker.owned": "保有クーポン {{count}}枚",
    "checkout.coupon_picker.expired": "有効期限が切れています",
    "checkout.coupon_picker.none": "クーポンを使用しない",
    "checkout.coupon_picker.scope.category": "一部カテゴリー",
    "checkout.coupon_picker.scope.product": "一部商品",
    "checkout.coupon_picker.scope_count": "{{count}}件",
    "checkout.coupon_picker.no_limit": "期限なし",
    "checkout.coupon_picker.until": "{{date}}まで",

    // ── 결제수단(checkout/paymentMethods) — 상표(PayPal·Stripe)는 이름을 번역하지 않는다 ──
    // [JA] ── 決済手段(checkout/paymentMethods) — 商標(PayPal・Stripe)は名前を翻訳しない ──
    "payment.method.paypal.description": "PayPalアカウントがなくても、クレジットカード・デビットカードでお支払いいただけます。",
    "payment.method.stripe.description": "カード決済です。Stripeの決済ページに移動し、完了後にこちらへ戻ります。",
    "payment.method.portone.name": "クレジットカード（KG イニシス · PortOne）",
    "payment.method.portone.description": "クレジットカードでお支払いいただけます。KG イニシスの決済画面が開き、完了するとこの画面に戻ります。",
    "payment.method.credit_card.name": "クレジットカード",
    "payment.method.credit_card.description": "カード会社との直接連携にはPG契約が必要です。PortOneをご利用ください。",
    "payment.method.cash.name": "銀行振込",
    "payment.method.cash.description": "ご注文後にご案内する口座へ期限内にお振り込みいただくと、確認後にお支払いが完了します。",

    // ── 주문 상세의 결제(order/Payment) ─────────────────────────────────
    // [JA] ── 注文詳細の決済(order/Payment) ──
    "payment.title": "お支払い",
    "payment.paypal_loading": "読み込み中…",
    "payment.charge_amount": "お支払い金額",
    "payment.charge_basis": "（ご注文合計 {{total}} 基準）",
    "payment.portone.card": "クレジットカード",
    "payment.portone.vbank": "バーチャル口座（銀行振込）",
    "payment.portone.opening": "決済ウィンドウを開いています…",
    "payment.portone.issue_vbank": "バーチャル口座を発行する",
    "payment.portone.pay": "クレジットカードで支払う（KG イニシス）",
    "payment.portone.order_name": "注文 {{id}}",
    "payment.stripe.redirecting": "決済ページに移動しています…",
    "payment.stripe.pay": "カードで支払う（Stripe）",
    "payment.unavailable": "このお支払い方法はまだご利用いただけません。",
    "payment.confirm_delayed": "お支払いの確認が遅れています。しばらくしてから再読み込みしてください — お支払い済みの場合は自動的に反映されます。",
    "payment.error.record_failed": "お支払いは完了しましたが、ご注文に反映できませんでした。カスタマーセンターへお問い合わせください。",
    "payment.error.cancel_failed": "お支払いのキャンセルを処理できませんでした。",
    "payment.error.no_checkout_url": "決済ページのURLを取得できませんでした。",
    "payment.error.start_failed": "お支払いを開始できませんでした。しばらくしてからもう一度お試しください。",
    "payment.error.portone_not_configured": "PortOneが設定されていません（REACT_APP_PORTONE_STORE_ID）。",
    "payment.error.channel_key_missing": "PortOneのチャネルキー（REACT_APP_PORTONE_CHANNEL_KEY）が設定されていません。",
    "payment.error.not_completed": "お支払いが完了しませんでした。",
    "payment.portone.error.canceled": "お支払いをキャンセルしました。もう一度お支払いする場合はボタンを押してください。",
    "payment.portone.error.timeout": "お支払いの時間が過ぎました。もう一度お試しください。",
    "payment.portone.error.insufficient": "残高不足、またはカードの利用限度額を超えています。別のカードやお支払い方法をご利用ください。",
    "payment.portone.error.card": "カード情報を確認できませんでした。カード番号・有効期限・暗証番号をご確認ください。",
    "payment.portone.error.auth": "本人認証に失敗しました。もう一度お試しください。",
    "payment.portone.error.generic_code": "決済会社でお支払いを完了できませんでした。（エラーコード：{{code}}）",

    // ── 무통장입금 · 가상계좌(order/BankTransfer) ────────────────────────
    // [JA] ── 銀行振込・仮想口座(order/BankTransfer) ──
    "bank_transfer.intro": "振込名義人を入力して、お振込のご案内をお受け取りください。ご案内の口座へ期限内にお振り込みいただくと、確認後にお支払いが完了します。",
    "bank_transfer.depositor": "振込名義人",
    "bank_transfer.depositor_placeholder": "振込名義人（通帳に記載される名前）",
    "bank_transfer.starting": "ご案内を作成しています…",
    "bank_transfer.start": "お振込のご案内を受け取る",
    "bank_transfer.started": "お振込のご案内を発行しました。期限内にお振り込みください。",
    "bank_transfer.waiting_vbank": "バーチャル口座へのご入金待ち",
    "bank_transfer.waiting": "ご入金待ち",
    "bank_transfer.bank": "銀行",
    "bank_transfer.account": "口座番号",
    "bank_transfer.holder": "口座名義",
    "bank_transfer.amount": "振込金額",
    "bank_transfer.deadline": "期限",
    "bank_transfer.hint_portone": "ご入金いただくとPortOneが自動で確認し、お支払い完了になります。期限を過ぎると口座が閉じられ、ご注文はキャンセルされます。",
    "bank_transfer.hint": "ご入金が確認されるとお支払い完了になります（営業時間内に処理）。期限を過ぎるとご注文は自動的にキャンセルされます。",
    "bank_transfer.cancel": "ご入金前に注文をキャンセルする",
    "bank_transfer.canceled": "ご注文をキャンセルしました。",
    "bank_transfer.error.load": "お振込のご案内を読み込めませんでした。",
    "bank_transfer.error.depositor_required": "振込名義人を入力してください。",
    "bank_transfer.error.start": "お振込のご案内を作成できませんでした。",
    "bank_transfer.error.cancel": "キャンセルできませんでした。",

    // ── 주문 상세(pages/order) ──────────────────────────────────────────
    // [JA] ── 注文詳細(pages/order) ──
    "order.detail.title": "注文詳細",
    "order.detail.processing": "処理中…",
    "order.detail.back": "戻る",
    "order.customer.title": "ご注文者",
    "order.customer.shipping_address": "お届け先住所",
    "order.customer.billing_address": "請求先住所",

    // ── 결제 전 재고 예약(order/StockHoldNotice) ─────────────────────────
    // [JA] ── 決済前の在庫予約(order/StockHoldNotice) ──
    "stock_hold.before": "ご注文商品の在庫を",
    "stock_hold.after": "まで確保しています。この時間内にお支払いください。",
    "stock_hold.expired": "在庫の確保期限（{{time}}）を過ぎました。お支払いは可能ですが、在庫は保証されません — お支払い後に在庫が不足した場合は、不足分を返金いたします。",

    // ── Stripe 복귀(order/StripeReturn) ─────────────────────────────────
    // [JA] ── Stripe 復帰(order/StripeReturn) ──
    "stripe_return.canceled": "お支払いをキャンセルしました。もう一度お試しいただけます。",
    "stripe_return.confirming": "お支払いを確認しています…",
    "stripe_return.confirmed": "お支払いを確認しました。",

    // ── 구매 확정(order/ConfirmPurchaseButton) ───────────────────────────
    // [JA] ── 購入確定(order/ConfirmPurchaseButton) ──
    "purchase_confirm.completed": "購入が確定した注文です。",
    "purchase_confirm.completed_at": "確定日時：{{time}}",
    "purchase_confirm.auto": "配送完了後、確定期限を過ぎたため自動的に確定されました。",
    "purchase_confirm.question": "商品は無事に届きましたか？購入を確定するとご注文が完了します。",
    "purchase_confirm.hint": "確定しなくても、配送完了から一定期間が過ぎると自動的に確定されます。問題がある場合は、確定せずにカスタマーセンターへお問い合わせください。",
    "purchase_confirm.button": "購入を確定する",
    "purchase_confirm.ask": "購入を確定しますか？",
    "purchase_confirm.irreversible": "確定後は取り消せません。",
    "purchase_confirm.confirm": "確定する",
    "purchase_confirm.done": "購入を確定しました。",
    "purchase_confirm.failed": "購入の確定を処理できませんでした。",

    // ── 환불(order/RefundButton · ItemQtyPicker) ─────────────────────────
    // [JA] ── 返金(order/RefundButton · ItemQtyPicker) ──
    "refund.done": "返金が完了した注文です。",
    "refund.reference": "返金参照番号：{{id}}",
    "refund.awaiting_return": "返品受付中 — 商品が到着しだい処理が完了します。",
    "refund.return_received": "返品の受け取りが完了しました",
    "refund.delivered_hint": "配送が完了した注文の返金は、返品手続きにて承ります。カスタマーセンターへお問い合わせください。",
    "refund.shipped_hint": "発送済みの注文はこちらから返金できません。カスタマーセンターへお問い合わせください。",
    "refund.cash_hint": "銀行振込のご注文の返金は、返金先口座を確認したうえで処理いたします。カスタマーセンターへお問い合わせください。",
    "refund.partial_so_far": "これまでの返金額 {{amount}} — 残りの商品のみ追加で返金できます。",
    "refund.request_rest": "残りの返金を申請する",
    "refund.request": "注文キャンセル・返金を申請する",
    "refund.confirm_before": "お支払い金額",
    "refund.confirm_after": "のうち、選択した数量分をお支払い方法へ返金いたします。すべて選択すると全額返金となります。",
    "refund.qty_label": "返金数量",
    "refund.partial_hint": "一部のみ返金する場合、金額は割引を按分した単価で計算され、送料は返金されません。",
    "refund.reason_placeholder": "理由（任意）",
    "refund.reason_label": "返金理由",
    "refund.confirm": "返金を確定する",
    "refund.success": "返金を処理しました。",
    "refund.reauth.reason": "管理者アカウントのため、返金の前に再度ログインが必要です。ログイン後 10 分以内に処理してください。",
    "refund.reauth.action": "ログアウトして再度ログイン",
    "refund.error.no_qty": "返金する数量を選択してください。",
    "refund.error.failed": "返金を処理できませんでした。",
    "refund.qty_remaining": "（残り {{count}}）",

    // ── 배송 추적(delivery/DeliveryTracker) ──────────────────────────────
    // [JA] ── 配送追跡(delivery/DeliveryTracker) ──
    "delivery.stage.ordered": "注文完了",
    "delivery.stage.shipped": "発送",
    "delivery.stage.in_transit": "配送中",
    "delivery.stage.international": "国際輸送",
    "delivery.stage.customs": "通関",
    "delivery.stage.delivered": "お届け完了",
    "delivery.loading": "配送情報を読み込んでいます…",
    "delivery.pending": "発送準備中です。発送されると送り状番号が登録されます。",
    "delivery.reordered": "キャンセルされたご注文 #{{id}} の再注文です。",
    "delivery.cancel": "配送をキャンセルする",
    "delivery.headline.cancelled": "配送がキャンセルされました",
    "delivery.headline.problem": "配送に問題が発生しました",
    "delivery.headline.contact": "カスタマーセンターへお問い合わせください。",
    "delivery.headline.delivered": "お届けが完了しました",
    "delivery.headline.today": "本日お届け予定です",
    "delivery.headline.customs_hold": "通関手続き中です",
    "delivery.headline.customs_hint": "追加書類の提出や関税のお支払いが必要になる場合があります。",
    "delivery.headline.preparing": "発送準備中",
    "delivery.headline.shipped": "発送しました",
    "delivery.headline.in_transit": "配送中です",
    "delivery.headline.customs": "通関手続き中です",
    "delivery.estimated": "{{month}}月{{day}}日（{{weekday}}）お届け予定",
    "delivery.progress_label": "配送状況",
    "delivery.package": "荷物 {{seq}}/{{total}}",
    "delivery.info": "配送情報",
    "delivery.details": "配送の詳細を見る",
    "delivery.carrier_lookup": "配送業者のサイトで確認",
    "delivery.address": "お届け先",
    "delivery.change": "変更",
    "delivery.cannot_change": "発送後は変更できません",
    "delivery.memo": "ご要望：{{memo}}",
};

export default order;
