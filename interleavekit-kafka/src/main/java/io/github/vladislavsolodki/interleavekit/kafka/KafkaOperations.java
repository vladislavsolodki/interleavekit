package io.github.vladislavsolodki.interleavekit.kafka;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;

/**
 * Budget-aware test helpers for caller-owned Kafka producers and consumers.
 *
 * <p>Configure and close clients in the test fixture. Use each consumer from its owning thread and
 * follow the producer implementation's thread-safety contract.
 */
public final class KafkaOperations {
  /** Prevents instantiation of this stateless utility. */
  private KafkaOperations() {}

  /**
   * Publishes two copies of a logical event and waits for each acknowledgement in order.
   *
   * <p>The calls create separate broker records. Redelivery instead reads the original record again
   * at the same topic, partition, and offset. The wait uses the shared budget, while {@code send}
   * and caller serialization remain subject to their own blocking behavior. A failure does not undo
   * a send already attempted.
   *
   * @param <K> producer key type
   * @param <V> producer value type
   * @param producer nonnull caller-owned producer
   * @param event nonnull record supplying topic, key, value, and headers for both sends
   * @param budget shared time available for the operation
   * @return individual broker metadata for the first and second sends in that order
   * @throws InterruptedException if an acknowledgement wait is interrupted
   * @throws ExecutionException if an asynchronous send fails
   * @throws TimeoutException if the budget expires or an acknowledgement wait times out
   */
  public static <K, V> List<RecordMetadata> publishDuplicate(
      Producer<K, V> producer, ProducerRecord<K, V> event, Budget budget)
      throws InterruptedException, ExecutionException, TimeoutException {
    Objects.requireNonNull(producer);
    Objects.requireNonNull(event);
    remaining(budget);
    var first = producer.send(copy(event));
    RecordMetadata firstRecord = first.get(remainingNanos(budget), TimeUnit.NANOSECONDS);
    remaining(budget);
    var second = producer.send(copy(event));
    RecordMetadata secondRecord = second.get(remainingNanos(budget), TimeUnit.NANOSECONDS);
    return List.of(firstRecord, secondRecord);
  }

  /**
   * Polls until the consumer returns a nonempty batch or no time remains before the next poll. A
   * poll that returns records after consuming the budget still yields that batch. Polling advances
   * the consumer position, so retain and process the entire batch before acknowledgement.
   *
   * @param <K> consumer key type
   * @param <V> consumer value type
   * @param consumer configured caller-owned consumer used on its owning thread
   * @param budget shared time available for polling
   * @return the first nonempty batch
   * @throws TimeoutException if no time remains before a poll
   */
  public static <K, V> ConsumerRecords<K, V> awaitRecords(Consumer<K, V> consumer, Budget budget)
      throws TimeoutException {
    while (true) {
      ConsumerRecords<K, V> records = consumer.poll(remaining(budget));
      if (!records.isEmpty()) {
        return records;
      }
    }
  }

  /**
   * Synchronously acknowledges explicit next offsets using the remaining time as the Kafka timeout.
   * The caller must process the corresponding records and manage any database transaction before
   * acknowledging offsets.
   *
   * @param consumer caller-owned consumer used on its owning thread
   * @param offsets next offsets for already processed records, snapshotted before the commit
   * @param budget shared time available for acknowledgement
   * @throws TimeoutException if time is exhausted before the Kafka commit call
   * @throws org.apache.kafka.common.errors.TimeoutException if Kafka's commit times out
   */
  public static void commit(
      Consumer<?, ?> consumer, Map<TopicPartition, OffsetAndMetadata> offsets, Budget budget)
      throws TimeoutException {
    consumer.commitSync(Map.copyOf(offsets), remaining(budget));
  }

  /**
   * Isolates mutable headers and their byte arrays for a send while sharing the key and value.
   *
   * @param <K> record key type
   * @param <V> record value type
   * @param event source record
   * @return a new producer record for one send
   */
  private static <K, V> ProducerRecord<K, V> copy(ProducerRecord<K, V> event) {
    var headers = new RecordHeaders();
    for (var header : event.headers()) {
      byte[] value = header.value();
      headers.add(new RecordHeader(header.key(), value == null ? null : value.clone()));
    }
    return new ProducerRecord<>(
        event.topic(), event.partition(), event.timestamp(), event.key(), event.value(), headers);
  }

  /**
   * Adapts the shared deadline to the producer future's nanosecond wait.
   *
   * @param budget shared time source
   * @return positive remaining nanoseconds
   * @throws TimeoutException if time has expired
   */
  private static long remainingNanos(Budget budget) throws TimeoutException {
    return TimeUnit.NANOSECONDS.convert(remaining(budget));
  }

  /**
   * Checks expiry before a client boundary that can block.
   *
   * @param budget shared time source
   * @return positive time available to the client operation
   * @throws TimeoutException if time has expired
   */
  private static Duration remaining(Budget budget) throws TimeoutException {
    Duration available = Objects.requireNonNull(budget.remaining());
    if (!available.isPositive()) {
      throw new TimeoutException("Kafka operation exceeded its budget");
    }
    return available;
  }
}
