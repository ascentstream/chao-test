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
package com.ascentsream.tests.kop.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/**
 * What the harness knows about the send progress over time. The terminal stall is
 * what tells a wedged producer from one that was still sending when the budget ran
 * out, so it has to be exact: stamped by the sending thread, not sampled by the
 * monitor, and counted from the start for a producer that never sent anything.
 */
class SendProgressTest {

    @Test
    void theTerminalStallIsMeasuredFromTheLastProgressNotFromTheStart() {
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);

        assertEquals(0L, progress.terminalStallMs());

        progress.advanced(2);
        assertEquals(0L, progress.terminalStallMs());

        clock.tick(5_000);
        assertEquals(5_000L, progress.terminalStallMs());
    }

    @Test
    void aProducerThatNeverSentAnythingHasBeenStillSinceItStarted() {
        // a producer wedged before its first message (initTransactions never answered)
        // is the worst wedge there is; its stall is the whole run, not zero
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);

        clock.tick(600_000);

        assertEquals(600_000L, progress.terminalStallMs());
    }

    @Test
    void theTerminalStallDoesNotDependOnWhenTheMonitorLooks() {
        // the producer sends its last message at t=2000 and stops. The monitor would
        // only notice at its next 3 s sample; the stall must not wait for that.
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);
        progress.advanced(4);

        clock.tick(2_000);
        progress.advanced(6);                      // last message of the run

        clock.tick(1_900);                // harness reads it 1.9 s later
        assertEquals(1_900L, progress.terminalStallMs());
    }

    @Test
    void theFirstTransactionIsNotAStall() {
        // the first transaction took 13 s to fetch metadata; no message had been sent
        // before it, so nothing was stalled
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);

        clock.tick(13_000);
        progress.advanced(8);

        assertEquals(0L, progress.maxResumedStallMs());
    }

    @Test
    void aStallBetweenTwoProgressesIsTheGapBetweenThem() {
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);
        progress.advanced(10);                        // t=0

        clock.tick(4_000);
        progress.advanced(12);                        // 4 s gap
        assertEquals(4_000L, progress.maxResumedStallMs());

        clock.tick(1_000);
        progress.advanced(14);                        // 1 s gap, the max stays
        assertEquals(4_000L, progress.maxResumedStallMs());

        clock.tick(9_000);
        progress.advanced(16);                       // 9 s gap
        assertEquals(9_000L, progress.maxResumedStallMs());
    }

    @Test
    void everyProgressReportsTheStallThatJustEnded() {
        // a run with stalls of 12 s, 15 s and 12 s had three stalls; the "stalls that
        // ended by themselves" metric counts one log line per stall
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);

        assertNull(progress.advanced(2));              // the first progress ends nothing

        clock.tick(12_000);
        SendProgress.ResumedStall first = progress.advanced(4);
        assertEquals(12_000L, first.ms());
        assertEquals(2, first.from());
        assertEquals(4, first.to());

        clock.tick(15_000);
        assertEquals(15_000L, progress.advanced(6).ms());

        clock.tick(12_000);
        assertEquals(12_000L, progress.advanced(8).ms());

        assertEquals(15_000L, progress.maxResumedStallMs());
    }

    @Test
    void progressInsideTheSameInstantIsNotAStall() {
        TestClock clock = new TestClock();
        SendProgress progress = new SendProgress(clock);

        assertNull(progress.advanced(18));
        assertNull(progress.advanced(20));

        assertEquals(0L, progress.maxResumedStallMs());
    }

    /** A clock the test moves by hand. */
    static final class TestClock implements LongSupplier {
        private long now;

        void tick(long ms) {
            now += ms;
        }

        @Override
        public long getAsLong() {
            return now;
        }
    }
}
