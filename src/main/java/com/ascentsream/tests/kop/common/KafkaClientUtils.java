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
package com.ascentsream.tests.kop.common;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.IntegerDeserializer;
import org.apache.kafka.common.serialization.IntegerSerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class KafkaClientUtils {
    private static final Logger log = LoggerFactory.getLogger(KafkaClientUtils.class);

    /**
     * In-flight limit of the transactional producer. It has to be greater than 1: with exactly
     * one request in flight the Kafka client (3.9.1, and the same code in 4.0 and 4.2) mutes a
     * partition when a batch is drained and unmutes it only after the produce response was looked
     * up in the transaction manager's partition table. An epoch bump that lands while that
     * response is still on the wire empties the table, the lookup throws, and the unmute is
     * skipped: the partition then stays muted for the rest of the producer's life, and every
     * later record to it expires at delivery.timeout.ms. That is what wedged two archived runs
     * (transaction-2-8 at 1878/2000 on 2026-12-16, transaction-1-9 / transaction-2-6 at 1630/2000
     * on 2026-12-21). A transaction here carries one record per partition, so the request pattern
     * is the same with any limit; 5, Kafka's own default, switches the muting off.
     */
    static final int TXN_MAX_IN_FLIGHT_REQUESTS = 5;

    private static KafkaConsumer<String, Integer> createKafkaConsumerUntilSuc(Properties props) {
        while (true) {
            try {
                return new KafkaConsumer<String, Integer>(props);
            } catch (Exception e) {
                log.error("new KafkaConsumer error, ", e );
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while creating KafkaConsumer", ie);
                }
            }
        }
    }

    private static KafkaProducer<String, Integer> createKafkaProducerUntilSuc(Properties props) {
        while (true) {
            try {
                return new KafkaProducer<String, Integer>(props);
            } catch (Exception e) {
                log.error("new KafkaProducer error, ", e );
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while creating KafkaProducer", ie);
                }
            }
        }
    }

    public static KafkaProducer<String, Integer> getKafkaProducer(final String bootstrapServers) {
        return getKafkaProducer(bootstrapServers, null);
    }

    public static KafkaProducer<String, Integer> getKafkaProducer(final String bootstrapServers,
                                                                  String transactionalId) {
        return createKafkaProducerUntilSuc(producerProperties(bootstrapServers, transactionalId));
    }

    /**
     * The producer settings of the harness, on their own so that they can be checked without
     * building a producer. A null {@code transactionalId} selects the idempotent producer.
     */
    static Properties producerProperties(final String bootstrapServers, final String transactionalId) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, IntegerSerializer.class);

        props.put(ProducerConfig.LINGER_MS_CONFIG, 0);
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, 0);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 1000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1000 * 60 * 10);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        props.put(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE);
        props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 1);
        props.put(ProducerConfig.METADATA_MAX_AGE_CONFIG, 10 * 60 * 1000);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 10 * 60 * 1000);
        if (!StringUtils.isEmpty(transactionalId)) {
            props.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, transactionalId);
            props.put(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, 1000 * 10);
            props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1000 * 5);
            props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 20 * 1000);
            props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, TXN_MAX_IN_FLIGHT_REQUESTS);
        }
        return props;
    }


    public static KafkaConsumer<String, Integer> getKafkaConsumer(final String bootstrapServers, String group,
                                                                  boolean isTransaction) {
        return createKafkaConsumerUntilSuc(consumerProperties(bootstrapServers, group, isTransaction, true));
    }

    /**
     * A consumer that takes part in transactions ({@code sendOffsetsToTransaction}): its offsets
     * are committed by those transactions, and an auto-commit of the fetch position would be a
     * second writer of the same offsets - the coordinator warns about mixing the two.
     */
    public static KafkaConsumer<String, Integer> getKafkaConsumerCommittingInTransactions(
            String bootstrapServers, String group) {
        return createKafkaConsumerUntilSuc(transactionalConsumerProperties(bootstrapServers, group));
    }

    static Properties transactionalConsumerProperties(String bootstrapServers, String group) {
        return consumerProperties(bootstrapServers, group, true, false);
    }

    static Properties consumerProperties(String bootstrapServers, String group, boolean isTransaction,
                                         boolean commitsItsOffsets) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, IntegerDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, commitsItsOffsets);
        props.put(ConsumerConfig.AUTO_COMMIT_INTERVAL_MS_CONFIG, 1000);
        if (isTransaction) {
            props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        }
        return props;
    }

    public static AdminClient createKafkaAdmin(String bootstrapServers) {
        final Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        // The watchdog calls this from inside the verdict wait loop. Without the sleep
        // an unreachable bootstrap (pod-chaos DNS outage fails address validation
        // instantly, no I/O) turned this into a hot loop: ~19k stack traces/second,
        // 135k lines in 7s on 2026-12-19 (eo-chaos-pod), flooding stdout past the
        // kubelet rotation and pinning a core. Bounded retries with backoff; past the
        // cap the caller's verdict path sees a clean failure instead of a wedged main.
        final int maxAttempts = 120;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return AdminClient.create(props);
            } catch (Exception e) {
                log.error("new adminClient error (attempt {}/{}), ", attempt, maxAttempts, e);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while creating admin client", ie);
                }
            }
        }
        throw new IllegalStateException(
                "admin client creation failed after " + maxAttempts + " attempts (bootstrap unreachable?)");
    }

    public static <K, V> Map<K, V> listToMap(final List<K> list,
                                             final Function<K, V> function) {
        return list.stream().collect(Collectors.toMap(key -> key, function));
    }

    /**
     * check whether the subscription group still has a backlog.
     *
     * @param topicPartitionLags .
     * @return boolean
     *
     */
    public static boolean checkPartitionLag(Map<TopicPartition, Long> topicPartitionLags) {
        int lag = 0;
        for (TopicPartition topicPartition : topicPartitionLags.keySet()) {
            lag += topicPartitionLags.get(topicPartition);
        }
        return lag == 0;
    }


    public static Map<TopicPartition, Long> getPartitionLag(KafkaConsumer consumer,
                                                            Set<TopicPartition> topicPartitions) {
        Map<TopicPartition, Long> endOffsets = consumer.endOffsets(topicPartitions);
        Map<TopicPartition, Long> beginningOffsets = consumer.beginningOffsets(topicPartitions);
        Map<TopicPartition, OffsetAndMetadata> commitoffsets =
                consumer.committed(topicPartitions);
        Map<TopicPartition, Long> lagMap = new ConcurrentHashMap<>();
        for (Map.Entry<TopicPartition, Long> entry : endOffsets.entrySet()) {
            if (entry.getValue().longValue() > 0 && commitoffsets.get(entry.getKey()) != null) {
                long endOffset = entry.getValue().longValue();
                long commitedOffset = commitoffsets.get(entry.getKey()).offset();
                lagMap.put(entry.getKey(), endOffset - commitedOffset);
            } else {
                long endOffset = entry.getValue().longValue();
                long beginOffset = beginningOffsets.getOrDefault(entry.getKey(), 0L);
                log.warn("{} has no commited offset, will regard begin offset as last committed offset, "
                        + "beginOffset {} endOffset {}", entry.getKey(), beginOffset, endOffset);
                lagMap.put(entry.getKey(), endOffset - beginOffset);
            }
        }
        return lagMap;
    }


    public static void printGroupLag(ConsumerGroupsCli consumerGroupsCli, String group, AtomicLong lagCount) {
        printGroupLag(consumerGroupsCli, group, lagCount, null, null, new AtomicLong());
    }

    public static void printGroupLag(ConsumerGroupsCli consumerGroupsCli, String group,
                                     AtomicLong lagCount, Map<Integer, Long> consumerLagOffsets,
                                     AtomicLong offsetSum) {
        printGroupLag(consumerGroupsCli, group, lagCount, consumerLagOffsets, offsetSum, new AtomicLong());
    }

    /**
     * Sum the group lag into lagCount. Partitions without a committed offset report a
     * null lag; each of them increments unknownLagCount instead of being silently
     * skipped, so callers can refuse to treat "lag 0" as caught-up while any partition
     * has unknown progress.
     */
    public static void printGroupLag(ConsumerGroupsCli consumerGroupsCli, String group,
                                     AtomicLong lagCount, Map<Integer, Long> consumerLagOffsets,
                                     AtomicLong offsetSum, AtomicLong unknownLagCount) {
        TreeMap<String, Pair<String, List<ConsumerGroupsCli.PartitionAssignmentState>>> lags =
                consumerGroupsCli.collectGroupOffsets(Arrays.asList(group));
        Pair<String, List<ConsumerGroupsCli.PartitionAssignmentState>> groupLag = lags.get(group);
        if (groupLag == null) {
            log.warn("group[{}] not returned by describeConsumerGroups, lag unknown", group);
            unknownLagCount.incrementAndGet();
            return;
        }
        log.info("get group[{}] status : {} ", group, groupLag.getKey());
        try {
            if (groupLag.getValue() != null) {
                groupLag.getValue().forEach(partitionAssignmentState -> {
                    // check nulls BEFORE unboxing: a null lag or logEndOffset means the
                    // partition's progress is unknown and must not be treated as caught-up
                    if (partitionAssignmentState.lag() == null || partitionAssignmentState.logEndOffset() == null) {
                        log.warn("group[{}] topic {} partition {} has no committed offset or no end offset, "
                                + "lag unknown", group, partitionAssignmentState.topic(),
                                partitionAssignmentState.partition());
                        unknownLagCount.incrementAndGet();
                        return;
                    }
                    long logEndOffset = partitionAssignmentState.logEndOffset();
                    long lag = partitionAssignmentState.lag();
                    long offset = partitionAssignmentState.offset();
                    lagCount.addAndGet(lag);
                    if (offsetSum != null) {
                        offsetSum.addAndGet(offset);
                    }
                    int partition = partitionAssignmentState.partition();
                    if (consumerLagOffsets != null) {
                        consumerLagOffsets.put(partition, offset);
                    }
                    log.info("get group[{}] lag by admin: topic {}, partition {}, logEndOffset {}, offset {}, lag {}",
                            partitionAssignmentState.group(), partitionAssignmentState.topic(), partition, logEndOffset,
                            offset, lag);
                });
            }
        } catch (Exception e) {
            log.error("printGroupLag error, ", e);
        }
    }
}
