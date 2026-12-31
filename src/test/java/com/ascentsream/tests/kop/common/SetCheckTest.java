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
    void aRecordWhoseCommitOutcomeStayedUnknownIsFineEitherWay() {
        // a commit that timed out may have committed or aborted broker-side: seeing the
        // record is correct (it committed), not seeing it is correct (it aborted). Only
        // the records with a KNOWN outcome decide the verdict (interleave, 2026-12-22:
        // two such records were the only thing making a healthy run red)
        SetCheck.Outcome visible = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 917, 1L, "a", 918, 1L),
                counts("a", 917, 1L, "a", 918, 1L));
        SetCheck.Outcome absent = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L),
                counts("a", 917, 1L, "a", 918, 1L));

        assertTrue(visible.ok() && absent.ok());
    }

    @Test
    void anUnknownOutcomeDoesNotWhiteOutARealViolation() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 7, 1L),
                counts("a", 917, 1L));

        assertEquals(java.util.List.of("a/7"), outcome.foreign());
        SetCheck.Outcome lost = SetCheck.compare(
                counts("a", 2, 1L, "a", 917, 1L), counts("a", 2, 1L),
                counts("a", 917, 1L));
        assertEquals(java.util.List.of("a/917"), lost.missing(),
                "an unknown value is not expected - but a KNOWN commit still is");
    }

    @Test
    void aValueCommittedAndAlsoLeftUnknownToleratesBothCopies() {
        // 2026-12-28, streams: a record whose commit timed out is skipped, and a rebalance
        // may deliver it again; processed again it commits. If the first attempt committed
        // too, the output holds two copies - one known, one of unknown outcome, which
        // decides nothing
        SetCheck.Outcome both = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 1, 1L), counts("a", 1, 1L));
        SetCheck.Outcome one = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L), counts("a", 1, 1L));

        assertTrue(both.ok(), "one copy committed, the outcome of the other stayed unknown");
        assertTrue(one.ok());
    }

    @Test
    void aCommittedCopyThatDidNotArriveIsMissingThoughACopyOfTheValueIsUnknown() {
        SetCheck.Outcome none = SetCheck.compare(
                counts("a", 1, 1L), counts(), counts("a", 1, 1L));

        assertEquals(java.util.List.of("a/1"), none.missing(),
                "the unknown copy may be there or not - the committed one must be");
    }

    @Test
    void aCopyBeyondTheUnknownOneIsStillADuplicate() {
        SetCheck.Outcome outcome = SetCheck.compare(
                counts("a", 1, 1L), counts("a", 1, 1L, "a", 1, 1L, "a", 1, 1L), counts("a", 1, 1L));

        assertEquals(java.util.List.of("a/1 x3"), outcome.duplicated());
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
