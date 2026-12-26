package com.project.userservice.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.project.common.feign.UpstreamCircuitBreakers;
import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.client.OrderServiceClient;
import com.project.userservice.client.NotificationServiceClient;

import feign.FeignException;
import feign.Request;
import feign.RetryableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 나머지 Feign 경로의 서킷 브레이커(docs/101 §7) — 설정이 만드는 빈이 정말 브레이커를 지나는가.
 *
 * <p>감싸기 전에는 상대가 아플 때 호출마다 읽기 상한(5초)을 기다렸다 — 요청 스레드가 그만큼 묶인다. 감싼 뒤에는 열 번의 실패 뒤
 * 열한 번째부터 상대에 닿지 않고 바로 실패한다. 4xx 는 상대가 건강하게 거절한 것이라 열지 않는다.
 * [JA] 残りの Feign 経路のサーキットブレーカー — 設定が作るビーンが本当にブレーカーを通るか。包む前は相手が不調のとき
 *      呼び出しごとに読み取り上限(5 秒)を待っていた。包んだ後は 10 回の失敗のあと 11 回目から相手に届かずすぐ失敗する。
 */
@DisplayName("user-service — 나머지 Feign 경로의 서킷 브레이커")
class UpstreamCircuitBreakerConfigTest {

    private static final Request REQ = Request.create(Request.HttpMethod.GET, "http://x/y", Map.of(), new byte[0],
            StandardCharsets.UTF_8, null);

    static Stream<Arguments> clients() {
        UpstreamCircuitBreakerConfig config = new UpstreamCircuitBreakerConfig();
        return Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("user-catalog", CatalogServiceClient.class,
                        (java.util.function.BiFunction<Object, MeterRegistry, Object>) (raw, m) -> config.catalogServiceClientWithBreaker((CatalogServiceClient) raw, m)),
                org.junit.jupiter.params.provider.Arguments.of("user-order", OrderServiceClient.class,
                        (java.util.function.BiFunction<Object, MeterRegistry, Object>) (raw, m) -> config.orderServiceClientWithBreaker((OrderServiceClient) raw, m)),
                org.junit.jupiter.params.provider.Arguments.of("user-notification", NotificationServiceClient.class,
                        (java.util.function.BiFunction<Object, MeterRegistry, Object>) (raw, m) -> config.notificationServiceClientWithBreaker((NotificationServiceClient) raw, m)));
    }

    /** 모든 메서드가 같은 예외를 던지는 가짜 Feign 클라이언트 — 닿은 횟수를 센다. [JA] すべてのメソッドが同じ例外を投げる偽クライアント。 */
    private static Object failing(Class<?> type, AtomicInteger reached, RuntimeException failure) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (p, m, a) -> {
            if (m.getDeclaringClass() == Object.class) {
                return m.getName().equals("toString") ? "raw" : m.getName().equals("hashCode") ? (Object) 1 : (Object) (p == a[0]);
            }
            reached.incrementAndGet();
            throw failure;
        });
    }

    private static Throwable call(Object client, Method method) {
        Object[] args = new Object[method.getParameterCount()];
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < args.length; i++) {
            args[i] = types[i].isPrimitive() ? java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(types[i], 1), 0) : null;
        }
        try {
            method.invoke(client, args);
            return null;
        } catch (java.lang.reflect.InvocationTargetException e) {
            return e.getCause();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Method anyMethod(Class<?> type) {
        return Stream.of(type.getDeclaredMethods()).filter(m -> !m.isDefault() && !m.isSynthetic()
                && !java.lang.reflect.Modifier.isStatic(m.getModifiers())).findFirst().orElseThrow();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("clients")
    @DisplayName("🔴 상대가 닿지 않으면 열 번 뒤 열린다 — 열한 번째부터는 상대에 닿지 않고 바로 실패, 상태 지표가 1")
    void opensAfterUpstreamFailures(String name, Class<?> type, BiFunction<Object, MeterRegistry, Object> bean) {
        AtomicInteger reached = new AtomicInteger();
        MeterRegistry meters = new SimpleMeterRegistry();
        Object client = bean.apply(failing(type, reached,
                new RetryableException(-1, "timeout", Request.HttpMethod.GET, (Long) null, REQ)), meters);
        assertThat(client.toString()).startsWith("CircuitBreaker(");
        Method method = anyMethod(type);

        for (int i = 0; i < 10; i++) {
            assertThat(call(client, method)).as("원래 예외 그대로").isInstanceOf(RetryableException.class);
        }
        assertThat(call(client, method)).isInstanceOf(CallNotPermittedException.class);
        assertThat(call(client, method)).isInstanceOf(CallNotPermittedException.class);

        assertThat(reached.get()).as("열린 뒤에는 상대에 닿지 않는다").isEqualTo(10);
        assertThat(meters.get(UpstreamCircuitBreakers.STATE_METRIC).tag("name", name).gauge().value()).isEqualTo(1.0);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("clients")
    @DisplayName("🔴 4xx 는 아무리 많아도 열지 않는다 — 상대는 건강하다")
    void clientErrorsDoNotOpen(String name, Class<?> type, BiFunction<Object, MeterRegistry, Object> bean) {
        AtomicInteger reached = new AtomicInteger();
        MeterRegistry meters = new SimpleMeterRegistry();
        FeignException notFound = FeignException.errorStatus("Client#get", feign.Response.builder().status(404).reason("r")
                .request(REQ).headers(Map.of()).build());
        Object client = bean.apply(failing(type, reached, notFound), meters);
        Method method = anyMethod(type);

        for (int i = 0; i < 25; i++) {
            assertThat(call(client, method)).isInstanceOf(FeignException.NotFound.class);
        }
        assertThat(reached.get()).isEqualTo(25);
        assertThat(meters.get(UpstreamCircuitBreakers.STATE_METRIC).tag("name", name).gauge().value()).isZero();
    }
}
