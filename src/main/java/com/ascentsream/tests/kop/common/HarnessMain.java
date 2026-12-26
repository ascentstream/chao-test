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

import org.slf4j.Logger;

/**
 * The entry point of a harness main: the JVM ends when the harness ends - with 0 when its
 * verdict is true, with 1 when it is false or the harness died. The Kafka and Pulsar clients
 * keep threads that are no daemons, so a main that dies with an uncaught exception does not
 * end the process: on 2026-12-23 a harness whose main had died kept its pod - and a runner -
 * busy for 52 minutes, until the job's timeout.
 */
public final class HarnessMain {

    /** What the harness does from its first line to its last; what it hands back is its verdict. */
    @FunctionalInterface
    public interface Body {
        boolean run() throws Exception;
    }

    /** Ends the process. */
    @FunctionalInterface
    public interface Exiter {
        void exit(int status);
    }

    private HarnessMain() {
    }

    /** Runs a harness and ends the JVM with it. */
    public static void run(Logger log, Body body) {
        run(log, body, System::exit);
    }

    static void run(Logger log, Body body, Exiter exiter) {
        int status;
        try {
            status = body.run() ? 0 : 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = died(log, e);
        } catch (Throwable t) {
            status = died(log, t);
        }
        exiter.exit(status);
    }

    /**
     * Reports a dead harness the way ExactlyOnceMessaging does: the scripts read the verdict
     * from the log, so a harness that died before logging one still has to leave it a false.
     */
    private static int died(Logger log, Throwable t) {
        log.error("test aborted by unexpected error", t);
        log.info("chao test result : false.");
        return 1;
    }
}
