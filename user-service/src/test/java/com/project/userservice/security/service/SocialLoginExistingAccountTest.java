package com.project.userservice.security.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.userservice.dto.CustomOAuth2User;
import com.project.userservice.message.producer.SecurityAlertProducer;
import com.project.userservice.repository.jpa.RoleRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.repository.jpa.VerificationTokenRepository;
import com.project.userservice.service.RefreshTokenService;

/**
 * 이미 있는 계정으로 소셜 로그인 — 실제 PostgreSQL, 트랜잭션 밖(보안 필터가 도는 자리와 같다).
 *
 * <p>🐛 2026-12-28 운영: 깃허브 콜백이 500(Whitelabel)이었다. 콜백은 필터 안이라 열린 DB 세션이 없는데, 지연 로딩인 역할을 읽었다.
 * 새로 가입하는 첫 로그인은 역할을 직접 넣어 주므로 통과하고 <b>두 번째 로그인부터</b> 깨진다. 모의 저장소는 역할이 채워진
 * 객체를 돌려주므로 이것을 보지 못한다.
 *
 * <p>[JA] 既存アカウントでのソーシャルログイン — 実 PostgreSQL、トランザクション外(セキュリティフィルターと同じ条件)。
 * 遅延ロードの役割をセッションのない場所で読み、2 回目以降のログインが 500 になっていた。モックでは見えない。
 */
@Tag("containers")
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("소셜 로그인 — 이미 있는 계정(실제 PostgreSQL · 트랜잭션 밖)")
class SocialLoginExistingAccountTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("userdb").withUsername("product").withPassword("testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("eureka.client.enabled", () -> false);
    }

    @Configuration
    @EnableAutoConfiguration
    @EntityScan(basePackages = "com.project.userservice.model")
    @EnableJpaRepositories(basePackageClasses = UserRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {UserRepository.class, RoleRepository.class, VerificationTokenRepository.class}))
    @Import({CustomOAuth2UserService.class, SocialAccountLinker.class})
    static class SocialOnly {
        @Bean
        PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder(4);
        }

        @Bean
        RefreshTokenService refreshTokenService() {
            return mock(RefreshTokenService.class);
        }

        @Bean
        SecurityAlertProducer securityAlertProducer() {
            return mock(SecurityAlertProducer.class);
        }

        @Bean
        @SuppressWarnings("unchecked")
        StringRedisTemplate stringRedisTemplate() {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            SetOperations<String, String> sets = mock(SetOperations.class);
            when(redis.opsForSet()).thenReturn(sets);
            when(sets.add(anyString(), any(String[].class))).thenReturn(1L);
            return redis;
        }
    }

    private static final String EMAIL = "social-existing@example.com";

    @Autowired
    CustomOAuth2UserService service;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM users.users WHERE email = ?", EMAIL);
    }

    private CustomOAuth2User google() {
        return service.resolve("google",
                Map.of("sub", "g-777", "email", EMAIL, "email_verified", true, "name", "손님"), "token");
    }

    private void passwordAccount(boolean emailVerified) {
        jdbc.update("INSERT INTO users.users (user_id, username, email, password, sign_up_method, role_id, "
                + "account_non_expired, account_non_locked, credentials_non_expired, email_verified, enabled, "
                + "is_two_factor_enabled, version) VALUES (8200000001, 'social-x', ?, 'x', 'email', "
                + "(SELECT role_id FROM users.roles WHERE role_name = 'ROLE_ADMIN'), true, true, true, ?, true, false, 0)",
                EMAIL, emailVerified);
    }

    @Test
    @DisplayName("🔴 구글로 가입한 사람이 다시 들어온다 — 두 번째 로그인도 역할을 읽는다")
    void secondSocialLoginResolvesRole() {
        assertThat(google().getAuthorities()).extracting("authority").containsExactly("ROLE_USER");

        assertThat(google().getAuthorities()).extracting("authority").containsExactly("ROLE_USER");
    }

    @Test
    @DisplayName("🔴 이메일로 가입한 계정에 구글로 들어온다 — 그 계정의 역할 그대로")
    void linksPasswordAccountWithItsRole() {
        passwordAccount(true);

        assertThat(google().getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
    }

    @Test
    @DisplayName("🔴 주소가 확인된 적 없는 계정 — 비밀번호를 해제한 뒤에도 역할을 읽는다")
    void unprovenPasswordAccountKeepsRole() {
        passwordAccount(false);

        assertThat(google().getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
        assertThat(jdbc.queryForObject("SELECT email_verified FROM users.users WHERE email = ?", Boolean.class, EMAIL))
                .isTrue();
    }
}
