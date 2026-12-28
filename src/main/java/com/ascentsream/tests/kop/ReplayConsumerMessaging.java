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
import com.ascentsream.tests.kop.common.KafkaClientUtils;
import com.ascentsream.tests.kop.common.PulsarClientUtils;
import com.ascentsream.tests.kop.common.ReadProgress;
import com.ascentsream.tests.kop.common.SetCheck;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.pulsar.client.admin.PulsarAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cold-restart durability, phase two. Phase one was an ordinary exactly-once run (its producer
 * CSV is the committed universe); scripts/run-durability.sh then restarted every broker. This
 * main consumes the topics from the beginning with a fresh read_committed group and compares:
 * every committed record must still be there - exactly once - and nothing else. A record lost
 * by the restart, or an aborted batch that resurfaced from reloaded state, turns the run red.
 *
 * <p>Records of batches whose commit outcome stayed unknown are left out of the verdict, as in
 * the exactly-once harness: the producer skipped them without resending, so they may have been
 * committed broker-side, and replaying them is as correct as not replaying them.
 */
public class ReplayConsumerMessaging {

    private static final Logger log = LoggerFactory.getLogger(ReplayConsumerMessaging.class);
    /** No new records for this long, with the producer long finished, means the end. */
    private static final long IDLE_EXIT_MS = 30_000;

    public static void main(String[] args) {
        HarnessMain.run(log, () -> replay(args));
    }

    private static boolean replay(String[] args) throws Exception {
        String bootstrapServers = System.getProperty("kafka.bootstrap.servers", "127.0.0.1:9092");
        String topicStr = System.getProperty("topic", "transaction-1,transaction-2");
        String group = System.getProperty("kafka.group.id", "group-replay");
        long maxWaitingTime = Long.parseLong(System.getProperty("max.waiting.time", String.valueOf(10 * 60)));

        String[] topics = DataUtil.parseTopics(topicStr);
        String pulsarWebUrl = System.getProperty("pulsar.web.url", "http://pulsar-asp-proxy-headless:8080");
        // compaction fodder (-DCHAO_COMPACTION_FODDER=true): the replay does not only read
        // a quiescent cluster, it reads one whose bookies are trimming and compacting
        // under it - what the committed data must survive as well.
        PulsarAdmin pulsarAdmin = PulsarClientUtils.createPulsarAdmin(pulsarWebUrl);
        CompactionFodder fodder = CompactionFodder.maybeStart(pulsarAdmin, bootstrapServers);
        String producerOffsetFile = DATA_ROOT_PATH + "/chao_test/exactly-once/producer/offset.csv";
        String replayFile = DATA_ROOT_PATH + "/chao_test/replay/received.csv";
        Files.createDirectories(Paths.get(replayFile).getParent());
        Files.deleteIfExists(Paths.get(replayFile));

        // the committed universe: what phase one's producer saw acknowledged inside
        // committed transactions. What it sent but did not see committed - the commit timed
        // out - is the unknown outcome that check() keeps out of the verdict.
        Map<String, Map<Integer, Long>> committed = new HashMap<>();
        int committedTotal = 0;
        for (String row : DataUtil.readToListFromFile(producerOffsetFile, true)) {
            String[] array = row.split(",");
            if (array.length < 4) {
                continue;
            }
            committed.computeIfAbsent(array[3], __ -> new HashMap<>())
                    .merge(Integer.parseInt(array[2]), 1L, Long::sum);
            committedTotal++;
        }
        // What the produce phase was handed. The records among them that it did not see
        // committed are the ones whose commit timed out - it skips those without resending
        // them, so they may have committed broker-side (see check).
        Map<String, Map<Integer, Long>> originals =
                readOriginals(Paths.get(DATA_ROOT_PATH + "/chao_test/origin"), topics);

        Map<String, Map<Integer, Long>> received = new HashMap<>();
        StringBuilder csv = new StringBuilder("partition,offset,value,topic\n");
        AtomicInteger receivedTotal = new AtomicInteger();
        long start = System.currentTimeMillis();
        ReadProgress progress = new ReadProgress(System::currentTimeMillis);
        try (KafkaConsumer<String, Integer> consumer =
                     KafkaClientUtils.getKafkaConsumer(bootstrapServers, group, true)) {
            consumer.subscribe(Arrays.asList(topics), readinessListener(progress));
            while (true) {
                long waited = System.currentTimeMillis() - start;
                if (waited > maxWaitingTime * 1000) {
                    log.info("Waiting for {} s exceed {} s, will exit!", waited / 1000, maxWaitingTime);
                    break;
                }
                ConsumerRecords<String, Integer> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    if (progress.idleFor(IDLE_EXIT_MS)) {
                        log.info("no new records for {} s - end of the log", IDLE_EXIT_MS / 1000);
                        break;
                    }
                    continue;
                }
                progress.advanced();
                for (ConsumerRecord<String, Integer> record : records) {
                    received.computeIfAbsent(record.topic(), __ -> new HashMap<>())
                            .merge(record.value(), 1L, Long::sum);
                    csv.append(record.partition()).append(',').append(record.offset()).append(',')
                            .append(record.value()).append(',').append(record.topic()).append('\n');
                    receivedTotal.incrementAndGet();
                }
                log.info("replayed {} of {} committed messages", receivedTotal.get(), committedTotal);
            }
        }
        DataUtil.writeStringToFile(csv.toString(), replayFile);

        SetCheck.Outcome outcome = check(originals, committed, received);
        boolean checkSuc = outcome.ok() && receivedTotal.get() >= committedTotal;
        log.info("number of committed messages : {}", committedTotal);
        log.info("number of messages with an unknown commit outcome : {}",
                unknownOutcomes(originals, committed).values().stream()
                        .flatMapToLong(values -> values.values().stream().mapToLong(Long::longValue)).sum());
        log.info("number of replayed messages : {}", receivedTotal.get());
        outcome.missing().stream().limit(20).forEach(m -> log.warn("missing after the restart: {}", m));
        outcome.duplicated().stream().limit(20).forEach(d -> log.warn("replayed twice: {}", d));
        outcome.foreign().stream().limit(20).forEach(f -> log.warn("replayed although never committed: {}", f));
        log.info("replay check (cold restart durability) : {}", checkSuc);
        log.info("replay durability test end");
        log.info("chao test result : {}.", checkSuc);

        // stop the compaction fodder writer, then the admin client
        if (fodder != null) {
            fodder.close();
        }
        pulsarAdmin.close();
        return checkSuc;
    }

    /**
     * Notes in the progress what the group did to this consumer's partitions. The idle clock
     * must not run before there is something to read from: right after a cold restart the
     * consumer can wait half a minute for its coordinator to load, and that wait is no sign
     * of an empty log.
     */
    static ConsumerRebalanceListener readinessListener(ReadProgress progress) {
        return new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                if (!partitions.isEmpty()) {
                    log.info("replay consumer was given {} partitions; the idle clock starts here",
                            partitions.size());
                    progress.assigned();
                }
            }

            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                progress.revoked();
            }
        };
    }

    /**
     * The verdict of the replay: every record the produce phase saw committed arrives exactly
     * once, nothing the produce phase was never handed arrives, and the records whose commit
     * stayed unknown decide nothing.
     */
    static SetCheck.Outcome check(Map<String, Map<Integer, Long>> originals,
                                  Map<String, Map<Integer, Long>> committed,
                                  Map<String, Map<Integer, Long>> received) {
        return SetCheck.compare(committed, received, unknownOutcomes(originals, committed));
    }

    /**
     * What the produce phase was handed but never saw committed. Those are the records whose
     * commit timed out: it skips them without resending them, so each may have committed or
     * aborted broker-side, and the replay seeing it is as correct as not seeing it. Only the
     * origin data tells them from records the produce phase never handled at all.
     */
    static Map<String, Map<Integer, Long>> unknownOutcomes(Map<String, Map<Integer, Long>> originals,
                                                           Map<String, Map<Integer, Long>> committed) {
        Map<String, Map<Integer, Long>> unknown = new HashMap<>();
        originals.forEach((topic, values) -> {
            Map<Integer, Long> confirmed = committed.getOrDefault(topic, java.util.Collections.emptyMap());
            values.forEach((value, count) -> {
                long unconfirmed = count - confirmed.getOrDefault(value, 0L);
                if (unconfirmed > 0) {
                    unknown.computeIfAbsent(topic, __ -> new HashMap<>()).put(value, unconfirmed);
                }
            });
        });
        return unknown;
    }

    /**
     * The records the produce phase was handed, one "key,value" file per topic in the order
     * of the topic list (ExactlyOnceMessaging writes them). A file that is not there leaves
     * its topic out.
     */
    static Map<String, Map<Integer, Long>> readOriginals(Path originDir, String[] topics)
            throws IOException {
        Map<String, Map<Integer, Long>> originals = new HashMap<>();
        for (int i = 0; i < topics.length; i++) {
            Path file = originDir.resolve("messaging-key-" + i + ".csv");
            if (!Files.isRegularFile(file) || Files.size(file) == 0) {
                log.warn("no origin data for topic {} ({}): records the producer skipped will "
                        + "count as never committed", topics[i], file);
                continue;
            }
            Map<Integer, Long> values = originals.computeIfAbsent(topics[i], __ -> new HashMap<>());
            for (String row : DataUtil.readToListFromFile(file.toString(), true)) {
                String[] array = row.split(",");
                if (array.length >= 2) {
                    values.merge(Integer.parseInt(array[1].trim()), 1L, Long::sum);
                }
            }
        }
        return originals;
    }
}
