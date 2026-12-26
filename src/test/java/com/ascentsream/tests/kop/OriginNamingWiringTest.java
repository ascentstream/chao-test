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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The replay learns which records may have an unknown commit outcome from the origin files
 * the produce phase wrote, one per topic, named by that topic's 0-based position in the topic
 * list. The two sides live in different classes, so a renumbering on one of them compiles
 * fine and only shows up as a replay that misfiles every topic's records under its neighbour -
 * which turned the unknown outcome of an ambiguous commit into a false foreign record on
 * 2026-12-24. This test reads both sources so the naming cannot drift apart again.
 */
class OriginNamingWiringTest {

    private static final Path SOURCES = Path.of("src/main/java/com/ascentsream/tests/kop");

    /** How both sides build the file name: the suffix is the topic's 0-based list position. */
    private static final String FILE_NAME_CONSTRUCTION = "\"messaging-key-\" + i + \".csv\"";

    @Test
    void theProducePhaseWritesAndTheReplayReadsTheSameOriginFileNames() throws Exception {
        String writer = Files.readString(SOURCES.resolve("ExactlyOnceMessaging.java"));
        String reader = Files.readString(SOURCES.resolve("ReplayConsumerMessaging.java"));

        assertTrue(writer.contains(FILE_NAME_CONSTRUCTION),
                "ExactlyOnceMessaging no longer names the origin files "
                        + FILE_NAME_CONSTRUCTION);
        assertTrue(reader.contains(FILE_NAME_CONSTRUCTION),
                "ReplayConsumerMessaging no longer reads the origin files "
                        + FILE_NAME_CONSTRUCTION);
    }
}
