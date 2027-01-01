package com.project.eurekaserver;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import com.netflix.appinfo.InstanceInfo;
import com.project.common.security.InternalCallerFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import lombok.extern.slf4j.Slf4j;

/**
 * Eureka 등록부를 바꾸는 요청은 <b>그 서비스 자신의 인증서</b>로만 받는다(docs/57 §16 "Eureka 쓰기").
 *
 * <p>인증서를 보지 않으면 ecommerce 네임스페이스의 파드 하나만 뚫려도
 * {@code PUT /eureka/apps/ORDER-SERVICE/<id>/status?value=OUT_OF_SERVICE} 한 줄로 order-service 의 모든 인스턴스가 목록에서
 * 빠지고(게이트웨이 · Feign 의 {@code lb://} 가 대상을 잃어 503), {@code POST /eureka/apps/ORDER-SERVICE} 로 가짜 인스턴스를
 * 끼워 넣으면 서비스 간 호출이 그쪽으로 간다. 서비스 간 mTLS(§16)는 백엔드끼리의 호출만 지킨다.
 *
 * <p>판정: 읽기(GET · HEAD · OPTIONS)는 그대로 둔다. 쓰기(등록 · 하트비트 · 상태 · 메타데이터 · 취소)는 내부 CA 가 서명한 클라이언트
 * 인증서의 CN 이 경로의 앱 이름과 같아야 한다(대소문자 무시 — Eureka 앱 이름은 {@code spring.application.name} 을 대문자로 쓴다).
 * {@code /eureka/apps/} 밖의 쓰기(피어 복제 · ASG)는 이 단독 Eureka 에 올 일이 없으므로 enforce 에서 거절한다.
 *
 * <p><b>등록 본문도 본다</b>({@link #aroundReadFrom}). {@code lb://}(게이트웨이 · Feign)는 앱 이름이 아니라 등록 본문의
 * {@code vipAddress} · {@code secureVipAddress} 로 인스턴스를 찾는다 — 경로만 보면 자기 앱으로 등록하면서 거기에 남의 이름을 적어
 * 남의 요청을 받을 수 있다. 두 값은 그 앱의 이름과 같아야 한다(쉼표로 여럿을 적은 것도 거절). 그래서 서비스 설정에
 * {@code virtual-host-name} 을 따로 두지 않는다. 본문의 앱 이름이 경로와 다른 등록은 Eureka 가 스스로 거절한다(400).
 *
 * <p>모드 {@code eureka-guard.write-mode}(ConfigMap {@code EUREKA_WRITE_AUTH_MODE}): off(기본) · observe(어긋난 쓰기를
 * {@code [eureka write]} 로 남기고 통과) · enforce(403). 경로는 Spring MVC 와 같게 디코딩 · {@code ;…} 제거 뒤에 본다
 * ({@code /eureka/apps/ORDER%2DSERVICE} 로 앱 이름 비교를 비껴가지 못하게).
 *
 * <p>[JA] Eureka の登録を変えるリクエストは、そのサービス自身の証明書でのみ受け付ける。証明書を見ないと名前空間内のポッド一つから
 * OUT_OF_SERVICE 指定や偽インスタンス登録ができ、lb:// の呼び出しが 503 になったり偽の宛先へ流れたりする。読み取りはそのまま、
 * 書き込みは内部 CA が署名した証明書の CN がパスのアプリ名と一致すること。lb:// はアプリ名ではなく登録本文の vipAddress で
 * インスタンスを探すので、本文の vipAddress · secureVipAddress もそのアプリの名前でなければならない(パスだけでは、自分のアプリとして
 * 登録しながら他サービスの名前を書いてその宛先になれる)。
 */
@Slf4j
public class RegistryWriteGuard extends OncePerRequestFilter implements ReaderInterceptor {

    public enum Mode { OFF, OBSERVE, ENFORCE }

    static final String CERT_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Pattern APP = Pattern.compile("^/eureka/apps/([^/]+)(?:/.*)?$");
    private static final int MAX_SEEN = 1000;
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    private final Mode mode;
    private final X509Certificate ca;
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicLong rejected = new java.util.concurrent.atomic.AtomicLong();

    public RegistryWriteGuard(Mode mode, X509Certificate ca) {
        this.mode = mode;
        this.ca = ca;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return mode == Mode.OFF || READS.contains(request.getMethod().toUpperCase(Locale.ROOT));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = PATHS.getPathWithinApplication(request);
        if (path == null || !path.startsWith("/eureka/")) {
            chain.doFilter(request, response);
            return;
        }
        Object certs = request.getAttribute(CERT_ATTRIBUTE);
        String caller = InternalCallerFilter.verifiedCommonName(certs instanceof X509Certificate[] c ? c : null, ca);
        String app = targetApp(path);
        String why = violation(caller, app);
        if (why == null) {
            chain.doFilter(request, response);
            return;
        }
        if (refuse(why, caller, request.getMethod(), app == null ? path : app)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * Jersey 가 등록 본문을 읽은 직후의 판정 — JSON · XML 어느 쪽으로 와도 Eureka 가 실제로 쓸 객체를 본다. 등록 뒤에 울리는
     * {@code EurekaInstanceRegisteredEvent} 로는 막을 수 없다. 여기까지 온 요청의 앱 이름은 위 필터가 인증서와 맞춰 본 뒤다(enforce).
     *
     * <p>[JA] Jersey が登録本文を読んだ直後の判定 — JSON · XML どちらでも、Eureka が実際に使うオブジェクトを見る。
     */
    @Override
    public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
        Object body = context.proceed();
        if (mode != Mode.OFF && body instanceof InstanceInfo instance && !ownsVirtualHosts(instance)
                && refuse("다른 이름(vipAddress)으로 등록하려 했다", instance.getAppName(), "POST", instance.getAppName())) {
            throw new ForbiddenException();
        }
        return body;
    }

    /** {@code lb://} 가 찾는 이름 둘이 모두 그 앱의 이름인가(없으면 찾아지지 않으므로 괜찮다). */
    // [JA] {@code lb://} が探す名前が二つともそのアプリの名前か(なければ見つからないので問題ない)。
    static boolean ownsVirtualHosts(InstanceInfo instance) {
        String app = instance.getAppName();
        String vip = instance.getVIPAddress();
        String secureVip = instance.getSecureVipAddress();
        return (vip == null || vip.equalsIgnoreCase(app)) && (secureVip == null || secureVip.equalsIgnoreCase(app));
    }

    /** 어긋난 쓰기를 남기고, 거절해야 하면(enforce) true. 인스턴스 id(호스트 · IP 가 든다)는 남기지 않는다. */
    // [JA] 外れた書き込みを残し、拒否すべきなら(enforce) true。インスタンス id(ホスト・IP が入る)は残さない。
    private boolean refuse(String why, String caller, String method, String target) {
        String key = why + " " + caller + " " + method + " " + target;
        if (seen.size() < MAX_SEEN && seen.add(key)) {
            log.warn("[eureka write] {} — caller={} {} app={} ({})", why, caller == null ? "(인증서 없음)" : caller,
                    method, target, mode == Mode.ENFORCE ? "거절" : "observe — 통과");
        }
        if (mode != Mode.ENFORCE) {
            return false;
        }
        rejected.incrementAndGet();
        return true;
    }

    /** {@code /eureka/apps/{APP}…} 의 앱 이름, 그 밖의 쓰기 경로면 null. */
    // [JA] {@code /eureka/apps/{APP}…} のアプリ名、それ以外の書き込みパスなら null。
    static String targetApp(String path) {
        Matcher m = APP.matcher(path);
        return m.matches() ? m.group(1) : null;
    }

    /** 이 쓰기를 받을 수 없는 이유, 받을 수 있으면 null. */
    // [JA] この書き込みを受けられない理由、受けられるなら null。
    static String violation(String caller, String app) {
        if (caller == null) {
            return "내부 CA 인증서 없이 등록부를 바꾸려 했다";
        }
        if (app == null) {
            return "앱 등록 밖의 쓰기(피어 복제 · ASG)는 이 단독 Eureka 가 받지 않는다";
        }
        return caller.equalsIgnoreCase(app) ? null : "다른 서비스의 등록을 바꾸려 했다";
    }

    Mode mode() {
        return mode;
    }

    /** enforce 로 거절한 쓰기 수(기동 뒤 누적). */
    // [JA] enforce で拒否した書き込みの数(起動後の累計)。
    long rejected() {
        return rejected.get();
    }
}
