package com.project.userservice.controller;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.project.userservice.service.NotificationService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/api/")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    
    @Operation(summary = "ログアウト通知のストリーム(SSE)",
            description = "ほかの場所でログインしてこのセッションが切られると Logout が届く。Authorization: Bearer ヘッダーが要る(EventSource では送れないので fetch で読む)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(mediaType = "text/event-stream", schema = @Schema(type = "string")))
    @GetMapping(value = "/sse", produces = "text/event-stream; charset=utf-8")
    public SseEmitter streamNotifications(@AuthenticationPrincipal UserDetails userDetails, 
    HttpServletRequest request, HttpServletResponse response) {

        // userId 만 — username(실명 · provider_id)은 남기지 않는다.
        // [JA] userId だけ — username(実名 · provider_id)は残さない。
        log.debug("SSE 연결 시도: userId={}", userDetails instanceof com.project.userservice.security.service.UserDetailsImpl u
                ? u.getId() : null);

        String authorization = request.getHeader("Authorization");

        // ⚠️ 이 헤더(와 substring(7) — 토큰 전문)를 **절대 로그에 찍지 말 것.** 유효한 액세스 토큰이 평문으로 남아,
        // 로그를 읽을 수 있는 사람은 누구나 만료 전까지 **그 사용자를 사칭**할 수 있다. SSE 는 접속 · 토큰 갱신마다
        // 지나므로 계속 쌓이고, 로그 수집기로 나가면 회수할 방법도 없다.
        //
        // 세션 id 는 JwtUtils 가 토큰을 해석해야 나온다.
        // [JA] ⚠️ このヘッダーを**絶対にログに出さないこと。**以前は二行あった(Authorization ヘッダーと、トークンから取り出した Session ID — 実はトークン全文だった)。
        //      どちらも有効なアクセストークンを平文で残す。ログを読める人は誰でもそのトークンで**そのユーザーになりすませる** — 期限切れまで。
        //      しかも SSE は接続のたびに出力され、トークン更新のたびに再び出力される(TokenRefresher が期限の 10 秒前に更新する)。
        //      ログ収集基盤に出た瞬間に回収する方法もない。
        //      二行目は名前まで誤っていた。substring(7) はセッション id ではなくトークン全文だ。
        //      セッション id は JwtUtils がトークンを解析して初めて出てくる。
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            // "Bearer " 로 시작하는지도 본다 — 아니면 substring(7) 이 엉뚱한 문자열을 잘라내거나
            // StringIndexOutOfBounds 로 죽는다.
            // [JA] "Bearer " で始まるかも見る — でなければ substring(7) が的外れな文字列を切り出すか、
            //      StringIndexOutOfBounds で落ちる。
            log.warn("Authorization 헤더가 없거나 Bearer 형식이 아닙니다 — SSE 구독을 거절합니다");
            return null;
        }

        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Connection", "keep-alive");  // http 1.1에서는 기본값이 keep-alive [JA] HTTP 1.1 では既定値が keep-alive
        response.setHeader("Cache-Control", "no-cache");

        return notificationService.createEmitter(authorization.substring("Bearer ".length()));
    }


}