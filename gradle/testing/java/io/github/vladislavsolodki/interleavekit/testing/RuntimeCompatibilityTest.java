package io.github.vladislavsolodki.interleavekit.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Checks the JVM that actually executes the test suite in every published module. */
class RuntimeCompatibilityTest {
  /** Fails if a declared verification run uses the wrong Java feature version or vendor. */
  @Test
  void usesTheRequestedAzulRuntime() {
    assertEquals(Integer.getInteger("interleavekit.testJavaVersion"), Runtime.version().feature());
    assertTrue(System.getProperty("java.vendor").contains("Azul"));
  }
}
