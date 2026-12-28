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

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the places of the received records. A verdict that a value arrived twice is
 * only the half of it: the places tell one record delivered twice from two records in the log.
 */
class ArrivalsTest {

    /** 2026-12-24T09:53:27.100Z. */
    private static final long SENT_AT = 1798106007100L;

    @Test
    void bothCopiesOfADuplicatedValueAreShownInArrivalOrder() {
        Arrivals arrivals = new Arrivals();
        arrivals.add("interleave", 955, 0, 1374, SENT_AT);
        arrivals.add("interleave", 956, 0, 1375, SENT_AT);
        arrivals.add("interleave", 955, 0, 1376, SENT_AT + 83000);

        assertEquals(List.of(
                "partition 0 offset 1374 at 2026-12-24T09:53:27.100Z",
                "partition 0 offset 1376 at 2026-12-24T09:54:50.100Z"),
                arrivals.of("interleave/955 x2"));
    }

    @Test
    void aFindingThatCountsACopyShortNamesTheSameRecords() {
        Arrivals arrivals = new Arrivals();
        arrivals.add("interleave", 955, 0, 1374, SENT_AT);

        assertEquals(List.of("partition 0 offset 1374 at 2026-12-24T09:53:27.100Z"),
                arrivals.of("interleave/955 (1 of 2)"));
        assertEquals(List.of("partition 0 offset 1374 at 2026-12-24T09:53:27.100Z"),
                arrivals.of("interleave/955"));
    }

    @Test
    void theSameValueOfAnotherTopicHasItsOwnPlaces() {
        Arrivals arrivals = new Arrivals();
        arrivals.add("interleave", 955, 3, 12, SENT_AT);
        arrivals.add("other", 955, 0, 1374, SENT_AT);

        assertEquals(List.of("partition 3 offset 12 at 2026-12-24T09:53:27.100Z"),
                arrivals.of("interleave/955 x2"));
        assertTrue(arrivals.of("interleave/7 x2").isEmpty(), "a value never received");
    }
}
