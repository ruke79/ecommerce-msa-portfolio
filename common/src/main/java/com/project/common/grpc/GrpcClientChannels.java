package com.project.common.grpc;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import lombok.extern.slf4j.Slf4j;

/**
 * gRPC 클라이언트 채널의 로드 밸런싱 (docs/66 §11-9).
 *
 * <p><b>왜 필요한가.</b> gRPC 는 HTTP/2 연결 하나를 오래 쓰고 그 위에 호출을 다중화한다. ClusterIP Service 뒤에서는 연결이
 * <b>처음 붙은 파드 하나에 고정</b>되므로, 대상이 2개 + HPA 여도 한 파드만 일한다 — 늘려도 부하가 나뉘지 않고, 늘린 파드가
 * 노는 사이 붙어 있는 파드만 더 느려진다. HTTP(Feign)에서는 호출마다 연결을 고르니 이런 일이 없다.
 *
 * <p><b>고치는 법.</b> ① 대상을 <b>headless Service</b>(clusterIP: None)로 둬서 DNS 가 Service 하나의 주소가 아니라 파드
 * 주소들을 돌려주게 하고, ② 클라이언트 정책을 {@code round_robin} 으로 둬서 주소마다 연결(subchannel)을 열고 호출을 돌린다.
 * 인증서 검증은 파드 주소가 아니라 <b>채널의 authority</b>(대상 호스트 이름)로 하므로, 그 headless 이름이 서버 인증서의
 * dnsNames(k8s/96)에 있어야 한다.
 *
 * <p><b>⚠️ 늘어난 파드는 저절로 들어오지 않는다.</b> grpc-java 의 DNS 리졸버는 주기적으로 다시 풀지 않는다 — 다시 푸는 것은
 * 연결이 끊겨 LB 정책이 요청할 때뿐이다. 그래서 <b>줄어든 파드는 곧</b>(연결이 끊긴다) 빠지지만, <b>HPA 가 늘린 파드는
 * 아무 연결도 끊기지 않아 영영 트래픽을 못 받는다</b> — 늘리는 까닭이 부하를 나누는 것인데 나뉘지 않는다. 그래서
 * {@link #rediscover}(기본 60초)로 주기마다 채널을 idle 로 보내 다음 호출이 이름을 다시 풀게 한다. 값은
 * {@code *.grpc.refresh-ms}(0 이면 끔).
 */
// [JA] gRPC クライアントチャネルのロードバランシング。HTTP/2 の接続はひとつを長く使うので、ClusterIP Service の後ろでは
//      最初に繋がったポッドに固定される — headless Service(clusterIP: None)と round_robin でポッドごとに接続を開く。
//      証明書の検証はポッドのアドレスではなくチャネルの authority(宛先のホスト名)で行うので、その名前が k8s/96 の
//      dnsNames に要る。⚠️ grpc-java の DNS リゾルバは定期的に引き直さない(接続が切れたときだけ)ため、HPA が増やした
//      ポッドは何も切れず永遠にトラフィックを受け取らない — rediscover(既定 60 秒)で周期ごとに idle に送って引き直させる。
@Slf4j
public final class GrpcClientChannels {

    /** 주소마다 연결을 열고 호출을 돌린다 — headless Service 와 짝이다(혼자서는 주소가 하나뿐이라 뜻이 없다). */
    // [JA] アドレスごとに接続を開いて呼び出しを回す — headless Service と対になる。
    public static final String POLICY = "round_robin";

    private GrpcClientChannels() {
    }

    /** {@link #POLICY} 를 건 채널 빌더. 두 전송 설정이 같은 정책을 쓰도록 여기 하나로 둔다(가드 B-73 ⑥ 이 읽는다). */
    // [JA] POLICY を設定したチャネルビルダー。ふたつの伝送設定が同じ方針を使うようここにひとつだけ置く(ガード B-73 ⑥)。
    public static NettyChannelBuilder balanced(String target) {
        return NettyChannelBuilder.forTarget(target).defaultLoadBalancingPolicy(POLICY);
    }

    /**
     * 주기마다 채널을 idle 로 보내 <b>다음 호출이 DNS 를 다시 풀게</b> 한다 — HPA 가 늘린 파드가 들어오는 유일한 길이다.
     *
     * <p>진행 중인 호출은 영향받지 않는다({@code enterIdle} 의 계약). 값은 그 주기의 첫 호출 하나에 연결 수립(mTLS 악수)이
     * 붙는 것 — 60초에 한 번, 클러스터 안이라 수 ms ~ 수십 ms 다. 기한(3초)에 견준다.
     *
     * @param everyMillis 0 이하면 아무것도 하지 않는다(끔) — 돌려주는 것은 닫아도 되는 빈 객체다
     */
    // [JA] 周期ごとにチャネルを idle に送り、次の呼び出しで DNS を引き直させる — HPA が増やしたポッドが入る唯一の道。
    //      進行中の呼び出しは影響を受けない(enterIdle の契約)。0 以下なら何もしない。
    public static AutoCloseable rediscover(ManagedChannel channel, long everyMillis, String what) {
        Objects.requireNonNull(channel, "channel");
        if (everyMillis <= 0) {
            log.info("{} gRPC 이름 다시 풀기: 끔 — HPA 가 늘린 파드는 트래픽을 받지 못한다", what);
            return () -> {
            };
        }
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "grpc-rediscover-" + what);
            t.setDaemon(true);   // 종료를 막지 않는다 [JA] 終了を妨げない
            return t;
        });
        ticker.scheduleWithFixedDelay(() -> {
            try {
                channel.enterIdle();
            } catch (RuntimeException e) {   // 티커가 죽으면 조용히 멈춘다 [JA] ティッカーが死ぬと静かに止まる
                log.warn("{} gRPC 이름 다시 풀기 실패: {}", what, e.toString());
            }
        }, everyMillis, everyMillis, TimeUnit.MILLISECONDS);
        log.info("{} gRPC 이름 다시 풀기: {}ms 마다", what, everyMillis);
        return ticker::shutdownNow;
    }
}
