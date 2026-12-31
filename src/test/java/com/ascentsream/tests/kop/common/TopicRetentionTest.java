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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.pulsar.common.policies.data.RetentionPolicies;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the retention every harness must set on its topics. Without it a topic falls
 * under the platform default, KoP's own position-index cursor counts as "consumed", and the
 * ledger is trimmed under a running test: the interleave lane of 2026-12-22 lost the first
 * 1374 records that way twenty seconds before its verifier started, and ListOffsets(earliest)
 * rightly answered 1374.
 */
class TopicRetentionTest {

    private static final class ScriptedPolicies implements TopicRetention.Setter {
        final List<String> calls = new ArrayList<>();
        int failuresLeft;
        RetentionPolicies last;

        @Override
        public void setRetention(String topic, RetentionPolicies policies) throws Exception {
            calls.add(topic);
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new Exception("namespace policy not ready");
            }
            last = policies;
        }
    }

    @Test
    void keepsTheTopicForeverByDefault() throws Exception {
        ScriptedPolicies setter = new ScriptedPolicies();

        TopicRetention.keep(setter, "interleave");

        assertEquals(-1, setter.last.getRetentionTimeInMinutes());
        assertEquals(-1, setter.last.getRetentionSizeInMB());
        assertEquals(List.of("interleave"), setter.calls);
    }

    @Test
    void aMinuteOfRetentionWhenTheScenarioAsksForIt() throws Exception {
        ScriptedPolicies setter = new ScriptedPolicies();

        TopicRetention.keep(setter, "fodder", 1);

        assertEquals(1, setter.last.getRetentionTimeInMinutes());
    }

    @Test
    void retriesWhileThePolicyIsStillSettling() throws Exception {
        ScriptedPolicies setter = new ScriptedPolicies();
        setter.failuresLeft = 2;

        TopicRetention.keep(setter, "streams-in", -1, 3, millis -> { });

        assertEquals(List.of("streams-in", "streams-in", "streams-in"), setter.calls);
    }

    @Test
    void givesUpAfterTheConfiguredAttemptsInsteadOfTestingATrimmableTopic() {
        ScriptedPolicies setter = new ScriptedPolicies();
        setter.failuresLeft = 100;

        IOException e = assertThrows(IOException.class,
                () -> TopicRetention.keep(setter, "streams-out", -1, 3, millis -> { }));

        assertTrue(e.getMessage().contains("streams-out"), e.getMessage());
        assertEquals(3, setter.calls.size());
    }
}
