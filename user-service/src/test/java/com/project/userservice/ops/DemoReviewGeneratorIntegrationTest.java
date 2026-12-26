package com.project.userservice.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import com.project.userservice.model.Review;
import com.project.userservice.repository.jpa.ReviewRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.CustomAuthenticationProvider;
import com.project.userservice.security.LoginAttemptService;
import com.project.userservice.security.service.UserDetailsServiceImpl;

/**
 * 리뷰 생성기(ops/tools/generate-demo-reviews.py, docs/122) — Flyway 로 올린 실제 users 스키마가 받아 주는지, 앱의 리포지토리로 읽히는지,
 * 작성자가 운영의 로그인 판정을 통과하지 <b>못하는지</b>, 다시 실행해도 같은지, purge 가 진짜 리뷰와 원래 별점을 남기는지.
 *
 * <p>[JA] レビュー生成器 — 本物の users スキーマが受け入れるか、投稿者が本番のログイン判定を<b>通らない</b>か、再実行しても同じか、purge が本物の
 * レビューと元の評価を残すか。
 */
@Tag("containers")
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)   // 생성기가 커밋한 행을 그대로 읽는다
// [JA] 生成器がコミットした行をそのまま読む
@DisplayName("리뷰 생성기 — 실제 스키마 · 로그인 불가 작성자 · 별점 되돌리기 (docs/122)")
class DemoReviewGeneratorIntegrationTest {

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
                    classes = { UserRepository.class, ReviewRepository.class }))
    static class JpaOnly {
    }

    private static final int PRODUCTS = 200;
    private static final String DEMO = "created_by = 'demo-review-generator'";

    @Autowired
    UserRepository users;

    @Autowired
    ReviewRepository reviews;

    @Autowired
    PlatformTransactionManager tx;

    private static String generate(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I",
                repoRoot().resolve("ops/tools/generate-demo-reviews.py").toString(), "--reviews", "4000", "--products",
                String.valueOf(PRODUCTS), "--share", "0.5", "--cap", "1200", "--reviewers", "1300", "--chunk", "1500"));
        cmd.addAll(List.of(args));
        Path out = Files.createTempFile("demo-reviews", ".sql");
        Process p = new ProcessBuilder(cmd).redirectOutput(out.toFile()).start();
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0).as("생성기 실패: %s", err).isTrue();
        String sql = Files.readString(out);
        Files.delete(out);
        return sql;
    }

    private static String psql(String db, String sql) throws Exception {
        Path f = Files.writeString(Files.createTempFile("demo-reviews", ".sql"), sql);
        postgres.copyFileToContainer(MountableFile.forHostPath(f), "/tmp/demo.sql");
        Files.delete(f);
        ExecResult r = postgres.execInContainer("psql", "-X", "-q", "-U", "product", "-d", db, "-v", "ON_ERROR_STOP=1", "-f", "/tmp/demo.sql");
        assertThat(r.getExitCode()).as("psql: %s", r.getStderr()).isZero();
        return r.getStdout();
    }

    /** ops/77 의 load 와 같은 순서 — 작성자 → 묶음 셋 → 별점. */
    // [JA] ops/77 の load と同じ順 — 投稿者 → 束三つ → 評価。
    private static void loadAll() throws Exception {
        psql("userdb", generate("--reviewers-sql"));
        for (int i = 0; i < 3; i++) {
            psql("userdb", generate("--chunk-index", String.valueOf(i)));
        }
        String csv = psql("userdb", generate("--rating-sql", "export") + ";\n");
        psql("productdb", generate("--rating-sql", "head") + csv + generate("--rating-sql", "tail"));
    }

    private static Connection db(String name) throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl().replace("/userdb", "/" + name), "product", "testpw");
    }

    private static double one(String db, String query) throws Exception {
        try (Connection c = db(db); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getDouble(1);
        }
    }

    private static void sql(String db, String statements) throws Exception {
        try (Connection c = db(db); Statement s = c.createStatement()) {
            s.execute(statements);
        }
    }

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        return p;
    }

    @Test
    @DisplayName("🔴 넣기 → 앱이 읽기 → 다시 넣기 → 지우기 — 진짜 리뷰 · 진짜 사용자 · 원래 별점이 그대로 남는다")
    void seedReadRerunPurge() throws Exception {
        // catalog DB 는 이 시험에 필요한 열만 — 데모 상품 200개(별점 2.5)와 범위 밖의 진짜 상품 하나
        // [JA] catalog DB はこの試験に必要な列だけ — デモ商品 200 個(評価 2.5)と範囲外の本物の商品一つ
        sql("userdb", "CREATE DATABASE productdb");
        sql("productdb", "CREATE SCHEMA product; CREATE TABLE product.product (product_id bigint PRIMARY KEY, rating float4 NOT NULL); "
                + "INSERT INTO product.product SELECT 1000000 + g, 2.5 FROM generate_series(1, " + PRODUCTS + ") g; "
                + "INSERT INTO product.product VALUES (7, 3.5)");
        String[] ladder = generate("--ladder").split("\\s+");   // 상품 수 상품 수 …
        // [JA] 商品 件数 商品 件数 …
        long ten = Long.parseLong(ladder[2]);
        // 손님의 진짜 리뷰 하나 — 사다리의 리뷰 10개짜리 데모 상품에. 예약 구간 안의 id 라도 표지가 없으면 남아야 한다
        // [JA] お客様の本物のレビュー一つ — レビュー 10 個のデモ商品に。予約区間内の id でも印がなければ残る
        long real = 9_000_004_500L;
        sql("userdb", "INSERT INTO users.users (user_id, username, email, enabled, email_verified, account_non_expired, account_non_locked, "
                + "credentials_non_expired, is_two_factor_enabled, created_at) VALUES "
                + "(6000000007 + 900000, 'real', 'real@example.com', true, true, true, true, true, false, now()); "
                + "INSERT INTO users.review_style (rstyle_id, version) VALUES (" + real + ", 0); "
                + "INSERT INTO users.review (review_id, rstyle_id, user_id, product_id, rating, review, version) VALUES ("
                + real + ", " + real + ", 6000900007, " + ten + ", 1, 'real', 0)");

        loadAll();

        assertThat(one("userdb", "SELECT count(*) FROM users.review WHERE " + DEMO)).isEqualTo(4000);
        List<Review> list = new TransactionTemplate(tx).execute(s -> {
            List<Review> found = reviews.findPageByProductId(ten, org.springframework.data.domain.PageRequest.of(0, 1_000));
            found.forEach(r -> assertThat(r.getReviewedBy().getUsername()).isNotBlank());
            return found;
        });
        assertThat(list).as("앱의 리포지토리로 — 데모 10 + 진짜 1").hasSize(11);
        assertThat(list).filteredOn(r -> r.getReviewId() != real).allSatisfy(r -> {
            assertThat(r.getRating()).isBetween(1f, 5f);
            assertThat(r.getStyle().getColor()).startsWith("#");
            assertThat(r.getImages()).isEmpty();
        });

        // 작성자는 어떤 비밀번호로도 로그인할 수 없다 · 최근 7일 가입자(복제 재조정 대상)가 아니다 · 이벤트를 만들지 않는다
        // [JA] 投稿者はどのパスワードでもログインできない · 直近 7 日の登録者ではない · イベントを作らない
        CustomAuthenticationProvider provider = new CustomAuthenticationProvider(new UserDetailsServiceImpl(users),
                new BCryptPasswordEncoder(), Mockito.mock(LoginAttemptService.class));
        for (String password : List.of("", "rv0000003", "password")) {
            assertThatThrownBy(() -> new TransactionTemplate(tx).execute(s -> provider.authenticate(
                    new UsernamePasswordAuthenticationToken("rv0000003@demo.invalid", password)))).isInstanceOf(AuthenticationException.class);
        }
        assertThat(one("userdb", "SELECT count(*) FROM users.users WHERE " + DEMO + " AND NOT enabled AND password IS NULL "
                + "AND role_id IS NOT NULL AND created_at < now() - interval '700 days'")).isEqualTo(1300);
        assertThat(one("userdb", "SELECT count(*) FROM users.outbox_event")).isZero();

        // 별점 = 재조정이 보낼 평균(진짜 리뷰 포함) · 리뷰 없는 상품과 범위 밖은 그대로
        // [JA] 評価 = 照合が送る平均(本物のレビューを含む) · レビューのない商品と範囲外はそのまま
        double avg = one("userdb", "SELECT avg(rating)::real FROM users.review WHERE product_id = " + ten);
        assertThat(one("productdb", "SELECT rating FROM product.product WHERE product_id = " + ten)).isEqualTo(avg).isNotEqualTo(2.5);
        assertThat(one("productdb", "SELECT rating FROM product.product WHERE product_id = " + ladder[0])).as("사다리 0").isEqualTo(2.5);
        assertThat(one("productdb", "SELECT rating FROM product.product WHERE product_id = 7")).isEqualTo(3.5);

        double likes = one("userdb", "SELECT count(*) FROM users.review_like");
        assertThat(likes).isBetween(1600d, 2400d);
        loadAll();
        assertThat(one("userdb", "SELECT count(*) FROM users.review")).as("다시 실행해도 같다").isEqualTo(4001);
        assertThat(one("userdb", "SELECT count(*) FROM users.review_like")).isEqualTo(likes);

        psql("userdb", generate("--purge"));
        psql("productdb", generate("--rating-sql", "restore"));
        assertThat(one("userdb", "SELECT count(*) FROM users.review")).as("진짜 리뷰만").isEqualTo(1);
        assertThat(one("userdb", "SELECT count(*) FROM users.review_style")).isEqualTo(1);
        assertThat(one("userdb", "SELECT count(*) FROM users.review_like")).isZero();
        assertThat(one("userdb", "SELECT count(*) FROM users.users")).as("진짜 사용자만").isEqualTo(1);
        assertThat(one("productdb", "SELECT count(*) FROM product.product WHERE rating = 2.5"))
                .as("두 번 넣은 뒤에도 처음 별점으로").isEqualTo(PRODUCTS);
        psql("productdb", generate("--rating-sql", "restore"));   // 다시 지워도 실패하지 않는다
        // [JA] もう一度消しても失敗しない
    }
}
