package com.project.common.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * 손님 IP 를 <b>세거나 제한할 때</b>의 단위 — IPv4 는 주소 그대로, IPv6 는 앞 64비트({@code /64}).
 *
 * <p>IPv6 는 회선 하나가 {@code /64} 를 통째로 받고, 그 안의 주소 2^64 개는 손님이 마음대로 고른다(OS 의 임시 주소도 저절로 바뀐다).
 * 주소 전체를 열쇠로 쓰면 '클라이언트가 고를 수 있는 값은 열쇠가 될 수 없다'(게이트웨이 {@code CustomUserKeyResolver})가 깨진다 —
 * 요청마다 새 유입 제한 버킷을 얻고, '서로 다른 출처 N 곳' 문턱을 혼자 채운다(docs/138 §7-1 ②-가).
 *
 * <p>더 넓게 접지 않는 까닭: 휴대전화는 기기마다 {@code /64} 하나를 받아, {@code /56} 이나 {@code /48} 로 접으면 서로 다른 손님이 한
 * 버킷을 나눠 쓴다. 남는 한계: {@code /56} 을 받는 집은 {@code /64} 를 256개 고를 수 있다 — 무한이 256 이 된 것이지 1 은 아니다.
 *
 * <p>IPv4 가 IPv6 꼴로 온 것({@code ::ffff:a.b.c.d})은 IPv4 로 본다 — 접으면 모든 IPv4 손님이 하나가 된다. 주소로 읽히지 않는 값은
 * 그대로 돌려준다. 이름 풀이(DNS)는 하지 않는다.
 *
 * <p>[JA] 客の IP を数える · 制限するときの単位 — IPv4 はそのまま、IPv6 は先頭 64 ビット。IPv6 は一回線が {@code /64} を丸ごと受け取り、
 * その中のアドレスは客が自由に選べるため、全体をキーにすると要求ごとに新しいバケットが得られ「異なる出所 N 件」も一人で満たせる。
 * {@code /56} を受け取る家庭は {@code /64} を 256 個選べる、という限界は残る。IPv4 射影アドレスは IPv4 として扱う。DNS は引かない。
 */
public final class ClientNetwork {

    /** 이 모양만 {@link InetAddress} 에 넘긴다 — ':' 이 든 16진수 글자뿐이라 호스트 이름으로 풀리지 않는다. */
    // [JA] この形だけを InetAddress に渡す — ':' を含む 16 進の文字だけなので、ホスト名として引かれない。
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9a-fA-F:][0-9a-fA-F:.]*:[0-9a-fA-F:.]*");

    private ClientNetwork() {
    }

    /** IPv4 는 그대로, IPv6 는 {@code 2001:db8:1:2::/64} 꼴, null 은 null. [JA] IPv4 はそのまま、IPv6 は {@code /64} の形、null は null。 */
    public static String of(String ip) {
        if (ip == null) {
            return null;
        }
        String address = ip.trim();
        int zone = address.indexOf('%');   // fe80::1%eth0 — 소켓 주소에 붙는 인터페이스 이름 ／ [JA] ソケットアドレスに付くインターフェース名
        String literal = zone < 0 ? address : address.substring(0, zone);
        if (!IPV6_LITERAL.matcher(literal).matches()) {
            return address;
        }
        try {
            InetAddress parsed = InetAddress.getByName(literal);
            if (!(parsed instanceof Inet6Address)) {
                return parsed.getHostAddress();   // ::ffff:a.b.c.d
            }
            byte[] b = parsed.getAddress();
            StringBuilder prefix = new StringBuilder(24);
            for (int i = 0; i < 8; i += 2) {
                prefix.append(Integer.toHexString((b[i] & 0xff) << 8 | b[i + 1] & 0xff)).append(':');
            }
            return prefix.append(":/64").toString();
        } catch (UnknownHostException e) {
            return address;
        }
    }
}
