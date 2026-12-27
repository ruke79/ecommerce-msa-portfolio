package com.project.userservice.security.oauth2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import com.project.userservice.security.oauth2.repository.RedisOAuth2AuthorizationRequestRepository;

/**
 * 인가 요청의 <b>직렬화 왕복</b> — Redis 없이, 진짜 저장/복원 코드 경로로.
 *
 * <p>여기가 이 변경에서 가장 조용히 깨질 수 있는 곳이다. {@link OAuth2AuthorizationRequest}
 * 는 평범한 DTO 가 아니라 스프링 시큐리티의 Jackson 믹스인이 있어야 복원되고, 그 믹스인은
 * 다형 타입 정보(@class)를 켠 매퍼를 전제한다. 설정이 하나라도 빠지면 <b>저장은 되는데
 * 복원이 안 되는</b> 형태로 나타나고, 사용자에게는 "로그인이 그냥 안 돼요"로만 보인다.
 *
 * <p>특히 {@code code_verifier} 가 살아남는지를 본다. 그 값이 유실되면 프로바이더는
 * 인가까지 정상 처리한 뒤 <b>토큰 교환에서만</b> 거부하므로, 증상이 나타나는 지점과
 * 원인이 있는 지점이 멀어진다.
 *
 * <p>Redis 자체의 동작(GETDEL·TTL·파드 간 공유)은 컨테이너가 필요하므로
 * {@code RedisOAuth2AuthorizationRequestRepositoryTest} 가 맡는다.
 *
 * <p>[JA] 認可リクエストの<b>シリアライズ往復</b> — Redis なしで、本物の保存/復元コード経路で。
 * ここがこの変更で最も静かに壊れうる箇所である。{@link OAuth2AuthorizationRequest} は普通の DTO ではなく、
 * Spring Security の Jackson ミックスインがないと復元されず、そのミックスインは多態型情報(@class)を有効にしたマッパーを前提とする。
 * 設定が一つでも抜けると<b>保存はできるのに復元できない</b>形で現れ、ユーザーには「ログインがなぜかできない」としか見えない。
 * 特に {@code code_verifier} が生き残るかを見る。その値が失われるとプロバイダーは認可まで正常に処理した後
 * <b>トークン交換でだけ</b>拒否するので、症状が出る箇所と原因のある箇所が離れる。
 * Redis 自体の動作(GETDEL・TTL・Pod 間共有)はコンテナが必要なので {@code RedisOAuth2AuthorizationRequestRepositoryTest} が受け持つ。
 */
@DisplayName("인가 요청 직렬화 왕복")
class RedisAuthorizationRequestSerializationTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private RedisOAuth2AuthorizationRequestRepository repository;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        repository = new RedisOAuth2AuthorizationRequestRepository(redis, 600);
    }

    /** 운영에서 실제로 만들어지는 것과 같은 모양 — PKCE 커스터마이저를 통과시킨다. */
    // [JA] 運用で実際に作られるのと同じ形 — PKCE カスタマイザーを通す。
    private static OAuth2AuthorizationRequest pkceRequest() {
        OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("test-client-id")
                .redirectUri("https://shop.example.com/user-service/login/oauth2/code/google")
                .scopes(java.util.Set.of("openid", "profile", "email"))
                .state("test-state-abc123");

        // 실제 리졸버가 쓰는 그 커스터마이저를 그대로 통과시킨다 — 손으로 흉내 내면
        // 스프링이 형식을 바꿨을 때 테스트만 통과하고 운영이 깨진다.
        // [JA] 実際のリゾルバーが使うそのカスタマイザーをそのまま通す — 手で真似ると、
        //      Spring が形式を変えたときにテストだけ通って運用が壊れる。
        OAuth2AuthorizationRequestCustomizers.withPkce().accept(builder);

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("registration_id", "google");
        return builder.attributes(a -> a.putAll(attrs)).build();
    }

    private OAuth2AuthorizationRequest saveThenLoad(OAuth2AuthorizationRequest original) {
        repository.saveAuthorizationRequest(original, new MockHttpServletRequest(),
                new MockHttpServletResponse());

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("oauth2:authreq:" + original.getState()), json.capture(),
                any(Duration.class));

        // 저장된 그 문자열을 그대로 되돌려준다 — Redis 가 하는 일이 정확히 이것이다.
        // [JA] 保存されたその文字列をそのまま返す — Redis がすることはまさにこれである。
        when(valueOps.get(anyString())).thenReturn(json.getValue());

        MockHttpServletRequest callback = new MockHttpServletRequest();
        callback.setParameter("state", original.getState());
        return repository.loadAuthorizationRequest(callback);
    }

    @Test
    @DisplayName("code_verifier 가 왕복에서 살아남는다 — 유실되면 토큰 교환에서만 터진다")
    void codeVerifier_survivesRoundTrip() {
        OAuth2AuthorizationRequest original = pkceRequest();
        String verifier = (String) original.getAttributes().get("code_verifier");
        assertThat(verifier).as("전제: 원본에 verifier 가 있어야 한다").isNotBlank();

        OAuth2AuthorizationRequest restored = saveThenLoad(original);

        assertThat(restored).isNotNull();
        assertThat(restored.getAttributes().get("code_verifier")).isEqualTo(verifier);
    }

    @Test
    @DisplayName("state·redirectUri·scope·additionalParameters 도 그대로 돌아온다")
    void allFields_surviveRoundTrip() {
        OAuth2AuthorizationRequest original = pkceRequest();
        OAuth2AuthorizationRequest restored = saveThenLoad(original);

        assertThat(restored.getState()).isEqualTo(original.getState());
        assertThat(restored.getClientId()).isEqualTo(original.getClientId());
        assertThat(restored.getRedirectUri()).isEqualTo(original.getRedirectUri());
        assertThat(restored.getAuthorizationUri()).isEqualTo(original.getAuthorizationUri());
        assertThat(restored.getScopes()).isEqualTo(original.getScopes());
        assertThat(restored.getGrantType()).isEqualTo(original.getGrantType());

        // 프로바이더로 나가는 PKCE 파라미터.
        // [JA] プロバイダーへ出ていく PKCE パラメーター。
        assertThat(restored.getAdditionalParameters().get("code_challenge"))
                .isEqualTo(original.getAdditionalParameters().get("code_challenge"));
        assertThat(restored.getAdditionalParameters().get("code_challenge_method")).isEqualTo("S256");

        // 콜백에서 어느 프로바이더였는지 알아내는 데 쓰인다 — 빠지면 콜백이 깨진다.
        // [JA] コールバックでどのプロバイダーだったかを知るのに使う — 抜けるとコールバックが壊れる。
        assertThat(restored.getAttributes().get("registration_id")).isEqualTo("google");
    }

    @Test
    @DisplayName("state 파라미터가 없는 콜백은 조회를 시도하지 않는다")
    void noStateParameter_doesNotHitRedis() {
        // state 없는 콜백은 위조이거나 잘못 연결된 요청이다. Redis 에 물어볼 이유가 없고,
        // null 키로 조회하면 그쪽에서 NPE 가 난다.
        // [JA] state のないコールバックは偽造か誤って結ばれたリクエストである。Redis に問い合わせる理由がなく、
        //      null キーで照会するとそちらで NPE が出る。
        assertThat(repository.loadAuthorizationRequest(new MockHttpServletRequest())).isNull();
        verify(valueOps, never()).get(anyString());
    }

    @Test
    @DisplayName("null 저장은 삭제로 해석된다 — 계약대로")
    void savingNull_removesInstead() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("state", "test-state-abc123");

        repository.saveAuthorizationRequest(null, request, new MockHttpServletResponse());

        verify(valueOps).getAndDelete("oauth2:authreq:test-state-abc123");
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("state 없는 인가 요청은 저장을 거부한다 — CSRF 방어가 없다는 뜻이므로")
    void requestWithoutState_isRejected() {
        OAuth2AuthorizationRequest noState = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("test-client-id")
                .redirectUri("https://shop.example.com/cb")
                .build();

        assertThatThrownBy(() -> repository.saveAuthorizationRequest(noState,
                new MockHttpServletRequest(), new MockHttpServletResponse()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("깨진 값은 null 로 처리하고 그 항목을 지운다 — 같은 오류를 반복하지 않게")
    void corruptValue_isDiscarded() {
        when(valueOps.get(anyString())).thenReturn("{이건 JSON 이 아니다");

        MockHttpServletRequest callback = new MockHttpServletRequest();
        callback.setParameter("state", "test-state-abc123");

        assertThat(repository.loadAuthorizationRequest(callback)).isNull();
        verify(redis).delete("oauth2:authreq:test-state-abc123");
    }

    /**
     * 옮기기 전 Jackson 2 판이 저장한 글자 그대로 — 로그인 도중에 배포되면 새 파드가 이것을 읽는다(그 반대도).
     * [JA] 移行前の Jackson 2 版が保存した文字列そのまま — ログインの途中でデプロイされると新しい Pod がこれを読む(逆も)。
     */
    private static final String SAVED_BY_JACKSON2 = "{\"@class\":\"org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest\","
            + "\"authorizationUri\":\"https://idp.example.com/auth\",\"authorizationGrantType\":{\"value\":\"authorization_code\"},"
            + "\"responseType\":{\"value\":\"code\"},\"clientId\":\"cid\",\"redirectUri\":\"https://shop.example.com/cb\","
            + "\"scopes\":[\"java.util.Collections$UnmodifiableSet\",[\"openid\",\"email\"]],\"state\":\"st-1\","
            + "\"additionalParameters\":{\"@class\":\"java.util.Collections$UnmodifiableMap\",\"nonce\":\"n1\"},"
            + "\"authorizationRequestUri\":\"https://idp.example.com/auth?response_type=code&client_id=cid&scope=openid%20email&state=st-1"
            + "&redirect_uri=https://shop.example.com/cb&nonce=n1\",\"attributes\":{\"@class\":\"java.util.Collections$UnmodifiableMap\","
            + "\"code_verifier\":\"verifier-1\",\"registration_id\":\"google\"}}";

    private static OAuth2AuthorizationRequest frozenRequest() {
        return OAuth2AuthorizationRequest.authorizationCode().authorizationUri("https://idp.example.com/auth").clientId("cid")
                .redirectUri("https://shop.example.com/cb")
                .scopes(new java.util.LinkedHashSet<>(java.util.List.of("openid", "email"))).state("st-1")
                .additionalParameters(p -> p.put("nonce", "n1"))
                .attributes(a -> {
                    a.put("code_verifier", "verifier-1");
                    a.put("registration_id", "google");
                }).build();
    }

    private String saved(OAuth2AuthorizationRequest request) {
        repository.saveAuthorizationRequest(request, new MockHttpServletRequest(), new MockHttpServletResponse());
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("oauth2:authreq:" + request.getState()), json.capture(), any(Duration.class));
        return json.getValue();
    }

    private OAuth2AuthorizationRequest load(String json) {
        when(valueOps.get(anyString())).thenReturn(json);
        MockHttpServletRequest callback = new MockHttpServletRequest();
        callback.setParameter("state", "st-1");
        return repository.loadAuthorizationRequest(callback);
    }

    @Test
    @DisplayName("🔴 배포 중의 로그인 — 옛 파드(Jackson 2)가 저장한 인가 요청을 읽고, 저장하는 글자도 그때와 같다")
    void sameStoredFormAsJackson2() {
        assertThat(saved(frozenRequest())).isEqualTo(SAVED_BY_JACKSON2);

        OAuth2AuthorizationRequest restored = load(SAVED_BY_JACKSON2);
        assertThat(restored).usingRecursiveComparison().isEqualTo(frozenRequest());
        assertThat(restored.getAttributes()).containsEntry("code_verifier", "verifier-1").containsEntry("registration_id", "google");
    }

    @Test
    @DisplayName("옛 파드(Jackson 2)가 새 파드의 인가 요청을 읽는다 — 되돌림 · 롤링 중(5단계에서 지운다)")
    @SuppressWarnings({"removal", "deprecation"})
    void oldPodReadsWhatTheNewPodSaved() throws Exception {
        var old = new com.fasterxml.jackson.databind.ObjectMapper();
        old.registerModules(org.springframework.security.jackson2.SecurityJackson2Modules.getModules(getClass().getClassLoader()));
        old.registerModule(new org.springframework.security.oauth2.client.jackson2.OAuth2ClientJackson2Module());

        assertThat(old.writeValueAsString(frozenRequest())).as("고정한 글자가 실제 Jackson 2 의 것인가").isEqualTo(SAVED_BY_JACKSON2);
        assertThat(old.readValue(saved(frozenRequest()), OAuth2AuthorizationRequest.class))
                .usingRecursiveComparison().isEqualTo(frozenRequest());
    }

    /** 만들기 쉬운 클래스 — 허용 목록이 아니라 다른 까닭으로 실패하면 시험이 거짓 초록이 된다. [JA] 作りやすいクラス — 別の理由で失敗すると偽の緑になる。 */
    public static class NotAllowed {
        static boolean created;

        public NotAllowed() {
            created = true;
        }
    }

    /**
     * 저장된 글자의 {@code @class} 는 아무 클래스나 만들게 하지 않는다 — Redis 에 쓸 수 있는 쪽이 앱에서 코드를 부르는 길이 된다.
     * [JA] 保存された文字列の {@code @class} で任意のクラスを作らせない — Redis へ書ける側がアプリのコードを呼ぶ道になる。
     */
    @Test
    @DisplayName("🔴 허용 목록 밖의 @class 는 만들지 않는다 — 읽지 못한 값으로 다룬다")
    void classOutsideAllowList_isRejected() {
        String bad = SAVED_BY_JACKSON2.replace("\"registration_id\":\"google\"",
                "\"registration_id\":{\"@class\":\"" + NotAllowed.class.getName() + "\"}");
        assertThat(bad).isNotEqualTo(SAVED_BY_JACKSON2);
        NotAllowed.created = false;
        assertThat(load(bad)).isNull();
        assertThat(NotAllowed.created).as("허용 목록 밖의 클래스를 만들었다").isFalse();
        verify(redis).delete("oauth2:authreq:st-1");
    }
}
