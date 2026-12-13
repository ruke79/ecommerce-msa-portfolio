package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 🐛 주문 경로가 회차마다 느려졌다(2026-11-30 실습, docs/91 §4-1-1) — {@code @CacheEvict(allEntries = true)} 의 비우기가
 * {@code KEYS <이름>::*} 였다.
 *
 * <p>주문 생성 · 입금 안내 · 취소 · 결제마다 캐시 다섯 개를 비운다. 기본 작성기는 KEYS 로 공유 Redis 의 키 <b>전체</b>를 훑고, 그동안
 * Redis 는 다른 명령(게이트웨이 유입 제한 · 로그인 · 장바구니)을 받지 못한다 — 실습 키 4만 7천 개에 한 번 1.5ms(부하 중 11 ~ 14ms).
 * 비우기를 SCAN 으로 바꾼 뒤에도 느려 Spring 캐시를 걷어 냈고(2026-11-30), 남은 캐시 관리자도 2026-12-13 에 뺐다(docs/120 C0).
 *
 * <p>[JA] 注文経路が回ごとに遅くなった — allEntries の消去が KEYS だった。共有 Redis の全キーを走査する間 Redis を止める。
 * SCAN にしても遅く Spring キャッシュを外し(2026-11-30)、残ったキャッシュマネージャーも 2026-12-13 に外した。
 */
@DisplayName("order-service — Spring 캐시 없음(예전: 주문 쓰기마다 공유 Redis 전체를 훑는 비우기)")
class OrderCacheClearScanTest {

    /**
     * SCAN 도 키 전체를 훑는다 — 쓰기 한 번에 캐시 다섯 × 약 100 왕복이라 실습 주문 p99 가 9초가 됐다(2026-11-30). 그래서 order 의 Redis
     * 캐시는 걷어 냈다({@code OrderCacheService} 주석). 다시 넣으려면 그 손님의 키만 지울 수 있는 모양으로 — 이 시험을 고친다.
     *
     * <p>[JA] SCAN も全キーを走査する — 書き込み一回でキャッシュ五つ × 約 100 往復、注文 p99 が 9 秒になった。order の Redis キャッシュは外した。
     */
    @Test
    @DisplayName("🔴 order-service 코드에 @Cacheable · @CacheEvict · @CachePut · @Caching · @EnableCaching · 캐시 관리자가 없다 — 주문 쓰기마다 공유 Redis 전체를 훑었다")
    void noSpringCacheAnnotations() throws IOException {
        Path src = Path.of("src/main/java");
        List<String> offenders;
        try (Stream<Path> walk = Files.walk(src)) {
            offenders = walk.filter(x -> x.toString().endsWith(".java")).filter(x -> {
                try {
                    String code = Files.readString(x, StandardCharsets.UTF_8)
                            .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                    // 2026-12-13(docs/120 C0) 남아 있던 캐시 관리자(@EnableCaching · RedisCacheManager)도 걷어 냈다 — 다시 생기지 않게 함께 본다
                    // [JA] 残っていたキャッシュマネージャーも外した — 再び現れないよう一緒に見る。
                    return code.matches("(?s).*@(?:[\\w.]+\\.)?(Cacheable|CacheEvict|CachePut|Caching|EnableCaching)\\b.*")   // 패키지째 쓴 것도 / [JA] 完全修飾名も
                            || code.matches("(?s).*\\b(RedisCacheManager|CacheManager)\\b.*");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).map(Path::toString).toList();
        }
        assertThat(Files.isDirectory(src)).as("order-service 모듈 디렉터리에서 돈다").isTrue();
        assertThat(offenders).isEmpty();
    }
}
