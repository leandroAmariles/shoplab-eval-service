package com.shoplab.eval.infrastructure.out.persistence.r2dbc;

import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.domain.exception.EvalStoreUnavailableException;
import com.shoplab.eval.domain.model.MetricStat;
import com.shoplab.eval.domain.model.OriginCount;
import com.shoplab.eval.domain.model.RunListItem;
import com.shoplab.eval.domain.model.RunListing;
import com.shoplab.eval.domain.model.ScopeSummary;
import com.shoplab.eval.domain.model.StoredResult;
import com.shoplab.eval.domain.model.StoredRun;
import com.shoplab.eval.domain.model.enums.CaseKind;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.infrastructure.out.persistence.EvalRowConverter;
import com.shoplab.eval.infrastructure.out.persistence.EvalRowConverter.RunHeaderRow;
import com.shoplab.eval.infrastructure.out.persistence.EvalRowConverter.RunRow;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Readable;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import reactor.core.publisher.Mono;

/**
 * Reads the history of {@code eval.eval_run}, {@code eval.eval_case} and {@code eval.eval_result} over R2DBC
 * (specs/LAB-32), with the same statements as the JDBC adapter. It only runs {@code SELECT}s. The mean of a metric is
 * computed in SQL, ignoring the scores that are {@code null}. The list keeps the {@code LIMIT} in SQL and resolves the
 * order there too (the newest {@code n} runs, then oldest first), so nothing is sorted or reversed in memory.
 */
@Component
@ConditionalOnProperty(prefix = "shoplab.persistence", name = "mode", havingValue = "r2dbc", matchIfMissing = true)
@DependsOn("moduleSchemaMigrator")
public class R2dbcEvalHistoryAdapter implements EvalHistoryPort {

    private static final String LIST_RUNS = """
            SELECT id, run_id, started_at, finished_at, origin, commit_sha, assistant_model, prompts, cases_measured
            FROM (
                SELECT id, run_id, started_at, finished_at, origin, commit_sha, assistant_model,
                       prompts::text AS prompts, cases_measured
                FROM eval.eval_run
                WHERE kind = $1 AND ($2::text IS NULL OR origin = $2)
                ORDER BY started_at DESC, run_id DESC
                LIMIT $3
            ) newest
            ORDER BY started_at ASC, run_id ASC
            """;
    private static final String COUNT_BY_ORIGIN = """
            SELECT origin, count(*) AS runs FROM eval.eval_run WHERE kind = $1
            GROUP BY origin ORDER BY runs DESC, origin
            """;
    private static final String FIND_RUN = """
            SELECT id, run_id, kind, started_at, finished_at, recorded_at, origin, commit_sha, dataset_hash,
                   cases_measured, cases_excluded, assistant_model, embedding_model, prompts::text AS prompts,
                   judge::text AS judge, evaluator::text AS evaluator, retrieval_config::text AS retrieval_config
            FROM eval.eval_run WHERE run_id = $1
            """;
    private static final String SUMMARY_METRICS = """
            SELECT scope, metric, mean, n FROM (
                SELECT 'all' AS scope, e.key AS metric,
                       avg((e.value #>> '{}')::numeric) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS mean,
                       count(*) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS n
                FROM eval.eval_result r CROSS JOIN LATERAL jsonb_each(r.scores) e
                WHERE r.run_ref = $1
                GROUP BY e.key
                UNION ALL
                SELECT c.category AS scope, e.key AS metric,
                       avg((e.value #>> '{}')::numeric) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS mean,
                       count(*) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS n
                FROM eval.eval_result r
                JOIN eval.eval_case c ON c.id = r.case_ref
                CROSS JOIN LATERAL jsonb_each(r.scores) e
                WHERE r.run_ref = $1
                GROUP BY c.category, e.key
            ) summary
            ORDER BY (scope <> 'all'), scope, metric
            """;
    private static final String SUMMARY_CASES = """
            SELECT 'all' AS scope, count(*) AS cases FROM eval.eval_result WHERE run_ref = $1
            UNION ALL
            SELECT c.category AS scope, count(*) AS cases
            FROM eval.eval_result r JOIN eval.eval_case c ON c.id = r.case_ref
            WHERE r.run_ref = $1 GROUP BY c.category
            """;
    private static final String RESULTS_OF_RUN = """
            SELECT c.case_id, c.content_hash, c.category, c.question, c.reference_answer, c.expected_documents,
                   r.case_kind, r.scores::text AS scores, r.retrieved_documents, r.abstained, r.trace_id
            FROM eval.eval_result r JOIN eval.eval_case c ON c.id = r.case_ref
            WHERE r.run_ref = $1
            ORDER BY c.case_id
            """;
    private static final String METRICS_OF_RUNS = """
            SELECT r.run_ref AS run_ref, e.key AS metric,
                   avg((e.value #>> '{}')::numeric) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS mean,
                   count(*) FILTER (WHERE jsonb_typeof(e.value) = 'number') AS n
            FROM eval.eval_result r CROSS JOIN LATERAL jsonb_each(r.scores) e
            WHERE r.run_ref IN (:ids)
            GROUP BY r.run_ref, e.key
            """;

    private final DatabaseClient client;

    public R2dbcEvalHistoryAdapter(DatabaseClient client) {
        this.client = client;
    }

    @Override
    public Mono<RunListing> list(RunKind kind, String origin, int limit) {
        return Mono.defer(() -> read(kind, origin, limit)).onErrorMap(R2dbcEvalHistoryAdapter::translate);
    }

    @Override
    public Mono<Optional<StoredRun>> find(String runId) {
        return Mono.defer(() -> readRun(runId)).onErrorMap(R2dbcEvalHistoryAdapter::translate);
    }

    private Mono<Optional<StoredRun>> readRun(String runId) {
        return client.sql(FIND_RUN).bind(0, runId).map((row, metadata) -> headerRow(row)).one()
                .flatMap(header -> summaryOf(header.id()).flatMap(summary -> resultsOf(header.id())
                        .map(results -> Optional.of(header.toRun(summary, results)))))
                .defaultIfEmpty(Optional.empty());
    }

    private Mono<List<ScopeSummary>> summaryOf(long runRef) {
        return client.sql(SUMMARY_CASES).bind(0, runRef)
                .map((row, metadata) -> Map.entry(row.get("scope", String.class),
                        row.get("cases", Long.class).intValue()))
                .all().collectList().flatMap(caseEntries -> client.sql(SUMMARY_METRICS).bind(0, runRef)
                        .map((row, metadata) -> new ScopeMetric(row.get("scope", String.class),
                                row.get("metric", String.class), stat(row)))
                        .all().collectList().map(metricEntries -> {
                            Map<String, Integer> cases = new LinkedHashMap<>();
                            caseEntries.forEach(entry -> cases.put(entry.getKey(), entry.getValue()));
                            Map<String, Map<String, MetricStat>> metrics = new LinkedHashMap<>();
                            metricEntries.forEach(entry -> metrics
                                    .computeIfAbsent(entry.scope(), key -> new LinkedHashMap<>())
                                    .put(entry.metric(), entry.stat()));
                            return EvalRowConverter.summary(cases, metrics);
                        }));
    }

    private Mono<List<StoredResult>> resultsOf(long runRef) {
        return client.sql(RESULTS_OF_RUN).bind(0, runRef).map((row, metadata) -> new StoredResult(
                row.get("case_id", String.class), row.get("content_hash", String.class),
                row.get("category", String.class), row.get("question", String.class),
                row.get("reference_answer", String.class), strings(row, "expected_documents"),
                CaseKind.fromValue(row.get("case_kind", String.class)).orElseThrow(),
                EvalRowConverter.scores(row.get("scores", String.class)), strings(row, "retrieved_documents"),
                row.get("abstained", Boolean.class), row.get("trace_id", String.class))).all().collectList();
    }

    private static List<String> strings(Readable row, String column) {
        String[] values = row.get(column, String[].class);
        return values == null ? List.of() : List.of(values);
    }

    private static RunHeaderRow headerRow(Readable row) {
        return new RunHeaderRow(row.get("id", Long.class), row.get("run_id", String.class),
                RunKind.valueOf(row.get("kind", String.class)), row.get("started_at", OffsetDateTime.class),
                row.get("finished_at", OffsetDateTime.class), row.get("recorded_at", OffsetDateTime.class),
                row.get("origin", String.class), row.get("commit_sha", String.class),
                row.get("dataset_hash", String.class), row.get("cases_measured", Integer.class),
                row.get("cases_excluded", Integer.class), row.get("assistant_model", String.class),
                row.get("embedding_model", String.class), EvalRowConverter.prompts(row.get("prompts", String.class)),
                EvalRowConverter.judge(row.get("judge", String.class)),
                EvalRowConverter.evaluator(row.get("evaluator", String.class)),
                EvalRowConverter.retrievalConfig(row.get("retrieval_config", String.class)));
    }

    private Mono<RunListing> read(RunKind kind, String origin, int limit) {
        DatabaseClient.GenericExecuteSpec list = client.sql(LIST_RUNS).bind(0, kind.name());
        list = origin == null ? list.bindNull(1, String.class) : list.bind(1, origin);
        return list.bind(2, limit).map((row, metadata) -> runRow(row)).all().collectList()
                .flatMap(rows -> metricsOf(rows).flatMap(metrics -> origins(kind).map(origins -> {
                    List<RunListItem> items = rows.stream()
                            .map(row -> row.toItem(kind, metrics.getOrDefault(row.id(), Map.of()))).toList();
                    long totalAllOrigins = origins.stream().mapToLong(OriginCount::count).sum();
                    long total = origin == null ? totalAllOrigins : origins.stream()
                            .filter(count -> count.origin().equals(origin)).mapToLong(OriginCount::count).sum();
                    return new RunListing(kind, items, total, totalAllOrigins, origins);
                })));
    }

    private Mono<List<OriginCount>> origins(RunKind kind) {
        return client.sql(COUNT_BY_ORIGIN).bind(0, kind.name())
                .map((row, metadata) -> new OriginCount(row.get("origin", String.class), row.get("runs", Long.class)))
                .all().collectList();
    }

    private Mono<Map<Long, Map<String, MetricStat>>> metricsOf(List<RunRow> rows) {
        if (rows.isEmpty()) {
            return Mono.just(Map.of());
        }
        return client.sql(METRICS_OF_RUNS).bind("ids", rows.stream().map(RunRow::id).toList())
                .map((row, metadata) -> Map.entry(row.get("run_ref", Long.class),
                        new ScopeMetric(null, row.get("metric", String.class), stat(row))))
                .all().collectList().map(entries -> {
                    Map<Long, Map<String, MetricStat>> byRun = new HashMap<>();
                    entries.forEach(entry -> byRun.computeIfAbsent(entry.getKey(), key -> new LinkedHashMap<>())
                            .put(entry.getValue().metric(), entry.getValue().stat()));
                    return byRun;
                });
    }

    private static MetricStat stat(Readable row) {
        return EvalRowConverter.stat(row.get("mean", BigDecimal.class), row.get("n", Long.class).intValue());
    }

    private static RunRow runRow(Readable row) {
        return new RunRow(row.get("id", Long.class), row.get("run_id", String.class),
                row.get("started_at", OffsetDateTime.class), row.get("finished_at", OffsetDateTime.class),
                row.get("origin", String.class), row.get("commit_sha", String.class),
                row.get("assistant_model", String.class), EvalRowConverter.prompts(row.get("prompts", String.class)),
                row.get("cases_measured", Integer.class));
    }

    /** Only a database failure is translated; nothing else of the text of a run is ever put in an error. */
    static Throwable translate(Throwable error) {
        if (error instanceof DataAccessException || error instanceof TransactionException
                || error instanceof R2dbcException) {
            return new EvalStoreUnavailableException(error);
        }
        return error;
    }

    private record ScopeMetric(String scope, String metric, MetricStat stat) {
    }
}
