# ecommerce-msa

[日本語](README.md) | **English**

A microservice e-commerce site built on Spring Cloud. **It runs in production.**
Rather than a log of features built, the focus is on recording **how broken things were found, why they were fixed the way they were, and how recurrence was prevented**.

🌐 **Production site** — https://www.ysyproject.com (6-node k3s: 5 on OCI — apps · primary DB · DB standby · Redis replica · HPA trials — plus 1 at home for the frontend · Cloudflare Tunnel)

🧭 **Check it in 5 minutes** — claims and where to check them (commands to run against production, code, tests) on one page: [INTERVIEW-GUIDE.en.md](INTERVIEW-GUIDE.en.md)

---

## Why I built this

The goal: build a **production-grade web service** with cloud technology,
and grow as a developer by keeping a record of the process. That is how it started.

There was one more thing I wanted to find out:
**how development speed and cost change when AI-assisted coding is combined with judgement that comes
from years of development experience.**
Not using generated code as-is, but deciding myself what to accept and what to throw away —
I wanted to try that at a scale that goes all the way to running it in production.

I believe "able to build" and "able to operate" are different things.
So I do not stop at building: I take it **to production, watch it break, fix it, and ship again** —
alone.

Weighing records heavily is a habit from my years in the game industry.
In online game client development you cannot make the next decision unless you write down, in numbers,
what you changed and how much faster rendering got.
The target changed from the GPU to the database, but the method is the same.

After that I spent 11 years at a public institution in Korea, reading through the source of systems
that had no surviving specifications.
From the side that inherits a system, what you want left behind is not a list of features
but **why it was changed the way it was**.
**My way of looking at things as an engineer did not change during those 11 years.**

### How I work

```
build  →  look for what is broken  →  pin down the cause  →  fix
              (review · load tests · fault injection)            ↓
                                        add a test that fails when the fix is reverted
                                                                ↓
record  ←  measure  ←  ship to production  ←──────────────┘
```

- **Before saying "fixed", I revert the fix and confirm the test fails.** More than once, a fix I thought
  I had made turned out to change nothing
- **What I have not measured, I write down as "unverified."** Guesses and measurements are not written in the same voice
- **I doubt the measurement itself.** The records include a measurement I misread by 100x, and runs I threw out and
  redid because they overlapped with CI

I write up what I measured, and where I measured it wrong
([Zenn](https://zenn.dev/ruke79)).

---

## The goal, and where this is

The goal is **an EC site that could carry real business, even at a small scale**.
Not "every feature works", but: **take money, notice when it breaks, and be able to roll back** — all of it mine to carry.

### What is in place

- **It runs in production** — own domain, HTTPS, zero inbound ports (Cloudflare Tunnel)
- Accounts (email verification, 2FA, passkeys, access tokens revoked the moment you log out),
  catalog and search, cart, orders (saga, stock reservation, idempotency keys),
  refunds and returns, split and international shipping
- Four payment paths implemented (PayPal, Stripe, PortOne, bank transfer)
- **Operations** — 5 SLOs with error budgets, alerts per failure type, daily backups with
  restore drills, and a deploy that rolls itself back when the smoke test fails
- **Security** — mTLS between services, egress NetworkPolicy, production secrets as SOPS ciphertext

### What is not

Here is what a real shop needs and this does not have.

| | Where it stands |
|---|---|
| **Real payments** | Stripe and PayPal are in test mode. The only path where money actually moves is bank transfer |
| **Legal pages** | No 特定商取引法 disclosure, terms of service, privacy policy or refund policy. The footer's "Terms" and "Privacy" are **plain text, not links** (`frontend/src/pages/Footer.jsx`) |
| **Carriers** | Only four Korean carriers are seeded (`V3__seed_carriers.sql`), while production runs in JPY with Japanese payment |
| **Anything to sell** | Nothing. The 2 million products in production are demo data |
| **Business registration, payment-provider review** | Business decisions, not engineering |

### Where I draw the line

Actually selling needs a registered business, real goods, and a payment provider's approval. That is outside the code.
What engineering can close is **the state where a contract is all that is missing** — the first three rows above.
This is not there yet.

---

## If you have three minutes

**1. The diagram** — [Architecture](#architecture) (one Mermaid chart)

**2. Three things I fixed** (details in [Key cases](#key-cases--problem--cause--fix--verification))

| | Before → After |
|---|---|
| Anyone logged in could **complete an order without paying** | An authorization hole. Fixed, with a test that fails if the fix is reverted |
| With 10M products, **search collapsed and took the home page down with it** | Failures over an 8-hour mixed load: **from a peak of 4.64% to 0.0003%** (lab). The daily production read test also passed on 2026-12-04: **0 errors / 10,801, p99 27ms** |
| 43 load runs. More servers and a bigger pool changed nothing | Only cutting CPU per request worked. Successful requests **3.10M → 4.05M (+31%)** |

**3. Why I decided it that way** — [docs/62 engineering casebook](docs/62-engineering-casebook.md) (23 cases) ·
[docs/23 infrastructure decision](docs/23-infrastructure-decision.md)

**4. Straight to the code and the tests**

| What you want to see | File |
|---|---|
| The concurrency limit that keeps search from taking other pages down | [`SearchBulkhead.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/service/SearchBulkhead.java) |
| Collapsing concurrent recomputation of one key (`sync = true` did nothing here, so I wrote it) | [`SingleFlightCache.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/config/redis/SingleFlightCache.java) |
| Stock reservation over gRPC, with deadline propagation | [`StockReservationGrpcService.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/catalog-service/src/main/java/com/project/catalog_service/grpc/StockReservationGrpcService.java) |
| Order status changes in exactly one place, writing the outbox in the same transaction | [`OrderStatusChanger.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/order-service/src/main/java/com/project/order_service/service/OrderStatusChanger.java) |
| A test that checks **no DB connection is held across a remote call** | [`CartConnectionHoldTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/CartConnectionHoldTest.java) |
| A test that checks **the server decides the price**, never the request body | [`CartServerAuthoritativeTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/service/CartServerAuthoritativeTest.java) |
| A test that **counts outgoing calls** | [`CartCatalogCallCountTest.java`](https://github.com/ruke79/ecommerce-msa-portfolio/blob/main/cart-service/src/test/java/com/project/cart_service/service/CartCatalogCallCountTest.java) |

I write up what I measured, and where I had been measuring it wrong — [Zenn](https://zenn.dev/ruke79) (Japanese)

---

## At a glance

| | |
|---|---|
| Architecture | **13** Spring Boot apps (10 domain services + Gateway · Eureka · Config) + React 18 SPA |
| Operations | 6-node k3s — OCI Ampere (arm64 · server · apps · Kafka · Redis primary · two Sentinels) · a DB node (PostgreSQL primary — since 2026-12-08) · a data node in the same VCN (PostgreSQL standby · Elasticsearch — since 2026-12-28) · a state node (joined 2026-12-13 — Redis replica · one Sentinel since 2026-12-17, room for a cache shard · Kafka) · an app node (HPA trials only) · a remote node at home (frontend only, k3s built-in WireGuard) · **zero inbound ports** (Cloudflare Tunnel) · service-to-service **mTLS** (per-service certificates, auto-renewed by cert-manager) |
| Security | Service-to-service mTLS · identity headers enforced · **immediate access-token revocation** (401 right after logout or password change) · two-factor authentication (TOTP · SMS) with recovery codes · actuator **on a separate management port** · egress NetworkPolicy · production Secrets stored in the repo as **SOPS ciphertext** · the admin role is granted **only to two-factor or passkey logins**, and refunds, role changes and the like only within 10 minutes of login · an append-only **audit log** of admin actions — these two went to production on 2026-12-28 ([docs/140](docs/140-admin-audit-log.md) · [141](docs/141-admin-two-factor-and-recent-login.md)) |
| Observability | **5 SLOs** (availability · latency) with 14-day error-budget alerts · monitoring from outside the site · RED dashboard built from traces · GC and consumer-lag metrics · runbooks for the 27 critical alerts ([docs/124](docs/124-alert-runbook.md)) · production metrics and logs kept for 50 days (since 2026-12-31) |
| Tests | Backend **3,957 tests** · Frontend **1,184 tests** · configuration guardrails **B-1 ~ B-73 · B-75 · B-76 · B-77 · B-78 · B-80 ~ B-108 · B-110 ~ B-129** (regression guards, each confirmed to fail when the fix is reverted) |
| Deployment | GitHub Actions — images tagged with the commit SHA are built **once** (amd64 · arm64) → integration and acceptance tests → **approval** → a runner on the production node deploys. **Automatic rollback** on smoke-test failure |
| Payments | PayPal · Stripe · PortOne · bank transfer · virtual accounts, partial refunds |
| i18n | Korean · Japanese (1,091 UI strings, about 290 server response messages) |
| Documentation | design and incident write-ups **132** ([docs/](docs/README.md)) · design specifications **5** (use cases · classes · business processes · sequence/state · DB relationship decisions — [docs/design/](docs/design/01-use-cases.md)) · failure-response set **15** (failure inventory · recovery test plan · OWASP Top 10 mapping · 35 scenarios in ranking order · two reproduction runbooks — [docs/failure/](docs/failure/01-failure-catalog.md)) · operations scripts **70** ([ops/](ops/README.md)) |

---

## Architecture

```mermaid
flowchart TB
    B["Browser"] -->|HTTPS| CF["Cloudflare Tunnel<br/>zero inbound ports"]
    CF --> FE["React 18 SPA<br/>(nginx)"]
    CF --> GW["API Gateway<br/>JWT verification · identity header rewrite · Rate Limit · Circuit Breaker"]

    subgraph Platform[" "]
        EUREKA["Eureka"]
        CONFIG["Config Server"]
    end

    subgraph Services["Domain services — mutual mTLS (per-service certificates · per-path allow lists)"]
        USER["user<br/>auth · 2FA · reviews"]
        CATALOG["catalog<br/>products · search · stock reservation"]
        CART["cart"]
        ORDER["order<br/>Saga orchestrator · refunds"]
        PAY["pay"]
        COUPON["coupon"]
        CHAT["chat<br/>STOMP · customer support"]
        NOTI["notification<br/>SMS · email"]
        DELIVERY["delivery<br/>shipment tracking"]
        PROJ["saga-projection<br/>Kafka Streams"]
    end

    GW --> USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY & PROJ

    KAFKA{{"Kafka<br/>Transactional Outbox · DLT"}}
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY <--> KAFKA
    KAFKA --> PROJ

    PG[("PostgreSQL<br/>DB per service · Flyway")]
    ES[("Elasticsearch<br/>nori")]
    MONGO[("MongoDB")]
    REDIS[("Redis")]
    USER & CATALOG & CART & ORDER & PAY & COUPON & CHAT & NOTI & DELIVERY --> PG
    CATALOG --> ES
    CHAT --> MONGO
    GW & USER & CATALOG & CART --> REDIS

    ORDER -->|"payment verification · refunds"| PSP["PayPal · Stripe · PortOne"]
    DELIVERY --> CARRIER["Carrier APIs"]
    NOTI --> SMTP["SMS · SMTP"]
```

- **Synchronous queries use OpenFeign, state changes go through Kafka.** Payments that span multiple services are coordinated by order as a Saga,
  and events go through a Transactional Outbox (`FOR UPDATE SKIP LOCKED` + a relay right after commit) to prevent
  "written to the DB, but the event never went out".
  Stock reservation and coupon quotes can also be called over gRPC (mTLS · deadline propagation) with a single setting (HTTP by default); the gRPC paths sit behind circuit breakers too and balance calls across pods (production still uses HTTP — [docs/66](docs/66-grpc-stock-reservation.md)).
  All eleven OpenFeign calls made on request threads sit behind circuit breakers, and a guard fails if a new client is left unwrapped (in production since 2026-12-27 — [docs/101 §7](docs/101-feign-circuit-breakers.md)).
- **Identity comes only from the token the gateway verified.** Headers such as `User-Id` sent by the client are stripped and rewritten.
  The id and email in a request body are never used as identity.
- **Observability** — OpenTelemetry (OTLP → OTel Collector → Jaeger · span_metrics) · Prometheus · Grafana · Alertmanager · Loki. Same layout as the OpenTelemetry demo: you can jump from a log's traceId or a point on a latency graph (exemplar) to the trace, and from a trace back to logs and RED metrics. Credentials that end up in traces (URL query strings · JWTs · email addresses) are removed by the Collector before storage ([docs/63](docs/63-opentelemetry.md)).

---

## Observability — RED dashboard built from traces

![Grafana — ecommerce-msa Tracing RED(span_metrics)](docs/images/tracing-red-dashboard.webp)

Six hours of a long-running load (~210 requests per second, 2026-10-22) on the lab cluster. Instead of instrumenting metrics in each service, **request rate · error rate · latency (RED) are derived
from trace spans** — OpenTelemetry Collector spanmetrics → Prometheus ([docs/63](docs/63-opentelemetry.md)).

- **Request rate** — gateway and catalog are flat at 211 per second; write-side services (orders · payments · coupons …) sit around 0.5 per second
- **Error rate** — at most 0.03% on server spans (warm-up right after the start), near 0 afterwards
- **p95 latency** — clicking a point (exemplar) opens that request's trace in Jaeger. All error traces, slow traces and traces where money moved are kept (tail sampling)
- **Kafka publish · consume** — the event flow is visible on the same screen

---

## Key cases — problem → cause → fix → verification

### 1. 💳 Any logged-in user could complete an order without paying

- **Cause:** The server trusted the browser's "I paid" as-is.
- **Fix:** The server re-queries the payment provider's API and checks it against the **amount stored in the DB** and the currency. A unique constraint on the payment id prevents reuse. If configuration is empty, payment is refused (fail closed).
- **Extension:** Payment methods were factored out behind a single port, carrying PayPal · Stripe · PortOne · bank transfer · virtual accounts. Partial refunds reconcile against the provider-side balance (`currentCancellableAmount`) so that **the same refund is never issued twice**.
- **Verification:** Stripe was verified in production through payment and refund.
- → [docs/35](docs/35-payment-verification.md) · [docs/49](docs/49-payment-providers.md)

### 2. 📦 Two people could pay for the last item

- **Cause:** Nothing held the stock between payment and stock allocation.
- **Prevention:** Stock is reserved for 30 minutes when the order is created.
  - Either everything is held or nothing is. SKUs are sorted before locking to avoid deadlocks.
  - The reservation is confirmed **in the same transaction** as the payment allocation.
  - For bank transfers, the reservation is extended until the payment deadline.
- **Compensation:** If stock still runs short, only the shortfall is refunded automatically and an alert is sent. Bank transfers go to manual refund.
- → [docs/59](docs/59-stock-reservation.md) · [docs/53](docs/53-restock-and-sold-out.md)

### 3. 🔁 With two replicas, 100% of events were published twice

- **Cause:** Each replica's Outbox poller read the same rows. Reproduced with a concurrent-transaction test.
- **Fix:** `FOR UPDATE SKIP LOCKED` so replicas no longer compete for rows.
- **Found afterwards:** It took about 12 seconds from payment to `PAID`. The Saga was not slow; the flow was crossing **two cycles of a 10-second poller**.
  - Instead of shortening the interval, the relay now runs once right after commit, and the poller stays as a safety net.
- → [docs/21](docs/21-horizontal-scaling.md) · [docs/56](docs/56-saga-latency.md)

### 4. 🧯 On a fresh clone, not a single service started (0 / 8)

- **Cause:** 29 defects that passed compilation and review but crashed on startup.
  - PostgreSQL DDL was generated with the MySQL dialect.
  - A path on the original author's PC (`file:E:/…`) was hard-coded.
  - The partition key's time zone was pinned to `Asia/Seoul`.
- **Fix:** Fixed them all and built **configuration guardrail tests**. They now go up to B-129, and each one is confirmed to fail when the fix is reverted.
- **The most common defect was "looks configured, but actually has no effect."**
  - Feign timeouts were **not applied** because of a prefix that changed in Spring Cloud 4, so the defaults (10 s connect · 60 s read) were in effect.
  - Alert receivers were still placeholders, so alerts went nowhere.
- → [docs/14](docs/14-boot-test-findings.md) · [docs/37](docs/37-transaction-boundary-audit.md) · [docs/22](docs/22-alerting-and-backup-automation.md)

### 5. 🔒 IDOR in 4 services, header spoofing, credentials left in git history

- **Cause:** Values the client could choose were used as identity, amounts and rate-limit keys. IDOR, free orders and limit bypasses all came from this single root.
- **Fix:**
  - Authorization decisions were consolidated in one place, and "refuse requests for someone else's resources" was pinned down with tests.
  - Credentials in git history are not fixed by rewriting history. They were **revoked, and an actual login attempt was confirmed to fail**.
  - Service-to-service calls are authorized by **per-service certificates (CN = service name)**. They ran in observe mode before switching to enforce mode. The per-path allow list that decides "which service may call which internal path" and the identity headers were also switched to enforce only after observe mode showed zero violations (2026-10-26).
  - NetworkPolicy denies ingress by default and opens egress only to the destinations each service needs (applied to production 2026-11-23).
- → [docs/27](docs/27-security-review.md) · [docs/30](docs/30-git-history-secret-exposure.md) · [docs/54](docs/54-improvements-vs-practice.md)

### 6. 🚚 The tested binary and the deployed binary were different

- **Cause:** Images were built separately for testing and for deployment.
- **Fix:** Build **once** in the commit stage and run integration and acceptance tests on that same image.
  - The tag is the commit SHA.
  - Deployment is done by a single script (`ops/28-deploy.sh`) with the environment passed as an argument. A manual deploy and a CI deploy take the same path.
  - Rollback is refused when an irreversible migration is in between.
  - Schema changes are split across multiple releases with expand-contract and applied without downtime.
- → [docs/36](docs/36-deployment-pipeline.md) · [docs/55](docs/55-zero-downtime-migrations.md)

### 7. 🧪 Mock-based tests passed, but production broke

- **Symptoms:**
  - Adding to the cart did not save. PERSIST cascade does not apply to `merge`.
  - Reviews could be saved but not read back. The entity had no default constructor.
  - Likes went from 1 back to 0. JS rounded off the tail of 19-digit TSIDs and requested non-existent ids.
- **Fix:** Added **real JPA tests** that open a separate transaction per request, pinned default constructors with a guard (B-69), and serialized ids sent to the browser as strings.
- → [docs/61](docs/61-adding-a-service.md) §1

---

## Services

| Service | Role | Storage |
|---|---|---|
| gateway-server | JWT verification, **immediate rejection of logged-out tokens**, identity header rewrite, rate limiting, circuit breakers, blocking internal endpoints (actuator · API specs) | Redis |
| user-service | Sign-up (email verification), login (account lockout · 2FA (TOTP · SMS) · recovery codes · refresh-token rotation · concurrent-login detection · change recommendation for leaked passwords), reviews | PostgreSQL · Redis |
| catalog-service | Products, search (nori morphological analysis), stock reservation, restock notifications | PostgreSQL · Elasticsearch · Redis |
| cart-service | Server-side cart (synced across devices) | PostgreSQL · Redis |
| order-service | Orders, **Saga orchestrator**, payment verification, refunds and returns, purchase confirmation | PostgreSQL |
| pay-service | Payment records, Outbox | PostgreSQL |
| coupon-service | Coupon issuance, quotes, redemption | PostgreSQL |
| chat-service | Friend chat, customer support (STOMP) | PostgreSQL · MongoDB |
| notification-service | SMS (Korean and Japanese numbers · two-factor codes), transactional email, notifications | PostgreSQL |
| delivery-service | Split shipments, international shipping (customs), carrier tracking (17TRACK — per-status polling + signature-verified webhook) | PostgreSQL |
| saga-projection | Collects Saga events with Kafka Streams and serves order progress queries | Kafka Streams state store |
| autocomplete-service | Search-term autocomplete — compares two engines, Trie (dedicated Redis) and ES (completion), behind a flag; the dictionary comes from catalog (ESCI search terms · catalog terms · search-log candidates) | Dedicated Redis · Elasticsearch (derived data only) |
| eureka-server · config-server | Service discovery · configuration | — |

---

## Features — what the store can do

The [feature catalog](docs/features/README.md) (Japanese) lists the screen, API and current on/off state of each feature.

| Area | What it does |
|---|---|
| **Find** | Category · subcategory hierarchy · filters (price range · color · size · brand · style) · name search with morphological analysis (nori) · promotions · restock alerts · reviews and ratings · wishlist |
| **Cart** | Server-side, so the same contents on every device. At checkout **prices and stock are re-read**, so you never pay the price from when the item was added |
| **Order** | Saga orchestration coordinates stock reservation · coupons · payment · delivery and compensates on failure. **Idempotency keys** prevent duplicate orders, **one payment window per order** (reopening it in another tab does not double-charge) · a coupon is held exclusively by the order that started payment |
| **Payment** | PayPal · Stripe · PortOne · bank transfer · virtual account. Partial refunds · returns · purchase confirmation. Double payments are rejected and raise an **alert** (a person checks and returns the money) |
| **Delivery** | Split shipments (status per box) · international shipping (customs) · carrier tracking (17TRACK — status-based polling + signature-verified webhook) · **partial cancellation for sold-out items** (ship what is there, refund the rest) |
| **Members** | Email verification · social login · two-factor auth (TOTP · SMS) · recovery codes · passkeys (WebAuthn) · multi-login detection · advice to change leaked passwords · **access tokens return 401 from the moment you log out** |
| **Support** | Friend chat and 1:1 customer support (STOMP). Delivered through Redis so everyone receives it even when pods are scaled out |
| **Admin** | Bulk product import (CSV + images, keeps going past failures) · banners · promotions · order and refund management · stock |
| **i18n** | Korean · Japanese — not only UI text but server responses too. Japanese input is NFKC-normalized (search · email · phone numbers) |

---

## Tech stack

- **Back End** — Java 21 (Temurin 21.0.13 — moved from 17 on 2026-11-28, docs/75) · Spring Boot 4.2 · Spring Cloud 2026.0 (moved from 3.5 · 2025.0 on 2026-12-27 — deployed to production the same day, docs/104 · Gateway · OpenFeign · Eureka · Config) ·
  Spring Security · Spring Batch · Kafka · Kafka Streams · PostgreSQL · Flyway · Elasticsearch (nori) ·
  MongoDB · Redis (Redisson) · Testcontainers
- **Front End** — React 18 · React Query v5 · Redux Toolkit · Tailwind CSS · Material UI · Webpack 5 ·
  Jest + Testing Library
- **Infra** — k3s · kustomize · cert-manager · Cloudflare Tunnel · GitHub Actions · GHCR (amd64 · arm64) ·
  OpenTelemetry (Collector · Jaeger) · Prometheus · Grafana · Alertmanager · Loki · blackbox-exporter ·
  NetworkPolicy (ingress · egress) · SOPS + age · k6

---

## Testing and quality mechanisms

- **Backend 3,957 tests** — unit tests and real JPA tests (H2). The CI integration stage additionally runs Testcontainers (PostgreSQL · Kafka · Redis, etc.) and the Saga E2E.
- **Frontend 1,184 tests** — besides UI behavior tests, there are guards that inspect code structure.
  - No hard-coded strings in the UI (searched via the syntax tree)
  - Import paths resolve the same way in webpack and jest
- **Configuration guardrails (B-1 ~ B-73 · B-75 · B-76 · B-77 · B-78 · B-80 ~ B-108 · B-110 ~ B-129)** — read configuration files and code to catch "defects you only discover at startup" at build time. Examples:
  - An irreversible migration without a `ROLLBACK-UNSAFE` declaration
  - An internal path called by Feign that is missing from the mTLS allow rules
  - A missing annotation that restarts a service after its certificate is renewed
  - An external address appearing in the code of a service that needs no external access · a Pod not covered by any egress policy (B-117)
  - Plaintext values mixed into a committed Secret ciphertext (B-118) · actuator exposed on the application port (B-119) · a hand-built shared Redis address that ignores the Sentinel settings (B-123) · a path that puts caches back on the shared Redis next to sessions — a second cache manager, direct cart-cache writes, TTL-less caches, IP-addressed shards (B-124) · rewriting the payment double-entry ledger, or a money path that skips its journal entry (B-125)
- **SLO rule tests** — alerting and recording rules are tested with promtool, and a guard checks that histogram buckets and the rules' `le` stay in sync.
- **Secret scanning in CI** — searches per commit range, including secrets that were added and later removed.

---

## Test dataset — 2 million products and Amazon ESCI

The product data is not real sales data but demo data from my own Python generator — **2 million** products in the production DB (www.ysyproject.com) and 10 million in the lab cluster. In the lab, **2 million of them carry real text from the Amazon Shopping Queries Dataset (ESCI)** (descriptions, specs, Q&A) and sit next to 2 million without it, so search, autocomplete and multilingual search are measured on realistic text.

| Data | Source · license | Size | Tools | Applied |
|---|---|---|---|---|
| Product skeleton (category · name · SKU · size · color · price) | Own generator `ops/tools/generate-catalog-data.py` (department-store taxonomy; names are "brand adjective noun model") | 2M products · 20 departments · ~120 subcategories · ~3 size rows per product | generator `--copy` (COPY straight into PostgreSQL) | production 2M · lab 10M |
| Descriptions | Real descriptions and bullet points of **the same product type** in ESCI (us) — brand names replaced with this product's brand, cut at a word boundary within 1,000 chars, accessories excluded | 1,928,268 from ESCI · 71,732 generated (types ESCI lacks) | `esci-data.py describe` · `ops/69 describe` | lab (optional in production) |
| Specs · Q&A | ESCI bullet points as "name: value", 5–15 lines per product · 0–3 Q&As (85% none) | lab 2M: 19.089M spec lines · 373k Q&As | `esci-data.py details` · `ops/69 details` | lab (production has structural lines and generated sentences without ESCI, 13.63M lines) |
| Korean · Japanese name aliases | Word table translating the generator's 566 words (Korean · Japanese · Japanese reading) | `name_ko` · `name_ja` on every live product | `ops/tools/catalog-i18n.tsv` · `ops/69 names` | production · lab |
| Autocomplete dictionary | 501 ESCI queries that appear verbatim in product names · Japanese Amazon queries contained in the Japanese aliases + catalog words (en · ko · ja) | 6,145 lines (English) + Korean · Japanese | `esci-data.py seed` · `ops/69 seed` | production · lab |

- **ESCI**: [amazon-science/esci-data](https://github.com/amazon-science/esci-data) — Apache-2.0, ~1.8M products · ~130k queries (us · es · jp). The parquet files are read with a standard-library-only reader, `ops/tools/parquet_lite.py`, so it also works on a machine without pip.
- **How the lab compares**: of the 10M, the 2M with ids 1,000,001–3,000,000 carry ESCI specs and the 2M from 3,000,001 (same generator distribution) do not; the two are measured alternately. Specs cost +55% detail response size and +14–16% catalog CPU ([docs/83 §2.9](docs/83-load-test.md)).
- No personal data. Demo users and orders are generated too.

**Indexes**

| Where | Settings | Why |
|---|---|---|
| PostgreSQL · name search | `pg_trgm` GIN on `search_key(name)` (NFKC + lower case) · `search_key(name_ko)` · `search_key(name_ja)`, combined with BitmapOr (V23 · V27) | the same product whether typed in English, Korean or Japanese |
| PostgreSQL · two-character words | `name_ngrams` GIN (V29) | `가방` · `財布`, which trigrams cannot narrow |
| PostgreSQL · listing · filters | `(category_id, product_id)` · partial index on live products (V20 · V21) · category + brand (V28 · V30) · `filter_keys` array GIN for color · size · details (V31 · V32) | category listings and filter search without full scans |
| Elasticsearch · products | 1 shard · 0 replicas · `korean_analyzer` (nori, `decompound_mode: mixed`) · `japanese_analyzer` (kuromoji) · standard multi-fields · normalizer `lc` · `dynamic: strict` · color/size/price as nested · generations behind the aliases `products-read` / `products-write` ([docs/112 §4](docs/112-es-product-search-design.md)) | morphology and relevance — compared with PostgreSQL on the same queries |
| Autocomplete | Trie (dedicated Redis — prefixes of the term, its reading, and katakana folded to hiragana) and ES completion (alias `ac-suggest`) | suggestions even for hiragana input before kanji conversion |

**Purpose**
- Generated names alone give short descriptions, so index size and product-page weight differ from reality — measure search cost on real text lengths and distributions.
- Multilingual search — try Hangul, hiragana, katakana and kanji input with Korean/Japanese aliases and Japanese Amazon queries.
- Compare PostgreSQL and Elasticsearch on the same products and the same queries (the fixed list from `ops/tools/limit-set.py`).

**Limits**: translations are not human-reviewed (awkward word combinations from the generator are translated as they are). ESCI bullet points sometimes do not fit the product type. ESCI has no Q&A, so Q&As are short forms built from the specs. Details in [docs/105 §15-2 · §16](docs/105-autocomplete.md).

## Security review — 5 areas from an external attacker's view

The only public path is Cloudflare Tunnel → gateway (ClusterIP). Code and configuration were reviewed for exploitable paths from that entry point, split into 5 areas. **No critical or high-risk externally exploitable path was found.** The main defenses in each area:

- **① Edge (gateway)** — JWT signatures are actually verified (`alg=none` and HS/RS confusion are rejected), and anything other than an access token (e.g. a refresh token) is rejected as a Bearer. Spoofed `User-*` headers from the client are stripped twice before only verified values are written; `/internal/` · actuator · swagger are unreachable from outside (management port 9180 · route filters). CORS has no wildcard, and rate-limit keys cannot be spoofed.
- **② Authorization · IDOR** — identity comes only from the gateway's `User-Id`, never the id or email in the body; other users' resources return 404, not 403; admin checks use the **decoded path** (`%61dmin` and `;x=1` bypasses are closed). Using a refresh token as an access token and spoofing role claims are blocked, and roles are read from the DB.
- **③ Injection · deserialization · SSRF** — all SQL is bound (QueryDSL · named parameters, zero string concatenation), Kafka JSON uses a trusted-package allow list (`*` forbidden · guard B-115), and every outbound destination is fixed configuration, with no URLs taken from request bodies. Link and image URLs are scheme-checked (`javascript:` and internal hosts rejected). No SpEL or template-injection paths.
- **④ Secrets · infrastructure exposure** — the SOPS + age ciphertext is the source of truth for Secrets (plaintext is never committed), there is a single external entry via ClusterIP and `LoadBalancer` · `NodePort` · `hostPort` are forbidden by a guard (B-85), secrets are never put in JVM options (so they are not printed to stderr), and services talk over mTLS. config-server refuses its config and decryption APIs without a password.
- **⑤ Payments · webhooks** — amounts, discounts and shipping fees are computed by the server from its own DB; amounts and prices in the body are not read. Webhook HMAC signatures are compared in **constant time** (Stripe · PortOne V2), confirmation re-queries the provider to verify amount, currency, owner and order, and pessimistic locks prevent double use of coupons.

What remained after the review were all **minor hardening items** (known issues limited to the cluster interior · app-layer auth for the observability stack · deduplication of webhook retries, etc.), none externally exploitable. Code comments record each defense and its history with Japanese annotations ([docs/27](docs/27-security-review.md) · [docs/57](docs/57-remaining-priorities.md)).

---

## Honestly — what is still missing

- **The customer path still runs through one Ampere.** On 2026-12-08 the PostgreSQL primary moved to a DB node in the same VCN (promoted only after receiving the old primary's last WAL — writes paused only at the switch). Still, the k3s server, the 13 apps (mostly one replica each), Kafka, the shared Redis, the tunnel and the observability stack are on Ampere, so if Ampere goes down the whole site stops; if the DB node goes down, writes stop until the standby on the data node is promoted by hand (RPO of seconds). And there is no alert yet that says the primary DB is down — the 2026-12-19 lab reproduction fired 0 DB alerts, so for now it relies on the SLO alerts from customer · synthetic requests ([docs/125 §10-1](docs/125-postgres-ha-cluster-plan.md)). So the SLO promise is 99.5% a month (search 99%), and 99.9% waits for external monitoring, a promotion rehearsal, an always-on app node and moving Kafka and Redis off Ampere. This was a cost-first decision ([docs/91 §7](docs/91-slo-and-capacity.md) · [docs/114 §4-6](docs/114-db-node-separation-plan.md) · [docs/23](docs/23-infrastructure-decision.md) · `k8s/91`).
- **HPA was trialled in production but is not on permanently.** With the app node (x86, 2 OCPU) attached and gateway/catalog scaled to 3, the production read ceiling rose from 94.5 to 945.6 requests/s (p99 122 ms) — what grew was bulkhead capacity, not CPU. The second run went slightly over the SLO at 5xx 0.102% from the start-up surge, AOF write stalls on the shared Redis (up to 734 ms) and keep-alive skew; the third run with all three fixed (2026-12-06 — 3-minute ramp-up, a dedicated rate-limit Redis, CPU target 120%) held ~490 requests/s for 60 minutes at 5xx 0.000% and p99 28 ms (still 0 after evicting a catalog pod mid-run). Without the app node, today's production ceiling is step 80 · about 354 requests/s (2026-12-18 — double the 174.6 of 11-23), and the first limit is the single catalog pod (1 core at 95% CPU · DB pool 5), so raising the gateway bulkhead from 25 to 50 made things worse (step-80 p99 51 → 206 ms) and it stays at 25 ([docs/91 §4-2-1](docs/91-slo-and-capacity.md)). Why it is not on all the time: keeping the app node always on (about $55 a month) is left as a step toward 99.9%, and traces from the app node are missing ([docs/107 §7](docs/107-hpa-trial-app-node.md)).
- **The daily production traffic test found a weakness in production, and first passed its thresholds on 2026-12-04.** On its first automatic run (2026-11-30), catalog's connection pool of 3 equalled its search bulkhead of 3, so three slow searches held the whole pool and even the home and product pages returned 503 for about a minute. Closing it took five fixes: bulkhead = min(setting, pool − 2); a pool of 5 for catalog only; never ask the DB for a value a subcategory does not have; match brands by prefix so an index can serve them (8.2s → 20ms for the same combination); and pin the name-search execution plan for the duration of that one query (p95 4.03s → 0.35s over 200 search terms against 10M products in the lab). What remained — production being 4× slower than the lab on identical code — was **the postgres Pod's 512Mi memory limit and the default 128MB `shared_buffers`**: the 979MB product table fit in neither the buffer cache nor the Pod's page cache, so `EXPLAIN (ANALYZE, BUFFERS)` showed almost every block being read from disk. At 3Gi and 1GB, errors over the measured window went from 1.93% to **0% (0 / 10,801)** and p99 from 1.35s to **27ms** (name-search failures 13% → 0, p95 53ms), with no change to the execution plan. The automatic timer is still off: it passed once by hand, and it goes back on after a separate fix (a spurious 500 each time a notification SSE closes) passes again without silencing that alert. Some search queries stayed outside the SLO for a while — the baseline on the same 70 limit queries (v2a, 2026-12-09, after moving the primary to the DB node) returned 200 for all 210 requests and the price-band 503s (19 of 20 lines in part 1) are gone, but narrow price bands (median 1.03 s, max 3.7 s) and common name × category (1.14 s) are outside the SLO (95% ≤ 1 s). Two-character n-grams (v2b) were switched on on 2026-12-10 but rolled back at once: the n-gram condition was attached to every name search of two or more characters, so common names got worse (median 0.44 s → 3 of 5 hitting the 5 s limit) and so did two-character words (Korean 18/18 at the limit). With the condition limited to terms without a trigram, v2b was switched on again on 2026-12-11: two-character words not found went from 36/36 to 0/36, and common names, measured three times, did not get worse. In that run the same word took either 0.4 s or 0.8 s; the cause was PostgreSQL's JIT compilation (the custom plan's estimated cost crossed the threshold, adding about 0.6 s of compiling), so JIT is now off in catalog's connection pools (deployed 2026-12-11): two-character words take 0.15–0.41 s, and 7 of 10 narrow price-band lines got about 1 s faster. The remaining narrow price bands were solved by switching on the price-range column (v2c) in production on 2026-12-12 — all 82 lines answered their first request under 1 s (slowest line 5.1 → 0.62 s), 0 503s and 0 wrong counts, so no limit query is left outside the SLO. The production SLO metrics cannot be used to judge this, though — 99.7% of the 7-day requests in the catalog search SLI were test traffic (the 2026-12-06 HPA trial), so work has started to mark synthetic requests (`X-Synthetic` · a `traffic` tag) and take them out of the SLI (the marking was deployed to production on 2026-12-12; the rules that exclude it from the SLI went live in production on 2026-12-15 — after that, all 6,182 search requests of one `ops/70` run were recorded only as synthetic and stayed out of the SLI, [docs/118](docs/118-synthetic-traffic-separation.md)). The switch to ES was decided on 2026-12-27 — not for speed, but to add AI features to search — and since 2026-12-31 ES answers all searches with a term or a filter; see "What is next" below ([docs/106 §9](docs/106-daily-prod-traffic-test.md) · [docs/111 §2-8 · §3](docs/111-search-measurement-queries.md) · [docs/62 §20](docs/62-engineering-casebook.md)).
- **Production backups and PITR have passed their drills, but off-node retention is still a single location.** PostgreSQL and MongoDB backup CronJobs run daily and restore drills weekly; another machine pulls an off-node copy every day (30 days). PITR (WAL archiving) was turned on in production on 2026-12-08, in the same window as moving the primary to the DB node, and on 12-09 the first backup from the new primary (base 1.87GB), moving the archive-prune CronJob to the new volume, the weekly restore drill and a production point-in-time recovery drill (WAL replayed to the target time · table back as before the DROP TABLE · recovery server start → promotion in 3 s) all passed. The weekly Google Drive copy (age-encrypted) still needs first-time setup, and object-storage retention is not done. Nothing reported a failed weekly restore drill — on 2026-12-23 a success metric and an alert (no pass in over 8 days) were added in code, but that path has not been confirmed in production yet, and a failed off-node pull still has no alert, so a person checks it weekly ([docs/135](docs/135-ops-hygiene-calendar.md)). The cluster's own datastore (the k3s server's state.db — manifests, Secrets, and which volume lives on which node) had no backup at all until 2026-12-22 — a tool now backs it up without stopping the server, and a restore was verified in the lab (API ready in 7 s, matching object counts and volume-to-node bindings), but scheduling it in production and moving copies off the node are not done yet ([docs/132 §3 · §4](docs/132-node-maintenance-and-loss-runbook.md) · [docs/22 §2](docs/22-alerting-and-backup-automation.md) · [docs/15](docs/15-backup-and-dr.md)).
- **PortOne does not reach the payment screen.** Stripe, PayPal (sandbox) and bank transfer were checked end to end in production. PortOne (KG Inicis Japan payments) cannot connect to Inicis's test server (IP allow list — inquiry in progress), so it is hidden at checkout ([docs/49 §6](docs/49-payment-providers.md)). Inspecting the actual API responses revealed and fixed a defect where `customData` was double-wrapped. Because it fails closed, a wrong integration cannot leak money. The old V1 (Iamport) path was removed on 2026-12-28 — V1 webhooks carried no signature, so anyone could call them, and webhook signature verification is now mandatory (production runs V2, so no payment was ever taken through V1 — [docs/49 §5](docs/49-payment-providers.md)).
- **Manual checks of the egress policies remain.** The SOPS ciphertext is the source of truth for production Secrets, and the first rotation check and archived-key recovery drill were done on 2026-11-21 (next around 2027-02). Egress policies went into production on 2026-11-23; manual checks of payments, email and social login remain. How to rotate each key is now a runbook; rehearsing it in the lab (2026-12-23) showed that the Redis password rotation tool left the replica and the cache shard on the old password, and that restarting eureka cut search off for 42 seconds — both fixed. A further run on a lab switched to Sentinel (2026-12-25) showed that the Sentinels never received the new password and that the primary changed twice; both are fixed too (one switch-over, no app errors). The password was rotated in production the same day: the command that updates the checkout failed, the next one ran anyway, and so an old version of the tool was used — the Sentinels never got the new password and new pods of five services could not start. The old pods kept serving, so the customer path was not interrupted, and after recovery the new version ran to the end. One unplanned primary switch happened along the way; its cause is still unknown — repeating the rotation in the lab on 2026-12-29, and saturating CPU and disk, did not reproduce it, but it did expose a bug in the rotation tool that cut the Sentinels off from each other and kept new pods of three services from starting; that is fixed ([docs/134 §3-4 · §3-5](docs/134-secret-rotation-runbook.md)) ([docs/57 §23 · §24 · §26](docs/57-remaining-priorities.md)).
- **SMS two-factor authentication is not usable yet.** A Solapi sender is in place and was turned on in production with its keys and sender number on 2026-12-17, but the first send was rejected with `403 OverseasAccessBlocked` — Solapi's overseas-IP block also applies to the API, and the production server's outbound IP is judged to be overseas. A retry to a Korean number on 2026-12-24 got the same 403: what had been granted was permission to send **to** overseas numbers, while sending **from** an overseas server needs a different approval, the "overseas IP sending exception", which had not been requested yet (two similarly named approvals — the trap in docs/24 §9-1). That exception was requested from the account that issued the API key on 2026-12-24 and is awaiting approval (answer within 7 business days); after approval, one message each to a Korean and a Japanese number will confirm it. The IP carried in that response is now masked in logs and send results. Overseas (+81) numbers now receive verification codes only (in production since 2026-12-30) ([docs/24 §9-1 · §10](docs/24-sms-notifications.md)). Until then, TOTP and recovery codes.
- **Remaining observability work:** TLS trust settings on the observability path, tuning the trace sampling rate (currently 1.0), and traces from the app node (the Collector runs only on Ampere).
- **Security checks now cover dependencies and finding management; dynamic testing is still to come.** Known vulnerabilities (CVEs) in dependencies were scanned with OWASP Dependency-Check and fixed (2026-12-24), and a CI workflow now exists to re-run the scan weekly and on every PR that changes dependencies, **failing on any CVSS 7+ finding that is not in the baseline** (2026-12-25). Its first two CI runs failed on rate limits and timeouts while fetching vulnerability data; with that fixed, it passed for the first time on 2026-12-29. The Spring libraries that had no public fix were resolved by the Spring Boot 4 upgrade ([docs/104](docs/104-spring-boot-4-upgrade-plan.md)), so only frontend development tools remain in the baseline. Of 46 GitHub dependency alerts (all in the frontend), 35 are fixed; the other 11 are for build and test tools. The last four were closed by moving `react-router` to 7 (in production since 2026-12-30), after first fixing the payment return page, which sent its confirmation request twice. After the deploy a Stripe test payment and full refund succeeded in production (2026-12-31); PortOne is on hold. Findings are collected in DefectDojo. A WAF was trialled in detection mode on the lab cluster (all 6 attacks detected, 3 false positives, about 5 ms added), and production will use the Cloudflare WAF already in front (its rules are not set up yet). Dynamic testing of the running system (DAST) has not been done yet — active testing happens only on the lab cluster ([docs/137](docs/137-owasp-security-test-plan.md)).
- **config-server is not connected to a configuration repository.** Its config and decryption APIs now refuse requests without a password. Management endpoints are excluded from the external path.

The full list and the evidence for closed items are in [docs/54 §10](docs/54-improvements-vs-practice.md).

---

## What is next

| In progress · planned | Where it stands |
|---|---|
| **Search autocomplete** — switch between a Trie (dedicated Redis) and Elasticsearch completion and compare them. Dictionary built from Amazon ESCI (Apache-2.0) | Running on the lab cluster; production rollout steps ready ([docs/105](docs/105-autocomplete.md)) |
| **Suggestions from search logs** — collect zero-result queries and produce candidates. IPs are HMAC'd with a weekly key, raw values are never kept | Collection just went into production ([docs/103](docs/103-ai-search-plan.md)) |
| **AI query understanding** — only when a search finds nothing, a model (Gemini) turns the query (typos · synonyms · phrases like "red shoes under 5,000 yen") into product-type · color · size · price conditions and the search runs once more. The model's answer is used only as filter values that pass an allowlist | Code done (2027-01-01), not turned on — flag at 0%. The production baseline was measured first (200 golden queries): nDCG@10 0.40 with 58% returning nothing, versus 0.93 and 0% if the conditions were turned into filters perfectly. Plain terms already score 0.99, so it is attached only to zero-result searches. The model was chosen by comparing four on the same 200 queries — latency and cost of real calls, and the search score using its interpretations, are not measured yet. Two fixes that need no AI are also done in code: the analyzers that made mixed-language searches ("wireless 이어폰") return nothing (needs a reindex after the deploy), and a filter by color name. Next: measure real calls and settle the notice about sending search terms outside, then 1% ([docs/103 §3](docs/103-ai-search-plan.md)) |
| **Hybrid vector search** — mix products that are close in a multilingual embedding into the name (keyword) search, stored in Elasticsearch `dense_vector` if it goes ahead (the first plan was PostgreSQL `pgvector`) | Whether to do it is decided after query understanding (above) has been measured (2027-01-01), because the baseline shows up to 0.93 is reachable without vectors. No code yet. Only the cost of the first backfill has been measured, in the lab (2026-12-22, with `pgvector`, 2 million vectors · 384 dimensions): embedding is the bottleneck at about 1.1 hours for names only and about 6.8 hours for name + description; storage plus the HNSW index is about 7GB, building the index took 7 min 30 s, and search p95 was 2–3 ms (the 2 million vectors were made by adding noise to 20,000 real embeddings). Embedding speed on the production (ARM) nodes is unverified ([docs/103 §3](docs/103-ai-search-plan.md)) |
| **Behavior log** — collect which products are viewed and added to the cart, by anonymous session with no user id. Raw material for recommendations; the first use is an "also viewed" list built from aggregates alone, with no model | Design plus P0 reproduction (2027-01-02 — poisoning paths and a 1M-event load measured in container tests); no production code yet ([docs/138](docs/138-behavior-log-plan.md)) |
| **Elasticsearch in production** — all production searches with a term or a filter now run on ES (100% since 2026-12-31). A feature-flag ratio switches back at any time | The full-search path on ES (filters · order · paging), an index queue, generational reindex and per-request PostgreSQL fallback are implemented — switch at any time with one ratio (2026-12-04). Speed was not the pressing reason — with two-character n-grams (2026-12-11) and a price-range column (v2c, 2026-12-12) on PostgreSQL, the limit queries at production scale (2 million) are within the SLO. In a lab comparison (2026-12-26, 10 million products), of 52 limit combinations PostgreSQL hit the 5 s limit on 20 while ES answered all within 140 ms, with identical filter results and nDCG@10 of 0.37 vs 0.49 ([docs/139](docs/139-search-engine-comparison-runbook.md)). **On 2026-12-27 it was decided to move production search to ES** — in order to add AI features to search. The repository's ES version was raised to 9.5.8 (results confirmed identical to 8.15 in the lab); on 2026-12-28 a fresh ES 9.5.8 was brought up on the production data node. On 2026-12-29 all 2 million products were reindexed (0 failures) and 10% of searches went to ES, then 50% on 2026-12-30 — before that step, 600 search terms were sent at 10%: the 59 that ES received all returned 200 with 0 PostgreSQL fallbacks and a p95 of 0.146 s (0.313 s for the 541 on PostgreSQL; sent one at a time, not a load test). About 5,400 searches over two days, up to the end of the 50% stage, also had 0 fallbacks and 0 indexing failures, so it went to 100% on 2026-12-31. Listings with neither a search term nor a filter stay on PostgreSQL regardless of the ratio — sent to uncached ES, they collapsed at the first step (about 236 requests/s) in the lab ([docs/111 §2-8](docs/111-search-measurement-queries.md) · [docs/112 §13-3](docs/112-es-product-search-design.md)) |
| **Redis redundancy (Sentinel)** — turn the formerly single `redis` (login-failure locks · chat fan-out · carts · caches) into a primary · replica with three Sentinels. The problem is not capacity but stopping when one machine dies, so no Cluster | Decided to do this before the ES switch-over (2026-12-13). Design — primary (Ampere) · replica (state node) · three Sentinels (two on Ampere · one on the state node) ([docs/119](docs/119-redis-sentinel-design.md)). Stage 1 app code — shared-Redis endpoints go through one helper (guard B-123), and a watchdog re-creates connections and subscriptions when the primary changes: in a container test, 4.2 s from stopping the primary to the first write (without it the app stayed on the old primary for the whole 90 s) — deployed to production on 2026-12-12 (with no Sentinel settings — still a single node for now). Stage 2 (manifests · `ops/75` · three alerts) lab rehearsal (2026-12-16) — failover 6.6 s after the primary stalls, no writes lost while the primary pod restarts. Lab rehearsal switching the apps too (2026-12-17) — the first run found cart · chat staying on the old primary because of hand-built Redisson clients, so Redisson now goes through the same helper; in the second run all seven services were on the new primary, all followed 6.6–7.4 s after the primary stalled, and 1,045 probe requests saw no 5xx. **Switched over in production on 2026-12-17** — two new Redis nodes · three Sentinels were brought up alongside, took over the old `redis` data, and were switched to in a window (after one unintended switch-over earlier that was rolled back); the seven services were restarted and an image with the Redisson fix was deployed, moving every app connection to the new primary (primary on Ampere · replica on the state node). Next: retire the old `redis` — lab verification is done (2026-12-24: restarting the old redis silently makes a stale second primary with no alert, so scaling it to 0 is both safe and needed); it was scaled to 0 in production too (2026-12-24). The four tools that pointed directly at this `redis` now use the current primary known to Sentinel, and it leaves the manifests after a watch period until around 12-31 ([docs/136 §3](docs/136-state-layer-finish-runbook.md)) |
| **Three Kafka brokers** — turn today's single broker (RF 1) into one each on Ampere · the data node · the state node (broker plus KRaft controller · RF 3 · min ISR 2). Rather than growing the current one, stand up a new cluster alongside and move over in one window | Designed (2026-12-17 — [docs/126](docs/126-kafka-three-broker-plan.md)). Lab — with one broker, stopping it for 300 s kept orders going (0 failures) but piled up 1,017 outbox rows and stalled the saga with no alert firing → added the `KafkaUnreachable` alert. With three, stopping one broker for 300 s gave 0 order failures and no outbox backlog. The first switch-over rehearsal left a tail of 2,271 messages written by a pod still on the old broker that the new cluster never read, so a mirror (MirrorMaker 2) was added and the rehearsal repeated — all 321 tail messages moved. Stopping the broker on Ampere or cutting it off the network kept writes going with no split brain; stopping the two outer brokers together made writes fail, but the outbox caught them (624 rows) and drained within 30 s of recovery (0 customer failures). Publish p99 went from 3 to 9 ms (`acks=all` — the outbox relay sends outside the request, so it does not add directly to customer request time). With the bulkhead · ceiling measurements done (2026-12-18), the preconditions for the production switch-over are met and a command-level runbook is ready — the user picks the window |
| **Primary DB high availability** — one PostgreSQL member each on the DB · data · state nodes (one primary + two synchronous candidates · automatic promotion). No sharding or distributed SQL | Planned (2026-12-17 — [docs/125](docs/125-postgres-ha-cluster-plan.md)). Decided on CloudNativePG and a synchronous quorum of `ANY 1` (carry on asynchronously if both replicas are gone) (2026-12-18). Lab reproduction of today's shape (2026-12-19) — hard-stopping the DB node VM paused writes until a person came and promoted the standby (back 1 s after promotion) with 0 / 9,752 commits lost, but not a single alert said the primary DB was down. Three-member CloudNativePG lab (2026-12-21 – 22) — the same failure was promoted automatically in about a minute (62.5 s) with nobody involved, a planned switchover took 11 s, with both replicas stopped writes carried on asynchronously after 24 s, and every run lost 0 commits · synchronous commit costs about 0.5 ms per commit. However, when only the link between the primary and its replicas was cut there was no failover, and writes stalled for as long as the cut lasted (270 s). In the backup → restore drill the data matched the original, and the migration · failure procedures are written up as a runbook ([docs/130](docs/130-postgres-ha-runbook.md)). Production still runs the old shape; the primary-down alert goes in together with the production cluster |
| **Double-entry payment ledger** — an append-only ledger inside the order service (the DB triggers reject updates, deletes and commits where debits ≠ credits); the five paths that move money (payment confirmation · bank-transfer deposit · refund · external refund · delivery / purchase confirmation) post entries in the same transaction | Code done (2026-12-18 – 19) — ledger · guard B-125, a backfill for existing orders (switch off by default), daily reconciliation · balance checks with four alerts (two critical). Deployed to production on 2026-12-27; on 2026-12-31 the 51 orders that predate the ledger were backfilled in production, leaving all three reconciliation counts (mismatched · missing · unbalanced) at 0. Next: PG settlement reconciliation ([docs/127](docs/127-double-entry-ledger-plan.md)). A runbook and SQL tools cover the backfill · alert triage · reversing entries ([docs/129](docs/129-ledger-runbook.md)) |
| **Split off the cache tier (consistent hashing)** — when sessions · locks and caches share the single `redis` and caches grow, `volatile-lru` evicts sessions too (they have TTLs). Move only the caches to dedicated Redis shards, picking the shard with a weighted HRW ring so few keys move when the shard count changes | The production inventory is 3.9 MB / 256 MB on the shared Redis, so nothing happens yet — reproduced first instead of waiting: in a container test (only the limit lowered to 2 MB), cache pressure evicted 298 of 300 sessions. Code done (ring · per-shard writers · circuit breaker · guard B-124) · deployed to production on 2026-12-13 (with the switch empty), first cache shard `cache-redis-0` brought up on 12-14, and **the switch turned on in production on 2026-12-15** (shard keys 519 · 3.3 MB / 128 MB · 0 evictions). The same day, a lab reproduction (real app · 100 logged-in sessions, same load) kept 0/100 sessions with 33,203 shared-Redis evictions when off, and 100/100 with 0 when on. Next: tune the shard limit ([docs/120](docs/120-consistent-hashing-plan.md)) |
| **Bulk review seed** — measure the paths of review-heavy products with 4 million reviews in the lab and 400,000 in production | Loading 4 million in the lab (15 minutes) made one review-list request for a product with 5,000 reviews kill two user-service pods at the container memory limit (768Mi), and one rating-recount round took 67 minutes. The code that pages review lists on the server (totals · average · distribution by aggregation) and recounts ratings in batches over changed rows only went to production on 2026-12-16. Re-measuring in the lab remains; the production seed after the ES switch-over comparison ([docs/122](docs/122-review-seed-plan.md)) |
| **PITR (WAL archiving)** — recovery to any point in time | On in production (2026-12-08, same window as the primary switch) — pruning of the new archive and a production point-in-time recovery drill passed on 12-09 ([docs/15 §2.4](docs/15-backup-and-dr.md) · [docs/114 §4-6](docs/114-db-node-separation-plan.md)) |
| **Turning on SMS two-factor auth** | Code, screens and the Solapi connection are done; turned on in production on 2026-12-17 but blocked by the overseas-IP check (403); the overseas-IP sending exception was requested on 2026-12-24 and awaits approval ([docs/24 §9-1](docs/24-sms-notifications.md)) |
| **Public demo accounts** — accounts anyone can try. Writes are limited at the gateway, reset daily | Implemented, still disabled in production ([docs/100](docs/100-demo-accounts.md)) |
| **Upgrade to Spring Boot 4** | The code raised to Boot 4.2.1 + Spring Cloud 2026.0.1 is merged into the working branch (2026-12-27) — unit and container tests pass, with Jackson first kept at 2 and then moved to 3 the same day in five steps (the JSON already stored in Redis and Kafka keeps its Jackson 2 shape, pinned by fixed-byte tests · the Jackson 2 that the Eureka client pulls in stays on the classpath). Tests caught ten changes that compile but would have broken production (e.g. the only executor bean, a single-thread one, being used for the STOMP channels and stopping all chat · the trace export keys being renamed so tracing silently turns off · cache eviction becoming asynchronous and serving stale reads). Lab measurements (2026-12-26) put the browse and order ceilings at the 3.5 baseline (916 and 502 requests/s). Free support for the 3.5 line ended on 2026-06-30. **Deployed to production on 2026-12-27** (Boot 4.2.1 · 10 migrations — the move to Jackson 3 was deployed on 2026-12-28). The deploy ran from a production checkout still on the old revision, so the new images got the old configuration (the new settings equal the code defaults, so nothing broke); it was aligned the next day, and the deploy script now stops when the checkout's manifests differ from the version being deployed. The post-deploy social login check found that an existing account got a 500 from its second login on — an old defect unrelated to Boot 4 (a lazily loaded role read inside the security filter); it was fixed and deployed on 2026-12-28, and Google and GitHub logins were confirmed in production ([docs/104](docs/104-spring-boot-4-upgrade-plan.md)) |
| **A read-only load test in production every day** — it avoids deploys · firing alerts · busy hours · the backup window by itself, and stops on the spot if 5xx or p99 crosses a threshold | The runner is ready; the daily timer stays off and each run is started by hand ([docs/106](docs/106-daily-prod-traffic-test.md)) |
| **A daily synthetic customer journey** — sign-up → search → purchase and payment → cancellation (at payment, at delivery, and cancellations that must be refused) → review → account withdrawal, run in production every day in random numbers, to catch regressions on the write paths the read-only load never touches before customers do | Three days of runs in production with 0 failures; automatic daily runs are still to come. The work started with what keeps production data clean. Container tests first reproduced the pollution (2026-12-24 — a synthetic order doubled net revenue, synthetic reviews pulled a rating from 5.0 to 3.0); code is done for synthetic accounts that only a secret key can create, a mailbox that never sends outside, synthetic products, synthetic payments, simulated tracking that attaches only to synthetic deliveries, search-log filtering and guard B-127 (2026-12-25, switched off by default). The runner (`ops/80` — plans each day from a seed, drives k6 and judges the result) and two alerts are written too. The lab rehearsal (2026-12-29 — four days' worth, advancing the date) finished with 0 failures and no pollution of real products, orders or ratings, and exposed a bug where synthetic customers who logged in with a password could not add synthetic products to the cart — fixed and deployed. On 2026-12-30 the switch was turned on in production and the first run (1 sign-up · 1 purchase · 3 searches) passed with no pollution. On the third day the pre-run check first skipped the run because the alert about the ledger backfill was firing; once the backfill cleared it, the run passed (2026-12-31). Next: a few more runs at the same numbers, then the full range and the daily timer ([docs/133](docs/133-daily-synthetic-customer-journey.md)) |
| **HPA (horizontal autoscaling) trial** — the production node has no spare CPU, so an app node is added only during the trial | Three trials — the third held 60 minutes at 5xx 0.000% and p99 28 ms. Always-on waits for an always-on app node (docs/89 stage 2) ([docs/107](docs/107-hpa-trial-app-node.md)) |
| **Failure drills on AWS** — bring up the same node layout as production on AWS (EC2 + k3s) only when needed to practise failure and recovery, and compare managed RDS Multi-AZ failover with the self-built high availability using the same probe | Terraform files and validation only (2026-12-30) — nothing has been brought up or measured yet. Production is not moving to AWS ([docs/143](docs/143-aws-prod-terraform.md) · [144](docs/144-rds-failover-comparison.md)) |
| **Prepaid points** — pay for orders with points bought in advance by card; the money received is booked in the ledger as a liability, not revenue | Plan only (2026-12-30) — no code yet. The recommendation is to do it after the AI search features ([docs/142](docs/142-prepaid-points-plan.md)) |
| **Convenience-store payment (Japan)** — add konbini payment to the existing Stripe integration instead of adding another provider | Plan only (2026-12-31) — no code yet; to be done after the first step of the AI search features (query understanding). The hard part is that, unlike a card, the money arrives days later or never ([docs/146](docs/146-konbini-payment-plan.md)) |

---

## How to read the docs

1. [**docs/62 — Engineering casebook**](docs/62-engineering-casebook.md): 24 key cases, each with problem · response · limits · improvements and the O'Reilly books used as references.
2. [**docs/54 — Improvements vs. industry practice**](docs/54-improvements-vs-practice.md): what was lacking in each area and where it stands now, plus 10 lessons learned.
3. [**docs/00 — Before/after master index**](docs/00-before-after.md): a history index of what was fixed and how since the hand-over (it includes figures as of 2026-07).
4. [**docs/128 — API specification (OpenAPI)**](docs/128-api-documentation.md): the specs of 10 services and 144 endpoints are generated from the code (a test fails when they drift). The JSON files and a viewer page are in `docs/api/`.
5. Topics of interest — payments [35](docs/35-payment-verification.md) · [49](docs/49-payment-providers.md) ·
   stock [59](docs/59-stock-reservation.md) · deployment [36](docs/36-deployment-pipeline.md) · [55](docs/55-zero-downtime-migrations.md) ·
   security [27](docs/27-security-review.md) · [30](docs/30-git-history-secret-exposure.md) ·
   observability [11](docs/11-observability-and-kafka-reliability.md) · [51](docs/51-logging.md) · [63](docs/63-opentelemetry.md) ·
   load testing [83](docs/83-load-test.md) · production releases [85](docs/85-release-deploy-runbook.md) ·
   SLO · capacity [91](docs/91-slo-and-capacity.md) · remaining security work [57](docs/57-remaining-priorities.md) · operations scripts (by scenario) [96](docs/96-ops-scripts-by-scenario.md)
6. Full list — [docs/README.md](docs/README.md)
7. **If you read the code** — code comments are written in Korean, but **every Korean comment is immediately followed by
   a Japanese translation starting with `[JA]`** (Java · JS · shell · YAML · Dockerfile alike). Recommended entry points: tracing across the outbox and Kafka
   (`common/.../outbox/OutboxTraceContext.java`), the service-to-service mTLS decision (`common/.../security/InternalCallerFilter.java`),
   the payment Saga (`order-service/.../saga/OrderSaga.java`), webhook signature verification (`.../payment/stripe/StripeWebhookVerifier.java`),
   stock holds (`catalog-service/.../service/StockReservationService.java`), and the trace Collector configuration (`observability/otel-collector.yml`).

---

## Running

```bash
# 0. Certificates — required first, since every service starts with HTTPS (local CA, offline)
./ops/07-issue-certificates.sh
set -a; source ./certs/certs.env; set +a

# 1. Backend (Java 21)
./gradlew test                    # unit tests
./gradlew test -PwithContainers   # also run Testcontainers integration tests (requires Docker)

# 2. Frontend
cd frontend && npm ci && npm test && npm start
```

- **Production deployment (k3s) follows the [docs/33 deploy runbook](docs/33-deploy-runbook.md).** Deployment is a single `./ops/28-deploy.sh <environment> <version>` (image check → migration check → smoke test → rollback on failure).
- **Secrets are not in the repository.** Copy `k8s/20-secret.example.yaml` and fill in the values (`20-secret.yaml` is gitignored).
- **When adding a new service**, follow the [docs/61 checklist](docs/61-adding-a-service.md).

---

## Development history

| Period | Work |
|---|---|
| 2024.07 ~ 2024.09 | Initial development, core features. The frontend was forked from [full-amazon-clone](https://github.com/no2ehi/full-amazon-clone) and migrated from Next.js to React |
| 2025.01 ~ 2025.03 | Migration to microservices |
| 2025.08 ~ 2025.10 | Elasticsearch adoption, mTLS, multi-stage builds |
| 2025.10 ~ 2026.09 | **Reliability · security · operations · quality** — the key cases above. Shipping · notifications · customer support · stock reservation · i18n · more payment methods, production deployment on OCI and CI/CD |
| 2026.10 | **Scale · operations** — load testing with 1 million and 10 million products and game days on the lab cluster ([docs/83](docs/83-load-test.md)), a bundled production release collecting per-service review fixes ([docs/85](docs/85-release-deploy-runbook.md)), NFKC for Japanese input · Japanese payments, CSP enforcement, a store-password rotation tool (ops/59) |
| 2026.11 | **SLOs · security hardening** — 5 SLOs with error budgets · external monitoring ([docs/91](docs/91-slo-and-capacity.md)), JVM and GC measurement scenarios ([docs/92](docs/92-jvm-measurement-scenarios.md)), JRE and nginx security fixes, immediate access-token revocation · two-factor recovery codes · SMS two-factor authentication, trusted-package restriction for Kafka deserialization, actuator moved to a management port, egress NetworkPolicy, Secrets as SOPS ciphertext, Japanese annotations in code comments. Late month: PostgreSQL standby (RPO of seconds) · hybrid with a remote node at home · egress applied to production · public demo accounts ([docs/100](docs/100-demo-accounts.md)) · Feign circuit breakers ([docs/101](docs/101-feign-circuit-breakers.md)) · precomputed filter menus · measuring the production read ceiling |
| 2026.12 | **DB node · delivery** — moved the PostgreSQL primary to a DB node and turned on production PITR, passing a point-in-time recovery drill ([docs/114](docs/114-db-node-separation-plan.md)), third HPA trial within the SLO for 60 minutes ([docs/107 §7](docs/107-hpa-trial-app-node.md)), carrier tracking via 17TRACK (signature-verified webhook · delivery tests A–E passed against a mock server — [docs/108 §8-3](docs/108-delivery-traffic-test.md)), an ES search path (flag ratio · PostgreSQL fallback · 100% of production search — [docs/112](docs/112-es-product-search-design.md)), search limit queries brought within the SLO without ES (two-character n-grams · JIT off · price-range column — [docs/111 §3](docs/111-search-measurement-queries.md)), SLOs re-evaluated for multiple nodes ([docs/91 §7](docs/91-slo-and-capacity.md)), the cache-tier shard turned on in production ([docs/120](docs/120-consistent-hashing-plan.md)) · Redis Sentinel switched over in production ([docs/119](docs/119-redis-sentinel-design.md)) · three Kafka brokers designed and rehearsed in the lab ([docs/126](docs/126-kafka-three-broker-plan.md)) · alert runbooks ([docs/124](docs/124-alert-runbook.md)) · a double-entry payment ledger (in production — [docs/127](docs/127-double-entry-ledger-plan.md)) · a primary DB high-availability lab on CloudNativePG ([docs/125 §10-2](docs/125-postgres-ha-cluster-plan.md)) · a Kafka message runbook (deciding what is safe to replay from the DLT — [docs/131](docs/131-kafka-message-runbook.md)) · a node maintenance and loss runbook, with k3s datastore backup and restore tried in the lab ([docs/132](docs/132-node-maintenance-and-loss-runbook.md)) · runbooks for secret rotation, ops hygiene and finishing the state layer ([docs/134](docs/134-secret-rotation-runbook.md) · [135](docs/135-ops-hygiene-calendar.md) · [136](docs/136-state-layer-finish-runbook.md)) · coupon quotes over gRPC (HTTP by default) and circuit breakers and load balancing on the gRPC paths ([docs/66 §11](docs/66-grpc-stock-reservation.md)) · a dependency vulnerability scan, DefectDojo and a WAF trial in the lab ([docs/137](docs/137-owasp-security-test-plan.md)) · pollution barriers and a runner for the synthetic customer journey, with a first production run ([docs/133 §7](docs/133-daily-synthetic-customer-journey.md)) · the upgrade to Spring Boot 4.2 (in production — [docs/104 §2-2](docs/104-spring-boot-4-upgrade-plan.md)) · a PostgreSQL vs ES search comparison (10 million products in the lab — [docs/139](docs/139-search-engine-comparison-runbook.md)) · the move to Jackson 3 ([docs/104 §2-3](docs/104-spring-boot-4-upgrade-plan.md)) · saga compensation (coupon and cart rollbacks) moved to the outbox ([docs/37 §2.2.2](docs/37-transaction-boundary-audit.md)) · an admin audit log and mandatory two-factor login for admins (in production — [docs/140](docs/140-admin-audit-log.md) · [141](docs/141-admin-two-factor-and-recent-login.md)) · the failure-response set ([docs/failure/](docs/failure/01-failure-catalog.md)) |

## ERD

References between services in the core e-commerce domain. Solid lines are FKs within the same DB; dotted lines are logical references between services (separate DBs, so no FKs).

```mermaid
erDiagram
    USERS {
        bigint user_id PK
        varchar email UK
    }
    REVIEW {
        bigint review_id PK
        bigint user_id FK
        bigint product_id
    }
    WISHLIST {
        bigint wish_item_id PK
        bigint user_id FK
        bigint product_id
    }
    PRODUCT {
        bigint product_id PK
        bigint category_id FK
    }
    PRODUCT_SKU {
        bigint skuproduct_id PK
        bigint product_id FK
        bigint color_id FK
    }
    PRODUCT_SIZE {
        bigint size_id PK
        bigint skuproduct_id FK
        varchar sku_code
        int quantity
    }
    STOCK_RESERVATION {
        bigint reservation_id PK
        bigint order_id
        bigint product_id
        int qty
    }
    CART {
        bigint cart_id PK
        bigint user_id
    }
    CART_PRODUCT {
        bigint cartproduct_id PK
        bigint cart_id FK
        bigint product_id
        varchar sku_code
    }
    ORDERS {
        bigint order_id PK
        bigint customer_id
        varchar order_status
    }
    ORDER_PRODUCT {
        bigint order_product_id PK
        bigint order_id FK
        bigint product_id
        varchar sku_code
    }
    PAYMENT {
        bigint payment_id PK
        bigint order_id UK
        bigint customer_id
    }
    USERS ||--o{ REVIEW : "user_id"
    USERS ||--o{ WISHLIST : "user_id"
    PRODUCT ||--o{ PRODUCT_SKU : "product_id"
    PRODUCT_SKU ||--o{ PRODUCT_SIZE : "skuproduct_id"
    CART ||--o{ CART_PRODUCT : "cart_id"
    ORDERS ||--o{ ORDER_PRODUCT : "order_id"
    USERS ||..o{ CART : "user_id"
    USERS ||..o{ ORDERS : "customer_id"
    USERS ||..o{ PAYMENT : "customer_id"
    PRODUCT ||..o{ REVIEW : "product_id"
    PRODUCT ||..o{ WISHLIST : "product_id"
    PRODUCT ||..o{ CART_PRODUCT : "product_id"
    PRODUCT ||..o{ ORDER_PRODUCT : "product_id"
    PRODUCT_SIZE ||..o{ ORDER_PRODUCT : "sku_code"
    PRODUCT ||..o{ STOCK_RESERVATION : "product_id"
    ORDERS ||..o{ STOCK_RESERVATION : "order_id"
    ORDERS ||..o| PAYMENT : "order_id"
```

> All tables and columns per service are in [docs/69 ERD](docs/69-erd.md). It is generated with `ops/tools/gen-erd.py` from a DB
> with the Flyway migrations actually applied, so it never drifts from the schema.

## Related projects

[**distributed-email-service**](https://github.com/ruke79/distributed-email-service) —
a separate repository implementing Chapter 23 of *System Design Interview* Vol. 2 (Cassandra · Elasticsearch · MinIO · k6).
Only **the sending-pipeline patterns** were ported into this repository, without adding new infrastructure ([docs/29](docs/29-transactional-email.md)).
