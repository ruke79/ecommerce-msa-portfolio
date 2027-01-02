package com.project.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("손님 IP 의 단위 — IPv4 는 주소, IPv6 는 /64")
class ClientNetworkTest {

    @Test
    @DisplayName("🔴 같은 /64 의 주소는 모두 하나 — 줄여 쓴 꼴 · 대문자 · 인터페이스 이름이 달라도")
    void sameLineIsOne() {
        assertThat(new String[] {"2001:db8:1:2::1", "2001:db8:1:2:ffff:ffff:ffff:ffff", "2001:0DB8:0001:0002:0:0:0:9",
                " 2001:db8:1:2::3 ", "2001:db8:1:2::1%eth0"})
                .extracting(ClientNetwork::of).containsOnly("2001:db8:1:2::/64");
    }

    @Test
    @DisplayName("다른 /64 는 다르다 — 이웃 회선을 한데 묶지 않는다")
    void otherLineIsOther() {
        assertThat(ClientNetwork.of("2001:db8:1:3::1")).isEqualTo("2001:db8:1:3::/64");
    }

    @Test
    @DisplayName("IPv4 는 주소 그대로 — 이웃 주소와 묶지 않는다")
    void ipv4IsWhole() {
        assertThat(ClientNetwork.of("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(ClientNetwork.of(" 203.0.113.8 ")).isEqualTo("203.0.113.8");
    }

    @Test
    @DisplayName("🔴 IPv6 꼴로 온 IPv4 는 IPv4 — 접으면 모든 IPv4 손님이 하나가 된다")
    void mappedIpv4StaysApart() {
        assertThat(ClientNetwork.of("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(ClientNetwork.of("::ffff:203.0.113.8")).isEqualTo("203.0.113.8");
    }

    @Test
    @DisplayName("주소로 읽히지 않으면 그대로 — 던지지 않고 이름을 풀지도 않는다")
    void unreadableIsUntouched() {
        assertThat(ClientNetwork.of(null)).isNull();
        assertThat(new String[] {"", "localhost", "a:b:c", "12345::1", ":::", "[2001:db8::1]:443"})
                .allSatisfy(v -> assertThat(ClientNetwork.of(v)).isEqualTo(v));
    }
}
