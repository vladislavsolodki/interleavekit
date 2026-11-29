package io.github.vladislavsolodki.interleavekit.core;

import io.github.vladislavsolodki.interleavekit.core.Scenario.Checkpoint;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Versioned data for replaying a requested release order with compatible caller definitions. The
 * plan carries structural identifiers and limits. Treat names as shareable diagnostics. Encoding
 * does not authenticate the plan or include callbacks, exceptions, or fixture state.
 *
 * @param scenario nonblank scenario identity
 * @param fingerprint lowercase SHA-256 fingerprint of the structural scenario
 * @param participants participant identities in declaration order
 * @param order requested checkpoint release order
 * @param caseId identity of the caller-supplied case
 * @param expectation identity of its injection point and selected invariants
 * @param seed generation seed, or null for a matrix case
 * @param options recorded execution, cleanup, and trace limits
 */
public record ReplayPlan(
    String scenario,
    String fingerprint,
    List<String> participants,
    List<Checkpoint> order,
    String caseId,
    String expectation,
    Long seed,
    RunOptions options) {
  private static final int VERSION = 1;
  private static final int MAX_ENCODING = 450_000;
  private static final int MAX_NAME = 256;
  static final int MAX_TRACE = 4_096;

  /**
   * Validates bounded replay data and snapshots its lists. Compatibility with a particular scenario
   * and case is checked when replay is requested.
   *
   * @param scenario nonblank scenario label
   * @param fingerprint lowercase hexadecimal structural SHA-256 digest
   * @param participants distinct nonblank participant names within the model limit
   * @param order bounded checkpoint release sequence using known participants
   * @param caseId nonblank test case label
   * @param expectation nonblank expectation identity
   * @param seed exploration seed, or null when absent
   * @param options nonnull limits with trace capacity at most 4096 events
   * @throws IllegalArgumentException if the serialized model or limits are invalid
   */
  public ReplayPlan {
    validateName(scenario);
    validateName(caseId);
    validateName(expectation);
    if (!fingerprint.matches("[a-f0-9]{64}")) {
      throw new IllegalArgumentException("Invalid scenario fingerprint");
    }
    participants = List.copyOf(participants);
    order = List.copyOf(order);
    validateModel(participants, order);
    if (options.traceCapacity() > MAX_TRACE) {
      throw new IllegalArgumentException("Replay trace exceeds capacity");
    }
  }

  /**
   * Serializes bounded structural data as URL-safe Base64 using replay format version 1.
   *
   * @return encoded data accepted by {@link #decode(String)}
   */
  public String encode() {
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(bytes)) {
      out.writeInt(VERSION);
      out.writeUTF(scenario);
      out.writeUTF(fingerprint);
      out.writeInt(participants.size());
      for (String participant : participants) {
        out.writeUTF(participant);
      }
      out.writeInt(order.size());
      for (Checkpoint checkpoint : order) {
        out.writeUTF(checkpoint.participant());
        out.writeUTF(checkpoint.name());
        out.writeInt(checkpoint.occurrence());
      }
      out.writeUTF(caseId);
      out.writeUTF(expectation);
      out.writeBoolean(seed != null);
      if (seed != null) {
        out.writeLong(seed);
      }
      out.writeLong(options.timeout().toNanos());
      out.writeLong(options.cleanupTimeout().toNanos());
      out.writeInt(options.traceCapacity());
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
  }

  /**
   * Decodes and validates a bounded version 1 record without opening any fixture.
   *
   * @param encoded nonnull URL-safe Base64 replay data
   * @return a structurally valid immutable plan
   * @throws IllegalArgumentException if the data is too large, malformed, or unsupported
   */
  public static ReplayPlan decode(String encoded) {
    if (Objects.requireNonNull(encoded).length() > MAX_ENCODING) {
      throw new IllegalArgumentException("Replay exceeds size limit");
    }
    byte[] bytes = Base64.getUrlDecoder().decode(encoded);
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (in.readInt() != VERSION) {
        throw new IllegalArgumentException("Unsupported replay version");
      }
      String scenario = in.readUTF();
      String fingerprint = in.readUTF();
      List<String> participants = readNames(in);
      List<Checkpoint> order = readOrder(in);
      String caseId = in.readUTF();
      String expectation = in.readUTF();
      Long seed = in.readBoolean() ? in.readLong() : null;
      RunOptions options =
          new RunOptions(
              Duration.ofNanos(in.readLong()), Duration.ofNanos(in.readLong()), in.readInt());
      if (in.read() != -1) {
        throw new IllegalArgumentException("Unexpected trailing replay data");
      }
      return new ReplayPlan(
          scenario, fingerprint, participants, order, caseId, expectation, seed, options);
    } catch (IOException failure) {
      throw new IllegalArgumentException("Malformed replay plan", failure);
    }
  }

  /**
   * Checks that the definition's labels and model fit the replay representation.
   *
   * @param definition scenario structure to validate
   */
  static void validateDefinition(Scenario definition) {
    validateName(definition.name());
    validateModel(definition.participantNames(), definition.releaseOrder());
  }

  /**
   * Identifies the registration order, declared releases, and action locations for compatibility.
   *
   * @param definition validated scenario structure
   * @return lowercase SHA-256 digest, independent of callback identities
   */
  static String fingerprintOf(Scenario definition) {
    var description = new StringBuilder();
    append(description, definition.name());
    definition.participantNames().forEach(participant -> append(description, participant));
    description.append('|');
    definition.releaseOrder().forEach(checkpoint -> append(description, checkpoint));
    description.append('|');
    definition.configuredActions().forEach(checkpoint -> append(description, checkpoint));
    return digest(description.toString());
  }

  /**
   * Hashes a structural description as UTF-8, preserving unpaired surrogate code units through a
   * distinct encoding.
   *
   * @param description canonical structural description
   * @return lowercase hexadecimal SHA-256 digest
   */
  static String digest(String description) {
    try {
      var hash = MessageDigest.getInstance("SHA-256");
      hash.update(encodeDescription(description));
      return HexFormat.of().formatHex(hash.digest());
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 is unavailable", failure);
    }
  }

  /**
   * Encodes replay descriptions without merging different invalid UTF-16 sequences.
   *
   * @param description canonical structural description
   * @return fingerprint input positioned at its first byte
   */
  private static ByteBuffer encodeDescription(String description) {
    try {
      return StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(description));
    } catch (CharacterCodingException malformed) {
      // An initial byte outside UTF-8 distinguishes the raw UTF-16 code units.
      var bytes = ByteBuffer.allocate(1 + Character.BYTES * description.length());
      bytes.put((byte) 0xff);
      bytes.asCharBuffer().put(description);
      return bytes.rewind();
    }
  }

  /**
   * Prefixes a label with its length so embedded separators cannot change field boundaries.
   *
   * @param text structural description under construction
   * @param value label to encode
   */
  static void append(StringBuilder text, String value) {
    text.append(value.length()).append(':').append(value);
  }

  /**
   * Appends all parts of a checkpoint identity to the structural description.
   *
   * @param text structural description under construction
   * @param checkpoint release identity to append
   */
  static void append(StringBuilder text, Checkpoint checkpoint) {
    append(text, checkpoint.participant());
    append(text, checkpoint.name());
    append(text, Integer.toString(checkpoint.occurrence()));
  }

  /**
   * Reads participant identities using a checked allocation size.
   *
   * @param in remaining binary replay data
   * @return participant list in encoded order
   * @throws IOException if the participant list is truncated or invalid UTF data is encountered
   */
  private static List<String> readNames(DataInputStream in) throws IOException {
    int count = readCount(in);
    var values = new ArrayList<String>(count);
    for (int index = 0; index < count; index++) {
      values.add(in.readUTF());
    }
    return values;
  }

  /**
   * Reads a bounded list of checkpoint identities from the replay body.
   *
   * @param in remaining binary replay data
   * @return checkpoint list in encoded release order
   * @throws IOException if encoded releases are truncated or invalid UTF data is encountered
   */
  private static List<Checkpoint> readOrder(DataInputStream in) throws IOException {
    int count = readCount(in);
    var values = new ArrayList<Checkpoint>(count);
    for (int index = 0; index < count; index++) {
      values.add(new Checkpoint(in.readUTF(), in.readUTF(), in.readInt()));
    }
    return values;
  }

  /**
   * Checks the encoded item count before using it to allocate storage.
   *
   * @param in stream positioned at a list length
   * @return bounded allocation size
   * @throws IOException if the count cannot be read
   * @throws IllegalArgumentException if the count is out of range
   */
  private static int readCount(DataInputStream in) throws IOException {
    int count = in.readInt();
    if (count < 0 || count > CheckpointExploration.MAX_CHECKPOINTS) {
      throw new IllegalArgumentException("Invalid replay collection size");
    }
    return count;
  }

  /**
   * Rejects oversized models and identities that cannot describe a valid replay.
   *
   * @param participants declared participant identities
   * @param order requested checkpoint release order
   * @throws IllegalArgumentException if model bounds or identity rules are violated
   */
  private static void validateModel(List<String> participants, List<Checkpoint> order) {
    if (participants.isEmpty()
        || participants.size() > CheckpointExploration.MAX_CHECKPOINTS
        || order.size() > CheckpointExploration.MAX_CHECKPOINTS) {
      throw new IllegalArgumentException("Invalid replay model size");
    }
    var identities = new HashSet<>(participants);
    if (identities.size() != participants.size() || new HashSet<>(order).size() != order.size()) {
      throw new IllegalArgumentException("Duplicate replay participant or checkpoint");
    }
    participants.forEach(ReplayPlan::validateName);
    for (Checkpoint checkpoint : order) {
      validateName(checkpoint.name());
      if (!identities.contains(checkpoint.participant())) {
        throw new IllegalArgumentException(
            "Unknown replay participant: " + checkpoint.participant());
      }
    }
  }

  /**
   * Checks that an identifier is nonblank and within the replay label limit.
   *
   * @param label structural identifier to validate
   * @throws IllegalArgumentException if the label is blank or longer than 256 characters
   */
  static void validateName(String label) {
    if (Scenario.requireName(label).length() > MAX_NAME) {
      throw new IllegalArgumentException("Replay label exceeds size limit");
    }
  }
}
