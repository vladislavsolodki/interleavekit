# InterleaveKit

**Discover concurrency bugs. Reproduce failures. Verify business invariants.**

InterleaveKit is a Java testing library for checking business rules when operations run concurrently, fail midway, or get retried. Control when operations proceed, explore different orders, and inject failures at critical points to see whether the application stays consistent. When a test exposes a bug, save the execution plan and replay it to verify the fix.

Java 21+ · Apache License 2.0

## Why InterleaveKit?

Two checkouts can both see the last item in stock before either reserves it. A test that simply starts both operations may miss that overlap. InterleaveKit lets you hold both checkouts after the stock read, then release their writes and check that only one order succeeds.

![Two customers see one item available, and both orders are incorrectly confirmed.](docs/assets/inventory-race-condition.png)

## What can you test?

These are business rules your tests can verify against your application.

| Use case | Business rule to verify |
| --- | --- |
| Concurrent checkout | Exactly one order succeeds when two customers compete for the last item. |
| Duplicate requests | Requests with the same idempotency key return the same order ID and create only one order. |
| Concurrent cancellation | Cancelling the same order twice restores inventory once. |
| Transaction rollback | A failure after a debit leaves both account balances unchanged. |
| Transactional outbox | The order and its outbox event commit or roll back together. |
| Kafka redelivery | If a record is delivered again after the database commits, the payment takes effect only once. |

## Installation

The minimum consumer runtime is Java 21. The `1.0.0` candidate is available from a local Maven repository you build from this checkout. Run these commands from the InterleaveKit repository with Azul Zulu 25 and Python 3. Keep the repository URI in the environment when you switch to your test project.

```sh
./gradlew -PreleaseCandidate verifyPublication
export INTERLEAVEKIT_REPOSITORY="$(python3 -c \
  'from pathlib import Path; print(Path("build/verification-repository/release").resolve().as_uri())')"
```

Use either of the following configurations in your test project. The [JDBC and Kafka adapters](#modules) are optional.

### Gradle (Kotlin DSL)

`build.gradle.kts`

```kotlin
plugins {
    java
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

repositories {
    maven {
        url = uri(providers.environmentVariable("INTERLEAVEKIT_REPOSITORY").get())
        content { includeGroup("io.github.vladislavsolodki") }
    }
    mavenCentral()
}

dependencies {
    testImplementation("io.github.vladislavsolodki:interleavekit-core:1.0.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
}

tasks.test {
    useJUnitPlatform()
}
```

### Maven

`pom.xml`

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId>
  <artifactId>interleavekit-example</artifactId>
  <version>1.0.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <repositories>
    <repository>
      <id>interleavekit-local</id>
      <url>${env.INTERLEAVEKIT_REPOSITORY}</url>
    </repository>
  </repositories>
  <dependencies>
    <dependency>
      <groupId>io.github.vladislavsolodki</groupId>
      <artifactId>interleavekit-core</artifactId>
      <version>1.0.0</version>
      <scope>test</scope>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>6.1.3</version>
      <scope>test</scope>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.15.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.5</version>
      </plugin>
    </plugins>
  </build>
</project>
```

## Quick start

Save this in-memory test as `src/test/java/LastUnitExampleTest.java`. Run `gradle test` from the Gradle test project, or `mvn test` from the Maven test project.

```java
import static io.github.vladislavsolodki.interleavekit.core.ScenarioResult.Outcome.INVARIANT_VIOLATION;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.vladislavsolodki.interleavekit.core.NamedInvariant;
import io.github.vladislavsolodki.interleavekit.core.RunOptions;
import io.github.vladislavsolodki.interleavekit.core.Scenario;
import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LastUnitExampleTest {
  @Test
  void detectsTwoOrdersForOneUnit() {
    var available = new AtomicInteger(1);
    var orders = new AtomicInteger();
    Scenario.Operation<Exception> reserve = step -> {
      int observed = available.get();
      step.checkpoint("checked");
      step.checkpoint("write");
      if (observed > 0) {
        available.set(observed - 1);
        orders.incrementAndGet();
      }
    };

    var outcome = Scenario.named("reserve the last unit")
        .participant("first", reserve)
        .participant("second", reserve)
        .releaseInOrder(new Checkpoint("first", "checked"), new Checkpoint("second", "checked"),
            new Checkpoint("first", "write"), new Checkpoint("second", "write"))
        .build()
        .run(RunOptions.withTimeout(Duration.ofSeconds(5)),
            new NamedInvariant("one-unit-one-order", budget -> assertEquals(1, orders.get())));

    assertEquals(INVARIANT_VIOLATION, outcome.outcome());
  }
}
```

The split read and write deliberately permit overselling. The JUnit test passes when it detects that violation. For a regression test of the fix, reserve stock with `compareAndSet`, count an order only when the reservation succeeds, then call `assertVerified` with the same invariant and remove the expected-violation assertion. [Core API guide](docs/core.md#first-scenario)

## How it works

1. **Place checkpoints** at application boundaries that matter, such as after a stock read or before a commit. Expose those boundaries through test hooks or injected collaborators.
2. **Choose a release order** for the participants and define a named invariant, the business rule the test checks after the operations finish.
3. **Explore and replay** by trying a bounded set of valid checkpoint orders with fresh fixtures. Save a plan that exposes a violation and replay its checkpoint order against a compatible fixture after making a fix.

InterleaveKit controls when declared checkpoints release. The JVM schedules the work between them, and exploration covers the declared checkpoints within the configured limits. [Exploration and replay guide](docs/suites.md#bounded-exploration)

![An inventory test finds an unsafe order, replays the violation, and verifies the fix across the explored orders.](docs/assets/discover-replay-verify.png)

## Failure testing

Reuse one order-processing scenario in a failure matrix. Inject an exception before commit and check that both the order and the outbox event roll back. Inject one after commit and check that both remain visible and the event can still be delivered. Each case uses a fresh fixture and checks the expected state for that boundary.

Your application implements the transaction and idempotency rules. InterleaveKit exercises them at the failure points you choose. [Executable failure-matrix examples](docs/suites.md#failure-matrix)

![An order-processing workflow with injected failures around inventory reservation, order creation, event recording, and commit.](docs/assets/failure-injection.png)

## Consumer validation

An independent, synthetic Spring Boot application exercised InterleaveKit with PostgreSQL and Kafka.

- **Exploration and replay.** 53 of 70 checkpoint orders exposed an inventory defect, and 12 of 12 replays reproduced the selected failure. All 70 orders passed after the application fix.
- **Failure matrix.** Four of six order-processing cases violated a business rule before the correction. All six passed after it.
- **Coordination code.** Across four equivalent comparisons with the same fixtures and assertions, coordination code fell from 169 to 106 lines, a 37.3% reduction in this experiment.

![A comparison of coordination code for two test harnesses that share fixtures and assertions.](docs/assets/code-reduction.png)

[Results and methodology](docs/consumer-validation.md)

## Modules

Each artifact uses the group `io.github.vladislavsolodki` and version `1.0.0`.

| Artifact | Use it for |
| --- | --- |
| `interleavekit-core` | Checkpoint scenarios, failure matrices, exploration, replay, and invariant checks |
| `interleavekit-jdbc` | Checking committed database state through your `DataSource` |
| `interleavekit-kafka` | Publishing duplicate events, polling for redelivery, and acknowledging offsets |

## Compatibility

InterleaveKit is tested on Java 21 and 25. Core runs on the JDK alone. The adapters use standard JDBC and Kafka client APIs.

## Documentation

- [Core](docs/core.md) covers checkpoints, deadlines, and diagnostics.
- [Suites](docs/suites.md) covers failure matrices, exploration, and replay.
- [Adapters](docs/adapters.md) covers database state and Kafka delivery.
- [Verification](docs/verification.md) covers local checks and integration test prerequisites.
- [API compatibility](docs/release.md) covers versioning and the public API baseline.

## Development

Build with Azul Zulu 25 and install Azul Zulu 21 for compatibility tests. See the [verification guide](docs/verification.md) for full-check prerequisites.

```sh
./scripts/verify.sh --quick
./scripts/verify.sh --full
./gradlew javadoc
```

[Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Changelog](CHANGELOG.md) · [Apache License 2.0](LICENSE)
