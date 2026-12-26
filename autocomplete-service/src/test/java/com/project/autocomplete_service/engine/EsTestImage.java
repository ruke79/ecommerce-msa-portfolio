package com.project.autocomplete_service.engine;

import org.testcontainers.utility.DockerImageName;

/**
 * 시험이 띄울 Elasticsearch 이미지 — 기본은 운영 · 실습과 같은 8.15.5, 환경 변수 {@code ES_TEST_IMAGE} 로 다른 판을 시험한다
 * (예: {@code ES_TEST_IMAGE=elasticsearch:9.5.8 ./gradlew test -PcontainersOnly} — 서버를 올리기 전에 같은 시험을 새 판으로).
 *
 * <p>[JA] テストが起動する Elasticsearch イメージ。既定は本番 · 実習と同じ 8.15.5、環境変数 ES_TEST_IMAGE で別の版を試す
 * （サーバーを上げる前に同じテストを新しい版で）。
 */
public final class EsTestImage {

    static final String DEFAULT = "elasticsearch:8.15.5";

    private EsTestImage() {
    }

    public static String name() {
        String v = System.getenv("ES_TEST_IMAGE");
        return v == null || v.isBlank() ? DEFAULT : v.trim();
    }

    public static DockerImageName image() {
        return DockerImageName.parse(name()).asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch");
    }

    /** 이미지 태그의 주 버전("8" · "9"). [JA] イメージタグのメジャーバージョン。 */
    public static String serverMajor() {
        String n = name();
        String tag = n.substring(n.lastIndexOf(':') + 1);
        int dot = tag.indexOf('.');
        return dot > 0 ? tag.substring(0, dot) : tag;
    }
}
