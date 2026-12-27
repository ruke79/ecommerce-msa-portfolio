package com.project.userservice.security.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.userservice.security.service.UserDetailsServiceImpl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 🔒 JwtAuthFilter 의 경로 판정(보안 감사 C1) — 원문 URI 가 아니라 Spring 이 핸들러를 고를 때와 같은 경로로 본다.
 *
 * <p>[JA] JwtAuthFilter のパス判定 — 生の URI ではなく、Spring がハンドラーを選ぶときと同じパスで見る。
 */
@DisplayName("JwtAuthFilter — 인증 없이 넘기는 경로의 판정 · 로그")
class JwtAuthFilterPathTest {

    private final JwtUtils jwt = mock(JwtUtils.class);
    private final JwtAuthFilter filter = new JwtAuthFilter();
    private final Logger logger = (Logger) LoggerFactory.getLogger(JwtAuthFilter.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(filter, "jwtUtils", jwt);
        ReflectionTestUtils.setField(filter, "userDetailsService", mock(UserDetailsServiceImpl.class));
        ReflectionTestUtils.setField(filter, "redisTemplate", mock(RedisTemplate.class));
        logger.setLevel(Level.INFO);   // 운영의 수준 [JA] 本番のレベル
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        logger.setLevel(null);
    }

    private void call(String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).as(uri + " 은 다음 필터로 간다").isNotNull();
    }

    @Test
    @DisplayName("🔴 공개 경로는 인코딩 · ;매개변수 · 겹슬래시로 적어도 같은 판정 — 토큰을 읽지 않는다")
    void publicPathsAreJudgedDecoded() throws Exception {
        for (String uri : new String[] {"/api/auth/public/signin", "/api/%61uth/public/signin", "/api/token/refresh",
                "/api/token;x=1/refresh", "//api/token/refresh", "/oauth2/authorization/google", "/%6fauth2/authorization/google",
                "/user-service/registrationConfirm"}) {
            call(uri);
        }
        verifyNoInteractions(jwt);
    }

    @Test
    @DisplayName("🔴 그 밖의 경로는 토큰을 읽는다 — 공개 경로를 매개변수 자리에 적어도 공개가 되지 않는다")
    void otherPathsReadTheToken() throws Exception {
        call("/api/user/me;/api/token/refresh");
        verify(jwt).getJwtFromHeader(any());
    }

    @Test
    @DisplayName("🔴 요청 경로를 INFO 로 남기지 않는다 — 경로에 이메일이 든 것이 있다")
    void doesNotLogThePath() throws Exception {
        call("/api/auth/user/email/a@example.com");
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains("example.com"));
    }
}
