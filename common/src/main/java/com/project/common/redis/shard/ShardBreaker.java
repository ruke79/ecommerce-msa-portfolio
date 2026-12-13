package com.project.common.redis.shard;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 캐시 샤드 하나의 차단기(docs/120 §4-1) — 연속 실패 {@value #FAILURES} 회면 {@value #OPEN_SECONDS}초 열린다. 열린 동안 그 샤드에는
 * 묻지 않고 '없음'으로 바로 답한다 — 명령 상한 1초 × 요청마다를 막는다. 시간이 지나면 다음 요청 하나로 다시 본다(성공하면 닫힘).
 *
 * <p>장애 샤드를 링에서 빼지 않는다(자동 빼기 없음, §4-5) — 빼면 그 몫이 다른 샤드로 옮았다가 돌아올 때 옛 값이 다시 보인다(DDIA 7장 —
 * 자동 재균형 + 자동 장애 감지의 연쇄).
 *
 * <p>[JA] シャード一つのブレーカー — 連続 5 回失敗で 30 秒開き、その間は問い合わせず「なし」と即答する。リングからは外さない。
 */
public final class ShardBreaker {

    static final int FAILURES = 5;
    static final int OPEN_SECONDS = 30;

    private final LongSupplier nanoTime;
    private final AtomicInteger consecutive = new AtomicInteger();
    private final AtomicLong openUntil = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong opened = new AtomicLong();

    public ShardBreaker(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** 이 샤드에 물어도 되는가 — 열린 동안 false. */
    // [JA] このシャードに問い合わせてよいか — 開いている間は false。
    public boolean allow() {
        long until = openUntil.get();
        return until == Long.MIN_VALUE || nanoTime.getAsLong() - until >= 0;
    }

    public void success() {
        consecutive.set(0);
        openUntil.set(Long.MIN_VALUE);
    }

    public void failure() {
        if (consecutive.incrementAndGet() >= FAILURES) {
            // 다시 보는 요청이 또 실패하면 곧바로 다시 30초(연속 수는 문턱에 남아 있다)
            // [JA] 再確認の要求がまた失敗すればすぐにまた 30 秒(連続数は閾値に残っている)
            openUntil.set(nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(OPEN_SECONDS));
            opened.incrementAndGet();
        }
    }

    public boolean isOpen() {
        return !allow();
    }

    /** 열린 횟수(지표). */
    // [JA] 開いた回数(指標)。
    public long openedCount() {
        return opened.get();
    }
}
