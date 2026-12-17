# kafka-ha — 공용 Kafka 브로커 겸 KRaft 컨트롤러 셋 (docs/126)

k8s/90 의 `kafka`(Deployment 하나 · PVC `kafka-data` · Service `kafka`)는 그대로 두고, 이 파일을 **그 옆에** 띄운 뒤
`ops/78` 의 단계로 옮긴다(docs/126 §4-2 K0 ~ K7). 모든 객체가 `ecommerce.io/infra: kafka-ha` — `ops/78` 은 그 라벨로만 비교 · 적용한다.

- `kafka-ha.yaml`
  - StatefulSet `kafka-ha-a`(Ampere) · `kafka-ha-d`(데이터 노드) · `kafka-ha-s`(상태 노드) — 브로커 겸 컨트롤러 하나씩, node.id 1 · 2 · 3, 파드마다 PVC 10Gi
  - 헤드리스 Service `kafka-ha`(9092 client · 9093 controller, 준비 전에도 이름이 풀린다) — 정족수 · 광고 주소는 `kafka-ha-<x>-0.kafka-ha.kafka.svc.cluster.local`
  - 복제 기본값: `default.replication.factor=3` · `min.insync.replicas=2` · 오프셋 · 트랜잭션 로그 RF 3 · 자동 생성 끔 · unclean 끔
  - 이미지는 옛 브로커와 같은 판(`cp-kafka:7.6.1`), CLUSTER_ID 는 옛 것과 다르다
  - 브로커 쪽 지표는 아직 없다 — '브로커 없음' 은 앱 쪽 경보 `KafkaUnreachable` 이 본다(수집 포트는 B-119 가드부터, docs/126 §4-1 ⑤)

**kustomization.yaml 이 없다** — `kubectl apply -k` 하지 않는다(가드 `KafkaHaManifestTest`). 클라이언트 주소(`KAFKA_URL`)는 이 파일이 아니라
전환 커밋(K4)에서 `k8s/10` 을 세 이름으로 바꾼다.
