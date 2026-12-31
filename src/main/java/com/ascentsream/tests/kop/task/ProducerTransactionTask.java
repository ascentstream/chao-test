package com.ascentsream.tests.kop.task;

import com.ascentsream.tests.kop.common.DataUtil;
import com.ascentsream.tests.kop.common.KafkaClientUtils;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.Data;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.OutOfOrderSequenceException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Data
public class ProducerTransactionTask {
    private static final Logger log = LoggerFactory.getLogger(ProducerTransactionTask.class);

    /** Makes a transactional producer; a test's makes one that needs no broker. */
    @FunctionalInterface
    interface ProducerFactory {
        KafkaProducer<String, Integer> make(String bootstrapServers, String transactionalId);
    }

    private final ProducerFactory producerFactory;
    // written by the sending thread, read by the monitor once it stops waiting for it
    private volatile KafkaProducer<String, Integer> producer;
    private String bootstrapServers;
    private String transactionalId;
    private final Map<String, List<String>> producerMessages;
    private final String[] topics;
    private final BlockingQueue<String> sendQueue;
    private final AtomicInteger sendCount;
    private final String producerOffsetFile;
    // batches skipped because their commit outcome is unknown (avoid resending them:
    // if the EndTxn actually succeeded broker-side, a resend would publish duplicates)
    private final AtomicInteger sendFailedCount = new AtomicInteger();
    // signalled after the monitor thread has written the offset file
    private final CountDownLatch resultFileReady = new CountDownLatch(1);
    private volatile boolean isDone = false;
    private volatile Thread sendWorker;
    // stamped by the sending thread on every message it accounts for: the stalls are
    // exact to the message, not to the monitor's next sample
    private final SendProgress sendProgress = new SendProgress(System::currentTimeMillis);

    public ProducerTransactionTask(String bootstrapServers, String transactionalId, String[] topics,
                                   Map<String, List<String>> producerMessages,
                                   String producerOffsetFile,
                                   AtomicInteger sendCount,
                                   BlockingQueue<String> sendQueue) throws IOException {
        this(bootstrapServers, transactionalId, topics, producerMessages, producerOffsetFile, sendCount, sendQueue,
                KafkaClientUtils::getKafkaProducer);
    }

    ProducerTransactionTask(String bootstrapServers, String transactionalId, String[] topics,
                            Map<String, List<String>> producerMessages,
                            String producerOffsetFile,
                            AtomicInteger sendCount,
                            BlockingQueue<String> sendQueue,
                            ProducerFactory producerFactory) {
        this.producerMessages = producerMessages;
        this.producerOffsetFile = producerOffsetFile;
        this.sendCount = sendCount;
        this.sendQueue = sendQueue;
        this.topics = topics;
        this.producerFactory = producerFactory;
        this.producer = producerFactory.make(bootstrapServers, transactionalId);
        this.bootstrapServers = bootstrapServers;
        this.transactionalId = transactionalId;
    }

    public void start() {
        // bounded startup retries: main() is blocked inside this call, so an unbounded
        // loop here would hang the whole test with no max.waiting.time protection
        RuntimeException initFailure = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                producer.initTransactions();
                initFailure = null;
                break;
            } catch (Exception e) {
                log.error("initTransactions attempt {}/5 error", attempt, e);
                initFailure = new IllegalStateException("initTransactions failed", e);
                try {
                    producer.close(Duration.ofMillis(30000));
                } catch (Exception closeEx) {
                    log.warn("close producer after failed initTransactions error", closeEx);
                }
                producer = producerFactory.make(bootstrapServers, transactionalId);
            }
        }
        if (initFailure != null) {
            throw initFailure;
        }
        sendWorker = new Thread(new Runnable() {
            @Override
            public void run() {
                sendAllBatches();
            }
        }, "txn-send-worker");
        sendWorker.start();
        new Thread(new Runnable() {
            @Override
            public void run() {
                monitorSend();
            }
        }, "txn-send-monitor").start();
    }

    /**
     * Wait until the monitor thread has written the producer offset file.
     *
     * @return true if the file was written within the timeout
     */
    public boolean awaitResultFile(long timeoutMs) throws InterruptedException {
        return resultFileReady.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Longest stall the run recovered from. Gates the verdict: a stall that only
     * resolved near the end of the test budget is a recovery failure even if the run
     * eventually turns in complete counts.
     */
    public long getMaxStallMs() {
        return sendProgress.maxResumedStallMs();
    }

    /**
     * How long the producer has stood still when the run ends. Unlike
     * {@link #getMaxStallMs()} (which only records stalls that RESUMED), this
     * measures the TERMINAL stall: a producer wedged until the budget expired
     * reports a stall of nearly the whole budget here. Read it before the producer
     * is stopped - afterwards the harness's own shutdown would be what is measured.
     */
    public long terminalStallMs() {
        return sendProgress.terminalStallMs();
    }

    private void sendAllBatches() {
        int oneTopicSendNum = producerMessages.get(topics[0]).size();
        for (int i = 0; i < oneTopicSendNum && !isDone; i++) {
            Map<String, Integer> values = new HashMap<>();
            List<Future<RecordMetadata>> futures = new ArrayList<>();
            List<RecordMetadata> recordMetadatas = new ArrayList<>();
            boolean retry = false;
            boolean skip = false;

            try {
                producer.beginTransaction();
                for (String topic : topics) {
                    String msgStr = producerMessages.get(topic).get(i);
                    String[] objMsg = msgStr.split(",");
                    int value;
                    if (objMsg.length > 1) {
                        value = Integer.valueOf(objMsg[1]);
                    } else {
                        value = Integer.valueOf(objMsg[0]);
                    }
                    values.put(topic, value);
                    futures.add(producer.send(new ProducerRecord<String, Integer>(topic, value)));
                }
                for (Future<RecordMetadata> future : futures) {
                    recordMetadatas.add(future.get(10, TimeUnit.SECONDS));
                }
            } catch (ProducerFencedException | OutOfOrderSequenceException e) {
                log.warn("batch {} fenced, will recreate producer and retry this batch", i, e);
                creatProducer();
                retry = true;
            } catch (Exception e) {
                log.error("send batch {} error", i, e);
                if (!isDone) {
                    abortOrRecreate(true);
                    retry = true;
                } else {
                    skip = true;
                }
            }

            if (!retry && !skip) {
                try {
                    producer.commitTransaction();
                } catch (ProducerFencedException | OutOfOrderSequenceException e) {
                    log.warn("commit of batch {} fenced, will recreate producer and retry this batch", i, e);
                    creatProducer();
                    retry = true;
                } catch (TimeoutException e) {
                    // Ambiguous outcome: the EndTxn may still complete broker-side. Do NOT
                    // resend this batch - if the commit actually succeeded, a resend would
                    // publish duplicates and break exactly-once semantics ourselves.
                    log.error("commit of batch {} timed out, outcome is unknown, skip this batch ({} messages)",
                            i, topics.length, e);
                    sendFailedCount.addAndGet(topics.length);
                    // a skipped batch moves the account forward like a sent one
                    noteProgress();
                    skip = true;
                } catch (Exception e) {
                    log.error("commit batch {} error", i, e);
                    if (!isDone) {
                        abortOrRecreate(false);
                        retry = true;
                    } else {
                        skip = true;
                    }
                }
            }

            if (retry) {
                i--;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            if (skip) {
                continue;
            }

            final List<RecordMetadata> metadatas = recordMetadatas;
            final Map<String, Integer> sentValues = values;
            // enqueue BEFORE counting, so sendCount == total implies the queue holds everything;
            // on interrupt the row is lost, so count it as failed to keep the monitor's
            // exit condition (sendCount + sendFailedCount == total) reachable
            metadatas.forEach(metadata -> {
                try {
                    sendQueue.put(metadata.partition() + "," + metadata.offset() + ","
                            + sentValues.get(metadata.topic()) + "," + metadata.topic());
                    sendCount.incrementAndGet();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    sendFailedCount.incrementAndGet();
                }
            });
            noteProgress();
        }
        log.info("send worker finished: sent {}, skipped(ambiguous commit) {}, isDone {}",
                sendCount.get(), sendFailedCount.get(), isDone);
    }

    /** Stalls shorter than this end before anyone would call them a stall; they are not logged. */
    private static final long RESUMED_STALL_LOG_MS = 10_000L;

    /**
     * Called by the sending thread whenever the account moved. Logs every stall that
     * ended here, as the sending thread sees it: the line is what the "stalls that
     * ended by themselves" metric counts.
     */
    private void noteProgress() {
        SendProgress.ResumedStall stall = sendProgress.advanced(sendCount.get() + sendFailedCount.get());
        if (stall != null && stall.ms() > RESUMED_STALL_LOG_MS) {
            log.warn("recovery-report: send progress resumed after {} ms stall (suc {} -> {})",
                    stall.ms(), stall.from(), stall.to());
        }
    }

    private static final int ABORT_RETRY_MAX = 3;

    private void monitorSend() {
        int oneTopicSendNum = producerMessages.get(topics[0]).size();
        int sendAllNum = oneTopicSendNum * topics.length;
        while ((sendCount.get() + sendFailedCount.get()) < sendAllNum && !isDone) {
            try {
                // "failed" here and in the closing "sent msg" line means batches whose
                // commit outcome stayed unknown (not resent); a send that failed is
                // retried and is not counted. The wording is kept because the metrics
                // extractor keys on the closing line.
                log.info("sending msg : suc {}, failed {}, total {}.",
                        sendCount.get(), sendFailedCount.get(), sendAllNum);
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                // break, not re-interrupt-and-continue: sleeping with the flag set
                // would throw immediately and turn this loop into a hot spin
                log.warn("send monitor interrupted, stop monitoring");
                Thread.currentThread().interrupt();
                break;
            }
        }
        isDone = true;
        // wait for the worker to fully stop before draining the queue,
        // otherwise rows appended after the drain would be lost from the file
        if (sendWorker != null) {
            try {
                sendWorker.join(180_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (sendWorker.isAlive()) {
                log.warn("send worker still running after 180s, offset file may be incomplete");
            }
        }
        log.info("sent msg : suc {}, failed {}, total {}.",
                sendCount.get(), sendFailedCount.get(), sendAllNum);
        try {
            DataUtil.writeQueueToFile(sendQueue, producerOffsetFile, "partition,offset,value,topic");
        } catch (IOException e) {
            log.error("write producer offset file {} error", producerOffsetFile, e);
        } finally {
            resultFileReady.countDown();
        }
        producer.close();
    }

    /**
     * Recreate the producer. The SAME transactional id is reused on purpose: a stable
     * id is what makes initTransactions bump the epoch, fence any zombie instance and
     * deterministically abort its incomplete transaction - that is the exactly-once
     * fencing guarantee this test is supposed to exercise.
     */
    private void creatProducer() {
        while (!isDone) {
            try {
                producer.close(Duration.ofMillis(30000));
            } catch (Exception ex) {
                log.warn("close old producer error", ex);
            }
            try {
                producer = producerFactory.make(bootstrapServers, transactionalId);
                producer.initTransactions();
                log.info("recreate producer with transactional id {} success", transactionalId);
                return;
            } catch (Exception ex) {
                log.error("recreate producer error, will retry", ex);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        log.warn("give up recreating producer, isDone is set");
    }

    /**
     * Ends the transaction of a batch that failed, and leaves a producer the batch can be
     * retried on.
     *
     * <p>After a send failed the producer is replaced even when the abort went through.
     * The client bumps its own epoch on an abort only when it has taken note of the failed
     * batch first. The failed record's future is completed before that, so an abort called
     * at once can begin from the open transaction: the epoch then stays, and the failed
     * batch's sequence numbers are handed on to the next batch for that partition. A record
     * sent that way carries the sequence of one already in the log - the failed one was
     * appended, only its answer was lost. The broker answers with that one's offset and
     * writes nothing, and the transaction commits without the record. A new producer is a
     * new epoch, and with it a new sequence space.
     *
     * <p>After a commit failed there is no such record: the batch was acknowledged, and its
     * sequence numbers are consumed.
     */
    void abortOrRecreate(boolean sendFailed) {
        try {
            int retry = 0;
            while (!isDone && retry < ABORT_RETRY_MAX) {
                try {
                    retry++;
                    producer.abortTransaction();
                    if (sendFailed) {
                        log.warn("a send failed and its transaction was aborted: replacing the producer "
                                + "so that the retried record gets a new epoch");
                        creatProducer();
                    }
                    return;
                } catch (TimeoutException ex) {
                    log.warn("abortTransaction timeOut, retry {}/{}", retry, ABORT_RETRY_MAX, ex);
                } catch (ProducerFencedException | OutOfOrderSequenceException ex) {
                    log.warn("abort fenced, will recreate producer", ex);
                    creatProducer();
                    return;
                }
            }
            if (!isDone) {
                // An abort that never completes pins the whole producer for the rest of
                // the run (loop20 cycle 10, 2026-12-19: retry 19+ at ~20s each, zero
                // progress for 600s). Recreate instead: a fresh InitProducerId fences
                // this producerId broker-side, which force-aborts the stuck transaction -
                // the recovery this client cannot obtain by waiting.
                log.warn("abortTransaction timed out {} times, recreating producer to fence the stuck transaction",
                        ABORT_RETRY_MAX);
                creatProducer();
            }
        } catch (Exception ex) {
            log.error("abortTransaction error, will recreate producer", ex);
            creatProducer();
        }
    }
}
