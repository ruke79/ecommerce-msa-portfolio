package com.project.userservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.event.CustomerTier;
import com.project.userservice.message.UserOutboxHelper;
import com.project.userservice.message.repository.jpa.OutboxEventRepository;
import com.project.userservice.message.model.OutboxEvent;
import com.project.userservice.model.User;

/**
 * docs/133 §5-3 — 합성 고객은 어떤 고객군에도 들지 않고, 가입 이벤트에 합성 표시를 싣는다(coupon 이 가입 쿠폰을 건너뛴다).
 * [JA] docs/133 §5-3 — 合成顧客はどの顧客層にも入らず、加入イベントに合成の印を載せる(coupon が加入クーポンを飛ばす)。
 */
@DisplayName("docs/133 P1-2 — 합성 고객의 고객군 · 가입 이벤트")
class SyntheticAudienceTest {

    private static User user(String signUpMethod) {
        User u = new User("journey01", "journey-01@synthetic.invalid", "pw");
        u.setUserId(9001L);
        u.setCreatedAt(LocalDateTime.now().minusDays(1));
        u.setTier(CustomerTier.GOLD);
        u.setLifetimeOrderCount(5);
        u.setSignUpMethod(signUpMethod);
        return u;
    }

    @Test
    @DisplayName("🔴 합성 고객의 고객군은 비어 있다 — 신규 · 구매 · 등급 어디에도 들지 않는다 · 보통 손님은 그대로")
    void syntheticHasNoSegments() {
        SegmentService service = new SegmentService();
        ReflectionTestUtils.setField(service, "newUserDays", 30);

        assertThat(service.segmentsOf(user(User.SYNTHETIC_SIGN_UP_METHOD))).isEmpty();
        assertThat(service.segmentsOf(user("email"))).isNotEmpty();
    }

    @Test
    @DisplayName("🔴 가입 이벤트(user-created)에 합성 표시 — 합성은 true, 보통 가입은 false")
    void userCreatedCarriesTheFlag() throws Exception {
        OutboxEventRepository repo = mock(OutboxEventRepository.class);
        JsonMapper mapper = com.project.common.json.PlainJson.MAPPER;
        UserOutboxHelper helper = new UserOutboxHelper(repo, mapper,
                mock(com.project.common.outbox.OutboxTraceContext.class),
                mock(com.project.common.outbox.OutboxRelayTrigger.class),
                mock(com.project.userservice.message.RegistrationMailTrigger.class));

        helper.recordUserCreated(user(User.SYNTHETIC_SIGN_UP_METHOD));
        helper.recordUserCreated(user("email"));

        ArgumentCaptor<OutboxEvent> saved = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(repo, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(mapper.readTree(saved.getAllValues().get(0).getPayload()).get("synthetic").asBoolean(false)).isTrue();
        assertThat(mapper.readTree(saved.getAllValues().get(1).getPayload()).get("synthetic").asBoolean(false)).isFalse();
    }
}
