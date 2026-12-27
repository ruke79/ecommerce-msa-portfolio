package com.project.common.audit;

import java.time.Duration;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 관리자 감사 — {@code admin-audit.table} 을 적은 서비스만(docs/140). DataSource 를 조건으로 걸지 않는다: 표를 적었는데 연결이 없으면 조용히
 * 꺼지지 말고 기동이 실패해야 한다.
 *
 * <p>[JA] 管理者監査 — {@code admin-audit.table} を書いたサービスだけ。DataSource を条件にしない: 黙って無効になるより起動に失敗すべき。
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnProperty(prefix = "admin-audit", name = "table")
public class AdminAuditAutoConfiguration {

    @Bean
    AdminAuditLog adminAuditLog(DataSource dataSource, @Value("${admin-audit.table}") String table) {
        return new AdminAuditLog(dataSource, table);
    }

    @Bean
    @ConditionalOnMissingBean
    AdminActor adminActor() {
        return AdminActor.fromGatewayHeaders();
    }

    @Bean
    AdminAuditAspect adminAuditAspect(AdminAuditLog auditLog, AdminActor actor,
            @Value("${admin-audit.recent-login-window:${ADMIN_RECENT_LOGIN_WINDOW:PT10M}}") Duration recentLoginWindow) {
        return new AdminAuditAspect(auditLog, actor, recentLoginWindow);
    }
}
