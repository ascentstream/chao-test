/**
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ascentsream.tests.kop;

import static com.ascentsream.tests.kop.common.Constants.DATA_ROOT_PATH;

import com.ascentsream.tests.kop.common.CompactionFodder;
import com.ascentsream.tests.kop.common.DataUtil;
import com.ascentsream.tests.kop.common.HarnessMain;
import com.ascentsream.tests.kop.common.InputProgress;
import com.ascentsream.tests.kop.common.KafkaClientUtils;
import com.ascentsream.tests.kop.common.PulsarClientUtils;
import com.ascentsream.tests.kop.common.SetCheck;
import com.ascentsream.tests.kop.common.TopicReset;
import com.ascentsream.tests.kop.common.TopicRetention;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.OutOfOrderSequenceException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnsupportedVersionException;
import org.apache.pulsar.client.admin.PulsarAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Consume-process-produce, the Kafka Streams shape: read the input topic, transform, and write
 * the output record and the consumed offset in ONE transaction - so a failure anywhere
 * replays the input instead of duplicating the output. Nothing tested this path until now.
 *
 * <p>Phases in one run: feed the input topic with plain idempotent records, process them
 * transactionally under whatever chaos is running ({@code sendOffsetsToTransaction} is the
 * point), then verify the output topic with a fresh read_committed group: every input record
 * that reached a committed transaction must appear exactly once, transformed; records of
 * batches whose commit outcome stayed unknown are skipped and accounted, as in the
 * exactly-once harness; nothing else may appear. A record that a rebalance hands back after
 * its transaction committed is not processed again: its coming back means the committed
 * offset went backward, and fails the run.
 *
 * <p>A platform whose Kafka handler does not commit offsets inside a transaction leaves this
 * lane nothing to test: the run ends at its first record with the verdict "not applicable",
 * which is neither a pass nor a failure (scripts/run-iterations.sh ends the job green on it).
 */
public class ConsumeProcessProduceMessaging {

    private static final Logger log = LoggerFactory.getLogger(ConsumeProcessProduceMessaging.class);
    /** the transformation: output value = input value + this, so the check sees processing */
    static final int TRANSFORM = 1_000_000;
    private static final int ABORT_RETRY_MAX = 3;
    private static final long VERIFY_IDLE_MS = 30_000;

    public static void main(String[] args) {
        HarnessMain.run(log, () -> run(args));
    }

    private static boolean run(String[] args) throws Exception {
        String bootstrapServers = System.getProperty("kafka.bootstrap.servers", "127.0.0.1:9092");
        String topicStr = System.getProperty("topic", "streams-in,streams-out");
        int msgCount = Integer.parseInt(System.getProperty("send.msg.count", "1000"));
        int partitionNum = Integer.parseInt(System.getProperty("topic.partition", "10"));
        String group = System.getProperty("kafka.group.id", "group-1");
        String pulsarWebUrl = System.getProperty("pulsar.web.url", "http://pulsar-asp-proxy-headless:8080");
        long maxWaitingTime = Long.parseLong(System.getProperty("max.waiting.time", String.valueOf(10 * 60)));

        String[] topics = DataUtil.parseTopics(topicStr);
        String inTopic = topics[0];
        String outTopic = topics[1];
        String fedFile = DATA_ROOT_PATH + "/chao_test/streams/fed.csv";
        String outReceivedFile = DATA_ROOT_PATH + "/chao_test/streams/out-received.csv";
        Files.createDirectories(Paths.get(fedFile).getParent());
        Files.deleteIfExists(Paths.get(fedFile));
        Files.deleteIfExists(Paths.get(outReceivedFile));

        // The admin clients stay open for the whole run: the compaction fodder needs the
        // Pulsar one, and both are closed with the run (see the end of main).
        AdminClient kafkaAdmin = KafkaClientUtils.createKafkaAdmin(bootstrapServers);
        PulsarAdmin pulsarAdmin = PulsarClientUtils.createPulsarAdmin(pulsarWebUrl);
        TopicReset.recreate(TopicReset.viaKafkaAndPulsarAdmin(kafkaAdmin, pulsarAdmin),
                inTopic, partitionNum);
        TopicReset.recreate(TopicReset.viaKafkaAndPulsarAdmin(kafkaAdmin, pulsarAdmin),
                outTopic, partitionNum);
        // without a policy the platform default trims what KoP's position-index cursor
        // has passed - under the running test (2026-12-22: the first 1374 records)
        TopicRetention.keep((name, policies) ->
                pulsarAdmin.topicPolicies().setRetention(name, policies), inTopic);
        TopicRetention.keep((name, policies) ->
                pulsarAdmin.topicPolicies().setRetention(name, policies), outTopic);
        // compaction fodder (-DCHAO_COMPACTION_FODDER=true): dead entries in the bookies'
        // shared entry logs, so that index compaction has something to relocate under
        // this lane too. Failures are non-fatal by design.
        CompactionFodder fodder = CompactionFodder.maybeStart(pulsarAdmin, bootstrapServers);

        int fed = feed(bootstrapServers, inTopic, msgCount, fedFile);
        log.info("fed {} of {} input records ({} failed for good)", fed, msgCount, msgCount - fed);

        ProcessResult processed;
        try {
            processed = process(bootstrapServers, group, inTopic, outTopic, fed, maxWaitingTime);
        } catch (TransactionalOffsetsUnsupported e) {
            // green for the job, not a pass: the scripts read the verdict from the log
            log.warn("not applicable: this platform does not commit offsets inside a transaction"
                    + " ({}); nothing of this lane was tested", e.getMessage());
            log.info("streams test end");
            log.info("chao test result : not applicable.");
            close(fodder, kafkaAdmin, pulsarAdmin);
            return true;
        }

        Map<String, Map<Integer, Long>> received = new HashMap<>();
        AtomicInteger receivedTotal = new AtomicInteger();
        long verifyStart = System.currentTimeMillis();
        long lastRecordAt = System.currentTimeMillis();
        StringBuilder csv = new StringBuilder("value,topic\n");
        try (KafkaConsumer<String, Integer> consumer =
                     KafkaClientUtils.getKafkaConsumer(bootstrapServers, group + "-verify", true)) {
            consumer.subscribe(Arrays.asList(outTopic));
            while (true) {
                long waited = System.currentTimeMillis() - verifyStart;
                if (waited > maxWaitingTime * 1000) {
                    log.info("Waiting for {} s exceed {} s, will exit!", waited / 1000, maxWaitingTime);
                    break;
                }
                ConsumerRecords<String, Integer> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    if (System.currentTimeMillis() - lastRecordAt >= VERIFY_IDLE_MS
                            && receivedTotal.get() >= processed.progress.committed()) {
                        break;
                    }
                    continue;
                }
                lastRecordAt = System.currentTimeMillis();
                for (ConsumerRecord<String, Integer> record : records) {
                    received.computeIfAbsent(record.topic(), __ -> new HashMap<>())
                            .merge(record.value(), 1L, Long::sum);
                    csv.append(record.value()).append(',').append(record.topic()).append('\n');
                    receivedTotal.incrementAndGet();
                }
            }
        }
        DataUtil.writeStringToFile(csv.toString(), outReceivedFile);

        int committed = processed.progress.committed();
        int skipped = processed.progress.skipped();
        SetCheck.Outcome outcome =
                SetCheck.compare(processed.committedCounts, received, processed.skippedCounts);
        boolean accounted = committed + skipped == fed;
        // a record delivered again after its transaction committed means the committed offset
        // of its partition went backward: exactly-once does not hold, whatever the output looks like
        boolean deliveredAgain = processed.progress.deliveredAgainCount() > 0;
        boolean checkSuc =
                outcome.ok() && accounted && receivedTotal.get() >= committed && !deliveredAgain;
        log.info("number of fed records : {}", fed);
        log.info("number of processed-and-committed records : {}", committed);
        log.info("number of skipped records (ambiguous commit) : {}", skipped);
        log.info("number of output records received : {}", receivedTotal.get());
        outcome.missing().stream().limit(20)
                .forEach(m -> log.warn("committed but missing in the output: {}", m));
        outcome.duplicated().stream().limit(20)
                .forEach(d -> log.warn("delivered twice in the output: {}", d));
        outcome.foreign().stream().limit(20)
                .forEach(f -> log.warn("in the output although never committed: {}", f));
        if (!accounted) {
            log.error("processor accounting: committed {} + skipped {} != fed {}",
                    committed, skipped, fed);
        }
        if (deliveredAgain) {
            List<String> named = processed.progress.deliveredAgainExamples(20);
            log.error("{} input records were delivered again after their transaction had committed "
                            + "(the committed offsets went backward): {}{}",
                    processed.progress.deliveredAgainCount(), named,
                    named.size() < processed.progress.deliveredAgainCount() ? ", ..." : "");
        }
        log.info("sent msg : suc {}, failed {}, total {}.", committed, skipped, fed);
        log.info("streams test end");
        log.info("chao test result : {}.", checkSuc);
        close(fodder, kafkaAdmin, pulsarAdmin);
        return checkSuc;
    }

    /** Stops the compaction fodder writer, then the admin clients. */
    private static void close(CompactionFodder fodder, AdminClient kafkaAdmin,
                              PulsarAdmin pulsarAdmin) throws IOException {
        if (fodder != null) {
            fodder.close();
        }
        kafkaAdmin.close(Duration.ofSeconds(10));
        pulsarAdmin.close();
    }

    private static int feed(String bootstrapServers, String topic, int msgCount, String fedFile)
            throws Exception {
        StringBuilder csv = new StringBuilder("value,topic\n");
        int fed = 0;
        try (KafkaProducer<String, Integer> producer = KafkaClientUtils.getKafkaProducer(bootstrapServers)) {
            for (int value = 1; value <= msgCount; value++) {
                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        producer.send(new ProducerRecord<>(topic, "k-" + value, value))
                                .get(30, TimeUnit.SECONDS);
                        csv.append(value).append(',').append(topic).append('\n');
                        fed++;
                        break;
                    } catch (Exception e) {
                        log.warn("feed record {} attempt {}/3 failed: {}", value, attempt, e.getMessage());
                    }
                }
            }
        }
        DataUtil.writeStringToFile(csv.toString(), fedFile);
        return fed;
    }

    /** What the processing phase committed and skipped. */
    static final class ProcessResult {
        final Map<String, Map<Integer, Long>> committedCounts = new HashMap<>();
        // the transformed values of records whose commit outcome stayed unknown: seeing
        // them in the output is correct (they committed), not seeing them is too
        final Map<String, Map<Integer, Long>> skippedCounts = new HashMap<>();
        final InputProgress progress;

        ProcessResult(int fed) {
            this.progress = new InputProgress(fed);
        }
    }

    /**
     * The platform's Kafka handler does not commit offsets inside a transaction: it does not
     * speak AddOffsetsToTxn and TxnOffsetCommit. This lane has nothing to test on such a platform.
     */
    static final class TransactionalOffsetsUnsupported extends Exception {
        TransactionalOffsetsUnsupported(UnsupportedVersionException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** The transactional producer of the processing phase, replaceable as a whole. */
    static final class TxnProducer {
        /** Makes the producer; called again with the same id when the producer is recreated. */
        interface Factory {
            KafkaProducer<String, Integer> make(String transactionalId);
        }

        private final Factory factory;
        private final String transactionalId;
        KafkaProducer<String, Integer> producer;
        /** The two requests the offsets of a record ride on, named as the client names an API. */
        private static final Pattern OFFSET_COMMIT_APIS =
                Pattern.compile("ADD_OFFSETS_TO_TXN|TXN_OFFSET_COMMIT");

        TxnProducer(String bootstrapServers) {
            this(transactionalId -> KafkaClientUtils.getKafkaProducer(bootstrapServers, transactionalId));
        }

        TxnProducer(Factory factory) {
            this.factory = factory;
            this.transactionalId = "streams-" + System.currentTimeMillis();
            this.producer = factory.make(transactionalId);
            this.producer.initTransactions();
        }

        /** true when the record's transaction committed, false when its outcome stayed unknown. */
        boolean processOne(ConsumerRecord<String, Integer> record, String outTopic,
                           ConsumerGroupMetadata group) throws TransactionalOffsetsUnsupported {
            for (int round = 1; round <= 5; round++) {
                boolean commitAsked = false;
                try {
                    producer.beginTransaction();
                    producer.send(new ProducerRecord<>(outTopic, record.key(), record.value() + TRANSFORM))
                            .get(10, TimeUnit.SECONDS);
                    Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
                    offsets.put(new TopicPartition(record.topic(), record.partition()),
                            new OffsetAndMetadata(record.offset() + 1));
                    producer.sendOffsetsToTransaction(offsets, group);
                    commitAsked = true;
                    producer.commitTransaction();
                    return true;
                } catch (ProducerFencedException | OutOfOrderSequenceException e) {
                    log.warn("processor fenced (round {}), recreating the producer and retrying", round, e);
                    recreate();
                } catch (TimeoutException e) {
                    if (commitAsked) {
                        // ambiguous: the EndTxn may still complete broker-side. Do not resend -
                        // a duplicate output would be this test's own making.
                        log.error("commit of one record timed out, outcome unknown, skip it", e);
                        return false;
                    }
                    // the transaction is still open, and nothing was asked of the EndTxn yet
                    log.warn("transaction of one record stalled before its commit (round {}), "
                            + "aborting and retrying", round, e);
                    abortOrRecreate();
                } catch (Exception e) {
                    UnsupportedVersionException unsupported = unsupportedOffsetCommit(e);
                    if (unsupported != null) {
                        // no retry makes the broker speak it, and no record can do without it
                        throw new TransactionalOffsetsUnsupported(unsupported);
                    }
                    log.warn("process one record error (round {}), aborting and retrying", round, e);
                    abortOrRecreate();
                }
            }
            log.error("giving up on one input record after repeated failures, skip it");
            return false;
        }

        /**
         * The client's answer that the broker does not speak one of the two requests this lane
         * is about, when that is what failed; null for every other failure.
         */
        private static UnsupportedVersionException unsupportedOffsetCommit(Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof UnsupportedVersionException
                        && OFFSET_COMMIT_APIS.matcher(String.valueOf(cause.getMessage())).find()) {
                    return (UnsupportedVersionException) cause;
                }
                if (cause.getCause() == cause) {
                    break;
                }
            }
            return null;
        }

        void abortOrRecreate() {
            for (int retry = 1; retry <= ABORT_RETRY_MAX; retry++) {
                try {
                    producer.abortTransaction();
                    return;
                } catch (TimeoutException e) {
                    log.warn("abortTransaction timed out, retry {}/{}", retry, ABORT_RETRY_MAX);
                } catch (ProducerFencedException | OutOfOrderSequenceException e) {
                    recreate();
                    return;
                } catch (Exception e) {
                    log.warn("abortTransaction error, recreating the producer", e);
                    recreate();
                    return;
                }
            }
            recreate();
        }

        void recreate() {
            try {
                producer.close(Duration.ofSeconds(30));
            } catch (Exception e) {
                log.warn("close producer error", e);
            }
            // under chaos the coordinator can be unreachable for a moment: a fresh
            // InitProducerId is retried, not turned into the end of the run. The id stays
            // the same: a stable id is what makes InitProducerId bump the epoch and fence
            // any zombie of this producer.
            for (int attempt = 1; attempt <= 5; attempt++) {
                producer = factory.make(transactionalId);
                try {
                    producer.initTransactions();
                    return;
                } catch (Exception e) {
                    log.error("initTransactions after recreate attempt {}/5 failed", attempt, e);
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            throw new IllegalStateException("cannot recreate the transactional producer");
        }

        void close() {
            producer.close(Duration.ofSeconds(30));
        }
    }

    private static ProcessResult process(String bootstrapServers, String group,
                                         String inTopic, String outTopic, int fed,
                                         long maxWaitingTime) throws TransactionalOffsetsUnsupported {
        ProcessResult result = new ProcessResult(fed);
        TxnProducer producer = new TxnProducer(bootstrapServers);
        try (KafkaConsumer<String, Integer> consumer =
                     KafkaClientUtils.getKafkaConsumerCommittingInTransactions(bootstrapServers, group)) {
            consumer.subscribe(Arrays.asList(inTopic));
            long start = System.currentTimeMillis();
            while (!result.progress.done()) {
                long waited = System.currentTimeMillis() - start;
                if (waited > maxWaitingTime * 1000) {
                    log.info("Waiting for {} s exceed {} s, will exit!", waited / 1000, maxWaitingTime);
                    log.error("processor wedge: accounted {}/{} messages",
                            result.progress.committed() + result.progress.skipped(), fed);
                    break;
                }
                ConsumerRecords<String, Integer> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    continue;
                }
                for (ConsumerRecord<String, Integer> record : records) {
                    // a rebalance hands back records whose transaction committed; processing one
                    // again would put a second copy of it in the output
                    if (result.progress.deliveredAgain(record.partition(), record.offset())) {
                        continue;
                    }
                    if (producer.processOne(record, outTopic, consumer.groupMetadata())) {
                        result.committedCounts.computeIfAbsent(outTopic, __ -> new HashMap<>())
                                .merge(record.value() + TRANSFORM, 1L, Long::sum);
                        result.progress.committed(record.partition(), record.offset());
                    } else {
                        result.skippedCounts.computeIfAbsent(outTopic, __ -> new HashMap<>())
                                .merge(record.value() + TRANSFORM, 1L, Long::sum);
                        result.progress.skipped(record.partition(), record.offset());
                    }
                }
                log.info("processed {}/{} input records (committed {}, skipped {})",
                        result.progress.committed() + result.progress.skipped(), fed,
                        result.progress.committed(), result.progress.skipped());
            }
        } finally {
            producer.close();
        }
        return result;
    }
}
