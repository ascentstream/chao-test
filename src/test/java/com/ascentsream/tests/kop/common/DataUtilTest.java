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
    void missingConsumerFileFailsCheck() throws IOException {
        Map<String, List<String>> origin = new HashMap<>();
        origin.put("t1", Arrays.asList("k,1"));
        Path missing = tempDir.resolve("does-not-exist.csv");

        assertFalse(DataUtil.checkExactlyConsumer(origin, "ignored.csv", missing.toString()),
                "missing consumer output must fail the check");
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
