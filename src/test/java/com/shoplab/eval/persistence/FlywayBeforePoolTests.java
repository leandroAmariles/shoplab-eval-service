package com.shoplab.eval.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.shoplab.eval.support.TestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Over an empty database the schema is migrated before the first reactive connection, and no bean opens that
 * connection while the context is created (research D-5): Spring Boot only builds the pool, and the connections open
 * on the first use. If a bean asked for one early, the pool would have allocated it before Flyway ran.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class FlywayBeforePoolTests {

    private static final String DATABASE = "flyway_before_pool";

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private DatabaseClient client;

    @DynamicPropertySource
    static void emptyDatabase(DynamicPropertyRegistry registry) throws SQLException {
        PostgreSQLContainer postgres = TestDatabase.instance();
        try (Connection connection = postgres.createConnection("");
                Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE);
            statement.execute("CREATE DATABASE " + DATABASE);
        }
        registry.add("spring.r2dbc.url", () -> TestDatabase.r2dbcUrl(DATABASE));
        registry.add("spring.r2dbc.username", postgres::getUsername);
        registry.add("spring.r2dbc.password", postgres::getPassword);
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://%s:%d/%s".formatted(postgres.getHost(),
                postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), DATABASE));
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    void theContextIsUpWithoutAnyReactiveConnectionAndTheSchemaIsThereWhenTheFirstOneOpens() {
        assertThat(gauge("r2dbc.pool.allocated")).as("connections opened while the context was created").isZero();
        assertThat(gauge("r2dbc.pool.acquired")).isZero();

        List<String> tables = client.sql("SELECT table_name FROM information_schema.tables "
                + "WHERE table_schema = 'eval' ORDER BY table_name").map((row, metadata) -> row.get(0, String.class))
                .all().collectList().block();

        assertThat(tables).contains("eval_run", "eval_case", "eval_result", "flyway_schema_history");
        assertThat(gauge("r2dbc.pool.allocated")).as("the first use opens the pool").isPositive();
    }
}
