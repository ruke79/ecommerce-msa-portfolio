package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.project.catalog_service.dto.HomeDtos.HomeSectionView;
import com.project.catalog_service.dto.HomeDtos.HomeView;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * 가상 스레드(docs/75 §5)에서 첫 화면 캐시를 다시 만드는 동안 캐리어 스레드가 붙잡히지 않는다 — JFR 의 {@code jdk.VirtualThreadPinned}
 * 사건으로 잰다.
 *
 * <p>다시 만들기는 DB 를 읽는다(여기서는 50ms 잠으로 흉내). {@code synchronized} 였다면 JDK 21 은 그 안에서 막힌 가상 스레드와
 * 그 모니터를 기다리는 가상 스레드가 캐리어를 붙잡고 사건을 남긴다 — 1 코어 파드는 캐리어가 하나라 그동안 파드 전체가 멈춘다.
 * {@code ReentrantLock} 이면 가상 스레드만 내려놓아 사건이 없다.
 *
 * <p>[JA] 仮想スレッドでトップ画面キャッシュの再構築中にキャリアが止まらない — JFR の jdk.VirtualThreadPinned で測る。
 */
@DisplayName("HomeViewCache — 가상 스레드에서 다시 만드는 동안 pinning 없음(JFR, docs/75 §5)")
class HomeViewCachePinningTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("🔴 가상 스레드 여덟이 만료된 캐시를 함께 부르고 하나가 DB(50ms)를 읽는 동안 — jdk.VirtualThreadPinned 0건, 다시 만들기는 한 번")
    void rebuildDoesNotPinCarrierThreads() throws Exception {
        HomeSectionService sections = mock(HomeSectionService.class);
        HomeView view = new HomeView(List.of(new HomeSectionView(1L, "t", "grid", null, null, List.of())));
        when(sections.home()).thenAnswer(inv -> {
            Thread.sleep(50);   // DB 읽기 흉내 — 가상 스레드가 여기서 막힌다
            // [JA] DB 読み取りのまね — 仮想スレッドはここでブロックする
            return view;
        });
        HomeViewCache cache = new HomeViewCache(sections, Duration.ofSeconds(30), new SimpleMeterRegistry(), Clock.systemUTC());

        Path jfr = tmp.resolve("pinning.jfr");
        try (Recording rec = new Recording()) {
            rec.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO).withStackTrace();
            rec.start();
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HomeView>> results = new ArrayList<>();
            try (ExecutorService vts = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 8; i++) {
                    results.add(vts.submit(() -> {
                        go.await();
                        return cache.get();
                    }));
                }
                go.countDown();
                for (Future<HomeView> f : results) {
                    assertThat(f.get(10, TimeUnit.SECONDS)).isSameAs(view);
                }
            }
            rec.stop();
            rec.dump(jfr);
        }
        List<RecordedEvent> pinned = RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals("jdk.VirtualThreadPinned")).toList();
        assertThat(pinned).as("synchronized 안의 I/O · 모니터 대기는 캐리어를 붙잡는다 — ReentrantLock 이어야 한다").isEmpty();
        org.mockito.Mockito.verify(sections, org.mockito.Mockito.times(1)).home();
        assertThat(Files.size(jfr)).isPositive();
    }
}
