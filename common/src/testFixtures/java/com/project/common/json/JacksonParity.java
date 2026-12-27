package com.project.common.json;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.objenesis.ObjenesisStd;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import tools.jackson.databind.json.JsonMapper;

/**
 * Jackson 2 → 3 전환의 대조(docs/104 §2-3) — 한 패키지의 모든 클래스를 두 매퍼로 직렬화해 <b>모양이 달라지는 곳</b>을 찾는다.
 *
 * <p>Jackson 3 은 패키지가 다르다({@code tools.jackson}). 어노테이션 묶음({@code com.fasterxml.jackson.annotation})은 그대로 읽지만
 * databind 의 것({@code @JsonSerialize} · {@code @JsonDeserialize})은 읽지 않는다 — 긴 id 를 문자열로 내던 필드가 조용히 숫자가 된다
 * (브라우저가 끝자리를 잃는다). 기본값도 달라졌다(날짜 · 속성 순서 · {@code is} 접두사). 컴파일은 되고 응답 모양만 바뀌므로
 * 코드를 읽어서는 다 못 찾는다 — 그래서 값을 채운 객체를 양쪽으로 써 보고 견준다.
 *
 * <ul>
 *   <li>두 매퍼는 Boot 의 자동 설정이 만든 것 그대로다(서비스가 실제로 쓰는 기본값) — 속성은 호출자가 준다.</li>
 *   <li>객체는 생성자를 거치지 않고 만들어(Objenesis · 레코드는 정식 생성자) 필드를 형에 맞는 표본 값으로 채운다. 긴 정수는
 *       2^53 을 넘는 값 — 숫자로 나가면 자바스크립트에서 달라지는 값이다.</li>
 *   <li>견주는 것: ① 직렬화 결과(트리로 — 속성 순서는 따로) ② 한쪽이 쓴 것을 다른 쪽이 읽을 수 있는가(배포 중에는 옛 파드와 새
 *       파드가 같은 캐시 · 토픽을 쓴다).</li>
 *   <li>양쪽 모두 실패하는 클래스(서비스 · 설정처럼 JSON 이 아닌 것)는 세지 않는다.</li>
 * </ul>
 *
 * <p>[JA] Jackson 2 → 3 移行の対照 — 一つのパッケージの全クラスを二つのマッパーで直列化し、<b>形が変わる箇所</b>を探す。Jackson 3 は
 *      databind のアノテーション({@code @JsonSerialize} など)を読まないので、長い id を文字列で出していたフィールドが黙って数値になる。
 *      コンパイルは通り応答の形だけが変わるため、値を入れたオブジェクトを両方で書いて比べる。
 */
public final class JacksonParity {

    /** 2^53 + 1 — 숫자로 나가면 브라우저가 끝자리를 잃는다. [JA] 数値で出るとブラウザが末尾を失う値。 */
    public static final long UNSAFE_LONG = 9_007_199_254_740_993L;

    /** 달라진 곳 하나. kind: SHAPE(값 · 속성이 다름) · ORDER(순서만) · ONLY_2 / ONLY_3(한쪽만 직렬화) · READ_3 / READ_2(상대가 쓴 것을 못 읽음). */
    /** [JA] 違いの一件。kind: SHAPE(値 · プロパティが違う)· ORDER(順序のみ)· ONLY_2 / ONLY_3(片方だけ直列化)· READ_3 / READ_2(相手の出力を読めない)。 */
    public record Difference(String type, String kind, String jackson2, String jackson3) {
        @Override
        public String toString() {
            return kind + " " + type + "\n    2: " + jackson2 + "\n    3: " + jackson3;
        }
    }

    /**
     * 옮겨 갈 Jackson 3 설정(docs/104 §2-3) — Boot 의 'Jackson 2 때의 기본값' 에, 그 스위치가 끄는 생성자 매개변수 이름 찾기를 다시 켠다.
     * Boot 3 의 Jackson 2 매퍼에는 ParameterNamesModule 이 있어 어노테이션 없는 생성자로도 읽었다 — 스위치만 켜면 그 형들을 읽지 못한다.
     * [JA] 移行先の Jackson 3 設定 — Boot の「Jackson 2 の既定値」に、そのスイッチが切るコンストラクター引数名の検出を戻す。
     */
    public static final String[] TARGET = {
        "spring.jackson.use-jackson2-defaults=true",
        "spring.jackson.mapper.detect-parameter-names=true",
        // 생성자 인자를 앞에 두지 않는다 — Jackson 2 는 선언 순서 그대로 냈다(JSON 을 문자열로 견주는 시험 · 캐시 키) [JA] コンストラクター引数を前に置かない
        "spring.jackson.mapper.sort-creator-properties-first=false",
        // Lombok @Builder 만 있는 형의 생성자는 패키지 전용이다 — Jackson 2 는 그것으로 읽었다 [JA] @Builder だけの型のコンストラクターはパッケージプライベート
        "spring.jackson.visibility.creator=non_private",
    };

    private final ObjectMapper jackson2;
    private final JsonMapper jackson3;

    private JacksonParity(ObjectMapper jackson2, JsonMapper jackson3) {
        this.jackson2 = jackson2;
        this.jackson3 = jackson3;
    }

    /**
     * Boot 자동 설정의 두 매퍼로 대조기를 만든다. {@code properties} 는 {@code "spring.jackson.use-jackson2-defaults=true"} 같은 설정.
     * [JA] Boot の自動設定が作る二つのマッパーで対照器を作る。
     */
    public static JacksonParity withBootDefaults(String... properties) {
        // 문맥은 닫지 않는다 — Boot 의 매퍼는 빈 공장을 쥔 처리기(SpringBeanHandlerInstantiator)를 쓰므로, 닫힌 문맥의 매퍼는
        // 생성자를 찾지 못해 멀쩡한 형을 '읽지 못한다' 고 한다. [JA] コンテキストは閉じない — 閉じるとマッパーがコンストラクターを見つけられない。
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        TestPropertyValues.of(properties).applyTo(context);
        context.register(JacksonAutoConfiguration.class, Jackson2AutoConfiguration.class);
        context.refresh();
        return new JacksonParity(context.getBean(ObjectMapper.class), context.getBean(JsonMapper.class));
    }

    /**
     * 시험 한 줄 — {@code basePackage} 의 모든 형이 옮겨 갈 설정({@link #TARGET})에서 Jackson 2 와 같은 JSON 을 내고 읽는다.
     * {@code known} 은 일부러 남긴 차이({@code "종류 형이름" → 까닭}) — 목록에 없는 차이도, 더는 나오지 않는 목록 항목도 실패다.
     * [JA] テスト一行 — パッケージの全型が移行先の設定で Jackson 2 と同じ JSON を出し、読む。known は意図して残した差。
     */
    public static void assertSameAsJackson2(String basePackage, Map<String, String> known) {
        Map<String, Difference> found = new LinkedHashMap<>();
        for (Difference difference : withBootDefaults(TARGET).scan(basePackage)) {
            found.put(difference.kind() + " " + difference.type(), difference);
        }
        List<String> unexpected = new ArrayList<>();
        for (Map.Entry<String, Difference> entry : found.entrySet()) {
            if (!known.containsKey(entry.getKey())) {
                unexpected.add(entry.getValue().toString());
            }
        }
        List<String> stale = new ArrayList<>(known.keySet());
        stale.removeAll(found.keySet());
        if (!unexpected.isEmpty() || !stale.isEmpty()) {
            throw new AssertionError("Jackson 3 로 옮기면 달라지는 JSON(docs/104 §2-3) — 어노테이션 묶음(com.fasterxml.jackson.annotation)의 "
                    + "@JsonFormat · @JsonProperty 로 모양을 적는다:\n" + String.join("\n", unexpected)
                    + (stale.isEmpty() ? "" : "\n더는 나오지 않는 알려진 차이(목록에서 지운다): " + stale));
        }
    }

    /** 직접 만든 두 매퍼로(캐시 직렬화기처럼 Boot 밖에서 만드는 것). [JA] 自分で作った二つのマッパーで。 */
    public static JacksonParity of(ObjectMapper jackson2, JsonMapper jackson3) {
        return new JacksonParity(jackson2, jackson3);
    }

    /** {@code basePackage} 아래 main 클래스 모두를 견준다. 결과는 형 이름 순. [JA] パッケージ配下の main クラスすべてを比べる。 */
    public List<Difference> scan(String basePackage) {
        List<Difference> out = new ArrayList<>();
        for (Class<?> type : candidates(basePackage)) {
            Object sample;
            try {
                sample = sample(type, 0);
            } catch (Throwable e) {
                continue;   // 만들 수 없는 것(추상 의존 · 정적 초기화 실패)은 JSON 으로 오가는 형이 아니다 [JA] 作れないもの(抽象への依存 · 静的初期化の失敗)は JSON で行き来する型ではない
            }
            if (sample != null) {
                out.addAll(compare(sample));
            }
        }
        out.sort(Comparator.comparing(Difference::type).thenComparing(Difference::kind));
        return out;
    }

    /** 객체 하나를 견준다. [JA] オブジェクト一つを比べる。 */
    public List<Difference> compare(Object sample) {
        String name = sample.getClass().getName();
        String two = null;
        String three = null;
        try {
            two = jackson2.writeValueAsString(sample);
        } catch (Throwable e) {
            // 아래에서 한쪽만 실패했는지 본다 [JA] 片方だけ失敗したかは下で見る
        }
        try {
            three = jackson3.writeValueAsString(sample);
        } catch (Throwable e) {
            // 위와 같다 [JA] 上と同じ
        }
        if (two == null && three == null) {
            return List.of();
        }
        if (two == null || three == null) {
            return List.of(new Difference(name, two == null ? "ONLY_3" : "ONLY_2", String.valueOf(two), String.valueOf(three)));
        }
        List<Difference> out = new ArrayList<>();
        try {
            JsonNode a = jackson2.readTree(two);
            JsonNode b = jackson2.readTree(three);
            if (!a.equals(b)) {
                out.add(new Difference(name, "SHAPE", two, three));
            } else if (!two.equals(three)) {
                out.add(new Difference(name, "ORDER", two, three));
            }
        } catch (Exception e) {
            out.add(new Difference(name, "SHAPE", two, three));
        }
        // 서로의 출력을 읽는가 — 자기 것을 읽을 수 있는 형만(읽기용이 아닌 응답 DTO 는 뺀다) [JA] 互いの出力を読めるか — 自分の出力を読める型だけ(読み取り用でない応答 DTO は除く)
        boolean twoReadsOwn = failure2(two, sample.getClass()) == null;
        String threeOwn = failure3(three, sample.getClass());
        if (twoReadsOwn) {
            String cross = failure3(two, sample.getClass());
            if (cross != null) {
                out.add(new Difference(name, "READ_3", two, cross));
            }
        }
        if (threeOwn == null && twoReadsOwn) {
            String cross = failure2(three, sample.getClass());
            if (cross != null) {
                out.add(new Difference(name, "READ_2", cross, three));
            }
        }
        if (!twoReadsOwn && threeOwn == null) {
            out.add(new Difference(name, "READ_OWN_3_ONLY", two, three));
        }
        return out;
    }

    /** 읽지 못한 까닭(첫 줄). 읽으면 null. [JA] 読めなかった理由(最初の行)。読めれば null。 */
    private String failure2(String json, Class<?> type) {
        try {
            jackson2.readValue(json, type);
            return null;
        } catch (Throwable e) {
            return firstLine(e);
        }
    }

    private String failure3(String json, Class<?> type) {
        try {
            jackson3.readValue(json, type);
            return null;
        } catch (Throwable e) {
            return firstLine(e);
        }
    }

    private static String firstLine(Throwable e) {
        String message = String.valueOf(e.getMessage());
        int cut = message.indexOf('\n');
        return e.getClass().getSimpleName() + ": " + (cut < 0 ? message : message.substring(0, cut));
    }

    // ── 후보 클래스 ─────────────────────────────────────────────────────
    // [JA] ── 候補クラス

    static List<Class<?>> candidates(String basePackage) {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(org.springframework.beans.factory.annotation.AnnotatedBeanDefinition definition) {
                return true;   // 중첩 · 레코드도 [JA] ネスト · レコードも
            }
        };
        scanner.addIncludeFilter(new RegexPatternTypeFilter(java.util.regex.Pattern.compile(".*")));
        Set<String> names = new TreeSet<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(basePackage)) {
            names.add(definition.getBeanClassName());
        }
        List<Class<?>> out = new ArrayList<>();
        for (String name : names) {
            try {
                Class<?> type = Class.forName(name, false, JacksonParity.class.getClassLoader());
                if (isDataClass(type)) {
                    out.add(type);
                }
            } catch (Throwable e) {
                // 선택 의존성이 없는 클래스 [JA] 任意の依存がないクラス
            }
        }
        return out;
    }

    private static boolean isDataClass(Class<?> type) {
        if (type.isInterface() || type.isAnnotation() || type.isEnum() || type.isAnonymousClass() || type.isSynthetic()
                || Modifier.isAbstract(type.getModifiers()) || Throwable.class.isAssignableFrom(type)
                || (type.isMemberClass() && !Modifier.isStatic(type.getModifiers()))) {
            return false;
        }
        URL location = type.getResource(type.getSimpleName() + ".class");
        String where = location == null ? "" : location.toString();
        if (!where.contains("/main/") && !where.contains(".jar!")) {
            return false;   // 시험 클래스 · 시험 픽스처 [JA] テストクラス · テストフィクスチャ
        }
        if (AnnotatedElementUtils.hasAnnotation(type, Component.class)
                || AnnotatedElementUtils.hasAnnotation(type, org.springframework.context.annotation.Configuration.class)) {
            return false;
        }
        if (type.getSimpleName().endsWith("Builder")) {
            return false;   // Lombok 빌더 [JA] Lombok のビルダー
        }
        return type.isRecord() || instanceFields(type).size() > 0;
    }

    private static List<Field> instanceFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    // ── 표본 값 ─────────────────────────────────────────────────────────
    // [JA] ── サンプル値

    private static final ObjenesisStd OBJENESIS = new ObjenesisStd();
    private static final int MAX_DEPTH = 3;

    static Object sample(Class<?> type, int depth) throws Exception {
        if (type.isRecord()) {
            RecordComponent[] components = type.getRecordComponents();
            Class<?>[] parameterTypes = new Class<?>[components.length];
            Object[] arguments = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                parameterTypes[i] = components[i].getType();
                arguments[i] = value(components[i].getGenericType(), depth + 1);
                if (arguments[i] == null && parameterTypes[i].isPrimitive()) {
                    arguments[i] = value(parameterTypes[i], depth + 1);
                }
            }
            var constructor = type.getDeclaredConstructor(parameterTypes);
            constructor.setAccessible(true);
            return constructor.newInstance(arguments);
        }
        Object instance = OBJENESIS.newInstance(type);
        for (Field field : instanceFields(type)) {
            if (Modifier.isFinal(field.getModifiers()) && field.getType().isPrimitive()) {
                continue;   // 상수 접기 — 고쳐도 읽는 쪽이 못 본다 [JA] 定数畳み込み — 書き換えても読む側には見えない
            }
            try {
                field.setAccessible(true);
                Object value = value(field.getGenericType(), depth + 1);
                if (value != null) {
                    field.set(instance, value);
                }
            } catch (Throwable e) {
                // 채울 수 없는 필드는 비워 둔다 [JA] 埋められないフィールドは空のまま
            }
        }
        return instance;
    }

    private static Object value(Type generic, int depth) throws Exception {
        Class<?> raw = raw(generic);
        if (raw == null) {
            return null;
        }
        if (raw == long.class || raw == Long.class) {
            return UNSAFE_LONG;
        }
        if (raw == int.class || raw == Integer.class) {
            return 7;
        }
        if (raw == short.class || raw == Short.class) {
            return (short) 7;
        }
        if (raw == byte.class || raw == Byte.class) {
            return (byte) 7;
        }
        if (raw == boolean.class || raw == Boolean.class) {
            return true;
        }
        if (raw == double.class || raw == Double.class) {
            return 1.5d;
        }
        if (raw == float.class || raw == Float.class) {
            return 1.5f;
        }
        if (raw == char.class || raw == Character.class) {
            return 'c';
        }
        if (raw == String.class || raw == CharSequence.class || raw == Object.class) {
            return "s";
        }
        if (raw == BigDecimal.class) {
            return new BigDecimal("12.50");
        }
        if (raw == BigInteger.class) {
            return BigInteger.valueOf(UNSAFE_LONG);
        }
        if (raw == UUID.class) {
            return UUID.fromString("00000000-0000-0000-0000-000000000001");
        }
        if (raw == LocalDateTime.class) {
            return LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000);
        }
        if (raw == LocalDate.class) {
            return LocalDate.of(2026, 1, 2);
        }
        if (raw == LocalTime.class) {
            return LocalTime.of(3, 4, 5);
        }
        if (raw == Instant.class) {
            return Instant.parse("2026-01-02T03:04:05.123456Z");
        }
        if (raw == OffsetDateTime.class) {
            return OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.ofHours(9));
        }
        if (raw == ZonedDateTime.class) {
            return ZonedDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
        }
        if (raw == Duration.class) {
            return Duration.ofSeconds(90);
        }
        if (raw == Date.class) {
            return new Date(1_767_323_045_000L);
        }
        if (raw == byte[].class) {
            return new byte[] {1, 2, 3};
        }
        if (raw.isEnum()) {
            Object[] constants = raw.getEnumConstants();
            return constants.length == 0 ? null : constants[0];
        }
        if (raw == JsonNode.class || raw == com.fasterxml.jackson.databind.node.ObjectNode.class) {
            return new ObjectMapper().createObjectNode().put("k", "v");
        }
        if (raw == Optional.class) {
            Object inner = depth > MAX_DEPTH ? null : value(argument(generic, 0), depth + 1);
            return Optional.ofNullable(inner);
        }
        if (raw.isArray()) {
            Object element = depth > MAX_DEPTH ? null : value(raw.getComponentType(), depth + 1);
            Object array = Array.newInstance(raw.getComponentType(), element == null ? 0 : 1);
            if (element != null) {
                Array.set(array, 0, element);
            }
            return array;
        }
        if (java.util.Collection.class.isAssignableFrom(raw)) {
            if (raw != List.class && raw != Set.class && raw != java.util.Collection.class && raw != ArrayList.class) {
                return null;
            }
            java.util.Collection<Object> collection = raw == Set.class ? new LinkedHashSet<>() : new ArrayList<>();
            Object element = depth > MAX_DEPTH ? null : value(argument(generic, 0), depth + 1);
            if (element != null) {
                collection.add(element);
            }
            return collection;
        }
        if (raw == Map.class) {
            Map<Object, Object> map = new LinkedHashMap<>();
            Object key = raw(argument(generic, 0)) == String.class ? "k" : null;
            Object element = key == null || depth > MAX_DEPTH ? null : value(argument(generic, 1), depth + 1);
            if (element != null) {
                map.put(key, element);
            }
            return map;
        }
        if (raw.getName().startsWith("com.project.") && depth <= MAX_DEPTH && !raw.isInterface()
                && !Modifier.isAbstract(raw.getModifiers())) {
            return sample(raw, depth);
        }
        return null;
    }

    private static Type argument(Type generic, int index) {
        if (generic instanceof ParameterizedType parameterized && parameterized.getActualTypeArguments().length > index) {
            return parameterized.getActualTypeArguments()[index];
        }
        return null;
    }

    private static Class<?> raw(Type generic) {
        if (generic instanceof Class<?> c) {
            return c;
        }
        if (generic instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> c) {
            return c;
        }
        return null;
    }
}
