package com.shoplab.eval.blockhound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.shoplab.eval.EvalRunFixtures;
import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import com.shoplab.eval.support.SqlFixtures;
import com.shoplab.eval.support.TestDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.blockhound.BlockHound;
import reactor.blockhound.BlockingOperationError;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/**
 * BlockHound watches the whole suite and has no permission for JDBC: a JDBC call on a non-blocking thread fails the
 * test that makes it, while the reactive adapters, which are the production path, pass untouched (specs/LAB-135,
 * LAB-136 FR-006).
 */
class BlockHoundPersistenceTests extends ReactivePersistenceIntegrationTestBase {

    private static final Duration DEADLINE = Duration.ofSeconds(10);

    @Autowired
    private DatabaseClient databaseClient;

    @Autowired
    private EvalRunStorePort store;

    @Autowired
    private EvalHistoryPort history;

    @Autowired
    private SqlFixtures sql;

    @AfterEach
    void removeTestRows() {
        sql.update("DELETE FROM eval.eval_result WHERE run_ref IN (SELECT id FROM eval.eval_run "
                + "WHERE run_id LIKE 'bh-%')");
        sql.update("DELETE FROM eval.eval_run WHERE run_id LIKE 'bh-%'");
        sql.update("DELETE FROM eval.eval_case WHERE case_id ~ '^G2[0-9]{2}$'");
    }

    @Test
    void allowsNoJdbcAndNoWildcard() {
        BlockHound.Builder builder = mock(BlockHound.Builder.class);

        new HelpdeskBlockHoundIntegration().applyTo(builder);

        // Only what the integration declares, class and method exact, and nothing that is JDBC or a wildcard.
        HelpdeskBlockHoundIntegration.ALLOWED_BLOCKING_CALLS.forEach((className, methodName) -> {
            verify(builder).allowBlockingCallsInside(className, methodName);
            assertThat(className + "." + methodName).doesNotContain("*")
                    .doesNotStartWith("java.sql").doesNotStartWith("javax.sql")
                    .doesNotStartWith("org.postgresql").doesNotStartWith("org.springframework.jdbc");
            assertThat(methodName).isNotBlank();
        });
        verifyNoMoreInteractions(builder);
    }

    @Test
    void theNativeRandomReadOfTheScramClientIsTheOnlyPermissionThatIsNotAnInheritedOne() {
        assertThat(HelpdeskBlockHoundIntegration.ALLOWED_BLOCKING_CALLS)
                .containsEntry("sun.security.provider.NativePRNG$RandomIO", "implNextBytes")
                .containsEntry("org.springframework.util.MimeTypeUtils", "generateMultipartBoundary")
                .hasSize(3);
    }

    @Test
    void failsAJdbcCallMadeOnANonBlockingThread() {
        PostgreSQLContainer postgres = TestDatabase.instance();

        StepVerifier.create(Mono.fromCallable(() -> {
                    try (Connection connection = DriverManager.getConnection(
                            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                        return connection.isValid(1);
                    }
                }).subscribeOn(Schedulers.parallel()))
                .expectErrorSatisfies(error -> assertThat(causesOf(error))
                        .anyMatch(BlockingOperationError.class::isInstance))
                .verify(DEADLINE);
    }

    @Test
    void letsAnR2dbcQueryThroughOnANonBlockingThread() {
        StepVerifier.create(databaseClient.sql("SELECT 1 AS one")
                        .map(row -> Objects.requireNonNull(row.get("one", Integer.class)))
                        .one()
                        .subscribeOn(Schedulers.parallel()))
                .expectNext(1)
                .expectComplete()
                .verify(DEADLINE);
    }

    @Test
    void theReactiveAdaptersSaveAndReadOnANonBlockingThread() {
        Mono<?> save = store.save(EvalRunFixtures.hashed(EvalRunFixtures.quality("bh-run", 2).build()))
                .subscribeOn(Schedulers.parallel());
        StepVerifier.create(save).expectNextCount(1).expectComplete().verify(DEADLINE);

        StepVerifier.create(history.find("bh-run").subscribeOn(Schedulers.parallel()))
                .assertNext(found -> assertThat(found).isPresent()).expectComplete().verify(DEADLINE);
        StepVerifier.create(history.list(RunKind.QUALITY, "local", 5).subscribeOn(Schedulers.parallel()))
                .assertNext(listing -> assertThat(listing.runs()).isNotEmpty()).expectComplete().verify(DEADLINE);
        StepVerifier.create(store.find("bh-run").subscribeOn(Schedulers.parallel()))
                .assertNext(found -> assertThat(found).isPresent()).expectComplete().verify(DEADLINE);
    }

    private static Iterable<Throwable> causesOf(Throwable error) {
        List<Throwable> causes = new ArrayList<>();
        for (Throwable cause = error; cause != null && !causes.contains(cause); cause = cause.getCause()) {
            causes.add(cause);
        }
        return causes;
    }
}
