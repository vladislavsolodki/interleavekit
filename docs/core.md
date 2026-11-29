# Core API and concurrency contract

A `Scenario` runs application operations as named participants and releases their checkpoints in the order you declare. After the participants finish, a verifier checks the application state.

## First scenario

Two checkouts read the same remaining stock before either may write. The verification checks that exactly one order succeeds, and the outer JUnit test checks that the deliberately split read and update violates that invariant.

This JUnit Jupiter test runs on Java 21 or later with the [core test dependency](../README.md#installation).

```java
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INVARIANT_VIOLATION;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.vladislavsolodki.interleavekit.core.NamedInvariant;
import io.github.vladislavsolodki.interleavekit.core.RunOptions;
import io.github.vladislavsolodki.interleavekit.core.Scenario;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LastUnitExampleTest {
  @Test
  void detectsTwoOrdersForOneUnit() {
    var available = new AtomicInteger(1);
    var orders = new AtomicInteger();
    Scenario.Operation<Exception> reserve = step -> {
      int observed = available.get();
      step.checkpoint("checked");
      step.checkpoint("write");
      if (observed > 0) {
        available.set(observed - 1);
        orders.incrementAndGet();
      }
    };

    var outcome = Scenario.named("reserve the last unit")
        .participant("first", reserve)
        .participant("second", reserve)
        .releaseInOrder(new Checkpoint("first", "checked"), new Checkpoint("second", "checked"),
            new Checkpoint("first", "write"), new Checkpoint("second", "write"))
        .build()
        .run(RunOptions.withTimeout(Duration.ofSeconds(5)),
            new NamedInvariant("one-unit-one-order", budget -> assertEquals(1, orders.get())));

    assertEquals(INVARIANT_VIOLATION, outcome.outcome());
  }
}
```

The test passes when it detects the expected violation. Use `assertVerified` for an operation that must satisfy the invariant.

## Scenario definitions

`Scenario.named` creates a mutable builder. `build` snapshots the participant registrations, release plan, and actions into an immutable definition. Concurrent runs can share the definition. Use fresh or suitably synchronized application state for the callbacks. The caller owns the callbacks and the state or resources they capture. A participant receives a `ParticipantContext<Exception>` because its checkpoints can run actions with different checked exception types.

## Checkpoints and actions

A checkpoint is identified by its participant, name, and one-based occurrence of that name on that participant. Repeated occurrences start at one and are contiguous. The builder rejects duplicate participants, unknown participant references, invalid occurrences, and actions without a release. A participant can have an empty plan.

A call to `ParticipantContext.checkpoint` must occur on that participant's worker. The call records arrival, matches the next checkpoint for that participant, and waits for its release. An unexpected checkpoint or an early return with remaining checkpoints invalidates the run. If a participant stays blocked in application code before an expected checkpoint, the execution deadline eventually applies.

The coordinator releases the earliest remaining planned checkpoint when it has arrived. It can then release any immediately eligible checkpoints in plan order. After its release, a participant runs the attached action on its own thread before its checkpoint call returns. The action can throw into the application so application rollback code can run. An exception that escapes the participant fails it. Another participant can pass a separately released checkpoint before that action starts or finishes. Add checkpoints to order subsequent application steps.

The coordinator serializes arrivals and releases on a monitor. Monitor release and reacquisition establish Java happens-before relationships through that monitor. For example, a write before a checkpoint arrival that the plan releases before a later checkpoint is visible after the later checkpoint returns. Detecting thread termination publishes writes from completed participants to the verifier. The trace records arrival, release, and completion as distinct events. Instrumentation changes scheduling and memory visibility. Reproducibility applies to the planned checkpoint releases and ordering they establish.

## Deadlines, cancellation, and results

`RunOptions.withTimeout` uses a one-second cleanup budget and captures up to 256 trace events. The full constructor lets callers choose both budgets and the capacity, including zero events. Positive durations must fit in signed nanoseconds. Participant operations, checkpoint actions, and verification share one monotonic execution deadline. Pass `Budget.remaining()` to bounded client calls. An operation that ignores interruption may keep running after its deadline.

Each run owns one daemon thread per participant and starts a daemon verifier only after successful callbacks and confirmed termination of every participant. The caller can interrupt the thread running the scenario. Once terminal, the primary result stays fixed. Before committing an outcome under the monitor, the coordinator checks for deadline expiry. Otherwise, the first eligible transition recorded under that monitor wins. Concurrent application failures can reach the coordinator in either order. Interruption is restored on the caller before return.

The scenario wakes checkpoint waiters, dispatches interruption from owned cleanup threads, and checks actual termination within the separate cleanup deadline. This keeps the calling thread independent of thread monitors and interruption handlers that application code can block. Expect up to the execution budget plus the cleanup budget, subject to JVM and host scheduling. The result reports active workers whenever termination could not be confirmed. Daemon status allows JVM exit but does not guarantee successful cleanup. The library cannot terminate an arbitrary callback or a caller-owned thread safely.

Use `assertVerified` to throw a `ScenarioAssertionError` on failure, including invalid execution, timeout, cancellation, or incomplete cleanup. Use `run` when a test needs to inspect an expected failure. The result records the original primary cause, up to eight secondary failures, dropped event and failure counts, and the number of released checkpoints. Trace entries contain structural identifiers and elapsed times. Choose names safe to disclose. Explicitly inspected exceptions and stack traces may contain application-sensitive data.
