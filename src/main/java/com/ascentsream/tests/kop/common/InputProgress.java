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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The processing phase's memory of the input topic: which records it is done with.
 *
 * <p>A rebalance hands a consumer back records it already processed. Without a memory of them
 * they are processed and counted a second time: on 2026-12-28 twenty records whose transactions
 * had committed came back, made twenty duplicates in the output, and brought the count of
 * processed records up to the number fed while ten were still unread.
 */
public final class InputProgress {

    private static final int NAMED_EXAMPLES = 20;

    private final int fed;
    /** per partition, the offset after the last record whose transaction committed */
    private final Map<Integer, Long> committedThrough = new HashMap<>();
    private final Set<String> skippedRecords = new HashSet<>();
    private final List<String> deliveredAgain = new ArrayList<>();
    private int deliveredAgainCount;
    private int committed;

    public InputProgress(int fed) {
        this.fed = fed;
    }

    /**
     * The record was delivered before and the transaction that took it committed: there is
     * nothing to process, and its coming back is counted. False for a record that is new, and
     * for one whose outcome stayed unknown - that one may be delivered again and is.
     */
    public boolean deliveredAgain(int partition, long offset) {
        if (offset >= committedThrough.getOrDefault(partition, 0L)
                || skippedRecords.contains(key(partition, offset))) {
            return false;
        }
        deliveredAgainCount++;
        if (deliveredAgain.size() < NAMED_EXAMPLES) {
            deliveredAgain.add(partition + "@" + offset);
        }
        return true;
    }

    /** The record's transaction committed: nothing below it on this partition comes back. */
    public void committed(int partition, long offset) {
        committed++;
        skippedRecords.remove(key(partition, offset));
        committedThrough.merge(partition, offset + 1, Math::max);
    }

    /** The outcome of the record's transaction stayed unknown: it may be delivered again. */
    public void skipped(int partition, long offset) {
        skippedRecords.add(key(partition, offset));
    }

    /** Every fed record was handled once, whatever came back in between. */
    public boolean done() {
        return committed + skippedRecords.size() >= fed;
    }

    public int committed() {
        return committed;
    }

    public int skipped() {
        return skippedRecords.size();
    }

    public int deliveredAgainCount() {
        return deliveredAgainCount;
    }

    public List<String> deliveredAgainExamples(int limit) {
        return List.copyOf(deliveredAgain.subList(0, Math.min(limit, deliveredAgain.size())));
    }

    private static String key(int partition, long offset) {
        return partition + "@" + offset;
    }
}
