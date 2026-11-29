package io.github.vladislavsolodki.interleavekit.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** In-memory examples of coordinating a race and checking the resulting business state. */
class TenantRaceTest {
  private static final RunOptions OPTIONS = RunOptions.withTimeout(Duration.ofSeconds(5));

  /** Releasing both workers after the existence check exposes the duplicate-insert race. */
  @Test
  void detectsDuplicateTenants() {
    var tenants = new ConcurrentLinkedQueue<String>();
    Scenario scenario =
        race(context -> {
          boolean missing = !tenants.contains("acme");
          context.checkpoint("checked");
          context.checkpoint("write");
          if (missing) {
            tenants.add("acme");
          }
        });

    ScenarioAssertionError failure =
        assertThrows(
            ScenarioAssertionError.class,
            () -> scenario.assertVerified(OPTIONS, budget -> assertEquals(1, tenants.size())));
    assertEquals(ScenarioResult.Outcome.INVARIANT_VIOLATION, failure.result().outcome());
    assertEquals(2, tenants.size());
  }

  /** A single shared rendezvous reproduces the duplicate without a multi-step plan. */
  @Test
  void detectsDuplicateTenantsWithPlainJunitAndABarrier() throws Exception {
    var tenants = new ConcurrentLinkedQueue<String>();
    var checked = new CyclicBarrier(2);
    long deadline = System.nanoTime() + OPTIONS.timeout().toNanos();
    Callable<Void> create =
        () -> {
          boolean missing = !tenants.contains("acme");
          checked.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
          if (missing) {
            tenants.add("acme");
          }
          return null;
        };
    var workers = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
    try {
      var first = workers.submit(create);
      var second = workers.submit(create);
      first.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      second.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(1, TimeUnit.SECONDS));
    }
    assertEquals(2, tenants.size());
  }

  /** The same controlled race preserves uniqueness when insertion is atomic. */
  @Test
  void atomicInsertPreservesTenantUniqueness() {
    var tenants = new ConcurrentHashMap<String, String>();
    Scenario scenario =
        race(context -> {
          context.checkpoint("checked");
          context.checkpoint("write");
          tenants.putIfAbsent("acme", "Acme Corp");
        });

    scenario.assertVerified(OPTIONS, budget -> assertEquals(1, tenants.size()));
  }

  /** A split read and write loses one update under overlap, while atomic updates preserve both. */
  @Test
  void detectsLostUpdatesAndVerifiesAtomicUpdates() {
    for (boolean atomic : new boolean[] {false, true}) {
      var total = new AtomicInteger();
      Scenario scenario =
          race(context -> {
            int previous = total.get();
            context.checkpoint("checked");
            context.checkpoint("write");
            if (atomic) {
              total.incrementAndGet();
            } else {
              total.set(previous + 1);
            }
          });
      ScenarioResult result = scenario.run(OPTIONS, budget -> assertEquals(2, total.get()));
      assertEquals(atomic ? 2 : 1, total.get());
      assertEquals(atomic, result.verified());
    }
  }

  /** Runs two workers through the same vulnerable boundary before allowing either to advance. */
  private static Scenario race(Scenario.Operation create) {
    return Scenario.named("create the same tenant")
        .participant("first", create)
        .participant("second", create)
        .releaseInOrder(
            new Checkpoint("first", "checked"),
            new Checkpoint("second", "checked"),
            new Checkpoint("first", "write"),
            new Checkpoint("second", "write"))
        .build();
  }
}
