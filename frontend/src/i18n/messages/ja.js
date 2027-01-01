/**
 * 日本語 — 일본어 문구.
 *
 * <p>키가 여기 없으면 {@code ko.js} 의 값으로 떨어진다. 번역이 밀려도 화면이 비지 않는
 * 대신, <b>일본어 화면에 한국어가 섞여 보인다.</b> 그래서 누락은 테스트가 잡는다
 * ({@code messages.test.js} — 두 파일의 키 집합이 같아야 한다).
 *
 * <p>알림 쪽 일본어는 이미 서버에 있다({@code MailTemplates}·{@code SmsTemplates} 의 JA).
 * 화면 문구를 여기 두는 것은 그것과 <b>다른 층</b>이다 — 서버는 메일 본문을, 여기는 UI 를
 * 맡는다. 같은 문장을 양쪽에 두지 않는다.
 *
 * <p>[JA] 日本語の文言。
 * キーがここに無ければ {@code ko.js} の値にフォールバックする。翻訳が遅れても画面が空にならない
 * 代わりに、<b>日本語画面に韓国語が混ざって見える。</b> そのため欠落はテストが捕まえる
 * ({@code messages.test.js} — 二つのファイルのキー集合が同じでなければならない)。
 * 通知側の日本語は既にサーバーにある({@code MailTemplates}・{@code SmsTemplates} の JA)。
 * 画面文言をここに置くのはそれとは <b>別の層</b>だ — サーバーはメール本文を、ここは UI を
 * 担う。同じ文を両方に置かない。
 */
import shell from "./areas/shell.ja";
import shop from "./areas/shop.ja";
import order from "./areas/order.ja";
import user from "./areas/user.ja";
import admin1 from "./areas/admin1.ja";
import admin2 from "./areas/admin2.ja";

const ja = {
    // ── 채팅 시스템 문구(util/chatNotice) ─────────────────────────────────
    // [JA] ── チャットのシステム文言(util/chatNotice) ──
    "chat.notice.entered": "{{name}}さんが入室しました。",
    "chat.notice.left": "{{name}}さんが退室しました。",
    "chat.notice.agent_joined": "サポート担当者の{{name}}さんが対応を開始しました。",
    "chat.notice.closed_by_customer": "お客様がお問い合わせを終了しました。",
    "chat.notice.closed_by_agent": "サポート担当者がお問い合わせを終了しました。",
    "chat.notice.released": "担当者が交代します。少々お待ちください。",
    "chat.name.support_team": "カスタマーサポート",
    "chat.name.withdrawn": "退会したユーザー",
    "chat.name.member": "会員",
    "chat.name.member_n": "会員 {{id}}",

    // ── 상태 코드 이름표(util/statusLabel) ───────────────────────────────
    // [JA] ── 状態コードのラベル(util/statusLabel) ──
    "status.order.NOT_PROCESSED": "お支払い待ち",
    "status.order.PAID": "決済完了",
    "status.order.UNPAID": "入金待ち",
    "status.order.PROCESSING": "商品準備中",
    "status.order.DISPATCHED": "発送済み",
    "status.order.DELIVERED": "配達完了",
    "status.order.CANCELED": "注文キャンセル",
    "status.order.COMPLETED": "購入確定",
    "status.order.REFUNDED": "返金済み",
    "status.delivery.PENDING": "受付待ち",
    "status.delivery.INFO_RECEIVED": "伝票登録済み",
    "status.delivery.PICKED_UP": "集荷済み",
    "status.delivery.IN_TRANSIT": "配送中",
    "status.delivery.CUSTOMS_HOLD": "通関保留",
    "status.delivery.CUSTOMS_CLEARED": "通関完了",
    "status.delivery.OUT_FOR_DELIVERY": "配達中",
    "status.delivery.ATTEMPT_FAILED": "配達不在",
    "status.delivery.DELIVERED": "配達完了",
    "status.delivery.EXCEPTION": "配送トラブル",
    "status.delivery.RETURNED": "返送",
    "status.delivery.CANCELLED": "配送キャンセル",
    "status.batch.COMPLETED": "完了",
    "status.batch.STARTING": "開始中",
    "status.batch.STARTED": "実行中",
    "status.batch.STOPPING": "停止中",
    "status.batch.STOPPED": "停止",
    "status.batch.FAILED": "失敗",
    "status.batch.ABANDONED": "放棄",
    "status.batch.UNKNOWN": "不明",

    // ── 공통 ────────────────────────────────────────────────────────────
    // [JA] ── 共通 ──
    "common.cancel": "キャンセル",
    "common.save": "保存",
    "common.email": "メールアドレス",
    "common.password": "パスワード",
    "common.back_to_signin": "ログイン画面に戻る",
    "common.sending": "送信中…",

    // ── 언어 전환 ───────────────────────────────────────────────────────
    // [JA] ── 言語切り替え ──
    "lang.label": "言語",
    "lang.ko": "한국어",
    "lang.ja": "日本語",

    // ── 로그인 ──────────────────────────────────────────────────────────
    // [JA] ── ログイン ──
    "auth.signin.title": "ログイン",
    "auth.signin.submit": "ログイン",
    "auth.signin.need_help": "お困りですか？",
    "auth.signin.forgot_password": "パスワードをお忘れですか？",
    "auth.signin.no_verification_mail": "確認メールが届きませんか？",
    "auth.signin.verified": "メール認証が完了しました。ログインしてください。",

    // ログイン成功後にサーバーがコードで知らせる結果。サーバーは表示言語を知らないため
    // 文言はここで選ぶ(LoginResponse のコメント参照)。
    "auth.signin.result.login_success": "ログインしました。",
    "auth.signin.result.demo": "デモアカウントでログインしました。",
    "auth.signin.password_breached": "このパスワードは他のサイトで漏えいしたパスワードの一覧にあります。マイページ › セキュリティでパスワードを変更してください。",
    "auth.signin.result.multi_login":
        "他の端末でログインしていたため、以前の接続を終了しました。",

    // ── 가입 ────────────────────────────────────────────────────────────
    // [JA] ── 登録 ──
    "auth.register.title": "会員登録",

    // ── 확인 메일 재발송 ────────────────────────────────────────────────
    // [JA] ── 確認メール再送 ──
    "auth.resend.email_label": "登録に使用したメールアドレス",
    "auth.resend.submit": "再送信",
    "auth.resend.sent":
        "確認メールを再送信しました。メールボックス（迷惑メールフォルダを含む）をご確認ください。",
    "auth.resend.rate_limited": "リクエストが多すぎます。しばらくしてからお試しください。",
    "auth.resend.failed": "リクエストを処理できませんでした。しばらくしてからお試しください。",

    // ── 가입 확인 실패 ──────────────────────────────────────────────────
    // [JA] ── 登録確認の失敗 ──
    "auth.verify_failed.expired.title": "リンクの有効期限が切れています",
    "auth.verify_failed.expired.detail":
        "登録確認リンクは24時間のみ有効です。以下から新しいリンクをお受け取りください。",
    "auth.verify_failed.invalid.title": "リンクを確認できません",
    "auth.verify_failed.invalid.detail":
        "URLが正しく渡されなかったか、すでに使用されたリンクの可能性があります。新しいリンクを受け取って、もう一度お試しください。",
    "auth.verify_failed.fallback.title": "メール認証を完了できませんでした",
    "auth.verify_failed.fallback.detail": "以下から確認メールを再度お受け取りください。",
    "auth.verify_failed.doc_title": "メール認証",

    // ── 비밀번호 재설정 ─────────────────────────────────────────────────
    // [JA] ── パスワード再設定 ──
    "auth.reset.doc_title": "パスワードの再設定",
    "auth.reset.title": "新しいパスワードの設定",
    "auth.reset.new_password": "新しいパスワード",
    "auth.reset.confirm_password": "新しいパスワード（確認）",
    "auth.reset.submit": "パスワードを変更",
    "auth.reset.submitting": "変更中…",
    "auth.reset.too_short": "パスワードは{{min}}文字以上で入力してください。",
    "auth.reset.mismatch": "パスワードが一致しません。",
    "auth.reset.no_token":
        "リンクが正しくありません。パスワードの再設定をもう一度リクエストしてください。",
    "auth.reset.go_forgot": "パスワードをお忘れの方へ",
    "auth.reset.done": "パスワードを変更しました。",
    "auth.reset.failed":
        "パスワードを変更できませんでした。パスワードの再設定をもう一度リクエストしてください。",

    // ── 상품 목록 ───────────────────────────────────────────────────────
    // [JA] ── 商品一覧 ──
    "browse.home": "ホーム",
    "browse.title": "商品を探す",
    "browse.sort_by": "並び替え",
    "browse.price": "価格",
    "browse.price.min": "下限",
    "browse.price.max": "上限",
    "browse.filter.free_shipping": "送料無料",
    "browse.filter.rating_and_up": "以上",
    "browse.price_range.under": "{{max}}$以下の商品を見る",
    "browse.price_range.between": "{{min}}$〜{{max}}$の商品を見る",
    "browse.price_range.over": "{{min}}$以上の商品を見る",
    "browse.understood.title": "次の条件で探しました",
    "browse.understood.exact": "入力した言葉のまま検索",
    "browse.understood.more": "ほか{{count}}種類",
    "browse.understood.price_under": "{{max}}$以下",
    "browse.understood.price_over": "{{min}}$以上",
    "browse.understood.price_between": "{{min}}$〜{{max}}$",
    "browse.understood.color.red": "赤",
    "browse.understood.color.blue": "青",
    "browse.understood.color.green": "緑",
    "browse.understood.color.yellow": "黄",
    "browse.understood.color.orange": "オレンジ",
    "browse.understood.color.purple": "紫",
    "browse.understood.color.pink": "ピンク",
    "browse.understood.color.brown": "茶",
    "browse.understood.color.black": "黒",
    "browse.understood.color.white": "白",
    "browse.understood.color.gray": "グレー",

    "browse.sort.recommend": "おすすめ順",
    "browse.sort.popular": "人気順",
    "browse.sort.newest": "新着順",
    "browse.sort.topSelling": "売れ筋順",
    "browse.sort.topReviewed": "レビューの多い順",
    "browse.sort.priceLowToHight": "価格の安い順",
    "browse.sort.priceHighToLow": "価格の高い順",

    // ── 상품 상세 ───────────────────────────────────────────────────────
    // [JA] ── 商品詳細 ──
    "product.breadcrumb_label": "現在の位置",
    // 일본어에는 복수형이 없다 — 1件 도 5件 도 같은 형태다(docs/45 §3).
    // [JA] 日本語には複数形がない — 1件 も 5件 も同じ形だ(docs/45 §3)。
    "product.reviews": "レビュー{{count}}件",
    "product.select_size": "サイズをお選びください",
    "product.select_color": "カラーをお選びください",
    "product.stock_left": "在庫 {{count}}点",
    "product.on_hold": "他のお客様が決済手続き中の在庫です。決済されなければ、まもなく購入できるようになります。",
    "account.hello": "こんにちは、{{name}}さん",
    "account.hello_guest": "こんにちは、ログインしてください",
    "account.title": "アカウント＆リスト",
    "account.signed_in_as": "ログイン中のアカウント",
    "account.profile": "マイアカウント",
    "account.signout": "ログアウト",
    "account.signing_out": "ログアウト中…",
    "account.signin": "ログイン",
    "account.new_customer": "初めてのご利用ですか？",
    "account.register": "新規登録",
    "account.menu.shopping": "ショッピング",
    "account.menu.account": "アカウント情報",
    "account.menu.events": "イベント",
    "account.menu.notices": "お知らせ",
    "account.cart": "カート",
    "account.orders_top": "返品・交換",
    "account.orders_bottom": "注文履歴",
    "card.stock.sold_out": "売り切れ",
    "card.stock.on_hold": "決済手続き中",
    "card.stock.low": "残り{{count}}点",
    "cart.stock.discontinued": "販売が終了した商品です。カートから削除してください。",
    "cart.stock.sold_out": "売り切れました。",
    "cart.stock.on_hold": "他のお客様が決済手続き中の在庫です。しばらくしてから再度ご確認ください。",
    "cart.stock.short": "残りは{{count}}点です。数量を減らしてください。",
    "cart.stock.blocked": "現在の在庫では注文できない商品があります：{{names}}。数量を変更するか、選択を解除してください。",
    "product.add_to_cart": "カートに入れる",
    "product.loading": "処理中…",
    "product.wishlist": "ほしい物リスト",
    "product.details": "商品の詳細",
    "product.questions": "お問い合わせ",
    "product.not_found": "商品が見つかりませんでした。",
    "product.sku": "商品番号 {{sku}}",

    "product.error.select_size": "先にサイズをお選びください。",
    "product.error.out_of_stock": "この商品は在庫切れです。",
    "product.restock.subscribe": "再入荷のお知らせを受け取る",
    "product.restock.subscribed": "再入荷のお知らせ登録済み · 解除",
    "product.restock.hint": "選択したオプションは在庫切れです。再入荷したらお知らせします。",
    "product.restock.login": "ログインすると再入荷のお知らせを受け取れます。",
    "product.restock.error": "再入荷のお知らせを処理できませんでした。しばらくしてからお試しください。",
    "product.error.too_many": "在庫数を超えています。数量を減らしてください。",
    "product.wishlist.added": "ほしい物リストに追加しました。",
    "product.wishlist.failed": "ほしい物リストに追加できませんでした。",

    // ── 배송·재고 안내 ──────────────────────────────────────────────────
    // [JA] ── 配送・在庫案内 ──
    "shipping.free": "送料無料",
    "shipping.fee": "送料 {{amount}}",
    "shipping.no_import_fees": "輸入手数料はかかりません",
    "shipping.in_stock": "在庫あり",
    "shipping.sold_out": "在庫切れ",
    "shipping.secure": "安全なお支払い",
    "shipping.ships_from": "販売・発送",
    "shipping.returns": "返品",
    "shipping.returns_policy": "お受け取りから30日以内は返品・返金・交換が可能です",


    // ── 장바구니 ────────────────────────────────────────────────────────
    // [JA] ── カート ──
    "cart.empty.title": "カートは空です",
    "cart.empty.shop_now": "買い物を続ける",
    "cart.empty.signin": "ログイン / 会員登録",
    // 일본어는 물건을 셀 때 조수사를 쓴다 — 복수형이 아니라 単位다(点).
    // [JA] 日本語は物を数えるとき助数詞を使う — 複数形ではなく単位だ(点)。
    "cart.item_summary": "選択中の商品（{{count}}点）",
    "cart.select_items": "すべて選択",
    "cart.summary.title": "ご注文内容",
    "cart.summary.subtotal": "商品の小計",
    "cart.summary.shipping": "送料",
    "cart.summary.total": "合計",
    "cart.summary.continue": "レジに進む",
    "cart.payment_methods": "お支払い方法",
    "cart.buyer_protection": "購入者保護",
    "cart.buyer_protection.detail":
        "商品が説明と異なる場合やお届けされない場合は全額返金いたします。",

    // ── 주문서(체크아웃) ────────────────────────────────────────────────
    // [JA] ── 注文書(チェックアウト) ──
    "checkout.summary.title": "ご注文内容",
    "checkout.merchandise": "商品の小計",
    "checkout.coupon.new_price": "割引後の金額",
    "checkout.coupon.scoped": "対象商品 {{count}}点 {{subtotal}} に適用 — {{amount}} 割引",
    "checkout.coupon.amount": "{{amount}} 割引",
    "checkout.shipping": "送料",
    "checkout.total": "合計",
    "checkout.place_order": "注文を確定する",
    "checkout.placing": "注文を処理しています…",
    "checkout.loading": "読み込み中…",
    "checkout.coupon.applying": "クーポンを適用しています…",
    "checkout.coupon.applied": "クーポン適用",
    "checkout.error.no_payment": "お支払い方法をお選びください。",
    "checkout.error.no_address": "お届け先をお選びください。",

    // ── 주문 상세 ───────────────────────────────────────────────────────
    // [JA] ── 注文詳細 ──
    "order.breadcrumb.orders": "注文履歴",
    "order.payment_status": "お支払い状況",
    "order.status": "注文状況",
    "order.total.subtotal": "商品の小計",
    "order.total.coupon": "クーポン適用",
    "order.total.tax": "税金",
    "order.total.included": "込み",
    "order.total.to_pay": "お支払い金額",
    "order.total.refunded": "返金済み",
    "order.progress.title": "注文の進行状況",
    "order.progress.payment": "決済",
    "order.progress.confirmed": "注文確定",
    "order.progress.preparing": "商品準備",
    "order.progress.shipping": "発送済み",
    "order.progress.delivered": "配送完了",
    "order.progress.settling": "お支払いを確認しました。注文を確定しています…",
    "order.progress.settle_timeout": "お支払いは確認できましたが、注文の確定が遅れています。しばらくしてから再読み込みしてください。二重に請求されることはありません。",
    "order.progress.awaiting_payment": "お支払いをお待ちしています。",
    "order.progress.awaiting_deposit": "ご入金をお待ちしています。",
    "order.progress.preparing_hint": "注文が確定しました。商品を準備しています。",
    "order.progress.completed_hint": "購入が確定した注文です。ご利用ありがとうございます。",
    "order.timeline.title": "進行の記録",
    "order.timeline.stale": "最近の変更がまだ反映されていない可能性があります。",
    "order.timeline.source.created": "注文作成",
    "order.timeline.source.payment-saga": "決済確認",
    "order.timeline.source.delivery": "配送",
    "order.timeline.source.delivery-cancelled": "配送キャンセル",
    "order.timeline.source.customer": "お客様の操作",
    "order.timeline.source.admin": "管理者",
    "order.timeline.source.bank-transfer": "銀行振込",
    "order.timeline.source.virtual-account": "仮想口座",
    "order.timeline.source.deposit-expired": "入金期限切れ",
    "order.timeline.source.auto-confirm": "自動確定",
    "order.progress.canceled": "キャンセルされた注文です。",
    "order.progress.refunded": "返金済みの注文です。",


    // ── 프로필 ──────────────────────────────────────────────────────────
    // [JA] ── プロフィール ──
    "profile.title": "マイプロフィール",
    "profile.name": "お名前",
    "profile.name_placeholder": "表示する名前",
    "profile.email_fixed": "メールアドレスはアカウントの識別子のため変更できません。",
    "profile.change_photo": "写真を変更",
    "profile.uploading": "アップロード中…",
    "profile.remove_photo": "写真を削除",
    "profile.photo_hint": "PNG・JPG・GIF・WEBP、5MB以下",
    "profile.saving": "保存中…",
    "profile.saved": "保存しました。",
    "profile.retry": "再試行",
    "profile.loading": "読み込み中…",
    "profile.error.load": "プロフィールを読み込めませんでした。",
    "profile.error.save": "保存できませんでした。",
    "profile.error.upload": "画像をアップロードできませんでした。",
    "profile.error.remove": "画像を削除できませんでした。",
    "profile.signup_method": "登録方法",
    "profile.signup_method.email": "メール",
    "profile.two_factor": "二段階認証",
    "profile.two_factor.on": "利用中",
    "profile.two_factor.off": "未使用",
    "profile.joined_at": "登録日",

    "profile.menu.account": "アカウント",
    "profile.menu.my_profile": "マイプロフィール",
    "profile.menu.addresses": "お届け先",
    "profile.menu.payment": "お支払い方法",
    "profile.menu.security": "アカウントのセキュリティ",
    "profile.menu.orders": "注文履歴",
    "profile.menu.orders.all": "すべての注文",
    "profile.menu.orders.paid": "支払い済み",
    "profile.menu.orders.unpaid": "未払い",
    "profile.menu.orders.processing": "処理中",
    "profile.menu.orders.unprocessed": "受付済み",
    "profile.menu.orders.dispatched": "発送済み",
    "profile.menu.orders.delivered": "お届け済み",
    "profile.menu.orders.completed": "購入確定",
    "profile.menu.orders.cancelled": "キャンセル済み",

    // ── 프로필 하위 화면 ────────────────────────────────────────────────
    // [JA] ── プロフィールのサブ画面 ──
    "profile.addresses.title": "お届け先の管理",
    "profile.orders.title": "注文履歴",
    "profile.payment.title": "お支払い方法",
    "profile.security.title": "アカウントのセキュリティ",
    "profile.security.current_password": "現在のパスワード",
    "profile.security.new_password": "新しいパスワード",
    "profile.security.confirm_password": "新しいパスワード（確認）",
    "profile.security.error.current_required": "現在のパスワードを入力してください。",
    "profile.security.error.new_required": "新しいパスワードを入力してください。",
    "profile.security.error.mismatch": "パスワードが一致しません。",
    "profile.security.error.failed": "パスワードを変更できませんでした。",


    // ── 고객센터 채팅(docs/58) ────────────────────────────────────────────
    // [JA] ── カスタマーセンターチャット(docs/58) ──
    "support.title": "1:1 カスタマーサポート",
    "support.team": "カスタマーサポートチーム",
    "support.intro": "注文・配送・返金など、ご不明な点をサポートチームに直接お問い合わせください。",
    "support.start": "相談を始める",
    "support.new": "新しく問い合わせる",
    "support.close": "相談を終了",
    "support.close_confirm": "相談を終了しますか？",
    "support.status.WAITING": "担当者の接続待ち",
    "support.status.ACTIVE": "相談中",
    "support.status.CLOSED": "終了した相談",
    "support.agent": "担当者 {{name}}",
    "support.waiting_hint": "まもなく担当者におつなぎします。先にお問い合わせ内容をご入力ください。",
    "support.closed_hint": "相談は終了しました。ほかにご質問があれば、新しくお問い合わせください。",
    "support.placeholder": "メッセージを入力してください",
    "support.send": "送信",
    "support.load_more": "以前の会話をもっと見る",
    "support.empty": "まだ会話がありません。",
    "support.connecting": "チャットサーバーに接続しています…",
    "support.error": "相談を読み込めませんでした。しばらくしてからもう一度お試しください。",
    "support.desk.title": "サポートデスク",
    "support.desk.view.WAITING": "待機中",
    "support.desk.view.MINE": "自分の担当",
    "support.desk.view.ACTIVE": "相談中のすべて",
    "support.desk.view.CLOSED": "終了",
    "support.desk.claim": "担当する",
    "support.desk.awaiting_reply": "要返信",
    "support.desk.empty": "該当する相談はありません。",
    "support.desk.select": "左の一覧から相談を選んでください。",
    "support.desk.readonly": "担当者のみ返信できます。",
    "support.desk.customer": "お客様 {{name}}",
    "support.desk.new_thread": "新しいお問い合わせが届きました。",
    "support.desk.new_message": "{{name}} 様から新しいメッセージ",
    "support.desk.enable_notifications": "ブラウザ通知をオンにする",
    "support.today": "今日",
    "support.new_messages": "新着メッセージ {{n}}",
    "support.enter_hint": "Enterで送信 · Shift+Enterで改行",
    "support.loading": "読み込み中",
    "support.connected": "リアルタイム接続中",
    "support.queue": "順番待ち {{n}}番目",
    "support.empty_customer": "お問い合わせ内容を先にご記入いただければ、担当者が確認してご返信します。",
    "support.start_title": "どのようなご用件でしょうか？",
    "support.start_desc": "お問い合わせの種類を選ぶと、担当者がより早く確認できます。",
    "support.topic.pick": "お問い合わせの種類",
    "support.topic.all": "すべての種類",
    "support.topic.filter": "お問い合わせの種類で絞り込む",
    "support.topic.ORDER": "ご注文",
    "support.topic.DELIVERY": "配送",
    "support.topic.PAYMENT": "決済・返金",
    "support.topic.PRODUCT": "商品",
    "support.topic.ACCOUNT": "会員・アカウント",
    "support.topic.OTHER": "その他",
    "support.rating.question": "サポートにはご満足いただけましたか？",
    "support.rating.stars": "星{{n}}つ",
    "support.rating.comment": "ひと言ご意見をお聞かせください（任意）",
    "support.rating.submit": "評価を送信",
    "support.rating.thanks": "ご評価ありがとうございます。",
    "support.history.title": "過去のお問い合わせ",
    "support.history.empty": "過去のお問い合わせはありません。",
    "support.history.back": "現在のお問い合わせ",
    "support.history.title_of": "{{date}}のお問い合わせ",
    "support.history.readonly": "過去のお問い合わせは閲覧のみ可能です。",
    "support.guide.title": "ご利用案内",
    "support.guide.hours": "受付時間：平日 9:00–18:00（土日祝休み）",
    "support.guide.reply": "受付時間外のお問い合わせは、翌営業日に順番にご返信します。",
    "support.guide.privacy": "カード番号やパスワードはチャットに書かないでください。",
    "support.quick.title": "定型文",
    "support.quick.greet.label": "ご挨拶",
    "support.quick.greet.text": "{{name}}様、お問い合わせありがとうございます。カスタマーサポートです。どのようなご用件でしょうか？",
    "support.quick.check.label": "確認中",
    "support.quick.check.text": "確認いたします。少々お待ちください。",
    "support.quick.order_no.label": "注文番号の確認",
    "support.quick.order_no.text": "正確に確認するため、注文番号をお知らせいただけますか？マイページ > 注文履歴からご確認いただけます。",
    "support.quick.wait.label": "お時間をいただく",
    "support.quick.wait.text": "確認に少しお時間をいただいております。確認でき次第すぐにご案内いたします。",
    "support.quick.resolved.label": "対応完了",
    "support.quick.resolved.text": "ご依頼の件の対応が完了しました。ほかにご不明な点はございますか？",
    "support.quick.closing.label": "締めの挨拶",
    "support.quick.closing.text": "ご利用ありがとうございました。良い一日をお過ごしください。",
    "support.desk.summary_waiting": "待機 {{n}}",
    "support.desk.summary_reply": "要返信 {{n}}",
    "support.desk.search": "お客様・内容で検索",
    "support.desk.back": "一覧へ",
    "support.desk.release": "返却",
    "support.desk.release_confirm": "このお問い合わせを返却して待機一覧に戻しますか？お客様には担当者が交代すると案内されます。",
    "support.desk.released_thread": "返却されたお問い合わせが待機一覧に戻りました。",
    "support.desk.info": "お問い合わせ情報",
    "support.desk.info_empty": "お問い合わせを選ぶと情報が表示されます。",
    "support.desk.info_close": "お問い合わせ情報を閉じる",
    "support.desk.section_customer": "お客様",
    "support.desk.field_name": "名前",
    "support.desk.field_past": "過去のお問い合わせ",
    "support.desk.past_n": "{{n}}件",
    "support.desk.section_thread": "お問い合わせ",
    "support.desk.field_topic": "種類",
    "support.desk.field_opened": "開始",
    "support.desk.field_assigned": "担当割り当て",
    "support.desk.field_closed": "終了",
    "support.desk.section_rating": "お客様の評価",
    "support.desk.section_note": "内部メモ",
    "support.desk.note_private": "🔒 担当者同士でのみ閲覧します。お客様には表示されません。",
    "support.desk.note_placeholder": "次の担当者への引き継ぎ（確認した注文、案内した内容など）",
    "support.desk.note_updated": "{{at}} 保存",
    "support.desk.note_save": "メモを保存",
    "support.desk.note_saved": "保存しました。",

};

/** 합치기 전의 조각 — 같은 키가 두 조각에 있으면 안 된다(i18n.test.jsx). */
// [JA] まとめる前の断片 — 同じキーが二つの断片にあってはならない(i18n.test.jsx)。
export const PARTS = { base: ja, shell, shop, order, user, admin1, admin2 };

export default { ...ja, ...shell, ...shop, ...order, ...user, ...admin1, ...admin2 };
