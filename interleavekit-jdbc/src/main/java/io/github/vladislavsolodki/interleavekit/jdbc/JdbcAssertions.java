package io.github.vladislavsolodki.interleavekit.jdbc;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;

/**
 * Cardinality and value checks for state visible through a caller-owned {@link DataSource}.
 *
 * <p>Each query borrows and closes its own connection. The caller configures the data source,
 * transaction isolation, and connection and network timeouts. Verify durable state after the
 * application transaction commits or rolls back.
 */
public final class JdbcAssertions {
  private final DataSource dataSource;

  /**
   * Binds verification to the supplied source without taking ownership of it.
   *
   * @param dataSource nonnull source of independent verification connections
   */
  public JdbcAssertions(DataSource dataSource) {
    this.dataSource = Objects.requireNonNull(dataSource);
  }

  /**
   * Reads one nonnull numeric cell and converts it exactly to a signed Java {@code long}.
   *
   * @param budget shared time available for the query and mapping
   * @param sql nonblank query expected to return one row and one column
   * @param parameters nonnull list of positional prepared-statement values
   * @return the exact count represented by the cell
   * @throws IllegalArgumentException if the query is blank
   * @throws TimeoutException if a budget check observes expiry
   * @throws VerificationException if cardinality, conversion, or a JDBC operation fails
   */
  public long count(Budget budget, String sql, List<?> parameters) throws TimeoutException {
    return queryOne(
        budget,
        sql,
        parameters,
        row -> {
          if (row.getMetaData().getColumnCount() != 1) {
            throw new VerificationException("Expected one count column", null);
          }
          var value = row.getBigDecimal(1);
          if (value == null) {
            throw new VerificationException("Expected a non-null count", null);
          }
          try {
            return value.longValueExact();
          } catch (ArithmeticException failure) {
            throw new VerificationException(
                "Expected an integer count within Java long range", null);
          }
        });
  }

  /**
   * Runs a parameterized query on a separate connection and maps exactly one row.
   *
   * <p>The connection, statement, and result set are closed before returning. A supported JDBC
   * query timeout is rounded up to seconds. Driver calls and user mappers may block beyond the
   * budget if their own timeouts or interruption handling do not cooperate.
   *
   * @param <T> mapped value type
   * @param budget nonnull shared time available for verification
   * @param sql nonblank prepared query expected to yield one row
   * @param parameters nonnull list of positional values passed to JDBC
   * @param mapper nonnull callback that reads the current row without moving or closing it
   * @return the mapper's value, which may be null
   * @throws IllegalArgumentException if the query is blank
   * @throws TimeoutException if a budget check observes expiry
   * @throws VerificationException if the result has the wrong cardinality or a JDBC call fails
   */
  public <T> T queryOne(Budget budget, String sql, List<?> parameters, RowMapper<T> mapper)
      throws TimeoutException {
    if (Objects.requireNonNull(sql).isBlank()) {
      throw new IllegalArgumentException("SQL must contain a query");
    }
    Objects.requireNonNull(parameters);
    Objects.requireNonNull(mapper);
    remaining(budget);
    T result;
    try (var connection = dataSource.getConnection();
        var statement = prepare(connection, budget, sql)) {
      configure(statement, budget, parameters);
      try (var rows = statement.executeQuery()) {
        remaining(budget);
        if (!rows.next()) {
          throw new VerificationException("Expected one row but query returned none", null);
        }
        remaining(budget);
        result = mapRow(rows, mapper);
        remaining(budget);
        if (rows.next()) {
          throw new VerificationException(
              "Expected one row but query returned more than one", null);
        }
      }
    } catch (SQLException failure) {
      throw new VerificationException("JDBC verification failed", failure);
    } catch (MapperFailure failure) {
      retainCleanup(failure, failure.original);
      throw failure.unchecked();
    } catch (VerificationException failure) {
      throw redactCleanup(
          failure, new VerificationException(failure.getMessage(), failure.driverFailure()));
    } catch (TimeoutException failure) {
      throw redactCleanup(failure, new TimeoutException(failure.getMessage()));
    }
    remaining(budget);
    return result;
  }

  /**
   * Runs the mapper on the caller's thread and captures unchecked outcomes for cleanup redaction.
   *
   * @param <T> mapped value type
   * @param rows result set positioned on the row to map
   * @param mapper callback that reads the current row
   * @return mapped value, which may be null
   * @throws SQLException if the callback encounters a driver failure
   * @throws MapperFailure if the callback fails with a runtime exception or error
   */
  private static <T> T mapRow(ResultSet rows, RowMapper<T> mapper) throws SQLException {
    var mapping = new FutureTask<>(() -> mapper.map(rows));
    mapping.run();
    if (mapping.state() == Future.State.FAILED) {
      Throwable failure = mapping.exceptionNow();
      if (failure instanceof SQLException driverFailure) {
        throw driverFailure;
      }
      throw new MapperFailure(failure);
    }
    return mapping.resultNow();
  }

  /**
   * Preserves cleanup context without exposing SQL errors through normal exception printing.
   *
   * @param <T> exception type to preserve
   * @param failure primary failure carrying raw suppressed cleanup exceptions
   * @param sanitized replacement with safe default diagnostics
   * @return replacement with original stack location and wrapped SQL cleanup exceptions
   */
  private static <T extends Throwable> T redactCleanup(T failure, T sanitized) {
    sanitized.setStackTrace(failure.getStackTrace());
    retainCleanup(failure, sanitized);
    return sanitized;
  }

  /**
   * Transfers cleanup failures without adding raw SQL exceptions to a publicly printed chain.
   *
   * @param failure exception that collected driver failures during closure
   * @param sanitized exception to expose to the caller
   */
  private static void retainCleanup(Throwable failure, Throwable sanitized) {
    for (Throwable cleanup : failure.getSuppressed()) {
      sanitized.addSuppressed(
          cleanup instanceof SQLException driverFailure
              ? new VerificationException("JDBC resource cleanup failed", driverFailure)
              : cleanup);
    }
  }

  /** Temporarily receives suppressed close failures before the original mapper failure escapes. */
  private static final class MapperFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Throwable original;

    /**
     * Captures an unchecked failure without generating a second stack trace.
     *
     * @param original runtime exception or error thrown by the mapper
     */
    private MapperFailure(Throwable original) {
      super(null, null, true, false);
      this.original = original;
    }

    /**
     * Restores the original unchecked failure after resources have closed.
     *
     * @return the original failure if it is a runtime exception
     * @throws Error if the original failure is an error
     */
    private RuntimeException unchecked() {
      if (original instanceof RuntimeException runtime) {
        return runtime;
      }
      throw (Error) original;
    }
  }

  /**
   * Checks the remaining budget before asking JDBC to prepare a statement.
   *
   * @param connection borrowed verification connection
   * @param budget remaining verification time
   * @param sql caller's prepared query
   * @return open statement owned by the calling query scope
   * @throws SQLException if the driver cannot prepare the statement
   * @throws TimeoutException if the budget is exhausted before preparation
   */
  private static PreparedStatement prepare(Connection connection, Budget budget, String sql)
      throws SQLException, TimeoutException {
    remaining(budget);
    return connection.prepareStatement(sql);
  }

  /**
   * Applies a supported whole-second query timeout and binds values in positional order.
   *
   * @param statement verification statement owned by the query scope
   * @param budget shared verification time
   * @param parameters values in one-based parameter order
   * @throws SQLException if the driver rejects configuration or a parameter
   * @throws TimeoutException if a budget check observes expiry
   */
  private static void configure(PreparedStatement statement, Budget budget, List<?> parameters)
      throws SQLException, TimeoutException {
    for (int index = 0; index < parameters.size(); index++) {
      remaining(budget);
      statement.setObject(index + 1, parameters.get(index));
    }
    Duration available = remaining(budget);
    long rounded = available.toSeconds();
    if (available.getNano() != 0 && rounded < Integer.MAX_VALUE) {
      rounded++;
    }
    try {
      statement.setQueryTimeout((int) Math.min(Integer.MAX_VALUE, rounded));
    } catch (java.sql.SQLFeatureNotSupportedException unsupported) {
      remaining(budget);
    }
    remaining(budget);
  }

  /**
   * Rejects expired work before crossing another JDBC or mapper boundary.
   *
   * @param budget shared verification time source
   * @return positive time remaining
   * @throws TimeoutException if the budget reports no time remaining
   */
  private static Duration remaining(Budget budget) throws TimeoutException {
    Duration available = Objects.requireNonNull(budget.remaining());
    if (!available.isPositive()) {
      throw new TimeoutException("JDBC verification exceeded its budget");
    }
    return available;
  }

  /**
   * Maps the current result row while its JDBC resources are open.
   *
   * @param <T> mapped value type
   */
  @FunctionalInterface
  public interface RowMapper<T> {
    /**
     * Reads the current row and leaves cursor movement and closure to the adapter.
     *
     * @param row borrowed result set positioned at its first row
     * @return mapped value independent of the result set's lifetime, or null
     * @throws SQLException if a JDBC read fails
     */
    T map(ResultSet row) throws SQLException;
  }

  /** Query validation or JDBC failure with safe default messages and opt-in driver diagnostics. */
  public static final class VerificationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Original JDBC error, kept outside the public exception cause chain. */
    private final SQLException driverFailure;

    /**
     * Stores the driver failure outside the ordinary exception cause chain.
     *
     * @param message diagnostic that omits SQL text and parameter values
     * @param driverFailure original driver exception, or null for a verification failure
     */
    private VerificationException(String message, SQLException driverFailure) {
      super(message);
      this.driverFailure = driverFailure;
    }

    /** {@return the original SQL exception, which may expose sensitive data, or null} */
    public SQLException driverFailure() {
      return driverFailure;
    }
  }
}
