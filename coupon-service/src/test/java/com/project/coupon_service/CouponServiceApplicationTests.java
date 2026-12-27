package com.project.coupon_service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * coupon-service 기동 검증 — 실제 PostgreSQL/Redis 컨테이너 위에서.
 *
 * <p>이 저장소에서 가장 비싼 버그들은 하나같이 <b>기동해야만 드러나는</b> 종류였다
 * (docs/14 B-1~B-14, docs/16). 예전에는 인프라가 없어 항상 실패하는 테스트라 꺼 둘 수밖에
 * 없었지만, 이제 컨테이너를 붙여 그 검증을 빌드가 대신 한다.
 *
 * <p>[JA] coupon-service の起動検証 — 実際の PostgreSQL/Redis コンテナ上で。
 * <p>このリポジトリで最も高くついたバグはどれも<b>起動して初めて現れる</b>種類だった(docs/14 B-1〜B-14, docs/16)。以前はインフラがなく常に失敗するテストなので無効にするしかなかったが、今はコンテナを付けてその検証をビルドが代わりに行う。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("coupon-service 기동 (Testcontainers)")
class CouponServiceApplicationTests {

	@Container
	static PostgreSQLContainer<?> postgres =
			new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
					.withDatabaseName("coupondb")
					.withUsername("product")
					.withPassword("testpw");

	// 빈 문자열 비밀번호는 Redisson 이 AUTH 를 보내다 실패하는 함정이라(docs/14 B-6)
	// 운영 설정과 같은 형태로 비밀번호를 준다.
	// [JA] 空文字列のパスワードは Redisson が AUTH を送って失敗する罠なので(docs/14 B-6)
	//      運用設定と同じ形でパスワードを与える。
	@Container
	static GenericContainer<?> redis =
			new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
					.withExposedPorts(6379)
					.withCommand("redis-server", "--requirepass", "testpw");

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", postgres::getJdbcUrl);
		registry.add("spring.datasource.username", postgres::getUsername);
		registry.add("spring.datasource.password", postgres::getPassword);
		registry.add("spring.data.redis.host", redis::getHost);
		registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
		registry.add("spring.data.redis.password", () -> "testpw");
		registry.add("spring.data.redis.ssl.enabled", () -> false);
		registry.add("eureka.client.enabled", () -> false);
		registry.add("eureka.client.register-with-eureka", () -> false);
		registry.add("eureka.client.fetch-registry", () -> false);
		registry.add("management.tracing.enabled", () -> false);
		registry.add("server.ssl.enabled", () -> false);
	}

	@Autowired
	private ApplicationContext context;

	@Test
	@DisplayName("🔴 Feign 클라이언트 주입값은 서킷 브레이커 프록시 — 원본은 qualifier 로만, 상태 지표가 뜬다(나머지 경로)")
	void upstreamClientsAreWrappedInCircuitBreakers() {
		io.micrometer.core.instrument.MeterRegistry meters = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
		assertThat(context.getBean("cartServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawCartServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.coupon_service.client.CartServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "coupon-cart").gauge()).isNotNull();
		assertThat(context.getBean("catalogServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawCatalogServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.coupon_service.client.CatalogServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "coupon-catalog").gauge()).isNotNull();
		assertThat(context.getBean("userServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawUserServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.coupon_service.client.UserServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "coupon-user").gauge()).isNotNull();
	}

	@Test
	@DisplayName("🔴 로그 폭주 방어 필터가 실제 로그 설정에 붙어 있다 — 공통 logback · 기본 상한, 지표가 0 으로 있다")
	void logStormFilterIsInstalled() {
		ch.qos.logback.classic.LoggerContext logging =
				(ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
		assertThat(logging.getTurboFilterList())
				.anyMatch(f -> f instanceof com.project.common.logging.LogStormFilter && f.isStarted());
		assertThat(logging.getProperty("STORM_RATE")).isEqualTo("500");
		assertThat(context.getBean(io.micrometer.core.instrument.MeterRegistry.class)
				.find("log.storm.suppressed").functionCounter()).isNotNull();
	}

	@Test
	@DisplayName("애플리케이션 컨텍스트가 실제로 뜬다")
	void contextLoads() {
		assertThat(context).isNotNull();
	}

	@Test
	@DisplayName("엔티티가 쓰는 'coupon' 스키마에 테이블이 생성된다")
	void schemaTablesAreCreated() throws Exception {
		// chat·coupon 은 @Table(schema=...) 를 쓰면서 스키마를 만드는 곳이 없어, DDL 이 WARN 만
		// 남기고 실패한 채 "떠 있는" 상태였다(docs/14 B-13). 테이블 존재를 명시적으로 못 박는다.
		// [JA] chat・coupon は @Table(schema=...) を使いながらスキーマを作る所がなく、DDL が WARN だけ
		//      残して失敗したまま「起動している」状態だった(docs/14 B-13)。テーブルの存在を明示的に固定する。
		try (var conn = java.sql.DriverManager.getConnection(
						postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement();
				var rs = st.executeQuery(
						"SELECT count(*) FROM information_schema.tables WHERE table_schema = 'coupon'")) {
			rs.next();
			assertThat(rs.getInt(1))
					.as("'coupon' 스키마에 테이블이 하나도 없으면 DDL 이 조용히 실패한 것이다")
					.isPositive();
		}
	}

	@Test
	@DisplayName("멱등성 원장 테이블(processed_event)이 생성된다")
	void idempotencyLedgerExists() throws Exception {
		// payment 컨슈머는 쿠폰을 USED 로 바꾼다. 재전달 시 updateCouponStatus 가 NOT_USED 쿠폰을
		// 못 찾아 예외를 던지므로, 원장이 없으면 **정상적인 재전달이 DLT 로 쌓인다**(docs/12 §2).
		// [JA] payment コンシューマーはクーポンを USED に変える。再配信時 updateCouponStatus が NOT_USED クーポンを
		//      見つけられず例外を投げるので、台帳がなければ**正常な再配信が DLT に溜まる**(docs/12 §2)。
		try (var conn = java.sql.DriverManager.getConnection(
						postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement();
				var rs = st.executeQuery(
						"SELECT count(*) FROM information_schema.tables "
								+ "WHERE table_schema = 'coupon' AND table_name = 'processed_event'")) {
			rs.next();
			assertThat(rs.getInt(1)).isEqualTo(1);
		}
	}

	@Autowired
	private com.project.coupon_service.service.ProcessedEventCleanup processedEventCleanup;

	@Autowired
	private org.springframework.scheduling.config.ScheduledTaskHolder scheduledTasks;

	@Test
	@DisplayName("멱등 원장 정리 — 보존 기간이 지난 행만 지우고, 예약 작업으로 등록돼 있다")
	void processedEventCleanupDeletesOnlyOldRows() throws Exception {
		try (var conn = java.sql.DriverManager.getConnection(
						postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement()) {
			st.execute("INSERT INTO coupon.processed_event (event_id, processed_at) VALUES "
					+ "('payment-old-1', now() - interval '40 days'), "
					+ "('payment-old-2', now() - interval '31 days'), "
					+ "('payment-recent', now() - interval '29 days'), "
					+ "('payment-today', now())");

			processedEventCleanup.run();

			try (var rs = st.executeQuery("SELECT event_id FROM coupon.processed_event "
					+ "WHERE event_id LIKE 'payment-%' ORDER BY event_id")) {
				var left = new java.util.ArrayList<String>();
				while (rs.next()) {
					left.add(rs.getString(1));
				}
				assertThat(left).containsExactly("payment-recent", "payment-today");
			}
			try (var rs = st.executeQuery("SELECT count(*) FROM pg_indexes WHERE schemaname = 'coupon' "
					+ "AND indexname = 'idx_processed_event_processed_at'")) {
				rs.next();
				assertThat(rs.getInt(1)).as("V9 — 정리 조회가 표를 훑지 않게 하는 인덱스").isEqualTo(1);
			}
		}
		assertThat(scheduledTasks.getScheduledTasks())
				.as("@EnableScheduling 이 없으면 정리는 한 번도 돌지 않는다")
				.anyMatch(t -> t.getTask().toString().contains("ProcessedEventCleanup.run"));
	}

	@Test
	@DisplayName("🔴 관리자가 한 일은 감사 표에 두 줄로 남고, 손님의 같은 요청은 남지 않는다(docs/140)")
	void adminWritesAreAudited() throws Exception {
		var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
				.webAppContextSetup((org.springframework.web.context.WebApplicationContext) context).build();
		for (String role : new String[] { "ROLE_USER", "ROLE_ADMIN" }) {
			mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/coupon/delete").param("id", "999999")
					.header("User-Id", "ROLE_ADMIN".equals(role) ? "7" : "42").header("User-Role", role));
		}
		var rows = new org.springframework.jdbc.core.JdbcTemplate(context.getBean(javax.sql.DataSource.class)).queryForList(
				"SELECT concat_ws(' ', phase, actor_id, action, target, detail, outcome, http_status) FROM coupon.admin_audit ORDER BY id", String.class);
		assertThat(rows).containsExactly("ATTEMPT 7 COUPON_DELETE 999999", "RESULT 7 COUPON_DELETE 999999 REJECTED 400");
	}
}
