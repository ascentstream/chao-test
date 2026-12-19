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
import com.ascentsream.tests.kop.common.ConsumerGroupsCli;
import com.ascentsream.tests.kop.common.DataUtil;
import com.ascentsream.tests.kop.common.KafkaClientUtils;
import com.ascentsream.tests.kop.common.PulsarClientUtils;
import com.ascentsream.tests.kop.task.ConsumerTask;
import com.ascentsream.tests.kop.task.ProducerTransactionTask;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.pulsar.client.admin.PulsarAdmin;
import org.apache.pulsar.common.policies.data.RetentionPolicies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExactlyOnceMessaging {
    private static final Logger log = LoggerFactory.getLogger(ExactlyOnceMessaging.class);

    public static void main(String[] args) {
        boolean checkSuc = false;
        try {
            checkSuc = run();
        } catch (Exception e) {
            log.error("test aborted by unexpected error", e);
        }
        // CI greps this line: it must be printed even when setup or the analysis failed
        log.info("chao test result : {}.", checkSuc);
        System.exit(checkSuc ? 0 : 1);
    }

    /**
     * A run is only complete when the producer ACCOUNTED for every message: sent
     * (in the offset csv) or definitively skipped (ambiguous commit timeout).
     * A terminally wedged producer whose consumer happened to receive the sent
     * prefix must fail the verdict - that shape read as green on 2026-12-19
     * (loop20 cycle 10: sent 472/2000, zero failures, "chao test result : true").
     */
    static boolean producerAccountedFor(int sentCount, int sendFailedCount, int msgTotalNum) {
        return sentCount + sendFailedCount >= msgTotalNum;
    }

    private static boolean run() throws ExecutionException, InterruptedException, IOException {
        String originMsgFilePrefix = DATA_ROOT_PATH + "/chao_test/origin/";
        String consumerMsgFile = DATA_ROOT_PATH + "/chao_test/exactly-once/consumer/" + "revive-messaging.csv";
        String producerOffsetFile = DATA_ROOT_PATH + "/chao_test/exactly-once/producer/" + "offset.csv";
        int msgCount = Integer.parseInt(System.getProperty("send.msg.count", "1000"));
        int partitionNum = Integer.parseInt(System.getProperty("topic.partition", "10"));
        String bootstrapServers = System.getProperty("kafka.bootstrap.servers", "127.0.0.1:9092");
        String pulsarWebUrl = System.getProperty("pulsar.web.url", "http://pulsar-asp-proxy-headless:8080");
        String topicStr = System.getProperty("topic", "transaction-1,transaction-2");
        String group = System.getProperty("kafka.group.id", "group-1");
        long maxWaitingTime = Long.parseLong(System.getProperty("max.waiting.time", String.valueOf(10 * 60)));

        String[] topics = DataUtil.parseTopics(topicStr);
        Map<String, List<String>> producerMessages = new HashMap<>();
        AdminClient kafkaAdmin = KafkaClientUtils.createKafkaAdmin(bootstrapServers); // non-final: recreated on admin-thread death
        // unbounded on purpose: under pathological redelivery a bounded queue would block
        // the consumer thread inside put(), wakeup() cannot interrupt that, and rows put
        // after the final drain would be lost from the csv
        BlockingQueue<String> receiveQueue = new LinkedBlockingQueue<>();
        BlockingQueue<String> sendQueue = new LinkedBlockingQueue<>();
        PulsarAdmin pulsarAdmin = PulsarClientUtils.createPulsarAdmin(pulsarWebUrl);
        // never analyze stale output files from a previous run
        Files.deleteIfExists(Paths.get(consumerMsgFile));
        Files.deleteIfExists(Paths.get(producerOffsetFile));
        int startValue = 0;
        for (int i = 0; i < topics.length; i++) {
            String topic = topics[i];
            if (kafkaAdmin.listTopics().names().get().contains(topic)) {
                kafkaAdmin.deleteTopics(Collections.singleton(topic)).all().get();
                Thread.sleep(3000);
            }
            boolean topicCreated = false;
            for (int attempt = 1; attempt <= 30 && !topicCreated; attempt++) {
                try {
                    pulsarAdmin.topics().createPartitionedTopic(topic, partitionNum);
                    topicCreated = true;
                } catch (Exception e) {
                    log.warn("create topic {} attempt {}/30 failed: {}", topic, attempt, e.getMessage());
                    Thread.sleep(1000);
                }
            }
            if (!topicCreated) {
                throw new IOException("failed to create topic " + topic + " after 30 attempts, abort test");
            }
            boolean retentionSet = false;
            for (int attempt = 1; attempt <= 3 && !retentionSet; attempt++) {
                try {
                    // short time retention: consumed data becomes deletable after
                    // CHAO_RETENTION_MINUTES (default -1 = infinite: EOS topics keep everything;
                    // dead data comes only from the dedicated fodder topic). Safe for verification:
                    // Pulsar trims only past the subscription cursor, and the CSV
                    // check reads client files, not the topic. Set -1 to disable.
                    int retentionMinutes = Integer.getInteger("CHAO_RETENTION_MINUTES", -1);
                    pulsarAdmin.topicPolicies().setRetention(topic,
                            new RetentionPolicies(retentionMinutes, -1));
                    retentionSet = true;
                } catch (Exception e) {
                    log.warn("set retention for topic {} attempt {}/3 failed: {}",
                            topic, attempt, e.getMessage());
                    Thread.sleep(1000);
                }
            }
            if (!retentionSet) {
                throw new IOException("failed to set retention for topic " + topic + ", abort test");
            }
            String originMsgFile = originMsgFilePrefix + "messaging-key-" + i + ".csv";
            DataUtil.createTestData(originMsgFile, "transaction" + i, partitionNum, msgCount, startValue);
            producerMessages.put(topic, DataUtil.readToListFromFile(originMsgFile, true));
            // accumulate so every topic gets a distinct value range even with 3+ topics
            startValue += msgCount;
        }
        int msgTotalNum = 0;
        for (String topic : topics) {
            msgTotalNum += producerMessages.get(topic).size();
        }
        AtomicInteger sendCount = new AtomicInteger();
        AtomicInteger consumedCount = new AtomicInteger();
        ConsumerTask consumerTask = new ConsumerTask(bootstrapServers,
                new HashSet<>(Arrays.asList(topics)), group, partitionNum, msgTotalNum, consumedCount, receiveQueue,
                true);
        ProducerTransactionTask producerTask = new ProducerTransactionTask(bootstrapServers,
                "id-" + System.currentTimeMillis(), topics, producerMessages, producerOffsetFile,
                sendCount, sendQueue);
        // compaction fodder (optional, enabled via -DCHAO_COMPACTION_FODDER=true on the
        // bookie scenario): a dedicated topic that ONLY writes - with a 1-minute
        // per-topic retention its ledgers get trimmed after a minute, feeding dead
        // entries into the shared 64KB entry logs interleaved with the EOS topics'
        // live data. That gives minor compaction partially-dead logs to relocate -
        // the only way the index-driven compaction path (asp/bookkeeper 50d3888)
        // ever executes. The EOS topics keep infinite retention: untouched.
        AtomicBoolean fodderRunning = new AtomicBoolean(false);
        Thread fodderThread = null;
        org.apache.kafka.clients.producer.KafkaProducer<String, Integer> fodderProducer = null;
        if (Boolean.parseBoolean(System.getProperty("CHAO_COMPACTION_FODDER", "false"))) {
            final String fodderTopic = "compaction-fodder";
            try {
                try {
                    pulsarAdmin.topics().createPartitionedTopic(fodderTopic, 4);
                } catch (Exception alreadyExists) {
                    log.info("fodder topic {} already exists", fodderTopic);
                }
                pulsarAdmin.topicPolicies().setRetention(fodderTopic, new RetentionPolicies(1, -1));
                fodderProducer = KafkaClientUtils.getKafkaProducer(bootstrapServers);
                final org.apache.kafka.clients.producer.KafkaProducer<String, Integer> fp = fodderProducer;
                fodderRunning.set(true);
                final AtomicBoolean runningRef = fodderRunning;
                fodderThread = new Thread(() -> {
                    int v = 0;
                    int sent = 0;
                    while (runningRef.get()) {
                        try {
                            // 4 rotating keys -> spread over 4 partitions; ~50 small
                            // records/s interleaves fodder entries across the shared
                            // entry logs rolled at 64KB
                            fp.send(new org.apache.kafka.clients.producer.ProducerRecord<>(
                                    fodderTopic, "fodder-" + (v % 4), v++));
                            sent++;
                        } catch (Throwable ignore) {
                            // fire-and-forget: chaos may break the producer briefly,
                            // fodder completeness is irrelevant by design
                        }
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    log.info("compaction fodder writer stopped after {} records", sent);
                }, "compaction-fodder-writer");
                fodderThread.setDaemon(true);
                fodderThread.start();
                log.info("compaction fodder enabled: topic={} retention=1min", fodderTopic);
            } catch (Exception e) {
                log.warn("compaction fodder setup failed (non-fatal): {}", e.getMessage());
                fodderRunning.set(false);
            }
        }
        Thread.sleep(5000);
        producerTask.start();
        consumerTask.start();
        Thread.sleep(5000);
        // the wait budget covers the run itself, not the topic setup above
        long runStartTime = System.currentTimeMillis();
        ConsumerGroupsCli consumerGroupsCli = new ConsumerGroupsCli(kafkaAdmin);
        // KafkaAdminClient is a SINGLE-background-thread design with no watchdog:
        // under chaos the thread can die silently (observed: last log "Requesting
        // metadata", then zero activity for 6+ min while every call timed out with
        // a misleading "waiting for a node assignment"). Recreate the client after
        // consecutive failures - a fresh thread is the only self-heal there is.
        int lagFailureStreak = 0;
        while (true) {
            long waitingTime = (System.currentTimeMillis() - runStartTime);
            if (waitingTime > maxWaitingTime * 1000) {
                log.info("Waiting for {} s exceed {} s, will exit!", waitingTime / 1000, maxWaitingTime);
                break;
            }
            log.info("group[{}] received msg count {} ", group, consumedCount.get());
            // count-based early exit: the delivery counts are the ground truth for
            // completion; lag is best-effort diagnostics and must not hold the
            // verdict hostage to a wedged admin client
            boolean producerFinishedWithSkips =
                    producerTask.isDone() && producerTask.getSendFailedCount().get() > 0;
            if (producerTask.isDone()
                    && consumedCount.get() >= msgTotalNum - producerTask.getSendFailedCount().get()) {
                log.info("count-complete exit: producer done, received {} >= {} (skips {}); "
                        + "lag reporting degraded to diagnostics",
                        consumedCount.get(), msgTotalNum - producerTask.getSendFailedCount().get(),
                        producerTask.getSendFailedCount().get());
                break;
            }
            try {
                AtomicLong lagCount = new AtomicLong();
                AtomicLong unknownLagCount = new AtomicLong();
                KafkaClientUtils.printGroupLag(consumerGroupsCli, group, lagCount, null, null, unknownLagCount);
                lagFailureStreak = 0;
                if (producerTask.isDone() && lagCount.get() == 0L && unknownLagCount.get() == 0L
                        && (consumedCount.get() >= msgTotalNum || producerFinishedWithSkips)) {
                    if (producerFinishedWithSkips && consumedCount.get() < msgTotalNum) {
                        log.warn("producer finished with {} skipped messages (ambiguous commits), "
                                + "stop waiting for them", producerTask.getSendFailedCount().get());
                    }
                    break;
                }
            } catch (Exception e) {
                lagFailureStreak++;
                log.error("printGroupLag error (streak {}), ", lagFailureStreak, e);
                if (lagFailureStreak >= 5) {
                    log.warn("admin client unresponsive {} times - likely a dead single thread; "
                            + "recreating the admin client", lagFailureStreak);
                    try {
                        kafkaAdmin.close(Duration.ofMillis(3000));
                    } catch (Exception closeErr) {
                        log.warn("closing the wedged admin client failed (ignored): {}", closeErr.getMessage());
                    }
                    kafkaAdmin = KafkaClientUtils.createKafkaAdmin(bootstrapServers);
                    consumerGroupsCli = new ConsumerGroupsCli(kafkaAdmin);
                    lagFailureStreak = 0;
                }
            }
            Thread.sleep(3000);
        }
        // stop the producer worker (no-op if already done) and wait for its offset file
        producerTask.setDone(true);
        if (!producerTask.awaitResultFile(180_000)) {
            log.warn("producer offset file was not written within 180s");
        }
        // stop and join the consumers BEFORE draining the queue, otherwise rows
        // appended by a still-running poll loop would be lost from the csv
        consumerTask.close();

        log.info("group[{}] received msg count {} ", group, consumedCount.get());
        DataUtil.writeQueueToFile(receiveQueue, consumerMsgFile, "partition,offset,key,value,topic");

        log.info("\n*************exactly once test end *************\n");
        log.info("*************results analysis*************");
        boolean checkProduceSuc = false;
        boolean checkSuc = false;
        try {
            log.info("number of original messages : {}", msgTotalNum);
            log.info("number of successfully sent messages : {}", DataUtil.getTotalLines(producerOffsetFile));
            log.info("number of successful consumption : {}", DataUtil.getTotalLines(consumerMsgFile));
            checkProduceSuc = DataUtil.checkSendOffsetIncrement(producerOffsetFile);
            log.info("check whether the sent offset is increasing : {}", checkProduceSuc);
            // telemetry (never gates the verdict): bounded redelivery is protocol-legal
            // after a rebalance that loses in-flight commits, but every occurrence
            // must be visible so trends across runs can be watched
            DataUtil.writeRedeliveryReport(consumerMsgFile);
            // recovery budget: a run that only completes near the test budget is a
            // recovery failure even if the counts finally match (variant-4 class:
            // wedge until budget, observed 8-9 min single stalls). Default sits above
            // the worst LEGITIMATE concatenated chaos window (~3x90s + gaps) and below
            // the observed wedge duration. Env-tunable.
            long budgetMs = Long.getLong("CHAO_RECOVERY_BUDGET_MS", 360_000L);
            long maxStallMs = producerTask.getMaxStallMs();
            boolean recoveryOk = maxStallMs <= budgetMs;
            log.info("recovery-report: max send-progress stall {} ms, budget {} ms : {}",
                    maxStallMs, budgetMs, recoveryOk);
            // the resumed-stall metric cannot see the terminal wedge: measure it
            // directly from the last send-progress timestamp
            long terminalStallMs = System.currentTimeMillis() - producerTask.getLastProgressAtMs();
            log.info("recovery-report: terminal send-progress stall {} ms", terminalStallMs);
            // producer-completion gate: a producer that never accounted for every
            // message (sent + skipped) terminally wedged - the consumer receiving
            // exactly the sent prefix must NOT read as green (loop20 cycle 10,
            // 2026-12-19: sent 472/2000, zero failures, verdict true)
            boolean producerAccounted = producerAccountedFor(
                    sendCount.get(), producerTask.getSendFailedCount().get(), msgTotalNum);
            if (!producerAccounted) {
                log.error("producer wedge: accounted {}/{} messages (sent {} + skipped {}) - "
                        + "a terminally wedged producer is a recovery failure regardless of "
                        + "the prefix the consumer saw",
                        sendCount.get() + producerTask.getSendFailedCount().get(), msgTotalNum,
                        sendCount.get(), producerTask.getSendFailedCount().get());
            }
            // producer-side check gates the verdict too: non-incrementing offsets are
            // an exactly-once violation even if the consumer-side multiset matches
            checkSuc = checkProduceSuc
                    && producerAccounted
                    && recoveryOk
                    && DataUtil.checkExactlyConsumer(producerMessages, producerOffsetFile, consumerMsgFile);
        } catch (Exception e) {
            log.error("results analysis error", e);
            checkSuc = false;
        }
        // stop the compaction fodder writer before cleanup
        if (fodderThread != null) {
            fodderRunning.set(false);
            try {
                fodderThread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (fodderProducer != null) {
                fodderProducer.close(Duration.ofMillis(3000));
            }
        }
        try {
            for (String topic : topics) {
                log.info("Skip unload/delete topic {}.", topic);
            }
            kafkaAdmin.close(Duration.ofMillis(10000));
            pulsarAdmin.close();
        } catch (Exception e) {
            log.error("clean resource error, ", e);
        }
        return checkSuc;
    }
}
