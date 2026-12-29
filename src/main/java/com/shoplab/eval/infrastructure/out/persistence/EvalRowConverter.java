package com.shoplab.eval.infrastructure.out.persistence;

import com.shoplab.eval.domain.model.EvaluatorInfo;
import com.shoplab.eval.domain.model.JudgeInfo;
import com.shoplab.eval.domain.model.MetricStat;
import com.shoplab.eval.domain.model.PromptVersion;
import com.shoplab.eval.domain.model.RetrievalConfig;
import com.shoplab.eval.domain.model.RunListItem;
import com.shoplab.eval.domain.model.ScopeSummary;
import com.shoplab.eval.domain.model.StoredResult;
import com.shoplab.eval.domain.model.StoredRun;
import com.shoplab.eval.domain.model.constants.EvalConstants;
import com.shoplab.eval.domain.model.enums.PromptSource;
import com.shoplab.eval.domain.model.enums.RunKind;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the two persistence adapters share: the text of the {@code jsonb} columns going in and out, and the assembly of
 * the domain records from plain values. It knows no driver type (neither {@code java.sql} nor {@code io.r2dbc}), so the
 * JDBC and the R2DBC adapters read and write the same text and the rows one of them wrote are read by the other
 * without differences. It outlives the JDBC subpackage, which is deleted when JDBC is retired (LAB-142).
 */
public final class EvalRowConverter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, Object>>> PROMPT_LIST = new TypeReference<>() { };
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() { };
    private static final TypeReference<LinkedHashMap<String, Double>> SCORES = new TypeReference<>() { };

    private EvalRowConverter() {
    }

    // ---- writing ---------------------------------------------------------------------------------------------

    public static OffsetDateTime utc(java.time.Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public static String promptsJson(List<PromptVersion> prompts) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PromptVersion prompt : prompts) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", prompt.name());
            entry.put("version", prompt.version());
            entry.put("source", prompt.source().name());
            entry.put("pinned", prompt.pinned());
            list.add(entry);
        }
        return JSON.writeValueAsString(list);
    }

    public static String judgeJson(JudgeInfo judge) {
        if (judge == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("model", judge.model());
        map.put("underlying_model", judge.underlyingModel());
        map.put("temperature", judge.temperature());
        map.put("seed", judge.seed());
        map.put("max_input_chars", judge.maxInputChars());
        return JSON.writeValueAsString(map);
    }

    public static String evaluatorJson(EvaluatorInfo evaluator) {
        if (evaluator == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("library", evaluator.library());
        map.put("library_version", evaluator.libraryVersion());
        map.put("judgment_instructions_version", evaluator.judgmentInstructionsVersion());
        return JSON.writeValueAsString(map);
    }

    public static String configJson(RetrievalConfig config) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("top_k", config.topK());
        map.put("similarity_threshold", config.similarityThreshold());
        map.put("max_context_characters", config.maxContextCharacters());
        if (config.depth() != null) {
            map.put("depth", config.depth());
        }
        if (config.ks() != null) {
            map.put("ks", config.ks());
        }
        if (config.searchMode() != null) {
            map.put("search_mode", config.searchMode());
        }
        return JSON.writeValueAsString(map);
    }

    public static String scoresJson(Map<String, Double> scores) {
        return JSON.writeValueAsString(scores);
    }

    // ---- reading ---------------------------------------------------------------------------------------------

    public static List<PromptVersion> prompts(String json) {
        List<PromptVersion> prompts = new ArrayList<>();
        for (Map<String, Object> entry : JSON.readValue(json, PROMPT_LIST)) {
            Object version = entry.get("version");
            prompts.add(new PromptVersion(String.valueOf(entry.get("name")),
                    version == null ? null : ((Number) version).intValue(),
                    PromptSource.valueOf(String.valueOf(entry.get("source"))),
                    Boolean.TRUE.equals(entry.get("pinned"))));
        }
        return prompts;
    }

    public static JudgeInfo judge(String json) {
        if (json == null) {
            return null;
        }
        Map<String, Object> map = JSON.readValue(json, OBJECT);
        return new JudgeInfo((String) map.get("model"), (String) map.get("underlying_model"),
                number(map.get("temperature"), Number::doubleValue), number(map.get("seed"), Number::intValue),
                number(map.get("max_input_chars"), Number::intValue));
    }

    public static EvaluatorInfo evaluator(String json) {
        if (json == null) {
            return null;
        }
        Map<String, Object> map = JSON.readValue(json, OBJECT);
        return new EvaluatorInfo((String) map.get("library"), (String) map.get("library_version"),
                (String) map.get("judgment_instructions_version"));
    }

    public static RetrievalConfig retrievalConfig(String json) {
        Map<String, Object> map = JSON.readValue(json, OBJECT);
        List<Integer> ks = null;
        if (map.get("ks") instanceof List<?> values) {
            ks = values.stream().map(value -> ((Number) value).intValue()).toList();
        }
        return new RetrievalConfig(number(map.get("top_k"), Number::intValue),
                number(map.get("similarity_threshold"), Number::doubleValue),
                number(map.get("max_context_characters"), Number::intValue),
                number(map.get("depth"), Number::intValue), ks,
                map.get("search_mode") instanceof String mode ? mode : null);
    }

    public static Map<String, Double> scores(String json) {
        return JSON.readValue(json, SCORES);
    }

    public static MetricStat stat(BigDecimal mean, int n) {
        return new MetricStat(mean == null ? null : mean.doubleValue(), n);
    }

    /** The whole set first, then the categories in alphabetical order. */
    public static List<ScopeSummary> summary(Map<String, Integer> cases,
            Map<String, Map<String, MetricStat>> metrics) {
        List<String> scopes = new ArrayList<>(cases.keySet());
        scopes.sort((a, b) -> scopeRank(a).compareTo(scopeRank(b)));
        List<ScopeSummary> summary = new ArrayList<>();
        for (String scope : scopes) {
            summary.add(new ScopeSummary(scope, cases.get(scope), metrics.getOrDefault(scope, Map.of())));
        }
        return summary;
    }

    private static String scopeRank(String scope) {
        return EvalConstants.SUMMARY_ALL.equals(scope) ? "0" : "1" + scope;
    }

    private static <T> T number(Object value, Function<Number, T> convert) {
        return value instanceof Number number ? convert.apply(number) : null;
    }

    // ---- rows ------------------------------------------------------------------------------------------------

    /** The header of one run as the columns give it, before its summary and results are read. */
    public record RunHeaderRow(long id, String runId, RunKind kind, OffsetDateTime startedAt,
            OffsetDateTime finishedAt, OffsetDateTime recordedAt, String origin, String commitSha,
            String datasetHash, int casesMeasured, int casesExcluded, String assistantModel, String embeddingModel,
            List<PromptVersion> prompts, JudgeInfo judge, EvaluatorInfo evaluator, RetrievalConfig retrievalConfig) {

        public StoredRun toRun(List<ScopeSummary> summary, List<StoredResult> results) {
            return new StoredRun(runId, kind, startedAt.toInstant(), finishedAt.toInstant(), recordedAt.toInstant(),
                    origin, commitSha, datasetHash, casesMeasured, casesExcluded, assistantModel, embeddingModel,
                    prompts, judge, evaluator, retrievalConfig, summary, results);
        }
    }

    /** One line of the list of runs as the columns give it, before its metrics are known. */
    public record RunRow(long id, String runId, OffsetDateTime startedAt, OffsetDateTime finishedAt, String origin,
            String commitSha, String assistantModel, List<PromptVersion> prompts, int casesMeasured) {

        public RunListItem toItem(RunKind kind, Map<String, MetricStat> metrics) {
            return new RunListItem(runId, kind, startedAt.toInstant(), finishedAt.toInstant(), origin, commitSha,
                    assistantModel, prompts, casesMeasured, metrics);
        }
    }
}
