package io.github.vladislavsolodki.interleavekit.testing;

import java.sql.Connection;
import java.sql.SQLException;

/** Rolls back unfinished integration-test work on a caller-owned JDBC connection. */
public final class TestTransaction implements AutoCloseable {
  private final Connection connection;
  private final boolean atomic;
  private boolean committed;

  /**
   * Configures the connection before the test issues statements.
   *
   * @param connection connection owned by the caller
   * @param atomic whether to group writes in a transaction
   * @throws SQLException if the driver cannot set the auto-commit mode
   */
  public TestTransaction(Connection connection, boolean atomic) throws SQLException {
    this.connection = connection;
    this.atomic = atomic;
    connection.setAutoCommit(!atomic);
  }

  /**
   * Commits an atomic transaction. In auto-commit mode each write is already committed.
   *
   * @throws SQLException if the transaction cannot be committed
   */
  public void commit() throws SQLException {
    if (atomic) {
      connection.commit();
      committed = true;
    }
  }

  /**
   * Rolls back unfinished atomic work while leaving the connection open for the caller to close.
   *
   * @throws SQLException if rollback fails
   */
  @Override
  public void close() throws SQLException {
    if (atomic && !committed) {
      connection.rollback();
    }
  }
}
