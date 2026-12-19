package com.project.order_service.ledger;

import java.time.Clock;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 매일 내부 대사 · 균형 점검(docs/127 §7 P2) — 고치지 않는다, 센다. 정정은 사람이 반대 분개로.
 *
 * <ul>
 *   <li>{@code order_ledger_reconcile_mismatch} — 원장은 있는데 주문 표의 돈과 다른 주문 수(경보 LedgerReconcileMismatch, critical)</li>
 *   <li>{@code order_ledger_reconcile_missing} — 돈이 오갔는데 원장이 없는 주문 수(LedgerEntriesMissing, warning — 배포 뒤 채우기 전이면
 *       '채우기를 하라' 는 뜻, docs/127 §9-2)</li>
 *   <li>{@code order_ledger_unbalanced} — 균형이 깨진 거래 + 줄 없는 거래 + 전체 합 다름(LedgerUnbalanced, critical)</li>
 *   <li>{@code order_ledger_reconcile_last_success_seconds} — 마지막 성공(epoch 초). 기동 때 기동 시각으로 둔다 — 대사가 계속 실패하면
 *       26시간 뒤 LedgerReconcileStale 이 운다(처음부터 실패해도 조용하지 않게)</li>
 * </ul>
 * 첫 회차 전에는 세 수가 NaN — 경보 식({@code > 0})이 울지 않는다(0 으로 두면 '모른다' 가 '맞다' 로 보인다). 모든 파드가 같은 수를
 * 낸다(읽기만) — 경보는 max. 기동 5분 뒤 한 번, 그 뒤 24시간마다(파드마다 질의 셋 — 결제된 주문 표 한 번 훑기).
 *
 * <p>[JA] 毎日の内部照合 · 均衡点検 — 直さない、数える。訂正は人が反対仕訳で。初回前の三つの数は NaN(0 だと「知らない」が「合っている」に
 * 見える)。最終成功は起動時に起動時刻とし、照合が失敗し続ければ 26 時間後に Stale が鳴る。全 Pod が同じ数を出す — 警報は max。
 */
@Slf4j
@Component
public class LedgerReconcileJob {

    /** 로그에 남기는 어긋난 주문 수(id · 금액만). [JA] ログに残すずれた注文の数(id · 金額のみ)。 */
    static final int LOG_SAMPLE = 20;

    private final LedgerReconciliation reconciliation;
    private final Clock clock;
    private volatile double mismatch = Double.NaN;
    private volatile double missing = Double.NaN;
    private volatile double unbalanced = Double.NaN;
    private volatile double lastSuccess;

    @Autowired
    public LedgerReconcileJob(LedgerReconciliation reconciliation, MeterRegistry meters) {
        this(reconciliation, meters, Clock.systemUTC());
    }

    LedgerReconcileJob(LedgerReconciliation reconciliation, MeterRegistry meters, Clock clock) {
        this.reconciliation = reconciliation;
        this.clock = clock;
        this.lastSuccess = clock.millis() / 1000.0;
        Gauge.builder("order.ledger.reconcile.mismatch", this, j -> j.mismatch)
                .description("원장은 있는데 주문 표의 돈(total − refunded_amount · 선수금)과 다른 결제 주문 수").register(meters);
        Gauge.builder("order.ledger.reconcile.missing", this, j -> j.missing)
                .description("돈이 오갔는데 원장이 없는 결제 주문 수 — 채우기 전이거나 결제 제공자가 비었다").register(meters);
        Gauge.builder("order.ledger.unbalanced", this, j -> j.unbalanced)
                .description("차변 ≠ 대변인 거래 + 줄 없는 거래 + (전체 합이 다르면 1)").register(meters);
        Gauge.builder("order.ledger.reconcile.last.success", this, j -> j.lastSuccess)
                .description("원장 대사가 마지막으로 끝난 시각(epoch 초, 기동 때는 기동 시각)").baseUnit("seconds").register(meters);
    }

    @Scheduled(fixedDelayString = "${ledger.reconcile.check-ms:86400000}", initialDelayString = "${ledger.reconcile.initial-delay-ms:300000}")
    public void run() {
        try {
            LedgerReconciliation.Balance b = reconciliation.balance();
            LedgerReconciliation.Counts c = reconciliation.counts();
            unbalanced = b.problems();
            mismatch = c.mismatch();
            missing = c.missing();
            lastSuccess = clock.millis() / 1000.0;
            if (b.problems() > 0) {
                log.error("원장 균형 점검 — 균형이 깨진 거래 {} · 줄 없는 거래 {} · 전체 차변 {} / 대변 {}", b.unbalanced(), b.empty(), b.debit(), b.credit());
            }
            if (c.mismatch() + c.missing() > 0) {
                List<LedgerReconciliation.Mismatch> sample = reconciliation.mismatches(LOG_SAMPLE);
                log.warn("원장 대사 — 어긋남 {} · 원장 없음 {} (앞 {}건: {})", c.mismatch(), c.missing(), sample.size(), sample);
            } else {
                log.info("원장 대사 — 어긋남 0 · 원장 없음 0 · 균형 이상 {}", b.problems());
            }
        } catch (RuntimeException e) {
            // 대사가 실패해도 서비스는 그대로 — 게이지는 마지막 값, 마지막 성공 시각이 늙어 Stale 경보가 운다.
            // [JA] 照合が失敗してもサービスはそのまま — ゲージは最後の値、最終成功時刻が古くなり Stale 警報が鳴る。
            log.warn("원장 대사 실패 — 다음 회차에 다시 본다 ({})", e.getClass().getSimpleName());
        }
    }

    double mismatch() {
        return mismatch;
    }

    double missing() {
        return missing;
    }

    double unbalanced() {
        return unbalanced;
    }

    double lastSuccess() {
        return lastSuccess;
    }
}
