package io.github.vladislavsolodki.interleavekit.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.vladislavsolodki.interleavekit.core.NamedInvariant;
import io.github.vladislavsolodki.interleavekit.core.RunOptions;
import io.github.vladislavsolodki.interleavekit.core.Scenario;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome;
import io.github.vladislavsolodki.interleavekit.core.ScenarioSuite;
import io.github.vladislavsolodki.interleavekit.jdbc.JdbcAssertions;
import io.github.vladislavsolodki.interleavekit.testing.IntegrationContainers;
import io.github.vladislavsolodki.interleavekit.testing.TestTransaction;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Network;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Verifies broker offsets and durable payment effects against Kafka and PostgreSQL. */
class KafkaDeliveryTest {
  private static final System.Logger LOGGER = System.getLogger(KafkaDeliveryTest.class.getName());
  private static final Duration CLIENT_CLOSE = Duration.ofSeconds(3);
  private static final RunOptions OPTIONS =
      new RunOptions(Duration.ofSeconds(25), Duration.ofSeconds(5), 256);
  private static final Scenario.Checkpoint BEFORE_DATABASE_COMMIT =
      new Scenario.Checkpoint("consumer", "before database commit");
  private static final Scenario.Checkpoint BEFORE_OFFSET_COMMIT =
      new Scenario.Checkpoint("consumer", "before offset commit");
  private static final Scenario.Checkpoint AFTER_OFFSET_COMMIT =
      new Scenario.Checkpoint("consumer", "after offset commit");
  private static Network network;
  private static KafkaContainer kafka;
  private static PostgreSQLContainer postgres;
  private static DataSource dataSource;
  private static JdbcAssertions assertions;

  /** Starts the pinned services and creates durable state for the payment fixtures. */
  @BeforeAll
  static void start() throws SQLException {
    network = IntegrationContainers.network();
    postgres = IntegrationContainers.postgres().withNetwork(network);
    postgres.start();
    IntegrationContainers.assertNetwork(postgres, network);
    dataSource = IntegrationContainers.dataSource(postgres);
    assertions = new JdbcAssertions(dataSource);
    kafka =
        IntegrationContainers.isolate(
                new KafkaContainer(
                    IntegrationContainers.image("kafka").asCompatibleSubstituteFor("apache/kafka")),
                9092)
            .withNetwork(network);
    kafka.start();
    IntegrationContainers.assertNetwork(kafka, network);
    IntegrationContainers.assertImage(kafka, "kafka");
    String brokerVersion = kafka.getDockerImageName().split("[:@]")[1];
    assertTrue(kafka.getLogs().contains("Kafka version: " + brokerVersion));
    LOGGER.log(System.Logger.Level.INFO, "Kafka broker version {0}", brokerVersion);
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE processed_events (event_id text PRIMARY KEY)");
      statement.execute("CREATE TABLE effects (event_id text NOT NULL, amount integer NOT NULL)");
      statement.execute("CREATE TABLE payments (event_id text PRIMARY KEY)");
      statement.execute(
          "CREATE TABLE pending_events (event_id text PRIMARY KEY REFERENCES payments(event_id))");
    }
  }

  /** Stops both services and closes the isolated network after the clients finish. */
  @AfterAll
  static void stop() {
    try {
      if (kafka != null) {
        kafka.close();
      }
    } finally {
      try {
        if (postgres != null) {
          postgres.close();
        }
      } finally {
        if (network != null) {
          network.close();
        }
      }
    }
  }

  /** Distinct broker offsets for one logical event produce one effect with idempotent storage. */
  @Test
  void duplicateLogicalEventHasDistinctOffsetsAndOneBusinessEffect() throws Exception {
    String topic = topic();
    String event = UUID.randomUUID().toString();
    Scenario.named("duplicate logical event")
        .participant(
            "consumer",
            context ->
                withClients(
                    topic,
                    group(),
                    "lz4",
                    (consumer, producer) -> {
                      List<RecordMetadata> sent =
                          KafkaOperations.publishDuplicate(
                              producer, new ProducerRecord<>(topic, event, "effect"), context);
                      assertNotEquals(sent.get(0).offset(), sent.get(1).offset());
                      assertEquals(sent.getFirst().partition(), sent.getLast().partition());
                      for (RecordMetadata published : sent) {
                        var received = next(consumer, context);
                        assertEquals(event, received.key());
                        assertEquals(published.offset(), received.offset());
                        persist(received.key(), () -> {});
                        commit(consumer, received, context);
                      }
                    }))
        .build()
        .assertVerified(OPTIONS, budget -> assertState(budget, event, 1));
  }

  /** Database and broker state match the expected boundary for each injected failure. */
  @Test
  void deliveryMatrixChecksDatabaseAndOffsetsAtBothCommitBoundaries() {
    var suite =
        new ScenarioSuite(
            deliveryScenario("definition", "definition", "definition"),
            budget -> {
              String topic = topic();
              String event = UUID.randomUUID().toString();
              String group = group();
              return new ScenarioSuite.Fixture(
                  deliveryScenario(topic, group, event),
                  List.of(
                      new NamedInvariant("rolled back", left -> assertState(left, event, 0)),
                      new NamedInvariant("persisted", left -> assertState(left, event, 1)),
                      new NamedInvariant(
                          "unacknowledged", left -> assertAcknowledged(topic, group, left, false)),
                      new NamedInvariant(
                          "acknowledged", left -> assertAcknowledged(topic, group, left, true))),
                  () -> {});
            });
    var cases =
        List.of(
            new ScenarioSuite.Case("baseline", null, null, List.of("persisted", "acknowledged")),
            new ScenarioSuite.Case(
                "before database commit",
                BEFORE_DATABASE_COMMIT,
                IllegalStateException::new,
                List.of("rolled back", "unacknowledged")),
            new ScenarioSuite.Case(
                "before offset commit",
                BEFORE_OFFSET_COMMIT,
                IllegalStateException::new,
                List.of("persisted", "unacknowledged")),
            new ScenarioSuite.Case(
                "after offset commit",
                AFTER_OFFSET_COMMIT,
                IllegalStateException::new,
                List.of("persisted", "acknowledged")));
    var report =
        suite.matrix(cases, new ScenarioSuite.Limits(OPTIONS, Duration.ofSeconds(90), 4, 4, false));
    report.assertVerified();
    assertEquals(4, report.passed());
  }

  /** Binds consumer work to checkpoints around database and broker acknowledgements. */
  private static Scenario deliveryScenario(String topic, String group, String event) {
    return Scenario.named("transaction and offset boundaries")
        .participant(
            BEFORE_DATABASE_COMMIT.participant(),
            context ->
                withClients(
                    topic,
                    group,
                    "snappy",
                    (consumer, producer) -> {
                      send(producer, topic, event, context);
                      send(producer, topic, event, context);
                      var received = next(consumer, context);
                      assertEquals(event, received.key());
                      persist(
                          received.key(), () -> context.checkpoint(BEFORE_DATABASE_COMMIT.name()));
                      context.checkpoint(BEFORE_OFFSET_COMMIT.name());
                      commit(consumer, received, context);
                      var duplicate = next(consumer, context);
                      assertEquals(received.key(), duplicate.key());
                      assertEquals(received.partition(), duplicate.partition());
                      assertEquals(received.offset() + 1, duplicate.offset());
                      persist(duplicate.key(), () -> {});
                      commit(consumer, duplicate, context);
                      context.checkpoint(AFTER_OFFSET_COMMIT.name());
                    }))
        .releaseInOrder(BEFORE_DATABASE_COMMIT, BEFORE_OFFSET_COMMIT, AFTER_OFFSET_COMMIT)
        .build();
  }

  /** Reads the persisted offset for the group to verify broker acknowledgement. */
  private static void assertAcknowledged(
      String topic, String group, Budget budget, boolean expected) throws Exception {
    var consumer = consumer(group);
    try (AutoCloseable closeConsumer = () -> consumer.close(CloseOptions.timeout(CLIENT_CLOSE))) {
      var partition = new TopicPartition(topic, 0);
      var committed = consumer.committed(Set.of(partition), budget.remaining()).get(partition);
      if (expected) {
        assertNotNull(committed);
        assertEquals(2, committed.offset());
      } else {
        assertNull(committed);
      }
    }
  }

  /** A failure after send leaves a pending entry whose retry must have one payment effect. */
  @Test
  void outboxRetryPublishesAgainAndAppliesOnePaymentEffect() throws Exception {
    String topic = topic();
    String group = group();
    String payment = UUID.randomUUID().toString();
    var first = new AtomicReference<RecordMetadata>();
    var checkpoint = new Scenario.Checkpoint("outbox relay", "published before acknowledgement");
    var fault = new IllegalStateException("relay interrupted");
    savePayment(payment);
    var interrupted =
        Scenario.named("publish committed outbox entry")
            .participant(
                checkpoint.participant(),
                context -> {
                  var producer = producer("none");
                  try (AutoCloseable closeProducer = () -> producer.close(CLIENT_CLOSE)) {
                    first.set(publishPending(producer, topic, payment, context));
                    context.checkpoint(checkpoint.name());
                    acknowledgeOutbox(payment);
                  }
                })
            .releaseInOrder(checkpoint)
            .atRelease(
                checkpoint,
                budget -> {
                  throw fault;
                })
            .build()
            .run(OPTIONS, budget -> fail("Verification must not run"));
    assertEquals(Outcome.PARTICIPANT_FAILURE, interrupted.outcome());
    assertSame(fault, interrupted.cause());
    assertTrue(interrupted.cleanupComplete());
    assertOutbox(() -> Duration.ofSeconds(5), payment, 1);
    assertState(() -> Duration.ofSeconds(5), payment, 0);

    Scenario.named("retry committed outbox entry")
        .participant(
            "relay and downstream consumer",
            context ->
                withClients(
                    topic,
                    group,
                    "none",
                    (consumer, producer) -> {
                      var retry = publishPending(producer, topic, payment, context);
                      acknowledgeOutbox(payment);
                      assertEquals(first.get().partition(), retry.partition());
                      assertNotEquals(first.get().offset(), retry.offset());
                      for (var published : List.of(first.get(), retry)) {
                        var received = next(consumer, context);
                        assertEquals(payment, received.key());
                        assertEquals(published.partition(), received.partition());
                        assertEquals(published.offset(), received.offset());
                        persist(received.key(), () -> {});
                        commit(consumer, received, context);
                      }
                    }))
        .build()
        .assertVerified(
            OPTIONS,
            NamedInvariant.all(
                List.of(
                    new NamedInvariant(
                        "outbox acknowledged", left -> assertOutbox(left, payment, 0)),
                    new NamedInvariant(
                        "one payment effect", left -> assertState(left, payment, 1)))));
  }

  /** Persists the payment and its pending outbox record in the same transaction. */
  private static void savePayment(String payment) throws SQLException {
    try (var connection = dataSource.getConnection();
        var order = connection.prepareStatement("INSERT INTO payments VALUES (?)");
        var outbox = connection.prepareStatement("INSERT INTO pending_events VALUES (?)")) {
      connection.setAutoCommit(false);
      try {
        order.setString(1, payment);
        order.executeUpdate();
        outbox.setString(1, payment);
        outbox.executeUpdate();
        connection.commit();
      } catch (SQLException failure) {
        try {
          connection.rollback();
        } catch (SQLException rollbackFailure) {
          failure.addSuppressed(rollbackFailure);
        }
        throw failure;
      }
    }
  }

  /** Publishes a pending outbox event and waits for broker acknowledgement within budget. */
  private static RecordMetadata publishPending(
      KafkaProducer<String, String> producer, String topic, String payment, Budget budget)
      throws Exception {
    String event =
        assertions.queryOne(
            budget,
            "SELECT event_id FROM pending_events WHERE event_id=?",
            List.of(payment),
            row -> row.getString(1));
    return producer
        .send(new ProducerRecord<>(topic, event, "effect"))
        .get(budget.remaining().toNanos(), TimeUnit.NANOSECONDS);
  }

  /** Marks the persisted outbox row as sent after the broker has accepted the event. */
  private static void acknowledgeOutbox(String payment) throws SQLException {
    try (var connection = dataSource.getConnection();
        var statement =
            connection.prepareStatement("DELETE FROM pending_events WHERE event_id=?")) {
      statement.setString(1, payment);
      assertEquals(1, statement.executeUpdate());
    }
  }

  /** Verifies durable payment and outbox state, including the expected pending row count. */
  private static void assertOutbox(Budget budget, String payment, int pending) throws Exception {
    assertEquals(
        1,
        assertions.count(
            budget, "SELECT count(*) FROM payments WHERE event_id=?", List.of(payment)));
    assertEquals(
        pending,
        assertions.count(
            budget, "SELECT count(*) FROM pending_events WHERE event_id=?", List.of(payment)));
  }

  /** A restarted consumer receives the same broker record without a second effect. */
  @Test
  void brokerRedeliversTheUncommittedRecordAfterConsumerRestart() throws Exception {
    verifyRedelivery(true, Outcome.VERIFIED, 1);
  }

  /** A consumer without an idempotency guard applies the same broker record twice. */
  @Test
  void redeliveryDuplicatesTheBusinessEffectWithoutIdempotency() throws Exception {
    verifyRedelivery(false, Outcome.INVARIANT_VIOLATION, 2);
  }

  /** Restarts a consumer after commit failure and verifies record identity and durable effects. */
  private static void verifyRedelivery(boolean idempotent, Outcome expected, long effects)
      throws Exception {
    String topic = topic();
    String event = UUID.randomUUID().toString();
    String group = group();
    var original = new AtomicReference<ConsumerRecord<String, String>>();
    var checkpoint = new Scenario.Checkpoint("first consumer", "database committed");
    var fault = new IllegalStateException("after database commit");
    var failure =
        Scenario.named("committed effect without offset acknowledgement")
            .participant(
                "first consumer",
                context ->
                    withClients(
                        topic,
                        group,
                        "none",
                        (consumer, producer) -> {
                          send(producer, topic, "offset anchor", context);
                          send(producer, topic, event, context);
                          var anchor = next(consumer, context);
                          assertEquals("offset anchor", anchor.key());
                          commit(consumer, anchor, context);
                          var target = next(consumer, context);
                          assertEquals(event, target.key());
                          assertCommittedOffset(consumer, target, context);
                          original.set(target);
                          persist(target.key(), () -> {}, idempotent);
                          context.checkpoint("database committed");
                          commit(consumer, target, context);
                        }))
            .releaseInOrder(checkpoint)
            .atRelease(
                checkpoint,
                budget -> {
                  throw fault;
                })
            .build()
            .run(OPTIONS, budget -> fail("Verification must not run"));
    assertEquals(Outcome.PARTICIPANT_FAILURE, failure.outcome());
    assertSame(fault, failure.cause());
    assertTrue(failure.cleanupComplete());
    assertState(() -> Duration.ofSeconds(5), event, 1);

    var resumed =
        Scenario.named("restart the same consumer group")
            .participant(
                "replacement consumer",
                context -> {
                  var consumer = consumer(group);
                  try (AutoCloseable closeConsumer =
                      () -> consumer.close(CloseOptions.timeout(CLIENT_CLOSE))) {
                    consumer.subscribe(List.of(topic));
                    var target = original.get();
                    assertCommittedOffset(consumer, target, context);
                    var redelivery = next(consumer, context);
                    assertEquals(target.topic(), redelivery.topic());
                    assertEquals(target.partition(), redelivery.partition());
                    assertEquals(target.offset(), redelivery.offset());
                    assertEquals(target.key(), redelivery.key());
                    persist(redelivery.key(), () -> {}, idempotent);
                    commit(consumer, redelivery, context);
                  }
                })
            .build()
            .run(OPTIONS, budget -> assertState(budget, event, 1));
    assertEquals(expected, resumed.outcome(), () -> String.valueOf(resumed.cause()));
    assertTrue(resumed.cleanupComplete());
    assertEquals(effects, effectCount(() -> Duration.ofSeconds(5), event));
  }

  /** Creates a dedicated single-partition topic so one trial owns its offset sequence. */
  private static String topic() throws Exception {
    String name = "interleavekit-" + UUID.randomUUID();
    Admin admin = Admin.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()));
    try {
      admin.createTopics(List.of(new NewTopic(name, 1, (short) 1))).all().get(10, TimeUnit.SECONDS);
    } finally {
      admin.close(CLIENT_CLOSE);
    }
    return name;
  }

  /** Chooses a fresh group identity to isolate committed offsets between trials. */
  private static String group() {
    return "test-" + UUID.randomUUID();
  }

  /** Opens a caller-owned producer with fixture timeouts and the selected compression. */
  private static KafkaProducer<String, String> producer(String compression) {
    return new KafkaProducer<>(
        Map.of(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
            ProducerConfig.COMPRESSION_TYPE_CONFIG, compression,
            ProducerConfig.MAX_BLOCK_MS_CONFIG, 7000,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10000),
        new StringSerializer(),
        new StringSerializer());
  }

  /** Opens a thread-confined group consumer with automatic offset commits disabled. */
  private static KafkaConsumer<String, String> consumer(String group) {
    return new KafkaConsumer<>(
        Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
            kafka.getBootstrapServers(),
            ConsumerConfig.GROUP_ID_CONFIG,
            group,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
            "earliest",
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG,
            1,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
            false),
        new StringDeserializer(),
        new StringDeserializer());
  }

  /** Publishes one fixture event and bounds the wait for its acknowledgement. */
  private static void send(
      KafkaProducer<String, String> producer, String topic, String event, Budget budget)
      throws Exception {
    producer
        .send(new ProducerRecord<>(topic, event, "effect"))
        .get(budget.remaining().toNanos(), TimeUnit.NANOSECONDS);
  }

  /** Reads the next record for a fixture configured to fetch one record per poll. */
  private static ConsumerRecord<String, String> next(
      KafkaConsumer<String, String> consumer, Budget budget) throws Exception {
    return KafkaOperations.awaitRecords(consumer, budget).iterator().next();
  }

  /** Commits the offset immediately following the record the fixture just processed. */
  private static void commit(
      KafkaConsumer<String, String> consumer, ConsumerRecord<?, ?> received, Budget budget)
      throws Exception {
    KafkaOperations.commit(
        consumer,
        Map.of(partition(received), new OffsetAndMetadata(received.offset() + 1)),
        budget);
  }

  /** Verifies that the broker stored the next offset for the target record's partition. */
  private static void assertCommittedOffset(
      KafkaConsumer<String, String> consumer, ConsumerRecord<?, ?> target, Budget budget) {
    TopicPartition partition = partition(target);
    assertEquals(
        target.offset(),
        consumer.committed(Set.of(partition), budget.remaining()).get(partition).offset());
  }

  /** Identifies the acknowledgement scope for a record without including its offset. */
  private static TopicPartition partition(ConsumerRecord<?, ?> received) {
    return new TopicPartition(received.topic(), received.partition());
  }

  /** Runs an operation with fixture-owned clients and closes them on the creating thread. */
  private static void withClients(
      String topic, String group, String compression, ClientOperation<?> operation)
      throws Exception {
    var producer = producer(compression);
    try (AutoCloseable closeProducer = () -> producer.close(CLIENT_CLOSE)) {
      var consumer = consumer(group);
      try (AutoCloseable closeConsumer = () -> consumer.close(CloseOptions.timeout(CLIENT_CLOSE))) {
        consumer.subscribe(List.of(topic));
        operation.run(consumer, producer);
      }
    }
  }

  /**
   * Test callback borrowing clients from a fixture-managed scope.
   *
   * @param <E> checked failure the callback can propagate
   */
  @FunctionalInterface
  private interface ClientOperation<E extends Exception> {
    /** Uses the supplied consumer and producer before the fixture closes them. */
    void run(KafkaConsumer<String, String> consumer, KafkaProducer<String, String> producer)
        throws E;
  }

  /** Applies the event with the default idempotency guard enabled. */
  private static <E extends Exception> void persist(String event, BeforeCommit<E> beforeCommit)
      throws SQLException, E {
    persist(event, beforeCommit, true);
  }

  /** Writes the effect and optional idempotency guard atomically with a pre-commit hook. */
  private static <E extends Exception> void persist(
      String event, BeforeCommit<E> beforeCommit, boolean idempotent) throws SQLException, E {
    try (var connection = dataSource.getConnection();
        var transaction = new TestTransaction(connection, true);
        var marker =
            connection.prepareStatement(
                "INSERT INTO processed_events VALUES (?) ON CONFLICT DO NOTHING");
        var effect = connection.prepareStatement("INSERT INTO effects VALUES (?, 1)")) {
      marker.setString(1, event);
      if (marker.executeUpdate() == 1 || !idempotent) {
        effect.setString(1, event);
        effect.executeUpdate();
      }
      beforeCommit.run();
      transaction.commit();
    }
  }

  /** Verifies the durable effect count for an event after its application transaction ends. */
  private static void assertState(Budget budget, String event, long expected) throws Exception {
    assertEquals(
        expected,
        assertions.count(
            budget, "SELECT count(*) FROM processed_events WHERE event_id=?", List.of(event)));
    assertEquals(expected, effectCount(budget, event));
  }

  /** Counts durable payment effects associated with the logical event identity. */
  private static long effectCount(Budget budget, String event) throws Exception {
    return assertions.count(
        budget, "SELECT count(*) FROM effects WHERE event_id=?", List.of(event));
  }

  /**
   * Hook invoked while the payment transaction can still roll back.
   *
   * @param <E> checked failure the hook can propagate
   */
  @FunctionalInterface
  private interface BeforeCommit<E extends Exception> {
    /** Reaches the test boundary and may propagate the injected failure. */
    void run() throws E;
  }
}
