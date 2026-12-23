package com.project.common.grpc;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import org.springframework.context.SmartLifecycle;

import io.grpc.Server;

/**
 * gRPC 서버를 스프링 수명에 묶는다 — 컨텍스트가 뜰 때 열고, 닫힐 때 <b>진행 중인 호출을 기다렸다가</b>(최대 10초) 닫는다(docs/66).
 *
 * <p>Tomcat 의 graceful shutdown 과 같은 단계({@link SmartLifecycle})에서 멈추므로, 배포 중 롤링 교체에 진행 중인 내부 호출이 끊기지 않는다.
 *
 * <p>서버를 만드는 일이 실패하면 <b>기동을 멈춘다</b> — 포트 충돌 · 키스토어 비밀번호 틀림은 조용히 넘길 일이 아니다. 다만 {@link ServerFactory}
 * 가 {@code null} 을 돌려주면 "일부러 띄우지 않는다" 는 뜻이라 그대로 둔다(예: enforce 인데 TLS 가 없을 때 — HTTP 입구는 그대로 돈다).
 *
 * <p>재고 예약(catalog) · 쿠폰 견적(coupon) 두 서버가 같은 것을 쓴다.
 */
// [JA] gRPC サーバーを Spring のライフサイクルに結ぶ — 起動時に開き、終了時は進行中の呼び出しを待って(最大 10 秒)閉じる。
//      ServerFactory が null を返したら「わざと起動しない」の意味でそのままにする。在庫予約(catalog)とクーポン見積(coupon)が共用。
public final class GrpcServerLifecycle implements SmartLifecycle {

    /** 서버를 만드는 일. {@code null} 을 돌려주면 "띄우지 않는다". */
    // [JA] サーバーを作る仕事。null を返したら「起動しない」の意味。
    @FunctionalInterface
    public interface ServerFactory {
        Server start() throws Exception;
    }

    private final String what;
    private final ServerFactory factory;
    private volatile Server server;
    private volatile boolean running;

    /** @param what 오류 메시지에 쓸 이름(예: "재고 예약"). */
    // [JA] what はエラーメッセージに使う名前(例:「在庫予約」)。
    public GrpcServerLifecycle(String what, ServerFactory factory) {
        this.what = what;
        this.factory = factory;
    }

    @Override
    public void start() {
        try {
            server = factory.start();
        } catch (IOException e) {
            throw new IllegalStateException(what + " gRPC 서버를 열지 못했다(포트?) — " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalStateException(what + " gRPC 서버 설정 오류(TLS 키스토어 · CA?) — " + e.getClass().getSimpleName(), e);
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        Server s = server;
        if (s == null) {
            return;
        }
        s.shutdown();
        try {
            if (!s.awaitTermination(10, TimeUnit.SECONDS)) {
                s.shutdownNow();
            }
        } catch (InterruptedException e) {
            s.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 실제로 열린 포트(테스트 — 0 으로 열었을 때). 서버를 띄우지 않았으면 -1. */
    // [JA] 実際に開いたポート(テスト — 0 で開いたとき)。サーバーを起動しなかったら -1。
    public int port() {
        Server s = server;
        return s == null ? -1 : s.getPort();
    }
}
