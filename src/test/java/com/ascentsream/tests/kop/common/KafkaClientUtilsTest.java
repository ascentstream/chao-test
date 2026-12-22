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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Properties;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the producer settings {@link KafkaClientUtils} hands to the Kafka client.
 *
 * <p>With exactly one request in flight per connection the Kafka client (3.9.1, and the same
 * code in 4.0 and 4.2) mutes a partition when a batch is drained and unmutes it only after the
 * produce response was looked up in the transaction manager's partition table. An epoch bump
 * that lands while that response is still on the wire empties the table, the lookup throws, and
 * the partition stays muted for the rest of the producer's life: every later record to it
 * expires at delivery.timeout.ms. Two archived runs ended that way - transaction-2-8 stuck at
 * 1878/2000 (2026-12-16, network-loss) and transaction-1-9 / transaction-2-6 stuck at 1630/2000
 * (2026-12-21, network-corrupt).
 */
class KafkaClientUtilsTest {

    private static final String BOOTSTRAP = "broker:9092";
    private static final String TRANSACTIONAL_ID = "id-1";
    /** What Kafka itself uses when the setting is left alone. */
    private static final int KAFKA_DEFAULT_MAX_IN_FLIGHT = 5;

    @Test
    void transactionalProducerIsNotLimitedToASingleInFlightRequest() {
        Properties props = KafkaClientUtils.producerProperties(BOOTSTRAP, TRANSACTIONAL_ID);

        // parsing the settings as a producer config also proves they are still a valid combination
        ProducerConfig config = new ProducerConfig(props);
        assertEquals(KAFKA_DEFAULT_MAX_IN_FLIGHT,
            config.getInt(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION));
        assertTrue(config.getBoolean(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG),
            "the settings stay those of an exactly-once producer");
        assertEquals(TRANSACTIONAL_ID, config.getString(ProducerConfig.TRANSACTIONAL_ID_CONFIG));
    }
}
