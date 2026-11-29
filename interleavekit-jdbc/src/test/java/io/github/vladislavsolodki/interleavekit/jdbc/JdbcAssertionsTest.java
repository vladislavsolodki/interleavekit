package io.github.vladislavsolodki.interleavekit.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Exercises JDBC resource ownership and failure reporting with controllable test doubles. */
class JdbcAssertionsTest {
  /** Invalid SQL and a spent budget are rejected before any connection is acquired. */
  @Test
  void expiredBudgetPreventsAcquisitionAndBlankQueriesAreRejected() {
    var acquired = new AtomicBoolean();
    var jdbc =
        new JdbcAssertions(
            proxy(
                DataSource.class,
                (instance, method, args) -> {
                  acquired.set(true);
                  throw new AssertionError("Unexpected acquisition");
                }));
    assertThrows(
        TimeoutException.class, () -> jdbc.count(() -> Duration.ZERO, "SELECT 1", List.of()));
    assertThrows(
        IllegalArgumentException.class, () -> jdbc.count(() -> Duration.ZERO, " ", List.of()));
    assertFalse(acquired.get());
  }

  /** A connection acquired after the deadline is closed without attempting the query. */
  @Test
  void closesAcquiredConnectionWhenItsAcquisitionExhaustsTheBudget() {
    var expired = new AtomicBoolean();
    var closed = new AtomicBoolean();
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) -> {
              assertEquals("close", method.getName());
              closed.set(true);
              return null;
            });
    var jdbc =
        new JdbcAssertions(
            proxy(
                DataSource.class,
                (instance, method, args) -> {
                  expired.set(true);
                  return connection;
                }));
    assertThrows(
        TimeoutException.class,
        () ->
            jdbc.count(
                () -> expired.get() ? Duration.ZERO : Duration.ofSeconds(2),
                "SELECT 1",
                List.of()));
    assertTrue(closed.get());
  }

  /** Drivers without query timeouts can still map a row and release all borrowed resources. */
  @Test
  void toleratesAnUnsupportedQueryTimeoutAndClosesAllResources() throws Exception {
    var closes = new AtomicInteger();
    var cursor = new AtomicInteger();
    ResultSet rows =
        proxy(
            ResultSet.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "next" -> cursor.getAndIncrement() == 0;
                  case "getLong" -> 7L;
                  case "close" -> {
                    closes.incrementAndGet();
                    yield null;
                  }
                  default -> throw new AssertionError(method);
                });
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "setQueryTimeout" -> {
                    assertEquals(1, args[0]);
                    throw new SQLFeatureNotSupportedException();
                  }
                  case "executeQuery" -> rows;
                  case "close" -> {
                    closes.incrementAndGet();
                    yield null;
                  }
                  default -> throw new AssertionError(method);
                });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "prepareStatement" -> statement;
                  case "close" -> {
                    closes.incrementAndGet();
                    yield null;
                  }
                  default -> throw new AssertionError(method);
                });
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));
    long count =
        jdbc.queryOne(() -> Duration.ofMillis(500), "SELECT 7", List.of(), row -> row.getLong(1));
    assertEquals(7L, count);
    assertEquals(3, closes.get());

    cursor.set(0);
    closes.set(0);
    assertThrows(
        TimeoutException.class,
        () ->
            jdbc.queryOne(
                () -> closes.get() == 3 ? Duration.ZERO : Duration.ofMillis(500),
                "SELECT 7",
                List.of(),
                row -> row.getLong(1)));
    assertEquals(3, closes.get());
  }

  /** A second failure during closure preserves the first driver failure for opt-in diagnosis. */
  @Test
  void retainsOriginalDriverFailureWhenStatementCleanupAlsoFails() {
    var driverError = new SQLException("application value");
    var closeError = new SQLException("close detail");
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) -> {
              if (method.getName().equals("close")) {
                throw closeError;
              }
              throw driverError;
            });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) -> method.getName().equals("close") ? null : statement);
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));
    var failure =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () -> jdbc.count(() -> Duration.ofSeconds(2), "SELECT ?", List.of(7)));
    assertEquals("JDBC verification failed", failure.getMessage());
    assertSame(driverError, failure.driverFailure());
    assertSame(closeError, failure.driverFailure().getSuppressed()[0]);
  }

  /** A close failure outside JDBC's checked exception contract keeps its original identity. */
  @Test
  void retainsUncheckedCleanupFailureAlongsideCardinalityFailure() {
    var closeFailure = new IllegalStateException("statement close failed");
    ResultSet rows =
        proxy(
            ResultSet.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "next" -> false;
                  case "close" -> null;
                  default -> throw new AssertionError(method);
                });
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "setQueryTimeout" -> null;
                  case "executeQuery" -> rows;
                  case "close" -> throw closeFailure;
                  default -> throw new AssertionError(method);
                });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) -> method.getName().equals("close") ? null : statement);
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));
    var failure =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () -> jdbc.count(() -> Duration.ofSeconds(2), "SELECT 7", List.of()));
    assertEquals("Expected one row but query returned none", failure.getMessage());
    assertEquals(1, failure.getSuppressed().length);
    assertSame(closeFailure, failure.getSuppressed()[0]);
  }

  /** Budgets beyond the JDBC timeout range are capped before reaching the driver. */
  @Test
  void capsLargeQueryTimeoutAtIntegerMaximum() {
    var budget = Duration.ofSeconds((long) Integer.MAX_VALUE + 1).plusNanos(1);
    var driverFailure = new SQLException("stop after checking the timeout");
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "setQueryTimeout" -> {
                    assertEquals(Integer.MAX_VALUE, args[0]);
                    throw driverFailure;
                  }
                  case "close" -> null;
                  default -> throw new AssertionError(method);
                });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) -> method.getName().equals("close") ? null : statement);
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));
    var failure =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () -> jdbc.count(() -> budget, "SELECT 7", List.of()));
    assertSame(driverFailure, failure.driverFailure());
  }

  /** Suppressed JDBC cleanup failures cannot disclose raw SQL in ordinary failure output. */
  @Test
  void redactsCleanupDriverErrorsOnCardinalityAndTimeoutFailures() {
    var rawError = new SQLException("synthetic value in driver cleanup");
    var executed = new AtomicBoolean();
    ResultSet rows =
        proxy(
            ResultSet.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "next" -> false;
                  case "close" -> throw rawError;
                  default -> throw new AssertionError(method);
                });
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "executeQuery" -> {
                    executed.set(true);
                    yield rows;
                  }
                  case "setQueryTimeout", "close" -> null;
                  default -> throw new AssertionError(method);
                });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) -> method.getName().equals("close") ? null : statement);
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));
    var missingRow =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () -> jdbc.count(() -> Duration.ofSeconds(2), "SELECT 1", List.of()));
    assertEquals("Expected one row but query returned none", missingRow.getMessage());

    executed.set(false);
    var timeout =
        assertThrows(
            TimeoutException.class,
            () ->
                jdbc.count(
                    () -> executed.get() ? Duration.ZERO : Duration.ofSeconds(2),
                    "SELECT 1",
                    List.of()));
    for (Throwable failure : List.of(missingRow, timeout)) {
      var cleanup =
          assertInstanceOf(JdbcAssertions.VerificationException.class, failure.getSuppressed()[0]);
      assertEquals("JDBC resource cleanup failed", cleanup.getMessage());
      assertSame(rawError, cleanup.driverFailure());
    }
  }

  /** Unchecked mapper failures keep their identity without exposing any JDBC close details. */
  @Test
  void redactsJdbcCleanupWhenMapperThrowsUnchecked() {
    var rowClose = new SQLException("synthetic result-set cleanup detail");
    var statementClose = new SQLException("synthetic statement cleanup detail");
    var connectionClose = new SQLException("synthetic connection cleanup detail");
    ResultSet rows =
        proxy(
            ResultSet.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "next" -> true;
                  case "close" -> throw rowClose;
                  default -> throw new AssertionError(method);
                });
    PreparedStatement statement =
        proxy(
            PreparedStatement.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "executeQuery" -> rows;
                  case "setQueryTimeout" -> null;
                  case "close" -> throw statementClose;
                  default -> throw new AssertionError(method);
                });
    Connection connection =
        proxy(
            Connection.class,
            (instance, method, args) ->
                switch (method.getName()) {
                  case "prepareStatement" -> statement;
                  case "close" -> throw connectionClose;
                  default -> throw new AssertionError(method);
                });
    var jdbc = new JdbcAssertions(proxy(DataSource.class, (instance, method, args) -> connection));

    var driverFailures = List.of(rowClose, statementClose, connectionClose);
    var runtimeFailure = new IllegalStateException("mapper failed");
    var errorFailure = new AssertionError("mapper failed");
    assertMapperCleanup(
        jdbc,
        row -> {
          throw runtimeFailure;
        },
        runtimeFailure,
        driverFailures);
    assertMapperCleanup(
        jdbc,
        row -> {
          throw errorFailure;
        },
        errorFailure,
        driverFailures);

    var driverFailure = new SQLException("synthetic mapper diagnostic");
    var failure =
        assertThrows(
            JdbcAssertions.VerificationException.class,
            () ->
                jdbc.queryOne(
                    () -> Duration.ofSeconds(2),
                    "SELECT 1",
                    List.of(),
                    row -> {
                      throw driverFailure;
                    }));
    assertSame(driverFailure, failure.driverFailure());
    assertEquals(driverFailures, List.of(driverFailure.getSuppressed()));
  }

  /**
   * Checks the original mapper failure and the order of the sanitized close failures.
   *
   * @param jdbc adapter with failing close operations
   * @param mapper callback that fails after receiving the row
   * @param expected original unchecked mapper failure
   * @param driverFailures raw SQL failures ordered by resource closure
   */
  private static void assertMapperCleanup(
      JdbcAssertions jdbc,
      JdbcAssertions.RowMapper<Object> mapper,
      Throwable expected,
      List<SQLException> driverFailures) {
    var failure =
        assertThrows(
            expected.getClass(),
            () -> jdbc.queryOne(() -> Duration.ofSeconds(2), "SELECT 1", List.of(), mapper));
    assertSame(expected, failure);
    assertEquals(driverFailures.size(), failure.getSuppressed().length);
    for (int index = 0; index < driverFailures.size(); index++) {
      var cleanup =
          assertInstanceOf(
              JdbcAssertions.VerificationException.class, failure.getSuppressed()[index]);
      assertEquals("JDBC resource cleanup failed", cleanup.getMessage());
      assertSame(driverFailures.get(index), cleanup.driverFailure());
    }
  }

  /** Creates a typed JDBC test double whose behavior is supplied by the case. */
  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
  }
}
