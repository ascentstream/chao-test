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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The verdict gates of {@link ExactlyOnceMessaging}. A run passes only when the
 * producer accounted for every message (sent + skipped); when it did not, the
 * terminal stall says whether the producer wedged or was still sending when the
 * run budget ended.
 */
class ExactlyOnceMessagingTest {

    @Test
    void fullySentProducerIsAccounted() {
        assertTrue(ExactlyOnceMessaging.producerAccountedFor(2000, 0, 2000));
    }

    @Test
    void ambiguousSkipsCountAsAccounted() {
        // commitTxn-timeout skips are a terminal, counted outcome (sent 1998 + skipped 2)
        assertTrue(ExactlyOnceMessaging.producerAccountedFor(1998, 2, 2000));
    }

    @Test
    void wedgedProducerIsNotAccounted() {
        // the false-green shape: 472 sent, 0 skipped, producer never finished
        assertFalse(ExactlyOnceMessaging.producerAccountedFor(472, 0, 2000));
    }

    @Test
    void wedgedProducerWithSkipsIsStillNotAccounted() {
        assertFalse(ExactlyOnceMessaging.producerAccountedFor(472, 3, 2000));
    }

    // ---- an account that is short: wedge, or still sending when the budget ran out ----
    //
    // Both leave the same count; only the terminal stall tells them apart.

    @Test
    void anIncompleteAccountWithALongTerminalStallIsAWedge() {
        // 322/2000, no progress for 902 s
        assertTrue(ExactlyOnceMessaging.producerWedged(322, 0, 2000, 902_000, 60_000));
    }

    @Test
    void aProducerThatStalledUntilTheEndOfTheBudgetIsAWedge() {
        // 472/2000, zero failures, no progress to the end of the budget: the shape
        // that once read as green because the consumer got the whole sent prefix
        assertTrue(ExactlyOnceMessaging.producerWedged(472, 0, 2000, 560_000, 60_000));
    }

    @Test
    void aProducerThatNeverSentAnythingIsAWedge() {
        // wedged before the first message (initTransactions never answered): its stall
        // is the whole run. Reporting no stall here would file it as a mere cutoff.
        assertTrue(ExactlyOnceMessaging.producerWedged(0, 0, 2000, 600_000, 60_000));
    }

    @Test
    void anIncompleteAccountWithNoStallIsNotAWedge() {
        // 1524/2000, still sending at the fastest rate of the run when the budget ended
        assertFalse(ExactlyOnceMessaging.producerWedged(1524, 0, 2000, 3_890, 60_000));
    }

    @Test
    void aStallAtTheWedgeThresholdIsNotYetAWedge() {
        assertFalse(ExactlyOnceMessaging.producerWedged(10, 0, 2000, 60_000, 60_000));
        assertTrue(ExactlyOnceMessaging.producerWedged(10, 0, 2000, 60_001, 60_000));
    }

    @Test
    void aCompleteAccountIsNeverAWedge() {
        // a resumed stall longer than the threshold is judged by the recovery budget,
        // not here: every message was accounted for
        assertFalse(ExactlyOnceMessaging.producerWedged(2000, 0, 2000, 300_000, 60_000));
    }
}
