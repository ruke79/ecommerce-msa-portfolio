package com.project.common.logging;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import org.slf4j.Marker;
import org.slf4j.MarkerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * 로그 폭주 방어 — 로거 하나가 초당 상한을 넘겨 찍으면 넘는 줄을 버린다(docs/51 §4j).
 *
 * <p><b>왜</b> — 예외를 되풀이하는 루프 하나가 초당 수만 줄을 찍을 수 있다. 콘솔은 동기 출력이라(파드가 죽기 직전의 줄을
 * 남기려고) 요청 스레드가 그 뒤에 서고, 수집기 · Loki 의 한도를 그 서비스가 다 써 다른 서비스의 줄이 거절된다.
 *
 * <p><b>어떻게</b> — 로거 이름마다 토큰 버킷: 초당 {@code ratePerSecond} 줄, 한꺼번에는 {@code burst} 줄까지. 넘는 줄은
 * 버리고 센다. 버린 줄이 있으면 다음에 나가는 줄과 함께 <b>WARN 한 줄</b>(같은 로거 · 초당 한 번)로 몇 줄을 버렸는지 남긴다 —
 * 폭주가 있었다는 것과 그 크기는 로그에 남는다. 찍히지 않을 줄(레벨 아래 · {@code isDebugEnabled()} 같은 물음)은 몫을 쓰지 않는다.
 * {@code exclude}(쉼표로 나눈 로거 이름 · 패키지 접두사)는 세지 않는다. {@code ratePerSecond} 0 이하는 끔.
 *
 * <p>기본값(초당 500 · 버스트 2,000)은 정상 부하의 한 로거보다 넉넉하고 루프 하나보다 훨씬 작다 —
 * {@code LOG_STORM_RATE} · {@code LOG_STORM_BURST} 로 바꾼다.
 *
 * <p>[JA] ログの暴走への防御 — ロガー一つが毎秒の上限を超えて出すと、超えた行を捨てる。ロガー名ごとのトークンバケット。
 *      捨てた行があれば、次に出る行と一緒に WARN 一行(同じロガー · 毎秒一回)で数を残す。出ない行(レベル未満 ·
 *      isDebugEnabled の問い合わせ)は枠を使わない。
 */
public class LogStormFilter extends TurboFilter {

    /** 버린 수를 알리는 줄의 머리말 — 이 줄 자신은 세지 않는다. */
    // [JA] 捨てた数を知らせる行の頭書き — この行自身は数えない。
    public static final String SUMMARY_PREFIX = "로그 폭주";
    private static final Marker SUMMARY = MarkerFactory.getMarker("LOG_STORM_SUMMARY");
    private static final AtomicLong TOTAL = new AtomicLong();
    private static final long SECOND = 1_000_000_000L;

    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong suppressed = new AtomicLong();
    private final List<String> excluded = new ArrayList<>();
    private int ratePerSecond = 500;
    private int burst = 2_000;

    public LogStormFilter() {
        this(System::nanoTime);
    }

    LogStormFilter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    public void setRatePerSecond(int ratePerSecond) {
        this.ratePerSecond = ratePerSecond;
    }

    public void setBurst(int burst) {
        this.burst = burst;
    }

    /** 쉼표로 나눈 로거 이름 · 패키지 접두사 — 세지 않는다. [JA] カンマ区切りのロガー名 · パッケージ接頭辞 — 数えない。 */
    public void setExclude(String exclude) {
        excluded.clear();
        if (exclude != null) {
            for (String part : exclude.split(",")) {
                if (!part.isBlank()) {
                    excluded.add(part.trim());
                }
            }
        }
    }

    /** 이 필터가 버린 줄 수. */
    // [JA] このフィルターが捨てた行数。
    public long suppressed() {
        return suppressed.get();
    }

    /** JVM 안 모든 필터가 버린 줄 수 — 지표 {@code log.storm.suppressed} 가 읽는다. [JA] JVM 内の全フィルターが捨てた行数。 */
    public static long suppressedTotal() {
        return TOTAL.get();
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (ratePerSecond <= 0 || format == null || marker == SUMMARY || logger == null || level == null
                || !level.isGreaterOrEqual(logger.getEffectiveLevel()) || isExcluded(logger.getName())) {
            return FilterReply.NEUTRAL;   // 끔 · isXxxEnabled 물음 · 찍히지 않을 레벨 · 알림 줄 · 제외
            // [JA] 無効 · isXxxEnabled の問い合わせ · 出ないレベル · 通知行 · 除外
        }
        Bucket bucket = buckets.computeIfAbsent(logger.getName(), n -> new Bucket(Math.max(burst, 1), nanoClock.getAsLong()));
        long dropped;
        bucket.lock.lock();   // synchronized 가 아니라 — 가상 스레드가 캐리어를 붙잡지 않게(docs/75)
        // [JA] synchronized ではなく — 仮想スレッドがキャリアを掴んだままにしないように(docs/75)
        try {
            long now = nanoClock.getAsLong();
            long elapsed = now - bucket.refilledAt;
            if (elapsed > 0) {
                bucket.tokens = Math.min(Math.max(burst, 1), bucket.tokens + elapsed * (double) ratePerSecond / SECOND);
                bucket.refilledAt = now;
            }
            if (bucket.tokens < 1) {
                bucket.dropped++;
                suppressed.incrementAndGet();
                TOTAL.incrementAndGet();
                return FilterReply.DENY;
            }
            bucket.tokens -= 1;
            if (bucket.dropped == 0 || now - bucket.summarizedAt < SECOND) {
                return FilterReply.NEUTRAL;
            }
            dropped = bucket.dropped;
            bucket.dropped = 0;
            bucket.summarizedAt = now;
        } finally {
            bucket.lock.unlock();
        }
        // 잠금 밖에서 — 같은 로거로, 알림 표지를 달아(이 필터를 그냥 지난다)
        // [JA] ロックの外で — 同じロガーで、通知の印を付けて(このフィルターを素通りする)
        logger.warn(SUMMARY, SUMMARY_PREFIX + " — 이 로거의 {}줄을 버렸다(초당 상한 {}줄 · 버스트 {}줄)", dropped, ratePerSecond, burst);
        return FilterReply.NEUTRAL;
    }

    private boolean isExcluded(String name) {
        for (String prefix : excluded) {
            if (name.equals(prefix) || name.startsWith(prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    private static final class Bucket {
        final ReentrantLock lock = new ReentrantLock();
        double tokens;
        long refilledAt;
        long summarizedAt;
        long dropped;

        Bucket(double tokens, long now) {
            this.tokens = tokens;
            this.refilledAt = now;
            this.summarizedAt = now;
        }
    }
}
