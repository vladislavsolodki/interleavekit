# Changelog

## 1.0.0

First stable release of InterleaveKit for Java 21 and later, under the Apache License 2.0. The release includes `io.github.vladislavsolodki:interleavekit-core:1.0.0`, `io.github.vladislavsolodki:interleavekit-jdbc:1.0.0`, and `io.github.vladislavsolodki:interleavekit-kafka:1.0.0`.

- **Core scenarios.** Coordinate concurrent operations with named checkpoints and ordered releases. Check named business invariants and inspect the outcome, checkpoint trace, and worker cleanup status.
- **Failure testing.** Run failure-point matrices with fresh fixtures and assert the expected business state after an injected failure.
- **Exploration and replay.** Explore a bounded set of legal checkpoint orders, then save and replay an order against compatible fixtures.
- **JDBC adapter.** Verify committed state through a caller-owned data source with cardinality and value assertions.
- **Kafka adapter.** Publish duplicate logical events, poll records, and commit explicit offsets in tests of redelivery, idempotency, and outbox processing.

[API compatibility policy](docs/release.md#api-policy)
