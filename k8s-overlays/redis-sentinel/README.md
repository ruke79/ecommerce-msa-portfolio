# redis-sentinel — 공용 Redis 주 하나 + 복제 하나 + Sentinel 셋 (docs/119)

k8s/90 의 `redis`(Deployment 하나 · PVC `redis-data`)는 새 클러스터(ops/13)용으로 그대로 두고, 운영은 이 파일을 **그 옆에** 띄운 뒤
`ops/75` 의 단계로 옮긴다. 모든 객체가 `ecommerce.io/infra: redis-ha` — `ops/75` 는 그 라벨로만 비교 · 적용한다.

- `redis-sentinel.yaml`
  - StatefulSet `redis-ha-a`(Ampere) · `redis-ha-s`(상태 노드) — Redis 하나씩, 파드마다 PVC 2Gi · AOF · 옛 redis 와 같은 비밀번호(`requirepass` = `masterauth`) · `maxmemory`
  - StatefulSet `redis-sentinel-a`(Ampere 둘) · `redis-sentinel-s`(상태 노드 하나) — 정족수 2, 설정은 메모리(emptyDir)
  - ConfigMap `redis-ha-scripts` — `sentinel-init.sh`(뜰 때마다 지금의 주를 찾음) · `redis-start.sh`(주가 자기가 아니면 처음부터 복제로)
  - 헤드리스 Service `redis-ha` · `redis-sentinel`, 지표 에이전트의 읽기 권한(Role · RoleBinding)
  - 파드마다 `redis_exporter`(포트 이름 `metrics`, 9121) — 에이전트 작업 `redis-ha` · `redis-sentinel`, 경보 묶음 `redis-ha`

**kustomization.yaml 이 없다** — `kubectl apply -k` 하지 않는다. 순서(docs/119 §6):

```bash
./ops/75-redis-sentinel.sh diff             # ↔ 클러스터(그 라벨만)
./ops/75-redis-sentinel.sh apply-manifest   # 묻고 적용 — Sentinel 은 전환 표지가 생길 때까지 Init 에서 기다린다
./ops/75-redis-sentinel.sh seed             # a-0 ← 옛 redis, s-0 ← a-0 (손님 영향 없음)
./ops/75-redis-sentinel.sh status           # 키 수 · 오프셋이 같아지면
./ops/75-redis-sentinel.sh cutover          # 창에서만 — 쓰기 멈춤 → 따라잡음 → a-0 주 · 표지 → 옛 redis 를 복제로(후보 제외)
# → k8s/10 에 SPRING_DATA_REDIS_SENTINEL_* (cutover 가 값을 알린다) → ./ops/28-deploy.sh local --config-only --restart …
./ops/75-redis-sentinel.sh rollback         # 되돌림 — Sentinel 0 → 옛 redis 를 주로
./ops/75-redis-sentinel.sh failback         # 주가 상태 노드일 때 Ampere 로(조용한 시간)
```

⚠️ `rollout restart` 뒤에 `apply-manifest` 를 하면 그 재시작 주석이 걷혀 Redis 파드가 한 번 더 롤링된다(전환 뒤면 Sentinel 전환이 한 번 더).

실습(2026-12-16, 실습 클러스터 — 노드 하나에 `ecommerce.io/state=true` 라벨만): 주 멈춤(`DEBUG SLEEP`) → 전환 6.6초 · Sentinel 셋을
한꺼번에 다시 띄움 · 모두 0 에서 다시 띄움 → 지금의 주를 찾음 · 주 파드 재시작 중 쓰기 90번 → 잃은 쓰기 0(한 번은 READONLY 로 드러남) ·
`ops/75` seed → cutover(3초) → 주 멈춤 → failback → rollback. 경위는 docs/119 §10-1.

[JA] 共用 Redis 主 1 + 複製 1 + Sentinel 3。k8s/90 の redis はそのまま、その横に立てて ops/75 の段階で移す。kustomization.yaml は無い —
比較 · 適用 · 移行は `ops/75 diff | apply-manifest | seed | status | cutover | rollback | failback` だけ。
