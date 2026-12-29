package com.shoplab.eval.infrastructure.out.persistence;

import static com.shoplab.eval.EvalRunFixtures.hashed;
import static org.assertj.core.api.Assertions.assertThat;

import com.shoplab.eval.EvalRunFixtures;
import com.shoplab.eval.EvalRunFixtures.Builder;
import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalHistoryAdapter;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalRunStoreAdapter;
import com.shoplab.eval.infrastructure.out.persistence.r2dbc.R2dbcEvalHistoryAdapter;
import com.shoplab.eval.infrastructure.out.persistence.r2dbc.R2dbcEvalRunStoreAdapter;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import com.shoplab.eval.support.SqlFixtures;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * What one adapter saves the other reads without differences, in both directions and for the two kinds of run: the
 * rows of {@code dev} are written by JDBC today and will be read over R2DBC tomorrow, and the way back must work too.
 * Both pairs are built over the same database in a context in {@code jdbc} mode, which has every bean they need.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "shoplab.persistence.mode=jdbc")
class CrossModeTests extends ReactivePersistenceIntegrationTestBase {

    private static final Duration DEADLINE = Duration.ofSeconds(10);

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private DatabaseClient client;

    @Autowired
    private TransactionalOperator operator;

    @Autowired
    private SqlFixtures sql;

    private EvalRunStorePort jdbcStore;
    private EvalHistoryPort jdbcHistory;
    private EvalRunStorePort r2dbcStore;
    private EvalHistoryPort r2dbcHistory;

    @BeforeEach
    void buildTheTwoPairs() {
        jdbcStore = new JdbcEvalRunStoreAdapter(jdbc, transactionTemplate);
        jdbcHistory = new JdbcEvalHistoryAdapter(jdbc);
        r2dbcStore = new R2dbcEvalRunStoreAdapter(client, operator);
        r2dbcHistory = new R2dbcEvalHistoryAdapter(client);
    }

    @AfterEach
    void removeTestRows() {
        sql.update("DELETE FROM eval.eval_result WHERE run_ref IN (SELECT id FROM eval.eval_run "
                + "WHERE run_id LIKE 'cross-%')");
        sql.update("DELETE FROM eval.eval_run WHERE run_id LIKE 'cross-%'");
        sql.update("DELETE FROM eval.eval_case WHERE case_id ~ '^G(4|3)[0-9]{2}$'");
    }

    private static <T> T first(Mono<T> mono) {
        return mono.block(DEADLINE);
    }

    private void assertSameBothWays(EvalRunStorePort writer, EvalHistoryPort writerHistory, EvalHistoryPort reader,
            Builder run, RunKind kind) {
        String runId = run.runId;
        StepVerifier.create(writer.save(hashed(run.build()))).expectNextCount(1).verifyComplete();

        assertThat(first(reader.find(runId))).isPresent().isEqualTo(first(writerHistory.find(runId)));
        assertThat(first(reader.list(kind, run.origin, 100)))
                .isEqualTo(first(writerHistory.list(kind, run.origin, 100)));
        assertThat(first(r2dbcStore.find(runId))).isEqualTo(first(jdbcStore.find(runId))).isPresent();
    }

    @Test
    void aQualityRunSavedWithJdbcIsReadTheSameOverR2dbc() {
        Builder run = EvalRunFixtures.quality("cross-q-jdbc", 4);
        run.origin = "cross-o1";

        assertSameBothWays(jdbcStore, jdbcHistory, r2dbcHistory, run, RunKind.QUALITY);
        assertThat(first(r2dbcHistory.find("cross-q-jdbc")).orElseThrow().judge()).isNotNull();
    }

    @Test
    void aQualityRunSavedOverR2dbcIsReadTheSameWithJdbc() {
        Builder run = EvalRunFixtures.quality("cross-q-r2dbc", 4);
        run.origin = "cross-o2";

        assertSameBothWays(r2dbcStore, r2dbcHistory, jdbcHistory, run, RunKind.QUALITY);
        assertThat(first(jdbcHistory.find("cross-q-r2dbc")).orElseThrow().evaluator()).isNotNull();
    }

    @Test
    void aRetrievalRunSavedWithJdbcIsReadTheSameOverR2dbc() {
        Builder run = EvalRunFixtures.retrieval("cross-r-jdbc", 3);
        run.origin = "cross-o3";

        assertSameBothWays(jdbcStore, jdbcHistory, r2dbcHistory, run, RunKind.RETRIEVAL);
        assertThat(first(r2dbcHistory.find("cross-r-jdbc")).orElseThrow().judge()).isNull();
    }

    @Test
    void aRetrievalRunSavedOverR2dbcIsReadTheSameWithJdbc() {
        Builder run = EvalRunFixtures.retrieval("cross-r-r2dbc", 3);
        run.origin = "cross-o4";

        assertSameBothWays(r2dbcStore, r2dbcHistory, jdbcHistory, run, RunKind.RETRIEVAL);
        assertThat(first(jdbcHistory.find("cross-r-r2dbc")).orElseThrow().retrievalConfig().ks())
                .isEqualTo(List.of(1, 3, 5));
    }
}
