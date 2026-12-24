package com.project.coupon_service.message.consumer;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;

import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.coupon_service.config.WelcomeCouponProperties;
import com.project.coupon_service.dto.request.CouponRequest;
import com.project.coupon_service.model.Coupon;
import com.project.coupon_service.service.CouponService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserMessageListener {

    private final CouponService couponService;
    private final WelcomeCouponProperties welcomeCoupon;

    /**
     * 가입 축하 쿠폰을 발급한다.
     *
     * <p>이름·할인율·유효기간은 설정({@link WelcomeCouponProperties})에서 읽는다.
     *
     * <p>이미 쿠폰을 받은 가입자 것은 건드리지 않는다. 쿠폰은 발급 시점의 이름과
     * 할인율을 자기 행에 갖고 있고, 적용은 그 이름으로 찾는다 — 정책이 바뀌어도 이미 나간
     * 쿠폰은 그대로 동작한다. (만료일이 있으므로 자연히 소멸한다.)
     *
     * <p>[JA] 会員登録お祝いクーポンを発行する。<b>以前はすべてハードコードだった</b> — このメソッド内のたった一行。名前・割引率・有効期間がすべてリテラルで、割引率一つ変えるのにコードを直してサービスを再ビルド・デプロイする必要があった。{@link WelcomeCouponProperties} に移した。
     * <p>既に 30% クーポンを受け取った既存登録者の分は触らない。クーポンは発行時点の名前と割引率を自分の行に持ち、適用はその名前で探す — ポリシーが変わっても既に出たクーポンはそのまま動く。(有効期限があるので自然に消滅する。)
     */
    void userCreated(UserCreatedRequest createdUser) {

        // 합성 고객(매일 여정 — docs/133 §5-3)에게는 가입 쿠폰을 주지 않는다 — 발급 수 · 쿠폰 집계가 손님만 세게.
        // [JA] 合成顧客には加入クーポンを出さない — 発行数 · クーポン集計が客だけを数えるように。
        if (createdUser.isSynthetic()) {
            log.debug("합성 고객 — 가입 쿠폰을 건너뛴다. userId={}", createdUser.getUserId());
            return;
        }

        if (!welcomeCoupon.isEnabled()) {
            log.debug("가입 쿠폰이 꺼져 있다 — 발급하지 않는다. userId={}", createdUser.getUserId());
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        CouponRequest req = new CouponRequest(
                welcomeCoupon.getName(),
                now,
                now.plusDays(welcomeCoupon.getValidDays()),
                welcomeCoupon.getDiscount(),
                Long.toString(createdUser.getUserId()));

        Coupon coupon = couponService.create(req);

        if (coupon == null) {
            // 이미 가입 쿠폰이 있다 — 같은 가입 이벤트의 재전달(커밋 전 리밸런스 · 재기동 · CDC 중복)이다. 정상이다.
            // 던지지 않는다 — 던지면 재시도 뒤 user-created.DLT 와 경보(KafkaDeadLetterPublished)로 끝난다(CP4).
            // [JA] すでに加入クーポンがある — 同じ加入イベントの再配信で正常。例外にすると DLT と警報になる。
            log.info("가입 쿠폰이 이미 있다 — 재전달로 보고 건너뛴다. userId={}", createdUser.getUserId());
            return;
        }
        log.debug("Coupon is created in coupon database with id: {}", coupon.getCouponId());
    }
}
