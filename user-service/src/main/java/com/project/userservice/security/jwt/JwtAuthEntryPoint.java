package com.project.userservice.security.jwt;

import tools.jackson.databind.json.JsonMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

@Component
public class JwtAuthEntryPoint implements AuthenticationEntryPoint {

    private static final Logger logger = LoggerFactory.getLogger(JwtAuthEntryPoint.class);

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException authException)
            throws IOException, ServletException {
        // 로그인 전 · 만료 토큰의 401 은 정상 흐름이다 — DEBUG(ERROR 로 남기면 운영 ERROR 의 큰 몫이 된다, docs/99 §4).
        // [JA] ログイン前 · 期限切れトークンの 401 は正常な流れ — DEBUG(ERROR にすると本番 ERROR の大きな割合になる)。
        logger.debug("401 — {} ({})", authException.getClass().getSimpleName(), request.getServletPath());

        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        final Map<String, Object> body = new HashMap<>();
        body.put("status", HttpServletResponse.SC_UNAUTHORIZED);
        body.put("error", "Unauthorized");
        body.put("message", authException.getMessage());
        body.put("path", request.getServletPath());

        final JsonMapper mapper = com.project.common.json.PlainJson.MAPPER;
        mapper.writeValue(response.getOutputStream(), body);
    }

}
