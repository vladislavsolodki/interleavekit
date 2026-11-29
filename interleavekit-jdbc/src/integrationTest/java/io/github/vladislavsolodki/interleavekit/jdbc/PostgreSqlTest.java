package io.github.vladislavsolodki.interleavekit.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vladislavsolodki.interleavekit.core.NamedInvariant;
import io.github.vladislavsolodki.interleavekit.core.RunOptions;
import io.github.vladislavsolodki.interleavekit.core.Scenario;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import io.github.vladislavsolodki.interleavekit.core.ScenarioAssertionError;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome;
import io.github.vladislavsolodki.interleavekit.core.ScenarioSuite;
import io.github.vladislavsolodki.interleavekit.testing.IntegrationContainers;
import io.github.vladislavsolodki.interleavekit.testing.TestTransaction;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Verifies transaction and JDBC result contracts against a real PostgreSQL 19 server. */
class PostgreSqlTest {
  private static final RunOptions OPTIONS = RunOptions.withTimeout(Duration.ofSeconds(8));
  private static Network network;
  private static PostgreSQLContainer postgres;
  private static DataSource dataSource;
  private static JdbcAssertions assertions;

  /** Starts the isolated database and initializes the integration schema. */
  @BeforeAll
  static void start() throws SQLException {
    network = IntegrationContainers.network();
    postgres = IntegrationContainers.postgres().withNetwork(network);
    postgres.start();
    IntegrationContainers.assertNetwork(postgres, network);
    dataSource = IntegrationContainers.dataSource(postgres);
    assertions = new JdbcAssertions(dataSource);
    execute("CREATE TABLE transfer_entries (transfer_id uuid NOT NULL, amount integer NOT NULL)");
  }

  /** Releases the database and network after this class finishes using them. */
  @AfterAll
  static void stop() {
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

  /** A persistent constraint prevents duplicates even when both callers see an absent tenant. */
  @Test
  void concurrentTenantCreationRequiresPersistentUniqueness() throws Exception {
    execute("CREATE TABLE tenants (tenant_key text NOT NULL)");
    Scenario.Operation<Exception> insert =
        context -> {
          try (var connection = dataSource.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
              try (var find =
                  connection.prepareStatement("SELECT 1 FROM tenants WHERE tenant_key=?")) {
                find.setString(1, "tenant-key");
                try (var rows = find.executeQuery()) {
                  assertFalse(rows.next());
                }
              }
              context.checkpoint("read");
              context.checkpoint("insert");
              try (var statement =
                  connection.prepareStatement(
                      "INSERT INTO tenants VALUES (?) ON CONFLICT DO NOTHING")) {
                statement.setString(1, "tenant-key");
                statement.executeUpdate();
              }
              connection.commit();
            } catch (Exception | Error failure) {
              try {
                connection.rollback();
              } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
              }
              throw failure;
            }
          }
        };
    Scenario createTenant =
        Scenario.named("create the same tenant concurrently")
            .participant("first", insert)
            .participant("second", insert)
            .releaseInOrder(
                new Checkpoint("first", "read"),
                new Checkpoint("second", "read"),
                new Checkpoint("first", "insert"),
                new Checkpoint("second", "insert"))
            .build();
    Scenario.Verification<Exception> uniqueTenant = budget -> assertEquals(1L, tenantCount(budget));
    var duplicate =
        assertThrows(
            ScenarioAssertionError.class, () -> createTenant.assertVerified(OPTIONS, uniqueTenant));
    assertEquals(Outcome.INVARIANT_VIOLATION, duplicate.result().outcome());
    assertTrue(duplicate.result().cleanupComplete());
    assertEquals(2L, tenantCount(OPTIONS::timeout));

    execute("TRUNCATE tenants");
    execute("ALTER TABLE tenants ADD PRIMARY KEY (tenant_key)");
    createTenant.assertVerified(OPTIONS, uniqueTenant);
  }

  /** Counts tenants using a separate connection to observe committed rows. */
  private static long tenantCount(Budget budget) throws Exception {
    return assertions.count(
        budget, "SELECT count(*) FROM tenants WHERE tenant_key=?", List.of("tenant-key"));
  }

  /** Failure after debit must leave no debit when both writes share a transaction. */
  @Test
  void interruptedTransferMustLeaveNoPartialWrite() throws Exception {
    var defective = new TransferRun();
    var failure =
        assertThrows(ScenarioAssertionError.class, () -> defective.verifyWithInterleaveKit(false));
    assertEquals(Outcome.INVARIANT_VIOLATION, failure.result().outcome());
    assertTrue(failure.result().cleanupComplete());
    assertEquals(4, failure.result().releasedCheckpoints());
    assertEquals(1L, defective.failedEntries(OPTIONS::timeout));
    new TransferRun().verifyWithInterleaveKit(true);
  }

  /** The conventional harness checks the same partial-write regression on shared fixtures. */
  @Test
  void conventionalJUnitDetectsTheSamePartialWrite() throws Exception {
    var defective = new TransferRun();
    var failure = assertThrows(AssertionError.class, () -> defective.verifyWithJUnit(false));
    assertTrue(failure.getMessage().startsWith("failed transfer"));
    assertEquals(1L, defective.failedEntries(OPTIONS::timeout));
    new TransferRun().verifyWithJUnit(true);
  }

  /** The matrix expects rollback before commit and durable balances after commit. */
  @Test
  void transferMatrixDistinguishesRollbackFromDurableCommit() {
    var debited = new Checkpoint("transfer", "debited");
    var committed = new Checkpoint("transfer", "committed");
    var suite =
        new ScenarioSuite(
            transferScenario(UUID.randomUUID(), debited, committed),
            budget -> {
              UUID id = UUID.randomUUID();
              return new ScenarioSuite.Fixture(
                  transferScenario(id, debited, committed),
                  List.of(
                      new NamedInvariant(
                          "balanced transfer", left -> TransferRun.assertBalanced(left, id)),
                      new NamedInvariant(
                          "no partial debit",
                          left -> assertEquals(0L, TransferRun.transferEntries(left, id)))),
                  () -> {});
            });
    var cases =
        List.of(
            new ScenarioSuite.Case("baseline", null, null, List.of("balanced transfer")),
            new ScenarioSuite.Case(
                "after debit", debited, IllegalStateException::new, List.of("no partial debit")),
            new ScenarioSuite.Case(
                "after commit",
                committed,
                IllegalStateException::new,
                List.of("balanced transfer")));
    var report =
        suite.matrix(cases, new ScenarioSuite.Limits(OPTIONS, Duration.ofSeconds(25), 3, 3, false));
    report.assertVerified();
    assertEquals(3, report.passed());
  }

  /** Binds one transfer to the boundaries after debit and after commit. */
  private static Scenario transferScenario(UUID id, Checkpoint debited, Checkpoint committed) {
    return Scenario.named("transfer transaction boundaries")
        .participant(
            debited.participant(),
            context -> {
              transfer(id, true, () -> context.checkpoint(debited.name()));
              context.checkpoint(committed.name());
            })
        .releaseInOrder(debited, committed)
        .build();
  }

  /** Holds independent transfer identities and the injected exception for either test harness. */
  private static final class TransferRun {
    private final UUID failed = UUID.randomUUID();
    private final UUID successful = UUID.randomUUID();
    private final IllegalStateException fault =
        new IllegalStateException("credit service unavailable");

    /** Coordinates the failed and successful transfers through scenario checkpoints. */
    private void verifyWithInterleaveKit(boolean atomic) {
      var abort = new Checkpoint("failing transfer", "abort");
      Scenario.named("roll back a failed transfer while another commits")
          .participant(
              "failing transfer",
              context ->
                  expectFault(
                      atomic,
                      () -> {
                        context.checkpoint("debited");
                        context.checkpoint("abort");
                      }))
          .participant(
              "successful transfer",
              context -> {
                context.checkpoint("start");
                transfer(successful, true, () -> {});
                context.checkpoint("committed");
              })
          .releaseInOrder(
              new Checkpoint("failing transfer", "debited"),
              new Checkpoint("successful transfer", "start"),
              new Checkpoint("successful transfer", "committed"),
              abort)
          .atRelease(
              abort,
              budget -> {
                throw fault;
              })
          .build()
          .assertVerified(OPTIONS, this::assertState);
    }

    /** Coordinates the same transfers with bounded latches, futures, and executor shutdown. */
    private void verifyWithJUnit(boolean atomic) throws Exception {
      var debited = new CountDownLatch(1);
      var committed = new CountDownLatch(1);
      long deadline = System.nanoTime() + OPTIONS.timeout().toNanos();
      Budget budget = () -> Duration.ofNanos(Math.max(0L, deadline - System.nanoTime()));
      var workers = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
      try (AutoCloseable stop =
          () -> {
            workers.shutdownNow();
            assertTrue(
                workers.awaitTermination(OPTIONS.cleanupTimeout().toNanos(), TimeUnit.NANOSECONDS));
          }) {
        var completions = new ExecutorCompletionService<Void>(workers);
        completions.submit(() -> {
          expectFault(
              atomic,
              () -> {
                debited.countDown();
                assertTrue(committed.await(budget.remaining().toNanos(), TimeUnit.NANOSECONDS));
                throw fault;
              });
          return null;
        });
        completions.submit(() -> {
          assertTrue(debited.await(budget.remaining().toNanos(), TimeUnit.NANOSECONDS));
          transfer(successful, true, () -> {});
          committed.countDown();
          return null;
        });
        for (int completed = 0; completed < 2; completed++) {
          var worker = completions.poll(budget.remaining().toNanos(), TimeUnit.NANOSECONDS);
          assertNotNull(worker, "a transfer exceeded its deadline");
          worker.get();
        }
      }
      assertState(budget);
    }

    /** Runs a transfer that must propagate the fixture's exact injected exception. */
    private void expectFault(boolean atomic, Boundary<?> afterDebit) {
      assertSame(
          fault,
          assertThrows(IllegalStateException.class, () -> transfer(failed, atomic, afterDebit)));
    }

    /** Checks the failed transfer left no entries and the successful one balanced. */
    private void assertState(Budget budget) throws TimeoutException {
      assertBalanced(budget, successful);
      assertEquals(0L, failedEntries(budget), "failed transfer left a partial write");
    }

    /** Verifies the durable debit and credit for a transfer from an independent connection. */
    private static void assertBalanced(Budget budget, UUID id) throws TimeoutException {
      assertEquals(2L, transferEntries(budget, id));
      assertEquals(
          0L,
          assertions.count(
              budget, "SELECT sum(amount) FROM transfer_entries WHERE transfer_id=?", List.of(id)));
    }

    /** Counts writes visible after the failed transfer's connection is closed. */
    private long failedEntries(Budget budget) throws TimeoutException {
      return transferEntries(budget, failed);
    }

    /** Counts the persisted ledger entries belonging to the selected transfer. */
    private static long transferEntries(Budget budget, UUID id) throws TimeoutException {
      return assertions.count(
          budget, "SELECT count(*) FROM transfer_entries WHERE transfer_id=?", List.of(id));
    }
  }

  /** Writes a debit and credit with a failure boundary and optional transaction. */
  private static <E extends Exception> void transfer(
      UUID id, boolean atomic, Boundary<E> afterDebit) throws SQLException, E {
    try (var connection = dataSource.getConnection();
        var transaction = new TestTransaction(connection, atomic);
        var entry = connection.prepareStatement("INSERT INTO transfer_entries VALUES (?, ?)")) {
      entry.setObject(1, id);
      entry.setInt(2, -100);
      entry.executeUpdate();
      afterDebit.reach();
      entry.setInt(2, 100);
      entry.executeUpdate();
      transaction.commit();
    }
  }

  /**
   * Harness-provided operation at the transfer's application boundary.
   *
   * @param <E> checked failure the harness can propagate
   */
  @FunctionalInterface
  private interface Boundary<E extends Exception> {
    /** Waits for the harness or propagates the injected failure into the transfer. */
    void reach() throws E;
  }

  /** A live query enforces exact cardinality without printing raw driver diagnostics. */
  @Test
  void validatesCardinalityAndKeepsSqlErrorsOutOfDefaultMessages() throws Exception {
    Scenario.Budget budget = () -> Duration.ofSeconds(2);
    assertEquals(
        0L,
        assertions.count(
            budget,
            "SELECT count(*) FROM (VALUES (1)) AS sample(n) WHERE n=?",
            Arrays.asList((Object) null)));
    assertThrows(
        JdbcAssertions.VerificationException.class,
        () -> assertions.queryOne(budget, "SELECT 1 WHERE false", List.of(), row -> row.getInt(1)));
    assertThrows(
        JdbcAssertions.VerificationException.class,
        () -> assertions.count(budget, "SELECT * FROM (VALUES (1), (2)) AS sample(n)", List.of()));
    assertThrows(
        JdbcAssertions.VerificationException.class,
        () -> assertions.count(budget, "SELECT NULL::bigint", List.of()));
    var failure =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () ->
                assertions.count(
                    budget, "SELECT CAST(? AS integer)", List.of("synthetic-invalid-value")));
    assertEquals("JDBC verification failed", failure.getMessage());
    assertTrue(failure.driverFailure().getMessage().contains("synthetic-invalid-value"));
  }

  /** A count must be a single cell that converts to a signed long without rounding. */
  @Test
  void rejectsFractionalOutOfRangeAndMultiColumnCounts() {
    Scenario.Budget budget = () -> Duration.ofSeconds(2);
    for (String sql :
        List.of("SELECT 1.9::numeric", "SELECT 9223372036854775808::numeric", "SELECT 1, 2")) {
      assertThrows(
          JdbcAssertions.VerificationException.class,
          () -> assertions.count(budget, sql, List.of()));
    }
  }

  /** The business row and its outbox event roll back or commit together at both boundaries. */
  @Test
  void outboxMatrixChecksAtomicStateAtBothCommitBoundaries() throws Exception {
    execute("CREATE TABLE orders (id uuid PRIMARY KEY)");
    execute("CREATE TABLE outbox (id uuid PRIMARY KEY)");
    var before = new Checkpoint("order", "before commit");
    var after = new Checkpoint("order", "after commit");
    ScenarioSuite suite =
        new ScenarioSuite(
            outboxScenario(UUID.randomUUID()),
            budget -> {
              UUID id = UUID.randomUUID();
              return new ScenarioSuite.Fixture(
                  outboxScenario(id),
                  List.of(
                      new NamedInvariant("both present", left -> verifyOutbox(id, left, 1)),
                      new NamedInvariant("both absent", left -> verifyOutbox(id, left, 0))),
                  () -> {});
            });
    var cases =
        List.of(
            new ScenarioSuite.Case("baseline", null, null, List.of("both present")),
            new ScenarioSuite.Case(
                "rollback", before, IllegalStateException::new, List.of("both absent")),
            new ScenarioSuite.Case(
                "retained for retry", after, IllegalStateException::new, List.of("both present")));
    var results =
        suite.matrix(cases, new ScenarioSuite.Limits(OPTIONS, Duration.ofSeconds(25), 3, 3, false));
    results.assertVerified();
    assertEquals(3, results.passed());
    assertTrue(results.fullyExecuted());
    assertTrue(results.retained().getLast().expectedFailureObserved());
  }

  /** Binds the business and outbox writes to a transaction with two injection boundaries. */
  private static Scenario outboxScenario(UUID id) {
    return Scenario.named("transactional outbox")
        .participant(
            "order",
            context -> {
              try (var connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try (var order = connection.prepareStatement("INSERT INTO orders VALUES (?)");
                    var outbox = connection.prepareStatement("INSERT INTO outbox VALUES (?)")) {
                  order.setObject(1, id);
                  order.executeUpdate();
                  outbox.setObject(1, id);
                  outbox.executeUpdate();
                  context.checkpoint("before commit");
                  connection.commit();
                } catch (Exception | Error failure) {
                  try {
                    connection.rollback();
                  } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                  }
                  throw failure;
                }
                context.checkpoint("after commit");
              }
            })
        .releaseInOrder(
            new Checkpoint("order", "before commit"), new Checkpoint("order", "after commit"))
        .build();
  }

  /** Checks the expected durable business and outbox row counts for the same identity. */
  private static void verifyOutbox(UUID id, Budget budget, long expected) throws Exception {
    assertEquals(
        expected, assertions.count(budget, "SELECT count(*) FROM orders WHERE id=?", List.of(id)));
    assertEquals(
        expected, assertions.count(budget, "SELECT count(*) FROM outbox WHERE id=?", List.of(id)));
  }

  /** Executes fixture setup SQL and releases the borrowed statement and connection. */
  private static void execute(String sql) throws SQLException {
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }
}
