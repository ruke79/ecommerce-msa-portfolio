package com.project.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 로그 폭주 방어(docs/51 §4j) — 로거 하나가 초당 상한을 넘겨 찍으면 넘는 줄을 버리고, 버린 수를 한 줄로 남긴다.
 *
 * <p>상한이 없으면 예외를 되풀이하는 루프 하나가 초당 수만 줄을 찍는다 — 콘솔은 동기 출력이라 요청 스레드가 그 뒤에 서고,
 * Loki 의 수집 한도를 그 서비스가 다 써 다른 서비스의 줄이 거절된다.
 * [JA] ログの暴走への防御 — ロガー一つが毎秒の上限を超えて出すと、超えた行を捨て、捨てた数を一行で残す。
 */
@DisplayName("로그 폭주 방어 — 로거마다 초당 상한 · 버린 수는 한 줄로")
class LogStormFilterTest {

    private final LoggerContext context = new LoggerContext();
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private Logger noisy;
    private Logger quiet;

    @BeforeEach
    void setUp() {
        lines.setContext(context);
        lines.start();
        Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
        root.setLevel(Level.INFO);
        root.addAppender(lines);
        noisy = context.getLogger("com.project.Noisy");
        quiet = context.getLogger("com.project.Quiet");
    }

    @AfterEach
    void tearDown() {
        context.stop();
    }

    private LogStormFilter install(int rate, int burst, String exclude) {
        LogStormFilter filter = new LogStormFilter(nanos::get);
        filter.setContext(context);
        filter.setRatePerSecond(rate);
        filter.setBurst(burst);
        filter.setExclude(exclude);
        filter.start();
        context.addTurboFilter(filter);
        return filter;
    }

    private long count(String loggerName) {
        return lines.list.stream().filter(e -> e.getLoggerName().equals(loggerName)
                && !e.getFormattedMessage().startsWith(LogStormFilter.SUMMARY_PREFIX)).count();
    }

    @Test
    @DisplayName("대조 — 상한이 없으면 루프 하나가 찍는 줄이 모두 나간다(5만 줄)")
    void withoutTheFilterEveryLineIsWritten() {
        for (int i = 0; i < 50_000; i++) {
            noisy.error("결제 응답 처리 실패 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(50_000);
    }

    @Test
    @DisplayName("🔴 같은 순간의 5만 줄은 버스트만큼만 나간다 — 다른 로거는 영향 없다, 버린 수를 센다")
    void aStormIsCappedPerLogger() {
        LogStormFilter filter = install(100, 300, "");
        for (int i = 0; i < 50_000; i++) {
            noisy.error("결제 응답 처리 실패 {}", i);
        }
        quiet.info("다른 로거의 한 줄");

        assertThat(count("com.project.Noisy")).isEqualTo(300);
        assertThat(count("com.project.Quiet")).isEqualTo(1);
        assertThat(filter.suppressed()).isEqualTo(49_700);
        assertThat(LogStormFilter.suppressedTotal()).isGreaterThanOrEqualTo(49_700);
    }

    @Test
    @DisplayName("🔴 시간이 지나면 초당 상한만큼 다시 나가고, 버린 수를 WARN 한 줄로 남긴다(초당 한 번)")
    void refillsAndLeavesASummary() {
        install(100, 300, "");
        for (int i = 0; i < 1_000; i++) {
            noisy.error("실패 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(300);

        nanos.addAndGet(1_000_000_000L);            // 1초 뒤 — 100줄만큼 채워진다
        // [JA] 1 秒後 — 100 行分だけ補充される
        for (int i = 0; i < 1_000; i++) {
            noisy.error("실패 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(400);

        var summaries = lines.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith(LogStormFilter.SUMMARY_PREFIX)).toList();
        assertThat(summaries).as("1초 뒤 처음 나간 줄과 함께 한 번").hasSize(1);
        assertThat(summaries.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(summaries.get(0).getLoggerName()).isEqualTo("com.project.Noisy");
        assertThat(summaries.get(0).getFormattedMessage()).contains("700");

        nanos.addAndGet(10_000_000_000L);           // 오래 쉬어도 버스트를 넘겨 쌓이지 않는다
        // [JA] 長く休んでもバーストを超えて貯まらない
        for (int i = 0; i < 1_000; i++) {
            noisy.error("실패 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(700);
    }

    @Test
    @DisplayName("🔴 폭주가 이어지는 동안 알림 줄은 초당 한 번 — 나가는 줄마다 붙으면 알림이 폭주를 두 배로 만든다")
    void theSummaryItselfIsRateLimited() {
        install(100, 300, "");
        for (int i = 0; i < 1_000; i++) {
            noisy.error("실패 {}", i);
        }
        // 10ms 마다 다섯 줄씩 3초 — 틈마다 한 줄만 나가고 넷은 버려진다
        // [JA] 10ms ごとに 5 行ずつ 3 秒 — 隙間ごとに 1 行だけ出て 4 行は捨てられる
        for (int tick = 0; tick < 300; tick++) {
            nanos.addAndGet(10_000_000L);
            for (int i = 0; i < 5; i++) {
                noisy.error("실패 {}", i);
            }
        }
        long summaries = lines.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith(LogStormFilter.SUMMARY_PREFIX)).count();
        assertThat(count("com.project.Noisy")).isEqualTo(600);
        assertThat(summaries).as("3초 동안 세 번").isEqualTo(3);
    }

    @Test
    @DisplayName("🔴 찍히지 않을 줄(레벨 아래 · isDebugEnabled 물음)은 몫을 쓰지 않는다")
    void disabledLevelsDoNotSpendTheBudget() {
        install(100, 300, "");
        for (int i = 0; i < 10_000; i++) {
            noisy.debug("디버그 {}", i);
            noisy.isInfoEnabled();
        }
        for (int i = 0; i < 300; i++) {
            noisy.info("정상 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(300);
        assertThat(noisy.isInfoEnabled()).as("물음에는 늘 레벨대로 답한다").isTrue();
    }

    @Test
    @DisplayName("🔴 버린 수는 지표 log.storm.suppressed 로 나간다 — 기동 때부터 있다")
    void suppressedLinesAreExposedAsAMetric() {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        new LogStormMetrics(registry).registerAlertCounters();
        var counter = registry.get(LogStormMetrics.SUPPRESSED).functionCounter();
        double before = counter.count();

        install(100, 300, "");
        for (int i = 0; i < 1_000; i++) {
            noisy.error("실패 {}", i);
        }
        assertThat(counter.count() - before).isEqualTo(700.0);
    }

    @Test
    @DisplayName("🔴 제외 목록의 로거는 세지 않는다 · 상한 0 은 끔")
    void excludedLoggersAndTheOffSwitch() {
        install(100, 300, "com.project.Quiet, com.project.audit");
        for (int i = 0; i < 2_000; i++) {
            quiet.info("제외 {}", i);
            context.getLogger("com.project.audit.Trail").info("감사 {}", i);
            context.getLogger("com.project.auditx.Other").info("이름만 비슷 {}", i);
        }
        assertThat(count("com.project.Quiet")).isEqualTo(2_000);
        assertThat(count("com.project.audit.Trail")).isEqualTo(2_000);
        assertThat(count("com.project.auditx.Other")).as("접두사는 패키지 경계에서 끊는다").isEqualTo(300);

        context.resetTurboFilterList();
        lines.list.clear();
        install(0, 300, "");
        for (int i = 0; i < 2_000; i++) {
            noisy.info("꺼짐 {}", i);
        }
        assertThat(count("com.project.Noisy")).isEqualTo(2_000);
    }
}
