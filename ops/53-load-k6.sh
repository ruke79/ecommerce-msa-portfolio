#!/usr/bin/env bash
# 運用アクション 53 — k6 負荷シナリオ: 閲覧 · 注文 · 急増 (docs/83)
#
# ops/14(curl、GET 一つ)ではログイン → カート → 注文のような書き込み経路を測れない。このスクリプトは ops/k6/ のシナリオを
# 画面と同じ API · 同じヘッダーで回し、結果(要約 · その時のイメージの版 · 設定)を一つのフォルダーに残す — 直す前後を同じ条件で
# 比べるために。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/53-load-k6.sh browse                 # 非会員の閲覧: ホーム → カテゴリ一覧 → 商品詳細 (階段状の到着率)
#   ./ops/53-load-k6.sh order                  # デモユーザーのログイン → カート → チェックアウト → 注文 → 銀行振込の案内
#   ./ops/53-load-k6.sh spike                  # 閲覧を短く集中させ HPA が増える間のエラーを見る
#   ./ops/53-load-k6.sh smoke                  # 閲覧 · 注文を一回ずつ — 本測定の前に経路 · アカウント · データ · 証明書を確認
#   CLIENT_IPS=2000 ./ops/53-load-k6.sh daily  # 毎日のトラフィック試験(docs/106) — 読み取りだけ · 毎秒 20 · ウォームアップ 1 分 + 測定 9 分 · 5xx > 1% か p99 > 2 秒ならその場で止まる。
#                                              # 普通は ops/70-daily-load.sh run が呼ぶ(開始前点検 · 結果 · 指標)。本番は PROD_READONLY=1 で(下) — サイレンスは遅延アラートだけ
#   ./ops/53-load-k6.sh mixed                  # browse + ログインユーザーのレビュー書き込み(毎秒 REVIEW_RATE) — レビューごとに catalog の星評価更新(docs/83 §2.2)
#   PRODUCTS=… SPREAD=1 ./ops/53-load-k6.sh evict   # キャッシュの圧力でセッションが追い出されるか(docs/120 §8-1) — USERS 人ログイン → browse でキャッシュを膨らませる →
#                                              # 最後にセッションごとに更新(200 残る · 400 追い出し)。実習クラスタだけ、先に ./ops/76-cache-shards.sh repro prepare
#   ./ops/53-load-k6.sh contention             # 在庫競合: USERS 人が在庫 STOCK 個の一つの商品を同じ瞬間に注文 — 受理された注文 ≤ STOCK(docs/83 §2.3)
#   ADMIN_ID=<デモ番号> DELIVERY_STAGE=a|b|c|d ./ops/53-load-k6.sh delivery   # 配送トラフィック試験(docs/108) — 実習のみ。客が注文 · 入金案内、
#                                              # 運営者 VU(OPERATORS=2 · ops/30 で ROLE_ADMIN を与えたデモアカウント ADMIN_ID — 客の範囲外)が入金確認 ·
#                                              # シミュレーション送り状。段階 a 1件 · b 毎秒 1 · 30分 · c 毎秒 10 · 3分 · d 毎秒 RATE · COUNT 件(ポーラーの限界)。
#                                              # 開始前に ConfigMap DELIVERY_SIMULATED_ENABLED=true · 短い DELIVERY_SIMULATED_STEP_MS(60000) を確認する
#                                              # CARRIER=YAMATO|SAGAWA|JAPAN_POST なら 17TRACK アダプター → 模擬サーバー(carriermock on を先に, CARRIER_STEP_SECONDS=60)
#   ./ops/53-load-k6.sh paymock on [slow]|off|status   # slow — セッション照会の約 25% を 1 ~ 7秒に(order 読み取り上限 5秒 → 一部タイムアウト、再試行 · Webhook 再送を見る)
#                                              # 決済業者模擬サーバー(ops/pg-mock — WireMock)を起動し order-service の STRIPE_API_BASE_URL をそちらへ —
#                                              # 実習のみ。終われば off(アドレスを消し模擬サーバーを落とす)。実習 Stripe キー(sk_test_ · whsec_ — STRIPE_ENV_FILE)が必要
#   ./ops/53-load-k6.sh carriermock on [slow]|off|status   # 17TRACK 模擬サーバー(docs/108 §8-1) — delivery の 17TRACK アドレスを向け替える、送り状 CM-<epoch>-<段階秒>-… · CARRIER_RATE=ポッドあたり毎秒
#   ./ops/53-load-k6.sh payment                # カード決済負荷(docs/109 §1 ①) — 注文 → 決済セッション → 復帰 · Webhook(署名) · 同時 · 二回、別ウィンドウ · 誤った署名で揺さぶる、
#                                              # 一部返金。order-service が模擬サーバーを指す時のみ(Stripe を呼ばない)
#   ./ops/53-load-k6.sh payment-report <結果フォルダー>   # その回の模擬決済注文(cs_mock_) — 状態分布 · PAID 二回 · 決済されていないカード注文、問題があれば終了 1
#   ./ops/53-load-k6.sh delivery-report <結果フォルダー>   # その回の遅延を DB 時刻で: 入金確認 → 配送作成 · 送り状 → 注文 DISPATCHED ·
#                                              # 配達完了 → 注文 DELIVERED(p50 · p95 · 最大)、止まった注文(決済済みなのに配送無し等) · 遅れたポーリング · アウトボックス STARTED
#                                              # 止まった注文が減っている間は数え直す(配送の尾 — REPORT_SETTLE_SECONDS 300 · REPORT_SETTLE_STEP 15)
#   書き込みシナリオ(delivery · payment · order · mixed · contention)は k6 が終わるとすぐアプリログを <結果フォルダー>/logs に取得する(save_run_logs —
#   RUN_LOGS=0 で無効 · RUN_LOG_APPS が対象、delivery-report も無ければ取得する)。HPA が縮小するとそのポッドのログは消える。
#
#   ./ops/53-load-k6.sh stock set <数> [商品 id]   # 競合させる商品の在庫を合わせる(なければ SKU が一つの商品を選ぶ) — 実習クラスターだけ、
#                                              # 元の数量を ~/.ecommerce-msa/stock/ に残し contention の実行行を教える
#   ./ops/53-load-k6.sh stock show <商品 id>    # サイズごとの数量 · 生きている予約
#   ./ops/53-load-k6.sh stock restore <商品 id> # 元の数量に戻す。測定が終わったら必ず
#
#   ./ops/53-load-k6.sh search es              # 名前検索を Elasticsearch に 100%(catalog 再起動) — 実習クラスターだけ、ES インデックスのドキュメント数を数える
#   ./ops/53-load-k6.sh search default         # 戻す(SEARCH_ENGINE = ConfigMap の値、フラグファイルを再び)。測定が終わったら必ず
#   ./ops/53-load-k6.sh search status          # 今のエンジン · ES の状態 · インデックスのドキュメント数
#
#   ./ops/53-load-k6.sh reviews open           # レビューの「受け取った商品だけ」の確認を一時的に切る(user-service 再起動) — 実習クラスターだけ、mixed の前に
#   ./ops/53-load-k6.sh reviews default        # 戻す(受け取った商品だけ)。測定が終わったら必ず
#   ./ops/53-load-k6.sh reviews status         # 今の値
#
#   ./ops/53-load-k6.sh limits load [毎秒 [バースト]]   # ゲートウェイの既定の流入制限を一時的に上げる(既定 2000 · 4000) — 実習クラスターだけ
#   ./ops/53-load-k6.sh limits default         # 戻す(20 · 40)。測定が終わったら必ず — 上げたままだと ops/06 スモークの 429 確認が失敗する
#   ./ops/53-load-k6.sh limits status          # 今の値
#
#   ./ops/53-load-k6.sh bulkhead load [同時数]   # ゲートウェイの隔壁(回路ごと · Pod ごとの同時呼び出し上限)を一時的に変える(既定 50、5 ~ 200 — 本番値 25) — 実習クラスターだけ、
#                                              # 待ちは 0 のまま(gateway application-local.yml — イベントループを塞ぐ)。確認は resilience4j_bulkhead_max_allowed_concurrent_calls
#   ./ops/53-load-k6.sh bulkhead default       # 戻す(25)。測定が終わったら必ず(ops/28 が残っているものを知らせる)
#   ./ops/53-load-k6.sh bulkhead status        # 今の値
#
#   ./ops/53-load-k6.sh pool load [サイズ [サービス]]  # サービスの DB コネクションプールを一時的に大きくする(既定 10 · catalog-service) — 実習クラスターだけ、
#                                              # DB の max_connections に収まるか先に数える。Pod が再起動する(ウォームアップ 1 分)
#   ./ops/53-load-k6.sh pool default [サービス]   # 戻す(DB_POOL_SIZE なし = 5)
#   ./ops/53-load-k6.sh pool status            # 今の値(サービスごと)
#
#   ./ops/53-load-k6.sh outbox load [間隔ms [バッチ]]   # user-service のアウトボックスポーラーを一時的に速く(既定 1000ms · バッチ 100、バッチ ≤ 1000) — 実習クラスターだけ、
#                                              # ops/48 で入れたデモユーザーの user-created を速く流す(docs/79 §4)。Pod が再起動する
#   ./ops/53-load-k6.sh outbox default         # 戻す(10000ms · 100)。すべて出た後に — 流している間は測定しない
#   ./ops/53-load-k6.sh outbox status          # 今の値 · 溜まった user-created(STARTED · FAILED) · 今の速度での残り時間
#
#   ./ops/53-load-k6.sh replicas load [数 [サービス…]]  # レプリカをその数に固定する(既定 3 · catalog-service gateway-server) — 実習クラスターだけ、
#                                              # HPA 最小 = 最大 = 数(増減とも)、ノードに CPU · メモリ要求の余裕があるか先に数える
#   ./ops/53-load-k6.sh replicas default [サービス…]   # 戻す(HPA の最小 · 最大は k8s/70、HPA のないサービスは demo オーバーレイの値)
#   ./ops/53-load-k6.sh replicas max <数> [サービス…]   # HPA の最大だけ上げる(最小 · 今のレプリカはそのまま — 増やすのは HPA) — spike で
#                                              # HPA が追いつく間を測るとき。要求の余裕は最大まで増えたときで数える。戻すのは replicas default
#   ./ops/53-load-k6.sh replicas status [サービス…]    # 今のレプリカ · 準備 · HPA(既定 catalog-service gateway-server — 2026-11-24 以前は
#                                              # 名前を与えてもその二つだけが見えた: order の測定前に cart · coupon · user を確認できなかった)
#
#   ./ops/53-load-k6.sh jvm load [サービス…] [gc=serial|parallel|g1|z|shenandoah] [heap=25~75] [cpu=1|2|1500m …] [gclog=1] [cclog=1] [xms=1] [vt=0|1] [pinning=1] [coh=1] [jfr=1]
#                                              # coh=1 — Compact Object Headers(-XX:+UseCompactObjectHeaders、JDK 25 の製品機能 JEP 519)。Pod の JRE が
#                                              #   25 未満なら拒否する(21 は知らないオプションで JVM が起動しない) — JRE 25 イメージは docs/75 §7
#                                              # cclog=1 — コードキャッシュのログ /var/log/jvm/codecache.log(CodeCache GC の閾値、docs/92 X-16)
#                                              # JVM 測定用の設定を一時的に(docs/92 §4-3 X-2 ~ X-5) — 実習クラスターだけ。既定のサービスは catalog-service
#                                              # gateway-server。元の値(JAVA_OPTS · JVM_MAX_RAM_PERCENTAGE · CPU 上限)を Deployment の注釈に書いておいて
#                                              # 変える(一回のロールアウト)。再び load すると元の値の上に新しく — 重ねて積まない。確認は ops/60-jvm-facts.sh
#                                              # xms=1 — 初期ヒープ = 最大ヒープ(-XX:InitialRAMPercentage = heap の割合、なければイメージ既定 50)。
#                                              # 🐛 2026-11-28 実習: 新しく起動した gateway(Serial · 初期ヒープ 12M)が段 200 でヒープを広げながら Full GC を
#                                              # 数秒ごとに — 503 が 2 分(docs/92 §5-3-2)。その原因がヒープの拡張かどうかを切り分ける
#   ./ops/53-load-k6.sh jvm default [サービス…]   # 注釈の元の値に戻して注釈を消す。測定が終わったら必ず(ops/28 が残っているものを知らせる)
#   ./ops/53-load-k6.sh jvm status             # 測定用 JVM 設定がかかったサービスと今の値
#   ./ops/53-load-k6.sh jvm startup [サービス…]  # Pod ごとの JRE の版 · コンテナ開始 → Ready の秒 · Spring 'Started … in N seconds'(読み取りだけ — 本番でも可)
#                                              #   JDK の版の比較(docs/75 §7)の起動 · ウォームアップ時間、HPA で増えた Pod が客を受けるまで(docs/107 §7)
#
#   ./ops/53-load-k6.sh logs                   # ゲートウェイ Pod のログを今残す(~/.ecommerce-msa/gateway-logs、フォールバック例外別の数) — limits · replicas が変える前にも
#
#   ./ops/53-load-k6.sh report                 # 結果のまとめ: すべての回を一行ずつ + 最も新しい回の要約
#   ./ops/53-load-k6.sh report <フォルダー|名前>...   # その回の要約(エンドポイント別の応答時間 · 失敗率 · 条件)
#   ./ops/53-load-k6.sh report all             # すべての回の要約
#   ./ops/53-load-k6.sh report merge <フォルダー>…    # 複数の負荷 VM(SPLIT)の同じ回を合わせて見る(他の VM のフォルダーをこの機械にコピーしてきて)
#
#   本番の読み取り天井(docs/91 §4-2) — 本番ノードで、クラスター内の k6 Job(ops/tools/k6-job.sh)がゲートウェイへ直接(Cloudflare を経由しない):
#     PROD_READONLY=1 K6=ops/tools/k6-job.sh GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000 CLIENT_IPS=2000 \
#       PROM=http://localhost:9090 CEILING_RATES=5,10,20,40,80 ./ops/53-load-k6.sh ceiling browse
#     本番クラスター(APP_PUBLIC_URL が本番アドレス)ではこのモードでだけ回る: browse だけ · クラスター内アドレス · 客の IP の模倣 ·
#     到着率 ≤ PROD_MAX_RATE · バックアップ時間帯(02:45 ~ 05:15 UTC)は拒否 · 測定中は Alertmanager をサイレンス(終われば解除)
#
#   ./ops/53-load-k6.sh ceiling browse         # 天井探し(docs/91 §4 · docs/89 段階 0): 到着率を階段(CEILING_RATES)で上げながら段ごとに browse を
#                                              # 一回ずつ回し、SLO(p99 · 5xx 比率)が崩れる段で止まる → ceiling.md: 段ごとのリクエスト/秒 · p99 · 5xx ·
#                                              # サービス別の Pod あたりリクエスト/秒 · CPU · DB コネクション待ち · Kafka 遅延 · GC(種類 · 負担 · 停止 · 割り当て · GC 後のヒープ) · 詰まった箇所の候補。order · mixed も同じ
#
#   RATE=200 ./ops/53-load-k6.sh browse        # 最高到着率(毎秒の反復)を変える
#   STAGES="1m:50,3m:50,1m:0" ./ops/53-load-k6.sh order   # 段階を直接(長さ:目標到着率、カンマ区切り)
#   PRODUCTS=1000000 RATE=50 ./ops/53-load-k6.sh browse   # データ規模モード — ops/44 で入れた範囲全体から詳細 · 深いページ · 名前検索
#
# 環境変数(既定値):
#   GATEWAY=https://shop.lab        # デモクラスターの入口。本番アドレス(ysyproject.com)は拒否する
#   CA_FILE=~/.ecommerce-msa/demo/certs/ca.crt   # デモ CA — 検証を切らずにこの CA を信頼する(SSL_CERT_FILE)
#   USERS=100  ID_OFFSET=0          # order が使うデモアカウント demo<番号>@demo.invalid の範囲(ops/48 と同じ番号)
#   LOGIN_IPS=<USERS>               # setup のログインだけアカウントごとに別の客 IP(198.18.128.0 ~) — ログイン経路の制限(毎秒 1 · IP)を IP ごとに分け
#                                   #   段ごとに ~4 分だったログインがなくなる。0 なら以前どおり IP 一つ · 毎秒 1(2026-11-25)
#   PASSWORD_FILE=~/.ecommerce-msa/demo-users.password   # デモのパスワード(ops/48)。画面 · コマンドラインに出ない
#   RATE · STAGES · DURATION        # 負荷の形(シナリオの既定値は ops/k6/<シナリオ>.js の先頭)
#   ALLOW_RATE_LIMIT=1              # 流入制限を上げないまま回す(制限自体を測るとき) — なければ開始前の確認が 429 で止まる
#   PRODUCTS  PRODUCT_ID_OFFSET=1000000  DEEP_PAGES=50  NAME_SEARCH=0.2   # browse · spike のデータ規模モード(docs/83 §2.1)
#   PRODUCT_PICK=uniform|zipf  ZIPF=1.0  HOT_SHARE=0.01   # データ規模モードの詳細商品選び — zipf は人気上位の分に照会が集中する(ops/k6/product-pick.js)
#   SPREAD=1  NAME_PAGES=50  FILTER_SEARCH=0   # データ規模モードで検索の組み合わせを広げキャッシュ外を測る(深いページ既定 1000) · フィルター検索の割合
#   BROWSE_MIX=origin | 'product_cold:81,search_deep:14,product:3'   # browse の 1 反復 = 比重どおりのリクエスト 1 つ(ops/k6/browse-mix.js、
#                                    docs/91 §4-1-2) — origin = 前段キャッシュの後にオリジンへ残る形。到着率がリクエスト/秒になる(段をその分大きく)
#   RAMP=2m  HOLD=5m  PROBE_RATE=5  PROBE_P99_MS=300   # connections(接続上限、docs/91 §4-1-3) — USERS = 開いておく SSE の数。アカウントは
#                                    USERS + プローブ VU の分(最小 20) · RAMP + HOLD ≤ 14 分(アクセストークン 15 分)、実習だけ
#   REVIEW_RATE=1                   # mixed のレビュー書き込み(毎秒) — アカウントは USERS · ID_OFFSET から(レビュー VU 数だけログイン)
#   CONTENTION_PRODUCT  STOCK  ROUNDS=3  HOLD_SECONDS=20  ROUND_GAP_SECONDS=10   # contention(stock set が教える、USERS 既定 50)
#   RELEASE_HELD=1                  # stock set がその商品の生きている予約も解く(途中で途切れた回の入金待ち)
#   CLIENT_IPS=0                    # 客の IP の模倣(docs/83 §2.6): VU ごとに CF-Connecting-IP(198.18.0.0/15) — 流入制限が客ごとに(limits load なしで)
#   ENGINE=es                       # 回の記録に検索エンジンを書く(負荷 VM には kubectl がない — search es をしたなら)
#   SPLIT=i/n  START_AT=<UTC 時刻>   # 負荷 VM n 台のうち i 番目: RATE(全体)を n で割り、アカウント · 客の IP を重ならないようにし、START_AT に一緒に開始
#   OUT=./load-results              # 結果フォルダー — <シナリオ>-<UTC 時刻>/ の下に summary.json · summary.txt · meta.txt
#   PROM_RW=http://<obs-vm>:9090/api/v1/write   # 与えると k6 の指標を Prometheus にも(Grafana でサーバー指標と同じ時間軸)
#   PROM=http://<obs-vm>:9090  PROM_ENV=demo     # レプリカ(開始 · 測定中の最大 · 終了)を Prometheus から読んで meta.txt に(なければ PROM_RW から)
#   K6=k6                          # k6 の実行ファイル(https://grafana.com/docs/k6/latest/set-up/install-k6/) — クラスター内の Job では K6=ops/tools/k6-job.sh
#   PROD_READONLY=1  PROD_MAX_RATE=200  ALERTMANAGER=http://localhost:9093  SILENCED=1   # 本番の読み取り天井(上) — SILENCED=1 はサイレンスを手でかけたときだけ
#   PROM_MATCH='environment="demo"'   # サーバー指標のセレクター(既定は PROM_ENV で、本番の読み取りでは job="spring-actuator" — 本番の指標には environment ラベルがない)
#   CEILING_RATES=10,20,50,100,200,400  CEILING_HOLD=3m  CEILING_RAMP=30s   # ceiling の段(毎秒の反復) · 段ごとの維持 · 上げる時間
#   ceiling は PROM がなければ始めない(サーバー側の数字なしで k6 側だけ残すなら CEILING_NO_PROM=1)
#   PROM=… ./ops/53-load-k6.sh ceiling rejudge <結果フォルダー>   # 終わった ceiling のサーバー側の数字をその段の維持区間で Prometheus に問い直す
#                                                            # (PROM を忘れた回 — 元の ceiling.md · ceiling.jsonl は .orig として残す)
#   CEILING_P99_MS  CEILING_MAX_5XX=0.001   # ceiling の SLO(docs/91 §2) — p99 の既定は browse · mixed 300(catalog-browse の境界 — 一覧 · 検索も
#                                  # この基準なので保守的) · order 1000(order-create — order_create リクエストだけ)。5xx 比率は目標可用性 99.9% の予算
#   CEILING_TARGET_RPS             # スループット目標(リクエスト/秒、docs/91 §2-5) — browse · mixed の既定 1000(平常時のピーク)、order はなし。天井と比べる
#   CEILING_GC_OVERHEAD=0.10       # 詰まった箇所の候補として書く GC 負担(jvm_gc_overhead、0 ~ 1) — 1 コアの Pod は SerialGC(docs/91 §4-3)
#   CEILING_ES_CHECK=0             # browse · mixed の事前点検を飛ばす — 既定は名前検索が ES に行くのに(SEARCH_ENGINE=es · フラグ es > 0)
#                                  # インデックス products-read が空なら k6 の前に止まる(そのまま測ると PostgreSQL フォールバックの遅延が天井になる)
#
# 🔒 デモアカウントはすべて同じパスワードだ — ファイルから読んで k6 の環境変数でだけ渡す(ps に見えるコマンドライン引数ではない)。
#    結果ファイルにはパスワード · トークンを書かない。
# ⚠️ 絶対値はこの実習クラスター(デスクトップ一台の上の VM)でだけ意味がある。履歴書 · 文書には「実習クラスター基準」を併記する。
#    測定中は CI ランナーを止める — 同じ CPU を分け合う。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
K6_DIR="$HERE/k6"
K6="${K6:-k6}"
GATEWAY="${GATEWAY:-https://shop.lab}"
CA_FILE="${CA_FILE:-$HOME/.ecommerce-msa/demo/certs/ca.crt}"
USERS="${USERS:-100}"
ID_OFFSET="${ID_OFFSET:-0}"
PASSWORD_FILE="${PASSWORD_FILE:-$HOME/.ecommerce-msa/demo-users.password}"
OUT="${OUT:-./load-results}"
APP_NS="${APP_NS:-ecommerce}"

die()  { echo "ERROR: $1" >&2; exit 1; }
info() { echo ">>> $*"; }
warn() { echo "  ⚠️  $*" >&2; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 1; }   # 先頭のコメント全体

SCENARIO="${1:-}"
case "$SCENARIO" in
    browse|daily|order|spike|smoke|mixed|evict|contention|connections|delivery|delivery-report|payment|payment-report|paymock|carriermock|limits|bulkhead|pool|outbox|replicas|jvm|reviews|stock|search|logs|report|ceiling) ;;
    *) usage ;;
esac

# ── 流入制限 — 測定する間だけ ──────────────────────────────────────────
#
# 非ログインのリクエスト(カタログの読み取り)はバケットのキーが IP だ。デモには Cloudflare がないのですべての外部リクエストが Traefik Pod の IP 一つに見え、
# そのバケット(毎秒 20 · バースト 40)をすべての客が分け合う — そのまま測ると結果は「毎秒 20 で 429」だけだ。だから測定する間だけ
# ゲートウェイの既定の制限を上げる(GATEWAY_RATE_LIMIT_*、gateway application-local.yml — 既定値はそのまま)。ログインの制限(毎秒 1)は
# 変えられない。本番クラスターにはしない: このクラスターの APP_PUBLIC_URL が本番アドレスなら拒否する。
# 実習クラスターか — 測定用の例外(kubectl set env)を本番にかけない。このクラスターの APP_PUBLIC_URL が本番アドレスか空なら止まる。
lab_cluster_or_die() {   # lab_cluster_or_die <何を変えようとしているか>
    command -v kubectl >/dev/null 2>&1 || die "kubectl が必要"
    local url
    url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config を読めなかった — kubectl のコンテキストが実習クラスタか"
    case "$url" in
        *ysyproject.com*) die "本番クラスタだ(APP_PUBLIC_URL=$url) — $1 は変えない" ;;
        "") die "APP_PUBLIC_URL が空だ — 実習クラスタ(デモオーバーレイ)か確認できない" ;;
    esac
    PUBLIC_URL="$url"
}

# ── 本番の読み取り天井(docs/91 §4-2) ─────────────────────────────────────────────
#
# 本番クラスターには読み取りだけ、クラスターの中から、上限を設けて。本番ノードは一台なので(データ層まで)天井を超えるとサイト全体が一緒に遅くなる —
# だから段は低く始め、SLO が崩れる最初の段で止まる ceiling で測る。書き込みシナリオ(order · mixed · contention)は本番の
# データ(注文 · 在庫 · クーポン)を残すので拒否する。Cloudflare を経由するとエッジが CF-Connecting-IP を上書きして IP 一つの流入制限(毎秒 20)だけを測る —
# クラスターの中からゲートウェイへ直接送り、客の IP の模倣(CLIENT_IPS)でバケットを分ける(本番の制限設定は変えない)。
cluster_public_url() {   # 今の kubectl コンテキストの APP_PUBLIC_URL(読めなければ空の値)
    command -v kubectl >/dev/null 2>&1 || return 0
    kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null || true
}
is_prod_url() { case "${1:-}" in *ysyproject.com*) return 0 ;; esac; return 1; }

prod_readonly_guard() {   # prod_readonly_guard <シナリオ> <今回かける最高到着率>
    local scenario="$1" rate="$2" host hhmm
    [ "${PROD_READONLY:-}" = "1" ] || die "本番クラスタだ — 負荷は PROD_READONLY=1 の読み取り天井でのみ(docs/91 §4-2)"
    case "$scenario" in
        browse) ;;
        daily) [ -z "${DURATION:-}" ] && [ -z "${WARMUP:-}" ] || die "本番の daily は長さが固定だ(ウォームアップ 1分 + 測定 9分 — docs/106 §2) — DURATION · WARMUP を外して" ;;
        *) die "本番では browse · daily(読み取り)のみ — $scenario は本番データ(注文 · 在庫 · クーポン · レビュー)を残す" ;;
    esac
    host="$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')"
    case "$host" in
        gateway-server|gateway-server.*.svc|gateway-server.*.svc.cluster.local) ;;
        *) die "本番の読み取りはクラスタ内ゲートウェイへのみ(GATEWAY=https://gateway-server.$APP_NS.svc.cluster.local:8000) — 今 $host。Cloudflare を通すと IP 1 つの流入制限だけを測る" ;;
    esac
    [ "$(basename "$K6")" = "k6-job.sh" ] || die "本番の読み取りはクラスタ内 Job で(K6=ops/tools/k6-job.sh) — ノードではクラスタのアドレスが解決できず、ノードの k6 はサーバーと CPU を奪い合う"
    [[ "${CLIENT_IPS:-0}" =~ ^[0-9]+$ ]] && [ "${CLIENT_IPS:-0}" -ge 100 ] \
        || die "本番の読み取りは客 IP の模擬で(CLIENT_IPS ≥ 100) — 本番の流入制限(毎秒 20 / IP)を変えない"
    [[ "$rate" =~ ^[1-9][0-9]*$ ]] || die "本番の読み取りは到着率を整数で決める(RATE または CEILING_RATES)"
    [ "$rate" -le "${PROD_MAX_RATE:-200}" ] || die "到着率 $rate > PROD_MAX_RATE(${PROD_MAX_RATE:-200}) — 本番は 1 台だ, 上限を上げるなら PROD_MAX_RATE で明示"
    hhmm="${UTC_HHMM:-$(date -u +%H%M)}"
    if [ "$((10#$hhmm))" -ge 245 ] && [ "$((10#$hhmm))" -le 515 ]; then
        die "バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC — postgres-backup 03:00 · mongo 04:00 · 台帳整理 04:40 ~)だ — 避けて再度"
    fi
}

# Alertmanager のサイレンス — 測定の間だけ。作れたら PROD_SILENCE_ID、終われば(EXIT)解く。作れなければ SILENCED=1(手でかけた)なしでは止まる。
PROD_SILENCE_ID=""
# 天井測定は超えるのが目的なので SLO · 5xx · プローブまでサイレンス、毎日の試験(daily)は遅延アラートだけ — エラー · プローブ · ServiceDown · DLT · 決済は
# サイレンスの外(合成負荷が本当の事故を隠さないように、docs/106 §3)。
SILENCE_CEILING='Slo.*|SiteProbeDown|High5xxRate|HighP99Latency|KafkaConsumerLagHigh|CircuitBreakerOpen'
SILENCE_DAILY='HighP99Latency|SloLatencyBudgetBurnFast|SloLatencyBudgetBurnSlow'
prod_silence_start() {   # prod_silence_start <分> [アラート名の正規表現]
    local minutes="$1" matcher="${2:-$SILENCE_CEILING}" am="${ALERTMANAGER:-http://localhost:9093}" body comment
    if [ "$matcher" = "$SILENCE_DAILY" ]; then comment="毎日のトラフィック試験(docs/106) — 遅延アラートのみ"; else comment="本番の読み取り天井の測定(docs/91 §4-2)"; fi
    body="$(python3 -I -c '
import json, sys, datetime
m = int(sys.argv[1]); now = datetime.datetime.now(datetime.timezone.utc)
print(json.dumps({"matchers": [{"name": "alertname", "isRegex": True, "isEqual": True, "value": sys.argv[2]}],
    "startsAt": now.isoformat(), "endsAt": (now + datetime.timedelta(minutes=m)).isoformat(),
    "createdBy": "ops/53 prod-readonly", "comment": sys.argv[3]}))' "$minutes" "$matcher" "$comment")"
    PROD_SILENCE_ID="$(curl -fsS --max-time 10 -X POST -H 'Content-Type: application/json' -d "$body" "$am/api/v2/silences" 2>/dev/null \
        | python3 -I -c 'import json,sys; print(json.load(sys.stdin).get("silenceID",""))' 2>/dev/null || true)"
    if [ -n "$PROD_SILENCE_ID" ]; then
        info "Alertmanager サイレンス $PROD_SILENCE_ID — ${minutes}分($matcher), 終わったら解く"
        trap prod_silence_end EXIT
    elif [ "${SILENCED:-}" = "1" ]; then
        warn "Alertmanager($am)にサイレンスを作れなかった — SILENCED=1(手でかけた)で進める"
    else
        die "Alertmanager($am)にサイレンスを作れなかった — 本番ノードで ALERTMANAGER=http://localhost:9093, または手でかけて SILENCED=1"
    fi
}
prod_silence_end() {
    [ -n "$PROD_SILENCE_ID" ] || return 0
    curl -fsS --max-time 10 -X DELETE "${ALERTMANAGER:-http://localhost:9093}/api/v2/silence/$PROD_SILENCE_ID" >/dev/null 2>&1 \
        && info "サイレンス $PROD_SILENCE_ID を解いた" || warn "サイレンス $PROD_SILENCE_ID を解けなかった — Alertmanager の画面で Expire"
    PROD_SILENCE_ID=""
}

# サーバー指標のセレクター — 実習は environment ラベル、本番ノードの Prometheus には environment がない(metrics-agent が付けない)
prom_match() {
    if [ -z "${PROM_MATCH:-}" ]; then
        if [ "${PROD_READONLY:-}" = "1" ]; then PROM_MATCH='job="spring-actuator"'; else PROM_MATCH="environment=\"${PROM_ENV:-demo}\""; fi
    fi
    [[ "$PROM_MATCH" =~ ^[a-z_]+=\"[a-z0-9_.-]+\"$ ]] || die "PROM_MATCH は ラベル=\"値\" 一つ(例 job=\"spring-actuator\")"
}

prod_confirm() {   # 本番だ — YES=1 でなければ尋ねる
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "本番の負荷 — 確認する端末がない。YES=1 で明示"
    local a; read -r -p "  本番クラスタに読み取り負荷をかける($1)。進めますか? [y/N] " a
    [[ "$a" =~ ^[yY]$ ]] || die "やめる"
}

# ── ゲートウェイのログ — Pod が入れ替わる前に ─────────────────────────────────
#
# 🐛 2026-10-18: キャッシュ後の回の 503 10,281 件が何か(バルクヘッド · サーキットブレーカー · タイムアウト)をフォールバックログで数えようとしたら 0 だった — 測定が終わって
# 呼んだ `limits default` のローリングが測定時のゲートウェイ Pod を消し、ログも一緒に消えた(指標でバルクヘッドだとは分かったが例外の種類 · メッセージはなかった)。
# だからゲートウェイ Pod を入れ替えるコマンド(limits load · default、replicas のゲートウェイ)は入れ替える **前に** Pod ごとにログ全体を残す — `logs` でいつでも。
# フォールバックログ(FallbackController: "Fallback triggered. Exception: <クラス>: …")を例外別に数えた要約も一緒に。ログにはトークン · メールがないが(セキュリティ経路のログ規則)
# 運用者の機械の 0700 フォルダーにだけ置く。
GATEWAY_LOG_DIR="${GATEWAY_LOG_DIR:-$HOME/.ecommerce-msa/gateway-logs}"
save_gateway_logs() {   # save_gateway_logs <理由>
    local pods p dir f old
    pods="$(kubectl -n "$APP_NS" get pods -l app=gateway-server -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null || true)"
    if [ -z "$pods" ]; then
        warn "ゲートウェイの Pod がない — ログを残さない"
        return 0
    fi
    dir="$GATEWAY_LOG_DIR/$(date -u +%Y%m%dT%H%M%SZ)-$1"
    old="$(umask)"; umask 077
    mkdir -p "$dir"
    for p in $pods; do
        for f in "" previous; do   # 再起動したコンテナは前のログも
            kubectl -n "$APP_NS" logs "$p" ${f:+--previous} --tail=-1 --timestamps > "$dir/$p${f:+.$f}.log" 2>/dev/null || true
            if [ -s "$dir/$p${f:+.$f}.log" ]; then gzip -f "$dir/$p${f:+.$f}.log"; else rm -f "$dir/$p${f:+.$f}.log"; fi
        done
    done
    {
        echo "reason=$1 saved_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ) pods=$(echo $pods)"
        for f in "$dir"/*.log.gz; do
            [ -e "$f" ] || continue
            echo "== $(basename "$f" .log.gz) 行 $(gzip -dc "$f" | wc -l | tr -d ' ') · フォールバック $(gzip -dc "$f" | grep -c 'Fallback triggered' || true)"
            gzip -dc "$f" | grep -o 'Fallback triggered\. Exception: [A-Za-z0-9_.$]*' | sed 's/.*Exception: //' | sort | uniq -c | sort -rn | sed 's/^/   /' || true
        done
        echo "== すべての Pod — フォールバックの例外別"
        for f in "$dir"/*.log.gz; do [ -e "$f" ] && gzip -dc "$f"; done | grep -o 'Fallback triggered\. Exception: [A-Za-z0-9_.$]*' \
            | sed 's/.*Exception: //' | sort | uniq -c | sort -rn | sed 's/^/   /' || true
    } > "$dir/summary.txt"
    umask "$old"
    info "ゲートウェイのログを残した($1, Pod $(echo $pods | wc -w | tr -d ' ')個): $dir"
    sed -n '/^== すべての Pod/,$p' "$dir/summary.txt"
}

cmd_limits() {
    lab_cluster_or_die "流入制限"
    local url="$PUBLIC_URL"
    case "${2:-status}" in
        load|default) save_gateway_logs "limits-${2}" ;;
    esac
    case "${2:-status}" in
        load)
            local r="${3:-2000}" b="${4:-}"
            [ -n "$b" ] || b=$(( r * 2 ))
            [[ "$r" =~ ^[1-9][0-9]*$ && "$b" =~ ^[1-9][0-9]*$ ]] || die "毎秒 · バーストは 1 以上の整数"
            [ "$b" -ge "$r" ] || die "バーストは毎秒以上"
            info "ゲートウェイの既定の流入制限 → 毎秒 $r · バースト $b ($url) — 終わったら ./ops/53-load-k6.sh limits default"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH="$r" GATEWAY_RATE_LIMIT_BURST="$b" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        default)
            info "ゲートウェイの既定の流入制限 → 既定値(毎秒 20 · バースト 40)"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH- GATEWAY_RATE_LIMIT_BURST- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        status)
            local cur
            cur="$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep '^GATEWAY_RATE_LIMIT_' || true)"
            if [ -n "$cur" ]; then echo "$cur"; else echo "既定値(毎秒 20 · バースト 40)"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "limits" ]; then
    cmd_limits "$@"
    exit 0
fi

# ── ゲートウェイの隔壁 — 測定する間だけ ──────────────────────────────────────
#
# 隔壁(resilience4j bulkhead、サーキットブレーカー名ごと · ゲートウェイ Pod ごと)の同時呼び出し上限は GATEWAY_BULKHEAD_MAX_CONCURRENT(既定 25 —
# 2026-10-18 実習で 25 · 100 を測って決めた、docs/83 §5)。2026-11-23 本番の読み取り天井(docs/95 §5-2)はこの 25 が塞いだ(CPU · プール · ディスクは余裕)
# — 他の上限を実習で交互に測るために置く(docs/92 §4-1: 設定は ops/53 のモードでだけ)。待ち(max-wait-duration)は 0 のまま — 待ちは呼んだ
# スレッド(Netty · Lettuce のイベントループ)を塞ぐ。本番クラスターは拒否する。ゲートウェイ Pod が再起動するのでその前のログを残す(limits と同じ)。
BULKHEAD_DEFAULT=25   # gateway-server application-local.yml の ${GATEWAY_BULKHEAD_MAX_CONCURRENT:25}(ガード LoadK6ScriptTest)
# 戻した後の値 — ConfigMap(k8s/10)に GATEWAY_BULKHEAD_MAX_CONCURRENT があればその値、なければ設定ファイルの既定値(2026-12-18: ConfigMap 50 なのに
# '既定値(同時 25)' と知らせていた)。Pod がその値で起動したかは、再起動後の最初のリクエストから生まれる指標で見る。
bulkhead_base() {
    local v
    v="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.GATEWAY_BULKHEAD_MAX_CONCURRENT}' 2>/dev/null || true)"
    if [[ "$v" =~ ^[1-9][0-9]*$ ]]; then echo "ConfigMap の値(同時 $v)"; else echo "既定値(同時 $BULKHEAD_DEFAULT)"; fi
}
cmd_bulkhead() {
    lab_cluster_or_die "ゲートウェイの隔壁"
    local action="${2:-status}" n cur base
    base="$(bulkhead_base)"
    case "$action" in
        load)
            n="${3:-50}"
            [[ "$n" =~ ^[1-9][0-9]*$ ]] && [ "$n" -ge 5 ] && [ "$n" -le 200 ] \
                || die "同時数は 5 ~ 200 — それより大きいと下流(catalog 1 コア)の中で列に並ぶだけ(docs/83 §5: 100 が 25 より悪かった)"
            save_gateway_logs "bulkhead-load"
            info "ゲートウェイの隔壁 → 同時 $n (戻すと $base · 待ち 0 のまま, $PUBLIC_URL) — ゲートウェイの Pod が再び立ち上がる"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT="$n" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            echo "  確認:   max(resilience4j_bulkhead_max_allowed_concurrent_calls{service=\"gateway-server\"}) = $n"
            echo "  終わったら: ./ops/53-load-k6.sh bulkhead default — $base に戻る · 基準と交互に測る(docs/92 §4-1)"
            ;;
        default)
            save_gateway_logs "bulkhead-default"
            info "ゲートウェイの隔壁 → $base — ゲートウェイの Pod が再び立ち上がる"
            kubectl -n "$APP_NS" set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/gateway-server --timeout=300s
            ;;
        status)
            cur="$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | sed -n 's/^GATEWAY_BULKHEAD_MAX_CONCURRENT=//p' || true)"
            if [ -n "$cur" ]; then echo "隔壁 同時 $cur (測定用 — 戻し方: ./ops/53-load-k6.sh bulkhead default)"; else echo "$base"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "bulkhead" ]; then
    cmd_bulkhead "$@"
    exit 0
fi

# ── レビューの資格 — 測定する間だけ ─────────────────────────────────────────
#
# レビューは受け取った商品にだけ書ける(review.require-purchase、既定で有効 — docs/57 §13)。デモアカウントは受け取った商品がないので mixed のレビューはすべて 403 だ。
# 測定する間だけ切る(REVIEW_REQUIRE_PURCHASE=false — デモ環境のために置いたスイッチ)。user-service が再起動する。本番クラスターは拒否する。
cmd_reviews() {
    lab_cluster_or_die "レビュー資格"
    case "${2:-status}" in
        open)
            info "レビュー資格の確認オフ — デモアカウントがどの商品にもレビューを書く($PUBLIC_URL)。終わったら ./ops/53-load-k6.sh reviews default"
            kubectl -n "$APP_NS" set env deploy/user-service REVIEW_REQUIRE_PURCHASE=false >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        default)
            info "レビュー資格の確認 → 既定値(受け取った商品のみ)"
            kubectl -n "$APP_NS" set env deploy/user-service REVIEW_REQUIRE_PURCHASE- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        status)
            local cur
            cur="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep '^REVIEW_REQUIRE_PURCHASE=' || true)"
            if [ -n "$cur" ]; then echo "$cur"; else echo "既定値(受け取った商品のみ)"; fi
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "reviews" ]; then
    cmd_reviews "$@"
    exit 0
fi

# ── 競合させる商品の在庫 — 測定する間だけ ──────────────────────────────────
#
# contention は在庫の少ない商品一つに客を集めてこそ意味がある(在庫 100 に客 50 なら競合ではない)。その商品の SKU 一つ · すべてのサイズの
# 数量を <数> に合わせ、元の値を運用者の機械(0700)に残す — stock restore が戻す。本番クラスターは拒否する。
# 残り数 = 数量 − 生きている予約(docs/59) — 前の回が途中で途切れて入金待ちが残っていればその分少ない(RELEASE_HELD=1 で解く)。
PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-productdb}"
STOCK_DIR="${STOCK_DIR:-$HOME/.ecommerce-msa/stock}"
pg() {   # pg <SQL> — 値だけ(見出しなし)
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -tA -c "$1"
}
stock_show() {   # stock_show <商品 id>
    pg "SELECT 'size ' || s.size_id || ' (' || coalesce(nullif(s.size, ''), '-') || ') 数量 ' || s.quantity
          || ' · 予約 ' || coalesce((SELECT sum(r.qty) FROM product.stock_reservation r WHERE r.product_id = k.product_id
               AND r.color_id = k.color_id AND r.size = s.size AND r.status = 'HELD' AND r.expires_at > now()), 0)
          FROM product.product_size s JOIN product.product_sku k ON k.skuproduct_id = s.skuproduct_id
         WHERE k.product_id = $1 ORDER BY s.size_id"
}
cmd_stock() {
    lab_cluster_or_die "在庫"
    local n pid skus held saved
    case "${2:-}" in
        set)
            n="${3:-}"; pid="${4:-}"
            [[ "$n" =~ ^[1-9][0-9]{0,3}$ ]] || die "数は 1 ~ 9999"
            if [ -z "$pid" ]; then
                pid="$(pg "SELECT p.product_id FROM product.product p JOIN product.product_sku k ON k.product_id = p.product_id
                            WHERE p.status = 'ACTIVE' GROUP BY p.product_id HAVING count(*) = 1 ORDER BY p.product_id LIMIT 1")"
                [ -n "$pid" ] || die "SKU が一つの商品がない — 商品 id を直接"
            fi
            [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "商品 id は数字"
            skus="$(pg "SELECT count(*) FROM product.product_sku WHERE product_id = $pid")"
            [ "$skus" = "1" ] || die "商品 $pid の SKU が ${skus:-0}個 — 一つの商品のみ(カート投入 · カートが同じ SKU を選ぶのが確実だ)"
            mkdir -p "$STOCK_DIR"; chmod 700 "$STOCK_DIR"
            saved="$STOCK_DIR/$pid.saved"
            if [ ! -f "$saved" ]; then   # 二回 set しても最初の値を守る
                pg "SELECT s.size_id || '=' || s.quantity FROM product.product_size s
                      JOIN product.product_sku k ON k.skuproduct_id = s.skuproduct_id WHERE k.product_id = $pid" > "$saved"
            fi
            pg "UPDATE product.product_size s SET quantity = $n FROM product.product_sku k
                 WHERE s.skuproduct_id = k.skuproduct_id AND k.product_id = $pid" >/dev/null
            held="$(pg "SELECT coalesce(sum(qty), 0) FROM product.stock_reservation
                         WHERE product_id = $pid AND status = 'HELD' AND expires_at > now()")"
            if [ "${held:-0}" != "0" ]; then
                if [ "${RELEASE_HELD:-0}" = "1" ]; then
                    pg "UPDATE product.stock_reservation SET status = 'RELEASED', updated_at = now()
                         WHERE product_id = $pid AND status = 'HELD'" >/dev/null
                    info "生きている予約 ${held}個を解いた(RELEASE_HELD=1)"
                else
                    warn "生きている予約が ${held}個 — 残りの数は $n − $held。解くには RELEASE_HELD=1 で再度"
                fi
            fi
            "$HERE/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1 || warn "キャッシュをクリアできなかった — ./ops/44-bulk-catalog.sh flush-cache"
            info "商品 $pid の在庫 → $n (元の値: $saved)"
            stock_show "$pid"
            echo
            echo "  負荷 VM で:  CONTENTION_PRODUCT=$pid STOCK=$n USERS=50 ./ops/53-load-k6.sh contention"
            echo "  終わったら:    ./ops/53-load-k6.sh stock restore $pid"
            ;;
        show)
            pid="${3:-}"; [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "商品 id は数字"
            stock_show "$pid"
            ;;
        restore)
            pid="${3:-}"; [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "商品 id は数字"
            saved="$STOCK_DIR/$pid.saved"
            [ -f "$saved" ] || die "$saved がない — stock set をしていないか、すでに戻した"
            local kv sid q
            while IFS= read -r kv; do
                sid="${kv%%=*}"; q="${kv#*=}"
                [[ "$sid" =~ ^[0-9]+$ && "$q" =~ ^-?[0-9]+$ ]] || die "$saved の行がおかしい: $kv"
                pg "UPDATE product.product_size SET quantity = $q WHERE size_id = $sid" >/dev/null
            done < "$saved"
            rm -f "$saved"
            "$HERE/44-bulk-catalog.sh" flush-cache >/dev/null 2>&1 || warn "キャッシュをクリアできなかった — ./ops/44-bulk-catalog.sh flush-cache"
            info "商品 $pid の在庫を戻した"
            stock_show "$pid"
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "stock" ]; then
    cmd_stock "$@"
    exit 0
fi

# ── user-service のアウトボックスポーラー — デモユーザーを流す間だけ ─────────────────────
#
# ops/48 はユーザー行と user-created のアウトボックス行を SQL で入れる — コミット直後のリレー(relay-on-commit)を通らないのでポーラーだけが送る。
# ポーラーはレプリカあたり 10 秒に 100 件(UserOutboxScheduler)なので 10 万人なら約 2.8 時間、300 万人なら約 83 時間だ(docs/79 §4)。
# 減らすのは主に **休む間隔** だ。ポーラーはトランザクション一つでバッチをロックし(FOR UPDATE SKIP LOCKED)すべて送った後 ack をまとめて待つ
# (2026-11-20 — 以前は一件ずつ待ちトランザクションがバッチ × 往復、ブローカーが落ちるとバッチ × 10 秒だった)。今はトランザクションは往復一回 · 最悪でも期限
# (publish-timeout-ms 10 秒)一回だが、バッチが大きければ依然としてそれだけ多くの行をロックしエンティティをメモリに載せ、失敗するとそのバッチ全体が
# FAILED(自動再試行なし)か再発行になる。だからバッチは 1000 以下、間隔は 200ms 以上(もっと短いと空の照会が増えるだけ)。本番クラスターは拒否する。
OUTBOX_DEFAULT_DELAY_MS=10000   # user-service application-local.yml の APP_OUTBOX_FIXED_DELAY_MS の既定値(ガード LoadK6ScriptTest)
OUTBOX_DEFAULT_BATCH=100        # 同じファイルの APP_OUTBOX_BATCH_SIZE の既定値
outbox_env() {   # outbox_env <名前> → user-service の Deployment に書かれた値(なければ空の値)
    kubectl -n "$APP_NS" get deploy user-service -o jsonpath="{.spec.template.spec.containers[0].env[?(@.name==\"$1\")].value}" 2>/dev/null || true
}
outbox_backlog() {   # 溜まった user-created — 「状態 件数」の行(読めなければ空の値)
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -X -U "$PG_USER" -d "${USER_DB:-userdb}" -v ON_ERROR_STOP=1 -tA -F ' ' -c \
        "SELECT outbox_status, count(*) FROM users.outbox_event WHERE event_type = 'user-created' AND outbox_status IN ('STARTED', 'FAILED') GROUP BY 1 ORDER BY 1" \
        2>/dev/null || true
}
cmd_outbox() {
    lab_cluster_or_die "アウトボックスのポーラー"
    local action="${2:-status}" delay batch reps
    case "$action" in
        load)
            delay="${3:-1000}"; batch="${4:-$OUTBOX_DEFAULT_BATCH}"
            [[ "$delay" =~ ^[1-9][0-9]*$ ]] && [ "$delay" -ge 200 ] && [ "$delay" -le "$OUTBOX_DEFAULT_DELAY_MS" ] \
                || die "間隔は 200 ~ $OUTBOX_DEFAULT_DELAY_MS ms — より短いと空の照会が増えるだけ"
            [[ "$batch" =~ ^[1-9][0-9]*$ ]] && [ "$batch" -le 1000 ] \
                || die "バッチは 1 ~ 1000 — バッチ一つがトランザクション一つのロック · メモリ · 失敗範囲だ(ブローカーが死ぬとそのバッチ全体が FAILED)。速くするなら間隔を縮める"
            reps="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"
            [[ "$reps" =~ ^[0-9]+$ ]] || reps=1
            info "user-service のアウトボックスのポーラー: ${delay}ms ごとにバッチ $batch (既定 ${OUTBOX_DEFAULT_DELAY_MS}ms · $OUTBOX_DEFAULT_BATCH, $PUBLIC_URL) — Pod が再び立ち上がる"
            info "  最大速度 ≈ レプリカ $reps × $batch 件 / (${delay}ms + バッチ往復) — バッチをすべて送った後 ack をまとめて待つ"
            kubectl -n "$APP_NS" set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS="$delay" APP_OUTBOX_BATCH_SIZE="$batch" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            echo "  全部出たか:  ./ops/53-load-k6.sh outbox status   (または ./ops/48-bulk-users.sh status — クーポン · チャットの会員数 = ユーザー数)"
            echo "  終わったら:   ./ops/53-load-k6.sh outbox default   — 流している間は測定しない(coupon · chat のコンシューマーも一緒に忙しい)"
            ;;
        default)
            info "user-service のアウトボックスのポーラー → 既定値(${OUTBOX_DEFAULT_DELAY_MS}ms · バッチ $OUTBOX_DEFAULT_BATCH) — Pod が再び立ち上がる"
            kubectl -n "$APP_NS" set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS- APP_OUTBOX_BATCH_SIZE- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/user-service --timeout=300s
            ;;
        status)
            local d b started=0 failed=0 st n
            d="$(outbox_env APP_OUTBOX_FIXED_DELAY_MS)"; b="$(outbox_env APP_OUTBOX_BATCH_SIZE)"
            echo "ポーラー: 間隔 ${d:-$OUTBOX_DEFAULT_DELAY_MS}ms$([ -n "$d" ] || echo '(既定)') · バッチ ${b:-$OUTBOX_DEFAULT_BATCH}$([ -n "$b" ] || echo '(既定)')"
            while read -r st n; do
                case "$st" in STARTED) started="$n" ;; FAILED) failed="$n" ;; esac
            done < <(outbox_backlog)
            reps="$(kubectl -n "$APP_NS" get deploy user-service -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"
            [[ "$reps" =~ ^[1-9][0-9]*$ ]] || reps=1
            echo "滞留中の user-created: STARTED $started · FAILED $failed"
            if [ "$started" -gt 0 ] 2>/dev/null; then
                # 休む間隔だけを数えた下限 — バッチごとの往復(ack)は含まれていない
                echo "  今の設定での残り時間 ≥ 約 $(( started * ${d:-$OUTBOX_DEFAULT_DELAY_MS} / (${b:-$OUTBOX_DEFAULT_BATCH} * reps) / 60000 ))分(レプリカ $reps, 発行時間を除く)"
            fi
            [ "$failed" -gt 0 ] 2>/dev/null && echo "  FAILED は再送しない — デモの範囲は ./ops/48-bulk-users.sh retry-failed"
            [ -n "$d$b" ] && echo "  測定前に戻す: ./ops/53-load-k6.sh outbox default"
            return 0
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "outbox" ]; then
    cmd_outbox "$@"
    exit 0
fi

# ── 検索エンジン — 測定する間だけ ──────────────────────────────────────────
#
# エンジンは二つが決める(SearchEngineSelector、docs/74): search.engine=es(ES がこのデプロイにあるか — SEARCH_ENGINE、ConfigMap)と
# フラグ catalog.search-engine(あれば検索語ごとに ES へ送る割合 — k8s/15 は 0%)。測定する間だけ catalog に SEARCH_ENGINE=es を与え
# フラグファイルを切る(FEATURE_FLAGS_FILE を空にするとコードの既定値 = ES があれば ES) — ConfigMap には触れない(ops/28 --config-only の規則)。
# 戻すとき FEATURE_FLAGS_FILE は消さずにマニフェストの値(k8s/41)で書き直す — マニフェストに直接書かれた値なので消すとフラグが永久に切れる。
# ES は検索語がある検索(name_search)にだけ使われる — カテゴリ一覧 · フィルターは常に PostgreSQL だ。本番クラスターは拒否する。
ES_NS="${ES_NS:-elasticsearch}"
FLAGS_FILE_DEFAULT="/app/flags/flags.json"   # k8s/41-catalog-service.yaml の FEATURE_FLAGS_FILE(ガード LoadK6ScriptTest)
es_count() {   # エイリアス products-read の文書数(無ければ空値) — ES ポッド内の curl(デモはセキュリティを切った単一ノード、k8s/90)
    kubectl -n "$ES_NS" exec deploy/elasticsearch -- curl -s --max-time 10 "http://localhost:9200/products-read/_count" 2>/dev/null \
        | python3 -I -c 'import json, sys
try:
    print(json.load(sys.stdin).get("count", ""))
except Exception:
    print("")' 2>/dev/null || true
}
es_ready() {
    kubectl -n "$ES_NS" get deploy elasticsearch -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true
}

# 🐛 2026-11-23: 実習(商品 1,000 万)で ceiling browse が最初の段(10)で p99 490ms で止まった — catalog CPU 20% なのに。
#    ES にインデックスがなかった(再インデックスをしていないクラスター)。デモは名前検索を ES 100% に送り(SEARCH_ENGINE=es · フラグ)、
#    インデックスがなければ catalog は警告一行とともに PostgreSQL の LIKE にフォールバックする — 名前検索だけ p95 1.05 秒 · p99 2.4 秒になり
#    全体の p99 を押し上げた。測ったのは天井ではなくフォールバックだった。今は名前検索が ES に行く構成なら k6 の前にインデックスを見る。
name_search_share() {   # browse.js と同じ既定値 — NAME_SEARCH、なければデータ規模モード(PRODUCTS > 0)で 0.2、そうでなければ 0
    # BROWSE_MIX なら NAME_SEARCH は使われない — 比重に name_search があるときだけ(1 = ある、割合は問わない)
    if [ -n "${BROWSE_MIX:-}" ]; then
        if [[ ",$BROWSE_MIX" =~ ,name_search:[0-9]*[1-9] ]]; then printf '1'; else printf '0'; fi
    elif [ -n "${NAME_SEARCH:-}" ]; then printf '%s' "$NAME_SEARCH"
    elif [ "${PRODUCTS:-0}" -gt 0 ] 2>/dev/null; then printf '0.2'
    else printf '0'; fi
}
name_search_uses_es() {   # 0 = 名前検索が ES に行く(または分からない — 保守的に確認する)、1 = PostgreSQL に行くと確かだ
    local env engine flags_file flags
    env="$(kubectl -n "$APP_NS" get deploy catalog-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' 2>/dev/null || true)"
    # デプロイの env が ConfigMap より優先する(ops/53 search es がそこに書く)
    engine="$(sed -n 's/^SEARCH_ENGINE=//p' <<< "$env" | tail -1)"
    [ -n "$engine" ] || engine="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.SEARCH_ENGINE}' 2>/dev/null || true)"
    [ "$engine" = "es" ] || return 1
    # FEATURE_FLAGS_FILE を空にするとコードの既定値 = ES があれば ES(ops/53 search es)
    if grep -qx 'FEATURE_FLAGS_FILE=' <<< "$env"; then return 0; fi
    flags="$(kubectl -n "$APP_NS" get configmap feature-flags -o jsonpath='{.data.flags\.json}' 2>/dev/null || true)"
    # es の割合が 0 と読めたときだけ PostgreSQL — 読めなければ確認する側に
    python3 -I -c '
import json, sys
try:
    f = json.loads(sys.argv[1])["flags"]["catalog.search-engine"]
except Exception:
    sys.exit(0)
if f.get("state") != "ENABLED":
    sys.exit(0)
frac = ((f.get("targeting") or {}).get("fractional"))
if isinstance(frac, list):
    es = sum(w for v, w in frac if v == "es")
else:
    es = 1 if f.get("defaultVariant") == "es" else 0
sys.exit(0 if es > 0 else 1)' "$flags"
}
ceiling_es_guard() {   # browse · mixed の ceiling の前に — 名前検索が ES に行くのにインデックスが空なら止まる(CEILING_ES_CHECK=0 なら飛ばす)
    [ "${CEILING_ES_CHECK:-1}" = "0" ] && return 0
    local share count
    share="$(name_search_share)"
    python3 -I -c 'import sys; sys.exit(0 if float(sys.argv[1]) > 0 else 1)' "$share" 2>/dev/null || return 0
    command -v kubectl >/dev/null 2>&1 || { warn "kubectl が無い — ES インデックス(products-read)を確認できなかった(loadgen ならホストで ./ops/53-load-k6.sh search status)"; return 0; }
    name_search_uses_es || return 0
    count="$(es_count)"
    if [ -z "$count" ] || [ "$count" = "0" ]; then
        die "名前検索(NAME_SEARCH=$share)が ES へ行くのにインデックス products-read が空だ(文書 ${count:-無し}) — このままでは catalog が PostgreSQL LIKE にフォールバックしその遅延を天井として測る。
       再インデックス: ./ops/03-enable-es-search.sh(docs/13 §3) — 終われば products-read/_count が商品数と同じでなければならない。
       名前検索なしで測るなら NAME_SEARCH=0 · 確認を飛ばすなら CEILING_ES_CHECK=0"
    fi
    if [ "${PRODUCTS:-0}" -gt 0 ] 2>/dev/null && [ "$count" -lt "$PRODUCTS" ] 2>/dev/null; then
        warn "インデックス文書 $count < PRODUCTS $PRODUCTS — インデックス外の商品は名前検索に出ない(再インデックスの後に商品を足したか)"
    fi
    info "ES インデックス products-read: 文書 $count (名前検索比率 $share)"
}
cmd_search() {
    lab_cluster_or_die "検索エンジン"
    local ready count
    case "${2:-status}" in
        es)
            ready="$(es_ready)"
            [ "${ready:-0}" -ge 1 ] 2>/dev/null || die "Elasticsearch が立ち上がっていない($ES_NS/elasticsearch ready=${ready:-0}) — デモインフラの ES(k8s/90 · デモインフラの ES オーバーレイ)から"
            info "名前検索 → Elasticsearch 100%(catalog 再起動) — 終わったら ./ops/53-load-k6.sh search default"
            kubectl -n "$APP_NS" set env deploy/catalog-service SEARCH_ENGINE=es FEATURE_FLAGS_FILE= >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/catalog-service --timeout=600s
            count="$(es_count)"
            if [ -z "$count" ] || [ "$count" = "0" ]; then
                warn "インデックス(products-read)が空だ — 管理者アカウントで POST /catalog-service/api/products/sync を一回(docs/13 §3, ops/03 の 1 ~ 4段階 · RUN_K8S_PATCH は使わない)。空なら ES 検索が 0件だ"
            else
                info "インデックス文書数: $count — 商品数と比べる(PRODUCTS=… ./ops/44-bulk-catalog.sh status)"
            fi
            echo "  負荷 VM で: ENGINE=es NAME_SEARCH=0.5 PRODUCTS=… ./ops/53-load-k6.sh browse   (2026-12-04 からフィルター検索も ES — docs/112)"
            ;;
        default)
            info "検索エンジン → 既定値(SEARCH_ENGINE = ConfigMap, フラグファイル $FLAGS_FILE_DEFAULT)"
            kubectl -n "$APP_NS" set env deploy/catalog-service SEARCH_ENGINE- FEATURE_FLAGS_FILE="$FLAGS_FILE_DEFAULT" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/catalog-service --timeout=600s
            ;;
        status)
            kubectl -n "$APP_NS" get deploy catalog-service -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}' \
                | grep -E '^(SEARCH_ENGINE|FEATURE_FLAGS_FILE)=' || true
            echo "elasticsearch ready=$(es_ready) · インデックス文書数=$(es_count)"
            ;;
        *) usage ;;
    esac
}
if [ "$SCENARIO" = "search" ]; then
    cmd_search "$@"
    exit 0
fi

# ── 決済業者模擬サーバー(docs/109 §1 ①) — 実習のみ ─────────────────────────────────────
#
# 決済負荷は PG を呼ばない(レート制限 · 規約 · 費用、測るのは自分のサーバー)。order-service の Stripe アドレスだけをクラスタ内 WireMock へ
# 向け替え、応答はリポジトリ ops/pg-mock/mappings(StripeMockContractTest が実際の StripeCheckoutGateway との噛み合いを見る)。戻すのは off。
PGMOCK_URL="http://pg-mock.${APP_NS}.svc.cluster.local:8080"
STRIPE_ENV_FILE="${STRIPE_ENV_FILE:-$HOME/.ecommerce-msa/demo/stripe-test.env}"
order_stripe_base() {   # order-service に設定された STRIPE_API_BASE_URL(無ければ空値)
    kubectl -n "$APP_NS" get deploy order-service \
        -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="STRIPE_API_BASE_URL")].value}' 2>/dev/null || true
}
pgmock_faults() {   # 模擬サーバーに失敗模倣マッピングが載ったか → 1 | 0
    [ -n "$(kubectl -n "$APP_NS" get configmap pg-mock-mappings -o jsonpath='{.data.stripe-get-session-slow\.json}' 2>/dev/null)" ] \
        && echo 1 || echo 0
}
cmd_paymock() {
    lab_cluster_or_die "決済業者模擬サーバー"
    case "${2:-status}" in
        on)
            local from=(--from-file="$HERE/pg-mock/mappings")
            case "${3:-}" in
                "") ;;
                slow) from+=(--from-file="$HERE/pg-mock/faults"); info "失敗模倣: セッション照会の約 25% を 1 ~ 7秒に(ops/pg-mock/faults)" ;;
                *) die "paymock on [slow]" ;;
            esac
            kubectl -n "$APP_NS" create configmap pg-mock-mappings "${from[@]}" --dry-run=client -o yaml \
                | kubectl -n "$APP_NS" apply -f - >/dev/null
            kubectl -n "$APP_NS" apply -f "$HERE/pg-mock/pg-mock.yaml" >/dev/null
            # マッピングは起動時に読む — ConfigMap が変わったら再起動する(on ↔ on slow)
            kubectl -n "$APP_NS" rollout restart deploy/pg-mock >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/pg-mock --timeout=300s
            info "order-service の Stripe アドレス → $PGMOCK_URL (再起動) — 終われば ./ops/53-load-k6.sh paymock off"
            kubectl -n "$APP_NS" set env deploy/order-service STRIPE_API_BASE_URL="$PGMOCK_URL" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/order-service --timeout=600s
            ;;
        off)
            info "order-service の Stripe アドレスを消す(設定既定 = 本物の Stripe) · 模擬サーバーを落とす"
            kubectl -n "$APP_NS" set env deploy/order-service STRIPE_API_BASE_URL- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/order-service --timeout=600s
            kubectl -n "$APP_NS" delete -f "$HERE/pg-mock/pg-mock.yaml" --ignore-not-found >/dev/null
            kubectl -n "$APP_NS" delete configmap pg-mock-mappings --ignore-not-found >/dev/null
            ;;
        status)
            echo "order-service STRIPE_API_BASE_URL=$(order_stripe_base) · 失敗模倣=$(pgmock_faults)"
            kubectl -n "$APP_NS" get deploy pg-mock --no-headers 2>/dev/null || echo "pg-mock 無し"
            ;;
        *) die "paymock on | off | status" ;;
    esac
}
if [ "$SCENARIO" = "paymock" ]; then
    cmd_paymock "$@"
    exit 0
fi

# ── 宅配業者(17TRACK) 模擬サーバー(docs/108 §8-1) — 実習のみ ──────────────────────────────
#
# 配送負荷は 17TRACK を呼ばない(アカウント毎秒 3 · クォータ · 費用)。delivery-service の 17TRACK アドレスだけをクラスタ内 WireMock へ向け替え、
# 応答はリポジトリ ops/carrier-mock/mappings(SeventeenTrackMockContractTest が実際のアダプターとの噛み合いを見る)。本物のキーが無ければアダプターが
# 呼ばないので模擬キー(DELIVERY_17TRACK_MOCK_KEY — 本物のキーがあればそちらが勝つ)も設定する。戻すのは off。
CARRIERMOCK_URL="http://carrier-mock.${APP_NS}.svc.cluster.local:8080/track/v2.4"
delivery_17track_base() {   # delivery-service に設定された DELIVERY_17TRACK_BASE_URL(無ければ空値)
    kubectl -n "$APP_NS" get deploy delivery-service \
        -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DELIVERY_17TRACK_BASE_URL")].value}' 2>/dev/null || true
}
cmd_carriermock() {
    lab_cluster_or_die "宅配業者模擬サーバー"
    case "${2:-status}" in
        on)
            local step="${CARRIER_STEP_SECONDS:-60}"
            [[ "$step" =~ ^[1-9][0-9]*$ ]] || die "CARRIER_STEP_SECONDS は正の整数(秒): $step"
            local from=(--from-file="$HERE/carrier-mock/mappings")
            case "${3:-}" in
                "") ;;
                slow) from+=(--from-file="$HERE/carrier-mock/faults"); info "失敗模倣: 送り状末尾 0 ~ 2 の照会を 0.5 ~ 6秒に(ops/carrier-mock/faults)" ;;
                *) die "carriermock on [slow]" ;;
            esac
            kubectl -n "$APP_NS" create configmap carrier-mock-mappings "${from[@]}" --dry-run=client -o yaml \
                | kubectl -n "$APP_NS" apply -f - >/dev/null
            kubectl -n "$APP_NS" apply -f "$HERE/carrier-mock/carrier-mock.yaml" >/dev/null
            kubectl -n "$APP_NS" rollout restart deploy/carrier-mock >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/carrier-mock --timeout=300s
            local rate=()
            [ -n "${CARRIER_RATE:-}" ] && rate=(DELIVERY_17TRACK_RATE_PER_SECOND="$CARRIER_RATE")
            # 照会周期の上限 = 模擬サーバーの一段階(k6 の CARRIER_STEP_SECONDS) — 無ければ最初の照会の '受付' 後 6時間待つ(docs/108 §8-3-4)
            rate+=(DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS="$step")
            info "delivery-service の 17TRACK アドレス → $CARRIERMOCK_URL (再起動${CARRIER_RATE:+ · ポッドあたり毎秒 $CARRIER_RATE}) — 終われば ./ops/53-load-k6.sh carriermock off"
            kubectl -n "$APP_NS" set env deploy/delivery-service DELIVERY_17TRACK_BASE_URL="$CARRIERMOCK_URL" \
                DELIVERY_17TRACK_MOCK_KEY=carrier-mock "${rate[@]}" >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/delivery-service --timeout=600s
            ;;
        off)
            info "delivery-service の 17TRACK アドレス · 模擬キーを消す(設定既定 = 本物の 17TRACK) · 模擬サーバーを落とす"
            kubectl -n "$APP_NS" set env deploy/delivery-service DELIVERY_17TRACK_BASE_URL- DELIVERY_17TRACK_MOCK_KEY- \
                DELIVERY_17TRACK_RATE_PER_SECOND- DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS- >/dev/null
            kubectl -n "$APP_NS" rollout status deploy/delivery-service --timeout=600s
            kubectl -n "$APP_NS" delete -f "$HERE/carrier-mock/carrier-mock.yaml" --ignore-not-found >/dev/null
            kubectl -n "$APP_NS" delete configmap carrier-mock-mappings --ignore-not-found >/dev/null
            ;;
        status)
            echo "delivery-service DELIVERY_17TRACK_BASE_URL=$(delivery_17track_base)"
            kubectl -n "$APP_NS" get deploy carrier-mock --no-headers 2>/dev/null || echo "carrier-mock 無し"
            ;;
        *) die "carriermock on [slow] | off | status" ;;
    esac
}
if [ "$SCENARIO" = "carriermock" ]; then
    cmd_carriermock "$@"
    exit 0
fi

# ── DB コネクションプール — 測定する間だけ ────────────────────────────────────────
#
# 2026-10-18 browse の最初の有効な回: 100 反復/秒で catalog の HikariCP 待ちが 0 → 30、catalog p95 31 → 390ms、その分ゲートウェイの
# バルクヘッド(同時 25)があふれて 503 だった(docs/83 §5)。プール(DB_POOL_SIZE、既定 5)がボトルネックかはプールだけ変えて同じ条件で測り直さないと分からない。
# データソース数(catalog は 2 個) × サイズ × HPA の最大レプリカ分だけ DB 接続が増えうるので、変える前に max_connections に収まるか数える。
POOL_DEFAULT=5
pool_now() {   # pool_now <deploy> → 今のサイズ(設定がなければ既定値)
    local v
    v="$(kubectl -n "$APP_NS" get deploy "$1" -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}' 2>/dev/null)"
    echo "${v:-$POOL_DEFAULT}"
}
# warm_notice <サービス…> — 新しい Pod が温まるまで待つ時刻を計算して知らせる(最も遅く起動した Pod 基準)。
# catalog は起動 5 分後に FacetWarmer の最初の回(catalog.facets.warm.initial-delay-ms 300000)が回って終わる必要がある → 6 分、
# 他のサービスは JIT · キャッシュの 1 分。🐛 2026-11-24 実習: 以前の案内「最初の 1 分 · smoke 一回の後に測る」に従い、新しい catalog
# Pod 二つが起動して 2 分半で天井を測ったら段 100 から 5xx — smoke のリクエスト一、二件では温まらない。
# 変えるには: WARM_SECONDS(すべてのサービスに同じ値)。
warm_notice() {
    local d secs ts t latest=0 latest_svc="" until_s now
    for d in "$@"; do
        if [ -n "${WARM_SECONDS:-}" ]; then secs="$WARM_SECONDS"
        elif [ "$d" = "catalog-service" ]; then secs=360
        else secs=60; fi
        while IFS= read -r ts; do
            [ -n "$ts" ] || continue
            t="$(date -u -d "$ts" +%s 2>/dev/null)" || continue
            if [ $(( t + secs )) -gt "$latest" ]; then latest=$(( t + secs )); latest_svc="$d"; fi
        done < <(kubectl -n "$APP_NS" get pods -l "app=$d" -o jsonpath='{range .items[*]}{.status.startTime}{"\n"}{end}' 2>/dev/null || true)
    done
    now="$(date -u +%s)"
    if [ "$latest" -eq 0 ]; then
        info "ウォームアップ: Pod の起動時刻を読めなかった — 新しい Pod なら catalog は 6分(FacetWarmer の初回の後), 他のサービスは 1分後に測る"
    elif [ "$latest" -le "$now" ]; then
        info "ウォームアップ: いちばん遅い Pod もすでに温まった($(date -u -d "@$latest" +%H:%M:%S) UTC 経過) — smoke 1 回(経路確認)の後すぐ測れる"
    else
        until_s=$(( latest - now ))
        info "ウォームアップ: 新しい Pod($latest_svc)は $(date -u -d "@$latest" +%H:%M:%S) UTC 以降に測る — 残り $(( until_s / 60 ))分 $(( until_s % 60 ))秒" \
             "(catalog は起動 5分後に '필터 메뉴 미리 채우기' の行が出た後 · smoke は経路確認にすぎず温めない)"
    fi
}

cmd_pool() {
    lab_cluster_or_die "DB コネクションプール"
    local action="${2:-status}" size svc
    case "$action" in
        load)    size="${3:-10}"; svc="${4:-catalog-service}" ;;
        default) svc="${3:-catalog-service}" ;;
        status)  ;;
        *) usage ;;
    esac
    if [ "$action" = "status" ]; then
        kubectl -n "$APP_NS" get deploy -o name 2>/dev/null | sed 's#.*/##' | while read -r d; do
            local v
            v="$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}' 2>/dev/null)"
            [ -n "$v" ] && echo "$d DB_POOL_SIZE=$v"
        done
        echo "(リストにないサービスは既定値 $POOL_DEFAULT)"
        return 0
    fi
    [[ "$svc" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "サービス名がおかしい: $svc"
    kubectl -n "$APP_NS" get deploy "$svc" >/dev/null 2>&1 || die "そんな Deployment はない: $svc"
    if [ "$action" = "default" ]; then
        info "$svc DB コネクションプール → 既定値($POOL_DEFAULT) — Pod が再び立ち上がる"
        kubectl -n "$APP_NS" set env "deploy/$svc" DB_POOL_SIZE- >/dev/null
        kubectl -n "$APP_NS" rollout status "deploy/$svc" --timeout=600s
        return 0
    fi
    [[ "$size" =~ ^[1-9][0-9]?$ ]] || die "サイズは 1 ~ 99"

    # 予算 — データソース数はそのサービス設定の maximum-pool-size の行数(catalog は 2)、レプリカは HPA の最大(なければ今の数)
    local yml="$HERE/../$svc/src/main/resources/application-local.yml" pools maxrep now add max used
    pools="$(grep -c 'maximum-pool-size: ${DB_POOL_SIZE' "$yml" 2>/dev/null || true)"
    [ "${pools:-0}" -ge 1 ] || die "$svc の設定に DB_POOL_SIZE を使うプールがない($yml) — DB を使わないサービスだ"
    maxrep="$(kubectl -n "$APP_NS" get hpa "$svc" -o jsonpath='{.spec.maxReplicas}' 2>/dev/null || true)"
    [ -n "$maxrep" ] || maxrep="$(kubectl -n "$APP_NS" get deploy "$svc" -o jsonpath='{.spec.replicas}')"
    now="$(pool_now "$svc")"
    add=$(( pools * (size - now) * maxrep ))
    max="$(kubectl -n "${PG_NS:-postgres}" exec deploy/postgres -- psql -U postgres -tAc 'show max_connections' 2>/dev/null | tr -d '[:space:]' || true)"
    used="$(kubectl -n "${PG_NS:-postgres}" exec deploy/postgres -- psql -U postgres -tAc 'select count(*) from pg_stat_activity' 2>/dev/null | tr -d '[:space:]' || true)"
    [[ "$max" =~ ^[0-9]+$ && "$used" =~ ^[0-9]+$ ]] \
        || die "PostgreSQL から max_connections · 今の接続数を読めなかった(kubectl -n ${PG_NS:-postgres} exec deploy/postgres -- psql …) — 予算がわからなければ変えない"
    info "予算: 今の接続 $used / max_connections $max · 増えうる接続 $pools プール × ($size − $now) × 最大レプリカ $maxrep = $add"
    [ $(( used + add )) -le $(( max - 20 )) ] \
        || die "足りない — $used + $add > $max − 20(余裕: 運用ツール · 生成器 · superuser 予約)。サイズを減らすか max_connections を上げる(デモインフラの postgres オーバーレイ)"

    info "$svc DB コネクションプール $now → $size ($PUBLIC_URL) — Pod が再び立ち上がる。終わったら ./ops/53-load-k6.sh pool default $svc"
    kubectl -n "$APP_NS" set env "deploy/$svc" DB_POOL_SIZE="$size" >/dev/null
    kubectl -n "$APP_NS" rollout status "deploy/$svc" --timeout=600s
    warm_notice "$svc"
}
if [ "$SCENARIO" = "pool" ]; then
    cmd_pool "$@"
    exit 0
fi

# ── レプリカ — 測定する間だけ ────────────────────────────────────────────
#
# 2026-10-18 プール実験: 100 反復/秒で catalog · ゲートウェイともに CPU 上限(1 コア)に張り付いた(docs/83 §5)。HPA は増やすが(要求 250m の 70%)
# 新しい Pod の起動 · ウォームアップが 100 の段(2 分)より遅い — だから前もって増やして同じ条件で測る。HPA があれば最小値も一緒に上げる(そのままだと
# 負荷がない間に HPA がまた減らす)。増やす前にスケジュール可能なノード(NoSchedule テイント · cordon を除く)の要求の余裕を数える。
REPLICA_DEFAULT_SVCS="catalog-service gateway-server"
hpa_manifest() {   # hpa_manifest <deploy> → "最小 最大" (k8s/70 になければ空の値)
    python3 -I - "$HERE/../k8s/70-autoscaling.yaml" "$1" <<'PY'
import re, sys
for doc in open(sys.argv[1], encoding="utf-8").read().split("\n---"):
    if "kind: HorizontalPodAutoscaler" in doc and re.search(r"^\s+name:\s*" + re.escape(sys.argv[2]) + r"\s*$", doc, re.M):
        lo = re.search(r"minReplicas:\s*(\d+)", doc); hi = re.search(r"maxReplicas:\s*(\d+)", doc)
        if lo and hi:
            print(lo.group(1), hi.group(1))
        break
PY
}
overlay_replicas() {   # overlay_replicas <deploy> → demo オーバーレイの count (なければ 1)
    local n
    n="$(grep -oE "\{ *name: *$1, *count: *[0-9]+ *\}" "$HERE/../k8s-overlays/lab/kustomization.yaml" 2>/dev/null | grep -oE '[0-9]+ *\}$' | tr -dc '0-9')"
    echo "${n:-1}"
}
cmd_replicas() {
    lab_cluster_or_die "レプリカ"
    local action="${2:-status}" n svcs d
    case "$action" in
        load)    n="${3:-3}"; shift $(( $# < 3 ? $# : 3 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        max)     n="${3:-}"; shift $(( $# < 3 ? $# : 3 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        default) shift $(( $# < 2 ? $# : 2 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        status)  shift $(( $# < 2 ? $# : 2 )); svcs="${*:-$REPLICA_DEFAULT_SVCS}" ;;
        *) usage ;;
    esac
    for d in $svcs; do
        [[ "$d" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "サービス名がおかしい: $d"
        kubectl -n "$APP_NS" get deploy "$d" >/dev/null 2>&1 || die "そんな Deployment はない: $d"
    done
    # 減らすと Pod が消される(default は HPA が数分後に) — ゲートウェイならその前にログを残す
    if [ "$action" != "status" ] && [ "$action" != "max" ] && [[ " $svcs " == *" gateway-server "* ]]; then
        save_gateway_logs "replicas-$action"
    fi
    if [ "$action" = "status" ]; then
        for d in $svcs; do
            echo "$d レプリカ $(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.replicas}') · 準備 $(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true) · HPA(最小 最大) $(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || echo なし)"
        done
        return 0
    fi
    if [ "$action" = "default" ]; then
        for d in $svcs; do
            local mm
            mm="$(hpa_manifest "$d")"
            if [ -n "$mm" ] && kubectl -n "$APP_NS" get hpa "$d" >/dev/null 2>&1; then
                info "$d HPA → 最小 ${mm% *} · 最大 ${mm#* }(k8s/70) — 負荷がなければ HPA が数分で減らす"
                kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"minReplicas\":${mm% *},\"maxReplicas\":${mm#* }}}" >/dev/null
            else
                info "$d レプリカ → $(overlay_replicas "$d")(demo オーバーレイ)"
                kubectl -n "$APP_NS" scale "deploy/$d" --replicas="$(overlay_replicas "$d")" >/dev/null
            fi
        done
        return 0
    fi
    [[ "$n" =~ ^[1-9]$ ]] || die "レプリカ数は 1 ~ 9"
    if [ "$action" = "max" ]; then
        # 最大だけ — HPA がなければ増やす主体がなく、最小より小さい最大は HPA が拒否する
        for d in $svcs; do
            local mm
            mm="$(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || true)"
            [ -n "$mm" ] || die "$d に HPA がない — max は HPA の最大だけを変える(レプリカを決めるなら replicas load)"
            [ "$n" -ge "${mm% *}" ] || die "$d 最大 $n が HPA の最小 ${mm% *} より小さい"
        done
    fi

    # 予算 — 増やす Pod の要求(CPU · メモリ) ≤ スケジュール可能なノードの割り当て可能量 − すでに確保された要求
    # (max は HPA が最大まで増やしたとき — そのとき Pending なら HPA が追いつくのではなくノードが塞ぐのを測ることになる)
    local need
    need="$(for d in $svcs; do
        printf '%s %s %s\n' "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.replicas}')" \
            "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].resources.requests.cpu}')" \
            "$(kubectl -n "$APP_NS" get deploy "$d" -o jsonpath='{.spec.template.spec.containers[0].resources.requests.memory}')"
    done)"
    kubectl get nodes,pods -A -o json 2>/dev/null | python3 -I -c '
import json, sys
n, need = int(sys.argv[1]), [l.split() for l in sys.argv[2].strip().splitlines()]
def cpu(v):
    v = str(v or "0"); return float(v[:-1]) if v.endswith("m") else float(v) * 1000
def mem(v):
    v = str(v or "0")
    for u, k in (("Ki", 1 / 1024), ("Mi", 1), ("Gi", 1024), ("K", 1 / 1000), ("M", 1), ("G", 1000)):
        if v.endswith(u): return float(v[: -len(u)]) * k
    return float(v) / (1024 * 1024)
items = json.load(sys.stdin)["items"]
nodes = {}
for o in items:
    if o.get("kind") != "Node": continue
    spec = o.get("spec", {})
    if spec.get("unschedulable") or any(t.get("effect") in ("NoSchedule", "NoExecute") for t in spec.get("taints") or []): continue
    a = o["status"]["allocatable"]; nodes[o["metadata"]["name"]] = [cpu(a.get("cpu")), mem(a.get("memory"))]
for o in items:
    if o.get("kind") != "Pod" or o.get("spec", {}).get("nodeName") not in nodes: continue
    if o.get("status", {}).get("phase") in ("Succeeded", "Failed"): continue
    for c in o["spec"].get("containers", []):
        r = (c.get("resources") or {}).get("requests") or {}
        nodes[o["spec"]["nodeName"]][0] -= cpu(r.get("cpu")); nodes[o["spec"]["nodeName"]][1] -= mem(r.get("memory"))
free_c = sum(v[0] for v in nodes.values()); free_m = sum(v[1] for v in nodes.values())
add_c = sum(max(0, n - int(cur)) * cpu(c) for cur, c, m in need); add_m = sum(max(0, n - int(cur)) * mem(m) for cur, c, m in need)
print(f">>> 予算: スケジュール可能なノード {len(nodes)}台の requests の空き CPU {free_c:.0f}m · メモリ {free_m:.0f}Mi / 足す requests CPU {add_c:.0f}m · メモリ {add_m:.0f}Mi")
sys.exit(0 if nodes and add_c <= free_c and add_m <= free_m else 3)
' "$n" "$need" || die "ノードの requests の空きが足りないか読めなかった — 増やした Pod が Pending で残る(kubectl describe node の Allocated resources)"
    kubectl top nodes 2>/dev/null | sed 's/^/    /' || true
    echo "    (requests の空きとは別にノードの実際の CPU がすでに高ければ、増やしても同じコアを分け合う — 上の top を一緒に見る)"

    if [ "$action" = "max" ]; then
        for d in $svcs; do
            info "$d HPA 最大 → $n (最小 · 今のレプリカはそのまま — 増やすのは HPA, $PUBLIC_URL) — 終わったら ./ops/53-load-k6.sh replicas default"
            kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"maxReplicas\":$n}}" >/dev/null
        done
        return 0
    fi

    for d in $svcs; do
        local mm max
        mm="$(kubectl -n "$APP_NS" get hpa "$d" -o jsonpath='{.spec.minReplicas} {.spec.maxReplicas}' 2>/dev/null || true)"
        if [ -n "$mm" ]; then
            # 🐛 2026-11-24 実習: 以前は最大が n より大きければそのままにしていた — 5 → 'load 3' が最小 3 · 最大 5 になり、天井測定の
            #    最初の段で HPA が 3 → 5 に増やした(新しい Pod 二つ · 測定無効)。load は「その数に固定」(最小 = 最大 = n)、HPA が追いつく
            #    間を測るなら replicas max。
            info "$d HPA 最小 · 最大 ${mm% *} · ${mm#* } → $n · $n (固定) · レプリカ → $n ($PUBLIC_URL) — 終わったら ./ops/53-load-k6.sh replicas default"
            kubectl -n "$APP_NS" patch hpa "$d" --type merge -p "{\"spec\":{\"minReplicas\":$n,\"maxReplicas\":$n}}" >/dev/null
        else
            info "$d レプリカ → $n (HPA なし)"
        fi
        kubectl -n "$APP_NS" scale "deploy/$d" --replicas="$n" >/dev/null
    done
    for d in $svcs; do kubectl -n "$APP_NS" rollout status "deploy/$d" --timeout=600s; done
    # shellcheck disable=SC2086
    warm_notice $svcs
}
if [ "$SCENARIO" = "replicas" ]; then
    cmd_replicas "$@"
    exit 0
fi

# ── JVM 設定 — 測定する間だけ(docs/92 §4-3) ─────────────────────────────────
#
# 本二冊の比較実験(GC の種類 · CPU 上限 · ヒープの割合 · GC ログ)は JAVA_OPTS · JVM_MAX_RAM_PERCENTAGE · CPU 上限を変える必要がある。手で
# `kubectl set env` すると元の値を失い、デプロイ(ops/28)の apply は env を消さないので残る — だからこのモードでだけ。変える前に元の値を
# Deployment の注釈 ecommerce.io/jvm-measure に書き(JAVA_OPTS は base64 — 空白 · 引用符)、default がその値に戻す。ロールアウトは一回
# (pause → 変更 → resume)。1 コア(今の上限)なら JDK 17 は Serial を選ぶ — gc= はその選択を覆し、cpu=2 だけでは G1 に
# ならない — 2 コア + メモリ 1792MB 以上で JVM が G1 を選ぶ(768Mi · 1Gi の上限なら Serial のまま → cpu=2 gc=g1、docs/75 §7-1)。メモリ上限は変えない(heap= はその中の割合だけ)。
# vt=0|1 は仮想スレッドのスイッチ(env VIRTUAL_THREADS_ENABLED — common application-common.yml、既定は無効 · 2026-11-29 から既定ブランチのイメージも読む、
# docs/75 §5)。pinning=1 は -Djdk.tracePinnedThreads=short — 仮想スレッドがキャリアを掴んだまま詰まると Pod のログにスタックを残す(JDK 21)。
JVM_ANNOTATION="ecommerce.io/jvm-measure"
JVM_IMAGE_HEAP_PERCENT=50   # ops/Dockerfile.runtime の ENV JVM_MAX_RAM_PERCENTAGE — 変えたらここも(試験 LoadK6ScriptTest が照合する)
JVM_GC_LOG="-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:time,uptime,level,tags:filecount=3,filesize=10m"
# cclog=1 — コードキャッシュのログ(debug: CodeCache GC を起こした閾値 · 'aggressive' とそのときの使用率)。本番の 1 秒超えの停止七件はすべてロールアウト中の
# 'CodeCache GC Threshold' Full GC だったが、1 分指標ではなぜその瞬間に閾値に届いたか見えなかった(docs/92 X-16)。gc.log 30MB と合わせて
# 64Mi の emptyDir に収まるよう 2 × 5MB。
JVM_CODECACHE_LOG="-Xlog:codecache=debug:file=/var/log/jvm/codecache.log:time,uptime,level,tags:filecount=2,filesize=5m"
# jfr=1 — JFR の 'profile' 設定(割り当てサンプル jdk.ObjectAllocationSample · メソッドサンプル · ロック)を起動から継続。記録先は /tmp/jfr(コンテナの書き込み領域):
# /var/log/jvm は 64Mi の emptyDir なのであふれると Pod が追い出される。チャンク(chunk)を 4MB ごとに閉じ、測定区間が終わった後に閉じたチャンクだけを取り出してその区間の事象だけを数える
# — JRE イメージには jcmd がなくダンプを呼べない。取り出し: kubectl exec <Pod> -- tar -C /tmp/jfr -cf - . > rec.tar (docs/75 §7)
JVM_JFR="-XX:FlightRecorderOptions=repository=/tmp/jfr,maxchunksize=4m -XX:StartFlightRecording=name=measure,settings=profile,maxsize=256m,maxage=2h"
jvm_state() {   # jvm_state <deploy> → 五行: JAVA_OPTS(base64 · なければ -) · ヒープの割合 · CPU 上限 · 仮想スレッド · 注釈
    kubectl -n "$APP_NS" get deploy "$1" -o json 2>/dev/null | python3 -I -c '
import base64, json, sys
d = json.load(sys.stdin); c = d["spec"]["template"]["spec"]["containers"][0]
env = {e["name"]: e.get("value", "") for e in c.get("env") or [] if "valueFrom" not in e}
print(base64.b64encode(env.get("JAVA_OPTS", "").encode()).decode() or "-")
print(env.get("JVM_MAX_RAM_PERCENTAGE") or "-")
print(((c.get("resources") or {}).get("limits") or {}).get("cpu") or "-")
print(env.get("VIRTUAL_THREADS_ENABLED") or "-")
print((d["metadata"].get("annotations") or {}).get("ecommerce.io/jvm-measure") or "-")'
}
jvm_field() { tr ';' '\n' <<<"$1" | sed -n "s/^$2=//p"; }   # jvm_field <注釈> <名前>
b64d() { [ "$1" = "-" ] && return 0; printf '%s' "$1" | base64 -d; }
jvm_apply() {   # jvm_apply <deploy> <JAVA_OPTS|""> <ヒープ|-> <cpu|-> <仮想スレッド|-> — 一回のロールアウト
    local d="$1" opts="$2" heap="$3" cpu="$4" vt="${5:--}"
    kubectl -n "$APP_NS" rollout pause "deploy/$d" >/dev/null
    if [ -n "$opts" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "JAVA_OPTS=$opts" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" JAVA_OPTS- >/dev/null; fi
    if [ "$heap" != "-" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "JVM_MAX_RAM_PERCENTAGE=$heap" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" JVM_MAX_RAM_PERCENTAGE- >/dev/null; fi
    [ "$cpu" = "-" ] || kubectl -n "$APP_NS" set resources "deploy/$d" --limits="cpu=$cpu" >/dev/null
    if [ "$vt" != "-" ]; then kubectl -n "$APP_NS" set env "deploy/$d" "VIRTUAL_THREADS_ENABLED=$vt" >/dev/null
    else kubectl -n "$APP_NS" set env "deploy/$d" VIRTUAL_THREADS_ENABLED- >/dev/null; fi
    kubectl -n "$APP_NS" rollout resume "deploy/$d" >/dev/null
}
# jvm_startup <サービス…> — 読み取りだけ。コンテナ開始(startedAt) → Ready(条件の lastTransitionTime)の秒 · Spring が書いた起動秒 · JRE の版。
# Pod の startTime ではなくコンテナの startedAt — イメージ取得 · スケジュール待ちを除き JVM 起動 + ウォームアップ(RateLimiterWarmup など readiness 前の仕事)だけ。
jvm_startup() {
    local d p
    printf '%-44s %-10s %8s %10s  %s\n' "Pod" "JRE" "→Ready" "Spring" "ノード"
    for d in "$@"; do
        kubectl -n "$APP_NS" get pods -l "app=$d" -o json 2>/dev/null | python3 -I -c '
import json, sys
from datetime import datetime
def t(s): return datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ")
for p in json.load(sys.stdin).get("items", []):
    cs = (p.get("status", {}).get("containerStatuses") or [{}])[0]
    started = ((cs.get("state") or {}).get("running") or {}).get("startedAt")
    ready = next((c.get("lastTransitionTime") for c in p.get("status", {}).get("conditions") or []
                  if c.get("type") == "Ready" and c.get("status") == "True"), None)
    secs = f"{int((t(ready) - t(started)).total_seconds())}s" if started and ready else "-"
    print(p["metadata"]["name"], secs, p.get("spec", {}).get("nodeName", "-"))' | while read -r p secs node; do
            local jre spring
            # </dev/null — kubectl exec が while の標準入力(残りの Pod の行)を食わないように
            jre="$(kubectl -n "$APP_NS" exec "$p" -- java -version </dev/null 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -1)"
            spring="$(kubectl -n "$APP_NS" logs "$p" --tail=-1 </dev/null 2>/dev/null | sed -n 's/.*Started [A-Za-z]* in \([0-9.]*\) seconds.*/\1s/p' | head -1)"
            printf '%-44s %-10s %8s %10s  %s\n' "$p" "${jre:--}" "$secs" "${spring:--}" "$node"
        done
    done
}
cmd_jvm() {
    local action="${2:-status}" gc="" heap="" cpu="" gclog="" cclog="" xms="" vt="" pinning="" coh="" jfr="" svcs="" a d
    if [ "$action" = "startup" ]; then
        shift $(( $# < 2 ? $# : 2 ))
        # shellcheck disable=SC2086
        jvm_startup ${*:-$REPLICA_DEFAULT_SVCS}
        return 0
    fi
    lab_cluster_or_die "JVM 設定"
    case "$action" in load|default|status) ;; *) usage ;; esac
    shift $(( $# < 2 ? $# : 2 ))
    for a in "$@"; do
        case "$a" in
            gc=*)    gc="${a#gc=}" ;;
            heap=*)  heap="${a#heap=}" ;;
            cpu=*)   cpu="${a#cpu=}" ;;
            gclog=*) gclog="${a#gclog=}" ;;
            cclog=*) cclog="${a#cclog=}" ;;
            xms=*)   xms="${a#xms=}" ;;
            vt=*)    vt="${a#vt=}" ;;
            pinning=*) pinning="${a#pinning=}" ;;
            coh=*)   coh="${a#coh=}" ;;
            jfr=*)   jfr="${a#jfr=}" ;;
            *=*)     die "未知の設定: $a (gc= · heap= · cpu= · gclog= · cclog= · xms= · vt= · pinning= · coh= · jfr=)" ;;
            *)       svcs="$svcs $a" ;;
        esac
    done
    if [ "$action" = "status" ]; then
        kubectl -n "$APP_NS" get deploy -o name 2>/dev/null | sed 's#.*/##' | while read -r d; do
            local st ann
            st="$(jvm_state "$d")"; ann="$(sed -n 5p <<<"$st")"
            [ "$ann" = "-" ] && continue
            echo "$d 測定用 JVM 設定: JAVA_OPTS='$(b64d "$(sed -n 1p <<<"$st")")' JVM_MAX_RAM_PERCENTAGE=$(sed -n 2p <<<"$st") cpu=$(sed -n 3p <<<"$st") VIRTUAL_THREADS_ENABLED=$(sed -n 4p <<<"$st") (元: heap=$(jvm_field "$ann" heap) cpu=$(jvm_field "$ann" cpu) vt=$(jvm_field "$ann" vt))"
        done
        echo "(リストにないサービスはマニフェストの値 — 戻し方: ./ops/53-load-k6.sh jvm default <サービス>)"
        return 0
    fi
    svcs="${svcs# }"; svcs="${svcs:-$REPLICA_DEFAULT_SVCS}"
    for d in $svcs; do
        [[ "$d" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "サービス名がおかしい: $d"
        kubectl -n "$APP_NS" get deploy "$d" >/dev/null 2>&1 || die "そんな Deployment はない: $d"
    done
    if [ "$action" = "load" ]; then
        [ -n "$gc$heap$cpu$gclog$cclog$xms$vt$pinning$coh$jfr" ] || die "変えるものがない — gc= · heap= · cpu= · gclog=1 · cclog=1 · xms=1 · vt= · pinning=1 · coh=1 · jfr=1 のうち一つ以上"
        [ -z "$jfr" ] || [[ "$jfr" =~ ^[01]$ ]] || die "jfr は 0 · 1"
        [ -z "$gc" ] || [[ "$gc" =~ ^(serial|parallel|g1|z|shenandoah)$ ]] || die "gc は serial · parallel · g1 · z · shenandoah"
        [ -z "$heap" ] || { [[ "$heap" =~ ^[0-9]+$ ]] && [ "$heap" -ge 25 ] && [ "$heap" -le 75 ]; } || die "heap は 25 ~ 75(%)"
        [ -z "$cpu" ] || [[ "$cpu" =~ ^([1-4]|[1-9][0-9]{2,3}m)$ ]] || die "cpu は 1 ~ 4 またはミリコア(例 1500m)"
        [ -z "$gclog" ] || [[ "$gclog" =~ ^[01]$ ]] || die "gclog は 0 · 1"
        [ -z "$cclog" ] || [[ "$cclog" =~ ^[01]$ ]] || die "cclog は 0 · 1(コードキャッシュのログ)"
        [ -z "$xms" ] || [[ "$xms" =~ ^[01]$ ]] || die "xms は 0 · 1(1 = 初期ヒープ = 最大ヒープ)"
        [ -z "$vt" ] || [[ "$vt" =~ ^[01]$ ]] || die "vt は 0 · 1(仮想スレッド オフ · オン)"
        [ -z "$pinning" ] || [[ "$pinning" =~ ^[01]$ ]] || die "pinning は 0 · 1"
        [ -z "$coh" ] || [[ "$coh" =~ ^[01]$ ]] || die "coh は 0 · 1(Compact Object Headers)"
        # Compact Object Headers は JDK 25 の製品機能 — 21 は知らないオプションなので JVM が起動しない(ロールアウトが止まる)。変える前に Pod の版を見る。
        if [ "$coh" = "1" ]; then
            for d in $svcs; do
                local jv
                jv="$(kubectl -n "$APP_NS" exec "deploy/$d" -- java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
                [ "${jv:-0}" -ge 25 ] 2>/dev/null \
                    || die "$d の JRE が ${jv:-?} だ — Compact Object Headers(coh=1)は JRE 25 から(21 は未知のオプションで JVM が立ち上がらない)。JRE 25 イメージで先にデプロイする(docs/75 §7)"
            done
        fi
        [ -z "$heap" ] || [ "$heap" -lt 65 ] || warn "heap=$heap — イメージのコメント: 65% 以上だと 768Mi のサービスはコンテナ上限(OOMKilled)に先に届きうる。測定後に kubectl get pods の再起動 · lastState を見る"
    fi
    [[ " $svcs " == *" gateway-server "* ]] && save_gateway_logs "jvm-$action"
    for d in $svcs; do
        local st ann o_opts o_heap o_cpu o_vt opts new_vt
        st="$(jvm_state "$d")" || die "$d の今の設定を読めなかった"
        [ "$(wc -l <<<"$st")" -ge 5 ] || die "$d の今の設定を読めなかった"
        ann="$(sed -n 5p <<<"$st")"
        if [ "$action" = "default" ]; then
            if [ "$ann" = "-" ]; then info "$d 測定用 JVM 設定なし — そのまま"; continue; fi
            o_opts="$(b64d "$(jvm_field "$ann" java_opts)")"; o_heap="$(jvm_field "$ann" heap)"; o_cpu="$(jvm_field "$ann" cpu)"; o_vt="$(jvm_field "$ann" vt)"
            info "$d JVM 設定 → 元の値(JAVA_OPTS='${o_opts}' heap=$o_heap cpu=$o_cpu vt=${o_vt:--}) — Pod が再び立ち上がる"
            jvm_apply "$d" "$o_opts" "${o_heap:--}" "${o_cpu:--}" "${o_vt:--}"
            kubectl -n "$APP_NS" annotate "deploy/$d" "$JVM_ANNOTATION-" >/dev/null
            continue
        fi
        # 元の値 — すでに測定中なら注釈のもの(重ねて積まない)
        if [ "$ann" = "-" ]; then
            ann="java_opts=$(sed -n 1p <<<"$st");heap=$(sed -n 2p <<<"$st");cpu=$(sed -n 3p <<<"$st");vt=$(sed -n 4p <<<"$st")"
        fi
        o_opts="$(b64d "$(jvm_field "$ann" java_opts)")"; o_heap="$(jvm_field "$ann" heap)"; o_cpu="$(jvm_field "$ann" cpu)"; o_vt="$(jvm_field "$ann" vt)"
        case "$vt" in 1) new_vt=true ;; 0) new_vt=false ;; *) new_vt="${o_vt:--}" ;; esac
        opts="$o_opts"
        if [ -n "$gc" ]; then
            opts="$(tr ' ' '\n' <<<"$opts" | { grep -vE '^-XX:[+-]Use[A-Za-z]*GC$' || true; } | tr '\n' ' ')"
            case "$gc" in
                serial) opts="$opts -XX:+UseSerialGC" ;; parallel) opts="$opts -XX:+UseParallelGC" ;; g1) opts="$opts -XX:+UseG1GC" ;;
                z) opts="$opts -XX:+UseZGC" ;; shenandoah) opts="$opts -XX:+UseShenandoahGC" ;;
            esac
        fi
        [ "$gclog" = "1" ] && opts="$opts $JVM_GC_LOG"
        [ "$cclog" = "1" ] && opts="$opts $JVM_CODECACHE_LOG"
        # 初期ヒープ = 最大ヒープ — 割合は今回の heap= · 元の JVM_MAX_RAM_PERCENTAGE · イメージ既定(ops/Dockerfile.runtime の ENV、50)の順。
        # JAVA_OPTS がエントリーポイントで -XX:MaxRAMPercentage の後に来るので同じ割合を数字で書く(変数は展開されない)。
        if [ "$xms" = "1" ]; then
            local xpct="${heap:-$o_heap}"; [ -n "$xpct" ] && [ "$xpct" != "-" ] || xpct="$JVM_IMAGE_HEAP_PERCENT"
            opts="$(tr ' ' '\n' <<<"$opts" | { grep -vE '^-XX:InitialRAMPercentage=' || true; } | tr '\n' ' ') -XX:InitialRAMPercentage=$xpct"
        fi
        [ "$pinning" = "1" ] && opts="$opts -Djdk.tracePinnedThreads=short"
        [ "$coh" = "1" ] && opts="$opts -XX:+UseCompactObjectHeaders"
        [ "$jfr" = "1" ] && opts="$opts $JVM_JFR"
        opts="$(sed -E 's/^ +| +$//g; s/ +/ /g' <<<"$opts")"
        kubectl -n "$APP_NS" annotate --overwrite "deploy/$d" "$JVM_ANNOTATION=$ann" >/dev/null
        info "$d JVM 測定設定: JAVA_OPTS='$opts' heap=${heap:-$o_heap} cpu=${cpu:-$o_cpu} vt=$new_vt ($PUBLIC_URL) — 終わったら ./ops/53-load-k6.sh jvm default $d"
        jvm_apply "$d" "$opts" "${heap:-$o_heap}" "${cpu:-$o_cpu}" "$new_vt"
    done
    for d in $svcs; do kubectl -n "$APP_NS" rollout status "deploy/$d" --timeout=600s; done
    if [ "$action" = "load" ]; then
        [ -z "$cpu" ] || info "CPU 上限だけが変わる(requests はそのまま — スケジュール予算はそのままだ)。ノードの実際の CPU は kubectl top nodes で一緒に見る"
        [ "$gclog" != "1" ] || info "GC ログ: kubectl -n $APP_NS cp <Pod>:/var/log/jvm/gc.log ./gc.log (emptyDir — Pod を消す前に)"
        [ "$cclog" != "1" ] || info "コードキャッシュのログ: /var/log/jvm/codecache.log — ロールアウトで消える前に集めるには ops/tools/jvm-cpu-sampler.sh が流し受ける(docs/92 X-16)"
        [ -z "$vt" ] || info "仮想スレッド vt=$vt — JDK 21 イメージ(jdk21-build)だけが読む。JDK 17 イメージでは何も起きない(イメージの版: ./ops/60-jvm-facts.sh の JDK 列)"
        [ "$jfr" != "1" ] || info "JFR 記録: kubectl -n $APP_NS exec <Pod> -- tar -C /tmp/jfr -cf - . > rec.tar — 閉じた断片(*.jfr)だけが読める(4MB ごとに閉じる)"
        [ "$pinning" != "1" ] || info "pinning 記録: kubectl -n $APP_NS logs <Pod> | grep -B2 -A12 'monitors:' (キャリアを掴んだまま詰まった仮想スレッドのスタック)"
        info "JVM が本当にそう選んだか: ./ops/60-jvm-facts.sh $svcs"
        # shellcheck disable=SC2086
        warm_notice $svcs
    fi
}
if [ "$SCENARIO" = "jvm" ]; then
    cmd_jvm "$@"
    exit 0
fi
if [ "$SCENARIO" = "logs" ]; then
    lab_cluster_or_die "ゲートウェイのログ"
    save_gateway_logs manual
    exit 0
fi

# ── 結果のまとめ ───────────────────────────────────────────────────────
#
# 回ごとの summary.txt(k6 の画面そのまま — 進捗バーまで長い) · meta.txt を別々に開かなくて済むように summary.json · meta.txt から
# 記録に使う値だけを抜き出す(docs/83 §5)。エンドポイント別の応答時間は閾値をかけた名前だけが summary.json にある(k6 --summary-export)。
cmd_report() {
    command -v python3 >/dev/null 2>&1 || die "python3 が必要"
    [ -d "$OUT" ] || die "結果フォルダがない: $OUT (OUT=<フォルダ> で変えられる)"
    shift
    python3 -I - "$OUT" "$@" <<'PY'
import json, os, re, sys, unicodedata

out, picks = sys.argv[1], sys.argv[2:]
# 名前は <シナリオ>-<UTC 時刻> — 時刻順に(名前順だと「最も新しい」がシナリオ名によって変わる)
runs = sorted((d for d in os.listdir(out)
               if os.path.isdir(os.path.join(out, d)) and os.path.exists(os.path.join(out, d, "meta.txt"))),
              key=lambda d: (d.rsplit("-", 1)[-1], d))
if not runs:
    sys.exit(f"{out} に回がない")

def meta(d):
    m, extra = {}, []
    with open(os.path.join(out, d, "meta.txt"), encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith(("deploy ", "node ", "hpa ")):
                extra.append(line)
                continue
            if line.startswith(("gateway_limits=", "db_pool=", "replicas_")):   # 値の中に = がある(名前=値 が複数)
                k, v = line.split("=", 1)
                m[k] = v.strip()
                continue
            for k, v in re.findall(r"(\w+)=(.*?)(?= \w+=|$)", line):
                m[k] = v.strip()
    return m, extra

def summary(d):
    p = os.path.join(out, d, "summary.json")
    if not os.path.exists(p):
        return {}
    with open(p, encoding="utf-8") as f:
        return json.load(f).get("metrics", {})

def width(t):
    return sum(2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in t)

def L(t, n):   # ハングルは二桁 — 表がずれないように
    t = str(t)
    return t + " " * max(0, n - width(t))

def R(t, n):
    t = str(t)
    return " " * max(0, n - width(t)) + t

def num(x, digits=0):
    return "-" if x is None else f"{x:,.{digits}f}"

def pct(x):
    return "-" if x is None else f"{x * 100:.2f}%"

KEY = ("catalog-service", "gateway-server")   # 測定で増やす二つ — 常に見える

def counts(v):
    return dict(x.split("=", 1) for x in (v or "").split() if "=" in x)

def replicas(m, extra):
    """サービス → (開始, 最大, 終了)。Prometheus(replicas_*) がなければ kubectl の deploy 行(開始のみ)。"""
    st, mx, en = (counts(m.get(k)) for k in ("replicas_start", "replicas_max", "replicas_end"))
    if st or mx or en:
        return "Prometheus", {s: (st.get(s, "?"), mx.get(s, "?"), en.get(s, "?")) for s in sorted({*st, *mx, *en})}
    dep = {}
    for line in extra:
        mm = re.match(r"deploy (\S+) replicas=(\d+)", line)
        if mm:
            dep[mm.group(1)] = (mm.group(2),)
    return ("kubectl", dep) if dep else (None, {})

def key_max(m, extra):   # 一行の表の "catalog·gateway" の最大(なければ -)
    _, r = replicas(m, extra)
    return "·".join(r[k][1 if len(r[k]) > 1 else 0] if k in r else "?" for k in KEY) if r else "-"

def products(m):   # 検索の組み合わせを広げた回(SPREAD=1) · 比重の回(BROWSE_MIX)は別に見えるように — 同じ商品数でも比べられない
    p = m.get("products", "?")
    if m.get("spread") == "1":
        p = f"{p}·拡散"
    return f"{p}·比重" if m.get("browse_mix") else p

def verdict(m):
    return {"0": "通過", "99": "超過"}.get(m.get("exit"), f"exit={m.get('exit', '?')}")

def overview():
    print(" ".join([L("回", 34), L("コミット", 9), R("到着率", 6), R("商品", 10), R("リクエスト/秒", 8), R("失敗", 7),
                    R("p95", 7), R("p99", 7), R("レプリカ", 8)]) + "  閾値")
    for d in runs:
        m, extra = meta(d)
        s = summary(d)
        dur = s.get("http_req_duration", {})
        print(" ".join([L(d, 34), L(m.get("git", "?"), 9), R(m.get("rate", "?"), 6), R(products(m)[:10], 10),
                        R(num(s.get("http_reqs", {}).get("rate"), 1), 8), R(pct(s.get("http_req_failed", {}).get("value")), 7),
                        R(num(dur.get("p(95)")), 7), R(num(dur.get("p(99)")), 7), R(key_max(m, extra), 8)]) + f"  {verdict(m)}")

def detail(d):
    m, extra = meta(d)
    s = summary(d)
    print(f"\n── {d} " + "─" * max(4, 60 - len(d)))
    print(f"  コミット {m.get('git', '?')} · 到着率 {m.get('rate', '?')} · 段階 {m.get('stages', '?')} · ユーザー {m.get('users', '?')}"
          f" · 商品 {m.get('products', '?')} · 閾値 {verdict(m)}")
    if "review_rate" in m:
        print(f"  レビュー書き込み: 毎秒 {m['review_rate']} — レビューごとに catalog の評価を更新(updateRating — その商品のキャッシュのみ)")
    if "contention_product" in m:
        contention(m, summary(d))
    if m.get("engine"):
        print(f"  検索エンジン: {m['engine']}(ENGINE で記録 — 名前検索だけがこのエンジン, カテゴリ一覧 · フィルターは PostgreSQL)")
    if m.get("client_ips"):
        print(f"  客 IP の模擬: {m['client_ips']}個(CF-Connecting-IP 198.18.0.0/15, 開始番号 {m.get('client_ip_offset', '0')}) — 流入制限は客ごと")
    if m.get("split"):
        print(f"  負荷 VM の分担: {m['split']} — 全体の到着率 {m.get('total_rate', '?')} のうちこの VM {m.get('rate', '?')}"
              + (f" · 開始 {m['start_at']}" if m.get("start_at") else "") + " (report merge でまとめる)")
    if m.get("spread") == "1" or m.get("filter_search", "0") not in ("0", ""):
        print(f"  検索の組み合わせ: 拡散={m.get('spread', '0')} · 深いページ {m.get('deep_pages', '?')} · 名前検索のページ {m.get('name_pages', '?')}"
              f" · フィルター検索の比率 {m.get('filter_search', '0')}")
    # 🐛 loadgen には kubectl がないのでこの行が meta.txt にない — ないものを「既定値」と読んではいけない
    if "db_pool" in m:
        print("  DB コネクションプール: " + (m["db_pool"] or "すべて既定値(5)"))
    if "gateway_limits" not in m:
        print("  ゲートウェイの流入制限: 記録なし(このマシンに kubectl がない — 429 が 0 なら上がっていた)")
    else:
        print(f"  ゲートウェイの流入制限: {m['gateway_limits'] or '既定値(20 · 40)'}")
    src, r = replicas(m, extra)
    if src == "Prometheus":
        shown = [s for s, v in r.items() if s in KEY or any(x != "1" for x in v)]
        rest = len(r) - len(shown)
        print("  レプリカ(開始 → 測定中の最大 → 終了): " + " · ".join(f"{s} {' → '.join(r[s])}" for s in shown)
              + (f" · 残り {rest}個は 1" if rest else ""))
    elif src == "kubectl":
        shown = [s for s, v in r.items() if s in KEY or v[0] != "1"]
        print("  レプリカ(開始, kubectl — 測定中に HPA が増やした分はわからない): " + " · ".join(f"{s} {r[s][0]}" for s in shown))
    for k, v in m.items():
        if k == "replicas_note":
            print(f"  レプリカ: {v}")
    if src is None and "replicas_note" not in m:
        print("  レプリカ: 記録なし(PROM=http://<obs-vm>:9090 を渡せば Prometheus から読む)")
    if not s:
        print("  summary.json がない — k6 が最後まで回れなかった(summary.txt を見る)")
        return
    c = lambda k, f="count": s.get(k, {}).get(f)
    print(f"  リクエスト {num(c('http_reqs'))} (毎秒 {num(c('http_reqs', 'rate'), 1)}) · 失敗 {pct(c('http_req_failed', 'value'))}"
          f" · 検査 {pct(c('checks', 'value'))} · 429 {num(c('rate_limited') or 0)} · HTML {num(c('not_json') or 0)}"
          f" · 送れなかった反復 {num(c('dropped_iterations') or 0)} · 最大 VU {num(c('vus_max', 'value'))}")
    e = {"5xx": c("errors_5xx") or 0, "4xx": c("errors_4xx") or 0, "応答なし": c("errors_no_response") or 0}
    print("  エラー(429 除く): " + " · ".join(f"{k} {num(v)}" for k, v in e.items()))
    per = []
    for k, v in sorted(s.items()):
        mm = re.match(r"errors_(5xx|4xx)\{name:(.+)\}$", k)
        if mm and (v.get("count") or 0) > 0:
            per.append(f"{mm.group(2)} {mm.group(1)} {num(v['count'])}")
    if per:
        print("    エンドポイント別: " + " · ".join(per))
    rows = [("全体", s.get("http_req_duration"))]
    rows += sorted((k[len("http_req_duration{name:"):-1], v) for k, v in s.items() if k.startswith("http_req_duration{name:"))
    if "purchase_duration" in s:
        rows.append(("購入 1 回(purchase)", s["purchase_duration"]))
    print("  " + L("応答時間(ms)", 22) + " " + " ".join(R(h, 8) for h in ("avg", "p50", "p95", "p99", "max")))
    for name, v in rows:
        if v and (v.get("max") or 0) > 0:   # サンプルのない名前(データ規模モード外の search_deep など)は 0 だけだ
            print("    " + L(name, 20) + " " + " ".join(R(num(v.get(k)), 8) for k in ("avg", "p(50)", "p(95)", "p(99)", "max")))
    for line in extra:
        if line.startswith("hpa "):
            print(f"  {line}")

def contention(m, s):
    """在庫の競合 — 回ごとに受け付けた注文 · 在庫不足の拒否 · 遅れ, 受け付けが在庫を超えれば過剰販売。"""
    stock = int(m["stock"]) if m.get("stock", "").isdigit() else None
    print(f"  在庫の競合: 商品 {m.get('contention_product', '?')} · 在庫 {m.get('stock', '?')} · ユーザー {m.get('users', '?')}"
          f" · 回 {m.get('rounds', '?')} · 保持時間 {m.get('hold_seconds', '?')}秒")
    cnt = lambda k: int((s.get(k) or {}).get("count") or 0)
    for r in range(int(m["rounds"]) if m.get("rounds", "").isdigit() else 0):
        a = cnt(f"contention_accepted{{round:{r}}}")
        flag = "" if stock is None else (f" ← 過剰販売 {a - stock}" if a > stock else (f" (売れ残り {stock - a})" if a < stock else " = 在庫"))
        print(f"    回 {r}: 受付 {a}{flag} · 在庫不足の拒否 {cnt(f'contention_short_create{{round:{r}}}')}"
              f" · 遅れ {cnt(f'contention_late{{round:{r}}}')}")
    print(f"    入金案内での在庫不足 {cnt('contention_short_start')} · その他の拒否 {cnt('contention_refused')} · エラー {cnt('contention_errors')}"
          "  (売れ残りか過剰なら order の order_stock_hold_total{result=\"unavailable\"} を見る — 予約なしで行った注文)")

def resolve(x):
    name = os.path.basename(os.path.normpath(x))
    if name not in runs:
        sys.exit(f"そんな回はない: {x} ({out})")
    return name

def merge(names):
    """負荷 VM 複数台の同じ回 — 回数は足し, 失敗率はリクエスト数で加重, パーセンタイルはまとめられないので VM ごと · 最悪値。"""
    if len(names) < 2:
        sys.exit("report merge には回のフォルダが二つ以上必要(他の VM のフォルダを OUT の下にコピーしてきて)")
    rows = []
    for d in names:
        m, _ = meta(d)
        rows.append((d, m, summary(d)))
    print(" ".join([L("回(VM)", 34), L("分担", 6), R("リクエスト", 9), R("リクエスト/秒", 8), R("失敗", 7), R("p95", 7), R("p99", 7)]) + "  閾値")
    reqs = rate = failed = 0
    errs = {"5xx": 0, "4xx": 0, "応答なし": 0, "429": 0}
    for d, m, s in rows:
        n = (s.get("http_reqs") or {}).get("count") or 0
        f = ((s.get("http_req_failed") or {}).get("value") or 0) * n
        reqs += n
        rate += (s.get("http_reqs") or {}).get("rate") or 0
        failed += f
        for k, key in (("5xx", "errors_5xx"), ("4xx", "errors_4xx"), ("応答なし", "errors_no_response"), ("429", "rate_limited")):
            errs[k] += (s.get(key) or {}).get("count") or 0
        dur = s.get("http_req_duration") or {}
        print(" ".join([L(d, 34), L(m.get("split", "-"), 6), R(num(n), 9), R(num((s.get("http_reqs") or {}).get("rate"), 1), 8),
                        R(pct(f / n if n else None), 7), R(num(dur.get("p(95)")), 7), R(num(dur.get("p(99)")), 7)]) + f"  {verdict(m)}")
    worst = lambda k: max(((s.get("http_req_duration") or {}).get(k) or 0) for _, _, s in rows)
    splits = sorted({m.get("split", "-") for _, m, _ in rows})
    print(f"\n  合計: リクエスト {num(reqs)} (毎秒 {num(rate, 1)} — 同じ時間に回った VM の合計) · 失敗 {pct(failed / reqs if reqs else None)}"
          f" · エラー " + " · ".join(f"{k} {num(v)}" for k, v in errs.items()))
    print(f"  p95 · p99(VM のうち最悪の値 — パーセンタイルは要約からまとめられない): {num(worst('p(95)'))} · {num(worst('p(99)'))}ms")
    if len(splits) != len(rows) or "-" in splits:
        print("  ⚠️  分担の値(split)が重なるかない — 同じ回の VM たちか確認(SPLIT=1/2 · 2/2 …)")

if picks[:1] == ["merge"]:
    merge([resolve(x) for x in picks[1:]])
elif not picks:
    overview()
    detail(runs[-1])
elif picks == ["all"]:
    overview()
    for d in runs:
        detail(d)
else:
    for d in map(resolve, picks):
        detail(d)
PY
}
if [ "$SCENARIO" = "report" ]; then
    cmd_report "$@"
    exit 0
fi

# ── 配送トラフィック試験の遅延(docs/108 §1) — DB の時刻で ─────────────────────────
#
# 回の終わりのアプリログ — 🐛 2026-12-08 実習 D: cart 503 の原因(ゲートウェイ 'Fallback triggered. Exception: …')が HPA が回の 3分後に消した
# ゲートウェイポッドと共に消え、cart · order ログは kubelet ローテーション(10Mi)で数分で溢れ回の前半が無かった(docs/108 §8-3-11)。
# k6 が終わるとすぐ · HPA が縮小する前にポッドごとに取得しておく(gzip · 再起動したコンテナは前のログも)。実習クラスタでのみ · 読み取りのみ。
# RUN_LOGS=0 で無効 · RUN_LOG_APPS で対象。ローテーションは防げない — 回の終わりの数分だけ残ることがある(前半は Loki を有効にする必要がある)。
RUN_LOG_APPS="${RUN_LOG_APPS:-gateway-server cart-service catalog-service order-service delivery-service}"
save_run_logs() {   # save_run_logs <結果フォルダー>
    local d="$1" url app p f n=0 old
    [ "${RUN_LOGS:-1}" = "1" ] || return 0
    [ -d "$d/logs" ] && { info "アプリログは既に取得した — $d/logs"; return 0; }
    url="$(cluster_public_url)"
    if [ -z "$url" ] || is_prod_url "$url"; then
        warn "アプリログを取得しない — 実習クラスタではないか読めなかった(APP_PUBLIC_URL=${url:-無し})"
        return 0
    fi
    old="$(umask)"; umask 077
    mkdir -p "$d/logs"
    for app in $RUN_LOG_APPS; do
        for p in $(kubectl -n "$APP_NS" get pods -l "app=$app" -o name 2>/dev/null); do
            for f in "" previous; do
                kubectl -n "$APP_NS" logs "$p" ${f:+--previous} --tail=-1 --timestamps > "$d/logs/${p#pod/}${f:+.previous}.log" 2>/dev/null || true
                if [ -s "$d/logs/${p#pod/}${f:+.previous}.log" ]; then
                    gzip -f "$d/logs/${p#pod/}${f:+.previous}.log"; n=$((n + 1))
                else
                    rm -f "$d/logs/${p#pod/}${f:+.previous}.log"
                fi
            done
        done
    done
    umask "$old"
    info "アプリログ $n個を取得した — $d/logs (ゲートウェイのフォールバック: zgrep -h 'Fallback triggered' $d/logs/gateway-server-*)"
}

# k6 はリクエストしか見ない — 決済応答 → 配送作成 · 配達段階 → 注文状態は非同期なので DB に残った時刻で測る。試験注文は入金者名 '부하시험' ·
# その回の開始(meta.txt started_utc) 後に作ったもの。注文側の時刻は order-status アウトボックス行(OrderStatusChanger が状態を変えた同じ
# トランザクション)、配送側は delivery.delivery · shipment。読み取りのみ — 実習クラスタのみ。
pgdb() {   # pgdb <db> <SQL> — タブ区切りの値のみ(管理アカウント、読み取りのみ)
    kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- psql -U "${PG_ADMIN:-postgres}" -d "$1" -v ON_ERROR_STOP=1 -tA -F $'\t' -c "$2"
}
delivery_report_once() {   # delivery_report_once <結果フォルダー> <開始時刻> — TSV 三つを抽出し報告を書く(終了 1 = 止まった注文)
    local d="$1" from="$2"
    pgdb orderdb "WITH t AS (SELECT order_id, order_status FROM orders.orders
                              WHERE depositor_name = '부하시험' AND created_at >= '$from'),
                       e AS (SELECT aggregate_id, payload->>'status' AS st, min(created_at) AS at FROM orders.payment_outbox_event
                              WHERE event_type = 'order-status' AND created_at >= '$from'
                                AND payload->>'status' IN ('PAID', 'DISPATCHED', 'DELIVERED')
                                AND aggregate_id IN (SELECT order_id::text FROM t) GROUP BY 1, 2)
                  SELECT t.order_id, t.order_status,
                         coalesce(extract(epoch FROM (SELECT at FROM e WHERE e.aggregate_id = t.order_id::text AND st = 'PAID'))::text, ''),
                         coalesce(extract(epoch FROM (SELECT at FROM e WHERE e.aggregate_id = t.order_id::text AND st = 'DISPATCHED'))::text, ''),
                         coalesce(extract(epoch FROM (SELECT at FROM e WHERE e.aggregate_id = t.order_id::text AND st = 'DELIVERED'))::text, '')
                    FROM t" > "$d/delivery-orders.tsv" || die "orderdb を読めなかった"
    # 送り状時刻 = 送り状を付けた箱の dispatched_at(Shipment.assignTracking) のみ — 🐛 2026-12-07 実習 D: 以前は coalesce(dispatched_at,
    # created_at) で送り状無しに箱だけできても '送り状あり' と数え、送り状 0件の回が '送り状があるのに DISPATCHED でない' 9,870件に見えた。
    pgdb deliverydb "SELECT d.order_id, extract(epoch FROM d.created_at),
                            coalesce(extract(epoch FROM min(s.dispatched_at))::text, ''),
                            coalesce(extract(epoch FROM max(s.delivered_at))::text, ''),
                            count(s.shipment_id) FILTER (WHERE s.delivered_at IS NULL AND s.next_poll_at < now() - interval '2 minutes')
                       FROM delivery.delivery d LEFT JOIN delivery.shipment s ON s.delivery_id = d.delivery_id
                      WHERE d.created_at >= timestamp '$from' - interval '1 minute' GROUP BY d.order_id, d.created_at" \
        > "$d/delivery-deliveries.tsv" || die "deliverydb を読めなかった"
    {
        printf 'outbox_order_started\t%s\n' "$(pgdb orderdb "SELECT count(*) FROM orders.payment_outbox_event WHERE outbox_status = 'STARTED' AND created_at >= '$from'")"
        printf 'outbox_delivery_started\t%s\n' "$(pgdb deliverydb "SELECT count(*) FROM delivery.outbox_event WHERE outbox_status = 'STARTED' AND created_at >= '$from'")"
    } > "$d/delivery-outbox.tsv" || die "アウトボックスを読めなかった"
    python3 -I "$HERE/tools/delivery-report.py" "$d"
}

cmd_delivery_report() {
    local d="${2:-}" from
    [ -n "$d" ] && [ -f "$d/meta.txt" ] || die "使い方: $0 delivery-report <結果フォルダー(meta.txt がある)>"
    grep -qx 'scenario=delivery' "$d/meta.txt" || die "$d は delivery の回ではない"
    from="$(sed -n 's/^started_utc=//p' "$d/meta.txt")"
    [[ "$from" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || die "meta.txt の started_utc を読めなかった: $from"
    from="${from:0:4}-${from:4:2}-${from:6:2} ${from:9:2}:${from:11:2}:${from:13:2}"
    lab_cluster_or_die "配送試験報告(読み取り)"
    save_run_logs "$d"   # 回の終わりに取得できなかったら(RUN_LOGS=0 · 古い ops/53) 今からでも — 報告(止まった注文なら終了 1)より先に
    info "試験注文(入金者名 '부하시험', $from UTC 以降) — orderdb · deliverydb"
    # 配送の尾を待つ — 🐛 2026-12-08 実習 D: 配達完了 → 注文 DELIVERED が最大 205秒なのに k6 の仕上げ待ちは 180秒で、回の直後の
    # 報告は '止まった注文 644'(配達完了なのに注文がまだ) で 2分余り後に 0 になった。止まった注文が減っている間だけ数え直す — 0 になるか
    # 数が同じなら(本当の停止) または REPORT_SETTLE_SECONDS(既定 300)に達したらその報告で終える。0 なら待たない。
    local settle="${REPORT_SETTLE_SECONDS:-300}" step="${REPORT_SETTLE_STEP:-15}" waited=0 prev="" n out rc
    [[ "$settle" =~ ^[0-9]+$ ]] && [[ "$step" =~ ^[1-9][0-9]*$ ]] || die "REPORT_SETTLE_SECONDS は 0 以上 · REPORT_SETTLE_STEP は 1 以上の整数"
    while :; do
        set +e; out="$(delivery_report_once "$d" "$from")"; rc=$?; set -e
        n="$(sed -n 's/^## 止まった注文 //p' "$d/delivery-report.md" 2>/dev/null)"
        if [ "$rc" -eq 0 ] || [ "$n" = "$prev" ] || [ "$waited" -ge "$settle" ] || [ -z "$n" ]; then break; fi
        info "止まった注文 $n — 配送の尾を待って数え直す(${waited}/${settle}秒)"
        prev="$n"; sleep "$step"; waited=$(( waited + step ))
    done
    printf '%s\n' "$out"
    return "$rc"
}
if [ "$SCENARIO" = "delivery-report" ]; then
    cmd_delivery_report "$@"
    exit 0
fi

# ── カード決済負荷の結果(docs/109 §2) — 模擬決済(cs_mock_) 注文のみ、DB で ───────────────
cmd_payment_report() {
    local d="${2:-}" from rows paid2 lost
    [ -n "$d" ] && [ -f "$d/meta.txt" ] || die "使い方: $0 payment-report <結果フォルダー(meta.txt がある)>"
    grep -qx 'scenario=payment' "$d/meta.txt" || die "$d は payment の回ではない"
    from="$(sed -n 's/^started_utc=//p' "$d/meta.txt")"
    [[ "$from" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || die "meta.txt の started_utc を読めなかった: $from"
    from="${from:0:4}-${from:4:2}-${from:6:2} ${from:9:2}:${from:11:2}:${from:13:2}"
    lab_cluster_or_die "決済試験報告(読み取り)"
    rows="$(pgdb orderdb "SELECT order_status, count(*) FROM orders.orders
                           WHERE provider_payment_id LIKE 'cs_mock_%' AND created_at >= '$from' GROUP BY 1 ORDER BY 1")" \
        || die "orderdb を読めなかった"
    # 同じ注文が決済済みに二回変わったか(order-status アウトボックスの PAID 行 — 状態変更と同じトランザクション)
    paid2="$(pgdb orderdb "SELECT count(*) FROM (SELECT aggregate_id FROM orders.payment_outbox_event
                            WHERE event_type = 'order-status' AND created_at >= '$from' AND payload->>'status' = 'PAID'
                              AND aggregate_id IN (SELECT order_id::text FROM orders.orders
                                                    WHERE provider_payment_id LIKE 'cs_mock_%' AND created_at >= '$from')
                            GROUP BY 1 HAVING count(*) > 1) x")" || die "orderdb を読めなかった"
    # カードで注文したのに決済が付かなかったもの — k6 が途中で止まった反復(セッション前の失敗)もここに入る: k6 の payment_not_paid と比べる
    lost="$(pgdb orderdb "SELECT count(*) FROM orders.orders WHERE payment_method = 'stripe' AND provider_payment_id IS NULL
                           AND created_at >= '$from'")" || die "orderdb を読めなかった"
    {
        echo "# カード決済負荷報告 — $(basename "$d")"
        echo
        echo "- 模擬決済注文の状態: $(printf '%s\n' "$rows" | awk -F'\t' 'NF { printf "%s%s %s", (n++ ? " · " : ""), $1, $2 }')"
        echo "- PAID に二回変わった注文: $paid2"
        echo "- 決済が付かなかったカード注文: $lost (k6 の payment_not_paid · セッション前の失敗と比べる)"
        echo
        echo "> 実習 · 模擬 PG 基準。二重決済アラート(OrderDuplicatePayment) · 決済照合(OrderPaymentUnconfirmed)はその時間帯の Alertmanager で見る(docs/109 §2)."
    } | tee "$d/payment-report.md"
    [ "$paid2" = "0" ] || exit 1
}
if [ "$SCENARIO" = "payment-report" ]; then
    cmd_payment_report "$@"
    exit 0
fi

# ── 天井探し(docs/91 §4 · docs/89 段階 0) ────────────────────────────────────────
#
# 到着率を階段で上げながら段ごとにこのスクリプトを一回ずつ呼び直す(同じ検査 · 同じ meta.txt)。段が終わるたびに k6 の要約で SLO を
# 見て(p99 · 5xx 比率 — 目標は observability/alert-rules.yml の slo グループと同じ)、Prometheus があればその段の間のサーバー側の数字を
# 残す: サービス別のリクエスト/秒 · Pod 数(→ Pod あたり) · CPU · DB コネクション待ち · Kafka コンシューマー遅延。SLO が崩れた段で止まる — その前の段が天井。
# 負荷器が到着率を満たせなければ(dropped_iterations)止まる — 二つの場合を分ける: VU がすべて使われ反復が長くなったなら(到着率 × 反復平均 ≥ 最大 VU)
# サーバーが遅くなって VU 上限に当たったもの(VU を上げる · 5xx や p99 も崩れたならそのままサーバーの天井)、そうでなければ負荷器自体が足りないもの(負荷 VM を増やす —
# SPLIT は ceiling と一緒に使わない)。詰まった箇所の候補にはゲートウェイのルート別 5xx · 隔壁(bulkhead)の残り枠も — 5xx を直接作った箇所。
cmd_ceiling() {
    shift
    local scenario="${1:-}"
    if [ "$scenario" = "rejudge" ]; then
        cmd_ceiling_rejudge "${2:-}"
        return
    fi
    case "$scenario" in
        browse|mixed) : "${CEILING_P99_MS:=300}"; CEILING_METRIC="http_req_duration"; : "${CEILING_TARGET_RPS:=1000}" ;;
        order)        : "${CEILING_P99_MS:=1000}"; CEILING_METRIC="http_req_duration{name:order_create}" ;;
        *) die "ceiling <browse|order|mixed> — 天井を測るシナリオ" ;;
    esac
    [ -z "${STAGES:-}" ] || die "ceiling は STAGES を自分で作る — CEILING_RATES · CEILING_HOLD · CEILING_RAMP で"
    [ -z "${SPLIT:-}" ] || die "ceiling は SPLIT と一緒に使わない — 段ごとに判定するには負荷機 1 台の要約がすべてでなければならない"
    # 本番にはかけない — 段ごとに呼び直す側でも拒否するが、フォルダーを作る前に
    case "$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')" in
        ysyproject.com|*.ysyproject.com) die "本番のアドレスには負荷をかけない — 実習クラスタ(GATEWAY=https://shop.lab)で測る(docs/71 §1 · docs/91 §4)" ;;
    esac
    local rates="${CEILING_RATES:-10,20,50,100,200,400}" hold="${CEILING_HOLD:-3m}" ramp="${CEILING_RAMP:-30s}"
    local max5xx="${CEILING_MAX_5XX:-0.001}"
    # 🐛 2026-11-25 実習: コマンドの前の打ち間違い(`epdnPROM=…`)で PROM が抜け、order の天井の回が警告一行とともにサーバー側の数字なしで終わった
    #    (30 分の測定 — 後で手で問い直した)。今はなければ始めない — 復旧は `ceiling rejudge`。
    [ -n "${PROM:-${PROM_RW:-}}" ] || [ "${CEILING_NO_PROM:-}" = "1" ] \
        || die "PROM がない — サーバー側の数字(CPU · コネクション待ち · GC)が天井の '詰まった箇所' だ。PROM=http://<obs-vm>:9090 を渡すか, k6 側だけなら CEILING_NO_PROM=1"
    [[ "$rates" =~ ^[1-9][0-9]*(,[1-9][0-9]*)*$ ]] || die "CEILING_RATES はカンマで区切った正の整数(例 10,20,50)"
    [[ "$hold" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$ramp" =~ ^[1-9][0-9]*[sm]$ ]] || die "CEILING_HOLD · CEILING_RAMP は 30s · 3m の形"
    # 本番のサイレンスをかける前に — ここで止まるとかけたサイレンスが残る
    case "$scenario" in browse|mixed) ceiling_es_guard ;; esac
    local prod_url cluster=lab; prod_url="$(cluster_public_url)"
    if is_prod_url "$prod_url" || [ "${PROD_READONLY:-}" = "1" ]; then
        cluster=prod
        prod_readonly_guard "$scenario" "${rates##*,}"
        local n_steps; n_steps="$(tr ',' '\n' <<< "$rates" | wc -l)"
        prod_confirm "ceiling $scenario · 段 $rates"
        # サイレンス = 階段ごと(上げ + 維持 + 下げ 10秒 + Job 起動 · 仕上げ 90秒) + 30分(消費率ウィンドウが落ち着くまで)。
        # 🐛 2026-12-06 本番 HPA 3回目(階段 100 · 維持 60m · 上げ 3m): 以前の式 '階段数 × 5 + 30' は維持時間を見ず 35分 —
        #    64分の測定の後半がサイレンス外だった(手でサイレンスをもう一つかけた)。
        #    以前は維持時間を見ず 35 分で、64 分の測定の後半がサイレンス外だった。
        local step_s; step_s=$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 + 90 ))
        prod_silence_start $(( (n_steps * step_s + 59) / 60 + 30 ))
    fi
    [[ "$CEILING_P99_MS" =~ ^[1-9][0-9]*$ ]] || die "CEILING_P99_MS は正の整数(ms)"
    [[ "$max5xx" =~ ^0(\.[0-9]+)?$ ]] || die "CEILING_MAX_5XX は 0 ~ 1 未満の比率(例 0.001)"
    [ -z "${CEILING_TARGET_RPS:-}" ] || [[ "$CEILING_TARGET_RPS" =~ ^[1-9][0-9]*$ ]] || die "CEILING_TARGET_RPS は正の整数(リクエスト/秒)"
    [[ "${CEILING_GC_OVERHEAD:-0.10}" =~ ^0\.[0-9]*[1-9][0-9]*$ ]] || die "CEILING_GC_OVERHEAD は 0 と 1 の間の小数(例 0.10)"
    command -v python3 >/dev/null 2>&1 || die "python3 が必要"

    local stamp dir prev="" r t0 t1 step
    stamp="$(date -u +%Y%m%dT%H%M%SZ)"
    dir="$OUT/ceiling-$scenario-$stamp"
    mkdir -p "$dir/steps"
    local prom="${PROM:-${PROM_RW:-}}"; prom="${prom%/api/v1/write}"
    # cluster — 表末の注記を実習 · 本番で分ける(2026-12-18 本番の隔壁測定の結果に「実習クラスタ基準」と出た)。古い meta は lab。
    { echo "scenario=$scenario rates=$rates hold=$hold ramp=$ramp cluster=$cluster"
      echo "slo_p99_ms=$CEILING_P99_MS slo_metric=$CEILING_METRIC slo_max_5xx=$max5xx target_rps=${CEILING_TARGET_RPS:-}"
      echo "git=$(git -C "$HERE/.." rev-parse --short HEAD 2>/dev/null || echo '?') prom=${prom:-なし} prom_env=${PROM_ENV:-demo}"; } > "$dir/ceiling.meta"
    info "天井探し $scenario — 段 $rates (段ごとに $ramp 上げて $hold 維持) · SLO p99 ≤ ${CEILING_P99_MS}ms · 5xx ≤ $max5xx (結果: $dir)"
    [ -n "$prom" ] || warn "PROM がない — サーバー側の数字(Pod あたりリクエスト/秒 · CPU · コネクション待ち · Kafka 遅延)なしで k6 側だけを残す"

    # k6 Job(ops/tools/k6-job.sh)の時間上限 — 段一つ(上げ + 維持 + 下げ 10 秒) + 余裕 10 分(Pod 起動 · setup · 後処理)、最小 3600。
    # 🐛 2026-11-30 本番 HPA ソーク(CEILING_HOLD=60m): 上限が既定 3600 秒なので維持 60 分 + 上げ · 後処理で Job が切れ(要約なし · exit 1)
    #    一時間の負荷が「測定無効」で終わった。直接与えた K6_TIMEOUT_SECONDS はそのまま。ローカルの k6 はこの値を読まない。
    local job_timeout="${K6_TIMEOUT_SECONDS:-}"
    if [ -z "$job_timeout" ]; then
        job_timeout=$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 + 600 ))
        [ "$job_timeout" -ge 3600 ] || job_timeout=3600
    fi

    IFS=',' read -r -a steps <<< "$rates"
    for r in "${steps[@]}"; do
        if [ -n "$prev" ] && [ "$r" -le "$prev" ]; then die "CEILING_RATES は大きくなる順でなければならない($prev → $r)"; fi
        prev="$r"
        t0="$(date -u +%s)"
        set +e
        CEILING_STEP=1 K6_TIMEOUT_SECONDS="$job_timeout" OUT="$dir/steps/$r" RATE="$r" STAGES="$ramp:$r,$hold:$r,10s:0" bash "$0" "$scenario" > "$dir/steps/$r.log" 2>&1
        local rc=$?
        set -e
        t1="$(date -u +%s)"
        step="$(ls -d "$dir/steps/$r/$scenario"-* 2>/dev/null | tail -1 || true)"
        if [ -z "$step" ] || [ ! -f "$step/summary.json" ]; then
            tail -5 "$dir/steps/$r.log" >&2 || true
            die "段 $r が要約なしで終わった(exit $rc) — $dir/steps/$r.log"
        fi
        echo "$r $t0 $t1 $rc $step" >> "$dir/steps.txt"
        # 🔴 負荷が実際に回らなかった段は「通過」ではない — k6 の 0(閾値通過) · 99(閾値超過)だけが測定だ。2026-11-21 本番の最初の測定で
        #    k6 が setup で 107 で止まったのに(リクエスト 1 個 · 反復 0)段ごとに「p99 0ms · 通過」と書かれた。
        case "$rc" in
            0|99) ;;
            *) tail -5 "$dir/steps/$r.log" >&2 || true
               die "段 $r — k6 が $rc で終わった(負荷が回らなかった, 測定無効) — $dir/steps/$r.log" ;;
        esac
        if [ "$(python3 -I -c 'import json,sys; print(int((json.load(open(sys.argv[1])).get("metrics",{}).get("iterations") or {}).get("count") or 0))' "$step/summary.json" 2>/dev/null || echo 0)" = "0" ]; then
            die "段 $r — 反復が 0 だ(負荷が回らなかった, 測定無効) — $dir/steps/$r.log"
        fi
        if ! ceiling_judge "$dir" "$r" "$step" "$t0" "$t1" "$prom" "$max5xx" "$(duration_seconds "$hold")" \
                "$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 ))"; then
            break
        fi
    done
    ceiling_table "$dir"
}

# duration_seconds <k6 の期間> — 30s · 3m · 1m30s · 2h → 秒(知らない形なら 0)
duration_seconds() {
    local d="$1" total=0 n u
    [[ "$d" =~ ^([0-9]+[hms])+$ ]] || { echo 0; return; }
    while [[ "$d" =~ ^([0-9]+)([hms])(.*)$ ]]; do
        n="${BASH_REMATCH[1]}"; u="${BASH_REMATCH[2]}"; d="${BASH_REMATCH[3]}"
        case "$u" in h) total=$(( total + n * 3600 )) ;; m) total=$(( total + n * 60 )) ;; s) total=$(( total + n )) ;; esac
    done
    echo "$total"
}

# ceiling_judge <フォルダー> <段> <回のフォルダー> <開始> <終了> <PROM> <5xx 上限> — 一行を ceiling.tsv に。SLO が崩れたか負荷器が足りなければ 1
ceiling_judge() {
    local dir="$1" r="$2" step="$3" t0="$4" t1="$5" prom="$6" max5xx="$7" hold_s="${8:-0}" load_s="${9:-0}" w q te
    # サーバー側の数字は段の **維持区間** だけ — k6 が終わった時刻から下げ(10s)を引いた瞬間までの hold の長さ。
    # 🐛 2026-11-24 実習: 以前は k6 実行全体(t0 ~ t1)だった — order は段ごとにアカウントログインの setup(200 アカウント ≈ 4 分、負荷 0)が
    #    混ざり CPU · リクエスト/秒が半分以下に薄まった(段 50: 表の catalog CPU 38% · 308/秒、実際の維持区間 88 ~ 91% · ~680/秒)。
    if [ "$hold_s" -ge 60 ] 2>/dev/null; then
        w="$hold_s"; te=$(( t1 - 10 ))
    else
        w=$(( t1 - t0 )); [ "$w" -ge 60 ] || w=60; te="$t1"
    fi
    : > "$dir/prom-$r.txt"
    if [ -n "$prom" ]; then
        prom_match
        local sel="$PROM_MATCH"
        for q in "rps|sum by (service) (rate(http_server_requests_seconds_count{$sel}[${w}s]))" \
                 "pods|max_over_time((count by (service) (up{$sel} == 1))[${w}s:15s])" \
                 "cpu|max by (service) (avg_over_time(process_cpu_usage{$sel}[${w}s]))" \
                 "pending|max by (service) (max_over_time(hikaricp_connections_pending{$sel}[${w}s]))" \
                 "lag|max by (service) (max_over_time(kafka_consumer_fetch_manager_records_lag_max{$sel}[${w}s]))" \
                 "gc|max by (service) (max_over_time(jvm_gc_overhead{$sel}[${w}s]))" \
                 "pause|max by (service) (max_over_time(jvm_gc_pause_seconds_max{$sel}[${w}s]))" \
                 "alloc|sum by (service) (rate(jvm_gc_memory_allocated_bytes_total{$sel}[${w}s]))" \
                 "oldgen|max by (service) (max_over_time(jvm_memory_usage_after_gc{$sel,area=\"heap\",pool=\"long-lived\"}[${w}s]))" \
                 "gctype|count by (service, gc) (jvm_gc_pause_seconds_count{$sel})" \
                 "gw5xx|sum by (routeId) (increase(spring_cloud_gateway_requests_seconds_count{$sel,httpStatusCode=~\"5..\"}[${w}s]))" \
                 "bhmin|min by (name) (min_over_time(resilience4j_bulkhead_available_concurrent_calls{$sel}[${w}s]))" \
                 "bhmax|max by (name) (max_over_time(resilience4j_bulkhead_max_allowed_concurrent_calls{$sel}[${w}s]))"; do
            printf '%s\t' "${q%%|*}" >> "$dir/prom-$r.txt"
            curl -fsS --max-time 10 -G "$prom/api/v1/query" --data-urlencode "query=${q#*|}" --data-urlencode "time=$te" 2>/dev/null \
                | tr -d '\n' >> "$dir/prom-$r.txt" || true
            echo >> "$dir/prom-$r.txt"
        done
    fi
    python3 -I - "$dir" "$r" "$step" "$max5xx" "$CEILING_P99_MS" "$CEILING_METRIC" "${CEILING_GC_OVERHEAD:-0.10}" "$load_s" <<'PY'
import json, re, sys
d, r, step, max5xx, p99max, metric, gcmax, load_s = sys.argv[1:9]
# GC の種類 — jvm_gc_pause の gc ラベルから(1 コアの Pod は JVM が SerialGC を選ぶ、docs/91 §4-3)
GC_KIND = (("G1 ", "G1"), ("Copy", "Serial"), ("MarkSweepCompact", "Serial"), ("PS ", "Parallel"), ("ZGC", "ZGC"), ("Shenandoah", "Shenandoah"))
s = json.load(open(f"{step}/summary.json", encoding="utf-8")).get("metrics", {})
reqs = (s.get("http_reqs") or {}).get("count") or 0
rps = (s.get("http_reqs") or {}).get("rate") or 0
# リクエスト/秒は負荷区間(上げ + 維持 + 下げ)で割る — k6 の rate は setup(ログイン)まで含めた全体時間で割るので order で薄まった
if int(load_s or 0) > 0 and reqs:
    rps = reqs / int(load_s)
e5 = sum((v or {}).get("count") or 0 for k, v in s.items() if re.match(r"errors_5xx\{name:.+\}$", k))
ratio5 = e5 / reqs if reqs else 0
p99 = (s.get(metric) or {}).get("p(99)")
dropped = (s.get("dropped_iterations") or {}).get("count") or 0
iters = (s.get("iterations") or {}).get("count") or 0
vus = s.get("vus_max") or {}
vmax = vus.get("max") or vus.get("value") or 0
iter_ms = (s.get("iteration_duration") or {}).get("avg") or 0
srv = {}
# ゲートウェイ側 — ルート別 5xx(維持区間の数) · 隔壁別の残り枠の最小 / 上限。🐛 2026-11-26 実習: order の天井三回の 5xx がすべて
# ゲートウェイの隔壁 orderServiceCircuitBreaker(Pod あたり 25 · 待ち 0)の拒否だったのに、表の候補は catalog のコネクション待ちだけで原因を見誤った。
gw5xx, bhmin, bhmax = {}, {}, {}
try:
    for line in open(f"{d}/prom-{r}.txt", encoding="utf-8"):
        key, _, body = line.rstrip("\n").partition("\t")
        try:
            res = json.loads(body)["data"]["result"]
        except Exception:
            continue
        if key in ("gw5xx", "bhmin", "bhmax"):
            label = "routeId" if key == "gw5xx" else "name"
            for x in res:
                v = float(x["value"][1])
                if x["metric"].get(label) and v == v:
                    {"gw5xx": gw5xx, "bhmin": bhmin, "bhmax": bhmax}[key][x["metric"][label]] = v
            continue
        for x in res:
            name = x["metric"].get("service", "?")
            if key == "gctype":
                gc = x["metric"].get("gc", "")
                kind = next((k for p, k in GC_KIND if gc.startswith(p)), gc or "?")
                kinds = srv.setdefault(name, {}).setdefault("gctype", [])
                if kind not in kinds:
                    kinds.append(kind)
                continue
            v = float(x["value"][1])
            if v == v:   # NaN は捨てる
                srv.setdefault(name, {})[key] = v
except FileNotFoundError:
    pass
why = []
p99_bad = p99 is not None and p99 > float(p99max)
if p99 is None:
    why.append(f"{metric} の p(99) が要約にない")
elif p99_bad:
    why.append(f"p99 {p99:.0f}ms > {p99max}ms")
e5_bad = ratio5 > float(max5xx)
if e5_bad:
    why.append(f"5xx {ratio5:.3%} > {float(max5xx):.3%}")
short = iters and dropped / (iters + dropped) > 0.01
# VU 上限 — リトルの法則: 必要な VU = 到着率 × 反復平均。最大 VU を使い切りそれだけ必要だったなら、負荷器ではなく反復(サーバー)が遅くなったもの。
# 🐛 2026-11-26 実習: 段 70 で VU 200 がすべて使われ反復が 3.1 秒(必要 217)だったのに「負荷 VM を増やす」と案内した — 二回続けて。
need = int(r) * iter_ms / 1000.0
vu_cap = bool(short) and vmax > 0 and need >= 0.95 * vmax
if short and vu_cap:
    why.append(f"VU 上限にかかった(dropped {dropped:.0f} · 最大 VU {vmax:.0f} すべて使用 · 反復の平均 {iter_ms / 1000:.1f}s × {r}/秒 = 必要 {need:.0f})"
               " — 負荷 VM ではなく反復が遅くなった: VU 上限(order · mixed は USERS)を上げるかサーバーを見る")
elif short:
    why.append(f"負荷機が到着率を満たせなかった(dropped {dropped:.0f}) — 負荷 VM を増やす")
# サーバーの天井とみなすもの: 5xx は常にサーバー側、p99 は VU 上限のときだけ(負荷器自体が足りないと k6 側の遅延が混ざる)
server_bad = e5_bad or (p99_bad and (vu_cap or not short))
# 詰まった箇所の候補 — CPU 0.8 以上 · コネクション待ち > 0 · Kafka 遅延 > 1000 · GC 負担 ≥ CEILING_GC_OVERHEAD(0.10) · GC 後のヒープ ≥ 90%
# (GC 負担は JVM の GC 停止時間 ÷ 直近 5 分 — 段が短いと前の段の分が混ざる。GC 後のヒープは長寿命領域の使用割合)
hints = []
for route, n in sorted(gw5xx.items()):
    if n >= 1:
        hints.append(f"ゲートウェイ → {route} 5xx {n:.0f}件")
for name, lo in sorted(bhmin.items()):
    hi = bhmax.get(name) or 0
    if hi > 0 and lo <= hi * 0.1:
        hints.append(f"ゲートウェイの隔壁 {name} 残りの席 最小 {lo:.0f}/{hi:.0f}")
for name, v in sorted(srv.items()):
    if v.get("cpu", 0) >= 0.8:
        hints.append(f"{name} CPU {v['cpu']:.0%}")
    if v.get("pending", 0) > 0:
        hints.append(f"{name} コネクション待ち {v['pending']:.0f}")
    if v.get("lag", 0) > 1000:
        hints.append(f"{name} Kafka 遅延 {v['lag']:.0f}")
    if v.get("gc", 0) >= float(gcmax):
        hints.append(f"{name} GC 負担 {v['gc']:.0%}")
    if v.get("oldgen", 0) >= 0.9:
        hints.append(f"{name} GC 後ヒープ {v['oldgen']:.0%}")
row = {"rate": int(r), "rps": rps, "p99": p99, "e5": ratio5, "ok": not why, "why": why, "hints": hints, "srv": srv,
       "step": step.rsplit("/", 1)[-1], "short": bool(short), "vu_cap": vu_cap, "server_bad": bool(server_bad),
       "gw5xx": gw5xx, "bulkhead": {k: [bhmin[k], bhmax.get(k)] for k in bhmin}}
with open(f"{d}/ceiling.jsonl", "a", encoding="utf-8") as f:
    f.write(json.dumps(row, ensure_ascii=False) + "\n")
print(f">>> 段 {r}: リクエスト/秒 {rps:.1f} · p99 {('%.0f' % p99) if p99 is not None else '?'}ms · 5xx {ratio5:.3%} → "
      + ("通過" if not why else "停止 — " + " · ".join(why)) + (("  (候補: " + ", ".join(hints) + ")") if hints else ""))
sys.exit(0 if not why else 1)
PY
}

# ceiling rejudge <フォルダー> — 終わった ceiling のサーバー側の数字を steps.txt の段の時刻(維持区間)で Prometheus に問い直し ceiling.md を作り直す。
# k6 側(p99 · 5xx · リクエスト/秒)は段ごとの summary.json のまま — 判定は同じで「詰まった箇所の候補」· サービス別の表が埋まる。元の ceiling.md ·
# ceiling.jsonl は最初の一回 .orig として残す。Prometheus の保存期間(実習 15 日)内である必要がある。
cmd_ceiling_rejudge() {
    local dir="${1%/}"
    [ -n "$dir" ] && [ -f "$dir/steps.txt" ] && [ -f "$dir/ceiling.meta" ] \
        || die "ceiling rejudge <結果フォルダ> — steps.txt · ceiling.meta がある ceiling の結果フォルダ(例 ./load-results/ceiling-order-…)"
    local prom="${PROM:-${PROM_RW:-}}"; prom="${prom%/api/v1/write}"
    [ -n "$prom" ] || die "PROM が必要 — その時刻の指標が残っている Prometheus(PROM=http://<obs-vm>:9090)"
    command -v python3 >/dev/null 2>&1 || die "python3 が必要"
    local meta="$dir/ceiling.meta" hold ramp max5xx r t0 t1 rc step st
    hold="$(sed -n 's/.* hold=\([^ ]*\).*/\1/p' "$meta" | head -1)"; ramp="$(sed -n 's/.* ramp=\([^ ]*\).*/\1/p' "$meta" | head -1)"
    CEILING_P99_MS="$(sed -n 's/^slo_p99_ms=\([0-9]*\).*/\1/p' "$meta")"
    CEILING_METRIC="$(sed -n 's/.* slo_metric=\([^ ]*\).*/\1/p' "$meta")"
    max5xx="$(sed -n 's/.* slo_max_5xx=\([^ ]*\).*/\1/p' "$meta")"
    : "${PROM_ENV:=$(sed -n 's/.* prom_env=\([^ ]*\).*/\1/p' "$meta")}"
    [[ "$hold" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$ramp" =~ ^[1-9][0-9]*[sm]$ ]] && [[ "$CEILING_P99_MS" =~ ^[1-9][0-9]*$ ]] && [ -n "$CEILING_METRIC" ] \
        && [[ "$max5xx" =~ ^0(\.[0-9]+)?$ ]] || die "$meta を読めなかった(hold · ramp · slo_p99_ms · slo_metric · slo_max_5xx)"
    local f; for f in ceiling.md ceiling.jsonl; do
        [ -f "$dir/$f" ] && [ ! -f "$dir/$f.orig" ] && cp "$dir/$f" "$dir/$f.orig"
    done
    : > "$dir/ceiling.jsonl"
    sed -i -E "s#^(git=[^ ]*) prom=.*#\1 prom=$prom prom_env=${PROM_ENV:-demo} rejudged=$(date -u +%Y%m%dT%H%M%SZ)#" "$meta"
    info "問い直し — $dir (維持 $hold · Prometheus $prom)"
    while read -r r t0 t1 rc step; do
        [ -n "$r" ] || continue
        st="$dir/steps/$r/$(basename "$step")"   # steps.txt のパスは当時の作業フォルダー基準 — フォルダーの中で探し直す
        [ -f "$st/summary.json" ] || die "段 $r の要約がない — $st/summary.json"
        ceiling_judge "$dir" "$r" "$st" "$t0" "$t1" "$prom" "$max5xx" "$(duration_seconds "$hold")" \
            "$(( $(duration_seconds "$ramp") + $(duration_seconds "$hold") + 10 ))" || true
    done < "$dir/steps.txt"
    ceiling_table "$dir"
}

# ceiling_table <フォルダー> — ceiling.md(段ごとに一行 + サービス別の Pod あたりリクエスト/秒 · CPU · 待ち · 遅延)
ceiling_table() {
    python3 -I - "$1" <<'PY'
import json, sys
d = sys.argv[1]
meta = dict(kv.split("=", 1) for line in open(f"{d}/ceiling.meta", encoding="utf-8") for kv in line.split())
rows = [json.loads(l) for l in open(f"{d}/ceiling.jsonl", encoding="utf-8")] if __import__("os").path.exists(f"{d}/ceiling.jsonl") else []
passed = [x for x in rows if x["ok"]]
last = rows[-1] if rows else None
if not rows:
    head = "段を一つも回せなかった"
elif last["ok"]:
    head = f"すべての段を通過 — 天井は {last['rate']} より上だ(CEILING_RATES をさらに上げる)"
elif last.get("short") and not last.get("server_bad") and last.get("vu_cap"):
    head = f"VU 上限に先にかかった — 段 {last['rate']} (VU を上げて再度 · サーバーの天井はまだわからない)"
elif last.get("short") and not last.get("server_bad"):
    head = f"負荷機が先に足りなくなった — 段 {last['rate']} (サーバーの天井はまだわからない)"
elif passed:
    head = f"天井: 段 {passed[-1]['rate']} 通過 · {last['rate']} で SLO 破れ — リクエスト/秒 {passed[-1]['rps']:.1f}"
else:
    head = f"最初の段 {last['rate']} から SLO 破れ — もっと低い段から(CEILING_RATES)"
out = [f"# 天井 — {meta.get('scenario')} ({d.rsplit('/', 1)[-1]})", "",
       f"- コミット `{meta.get('git')}` · 段 {meta.get('rates')} · 段ごとに {meta.get('ramp')} 上げ + {meta.get('hold')} 維持",
       f"- SLO: `{meta.get('slo_metric')}` p99 ≤ {meta.get('slo_p99_ms')}ms · 5xx ≤ {float(meta.get('slo_max_5xx', 0)):.2%} (docs/91 §2)",
       f"- **{head}**"]
target = meta.get("target_rps")
if target and rows:
    best = passed[-1]["rps"] if passed else 0
    if last["ok"]:
        out.append(f"- 処理量の目標 {int(target):,} リクエスト/秒(docs/91 §2-5): 最後の段まで {best:.1f} — " + ("超える" if best >= int(target) else "まだわからない(段をさらに上げる)"))
    elif last.get("short") and not last.get("server_bad"):
        out.append(f"- 処理量の目標 {int(target):,} リクエスト/秒(docs/91 §2-5): 負荷機が先に足りず比べられない")
    else:
        out.append(f"- 処理量の目標 {int(target):,} リクエスト/秒(docs/91 §2-5): 天井 {best:.1f} — " + ("超える" if best >= int(target) else f"届かない(目標の {best / int(target):.0%})"))
out += ["",
       "| 段(毎秒の反復) | リクエスト/秒 | p99 ms | 5xx | 判定 | 詰まった箇所の候補 |", "|---:|---:|---:|---:|---|---|"]
for x in rows:
    out.append(f"| {x['rate']} | {x['rps']:.1f} | {('%.0f' % x['p99']) if x['p99'] is not None else '?'} | {x['e5']:.3%} | "
               + ("通過" if x["ok"] else "❌ " + " · ".join(x["why"])) + f" | {', '.join(x['hints']) or '-'} |")
svc = sorted({s for x in rows for s in x["srv"]})
if svc:
    out += ["", "## サービス別(段ごと — その段の維持区間の平均 · 最大, setup · 上げ · 下げ除く)", "",
            "| 段 | サービス | Pod | リクエスト/秒 | Pod あたりリクエスト/秒 | CPU(平均) | コネクション待ち(最大) | Kafka 遅延(最大) "
            "| GC | GC 負担(最大) | GC 停止(最大 ms) | Pod あたり割り当て MB/s | GC 後ヒープ(最大) |",
            "|---:|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---:|"]
    f = lambda v, fmt: (fmt % v) if v is not None else "-"
    for x in rows:
        for s in svc:
            v = x["srv"].get(s)
            if not v:
                continue
            pods = v.get("pods")
            per = v["rps"] / pods if v.get("rps") is not None and pods else None
            alloc = v["alloc"] / pods / 1048576 if v.get("alloc") is not None and pods else None
            pct = lambda k: v[k] * 100 if v.get(k) is not None else None
            out.append(f"| {x['rate']} | {s} | {f(pods, '%.0f')} | {f(v.get('rps'), '%.1f')} | {f(per, '%.1f')} | "
                       f"{f(pct('cpu'), '%.0f%%')} | {f(v.get('pending'), '%.0f')} | {f(v.get('lag'), '%.0f')} | "
                       f"{' · '.join(v.get('gctype') or []) or '-'} | {f(pct('gc'), '%.1f%%')} | "
                       f"{f(v['pause'] * 1000 if v.get('pause') is not None else None, '%.0f')} | {f(alloc, '%.1f')} | {f(pct('oldgen'), '%.0f%%')} |")
if meta.get("cluster") == "prod":
    out += ["", "> 本番クラスタ — お客様のリクエストが混ざった実際の値。表は docs/91 §4-2 の本番の天井へ移す。"]
else:
    out += ["", "> 実習クラスタ基準 — コアを分け合った値なので絶対値として使わない(docs/83)。表は docs/91 §4 の天井表へ移す。"]
open(f"{d}/ceiling.md", "w", encoding="utf-8").write("\n".join(out) + "\n")
print("\n".join(out))
PY
}
if [ "$SCENARIO" = "ceiling" ]; then
    cmd_ceiling "$@"
    exit 0
fi

# 本番にはかけない — トンネル · インターネットの遅延が混ざりコードではなく回線を測り、実際の客のサイトを遅くする。
host="$(printf '%s' "$GATEWAY" | sed -E 's#^[a-zA-Z]+://##; s#[/:].*$##' | tr 'A-Z' 'a-z')"
case "$host" in
    ysyproject.com|*.ysyproject.com) die "本番のアドレス($host)には負荷をかけない — 実習クラスタ(GATEWAY=https://shop.lab)で測る(docs/83)" ;;
    "") die "GATEWAY からホストを読めなかった: $GATEWAY" ;;
esac
[[ "$GATEWAY" == https://* ]] || die "GATEWAY は https:// でなければならない(ゲートウェイは TLS のみ受ける)"

command -v "$K6" >/dev/null 2>&1 || die "k6 がない — インストール(root なし, 版固定):
    mkdir -p ~/.local/bin && curl -fsSL https://github.com/grafana/k6/releases/download/v0.54.0/k6-v0.54.0-linux-amd64.tar.gz \\
      | tar xz -C ~/.local/bin --strip-components=1 k6-v0.54.0-linux-amd64/k6 && export PATH=~/.local/bin:\$PATH
  (または K6=<パス>, パッケージは https://grafana.com/docs/k6/latest/set-up/install-k6/)"
[ -f "$K6_DIR/$SCENARIO.js" ] || die "$K6_DIR/$SCENARIO.js がない"
[[ "$USERS" =~ ^[1-9][0-9]*$ ]] || die "USERS は 1 以上の整数"
[[ "$ID_OFFSET" =~ ^[0-9]+$ ]] || die "ID_OFFSET は 0 以上の整数"

# 客の IP の模倣 · 負荷 VM の分割(docs/83 §2.6) — 計算は ops/k6/clients.js と同じ
[ -z "${ENGINE:-}" ] || [[ "$ENGINE" =~ ^(es|postgres)$ ]] || die "ENGINE は es または postgres(回の記録用の名札)"
CLIENT_IPS="${CLIENT_IPS:-0}"
[[ "$CLIENT_IPS" =~ ^[0-9]+$ ]] && [ "$CLIENT_IPS" -le 65536 ] || die "CLIENT_IPS は 0 ~ 65536"
# daily はどこでも客の IP の模倣で — IP 一つなら毎秒 20 が流入制限(IP ごとに毎秒 20)と同じで 429 を測る。実習 · 本番が同じ形でないと基準線を比べられない。
[ "$SCENARIO" != "daily" ] || [ "$CLIENT_IPS" -ge 100 ] || die "daily は客 IP の模擬で(CLIENT_IPS ≥ 100, 普通 2000) — IP 1 つだと流入制限(毎秒 20)を測る"
[ "$SCENARIO" != "daily" ] || [ -z "${STAGES:-}" ] || die "daily は STAGES を受けない — 到着率は RATE(既定 20)"

SPLIT_PART=1; SPLIT_OF=1; TOTAL_RATE="${RATE:-}"
if [ -n "${SPLIT:-}" ]; then
    [[ "$SPLIT" =~ ^([1-9][0-9]?)/([1-9][0-9]?)$ ]] || die "SPLIT は i/n (例 1/2)"
    SPLIT_PART="${BASH_REMATCH[1]}"; SPLIT_OF="${BASH_REMATCH[2]}"
    [ "$SPLIT_PART" -le "$SPLIT_OF" ] && [ "$SPLIT_OF" -le 16 ] || die "SPLIT は 1 ≤ i ≤ n ≤ 16"
    [ -z "${STAGES:-}" ] || die "SPLIT は STAGES と一緒に使わない — 全体の RATE で(VM ごとに RATE/n)"
    [[ "${RATE:-}" =~ ^[1-9][0-9]*$ ]] || die "SPLIT には全体の RATE(整数)が必要 — VM ごとに RATE/n"
    [ $(( RATE % SPLIT_OF )) -eq 0 ] || die "SPLIT の RATE($RATE)は n($SPLIT_OF)で割り切れなければならない"
    RATE=$(( RATE / SPLIT_OF ))
    ID_OFFSET=$(( ID_OFFSET + (SPLIT_PART - 1) * USERS ))   # デモアカウントを VM ごとに別々に(リフレッシュトークンがローテーションする)
fi
# 本番クラスター — 読み取り天井モードでだけ(docs/91 §4-2)
RUN_PUBLIC_URL="$(cluster_public_url)"
if is_prod_url "$RUN_PUBLIC_URL" || [ "${PROD_READONLY:-}" = "1" ]; then
    if [ "${CEILING_STEP:-}" != "1" ]; then
        [ -z "${STAGES:-}" ] || die "本番の読み取りは STAGES を受けない — RATE で(または ceiling で)"
        [ -z "${SPLIT:-}" ] || die "本番の読み取りは SPLIT と一緒に使わない"
    fi
    prod_readonly_guard "$SCENARIO" "${RATE:-}"
    if [ "${CEILING_STEP:-}" != "1" ]; then
        prod_confirm "$SCENARIO · 到着率 $RATE"
        if [ "$SCENARIO" = "daily" ]; then
            prod_silence_start 30 "$SILENCE_DAILY"   # 10 分 + 消費率の窓が落ち着くまで
        else
            prod_silence_start 45
        fi
    fi
fi
CLIENT_IP_OFFSET=$(( (SPLIT_PART - 1) * CLIENT_IPS ))
[ $(( CLIENT_IP_OFFSET + CLIENT_IPS )) -le 65536 ] || die "CLIENT_IPS × n が 65536 を超える"
if [ -n "${START_AT:-}" ]; then
    START_EPOCH="$(date -u -d "$START_AT" +%s 2>/dev/null)" || die "START_AT を読めなかった — 例 2026-10-20T11:00:00Z"
    [ "$START_EPOCH" -gt "$(date -u +%s)" ] || die "START_AT($START_AT)がすでに過ぎた"
fi

# 証明書 — 検証を切らない。デモ CA があればそれを信頼させる(k6 は Go — SSL_CERT_FILE を読む)。
if [ -f "$CA_FILE" ]; then
    export SSL_CERT_FILE="$CA_FILE"
else
    warn "CA_FILE($CA_FILE)がない — システムの信頼ストアで検証する(デモ CA なら証明書エラーで止まる)"
fi

# smoke はアカウント一つで一回
[ "$SCENARIO" = "smoke" ] && USERS=1

# デモのパスワード — ログインするシナリオだけ。長さだけを知らせる。
if [ "$SCENARIO" = "delivery" ]; then
    # 配送試験(docs/108) — 実習のみ(本番は上の prod_readonly_guard が拒否)、管理者デモアカウント · シミュレーション宅配 · 段階値
    lab_cluster_or_die "配送試験"
    [[ "${ADMIN_ID:-}" =~ ^[0-9]+$ ]] || die "ADMIN_ID が無い — ops/30-admin-account.sh promote demo<番号>@demo.invalid で ROLE_ADMIN を与えたデモアカウントの番号"
    if [ "$ADMIN_ID" -ge "$ID_OFFSET" ] && [ "$ADMIN_ID" -lt $(( ID_OFFSET + USERS )) ]; then
        die "ADMIN_ID($ADMIN_ID)が客の範囲(demo$ID_OFFSET ~ $(( ID_OFFSET + USERS - 1 )))内だ — 同じアカウントを二つの VU が使うとリフレッシュトークンが切れる"
    fi
    DELIVERY_STAGE="${DELIVERY_STAGE:-a}"
    [[ "$DELIVERY_STAGE" =~ ^[abcd]$ ]] || die "DELIVERY_STAGE は a · b · c · d(docs/108 §2)"
    [ -z "${STAGES:-}" ] || die "delivery は STAGES の代わりに DELIVERY_STAGE · RATE · DURATION · COUNT で"
    for v in OPERATORS COUNT DRAIN_SECONDS; do
        [ -z "${!v:-}" ] || [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v は整数"
    done
    # 宅配業者 — SIMULATED(アプリ内シミュレーター、既定) | YAMATO · SAGAWA · JAPAN_POST(17TRACK アダプター → 模擬サーバー — HTTP · 毎秒上限を通る、
    # docs/108 §8-1)。17TRACK なら運営者が CM-<現在 epoch>-<CARRIER_STEP_SECONDS>-<注文番号> 送り状を付ける — 模擬サーバーがその時刻で進む。
    CARRIER="${CARRIER:-SIMULATED}"
    case "$CARRIER" in
        SIMULATED)
            sim="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.DELIVERY_SIMULATED_ENABLED}' 2>/dev/null)"
            [ "$sim" = "true" ] || die "ConfigMap DELIVERY_SIMULATED_ENABLED が '$sim' — シミュレーション宅配を有効にし(docs/108 §4) ops/28 --config-only --restart delivery-service"
            step="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.DELIVERY_SIMULATED_STEP_MS}' 2>/dev/null)"
            [[ "$step" =~ ^[0-9]+$ ]] || die "ConfigMap DELIVERY_SIMULATED_STEP_MS を読めなかった: '$step'"
            [ "$step" -le 600000 ] || warn "DELIVERY_SIMULATED_STEP_MS=$step — 一段階 $(( step / 60000 ))分なら DELIVERED までこの回の中に来ない(60000 推奨, docs/108 §4)"
            ;;
        YAMATO|SAGAWA|JAPAN_POST)
            base="$(delivery_17track_base)"
            [ "$base" = "$CARRIERMOCK_URL" ] || die "delivery-service の DELIVERY_17TRACK_BASE_URL が模擬サーバーではない('${base:-設定既定 = api.17track.net}') — 先に ./ops/53-load-k6.sh carriermock on"
            CARRIER_STEP_SECONDS="${CARRIER_STEP_SECONDS:-60}"
            [[ "$CARRIER_STEP_SECONDS" =~ ^[1-9][0-9]*$ ]] || die "CARRIER_STEP_SECONDS は 1 以上の整数(模擬サーバー一段階の秒)"
            step=$(( CARRIER_STEP_SECONDS * 1000 ))
            ;;
        *) die "CARRIER は SIMULATED · YAMATO · SAGAWA · JAPAN_POST" ;;
    esac
fi

if [ "$SCENARIO" = "payment" ]; then
    # カード決済負荷(docs/109 §1 ①) — 実習 · 模擬 PG でのみ。本物の Stripe(設定既定アドレス)なら開始しない
    lab_cluster_or_die "決済負荷"
    base="$(order_stripe_base)"
    [ "$base" = "$PGMOCK_URL" ] || die "order-service の STRIPE_API_BASE_URL が模擬サーバーではない('${base:-設定既定 = api.stripe.com}') — 先に ./ops/53-load-k6.sh paymock on"
    [ -f "$STRIPE_ENV_FILE" ] || die "$STRIPE_ENV_FILE が無い — 実習 Stripe キー(sk_test_ · whsec_)を入れる"
    STRIPE_WEBHOOK_SECRET="$(sed -n 's/^STRIPE_WEBHOOK_SECRET=//p' "$STRIPE_ENV_FILE" | tail -1)"
    [[ "$STRIPE_WEBHOOK_SECRET" == whsec_* ]] || die "$STRIPE_ENV_FILE に STRIPE_WEBHOOK_SECRET=whsec_… が無い"
    export STRIPE_WEBHOOK_SECRET   # k6 の環境変数としてのみ(コマンドライン · 結果ファイルに書かない)
    PAY_FAULTS="$(pgmock_faults)"
    info "Webhook 署名シークレット ${#STRIPE_WEBHOOK_SECRET}文字 · Stripe → $base · 失敗模倣=$PAY_FAULTS"
fi

if [ "$SCENARIO" = "evict" ]; then
    # セッション追い出しの再現(docs/120 §8-1) — 実習だけ。デモアカウントのセッションをわざと失わせる計測なので本番にはかけない
    lab_cluster_or_die "セッション追い出しの再現"
fi

if [ "$SCENARIO" = "order" ] || [ "$SCENARIO" = "smoke" ] || [ "$SCENARIO" = "mixed" ] || [ "$SCENARIO" = "evict" ] || [ "$SCENARIO" = "contention" ] \
   || [ "$SCENARIO" = "connections" ] || [ "$SCENARIO" = "delivery" ] || [ "$SCENARIO" = "payment" ]; then
    [ -f "$PASSWORD_FILE" ] || die "$PASSWORD_FILE がない — 先に USERS=$USERS ./ops/48-bulk-users.sh load"
    DEMO_PASSWORD="$(cat "$PASSWORD_FILE")"
    [ -n "$DEMO_PASSWORD" ] || die "$PASSWORD_FILE が空だ"
    export DEMO_PASSWORD
    info "デモアカウント demo$(printf '%07d' "$ID_OFFSET") ~ demo$(printf '%07d' $((ID_OFFSET + USERS - 1))) · パスワード ${#DEMO_PASSWORD}文字"
fi

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
dir="$OUT/$SCENARIO-$stamp"
mkdir -p "$dir"

# レプリカ — Prometheus から読む。loadgen には kubectl がないので下の deploy · hpa の行が空になり、HPA が測定中に増やしたものは
# kubectl でも開始時点しか見えない(2026-10-18: 0.17% の回がレプリカ 2 か 3 かを CSV を抜き直して初めて分かった)。Pod 数 = そのサービスの
# 生きているスクレイプ対象の数(up == 1)。開始 · 測定中の最大(15 秒間隔) · 終了を残す。
PROM="${PROM:-${PROM_RW:-}}"
PROM="${PROM%/api/v1/write}"
PROM_ENV="${PROM_ENV:-demo}"
[[ "$PROM_ENV" =~ ^[a-z0-9-]+$ ]] || die "PROM_ENV は英小文字 · 数字 · - のみ"
prom_match   # PROM_MATCH
UP="count by (service) (up{$PROM_MATCH} == 1)"
prom_counts() {   # prom_counts <PromQL> → "サービス=数 …" (応答がないか結果が空なら失敗)
    curl -fsS --max-time 10 -G "$PROM/api/v1/query" --data-urlencode "query=$1" 2>/dev/null | python3 -I -c '
import json, sys
r = json.load(sys.stdin)
rows = sorted((x["metric"].get("service", "?"), round(float(x["value"][1]))) for x in r["data"]["result"]) if r.get("status") == "success" else []
if not rows:
    sys.exit(1)
print(" ".join("%s=%d" % row for row in rows))'
}
replicas_line() {   # replicas_line <キー> <PromQL> → meta.txt の一行
    local v
    if v="$(prom_counts "$2")"; then
        echo "$1=$v"
    else
        warn "レプリカを Prometheus($PROM)から読めなかった — up{$PROM_MATCH} があるか"
        echo "replicas_note=Prometheus($PROM)から読めなかった($1)"
    fi
}

# その時の条件 — 前後比較の根拠。秘密はない(イメージの版 · レプリカ · ノード)。
{
    echo "scenario=$SCENARIO"
    echo "gateway=$GATEWAY"
    echo "started_utc=$stamp"
    echo "git=$(git -C "$HERE/.." rev-parse --short HEAD 2>/dev/null || echo '?')"
    echo "users=$USERS id_offset=$ID_OFFSET rate=${RATE:-default} stages=${STAGES:-default} duration=${DURATION:-default}"
    echo "products=${PRODUCTS:-ホームの商品のみ} product_id_offset=${PRODUCT_ID_OFFSET:-1000000} deep_pages=${DEEP_PAGES:-default} name_search=${NAME_SEARCH:-default}"
    echo "spread=${SPREAD:-0} name_pages=${NAME_PAGES:-default} filter_search=${FILTER_SEARCH:-0}"
    echo "browse_mix=${BROWSE_MIX:-}"
    echo "product_pick=${PRODUCT_PICK:-uniform} zipf=${ZIPF:-1.0} hot_share=${HOT_SHARE:-0.01}"
    [ "$SCENARIO" != "connections" ] || echo "connections=$USERS ramp=${RAMP:-2m} hold=${HOLD:-5m} probe_rate=${PROBE_RATE:-5} probe_p99_ms=${PROBE_P99_MS:-300}"
    [ "$SCENARIO" != "mixed" ] || echo "review_rate=${REVIEW_RATE:-1}"
    [ "$SCENARIO" != "payment" ] || echo "payment_pg=$base faults=$PAY_FAULTS refund_share=${REFUND_SHARE:-0.1} second_tab=${SECOND_TAB:-0.05} bad_signature=${BAD_SIGNATURE:-0.05}"
    [ "$SCENARIO" != "delivery" ] || echo "delivery_stage=$DELIVERY_STAGE admin_id=$ADMIN_ID operators=${OPERATORS:-2} count=${COUNT:-} drain_seconds=${DRAIN_SECONDS:-180} carrier=$CARRIER sim_step_ms=$step"
    [ "$CLIENT_IPS" = "0" ] || echo "client_ips=$CLIENT_IPS client_ip_offset=$CLIENT_IP_OFFSET"
    [ -z "${ENGINE:-}" ] || echo "engine=$ENGINE"
    [ "$SPLIT_OF" = "1" ] || echo "split=$SPLIT_PART/$SPLIT_OF total_rate=$TOTAL_RATE start_at=${START_AT:-}"
    [ "$SCENARIO" != "contention" ] || echo "contention_product=${CONTENTION_PRODUCT:-?} stock=${STOCK:-?} rounds=${ROUNDS:-3} hold_seconds=${HOLD_SECONDS:-20}"
    if command -v kubectl >/dev/null 2>&1 && kubectl -n "$APP_NS" get deploy >/dev/null 2>&1; then
        echo "context=$(kubectl config current-context 2>/dev/null || echo '?')"
        kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}deploy {.metadata.name} replicas={.spec.replicas} image={.spec.template.spec.containers[0].image}{"\n"}{end}' 2>/dev/null || true
        kubectl get nodes --no-headers 2>/dev/null | awk '{print "node", $1, $2}' || true
        echo "gateway_limits=$(kubectl -n "$APP_NS" get deploy gateway-server -o jsonpath='{range .spec.template.spec.containers[0].env[*]}{.name}={.value} {end}' 2>/dev/null \
            | tr ' ' '\n' | grep '^GATEWAY_RATE_LIMIT_' | tr '\n' ' ' || true)"
        echo "db_pool=$(kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"="}{.spec.template.spec.containers[0].env[?(@.name=="DB_POOL_SIZE")].value}{" "}{end}' 2>/dev/null \
            | tr ' ' '\n' | grep -E '=[0-9]+$' | tr '\n' ' ' || true)"
        echo "jvm_measure=$(kubectl -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"|"}{.metadata.annotations.ecommerce\.io/jvm-measure}{" "}{end}' 2>/dev/null \
            | tr ' ' '\n' | grep -F '|java_opts=' | cut -d'|' -f1 | tr '\n' ' ' || true)"
        kubectl -n "$APP_NS" get hpa --no-headers 2>/dev/null | awk '{print "hpa", $1, $3, $4, $5, $6}' || true
    else
        echo "kubectl=なし(クラスタ情報なしで)"
    fi
    [ -z "$PROM" ] || replicas_line replicas_start "$UP"
} > "$dir/meta.txt"

args=(run --summary-export "$dir/summary.json"
      -e GATEWAY="$GATEWAY" -e USERS="$USERS" -e ID_OFFSET="$ID_OFFSET" -e SCENARIO="$SCENARIO")
[ -n "${RATE:-}" ] && args+=(-e RATE="$RATE")
[ -n "${STAGES:-}" ] && args+=(-e STAGES="$STAGES")
[ -n "${DURATION:-}" ] && args+=(-e DURATION="$DURATION")
[ "${ALLOW_RATE_LIMIT:-}" = "1" ] && args+=(-e ALLOW_RATE_LIMIT=1)
[ "$CLIENT_IPS" -gt 0 ] && args+=(-e CLIENT_IPS="$CLIENT_IPS" -e CLIENT_IP_OFFSET="$CLIENT_IP_OFFSET")
# ログインだけアカウントごとに別の客 IP — ログイン後のリクエストはユーザーのキーなので測定条件は同じ(clients.js loginPlan)。
LOGIN_IPS="${LOGIN_IPS:-$USERS}"
[[ "$LOGIN_IPS" =~ ^[0-9]+$ ]] && [ "$LOGIN_IPS" -le 32768 ] || die "LOGIN_IPS は 0 ~ 32768"
args+=(-e LOGIN_IPS="$LOGIN_IPS")
[ "$SPLIT_OF" -gt 1 ] && args+=(-e SPLIT="$SPLIT_PART/$SPLIT_OF")
# connections(接続上限、docs/91 §4-1-3) — 増やす · 保持する長さとプローブ。意味 · 上限は k6 が見る(connections-plan.js)。
for v in RAMP HOLD WARMUP; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+[sm]?$ ]] || die "$v は '90s' · '5m' の形"
        args+=(-e "$v=${!v}")
    fi
done
for v in PROBE_RATE PROBE_P99_MS; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v は整数"
        args+=(-e "$v=${!v}")
    fi
done
if [ -n "${BROWSE_MIX:-}" ]; then
    # 名前一つか '種類:比重,…' だけ — 種類 · 比重の意味は k6 が見る(browse-mix.js)。
    [[ "$BROWSE_MIX" =~ ^[a-z_]+(:[0-9]+(\.[0-9]+)?)?(,[a-z_]+:[0-9]+(\.[0-9]+)?)*$ ]] || die "BROWSE_MIX は origin または '種類:比重,…'"
    args+=(-e "BROWSE_MIX=$BROWSE_MIX")
fi
if [ -n "${PRODUCT_PICK:-}" ]; then
    # 詳細の商品選び — uniform(既定) | zipf(ZIPF · HOT_SHARE と共に、ops/k6/product-pick.js)。
    [[ "$PRODUCT_PICK" =~ ^(uniform|zipf)$ ]] || die "PRODUCT_PICK は uniform または zipf"
    args+=(-e "PRODUCT_PICK=$PRODUCT_PICK")
fi
for v in PRODUCTS PRODUCT_ID_OFFSET DEEP_PAGES NAME_SEARCH SPREAD NAME_PAGES FILTER_SEARCH REVIEW_RATE ZIPF HOT_SHARE \
         CONTENTION_PRODUCT STOCK ROUNDS HOLD_SECONDS ROUND_GAP_SECONDS ADMIN_ID OPERATORS COUNT DRAIN_SECONDS \
         REFUND_SHARE SECOND_TAB BAD_SIGNATURE; do
    if [ -n "${!v:-}" ]; then
        [[ "${!v}" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "$v は数字"
        args+=(-e "$v=${!v}")
    fi
done
if [ -n "${PROM_RW:-}" ]; then
    export K6_PROMETHEUS_RW_SERVER_URL="$PROM_RW"
    export K6_PROMETHEUS_RW_TREND_STATS="${K6_PROMETHEUS_RW_TREND_STATS:-p(50),p(95),p(99),max}"
    args+=(-o experimental-prometheus-rw --tag "testid=$SCENARIO-$stamp")
fi
[ "$SCENARIO" != "delivery" ] || args+=(-e "DELIVERY_STAGE=$DELIVERY_STAGE")
[ "$SCENARIO" != "delivery" ] || [ "$CARRIER" = "SIMULATED" ] || args+=(-e "CARRIER=$CARRIER" -e "CARRIER_STEP_SECONDS=$CARRIER_STEP_SECONDS")
[ "$SCENARIO" != "payment" ] || args+=(-e "FAULTS=$PAY_FAULTS")
# daily はタイマー(journal)で回る — 1 秒ごとの進捗行の代わりに要約だけ(-q)。
if [ "$SCENARIO" = "daily" ]; then args+=(--quiet); fi
args+=("$K6_DIR/$SCENARIO.js")

info "シナリオ $SCENARIO → $GATEWAY  (結果: $dir)"
if [ -n "${START_EPOCH:-}" ]; then
    info "START_AT $START_AT まで待つ($(( START_EPOCH - $(date -u +%s) ))秒) — 他の負荷 VM と一緒に開始"
    sleep $(( START_EPOCH - $(date -u +%s) ))
fi
# 終了コードは tee ではなく k6 のもの — 閾値(thresholds)を超えると 99
t0="$(date +%s)"
set +e
"$K6" "${args[@]}" 2>&1 | tee "$dir/summary.txt"
rc="${PIPESTATUS[0]}"
set -e
if [ -n "$PROM" ]; then
    secs=$(( $(date +%s) - t0 + 30 ))   # 最後のスクレイプまで
    [ "$secs" -ge 60 ] || secs=60
    { replicas_line replicas_max "max_over_time(($UP)[${secs}s:15s])"
      replicas_line replicas_end "$UP"; } >> "$dir/meta.txt"
fi
echo "exit=$rc" >> "$dir/meta.txt"
# 書き込みシナリオは終わるとすぐアプリログを取得する — ローテーション · HPA 縮小の前に(save_run_logs)
case "$SCENARIO" in delivery|payment|order|mixed|contention) save_run_logs "$dir" || true ;; esac
case "$rc" in
    0)  info "閾値通過 — $dir" ;;
    99) warn "閾値を超えた(エラー率 · p95) — その段階のサーバー指標を見る(docs/83 §4)。結果: $dir" ;;
    *)  warn "k6 が $rc で終わった — $dir/summary.txt" ;;
esac
exit "$rc"
