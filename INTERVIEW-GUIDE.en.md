# Check it in 5 minutes — claims and where to verify them, on one page

[日本語](INTERVIEW-GUIDE.md) | **English**

This page only lists **claims and where to check them**. The explanations are in the [README](README.en.md); the reasons behind decisions are in [docs/62, the engineering casebook](docs/62-engineering-casebook.md) (Japanese).
Every link points inside this repository or to the production site https://www.ysyproject.com.

---

## 1. Five minutes — a browser and a terminal

| What to check | How | Expected result |
|---|---|---|
| **It runs in production** | Open https://www.ysyproject.com (the 2M products are demo data) | Home, search and product pages open |
| **One way in (a Cloudflare tunnel), with security headers** | `curl -sI https://www.ysyproject.com/ \| grep -iE 'x-frame-options\|content-security-policy\|strict-transport'` | `DENY`, a CSP with `frame-ancestors 'none'`, HSTS — set in [`frontend/nginx.conf`](frontend/nginx.conf) |
| **No service's actuator is reachable from outside** | `curl -s -o /dev/null -w '%{http_code}\n' https://www.ysyproject.com/catalog-service/actuator/env` | `404` — [`InternalEndpointBlockFilter.java`](gateway-server/src/main/java/com/project/gatewayserver/filter/InternalEndpointBlockFilter.java) (the `%61ctuator` and `//actuator` bypasses are closed too — [test](gateway-server/src/test/java/com/project/gatewayserver/filter/InternalEndpointBlockFilterTest.java)) |
| **Public read APIs are cached at the edge; everything else is `no-store`** | `curl -sI 'https://www.ysyproject.com/catalog-service/api/content/home' \| grep -i cache-control` | `public, max-age=0, s-maxage=30, …` — [`EdgeCacheHeaders.java`](catalog-service/src/main/java/com/project/catalog_service/config/EdgeCacheHeaders.java) · [test](catalog-service/src/test/java/com/project/catalog_service/config/EdgeCacheHeadersTest.java) |

> Public demo accounts ([docs/100](docs/100-demo-accounts.md)) are built but not yet switched on in production. Signing up sends a real confirmation email.

---

## 2. Thirty minutes — claims mapped to code and tests

The main cases from the README, each tied to **the code that fixed it** and **a test that fails if the fix is reverted**.

| Claim | Code | Tests | Write-up |
|---|---|---|---|
| Never trust the browser's "paid": re-query the provider and compare with the **amount stored in the DB** | [`HttpPaypalOrderVerifier.java`](order-service/src/main/java/com/project/order_service/payment/HttpPaypalOrderVerifier.java) · [`StripeCheckoutGateway.java`](order-service/src/main/java/com/project/order_service/payment/stripe/StripeCheckoutGateway.java) | [`PaypalPaymentVerificationTest`](order-service/src/test/java/com/project/order_service/payment/PaypalPaymentVerificationTest.java) · [`PaymentVerifyOutsideTransactionTest`](order-service/src/test/java/com/project/order_service/payment/PaymentVerifyOutsideTransactionTest.java) | [docs/35](docs/35-payment-verification.md) |
| Webhook signatures: HMAC with constant-time comparison | [`StripeWebhookVerifier.java`](order-service/src/main/java/com/project/order_service/payment/stripe/StripeWebhookVerifier.java) | [`StripeWebhookVerifierTest`](order-service/src/test/java/com/project/order_service/payment/stripe/StripeWebhookVerifierTest.java) | [docs/49](docs/49-payment-providers.md) |
| The server decides the price (prices in the request body are ignored) | — | [`CartServerAuthoritativeTest`](cart-service/src/test/java/com/project/cart_service/service/CartServerAuthoritativeTest.java) | [docs/27](docs/27-security-review.md) |
| Two people cannot buy the last item: stock reservation (all-or-nothing, SKU-ordered locks) | [`StockReservationService.java`](catalog-service/src/main/java/com/project/catalog_service/service/StockReservationService.java) · [gRPC](catalog-service/src/main/java/com/project/catalog_service/grpc/StockReservationGrpcService.java) | [`StockReservationServiceTest`](catalog-service/src/test/java/com/project/catalog_service/service/StockReservationServiceTest.java) · [`StockReservationGrpcServerTest`](catalog-service/src/test/java/com/project/catalog_service/grpc/StockReservationGrpcServerTest.java) | [docs/59](docs/59-stock-reservation.md) |
| Two replicas never publish the same event twice (`FOR UPDATE SKIP LOCKED`) | [`PaymentOutboxRepository.java`](order-service/src/main/java/com/project/order_service/outbox/repository/jpa/PaymentOutboxRepository.java) | [`PaymentOutboxClaimConcurrencyTest`](order-service/src/test/java/com/project/order_service/outbox/PaymentOutboxClaimConcurrencyTest.java) · [`PaymentOutboxRelayOnCommitTest`](order-service/src/test/java/com/project/order_service/outbox/PaymentOutboxRelayOnCommitTest.java) | [docs/21](docs/21-horizontal-scaling.md) · [docs/56](docs/56-saga-latency.md) |
| Another user's resource returns 404, not 403 (IDOR) | — | [`OrderOwnershipTest`](order-service/src/test/java/com/project/order_service/service/OrderOwnershipTest.java) · [`AddressOwnershipTest`](user-service/src/test/java/com/project/userservice/service/AddressOwnershipTest.java) · [`CouponApplyOwnershipTest`](coupon-service/src/test/java/com/project/coupon_service/service/CouponApplyOwnershipTest.java) | [docs/27](docs/27-security-review.md) |
| Access tokens return 401 right after logout or a password change | — | [`JwtSessionCutoffTest`](gateway-server/src/test/java/com/project/gatewayserver/filter/JwtSessionCutoffTest.java) · [`JwtAccessTokenTypeTest`](gateway-server/src/test/java/com/project/gatewayserver/filter/JwtAccessTokenTypeTest.java) | [docs/57](docs/57-remaining-priorities.md) |
| Service-to-service calls use mTLS; the caller is identified by the certificate CN | [`InternalCallerFilter.java`](common/src/main/java/com/project/common/security/InternalCallerFilter.java) | [`InternalCallerFilterTest`](common/src/test/java/com/project/common/security/InternalCallerFilterTest.java) · [`InternalEndpointGuardTest`](common/src/test/java/com/project/common/config/InternalEndpointGuardTest.java) | [docs/18](docs/18-certificates.md) |
| A slow search cannot drag the home page down (concurrency limit) | [`SearchBulkhead.java`](catalog-service/src/main/java/com/project/catalog_service/service/SearchBulkhead.java) | [`SearchBulkheadTest`](catalog-service/src/test/java/com/project/catalog_service/service/SearchBulkheadTest.java) | [docs/83](docs/83-load-test.md) |
| Traces continue across Kafka (through the outbox) | [`OutboxTraceContext.java`](common/src/main/java/com/project/common/outbox/OutboxTraceContext.java) | [`OutboxTraceContextTest`](common/src/test/java/com/project/common/outbox/OutboxTraceContextTest.java) | [docs/63](docs/63-opentelemetry.md) |
| Order saga (payment → stock → compensation) | [`OrderSaga.java`](order-service/src/main/java/com/project/order_service/saga/OrderSaga.java) | [`OrderSagaProcessTest`](order-service/src/test/java/com/project/order_service/saga/OrderSagaProcessTest.java) · [e2e-tests/](e2e-tests/) | [docs/16](docs/16-saga-e2e-and-observability-verification.md) |

### Configuration guardrails — catching defects that only show at startup

Tests that read configuration files and code and fail the build (B-1 to B-126; each was checked to fail when its fix is reverted).

- [`ConfigurationGuardrailTest`](common/src/test/java/com/project/common/config/ConfigurationGuardrailTest.java) — the main set. Each test's `@DisplayName` starts with its `B-number` (display names are in Korean; the code comments carry a `[JA]` Japanese translation)
- [`EdgeRoutingGuardTest`](common/src/test/java/com/project/common/config/EdgeRoutingGuardTest.java) — no `LoadBalancer`, `NodePort` or `hostPort` (the tunnel is the only way in)
- [`SloRulesTest`](common/src/test/java/com/project/common/config/SloRulesTest.java) — histogram buckets match the `le` used in alert rules
- [`ReadmeTestCountTest`](common/src/test/java/com/project/common/config/ReadmeTestCountTest.java) — the test count written in the README matches the real count

---

## 3. On your machine — run the tests yourself

You need Java 21 and Docker ([README: running it](README.en.md)).

```bash
git clone https://github.com/ruke79/ecommerce-msa-portfolio.git && cd ecommerce-msa-portfolio
./gradlew :common:test                       # all guardrails (a few minutes)
./gradlew :order-service:test                # payment, saga, outbox
./gradlew test -PwithContainers              # everything, including Testcontainers (PostgreSQL, Kafka, Redis)
```

The API specification (10 services, 144 endpoints, generated from code — a test fails if it drifts) is in [docs/128](docs/128-api-documentation.md) and [`docs/api/`](docs/api/).

---

## 4. Where the numbers come from

| Number | Source |
|---|---|
| 8-hour mixed load: failures from a peak of 4.64% to 0.0003% (lab) | [docs/83](docs/83-load-test.md) |
| Cutting CPU per request: +31% successful requests | [docs/83](docs/83-load-test.md) · [docs/62](docs/62-engineering-casebook.md) |
| Daily read-only test in production: 0 errors / 10,801, p99 27 ms (2026-12-04) | [docs/106](docs/106-daily-prod-traffic-test.md) |
| HPA trial: read ceiling 94.5 → 945.6 req/s | [docs/107](docs/107-hpa-trial-app-node.md) |
| 5 SLOs, a 14-day error budget; the line I can promise is 99.5% a month | [docs/91](docs/91-slo-and-capacity.md) · rules [`observability/alert-rules.yml`](observability/alert-rules.yml) |

---

## 5. Honestly — what is not done yet

- **Most of the customer path still runs on one OCI Ampere machine.** The primary DB moved to its own node, but promotion is manual ([docs/91 §7](docs/91-slo-and-capacity.md))
- **Only bank transfer moves real money.** Stripe and PayPal are in test mode
- **Dynamic testing of the running system (DAST) is still only planned.** The first scan of dependencies for known vulnerabilities (CVEs) ran on 2026-12-24 and what could be fixed was upgraded; some, such as the Spring family, have no fix in a public release yet ([docs/137](docs/137-owasp-security-test-plan.md))
- The full list is in [docs/54 §10](docs/54-improvements-vs-practice.md)

---

## 6. If we talk

| Topic | Start here |
|---|---|
| Where AI was used and what I decided myself | [README: why I built it](README.en.md) |
| The hardest decisions | [docs/62](docs/62-engineering-casebook.md) · [docs/23 infrastructure decision](docs/23-infrastructure-decision.md) · [docs/77 why not event sourcing](docs/77-event-sourcing-decision.md) |
| Mapping to *System Design Interview* techniques | [docs/123](docs/123-system-design-interview-mapping.md) |
| Extending it (SNS and more) | [docs/117](docs/117-platform-reuse-sns.md) · [docs/89 scale-out plan](docs/89-scale-out-migration-plan.md) |

The documents under `docs/` are in Japanese.
