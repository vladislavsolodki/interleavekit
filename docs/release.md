# Releases

## Preparing a Maven Central release

`-PreleaseCandidate` selects the stable version in the root Gradle build. Ordinary builds use the snapshot version. Before publication, test the staged artifacts in `build/verification-repository/release` with Maven and Gradle on Java 21. Run the [local verification and SonarQube checks](verification.md).

The [CI workflow](../.github/workflows/ci.yml) verifies both publications and submits the dependency graph for pushes to `main`. Wait for a successful CI run on the final release commit on `origin/main`. Check that `full`, `compatibility`, and `dependency-submission` each succeeded, then copy the full commit SHA from that run.

Check Maven Central for all three release coordinates before generating the bundle. The public fingerprint in the command identifies the `1.0.0` release signing key. The public key is available from `keyserver.ubuntu.com`. Run from a clean checkout of the CI-verified commit in a terminal with Azul Zulu 25, Python 3, and GnuPG available. Keep the private key in local GnuPG and enter the passphrase through pinentry.

```bash
(
  set -euo pipefail
  read -r -p 'Full commit SHA from the successful CI run: ' release_commit
  git fetch origin refs/heads/main:refs/remotes/origin/main
  if [[ "$release_commit" != "$(git rev-parse --verify refs/remotes/origin/main)" ]]; then
    printf '%s\n' 'The CI commit must match the fetched origin/main.' >&2
    exit 1
  fi
  GPG_TTY=$(tty)
  export GPG_TTY
  python3 scripts/release-bundle.py "$release_commit" 3B52D64E935D1AC98C6EA50D67640D01B5792C1B
)
```

The script builds from two fresh copies of the commit's source archive and verifies both unsigned publications with strict dependency verification and Gradle build caching disabled. It requires byte-for-byte equality for every POM, Gradle module descriptor, binary JAR, sources JAR, and Javadoc JAR before signing. The resulting `build/release/interleavekit-1.0.0-<commit>.zip` contains all three modules in Maven repository layout, detached signatures, and checksums. The script prints the ZIP's SHA-256 digest.

Upload the ZIP to the Central Publisher Portal for manual validation and publication when authorized. Create the release tag at the same commit used to generate the bundle when authorized.

## Verifying the published release

Download the artifacts and their signatures and checksums from Maven Central. Compare the artifacts with the signed bundle and verify the signatures against the public release key. On Java 21, test Maven and Gradle consumers with fresh dependency caches using the standard [installation instructions](../README.md#installation).

The published 1.0.0 POMs name `v1.0.0` as the SCM tag. That tag must point to `9626af803d75d17d431d87a30ff18003cd21c6a8`, the commit used to generate the signed bundle. Use the [1.0.0 changelog entry](../CHANGELOG.md#100) as the GitHub release notes.

## API compatibility

InterleaveKit follows [Semantic Versioning](https://semver.org/). This policy covers the public Java API and the documented behavior of checkpoints, fixtures, verification, and replay.

## API policy

The [1.0.0 API baseline](api-1.0.0.txt) records the public classes, methods, and JVM descriptors of the three modules. The [core contract](core.md), [suite contract](suites.md), and [adapter contracts](adapters.md) describe behavior that signatures alone cannot capture. Package-private execution types are internal.

- **Patch releases** correct defects while preserving the public contract.
- **Minor releases** may add compatible APIs and deprecate existing ones. A deprecation identifies its replacement when one exists.
- **Major releases** may introduce incompatible changes to source, binary, or documented behavioral contracts. The [changelog](../CHANGELOG.md) describes changes that require consumers to adapt.

Replay plans use an independent format version. A supported version describes the plan's encoding. Execution still requires a compatible scenario definition and caller-supplied case and callbacks. [Replay format](suites.md#replay-format-version-1)

## Compatibility checks

`verifyApi` compares the compiled module JARs against the API baseline. The compatibility suite runs on Java 21 to exercise the minimum supported runtime. Behavior tests cover checkpoint ordering, failure handling, and resource ownership. Artifact checks verify Java 21 bytecode, dependency metadata, licenses, sources, and generated Javadoc. [Verification](verification.md)
