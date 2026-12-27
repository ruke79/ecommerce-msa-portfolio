package com.project.userservice;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * user-service 기동 검증 — 실제 PostgreSQL/Redis 컨테이너 위에서.
 *
 * <p>이 저장소에서 가장 비싼 버그들은 하나같이 <b>기동해야만 드러나는</b> 종류였다
 * (docs/14 B-1~B-14, docs/16). 예전에는 인프라가 없어 항상 실패하는 테스트라 꺼 둘 수밖에
 * 없었지만, 이제 컨테이너를 붙여 그 검증을 빌드가 대신 한다.
 *
 * <p>[JA] user-service の起動検証 — 実際の PostgreSQL/Redis コンテナの上で。
 * <p>このリポジトリで最も高くついたバグはどれも<b>起動して初めて表れる</b>種類だった(docs/14 B-1~B-14, docs/16)。以前はインフラがなく常に失敗するテストなので切っておくしかなかったが、
 * 今はコンテナを付けてその検証をビルドが代わりに行う。
 */
@Tag("containers")
@Testcontainers
// @SpringBootTest 는 기본적으로 메트릭 내보내기를 끈다. 그러면 /actuator/prometheus 엔드포인트가
// 아예 등록되지 않아 "보안 때문에 401" 인지 "엔드포인트가 없어서" 인지 구분할 수 없다.
// 운영과 같은 조건으로 검증하려면 관측성 자동설정을 켜야 한다.
// [JA] @SpringBootTest は既定でメトリクスの出力を止める。/actuator/prometheus 自体が登録されず、401 の原因を区別できないので、
//      本番と同じ条件で確かめるために可観測性の自動設定を有効にする。
@AutoConfigureMetrics
@AutoConfigureTracing
@org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate // Boot 4 — TestRestTemplate 은 이 표지가 있어야 빈으로 온다 ／ [JA] Boot 4 ではこの注釈で Bean になる
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("user-service 기동 (Testcontainers)")
class UserServiceApplicationTests {

	@Container
	static PostgreSQLContainer<?> postgres =
			new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
					.withDatabaseName("userdb")
					.withUsername("product")
					.withPassword("testpw");

	// 빈 문자열 비밀번호는 Redisson 이 AUTH 를 보내다 실패하는 함정이라(docs/14 B-6)
	// 운영 설정과 같은 형태로 비밀번호를 준다.
	// [JA] 空文字列のパスワードは Redisson が AUTH を送って失敗する落とし穴なので(docs/14 B-6)運用設定と同じ形でパスワードを渡す。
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
		// user-service 는 메일·S3·JWT 설정을 환경변수 placeholder 로 요구한다.
		// 이 테스트의 관심사는 "컨텍스트가 뜨는가" 이므로 더미 값을 넣는다.
		// [JA] user-service はメール・S3・JWT 設定を環境変数プレースホルダで要求する。このテストの関心は「コンテキストが立ち上がるか」なのでダミー値を入れる。
		registry.add("MAIL_HOST", () -> "localhost");
		registry.add("MAIL_PORT", () -> "25");
		registry.add("MAIL_USERNAME", () -> "dummy");
		registry.add("MAIL_PASSWORD", () -> "dummy");
		registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
		registry.add("AMAZON_SECRET_KEY", () -> "dummy");
		registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
		registry.add("AMAZON_REGION", () -> "ap-northeast-2");
		registry.add("JWT_SECRET_KEY", () -> "0123456789012345678901234567890123456789012345678901234567890123");
		// TLS 는 이 테스트에서 쓰지 않지만, 설정 클래스들이 경로 placeholder 를 요구한다.
		// [JA] TLS はこのテストでは使わないが、設定クラスがパスのプレースホルダを要求する。
		registry.add("LOCAL_CACERT_PATH", () -> "");
		registry.add("LOCAL_CRT_PATH", () -> "");
		registry.add("LOCAL_KEY_PATH", () -> "");
		registry.add("LOCAL_KEY_STORE_PATH", () -> "");
		registry.add("LOCAL_TRUST_STORE_PATH", () -> "");
		registry.add("LOCAL_KEY_STORE_PASSWORD", () -> "");
		registry.add("LOCAL_KEY_PASSWORD", () -> "");
	}

	@Autowired
	private ApplicationContext context;

	@Autowired
	private TestRestTemplate rest;

	@LocalServerPort
	private int port;

	@Test
	@DisplayName("🔴 Feign 클라이언트 주입값은 서킷 브레이커 프록시 — 원본은 qualifier 로만, 상태 지표가 뜬다(나머지 경로)")
	void upstreamClientsAreWrappedInCircuitBreakers() {
		io.micrometer.core.instrument.MeterRegistry meters = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
		assertThat(context.getBean("catalogServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawCatalogServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.userservice.client.CatalogServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "user-catalog").gauge()).isNotNull();
		assertThat(context.getBean("orderServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawOrderServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.userservice.client.OrderServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "user-order").gauge()).isNotNull();
		assertThat(context.getBean("notificationServiceClientWithBreaker").toString()).startsWith("CircuitBreaker(");
		assertThat(context.getBean("rawNotificationServiceClient").toString()).doesNotStartWith("CircuitBreaker(");
		assertThat(context.getBean(com.project.userservice.client.NotificationServiceClient.class).toString()).as("주입 기본값").startsWith("CircuitBreaker(");
		assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC).tag("name", "user-notification").gauge()).isNotNull();
	}

	@Test
	@DisplayName("애플리케이션 컨텍스트가 실제로 뜬다")
	void contextLoads() {
		assertThat(context).isNotNull();
	}

	@Test
	@DisplayName("엔티티가 쓰는 'users' 스키마에 테이블이 생성된다")
	void schemaTablesAreCreated() throws Exception {
		// chat·coupon 은 @Table(schema=...) 를 쓰면서 스키마를 만드는 곳이 없어, DDL 이 WARN 만
		// 남기고 실패한 채 "떠 있는" 상태였다(docs/14 B-13). 테이블 존재를 명시적으로 못 박는다.
		// [JA] chat・coupon は @Table(schema=...) を使いながらスキーマを作る場所がなく、DDL が WARN だけ残して失敗したまま「起動している」状態だった(docs/14 B-13)。テーブルの存在を明示的に固定する。
		try (var conn = java.sql.DriverManager.getConnection(
						postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				var st = conn.createStatement();
				var rs = st.executeQuery(
						"SELECT count(*) FROM information_schema.tables WHERE table_schema = 'users'")) {
			rs.next();
			assertThat(rs.getInt(1))
					.as("'users' 스키마에 테이블이 하나도 없으면 DDL 이 조용히 실패한 것이다")
					.isPositive();
		}
	}

	@Test
	@DisplayName("B-11: 액추에이터 프로브는 인증에 막히지 않아야 한다")
	void actuatorProbesAreReachableWithoutAuthentication() {
		// user-service 만 Spring Security 를 쓰는데 .anyRequest().authenticated() 뿐이라
		// /actuator/health/readiness 가 401 을 돌려줬다. 그 상태로 배포하면
		//   - k8s 는 파드를 영원히 NotReady 로 두고(트래픽 미전달)
		//   - Prometheus 는 이 서비스만 스크레이프하지 못한다.
		// 핵심은 "인증에 막히지 않는가" 이다. 종합 health 는 의존성 상태에 따라 503 일 수 있고
		// 그건 인증 문제가 아니므로 401/403 만 실패로 본다.
		// [JA] user-service だけが Spring Security を使うが .anyRequest().authenticated() だけなので /actuator/health/readiness が 401 を返していた。その状態でデプロイすると
		//      k8s はポッドを永遠に NotReady にし(トラフィック不達)、Prometheus はこのサービスだけスクレイプできない。
		//      要点は「認証に阻まれないか」である。総合 health は依存の状態によって 503 でありうるが、それは認証の問題ではないので 401/403 だけを失敗とみなす。
		for (String path : new String[] {"/actuator/health", "/actuator/health/readiness",
				"/actuator/health/liveness", "/actuator/prometheus"}) {
			ResponseEntity<String> response = rest.getForEntity("http://localhost:" + port + path, String.class);
			assertThat(response.getStatusCode())
					.as("%s 가 인증에 막히면 k8s 프로브와 Prometheus 가 실패한다(docs/14 B-11)", path)
					.isNotIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
		}
	}

	@Test
	@DisplayName("프로브와 메트릭 엔드포인트는 200 을 돌려준다")
	void probeEndpointsReturnOk() {
		// liveness/readiness 는 의존성과 무관하게 컨테이너 상태만 보므로 200 이어야 한다.
		// [JA] liveness/readiness は依存と無関係にコンテナの状態だけを見るので 200 でなければならない。
		for (String path : new String[] {"/actuator/health/readiness", "/actuator/health/liveness",
				"/actuator/prometheus"}) {
			assertThat(rest.getForEntity("http://localhost:" + port + path, String.class).getStatusCode())
					.as("%s", path)
					.isEqualTo(HttpStatus.OK);
		}
	}

	@Test
	@DisplayName("보호된 API 는 여전히 401 이어야 한다 (액추에이터 개방이 전체 개방이 되면 안 된다)")
	void protectedEndpointsRemainSecured() {
		ResponseEntity<String> response =
				rest.getForEntity("http://localhost:" + port + "/api/user/me", String.class);

		assertThat(response.getStatusCode())
				.as("액추에이터를 열었다고 업무 API 까지 열리면 안 된다")
				.isEqualTo(HttpStatus.UNAUTHORIZED);
	}

	@Test
	@DisplayName("🔴 가입 확인 링크는 게이트웨이가 재작성한 /registrationConfirm 으로도 열린다 — 예전엔 401(핸들러 · 허용 규칙 모두 옛 경로뿐)")
	void registrationConfirmWorksBehindTheGateway() throws Exception {
		java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
				.followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
		for (String path : java.util.List.of("/registrationConfirm", "/user-service/registrationConfirm")) {
			java.net.http.HttpResponse<Void> response = client.send(java.net.http.HttpRequest.newBuilder(
					java.net.URI.create("http://localhost:" + port + path + "?token=not-a-real-token")).build(),
					java.net.http.HttpResponse.BodyHandlers.discarding());
			// 모르는 토큰 → 실패 화면으로 돌려보낸다(reason=invalid). 401 · 404 가 아니다.
			// [JA] 知らないトークン → 失敗画面へ戻す(reason=invalid)。401 · 404 ではない。
			assertThat(response.statusCode()).as(path).isBetween(300, 399);
			assertThat(response.headers().firstValue("Location").orElse("")).as(path).contains("verification-failed?reason=invalid");
		}
	}

	@Autowired
	private com.project.userservice.repository.jpa.PasswordResetTokenRepository passwordResetTokenRepository;

	@Autowired
	private org.springframework.transaction.PlatformTransactionManager transactionManager;

	@Test
	@DisplayName("🔴 만료된 재설정 토큰 정리가 실제 DB 에서 돈다 — 예전엔 Date 를 Instant 필드에 묶어 매번 실패했다(경고 로그뿐)")
	void expiredResetTokenPurgeRunsOnPostgres() {
		new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(s ->
				passwordResetTokenRepository.deleteAllExpiredSince(java.time.Instant.now()));
	}

	@Autowired
	private javax.sql.DataSource dataSource;

	@Autowired
	private com.project.userservice.service.AddressService addressService;

	@Test
	@DisplayName("🔴 기본 배송지를 바꿔도 '사용자당 기본 하나' 유니크 인덱스에 걸리지 않는다(실제 PostgreSQL)")
	void switchingDefaultAddressRespectsPartialUniqueIndex() {
		var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
		jdbc.update("INSERT INTO users.users (user_id, username, email, account_non_expired, account_non_locked,"
				+ " credentials_non_expired, email_verified, enabled, is_two_factor_enabled)"
				+ " VALUES (9001, 'addr-switch', 'addr-switch@example.com', true, true, true, true, true, false)");
		jdbc.update("INSERT INTO users.shipping_address (shipping_address_id, user_id, version, active, address1, city, state, zip_code)"
				+ " VALUES (9101, 9001, 0, true, 'addr-1', 'Seoul', 'Seoul', '01234'), (9102, 9001, 0, false, 'addr-2', 'Busan', 'Busan', '05678')");

		var selected = addressService.selectShipAddress("addr-switch", "9102");

		org.assertj.core.api.Assertions.assertThat(selected).isNotNull();
		org.assertj.core.api.Assertions.assertThat(jdbc.queryForList(
				"SELECT shipping_address_id FROM users.shipping_address WHERE user_id = 9001 AND active", Long.class))
				.containsExactly(9102L);
	}

	@Test
	@DisplayName("🔴 2,000자 한국어 리뷰가 저장된다 — 예전 idx_review(rating, review, size, fit)는 B-tree 행 한도(약 2.7KB)를 넘어 거절했다")
	void longKoreanReviewIsStored() {
		var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
		jdbc.update("INSERT INTO users.users (user_id, username, email, account_non_expired, account_non_locked,"
				+ " credentials_non_expired, email_verified, enabled, is_two_factor_enabled)"
				+ " VALUES (9002, 'long-review', 'long-review@example.com', true, true, true, true, true, false)");
		jdbc.update("INSERT INTO users.review_style (rstyle_id, version, color, image) VALUES (9201, 0, 'black', 'img')");
		// 무작위 음절 — 압축으로 줄어들지 않는 실제 문장에 가깝게(같은 글자 반복은 압축돼 한도를 넘지 않는다).
		// [JA] ランダムな音節 — 圧縮で縮まない実際の文に近く(同じ文字の繰り返しは圧縮されて上限を超えない)。
		var random = new java.util.Random(42);
		var text = new StringBuilder();
		for (int i = 0; i < 2000; i++) {
			text.append((char) (0xAC00 + random.nextInt(11172)));
		}
		jdbc.update("INSERT INTO users.review (review_id, version, rating, product_id, rstyle_id, user_id, review, size, fit)"
				+ " VALUES (9301, 0, 5, 1, 9201, 9002, ?, 'L', 'Large')", text.toString());
		org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
				"SELECT char_length(review) FROM users.review WHERE review_id = 9301", Integer.class)).isEqualTo(2000);
	}

	@Test
	@DisplayName("🔴 관리자가 한 일은 감사 표에 두 줄로 남고, 손님의 같은 요청은 남지 않는다(docs/140)")
	void adminWritesAreAudited() throws Exception {
		// 이 서비스는 게이트웨이 헤더가 아니라 자기가 검증한 토큰의 신원(SecurityContext)을 읽는다.
		// [JA] このサービスはゲートウェイのヘッダーではなく、自分で検証したトークンの身元(SecurityContext)を読む。
		var admin = context.getBean(com.project.userservice.controller.AdminController.class);
		var authority = new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN");
		var principal = new com.project.userservice.security.service.UserDetailsImpl(7L, "admin", "admin@example.test", "x", false, true, java.util.List.of(authority));
		org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
				new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
		try {
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> admin.updateUserRole("999999", "ROLE_SUPPORT")).isInstanceOf(com.project.common.audit.AdminReauthRequiredException.class);   // 토큰이 없는 호출 = 로그인 시각을 모른다 ／ [JA] トークンなしの呼び出し = ログイン時刻が不明
		} finally {
			org.springframework.security.core.context.SecurityContextHolder.clearContext();
		}
		var rows = new org.springframework.jdbc.core.JdbcTemplate(context.getBean(javax.sql.DataSource.class)).queryForList(
				"SELECT concat_ws(' ', phase, actor_id, action, target, detail, outcome, http_status) FROM users.admin_audit ORDER BY id", String.class);
		assertThat(rows).containsExactly("ATTEMPT 7 USER_ROLE 999999 ROLE_SUPPORT", "RESULT 7 USER_ROLE 999999 ROLE_SUPPORT REJECTED 403");
	}
}
