package com.project.pay_service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * pay-service 기동 검증 — 실제 PostgreSQL 컨테이너 위에서(Redis 는 쓰지 않는다).
 *
 * <p>이 저장소에서 가장 비싼 버그들은 하나같이 <b>기동해야만 드러나는</b> 종류였다
 * (docs/14 B-1~B-14, docs/16). 예전에는 인프라가 없어 항상 실패하는 테스트라 꺼 둘 수밖에
 * 없었지만, 이제 컨테이너를 붙여 그 검증을 빌드가 대신 한다.
 *
 * <p>[JA] pay-service の起動検証 — 実際の PostgreSQL コンテナ上で(Redis は使わない)。
 * このリポジトリで最も高くついたバグはどれも<b>起動して初めて現れる</b>種類だった
 * (docs/14 B-1~B-14、docs/16)。以前はインフラがなく常に失敗するテストなので無効にするしかなかったが、
 * 今はコンテナを付けてその検証をビルドが代わりに行う。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("pay-service 기동 (Testcontainers)")
class PayServiceApplicationTests {

	@Container
	static PostgreSQLContainer<?> postgres =
			new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
					.withDatabaseName("paydb")
					.withUsername("product")
					.withPassword("testpw");

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", postgres::getJdbcUrl);
		registry.add("spring.datasource.username", postgres::getUsername);
		registry.add("spring.datasource.password", postgres::getPassword);
		registry.add("eureka.client.enabled", () -> false);
		registry.add("eureka.client.register-with-eureka", () -> false);
		registry.add("eureka.client.fetch-registry", () -> false);
		registry.add("management.tracing.enabled", () -> false);
		registry.add("server.ssl.enabled", () -> false);
	}

	@Autowired
	private ApplicationContext context;

	@Test
	@DisplayName("애플리케이션 컨텍스트가 실제로 뜬다")
	void contextLoads() {
		assertThat(context).isNotNull();
	}

	@Test
	@DisplayName("엔티티가 쓰는 'pay' 스키마에 테이블이 생성된다")
	void schemaTablesAreCreated() throws Exception {
		// chat·coupon 은 @Table(schema=...) 를 쓰면서 스키마를 만드는 곳이 없어, DDL 이 WARN 만
		// 남기고 실패한 채 "떠 있는" 상태였다(docs/14 B-13). 테이블 존재를 명시적으로 못 박는다.
		// [JA] chat・coupon は @Table(schema=...) を使いながらスキーマを作る場所がなく、DDL が WARN だけを
		//      残して失敗したまま「起動している」状態だった(docs/14 B-13)。テーブルの存在を明示的に確定させる。
		try (var conn = java.sql.DriverManager.getConnection(
						postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement();
				var rs = st.executeQuery(
						"SELECT count(*) FROM information_schema.tables WHERE table_schema = 'pay'")) {
			rs.next();
			assertThat(rs.getInt(1))
					.as("'pay' 스키마에 테이블이 하나도 없으면 DDL 이 조용히 실패한 것이다")
					.isPositive();
		}
	}

	@Test
	@DisplayName("결제를 추적 id 로 찾는 조회가 인덱스를 쓴다(V7) — 예전에는 tracking_id 로 시작하는 인덱스가 없어 전체를 읽었다")
	void trackingIdLookupUsesAnIndex() throws Exception {
		try (var conn = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement()) {
			st.execute("SET enable_seqscan = off");   // 빈 표에서도 쓸 수 있는 인덱스가 있는지만 본다 [JA] 空のテーブルでも使えるインデックスがあるかだけを見る
			StringBuilder plan = new StringBuilder();
			try (var rs = st.executeQuery("EXPLAIN SELECT * FROM pay.payment WHERE tracking_id = 'x'")) {
				while (rs.next()) {
					plan.append(rs.getString(1)).append('\n');
				}
			}
			assertThat(plan.toString()).contains("idx_payment_tracking");
			try (var rs = st.executeQuery("SELECT count(*) FROM pg_indexes WHERE schemaname = 'pay' AND indexname = 'idx_payment'")) {
				rs.next();
				assertThat(rs.getInt(1)).as("유니크 제약과 겹치던 인덱스는 지웠다").isZero();
			}
		}
	}

	/** 합성 고객 여정의 결제(docs/133 §5-2) — enum 에 값을 더하고 제약을 그대로 두면 첫 저장에서 죽는다(V3 과 같은 사고). ／ [JA] 合成顧客ジャーニーの決済 — enum に値を足して制約をそのままにすると最初の保存で落ちる(V3 と同じ事故) */
	@Test
	@DisplayName("🔴 결제수단 CHECK 가 enum 의 모든 값을 받는다(V8 — SYNTHETIC) · 모르는 값은 여전히 거절한다")
	void paymentTypeCheckAcceptsEveryEnumValue() throws Exception {
		try (var conn = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement()) {
			String def;
			try (var rs = st.executeQuery("SELECT pg_get_constraintdef(oid) FROM pg_constraint"
					+ " WHERE conrelid = 'pay.payment'::regclass AND conname = 'payment_payment_type_check'")) {
				assertThat(rs.next()).isTrue();
				def = rs.getString(1);
			}
			for (com.project.common.constants.PaymentType type : com.project.common.constants.PaymentType.values()) {
				assertThat(def).as(type.name()).contains("'" + type.name() + "'");
			}
			assertThat(def).doesNotContain("BITCOIN");
		}
	}
}
