# JDBC and Kafka adapters

Use the adapters when a concurrency or failure test needs to verify what a database committed or what a Kafka consumer processed. Your test owns the data source, Kafka clients, transactions, and application state. The adapters use the scenario's remaining time when calling those services.

## JDBC

Create `JdbcAssertions` with the test's `DataSource`. Use `count` for a query that returns one non-null numeric cell that fits exactly in a Java `long`. Use `queryOne` to map exactly one row. Pass bind values through the parameter list. The mapper reads the current row while the result set is open. The adapter handles cursor movement and closes the result set, statement, and connection.

The adapter reads through a separate connection. Verify durable state after the application commits or rolls back, and account for the data source's configured isolation level. The adapter sets a query timeout where the driver supports it, rounding up to whole seconds. It checks the budget around acquisition, execution, and mapping. Configure connection, login, and network timeouts as appropriate for the client. A driver call or mapper that ignores interruption can continue after the scenario deadline.

Default JDBC diagnostics omit SQL and bind values. `VerificationException.driverFailure()` provides explicit access to the underlying SQL exception. Treat driver diagnostics as potentially sensitive, including SQL cleanup errors captured during verification. [Transfer rollback and outbox atomicity tests](../interleavekit-jdbc/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/jdbc/PostgreSqlTest.java)

## Kafka

Use `KafkaOperations.publishDuplicate` to send two records for one logical event. It returns the broker metadata for each send. Use `awaitRecords` to get a nonempty poll batch. It checks the budget before each poll and returns a fetched batch even if the poll used the remaining budget. Polling advances the consumer position. Process every record in the batch before committing its next offsets with `commit`. `ConsumerRecords.nextOffsets()` provides the offsets for a fully processed batch. Use the Kafka client's `Consumer.partitionsFor(topic, timeout)` for metadata lookups.

Kafka ordering applies within a partition. Duplicate publication creates distinct records, while redelivery returns the original topic, partition, and offset. Test redelivery by processing a record and restarting a consumer in the same group before its offset is committed. Use a database invariant to verify the resulting effect. An application can guard the effect with an event ID and write the guard and effect in the same transaction. [Redelivery, duplicate publication, and outbox tests](../interleavekit-kafka/src/integrationTest/java/io/github/vladislavsolodki/interleavekit/kafka/KafkaDeliveryTest.java)

Keep each consumer on its owning thread and close clients in your fixture. The adapter uses the remaining budget for polling, committing offsets, and waiting for producer acknowledgements. Producer `send` can block under `max.block.ms`, and caller serialization can block independently. An operation already in flight may still take effect after a scenario times out.
