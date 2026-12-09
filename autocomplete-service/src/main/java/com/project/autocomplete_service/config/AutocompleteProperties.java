package com.project.autocomplete_service.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 자동완성 설정(docs/105 §14 · §15). [JA] 自動補完の設定。
 *
 * @param maxLimit      한 번에 돌려줄 제안의 상한(요청의 limit 은 1 ~ 이 값)
 * @param topK          접두사마다 미리 정해 두는 제안 수(Trie 세대 키의 값 길이) — maxLimit 이상
 * @param maxPrefix     Trie 가 키로 만드는 접두사의 최대 글자 수. 더 긴 입력은 이 길이의 키에서 걸러 낸다
 * @param localCacheTtl 파드 메모리 캐시(같은 접두사가 짧은 시간에 되풀이된다 — 앞단 캐시 밖의 몫)
 * @param redis         Trie 전용 Redis — 앱 노드의 공용 Redis(세션 · 토큰 · 유입 제한)와 다른 인스턴스(docs/105 §4 · §14-2)
 * @param es            ES 엔진 — 없는 배포(운영 OCI)는 enabled=false, 그러면 플래그와 상관없이 Trie 만
 * @param build         사전 다시 만들기
 */
@ConfigurationProperties("autocomplete")
public record AutocompleteProperties(
        @DefaultValue("10") int maxLimit,
        @DefaultValue("10") int topK,
        @DefaultValue("30") int maxPrefix,
        @DefaultValue("30s") Duration localCacheTtl,
        @DefaultValue Redis redis,
        @DefaultValue Es es,
        @DefaultValue Build build) {

    public AutocompleteProperties {
        topK = Math.max(topK, maxLimit);
    }

    /**
     * @param memoryShare 새 세대가 쓸 수 있는 maxmemory 의 몫 — 세대 둘(지금 · 새) + 여유(docs/105 §14-2: 0.4)
     * [JA] memoryShare は新しい世代が使える maxmemory の取り分 — 世代二つ(今 · 新)+ 余裕(docs/105 §14-2: 0.4)
     */
    public record Redis(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("localhost") String host,
            @DefaultValue("6379") int port,
            @DefaultValue("") String password,
            @DefaultValue("false") boolean ssl,
            @DefaultValue("500ms") Duration timeout,
            @DefaultValue("0.4") double memoryShare,
            @DefaultValue("7d") Duration generationTtl) {
    }

    /**
     * @param username · password 비어 있지 않으면 기본 인증(운영 ES 는 보안을 켠다 — docs/112 §8, Secret es-client). 비면 인증 없이(실습 · 데모).
     * [JA] @param username · password 空でなければ基本認証(本番 ES はセキュリティを有効にする — docs/112 §8, Secret es-client)。空なら認証なし(実習 · デモ)。
     */
    public record Es(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("http://localhost:9200") String url,
            @DefaultValue("ac-suggest") String alias,
            @DefaultValue("500ms") Duration timeout,
            @DefaultValue("true") boolean fuzzy,
            @DefaultValue("") String username,
            @DefaultValue("") String password) {

        /** 기본 인증 머리 값 — 사용자가 없으면 null. */
        // [JA] 基本認証ヘッダー値 — ユーザーがなければ null。
        public String basicAuth() {
            if (username == null || username.isBlank()) {
                return null;
            }
            return "Basic " + java.util.Base64.getEncoder().encodeToString(
                    (username + ":" + (password == null ? "" : password)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public String toString() {
            return "Es[enabled=" + enabled + ", url=" + url + ", alias=" + alias + ", user=" + (username == null || username.isBlank() ? "-" : username)
                    + ", password=" + (password == null || password.isEmpty() ? "-" : "(" + password.length() + ")") + "]";
        }
    }

    /**
     * @param checkInterval  원본의 지문을 보는 주기 — 바뀌었으면 다시 만든다
     * @param maxAge         지문이 같아도 이보다 오래된 세대는 다시 만든다(엔진이 비었을 때도 곧바로)
     * @param lockTtl        여러 파드 가운데 하나만 만든다(전용 Redis 의 SET NX)
     * @param quietStartUtc  이 시각(UTC, 시) 부터 quietEndUtc 전까지는 만들지 않는다 — 백업 창 02:45 ~ 05:15 UTC(docs/22)
     * [JA] checkInterval は元データの指紋を見る周期、maxAge は指紋が同じでもこれより古い世代を作り直す、lockTtl は複数 Pod のうち一つだけが作る(専用 Redis の SET NX)、quietStartUtc ~ quietEndUtc の間は作らない — バックアップ窓 02:45 ~ 05:15 UTC(docs/22)
     */
    public record Build(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("10m") Duration checkInterval,
            @DefaultValue("24h") Duration maxAge,
            @DefaultValue("15m") Duration lockTtl,
            @DefaultValue("2") int quietStartUtc,
            @DefaultValue("6") int quietEndUtc) {
    }
}
