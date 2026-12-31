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

import com.ascentsream.tests.kop.common.Arrivals;
import com.ascentsream.tests.kop.common.CompactionFodder;
import com.ascentsream.tests.kop.common.DataUtil;
import com.ascentsream.tests.kop.common.HarnessMain;
import com.ascentsream.tests.kop.common.KafkaClientUtils;
import com.ascentsream.tests.kop.common.PulsarClientUtils;
import com.ascentsream.tests.kop.common.SetCheck;
import com.ascentsream.tests.kop.common.TopicReset;
import com.ascentsream.tests.kop.common.TopicRetention;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.OutOfOrderSequenceException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.pulsar.client.admin.PulsarAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two transactional producers writing to the SAME partition, interleaved - one of them aborts
 * every third transaction on purpose. Everything the coordinator, the marker writer and the
 * read_committed filter do with overlapping producers and epochs on one partition gets
 * exercised; until now no test wrote a partition from two transactional producers at once.
 *
 * <p>Verdict: a fresh read_committed group must see exactly the committed records - each once -
 * and none of the deliberately aborted ones. Batches whose commit outcome stayed unknown are
 * skipped and accounted, as in the exactly-once harness.
 */
public class InterleavedProducersMessaging {

    private static final Logger log = LoggerFactory.getLogger(InterleavedProducersMessaging.class);
    private static final int ABORT_RETRY_MAX = 3;
    private static final long VERIFY_IDLE_MS = 30_000;
    /** the partition every record goes to - interleaved on purpose */
    private static final int PARTITION = 0;

    public static void main(String[] args) {
        HarnessMain.run(log, () -> run(args));
    }

    private static boolean run(String[] args) throws Exception {
        String bootstrapServers = System.getProperty("kafka.bootstrap.servers", "127.0.0.1:9092");
        String topicStr = System.getProperty("topic", "interleave");
        int msgCount = Integer.parseInt(System.getProperty("send.msg.count", "1000"));
        int partitionNum = Integer.parseInt(System.getProperty("topic.partition", "10"));
        String group = System.getProperty("kafka.group.id", "group-1");
        String pulsarWebUrl = System.getProperty("pulsar.web.url", "http://pulsar-asp-proxy-headless:8080");
        long maxWaitingTime = Long.parseLong(System.getProperty("max.waiting.time", String.valueOf(10 * 60)));

        String[] topics = DataUtil.parseTopics(topicStr);
        String topic = topics[0];
        String batchesFile = DATA_ROOT_PATH + "/chao_test/interleave/batches.csv";
        Files.createDirectories(Paths.get(batchesFile).getParent());
        Files.deleteIfExists(Paths.get(batchesFile));

        // The admin clients stay open for the whole run: the compaction fodder needs the
        // Pulsar one, and both are closed with the run (see the end of main).
        AdminClient kafkaAdmin = KafkaClientUtils.createKafkaAdmin(bootstrapServers);
        PulsarAdmin pulsarAdmin = PulsarClientUtils.createPulsarAdmin(pulsarWebUrl);
        TopicReset.recreate(TopicReset.viaKafkaAndPulsarAdmin(kafkaAdmin, pulsarAdmin),
                topic, partitionNum);
        // without a policy the platform default trims what KoP's position-index cursor
        // has passed - under the running test (2026-12-22: the first 1374 records)
        TopicRetention.keep((name, policies) ->
                pulsarAdmin.topicPolicies().setRetention(name, policies), topic);
        // compaction fodder (-DCHAO_COMPACTION_FODDER=true): dead entries in the bookies'
        // shared entry logs, so that index compaction has something to relocate under
        // this lane too. Failures are non-fatal by design.
        CompactionFodder fodder = CompactionFodder.maybeStart(pulsarAdmin, bootstrapServers);

        // rounds of two records per producer; the first producer aborts every ABORT_EVERY-th
        // round, so about a third of its records must never be visible
        final int abortEvery = 3;
        int rounds = Math.max(1, msgCount / 4);
        StringBuilder batches = new StringBuilder("producer,round,value,outcome\n");
        int committed = 0;
        int skipped = 0;
        int abortedPlanned = 0;
        int value = 0;
        try (TxnProducer first = new TxnProducer(bootstrapServers, "il-1-" + System.currentTimeMillis());
             TxnProducer second = new TxnProducer(bootstrapServers, "il-2-" + System.currentTimeMillis())) {
            long start = System.currentTimeMillis();
            for (int round = 1; round <= rounds; round++) {
                if (System.currentTimeMillis() - start > maxWaitingTime * 1000) {
                    long waited = (System.currentTimeMillis() - start) / 1000;
                    log.info("Waiting for {} s exceed {} s, will exit!", waited, maxWaitingTime);
                    log.error("producer wedge: accounted {}/{} messages",
                            committed + skipped, rounds * 4 - (rounds / abortEvery) * 2);
                    break;
                }
                boolean abortThisRound = round % abortEvery == 0;
                // first producer: two records, deliberately aborted every third round
                value += 2;
                String firstOutcome = first.sendBatch(topic, round, value - 1, value, batches,
                        !abortThisRound);
                // second producer: two records, always committed
                value += 2;
                String secondOutcome = second.sendBatch(topic, round, value - 1, value, batches, true);
                for (String outcome : Arrays.asList(firstOutcome, secondOutcome)) {
                    if ("commit".equals(outcome)) {
                        committed += 2;
                    } else if ("skip".equals(outcome)) {
                        skipped += 2;
                    } else {
                        abortedPlanned += 2;
                    }
                }
                if (round % 25 == 0) {
                    log.info("round {}/{}: committed {}, skipped {}, aborted-by-design {}",
                            round, rounds, committed, skipped, abortedPlanned);
                }
            }
        }
        DataUtil.writeStringToFile(batches.toString(), batchesFile);
        // what a read_committed consumer must see: exactly the committed records
        Map<String, Map<Integer, Long>> expectedFromLog =
                batchesByOutcome(batchesFile, topic, "commit");
        long expectedTotalLong = expectedFromLog.values().stream()
                .flatMap(map -> map.values().stream()).mapToLong(Long::longValue).sum();
        int expectedTotal = (int) expectedTotalLong;

        Map<String, Map<Integer, Long>> received = new HashMap<>();
        Arrivals arrivals = new Arrivals();
        AtomicInteger receivedTotal = new AtomicInteger();
        long verifyStart = System.currentTimeMillis();
        long lastRecordAt = System.currentTimeMillis();
        StringBuilder csv = new StringBuilder("value,topic\n");
        try (KafkaConsumer<String, Integer> consumer =
                     KafkaClientUtils.getKafkaConsumer(bootstrapServers, group + "-verify", true)) {
            consumer.subscribe(Arrays.asList(topic));
            while (true) {
                long waited = System.currentTimeMillis() - verifyStart;
                if (waited > maxWaitingTime * 1000) {
                    log.info("Waiting for {} s exceed {} s, will exit!", waited / 1000, maxWaitingTime);
                    break;
                }
                ConsumerRecords<String, Integer> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    if (System.currentTimeMillis() - lastRecordAt >= VERIFY_IDLE_MS
                            && receivedTotal.get() >= expectedTotal) {
                        break;
                    }
                    continue;
                }
                lastRecordAt = System.currentTimeMillis();
                for (ConsumerRecord<String, Integer> record : records) {
                    received.computeIfAbsent(record.topic(), __ -> new HashMap<>())
                            .merge(record.value(), 1L, Long::sum);
                    arrivals.add(record.topic(), record.value(), record.partition(), record.offset(),
                            record.timestamp());
                    csv.append(record.value()).append(',').append(record.topic()).append('\n');
                    receivedTotal.incrementAndGet();
                }
            }
        }
        DataUtil.writeStringToFile(csv.toString(),
                DATA_ROOT_PATH + "/chao_test/interleave/received.csv");

        Map<String, Map<Integer, Long>> unknownFromLog =
                batchesByOutcome(batchesFile, topic, "skip");
        SetCheck.Outcome outcome = SetCheck.compare(expectedFromLog, received, unknownFromLog);
        boolean checkSuc = outcome.ok() && receivedTotal.get() >= expectedTotal;
        log.info("number of committed records : {}", expectedTotal);
        log.info("number of skipped records (ambiguous commit) : {}", skipped);
        log.info("number of aborted-by-design records : {}", abortedPlanned);
        log.info("number of received records : {}", receivedTotal.get());
        outcome.missing().stream().limit(20).forEach(m -> log.warn("committed but never visible: {}", m));
        duplicateFindings(outcome, arrivals).stream().limit(20).forEach(line -> log.warn("{}", line));
        outcome.foreign().stream().limit(20)
                .forEach(f -> log.warn("visible although aborted or never committed: {}", f));
        log.info("sent msg : suc {}, failed {}, total {}.", committed, skipped, committed + skipped);
        log.info("interleave test end");
        log.info("chao test result : {}.", checkSuc);

        // stop the compaction fodder writer, then the admin clients
        if (fodder != null) {
            fodder.close();
        }
        kafkaAdmin.close(Duration.ofSeconds(10));
        pulsarAdmin.close();
        return checkSuc;
    }

    /** The console lines for the values that arrived more often than they were committed. */
    static List<String> duplicateFindings(SetCheck.Outcome outcome, Arrivals arrivals) {
        return outcome.duplicated().stream()
                .map(d -> "visible twice: " + d + " - arrived at " + String.join(", ", arrivals.of(d)))
                .toList();
    }

    /**
     * The values of one outcome of one topic, rebuilt from the batch log this run wrote:
     * pass "commit" for what must be visible, "skip" for the values whose transaction
     * outcome stayed unknown (a commit that timed out may have committed or aborted
     * broker-side - seeing them or not seeing them is correct either way).
     */
    static Map<String, Map<Integer, Long>> batchesByOutcome(
            String batchesFile, String topic, String outcome) throws Exception {
        Map<String, Map<Integer, Long>> expected = new HashMap<>();
        for (String row : DataUtil.readToListFromFile(batchesFile, true)) {
            String[] array = row.split(",");
            if (array.length < 4 || !outcome.equals(array[3])) {
                continue;
            }
            expected.computeIfAbsent(topic, __ -> new HashMap<>())
                    .merge(Integer.parseInt(array[2]), 1L, Long::sum);
        }
        return expected;
    }

    /** One transactional producer of the pair, replaceable as a whole after fencing. */
    private static final class TxnProducer implements AutoCloseable {
        private final String bootstrapServers;
        private final String transactionalId;
        KafkaProducer<String, Integer> producer;

        TxnProducer(String bootstrapServers, String transactionalId) {
            this.bootstrapServers = bootstrapServers;
            this.transactionalId = transactionalId;
            this.producer = KafkaClientUtils.getKafkaProducer(bootstrapServers, transactionalId);
            this.producer.initTransactions();
        }

        /**
         * Sends two records of one round in one transaction. The outcome is recorded in the
         * batch log and returned: "commit", "abort" (by design), or "skip" (the outcome of the
         * transaction that mattered stayed unknown).
         */
        String sendBatch(String topic, int round, int firstValue, int secondValue,
                         StringBuilder batches, boolean commit) {
            for (int attempt = 1; attempt <= 5; attempt++) {
                String outcome = null;
                try {
                    producer.beginTransaction();
                    producer.send(new ProducerRecord<>(topic, PARTITION, "k-" + firstValue, firstValue))
                            .get(10, TimeUnit.SECONDS);
                    producer.send(new ProducerRecord<>(topic, PARTITION, "k-" + secondValue, secondValue))
                            .get(10, TimeUnit.SECONDS);
                    if (commit) {
                        producer.commitTransaction();
                        outcome = "commit";
                    } else {
                        producer.abortTransaction();
                        outcome = "abort";
                    }
                } catch (ProducerFencedException | OutOfOrderSequenceException e) {
                    log.warn("producer {} fenced (round {}, attempt {}), recreating",
                            transactionalId, round, attempt, e);
                    recreate();
                    continue;
                } catch (TimeoutException e) {
                    if (commit) {
                        // ambiguous: the EndTxn may still complete broker-side; do not resend
                        log.error("commit of round {} timed out, outcome unknown, skip the batch",
                                round, e);
                        outcome = "skip";
                    } else {
                        // an abort that stayed unknown is still an abort: the round was never
                        // committed, and a transaction left open is timed out by the broker
                        log.error("abort of round {} timed out, outcome unknown", round, e);
                        outcome = "abort";
                    }
                } catch (Exception e) {
                    log.warn("producer {} round {} error (attempt {}), aborting and retrying",
                            transactionalId, round, attempt, e);
                    abortOrRecreate();
                    continue;
                }
                batches.append(transactionalId).append(',').append(round).append(',')
                        .append(firstValue).append(',').append(outcome).append('\n');
                batches.append(transactionalId).append(',').append(round).append(',')
                        .append(secondValue).append(',').append(outcome).append('\n');
                return outcome;
            }
            // even a batch that kept failing is not resent: its outcome is unknown
            batches.append(transactionalId).append(',').append(round).append(',')
                    .append(firstValue).append(",skip\n");
            batches.append(transactionalId).append(',').append(round).append(',')
                    .append(secondValue).append(",skip\n");
            return "skip";
        }

        void abortOrRecreate() {
            for (int retry = 1; retry <= ABORT_RETRY_MAX; retry++) {
                try {
                    producer.abortTransaction();
                    return;
                } catch (TimeoutException e) {
                    log.warn("abortTransaction timed out, retry {}/{}", retry, ABORT_RETRY_MAX);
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
            for (int attempt = 1; attempt <= 5; attempt++) {
                // the SAME transactional id on purpose: a stable id is what makes
                // InitProducerId bump the epoch and fence any zombie of this producer
                producer = KafkaClientUtils.getKafkaProducer(bootstrapServers, transactionalId);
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

        @Override
        public void close() {
            producer.close(Duration.ofSeconds(30));
        }
    }
}
