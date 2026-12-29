package com.project.userservice.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * 로그인 세션 기록에는 만료가 있고, 그 길이는 리프레시 토큰 수명 설정에서 온다.
 *
 * <p>만료가 없으면 로그아웃하지 않고 떠난 사람의 기록이 영원히 남아, 혼자 쓰는 사람에게 "다중 로그인" 을 경고한다. 어느 메서드로
 * 만료를 거는지(밀리초 · Duration)는 상관하지 않는다 — Redis 에 만료 없는 쓰기가 나가지 않는 것만 본다.
 *
 * <p>[JA] ログインセッションの記録には期限があり、その長さはリフレッシュトークンの寿命の設定から来る。期限がないと、ログアウトせずに
 * 離れた人の記録が残り続け、一人で使っている人に「多重ログイン」と警告してしまう。
 */
@DisplayName("로그인 세션 기록의 만료")
class RedisSessionManagerTtlTest {

    private static final long REFRESH_MS = 1_234_567L;

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @Test
    @DisplayName("🔴 기록은 리프레시 토큰 수명과 같은 만료로 쓴다 — 다시 로그인하면 만료도 새로 건다")
    void sessionRecordExpiresWithTheRefreshToken() {
        doAnswer(call -> values).when(redis).opsForValue();

        new ApplicationContextRunner()
                .withPropertyValues("spring.app.jwtRefreshExpirationMs=" + REFRESH_MS)
                .withBean(StringRedisTemplate.class, () -> redis)
                .withBean(RedisSessionManager.class)
                .run(context -> {
                    RedisSessionManager sessions = context.getBean(RedisSessionManager.class);
                    sessions.addSession("7", "first");
                    sessions.addSession("7", "second");
                });

        var writes = Mockito.mockingDetails(values).getInvocations();
        assertThat(writes).hasSize(2);
        assertThat(writes).allSatisfy(write -> {
            assertThat((String) write.getArgument(0)).endsWith(":7");
            assertThat(ttlOf(write)).as("만료 없는 쓰기: %s", write).isEqualTo(Duration.ofMillis(REFRESH_MS));
        });
        assertThat(writes).extracting(write -> write.getArgument(1)).containsExactly("first", "second");
    }

    /**
     * 쓰기 호출의 만료 — 없으면 null.
     * [JA] 書き込み呼び出しの期限 — なければ null。
     */
    private static Duration ttlOf(Invocation write) {
        Object[] args = write.getArguments();
        TimeUnit unit = Arrays.stream(args).filter(TimeUnit.class::isInstance).map(TimeUnit.class::cast).findFirst().orElse(null);
        for (Object arg : args) {
            if (arg instanceof Duration ttl) {
                return ttl;
            }
            if (arg instanceof Long amount && unit != null) {
                return Duration.of(amount, unit.toChronoUnit());
            }
        }
        return null;
    }
}
