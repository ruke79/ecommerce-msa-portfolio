package com.project.catalog_service.batch.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import com.zaxxer.hikari.HikariDataSource;

/**
 * catalog 의 두 커넥션 풀이 yml 의 {@code hikari.*} 를 그대로 쓴다 — 실제 {@code application-local.yml} 로 띄운다.
 *
 * <p>🐛 2026-10-19: 예전 빈은 URL · 계정만 읽어 풀이 Hikari 기본값(최대 10 · 대기 30초 · 누수 감지 없음)으로 돌았다(docs/83 §5).
 * 풀은 만들기만 하고 연결하지 않는다(Hikari 는 첫 getConnection 에 연다) — DB 없이 돈다.
 *
 * <p>[JA] catalog の二つのプールが yml の hikari.* をそのまま使う — 本物の application-local.yml で起動して確かめる。
 */
@DisplayName("catalog 커넥션 풀 — yml 의 hikari.* 가 적용된다")
class CatalogDataSourcePoolsTest {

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
                .withPropertyValues("LOCAL_DB_PASSWORD=x")
                .withUserConfiguration(CatalogDataSourcePools.class);
    }

    @Test
    @DisplayName("🔴 기본값 — 최대 5 · 최소 2 · 대기 5초 · 누수 감지 끔(B-104) · 수명 20분 · 풀 이름(예전: 10 · 10 · 30초 · 없음)")
    void bindsHikariSettingsFromYaml() {
        runner().run(ctx -> {
            HikariDataSource data = ctx.getBean("dataDataSource", HikariDataSource.class);
            HikariDataSource meta = ctx.getBean("metaDataSource", HikariDataSource.class);
            assertThat(data.getJdbcUrl()).contains("/productdb");
            assertThat(meta.getJdbcUrl()).contains("/metadb");
            for (HikariDataSource ds : new HikariDataSource[] { data, meta }) {
                assertThat(ds.getMaximumPoolSize()).as(ds.getJdbcUrl()).isEqualTo(5);
                assertThat(ds.getMinimumIdle()).isEqualTo(2);
                assertThat(ds.getConnectionTimeout()).isEqualTo(5_000);
                // 누수 감지는 기본 끔 — 켜면 빌릴 때마다 스택 추적 예외(2026-10-23 프로파일 catalog CPU 3.9%, B-104)
                // [JA] リーク検知は既定で無効 — 有効にすると借りるたびにスタックトレース付き例外(2026-10-23 のプロファイルで catalog CPU 3.9%、B-104)
                assertThat(ds.getLeakDetectionThreshold()).isZero();
                assertThat(ds.getMaxLifetime()).isEqualTo(1_200_000);
            }
            assertThat(data.getPoolName()).isEqualTo("catalog-data");
            assertThat(meta.getPoolName()).isEqualTo("catalog-meta");
        });
    }

    @Test
    @DisplayName("누수 감지는 의심될 때 DB_LEAK_DETECTION_MS 로 두 풀 모두 켠다")
    void leakDetectionCanBeTurnedOn() {
        runner().withPropertyValues("DB_LEAK_DETECTION_MS=20000").run(ctx -> {
            for (String name : new String[] { "dataDataSource", "metaDataSource" }) {
                assertThat(ctx.getBean(name, HikariDataSource.class).getLeakDetectionThreshold()).as(name).isEqualTo(20_000);
            }
        });
    }

    @Test
    @DisplayName("🔴 두 풀 모두 소켓 읽기 상한(마지막 안전망) 900초 — 가장 긴 정상 질의(필터 메뉴 600초)보다 길다, DB_SOCKET_TIMEOUT_SECONDS")
    void socketReadsAreBounded() {
        // 🐛 2026-10-21 실습 8시간(docs/83 §2.8): 상대가 사라진 연결의 읽기가 끝나지 않아 검색 스레드 셋이 커넥션과 함께 몇 시간 묶였다
        // [JA] 🐛 2026-10-21 の実習 8 時間(docs/83 §2.8): 相手が消えた接続の読み取りが終わらず、検索スレッド三つがコネクションごと何時間も縛られた
        runner().run(ctx -> {
            for (String name : new String[] { "dataDataSource", "metaDataSource" }) {
                HikariDataSource ds = ctx.getBean(name, HikariDataSource.class);
                assertThat(ds.getDataSourceProperties().getProperty("socketTimeout")).as(name).isEqualTo("900");
                assertThat(Integer.parseInt(ds.getDataSourceProperties().getProperty("socketTimeout")))
                        .as(name + " — FacetQueries 의 시간 상한 기본값보다 길게").isGreaterThan(600);
            }
        });
        runner().withPropertyValues("DB_SOCKET_TIMEOUT_SECONDS=1200").run(ctx -> assertThat(
                ctx.getBean("dataDataSource", HikariDataSource.class).getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("1200"));
    }

    @Test
    @DisplayName("🔴 두 풀 모두 연결마다 JIT 끔(SET jit = off) — 두 글자 이름 검색이 JIT 컴파일로 0.5초(끄면 0.05초), docs/111 §3")
    void jitIsOffOnEveryConnection() {
        // 🐛 2026-12-11 운영: 맞춤 계획의 추정 비용 137만이 jit_inline · optimize 문턱(500,000)을 넘어 컴파일 600 ~ 650ms — 실제 일은 40 ~ 60ms.
        // 실제 PostgreSQL 에서 연결의 jit 가 off 인지는 CatalogDataSourceJitOffPostgresTest(컨테이너).
        // [JA] 2 つのプールとも接続ごとに JIT を無効化 — 実 PostgreSQL での確認はコンテナ試験。
        runner().run(ctx -> {
            for (String name : new String[] { "dataDataSource", "metaDataSource" }) {
                assertThat(ctx.getBean(name, HikariDataSource.class).getConnectionInitSql()).as(name).isEqualTo("SET jit = off");
            }
        });
    }

    @Test
    @DisplayName("🔴 DB_POOL_SIZE 가 두 풀에 먹힌다 — ops/53 pool load 가 실제로 풀을 바꾼다")
    void poolSizeVariableApplies() {
        runner().withPropertyValues("DB_POOL_SIZE=8").run(ctx -> {
            assertThat(ctx.getBean("dataDataSource", HikariDataSource.class).getMaximumPoolSize()).isEqualTo(8);
            assertThat(ctx.getBean("metaDataSource", HikariDataSource.class).getMaximumPoolSize()).isEqualTo(8);
        });
    }
}
