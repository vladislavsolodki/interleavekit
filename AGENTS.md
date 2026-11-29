# InterleaveKit Engineering Guidelines

## Architecture and scope

- Maintain InterleaveKit as a Java library for checkpoint-controlled concurrency, failure matrices, bounded exploration, replayable execution plans, and business invariant verification.
- Preserve the core, Kafka, and JDBC module boundaries. Core must have zero external runtime dependencies, and JDBC must remain database-independent.
- Keep uninstrumented JVM scheduling, formal model checking, load testing, and production chaos engineering outside the product scope.
- Compile with Java release 21, use Java 25 for development, and verify compatibility on an actual Java 21 runtime.
- Preserve Gradle Kotlin DSL, toolchains, the version catalog, dependency locking, and artifact verification.

## Engineering standards

- Apply SOLID, KISS, YAGNI, DRY, separation of concerns, and composition over inheritance pragmatically.
- Prioritize correctness, security, reliability, simplicity, maintainability, performance, and API usability.
- Prefer standard Java capabilities over unnecessary dependencies, abstractions, interfaces, and design patterns.
- Use expressive names, focused methods, cohesive classes, immutable structures where appropriate, and explicit contracts.
- Validate inputs, preserve exception causes, and never silently swallow unexpected failures.
- Investigate root causes rather than applying speculative fixes. Remove confirmed dead code and unnecessary complexity.
- Preserve existing public API contracts and avoid unrelated changes.

## Concurrency and resource management

- Isolate mutable state per execution. Preserve checkpoint ordering, synchronization, visibility, and lifecycle guarantees.
- Use shared monotonic execution budgets and bounded cleanup. Preserve interruption semantics and verify actual worker termination.
- Respect caller-owned resources. Never execute application callbacks under internal coordination locks.
- Stop subsequent trials and avoid unsafe fixture teardown when workers remain active.
- Validate replay plans before opening fixtures and resolve executable callbacks exclusively from caller-provided definitions.
- Follow the contracts in [core.md](docs/core.md) and [suites.md](docs/suites.md).

## Code and documentation

- Use professional English throughout source code, comments, configuration, diagnostics, and documentation.
- Write meaningful Javadoc for every maintained, explicitly declared Java type, constructor, and method, including nested types, test classes, fixtures, and test methods.
- Document parameters, return values, exceptions, ownership, thread safety, and behavioral guarantees where applicable.
- Use targeted inline comments for non-obvious implementation decisions. Avoid redundant comments that merely describe obvious code.
- Keep the README concise, documentation accurate, and examples executable.
- Remove obsolete files, duplicated documentation, unused assets, and unnecessary configuration. Preserve required metadata and regression tests.

## Testing and verification

- Add meaningful regression tests for changed behavior and confirmed defects. Cover normal execution, failure paths, boundary conditions, and concurrency.
- Use real PostgreSQL 19 and Kafka instances for integration tests. Keep PostgreSQL-specific drivers and Testcontainers out of published consumer dependencies.
- Avoid arbitrary sleeps, flaky timing assumptions, excessive mocking, hidden test skips, and meaningless coverage tests.
- Require at least 90% applicable line and branch coverage per production module and in aggregate. Preserve all configured quality gates.
- Run `./scripts/verify.sh --quick` for focused verification and `./scripts/verify.sh --full` for complete verification.
- Fix underlying issues instead of weakening tests, disabling rules, manipulating metrics, or adding unjustified exclusions.
- Follow [verification.md](docs/verification.md).

## Security and dependencies

- Use stable, secure, compatible dependencies and tools. Verify versions, checksums, action pins, and image digests against trusted sources.
- Require zero known Java dependency vulnerabilities within the verified scope and complete security scans using current vulnerability information.
- Report upstream test-image vulnerabilities in full. Treat confirmed material infrastructure risks as blockers.
- Never expose credentials or sensitive data. Manage only project-owned resources and preserve unrelated infrastructure.

## Compatibility and releases

- Preserve the established public API baseline and documented source, binary, and behavioral compatibility.
- Follow semantic versioning, document breaking changes, and keep publication metadata and release notes consistent.
- Maintain reproducible builds and verify release artifacts against the intended source revision.
- Follow [release.md](docs/release.md).
- Do not commit, push, create tags, or publish artifacts or releases without explicit authorization.
- Report actual verification results, significant decisions, remaining limitations, and blockers. Never claim unverified work is complete.
