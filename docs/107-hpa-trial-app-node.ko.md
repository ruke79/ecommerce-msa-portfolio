# 107. HPA 실험 — 앱 노드를 켠 동안만 전 서비스 HPA

> 2026-11-29 정함(사용자): 처리량 · 지연을 많이 고친 지금이 HPA 를 실제로 돌려 볼 때다. 성능 수치보다 **HPA · PDB 가 실제로 동작하는 것**을 본다.
> 데이터 노드는 스탠바이 전용 그대로 두고, **새 앱 노드(OCI A1 4 OCPU / 24GB)** 를 같은 VCN 에 붙여 실험할 때만 켠다.
> 도구 `ops/68-hpa-trial.sh` · 매니페스트 `k8s/70-autoscaling.yaml` · 가드 `AutoscalingManifestTest` · 시험 `HpaTrialScriptTest`.

## 1. 왜 새 노드인가 — 막는 것은 CPU requests

스케줄러와 HPA 는 실제 사용량이 아니라 **requests** 를 본다(HPA 의 70% 도 requests 의 70%).

| | CPU requests | 메모리 requests |
|---|---|---|
| 지금 운영(Ampere 4 OCPU · 거의 모두 1개) | 약 3.8 ~ 4.0 — **거의 가득** | 약 6 ~ 7Gi / 24G |
| 전 서비스 HPA 최소 2(k8s/70 — 11개 대상, chat 은 최소 1) | +약 2.5 → Ampere 한 대로는 **Pending** | +약 3.9Gi — 들어간다 |
| 최대 3 까지 | +약 5.5 | +약 8Gi |

- 메모리가 아니라 CPU 가 모자란다. 관측 스택(Docker 의 Prometheus · Loki · Jaeger 2G · Grafana)은 k8s requests 밖에서 노드 메모리를 쓴다.
- **데이터 노드**(2 OCPU / 12GB)는 테인트 `ecommerce.io/data` 로 스탠바이만 — 앱 자리가 아니다. 겸용은 2026-11-29 검토 뒤 고르지 않았다(최소 2 가 들어가지 않고, 승격 때 DB 와 같은 2 OCPU 를 나눈다).
- **집 노드**는 kubelet(10250)이 서버에서 닿지 않아 `kubectl top` 이 `<unknown>` — HPA 가 그 노드의 파드를 판단하지 못한다. frontend(집 노드 허용)의 세 번째 파드가 그리로 가면 HPA 는 그 파드의 지표 없이 계산한다(늘릴 때는 0%, 줄일 때는 100% 로 본다 — 보수적).
- 새 앱 노드 4 OCPU 를 더하면 Ampere 4 + 앱 노드 4 = 8 OCPU — 최소 2(약 6.5)는 여유 있게, 최대 3(약 9.5)은 일부 Pending(그것도 관찰 대상).

## 2. 비용 — 켠 시간만

- OCI 는 VM 의 OCPU · 메모리를 **초 단위로 실행 중일 때만** 청구한다(최소 1분). **정지(Stop)한 A1 VM 은 청구하지 않는다.**
- 정지해도 **부트 볼륨은 청구**된다 — Always Free 의 블록 스토리지 합계 200GB 안이면 0. 지울 때(Terminate) 부트 볼륨을 남기는 선택지가 있으니 확인한다.
- A1 공시가(대략 — 공식 가격표 · Cost Estimator 로 확인): OCPU 시간당 $0.01 · GB 시간당 $0.0015 → 4 OCPU / 24GB 는 시간당 약 $0.076, 한 달 내내 켜면 약 $55. 실험이 하루 몇 시간이면 몇 달러.
- ⚠️ 무료 한도는 2 OCPU / 12GB(docs/31) — 운영 Ampere(4 / 24)와 데이터 노드(2 / 12)만으로 이미 넘는다. 계정이 PAYG 인지 · 지금 청구가 나오는지 콘솔 Billing 에서 먼저 본다. **Budget 알림**($10 · $30 · $60 처럼)을 걸고 시작한다(docs/33 §②).
  - 2026-11-29 확인(사용자): 계정은 **PAYG**(Billing → Upgrade and Manage Payment). 11-20 ~ 29 실제 청구 **$2.33**(Ampere 4/24 + 데이터 노드 2/12 를 켠 채) — 위 '무료 한도 2 / 12' 와는 잘 맞지 않는다(그 한도면 데이터 노드만으로 열흘에 수 달러를 넘는다). A1 의 Always Free 몫과 단가는 OCI 원문으로 확인할 때까지 '확인 필요' — Cost Analysis 의 서비스별 금액으로 본다.
- 매일 트래픽 시험(ops/70, 20:00 UTC)은 `hpa-trial` 표시가 있으면 스스로 건너뛴다(docs/106 §8) — 실험을 그 시간에 해도 겹치지 않는다.

## 3. 처음 한 번 — 앱 노드 만들기 · 붙이기

1. OCI 콘솔: 데이터 노드와 **같은 VCN · 서브넷 · 보안 목록**(노드 사이 통신 · kubelet 10250 · WireGuard 51820 이 이미 열려 있다)에 A1.Flex 4 OCPU / 24GB, Ubuntu arm64, 부트 볼륨은 작게(합계 200GB 안).
2. Ampere(서버)에서 조인 파일 — 토큰은 화면에 나오지 않는다(0600 파일):
   ```bash
   ./ops/45-multinode.sh join-file --server-url https://<Ampere 사설 IP>:6443 --node-ip <앱 노드 사설 IP> --role app --out /tmp/join-app.sh
   ```
   파일을 앱 노드로 옮겨 실행하고 **지운다**(토큰 = 클러스터의 Secret 을 읽을 수 있는 권한).
3. Ampere 에서:
   ```bash
   ./ops/45-multinode.sh prepare <앱 노드> --role app
   ./ops/45-multinode.sh check
   kubectl top node                              # 앱 노드에 숫자가 나와야 한다(<unknown> 이면 10250 이 안 닿는다)
   ```
4. (선택) 나가는 연결 정책을 다시 펼친다 — `ops/35` 는 적용할 때의 노드 IP 로 `__NODE_IP__` 를 펼친다: `./ops/35-network-policy.sh egress-apply`.
   ⚠️ 그래도 앱 노드 파드의 **추적은 빠진다** — 파드는 자기 노드(HOST_IP)의 4318 로 보내는데 수집기(관측 스택)는 Ampere 에만 있다. 데이터 노드 · 집 노드와 같은 한계다(요청 실패는 아니다 — 내보내기만 버린다).

## 4. 실험 한 번 — 켜기 → 재기 → 끄기

```bash
# OCI 콘솔에서 앱 노드 Start → Ready 까지 1 ~ 2분
./ops/68-hpa-trial.sh check        # 앱 노드 Ready · 테인트 없음 · 지표 · CPU 자리 표(바꾸지 않는다)
./ops/68-hpa-trial.sh up           # uncordon → 점검 → 표시(ConfigMap hpa-trial) → k8s/70 적용 → 최소 개수 대기 → 노드마다 파드 수
```

재기(예):
- `kubectl -n ecommerce get hpa -w` 로 지켜보며 클러스터 안 부하 — `PROD_READONLY=1 K6=ops/tools/k6-job.sh … ./ops/53-load-k6.sh ceiling browse`(docs/91 §4-2, 02:45 ~ 05:15 UTC 거절 · 도착률 상한).
- 늘어나는 시점(behavior: 60초 지켜본 뒤 하나씩) · 줄어드는 시점(5분 뒤 2분에 하나씩) · 늘어난 파드의 노드(topologySpread — `../multinode`).
- PDB: `kubectl drain <앱 노드> --ignore-daemonsets --delete-emptydir-data --dry-run=server` 가 아니라 실제 drain 한 번 — 2개짜리는 하나씩만 축출되는지, 사이트 200 이 이어지는지(`ops/28` 의 스모크 꼴 · 바깥 탐침).
- 결과는 docs/91 §4-1(천장 표)에 '앱 노드 + HPA' 줄로.

실험 중의 배포는 **`ops/28` 그대로** 한다 — 표시(ConfigMap `hpa-trial`)를 보면 k8s/70 을 다시 맞추고, HPA 대상의 replicas 를 **지금 값으로 고정**한다. local 오버레이의 `replicas: 1` 을 그대로 적으면 배포마다 늘어난 파드가 지워졌다 다시 뜨고, prod 오버레이처럼 replicas 를 지우면 `kubectl apply` 가 지난 적용 기록과 비교해 그 필드를 지워 첫 배포 한 번은 1 이 된다 — 둘 다 피한다.

```bash
./ops/68-hpa-trial.sh down         # 아래 순서 → 끝에 'OCI 콘솔에서 Stop' 안내
# OCI 콘솔에서 앱 노드 Stop
```

`down` 의 순서 — 하나라도 바뀌면 사이트가 끊긴다(시험 `HpaTrialScriptTest` 가 순서를 본다):

| 순서 | 하는 일 | 빠지면 |
|---|---|---|
| ① cordon | 앱 노드에 새 파드가 가지 않게 | 아래 재배치가 다시 앱 노드로 간다 |
| ② HPA 삭제(PDB 는 남김) | 줄여도 되돌리지 않게 | 줄이면 15초 뒤 HPA 가 되올린다 |
| ③ 앱 노드 파드에 `pod-deletion-cost=-1000` → 오버레이 개수로 줄임 | 늘어난 파드(대개 앱 노드)부터 지운다 | Ampere 쪽이 지워지고 앱 노드 쪽이 남는다 |
| ④ 그래도 앱 노드에 남은 Deployment 는 `rollout restart` | 실험 중 재시작으로 옮겨 간 1개짜리(eureka 등)를 끊김 없이 Ampere 로 | drain 의 축출이 1개짜리를 끊는다(JVM 기동 동안) |
| ⑤ drain | 남은 것(DaemonSet 밖)을 비운다 | 정지하면 5분 동안 NotReady 파드로 요청 실패 |
| ⑥ PDB · 표시 삭제 | 실험 전 상태(운영 local 에는 HPA · PDB 가 없다) | 표시가 남으면 다음 `ops/28` 이 HPA 를 되살린다 |

- `Recreate` Deployment(postgres 등)는 ④ 에서 재시작하지 않는다 — 앱 노드에 있으면 안 되는 것이라 경고만 한다.
- 표시 없이 `down` 은 거절한다(prod 오버레이처럼 HPA 가 본래 있는 클러스터의 HPA 를 지우지 않게). 꼭 해야 하면 `FORCE=1`.

## 5. 바뀐 것(2026-11-29)

- `k8s/70`: 모든 HPA 에 `behavior` — 늘리기 60초 지켜본 뒤 1개씩(60초마다) · 줄이기 300초 지켜본 뒤 1개씩(120초마다). requests 250m 의 70% 는 175m 라 JVM 기동 · 캐시 데우기만으로 넘었다. chat-service PDB 가 두 번 적혀 있던 것을 하나로(가드: 같은 종류 · 이름 금지, HPA 대상마다 같은 이름의 PDB 하나, eureka · config · saga-projection 제외).
- `ops/28`: 표시(`hpa-trial`)가 있으면 local 에서도 k8s/70 을 적용하고 HPA 대상 replicas 를 지금 값으로 고정(`hpa_replica_pins` — prod 는 건드리지 않는다). `APPLY_HPA=1` 도 같은 고정.
- `ops/68-hpa-trial.sh`: check · up · status · down.

## 6. 되돌리기 · 그만두기

- 한 번의 실험을 끝내기: `ops/68 down` → Stop.
- 앱 노드를 영영 없애기: `ops/68 down` → `./ops/45-multinode.sh remove <앱 노드>` → OCI 에서 Terminate(부트 볼륨도 지우기 선택).
- 남은 것 확인: `kubectl -n ecommerce get hpa,pdb`(비어야 한다) · `kubectl -n ecommerce get configmap hpa-trial`(없어야 한다).
