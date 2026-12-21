# PostgreSQL 16 (alpine · musl) + pgvector — docs/103 단계 2(하이브리드 검색) · docs/125(CloudNativePG).
# [JA] PostgreSQL 16 (alpine · musl) + pgvector — docs/103 段階 2 · docs/125。
#
# ⭐ 왜 pgvector 공식 이미지(debian · glibc)가 아니라 지금 이미지에 얹나
#   지금 DB 의 정렬은 전부 libc `en_US.utf8` 이고 musl 은 이를 바이트 순서로 정렬한다. glibc 이미지로 물리 복제 · 복원하면
#   text btree 인덱스의 순서가 어긋난다 — 실습 측정(2026-12-21, docs/125 §10): product.slug 이웃 쌍의 0.74% · product.name 1.3% 가 뒤집힘.
#   같은 베이스(같은 다이제스트)에 확장만 더하면 데이터 파일 · 정렬이 그대로라 REINDEX 없이 이미지만 바꿀 수 있다.
# [JA] 公式 pgvector イメージ(glibc)にすると musl のバイト順と照合順序がずれ、text の btree インデックスが壊れる(実測 0.74% · 1.3%)。
#      同じベースに拡張だけ足せば REINDEX なしで差し替えられる。
#
# 🔴 고정: 베이스는 지금 운영 · 실습과 같은 다이제스트(멀티 아키텍처 목록), pgvector 는 태그 + 커밋. 바꾸는 것은 이 줄들을 고치는 커밋이다.
#    OPTFLAGS 는 비워 둔다(pgvector 1.0 의 기본) — -march=native 로 빌드하면 빌드한 CPU 에서만 돈다(실습 x86 · 운영 ARM).
# [JA] ベースは本番 · 実習と同じダイジェスト、pgvector はタグ + コミットで固定。OPTFLAGS は空(移植性 — x86 と ARM)。
#
# 빌드(두 아키텍처): docker buildx build --platform linux/amd64,linux/arm64 -t <레지스트리>/postgres:16-alpine-pgvector-1.0.0 postgres-ha/pgvector
ARG BASE=mirror.gcr.io/postgres:16-alpine@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d

FROM ${BASE} AS build
ARG PGVECTOR_TAG=v1.0.0
ARG PGVECTOR_COMMIT=5ffa949c3f286ec8fe3b37ec4c17dd24d2522afc
# 공식 alpine 이미지는 --with-llvm 으로 빌드돼 PGXS 가 비트코드(clang)를 만들려 한다 — with_llvm=no 로 끈다(JIT 인라인용일 뿐).
# [JA] PGXS が clang でビットコードを作ろうとするので with_llvm=no で止める(JIT のインライン用だけ)。
RUN apk add --no-cache build-base git \
 && git clone --depth 1 --branch "$PGVECTOR_TAG" https://github.com/pgvector/pgvector.git /src \
 && test "$(git -C /src rev-parse HEAD)" = "$PGVECTOR_COMMIT" \
 && make -C /src with_llvm=no OPTFLAGS="" -j"$(nproc)" \
 && make -C /src with_llvm=no install DESTDIR=/out

FROM ${BASE}
COPY --from=build /out/usr/local/ /usr/local/
