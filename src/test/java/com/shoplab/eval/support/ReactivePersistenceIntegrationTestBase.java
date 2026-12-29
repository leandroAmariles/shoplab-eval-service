package com.shoplab.eval.support;

import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base of the integration tests that need the database: the application queries it over R2DBC, wired to the one
 * PostgreSQL of the test JVM with {@code @ServiceConnection}. Tests that need other URLs (an unreachable database) do
 * not extend it and use {@link TestDatabase#register}.
 *
 * <p>The container is a static field, not a bean, so closing a context never stops it.
 *
 * <p>eval-service migrates in code ({@code spring.flyway.enabled: false}), from {@code spring.datasource.*}, so nobody
 * consumes the {@code FlywayConnectionDetails} and {@code @ServiceConnection} does not wire those properties: the
 * {@link DynamicPropertySource} below does, for as long as the schema migrator and the {@code jdbc} mode exist.
 */
@SpringBootTest
@Import(TestDatabaseConfiguration.class)
public abstract class ReactivePersistenceIntegrationTestBase {

    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = TestDatabase.instance();

    @DynamicPropertySource
    static void jdbcProperties(DynamicPropertyRegistry registry) {
        TestDatabase.registerJdbc(registry);
        // Provisional (LAB-136, T013): until the R2DBC adapters exist the suite runs on the JDBC ones. T020 removes it.
        registry.add("shoplab.persistence.mode", () -> "jdbc");
    }
}
