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

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * When the producer last made progress, and how long it stood still in between.
 *
 * <p>Progress is stamped by the sending thread itself, so a stall is exact to the
 * message rather than to whenever a monitor thread next looked. Time before the
 * first progress is not a resumed stall (nothing was waiting to resume), but it
 * does count towards the terminal stall: a producer that never sent anything has
 * been still since it started.
 *
 * <p>Thread-safe: {@link #advanced} is called by the sending thread only; the
 * other methods may be called by the monitor thread and by the thread that ends
 * the run.
 */
final class SendProgress {

    /** Value of {@link #lastProgressAtMs} until the first progress. */
    private static final long NO_PROGRESS = Long.MIN_VALUE;

    private final LongSupplier nowMillis;
    private final long startedAtMs;
    private final AtomicLong lastProgressAtMs = new AtomicLong(NO_PROGRESS);
    private volatile long maxResumedStallMs;
    // the account at the previous progress; read by the sending thread only
    private int countAtPreviousProgress;

    SendProgress(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
        this.startedAtMs = nowMillis.getAsLong();
    }

    /**
     * The sending thread accounted for more messages; {@code accountedCount} is the
     * running total (sent + skipped) after them.
     *
     * @return the stall that just ended, or {@code null} if none did (the first
     *         progress, or no time passed since the previous one)
     */
    ResumedStall advanced(int accountedCount) {
        long now = nowMillis.getAsLong();
        long previous = lastProgressAtMs.getAndSet(now);
        int from = countAtPreviousProgress;
        countAtPreviousProgress = accountedCount;
        if (previous == NO_PROGRESS) {
            return null;
        }
        long stallMs = Math.max(0L, now - previous);
        maxResumedStallMs = Math.max(maxResumedStallMs, stallMs);
        return stallMs == 0L ? null : new ResumedStall(stallMs, from, accountedCount);
    }

    /** A stall between two progresses: how long, and the account before and after it. */
    record ResumedStall(long ms, int from, int to) {
    }

    /** How long the producer has stood still, counted from its start if it never moved. */
    long terminalStallMs() {
        long last = lastProgressAtMs.get();
        return Math.max(0L, nowMillis.getAsLong() - (last == NO_PROGRESS ? startedAtMs : last));
    }

    /** The longest gap between two consecutive progresses; the first progress does not count. */
    long maxResumedStallMs() {
        return maxResumedStallMs;
    }
}
