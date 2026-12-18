package com.project.order_service.ledger;

import java.util.ArrayList;
import java.util.List;

import com.project.order_service.model.Order;
import com.project.order_service.model.OrderRefund;

/**
 * 부른 것만 적는 원장 — 돈이 움직이는 자리가 원장을 부르는지 단위 시험에서 본다(부르는 줄을 지우면 실패한다).
 * [JA] 呼ばれたことだけを記録する元帳 — お金が動く場所が元帳を呼ぶかを単体テストで見る。
 */
public class RecordingLedger extends OrderLedger {

    public final List<String> calls = new ArrayList<>();

    public RecordingLedger() {
        super(null, null);
    }

    @Override
    public boolean paid(Order order) {
        calls.add("paid:" + order.getOrderId());
        return true;
    }

    @Override
    public boolean refunded(Order order, OrderRefund refund) {
        calls.add("refunded:" + order.getOrderId() + ":" + refund.getAmount().stripTrailingZeros().toPlainString());
        return true;
    }

    @Override
    public boolean delivered(Order order) {
        calls.add("delivered:" + order.getOrderId());
        return true;
    }
}
