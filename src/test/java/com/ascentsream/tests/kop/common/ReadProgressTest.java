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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for when a consumer with nothing to show may be called idle: only once it holds
 * partitions, and only for silence that began after it got them.
 */
class ReadProgressTest {

    private static final long PATIENCE_MS = 30_000;
    private final AtomicLong now = new AtomicLong();
    private final ReadProgress progress = new ReadProgress(now::get);

    @Test
    void aConsumerWithoutPartitionsIsNeverIdle() {
        // 2026-12-26, cold-restart replay: the consumer joined its group 0.2 s after the
        // patience had run out, and the replay reported that nothing had survived the restart
        now.set(10 * 60 * 1000);

        assertFalse(progress.idleFor(PATIENCE_MS));
    }

    @Test
    void thePatienceIsCountedFromTheAssignment() {
        now.set(40_000);
        progress.assigned();
        now.set(69_999);

        assertFalse(progress.idleFor(PATIENCE_MS), "29.999 s after the assignment");
        now.set(70_000);
        assertTrue(progress.idleFor(PATIENCE_MS), "30 s after the assignment");
    }

    @Test
    void aRecordStartsThePatienceOver() {
        now.set(40_000);
        progress.assigned();
        now.set(60_000);
        progress.advanced();
        now.set(89_999);

        assertFalse(progress.idleFor(PATIENCE_MS));
        now.set(90_000);
        assertTrue(progress.idleFor(PATIENCE_MS));
    }

    @Test
    void aConsumerThatLostItsPartitionsIsNotIdleUntilItGetsSomeAgain() {
        now.set(10_000);
        progress.assigned();
        now.set(20_000);
        progress.revoked();
        now.set(100_000);

        assertFalse(progress.idleFor(PATIENCE_MS), "nothing can arrive without partitions");
        now.set(120_000);
        progress.assigned();
        now.set(149_999);
        assertFalse(progress.idleFor(PATIENCE_MS), "the patience starts again with the assignment");
        now.set(150_000);
        assertTrue(progress.idleFor(PATIENCE_MS));
    }
}
