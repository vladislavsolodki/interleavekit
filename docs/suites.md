# Scenario suites and replay

Use `Scenario` for one controlled run. Use `ScenarioSuite` to test several failure boundaries or checkpoint orders against fresh fixtures. A suite report holds the counts and case results. Each case result includes a replay plan for its requested order.

## Fixture ownership and named invariants

Construct a structural `Scenario` and a `ScenarioSuite` with that definition and a fixture factory. For each execution the factory opens fresh state, returns callbacks bound to that state, supplies named invariants, and registers resource cleanup. The scenario identifier, participant registration order, release plan, and configured action positions must match the definition. Callback code and captured data are supplied by the caller for each case.

A `NamedInvariant` wraps an ordinary Java, JUnit, or AssertJ assertion. `NamedInvariant.all` verifies in list order and stops at the first failure. `NamedInvariant.Failure` exposes the invariant name, whether the original cause was an assertion, and the original cause. Keep scenario, checkpoint, case, and invariant names structural and free of secrets and payloads.

The suite puts setup, participants, and verification under a shared per-case deadline, capped by the time remaining in the suite. Teardown uses a separate cleanup allowance. The engine waits for actual worker termination before post-failure verification or teardown. Incomplete termination suppresses both and stops further executions. A failed teardown is recorded independently and also stops the suite. The factory must clean up partially opened resources if it throws before handing the fixture back. Fixtures must support cross-thread ownership handoff. Thread-confined Kafka consumers can be created and closed inside the owning participant. Do not use a caller-thread `ThreadLocal` transaction for worker JDBC operations.

## Failure matrix

A `Case` declares an ID, an optional failure checkpoint and exception supplier, and invariant names. The empty invariant list selects all fixture invariants. Use `Case.baseline()` when the ordinary execution should verify all of them. For an injection case, the checkpoint must exist and be free of another configured action. Supply a new exception instance per trial. The engine requires the injection action to have run at that checkpoint and the exact exception to escape a participant. It then runs selected invariants only after successful worker cleanup. Failure by exception type alone cannot satisfy the case.

`ScenarioSuite.Limits` sets the per-case and overall budgets, execution and result retention caps, and fail-fast behavior. Reports show generated requests, executed, passed, and failed counts plus termination and generation reasons. Call `report.assertVerified()` to fail an ordinary test unless generation and execution completed and every requested trial passed. Inspect the retained case results for setup, execution, post-failure verification, and teardown. When capacity fills, a failed result can replace a retained success.

The transfer and outbox matrices run on PostgreSQL. The transfer checks rollback after the debit and durable balance after commit. The outbox checks that the business row and pending event are written atomically. [PostgreSQL examples](../interleavekit-jdbc/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/jdbc/PostgreSqlTest.java)

The delivery matrix runs against Kafka and PostgreSQL. It checks business state and the persisted consumer group offset after the baseline and after failures before the database commit, before the offset commit, and after the offset commit. The baseline and post-commit case check that two records for one logical event produce one effect. The outbox retry example interrupts the relay after Kafka acknowledges the send. A new relay reads the same pending entry and publishes it at a different offset. The consumer processes both records and applies one payment effect. The separate redelivery example restarts a consumer and checks that the broker returns the original offset. [Kafka examples](../interleavekit-kafka/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/kafka/KafkaDeliveryTest.java)

## Bounded exploration

The reference release plan defines each participant's local checkpoint order, including repeated occurrences. Add `CheckpointExploration.Before` constraints between occurrences to enforce business prerequisites. The generator validates its dependency graph and enumerates topological orders using a seeded preference for ready checkpoints. The seed selects traversal order. Sampling is neither independent nor uniform. A plan cap and a search-state cap limit generation. A separate execution cap and the suite deadline limit trials. The generation result distinguishes full enumeration, plan and state limits, deadline expiry, and cancellation. Even full enumeration describes orders of the declared checkpoints. Timing between releases and application synchronization still affect the work that runs.

An executable inventory example begins with a sequential reference order, automatically discovers a checkpoint order that over-reserves the final unit, exports the failed plan, and verifies the same released order on replay. See [ScenarioSuiteTest](../interleavekit-core/src/test/java/io/github/vladislavsolodki/interleavekit/core/ScenarioSuiteTest.java).

## Replay format version 1

`CaseResult.plan().encode()` returns URL-safe Base64 containing a versioned binary record. `ReplayPlan.decode` validates a maximum encoded size, count and label bounds, checkpoint identities, options, and format version. Replay checks the SHA-256 fingerprint of the scenario's structural definition, case identity, and expectation configuration before it opens a fixture. The plan stores participant IDs, requested release order, case identifier, seed when present, and run options. The caller supplies the matching case and callback definitions. Encode only synthetic identifiers and store execution observations separately. Serialization never contains application callbacks, exception objects, credentials, or fixture contents.

The exact requested releases can be replayed against compatible fixtures. External state, callback behavior, and timing between releases can differ. The format does not authenticate its sender. Review untrusted plans before running application operations. Keep replay input and any outcome trace under test-artifact access controls.
