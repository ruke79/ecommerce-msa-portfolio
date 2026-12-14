# 72. モデルリファクタリング 2 次のデプロイ手順書 — 元に戻せないデプロイを安全に

> 🕰️ **状態(2026-11-14) — このデプロイ(`b7c5053a45e8`)は 2026-10-10 に終わり、§7 の contract リリースも 2026-11-03 `7ef62043a98f` で本番に入りました**(order 29 · user 19 · catalog 24 · 列 0 · 無効インデックス 0、[docs/85 §8-2](85-release-deploy-runbook.md))。下の「状態 · デプロイ完了 · 事前点検」と §1 ~ §6 は当時の記録です。§3 のバックアップコマンドは今もデプロイ前の手動バックアップ手順として使います(2026-11-02 の記録まで反映)。今の本番バージョン · 次のデプロイは docs/85 を見ます。
>
> **状態(2026-10-06)** — 対象バージョンは **`b7c5053a45e8`** です(パイプライン緑)。`d7f87c9` 以降に加わったのは user の猶予トークン長チェック(a906312)、文書、デプロイの手動実行化(B-75)だけです。機能フラグ(docs/74、`c291eba` 以降)は**このデプロイが安定した後に別途**出します — そのため Run workflow のバージョンを空にせずこの SHA を入れます(空にするとデフォルトブランチの最新 = フラグまで一緒に出る)。何をなぜ直したかは [docs/62 §18](62-engineering-casebook.md)、デプロイスクリプト自体は [docs/36](36-deployment-pipeline.md)・[docs/33](33-deploy-runbook.md) です。
>
> **デプロイ完了(2026-10-10)** — インスタンス上で `ops/28-deploy.sh local b7c5053a45e8` により手作業でデプロイ、328 秒、スモーク通過(4 通過・0 失敗・5 省略)。リポジトリに本番デプロイ用ランナー(`oci-ampere`)がないため Actions ではなく手作業で行い、作業コピーは先に対象コミットへ `git switch --detach` しました(Actions も対象コミットをチェックアウトして同じスクリプトを動かす — 別のコミットのマニフェストが混ざらないように)。サガ E2E(決済)は手動確認の項目です。
> デプロイ後の確認(§5): Flyway は cart 5・chat 9・catalog 18・order 25・pay 7・notification 11・user 16、新しいインデックス・制約(`uq_cart_user`・`uq_participant_room_member`・`uq_orders_order_address`・`idx_payment_tracking`・`idx_review_product`・`LOGIN_CHALLENGE` の check)がすべてあり、旧 `idx_payment`・`idx_review` はなし、パスキーの表あり、番号のまま残ったお知らせ・ラージオブジェクト 0、全サービス `b7c5053a45e8` で READY。chat の時刻補正は 1 回目で 7 件(Mongo `chat` の全件 — 旧コードが書いたメッセージだけだった)。`productdb` の `public` スキーマに残る古い Flyway 履歴(V5)はスキーマを `product` へ移す前のもので、今回のデプロイとは無関係です。
>
> **事前点検(2026-10-09)** — 本番は **`a813ae314f8c`**(2026-10-01 のコミット、kubectl で全サービス同じタグ)です。§2 の点検はすべて想定どおりでした — Flyway は cart 4・chat 8・catalog 17・order 24・pay 6・notification 10・user 14、重複・OID・ラージオブジェクト・許可外のメール種別はすべて 0。したがって V5・V9 が削除する行はなく、V11 の check も通ります。

今回のデプロイは **自動ロールバックが無効になるデプロイ** です。catalog V18 が元に戻せないマイグレーション(ROLLBACK-UNSAFE)だからです。そこで通常のデプロイに加えて、**事前点検・バックアップ・デプロイ中の禁止事項・デプロイ後の確認** をこの文書の順に行います。

1 次のモデル修正(user V16 など)はまだ本番に出ていません(本番の user は V14) — 同じデプロイで一緒に出ます。デプロイは常に一つのバージョン(コミット SHA)で全サービスです。

## 1. 何が変わるか

| サービス | 変更 | 内容 | 元に戻す |
|---|---|---|---|
| cart | V5 | ユーザーごとの重複カートを最新の一つにまとめ(**行を削除**)、`user_id` をユニークに | イメージを戻すだけでよい |
| chat | V9 | 同じ(ルーム, 会員)の参加の重複を削除 + ユニーク | イメージを戻すだけでよい |
| chat | 起動時にバックグラウンド | Mongo の会話インデックス作成、旧メッセージ時刻 +9 時間(15 分後に 2 回目) | 無効化: `chat.message-maintenance.enabled=false` |
| catalog | V18 | お知らせ本文をラージオブジェクト(OID)から本文へ移し、ラージオブジェクトを解放 | **不可 — ROLLBACK-UNSAFE** |
| order | V25 | `order_address.order_id` の NOT NULL を解除、`tax_price` の既定値 0、注文ごとの住所ユニーク | イメージを戻すだけでよい |
| pay | V7 | `tracking_id` インデックス、ユニークと重複していた `idx_payment` を削除 | イメージを戻すだけでよい |
| notification | V11 | メール種別の check に `LOGIN_CHALLENGE` を追加(check を消して作り直す — 許可外の行があると失敗、§2) | イメージを戻すだけでよい(許可値を増やすだけ) |
| user | V15 | パスキー資格情報の表 `users.passkey_credential` を新規作成 | イメージを戻すだけでよい(旧イメージは使わない) |
| user | V16 | レビュー本文を含む `idx_review` を削除(長い韓国語レビューが B-tree の上限で拒否されていた)、`product_id` インデックス | イメージを戻すだけでよい |
| frontend | — | 注文詳細の税金行を「込み」に | — |

サービス同士が絡む契約の変更はありません — `OrderDto.taxPrice` の削除は JSON のフィールドが消えるだけで読む箇所はなく、`CouponStatus.EXPIRED` はどの行も持っていませんでした。そのため **サービス間のデプロイ順は関係ありません**(ゲートウェイを最後にするのは `ops/28` が常に守ります)。

## 2. 事前点検 — 本番 DB、読み取りのみ

マイグレーションが何を変えるかを先に見ておきます。数字はデプロイ後の確認(§5)と比べます。件数だけを見ます — ユーザー id・メールアドレスは出力しません。

```sql
-- 各サービスの DB: 今適用されているバージョン — 本番バージョン(a813ae314f8c)なら cart 4・chat 8・catalog 17・order 24・pay 6・notification 10・user 14。
-- 違えば止める: この表(§1)が前提とした出発点ではない。
SELECT max(version::int) FROM flyway_schema_history WHERE success;

-- cart DB: まとめられる重複カート
SELECT user_id, count(*) FROM cart.cart GROUP BY 1 HAVING count(*) > 1;

-- chat DB: 削除される重複参加
SELECT room_id, member_id, count(*) FROM participant_chat_room GROUP BY 1, 2 HAVING count(*) > 1;

-- catalog DB: OID で保存されたお知らせの数・ラージオブジェクトの数
SELECT count(*) FROM content.notice WHERE body ~ '^[0-9]+$';
SELECT count(*) FROM pg_largeobject_metadata;

-- order DB: 同じ住所を指す注文 — あれば V25 はユニークを作らず NOTICE だけを残す
SELECT order_address_id, count(*) FROM orders.orders
 WHERE order_address_id IS NOT NULL GROUP BY 1 HAVING count(*) > 1;

-- notification DB: V11 が作り直す check の外にあるメール種別 — 0 であること(あれば V11 が失敗し notification が起動しない)
SELECT count(*) FROM notification.mail_message
 WHERE kind NOT IN ('REGISTRATION_CONFIRM', 'PASSWORD_RESET', 'LOGIN_CHALLENGE', 'ORDER_PLACED',
                    'PAYMENT_COMPLETED', 'PAYMENT_FAILED', 'PAYMENT_REFUNDED', 'SHIPPING_UPDATED',
                    'ORDER_COMPLETED', 'COUPON_ISSUED', 'SECURITY_ALERT', 'RESTOCK_AVAILABLE');
```

本番クラスタ内の PostgreSQL ではこう実行します(catalog は `productdb`、スキーマ `product`):

```bash
q(){ kubectl -n postgres exec -i deploy/postgres -- psql -U postgres -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }
for db in cartdb chatdb productdb orderdb paydb notificationdb userdb; do
  echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
done
```

**2026-10-09 の結果** — バージョンは上の想定値どおり、残りのクエリはすべて 0(重複カート・重複参加・OID のお知らせ・ラージオブジェクト・同じ住所の注文・許可外のメール種別)。

## 3. バックアップ — 必須

V18 は元に戻せず、V5・V9 は行を削除し、時刻の補正は Mongo の文書を変えます。

`ops/08`・`ops/10` は DB に外から接続するスクリプトなので、この本番構成には合いません — PostgreSQL はクラスタ内の Pod(`postgres` 名前空間)で既定の `pg_hba` がリモートの replication を拒否し、MongoDB は **Atlas**(chat の `SPRING_DATA_MONGODB_CLIENT`、クラスタ内の `mongodb` は 0/0)です。そこで Pod 内のツールで取得してサーバーに受け取ります。パスワードは画面・ファイルに出ません(PostgreSQL は Pod 内のローカル接続、Atlas は Secret を一時 Pod の環境変数にだけ渡す)。

🧰 **スクリプトで(2026-12-05 — 推奨)**: 下の手作業を `./ops/72-predeploy-backup.sh` が一度に行う — tmux の中で `check` → `take latest`(または `running` · 12 桁の SHA)。段階ごとに結果を確かめ(exit · `backup_label` 1 · `dump complete` · gzip · 残ったダンプセッション 0)ずれたら止まり、全部通って初めて `pre-<V>-<UTC>` の名前を付ける(失敗は `failed-pre-…` — ノード外の取得 · ops/63 は見ない)。バックアップ時間帯 · tmux の外 · 残ったダンプセッション · ディスク不足は取る前に拒否、Mongo の一時 Pod はどう終わっても消す。下の手作業はスクリプトを使えないとき · 何をしているか見るとき。

**本番ノードに ops/72 がないとき** — 本番のチェックアウトで `git pull` しない(ops/45 の冒頭)。次のどちらか:

```bash
cd ~/ecommerce-msa                                          # 本番のチェックアウト(違えばそのパス)
git fetch origin main

# ① すぐデプロイする(推奨) — チェックアウトを最新の緑のコミットへ。ops/28 … latest もチェックアウトがそのコミットでないと動かない
V=$(./ops/tools/latest-green.sh); echo "$V"
git merge-base --is-ancestor 38d6c3983 "$V" && echo "ops/72 あり" || echo "まだ CI が緑でない — ② へ"
git switch --detach "$V"

# ② チェックアウトはそのまま — ファイル一つだけ取り出す(リポジトリの ops/ に置く — 外に置くと take latest が ops/tools/latest-green.sh を見つけられない)
git show FETCH_HEAD:ops/72-predeploy-backup.sh > ops/72-predeploy-backup.sh && chmod +x ops/72-predeploy-backup.sh
```

- ② で取り出したファイルは追跡されないファイル — 後で `git switch` が "untracked working tree files would be overwritten" で拒否するので、switch の前に `rm ops/72-predeploy-backup.sh`。
- その後 tmux の中で `./ops/72-predeploy-backup.sh check` → `take latest`。

⚠️ **インスタンス内の `tmux` で流します。** ダンプ中に ssh や `kubectl exec` のストリームが切れると、Pod 内の `pg_dump` は受け手のない出力に詰まったまま **トランザクションを開いたまま残ります**(`idle in transaction` · 全表に ACCESS SHARE)— その後の `DROP COLUMN` · `ALTER TABLE` がその後ろに並び、その表の要求がすべてその後ろに並ぶ。ダンプファイルはその DB から抜ける(下の 2026-11-02 の記録)。

**`V` を手で書き写さない** — 用途に応じて次の三つのどれかで埋める(いずれも 12 桁の小文字 16 進が出る):

```bash
# ① これからデプロイするのが `ops/28 … latest` だ(推奨)— ops/28 が選ぶまさにそのコミット
V=$(./ops/tools/latest-green.sh)          # build.yml の push が成功した最新のコミット(= イメージがある)

# ② 特定のブランチの最新コミットでデプロイする
git fetch origin main      # ⚠️ 本番のチェックアウトで git pull しない(ops/45 の冒頭)
V=$(git rev-parse --short=12 FETCH_HEAD)

# ③「いま動いているもの」をバックアップする(戻り先 · デプロイと無関係な定期バックアップ)
V=$(kubectl -n ecommerce get deploy gateway-server -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*://')

# どれで入れても必ず目で確かめる — 12 桁でなければ newb が拒否する
echo "$V"; [[ "$V" =~ ^[0-9a-f]{12}$ ]] && echo "✅ 12 桁" || echo "⛔ やり直し"
```

- ② の `FETCH_HEAD` は**いま取得したそのブランチの先端**だ — チェックアウトを動かさないので、本番の `git switch --detach <本番 SHA>` の状態がそのまま保たれる(あの罠)。
- ① と ② が違うなら、② は**まだ CI が緑でないコミット**かもしれない — そのバージョンにはイメージがなく `ops/28` が止まる。デプロイ前のバックアップなら ① を使う。
- ③ は `ops/28 --rollback` の対象(直前の本番バージョン)と同じ値なので、バックアップのフォルダ名だけで「どのバージョンの状態のバックアップか」が分かる。

```bash
# ⚠️ ブロックをまとめて貼り付けない — 一行ずつ、コメントの期待値を見て次の行へ。
tmux new -A -s backup          # 切れたら再び ssh して同じコマンドでつなぐ — B · V はそのまま残る
set -o pipefail
newb(){ [[ "$V" =~ ^[A-Za-z0-9._-]+$ && "$V" != REPLACE_ME ]] || { echo "⛔ V を対象バージョンに: [$V]"; return 1; }; B=~/backups/pre-$V-$(date -u +%Y%m%dT%H%M%SZ) && mkdir -p "$B" && echo "B=$B"; }
ok(){ [[ -d "$B" && "$B" == "$HOME/backups/pre-"?*-20*Z ]] || { echo "⛔ B が空か不正: [$B] — newb から"; return 1; }; }
V=REPLACE_ME                   # 上の ① 〜 ③ のどれかで埋める(手で書かない、例: V=50ef7995e94d)— <…> の山括弧は bash がリダイレクトとして読む
newb && df -h ~ | tail -1      # B=/home/ubuntu/backups/pre-<V>-<時刻> を見て次の行へ
ok && kubectl -n postgres exec deploy/postgres -c postgres -- pg_basebackup -U postgres -D - -Ft -X fetch --checkpoint=fast | nice gzip -1 > "$B/pg-base.tar.gz"; echo "exit=${PIPESTATUS[*]}"   # exit=0 0
ok && tar -tzf "$B/pg-base.tar.gz" | grep -c backup_label                                # 1
ok && kubectl -n postgres exec deploy/postgres -c postgres -- pg_dumpall -U postgres | gzip > "$B/pg-all.sql.gz"; echo "exit=${PIPESTATUS[*]}"   # exit=0 0
ok && gzip -t "$B/pg-all.sql.gz" && zcat "$B/pg-all.sql.gz" | tail -1                   # -- PostgreSQL database cluster dump complete
kubectl -n postgres exec deploy/postgres -c postgres -- psql -U postgres -tAX -c "select count(*) from pg_stat_activity where application_name ~ '^pg_(dump|dumpall|basebackup)'"   # 0 — 止まって残ったダンプなし(03:00 UTC のバックアップの窓の外で — その時刻は CronJob の pg_dump がいる)

ok && kubectl -n ecommerce run mongo-backup --image=mirror.gcr.io/mongo:7 --restart=Never --overrides='{"spec":{"containers":[{"name":"mongo-backup","image":"mirror.gcr.io/mongo:7","command":["sleep","1800"],"env":[{"name":"MONGO_URI","valueFrom":{"secretKeyRef":{"name":"ecommerce-secrets","key":"SPRING_DATA_MONGODB_CLIENT"}}}]}]}}'
ok && kubectl -n ecommerce wait --for=condition=Ready pod/mongo-backup --timeout=180s
ok && kubectl -n ecommerce exec mongo-backup -- sh -c 'mongodump --uri="$MONGO_URI" --db=chat --archive --gzip --quiet' > "$B/mongo.archive.gz"; echo "exit=$?"   # exit=0
ok && gzip -t "$B/mongo.archive.gz" && ls -l "$B/mongo.archive.gz"
kubectl -n ecommerce exec mongo-backup -- sh -c 'mongosh "$MONGO_URI" --quiet --eval "const d=db.getSiblingDB(\"chat\"); d.getCollectionNames().forEach(c => print(c + \": \" + d.getCollection(c).estimatedDocumentCount()))"'
kubectl -n ecommerce delete pod mongo-backup --ignore-not-found
ls -l "$B"                     # ファイル三つ、0 バイトなし
```

- `ok` は `$B` が今回作った `~/backups/pre-<V>-<時刻>` のときだけ次のコマンドを流す — 空(新しいシェル · `unset`)か別のパスなら何も始めない。新しいシェルなら `newb` で新しいフォルダを作るか、続けるときは `B=$(ls -d ~/backups/pre-$V-* | tail -1)`。
- **2026-11-02 の記録(二つ目)**: 同じ日のデプロイ前バックアップで ① `B=~/backups/pre-<バージョン>-…` をそのまま流し、`<バージョン>` がリダイレクトとして読まれて `B=~/backups/pre-` になり、ブロックの残りがそのフォルダに流れた(`pg-base.tar` 4.8G · ダンプ二つは 0 バイト)。② 消した後 `unset B` の状態でブロックを貼り直し、パスが `/pg-base.tar` になって書き込みは拒否されたが、`pg_dumpall` は Pod 内で始まり受け手なしでセッションが 2 つ残った(`exit=141 1`)— 切って取り直した。そこで `V` · `newb` · `ok` と「一行ずつ」を加えた。
- `kubectl exec` に `-t` を付けません — 端末モードになるとバイナリ出力が壊れます。
- 正常: `backup_label` が 1、ダンプの末尾に `dump complete`、Mongo はコレクションごとの文書数。物理バックアップ(`pg-base.tar.gz`)は全体をその時点へ、論理ダンプ(`pg-all.sql.gz`)は表一つ(例: お知らせ)を戻すときに使います。
- **2026-10-10 の実測**: DB 全体 4,767 MB → `pg-base.tar` 4.7G・`pg-all.sql.gz` 304M、Mongo は `chat` 7 件・`auto_sequence` 1 件(936 バイト — 小さいのが正常)。サーバーのディスク空きは 30G から約 25G。
- **2026-12-14**: 物理バックアップを圧縮する — `pg-base.tar.gz`(`nice gzip -1`)。実測(12-12 のバックアップ、DB 約 11G): 11.1G → 2.8G、論理ダンプまで一組 12G → 約 3.6G。無圧縮では最新 2 個を残すだけで本番ディスクが 82% だった。`ops/72` のディスク基準も DB × 1.3 → × 0.5 + 2GiB。復元は `tar -xzf`、それ以前のフォルダは `pg-base.tar` のままで `verify` は両方を検査する。後ろが切れた tar も検出する(以前は先頭の `backup_label` だけ数えて通っていた)。
- バックアップは本番ディスクに同居しています — デプロイが安定したら別のマシンへ移します。Atlas M0 には自動バックアップがありません。
  🕰️ 2026-10-20: `pre-b7c5053-*` はノードの外へ移し、本番ディスクから消した。毎日の自動バックアップ · ノード外への取得は [docs/22 §2](22-alerting-and-backup-automation.md)(`k8s/85`)。
- 末尾に `dump complete` がない、`exit` が 0 でない、または最後の点検が 0 でないとき: バックアップの窓(03:00 UTC · 月曜 05:00 の復元訓練)の外で残ったダンプのセッションを切り(`select pg_terminate_backend(pid) from pg_stat_activity where application_name ~ '^pg_(dump|dumpall|basebackup)'` — ダンプは読むだけなので切っても失うものはない)、最初から取り直します。そのフォルダの `pg-all.sql.gz` は使いません。
- **2026-11-02 の記録**: contract リリース([docs/85 §8-2](85-release-deploy-runbook.md))の事前点検で orderdb に 30 秒を超えるトランザクションが 1 — `postgres` · `pg_dump` · `local` · `idle in transaction`(`ClientRead`)· **9 日 2 時間 57 分**(2026-10-24 ~12:45 UTC、`6501d3fd8e60` のデプロイ前の手動バックアップのころ)。この節の `pg_dumpall` が接続の切れたまま orderdb で止まり、orders の表すべてに ACCESS SHARE を持っていた — そのまま V29 を流していたら `DROP COLUMN` の後ろで注文の要求がすべて止まっていた。書き込みなし(`backend_xid` なし)なので `pg_terminate_backend` で切った。毎日 03:00 の `postgres-backup` CronJob は同じ ACCESS SHARE なのでぶつからず、9 日とも Complete。9 日間のスナップショットの影響(デッドタプル)は orders の表ごとに数十件だけだった。その日の `pg-all.sql.gz` は orderdb から抜けている(pg_dumpall は DB 名の順)。そこで `tmux` · `pipefail` · 最後の点検を加えた。

## 4. デプロイ

### 4-1. デプロイ中に守ること

- 🔴 **デプロイが終わるまで管理者のお知らせ編集を止めます。** ローリング中は旧 catalog Pod が残っており、その Pod でお知らせを保存すると本文が再び OID で保存されます。V18 はもう済んでいるので、その行は番号のまま残ります(§5 のクエリで見つけられます)。
- ローリング中に一時的に起きること — すべて想定どおりです。
  - 旧 catalog Pod がお知らせの読み込みに失敗することがあります(新しい Pod に替われば消えます)。
  - 旧 chat Pod が書いたメッセージは 9 時間早いまま保存されますが、15 分後の 2 回目の補正が同じ基準時刻で拾います。
  - 旧 order Pod が決済前の注文を破棄すると、住所の行が一つ残ることがあります(注文は削除されます)。
- インデックスの作成(cart・chat・order・pay)はその表への書き込みを一時的に止めます。今の表の大きさなら数秒です。

### 4-2. 実行

1. CI が対象コミットのイメージを作ったか確認します(タグ = コミット SHA)。`b7c5053a45e8` はパイプライン #497 が緑です。
2. Actions → `deploy (OCI Ampere)` → Run workflow にバージョン(コミット SHA)を入れて実行します — 実行がそのまま承認です(自動デプロイはない、docs/36 §6)。内部では `ops/28-deploy.sh <環境> <バージョン>` で、手作業でも同じコマンドです。
   - リポジトリの Settings → Actions → Runners に **`oci-ampere` ラベルのランナーがあること。** なければデプロイジョブはランナーを待ったまま終わりません。その場合はどちらかです。
     - ランナー登録(docs/36 §6.1 の 4、`ops/40-deploy-runner.sh`) — 最新のランナーを取得するので、Node 24 のアクションに必要な 2.327.1 以上になります。
     - またはインスタンス上で手作業: まず `./ops/28-deploy.sh --report` で前回のデプロイの環境名を見て、同じ環境で `./ops/28-deploy.sh <環境> b7c5053a45e8`(デプロイワークフローの既定値は `local`)。履歴ファイルが同じなので `--report`・`--rollback` がそのまま続きます。
3. 開始時に **「元に戻せないマイグレーション(ROLLBACK-UNSAFE)がこの範囲にあります」** という警告と V18 のパスが出ます — 正常です。このデプロイは失敗しても自動ロールバックせず、`--rollback` も拒否されます。
4. 1 段階目: ゲートウェイを除く全サービス。各サービスは起動時に自分のマイグレーションを適用します。
5. 2 段階目: ゲートウェイ → スモーク(`ops/06`)。

## 5. デプロイ後の確認

```sql
-- 各サービスの DB: 適用されたバージョン(cart 5・chat 9・catalog 18・order 25・pay 7・notification 11・user 16)
SELECT max(version::int) FROM flyway_schema_history WHERE success;

-- catalog: 番号のまま残ったお知らせがなく、ラージオブジェクトが 0
SELECT notice_id FROM content.notice WHERE body ~ '^[0-9]+$';
SELECT count(*) FROM pg_largeobject_metadata;

-- cart・chat: 重複が消えた(§2 のクエリが 0 行)
```

- **chat のログ**: `옛 메시지 시각 보정: N건을 +9시간 옮겼다` — 15 分後の 2 回目も見ます。失敗すると `대화 기록 정비(…) 실패` の警告が残り、次の起動で再実行されます。
- **order のログ**: V25 の `NOTICE: 같은 배송지를 가리키는 주문이 있어 …` が出ていないこと。出ていれば住所のユニークが作られていません — データを確認してから手で作ります。
- **画面**: 注文を一つ作り、注文詳細に「税込み」が出るか。DB では新しい住所の `order_id` が NULL、注文の `tax_price` が 0。
- **任意**: Redis の旧ルームハッシュは読む箇所がありません — `DEL CHAT_ROOM` で消して構いません。

## 6. 失敗したら — 前に進めて直す

- 失敗したサービスは旧 Pod が動き続け(ローリングが止まった状態)、成功したサービスは新バージョンのまま残ります。`ops/28` が新しい Pod の起動エラーを出力します — 直したイメージで再デプロイします。
- どうしても戻す必要があるなら、**スキーマを先に** 戻してからだけ: `FORCE_UNSAFE_ROLLBACK=1 ./ops/28-deploy.sh <環境> --rollback`(前回のデプロイと同じ環境 — 本番は `local`、§4-2)。V18 の場合はお知らせ本文を再びラージオブジェクトに入れる必要があります(§3 のバックアップから復元するほうが簡単です)。お知らせは運用者しか書かないので、戻さずにお知らせ画面だけが一時的に止まるほうが通常はましです。

## 7. 次のリリース — contract

今回のバージョンが安定し、戻すことはないと判断できたら(例: 1 週間後)、新しいマイグレーションで削除します。

```sql
-- ROLLBACK-UNSAFE: 列を削除する — このバージョンより前のイメージは order_address.order_id・orders.tax_price を使う。
ALTER TABLE orders.order_address DROP COLUMN IF EXISTS order_id;   -- 外部キー・idx_order_address・ユニークも一緒に消える
ALTER TABLE orders.orders DROP COLUMN IF EXISTS tax_price;
```

列の削除は破壊的な変更なので `-- ROLLBACK-UNSAFE:` の宣言が必要です(ガード B-54)。エンティティは既に二つの列を使っていないので、コードの変更はありません。

→ 2026-10-31 コミット: order `V29__contract_order_address_order_id_tax_price.sql`(上の二文)、user V19(ログイン失敗ロックの旧列二つ)、catalog V24(旧名前インデックス — `DROP INDEX CONCURRENTLY`)。手順 · 確認は [docs/85 §8-2](85-release-deploy-runbook.md)。

→ ✅ 適用済み(2026-11-03 `7ef62043a98f` — 最初の対象 `50ef7995e94d` は CI ランナーが止まっていてイメージがなかった): デプロイ後 order 29 · user 19 · catalog 24 · 列 0 · 無効インデックス 0 · 再起動 0。
