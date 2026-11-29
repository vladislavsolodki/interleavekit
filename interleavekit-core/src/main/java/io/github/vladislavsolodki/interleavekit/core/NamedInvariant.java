package io.github.vladislavsolodki.interleavekit.core;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Verification;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * Associates a business rule's diagnostic identity with a verification callback.
 *
 * @param name nonblank identifier safe to include in failure reports
 * @param check caller-owned callback that checks the rule
 */
public record NamedInvariant(String name, Verification<?> check)
    implements Verification<Exception> {
  /**
   * Creates a diagnostic binding for the supplied verification callback.
   *
   * @param name nonblank invariant identifier
   * @param check nonnull verification callback
   * @throws IllegalArgumentException if the name is blank
   */
  public NamedInvariant {
    Scenario.requireName(name);
    Objects.requireNonNull(check);
  }

  /**
   * Checks that time remains before invoking the callback, then associates assertion and other
   * callback failures with this invariant. An interrupted callback retains its original exception.
   *
   * @param budget shared execution budget
   * @throws TimeoutException if the budget is already exhausted
   * @throws InterruptedException if the callback is interrupted
   * @throws Failure if the callback raises an assertion or another exception
   */
  @Override
  public void verify(Budget budget) throws Exception {
    if (!budget.remaining().isPositive()) {
      throw new TimeoutException("No time remains for invariant: " + name);
    }
    try {
      check.verify(budget);
    } catch (Exception | AssertionError failure) {
      if (failure instanceof InterruptedException interrupted) {
        throw interrupted;
      }
      throw new Failure(name, failure);
    }
  }

  /**
   * Composes checks in declaration order. The first failure ends verification and retains its name.
   *
   * @param invariants nonnull list of nonnull checks with distinct names, copied on construction
   * @return verifier that shares one budget across the checks
   * @throws IllegalArgumentException if the list contains duplicate names
   */
  public static Verification<Exception> all(List<NamedInvariant> invariants) {
    var checks = List.copyOf(invariants);
    var names = new HashSet<String>();
    for (NamedInvariant invariant : checks) {
      if (!names.add(invariant.name())) {
        throw new IllegalArgumentException("Duplicate invariant: " + invariant.name());
      }
    }
    return budget -> {
      for (NamedInvariant invariant : checks) {
        invariant.verify(budget);
      }
    };
  }

  /** Failure with the invariant identity and original caller exception as its cause. */
  public static final class Failure extends AssertionError {
    private static final long serialVersionUID = 1L;

    /** Business rule identifier retained in the serialized failure. */
    private final String invariant;

    /**
     * Preserves the original failure for explicit diagnosis under the invariant identity.
     *
     * @param invariant name of the failed check
     * @param cause original callback failure
     */
    private Failure(String invariant, Throwable cause) {
      super("Invariant failed: " + invariant, cause);
      this.invariant = invariant;
    }

    /** {@return the business rule identifier from the failing check} */
    public String invariant() {
      return invariant;
    }

    /** {@return whether the verifier raised an assertion rather than an execution exception} */
    public boolean assertionFailed() {
      return getCause() instanceof AssertionError;
    }
  }
}
