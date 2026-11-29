package io.github.vladislavsolodki.interleavekit.core;

import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.ACTION_STARTED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.CHECKPOINT_ARRIVED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.CHECKPOINT_RELEASED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.PARTICIPANT_COMPLETED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.PARTICIPANT_STARTED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.TERMINAL_OUTCOME;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.VERIFICATION_STARTED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.CANCELLED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INFRASTRUCTURE_FAILURE;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INVALID_SCENARIO;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INVARIANT_VIOLATION;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.PARTICIPANT_FAILURE;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.TIMEOUT;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.VERIFIED;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Participant;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Step;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Diagnostics;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Event;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType;
import io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Single-run coordinator. The execution monitor serializes arrivals, releases, and the primary
 * outcome. User callbacks run outside the monitor so a blocked callback cannot hold up terminal
 * state selection or release other workers from their waits.
 */
final class Execution {
  private static final int SECONDARY_FAILURE_LIMIT = 8;
  private static final long TERMINATION_CHECK_INTERVAL = TimeUnit.MILLISECONDS.toNanos(1);

  private final String name;
  private final List<Participant> participants;
  private final List<Step> steps;
  private final RunOptions options;
  private final Scenario.Verification<?> verification;
  private final Deadline deadline;
  private final boolean[] arrived;
  private final List<Worker> workers = new ArrayList<>();
  private final List<Event> trace = new ArrayList<>();
  private final List<Throwable> secondary = new ArrayList<>();
  private Outcome outcome;
  private Throwable cause;
  private long droppedEvents;
  private long droppedFailures;
  private int released;
  private int completed;

  /**
   * Allocates private coordination state and starts the shared work clock.
   *
   * @param name diagnostic scenario identity
   * @param participants immutable participant registrations
   * @param steps immutable global release plan
   * @param options execution, cleanup, and trace limits
   * @param verification postcondition callback
   */
  Execution(
      String name,
      List<Participant> participants,
      List<Step> steps,
      RunOptions options,
      Scenario.Verification<?> verification) {
    this.name = name;
    this.participants = participants;
    this.steps = steps;
    this.options = options;
    this.verification = verification;
    this.deadline = new Deadline(options.timeout());
    this.arrived = new boolean[steps.size()];
  }

  /**
   * Starts workers, waits for confirmed participant termination before verification, and applies
   * bounded cleanup on failure. The caller's interrupt status is restored before return.
   *
   * @return the primary decision and cleanup snapshot
   */
  ScenarioResult run() {
    boolean interrupted = false;
    try {
      startParticipants();
      awaitParticipants();
      if (running()) {
        awaitTermination(deadline);
      }
      if (running()) {
        checkCallerInterrupt();
        startWorker("verification", INVARIANT_VIOLATION, this::verify);
        awaitTermination(deadline);
        checkCallerInterrupt();
        terminate(VERIFIED, null);
      }
    } catch (InterruptedException failure) {
      interrupted = true;
      terminate(CANCELLED, failure);
    } catch (RuntimeException failure) {
      terminate(INFRASTRUCTURE_FAILURE, failure);
    } finally {
      try {
        if (needsCleanup()) {
          cleanUp();
        }
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
    return result();
  }

  /**
   * Starts the declared workers while execution remains eligible to continue.
   *
   * @throws InterruptedException if the calling thread requests cancellation
   */
  private void startParticipants() throws InterruptedException {
    for (Participant participant : participants) {
      checkCallerInterrupt();
      if (!running()) {
        return;
      }
      startWorker(
          "participant:" + participant.name(), PARTICIPANT_FAILURE, () -> participate(participant));
    }
  }

  /**
   * Starts an owned daemon without caller thread-local state and captures failures that escape the
   * runnable. Only the coordinating caller modifies the owned worker list.
   *
   * @param worker diagnostic thread name
   * @param failureOutcome proposed decision for a propagated failure
   * @param operation work to run outside the coordination monitor
   */
  private void startWorker(String worker, Outcome failureOutcome, Runnable operation) {
    var finished = new CountDownLatch(1);
    Thread thread =
        Thread.ofPlatform()
            .name(worker)
            .daemon()
            .inheritInheritableThreadLocals(false)
            .unstarted(() -> {
              try {
                var task = new FutureTask<Void>(operation, null);
                task.run();
                if (task.state() == Future.State.FAILED) {
                  callbackFailed(failureOutcome, task.exceptionNow());
                }
              } finally {
                finished.countDown();
              }
            });
    workers.add(new Worker(worker, thread, finished));
    thread.start();
  }

  /**
   * Turns a pending caller interrupt into cancellation control flow.
   *
   * @throws InterruptedException if the current thread's interrupt status was set
   */
  private static void checkCallerInterrupt() throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException("Scenario caller was interrupted");
    }
  }

  /** {@return whether work can proceed after committing any observed deadline expiry} */
  private synchronized boolean running() {
    if (outcome == null && deadline.remainingNanos() == 0) {
      decide(TIMEOUT, null);
    }
    return outcome == null;
  }

  /**
   * Waits on the monitor for callback completion or a terminal decision within the work budget.
   *
   * @throws InterruptedException if the caller is interrupted while waiting
   */
  private synchronized void awaitParticipants() throws InterruptedException {
    while (running() && completed < participants.size()) {
      TimeUnit.NANOSECONDS.timedWait(this, deadline.remainingNanos());
    }
  }

  /**
   * Runs the participant on its owning thread and reports its completion or application failure.
   *
   * @param participant registration binding the callback to its local plan
   */
  private void participate(Participant participant) {
    if (!begin(PARTICIPANT_STARTED, participant.name(), null)) {
      return;
    }
    var context = new Context(participant);
    try {
      participant.operation().execute(context);
      complete(context);
    } catch (Exception failure) {
      if (!(failure instanceof Stopped)) {
        callbackFailed(PARTICIPANT_FAILURE, failure);
      }
    }
  }

  /**
   * Records normal return only when the worker consumed its local checkpoint sequence.
   *
   * @param context completed participant's progress and identity
   */
  private synchronized void complete(Context context) {
    if (!running()) {
      return;
    }
    if (context.next < context.participant.positions().size()) {
      Checkpoint expected =
          steps.get(context.participant.positions().get(context.next)).checkpoint();
      terminate(INVALID_SCENARIO, new IllegalStateException("Missing checkpoint: " + expected));
      return;
    }
    appendEvent(PARTICIPANT_COMPLETED, context.participant.name(), null);
    completed++;
    notifyAll();
  }

  /** Runs the verifier with the original deadline after all participant threads terminate. */
  private void verify() {
    if (!begin(VERIFICATION_STARTED, null, null)) {
      return;
    }
    try {
      verification.verify(deadline::remaining);
    } catch (Exception failure) {
      callbackFailed(INVARIANT_VIOLATION, failure);
    }
  }

  /**
   * Records entry to another callback if the execution is still eligible to proceed.
   *
   * @param event callback entry marker
   * @param participant participant identity, or null for verification
   * @param checkpoint checkpoint for a release action, or null otherwise
   * @return whether the callback may run
   */
  private synchronized boolean begin(EventType event, String participant, Checkpoint checkpoint) {
    if (!running()) {
      return false;
    }
    appendEvent(event, participant, checkpoint);
    return true;
  }

  /**
   * Reports callback failure while omitting interruption exceptions after a terminal decision, when
   * the runner may already have requested cancellation.
   *
   * @param failureOutcome candidate primary outcome
   * @param failure original callback exception or error
   */
  private synchronized void callbackFailed(Outcome failureOutcome, Throwable failure) {
    if (!(outcome != null && failure instanceof InterruptedException)) {
      terminate(failureOutcome, failure);
    }
  }

  /**
   * Selects the first eligible primary outcome under the monitor, giving priority to an expired
   * deadline. Later failures can add evidence but cannot change the selected outcome.
   *
   * @param proposed outcome to commit if work is still eligible
   * @param failure original failure, or null when no failure accompanies the proposal
   */
  private synchronized void terminate(Outcome proposed, Throwable failure) {
    if (outcome != null) {
      retainSecondary(failure);
    } else if (deadline.remainingNanos() == 0) {
      decide(TIMEOUT, null);
      retainSecondary(failure);
    } else {
      decide(proposed, failure);
    }
  }

  /**
   * Commits a selected outcome and wakes all checkpoint and completion waiters.
   *
   * @param terminal selected primary outcome
   * @param failure original primary failure, or null
   */
  private synchronized void decide(Outcome terminal, Throwable failure) {
    outcome = terminal;
    cause = failure;
    appendEvent(TERMINAL_OUTCOME, null, null);
    notifyAll();
  }

  /**
   * Retains bounded secondary evidence under the execution monitor.
   *
   * @param failure later failure to consider, or null when no failure occurred
   */
  private void retainSecondary(Throwable failure) {
    if (failure == null) {
      return;
    }
    if (secondary.size() < SECONDARY_FAILURE_LIMIT) {
      secondary.add(failure);
    } else {
      droppedFailures++;
    }
  }

  /** {@return whether terminal execution requires the bounded cancellation path} */
  private synchronized boolean needsCleanup() {
    return outcome != VERIFIED;
  }

  /**
   * Waits for worker epilogues, then checks actual thread termination. Observing termination
   * establishes visibility of participant writes and avoids acquiring callback-owned thread
   * monitors through {@code join}. One budget covers the entire worker list.
   *
   * @param budget shared deadline for this work or cleanup phase
   * @throws InterruptedException if the caller is interrupted while waiting
   */
  private void awaitTermination(Deadline budget) throws InterruptedException {
    for (Worker worker : workers) {
      Thread thread = worker.thread();
      if (!thread.isAlive()) {
        continue;
      }
      if (!worker.finished().await(budget.remainingNanos(), TimeUnit.NANOSECONDS)) {
        return;
      }
      while (thread.isAlive()) {
        long remaining = budget.remainingNanos();
        if (remaining == 0) {
          return;
        }
        LockSupport.parkNanos(Math.min(remaining, TERMINATION_CHECK_INTERVAL));
        checkCallerInterrupt();
      }
    }
  }

  /**
   * Requests interruption from owned helpers because a callback can block interruption delivery.
   * Waits under a separate cleanup deadline and preserves caller interruption for return.
   */
  private void cleanUp() {
    Deadline budget = new Deadline(options.cleanupTimeout());
    List<Worker> active = activeWorkers();
    for (Worker worker : active) {
      try {
        startWorker("cleanup:" + worker.name(), INFRASTRUCTURE_FAILURE, worker.thread()::interrupt);
      } catch (RuntimeException failure) {
        terminate(INFRASTRUCTURE_FAILURE, failure);
      }
    }
    boolean interrupted = false;
    try {
      while (budget.remainingNanos() > 0) {
        try {
          awaitTermination(budget);
          return;
        } catch (InterruptedException failure) {
          interrupted = true;
          terminate(CANCELLED, failure);
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** {@return an ephemeral snapshot of owned threads still alive} */
  private List<Worker> activeWorkers() {
    return workers.stream().filter(worker -> worker.thread().isAlive()).toList();
  }

  /**
   * Records a bounded structural event under the execution monitor, counting overflow.
   *
   * @param type lifecycle event
   * @param participant relevant participant identity, or null
   * @param checkpoint relevant checkpoint identity, or null
   */
  private void appendEvent(EventType type, String participant, Checkpoint checkpoint) {
    if (trace.size() < options.traceCapacity()) {
      trace.add(new Event(type, participant, checkpoint, deadline.elapsed()));
    } else {
      droppedEvents++;
    }
  }

  /** {@return a stable diagnostic snapshot even when non-cooperative workers remain} */
  private synchronized ScenarioResult result() {
    return new ScenarioResult(
        name,
        outcome,
        cause,
        new Diagnostics(secondary, droppedFailures, trace, droppedEvents),
        released,
        activeWorkers().stream().map(Worker::name).toList());
  }

  /**
   * Owned thread and its completion signal. The signal precedes actual thread termination.
   *
   * @param name diagnostic worker identity
   * @param thread owned platform thread
   * @param finished worker epilogue signal
   */
  private record Worker(String name, Thread thread, CountDownLatch finished) {}

  /** Worker-bound view of its local checkpoint progress and the shared execution clock. */
  private final class Context implements Scenario.ParticipantContext<Exception> {
    private final Participant participant;
    private final Thread owner = Thread.currentThread();
    private int next;

    /**
     * Binds checkpoint access to the participant thread constructing the context.
     *
     * @param participant registration for this worker
     */
    private Context(Participant participant) {
      this.participant = participant;
    }

    /** {@inheritDoc} */
    @Override
    public Duration remaining() {
      return deadline.remaining();
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if called from a thread other than the participant owner
     * @throws IllegalArgumentException if the name is blank
     */
    @Override
    public void checkpoint(String name) throws Exception {
      if (Thread.currentThread() != owner) {
        throw new IllegalStateException("A checkpoint must be reached on its participant thread");
      }
      Step step = arrive(Scenario.requireName(name));
      if (step.action() != null) {
        if (!begin(ACTION_STARTED, participant.name(), step.checkpoint())) {
          throw new Stopped();
        }
        step.action().execute(this);
      }
      ensureRunning();
    }

    /**
     * Unwinds the callback when no further application work may proceed through the checkpoint.
     *
     * @throws Stopped if the execution has reached a terminal state
     */
    private void ensureRunning() {
      if (!running()) {
        throw new Stopped();
      }
    }

    /**
     * Records the next local arrival and releases the contiguous arrived prefix of the global plan.
     * The monitor publishes earlier application writes to workers at later releases.
     *
     * @param checkpoint expected local checkpoint label
     * @return planned step after its release
     * @throws InterruptedException if the worker is interrupted while waiting
     * @throws Stopped if the plan mismatches or the execution becomes terminal
     */
    private Step arrive(String checkpoint) throws InterruptedException {
      synchronized (Execution.this) {
        ensureRunning();
        List<Integer> positions = participant.positions();
        if (next == positions.size()) {
          terminate(
              INVALID_SCENARIO, new IllegalStateException("Unexpected checkpoint: " + checkpoint));
          throw new Stopped();
        }
        int position = positions.get(next);
        Step step = steps.get(position);
        if (!step.checkpoint().name().equals(checkpoint)) {
          terminate(
              INVALID_SCENARIO,
              new IllegalStateException(
                  "Expected checkpoint " + step.checkpoint() + ", reached " + checkpoint));
          throw new Stopped();
        }
        next++;
        arrived[position] = true;
        appendEvent(CHECKPOINT_ARRIVED, participant.name(), step.checkpoint());
        while (released < arrived.length && arrived[released] && running()) {
          Checkpoint releasedCheckpoint = steps.get(released).checkpoint();
          released++;
          appendEvent(CHECKPOINT_RELEASED, releasedCheckpoint.participant(), releasedCheckpoint);
          Execution.this.notifyAll();
        }
        while (running() && released <= position) {
          TimeUnit.NANOSECONDS.timedWait(Execution.this, deadline.remainingNanos());
        }
        ensureRunning();
        return step;
      }
    }
  }

  /** Internal control flow for unwinding a worker after the primary decision is fixed. */
  private static final class Stopped extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** A monotonic budget measured as elapsed nanoseconds from construction. */
  private static final class Deadline {
    private final long start = System.nanoTime();
    private final long limit;

    /**
     * Sets the time limit for a work or cleanup phase.
     *
     * @param duration validated budget representable in nanoseconds
     */
    private Deadline(Duration duration) {
      limit = duration.toNanos();
    }

    /** {@return monotonic elapsed time for diagnostic events} */
    private Duration elapsed() {
      return Duration.ofNanos(System.nanoTime() - start);
    }

    /** {@return nonnegative unused nanoseconds for bounded waits} */
    private long remainingNanos() {
      return Math.max(0L, limit - (System.nanoTime() - start));
    }

    /** {@return remaining time as a callback-compatible duration} */
    private Duration remaining() {
      return Duration.ofNanos(remainingNanos());
    }
  }
}
