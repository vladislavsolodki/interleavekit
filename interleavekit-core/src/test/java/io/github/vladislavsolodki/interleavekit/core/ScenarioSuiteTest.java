package io.github.vladislavsolodki.interleavekit.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.vladislavsolodki.interleavekit.core.CheckpointExploration.Before;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import io.github.vladislavsolodki.interleavekit.core.ScenarioSuite.Case;
import io.github.vladislavsolodki.interleavekit.core.ScenarioSuite.Fixture;
import io.github.vladislavsolodki.interleavekit.core.ScenarioSuite.Limits;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Exercises fixture lifecycle, expected failures, bounded exploration, and replay validation. */
class ScenarioSuiteTest {
  private static final RunOptions OPTIONS = RunOptions.withTimeout(Duration.ofSeconds(2));
  private static final Limits LIMITS = new Limits(OPTIONS, Duration.ofSeconds(20), 100, 100, false);
  private static final Checkpoint BEFORE = new Checkpoint("payment", "before commit");
  private static final Checkpoint AFTER = new Checkpoint("payment", "after commit");
  private static final Case BASELINE = Case.baseline();

  /** Baseline and pre- and post-commit cases use isolated state and case-specific checks. */
  @Test
  void matrixRunsBaselineAndBothInjectionPointsOnFreshFixtures() {
    var opened = new AtomicInteger();
    var closed = new AtomicInteger();
    var suite =
        new ScenarioSuite(
            payment(new AtomicInteger()),
            budget -> {
              opened.incrementAndGet();
              var balance = new AtomicInteger();
              return new Fixture(
                  payment(balance),
                  List.of(
                      new NamedInvariant(
                          "committed exactly once", remaining -> assertEquals(1, balance.get())),
                      new NamedInvariant(
                          "nothing committed", remaining -> assertEquals(0, balance.get()))),
                  closed::incrementAndGet);
            });
    var baseline = new Case("baseline", null, null, List.of("committed exactly once"));
    var before = fault("before", BEFORE, "nothing committed");
    var after = fault("after", AFTER, "committed exactly once");
    var report = suite.matrix(List.of(baseline, before, after), LIMITS);
    report.assertVerified();
    assertEquals(3, report.passed());
    assertEquals(0, report.failed());
    assertTrue(report.fullyExecuted());
    assertEquals(3, opened.get());
    assertEquals(3, closed.get());
    assertNull(report.retained().getFirst().postFailureVerification());
    for (var result : report.retained().subList(1, 3)) {
      assertTrue(result.expectedFailureObserved());
      assertTrue(result.postFailureVerification().verified());
    }
    var plan = ReplayPlan.decode(report.retained().getLast().plan().encode());
    assertTrue(suite.replay(plan, after).verified());
    assertEquals(4, closed.get());
    assertThrows(IllegalArgumentException.class, () -> suite.replay(plan, before));
  }

  /** An unrelated exception of the expected type cannot stand in for the injected instance. */
  @Test
  void sameExceptionTypeDoesNotSatisfyExpectedInjection() {
    var original = new IllegalStateException("from the application");
    var definition =
        Scenario.named("failure")
            .participant(
                "payment",
                context -> {
                  throw original;
                })
            .releaseInOrder(BEFORE)
            .build();
    var suite = new ScenarioSuite(definition, budget -> fixture(definition));
    var reusedException = new Case("before", BEFORE, () -> original, List.of("valid"));
    var report =
        suite.matrix(
            List.of(reusedException, BASELINE),
            new Limits(OPTIONS, Duration.ofSeconds(8), 10, 1, true));
    var failure = report.retained().getFirst();
    assertEquals(1, report.executed());
    assertEquals(ScenarioSuite.Stop.FAILURE, report.stop());
    assertFalse(failure.expectedFailureObserved());
    assertSame(original, failure.execution().cause());
    assertNull(failure.postFailureVerification());
  }

  /** A failed teardown has its own result and prevents later fixture acquisition. */
  @Test
  void cleanupFailureIsSeparateAndStopsTheMatrix() {
    var business = new IllegalArgumentException("business");
    var cleanup = new IllegalStateException("cleanup");
    var definition =
        Scenario.named("fixture")
            .participant(
                "job",
                context -> {
                  throw business;
                })
            .build();
    var suite =
        new ScenarioSuite(
            definition,
            budget ->
                new Fixture(
                    definition,
                    List.of(new NamedInvariant("valid", left -> fail())),
                    () -> {
                      throw cleanup;
                    }));
    var report = suite.matrix(List.of(BASELINE, new Case("again", null, null, List.of())), LIMITS);
    assertEquals(ScenarioSuite.Stop.UNSAFE_CLEANUP, report.stop());
    var result = report.retained().getFirst();
    assertSame(business, result.execution().cause());
    assertSame(cleanup, result.teardown().cause());
    assertFalse(result.cleanupComplete());
  }

  /** Fixture opening and binding failures are reported separately from application execution. */
  @Test
  void preparationFailuresAndInvalidFixtureBindingsAreReported() {
    var definition = payment(new AtomicInteger());
    var expected = new IllegalStateException("setup");
    var failed =
        new ScenarioSuite(
            definition,
            budget -> {
              throw expected;
            });
    var result = failed.matrix(List.of(BASELINE), LIMITS).retained().getFirst();
    assertSame(expected, result.setup().cause());
    assertNull(result.execution());
    assertNull(result.teardown());

    var closed = new AtomicInteger();
    var different = Scenario.named("different").participant("worker", context -> {}).build();
    var wrong =
        new ScenarioSuite(
            definition,
            budget ->
                new Fixture(
                    different,
                    List.of(new NamedInvariant("valid", left -> fail())),
                    closed::incrementAndGet));
    var invalid = wrong.matrix(List.of(BASELINE), LIMITS).retained().getFirst();
    assertInstanceOf(IllegalArgumentException.class, invalid.setup().cause());
    assertEquals(1, closed.get());

    var missing = new ScenarioSuite(definition, budget -> fixture(definition));
    var unknown = new Case("unknown", null, null, List.of("missing"));
    assertInstanceOf(
        IllegalArgumentException.class,
        missing.matrix(List.of(unknown), LIMITS).retained().getFirst().setup().cause());
  }

  /** An active callback prevents verification, unsafe fixture closure, and subsequent cases. */
  @Test
  void liveParticipantsPreventOracleCleanupAndLaterCases() throws Exception {
    var worker = new AtomicReference<Thread>();
    var release = new CountDownLatch(1);
    var definition =
        Scenario.named("blocked")
            .participant(
                "worker",
                context -> {
                  worker.set(Thread.currentThread());
                  boolean stopped = false;
                  while (!stopped) {
                    try {
                      release.await();
                      stopped = true;
                    } catch (InterruptedException ignored) {
                      assertEquals(1, release.getCount());
                    }
                  }
                })
            .build();
    var opened = new AtomicInteger();
    var closed = new AtomicInteger();
    var suite =
        new ScenarioSuite(
            definition,
            budget -> {
              opened.incrementAndGet();
              return new Fixture(
                  definition,
                  List.of(new NamedInvariant("valid", left -> fail())),
                  closed::incrementAndGet);
            });
    var options = new RunOptions(Duration.ofMillis(500), Duration.ofMillis(100), 64);
    try {
      var report =
          suite.matrix(
              List.of(BASELINE, new Case("again", null, null, List.of())),
              new Limits(options, Duration.ofSeconds(6), 10, 10, false));
      assertEquals(ScenarioSuite.Stop.UNSAFE_CLEANUP, report.stop());
      assertEquals(1, opened.get());
      assertEquals(0, closed.get());
      assertNotNull(worker.get());
    } finally {
      release.countDown();
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** Setup that outlives its cleanup deadline keeps the fixture open and stops later cases. */
  @Test
  void liveFixtureSetupPreventsTeardownAndLaterCases() throws Exception {
    var worker = new AtomicReference<Thread>();
    var releaseSetup = new Semaphore(0);
    var opened = new AtomicInteger();
    var closed = new AtomicInteger();
    var definition = payment(new AtomicInteger());
    var suite =
        new ScenarioSuite(
            definition,
            budget -> {
              opened.incrementAndGet();
              return new Fixture(
                  definition,
                  List.of(new NamedInvariant("valid", left -> {})),
                  closed::incrementAndGet);
            });
    // The failure factory runs during setup after the fixture has been acquired.
    var blocked =
        new Case(
            "blocked setup",
            BEFORE,
            () -> {
              worker.set(Thread.currentThread());
              releaseSetup.acquireUninterruptibly();
              return new IllegalStateException("injected failure");
            },
            List.of());
    var options = new RunOptions(Duration.ofSeconds(1), Duration.ofMillis(100), 64);
    try {
      var report =
          suite.matrix(
              List.of(blocked, BASELINE),
              new Limits(options, Duration.ofSeconds(10), 10, 10, false));
      assertEquals(ScenarioSuite.Stop.UNSAFE_CLEANUP, report.stop());
      assertEquals(1, report.executed());
      assertEquals(1, opened.get());
      assertEquals(0, closed.get());
      var result = report.retained().getFirst();
      assertEquals(ScenarioResult.Outcome.TIMEOUT, result.setup().outcome());
      assertFalse(result.setup().cleanupComplete());
      assertNull(result.execution());
      assertNull(result.teardown());
      assertNotNull(worker.get());
      assertTrue(worker.get().isAlive());
    } finally {
      releaseSetup.release();
      if (worker.get() != null) {
        assertTrue(worker.get().join(Duration.ofSeconds(2)));
      }
    }
  }

  /** A failure replaces successful detail at capacity, independently of the trial cap. */
  @Test
  void retentionKeepsTheFirstFailureAndReportsExecutionLimits() {
    var definition = payment(new AtomicInteger());
    var suite = new ScenarioSuite(definition, budget -> fixture(payment(new AtomicInteger())));
    var missing = new Case("wrong oracle", null, null, List.of("missing"));
    var report =
        suite.matrix(
            List.of(BASELINE, missing, fault("after", AFTER, "valid")),
            new Limits(OPTIONS, Duration.ofSeconds(10), 2, 1, false));
    assertEquals(ScenarioSuite.Stop.EXECUTION_LIMIT, report.stop());
    assertThrows(AssertionError.class, report::assertVerified);
    assertEquals(1, report.failed());
    assertEquals("wrong oracle", report.retained().getFirst().plan().caseId());
    assertFalse(report.fullyExecuted());
  }

  /** Exploration finds an unsafe stock ordering and reproduces it from a serialized plan. */
  @Test
  void exploresUnspecifiedInventoryRacesAndReplaysTheFailingOrder() {
    var definition = inventory(new AtomicInteger(1));
    var suite =
        new ScenarioSuite(
            definition,
            budget -> {
              var units = new AtomicInteger(1);
              return new Fixture(
                  inventory(units),
                  List.of(
                      new NamedInvariant(
                          "inventory remains nonnegative", left -> assertTrue(units.get() >= 0))),
                  () -> {});
            });
    var report =
        suite.explore(List.of(), new CheckpointExploration.Limits(70, 2_000, 77), BASELINE, LIMITS);
    assertEquals(70, report.executed());
    assertTrue(report.fullyExecuted());
    assertTrue(report.passed() > 0);
    var failure =
        report.retained().stream()
            .filter(result -> !result.verified())
            .filter(result -> bothReadBeforeEitherWrite(result.plan().order()))
            .findFirst()
            .orElseThrow();
    var plan = ReplayPlan.decode(failure.plan().encode());
    assertEquals(failure.plan(), plan);
    assertEquals(77L, plan.seed());
    var replayed = suite.replay(plan, BASELINE);
    var cause = assertInstanceOf(NamedInvariant.Failure.class, replayed.execution().cause());
    assertEquals("inventory remains nonnegative", cause.invariant());
    assertTrue(cause.assertionFailed());
    assertEquals(released(failure.execution()), released(replayed.execution()));
  }

  /** Generation separates occurrences, enforces extra prerequisites, and reports truncation. */
  @Test
  void planGenerationHonorsConstraintsOccurrencesAndLimits() {
    var a1 = new Checkpoint("a", "step");
    var a2 = new Checkpoint("a", "step", 2);
    var b1 = new Checkpoint("b", "step");
    var definition =
        Scenario.named("constraints")
            .participant("a", context -> {})
            .participant("b", context -> {})
            .releaseInOrder(a1, a2, b1)
            .build();
    var limits = new CheckpointExploration.Limits(10, 100, 19);
    var before = List.of(new Before(a1, b1), new Before(a1, b1));
    var plans = CheckpointExploration.generate(definition, before, limits);
    assertEquals(plans, CheckpointExploration.generate(definition, before, limits));
    assertEquals(
        new HashSet<>(List.of(List.of(a1, a2, b1), List.of(a1, b1, a2))),
        new HashSet<>(plans.orders()));
    assertEquals(
        CheckpointExploration.Stop.PLAN_LIMIT,
        CheckpointExploration.generate(
                definition, before, new CheckpointExploration.Limits(1, 100, 19))
            .stop());
    assertEquals(
        CheckpointExploration.Stop.STATE_LIMIT,
        CheckpointExploration.generate(
                definition, before, new CheckpointExploration.Limits(10, 1, 19))
            .stop());
    var cycle = List.of(new Before(a2, a1));
    var unknown = List.of(new Before(b1, BEFORE));
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointExploration.generate(definition, cycle, limits));
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointExploration.generate(definition, unknown, limits));
    assertThrows(
        IllegalArgumentException.class, () -> new CheckpointExploration.Limits(0, 100, 19));
  }

  /** An incompatible plan is rejected before the fixture factory can allocate resources. */
  @Test
  void replayRejectsTamperingBeforeOpeningAResource() {
    var definition = payment(new AtomicInteger());
    var opened = new AtomicInteger();
    var suite =
        new ScenarioSuite(
            definition,
            budget -> {
              opened.incrementAndGet();
              return fixture(payment(new AtomicInteger()));
            });
    var plan = suite.matrix(List.of(BASELINE), LIMITS).retained().getFirst().plan();
    assertEquals(plan, ReplayPlan.decode(plan.encode()));
    assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode("!"));
    String oversized = "x".repeat(500_000);
    assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode(oversized));
    assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode(""));
    String wrongVersion =
        Base64.getUrlEncoder().encodeToString(ByteBuffer.allocate(4).putInt(7).array());
    assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode(wrongVersion));
    byte[] original = Base64.getUrlDecoder().decode(plan.encode());
    byte[] trailing = java.util.Arrays.copyOf(original, original.length + 1);
    String extraData = Base64.getUrlEncoder().encodeToString(trailing);
    assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode(extraData));
    var reversed = order(plan, List.of(AFTER, BEFORE));
    var missing = order(plan, List.of(BEFORE));
    var unknown = order(plan, List.of(BEFORE, new Checkpoint("payment", "unknown")));
    assertThrows(IllegalArgumentException.class, () -> suite.replay(reversed, BASELINE));
    assertThrows(IllegalArgumentException.class, () -> suite.replay(missing, BASELINE));
    assertThrows(IllegalArgumentException.class, () -> suite.replay(unknown, BASELINE));
    assertEquals(1, opened.get());
  }

  /** Ordered verification preserves the name and original cause of the first failed rule. */
  @Test
  void namedInvariantsAreFailFastAndKeepOriginalCauses() {
    var cause = new IllegalStateException("unexpected verifier failure");
    var failed =
        new NamedInvariant(
            "available balance",
            budget -> {
              throw cause;
            });
    var ready = new NamedInvariant("later check", budget -> fail());
    var check = NamedInvariant.all(List.of(failed, ready));
    var failure = assertThrows(NamedInvariant.Failure.class, () -> check.verify(OPTIONS::timeout));
    assertSame(cause, failure.getCause());
    assertFalse(failure.assertionFailed());
    assertEquals("available balance", failure.invariant());
    assertThrows(TimeoutException.class, () -> failed.verify(() -> Duration.ZERO));
    var duplicates = List.of(failed, failed);
    assertThrows(IllegalArgumentException.class, () -> NamedInvariant.all(duplicates));
    var interrupted = new InterruptedException();
    var cancelled =
        new NamedInvariant(
            "cancelled",
            budget -> {
              throw interrupted;
            });
    assertSame(
        interrupted,
        assertThrows(InterruptedException.class, () -> cancelled.verify(OPTIONS::timeout)));
  }

  /** Invalid limits and case definitions fail without invoking fixture setup. */
  @Test
  void validatesMatrixLimitsAndCaseDefinitionsBeforeOpeningFixtures() {
    var definition = payment(new AtomicInteger());
    var suite = new ScenarioSuite(definition, budget -> fail());
    List<Case> empty = List.of();
    var excess = java.util.Collections.nCopies(513, BASELINE);
    var duplicates = List.of(BASELINE, BASELINE);
    var unknown = List.of(fault("unknown", new Checkpoint("payment", "unknown"), "valid"));
    assertThrows(IllegalArgumentException.class, () -> suite.matrix(empty, LIMITS));
    assertThrows(IllegalArgumentException.class, () -> suite.matrix(excess, LIMITS));
    assertThrows(IllegalArgumentException.class, () -> suite.matrix(duplicates, LIMITS));
    assertThrows(IllegalArgumentException.class, () -> suite.matrix(unknown, LIMITS));
    List<String> noSelection = List.of();
    var duplicateSelection = List.of("valid", "valid");
    var excessiveSelection = java.util.Collections.nCopies(513, "valid");
    assertThrows(
        IllegalArgumentException.class,
        () -> new Case("missing factory", BEFORE, null, noSelection));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Case("duplicate", null, null, duplicateSelection));
    assertThrows(
        IllegalArgumentException.class, () -> new Case("too many", null, null, excessiveSelection));
    List<NamedInvariant> noInvariants = List.of();
    assertThrows(
        IllegalArgumentException.class, () -> new Fixture(definition, noInvariants, () -> {}));
    var second = Duration.ofSeconds(1);
    assertThrows(
        IllegalArgumentException.class, () -> new Limits(OPTIONS, Duration.ZERO, 1, 1, false));
    assertThrows(IllegalArgumentException.class, () -> new Limits(OPTIONS, second, 0, 1, false));
    assertThrows(IllegalArgumentException.class, () -> new Limits(OPTIONS, second, 513, 1, false));
    assertThrows(IllegalArgumentException.class, () -> new Limits(OPTIONS, second, 1, 0, false));
    assertThrows(IllegalArgumentException.class, () -> new Limits(OPTIONS, second, 1, 513, false));
    var excessive = new RunOptions(second, second, 4097);
    assertThrows(IllegalArgumentException.class, () -> new Limits(excessive, second, 1, 1, false));
  }

  /** Exhausted and interrupted runs never proceed to application work. */
  @Test
  void exhaustedOrInterruptedSuitesDoNotStartBusinessOperations() {
    var opened = new AtomicInteger();
    var definition = payment(new AtomicInteger());
    var suite =
        new ScenarioSuite(
            definition,
            budget -> {
              opened.incrementAndGet();
              return fixture(payment(new AtomicInteger()));
            });
    var expired =
        suite.matrix(List.of(BASELINE), new Limits(OPTIONS, Duration.ofNanos(1), 1, 1, false));
    assertEquals(0, expired.executed());
    assertEquals(ScenarioSuite.Stop.DEADLINE, expired.stop());
    var work = new CheckpointExploration.Limits(10, 100, 12);
    var shortRun = new Limits(OPTIONS, Duration.ofNanos(1), 1, 1, false);
    assertEquals(
        CheckpointExploration.Stop.DEADLINE,
        suite.explore(List.of(), work, BASELINE, shortRun).generationStop());
    Thread.currentThread().interrupt();
    try {
      var cancelled = suite.matrix(List.of(BASELINE), LIMITS);
      assertEquals(0, cancelled.executed());
      assertEquals(ScenarioSuite.Stop.CANCELLED, cancelled.stop());
      assertEquals(
          CheckpointExploration.Stop.CANCELLED,
          suite.explore(List.of(), work, BASELINE, LIMITS).generationStop());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertEquals(0, opened.get());
  }

  /** An expected fault must escape the participant and leave business state consistent. */
  @Test
  void expectedFaultMustEscapeAndLeaveTheNamedInvariantSatisfied() {
    String checkpointName = BEFORE.name();
    var ignored =
        Scenario.named("ignored fault")
            .participant(
                "payment",
                context ->
                    assertThrows(
                        IllegalStateException.class, () -> context.checkpoint(checkpointName)))
            .releaseInOrder(BEFORE)
            .build();
    var ignoredSuite = new ScenarioSuite(ignored, budget -> fixture(ignored));
    var testCase = fault("before", BEFORE, "valid");
    var result = ignoredSuite.matrix(List.of(testCase), LIMITS).retained().getFirst();
    assertTrue(result.execution().verified());
    assertFalse(result.expectedFailureObserved());
    assertFalse(result.verified());

    var definition = payment(new AtomicInteger());
    var oracle =
        new ScenarioSuite(
            definition,
            budget ->
                new Fixture(
                    payment(new AtomicInteger()),
                    List.of(new NamedInvariant("valid", left -> fail("unexpected business state"))),
                    () -> {}));
    var failed = oracle.matrix(List.of(testCase), LIMITS).retained().getFirst();
    assertTrue(failed.expectedFailureObserved());
    assertFalse(failed.verified());
    assertInstanceOf(NamedInvariant.Failure.class, failed.postFailureVerification().cause());
  }

  /**
   * A secondary worker failure blocks post-failure verification even after the expected injection.
   */
  @Test
  void skipsPostFailureVerificationAfterSecondaryWorkerFailure() {
    var waiting = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var injected = new IllegalStateException("expected injection");
    var secondary = new IllegalStateException("other worker failed during cancellation");
    var definition =
        Scenario.named("payment with another active worker")
            .participant(
                "payment",
                context -> {
                  waiting.await();
                  context.checkpoint(BEFORE.name());
                })
            .participant(
                "other",
                context -> {
                  waiting.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException cancelled) {
                    throw secondary;
                  }
                })
            .releaseInOrder(BEFORE)
            .build();
    var suite =
        new ScenarioSuite(
            definition,
            budget ->
                new Fixture(
                    definition,
                    List.of(new NamedInvariant("valid", left -> fail("Verification must not run"))),
                    () -> {}));
    var testCase = new Case("expected failure", BEFORE, () -> injected, List.of());
    try {
      var result = suite.matrix(List.of(testCase), LIMITS).retained().getFirst();
      assertTrue(result.expectedFailureObserved());
      assertSame(injected, result.execution().cause());
      assertEquals(List.of(secondary), result.execution().secondaryFailures());
      assertTrue(result.execution().cleanupComplete());
      assertNull(result.postFailureVerification());
      assertTrue(result.teardown().verified());
      assertFalse(result.verified());
    } finally {
      release.countDown();
    }
  }

  /** Replay validates structural metadata and obtains configured actions from caller callbacks. */
  @Test
  void verifiesReplayMetadataAndPreservesConfiguredActions() {
    var definition = payment(new AtomicInteger());
    var suite = new ScenarioSuite(definition, budget -> fixture(payment(new AtomicInteger())));
    var testCase = fault("before", BEFORE, "valid");
    var plan = suite.matrix(List.of(testCase), LIMITS).retained().getFirst().plan();
    var alteredCase = new Case("before", AFTER, IllegalStateException::new, List.of("valid"));
    assertThrows(IllegalArgumentException.class, () -> suite.replay(plan, alteredCase));
    var participants = plan.participants();
    var fingerprint = plan.fingerprint();
    var noParticipants = List.<String>of();
    var duplicates = List.of("payment", "payment");
    assertThrows(IllegalArgumentException.class, () -> withIdentity(plan, participants, "short"));
    assertThrows(
        IllegalArgumentException.class, () -> withIdentity(plan, noParticipants, fingerprint));
    assertThrows(IllegalArgumentException.class, () -> withIdentity(plan, duplicates, fingerprint));
    var repeated = List.of(BEFORE, BEFORE);
    var unknown = List.of(new Checkpoint("unknown", "phase"));
    var longName = List.of(new Checkpoint("payment", "p".repeat(257)));
    assertThrows(IllegalArgumentException.class, () -> order(plan, repeated));
    assertThrows(IllegalArgumentException.class, () -> order(plan, unknown));
    assertThrows(IllegalArgumentException.class, () -> order(plan, longName));
    var actions = new AtomicInteger();
    var configured =
        Scenario.named("configured")
            .participant("payment", context -> context.checkpoint(BEFORE.name()))
            .releaseInOrder(BEFORE)
            .atRelease(BEFORE, budget -> actions.incrementAndGet())
            .build();
    var configuredSuite = new ScenarioSuite(configured, budget -> fixture(configured));
    var requested = List.of(testCase);
    assertThrows(IllegalArgumentException.class, () -> configuredSuite.matrix(requested, LIMITS));
    assertEquals(1, configuredSuite.matrix(List.of(BASELINE), LIMITS).passed());
    assertEquals(1, actions.get());
  }

  /** Distinct checkpoint labels must stay distinct when fingerprinting replay action locations. */
  @Test
  void replayDistinguishesUnpairedSurrogatesInActionLocations() {
    var first = new Checkpoint("payment", "boundary " + (char) 0xd800);
    var second = new Checkpoint("payment", "boundary " + (char) 0xd801);
    var original = scenarioWithActionAt(first, second, first);
    var changed = scenarioWithActionAt(first, second, second);
    var suite = new ScenarioSuite(original, budget -> fixture(original));
    var report = suite.matrix(List.of(BASELINE), LIMITS);
    report.assertVerified();
    var plan = ReplayPlan.decode(report.retained().getFirst().plan().encode());
    assertTrue(suite.replay(plan, BASELINE).verified());

    var changedSuite = new ScenarioSuite(changed, budget -> fail("Unexpected fixture setup"));
    assertThrows(IllegalArgumentException.class, () -> changedSuite.replay(plan, BASELINE));
  }

  /**
   * Builds the same release sequence while varying where an action runs.
   *
   * @param first first checkpoint in the local sequence
   * @param second second checkpoint in the local sequence
   * @param actionAt checkpoint with a configured callback
   * @return definition with the selected action location
   */
  private static Scenario scenarioWithActionAt(
      Checkpoint first, Checkpoint second, Checkpoint actionAt) {
    return Scenario.named("payment")
        .participant(
            "payment",
            context -> {
              context.checkpoint(first.name());
              context.checkpoint(second.name());
            })
        .releaseInOrder(first, second)
        .atRelease(actionAt, budget -> {})
        .build();
  }

  /** Models beyond the supported checkpoint capacity fail before enumeration. */
  @Test
  void rejectsOversizedExplorationModels() {
    var builder = Scenario.named("too large").participant("p", context -> {});
    for (int occurrence = 1; occurrence <= 129; occurrence++) {
      builder.releaseInOrder(new Checkpoint("p", "repeat", occurrence));
    }
    var generation = new CheckpointExploration.Limits(1, 2, 0);
    var large = builder.build();
    List<Before> noConstraints = List.of();
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointExploration.generate(large, noConstraints, generation));
    var excessive = java.util.Collections.nCopies(16385, new Before(BEFORE, AFTER));
    var definition = payment(new AtomicInteger());
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointExploration.generate(definition, excessive, generation));
    assertThrows(IllegalArgumentException.class, () -> new CheckpointExploration.Limits(513, 1, 0));
    assertThrows(
        IllegalArgumentException.class, () -> new CheckpointExploration.Limits(1, 1_000_001, 0));
  }

  /** Malformed serialized counts cannot drive collection allocation during decoding. */
  @Test
  void rejectsMalformedReplayCollectionCountsBeforeAllocation() {
    for (int count : List.of(-1, 129)) {
      byte[] payload =
          ByteBuffer.allocate(14)
              .putInt(1)
              .putShort((short) 1)
              .put((byte) 'a')
              .putShort((short) 1)
              .put((byte) 'b')
              .putInt(count)
              .array();
      String encoded = Base64.getUrlEncoder().encodeToString(payload);
      var failure = assertThrows(IllegalArgumentException.class, () -> ReplayPlan.decode(encoded));
      assertEquals("Invalid replay collection size", failure.getMessage());
    }
  }

  /** Substitutes participants and fingerprint to exercise replay identity validation. */
  private static ReplayPlan withIdentity(
      ReplayPlan plan, List<String> participants, String fingerprint) {
    return new ReplayPlan(
        plan.scenario(),
        fingerprint,
        participants,
        plan.order(),
        plan.caseId(),
        plan.expectation(),
        plan.seed(),
        plan.options());
  }

  /** Keeps the replay metadata while substituting a candidate release sequence. */
  private static ReplayPlan order(ReplayPlan plan, List<Checkpoint> order) {
    return new ReplayPlan(
        plan.scenario(),
        plan.fingerprint(),
        plan.participants(),
        order,
        plan.caseId(),
        plan.expectation(),
        plan.seed(),
        plan.options());
  }

  /** Binds a scenario to a minimal fixture for structural and lifecycle tests. */
  private static Fixture fixture(Scenario scenario) {
    return new Fixture(scenario, List.of(new NamedInvariant("valid", left -> {})), () -> {});
  }

  /** Defines an injection with one named post-failure check selected by the test. */
  private static Case fault(String id, Checkpoint point, String invariant) {
    return new Case(id, point, IllegalStateException::new, List.of(invariant));
  }

  /** Binds a payment with checkpoints on both sides of its balance update. */
  private static Scenario payment(AtomicInteger balance) {
    return Scenario.named("record one payment")
        .participant(
            "payment",
            context -> {
              context.checkpoint(BEFORE.name());
              balance.incrementAndGet();
              context.checkpoint(AFTER.name());
            })
        .releaseInOrder(BEFORE, AFTER)
        .build();
  }

  /** Models two reservations that can share a stale stock observation. */
  private static Scenario inventory(AtomicInteger units) {
    Scenario.Operation<Exception> reserve =
        context -> {
          context.checkpoint("start");
          int available = units.get();
          context.checkpoint("observed");
          context.checkpoint("write");
          if (available > 0) {
            units.decrementAndGet();
          }
          context.checkpoint("done");
        };
    var order = new ArrayList<Checkpoint>();
    for (String participant : List.of("first", "second")) {
      for (String phase : List.of("start", "observed", "write", "done")) {
        order.add(new Checkpoint(participant, phase));
      }
    }
    return Scenario.named("reserve remaining inventory")
        .participant("first", reserve)
        .participant("second", reserve)
        .releaseInOrder(order.toArray(Checkpoint[]::new))
        .build();
  }

  /** Identifies orders that let both participants observe stock before either may write. */
  private static boolean bothReadBeforeEitherWrite(List<Checkpoint> plan) {
    int lastRead =
        Math.max(
            plan.indexOf(new Checkpoint("first", "observed")),
            plan.indexOf(new Checkpoint("second", "observed")));
    int firstWrite =
        Math.min(
            plan.indexOf(new Checkpoint("first", "write")),
            plan.indexOf(new Checkpoint("second", "write")));
    return lastRead < firstWrite;
  }

  /** Extracts observed releases from a trace that also records arrivals and lifecycle events. */
  private static List<Checkpoint> released(ScenarioResult result) {
    return result.trace().stream()
        .filter(event -> event.type() == ScenarioResult.EventType.CHECKPOINT_RELEASED)
        .map(ScenarioResult.Event::checkpoint)
        .toList();
  }
}
