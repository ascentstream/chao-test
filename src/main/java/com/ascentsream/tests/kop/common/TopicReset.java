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
 *
 * <p>"Already exists" is not proof that the topic is there. After a ZooKeeper
 * session expiry a broker keeps answering from stale topic metadata, and only
 * the broker that deleted the topic knows it is gone. Such a create is
 * outlasted; a delete is tried only when the creates keep failing.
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
    /**
     * How many creates in a row must find the topic before it is deleted. The admin requests
     * alternate between the brokers, so a create answered from stale metadata is followed by one
     * that lands on the broker which knows the topic is gone.
     */
    static final int CREATE_FAILURES_BEFORE_DELETE = 3;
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

    /** What the delete after failed creates established: the topic is deleted, or it was gone all along. */
    private enum DeleteOutcome { DELETED, GONE }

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

        boolean gone = false;
        int findings = 0;
        for (int attempt = 1; attempt <= createAttempts; attempt++) {
            try {
                admin.create(topic, partitions);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                log.warn("create topic {} attempt {}/{} failed: {}", topic, attempt, createAttempts, e.getMessage());
                if (!deleted && !gone && ++findings >= CREATE_FAILURES_BEFORE_DELETE) {
                    try {
                        if (deleteWhatTheCreateFound(admin, topic, sleeper) == DeleteOutcome.DELETED) {
                            sleeper.sleep(AFTER_DELETE_WAIT_MS);
                            deleted = true;
                        } else {
                            gone = true;
                        }
                    } catch (InterruptedException ie) {
                        throw ie;
                    } catch (Exception de) {
                        throw new IOException(
                                "failed to delete the existing topic " + topic + ", abort test", de);
                    }
                    continue;
                }
                if (attempt < createAttempts) {
                    sleeper.sleep(CREATE_RETRY_INTERVAL_MS);
                }
            }
        }
        throw new IOException("failed to create topic " + topic + " after " + createAttempts + " attempts, abort test"
                + (gone ? ": the cluster no longer has the topic, but a broker still answers that it exists" : ""));
    }

    /**
     * Deletes a topic that the creates keep finding although the listing did not show it. The
     * listing only sees a topic's partitions, so what is left may be the topic's metadata alone:
     * one delete clears it. A delete that finds nobody hosting the topic leaves two possibilities.
     * The listing showing the partitions means the topic is there and only not served yet, so it
     * is waited for like any other. The listing showing nothing means the topic is gone and the
     * creates are answered from stale metadata: nothing is left to delete.
     */
    private static DeleteOutcome deleteWhatTheCreateFound(Admin admin, String topic, Sleeper sleeper)
            throws Exception {
        try {
            admin.delete(topic);
            return DeleteOutcome.DELETED;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            if (!isNotHosted(e)) {
                throw e;
            }
        }
        if (admin.exists(topic)) {
            deleteWhenHosted(admin, topic, sleeper);
            return DeleteOutcome.DELETED;
        }
        log.warn("topic {} is gone from the cluster, but a broker still answers that it exists; "
                + "carrying on with the create", topic);
        return DeleteOutcome.GONE;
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
