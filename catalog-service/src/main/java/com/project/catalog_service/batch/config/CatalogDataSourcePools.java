package com.project.catalog_service.batch.config;

import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.zaxxer.hikari.HikariDataSource;

/**
 * catalog 의 두 커넥션 풀 — {@code spring.datasource-data}(productdb) · {@code spring.datasource-meta}(metadb).
 *
 * <p>{@code DataSourceProperties.initializeDataSourceBuilder().build()} 만 하면 URL · 계정만 읽고 yml 의 {@code hikari.*} 는
 * <b>하나도 적용되지 않는다</b> — 풀 최대 5(`DB_POOL_SIZE`) · 최소 2 · 대기 5초 대신 Hikari 기본값(최대 10 · 대기 30초)으로 돈다(docs/83 §5).
 * 빈에 {@code @ConfigurationProperties("….hikari")} 를 붙여 만든 풀에 그 설정을 묶는다(Spring Boot 의 여러 데이터소스 방식).
 *
 * <p>JPA 설정(DataSourceConfig · MetaDataSourceConfig)과 떼어 둔 것은 풀만 실제 yml 로 띄워 보기 위해서다
 * ({@code CatalogDataSourcePoolsTest}).
 *
 * <p>[JA] catalog の二つのコネクションプール。builder だけだと URL · アカウントしか読まず yml の hikari.* が一つも効かない
 * (最大 5 · 最小 2 · 待ち 5 秒の代わりに Hikari の既定 10 · 30 秒)。Bean に @ConfigurationProperties("….hikari") を付けて結び付ける。
 */
@Configuration
public class CatalogDataSourcePools {

    @Bean(name = "dataDataSourceProperties")
    @ConfigurationProperties(prefix = "spring.datasource-data")
    public DataSourceProperties dataDataSourceProperties() {
        return new DataSourceProperties();
    }

    /** 앱 데이터(JPA) — productdb. */
    // [JA] アプリデータ(JPA) — productdb。
    @Bean(name = "dataDataSource")
    @Primary
    @ConfigurationProperties(prefix = "spring.datasource-data.hikari")
    public HikariDataSource dataDataSource() {
        return dataDataSourceProperties().initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    @Bean(name = "metaDataSourceProperties")
    @ConfigurationProperties(prefix = "spring.datasource-meta")
    public DataSourceProperties metaDataSourceProperties() {
        return new DataSourceProperties();
    }

    /** metadb — 이름과 달리 Spring Batch 메타데이터용이 아니다(application-local.yml 의 datasource-meta 주석). */
    // [JA] metadb — 名前と違って Spring Batch メタデータ用ではない(application-local.yml の datasource-meta のコメント)。
    @Bean(name = "metaDataSource")
    @ConfigurationProperties(prefix = "spring.datasource-meta.hikari")
    public HikariDataSource metaDataSource() {
        return metaDataSourceProperties().initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }
}
