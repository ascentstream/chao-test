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
package com.ascentsream.tests.kop.task;

import static com.ascentsream.tests.kop.common.KafkaClientUtils.checkPartitionLag;
import static com.ascentsream.tests.kop.common.KafkaClientUtils.getPartitionLag;
import java.time.Duration;
import java.util.Map;
import lombok.Data;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Data
public class ConsumerThread extends Thread {
    private static final Logger log = LoggerFactory.getLogger(ConsumerThread.class);
    private final KafkaConsumer<String, Integer> consumer;
    private final ConsumerTask consumerTask;
    // volatile: written by the closing thread, read by this poll loop
    private volatile boolean running = false;

    public ConsumerThread(ConsumerTask consumerTask, KafkaConsumer<String, Integer> consumer) {
        this.consumer = consumer;
        this.consumerTask = consumerTask;
    }

    @Override
    public void run() {
        running = true;
        while (running) {
            try {
                ConsumerRecords<String, Integer> records = consumer.poll(Duration.ofMillis(1000));
                for (ConsumerRecord<String, Integer> record : records) {
                    consumerTask.getConsumedCount().incrementAndGet();
                    // put() blocks when the queue is full instead of throwing like add(),
                    // so a burst of redeliveries cannot silently drop rows from the csv
                    consumerTask.getReceiveQueue().put(record.partition() + "," + record.offset() + ","
                            + record.key() + "," + record.value() + "," + record.topic());
                }
//                if (consumerTask.getConsumedCount().get() >= consumerTask.getMsgTotalNum()) {
//                    Map<TopicPartition, Long> partitionLag = getPartitionLag(consumer, consumer.assignment());
//                    if (!records.isEmpty()) {
//                        partitionLag.forEach((topicPartition, lag) -> {
//                            log.info("get group[{}] lag by consumer: topic {}, partition {}, lag {}",
//                                    consumer.groupMetadata().groupId(), topicPartition.topic(),
//                                    topicPartition.partition(), lag);
//                        });
//                    }
//
//                    if (checkPartitionLag(partitionLag)) {
//                        running = false;
//                    }
//                }
            } catch (WakeupException e) {
                // wakeup() is the supported way to stop the poll loop from another thread
                log.info("consumer woken up, exiting poll loop");
                break;
            } catch (Exception e) {
                log.error("consumer poll error,", e);
            }
        }
    }
}
