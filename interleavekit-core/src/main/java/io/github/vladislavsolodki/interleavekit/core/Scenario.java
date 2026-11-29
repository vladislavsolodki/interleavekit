package io.github.vladislavsolodki.interleavekit.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable participant definitions and checkpoint releases for a concurrent test.
 *
 * <p>Each execution owns its coordination state. Callers own callback state and resources, and must
 * isolate or synchronize them before sharing this definition across concurrent executions.
 */
public final class Scenario {
  private final String name;
  private final List<Participant> participants;
  private final List<Step> steps;

  /**
   * Snapshots validated structural definitions without copying caller callback state.
   *
   * @param name scenario identifier for diagnostics
   * @param participants registrations in declaration order
   * @param steps validated global release sequence
   */
  private Scenario(String name, List<Participant> participants, List<Step> steps) {
    this.name = name;
    this.participants = List.copyOf(participants);
    this.steps = List.copyOf(steps);
  }

  /**
   * Starts a scenario definition with a name suitable for diagnostics.
   *
   * @param name nonblank scenario identifier
   * @return a new mutable builder
   * @throws IllegalArgumentException if the name is blank
   */
  public static Builder named(String name) {
    return new Builder(requireName(name));
  }

  /**
   * Runs the participants and verifies their effects after successful worker termination.
   *
   * <p>The calling thread waits for execution and bounded cleanup. Interrupting it requests
   * cancellation and its interrupt status is restored before returning. Callbacks that ignore
   * interruption can remain active, as reported by the result.
   *
   * @param options nonnull execution timeout, cleanup timeout, and trace capacity
   * @param verification nonnull callback using the remaining execution budget
   * @return the terminal outcome and cleanup diagnostics
   */
  public ScenarioResult run(RunOptions options, Verification<?> verification) {
    return new Execution(
            name,
            participants,
            steps,
            Objects.requireNonNull(options),
            Objects.requireNonNull(verification))
        .run();
  }

  /**
   * Runs the scenario with the blocking and cancellation behavior of {@link #run}.
   *
   * @param options nonnull per-run execution and diagnostic limits
   * @param verification nonnull callback that checks the application state
   * @return the successful result, including its checkpoint trace
   * @throws ScenarioAssertionError if verification or cleanup is unsuccessful
   */
  public ScenarioResult assertVerified(RunOptions options, Verification<?> verification) {
    ScenarioResult result = run(options, verification);
    if (!result.verified()) {
      throw new ScenarioAssertionError(result);
    }
    return result;
  }

  /** {@return the diagnostic and replay identity of this definition} */
  String name() {
    return name;
  }

  /** {@return the stable declaration order of participant identities} */
  List<String> participantNames() {
    return participants.stream().map(Participant::name).toList();
  }

  /** {@return the immutable sequence of declared checkpoint releases} */
  List<Checkpoint> releaseOrder() {
    return steps.stream().map(Step::checkpoint).toList();
  }

  /** {@return checkpoint identities with an existing caller-supplied action} */
  List<Checkpoint> configuredActions() {
    return steps.stream().filter(step -> step.action() != null).map(Step::checkpoint).toList();
  }

  /**
   * Rebinds releases for a trial while preserving each participant's local checkpoint sequence.
   *
   * @param order complete permutation of the declared checkpoints
   * @param injectionPoint extra action location, or null for a baseline trial
   * @param injection caller's failure action when a location is specified
   * @return a new definition sharing the original participant callbacks
   * @throws IllegalArgumentException if the order or injection conflicts with the definition
   */
  Scenario withOrder(
      List<Checkpoint> order, Checkpoint injectionPoint, FailureAction<?> injection) {
    var unplaced = new HashMap<Checkpoint, Integer>();
    var previous = new HashMap<String, Integer>();
    for (int index = 0; index < steps.size(); index++) {
      unplaced.put(steps.get(index).checkpoint(), index);
    }
    var builder = named(name);
    participants.forEach(
        participant -> builder.participant(participant.name(), participant.operation()));
    for (Checkpoint checkpoint : order) {
      Integer position = unplaced.remove(checkpoint);
      if (position == null) {
        throw new IllegalArgumentException("Unknown or duplicate checkpoint: " + checkpoint);
      }
      Step step = steps.get(position);
      Integer preceding = previous.put(checkpoint.participant(), position);
      if (preceding != null && preceding >= position) {
        throw new IllegalArgumentException(
            "Checkpoint order changes participant sequence: " + checkpoint);
      }
      if (step.action() != null) {
        builder.atRelease(checkpoint, step.action());
      }
    }
    if (!unplaced.isEmpty()) {
      throw new IllegalArgumentException("Plan omits declared checkpoints");
    }
    if (injectionPoint != null) {
      builder.atRelease(injectionPoint, injection);
    }
    return builder.releaseInOrder(order.toArray(Checkpoint[]::new)).build();
  }

  /**
   * Identifies one arrival and release within a scenario.
   *
   * @param participant registered worker identity
   * @param name checkpoint label used by the worker
   * @param occurrence one-based occurrence of that label for this worker
   */
  public record Checkpoint(String participant, String name, int occurrence) {
    /**
     * Validates a checkpoint identity before it can appear in a release plan.
     *
     * @param participant nonblank worker identity
     * @param name nonblank checkpoint label
     * @param occurrence positive occurrence index
     * @throws IllegalArgumentException if a label is blank or the occurrence is below one
     */
    public Checkpoint {
      requireName(participant);
      requireName(name);
      if (occurrence < 1) {
        throw new IllegalArgumentException("Checkpoint occurrence must be positive");
      }
    }

    /**
     * Identifies the first arrival under a participant and checkpoint label.
     *
     * @param participant nonblank worker identity
     * @param name nonblank checkpoint label
     * @throws IllegalArgumentException if either label is blank
     */
    public Checkpoint(String participant, String name) {
      this(participant, name, 1);
    }
  }

  /** Read-only view of the monotonic execution deadline shared by a run's callbacks. */
  @FunctionalInterface
  public interface Budget {
    /** {@return the current time available for work, clamped to zero after expiry} */
    Duration remaining();
  }

  /**
   * Worker-bound interface to a scenario's checkpoint sequence and deadline.
   *
   * @param <E> checked exception type propagated through a checkpoint
   */
  public interface ParticipantContext<E extends Exception> extends Budget {
    /**
     * Announces arrival and waits for the corresponding planned release. An attached action runs on
     * this worker before the call returns. Call only from the owning participant thread.
     *
     * @param name the next planned checkpoint label for this participant
     * @throws E if waiting or the release action fails with a declared checked exception
     */
    void checkpoint(String name) throws E;
  }

  /**
   * Application work executed by a single scenario participant.
   *
   * @param <E> checked exception type the operation can propagate
   */
  @FunctionalInterface
  public interface Operation<E extends Exception> {
    /**
     * Performs application work and reaches the participant's checkpoints in declaration order.
     *
     * @param context worker-bound checkpoint interface and remaining execution budget
     * @throws E if application work fails with a declared checked exception
     */
    void execute(ParticipantContext<Exception> context) throws E;
  }

  /**
   * Application-state check run after the participants terminate successfully.
   *
   * @param <E> checked exception type the verifier can propagate
   */
  @FunctionalInterface
  public interface Verification<E extends Exception> {
    /**
     * Checks the postconditions using time left from the original run deadline.
     *
     * @param budget remaining execution time for bounded verification operations
     * @throws E if verification fails with a declared checked exception
     * @throws AssertionError if the checked state violates the expected invariant
     */
    void verify(Budget budget) throws E;
  }

  /**
   * Caller-defined behavior at a checkpoint release, typically an injected failure.
   *
   * @param <E> checked exception type thrown into the application checkpoint call
   */
  @FunctionalInterface
  public interface FailureAction<E extends Exception> {
    /**
     * Runs immediately after this worker observes its release and before checkpoint return. Other
     * released workers can progress concurrently.
     *
     * @param budget remaining execution time shared with the participants and verifier
     * @throws E if the action injects or encounters a declared checked failure
     */
    void execute(Budget budget) throws E;
  }

  /** Mutable, caller-confined configuration for an immutable scenario. */
  public static final class Builder {
    private final String name;
    private final Map<String, Operation<?>> operations = new LinkedHashMap<>();
    private final List<Checkpoint> releases = new ArrayList<>();
    private final Map<Checkpoint, FailureAction<?>> actions = new HashMap<>();

    /**
     * Starts with an empty participant and release definition.
     *
     * @param name validated scenario identifier
     */
    private Builder(String name) {
      this.name = name;
    }

    /**
     * Registers an application callback under a unique participant identity.
     *
     * @param participant nonblank name used in checkpoint declarations and diagnostics
     * @param operation nonnull caller-owned operation
     * @return this builder
     * @throws IllegalArgumentException if the identity is blank or already registered
     */
    public Builder participant(String participant, Operation<?> operation) {
      if (operations.putIfAbsent(requireName(participant), Objects.requireNonNull(operation))
          != null) {
        throw new IllegalArgumentException("Duplicate participant: " + participant);
      }
      return this;
    }

    /**
     * Appends checkpoints to the global release order. Release permits a worker to proceed and does
     * not wait for its subsequent application work.
     *
     * @param checkpoints nonnull checkpoint identities in requested release order
     * @return this builder
     */
    public Builder releaseInOrder(Checkpoint... checkpoints) {
      releases.addAll(List.of(checkpoints));
      return this;
    }

    /**
     * Attaches an action to a checkpoint that must also be in the release plan.
     *
     * @param checkpoint nonnull planned checkpoint identity
     * @param action nonnull callback to run on the released participant
     * @return this builder
     * @throws IllegalArgumentException if an action is already registered at that checkpoint
     */
    public Builder atRelease(Checkpoint checkpoint, FailureAction<?> action) {
      if (actions.putIfAbsent(Objects.requireNonNull(checkpoint), Objects.requireNonNull(action))
          != null) {
        throw new IllegalArgumentException("Duplicate checkpoint action: " + checkpoint);
      }
      return this;
    }

    /**
     * Validates registrations, occurrence sequences, and action locations before taking a snapshot.
     *
     * @return an immutable definition with independent coordination for each execution
     * @throws IllegalArgumentException if the definition has no participants or an invalid plan
     */
    public Scenario build() {
      if (operations.isEmpty()) {
        throw new IllegalArgumentException("A scenario requires at least one participant");
      }
      var assigned = new LinkedHashMap<String, List<Integer>>();
      operations.keySet().forEach(participant -> assigned.put(participant, new ArrayList<>()));
      var occurrences = new HashMap<Checkpoint, Integer>();
      var unusedActions = new HashMap<>(actions);
      var steps = new ArrayList<Step>();
      for (Checkpoint checkpoint : releases) {
        List<Integer> positions = assigned.get(checkpoint.participant());
        if (positions == null) {
          throw new IllegalArgumentException(
              "Unknown checkpoint participant: " + checkpoint.participant());
        }
        var occurrenceKey = new Checkpoint(checkpoint.participant(), checkpoint.name());
        int expected = occurrences.merge(occurrenceKey, 1, Integer::sum);
        if (expected != checkpoint.occurrence()) {
          throw new IllegalArgumentException(
              "Expected occurrence " + expected + " for " + checkpoint);
        }
        positions.add(steps.size());
        steps.add(new Step(checkpoint, unusedActions.remove(checkpoint)));
      }
      if (!unusedActions.isEmpty()) {
        throw new IllegalArgumentException(
            "Actions refer to unplanned checkpoints: " + unusedActions.keySet());
      }
      List<Participant> participants =
          operations.entrySet().stream()
              .map(entry ->
                  new Participant(
                      entry.getKey(), entry.getValue(), List.copyOf(assigned.get(entry.getKey()))))
              .toList();
      return new Scenario(name, participants, steps);
    }
  }

  /**
   * Checks a structural identifier while preserving its spelling.
   *
   * @param name nonnull identifier containing a non-whitespace character
   * @return the original identifier
   * @throws IllegalArgumentException if the name is blank
   */
  static String requireName(String name) {
    if (Objects.requireNonNull(name).isBlank()) {
      throw new IllegalArgumentException("Names must contain non-whitespace characters");
    }
    return name;
  }

  /**
   * Binds a worker to its operation and the indices of its releases in the global plan.
   *
   * @param name participant identity
   * @param operation application callback
   * @param positions global release indices in participant order
   */
  record Participant(String name, Operation<?> operation, List<Integer> positions) {}

  /**
   * One slot in the global release plan.
   *
   * @param checkpoint expected arrival identity
   * @param action worker callback to invoke on release, or null for a plain release
   */
  record Step(Checkpoint checkpoint, FailureAction<?> action) {}
}
