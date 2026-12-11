package com.project.catalog_service.batch.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.zaxxer.hikari.HikariDataSource;

/**
 * catalog 의 두 커넥션 풀이 실제 PostgreSQL 에서 JIT 를 끈 연결을 준다 — 실제 {@code application-local.yml} 의 풀 설정에 주소만 컨테이너로.
 *
 * <p>🐛 2026-12-11 운영(docs/111 §3): 두 글자 이름 검색의 맞춤 계획은 추정 비용이 137만이라 JIT 인라인 · 최적화 문턱(500,000)을 넘어,
 * 실제 일 40 ~ 60ms 에 JIT 컴파일 600 ~ 650ms 가 붙었다(같은 질의 0.5초 → 끄면 0.04 ~ 0.06초). 같은 검색어가 커넥션의 계획 캐시
 * (맞춤 · 일반)에 따라 0.4초 · 0.8초 두 값으로 갈린 원인이다. 서버 기본값은 jit = on 이라 풀이 연결마다 끈다.
 *
 * <p>[JA] catalog の二つのプールが実 PostgreSQL で JIT を無効にした接続を渡す。2 文字の名前検索の計画が JIT の閾値を超え、
 * 実際の仕事 40 ~ 60ms に JIT コンパイル 600 ~ 650ms が乗っていた。サーバーの既定は jit = on なのでプールが接続ごとに無効化する。
 */
@Tag("containers")
@Testcontainers
@DisplayName("catalog 커넥션 풀 — 실제 PostgreSQL 에서 연결마다 JIT 끔 (PostgreSQL)")
class CatalogDataSourceJitOffPostgresTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb")
            .withUsername("product")
            .withPassword("testpw");

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withInitializer(ctx -> {
                    try {
                        for (PropertySource<?> ps : new YamlPropertySourceLoader()
                                .load("application-local.yml", new ClassPathResource("application-local.yml"))) {
                            ctx.getEnvironment().getPropertySources().addLast(ps);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                })
                // 두 풀 모두 같은 컨테이너로 — 풀 설정(hikari.*)은 yml 그대로
                // [JA] 二つのプールとも同じコンテナへ — プール設定(hikari.*)は yml のまま
                .withPropertyValues(
                        "spring.datasource-data.url=" + postgres.getJdbcUrl(),
                        "spring.datasource-data.username=" + postgres.getUsername(),
                        "spring.datasource-data.password=" + postgres.getPassword(),
                        "spring.datasource-meta.url=" + postgres.getJdbcUrl(),
                        "spring.datasource-meta.username=" + postgres.getUsername(),
                        "spring.datasource-meta.password=" + postgres.getPassword(),
                        "LOCAL_DB_PASSWORD=x")
                .withUserConfiguration(CatalogDataSourcePools.class);
    }

    private static String showJit(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("show jit")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("🔴 서버 기본값은 jit = on 인데, 두 풀이 준 연결은 off — 풀을 거치지 않은 연결과 비교")
    void poolConnectionsHaveJitOff() throws Exception {
        try (Connection plain = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            assertThat(showJit(plain)).as("서버 기본값 — 이것이 off 면 이 시험은 아무것도 보지 못한다").isEqualTo("on");
        }
        runner().run(ctx -> {
            for (String name : new String[] { "dataDataSource", "metaDataSource" }) {
                HikariDataSource ds = ctx.getBean(name, HikariDataSource.class);
                // 풀의 최소 연결(2)보다 많이 빌려 새로 연 연결도 보게 한다
                // [JA] プールの最小接続(2)より多く借りて、新しく開いた接続も確かめる
                Connection[] held = new Connection[3];
                try {
                    for (int i = 0; i < held.length; i++) {
                        held[i] = ds.getConnection();
                        assertThat(showJit(held[i])).as(name + " 연결 " + i).isEqualTo("off");
                    }
                } finally {
                    for (Connection c : held) {
                        if (c != null) {
                            c.close();
                        }
                    }
                    ds.close();
                }
            }
        });
    }
}
