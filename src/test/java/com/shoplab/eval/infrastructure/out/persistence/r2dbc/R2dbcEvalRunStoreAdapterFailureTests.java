package com.shoplab.eval.infrastructure.out.persistence.r2dbc;

import static com.shoplab.eval.EvalRunFixtures.hashed;
import static com.shoplab.eval.EvalRunFixtures.scores;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.shoplab.eval.EvalRunFixtures;
import com.shoplab.eval.domain.exception.EvalRunInvalidException;
import com.shoplab.eval.domain.exception.EvalStoreUnavailableException;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import com.shoplab.eval.support.SqlFixtures;
import com.shoplab.eval.support.TestDatabase;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionFactory;
import io.r2dbc.spi.Connection;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * The failures of the R2DBC store, each with its typed error and without rows left behind (FR-005, FR-018). The adapter
 * is built by hand over its own pool so the tests can break the pool and read its counters; the application context only
 * runs the migration of the shared database.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "shoplab.persistence.mode=jdbc")
class R2dbcEvalRunStoreAdapterFailureTests extends ReactivePersistenceIntegrationTestBase {

    private static final Duration DEADLINE = Duration.ofSeconds(10);
    private static final int MAX_SIZE = 3;

    @Autowired
    private SqlFixtures sql;

    private ConnectionPool pool;
    private R2dbcEvalRunStoreAdapter adapter;

    @BeforeEach
    void buildAnAdapterOverAPoolOfItsOwn() {
        PostgreSQLContainer postgres = TestDatabase.instance();
        pool = pool(postgres.getHost(), postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT),
                postgres.getUsername(), postgres.getPassword(), postgres.getDatabaseName(),
                Duration.ofMillis(500));
        adapter = adapterOver(pool);
    }

    @AfterEach
    void closeThePoolAndRemoveTheRows() {
        pool.dispose();
        sql.update("DELETE FROM eval.eval_result WHERE run_ref IN (SELECT id FROM eval.eval_run "
                + "WHERE run_id LIKE 'rfail-%')");
        sql.update("DELETE FROM eval.eval_run WHERE run_id LIKE 'rfail-%'");
        sql.update("DELETE FROM eval.eval_case WHERE case_id ~ '^G9[0-9]{2}$'");
    }

    private static ConnectionPool pool(String host, int port, String user, String password, String database,
            Duration maxAcquireTime) {
        PostgresqlConnectionFactory factory = new PostgresqlConnectionFactory(PostgresqlConnectionConfiguration
                .builder().host(host).port(port).username(user).password(password).database(database)
                .connectTimeout(Duration.ofSeconds(2)).build());
        return new ConnectionPool(ConnectionPoolConfiguration.builder(factory).initialSize(1).maxSize(MAX_SIZE)
                .maxAcquireTime(maxAcquireTime).build());
    }

    private static R2dbcEvalRunStoreAdapter adapterOver(ConnectionPool pool) {
        return new R2dbcEvalRunStoreAdapter(DatabaseClient.create(pool),
                TransactionalOperator.create(new R2dbcTransactionManager(pool)));
    }

    private int count(String query, Object... args) {
        return sql.count(query, args);
    }

    @Test
    void anUnreachableDatabaseIsTheStoreUnavailableForSavingAndForLooking() {
        ConnectionPool unreachable = pool("127.0.0.1", 1, "nobody", "nothing", "none", Duration.ofSeconds(2));
        try {
            R2dbcEvalRunStoreAdapter down = adapterOver(unreachable);

            StepVerifier.create(down.save(hashed(EvalRunFixtures.quality("rfail-down", 9).build())))
                    .expectError(EvalStoreUnavailableException.class).verify(DEADLINE);
            StepVerifier.create(down.find("rfail-down")).expectError(EvalStoreUnavailableException.class)
                    .verify(DEADLINE);
        } finally {
            unreachable.dispose();
        }
    }

    @Test
    void anExhaustedPoolIsTheStoreUnavailableAndNothingIsSaved() {
        Connection[] held = new Connection[MAX_SIZE];
        for (int index = 0; index < MAX_SIZE; index++) {
            held[index] = Mono.from(pool.create()).block(DEADLINE);
        }
        try {
            StepVerifier.create(adapter.save(hashed(EvalRunFixtures.quality("rfail-pool", 9).build())))
                    .expectError(EvalStoreUnavailableException.class).verify(DEADLINE);
        } finally {
            for (Connection connection : held) {
                Mono.from(connection.close()).block(DEADLINE);
            }
        }

        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'rfail-pool'")).isZero();
        await().atMost(DEADLINE).untilAsserted(() -> assertThat(pool.getMetrics().orElseThrow().acquiredSize())
                .isZero());
    }

    @Test
    void aViolatedCheckIsAnInvalidRunAndTheTransactionIsRolledBack() {
        EvalRunFixtures.Builder run = EvalRunFixtures.quality("rfail-check", 9);
        run.withScores(1, scores("faithfulness", 5.0, "answer_relevancy", 0.5, "context_precision", 0.5));

        StepVerifier.create(adapter.save(hashed(run.build()))).expectError(EvalRunInvalidException.class)
                .verify(DEADLINE);

        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'rfail-check'")).isZero();
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id ~ '^G9[0-9]{2}$'")).isZero();
        await().atMost(DEADLINE).untilAsserted(() -> assertThat(pool.getMetrics().orElseThrow().acquiredSize())
                .isZero());
    }

    /**
     * Cancelling a {@code Mono} blindly can happen before the connection is acquired or after the commit. Here another
     * transaction inserts the same {@code run_id} without committing, so the {@code INSERT} of the save waits for the
     * unique index with its own transaction already open: that is the moment to cancel.
     */
    @Test
    void cancellingWhileTheTransactionIsOpenRollsItBackAndReturnsTheConnection() {
        for (int attempt = 0; attempt < MAX_SIZE + 2; attempt++) {
            String runId = "rfail-cancel-" + attempt;
            Connection blocker = Mono.from(pool.create()).block(DEADLINE);
            Mono.from(blocker.beginTransaction()).block(DEADLINE);
            Mono.from(blocker.createStatement("INSERT INTO eval.eval_run (run_id, kind, started_at, finished_at, "
                    + "origin, dataset_hash, cases_measured, cases_excluded, embedding_model, prompts, "
                    + "retrieval_config) VALUES ('" + runId + "', 'RETRIEVAL', now(), now(), 'local', '"
                    + "d".repeat(64) + "', 1, 0, 'bge-m3', '[]'::jsonb, '{}'::jsonb)").execute())
                    .flatMap(result -> Mono.from(result.getRowsUpdated())).block(DEADLINE);

            Disposable saving = adapter.save(hashed(EvalRunFixtures.retrieval(runId, 9).build())).subscribe(
                    saved -> { }, error -> { });
            await().atMost(DEADLINE).untilAsserted(() -> assertThat(count("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO eval.eval_run%'")).isEqualTo(1));

            saving.dispose();
            Mono.from(blocker.rollbackTransaction()).block(DEADLINE);
            Mono.from(blocker.close()).block(DEADLINE);

            await().atMost(DEADLINE).untilAsserted(() -> {
                assertThat(pool.getMetrics().orElseThrow().acquiredSize()).isZero();
                assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = $1", runId)).isZero();
                assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id ~ '^G9[0-9]{2}$'")).isZero();
            });
        }
    }
}
