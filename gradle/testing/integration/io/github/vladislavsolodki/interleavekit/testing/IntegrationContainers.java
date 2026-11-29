package io.github.vladislavsolodki.interleavekit.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

/** Creates isolated containers and checks the pinned images used by integration tests. */
public final class IntegrationContainers {
  private static final String OWNER_LABEL = "io.github.vladislavsolodki.interleavekit";
  private static final String EXECUTION = UUID.randomUUID().toString();

  /** Prevents instantiation of the shared integration fixture utility. */
  private IntegrationContainers() {}

  /** Allocates a run-specific network for containers that must communicate privately. */
  public static Network network() {
    return Network.builder()
        .createNetworkCmdModifier(command -> command.withLabels(Map.of(OWNER_LABEL, EXECUTION)))
        .build();
  }

  /** Verifies that the service joined the fixture network and uses its ownership labels. */
  public static void assertNetwork(GenericContainer<?> container, Network network) {
    var attached = container.getContainerInfo().getNetworkSettings().getNetworks().keySet();
    var expected =
        DockerClientFactory.instance()
            .client()
            .inspectNetworkCmd()
            .withNetworkId(network.getId())
            .exec();
    assertEquals(EXECUTION, expected.getLabels().get(OWNER_LABEL));
    assertEquals(Set.of(expected.getName()), attached);
  }

  /** Configures a fresh PostgreSQL service from the pinned test image. */
  public static PostgreSQLContainer postgres() {
    var container =
        new PostgreSQLContainer(image("postgres").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("interleavekit_test")
            .withUsername("test_" + UUID.randomUUID().toString().substring(0, 12))
            .withPassword(UUID.randomUUID().toString())
            .withTmpFs(Map.of("/var/lib/postgresql", "rw,size=256m"));
    return isolate(container, 5432);
  }

  /** Resolves an image key from the digest-pinned properties supplied by verification. */
  public static DockerImageName image(String key) {
    String reference = System.getProperty("interleavekit.image." + key);
    if (reference == null || !reference.matches("docker\\.io/.+:.+@sha256:[0-9a-f]{64}")) {
      throw new IllegalStateException("A fully qualified pinned image is required for " + key);
    }
    return DockerImageName.parse(reference);
  }

  /** Publishes the service on loopback with fixture ownership labels. */
  public static <T extends GenericContainer<T>> T isolate(T container, int port) {
    return container
        .withLabel(OWNER_LABEL, EXECUTION)
        .withStartupTimeout(Duration.ofSeconds(90))
        .withCreateContainerCmdModifier(command -> {
          var bindings = new Ports();
          bindings.bind(ExposedPort.tcp(port), Ports.Binding.bindIp("127.0.0.1"));
          command.getHostConfig().withPortBindings(bindings).withPublishAllPorts(false);
        });
  }

  /** Verifies that the resolved image and runtime platform match the scanned pin. */
  public static void assertImage(GenericContainer<?> container, String key) {
    String reference = image(key).asCanonicalNameString();
    String digest = reference.substring(reference.indexOf('@'));
    assertTrue(container.getContainerInfo().getConfig().getImage().endsWith(digest));
    assertPlatform(container.getContainerInfo().getImageId());
    System.out.println("Integration image " + key + " " + reference);
  }

  /** Creates fixture connections and verifies PostgreSQL major version from server metadata. */
  public static PGSimpleDataSource dataSource(PostgreSQLContainer container) throws SQLException {
    assertImage(container, "postgres");
    assertHelperImages();
    var dataSource = new PGSimpleDataSource();
    dataSource.setUrl(container.getJdbcUrl());
    dataSource.setUser(container.getUsername());
    dataSource.setPassword(container.getPassword());
    dataSource.setConnectTimeout(5);
    dataSource.setSocketTimeout(10);
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("SHOW server_version_num")) {
      assertTrue(rows.next());
      int version = rows.getInt(1);
      assertEquals(19, version / 10000);
      System.out.println("PostgreSQL server_version_num " + version);
    }
    return dataSource;
  }

  /** Checks the images of Testcontainers startup helpers that the runtime actually uses. */
  private static void assertHelperImages() {
    var substitutor = ImageNameSubstitutor.instance();
    assertEquals(
        image("tiny").asCanonicalNameString(),
        substitutor.apply(DockerImageName.parse("alpine:3.17")).asCanonicalNameString());
    if (Boolean.parseBoolean(System.getenv("TESTCONTAINERS_RYUK_DISABLED"))) {
      return;
    }
    String expected = image("ryuk").asCanonicalNameString();
    assertEquals(
        expected,
        substitutor
            .apply(DockerImageName.parse("testcontainers/ryuk:0.14.0"))
            .asCanonicalNameString());
    var helpers =
        DockerClientFactory.instance()
            .client()
            .listContainersCmd()
            .withNameFilter(List.of("testcontainers-ryuk-" + DockerClientFactory.SESSION_ID))
            .exec();
    assertEquals(1, helpers.size());
    assertTrue(helpers.getFirst().getImage().endsWith(expected.substring(expected.indexOf('@'))));
    assertPlatform(helpers.getFirst().getImageId());
  }

  /** Rejects an image variant outside the operating system and architecture scanned by CI. */
  private static void assertPlatform(String imageId) {
    String architecture =
        switch (System.getProperty("os.arch")) {
          case "amd64", "x86_64" -> "amd64";
          case "aarch64", "arm64" -> "arm64";
          default -> throw new IllegalStateException("Unsupported image verification platform");
        };
    var inspected = DockerClientFactory.instance().client().inspectImageCmd(imageId).exec();
    assertEquals("linux", inspected.getOs());
    assertEquals(architecture, inspected.getArch());
  }
}
