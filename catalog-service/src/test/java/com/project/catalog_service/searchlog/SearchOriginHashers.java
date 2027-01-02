package com.project.catalog_service.searchlog;

import java.time.Clock;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 다른 패키지의 시험이 시각을 정해 출처 해시를 만들 때 쓴다. [JA] 別パッケージのテストが時刻を決めて出所ハッシュを作るための入口。 */
public final class SearchOriginHashers {

    private SearchOriginHashers() {
    }

    public static SearchOriginHasher at(StringRedisTemplate redis, Clock clock) {
        return new SearchOriginHasher(redis, clock);
    }
}
