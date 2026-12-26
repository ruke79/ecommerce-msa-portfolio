package com.project.common.logging;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;

/**
 * 로그 폭주 방어가 버린 줄 수 — 경보 {@code LogStormSuppressed}(observability/alert-rules.yml)가 {@code increase()} 로 본다(docs/51 §4j).
 *
 * <p>기동 때 0 으로 만든다(B-101) — 첫 폭주에서 생기면 Prometheus 가 처음 보는 값이 이미 수천이라 {@code increase()} 가 0 이다.
 * 값은 {@link LogStormFilter#suppressedTotal()} 을 읽는다 — 필터는 logback 이 만들어 스프링 빈이 아니다.
 *
 * <p>[JA] ログ暴走の防御が捨てた行数 — 起動時に 0 で作る(B-101)。値はフィルターの静的な合計を読む(フィルターは logback が作り、Spring のビーンではない)。
 */
public class LogStormMetrics {

    static final String SUPPRESSED = "log.storm.suppressed";

    private final MeterRegistry meters;

    public LogStormMetrics(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    public void registerAlertCounters() {
        if (meters == null) {
            return;   // 지표가 없는 서비스 — 세지 않는다
            // [JA] 指標のないサービス — 数えない
        }
        FunctionCounter.builder(SUPPRESSED, LogStormFilter.class, type -> LogStormFilter.suppressedTotal())
                .description("초당 상한을 넘겨 버린 로그 줄 수 — docs/51 §4j").register(meters);
    }
}
