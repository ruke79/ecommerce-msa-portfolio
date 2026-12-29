package com.project.userservice.security.service;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.AccessLevel;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.project.userservice.model.User;

@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
@Setter
public class UserDetailsImpl implements UserDetails {
    private static final long serialVersionUID = 1L;

    private Long id;
    private String username;
    private String email;

    @JsonIgnore
    private String password;

    private boolean is2faEnabled;

    /**
     * 계정 활성 여부 — <b>메일 인증의 게이트</b>.
     *
     * <p>엔티티의 값을 담는다 — {@code true} 로 고정하면 {@code APP_REQUIRE_EMAIL_VERIFICATION=true} 로 계정을
     * {@code enabled=false} 로 만들어도 그대로 로그인된다(docs/38 §1.4).
     *
     * <p>[JA] アカウント有効かどうか — <b>メール認証のゲート</b>。
     * エンティティの値を入れる — {@code true} に固定すると {@code APP_REQUIRE_EMAIL_VERIFICATION=true} でアカウントを
     * {@code enabled=false} にしてもそのままログインできてしまう(docs/38 §1.4)。
     */
    private boolean enabled;

    private Collection<? extends GrantedAuthority> authorities;

    /**
     * 공개 데모 · 합성 여정 계정인가 — 로그인 토큰의 표시({@code JwtUtils.DEMO_CLAIM} · {@code SYNTHETIC_CLAIM})가 된다. 게이트웨이가 그 표시로 판정한다.
     * [JA] 公開デモ · 合成の旅のアカウントか — ログイントークンの印になり、ゲートウェイがそれで判定する。
     */
    @JsonIgnore
    private boolean demo;
    @JsonIgnore
    private boolean synthetic;

    public UserDetailsImpl(Long id, String username, String email, String password,
                           boolean is2faEnabled, boolean enabled,
                           Collection<? extends GrantedAuthority> authorities) {
        this.id = id;
        this.username = username;
        this.email = email;
        this.password = password;
        this.is2faEnabled = is2faEnabled;
        this.enabled = enabled;
        this.authorities = authorities;
    }

    public static UserDetailsImpl build(User user) {
        GrantedAuthority authority = new SimpleGrantedAuthority(user.getRole().getRoleName().name());

        UserDetailsImpl details = new UserDetailsImpl(
                user.getUserId(),
                user.getUsername(),
                user.getEmail(),
                user.getPassword(),
                // 로그인 2단계가 필요한가 — TOTP 든 SMS 든(docs/24 §10). SMS 를 이 값에 넣지 않으면 SMS 만 켠 계정은 비밀번호로 끝난다.
                // [JA] ログイン 2 段階目が必要か — TOTP でも SMS でも(docs/24 §10)。SMS をこの値に入れないと SMS だけ有効なアカウントはパスワードで終わる。
                user.requiresTwoFactor(),
                user.isEnabled(),
                List.of(authority) // Wrapping the single authority in a list
        );
        details.accountNonLocked = user.isAccountNonLocked();
        details.accountNonExpired = user.isAccountNonExpired();
        details.credentialsNonExpired = user.isCredentialsNonExpired();
        details.demo = user.isDemo();
        details.synthetic = user.isSynthetic();
        return details;
    }


    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    public Long getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    @Override
    public String getPassword() {
        return password;
    }

    @Override
    public String getUsername() {
        return username;
    }

    /**
     * 관리자가 정하는 계정 상태 셋 — 잠금 · 계정 만료 · 자격 만료({@code User} 의 같은 이름 필드, AdminController).
     *
     * <p>엔티티의 값이고 {@code CustomAuthenticationProvider} 가 비밀번호가 맞은 뒤 검사한다 — {@code true} 로 고정하면
     * 관리자가 잠가도 비밀번호 로그인이 통과한다.
     *
     * <p>로그인 5회 실패의 자동 잠금은 여기가 아니다 — Redis 의 잠금 키로 {@code LoginAttemptService} 가 판정 · 강제한다
     * (그것을 여기에 섞으면 남이 비밀번호를 틀려 내 갱신까지 끊게 된다). 만료 날짜 열({@code accountExpiryDate} 등)은 아직
     * 판정에 쓰지 않는다 — 불리언만 본다.
     */
    // [JA] 管理者が決めるアカウント状態の三つ。エンティティの値で(true 固定だと管理者のロックをパスワードログインが通る)、
    //      CustomAuthenticationProvider がパスワード一致の後に検査する。自動ロック(5 回失敗)は別。
    private boolean accountNonLocked = true;
    private boolean accountNonExpired = true;
    private boolean credentialsNonExpired = true;

    @Override
    public boolean isAccountNonExpired() {
        return accountNonExpired;
    }

    @Override
    public boolean isAccountNonLocked() {
        return accountNonLocked;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return credentialsNonExpired;
    }

    /** 메일 인증 게이트. 하드코딩이 아니라 <b>엔티티의 값</b>이다 — 위 {@link #enabled} 주석 참조. */
    // [JA] メール認証のゲート。ハードコードではなくエンティティの値である — 上の {@link #enabled} のコメント参照。
    @Override
    public boolean isEnabled() {
        return enabled;
    }

    // 이름을 적어 둔다 — 숫자로 시작하는 이름은 Jackson 3 이 속성으로 뽑지 않는다(docs/104 §2-3). [JA] 名前を明記する — 数字で始まる名前を Jackson 3 はプロパティにしない
    @com.fasterxml.jackson.annotation.JsonProperty("2faEnabled")
    public boolean is2faEnabled() {
        return is2faEnabled;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (o == null || getClass() != o.getClass())
            return false;
        UserDetailsImpl user = (UserDetailsImpl) o;
        return Objects.equals(id, user.id);
    }
}
