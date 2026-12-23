package com.project.coupon_service.grpc;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.project.common.grpc.GrpcServerLifecycle;
import com.project.common.grpc.GrpcTls;
import com.project.common.security.InternalCallerFilter;
import com.project.common.security.InternalCallerGrpcInterceptor;
import com.project.coupon_service.service.CouponService;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 쿠폰 견적 gRPC 서버 — Tomcat(8183) 옆의 별도 포트(기본 9095, docs/66 §11).
 *
 * <p>재고 예약 서버({@code StockGrpcServerConfig})와 같은 부품을 쓴다 — mTLS({@link GrpcTls}), HTTP 필터와 <b>같은 객체</b>의
 * 호출자 판정({@link InternalCallerGrpcInterceptor}), Observation(추적 · {@code grpc.server} 타이머), 같은 수명
 * ({@link GrpcServerLifecycle} — 닫을 때 진행 중인 호출을 기다린다).
 *
 * <p><b>enforce 인데 TLS 가 없으면 서버를 띄우지 않는다</b>(ERROR). 평문으로 뜨면 모든 호출이 인증서 없음으로 거절될 뿐이고,
 * coupon 전체를 죽일 일도 아니다 — HTTP 입구는 그대로 돈다. order 는 전송 스위치(COUPON_RPC_TRANSPORT)를 http 로 되돌리면 된다.
 *
 * <p>catalog 와 같은 포트 번호(9095)를 쓴다 — 파드가 다르니 겹치지 않고, "내부 gRPC 는 9095" 하나로 읽힌다. 바깥으로는 내보내지
 * 않는다(게이트웨이 · Ingress · LoadBalancer 어디에도 없다 — 가드 B-85, docs/57 §26).
 */
// [JA] クーポン見積 gRPC サーバー — Tomcat(8183)の横の別ポート(既定 9095)。在庫予約サーバーと同じ部品(mTLS · 呼び出し元判定 ·
//      Observation · 同じライフサイクル)。enforce なのに TLS がなければ起動しない — HTTP の入口はそのまま動く。
@Slf4j
@Configuration
@ConditionalOnProperty(name = "coupon.grpc.server.enabled", havingValue = "true", matchIfMissing = true)
public class CouponQuoteGrpcServerConfig {

    @Bean
    public CouponQuoteGrpcService couponQuoteGrpcService(CouponService couponService) {
        return new CouponQuoteGrpcService(couponService);
    }

    @Bean
    public SmartLifecycle couponQuoteGrpcServer(CouponQuoteGrpcService service,
            @Qualifier("internalCallerFilter") FilterRegistrationBean<InternalCallerFilter> callerFilter,
            ObservationRegistry observations,
            @Value("${coupon.grpc.server.port:9095}") int port,
            @Value("${coupon.grpc.tls.key-store:${javax.net.ssl.keyStore:}}") String keyStore,
            @Value("${coupon.grpc.tls.key-store-password:${javax.net.ssl.keyStorePassword:}}") String keyStorePassword,
            @Value("${internal-auth.ca-cert:${LOCAL_CACERT_PATH:}}") String ca,
            @Value("${internal-auth.mode:off}") String mode) {
        return new GrpcServerLifecycle("쿠폰 견적", () -> {
            boolean tls = GrpcTls.configured(keyStore, ca);
            if (!tls && !"off".equalsIgnoreCase(mode.trim())) {
                log.error("쿠폰 견적 gRPC 서버를 띄우지 않는다 — internal-auth.mode={} 인데 TLS 키스토어/CA 가 없다(keyStore={}, ca={}). "
                        + "order 는 COUPON_RPC_TRANSPORT=http 로 두면 된다(docs/66 §11)", mode, keyStore, ca);
                return null;
            }
            NettyServerBuilder builder = NettyServerBuilder.forPort(port)
                    .addService(ServerInterceptors.intercept(service,
                            new InternalCallerGrpcInterceptor(callerFilter.getFilter()),
                            // 마지막에 넣은 것이 가장 바깥 — 추적이 판정보다 먼저 돈다(거절도 추적에 남는다)
                            // [JA] 最後に入れたものが最も外側 — 追跡が判定より先に回る(拒否も追跡に残る)
                            new ObservationGrpcServerInterceptor(observations)));
            if (tls) {
                builder.sslContext(GrpcTls.server(keyStore, keyStorePassword, ca));
            }
            Server server = builder.build().start();
            log.info("쿠폰 견적 gRPC 서버: port={} tls={} mode={}", server.getPort(), tls, mode);
            return server;
        });
    }
}
