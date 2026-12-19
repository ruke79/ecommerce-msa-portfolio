package com.project.order_service.ledger;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.project.common.response.MessageResponse;
import com.project.common.security.InternalCallGuard;

/**
 * 원장 관리자 조회(docs/127 P2) — 읽기만. 계정 잔액 · 한 주문의 분개 · 대사 결과(지금 질의를 돌린다). 관리자 판정은 주문 관리자 목록과
 * 같은 {@link InternalCallGuard#isAdmin}({@code User-Role} 은 게이트웨이가 토큰에서 넣는다).
 *
 * <p>[JA] 元帳の管理者照会 — 読み取りのみ。勘定残高 · 一注文の仕訳 · 照合結果。管理者判定は注文の管理者一覧と同じ。
 */
@RestController
@RequestMapping("api/order/admin/ledger")
public class LedgerAdminController {

    private final LedgerReconciliation reconciliation;

    public LedgerAdminController(LedgerReconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @GetMapping("/accounts")
    public ResponseEntity<?> accounts(@RequestHeader(value = "User-Role", required = false) String role) {
        if (!InternalCallGuard.isAdmin(role)) {
            return forbidden();
        }
        return ResponseEntity.ok(reconciliation.accountBalances());
    }

    @GetMapping("/orders/{orderId}")
    public ResponseEntity<?> order(@PathVariable("orderId") long orderId,
            @RequestHeader(value = "User-Role", required = false) String role) {
        if (!InternalCallGuard.isAdmin(role)) {
            return forbidden();
        }
        return ResponseEntity.ok(reconciliation.orderEntries(orderId));
    }

    @GetMapping("/reconcile")
    public ResponseEntity<?> reconcile(@RequestHeader(value = "User-Role", required = false) String role) {
        if (!InternalCallGuard.isAdmin(role)) {
            return forbidden();
        }
        LedgerReconciliation.Counts c = reconciliation.counts();
        return ResponseEntity.ok(Map.of("mismatch", c.mismatch(), "missing", c.missing(),
                "balance", reconciliation.balance(),
                // 주문 id 는 TSID — 브라우저(JS 숫자 53비트)로는 문자열로. [JA] 注文 id は TSID — ブラウザへは文字列で。
                "sample", reconciliation.mismatches(50).stream().map(LedgerAdminController::row).toList()));
    }

    /** 원장 없음이면 cash · deferred 가 null — Map.of 는 null 을 받지 않는다. [JA] 元帳なしなら null。 */
    private static Map<String, Object> row(LedgerReconciliation.Mismatch m) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("orderId", String.valueOf(m.orderId()));
        r.put("expected", m.expected());
        r.put("cash", m.cash());
        r.put("deferred", m.deferred());
        r.put("delivered", m.delivered());
        return r;
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new MessageResponse("관리자만 볼 수 있습니다."));
    }
}
