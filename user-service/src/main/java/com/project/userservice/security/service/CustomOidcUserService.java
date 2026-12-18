package com.project.userservice.security.service;

import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;

import com.project.userservice.dto.CustomOAuth2User;
import com.project.userservice.dto.CustomOidcUser;

/**
 * OIDC 소셜 로그인(구글·LINE)의 사용자 적재.
 *
 * <p>{@code openid} scope 가 있는 등록(구글 — {@code CommonOAuth2Provider.GOOGLE})은 스프링이 <b>OAuth2 가 아니라
 * OIDC 경로</b>로 처리한다 — 그 경로는 {@code userInfoEndpoint().userService(...)} 가 아니라 {@code oidcUserService(...)} 를
 * 부른다. 이 클래스가 없으면 {@link CustomOAuth2UserService} 가 불리지 않아 새 사용자가 만들어지지 않고, 성공 핸들러가
 * {@code DefaultOidcUser} 를 {@code CustomOAuth2User} 로 형 변환하다 실패한다.
 *
 * <p>ID 토큰 검증(서명·iss·aud·exp·nonce)과 userinfo 조회는 스프링의 {@link OidcUserService} 에 맡기고, 계정 연결은
 * OAuth2 경로와 같은 {@link CustomOAuth2UserService#resolve} 로 한다 — 규칙이 두 벌이 되지 않게.
 *
 * <p>[JA] OIDC ソーシャルログイン(Google・LINE)のユーザー読み込み。
 *
 * <p>{@code openid} scope を持つ登録(Google — {@code CommonOAuth2Provider.GOOGLE})を、Spring は<b>OAuth2 ではなく
 * OIDC の経路</b>で処理する — その経路は {@code userInfoEndpoint().userService(...)} ではなく {@code oidcUserService(...)} を
 * 呼ぶ。このクラスが無いと {@link CustomOAuth2UserService} が呼ばれず新規ユーザーは作られず、成功ハンドラが
 * {@code DefaultOidcUser} を {@code CustomOAuth2User} にキャストしようとして失敗する。
 *
 * <p>ID トークンの検証(署名・iss・aud・exp・nonce)と userinfo の取得は Spring の {@link OidcUserService} に任せ、
 * アカウント連携は OAuth2 経路と同じ {@link CustomOAuth2UserService#resolve} で行う — ルールが二重にならないように。
 */
@Service
public class CustomOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {

    private final CustomOAuth2UserService accounts;

    /** 스프링의 검증 경로. 테스트가 바꿔 끼울 수 있게 필드로 둔다. */
    // [JA] Spring の検証経路。テストで差し替えられるようフィールドにしておく。
    OAuth2UserService<OidcUserRequest, OidcUser> delegate = new OidcUserService();

    public CustomOidcUserService(CustomOAuth2UserService accounts) {
        this.accounts = accounts;
    }

    @Override
    public OidcUser loadUser(OidcUserRequest userRequest) throws OAuth2AuthenticationException {
        OidcUser verified = delegate.loadUser(userRequest);
        CustomOAuth2User resolved = accounts.resolve(userRequest.getClientRegistration().getRegistrationId(),
                verified.getClaims(), userRequest.getAccessToken().getTokenValue());
        return new CustomOidcUser(resolved, verified);
    }
}
