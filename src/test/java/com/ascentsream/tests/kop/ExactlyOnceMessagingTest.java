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
 * Unit tests for the verdict gating in {@link ExactlyOnceMessaging}: a run only
 * passes when the producer ACCOUNTED FOR every message (sent + skipped). A
 * terminally wedged producer whose consumer happened to receive the sent prefix
 * must fail - that shape was judged green on 2026-12-19 (loop20 cycle 10,
 * eo-chaos-mix: sent 472/2000, zero failures, zero progress for the whole 600s
 * budget, "chao test result : true").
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
}
