# es-data-node — 운영 ES(데이터 노드)

k8s/90 의 ES 블록(Namespace · PVC · Deployment · Service) + 이 디렉터리의 패치 · 정책. 렌더 · 적용 · 계정은 `./ops/71-es-data-node.sh` 만(docs/112 §8 · §13-3).
`kubectl apply -k` 하지 않는다 — k8s/90 이 이 디렉터리 밖이라 kustomize 가 읽지 못하고, 통째로 apply 하면 다른 인프라가 원본으로 돌아간다(B-120).
