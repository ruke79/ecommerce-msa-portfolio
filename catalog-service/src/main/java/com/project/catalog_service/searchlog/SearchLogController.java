package com.project.catalog_service.searchlog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.project.common.observability.SyntheticTraffic;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 검색 비컨 받기 — {@code POST /api/search-log}, 로그인 없이(게이트웨이 전용 라우트 · 유입 제한, AdminWriteInterceptor 의 예외 하나).
 *
 * <p>본문은 JSON 이지만 {@code text/plain} 으로도 받는다 — 화면이 {@code navigator.sendBeacon} 으로 보내는데, 브라우저에 따라
 * {@code application/json} Blob 의 비컨을 거절한다. 그래서 문자열로 받아 직접 읽는다.
 * {@code {"sessionId":"<8 ~ 64자 영숫자 · - · _>","events":[{"q":"검색어","results":12}, …]}} — 한 통에 20개까지 · 8KB 까지.
 * 응답은 언제나 본문 없음(비컨은 응답을 읽지 않는다): 받으면 204, 모양이 틀리면 400, 너무 크면 413.
 *
 * <p>[JA] 検索ビーコンの受け口 — ログイン不要。本文は JSON だが text/plain でも受ける(sendBeacon の都合)。一通 20 件 · 8KB まで、
 * 応答は本文なし(204 · 400 · 413)。
 */
@RestController
@RequiredArgsConstructor
public class SearchLogController {

    public static final String PATH = "/api/search-log";
    static final int MAX_EVENTS = 20;
    static final int MAX_BODY = 8 * 1024;
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private final SearchLogIngest ingest;
    private final ObjectMapper json;

    @Operation(summary = "検索語を記録する(ビーコン)",
            description = "本文は {\"sessionId\":\"…\",\"events\":[{\"q\":\"…\",\"results\":12}]}。sessionId は英数字と _ - で 8 〜 64 文字、events は 1 〜 20 件。")
    @ApiResponse(responseCode = "204", description = "OK", content = @Content)
    @ApiResponse(responseCode = "400", description = "形式の誤り", content = @Content)
    @ApiResponse(responseCode = "413", description = "本文が大きすぎる", content = @Content)
    @PostMapping(PATH)
    public ResponseEntity<Void> record(@RequestBody(required = false) String body, HttpServletRequest request) {
        if (body == null || body.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        if (body.length() > MAX_BODY) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().build();
        }
        String sessionId = root.path("sessionId").asText("");
        JsonNode events = root.path("events");
        if (!SESSION.matcher(sessionId).matches() || !events.isArray() || events.isEmpty() || events.size() > MAX_EVENTS) {
            return ResponseEntity.badRequest().build();
        }
        if (SyntheticTraffic.SYNTHETIC.equals(SyntheticTraffic.classify(request.getHeader(SyntheticTraffic.HEADER)))) {
            // 합성 요청의 검색은 적지 않는다(docs/133 §7-2) — 모양 검사는 위에서 손님과 똑같이 했다(여정이 비컨의 모양도 확인한다).
            // [JA] 合成リクエストの検索は記録しない — 形の検査は上で客と同じに済ませた。
            ingest.skipSynthetic(events.size());
            return ResponseEntity.noContent().build();
        }
        List<SearchLogIngest.Entry> entries = new ArrayList<>(events.size());
        for (JsonNode e : events) {
            JsonNode q = e.path("q");
            JsonNode results = e.path("results");
            entries.add(new SearchLogIngest.Entry(q.isTextual() ? q.asText() : null,
                    results.canConvertToInt() ? results.asInt() : null));
        }
        ingest.accept(sessionId, entries, SearchOriginHasher.clientIp(request));
        return ResponseEntity.noContent().build();
    }
}
