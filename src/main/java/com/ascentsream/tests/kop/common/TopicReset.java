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
import java.util.Collections;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.pulsar.client.admin.PulsarAdmin;

/**
 * Recreate a test topic from scratch: delete it when it survives from an
 * earlier run, let the deletion settle, then create it with retries.
 *
 * <p>A multi-iteration job (scripts/run-iterations.sh) runs every iteration
 * after the first on a cluster that still carries the previous iteration's
 * topic, so the verdict is only meaningful when each iteration starts from an
 * empty log - and a create that lands while the deletion is still settling
 * must be retried, never silently skipped. So must a delete that finds no
 * broker hosting the topic yet; a delete that fails for any other reason
 * still aborts the run, because a topic that could not be deleted must never
 * be reused.
 */
@Slf4j
public final class TopicReset {

    /** How many times the create is attempted before the run is aborted. */
    public static final int CREATE_ATTEMPTS = 30;
    /** How many times the delete is attempted while no broker hosts the topic. */
    public static final int DELETE_ATTEMPTS = 30;
    /** Wait between the delete and the first create attempt. */
    static final long AFTER_DELETE_WAIT_MS = 3000;
    /** Wait between two create attempts. */
    static final long CREATE_RETRY_INTERVAL_MS = 1000;
    /** Wait between two delete attempts. */
    static final long DELETE_RETRY_INTERVAL_MS = 1000;

    private TopicReset() {
    }

    /** The three admin operations the sequencing needs, behind an interface so it can be unit-tested. */
    public interface Admin {
        boolean exists(String topic) throws Exception;

        void delete(String topic) throws Exception;

        void create(String topic, int partitions) throws Exception;
    }

    /** Time passing, replaceable in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** The production operations: existence and deletion through the Kafka admin, creation through Pulsar. */
    public static Admin viaKafkaAndPulsarAdmin(AdminClient kafkaAdmin, PulsarAdmin pulsarAdmin) {
        return new Admin() {
            @Override
            public boolean exists(String topic) throws Exception {
                return kafkaAdmin.listTopics().names().get().contains(topic);
            }

            @Override
            public void delete(String topic) throws Exception {
                kafkaAdmin.deleteTopics(Collections.singleton(topic)).all().get();
            }

            @Override
            public void create(String topic, int partitions) throws Exception {
                pulsarAdmin.topics().createPartitionedTopic(topic, partitions);
            }
        };
    }

    public static void recreate(Admin admin, String topic, int partitions) throws IOException, InterruptedException {
        recreate(admin, topic, partitions, CREATE_ATTEMPTS, Thread::sleep);
    }

    public static void recreate(Admin admin, String topic, int partitions, int createAttempts, Sleeper sleeper)
            throws IOException, InterruptedException {
        boolean deleted = false;
        try {
            if (admin.exists(topic)) {
                deleteWhenHosted(admin, topic, sleeper);
                sleeper.sleep(AFTER_DELETE_WAIT_MS);
                deleted = true;
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("failed to delete the existing topic " + topic + ", abort test", e);
        }

        for (int attempt = 1; attempt <= createAttempts; attempt++) {
            try {
                admin.create(topic, partitions);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                log.warn("create topic {} attempt {}/{} failed: {}", topic, attempt, createAttempts, e.getMessage());
                if (!deleted) {
                    // The listing can come back empty while the broker is cut off from the
                    // metadata store, which reads as "no such topic". A create that finds the
                    // topic there proves it is: delete it now, once, and carry on.
                    try {
                        deleteWhenHosted(admin, topic, sleeper);
                        sleeper.sleep(AFTER_DELETE_WAIT_MS);
                    } catch (InterruptedException ie) {
                        throw ie;
                    } catch (Exception de) {
                        throw new IOException(
                                "failed to delete the existing topic " + topic + ", abort test", de);
                    }
                    deleted = true;
                    continue;
                }
                if (attempt < createAttempts) {
                    sleeper.sleep(CREATE_RETRY_INTERVAL_MS);
                }
            }
        }
        throw new IOException("failed to create topic " + topic + " after " + createAttempts + " attempts, abort test");
    }

    /**
     * Deletes the topic, waiting out the moments when no broker hosts it. Right after a broker
     * was killed, the server answers a delete with "unknown topic or partition" until the
     * bundle is owned again; on 2026-12-23 one such answer aborted an iteration of
     * eo-chaos-interleave 31 seconds into the run. Any other failure is still final.
     */
    private static void deleteWhenHosted(Admin admin, String topic, Sleeper sleeper) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                admin.delete(topic);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                if (!isNotHosted(e) || attempt >= DELETE_ATTEMPTS) {
                    throw e;
                }
                log.warn("delete topic {} attempt {}/{}: no broker hosts it yet, retrying",
                        topic, attempt, DELETE_ATTEMPTS);
                sleeper.sleep(DELETE_RETRY_INTERVAL_MS);
            }
        }
    }

    /**
     * Whether a failed delete only means that no broker hosts the topic at the moment. The
     * Kafka admin hands the broker's error back wrapped in an ExecutionException.
     */
    static boolean isNotHosted(Exception e) {
        Throwable cause = e;
        while (cause instanceof ExecutionException || cause instanceof CompletionException) {
            Throwable nested = cause.getCause();
            if (nested == null) {
                break;
            }
            cause = nested;
        }
        return cause instanceof UnknownTopicOrPartitionException;
    }
}
