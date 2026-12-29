package com.shoplab.eval.infrastructure.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.shoplab.eval.domain.model.EvaluatorInfo;
import com.shoplab.eval.domain.model.JudgeInfo;
import com.shoplab.eval.domain.model.MetricStat;
import com.shoplab.eval.domain.model.PromptVersion;
import com.shoplab.eval.domain.model.RetrievalConfig;
import com.shoplab.eval.domain.model.ScopeSummary;
import com.shoplab.eval.domain.model.enums.PromptSource;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The conversion between the {@code jsonb} columns and the domain, with no database and no driver types. */
class EvalRowConverterTests {

    @Test
    void thePromptsOfARunGoOutAndComeBackIncludingTheOnesWithoutVersion() {
        List<PromptVersion> prompts = List.of(new PromptVersion("chat-system", 3, PromptSource.LANGFUSE, true),
                new PromptVersion("chat-empty-context", null, PromptSource.DEFAULT, false));

        String json = EvalRowConverter.promptsJson(prompts);

        assertThat(json).contains("\"name\":\"chat-system\"").contains("\"version\":null")
                .contains("\"source\":\"DEFAULT\"");
        assertThat(EvalRowConverter.prompts(json)).isEqualTo(prompts);
    }

    @Test
    void aMissingPinnedFlagIsFalse() {
        assertThat(EvalRowConverter.prompts("[{\"name\":\"a\",\"version\":1,\"source\":\"LANGFUSE\"}]"))
                .containsExactly(new PromptVersion("a", 1, PromptSource.LANGFUSE, false));
    }

    @Test
    void theJudgeAndTheEvaluatorOfAQualityRunRoundTripAndNullStaysNull() {
        JudgeInfo judge = new JudgeInfo("judge", "ollama_chat/qwen2.5:7b", 0.0, 7, 24000);
        EvaluatorInfo evaluator = new EvaluatorInfo("ragas", "0.4.4", "2");

        assertThat(EvalRowConverter.judge(EvalRowConverter.judgeJson(judge))).isEqualTo(judge);
        assertThat(EvalRowConverter.evaluator(EvalRowConverter.evaluatorJson(evaluator))).isEqualTo(evaluator);
        assertThat(EvalRowConverter.judgeJson(null)).isNull();
        assertThat(EvalRowConverter.evaluatorJson(null)).isNull();
        assertThat(EvalRowConverter.judge(null)).isNull();
        assertThat(EvalRowConverter.evaluator(null)).isNull();
    }

    @Test
    void theRetrievalConfigKeepsTheOptionalPartsOnlyWhenTheRunHasThem() {
        RetrievalConfig plain = new RetrievalConfig(4, 0.6, 8000, null, null, null);
        RetrievalConfig full = new RetrievalConfig(4, 0.6, 8000, 50, List.of(1, 3, 5), "hybrid");

        assertThat(EvalRowConverter.configJson(plain)).doesNotContain("depth", "ks", "search_mode");
        assertThat(EvalRowConverter.retrievalConfig(EvalRowConverter.configJson(plain))).isEqualTo(plain);
        assertThat(EvalRowConverter.retrievalConfig(EvalRowConverter.configJson(full))).isEqualTo(full);
    }

    @Test
    void theScoresKeepTheNullsAndTheZeros() {
        Map<String, Double> scores = new LinkedHashMap<>();
        scores.put("faithfulness", 0.0);
        scores.put("answer_relevancy", null);
        scores.put("context_precision", 0.55);

        Map<String, Double> back = EvalRowConverter.scores(EvalRowConverter.scoresJson(scores));

        assertThat(back).containsEntry("faithfulness", 0.0).containsEntry("answer_relevancy", null)
                .containsEntry("context_precision", 0.55);
    }

    @Test
    void aNumericMeanBecomesADoubleAndAMissingOneStaysAGap() {
        assertThat(EvalRowConverter.stat(new BigDecimal("0.7500"), 2)).isEqualTo(new MetricStat(0.75, 2));
        assertThat(EvalRowConverter.stat(null, 0)).isEqualTo(new MetricStat(null, 0));
    }

    @Test
    void theSummaryPutsTheWholeSetFirstThenTheCategoriesInAlphabeticalOrder() {
        Map<String, Integer> cases = new LinkedHashMap<>();
        cases.put("returns", 1);
        cases.put("all", 3);
        cases.put("payments", 2);
        Map<String, Map<String, MetricStat>> metrics = Map.of("all", Map.of("faithfulness", new MetricStat(0.75, 2)));

        List<ScopeSummary> summary = EvalRowConverter.summary(cases, metrics);

        assertThat(summary).extracting(ScopeSummary::scope).containsExactly("all", "payments", "returns");
        assertThat(summary.get(0).metrics()).containsEntry("faithfulness", new MetricStat(0.75, 2));
        assertThat(summary.get(1).metrics()).isEmpty();
        assertThat(summary.get(1).cases()).isEqualTo(2);
    }
}
