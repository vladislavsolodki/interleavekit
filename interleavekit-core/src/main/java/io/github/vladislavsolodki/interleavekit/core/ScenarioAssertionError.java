package io.github.vladislavsolodki.interleavekit.core;

/** Assertion thrown by {@link Scenario#assertVerified} with the unsuccessful run attached. */
public final class ScenarioAssertionError extends AssertionError {
  private static final long serialVersionUID = 1L;

  private final transient ScenarioResult result;

  /**
   * Builds a concise assertion message while preserving the original failure as the cause.
   *
   * @param result unsuccessful execution snapshot
   */
  ScenarioAssertionError(ScenarioResult result) {
    super(
        "Scenario '%s' ended with %s after releasing %d checkpoint(s); active workers: %s"
            .formatted(
                result.scenario(),
                result.outcome(),
                result.releasedCheckpoints(),
                result.activeWorkers()),
        result.cause());
    this.result = result;
  }

  /** {@return the unsuccessful execution, including structured diagnostics} */
  public ScenarioResult result() {
    return result;
  }
}
