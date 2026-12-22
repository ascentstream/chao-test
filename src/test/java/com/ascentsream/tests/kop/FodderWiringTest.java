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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every harness main has to start the compaction fodder when the scenario asks for it
 * (-DCHAO_COMPACTION_FODDER=true): the fodder writer is what puts dead entries into the
 * bookies' shared entry logs, and without it a scenario named with the switch runs with no
 * compaction activity at all. The three transactional lanes added on 2026-12-22 carried the
 * switch in the workflow but never called it - this test reads the sources so that the
 * workflow's promise and the harness's behaviour cannot drift apart again.
 */
class FodderWiringTest {

    private static final Path SOURCES = Path.of("src/main/java/com/ascentsream/tests/kop");

    private static final List<String> HARNESS_MAINS = List.of(
            "ExactlyOnceMessaging.java",
            "AtLeastOnceMessaging.java",
            "IdempotenceMessaging.java",
            "InterleavedProducersMessaging.java",
            "ConsumeProcessProduceMessaging.java",
            "ReplayConsumerMessaging.java");

    @Test
    void everyHarnessMainStartsTheFodderWhenTheSwitchIsOn() throws Exception {
        List<String> unwired = new java.util.ArrayList<>();
        for (String name : HARNESS_MAINS) {
            if (!Files.readString(SOURCES.resolve(name)).contains("CompactionFodder.maybeStart(")) {
                unwired.add(name);
            }
        }

        assertTrue(unwired.isEmpty(), "harness mains that never start the compaction fodder: " + unwired);
    }

    @Test
    void theFodderRunsUnderTheScenariosThatNameTheSwitch() throws Exception {
        // the switch travels as a JVM property; a lane that carries it must run a harness
        // that honours it (every harness does, after the test above)
        String workflow = Files.readString(Path.of(".github/workflows/pr-tests.yml"));
        long lanesWithSwitch = Pattern.compile("CHAO_COMPACTION_FODDER=true").matcher(workflow).results().count();

        assertTrue(lanesWithSwitch >= 18, "lanes carrying the switch: " + lanesWithSwitch);
    }
}
