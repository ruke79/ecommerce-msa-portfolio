# 106. 운영 매일 자동 트래픽 시험 — 계획

[日本語](106-daily-prod-traffic-test.md) | **한국어**

> 🗓️ 2026-11-29 작성 — 실행 도구(`ops/53 PROD_READONLY` · `ops/tools/k6-job.sh`)는 이미 있고
> (docs/91 §4-2, 2026-11-15), 이 문서는 그것을 **매일 같은 모양으로 · 사람 없이** 돌리는 계획 — 무엇을 · 언제 · 어떻게 멈추나 · 결과를 어디에.
> 🛠️ 2026-11-29 **단계 1 끝(구현 · 시험)** — `ops/70-daily-load.sh` · `ops/53 daily` · `ops/k6/daily.js` · 경보 그룹 `daily-load`(§8). 운영에서는 아직 돌지 않는다 — 단계 2 부터 사용자.
> 관련: [91 SLO · 용량](91-slo-and-capacity.ko.md) · [95 운영 읽기 천장](95-prod-read-ceiling-hybrid.ko.md) · [105 §11 효과 측정](105-autocomplete.ko.md) ·
> [83 부하 측정](83-load-test.ko.md) · [22 경보 · 백업](22-alerting-and-backup-automation.ko.md) · [85 배포 런북](85-release-deploy-runbook.ko.md)

## 0. 요약

| | 정한 것 |
|---|---|
| 왜 | 운영 손님이 적어 SLO · 지연 지표가 쌓이지 않는다 — **퇴행(느려짐)을 배포 다음 날 아침에 알고 싶다**. 자동완성(docs/105 §11)처럼 손님이 있어야 재는 것도 합성 트래픽으로 경로를 늘 탄다 |
| 무엇 | **읽기만**(홈 · 목록 · 필터 · 이름 검색 · 상품 상세 · 자동완성), 로그인 없음, 쓰기 · 결제 · 메일 없음 |
| 어디서 | **클러스터 안 k6 Job**(`ops/tools/k6-job.sh`) → 게이트웨이 ClusterIP. Cloudflare 를 지나지 않는다(한 IP 의 유입 제한만 재게 된다 — docs/91 §4-2) |
| 얼마나 | 도착률 고정 **초당 20 · 10분**(하루 12,000 요청) — 천장(docs/95 A)이 아니라 **늘 같은 작은 부하**에서의 p95 · p99 · 오류 |
| 언제 | 매일 **20:00 UTC**(일본 05:00 · 한국 05:00 — 손님이 가장 적다) · 백업 창(02:45 ~ 05:15 UTC) · 자동완성 빌드 창 밖 |
| 멈춤 | k6 문턱(`abortOnFail`) — 5xx > 1% 또는 p99 > 2초가 1분 이어지면 그 자리에서 멈춤. 시작 전: 배포 중 · 경보 울리는 중 · 실제 손님 많음 · 지난 실행 실패 2번이면 건너뜀 |
| 결과 | 노드의 `~/loadtest/daily/<날짜>.json` + Prometheus textfile 지표 → 경보 `DailyLoadRegression`(p99 가 7일 중앙값의 1.3배) · `DailyLoadMissing`(26시간 성공 없음) |
| 누가 켜나 | 사용자(운영 노드) — §5 의 단계대로. 끄기는 타이머 하나 |

## 1. 무엇을 보내나 — 시나리오

`ops/k6/` 의 기존 시나리오(browse · 검색)를 그대로 쓰고 비율만 정한다. **같은 날의 숫자가 다른 날과 견줄 수 있어야 하므로 비율 · 검색어 목록 · 상품 id 표본은 고정**(파일로 커밋 — 바꾸면 그날부터 새 기준선).

| 요청 | 비율 | 경로 | 왜 |
|---|---|---|---|
| 홈 | 25% | `/catalog-service/api/content/home` | SLO `catalog-browse` |
| 카테고리 목록 | 25% | `/catalog-service/api/search?category=…&page=1` | 가장 많은 손님 경로 |
| 필터(가격 · 색상) | 10% | `…/api/search?category=…&lowPrice=…` | 2026-10-25 의 503 이 여기였다(docs/83 §2.8) |
| 이름 검색 | 15% | `…/api/search?search=…` | SLO `catalog-search` · 짧은 검색어 상한(docs/91 §2-9-2) |
| 상품 상세 | 15% | `/catalog-service/api/product/…` | 상품 캐시 · SKU 배치 |
| 자동완성 | 10% | `/autocomplete-service/api/suggest?q=…` — 접두사 1 ~ 4글자 | docs/105 §11 — 손님이 없어도 경로를 늘 탄다 · SLO `autocomplete`(99% ≤ 100ms) |

- 검색어 · 접두사는 **자동완성 사전(docs/105 §15)의 상위 200개 고정 목록**에서 — 사람이 실제로 치는 모양이고, 결과가 0건이 아니다.
- 모든 요청에 머리 `X-Synthetic: daily-load` 와 쿼리 `probe=daily-load`. 앞단 캐시 표시는 `probe` 가 있으면 `no-store`(catalog `EdgeCacheHeaders` · autocomplete 컨트롤러 — 이미 그렇다) — 원본을 재는 것이 목적이다.
- **검색 기록(docs/103 §3)을 더럽히지 않는다**: 기록은 브라우저 비컨으로만 들어오고 k6 는 비컨을 보내지 않는다 — 합성 검색이 자동완성 후보가 되지 않는다(시험으로 묶는다 — §6).

## 2. 언제 · 얼마나

- **20:00 UTC** 하루 한 번 · 10분. 피하는 창: 백업(02:45 ~ 05:15 UTC · docs/22) · 자동완성 빌드의 조용한 창(02 ~ 06 UTC · docs/105 §15) · 배포(사람이 하는 시간 — 배포 중이면 건너뜀, §3).
- **초당 20**: 운영 읽기 천장(docs/95 A, 측정 전 추정 ≈ 90 · docs/91 §2-5-1)의 1/4 아래 — 손님이 함께 와도 여유가 있다. 천장 측정은 이 시험이 아니다(docs/95 — 손으로, 결과는 §4-1 표).
- 첫 1분은 데우기로 버린다(JIT · 연결 풀 — docs/92 §4-1). 나머지 9분의 p95 · p99 · 오류율 · 서비스별 CPU · GC 를 남긴다.

## 3. 안전장치 — 언제 시작하지 않나 · 언제 멈추나

시작 전(감싸개 스크립트 — §4)이 하나라도 걸리면 **건너뛰고 그 이유를 결과에 남긴다**(실패가 아니다 — 경보 `DailyLoadMissing` 은 건너뜀이 26시간 이어질 때만):

1. `ops/28` 이 돌고 있다(flock) · 지난 30분 안에 배포 태그 `prod/…` 가 생겼다
2. Alertmanager 에 firing 경보가 있다(이미 아픈 시스템에 부하를 얹지 않는다)
3. 실제 손님이 많다 — 지난 10분 게이트웨이 요청 수가 초당 5 를 넘는다(합성 20 + 손님 5 가 기준선과 달라진다)
4. 지난 두 번의 실행이 '멈춤'(아래)으로 끝났다 — 사람이 볼 때까지 다시 하지 않는다
5. 백업 · 빌드 창 안이다(`ops/53 PROD_READONLY` 가 이미 02:45 ~ 05:15 를 거절한다)

도는 중(k6 문턱 · `abortOnFail: true` · `delayAbortEval: 60s`):

- `http_req_failed` > 1% · 또는 `http_req_duration` p99 > 2,000ms 가 1분 이어지면 **그 자리에서 멈춘다** — 결과는 '멈춤', 원인 판정은 사람이(docs/03 §2.0 의 순서)
- Alertmanager 묵음은 `ops/53 PROD_READONLY` 가 시작 때 걸고 끝나면 푼다(못 걸면 시작하지 않는다) — 합성 부하로 `HighP99Latency` 가 새벽에 울리지 않게. **묵음은 지연 경보만** — `ServiceDown` · DLT · 결제 경보는 묵음 밖(진짜 사고를 가리지 않게)
- k6 Job 은 `activeDeadlineSeconds: 900` · 자원 상한(500m · 512Mi) — 멈추지 못한 k6 가 남지 않게

## 4. 실행 형태

```
운영 노드(systemd 사용자 타이머 daily-load.timer, 20:00 UTC)
  └ ops/70-daily-load.sh            ← 새로 만든다: §3 의 시작 전 점검 · 결과 정리 · textfile 지표
      └ PROD_READONLY=1 ops/53-load-k6.sh daily   ← 새 프로필 'daily'(§1 비율 · 초당 20 · 10분 · 문턱)
          └ ops/tools/k6-job.sh      ← 클러스터 안 k6 Job(이미 있다 — 이미지 판 고정 · Job 정리)
```

- **GitHub Actions 예약 실행은 쓰지 않는다** — 운영 러너(`oci-ampere`)는 운영 자격증명을 쥐고, 배포는 손으로만(B-75). 예약 워크플로가 그 러너에서 돌면 '사람이 누른 것만 운영에 닿는다' 가 깨진다. 노드의 타이머는 그 노드에서만 돈다.
- **CronJob(클러스터 안)도 쓰지 않는다** — k6 Job 을 만드는 쪽이 클러스터 안이면 Job 생성 권한(ServiceAccount + RBAC)을 하나 더 열어야 하고, §3 의 점검(ops/28 flock · Alertmanager · 노드의 Prometheus)이 노드에 있다.
- 결과 파일: `~/loadtest/daily/<UTC 날짜>.json`(k6 요약 + 서비스별 CPU · GC · 건너뜀 · 멈춤 이유) — 90일 보관, 바깥 보관은 백업 받기(docs/22 §2)에 얹지 않는다(작아서 노드에 둔다).
- 지표(node-exporter textfile, docs/63 §5 · B-106 — 이미 운영에 있다): `daily_load_last_run_timestamp_seconds{result="ok|skipped|aborted"}` · `daily_load_p99_seconds{route}` · `daily_load_error_ratio` · `daily_load_requests_total`.
- 경보(`observability/alert-rules.yml` 그룹 `daily-load` — promtool 시험과 함께): `DailyLoadMissing`(ok 이 26시간 없음, warning) · `DailyLoadRegression`(p99 > 7일 중앙값 × 1.3 이 이틀 — warning, 배포 다음 날 아침에 본다) · `DailyLoadAborted`(멈춤, warning).

## 5. 단계

| 단계 | 할 일 | 끝난 조건 |
|---|---|---|
| 0 | 실습에서 같은 프로필 — `ops/53 daily`(실습은 PROD_READONLY 없이) 일주일(docs/92 §4-1) | 날마다의 p99 흔들림 폭(기준선 잡음) — 1.3배 문턱이 잡음보다 큰가 |
| 1 ✅ | `ops/70` · `ops/53 daily` · 시험(§6) 커밋(2026-11-29, §8) | CI 초록 |
| 2 | 운영에서 손으로 한 번(사용자, 손님이 적은 시간) — `./ops/70-daily-load.sh run` | 결과 파일 · 지표 · 묵음 걸고 풀기 |
| 3 | 타이머 켜기 — `./ops/70-daily-load.sh timer`(사용자) | 사흘 연속 ok |
| 4 | 경보 올리기(관측 스택 `--force-recreate prometheus`, docs/85 §9-3) | `DailyLoadMissing` 을 일부러 한 번(타이머 하루 끔) |
| 5 | 2주 뒤 기준선 확정 — docs/91 §4 표에 '매일 시험' 줄 | 표 |

## 6. 시험(가드)

- `DailyLoadScriptTest`(가짜 kubectl · curl): §3 의 다섯 조건마다 건너뛰고 이유를 남긴다 · 지연 경보만 묵음 · 결과 파일과 textfile 지표의 모양 · 비밀값을 출력하지 않는다.
- `LoadK6ScriptTest` 에 `daily` 프로필: 쓰기 메서드(POST · PUT · PATCH · DELETE) 없음 · 모든 요청에 `probe=` · 검색 비컨 경로(`/api/search-log`) 없음 · 비율 합 100 · 문턱이 `abortOnFail`.
- promtool 시험 `daily-load-rules.test.yml`: 세 경보의 울림 · 안 울림.

## 7. 정할 것

1. **SLO 에 합성 트래픽을 넣는가** — 지금 계획은 넣는다(게이트웨이 지표가 손님과 구분하지 못한다). 빼려면 게이트웨이 라우트 지표에 `X-Synthetic` 태그(코드 변경) — 단계 5 에서 정한다
2. 시각(20:00 UTC)과 길이(10분) — 일본 손님이 늘면 앞당긴다
3. 바깥 경로(Cloudflare 포함)도 매일 볼지 — 지금은 바깥 탐침(`site-probe`, 1분마다)이 맡는다. 앞단 적중률은 주마다 손으로(docs/91 §2-9)
4. 자동완성의 비율(10%) — 엔진 비교(docs/105 §14-5 단계 5) 동안은 `engine=` 을 반씩 붙여 두 엔진의 p99 를 매일 함께 남길지

## 8. 구현(2026-11-29 — 단계 1)

| 조각 | 무엇 |
|---|---|
| `ops/k6/daily.js` | 두 시나리오 — `warmup`(1분, 버림) · `measure`(9분, `startTime: 1m`). 도착률 고정(`constant-arrival-rate`, `RATE` 기본 20). 멈춤 임계값 둘은 `{scenario:measure}` 에만 · `abortOnFail` · `delayAbortEval: 60s`. 종류마다 p95 · p99 · 수를 요약에 남기는 '늘 통과' 임계값(k6 는 임계값을 건 부분 지표만 요약에 쓴다) |
| `ops/k6/daily-plan.js` | 비율(§1 표 — 합 100) · 주소 만들기 — k6 모듈 없는 순수 함수라 시험이 node 로 돌린다. 모든 주소에 `probe=daily-load`, 머리 `X-Synthetic: daily-load`(daily.js) |
| `ops/k6/daily-terms.txt` | 이름 검색어 200 — 자동완성 사전(ops/69 seed) 무게 상위 · 3글자 이상 · 중복 없음(사전에는 같은 낱말이 catalog · esci 두 줄로 있다 — 첫 판에 `ssd` 가 두 번, 시험이 잡았다). 접두사는 `autocomplete-prefixes.txt` 그대로 |
| `ops/53 daily` | 운영은 `PROD_READONLY=1` 로만(browse · daily) · 길이 고정(`DURATION` · `WARMUP` 거절) · 묵음은 **지연 경보만**(`HighP99Latency` · `SloLatencyBudgetBurnFast/Slow`, 30분) — 천장 측정의 묵음(SLO · 5xx · 탐침 · 회로)과 다르다. 어디서나 `CLIENT_IPS ≥ 100`(한 IP 면 초당 20 이 유입 제한과 같다) · `--quiet`(타이머 journal 에 진행 줄 대신 요약) |
| `ops/70-daily-load.sh` | `run` · `timer` · `timer-off` · `status` · `ack`. §3 의 점검 다섯 — ⑤ 창은 **02:00 ~ 06:00 UTC**(백업 02:45 ~ 05:15 와 자동완성 빌드의 조용한 창을 한 번에), ① 은 ops/28 프로세스 · 30분 안의 `prod/…` 태그 · 준비 안 된 Deployment, 운영에서 Prometheus · Alertmanager 에 닿지 못하면 ② · ③ 은 건너뜀. 결과는 `ok` · `skipped` · `aborted`(k6 99) · `failed`(도구 · 요약 없음) — 멈춤 · 실패는 종료 코드 1(타이머 상태에 보인다) |
| 결과 | `~/loadtest/daily/<UTC 날짜>.json`(그날 마지막 실행 — 같은 날의 건너뜀은 실행 결과를 덮지 않는다) · `runs.jsonl`(모든 실행, ④ 와 `ack` 이 읽는다) · `runs/`(ops/53 원래 결과), 90일 |
| 지표 | `daily_load.prom` — `daily_load_last_run_timestamp_seconds{result}`(결과마다 마지막 시각, 앞 파일에서 이어받는다) · `daily_load_last_outcome{result}` · `daily_load_p99_seconds{route}`(all + 종류 여섯) · `daily_load_error_ratio` · `daily_load_requests_total` — 숫자 셋은 **마지막 성공 실행의 값**(건너뜀 · 멈춤은 바꾸지 않는다). 디렉터리가 root 것이면 파일 하나만 내 것으로(`timer` 가 명령을 알려 준다) |
| 경보 | `observability/alert-rules.yml` 의 `daily-load` — `DailyLoadMissing`(성공이 26시간 없음) · `DailyLoadAborted`(마지막이 aborted · failed) · `DailyLoadRegression`(p99 > 7일 중앙값 × 1.3 이 25시간 = 두 실행 · 50ms 아래 경로는 보지 않는다). promtool 시험 `observability/tests/daily-load-rules.test.yml` |
| 타이머 | 사용자 유닛 `daily-load.service` · `.timer`(`OnCalendar=*-*-* 20:00:00 UTC` · `Persistent=false` — 놓친 날을 다른 시각에 몰아 돌리지 않는다) · linger |

⚠️ 자동완성이 없는 클러스터(운영은 autocomplete-service 배포 전 — 게이트웨이에 그 경로가 없다): setup 이 접두사 하나를 물어 200 이 아니면 `suggest` 를 빼고 나머지 비율대로 돈다(빼지 않으면 요청의 10% 가 실패해 매일 멈춘다). 그날 결과의 routes · 지표에는 `suggest` 가 없다 — 0 건 종류는 남기지 않는다(p99 0 이 기준선에 섞이지 않게). 실습에서 그 확인 주소만 없는 주소로 바꾼 사본으로 측정 구간 실패 0 · suggest 0 건을 봤다.

🐛 구현 중 드러난 것: `ops/tools/k6-job.sh` 가 시나리오 ConfigMap 에 `*.js` 만 실어, 접두사 파일을 `open()` 하는 `autocomplete.js` 는 클러스터 안 Job 으로는 돌 수 없었다(실습 비교 · §15-5 는 로컬 k6 라 드러나지 않았다) → `*.txt` 도 싣는다(LoadK6ScriptTest).

실습 확인(2026-11-29 10:42 UTC, 이미지 `83cabd46c970`, 짧게 — 데움 10초 + 측정 30초): 로컬 k6(shop.lab 인그레스 경유) · 클러스터 안 Job(운영과 같은 경로) 둘 다 `ok` · 실패 0. Job 쪽 측정 600 요청 p99 133ms(name_search 가 가장 느림), 종류별 p99 — home 15 · search 13 · filter_search 21 · product 17 · suggest 7ms. 일주일 기준선(단계 0)은 아직이다.

시험: `DailyLoadScriptTest`(16 — 점검 다섯의 아홉 경우(HPA 실험 표시 포함) · 무해한 상태 · 멈춤 두 번과 ack · 도구 실패 · 같은 날 건너뜀 · 타이머 · 운영 읽기 모드), `LoadK6ScriptTest` +2(daily 읽기만 · probe · 비율 · abortOnFail / 운영 묵음은 지연만 · 길이 고정 · 흉내 필수) · k6-job 의 `*.txt`, promtool `SloRulesPromtoolTest` +1(컨테이너). 변이: 점검 넷 · ack · 시각 이어받기 · 숫자 덮어쓰기 · PROD_READONLY · 묵음 · 흉내 · `*.txt` 를 하나씩 되돌려 실패를 확인.
