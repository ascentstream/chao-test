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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ascentsream.tests.kop.ConsumeProcessProduceMessaging.TxnProducer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.IntegerSerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/**
 * What the streams harness promises about the records it reads, read from its source the way
 * the other wiring tests do: the loop itself needs a broker, so its decisions are pinned here
 * and their logic is in {@link com.ascentsream.tests.kop.common.InputProgress}, which is
 * tested on its own.
 */
class ConsumeProcessProduceMessagingTest {

    private static final Path MAIN =
            Path.of("src/main/java/com/ascentsream/tests/kop/ConsumeProcessProduceMessaging.java");

    @Test
    void aRecordDeliveredAgainIsNotProcessedAndFailsTheRun() throws Exception {
        // 2026-12-28: after a rebalance twenty records whose transactions had committed came
        // back and were processed a second time - twenty duplicates in the output, and the loop
        // stopped at its count while ten records were still unread
        String source = source();
        int again = source.indexOf(
                "if (result.progress.deliveredAgain(record.partition(), record.offset())) { continue; }");

        assertTrue(again >= 0, "the loop asks whether the record came back before it processes it");
        assertTrue(source.indexOf("producer.processOne(", again) > again,
                "and only a record that did not come back is processed");
        assertTrue(source.contains("while (!result.progress.done())"),
                "it reads until every fed record was handled once, not until a count is reached");
        assertTrue(source.contains("outcome.ok() && accounted && receivedTotal.get() >= committed "
                        + "&& !deliveredAgain;"),
                "records delivered again fail the run, whatever the output looks like");
    }

    @Test
    void theProcessorConsumerLeavesItsOffsetsToItsTransactions() throws Exception {
        // an auto-commit of the fetch position is a second writer of the offsets the
        // transactions commit: the coordinator warns about mixing the two on every commit
        String source = source();

        assertTrue(source.contains(
                "KafkaClientUtils.getKafkaConsumerCommittingInTransactions(bootstrapServers, group)"));
        assertTrue(source.contains("getKafkaConsumer(bootstrapServers, group + \"-verify\", true)"),
                "the verifying consumer is an ordinary one");
        assertFalse(source.contains("getKafkaConsumer(bootstrapServers, group, true)"),
                "the processing consumer does not commit its positions itself");
    }

    private static final ConsumerGroupMetadata GROUP =
            new ConsumerGroupMetadata("group-1", 1, "member-1", Optional.empty());

    @Test
    void aTransactionThatStalledBeforeItsCommitWasAskedIsAbortedAndTheRecordRetried() {
        // 2026-12-28: the offset commit of one record timed out. Its transaction was left
        // open and the record skipped; the transaction was closed only by the next record's
        // failed beginTransaction() - and only because there was a next record
        ScriptedProducer script = new ScriptedProducer();
        script.offsetCommitsTimingOut = 1;
        TxnProducer producer = new TxnProducer(id -> script);
        try {

            assertTrue(producer.processOne(record(27), "streams-out", GROUP),
                    "nothing was asked of the EndTxn yet: the record can be processed again");
            assertEquals(2, script.begun, "begun again once the stalled transaction is aborted");
            assertEquals(1, script.aborted);
            assertEquals(1, script.commits);
        } finally {
            producer.close();
        }
    }

    @Test
    void aCommitThatTimedOutIsAnUnknownOutcomeAndTheRecordIsNotSentAgain() {
        ScriptedProducer script = new ScriptedProducer();
        script.commitsTimingOut = 1;
        TxnProducer producer = new TxnProducer(id -> script);
        try {

            assertFalse(producer.processOne(record(27), "streams-out", GROUP));
            assertEquals(1, script.sent, "sending it again would be this test's own duplicate");
            assertEquals(0, script.aborted, "the EndTxn may still complete broker-side");
        } finally {
            producer.close();
        }
    }

    private static ConsumerRecord<String, Integer> record(long offset) {
        return new ConsumerRecord<>("streams-in", 4, offset, "k-27", 27);
    }

    /** A real KafkaProducer whose transaction steps are scripted; building one needs no broker. */
    private static final class ScriptedProducer extends KafkaProducer<String, Integer> {
        int offsetCommitsTimingOut;
        int commitsTimingOut;
        int begun;
        int sent;
        int aborted;
        int commits;

        ScriptedProducer() {
            super(settings());
        }

        private static Properties settings() {
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, IntegerSerializer.class);
            props.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, "scripted");
            return props;
        }

        @Override
        public void initTransactions() {
        }

        @Override
        public void beginTransaction() {
            begun++;
        }

        @Override
        public Future<RecordMetadata> send(ProducerRecord<String, Integer> record) {
            sent++;
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void sendOffsetsToTransaction(Map<TopicPartition, OffsetAndMetadata> offsets,
                                             ConsumerGroupMetadata groupMetadata) {
            if (offsetCommitsTimingOut-- > 0) {
                throw new TimeoutException("scripted: the offset commit did not complete");
            }
        }

        @Override
        public void commitTransaction() {
            if (commitsTimingOut-- > 0) {
                throw new TimeoutException("scripted: the EndTxn did not complete");
            }
            commits++;
        }

        @Override
        public void abortTransaction() {
            aborted++;
        }

        @Override
        public void close(Duration timeout) {
            super.close(Duration.ZERO);
        }
    }

    private static String source() throws Exception {
        return Files.readString(MAIN).replaceAll("\\s+", " ");
    }
}
