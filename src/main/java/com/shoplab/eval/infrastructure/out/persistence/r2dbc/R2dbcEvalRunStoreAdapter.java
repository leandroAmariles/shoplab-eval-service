package com.shoplab.eval.infrastructure.out.persistence.r2dbc;

import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.domain.exception.EvalRunAlreadyExistsException;
import com.shoplab.eval.domain.exception.EvalRunInvalidException;
import com.shoplab.eval.domain.exception.EvalStoreUnavailableException;
import com.shoplab.eval.domain.model.EvalCase;
import com.shoplab.eval.domain.model.EvalResult;
import com.shoplab.eval.domain.model.EvalRun;
import com.shoplab.eval.domain.model.SavedRun;
import com.shoplab.eval.domain.model.StoredRunSummary;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.infrastructure.out.persistence.EvalRowConverter;
import io.r2dbc.postgresql.api.PostgresqlException;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Readable;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Keeps the history in {@code eval.eval_run}, {@code eval.eval_case} and {@code eval.eval_result} over R2DBC, with the
 * same statements and the same guarantees as the JDBC adapter: a run goes in with all its results in one transaction,
 * so a run that is visible is a whole run. The cases are written one after the other, in order, because the count of
 * new revisions and what happens with a case repeated in the same run depend on that order. No text of a question or an
 * answer appears in an error. The errors are translated outside the transaction, so the rollback comes first.
 */
@Component
@ConditionalOnProperty(prefix = "shoplab.persistence", name = "mode", havingValue = "r2dbc", matchIfMissing = true)
@DependsOn("moduleSchemaMigrator")
public class R2dbcEvalRunStoreAdapter implements EvalRunStorePort {

    private static final String RUN_ID_CONSTRAINT = "eval_run_run_id_key";

    private static final String INSERT_RUN = """
            INSERT INTO eval.eval_run (run_id, kind, started_at, finished_at, origin, commit_sha, dataset_hash,
                cases_measured, cases_excluded, assistant_model, embedding_model, prompts, judge, evaluator,
                retrieval_config)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, CAST($12 AS jsonb), CAST($13 AS jsonb),
                CAST($14 AS jsonb), CAST($15 AS jsonb))
            RETURNING id
            """;
    private static final String INSERT_CASE = """
            INSERT INTO eval.eval_case (case_id, content_hash, category, question, reference_answer,
                expected_documents)
            VALUES ($1, $2, $3, $4, $5, $6)
            ON CONFLICT (case_id, content_hash) DO UPDATE SET case_id = EXCLUDED.case_id
            RETURNING id, (xmax = 0) AS inserted
            """;
    private static final String INSERT_RESULT = """
            INSERT INTO eval.eval_result (run_ref, case_ref, case_kind, scores, retrieved_documents, abstained,
                trace_id)
            VALUES ($1, $2, $3, CAST($4 AS jsonb), $5, $6, $7)
            """;
    private static final String FIND = """
            SELECT run_id, kind, started_at, recorded_at FROM eval.eval_run WHERE run_id = $1
            """;

    private final DatabaseClient client;
    private final TransactionalOperator transaction;

    public R2dbcEvalRunStoreAdapter(DatabaseClient client, TransactionalOperator transaction) {
        this.client = client;
        this.transaction = transaction;
    }

    @Override
    public Mono<SavedRun> save(EvalRun run) {
        return Mono.defer(() -> transaction.transactional(store(run))).onErrorMap(R2dbcEvalRunStoreAdapter::translate);
    }

    @Override
    public Mono<Optional<StoredRunSummary>> find(String runId) {
        return Mono.defer(() -> client.sql(FIND).bind(0, runId).map((row, metadata) -> summary(row)).one())
                .map(Optional::of).defaultIfEmpty(Optional.empty())
                .onErrorMap(R2dbcEvalRunStoreAdapter::translate);
    }

    private Mono<SavedRun> store(EvalRun run) {
        return insertRun(run).flatMap(runRef -> Flux.fromIterable(run.results())
                .concatMap(result -> caseRevision(result.evalCase())
                        .flatMap(row -> insertResult(runRef, row.id(), result).thenReturn(row.inserted())))
                .reduce(0, (created, inserted) -> created + (inserted ? 1 : 0))
                .map(created -> new SavedRun(run.runId(), run.kind(), run.results().size(), created)));
    }

    private Mono<Long> insertRun(EvalRun run) {
        DatabaseClient.GenericExecuteSpec spec = client.sql(INSERT_RUN).bind(0, run.runId())
                .bind(1, run.kind().name()).bind(2, EvalRowConverter.utc(run.startedAt()))
                .bind(3, EvalRowConverter.utc(run.finishedAt())).bind(4, run.origin());
        spec = bindOrNull(spec, 5, run.commitSha(), String.class).bind(6, run.datasetHash())
                .bind(7, run.casesMeasured()).bind(8, run.casesExcluded());
        spec = bindOrNull(spec, 9, run.assistantModel(), String.class).bind(10, run.embeddingModel())
                .bind(11, EvalRowConverter.promptsJson(run.prompts()));
        spec = bindOrNull(spec, 12, EvalRowConverter.judgeJson(run.judge()), String.class);
        spec = bindOrNull(spec, 13, EvalRowConverter.evaluatorJson(run.evaluator()), String.class)
                .bind(14, EvalRowConverter.configJson(run.retrievalConfig()));
        return spec.map((row, metadata) -> row.get("id", Long.class)).one();
    }

    private Mono<CaseRow> caseRevision(EvalCase evalCase) {
        return client.sql(INSERT_CASE).bind(0, evalCase.caseId()).bind(1, evalCase.contentHash())
                .bind(2, evalCase.category()).bind(3, evalCase.question()).bind(4, evalCase.referenceAnswer())
                .bind(5, evalCase.expectedDocuments().toArray(String[]::new))
                .map((row, metadata) -> new CaseRow(row.get("id", Long.class),
                        Boolean.TRUE.equals(row.get("inserted", Boolean.class))))
                .one();
    }

    private Mono<Long> insertResult(long runRef, long caseRef, EvalResult result) {
        DatabaseClient.GenericExecuteSpec spec = client.sql(INSERT_RESULT).bind(0, runRef).bind(1, caseRef)
                .bind(2, result.caseKind().value()).bind(3, EvalRowConverter.scoresJson(result.scores()))
                .bind(4, result.retrievedDocuments().toArray(String[]::new));
        spec = bindOrNull(spec, 5, result.abstained(), Boolean.class);
        return bindOrNull(spec, 6, result.traceId(), String.class).fetch().rowsUpdated();
    }

    /** A {@code null} is never bound as a bare value: the driver rejects it, so it carries its type. */
    private static DatabaseClient.GenericExecuteSpec bindOrNull(DatabaseClient.GenericExecuteSpec spec, int index,
            Object value, Class<?> type) {
        return value == null ? spec.bindNull(index, type) : spec.bind(index, value);
    }

    private static StoredRunSummary summary(Readable row) {
        return new StoredRunSummary(row.get("run_id", String.class), RunKind.valueOf(row.get("kind", String.class)),
                row.get("started_at", OffsetDateTime.class).toInstant(),
                row.get("recorded_at", OffsetDateTime.class).toInstant());
    }

    /**
     * A run id that already exists is a conflict, any other broken rule an invalid run, the rest a database failure.
     * The constraint is read from the driver's error details, not from the text of the message.
     */
    static Throwable translate(Throwable error) {
        if (error instanceof DuplicateKeyException && RUN_ID_CONSTRAINT.equals(constraintName(error))) {
            return new EvalRunAlreadyExistsException();
        }
        if (error instanceof DataIntegrityViolationException) {
            return new EvalRunInvalidException("the database rejected the run");
        }
        if (error instanceof DataAccessException || error instanceof TransactionException
                || error instanceof R2dbcException) {
            return new EvalStoreUnavailableException(error);
        }
        return error;
    }

    private static String constraintName(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof PostgresqlException postgres) {
                return postgres.getErrorDetails().getConstraintName().orElse(null);
            }
        }
        return null;
    }

    private record CaseRow(long id, boolean inserted) {
    }
}
