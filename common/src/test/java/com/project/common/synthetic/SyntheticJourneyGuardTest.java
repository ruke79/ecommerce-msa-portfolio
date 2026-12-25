package com.project.common.synthetic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.observability.SyntheticTraffic;

/**
 * B-127 매일 합성 고객 여정(docs/133) — 합성의 특권은 검증된 신원에서만 생기고, 스위치 하나로 모두 꺼진다.
 *
 * <p>합성 손님은 돈이 움직이지 않는 결제 · 진짜 손님에게 보이지 않는 상품 · 물건이 가지 않는 배송을 쓴다. 그 근거가 바깥에서
 * 보낸 값이면 누구나 공짜 주문을 만든다. 근거는 셋뿐이다: 게이트웨이가 검증한 토큰의 클레임에서 쓴 {@code User-Synthetic},
 * 열쇠({@code X-Synthetic-Key} — 가입 · 우편함), 그리고 그렇게 만들어진 행의 표지(주문 · 상품 · 배송).
 *
 * <p>[JA] B-127 毎日の合成顧客の旅 — 合成の特権は検証済みの身元からだけ生まれ、スイッチ一つですべて止まる。根拠は三つだけ:
 * ゲートウェイが検証済みトークンのクレームから書いた User-Synthetic、鍵(登録 · 郵便受け)、そうして作られた行の印。
 */
class SyntheticJourneyGuardTest {

    private static final String GATEWAY = "gateway-server/src/main/java/com/project/gatewayserver/filter/";
    private static final String DELIVERY = "delivery-service/src/main/java/com/project/delivery_service/";
    private static final Pattern SWITCH = Pattern.compile("\\$\\{SYNTHETIC_JOURNEY_ENABLED(:[^}]*)?}");

    /** 스위치 기본값이 꺼짐인 곳만 — 켜려면 운영자가 설정을 바꾼다. [JA] スイッチの既定値は切 — 入れるには運用者が設定を変える。 */
    @Test
    @DisplayName("B-127 스위치 SYNTHETIC_JOURNEY_ENABLED 는 어디서나 기본 false — 코드 · 매니페스트, 열쇠는 Secret 에만(예시는 빈 값)")
    void switchIsOffByDefaultEverywhere() throws IOException {
        List<String> offenders = new ArrayList<>();
        int readers = 0;
        for (Path file : mainSources()) {
            Matcher m = SWITCH.matcher(Files.readString(file));
            while (m.find()) {
                readers++;
                if (!":false".equals(m.group(1))) {
                    offenders.add(rel(file) + " " + m.group());
                }
            }
        }
        assertThat(readers).as("스위치를 읽는 곳을 찾지 못했다 — 패턴이 낡았다").isGreaterThanOrEqualTo(5);
        assertThat(offenders).as("기본값은 꺼짐").isEmpty();

        String configMap = read("k8s/10-configmap.yaml");
        assertThat(configMap).contains("\n  SYNTHETIC_JOURNEY_ENABLED: \"false\"\n");
        assertThat(configMap).as("열쇠는 ConfigMap 에 두지 않는다").doesNotContainPattern("(?m)^\\s*SYNTHETIC_JOURNEY_KEY\\s*:");
        assertThat(read("k8s/20-secret.example.yaml")).contains("\n  SYNTHETIC_JOURNEY_KEY: \"\"\n");
        Pattern on = Pattern.compile("(?m)^[^#\\n]*SYNTHETIC_JOURNEY_ENABLED\\s*:\\s*\"?true");
        try (Stream<Path> files = Files.walk(repoRoot().resolve("k8s"))) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("20-secret"))::iterator) {
                if (on.matcher(Files.readString(file)).find()) {
                    offenders.add(rel(file));
                }
            }
        }
        assertThat(offenders).as("기본 매니페스트에서 켜지 않는다").isEmpty();
    }

    @Test
    @DisplayName("B-127 User-Synthetic 은 게이트웨이가 검증된 클레임에서만 쓴다 — 바깥 값은 두 곳에서 지운다 · 라우트 설정으로 붙이지 않는다")
    void gatewayWritesTheHeaderOnlyFromTheVerifiedClaim() throws IOException {
        assertThat(SyntheticJourney.USER_HEADER).isEqualTo("User-Synthetic");
        String jwt = read(GATEWAY + "JwtAuthorizationGatewayFilterFactory.java");
        assertThat(jwt).contains("SYNTHETIC_HEADER = \"User-Synthetic\"");
        assertThat(jwt).as("바깥에서 온 값을 지운다").contains("h.remove(SYNTHETIC_HEADER);");
        assertThat(count(jwt, ".header(SYNTHETIC_HEADER")).as("쓰는 곳은 하나").isEqualTo(1);
        assertThat(stripComments(jwt).replaceAll("\\s+", " ")).as("검증된 클레임이 true 일 때만 쓴다").contains(
                "if (Boolean.TRUE.equals(claims.get(SYNTHETIC_CLAIM, Boolean.class))) { mutated.header(SYNTHETIC_HEADER, \"true\"); }");
        assertThat(read(GATEWAY + "IdentityHeaderScrubFilter.java")).as("JWT 필터를 거치지 않는 라우트에서도 지운다")
                .contains("\"User-Synthetic\"");
        try (Stream<Path> files = Files.walk(repoRoot().resolve("gateway-server/src/main/resources"))) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                assertThat(Files.readString(file)).as(rel(file))
                        .doesNotContainPattern("(?m)^[^#\\n]*(Add|Set)RequestHeader=User-Synthetic");
            }
        }
    }

    /** 하위 서비스가 스스로 '합성' 이라고 쓰면 그 뒤의 서비스는 가릴 수 없다. [JA] 下位サービスが自分で「合成」と書くと後ろのサービスは見分けられない。 */
    @Test
    @DisplayName("B-127 서비스는 User-Synthetic 을 만들지 않는다 — 받은 요청의 값을 그대로 넘기는 Feign 설정 둘뿐, 이름은 상수로만")
    void servicesOnlyRelayTheHeader() throws IOException {
        Set<String> relays = Set.of(
                "cart-service/src/main/java/com/project/cart_service/config/FeignConfig.java",
                "order-service/src/main/java/com/project/order_service/config/FeignConfig.java");
        Pattern writes = Pattern.compile("\\.header\\(\\s*(SyntheticJourney\\.USER_HEADER|\"User-Synthetic\")");
        List<String> offenders = new ArrayList<>();
        for (Path file : mainSources()) {
            String rel = rel(file);
            String src = stripComments(Files.readString(file));
            if (rel.startsWith(GATEWAY) || rel.endsWith("common/synthetic/SyntheticJourney.java")) {
                continue;
            }
            if (src.contains("\"User-Synthetic\"")) {
                offenders.add(rel + " (이름을 문자열로 — SyntheticJourney.USER_HEADER 를 쓴다)");
            }
            if (writes.matcher(src).find() && !relays.contains(rel)) {
                offenders.add(rel + " (머리를 쓴다)");
            }
        }
        assertThat(offenders).isEmpty();
        for (String relay : relays) {
            assertThat(stripComments(read(relay)).replaceAll("\\s+", " ")).as(relay + " — 받은 요청이 합성일 때만 넘긴다").contains(
                    "if (SyntheticJourney.isSyntheticCaller(request.getHeader(SyntheticJourney.USER_HEADER))) {"
                            + " requestTemplate.header(SyntheticJourney.USER_HEADER, \"true\"); }");
        }
    }

    @Test
    @DisplayName("B-127 열쇠를 읽는 곳은 가입 정책 · 합성 우편함 둘뿐 — 비교는 SyntheticJourney.keyMatches(스위치 · 길이 · 상수 시간)로만")
    void keyIsReadInTwoPlacesAndComparedInOne() throws IOException {
        Set<String> readers = Set.of(
                "user-service/src/main/java/com/project/userservice/security/synthetic/SyntheticSignupPolicy.java",
                "notification-service/src/main/java/com/project/notification_service/synthetic/SyntheticMailbox.java");
        List<String> found = new ArrayList<>();
        for (Path file : mainSources()) {
            if (Files.readString(file).contains("${SYNTHETIC_JOURNEY_KEY")) {
                found.add(rel(file));
            }
        }
        assertThat(found).containsExactlyInAnyOrderElementsOf(readers);
        for (String reader : readers) {
            String src = read(reader);
            assertThat(src).as(reader).contains("${SYNTHETIC_JOURNEY_KEY:}").contains("SyntheticJourney.keyMatches(enabled, key, ");
            assertThat(src).as(reader + " — 열쇠를 스스로 비교하지 않는다").doesNotContainPattern("key\\.equals\\(|equals\\(key\\)");
        }
    }

    @Test
    @DisplayName("B-127 합성 결제 확인은 합성 손님 밖 404 · 합성 결제는 스위치가 꺼지면 거절 · 주문 표지는 생성 경로 하나에서만")
    void syntheticPaymentIsForSyntheticCallersOnly() throws IOException {
        String controller = read("order-service/src/main/java/com/project/order_service/controller/OrderController.java");
        String confirm = after(controller, "@PostMapping(\"/payment/synthetic/confirm\")", 900).replaceAll("\\s+", " ");
        assertThat(confirm).contains("SyntheticJourney.USER_HEADER, required = false) String synthetic").contains(
                "if (!com.project.common.synthetic.SyntheticJourney.isSyntheticCaller(synthetic)) { return ResponseEntity.notFound().build(); }");
        assertThat(read("order-service/src/main/java/com/project/order_service/payment/synthetic/SyntheticPaymentGateway.java"))
                .contains("${SYNTHETIC_JOURNEY_ENABLED:false}");

        List<String> setters = new ArrayList<>();
        try (Stream<Path> files = Files.walk(repoRoot().resolve("order-service/src/main/java"))) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (Files.readString(file).contains("setSynthetic(true)")) {
                    setters.add(file.getFileName().toString());
                }
            }
        }
        assertThat(setters).as("주문을 합성으로 표시하는 곳 — 새 길을 만들면 그 길의 근거(User-Synthetic)를 보고 여기에 더한다")
                .containsExactlyInAnyOrder("OrderService.java", "OrderDataService.java");
    }

    @Test
    @DisplayName("B-127 모의 송장은 합성 배송에만 — 표지는 order-service 의 답에서만 · 스스로 붙이기 · 손 등록 모두 정책을 거친다")
    void simulatedTrackingIsForSyntheticDeliveriesOnly() throws IOException {
        String policy = read(DELIVERY + "service/SyntheticDeliveryPolicy.java").replaceAll("\\s+", " ");
        assertThat(policy).contains("@Component public class SyntheticDeliveryPolicy")
                .contains("public boolean attachesItself(Delivery delivery) { return journeyEnabled && delivery.isSynthetic(); }")
                .contains("if (delivery.isSynthetic() && !simulated) { throw new TrackingRejectedException(")
                .contains("if (simulated && !simulatedForAll && !attachesItself(delivery)) { throw new TrackingRejectedException(");

        String raw = read(DELIVERY + "service/DeliveryService.java");
        String service = stripComments(raw).replaceAll("\\s+", " ");
        assertThat(service).as("스스로 붙이기는 정책이 허락한 배송에만").contains(
                "private void attachSimulatedTracking(Delivery delivery) { if (!syntheticPolicy.attachesItself(delivery)) { return; }");
        assertThat(service).as("표지는 명령의 값으로만").contains("if (command.synthetic()) { delivery.markSynthetic(); }");
        assertThat(count(service, "markSynthetic()")).isEqualTo(1);
        assertThat(service).as("손으로 등록하는 송장도 정책을 거친다")
                .contains("syntheticPolicy.requireAllowed(delivery, carrier.getCarrierCode());");
        // 송장을 다는 곳은 이 서비스뿐이다(스스로 붙이기 · 정책을 거친 손 등록) — 다른 곳에서 달면 정책을 건너뛴다
        // [JA] 送り状を付ける所はこのサービスだけ — 他で付けると規則を飛ばす。
        int elsewhere = 0;
        for (Path file : mainSources()) {
            String rel = rel(file);
            if (rel.startsWith(DELIVERY) && !rel.contains("/domain/") && !rel.endsWith("service/DeliveryService.java")) {
                elsewhere += count(Files.readString(file), ".assignTracking(");
            }
        }
        assertThat(elsewhere).as("assignTracking 은 DeliveryService 에서만 부른다").isZero();
        assertThat(count(raw, ".assignTracking(")).as("부르는 곳이 늘었다 — 정책(requireAllowed · attachesItself)을 거치는지 보고 이 수를 고친다")
                .isEqualTo(2);

        String listener = read(DELIVERY + "listener/PaymentCompletedListener.java");
        assertThat(listener).as("결제 이벤트의 값으로 표지를 켜지 않는다").contains("order.synthetic());")
                .doesNotContainPattern("(path|get|has)\\(\"synthetic\"\\)");
        assertThat(read("order-service/src/main/java/com/project/order_service/service/OrderShippingInfoService.java"))
                .contains("order.isSynthetic());");
        assertThat(read(DELIVERY + "config/CarrierConfig.java"))
                .contains("\"${delivery.carriers.simulated.enabled:true} or ${SYNTHETIC_JOURNEY_ENABLED:false}\"");
        assertThat(read("k8s/10-configmap.yaml")).as("운영에서 모의 택배사는 합성 배송 밖에 꺼져 있다")
                .contains("DELIVERY_SIMULATED_ENABLED: \"false\"");
    }

    @Test
    @DisplayName("B-127 여정의 검색은 검색 로그에 남지 않는다 — 실행기 이름은 합성 요청 허용 목록에 · 비컨은 적기 전에 거른다")
    void journeySearchesStayOutOfTheSearchLog() throws IOException {
        assertThat(SyntheticTraffic.ALLOWED).contains("daily-journey");
        String controller = read("catalog-service/src/main/java/com/project/catalog_service/searchlog/SearchLogController.java");
        int skip = controller.indexOf("ingest.skipSynthetic(");
        int accept = controller.indexOf("ingest.accept(");
        assertThat(skip).as("합성 비컨을 거른다").isPositive();
        assertThat(skip).as("적기 전에").isLessThan(accept);
        assertThat(controller)
                .contains("SyntheticTraffic.SYNTHETIC.equals(SyntheticTraffic.classify(request.getHeader(SyntheticTraffic.HEADER)))");
    }

    // ---------------------------------------------------------------- 도우미 [JA] ヘルパー

    private static List<Path> mainSources() throws IOException {
        try (Stream<Path> files = Files.walk(repoRoot())) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/java/"))
                    .filter(p -> notCopy(repoRoot().relativize(p))).toList();
        }
    }

    private static String stripComments(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    private static String after(String src, String marker, int length) {
        int at = src.indexOf(marker);
        assertThat(at).as(marker).isNotNegative();
        return src.substring(at, Math.min(src.length(), at + length));
    }

    private static int count(String src, String needle) {
        int n = 0;
        for (int i = src.indexOf(needle); i >= 0; i = src.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    private static String read(String relative) throws IOException {
        return Files.readString(repoRoot().resolve(relative));
    }

    private static String rel(Path file) {
        return repoRoot().relativize(file).toString().replace('\\', '/');
    }

    /** 사본(빌드 산출물 · 숨김 디렉터리 아래의 저장소 사본)은 보지 않는다. [JA] 写し(ビルド成果物 · 隠しディレクトリ配下のリポジトリの写し)は見ない。 */
    private static boolean notCopy(Path relative) {
        String s = "/" + relative.toString().replace('\\', '/');
        return !s.contains("/build/") && !s.contains("/bin/") && !s.contains("/.");
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }
}
