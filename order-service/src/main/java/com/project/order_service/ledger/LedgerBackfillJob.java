package com.project.order_service.ledger;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.project.order_service.repository.jpa.OrderRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * 원장 이전 주문 채우기(docs/127 P1-1) — 스위치 {@code LEDGER_BACKFILL_ENABLED=true} 일 때만 뜬다(기본 꺼짐). 결제 흔적이 있는데
 * 결제 분개({@code pay:<주문>})가 없는 주문을 id 순으로 {@code ledger.backfill.batch-size}(200)개씩, <b>주문마다 한 트랜잭션</b>에서
 * 주문 행을 잠그고 {@link OrderLedger#backfill} 한다. 다 채우면 다음 회차는 후보 0 — 켜 둔 채여도 비용은 질의 한 번이다.
 *
 * <ul>
 *   <li>파드가 여럿이어도 된다 — 행 잠금 뒤 다시 '결제 분개가 있나' 를 보고, 멱등 키가 같은 거래를 한 번만 받는다.</li>
 *   <li>주문 하나가 실패해도(예: 균형이 깨진 옛 데이터) 그 주문만 되돌리고 다음으로 — 실패한 id 는 로그에(금액 · 개인정보 없음).</li>
 *   <li>끝났는지는 대사({@link LedgerReconciliation})로 본다 — 어긋남 0 이 P1-1 의 끝 조건.</li>
 * </ul>
 *
 * <p>[JA] 元帳以前の注文の埋め戻し — スイッチが true のときだけ起動(既定オフ)。決済の痕跡があるのに決済仕訳がない注文を id 順に 200 件ずつ、
 * <b>注文ごとに一つのトランザクション</b>で注文行をロックして埋める。Pod が複数でもよい — ロック後に再確認し、冪等キーが一度だけ受ける。
 * 一件の失敗はその注文だけ戻して次へ。終わったかは照合で見る(ずれ 0 が終了条件)。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "ledger.backfill.enabled", havingValue = "true")
public class LedgerBackfillJob {

    /** 결제 흔적 — 결제 시각 · 결제 뒤 상태 · 환불액 가운데 하나(OrderLedger.PAID_STATES 와 같은 목록). [JA] 決済の痕跡。 */
    static final String CANDIDATES = "SELECT o.order_id FROM orders.orders o"
            + " WHERE o.order_id > ?"
            + "   AND (o.paid_created_at IS NOT NULL"
            + "        OR o.order_status IN ('PAID', 'PROCESSING', 'DISPATCHED', 'DELIVERED', 'COMPLETED')"
            + "        OR o.refunded_amount > 0)"
            + "   AND o.payment_provider IS NOT NULL"
            + "   AND NOT EXISTS (SELECT 1 FROM orders.ledger_transaction t WHERE t.source_key = 'pay:' || o.order_id)"
            + " ORDER BY o.order_id LIMIT ?";

    private final OrderLedger ledger;
    private final OrderRepository orders;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int batchSize;

    public LedgerBackfillJob(OrderLedger ledger, OrderRepository orders, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            @Value("${ledger.backfill.batch-size:200}") int batchSize) {
        this.ledger = ledger;
        this.orders = orders;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${ledger.backfill.check-ms:600000}", initialDelayString = "${ledger.backfill.initial-delay-ms:60000}")
    public void scheduled() {
        Map<OrderLedger.Backfill, Integer> done = runOnce();
        if (!done.isEmpty()) {
            log.info("원장 채우기 — {}", done);
        }
    }

    /** 후보가 없을 때까지 한 바퀴. 결과 종류마다 개수(실패는 FAILED 키 대신 로그 · null 키 없음). [JA] 候補がなくなるまで一周。 */
    public Map<OrderLedger.Backfill, Integer> runOnce() {
        Map<OrderLedger.Backfill, Integer> counts = new EnumMap<>(OrderLedger.Backfill.class);
        long after = 0;
        int failed = 0;
        while (true) {
            List<Long> ids = jdbc.queryForList(CANDIDATES, Long.class, after, batchSize);
            if (ids.isEmpty()) {
                break;
            }
            for (Long id : ids) {
                after = id;
                try {
                    OrderLedger.Backfill r = tx.execute(s -> {
                        jdbc.queryForList("SELECT 1 FROM orders.orders WHERE order_id = ? FOR UPDATE", id);
                        return orders.findById(id).map(ledger::backfill).orElse(OrderLedger.Backfill.NOT_PAID);
                    });
                    counts.merge(r, 1, Integer::sum);
                } catch (RuntimeException e) {
                    failed++;
                    log.warn("원장 채우기 실패 — 이 주문만 되돌리고 다음으로: orderId={} ({})", id, e.getClass().getSimpleName());
                }
            }
        }
        if (failed > 0) {
            log.warn("원장 채우기 — 실패 {}건(다음 회차에 다시 시도한다)", failed);
        }
        return counts;
    }
}
