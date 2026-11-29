package io.github.vladislavsolodki.interleavekit.core;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/** Bounded enumeration of release orders that preserve participant order and extra constraints. */
public final class CheckpointExploration {
  static final int MAX_CHECKPOINTS = 128;
  private static final int MAX_PLANS = 512;
  private static final int MAX_STATES = 1_000_000;

  /** Prevents instantiation of the plan generator utility. */
  private CheckpointExploration() {}

  /**
   * Requires one checkpoint release to precede another.
   *
   * @param earlier prerequisite checkpoint identity
   * @param later dependent checkpoint identity
   */
  public record Before(Checkpoint earlier, Checkpoint later) {
    /**
     * Declares an edge whose membership and acyclicity are checked during generation.
     *
     * @param earlier nonnull prerequisite checkpoint
     * @param later nonnull dependent checkpoint
     */
    public Before {
      Objects.requireNonNull(earlier);
      Objects.requireNonNull(later);
    }
  }

  /**
   * Independent limits on enumeration and the seed for traversing ready checkpoints.
   *
   * @param plans maximum complete orders to keep
   * @param states maximum partial and complete states to visit
   * @param seed seed for traversal preference
   */
  public record Limits(int plans, int states, long seed) {
    /**
     * Validates the search bounds. Smaller limits may return an incomplete enumeration.
     *
     * @param plans complete-order limit from 1 through 512
     * @param states search-state limit from 1 through 1000000
     * @param seed seed for deterministic traversal preference
     * @throws IllegalArgumentException if either limit is outside its supported range
     */
    public Limits {
      bounded(plans, MAX_PLANS, "Plan count");
      bounded(states, MAX_STATES, "Search states");
    }

    /**
     * Enforces the supported positive interval for one search limit.
     *
     * @param value supplied limit
     * @param maximum inclusive upper bound
     * @param label diagnostic field name
     * @throws IllegalArgumentException if the value lies outside the interval
     */
    private static void bounded(int value, int maximum, String label) {
      if (value < 1 || value > maximum) {
        throw new IllegalArgumentException(label + " must be between 1 and " + maximum);
      }
    }
  }

  /** Reason generation returned its available plans. */
  public enum Stop {
    /** Every valid order in the declared model was enumerated. */
    COMPLETE,
    /** The maximum number of complete orders limited traversal. */
    PLAN_LIMIT,
    /** The maximum number of visited search states limited traversal. */
    STATE_LIMIT,
    /** The enclosing suite budget expired during generation. */
    DEADLINE,
    /** The generating thread was interrupted. */
    CANCELLED
  }

  /**
   * Immutable snapshot of a bounded traversal.
   *
   * @param seed traversal seed used for generation
   * @param orders complete orders discovered before stopping
   * @param statesVisited states examined during enumeration
   * @param stop reason generation stopped
   */
  public record Plans(long seed, List<List<Checkpoint>> orders, int statesVisited, Stop stop) {
    /**
     * Copies the outer and inner lists so search state cannot change the report.
     *
     * @param seed traversal seed
     * @param orders nonnull complete orders with nonnull checkpoint identities
     * @param statesVisited number of states examined
     * @param stop nonnull termination reason
     */
    public Plans {
      orders = orders.stream().map(List::copyOf).toList();
      Objects.requireNonNull(stop);
    }
  }

  /**
   * Enumerates legal release orders without starting workers. The seed selects traversal order and
   * does not provide uniform sampling. Interruption stops generation with a partial result.
   *
   * @param definition reference definition establishing each participant's local order
   * @param constraints extra prerequisite edges between declared checkpoints
   * @param limits plan and search-state bounds and the traversal seed
   * @return discovered orders and the termination reason
   * @throws IllegalArgumentException for an oversized, cyclic, or inconsistent model
   */
  public static Plans generate(Scenario definition, List<Before> constraints, Limits limits) {
    return generate(definition, constraints, limits, () -> false);
  }

  /**
   * Shares the traversal limits with an enclosing suite deadline.
   *
   * @param definition reference scenario
   * @param constraints additional prerequisite edges
   * @param limits plan and state caps and the seed
   * @param expired detects exhaustion of the enclosing budget
   * @return complete orders found before the traversal stopped
   * @throws IllegalArgumentException if the model is invalid or exceeds capacity
   */
  static Plans generate(
      Scenario definition, List<Before> constraints, Limits limits, BooleanSupplier expired) {
    List<Checkpoint> checkpoints = definition.releaseOrder();
    if (checkpoints.size() > MAX_CHECKPOINTS
        || constraints.size() > MAX_CHECKPOINTS * MAX_CHECKPOINTS) {
      throw new IllegalArgumentException("Checkpoint model exceeds exploration capacity");
    }
    var graph = new Dependencies(checkpoints, constraints);
    var search = new Search(checkpoints, graph, limits);
    search.visit(expired);
    return new Plans(limits.seed(), search.plans, search.visited, search.stop);
  }

  /** Graph of successor edges and each vertex's current prerequisite count. */
  private static final class Dependencies {
    private final List<Set<Integer>> following;
    private final int[] required;

    /**
     * Builds and validates participant-order and caller-declared prerequisites.
     *
     * @param checkpoints reference order defining each participant's sequence
     * @param constraints additional caller-declared edges
     * @throws IllegalArgumentException if an edge is invalid or creates a cycle
     */
    private Dependencies(List<Checkpoint> checkpoints, List<Before> constraints) {
      following =
          IntStream.range(0, checkpoints.size())
              .<Set<Integer>>mapToObj(index -> new LinkedHashSet<>())
              .toList();
      required = new int[checkpoints.size()];
      var byCheckpoint = new HashMap<Checkpoint, Integer>();
      var previous = new HashMap<String, Integer>();
      for (int index = 0; index < checkpoints.size(); index++) {
        Checkpoint checkpoint = checkpoints.get(index);
        byCheckpoint.put(checkpoint, index);
        Integer preceding = previous.put(checkpoint.participant(), index);
        if (preceding != null) {
          connect(preceding, index);
        }
      }
      for (Before constraint : constraints) {
        Integer earlier = byCheckpoint.get(constraint.earlier());
        Integer later = byCheckpoint.get(constraint.later());
        if (earlier == null || later == null) {
          throw new IllegalArgumentException("Unknown checkpoint in constraint: " + constraint);
        }
        connect(earlier, later);
      }
      validateAcyclic();
    }

    /**
     * Counts a prerequisite only when the corresponding edge is first inserted.
     *
     * @param earlier predecessor vertex index
     * @param later successor vertex index
     */
    private void connect(int earlier, int later) {
      if (following.get(earlier).add(later)) {
        required[later]++;
      }
    }

    /**
     * Checks topological reachability on a copy of the graph's prerequisite counts.
     *
     * @throws IllegalArgumentException if the prerequisite graph has a cycle
     */
    private void validateAcyclic() {
      int[] pending = required.clone();
      var ready = new ArrayDeque<Integer>();
      for (int index = 0; index < pending.length; index++) {
        if (pending[index] == 0) {
          ready.add(index);
        }
      }
      int visited = 0;
      while (!ready.isEmpty()) {
        visited++;
        for (int dependent : following.get(ready.remove())) {
          if (--pending[dependent] == 0) {
            ready.add(dependent);
          }
        }
      }
      if (visited != pending.length) {
        throw new IllegalArgumentException("Checkpoint constraints contain a cycle");
      }
    }
  }

  /** Per-generation state for depth-first topological enumeration. */
  private static final class Search {
    private final List<Checkpoint> checkpoints;
    private final Dependencies graph;
    private final Limits limits;
    private final List<Integer> preference;
    private final boolean[] chosen;
    private final List<Checkpoint> path = new ArrayList<>();
    private final List<List<Checkpoint>> plans = new ArrayList<>();
    private int visited;
    private Stop stop = Stop.COMPLETE;

    /**
     * Initializes traversal using one seeded preference across ready vertices.
     *
     * @param checkpoints identities indexed by the graph
     * @param graph validated and privately owned dependency graph
     * @param limits traversal and storage budgets
     */
    private Search(List<Checkpoint> checkpoints, Dependencies graph, Limits limits) {
      this.checkpoints = checkpoints;
      this.graph = graph;
      this.limits = limits;
      this.chosen = new boolean[checkpoints.size()];
      this.preference = new ArrayList<>(IntStream.range(0, checkpoints.size()).boxed().toList());
      Collections.shuffle(preference, new Random(limits.seed()));
    }

    /**
     * Visits the current prefix, checking cancellation and bounds before extending it.
     *
     * @param expired enclosing suite deadline check
     */
    private void visit(BooleanSupplier expired) {
      if (Thread.currentThread().isInterrupted()) {
        stop = Stop.CANCELLED;
        return;
      }
      if (expired.getAsBoolean()) {
        stop = Stop.DEADLINE;
        return;
      }
      if (visited == limits.states()) {
        stop = Stop.STATE_LIMIT;
        return;
      }
      visited++;
      if (path.size() == checkpoints.size()) {
        if (plans.size() == limits.plans()) {
          stop = Stop.PLAN_LIMIT;
        } else {
          plans.add(List.copyOf(path));
        }
        return;
      }
      for (int index : preference) {
        if (!chosen[index] && graph.required[index] == 0) {
          choose(index, expired);
          if (stop != Stop.COMPLETE) {
            return;
          }
        }
      }
    }

    /**
     * Explores one ready successor and restores the prerequisite counts when backtracking.
     *
     * @param index vertex to append to the current prefix
     * @param expired enclosing suite deadline check
     */
    private void choose(int index, BooleanSupplier expired) {
      chosen[index] = true;
      path.add(checkpoints.get(index));
      graph.following.get(index).forEach(dependent -> graph.required[dependent]--);
      visit(expired);
      graph.following.get(index).forEach(dependent -> graph.required[dependent]++);
      path.removeLast();
      chosen[index] = false;
    }
  }
}
