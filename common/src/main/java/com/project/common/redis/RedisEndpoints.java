package com.project.common.redis;

import java.util.ArrayList;
import java.util.List;

import org.springframework.core.env.PropertyResolver;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;

/**
 * 공용 Redis 의 주소 — 단일 노드 또는 Sentinel(docs/119 §4).
 *
 * <p>연결 팩토리를 손으로 만드는 서비스(user · catalog · order)는 Boot 의 {@code spring.data.redis.sentinel.*} 를 읽지 않는다 —
 * 그대로 두면 Sentinel 로 바꿔도 옛 단일 주소로 붙는다. 그 서비스들은 주소를 여기서만 만든다(가드 {@code RedisEndpointGuardTest}).
 * {@code spring.data.redis.sentinel.master} 가 비어 있으면 지금과 같은 단일 노드다.
 *
 * <p>[JA] 共用 Redis のアドレス — 単一ノードか Sentinel。接続ファクトリを手で作るサービスは Boot の sentinel 設定を読まないので、
 * アドレスはここでだけ作る。{@code spring.data.redis.sentinel.master} が空なら今と同じ単一ノード。
 */
public final class RedisEndpoints {

    public static final String HOST = "spring.data.redis.host";
    public static final String PORT = "spring.data.redis.port";
    public static final String PASSWORD = "spring.data.redis.password";
    public static final String SENTINEL_MASTER = "spring.data.redis.sentinel.master";
    public static final String SENTINEL_NODES = "spring.data.redis.sentinel.nodes";
    public static final String SENTINEL_PASSWORD = "spring.data.redis.sentinel.password";

    private RedisEndpoints() {
    }

    /** Sentinel 을 쓰는가 — 마스터 이름이 있을 때만. [JA] マスター名があるときだけ Sentinel */
    public static boolean sentinel(PropertyResolver env) {
        return isSet(env.getProperty(SENTINEL_MASTER));
    }

    /**
     * 설정에서 주소를 만든다 — {@code LettuceConnectionFactory(RedisConfiguration, LettuceClientConfiguration)} 에 그대로 넘긴다.
     * [JA] 設定からアドレスを作る — そのまま LettuceConnectionFactory に渡す。
     */
    public static RedisConfiguration from(PropertyResolver env) {
        String password = env.getProperty(PASSWORD);
        if (!sentinel(env)) {
            RedisStandaloneConfiguration single = new RedisStandaloneConfiguration();
            single.setHostName(env.getProperty(HOST, "localhost"));
            single.setPort(env.getProperty(PORT, Integer.class, 6379));
            single.setPassword(isSet(password) ? RedisPassword.of(password) : RedisPassword.none());
            return single;
        }
        RedisSentinelConfiguration sentinel = new RedisSentinelConfiguration();
        sentinel.master(env.getProperty(SENTINEL_MASTER).trim());
        for (RedisNode node : nodes(env.getProperty(SENTINEL_NODES))) {
            sentinel.addSentinel(node);
        }
        // 데이터 노드(주 · 복제)의 비밀번호와 Sentinel 자신의 비밀번호는 따로다 — Boot 와 같은 키(docs/119 §3: 운영은 둘 다 같은 Secret)
        // [JA] データノードのパスワードと Sentinel 自身のパスワードは別 — Boot と同じキー
        sentinel.setPassword(isSet(password) ? RedisPassword.of(password) : RedisPassword.none());
        String sentinelPassword = env.getProperty(SENTINEL_PASSWORD);
        if (isSet(sentinelPassword)) {
            sentinel.setSentinelPassword(RedisPassword.of(sentinelPassword));
        }
        return sentinel;
    }

    /** {@code 호스트:포트,호스트:포트} — 하나도 없거나 포트가 없으면 기동을 멈춘다(조용히 단일로 떨어지지 않게). [JA] 一つもないかポートがなければ起動を止める(黙って単一に落ちないように)。 */
    static List<RedisNode> nodes(String value) {
        List<RedisNode> nodes = new ArrayList<>();
        if (value != null) {
            for (String part : value.split(",")) {
                String hostPort = part.trim();
                if (hostPort.isEmpty()) {
                    continue;
                }
                int colon = hostPort.lastIndexOf(':');
                if (colon <= 0 || colon == hostPort.length() - 1) {
                    throw new IllegalStateException(SENTINEL_NODES + " must be host:port[,host:port] — got " + hostPort);
                }
                nodes.add(new RedisNode(hostPort.substring(0, colon), Integer.parseInt(hostPort.substring(colon + 1))));
            }
        }
        if (nodes.isEmpty()) {
            throw new IllegalStateException(SENTINEL_MASTER + " is set but " + SENTINEL_NODES + " is empty");
        }
        return nodes;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
