package io.github.vladislavsolodki.interleavekit.core;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-run limits for work, worker termination, and diagnostic storage.
 *
 * @param timeout shared monotonic execution budget
 * @param cleanupTimeout separate budget for interruption and termination checks
 * @param traceCapacity maximum stored events, where zero stores only the dropped count
 */
public record RunOptions(Duration timeout, Duration cleanupTimeout, int traceCapacity) {
  /**
   * Validates limits before an execution starts.
   *
   * @param timeout nonnull positive execution budget representable in signed nanoseconds
   * @param cleanupTimeout nonnull positive cleanup budget representable in signed nanoseconds
   * @param traceCapacity nonnegative maximum stored events
   * @throws IllegalArgumentException if a duration or trace capacity is outside its valid range
   */
  public RunOptions {
    requirePositiveNanos(timeout, "Execution timeout");
    requirePositiveNanos(cleanupTimeout, "Cleanup timeout");
    if (traceCapacity < 0) {
      throw new IllegalArgumentException("Trace capacity must be nonnegative");
    }
  }

  /**
   * Uses a one-second cleanup budget and room for 256 trace events.
   *
   * @param timeout nonnull positive execution budget representable in signed nanoseconds
   * @return options with the requested execution budget and default cleanup and trace limits
   * @throws IllegalArgumentException if the execution budget is out of range
   */
  public static RunOptions withTimeout(Duration timeout) {
    return new RunOptions(timeout, Duration.ofSeconds(1), 256);
  }

  /**
   * Checks that deadline arithmetic can represent the duration as positive signed nanoseconds.
   *
   * @param value nonnull duration to check
   * @param label field name used in validation diagnostics
   * @throws IllegalArgumentException if the duration is nonpositive or overflows
   */
  private static void requirePositiveNanos(Duration value, String label) {
    try {
      if (Objects.requireNonNull(value).toNanos() <= 0) {
        throw new IllegalArgumentException(label + " must be positive");
      }
    } catch (ArithmeticException failure) {
      throw new IllegalArgumentException(label + " exceeds the supported range", failure);
    }
  }
}
