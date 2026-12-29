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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link InputProgress}, the processing phase's memory of the input topic.
 *
 * <p>On 2026-12-28 a rebalance handed the streams processor 20 records whose transactions had
 * committed. Having no memory of them it processed them a second time: 20 duplicates in the
 * output, and the count of processed records reached the number fed while 10 were still
 * unread.
 */
class InputProgressTest {

    @Test
    void aRecordDeliveredAgainAfterItsTransactionCommittedIsNotNew() {
        InputProgress progress = new InputProgress(1000);
        for (long offset = 25; offset < 30; offset++) {
            assertFalse(progress.deliveredAgain(0, offset), "first delivery of 0@" + offset);
            progress.committed(0, offset);
        }

        assertTrue(progress.deliveredAgain(0, 27), "27 is below the committed bound of 0");
        assertTrue(progress.deliveredAgain(0, 29));
        assertEquals(2, progress.deliveredAgainCount());
        assertEquals(5, progress.committed(), "a record delivered again is not processed");
    }

    @Test
    void aRecordWhoseOutcomeStayedUnknownMayBeDeliveredAgain() {
        InputProgress progress = new InputProgress(100);
        progress.skipped(4, 27);
        progress.committed(4, 28);

        assertFalse(progress.deliveredAgain(4, 27),
                "the transaction of 4@27 never committed: it is not a record delivered again");
        assertEquals(0, progress.deliveredAgainCount());
    }

    @Test
    void aSkippedRecordThatCommitsLaterIsCountedOnce() {
        InputProgress progress = new InputProgress(2);
        progress.skipped(2, 3);
        progress.committed(2, 4);
        assertTrue(progress.done(), "one committed, one whose outcome stayed unknown");

        progress.committed(2, 3);

        assertEquals(2, progress.committed(), "4, and then 3 when it came back and committed");
        assertEquals(0, progress.skipped());
        assertTrue(progress.done());
        assertTrue(progress.deliveredAgain(2, 3), "committed now: a second delivery is one again");
    }

    @Test
    void recordsDeliveredAgainDoNotBringItCloserToDone() {
        InputProgress progress = new InputProgress(10);
        for (long offset = 0; offset < 6; offset++) {
            progress.committed(0, offset);
        }
        progress.deliveredAgain(0, 1);
        progress.deliveredAgain(0, 2);

        assertFalse(progress.done(), "four fed records are still unread");
        assertEquals(6, progress.committed());
    }

    @Test
    void aSkippedRecordDeliveredTwiceIsOneRecord() {
        InputProgress progress = new InputProgress(2);
        progress.skipped(1, 0);
        progress.deliveredAgain(1, 0);
        progress.skipped(1, 0);
        progress.skipped(1, 0);
        progress.committed(1, 1);

        assertEquals(1, progress.skipped());
        assertTrue(progress.done());
    }

    @Test
    void thePartitionsDoNotKnowOfEachOther() {
        InputProgress progress = new InputProgress(100);
        progress.committed(0, 50);

        assertFalse(progress.deliveredAgain(1, 50), "partition 1 was never handled");
        assertFalse(progress.deliveredAgain(1, 20));
    }

    @Test
    void theRecordsDeliveredAgainAreNamedForTheLog() {
        InputProgress progress = new InputProgress(100);
        progress.committed(1, 3);
        progress.committed(1, 4);
        progress.deliveredAgain(1, 4);
        progress.deliveredAgain(1, 3);

        assertEquals(List.of("1@4", "1@3"), progress.deliveredAgainExamples(20));
    }

    @Test
    void theExamplesStopAtTheLimitButTheCountDoesNot() {
        InputProgress progress = new InputProgress(100);
        for (long offset = 0; offset < 25; offset++) {
            progress.committed(2, offset);
        }
        for (long offset = 0; offset < 25; offset++) {
            progress.deliveredAgain(2, offset);
        }

        assertEquals(25, progress.deliveredAgainCount());
        assertEquals(3, progress.deliveredAgainExamples(3).size());
    }
}
