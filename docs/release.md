# API compatibility

InterleaveKit follows [Semantic Versioning](https://semver.org/). This policy covers the public Java API and the documented behavior of checkpoints, fixtures, verification, and replay.

## API policy

The [1.0.0 API baseline](api-1.0.0.txt) records the public classes, methods, and JVM descriptors of the three modules. The [core contract](core.md), [suite contract](suites.md), and [adapter contracts](adapters.md) describe behavior that signatures alone cannot capture. Package-private execution types are internal.

- **Patch releases** correct defects while preserving the public contract.
- **Minor releases** may add compatible APIs and deprecate existing ones. A deprecation identifies its replacement when one exists.
- **Major releases** may introduce incompatible changes to source, binary, or documented behavioral contracts. The [changelog](../CHANGELOG.md) describes changes that require consumers to adapt.

Replay plans use an independent format version. A supported version describes the plan's encoding. Execution still requires a compatible scenario definition and caller-supplied case and callbacks. [Replay format](suites.md#replay-format-version-1)

## Compatibility checks

`verifyApi` compares the compiled module JARs against the API baseline. The compatibility suite runs on Java 21 to exercise the minimum supported runtime. Behavior tests cover checkpoint ordering, failure handling, and resource ownership. Artifact checks verify Java 21 bytecode, dependency metadata, licenses, sources, and generated Javadoc. [Verification](verification.md)
