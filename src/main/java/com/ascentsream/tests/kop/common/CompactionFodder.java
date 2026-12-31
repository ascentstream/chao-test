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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.pulsar.client.admin.PulsarAdmin;
import org.apache.pulsar.common.policies.data.RetentionPolicies;

/**
 * Optional compaction fodder (enabled via -DCHAO_COMPACTION_FODDER=true): a dedicated
 * topic that ONLY writes. With its 1-minute per-topic retention the ledgers get trimmed
 * after a minute, feeding dead entries into the shared 64KB entry logs interleaved with
 * the live topics' data. That gives minor compaction partially-dead logs to relocate -
 * the only way the index-driven compaction path (asp/bookkeeper 50d3888) executes. The
 * live topics keep their own retention: untouched.
 */
@Slf4j
public final class CompactionFodder implements AutoCloseable {

    private static final String TOPIC = "compaction-fodder";

    private final AtomicBoolean running;
    private final Thread writer;
    private final KafkaProducer<String, Integer> producer;

    private CompactionFodder(AtomicBoolean running, Thread writer, KafkaProducer<String, Integer> producer) {
        this.running = running;
        this.writer = writer;
        this.producer = producer;
    }

    /**
     * Start the fodder writer when {@code -DCHAO_COMPACTION_FODDER=true}; returns null
     * (and changes nothing) otherwise. Failures are non-fatal by design: fodder is an
     * amplifier for compaction activity, never a correctness dependency.
     */
    public static CompactionFodder maybeStart(PulsarAdmin pulsarAdmin, String bootstrapServers) {
        if (!Boolean.parseBoolean(System.getProperty("CHAO_COMPACTION_FODDER", "false"))) {
            return null;
        }
        try {
            try {
                pulsarAdmin.topics().createPartitionedTopic(TOPIC, 4);
            } catch (Exception alreadyExists) {
                log.info("fodder topic {} already exists", TOPIC);
            }
            pulsarAdmin.topicPolicies().setRetention(TOPIC, new RetentionPolicies(1, -1));
            KafkaProducer<String, Integer> producer = KafkaClientUtils.getKafkaProducer(bootstrapServers);
            AtomicBoolean running = new AtomicBoolean(true);
            Thread writer = new Thread(() -> {
                int v = 0;
                int sent = 0;
                while (running.get()) {
                    try {
                        // 4 rotating keys -> spread over 4 partitions; ~50 small
                        // records/s interleaves fodder entries across the shared
                        // entry logs rolled at 64KB
                        producer.send(new ProducerRecord<>(TOPIC, "fodder-" + (v % 4), v++));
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
            writer.setDaemon(true);
            writer.start();
            log.info("compaction fodder enabled: topic={} retention=1min", TOPIC);
            return new CompactionFodder(running, writer, producer);
        } catch (Exception e) {
            log.warn("compaction fodder setup failed (non-fatal): {}", e.getMessage());
            return null;
        }
    }

    @Override
    public void close() {
        running.set(false);
        try {
            writer.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        producer.close(Duration.ofMillis(3000));
    }
}
