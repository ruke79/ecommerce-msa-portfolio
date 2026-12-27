# 131. Kafka メッセージ ランブック — DLT へ行ったとき · saga-projection が止まったとき · 戻すとき · 畳み直したいとき

> 🌐 日本語

作成 2026-12-22(ユーザー — 「文書を全数調査して、ランブックがないものを全部埋めて」) · 状態 ✅ §3 はラボで 2 回実行したコマンド · ⚠️ はラボ未検証
アラートの第一歩: [docs/124](124-alert-runbook.md) · DLT の設計: [docs/11 §3](11-observability-and-kafka-reliability.md) · [docs/12](12-dlq-rollout-idempotency-alerts.md) · saga-projection のデシリアライズ処理: [docs/55 §7 · §8](55-zero-downtime-migrations.md) · 再処理ツール: `ops/56-dlt-replay.sh`

## 0. 何が起きたか — まず選ぶ

| アラート · 症状 | 意味 | 節 |
|---|---|---|
| `KafkaDeadLetterPublished` | 再試行(1 · 2 · 4 … 30 秒、10 回 · 約 3 分)でも処理できなかったレコードが `<トピック>.DLT` へ行った。そのレコードの**後ろは処理され続ける** | §1 → §2 |
| `SagaProjectionHalted` | saga-projection が未知の書き込みスキーマに当たり、**すべての Pod が**止まった。自分では戻らない | §3 |
| `SagaProjectionSkippedRecords` | 読めないレコードを 1 つ飛ばした。その注文のサーガ · タイムラインに 1 コマ抜ける | §4 の最初の行 |
| サーガ照会 · 注文進行タイムラインが間違っている · 空 | 読みモデルだけの問題。注文自体は無事 | §4 |
| `KafkaConsumerLagHigh` なのに DLT は静か | 遅いか、1 レコードで再試行中 | §5 |

### 0-1. どの Kafka か

| 形 | コマンドを実行する場所 | `ops/56` |
|---|---|---|
| ブローカー 1 台(`deploy/kafka`、k8s/90) | `kubectl -n kafka exec -i deploy/kafka --` | 既定値のまま |
| ブローカー 3 台(docs/126 — ラボは今この形) | `kubectl -n kafka exec -i kafka-ha-a-0 --` | `KAFKA_EXEC="kubectl -n kafka exec -i kafka-ha-a-0 --"` |

アプリがどちらにつながっているかは ConfigMap の `KAFKA_URL` で見る。ラボでは古い `deploy/kafka` もまだ動いていて、そこでグループを見ると**「メンバーなし」**と出た — 違うブローカーを見ていたのである。

```
kubectl -n ecommerce get cm ecommerce-config -o jsonpath='{.data.KAFKA_URL}'; echo
KX="kubectl -n kafka exec -i kafka-ha-a-0 --"        # ブローカー 1 台なら deploy/kafka
$KX kafka-consumer-groups --bootstrap-server localhost:9092 --describe --group <グループ> --state
```

---

## 1. DLT にレコードが来た — 判定の順序

| 段階 | コマンド · やること | 判断 |
|---|---|---|
| ① 何が · どのグループで | `./ops/56-dlt-replay.sh list <トピック>.DLT` | 位置 · キー · 元の位置 · **失敗したグループ** · 例外。値は表示しない(個人情報) |
| ② なぜ | そのグループのサービスのログ(元の位置の時刻あたり) | 4 つのどれか: **一時障害**(DB · 他サービスが 3 分以上なかった) · **コードのバグ** · **壊れたペイロード** · **ローリングデプロイ中に古い Pod が知らない型**(docs/55) |
| ③ 原因を直す | 障害は終わったか · イメージのデプロイ · データ修正 | 直す前に戻すと同じ場所にまた隔離される(`list` に「一度戻したもの」) |
| ④ 戻すか | **§2 の表** — 同じトピックの**すべてのグループ**がもう一度受け取る | 戻さないなら §2 の「手で合わせる」 |
| ⑤ 見せる → 送る | `./ops/56-dlt-replay.sh replay <トピック>.DLT <パーティション> <オフセット>` → 同じ行に `APPLY=1` | 送った位置(→ 新しいオフセット)を作業記録に書く — 二度送らないように |
| ⑥ 終わりの条件 | そのトピックが意味する状態(§2 の最後の列)が合い、新しい DLT 積み上げなし | DLT のレコードは消さない — 14 日で消える |

## 2. トピックごとに — 戻すと · 戻さないと

`ops/56` はレコードを**元のトピックに**入れる。そのトピックを読むグループすべてがもう一度受け取る。下の「もう一度受け取ると」の列は、グループごとの重複除去の仕組みである(コード調査 2026-12-22)。

| トピック | グループ(サービス) | もう一度受け取ると | 戻さないと失うもの → 手で合わせる |
|---|---|---|---|
| `order` | payment-request(pay) · notification-order · saga-projection | pay は注文 + 要求状態で除去し、**保存してある決済応答を `payment` にもう一度出す** → 下の `payment` の 4 グループももう一度受け取る(すべて除去する) | 決済確認 · 返金要求が pay に届いていない → pay の決済行 · アウトボックス |
| `payment` | payment-response(order) · coupon-used · delivery-payment · notification-payment · saga-projection | すべて除去する。ただし order は**すでに取消 · 返金された注文**なら「プロバイダのコンソールで返金」エラーログ + `order.payment.inactive_order` を出す — 戻したせいの**誤警報** | 注文が決済前のまま残る(在庫差し引き · カートを空にする処理なし) · **クーポンが NOT_USED のまま残り、別の注文でまた使われる** · **決済済みの注文が配送されない、または返金された注文が出荷前に取り消されない** → 注文の状態 · `coupon.used_order_id` · `delivery.order_id` |
| `product-update` | product(catalog) | 処理台帳(`order-<id>`)が除去する | **在庫が差し引かれず**、不足も検知されないので自動返金がない → `product.processed_event` に `order-<id>` がない注文 |
| `cart-empty` | cart | 処理台帳(`cart-empty-<orderId>`) | 注文した商品がカートに残る → お客様のカート |
| `cart-rollback` | cart-rollback | 除去しない — 合計を計算し直して割引を 0 に(同じ結果) | 決済失敗の後もクーポン割引がカートに残る |
| `coupon-use` | coupon(cart) | 除去しない — 割引合計を上書きする。⚠️ **遅れて戻すと古い割引がよみがえることがある**(その間にカートが変わっていたら戻さない) | カートに割引が見えない |
| `coupon-rollback` | coupon | USED で、その注文のものであるときだけ戻す | 失敗 · 返金された注文の**クーポンが USED のまま残る**(お客様がクーポンを失う) → `coupon` 行 |
| `stock-shortage` | order-stock-shortage | 注文の不足欄で除去する | **ない商品の代金を受け取り、自動返金がない** → docs/129 · 手動返金 |
| `delivery-status` | order-delivery-status · notification-delivery | 処理台帳(`delivery-status:<id>:<状態>`) · 通知キー | 注文の状態が遅れる(例: 配送中なのに PAID) |
| `delivery-resync` | delivery-resync | 注文の今の状態で計算し直す | 不足していた商品が出荷リストに残る |
| `user-created` | user-2(coupon) · user-3(chat) | 名前 · ユーザーで確認 | 登録クーポンがない · チャットのメンバーがいない |
| `user-deleted` | chat-user-deleted | 匿名化は何度やっても同じ | **チャットに個人情報(名前 · 写真)が残る** — 必ず戻す |
| `user-deleted` | notification-user-deleted | 削除は何度やっても同じ | **退会した会員のメール · 電話番号が通知 DB に残る** — 必ず戻す |
| `user-updated` | chat-user-updated | `updatedAt` が前にだけ進む | チャットの古いニックネーム · 写真 |
| `chat` | chat · notification-chat | 保存は `_id` で除去されるが、**部屋にもう一度プッシュし、相談デスクをもう一度呼ぶ** | 履歴にメッセージがない。古いものなら戻さないほうがよい |
| `search-performed` | search-log(catalog) | **除去しない — 検索数が二重に足される** | 統計が少し少なく数えられる → **戻さない** |
| `product-stock`(再入荷) | notification-product-stock | ⚠️ 通知キーで除去するが、処理が**今の在庫を見ずに**まだ通知を受けていない購読者全員に送る — 元の出来事の後に購読した人に**誤った「再入荷」通知** | 再入荷通知がない。今も在庫があるときだけ戻す |
| その他の通知トピック(`notice-published` · `event-started` · `coupon-issued` · `security-alert` · `order-completed` · `order-refunded` · `support-reply` · `user-presence` · `outgoing-mail`) | notification-* | `notification.source_event_id` UNIQUE · メールは `mail_message.source_event_id` UNIQUE | お客様に通知 · メールが届かなかった |

**saga-projection** も `order` · `payment` · `order-status` を読む(EOS — グループごとの除去の仕組みは別にない)。
- タイムライン(`order-status`)は同じ eventId を一度だけ入れる — 戻してもコマは増えない。
- サーガの状態は**遅れて来た決済応答が勝つ**(`SagaStateReducer`)。その間に注文が先へ進んでいたら(例: 決済完了の応答を戻したが、すでに返金されている)サーガ照会の段階が**戻した応答の段階に戻る**。要求 · 応答の数も 1 つずつ増える。読みモデルだけのことだが、戻した後にその注文のサーガ照会を注文表と照らし、違っていればその注文の**いちばん新しい応答**をもう一度戻して正す(⚠️ 未検証)。

## 3. saga-projection が止まった — `SagaProjectionHalted` (✅ ラボ 2 回)

**何が起きるか(ラボで見たこと)。** 未知の書き込みスキーマのレコード 1 つで、最初の Pod の処理スレッドが死ぬ(`처리 스레드가 죽었다 — 클라이언트를 내린다`)。そのタスクが 2 つ目の Pod へ移り、2 秒以内にそこでも同じレコードで死ぬ。**両方の Pod が `0/1` で動いているだけで、再起動しない。** カウンターは Pod ごとに 1 で止まる(2 分後も 1)。サーガ照会 · 注文進行タイムラインの API は 503。**注文 · 決済 · 配送には影響がない。**

**まず選ぶこと** — 飛ばすとそのレコードの効果を**永遠に失う**(EOS なので読み直さない)。

| 場合 | やること |
|---|---|
| 今 saga-projection をローリングデプロイ中 | 待つ — 新しいスキーマを知る新しい Pod が引き継ぐ |
| プロデューサー(order · pay)が新しいスキーマで先に出た | **saga-projection をそのスキーマを知るイメージでデプロイする** — 何も失わずに戻る。次からは docs/55 §4 の順序(消費者が先) |
| テスト · 誤って書いたレコード(誰かが手で入れた) · デプロイを待てない | 下の手順でそのオフセット 1 つを飛ばす |

**飛ばす手順**(ラボ: 2 回とも成功、処理再開 · 遅延 0)

| 段階 | コマンド | 判断 |
|---|---|---|
| ① 座標 | `kubectl -n ecommerce logs deploy/saga-projection \| grep '모르는 작성 스키마'` | `topic=… partition=… offset=…` — このオフセット **1 つ**だけ飛ばす(新しいオフセット = その値 + 1) |
| ② グループは空か | `$KX kafka-consumer-groups --bootstrap-server localhost:9092 --describe --group saga-projection --state` | 止まったクライアントはグループを離れて **`Empty 0`**(ラボ 2 回とも)。`Stable` ならまだ動く Pod がある → ③-B |
| ③-A `Empty` なら | `$KX kafka-consumer-groups --bootstrap-server localhost:9092 --group saga-projection --reset-offsets --topic <トピック>:<パーティション> --to-offset <オフセット+1> --dry-run` → 同じ行で `--execute` → `kubectl -n ecommerce rollout restart deploy/saga-projection` | ラボ 34 秒で回復 |
| ③-B `Stable` なら | `kubectl -n ecommerce scale deploy/saga-projection --replicas=0` → Pod が消えるまで(ラボ 31 秒) → ③-A の `--execute` → `--replicas=2` | ラボ: 上げてから 20 秒で Ready。メンバーがいると `--execute` は `Assignments can only be reset if the group 'saga-projection' is inactive, but the current state is Stable.` で拒否する — 安全である |
| ④ 確認 | `--describe --group saga-projection` のそのトピックの行 | CURRENT = 新しいオフセット以上 · LAG 0 · 両 Pod `1/1` |
| ⑤ 残すもの | 飛ばしたトピック · パーティション · オフセット · キー(注文 id)を作業記録に | その注文のタイムライン · サーガ状態に 1 コマ抜けた — お客様の問い合わせが来たら注文表が真実 |

- `--topic <トピック>:<パーティション>` を必ず書く。`--all-topics` やパーティションなしで書くと、他の入力(リパーティショントピックを含む)の位置まで動かす。
- アラートは **Pod を替えないと**消えない(カウンターがその Pod に残る)。③ の再起動 · スケールがそれである。

## 4. 読みモデルが間違っている · 畳み直したい

**`kafka-streams-application-reset` で最初から畳み直さない。** 以前の文書(docs/55 §8)は「入力トピックから畳み直して再構成できる」と書いたが、実際にはできない。

- 入力トピックは 7 日しか残らない(`retention.ms=604800000`)。ラボで `order` · `payment` は残っているレコードが 0、`order-status` も 7 日分だけだった。一方、状態はコンパクションされた変更ログ(`saga-projection-*-changelog`、タイムライン 52,956 件)に全部ある。リセットはこの変更ログを消す — **7 日より古いすべての注文のサーガ · タイムラインが消える。**
- リセットは最初から読み直すので、**§3 で飛ばしたレコードにまた当たってまた止まる。**

代わりに:

| 症状 | やること |
|---|---|
| Pod 1 つのローカル状態がおかしい · ディスク | その Pod を消す — 状態ディレクトリは emptyDir なので変更ログから埋め直す(ラボ: 上げてから 20 秒で Ready)。変更ログが真実である |
| `SagaProjectionSkippedRecords` — 1 コマ抜けた | ログの座標でその注文を見つけて作業記録に残す。直すのはプロデューサー(何が壊れた値を書いたか)である |
| リデューサーのバグですべての状態が間違っている | ⚠️ 未検証 — 新しい `SAGA_APPLICATION_ID` で新しいアプリを横に立て(7 日分だけ畳まれる)古いものと比べ、古い注文は古いアプリが答え続けるようにする。実際にやる前に計画を別に書く |

## 5. 遅延だけが上がる — `KafkaConsumerLagHigh`、DLT は静か

| 段階 | コマンド · やること | 判断 |
|---|---|---|
| ① どのグループ · パーティション | `$KX kafka-consumer-groups --bootstrap-server localhost:9092 --describe --group <グループ>` | 1 パーティションだけ止まったか · 全部遅いか |
| ② 1 パーティションだけ · CURRENT が動かない | そのサービスのログで同じレコードの再試行 | 再試行は約 3 分後に DLT で終わる → §1。3 分を超えて同じ位置なら、再試行対象でない例外を無限に繰り返している — コードのバグ(そのサービスの `KafkaDltConfig`) |
| ③ 全部遅い | そのサービスの DB · 他サービス · CPU | 追いつけばアラートは消える。Pod を増やしても、そのトピックのパーティション数より多い消費者は遊ぶだけ |
| ④ オフセットを手で動かす必要がある | ⚠️ 未検証 — そのサービスの**すべての Pod を落とさないと**グループが空にならない(1 つのサービスが複数のグループを持つ)。動かした後、§2 の表で何を飛ばしたかを合わせる | 最後の手段。DLT がある限りほとんど要らない |

## 6. やらないこと

- `kafka-console-producer` · `kafka-console-consumer` で DLT を移さない — Avro の値が壊れる(2026-10-22 ゲームデイ)。`ops/56` はバイトのまま送る。
- DLT のレコードを消さない(保持 14 日が記録である)。
- `kafka-streams-application-reset` · saga-projection の `--to-earliest` 禁止(§4)。
- `--all-topics` で位置を動かさない。
- 原因を直す前に戻さない。

## 7. ラボの記録(2026-12-22、ブローカー 3 台 · saga-projection Pod 2 つ)

`order-status` は saga-projection しか読まないので、ここに壊れたレコードを入れた。入れたツールはラボ専用なのでリポジトリには置いていない。

| 入れたもの | 結果 |
|---|---|
| Avro マーカーのない値(オフセット 65118) | `읽을 수 없는 레코드를 건너뛴다` · 遅延 0 · Pod はそのまま |
| `C3 01` + 未知の指紋(65119) | 2 秒以内に両 Pod とも ERROR · `0/1` · グループ `Empty` · カウンター 1(2 分後も 1) |
| ③-B で飛ばした | Pod が消えるまで 31 秒 · 上げてから Ready 20 秒 · 遅延 0 |
| 同じものをもう一度(65120) → ③-A | リセット + ロールアウト再起動 34 秒 · 遅延 0 |

**直したもの** — `SagaProjectionHalted` は `increase(…[15m]) > 0` が 10 分続いて初めて鳴った。カウンターが 1 で止まるので **10 分後に鳴り、5 分後に勝手に消えた**(プロジェクションは止まったままなのに)。今はカウンターそのものを見る — 止まった Pod が残っている間は鳴り、Pod を替えると消える(`observability/tests/payment-rules.test.yml` — 古い式に戻すと試験が失敗することも確認)。`SagaProjectionSkippedRecords` の説明も「アプリケーションリセットで畳み直す」から §4 に直した。

ラボの `order-status` にはこの 3 レコードが保持期間(7 日)の間残る — その間に saga-projection を最初から読み直させると 65119 でまた止まる(§4 の 2 つ目の理由をそのまま示す)。
