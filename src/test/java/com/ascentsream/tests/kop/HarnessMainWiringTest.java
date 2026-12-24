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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every harness main has to end its JVM when the harness ends. The clients keep non-daemon
 * threads, so a main that simply returns - or dies - can leave the process, and with it the
 * test pod, alive until the job's timeout (2026-12-23: 52 minutes of a runner). A main either
 * exits itself or runs through {@code HarnessMain}; this reads the sources so that a main
 * added without either cannot go unnoticed.
 */
class HarnessMainWiringTest {

    private static final Path SOURCES = Path.of("src/main/java/com/ascentsream/tests/kop");

    @Test
    void everyMainEndsItsJvmItselfOrRunsThroughHarnessMain() throws IOException {
        List<String> leftAlive = new java.util.ArrayList<>();
        try (Stream<Path> files = Files.list(SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java"))
                    .collect(Collectors.toList())) {
                String source = Files.readString(file);
                if (!source.contains("public static void main(")) {
                    continue;
                }
                if (!source.contains("HarnessMain.run(") && !source.contains("System.exit(")) {
                    leftAlive.add(file.getFileName().toString());
                }
            }
        }

        assertTrue(leftAlive.isEmpty(),
                "harness mains that leave their JVM alive when the harness ends: " + leftAlive);
    }
}
