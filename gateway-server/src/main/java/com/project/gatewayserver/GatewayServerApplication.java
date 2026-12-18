package com.project.gatewayserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 게이트웨이 — WebFlux 를 <b>Reactor Netty</b> 서버 위에서 돌린다. 백엔드 호출도 Reactor Netty 클라이언트다.
 *
 * <p>build.gradle.kts 가 서블릿 · Tomcat 을 클래스패스에서 빼므로 Gateway 자동 설정이 ReactorNetty 의 WebSocket 업그레이드
 * 전략 · 클라이언트를 준다 — 여기에 WebSocket 빈을 두지 않는다(NettyServerTest).
 *
 * <p>[JA] ゲートウェイは WebFlux を Reactor Netty サーバーの上で動かす。build.gradle.kts が Tomcat を外すので、Gateway の自動設定が
 * ReactorNetty の WebSocket アップグレード戦略・クライアントを用意する — ここに WebSocket の Bean を置かない。
 */
@SpringBootApplication
public class GatewayServerApplication {

   

    public static void main(String[] args) {
        applySslPasswordsFromEnv(System.getenv(), System.getProperties());   // 첫 TLS 연결보다 먼저 [JA] 最初の TLS 接続より先に
        SpringApplication.run(GatewayServerApplication.class, args);
    }

    /**
     * JVM 기본 트러스트 · 키 스토어 비밀번호를 환경 변수에서 시스템 속성으로 — {@code JAVA_TOOL_OPTIONS} 에 넣으면 JVM 이 기동마다
     * 평문으로 stderr 에 찍는다(Picked up JAVA_TOOL_OPTIONS). 이 모듈은 common 을 쓰지 않아 common 의 JvmSslPasswords 와 같은 일을
     * 여기서 한다 — 바꾸면 둘 다(B-83).
     */
    // [JA] JVM 既定ストアのパスワードを環境変数からシステムプロパティへ。このモジュールは common を使わないのでここで同じことをする。
    static void applySslPasswordsFromEnv(java.util.Map<String, String> env, java.util.Properties properties) {
        java.util.Map.of("JAVAX_NET_SSL_TRUST_STORE_PASSWORD", "javax.net.ssl.trustStorePassword",
                "JAVAX_NET_SSL_KEY_STORE_PASSWORD", "javax.net.ssl.keyStorePassword").forEach((variable, property) -> {
                    String value = env.get(variable);
                    if (value != null && !value.isBlank() && properties.getProperty(property) == null) {
                        properties.setProperty(property, value);
                    }
                });
    }
}
