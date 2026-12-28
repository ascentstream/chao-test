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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.pulsar.client.admin.PulsarAdminException;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the delete-then-create sequencing of {@link TopicReset}. A
 * multi-iteration job recreates its topics on a cluster that still carries the
 * previous iteration's topic, so the sequence must hold when the topic exists
 * and when the deletion is still settling - and when no broker hosts the topic
 * for a moment, as right after a broker was killed.
 */
class TopicResetTest {

    private static final String TOPIC = "at-least-once";
    private static final int PARTITIONS = 10;

    /** Records every call and lets a test script whether the topic exists and how often create fails. */
    private static final class ScriptedAdmin implements TopicReset.Admin {
        final List<String> calls = new ArrayList<>();
        boolean exists;
        int createFailuresLeft;
        boolean deleteFails;
        /** How many more deletes answer that no broker hosts the topic. */
        int notHostedDeletesLeft;
        /**
         * The topic is there, but exists() says it is not: the broker answered the listing
         * with an empty list while it was cut off from the metadata store.
         */
        boolean existsLies;
        /**
         * Creates that are answered "already exists" from stale metadata: the topic is gone, and
         * the create that lands on the other broker goes through.
         */
        int staleCreatesLeft;
        /** How many more listings answer that the topic is not there. */
        int listingMissesLeft;
        /**
         * Once a delete was answered not-hosted, and while more such answers are pending, the
         * listing cannot be answered.
         */
        boolean listingDownWhileUnhosted;
        /** The same moment, as an interruption of the thread asking. */
        boolean interruptOnUnhostedListing;
        /** From this many attempted deletes on, the topic is gone for good. */
        int goneAfterDeletes = -1;
        /**
         * Scripted listing answers, one letter per listing in order: T there, F not there,
         * u unavailable, X an interruption of the thread asking. Empty: the cluster's real state.
         */
        String listingAnswers = "";
        int deleteCalls;

        /** Whether the cluster really has the topic. */
        private boolean present() {
            return exists && !(goneAfterDeletes >= 0 && deleteCalls >= goneAfterDeletes);
        }

        @Override
        public boolean exists(String topic) throws Exception {
            calls.add("exists");
            if (!listingAnswers.isEmpty()) {
                char answer = listingAnswers.charAt(Math.min(listingAnswers.length() - 1,
                        calls.lastIndexOf("exists")));
                if (answer == 'T') {
                    return true;
                }
                if (answer == 'F') {
                    return false;
                }
                if (answer == 'X') {
                    throw new InterruptedException("interrupted");
                }
                throw new IllegalStateException("listing unavailable");
            }
            if (interruptOnUnhostedListing && deleteCalls > 0 && notHostedDeletesLeft > 0) {
                throw new InterruptedException("interrupted");
            }
            if (listingDownWhileUnhosted && deleteCalls > 0 && notHostedDeletesLeft > 0) {
                throw new IllegalStateException("listing unavailable");
            }
            if (!present()) {
                return false;
            }
            if (listingMissesLeft > 0) {
                listingMissesLeft--;
                return false;
            }
            return !existsLies;
        }

        @Override
        public void delete(String topic) throws ExecutionException {
            calls.add("delete");
            deleteCalls++;
            if (deleteFails) {
                throw new IllegalStateException("deletion rejected");
            }
            if (notHostedDeletesLeft > 0) {
                notHostedDeletesLeft--;
                // what the Kafka admin throws while no broker hosts the topic's partitions
                throw new ExecutionException(new UnknownTopicOrPartitionException(
                        "This server does not host this topic-partition"));
            }
            exists = false;
        }

        @Override
        public void create(String topic, int partitions) throws PulsarAdminException {
            calls.add("create:" + partitions);
            // what the real operations answer: the topic is still there, or the scripted
            // number of attempts are to fail
            if (present() || createFailuresLeft > 0 || staleCreatesLeft > 0) {
                createFailuresLeft--;
                staleCreatesLeft--;
                throw new PulsarAdminException("Partitioned topic already exists");
            }
        }
    }

    private static final class RecordingSleeper implements TopicReset.Sleeper {
        final List<Long> sleeps = new ArrayList<>();

        @Override
        public void sleep(long millis) {
            sleeps.add(millis);
        }
    }

    @Test
    void existingTopicIsDeletedAndSettledBeforeItIsCreated() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "create:" + PARTITIONS), admin.calls);
        assertEquals(Arrays.asList(3000L), sleeper.sleeps, "the deletion must settle before the create");
    }

    @Test
    void absentTopicIsCreatedWithoutADeleteOrAWait() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS), admin.calls);
        assertTrue(sleeper.sleeps.isEmpty(), "a fresh cluster must not pay the post-delete wait");
    }

    @Test
    void createIsRetriedWhileTheDeletionIsStillSettling() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.createFailuresLeft = 2;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS), admin.calls);
        assertEquals(Arrays.asList(3000L, 1000L, 1000L), sleeper.sleeps);
    }

    @Test
    void givesUpAfterTheConfiguredCreateAttempts() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;            // deleted first: every later create failure is a plain one
        admin.createFailuresLeft = 100;
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertTrue(e.getMessage().contains(TOPIC) && e.getMessage().contains("3"), e.getMessage());
        assertEquals(3, admin.calls.stream().filter(c -> c.startsWith("create")).count());
        assertEquals(Arrays.asList(3000L, 1000L, 1000L), sleeper.sleeps,
                "the post-delete wait, then one between attempts, none after the last");
    }

    @Test
    void aTopicTheListingNeverShowedIsStillDeletedOnceWhenTheCreateFindsIt() {
        // the case of the old givesUpAfterTheConfiguredCreateAttempts: the listing said no
        // such topic, and every create said otherwise. That is a topic that is there.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createFailuresLeft = 100;
        RecordingSleeper sleeper = new RecordingSleeper();

        assertThrows(IOException.class, () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete"), admin.calls,
                "a streak of creates that find the topic triggers exactly one delete");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps,
                "no delete before the streak; its wait comes after it");
    }

    @Test
    void aTopicThatSurvivesItsDeletionIsNotReused() {
        // the listing did not show it, the create did, the delete went through - and the
        // create still finds it: one delete is all this run owes it
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.existsLies = true;
        admin.createFailuresLeft = 100;     // the create keeps finding the topic
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 4, sleeper));

        assertTrue(e.getMessage().contains(TOPIC) && e.getMessage().contains("4"), e.getMessage());
        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete", "create:" + PARTITIONS), admin.calls,
                "deleted exactly once, after the creates kept finding the topic");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps);
    }

    @Test
    void failedDeletionAbortsBeforeAnyCreate() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.deleteFails = true;

        assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, new RecordingSleeper()));

        assertEquals(Arrays.asList("exists", "delete"), admin.calls,
                "a topic that could not be deleted must never be reused");
    }

    @Test
    void deleteIsRetriedWhileNoBrokerHostsTheTopic() throws Exception {
        // 2026-12-23, eo-chaos-interleave iteration 2: a pod-kill had just taken the broker
        // down, the delete was answered "does not host this topic-partition", and the harness
        // aborted the whole test - after which its JVM hung for 52 minutes
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = 2;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "exists", "delete", "exists", "delete",
                "create:" + PARTITIONS), admin.calls,
                "each answer of \"nobody hosts it\" is checked against the listing");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps,
                "wait between two deletes, then let the successful one settle before the create");
    }

    @Test
    void aDeleteAnsweredNotFoundForATopicTheListingNoLongerShowsEndsTheWait() throws Exception {
        // 2026-12-26, eo-chaos-interleave: the delete ran just past the broker's one-second wait
        // for it and was answered like a topic nobody hosts - though it did run, and to the end.
        // The deletes that followed hit a topic that was already gone, and the run never
        // reached the create.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;
        admin.goneAfterDeletes = 1;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "exists", "create:" + PARTITIONS), admin.calls,
                "a delete that finds the topic gone asks the listing once, then carries on");
        assertEquals(Arrays.asList(3000L), sleeper.sleeps, "only the settling wait before the create");
    }

    @Test
    void aListingThatCannotBeAnsweredKeepsTheDeleteRetrying() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = 2;
        admin.listingDownWhileUnhosted = true;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "exists", "delete", "exists", "delete",
                "create:" + PARTITIONS), admin.calls,
                "an unanswered listing is no proof that the topic is gone");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps);
    }

    @Test
    void anInterruptedListingEndsTheRunAtOnce() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = 2;
        admin.interruptOnUnhostedListing = true;

        assertThrows(InterruptedException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, new RecordingSleeper()));
    }

    @Test
    void aListingThatOnceSaidGoneIsNotTrustedOverACreateThatFindsTheTopic() throws Exception {
        // The listing that followed a failed delete answered "not there" once - and the topic
        // was there, only not hosted yet. The old run kept deleting and succeeded as soon as
        // the bundle was owned again; a run that takes that one answer for final spends its
        // creates on a topic that is still there and gives up.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = 3;
        admin.listingAnswers = "T,F,T,T";
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 6, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "exists",
                "create:" + PARTITIONS, "create:" + PARTITIONS, "create:" + PARTITIONS,
                "delete", "exists", "delete", "exists", "delete", "create:" + PARTITIONS),
                admin.calls, "the create that finds the topic takes the delete up again");
        assertEquals(Arrays.asList(3000L, 1000L, 1000L, 1000L, 3000L), sleeper.sleeps);
    }

    @Test
    void aListingThatCannotBeAnsweredAfterTheCreateFindsTheTopicDoesNotAbort() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = 2;
        admin.listingAnswers = "F,u,T,T";
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 6, sleeper);

        assertEquals(Arrays.asList("exists",
                "create:" + PARTITIONS, "create:" + PARTITIONS, "create:" + PARTITIONS,
                "delete", "exists", "delete", "exists", "delete", "create:" + PARTITIONS),
                admin.calls, "an unanswered listing is no proof that the topic is gone");
        assertEquals(Arrays.asList(1000L, 1000L, 1000L, 3000L), sleeper.sleeps);
    }

    @Test
    void givesUpWhenNoBrokerHostsTheTopicForEveryDeleteAttempt() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertTrue(e.getMessage().contains(TOPIC), e.getMessage());
        assertEquals(TopicReset.DELETE_ATTEMPTS,
                admin.calls.stream().filter("delete"::equals).count());
        assertEquals(Collections.nCopies(TopicReset.DELETE_ATTEMPTS - 1, 1000L), sleeper.sleeps,
                "no sleep after the last attempt");
        assertTrue(admin.exists, "a topic that could not be deleted must never be reused");
    }

    @Test
    void aTopicTheListingDidNotShowIsDeletedOnceTheCreateSaysItIsThere() throws Exception {
        // 2026-12-25: right after chaos hit, the broker answered the listing with no topics at
        // all, so the topic looked absent; it was there, and every create said so.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.existsLies = true;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 5, sleeper);

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete", "create:" + PARTITIONS),
                admin.calls, "creates that keep finding the topic must delete it and retry");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps,
                "the deletion must settle before the retry");
    }

    @Test
    void aStaleAlreadyExistsIsOutlastWithoutADelete() throws Exception {
        // 2026-12-26: the topic was deleted by the broker that owned it; the other broker's
        // metadata cache had gone stale after a ZooKeeper session expiry and kept answering
        // "already exists". The admin requests alternate between the brokers, so the next
        // create lands on the one that knows the topic is gone.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.staleCreatesLeft = 1;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper);

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS),
                admin.calls, "no delete: there is nothing left to delete");
        assertEquals(Arrays.asList(1000L), sleeper.sleeps, "and no wait for a deletion to settle");
    }

    @Test
    void aStaleAlreadyExistsTwiceInARowStillGetsNoDelete() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.staleCreatesLeft = 2;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 4, sleeper);

        assertEquals(0, admin.calls.stream().filter("delete"::equals).count());
        assertEquals(3, admin.calls.stream().filter(c -> c.startsWith("create")).count());
    }

    @Test
    void aTopicTheClusterNoLongerHasIsNotWaitedFor() {
        // the stale answer never clears within the budget: the delete is tried once, the
        // listing confirms the topic is gone, and the run fails on the create, not the delete
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createFailuresLeft = 100;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 5, sleeper));

        assertTrue(e.getMessage().contains("failed to create topic"), e.getMessage());
        assertTrue(e.getMessage().contains("still answers that it exists"),
                "the abort must say what answered the creates - a stale broker, not a topic: " + e.getMessage());
        assertEquals(1, admin.calls.stream().filter("delete"::equals).count(),
                "one try is enough to learn that nobody has the topic");
        assertEquals(5, admin.calls.stream().filter(c -> c.startsWith("create")).count());
        assertEquals(Collections.nCopies(3, 1000L), sleeper.sleeps,
                "only the waits between creates: no delete retries, nothing to settle");
    }

    @Test
    void aListedTopicThatNoBrokerHostsIsStillDeletedBeforeTheCreateIsGivenUp() throws Exception {
        // nobody answered the first delete, but the listing shows the partitions: the topic is
        // there, it is only not served yet, so it is waited for like any other
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.listingMissesLeft = 1;
        admin.notHostedDeletesLeft = 3;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 5, sleeper);

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete", "exists", "delete", "exists", "delete", "exists",
                "delete", "create:" + PARTITIONS), admin.calls);
        assertEquals(Arrays.asList(1000L, 1000L, 1000L, 1000L, 3000L), sleeper.sleeps,
                "two creates apart, two deletes apart, then the settling wait");
    }

    @Test
    void aCreateThatKeepsFindingTheTopicGivesUp() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.existsLies = true;
        admin.deleteFails = true;
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(IOException.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertTrue(e.getMessage().contains(TOPIC), e.getMessage());
        assertEquals(1, admin.calls.stream().filter("delete"::equals).count(),
                "the delete is not retried on its own here: a failed one is final, as before");
        assertEquals(Arrays.asList("create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete"), admin.calls.subList(1, admin.calls.size()));
    }

    @Test
    void productionAttemptCountToleratesAnUnsettledDeletionUpToTheLastAttempt() throws Exception {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createFailuresLeft = TopicReset.CREATE_ATTEMPTS - 1;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, TopicReset.CREATE_ATTEMPTS, sleeper);

        assertEquals(TopicReset.CREATE_ATTEMPTS,
                admin.calls.stream().filter(c -> c.startsWith("create")).count());
    }
}
