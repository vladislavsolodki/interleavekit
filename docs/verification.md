# Verification

InterleaveKit builds with the Gradle Wrapper on Azul Zulu 25 and targets Java 21. The compatibility suite runs on Azul Zulu 21. Consumer applications can use any Java 21 or later runtime supported by their dependencies.

## Automated checks

| Command | What it verifies |
| --- | --- |
| `./scripts/verify.sh --quick` | Formatting, compilation, and unit tests |
| `./scripts/verify.sh --full` | Full build and compatibility on both supported test runtimes |
| `./gradlew compatibilityCheck` | Unit tests for every module on Azul Zulu 21 |
| `./gradlew integrationTest` | Real PostgreSQL 19 and Kafka behavior |
| `./gradlew coverageReport` | Module and aggregate JaCoCo reports |
| `./gradlew coverageCheck` | At least 90% line and branch coverage for each module and the aggregate |
| `./gradlew verifyApi` | Public signatures and binary descriptors against the reviewed baseline |
| `./gradlew verifyPublication` | Packaged artifacts, metadata, scopes, and checksums |
| `./gradlew securityCheck` | Vulnerability checks for resolved dependencies and pinned test images |
| `./gradlew fullCheck` | Java 25 checks, including integration, coverage, artifacts, and security |
| `./gradlew sonarCheck` | Full verification, Java 21 compatibility, and SonarQube analysis |

Quick verification runs without containers. Full verification uses Bash, Python 3, both Azul toolchains, a supported container runtime, and the scanners used by `securityCheck`. The build keeps unit, integration, and compatibility results separate. Aggregate coverage is under `build/reports/jacoco/coverageReport`, and each module writes its report under `build/reports/jacoco/moduleCoverage`. See the [API compatibility policy](release.md) for the scope of signature and behavior checks.

## Integration tests

The database suite checks the PostgreSQL major version from server metadata. Kafka tests verify broker records, consumer offsets, and committed database effects. The harness runs pinned images in dedicated test networks and binds service ports to loopback. Tests use synthetic data and close the containers and networks they create. The ownership label `io.github.vladislavsolodki.interleavekit` scopes any cleanup after an interrupted run. [Test image pins](../gradle/test-images.properties)

## Dependency and image security

The build checks the CycloneDX inventory against resolved production, test, integration-test, and build dependencies. OSV-Scanner checks that inventory. Trivy uses current vulnerability data to check the pinned image variants and the digest-verified Ryuk executable. It inspects the unpacked binary without running it. Reports are written under `build/reports/security`.

Java dependency findings, stale or incomplete mandatory scans, and confirmed material infrastructure risks fail verification. Upstream test-image findings are reported by component and advisory. The review considers actual privileges, network exposure, and container API access. Record confirmed material risks and their evidence in the [infrastructure risk register](../gradle/infrastructure-risk.json).

When changing dependencies or images, review the resolved inventory and update the corresponding locks, verification metadata, or image digests. Check provenance against upstream checksums or signatures where available.

### GitHub dependency submission

The CI `dependency-submission` job runs on pushes to `main` and manual runs targeting `main`. It runs Gradle on Azul Zulu 25 with Azul Zulu 21 available, resolves the locked production, test, and build dependencies with strict verification, and submits the graph to GitHub. Only this job has `contents: write`. Submission failures fail the job. [CI workflow](../.github/workflows/ci.yml)

## SonarQube quality gate

`sonarAnalysis` uses the current compilation and merged coverage and verifies the analysis it submitted. The gate requires zero issues, review of all applicable hotspots, at least 90% coverage, and at most 3% duplication. Supply authorized scanner credentials through the environment and keep them out of source, logs, and reports.
