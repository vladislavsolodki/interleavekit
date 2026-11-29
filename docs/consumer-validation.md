# Independent consumer validation

A synthetic Spring Boot application exercised all three InterleaveKit 1.0.0 modules as test dependencies. It used PostgreSQL for committed state and Kafka for publishing, redelivery, and offset acknowledgement. Deliberately defective variants showed whether the tests could detect violations. [Recorded measurements and artifact fingerprints](assets/consumer-evidence.json)

## Business rules exercised

Checkout claims each request key with a database uniqueness constraint. It decrements stock conditionally and writes the reservation, order, and outbox row in one transaction. Cancellation restores stock only when it transitions a reserved order to cancelled. Payment processing uses an event ID to guard the database effect. The relay publishes pending events and marks them sent after broker acknowledgement.

| Test | What it observed |
| --- | --- |
| Two checkouts for one unit | A split stock read and write allowed two committed orders. The conditional decrement allowed one order and one outbox row. |
| Three requests with the same key | Bypassing the uniqueness claim allowed three orders. The guarded operation returned the same order ID to all three callers. |
| Concurrent cancellations | The defective operation restored stock twice. The guarded state transition restored it once. |
| Order and outbox failure matrix | Autocommit violated `stock-rolled-back` in four pre-commit cases. The transactional implementation passed all six cases, including the baseline and the failure after commit. |
| Payment transaction and offset matrix | The guarded receiver produced the expected database effects and committed offsets in all four cases. |
| Kafka redelivery | Reading the same topic, partition, and offset twice produced two effects without the idempotency guard and one effect with it. |
| Duplicate payment publication | Two records carrying the same payment ID at different offsets produced one effect with the guard. |
| Outbox retry after broker acknowledgement | The retry published the pending event at a new offset and marked the entry sent. A later relay call published nothing. |

The redelivery case committed the database transaction, closed the first consumer, then observed a failed offset commit. A replacement consumer in the same group received the original record. The outbox retry produced a second broker record for the same logical event. The application enforces idempotency through its event identity and transactional database guard. [Adapter contracts](adapters.md)

## Checkpoint exploration and replay

The inventory scenario declared four checkpoints per participant. The generator used seed 41 and caps of 80 plans and 400 search states. Both test styles ran the same 70 checkpoint orders. InterleaveKit detected 53 invariant violations in the defective checkout and verified all 70 orders in the corrected implementation. The conventional harness detected 57 violations in the recorded Java 21 run and 58 in a repeat run. Orders that leave work between releases unconstrained can vary across runs.

One failing order held both writes until both reads had reached their checkpoints. The exported plan reproduced the named violation in 12 of 12 attempts on each tested JDK, using fresh fixtures for every replay. [Replay format](suites.md#replay-format-version-1)

## Coordination code and timings

The comparison covered a single rendezvous, one staged transaction failure, a six-case failure matrix, and bounded exploration with replay. Both styles shared the application operations, fixtures, and assertions. The conventional harness used a barrier for the rendezvous and used latches, futures, and an executor for ordered releases and bounded shutdown. The InterleaveKit tests declared checkpoint orders, failure cases, and invariant checks. A single rendezvous can be expressed directly with `CyclicBarrier`.

| Coordination code | Nonblank Java lines |
| --- | ---: |
| Conventional JUnit and JDK harness | 169 |
| InterleaveKit harness | 106 |
| Reduction | 37.3% |

The counts include coordination-specific helpers and exclude imports, package declarations, blank lines, and the shared fixture and assertion code. Both styles retain ownership of the same application resources. [Measurement values](assets/consumer-evidence.json)

Timing covered the corrected inventory scenario with the same eight releases and invariant. Each style ran five warm-ups and 24 measured trials in alternating order. The interval began after schema setup and included coordination, SQL, verification, and worker termination. Container startup and fixture teardown fell outside the interval. The median averages the two central observations, and the 95th percentile uses nearest rank. These are workload-specific measurements from runs on an Intel Core i7-14700K with 28 visible logical processors.

| Azul Zulu runtime | Conventional median / p95 | InterleaveKit median / p95 | Container startup |
| --- | ---: | ---: | ---: |
| 21.0.13.1 | 5.56 / 7.46 ms | 6.96 / 8.70 ms | 5.95 s |
| 25.0.5.1 | 5.55 / 6.51 ms | 6.93 / 8.70 ms | 5.38 s |

## Apply the same test patterns

Place checkpoint hooks at application boundaries such as stock reads, transaction commits, and offset commits. Bind a fresh fixture to each case and choose an invariant that matches the boundary. A pre-commit failure can check rollback, while a post-commit failure can check that the durable state supports a retry. The application owns transactions, clients, and I/O deadlines. InterleaveKit coordinates test workers and reports outcomes.

The repository contains executable patterns for [in-memory scenarios](core.md#first-scenario), [exploration and replay](../interleavekit-core/src/test/java/io/github/vladislavsolodki/interleavekit/core/ScenarioSuiteTest.java), [database failures](../interleavekit-jdbc/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/jdbc/PostgreSqlTest.java), and [Kafka delivery](../interleavekit-kafka/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/kafka/KafkaDeliveryTest.java).
