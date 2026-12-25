package com.project.delivery_service.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.project.delivery_service.carrier.SimulatedCarrierAdapter;
import com.project.delivery_service.domain.Delivery;

/**
 * 모의 택배사(SIMULATED)를 누구에게 쓰는가 — 매일 합성 고객 여정의 배송 규칙(docs/133 §5-5).
 *
 * <ul>
 *   <li>합성 주문의 배송에는 delivery-service 가 <b>스스로</b> 모의 송장을 붙인다 — 실행기에 관리자 권한을 주지 않는다.
 *       여정 스위치({@code SYNTHETIC_JOURNEY_ENABLED})가 켜져 있을 때만.</li>
 *   <li>진짜 주문의 배송에는 모의 택배사를 쓸 수 없다 — 개발 스위치({@code DELIVERY_SIMULATED_ENABLED}, 운영은 false)가 켜진
 *       곳(개발 PC · 실습)만 예외다. 물건이 가지 않았는데 주문이 배송 완료 · 구매 확정까지 간다.</li>
 *   <li>합성 주문의 배송에는 실제 택배사 송장을 달 수 없다 — 17TRACK 에 등록돼 일일 한도를 쓴다.</li>
 * </ul>
 *
 * <p>[JA] 模擬の宅配会社を誰に使うか。合成注文の配送には delivery-service が自分で模擬の送り状を付ける(実行器に管理者権限を渡さない)。
 * 本物の注文の配送には模擬の宅配会社を使えない(開発スイッチが有効な場所だけ例外)。合成注文の配送には実際の宅配会社の送り状を付けられない。
 */
@Component
public class SyntheticDeliveryPolicy {

    /** 규칙이 생기기 전의 동작 — 모의 택배사를 누구에게나(개발 기본값), 자동 붙이기 없음. 손으로 만드는 시험의 기본값. */
    // [JA] 規則ができる前の動作 — 模擬の宅配会社を誰にでも、自動付与なし。手で作る試験の既定値。
    public static final SyntheticDeliveryPolicy DEV_DEFAULT = new SyntheticDeliveryPolicy(false, true);

    /** 합성 주문 열에 하나는 배달 실패 뒤 완료(§9 ⑥ — 그 경로도 매일 탄다). [JA] 合成注文の十に一つは配達失敗の後に完了。 */
    static final int FAILED_ATTEMPT_EVERY = 10;

    private final boolean journeyEnabled;
    private final boolean simulatedForAll;

    @Autowired
    public SyntheticDeliveryPolicy(@Value("${SYNTHETIC_JOURNEY_ENABLED:false}") boolean journeyEnabled,
            @Value("${delivery.carriers.simulated.enabled:true}") boolean simulatedForAll) {
        this.journeyEnabled = journeyEnabled;
        this.simulatedForAll = simulatedForAll;
    }

    /** 이 배송에 모의 송장을 스스로 붙이는가. [JA] この配送に模擬の送り状を自分で付けるか。 */
    public boolean attachesItself(Delivery delivery) {
        return journeyEnabled && delivery.isSynthetic();
    }

    /**
     * 스스로 붙이는 송장번호 — 주문 번호로 정한다(같은 주문은 늘 같은 각본). 열에 하나는 {@code SIMFAIL-}.
     * [JA] 自分で付ける送り状番号 — 注文番号で決める(同じ注文は常に同じ筋書き)。十に一つは SIMFAIL-。
     */
    public static String trackingNumberFor(long orderId, int sequenceNo) {
        String prefix = Math.floorMod(orderId, FAILED_ATTEMPT_EVERY) == 0 ? "SIMFAIL-" : "SIM-";
        return prefix + orderId + "-" + sequenceNo;
    }

    /**
     * 손으로 등록하는 송장(관리자)의 규칙 — 어긋나면 거절한다.
     * [JA] 手で登録する送り状(管理者)の規則 — 食い違えば拒否する。
     */
    public void requireAllowed(Delivery delivery, String carrierCode) {
        boolean simulated = SimulatedCarrierAdapter.CODE.equals(carrierCode);
        if (delivery.isSynthetic() && !simulated) {
            throw new TrackingRejectedException("합성 여정의 배송에는 실제 택배사 송장을 등록할 수 없습니다");
        }
        if (simulated && !simulatedForAll && !attachesItself(delivery)) {
            throw new TrackingRejectedException("이 배송에는 테스트 택배사를 쓸 수 없습니다");
        }
    }

    /** 택배사 목록(송장 등록 화면)에 보이는가 — 모의 택배사는 개발 스위치가 켜진 곳에서만. */
    // [JA] 宅配会社の一覧に出るか — 模擬の宅配会社は開発スイッチが有効な場所だけ。
    public boolean listed(String carrierCode) {
        return simulatedForAll || !SimulatedCarrierAdapter.CODE.equals(carrierCode);
    }
}
