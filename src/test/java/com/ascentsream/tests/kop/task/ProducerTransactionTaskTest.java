package com.ascentsream.tests.kop.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ascentsream.tests.kop.task.ProducerTransactionTask.ProducerFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.IntegerSerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * What the producer task does with its producer once a batch failed: the batch is retried on
 * the producer that is left, so which one that is decides whether the retried record is
 * written at all.
 */
class ProducerTransactionTaskTest {

    private static final String TRANSACTIONAL_ID = "scripted";
    private static final Path MAIN = Path.of("src/main/java/com/ascentsream/tests/kop/task/ProducerTransactionTask.java");
    /** Every scripted producer of the running test: each has a network thread, closed here. */
    private final List<KafkaProducer<String, Integer>> built = new ArrayList<>();

    @AfterEach
    void closeTheProducers() {
        built.forEach(producer -> producer.close(Duration.ZERO));
    }

    @Test
    void aSendFailureLeavesANewProducerEvenWhenTheAbortWentThrough() {
        // 2026-12-29, eo-chaos-network-loss iteration 2: a record was appended and only its
        // answer was lost. The harness aborted at once - before the client took note of the
        // failure - so the client kept its epoch and handed the batch's sequence number on to
        // the next record. That record was taken for one already in the log: the broker
        // answered with the old offset and wrote nothing.
        ScriptedProducer first = new ScriptedProducer();
        ScriptedProducer second = new ScriptedProducer();
        ProducerTransactionTask task = taskOn(making(first, second));

        task.abortOrRecreate(true);

        assertEquals(1, first.aborted, "the failed transaction is ended first");
        assertTrue(first.closed, "and the producer whose send failed is closed");
        assertSame(second, task.getProducer(), "the retry goes through a new producer");
        assertEquals(1, second.inited, "whose first step is initTransactions: the epoch moves on");
    }

    @Test
    void aCommitFailureKeepsTheProducerWhenTheAbortWentThrough() {
        // every record of a batch whose commit failed was acknowledged: its sequence numbers
        // are consumed, and the next batch cannot be mistaken for it
        ScriptedProducer first = new ScriptedProducer();
        ProducerTransactionTask task = taskOn(making(first));

        task.abortOrRecreate(false);

        assertEquals(1, first.aborted);
        assertFalse(first.closed, "a producer whose abort went through is good for the retry");
        assertSame(first, task.getProducer());
    }

    @Test
    void anAbortThatKeepsTimingOutReplacesTheProducerOnce() {
        // a producer stuck in its abort is replaced to fence the transaction; a failed send
        // does not add a second new producer to that
        ScriptedProducer first = new ScriptedProducer();
        first.abortsTimingOut = Integer.MAX_VALUE;
        ScriptedProducer second = new ScriptedProducer();
        ProducerTransactionTask task = taskOn(making(first, second));

        task.abortOrRecreate(true);

        assertEquals(0, first.aborted, "no abort went through");
        assertTrue(first.closed, "the stuck producer is closed");
        assertSame(second, task.getProducer(), "and replaced - once");
        assertEquals(1, second.inited);
    }

    @Test
    void eachFailureOfTheSendLoopReachesTheAbortWithItsOwnFlag() throws Exception {
        // which producer the retry gets is decided by the flag, so a send failure that
        // reached the abort like a commit failure would keep the producer again
        String source = Files.readString(MAIN).replaceAll("\\s+", " ");

        assertTrue(source.contains(
                "log.error(\"send batch {} error\", i, e); if (!isDone) { abortOrRecreate(true);"), source);
        assertTrue(source.contains(
                "log.error(\"commit batch {} error\", i, e); if (!isDone) { abortOrRecreate(false);"), source);
    }

    @Test
    void theProductionConstructorMakesItsProducersWithTheTransactionalFactory() throws Exception {
        // the public constructor is the only way a lane gets its producer: wired to the factory
        // that ignores the transactional id, every transactional call would fail at the first send
        String source = Files.readString(MAIN).replaceAll("\\s+", " ");

        assertTrue(source.contains("KafkaClientUtils::getKafkaProducer);"), source);
    }

    /** A task around the first producer a factory hands out. */
    private static ProducerTransactionTask taskOn(ProducerFactory factory) {
        return new ProducerTransactionTask("localhost:9092", TRANSACTIONAL_ID, new String[] {"scripted"},
                Collections.emptyMap(), "unused.csv", new AtomicInteger(), new LinkedBlockingQueue<>(), factory);
    }

    /** A factory that hands the given producers out in order; asked for one more, it fails the test. */
    @SafeVarargs
    private ProducerFactory making(KafkaProducer<String, Integer>... producers) {
        AtomicInteger handedOut = new AtomicInteger();
        return (bootstrapServers, transactionalId) -> {
            int next = handedOut.getAndIncrement();
            if (next >= producers.length) {
                // an Error, not an Exception: the task retries a factory that throws
                throw new AssertionError("producer number " + (next + 1) + " was asked for");
            }
            built.add(producers[next]);
            return producers[next];
        };
    }

    /** A real KafkaProducer whose transaction steps are scripted; building one needs no broker. */
    private static final class ScriptedProducer extends KafkaProducer<String, Integer> {
        int aborted;
        int inited;
        boolean closed;
        /** How many more aborts are answered with a timeout. */
        int abortsTimingOut;

        ScriptedProducer() {
            super(settings());
        }

        private static Properties settings() {
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, IntegerSerializer.class);
            props.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, TRANSACTIONAL_ID);
            return props;
        }

        @Override
        public void initTransactions() {
            inited++;
        }

        @Override
        public void abortTransaction() {
            if (abortsTimingOut-- > 0) {
                throw new TimeoutException("scripted: the EndTxn did not complete");
            }
            aborted++;
        }

        @Override
        public void close(Duration timeout) {
            super.close(Duration.ZERO);
            closed = true;
        }
    }
}
