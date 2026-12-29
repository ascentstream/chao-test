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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every harness main has to end its JVM when the harness ends - on the failing path too. The
 * clients keep non-daemon threads, so a main that returns, or dies with an uncaught
 * exception, can leave the process, and with it the test pod, alive until the job's
 * timeout (2026-12-23: 52 minutes of a runner; 2026-12-25: 49 minutes of another). A main
 * either runs through {@code HarnessMain} or wraps its whole body in a try/catch that
 * exits; this reads the sources so that a main that does neither cannot go unnoticed.
 *
 * <p>Looking for a {@code System.exit} anywhere in the file is not enough: the two mains
 * that hung on 2026-12-25 both had one, in the catch that cleans up resources - which an
 * exception out of the test body never reaches, because {@code main} declared it.
 */
class HarnessMainWiringTest {

    private static final Path SOURCES = Path.of("src/main/java/com/ascentsream/tests/kop");

    @Test
    void everyMainEndsItsJvmWhenTheHarnessThrows() throws IOException {
        List<String> leftAlive = new ArrayList<>();
        try (Stream<Path> files = Files.list(SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java"))
                    .collect(Collectors.toList())) {
                String source = Files.readString(file);
                if (!source.contains("public static void main(")) {
                    continue;
                }
                if (!runsThroughHarnessMain(source) && !mainCatchesEverything(source)) {
                    leftAlive.add(file.getFileName().toString());
                }
            }
        }

        assertTrue(leftAlive.isEmpty(),
                "harness mains that leave their JVM alive when the harness throws: " + leftAlive);
    }

    @Test
    void aMainThatCatchesByItselfReportsTheDeathLikeHarnessMainDoes() throws IOException {
        // The main that catches by itself logged every death as an unexpected one, so a topic
        // reset that failed in it was named nowhere while the other harnesses named it.
        List<String> ownWay = new ArrayList<>();
        try (Stream<Path> files = Files.list(SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java"))
                    .collect(Collectors.toList())) {
                String source = Files.readString(file);
                if (source.contains("public static void main(") && !runsThroughHarnessMain(source)
                        && !source.contains("HarnessMain.reportDeath(")) {
                    ownWay.add(file.getFileName().toString());
                }
            }
        }

        assertTrue(ownWay.isEmpty(), "harness mains that report a death their own way: " + ownWay);
    }

    private static boolean runsThroughHarnessMain(String source) {
        return source.contains("HarnessMain.run(");
    }

    /**
     * {@code main} declares no checked exception. Whatever checked exception the harness
     * throws is then caught inside {@code main}, which is where these mains exit the JVM;
     * a {@code main} that declares one hands the exception to the JVM, and the clients'
     * non-daemon threads keep the process alive.
     */
    private static boolean mainCatchesEverything(String source) {
        int signature = source.indexOf("public static void main(");
        int bodyStart = source.indexOf('{', signature);
        return !source.substring(signature, bodyStart).contains("throws");
    }
}
