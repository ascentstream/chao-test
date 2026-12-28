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

import com.ascentsream.tests.kop.common.ReadProgress;
import com.ascentsream.tests.kop.common.SetCheck;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the verdict of the cold-restart replay. The produce phase hands the replay
 * the records it saw acknowledged inside committed transactions; the records whose commit
 * timed out it skips without resending, and those may have committed broker-side. They are an
 * unknown outcome, not records that were never written: on 2026-12-23 two of them (batch 446
 * of 2000) failed a replay in which every original arrived exactly once.
 */
class ReplayConsumerMessagingTest {

    private static final String TOPIC = "transaction-1";
    /** The replay's idle patience, as in the main. */
    private static final long IDLE_MS = 30_000;

    @TempDir
    Path tempDir;

    private static Map<String, Map<Integer, Long>> counts(int... values) {
        Map<Integer, Long> counts = new HashMap<>();
        for (int value : values) {
            counts.merge(value, 1L, Long::sum);
        }
        return Collections.singletonMap(TOPIC, counts);
    }

    @Test
    void aRecordWhoseCommitStayedUnknownMayBeReplayedAndMayNot() {
        Map<String, Map<Integer, Long>> originals = counts(1, 2, 3, 4);
        Map<String, Map<Integer, Long>> committed = counts(1, 2, 3);

        // the commit of record 4 timed out: it may have committed broker-side or not
        assertTrue(ReplayConsumerMessaging.check(originals, committed, counts(1, 2, 3, 4)).ok());
        assertTrue(ReplayConsumerMessaging.check(originals, committed, counts(1, 2, 3)).ok());
    }

    @Test
    void aCommittedRecordLostByTheRestartIsStillALoss() {
        SetCheck.Outcome outcome =
                ReplayConsumerMessaging.check(counts(1, 2, 3), counts(1, 2, 3), counts(1, 2));

        assertFalse(outcome.ok());
        assertEquals(Collections.singletonList(TOPIC + "/3"), outcome.missing());
    }

    @Test
    void anUnknownRecordDoesNotExcuseALostCommittedOne() {
        Map<String, Map<Integer, Long>> originals = counts(1, 2);
        Map<String, Map<Integer, Long>> committed = counts(1);

        // record 2 was skipped by the producer, record 1 was committed and is gone
        SetCheck.Outcome outcome = ReplayConsumerMessaging.check(originals, committed, counts(2));

        assertFalse(outcome.ok());
        assertEquals(Collections.singletonList(TOPIC + "/1"), outcome.missing());
    }

    @Test
    void aRecordDeliveredTwiceIsStillADuplicate() {
        SetCheck.Outcome outcome =
                ReplayConsumerMessaging.check(counts(1, 2), counts(1, 2), counts(1, 2, 2));

        assertFalse(outcome.ok());
        assertEquals(Collections.singletonList(TOPIC + "/2 x2"), outcome.duplicated());
    }

    @Test
    void aRecordTheProducePhaseNeverHandledIsStillForeign() {
        Map<String, Map<Integer, Long>> originals = counts(1, 2, 3, 4);
        Map<String, Map<Integer, Long>> committed = counts(1, 2, 3);

        SetCheck.Outcome outcome =
                ReplayConsumerMessaging.check(originals, committed, counts(1, 2, 3, 9));

        assertFalse(outcome.ok());
        assertEquals(Collections.singletonList(TOPIC + "/9"), outcome.foreign());
    }

    @Test
    void originalsAreReadFromTheProducePhasesFilesInTopicOrder() throws Exception {
        // one "key,value" file per topic, numbered from 0 in the order of the topic list -
        // the way ExactlyOnceMessaging writes them (a 1-based read misfiles every topic's
        // records under its neighbour and leaves the last topic without originals)
        Path origin = tempDir.resolve("origin");
        Files.createDirectories(origin);
        Files.writeString(origin.resolve("messaging-key-0.csv"),
                String.join("\n", "key,value", "transaction0_0,1", "transaction0_1,2", ""));
        Files.writeString(origin.resolve("messaging-key-1.csv"),
                String.join("\n", "key,value", "transaction1_0,101", ""));

        Map<String, Map<Integer, Long>> originals = ReplayConsumerMessaging.readOriginals(
                origin, new String[] {"transaction-1", "transaction-2"});

        assertEquals(Map.of("transaction-1", Map.of(1, 1L, 2, 1L), "transaction-2", Map.of(101, 1L)),
                originals);
    }

    @Test
    void aMissingOriginFileLeavesNoRecordKnownToBeUnknown() throws Exception {
        // a data dir without the origin files: the replay then judges against the committed
        // set alone, the way it did before
        Map<String, Map<Integer, Long>> originals =
                ReplayConsumerMessaging.readOriginals(tempDir.resolve("nowhere"), new String[] {TOPIC});

        assertEquals(Collections.emptyMap(), originals);
    }

    @Test
    void theIdleClockStartsWhenTheConsumerIsGivenItsPartitions() {
        // 2026-12-26, cold-restart replay: the consumer joined its group 0.2 s after the 30 idle
        // seconds had run out, and the replay reported that nothing had survived the restart
        AtomicLong now = new AtomicLong();
        ReadProgress progress = new ReadProgress(now::get);
        ConsumerRebalanceListener listener = ReplayConsumerMessaging.readinessListener(progress);
        TopicPartition partition = new TopicPartition(TOPIC, 0);

        now.set(600_000);
        assertFalse(progress.idleFor(IDLE_MS), "ten minutes without partitions is no silence");
        listener.onPartitionsAssigned(List.of(partition));
        now.set(629_999);
        assertFalse(progress.idleFor(IDLE_MS));
        now.set(630_000);
        assertTrue(progress.idleFor(IDLE_MS), "thirty seconds of silence since the assignment");

        listener.onPartitionsRevoked(List.of(partition));
        assertFalse(progress.idleFor(IDLE_MS), "nothing can arrive without partitions");
        now.set(900_000);
        listener.onPartitionsAssigned(List.of(partition));
        assertFalse(progress.idleFor(IDLE_MS), "the patience starts again with the assignment");
    }

    @Test
    void anEmptyAssignmentDoesNotStartTheIdleClock() {
        AtomicLong now = new AtomicLong();
        ReadProgress progress = new ReadProgress(now::get);

        ReplayConsumerMessaging.readinessListener(progress).onPartitionsAssigned(List.of());
        now.set(600_000);

        assertFalse(progress.idleFor(IDLE_MS), "a consumer holding no partition can never read");
    }

    @Test
    void theReplaySubscribesWithThatListenerAndAsksTheProgressBeforeItEndsTheLog()
            throws Exception {
        // laid out on one line: how the calls are wrapped must not decide the test
        String source = Files.readString(Path.of(
                "src/main/java/com/ascentsream/tests/kop/ReplayConsumerMessaging.java"))
                .replaceAll("\\s+", " ");

        assertTrue(source.contains("consumer.subscribe(Arrays.asList(topics), readinessListener(progress))"),
                "the consumer is subscribed with the listener that notes its partitions");
        assertTrue(source.contains("if (progress.idleFor(IDLE_EXIT_MS)) {"),
                "the log is called ended only on the progress' word");
        assertTrue(source.contains("progress.advanced();"), "a poll with records counts as progress");
    }
}
