# 92. JVM 측정 시나리오 — 성능 책 두 권을 이 시스템에

[日本語](92-jvm-measurement-scenarios.md) | **한국어**

> 📝 **상태(2026-11-17) — 준비, 측정 전.** 성능 책 두 권의 장별 측정 시나리오를 이 시스템(백엔드 13개 · k3s · JDK 17 JRE 이미지)의 서비스 · 도구 · 명령 · 판정으로 옮겼다. 부하 없이 바로 보는 사실 표 `ops/60-jvm-facts.sh`(§2)를 더했고, 나머지는 이미 있는 `ops/53` · `ops/58` · Prometheus 로 잰다(§3 · §4). **결과는 아직 하나도 없다** — §5 표는 비어 있다.
>
> ⚠️ **정직한 고지**: 이 문서를 쓰면서 측정은 하지 않았다. 원본인 두 책의 "측정 시나리오" 문서(다른 저장소 — 이름과 번호로만 가리킨다)도 측정 결과가 아니라 **계획**이다. §2 의 "예상" 은 매니페스트 한도와 JDK 규칙으로 계산한 값이고, 1 코어 · 768Mi → Serial · 384MB 와 1Gi → 512MB 만 docs/91 §4-3 에서 같은 조건으로 확인됐다. 코드에 대한 단정은 grep 으로 확인한 것만 적었고, 못 찾은 것은 "확인 못 함" 이라고 적었다. 판정은 절대 수치가 아니라 **방향 · 비율**로 한다(docs/19 §0 · docs/83 §1 — 실습 클러스터의 수치는 코어를 나눠 쓴 값이다).

## 0. 요약

**왜**: docs/91 §4-3 이 GC 측정 배선(천장 표의 GC 열 · 경보 · 대시보드)과 로드맵 ①~④ 를 세웠다. 그 로드맵은 "GC 를 바꿔 본다" 하나인데, 책 두 권의 시나리오에는 그 앞(JVM 이 무엇을 골랐나)과 옆(JIT · 스레드 · 커넥션 · 힙 밖 메모리 · Kafka 리밸런스)이 더 있다. 이 문서는 그 시나리오를 하나씩 이 시스템에 대 보고 **무엇을 어떤 명령으로 재고 무엇으로 판정하나**를 정한다. docs/91 과 겹치는 배선 · 지표 설명은 되풀이하지 않고 가리키기만 한다.

| 층 | 무엇 | 도구 | 이 문서의 행 | 상태 |
|---|---|---|---|---|
| ① 부하 없이 바로 | JVM 이 컨테이너 한도를 보고 고른 것 — GC · 힙 · 스레드 · ForkJoin 병렬도 · 코드 캐시 | `ops/60-jvm-facts.sh`(새) · Prometheus 한 번 | F-1 ~ F-6(§2) | 6 — 모두 바로 가능 |
| ② 부하 중 | 천장 계단의 지연 · CPU 냐 GC 냐 · 어디에 CPU · 할당 · 대기 · 메모리 · 리밸런스 | `ops/53 ceiling`(GC 열) · `ops/58` · `vmstat` · PromQL | L-1 ~ L-12(§3) | 12 — 모두 바로 가능(둘은 도구 동작 확인 필요) |
| ③ 비교 실험 | 변수 하나만 바꿔 같은 부하로 — GC · 힙 · CPU 한도 · 데움 · 레플리카 · 풀 · 기동 | `ops/53`(`replicas` · `pool` · `jvm` · `STAGES`) · 새 도구 | X-1 ~ X-14(§4) | 14 — 바로 가능 8 · 새 도구 필요 6 |
| 해당 없음 | 이 시스템에 그 대상이 없거나 이미 반영됨 | — | N-1 ~ N-12(§4-4) | 책 시나리오 29개 |

- 책 표기: **JP** = Scott Oaks *Java Performance* 2판의 측정 시나리오(S2-1 … S11-3, 30개), **OC** = Evans · Gough *Optimizing Cloud Native Java* 2판의 측정 시나리오(1-1 … 15-3 · A-1 … B-3, 48개). 78개 모두 아래 어느 한 행(또는 해당 없음)에 들어 있다 — 색인은 §4-5.
- 순서: ① → ② → ③. ① 이 틀리면(예: 생각과 다른 GC) ② · ③ 의 해석이 다 바뀐다.

---

## 1. 실습 클러스터 준비

측정은 운영이 아닌 실습 클러스터(k3s — 서버 하나 · 에이전트 둘 이상)에서 한다. 시작 전에 노드가 모두 Ready 이고 데이터 파드 · 앱 파드가 Running 인지, 일시정지에서 깨운 VM 이면 시계가 맞는지(`timedatectl`)를 본다. 끝나면 측정용 설정을 꼭 되돌린다: `./ops/53-load-k6.sh limits default` · `pool default` · `replicas default` · `jvm default`.

---

## 2. ① 부하 없이 — 사실 표(`ops/60-jvm-facts.sh`)

```bash
./ops/60-jvm-facts.sh                                  # 백엔드 13개 — 결과 ~/.ecommerce-msa/jvm-facts/<UTC 시각>/jvm-facts.md · raw/<서비스>.txt
./ops/60-jvm-facts.sh catalog-service gateway-server   # 고른 서비스만
ALLOW_PROD=1 ./ops/60-jvm-facts.sh catalog-service     # 운영 — 한가한 시간에 서비스 하나씩(아래)
```

**무엇을 하나**: 서비스마다 가장 오래 뜬 Running 파드 하나에서, 그 컨테이너의 한도 · 이미지 · 환경 변수 그대로 **두 번째 JVM** 을 `-XX:+PrintFlagsFinal -XshowSettings:system -version` 으로 띄운다. JRE 이미지라 `jcmd` 가 없어 돌고 있는 JVM 에 붙을 수 없기 때문이다 — 같은 입력이면 에르고노믹스도 같다. 엔트리포인트(`ops/Dockerfile.runtime`)와 같은 `-XX:MaxRAMPercentage=${JVM_MAX_RAM_PERCENTAGE}` 와 `JAVA_OPTS` 를 주되, 파일에 쓰거나 붙는 옵션(`-Xlog` · JFR · 에이전트 · 덤프 경로)은 뺀다(돌고 있는 JVM 의 gc.log 를 덮지 않게).

**표의 열 · 읽는 법**

| 열 | 뜻 | 볼 것 |
|---|---|---|
| 한도 CPU / 메모리 | 매니페스트의 `limits` | 아래 예상과 같은지 |
| 본 CPU · 본 메모리 · cgroup | `-XshowSettings:system` 의 Effective CPU Count · Memory Limit · Provider | 한도가 JVM 에 그대로 보이는지(cgroup v2) |
| GC | `Use*GC` 중 true 인 것 | **본 CPU < 2 면 Serial** — 정지 동안 한 스레드가 전부 치운다 |
| 최대 힙 · 첫 힙 | MaxHeapSize · InitialHeapSize | 메모리 한도 × `MaxRAMPercentage` |
| GC 스레드 병렬/동시 · JIT 스레드 · 코드 캐시 | ParallelGCThreads/ConcGCThreads · CICompilerCount · ReservedCodeCacheSize | 1 코어에서 컴파일 스레드가 앱과 같은 코어를 나눈다(L-8) |
| 압축 oop | UseCompressedOops | 힙이 작아 늘 true(N-3) |
| ForkJoin 병렬도 | 본 CPU − 1(최소 1) — JDK 규칙으로 계산 | 1 이면 `parallelStream` · `CompletableFuture` 기본 실행기는 병렬이 아니다(F-3) |
| JDK | 판 | `ops/Dockerfile.runtime` 의 고정 판(B-98)과 같은지 |

**예상**(매니페스트로 계산 — 측정 전):

| 서비스 | 한도 | GC | 최대 힙 | 첫 힙 | JIT 스레드 | ForkJoin |
|---|---|---|---|---|---|---|
| catalog-service | 1000m / 1024Mi | Serial | 512M | ~16M(1/64) | 2 | 1 |
| 나머지 12개(gateway · user · cart · order · pay · coupon · chat · notification · delivery · saga-projection · eureka · config) | 1000m / 768Mi | Serial | 384M | ~12M(1/64) | 2 | 1 |

- 384M · 512M · Serial 은 docs/91 §4-3 이 같은 조건으로 확인한 값이다. 첫 힙은 `InitialRAMPercentage` 기본(1.5625%)으로 계산한 값, JIT 스레드 2 는 계층형 컴파일의 하한으로 본 값이라 표로 확인한다. Serial 이면 GC 스레드 열은 뜻이 없다.
- 운영은 `ops/28 local`(→ `external` → `prod` → 베이스)이라 같은 한도다(`external` 은 CPU **요청**만 100m 으로 낮춘다). `k8s-overlays/oci`(2 OCPU 용 — 800m · 512Mi · `-XX:MaxRAMPercentage=60 -XX:+UseSerialGC`)를 쓰면 최대 힙은 ~307M 이 된다.
- 한도가 없는 파드라면 JVM 은 노드(VM)의 vCPU 를 본다 — 그러면 G1 이 된다. 표의 "본 CPU" 가 1 이 아니면 그 파드의 한도부터 본다.

**운영에서 돌릴 때**: 두 번째 JVM 은 `-version` 만 하고 끝나지만(힙은 예약만, 쓰는 메모리는 수십 MB) 768Mi 한도의 파드 안에서 잠깐 함께 산다. `ALLOW_PROD=1` 일 때만, 한가한 시간에 서비스 하나씩. 출력에 비밀은 없다(`JAVA_TOOL_OPTIONS` 는 스토어 경로만 — B-83).

**시험**: `JvmFactsScriptTest`(5 — 1 코어면 Serial 이고 `-Xlog` 파일 옵션을 뺀다 · 4 코어면 G1 · ForkJoin 3 · 운영은 명시적 허락 · 파드 없음 · 실패해도 다른 서비스는 계속 · 서비스 이름 검사). 시험의 실제 JVM 으로 탐침을 돌린다.

### 2-1. ① 의 행

| 행 | 책 시나리오 | 무엇을 · 어떻게 | 판정 | 상태 |
|---|---|---|---|---|
| F-1 | JP S5-1 · S3-1, OC 4-1 · 8-1 · 9-2 | 한도 → GC · 힙 · 본 CPU/메모리 — `ops/60` | 위 예상과 같으면 끝. 다르면 그 서비스의 한도 · `JAVA_OPTS` · `JVM_MAX_RAM_PERCENTAGE` 를 본다 | 바로 가능 |
| F-2 | JP S3-1(컴파일러 스레드 표), OC 6-3(크기) | JIT 스레드 · 코드 캐시 크기 — `ops/60` 의 열 | 기록만(L-8 의 기준) | 바로 가능 |
| F-3 | JP S9-2, OC 13-2 | ForkJoin 병렬도 — `ops/60`. 코드: `parallelStream` · `.parallel()` · `CompletableFuture.supplyAsync/runAsync` · `commonPool` 사용 0건(grep, 테스트 밖). 비동기는 모두 자기 실행기(`SearchFilterFacets` · `AsyncMailConfig` · `StompFanoutConfig` 등) | 병렬도 1 · 사용처 0 이면 "공통 풀은 이 시스템의 병목이 아니다". 라이브러리 안의 사용은 확인 못 함 | 바로 가능 |
| F-4 | OC B-2 | 실습 ↔ 운영이 같은 결정을 하나 — 두 클러스터에서 `ops/60`(운영은 `ALLOW_PROD=1`) | GC · 힙 · 본 CPU 가 같으면 실습의 **비율**을 운영에 옮길 수 있다. 아키텍처(실습 amd64 · 운영 arm64)는 다르다 — JIT 코드가 달라 절대값은 옮기지 않는다 | 바로 가능 |
| F-5 | OC 3-1 · B-1 | 켜 둔 스위치 점검 — `raw/<서비스>.txt` 에서 출처가 `{command line}` 인 줄 | 이유를 댈 수 없는 스위치가 없어야 한다(지금 명시는 `MaxRAMPercentage` · `ErrorFile` · `-CreateCoredumpOnCrash`, oci 는 `UseSerialGC`) | 바로 가능 |
| F-6 | JP S5-1(지표로 맞춰 보기) — docs/91 §4-3 로드맵 ① | 지금 GC 종류 · 힙 · 평시 GC 부담 — `count by (service, gc) (jvm_gc_pause_seconds_count)` · `max by (service) (jvm_memory_max_bytes{area="heap"})` · `max by (service) (jvm_gc_overhead)` | `gc` 가 `Copy` · `MarkSweepCompact` 면 Serial — F-1 과 같아야 한다. 운영 값은 docs/91 §4-3 에 적는다 — 며칠의 평균 · 최대는 `PROM=http://localhost:9090 ./ops/61-gc-baseline.sh`(읽기만, 기본 7일) | 바로 가능 |

---

## 3. ② 부하 중 — `ops/53 ceiling` · `ops/58` · 지표

공통 준비(docs/83 §3 · docs/91 §4): `./ops/53-load-k6.sh smoke` → `limits load` → 측정 → `limits default`. 서버 쪽 열은 `PROM` 이 있어야 나온다(§1). 계단 · 판정 · GC 열은 docs/91 §4 · §4-3 그대로다.

```bash
./ops/53-load-k6.sh limits load
PROM=$PROM ./ops/53-load-k6.sh ceiling browse                    # 결과 load-results/ceiling-browse-<시각>/ceiling.md
PROM=$PROM CEILING_RATES=5,10,20,40 ./ops/53-load-k6.sh ceiling order
PROM=$PROM WHEN=rps:gateway-server:900 ./ops/58-cpu-profile.sh    # 다른 창 — 그 부하에 닿으면 catalog · 게이트웨이 표본
./ops/53-load-k6.sh limits default
```

| 행 | 책 시나리오 | 무엇을 · 어떻게(이 시스템) | 판정 | 상태 |
|---|---|---|---|---|
| L-1 | OC 1-1, JP S2-3 | **팔꿈치 · 평균과 꼬리** — `ceiling browse` 의 계단 표(요청/초 · p99 · 5xx)와 서비스별 GC 정지 최대 | p99 가 꺾이는 계단 = 천장(docs/91 §4). 꺾인 계단의 p99 와 그 계단의 GC 정지 최대가 같은 자릿수면 꼬리는 GC 몫(Serial 정지가 그대로 지연에 더해진다) | 바로 가능 |
| L-2 | OC 7-3 · 10-3(창 주의) — docs/91 로드맵 ② | **CPU 냐 GC 냐 호스트냐** — ceiling.md 의 CPU · GC 부담 · GC 뒤 힙 열 + 같은 계단에 노드 안 `vmstat 5` | CPU ≥ 0.8 이고 GC 부담 < 0.05 → 요청당 일(L-3). GC 부담 ≥ `CEILING_GC_OVERHEAD`(0.10) → GC(X-2 · X-4). GC 뒤 힙 ≥ 90% → 힙 부족(X-4). `vmstat` 의 `st`(steal)가 크면 호스트 코어가 모자란 것 — 그 계단의 결과는 서버 천장이 아니다. `sy` 가 높으면 GC 가 아니다(GC 는 유저 공간). GC 부담은 5분 창이라 경계 계단은 `CEILING_HOLD=5m` | 바로 가능 |
| L-3 | JP S3-3, OC 12-1 | **어디에 CPU 를 쓰나** — `ops/58`(async-profiler `itimer` — 세이프포인트 편향이 적은 쪽). 묶음 · flat · inclusive | docs/83 의 마지막 프로파일(catalog: JSON 17.6% · Tomcat 17.5% · Spring 16.2% · TLS 13.1%)과 같은 단계에서 견준다 — 묶음 순위가 바뀌었으면 그것이 결과. 도구끼리의 비교(JP S3-3)는 하지 않는다: 같은 도구로 전후만 본다 | 바로 가능 |
| L-4 | OC 1-2, JP S10-3(할당 쪽) | **할당은 어디서** — ceiling 의 파드당 할당 MB/s 열 + `PROM=$PROM EVENT=alloc ./ops/58-cpu-profile.sh catalog-service gateway-server` | 할당 MB/s 가 높은 서비스의 alloc 표본 상위가 JSON · 캐시 값 풀기면 docs/83 의 CPU 프로파일과 같은 곳. ⚠️ `EVENT` 는 async-profiler 이벤트 이름을 그대로 넘긴다(검사는 영소문자만) — `alloc` 으로 돌려 본 적은 없고 묶음 표는 CPU 기준으로 만든 것이라 **먼저 한 번 돌려 표가 나오는지 확인** | 바로 가능(확인 필요) |
| L-5 | JP S3-2 | **락 · 모니터 대기** — JFR 대신 `WHEN=now EVENT=lock ./ops/58-cpu-profile.sh <서비스>`(`jcmd` 가 없어 JFR 을 실행 중에 켤 수 없다) | 상위 대기가 Hikari 풀 · 로그 appender · 우리 코드의 `synchronized`(테스트 밖 15줄, grep) 중 어디인지. ⚠️ L-4 와 같이 `lock` 이벤트로 돌려 본 적 없음 | 바로 가능(확인 필요) |
| L-6 | JP S10-1 | **워커 수 = 동시에 블로킹된 요청 수** — `tomcat_threads_busy_threads` ÷ `tomcat_threads_config_max_threads`(기본 200, oci 50) · `hikaricp_connections_pending` · `http_server_requests_active_seconds_gcount`(docs/83 §4) | 풀(파드당 5, catalog 은 데이터소스 둘)이 먼저 차고 스레드는 남으면 막힌 곳은 DB 커넥션(→ X-8). 둘 다 차면 스레드 포화. 게이트웨이(WebFlux)에는 Tomcat 지표가 없다 | 바로 가능 |
| L-7 | JP S10-2 | **서비스 간 HTTP 연결 재사용** — Feign(JDK `HttpURLConnection`)의 쉬는 연결 64(`HttpKeepAlive`) · 응답 끝까지 읽기(`FeignResponseBody`). `ceiling order` 중 `WHEN=now ./ops/58-cpu-profile.sh cart-service order-service` 의 TLS 묶음 | docs/83 2026-10-18: 고치기 전 cart CPU 의 23% 가 새 TLS 핸드셰이크, 고친 뒤 50 호출에 연결 1. TLS 묶음이 다시 커지면 연결이 버려지고 있다 | 바로 가능 |
| L-8 | OC 6-3, JP S4-1(일부) | **JIT · 코드 캐시** — `jvm_memory_used_bytes{area="nonheap", id=~"CodeHeap.*"}` · docs/84 §4 의 C2 CPU 비율 반복문(`kill -3` 덤프의 `C2 CompilerThread0` cpu/elapsed) | 코드 캐시 사용이 F-2 의 크기에 닿지 않아야 한다. C2 비율은 정상 0.2 ~ 0.5% — 수십 % 면 컴파일 정지(2026-10-20 user-service 의 10시간, docs/83 §2.8). 1 코어 파드에서 컴파일은 요청과 같은 코어를 쓴다 | 바로 가능 |
| L-9 | JP S8-1 · S8-2, OC 8-2(관찰) | **힙 밖 메모리 · 한도까지의 여유** — `kubectl -n ecommerce top pods` 의 메모리 vs `sum by (pod) (jvm_memory_committed_bytes)` · `jvm_buffer_memory_used_bytes{id="direct"}` | (컨테이너 메모리 − JVM committed)가 스레드 스택 · 메타스페이스 밖 네이티브 몫. 한도 768Mi 에서 남는 몫이 줄어드는 서비스가 X-4 의 대상. NMT 는 `jcmd` 가 없어 쓸 수 없다. 게이트웨이(Netty)의 직접 메모리가 JDK 버퍼 지표에 다 잡히는지는 확인 못 함 | 바로 가능 |
| L-10 | JP S7-1 | **누수 추세** — 오래 돌리기(`mixed` 8시간, docs/83)에서 `jvm_memory_usage_after_gc{area="heap",pool="long-lived"}` 의 기울기 · 경보 `JvmHeapAfterGcHigh` | GC 뒤 힙이 시간에 따라 계속 오르면 누수 의심. 히스토그램 두 장의 차이(JP S7-1 의 방법)는 `jmap` · `jcmd` 가 없어 못 한다 — 의심되면 X-4 처럼 새 도구 | 바로 가능 |
| L-11 | OC 14-1 | **리밸런스 = 분산 STW** — `order` 고정 부하(`STAGES`) 중 컨슈머 서비스 하나를 `kubectl -n ecommerce rollout restart deploy/notification-service`, `max by (service, topic) (kafka_consumer_fetch_manager_records_lag_max)` | 지금 할당 전략은 `RebalanceSettings` 의 1단계(`kafka.rebalance.protocol` 기본 `eager` — yml 에 설정 없음, `[cooperative-sticky, range]` 를 알지만 그룹은 eager): 재시작 동안 그 그룹의 모든 파티션 지연이 함께 오르면 eager 대로. 2단계(cooperative)와의 비교는 설정을 바꿔야 해 새 도구(§6) | 바로 가능 |
| L-12 | OC 4-2 | **할당 버스트 · 조기 승격** — `spike`(평소 → 20초 만에 최고) 동안 `rate(jvm_gc_memory_promoted_bytes_total[1m])` · `jvm_gc_pause_seconds_count{action="end of major GC"}` | 급증 직후 승격 바이트와 풀 GC 수가 함께 튀면 조기 승격 — 젊은 세대가 384M 힙의 일부라 Serial 에서 그대로 정지. ⚠️ 승격 지표는 Micrometer `JvmGcMetrics` 가 내는 것으로 알지만 이 저장소의 규칙 · 대시보드는 읽지 않는다 — 노출되는지 먼저 확인 | 바로 가능(확인 필요) |

---

## 4. ③ 비교 실험 — 변수 하나만

### 4-1. 공통 규칙

- **부하**: 천장(§5 의 L-1)의 80% 고정 — `RATE=<r> STAGES="1m:<r>,10m:<r>,30s:0" ./ops/53-load-k6.sh browse`(RATE 는 가장 높은 단계와 같게 — docs/83 §3). 데움은 `smoke` 와 1분 단계.
- **반복**: 기준 · 대상을 **번갈아** 5회 이상(JP S2-1 · OC 2-1). 한쪽을 몰아서 재면 호스트 상태가 바뀔 때 한쪽만 손해를 본다.
- **판정**: 미리 정한다 — p99 · 파드 CPU 당 처리량(요청/초 ÷ 쓴 코어) · GC 부담 · GC 정지 최대. Welch t-검정 p < 0.1 이고 차이가 10% 이상이어야 "다르다". 아니면 "결론 없음"(같다가 아니다). 계산은 표준 라이브러리 python 몇 줄(JP S2-1 의 것)이면 되지만 저장소에 없다 → 새 도구(§6).
- **측정용 예외**: 설정을 바꾸는 것은 `ops/53` 의 모드(`limits` · `bulkhead` · `pool` · `replicas` · `jvm`)만 — 실습 클러스터 판정 · 되돌리기 · 배포 전 점검(`ops/28 check_load_overrides`)이 붙어 있다. **`JAVA_OPTS` · `JVM_MAX_RAM_PERCENTAGE` · CPU 한도를 손으로 `kubectl set env` 하지 않는다** — `ops/53 jvm`(2026-11-17)으로만 바꾼다: 원래 값(JAVA_OPTS · 힙 비율 · CPU 한도)을 Deployment 주석 `ecommerce.io/jvm-measure` 에 적고 한 번의 롤아웃으로 바꾸며, `jvm default` 가 그 값으로 되돌린다. 다시 `load` 하면 원래 값 위에 새로(겹쳐 쌓지 않는다). 남아 있으면 `ops/28` 이 배포 전에 알린다(설정은 `ops/28` 로만, 측정용 예외는 `ops/53` 의 모드로만). 바꾼 뒤 JVM 이 정말 그렇게 골랐는지는 `ops/60-jvm-facts.sh <서비스>`.

### 4-2. 바로 가능한 것

| 행 | 책 시나리오 | 대상 | 바꿀 변수 | 명령 | 판정(방향 · 비율) |
|---|---|---|---|---|---|
| X-6 | OC 9-1 · 6-1, JP S4-1 | catalog · gateway | 파드가 데워졌나(새 파드 vs 오래된 파드) | 고정 부하 중 `kubectl -n ecommerce rollout restart deploy/catalog-service` → 파드별 `histogram_quantile(0.99, sum by (pod, le) (rate(http_server_requests_seconds_bucket{service="catalog-service"}[1m])))` · 게이트웨이 5xx | 새 파드 p99 ÷ 데워진 파드 p99 를 1 · 3 · 5분에. 1.2 아래로 내려오는 시간이 "데움 시간". readiness 는 health 만 본다(게이트웨이의 `RateLimiterWarmup` 밖에 데우기 없음) — 그 시간 동안의 5xx 가 크면 readiness 전 데우기를 판단할 근거 |
| X-7 | JP S9-1(암달) | catalog · gateway | 레플리카 N | `./ops/53-load-k6.sh replicas load <N> catalog-service gateway-server` → `ceiling browse` → `replicas default` | 배수 k = N/N₀ 일 때 천장 비 S. 직렬 비율 F ≈ (k/S − 1)/(k − 1). docs/83에서는 catalog 3 → 4 에 +13% — 호스트 코어를 나눌 뿐이었다. 에이전트가 둘인 지금은 L-2 의 `st` 를 같이 적는다 |
| X-8 | JP S10-1 의 연장 | catalog | DB 풀 5 → 10 | `./ops/53-load-k6.sh pool load 10` → `ceiling browse` → `pool default`(DB 연결 예산은 스크립트가 먼저 센다) | `hikaricp_connections_pending` 이 0 으로 가고 천장이 오르면 풀이 병목. CPU 가 먼저 차면(2026-10-18 처럼) 풀은 아니다 |
| X-10 | OC B-3 | catalog | 데이터 모양 · 유입 모양 | `SKEW=0.5` · `LONG_NAMES=1` 로 `ops/44` 다시 넣기(docs/83 §2.5) / `spike` | 같은 상품 수의 기본 모양 회차와 견준다. 먼저 꺾이는 곳(개수 세기 · 필터 메뉴 · 깊은 쪽 · 응답 크기)이 바뀌는지 |
| X-2 | JP S5-2, OC 5-1 — docs/91 로드맵 ③ | gateway · catalog | 1 코어에서 GC: Serial(지금) · Parallel · G1 | `./ops/53-load-k6.sh jvm load gateway-server catalog-service gc=parallel`(다음 회차 `gc=g1`, 기준 `gc=serial`) → §4-1 고정 부하 → 끝나면 `jvm default` | 책: 1 코어 · CPU 를 다 쓰는 일은 Serial 이 가장 빠르고 G1 은 백그라운드 스레드가 계산을 빼앗는다, 응답형(CPU 50%)은 G1 의 p99 가 낮았다. 여기서는 80% 부하라 처리량은 Serial ≥ 나머지, p99 는 결론 미정 — 그것을 잰다. 힙은 고정(같은 `MaxRAMPercentage`) |
| X-3 | JP S6-3 · S6-2, OC 5-2 | gateway · catalog | CPU 한도 1 → 2 코어(G1 이 된다), 그리고 2 코어에서 ZGC · Shenandoah | `jvm load gateway-server catalog-service cpu=2`(JVM 이 스스로 G1) · `cpu=2 gc=z` · `cpu=2 gc=shenandoah`, 비교 대상 "1 코어 둘" 은 `replicas load 2`. 한도만 바꾸므로 요청 예산은 그대로 — 노드의 실제 CPU 는 `kubectl top nodes`. G1 거대 객체는 `gclog=1` 의 로그에서 | 질문은 "1 코어 파드 둘 vs 2 코어 파드 하나" — 같은 총 코어에서 천장 · p99 · 정지 최대. G1 이면 `-Xlog:gc+humongous` 로 거대 객체(리전 1MB 면 512KB 이상) · IHOP 동시 모드 실패를 함께 본다 |
| X-4 | OC 8-2, JP S7-2 | catalog(1Gi) · 768Mi 서비스 하나 | 힙 비율 50 · 60 · 70% | `jvm load catalog-service heap=60` · `heap=70`(65 이상이면 스크립트가 경고) — 메모리 한도는 그대로 | GC 부담 · GC 뒤 힙이 줄고 `OOMKilled`(`kubectl get pods` 의 lastState)가 0 이면 올릴 근거. 이미지 주석은 "65% 이상이면 768Mi 서비스는 컨테이너 한도에 먼저 닿는다" — 측정은 없다, 이것으로 확인. 데이터는 100만(2026-10-19 에 25% 로 catalog 가 힙 부족을 되풀이한 조건, docs/83 §5). 힙 OOM 은 그 스레드만 끝내고 JVM 은 산다(JP S7-2) — 지금은 `ExitOnOutOfMemoryError` 가 없어 liveness 가 죽였다 |
| X-5 | JP S5-3, OC 10-3 · 5-3 | gateway(GC 부담이 튀던 파드, docs/83) | GC 로그 켜기 | `jvm load gateway-server gclog=1` — `-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:…`(한 파일, 3개 × 10MB 회전) → `kubectl -n ecommerce cp <파드>:/var/log/jvm/gc.log ./gc.log`(emptyDir — 파드를 지우기 전에) | 지표(5분 창 · 최대)와 로그의 정지 사건을 같은 시각에 놓아, 창이 숨긴 몰림(분당 1건 vs 마지막 0.1초에 60건)이 있는지. 세이프포인트 도착 시간이 GC 정지보다 길면 GC 가 아니라 늦게 멈추는 스레드 |
| X-15 | (책 밖 — docs/95 §5-2 ① · docs/91 §4-1-1) | gateway | 격벽 동시 25 → 50(대기 0 그대로) | `./ops/53-load-k6.sh bulkhead load 50` → `ceiling browse` → `bulkhead default`, 25 와 번갈아 — 순서는 §4-2-2 | 25 의 천장 계단 · 5xx(격벽 가득 참)가 50 에서 사라지고 천장이 오르면 격벽이 첫 한계. 대신 catalog CPU · 커넥션 대기 · p99 가 오르면 다음 한계가 그것. 10-18 실습에서는 100 이 25 보다 나빴다(catalog CPU 포화 — docs/83 §5) |

### 4-2-1. X-2 · X-3 의 첫 실행 계획 — order 천장의 GC 정지(2026-11-25 정함)

**출발점**([docs/91 §4-1-1](91-slo-and-capacity.ko.md) order, `b07e60e792bd` · 메모리 2666): 계단 50(❌ p99 1,146ms)에서 catalog 의 GC 부담은 **0.8%**(문턱 10%)인데 정지 최대가 **373ms**(Serial 전체 GC — order 369 · cart 299ms), 막힌 곳은 CPU 77% · 커넥션 대기 92. 가설: GC 를 바꿔도 **처리량(천장)은 거의 그대로**(GC 가 CPU 를 거의 먹지 않는다), **p99 는 줄 수 있다**(수백 ms 정지가 꼬리에 그대로 더해진다 — 계단 50 은 SLO 1초를 조금 넘었다).

| 항목 | 값 |
|---|---|
| 부하 | order **초당 45 고정**(통과 40 · 실패 50 사이) · 데모 계정 200 — `USERS=200 RATE=45 STAGES=30s:45,5m:45,10s:0 ./ops/53-load-k6.sh order` |
| 유지 | **5분** — `jvm_gc_overhead` 가 5분 창이라 3분이면 앞 구간이 섞인다(docs/91 §4-3) |
| 바꾸는 것 | **catalog 만**(막힌 곳) — order · cart 는 그대로 |
| 조건 | 이미지 `b07e60e792bd` · 파드 3 고정 · 메모리 2666 · 언더볼트 Auto · 회차마다 `KEEP_FACETS=1 ops/44 flush-cache` → catalog 데움 6분 → 데움 부하 |
| 바꾸기 · 되돌리기 | `./ops/53-load-k6.sh jvm load catalog-service gc=… gclog=1` → 측정 → `jvm default catalog-service`(Deployment 주석으로 원래 값) |

회차 — A-B-A 로 흔들림을 본다:

| 순서 | catalog | 질문 |
|---:|---|---|
| 1 | Serial(지금 · 기준) — `gclog=1` 만 | 기준값 |
| 2 | `gc=parallel`(1 코어) | 1 코어에서는 Serial 과 거의 같을 것 — 확인 |
| 3 | `gc=g1`(1 코어) | 백그라운드 스레드가 CPU 를 빼앗아 처리량이 줄고 정지가 짧아지나 |
| 4 | `cpu=2`(JVM 이 스스로 G1, 파드 3) — X-3 | 코어를 더 주면 p99 · CPU 대기가 얼마나 — 노드 코어 여유는 `kubectl top nodes` |
| 5 | Serial 다시 | 1 과 같으면 그 사이의 차이를 믿는다 |

보는 것: order_create p99 · p99.9 · 5xx · 요청/초, catalog 의 CPU · 커넥션 대기 · GC 부담 · 정지 최대 · 할당 MB/s · GC 뒤 힙, GC 로그(`kubectl -n ecommerce cp <파드>:/var/log/jvm/gc.log` — 파드를 지우기 전에)의 유지 5분 동안 전체 GC 횟수 · 정지 분포(지표의 최대 하나가 숨기는 몰림, X-5).

판정:
- G1(1 코어)의 p99 가 Serial 보다 흔들림(1 vs 5) 이상으로 낮고 처리량 손실 ≤ 5% → 1 코어 파드에 `-XX:+UseG1GC` 명시를 검토(매니페스트 · `k8s-overlays/oci` 의 `-XX:+UseSerialGC` 도).
- 차이가 흔들림보다 작다 → GC 는 원인이 아니다 — catalog 의 요청당 일(상품 연관 N+1 · JSON 직렬화)을 줄이는 쪽이 다음.
- `cpu=2` 의 이득이 크다 → 파드당 코어의 크기 산정 문제로 [docs/89](89-scale-out-migration-plan.ko.md) 단계 2 에 넘긴다.

시간: 회차마다 약 20분(설정 바꾸기 · 파드 재시작 ~3분 + catalog 데움 6분 + 데움 부하 + 측정 5분) × 5 = 약 1시간 40분. 먼저 할 것: order 천장 두 회차(docs/91 §4-1-1 의 ①' · ②)를 마치고 그 사이 하드웨어 리셋(MCE)이 다시 나지 않는지 본다. 결과는 §5-3 의 X-2 · X-3 행과 docs/91 §4-3.

### 4-2-2. X-15 실행 순서 — 데스크톱 한 대에서(2026-11-27)

어디서 무엇을 돌리나: **격벽 · 설정 바꾸기(`ops/53 bulkhead` · `jvm` · `pool` · `replicas`)는 실습 호스트의 저장소**(`~/Documents/ecommerce-msa`) — 호스트의 기본 kubectl 이 실습 서버(`10.30.164.112:6443`)를 가리킨다(`loadgen` 에는 kubectl 이 없다). **천장(`ceiling`)은 `loadgen`**. 스크립트는 운영 클러스터면 거절한다(`APP_PUBLIC_URL` 판정).

```bash
# 0-0) 실습 호스트 — CI 러너 VM 을 끈다(실습 VM 과 같은 호스트 CPU — 2026-11-28 gateway H0 · H2 의 계단 200 이 CI 실행과 겹쳐 부풀었다).
# 0) 운영 원격 노드를 내린다(docs/95 §7-1) — 운영 서버 노드에서 drain, 원격 노드에서 정지
kubectl drain webdev-system --ignore-daemonsets --delete-emptydir-data      # 운영 노드
sudo systemctl stop k3s-agent                                               # 실습 호스트
#    GNOME 의 '연결이 끊어졌습니다' 팝업은 flannel-wg 가 사라진 것 — 집 랜(enp6s0)은 그대로다(2026-11-27 journal 로 확인).
#    팝업을 없애려면 /etc/NetworkManager/conf.d/k3s.conf 에 [keyfile] unmanaged-devices=interface-name:flannel*;interface-name:cni0;interface-name:veth*

# 1) 실습 호스트 — 지금 값
./ops/53-load-k6.sh bulkhead status                       # 기본값(동시 25)

# 2) loadgen — 기준 B25. 시작 직전에 홈을 한 번(0.x 초인지) — 쉬던 뒤의 첫 홈이 10초를 넘겨 setup 이 504 로 멈춘 적이 두 번(2026-11-27)
curl -sk -o /dev/null -w '%{http_code} %{time_total}s\n' -m 30 https://shop.lab/catalog-service/api/content/home
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse

# 3) 실습 호스트 — 50 으로(게이트웨이 파드가 다시 뜬다) · 확인
./ops/53-load-k6.sh bulkhead load 50
./ops/53-load-k6.sh bulkhead status                       # 격벽 동시 50
#    롤아웃 끝 + 2 ~ 3분 데운 뒤

# 4) loadgen — B50(시작 직전 홈 한 번, 2) 와 같다)

# 5) 실습 호스트 — 반드시 되돌린다
./ops/53-load-k6.sh bulkhead default
./ops/53-load-k6.sh bulkhead status                       # 기본값(동시 25)

# 6) (선택) loadgen — B25 다시: 25 끼리의 흔들림 폭
```

- **캐시는 지우지 않는다** — 세 회차가 같은 데워진 상태여야 한다(격벽을 바꿔도 Redis 의 catalog 캐시는 남는다). 처음 한 번만 지우면 그 회차만 차가운 캐시로 시작하고, 필터 메뉴 다시 계산이 DB 에 부하를 섞는다. (order 는 다르다 — 계정 상태가 결과를 바꿔 회차마다 새 `ID_OFFSET` 범위, docs/91 §4-1-1.)
- **필터 메뉴 미리 채우기와 겹치지 않게** — catalog 파드마다 기동 5분 뒤 · 1시간마다(`FacetWarmer`). 시각은 `kubectl -n ecommerce logs -l app=catalog-service --since=3h --tail=-1 --prefix | grep '미리 채우기'` — 한 회차(약 20분)가 그 분을 피하게 시작한다(2026-11-27 은 매시 26 · 32분, 매번 `0초`).
- **판정의 함정** — ceiling 의 '격벽 남은 자리' 후보는 Prometheus 15초 긁기의 최솟값이라 2초 안팎의 순간 가득 참을 놓친다(B25: 최솟값 8/25 인데 게이트웨이 로그에는 `Bulkhead 'catalogServiceCircuitBreaker' is full` 239건). 5xx 의 원인은 `kubectl -n ecommerce logs -l app=gateway-server --since=20m --tail=-1 | grep 'Fallback triggered' | sed -E 's/.*Exception: ([A-Za-z.]+).*/\1/' | sort | uniq -c`.
- 이 행은 §4-1 의 '고정 부하 · 5회 번갈아' 가 아니라 **천장 비교**다 — 회차가 적어 결론이 아니라 방향만. 방향이 나오면 고정 부하(B25 천장의 80%)로 번갈아 다시.

### 4-2-3. X-2 실행 순서 — browse 판, catalog 만(2026-11-28)

§4-2-1 의 order 판보다 먼저 browse 천장으로 방향을 봤다. 어디서 무엇을 돌리나는 §4-2-2 와 같다(설정은 실습 호스트 · 천장은 `loadgen` · 운영 원격 노드는 내린 채). 결과는 §5-3-1.

```bash
# 0-0) 실습 호스트 — CI 러너 VM 을 끈다(실습 VM 과 같은 호스트 CPU — 2026-11-28 gateway H0 · H2 의 계단 200 이 CI 실행과 겹쳐 부풀었다).
# 회차 하나 — G0 Serial(gclog=1 만) · G1 gc=parallel · G2 gc=g1 · G3 Serial 다시(A-B-A)
./ops/53-load-k6.sh jvm load catalog-service gc=<parallel|g1> gclog=1     # Serial 은 gc= 없이 gclog=1 만(1 코어라 JVM 이 Serial)
kubectl -n ecommerce get pods -l app=catalog-service -o wide              # 해시가 바뀌었나 · 어느 노드
./ops/60-jvm-facts.sh catalog-service                                      # GC 열
#    jvm load 뒤 10분 기다린다(기동 5분 뒤 필터 메뉴 미리 채우기 · JIT) — 회차마다 같게
curl -sk -o /dev/null -w '%{http_code} %{time_total}s\n' -m 30 https://shop.lab/catalog-service/api/content/home   # loadgen
PROM=http://<obs-vm>:9090 ./ops/53-load-k6.sh ceiling browse                                                       # loadgen
#    끝나면 곧바로 — 다음 jvm load 전에 GC 로그를 받는다(파드가 바뀌면 사라진다)
mkdir -p gc-x2/<회차> && for p in $(kubectl -n ecommerce get pods -l app=catalog-service -o name); do
  kubectl -n ecommerce cp ${p#pod/}:/var/log/jvm/gc.log gc-x2/<회차>/${p#pod/}.log; done
grep -m1 -o 'Using [A-Za-z0-9 ]*' gc-x2/<회차>/*.log                         # 그 회차의 GC 인지
# 마지막에 반드시
./ops/53-load-k6.sh jvm default catalog-service
```

- **함정 넷(2026-11-28 에 실제로 밟았다)**: ① `jvm load` 를 빠뜨리고 `rollout status` 만 보면 바로 "successfully rolled out" 이다 — 파드 해시가 그대로인지로 안다. ② GC 로그를 다음 `jvm load` 뒤에 받으면 이미 새 파드의 로그다(Parallel 회차의 로그를 그렇게 잃었다 — 받은 파일의 `Using G1` 로 드러남). ③ 대기를 회차마다 같게(G1 만 5분이었다). ④ 게이트웨이 컨테이너 로그는 계단 400 의 폴백 줄 수만 건에 회전되어, 다음 회차가 끝나면 앞 회차의 줄이 없다 — 5xx 의 원인은 Prometheus 로: 게이트웨이 `increase(spring_cloud_gateway_requests_seconds_count{routeId=~"catalog.*",status="SERVICE_UNAVAILABLE"}[30s])` 와 서비스 · 파드별 `increase(jvm_gc_pause_seconds_count{action=~".*major.*"}[30s])` 를 15초 간격으로 나란히 놓는다.
- 계단별 시각은 `loadgen` 의 `load-results/ceiling-*/steps.txt`(계단 · 시작 · 끝 epoch) — 유지 구간은 시작 + 30초부터 3분.
- **gateway 판**(§5-3-2): 같은 순서에서 `catalog-service` 를 `gateway-server` 로 — 기준(Serial)도 **새로 띄운 파드**로 다시 잰다(오래 뜬 파드는 힙이 이미 커져 있다), `xms=1`(첫 힙 = 최대) · 둘 다 바꿀 때는 `jvm load gateway-server catalog-service gc=g1 gclog=1`. 503 원인은 `kubectl -n ecommerce logs <gateway 파드> --since=40m | grep 'Fallback triggered'` 의 초 단위(계단 400 까지 가지 않은 회차는 로그가 남아 있다).
- 이 행도 X-15 처럼 **천장 비교**다(회차 4) — 판정은 계단 200 의 p99 · 5xx · 정지 분포로 하고, 천장 계단은 5xx 경계(0.1%) 근처에서 뒤집히므로 쓰지 않는다(2026-11-27 B25 는 0.119% 로 100, 같은 이미지의 G0 은 0.030% 로 200).

### 4-3. 새 도구가 필요한 것

| 행 | 책 시나리오 | 대상 | 바꿀 변수 | 지금 없는 것 | 판정(방향 · 비율) |
|---|---|---|---|---|---|
| X-1 | JP S2-1, OC 2-1 | 모든 비교 | — (판정 방법) | 회차 묶음 비교 — `ops/53 report` 가 회차 여럿의 p99 · 처리량을 모아 Welch p 를 내는 것 | §4-1 의 규칙 |
| X-9 | OC 6-2 · 8-3 | 모든 서비스 | 기동: CDS/AppCDS · 기본 이미지 | 이미지를 바꿔 빌드(`ops/Dockerfile.runtime` 한 줄 — B-98) | 기준선은 지금도 읽힌다: `application_ready_time_seconds`(서비스별). startupProbe 예산 5분 · HPA 의 늦음(docs/83 spike)과 견줘 기동이 줄어드는 비율 |
| X-11 | OC 2-3 | browse · order | 응답 범주별 지연 | k6 요약을 상태 코드별로 — 지금은 엔드포인트(`name`)별뿐이라 격벽의 빠른 503 이 전체 p99 를 끌어내린다 | 2xx 만의 p99 와 전체 p99 를 나란히. 천장 판정은 5xx ≤ 0.1% 로 끊으니 천장 계단에서는 차이가 작아야 한다 |
| X-12 | JP S10-3 | user-service · coupon | `ObjectMapper` 를 요청마다 만들기 vs 하나 | 로그인 · 토큰 갱신 k6 시나리오(로그인은 IP 당 초당 1 — `CLIENT_IPS` 로 나눈다) | 코드 사실(grep): `AuthLoginFilter`(로그인 성공 · 실패 응답마다) · `RefreshTokenController` · `JwtAuthEntryPoint`(401 마다) · `RedisOAuth2AuthorizationRequestRepository` · `CouponService`(이메일로 발급) 가 호출마다 `new ObjectMapper()`. 바꿀지는 이 측정 뒤 — `ops/58` 에서 그 경로의 Jackson 초기화 몫이 보이면 |
| X-13 | JP S11-1 | catalog | JDBC 배치(`hibernate.jdbc.batch_size` — 설정 없음, grep) | 앱 경로의 일괄 쓰기 측정(상품 일괄 등록 `ProductImportService`) — `ops/44` 는 생성기로 넣어 앱 경로가 아니다 | 같은 건수에서 배치 유무 · 커밋 경계를 나눠 시간 비. 책: 이득의 대부분은 호출 수를 줄인 것, 커밋 수의 차이는 잡음 |
| X-14 | OC 13-1 · 3-2, JP S6-3(세대형 ZGC) — docs/91 로드맵 ④ | 전체(가상 스레드는 order 경로 — catalog · order · cart) | JDK 21 · 가상 스레드 | ✅ **2026-11-29 가상 스레드 B ↔ C 끝**(같은 이미지 `7949625816d0` · order 경로 · B C B C 와 B C C B 두 벌) — 차이 없음(계단 20 의 p99 평균 B 904 · C 909ms, 커넥션 대기 0 · pinning 0줄) → **기본 끔 유지**(docs/75 §5-4). JDK 17 ↔ 21 은 docs/75 §6(퇴행 없음). 남은 것: 세대형 ZGC(2 코어). 예전 기록: 🔄 **2026-11-28: jdk21-build 는 동결** — improve 에 JDK 21 을 새로 넣은 뒤 **같은 코드로** JDK 17 대 21(그 브랜치 이미지와 견주면 JDK 차이와 브랜치 간 코드 차이가 섞인다). 예전 계획: jdk21-build 브랜치 이미지를 손으로(`ops/19`, CI 는 기본 브랜치만 발행) — 2026-11-19 그 브랜치에서 가상 스레드를 켰다(`VIRTUAL_THREADS_ENABLED`, pinning 넷 수정, 그 브랜치 docs/75 §5). 비교는 세 갈래: 이 브랜치 이미지(JDK 17) / JDK 21 `jvm load … vt=0` / `vt=1 pinning=1` | A ↔ B 는 JDK 판, B ↔ C 는 가상 스레드. 볼 것: 천장 · p99 · CPU 당 처리량 · Hikari 대기(Tomcat 200 상한이 사라지면 늘 수 있다) · GC 뒤 힙 · 로그의 `monitors:`(pinning). 세대형 ZGC(2 코어 이상), `ops/58` 의 동적 부착 경고(JEP 451) |

### 4-4. 해당 없음 — 이유

| 행 | 책 시나리오 | 이유 |
|---|---|---|
| N-1 | JP S2-2 · S4-2 · S4-3, OC A-1 · A-2 · A-3 | 마이크로벤치마크 · JIT 내부(죽은 코드 · 역최적화 · 인라이닝 · 루프 카운터). 이 저장소에 JMH 가 없고 결정이 그 단위에서 나오지 않는다. 서비스에서는 데움(X-6)과 JIT 의 결과(L-8)만 본다 |
| N-2 | JP S6-1 | `GCTimeRatio` · 정지 목표 — Serial 은 이 목표를 쓰지 않는다. X-2 에 Parallel 을 넣을 때 `raw/` 의 값만 적는다 |
| N-3 | JP S7-3 | 압축 oop 32GB 경계 — 최대 힙이 384 ~ 512M |
| N-4 | JP S8-3 | `Inflater.end()` 누락 — 코드에 `Inflater` · `Deflater` · GZIP 스트림 직접 사용 없음(grep, 테스트 밖) |
| N-5 | JP S9-3 | `ThreadPoolExecutor` 큐 규칙 — 코드로 끝나는 구조적 사실(docs/19 §0). 예: 메일 실행기(`AsyncMailConfig`)는 core 2 · max 5 · 큐 100 이라 셋째 스레드는 큐 100 이 찬 뒤에야 생기고 그 뒤는 `CallerRunsPolicy`. 필터 메뉴 실행기는 고정 크기 · 큐 64 · `AbortPolicy` |
| N-6 | JP S11-2 · S11-3 | fetch size · L2 캐시 — `setFetchSize` · `defaultRowFetchSize` 설정 없음(PgJDBC 기본), 스트리밍 읽기(`Stream<…>` 반환 저장소) 없음, Hibernate 2차 캐시 안 씀(캐시는 Redis · 파드 메모리 — docs/83) |
| N-7 | OC 7-1 · 7-2(JP S9-1 의 거짓 공유 절반) | 캐시 라인 · 거짓 공유 — 하드웨어 미시 실험. 요청 경로에 스레드끼리 뜨겁게 갱신하는 변수가 없다(`AtomicLong` 등은 계수기 · 깃발 몇 곳) |
| N-8 | OC 4-3 · 15-1 · 15-2 · 15-3 | JDK 25 기능(컴팩트 헤더 · AOT 캐시 · FFM · ScopedValue) — 이미지는 JDK 17 |
| N-9 | OC 2-2 · 10-1 · 10-2 · 11-2 | 이미 반영된 측정 방법: 도착률(열린 모델) + 버린 반복 1% 판정(docs/83 §2 · docs/91 §4), 히스토그램 버킷으로 SLO(백분위를 평균 내지 않는다 — docs/91 §2), 꼬리 샘플링 · `TRACING_SAMPLING_PROBABILITY=1.0`(B-72 · B-102), 게이트웨이 타이머의 path 태그 끔 · 히스토그램 끔(docs/91 §2-7) |
| N-10 | OC 3-3 | 배포판 간 차이 — JRE 이미지는 판 + 다이제스트 하나로 고정(B-98) |
| N-11 | OC 11-1 · 12-2 · 12-3 | 자바 에이전트 없음(Micrometer Tracing + OTLP — 계측 비용은 `ops/58` 의 '관측' 묶음으로 본다), JFR 상시 기록 없음, 힙 덤프 · 히스토그램은 `jcmd` · `jmap` 이 없고 힙에 개인정보가 있어 운영 금지(이미지가 코어 덤프도 끈다) |
| N-12 | OC 13-3 · 14-2 · 14-3 | 요청 경로에 CAS 재시도 루프 없음, id 는 TSID 를 파드 안에서 만든다(DB 왕복 없음 — 10개 모듈), 하류 장애의 전파는 게임데이 런북(game-day 브랜치)의 범위 |

### 4-5. 색인 — 책 시나리오 → 이 문서의 행

| JP 장 | 시나리오 → 행 |
|---|---|
| 2 성능 테스트 | S2-1 → X-1 · S2-2 → N-1 · S2-3 → L-1 |
| 3 도구 | S3-1 → F-1 · F-2 · S3-2 → L-5 · S3-3 → L-3 |
| 4 JIT | S4-1 → X-6(· L-8) · S4-2 → N-1 · S4-3 → N-1 |
| 5 GC 입문 | S5-1 → F-1 · F-6 · S5-2 → X-2 · S5-3 → X-5 |
| 6 GC 알고리즘 | S6-1 → N-2 · S6-2 → X-3 · S6-3 → X-3(· X-14) |
| 7 힙 | S7-1 → L-10 · S7-2 → X-4 · S7-3 → N-3 |
| 8 네이티브 메모리 | S8-1 → L-9 · S8-2 → L-9 · S8-3 → N-4 |
| 9 스레드 | S9-1 → X-7(거짓 공유는 N-7) · S9-2 → F-3 · S9-3 → N-5 |
| 10 서버 | S10-1 → L-6(· X-8) · S10-2 → L-7 · S10-3 → X-12(· L-4) |
| 11 DB | S11-1 → X-13 · S11-2 → N-6 · S11-3 → N-6 |

| OC 장 | 시나리오 → 행 |
|---|---|
| 1 · 2 정의 · 방법론 | 1-1 → L-1 · 1-2 → L-4 · 2-1 → X-1 · 2-2 → N-9 · 2-3 → X-11 |
| 3 · 4 JVM · GC | 3-1 → F-5 · 3-2 → X-14 · 3-3 → N-10 · 4-1 → F-1 · 4-2 → L-12 · 4-3 → N-8 |
| 5 · 6 고급 GC · 코드 실행 | 5-1 → X-2 · 5-2 → X-3 · 5-3 → X-5 · 6-1 → X-6 · 6-2 → X-9 · 6-3 → L-8(· F-2) |
| 7 · 8 하드웨어 · 클라우드 스택 | 7-1 → N-7 · 7-2 → N-7 · 7-3 → L-2 · 8-1 → F-1 · 8-2 → X-4(· L-9) · 8-3 → X-9 |
| 9 · 10 배포 · 관측 | 9-1 → X-6 · 9-2 → F-1 · 10-1 → N-9 · 10-2 → N-9 · 10-3 → X-5(· L-2) |
| 11 · 12 계측 · 프로파일 | 11-1 → N-11 · 11-2 → N-9 · 12-1 → L-3 · 12-2 → N-11 · 12-3 → N-11 |
| 13 · 14 동시성 · 분산 | 13-1 → X-14 · 13-2 → F-3 · 13-3 → N-12 · 14-1 → L-11 · 14-2 → N-12 · 14-3 → N-12 |
| 15 · 부록 | 15-1 ~ 15-3 → N-8 · A-1 ~ A-3 → N-1 · B-1 → F-5 · B-2 → F-4 · B-3 → X-10 |

세면: JP 30 = ① 3 · ② 8 · ③ 10 · 해당 없음 9, OC 48 = ① 7 · ② 7 · ③ 14 · 해당 없음 20(괄호 안은 함께 보는 행 — 세지 않는다).

---

## 5. 결과 기록(측정하면 채운다)

환경 칸에는 클러스터(실습 클러스터 · VM 크기) · 노드 · k6 위치(호스트 / 부하 VM) · 이미지 커밋 · 데이터 양을 적는다. 원본 폴더는 `load-results/…` · `~/.ecommerce-msa/{jvm-facts,profiles}/…`.

### 5-1. ① 사실 표(`ops/60`)

| 날짜 · 커밋 · 클러스터 | 서비스 | GC | 최대 힙 | 본 CPU | JIT 스레드 | 코드 캐시 | ForkJoin | 예상과 같나 |
|---|---|---|---|---|---|---|---|---|
| — | catalog-service | — | — | — | — | — | — | (예상 Serial · 512M · 1 · 2 · 1) |
| — | gateway-server | — | — | — | — | — | — | (예상 Serial · 384M · 1 · 2 · 1) |
| — | 나머지 11개 | — | — | — | — | — | — | (예상 위와 같음) |
| — | 운영(F-4) | — | — | — | — | — | — | |

운영의 평시 GC(F-6 — GC 부담 · 정지 · 할당 · GC 뒤 힙, 며칠)는 `ops/61-gc-baseline.sh` 의 표를 docs/91 §4-3 '운영 기준값' 에 — 여기 GC 열과 같은 종류인지 본다.

### 5-2. ② 부하 중

| 행 | 날짜 · 커밋 · 환경 | 시나리오 · 계단 | 결과 | 판정 | 원본 |
|---|---|---|---|---|---|
| L-1 | — | ceiling browse | — | — | — |
| L-2 | — | 〃 | — | — | — |
| L-3 | — | ops/58 | — | — | — |
| L-4 | — | ops/58 `EVENT=alloc` | — | — | — |
| L-5 | — | ops/58 `EVENT=lock` | — | — | — |
| L-6 | — | ceiling browse · order | — | — | — |
| L-7 | — | ceiling order · ops/58 | — | — | — |
| L-8 | — | mixed 8시간 | — | — | — |
| L-9 | — | 〃 | — | — | — |
| L-10 | — | 〃 | — | — | — |
| L-11 | — | order 고정 + 재시작 | — | — | — |
| L-12 | — | spike | — | — | — |

천장 자체(서비스별 파드당 요청/초)는 docs/91 §4-1 에 적는다 — 여기에는 같은 회차의 JVM 쪽 해석만.

### 5-3. ③ 비교 실험

| 행 | 날짜 · 커밋 · 환경 | 기준 → 대상 | 회차(기준/대상) | p99 | CPU 당 처리량 | GC 부담 · 정지 최대 | p(Welch) | 판정 |
|---|---|---|---|---|---|---|---|---|
| X-6 | — | 데워진 → 새 파드 | — | — | — | — | — | — |
| X-7 | — | N₀ → N | — | — | — | — | — | — |
| X-8 | — | 풀 5 → 10 | — | — | — | — | — | — |
| X-10 | — | 기본 → SKEW/LONG_NAMES | — | — | — | — | — | — |
| X-2 | 2026-11-28 · 도구 `a0e2015fb7d` · 실습(catalog 3 만 바꿈 · gateway 3 Serial 그대로, 지연 없음) — browse 판 §4-2-3 · 상세 §5-3-1 | Serial(G0 · G3) → Parallel(G1) · G1(G2) | 2 / 1 · 1 | 계단 200: Serial 48 · 55ms → Parallel **158ms** · G1 58ms | 같음 — 천장 계단 200 · 916.2 요청/초(Parallel 만 100), 계단 200 catalog CPU 74 · 74 / 84 / 74% | 계단 200(로그 · 3 파드 · 3분): Serial 정지 합 5.0 · 6.4초 · 최대 22 · 268ms(Full 0 · 3) → G1 합 3.3초 · 최대 48ms(Full 0) | — | **G1 은 정지를 없애고 처리량은 같다, 그러나 계단 200 의 p99 · 5xx 는 그대로** — 그 5xx 는 catalog 가 아니라 gateway 파드의 Serial Full GC(159 ~ 239ms)와 같은 칸이다(네 회차 모두). Parallel 은 같은 몰림을 받아내지 못해 5xx 약 50배(대기 5분이라 확정 아님). → 매니페스트는 그대로, 다음은 gateway 의 GC · order 고정 부하(§4-2-1) |
| X-2(gateway) | 2026-11-28 오후 · 도구 `a0e2015fb7d` · 같은 실습 — gateway 를 **새로 띄운** 회차만, 상세 §5-3-2 | Serial(H0 · H2) → G1(H1) · Serial + 첫 힙 = 최대(H3) · G1 + catalog G1(H4) | 2 / 1 · 1 · 1 | 계단 200: Serial 2,268 · 244ms → G1 114 · xms 115 · 둘 다 G1 114ms | 같음(916 요청/초 근처) — gateway CPU Serial 87 · 87 → G1 77 · xms **72** · H4 74% | gateway: Serial Full 11 · 7(최대 344 · 366ms) → G1 · xms Full 0(최대 81 · 61ms) | — | **새 gateway 파드의 Serial 은 계단 200 에서 힙을 늘리며 Full GC 를 몇 초마다**(첫 힙 12M → 181M) — G1 · 첫 힙 = 최대 둘 다 없앤다. 그 뒤 catalog Full GC(H1 · H3) → catalog G1(H4)로 빠지면 남는 503 은 GC 가 아니라 **격벽 25 의 순간 가득 참**. 운영 제안(판단 대기)은 §5-3-2. ⚠️ H0 · H2 의 계단 200 은 CI 와 겹쳤다 — 원인은 그대로, 크기는 부풀려짐 → CI 를 끄고 다시(H5 · H6): Serial 새 파드도 5xx 0.19 · 0.29% · p99 110 · 125ms(G1 · xms 와 같은 범위), Full GC 6 · 6 은 그대로(§5-3-2) |
| X-3 | — | 1 코어 둘 → 2 코어 하나(G1 · Z · Shenandoah) | — | — | — | — | — | — |
| X-4 | — | 힙 50 → 60 · 70% | — | — | — | — | — | — |
| X-5 | — | GC 로그(지표 창 vs 사건) | — | — | — | — | — | — |
| X-15 | 2026-11-27 · 도구 `a0e2015fb7d` · 실습(catalog · gateway 3, 지연 없음) | 격벽 25 → 50 | 1 / 1(+ 아침 L-A 25) | 계단 200: B25 45ms → B50 **154ms** | 같음(둘 다 천장 계단 100 · 458.2 요청/초) | 계단 200: catalog CPU 64 → 63% · gateway 62 → 56% · 커넥션 대기 0 · 0, catalog GC 정지 최대 270 → 303ms(Serial) | — | **50 으로도 천장은 그대로** — 계단 200 의 5xx 0.119 → 0.129%, 둘 다 격벽 가득 참(게이트웨이 로그 239 · 260건). B50 의 가득 참은 두 번 몰렸고(11:11 · 11:13 JST) catalog 의 Serial 정지 238 · 265 · 303ms 와 같은 15초 칸 — 정지 동안 파드당 초당 333 요청이 쌓여 50 도 넘는다. 자리를 늘리면 거절 대신 기다림이 돼 p99 만 는다. → 격벽 값은 그대로 두고, 실습의 첫 원인은 catalog 의 긴 GC 정지(X-2 · X-3 로). 운영 A-1(docs/95 §5-2)은 503 동안 정지가 9 ~ 28ms 라 원인이 달랐다 ⚠️ **2026-11-28 고침(§5-3-1 — X-2)**: 그 몰림(02:11 ~ 02:14 UTC)의 같은 칸에 gateway 세 파드의 major GC 도 있었다(02:11:45 ~ 02:14:15). catalog 의 Full GC 가 없는 회차(X-2 G0)에도 같은 몰림이 gateway Full GC 와 함께 났다 → 첫 원인은 catalog 가 아니라 **gateway 의 Serial Full GC** 로 고친다 |
| X-9 · X-11 ~ X-14 | — | (새 도구 뒤) | — | — | — | — | — | — |


### 5-3-1. X-2 browse 판 상세(2026-11-28)

조건: 이미지 `a0e2015fb7d` · catalog 3(1 코어 · 1Gi · 최대 힙 512M) · gateway 3(Serial · 최대 힙 384M, old 영역 최대 256MB — 21시간 같은 파드, agent1 · agent3 · server-node) · 격벽 25 · 지연 없음 · 캐시 지우지 않음 · 운영 원격 노드 내림. 바꾼 것은 catalog 의 GC 하나(`gclog=1` 은 모든 회차). G3 의 catalog 파드는 agent2 · agent3 · server-node.

| 회차 | catalog GC | 시작(UTC) · `jvm load` 뒤 | 천장 | 계단 200 p99 · 5xx | 계단 200 catalog CPU · 커넥션 대기 최대 | 계단 200 GC(로그 · 3 파드 · 유지 3분) |
|---|---|---|---|---|---|---|
| G0 | Serial(11-27 02:25 부터 뜬 파드) | 11-27 22:04 · — | 200 · 916.2 | 48ms · 0.030% | 74% · 0 | 757번 · 합 5.0초 · p99 17ms · 최대 22ms · Full 0 |
| G1 | Parallel | 22:38 · 5분 | **100 · 458.2** | **158ms · 1.477%** | 84% · 17 | 로그 잃음(§4-2-3 ②) — 지표로: minor 310번 · 합 3.45초 + **major 1번(Ergonomics) 0.48초** · 최대 439ms |
| G2 | G1 | 23:10 · 10분 | 200 · 916.2 | 58ms · 0.026% | 74% · 2 | 362번 · 합 3.3초 · p99 23ms · 최대 48ms · Full 0 |
| G3 | Serial(새 파드) | 23:52 · 10분 | 200 · 916.2 | 55ms · 0.015% | 74% · 1 | 868번 · 합 6.4초 · p99 22ms · 최대 268ms · Full 3(248 ~ 268ms) |

읽은 것:
1. **G1 은 긴 정지를 없애고 처리량은 같다** — 계단 10 ~ 400 내내 catalog 정지 최대 26 ~ 65ms(Serial 은 Full GC 가 섞이면 200 ~ 345ms), 계단 200 의 정지 합 · 횟수도 Serial 의 절반쯤(young 영역을 크게 잡는다). CPU · 요청/초는 Serial 과 같다 — 1 코어에서 G1 백그라운드 스레드의 몫은 이 부하에서 보이지 않았다(책의 예상과 다르다). 계단 400 의 catalog 처리량은 1,003 대 Serial 1,074 · 1,151 이지만 그 계단은 gateway CPU 99 ~ 100% 가 먼저라 근거로 약하다.
2. **계단 200 의 p99 · 5xx 는 catalog 의 GC 와 상관이 없다** — G0 은 그 계단에 Full GC 0 번(최대 22ms)인데 5xx 0.030%, G3 은 Full 3 번인데 0.015%, G2 는 긴 정지가 없는데 0.026% — 셋 다 흔들림 안. 300ms 정지가 3분에 서너 번이면 1% 꼬리에 거의 잡히지 않는다.
3. **계단 200 의 5xx 는 gateway 파드의 Full GC 다** — 네 회차 모두 503 이 30초 한 칸에 몰렸고(G0 22:22:35 114건 · G1 22:55:19 5,190건 · G2 23:27:13 78건 · G3 00:09:17 60건 — 게이트웨이 `SERVICE_UNAVAILABLE`, catalog 앱의 5xx 0), 그 칸마다 **gateway `…-8652s`(agent3)의 major GC 두 번**(정지 159 ~ 239ms)이 있었다. 같은 칸의 catalog 는 최대 지연 0.06 ~ 0.18초 · 커넥션 대기 0 ~ 2 — catalog 는 무죄. 게이트웨이 한 파드가 멈춘 동안 쌓인 요청이 풀리며 한꺼번에 catalog 로 나가 그 파드의 격벽 25 를 넘는다(그 칸 그 파드의 남은 자리 최소 2/25). 세 파드 중 그 파드만 계단 200 에서 Full GC 가 났다(나머지는 계단 400 에서) — 계단 200 의 gateway GC 뒤 힙 59%.
4. **Parallel 이 나빴던 것** — 같은 gateway Full GC(22:55)에 503 이 다른 회차의 약 50배. catalog 가 CPU 84% · 커넥션 대기 17 로 여유가 없어 몰림을 받아내지 못했다(Parallel 정지 최대 439ms). 대기 5분이라 확정은 아니지만 고를 후보(Serial · G1)가 아니라 다시 재지 않는다.

판정: catalog 를 G1 으로 바꿀 근거는 '정지 최대 300 → 50ms 아래 · 처리량 같음' 뿐이고 browse 의 SLO 를 가르는 것은 아니다 — **매니페스트는 그대로**. catalog 는 order 경로(§4-2-1 — 계단 50 의 정지 373ms)의 고정 부하로 다시 본다. 다음 실험은 **gateway 의 GC**: `./ops/53-load-k6.sh jvm load gateway-server gc=g1 gclog=1` 로 같은 browse 천장 — 계단 200 의 503 몰림이 사라지면 실습의 첫 한계는 gateway 의 Serial Full GC. 그다음 X-15(격벽 50)를 그 위에서 다시. → 했다(§5-3-2): 원인은 Serial 그 자체가 아니라 **새 파드의 작은 첫 힙에서 힙을 늘리는 것**이었다.

GC 로그 원본은 실습 호스트 의 `~/Documents/ecommerce-msa/gc-x2/G0 ~ G3`(저장소 밖 — 커밋하지 않는다; `G1/` 은 이름과 달리 G2 파드의 첫 4분).

### 5-3-2. X-2 gateway 판 — 새 파드 · Serial 의 힙 늘리기(2026-11-28 오후)

조건: §5-3-1 과 같은 이미지 · 데이터 · 격벽 25 · 지연 없음 · 캐시 지우지 않음. 바꾼 것은 gateway 의 JVM(H4 만 catalog 도 G1). 모든 회차가 `jvm load` 로 **gateway 파드를 새로 띄운 뒤** 13 ~ 14분(H0 만 11분)에 시작 — §5-3-1 의 gateway 는 21시간 된 파드라 힙이 이미 다 늘어 있었다(그래서 기준도 새 파드로 다시 쟀다). gateway: 1 코어 · 768Mi · 최대 힙 384M(이미지 기본 50%) · **첫 힙 12M**. `xms=1` 은 `ops/53 jvm load … xms=1`(이날 더함 — `-XX:InitialRAMPercentage` = 최대 비율, 시험 `LoadK6ScriptTest`).

| 회차 | gateway | catalog | 시작(UTC) | 계단 200 p99 · 5xx(k6) | 503(gateway `/fallback`) | gateway CPU | gateway GC(로그 · 3 파드 · 유지 3분) | catalog 정지 최대 | 남은 503 의 원인 |
|---|---|---|---|---|---|---|---|---|---|
| H0 ⚠️ CI | Serial | Serial | 01:06 | **2,268ms · 7.17%** | 14,460 | 87% | Full 11 · 100ms 이상 32 · 합 13.9초 · 최대 344ms | 455ms | gateway Full GC(세 파드 · 2분 넘게) |
| H1 | G1 | Serial | 01:49 | 114ms · 0.158% | 160 | 77% | Full 0 · 합 5.6초 · 최대 81ms | 373ms | catalog Full GC 근처 |
| H2 ⚠️ CI | Serial | Serial | 02:43 | 244ms · 1.98% | 3,777 | 87% | Full 7 · 합 9.0초 · 최대 366ms | 373ms | gateway Full GC |
| H3 | Serial + `xms=1` | Serial | 03:26 | 115ms · 0.315% | **90** | **72%** | Full 0 · 합 **2.6초** · 최대 61ms(힙 371M 로 시작) | 359ms | catalog Full GC 근처 |
| H4 | G1 | **G1** | 04:04 | 114ms · 0.158% | 236 | 74% | Full 0 · 최대 75ms | **54ms** | GC 아님 — 격벽 순간 가득 참 |

⚠️ **H0 · H2 의 계단 200 은 CI 실행과 겹쳤다**(2026-11-28 확인 — GitHub Actions 기록: H0 판정 구간 01:21:55 ~ 01:24:55 에 improve · game-day 두 개(01:21 ~ 01:30), H2 02:58:52 ~ 03:01:52 에 improve(02:47 ~ 03:02) · game-day(02:50 ~ 02:58)). CI 러너는 같은 실습 호스트 의 VM 이라 호스트 CPU 를 나눠 쓴다 — 조건 표(§4-2-1)의 'CI 러너 끔' 을 이날은 지키지 않았다. 다른 세 회차(H1 · H3 · H4)와 catalog 판(G0 ~ G3)의 판정 구간은 겹치지 않았다. 그래서 **원인(첫 힙 12M 에서 늘리기 → Full GC 연발)은 그대로**(Full GC 는 할당이 만든다 — H0 은 CI 가 없던 계단 100 에서 이미 Full GC 145 ~ 166ms, CI 가 없던 H3 은 Full GC 0)이지만, **H0 · H2 의 p99 · 5xx 크기는 CPU 경합으로 부풀려졌다** — Serial 과 G1 · xms 의 차이를 숫자로 말하려면 CI 를 끈 채 Serial 새 파드를 다시(H5).

**다시 잰 결과 — H5 · H6(2026-11-28 저녁, CI 러너 끔 · 같은 이미지 · 같은 k6(`a0e2015fb7d`) · gateway Serial + `gclog=1` 새 파드 · 롤아웃 뒤 13 ~ 14분)**:

| 회차 | 시작(UTC) | 계단 200 p99 · 5xx(k6) | 503(gateway) | gateway CPU | gateway GC(로그 · 3 파드 · 3분) | 힙 크기 |
|---|---|---|---:|---:|---|---|
| H5 | 05:57 | 110ms · 0.185% | 161 | 72% | Full 6(135 ~ 315ms) · 합 6.5초 · 100ms 이상 6 | 144 ~ 150M |
| H6 | 06:40 | 125ms · 0.285% | 194 | 69% | Full 6(135 ~ 206ms) · 합 6.0초 · 100ms 이상 6 | 144 ~ 158M |
| (H0 · H2 — CI 와 겹침) | | 2,268 · 244ms · 7.17 · 1.98% | 14,460 · 3,777 | 87 · 87% | Full 11 · 7 · 합 13.9 · 9.0초 | 151 ~ 191M |

- **원인은 깨끗한 조건에서도 맞다**: 새 Serial 파드는 계단 200 에서 힙이 최대(384M)의 절반도 안 된 채 파드마다 Full GC 두 번. 503 이 몰린 30초 칸이 그 Full GC 와 겹친다 — H5 06:12:29 ~ 37 세 파드 모두 Full GC → 06:12:42 칸 503 90건, 06:14:03 ~ 25 → 06:14:42 칸 93건 · H6 06:56:50 ~ 06:57:27 → 06:57:45 칸 204건. 세 파드가 같은 시각에 떠 같은 부하를 받아 **Full GC 도 거의 같은 순간**에 난다 — 그래서 몰린다.
- **크기는 작다**: 5xx 0.19 ~ 0.29% · p99 110 ~ 125ms — G1(H1) · 첫 힙 = 최대(H3)와 같은 범위. 오전의 '503 2분 · 5xx 7%'(H0)는 CI 경합이 Full GC 정지를 늘리고 겹치게 해 수십 배로 커진 것이다(호스트 CPU 가 바쁘면 같은 일이 커진다는 증거이기도 하다).
- **첫 힙 = 최대(H3)가 여전히 가장 좋다** — Full GC 0 · 정지 합 2.6초(Serial 의 약 40%) · gateway 503 75(약 절반). k6 의 5xx 로는 차이가 흔들림 안이다(traefik 쪽 5xx 가 섞인다).
- **결론 고침**: '새 파드 Serial 이면 503 이 크게 몰린다' 가 아니라 '**새 파드 Serial 은 행사 부하의 첫 몇 분에 세 파드가 거의 함께 Full GC(135 ~ 315ms)를 해 503 이 조금 몰린다 — 첫 힙 = 최대 · G1 이면 그 Full GC 가 사라진다**'. 이미지의 첫 힙 = 최대(2026-11-28)는 그대로 둔다(손해 없음 · 정지 최대 300ms 대 → 60ms 대).
- GC 로그: `gc-gw/H5` · `gc-gw/H6`(저장소 밖).

읽은 것:
1. **새 gateway 파드 + Serial = 계단 200 에서 Full GC 연발** — 첫 힙 12M 에서 Serial 이 힙을 늘리는 동안(H0 `…-4rjzc`: 98 → 127 → 163 → 181M, 최대 384M 의 절반도 안 됨) Full GC 가 계속 났다. 힙이 덜 커진 old 영역은 young 에서 넘어오는 것으로 곧 차서, 20초에 Full GC 5번(141 → 59M — 살아 있는 것은 60 ~ 75M 뿐)도 있었다. 낮은 계단(10 ~ 100, 14분)은 할당이 적어 힙이 거의 늘지 않았다 — **데우는 시간으로는 막지 못한다.** 운영의 롤링 배포 · HPA 로 파드가 늘어난 직후 행사 부하가 오면 같은 일이 난다(오래 떠 있는 파드에서는 보이지 않는다 — 그래서 §5-3-1 의 21시간 파드는 Full GC 가 드물었다).
2. **G1(H1) · 첫 힙 = 최대(H3) 둘 다 없앤다** — 원인은 Serial 그 자체가 아니라 '작은 첫 힙에서 늘리기'. gateway 쪽 숫자는 H3 가 가장 좋다(CPU 72% · 정지 합 2.6초 · 횟수 267 — young 이 처음부터 커서 GC 가 절반). H0 · H2 의 Serial 끼리 흔들림은 크지만(5xx 7.17 · 1.98%) 둘 다 G1 · xms 와 뚜렷이 갈린다.
3. **그 뒤 남는 것** — H1 · H3 의 503 은 catalog 의 Serial Full GC(정지 359 ~ 373ms) 근처에 모였고, catalog 도 G1(H4)이면 여섯 JVM 의 정지가 모두 75ms 아래. H4 의 503 은 두 번 몰렸다(04:19:22 ~ 24 — gateway 둘, 04:19:57 ~ 59 — **세 파드가 같은 초**, 모두 `BulkheadFullException`): 그 초의 GC 로그는 정지 8 ~ 23ms · safepoint 늦은 도착 없음, catalog 최대 지연 0.2초 안 · 커넥션 대기 0 → **공통 하류 · 호스트의 짧은 흔들림**으로 본다(미확인). 계단 200 의 gateway 파드당 333 요청/초에서 격벽 25 는 catalog 왕복 평균 75ms 안이어야 한다 — 여유가 얇아 100 ~ 200ms 흔들림 한 번에 찬다.
4. **k6 의 5xx 와 gateway 의 503 이 다르다** — H1 318 / 160 · H3 634 / 90 · H4 319 / 236. 나머지는 gateway 앞(실습의 traefik Ingress — 지표 · 접근 로그 없음, 원인 미확인)이고, 운영 경로(cloudflared → gateway)에는 없는 홉이다. 그래서 k6 의 5xx% 만으로 회차를 줄 세우지 않는다(H3 은 k6 로는 H1 보다 나쁘지만 gateway 는 더 적게 거절했다).

판정:
- ✅ **정함 · 이미지에 넣음(2026-11-28 — `ops/Dockerfile.runtime` 엔트리포인트, 시험 `RuntimeImageHeapTest`)** — 처음 제안: gateway(와 1 코어 · Serial 인 서비스)에 **첫 힙 = 최대 힙**(`-XX:InitialRAMPercentage` 를 `JVM_MAX_RAM_PERCENTAGE` 와 같게 — `ops/Dockerfile.runtime` 엔트리포인트 한 줄). GC 종류 · 최대 힙 · 메모리 한도는 그대로라 OOM 위험은 같고, 다른 것은 기동 직후부터 RSS 가 크게 보인다는 것뿐. 또는 G1 명시(`-XX:+UseG1GC` — 1 코어에서도 처리량 손해가 보이지 않았다, §5-3-1). 둘 중 작은 변경은 첫 힙.
- **실습의 다음 한계는 격벽 여유** — GC 를 고친 위에서 X-15(격벽 25 vs 50)를 다시(어제 50 이 p99 만 늘린 것은 Serial 정지가 섞인 탓일 수 있다), 파드 수(X-7). traefik 의 5xx 를 보이게(접근 로그) 한 뒤 비교한다.
- GC 로그 원본: 실습 호스트 `~/Documents/ecommerce-msa/gc-gw/H0 ~ H4`(H4 는 `gateway/` · `catalog/`, 저장소 밖).

---

## 6. 남은 것(2026-11-28 다시 정리)

**측정은 Spring Boot 4 로 올린 뒤에 한 번** — 지금 판(3.5)에서 재면 판 올림 뒤 다시 재야 한다(Jackson 3 · Framework 7 · Tomcat · Netty 가 할당 · GC 모양을 바꾼다, [docs/104](104-spring-boot-4-upgrade-plan.ko.md) · [docs/93 §0-3](93-remaining-work.ko.md) 의 6). 아래 '높음' · '중간' 은 상용 전 점검표의 'Boot 4 위에서 잴 것' 칸으로 옮긴다.

| 중요도 | 항목 | 왜 |
|---|---|---|
| **높음 — 크기 산정** | X-4 gateway 힙 비율 · 메모리 한도 | 계단 400 에서 두 JDK 모두 gateway old 영역이 찼다(GC 뒤 80 ~ 93% · 3분에 Full GC 17 ~ 21 — [docs/75 §6](75-jdk21.ko.md)) — 다음 한계 |
| **높음 — 크기 산정** | X-15 격벽 25 대 50(GC 를 고친 위에서) | 계단 200 의 남은 503 은 격벽 25 의 순간 가득 참(§5-3-2 H4) |
| **높음 — 크기 산정** | X-3 1 코어 둘 대 2 코어 하나(G1 · Z · Shenandoah) | 데이터센터의 파드 크기 |
| **높음 — 정확도** | 실습 traefik 앞에서 생기는 5xx 를 보이게(접근 로그 · 지표) | k6 5xx 의 절반 안팎이 gateway 밖에서 — 회차 비교를 흐린다(§5-3-2) |
| 중간 | X-14 JDK 21 대 25 · 가상 스레드(docs/75 §5 를 옮긴 뒤) | Boot 4 위에서 — docs/104 §5 의 '정할 것' 2 |
| 중간 | X-6 새 파드 데우기(readiness 전) · `ExitOnOutOfMemoryError` 를 둘지(X-4 판단) | 롤링 배포 · HPA 직후의 꼬리, OOM 때 동작 — 판단 항목이라 측정 없이 정할 수도 있다 |
| 중간 — **지금 판에서 한다** | F-6 운영 평시 GC 기준값 — 운영 노드에서 `PROM=http://localhost:9090 ./ops/61-gc-baseline.sh`(Prometheus 읽기만) | JDK 21 배포(2026-11-28 `82c1c75e228b`) 일주일 뒤(2026-12-05 무렵) 한 번 — Boot 4 전후 비교의 기준, 결과는 docs/91 §4-3 |
| 낮음(선택) | X-1 회차 묶음 비교(Welch) · X-7 레플리카(한 호스트라 의미가 작다) · X-8 풀 · X-9 이미지 · X-10 데이터 치우침 · X-11 ~ X-13 새 k6 도구 | 결론을 바꿀 가능성이 낮다 — 필요할 때만 |

**끝난 것**: 실습 클러스터 깨우기 · ① 사실 표 → ② 부하 중(§5-1 · §5-2) · `ops/53` JVM 측정 모드 · X-2 catalog · gateway GC 비교(§5-3-1 · §5-3-2) · X-5 GC 로그(같은 날 사실상) · 첫 힙 = 최대 힙(이미지 — 2026-11-28 운영 `82c1c75e228b`) · JDK 17 대 21 퇴행 점검(docs/75 §6) · `ops/60` 첫 힙 표시.
