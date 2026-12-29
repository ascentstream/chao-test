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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unit tests for the entry point of a harness main: the JVM ends when the harness does. The
 * Kafka and Pulsar clients keep threads that are no daemons, so a main that dies with an
 * uncaught exception leaves the process - and with it the test pod - alive: on 2026-12-23 one
 * stayed that way for 52 minutes, until the job's timeout.
 */
class HarnessMainTest {

    private static final Logger log = LoggerFactory.getLogger(HarnessMainTest.class);

    /** Records the status the harness would exit with instead of ending the test's own JVM. */
    private static final class RecordingExiter implements HarnessMain.Exiter {

        final List<Integer> statuses = new ArrayList<>();

        @Override
        public void exit(int status) {
            statuses.add(status);
        }
    }

    @Test
    void aHarnessThatEndsExitsWithZero() {
        RecordingExiter exiter = new RecordingExiter();

        HarnessMain.run(log, () -> true, exiter);

        assertEquals(Collections.singletonList(0), exiter.statuses);
    }

    @Test
    void aHarnessWhoseVerdictIsFalseExitsWithOne() {
        RecordingExiter exiter = new RecordingExiter();

        HarnessMain.run(log, () -> false, exiter);

        assertEquals(Collections.singletonList(1), exiter.statuses);
    }

    @Test
    void aHarnessThatDiesExitsWithOne() {
        RecordingExiter exiter = new RecordingExiter();

        HarnessMain.run(log, () -> {
            throw new IllegalStateException("the harness died");
        }, exiter);

        assertEquals(Collections.singletonList(1), exiter.statuses);
    }

    @Test
    void anErrorKillingTheHarnessEndsTheJvmToo() {
        RecordingExiter exiter = new RecordingExiter();

        HarnessMain.run(log, () -> {
            throw new OutOfMemoryError("metaspace");
        }, exiter);

        assertEquals(Collections.singletonList(1), exiter.statuses);
    }

    @Test
    void anInterruptedHarnessDiesWithOneAndKeepsTheInterruptFlag() {
        RecordingExiter exiter = new RecordingExiter();
        try {
            HarnessMain.run(log, () -> {
                throw new InterruptedException("stop");
            }, exiter);

            assertEquals(Collections.singletonList(1), exiter.statuses);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt must not be swallowed");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void theJvmEndsWhenTheMainThreadDiesOverALiveThread() throws Exception {
        // a JVM whose main thread died while a non-daemon thread is still running: left to
        // itself it lives until that thread ends, which is two minutes in the child
        ProcessBuilder builder = new ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"),
                "-Dlog4j2.level=info",
                DyingHarness.class.getName());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        List<String> output = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader lines =
                         new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    output.add(line);
                }
            } catch (IOException e) {
                output.add("reading the child's output failed: " + e);
            }
        });
        reader.setDaemon(true);
        reader.start();

        boolean ended = process.waitFor(45, TimeUnit.SECONDS);
        if (!ended) {
            process.destroyForcibly();
        }
        reader.join(TimeUnit.SECONDS.toMillis(10));

        assertTrue(ended, "the JVM must end with its main thread");
        assertFalse(process.isAlive());
        assertEquals(1, process.exitValue());
        String text = String.join("\n", output);
        assertTrue(text.contains("test aborted by unexpected error"), text);
        assertTrue(text.contains("chao test result : false."), text);
    }

    @Test
    void aFailedTopicResetIsNamedInTheVerdict() {
        // 2026-12-29, eo-chaos-interleave iteration 3: a topic whose metadata no delete reached
        // ended the run as "test aborted by unexpected error". The one line the scripts and the
        // archive read said nothing of the reset, and the failure that ended the run was left
        // in the log as the last of thirty warnings.
        RecordingExiter exiter = new RecordingExiter();
        List<String> lines = new ArrayList<>();

        HarnessMain.run(logging(lines), () -> {
            throw new TopicReset.ResetFailed("failed to create topic interleave after 30 attempts, abort test",
                    new IllegalStateException("HTTP 502 Bad Gateway"));
        }, exiter);

        assertEquals(Collections.singletonList(1), exiter.statuses);
        assertEquals(Arrays.asList(
                "error topic reset failed: failed to create topic interleave after 30 attempts, abort test"
                        + " +throwable",
                "info chao test result : false."), lines,
                "the reset is named with the failure that ended it, and the verdict line the scripts read "
                + "is still there");
    }

    /**
     * A logger that keeps a "level message" line instead of writing it; a throwable handed over is
     * noted, not printed.
     */
    private static Logger logging(List<String> lines) {
        return (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("error") || method.getName().equals("info")) {
                        String line = method.getName() + " " + args[0];
                        Object[] words = Arrays.stream(args, 1, args.length)
                                .filter(arg -> !(arg instanceof Throwable)).toArray();
                        lines.add((words.length > 0 ? line.replace("{}", String.valueOf(words[0])) : line)
                                + (args[args.length - 1] instanceof Throwable ? " +throwable" : ""));
                    }
                    return null;
                });
    }

    /** A harness whose main dies while a non-daemon thread is still running. */
    public static final class DyingHarness {

        private DyingHarness() {
        }

        public static void main(String[] args) {
            Thread clientThread = new Thread(() -> {
                try {
                    Thread.sleep(120_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "lingering-client-thread");
            clientThread.start();
            HarnessMain.run(LoggerFactory.getLogger(DyingHarness.class), () -> {
                throw new IllegalStateException("the harness died");
            });
        }
    }
}
