# Changelog

## 1.0.0

InterleaveKit’s first stable release supports Java 21 and later under the Apache License 2.0. Maven Central publishes `interleavekit-core`, `interleavekit-jdbc`, and `interleavekit-kafka` at version `1.0.0` under `io.github.vladislavsolodki`.

- **Core scenarios and failure matrices.** Coordinate concurrent operations with checkpoints, inject failures at selected boundaries, and check business invariants with fresh fixtures.
- **Exploration and replay.** Explore a bounded set of checkpoint orders and replay a saved order against a compatible fixture.
- **JDBC adapter.** Verify committed state through a caller-owned data source.
- **Kafka adapter.** Exercise duplicate delivery, redelivery, and explicit offset commits.

[Gradle and Maven installation](https://github.com/vladislavsolodki/interleavekit#installation) · [API compatibility policy](https://github.com/vladislavsolodki/interleavekit/blob/main/docs/release.md#api-policy)
