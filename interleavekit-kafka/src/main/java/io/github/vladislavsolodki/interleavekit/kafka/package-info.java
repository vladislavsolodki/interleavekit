/**
 * Kafka test operations for publishing duplicate logical events, polling batches, and committing
 * explicit offsets with the remaining scenario budget. The caller owns the client lifecycle and any
 * application transaction or idempotency guarantees.
 */
package io.github.vladislavsolodki.interleavekit.kafka;
