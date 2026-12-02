// DLT 再処理 — ops/56-dlt-replay.sh が Kafka ブローカー Pod の中で `java -cp '/usr/share/java/kafka/*' DltReplay.java …` として動かす。
//
// なぜコンソールツールではないのか: kafka-console-consumer · producer は値を「行」として扱う。Avro(バイナリ)の値には改行 · 0 バイトが
// 入っていて移す途中で壊れる(2026-10-22 実習ゲームデイ poison-message、docs/67 §9.2)。ここでは byte[] のまま読み、そのまま送る。
//
// 守ること:
//   · 値 · キー · ヘッダーをバイトのまま。外すのは Spring の DLT ヘッダー(kafka_dlt-*)だけ、足すのは dlt-replayed-from(どこから来たか)。
//   · 元のパーティション(kafka_dlt-original-partition)へ — プロデューサーはキーの接頭辞を剥がしてパーティションを決める(AggregateKeyPartitioner)。
//     既定のハッシュで送ると同じ注文の他のメッセージと違うパーティションに落ちて順序がずれる。そのパーティションがなければキーのハッシュ。
//   · 値は出力しない — 注文 · 住所のような個人情報がある。サイズと原因 · 位置だけ。
//   · 送信は apply のときだけ。そうでなければ何を送るかだけを見せる。
//
// Java 11 (cp-kafka 7.6 の Zulu 11) — record · switch 式 · テキストブロックを使わない。
//
// 使い方: DltReplay list   <bootstrap> <dlt トピック> <パーティションごとの最近の件数>
//       DltReplay replay <bootstrap> <dlt トピック> <パーティション> <開始オフセット> <終了オフセット> <apply 0|1> <送り先トピック | ->
// 終了: 0 正常 · 2 送り先が分からない(元トピックのヘッダーなし · TO なし) · 3 そのオフセットのレコードがない · 64 使い方

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

public class DltReplay {

    static final String DLT_PREFIX = "kafka_dlt-";
    static final String REPLAYED_FROM = "dlt-replayed-from";

    public static void main(String[] args) throws Exception {
        if (args.length >= 4 && "list".equals(args[0])) {
            list(args[1], args[2], Integer.parseInt(args[3]));
        } else if (args.length >= 8 && "replay".equals(args[0])) {
            System.exit(replay(args[1], args[2], Integer.parseInt(args[3]), Long.parseLong(args[4]), Long.parseLong(args[5]),
                    "1".equals(args[6]), "-".equals(args[7]) ? null : args[7]));
        } else {
            System.err.println("使い方: list <bootstrap> <dlt> <n> | replay <bootstrap> <dlt> <p> <from> <to> <apply> <to-topic|->");
            System.exit(64);
        }
    }

    static KafkaConsumer<byte[], byte[]> consumer(String bootstrap) {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");   // グループなしで assign — どのコンシューマーグループのオフセットにも触れない
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        return new KafkaConsumer<>(p);
    }

    static String header(ConsumerRecord<byte[], byte[]> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    /** Spring は元のパーティション · オフセットを 4 · 8 バイトの整数で載せる(2.x 以降)。文字で載った古い形も読む。 */
    static Long numberHeader(ConsumerRecord<byte[], byte[]> r, String name) {
        Header h = r.headers().lastHeader(name);
        if (h == null || h.value() == null) {
            return null;
        }
        byte[] v = h.value();
        if (v.length == 4) {
            return (long) java.nio.ByteBuffer.wrap(v).getInt();
        }
        if (v.length == 8) {
            return java.nio.ByteBuffer.wrap(v).getLong();
        }
        try {
            return Long.parseLong(new String(v, StandardCharsets.UTF_8).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String printableKey(byte[] key) {
        if (key == null) {
            return "(なし)";
        }
        String s = new String(key, StandardCharsets.UTF_8);
        boolean plain = key.length <= 64 && s.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
        return plain ? s : "<" + key.length + "バイト>";
    }

    static String oneLine(String s, int max) {
        if (s == null) {
            return "-";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /**
     * スタック(ヘッダー exception-stacktrace)の "Caused by:" の連鎖から <b>クラス名だけ</b> — 外から内の順、最も内側が根本。メッセージは捨てる
     * (住所 · トークンが混ざりうる)。2026-10-24 本番: 原因の行がリスナーの包んだ BatchListenerFailedException だったので、もう一枚内側を見る必要があった。
     */
    static String causeChain(String stack) {
        if (stack == null) {
            return null;
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String line : stack.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("Caused by: ")) {
                String rest = t.substring("Caused by: ".length());
                int cut = rest.indexOf(':');
                String name = (cut < 0 ? rest : rest.substring(0, cut)).trim();
                if (name.matches("[\\w.$]+") && !names.contains(name)) {
                    names.add(name);
                }
            }
        }
        return names.isEmpty() ? null : String.join(" → ", names);
    }

    static void list(String bootstrap, String topic, int perPartition) {
        try (KafkaConsumer<byte[], byte[]> c = consumer(bootstrap)) {
            List<PartitionInfo> parts = c.partitionsFor(topic, Duration.ofSeconds(10));
            if (parts == null || parts.isEmpty()) {
                System.out.println("トピックがありません: " + topic);
                return;
            }
            List<TopicPartition> tps = new ArrayList<>();
            for (PartitionInfo pi : parts) {
                tps.add(new TopicPartition(topic, pi.partition()));
            }
            Collections.sort(tps, (a, b) -> Integer.compare(a.partition(), b.partition()));
            Map<TopicPartition, Long> begin = c.beginningOffsets(tps);
            Map<TopicPartition, Long> end = c.endOffsets(tps);
            long total = 0;
            for (TopicPartition tp : tps) {
                total += end.get(tp) - begin.get(tp);
            }
            System.out.println(topic + " — レコード " + total + "件(保持期間内), パーティション " + tps.size());
            for (TopicPartition tp : tps) {
                long from = Math.max(begin.get(tp), end.get(tp) - perPartition);
                long to = end.get(tp);
                if (from >= to) {
                    continue;
                }
                c.assign(Collections.singletonList(tp));
                c.seek(tp, from);
                long next = from;
                long deadline = System.currentTimeMillis() + 15_000;
                while (next < to && System.currentTimeMillis() < deadline) {
                    for (ConsumerRecord<byte[], byte[]> r : c.poll(Duration.ofMillis(500))) {
                        next = r.offset() + 1;
                        System.out.println(String.format("  %d:%d  %s  キー=%s  値=%dバイト  元=%s-%s-%s  グループ=%s%s",
                                r.partition(), r.offset(), Instant.ofEpochMilli(r.timestamp()), printableKey(r.key()),
                                r.value() == null ? 0 : r.value().length,
                                header(r, DLT_PREFIX + "original-topic"), numberHeader(r, DLT_PREFIX + "original-partition"),
                                numberHeader(r, DLT_PREFIX + "original-offset"), header(r, DLT_PREFIX + "original-consumer-group"),
                                header(r, REPLAYED_FROM) == null ? "" : "  (すでに一度再投入したもの: " + header(r, REPLAYED_FROM) + ")"));
                        System.out.println("        例外 " + oneLine(header(r, DLT_PREFIX + "exception-fqcn"), 120) + ": "
                                + oneLine(header(r, DLT_PREFIX + "exception-message"), 200));
                        // リスナー例外は外側がいつも ListenerExecutionFailedException("Listener method '…' threw exception")なので上の行では
                        // 原因が分からない(2026-10-24 本番 order.DLT · payment.DLT)。原因はクラス名だけ — メッセージには住所などが混ざりうる。
                        String cause = header(r, DLT_PREFIX + "exception-cause-fqcn");
                        if (cause != null) {
                            System.out.println("        原因 " + oneLine(cause, 160));
                        }
                        String chain = causeChain(header(r, DLT_PREFIX + "exception-stacktrace"));
                        if (chain != null) {
                            System.out.println("        連鎖 " + oneLine(chain, 400));
                        }
                    }
                }
            }
        }
    }

    static int replay(String bootstrap, String dlt, int partition, long from, long to, boolean apply, String toTopic)
            throws Exception {
        TopicPartition tp = new TopicPartition(dlt, partition);
        List<ConsumerRecord<byte[], byte[]>> picked = new ArrayList<>();
        try (KafkaConsumer<byte[], byte[]> c = consumer(bootstrap)) {
            c.assign(Collections.singletonList(tp));
            long end = c.endOffsets(Collections.singletonList(tp)).get(tp);
            long begin = c.beginningOffsets(Collections.singletonList(tp)).get(tp);
            if (from < begin || from >= end || to < from) {
                System.err.println("そのオフセットのレコードがありません: " + dlt + ":" + partition + " " + from + "-" + to
                        + " (今ある範囲 " + begin + " ~ " + (end - 1) + ")");
                return 3;
            }
            long last = Math.min(to, end - 1);
            c.seek(tp, from);
            long deadline = System.currentTimeMillis() + 20_000;
            long next = from;
            while (next <= last && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<byte[], byte[]> r : c.poll(Duration.ofMillis(500))) {
                    next = r.offset() + 1;
                    if (r.offset() <= last) {
                        picked.add(r);
                    }
                }
            }
        }
        if (picked.isEmpty()) {
            System.err.println("そのオフセットのレコードを読めませんでした(トランザクションマーカーだけの位置かもしれない): " + dlt + ":" + partition + " " + from);
            return 3;
        }

        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        int sent = 0;
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(p)) {
            for (ConsumerRecord<byte[], byte[]> r : picked) {
                String dest = toTopic != null ? toTopic : header(r, DLT_PREFIX + "original-topic");
                if (dest == null) {
                    System.err.println(r.partition() + ":" + r.offset() + " — 元のトピックヘッダー(" + DLT_PREFIX
                            + "original-topic)がありません。TO=<トピック> で指定してください");
                    return 2;
                }
                Long origPartition = numberHeader(r, DLT_PREFIX + "original-partition");
                Integer destPartition = null;
                if (origPartition != null) {
                    List<PartitionInfo> parts = producer.partitionsFor(dest);
                    if (origPartition >= 0 && origPartition < parts.size()) {
                        destPartition = origPartition.intValue();
                    }
                }
                RecordHeaders headers = new RecordHeaders();
                for (Header h : r.headers()) {
                    if (!h.key().startsWith(DLT_PREFIX) && !REPLAYED_FROM.equals(h.key())) {
                        headers.add(h.key(), h.value());
                    }
                }
                headers.add(REPLAYED_FROM, (dlt + ":" + r.partition() + ":" + r.offset()).getBytes(StandardCharsets.UTF_8));
                String where = dest + (destPartition == null ? "(キーハッシュ)" : ":" + destPartition);
                String what = String.format("%d:%d → %s  キー=%s  値=%dバイト  ヘッダー %d 個(DLT ヘッダーを除く)  失敗したグループ=%s",
                        r.partition(), r.offset(), where, printableKey(r.key()), r.value() == null ? 0 : r.value().length,
                        headers.toArray().length, header(r, DLT_PREFIX + "original-consumer-group"));
                if (!apply) {
                    System.out.println("  [送信しない] " + what);
                    continue;
                }
                RecordMetadata m = producer.send(new ProducerRecord<>(dest, destPartition, r.key(), r.value(), headers)).get();
                System.out.println("  送信済み " + what + "  → オフセット " + m.offset());
                sent++;
            }
            producer.flush();
        }
        System.out.println(apply ? "再投入: " + sent + "件" : "送信していません — 送るには APPLY=1");
        return 0;
    }
}
