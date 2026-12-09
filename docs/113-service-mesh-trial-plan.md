# 113. サービスメッシュの実習比較 — 計画（まず Linkerd、次の候補は Istio ambient）

> 状態（2026-12-06）: **決定 · 道具は完成 · 実習での実行が残る**。決めたこと（ユーザー）: **まず Linkerd · P3 は P2 の結果を見てから · 残りは優先順位の順**（§8）。道具 `ops/73-mesh-trial.sh` · 実習ポリシー `ops/mesh/linkerd-lab-policy.yaml` · 試験 `MeshTrialScriptTest`（6、変異三つ）。本番にはサービスメッシュがなく、この計画は**実習クラスタでだけ**測って比べる（ops/73 は本番なら拒否）。本番に入れるかは測定のあとユーザーが決める。
> 根拠: メッシュの代わりにアプリがしていること — サービスごとの証明書（B-121、[docs/57 §27](57-remaining-priorities.md)）· 内部呼び出しの身元（[docs/57 §16](57-remaining-priorities.md)）· NetworkPolicy（B-117 · B-119）· リトライ · サーキット（B-99 · [docs/101](101-feign-circuit-breakers.md)）。メッシュを「選択肢」としてだけ書いてある所: `k8s/41-catalog-service.yaml` のコメント · [docs/27](27-security-review.md) · [docs/87](87-aws-at-scale.md)。

---

## 0. 要約

- **今**: メッシュはない。mTLS · 身元 · リトライ · サーキット · トラフィック制御 · 観測を、Spring のコードと Kubernetes の基本機能（NetworkPolicy · Service）で一つずつ作ってある。
- **なぜ測るか**: その仕組みが Java のコード · 設定 · マニフェストに散らばっている。サービスが増えたり Java 以外のサービスが入ったりすると、同じ仕組みをまた作る必要がある。メッシュはこれを一か所（プロキシ · 制御プレーン）にまとめる。
- **何を測るか**: ① サイドカーの費用（遅延 · CPU · メモリ）② アプリ側の仕組みをメッシュに渡せる範囲（特に mTLS · 身元）③ 運用の複雑さ（導入 · 更新 · 障害の切り分け）。
- **順序**: 基準値 → Linkerd を**アプリの TLS のまま**載せて費用だけ → 一組で**アプリの TLS をメッシュに渡して**移行できるか → 判断。Istio ambient は Linkerd の結果を見て選ぶ。
- **本番は変わらない** — この文書のすべての段階は実習クラスタ（docs/92 §1）でだけ行う。

## 1. メッシュがすることと、今のこのシステムのやり方

| メッシュがすること | 今（アプリ · Kubernetes） | メッシュに渡すと |
|---|---|---|
| サービス間 mTLS | サービスごとの cert-manager 証明書（90 日 · Reloader で再起動、B-121）· サーバーはクライアント証明書を要求（`SERVER_SSL_CLIENT_AUTH=want`）· 自前の CA | プロキシが自動で（身元 = ServiceAccount）— 証明書 · キーストア · パスワード交換（ops/59）の手作業が減る |
| 呼び出し元の身元 | `InternalCallerFilter` がサーブレットのクライアント証明書（`jakarta.servlet.request.X509Certificate`）を読んで判定 · gRPC は `InternalCallerGrpcInterceptor` · `ops/37` で点検（enforce） | プロキシが確かめた身元をヘッダーで（Linkerd `l5d-client-id`）— **アプリの TLS を止めて平文 HTTP にしないと**プロキシはリクエストを見られない（§3-1） |
| リトライ · タイムアウト · サーキット | ゲートウェイの Retry（B-99）· ルートごとのサーキット · 検索バルクヘッド · Feign サーキット（docs/101） | プロキシのポリシー（HTTPRoute のリトライ · タイムアウト）。サーキット · バルクヘッドのようなアプリの意味（検索だけ別 · フォールバック）はアプリに残る |
| アクセス制御 | NetworkPolicy（入り k8s/95 · 出 k8s/97）、kube-router が執行 | メッシュの認可ポリシー（身元ベース）— L3/L4 の NetworkPolicy はそのまま残す（二重） |
| 負荷分散 | Eureka + Service（kube-proxy — 接続単位） | リクエスト単位の分散（HTTP/2 · gRPC で差が出る — order → catalog の在庫予約 gRPC 9095） |
| 観測 | OTel Collector → Jaeger · metrics-agent → Prometheus · SLO 警報 | プロキシの指標（成功率 · 遅延 · リクエスト数）が言語に関係なく出る。アプリのトレースはそのまま |

## 2. 候補

| 候補 | 長所 | このシステムでの心配 |
|---|---|---|
| **Linkerd**（まず） | サイドカーが軽い（Rust のプロキシ）· 自動 mTLS · 設定が少ない · arm64 イメージ | オープンソース版は edge リリースだけ公開（stable は配布元の版 — **導入時に版 · ライセンスを確かめてこの文書に書く**）· サイドカーが Pod ごとに一つ |
| Istio ambient（次） | サイドカーなし — ノードごとの ztunnel（L4 mTLS）、L7 は必要な所だけ waypoint | 構成要素が多い · 単一ノードでの制御プレーンの資源 · 版の確認が必要 |
| Cilium（保留） | eBPF · サイドカーなし | k3s の flannel · kube-router を置き換える必要がある — ネットワーク全体の交換になり、この比較の範囲外 |

## 3. このシステム特有の落とし穴

### 3-1. アプリがすでに TLS で話している — メッシュはその中を見られない

サービス間の呼び出しはすべて HTTPS（サービスごとの証明書）。メッシュをそのまま載せると、プロキシは**TLS を開けない TCP** として扱う — mTLS が二重（アプリ TLS の上にメッシュ mTLS）になり、リトライ · リクエスト単位の分散 · リクエスト指標といった L7 の機能は使えない。メッシュの利点を全部使うには、アプリの TLS を止め（平文 HTTP）、メッシュの mTLS に任せ、`InternalCallerFilter` の身元判定をプロキシが入れるヘッダーに変える必要がある — ガード B-121（サーバー証明書）· B-86（Eureka クライアント TLS）· `ServerCertificateGuardTest` が「アプリの TLS があること」を守っているので、そのガードの意味も一緒に変わる。**だから段階を分ける**: P1 はアプリ TLS のまま（費用だけ）、P3 は一組だけアプリ TLS をメッシュへ。

### 3-2. そのほかに見ること

- **TCP のインフラ**: PostgreSQL（自前の ssl）· Redis（TLS）· Kafka · Mongo Atlas — プロキシがプロトコルを読み違えると接続が遅れたり壊れたりする。該当ポートはプロキシを通さないよう（Linkerd `config.linkerd.io/skip-outbound-ports` · opaque ports）最初から書いておく。
- **長い接続**: chat の SockJS/STOMP · notification の SSE · ゲートウェイの keep-alive 上限 1000（H2）— プロキシのタイムアウト · 接続の再利用と食い違わないか。
- **gRPC 9095**（order → catalog の在庫予約、アプリ TLS）— P1 では opaque、P3 の対象に入れるか決める。
- **管理ポート 9180 · 指標エージェント**: actuator は管理ポート（B-119）· 入りのポリシーは metrics-agent だけ許可 — プロキシが入ってもプローブ · 収集ができるか。
- **NetworkPolicy のポート制限が 4143 一つにまとまる（2026-12-06 道具を作る中で確認）**: メッシュ内の呼び出しは相手の元のポートではなくプロキシ入口 4143 へ行く。だから k8s/95（同じ名前空間はアプリポートだけ）のままだと塞がれ、4143 を開けると（実習ポリシー `ops/mesh`）その Pod はサーバープロキシを通って 9180 にも届く — 「9180 は metrics-agent だけ」のようなポート単位の制限が消える。k8s/97 の「クラスタ内だけ」グループは linkerd 名前空間（制御プレーン 8080 · 8086 · 8090）にも届かない。本番に入れるなら、ポート制限を Linkerd の認可ポリシー（Server · AuthorizationPolicy）に移す必要がある — §6 の「残る」を見直す。
- **出口のポリシー（k8s/97）**: プロキシ init の iptables と kube-router のポリシーが一緒に動いたとき、許可 · 遮断がそのままか — メッシュ注入のあとに `ops/35 egress-apply` の叩きをもう一度。
- **資源**: 本番 Ampere は CPU requests がほぼ埋まっている（docs/107 §1）。サイドカーの requests × Pod 数（Java Deployment 13 + frontend · レプリカ）が残りの枠を超えるなら、本番適用はアプリノードなしでは不可 — P2 の表がこの判断の根拠になる。
- **3 ノード以上**: 自宅のリモートノード（frontend）· データノード · アプリノード（HPA 実験）— 制御プレーン · ztunnel の置き場所とノード間の遅延。
- **Eureka**: レプリカが同じ Service 名で登録される（`k8s/41` のコメント）— メッシュの中でも Service を通るのでそのまま捕まる。ただし Eureka サーバー自身のピア複製（自分の Service アドレス、B-86 · `PeerSelfReplicationTest`）がプロキシを通っても同じか見る。

## 4. 段階

| 段階 | 何を | 終わりの基準 |
|---|---|---|
| **P0 基準値** | メッシュなしで実習で `ops/53 ceiling browse` · `ceiling order`（同じデータ · 同じ Pod 数 — `ops/53 replicas load 3`）+ 休止状態の資源（`kubectl top`） | §5 の表の「メッシュなし」行 |
| **P1 Linkerd を載せる（アプリ TLS のまま）** | 制御プレーンの導入（版を固定）→ `ecommerce` 名前空間に注入 → TCP インフラのポートを除外 → 全サービス再起動 → スモーク（`ops/06`）· `ops/37` · 指標 11 up · `ops/35` の叩き | 全 Pod Ready · スモーク · mTLS 点検 · ポリシー点検がメッシュなしのときと同じ |
| **P2 費用の測定** | P0 と同じコマンドでもう一度 — 遅延（p50 · p99）· 天井の段 · CPU · メモリ（アプリ + プロキシ + 制御プレーン） | §5 の表の「Linkerd（アプリ TLS）」行 · サイドカー requests の合計 |
| **P3 アプリ TLS をメッシュへ（一組）** | cart → catalog の一組だけ: 二つのサービスのアプリ TLS を止める（実習オーバーレイ）· catalog が `l5d-client-id` で呼び出し元を判定（試験用の分岐 — 本番コードに入れる前に設計レビュー）· メッシュのポリシーで cart だけ許可 | 身元判定が同じ結果（許可 · 拒否）· L7 の指標 · リトライが見える · その組の遅延の変化 |
| **P4 判断材料** | §5 · §6 の表を埋めて §8 の問いに答える | ユーザーの決定 |
| （任意）**P5 Istio ambient** | P1 〜 P2 を ambient で（サイドカーの代わりに ztunnel） | 同じ表に一行足す |

戻し方: 名前空間の注入アノテーションを外して再起動 → 制御プレーンを削除（`linkerd uninstall`）。実習だけなのでデータへの影響はない。

### 4-1. コマンド（ops/73 — 実習の kubeconfig で）

```bash
export LINKERD_VERSION=<導入した版>                # 版を固定 — CLI の版と違えば拒否
./ops/73-mesh-trial.sh check                      # P1 の前: 実習か · 版 · linkerd check --pre
./ops/73-mesh-trial.sh snapshot p0-idle           # P0: メッシュなしの休止時の資源 → ~/loadtest/mesh/p0-idle.tsv
#   P0 の負荷: ops/53 ceiling browse · ceiling order（同じデータ · ops/53 replicas load 3）、途中で snapshot p0-browse
./ops/73-mesh-trial.sh install                    # P1: 制御プレーン
./ops/73-mesh-trial.sh inject                     # P1: 実習ポリシー → 注入 → 再起動
./ops/73-mesh-trial.sh verify                     # P1: プロキシ数 · linkerd check --proxy → ops/06 · 37 · 35
./ops/73-mesh-trial.sh snapshot p1-idle           # P2: 同じ ops/53 コマンド + snapshot p2-browse · p2-order
./ops/73-mesh-trial.sh uninject                   # 戻す（ポリシーも消す）
./ops/73-mesh-trial.sh uninstall                  # プロキシが 0 のときだけ
```

プロキシを通さない外向きポート（既定）: 5432 PostgreSQL · 6379 Redis · 9092 · 9093 Kafka · 27017 Mongo · 9200 ES · 25 · 465 · 587 メール（サーバーが先に話す）· 4317 · 4318 OTel — `SKIP_OUTBOUND` で変える。

## 5. 測るもの（表の枠）

| 構成 | browse 天井（段 · リクエスト/秒） | browse p99 | order p99 | Pod CPU 合計（休止 / 負荷） | メモリ合計 | 制御プレーンの資源 |
|---|---|---|---|---|---|---|
| メッシュなし | | | | | | — |
| Linkerd（アプリ TLS のまま） | | | | | | |
| Linkerd（cart → catalog 平文 + メッシュ mTLS） | | | | | | |
| （任意）Istio ambient | | | | | | |

同じ時間帯 · 同じデータ · 同じ Pod 数で、回ごとに `flush-cache`（docs/83 §2.9 の雑音三つを避ける）。

## 6. 渡せるもの · 残るもの（P3 のあと埋める）

| アプリ側の仕組み | メッシュに渡す | 根拠 |
|---|---|---|
| サービス証明書 · キーストア · パスワード交換（ops/38 · 39 · 59） | | |
| `InternalCallerFilter` · gRPC インターセプター | | |
| ゲートウェイの Retry（B-99） | | |
| Feign サーキット（docs/101）· 検索バルクヘッド | 残る（アプリの意味 — フォールバック · 検索だけ別） | |
| NetworkPolicy | 残る（L3/L4 の二重） | |

## 7. 成功 · 中止の基準（先に決める）

- **中止**: P1 でスモーク · `ops/37` · ポリシー点検のどれかがメッシュなしのときと違い、原因を一日以内に見つけられない · インフラの TCP（PostgreSQL · Kafka）で接続エラー。
- **費用が許容できる**: P2 で browse p99 の増加 ≤ 10% · 天井の段の低下 ≤ 1 段 · サイドカー requests の合計が本番 Ampere の残り CPU 枠の中（でなければ「アプリノードがあるときだけ」と結論）。
- **移行する価値がある**: P3 で身元判定が同じで、§6 で消せるアプリの仕組み（証明書の手作業 · 身元フィルター）がはっきりしている。

## 8. 決めること（ユーザー）

1. 候補 — ✅ **まず Linkerd**（2026-12-06 ユーザー決定）。Istio ambient（P5）は Linkerd の結果を見てから。
2. P3 をするか — ✅ **あとで**（2026-12-06 ユーザー決定 — P2 の結果を見てから決め直す）。アプリ TLS をメッシュに渡すのは、ガード（B-86 · B-121）と運用手順（ops/38 · 39 · 59）を変える大きな移行。
3. 本番適用の有無 · 時期 — 測定の前にはしない。するならアプリノードと一緒に（資源）· ポート制限を認可ポリシーへ（§3-2）· デプロイ前バックアップ · 戻し方の手順を先に書く。

**進める順番（2026-12-06 ユーザー — 優先順位の順）**: ① 実習の準備 · P0 基準値 → ② Linkerd の版 · ライセンスの確認 → ③ P1（install · inject · verify、メッシュなしと同じ結果）→ ④ P2 費用の測定 → ⑤ §7 の基準で判断材料（P4）→ ⑥ そのあとで P3 · P5 を決める。

## 9. やることリスト（始めるとき）

- [x] 道具 — `ops/73-mesh-trial.sh` · `ops/mesh/linkerd-lab-policy.yaml`（注入 · 除外ポートは名前空間のアノテーションで — 本番オーバーレイ · ベースは触らない）· 試験 `MeshTrialScriptTest`（2026-12-06）
- [ ] ① 実習クラスタを起こす（docs/92 §1）· データ · Pod 数をそろえる → P0 基準値（`snapshot p0-*` + ops/53）→ §5 の一行目
- [ ] ② Linkerd の版 · ライセンスを確認 → この文書の §2 に書く · `LINKERD_VERSION`
- [ ] ③ P1 — `check` → `install` → `inject` → `verify` → ops/06 · 37 · 35
- [ ] ④ P2 — 同じ ops/53 コマンド + `snapshot p2-*` → §5 の二行目
- [ ] ⑤ P4 判断材料 — §7 の基準 · 結論を §0 の状態行に
- [ ] ⑥（あとで）P3 · P5 を決める
