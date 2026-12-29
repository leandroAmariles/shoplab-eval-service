package com.shoplab.eval.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import io.r2dbc.postgresql.codec.Json;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.r2dbc.core.DatabaseClient;

/**
 * What changes at the driver boundary (research D-6), against a real database and in both directions: what the JDBC
 * side writes the reactive side reads the same, and the other way round. The JDBC side is the one the JDBC adapters use.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "shoplab.persistence.mode=jdbc")
class R2dbcTypesTests extends ReactivePersistenceIntegrationTestBase {

    private static final String HASH = "b".repeat(64);
    private static final Instant STARTED = Instant.parse("2026-11-21T14:02:11.123456Z");

    private static final String INSERT_RUN_JDBC = """
            INSERT INTO eval.eval_run (run_id, kind, started_at, finished_at, origin, commit_sha, dataset_hash,
                cases_measured, cases_excluded, embedding_model, prompts, judge, evaluator, retrieval_config)
            VALUES (?, ?, ?, ?, 'local', ?, ?, 1, 0, 'bge-m3', ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb)
            RETURNING id
            """;
    private static final String INSERT_RUN_R2DBC = """
            INSERT INTO eval.eval_run (run_id, kind, started_at, finished_at, origin, commit_sha, dataset_hash,
                cases_measured, cases_excluded, embedding_model, prompts, judge, evaluator, retrieval_config)
            VALUES (:runId, :kind, :startedAt, :finishedAt, 'local', :commitSha, :hash, 1, 0, 'bge-m3',
                CAST(:prompts AS jsonb), CAST(:judge AS jsonb), CAST(:evaluator AS jsonb), CAST(:config AS jsonb))
            RETURNING id
            """;

    @Autowired
    private DatabaseClient client;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void removeTestRows() {
        jdbc.update("DELETE FROM eval.eval_result WHERE run_ref IN (SELECT id FROM eval.eval_run "
                + "WHERE run_id LIKE 'types-%')");
        jdbc.update("DELETE FROM eval.eval_run WHERE run_id LIKE 'types-%'");
        jdbc.update("DELETE FROM eval.eval_case WHERE case_id ~ '^G95[0-9]$'");
    }

    private long insertRunWithR2dbc(String runId, String commit, String judge) {
        DatabaseClient.GenericExecuteSpec spec = client.sql(INSERT_RUN_R2DBC)
                .bind("runId", runId)
                .bind("kind", judge == null ? "RETRIEVAL" : "QUALITY")
                .bind("startedAt", OffsetDateTime.ofInstant(STARTED, ZoneOffset.UTC))
                .bind("finishedAt", OffsetDateTime.ofInstant(STARTED.plusSeconds(60), ZoneOffset.UTC))
                .bind("hash", HASH)
                .bind("prompts", "[{\"name\":\"chat-system\",\"version\":null}]")
                .bind("config", "{\"top_k\":4}");
        spec = commit == null ? spec.bindNull("commitSha", String.class) : spec.bind("commitSha", commit);
        spec = judge == null ? spec.bindNull("judge", String.class).bindNull("evaluator", String.class)
                : spec.bind("judge", judge).bind("evaluator", "{\"library\":\"ragas\"}");
        return spec.map((row, metadata) -> row.get("id", Long.class)).one().block();
    }

    @Test
    void jsonbWrittenAsAStringWithACastIsReadAsTheSameJsonByJdbc() {
        insertRunWithR2dbc("types-json", null, "{\"model\":\"judge\",\"seed\":42}");

        Map<String, Object> row = jdbc.queryForMap("SELECT prompts::text AS prompts, judge::text AS judge, "
                + "jsonb_typeof(judge) AS judge_type, retrieval_config ->> 'top_k' AS top_k FROM eval.eval_run "
                + "WHERE run_id = 'types-json'");
        assertThat(row.get("prompts")).isEqualTo("[{\"name\": \"chat-system\", \"version\": null}]");
        assertThat(row.get("judge")).isEqualTo("{\"seed\": 42, \"model\": \"judge\"}");
        assertThat(row.get("judge_type")).isEqualTo("object");
        assertThat(row.get("top_k")).isEqualTo("4");
    }

    @Test
    void aNullJsonbIsASqlNullNotTheJsonNull() {
        insertRunWithR2dbc("types-json-null", null, null);

        assertThat(jdbc.queryForObject("SELECT judge IS NULL FROM eval.eval_run WHERE run_id = 'types-json-null'",
                Boolean.class)).isTrue();
    }

    @Test
    void jsonbCanAlsoBeWrittenAsAJsonValue() {
        long id = client.sql("INSERT INTO eval.eval_run (run_id, kind, started_at, finished_at, origin, dataset_hash, "
                + "cases_measured, cases_excluded, embedding_model, prompts, retrieval_config) VALUES "
                + "('types-json-value', 'RETRIEVAL', now(), now(), 'local', $1, 1, 0, 'bge-m3', $2, $3) "
                + "RETURNING id").bind(0, HASH).bind(1, Json.of("[]")).bind(2, Json.of("{\"depth\":50}"))
                .map((row, metadata) -> row.get("id", Long.class)).one().block();

        assertThat(id).isPositive();
        assertThat(jdbc.queryForObject("SELECT retrieval_config ->> 'depth' FROM eval.eval_run WHERE id = ?",
                String.class, id)).isEqualTo("50");
    }

    @Test
    void jsonbWrittenByJdbcIsReadAsTextAndAsJson() {
        jdbc.queryForObject(INSERT_RUN_JDBC, Long.class, "types-json-read", "QUALITY", STARTED.atOffset(ZoneOffset.UTC),
                STARTED.atOffset(ZoneOffset.UTC), null, HASH, "[]", "{\"model\":\"judge\"}",
                "{\"library\":\"ragas\"}", "{\"top_k\":4}");

        Map<String, Object> row = client.sql("SELECT judge::text AS as_text, judge AS as_json, evaluator "
                + "FROM eval.eval_run WHERE run_id = 'types-json-read'").fetch().one().block();

        assertThat(row.get("as_text")).isEqualTo("{\"model\": \"judge\"}");
        assertThat(row.get("as_json")).isInstanceOf(Json.class);
        assertThat(((Json) row.get("as_json")).asString()).isEqualTo("{\"model\": \"judge\"}");
        assertThat(row.get("evaluator")).isInstanceOf(Json.class);
    }

    @Test
    void timestamptzKeepsTheInstantInBothDirections() {
        insertRunWithR2dbc("types-time-r2dbc", null, null);
        jdbc.queryForObject(INSERT_RUN_JDBC, Long.class, "types-time-jdbc", "RETRIEVAL",
                STARTED.atOffset(ZoneOffset.UTC), STARTED.plusSeconds(60).atOffset(ZoneOffset.UTC), null, HASH, "[]",
                null, null, "{}");

        for (String runId : List.of("types-time-r2dbc", "types-time-jdbc")) {
            OffsetDateTime read = client.sql("SELECT started_at FROM eval.eval_run WHERE run_id = $1").bind(0, runId)
                    .map((row, metadata) -> row.get("started_at", OffsetDateTime.class)).one().block();
            Instant viaJdbc = jdbc.queryForObject("SELECT started_at FROM eval.eval_run WHERE run_id = ?",
                    OffsetDateTime.class, runId).toInstant();

            assertThat(read.toInstant()).as(runId).isEqualTo(STARTED).isEqualTo(viaJdbc);
        }
    }

    @Test
    void textArraysIncludingTheEmptyOneAndNullableColumnsGoInAndComeOutAsStringArrays() {
        long run = insertRunWithR2dbc("types-array", "a".repeat(40), null);
        long caseWithDocs = client.sql("INSERT INTO eval.eval_case (case_id, content_hash, category, question, "
                + "reference_answer, expected_documents) VALUES ('G950', $1, 'payments', 'q', 'a', $2) RETURNING id")
                .bind(0, HASH).bind(1, new String[] {"payments-01", "payments-02"})
                .map((row, metadata) -> row.get("id", Long.class)).one().block();
        long caseWithoutDocs = client.sql("INSERT INTO eval.eval_case (case_id, content_hash, category, question, "
                + "reference_answer, expected_documents) VALUES ('G951', $1, 'payments', 'q', 'a', $2) RETURNING id")
                .bind(0, HASH).bind(1, new String[0]).map((row, metadata) -> row.get("id", Long.class)).one().block();
        for (long caseRef : new long[] {caseWithDocs, caseWithoutDocs}) {
            client.sql("INSERT INTO eval.eval_result (run_ref, case_ref, case_kind, scores, retrieved_documents, "
                    + "abstained, trace_id) VALUES ($1, $2, 'answered', CAST($3 AS jsonb), $4, $5, $6)")
                    .bind(0, run).bind(1, caseRef).bind(2, "{\"faithfulness\":0.5}")
                    .bind(3, caseRef == caseWithDocs ? new String[] {"payments-02", "payments-01"} : new String[0])
                    .bindNull(4, Boolean.class).bindNull(5, String.class).fetch().rowsUpdated().block();
        }

        Map<Long, List<String>> expectedByJdbc = Map.of(
                caseWithDocs, jdbc.queryForObject("SELECT array_to_string(expected_documents, ',') FROM eval.eval_case "
                        + "WHERE id = ?", String.class, caseWithDocs).lines().toList(),
                caseWithoutDocs, jdbc.queryForObject("SELECT array_to_string(expected_documents, ',') "
                        + "FROM eval.eval_case WHERE id = ?", String.class, caseWithoutDocs).lines().toList());
        assertThat(expectedByJdbc.get(caseWithDocs)).containsExactly("payments-01,payments-02");

        List<Map<String, Object>> rows = client.sql("SELECT c.case_id, c.expected_documents, r.retrieved_documents, "
                + "r.abstained, r.trace_id FROM eval.eval_result r JOIN eval.eval_case c ON c.id = r.case_ref "
                + "WHERE r.run_ref = $1 ORDER BY c.case_id").bind(0, run).fetch().all().collectList().block();
        assertThat((String[]) rows.get(0).get("expected_documents")).containsExactly("payments-01", "payments-02");
        assertThat((String[]) rows.get(0).get("retrieved_documents")).containsExactly("payments-02", "payments-01");
        assertThat((String[]) rows.get(1).get("expected_documents")).isEmpty();
        assertThat((String[]) rows.get(1).get("retrieved_documents")).isEmpty();
        assertThat(rows.get(0).get("abstained")).isNull();
        assertThat(rows.get(0).get("trace_id")).isNull();
    }

    @Test
    void textArraysWrittenByJdbcAreReadAsStringArrays() {
        jdbc.update("INSERT INTO eval.eval_case (case_id, content_hash, category, question, reference_answer, "
                + "expected_documents) VALUES ('G952', ?, 'payments', 'q', 'a', ARRAY['x','y'])", HASH);

        String[] documents = client.sql("SELECT expected_documents FROM eval.eval_case WHERE case_id = 'G952'")
                .map((row, metadata) -> row.get("expected_documents", String[].class)).one().block();

        assertThat(documents).containsExactly("x", "y");
    }

    @Test
    void numericIsABigDecimalAndAnAverageWithoutValuesIsNull() {
        Map<String, Object> row = client.sql("SELECT avg(v)::numeric AS mean, avg(w)::numeric AS none "
                + "FROM (VALUES (0.5::numeric, NULL::numeric), (1.0::numeric, NULL::numeric)) t(v, w)")
                .fetch().one().block();

        assertThat(row.get("mean")).isInstanceOf(BigDecimal.class);
        assertThat(((BigDecimal) row.get("mean")).doubleValue()).isEqualTo(0.75);
        assertThat(row.get("none")).isNull();
    }

    @Test
    void countIsALongAndReturningIdIsALong() {
        long id = insertRunWithR2dbc("types-count", null, null);

        Object count = client.sql("SELECT count(*) FROM eval.eval_run WHERE id = $1").bind(0, id).fetch().one()
                .block().get("count");

        assertThat(count).isInstanceOf(Long.class).isEqualTo(1L);
        assertThat(id).isPositive();
    }

    @Test
    void bindingANullWithoutATypeFailsBeforeReachingTheDatabase() {
        assertThatThrownBy(() -> client.sql("SELECT $1::text").bind(0, (Object) null).fetch().one().block())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aListOfIdsIsExpandedInAnInClauseAndAnArrayWorksWithAny() {
        long first = insertRunWithR2dbc("types-in-1", null, null);
        long second = insertRunWithR2dbc("types-in-2", null, null);

        List<String> expanded = client.sql("SELECT run_id FROM eval.eval_run WHERE id IN (:ids) ORDER BY run_id")
                .bind("ids", List.of(first, second)).map((row, metadata) -> row.get("run_id", String.class)).all()
                .collectList().block();
        List<String> any = client.sql("SELECT run_id FROM eval.eval_run WHERE id = ANY($1) ORDER BY run_id")
                .bind(0, new Long[] {first, second}).map((row, metadata) -> row.get("run_id", String.class)).all()
                .collectList().block();

        assertThat(expanded).containsExactly("types-in-1", "types-in-2");
        assertThat(any).isEqualTo(expanded);
    }
}
