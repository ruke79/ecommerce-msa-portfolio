package com.project.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.EquivalentAddressGroup;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.Server;
import io.grpc.ServerCallHandler;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;

/**
 * gRPC 클라이언트 채널의 로드 밸런싱(docs/66 §11-9).
 *
 * <p>확인하는 것: ① {@code round_robin} 이 주소들에 호출을 나눈다 ② <b>정책이 없으면 한 주소에 고정된다</b>(고치려는 바로 그
 * 증상 — 이 대조가 없으면 ① 이 통과해도 정책 덕인지 알 수 없다) ③ 이름 다시 풀기가 채널을 idle 로 보내고 그 뒤에도 호출이
 * 된다 ④ 끄면 아무것도 하지 않는다 ⑤ 닫으면 티커가 선다.
 *
 * <p>실제 Netty 서버 둘을 띄우고, 두 주소를 돌려주는 이름 리졸버를 끼운다 — 클러스터의 headless Service 가 하는 일이다.
 */
// [JA] gRPC クライアントチャネルのロードバランシング。実際の Netty サーバーを二つ立て、二つのアドレスを返す
//      ネームリゾルバを挿す — クラスタの headless Service がすることである。
public class GrpcClientChannelsTest {

    /** 어디에 닿았는지만 돌려주는 가장 작은 메서드(proto 없이). [JA] どこに届いたかだけ返す最小のメソッド。 */
    private static final MethodDescriptor<String, String> ECHO = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Who/Am")
            .setRequestMarshaller(StringMarshaller.INSTANCE)
            .setResponseMarshaller(StringMarshaller.INSTANCE)
            .build();

    private static Server server(String name, AtomicInteger calls) throws Exception {
        ServerCallHandler<String, String> handler = ServerCalls.asyncUnaryCall((req, obs) -> {
            calls.incrementAndGet();
            obs.onNext(name);
            obs.onCompleted();
        });
        ServerServiceDefinition service = ServerServiceDefinition.builder("test.Who")
                .addMethod(ServerMethodDefinition.create(ECHO, handler)).build();
        return NettyServerBuilder.forPort(0).addService(service).build().start();
    }

    /** 두 주소를 늘 그대로 돌려주는 리졸버 — 운영에서는 headless Service 의 DNS 가 파드 주소들을 돌려준다. */
    // [JA] ふたつのアドレスをそのまま返すリゾルバ。
    private static NameResolverProvider twoAddresses(String scheme, List<SocketAddress> addresses) {
        return new NameResolverProvider() {
            @Override
            public String getDefaultScheme() {
                return scheme;
            }

            @Override
            protected boolean isAvailable() {
                return true;
            }

            @Override
            protected int priority() {
                return 5;
            }

            @Override
            public NameResolver newNameResolver(java.net.URI target, NameResolver.Args args) {
                if (!scheme.equals(target.getScheme())) {
                    return null;
                }
                return new NameResolver() {
                    @Override
                    public String getServiceAuthority() {
                        return "test-authority";
                    }

                    @Override
                    public void start(Listener2 listener) {
                        listener.onResult(ResolutionResult.newBuilder()
                                .setAddresses(addresses.stream().map(EquivalentAddressGroup::new).toList()).build());
                    }

                    @Override
                    public void shutdown() {
                    }
                };
            }
        };
    }

    private static String call(Channel channel) {
        ClientCall<String, String> c = channel.newCall(ECHO, CallOptions.DEFAULT);
        return ClientCalls.blockingUnaryCall(c, "who");
    }

    @Test
    @DisplayName("🔴 round_robin 이 파드들에 호출을 나눈다 — 정책이 없으면 처음 붙은 하나에 고정된다(대조)")
    void spreadsAcrossAddresses() throws Exception {
        AtomicInteger a = new AtomicInteger();
        AtomicInteger b = new AtomicInteger();
        Server sa = server("a", a);
        Server sb = server("b", b);
        String scheme = "lbtest" + System.nanoTime();
        List<SocketAddress> addresses = List.of(new InetSocketAddress("127.0.0.1", sa.getPort()),
                new InetSocketAddress("127.0.0.1", sb.getPort()));
        NameResolverProvider provider = twoAddresses(scheme, addresses);
        NameResolverRegistry.getDefaultRegistry().register(provider);
        ManagedChannel balanced = null;
        ManagedChannel plain = null;
        try {
            balanced = GrpcClientChannels.balanced(scheme + ":///two").usePlaintext().build();
            for (int i = 0; i < 10; i++) {
                call(balanced);
            }
            assertThat(a.get()).as("정책을 걸었는데 a 가 아무것도 받지 못했다").isPositive();
            assertThat(b.get()).as("정책을 걸었는데 b 가 아무것도 받지 못했다 — 연결이 한 파드에 고정됐다").isPositive();
            assertThat(a.get() + b.get()).isEqualTo(10);

            // 대조 — 정책 없이(기본 pick_first) 같은 주소들로 부르면 한쪽만 받는다. 이것이 고치려는 증상이다.
            // [JA] 対照 — 方針なし(既定の pick_first)では片方しか受け取らない。これが直したい症状である。
            a.set(0);
            b.set(0);
            plain = NettyChannelBuilder.forTarget(scheme + ":///two").usePlaintext().build();
            for (int i = 0; i < 10; i++) {
                call(plain);
            }
            assertThat(a.get() == 0 || b.get() == 0)
                    .as("정책 없이도 나뉘었다면 이 검사(와 §11-9 의 전제)가 낡은 것이다 — a=%d b=%d", a.get(), b.get()).isTrue();
        } finally {
            shutdown(balanced);
            shutdown(plain);
            NameResolverRegistry.getDefaultRegistry().deregister(provider);
            sa.shutdownNow();
            sb.shutdownNow();
        }
    }

    @Test
    @DisplayName("이름 다시 풀기는 채널을 idle 로 보내고, 그 뒤에도 호출이 된다(늘어난 파드가 들어오는 길)")
    void rediscoverGoesIdle() throws Exception {
        AtomicInteger a = new AtomicInteger();
        Server sa = server("a", a);
        String scheme = "lbtest" + System.nanoTime();
        NameResolverProvider provider = twoAddresses(scheme,
                List.of(new InetSocketAddress("127.0.0.1", sa.getPort())));
        NameResolverRegistry.getDefaultRegistry().register(provider);
        ManagedChannel channel = GrpcClientChannels.balanced(scheme + ":///one").usePlaintext().build();
        AutoCloseable ticker = () -> { };
        try {
            call(channel);
            assertThat(channel.getState(false)).isEqualTo(ConnectivityState.READY);
            // 티커는 READY 를 본 뒤에 켠다 — 먼저 켜면 바쁜 러너에서 확인 전에 이미 idle 이 된다(2026-12-29 CI).
            // [JA] ティッカーは READY を確かめてから動かす — 先に動かすと混んだランナーで確認前に idle になる。
            ticker = GrpcClientChannels.rediscover(channel, 50, "시험");

            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (channel.getState(false) != ConnectivityState.IDLE && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            assertThat(channel.getState(false)).as("티커가 채널을 idle 로 보내지 않았다 — 이름을 다시 풀지 않는다")
                    .isEqualTo(ConnectivityState.IDLE);

            int before = a.get();
            assertThat(call(channel)).isEqualTo("a");   // idle 뒤에도 된다 [JA] idle のあとも通る
            assertThat(a.get()).isEqualTo(before + 1);
        } finally {
            ticker.close();
            shutdown(channel);
            NameResolverRegistry.getDefaultRegistry().deregister(provider);
            sa.shutdownNow();
        }
    }

    @Test
    @DisplayName("끄면(0) 티커를 만들지 않는다 — 채널은 그대로 쓰인다")
    void rediscoverOff() throws Exception {
        AtomicInteger a = new AtomicInteger();
        Server sa = server("a", a);
        String scheme = "lbtest" + System.nanoTime();
        NameResolverProvider provider = twoAddresses(scheme,
                List.of(new InetSocketAddress("127.0.0.1", sa.getPort())));
        NameResolverRegistry.getDefaultRegistry().register(provider);
        ManagedChannel channel = GrpcClientChannels.balanced(scheme + ":///one").usePlaintext().build();
        try (AutoCloseable off = GrpcClientChannels.rediscover(channel, 0, "시험")) {
            call(channel);
            Thread.sleep(200);
            assertThat(channel.getState(false)).as("끈 티커가 돌았다").isEqualTo(ConnectivityState.READY);
        } finally {
            shutdown(channel);
            NameResolverRegistry.getDefaultRegistry().deregister(provider);
            sa.shutdownNow();
        }
    }

    @Test
    @DisplayName("닫으면 티커가 선다 — 스레드는 데몬이라 종료를 막지 않는다")
    void rediscoverStops() throws Exception {
        AtomicInteger a = new AtomicInteger();
        Server sa = server("a", a);
        String scheme = "lbtest" + System.nanoTime();
        NameResolverProvider provider = twoAddresses(scheme,
                List.of(new InetSocketAddress("127.0.0.1", sa.getPort())));
        NameResolverRegistry.getDefaultRegistry().register(provider);
        ManagedChannel channel = GrpcClientChannels.balanced(scheme + ":///one").usePlaintext().build();
        try {
            AutoCloseable ticker = GrpcClientChannels.rediscover(channel, 50, "시험정지");
            Thread.sleep(150);
            assertThat(Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> "grpc-rediscover-시험정지".equals(t.getName())).findFirst())
                    .hasValueSatisfying(t -> assertThat(t.isDaemon()).as("티커 스레드가 데몬이 아니다").isTrue());
            ticker.close();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < until && Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> "grpc-rediscover-시험정지".equals(t.getName()))) {
                Thread.sleep(20);
            }
            assertThat(Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> "grpc-rediscover-시험정지".equals(t.getName()))).as("닫았는데 티커 스레드가 남았다")
                    .isFalse();
        } finally {
            shutdown(channel);
            NameResolverRegistry.getDefaultRegistry().deregister(provider);
            sa.shutdownNow();
        }
    }

    private static void shutdown(ManagedChannel channel) throws InterruptedException {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** 문자열 마샬러 — proto 없이 가장 작은 메서드를 만들기 위한 것. [JA] proto 無しで最小のメソッドを作るための marshaller。 */
    private enum StringMarshaller implements MethodDescriptor.Marshaller<String> {
        INSTANCE;

        @Override
        public java.io.InputStream stream(String value) {
            return new java.io.ByteArrayInputStream(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public String parse(java.io.InputStream stream) {
            try {
                return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
