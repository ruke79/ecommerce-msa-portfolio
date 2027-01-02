package com.project.catalog_service.activitylog;

import static org.assertj.core.api.Assertions.assertThat;

import com.project.catalog_service.searchlog.SearchLogController;
import com.project.catalog_service.searchlog.SearchLogIngest;
import com.project.catalog_service.searchlog.SearchOriginHasher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * 행동 로그 P0 재현 ⑤(docs/138 §7-1) — 비컨 받기가 쓰는 CPU. 행동 로그는 검색 비컨의 틀을 그대로 쓰므로(§4) 지금 있는
 * {@link SearchLogController} · {@link SearchLogIngest} 를 실제 Tomcat · Redis · Kafka 로 돌려 잰다(항목마다 Redis 한 번 · Kafka 한 통).
 * 서버 쪽 스레드(요청 · 폴러 · Lettuce · 프로듀서)의 CPU 만 더한다 — 같은 JVM 의 부하기 · GC · JIT 는 들어가지 않는다.
 * [JA] 行動ログ P0 の再現 ⑤ — ビーコン受信の CPU。同じ型の検索ビーコンを実際の Tomcat · Redis · Kafka で動かし、サーバー側スレッドの CPU だけ足す。
 */
@Tag("containers")
@Testcontainers
@DisplayName("행동 로그 P0 재현 ⑤ — 비컨 받기의 CPU (docs/138 §7-1)")
class ActivityBeaconCpuTest {

    private static final int BEACONS = Integer.parseInt(System.getenv().getOrDefault("ACTIVITY_BEACONS", "2000"));

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
    @Container
    static ConfluentKafkaContainer kafka = new ConfluentKafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    @EnableWebMvc
    static class Web {
    }

    /**
     * 아무 일도 하지 않는 받기 — Tomcat · Spring 몫을 가르려고.
     * [JA] 何もしない受信 — Tomcat · Spring の分を切り分けるため。
     */
    @RestController
    static class Nothing {
        @PostMapping("/nothing")
        org.springframework.http.ResponseEntity<Void> take(@RequestBody(required = false) String body) {
            return org.springframework.http.ResponseEntity.noContent().build();
        }
    }

    @Test
    @DisplayName("비컨 한 통의 서버 CPU — 한 통 1 · 5 · 20개와 아무 일도 하지 않는 받기")
    void beaconCpu(@TempDir java.nio.file.Path dir) throws Exception {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate strings = new StringRedisTemplate(factory);
        DefaultKafkaProducerFactory<String, String> producers = new DefaultKafkaProducerFactory<>(Map.of(
                "bootstrap.servers", kafka.getBootstrapServers(), "key.serializer", StringSerializer.class,
                "value.serializer", StringSerializer.class, "acks", "1", "enable.idempotence", false, "linger.ms", 50));
        JsonMapper json = JsonMapper.builder().build();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SearchLogIngest ingest = new SearchLogIngest(new SearchOriginHasher(strings), strings, new KafkaTemplate<>(producers), json, meters);

        AnnotationConfigWebApplicationContext web = new AnnotationConfigWebApplicationContext();
        web.register(Web.class, Nothing.class);
        web.addBeanFactoryPostProcessor(f -> f.registerSingleton("beacon", new SearchLogController(ingest, json)));
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(dir.toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        Context ctx = tomcat.addContext("", dir.toString());
        Tomcat.addServlet(ctx, "mvc", new DispatcherServlet(web)).setLoadOnStartup(1);
        ctx.addServletMappingDecoded("/", "mvc");
        tomcat.start();
        try {
            String base = "http://localhost:" + tomcat.getConnector().getLocalPort();
            run(base + SearchLogController.PATH, 5, BEACONS);            // 데우기
            // [JA] 暖機
            run(base + "/nothing", 5, BEACONS);
            double nothing = report("아무 일도 안 함", run(base + "/nothing", 5, BEACONS));
            double one = report("한 통 1개", run(base + SearchLogController.PATH, 1, BEACONS));
            double five = report("한 통 5개", run(base + SearchLogController.PATH, 5, BEACONS));
            double twenty = report("한 통 20개", run(base + SearchLogController.PATH, 20, BEACONS));
            System.out.printf("P0 ⑤ 항목 하나에 더 드는 CPU %.3fms%n", (twenty - one) / 19);
            assertThat(twenty).as("항목마다 Redis · Kafka 한 번씩이라 한 통의 크기를 따라 는다").isGreaterThan(one);
            assertThat(five).isGreaterThan(nothing);
            // 보낸 것이 모두 받아들여졌다 — 거절된 요청의 CPU 를 잰 것이 아니다
            // [JA] 送ったものがすべて受け入れられた — 拒否されたリクエストの CPU を測ったのではない
            assertThat(meters.get("catalog.search_log.events").tag("result", "accepted").counter().count())
                    .isEqualTo(BEACONS * (5.0 + 1 + 5 + 20));
        } finally {
            tomcat.stop();
            tomcat.destroy();
            producers.destroy();
            factory.destroy();
        }
    }

    private static double report(String name, double msPerBeacon) {
        System.out.printf("P0 ⑤ %s: 비컨 한 통 %.3fms CPU%n", name, msPerBeacon);
        return msPerBeacon;
    }

    private static final AtomicInteger SERIAL = new AtomicInteger();

    /**
     * 동시 8 로 보내고 서버 스레드의 CPU 를 비컨 수로 나눈다(ms).
     * [JA] 同時 8 で送り、サーバースレッドの CPU をビーコン数で割る(ms)。
     */
    private static double run(String url, int events, int beacons) throws Exception {
        ExecutorService clients = Executors.newFixedThreadPool(8, r -> new Thread(r, "load-client"));
        HttpClient http = HttpClient.newBuilder().executor(clients).version(HttpClient.Version.HTTP_1_1).build();
        Map<Long, Long> before = serverCpu();
        AtomicInteger left = new AtomicInteger(beacons);
        AtomicInteger failed = new AtomicInteger();
        Thread[] senders = new Thread[8];
        for (int s = 0; s < senders.length; s++) {
            senders[s] = new Thread(() -> {
                while (left.getAndDecrement() > 0) {
                    int id = SERIAL.incrementAndGet();
                    StringBuilder body = new StringBuilder("{\"sessionId\":\"session-" + id + "\",\"events\":[");
                    for (int e = 0; e < events; e++) {
                        body.append(e == 0 ? "" : ",").append("{\"q\":\"shoes ").append((char) ('a' + e)).append("\",\"results\":3}");
                    }
                    try {
                        HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                                .header("Content-Type", "text/plain").header("CF-Connecting-IP", "203.0.113." + id % 200)
                                .POST(HttpRequest.BodyPublishers.ofString(body.append("]}").toString())).build(),
                                HttpResponse.BodyHandlers.discarding());
                        if (r.statusCode() != 204) {
                            failed.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        failed.incrementAndGet();
                    }
                }
            }, "load-sender");
            senders[s].start();
        }
        for (Thread t : senders) {
            t.join();
        }
        Thread.sleep(300);   // 프로듀서의 linger(50ms) 몫까지
        // [JA] プロデューサーの linger(50ms)の分まで
        Map<Long, Long> after = serverCpu();
        clients.shutdownNow();
        clients.awaitTermination(5, TimeUnit.SECONDS);
        assertThat(failed.get()).isZero();
        long ns = 0;
        for (Map.Entry<Long, Long> e : after.entrySet()) {
            ns += e.getValue() - before.getOrDefault(e.getKey(), 0L);
        }
        return ns / 1e6 / beacons;
    }

    private static Map<Long, Long> serverCpu() {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        Map<Long, Long> cpu = new HashMap<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            String n = t.getName();
            if (n.startsWith("http-nio") || n.startsWith("lettuce") || n.startsWith("kafka-producer")) {
                cpu.put(t.threadId(), Math.max(0, mx.getThreadCpuTime(t.threadId())));
            }
        }
        return cpu;
    }
}
