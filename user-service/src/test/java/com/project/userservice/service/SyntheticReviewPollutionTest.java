package com.project.userservice.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.userservice.repository.jpa.ReviewRepository;

/**
 * docs/133 §7 P0 — 합성 고객의 리뷰가 <b>진짜 상품의 별점</b>을 바꾼다(실제 PostgreSQL).
 * [JA] docs/133 §7 P0 — 合成顧客のレビューが本物の商品の星評価を変える(本物の PostgreSQL)。
 *
 * <p>상세 화면의 별점 분포({@code countByRating}) · 매일 catalog 로 보내는 평균({@code averageRatingByProduct},
 * {@code ReviewRatingReconciler})은 작성자를 보지 않는다. 합성 계정에 {@code sign_up_method='synthetic'} 표지를 달아도
 * 두 질의는 그대로 센다 — 표지만으로는 막히지 않고, P1 에서 '합성 손님은 합성 상품만' 으로 막는다(docs/133 §5-4).
 * [JA] 印を付けても二つのクエリはそのまま数える — P1 で「合成顧客は合成商品だけ」で塞ぐ。
 */
@Tag("containers")
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("docs/133 P0 — 합성 리뷰 오염 재현 (PostgreSQL)")
class SyntheticReviewPollutionTest {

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
    @EnableJpaRepositories(basePackageClasses = ReviewRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = ReviewRepository.class))
    static class JpaOnly {
    }

    private static final long REAL_PRODUCT = 9_500L;

    @Autowired ReviewRepository reviews;
    @Autowired JdbcTemplate jdbc;

    private long nextId = 9_600L;

    private void review(long userId, String username, String signUpMethod, String email, int rating) {
        jdbc.update("INSERT INTO users.users (user_id, username, email, sign_up_method, account_non_expired, account_non_locked, "
                + "credentials_non_expired, email_verified, enabled, is_two_factor_enabled) "
                + "VALUES (?, ?, ?, ?, true, true, true, true, true, false) ON CONFLICT DO NOTHING",
                userId, username, email, signUpMethod);
        long style = nextId++;
        jdbc.update("INSERT INTO users.review_style (rstyle_id, color, image) VALUES (?, 'black', 'img')", style);
        jdbc.update("INSERT INTO users.review (review_id, rating, product_id, rstyle_id, user_id, review) "
                + "VALUES (?, ?, ?, ?, ?, 'ok')", nextId++, rating, REAL_PRODUCT, style, userId);
    }

    private double average() {
        return reviews.averageRatingByProduct().stream()
                .filter(row -> ((Number) row[0]).longValue() == REAL_PRODUCT)
                .mapToDouble(row -> ((Number) row[1]).doubleValue())
                .findFirst().orElseThrow();
    }

    @BeforeEach
    void realCustomers() {
        for (int i = 0; i < 4; i++) {
            review(9_700_000_000L + i, "real" + i, "email", "real" + i + "@example.com", 5);
        }
    }

    @Test
    @DisplayName("P0 ⑨ 진짜 손님 넷의 5.0 이, 하루치 합성 리뷰(1점 넷)로 3.0 이 된다 — 표지가 있어도")
    void syntheticReviewsMoveRealRating() {
        assertThat(average()).isEqualTo(5.0);

        for (int i = 0; i < 4; i++) {
            review(9_800_000_000L + i, "journey" + i, "synthetic", "journey-" + i + "@synthetic.invalid", 1);
        }

        assertThat(average()).as("catalog 로 매일 보내는 평균(ReviewRatingReconciler)").isEqualTo(3.0);
        Map<Float, Long> byRating = new TreeMap<>();
        reviews.countByRating(REAL_PRODUCT).forEach(row ->
                byRating.put(((Number) row[0]).floatValue(), ((Number) row[1]).longValue()));
        assertThat(byRating).as("상세 화면의 별점 분포").containsEntry(1F, 4L).containsEntry(5F, 4L);
    }
}
