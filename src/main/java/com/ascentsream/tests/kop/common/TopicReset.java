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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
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
 *
 * <p>Nor is an empty listing proof that it is gone: the listing shows a
 * topic's partitions, not its metadata, and a delete removes the partitions
 * first. So for as long as the creates keep finding the topic, the run keeps
 * asking for its deletion.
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

    /** What a delete came to: the topic was deleted, or the listing no longer shows it. */
    private enum DeleteOutcome { DELETED, UNLISTED }

    /**
     * The topic could not be reset, so the harness never reached its test. Its cause is the
     * failure that ended the run; when no create could make the topic, its message also says what
     * the creates were answered.
     */
    public static final class ResetFailed extends IOException {

        ResetFailed(String message, Throwable cause) {
            super(message, cause);
        }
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
                // a delete the listing calls off is not one this run made: the create must
                // still be able to ask for it again if it finds the topic there
                deleted = deleteWhenHosted(admin, topic, sleeper) == DeleteOutcome.DELETED;
                sleeper.sleep(AFTER_DELETE_WAIT_MS);
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new ResetFailed("failed to delete the existing topic " + topic + ", abort test", e);
        }

        // what the failed creates were answered, by first appearance
        Map<String, Integer> answers = new LinkedHashMap<>();
        Exception lastFailure = null;
        int findings = 0;
        // deletions asked for since the creates kept finding the topic, and those that went through
        int deletesAsked = 0;
        int deletesThrough = 0;
        for (int attempt = 1; attempt <= createAttempts; attempt++) {
            try {
                admin.create(topic, partitions);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                lastFailure = e;
                answers.merge(said(e), 1, Integer::sum);
                log.warn("create topic {} attempt {}/{} failed: {}", topic, attempt, createAttempts, e.getMessage());
                // A delete the listing called off is not the last word: the listing shows a
                // topic's partitions only, so what answers "already exists" may be the topic's
                // metadata, left behind by a delete that did not get that far.
                if (!deleted && ++findings >= CREATE_FAILURES_BEFORE_DELETE) {
                    findings = 0;
                    deletesAsked++;
                    try {
                        if (deleteWhatTheCreateFound(admin, topic, sleeper) == DeleteOutcome.DELETED) {
                            deletesThrough++;
                            sleeper.sleep(AFTER_DELETE_WAIT_MS);
                            deleted = true;
                        }
                    } catch (InterruptedException ie) {
                        throw ie;
                    } catch (Exception de) {
                        throw new ResetFailed(
                                "failed to delete the existing topic " + topic + ", abort test", de);
                    }
                    continue;
                }
                if (attempt < createAttempts) {
                    sleeper.sleep(CREATE_RETRY_INTERVAL_MS);
                }
            }
        }
        throw new ResetFailed("failed to create topic " + topic + " after " + createAttempts + " attempts, abort test"
                + howTheCreatesFared(answers, deletesAsked, deletesThrough), lastFailure);
    }

    /**
     * What the abort says of a topic no create could make: what the creates were answered, in the
     * order the answers first came, and - if the topic's deletion was asked for again - how often,
     * and how often it went through. A delete the broker never confirmed is not a deletion.
     */
    private static String howTheCreatesFared(Map<String, Integer> answers, int deletesAsked, int deletesThrough) {
        String said = answers.entrySet().stream()
                .map(answer -> answer.getValue() + " x \"" + answer.getKey() + "\"")
                .collect(Collectors.joining(", "));
        if (deletesAsked == 0) {
            return ": the creates were answered " + said;
        }
        return ": the creates were answered " + said + "; since the creates kept finding it, its deletion was "
                + "asked for " + times(deletesAsked) + " and went through " + times(deletesThrough);
    }

    private static String times(int count) {
        return count == 1 ? "once" : count + " times";
    }

    /** What a failed request was answered; one that says nothing is named by its class. */
    private static String said(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /**
     * Deletes a topic that the creates keep finding although the listing did not show it. The
     * listing only sees a topic's partitions, so what is left may be the topic's metadata alone,
     * which one delete clears when it gets that far. A delete that finds nobody hosting the
     * topic leaves two possibilities. The listing showing the partitions means the topic is
     * there and only not served yet, so it is waited for like any other. The listing showing
     * nothing means the partitions are gone; whether the metadata went with them is what the
     * next creates find out, and they ask again as long as they find it.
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
        if (!isGone(admin, topic)) {
            return deleteWhenHosted(admin, topic, sleeper);
        }
        log.warn("the delete of topic {} was answered like a topic nobody hosts, and the listing does "
                + "not show it, but the create does; carrying on with the create", topic);
        return DeleteOutcome.UNLISTED;
    }

    /**
     * Deletes the topic, waiting out the moments when no broker hosts it. "Nobody hosts this
     * topic" is the server's answer to two different situations. Right after a broker was
     * killed, the topic is there and only not served yet until the bundle is owned again; it is
     * waited for (2026-12-23, eo-chaos-interleave: one such answer aborted an iteration 31
     * seconds into the run). It is also what KoP answers any delete of the topic that failed,
     * one that ran past its one-second wait for it included (2026-12-26, eo-chaos-interleave:
     * the 28 deletes that followed hit a topic that was already gone, and the run never reached
     * the create). The listing tells the two
     * apart: it shows a topic's partitions, so a topic it still shows is only not served yet.
     * One it does not show has lost its partitions; whether its metadata is left is for the
     * create to find out. A listing that cannot be answered proves nothing, and any other
     * failure is still final. Returns what the delete came to, so that a topic the listing
     * called off is not taken for deleted: the listing is one broker's answer, and a create
     * that finds the topic must still be able to ask for its deletion again.
     */
    private static DeleteOutcome deleteWhenHosted(Admin admin, String topic, Sleeper sleeper)
            throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                admin.delete(topic);
                return DeleteOutcome.DELETED;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                if (!isNotHosted(e) || attempt >= DELETE_ATTEMPTS) {
                    throw e;
                }
                if (isGone(admin, topic)) {
                    log.warn("delete topic {} was answered like a topic nobody hosts, and the listing "
                            + "no longer shows it", topic);
                    return DeleteOutcome.UNLISTED;
                }
                log.warn("delete topic {} attempt {}/{}: no broker hosts it yet, retrying",
                        topic, attempt, DELETE_ATTEMPTS);
                sleeper.sleep(DELETE_RETRY_INTERVAL_MS);
            }
        }
    }

    /**
     * Whether the listing no longer shows the topic. A listing that cannot be answered is taken
     * as showing it: nothing may be created over a topic that might still be there.
     */
    private static boolean isGone(Admin admin, String topic) throws InterruptedException {
        try {
            return !admin.exists(topic);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("cannot tell whether topic {} is still there ({}); waiting as if it is",
                    topic, e.getMessage());
            return false;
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
