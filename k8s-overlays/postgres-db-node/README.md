# postgres-db-node — 주 DB 를 DB 노드로 옮긴 뒤의 k8s/90 postgres (docs/114 §4-6)

k8s/90 의 postgres 블록(Namespace · ConfigMap pg-init · Deployment · Service · CronJob wal-archive-prune)은 새 클러스터(ops/13)용 옛 모양이다 —
Ampere · `pg-data` · `pg-wal-archive` · 상한 3Gi. 2026-12-08 `ops/74 run` 뒤 운영의 주 DB 는 DB 노드 · `pg-db-data` · `pg-db-wal-archive` · 12Gi 이므로,
그 블록을 그대로 apply 하면 **옛 노드 · 옛 PVC(= 옛 데이터)로 돌아간다**. 이 디렉터리의 패치가 그 블록을 지금의 모양으로 바꾼다.

- `patch-postgres.yaml` — Deployment: 노드 · 테인트 허용 `ecommerce.io/db` · `shared_buffers=4GB` · `effective_cache_size=10GB` · 요청 500m / 6Gi · 상한 12Gi · `/dev/shm` 1Gi · PVC 둘.
  값은 `ops/74` 의 기본값(전환 때 넣은 값)과 같다 — 시험 `PgSwitchoverScriptTest.overlayMatchesSwitchoverDefaults` 가 맞춰 본다.
- `patch-wal-archive-prune.yaml` — 정리 CronJob 의 PVC = `pg-db-wal-archive`(`ACTION=prune ./ops/29` 가 운영에 넣은 것과 같다).
- `patch-delete-pg-data.yaml` · `patch-delete-pg-wal-archive.yaml` — 옛 PVC 는 내지 않는다(2026-12-09 지움).
- PVC `pg-db-data` · `pg-db-wal-archive` 는 k8s/92 의 것이다 — 여기서 만들지 않는다.

**kustomization.yaml 이 없다**(k8s/90 이 이 디렉터리 밖 — kustomize 의 로드 제한). `kubectl apply -k` 하지 않는다. 그리기 · 비교 · 적용은 `ops/74` 만:

```bash
./ops/74-pg-switchover.sh render           # 그리기만
./ops/74-pg-switchover.sh diff             # ↔ 클러스터(ecommerce.io/infra=postgres) — 2026-12-09 운영: 차이 없음
./ops/74-pg-switchover.sh apply-manifest   # 승격 뒤에만 · 백업 창 밖 · 차이를 보이고 묻는다 — 그 라벨만
```

실습은 이 덧씌우기를 쓰지 않는다 — 실습의 주 DB 노드 전환은 docs/114 §6-1 의 ⚠️ 를 본다.

[JA] 主 DB を DB ノードへ移した後の k8s/90 postgres。k8s/90 のブロックをそのまま apply すると旧ノード・旧 PVC(旧データ)に戻る — このパッチが今の形に替える。
値は ops/74 の既定値と同じ(試験が照合)。kustomization.yaml は無い — 描画・比較・適用は `ops/74 render | diff | apply-manifest` だけ。
