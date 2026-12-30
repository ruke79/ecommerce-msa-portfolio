package com.project.common.exception;

import java.util.ArrayList;
import java.util.List;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@ControllerAdvice
public class CustomRestExceptionHandler extends ResponseEntityExceptionHandler {

    // 400

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(final MethodArgumentNotValidException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final List<String> errors = new ArrayList<String>();
        for (final FieldError error : ex.getBindingResult().getFieldErrors()) {
            errors.add(error.getField() + ": " + error.getDefaultMessage());
        }
        for (final ObjectError error : ex.getBindingResult().getGlobalErrors()) {
            errors.add(error.getObjectName() + ": " + error.getDefaultMessage());
        }
        // ex.getLocalizedMessage() 는 "Validation failed for argument [0] in public ... Controller.method(...)" —
        // 컨트롤러의 메서드 시그니처다. 무엇이 틀렸는지는 errors 가 말한다.
        // [JA] ex.getLocalizedMessage() は "Validation failed for argument [0] in public ... Controller.method(...)" —
        //      コントローラーのメソッドシグネチャである。何が間違っているかは errors が示す。
        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다.", errors);
        return handleExceptionInternal(ex, apiError, headers, apiError.getStatus(), request);
    }

    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final String error = ex.getPropertyName() + " should be of type " + simpleName(ex.getRequiredType());

        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청 값의 형식이 올바르지 않습니다.", error);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    @Override
    protected ResponseEntity<Object> handleMissingServletRequestPart(final MissingServletRequestPartException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final String error = ex.getRequestPartName() + " part is missing";
        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청에 필요한 파일이 없습니다.", error);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    @Override
    protected ResponseEntity<Object> handleMissingServletRequestParameter(final MissingServletRequestParameterException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final String error = ex.getParameterName() + " parameter is missing";
        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청에 필요한 값이 없습니다.", error);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    //

    @ExceptionHandler({ MethodArgumentTypeMismatchException.class })
    public ResponseEntity<Object> handleMethodArgumentTypeMismatch(final MethodArgumentTypeMismatchException ex, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final String error = ex.getName() + " should be of type " + simpleName(ex.getRequiredType());

        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청 값의 형식이 올바르지 않습니다.", error);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    @ExceptionHandler({ ConstraintViolationException.class })
    public ResponseEntity<Object> handleConstraintViolation(final ConstraintViolationException ex, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final List<String> errors = new ArrayList<String>();
        for (final ConstraintViolation<?> violation : ex.getConstraintViolations()) {
            // 속성 경로와 문구만 — 루트 빈의 클래스 이름(com.project....Controller)은 붙이지 않는다(내부 구조가 응답에 나가지 않게).
            // [JA] プロパティパスと文言だけ — ルート Bean のクラス名は付けない(内部構造を応答に出さない)。
            errors.add(violation.getPropertyPath() + ": " + violation.getMessage());
        }

        final ApiError apiError = new ApiError(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다.", errors);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

         

    // 404

    @Override
    protected ResponseEntity<Object> handleNoHandlerFoundException(final NoHandlerFoundException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final String error = "No handler found for " + ex.getHttpMethod() + " " + ex.getRequestURL();

        final ApiError apiError = new ApiError(HttpStatus.NOT_FOUND, "찾을 수 없습니다.", error);
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    // 405

    @Override
    protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(final HttpRequestMethodNotSupportedException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final StringBuilder builder = new StringBuilder();
        builder.append(ex.getMethod());
        builder.append(" method is not supported for this request. Supported methods are ");
        ex.getSupportedHttpMethods().forEach(t -> builder.append(t + " "));

        final ApiError apiError = new ApiError(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다.", builder.toString());
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    // 415

    @Override
    protected ResponseEntity<Object> handleHttpMediaTypeNotSupported(final HttpMediaTypeNotSupportedException ex, final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        logger.info(ex.getClass().getName());
        //
        final StringBuilder builder = new StringBuilder();
        builder.append(ex.getContentType());
        builder.append(" media type is not supported. Supported media types are ");
        ex.getSupportedMediaTypes().forEach(t -> builder.append(t + " "));

        final ApiError apiError = new ApiError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 형식입니다.", builder.substring(0, builder.length() - 2));
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    /**
     * 상태와 문구를 정해 던진 예외 — 기본 처리는 문구를 {@code detail} 에 담는데 화면은 {@code message} 를 읽어 까닭이 보이지 않는다.
     * [JA] 状態と文言を決めて投げた例外 — 既定では文言が {@code detail} に入り、画面は {@code message} を読むので理由が見えない。
     */
    @Override
    protected ResponseEntity<Object> handleErrorResponseException(final org.springframework.web.ErrorResponseException ex,
            final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
        HttpStatus known = HttpStatus.resolve(status.value());
        if (known == null || !(ex instanceof org.springframework.web.server.ResponseStatusException stated) || stated.getReason() == null) {
            return super.handleErrorResponseException(ex, headers, status, request);
        }
        String code = ex instanceof com.project.common.audit.AdminReauthRequiredException
                ? com.project.common.audit.AdminReauthRequiredException.CODE : "error occurred";
        return new ResponseEntity<Object>(new ApiError(known, stated.getReason(), code), headers, known);
    }

    /** 사람에게 보이려고 만든 예외 — 코드가 정한 상태와 문구 그대로(아래 handleAll 의 500 으로 떨어지지 않게). */
    // [JA] 人に見せるために作った例外 — コードが決めたステータスと文言をそのまま返す(下の handleAll の 500 に落とさない)。
    @ExceptionHandler({ CustomException.class })
    public ResponseEntity<Object> handleCustom(final CustomException ex, final WebRequest request) {
        ErrorCode code = ex.getErrorCode();
        HttpStatus status = code == null ? HttpStatus.INTERNAL_SERVER_ERROR : code.getHttpStatus();
        String message = code == null ? ClientMessage.DEFAULT : code.getDetail();
        final ApiError apiError = new ApiError(status, message, code == null ? "error occurred" : code.getErrorCode());
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    /**
     * 사람이 고칠 수 있는 도메인 실패 — 400 과 그 문구. 아래 handleAll 의 500 + ERROR 로그로 떨어지면 손님이 고칠 수 있는
     * 실패가 장애처럼 보이고 5xx 경보를 흐린다(컨트롤러가 직접 잡지 않은 곳: 서비스 · 필터 · 다른 컨트롤러). 상태 충돌은 409.
     *
     * <p>[JA] 人が直せるドメインの失敗 — 400 とその文言(handleAll の 500 + ERROR ログに落とさない)。状態の衝突は 409。
     */
    @ExceptionHandler({ com.project.common.domain.exception.DomainException.class })
    public ResponseEntity<Object> handleDomain(final com.project.common.domain.exception.DomainException ex, final WebRequest request) {
        HttpStatus status = ex instanceof com.project.common.domain.exception.StateConflictException
                ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST;
        logger.info("요청 거절(" + status.value() + "): " + ex.getClass().getSimpleName());
        final ApiError apiError = new ApiError(status, ClientMessage.of(ex), "error occurred");
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    // 503

    /**
     * 다른 서비스가 아프다(상류가 5xx · 429 · 4xx 를 돌려줬다 — {@link UpstreamCallException}) — 우리 잘못이 아니고 다시 하면 될 수 있다.
     * 상류의 4xx 도 여기로 오는데, 그것은 우리 쪽 호출이 틀렸다는 뜻이라 손님이 고칠 것은 없다(그래서 400 이 아니다). 상류 본문은 싣지 않는다.
     * 아래 handleAll 의 500 으로 떨어지지 않게 따로 잡는다(docs/101 §4).
     *
     * <p>[JA] 他のサービスの不調 — 自分の誤りではなく、やり直せば通るかもしれないので 503。上流の本文は載せない。
     */
    @ExceptionHandler({ UpstreamCallException.class })
    public ResponseEntity<Object> handleUpstream(final UpstreamCallException ex, final WebRequest request) {
        logger.warn("상류 호출 실패: " + ex.getMessage());
        final ApiError apiError = new ApiError(HttpStatus.SERVICE_UNAVAILABLE,
                "서버 오류가 발생했습니다. 잠시 뒤 다시 시도해 주세요.", "upstream unavailable");
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    // 500

    /**
     * 🔒 {@code ex.getLocalizedMessage()} 를 본문에 싣지 않는다 — JDBC 예외면 SQL·제약 이름·입력값이,
     * NPE 면 코드 구조가 클라이언트로 간다. 문구는 {@link ClientMessage} 가 허용한 것만 싣고 나머지는 일반
     * 문구다. 원래 문구와 스택은 로그에 남는다(docs/57 §1).
     *
     * <p>[JA] 🔒 {@code ex.getLocalizedMessage()} をボディに載せない — JDBC 例外なら SQL・制約名・入力値が、
     * NPE ならコード構造がクライアントに渡る。文言は {@link ClientMessage} が許可したものだけを載せ、それ以外は一般的な
     * 文言にする。元の文言とスタックはログに残る(docs/57 §1)。
     */
    @ExceptionHandler({ Exception.class })
    public ResponseEntity<Object> handleAll(final Exception ex, final WebRequest request) {
        if (isOpenCircuit(ex)) {
            // 서킷 브레이커가 열려 막힌 호출 — 상류가 아픈 것이지 우리 잘못이 아니다: 503(handleUpstream 과 같은 답), ERROR 가 아니라 WARN.
            // 잡지 않는 호출 지점(찜 추가 · 관리자 쿠폰 발급 …)이 500 으로 떨어지지 않게(docs/101 §7, 2026-12-26).
            // [JA] ブレーカーが開いて止められた呼び出し — 上流の不調であり自分の誤りではない: 503、ERROR ではなく WARN。
            logger.warn("상류 호출 막힘(서킷 브레이커 열림): " + ex.getMessage());
            final ApiError unavailable = new ApiError(HttpStatus.SERVICE_UNAVAILABLE,
                    "서버 오류가 발생했습니다. 잠시 뒤 다시 시도해 주세요.", "upstream unavailable");
            return new ResponseEntity<Object>(unavailable, new HttpHeaders(), unavailable.getStatus());
        }
        if (isOptimisticConflict(ex)) {
            // 읽은 뒤 다른 요청이 같은 행을 고쳤다(@Version) — 장애가 아니다: 409, 화면을 다시 읽고 하면 된다(docs/62 §18).
            // 잡아서 다시 하는 곳(장바구니 · 리스너)은 여기 오지 않는다. 500 + ERROR 로 떨어지면 5xx 경보를 흐린다.
            // [JA] 読んだ後に別のリクエストが同じ行を直した(@Version)— 障害ではない: 409、画面を読み直してやり直せばよい。
            logger.info("요청 거절(409): 낙관적 잠금 충돌 " + ex.getClass().getSimpleName());
            final ApiError conflict = new ApiError(HttpStatus.CONFLICT,
                    "다른 곳에서 먼저 바뀌었습니다. 새로 고친 뒤 다시 시도해 주세요.", "conflict");
            return new ResponseEntity<Object>(conflict, new HttpHeaders(), conflict.getStatus());
        }
        logger.error("처리되지 않은 예외: " + ex.getClass().getName(), ex);
        final ApiError apiError = new ApiError(HttpStatus.INTERNAL_SERVER_ERROR,
                ClientMessage.of(ex, "서버 오류가 발생했습니다. 잠시 뒤 다시 시도해 주세요."), "error occurred");
        return new ResponseEntity<Object>(apiError, new HttpHeaders(), apiError.getStatus());
    }

    /**
     * 원인 사슬에 resilience4j 의 {@code CallNotPermittedException} 이 있는가 — 이름으로 본다: common 은 resilience4j 를 런타임에
     * 갖지 않아(compileOnly) 타입을 적으면 그것이 없는 모듈에서 {@code NoClassDefFoundError} 가 난다.
     * [JA] 原因の連鎖に CallNotPermittedException があるか — 名前で見る(common は実行時に resilience4j を持たない)。
     */
    static boolean isOpenCircuit(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if ("io.github.resilience4j.circuitbreaker.CallNotPermittedException".equals(t.getClass().getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 원인 사슬에 낙관적 잠금 충돌(Spring {@code OptimisticLockingFailureException} · JPA {@code OptimisticLockException} 과 그
     * 하위)이 있는가 — 이름으로 본다: spring-tx · JPA 는 common 에 compileOnly 라 그것이 없는 모듈(gateway)에서 타입을 적으면 깨진다.
     * [JA] 原因の連鎖に楽観ロックの衝突があるか — 名前で見る(spring-tx · JPA は common では compileOnly)。
     */
    static boolean isOptimisticConflict(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
                String name = c.getName();
                if ("org.springframework.dao.OptimisticLockingFailureException".equals(name)
                        || "jakarta.persistence.OptimisticLockException".equals(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String simpleName(Class<?> type) {
        return type == null ? "?" : type.getSimpleName();
    }

}
