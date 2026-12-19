package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 매일 대사 잡의 게이지(docs/127 P2) — 첫 회차 전에는 '모른다'(NaN), 실패하면 마지막 값 · 마지막 성공 시각이 남는다(Stale 경보가 볼 것).
 * [JA] 毎日の照合ジョブのゲージ — 初回前は「知らない」(NaN)、失敗すれば最後の値 · 最終成功時刻が残る。
 */
@DisplayName("원장 매일 대사 잡 — 게이지")
class LedgerReconcileJobTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LedgerReconciliation reconciliation = mock(LedgerReconciliation.class);

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    @DisplayName("🔴 첫 회차 전에는 NaN — 0 이면 '모른다' 가 '맞다' 로 보인다 · 마지막 성공은 기동 시각")
    void unknownBeforeFirstRun() {
        new LedgerReconcileJob(reconciliation, meters, Clock.fixed(Instant.ofEpochSecond(1_000), ZoneOffset.UTC));
        assertThat(gauge("order.ledger.reconcile.mismatch")).isNaN();
        assertThat(gauge("order.ledger.reconcile.missing")).isNaN();
        assertThat(gauge("order.ledger.unbalanced")).isNaN();
        assertThat(gauge("order.ledger.reconcile.last.success")).isEqualTo(1_000);
    }

    @Test
    @DisplayName("한 회차 — 세 수와 마지막 성공 시각을 낸다")
    void publishesCounts() {
        when(reconciliation.balance()).thenReturn(new LedgerReconciliation.Balance(1, 0, BigDecimal.TEN, BigDecimal.ONE));
        when(reconciliation.counts()).thenReturn(new LedgerReconciliation.Counts(3, 120));
        when(reconciliation.mismatches(LedgerReconcileJob.LOG_SAMPLE)).thenReturn(List.of());
        LedgerReconcileJob job = new LedgerReconcileJob(reconciliation, meters, Clock.fixed(Instant.ofEpochSecond(5_000), ZoneOffset.UTC));
        job.run();
        assertThat(gauge("order.ledger.unbalanced")).as("한쪽 줄 1 + 전체 합 다름 1").isEqualTo(2);
        assertThat(gauge("order.ledger.reconcile.mismatch")).isEqualTo(3);
        assertThat(gauge("order.ledger.reconcile.missing")).isEqualTo(120);
        assertThat(gauge("order.ledger.reconcile.last.success")).isEqualTo(5_000);
    }

    @Test
    @DisplayName("🔴 실패한 회차는 아무것도 바꾸지 않는다 — 마지막 성공 시각이 늙어 Stale 경보가 운다(서비스는 흔들리지 않는다)")
    void failureKeepsLastValues() {
        when(reconciliation.balance()).thenReturn(new LedgerReconciliation.Balance(0, 0, BigDecimal.ONE, BigDecimal.ONE));
        when(reconciliation.counts()).thenReturn(new LedgerReconciliation.Counts(0, 0));
        Clock[] now = { Clock.fixed(Instant.ofEpochSecond(100), ZoneOffset.UTC) };
        LedgerReconcileJob job = new LedgerReconcileJob(reconciliation, meters, new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId z) { return this; }
            @Override public Instant instant() { return now[0].instant(); }
        });
        job.run();
        now[0] = Clock.fixed(Instant.ofEpochSecond(200_000), ZoneOffset.UTC);
        when(reconciliation.balance()).thenReturn(new LedgerReconciliation.Balance(5, 0, BigDecimal.ONE, BigDecimal.ONE));
        when(reconciliation.counts()).thenThrow(new org.springframework.dao.QueryTimeoutException("x"));
        job.run();
        assertThat(gauge("order.ledger.reconcile.mismatch")).isZero();
        assertThat(gauge("order.ledger.unbalanced")).as("반쯤 돈 회차의 균형 값도 남기지 않는다").isZero();
        assertThat(gauge("order.ledger.reconcile.last.success")).isEqualTo(100);
    }
}
