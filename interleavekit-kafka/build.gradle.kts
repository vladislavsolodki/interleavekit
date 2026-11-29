description = "Kafka duplicate-event and consumer redelivery test utilities"

dependencies {
    "api"(project(":interleavekit-core"))
    "api"(libs.kafka.client)
    "runtimeOnly"(libs.lz4) {
        because("Kafka's original LZ4 dependency is affected by GHSA-343h-94h5-c4wr")
    }
    "runtimeOnly"(libs.snappy) {
        because("Kafka's original Snappy dependency is affected by GHSA-gwq9-9ffj-mvrv")
    }
    "integrationTestImplementation"(project(":interleavekit-jdbc"))
    "integrationTestImplementation"(platform(libs.testcontainers.bom))
    "integrationTestImplementation"(libs.testcontainers.kafka)
    "integrationTestImplementation"(libs.testcontainers.postgresql)
    "integrationTestImplementation"(libs.postgresql.driver)
}
