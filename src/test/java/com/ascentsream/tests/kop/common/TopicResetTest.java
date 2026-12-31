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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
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
         * The partitions go with the first delete, but the topic's own metadata stays behind
         * until a delete goes through: the listing shows nothing from then on, and every
         * create is answered "already exists".
         */
        boolean metadataLeftBehind;
        /** Set once the partitions are gone and only the metadata is left. */
        private boolean onlyMetadataLeft;
        /**
         * What the failing creates are answered with, in order; the last answer repeats. An
         * empty one stands for an exception without a message. Empty array: the cluster's state.
         */
        String[] createAnswers = {};
        int createCalls;
        /** The exception the last failing create threw. */
        Exception lastCreateFailure;
        /**
         * Scripted listing answers, one letter per listing in order: T there, F not there,
         * u unavailable, X an interruption of the thread asking. Empty: the cluster's real state.
         */
        String listingAnswers = "";
        int deleteCalls;

        /** Whether the cluster really has the topic. */
        private boolean present() {
            return exists && !onlyMetadataLeft
                    && !(goneAfterDeletes >= 0 && deleteCalls >= goneAfterDeletes);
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
                onlyMetadataLeft = metadataLeftBehind;
                // what the Kafka admin throws while no broker hosts the topic's partitions
                throw new ExecutionException(new UnknownTopicOrPartitionException(
                        "This server does not host this topic-partition"));
            }
            exists = false;
            onlyMetadataLeft = false;
        }

        @Override
        public void create(String topic, int partitions) throws Exception {
            calls.add("create:" + partitions);
            // scripted answers win: the i-th failing create is answered with the i-th of them,
            // the last one repeating; an empty one is an exception without a message
            if (createAnswers.length > 0) {
                String answer = createAnswers[Math.min(createCalls++, createAnswers.length - 1)];
                if (answer.isEmpty()) {
                    throw lastCreateFailure = new IllegalStateException();
                }
                throw lastCreateFailure = new PulsarAdminException(answer);
            }
            // what the real operations answer: the topic is still there, or the scripted
            // number of attempts are to fail
            if (present() || onlyMetadataLeft || createFailuresLeft > 0 || staleCreatesLeft > 0) {
                createFailuresLeft--;
                staleCreatesLeft--;
                throw lastCreateFailure = new PulsarAdminException("Partitioned topic already exists");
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

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertTrue(e.getMessage().contains(TOPIC) && e.getMessage().contains("3"), e.getMessage());
        assertFalse(e.getMessage().contains("since the creates kept finding it"),
                "no delete was asked for since: " + e.getMessage());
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

        assertThrows(TopicReset.ResetFailed.class, () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, sleeper));

        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete"), admin.calls,
                "a streak of creates that find the topic triggers exactly one delete");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L), sleeper.sleeps,
                "no delete before the streak; its wait comes after it");
    }

    @Test
    void aTopicThatSurvivesItsDeletionIsNotReused() {
        // the listing did not show it, the create did, the delete went through - and the
        // create still finds it: that is a broker answering from stale metadata, which the
        // next create outlasts. One delete went through, and that is all this run owes it.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.existsLies = true;
        admin.createFailuresLeft = 100;     // the create keeps finding the topic
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 7, sleeper));

        assertTrue(e.getMessage().contains(TOPIC) && e.getMessage().contains("7"), e.getMessage());
        assertTrue(e.getMessage().endsWith("its deletion was asked for once and went through once"),
                e.getMessage());
        assertEquals(Arrays.asList("exists", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "delete", "create:" + PARTITIONS, "create:" + PARTITIONS,
                "create:" + PARTITIONS, "create:" + PARTITIONS), admin.calls,
                "deleted exactly once, after the creates kept finding the topic");
        assertEquals(Arrays.asList(1000L, 1000L, 3000L, 1000L, 1000L, 1000L), sleeper.sleeps);
    }

    @Test
    void failedDeletionAbortsBeforeAnyCreate() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.deleteFails = true;

        assertThrows(TopicReset.ResetFailed.class,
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

        IOException e = assertThrows(TopicReset.ResetFailed.class,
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
    void aTopicNoBrokerHostsIsNotWaitedForBeforeTheCreate() {
        // 2026-12-26: a delete ran past the broker's one-second wait, and every delete that
        // followed was answered like a topic nobody hosts. The old run kept deleting - 28
        // times - and never reached the create. Now the delete is asked for once per three
        // failed creates, and the run fails on the create, not the delete.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createFailuresLeft = 100;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;
        RecordingSleeper sleeper = new RecordingSleeper();

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 5, sleeper));

        assertTrue(e.getMessage().contains("failed to create topic"), e.getMessage());
        assertFalse(e.getMessage().contains("no longer has the topic"),
                "the listing shows a topic's partitions only: an empty listing is no proof that the "
                + "topic is gone - " + e.getMessage());
        assertEquals(1, admin.calls.stream().filter("delete"::equals).count(),
                "one delete per three failed creates");
        assertEquals(5, admin.calls.stream().filter(c -> c.startsWith("create")).count());
        assertEquals(Collections.nCopies(3, 1000L), sleeper.sleeps,
                "only the waits between creates: no delete retries, nothing to settle");
    }

    @Test
    void aTopicTheListingNoLongerShowsIsAskedForDeletionAsLongAsTheCreateFindsIt() {
        // 2026-12-29, eo-chaos-interleave iteration 3: the delete removed the ten partitions
        // and then ran past the broker's one-second wait, before it reached the topic's own
        // metadata. The listing - it shows a topic's partitions only - was empty from then on,
        // while every create was answered "This topic already exists". The run asked for the
        // deletion once more, read the empty listing as "gone", and spent its remaining 27
        // creates on a topic that was still there.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.metadataLeftBehind = true;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;
        RecordingSleeper sleeper = new RecordingSleeper();

        assertThrows(TopicReset.ResetFailed.class, () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 9, sleeper));

        assertEquals(Arrays.asList("exists", "delete", "exists",
                "create", "create", "create", "delete", "exists",
                "create", "create", "create", "delete", "exists",
                "create", "create", "create", "delete", "exists"), creates(admin.calls),
                "every three creates that find the topic ask for its deletion again");
        assertEquals(Arrays.asList(3000L, 1000L, 1000L, 1000L, 1000L, 1000L, 1000L), sleeper.sleeps,
                "the settling wait of the first delete, then one after every create but the one "
                + "that asked for the next delete");
    }

    @Test
    void aDeleteThatAtLastReachesTheLeftoverMetadataSavesTheRun() throws Exception {
        // the same topic, but one of the deletes asked for since gets through to the metadata:
        // the create that follows it lands
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.metadataLeftBehind = true;
        admin.notHostedDeletesLeft = 4;
        RecordingSleeper sleeper = new RecordingSleeper();

        TopicReset.recreate(admin, TOPIC, PARTITIONS, 13, sleeper);

        assertEquals(Arrays.asList("exists", "delete", "exists",
                "create", "create", "create", "delete", "exists",
                "create", "create", "create", "delete", "exists",
                "create", "create", "create", "delete", "exists",
                "create", "create", "create", "delete", "create"), creates(admin.calls),
                "the topic is deleted by every third failed create until a delete goes through");
        assertEquals(Arrays.asList(3000L, 1000L, 1000L, 1000L, 1000L, 1000L, 1000L, 1000L, 1000L, 3000L),
                sleeper.sleeps, "only the delete that went through is waited out");
    }

    @Test
    void theAbortSaysWhatTheCreatesWereAnsweredAndCarriesTheLastFailure() {
        // 2026-12-29, eo-chaos-interleave iteration 3: 29 creates were answered "This topic
        // already exists", and the thirtieth hit a broker that was being killed: "HTTP 502
        // Bad Gateway". The abort said only that the cluster no longer has the topic but a
        // broker still answers that it exists - neither answer, and no cause.
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createAnswers = new String[] {"This topic already exists", "This topic already exists",
                "HTTP 502 Bad Gateway"};
        admin.notHostedDeletesLeft = 1;

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, new RecordingSleeper()));

        assertSame(admin.lastCreateFailure, e.getCause(), "the failure that ended the run is its cause");
        assertTrue(e.getMessage().endsWith(": the creates were answered 2 x \"This topic already exists\", "
                + "1 x \"HTTP 502 Bad Gateway\"; since the creates kept finding it, its deletion was asked "
                + "for once and went through 0 times"), e.getMessage());
    }

    @Test
    void theAbortSaysHowOftenTheDeletionWasAskedForAndThatNoneWentThrough() {
        // every delete runs past the broker's wait and is answered like a topic nobody hosts:
        // the abort must not call that "deleted"
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.exists = true;
        admin.metadataLeftBehind = true;
        admin.notHostedDeletesLeft = Integer.MAX_VALUE;

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 9, new RecordingSleeper()));

        assertTrue(e.getMessage().endsWith("; since the creates kept finding it, its deletion was asked "
                + "for 3 times and went through 0 times"), e.getMessage());
    }

    @Test
    void anAnswerWithoutWordsIsNamedByItsClass() {
        ScriptedAdmin admin = new ScriptedAdmin();
        admin.createAnswers = new String[] {""};

        IOException e = assertThrows(TopicReset.ResetFailed.class,
                () -> TopicReset.recreate(admin, TOPIC, PARTITIONS, 3, new RecordingSleeper()));

        assertTrue(e.getMessage().contains("3 x \"java.lang.IllegalStateException\""), e.getMessage());
    }

    /** The recorded calls, with the create's argument left out. */
    private static List<String> creates(List<String> calls) {
        return calls.stream().map(call -> call.startsWith("create:") ? "create" : call)
                .collect(Collectors.toList());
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

        IOException e = assertThrows(TopicReset.ResetFailed.class,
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
