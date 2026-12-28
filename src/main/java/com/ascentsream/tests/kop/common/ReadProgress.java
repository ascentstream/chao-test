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

import java.util.function.LongSupplier;

/**
 * Whether a consumer is in a position to read, and for how long nothing has arrived since.
 * A consumer that has not been given its partitions cannot read anything, so an empty poll
 * from it is no news. The cold-restart replay of 2026-12-26 reported that nothing had survived
 * the restart because its 30 idle seconds were counted from before the consumer had joined
 * its group: it joined 0.2 s after the patience had run out.
 */
public final class ReadProgress {

    private final LongSupplier clock;
    private long lastProgressAt;
    private boolean reading;

    public ReadProgress(LongSupplier clock) {
        this.clock = clock;
        this.lastProgressAt = clock.getAsLong();
    }

    /** The consumer was given partitions: records can arrive from now on. */
    public void assigned() {
        reading = true;
        lastProgressAt = clock.getAsLong();
    }

    /** The consumer lost its partitions: nothing can arrive until it is given some again. */
    public void revoked() {
        reading = false;
    }

    /** A record arrived. */
    public void advanced() {
        lastProgressAt = clock.getAsLong();
    }

    /** Nothing arrived for the whole patience while the consumer could have read. */
    public boolean idleFor(long patienceMs) {
        return reading && clock.getAsLong() - lastProgressAt >= patienceMs;
    }
}
