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

import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.apache.pulsar.common.policies.data.RetentionPolicies;

/**
 * The retention every harness sets on its topics. Without it a topic falls under the
 * platform default, KoP's own position-index cursor counts as "consumed", and the ledger is
 * trimmed under the running test: the interleave lane of 2026-12-22 lost its first 1374
 * records that way, twenty seconds before its verifier started reading.
 *
 * <p>Safe for every verification: Pulsar trims only past the slowest cursor, and the checks
 * read client-side files, not the topic.
 */
@Slf4j
public final class TopicRetention {

    /** How many times the policy is set before the run is aborted. */
    public static final int SET_ATTEMPTS = 3;
    /** Wait between two attempts. */
    static final long RETRY_INTERVAL_MS = 1000;
    /** The policy the scenarios use unless they ask for a shorter one: keep everything. */
    public static final int KEEP_FOREVER_MINUTES = -1;

    private TopicRetention() {
    }

    /** The one admin operation this needs, behind an interface so that it can be unit-tested. */
    public interface Setter {
        void setRetention(String topic, RetentionPolicies policies) throws Exception;
    }

    /** Time passing, replaceable in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** Keeps the topic until the test is over. */
    public static void keep(Setter setter, String topic) throws IOException, InterruptedException {
        keep(setter, topic, KEEP_FOREVER_MINUTES);
    }

    /**
     * Keeps the topic for the given minutes (-1 = forever, the default; the compaction
     * scenarios pass their own short retention in).
     */
    public static void keep(Setter setter, String topic, int retentionMinutes)
            throws IOException, InterruptedException {
        keep(setter, topic, retentionMinutes, SET_ATTEMPTS, Thread::sleep);
    }

    public static void keep(Setter setter, String topic, int retentionMinutes, int attempts,
                            Sleeper sleeper) throws IOException, InterruptedException {
        RetentionPolicies policies = new RetentionPolicies(retentionMinutes, -1);
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                setter.setRetention(topic, policies);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                log.warn("set retention for topic {} attempt {}/{} failed: {}",
                        topic, attempt, attempts, e.getMessage());
                if (attempt < attempts) {
                    sleeper.sleep(RETRY_INTERVAL_MS);
                }
            }
        }
        throw new IOException("failed to set retention for topic " + topic
                + " after " + attempts + " attempts, abort test");
    }
}
