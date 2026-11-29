# 105. 검색어 자동완성 — ecommerce-msa 에 얹는 경로

[日本語](105-autocomplete.md) | **한국어**

> ✅ **2026-11-29 구현 — §15**(autocomplete-service · Trie 전용 Redis · ES · catalog V26 · ESCI 사전 · 화면). 아래 §1 ~ §14 는 설계 기록이다.
> 🗓️ 2026-11-28 작성 — **설계 문서다.** 원본은 별도 저장소 `search-autocomplete-system`(Trie · 세대 포인터 · 집계 분리)이고, 이 문서는 그것을 이 시스템의 규칙(가드 · 배포 · 관측 · 개인정보) 안으로 가져오는 경로를 적는다.
> 🔀 **§14 — 두 엔진을 함께 만들어 비교한다(2026-11-28)**: 같은 입력(검색 기록 후보 + 콜드 스타트 사전) · 같은 입구(`autocomplete-service` · 플래그 `autocomplete.engine`), Trie 는 데이터 노드의 **전용 Redis**(noeviction · 영속화 끔) — 품질 · 장애 · 운영 손일로 정하고 지는 쪽을 지운다.
> ⚠️ **두 길이 있다(2026-11-28).** §1 ~ §12 는 ES 없이 지금 나가는 길(Trie + Redis), **§13 은 ES 를 기본 검색 엔진으로 쓸 때의 길**(completion suggester) — 운영 검색을 ES 로 옮기기로 했다면 §13 이 맞다. §13-6 에 비교표.
> 관련: [103 AI 검색 도입 계획](103-ai-search-plan.ko.md)(단계 0 의 검색 로그를 공유한다) · [50 §10 검색창 결함](50-browse-analysis.ko.md) · [13 §3 ES 이름 검색](13-secrets-dbha-es-search.ko.md) · [91 SLO](91-slo-and-capacity.ko.md) · [101 서킷 브레이커](101-feign-circuit-breakers.ko.md) · [57 §23 · §26 나가는 연결](57-remaining-priorities.ko.md)

## 0. 요약

**AI 검색(103)보다 먼저 한다.** 근거 셋:

1. **0건률을 구조적으로 없앤다** — 자동완성은 있는 질의만 제안하므로 오타 · 조어로 0건이 나는 경로 자체를 막는다. AI 검색은 0건이 난 뒤에 수습하는 쪽이다.
2. **비용 · 지연 · 법적 부담이 0 에 가깝다** — GPU 없음, 바깥 전송 없음. docs/103 §6 의 개인정보 논의가 아예 필요 없다.
3. **검색 로그를 쌓아 준다** — 103 단계 0 이 필요로 하는 바로 그 데이터를 자동완성이 먹으면서 만든다.

> 🔀 아래 §1 ~ §12 는 **ES 없이** 지금 나가는 길이다. ES 를 기본 엔진으로 쓰기로 했다면 **[§13](#13-es-기반--엔진이-바뀌면-설계도-바뀐다-2026-11-28-추가)** 을 먼저 읽는다 — Trie · Redis 세대 · 요미가나 사전이 ES 기능으로 대체된다.

## 1. 무엇을 가져오나

| 원본 저장소 | 여기서 |
|---|---|
| `query-service`(읽기, 무상태) | `autocomplete-service` Deployment |
| `aggregator-service`(집계 · Trie 빌드, 논리적 단일 writer) | **CronJob**(Deployment 로 두지 않는다) |
| `common`(Trie · `PrefixUtils` · `TrieCacheKeys`) | 모듈 그대로 |

원본의 세대 포인터 설계(`trie:gen:{세대}:prefix:*` 를 새로 쓰고 `trie:gen:current` 를 한 번의 SET 으로 옮긴다)는 **그대로 가져온다**. 빌드가 중간에 죽어도 반쪽 상태가 남지 않고, 롤아웃 · 카나리로 빌드가 둘 돌아도 서로 키를 다투지 않는다.

⚠️ **빌드 쪽과 조회 쪽의 정규화 규칙이 갈리면 "캐시에는 있는데 조회 키가 달라 못 찾는" 버그가 된다** — `PrefixUtils` 를 두 쪽이 공유해야 하는 이유이고, 원본 주석이 이미 경고하고 있다.

## 2. 서비스 경계 — 왜 catalog 안이 아닌가

1. **QPS 가 다르다.** 자동완성은 타이핑 한 글자마다 불린다 — catalog 의 수십 배다. 그런데 catalog 는 읽기 천장에서 **게이트웨이 격벽 25 로 먼저 막히는** 서비스다(docs/95 §5-2). 같은 파드에 넣으면 자동완성이 상품 검색의 커넥션과 CPU 를 먹는다.
2. **의존이 다르다.** 읽기 경로는 Redis 만 보고 DB 를 보지 않는다 — catalog 의 DB 풀 · 격벽 · 결과 캐시와 생명주기가 다르다.
3. **쓰기 모양이 다르다.** 집계는 배치성 단일 writer 라 레플리카 수가 애초에 다르다.

## 3. 데이터 — 제안할 질의가 없다(닭과 달걀)

운영에 검색 로그가 없다. 3단계로 푼다.

**0단계 — 콜드 스타트 사전.** catalog DB 에서 만든다: 상품명 토큰 · 브랜드(`brands_cache` 재사용) · 카테고리 · 하위 카테고리 · 색상 · 사이즈. 빈도는 그 낱말이 걸린 상품 수. ko · ja 둘 다.

**1단계 — 실제 로그(수집은 구현됨, 2026-11-28 — docs/103 §3 단계 0).** 원본의 `POST /api/v1/queries` 는 쓰지 않는다. 처음 계획(서버의 아웃박스 이벤트)은 앞단 캐시가 답한 검색을 세지 못해, **화면이 결과를 받은 뒤 비컨으로 보내고** catalog 가 비동기 Kafka(`search-performed`) → 집계 표(`product.search_term_daily` · `search_term_origin`, V25)로 쌓는다. 제안 후보는 `SearchSuggestionCandidates` 가 고른다 — **한 주 안에 서로 다른 출처(서버가 만든 IP 주간 해시) 5개 이상 · 금칙어(원본 `FilterService` · `BlocklistTerm` → `product.search_blocklist`) 밖 · 글자 3개 이상 · 서버가 다시 찾아 상품이 있는 검색어만**(autocomplete poisoning 방어 — 화면 값은 위조할 수 있다). Trie(또는 §13 의 ES `weight`)는 이 후보 목록을 읽는다. 개인정보 · 0건률의 한계('JS 를 돌리는 손님' 기준)는 103 §3.

**2단계 — 전환.** 빈도 기반 Trie 를 쓰고, 로그가 얇은 접두사만 콜드 스타트 사전으로 보강한다.

## 4. 저장소 — 가장 큰 위험은 Redis 다

**Redis**: 이미 `redis.redis.svc.cluster.local` 하나를 **세션 · 리프레시 토큰 · 로그인 해제 cutoff · 장바구니 캐시 · 게이트웨이 유입 제한**이 함께 쓴다. Trie 는 세대 2개가 동시에 상주한다.

> ⚠️ **`maxmemory-policy` 를 먼저 확인한다(미확인).** `allkeys-lru` 라면 Trie 세대가 들어오면서 세션 · 리프레시 토큰 · `auth:cutoff` 키를 밀어낼 수 있다. 손님이 로그아웃되는 것으로 끝나지 않고, **cutoff 가 사라지면 로그인 해제가 무력해진다**(docs/57 §22 ①). 최소한 별도 DB index, 가급적 **별도 Redis 인스턴스**로 간다. 키 네임스페이스는 `ac:` 로 분리한다.

**원본의 Mongo**(`analytics_logs` · `query_frequency` · `trie_snapshot_meta` · `blocklist`): 이 시스템의 Mongo 는 Atlas 이고 chat 전용이다. 선택:

| 안 | 장점 | 단점 |
|---|---|---|
| Atlas 에 DB 추가 | 원본 코드 수정 최소 | 백업 · egress 가 chat 과 얽힘 · 비용 |
| **PostgreSQL 로 교체(권장)** | 백업 · 스탠바이 · Flyway · 파티션 체계를 그대로 재사용 | 저장소 계층 수정 |

원시 로그는 Kafka 보존에 맡기고 **집계 결과와 스냅샷 메타만** PostgreSQL 에 두면 저장량도 작다.

## 5. 게이트웨이 · 앞단 캐시

- 라우트 추가 + **그 라우트 전용 유입 제한**(B-84: 라우트마다 하나 · JWT 뒤 · Redis 타임아웃 ≤ 1초). 화면에 디바운스가 있어도 서버 보호는 따로 둔다.
- B-99(마지막 필터는 Retry — 연결 실패 · GET 만) · B-82(첫 경로 조각) · B-85(ClusterIP) 를 그대로 따른다.
- **앞단 캐시가 이 기능의 가장 큰 레버다.** 자동완성 응답은 개인화가 없으므로 catalog 의 `EdgeCacheHeaders` 패턴(docs/91 §2-9)을 그대로 적용해 접두사 단위로 `public, s-maxage=60, stale-while-revalidate` 를 붙인다 — Cloudflare 가 QPS 의 대부분을 흡수한다.

## 6. 가드 체크리스트

| 가드 | 할 일 |
|---|---|
| B-119 | `MANAGEMENT_SERVER_PORT=9180` · 포트 이름 `management` · actuator 프로브 · Service 는 그 포트를 내지 않는다 |
| B-121 | `tls-id-autocomplete-service` 마운트 · k8s/96 Certificate · `ops/38` · `ops/39` 목록 |
| B-86 | `EUREKA_CLIENT_TLS_ENABLED=true` |
| B-112 | actuator 웹 노출은 health · info · metrics · prometheus 만 |
| B-117 · docs/57 §26 | egress **"클러스터 안만"** 그룹(바깥 호출 없음) |
| B-85 | LoadBalancer · NodePort · hostPort 없음 |
| B-90 | 자체 Dockerfile 을 버리고 `ops/Dockerfile.runtime` 을 쓴다 |
| B-110 | Kafka 컨슈머 오프셋 `earliest` |
| B-111 | prod 오버레이 replicas 제거 대상 = `k8s/70` HPA 대상 |
| 그 밖 | `ops/02` 토픽 · `ops/28` 배포 목록 · k8s/95 네트워크 정책 · `kustomization.yaml` · 지표 에이전트가 긁을 수 있게 |

## 7. SLO · 관측 · 실패 설계

**새 SLO `autocomplete`: 지연 99% ≤ 100ms.** 타이핑 중이라 300ms 면 이미 느리게 느껴진다. 기존 SLO 의 경계 버킷(300ms · 1초 · 2초)과 다르므로 `management.metrics.distribution.slo` 에 `100ms` 를 더하고 `SloRulesTest` 를 맞춘다(docs/91 §2).

지표: L1(Caffeine) 적중률 · Redis 적중률 · 폴백 비율 · **Trie 세대 나이**. 원본의 `TrieFreshnessHealthIndicator` 가 이미 15분 기준을 갖고 있으니 그것을 경보로 올린다.

> **실패 설계**: Trie 가 없거나 Redis 가 죽으면 **빈 목록을 돌려주고 조용히 실패한다.** 자동완성이 죽어도 검색은 살아야 한다 — 원본의 3단 폴백(L1 → Redis → Mongo)에 "빈 목록" 을 4단으로 더한다.

## 8. 프론트엔드 — 일본어가 진짜 문제다

기본: 디바운스 150 ~ 250ms, `AbortController` 로 이전 요청 취소(취소하지 않으면 응답 순서가 뒤집혀 엉뚱한 제안이 뜬다), 키보드 ↑ ↓ · Enter · Esc, `role=combobox` · `listbox`, 문구는 i18n(ko · ja, 새 한국어 문구는 `client-text.ja.txt` 항목이 필요하다).

⚠️ **IME 와 읽기(요미가나).** 일본어 손님은 `kyanpu` → `きゃんぷ` → `キャンプ` 순으로 입력한다. 한자 · 가타카나 상품명에 접두사 매칭만 걸면 **변환이 끝나기 전에는 아무것도 걸리지 않는다.** Trie 에 **읽기 키를 함께 넣어야** 한다 — 상품명을 kuromoji 로 읽기 추출해 `キャンプ` 와 `きゃんぷ` 를 같은 항목에 매핑한다. 한국어에는 없는 작업이고, 빼면 일본 손님에게는 자동완성이 사실상 동작하지 않는다. 더해서 `composition` 이벤트로 조합 중인지 보고, 조합 중에는 요청을 보내지 않는다.

제안을 눌러 들어간 검색은 `search-performed` 에 `source=autocomplete` 로 표시한다 — 효과 측정의 근거가 된다.

## 9. 매니페스트 번호

`40 ~ 49` 가 차 있고 `50` 이 frontend 다. **기존 번호는 건드리지 않는다**(프론트를 옮기면 5곳을 고쳐야 하는데, 그럴 이유가 없다). 대신 블록의 뜻을 데이터 소유권으로 다시 적는다:

```
40–49   도메인 서비스 — 자기 DB 에 진실을 소유한다
50      프론트엔드
51–59   검색 · AI 보조 서비스 — 진실을 소유하지 않고 파생물만 가진다
          51 autocomplete-service   (Trie = catalog · 로그에서 파생)
          52 model-serving          (임베딩 · 리랭커 — docs/103 단계 2 · 3)
```

Trie 도 모델도 날아가면 다시 만들면 그만이고, 40 ~ 49 는 날아가면 복구해야 한다 — 백업 · 복구 정책이 실제로 다르므로 이 구분이 쓸모 있다. 집계 CronJob 은 `86`(85 가 백업 CronJob)으로 두어 4x · 5x 를 먹지 않는다.

## 10. 이행

| 릴리스 | 내용 | 게이트 |
|---|---|---|
| 1 | 서비스 · 매니페스트 · 가드, **플래그 off** | 배포 뒤 재시작 0 · `up{job="spring-actuator"}` 증가 |
| 2 | 콜드 스타트 사전 + 집계 CronJob | Trie 세대 생성 · 클러스터 안에서 응답 확인 |
| 3 | 프론트 연결 · 플래그 1% → 100% | p99 ≤ 100ms · Redis 메모리 · **세션 축출 0** |
| 4 | 검색 로그 기반 전환 + 금칙어 필터 | 제안 품질 · 0건률 |

플래그는 docs/74 의 비율 전환을 그대로 쓰고, 되돌리기는 플래그 0 + `ops/28 --config-only`(재기동 없음).

## 11. 효과는 어떻게 아는가

0건률(켜기 전후) · 검색 → 클릭 비율 · 제안 사용률(`source=autocomplete`).

⚠️ 지금 운영에는 손님이 거의 없어 이 숫자들이 쌓이지 않는다. 합성 트래픽을 넣는다면 **자동완성 경로도 타게** 만들어야 의미가 있고, 합성 요청은 실제 손님과 영구히 구분되어야 한다(`?synthetic=`).

## 12. 정할 것

1. **Redis 축출 정책** — 지금 `maxmemory-policy` 가 무엇인가. 별도 인스턴스로 갈 것인가(가장 큰 위험)
2. **Mongo 유지 vs PostgreSQL 교체**
3. **일본어 읽기 사전** — 1차 릴리스에 넣을지, ko 먼저 내고 ja 를 다음 릴리스로 할지
4. 집계 주기 — CronJob 간격과 Trie 세대 보존(TTL)

---

## 13. ES 기반 — 엔진이 바뀌면 설계도 바뀐다 (2026-11-28 추가)

§1 ~ §12 는 **ES 없이 지금 나가는 길**(Trie + Redis 별도 서비스)이다. 그런데 운영 검색을
Elasticsearch 로 옮기기로 하면(docs/13 §3 · 플래그 `catalog.search-engine`), **그 절반은 쓸 이유가
없어진다** — ES 가 자동완성 기능을 내장하고 있기 때문이다.

### 13-1. ES 가 대체하는 것 · 남는 것

| §1 ~ §12 의 것 | ES 기반에서는 |
|---|---|
| `Trie` · `TrieNode` · `PrefixUtils` | **completion suggester** — ES 가 FST 를 메모리에 올려 접두사를 밀리초에 |
| Redis 세대 포인터(`trie:gen:*`) · 빌드 · 원자적 교체 | **사라진다** — 색인 문서를 갱신하면 끝 |
| 빈도 순서 | `weight` 필드 |
| 카테고리별 제안 | `contexts`(context suggester) |
| 오타 교정 | `fuzzy` 옵션 |
| **일본어 읽기(요미가나) 사전 — §8 의 난관** | `kuromoji_readingform` 토큰 필터. 직접 만들던 것이 설정 한 줄이 된다 |
| L1(Caffeine) 캐시 | 그대로 쓴다(ES 왕복을 줄인다) |
| **검색 로그 집계(빈도)** | **그대로 남는다** — `weight` 에 넣을 숫자는 누군가 계산해야 한다 |
| **콜드 스타트 사전** | **그대로 남는다** — §3 단계 0 |
| **프론트엔드**(디바운스 · 요청 취소 · 키보드 · IME) | **그대로 남는다** — §8 |

즉 **백엔드의 절반이 사라지고 데이터 쪽 절반은 남는다.** 그리고 분석기 기반은 이미 있다 —
`common/src/main/resources/es/es-settings.json` 에 `nori_tokenizer`(한국어) · `kuromoji_tokenizer`(일본어).

### 13-2. 어디에 띄우나 — 데이터 노드

2026-11-28 기준 운영 클러스터는 **2노드**다(집 원격 노드는 지금 빠져 있다):

| 노드 | 사양 | 역할 |
|---|---|---|
| `10.0.0.135` | VM.Standard.A1.Flex **4 OCPU · 24GB** | k3s 서버 · 앱 13개 · PostgreSQL · Kafka · Redis · 입구 |
| `10.0.0.119` | VM.Standard.A1.Flex **2 OCPU · 12GB** | 데이터 노드(테인트 `ecommerce.io/data`) — PostgreSQL 스탠바이 |

**ES 는 데이터 노드에 둔다.** 같은 VCN · 같은 AD 라 왕복이 1ms 미만이고, 테인트로 앱 파드와
격리돼 있어 **catalog 의 4코어를 깎지 않는다**(읽기 천장에서 catalog 가 이미 CPU 67% — docs/95 §5-2).

⚠️ **그 노드는 PostgreSQL 스탠바이와 함께 쓴다.** 2 OCPU · 12GB 를 나눠야 한다:

| | 몫 | 근거 |
|---|---|---|
| OS · k3s 에이전트 | 약 1GB | |
| PostgreSQL 스탠바이 | 현재 설정 그대로 | WAL 재생이 꾸준한 IO 를 쓴다 |
| **ES 힙** | **2GB**(`-Xms2g -Xmx2g`) | 남은 메모리의 절반 이하 — 나머지는 Lucene 세그먼트의 OS 페이지 캐시로 간다(ES 성능은 힙보다 페이지 캐시가 좌우한다) |
| k8s 요청 · 상한 | requests 1Gi · 500m, limits 3Gi · 1500m | 2 OCPU 를 스탠바이와 나눈다 |

**색인 백필이 가장 위험한 순간이다** — 상품 200만 건(대부분 생성 데이터, §11 참고)을 한꺼번에 넣으면
CPU · IO 가 WAL 재생과 다툰다. `refresh_interval` 을 늘리고(예: 30초), 레플리카 0 으로 두고(이미 그렇다),
**백업 창(02:45 ~ 05:15 UTC) 밖 · 손님이 적은 시간에** 돌린다.

### 13-3. 색인 설계

자동완성은 **상품 색인과 분리된 작은 인덱스**(`suggest`)로 둔다 — 상품 문서를 건드리지 않고 제안만
다시 만들 수 있고, FST 가 상품 전체가 아니라 제안 어휘만큼만 힙을 쓴다.

```
suggest 문서 = { suggest: { input: [표층형, 읽기…], weight: 빈도 }, locale, category }
```

- **`input` 에 읽기를 함께 넣는다** — 일본어는 `キャンプ` 와 `きゃんぷ`(필요하면 로마자까지)를 같은
  문서의 입력으로. 색인 시점에 `kuromoji_readingform` 으로 뽑는다. 이것이 §8 에서 "빼면 일본 손님에게는
  사실상 동작하지 않는다" 고 쓴 문제의 답이다
- `weight` = 검색 로그 빈도(§3 단계 1). 로그가 없는 동안은 콜드 스타트 사전의 상품 수
- `contexts` 로 카테고리를 걸면 "이 카테고리 안에서" 제안할 수 있다
- ⚠️ **completion suggester 는 접두사만 맞춘다.** 중간 일치가 필요하면 `search_as_you_type` 필드나
  edge n-gram 을 따로 둔다 — 자동완성은 접두사로 충분하다고 보고 시작한다
- ⚠️ **삭제가 즉시 반영되지 않는다**(세그먼트 병합 전까지 남는다). 제안 사전은 통째로 다시 만드는
  쪽이 안전하다 — 별도 인덱스 + 별칭 교체(`suggest-v2` → alias `suggest`)

### 13-4. 서비스 경계 — §2 를 다시 본다

§2 는 "catalog 안에 넣지 않는다" 였다. 근거는 ① QPS 가 다르다 ② 읽기 경로가 Redis 만 본다
③ 쓰기 모양이 다르다 였는데, **ES 기반에서는 ②가 뒤집힌다** — 자동완성이 보는 것은 ES 이고,
그 ES 접근은 catalog 가 이미 소유한다(`ElasticsearchConfig` · `EsProductSearchService`).

| | catalog 안 | 별도 서비스 |
|---|---|---|
| 새 Deployment · 매니페스트 번호 · 가드 열 개 | **불필요** | 필요(§6 · §9) |
| ES 설정 · 색인 관리 | 한곳 | 두 곳으로 갈림 |
| 파드 CPU | catalog 와 공유 — 타이핑마다의 호출이 상품 검색과 같은 파드를 쓴다 | 격리 |
| 게이트웨이 회로 차단기 | **라우트를 따로 두면 분리된다**(`catalogServiceCircuitBreaker` 와 별개) | 분리 |

**catalog 안이 유력하다.** §2 의 ①(QPS)은 여전히 사실이지만, 앞단 캐시(§5)가 대부분을 흡수하고
라우트별 회로 차단기로 상품 검색과 격리할 수 있다. 자동완성은 DB 도 검색 격벽도 쓰지 않으므로,
천장을 정하던 자원(커넥션 풀 · 격벽 25)과는 애초에 다투지 않는다.

→ 그러면 **§9 의 매니페스트 번호(51 · 52)도 필요 없어진다.** 다만 `model-serving`(docs/103 단계 2 · 3)은
여전히 별도이므로 §9 의 블록 규칙(40 ~ 49 진실 · 51 ~ 59 파생)은 그대로 둔다.

### 13-5. 이행 — ES 도입이 선행 단계가 된다

이것이 ES 기반의 **유일한 큰 비용**이다. §10 의 4릴리스 앞에 단계가 붙는다:

| 단계 | 내용 | 게이트 |
|---|---|---|
| **0** | ES 를 데이터 노드에 올린다(`k8s/90` 의 ES 넷을 운영용으로 — `nodeSelector` · `tolerations` = `ecommerce.io/data`, 자원 위 표대로) | 기동 · 스탠바이 복제 지연 영향 없음 |
| **0-2** | 상품 색인 백필 + 플래그 비율로 ES 검색 전환(docs/13 §3 · docs/74) | 검색 품질 · p95 · 되돌리기 확인 |
| 1 ~ 4 | §10 그대로, 단 Trie · Redis 세대 대신 `suggest` 인덱스 | §10 |

⚠️ **nori · kuromoji 플러그인**: `k8s/90-dev-infra.yaml` 은 initContainer 로 설치하는데, 배포처가 막히면
**색인 생성 단계에서 실패한다**(그 파일의 주석). 운영에서는 플러그인이 포함된 이미지를 미리 만들어
GHCR 에 두는 쪽이 안전하다.

### 13-6. 그래서 어느 길인가

| | ES 기반(§13) | Trie + Redis(§1 ~ §12) |
|---|---|---|
| 지금 나갈 수 있나 | ❌ ES 도입이 선행 | ✅ |
| 새 인프라 | ES(데이터 노드) | 없음 |
| 만들 코드 | 집계 + 색인 + 프론트 | 집계 + Trie + Redis 세대 + 서비스 + 프론트 |
| 일본어 읽기 | 토큰 필터 한 줄 | 직접 — §8 의 난관 |
| Redis 축출 위험(§4) | **없음** | ⚠️ 세션을 밀어낼 수 있다 |
| ES 를 켠 뒤 | 그대로 쓴다 | **중복이 된다 — 버릴 코드** |

**ES 를 기본 검색 엔진으로 쓰기로 했다면 ES 기반(§13)이 맞다.** Trie 를 지금 만드는 것은 버릴 것을
만드는 일이고, 그 코드의 가장 비싼 부분(요미가나 · 세대 교체)이 바로 ES 가 공짜로 주는 부분이다.

다만 **자동완성을 ES 도입의 명분으로 삼지는 않는다** — ES 는 docs/13 §3 · docs/103 단계 2 에서 이미
예정된 길이고, 자동완성은 그 위에 얹히는 것이다. 순서가 뒤집히면 ES 도입을 서두르게 되고,
그 비용(데이터 노드 자원 · 색인 백필 · 플러그인 이미지)은 자동완성보다 크다.

### 13-7. 이 길을 고르면 바뀌는 "정할 것"(§12)

1. ~~Redis 축출 정책~~ — **해당 없음**(Trie 를 Redis 에 굽지 않는다)
2. ~~Mongo 유지 vs PostgreSQL~~ — 집계 결과만 두면 되므로 **PostgreSQL** 로 정해도 무방하다
3. **일본어 읽기** — `kuromoji_readingform` 을 색인 시점에 쓸지, `input` 에 손으로 넣을지(둘 다 가능)
4. 집계 주기 — 그대로. `suggest` 인덱스를 다시 만드는 주기
5. **새로 생긴 것**: ES 를 언제 운영에 올리나 · 상품 색인과 `suggest` 인덱스를 같은 클러스터에 둘지

## 14. 두 엔진을 함께 만들어 비교한다 — ES 대 Trie + 전용 Redis (2026-11-28 추가)

§13-6 은 "ES 를 기본 엔진으로 쓰기로 했다면 §13" 이라고 했다. 그 판단을 **숫자로** 하려고 두 엔진을 모두 만들어 같은 조건에서 견준다 — 지는 쪽은 비교가 끝나면 지운다(남겨 두면 버릴 코드를 운영하게 된다).

### 14-1. 같은 입력 · 같은 입구

비교가 엔진 차이만 재려면 엔진 밖은 모두 같아야 한다.

| | 둘이 함께 쓰는 것 |
|---|---|
| **입력** | 검색 기록의 제안 후보 `SearchSuggestionCandidates`(docs/103 §3 — 서로 다른 출처 5개 이상 · 금칙어 밖 · 3글자 이상 · 서버가 찾아 상품 있음) + 콜드 스타트 사전(§3 0단계 — 상품명 토큰 · 브랜드 · 카테고리). 후보가 쌓이기 전에는 사전만으로 |
| **정규화** | `SearchLogTerms.normalize`(NFKC · 소문자 · 공백 접기) — 빌드 쪽과 조회 쪽이 같은 함수(§1 의 경고) |
| **입구** | API 하나 `GET /autocomplete-service/api/suggest?q=&limit=10` — 게이트웨이 라우트 · 전용 유입 제한(B-84) · 앞단 캐시 표시(`EdgeCacheHeaders` 꼴, 접두사마다 `s-maxage=60`)가 같다 |
| **고르기** | 서비스 안의 기능 플래그 `autocomplete.engine`(fractional `es` · `trie`, docs/74 · 만료 날짜 B-76) — 화면은 엔진을 모른다. 응답 머리 `X-Suggest-Engine` 으로 어느 쪽이 답했는지 남긴다(지표 태그도) |
| **실패** | 어느 엔진이든 닿지 못하면 **빈 제안 · 200**(검색창은 그대로 쓴다). 다른 엔진으로 넘기지 않는다 — 넘기면 비교가 섞인다 |

그래서 §13-4 의 "ES 면 catalog 안" 은 **비교 기간 동안은 따르지 않는다** — 두 엔진을 `autocomplete-service` 한 곳(§1 의 Deployment)에 둔다. catalog 는 그대로(읽기 천장에서 이미 CPU 67%, docs/95 §5-2). ES 가 이기면 그때 catalog 안으로 옮길지 다시 정한다.

### 14-2. 데이터 노드에 둘을 함께 — 자원 배분

`10.0.0.119`(2 OCPU · 12GB, 테인트 `ecommerce.io/data`)에 PostgreSQL 스탠바이 · ES · Trie 전용 Redis 를 함께 둔다. 앱 노드(4 OCPU · 24GB)의 Redis 는 **건드리지 않는다** — §4 의 가장 큰 위험(세션 · 리프레시 토큰 · `auth:cutoff` · 유입 제한과 함께 쓰기)이 전용 Redis 로 통째로 없어진다.

| | 메모리(requests · limits) | CPU | 비고 |
|---|---|---|---|
| OS · k3s 에이전트 | 약 1GB | — | |
| PostgreSQL 스탠바이 | 지금 그대로 | — | WAL 재생. **승격하면 primary 가 된다** — 그때 아래 둘을 줄일 여유가 있어야 한다 |
| ES | 1Gi · 3Gi(힙 2GB) | 500m · 1500m | §13-2 |
| **Trie Redis** | 512Mi · 768Mi(`maxmemory 512mb`) | 100m · 500m | 크기는 §14-4 ① 에서 실측 뒤 고친다 |
| 남는 것 | 약 5GB | | ES 의 페이지 캐시 · 스탠바이 승격 여유 |

**전용 Redis 설정**(Trie 만 담는다):

- `maxmemory-policy noeviction` — 세대를 쓰는 도중 키가 밀려나면 반쪽 Trie 가 된다. 모자라면 **빌드가 실패**하고(쓰기 OOM 오류) 지금 세대를 그대로 쓴다 — 빌드는 쓰기 전에 예상 크기 ≤ `maxmemory` × 0.4(세대 둘 + 여유)인지 먼저 본다.
- 영속화 끔(`save ""` · `appendonly no`) — Trie 는 집계 표에서 언제든 다시 만든다. 백업 · 디스크 · 백업 창과 겹치지 않는다. 파드가 다시 뜨면 빈 Redis → 다음 빌드까지 빈 제안(그래서 빌드 잡은 Redis 가 비었으면 곧바로 한 번).
- 기존 Redis 와 같은 TLS · 비밀번호 방식(새 Secret 키 — `ops/62` 로, 값은 대화 · 커밋에 쓰지 않는다), 네임스페이스 `autocomplete`, 테인트 허용(toleration) + 노드 고르기.
- 나가는 연결(k8s/97): Trie Redis · `autocomplete-service` 는 '클러스터 안만' 그룹. 들어오는 연결(k8s/95): Redis 는 `autocomplete-service` 와 빌드 잡만.

### 14-3. 엔진마다 만드는 것

| | ES(§13) | Trie + 전용 Redis(§1 ~ §12) |
|---|---|---|
| 빌드 | 후보 → `suggest` 인덱스(completion · `weight` = 검색 수, `contexts` = 카테고리), 별칭 교체로 세대 바꿈 | 후보 → 접두사마다 상위 K(10) 를 세대 키 `trie:gen:{n}:prefix:*` 에 쓰고 `trie:gen:current` 를 한 번의 SET 으로(원본 저장소의 세대 포인터) |
| 빌드 주기 | 같다 — 매일 한 번(CronJob, 백업 창 02:45 ~ 05:15 UTC 밖) + 금칙어를 고치면 손으로 한 번 | 같다 |
| 일본어 읽기 | `kuromoji_readingform`(색인 때) — 한자 이름을 히라가나 접두사로 | 빌드 때 같은 kuromoji 로 읽기를 만들어 그 접두사도 쓴다(§8) — **같은 사전**으로 두 엔진의 품질 차이가 사전 차이가 되지 않게 |
| 오타 | `fuzzy`(편집 거리 1, 앞 2글자 고정) | 없음(비교 항목 — 있는 쪽의 이득을 잰다) |

### 14-4. 재는 것 — 미리 정한다

| 항목 | 어떻게 | 판정 |
|---|---|---|
| ① 크기 | ES `suggest` 인덱스 크기 · 힙 / Redis `used_memory` (세대 하나 · 둘) | 데이터 노드 몫(§14-2) 안인가 |
| ② 서버 지연 | 실습: k6 `autocomplete` 시나리오(접두사 1 ~ 4글자, 앞단 캐시 밖 `probe` 쿼리) 계단 · A-B-A-B 번갈아 5회 이상(docs/92 §4-1). 운영: `X-Suggest-Engine` 태그의 p99 | p99 ≤ 50ms · 차이가 10% 이상이고 Welch p < 0.1 이어야 '다르다' |
| ③ 앞단 적중률 | Cloudflare `cf-cache-status`(docs/91 §2-9) — 엔진과 무관해야 한다(같으면 정상) | 확인만 |
| ④ 빌드 · 반영 시간 | 후보 N 개 → 새 세대가 답할 때까지 | 30분 안 |
| ⑤ 품질 | 골든 접두사 셋 ko · ja 각 50개(한자 이름의 히라가나 접두사 · 전각 · 오타 포함) — 기대 제안이 상위 5 안에 드는 비율(recall@5) · MRR | 높은 쪽. 차이가 5%p 아래면 '같다' |
| ⑥ 실패 시나리오 | 엔진 파드 지움 · 빌드 중간 죽임 · 노드 재부팅 · 스탠바이 승격 동안 — 빈 제안 200 이 나오는가, 반쪽 세대가 보이는가, 다시 서기까지 | 손일 수 · 다시 서는 시간 |
| ⑦ 운영 손일 | 새 매니페스트 · 가드 · 경보 · 백업 · 판 올림(ES 플러그인 이미지 · Redis 판) 수 | 적은 쪽 |

**결정 규칙**: ⑤ 와 ⑥ 이 먼저다(손님이 보는 것 · 장애). 둘이 같으면 ⑦(운영 비용), 그다음 ②. ① · ④ 는 상한만 본다.

### 14-5. 순서

| 단계 | 내용 | 끝난 조건 |
|---|---|---|
| 0 | 검색 기록 수집을 운영에 배포해 쌓는다(docs/103 §3 — `ops/02` 먼저) | 후보가 100개 넘게 · 2주 |
| 1 | 콜드 스타트 사전 · 골든 접두사 셋 · 공통 입구(`autocomplete-service` · 게이트웨이 라우트 · 플래그) | 두 엔진 없이도 빈 제안 200 |
| 2 | Trie 엔진 + 전용 Redis — 실습 클러스터 | ① · ④ · ⑥ |
| 3 | ES 엔진 — 실습 클러스터(플러그인 이미지 nori · kuromoji) | ① · ④ · ⑥ |
| 4 | 실습 비교 — ② · ⑤ (CI 러너를 끄고, docs/92 §4-1 규칙) | 표 |
| 5 | 운영: 데이터 노드에 ES · Trie Redis(자원은 §14-2) → 플래그 `trie` 50 · `es` 50 으로 2주 → ② · ③ · ⑤(운영 질의로 골든 셋 보강) | 표 |
| 6 | 결정 → 지는 쪽의 코드 · 매니페스트 · 가드 · 플래그를 지운다(플래그 만료 날짜 전에) | 엔진 하나 |

단계 0 이 비교의 전제다 — 후보가 얇으면 두 엔진 모두 사전 맛만 보여 ⑤ 가 차이를 못 낸다. 단계 1 ~ 4 는 단계 0 이 쌓이는 동안 사전만으로 먼저 할 수 있다.

### 14-6. 정할 것

1. 골든 접두사 셋을 누가 매기나(사람 — 정답 제안 목록)
2. 운영 비교 기간(2주)과 비율(50 · 50) — 손님이 적어 2주로 표본이 모자라면 늘린다
3. 지는 엔진을 지울 때 실습용으로 남길지(남기면 가드 · 판 올림 비용이 계속된다 — 권장: 지운다, 이 절과 결과 표만 남긴다)

## 15. 구현 — 2026-11-29 (§14 의 단계 1 ~ 3 · 데이터는 Amazon ESCI)

§14 를 코드로 옮겼다 — 두 엔진 · 같은 입력 · 같은 입구. 실습 결과는 §15-5.

### 15-1. 무엇이 어디에

| | 어디 | 요점 |
|---|---|---|
| 입구 | `autocomplete-service`(새 모듈 · k8s/51 · 포트 8191) `GET /api/suggest?q=&limit=` | 게이트웨이 라우트 `autocomplete-service`(GET 만 · 쿠키 지움 · `*rate-default` · 서킷 브레이커 · 마지막 Retry), 터널 정규식 · 데모 인그레스에 접두사 |
| 정규화 | common `SearchTerms`(catalog `SearchLogTerms` 는 그것을 부른다) | 빌드 · 조회 · 파이썬 도구가 같은 함수 — `SearchTermsTest` 가 Java 와 `esci-data.py normalize` 를 글자 하나까지 견준다(Java `\s` 는 ASCII 만이라 파이썬 쪽을 맞췄다) |
| 고르기 | 플래그 `autocomplete.engine`(k8s/15 — 운영 trie 100, 실습 50 · 50) | 정규화한 접두사로 나눈다. ES 가 없는 배포(`AUTOCOMPLETE_ES_ENABLED=false`, 운영)는 평가하지 않는다. `engine=` 쿼리는 배포된 엔진만 |
| Trie | 전용 Redis `autocomplete-redis`(k8s/90 · 네임스페이스 `autocomplete` · 데이터 노드 · 512mb noeviction · 영속화 끔) | 세대 키 `ac:g:<id>:<접두사>` = 상위 10 → `ac:current` 한 번의 SET, 바로 앞 세대만 남김, 예상 크기 > maxmemory × 0.4 면 쓰지 않음(시험이 실제 Redis 로) |
| ES | `ac-suggest-<세대>` + 별칭 `ac-suggest` | completion · keyword+lowercase(입력 전체의 접두사 — Trie 와 같은 규칙) · `fuzzy`(4글자 이상 · 편집 거리 1) — Trie 에 없는 것, 비교 항목 |
| 빌드 | `SuggestionBuilder`(10분마다 확인 · 전용 Redis 잠금으로 한 파드) | 원본 지문이 바뀜 · 빈 엔진 · 24시간 → 다시. 02 ~ 06 UTC(백업 창)에는 빈 엔진만. 한 엔진의 실패가 다른 엔진을 막지 않는다 |
| 원본 | catalog `GET /api/internal/autocomplete/terms`(내부 · `AdminWriteInterceptor` · 경로 규칙 k8s/10) | V26 `product.autocomplete_term` + 검색 기록 후보(출처 수 × 100) — 금칙어 · 개인정보 꼴은 두 쪽 모두에서 뺀다 |
| 실패 | 엔진 예외 → **빈 제안 · 200 · no-store** | 다른 엔진으로 넘기지 않는다(비교가 섞이지 않게) · 실패는 파드 캐시에 넣지 않는다 |
| 화면 | 헤더 `Search.jsx` | 200ms 디바운스 · 앞 요청 `AbortController` · IME 조합 중에는 묻지 않음 · ↑↓ Enter Esc · `listbox` · mousedown 으로 고르기 |
| 지표 | `autocomplete_suggest_seconds{engine,result}`(엔진 호출만) · `autocomplete_requests_total{engine,cache}` · `autocomplete_build_total` · `autocomplete_generation_age_seconds` | SLO 경계 50 · 100 · 300ms. 손님이 겪는 시간은 게이트웨이 라우트 지표 |

### 15-2. 데이터 — Amazon ESCI

[Shopping Queries Dataset](https://github.com/amazon-science/esci-data)(Apache-2.0 — 상품 약 180만 · 검색어 13만, us · es · jp). parquet 은 git-lfs 라 받아야 한다(1.1GB).
작업 PC 에 pip · venv 가 없어 **표준 라이브러리만으로 읽는 리더** `ops/tools/parquet_lite.py`(Thrift compact · Snappy · 사전 인코딩)를 만들었다.

**사전(`esci-data.py seed`)** — 실습 · 운영 상품은 생성 데이터라 이름이 '브랜드 형용사 명사 모델' 이다. 이름 검색은 `search_key(이름) LIKE '%검색어%'` 라서
**상품 이름에 그대로 들어 있는 낱말열**만 상품이 나온다. ESCI 검색어 115,460 개 중 그런 것은 **501 개**(laptop · wireless earbuds · yoga mat …) — 처음 판(낱말이 카탈로그
어휘에 있으면 남김)은 4,555 개였지만 'gaming chair' 처럼 낱말은 있어도 상품이 없는 것이 섞였다(제안을 누르면 0건). 일본어 검색어는 모두 빠진다(이름이 영어 — `ssd` · `gps`
같은 로마자만 남는다). 그 위에 카탈로그 낱말(명사 · '형용사 명사' · 브랜드 상위 2,000)을 표본 상품 수로 무게를 매겨 — 모두 **6,145 줄**. 무게는 순서용 점수(ESCI 는 E · S 판정 수 × 20,
카탈로그는 표본 상품 수 / 10) — 빈도가 아니다.

**설명(`esci-data.py describe`)** — 카테고리마다 같은 수(200만 / 20 — 가장 작은 '산업 · 과학' 이 93,149 라 나머지가 100,360 ~ 100,361)를 곱셈 해시 순서로 고른 표본에,
ESCI(us)의 **같은 상품 종류**(생성기의 명사 — 'Rain Jacket')의 실제 설명 · 글머리를 붙인다. 액세서리(제목이 'for · compatible · with' 뒤에 명사를 갖거나 case · stand · mount …)는
빼고 — 처음 판은 'Portable webcam' 에 웹캠 거치대 설명이 붙었다. ESCI 의 브랜드 이름은 이 상품의 브랜드로 바꾸고, 1,000자(열 상한) 안에서 낱말 경계로 자른다.
결과: **ESCI 1,928,268 · 생성 71,732(ESCI 에 그 종류가 없는 명사)**. 넣기는 `ops/69 describe` — 대기 표(UNLOGGED) → id 폭 50만마다 한 트랜잭션 → `ANALYZE` → 카탈로그 캐시(메뉴는 남김).

### 15-3. 운영에 넣는 순서(사용자)

1. 이 커밋 뒤의 이미지(catalog V26 · gateway · frontend · autocomplete-service) — `ops/38`(또는 `ops/39 apply`)로 `id-autocomplete-service` 신원 먼저(없으면 ops/28 이 멈춘다)
2. `ALLOW_PROD=1 ./ops/69-autocomplete-data.sh redis-secret` → `redis-apply`(데이터 노드) → `./ops/35-network-policy.sh apply`(전용 Redis 는 그 서비스만)
3. 배포(`ops/28`) — 들어오는 정책 · 나가는 정책(`egress-apply`)에 autocomplete-service 가 들어 있다
4. `ALLOW_PROD=1 ESCI=… ./ops/69-autocomplete-data.sh prepare` → `seed`(사전) — 운영 상품도 같은 생성기라 같은 규칙. 설명(`describe`)은 선택(WAL 수 GB — 손님이 적은 시간 · 배포 전 백업 뒤)
5. 10분 안에 세대 — `curl …/autocomplete-service/api/suggest?q=lap` 의 `X-Suggest-Engine: trie` · 제안. 관측 스택에 경보를 올리는 것은 다음(§15-6)

### 15-4. 시험

autocomplete-service 단위 16(PrefixTable 5 · 고르기 3 · 컨트롤러 3 · 빌더 5) + 컨테이너 6(실제 Redis 4 — 세대 교체 · 옛 세대 정리 · 크기 거절 · 잠금, 실제 ES 8.15.5 2 — 별칭 교체 · 정리 · fuzzy),
catalog 3 + 컨테이너 2(V26), common 7(정규화 2 · ops/69 4 · 소스 트리 `build/` 가드 1), 프론트 6. 변이: 크기 거절 · 옛 세대 정리 · 실패의 no-store · 백업 창 · ES 미배포 때 평가 안 함 · 앞 요청 끊기 · IME · 파이썬 `\s`.
🐛 처음 커밋에서 패키지 `…autocomplete_service.build` 가 `.gitignore` 의 `build/` 에 걸려 빠졌다(이 PC 초록 · 빌드 VM 의 깨끗한 체크아웃에서 드러남) → `dictionary` + 가드 `IgnoredSourceDirGuardTest`.

⚠️ 스크립트 번호: 처음 커밋은 `ops/68-autocomplete-data.sh` 였는데 같은 날 다른 세션의 `ops/68-hpa-trial.sh` 와 겹쳐 `ops/69` 로 옮겼다 — 이미 적용된 V26 의 주석은 체크섬 때문에 `ops/68` 그대로다.

### 15-5. 실습 결과(2026-11-29, 이미지 `83cabd46c970` · 사전 6,133 검색어)

| 항목(§14-4) | Trie(전용 Redis) | ES(completion) | 메모 |
|---|---|---|---|
| ① 크기 | 세대 하나 **8.27MB**(키 47,906 · maxmemory 512MB 의 1.6%) | 인덱스 **754KB**(문서 6,133) | 둘 다 데이터 노드 몫(§14-2) 안 — Trie 는 세대 둘이어도 4% |
| ② 손님 쪽 지연(k6, 게이트웨이 경유 · 초당 15 · 3분 · A-B-A-B) | p95 13.2 → **6.7ms** · p99 19.9 → **13.7ms** | p95 11.1 → **8.4ms** · p99 16.4 → **12.9ms** | 실패 0 / 10,802 — 첫 회차는 데우기. **차이는 잡음 안**(게이트웨이 · TLS 가 대부분) — SLO 100ms 의 1/7 |
| ② 엔진만(서버 지표, 파드 캐시 밖) | 평균 **0.82ms** | 평균 **2.77ms** · 최대 7.1ms | Trie 가 3.4배 빠르지만 손님 쪽에서는 보이지 않는다. 파드 캐시 적중 37% |
| ⑤ 품질 — 검색어 150개의 절반 접두사 recall@5 | **67.3%** | **68.0%** | 같다(같은 사전 · 같은 무게) — 놓친 것은 같은 접두사의 더 무거운 검색어 5개에 밀린 것 |
| ⑤ 품질 — 한 글자 틀린 접두사 recall@5 | **2.7%** | **50.7%** | ES fuzzy 의 이득. 대가: fuzzy 하나로 물으면 정확한 것이 밀린다 → exact 먼저 · fuzzy 는 남은 자리(`962e73c5c`) |
| 제안 수(접두사 1 ~ 4글자, limit 8) | 평균 3.2 ~ 3.3 | 평균 4.2 ~ 4.3 | fuzzy 가 채운 몫 |

**지금까지의 판정(§14-4 규칙 — ⑤ 와 ⑥ 이 먼저)**: 정확한 접두사는 같고 오타는 ES 가 크게 낫다. 지연은 둘 다 SLO 에 넉넉해 가르지 못한다.
남은 판정 재료는 ⑥ 실패 시나리오와 ⑦ 운영 손일 — 운영에는 ES 가 없어(§13-5 단계 0) 지금 운영에 나갈 수 있는 것은 Trie 뿐이다. 그래서 **운영은 Trie 로 먼저 내고**(플래그 trie 100),
ES 가 운영에 올라오면 §14-5 단계 5 의 50 · 50 으로 같은 표를 운영 질의로 다시 잰다. 시험 도구: `ops/k6/autocomplete.js` · `ops/tools/autocomplete-quality.py`(접두사 = 앞 절반, 오타 = 가운데 한 글자 바꿈 · 고정 시드 7).

설명 200만(실습): `ops/69 describe` 13분 42초(생성 약 6분 · 묶음 20개) — 카테고리마다 100,360 ~ 100,361 · 산업 · 과학 93,149, 상품 API 가 새 설명을 낸다. WAL 아카이브(ops/29 PITR, 실습은 켜져 있다) 실패 0.

### 15-6. 남은 것

- 일본어 읽기(요미가나) — 지금 상품 이름이 영어라 일본어 검색어가 사전에 없다. 일본어 이름 · 별칭이 생기면 §8 · §13-3 대로 kuromoji 읽기를 두 엔진에 같은 사전으로
- 경보 — `autocomplete_generation_age_seconds` 가 26시간 · `autocomplete_build_total{result="failed"}` 증가(promtool 시험과 함께), SLO `autocomplete` 기록 규칙
- §14-4 의 ⑤ 품질(골든 접두사 셋) · ⑥ 실패 시나리오 · 운영 2주 비교(§14-5 단계 5)
- 제안을 눌러 들어간 검색의 `source=autocomplete` 표시(§8 끝) — 검색 비컨에 필드 하나
