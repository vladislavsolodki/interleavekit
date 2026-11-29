package io.github.vladislavsolodki.interleavekit.kafka;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** Exercises Kafka adapter behavior at mock producer and consumer boundaries. */
class KafkaOperationsTest {
  private static final Budget BUDGET = () -> Duration.ofSeconds(1);
  private static final TopicPartition PARTITION = new TopicPartition("events", 0);

  /** Duplicate logical events are separate sends with independently mutable header bytes. */
  @Test
  void publishesSeparateRecordsWithIndependentHeaders() throws Exception {
    try (var producer =
        new MockProducer<>(true, null, new StringSerializer(), new StringSerializer())) {
      var original = new ProducerRecord<>("events", 0, "logical-identifier", "payload");
      original.headers().add("id", new byte[] {7});
      original.headers().add("empty", null);
      var sent = KafkaOperations.publishDuplicate(producer, original, BUDGET);
      assertNotEquals(sent.get(0).offset(), sent.get(1).offset());
      var history = producer.history();
      assertEquals(
          List.of("logical-identifier", "logical-identifier"),
          history.stream().map(ProducerRecord::key).toList());
      assertNotSame(history.get(0), history.get(1));
      assertNotSame(
          history.get(0).headers().lastHeader("id").value(),
          history.get(1).headers().lastHeader("id").value());
      assertArrayEquals(new byte[] {7}, history.get(1).headers().lastHeader("id").value());
    }
  }

  /** Empty polls are retried and offsets advance only when the caller commits explicitly. */
  @Test
  void pollsAgainAfterAnEmptyBatchAndCommitsExplicitly() throws Exception {
    try (var consumer = new MockConsumer<String, String>("earliest")) {
      consumer.assign(List.of(PARTITION));
      consumer.updateBeginningOffsets(Map.of(PARTITION, 0L));
      consumer.schedulePollTask(() -> {});
      consumer.schedulePollTask(
          () -> consumer.addRecord(new ConsumerRecord<>("events", 0, 0, "id", "value")));
      assertEquals("id", KafkaOperations.awaitRecords(consumer, BUDGET).iterator().next().key());
      KafkaOperations.commit(consumer, Map.of(PARTITION, new OffsetAndMetadata(1)), BUDGET);
      assertEquals(
          1L,
          consumer
              .committed(java.util.Set.of(PARTITION), Duration.ofSeconds(1))
              .get(PARTITION)
              .offset());
    }
  }

  /** A nonempty batch survives deadline expiry during the poll that advanced the position. */
  @Test
  void returnsFetchedRecordsWhenTheBudgetExpiresDuringPoll() throws Exception {
    var remaining = new AtomicReference<>(Duration.ofSeconds(1));
    var fetched = new ConsumerRecord<>("events", 0, 0, "key", "value");
    try (var consumer = new MockConsumer<String, String>("earliest")) {
      consumer.assign(List.of(PARTITION));
      consumer.updateBeginningOffsets(Map.of(PARTITION, 0L));
      consumer.schedulePollTask(() -> {
        consumer.addRecord(fetched);
        remaining.set(Duration.ZERO);
      });

      assertEquals(
          List.of(fetched),
          KafkaOperations.awaitRecords(consumer, remaining::get).records(PARTITION));
      assertEquals(1L, consumer.position(PARTITION));
      assertThrows(
          TimeoutException.class, () -> KafkaOperations.awaitRecords(consumer, remaining::get));
    }
  }

  /** Once the budget expires, the adapter attempts no additional send, poll, or commit. */
  @Test
  void expiredBudgetPreventsAdditionalOperations() {
    Budget expired = () -> Duration.ZERO;
    try (var consumer = new MockConsumer<String, String>("earliest");
        var producer =
            new MockProducer<>(false, null, new StringSerializer(), new StringSerializer())) {
      assertThrows(TimeoutException.class, () -> KafkaOperations.awaitRecords(consumer, expired));
      assertThrows(
          TimeoutException.class, () -> KafkaOperations.commit(consumer, Map.of(), expired));
      assertThrows(
          TimeoutException.class,
          () ->
              KafkaOperations.publishDuplicate(
                  producer, new ProducerRecord<>("events", "id", "value"), expired));
      assertEquals(0, producer.history().size());
      var calls = new AtomicInteger();
      assertThrows(
          TimeoutException.class,
          () ->
              KafkaOperations.publishDuplicate(
                  producer,
                  new ProducerRecord<>("events", "id", "value"),
                  () -> calls.getAndIncrement() == 0 ? Duration.ofNanos(1) : Duration.ZERO));
      assertEquals(1, producer.history().size());
    }
  }
}
