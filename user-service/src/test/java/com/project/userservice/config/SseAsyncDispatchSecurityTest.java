package com.project.userservice.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 알림 SSE 가 닫힐 때의 ASYNC 디스패치는 인가를 다시 하지 않는다(SecurityConfig.permitContainerDispatches).
 *
 * <p>🐛 2026-12-04 운영: 스트림이 토큰 만료에 닫힐 때마다 user-service 에 500(`uri=/error`)이 하나 — 밤에는 그것만으로
 * High5xxRate 가 울려 매일 시험이 건너뛰었다. 운영과 같은 모양(헤더 인증 필터 = OncePerRequestFilter · STATELESS ·
 * `/api/sse` 는 역할 필요)의 작은 체인에 운영의 규칙 함수를 얹어, 스트림이 끝난 뒤의 ASYNC 디스패치가 거절되지 않는지 본다.
 *
 * <p>[JA] SSE が閉じた後の ASYNC ディスパッチが匿名として拒否されないこと(本番では 500 として数えられていた)。
 */
@SpringJUnitWebConfig(SseAsyncDispatchSecurityTest.Config.class)
@DisplayName("user-service SSE — 스트림이 닫힌 뒤의 ASYNC 디스패치는 거절하지 않는다(가짜 500)")
class SseAsyncDispatchSecurityTest {

    /** 운영 JwtAuthFilter 와 같은 모양 — OncePerRequestFilter 라 ASYNC 디스패치는 건너뛴다, 인증을 저장하지 않는다. */
    // [JA] 本番 JwtAuthFilter と同じ形 — OncePerRequestFilter なので ASYNC ディスパッチは飛ばし、認証を保存しない。
    static class HeaderAuthFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            if ("user".equals(req.getHeader("X-Test-User"))) {
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                        "u1", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
            }
            chain.doFilter(req, res);
        }
    }

    @RestController
    static class SseController {
        @GetMapping(value = "/api/sse", produces = "text/event-stream")
        SseEmitter stream() throws IOException {
            SseEmitter emitter = new SseEmitter(60_000L);
            emitter.send(SseEmitter.event().name("INIT").data("connected"));
            emitter.complete(); // 운영에서는 토큰 만료 시간 초과 — 어느 쪽이든 끝나면 ASYNC 디스패치
            // [JA] 本番ではトークン期限のタイムアウト — どちらでも終われば ASYNC ディスパッチ
            return emitter;
        }
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    static class Config {
        @Bean
        SecurityFilterChain chain(HttpSecurity http) throws Exception {
            http.csrf(c -> c.disable())
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .addFilterBefore(new HeaderAuthFilter(), UsernamePasswordAuthenticationFilter.class)
                    .authorizeHttpRequests(r -> SecurityConfig.permitContainerDispatches(r)
                            .requestMatchers("/api/sse").hasAnyRole("USER", "ADMIN", "SUPPORT")
                            .anyRequest().authenticated());
            return http.build();
        }

        @Bean
        SseController sseController() {
            return new SseController();
        }
    }

    @Autowired
    WebApplicationContext wac;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    @Test
    @DisplayName("🔴 로그인한 스트림이 끝난 뒤 ASYNC 디스패치 — 200, 예외 없음(예전: AuthorizationDeniedException → 500)")
    void asyncDispatchAfterStreamEndsIsNotDenied() throws Exception {
        MvcResult started = mvc.perform(get("/api/sse").header("X-Test-User", "user"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult done = mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn();
        assertThat(done.getResolvedException()).isNull();
        assertThat(done.getResponse().getContentAsString()).contains("connected");
    }

    @Test
    @DisplayName("REQUEST 디스패치는 그대로 막는다 — 토큰 없는 SSE 는 시작도 못 한다")
    void requestDispatchStillRequiresRole() throws Exception {
        mvc.perform(get("/api/sse"))
                .andExpect(status().is4xxClientError())
                .andExpect(request().asyncNotStarted());
    }

    @Test
    @DisplayName("운영 SecurityConfig 의 인가 규칙은 permitContainerDispatches 로 시작한다")
    void productionChainUsesIt() throws Exception {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("user-service") ? cwd.getParent() : cwd;
        String src = Files.readString(root.resolve(
                "user-service/src/main/java/com/project/userservice/config/SecurityConfig.java"));
        assertThat(src).contains("http.authorizeHttpRequests((requests) -> permitContainerDispatches(requests)");
    }
}
