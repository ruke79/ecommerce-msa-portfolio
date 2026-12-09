package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 설정 파일에 대한 가드레일 테스트.
 *
 * <p>이 저장소에서 가장 비싼 버그들은 코드가 아니라 <b>설정</b>에 있었고, 하나같이
 * "컴파일도 되고 단위 테스트도 통과하지만 실행하면 죽는" 종류였다(docs/14, docs/16).
 * 리뷰로는 거의 걸러지지 않으므로 빌드가 대신 지키게 한다.
 *
 * <p>각 테스트는 실제로 발생했던 장애 하나씩에 대응한다.
 *
 * <p>[JA] 設定ファイルに対するガードレールテスト。このリポジトリで最も高くついたバグはコードではなく<b>設定</b>にあり、
 * どれも「コンパイルも通り単体テストも通るが、実行すると死ぬ」種類だった(docs/14, docs/16)。
 * レビューではほとんど拾えないので、ビルドに代わりに守らせる。各テストは実際に起きた障害一つずつに対応する。
 */
class ConfigurationGuardrailTest {

    /** common 모듈 기준으로 저장소 루트를 찾는다(Gradle 테스트의 작업 디렉터리는 모듈 디렉터리). */
    // [JA] common モジュールを基準にリポジトリルートを探す(Gradle テストの作業ディレクトリはモジュールディレクトリ)。
    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static List<Path> serviceApplicationYmls() throws IOException {
        Path root = repoRoot();
        List<Path> result = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path resources = module.resolve("src/main/resources");
                if (!Files.isDirectory(resources)) {
                    continue;
                }
                try (Stream<Path> files = Files.list(resources)) {
                    files.filter(p -> p.getFileName().toString().matches("application-.*\\.ya?ml"))
                            .forEach(result::add);
                }
            }
        }
        return result;
    }

    @Test
    @DisplayName("B-1: 프로필 전용 파일은 spring.profiles.active 를 선언하면 안 된다")
    void profileSpecificFilesMustNotActivateProfiles() throws IOException {
        // Spring Boot 2.4+ 는 application-<profile>.yml 안의 spring.profiles.active 를 금지하고
        // InvalidConfigDataPropertyException 으로 **기동을 즉시 중단**한다. 9개 서비스가 이 상태였다.
        // [JA] Spring Boot 2.4+ は application-<profile>.yml 内の spring.profiles.active を禁止し、
        //      InvalidConfigDataPropertyException で**起動を即座に中断**する。9 サービスがこの状態だった。
        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            for (String line : Files.readAllLines(yml, StandardCharsets.UTF_8)) {
                String stripped = line.strip();
                if (stripped.startsWith("#")) {
                    continue;
                }
                if (stripped.startsWith("active:") || stripped.matches("^profiles:\\s*$")) {
                    // 'active:' 는 profiles 블록 아래에서만 의미가 있다. 주석이 아닌 선언만 잡는다.
                    // [JA] 'active:' は profiles ブロックの下でのみ意味がある。コメントではない宣言だけを拾う。
                    if (stripped.startsWith("active:")) {
                        offenders.add(repoRoot().relativize(yml) + " → " + stripped);
                    }
                }
            }
        }
        assertThat(offenders)
                .as("프로필 전용 파일에서 프로필을 다시 활성화하면 기동이 중단된다(docs/14 B-1)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-22: 공유 설정은 spring.application.name 을 선언하면 안 된다")
    void sharedConfigMustNotDeclareApplicationName() throws IOException {
        // application-common.yml 은 모든 서비스가 import 한다. 여기에 이름을 두면 각 서비스가
        // 선언한 이름을 덮어써, 모든 서비스가 스스로를 'common' 이라고 보고하게 된다.
        // 그 결과 분산 추적(Jaeger)이 한 덩어리로 뭉개지고 Eureka 등록까지 위험해진다.
        // [JA] application-common.yml は全サービスが import する。ここに名前を置くと各サービスが宣言した名前を上書きし、
        //      全サービスが自分を 'common' と報告することになる。その結果、分散トレーシング(Jaeger)が一塊に潰れ、Eureka 登録まで危うくなる。
        Path shared = repoRoot().resolve("common/src/main/resources/application-common.yml");
        assertThat(shared).exists();

        String content = Files.readString(shared, StandardCharsets.UTF_8);
        List<String> active = content.lines()
                .map(String::strip)
                .filter(l -> !l.startsWith("#"))
                .filter(l -> l.startsWith("name:"))
                .toList();

        assertThat(active)
                .as("공유 설정 파일이 애플리케이션 이름을 정하면 안 된다(docs/16 B-22)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-26: es-settings.json 은 settings 본문이어야 한다 (중복 래퍼 금지)")
    void elasticsearchSettingsMustNotBeDoubleWrapped() throws IOException {
        // @Setting(settingPath=...) 은 settings **본문**을 기대한다. 최상위에 "settings" 로 한 번
        // 더 감싸면 ES 가 index.settings.analysis... 라는 설정을 받고
        // unknown setting 오류로 **인덱스 생성 자체가 실패**한다.
        // [JA] @Setting(settingPath=...) は settings の**本文**を期待する。トップレベルを "settings" でもう一度包むと、
        //      ES は index.settings.analysis... という設定を受け取り、unknown setting エラーで**インデックス作成自体が失敗**する。
        Path settings = repoRoot().resolve("common/src/main/resources/es/es-settings.json");
        assertThat(settings).exists();

        JsonNode root = new ObjectMapper().readTree(Files.readString(settings, StandardCharsets.UTF_8));

        assertThat(root.has("settings"))
                .as("중복된 최상위 'settings' 래퍼가 있으면 인덱스 생성이 실패한다(docs/16 B-26)")
                .isFalse();
        assertThat(root.has("analysis"))
                .as("애널라이저 정의는 최상위에 있어야 한다")
                .isTrue();
    }

    @Test
    @DisplayName("es-settings.json 이 선언한 애널라이저는 문서가 참조하는 이름과 일치해야 한다")
    void declaredAnalyzersMustCoverReferencedOnes() throws IOException {
        Path settings = repoRoot().resolve("common/src/main/resources/es/es-settings.json");
        JsonNode analyzers = new ObjectMapper()
                .readTree(Files.readString(settings, StandardCharsets.UTF_8))
                .path("analysis").path("analyzer");

        // ProductDocument 등이 @Field(analyzer = ...) 로 참조하는 이름들.
        // [JA] ProductDocument などが @Field(analyzer = ...) で参照する名前。
        assertThat(analyzers.has("korean_analyzer")).isTrue();
        assertThat(analyzers.has("japanese_analyzer")).isTrue();

        // 플러그인이 주는 토크나이저(nori · kuromoji)는 기본 ES 이미지에 없다 — 클러스터의 ES 가 설치해야 한다.
        // 없으면 재색인이 색인 생성 단계에서 "Unknown tokenizer type" 으로 실패하는데, 단위 테스트는 모두 초록이다(docs/19 §5.2).
        // [JA] プラグインのトークナイザ(nori · kuromoji)は既定の ES イメージにない — クラスタの ES がインストールする必要がある。
        JsonNode tokenizers = new ObjectMapper()
                .readTree(Files.readString(settings, StandardCharsets.UTF_8))
                .path("analysis").path("tokenizer");
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"), StandardCharsets.UTF_8);
        java.util.Map<String, String> pluginOf = java.util.Map.of(
                "nori_tokenizer", "analysis-nori", "kuromoji_tokenizer", "analysis-kuromoji");
        List<String> missing = new ArrayList<>();
        tokenizers.forEach(t -> {
            String plugin = pluginOf.get(t.path("type").asText());
            if (plugin != null && !infra.contains(plugin)) {
                missing.add(t.path("type").asText() + " → " + plugin);
            }
        });
        assertThat(missing).as("k8s/90-dev-infra.yaml 의 Elasticsearch 가 이 플러그인을 설치하지 않는다").isEmpty();
        assertThat(infra).as("플러그인 설치는 initContainer 에서 elasticsearch-plugin 으로")
                .contains("elasticsearch-plugin install");
    }

    @Test
    @DisplayName("B-120: ES 넷(Namespace · PVC · Deployment · Service)은 모두 ecommerce.io/infra=elasticsearch — 한 명령으로 올린다")
    void elasticsearchDocumentsAreSelectableAsOneGroup() throws IOException {
        // 운영(OCI)에는 ES 가 없고, 실습 · 데모에서 검색을 ES 로 돌릴 때만 올린다. 그런데 90-dev-infra.yaml 을 통째로
        // apply 하면 **다른 인프라까지 저장소의 원본으로 되돌린다**(docs/22 §4 — postgres 는 그래서 라벨로 고른다).
        // 🐛 2026-11-19: ES 넷에는 그 라벨이 없어 `-l` 로 고를 수 없었고, 그때그때 문서를 손으로 잘라 내야 했다 —
        //    매니페스트를 손으로 자르는 절차는 틀리기 쉽고, 틀려도 조용히 일부만 올라간다(Service 를 빼먹으면
        //    catalog 가 ES 를 찾지 못한다). 네 문서가 한 라벨로 묶여 있어야 한다.
        // [JA] ES の四つは一つのラベルで選べること — マニフェストを手で切り出す手順は間違えやすい。
        Path infra = repoRoot().resolve("k8s/90-dev-infra.yaml");
        if (!Files.exists(infra)) {
            return;
        }
        List<String> unlabelled = new ArrayList<>();
        List<String> labelled = new ArrayList<>();
        for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(infra, StandardCharsets.UTF_8))) {
            if (!(doc instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> meta = (Map<String, Object>) m.get("metadata");
            if (meta == null) {
                continue;
            }
            String kind = String.valueOf(m.get("kind"));
            String name = String.valueOf(meta.get("name"));
            // ES 그룹 = elasticsearch 네임스페이스의 객체 + 그 Namespace 자체
            // [JA] ES グループ = elasticsearch ネームスペースのオブジェクト + その Namespace 自体
            boolean isEs = "elasticsearch".equals(String.valueOf(meta.get("namespace")))
                    || ("Namespace".equals(kind) && "elasticsearch".equals(name));
            if (!isEs) {
                continue;
            }
            Map<String, Object> labels = (Map<String, Object>) meta.get("labels");
            String group = labels == null ? null : String.valueOf(labels.get("ecommerce.io/infra"));
            if ("elasticsearch".equals(group)) {
                labelled.add(kind + "/" + name);
            } else {
                unlabelled.add(kind + "/" + name);
            }
        }
        assertThat(unlabelled)
                .as("`kubectl apply -f k8s/90-dev-infra.yaml -l ecommerce.io/infra=elasticsearch` 가 이 문서를 빠뜨린다 — "
                        + "metadata.labels 에 { ecommerce.io/infra: elasticsearch } 를 더할 것")
                .isEmpty();
        assertThat(labelled).as("ES 그룹은 Namespace · PVC · Deployment · Service 넷")
                .containsExactlyInAnyOrder("Namespace/elasticsearch", "PersistentVolumeClaim/es-data",
                        "Deployment/elasticsearch", "Service/elasticsearch");
    }

    @Test
    @DisplayName("B-12: PostgreSQL 데이터소스에 MySQL dialect 를 쓰면 안 된다")
    void postgresDatasourceMustNotUseMySqlDialect() throws IOException {
        // chat-service 가 PostgreSQL URL 에 MySQLDialect 를 쓰고 있었다. Hibernate 가 MySQL DDL
        // ("engine=", "auto_increment")을 만들어 보내 **모든 테이블 생성이 실패**했고, 그 실패는
        // WARN 으로만 남아 테이블 없이 서비스가 떠 있는 상태가 됐다.
        // [JA] chat-service が PostgreSQL URL に MySQLDialect を使っていた。Hibernate が MySQL の DDL("engine=", "auto_increment")を
        //      生成して送り、**全テーブルの作成が失敗**した。その失敗は WARN としてしか残らず、テーブルなしでサービスが起動している状態になった。
        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            String content = Files.readString(yml, StandardCharsets.UTF_8);
            boolean usesPostgres = content.contains("jdbc:postgresql");
            boolean declaresMySql = content.lines()
                    .map(String::strip)
                    .filter(l -> !l.startsWith("#"))
                    .anyMatch(l -> l.contains("MySQLDialect"));
            if (usesPostgres && declaresMySql) {
                offenders.add(repoRoot().relativize(yml).toString());
            }
        }
        assertThat(offenders)
                .as("데이터소스와 dialect 가 어긋나면 스키마가 생성되지 않는다(docs/14 B-12)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-10: yml 이 참조하는 환경변수 이름에 오타(STOE)가 없어야 한다")
    void environmentVariableNamesMustNotContainKnownTypos() throws IOException {
        // ${LOCAL_KEY_STOE_PASSWORD} — 'STORE' 의 R 이 빠져 있었다. @Value 가 기본값 없이 읽어
        // 'Could not resolve placeholder' 로 chat-service 가 아예 뜨지 않았다.
        // [JA] ${LOCAL_KEY_STOE_PASSWORD} — 'STORE' の R が抜けていた。@Value がデフォルト値なしで読み、
        //      'Could not resolve placeholder' で chat-service がまったく起動しなかった。
        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            // 주석은 제외한다 — 수정 이력을 설명하느라 옛 이름을 인용하는 경우가 있다.
            // [JA] コメントは除外する — 修正履歴の説明のために古い名前を引用することがある。
            boolean hasTypo = Files.readAllLines(yml, StandardCharsets.UTF_8).stream()
                    .map(String::strip)
                    .filter(l -> !l.startsWith("#"))
                    .anyMatch(l -> l.contains("STOE"));
            if (hasTypo) {
                offenders.add(repoRoot().relativize(yml).toString());
            }
        }
        assertThat(offenders).as("환경변수 이름 오타는 기동 불가로 이어진다(docs/14 B-10)").isEmpty();
    }

    @Test
    @DisplayName("B-28: 설정에 개발자 PC 의 절대 경로가 남아 있으면 안 된다")
    void configMustNotHardcodeDeveloperMachinePaths() throws IOException {
        // 7개 서비스가 Kafka 트러스트스토어를 file:E:/github/... 로 가리키고 있었다.
        // 그 경로는 원저자의 윈도우 PC 에만 존재한다 — 다른 어떤 머신에서도, 컨테이너에서도
        // 존재하지 않는 파일을 가리킨 채 protocol: "SSL" 이 켜져 있었다.
        // 인증서 파일은 ops/07-issue-certificates.sh 가 만들고 환경변수로 주입한다(docs/18).
        // [JA] 7 サービスが Kafka トラストストアを file:E:/github/... で指していた。そのパスは原作者の Windows PC にしか存在しない —
        //      他のどのマシンでもコンテナでも存在しないファイルを指したまま protocol: "SSL" が有効だった。
        //      証明書ファイルは ops/07-issue-certificates.sh が作り、環境変数で注入する(docs/18)。
        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            for (String line : Files.readAllLines(yml, StandardCharsets.UTF_8)) {
                String stripped = line.strip();
                if (stripped.startsWith("#")) {
                    continue; // 옛 경로를 인용하는 설명 주석은 허용한다 ／ [JA] 古いパスを引用する説明コメントは許容する
                }
                // 윈도우 드라이브 문자(E:/...) 또는 홈 디렉터리 절대 경로
                // [JA] Windows のドライブ文字(E:/...)またはホームディレクトリの絶対パス
                if (stripped.matches(".*\\b[A-Za-z]:[/\\\\].*") || stripped.contains("/home/")
                        || stripped.contains("/Users/")) {
                    offenders.add(repoRoot().relativize(yml) + " → " + stripped);
                }
            }
        }
        assertThat(offenders)
                .as("설정은 특정 머신의 경로가 아니라 환경변수로 파일 위치를 받아야 한다(docs/18 §1)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-29: Kafka SSL 스토어 형식은 하드코딩하지 않고 주입받아야 한다")
    void kafkaStoreTypesMustBeInjected() throws IOException {
        // 19개 Kafka 설정 클래스가 ssl.keystore.type 을 "JKS" 로 박아 놓고, 정작 스토어 경로는
        // .p12(PKCS12) 파일을 가리켰다. SSL 을 실제로 켜는 순간 'Invalid keystore format' 으로
        // 죽는 조합인데, 로컬 브로커가 PLAINTEXT 라 아무도 밟아 보지 못했다.
        // [JA] 19 個の Kafka 設定クラスが ssl.keystore.type を "JKS" に固定しておきながら、ストアのパスは .p12(PKCS12)ファイルを指していた。
        //      SSL を実際に有効にした瞬間 'Invalid keystore format' で死ぬ組み合わせだが、ローカルブローカーが PLAINTEXT なので誰も踏まなかった。
        List<String> offenders = new ArrayList<>();
        Path root = repoRoot();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path java : paths.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .toList()) {
                String content = Files.readString(java, StandardCharsets.UTF_8);
                if (!content.contains("SSL_KEYSTORE_TYPE_CONFIG")
                        && !content.contains("SSL_TRUSTSTORE_TYPE_CONFIG")) {
                    continue;
                }
                // 줄바꿈이 낀 경우도 있어 개행을 접어서 본다.
                // [JA] 改行が挟まる場合もあるので、改行を畳んで見る。
                String folded = content.replaceAll("\\s+", " ");
                if (folded.contains("SSL_KEYSTORE_TYPE_CONFIG, \"")
                        || folded.contains("SSL_TRUSTSTORE_TYPE_CONFIG, \"")) {
                    offenders.add(root.relativize(java).toString());
                }
            }
        }
        assertThat(offenders)
                .as("스토어 형식이 파일 확장자와 어긋나면 mTLS 를 켜는 순간 기동이 죽는다(docs/18 §2)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-36: 셸 스크립트에 CR 이 섞이면 안 된다 — 셔뱅이 'bash\\r' 가 된다")
    void shellScriptsMustNotContainCarriageReturns() throws IOException {
        // Windows 의 git 은 core.autocrlf=true 가 기본이라 체크아웃에서 LF 를 CRLF 로 바꾼다.
        // 그러면 `#!/usr/bin/env bash` 가 `bash\r` 를 찾게 되고, 실행 자체가 안 된다:
        //
        //     /usr/bin/env: ‘bash\r’: No such file or directory
        //
        // 증상이 스크립트 내용과 무관해서 원인을 찾기 어렵고, 한 파일을 고쳐도 그것이 호출하는
        // 다음 스크립트에서 똑같이 막힌다(ops/13 → ops/07 에서 실측). .gitattributes 가 이걸
        // 막지만, 규칙이 지워지거나 파일이 CRLF 인 채로 커밋되면 다시 돌아온다.
        // [JA] Windows の git は core.autocrlf=true がデフォルトで、チェックアウト時に LF を CRLF に変える。
        //      すると `#!/usr/bin/env bash` が `bash\r` を探すことになり、実行自体ができない(/usr/bin/env: ‘bash\r’: No such file or directory)。
        //      症状がスクリプトの内容と無関係で原因を探しにくく、一つ直してもそれが呼ぶ次のスクリプトで同じく詰まる(ops/13 → ops/07 で実測)。
        //      .gitattributes がこれを防ぐが、ルールが消されたりファイルが CRLF のままコミットされたりすると再発する。
        List<String> offenders = new ArrayList<>();
        Path root = repoRoot();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path script : paths
                    .filter(p -> p.getFileName().toString().endsWith(".sh"))
                    .filter(p -> !p.toString().contains("/build/") && !p.toString().contains("/bin/"))
                    .filter(p -> !p.toString().contains("/node_modules/"))
                    .filter(p -> !p.toString().contains("/.git/"))
                    .toList()) {
                if (Files.readString(script, StandardCharsets.UTF_8).indexOf('\r') >= 0) {
                    offenders.add(root.relativize(script).toString());
                }
            }
        }
        assertThat(offenders)
                .as("CRLF 스크립트는 실행조차 되지 않는다. 고치려면: sed -i 's/\\r$//' <파일>")
                .isEmpty();

        // 규칙 자체가 사라지면 다음 Windows 체크아웃에서 전부 되돌아간다.
        // [JA] ルール自体が消えると、次の Windows チェックアウトで全部元に戻る。
        assertThat(Files.readString(root.resolve(".gitattributes"), StandardCharsets.UTF_8))
                .as(".gitattributes 가 셸 스크립트의 줄바꿈을 LF 로 고정해야 한다")
                .contains("*.sh")
                .contains("eol=lf");
    }

    @Test
    @DisplayName("B-35: Kafka 보안 프로퍼티는 서비스마다 복제하지 않고 공용 헬퍼가 만든다")
    void kafkaSecurityPropertiesComeFromOneHelper() throws IOException {
        // 24개 Kafka 설정 클래스가 SSL 여섯 줄을 그대로 복제하고 있었다. 복제 자체보다 나쁜 것은
        // **값이 비어 있어도 무조건 넣는다**는 점이었다 — PLAINTEXT 에서는 무해하지만 프로토콜을
        // SSL/SASL_SSL 로 바꾸는 순간 ssl.truststore.location="" 을 열려다 죽는다(docs/32 §4).
        // 이제 KafkaSecuritySettings 만 이 키들을 만든다. 다시 흩어지면 여기서 막는다.
        // [JA] 24 個の Kafka 設定クラスが SSL の 6 行をそのまま複製していた。複製そのものより悪いのは**値が空でも無条件に入れる**点だった —
        //      PLAINTEXT では無害だが、プロトコルを SSL/SASL_SSL に変えた瞬間 ssl.truststore.location="" を開こうとして死ぬ(docs/32 §4)。
        //      今は KafkaSecuritySettings だけがこれらのキーを作る。再び散らばればここで止める。
        List<String> offenders = new ArrayList<>();
        Path root = repoRoot();
        Path helper = root.resolve("common/src/main/java/com/project/common/config/KafkaSecuritySettings.java");
        assertThat(helper).as("공용 헬퍼가 있어야 한다").exists();

        try (Stream<Path> paths = Files.walk(root)) {
            for (Path java : paths.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> !p.equals(helper))
                    .toList()) {
                String content = Files.readString(java, StandardCharsets.UTF_8);
                if (content.contains("SslConfigs.") || content.contains("SaslConfigs.")) {
                    offenders.add(root.relativize(java).toString());
                }
            }
        }
        assertThat(offenders)
                .as("Kafka 보안 키는 KafkaSecuritySettings 한 곳에서만 만든다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-30: Redis 비밀번호는 빈 값으로 조용히 기본화되면 안 된다")
    void redisPasswordMustFallBackToSharedSecret() throws IOException {
        // gateway·order·cart 세 서비스가 Redis 비밀번호를 ${REDIS_PASSWORD:} (빈 기본값) 로
        // 두거나 아예 읽지 않았다. 비밀번호 없는 개발 Redis 에서는 전혀 드러나지 않다가,
        // requirepass 가 걸린 Redis(운영 표준) 앞에서 해당 서비스만 WRONGPASS 로 기동이 죽거나
        // 레이트리미터가 조용히 무력화된다 — 셋 다 스테이징 리허설(ops/12)에서 실측으로 잡혔다.
        // 규칙: REDIS_PASSWORD 를 읽되, 다른 서비스들처럼 LOCAL_DB_PASSWORD 로 폴백해야 한다.
        // [JA] gateway・order・cart の 3 サービスが Redis パスワードを ${REDIS_PASSWORD:}(空のデフォルト)にしていたか、まったく読んでいなかった。
        //      パスワードなしの開発 Redis ではまったく表に出ず、requirepass のかかった Redis(運用の標準)の前で該当サービスだけが WRONGPASS で起動に失敗するか、
        //      レートリミッターが黙って無力化される — 3 つともステージングのリハーサル(ops/12)で実測で見つかった。
        //      ルール: REDIS_PASSWORD を読みつつ、他のサービスと同じく LOCAL_DB_PASSWORD にフォールバックすること。
        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            for (String line : Files.readAllLines(yml, StandardCharsets.UTF_8)) {
                String stripped = line.strip();
                if (stripped.startsWith("#")) {
                    continue;
                }
                if (stripped.matches("password:\\s*\\$\\{REDIS_PASSWORD:\\}")) {
                    offenders.add(repoRoot().relativize(yml) + " → " + stripped);
                }
            }
        }
        assertThat(offenders)
                .as("빈 기본값 Redis 비밀번호는 requirepass 앞에서만 터지는 지뢰다(ops/12 리허설)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-37: Feign 타임아웃은 spring.cloud.openfeign 접두사여야 한다 — feign.client.config 는 읽히지 않는다")
    void feignTimeoutsMustUseTheOpenFeign4Prefix() throws IOException {
        // 모든 yml 이 `feign.client.config.default.readTimeout: 5000` 을 갖고 있었고, 문서(docs/02,
        // docs/03)도 "readTimeout 5s 로 무한 대기 차단"이라고 적고 있었다. 그런데 그 키는
        // Spring Cloud 2022.0(OpenFeign 4.x)부터 `spring.cloud.openfeign.*` 로 바뀌어 **아무도
        // 읽지 않았다.** 폴백도 경고도 없다. 실제 적용값은 Feign 기본값인 연결 10초 / 읽기 60초였다
        // (docs/37 §2.1 — FeignClientProperties 상수 풀과 feign-core Request$Options 바이트코드로 확인).
        //
        // 설정을 바꿨다고 믿었는데 안 읽히고 있던 것 — 이 부류의 결함은 리뷰로는 절대 안 잡힌다.
        // 옛 접두사가 어디든 다시 나타나면 여기서 막는다. 값 자체의 바인딩은 cart-service 의
        // FeignTimeoutBindingTest 가 실제 yml 을 읽어 검증한다.
        // [JA] すべての yml が `feign.client.config.default.readTimeout: 5000` を持ち、文書(docs/02, docs/03)も「readTimeout 5s で無限待ちを遮断」と書いていた。
        //      ところがそのキーは Spring Cloud 2022.0(OpenFeign 4.x)から `spring.cloud.openfeign.*` に変わっており、**誰も読んでいなかった。**
        //      フォールバックも警告もない。実際の適用値は Feign のデフォルトである接続 10 秒 / 読み取り 60 秒だった
        //      (docs/37 §2.1 — FeignClientProperties の定数プールと feign-core Request$Options のバイトコードで確認)。
        //      設定を変えたと信じていたのに読まれていなかった — この種の欠陥はレビューでは決して見つからない。
        //      古い接頭辞がどこかに再び現れればここで止める。値自体のバインディングは cart-service の FeignTimeoutBindingTest が実際の yml を読んで検証する。
        List<String> offenders = new ArrayList<>();
        List<Path> ymls = new ArrayList<>(serviceApplicationYmls());
        ymls.add(repoRoot().resolve("common/src/main/resources/application-common.yml"));

        for (Path yml : ymls) {
            List<String> lines = Files.readAllLines(yml, StandardCharsets.UTF_8);
            // 최상위 `feign:` 아래에 `client:` 가 있으면 옛 접두사다. (`feign.*-url` 은 이 저장소의
            // 자체 키라 최상위 feign: 자체는 허용한다 — 문제는 그 아래의 client.config 다.)
            // [JA] トップレベルの `feign:` の下に `client:` があれば古い接頭辞である(`feign.*-url` はこのリポジトリ独自のキーなので
            //      トップレベルの feign: 自体は許容する — 問題はその下の client.config だ)。
            boolean underTopLevelFeign = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.strip().startsWith("#")) {
                    continue;
                }
                if (line.matches("^feign:\\s*$")) {
                    underTopLevelFeign = true;
                    continue;
                }
                if (!line.isBlank() && !line.startsWith(" ")) {
                    underTopLevelFeign = false;   // 다른 최상위 키로 넘어감 ／ [JA] 別のトップレベルキーへ移った
                }
                if (underTopLevelFeign && line.matches("^\\s+client:\\s*$")) {
                    offenders.add(repoRoot().relativize(yml) + ":" + (i + 1));
                }
            }
        }
        assertThat(offenders)
                .as("feign.client.config.* 는 OpenFeign 4.x 가 읽지 않는다 — spring.cloud.openfeign.client.config.* 로")
                .isEmpty();

        // 그리고 새 접두사가 공유 설정에 **실제로** 있어야 한다. 옛 것을 지우기만 하고 새 것을
        // 안 넣으면 타임아웃이 다시 60초로 돌아간다 — 이 테스트가 통과하면서 그 상태가 되면 안 된다.
        // [JA] そして新しい接頭辞が共有設定に**実際に**なければならない。古いものを消すだけで新しいものを入れなければ、
        //      タイムアウトが再び 60 秒に戻る — このテストが通ったままその状態になってはならない。
        Path shared = repoRoot().resolve("common/src/main/resources/application-common.yml");
        String common = Files.readString(shared, StandardCharsets.UTF_8);
        assertThat(common)
                .as("공유 설정에 spring.cloud.openfeign.client.config.default 가 있어야 한다")
                .containsPattern("(?m)^\\s+openfeign:\\s*$")
                .containsPattern("(?m)^\\s+readTimeout:\\s*\\d+");
    }

    @Test
    @DisplayName("Kafka SSL 프로퍼티는 공유 설정 한 곳에서만 정의되어야 한다")
    void kafkaSslPropertiesMustComeFromSharedConfig() throws IOException {
        // 각 서비스가 kafka.ssl.* 을 다시 선언하면, 환경변수 주입이 어느 파일에 걸리는지
        // 추적이 불가능해진다. 실제로 그렇게 갈라져 있던 탓에 KAFKA_SSL_* 주입이 죽어 있었다.
        // [JA] 各サービスが kafka.ssl.* を再宣言すると、環境変数の注入がどのファイルに効くのか追跡できなくなる。
        //      実際にそうやって分かれていたせいで KAFKA_SSL_* の注入が死んでいた。
        Path shared = repoRoot().resolve("common/src/main/resources/application-common.yml");
        String sharedContent = Files.readString(shared, StandardCharsets.UTF_8);
        // 자바 @Value 가 읽는 네 개의 위치/비밀번호 키와 두 개의 형식 키가 모두 있어야
        // 어떤 서비스에서도 'Could not resolve placeholder' 가 나지 않는다.
        // [JA] Java の @Value が読む 4 つの場所/パスワードキーと 2 つの形式キーがすべてあって初めて、
        //      どのサービスでも 'Could not resolve placeholder' が出ない。
        assertThat(sharedContent)
                .contains("trust-store-location:")
                .contains("trust-store-password:")
                .contains("key-store-location:")
                .contains("key-store-password:")
                .contains("key-store-type:")
                .contains("trust-store-type:");

        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            if (yml.equals(shared)) {
                continue;
            }
            boolean redeclares = Files.readAllLines(yml, StandardCharsets.UTF_8).stream()
                    .map(String::strip)
                    .filter(l -> !l.startsWith("#"))
                    .anyMatch(l -> l.startsWith("trust-store-location:") || l.startsWith("key-store-location:"));
            if (redeclares) {
                offenders.add(repoRoot().relativize(yml).toString());
            }
        }
        assertThat(offenders)
                .as("Kafka 스토어 경로는 application-common.yml 만 정의한다(docs/18 §1)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-31: 서비스가 요구하는 환경변수를 k8s 매니페스트가 전부 제공해야 한다")
    void everyRequiredEnvVarIsProvidedByManifests() throws IOException {
        // ${VAR} 에 기본값이 없으면 Spring 은 'Could not resolve placeholder' 로 **기동을 거부**한다.
        // 실제로 AMAZON_ACCESS_KEY 4종이 어느 매니페스트에도 없어, S3 를 쓰는 두 서비스
        // (user·catalog)만 k3s 배포에서 CrashLoop 였다 — 나머지 7개는 멀쩡해서 원인이
        // 서비스별 문제로 보였다(docs/19). 배포 전에 빌드가 잡는다.
        // [JA] ${VAR} にデフォルト値がないと Spring は 'Could not resolve placeholder' で**起動を拒否**する。
        //      実際に AMAZON_ACCESS_KEY 4 種がどのマニフェストにもなく、S3 を使う 2 サービス(user・catalog)だけが k3s デプロイで CrashLoop だった —
        //      残り 7 つは正常だったので、原因がサービスごとの問題に見えた(docs/19)。デプロイ前にビルドが捕まえる。
        Path root = repoRoot();
        Path k8s = root.resolve("k8s");
        if (!Files.isDirectory(k8s)) {
            return;   // 매니페스트가 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] マニフェストのないチェックアウトでは検査するものがない
        }

        Set<String> provided = new HashSet<>();
        try (Stream<Path> manifests = Files.list(k8s)) {
            for (Path m : manifests.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                String text = Files.readString(m, StandardCharsets.UTF_8);
                // 매니페스트가 변수를 선언하는 두 가지 형태를 모두 읽는다:
                //   ConfigMap/Secret 의 키   →  "  VAR: value"
                //   Deployment 의 env 항목   →  "- name: VAR"
                // [JA] マニフェストが変数を宣言する 2 つの形をどちらも読む:
                //        ConfigMap/Secret のキー   →  "  VAR: value"
                //        Deployment の env 項目     →  "- name: VAR"
                for (Pattern p : List.of(Pattern.compile("^\\s*([A-Z][A-Z0-9_]{2,}):", Pattern.MULTILINE),
                                         Pattern.compile("name:\\s*([A-Z][A-Z0-9_]{2,})"))) {
                    Matcher matcher = p.matcher(text);
                    while (matcher.find()) {
                        provided.add(matcher.group(1));
                    }
                }
            }
        }

        List<String> offenders = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            if (!yml.getFileName().toString().equals("application-local.yml")) {
                continue;
            }
            // 기본값이 없는 ${VAR} 만 — ${VAR:기본값} 은 없어도 뜬다.
            // [JA] デフォルト値のない ${VAR} だけ — ${VAR:デフォルト値} はなくても起動する。
            Matcher required = Pattern.compile("\\$\\{([A-Z][A-Z0-9_]+)}")
                    .matcher(Files.readString(yml, StandardCharsets.UTF_8));
            while (required.find()) {
                String var = required.group(1);
                if (!provided.contains(var)) {
                    offenders.add(root.relativize(yml) + " → " + var);
                }
            }
        }

        assertThat(offenders)
                .as("매니페스트가 주지 않는 필수 환경변수는 배포 즉시 CrashLoop 이 된다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-32: 커넥션 풀 총합이 PostgreSQL max_connections 를 넘지 않아야 한다")
    void connectionPoolTotalMustFitWithinServerLimit() throws IOException {
        // 풀 크기는 서비스 하나만 보면 항상 합리적으로 보인다. 문제는 **총합**이다:
        // 데이터소스 수 × 풀 크기 × 레플리카 수가 서버의 max_connections 를 넘는 순간
        // 늦게 뜬 파드가 'FATAL: sorry, too many clients already' 로 기동조차 못 한다.
        // 기본값(10)을 그대로 두면 8 × 10 × 3 = 240 으로 기본 한도 100 을 두 배 넘게 초과했다.
        // [JA] プールサイズはサービス一つだけを見ると常に妥当に見える。問題は**合計**だ:
        //      データソース数 × プールサイズ × レプリカ数がサーバーの max_connections を超えた瞬間、
        //      遅れて起動したポッドが 'FATAL: sorry, too many clients already' で起動すらできない。
        //      デフォルト(10)のままだと 8 × 10 × 3 = 240 で、デフォルト上限 100 を 2 倍以上超えていた。
        int datasources = 0;
        List<String> unsized = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            if (!yml.getFileName().toString().equals("application-local.yml")) {
                continue;
            }
            String content = Files.readString(yml, StandardCharsets.UTF_8);
            long count = content.lines()
                    .map(String::strip)
                    .filter(l -> l.startsWith("url:") && l.contains("jdbc:postgresql"))
                    .count();
            if (count == 0) {
                continue;
            }
            datasources += (int) count;
            long pools = content.lines().map(String::strip)
                    .filter(l -> l.startsWith("maximum-pool-size:")).count();
            if (pools < count) {
                unsized.add(repoRoot().relativize(yml)
                        + " (데이터소스 " + count + "개 중 풀 명시 " + pools + "개)");
            }
        }

        assertThat(unsized)
                .as("풀 크기를 명시하지 않으면 HikariCP 기본값 10 이 적용된다 — 총합 계산이 불가능해진다")
                .isEmpty();

        // 선언된 기본 풀 크기를 읽어 총합을 계산한다.
        // [JA] 宣言されたデフォルトのプールサイズを読んで合計を計算する。
        int poolSize = Integer.parseInt(
                Pattern.compile("maximum-pool-size:\\s*\\$\\{DB_POOL_SIZE:(\\d+)}")
                        .matcher(Files.readString(
                                repoRoot().resolve("order-service/src/main/resources/application-local.yml"),
                                StandardCharsets.UTF_8))
                        .results().findFirst().orElseThrow().group(1));

        int maxReplicas = 3;   // k8s/70-autoscaling.yaml
        int serverLimit = 200; // docs/19 §3 이 요구하는 max_connections (기본 100 에서 상향) ／ [JA] docs/19 §3 が要求する max_connections(デフォルト 100 から引き上げ)
        int total = datasources * poolSize * maxReplicas;

        assertThat(total)
                .as("데이터소스 %d × 풀 %d × 레플리카 %d = %d 커넥션. "
                        + "서버 max_connections(%d)를 넘으면 파드가 기동 실패한다(docs/19 §3).",
                        datasources, poolSize, maxReplicas, total, serverLimit)
                .isLessThanOrEqualTo(serverLimit);
    }

    @Test
    @DisplayName("B-33: 스키마는 Flyway 가 소유한다 — ddl-auto 로 DDL 을 내면 안 된다")
    void hibernateMustNotOwnTheSchema() throws IOException {
        // `ddl-auto: update` 는 세 가지가 동시에 문제였다(docs/20):
        //   · 스키마 변경이 이력에 남지 않는다
        //   · 운영 DB 에 리뷰도 롤백 계획도 없는 DDL 이 나간다
        //   · 제약을 **지우지 않는다** — 잘못 걸린 UNIQUE 가 영원히 남았고, 그래서
        //     엔티티를 고친 뒤에도 V4 마이그레이션을 따로 써야 했다
        // 되돌아오기 쉬운 설정이라(한 줄이면 된다) 빌드가 막는다.
        // [JA] `ddl-auto: update` は 3 つが同時に問題だった(docs/20):
        //        · スキーマ変更が履歴に残らない
        //        · 運用 DB にレビューもロールバック計画もない DDL が流れる
        //        · 制約を**消さない** — 誤って付いた UNIQUE が永遠に残り、エンティティを直した後も V4 マイグレーションを別に書く必要があった
        //      戻りやすい設定なので(1 行で済む)ビルドが止める。
        Pattern ddlAuto = Pattern.compile("ddl-auto:\\s*(\\S+)");
        List<String> offenders = new ArrayList<>();
        Path root = repoRoot();

        for (Path yml : serviceApplicationYmls()) {
            for (String line : Files.readAllLines(yml, StandardCharsets.UTF_8)) {
                String stripped = line.strip();
                if (stripped.startsWith("#")) {
                    continue;
                }
                Matcher m = ddlAuto.matcher(stripped);
                if (!m.find()) {
                    continue;
                }
                // ${DDL_AUTO:validate} 처럼 주입 가능한 형태도 **기본값**으로 판정한다 —
                // 운영에서 환경변수로 덮어쓰는 것은 의도적 행위이고, 위험한 것은 커밋된 기본값이다.
                // [JA] ${DDL_AUTO:validate} のような注入可能な形も**デフォルト値**で判定する —
                //      運用で環境変数により上書きするのは意図的な行為であり、危険なのはコミットされたデフォルト値だ。
                String value = m.group(1);
                Matcher def = Pattern.compile("\\$\\{[^:}]+:([^}]*)}").matcher(value);
                String effective = def.matches() ? def.group(1) : value;
                if (!effective.equals("validate") && !effective.equals("none")) {
                    offenders.add(root.relativize(yml) + " → ddl-auto: " + value);
                }
            }
        }

        assertThat(offenders)
                .as("스키마는 Flyway 의 V*__baseline_schema.sql 이 소유한다. "
                        + "엔티티를 바꿨다면 새 마이그레이션을 쓰고, 베이스라인은 "
                        + "`-PexportSchema` + ops/tools/hbm2flyway.py 로 다시 뽑는다(docs/20)")
                .isEmpty();

        // 마이그레이션이 실제로 존재하는지도 본다 — validate 만 켜고 베이스라인이 없으면
        // 빈 DB 에서 'Schema-validation: missing table' 로 기동조차 못 한다.
        // [JA] マイグレーションが実際に存在するかも見る — validate だけ有効にしてベースラインがないと、
        //      空の DB で 'Schema-validation: missing table' となり起動すらできない。
        List<String> missingBaseline = new ArrayList<>();
        for (Path yml : serviceApplicationYmls()) {
            if (!yml.getFileName().toString().equals("application-local.yml")) {
                continue;
            }
            String content = Files.readString(yml, StandardCharsets.UTF_8);
            if (!content.contains("jdbc:postgresql")) {
                continue;
            }
            Path migrations = yml.getParent().resolve("db/migration");
            boolean hasBaseline = false;
            if (Files.isDirectory(migrations)) {
                try (Stream<Path> files = Files.list(migrations)) {
                    hasBaseline = files.anyMatch(
                            p -> p.getFileName().toString().contains("baseline_schema"));
                }
            }
            if (!hasBaseline) {
                missingBaseline.add(root.relativize(yml).toString());
            }
        }

        assertThat(missingBaseline)
                .as("ddl-auto 를 끈 서비스는 스키마를 만들어 줄 베이스라인 마이그레이션이 있어야 한다")
                .isEmpty();
    }

    /**
     * 파드에 상태를 두기 때문에 수평 확장하면 <b>기능이 깨지는</b> 서비스. docs/21 참조.
     * chat-service 는 2026-11-01 에 빠졌다 — 구독자에게 보내는 것을 Redis 팬아웃으로 모든 파드에 퍼뜨린다(StompFanout, B-107).
     *
     * <p>[JA] ポッドに状態を持つため、水平スケールすると<b>機能が壊れる</b>サービス。docs/21 参照。
     * chat-service は 2026-11-01 に外れた — 購読者への送信を Redis ファンアウトで全ポッドに広げる(StompFanout, B-107)。
     */
    private static final Map<String, String> SINGLETON_SERVICES = Map.of(
            "eureka-server",
            "standalone 설정(register-with-eureka=false)이라 2개면 서로 모르는 레지스트리 두 개가 된다");

    @Test
    @DisplayName("B-34: 수평 확장이 불가능한 서비스는 레플리카 1 + HPA 대상 제외여야 한다")
    void singletonServicesMustNotBeScaled() throws IOException {
        // 숫자를 1에서 2로 바꾸는 건 한 줄이고, 리뷰에서 "왜 여기만 1이지?" 하며 통과되기 쉽다.
        // 그런데 이 둘은 늘리는 순간 **조용히** 깨진다 — 파드는 정상이고 로그도 깨끗한데
        // 사용자가 채팅을 못 받거나, 디스커버리가 파드마다 다르게 보인다. 빌드가 막는다.
        // [JA] 数字を 1 から 2 に変えるのは 1 行で、レビューで「なぜここだけ 1 なのか」と言いつつ通りやすい。
        //      しかしこの 2 つは増やした瞬間**黙って**壊れる — ポッドは正常でログもきれいなのに、
        //      ユーザーがチャットを受け取れなかったり、ディスカバリーがポッドごとに違って見えたりする。ビルドが止める。
        Path k8s = repoRoot().resolve("k8s");
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> files = Files.list(k8s)) {
            for (Path manifest : files.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                String content = Files.readString(manifest, StandardCharsets.UTF_8);
                for (Map.Entry<String, String> entry : SINGLETON_SERVICES.entrySet()) {
                    String service = entry.getKey();

                    if (manifest.getFileName().toString().contains(service)) {
                        // 주석이 아닌 replicas 선언만 본다.
                        // [JA] コメントではない replicas 宣言だけを見る。
                        content.lines().map(String::strip)
                                .filter(l -> !l.startsWith("#") && l.startsWith("replicas:"))
                                .forEach(l -> {
                                    String value = l.substring("replicas:".length()).strip();
                                    if (!value.equals("1")) {
                                        offenders.add(service + ": replicas " + value + " — " + entry.getValue());
                                    }
                                });
                    }

                    // HPA 는 파일 이름과 무관하게 어디에나 있을 수 있다.
                    // [JA] HPA はファイル名と無関係にどこにでもあり得る。
                    if (content.contains("HorizontalPodAutoscaler")
                            && content.contains("kind: Deployment, name: " + service)) {
                        offenders.add(service + ": HPA 대상 — " + entry.getValue());
                    }
                }
            }
        }

        assertThat(offenders)
                .as("이 서비스들을 늘리려면 먼저 상태를 파드 밖으로 빼야 한다 "
                        + "(peer-aware Eureka). 그 전까지는 늘리면 조용히 깨진다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-107: chat 이 구독자에게 보내는 곳은 StompFanout 하나 — 직접 보내면 다른 파드의 구독자가 못 받는다")
    void chatSendsToSubscribersOnlyThroughFanout() throws IOException {
        // chat-service 는 여러 파드다(2026-11-01, docs/21 §2). 브로커는 여전히 파드마다의 인메모리(enableSimpleBroker)이고,
        // Kafka 컨슈머 그룹은 메시지를 파드 하나에만 준다 — 그 파드가 SimpMessagingTemplate 으로 직접 보내면 그 파드에 붙은
        // 사람만 받는다(파드 둘이면 절반이 조용히 못 받는다). 그래서 보내기는 StompFanout(Redis pub/sub → 모든 파드) 하나로.
        // [JA] chat-service は複数 Pod である(2026-11-01, docs/21 §2)。ブローカーは依然として Pod ごとのインメモリ(enableSimpleBroker)で、
        //      Kafka コンシューマーグループはメッセージを一つの Pod にしか渡さない — その Pod が SimpMessagingTemplate で直接送ると、その Pod に
        //      つながった人だけが受け取る(Pod 二つなら半分が黙って受け取れない)。だから送信は StompFanout(Redis pub/sub → 全 Pod)一つに。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        // [JA] chat の購読者への送信は StompFanout だけ — 直接送ると別の Pod の購読者に届かない。
        Path src = repoRoot().resolve("chat-service/src/main/java");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                if (f.getFileName().toString().equals("StompFanout.java")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i).strip();
                    if (l.startsWith("//") || l.startsWith("*")) {
                        continue;
                    }
                    if (l.matches(".*\\b(SimpMessageSendingOperations|SimpMessagingTemplate)\\b.*") && !l.startsWith("import ")
                            || l.matches(".*\\.convertAndSend(ToUser)?\\s*\\(.*") && !l.contains("redis.")) {
                        offenders.add(repoRoot().relativize(f) + ":" + (i + 1) + "  " + l);
                    }
                }
            }
        }
        assertThat(offenders).as("구독자에게는 StompFanout.send(주소, 페이로드) 로 보낸다(chat-service/…/message/fanout)").isEmpty();
        String config = Files.readString(src.resolve("com/project/chat_service/message/fanout/StompFanoutConfig.java"), StandardCharsets.UTF_8);
        assertThat(config).as("받는 쪽은 스레드 하나로 — 기본 실행기는 메시지마다 스레드라 순서가 뒤섞인다").contains("setTaskExecutor(");
    }

    /** 베이스 매니페스트가 배포하는 서비스 = {@code image: REGISTRY_PLACEHOLDER/ecommerce-msa/<이름>}. */
    // [JA] ベースマニフェストがデプロイするサービス = {@code image: REGISTRY_PLACEHOLDER/ecommerce-msa/<名前>}。
    private static Set<String> baseServiceImages() throws IOException {
        Path k8s = repoRoot().resolve("k8s");
        Set<String> names = new HashSet<>();
        try (Stream<Path> files = Files.list(k8s)) {
            for (Path m : files.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                Matcher matcher = Pattern.compile("image:\\s*REGISTRY_PLACEHOLDER/ecommerce-msa/([a-z0-9-]+)")
                        .matcher(Files.readString(m, StandardCharsets.UTF_8));
                while (matcher.find()) {
                    names.add(matcher.group(1));
                }
            }
        }
        return names;
    }

    @Test
    @DisplayName("B-39: 새 서비스를 더하면 오버레이 5개가 전부 따라와야 한다 — 빠지면 ImagePullBackOff 이거나 자원 예산이 조용히 깨진다")
    void everyBaseServiceIsCoveredByOverlays() throws IOException {
        // 서비스를 하나 더하는 일은 파일 한 개(k8s/4x-*.yaml)로 끝나지 않는다. 오버레이마다
        // **이름을 손으로 열거한** 자리가 있고, 빠뜨렸을 때의 증상이 자리마다 다르다:
        //
        //   images: 누락        → REGISTRY_PLACEHOLDER 가 그대로 남아 ImagePullBackOff.
        //                        ops/28 은 배포 전에 레지스트리를 확인하다 죽는다(그나마 시끄럽다).
        //   자원 패치 누락      → **조용하다.** 베이스의 250m/384Mi 가 그대로 적용되고, 2 OCPU
        //                        박스에서는 그 한 개 때문에 다른 파드가 Pending 이 된다.
        //                        "왜 스케줄이 안 되지"로 보이지 saga-projection 문제로 보이지 않는다.
        //
        // 실제로 saga-projection 을 더할 때 다섯 자리 중 네 자리를 빠뜨렸다(docs/38 §1.17).
        // [JA] サービスを一つ足す作業はファイル 1 つ(k8s/4x-*.yaml)では終わらない。オーバーレイごとに**名前を手で列挙した**箇所があり、
        //      漏らしたときの症状が箇所ごとに違う:
        //        images: の漏れ      → REGISTRY_PLACEHOLDER がそのまま残り ImagePullBackOff。
        //                              ops/28 はデプロイ前にレジストリを確認する段階で死ぬ(まだ騒がしい方だ)。
        //        リソースパッチの漏れ → **静かだ。** ベースの 250m/384Mi がそのまま適用され、2 OCPU のマシンではその 1 つのせいで
        //                              他のポッドが Pending になる。「なぜスケジュールされないのか」に見え、saga-projection の問題には見えない。
        //      実際に saga-projection を足したとき、5 箇所中 4 箇所を漏らした(docs/38 §1.17)。
        Set<String> services = baseServiceImages();
        assertThat(services).as("베이스가 배포하는 서비스").contains("gateway-server", "order-service");

        List<String> offenders = new ArrayList<>();
        Path overlays = repoRoot().resolve("k8s-overlays");

        try (Stream<Path> dirs = Files.list(overlays)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                Path kust = dir.resolve("kustomization.yaml");
                if (!Files.exists(kust)) {
                    continue;
                }
                String body = Files.readString(kust, StandardCharsets.UTF_8);
                String overlay = dir.getFileName().toString();

                // ① images: 를 선언하는 오버레이는 **전부** 열거해야 한다. 상속만 하는
                //    오버레이(external·oci)는 images 블록이 없으므로 검사 대상이 아니다.
                // [JA] ① images: を宣言するオーバーレイは**すべて**列挙しなければならない。継承だけのオーバーレイ(external・oci)は
                //         images ブロックがないので検査対象ではない。
                if (body.contains("\nimages:")) {
                    Matcher declared = Pattern.compile("^\\s*-\\s*name:\\s*\\S*ecommerce-msa/([a-z0-9-]+)\\s*$",
                            Pattern.MULTILINE).matcher(body);
                    Set<String> named = new HashSet<>();
                    while (declared.find()) {
                        named.add(declared.group(1));
                    }
                    for (String svc : services) {
                        if (!named.contains(svc)) {
                            offenders.add("k8s-overlays/" + overlay + " images: 에 " + svc + " 없음 → ImagePullBackOff");
                        }
                    }
                }

                // ② 자원을 깎는 오버레이(external·oci)는 frontend 를 뺀 자바 서비스 전부를
                //    정규식에 담아야 한다. frontend 는 nginx 라 따로 다룬다.
                // [JA] ② リソースを削るオーバーレイ(external・oci)は、frontend を除く Java サービス全部を正規表現に含めなければならない。
                //         frontend は nginx なので別に扱う。
                if (overlay.equals("external") || overlay.equals("oci")) {
                    for (String svc : services) {
                        if (!svc.equals("frontend") && !body.contains(svc)) {
                            offenders.add("k8s-overlays/" + overlay + " 자원 패치 대상에 " + svc
                                    + " 없음 → 베이스 요청량(250m)이 그대로 적용된다");
                        }
                    }
                }
            }
        }

        assertThat(offenders)
                .as("서비스를 더할 때 오버레이를 같이 고치지 않으면, 증상이 그 서비스와 무관한 곳에서 나타난다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-41: ops/02 의 DLT 목록이 모든 @KafkaListener 토픽을 덮어야 한다")
    void dltTopicListCoversEveryListener() throws IOException {
        // DLT 가 없는 토픽은 **평소에 아무 증상이 없다.** DeadLetterPublishingRecoverer 는 처리
        // 실패가 났을 때만 동작하기 때문이다. 그러다 정말 poison message 가 하나 들어오면 없는
        // 토픽에 쓰려다 실패하고 그 파티션이 막힌다 — DLQ 를 도입한 이유였던 바로 그 장애다
        // (docs/03 F-2). outgoing-mail·user-presence 가 실제로 그렇게 빠져 있었다.
        // [JA] DLT のないトピックは**普段は何の症状もない。** DeadLetterPublishingRecoverer は処理失敗が起きたときだけ動くからだ。
        //      そこへ本当に poison message が一つ入ると、存在しないトピックに書こうとして失敗し、そのパーティションが詰まる —
        //      DLQ を導入した理由そのものの障害だ(docs/03 F-2)。outgoing-mail・user-presence が実際にそうやって漏れていた。
        Path script = repoRoot().resolve("ops/02-create-dlt-topics.sh");
        assertThat(script).exists();

        Matcher decl = Pattern.compile("^TOPICS=\\(([^)]*)\\)", Pattern.MULTILINE)
                .matcher(Files.readString(script, StandardCharsets.UTF_8));
        assertThat(decl.find()).as("ops/02 의 TOPICS 선언").isTrue();
        Set<String> provisioned = new HashSet<>(List.of(decl.group(1).trim().split("\\s+")));

        Set<String> listened = new HashSet<>();
        try (Stream<Path> paths = Files.walk(repoRoot())) {
            for (Path p : paths.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().contains("/src/main/java/"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/"))
                    .toList()) {
                listened.addAll(listenerTopics(Files.readString(p, StandardCharsets.UTF_8)));
            }
        }
        assertThat(listened).as("리스너가 있는 토픽").contains("order", "payment");

        List<String> missing = listened.stream().filter(t -> !provisioned.contains(t)).sorted().toList();
        assertThat(missing)
                .as("이 토픽들은 처리 실패 시 <topic>.DLT 로 격리되는데 그 토픽을 아무도 만들지 않는다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-42: 리스너 컨테이너 팩토리는 전부 DLT 에러 핸들러를 달아야 한다")
    void everyListenerContainerFactorySetsTheErrorHandler() throws IOException {
        // DLT 토픽을 만들어 두는 것만으로는 부족하다. 컨테이너 팩토리가 에러 핸들러를 달지 않으면
        // 그 토픽의 DLT 는 **만들어만 놓고 아무도 쓰지 않는다.** 실패한 레코드는 격리되지 않고
        // 무한 재시도로 파티션을 막는다.
        //
        // 특히 이름이 kafkaListenerContainerFactory 인 빈은 containerFactory 를 지정하지 않은
        // 리스너의 **기본값**이라 조용히 선택된다. coupon-service 가 정확히 그 상태였다.
        // [JA] DLT トピックを作っておくだけでは足りない。コンテナファクトリーがエラーハンドラーを付けないと、そのトピックの DLT は
        //      **作っただけで誰も使わない。** 失敗したレコードは隔離されず、無限リトライでパーティションを塞ぐ。
        //      特に名前が kafkaListenerContainerFactory の Bean は、containerFactory を指定しないリスナーの**デフォルト**なので黙って選ばれる。
        //      coupon-service がまさにその状態だった。
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> paths = Files.walk(repoRoot())) {
            for (Path p : paths.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().equals("KafkaConsumerConfig.java"))
                    .filter(f -> f.toString().contains("/src/main/java/"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/"))
                    .toList()) {
                String rel = repoRoot().relativize(p).toString();
                // @Bean 단위로 자른다. 마지막 조각까지 포함해야 파일 끝의 팩토리를 놓치지 않는다.
                // [JA] @Bean 単位で切る。最後の断片まで含めないと、ファイル末尾のファクトリーを見落とす。
                String[] beans = Files.readString(p, StandardCharsets.UTF_8).split("\n    @Bean");
                for (int i = 1; i < beans.length; i++) {
                    Matcher factory = Pattern.compile("ConcurrentKafkaListenerContainerFactory<[^>]*>\\s+(\\w+)\\s*\\(")
                            .matcher(beans[i]);
                    if (factory.find() && !beans[i].contains("setCommonErrorHandler")) {
                        offenders.add(rel + " → " + factory.group(1) + "() 에 setCommonErrorHandler 없음");
                    }
                }
            }
        }

        assertThat(offenders)
                .as("에러 핸들러가 없는 팩토리의 리스너는 실패 레코드를 DLT 로 보내지 못하고 파티션을 막는다")
                .isEmpty();
    }

    /** {@code @KafkaListener(... topics = "x" ...)} 의 토픽 리터럴. 주석 처리된 리스너는 세지 않는다. */
    // [JA] {@code @KafkaListener(... topics = "x" ...)} のトピックリテラル。コメントアウトされたリスナーは数えない。
    private static Set<String> listenerTopics(String source) {
        String live = source.lines()
                .filter(l -> !l.strip().startsWith("//") && !l.strip().startsWith("*"))
                .reduce("", (a, b) -> a + b + "\n");

        Set<String> found = new HashSet<>();
        int from = 0;
        while (true) {
            int at = live.indexOf("@KafkaListener", from);
            if (at < 0) {
                break;
            }
            int open = live.indexOf('(', at);
            if (open < 0) {
                break;
            }
            // 괄호 균형을 맞춰 애노테이션 본문만 잘라낸다 — properties = {...} 같은 중첩이 있다.
            // [JA] 括弧の釣り合いを取ってアノテーション本文だけを切り出す — properties = {...} のような入れ子がある。
            int depth = 0;
            int end = open;
            while (end < live.length()) {
                char c = live.charAt(end);
                if (c == '(') depth++;
                else if (c == ')' && --depth == 0) break;
                end++;
            }
            String body = live.substring(open, Math.min(end + 1, live.length()));
            Matcher topics = Pattern.compile("topics\\s*=\\s*(\\{[^}]*\\}|\"[^\"]*\")").matcher(body);
            while (topics.find()) {
                Matcher literal = Pattern.compile("\"([a-z0-9-]+)\"").matcher(topics.group(1));
                while (literal.find()) {
                    found.add(literal.group(1));
                }
            }
            from = end + 1;
        }
        return found;
    }

    @Test
    @DisplayName("B-40: 클러스터 내 PostgreSQL 초기화가 만드는 DB 목록이 서비스의 JDBC URL 을 전부 덮어야 한다")
    void devInfraCreatesEveryDatabaseTheManifestsConnectTo() throws IOException {
        // 90-dev-infra 의 init 스크립트는 DB 이름을 **손으로 나열한다**. 서비스를 더하면서 여기를
        // 빠뜨리면 그 서비스만 `FATAL: database "notificationdb" does not exist` 로 죽고 나머지는
        // 멀쩡하다. 증상이 그 서비스 안에 있는 것처럼 보여서 엉뚱한 곳을 뒤지게 된다.
        // 게다가 init 스크립트는 **빈 PGDATA 에서 한 번만** 돌기 때문에, 고쳐도 파드를 다시
        // 만들지 않으면 반영되지 않는다 — 두 번 헷갈리는 종류다.
        // [JA] 90-dev-infra の init スクリプトは DB 名を**手で列挙する**。サービスを足すときここを漏らすと、
        //      そのサービスだけ `FATAL: database "notificationdb" does not exist` で死に、残りは正常だ。
        //      症状がそのサービスの中にあるように見えるので、見当違いの場所を探すことになる。
        //      しかも init スクリプトは**空の PGDATA で一度だけ**走るので、直してもポッドを作り直さないと反映されない — 二度迷う種類だ。
        Path infra = repoRoot().resolve("k8s/90-dev-infra.yaml");
        if (!Files.exists(infra)) {
            return;
        }

        Matcher loop = Pattern.compile("for db in ([a-z0-9 ]+); do")
                .matcher(Files.readString(infra, StandardCharsets.UTF_8));
        assertThat(loop.find()).as("90-dev-infra 의 DB 생성 루프").isTrue();
        Set<String> created = new HashSet<>(List.of(loop.group(1).trim().split("\\s+")));

        Set<String> required = new HashSet<>();
        try (Stream<Path> files = Files.list(repoRoot().resolve("k8s"))) {
            for (Path m : files.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                Matcher url = Pattern.compile("jdbc:postgresql://\\$\\(POSTGRES_HOST\\):\\$\\(POSTGRES_PORT\\)/([a-z0-9]+)")
                        .matcher(Files.readString(m, StandardCharsets.UTF_8));
                while (url.find()) {
                    required.add(url.group(1));
                }
            }
        }
        assertThat(required).as("매니페스트가 붙는 DB").contains("userdb", "orderdb");

        List<String> missing = required.stream().filter(db -> !created.contains(db)).sorted().toList();
        assertThat(missing)
                .as("90-dev-infra 의 init 스크립트가 만들지 않는 DB 에 붙는 서비스는 기동하지 못한다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-38: 컴팩션이 필요한 토픽은 ops/02 가 만든다 — 이름이 앱 설정과 같아야 한다")
    void compactedStateTopicIsProvisionedUnderTheSameName() throws IOException {
        // saga-projection 의 출력 토픽은 **컴팩션이어야** 한다. Streams 는 싱크 토픽을 만들지 않으므로
        // 아무도 안 만들면 브로커가 delete 정책으로 자동 생성하고, 증상은 retention 이 지난 뒤에야
        // 나타난다 — 과거 주문의 상태가 조용히 사라진다(docs/38 §1.17).
        //
        // 그래서 ops/02 가 만드는데, 그 스크립트는 토픽 이름을 **자기 기본값으로** 들고 있다.
        // 앱의 이름을 바꾸고 스크립트를 안 고치면 둘 다 조용히 어긋난다: 앱은 자기가 자동 생성한
        // delete 토픽에 쓰고, 스크립트는 아무도 안 쓰는 토픽을 컴팩션으로 만든다. 둘 다 성공으로 보인다.
        // [JA] saga-projection の出力トピックは**コンパクションでなければならない**。Streams はシンクトピックを作らないので、
        //      誰も作らなければブローカーが delete ポリシーで自動生成し、症状は retention が過ぎてから現れる — 過去の注文の状態が黙って消える(docs/38 §1.17)。
        //      そこで ops/02 が作るが、そのスクリプトはトピック名を**自分のデフォルト値として**持っている。
        //      アプリの名前を変えてスクリプトを直さないと、両方が黙ってずれる: アプリは自分が自動生成した delete トピックに書き、
        //      スクリプトは誰も書かないトピックをコンパクションで作る。どちらも成功に見える。
        Path yml = repoRoot().resolve("saga-projection/src/main/resources/application-local.yml");
        Path script = repoRoot().resolve("ops/02-create-dlt-topics.sh");
        if (!Files.exists(yml)) {
            return;   // 모듈이 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] モジュールのないチェックアウトでは検査するものがない
        }
        assertThat(script).as("컴팩션 토픽을 만드는 스크립트").exists();

        // 'state-dir:' 이 아니라 'state:' 만 — topics 블록의 값이다. timeline 은 주문 진행 타임라인(docs/76).
        // [JA] 'state-dir:' ではなく 'state:' だけ — topics ブロックの値だ。timeline は注文進行タイムライン(docs/76)。
        String ymlText = Files.readString(yml, StandardCharsets.UTF_8);
        String scriptText = Files.readString(script, StandardCharsets.UTF_8);
        Matcher defaults = Pattern.compile("STATE_TOPICS=\"\\$\\{STATE_TOPICS:-([^}]+)\\}\"").matcher(scriptText);
        assertThat(defaults.find()).as("ops/02 의 STATE_TOPICS 기본값").isTrue();
        List<String> provisioned = List.of(defaults.group(1).trim().split("\\s+"));

        for (String key : List.of("state", "timeline")) {
            Matcher m = Pattern.compile("^\\s*" + key + ":\\s*(\\S+)\\s*$", Pattern.MULTILINE).matcher(ymlText);
            assertThat(m.find()).as("saga-projection.topics." + key + " 선언").isTrue();
            String topic = m.group(1);
            assertThat(provisioned)
                    .as("ops/02 의 STATE_TOPICS 기본값에 앱의 saga-projection.topics.%s('%s')가 없다", key, topic)
                    .contains(topic);
        }
        assertThat(scriptText).as("상태 토픽은 컴팩션으로 만들어야 한다").contains("cleanup.policy=compact");
    }

    @Test
    @DisplayName("B-43: 배포 스크립트의 롤아웃 대기 시간은 매니페스트의 startupProbe 예산보다 길어야 한다")
    void rolloutTimeoutMustOutlastTheStartupBudget() throws IOException {
        // 둘이 **같으면** 정상 기동이 타임아웃과 경합해서 진다. 그러면 ops/28 은 실패로 판정해
        // 자동 복귀시키고, 구 ReplicaSet 파드가 다시 Running 이 되므로 운영자는 배포가 성공한
        // 것으로 오해한다 — 실패가 성공처럼 보이는 조합이라 특히 나쁘다.
        //
        // 실제로 겪었다: 기본값 300초 vs startupProbe 60×5초=300초. 마이그레이션 4개를
        // 한꺼번에 도는 첫 배포에서 user-service 가 이렇게 롤백됐다.
        //
        // 이 가드레일이 지키는 것은 "매니페스트의 프로브 예산을 늘릴 때 스크립트도 같이
        // 늘린다"는 규칙이다. 한쪽만 바꾸면 조용히 예전 상태로 돌아간다.
        // [JA] 両者が**同じ**だと、正常な起動がタイムアウトと競合して負ける。すると ops/28 は失敗と判定して自動復帰させ、
        //      旧 ReplicaSet のポッドが再び Running になるので、運用者はデプロイが成功したと誤解する — 失敗が成功に見える組み合わせで特に悪い。
        //      実際に経験した: デフォルト 300 秒 vs startupProbe 60×5 秒=300 秒。マイグレーション 4 つを一度に回す初回デプロイで user-service がこうしてロールバックされた。
        //      このガードレールが守るのは「マニフェストのプローブ予算を増やすときはスクリプトも一緒に増やす」というルールだ。片方だけ変えると黙って以前の状態に戻る。
        Path script = repoRoot().resolve("ops/28-deploy.sh");
        assertThat(script).as("배포 스크립트").exists();

        Matcher t = Pattern.compile("ROLLOUT_TIMEOUT:-(\\d+)s\\}")
                .matcher(Files.readString(script, StandardCharsets.UTF_8));
        assertThat(t.find()).as("ops/28 의 ROLLOUT_TIMEOUT 기본값 선언").isTrue();
        int rolloutSeconds = Integer.parseInt(t.group(1));

        int worstBudget = 0;
        String worstFile = "";
        try (Stream<Path> manifests = Files.list(repoRoot().resolve("k8s"))) {
            for (Path m : manifests.filter(p -> p.getFileName().toString().endsWith(".yaml")).toList()) {
                String body = Files.readString(m, StandardCharsets.UTF_8);
                int at = body.indexOf("startupProbe:");
                if (at < 0) {
                    continue;
                }
                // startupProbe 블록 안의 값만 본다. 뒤따르는 liveness/readiness 의
                // periodSeconds 를 집으면 예산이 엉뚱해진다.
                // [JA] startupProbe ブロック内の値だけを見る。後に続く liveness/readiness の periodSeconds を拾うと予算がおかしくなる。
                String block = body.substring(at, Math.min(body.length(), at + 700));
                Matcher ft = Pattern.compile("failureThreshold:\\s*(\\d+)").matcher(block);
                Matcher ps = Pattern.compile("periodSeconds:\\s*(\\d+)").matcher(block);
                if (!ft.find() || !ps.find()) {
                    continue;
                }
                int budget = Integer.parseInt(ft.group(1)) * Integer.parseInt(ps.group(1));
                if (budget > worstBudget) {
                    worstBudget = budget;
                    worstFile = m.getFileName().toString();
                }
            }
        }

        assertThat(worstBudget).as("k8s 매니페스트에서 startupProbe 예산을 읽지 못했다").isPositive();
        assertThat(rolloutSeconds)
                .as("ops/28 의 ROLLOUT_TIMEOUT 기본값(%ds)이 %s 의 startupProbe 예산(%ds)보다 "
                        + "길지 않다 — 정상 기동이 타임아웃에 져서 배포가 조용히 롤백된다",
                        rolloutSeconds, worstFile, worstBudget)
                .isGreaterThan(worstBudget);
    }

    @Test
    @DisplayName("B-44: config-server 매니페스트가 주입하는 CONFIG_* 는 yml 의 플레이스홀더가 받아야 한다")
    void configServerEnvNamesMustMatchTheirPlaceholders() throws IOException {
        // config-server 의 설정값은 application-local.yml 에서 `${CONFIG_GIT_URI:기본값}`
        // 형태로 받는다. 매니페스트의 env 이름과 그 플레이스홀더 이름이 어긋나면 주입이
        // 통째로 무시되고 **기본값(REPLACE_ME)이 조용히 이긴다** — 파드는 정상으로 뜨고,
        // 클라이언트는 SPRING_CONFIG_IMPORT 가 optional: 이라 실패를 로그로만 남긴다.
        // 즉 어디에도 증상이 없다.
        //
        // 플레이스홀더 방식을 쓰는 이유는 yml 주석 참조(환경변수 이름 매핑이 하이픈을 지운다).
        // [JA] config-server の設定値は application-local.yml で `${CONFIG_GIT_URI:デフォルト値}` の形で受け取る。
        //      マニフェストの env 名とそのプレースホルダー名がずれると注入が丸ごと無視され、**デフォルト値(REPLACE_ME)が黙って勝つ** —
        //      ポッドは正常に起動し、クライアントは SPRING_CONFIG_IMPORT が optional: なので失敗をログに残すだけだ。つまりどこにも症状がない。
        //      プレースホルダー方式を使う理由は yml のコメント参照(環境変数名のマッピングがハイフンを消す)。
        Path manifest = repoRoot().resolve("k8s/32-config-server.yaml");
        Path yml = repoRoot().resolve("config-server/src/main/resources/application-local.yml");
        if (!Files.exists(yml)) {
            return;   // 모듈이 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] モジュールのないチェックアウトでは検査するものがない
        }
        assertThat(manifest).as("config-server 매니페스트").exists();

        String ymlBody = Files.readString(yml, StandardCharsets.UTF_8);

        // 주석 처리된 예시(`# - name: ...`)는 첫 글자가 '-' 가 아니라 걸리지 않는다.
        // [JA] コメントアウトされた例(`# - name: ...`)は先頭文字が '-' ではないので引っかからない。
        Matcher env = Pattern.compile("^\\s*-\\s*name:\\s*(CONFIG_[A-Z0-9_]+)\\s*$", Pattern.MULTILINE)
                .matcher(Files.readString(manifest, StandardCharsets.UTF_8));

        List<String> injected = new ArrayList<>();
        while (env.find()) {
            injected.add(env.group(1));
        }
        assertThat(injected)
                .as("매니페스트에서 CONFIG_* env 를 하나도 찾지 못했다 — 정규식이 형식과 어긋났을 수 있다")
                .isNotEmpty();

        List<String> unreceived = injected.stream()
                .filter(name -> !ymlBody.contains("${" + name))
                .sorted()
                .toList();

        assertThat(unreceived)
                .as("매니페스트가 주입하지만 application-local.yml 이 `${이름:...}` 으로 받지 않는 값 "
                        + "— 주입이 무시되고 기본값이 이긴다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-45: 게이트웨이 TimeLimiter 는 timeout-duration 을 명시해야 한다 (기본값 1초는 너무 짧다)")
    void gatewayTimeLimiterMustDeclareTimeoutDuration() throws IOException {
        // Resilience4j TimeLimiter 는 timeout-duration 을 적지 않으면 **1초**로 동작한다.
        // 그 1초는 JVM 서비스 호출에 턱없이 짧다 — Eureka 로 인스턴스를 고르고 TLS 를 맺고
        // JPA 쿼리까지 도는 시간이다.
        //
        // 실제 사고: /api/content/home 이 파드 직접 호출로는 0.3초에 200 인데 게이트웨이로는
        // 전부 503 이 났다. 게이트웨이 로그에만 원인이 남았다 —
        // "Did not observe any item or terminal signal within 1000ms in 'circuitBreaker'".
        //
        // 값을 지우거나 블록을 통째로 옮기면 **아무 오류 없이** 1초로 돌아간다. 그래서 검사한다.
        // [JA] Resilience4j の TimeLimiter は timeout-duration を書かないと**1 秒**で動く。その 1 秒は JVM サービス呼び出しにはあまりに短い —
        //      Eureka でインスタンスを選び、TLS を結び、JPA クエリまで回る時間だ。
        //      実際の事故: /api/content/home がポッド直接呼び出しでは 0.3 秒で 200 なのに、ゲートウェイ経由では全部 503 だった。
        //      原因はゲートウェイのログにだけ残っていた — "Did not observe any item or terminal signal within 1000ms in 'circuitBreaker'"。
        //      値を消したりブロックを丸ごと移したりすると**何のエラーもなく** 1 秒に戻る。だから検査する。
        Path yml = repoRoot().resolve("gateway-server/src/main/resources/application-local.yml");
        if (!Files.exists(yml)) {
            return;   // 모듈이 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] モジュールのないチェックアウトでは検査するものがない
        }

        String body = Files.readString(yml, StandardCharsets.UTF_8);

        // 주석(`# timeout-duration: ...`)은 세지 않는다 — 주석은 설정이 아니다.
        // [JA] コメント(`# timeout-duration: ...`)は数えない — コメントは設定ではない。
        Matcher declared = Pattern.compile("^\\s*timeout-duration:\\s*\\S+", Pattern.MULTILINE)
                .matcher(body);

        assertThat(declared.find())
                .as("gateway-server 의 resilience4j.timelimiter 에 timeout-duration 이 없다 "
                        + "— 적지 않으면 기본값 1초가 조용히 적용되고, 정상 응답까지 503 이 된다")
                .isTrue();
    }

    @Test
    @DisplayName("B-46: 배포 프로필에 DEBUG·TRACE 로그 레벨을 박아 두지 않는다")
    void deployedProfilesMustNotHardcodeDebugLogging() throws IOException {
        // 예전에는 12개 모듈 **전부** 이 블록이 DEBUG 였다 — 우리 패키지는 물론
        // org.hibernate.SQL 까지. 운영에서 모든 SQL 이 한 줄씩 찍혔다는 뜻이다.
        //
        // 비용은 두 군데서 드러났다:
        //   · 기동이 느려진다. catalog-service 가 뜨는 데 195초가 걸렸고, 단일 노드에서
        //     startupProbe 예산(300초)을 위협했다. 실제로 롤아웃이 멈췄다.
        //   · 정작 장애 때 원인 줄을 찾기 어렵다. DEBUG 로 덮여 있어서.
        //
        // 조사할 때는 환경변수로 올린다(LOG_LEVEL_APP / LOG_LEVEL_SQL / ...).
        // 기본값이 운영값이어야 하고, 그 반대가 아니다.
        // [JA] 以前は 12 モジュール**すべて**でこのブロックが DEBUG だった — 自分たちのパッケージはもちろん org.hibernate.SQL まで。
        //      運用ですべての SQL が 1 行ずつ出力されていたということだ。コストは 2 箇所で現れた:
        //        · 起動が遅くなる。catalog-service の起動に 195 秒かかり、単一ノードで startupProbe の予算(300 秒)を脅かした。実際にロールアウトが止まった。
        //        · 肝心の障害時に原因の行を探しにくい。DEBUG に埋もれて。
        //      調査するときは環境変数で上げる(LOG_LEVEL_APP / LOG_LEVEL_SQL / ...)。デフォルト値が運用値であるべきで、その逆ではない。
        Pattern hardcoded = Pattern.compile(
                "^[ \\t]*(?:org|com|io|net)\\.[A-Za-z0-9_.]*:[ \\t]*(?:DEBUG|debug|TRACE|trace)[ \\t]*$",
                Pattern.MULTILINE);

        // ⚠️ application-local.yml 만 보지 않는다. 프로파일이 하나 늘어나는 순간 이 가드가
        //    조용히 눈이 멀기 때문이다. resources 바로 아래의 application*.yml 을 전부 본다.
        // [JA] ⚠️ application-local.yml だけを見ない。プロファイルが一つ増えた瞬間このガードが黙って盲目になるからだ。
        //         resources 直下の application*.yml を全部見る。
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                Path resources = module.resolve("src/main/resources");
                if (!Files.isDirectory(resources)) {
                    continue;
                }
                try (Stream<Path> ymls = Files.list(resources)) {
                    for (Path yml : ymls.filter(f -> f.getFileName().toString().startsWith("application")
                            && f.getFileName().toString().endsWith(".yml")).sorted().toList()) {
                        Matcher m = hardcoded.matcher(Files.readString(yml, StandardCharsets.UTF_8));
                        while (m.find()) {
                            offenders.add(repoRoot().relativize(yml) + " : " + m.group().trim());
                        }
                    }
                }
            }
        }

        assertThat(offenders)
                .as("배포되는 프로필에 DEBUG/TRACE 가 박혀 있다 — `${LOG_LEVEL_...:info}` 로 바꾸고 "
                        + "조사할 때만 환경변수로 올릴 것")
                .isEmpty();
    }

    @Test
    @DisplayName("B-47: 따옴표 없는 heredoc 안의 백틱은 이스케이프해야 한다 — 안내문이 명령이 된다")
    void unquotedHeredocsMustEscapeBackticks() throws IOException {
        // ops/19 의 "다음 단계" 안내문은 $TAG 를 치환하려고 `cat <<EOF` 로(따옴표 없이) 열려
        // 있었다. 그 안의 한 줄이 이랬다:
        //
        //     ⚠️ ... `kubectl apply -f k8s/` 는 더 이상 쓸 수 없다.
        //
        // 따옴표 없는 heredoc 에서 백틱은 **명령 치환**이다. 그래서 이 안내문은 빌드할 때마다
        // 실제로 kubectl apply -f k8s/ 를 실행했다 — HPA 를 되살리고, 오버레이 없이 base
        // 매니페스트를 적용해 방금 한 배포를 1.0.0 으로 되돌렸다. 저널에 다섯 번 연속 fail 이
        // 찍힌 사고의 뿌리다. 그리고 그 명령의 stdout 이 안내문 한가운데 끼어 나와서, 로그를
        // 읽는 사람은 "누가 이걸 쳤지?" 하고 사람을 의심했다. (docs/39 §7.6)
        //
        // 안내문에 명령을 적을 일은 계속 있다. 그러니 규칙은 하나다: 따옴표 없는 heredoc
        // 안에서 백틱은 \` 로 쓴다. ops/22 는 이미 그렇게 하고 있었다.
        // [JA] ops/19 の「次のステップ」案内文は $TAG を置換するために `cat <<EOF` で(引用符なしで)開かれていた。その中の 1 行がこうだった:
        Pattern open = Pattern.compile("<<-?\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*$");
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> scripts = Files.list(repoRoot().resolve("ops"))) {
            for (Path script : scripts.filter(p -> p.toString().endsWith(".sh")).sorted().toList()) {
                List<String> lines = Files.readAllLines(script, StandardCharsets.UTF_8);
                String terminator = null;
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (terminator == null) {
                        // 따옴표로 연 heredoc(<<'EOF', <<"EOF")은 치환이 없으므로 대상이 아니다.
                        // [JA] 引用符で開いた heredoc(<<'EOF', <<"EOF")は置換がないので対象外。
                        Matcher m = open.matcher(line);
                        if (m.find() && !line.contains("<<'") && !line.contains("<<\"")
                                && !line.contains("<<-'") && !line.contains("<<-\"")) {
                            terminator = m.group(1);
                        }
                        continue;
                    }
                    if (line.strip().equals(terminator)) {
                        terminator = null;
                        continue;
                    }
                    // 이스케이프되지 않은 백틱 = 백슬래시가 앞에 없는 백틱
                    // [JA] エスケープされていないバッククォート = 前にバックスラッシュのないバッククォート
                    if (Pattern.compile("(?<!\\\\)`").matcher(line).find()) {
                        offenders.add(repoRoot().relativize(script) + ":" + (i + 1) + "  " + line.strip());
                    }
                }
            }
        }

        assertThat(offenders)
                .as("따옴표 없는 heredoc 안에 이스케이프되지 않은 백틱이 있다 — 그 안은 명령 치환이다. "
                        + "\\` 로 쓰거나 heredoc 을 <<'EOF' 로 열 것")
                .isEmpty();
    }

    @Test
    @DisplayName("B-48: 게이트웨이가 TLS 를 종단하면 스모크 대상도 https 여야 한다")
    void smokeTargetSchemeMustMatchGatewayTls() throws IOException {
        // gateway-server 는 스스로 TLS 를 종단한다(server.ssl.key-store, 포트 8000).
        // 그런데 ops/28 의 포트포워드 경로는 `http://localhost:18000` 을 스모크 대상으로
        // 삼고 있었다. 톰캣은 평문 요청에 400 "This combination of host and port requires
        // TLS" 를 돌려주므로 **스모크의 모든 항목이 실패**했다 — 무엇을 배포하든 게이트가
        // 통과할 수 없었고, 매번 자동 복귀가 돌았다. 저널에 ok 가 한 줄도 없던 이유다.
        //
        // 스킴이 어긋나도 오류 메시지는 "게이트웨이가 UP 이 아니다"로 나온다. 즉 증상이
        // 원인을 가린다. 그래서 검사한다.
        // [JA] gateway-server は自分で TLS を終端する(server.ssl.key-store, ポート 8000)。ところが ops/28 のポートフォワード経路は
        //      `http://localhost:18000` をスモークの対象にしていた。Tomcat は平文リクエストに 400 "This combination of host and port requires TLS" を返すので
        //      **スモークの全項目が失敗**した — 何をデプロイしてもゲートを通れず、毎回自動復帰が走った。ジャーナルに ok が 1 行もなかった理由だ。
        //      スキームがずれてもエラーメッセージは「ゲートウェイが UP ではない」と出る。つまり症状が原因を隠す。だから検査する。
        Path gatewayYml = repoRoot().resolve("gateway-server/src/main/resources/application-local.yml");
        Path deploy = repoRoot().resolve("ops/28-deploy.sh");
        if (!Files.exists(gatewayYml) || !Files.exists(deploy)) {
            return;   // 모듈이 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] モジュールのないチェックアウトでは検査するものがない
        }

        String gatewayBody = Files.readString(gatewayYml, StandardCharsets.UTF_8);
        boolean gatewayTerminatesTls = Pattern
                .compile("^\\s*key-store:\\s*\\S+", Pattern.MULTILINE)
                .matcher(gatewayBody).find();
        if (!gatewayTerminatesTls) {
            return;   // 평문 게이트웨이라면 http 대상이 맞다 ／ [JA] 平文のゲートウェイなら http の対象が正しい
        }

        // 주석은 제외한다 — 주석 안의 http:// 는 설명이지 설정이 아니다.
        // [JA] コメントは除外する — コメント内の http:// は説明であって設定ではない。
        List<String> offenders = Files.readAllLines(deploy, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.strip().startsWith("#"))
                .filter(line -> line.contains("SMOKE_TARGET=") && line.contains("http://"))
                .map(String::strip)
                .toList();

        assertThat(offenders)
                .as("게이트웨이가 TLS 를 종단하는데 스모크 대상이 http:// 다 — 모든 요청이 400 으로 "
                        + "튕기고 스모크 게이트가 영원히 실패한다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-49: 프론트가 부르는 경로는 게이트웨이 라우트에 걸려야 한다")
    void frontendPathsMustBeRoutableByGateway() throws IOException {
        // 실제 사고: 프론트는 `/user-service/api/sse` 를 부르는데 게이트웨이 술어는
        // `/user-service/sse` 였다. 어느 라우트에도 걸리지 않아 404 — 그리고 설령 걸렸어도
        // RewritePath 가 `/sse` 로 바꾸는데 컨트롤러는 `/api/sse` 라서 또 404 였다.
        //
        // 이런 어긋남은 **배포를 막지 않는다.** 증상이 "알림만 안 온다" 처럼 한 기능에만
        // 나타나고, 서버 로그에는 아무것도 남지 않는다(게이트웨이에서 끝나므로).
        // 그래서 사람이 그 화면을 열어 보기 전까지 아무도 모른다.
        // [JA] 実際の事故: フロントは `/user-service/api/sse` を呼ぶのに、ゲートウェイの述語は `/user-service/sse` だった。
        //      どのルートにもかからず 404 — たとえかかっても RewritePath が `/sse` に変えるのにコントローラーは `/api/sse` なので、また 404 だった。
        //      こうしたずれは**デプロイを止めない。** 症状が「通知だけ来ない」のように一機能にだけ現れ、サーバーログには何も残らない(ゲートウェイで終わるため)。
        //      だから人がその画面を開いてみるまで誰も気づかない。
        Path yml = repoRoot().resolve("gateway-server/src/main/resources/application-local.yml");
        Path frontend = repoRoot().resolve("frontend/src");
        if (!Files.exists(yml) || !Files.exists(frontend)) {
            return;   // 모듈이 없는 체크아웃에서는 검사할 것이 없다 ／ [JA] モジュールのないチェックアウトでは検査するものがない
        }

        // 게이트웨이 술어 수집. Path= 는 `\` 로 여러 줄에 걸쳐 쓰이므로 먼저 펼친다.
        // [JA] ゲートウェイ述語の収集。Path= は `\` で複数行にわたって書かれるので先に展開する。
        String body = Files.readString(yml, StandardCharsets.UTF_8)
                .replaceAll("\\\\\\s*\\n\\s*", " ");
        List<Pattern> routes = new ArrayList<>();
        Matcher route = Pattern.compile("^\\s*-\\s*Path=(.+)$", Pattern.MULTILINE).matcher(body);
        while (route.find()) {
            for (String raw : route.group(1).split(",")) {
                String pattern = raw.trim();
                if (pattern.startsWith("/")) {
                    routes.add(toRegex(pattern));
                }
            }
        }
        assertThat(routes).as("게이트웨이에서 Path= 술어를 하나도 찾지 못했다").isNotEmpty();

        // 프론트의 **정적** 경로만 본다. 경로 중간에 값이 끼어드는 것은 여기서 판정할 수 없다.
        //
        // ⚠️ 맨 앞의 `${API_BASE}` 같은 보간 하나는 허용해야 한다. 실제로 SSE 호출이
        //    `` `${API_BASE}/user-service/api/sse` `` 형태라, 이걸 제외하면 이 가드가 잡아야 할
        //    바로 그 버그를 놓친다(처음 작성했을 때 실제로 놓쳤다).
        // [JA] フロントの**静的**パスだけを見る。パスの途中に値が挟まるものはここでは判定できない。
        //      ⚠️ 先頭の `${API_BASE}` のような補間一つは許容しなければならない。実際に SSE 呼び出しが
        //         `` `${API_BASE}/user-service/api/sse` `` の形なので、これを除外するとこのガードが捕まえるべきまさにそのバグを見逃す(最初に書いたとき実際に見逃した)。
        Pattern literal = Pattern.compile(
                "[\"'`](?:\\$\\{[^}]*\\})?"
                        + "(/(?:(?:user|catalog|cart|order|pay|coupon|chat|notification|delivery)-service|saga-projection)"
                        + "/[A-Za-z0-9/_.\\-]*)[\"'`]");

        Map<String, String> unroutable = new TreeMap<>();
        try (Stream<Path> sources = Files.walk(frontend)) {
            for (Path source : sources.filter(Files::isRegularFile).toList()) {
                String name = source.getFileName().toString();
                if (!(name.endsWith(".js") || name.endsWith(".jsx")) || name.contains(".test.")) {
                    continue;
                }
                Matcher found = literal.matcher(Files.readString(source, StandardCharsets.UTF_8));
                while (found.find()) {
                    String path = found.group(1);
                    if (routes.stream().noneMatch(r -> r.matcher(path).matches())) {
                        unroutable.putIfAbsent(path, repoRoot().relativize(source).toString());
                    }
                }
            }
        }

        assertThat(unroutable)
                .as("프론트가 부르는데 게이트웨이가 라우팅하지 않는 경로 — 404 가 되고 서버 로그에는 "
                        + "아무것도 남지 않는다")
                .isEmpty();
    }

    @Test
    @DisplayName("B-50: 배포되는 프로파일이 바뀌면 위 가드들이 눈이 먼다 — 그 전제를 고정한다")
    void deployedProfileMustBeTheOneGuardsInspect() throws IOException {
        // B-45(게이트웨이 타임아웃) · B-48(스모크 스킴) · B-49(라우트)는 모두
        // `application-local.yml` 을 읽는다. 그게 **실제로 배포되는 프로파일**이라는 전제 위에
        // 서 있는데, 그 전제는 코드 어디에도 적혀 있지 않다.
        //
        // 누가 application-prod.yml 을 추가하거나 SPRING_PROFILES_ACTIVE 를 바꾸면 위 셋은
        // 여전히 초록불이면서 아무것도 지키지 않게 된다 — 가드가 있다는 사실이 오히려
        // 해롭다. 그래서 전제 자체를 검사한다.
        // [JA] B-45(ゲートウェイのタイムアウト)・B-48(スモークのスキーム)・B-49(ルート)はどれも `application-local.yml` を読む。
        //      それが**実際にデプロイされるプロファイル**だという前提に立っているが、その前提はコードのどこにも書かれていない。
        //      誰かが application-prod.yml を追加したり SPRING_PROFILES_ACTIVE を変えたりすると、上の 3 つは緑のままで何も守らなくなる —
        //      ガードがあるという事実がかえって有害だ。だから前提そのものを検査する。
        Path configmap = repoRoot().resolve("k8s/10-configmap.yaml");
        if (!Files.exists(configmap)) {
            return;
        }

        Matcher active = Pattern.compile("^\\s*SPRING_PROFILES_ACTIVE:\\s*\"?([A-Za-z0-9_,-]+)\"?",
                Pattern.MULTILINE).matcher(Files.readString(configmap, StandardCharsets.UTF_8));
        assertThat(active.find())
                .as("k8s/10-configmap.yaml 에서 SPRING_PROFILES_ACTIVE 를 찾지 못했다")
                .isTrue();

        assertThat(active.group(1))
                .as("배포 프로파일이 local 이 아니다 — B-45·B-48·B-49 가 읽는 application-local.yml 은 "
                        + "더 이상 배포되는 파일이 아니므로, 그 가드들의 대상 경로를 같이 옮겨야 한다")
                .isEqualTo("local");

        // 게이트웨이에 다른 프로파일 파일이 생겼다면 라우트가 그쪽에도 있을 수 있다.
        // [JA] ゲートウェイに別のプロファイルファイルができたなら、ルートがそちらにもあり得る。
        try (Stream<Path> ymls = Files.list(repoRoot().resolve("gateway-server/src/main/resources"))) {
            List<String> others = ymls.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("application-") && n.endsWith(".yml"))
                    .filter(n -> !n.equals("application-local.yml"))
                    .sorted()
                    .toList();
            assertThat(others)
                    .as("게이트웨이에 local 말고 다른 프로파일 파일이 생겼다 — 라우트·타임아웃이 "
                            + "그쪽에도 있을 수 있으니 B-45·B-48·B-49 가 함께 읽어야 한다")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("B-51: REACT_APP_* 는 매니페스트에 두면 안 된다 — 아무도 읽지 않는다")
    void reactBuildTimeVarsMustNotLiveInManifests() throws IOException {
        // CRA 는 `npm run build` 때 process.env.REACT_APP_* 를 **문자열 리터럴로 치환**해
        // 번들에 박는다. 프론트엔드 이미지는 nginx 가 정적 파일을 서빙할 뿐이라, 파드에
        // 환경변수를 넣어도 읽을 프로세스가 없다.
        //
        // 그래서 매니페스트에 있는 REACT_APP_* 는 **동작하지 않는 값**인데, 있으면 "채웠으니
        // 됐겠지" 하게 된다. 실제로 20-secret.example.yaml 에 REACT_APP_PAYPAL_CLIENT_ID 가
        // 있었고, 그걸 채워 배포한 뒤 결제 화면에서만 이렇게 터졌다:
        //
        //     SDK Validation error: 'Expected client-id to be passed'
        //
        // 값은 ops/19 에 넘긴다. 주석으로 설명하는 줄은 여기 걸리지 않는다(첫 글자가 #).
        // [JA] CRA は `npm run build` のときに process.env.REACT_APP_* を**文字列リテラルに置換**してバンドルに埋め込む。
        //      フロントエンドイメージは nginx が静的ファイルを配信するだけなので、ポッドに環境変数を入れても読むプロセスがない。
        //      そのためマニフェストにある REACT_APP_* は**動作しない値**なのに、あると「埋めたから大丈夫だろう」と思ってしまう。
        //      実際に 20-secret.example.yaml に REACT_APP_PAYPAL_CLIENT_ID があり、それを埋めてデプロイした後、決済画面でだけこう壊れた:
        //          SDK Validation error: 'Expected client-id to be passed'
        //      値は ops/19 に渡す。コメントで説明する行はここには引っかからない(先頭文字が #)。
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> manifests = Files.list(repoRoot().resolve("k8s"))) {
            for (Path manifest : manifests.filter(f -> f.toString().endsWith(".yaml")).sorted().toList()) {
                List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.strip().startsWith("#")) {
                        continue;
                    }
                    if (Pattern.compile("REACT_APP_[A-Z0-9_]+").matcher(line).find()) {
                        offenders.add(repoRoot().relativize(manifest) + ":" + (i + 1) + "  " + line.strip());
                    }
                }
            }
        }

        assertThat(offenders)
                .as("매니페스트에 REACT_APP_* 가 있다 — 빌드 시점 값이라 런타임에는 아무도 읽지 않는다. "
                        + "ops/19-build-images.sh 에 넘길 것")
                .isEmpty();
    }

    @Test
    @DisplayName("B-52: 액세스 토큰을 로그에 찍으면 안 된다 — 로그를 읽는 사람이 곧 그 사용자가 된다")
    void bearerTokensMustNeverBeLogged() throws IOException {
        // NotificationController 에 이런 두 줄이 있었다:
        //
        //     log.info("Request Authorization Header: {}", accessToken);
        //     log.info("토큰에서 추출한 Session ID: {}", sessionId);   // 실은 토큰 전문이었다
        //
        // 둘 다 **유효한 액세스 토큰을 평문으로** 남긴다. 로그를 읽을 수 있는 사람은 누구나
        // 만료 전까지 그 사용자를 사칭할 수 있다. 게다가 SSE 는 접속마다 찍히고 토큰 갱신마다
        // 다시 찍히므로(TokenRefresher 가 만료 10초 전에 갱신한다) 금방 쌓인다. 로그 수집기로
        // 나가면 회수할 방법도 없다.
        //
        // 두 번째 줄은 이름까지 틀려서 더 위험했다 — "Session ID" 라고 적혀 있으니 리뷰에서
        // 아무도 토큰이라고 생각하지 않는다. 그래서 **이름이 아니라 값의 출처**로 막는다.
        //
        // 규칙: **자격증명이 담기는 이름**이 로그 인자로 넘어가면 실패다. 포맷 문자열에
        // 무엇이라 적혀 있는지는 보지 않는다 — 위 두 번째 줄이 보여 주듯 설명은 틀릴 수
        // 있고, 값의 출처는 틀리지 않는다.
        //
        // 안전한 형태는 통과시킨다:
        //   · `authorizationHeader != null ? "present" : "absent"` — 리터럴만 나간다
        //   · 주석 안의 예시 — 실행되지 않는다(이 주석 자체가 그렇다)
        // [JA] NotificationController にこんな 2 行があった:
        //          log.info("Request Authorization Header: {}", accessToken);
        Pattern logCall = Pattern.compile(
                "log\\.(?:trace|debug|info|warn|error)\\s*\\(([^;]*)\\)\\s*;", Pattern.DOTALL);
        Pattern credentialArg = Pattern.compile(
                "(?<![A-Za-z0-9_])(accessToken|refreshToken|authorizationHeader|authorization"
                        + "|authHeader|bearerToken|rawToken|jwtToken)(?![A-Za-z0-9_])");

        List<String> offenders = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(repoRoot())) {
            for (Path p : paths.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().contains("/src/main/java/"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/"))
                    .sorted()
                    .toList()) {
                String src = stripComments(Files.readString(p, StandardCharsets.UTF_8));
                Matcher call = logCall.matcher(src);
                while (call.find()) {
                    // ① 문자열 리터럴을 지운다 — 포맷 문자열은 검사 대상이 아니다.
                    // [JA] ① 文字列リテラルを消す — フォーマット文字列は検査対象ではない。
                    String args = call.group(1).replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "\"\"");
                    // ② 양쪽 가지가 리터럴인 null 검사 삼항식은 값이 새지 않는다. 지운다.
                    // [JA] ② 両方の枝がリテラルである null チェックの三項式は値が漏れない。消す。
                    args = args.replaceAll(
                            "[A-Za-z0-9_.]+\\s*[!=]=\\s*null\\s*\\?\\s*\"\"\\s*:\\s*\"\"", "\"\"");

                    if (credentialArg.matcher(args).find()) {
                        offenders.add(repoRoot().relativize(p) + ": " + oneLine(call.group()));
                    }
                }
            }
        }

        assertThat(offenders)
                .as("액세스 토큰(또는 Authorization 헤더 값)이 로그로 나간다 — 그 로그를 읽는 사람은 "
                        + "만료 전까지 해당 사용자로 행세할 수 있다. 찍어야 한다면 사용자 식별자나 "
                        + "세션 id 처럼 **재사용할 수 없는 값**을 찍을 것")
                .isEmpty();
    }

    @Test
    @DisplayName("B-53: 신원 헤더 제거를 default-filters 에 두면 안 된다 — JwtAuthorization 뒤에 실행된다")
    void identityHeaderScrubMustNotLiveInDefaultFilters() throws IOException {
        // 이 가드가 존재하는 이유는 **순서에 대한 잘못된 믿음** 하나다.
        //
        // default-filters 에 이렇게 적혀 있었다:
        //
        //     - RemoveRequestHeader=User-Id
        //     - RemoveRequestHeader=User-Email
        //     - RemoveRequestHeader=User-Role
        //
        // 옆 주석은 "default-filters 는 라우트 필터보다 먼저 실행되므로, 여기서 지운 뒤
        // JwtAuthorization 이 검증된 값을 다시 넣는 순서가 된다" 고 단언했다. 반대였다.
        // spring-cloud-gateway-server 4.2 의 RouteDefinitionRouteLocator 를 보면:
        //
        //   · loadGatewayFilters 는 각 필터를 **그 목록 안에서의 인덱스+1** 로 감싼다
        //     — new OrderedGatewayFilter(filter, i + 1)
        //   · getFilters 는 default-filters 를 먼저 담고(order 1,2,3,4,5),
        //     **라우트 필터를 다시 1부터** 담은 뒤 AnnotationAwareOrderComparator 로 정렬한다
        //
        // 그래서 JwtAuthorization(라우트 1번 → order 1)이 User-Id 를 넣은 직후
        // RemoveRequestHeader=User-Id(기본 2번 → order 2)가 그것을 지웠다.
        //
        // 이건 조용한 전면 장애였다. 검증된 신원이 하위 서비스에 **하나도** 도달하지 않아
        // JwtAuthorization 이 붙은 모든 라우트가 401 을 받았다. 그런데 게이트웨이 로그에는
        // 필터가 정상 호출된 것으로 찍히고, 라우트도 올바르게 매칭된 것으로 찍힌다 —
        // 어디를 봐도 정상으로 보인다. 관리자 화면에서는 배너 호출 하나가 401 을 두 번 받아
        // 앱 전체가 로그아웃됐고, 증상은 "관리자 페이지가 로그인 화면으로 튕긴다" 였다.
        //
        // 지우는 일 자체는 필요하다(외부에서 User-Role: ROLE_ADMIN 을 보내면 권한 상승이다).
        // 다만 **전역 필터**로 해야 한다 — GlobalFilter 는 자기 order 를 그대로 쓰므로
        // HIGHEST_PRECEDENCE 면 라우트 필터(order 1부터)보다 반드시 앞이고, 필터 개수나
        // 나열 순서에 기대지 않는다.
        // [JA] このガードが存在する理由は**順序に関する誤った思い込み**一つだ。
        //      default-filters にこう書かれていた: RemoveRequestHeader=User-Id / User-Email / User-Role。
        //      横のコメントは「default-filters はルートフィルターより先に実行されるので、ここで消した後 JwtAuthorization が検証済みの値を入れ直す順序になる」と断言していた。逆だった。
        //      spring-cloud-gateway-server 4.2 の RouteDefinitionRouteLocator を見ると:
        //        · loadGatewayFilters は各フィルターを**そのリスト内のインデックス+1**で包む — new OrderedGatewayFilter(filter, i + 1)
        //        · getFilters は default-filters を先に入れ(order 1,2,3,4,5)、**ルートフィルターを再び 1 から**入れた後 AnnotationAwareOrderComparator で並べ替える
        //      そのため JwtAuthorization(ルート 1 番 → order 1)が User-Id を入れた直後に、RemoveRequestHeader=User-Id(デフォルト 2 番 → order 2)がそれを消していた。
        //      これは静かな全面障害だった。検証済みの身元が下位サービスに**一つも**届かず、JwtAuthorization の付いた全ルートが 401 を受けた。
        //      なのにゲートウェイのログにはフィルターが正常に呼ばれ、ルートも正しくマッチしたと記録される — どこを見ても正常に見える。
        //      管理画面ではバナー呼び出し一つが 401 を 2 回受けてアプリ全体がログアウトし、症状は「管理ページがログイン画面に弾かれる」だった。
        //      消すこと自体は必要だ(外部から User-Role: ROLE_ADMIN を送れば権限昇格になる)。ただし**グローバルフィルター**でやるべきだ —
        //      GlobalFilter は自分の order をそのまま使うので、HIGHEST_PRECEDENCE ならルートフィルター(order 1 から)より必ず前になり、フィルターの数や並び順に依存しない。
        Path gatewayYaml = repoRoot()
                .resolve("gateway-server/src/main/resources/application-local.yml");
        List<String> lines = Files.readAllLines(gatewayYaml, StandardCharsets.UTF_8);

        List<String> offenders = new ArrayList<>();
        boolean inDefaultFilters = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String stripped = line.strip();
            if (stripped.startsWith("#")) {
                continue;
            }
            if (stripped.startsWith("default-filters:")) {
                inDefaultFilters = true;
                continue;
            }
            // 목록을 벗어나면(주석이 아닌, '-' 로 시작하지 않는 줄) 구간 종료.
            // [JA] リストを抜けたら(コメントでなく '-' で始まらない行)区間終了。
            if (inDefaultFilters && !stripped.isEmpty() && !stripped.startsWith("-")) {
                inDefaultFilters = false;
            }
            if (inDefaultFilters
                    && Pattern.compile("RemoveRequestHeader\\s*=\\s*User-(Id|Email|Role)")
                            .matcher(stripped).find()) {
                offenders.add((i + 1) + ": " + stripped);
            }
        }

        assertThat(offenders)
                .as("default-filters 의 RemoveRequestHeader=User-* 는 JwtAuthorization **뒤에** "
                        + "실행되어 방금 검증된 신원을 지운다 — 하위 서비스가 전부 401 을 받는다. "
                        + "IdentityHeaderScrubFilter(GlobalFilter, HIGHEST_PRECEDENCE)가 대신 한다")
                .isEmpty();

        // 지우는 일이 **사라지는** 것도 막아야 한다. 위 줄만 지우고 전역 필터를 안 두면
        // 헤더 한 줄로 관리자를 사칭할 수 있게 된다 — 가드가 오히려 구멍을 만드는 셈이다.
        // [JA] 消す処理が**なくなる**ことも防がなければならない。上の行だけ消してグローバルフィルターを置かないと、
        //      ヘッダー 1 行で管理者になりすませるようになる — ガードがかえって穴を作ることになる。
        Path scrubber = repoRoot().resolve(
                "gateway-server/src/main/java/com/project/gatewayserver/filter/IdentityHeaderScrubFilter.java");
        assertThat(scrubber)
                .as("신원 헤더를 지우는 전역 필터가 없다 — 외부에서 User-Role: ROLE_ADMIN 을 "
                        + "보내면 하위 서비스가 그대로 믿는다(권한 상승)")
                .exists();

        String scrubberSrc = Files.readString(scrubber, StandardCharsets.UTF_8);
        assertThat(scrubberSrc)
                .as("전역 필터가 HIGHEST_PRECEDENCE 가 아니면 라우트 필터(order 1부터)보다 "
                        + "뒤로 갈 수 있고, 그러면 같은 사고가 그대로 재현된다")
                .contains("Ordered.HIGHEST_PRECEDENCE");
        for (String header : List.of("User-Id", "User-Email", "User-Role")) {
            assertThat(scrubberSrc)
                    .as("전역 필터가 " + header + " 를 지우지 않는다")
                    .contains(header);
        }
    }

    @Test
    @DisplayName("B-54: 되돌리기를 깨뜨리는 마이그레이션은 그렇다고 적어야 한다")
    void destructiveMigrationsMustDeclareThemselves() throws IOException {
        // `ops/28 --rollback` 은 **이미지만** 되돌린다. 스키마는 앞으로 간 채로 남는다.
        //
        // 그래서 어떤 배포가 컬럼을 지우거나 이름을 바꾸면, 되돌린 옛 이미지는 Hibernate
        // 의 `ddl-auto: validate` 에서 기동하지 못한다 — "Schema-validation: missing
        // column". **안전망이 있다고 믿는 순간에 없는 것이다.** 이 저장소는 그 부류의
        // 사고를 이미 겪었다(스모크 게이트가 http/https 때문에 영원히 실패해 모든 배포가
        // 자동 복귀하던 일, docs/39 §7).
        //
        // 그렇다고 지우는 것을 금지할 수는 없다. expand-contract 에서는 결국 지운다 —
        // 다만 **코드가 그것을 더 이상 안 읽는 버전이 배포되고 안정된 다음 릴리스**에.
        // 정적 검사는 릴리스를 모르므로 금지 대신 **선언**을 요구한다: 파일에
        //
        //     -- ROLLBACK-UNSAFE: <이유와 대비책>
        //
        // 한 줄을 적게 한다. 그러면 작성자가 한 번 멈춰 생각하게 되고, 나중에 되돌리기가
        // 막혔을 때 grep 한 번으로 원인을 찾을 수 있다.
        // ⚠️ **이미 적용된 마이그레이션 파일은 고칠 수 없다.** Flyway 는 파일 내용으로
        //    체크섬을 계산하므로 주석 한 줄만 더해도 다음 기동에서
        //    "Migration checksum mismatch" 로 그 서비스가 뜨지 못한다. 그래서 이 가드를
        //    쓰면서 기존 위반 넷에 설명을 달려다 그대로 장애를 만들 뻔했다.
        //
        //    그 넷은 **아웃박스 파티셔닝 전환**(V1)이고 이미 운영에 적용돼 있다. 파일을
        //    건드릴 수 없으므로 여기 예외로 적는다 — 예외의 이유는 아래 주석이 기록이다.
        //    새 마이그레이션은 파일에 표시를 달면 되므로 이 목록이 늘어날 일은 없어야 한다.
        // [JA] `ops/28 --rollback` は**イメージだけ**を戻す。スキーマは進んだまま残る。
        //      そのため、あるデプロイがカラムを消したり名前を変えたりすると、戻した旧イメージは Hibernate の `ddl-auto: validate` で起動できない —
        //      "Schema-validation: missing column"。**安全網があると信じた瞬間にそれがない。**このリポジトリはその種の事故をすでに経験した
        //      (スモークゲートが http/https のせいで永遠に失敗し、すべてのデプロイが自動復帰していた件、docs/39 §7)。
        //      かといって削除を禁止はできない。expand-contract では最終的に消す — ただし**コードがそれをもう読まないバージョンがデプロイされ安定した次のリリース**で。
        //      静的検査はリリースを知らないので、禁止の代わりに**宣言**を求める: ファイルに -- ROLLBACK-UNSAFE: <理由と備え> の 1 行を書かせる。
        //      そうすれば作成者が一度立ち止まって考え、後で戻しが詰まったときに grep 一回で原因を見つけられる。
        //      ⚠️ **すでに適用されたマイグレーションファイルは直せない。** Flyway はファイル内容でチェックサムを計算するので、コメント 1 行を足すだけで
        //         次の起動時に "Migration checksum mismatch" でそのサービスが起動できない。このガードを書きながら既存の違反 4 件に説明を付けようとして、危うくそのまま障害を作るところだった。
        //         その 4 件は**アウトボックスのパーティショニング移行**(V1)で、すでに運用に適用されている。ファイルに触れられないのでここに例外として書く —
        //         例外の理由は下のコメントが記録だ。新しいマイグレーションはファイルに印を付ければよいので、このリストが増えることはないはずだ。
        Set<String> alreadyApplied = Set.of(
                // 평범한 테이블을 파티션 테이블로 바꾼다(기존 테이블 → _legacy, 새 파티션
                // 테이블이 그 이름을 물려받는다). 이름은 그대로라 옛 이미지의 validate 는
                // 통과하지만, 되돌려도 **데이터 배치**는 합쳐지지 않는다. 아웃박스는 발행이
                // 끝나면 버려도 되는 데이터라 이미지만 되돌리면 충분하다.
                // [JA] 普通のテーブルをパーティションテーブルに変える(既存テーブル → _legacy、新しいパーティションテーブルがその名前を受け継ぐ)。
                //      名前はそのままなので旧イメージの validate は通るが、戻しても**データの配置**は統合されない。アウトボックスは発行が終われば捨ててよいデータなので、イメージだけ戻せば十分だ。
                "user-service/src/main/resources/db/migration/V1__partition_outbox_event.sql",
                "cart-service/src/main/resources/db/migration/V1__partition_outbox_event.sql",
                "order-service/src/main/resources/db/migration/V1__partition_payment_outbox_event.sql",
                "pay-service/src/main/resources/db/migration/V1__partition_order_outbox_event.sql");

        // `ALTER COLUMN … TYPE` 도 든다(order-service V7 에서 배웠다): integer → numeric 으로
        // 바꾸면 옛 이미지의 int 필드가 validate 에서 "wrong column type" 으로 죽는다.
        // 컬럼은 그대로 있는데 되돌리기가 막히는 경우라 눈에 덜 띈다.
        // [JA] `ALTER COLUMN … TYPE` も入る(order-service V7 で学んだ): integer → numeric に変えると、旧イメージの int フィールドが validate で "wrong column type" で死ぬ。
        //      カラムはそのままなのに戻しが詰まるケースなので目立ちにくい。
        Pattern destructive = Pattern.compile(
                "(?i)^\\s*(alter\\s+table\\s+\\S+\\s+(drop\\s+column|drop\\s+constraint|rename)"
                        + "|drop\\s+(table|schema)\\b"
                        + "|alter\\s+table\\s+\\S+\\s+alter\\s+column\\s+\\S+\\s+(set\\s+not\\s+null|type\\b))");

        List<String> offenders = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(repoRoot())) {
            for (Path sql : paths.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".sql"))
                    .filter(f -> f.toString().contains("/db/migration/"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/"))
                    .sorted()
                    .toList()) {
                if (alreadyApplied.contains(repoRoot().relativize(sql).toString())) {
                    continue;
                }
                String body = Files.readString(sql, StandardCharsets.UTF_8);
                if (body.contains("ROLLBACK-UNSAFE")) {
                    continue;   // 선언했다 — 통과 ／ [JA] 宣言した — 通過
                }
                List<String> lines = body.lines().toList();
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    // SQL 주석은 검사하지 않는다. 마이그레이션 파일은 설명이 길고, 그 안에
                    // "나중에 DROP TABLE ... 로 정리" 같은 안내가 흔하다.
                    // [JA] SQL コメントは検査しない。マイグレーションファイルは説明が長く、その中に「後で DROP TABLE ... で整理」のような案内がよくある。
                    if (line.strip().startsWith("--")) {
                        continue;
                    }
                    // varchar 를 넓히기만 하는 것은 옛 이미지의 validate 가 통과한다(길이는 보지 않는다) — 되돌리기를 막을 이유가 없다.
                    // 다만 넓히기인지는 정적으로 알 수 없으니 파일에 `-- ROLLBACK-SAFE: <이유>` 로 선언하게 한다(user V14).
                    // [JA] varchar を広げるだけなら旧イメージの validate は通る(長さは見ない) — 戻しを止める理由がない。
                    //      ただし広げるだけかどうかは静的には分からないので、ファイルに `-- ROLLBACK-SAFE: <理由>` で宣言させる(user V14)。
                    if (body.contains("ROLLBACK-SAFE:")
                            && line.matches("(?i)^\\s*alter\\s+table\\s+\\S+\\s+alter\\s+column\\s+\\S+\\s+type\\s+varchar\\s*\\(\\d+\\)\\s*;?\\s*$")) {
                        continue;
                    }
                    if (destructive.matcher(line).find()) {
                        offenders.add(repoRoot().relativize(sql) + ":" + (i + 1) + "  " + line.strip());
                        break;
                    }
                }
            }
        }

        assertThat(offenders)
                .as("되돌리기를 깨뜨릴 수 있는 문장이다. 이 배포를 되돌리면 옛 이미지가 "
                        + "Hibernate validate 에서 기동 실패한다. 꼭 필요하면 파일에 "
                        + "`-- ROLLBACK-UNSAFE: <이유와 대비책>` 한 줄을 적을 것 "
                        + "(ops/32-db-migration.sh 의 expand-contract 설명 참조)")
                .isEmpty();
    }

    @Test
    @DisplayName("B-75: 운영 배포 워크플로는 수동 실행(workflow_dispatch)으로만 시작된다 — 실행이 곧 승인")
    void deployWorkflowIsManualOnly() throws IOException {
        // 🐛 deploy-oci.yml 은 파이프라인이 초록이 되면(workflow_run) 자동으로 돌고, Environment `production` 의 Required
        //    reviewers 가 승인 게이트라고 적혀 있었다. 그러나 비공개 저장소는 Free · Pro · Team 요금제에서 Required reviewers 를
        //    쓸 수 없다 — `production` 은 첫 실행이 만든 빈 Environment 였고, 러너가 온라인이었다면 사전 점검 · 백업 없이
        //    되돌릴 수 없는 마이그레이션이 나갈 뻔했다(2026-10-05). 그래서 트리거를 수동 실행 하나로 묶는다.
        // [JA] 🐛 deploy-oci.yml はパイプラインが緑になると(workflow_run)自動で動き、Environment `production` の Required reviewers が
        //      承認ゲートだと書かれていた。しかし非公開リポジトリは Free · Pro · Team プランで Required reviewers を使えない — `production` は
        //      初回実行が作った空の Environment で、ランナーがオンラインだったら事前点検 · バックアップなしで元に戻せないマイグレーションが
        //      出ていくところだった(2026-10-05)。だからトリガーを手動実行一つに絞る。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        // [JA] 非公開リポジトリでは承認ゲートが無いため、デプロイは手動実行だけで始まるようにする。
        String wf = Files.readString(repoRoot().resolve(".github/workflows/deploy-oci.yml"), StandardCharsets.UTF_8);

        // 최상위 `on:` 블록의 트리거 이름(두 칸 들여쓴 키)만 모은다
        // [JA] トップレベル `on:` ブロックのトリガー名(2 スペースインデントのキー)だけを集める
        Set<String> triggers = new java.util.LinkedHashSet<>();
        boolean inOn = false;
        for (String line : wf.lines().toList()) {
            if (line.matches("^on:\\s*(#.*)?$")) {
                inOn = true;
                continue;
            }
            if (inOn && line.matches("^\\S.*")) {
                break;   // 다음 최상위 키 ／ [JA] 次のトップレベルキー
            }
            Matcher key = Pattern.compile("^  ([A-Za-z_]+):").matcher(line);
            if (inOn && key.find()) {
                triggers.add(key.group(1));
            }
        }

        assertThat(triggers)
                .as("deploy-oci.yml 의 트리거는 workflow_dispatch 하나여야 한다 — 자동 트리거(workflow_run · push · schedule …)를 "
                        + "더하면 비공개 저장소에서는 승인 없이 운영에 배포된다(docs/36 §6)")
                .containsExactly("workflow_dispatch");
    }

    /**
     * B-96: 경보는 Discord 로 — 수신은 {@code discord_configs} 이고 주소는 파일({@code webhook_url_file})에서, Alertmanager 는 0.28 이상.
     *
     * <p>2026-10-20 운영: 비밀 파일이 한 번도 만들어지지 않아(9-24 부터 Docker 가 만든 빈 디렉터리) 경보가 0건 전달됐다. 게다가 수신이
     * {@code webhook_configs}(Alertmanager 고유 JSON)라 ops/17 의 예시대로 Slack · Discord 주소를 넣어도 형식으로 거절됐을 것이다.
     * 0.27 의 {@code discord_configs} 는 주소를 설정에 직접 적는 것만 받는다(비밀이 커밋된다) — 파일 읽기는 0.28 부터(amtool 로 확인).
     * ops/17 의 도달 시험은 discord 전달 지표를 본다. 로컬에서 0.28.1 + 가짜 Discord 로 ops/17 MODE=test 가 9/9 · embed 수신.
     *
     * <p>[JA] B-96: アラートは Discord へ — 受信は {@code discord_configs} で、URL はファイル({@code webhook_url_file})から。Alertmanager は 0.28 以上。
     *
     * <p>[JA] 2026-10-20 本番: 秘密ファイルが一度も作られず(9-24 から Docker が作った空ディレクトリ)アラートが 0 件配送だった。しかも受信が
     * {@code webhook_configs}(Alertmanager 固有の JSON)なので、ops/17 の例どおり Slack · Discord の URL を入れても形式で拒否されていたはずだ。
     * 0.27 の {@code discord_configs} は URL を設定に直接書くことしか受け付けない(秘密がコミットされる)— ファイル読み取りは 0.28 から(amtool で確認)。
     * ops/17 の到達試験は discord 配送の指標を見る。ローカルで 0.28.1 + 偽 Discord で ops/17 MODE=test が 9/9 · embed 受信。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     *
     * <p>[JA] アラートは Discord へ — discord_configs でファイルから URL を読む。0.27 は直書きのみ、ファイルは 0.28 から。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-96: Alertmanager 수신은 discord_configs + webhook_url_file(비밀은 파일) · 0.28 이상 · ops/17 은 discord 전달을 잰다")
    void alertsGoToDiscordWithUrlFromFile() throws IOException {
        Map<String, Object> am = new org.yaml.snakeyaml.Yaml().load(Files.readString(
                repoRoot().resolve("observability/alertmanager.yml"), StandardCharsets.UTF_8));
        List<Map<String, Object>> receivers = (List<Map<String, Object>>) am.get("receivers");
        assertThat(receivers).extracting(r -> r.get("name")).contains("critical", "warning");
        for (Map<String, Object> r : receivers) {
            assertThat(r).as(r.get("name") + " — Alertmanager 고유 JSON 은 Discord 가 거절한다").containsOnlyKeys("name", "discord_configs");
            for (Map<String, Object> c : (List<Map<String, Object>>) r.get("discord_configs")) {
                assertThat(c).as("주소를 설정에 직접 적지 않는다(비밀이 커밋된다)").doesNotContainKey("webhook_url");
                assertThat((String) c.get("webhook_url_file")).startsWith("/etc/alertmanager/secrets/webhook-url-");
            }
        }
        // critical 은 경보 이름으로만 묶는다 — 서비스마다 따로면 배포 · 노드 장애 때 같은 순간 수 통이 Discord 429 로 버려진다(2026-12-05)
        Map<String, Object> route = (Map<String, Object>) am.get("route");
        Map<String, Object> critical = ((List<Map<String, Object>>) route.get("routes")).stream()
                .filter(r -> "critical".equals(r.get("receiver"))).findFirst().orElseThrow();
        assertThat((List<String>) critical.get("group_by")).as("critical 은 경보 이름으로만 묶는다(Discord 429)").containsExactly("alertname");
        Matcher image = Pattern.compile("image: prom/alertmanager:v0\\.(\\d+)\\.").matcher(
                Files.readString(repoRoot().resolve("docker-compose-observability.yml"), StandardCharsets.UTF_8));
        assertThat(image.find()).isTrue();
        assertThat(Integer.parseInt(image.group(1))).as("discord_configs 의 webhook_url_file 은 0.28 부터").isGreaterThanOrEqualTo(28);
        String ops17 = Files.readString(repoRoot().resolve("ops/17-configure-alert-receivers.sh"), StandardCharsets.UTF_8);
        assertThat(ops17).contains("integration=\"discord\"").doesNotContain("integration=\"webhook\"")
                .as("주소를 화면에 찍지 않는다 — 길이 · 앞부분만").doesNotContain("形式ではありません: $url");
        // 🐛 2026-10-20 운영: 주소 파일 전에 쌓인 실패 4건 때문에, Discord 에 시험 경보가 왔는데도 "전달 실패" 로 판정했다 — 시험 전 값과의 차이로
        // [JA] 🐛 2026-10-20 運用: アドレスファイル以前に溜まった失敗 4 件のせいで、Discord に試験アラートが届いたのに「配信失敗」と判定した — 試験前の値との差で
        assertThat(ops17).as("도달 시험은 시험 전 누적값을 기준으로 차이만 본다").contains("read -r base_total base_failed")
                .contains("failed=$((now_failed - base_failed))")
                .as("시험 경보는 회차마다 새 그룹 — 같은 이름표면 repeat_interval 안이라 보내지 않는다").contains("\"service\": \"ops-17-$run_id\"");
        // 전달 실패가 보이는 곳 — Prometheus 가 Alertmanager 를 긁고, 최근 실패에 경보(같은 길이라 ops/05 · Grafana 에서 본다)
        // [JA] 配信失敗が見える場所 — Prometheus が Alertmanager をスクレイプし、直近の失敗にアラート(同じ経路なので ops/05 · Grafana で見る)
        for (String cfg : List.of("observability/prometheus.yml", "observability/prometheus.oci.yml")) {
            assertThat(Files.readString(repoRoot().resolve(cfg), StandardCharsets.UTF_8)).as(cfg).contains("targets: [\"alertmanager:9093\"]");
        }
        assertThat(Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8))
                .contains("alert: AlertDeliveryFailing").contains("increase(alertmanager_notifications_failed_total[15m])");
    }

    /**
     * B-95: 운영의 서비스 지표 — 클러스터 안 에이전트가 긁어 노드의 Prometheus 로 remote write 한다(docs/63 §5 "서비스 지표").
     *
     * <p>2026-10-20 운영: 노드의 Prometheus 가 개발 PC 설정(host.docker.internal:80xx)이라 지난 7일 서비스 지표가 0 이었다 — JVM · 커넥션
     * 풀 · HTTP 지표와 그 경보가 비어 있었고 ServiceDown 만 울렸다. 지키는 것: external 오버레이(운영 local · oci 가 상속)에 에이전트가 있다 ·
     * 지표를 내는 서비스(빌드에 micrometer-registry-prometheus)를 정확히 긁는다 · TLS 를 검증한다(CA 만 마운트) · 보낼 곳은 initContainer 가
     * 노드 IP 로 채운다 · 노드 쪽 덧씌우기가 수신을 켜고 기본 인자를 모두 다시 적는다 · 운영 설정은 개발 PC 타깃만 뺐다 · 지표가 통째로
     * 없으면 경보(ServiceMetricsMissing — 그때 ServiceDown 은 울릴 수 없다). 로컬에서 같은 v2.53.0 으로 렌더 · promtool · 에이전트 →
     * 수신(up=1, absent 해소)을 확인했다.
     *
     * <p>[JA] B-95: 本番のサービス指標 — クラスター内のエージェントが収集してノードの Prometheus へ remote write する(docs/63 §5「サービス指標」)。
     *
     * <p>[JA] 2026-10-20 本番: ノードの Prometheus が開発 PC 設定(host.docker.internal:80xx)で、過去 7 日サービス指標が 0 だった — JVM · 接続
     * プール · HTTP 指標とそのアラートが空で、ServiceDown だけが鳴った。守るもの: external オーバーレイ(本番 local · oci が継承)にエージェントがある ·
     * 指標を出すサービス(ビルドに micrometer-registry-prometheus)を正確に収集する · TLS を検証する(CA だけマウント)· 送り先は initContainer が
     * ノード IP で埋める · ノード側の上書きが受信を有効にし既定の引数をすべて書き直す · 本番設定は開発 PC のターゲットだけ外した · 指標が丸ごと
     * なければアラート(ServiceMetricsMissing — そのとき ServiceDown は鳴れない)。ローカルで同じ v2.53.0 でレンダー · promtool · エージェント →
     * 受信(up=1、absent 解消)を確認した。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     *
     * <p>[JA] 本番のサービス指標 — クラスタ内のエージェントが集めてノードの Prometheus へ remote write する。以前は 7 日間 0 だった。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-95: 운영 서비스 지표 — external 의 에이전트가 지표 내는 서비스를 TLS 검증으로 긁어 노드 IP:9090 으로, 노드는 수신을 켠다")
    void productionServiceMetricsFlowThroughInClusterAgent() throws IOException {
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> kustomization = yaml.load(Files.readString(
                repoRoot().resolve("k8s-overlays/external/kustomization.yaml"), StandardCharsets.UTF_8));
        assertThat((List<String>) kustomization.get("resources")).as("운영(local · oci)이 상속하는 external 에 에이전트가 있다")
                .contains("metrics-agent.yaml");

        String agentFile = Files.readString(repoRoot().resolve("k8s-overlays/external/metrics-agent.yaml"), StandardCharsets.UTF_8);
        Map<String, Map<String, Object>> docs = new TreeMap<>();
        for (Object o : yaml.loadAll(agentFile)) {
            Map<String, Object> d = (Map<String, Object>) o;
            docs.put(d.get("kind") + "/" + ((Map<String, Object>) d.get("metadata")).get("name"), d);
        }
        assertThat(docs).containsKeys("Role/metrics-agent", "RoleBinding/metrics-agent", "Deployment/metrics-agent")
                .doesNotContainKey("ClusterRole/metrics-agent");
        String template = (String) ((Map<String, Object>) docs.get("ConfigMap/metrics-agent-config").get("data")).get("prometheus.yml.tmpl");
        Map<String, Object> prom = yaml.load(template);
        Map<String, Object> job = ((List<Map<String, Object>>) prom.get("scrape_configs")).get(0);
        assertThat(job).containsEntry("job_name", "spring-actuator").containsEntry("scheme", "https")
                .containsEntry("metrics_path", "/actuator/prometheus");
        Map<String, Object> tls = (Map<String, Object>) job.get("tls_config");
        assertThat(tls).as("검증을 끄지 않는다").doesNotContainKey("insecure_skip_verify");
        assertThat((String) tls.get("server_name")).matches("[a-z0-9-]+\\.ecommerce\\.svc\\.cluster\\.local");

        // 지표를 내는 서비스 = k8s 매니페스트가 있는 모듈 중 빌드에 micrometer-registry-prometheus 가 있는 것 — 정확히 그것들만 긁는다
        // [JA] メトリクスを出すサービス = k8s マニフェストのあるモジュールのうち、ビルドに micrometer-registry-prometheus があるもの — 正確にそれらだけをスクレイプする
        Pattern keep = Pattern.compile(((List<Map<String, Object>>) job.get("relabel_configs")).stream()
                .filter(r -> "keep".equals(r.get("action")) && String.valueOf(r.get("source_labels")).contains("pod_label_app"))
                .map(r -> (String) r.get("regex")).findFirst().orElseThrow());
        Set<String> services = new TreeSet<>();
        Set<String> withRegistry = new TreeSet<>();
        try (Stream<Path> modules = Files.list(repoRoot()); Stream<Path> manifests = Files.list(repoRoot().resolve("k8s"))) {
            List<String> manifestNames = manifests.map(p -> p.getFileName().toString()).toList();
            for (Path m : modules.filter(Files::isDirectory).toList()) {
                String name = m.getFileName().toString();
                if (!Files.exists(m.resolve("build.gradle")) || manifestNames.stream().noneMatch(f -> f.matches("\\d+-" + name + "\\.yaml"))) {
                    continue;
                }
                services.add(name);
                if (Files.readString(m.resolve("build.gradle"), StandardCharsets.UTF_8).contains("micrometer-registry-prometheus")) {
                    withRegistry.add(name);
                }
            }
        }
        assertThat(withRegistry).as("지표를 내는 서비스가 너무 적다 — 빌드 파일을 못 읽었나").hasSizeGreaterThanOrEqualTo(10);
        for (String svc : services) {
            assertThat(keep.matcher(svc).matches())
                    .as(withRegistry.contains(svc) ? "지표를 내는데 긁지 않는다: " + svc : "/actuator/prometheus 가 없는데 긁는다(up=0): " + svc)
                    .isEqualTo(withRegistry.contains(svc));
        }

        // 보낼 곳 — 노드 IP:9090. 틀의 자리표시자를 initContainer 가 HOST_IP(downward API)로 채운다
        // [JA] 送り先 — ノード IP:9090。テンプレートのプレースホルダーを initContainer が HOST_IP(downward API)で埋める
        String url = (String) ((List<Map<String, Object>>) prom.get("remote_write")).get(0).get("url");
        assertThat(url).isEqualTo("http://__HOST_IP__:9090/api/v1/write");
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) docs.get("Deployment/metrics-agent")
                .get("spec")).get("template")).get("spec");
        Map<String, Object> init = ((List<Map<String, Object>>) pod.get("initContainers")).get(0);
        assertThat(String.valueOf(init.get("args"))).contains("s/__HOST_IP__/$HOST_IP/").contains("prometheus.yml.tmpl");
        assertThat(String.valueOf(init.get("env"))).contains("HOST_IP").contains("status.hostIP");
        Map<String, Object> agent = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        assertThat((List<String>) agent.get("args")).contains("--enable-feature=agent", "--config.file=/etc/prometheus/config/prometheus.yml");
        Map<String, Object> tlsVolume = ((List<Map<String, Object>>) pod.get("volumes")).stream()
                .filter(v -> "tls".equals(v.get("name"))).findFirst().orElseThrow();
        assertThat((List<Map<String, Object>>) ((Map<String, Object>) tlsVolume.get("secret")).get("items"))
                .as("tls-keystore 의 키스토어 · 비밀번호는 싣지 않는다").extracting(m -> m.get("key")).containsExactly("ca.crt");

        // 노드 쪽 — 덧씌우기가 수신을 켜고 기본 인자를 모두 다시 적는다, 같은 판
        // [JA] ノード側 — オーバーライドが受信を有効にし、デフォルト引数をすべて書き直す、同じバージョン
        Map<String, Object> base = (Map<String, Object>) ((Map<String, Object>) yaml.<Map<String, Object>>load(Files.readString(
                repoRoot().resolve("docker-compose-observability.yml"), StandardCharsets.UTF_8)).get("services")).get("prometheus");
        Map<String, Object> oci = (Map<String, Object>) ((Map<String, Object>) yaml.<Map<String, Object>>load(Files.readString(
                repoRoot().resolve("docker-compose-observability.oci.yml"), StandardCharsets.UTF_8)).get("services")).get("prometheus");
        assertThat((List<String>) oci.get("command")).containsAll((List<String>) base.get("command"))
                .contains("--web.enable-remote-write-receiver");
        assertThat((List<String>) oci.get("volumes")).contains("./observability/prometheus.oci.yml:/etc/prometheus/prometheus.yml:ro");
        assertThat(((String) agent.get("image")).replaceFirst("^mirror\\.gcr\\.io/", "")).as("노드의 Prometheus 와 같은 판")
                .isEqualTo(base.get("image"));

        // 운영 설정 = 개발 PC 설정에서 spring-actuator 작업만 뺀 것
        // [JA] 運用設定 = 開発 PC の設定から spring-actuator ジョブだけを抜いたもの
        Map<String, Object> devCfg = yaml.load(Files.readString(repoRoot().resolve("observability/prometheus.yml"), StandardCharsets.UTF_8));
        String ociText = Files.readString(repoRoot().resolve("observability/prometheus.oci.yml"), StandardCharsets.UTF_8);
        Map<String, Object> ociCfg = yaml.load(ociText);
        assertThat(ociText.replaceAll("(?m)^\\s*#.*$", "")).as("주석 밖에 개발 PC 타깃이 없다").doesNotContain("host.docker.internal");
        List<Map<String, Object>> devJobs = new ArrayList<>((List<Map<String, Object>>) devCfg.get("scrape_configs"));
        devJobs.removeIf(j -> "spring-actuator".equals(j.get("job_name")));
        // 운영에만 있는 작업은 빼고 비교한다 — 노드 textfile(B-106 — 백업 성공 시각) · 바깥 탐침(docs/91 §2-6 — 운영 주소를 연다, SloRulesTest)
        // [JA] 運用にしかないジョブは除いて比較する — ノード textfile(B-106 — バックアップ成功時刻)· 外部プローブ(docs/91 §2-6 — 運用アドレスを開く、SloRulesTest)
        List<Map<String, Object>> ociJobs = new ArrayList<>((List<Map<String, Object>>) ociCfg.get("scrape_configs"));
        ociJobs.removeIf(j -> "node-textfile".equals(j.get("job_name")) || "site-probe".equals(j.get("job_name")));
        assertThat(ociJobs).as("서비스 지표만 에이전트가 넣는다 — 나머지 작업은 같다").isEqualTo(devJobs);
        assertThat(ociCfg.get("alerting")).isEqualTo(devCfg.get("alerting")).isNotNull();
        assertThat(ociCfg.get("rule_files")).isEqualTo(devCfg.get("rule_files"));

        // 지표가 통째로 없을 때 — up 이 없으면 ServiceDown(up == 0)은 울릴 수 없다
        // [JA] メトリクスが丸ごとないとき — up がなければ ServiceDown(up == 0)は鳴りようがない
        String rules = Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8);
        assertThat(rules).contains("alert: ServiceMetricsMissing").contains("absent(up{job=\"spring-actuator\"})");
    }

    /**
     * B-106: 운영 노드의 관측 덧씌우기 — Jaeger 메모리 한도는 쌓인 추적에 맞추고(≥ 1g), 백업 성공 시각(textfile)을 읽는 node_exporter 가 있다.
     *
     * <p>🐛 2026-10-22 10시(UTC)부터 약 30시간 운영 Jaeger 가 기본 파일의 512m 로 뜨자마자 OOM 으로 죽기를 1,760번 되풀이했다 — 하루 42만 ~
     * 62만 스팬 7일치(badger 1.4G)의 색인을 올리는 데만 한도를 넘었다(1g 직후에도 965MiB). 같은 날 PostgresBackupMetricMissing: 백업 CronJob
     * (k8s/85)은 매일 성공해 노드의 /var/lib/node_exporter 에 성공 시각을 썼지만 그것을 읽는 node_exporter 가 없었다 — PostgresBackupStale 은
     * 울릴 수 없었다. 지키는 것: 덧씌우기의 jaeger 한도 · node-exporter(정확한 판 · textfile 수집기 · k8s/85 의 hostPath 를 읽기 전용 · 포트
     * 공개 없음) · 운영 Prometheus 가 그것을 긁는다 · 경보 규칙이 보는 지표 이름을 백업 Job 이 쓴다. 같은 판(v1.8.2)으로 그 인자를 띄워
     * {@code ecommerce_pg_backup_last_success_timestamp} 가 나오는 것을 확인했다.
     *
     * <p>[JA] B-106: 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻(textfile)を読む
     * node_exporter がある。
     *
     * <p>[JA] 🐛 2026-10-22 10 時(UTC)から約 30 時間、本番 Jaeger が既定ファイルの 512m で起動するやいなや OOM で死ぬのを 1,760 回繰り返した —
     * 一日 42 万 ~ 62 万スパン 7 日分(badger 1.4G)のインデックスを載せるだけで上限を超えた(1g 直後でも 965MiB)。同じ日 PostgresBackupMetricMissing:
     * バックアップ CronJob(k8s/85)は毎日成功してノードの /var/lib/node_exporter に成功時刻を書いていたが、それを読む node_exporter がなかった —
     * PostgresBackupStale は鳴れなかった。守るもの: 上書きの jaeger 上限 · node-exporter(正確な版 · textfile コレクター · k8s/85 の hostPath を
     * 読み取り専用 · ポート公開なし)· 本番 Prometheus がそれを収集する · アラートルールが見る指標名をバックアップ Job が書く。同じ版(v1.8.2)で
     * その引数で起動し {@code ecommerce_pg_backup_last_success_timestamp} が出ることを確認した。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     *
     * <p>[JA] 本番ノードの観測上書き — Jaeger のメモリ上限は溜まった追跡に合わせ(≥ 1g)、バックアップ成功時刻の textfile を読む
     * node_exporter を置く(ポートは公開しない)。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-106: 운영 관측 덧씌우기 — jaeger 한도 ≥ 1g, node-exporter 가 백업 textfile 을 읽기 전용으로(포트 없음), Prometheus 가 긁는다")
    void productionObservabilityOverlayKeepsJaegerAndBackupMetrics() throws IOException {
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> services = (Map<String, Object>) yaml.<Map<String, Object>>load(Files.readString(
                repoRoot().resolve("docker-compose-observability.oci.yml"), StandardCharsets.UTF_8)).get("services");

        Map<String, Object> jaeger = (Map<String, Object>) services.get("jaeger");
        assertThat(jaeger).as("덧씌우기에 jaeger 한도가 있다").isNotNull().containsKey("mem_limit");
        Matcher limit = Pattern.compile("(\\d+)([mg])").matcher(String.valueOf(jaeger.get("mem_limit")));
        assertThat(limit.matches()).as("mem_limit 형식(예: 2g)").isTrue();
        long mib = Long.parseLong(limit.group(1)) * ("g".equals(limit.group(2)) ? 1024 : 1);
        assertThat(mib).as("7일치 badger 색인을 올리려면 1g 이상 — 512m 는 기동 중 OOM 이었다").isGreaterThanOrEqualTo(1024);

        Map<String, Object> exporter = (Map<String, Object>) services.get("node-exporter");
        assertThat(exporter).as("백업 성공 시각을 읽는 node-exporter").isNotNull();
        assertThat((String) exporter.get("image")).as("정확한 판").matches("prom/node-exporter:v\\d+\\.\\d+\\.\\d+");
        assertThat(exporter).as("관측 포트는 공개하지 않는다 — 같은 compose 망의 Prometheus 만 긁는다").doesNotContainKeys("ports", "network_mode");
        List<String> command = (List<String>) exporter.get("command");
        assertThat(command).contains("--collector.textfile");
        String dir = command.stream().filter(c -> c.startsWith("--collector.textfile.directory=")).findFirst().orElseThrow()
                .substring("--collector.textfile.directory=".length());

        // 백업 Job 이 쓰는 노드 경로(k8s/85 의 hostPath)를 읽기 전용으로, 수집기가 보는 경로에 붙인다
        // [JA] バックアップ Job が書くノードのパス(k8s/85 の hostPath)を読み取り専用で、コレクターが見るパスにマウントする
        String backups = Files.readString(repoRoot().resolve("k8s/85-backup-cronjobs.yaml"), StandardCharsets.UTF_8);
        Matcher hostPath = Pattern.compile("hostPath: \\{ path: (/var/lib/node_exporter)").matcher(backups);
        assertThat(hostPath.find()).as("k8s/85 의 지표 hostPath").isTrue();
        assertThat((List<String>) exporter.get("volumes")).contains(hostPath.group(1) + ":" + dir + ":ro");

        String ociCfg = Files.readString(repoRoot().resolve("observability/prometheus.oci.yml"), StandardCharsets.UTF_8);
        assertThat(ociCfg).as("운영 Prometheus 가 node-exporter 를 긁는다").contains("targets: [\"node-exporter:9100\"]");

        // 경보 규칙이 보는 이름을 백업 Job 이 정확히 쓴다
        // [JA] アラートルールが見る名前をバックアップ Job が正確に書く
        String rules = Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8);
        for (String metric : List.of("ecommerce_pg_backup_last_success_timestamp", "ecommerce_mongo_backup_last_success_timestamp")) {
            assertThat(rules).contains(metric);
            assertThat(backups).as("k8s/85 가 쓴다: " + metric).contains(metric + " $(date -u +%s)");
        }
    }

    /**
     * B-93: 클러스터 안 PostgreSQL 의 인증서 경로(postgresql.conf 의 {@code ssl_cert_file} · {@code ssl_key_file})는 파드가 뜰 때마다 채워진다.
     *
     * <p>pg-init 스크립트는 <b>빈 PGDATA 에서 한 번만</b> 돈다. 그 스크립트가 인증서를 PVC 밖(컨테이너 파일 시스템)으로 복사하고
     * postgresql.conf(PVC 안)에 그 경로를 적었기 때문에, 첫 파드만 뜨고 파드를 다시 만들면 {@code FATAL: could not load server certificate
     * file} 로 CrashLoopBackOff 였다(2026-10-20 실습 클러스터 rollout restart — 노드 재부팅 · 축출 · ops/29 setup 도 같다). 경로의 디렉터리는
     * PGDATA 볼륨 안이거나, initContainer 가 같은 볼륨에 쓰는 마운트여야 한다.
     *
     * <p>[JA] B-93: クラスター内 PostgreSQL の証明書パス(postgresql.conf の {@code ssl_cert_file} · {@code ssl_key_file})は Pod 起動のたびに埋まること。
     *
     * <p>[JA] pg-init スクリプトは<b>空の PGDATA で一度だけ</b>動く。そのスクリプトが証明書を PVC の外(コンテナのファイルシステム)へ複製し、
     * postgresql.conf(PVC の中)にそのパスを書いていたので、最初の Pod だけが起動し、Pod を作り直すと {@code FATAL: could not load server
     * certificate file} で CrashLoopBackOff だった(2026-10-20 実習クラスターの rollout restart — ノード再起動 · 退避 · ops/29 setup も同じ)。
     * パスのディレクトリは PGDATA ボリュームの中か、initContainer が同じボリュームに書くマウントでなければならない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     *
     * <p>[JA] 証明書パスは Pod 起動のたびに埋まること。初期化スクリプトは空の PGDATA で一度だけ動くので、PVC の外へ複製すると
     * Pod の作り直しで起動できない。
     */
    @Test
    @DisplayName("B-93: 클러스터 안 PostgreSQL 의 ssl 인증서 경로는 PGDATA 안이거나 initContainer 가 파드마다 채우는 볼륨")
    @SuppressWarnings("unchecked")
    void inClusterPostgresCertificatesSurvivePodRecreation() throws IOException {
        Path infra = repoRoot().resolve("k8s/90-dev-infra.yaml");
        if (!Files.exists(infra)) {
            return;
        }
        String initScript = null;
        Map<String, Object> podSpec = null;
        for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(infra, StandardCharsets.UTF_8))) {
            if (!(doc instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> meta = (Map<String, Object>) m.get("metadata");
            String name = meta == null ? null : String.valueOf(meta.get("name"));
            if ("ConfigMap".equals(m.get("kind")) && "pg-init".equals(name)) {
                initScript = String.valueOf(((Map<String, Object>) m.get("data")).get("00-init.sh"));
            }
            if ("Deployment".equals(m.get("kind")) && "postgres".equals(name)) {
                podSpec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) m.get("spec"))
                        .get("template")).get("spec");
            }
        }
        assertThat(initScript).as("pg-init 00-init.sh").isNotNull();
        assertThat(podSpec).as("postgres Deployment").isNotNull();

        Matcher file = Pattern.compile("ssl_(?:cert|key)_file\\s*=\\s*'([^']+)'").matcher(initScript);
        List<String> paths = new ArrayList<>();
        while (file.find()) {
            paths.add(file.group(1));
        }
        assertThat(paths).as("pg-init 이 적는 ssl 인증서 경로").hasSize(2);

        List<Map<String, Object>> containers = (List<Map<String, Object>>) podSpec.get("containers");
        Map<String, Object> postgres = containers.stream().filter(c -> "postgres".equals(c.get("name"))).findFirst().orElseThrow();
        Map<String, String> mainMounts = new TreeMap<>();   // mountPath → volume
        for (Map<String, Object> vm : (List<Map<String, Object>>) postgres.get("volumeMounts")) {
            mainMounts.put(String.valueOf(vm.get("mountPath")), String.valueOf(vm.get("name")));
        }
        Set<String> initWritten = new HashSet<>();
        for (Map<String, Object> ic : (List<Map<String, Object>>) podSpec.getOrDefault("initContainers", List.of())) {
            for (Map<String, Object> vm : (List<Map<String, Object>>) ic.getOrDefault("volumeMounts", List.of())) {
                if (!Boolean.TRUE.equals(vm.get("readOnly"))) {
                    initWritten.add(String.valueOf(vm.get("name")));
                }
            }
        }

        List<String> lost = new ArrayList<>();
        for (String path : paths) {
            String dir = path.substring(0, path.lastIndexOf('/'));
            String pgdata = "/var/lib/postgresql/data";
            boolean inData = (dir + "/").startsWith(pgdata + "/") && "data".equals(mainMounts.get(pgdata));
            String volume = mainMounts.get(dir);
            boolean refilled = volume != null && initWritten.contains(volume);
            if (!inData && !refilled) {
                lost.add(path + " (디렉터리 " + dir + " 의 마운트: " + volume + ", initContainer 가 쓰는 볼륨: " + initWritten + ")");
            }
        }
        assertThat(lost)
                .as("파드를 다시 만들면 이 인증서가 없어 PostgreSQL 이 뜨지 못한다 — init 스크립트는 빈 PGDATA 에서 한 번만 돈다(B-93)")
                .isEmpty();
    }

    /**
     * B-92: 컨슈머 그룹 id 를 두 모듈이 함께 쓰지 않는다 — {@code GROUP_ID_CONFIG} · {@code groupId} · 리스너 {@code id}(그룹이 된다).
     *
     * <p>같은 토픽을 같은 그룹으로 읽으면 두 서비스가 파티션을 나눠 가져 <b>서로의 메시지를 조용히 잃는다</b>. 토픽이 달라도 한쪽 배포가
     * 다른 쪽 컨슈머를 재조정한다. chat · user-service 에 쓰는 곳 없는 팩토리가 notification-service 의 그룹 {@code notification} 으로
     * 있었다(2026-10-16 삭제). {@code coupon} 은 이미 운영에 있는 두 그룹이라(cart {@code coupon-use} · coupon {@code coupon-rollback} —
     * 토픽이 달라 재조정만 엮인다) 남긴다 — 이름을 바꾸면 오프셋이 처음부터라 따로 배포한다.
     *
     * <p>[JA] B-92: コンシューマーグループ id を二つのモジュールで共有しない — {@code GROUP_ID_CONFIG} · {@code groupId} · リスナー {@code id}(グループになる)。
     *
     * <p>[JA] 同じトピックを同じグループで読むと二つのサービスがパーティションを分け合い、<b>互いのメッセージを黙って失う</b>。トピックが違っても
     * 片方のデプロイがもう片方のコンシューマーを再調整する。chat · user-service に使われていないファクトリが notification-service のグループ
     * {@code notification} であった(2026-10-16 削除)。{@code coupon} はすでに本番にある二つのグループなので(cart {@code coupon-use} · coupon
     * {@code coupon-rollback} — トピックが違い再調整だけが絡む)残す — 名前を変えるとオフセットが最初からになるので別にデプロイする。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     *
     * <p>[JA] コンシューマーグループ id を二つのモジュールで共有しない。同じトピックなら互いのメッセージを黙って失い、違っても片方の
     * デプロイがもう片方を再調整する。
     */
    @Test
    @DisplayName("B-92: 컨슈머 그룹 id 는 모듈마다 따로다(알려진 coupon 하나 빼고)")
    void consumerGroupsAreNotShared() throws IOException {
        Map<String, String> knownShared = Map.of(
                "coupon", "cart coupon-use · coupon coupon-rollback — 다른 토픽(재조정만), 이름 변경은 오프셋 이전과 함께");
        Pattern group = Pattern.compile("GROUP_ID_CONFIG\\s*,\\s*\"([^\"]+)\"|groupId\\s*=\\s*\"([^\"]+)\"");
        Pattern listenerId = Pattern.compile("@KafkaListener\\([^)]*?\\bid\\s*=\\s*\"([^\"]+)\"", Pattern.DOTALL);
        Map<String, Set<String>> modulesByGroup = new TreeMap<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(m -> Files.isDirectory(m.resolve("src/main/java"))).toList()) {
                try (Stream<Path> files = Files.walk(module.resolve("src/main/java"))) {
                    for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                        String src = stripJavaComments(Files.readString(f, StandardCharsets.UTF_8));
                        for (Pattern p : List.of(group, listenerId)) {
                            Matcher m = p.matcher(src);
                            while (m.find()) {
                                String g = m.group(1) != null ? m.group(1) : m.group(2);
                                modulesByGroup.computeIfAbsent(g, k -> new TreeSet<>()).add(module.getFileName().toString());
                            }
                        }
                    }
                }
            }
        }
        assertThat(modulesByGroup).as("그룹 id 를 하나도 못 찾았다면 이 검사가 낡은 것이다").hasSizeGreaterThan(10);
        List<String> shared = modulesByGroup.entrySet().stream()
                .filter(e -> e.getValue().size() > 1 && !knownShared.containsKey(e.getKey()))
                .map(e -> e.getKey() + " ← " + e.getValue()).toList();
        assertThat(shared).as("같은 그룹 id 를 두 모듈이 쓴다(B-92)").isEmpty();
    }

    /**
     * B-91: config-server 는 TLS 로 뜬다 — 공용 ConfigMap 이 클라이언트에게 {@code https://config-server…:8888} 로 오라고 한다.
     *
     * <p>config-server 의 yml 에는 {@code server.ssl} 블록이 없고 k8s/32 의 {@code SERVER_SSL_*} 환경 변수 넷이 TLS 를 만든다(relaxed
     * binding). 그 하나라도 빠지면 config-server 는 평문으로 떠 모든 클라이언트의 설정 가져오기가 핸드셰이크에서 실패하는데, 가져오기가
     * {@code optional:} 이라 로그 한 줄뿐 — 어디에도 증상이 없다. yml 에 블록을 두면 그쪽이 맞는다.
     *
     * <p>[JA] config-server は TLS で起動する — 共用 ConfigMap がクライアントに https で来るよう伝える。yml に server.ssl がなく、
     * k8s/32 の SERVER_SSL_* 四つが TLS を作る。一つでも抜けると平文で起動し、設定取得が optional: のため症状がどこにも出ない。
     */
    @Test
    @DisplayName("B-91: config-server 는 TLS 로 뜬다 — yml 의 server.ssl 이 없으면 k8s/32 에 SERVER_SSL_* 넷")
    void configServerServesTls() throws IOException {
        Path yml = repoRoot().resolve("config-server/src/main/resources/application-local.yml");
        if (!Files.exists(yml)) {
            return;   // 모듈이 없는 체크아웃 ／ [JA] モジュールのないチェックアウト
        }
        String configMap = Files.readString(repoRoot().resolve("k8s/10-configmap.yaml"), StandardCharsets.UTF_8);
        assertThat(configMap).as("클라이언트가 https 로 오지 않는다면 이 검사가 낡은 것이다")
                .containsPattern("SPRING_CONFIG_IMPORT: \"optional:configserver:https://config-server[.:]");

        Object ssl = null;
        for (String name : List.of("application.yml", "application-local.yml")) {
            Path file = repoRoot().resolve("config-server/src/main/resources/" + name);
            for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(file, StandardCharsets.UTF_8))) {
                if (doc instanceof Map<?, ?> m && m.get("server") instanceof Map<?, ?> server && server.get("ssl") != null) {
                    ssl = server.get("ssl");
                }
            }
        }
        if (ssl instanceof Map<?, ?> block && block.get("key-store") != null) {
            return;   // yml 이 TLS 를 켠다 ／ [JA] yml が TLS を有効にする
        }
        String manifest = Files.readString(repoRoot().resolve("k8s/32-config-server.yaml"), StandardCharsets.UTF_8);
        List<String> missing = new ArrayList<>();
        for (String env : List.of("SERVER_SSL_KEY_STORE", "SERVER_SSL_KEY_STORE_TYPE", "SERVER_SSL_KEY_STORE_PASSWORD",
                "SERVER_SSL_KEY_PASSWORD")) {
            if (!Pattern.compile("(?m)^\\s*- name: " + env + "\\s*\\n\\s*value(From)?:").matcher(manifest).find()) {
                missing.add(env);
            }
        }
        assertThat(missing).as("config-server 가 평문으로 뜬다 — 클라이언트의 https 설정 가져오기가 조용히 실패한다(B-91)").isEmpty();
    }

    /**
     * B-90: 자바 모듈에 {@code Dockerfile} 을 두지 않는다 — 백엔드 이미지는 {@code ops/Dockerfile.runtime} 한 벌(ops/19 · CI).
     *
     * <p>2026-10-15 에 지운 모듈별 Dockerfile 13벌은 아무도 쓰지 않았다. 빌더에서 gradle 을 다시 돌리고, 가짜 스토어 비밀번호
     * ({@code keystore_password})와 없는 경로가 든 JMX 실행 스크립트를 담고 있었다 — 손으로 그 파일로 빌드하면 운영과 다른 이미지가
     * 됐다. frontend 의 Dockerfile 은 손 빌드 경로로 문서에 있어 남긴다.
     *
     * <p>[JA] Java モジュールに Dockerfile を置かない — バックエンドのイメージは ops/Dockerfile.runtime 一つ。削除した 13 個は誰も
     * 使っておらず、偽のストアパスワード入りの JMX 起動スクリプトを含んでいた。
     */
    @Test
    @DisplayName("B-90: 자바 모듈(build.gradle 이 있는 디렉터리)에 Dockerfile 이 없다 — 이미지는 ops/Dockerfile.runtime")
    void noPerModuleDockerfiles() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                if (!Files.exists(module.resolve("build.gradle")) && !Files.exists(module.resolve("build.gradle.kts"))) {
                    continue;
                }
                try (Stream<Path> files = Files.list(module)) {
                    files.map(f -> f.getFileName().toString()).filter(n -> n.startsWith("Dockerfile"))
                            .forEach(n -> offenders.add(module.getFileName() + "/" + n));
                }
            }
        }
        assertThat(Files.exists(repoRoot().resolve("ops/Dockerfile.runtime"))).isTrue();
        assertThat(offenders).as("백엔드 이미지는 ops/19 가 ops/Dockerfile.runtime 으로 만든다(B-90)").isEmpty();
    }

    /**
     * B-89: 읽히지 않는 {@code bootstrap.yml} 을 두지 않는다.
     *
     * <p>Boot 2.4 이후 {@code bootstrap.yml} 은 {@code spring-cloud-starter-bootstrap} 이 있을 때만 읽힌다. 모듈 루트의 사본은 아예
     * 클래스패스 밖이다. 그런데 파일이 있으면 읽는 사람은 그 설정({@code spring.cloud.config.uri} 등)이 살아 있다고 믿는다 — eureka ·
     * gateway 의 {@code src/main/resources/bootstrap.yml} 과 모듈 9곳의 루트 사본이 그랬다(pay 의 사본은 이름까지 order-service 였다,
     * 2026-10-15 삭제). 설정은 {@code application*.yml} 에 둔다.
     *
     * <p>[JA] B-89: 読まれない {@code bootstrap.yml} を置かない。
     *
     * <p>[JA] Boot 2.4 以降 {@code bootstrap.yml} は {@code spring-cloud-starter-bootstrap} があるときだけ読まれる。モジュール直下の写しはそもそも
     * クラスパスの外だ。それなのにファイルがあると、読む人はその設定({@code spring.cloud.config.uri} など)が生きていると信じる — eureka ·
     * gateway の {@code src/main/resources/bootstrap.yml} とモジュール 9 か所の直下の写しがそうだった(pay の写しは名前まで order-service だった、
     * 2026-10-15 削除)。設定は {@code application*.yml} に置く。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     *
     * <p>[JA] 読まれない bootstrap.yml を置かない。spring-cloud-starter-bootstrap がなければ読まれず、モジュール直下の写しはクラスパスの
     * 外。あると設定が生きていると誤解される。
     */
    @Test
    @DisplayName("B-89: bootstrap.yml 은 spring-cloud-starter-bootstrap 이 있는 모듈의 src/main/resources 에만")
    void noUnreadBootstrapFiles() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path build = Files.exists(module.resolve("build.gradle")) ? module.resolve("build.gradle")
                        : module.resolve("build.gradle.kts");
                if (!Files.exists(build)) {
                    continue;
                }
                boolean starter = stripComments(Files.readString(build, StandardCharsets.UTF_8))
                        .contains("spring-cloud-starter-bootstrap");
                for (String name : List.of("bootstrap.yml", "bootstrap.yaml", "bootstrap.properties")) {
                    if (Files.exists(module.resolve(name))) {
                        offenders.add(module.getFileName() + "/" + name + " — 모듈 루트는 클래스패스가 아니다");
                    }
                    if (!starter && Files.exists(module.resolve("src/main/resources/" + name))) {
                        offenders.add(module.getFileName() + "/src/main/resources/" + name
                                + " — spring-cloud-starter-bootstrap 이 없어 읽히지 않는다");
                    }
                }
            }
        }
        assertThat(offenders).as("읽히지 않는 bootstrap 설정은 지우고 application*.yml 에 둔다(B-89)").isEmpty();
    }

    /**
     * B-101: 경보가 {@code increase()} 로 보는 앱 계수기는 그 계수기를 정의한 클래스가 {@code registerAlertCounters} 로 기동 때 0 으로
     * 만든다 — {@code @PostConstruct} 이거나, static 이면 다른 곳이 부른다.
     *
     * <p>Micrometer 계수기는 처음 {@code counter(...)} 를 부를 때 생긴다. 첫 사고에서 생기면 Prometheus 가 처음 보는 값이 이미 1 이라
     * {@code increase(x[30m])} 는 0 — 그 사고의 경보가 울리지 않는다(파드가 다시 뜰 때마다 첫 건이 또 그렇다). 2026-10-22 실습
     * 게임데이(kafka-pause)에서 order-status 행 3개가 FAILED 였는데 OrderOutboxRowFailed 가 오지 않아 드러났다 — 이중 결제 ·
     * 쿠폰 이중 사용 · DLT 경보도 같은 모양이었다.
     *
     * <p>[JA] 警報が increase() で見るアプリのカウンターは、定義したクラスが registerAlertCounters で起動時に 0 で作る。初回の事故で
     *      生まれると最初の値が 1 で increase() が 0 — 警報が鳴らない(実習 kafka-pause で OrderOutboxRowFailed が来なかった)。
     */
    @Test
    @DisplayName("B-101: increase() 경보의 앱 계수기는 정의한 클래스가 기동 때 0 으로 만든다(registerAlertCounters) — 첫 사고도 울린다")
    void alertCountersAreRegisteredAtZero() throws IOException {
        String rules = Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8);
        java.util.Set<String> metrics = new java.util.TreeSet<>();
        Matcher m = Pattern.compile("increase\\(([a-z_]+)_total[\\[{]").matcher(rules);
        while (m.find()) {
            metrics.add(m.group(1));
        }
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path src = module.resolve("src/main/java");
                if (Files.isDirectory(src)) {
                    try (Stream<Path> files = Files.walk(src)) {
                        files.filter(x -> x.toString().endsWith(".java")).forEach(sources::add);
                    }
                }
            }
        }
        java.util.Map<Path, String> code = new java.util.HashMap<>();
        for (Path p : sources) {
            code.put(p, stripComments(Files.readString(p, StandardCharsets.UTF_8)));
        }
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        for (String metric : metrics) {
            String literal = "\"" + metric.replace('_', '.') + "\"";
            List<Path> owners = code.entrySet().stream().filter(e -> e.getValue().contains(literal)).map(java.util.Map.Entry::getKey).toList();
            if (owners.isEmpty()) {
                continue;   // 앱 밖(alertmanager · otelcol · postgres exporter)의 지표 ／ [JA] アプリ外(alertmanager · otelcol · postgres exporter)のメトリクス
            }
            for (Path owner : owners) {
                checked++;
                String src = code.get(owner);
                String cls = owner.getFileName().toString().replace(".java", "");
                boolean onStart = Pattern.compile("@(jakarta\\.annotation\\.)?PostConstruct\\s+(public\\s+)?void registerAlertCounters\\(")
                        .matcher(src).find();
                boolean calledElsewhere = src.contains("static void registerAlertCounters(") && code.entrySet().stream()
                        .anyMatch(e -> !e.getKey().equals(owner) && e.getValue().contains(cls + ".registerAlertCounters("));
                if (!onStart && !calledElsewhere) {
                    offenders.add(metric + "_total ← " + repoRoot().relativize(owner));
                }
            }
        }
        assertThat(checked).as("경보 규칙에서 앱 계수기를 찾지 못했다 — 규칙 모양이 바뀌었으면 이 가드를 고친다").isGreaterThanOrEqualTo(11);
        assertThat(offenders)
                .as("첫 사고에 생기는 계수기는 increase() 가 0 으로 본다 — 정의한 클래스에 @PostConstruct registerAlertCounters()(B-101)")
                .isEmpty();
    }

    /**
     * B-100: KafkaTemplate 으로 보내며 {@code KafkaException} 을 '다음에 다시' 로 잡는 곳은 <b>Spring 의</b>
     * {@code org.springframework.kafka.KafkaException} 을 잡는다.
     *
     * <p>브로커가 없으면 메타데이터 대기(max.block.ms)가 끝난 순간 {@code KafkaTemplate.send()} 가 실패한 future 대신 Spring 의
     * {@code KafkaException("Send failed")} 을 바로 던진다. apache 의 {@code org.apache.kafka.common.KafkaException} 만 잡으면 그 예외가
     * 아웃박스 릴레이까지 올라가 영구 오류(FAILED)가 된다 — 2026-10-22 실습 게임데이(kafka-pause)에서 order-status 행 3개가 그렇게
     * 굳었다(OrderStatusBrokerDownTest). 두 클래스는 이름만 같고 상속 관계가 없다.
     *
     * <p>[JA] KafkaTemplate で送り KafkaException を「次に再試行」で捕まえる所は Spring の KafkaException を捕まえる。ブローカーが
     *      ないと send() が Spring の KafkaException を直接投げる — apache の方だけではリレーが FAILED にする(実習 kafka-pause)。
     */
    @Test
    @DisplayName("B-100: KafkaTemplate 으로 보내는 곳이 KafkaException 을 잡으면 Spring 의 것 — apache 것만이면 브로커 정지가 FAILED 가 된다")
    void kafkaTemplateSendersCatchSpringKafkaException() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path src = module.resolve("src/main/java");
                if (!Files.isDirectory(src)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(src)) {
                    for (Path java : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                        String code = stripComments(Files.readString(java, StandardCharsets.UTF_8));
                        boolean sends = code.contains("KafkaTemplate") && code.contains(".send(");
                        boolean catchesKafka = Pattern.compile("catch \\([^)]*KafkaException").matcher(code).find();
                        boolean apacheOnly = code.contains("import org.apache.kafka.common.KafkaException;")
                                && !code.contains("org.springframework.kafka.KafkaException");
                        if (sends && catchesKafka && apacheOnly) {
                            offenders.add(repoRoot().relativize(java).toString());
                        }
                    }
                }
            }
        }
        assertThat(offenders)
                .as("KafkaTemplate.send() 는 브로커가 없으면 Spring KafkaException 을 던진다 — org.springframework.kafka.KafkaException 도 잡는다(B-100)")
                .isEmpty();
    }

    /**
     * B-88: Kafka 리스너 팩토리에 레코드 어댑터({@code setBatchToRecordAdapter})를 두지 않는다.
     *
     * <p>{@code DefaultBatchToRecordAdapter} 는 배치를 레코드 하나씩 리스너에 넘기면서 리스너의 예외를 <b>잡아</b> 생성자의 recoverer 에
     * 넘기기만 한다 — 다시 던지지 않는다. 그래서 리스너가 던진 {@code BatchListenerFailedException} 이 에러 핸들러(재시도 · DLT · 경보
     * KafkaDeadLetterPublished)에 닿지 않고 오프셋이 커밋된다. pay(결제 요청) · order(결제 응답)가 이 모양이라, DB 가 잠깐 흔들리면
     * 손님은 돈을 냈는데 주문은 결제 전으로 남았고 아무 경보도 없었다(2026-10-15). 배치 그대로 받고 실패 위치를 던진다.
     *
     * <p>[JA] Kafka リスナーファクトリにレコードアダプターを置かない。DefaultBatchToRecordAdapter はリスナーの例外を捕まえて
     * recoverer に渡すだけで再送出しない — 再試行 · DLT · 警報に届かずオフセットがコミットされる。
     */
    @Test
    @DisplayName("B-88: setBatchToRecordAdapter 를 쓰지 않는다 — 리스너의 예외를 삼켜 재시도 · DLT 가 없어진다")
    void noBatchToRecordAdapter() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path src = module.resolve("src/main/java");
                if (!Files.isDirectory(src)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(src)) {
                    for (Path java : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                        String code = stripComments(Files.readString(java, StandardCharsets.UTF_8));
                        if (code.contains("setBatchToRecordAdapter(") || code.contains("new DefaultBatchToRecordAdapter")) {
                            offenders.add(repoRoot().relativize(java).toString());
                        }
                    }
                }
            }
        }
        assertThat(offenders)
                .as("레코드 어댑터는 리스너의 예외를 삼킨다 — 배치 리스너는 BatchListenerFailedException(index) 를 던지고 에러 핸들러가 받게 한다(B-88)")
                .isEmpty();
    }

    /**
     * B-87: order · cart · coupon · catalog 는 open-in-view 를 끈다(coupon 은 2026-10-15 CP2, catalog 는 2026-12-05 — 운영 매일 시험에서
     * 검색이 필터 메뉴를 기다리는 동안 커넥션을 쥐어 풀 5/5 · 첫 화면까지 대기, docs/111 §3).
     *
     * <p>스프링 기본값(켜짐)이면 요청 내내 EntityManager 가 살아 있고, 첫 조회에서 잡은 DB 커넥션을 요청이 끝날 때까지 놓지 않는다 —
     * 트랜잭션 밖으로 뺀 원격 호출(catalog · coupon · 결제 제공자)도 커넥션을 쥔 채 기다린다. 풀이 5개라 느린 catalog 하나가 다른 요청까지
     * 막았다. 끈 뒤에는 트랜잭션 밖에서 쓰는 엔티티를 조회가 연관과 함께 읽는다(@EntityGraph — OrderRepository.findByTrackingId ·
     * CartRepository.findByUserId).
     *
     * <p>[JA] B-87: order · cart · coupon は open-in-view を切る(coupon は 2026-10-15 CP2)。
     *
     * <p>[JA] Spring の既定値(オン)ではリクエスト中ずっと EntityManager が生きていて、最初の照会で取った DB 接続をリクエストが終わるまで放さない —
     * トランザクションの外に出した遠隔呼び出し(catalog · coupon · 決済プロバイダー)も接続を握ったまま待つ。プールが 5 個なので、遅い catalog
     * 一つが他のリクエストまで止めた。切った後は、トランザクションの外で使うエンティティを照会が関連と一緒に読む(@EntityGraph —
     * OrderRepository.findByTrackingId · CartRepository.findByUserId)。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     *
     * <p>[JA] order · cart は open-in-view を切る。既定(オン)ではリクエスト中ずっと接続を持ち、トランザクション外の遠隔呼び出しも
     * 接続を持ったまま待つ。
     */
    @Test
    @DisplayName("B-87: order · cart · coupon · catalog 의 spring.jpa.open-in-view 는 false")
    void openInViewIsOffWhereRemoteCallsLeaveTransactions() throws IOException {
        for (String module : List.of("order-service", "cart-service", "coupon-service", "catalog-service")) {
            Path yml = repoRoot().resolve(module + "/src/main/resources/application-local.yml");
            if (!Files.exists(yml)) {
                continue;
            }
            String text = Files.readString(yml, StandardCharsets.UTF_8);
            assertThat(text)
                    .as("%s: spring.jpa.open-in-view: false — 켜져 있으면 트랜잭션 밖의 원격 호출도 DB 커넥션을 쥔 채 기다린다(B-87)", module)
                    .containsPattern("(?m)^\\s+jpa:\\s*\\n(?:\\s+#.*\\n)*\\s+open-in-view:\\s*false\\b");
        }
    }

    /**
     * B-77: JDK 메이저 버전은 한 곳에서 정한 그대로 어디서나 같다(docs/75 — 2026-11-28 improve 에도, jdk21-build 에서 옮김).
     *
     * <p>컴파일(Gradle 툴체인) · CI(setup-java) · 실행(JRE 베이스 이미지)이 어긋나면 <b>테스트는 초록인데 운영에서만</b>
     * 다르게 돈다 — 실제로 GCM 태그보다 짧은 입력에서 JDK 17 만 ProviderException 을 던져 500 이 났다(a906312).
     * 더 높은 JDK 로 컴파일한 jar 를 낮은 JRE 에서 돌리면 아예 뜨지 않는다(UnsupportedClassVersionError).
     *
     * <p>[JA] JDK のメジャーバージョンは一箇所で決めたとおりにどこでも同じである(docs/75)。コンパイル(Gradle ツールチェーン)・
     * CI(setup-java)・実行(JRE ベースイメージ)が食い違うと、<b>テストは緑なのに本番だけ</b>違う動きをする。
     */
    @Test
    @DisplayName("B-77: JDK 버전 — Gradle 툴체인 = CI java-version = JRE · JDK 베이스 이미지")
    void jdkVersionIsTheSameEverywhere() throws IOException {
        Path root = repoRoot();
        Matcher tc = Pattern.compile("JavaLanguageVersion\\.of\\((\\d+)\\)")
                .matcher(Files.readString(root.resolve("build.gradle"), StandardCharsets.UTF_8));
        assertThat(tc.find()).as("build.gradle 의 subprojects 에 java toolchain 이 있어야 한다").isTrue();
        String want = tc.group(1);

        Map<String, String> found = new TreeMap<>();
        Pattern[] patterns = {
                Pattern.compile("JavaLanguageVersion\\.of\\((\\d+)\\)"),
                Pattern.compile("java-version:\\s*\"?(\\d+)"),
                Pattern.compile("(?:eclipse-temurin|openjdk):(\\d+)"),
                Pattern.compile("sourceCompatibility\\s*=\\s*'?(\\d+)"),
        };
        List<Path> files = new ArrayList<>();
        try (Stream<Path> top = Files.list(root)) {
            for (Path d : top.toList()) {
                for (String name : List.of("build.gradle", "Dockerfile", "Dockerfile.test")) {
                    if (Files.isRegularFile(d.resolve(name))) files.add(d.resolve(name));
                }
            }
        }
        files.add(root.resolve("build.gradle"));
        files.add(root.resolve("ops/Dockerfile.runtime"));
        files.add(root.resolve("ops/13-k3s-deploy.sh"));
        files.add(root.resolve("ops/19-build-images.sh"));
        files.add(root.resolve("e2e-tests/src/test/java/com/project/e2e/SagaEndToEndTest.java"));
        try (Stream<Path> wf = Files.list(root.resolve(".github/workflows"))) {
            files.addAll(wf.filter(x -> x.toString().endsWith(".yml")).toList());
        }
        for (Path f : files) {
            String text = Files.readString(f, StandardCharsets.UTF_8);
            for (Pattern p : patterns) {
                Matcher m = p.matcher(text);
                while (m.find()) {
                    if (!m.group(1).equals(want)) {
                        int line = text.substring(0, m.start()).split("\n", -1).length;
                        found.put(root.relativize(f) + ":" + line, m.group());
                    }
                }
            }
        }
        assertThat(found).as("JDK " + want + " 이 아닌 곳 — 툴체인 · CI · 이미지를 함께 바꾼다(docs/75)").isEmpty();
    }

    /**
     * B-78: 주문 상태는 {@code OrderStatusChanger} 만 바꾼다(docs/76).
     *
     * <p>상태 변경은 같은 트랜잭션의 아웃박스 행({@code order-status})이 되어 saga-projection 의 읽기 모델(타임라인)로
     * 접힌다. 누군가 {@code order.setOrderStatus(...)} 를 직접 부르면 DB 는 바뀌는데 이벤트가 없다 — 읽기 모델이
     * <b>조용히</b> 틀린다(테스트는 모두 초록). 그래서 호출 자리를 한 곳으로 묶고 여기서 지킨다.
     *
     * <p>[JA] 注文状態は OrderStatusChanger だけが変える(docs/76)。直接 setOrderStatus を呼ぶと DB は変わるのにイベントが
     * なく、読み取りモデルが<b>静かに</b>ずれる。
     */
    @Test
    @DisplayName("B-78: order.setOrderStatus · markPaid 는 OrderStatusChanger 밖에서 부르지 않는다")
    void orderStatusChangesGoThroughTheChanger() throws IOException {
        Path src = repoRoot().resolve("order-service/src/main/java");
        if (!Files.isDirectory(src)) {
            return;
        }
        // statusChanger.markPaid(...) 는 바로 그 변경기 호출이다 — 제외
        // [JA] statusChanger.markPaid(...) はまさにその変更器の呼び出しだ — 除外
        Pattern call = Pattern.compile("(?<!statusChanger)\\.(setOrderStatus|markPaid)\\(");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(src)) {
            for (Path java : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                String name = java.getFileName().toString();
                if (name.equals("OrderStatusChanger.java")) {
                    continue;
                }
                String code = stripComments(Files.readString(java, StandardCharsets.UTF_8));
                Matcher m = call.matcher(code);
                while (m.find()) {
                    int line = code.substring(0, m.start()).split("\n", -1).length;
                    offenders.add(repoRoot().relativize(java) + ":" + line + " → " + m.group());
                }
            }
        }
        assertThat(offenders)
                .as("주문 상태는 OrderStatusChanger.change/markPaid 로 바꾼다 — 직접 바꾸면 order-status 이벤트가 빠진다(docs/76)")
                .isEmpty();
    }

    /**
     * B-76: 기능 플래그(docs/74) — 정의 파일 · 코드 · 매니페스트가 맞물리고, 다 쓴 플래그가 쌓이지 않는다.
     *
     * <ol>
     *   <li>{@code k8s/15-feature-flags.yaml} 의 {@code flags.json} 이 서비스가 읽는 형식 그대로 읽힌다 — 틀리면 서비스는
     *       경고 한 줄만 남기고 <b>직전 정의</b>를 쓰므로, 고친 것이 운영에 조용히 반영되지 않는다</li>
     *   <li>플래그마다 {@code metadata.owner} · {@code metadata.expires}, 그리고 만료가 지나지 않았다. 플래그는 빚이다 —
     *       날짜가 없으면 아무도 지우지 않는다. 만료되면 이 가드가 빨갛다: 코드와 함께 지우거나 날짜를 미룬다</li>
     *   <li>OpenFeature 를 쓰는 코드의 {@code static final String …FLAG… = "키"} 가 정의 파일에 있다 — 없으면 모든 평가가 FLAG_NOT_FOUND 로
     *       코드의 기본값이 되어, 비중을 올려도 아무 일도 일어나지 않는다</li>
     *   <li>정의 파일의 플래그를 코드가 쓴다 — 아무도 읽지 않는 플래그는 지운 코드의 흔적이다</li>
     *   <li>catalog 는 ConfigMap 을 <b>디렉터리로</b> 마운트하고 {@code FEATURE_FLAGS_FILE} 이 그 안을 가리킨다 —
     *       subPath 마운트는 ConfigMap 이 바뀌어도 갱신되지 않는다(재시작해야 반영 = 플래그의 의미가 없다)</li>
     *   <li>베이스 kustomization 에 들어 있다</li>
     * </ol>
     *
     * <p>[JA] B-76: 機能フラグ(docs/74)— 定義ファイル · コード · マニフェストが噛み合い、使い終わったフラグが溜まらない。
     *
     * <ol>
     *   <li>[JA] {@code k8s/15-feature-flags.yaml} の {@code flags.json} がサービスの読む形式どおりに読める — 誤っているとサービスは
     *       警告一行だけ残して<b>直前の定義</b>を使うので、直したものが本番に黙って反映されない</li>
     *   <li>フラグごとに {@code metadata.owner} · {@code metadata.expires}、そして期限が過ぎていない。フラグは負債だ —
     *       日付がなければ誰も消さない。期限が切れるとこのガードが赤くなる: コードと一緒に消すか日付を延ばす</li>
     *   <li>OpenFeature を使うコードの {@code static final String …FLAG… = "キー"} が定義ファイルにある — なければすべての評価が
     *       FLAG_NOT_FOUND でコードの既定値になり、比率を上げても何も起きない</li>
     *   <li>定義ファイルのフラグをコードが使う — 誰も読まないフラグは消したコードの痕跡だ</li>
     *   <li>catalog は ConfigMap を<b>ディレクトリとして</b>マウントし、{@code FEATURE_FLAGS_FILE} がその中を指す —
     *       subPath マウントは ConfigMap が変わっても更新されない(再起動しないと反映されない = フラグの意味がない)</li>
     *   <li>ベースの kustomization に入っている</li>
     * </ol>
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     *
     * <p>[JA] 機能フラグ(docs/74) — 定義ファイル・コード・マニフェストが噛み合い、使い終わったフラグが溜まらない。フラグごとに
     * owner ・ expires が必要で、期限切れはこのガードが赤くなる。コードが参照するキーは定義ファイルに、定義ファイルの
     * フラグはコードにある。catalog は ConfigMap を<b>ディレクトリとして</b>マウントする(subPath は更新されない)。
     */
    @Test
    @DisplayName("B-76: 기능 플래그 — 정의 파일이 읽히고, owner · 만료일이 있고, 코드 · 마운트와 맞는다")
    void featureFlagsAreConsistent() throws IOException {
        Path root = repoRoot();
        List<String> offenders = new ArrayList<>();

        String manifest = Files.readString(root.resolve("k8s/15-feature-flags.yaml"), StandardCharsets.UTF_8);
        Map<String, Object> cm = new org.yaml.snakeyaml.Yaml().load(manifest);
        @SuppressWarnings("unchecked")
        String json = (String) ((Map<String, Object>) cm.get("data")).get("flags.json");
        com.project.common.featureflag.FlagDefinitions defs = com.project.common.featureflag.FlagDefinitions.parse(json);

        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        defs.all().values().forEach(f -> {
            if (f.owner() == null || f.owner().isBlank()) {
                offenders.add(f.key() + " → metadata.owner 없음");
            }
            if (f.expires() == null) {
                offenders.add(f.key() + " → metadata.expires 없음");
            } else if (f.expires().isBefore(today)) {
                offenders.add(f.key() + " → 만료(" + f.expires() + ") — 코드와 함께 지우거나 날짜를 미룬다");
            }
        });

        Pattern constant = Pattern.compile("static\\s+final\\s+String\\s+\\w*FLAG\\w*\\s*=\\s*\"([^\"]+)\"");
        Set<String> referenced = new TreeSet<>();
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path src : modules.map(m -> m.resolve("src/main/java")).filter(Files::isDirectory).toList()) {
                try (Stream<Path> files = Files.walk(src)) {
                    sources.addAll(files.filter(x -> x.toString().endsWith(".java")).toList());
                }
            }
        }
        {
            for (Path java : sources) {
                String code = stripComments(Files.readString(java, StandardCharsets.UTF_8));
                if (!code.contains("import dev.openfeature.sdk.")) {
                    continue;   // OpenFeature 를 쓰는 파일만 — 다른 …FLAG 상수(예: 마이그레이션 표식)는 기능 플래그가 아니다 ／ [JA] OpenFeature を使うファイルだけ — 他の …FLAG 定数(例: マイグレーションの印)は機能フラグではない
                }
                Matcher m = constant.matcher(code);
                while (m.find()) {
                    referenced.add(m.group(1));
                    if (defs.get(m.group(1)) == null) {
                        offenders.add(root.relativize(java) + " → 플래그 '" + m.group(1) + "' 가 k8s/15-feature-flags.yaml 에 없다");
                    }
                }
            }
        }
        defs.all().keySet().stream().filter(k -> !referenced.contains(k))
                .forEach(k -> offenders.add("k8s/15-feature-flags.yaml → '" + k + "' 를 읽는 코드가 없다(…FLAG 상수)"));

        String catalog = Files.readString(root.resolve("k8s/41-catalog-service.yaml"), StandardCharsets.UTF_8);
        // volumeMounts 의 항목(매니페스트에서 volumes 보다 앞에 온다) — 다음 "- " 항목 전까지가 그 항목의 키들이다.
        // [JA] volumeMounts の項目(マニフェストで volumes より前に来る) — 次の "- " 項目までがその項目のキーだ。
        Matcher mount = Pattern.compile("- name: feature-flags\\n((?: +(?!- )\\S.*\\n)*)").matcher(catalog);
        Matcher mountPath = mount.find() ? Pattern.compile("mountPath: (\\S+)").matcher(mount.group(1)) : null;
        if (mountPath == null || !mountPath.find()) {
            offenders.add("k8s/41-catalog-service.yaml → feature-flags 볼륨 마운트 없음");
        } else {
            if (mount.group(1).contains("subPath:")) {
                offenders.add("k8s/41-catalog-service.yaml → feature-flags 를 subPath 로 마운트했다 — 갱신되지 않는다");
            }
            Matcher env = Pattern.compile("- name: FEATURE_FLAGS_FILE\\n\\s+value: \"([^\"]+)\"").matcher(catalog);
            if (!env.find() || !env.group(1).startsWith(mountPath.group(1) + "/")) {
                offenders.add("k8s/41-catalog-service.yaml → FEATURE_FLAGS_FILE 이 마운트 경로(" + mountPath.group(1) + ") 안을 가리키지 않는다");
            }
        }
        if (!catalog.contains("configMap:\n            name: feature-flags")) {
            offenders.add("k8s/41-catalog-service.yaml → feature-flags 볼륨이 ConfigMap feature-flags 가 아니다");
        }
        if (!Files.readString(root.resolve("k8s/kustomization.yaml"), StandardCharsets.UTF_8).contains("- 15-feature-flags.yaml")) {
            offenders.add("k8s/kustomization.yaml → 15-feature-flags.yaml 이 resources 에 없다");
        }

        assertThat(offenders).as("기능 플래그 정의 · 코드 · 매니페스트가 어긋났다(docs/74)").isEmpty();
    }

    /**
     * 주석을 지운다 — 주석 안의 예시 코드까지 위반으로 잡으면, 사고를 기록해 둔 주석이
     * 그 자체로 가드를 깨뜨린다(이 가드를 쓰면서 실제로 겪었다).
     *
     * <p>문자열 리터럴 안의 {@code //} 를 주석으로 착각하지 않도록 리터럴을 먼저 건너뛴다.
     *
     * <p>[JA] コメントを消す — コメント内のコード例まで違反として拾うと、事故を記録したコメントがそれ自体でガードを壊す(このガードを書きながら実際に経験した)。
     * 文字列リテラル内の {@code //} をコメントと誤認しないよう、リテラルを先に読み飛ばす。
     */
    private static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < src.length() && src.charAt(j) != c) {
                    j += src.charAt(j) == '\\' ? 2 : 1;
                }
                out.append(src, i, Math.min(j + 1, src.length()));
                i = j;
            } else if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                while (i < src.length() && src.charAt(i) != '\n') {
                    i++;
                }
                out.append('\n');
            } else if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
                int end = src.indexOf("*/", i + 2);
                i = end < 0 ? src.length() : end + 1;
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 로그 한 줄로 줄여 실패 메시지를 읽을 만하게 만든다. */
    // [JA] ログ 1 行に縮めて、失敗メッセージを読めるものにする。
    private static String oneLine(String snippet) {
        String flat = snippet.replaceAll("\\s+", " ").strip();
        return flat.length() > 120 ? flat.substring(0, 117) + "…" : flat;
    }

    /**
     * Spring 의 {@code PathPattern} 술어를 정규식으로 옮긴다.
     *
     * <p>⚠️ 끝이 {@code /**} 인 패턴은 <b>부모 경로 자체도 매칭한다</b> —
     * {@code /chat-service/chat/**} 는 {@code /chat-service/chat} 에도 걸린다.
     * PathPatternParser 로 실측해 확인했다. 이걸 모르고 {@code **} → {@code .*} 로만 옮기면
     * 멀쩡한 경로를 오탐으로 잡는다(STOMP 브로커 URL 이 정확히 그 모양이다).
     *
     * <p>[JA] Spring の {@code PathPattern} 述語を正規表現に移す。
     * ⚠️ 末尾が {@code /**} のパターンは<b>親パス自体にもマッチする</b> — {@code /chat-service/chat/**} は {@code /chat-service/chat} にもかかる。
     * PathPatternParser で実測して確認した。これを知らずに {@code **} → {@code .*} とだけ移すと、正常なパスを誤検知する(STOMP ブローカー URL がまさにその形だ)。
     */
    private static Pattern toRegex(String pathPattern) {
        String pattern = pathPattern;
        String tail = "";
        if (pattern.endsWith("/**")) {
            pattern = pattern.substring(0, pattern.length() - 3);
            tail = "(?:/.*)?";
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.startsWith("**", i)) {
                regex.append(".*");
                i++;
            } else if (pattern.charAt(i) == '*') {
                regex.append("[^/]*");
            } else {
                regex.append(Pattern.quote(String.valueOf(pattern.charAt(i))));
            }
        }
        return Pattern.compile(regex.append(tail).append("$").toString());
    }

    /* ── B-55: enum 컬럼의 CHECK 제약 ─────────────────────────────────────── */
    // [JA] ── B-55: enum カラムの CHECK 制約 ──

    /**
     * 🐛 <b>Stripe 결제가 영원히 NOT_PROCESSED 였다.</b>
     *
     * <p>베이스라인은 hbm2ddl 산출물이라 {@code @Enumerated(STRING)} 컬럼마다 그 시점의 enum 값으로
     * {@code check (payment_type in ('PAYPAL','CREDIT_CARD','CASH'))} 가 박혀 있다. 그 뒤 enum 에
     * STRIPE·PORTONE 을 더했는데 제약은 그대로였다. Hibernate {@code validate} 는 CHECK 를 보지
     * 않으므로 기동은 멀쩡했고, 그 값이 <b>처음 저장되는 순간</b> pay-service 가
     * {@code violates check constraint "payment_payment_type_check"} 로 죽었다 — 사가 응답이
     * 끊겨 주문이 확정되지 않았다(docs/49 §8). {@code orders.order_status} 의 REFUNDED 도 같은
     * 상태라 첫 전액 환불에서 터질 참이었다.
     *
     * <p>컴파일도, 단위 테스트도, 컨테이너 기동 테스트도 이걸 못 잡는다 — 값이 실제로 저장돼야
     * 드러난다. 그래서 소스를 대조한다: 엔티티의 문자열 enum 컬럼마다, 마이그레이션이 마지막으로
     * 정의한 CHECK 목록이 자바 enum 의 모든 상수를 담고 있어야 한다.
     *
     * <p>[JA] 🐛 <b>Stripe 決済が永遠に NOT_PROCESSED だった。</b>
     * ベースラインは hbm2ddl の産物なので、{@code @Enumerated(STRING)} カラムごとにその時点の enum 値で
     * {@code check (payment_type in ('PAYPAL','CREDIT_CARD','CASH'))} が埋め込まれている。その後 enum に STRIPE・PORTONE を足したが制約はそのままだった。
     * Hibernate の {@code validate} は CHECK を見ないので起動は正常で、その値が<b>初めて保存される瞬間</b>に pay-service が
     * {@code violates check constraint "payment_payment_type_check"} で死んだ — サーガの応答が途切れ、注文が確定しなかった(docs/49 §8)。
     * {@code orders.order_status} の REFUNDED も同じ状態で、最初の全額返金で爆発するところだった。
     * コンパイルも単体テストもコンテナ起動テストもこれを捕まえられない — 値が実際に保存されて初めて表に出る。そこでソースを突き合わせる:
     * エンティティの文字列 enum カラムごとに、マイグレーションが最後に定義した CHECK のリストが Java enum の全定数を含んでいなければならない。
     */
    /**
     * 일부러 enum 보다 좁게 건 CHECK. 여기 적힌 값은 그 컬럼에 <b>저장될 수 없는 것이 설계</b>다 —
     * 코드가 그 값을 쓰지 않는다는 뜻이지, 제약이 낡았다는 뜻이 아니다. 새로 더할 때는 이유를 적을 것.
     *
     * <p>[JA] わざと enum より狭くかけた CHECK。ここに書かれた値はそのカラムに<b>保存できないのが設計</b>だ —
     * コードがその値を書かないという意味であって、制約が古いという意味ではない。新しく足すときは理由を書くこと。
     */
    private static final Map<String, Set<String>> NARROWER_BY_DESIGN = Map.of(
            // 쿠폰 대상 행은 카테고리·상품에만 있다. 범위 ALL 은 대상 행 자체가 없다(CouponTarget 주석).
            // [JA] クーポン対象の行はカテゴリ・商品にのみある。範囲 ALL は対象行自体がない(CouponTarget のコメント)。
            "coupon-service:coupon_target.target_type", Set.of("ALL"));

    @Test
    @DisplayName("B-55: enum 컬럼의 CHECK 제약은 자바 enum 의 모든 값을 허용해야 한다 — 값을 더했으면 마이그레이션도")
    void enumCheckConstraintsMustCoverJavaEnums() throws IOException {
        Path root = repoRoot();
        Path common = root.resolve("common/src/main/java");
        List<String> offenders = new ArrayList<>();
        int checked = 0;

        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                Path java = module.resolve("src/main/java");
                Path migrations = module.resolve("src/main/resources/db/migration");
                if (!Files.isDirectory(java) || !Files.isDirectory(migrations)) {
                    continue;
                }
                Map<String, Set<String>> allowed = checkConstraintsIn(migrations);
                for (EnumColumn col : enumColumnsIn(java)) {
                    Set<String> values = allowed.get(col.table() + "." + col.column());
                    if (values == null) {
                        continue;   // 그 컬럼에는 CHECK 가 없다 — 막을 것이 없다 ／ [JA] そのカラムには CHECK がない — 止めるものがない
                    }
                    Set<String> constants = enumConstants(col.enumType(), java, common);
                    if (constants == null) {
                        continue;
                    }
                    checked++;
                    Set<String> missing = new TreeSet<>(constants);
                    missing.removeAll(values);
                    missing.removeAll(NARROWER_BY_DESIGN.getOrDefault(
                            module.getFileName() + ":" + col.table() + "." + col.column(), Set.of()));
                    if (!missing.isEmpty()) {
                        offenders.add(module.getFileName() + ": " + col.table() + "." + col.column()
                                + " 의 check 가 " + missing + " 를 허용하지 않는다 (enum "
                                + col.enumType() + ", 허용 " + values + ")");
                    }
                }
            }
        }

        assertThat(checked).as("대조할 enum 컬럼을 하나도 못 찾았다 — 파서가 깨졌다").isPositive();
        assertThat(offenders)
                .as("enum 에 값을 더했으면 그 컬럼의 CHECK 도 새 마이그레이션으로 다시 만들어야 한다. "
                        + "예: pay-service V3__payment_type_check_all_providers.sql — "
                        + "DROP CONSTRAINT IF EXISTS <table>_<column>_check 뒤에 "
                        + "ADD CONSTRAINT <같은 이름> CHECK (<column> IN (<enum 전부>)). "
                        + "베이스라인은 고치지 않는다(적용된 파일).")
                .isEmpty();
    }

    private record EnumColumn(String table, String column, String enumType) { }

    private static String stripJavaComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }

    private static String snakeCase(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }

    /** 엔티티의 {@code @Enumerated(EnumType.STRING)} 컬럼 — (테이블, 컬럼, enum 형). */
    // [JA] エンティティの {@code @Enumerated(EnumType.STRING)} カラム — (テーブル、カラム、enum 型)。
    private static List<EnumColumn> enumColumnsIn(Path javaRoot) throws IOException {
        Pattern tableName = Pattern.compile("@Table\\s*\\([^)]*?name\\s*=\\s*\"([^\"]+)\"");
        Pattern enumerated = Pattern.compile("@Enumerated\\s*\\(\\s*(?:value\\s*=\\s*)?EnumType\\.STRING\\s*\\)");
        Pattern columnName = Pattern.compile("@Column\\s*\\([^)]*?name\\s*=\\s*\"([^\"]+)\"");
        Pattern field = Pattern.compile("private\\s+(?:final\\s+)?([\\w.]+)(?:<[^>]*>)?\\s+(\\w+)\\s*[;=]");
        List<EnumColumn> result = new ArrayList<>();
        try (Stream<Path> files = Files.walk(javaRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String src = stripJavaComments(Files.readString(file, StandardCharsets.UTF_8));
                if (!src.contains("@Entity")) {
                    continue;
                }
                Matcher t = tableName.matcher(src);
                if (!t.find()) {
                    continue;
                }
                String table = t.group(1).toLowerCase();
                String[] lines = src.split("\\n");
                for (int i = 0; i < lines.length; i++) {
                    if (!enumerated.matcher(lines[i]).find()) {
                        continue;
                    }
                    String column = null;
                    // @Column 이 @Enumerated 앞에 올 수도 있다 — 직전 필드 선언(;)을 넘지 않는 범위에서.
                    // [JA] @Column が @Enumerated の前に来ることもある — 直前のフィールド宣言(;)を越えない範囲で。
                    for (int j = i - 1; j >= Math.max(0, i - 3) && !lines[j].contains(";"); j--) {
                        Matcher c = columnName.matcher(lines[j]);
                        if (c.find()) {
                            column = c.group(1);
                        }
                    }
                    for (int j = i; j < Math.min(lines.length, i + 8); j++) {
                        Matcher c = columnName.matcher(lines[j]);
                        if (c.find()) {
                            column = c.group(1);
                        }
                        Matcher f = field.matcher(lines[j]);
                        if (f.find()) {
                            String type = f.group(1);
                            type = type.substring(type.lastIndexOf('.') + 1);
                            String col = column != null ? column : snakeCase(f.group(2));
                            result.add(new EnumColumn(table, col.toLowerCase(), type));
                            break;
                        }
                    }
                }
            }
        }
        return result;
    }

    /** 자바 enum 의 상수 이름들. 소스에서 읽는다 — 서비스 모듈은 테스트 클래스패스에 없다. */
    // [JA] Java enum の定数名。ソースから読む — サービスモジュールはテストのクラスパスにない。
    private static Set<String> enumConstants(String simpleName, Path... roots) throws IOException {
        for (Path rootDir : roots) {
            Path source;
            try (Stream<Path> files = Files.walk(rootDir)) {
                source = files.filter(p -> p.getFileName().toString().equals(simpleName + ".java"))
                        .findFirst().orElse(null);
            }
            if (source == null) {
                continue;
            }
            String src = stripJavaComments(Files.readString(source, StandardCharsets.UTF_8));
            Matcher m = Pattern.compile("enum\\s+" + Pattern.quote(simpleName) + "\\b[^{]*\\{").matcher(src);
            if (!m.find()) {
                continue;
            }
            String body = src.substring(m.end());
            int semicolon = indexAtDepthZero(body, ';');
            int close = indexAtDepthZero(body, '}');
            int cut = semicolon >= 0 && (close < 0 || semicolon < close) ? semicolon : close;
            String constants = cut < 0 ? body : body.substring(0, cut);
            Set<String> names = new TreeSet<>();
            for (String part : splitAtDepthZero(constants, ',')) {
                Matcher c = Pattern.compile("^\\s*([A-Z][A-Z0-9_]*)").matcher(part);
                if (c.find()) {
                    names.add(c.group(1));
                }
            }
            return names;
        }
        return null;
    }

    /** 괄호·중괄호·문자열 밖에서 처음 나오는 {@code target} 의 위치. 없으면 -1. */
    // [JA] 括弧・波括弧・文字列の外で最初に出てくる {@code target} の位置。なければ -1。
    private static int indexAtDepthZero(String text, char target) {
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (ch == '\\') { i++; } else if (ch == '"') { inString = false; }
                continue;
            }
            if (ch == '"') { inString = true; }
            else if (ch == '(' || ch == '{') { depth++; }
            else if (ch == ')' || ch == '}') { depth--; }
            else if (ch == target && depth == 0) { return i; }
        }
        return -1;
    }

    private static List<String> splitAtDepthZero(String text, char separator) {
        List<String> parts = new ArrayList<>();
        String rest = text;
        while (true) {
            int at = indexAtDepthZero(rest, separator);
            if (at < 0) {
                parts.add(rest);
                return parts;
            }
            parts.add(rest.substring(0, at));
            rest = rest.substring(at + 1);
        }
    }

    /**
     * 마이그레이션이 정의한 {@code check (<col> in (...))} — 버전 순으로 읽어 <b>마지막 정의</b>가
     * 남는다. 키는 {@code table.column}(스키마 없이, 소문자).
     *
     * <p>[JA] マイグレーションが定義した {@code check (<col> in (...))} — バージョン順に読み、<b>最後の定義</b>が残る。
     * キーは {@code table.column}(スキーマなし、小文字)。
     */
    private static Map<String, Set<String>> checkConstraintsIn(Path migrations) throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.list(migrations)) {
            files = s.filter(p -> p.getFileName().toString().matches("V.*__.*\\.sql"))
                    .sorted(Comparator.comparing(ConfigurationGuardrailTest::migrationVersion,
                            ConfigurationGuardrailTest::compareVersions))
                    .toList();
        }
        Pattern createTable = Pattern.compile(
                "^create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?(?:\"?\\w+\"?\\.)?\"?(\\w+)\"?", Pattern.CASE_INSENSITIVE);
        Pattern alterTable = Pattern.compile(
                "^alter\\s+table\\s+(?:only\\s+)?(?:if\\s+exists\\s+)?(?:\"?\\w+\"?\\.)?\"?(\\w+)\"?", Pattern.CASE_INSENSITIVE);
        Pattern check = Pattern.compile(
                "check\\s*\\(\\s*(?:\"?\\w+\"?\\s+is\\s+null\\s+or\\s+)?\"?(\\w+)\"?\\s+in\\s*\\(([^)]*)\\)", Pattern.CASE_INSENSITIVE);
        Pattern quoted = Pattern.compile("'([^']*)'");

        Map<String, Set<String>> result = new TreeMap<>();
        for (Path file : files) {
            String sql = Files.readString(file, StandardCharsets.UTF_8)
                    .replaceAll("--[^\\n]*", "")
                    .replaceAll("\\s+", " ");
            for (String statement : sql.split(";")) {
                String s = statement.strip();
                Matcher t = createTable.matcher(s);
                if (!t.find()) {
                    t = alterTable.matcher(s);
                    if (!t.find()) {
                        continue;
                    }
                }
                String table = t.group(1).toLowerCase();
                Matcher c = check.matcher(s);
                while (c.find()) {
                    Set<String> values = new TreeSet<>();
                    Matcher v = quoted.matcher(c.group(2));
                    while (v.find()) {
                        values.add(v.group(1));
                    }
                    result.put(table + "." + c.group(1).toLowerCase(), values);
                }
            }
        }
        return result;
    }

    /** {@code V2_1__x.sql} → [2, 1]. Flyway 와 같은 순서로 비교한다. */
    // [JA] {@code V2_1__x.sql} → [2, 1]。Flyway と同じ順序で比較する。
    private static List<Integer> migrationVersion(Path file) {
        String name = file.getFileName().toString();
        String version = name.substring(1, name.indexOf("__"));
        List<Integer> parts = new ArrayList<>();
        for (String part : version.split("[._]")) {
            parts.add(Integer.parseInt(part));
        }
        return parts;
    }

    /* ── B-56: 오버레이 직접 적용 사고 ───────────────────────────────────── */
    // [JA] ── B-56: オーバーレイ直接適用の事故 ──

    /**
     * 🐛 <b>프론트엔드가 몇 주 전 버전으로 돌아갔다.</b>
     *
     * <p>설정 한 줄을 반영하려고 {@code kubectl apply -k k8s-overlays/local} 을 쳤다. 그런데 그
     * 오버레이의 {@code images:} 에는 손으로 적어 둔 {@code newTag} 가 박혀 있어서, apply 는
     * <b>전 서비스를 그 옛 태그로 되돌렸다.</b> 배포가 실패한 것도 롤백이 돈 것도 아니다 —
     * 파일에 적힌 대로 적용됐을 뿐인데, 증상은 "배포가 이상하다"로 나타나 원인을 찾는 데
     * 오래 걸렸다.
     *
     * <p>{@code ops/28-deploy.sh} 는 배포할 버전(또는 {@code --config-only} 일 때는 클러스터에서
     * 읽은 현재 버전)으로 태그를 덮어쓴 임시 오버레이를 만들어 적용하므로 이 사고가 없다.
     * 그래서 <b>태그를 고정한 오버레이에는 그 경고가 붙어 있어야 한다.</b> 경고가 없으면
     * 다음 사람이 같은 명령을 친다 — 실제로 문서가 그렇게 안내하고 있었다.
     *
     * <p>태그를 고정하지 않는 오버레이({@code external}·{@code oci})는 대상이 아니다. 그쪽은
     * 부모의 태그를 그대로 물려받으므로 직접 apply 해도 되돌릴 태그가 없다.
     *
     * <p>[JA] 🐛 <b>フロントエンドが数週間前のバージョンに戻った。</b>
     * 設定 1 行を反映しようと {@code kubectl apply -k k8s-overlays/local} を打った。ところがそのオーバーレイの {@code images:} には
     * 手書きの {@code newTag} が埋め込まれていて、apply は<b>全サービスをその古いタグに戻した。</b>デプロイが失敗したのでもロールバックが走ったのでもない —
     * ファイルに書かれたとおりに適用されただけなのに、症状は「デプロイがおかしい」として現れ、原因を探すのに長くかかった。
     * {@code ops/28-deploy.sh} はデプロイするバージョン({@code --config-only} のときはクラスターから読んだ現在のバージョン)でタグを上書きした
     * 一時オーバーレイを作って適用するので、この事故がない。だから<b>タグを固定したオーバーレイにはその警告が付いていなければならない。</b>
     * 警告がなければ次の人が同じコマンドを打つ — 実際に文書がそう案内していた。
     * タグを固定しないオーバーレイ({@code external}·{@code oci})は対象外。そちらは親のタグをそのまま受け継ぐので、直接 apply しても戻すタグがない。
     */
    @Test
    @DisplayName("B-56: 태그를 고정한 오버레이는 직접 apply 하지 말라고 적어야 한다 — 옛 버전으로 되돌린다")
    void pinnedOverlaysWarnAgainstDirectApply() throws IOException {
        Path overlays = repoRoot().resolve("k8s-overlays");
        if (!Files.exists(overlays)) {
            return;
        }
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(overlays)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                Path kustomization = dir.resolve("kustomization.yaml");
                // local/ 은 각자의 것이라 커밋되지 않는다 — 검사 대상은 저장소가 소유한 파일뿐이다.
                // [JA] local/ は各自のものでコミットされない — 検査対象はリポジトリが所有するファイルだけだ。
                if (!Files.exists(kustomization) || dir.getFileName().toString().equals("local")) {
                    continue;
                }
                String text = Files.readString(kustomization, StandardCharsets.UTF_8);
                if (!text.contains("newTag:")) {
                    continue;
                }
                if (!text.contains("ops/28-deploy.sh")) {
                    offenders.add(overlays.getFileName() + "/" + dir.getFileName()
                            + "/kustomization.yaml — newTag 를 고정하는데 ops/28 안내가 없다");
                }
            }
        }
        assertThat(offenders)
                .as("이 오버레이를 직접 apply 하면 전 서비스가 적힌 태그로 되돌아간다. "
                        + "그 경고와 ops/28-deploy.sh 로 가는 길을 파일에 적어 둘 것")
                .isEmpty();
    }

    /**
     * 설정만 반영하는 길이 실제로 존재해야 한다. 없으면 사람은 결국 {@code apply -k} 로 돌아간다 —
     * B-56 의 경고문은 "그럼 어떻게 하라는 것이냐"에 답할 수 있을 때만 지켜진다.
     *
     * <p>[JA] 設定だけを反映する手段が実際に存在しなければならない。なければ人は結局 {@code apply -k} に戻る —
     * B-56 の警告文は「ではどうしろというのか」に答えられるときだけ守られる。
     */
    @Test
    @DisplayName("B-56b: ops/28 은 이미지를 건드리지 않고 설정만 반영하는 경로를 제공해야 한다")
    void deployScriptOffersConfigOnlyPath() throws IOException {
        Path script = repoRoot().resolve("ops/28-deploy.sh");
        assertThat(script).exists();
        String text = Files.readString(script, StandardCharsets.UTF_8);

        assertThat(text).as("--config-only 옵션 파싱").contains("--config-only)");
        assertThat(text).as("--restart 옵션 파싱").contains("--restart)");
        // 버전을 사람이 적게 하면 그 순간 옛 태그가 다시 들어온다. 클러스터에서 읽어야 한다.
        // [JA] バージョンを人に書かせると、その瞬間に古いタグが再び入ってくる。クラスターから読まなければならない。
        assertThat(text).as("--config-only 는 현재 버전을 클러스터에서 읽는다")
                .contains("VERSION=\"$CURRENT_VERSION\"");
    }

    /* ── B-57: 공통 로그 설정과 마스킹 (docs/51) ─────────────────────────── */
    // [JA] ── B-57: 共通ログ設定とマスキング (docs/51) ──

    /** common 모듈을 의존하는 모듈 — 공통 logback-spring.xml 이 적용되는 곳. */
    // [JA] common モジュールに依存するモジュール — 共通 logback-spring.xml が適用される場所。
    private static List<Path> modulesUsingCommon() throws IOException {
        List<Path> modules = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(repoRoot())) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                for (String build : new String[] {"build.gradle", "build.gradle.kts"}) {
                    Path file = dir.resolve(build);
                    if (Files.exists(file) && Files.readString(file, StandardCharsets.UTF_8)
                            .matches("(?s).*project\\(\\s*['\"]:common['\"]\\s*\\).*")) {
                        modules.add(dir);
                    }
                }
            }
        }
        return modules;
    }

    /**
     * 🔒 서비스가 자기 logback 설정을 두면 <b>그쪽이 이긴다</b> — 공통 설정의 마스킹이 통째로
     * 빠지고, 이메일·전화·토큰이 다시 평문으로 찍힌다. eureka-server 가 실제로 그 상태였다
     * (자기 logback-spring.xml 이 Netflix 로거를 DEBUG 로 고정했고, 운영용이라던 파일은 이름이
     * {@code logback-psring-prd.xml} 로 오타라 아무도 읽지 않았다).
     *
     * <p>공통 설정이 패턴을 정하므로 서비스 yml 의 {@code logging.pattern.*} 도 막는다. 두면 쓰이지
     * 않는데 고친 사람은 바뀌었다고 믿는다. 레벨({@code logging.level})과 파일 이름
     * ({@code logging.file.name})은 그대로 서비스가 정한다.
     *
     * <p>[JA] 🔒 サービスが自前の logback 設定を置くと<b>そちらが勝つ</b> — 共通設定のマスキングが丸ごと抜け、メール・電話・トークンが再び平文で出力される。
     * eureka-server が実際にその状態だった(自前の logback-spring.xml が Netflix ロガーを DEBUG に固定し、運用用と称したファイルは名前が
     * {@code logback-psring-prd.xml} とタイポで誰も読んでいなかった)。
     * 共通設定がパターンを決めるので、サービス yml の {@code logging.pattern.*} も止める。置いても使われないのに、直した人は変わったと信じる。
     * レベル({@code logging.level})とファイル名({@code logging.file.name})はこれまでどおりサービスが決める。
     */
    @Test
    @DisplayName("B-57: common 을 쓰는 서비스는 자기 logback 설정도 logging.pattern 도 두지 않는다 — 마스킹이 빠진다")
    void servicesUseTheCommonLogbackConfig() throws IOException {
        List<Path> modules = modulesUsingCommon();
        assertThat(modules).as("common 을 의존하는 모듈").hasSizeGreaterThan(5);

        List<String> offenders = new ArrayList<>();
        for (Path module : modules) {
            Path resources = module.resolve("src/main/resources");
            if (!Files.isDirectory(resources)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(resources)) {
                for (Path f : files.filter(Files::isRegularFile).toList()) {
                    String name = f.getFileName().toString();
                    String rel = repoRoot().relativize(f).toString();
                    if (name.matches("(?i)(logback|log4j2).*\\.(xml|groovy)")) {
                        offenders.add(rel + " — 자기 로그 설정. 공통 설정(마스킹)을 덮는다");
                    }
                    if (name.matches("application.*\\.ya?ml")) {
                        String yml = Files.readString(f, StandardCharsets.UTF_8);
                        if (Pattern.compile("(?m)^logging:\\s*\\n(?:(?:[ \\t].*|\\s*)\\n)*?[ \\t]+pattern:")
                                .matcher(yml).find()) {
                            offenders.add(rel + " — logging.pattern 은 쓰이지 않는다(common/logback-spring.xml 이 정한다)");
                        }
                        // 공통 설정은 logging.file.name 에 JSON 을 쓴다. .log 로 두면 이름과 내용이 다르고
                        // 수집기(Alloy, */logs/*.json)가 읽지 않는다.
                        // [JA] 共通設定は logging.file.name に JSON を書く。.log にすると名前と中身が食い違い、コレクター(Alloy, */logs/*.json)が読まない。
                        Matcher file = Pattern.compile("(?m)^[ \\t]+name:\\s*(\\$\\{logging\\.file\\.path}[^\\s#]*)").matcher(yml);
                        while (file.find()) {
                            if (!file.group(1).endsWith(".json")) {
                                offenders.add(rel + " — logging.file.name 은 .json 이어야 한다: " + file.group(1));
                            }
                        }
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
    }

    /**
     * 공통 설정의 모든 텍스트 패턴은 메시지와 예외를 {@code %mask} 로 감싸야 한다. 새 appender 를
     * 더하면서 {@code %msg} 를 그대로 쓰면 그 출력으로만 평문이 샌다.
     *
     * <p>[JA] 共通設定のすべてのテキストパターンは、メッセージと例外を {@code %mask} で包まなければならない。
     * 新しい appender を足すときに {@code %msg} をそのまま使うと、その出力からだけ平文が漏れる。
     */
    @Test
    @DisplayName("B-57b: 공통 logback 설정의 모든 출력은 마스킹을 지난다 — %mask(%msg)·%mask(%wEx)")
    void commonLogbackConfigMasksEveryOutput() throws IOException {
        Path config = repoRoot().resolve("common/src/main/resources/logback-spring.xml");
        assertThat(config).exists();
        String xml = Files.readString(config, StandardCharsets.UTF_8);

        assertThat(xml).as("마스킹 변환 규칙 등록")
                .contains("com.project.common.logging.MaskingPatternConverter");

        // 패턴 값(<pattern>…</pattern> 와 property value="…")을 모두 모은다.
        // [JA] パターン値(<pattern>…</pattern> と property value="…")をすべて集める。
        List<String> patterns = new ArrayList<>();
        Matcher m = Pattern.compile("<pattern>(.*?)</pattern>|value=\"([^\"]*%(?:msg|m|message)\\b[^\"]*)\"", Pattern.DOTALL)
                .matcher(xml);
        while (m.find()) {
            patterns.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        assertThat(patterns).as("텍스트 패턴").isNotEmpty();
        for (String p : patterns) {
            if (p.startsWith("${")) {
                continue;   // 위에서 검사한 property 를 가리킨다 ／ [JA] 上で検査した property を指す
            }
            // 복합 변환자 바로 뒤의 % 는 글자로 찍힌다 — "%mask(%msg)%n" 이면 줄바꿈 대신 "%n" 이 나오고
            // 모든 줄이 한 줄로 붙는다(운영에서 실제로 그랬다). 빈 옵션 {} 로 닫아야 한다.
            // [JA] 複合変換子の直後の % は文字として出力される — "%mask(%msg)%n" だと改行の代わりに "%n" が出て、
            //      すべての行が 1 行につながる(運用で実際にそうなった)。空のオプション {} で閉じる必要がある。
            assertThat(p).as("%mask(...) 바로 뒤에 % 가 오면 글자로 찍힌다 — {} 로 닫을 것: " + p)
                    .doesNotContainPattern("%mask\\([^)]*\\)%");
            String bare = p.replaceAll("%mask\\(%(?:msg|wEx|ex)\\)(?:\\{\\})?", "");
            assertThat(bare).as("가리지 않은 메시지·예외가 남았다: " + p)
                    .doesNotContainPattern("%(?:msg|m|message)\\b")
                    .doesNotContainPattern("%(?:wEx|ex|exception|throwable)\\b");
            assertThat(p).as("예외도 감싸야 한다(예외 메시지에 이메일이 섞인다): " + p).contains("%mask(%wEx)");
        }

        // JSON 인코더가 있다면 전부 마스커를 달아야 한다(docs/51 3단계).
        // [JA] JSON エンコーダーがあるなら、すべてにマスカーを付けなければならない(docs/51 3 段階)。
        int encoders = xml.split("LogstashEncoder", -1).length - 1;
        int maskers = xml.split("com.project.common.logging.SensitiveValueMasker", -1).length - 1;
        assertThat(maskers).as("LogstashEncoder 마다 SensitiveValueMasker").isEqualTo(encoders);
    }

    /**
     * 로그 수집기(Alloy)는 저장소 전체가 아니라 모듈마다 {@code logs} 디렉터리만 읽기 전용으로 붙인다
     * (루트를 통째로 붙이면 gitignore 된 비밀 파일까지 컨테이너에 보인다). 그래서 서비스를 하나 더하면
     * compose 에도 한 줄을 더해야 한다 — 잊으면 그 서비스의 로그만 Grafana 에 <b>조용히</b> 없다.
     *
     * <p>[JA] ログコレクター(Alloy)はリポジトリ全体ではなく、モジュールごとの {@code logs} ディレクトリだけを読み取り専用でマウントする
     * (ルートを丸ごとマウントすると gitignore された秘密ファイルまでコンテナから見える)。そのためサービスを一つ足したら
     * compose にも 1 行足さなければならない — 忘れるとそのサービスのログだけが Grafana に<b>黙って</b>ない。
     */
    @Test
    @DisplayName("B-58: 로그를 쓰는 모든 모듈의 logs 디렉터리가 Alloy 에 읽기 전용으로 붙어 있다")
    void everyModuleLogDirIsCollected() throws IOException {
        Path compose = repoRoot().resolve("docker-compose-observability.yml");
        assertThat(compose).exists();
        String text = Files.readString(compose, StandardCharsets.UTF_8);

        assertThat(text).as("저장소 루트를 통째로 붙이지 않는다 — 비밀 파일이 보인다")
                .doesNotContainPattern("(?m)^\\s+-\\s+\\./?:/var/log/ecommerce");

        List<String> missing = new ArrayList<>();
        for (Path module : modulesUsingCommon()) {
            String name = module.getFileName().toString();
            if (!Files.exists(module.resolve("src/main/resources"))) {
                continue;
            }
            String mount = "./" + name + "/logs:/var/log/ecommerce/" + name + "/logs:ro";
            if (!text.contains(mount)) {
                missing.add(name + " — docker-compose-observability.yml 의 alloy volumes 에: - " + mount);
            }
        }
        assertThat(missing).isEmpty();

        String alloy = Files.readString(repoRoot().resolve("observability/alloy-config.alloy"), StandardCharsets.UTF_8);
        assertThat(alloy).as("Alloy 가 읽는 경로").contains("/var/log/ecommerce/*/logs/*.json");
    }

    /**
     * k3s 파드의 추적이 노드의 OTel Collector 에 가야 한다 (docs/51 §4d, docs/63).
     *
     * <p>{@code management.otlp.tracing.endpoint} 의 기본값 {@code localhost:4318} 은 파드 안에서는
     * <b>파드 자신</b>이라, 설정을 안 넣으면 추적은 조용히 버려진다 — 오류도 없다(Zipkin 시절 :9411 에서 실제로 겪었다).
     * 그래서 공통 설정을 쓰는 서비스의 Deployment 는 노드 IP 를 downward API 로 받아({@code status.hostIP}) 그 노드의
     * Collector 로 보내야 한다. {@code $(HOST_IP)} 는 <b>앞에 정의된</b> 변수만 풀리므로 순서도 본다.
     *
     * <p>[JA] k3s ポッドのトレースはノードの OTel Collector に届かなければならない(docs/51 §4d, docs/63)。
     * {@code management.otlp.tracing.endpoint} のデフォルト {@code localhost:4318} はポッド内では<b>ポッド自身</b>なので、
     * 設定を入れないとトレースは黙って捨てられる — エラーもない(Zipkin 時代の :9411 で実際に経験した)。
     * そこで共通設定を使うサービスの Deployment は、ノード IP を downward API で受け取り({@code status.hostIP})そのノードの Collector に送らなければならない。
     * {@code $(HOST_IP)} は<b>前に定義された</b>変数しか展開されないので順序も見る。
     */
    @Test
    @DisplayName("B-59: 서비스 Deployment 는 OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 를 노드 IP 로 받는다 — 기본값 localhost 는 파드 자신이다")
    void servicesSendTracesToTheNodeCollector() throws IOException {
        // 공통 설정(application-common.yml)을 쓰지 않는 것 — 추적을 보낼 이유가 없다(하트비트 소음).
        // [JA] 共通設定(application-common.yml)を使わないもの — トレースを送る理由がない(ハートビートのノイズ)。
        Set<String> exempt = Set.of("discovery-service", "config-server");
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> files = Files.list(repoRoot().resolve("k8s"))) {
            for (Path f : files.filter(p -> p.getFileName().toString().matches("\\d+-.*\\.yaml")).sorted().toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                Matcher app = Pattern.compile("name: SPRING_APPLICATION_NAME\\s*\\n\\s*value: \"([^\"]+)\"").matcher(text);
                if (!app.find() || exempt.contains(app.group(1))) {
                    continue;
                }
                checked++;
                String rel = repoRoot().relativize(f).toString();
                int hostIp = text.indexOf("fieldPath: status.hostIP");
                int otlp = text.indexOf("name: OTEL_EXPORTER_OTLP_TRACES_ENDPOINT");
                if (hostIp < 0 || otlp < 0) {
                    offenders.add(rel + " — HOST_IP(status.hostIP)·OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 가 없다");
                } else if (hostIp > otlp) {
                    offenders.add(rel + " — HOST_IP 가 OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 보다 뒤에 있다($(HOST_IP) 가 풀리지 않는다)");
                } else if (!text.contains("value: \"http://$(HOST_IP):4318/v1/traces\"")) {
                    offenders.add(rel + " — OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 가 노드의 Collector(:4318/v1/traces)를 가리키지 않는다");
                }
                if (text.contains("ZIPKIN_ENDPOINT")) {
                    offenders.add(rel + " — ZIPKIN_ENDPOINT 가 남아 있다(Zipkin 은 없다 — docs/63)");
                }
            }
        }
        assertThat(checked).as("검사한 서비스 Deployment").isGreaterThanOrEqualTo(11);
        assertThat(offenders).isEmpty();
    }

    /**
     * 추적은 OTLP → Collector 한 길뿐이다 (docs/63).
     *
     * <p>Brave · Zipkin 에서 OpenTelemetry 로 옮겼다. 반쯤 되돌아가면(한 서비스만 Brave 의존성 · zipkin 설정) 그 서비스의
     * 추적만 조용히 사라지고, 전파 형식이 섞이면 서비스 사이에서 추적이 끊긴다. 또 공유 설정의 자리표시자 이름과
     * 매니페스트의 환경 변수 이름이 어긋나면 파드는 기본값(localhost)으로 보낸다. 관측 스택 쪽은 Collector 의 OTLP
     * 포트가 파드에서 닿아야 하고(루프백이면 안 된다), Jaeger UI 는 루프백에만 있어야 한다(공개 금지).
     *
     * <p>[JA] トレースは OTLP → Collector の一本道だけだ(docs/63)。
     * Brave · Zipkin から OpenTelemetry に移した。半分戻ると(一つのサービスだけ Brave 依存 · zipkin 設定)そのサービスのトレースだけが黙って消え、
     * 伝播形式が混ざるとサービス間でトレースが途切れる。また共有設定のプレースホルダー名とマニフェストの環境変数名がずれると、ポッドはデフォルト(localhost)に送る。
     * 観測スタック側は Collector の OTLP ポートがポッドから届かなければならず(ループバックではいけない)、Jaeger UI はループバックにだけあるべきだ(公開禁止)。
     */
    @Test
    @DisplayName("B-71: 추적은 OTLP → Collector 한 길 — Brave·Zipkin 잔재 없음, 자리표시자 = 매니페스트 변수, 포트 노출 범위")
    void tracingGoesThroughOtlpCollectorOnly() throws IOException {
        List<String> offenders = new ArrayList<>();

        String common = Files.readString(repoRoot().resolve("common/src/main/resources/application-common.yml"),
                StandardCharsets.UTF_8);
        if (!common.contains("${OTEL_EXPORTER_OTLP_TRACES_ENDPOINT:")) {
            offenders.add("application-common.yml — management.otlp.tracing.endpoint 가 OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 를 읽지 않는다");
        }

        try (Stream<Path> files = Files.walk(repoRoot(), 5)) {
            for (Path f : files.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/build/") && !p.toString().contains("/bin/") && !p.toString().contains("/node_modules/")
                            && !p.toString().contains("/.gradle/"))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.equals("build.gradle") || (n.startsWith("application") && n.endsWith(".yml"));
                    }).sorted().toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                String rel = repoRoot().relativize(f).toString();
                if (text.contains("micrometer-tracing-bridge-brave") || text.contains("zipkin-reporter")) {
                    offenders.add(rel + " — Brave/Zipkin 의존성");
                }
                if (Pattern.compile("(?m)^\\s*zipkin:\\s*$").matcher(text).find() || text.contains("ZIPKIN_ENDPOINT")) {
                    offenders.add(rel + " — zipkin 설정");
                }
            }
        }

        String compose = Files.readString(repoRoot().resolve("docker-compose-observability.yml"), StandardCharsets.UTF_8);
        // 클러스터 · 에이전트가 노드 IP 로 닿아야 하는 둘은 모든 인터페이스에 — VCN 보안 목록이 바깥을 막는다(22번만).
        // [JA] クラスター · エージェントがノード IP で届く必要のある二つは全インターフェースに — VCN のセキュリティリストが外を塞ぐ(22 番だけ)。
        if (!compose.contains("- \"4318:4318\"")) {
            offenders.add("docker-compose-observability.yml — otel-collector 의 4318 이 모든 인터페이스에 열려 있지 않다(파드가 노드 IP 로 보낸다)");
        }
        if (!compose.contains("- \"9090:9090\"")) {
            offenders.add("docker-compose-observability.yml — Prometheus 9090(remote write 수신)이 모든 인터페이스에 열려 있지 않다(metrics-agent 가 노드 IP 로 보낸다, B-95)");
        }
        // 🔒 나머지 관측 UI · 수신 포트는 운영자만 본다(ssh -L) — 루프백에만. 공개하면 VCN 방화벽 한 겹에만 기댄다(보안 점검 2026-11-21).
        //    같은 컨테이너끼리는 compose 망의 서비스 이름으로 닿으므로(alertmanager:9093 · loki:3100 · alloy:12345) 공개 포트가 필요 없다.
        // [JA] 他の観測ポートは運用者だけ(ssh -L)。コンテナ間は compose 網のサービス名で届くので公開ポートは要らない。
        for (String p : List.of("16686:16686", "13133:13133", "3001:3000", "9093:9093", "3100:3100", "12345:12345")) {
            if (!compose.contains("- \"127.0.0.1:" + p + "\"")) {
                offenders.add("docker-compose-observability.yml — 관측 포트 " + p + " 는 127.0.0.1 에만 연다(운영자는 ssh -L)");
            }
        }
        if (compose.contains("openzipkin/zipkin")) {
            offenders.add("docker-compose-observability.yml — Zipkin 서비스가 남아 있다");
        }
        // 🔒 운영 덧씌우기의 Grafana 관리자 비밀번호는 observability/secrets/ 의 파일에서 읽는다(Alertmanager 웹훅과 같은 자리) —
        //    기본값 admin 으로 뜨지 않게(보안 점검 2026-11-21). 파일이 없으면 Grafana 가 뜨지 않는다.
        // [JA] 本番オーバーレイの Grafana 管理者パスワードは observability/secrets/ のファイルから読む — 既定値 admin で起動しないように。ファイルがなければ Grafana は起動しない。
        String oci = Files.readString(repoRoot().resolve("docker-compose-observability.oci.yml"), StandardCharsets.UTF_8);
        if (!oci.contains("GF_SECURITY_ADMIN_PASSWORD__FILE=")) {
            offenders.add("docker-compose-observability.oci.yml — 운영 Grafana 비밀번호가 파일(__FILE)이 아니다 — admin/admin 으로 뜰 수 있다");
        }
        if (!oci.contains("./observability/secrets:/etc/grafana/secrets:ro")) {
            offenders.add("docker-compose-observability.oci.yml — 운영 Grafana 에 observability/secrets 마운트가 없다(__FILE 이 읽을 파일)");
        }
        // __FILE 을 쓸 때는 기본 파일의 평문 GF_SECURITY_ADMIN_PASSWORD 를 빈 값으로 덮어야 한다 — 둘 다 set 이면 Grafana 가
        // "exclusive" 로 기동을 거부한다(2026-11-21 운영에서 crash loop). 빈 값 override 가 compose 병합으로 평문을 끈다.
        // [JA] __FILE を使うときは既定ファイルの平文 GF_SECURITY_ADMIN_PASSWORD を空で上書きする — 両方 set だと Grafana が起動を拒否する(2026-11-21 本番で crash loop)。
        if (!Pattern.compile("(?m)GF_SECURITY_ADMIN_PASSWORD=\\s*$").matcher(oci).find()) {
            offenders.add("docker-compose-observability.oci.yml — __FILE 과 함께 평문 GF_SECURITY_ADMIN_PASSWORD 를 빈 값으로 덮지 않았다 — Grafana 가 둘 다 set 이라 뜨지 않는다");
        }
        assertThat(offenders).isEmpty();
    }

    /**
     * 꼬리 샘플링과 RED 지표의 순서, 그리고 추적 보관 (docs/63 §5).
     *
     * <ul>
     *   <li>span_metrics 는 샘플링 <b>앞</b>의 스팬 전부로 센다. 샘플링 뒤로 옮기면 정상 요청은 10% 만, 오류는 전부 남아
     *       호출 수는 10% 로 줄고 오류율은 몇 배로 부풀려진다 — 대시보드도 경보도 거짓말을 한다.</li>
     *   <li>서비스의 머리 샘플링은 1.0 이어야 한다. 낮추면 Collector 가 보기도 전에 버려져 오류 추적이 사라진다.</li>
     *   <li>Jaeger 저장은 볼륨에 남는 badger 다 — 메모리로 되돌리면 재시작마다 추적이 사라진다.</li>
     * </ul>
     *
     * <p>[JA] テールサンプリングと RED メトリクスの順序、そしてトレースの保管(docs/63 §5)。
     * <ul>
     *   <li>span_metrics はサンプリング<b>前</b>のスパン全部で数える。サンプリングの後ろに移すと正常リクエストは 10% だけ、エラーは全部残り、
     *       呼び出し数は 10% に減ってエラー率は何倍にも膨らむ — ダッシュボードもアラートも嘘をつく。</li>
     *   <li>サービスのヘッドサンプリングは 1.0 でなければならない。下げると Collector が見る前に捨てられ、エラーのトレースが消える。</li>
     *   <li>Jaeger の保存はボリュームに残る badger だ — メモリに戻すと再起動のたびにトレースが消える。</li>
     * </ul>
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-72: RED 는 꼬리 샘플링 앞에서 세고, 서비스는 전부 보내며(1.0), Jaeger 는 볼륨에 저장한다")
    void tailSamplingAfterSpanMetricsAndPersistentTraces() throws IOException {
        List<String> offenders = new ArrayList<>();
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();

        Map<String, Object> collector = yaml.load(Files.readString(
                repoRoot().resolve("observability/otel-collector.yml"), StandardCharsets.UTF_8));
        Map<String, Map<String, List<String>>> pipelines = (Map<String, Map<String, List<String>>>)
                ((Map<String, Object>) collector.get("service")).get("pipelines");
        boolean sampled = false;
        boolean metered = false;
        for (Map.Entry<String, Map<String, List<String>>> p : pipelines.entrySet()) {
            if (!p.getKey().startsWith("traces")) {
                continue;
            }
            List<String> processors = p.getValue().getOrDefault("processors", List.of());
            List<String> exporters = p.getValue().getOrDefault("exporters", List.of());
            boolean samples = processors.stream().anyMatch(x -> x.startsWith("tail_sampling"));
            boolean meters = exporters.stream().anyMatch(x -> x.startsWith("span_metrics"));
            sampled |= samples;
            metered |= meters;
            if (samples && meters) {
                offenders.add("otel-collector.yml " + p.getKey() + " — 샘플링한 스팬으로 RED 를 센다(span_metrics 는 샘플링 앞 파이프라인에)");
            }
            if (samples && exporters.stream().noneMatch(x -> x.contains("jaeger"))) {
                offenders.add("otel-collector.yml " + p.getKey() + " — 샘플링한 추적이 Jaeger 로 가지 않는다");
            }
            if (meters && processors.stream().anyMatch(x -> x.startsWith("tail_sampling") || x.startsWith("probabilistic"))) {
                offenders.add("otel-collector.yml " + p.getKey() + " — span_metrics 앞에 샘플링이 있다");
            }
        }
        if (!sampled) {
            offenders.add("otel-collector.yml — 꼬리 샘플링(tail_sampling) 파이프라인이 없다");
        }
        if (!metered) {
            offenders.add("otel-collector.yml — span_metrics 로 가는 traces 파이프라인이 없다");
        }

        String configmap = Files.readString(repoRoot().resolve("k8s/10-configmap.yaml"), StandardCharsets.UTF_8);
        if (!configmap.contains("TRACING_SAMPLING_PROBABILITY: \"1.0\"")) {
            offenders.add("k8s/10-configmap.yaml — TRACING_SAMPLING_PROBABILITY 는 1.0(샘플링은 Collector 가 한다)");
        }

        Map<String, Object> jaeger = yaml.load(Files.readString(
                repoRoot().resolve("observability/jaeger.yml"), StandardCharsets.UTF_8));
        Map<String, Object> ext = (Map<String, Object>) jaeger.get("extensions");
        String traceStore = (String) ((Map<String, Object>) ((Map<String, Object>) ext.get("jaeger_query")).get("storage")).get("traces");
        Map<String, Object> backends = (Map<String, Object>) ((Map<String, Object>) ext.get("jaeger_storage")).get("backends");
        Map<String, Object> backend = (Map<String, Object>) backends.get(traceStore);
        if (backend == null || !backend.containsKey("badger")
                || Boolean.TRUE.equals(((Map<String, Object>) backend.get("badger")).get("ephemeral"))) {
            offenders.add("observability/jaeger.yml — 추적 저장이 영구(badger, ephemeral: false)가 아니다");
        }
        String compose = Files.readString(repoRoot().resolve("docker-compose-observability.yml"), StandardCharsets.UTF_8);
        if (!compose.contains("- jaeger-data:/badger")) {
            offenders.add("docker-compose-observability.yml — Jaeger 의 /badger 가 볼륨에 붙어 있지 않다(재생성하면 사라진다)");
        }
        assertThat(offenders).isEmpty();
    }

    /**
     * B-105: 서비스 메서드마다의 실행 시간 로그 애스펙트는 기본 끔 — {@code @ConditionalOnProperty(name = "EXECUTION_TIME_LOG_ENABLED",
     * havingValue = "true")}(값이 없으면 빈이 없다), 매니페스트는 그 변수를 켜 두지 않는다.
     *
     * <p>2026-10-23 실습 CPU 프로파일(docs/83 §5): 일곱 서비스에 똑같이 있던 이 애스펙트가 서비스 패키지의 모든 메서드 호출마다 INFO 한 줄을
     * 써 catalog CPU 의 7.9% 였다. 실행 시간은 추적(B-72) · HTTP 지표에 남는다.
     *
     * <p>[JA] B-105: サービスメソッドごとの実行時間ログのアスペクトは既定オフ — {@code @ConditionalOnProperty(name = "EXECUTION_TIME_LOG_ENABLED",
     * havingValue = "true")}(値がなければ Bean がない)、マニフェストはその変数をオンにしておかない。
     *
     * <p>[JA] 2026-10-23 実習 CPU プロファイル(docs/83 §5): 七つのサービスに同じようにあったこのアスペクトが、サービスパッケージの全メソッド
     * 呼び出しごとに INFO を一行書き、catalog CPU の 7.9% だった。実行時間は追跡(B-72)· HTTP 指標に残る。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     *
     * <p>[JA] サービスメソッドごとの実行時間ログのアスペクトは既定オフ — 全メソッド呼び出しで INFO を書き catalog CPU の 7.9% だった。
     */
    @Test
    @DisplayName("B-105: 메서드마다의 실행 시간 로그(애스펙트)는 기본 끔 — EXECUTION_TIME_LOG_ENABLED=true 일 때만 빈이 생긴다")
    void executionTimeLoggingAspectsAreOptIn() throws IOException {
        List<String> offenders = new java.util.ArrayList<>();
        int seen = 0;
        try (Stream<Path> files = Files.walk(repoRoot(), 12)) {
            for (Path f : files.filter(Files::isRegularFile)
                    .filter(f -> f.toString().replace('\\', '/').matches(".*/src/main/java/.*\\.java"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/")).toList()) {
                String src = Files.readString(f, StandardCharsets.UTF_8);
                if (!src.contains("@Aspect") || !src.contains("executed in")) {
                    continue;
                }
                seen++;
                if (!src.contains("@ConditionalOnProperty(name = \"EXECUTION_TIME_LOG_ENABLED\", havingValue = \"true\")")
                        || src.contains("matchIfMissing = true")) {
                    offenders.add(repoRoot().relativize(f) + " — 기본으로 켜져 있다(모든 서비스 메서드 호출마다 로그 한 줄)");
                }
            }
        }
        for (String dir : List.of("k8s", "k8s-overlays")) {
            try (Stream<Path> files = Files.walk(repoRoot().resolve(dir))) {
                for (Path f : files.filter(Files::isRegularFile).filter(f -> f.toString().matches(".*\\.ya?ml")).toList()) {
                    if (Files.readString(f, StandardCharsets.UTF_8).contains("EXECUTION_TIME_LOG_ENABLED")) {
                        offenders.add(repoRoot().relativize(f) + " — 매니페스트가 실행 시간 로그를 켜 둔다");
                    }
                }
            }
        }
        assertThat(seen).as("실행 시간 로그 애스펙트(일곱 서비스)").isGreaterThanOrEqualTo(7);
        assertThat(offenders).isEmpty();
    }

    /**
     * B-104: Hikari 커넥션 누수 감지는 기본 끔 — 모든 서비스 yml 의 {@code leak-detection-threshold} 는 {@code ${DB_LEAK_DETECTION_MS:0}},
     * 매니페스트(k8s · 오버레이)는 그 변수를 켜 두지 않는다. 의심될 때만 그 파드에 잠깐 켠다.
     *
     * <p>2026-10-23 실습 CPU 프로파일(capacity-steps 300 단계, ops/58 · docs/83 §5): catalog CPU 의 3.9% 가 누수 감지였다 — 켜 두면
     * Hikari 는 커넥션을 빌릴 때마다 {@code ProxyLeakTask} 를 만들며 스택 추적을 담은 예외를 하나씩 만든다. 2026-10-19 에 아홉 서비스
     * 모두 20초로 켰다. 끝나지 않는 읽기(죽은 연결)는 이제 소켓 상한이 끊는다(catalog {@code socketTimeout}).
     *
     * <p>[JA] B-104: Hikari の接続リーク検出は既定オフ — 全サービス yml の {@code leak-detection-threshold} は {@code ${DB_LEAK_DETECTION_MS:0}}、
     * マニフェスト(k8s · オーバーレイ)はその変数をオンにしておかない。疑わしいときだけその Pod で一時的に有効にする。
     *
     * <p>[JA] 2026-10-23 実習 CPU プロファイル(capacity-steps 300 段階、ops/58 · docs/83 §5): catalog CPU の 3.9% がリーク検出だった — 有効だと
     * Hikari は接続を借りるたびに {@code ProxyLeakTask} を作り、スタックトレースを含む例外を一つずつ作る。2026-10-19 に九つのサービス
     * すべてで 20 秒に設定していた。終わらない読み取り(死んだ接続)は今はソケット上限が切る(catalog {@code socketTimeout})。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     *
     * <p>[JA] Hikari のリーク検出は既定オフ — 有効だと接続を借りるたびにスタックトレース付きの例外を作る(catalog CPU の 3.9%)。
     */
    @Test
    @DisplayName("B-104: Hikari 누수 감지는 기본 끔(${DB_LEAK_DETECTION_MS:0}) — 켜 두면 커넥션을 빌릴 때마다 예외 하나(catalog CPU 3.9%)")
    void hikariLeakDetectionIsOffByDefault() throws IOException {
        List<String> offenders = new java.util.ArrayList<>();
        int seen = 0;
        try (Stream<Path> files = Files.walk(repoRoot(), 6)) {
            for (Path f : files.filter(Files::isRegularFile)
                    .filter(f -> f.toString().replace('\\', '/').matches(".*/src/main/resources/[^/]*\\.ya?ml"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/") && !f.toString().contains("/node_modules/")).toList()) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    String t = line.strip();
                    if (t.startsWith("leak-detection-threshold:")) {
                        seen++;
                        if (!t.equals("leak-detection-threshold: ${DB_LEAK_DETECTION_MS:0}")) {
                            offenders.add(repoRoot().relativize(f) + " — " + t);
                        }
                    }
                }
            }
        }
        for (String dir : List.of("k8s", "k8s-overlays")) {
            try (Stream<Path> files = Files.walk(repoRoot().resolve(dir))) {
                for (Path f : files.filter(Files::isRegularFile).filter(f -> f.toString().matches(".*\\.ya?ml")).toList()) {
                    if (Files.readString(f, StandardCharsets.UTF_8).contains("DB_LEAK_DETECTION_MS")) {
                        offenders.add(repoRoot().relativize(f) + " — 매니페스트가 누수 감지를 켜 둔다");
                    }
                }
            }
        }
        assertThat(seen).as("서비스 yml 의 누수 감지 줄(아홉 서비스 · catalog 는 풀 둘)").isGreaterThanOrEqualTo(10);
        assertThat(offenders).isEmpty();
    }

    /**
     * B-103: 부하를 앞에서 받는 서비스의 liveness 는 "응답을 아예 못 하는" 상태만 잡는다 — 프로브 상한 5초 이상 · 한 번도 답하지
     * 못한 시간(주기 × 실패 횟수) 60초 이상. readiness 상한도 기본값(1초)보다 길다.
     *
     * <p>2026-10-22 실습 용량 측정(초당 ~1,500 요청, 게이트웨이 3개 = HPA 최대): 게이트웨이 p95 가 4 ~ 7초인 동안 한 파드가 8번
     * 다시 시작했다. 프로브는 손님 요청과 같은 이벤트 루프 · 같은 1 코어로 답하므로 기본 상한(1초 · 3번)이면 CPU 가 찬 45초 만에
     * 살아 있는 파드가 죽고, 다시 뜨는 동안 남은 파드가 부하를 다 받아 더 막힌다. 목록은 지금 게이트웨이뿐 — 다른 서비스도
     * 같은 기본값이라, 같은 일을 확인하면 여기에 더한다.
     *
     * <p>[JA] 負荷を前で受けるサービスの liveness は「まったく答えられない」状態だけを捕まえる — 上限 5 秒以上 · 無応答 60 秒以上。
     *      既定(1 秒 · 3 回)だと CPU 飽和の 45 秒で生きている Pod が再起動され、残りがさらに詰まった(2026-10-22 実習)。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-103: 게이트웨이의 liveness 는 부하 중 늦은 응답으로 죽이지 않는다(상한 ≥ 5초 · 무응답 ≥ 60초) · readiness 상한 > 1초")
    void frontTierProbesTolerateSaturation() throws IOException {
        Map<String, String> manifests = Map.of("gateway-server", "k8s/31-gateway-server.yaml");
        for (Map.Entry<String, String> e : manifests.entrySet()) {
            Map<String, Object> container = null;
            for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(repoRoot().resolve(e.getValue()), StandardCharsets.UTF_8))) {
                if (doc instanceof Map<?, ?> d && "Deployment".equals(d.get("kind"))) {
                    Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) d.get("spec")).get("template")).get("spec");
                    for (Map<String, Object> c : (List<Map<String, Object>>) spec.get("containers")) {
                        if (e.getKey().equals(c.get("name"))) {
                            container = c;
                        }
                    }
                }
            }
            assertThat(container).as(e.getValue() + " 의 컨테이너 " + e.getKey()).isNotNull();
            Map<String, Object> live = (Map<String, Object>) container.get("livenessProbe");
            Map<String, Object> ready = (Map<String, Object>) container.get("readinessProbe");
            int liveTimeout = ((Number) live.getOrDefault("timeoutSeconds", 1)).intValue();
            int livePeriod = ((Number) live.getOrDefault("periodSeconds", 10)).intValue();
            int liveFailures = ((Number) live.getOrDefault("failureThreshold", 3)).intValue();
            assertThat(liveTimeout).as(e.getKey() + ": liveness 상한(초) — 기본 1초면 CPU 가 찬 동안 살아 있는 파드를 죽인다(B-103)")
                    .isGreaterThanOrEqualTo(5);
            assertThat(livePeriod * liveFailures).as(e.getKey() + ": liveness 가 죽이기까지 무응답 시간(주기 × 실패 횟수, 초)")
                    .isGreaterThanOrEqualTo(60);
            assertThat(String.valueOf(((Map<String, Object>) live.get("httpGet")).get("path")))
                    .as(e.getKey() + ": liveness 는 외부 의존을 보지 않는 그룹").isEqualTo("/actuator/health/liveness");
            assertThat(((Number) ready.getOrDefault("timeoutSeconds", 1)).intValue())
                    .as(e.getKey() + ": readiness 상한(초) — 1초면 포화된 파드가 모두 빠져 앞단이 모든 요청에 503").isGreaterThan(1);
        }
    }

    /**
     * B-102: 꼬리 샘플링에서 "오류 추적" · "느린 추적" 을 남기는 정책은 초당 스팬 상한(rate_limiting)과 함께다 — 상한 없는
     * {@code status_code} · {@code latency} 정책이 맨 위에 있으면 안 된다.
     *
     * <p>2026-10-22 실습 용량 측정: 오류가 117만 건 나자 그 추적이 모두 저장돼 Jaeger 볼륨이 12G 로 관측 VM 디스크(19G)를 채웠고,
     * Jaeger 는 재시작을 되풀이하고 Grafana 는 저장소에 쓰지 못했다 — 장애가 가장 클 때 관측이 먼저 멈춘다. 시스템이 무너지면
     * 거의 모든 요청이 느려지므로 느린 추적도 같다. 오류 수 · 오류율은 샘플링 앞의 span_metrics 가 전부 센다(B-72). 실제 Collector 로
     * 남는 수를 세는 시험은 {@code TailSamplingBudgetTest}(컨테이너).
     *
     * <p>[JA] テールサンプリングで「エラー」·「遅い」トレースを残すポリシーは毎秒スパン上限(rate_limiting)と一緒 — 上限のない
     *      status_code · latency ポリシーを最上位に置かない。エラーの嵐が Jaeger のディスクを埋めた(2026-10-22 実習)。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-102: 꼬리 샘플링의 오류 · 느린 추적 정책은 초당 스팬 상한과 함께다 — 오류 폭주가 추적 저장소를 채우지 않는다")
    void tailSamplingErrorAndSlowPoliciesAreRateLimited() throws IOException {
        Map<String, Object> collector = new org.yaml.snakeyaml.Yaml().load(Files.readString(
                repoRoot().resolve("observability/otel-collector.yml"), StandardCharsets.UTF_8));
        Map<String, Object> tail = (Map<String, Object>) ((Map<String, Object>) collector.get("processors")).get("tail_sampling");
        List<Map<String, Object>> policies = (List<Map<String, Object>>) tail.get("policies");
        Pattern envDefault = Pattern.compile("\\$\\{env:[A-Z_]+:-(\\d+)}|^(\\d+)$");
        Set<String> capped = new TreeSet<>();
        List<String> uncapped = new java.util.ArrayList<>();
        for (Map<String, Object> policy : policies) {
            String type = String.valueOf(policy.get("type"));
            if (type.equals("status_code") || type.equals("latency")) {
                uncapped.add(policy.get("name") + "(" + type + ")");
                continue;
            }
            if (!type.equals("and")) {
                continue;
            }
            List<Map<String, Object>> subs = (List<Map<String, Object>>) ((Map<String, Object>) policy.get("and")).get("and_sub_policy");
            Set<String> subTypes = new TreeSet<>();
            subs.forEach(sp -> subTypes.add(String.valueOf(sp.get("type"))));
            if (!subTypes.contains("status_code") && !subTypes.contains("latency")) {
                continue;
            }
            // 상한이 먼저 오면 and 가 그 자리에서 모든 추적의 몫을 쓴다 — 조건이 먼저, 상한은 마지막
            // [JA] 上限が先に来ると and がその場ですべてのトレースの枠を使い切る — 条件が先、上限は最後
            assertThat(String.valueOf(subs.get(subs.size() - 1).get("type"))).as(policy.get("name") + ": 상한은 마지막 하위 정책")
                    .isEqualTo("rate_limiting");
            Object perSec = ((Map<String, Object>) subs.get(subs.size() - 1).get("rate_limiting")).get("spans_per_second");
            Matcher m = envDefault.matcher(String.valueOf(perSec).trim());
            assertThat(m.find()).as(policy.get("name") + ": spans_per_second 는 숫자 또는 ${env:X:-숫자} — " + perSec).isTrue();
            int n = Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2));
            assertThat(n).as(policy.get("name") + ": 초당 스팬 상한(기본값)").isBetween(1, 1000);
            subTypes.stream().filter(t -> t.equals("status_code") || t.equals("latency")).forEach(capped::add);
        }
        assertThat(uncapped).as("상한 없는 오류 · 느린 추적 정책 — 장애 때 모든 추적을 남겨 저장소를 채운다(B-102)").isEmpty();
        assertThat(capped).as("오류(status_code) · 느린 추적(latency) 정책이 상한과 함께 있다").containsExactly("latency", "status_code");
    }

    /**
     * B-94: Collector 는 Jaeger 로 보내기 전에 스팬 속성 · 이벤트 속성 · 상태 메시지의 길이를 자른다 — 가린(redaction) 뒤에.
     *
     * <p>Jaeger 의 badger 는 태그 값으로 색인 키를 만들고 키 상한이 65,000 바이트다. 2026-10-19 운영에서 catalog 의 "바인드 변수
     * 65,535 초과" 오류 스팬이 SQL 원문(`?` 24만 개, 약 1MB)을 상태 메시지 · 예외 메시지로 싣고 와 저장되지 못했고, Jaeger 가
     * OOMKilled 로 하루 가까이 멈춰 추적이 끊겼다. 먼저 자르면 잘린 JWT · 이메일 조각이 가림 정규식을 빠져나가므로 순서도 본다.
     * 로컬에서 같은 크기의 스팬을 보내 자르기 전에는 0건 저장 · "exceeded 65000 limit", 뒤에는 4096 자로 저장됨을 확인했다.
     *
     * <p>[JA] Collector は Jaeger へ送る前に属性・イベント属性・ステータスメッセージを切る — マスクの後で。巨大な SQL を載せた
     * エラースパンが badger のキー上限を超え、Jaeger が OOMKilled した(2026-10-19 本番)。
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B-94: Collector 는 스팬 속성 · 이벤트 속성 · 상태 메시지를 badger 키 상한 아래로 자른다(가림 뒤에)")
    void collectorTruncatesOversizedSpanValuesAfterRedaction() throws IOException {
        Map<String, Object> collector = new org.yaml.snakeyaml.Yaml().load(Files.readString(
                repoRoot().resolve("observability/otel-collector.yml"), StandardCharsets.UTF_8));
        Map<String, Object> processorDefs = (Map<String, Object>) collector.get("processors");
        Map<String, Map<String, List<String>>> pipelines = (Map<String, Map<String, List<String>>>)
                ((Map<String, Object>) collector.get("service")).get("pipelines");
        // 모든 추적이 지나는 파이프라인 — RED 를 세는 곳(B-72)이 곧 샘플링 파이프라인의 앞이다.
        // [JA] すべてのトレースが通るパイプライン — RED を数える場所(B-72)がそのままサンプリングパイプラインの前だ。
        List<String> processors = pipelines.values().stream()
                .filter(p -> p.getOrDefault("exporters", List.of()).stream().anyMatch(x -> x.startsWith("span_metrics")))
                .findFirst().orElseThrow().getOrDefault("processors", List.of());
        int redaction = processors.indexOf("redaction");
        assertThat(redaction).as("가림(redaction) 이 추적 파이프라인에 있다").isNotNegative();

        Pattern truncate = Pattern.compile("truncate_all\\(attributes,\\s*(\\d+)\\)");
        Pattern status = Pattern.compile("set\\(status\\.message,\\s*Substring\\(status\\.message,\\s*0,\\s*(\\d+)\\)\\)");
        int limit = 16_384;   // 키 = 서비스 + 태그 이름 + 값 ≤ 65,000 바이트 — 여러 바이트 글자를 감안해 넉넉히 아래로 ／ [JA] キー = サービス + タグ名 + 値 ≤ 65,000 バイト — マルチバイト文字を考慮して余裕を持って下に
        Set<String> covered = new TreeSet<>();
        for (int i = redaction + 1; i < processors.size(); i++) {
            String name = processors.get(i);
            if (!name.startsWith("transform") || !(processorDefs.get(name) instanceof Map<?, ?> def)) {
                continue;
            }
            Object groups = def.get("trace_statements");
            for (Map<String, Object> group : groups == null ? List.<Map<String, Object>>of() : (List<Map<String, Object>>) groups) {
                String context = String.valueOf(group.get("context"));
                for (Object st : (List<Object>) group.getOrDefault("statements", List.of())) {
                    Matcher t = truncate.matcher(String.valueOf(st));
                    if (t.find() && Integer.parseInt(t.group(1)) <= limit) {
                        covered.add(context + ".attributes");
                    }
                    Matcher s = status.matcher(String.valueOf(st));
                    if ("span".equals(context) && s.find() && Integer.parseInt(s.group(1)) <= limit) {
                        covered.add("span.status.message");
                    }
                }
            }
        }
        assertThat(covered)
                .as("가림 뒤의 transform 이 자르는 것 — 빠지면 큰 오류 스팬이 Jaeger(badger)에 저장되지 못하고 Jaeger 가 멈춘다(B-94)")
                .contains("span.attributes", "spanevent.attributes", "span.status.message");
    }

    /**
     * B-73: gRPC 는 네 끝이 맞아야 붙는다(docs/66) — 하나라도 어긋나면 <b>테스트는 모두 초록인 채로</b> 운영에서만 끊긴다
     * (단위 테스트는 in-process · 임의 포트로 돈다).
     *
     * <ol>
     *   <li>proto 의 서비스마다 {@code INTERNAL_AUTH_PATH_RULES} 에 "/패키지.서비스/" 규칙이 있다 — 없으면 규칙이 enforce 되는 순간
     *       그 서비스를 아무 내부 서비스나 부를 수 있다(가장 긴 앞부분 규칙이 없으면 허용 주체만 본다).</li>
     *   <li>catalog 가 여는 gRPC 포트(StockGrpcServerConfig 의 기본값)가 Deployment 의 containerPort 와 Service 포트에 있다.</li>
     *   <li>order 가 부르는 대상(STOCK_GRPC_TARGET)이 그 Service 와 포트를 가리킨다.</li>
     *   <li>전송 스위치(STOCK_RPC_TRANSPORT)가 http · grpc 중 하나다 — 그 밖의 값이면 order 가 뜨지 않는다.</li>
     * </ol>
     *
     * <p>[JA] B-73: gRPC は 4 つの端が合って初めてつながる(docs/66) — 一つでもずれると<b>テストは全部緑のまま</b>運用でだけ切れる
     * (単体テストは in-process · 任意ポートで動く)。
     * <ol>
     *   <li>proto のサービスごとに {@code INTERNAL_AUTH_PATH_RULES} に "/パッケージ.サービス/" ルールがある — なければルールが enforce された瞬間、
     *       そのサービスをどの内部サービスでも呼べてしまう(最長前方一致ルールがなければ許可主体だけを見る)。</li>
     *   <li>catalog が開く gRPC ポート(StockGrpcServerConfig のデフォルト)が Deployment の containerPort と Service のポートにある。</li>
     *   <li>order が呼ぶ対象(STOCK_GRPC_TARGET)がその Service とポートを指す。</li>
     *   <li>転送スイッチ(STOCK_RPC_TRANSPORT)が http · grpc のいずれかだ — それ以外の値だと order が起動しない。</li>
     * </ol>
     */
    @Test
    @DisplayName("B-73: gRPC — proto 서비스마다 경로 규칙, 서버 포트 = 매니페스트 포트 = 호출 대상, 전송 스위치 값")
    void grpcEndsMeet() throws IOException {
        String cm = Files.readString(repoRoot().resolve("k8s/10-configmap.yaml"), StandardCharsets.UTF_8);
        List<String> offenders = new ArrayList<>();

        // ① proto 서비스 ↔ 경로 규칙
        // [JA] ① proto サービス ↔ パスルール
        Matcher rules = Pattern.compile("INTERNAL_AUTH_PATH_RULES:\\s*\"([^\"]*)\"").matcher(cm);
        assertThat(rules.find()).isTrue();
        Set<String> rulePrefixes = new java.util.HashSet<>();
        for (String part : rules.group(1).split(";")) {
            rulePrefixes.add(part.substring(0, part.indexOf('=')).trim());
        }
        int services = 0;
        try (Stream<Path> protos = Files.walk(repoRoot().resolve("common/src/main/proto"))) {
            for (Path proto : protos.filter(p -> p.toString().endsWith(".proto")).toList()) {
                String text = Files.readString(proto, StandardCharsets.UTF_8);
                Matcher pkg = Pattern.compile("^package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE).matcher(text);
                assertThat(pkg.find()).as(proto + " 에 package 가 없다").isTrue();
                Matcher svc = Pattern.compile("^service\\s+(\\w+)", Pattern.MULTILINE).matcher(text);
                while (svc.find()) {
                    services++;
                    String prefix = "/" + pkg.group(1) + "." + svc.group(1) + "/";
                    if (!rulePrefixes.contains(prefix)) {
                        offenders.add("INTERNAL_AUTH_PATH_RULES 에 " + prefix + " 규칙이 없다 (" + repoRoot().relativize(proto) + ")");
                    }
                }
            }
        }
        assertThat(services).as("proto 서비스를 하나도 못 찾았다면 이 검사가 낡은 것이다").isPositive();

        // ② 서버 포트 ↔ 매니페스트
        // [JA] ② サーバーポート ↔ マニフェスト
        String config = Files.readString(repoRoot().resolve(
                "catalog-service/src/main/java/com/project/catalog_service/grpc/StockGrpcServerConfig.java"), StandardCharsets.UTF_8);
        Matcher portDefault = Pattern.compile("stock\\.grpc\\.server\\.port:(\\d+)").matcher(config);
        assertThat(portDefault.find()).as("StockGrpcServerConfig 의 포트 기본값을 못 찾았다").isTrue();
        String port = portDefault.group(1);
        String manifest = Files.readString(repoRoot().resolve("k8s/41-catalog-service.yaml"), StandardCharsets.UTF_8);
        if (!Pattern.compile("containerPort:\\s*" + port + "\\b").matcher(manifest).find()) {
            offenders.add("k8s/41 Deployment 에 containerPort " + port + " 가 없다");
        }
        if (!Pattern.compile("-\\s*name:\\s*grpc\\s+port:\\s*" + port + "\\s+targetPort:\\s*" + port).matcher(manifest).find()) {
            offenders.add("k8s/41 Service 에 grpc 포트 " + port + " 가 없다");
        }

        // ③ 호출 대상
        // [JA] ③ 呼び出し対象
        Matcher target = Pattern.compile("STOCK_GRPC_TARGET:\\s*\"([^\"]*)\"").matcher(cm);
        if (!target.find() || !target.group(1).equals("dns:///catalog-service.ecommerce.svc.cluster.local:" + port)) {
            offenders.add("STOCK_GRPC_TARGET 이 catalog-service Service 의 " + port + " 를 가리키지 않는다"
                    + " — 서버 인증서의 dnsNames(k8s/96)와 호스트 이름도 맞아야 한다");
        }

        // ④ 전송 스위치
        // [JA] ④ 転送スイッチ
        Matcher transport = Pattern.compile("STOCK_RPC_TRANSPORT:\\s*\"([^\"]*)\"").matcher(cm);
        if (!transport.find() || !Set.of("http", "grpc").contains(transport.group(1))) {
            offenders.add("STOCK_RPC_TRANSPORT 는 http · grpc 중 하나여야 한다(그 밖이면 order 가 뜨지 않는다)");
        }

        assertThat(offenders).isEmpty();
    }

    /**
     * 아웃박스를 건너는 추적 (docs/51 §4e). 세 아웃박스 모두 <b>네 끝</b>이 있어야 이어진다 —
     * 컬럼(마이그레이션), 엔티티 필드, 쓰는 쪽의 {@code capture()}, 릴레이의 {@code resume(...)}.
     * 하나라도 빠지면 오류 없이 추적만 조용히 끊긴다.
     *
     * <p>[JA] アウトボックスをまたぐトレース(docs/51 §4e)。3 つのアウトボックスすべてに<b>4 つの端</b>があって初めてつながる —
     * カラム(マイグレーション)、エンティティのフィールド、書く側の {@code capture()}、リレーの {@code resume(...)}。
     * 一つでも欠けると、エラーなしにトレースだけが黙って途切れる。
     */
    @Test
    @DisplayName("B-60: 아웃박스는 행에 추적 문맥을 남기고, 릴레이는 그 문맥 아래에서 보낸다")
    void outboxesCarryTraceContext() throws IOException {
        record Outbox(String service, String table, String entity, String writer, String relay) { }
        List<Outbox> outboxes = List.of(
                new Outbox("order-service", "orders.payment_outbox_event",
                        "outbox/model/PaymentOutboxEvent.java", "outbox/PaymentOutboxHelper.java",
                        "outbox/scheduler/PaymentOutboxScheduler.java"),
                new Outbox("pay-service", "pay.order_outbox_event",
                        "outbox/model/OrderOutboxEvent.java", "outbox/OrderOutboxHelper.java",
                        "outbox/scheduler/OrderOutboxScheduler.java"),
                new Outbox("user-service", "users.outbox_event",
                        "message/model/OutboxEvent.java", "message/UserOutboxHelper.java",
                        "message/UserOutboxScheduler.java"));

        List<String> missing = new ArrayList<>();
        for (Outbox o : outboxes) {
            Path src;
            try (Stream<Path> dirs = Files.walk(repoRoot().resolve(o.service() + "/src/main/java"), 3)) {
                src = dirs.filter(d -> Files.exists(d.resolve(o.entity()))).findFirst().orElse(null);
            }
            if (src == null) {
                missing.add(o.service() + " — 아웃박스 엔티티를 찾지 못했다: " + o.entity());
                continue;
            }
            String migrations;
            try (Stream<Path> files = Files.list(repoRoot().resolve(o.service() + "/src/main/resources/db/migration"))) {
                StringBuilder sb = new StringBuilder();
                for (Path f : files.toList()) {
                    sb.append(Files.readString(f, StandardCharsets.UTF_8));
                }
                migrations = sb.toString();
            }
            if (!Pattern.compile("ALTER TABLE " + Pattern.quote(o.table()) + " ADD COLUMN IF NOT EXISTS trace_context")
                    .matcher(migrations).find()) {
                missing.add(o.service() + " — " + o.table() + " 에 trace_context 를 더하는 마이그레이션");
            }
            if (!Files.readString(src.resolve(o.entity()), StandardCharsets.UTF_8).contains("name = \"trace_context\"")) {
                missing.add(o.service() + " — 엔티티의 trace_context 필드: " + o.entity());
            }
            if (!Files.readString(src.resolve(o.writer()), StandardCharsets.UTF_8).contains("outboxTraceContext.capture()")) {
                missing.add(o.service() + " — 행을 쓸 때 capture(): " + o.writer());
            }
            if (!Files.readString(src.resolve(o.relay()), StandardCharsets.UTF_8).contains("outboxTraceContext.resume(")) {
                missing.add(o.service() + " — 릴레이의 resume(...): " + o.relay());
            }
        }

        // 사가 경로의 배치 리스너는 레코드마다 헤더로 추적을 이어받아야 한다 — 배치 리스너에는 컨슈머 추적이
        // 걸리지 않아, 이어받지 않으면 그 안에서 쓴 아웃박스 행이 빈 문맥을 남긴다(docs/51 §4f).
        // [JA] サーガ経路のバッチリスナーはレコードごとにヘッダーでトレースを引き継がなければならない — バッチリスナーにはコンシューマーのトレースがかからないので、
        //      引き継がないとその中で書いたアウトボックス行が空のコンテキストを残す(docs/51 §4f)。
        for (String listener : List.of(
                "pay-service/src/main/java/com/project/pay_service/ports/input/message/listener/PaymentRequestKafkaListener.java",
                "order-service/src/main/java/com/project/order_service/ports/input/message/listener/PaymentResponseKafkaListener.java")) {
            String code = Files.readString(repoRoot().resolve(listener), StandardCharsets.UTF_8);
            if (!code.contains("outboxTraceContext.continueFrom(")) {
                missing.add(listener + " — 배치 리스너가 레코드 헤더로 추적을 이어받지 않는다(continueFrom)");
            }
            // 🐛 배치 변환 헤더만 찾으면 레코드 어댑터(setBatchToRecordAdapter) 팩토리에서는 늘 null 이다 —
            //    운영에서 이어받기가 아무것도 하지 않았다(docs/51 §4g). 두 모양을 다 받는 recordHeaders 로.
            // [JA] 🐛 バッチ変換ヘッダーだけを探すと、レコードアダプター(setBatchToRecordAdapter)のファクトリーでは常に null だ —
            //         運用で引き継ぎが何もしていなかった(docs/51 §4g)。両方の形を受ける recordHeaders で。
            if (!code.contains("OutboxTraceContext.recordHeaders(")) {
                missing.add(listener + " — 헤더는 @Headers 전체에서 recordHeaders(...) 로 꺼낸다(레코드 어댑터면 배치 헤더가 없다)");
            }
        }
        assertThat(missing).isEmpty();
    }

    /**
     * B-60b: 모든 Kafka 리스너가 보낸 쪽의 추적을 이어받는다 (docs/51 §4h).
     *
     * <p>배치 리스너에는 스프링의 컨슈머 추적이 걸리지 않는다 — 리스너가 레코드마다 헤더에서 이어받아야 한다
     * ({@code recordHeaders(} 로 헤더를 꺼내 {@code openFrom(}/{@code continueFrom(} 으로 감싼다). 레코드 단위
     * 리스너는 팩토리의 {@code setObservationEnabled(true)} 가 이어받으므로 아래 목록에만 둔다. 새 리스너가
     * 이것을 빠뜨리면 그 리스너 안의 로그·아웃박스 행이 따로 떨어진 추적이 된다.
     *
     * <p>[JA] B-60b: すべての Kafka リスナーが送信側のトレースを引き継ぐ(docs/51 §4h)。
     * バッチリスナーには Spring のコンシューマートレースがかからない — リスナーがレコードごとにヘッダーから引き継がなければならない
     * ({@code recordHeaders(} でヘッダーを取り出し {@code openFrom(}/{@code continueFrom(} で包む)。レコード単位のリスナーはファクトリーの
     * {@code setObservationEnabled(true)} が引き継ぐので下のリストにだけ置く。新しいリスナーがこれを漏らすと、そのリスナー内のログ・アウトボックス行が切り離されたトレースになる。
     */
    @Test
    @DisplayName("B-60b: 모든 @KafkaListener 는 레코드마다 추적을 이어받는다 (배치) — 레코드 단위는 팩토리 옵저베이션")
    void everyKafkaListenerContinuesTheSendersTrace() throws IOException {
        // 레코드 단위 팩토리(setBatchListener 가 없거나 false)의 리스너 — 스프링 옵저베이션이 이어받는다.
        // [JA] レコード単位ファクトリー(setBatchListener がないか false)のリスナー — Spring のオブザベーションが引き継ぐ。
        Set<String> recordLevel = Set.of(
                "chat-service/src/main/java/com/project/chat_service/message/consumer/MessageConsumer.java",
                "coupon-service/src/main/java/com/project/coupon_service/message/consumer/UserCreatedConsumer.java");
        List<String> missing = new ArrayList<>();
        int listeners = 0;
        List<Path> sources = new ArrayList<>();
        try (var modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path src = module.resolve("src/main/java");
                if (Files.isDirectory(src)) {
                    try (var walk = Files.walk(src)) {
                        walk.filter(x -> x.toString().endsWith(".java")).forEach(sources::add);
                    }
                }
            }
        }
        {
            for (Path p : sources) {
                String code = Files.readString(p, StandardCharsets.UTF_8);
                String rel = repoRoot().relativize(p).toString().replace('\\', '/');
                if (code.contains("new ConcurrentKafkaListenerContainerFactory<>()")) {
                    int factories = code.split("new ConcurrentKafkaListenerContainerFactory<>\\(\\)", -1).length - 1;
                    int observed = code.split("setObservationEnabled\\(true\\)", -1).length - 1;
                    if (observed < factories) {
                        missing.add(rel + " — 컨테이너 팩토리 " + factories + "개 중 setObservationEnabled(true) 가 " + observed + "개");
                    }
                }
                int n = code.split("@KafkaListener\\(", -1).length - 1;
                if (n == 0 || recordLevel.contains(rel)) {
                    listeners += n;
                    continue;
                }
                listeners += n;
                int continued = code.split("OutboxTraceContext\\.recordHeaders\\(", -1).length - 1;
                if (continued < n) {
                    missing.add(rel + " — @KafkaListener " + n + "개 중 recordHeaders(...) 로 추적을 이어받는 것이 " + continued + "개");
                }
            }
        }
        assertThat(listeners).as("리스너를 하나도 못 찾았다면 경로가 바뀐 것이다").isGreaterThan(20);
        assertThat(missing).isEmpty();
    }

    /**
     * B-61: "사람이 손대야 하는 일" 의 로그 문구가 Loki 경보 정규식에 걸린다 (docs/51 §4i).
     *
     * <p>경보는 로그 문구를 정규식으로 찾는다. 누가 "수동 확인 필요" 를 "수동으로 확인 바람" 으로 바꾸면 경보가
     * <b>조용히</b> 안 온다 — 평소엔 아무 증상이 없다가 정말 필요한 날 모른다. 코드의 log.error/warn 문구 중
     * "수동" 과 "필요" 가 함께 있는 것은 전부 규칙 파일의 {@code MANUAL_ACTION_REGEX} 에 걸려야 하고, 그
     * 정규식은 규칙의 expr 에 그대로 있어야 하며, compose 가 규칙 디렉터리를 테넌트 경로에 붙여야 한다.
     *
     * <p>[JA] B-61:「人が手を入れるべき作業」のログ文言が Loki アラートの正規表現に引っかかる(docs/51 §4i)。
     */
    @Test
    @DisplayName("B-61: '수동 … 필요' 로그 문구가 전부 Loki 경보 규칙에 걸린다")
    void manualActionLogsAreAlerted() throws IOException {
        String rules = Files.readString(repoRoot().resolve("observability/loki-rules/ecommerce-log-alerts.yml"),
                StandardCharsets.UTF_8);
        Matcher declared = Pattern.compile("# MANUAL_ACTION_REGEX: (.+)").matcher(rules);
        assertThat(declared.find()).as("규칙 파일에 MANUAL_ACTION_REGEX 주석").isTrue();
        String regex = declared.group(1).trim();
        assertThat(rules).as("expr 이 같은 정규식을 쓴다").contains("|~ \"" + regex + "\"");
        Pattern alert = Pattern.compile(regex);

        List<String> unmatched = new ArrayList<>();
        int found = 0;
        Pattern logCall = Pattern.compile("log\\.(error|warn)\\(\\s*\"([^\"]*)\"");
        try (var modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path src = module.resolve("src/main/java");
                if (!Files.isDirectory(src)) {
                    continue;
                }
                try (var walk = Files.walk(src)) {
                    for (Path p : walk.filter(x -> x.toString().endsWith(".java")).toList()) {
                        Matcher m = logCall.matcher(Files.readString(p, StandardCharsets.UTF_8));
                        while (m.find()) {
                            String text = m.group(2);
                            if (text.contains("수동") && text.contains("필요")) {
                                found++;
                                if (!alert.matcher(text).find()) {
                                    unmatched.add(repoRoot().relativize(p) + ": " + text);
                                }
                            }
                        }
                    }
                }
            }
        }
        assertThat(found).as("그런 문구를 하나도 못 찾았다면 검사가 헛돈다").isGreaterThan(3);
        assertThat(unmatched).isEmpty();

        // 품절 경보는 catalog 의 StockEventProducer.SOLD_OUT_MARKER 문구로 찾는다(docs/53).
        // [JA] 品切れアラートは catalog の StockEventProducer.SOLD_OUT_MARKER の文言で探す(docs/53)。
        Matcher soldOut = Pattern.compile("# SOLD_OUT_MARKER: (.+)").matcher(rules);
        assertThat(soldOut.find()).as("규칙 파일에 SOLD_OUT_MARKER 주석").isTrue();
        String marker = soldOut.group(1).trim();
        assertThat(rules).as("expr 이 같은 문구를 쓴다").contains("|= \"" + marker + "\"");
        assertThat(Files.readString(repoRoot().resolve(
                "catalog-service/src/main/java/com/project/catalog_service/message/producer/StockEventProducer.java"),
                StandardCharsets.UTF_8))
                .as("catalog 가 찍는 문구와 경보가 찾는 문구가 같다")
                .contains("SOLD_OUT_MARKER = \"" + marker + "\"");
        assertThat(Files.readString(repoRoot().resolve("docker-compose-observability.yml"), StandardCharsets.UTF_8))
                .as("규칙 디렉터리가 테넌트 경로에 붙는다").contains("./observability/loki-rules:/etc/loki/rules/fake:ro");
        assertThat(Files.readString(repoRoot().resolve("observability/loki-config.yml"), StandardCharsets.UTF_8))
                .as("ruler 가 Alertmanager 로 보낸다").contains("ruler:").contains("alertmanager_url: http://alertmanager:9093");
    }

    private static int compareVersions(List<Integer> a, List<Integer> b) {
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            int x = i < a.size() ? a.get(i) : 0;
            int y = i < b.size() ? b.get(i) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    /**
     * B-62: 게이트웨이 라우트 id 는 유일하다 (docs/57 §4).
     *
     * <p>🐛 {@code user-service} 가 두 번 선언돼 있었다 — 인증 전 경로(로그인·가입)와 인증 경로. 레이트리미터
     * ({@code RedisRateLimiter})는 설정을 <b>라우트 id 로</b> 저장하므로, 같은 id 의 다른 라우트(전역 기본값 20/s)가
     * 로그인 경로의 강한 제한(1/s, 버스트 10)을 덮을 수 있었다. 무차별 대입 방어가 설정 한 줄로 사라지는 모양이고,
     * 평소에는 아무 증상이 없다.
     *
     * <p>[JA] B-62: ゲートウェイのルート id は一意だ(docs/57 §4)。
     * 🐛 {@code user-service} が 2 回宣言されていた — 認証前のパス(ログイン・登録)と認証パス。レートリミッター({@code RedisRateLimiter})は
     * 設定を<b>ルート id で</b>保存するので、同じ id の別ルート(グローバルデフォルト 20/s)がログインパスの強い制限(1/s, バースト 10)を上書きし得た。
     * 総当たり攻撃の防御が設定 1 行で消える形で、普段は何の症状もない。
     */
    @Test
    @DisplayName("B-62: 게이트웨이 라우트 id 가 파일 안에서 겹치지 않는다")
    void gatewayRouteIdsAreUnique() throws IOException {
        Pattern routeId = Pattern.compile("^\\s*-\\s*id:\\s*(\\S+)\\s*$");
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> files = Files.list(repoRoot().resolve("gateway-server/src/main/resources"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yml") || f.toString().endsWith(".yaml")).toList()) {
                Map<String, Integer> seen = new TreeMap<>();
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    Matcher m = routeId.matcher(line);
                    if (m.matches()) {
                        seen.merge(m.group(1), 1, Integer::sum);
                        checked++;
                    }
                }
                seen.forEach((id, n) -> {
                    if (n > 1) {
                        offenders.add(file.getFileName() + ": " + id + " × " + n);
                    }
                });
            }
        }
        assertThat(checked).as("라우트를 하나도 못 찾았다면 이 검사의 정규식이 낡은 것이다").isGreaterThan(5);
        assertThat(offenders).as("라우트 id 가 겹치면 레이트리미터 설정이 서로를 덮는다").isEmpty();
    }

    /**
     * B-64: 게이트웨이의 자동 라우트(discovery locator)는 꺼져 있다 (docs/57 §9).
     *
     * <p>🐛 켜져 있었다. Eureka 의 서비스마다 {@code /ORDER-SERVICE/**} 같은 라우트가 생기는데 JWT 필터가 없고, 전역 필터가 신원
     * 헤더를 지우므로 하위 서비스에는 "헤더 없음 = 내부 호출" 로 닿는다 — {@code InternalCallGuard.allowed} 가 통과시키는 모양이다.
     * 밖에서 닿지 않은 것은 터널이 소문자 접두사만 넘기기 때문이었다(설정 한 줄에 기댄 방어).
     *
     * <p>[JA] B-64: ゲートウェイの自動ルート(discovery locator)は無効だ(docs/57 §9)。
     * 🐛 有効になっていた。Eureka のサービスごとに {@code /ORDER-SERVICE/**} のようなルートができるが JWT フィルターがなく、
     * グローバルフィルターが身元ヘッダーを消すので、下位サービスには「ヘッダーなし = 内部呼び出し」として届く — {@code InternalCallGuard.allowed} が通す形だ。
     * 外から届かなかったのは、トンネルが小文字の接頭辞しか渡さないからだった(設定 1 行に頼った防御)。
     */
    @Test
    @DisplayName("B-64: 게이트웨이 discovery locator 가 켜져 있지 않다")
    void gatewayDiscoveryLocatorIsOff() throws IOException {
        Pattern enabledTrue = Pattern.compile("^\\s*enabled:\\s*true\\b");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.list(repoRoot().resolve("gateway-server/src/main/resources"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yml") || f.toString().endsWith(".yaml")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 1; i < lines.size(); i++) {
                    if (lines.get(i - 1).trim().equals("locator:") && enabledTrue.matcher(lines.get(i)).find()) {
                        offenders.add(file.getFileName() + ":" + (i + 1));
                    }
                }
            }
        }
        assertThat(offenders).as("자동 라우트에는 JWT 필터가 없다 — 명시 라우트만 쓴다").isEmpty();
    }

    /**
     * B-65: 스프링 빈에 생성자가 둘 이상이면 하나에 {@code @Autowired} 가 있거나, 인자 없는 생성자가 있어야 한다.
     *
     * <p>🐛 {@code UserLifecycleProducer} 가 운영용·테스트용 생성자 둘을 갖고 어느 쪽에도 표시가 없었다. 스프링은 기본 생성자를
     * 찾다 "No default constructor found" 로 user-service 기동에 실패했다 — 단위 테스트는 생성자를 직접 불러 모두 초록이었고,
     * 컨텍스트 기동 테스트는 Docker 가 있어야 돌아 CI 에서 건너뛰었다. 배포하는 순간에야 드러났다(docs/57 §17).
     *
     * <p>[JA] B-65: Spring Bean にコンストラクターが 2 つ以上あれば、一つに {@code @Autowired} があるか、引数なしのコンストラクターがなければならない。
     * 🐛 {@code UserLifecycleProducer} が運用用・テスト用の 2 つのコンストラクターを持ち、どちらにも印がなかった。Spring はデフォルトコンストラクターを探して
     * "No default constructor found" で user-service の起動に失敗した — 単体テストはコンストラクターを直接呼んで全部緑で、
     * コンテキスト起動テストは Docker がないと動かないので CI で飛ばされていた。デプロイした瞬間に初めて表に出た(docs/57 §17)。
     */
    @Test
    @DisplayName("B-65: 생성자가 여럿인 빈은 @Autowired 로 하나를 고른다")
    void beansWithSeveralConstructorsPickOne() throws IOException {
        Pattern beanAnno = Pattern.compile("@(Component|Service|Repository|Controller|RestController|Configuration)\\b");
        Pattern classDecl = Pattern.compile("\\bclass\\s+(\\w+)");
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> paths = Files.walk(repoRoot(), 12)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".java")
                    && p.toString().contains("/src/main/java/") && !p.toString().contains("/build/") && !p.toString().contains("/bin/")).toList()) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                if (!beanAnno.matcher(src).find()) {
                    continue;
                }
                Matcher cls = classDecl.matcher(src);
                if (!cls.find()) {
                    continue;
                }
                String name = cls.group(1);
                checked++;
                Matcher ctor = Pattern.compile("(?m)^\\s*(?:public|protected|private)?\\s*" + name + "\\s*\\(([^)]*)\\)").matcher(src);
                int count = 0;
                boolean noArg = false;
                while (ctor.find()) {
                    count++;
                    noArg |= ctor.group(1).isBlank();
                }
                if (count < 2 || noArg) {
                    continue;
                }
                boolean marked = Pattern.compile("@(?:org\\.springframework\\.beans\\.factory\\.annotation\\.)?Autowired\\s*\\n\\s*(?:public|protected|private)?\\s*"
                        + name + "\\s*\\(").matcher(src).find();
                if (!marked) {
                    offenders.add(repoRoot().relativize(file) + " (생성자 " + count + "개)");
                }
            }
        }
        assertThat(checked).as("빈을 하나도 못 찾았다면 이 검사의 정규식이 낡은 것이다").isGreaterThan(50);
        assertThat(offenders).as("어느 생성자를 쓸지 모르면 기동에 실패한다 — 하나에 @Autowired").isEmpty();
    }

    /**
     * B-67: 서비스가 Feign 으로 부르는 내부 경로는 ConfigMap 의 경로 규칙(INTERNAL_AUTH_PATH_RULES)이 그 서비스를 허용한다.
     *
     * <p>규칙은 사람이 적는 값이다. Feign 호출을 더하거나 다른 서비스로 옮기고 규칙을 잊으면, 규칙이 enforce 인 순간 그 호출이 403 으로
     * 끊긴다 — 테스트는 모두 초록인 채로(단위 테스트는 필터를 거치지 않는다). 규칙 대상 경로(내부 전용)를 부르는 Feign 메서드마다
     * 호출하는 모듈이 가장 긴 앞부분 규칙의 목록에 있는지 본다(docs/57 §16).
     *
     * <p>[JA] B-67: サービスが Feign で呼ぶ内部パスは、ConfigMap のパスルール(INTERNAL_AUTH_PATH_RULES)がそのサービスを許可している。
     * ルールは人が書く値だ。Feign 呼び出しを足したり別サービスに移したりしてルールを忘れると、ルールが enforce になった瞬間その呼び出しが 403 で切れる —
     * テストは全部緑のまま(単体テストはフィルターを通らない)。ルール対象パス(内部専用)を呼ぶ Feign メソッドごとに、
     * 呼び出し元モジュールが最長前方一致ルールのリストにあるかを見る(docs/57 §16)。
     */
    @Test
    @DisplayName("B-67: Feign 이 부르는 내부 경로는 경로 규칙이 그 호출 서비스를 허용한다 — 규칙은 enforce")
    void feignInternalCallsAreAllowedByPathRules() throws IOException {
        String cm = Files.readString(repoRoot().resolve("k8s/10-configmap.yaml"), StandardCharsets.UTF_8);
        Matcher rm = Pattern.compile("INTERNAL_AUTH_PATH_RULES:\\s*\"([^\"]*)\"").matcher(cm);
        assertThat(rm.find()).as("k8s/10-configmap.yaml 에 INTERNAL_AUTH_PATH_RULES 가 있어야 한다").isTrue();
        // 규칙은 강제한다(2026-10-01). 기본값이 observe 로 돌아가면 ops/28 배포가 운영의 enforce 를 조용히 되돌린다.
        // [JA] ルールは強制する。既定値が observe に戻ると ops/28 のデプロイが運用の enforce を黙って戻す。
        assertThat(cm).as("INTERNAL_AUTH_RULES_MODE 는 enforce — 낮추려면 오버레이에서(docs/57 §16)")
                .containsPattern("(?m)^\\s*INTERNAL_AUTH_RULES_MODE:\\s*\"enforce\"");
        // 🔒 내부 호출 신원과 결제 검증의 '우회' 값은 운영 ConfigMap 에 두지 않는다 — observe/enforce 는 괜찮지만 off 는 신원 헤더 위조를
        // 막지 않고, PAYPAL_VERIFICATION_MODE=disabled 는 금액 확인을 건너뛴다(개발 전용, docs/57 §16 · 35). 보안 점검(2026-11-21)에서
        // '배포된 값이 위험하지 않은지 확인' 을 저장소 가드로 고정한다 — observe 단계 롤아웃은 막지 않는다(off · disabled 만 거절).
        // [JA] 内部呼び出しの身元・決済検証の「迂回」値(off · disabled)は本番 ConfigMap に置かない。observe/enforce は可。
        for (String key : List.of("INTERNAL_AUTH_MODE", "INTERNAL_AUTH_IDENTITY_MODE")) {
            Matcher m = Pattern.compile("(?m)^\\s*" + key + ":\\s*\"?([a-zA-Z]+)\"?").matcher(cm);
            assertThat(m.find()).as("k8s/10-configmap.yaml 에 " + key + " 가 있어야 한다").isTrue();
            assertThat(m.group(1)).as(key + " 는 off 가 아니어야 한다(신원 헤더 위조를 막는다) — observe · enforce 만").isNotEqualTo("off");
        }
        Matcher pp = Pattern.compile("(?m)^\\s*PAYPAL_VERIFICATION_MODE:\\s*\"?([a-zA-Z]+)\"?").matcher(cm);
        assertThat(pp.find()).as("k8s/10-configmap.yaml 에 PAYPAL_VERIFICATION_MODE 가 있어야 한다").isTrue();
        assertThat(pp.group(1)).as("PAYPAL_VERIFICATION_MODE 는 disabled 가 아니어야 한다 — 금액 확인을 건너뛴다(개발 전용)").isNotEqualTo("disabled");
        java.util.List<java.util.Map.Entry<String, Set<String>>> rules = new ArrayList<>();
        for (String part : rm.group(1).split(";")) {
            int eq = part.indexOf('=');
            rules.add(java.util.Map.entry(part.substring(0, eq).trim(), Set.of(part.substring(eq + 1).trim().split("\\|"))));
        }
        rules.sort((a, b) -> b.getKey().length() - a.getKey().length());

        Pattern mapping = Pattern.compile("@(Get|Post|Put|Delete|Patch)Mapping\\(\\s*(?:value\\s*=\\s*)?\"([^\"]+)\"");
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> paths = Files.walk(repoRoot(), 12)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/java/")
                    && !p.toString().contains("/build/") && !p.toString().contains("/bin/")).toList()) {
                String src = stripJavaComments(Files.readString(file, StandardCharsets.UTF_8));
                if (!src.contains("@FeignClient")) {
                    continue;
                }
                String caller = repoRoot().relativize(file).getName(0).toString();
                Matcher m = mapping.matcher(src);
                while (m.find()) {
                    String path = m.group(2).startsWith("/") ? m.group(2) : "/" + m.group(2);
                    for (var rule : rules) {
                        if (path.startsWith(rule.getKey())) {
                            checked++;
                            if (!rule.getValue().contains(caller)) {
                                offenders.add(repoRoot().relativize(file) + ": " + path + " — 규칙 " + rule.getKey() + "=" + rule.getValue());
                            }
                            break;
                        }
                    }
                }
            }
        }
        assertThat(checked).as("규칙에 걸리는 Feign 호출을 하나도 못 찾았다면 이 검사의 정규식이 낡은 것이다").isGreaterThan(5);
        assertThat(offenders).as("Feign 으로 부르는 내부 경로를 경로 규칙이 허용하지 않는다 — INTERNAL_AUTH_PATH_RULES 에 더한다").isEmpty();
    }

    /**
     * B-68: 백엔드가 마운트하는 신원 Secret(tls-id-*)마다 cert-manager Certificate(k8s/96)가 같은 이름으로 발급하고, 그 Deployment 에
     * Reloader 주석이 있다.
     *
     * <p>하나라도 빠지면: Certificate 가 없으면 그 서비스만 손으로 만든 1년짜리 인증서로 남아 어느 날 만료되고, Reloader 주석이 없으면
     * 갱신된 인증서를 파드가 읽지 않아 옛 인증서가 만료되는 날 그 서비스의 호출만 끊긴다(docs/57 §18).
     *
     * <p>[JA] B-68: バックエンドがマウントする身元 Secret(tls-id-*)ごとに、cert-manager の Certificate(k8s/96)が同じ名前で発行し、その Deployment に Reloader のアノテーションがある。
     * 一つでも欠けると: Certificate がなければそのサービスだけ手作りの 1 年証明書のまま残っていつか期限切れになり、Reloader のアノテーションがなければ
     * 更新された証明書をポッドが読まず、古い証明書が切れる日にそのサービスの呼び出しだけが途切れる(docs/57 §18)。
     */
    @Test
    @DisplayName("B-68: 신원 Secret 마다 Certificate 와 Reloader 주석이 있다")
    void identitySecretsAreManagedAndReloaded() throws IOException {
        String certs = Files.readString(repoRoot().resolve("k8s/96-service-identities.yaml"), StandardCharsets.UTF_8);
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> paths = Files.list(repoRoot().resolve("k8s"))) {
            for (Path f : paths.filter(p -> p.getFileName().toString().matches("4\\d-.*\\.yaml")).sorted().toList()) {
                String y = Files.readString(f, StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("secretName: (tls-id-[a-z-]+)").matcher(y);
                while (m.find()) {
                    checked++;
                    String name = m.group(1);
                    if (!certs.contains("secretName: " + name + "\n")) {
                        offenders.add(f.getFileName() + ": " + name + " 을 발급하는 Certificate 가 k8s/96 에 없다");
                    }
                    if (!y.contains("secret.reloader.stakater.com/reload: \"" + name + "\"")) {
                        offenders.add(f.getFileName() + ": Reloader 주석(secret.reloader.stakater.com/reload: \"" + name + "\")이 없다");
                    }
                }
            }
        }
        assertThat(checked).as("백엔드 매니페스트가 신원 Secret 을 하나도 마운트하지 않는다면 이 검사가 낡은 것이다").isGreaterThanOrEqualTo(10);
        assertThat(offenders).isEmpty();
    }

    /**
     * B-66: 장바구니 줄({@code CartProductDto})의 {@code id} 는 <b>장바구니 줄</b> id 다 — 상품 id 자리에 쓰지 않는다.
     *
     * <p>🐛 order-service 가 {@code .productId(Long.parseLong(p.getId()))} 로 주문 품목을 만들었다. 줄 id 는 TSID 라 어느 상품도
     * 가리키지 않았고, 재고 예약이 모든 주문을 "품절" 로 막았다(그 전에는 결제 뒤 차감이 전량 부족 → 자동 환불). 상품 id 는
     * {@code getProductId()} 다(docs/59 §10).
     *
     * <p>[JA] B-66: カート行({@code CartProductDto})の {@code id} は<b>カート行の</b> id だ — 商品 id の代わりに使わない。
     * 🐛 order-service が {@code .productId(Long.parseLong(p.getId()))} で注文品目を作っていた。行 id は TSID でどの商品も指さず、
     * 在庫予約がすべての注文を「品切れ」で止めた(その前は決済後の差し引きが全量不足 → 自動返金)。商品 id は {@code getProductId()} だ(docs/59 §10)。
     */
    @Test
    @DisplayName("B-66: 장바구니 줄 id 를 상품 id 로 쓰지 않는다")
    void cartLineIdIsNotProductId() throws IOException {
        Pattern misuse = Pattern.compile("\\.productId\\([^;]*\\.getId\\(\\)");
        List<String> offenders = new ArrayList<>();
        for (String module : List.of("order-service", "coupon-service", "pay-service")) {
            Path root = repoRoot().resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path file : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String src = stripJavaComments(Files.readString(file, StandardCharsets.UTF_8));
                    if (!src.contains("CartProductDto")) {
                        continue;
                    }
                    Matcher m = misuse.matcher(src);
                    while (m.find()) {
                        offenders.add(repoRoot().relativize(file) + ": " + oneLine(m.group()));
                    }
                }
            }
        }
        assertThat(offenders).as("장바구니 줄 id 는 상품 id 가 아니다 — getProductId()").isEmpty();
    }

    /**
     * B-69: 모든 JPA 엔티티에 인자 없는 생성자가 있다({@code @NoArgsConstructor} 또는 직접 쓴 {@code Foo()}).
     *
     * <p>🐛 user-service 의 {@code Review} 가 {@code @SuperBuilder} 만 있고 인자 없는 생성자가 없었다. JPA 는 DB 에서 읽은 행으로
     * 엔티티를 만들 때 그 생성자를 쓴다 — 쓰기(빌더로 만들어 저장)는 되고 <b>읽기</b>가 실패한다. 단위 테스트는 엔티티를 빌더로
     * 만들어 목에 넣으므로 모두 초록이었고, 운영에서 상품에 첫 리뷰가 저장되는 순간 그 상품의 리뷰 목록이 400 이 됐다.
     *
     * <p>[JA] B-69: すべての JPA エンティティに引数なしのコンストラクターがある({@code @NoArgsConstructor} または手書きの {@code Foo()})。
     * 🐛 user-service の {@code Review} が {@code @SuperBuilder} だけで引数なしのコンストラクターがなかった。JPA は DB から読んだ行でエンティティを作るときそのコンストラクターを使う —
     * 書き込み(ビルダーで作って保存)はできて<b>読み込み</b>が失敗する。単体テストはエンティティをビルダーで作ってモックに入れるので全部緑で、
     * 運用で商品に最初のレビューが保存された瞬間、その商品のレビュー一覧が 400 になった。
     */
    @Test
    @DisplayName("B-69: 모든 @Entity 에 인자 없는 생성자가 있다")
    void everyEntityHasNoArgConstructor() throws IOException {
        List<String> offenders = new ArrayList<>();
        int entities = 0;
        try (Stream<Path> paths = Files.walk(repoRoot(), 12)) {
            List<Path> files = paths
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> !p.toString().contains("/build/") && !p.toString().contains("/bin/") && !p.toString().contains("/node_modules/"))
                    .toList();
            for (Path file : files) {
                String src = stripJavaComments(Files.readString(file, StandardCharsets.UTF_8));
                if (!Pattern.compile("(?m)^\\s*@Entity\\b").matcher(src).find()) {
                    continue;
                }
                entities++;
                String cls = file.getFileName().toString().replace(".java", "");
                boolean lombok = src.contains("@NoArgsConstructor");
                boolean explicit = Pattern.compile("\\b" + cls + "\\s*\\(\\s*\\)\\s*\\{").matcher(src).find();
                // 생성자를 하나도 선언하지 않았으면 자바가 기본 생성자를 만든다(chat 의 Alarm). 문제는 다른 생성자가 있을 때다 —
                // 직접 쓴 것이든 Lombok 이 만든 것이든(@Builder·@SuperBuilder·@AllArgsConstructor·@RequiredArgsConstructor).
                // [JA] コンストラクターを一つも宣言していなければ Java がデフォルトコンストラクターを作る(chat の Alarm)。問題は他のコンストラクターがあるときだ —
                //      手書きでも Lombok が作ったものでも(@Builder・@SuperBuilder・@AllArgsConstructor・@RequiredArgsConstructor)。
                boolean otherCtor = Pattern.compile("@(Builder|SuperBuilder|AllArgsConstructor|RequiredArgsConstructor)\\b").matcher(src).find()
                        || Pattern.compile("(?m)^\\s*(public|protected|private)?\\s*" + cls + "\\s*\\(\\s*[^)\\s]").matcher(src).find();
                if (otherCtor && !lombok && !explicit) {
                    offenders.add(repoRoot().relativize(file).toString());
                }
            }
        }
        assertThat(entities).as("엔티티를 하나도 못 찾았다 — 경로가 바뀌었나").isGreaterThan(20);
        assertThat(offenders).as("JPA 는 읽을 때 인자 없는 생성자로 만든다 — @NoArgsConstructor(access = AccessLevel.PROTECTED)").isEmpty();
    }

    /**
     * B-70: 월 파티션 테이블을 만드는 서비스는 그 테이블을 파티션 잡({@code outbox.partitions.tables})에 등록한다.
     *
     * <p>🐛 아웃박스 파티션은 V1 마이그레이션이 2027-01 까지만 만들었고 그 뒤를 만드는 장치가 없었다 — 2027-02 부터 모든 행이
     * DEFAULT 로 가고, 에러는 나지 않는다. 잡(common {@code OutboxPartitionAutoConfiguration})을 만들었어도, 새 파티션 테이블을
     * 더하면서 설정을 빠뜨리면 같은 일이 그 테이블에서 다시 일어난다.
     *
     * <p>[JA] B-70: 月次パーティションテーブルを作るサービスは、そのテーブルをパーティションジョブ({@code outbox.partitions.tables})に登録する。
     * 🐛 アウトボックスのパーティションは V1 マイグレーションが 2027-01 までしか作らず、その先を作る仕組みがなかった — 2027-02 からすべての行が DEFAULT に行き、エラーは出ない。
     * ジョブ(common {@code OutboxPartitionAutoConfiguration})を作っても、新しいパーティションテーブルを足すときに設定を漏らすと同じことがそのテーブルで再び起きる。
     */
    @Test
    @DisplayName("B-70: 파티션 테이블을 만드는 서비스는 outbox.partitions.tables 에 그 테이블을 둔다")
    void partitionedTablesAreMaintained() throws IOException {
        Pattern rename = Pattern.compile("ALTER\\s+TABLE\\s+(\\w+)\\.(\\w+)_p\\s+RENAME\\s+TO\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
        Pattern tablesLine = Pattern.compile("(?m)^\\s*tables:\\s*(\\S.*)$");
        List<String> offenders = new ArrayList<>();
        int found = 0;
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path migrations = module.resolve("src/main/resources/db/migration");
                if (!Files.isDirectory(migrations)) {
                    continue;
                }
                List<String> partitioned = new ArrayList<>();
                try (Stream<Path> files = Files.list(migrations)) {
                    for (Path f : files.filter(x -> x.toString().endsWith(".sql")).toList()) {
                        String sql = Files.readString(f, StandardCharsets.UTF_8);
                        if (!sql.toUpperCase().contains("PARTITION BY RANGE")) {
                            continue;
                        }
                        Matcher m = rename.matcher(sql);
                        while (m.find()) {
                            partitioned.add(m.group(1) + "." + m.group(3));
                        }
                    }
                }
                if (partitioned.isEmpty()) {
                    continue;
                }
                found += partitioned.size();
                Path yml = module.resolve("src/main/resources/application-local.yml");
                String text = Files.exists(yml) ? Files.readString(yml, StandardCharsets.UTF_8) : "";
                int at = text.indexOf("partitions:");
                Matcher t = tablesLine.matcher(at < 0 ? "" : text.substring(at));
                List<String> configured = t.find()
                        ? Arrays.stream(t.group(1).split(",")).map(String::trim).toList()
                        : List.of();
                for (String table : partitioned) {
                    if (!configured.contains(table)) {
                        offenders.add(module.getFileName() + " → " + table);
                    }
                }
            }
        }
        assertThat(found).as("파티션 테이블을 하나도 못 찾았다 — 마이그레이션 모양이 바뀌었나").isGreaterThanOrEqualTo(4);
        assertThat(offenders).as("outbox.partitions.tables 에 없으면 V1 이 만든 마지막 달 뒤로는 DEFAULT 로 간다").isEmpty();
    }

    /**
     * B-63: 한 서비스의 Flyway 버전 번호는 겹치지 않는다.
     *
     * <p>🐛 catalog 에 {@code V10__home_section.sql} 이 이미 있는데 재고 부족 아웃박스를 {@code V10__stock_shortage_outbox.sql}
     * 로 더했다(49a10fa). Flyway 는 같은 버전이 둘이면 <b>기동을 거부한다</b>("Found more than one migration with version 10") —
     * 단위 테스트는 Flyway 를 돌리지 않아 모두 초록이었고, 배포하는 순간 catalog 가 뜨지 않는다. V13 으로 옮겼다(docs/59 §0).
     *
     * <p>[JA] B-63: 一つのサービスの Flyway バージョン番号は重複しない。
     * 🐛 catalog に {@code V10__home_section.sql} がすでにあるのに、在庫不足アウトボックスを {@code V10__stock_shortage_outbox.sql} で足した(49a10fa)。
     * Flyway は同じバージョンが 2 つあると<b>起動を拒否する</b>("Found more than one migration with version 10") —
     * 単体テストは Flyway を動かさないので全部緑で、デプロイした瞬間 catalog が起動しない。V13 に移した(docs/59 §0)。
     */
    @Test
    @DisplayName("B-63: 서비스마다 Flyway 마이그레이션 버전이 유일하다")
    void flywayVersionsAreUnique() throws IOException {
        Pattern version = Pattern.compile("^V([0-9][0-9_.]*)__.+\\.sql$");
        List<String> offenders = new ArrayList<>();
        int dirs = 0;
        try (Stream<Path> paths = Files.walk(repoRoot(), 6)) {
            List<Path> migrationDirs = paths
                    .filter(Files::isDirectory)
                    .filter(p -> p.endsWith(Path.of("src", "main", "resources", "db", "migration")))
                    .filter(p -> !p.toString().contains("/build/") && !p.toString().contains("/bin/"))
                    .toList();
            for (Path dir : migrationDirs) {
                dirs++;
                Map<String, List<String>> byVersion = new TreeMap<>();
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path f : files.toList()) {
                        Matcher m = version.matcher(f.getFileName().toString());
                        if (m.matches()) {
                            // Flyway 는 1_1 과 1.1 을 같은 버전으로 본다.
                            // [JA] Flyway は 1_1 と 1.1 を同じバージョンとみなす。
                            String v = m.group(1).replace('_', '.').replaceAll("(\\.0+)+$", "");
                            byVersion.computeIfAbsent(v, k -> new ArrayList<>()).add(f.getFileName().toString());
                        }
                    }
                }
                byVersion.forEach((v, names) -> {
                    if (names.size() > 1) {
                        offenders.add(repoRoot().relativize(dir) + " V" + v + " → " + names);
                    }
                });
            }
        }
        assertThat(dirs).as("마이그레이션 디렉터리를 못 찾았다면 이 검사가 낡은 것이다").isGreaterThan(5);
        assertThat(offenders).as("같은 버전이 둘이면 Flyway 가 기동을 거부한다").isEmpty();
    }

    /**
     * B-97: JVM 충돌 기록은 파드가 사는 동안 남는 곳에 — 이미지는 {@code -XX:ErrorFile=/var/log/jvm/…} · 코어 덤프 끔, 자바 Deployment 는
     * 모두 그 경로에 {@code emptyDir}(크기 상한)을 붙인다.
     *
     * <p>🐛 2026-10-21 실습 8시간(docs/83 §2.8): catalog 파드가 JVM 내부 SIGSEGV 로 죽었는데 기록이 컨테이너 파일 시스템(/app)에 있어
     * 다시 뜨면서 사라졌다. hostPath 나 로그(Loki)가 아닌 이유 — 기록에 메모리 내용(토큰 · 이메일 조각)이 들어갈 수 있다.
     *
     * <p>[JA] JVM のクラッシュ記録は Pod が生きている間残る場所に — イメージは ErrorFile とコアダンプなし、Java の Deployment はすべて emptyDir。
     */
    @Test
    @DisplayName("B-97: JVM 충돌 기록은 /var/log/jvm 의 emptyDir(컨테이너가 다시 떠도 남는다) · 코어 덤프 없음 — 자바 Deployment 모두")
    void jvmCrashRecordsSurviveContainerRestart() throws IOException {
        String dockerfile = Files.readString(repoRoot().resolve("ops/Dockerfile.runtime"), StandardCharsets.UTF_8);
        assertThat(dockerfile).contains("-XX:ErrorFile=/var/log/jvm/hs_err_pid%p.log").contains("-XX:-CreateCoredumpOnCrash");
        List<String> checked = new ArrayList<>();
        try (Stream<Path> files = Files.list(repoRoot().resolve("k8s"))) {
            for (Path f : files.filter(x -> x.getFileName().toString().matches("(3[0-2]|4\\d)-.*\\.yaml")).sorted().toList()) {
                for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(f, StandardCharsets.UTF_8))) {
                    if (!(doc instanceof Map<?, ?> d) || !"Deployment".equals(d.get("kind"))) {
                        continue;
                    }
                    Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) d.get("spec")).get("template")).get("spec");
                    List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
                    for (Map<String, Object> c : containers) {
                        List<Map<String, Object>> mounts = (List<Map<String, Object>>) c.getOrDefault("volumeMounts", List.of());
                        Map<String, Object> mount = mounts.stream().filter(m -> "/var/log/jvm".equals(m.get("mountPath"))).findFirst().orElse(null);
                        assertThat(mount).as(f.getFileName() + " " + c.get("name") + " — /var/log/jvm 마운트").isNotNull();
                        Map<String, Object> volume = ((List<Map<String, Object>>) pod.get("volumes")).stream()
                                .filter(v -> mount.get("name").equals(v.get("name"))).findFirst().orElseThrow();
                        assertThat(volume).as(f.getFileName() + " — emptyDir 만(hostPath 는 노드에 남고 다른 파드가 읽는다)").containsKey("emptyDir");
                        assertThat((Map<String, Object>) volume.get("emptyDir")).as(f.getFileName() + " — 크기 상한").containsKey("sizeLimit");
                        checked.add(f.getFileName() + "/" + c.get("name"));
                    }
                }
            }
        }
        assertThat(checked).as("자바 서비스 13개(eureka · gateway · config + 백엔드 10)").hasSize(13);
    }

    /**
     * B-98: JRE 베이스 이미지는 정확한 판 + 다이제스트 하나 — {@code ops/Dockerfile.runtime} 에만 적고, 빌드 스크립트(ops/19 · ops/13)는 그 줄을
     * 읽으며, E2E 기본값도 같다.
     *
     * <p>🐛 2026-10-21 실습 8시간(docs/83 §2.8): 떠다니는 태그(`17-jre-jammy`)라 빌드마다 그날의 최신 패치가 들어왔고(운영 b7c5053 도 17.0.20.1 — 2026-10-21 에야 알았다),
     * JVM 충돌 · C2 컴파일 정지가 난 이미지에 어느 JVM 이 들었는지 저장소로는 알 수 없었다.
     *
     * <p>[JA] B-98: JRE ベースイメージは正確な版 + ダイジェスト一つ — {@code ops/Dockerfile.runtime} にだけ書き、ビルドスクリプト(ops/19 · ops/13)は
     * その行を読み、E2E の既定値も同じ。
     *
     * <p>[JA] 🐛 2026-10-21 実習 8 時間(docs/83 §2.8): 浮動タグ(`17-jre-jammy`)なのでビルドごとにその日の最新パッチが入り(本番 b7c5053 も
     * 17.0.20.1 — 2026-10-21 にやっと分かった)、JVM クラッシュ · C2 コンパイル停止が起きたイメージにどの JVM が入っていたかリポジトリからは
     * 分からなかった。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     *
     * <p>[JA] JRE ベースイメージは正確な版 + ダイジェスト一つ — Dockerfile.runtime にだけ書き、ビルドスクリプトはその行を読む。
     */
    @Test
    @DisplayName("B-98: JRE 이미지는 정확한 판 + 다이제스트로 고정 · 한 곳(Dockerfile.runtime)에만 — 떠다니는 태그 금지")
    void jreBaseImageIsPinnedInOnePlace() throws IOException {
        String dockerfile = Files.readString(repoRoot().resolve("ops/Dockerfile.runtime"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^ARG JRE_IMAGE=(\\S+)$").matcher(dockerfile);
        assertThat(m.find()).isTrue();
        String image = m.group(1);
        assertThat(image).as("판(예: 17.0.20.1_1) + 멀티 아키텍처 다이제스트")
                .matches("eclipse-temurin:\\d+\\.\\d+\\.\\d+(\\.\\d+)?_\\d+-jre-jammy@sha256:[0-9a-f]{64}");
        for (String script : List.of("ops/19-build-images.sh", "ops/13-k3s-deploy.sh")) {
            String body = Files.readString(repoRoot().resolve(script), StandardCharsets.UTF_8);
            assertThat(body).as(script + " — 기본값은 Dockerfile.runtime 의 줄을 읽는다").contains("s/^ARG JRE_IMAGE=//p");
            assertThat(body).as(script + " — 태그를 따로 적지 않는다").doesNotContainPattern("eclipse-temurin:\\d+[-.]");
        }
        String e2e = Files.readString(repoRoot().resolve("e2e-tests/src/test/java/com/project/e2e/SagaEndToEndTest.java"), StandardCharsets.UTF_8);
        assertThat(e2e).as("E2E 기본 JRE 도 같은 판").contains("\"E2E_JRE_IMAGE\", \"" + image + "\"");
    }

    /**
     * B-113: JRE 가 CVE-2026-114938 을 고친 판이 아니면 엔트리포인트가 {@code -XX:-UseBASE64Intrinsics} 를 준다 — 그리고 어디서도 다시 켜지 않는다.
     *
     * <p>2026-11-17 공개된 java.util.Base64 디코더의 메모리 손상("Java4Shell" — 보도 기준 CVSS 8.1, JDK 17 · 21 · 25 · 27, 고친 판 17.0.21.1 ·
     * 21.0.13.1 · 25.0.5.1 · 27.0.1.1). 이 시스템은 인증 전 외부 입력을 java.util.Base64 로 디코딩한다(포트원 웹훅 서명 헤더 · 패스키 응답 ·
     * 2FA 대기 토큰). 2026-11-18 에 Temurin 의 고친 판 이미지가 아직 없어 보도된 우회책(내장 함수 끄기)을 뒀고, 2026-12-01 21.0.13.1 로 올리며
     * 뺐다 — 수정판이면 옵션이 남아 있지 않아야 한다(남은 옵션은 '아직 열려 있다' 로 읽힌다).
     *
     * <p>[JA] JRE が CVE-2026-114938 の修正版でなければエントリーポイントが内蔵関数を切る — 修正版なら回避フラグを残さない。どこでも再び有効にしない。
     */
    @Test
    @DisplayName("B-113: JRE 가 CVE-2026-114938 수정판(17.0.21.1 · 21.0.13.1 …) 아래면 -XX:-UseBASE64Intrinsics, 수정판이면 남기지 않는다 — 매니페스트 · 스크립트에서 다시 켜지 않는다")
    void base64IntrinsicsStayOffUntilTheJreIsFixed() throws IOException {
        String dockerfile = Files.readString(repoRoot().resolve("ops/Dockerfile.runtime"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^ARG JRE_IMAGE=eclipse-temurin:(\\d+)\\.(\\d+)\\.(\\d+)(?:\\.(\\d+))?_").matcher(dockerfile);
        assertThat(m.find()).as("JRE 판을 읽는다(B-98 의 모양)").isTrue();
        int[] v = {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                m.group(4) == null ? 0 : Integer.parseInt(m.group(4))};
        // 판마다 첫 수정판(보도 · 2026-11-17 CPU). 모르는 판은 고쳐지지 않은 것으로 본다.
        // [JA] バージョンごとの最初の修正版(報道 · 2026-11-17 CPU)。知らないバージョンは修正されていないものとみなす。
        Map<Integer, int[]> fixed = Map.of(17, new int[] {17, 0, 21, 1}, 21, new int[] {21, 0, 13, 1},
                25, new int[] {25, 0, 5, 1}, 27, new int[] {27, 0, 1, 1});
        int[] f = fixed.get(v[0]);
        boolean patched = f != null && Arrays.compare(v, f) >= 0;
        String entry = dockerfile.lines().filter(l -> l.startsWith("ENTRYPOINT")).findFirst().orElse("");
        if (!patched) {
            assertThat(entry).as("JRE " + v[0] + "." + v[1] + "." + v[2] + "." + v[3]
                    + " 는 CVE-2026-114938 수정판 아래 — 엔트리포인트에 -XX:-UseBASE64Intrinsics(B-113)").contains("-XX:-UseBASE64Intrinsics");
            assertThat(entry.indexOf("-XX:-UseBASE64Intrinsics")).as("JAVA_OPTS 앞(다른 기본 옵션과 같은 자리)")
                    .isLessThan(entry.indexOf("${JAVA_OPTS}"));
        } else {
            // 2026-12-01 21.0.13.1 로 올리며 뺐다 — 수정판인데 우회 옵션이 남으면 '아직 열려 있다' 로 읽히고, 다음 사람이 뺄 때를 모른다
            // [JA] 2026-12-01 21.0.13.1 に上げて外した — 修正版なのに回避オプションが残ると「まだ開いている」と読まれ、次の人が外す時期が分からない
            assertThat(entry).as("JRE " + v[0] + "." + v[1] + "." + v[2] + "." + v[3]
                    + " 는 수정판 — 우회 옵션 -XX:-UseBASE64Intrinsics 를 남기지 않는다(B-113, docs/57 §20)").doesNotContain("UseBASE64Intrinsics");
        }
        // 어디서도 다시 켜지 않는다 — 매니페스트 · 오버레이 · 운영 스크립트 · compose
        // [JA] どこでも再び有効にしない — マニフェスト · オーバーレイ · 運用スクリプト · compose
        List<String> offenders = new ArrayList<>();
        for (String dir : List.of("k8s", "k8s-overlays", "ops")) {
            try (Stream<Path> files = Files.walk(repoRoot().resolve(dir))) {
                for (Path f2 : files.filter(Files::isRegularFile).filter(x -> x.toString().matches(".*\\.(ya?ml|sh|py)$")).toList()) {
                    if (Files.readString(f2, StandardCharsets.UTF_8).contains("+UseBASE64Intrinsics")) {
                        offenders.add(repoRoot().relativize(f2).toString());
                    }
                }
            }
        }
        assertThat(offenders).as("Base64 내장 함수를 다시 켜는 곳(B-113)").isEmpty();
    }

    /**
     * B-114: 프론트 nginx 이미지는 정확한 판 + 다이제스트, 세 곳(두 Dockerfile · ops/18 시험)이 같은 줄이고, 2026-11-18 공개된
     * 'NGINX2Root'(CVE-2026-123007 HTTP/2 원격 코드 실행 외 넷) 수정판 아래로 내려가지 않는다 — 1.30 갈래는 1.30.7, 1.31 갈래는 1.31.9 부터,
     * 1.30 아래 갈래는 지원이 끝나 수정판이 없다(예전 1.27). 그리고 프론트 nginx 는 HTTP/1.1 만 듣는다 — 손님의 HTTP/2 · 3 은 Cloudflare 가
     * 받고 안쪽(cloudflared → traefik → frontend)은 HTTP/1.1 이라, 켤 까닭 없이 그 코드 경로를 열지 않는다(resolver · mail 도 쓰지 않는다).
     *
     * <p>[JA] B-114: フロントの nginx イメージは正確な版 + ダイジェスト、三か所(二つの Dockerfile · ops/18 試験)が同じ行で、2026-11-18 公開の
     * 'NGINX2Root'(CVE-2026-123007 HTTP/2 リモートコード実行ほか四つ)の修正版未満に戻らない — 1.30 系は 1.30.7、1.31 系は 1.31.9 から、
     * 1.30 未満の系はサポートが終わって修正版がない(以前は 1.27)。そしてフロントの nginx は HTTP/1.1 だけを聞く — 客の HTTP/2 · 3 は
     * Cloudflare が受け、内側(cloudflared → traefik → frontend)は HTTP/1.1 なので、有効にする理由なくそのコードパスを開かない
     * (resolver · mail も使わない)。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     *
     * <p>[JA] フロントの nginx イメージは正確な版 + ダイジェスト、三か所同じ行、NGINX2Root の修正版未満に戻さない。HTTP/1.1 だけを聞く。
     */
    @Test
    @DisplayName("B-114: 프론트 nginx 는 NGINX2Root 수정판(1.30.7 · 1.31.9) 이상 · 다이제스트 고정 · 세 곳 같은 줄, nginx.conf 는 HTTP/1.1 만")
    void frontendNginxStaysOnAPatchedRelease() throws IOException {
        Pattern ref = Pattern.compile("nginx:(\\d+)\\.(\\d+)\\.(\\d+)-alpine@sha256:[0-9a-f]{64}");
        Map<String, String> images = new LinkedHashMap<>();
        for (String file : List.of("frontend/Dockerfile", "ops/Dockerfile.frontend-runtime", "ops/18-test-nginx-sse.sh")) {
            String body = Files.readString(repoRoot().resolve(file), StandardCharsets.UTF_8);
            assertThat(body).as(file + " — 태그만(1.27-alpine 같은) 쓰지 않는다").doesNotContainPattern("nginx:[0-9.]+-alpine(?!@sha256)[\"\\s]");
            Matcher m = ref.matcher(body);
            assertThat(m.find()).as(file + " — nginx:<판>-alpine@sha256:<다이제스트>").isTrue();
            images.put(file, m.group());
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = Integer.parseInt(m.group(3));
            boolean patched = major > 1 || minor >= 32 || (minor == 31 && patch >= 9) || (minor == 30 && patch >= 7);
            assertThat(patched).as(file + " — nginx " + major + "." + minor + "." + patch
                    + " 는 CVE-2026-123007 (NGINX2Root) 수정판 아래 — 1.30.7 · 1.31.9 이상(B-114)").isTrue();
        }
        assertThat(new HashSet<>(images.values())).as("세 곳이 같은 이미지 " + images).hasSize(1);

        String conf = Files.readString(repoRoot().resolve("frontend/nginx.conf"), StandardCharsets.UTF_8)
                .lines().map(l -> l.replaceFirst("#.*", "")).collect(Collectors.joining("\n"));
        assertThat(conf).as("frontend/nginx.conf — HTTP/1.1 만(B-114)")
                .doesNotContainPattern("\\bhttp2\\b").doesNotContainPattern("\\b(quic|http3)\\b")
                .doesNotContainPattern("(?m)^\\s*resolver\\s").doesNotContainPattern("(?m)^\\s*mail\\s*\\{");
    }

    /**
     * B-116: Elasticsearch 스타터를 쓰는 모듈은 {@code management.health.elasticsearch.enabled} 를 **명시**하고 기본값은 꺼짐이다.
     *
     * <p>Boot 는 스타터가 클래스패스에 있으면 ES health 지표를 자동으로 만든다. 운영(OCI)에는 ES 가 없어서(docs/74 — 기능 플래그
     * 1단계, 비율은 ES 를 띄운 뒤) 그 지표가 늘 실패하고 {@code /actuator/health} 가 **영구히 DOWN(503)** 이었다(2026-11-19 확인).
     * 파드는 Ready 였다 — 컨테이너 프로브는 {@code liveness} · {@code readiness} 그룹만 보기 때문이다. 문제는 가용성이 아니라
     * **신호가 죽는 것**이다: DB 가 정말 끊겨도 같은 503 이라 그 엔드포인트로 사고를 구분할 수 없다. ES 를 띄운 환경에서는
     * 환경 변수로 켠다.
     *
     * <p>[JA] B-116: Elasticsearch スターターを使うモジュールは {@code management.health.elasticsearch.enabled} を**明示**し、既定値はオフである。
     *
     * <p>[JA] Boot はスターターがクラスパスにあると ES の health インジケーターを自動で作る。本番(OCI)には ES がないため(docs/74 — 機能フラグ
     * 第 1 段階、比率は ES を立ち上げてから)そのインジケーターが常に失敗し、{@code /actuator/health} が**恒久的に DOWN(503)**だった
     * (2026-11-19 確認)。Pod は Ready だった — コンテナのプローブは {@code liveness} · {@code readiness} グループしか見ないからだ。問題は
     * 可用性ではなく**信号が死ぬこと**である: DB が本当に切れても同じ 503 なので、そのエンドポイントで障害を区別できない。ES を立ち上げた
     * 環境では環境変数で有効にする。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     *
     * <p>[JA] ES スターターを使うモジュールは health インジケーターを明示的に（既定はオフ）— ES のない環境で /actuator/health が
     * 恒久的に DOWN になり、信号として使えなくなるため。
     */
    @Test
    @DisplayName("B-116: ES 스타터를 쓰는 모듈은 management.health.elasticsearch.enabled 를 명시 · 기본값 꺼짐 — 영구 DOWN 금지")
    void elasticsearchHealthIndicatorIsOffWhereElasticsearchIsNotDeployed() throws IOException {
        Pattern enabled = Pattern.compile(
                "(?m)^[ \\t]*elasticsearch:[ \\t]*\\n(?:[ \\t]*#.*\\n|[ \\t]*\\n)*[ \\t]+enabled:[ \\t]*(\\S+)");
        List<Path> gradles;
        try (Stream<Path> walk = Files.walk(repoRoot(), 2)) {
            gradles = walk.filter(x -> x.getFileName().toString().equals("build.gradle")).toList();
        }
        int checked = 0;
        for (Path gradle : gradles) {
            if (!Files.readString(gradle, StandardCharsets.UTF_8).contains("spring-boot-starter-data-elasticsearch")) {
                continue;
            }
            Path dir = gradle.getParent();
            List<Path> ymls;
            try (Stream<Path> walk = Files.walk(dir.resolve("src/main/resources"), 1)) {
                ymls = walk.filter(x -> x.getFileName().toString().matches("application.*\\.yml")).toList();
            }
            String joined = String.join("\n", ymls.stream().map(x -> {
                try {
                    return Files.readString(x, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).toList());
            Matcher m = enabled.matcher(joined);
            assertThat(m.find()).as(dir.getFileName()
                    + " — ES 스타터를 쓰는 모듈은 management.health.elasticsearch.enabled 를 적는다(B-116)").isTrue();
            assertThat(m.group(1)).as(dir.getFileName() + " — 기본값은 꺼짐(환경 변수로만 켠다, B-116)")
                    .matches("(false|\\$\\{[A-Z0-9_]+:false\\})");
            checked++;
        }
        assertThat(checked).as("ES 스타터를 쓰는 모듈이 하나는 있어야 이 가드가 의미 있다").isPositive();
    }

    /**
     * B-122: {@code @CacheEvict(allEntries = true)} 를 쓰는 모듈의 Redis 캐시 작성기는 {@code BatchStrategies.scan(…)} — 기본(KEYS) 금지.
     *
     * <p>Spring Data Redis 의 기본 작성기는 캐시 비우기를 {@code KEYS <이름>::*} 로 한다. KEYS 는 공유 Redis(로그인 · 유입 제한 ·
     * 장바구니와 같이 쓴다)의 키 <b>전체</b>를 훑는 동안 Redis 를 막는다. catalog 가 먼저 고쳤고(결제 차감마다 KEYS 다섯), order 는
     * 그대로였다 — 2026-11-30 실습: 주문 쓰기마다 KEYS 다섯 · 키 4만 7천 개 · 부하 중 한 번 11 ~ 14ms, 키가 쌓일수록 회차마다
     * 주문 경로가 느려졌다(docs/91 §4-1-1). 기본 빌더({@code RedisCacheManager.builder(연결 팩토리)} · {@code create(…)})를 쓰지 않고
     * 작성기를 직접 준다.
     *
     * <p>[JA] allEntries を使うモジュールのキャッシュライターは BatchStrategies.scan — 既定の KEYS は共有 Redis の全キーを走査する間
     * Redis を止める(2026-11-30: 注文経路が回ごとに遅くなった)。
     */
    @Test
    @DisplayName("B-122: allEntries 비우기를 쓰는 모듈의 Redis 캐시는 SCAN 작성기 — 기본(KEYS)은 공유 Redis 전체를 막는다")
    void allEntriesEvictionUsesScanNotKeys() throws IOException {
        Pattern allEntries = Pattern.compile("allEntries\\s*=\\s*true");
        Pattern defaultBuilder = Pattern.compile(
                "RedisCacheManager\\s*\\.\\s*(builder\\s*\\(\\s*\\w*(?i:factory)\\w*\\s*\\)|create\\s*\\()");
        List<Path> gradles;
        try (Stream<Path> walk = Files.walk(repoRoot(), 2)) {
            gradles = walk.filter(x -> x.getFileName().toString().equals("build.gradle")).toList();
        }
        int checked = 0;
        for (Path gradle : gradles) {
            Path src = gradle.getParent().resolve("src/main/java");
            if (!Files.isDirectory(src)) {
                continue;
            }
            List<String> sources;
            try (Stream<Path> walk = Files.walk(src)) {
                sources = walk.filter(x -> x.toString().endsWith(".java")).map(x -> {
                    try {
                        return Files.readString(x, StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }).toList();
            }
            if (sources.stream().noneMatch(x -> allEntries.matcher(x).find())) {
                continue;
            }
            String module = gradle.getParent().getFileName().toString();
            assertThat(sources.stream().anyMatch(x -> x.contains("BatchStrategies.scan(")))
                    .as(module + " — allEntries 비우기를 쓰면 RedisCacheWriter.nonLockingRedisCacheWriter(…, BatchStrategies.scan(n)) (B-122)")
                    .isTrue();
            // 주석 줄(옛 설정을 남긴 것)은 빼고 본다 / [JA] コメント行(古い設定の残り)は除いて見る
            assertThat(sources.stream().map(x -> x.replaceAll("(?m)^\\s*(//|\\*|/\\*).*$", ""))
                    .filter(x -> defaultBuilder.matcher(x).find()).count())
                    .as(module + " — RedisCacheManager.builder(연결 팩토리) · create(…) 는 KEYS 작성기다(B-122)").isZero();
            checked++;
        }
        assertThat(checked).as("allEntries 를 쓰는 모듈이 하나는 있어야 이 가드가 의미 있다").isPositive();
    }

    /**
     * B-112: actuator 웹 노출은 읽기 넷(health · info · metrics · prometheus)만 — 모든 모듈의 설정 파일과 매니페스트 · compose 의 환경 변수.
     *
     * <p>서비스 앞에는 게이트웨이의 404(InternalEndpointBlockFilter, docs/57 §7)와 터널 경로(B-82)가 있지만, 클러스터 안에서는 파드에
     * 바로 닿는다(같은 네임스페이스 · kube-system — k8s/95). 게이트웨이 · 대부분의 서비스에는 actuator 를 지키는 인증이 없다.
     * 그래서 {@code refresh}(POST 로 설정 다시 읽기) · {@code gateway}(POST 로 라우트 추가) · {@code env} · {@code configprops} ·
     * {@code heapdump} · {@code loggers} 는 넣지 않는다. 2026-11-17: 게이트웨이 yml 에 {@code …, refresh, busrefresh} 가 남아 있었지만
     * {@code spring.config.import} 로 읽은 application-common.yml 이 우선해 실제로는 노출되지 않았다(죽은 설정 — 지웠다). 그 동작은
     * 게이트웨이의 {@code ActuatorExposureTest} 가 실제 기동으로 지킨다. 이 가드는 공통 목록을 포함해 어디에 넣어도 걸린다.
     *
     * <p>[JA] B-112: actuator の Web 公開は読み取りの四つ(health · info · metrics · prometheus)だけ — 全モジュールの設定ファイルと
     * マニフェスト · compose の環境変数。
     *
     * <p>[JA] サービスの前にはゲートウェイの 404(InternalEndpointBlockFilter, docs/57 §7)とトンネルの経路(B-82)があるが、クラスター内では
     * Pod に直接届く(同じ名前空間 · kube-system — k8s/95)。ゲートウェイ · 大半のサービスには actuator を守る認証がない。
     * そのため {@code refresh}(POST で設定を読み直す)· {@code gateway}(POST でルート追加)· {@code env} · {@code configprops} ·
     * {@code heapdump} · {@code loggers} は入れない。2026-11-17: ゲートウェイ yml に {@code …, refresh, busrefresh} が残っていたが、
     * {@code spring.config.import} で読んだ application-common.yml が優先して実際には公開されていなかった(死んだ設定 — 消した)。その動作は
     * ゲートウェイの {@code ActuatorExposureTest} が実際の起動で守る。このガードは共通リストを含め、どこに入れても引っかかる。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     *
     * <p>[JA] actuator の Web 公開は読み取りの四つだけ。クラスター内からは認証なしで届くので、refresh などの書き込み・秘密を出すものは入れない。
     */
    @Test
    @DisplayName("B-112: actuator 웹 노출은 health · info · metrics · prometheus 만(설정 파일 · 매니페스트 env) — refresh 등 쓰기 · 비밀 노출 금지")
    void actuatorWebExposureIsReadOnly() throws IOException {
        Set<String> allowed = Set.of("health", "info", "metrics", "prometheus");
        Pattern yml = Pattern.compile("(?m)^([ \\t]*)exposure:[ \\t]*\\n(?:\\1[ \\t]+#.*\\n|[ \\t]*\\n)*\\1[ \\t]+include:[ \\t]*(.+)$");
        Pattern props = Pattern.compile("(?m)^\\s*management\\.endpoints\\.web\\.exposure\\.include\\s*[=:]\\s*(.+)$");
        Pattern env = Pattern.compile("MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE");
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path resources = module.resolve("src/main/resources");
                if (!Files.isDirectory(resources)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(resources)) {
                    for (Path f : files.filter(x -> x.toString().matches(".*\\.(ya?ml|properties)$")).toList()) {
                        String rel = repoRoot().relativize(f).toString().replace('\\', '/');
                        String text = Files.readString(f, StandardCharsets.UTF_8);
                        List<String> values = new ArrayList<>();
                        Matcher y = yml.matcher(text);
                        while (y.find()) {
                            values.add(y.group(2));
                        }
                        Matcher p = props.matcher(text);
                        while (p.find()) {
                            values.add(p.group(1));
                        }
                        for (String v : values) {
                            checked++;
                            for (String id : v.replaceAll("#.*$", "").replaceAll("[\"'\\[\\]]", "").split(",")) {
                                if (!id.isBlank() && !allowed.contains(id.strip())) {
                                    offenders.add(rel + ": " + id.strip());
                                }
                            }
                        }
                    }
                }
            }
        }
        for (String dir : List.of("k8s", "k8s-overlays")) {
            try (Stream<Path> files = Files.walk(repoRoot().resolve(dir))) {
                for (Path f : files.filter(x -> x.toString().matches(".*\\.ya?ml$")).toList()) {
                    if (env.matcher(Files.readString(f, StandardCharsets.UTF_8)).find()) {
                        offenders.add(repoRoot().relativize(f) + ": MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE");
                    }
                }
            }
        }
        try (Stream<Path> files = Files.list(repoRoot())) {
            for (Path f : files.filter(x -> x.getFileName().toString().matches("docker-compose.*\\.ya?ml")).toList()) {
                if (env.matcher(Files.readString(f, StandardCharsets.UTF_8)).find()) {
                    offenders.add(f.getFileName() + ": MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE");
                }
            }
        }
        assertThat(offenders).as("actuator 웹 노출은 읽기 넷만 — 클러스터 안에서는 인증 없이 닿는다(B-112, docs/27 §8)").isEmpty();
        assertThat(checked).as("검사한 노출 목록(application-common.yml)").isGreaterThanOrEqualTo(1);
    }

    /**
     * B-111: prod 오버레이가 replicas 를 지우는 Deployment = k8s/70 의 HPA 대상.
     *
     * <p>HPA 가 소유한 Deployment 에 replicas 가 남아 있으면 {@code kubectl apply} 마다 매니페스트 값으로 떨어졌다가 HPA 가 다시
     * 올린다(그 사이가 장애다). 🐛 chat-service 는 2026-11-01 Redis 팬아웃(B-107)으로 HPA 1 ~ 3 이 생겼는데 이 목록에 들지 않아,
     * 늘어난 상태에서 오버레이를 apply 하면 1 로 떨어져 접속 중인 STOMP 세션이 끊길 수 있었다(2026-11-14 문서 점검에서 발견 —
     * 운영은 ops/28 local 이라 이 오버레이를 apply 하지 않아 실제로 나지는 않았다). 반대로 HPA 가 없는 것(eureka · saga-projection
     * — 대기 복제본이 num.standby.replicas 와 짝)을 넣으면 replicas 가 기본값 1 이 된다.
     *
     * <p>[JA] B-111: prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。
     *
     * <p>[JA] HPA が所有する Deployment に replicas が残っていると、{@code kubectl apply} のたびにマニフェストの値に落ちてから HPA がまた
     * 上げる(その間が障害だ)。🐛 chat-service は 2026-11-01 の Redis ファンアウト(B-107)で HPA 1 ~ 3 ができたのにこのリストに入っておらず、
     * 増えた状態でオーバーレイを apply すると 1 に落ちて接続中の STOMP セッションが切れうった(2026-11-14 文書点検で発見 — 本番は
     * ops/28 local でこのオーバーレイを apply しないため実際には起きなかった)。逆に HPA のないもの(eureka · saga-projection — 待機
     * レプリカが num.standby.replicas と対)を入れると replicas が既定値 1 になる。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     *
     * <p>[JA] prod オーバーレイが replicas を消す Deployment = k8s/70 の HPA 対象。chat に HPA ができたのにリストになかった。
     */
    @Test
    @DisplayName("B-111: prod 오버레이의 replicas 제거 대상 = k8s/70 의 HPA 대상(빠지면 apply 마다 떨어지고, 더하면 기본값 1)")
    void prodOverlayRemovesReplicasExactlyForHpaTargets() throws IOException {
        Set<String> hpaTargets = new TreeSet<>();
        Matcher m = Pattern.compile("scaleTargetRef:\\s*\\{[^}]*kind:\\s*Deployment,\\s*name:\\s*([a-z-]+)\\s*}")
                .matcher(Files.readString(repoRoot().resolve("k8s/70-autoscaling.yaml"), StandardCharsets.UTF_8));
        while (m.find()) {
            hpaTargets.add(m.group(1));
        }
        assertThat(hpaTargets).as("k8s/70 의 HPA 대상").contains("chat-service", "catalog-service").doesNotContain("eureka-server");

        String overlay = Files.readString(repoRoot().resolve("k8s-overlays/prod/kustomization.yaml"), StandardCharsets.UTF_8);
        Matcher patch = Pattern.compile("- path: patch-remove-replicas\\.yaml\\s*\\n\\s*target:\\s*\\n\\s*kind: Deployment\\s*\\n\\s*name: \"([^\"]+)\"")
                .matcher(overlay);
        assertThat(patch.find()).as("prod 오버레이의 replicas 제거 패치").isTrue();
        Set<String> removed = new TreeSet<>(Arrays.asList(patch.group(1).split("\\|")));
        assertThat(removed).as("replicas 를 지우는 대상 = HPA 대상").isEqualTo(hpaTargets);
    }

    /**
     * B-110: Kafka 컨슈머의 오프셋 기본값은 earliest — {@code latest} 는 이유가 적힌 허용 목록만.
     *
     * <p>오프셋이 없을 때(그룹이 처음 뜸 · 무활동 7일로 만료 · <b>새 Kafka 클러스터로 옮김</b>) {@code latest} 는 그 전에 들어온 메시지를 건너뛴다.
     * 🐛 2026-11-05 까지 catalog(결제 확정 차감) · coupon 셋 · order 둘(결제 응답 · 배송 상태) · chat(메시지 저장)이 latest 라, 브로커를
     * 옮기는 순간(docs/89 §2-1) 결제됐는데 결제 전인 주문 · 저장되지 않은 대화가 남을 수 있었다. 모두 다시 읽어도 안전하다(처리 원장 · 사가의
     * 상태 확인 · 앞으로만 가는 전이 · 같은 _id 저장). Kafka 의 기본값이 latest 이므로 그룹을 두는 팩토리는 값을 늘 적는다.
     * 허용: notification 의 접속 알림(presence) — 옛 접속을 다시 알리면 안 된다(N-M5).
     *
     * <p>[JA] B-110: Kafka コンシューマーのオフセット既定値は earliest — {@code latest} は理由が書かれた許可リストだけ。
     *
     * <p>[JA] オフセットがないとき(グループの初回起動 · 無活動 7 日で失効 · <b>新しい Kafka クラスターへ移行</b>){@code latest} はそれ以前に
     * 来たメッセージを飛ばす。🐛 2026-11-05 まで catalog(決済確定の在庫減算)· coupon 三つ · order 二つ(決済応答 · 配送状態)·
     * chat(メッセージ保存)が latest で、ブローカーを移す瞬間(docs/89 §2-1)に決済済みなのに決済前の注文 · 保存されない会話が残りえた。
     * どれも読み直しても安全だ(処理台帳 · サガの状態確認 · 前にだけ進む遷移 · 同じ _id の保存)。Kafka の既定値が latest なので、
     * グループを置くファクトリは値を常に書く。許可: notification の接続通知(presence)— 古い接続を再通知してはならない(N-M5)。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     *
     * <p>[JA] Kafka コンシューマーのオフセット既定は earliest — latest は理由付きの許可リストだけ。オフセットがないとき latest はそれ以前の
     * メッセージを飛ばす。新しいクラスターへ移す瞬間に「決済済みなのに未決済」が残りうった。
     */
    @Test
    @DisplayName("B-110: 컨슈머 오프셋 기본값은 earliest — latest 는 허용 목록(접속 알림)만, 그룹을 두는 팩토리는 값을 늘 적는다")
    void consumersReadFromTheStartWhenOffsetsAreMissing() throws IOException {
        java.util.Set<String> allowedLatest = java.util.Set.of(
                "notification-service/src/main/java/com/project/notification_service/listener/NotificationEventListener.java");
        Pattern latest = Pattern.compile("AUTO_OFFSET_RESET_CONFIG\\s*,\\s*\"latest\"|auto\\.offset\\.reset\\s*=\\s*latest|auto-offset-reset:\\s*latest");
        List<String> offenders = new ArrayList<>();
        List<String> unset = new ArrayList<>();
        int factories = 0;
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path main = module.resolve("src/main");
                if (!Files.isDirectory(main)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(main)) {
                    for (Path f : files.filter(x -> x.toString().matches(".*\\.(java|ya?ml|properties)$")).toList()) {
                        String rel = repoRoot().relativize(f).toString().replace('\\', '/');
                        String text = Files.readString(f, StandardCharsets.UTF_8);
                        String code = rel.endsWith(".java") ? stripComments(text) : text;
                        if (latest.matcher(code).find() && !allowedLatest.contains(rel)) {
                            offenders.add(rel);
                        }
                        if (rel.endsWith(".java")) {
                            int groups = count(code, "ConsumerConfig.GROUP_ID_CONFIG");
                            factories += groups;
                            if (groups > count(code, "ConsumerConfig.AUTO_OFFSET_RESET_CONFIG")) {
                                unset.add(rel);
                            }
                        }
                    }
                }
            }
        }
        assertThat(offenders).as("latest 는 그 전의 메시지를 건너뛴다 — earliest 로(다시 읽어도 안전한지 확인하고), 정말 필요하면 이유와 함께 허용 목록에(B-110)")
                .isEmpty();
        assertThat(unset).as("Kafka 기본값은 latest — 그룹을 두는 팩토리는 AUTO_OFFSET_RESET_CONFIG 를 적는다(B-110)").isEmpty();
        assertThat(factories).as("검사한 컨슈머 팩토리가 있다").isGreaterThan(10);
    }

    /**
     * B-115: Kafka JSON 역직렬화의 신뢰 패키지에 {@code "*"} 금지 — 메시지 DTO 패키지만({@code KafkaTrustedPackages}).
     *
     * <p>🐛 2026-11-19 까지 10곳이 {@code addTrustedPackages("*")} 였다. 컨슈머가 헤더({@code __TypeId__})를 따르므로 토픽에 쓸 수 있는
     * 누구든 헤더 하나로 클래스패스의 아무 클래스나 만들게 할 수 있었다(Jackson 가젯의 입구, docs/57 §22).
     *
     * <p>[JA] B-115: Kafka JSON デシリアライズの信頼パッケージに {@code "*"} 禁止 — メッセージ DTO パッケージだけ({@code KafkaTrustedPackages})。
     *
     * <p>[JA] 🐛 2026-11-19 まで 10 か所が {@code addTrustedPackages("*")} だった。コンシューマーがヘッダー({@code __TypeId__})に従うので、
     * トピックに書ける誰でもヘッダー一つでクラスパスの任意のクラスを作らせることができた(Jackson ガジェットの入口、docs/57 §22)。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     *
     * <p>[JA] Kafka JSON デシリアライズの信頼パッケージに "*" 禁止 — メッセージ DTO パッケージだけ。
     */
    @Test
    @DisplayName("B-115: Kafka JSON 역직렬화의 신뢰 패키지에 \"*\" 금지 — 메시지 DTO 패키지만(KafkaTrustedPackages)")
    void kafkaJsonTrustsOnlyMessageDtoPackages() throws IOException {
        Pattern wildcard = Pattern.compile("addTrustedPackages\\(\\s*\"\\*\"\\s*\\)|trusted[.-]packages\\s*[:=]\\s*[\"']?\\*");
        List<String> offenders = new ArrayList<>();
        int trusted = 0;
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path main = module.resolve("src/main");
                if (!Files.isDirectory(main)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(main)) {
                    for (Path f : files.filter(x -> x.toString().matches(".*\\.(java|ya?ml|properties)$")).toList()) {
                        String rel = repoRoot().relativize(f).toString().replace('\\', '/');
                        String text = Files.readString(f, StandardCharsets.UTF_8);
                        String code = rel.endsWith(".java") ? stripComments(text) : text;
                        if (wildcard.matcher(code).find()) {
                            offenders.add(rel);
                        }
                        trusted += count(code, "KafkaTrustedPackages.trustMessageDtos(");
                    }
                }
            }
        }
        assertThat(offenders).as("\"*\" 는 헤더 하나로 아무 클래스나 만들게 한다 — KafkaTrustedPackages.trustMessageDtos 로(B-115)").isEmpty();
        assertThat(trusted).as("메시지 DTO 패키지만 믿는 역직렬화기가 있다").isGreaterThanOrEqualTo(10);
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
