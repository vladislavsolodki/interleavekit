package io.github.vladislavsolodki.interleavekit.core;

import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.ACTION_STARTED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.CHECKPOINT_ARRIVED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.EventType.CHECKPOINT_RELEASED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.CANCELLED;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INVALID_SCENARIO;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.PARTICIPANT_FAILURE;
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.TIMEOUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.nio.channels.spi.AbstractInterruptibleChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Exercises checkpoint ordering, terminal decisions, and bounded worker cleanup. */
@Timeout(10)
class ScenarioTest {
  private static final RunOptions OPTIONS = RunOptions.withTimeout(Duration.ofSeconds(5));
  private static final RunOptions SHORT =
      new RunOptions(Duration.ofMillis(500), Duration.ofMillis(80), 256);

  /** Invalid definitions and unsupported time budgets fail before worker startup. */
  @Test
  void validatesConstructionInputs() {
    assertThrows(IllegalArgumentException.class, () -> Scenario.named(" "));
    var empty = Scenario.named("empty");
    assertThrows(IllegalArgumentException.class, empty::build);
    assertThrows(IllegalArgumentException.class, () -> new Checkpoint("a", "step", 0));
    assertThrows(IllegalArgumentException.class, () -> RunOptions.withTimeout(Duration.ZERO));
    var excessive = Duration.ofSeconds(Long.MAX_VALUE);
    assertThrows(IllegalArgumentException.class, () -> RunOptions.withTimeout(excessive));
    var second = Duration.ofSeconds(1);
    assertThrows(IllegalArgumentException.class, () -> new RunOptions(second, second, -1));
    var builder = Scenario.named("invalid").participant("a", ignored -> {});
    assertThrows(IllegalArgumentException.class, () -> builder.participant("a", ignored -> {}));
    builder.releaseInOrder(new Checkpoint("unused", "step"));
    assertThrows(IllegalArgumentException.class, builder::build);
    var gap =
        Scenario.named("gap")
            .participant("a", ignored -> {})
            .releaseInOrder(new Checkpoint("a", "step", 2));
    assertThrows(IllegalArgumentException.class, gap::build);
    Checkpoint step = new Checkpoint("a", "step");
    var misplaced =
        Scenario.named("no step").participant("a", ignored -> {}).atRelease(step, budget -> {});
    assertThrows(IllegalArgumentException.class, () -> misplaced.atRelease(step, budget -> {}));
    assertThrows(IllegalArgumentException.class, misplaced::build);
  }

  /** Repeated labels remain distinct, with release actions visible before checkpoint return. */
  @Test
  void releasesOrderedOccurrencesAndRunsActionBeforeReturning() {
    var actionRan = new AtomicBoolean();
    Checkpoint first = new Checkpoint("a", "step");
    Checkpoint second = new Checkpoint("b", "wait");
    Checkpoint third = new Checkpoint("a", "step", 2);
    Scenario scenario =
        Scenario.named("repeated")
            .participant(
                "a",
                context -> {
                  context.checkpoint("step");
                  assertTrue(actionRan.get());
                  context.checkpoint("step");
                })
            .participant("b", context -> context.checkpoint("wait"))
            .releaseInOrder(first, second, third)
            .atRelease(
                first,
                budget -> {
                  assertTrue(budget.remaining().isPositive());
                  actionRan.set(true);
                })
            .build();
    ScenarioResult result = scenario.assertVerified(OPTIONS, budget -> assertTrue(actionRan.get()));
    assertEquals("repeated", result.scenario());
    assertEquals(
        List.of(first, second, third),
        result.trace().stream()
            .filter(event -> event.type() == CHECKPOINT_RELEASED)
            .map(ScenarioResult.Event::checkpoint)
            .toList());
    assertEquals(
        List.of(CHECKPOINT_ARRIVED, CHECKPOINT_RELEASED, ACTION_STARTED),
        result.trace().stream()
            .filter(event -> first.equals(event.checkpoint()))
            .map(ScenarioResult.Event::type)
            .toList());
    assertTrue(result.trace().stream().noneMatch(event -> event.elapsed().isNegative()));
  }

  /** Both an early return and an unplanned arrival produce an invalid scenario. */
  @Test
  void reportsMissingAndUnexpectedCheckpoints() {
    for (String expected : new String[] {"Missing", "Unexpected", "Expected checkpoint"}) {
      var builder =
          Scenario.named("bad execution")
              .participant(
                  "a",
                  context -> {
                    if (!expected.equals("Missing")) {
                      context.checkpoint("other");
                    }
                  });
      if (!expected.equals("Unexpected")) {
        builder.releaseInOrder(new Checkpoint("a", "planned"));
      }
      var result = builder.build().run(OPTIONS, budget -> fail("Verification must not run"));
      assertEquals(INVALID_SCENARIO, result.outcome());
      assertTrue(result.cause().getMessage().startsWith(expected));
      assertTrue(result.cleanupComplete());
    }
  }

  /** A foreign thread cannot advance the participant's checkpoint sequence. */
  @Test
  void rejectsCheckpointsFromAnotherThread() {
    var scenario =
        Scenario.named("checkpoint ownership")
            .participant(
                "owner",
                context -> {
                  var foreign =
                      new FutureTask<Void>(() -> {
                        context.checkpoint("planned");
                        return null;
                      });
                  Thread.ofVirtual().start(foreign);
                  var failure =
                      assertThrows(
                          ExecutionException.class, () -> foreign.get(2, TimeUnit.SECONDS));
                  assertInstanceOf(IllegalStateException.class, failure.getCause());
                  context.checkpoint("planned");
                })
            .releaseInOrder(new Checkpoint("owner", "planned"))
            .build();
    scenario.assertVerified(OPTIONS, budget -> {});
  }

  /** The failing action remains the primary cause while other checkpoint waiters unwind. */
  @Test
  void actionFailurePreservesOriginalCauseAndReleasesWaiters() {
    var entered = new CountDownLatch(1);
    var fault = new IllegalArgumentException("synthetic failure");
    var stopped = new AtomicBoolean();
    Checkpoint injection = new Checkpoint("fault", "inject");
    Scenario scenario =
        Scenario.named("failure")
            .participant(
                "waiting",
                context -> {
                  entered.countDown();
                  try {
                    context.checkpoint("wait");
                  } finally {
                    stopped.set(true);
                  }
                })
            .participant(
                "fault",
                context -> {
                  assertTrue(entered.await(2, TimeUnit.SECONDS));
                  context.checkpoint("inject");
                })
            .releaseInOrder(
                injection, new Checkpoint("fault", "unreached"), new Checkpoint("waiting", "wait"))
            .atRelease(
                injection,
                budget -> {
                  throw fault;
                })
            .build();
    ScenarioResult result = scenario.run(OPTIONS, budget -> fail("Verification must not run"));
    assertEquals(PARTICIPANT_FAILURE, result.outcome());
    assertSame(fault, result.cause());
    assertTrue(stopped.get());
    assertTrue(result.cleanupComplete());
    assertEquals(1, result.releasedCheckpoints());
  }

  /** A caller-installed uncaught handler cannot hide an error thrown by a participant. */
  @Test
  void recordsParticipantErrorWhenCallbackReplacesTheUncaughtHandler() {
    var original = new AssertionError("participant");
    Scenario scenario =
        Scenario.named("participant error")
            .participant(
                "worker",
                context -> {
                  Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> {});
                  throw original;
                })
            .build();

    var failure =
        assertThrows(
            ScenarioAssertionError.class,
            () -> scenario.assertVerified(OPTIONS, budget -> fail("unexpected verification")));
    assertEquals(PARTICIPANT_FAILURE, failure.result().outcome());
    assertSame(original, failure.getCause());
  }

  /** A verifier can replace its thread handler without hiding an assertion from the runner. */
  @Test
  void recordsVerificationErrorWhenCallbackReplacesTheUncaughtHandler() {
    var original = new AssertionError("verification");
    Scenario scenario =
        Scenario.named("verification error").participant("worker", context -> {}).build();

    var failure =
        assertThrows(
            ScenarioAssertionError.class,
            () ->
                scenario.assertVerified(
                    OPTIONS,
                    budget -> {
                      Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> {});
                      throw original;
                    }));
    assertEquals(ScenarioResult.Outcome.INVARIANT_VIOLATION, failure.result().outcome());
    assertSame(original, failure.getCause());
  }

  /** An unavailable earlier release times out the plan and unblocks waiting workers. */
  @Test
  void timeoutInterruptsCheckpointWaiters() {
    var hold = new CountDownLatch(1);
    Scenario scenario =
        Scenario.named("deadline")
            .participant(
                "held",
                context -> {
                  try {
                    hold.await();
                  } catch (InterruptedException failure) {
                    throw new IllegalStateException("participant interrupted at deadline", failure);
                  }
                  context.checkpoint("first");
                })
            .participant("waiting", context -> context.checkpoint("second"))
            .releaseInOrder(new Checkpoint("held", "first"), new Checkpoint("waiting", "second"))
            .build();
    var result = scenario.run(RunOptions.withTimeout(Duration.ofMillis(500)), budget -> fail());
    assertEquals(TIMEOUT, result.outcome());
    assertTrue(result.cleanupComplete());
    assertEquals(0, result.releasedCheckpoints());
    assertTrue(result.trace().stream().anyMatch(event -> event.type() == CHECKPOINT_ARRIVED));
    assertEquals(1, result.secondaryFailures().size());
    assertEquals(
        "participant interrupted at deadline", result.secondaryFailures().getFirst().getMessage());
  }

  /** Cancelling the caller preserves its interrupt status and bypasses verification. */
  @Test
  void restoresCallerInterruptAndDoesNotVerify() throws Exception {
    var entered = new CountDownLatch(2);
    var hold = new CountDownLatch(1);
    var result = new AtomicReference<ScenarioResult>();
    var restored = new AtomicBoolean();
    Scenario scenario =
        Scenario.named("cancelled")
            .participant(
                "held",
                context -> {
                  entered.countDown();
                  try {
                    hold.await();
                  } catch (InterruptedException failure) {
                    throw new IllegalStateException(
                        "participant interrupted by cancellation", failure);
                  }
                })
            .participant(
                "cooperative",
                context -> {
                  entered.countDown();
                  hold.await();
                })
            .build();
    Thread caller =
        Thread.ofPlatform()
            .daemon()
            .start(() -> {
              result.set(scenario.run(OPTIONS, budget -> fail("Verification must not run")));
              restored.set(Thread.currentThread().isInterrupted());
            });
    try {
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      caller.interrupt();
      assertTrue(caller.join(Duration.ofSeconds(2)));
      assertEquals(CANCELLED, result.get().outcome());
      assertInstanceOf(InterruptedException.class, result.get().cause());
      assertTrue(result.get().cleanupComplete());
      assertTrue(restored.get());
      var secondary = result.get().secondaryFailures();
      assertEquals(1, secondary.size());
      assertEquals("participant interrupted by cancellation", secondary.getFirst().getMessage());
    } finally {
      hold.countDown();
      caller.interrupt();
      assertTrue(caller.join(Duration.ofSeconds(2)));
    }
  }

  /** Non-cooperative participant work is reported as live and cannot race verification. */
  @Test
  void reportsLiveParticipantAndDoesNotVerify() throws Exception {
    var hold = new Semaphore(0);
    var worker = new AtomicReference<Thread>();
    Scenario scenario =
        Scenario.named("non-cooperative participant")
            .participant(
                "held",
                context -> {
                  Thread.currentThread().setName("application-owned name");
                  awaitUninterruptibly(hold, worker);
                })
            .build();
    try {
      var result = scenario.run(SHORT, budget -> fail("Verification must not run"));
      assertEquals(TIMEOUT, result.outcome());
      assertEquals(List.of("participant:held"), result.activeWorkers());
      assertFalse(result.cleanupComplete());
      assertTrue(worker.get().isAlive());
    } finally {
      hold.release();
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** An interruption-resistant verifier cannot extend the caller's bounded cleanup wait. */
  @Test
  void doesNotWaitIndefinitelyForNonCooperativeVerification() throws Exception {
    var hold = new Semaphore(0);
    var worker = new AtomicReference<Thread>();
    var participant = new AtomicReference<Thread>();
    Scenario scenario =
        Scenario.named("non-cooperative verifier")
            .participant("finished", context -> participant.set(Thread.currentThread()))
            .build();
    try {
      var result =
          scenario.run(
              SHORT,
              budget -> {
                assertFalse(participant.get().isAlive());
                awaitUninterruptibly(hold, worker);
              });
      assertEquals(TIMEOUT, result.outcome());
      assertEquals(List.of("verification"), result.activeWorkers());
      assertTrue(worker.get().isAlive());
    } finally {
      hold.release();
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** A verifier holding its thread monitor cannot trap the caller in a join. */
  @Test
  void returnsWhileVerificationHoldsItsThreadMonitor() throws Exception {
    var hold = new Semaphore(0);
    var entered = new CountDownLatch(1);
    var worker = new AtomicReference<Thread>();
    var result = new AtomicReference<ScenarioResult>();
    Scenario scenario =
        Scenario.named("verification holds its thread monitor")
            .participant("finished", context -> {})
            .build();
    Thread caller =
        Thread.ofPlatform()
            .daemon()
            .start(() ->
                result.set(
                    scenario.run(
                        SHORT,
                        budget -> {
                          synchronized (Thread.currentThread()) {
                            entered.countDown();
                            awaitUninterruptibly(hold, worker);
                          }
                        })));
    try {
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      assertTrue(caller.join(Duration.ofSeconds(2)));
      assertEquals(TIMEOUT, result.get().outcome());
      assertTrue(result.get().activeWorkers().contains("verification"));
    } finally {
      hold.release();
      assertTrue(caller.join(Duration.ofSeconds(2)));
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** Interruption blocked in channel cleanup is reported without invoking the verifier. */
  @Test
  void reportsBlockedInterruptionHandlerWithoutRunningVerification() throws Exception {
    var channel = new BlockingChannel();
    var result = new AtomicReference<ScenarioResult>();
    var worker = new AtomicReference<Thread>();
    Scenario scenario =
        Scenario.named("blocked interruption handler")
            .participant(
                "channel",
                context -> {
                  worker.set(Thread.currentThread());
                  channel.read();
                })
            .build();
    Thread caller =
        Thread.ofPlatform()
            .daemon()
            .start(() ->
                result.set(scenario.run(OPTIONS, budget -> fail("Verification must not run"))));
    try {
      assertTrue(channel.entered.await(2, TimeUnit.SECONDS));
      caller.interrupt();
      assertTrue(channel.closing.await(2, TimeUnit.SECONDS));
      caller.interrupt();
      assertTrue(caller.join(Duration.ofSeconds(2)));
      assertEquals(CANCELLED, result.get().outcome());
      assertEquals(1, result.get().secondaryFailures().size());
      assertInstanceOf(InterruptedException.class, result.get().secondaryFailures().getFirst());
      assertEquals(
          List.of("participant:channel", "cleanup:participant:channel"),
          result.get().activeWorkers());
    } finally {
      channel.closeGate.release();
      channel.readGate.release();
      assertTrue(caller.join(Duration.ofSeconds(2)));
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
      if (channel.closer.get() != null) {
        assertTrue(channel.closer.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** An active worker after cancellation leaves the earlier primary failure available. */
  @Test
  void retainsFailureWhenAnotherParticipantIgnoresCancellation() throws Exception {
    var hold = new Semaphore(0);
    var entered = new CountDownLatch(1);
    var worker = new AtomicReference<Thread>();
    var fault = new IllegalStateException("primary");
    Scenario scenario =
        Scenario.named("failure with active participant")
            .participant(
                "held",
                context -> {
                  worker.set(Thread.currentThread());
                  entered.countDown();
                  awaitUninterruptibly(hold, worker);
                })
            .participant(
                "fault",
                context -> {
                  assertTrue(entered.await(2, TimeUnit.SECONDS));
                  throw fault;
                })
            .build();
    try {
      var result =
          scenario.run(
              new RunOptions(Duration.ofSeconds(5), Duration.ofMillis(100), 0),
              budget -> fail("Verification must not run"));
      assertEquals(PARTICIPANT_FAILURE, result.outcome());
      assertSame(fault, result.cause());
      assertEquals(List.of("participant:held"), result.activeWorkers());
      assertTrue(result.trace().isEmpty());
      assertTrue(result.droppedEvents() > 0);
    } finally {
      hold.release();
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** Large traces and concurrent failures respect storage caps and count omitted entries. */
  @Test
  void retainsOnlyBoundedSecondaryFailuresAndTrace() {
    var waiting = new CountDownLatch(10);
    var hold = new CountDownLatch(1);
    var primary = new AssertionError("primary");
    var builder = Scenario.named("bounded");
    for (int index = 0; index < 10; index++) {
      builder.participant(
          "other-" + index,
          context -> {
            waiting.countDown();
            try {
              hold.await();
            } catch (InterruptedException failure) {
              throw new IllegalStateException("secondary", failure);
            }
          });
    }
    Scenario scenario =
        builder
            .participant(
                "failure",
                context -> {
                  assertTrue(waiting.await(2, TimeUnit.SECONDS));
                  throw primary;
                })
            .build();
    try {
      var result =
          scenario.run(
              new RunOptions(Duration.ofSeconds(3), Duration.ofSeconds(1), 2), budget -> fail());
      assertEquals(2, result.trace().size());
      assertEquals(10, result.droppedEvents());
      assertEquals(8, result.secondaryFailures().size());
      assertEquals(2, result.droppedFailures());
      assertSame(primary, result.cause());
    } finally {
      hold.countDown();
    }
  }

  /** Shared scenario definitions isolate arrivals and releases across concurrent executions. */
  @Test
  void reusableDefinitionHasIndependentCheckpointState() throws Exception {
    var barrier = new CountDownLatch(2);
    var verified = new AtomicInteger();
    var builder =
        Scenario.named("reusable")
            .participant(
                "same",
                context -> {
                  context.checkpoint("step");
                  barrier.countDown();
                  assertTrue(barrier.await(2, TimeUnit.SECONDS));
                })
            .releaseInOrder(new Checkpoint("same", "step"));
    Scenario scenario = builder.build();
    builder.participant("after-build", context -> fail("Definition must be immutable"));
    Runnable run =
        () -> {
          if (scenario.run(OPTIONS, budget -> {}).verified()) {
            verified.incrementAndGet();
          }
        };
    Thread first = Thread.ofPlatform().daemon().start(run);
    Thread second = Thread.ofPlatform().daemon().start(run);
    assertTrue(first.join(Duration.ofSeconds(3)));
    assertTrue(second.join(Duration.ofSeconds(3)));
    assertEquals(2, verified.get());
  }

  /** Publishes the worker identity before waiting uninterruptibly for the fixture's release. */
  private static void awaitUninterruptibly(Semaphore hold, AtomicReference<Thread> worker) {
    worker.set(Thread.currentThread());
    hold.acquireUninterruptibly();
  }

  /** Models a channel that blocks both I/O and interruption-driven closure on test gates. */
  private static final class BlockingChannel extends AbstractInterruptibleChannel {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch closing = new CountDownLatch(1);
    private final Semaphore readGate = new Semaphore(0);
    private final Semaphore closeGate = new Semaphore(0);
    private final AtomicReference<Thread> closer = new AtomicReference<>();

    /** Registers interruptible I/O and waits for the fixture to permit the read to end. */
    void read() throws java.io.IOException {
      begin();
      entered.countDown();
      try {
        readGate.acquireUninterruptibly();
      } finally {
        end(false);
      }
    }

    /** Captures the closing thread and blocks until the fixture permits closure. */
    @Override
    protected void implCloseChannel() {
      closer.set(Thread.currentThread());
      closing.countDown();
      closeGate.acquireUninterruptibly();
    }
  }
}
