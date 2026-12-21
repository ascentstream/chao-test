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
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.pulsar.client.admin.PulsarAdmin;

/**
 * Recreate a test topic from scratch: delete it when it survives from an
 * earlier run, let the deletion settle, then create it with retries.
 *
 * <p>A multi-iteration job (scripts/run-iterations.sh) runs every iteration
 * after the first on a cluster that still carries the previous iteration's
 * topic, so the verdict is only meaningful when each iteration starts from an
 * empty log - and a create that lands while the deletion is still settling
 * must be retried, never silently skipped.
 */
@Slf4j
public final class TopicReset {

    /** How many times the create is attempted before the run is aborted. */
    public static final int CREATE_ATTEMPTS = 30;
    /** Wait between the delete and the first create attempt. */
    static final long AFTER_DELETE_WAIT_MS = 3000;
    /** Wait between two create attempts. */
    static final long CREATE_RETRY_INTERVAL_MS = 1000;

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
        try {
            if (admin.exists(topic)) {
                admin.delete(topic);
                sleeper.sleep(AFTER_DELETE_WAIT_MS);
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
                if (attempt < createAttempts) {
                    sleeper.sleep(CREATE_RETRY_INTERVAL_MS);
                }
            }
        }
        throw new IOException("failed to create topic " + topic + " after " + createAttempts + " attempts, abort test");
    }
}
