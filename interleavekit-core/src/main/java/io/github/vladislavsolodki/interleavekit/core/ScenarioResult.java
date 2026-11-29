package io.github.vladislavsolodki.interleavekit.core;

import java.time.Duration;
import java.util.List;

/** Immutable snapshot of the terminal decision and the subsequent worker cleanup. */
public final class ScenarioResult {
  /** Primary decision recorded under the execution monitor. Cleanup is reported separately. */
  public enum Outcome {
    /** The verifier completed successfully within budget. */
    VERIFIED,
    /** The verification callback failed. */
    INVARIANT_VIOLATION,
    /** A participant or its checkpoint action propagated a failure. */
    PARTICIPANT_FAILURE,
    /** Participant behavior did not match its declared checkpoint sequence. */
    INVALID_SCENARIO,
    /** The shared execution budget expired. */
    TIMEOUT,
    /** Interruption requested cancellation of the execution. */
    CANCELLED,
    /** The runner failed to execute or manage the test infrastructure. */
    INFRASTRUCTURE_FAILURE
  }

  /** Lifecycle markers retained in the bounded diagnostic trace. */
  public enum EventType {
    /** A worker began its participant operation. */
    PARTICIPANT_STARTED,
    /** A worker reached its next declared checkpoint. */
    CHECKPOINT_ARRIVED,
    /** The shared plan permitted a worker to continue. */
    CHECKPOINT_RELEASED,
    /** A released worker was about to invoke the attached action. */
    ACTION_STARTED,
    /** A participant finished its application callbacks. */
    PARTICIPANT_COMPLETED,
    /** The verification worker was about to check application state. */
    VERIFICATION_STARTED,
    /** The primary outcome was selected. */
    TERMINAL_OUTCOME
  }

  /**
   * Structural event recorded at a monotonic offset from the start of the run.
   *
   * @param type lifecycle transition
   * @param participant participant identity, or null for an execution-wide event
   * @param checkpoint checkpoint identity, or null for a non-checkpoint event
   * @param elapsed elapsed run time when the event was recorded
   */
  public record Event(
      EventType type, String participant, Scenario.Checkpoint checkpoint, Duration elapsed) {}

  private final String scenario;
  private final Outcome outcome;
  private final Throwable cause;
  private final Diagnostics diagnostics;
  private final int releasedCheckpoints;
  private final List<String> activeWorkers;

  /**
   * Captures a terminal state and the evidence available after bounded cleanup.
   *
   * @param scenario diagnostic scenario identity
   * @param outcome terminal decision
   * @param cause original primary cause, when available
   * @param diagnostics bounded trace and secondary failures
   * @param releasedCheckpoints count of granted releases
   * @param activeWorkers workers whose termination was unconfirmed
   */
  ScenarioResult(
      String scenario,
      Outcome outcome,
      Throwable cause,
      Diagnostics diagnostics,
      int releasedCheckpoints,
      List<String> activeWorkers) {
    this.scenario = scenario;
    this.outcome = outcome;
    this.cause = cause;
    this.diagnostics = diagnostics;
    this.releasedCheckpoints = releasedCheckpoints;
    this.activeWorkers = List.copyOf(activeWorkers);
  }

  /**
   * Bounded trace and suppressed failure snapshot.
   *
   * @param secondaryFailures retained failures after the primary decision
   * @param droppedFailures additional failures beyond retention capacity
   * @param trace retained structural events
   * @param droppedEvents additional events beyond retention capacity
   */
  record Diagnostics(
      List<Throwable> secondaryFailures,
      long droppedFailures,
      List<Event> trace,
      long droppedEvents) {
    /**
     * Snapshots the lists so further worker activity cannot change a returned report.
     *
     * @param secondaryFailures retained failure references
     * @param droppedFailures count of discarded failures
     * @param trace retained events in observation order
     * @param droppedEvents count of discarded events
     */
    Diagnostics {
      secondaryFailures = List.copyOf(secondaryFailures);
      trace = List.copyOf(trace);
    }
  }

  /** {@return the scenario identity chosen by the caller} */
  public String scenario() {
    return scenario;
  }

  /** {@return the fixed primary decision made before worker cleanup} */
  public Outcome outcome() {
    return outcome;
  }

  /** {@return the original primary failure, which may contain sensitive data, or null} */
  public Throwable cause() {
    return cause;
  }

  /** {@return an immutable list of up to eight failures observed after the primary decision} */
  public List<Throwable> secondaryFailures() {
    return diagnostics.secondaryFailures();
  }

  /** {@return the number of secondary failures that exceeded retention capacity} */
  public long droppedFailures() {
    return diagnostics.droppedFailures();
  }

  /** {@return the retained structural events in observation order, in an immutable list} */
  public List<Event> trace() {
    return diagnostics.trace();
  }

  /** {@return the number of structural events omitted because the trace was full} */
  public long droppedEvents() {
    return diagnostics.droppedEvents();
  }

  /** {@return the number of permissions granted to workers to proceed past checkpoints} */
  public int releasedCheckpoints() {
    return releasedCheckpoints;
  }

  /** {@return an immutable list of workers whose termination was unconfirmed at return} */
  public List<String> activeWorkers() {
    return activeWorkers;
  }

  /** {@return whether all owned workers were confirmed terminated before return} */
  public boolean cleanupComplete() {
    return activeWorkers.isEmpty();
  }

  /** {@return whether application verification succeeded and worker cleanup was complete} */
  public boolean verified() {
    return outcome == Outcome.VERIFIED && cleanupComplete();
  }
}
