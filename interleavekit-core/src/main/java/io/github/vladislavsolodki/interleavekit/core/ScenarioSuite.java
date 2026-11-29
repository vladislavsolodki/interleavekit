package io.github.vladislavsolodki.interleavekit.core;

import io.github.vladislavsolodki.interleavekit.core.CheckpointExploration.Before;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Budget;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Verification;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Runs failure matrices, bounded explorations, and replays against fresh caller-owned fixtures.
 * Each trial shares one work deadline across its phases. If a worker stays active, the suite omits
 * teardown and stops scheduling trials to avoid overlapping use of fixture resources.
 */
public final class ScenarioSuite {
  private static final int CAPACITY = 512;
  private final Scenario definition;
  private final FixtureFactory<?> factory;
  private final String fingerprint;

  /**
   * Records the structural definition for validation before any fixture is opened.
   *
   * @param definition nonnull scenario describing the expected participant and checkpoint model
   * @param factory nonnull caller callback that supplies a fresh fixture for each trial
   * @throws IllegalArgumentException if the structural definition exceeds replay bounds
   */
  public ScenarioSuite(Scenario definition, FixtureFactory<?> factory) {
    ReplayPlan.validateDefinition(definition);
    this.definition = definition;
    this.factory = Objects.requireNonNull(factory);
    this.fingerprint = ReplayPlan.fingerprintOf(definition);
  }

  /**
   * Opens isolated state and binds application callbacks for one trial.
   *
   * @param <E> checked exception type setup can propagate
   */
  @FunctionalInterface
  public interface FixtureFactory<E extends Exception> {
    /**
     * Prepares a fixture on a suite-owned worker. The caller must unwind partially acquired
     * resources if setup fails before it returns the fixture. Returned resources must support
     * handoff to the participant, verification, and teardown workers that use them.
     *
     * @param budget remaining setup time, shared with later trial phases
     * @return a nonnull fixture with its own callbacks, assertions, and cleanup
     * @throws E if setup fails with a declared checked exception
     */
    Fixture open(Budget budget) throws E;
  }

  /**
   * Resources and callbacks for one suite trial.
   *
   * @param scenario scenario bound to the fresh fixture and matching the suite definition
   * @param invariants named checks of the fixture's application state
   * @param close teardown callback invoked only after relevant workers terminate
   */
  public record Fixture(Scenario scenario, List<NamedInvariant> invariants, AutoCloseable close) {
    /**
     * Validates required callbacks and snapshots the invariant list.
     *
     * @param scenario nonnull fixture-bound scenario
     * @param invariants nonnull, nonempty list with distinct invariant names
     * @param close nonnull caller-provided cleanup, which may be a no-op
     * @throws IllegalArgumentException if there are no invariants or a name is duplicated
     */
    public Fixture {
      Objects.requireNonNull(scenario);
      Objects.requireNonNull(close);
      invariants = List.copyOf(invariants);
      if (invariants.isEmpty()) {
        throw new IllegalArgumentException("A fixture requires a named invariant");
      }
      NamedInvariant.all(invariants);
    }
  }

  /**
   * Identifies the expected behavior and optional injected failure for one trial.
   *
   * @param id case identity stored in replay data
   * @param failureAt checkpoint where the action throws, or null for a baseline
   * @param failure supplier of a fresh exception per trial, or null for a baseline
   * @param invariants ordered selection of invariant names, or an empty list to check all
   */
  public record Case(
      String id,
      Checkpoint failureAt,
      Supplier<? extends Exception> failure,
      List<String> invariants) {
    /**
     * Validates the optional injection pair and copies the invariant selection.
     *
     * @param id nonblank case identifier within the replay label limit
     * @param failureAt optional injection location
     * @param failure exception supplier, present exactly when the location is supplied
     * @param invariants nonnull list of up to 512 distinct, valid invariant names
     * @throws IllegalArgumentException if the identity, injection pair, or selection is invalid
     */
    public Case {
      ReplayPlan.validateName(id);
      if ((failureAt == null) != (failure == null)) {
        throw new IllegalArgumentException(
            "Supply both the injection checkpoint and failure factory");
      }
      invariants = List.copyOf(invariants);
      if (invariants.size() > CAPACITY || new HashSet<>(invariants).size() != invariants.size()) {
        throw new IllegalArgumentException("Invalid invariant selection");
      }
      invariants.forEach(ReplayPlan::validateName);
    }

    /** {@return the standard case that injects no failure and checks every fixture invariant} */
    public static Case baseline() {
      return new Case("baseline", null, null, List.of());
    }

    /** {@return the digest of the injection location and ordered invariant selection} */
    private String expectation() {
      var key = new StringBuilder();
      if (failureAt != null) {
        ReplayPlan.append(key, failureAt);
      }
      key.append('|');
      invariants.forEach(name -> ReplayPlan.append(key, name));
      return ReplayPlan.digest(key.toString());
    }
  }

  /**
   * Time and retention limits for sequential suite trials.
   *
   * @param perCase work and cleanup deadlines and trace capacity for each trial
   * @param overall shared suite work budget, including exploration generation
   * @param executions maximum number of trials to start
   * @param retained maximum number of detailed results to keep
   * @param failFast whether to stop at the first unsuccessful trial
   */
  public record Limits(
      RunOptions perCase, Duration overall, int executions, int retained, boolean failFast) {
    /**
     * Validates suite limits before fixture work can begin.
     *
     * @param perCase nonnull options with trace capacity at most 4096
     * @param overall positive suite budget representable in signed nanoseconds
     * @param executions trial cap from 1 through 512
     * @param retained result cap from 1 through 512
     * @param failFast whether an unsuccessful trial halts the suite after cleanup
     * @throws IllegalArgumentException if a limit is outside its bounds
     * @throws ArithmeticException if the overall duration exceeds the nanosecond range
     */
    public Limits {
      if (overall.toNanos() <= 0
          || executions < 1
          || executions > CAPACITY
          || retained < 1
          || retained > CAPACITY
          || perCase.traceCapacity() > ReplayPlan.MAX_TRACE) {
        throw new IllegalArgumentException("Suite limits exceed supported bounds");
      }
    }
  }

  /** Reason suite execution stopped, separate from the plan generation result. */
  public enum Stop {
    /** All generated requests ran without an early execution stop. */
    COMPLETE,
    /** The suite reached its configured trial cap. */
    EXECUTION_LIMIT,
    /** The suite work deadline prevented further execution. */
    DEADLINE,
    /** Interruption prevented further execution. */
    CANCELLED,
    /** Fail-fast stopped execution after an unsuccessful trial. */
    FAILURE,
    /** Worker termination or fixture teardown could not be confirmed successful. */
    UNSAFE_CLEANUP
  }

  /**
   * Counts all suite trials while retaining bounded detail that favors unsuccessful results.
   *
   * @param generated number of requests produced for execution
   * @param executed number of trials started
   * @param passed number of verified trials
   * @param retained selected case diagnostics subject to the retention cap
   * @param stop reason trial execution stopped
   * @param generationStop outcome of order generation, or complete for a matrix
   * @param seed exploration seed, or null for a matrix
   */
  public record Report(
      int generated,
      int executed,
      int passed,
      List<CaseResult> retained,
      Stop stop,
      CheckpointExploration.Stop generationStop,
      Long seed) {
    /**
     * Snapshots the retained diagnostics without changing the aggregate counts.
     *
     * @param generated request count
     * @param executed started trial count
     * @param passed verified trial count
     * @param retained nonnull list of retained case results
     * @param stop execution termination reason
     * @param generationStop plan enumeration termination reason
     * @param seed exploration seed, or null for a matrix
     */
    public Report {
      retained = List.copyOf(retained);
    }

    /** {@return the number of executed trials that did not verify} */
    public int failed() {
      return executed - passed;
    }

    /** {@return whether generation completed and every generated request was executed} */
    public boolean fullyExecuted() {
      return executed == generated && generationStop == CheckpointExploration.Stop.COMPLETE;
    }

    /**
     * Requires complete generation and execution with every trial verified.
     *
     * @throws AssertionError if either phase was incomplete or a trial failed
     */
    public void assertVerified() {
      if (stop != Stop.COMPLETE || !fullyExecuted() || failed() != 0) {
        throw new AssertionError(
            "Verified %d of %d generated runs (%d executed, generation %s, execution %s)"
                .formatted(passed, generated, executed, generationStop, stop));
      }
    }
  }

  /**
   * Requested plan and phase diagnostics for one trial. An unstarted phase is represented by null.
   *
   * @param plan requested releases and case identity
   * @param injectionRequired whether the case expected a specific injected failure
   * @param expectedFailureObserved whether that exact exception escaped the target checkpoint
   * @param deadlineExpired whether the trial detected exhaustion between work phases
   * @param setup fixture factory and preparation result
   * @param execution participant execution and ordinary verification result, if started
   * @param postFailureVerification invariant result after a recognized injection, if started
   * @param teardown fixture cleanup result, if started
   */
  public record CaseResult(
      ReplayPlan plan,
      boolean injectionRequired,
      boolean expectedFailureObserved,
      boolean deadlineExpired,
      ScenarioResult setup,
      ScenarioResult execution,
      ScenarioResult postFailureVerification,
      ScenarioResult teardown) {
    /**
     * Checks the phases required by the case, including successful teardown. An injection case must
     * observe the exact injected exception, no secondary failures, and passing post-failure
     * invariants.
     *
     * @return whether all required phases verified within the trial's limits
     */
    public boolean verified() {
      if (deadlineExpired || !passed(setup) || !passed(teardown) || execution == null) {
        return false;
      }
      return injectionRequired
          ? expectedFailureObserved
              && execution.secondaryFailures().isEmpty()
              && execution.cleanupComplete()
              && passed(postFailureVerification)
          : execution.verified();
    }

    /** {@return whether started workers terminated and any attempted teardown verified} */
    public boolean cleanupComplete() {
      return completed(setup)
          && completed(execution)
          && completed(postFailureVerification)
          && (teardown == null || teardown.verified());
    }

    /**
     * Checks worker termination for an optional phase.
     *
     * @param result phase result, or null if the phase never started
     * @return whether the phase has no unconfirmed workers
     */
    private static boolean completed(ScenarioResult result) {
      return result == null || result.cleanupComplete();
    }

    /**
     * Requires a phase to have run and verified successfully.
     *
     * @param result phase result, or null if the phase never started
     * @return whether the phase completed with successful verification and cleanup
     */
    private static boolean passed(ScenarioResult result) {
      return result != null && result.verified();
    }
  }

  /**
   * Validates all cases, then runs them in list order with the reference release plan. Each
   * execution opens a fresh fixture. Incomplete cleanup prevents further trials.
   *
   * @param cases 1 through 512 cases with unique IDs and valid injection locations
   * @param limits suite budgets, caps, and early-stop policy
   * @return counts, bounded details, and termination reason
   * @throws IllegalArgumentException if the case list or an injection location is invalid
   */
  public Report matrix(List<Case> cases, Limits limits) {
    if (cases.isEmpty() || cases.size() > CAPACITY) {
      throw new IllegalArgumentException("Invalid failure case count");
    }
    List<Case> selected = List.copyOf(cases);
    var ids = new HashSet<String>();
    for (Case testCase : selected) {
      if (!ids.add(testCase.id())) {
        throw new IllegalArgumentException("Duplicate case: " + testCase.id());
      }
      validateCase(testCase);
    }
    List<Checkpoint> order = definition.releaseOrder();
    return run(
        selected.size(),
        index -> new Request(selected.get(index), order),
        limits,
        System.nanoTime() + limits.overall().toNanos(),
        CheckpointExploration.Stop.COMPLETE,
        null);
  }

  /**
   * Generates bounded alternative checkpoint orders, then runs the case against each selected
   * order. Generation and trial scheduling share the overall suite deadline.
   *
   * @param before extra prerequisites between declared checkpoints
   * @param generation generation bounds and seed
   * @param testCase caller-defined case to run on each order
   * @param limits suite budgets, retention limits, and early-stop policy
   * @return generation and execution results, including partial progress when limited
   * @throws IllegalArgumentException if the model, constraints, or case is invalid
   */
  public Report explore(
      List<Before> before, CheckpointExploration.Limits generation, Case testCase, Limits limits) {
    validateCase(testCase);
    long deadline = System.nanoTime() + limits.overall().toNanos();
    var plans =
        CheckpointExploration.generate(
            definition, before, generation, () -> deadline - System.nanoTime() <= 0);
    if (plans.stop() == CheckpointExploration.Stop.DEADLINE) {
      return new Report(
          plans.orders().size(), 0, 0, List.of(), Stop.DEADLINE, plans.stop(), plans.seed());
    }
    if (plans.stop() == CheckpointExploration.Stop.CANCELLED) {
      return new Report(
          plans.orders().size(), 0, 0, List.of(), Stop.CANCELLED, plans.stop(), plans.seed());
    }
    return run(
        plans.orders().size(),
        index -> new Request(testCase, plans.orders().get(index)),
        limits,
        deadline,
        plans.stop(),
        plans.seed());
  }

  /**
   * Checks the complete replay structure against the caller's definition and case before opening a
   * fresh fixture. Reproduces the release order using recorded options and caller callbacks.
   *
   * @param plan validated replay data from a compatible scenario
   * @param testCase caller-supplied case with matching identity and expectation
   * @return the observed trial result with phase and cleanup diagnostics
   * @throws IllegalArgumentException if the plan or case is incompatible with this suite
   */
  public CaseResult replay(ReplayPlan plan, Case testCase) {
    if (!definition.name().equals(plan.scenario())
        || !fingerprint.equals(plan.fingerprint())
        || !definition.participantNames().equals(plan.participants())
        || !testCase.id().equals(plan.caseId())
        || !testCase.expectation().equals(plan.expectation())) {
      throw new IllegalArgumentException("Replay does not match the scenario definition and case");
    }
    validateCase(testCase);
    definition.withOrder(plan.order(), null, null);
    return new Trial(plan, testCase).run();
  }

  /**
   * Runs requests sequentially, allowing each trial to establish its cleanup status before the next
   * fixture opens.
   *
   * @param generated number of available requests
   * @param requests indexed supplier of trial definitions
   * @param limits trial count, retention, and deadline policy
   * @param deadline absolute monotonic suite work deadline
   * @param generationStop reason enumeration stopped
   * @param seed seed recorded in generated replay plans, or null for a matrix
   * @return aggregate report with bounded diagnostic results
   */
  private Report run(
      int generated,
      IntFunction<Request> requests,
      Limits limits,
      long deadline,
      CheckpointExploration.Stop generationStop,
      Long seed) {
    var retained = new ArrayList<CaseResult>();
    Stop stop = Stop.COMPLETE;
    int executed = 0;
    int passed = 0;
    while (executed < generated && stop == Stop.COMPLETE) {
      stop = nextStop(executed, limits, deadline);
      if (stop != Stop.COMPLETE) {
        break;
      }
      Request request = requests.apply(executed);
      var plan =
          new ReplayPlan(
              definition.name(),
              fingerprint,
              definition.participantNames(),
              request.order(),
              request.testCase().id(),
              request.testCase().expectation(),
              seed,
              within(limits.perCase(), deadline));
      var result = new Trial(plan, request.testCase()).run();
      executed++;
      if (result.verified()) {
        passed++;
      }
      retain(retained, result, limits.retained());
      stop = afterTrial(result, limits);
    }
    return new Report(generated, executed, passed, retained, stop, generationStop, seed);
  }

  /**
   * Gives unsafe cleanup priority over caller cancellation and fail-fast policy.
   *
   * @param result trial just completed
   * @param limits suite policy controlling early failure stops
   * @return the post-trial stop reason, or complete if another trial is safe to attempt
   */
  private static Stop afterTrial(CaseResult result, Limits limits) {
    if (!result.cleanupComplete()) {
      return Stop.UNSAFE_CLEANUP;
    }
    if (Thread.currentThread().isInterrupted()) {
      return Stop.CANCELLED;
    }
    return !result.verified() && limits.failFast() ? Stop.FAILURE : Stop.COMPLETE;
  }

  /**
   * Checks whether another trial may start before any caller code opens a fixture.
   *
   * @param executed count of trials already started
   * @param limits suite execution cap
   * @param deadline absolute monotonic suite work deadline
   * @return a stop reason, or complete when execution can continue
   */
  private static Stop nextStop(int executed, Limits limits, long deadline) {
    if (Thread.currentThread().isInterrupted()) {
      return Stop.CANCELLED;
    }
    if (remaining(deadline).isZero()) {
      return Stop.DEADLINE;
    }
    return executed == limits.executions() ? Stop.EXECUTION_LIMIT : Stop.COMPLETE;
  }

  /**
   * Appends the detail if space remains. A failure can replace the newest retained success.
   *
   * @param retained mutable diagnostics in retention order
   * @param result completed trial evidence
   * @param maximum detail capacity
   */
  private static void retain(List<CaseResult> retained, CaseResult result, int maximum) {
    if (retained.size() < maximum) {
      retained.add(result);
    } else if (!result.verified()) {
      for (int index = retained.size() - 1; index >= 0; index--) {
        if (retained.get(index).verified()) {
          retained.remove(index);
          retained.add(result);
          break;
        }
      }
    }
  }

  /**
   * Ensures an injection can be bound without replacing a preconfigured action.
   *
   * @param testCase candidate case
   * @throws IllegalArgumentException if the injection is unknown or already occupied
   */
  private void validateCase(Case testCase) {
    Checkpoint failureAt = testCase.failureAt();
    if (failureAt != null
        && (!definition.releaseOrder().contains(failureAt)
            || definition.configuredActions().contains(failureAt))) {
      throw new IllegalArgumentException("Injection checkpoint is unavailable: " + failureAt);
    }
  }

  /**
   * Measures the time left on a suite or trial's monotonic clock.
   *
   * @param deadline monotonic end time in nanoseconds
   * @return remaining duration, clamped to zero
   */
  private static Duration remaining(long deadline) {
    return Duration.ofNanos(Math.max(0L, deadline - System.nanoTime()));
  }

  /**
   * Caps phase work at the remaining enclosing budget and preserves the independent cleanup limit.
   * The one-nanosecond floor keeps the runner's required positive duration at a deadline race.
   *
   * @param options original per-trial limits
   * @param deadline monotonic end time in nanoseconds
   * @return adjusted phase options
   */
  private static RunOptions within(RunOptions options, long deadline) {
    long nanos = Math.clamp(deadline - System.nanoTime(), 1L, options.timeout().toNanos());
    return new RunOptions(
        Duration.ofNanos(nanos), options.cleanupTimeout(), options.traceCapacity());
  }

  /**
   * Uses the scenario runner to bound lifecycle callbacks and confirm their worker termination.
   *
   * @param phase diagnostic phase identity
   * @param options phase execution and cleanup budgets
   * @param action fixture callback to perform on an owned thread
   * @return phase outcome and worker cleanup evidence
   */
  private static ScenarioResult lifecycle(
      String phase, RunOptions options, Verification<?> action) {
    return Scenario.named(phase)
        .participant("fixture", action::verify)
        .build()
        .run(options, budget -> {});
  }

  /**
   * Trial request before remaining suite time is applied to its recorded options.
   *
   * @param testCase selected failure or baseline case
   * @param order requested releases
   */
  private record Request(Case testCase, List<Checkpoint> order) {}

  /** One fixture and its setup, execution, verification, and teardown state. */
  private final class Trial {
    private final ReplayPlan plan;
    private final Case testCase;
    private final long deadline;
    private Fixture fixture;
    private Scenario scenario;
    private Verification<?> verify;
    private Exception injected;
    private volatile boolean injectionReached;
    private boolean deadlineExpired;

    /**
     * Starts the trial clock after structural validation and before fixture acquisition.
     *
     * @param plan validated replay data with adjusted work limits
     * @param testCase caller definition providing the failure callback and named checks
     */
    private Trial(ReplayPlan plan, Case testCase) {
      this.plan = plan;
      this.testCase = testCase;
      this.deadline = System.nanoTime() + plan.options().timeout().toNanos();
    }

    /**
     * Opens the fixture, runs the plan, and verifies post-failure state only after recognizing the
     * injected exception by identity and confirming worker termination. Teardown runs separately.
     *
     * @return results for each phase that was started
     */
    private CaseResult run() {
      var setup =
          lifecycle(
              "fixture setup",
              within(plan.options(), deadline),
              budget -> {
                fixture = Objects.requireNonNull(factory.open(budget));
                prepare();
              });
      boolean requiresInjection = testCase.failureAt() != null;
      ScenarioResult execution = null;
      ScenarioResult postFailure = null;
      boolean observed = false;
      if (setup.verified() && hasTime()) {
        Verification<?> oracle = requiresInjection ? ignored -> {} : verify;
        execution = scenario.run(within(plan.options(), deadline), oracle);
        observed =
            requiresInjection
                && execution.outcome() == Outcome.PARTICIPANT_FAILURE
                && injectionReached
                && execution.cause() == injected;
        if (observed
            && execution.cleanupComplete()
            && execution.secondaryFailures().isEmpty()
            && hasTime()) {
          postFailure =
              Scenario.named("post-failure invariants")
                  .participant("verification-ready", context -> {})
                  .build()
                  .run(within(plan.options(), deadline), verify);
        }
      }
      ScenarioResult teardown = closeIfSafe(setup, execution, postFailure);
      return new CaseResult(
          plan,
          requiresInjection,
          observed,
          deadlineExpired,
          setup,
          execution,
          postFailure,
          teardown);
    }

    /**
     * Verifies the fixture structure and binds this trial's callbacks to the requested plan. The
     * injection action records that its checkpoint was reached before throwing the exact instance.
     *
     * @throws IllegalArgumentException if the fixture definition or selected invariant is invalid
     */
    private void prepare() {
      ReplayPlan.validateDefinition(fixture.scenario());
      if (!fingerprint.equals(ReplayPlan.fingerprintOf(fixture.scenario()))) {
        throw new IllegalArgumentException("Fixture scenario does not match the definition");
      }
      verify = selectInvariants();
      if (testCase.failureAt() != null) {
        injected = Objects.requireNonNull(testCase.failure().get());
      }
      scenario =
          fixture
              .scenario()
              .withOrder(
                  plan.order(),
                  testCase.failureAt(),
                  ignored -> {
                    injectionReached = true;
                    throw injected;
                  });
    }

    /**
     * Resolves the invariant selection against caller-provided checks in the requested order.
     *
     * @return verifier sharing one budget across the selected checks
     * @throws IllegalArgumentException if a selected name is absent from the fixture
     */
    private Verification<?> selectInvariants() {
      if (testCase.invariants().isEmpty()) {
        return NamedInvariant.all(fixture.invariants());
      }
      var available = new HashMap<String, NamedInvariant>();
      fixture.invariants().forEach(invariant -> available.put(invariant.name(), invariant));
      var selected = new ArrayList<NamedInvariant>();
      for (String name : testCase.invariants()) {
        var invariant = available.get(name);
        if (invariant == null) {
          throw new IllegalArgumentException("Unknown named invariant: " + name);
        }
        selected.add(invariant);
      }
      return NamedInvariant.all(selected);
    }

    /** {@return whether work can continue, recording expiry if the budget is spent} */
    private boolean hasTime() {
      deadlineExpired = remaining(deadline).isZero();
      return !deadlineExpired;
    }

    /**
     * Closes the fixture only after every started work phase has terminated. Teardown has its own
     * limit, and a preexisting caller interrupt is restored after the cleanup attempt.
     *
     * @param setup completed setup phase result
     * @param execution execution result, or null for an unstarted phase
     * @param postFailure verification result, or null for an unstarted phase
     * @return teardown result, or null if the fixture is absent or unsafe to close
     */
    private ScenarioResult closeIfSafe(
        ScenarioResult setup, ScenarioResult execution, ScenarioResult postFailure) {
      if (!setup.cleanupComplete()
          || !CaseResult.completed(execution)
          || !CaseResult.completed(postFailure)
          || fixture == null) {
        return null;
      }
      boolean interrupted = Thread.interrupted();
      try {
        var options =
            new RunOptions(
                plan.options().cleanupTimeout(),
                Duration.ofNanos(1),
                plan.options().traceCapacity());
        return lifecycle("fixture cleanup", options, budget -> fixture.close().close());
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }
}
