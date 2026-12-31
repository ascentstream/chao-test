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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the exactly-once verification logic in {@link DataUtil}.
 */
class DataUtilTest {

    @TempDir
    Path tempDir;

    private static final String CONSUMER_TITLE = "partition,offset,key,value,topic";

    private Path writeConsumerFile(String name, List<String> rows) throws IOException {
        Path file = tempDir.resolve(name);
        Files.write(file, rows);
        return file;
    }

    // ---------- checkExactlyConsumer ----------

    @Test
    void exactMatchPassesCheck() throws IOException {
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2"));
        origin.put("t2", Arrays.asList("k,3", "k,4"));
        Path consumerFile = writeConsumerFile("exact.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,1,null,2,t1",
                "0,0,null,3,t2",
                "0,1,null,4,t2"));

        assertTrue(DataUtil.checkExactlyConsumer(origin, "ignored.csv", consumerFile.toString()));
    }

    @Test
    void duplicateDeliveryToleratedAsProtocolRedelivery() throws IOException {
        // asp-kop#422 (closed, not a bug): a read_committed terminal consumer with
        // autocommit gets at-least-once DELIVERY — records delivered past the last
        // committed offset are legally re-delivered after a rebalance that loses
        // in-flight commits. Bounded duplicates must pass (warn, not fail), while
        // completeness (>= 1x each) and purity (no foreign records) still hold.
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2"));
        Path consumerFile = writeConsumerFile("dup.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,1,null,2,t1",
                "0,5,null,2,t1"));

        assertTrue(DataUtil.checkExactlyConsumer(origin, "ignored.csv", consumerFile.toString()),
                "bounded duplicate delivery is protocol-legal redelivery and must pass");
    }

    @Test
    void lostMessageFailsCheck() throws IOException {
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2", "k,3"));
        Path consumerFile = writeConsumerFile("loss.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,1,null,3,t1"));

        assertFalse(DataUtil.checkExactlyConsumer(origin, "ignored.csv", consumerFile.toString()),
                "lost message must fail the exactly-once check");
    }

    @Test
    void crossTopicLossDetectedWhenValueRangesOverlap() throws IOException {
        // Topics with overlapping value ranges (as produced by the startValue bug):
        // t2 lost ALL its messages, but t1 delivered the same values, so a
        // pooled comparison masks the loss. The check must compare per topic.
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2", "k,3"));
        origin.put("t2", Arrays.asList("k,1", "k,2", "k,3"));
        Path consumerFile = writeConsumerFile("overlap.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,1,null,2,t1",
                "0,2,null,3,t1"));

        assertFalse(DataUtil.checkExactlyConsumer(origin, "ignored.csv", consumerFile.toString()),
                "loss on one topic must not be masked by another topic with overlapping values");
    }

    @Test
    void unexpectedValueFailsCheck() throws IOException {
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1"));
        Path consumerFile = writeConsumerFile("extra.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,9,null,99,t1"));

        assertFalse(DataUtil.checkExactlyConsumer(origin, "ignored.csv", consumerFile.toString()),
                "unexpected extra value must fail the check");
    }

    @Test
    void ambiguousSkipBatchDeliveredPassesCheck() throws IOException {
        // overnight c28/c36 signature (2026-12-18): a batch whose commitTxn timed out is
        // skipped by the producer (not in the offset csv), but the transaction actually
        // COMMITTED server-side and the records were delivered. Under read_committed,
        // delivery is itself proof of commit — the values are origin data, not foreign
        // injections, and the check must pass. Purity is judged against the ORIGIN
        // universe; completeness stays judged against the sent csv.
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2", "k,3"));
        Path producerFile = writeConsumerFile("sent-skip.csv", Arrays.asList(
                "partition,offset,value,topic",
                "0,0,1,t1",
                "0,2,2,t1"));
        // value 3 was never recorded as sent (ambiguous skip) but WAS delivered
        Path consumerFile = writeConsumerFile("delivered-skip.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,2,null,2,t1",
                "0,4,null,3,t1"));

        assertTrue(DataUtil.checkExactlyConsumer(origin, producerFile.toString(), consumerFile.toString()),
                "delivery of an ambiguously-skipped batch proves the commit and must pass");
    }

    @Test
    void foreignOutsideOriginStillFailsWithProducerCsv() throws IOException {
        // the origin-universe relaxation must NOT open the door to foreign data:
        // a delivered value that was never produced at all still fails.
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2"));
        Path producerFile = writeConsumerFile("sent-foreign.csv", Arrays.asList(
                "partition,offset,value,topic",
                "0,0,1,t1",
                "0,2,2,t1"));
        Path consumerFile = writeConsumerFile("delivered-foreign.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1",
                "0,2,null,2,t1",
                "0,9,null,999,t1"));

        assertFalse(DataUtil.checkExactlyConsumer(origin, producerFile.toString(), consumerFile.toString()),
                "delivered value outside the origin universe must still fail");
    }

    @Test
    void missingConsumerFileFailsCheck() throws IOException {
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1"));
        Path missing = tempDir.resolve("does-not-exist.csv");

        assertFalse(DataUtil.checkExactlyConsumer(origin, "ignored.csv", missing.toString()),
                "missing consumer output must fail the check");
    }

    // ---------- writeRedeliveryReport ----------

    @Test
    void redeliveryReportCountsDuplicatesAndRegressions() throws IOException {
        // delivery order: 50, 51, 50(dup+regression), 52 -> 1 duplicate, 1 regression
        Map<String, List<String>> unused = new HashMap<>();
        Path consumerFile = writeConsumerFile("redeliver.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,50,null,1,t1",
                "0,51,null,2,t1",
                "0,50,null,1,t1",
                "0,52,null,3,t1",
                "1,7,null,4,t1"));
        int[] result = DataUtil.writeRedeliveryReport(consumerFile.toString());

        org.junit.jupiter.api.Assertions.assertArrayEquals(new int[]{1, 1}, result,
                "one duplicate (t1-p0 offset 50) and one regression (50 after 51)");
        Path report = consumerFile.resolveSibling("redelivery-report.txt");
        assertTrue(java.nio.file.Files.exists(report), "report file must be written next to the CSV");
        List<String> lines = java.nio.file.Files.readAllLines(report);
        assertEquals(2, lines.size(), "one DUPLICATE line and one REGRESSION line");
        assertTrue(lines.get(0).startsWith("DUPLICATE"));
        assertTrue(lines.get(1).startsWith("REGRESSION"));
    }

    @Test
    void redeliveryReportCleanRunIsZeroZero() throws IOException {
        Path consumerFile = writeConsumerFile("clean.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,50,null,1,t1",
                "0,51,null,2,t1"));
        assertArrayEquals(new int[]{0, 0}, DataUtil.writeRedeliveryReport(consumerFile.toString()));
    }

    @Test
    void skippedAmbiguousBatchNotCountedAsLost() throws IOException {
        // (a) semantics: a batch whose commit outcome is unknown was skipped by the
        // producer (never sent, protocol-legal abort path upstream); the verdict must
        // compare the consumer against what was ACTUALLY SENT, not the origin data.
        // origin has values 1,2; producer sent only 1; consumer received 1 -> pass
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2"));
        Path producerFile = writeConsumerFile("sent.csv", Arrays.asList(
                "partition,offset,value,topic",
                "0,0,1,t1"));
        Path consumerFile = writeConsumerFile("cons.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1"));

        assertTrue(DataUtil.checkExactlyConsumer(origin, producerFile.toString(), consumerFile.toString()),
                "a skipped (never-sent) batch must not count as lost: EOS only covers committed data");
    }

    @Test
    void sentButMissingStillFailsUnderSkipTolerance() throws IOException {
        // tolerance must not mask REAL loss: a record the producer DID send and the
        // consumer never received still fails the verdict
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1", "k,2"));
        Path producerFile = writeConsumerFile("sent2.csv", Arrays.asList(
                "partition,offset,value,topic",
                "0,0,1,t1",
                "0,1,2,t1"));
        Path consumerFile = writeConsumerFile("cons2.csv", Arrays.asList(
                CONSUMER_TITLE,
                "0,0,null,1,t1"));

        assertFalse(DataUtil.checkExactlyConsumer(origin, producerFile.toString(), consumerFile.toString()),
                "sent-but-not-consumed remains a verdict failure");
    }

    // ---------- parseTopics ----------

    @Test
    void parseTopicsTrimsAndFiltersEmpty() {
        assertArrayEquals(new String[]{"t1", "t2", "t3"}, DataUtil.parseTopics("t1, t2,,t3 "));
    }

    @Test
    void parseTopicsKeepsPlainList() {
        assertArrayEquals(new String[]{"transaction-1", "transaction-2"},
                DataUtil.parseTopics("transaction-1,transaction-2"));
    }

    @Test
    void parseTopicsRejectsBlankInput() {
        assertThrows(IllegalArgumentException.class, () -> DataUtil.parseTopics(""));
        assertThrows(IllegalArgumentException.class, () -> DataUtil.parseTopics(" , "));
    }
}
