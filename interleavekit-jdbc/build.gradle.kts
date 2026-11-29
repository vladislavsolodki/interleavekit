description = "Database-independent JDBC business-state verification"

dependencies {
    "api"(project(":interleavekit-core"))
    "integrationTestImplementation"(platform(libs.testcontainers.bom))
    "integrationTestImplementation"(libs.testcontainers.postgresql)
    "integrationTestImplementation"(libs.postgresql.driver)
}
