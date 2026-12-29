package com.shoplab.eval.infrastructure.out.persistence;

import static com.shoplab.eval.EvalRunFixtures.hashed;
import static com.shoplab.eval.EvalRunFixtures.qualityResult;
import static com.shoplab.eval.EvalRunFixtures.scores;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.shoplab.eval.EvalRunFixtures;
import com.shoplab.eval.EvalRunFixtures.Builder;
import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.domain.exception.EvalRunAlreadyExistsException;
import com.shoplab.eval.domain.exception.EvalRunInvalidException;
import com.shoplab.eval.domain.model.EvalCase;
import com.shoplab.eval.domain.model.EvalRun;
import com.shoplab.eval.domain.model.MetricStat;
import com.shoplab.eval.domain.model.OriginCount;
import com.shoplab.eval.domain.model.RetrievalConfig;
import com.shoplab.eval.domain.model.RunListItem;
import com.shoplab.eval.domain.model.RunListing;
import com.shoplab.eval.domain.model.SavedRun;
import com.shoplab.eval.domain.model.ScopeSummary;
import com.shoplab.eval.domain.model.StoredResult;
import com.shoplab.eval.domain.model.StoredRun;
import com.shoplab.eval.domain.model.enums.CaseKind;
import com.shoplab.eval.domain.model.enums.PromptSource;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import com.shoplab.eval.support.SqlFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * One battery for the two ports ({@link EvalRunStorePort} and {@link EvalHistoryPort}) and the two adapters: the
 * subclasses only fix {@code shoplab.persistence.mode}, so "the same guarantees" does not depend on two copies of the
 * tests being kept alike. A real PostgreSQL; chains run with {@link StepVerifier} and a deadline, never with
 * {@code block()}; rows are seeded, counted and cleaned with {@link SqlFixtures}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
public abstract class EvalPersistencePortContractTests extends ReactivePersistenceIntegrationTestBase {

    private static final Duration DEADLINE = Duration.ofSeconds(10);
    private static final Instant T0 = Instant.parse("2026-11-21T10:00:00Z");

    @Autowired
    protected EvalRunStorePort store;

    @Autowired
    protected EvalHistoryPort history;

    @Autowired
    protected SqlFixtures sql;

    @AfterEach
    void removeTestRows() {
        sql.update("DELETE FROM eval.eval_result WHERE run_ref IN (SELECT id FROM eval.eval_run "
                + "WHERE run_id ~ '^(adapter|fnd|lst)-')");
        sql.update("DELETE FROM eval.eval_run WHERE run_id ~ '^(adapter|fnd|lst)-'");
        sql.update("DELETE FROM eval.eval_case WHERE case_id ~ $1", "^G[5-8][0-9]{2}$");
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    protected static <T> T await(Mono<T> mono) {
        AtomicReference<T> value = new AtomicReference<>();
        StepVerifier.create(mono).consumeNextWith(value::set).expectComplete().verify(DEADLINE);
        return value.get();
    }

    protected static Throwable awaitError(Mono<?> mono) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        StepVerifier.create(mono).expectErrorSatisfies(error::set).verify(DEADLINE);
        return error.get();
    }

    private SavedRun save(Builder run) {
        return await(store.save(hashed(run.build())));
    }

    private int count(String query, Object... args) {
        return sql.count(query, args);
    }

    private int resultsOf(String runId) {
        return count("SELECT count(*) FROM eval.eval_result r JOIN eval.eval_run u ON u.id = r.run_ref "
                + "WHERE u.run_id = $1", runId);
    }

    private StoredRun find(String runId) {
        return await(history.find(runId)).orElseThrow();
    }

    // ---- EvalRunStorePort: save ------------------------------------------------------------------------------

    @Test
    void aRunIsSavedWholeWithOneResultPerCase() {
        SavedRun saved = save(EvalRunFixtures.quality("adapter-whole", 8));

        assertThat(saved).isEqualTo(new SavedRun("adapter-whole", RunKind.QUALITY, 3, 3));
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-whole'")).isEqualTo(1);
        assertThat(resultsOf("adapter-whole")).isEqualTo(3);
        assertThat(sql.queryForList("SELECT kind, origin, assistant_model, embedding_model, cases_measured, "
                + "cases_excluded, commit_sha FROM eval.eval_run WHERE run_id = 'adapter-whole'").get(0))
                .containsEntry("kind", "QUALITY").containsEntry("assistant_model", "llama3.2:3b")
                .containsEntry("cases_measured", 3).containsEntry("cases_excluded", 24)
                .containsEntry("commit_sha", EvalRunFixtures.COMMIT);
    }

    @Test
    void theParametersOfTheRunAreKeptWithTheVersionOfEveryPrompt() {
        save(EvalRunFixtures.quality("adapter-params", 8));

        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-params' AND prompts @> "
                + "'[{\"name\":\"chat-context\",\"version\":2,\"source\":\"LANGFUSE\",\"pinned\":true}]'::jsonb"))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-params' AND "
                + "prompts @> '[{\"name\":\"chat-empty-context\",\"version\":null,\"source\":\"DEFAULT\"}]'::jsonb"))
                .isEqualTo(1);
        assertThat(sql.queryForList("SELECT judge ->> 'model' AS judge, evaluator ->> 'library_version' AS library, "
                + "retrieval_config ->> 'top_k' AS top_k, retrieval_config ->> 'similarity_threshold' AS threshold "
                + "FROM eval.eval_run WHERE run_id = 'adapter-params'").get(0))
                .containsEntry("judge", "judge").containsEntry("library", "0.4.4")
                .containsEntry("top_k", "4").containsEntry("threshold", "0.6");
    }

    @Test
    void anEmptyScoreAndAZeroAreDifferentThingsInTheDatabase() {
        Builder run = EvalRunFixtures.quality("adapter-empty", 8);
        run.mapResult(0, result -> qualityResult(result.evalCase(), 0.0, null, 1.0));
        save(run);

        Map<String, Object> row = sql.queryForList("""
                SELECT jsonb_typeof(scores -> 'faithfulness') AS zero,
                       jsonb_typeof(scores -> 'answer_relevancy') AS empty,
                       (scores ->> 'faithfulness')::numeric AS zero_value,
                       scores ->> 'answer_relevancy' AS empty_value
                FROM eval.eval_result r JOIN eval.eval_case c ON c.id = r.case_ref WHERE c.case_id = 'G801'
                """).get(0);
        assertThat(row).containsEntry("zero", "number").containsEntry("empty", "null");
        assertThat(row.get("empty_value")).isNull();
        assertThat(((Number) row.get("zero_value")).doubleValue()).isZero();
    }

    @Test
    void theMeansRecalculatedFromTheResultsAreTheOnesThatWentIn() {
        save(EvalRunFixtures.quality("adapter-means", 8));

        String query = "SELECT round(avg((scores ->> $1)::numeric), 4) AS mean, count(scores ->> $1) AS n "
                + "FROM eval.eval_result WHERE run_ref = (SELECT id FROM eval.eval_run WHERE run_id = 'adapter-means')";
        assertMean(query, "faithfulness", 0.75);
        assertMean(query, "answer_relevancy", 0.65);
        assertMean(query, "context_precision", 0.55);
    }

    private void assertMean(String query, String metric, double expected) {
        Map<String, Object> row = sql.queryForList(query, metric).get(0);
        assertThat(row).containsEntry("n", 2L);
        assertThat(((Number) row.get("mean")).doubleValue()).isEqualTo(expected);
    }

    @Test
    void theRankAndTheDocumentsOfARetrievalRunAreKeptInOrder() {
        SavedRun saved = save(EvalRunFixtures.retrieval("adapter-retrieval", 8));

        assertThat(saved).isEqualTo(new SavedRun("adapter-retrieval", RunKind.RETRIEVAL, 2, 2));
        assertThat(sql.queryForObject("SELECT retrieval_config ->> 'depth' FROM eval.eval_run "
                + "WHERE run_id = 'adapter-retrieval'", String.class)).isEqualTo("50");
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-retrieval' "
                + "AND judge IS NULL AND evaluator IS NULL AND prompts = '[]'::jsonb")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM eval.eval_result r JOIN eval.eval_run u ON u.id = r.run_ref "
                + "WHERE u.run_id = 'adapter-retrieval' AND jsonb_exists(r.scores, 'reciprocal_rank') "
                + "AND r.abstained IS NULL AND r.trace_id IS NULL")).isEqualTo(2);
    }

    @Test
    void theSearchModeOfARetrievalRunIsKeptAndARunWithoutOneKeepsNone() {
        Builder hybrid = EvalRunFixtures.retrieval("adapter-mode-hybrid", 8);
        hybrid.retrievalConfig = new RetrievalConfig(4, 0.6, 8000, 50, List.of(1, 3, 5), "hybrid");
        save(hybrid);
        save(EvalRunFixtures.retrieval("adapter-mode-old", 8));

        assertThat(find("adapter-mode-hybrid").retrievalConfig().searchMode()).isEqualTo("hybrid");
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-mode-hybrid' AND "
                + "retrieval_config ->> 'search_mode' = 'hybrid'")).isEqualTo(1);
        assertThat(find("adapter-mode-old").retrievalConfig().searchMode()).isNull();
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-mode-old' AND "
                + "retrieval_config -> 'search_mode' IS NULL")).isEqualTo(1);
    }

    @Test
    void theSameCaseIsSharedBetweenRunsAndNeedsNoNewRevision() {
        save(EvalRunFixtures.quality("adapter-share-a", 8));

        SavedRun second = save(EvalRunFixtures.quality("adapter-share-b", 8));

        assertThat(second.newCaseRevisions()).isZero();
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id = 'G801'")).isEqualTo(1);
        assertThat(count("SELECT count(DISTINCT case_ref) FROM eval.eval_result r JOIN eval.eval_case c "
                + "ON c.id = r.case_ref WHERE c.case_id = 'G801'")).isEqualTo(1);
    }

    @Test
    void aCaseWhoseContentChangedIsANewRevisionAndTheOldResultKeepsItsOwn() {
        save(EvalRunFixtures.quality("adapter-edit-a", 8));
        Builder edited = EvalRunFixtures.quality("adapter-edit-b", 8);
        edited.mapCase(0, c -> new EvalCase(c.caseId(), null, c.category(), c.question() + " (reescrita)",
                c.referenceAnswer(), c.expectedDocuments()));

        SavedRun second = save(edited);

        assertThat(second.newCaseRevisions()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id = 'G801'")).isEqualTo(2);
        assertThat(sql.queryForList("""
                SELECT c.question FROM eval.eval_result r JOIN eval.eval_case c ON c.id = r.case_ref
                JOIN eval.eval_run u ON u.id = r.run_ref WHERE u.run_id = 'adapter-edit-a' AND c.case_id = 'G801'
                """, String.class)).singleElement().asString().doesNotContain("reescrita");
    }

    @Test
    void aFailureAfterTheFirstWriteLeavesNothingBehindNotEvenTheCaseRevisionsAlreadyInserted() {
        Builder run = EvalRunFixtures.quality("adapter-halfway", 8);
        run.withScores(1, scores("faithfulness", 5.0, "answer_relevancy", 0.5, "context_precision", 0.5));

        assertThat(awaitError(store.save(hashed(run.build())))).isInstanceOf(EvalRunInvalidException.class);

        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-halfway'")).isZero();
        assertThat(resultsOf("adapter-halfway")).isZero();
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id ~ $1", "^G8[0-9]{2}$")).isZero();
    }

    @Test
    void aRunIdThatAlreadyExistsIsAConflictAndChangesNothing() {
        save(EvalRunFixtures.quality("adapter-twice", 8));

        assertThat(awaitError(store.save(hashed(EvalRunFixtures.quality("adapter-twice", 8).build()))))
                .isInstanceOf(EvalRunAlreadyExistsException.class);

        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-twice'")).isEqualTo(1);
        assertThat(resultsOf("adapter-twice")).isEqualTo(3);
    }

    @Test
    void aCaseRepeatedInsideTheSameRunIsAnInvalidRunNotAConflictOfTheRunId() {
        Builder run = EvalRunFixtures.quality("adapter-repeat", 8);
        run.results.add(run.results.get(0));

        Throwable error = awaitError(store.save(hashed(run.build())));

        assertThat(error).isInstanceOf(EvalRunInvalidException.class)
                .isNotInstanceOf(EvalRunAlreadyExistsException.class);
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-repeat'")).isZero();
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id ~ $1", "^G8[0-9]{2}$")).isZero();
    }

    @Test
    void twoSavesOfTheSameRunIdAtTheSameTimeLeaveExactlyOneWholeRun() {
        EvalRun first = hashed(EvalRunFixtures.quality("adapter-race", 8).build());
        EvalRun second = hashed(EvalRunFixtures.quality("adapter-race", 7).build());

        List<Object> outcomes = await(Mono.zip(attempt(first), attempt(second)).map(pair -> List.of(pair.getT1(),
                pair.getT2())));

        assertThat(outcomes).hasSize(2).hasAtLeastOneElementOfType(SavedRun.class)
                .hasAtLeastOneElementOfType(EvalRunAlreadyExistsException.class);
        assertThat(count("SELECT count(*) FROM eval.eval_run WHERE run_id = 'adapter-race'")).isEqualTo(1);
        assertThat(resultsOf("adapter-race")).isEqualTo(3);
        // The loser rolled back with its case revisions: only the three cases of the winner remain (G701.. or G801..).
        assertThat(count("SELECT count(*) FROM eval.eval_case WHERE case_id ~ '^G[78]0[0-9]$'")).isEqualTo(3);
        // No cleanup here: which of the two wins is not decided, and the winner's results still reference its cases.
        // Both saves have finished (zip waits for both), and removeTestRows deletes results, runs and then cases.
    }

    private Mono<Object> attempt(EvalRun run) {
        return Mono.defer(() -> store.save(run)).<Object>map(saved -> saved).onErrorResume(Mono::just);
    }

    @Test
    void aSavedRunIsFoundWithItsKindAndItsMoments() {
        save(EvalRunFixtures.quality("adapter-find", 8));

        assertThat(await(store.find("adapter-find"))).hasValueSatisfying(found -> {
            assertThat(found.runId()).isEqualTo("adapter-find");
            assertThat(found.kind()).isEqualTo(RunKind.QUALITY);
            assertThat(found.startedAt()).isEqualTo(Instant.parse("2026-11-21T14:02:11Z"));
            assertThat(found.recordedAt()).isNotNull();
        });
    }

    @Test
    void aRunThatWasNeverSavedIsNotFound() {
        assertThat(await(store.find("adapter-never"))).isEmpty();
    }

    // ---- EvalHistoryPort: find ------------------------------------------------------------------------------

    private void seedFind() {
        // q1: quality; G701 payments answered, G702 returns answered, G703 payments without answer.
        Builder q1 = EvalRunFixtures.quality("fnd-q1", 7);
        q1.mapCase(1, c -> new EvalCase(c.caseId(), null, "returns", c.question(), c.referenceAnswer(),
                c.expectedDocuments()));
        save(q1);
        // q2: later; the question of G701 was rewritten, so it is another revision of the case.
        Builder q2 = EvalRunFixtures.quality("fnd-q2", 7);
        q2.startedAt = Instant.parse("2026-11-22T10:00:00Z");
        q2.finishedAt = Instant.parse("2026-11-22T10:09:00Z");
        q2.commitSha = null;
        q2.assistantModel = null;
        q2.mapCase(0, c -> new EvalCase(c.caseId(), null, c.category(), "Pregunta reescrita sobre el boleto vencido",
                c.referenceAnswer(), c.expectedDocuments()));
        q2.mapCase(1, c -> new EvalCase(c.caseId(), null, "returns", c.question(), c.referenceAnswer(),
                c.expectedDocuments()));
        save(q2);
        save(EvalRunFixtures.retrieval("fnd-r1", 7));
    }

    private static ScopeSummary scope(StoredRun run, String scope) {
        return run.summary().stream().filter(s -> s.scope().equals(scope)).findFirst().orElseThrow();
    }

    private static StoredResult result(StoredRun run, String caseId) {
        return run.results().stream().filter(r -> r.caseId().equals(caseId)).findFirst().orElseThrow();
    }

    @Test
    void aRunThatDoesNotExistIsEmpty() {
        assertThat(await(history.find("fnd-nobody"))).isEmpty();
    }

    @Test
    void theParametersOfAQualityRunComeCompleteWithTheJudgeAndTheEvaluator() {
        seedFind();

        StoredRun run = find("fnd-q1");

        assertThat(run.kind()).isEqualTo(RunKind.QUALITY);
        assertThat(run.origin()).isEqualTo("local");
        assertThat(run.commitSha()).isEqualTo(EvalRunFixtures.COMMIT);
        assertThat(run.datasetHash()).isEqualTo(EvalRunFixtures.DATASET_HASH);
        assertThat(run.casesMeasured()).isEqualTo(3);
        assertThat(run.casesExcluded()).isEqualTo(24);
        assertThat(run.assistantModel()).isEqualTo("llama3.2:3b");
        assertThat(run.embeddingModel()).isEqualTo("bge-m3");
        assertThat(run.startedAt()).isEqualTo(Instant.parse("2026-11-21T14:02:11Z"));
        assertThat(run.recordedAt()).isNotNull();
        assertThat(run.finishedAt()).isAfter(run.startedAt());
        assertThat(run.prompts()).hasSize(4);
        assertThat(run.prompts().get(2).name()).isEqualTo("chat-context");
        assertThat(run.prompts().get(2).version()).isEqualTo(2);
        assertThat(run.prompts().get(2).pinned()).isTrue();
        assertThat(run.prompts().get(3).version()).isNull();
        assertThat(run.prompts().get(3).source()).isEqualTo(PromptSource.DEFAULT);
        assertThat(run.judge().model()).isEqualTo("judge");
        assertThat(run.judge().underlyingModel()).isEqualTo("ollama_chat/qwen2.5:7b");
        assertThat(run.judge().temperature()).isEqualTo(0.0);
        assertThat(run.judge().seed()).isEqualTo(7);
        assertThat(run.judge().maxInputChars()).isEqualTo(24000);
        assertThat(run.evaluator().library()).isEqualTo("ragas");
        assertThat(run.evaluator().libraryVersion()).isEqualTo("0.4.4");
        assertThat(run.evaluator().judgmentInstructionsVersion()).isEqualTo("2");
        assertThat(run.retrievalConfig().topK()).isEqualTo(4);
        assertThat(run.retrievalConfig().similarityThreshold()).isEqualTo(0.6);
        assertThat(run.retrievalConfig().maxContextCharacters()).isEqualTo(8000);
        assertThat(run.retrievalConfig().depth()).isNull();
        assertThat(run.retrievalConfig().ks()).isNull();
    }

    @Test
    void aRetrievalRunHasNoJudgeAndKeepsTheDepthAndTheKs() {
        seedFind();

        StoredRun run = find("fnd-r1");

        assertThat(run.kind()).isEqualTo(RunKind.RETRIEVAL);
        assertThat(run.judge()).isNull();
        assertThat(run.evaluator()).isNull();
        assertThat(run.prompts()).isEmpty();
        assertThat(run.retrievalConfig().depth()).isEqualTo(50);
        assertThat(run.retrievalConfig().ks()).containsExactly(1, 3, 5);
    }

    @Test
    void whatTheRunDidNotKnowComesAsNullAndIsNeverInvented() {
        seedFind();

        StoredRun run = find("fnd-q2");

        assertThat(run.commitSha()).isNull();
        assertThat(run.assistantModel()).isNull();
    }

    @Test
    void theSummaryHasTheWholeSetAndEachCategoryWithTheirCasesAndMeans() {
        seedFind();

        StoredRun run = find("fnd-q1");

        assertThat(run.summary()).extracting(ScopeSummary::scope).containsExactly("all", "payments", "returns");
        ScopeSummary all = scope(run, "all");
        assertThat(all.cases()).isEqualTo(3);
        // faithfulness: 1.0 and 0.5 (the case without answer is null) -> 0.75 over 2 cases.
        assertThat(all.metrics().get("faithfulness").mean()).isCloseTo(0.75, within(1e-9));
        assertThat(all.metrics().get("faithfulness").n()).isEqualTo(2);
        assertThat(all.metrics().get("answer_relevancy").n()).isEqualTo(2);
        ScopeSummary payments = scope(run, "payments");
        assertThat(payments.cases()).isEqualTo(2);
        assertThat(payments.metrics().get("faithfulness")).isEqualTo(new MetricStat(1.0, 1));
        ScopeSummary returns = scope(run, "returns");
        assertThat(returns.cases()).isEqualTo(1);
        assertThat(returns.metrics().get("faithfulness")).isEqualTo(new MetricStat(0.5, 1));
    }

    @Test
    void aMetricWithoutAnyValueInAScopeIsAGapThere() {
        seedFind();
        Builder only = EvalRunFixtures.quality("fnd-q3", 7);
        only.results.remove(1);
        only.results.remove(0);
        save(only);

        MetricStat faithfulness = scope(find("fnd-q3"), "payments").metrics().get("faithfulness");

        assertThat(faithfulness.mean()).isNull();
        assertThat(faithfulness.n()).isZero();
    }

    @Test
    void theResultsComeOrderedByCaseWithTheScoresAndTheDocumentsAsTheyWereSaved() {
        seedFind();

        StoredRun run = find("fnd-q1");

        assertThat(run.results()).extracting(StoredResult::caseId).containsExactly("G701", "G702", "G703");
        StoredResult first = result(run, "G701");
        assertThat(first.caseKind()).isEqualTo(CaseKind.ANSWERED);
        assertThat(first.scores().get("faithfulness")).isEqualTo(1.0);
        assertThat(first.scores().get("answer_relevancy")).isEqualTo(0.9);
        assertThat(first.retrievedDocuments()).containsExactly(EvalRunFixtures.DOCUMENT, EvalRunFixtures.DOCUMENT);
        assertThat(first.expectedDocuments()).containsExactly(EvalRunFixtures.DOCUMENT);
        assertThat(first.abstained()).isFalse();
        assertThat(first.traceId()).isEqualTo("traceg701");
        assertThat(first.revision()).hasSize(64);
    }

    @Test
    void aMetricWithoutValueStaysNullAndAZeroStaysAZero() {
        Builder zeros = EvalRunFixtures.quality("fnd-q4", 7);
        zeros.withScores(0, scores("faithfulness", 0.0, "answer_relevancy", null, "context_precision", 0.0));
        save(zeros);

        StoredResult first = result(find("fnd-q4"), "G701");

        assertThat(first.scores()).containsEntry("faithfulness", 0.0).containsEntry("context_precision", 0.0);
        assertThat(first.scores()).containsKey("answer_relevancy");
        assertThat(first.scores().get("answer_relevancy")).isNull();
    }

    @Test
    void aCaseWithoutAnswerKeepsOnlyTheFaithfulnessAndAbstainedAndNullsStayNull() {
        seedFind();

        StoredResult unanswered = result(find("fnd-q1"), "G703");

        assertThat(unanswered.caseKind()).isEqualTo(CaseKind.UNANSWERED);
        assertThat(unanswered.scores()).containsOnlyKeys("faithfulness");
        assertThat(unanswered.expectedDocuments()).isEmpty();
        assertThat(unanswered.retrievedDocuments()).isEmpty();
        assertThat(unanswered.abstained()).isTrue();
        assertThat(unanswered.traceId()).isNull();
    }

    @Test
    void aRunKeepsTheCaseAsItWasWhenItWasMeasuredEvenIfTheCaseWasRewrittenLater() {
        seedFind();

        StoredResult before = result(find("fnd-q1"), "G701");
        StoredResult after = result(find("fnd-q2"), "G701");

        assertThat(before.question()).contains("Mi boleto venció");
        assertThat(after.question()).isEqualTo("Pregunta reescrita sobre el boleto vencido");
        assertThat(before.revision()).isNotEqualTo(after.revision());
        // The cases that did not change keep the revision.
        assertThat(result(find("fnd-q1"), "G702").revision()).isEqualTo(result(find("fnd-q2"), "G702").revision());
    }

    @Test
    void theResultsOfARetrievalRunCarryTheMetricsOfEachKAndNoAbstainedNorTrace() {
        seedFind();

        StoredResult first = result(find("fnd-r1"), "G701");

        assertThat(first.scores()).containsKeys("hit_at_1", "recall_at_3", "reciprocal_rank");
        assertThat(first.traceId()).isNull();
        assertThat(first.abstained()).isNull();
    }

    @Test
    void theListOfPromptsKeepsTheOrderTheyWereSaved() {
        seedFind();

        assertThat(find("fnd-q1").prompts()).extracting(prompt -> prompt.name())
                .containsExactly("chat-system", "chat-small-talk", "chat-context", "chat-empty-context");
    }

    // ---- EvalHistoryPort: list ------------------------------------------------------------------------------

    private static Builder quality(String runId, int base, String origin, int hoursAfter) {
        Builder builder = EvalRunFixtures.quality(runId, base);
        builder.origin = origin;
        builder.startedAt = T0.plus(Duration.ofHours(hoursAfter));
        builder.finishedAt = builder.startedAt.plusSeconds(600);
        return builder;
    }

    private void seedList() {
        // o1: quality a (10:00), b (11:00), c (12:00); retrieval d (13:00). o2: quality e (14:00).
        save(quality("lst-a", 5, "lst-o1", 0));
        save(quality("lst-b", 5, "lst-o1", 1).mapResult(0,
                r -> EvalRunFixtures.qualityResult(r.evalCase(), 0.9, 0.8, 0.7)));
        // c: nobody could compute the faithfulness: it is a gap, not a zero.
        Builder c = quality("lst-c", 5, "lst-o1", 2);
        c.withScores(0, scores("faithfulness", null, "answer_relevancy", 0.6, "context_precision", 0.5));
        c.withScores(1, scores("faithfulness", null, "answer_relevancy", 0.4, "context_precision", 0.3));
        save(c);
        Builder d = EvalRunFixtures.retrieval("lst-d", 6);
        d.origin = "lst-o1";
        d.startedAt = T0.plus(Duration.ofHours(3));
        d.finishedAt = d.startedAt.plusSeconds(60);
        // Only k = 1 was asked in this run: the metrics of k = 3 and 5 are not a gap, they are not there.
        d.withScores(0, scores("hit_at_1", 1, "recall_at_1", 1, "reciprocal_rank", 1.0));
        d.withScores(1, scores("hit_at_1", 0, "recall_at_1", 0, "reciprocal_rank", 0.5));
        save(d);
        save(quality("lst-e", 5, "lst-o2", 4));
    }

    private RunListing list(RunKind kind, String origin, int limit) {
        return await(history.list(kind, origin, limit));
    }

    private static RunListItem run(RunListing listing, String runId) {
        return listing.runs().stream().filter(item -> item.runId().equals(runId)).findFirst().orElseThrow();
    }

    @Test
    void theMeanAndTheCountOfEachMetricIgnoreTheCasesWithoutValue() {
        seedList();

        RunListItem a = run(list(RunKind.QUALITY, "lst-o1", 100), "lst-a");

        assertThat(a.metrics().get("faithfulness").mean()).isCloseTo(0.75, within(1e-9));
        assertThat(a.metrics().get("faithfulness").n()).isEqualTo(2);
        assertThat(a.metrics().get("answer_relevancy").mean()).isCloseTo(0.65, within(1e-9));
        assertThat(a.metrics().get("answer_relevancy").n()).isEqualTo(2);
        assertThat(a.metrics().get("context_precision").mean()).isCloseTo(0.55, within(1e-9));
        assertThat(a.casesMeasured()).isEqualTo(3);
    }

    @Test
    void aMetricNobodyCouldComputeIsAGapWithNoCasesAndNeverAZero() {
        seedList();

        RunListItem c = run(list(RunKind.QUALITY, "lst-o1", 100), "lst-c");

        MetricStat faithfulness = c.metrics().get("faithfulness");
        assertThat(faithfulness).isNotNull();
        assertThat(faithfulness.mean()).isNull();
        assertThat(faithfulness.n()).isZero();
        assertThat(c.metrics().get("answer_relevancy").mean()).isCloseTo(0.5, within(1e-9));
    }

    @Test
    void aRealZeroIsAScoreAndCountsInTheMean() {
        Builder zero = quality("lst-zero", 5, "lst-o3", 5);
        zero.withScores(0, scores("faithfulness", 0.0, "answer_relevancy", 0.0, "context_precision", 0.0));
        zero.withScores(1, scores("faithfulness", 0.0, "answer_relevancy", 0.0, "context_precision", 0.0));
        save(zero);

        MetricStat faithfulness = run(list(RunKind.QUALITY, "lst-o3", 100), "lst-zero").metrics()
                .get("faithfulness");

        assertThat(faithfulness.mean()).isEqualTo(0.0);
        assertThat(faithfulness.n()).isEqualTo(2);
    }

    @Test
    void aMetricTheRunDoesNotHaveIsNotInItsMap() {
        seedList();

        RunListItem d = run(list(RunKind.RETRIEVAL, "lst-o1", 100), "lst-d");

        assertThat(d.metrics()).containsOnlyKeys("hit_at_1", "recall_at_1", "reciprocal_rank");
        assertThat(d.metrics().get("hit_at_1").mean()).isCloseTo(0.5, within(1e-9));
        assertThat(d.metrics().get("reciprocal_rank").mean()).isCloseTo(0.75, within(1e-9));
    }

    @Test
    void theRunsComeOldestFirstAndTheKindSeparatesQualityFromRetrieval() {
        seedList();

        RunListing quality = list(RunKind.QUALITY, "lst-o1", 100);
        RunListing retrieval = list(RunKind.RETRIEVAL, "lst-o1", 100);

        assertThat(quality.runs()).extracting(RunListItem::runId).containsExactly("lst-a", "lst-b", "lst-c");
        assertThat(retrieval.runs()).extracting(RunListItem::runId).containsExactly("lst-d");
        assertThat(quality.kind()).isEqualTo(RunKind.QUALITY);
    }

    @Test
    void theLimitKeepsTheMostRecentRunsStillOldestFirstAndStillSaysHowManyThereAre() {
        seedList();

        RunListing two = list(RunKind.QUALITY, "lst-o1", 2);

        assertThat(two.runs()).extracting(RunListItem::runId).containsExactly("lst-b", "lst-c");
        assertThat(two.total()).isEqualTo(3);
    }

    @Test
    void runsStartedAtTheSameMomentAreOrderedByTheirId() {
        save(quality("lst-x2", 5, "lst-o4", 7));
        save(quality("lst-x1", 5, "lst-o4", 7));

        assertThat(list(RunKind.QUALITY, "lst-o4", 100).runs()).extracting(RunListItem::runId)
                .containsExactly("lst-x1", "lst-x2");
    }

    @Test
    void theLimitBreaksATieByIdKeepingTheGreaterIds() {
        save(quality("lst-t1", 5, "lst-o5", 7));
        save(quality("lst-t2", 5, "lst-o5", 7));
        save(quality("lst-t3", 5, "lst-o5", 7));

        assertThat(list(RunKind.QUALITY, "lst-o5", 2).runs()).extracting(RunListItem::runId)
                .containsExactly("lst-t2", "lst-t3");
    }

    @Test
    void theOriginFilterChangesTheTotalButNotTheCountsOfTheWholeKind() {
        seedList();

        RunListing filtered = list(RunKind.QUALITY, "lst-o2", 100);

        assertThat(filtered.runs()).extracting(RunListItem::runId).containsExactly("lst-e");
        assertThat(filtered.total()).isEqualTo(1);
        // 4 quality runs of the seed (a, b, c, e) at least; other rows of the shared database may add more.
        assertThat(filtered.totalAllOrigins()).isGreaterThanOrEqualTo(4);
        assertThat(filtered.origins()).contains(new OriginCount("lst-o1", 3), new OriginCount("lst-o2", 1));
    }

    @Test
    void withoutAnOriginAllOfThemAreListed() {
        seedList();

        RunListing all = list(RunKind.QUALITY, null, 500);

        assertThat(all.runs()).extracting(RunListItem::runId).contains("lst-a", "lst-b", "lst-c", "lst-e");
        assertThat(all.total()).isEqualTo(all.totalAllOrigins());
    }

    @Test
    void anOriginWithoutRunsGivesAnEmptyList() {
        seedList();

        RunListing none = list(RunKind.QUALITY, "lst-nobody", 100);

        assertThat(none.runs()).isEmpty();
        assertThat(none.total()).isZero();
        assertThat(none.totalAllOrigins()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void theParametersOfEachRunArePartOfTheItem() {
        seedList();

        RunListItem a = run(list(RunKind.QUALITY, "lst-o1", 100), "lst-a");

        assertThat(a.origin()).isEqualTo("lst-o1");
        assertThat(a.commitSha()).isEqualTo(EvalRunFixtures.COMMIT);
        assertThat(a.assistantModel()).isEqualTo("llama3.2:3b");
        assertThat(a.prompts()).extracting(prompt -> prompt.name() + ":" + prompt.version())
                .containsExactly("chat-system:3", "chat-small-talk:1", "chat-context:2", "chat-empty-context:null");
        assertThat(a.prompts().get(2).pinned()).isTrue();
        assertThat(a.startedAt()).isEqualTo(T0);
    }

    @Test
    void aHundredRunsAreListedWellWithinTheTimeOfTheScreen() {
        for (int index = 0; index < 100; index++) {
            save(quality("lst-n%03d".formatted(index), 5, "lst-bulk", 20 + index));
        }

        long started = System.nanoTime();
        RunListing listing = list(RunKind.QUALITY, "lst-bulk", 100);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(listing.runs()).hasSize(100);
        assertThat(listing.runs().get(0).runId()).isEqualTo("lst-n000");
        assertThat(listing.runs().get(99).runId()).isEqualTo("lst-n099");
        assertThat(took).isLessThan(Duration.ofSeconds(3));
        assertThat(listing.runs().get(50).metrics().keySet())
                .contains("faithfulness", "answer_relevancy", "context_precision");
    }
}
