package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * k6 의 응답 판정(ops/k6/lib.js ok) — 검색이 상한을 넘어 '찾지 못함' 200(searchTimedOut, 2026-12-06 전에는 503)을 받으면 실패로 센다.
 * 세지 않으면 매일 시험(docs/106) · 천장 측정이 손님이 결과를 받지 못한 검색을 성공으로 적고, 멈춤 판정(5xx > 1%)도 지나친다.
 * [JA] k6 の応答判定 — 検索の「見つけられない」200 を失敗に数える。数えないと毎日の試験が結果のない検索を成功と書く。
 */
@DisplayName("k6 — 검색 '찾지 못함' 200 은 실패로 센다 (docs/111 §3)")
class K6SearchTimedOutTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 ok() 가 200 · JSON 의 searchTimedOut:true 를 search_timed_out 과 errors_5xx 에 함께 센다")
    void timedOutSearchIsAFailure() throws Exception {
        String lib = Files.readString(root().resolve("ops/k6/lib.js"));
        assertThat(lib).contains("new Counter('search_timed_out')");
        Matcher ok = Pattern.compile("(?s)export function ok\\(res, name, expected = 200\\) \\{(.*?)\\n}\\n").matcher(lib);
        assertThat(ok.find()).as("lib.js 의 ok()").isTrue();
        Matcher block = Pattern.compile("(?s)if \\(res\\.status === 200 && isJson && [^\\n]*\"searchTimedOut\":true[^\\n]*\\{(.*?)\\n  }").matcher(ok.group(1));
        assertThat(block.find()).as("ok() 에 searchTimedOut 판정이 없다").isTrue();
        assertThat(block.group(1)).contains("searchTimedOut.add(1").contains("errors5xx.add(1");
    }
}
