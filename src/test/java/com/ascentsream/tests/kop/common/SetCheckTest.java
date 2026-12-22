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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the committed-vs-received comparison the new transactional lanes verdict on:
 * a cold restart replay, a consume-process-produce chain, and interleaved producers on one
 * partition. Every one of them asserts the same thing - what was committed arrives, exactly
 * once, and nothing else does - so the comparison is one shared, tested function.
 */
class SetCheckTest {

    private static Map<String, Map<Integer, Long>> counts(Object... pairs) {
        Map<String, Map<Integer, Long>> byTopic = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 3) {
            byTopic.computeIfAbsent((String) pairs[i], __ -> new HashMap<>())
                    .merge((Integer) pairs[i + 1], 1L, Long::sum);
        }
        return byTopic;
    }

    @Test
    void whatWasCommittedAndNothingElsePasses() {
        Map<String, Map<Integer, Long>> committed = counts("a", 1, 1L, "a", 2, 1L, "b", 1, 1L);

        SetCheck.Outcome outcome = SetCheck.compare(committed, counts("a", 1, 1L, "a", 2, 1L, "b", 1, 1L));

        assertTrue(outcome.ok());
        assertTrue(outcome.missing().isEmpty() && outcome.duplicated().isEmpty() && outcome.foreign().isEmpty());
    }

    @Test
    void aRecordLostByTheRestartIsMissing() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L, "a", 2, 1L), counts("a", 1, 1L));

        assertEquals(java.util.List.of("a/2"), outcome.missing());
        assertTrue(!outcome.ok());
    }

    @Test
    void aRecordDeliveredTwiceIsADuplicateEvenThoughItWasCommitted() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 1, 1L));

        assertEquals(java.util.List.of("a/1 x2"), outcome.duplicated());
        assertTrue(!outcome.ok());
    }

    @Test
    void aRecordThatWasNeverCommittedIsForeignThisIsWhereAnAbortedBatchResurfaces() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 7, 1L));

        assertEquals(java.util.List.of("a/7"), outcome.foreign());
        assertTrue(!outcome.ok());
    }

    @Test
    void aCommittedDuplicateIsLegalAndRequiresBothCopies() {
        // the EOS verdict tolerates protocol-legal redelivery only where the harness itself
        // committed the value twice; then receiving it twice is correct, receiving it once is not
        SetCheck.Outcome both = SetCheck.compare(
                counts("a", 5, 1L, "a", 5, 1L), counts("a", 5, 1L, "a", 5, 1L));
        SetCheck.Outcome once = SetCheck.compare(
                counts("a", 5, 1L, "a", 5, 1L), counts("a", 5, 1L));

        assertTrue(both.ok());
        assertEquals(java.util.List.of("a/5 (1 of 2)"), once.missing());
    }

    @Test
    void topicsAreIndependent() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L), counts("b", 1, 1L));

        assertEquals(java.util.List.of("a/1"), outcome.missing());
        assertEquals(java.util.List.of("b/1"), outcome.foreign());
    }

    @Test
    void findingsAreSortedSoReportsAreStable() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 2, 1L, "a", 1, 1L), counts("a", 3, 1L, "a", 4, 1L));

        assertEquals(java.util.List.of("a/1", "a/2"), outcome.missing());
        assertEquals(java.util.List.of("a/3", "a/4"), outcome.foreign());
    }
}
