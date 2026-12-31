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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ascentsream.tests.kop.common.Arrivals;
import com.ascentsream.tests.kop.common.SetCheck;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the expected-set of the interleaved-producers run: it is rebuilt from the
 * batch log the run itself wrote, so a consumer must never see a value whose batch was
 * aborted by design or skipped with an unknown outcome.
 */
class InterleavedProducersMessagingTest {

    /** 2026-12-24T09:53:27.100Z. */
    private static final long SENT_AT = 1798106007100L;

    @TempDir
    Path tempDir;

    @Test
    void onlyCommittedBatchesBuildTheExpectedSet() throws Exception {
        Path batches = tempDir.resolve("batches.csv");
        Files.writeString(batches, String.join("\n",
                "producer,round,value,outcome",
                "il-1,1,1,commit",
                "il-1,1,2,commit",
                "il-2,1,3,commit",
                "il-2,1,4,commit",
                "il-1,3,9,abort",
                "il-1,3,10,abort",
                "il-2,4,11,skip",
                "il-2,4,12,skip",
                ""));

        Map<String, Map<Integer, Long>> expected =
                InterleavedProducersMessaging.batchesByOutcome(batches.toString(), "interleave", "commit");

        assertEquals(Map.of("interleave", Map.of(1, 1L, 2, 1L, 3, 1L, 4, 1L)), expected);
    }

    @Test
    void aCommitRecordedTwiceIsExpectedTwice() throws Exception {
        Path batches = tempDir.resolve("batches.csv");
        Files.writeString(batches, String.join("\n",
                "producer,round,value,outcome",
                "il-1,1,5,commit",
                "il-1,2,5,commit",
                "il-1,3,5,abort",
                ""));

        Map<String, Map<Integer, Long>> expected =
                InterleavedProducersMessaging.batchesByOutcome(batches.toString(), "interleave", "commit");

        assertEquals(Map.of("interleave", Map.of(5, 2L)), expected);
    }

    @Test
    void skippedBatchesAreTheUnknownOutcomeNotTheInvisibleOne() throws Exception {
        Path batches = tempDir.resolve("batches.csv");
        Files.writeString(batches, String.join("\n",
                "producer,round,value,outcome",
                "il-1,1,1,commit",
                "il-2,4,11,skip",
                "il-2,4,12,skip",
                ""));

        Map<String, Map<Integer, Long>> unknown =
                InterleavedProducersMessaging.batchesByOutcome(
                        batches.toString(), "interleave", "skip");

        assertEquals(Map.of("interleave", Map.of(11, 1L, 12, 1L)), unknown);
    }

    @Test
    void aDuplicatedValueIsReportedWithWhereEachCopyArrived() {
        // 2026-12-24: "visible twice: interleave/955 x2" stayed unclassified - the CSV that
        // held the offsets was overwritten before anyone read it. The console line is the one
        // thing a rerun cannot take away, so it has to carry the places.
        Arrivals arrivals = new Arrivals();
        arrivals.add("interleave", 955, 0, 1374, SENT_AT);
        arrivals.add("interleave", 956, 0, 1375, SENT_AT);
        arrivals.add("interleave", 955, 0, 1376, SENT_AT + 83000);
        SetCheck.Outcome outcome = SetCheck.compare(Map.of("interleave", Map.of(955, 1L, 956, 1L)),
                Map.of("interleave", Map.of(955, 2L, 956, 1L)));

        assertEquals(List.of("visible twice: interleave/955 x2 - arrived at "
                        + "partition 0 offset 1374 at 2026-12-24T09:53:27.100Z, "
                        + "partition 0 offset 1376 at 2026-12-24T09:54:50.100Z"),
                InterleavedProducersMessaging.duplicateFindings(outcome, arrivals));
        assertTrue(InterleavedProducersMessaging.duplicateFindings(
                SetCheck.compare(Map.of("interleave", Map.of(1, 1L)),
                        Map.of("interleave", Map.of(1, 1L))), arrivals).isEmpty());
    }

    @Test
    void theRunKeepsThePlaceOfEveryRecordItCounts() throws Exception {
        // a place that was never kept reads as "arrived at" with nothing after it
        // laid out on one line: how the call is wrapped must not decide the test
        String source = Files.readString(Path.of(
                "src/main/java/com/ascentsream/tests/kop/InterleavedProducersMessaging.java"))
                .replaceAll("\\s+", " ");

        assertTrue(source.contains("arrivals.add(record.topic(), record.value(), record.partition(), "
                + "record.offset(), record.timestamp())"), "every received record has its place kept");
        assertTrue(source.contains("duplicateFindings(outcome, arrivals)"),
                "the duplicates are reported through the places");
    }
}
