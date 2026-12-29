package com.shoplab.eval.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A request can be followed down to the database: its logs carry its {@code requestId} and trace id on any thread and
 * every query is a client span of its trace (named {@code query}, with the SQL in {@code r2dbc.query[0]} and never the
 * values of its parameters). The spans are not exported anywhere (OTLP is off), so this test is where they can be
 * seen. It is the check that {@code r2dbc-proxy}, the pool, the transaction, BlockHound and {@code scram} 3.3 live
 * together (research D-11).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.tracing.sampling.probability=1.0", "shoplab.eval.persistence.token=trace-token"})
class R2dbcQueryTracingTests extends ReactivePersistenceIntegrationTestBase {

    private static final String LOGGER = "com.shoplab.eval.observability.QueryEndpoint";
    private static final String BOUND_VALUE = "bound-value-that-must-not-be-traced";
    private static final String ORIGIN_VALUE = "origin-that-must-not-be-traced";
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
    private static final Duration DEADLINE = Duration.ofSeconds(30);

    private final CapturingAppender logs = new CapturingAppender();

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemorySpanExporter spans;

    @Autowired
    private DatabaseClient databaseClient;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @TestConfiguration
    static class QueryEndpoint {

        @Bean
        RouterFunction<ServerResponse> queryRoute(DatabaseClient databaseClient) {
            return route(GET("/test/query"), request -> query(databaseClient)
                    .doOnNext(value -> LoggerFactory.getLogger(LOGGER)
                            .info("queried for {}", request.headers().firstHeader("X-Request-Id")))
                    .flatMap(value -> ServerResponse.ok().bodyValue(value)));
        }

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }

        @Bean
        SpanProcessor inMemorySpanProcessor(InMemorySpanExporter exporter) {
            return SimpleSpanProcessor.create(exporter);
        }
    }

    @BeforeEach
    void captureLogs() {
        logs.start();
        ((Logger) LoggerFactory.getLogger(LOGGER)).addAppender(logs);
        spans.reset();
    }

    @AfterEach
    void releaseLogs() {
        ((Logger) LoggerFactory.getLogger(LOGGER)).detachAppender(logs);
        logs.stop();
    }

    @Test
    void logsOfTheDatabaseChainCarryTheRequestIdAndTheTraceOfTheRequest() {
        call("/test/query", "request-one").block(DEADLINE);

        assertThat(logs.events).singleElement().satisfies(event -> assertThat(event.getMDCPropertyMap())
                .containsEntry("requestId", "request-one")
                .containsEntry("traceId", TRACE_ID));
    }

    @Test
    void tracesTheQueryUnderTheRequestWithoutItsBoundValues() {
        call("/test/query", "request-traced").block(DEADLINE);

        SpanData query = queryUnderTheRequest("SELECT CAST($1 AS text)");

        assertThat(query.getKind()).isEqualTo(SpanKind.CLIENT);
        assertThat(spans.getFinishedSpanItems()).allSatisfy(span -> assertThat(span.getAttributes().asMap().values())
                .noneMatch(value -> value.toString().contains(BOUND_VALUE)));
    }

    @Test
    void theRealHistoryEndpointTracesItsQueriesToo() {
        call("/api/eval/history/runs?kind=QUALITY&origin=" + ORIGIN_VALUE, "request-history").block(DEADLINE);

        queryUnderTheRequest("FROM eval.eval_run");

        assertThat(spans.getFinishedSpanItems()).allSatisfy(span -> assertThat(span.getAttributes().asMap().values())
                .noneMatch(value -> value.toString().contains(ORIGIN_VALUE)));
    }

    @Test
    void concurrentRequestsNeverShareARequestIdNorATraceOfAnotherRequest() {
        Flux.fromStream(IntStream.range(0, 30).mapToObj(number -> "concurrent-" + number))
                .flatMap(requestId -> call("/test/query", requestId), 30)
                .then()
                .block(DEADLINE);

        assertThat(logs.events).hasSize(30).allSatisfy(event -> assertThat(event.getMDCPropertyMap())
                .containsEntry("requestId", String.valueOf(event.getArgumentArray()[0]))
                .containsEntry("traceId", TRACE_ID));
    }

    @Test
    void logsOutsideARequestHaveNoRequestId() {
        Flux.range(0, 10).flatMap(number -> call("/test/query", "earlier-" + number), 10).then().block(DEADLINE);
        logs.events.clear();

        LoggerFactory.getLogger(LOGGER).info("on the test thread");
        // Same driver threads that served the requests above.
        Flux.range(0, 10)
                .flatMap(number -> query(databaseClient)
                        .doOnNext(value -> LoggerFactory.getLogger(LOGGER).info("on a driver thread")), 10)
                .then()
                .block(DEADLINE);

        assertThat(logs.events).hasSize(11)
                .allSatisfy(event -> assertThat(event.getMDCPropertyMap()).doesNotContainKey("requestId"));
    }

    @Test
    void nothingIsExportedOverOtlpWhenNoEndpointIsConfigured() {
        assertThat(environment.containsProperty("management.opentelemetry.tracing.export.otlp.endpoint")).isFalse();
        assertThat(environment.getProperty("management.otlp.metrics.export.enabled", Boolean.class)).isFalse();
        assertThat(context.getBeansOfType(SpanExporter.class).values())
                .allSatisfy(exporter -> assertThat(exporter.getClass().getName()).doesNotContain("Otlp"));
        assertThat(context.getBeansOfType(MeterRegistry.class).values())
                .allSatisfy(registry -> assertThat(registry.getClass().getName()).doesNotContain("Otlp"));
    }

    private SpanData queryUnderTheRequest(String sqlFragment) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(spans.getFinishedSpanItems()).anyMatch(span -> span.getKind() == SpanKind.SERVER));
        List<SpanData> finished = spans.getFinishedSpanItems();
        Map<String, SpanData> byId = finished.stream()
                .collect(Collectors.toMap(SpanData::getSpanId, Function.identity()));

        SpanData query = finished.stream()
                .filter(span -> isQuery(span) && sqlOf(span).contains(sqlFragment)).findFirst()
                .orElseThrow(() -> new AssertionError("No query span with '" + sqlFragment + "' in " + finished));

        assertThat(query.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(ancestorsOf(query, byId)).anyMatch(span -> span.getKind() == SpanKind.SERVER);
        return query;
    }

    /** A query of {@code r2dbc-proxy} is a client span named {@code query} whose {@code r2dbc.query[0]} is the SQL. */
    private static boolean isQuery(SpanData span) {
        return span.getKind() == SpanKind.CLIENT && sqlOf(span) != null;
    }

    private static String sqlOf(SpanData span) {
        return span.getAttributes().get(AttributeKey.stringKey("r2dbc.query[0]"));
    }

    private static Mono<String> query(DatabaseClient databaseClient) {
        return databaseClient.sql("SELECT CAST(:v AS text) AS v")
                .bind("v", BOUND_VALUE)
                .map(row -> row.get("v", String.class))
                .one();
    }

    private Mono<String> call(String path, String requestId) {
        return WebClient.create("http://localhost:" + port)
                .get().uri(path)
                .header("X-Request-Id", requestId)
                .header("X-Eval-Token", "trace-token")
                .header("traceparent", TRACEPARENT)
                .retrieve()
                .bodyToMono(String.class);
    }

    private static List<SpanData> ancestorsOf(SpanData span, Map<String, SpanData> byId) {
        Map<String, SpanData> ancestors = new HashMap<>();
        SpanData parent = byId.get(span.getParentSpanId());
        while (parent != null && ancestors.put(parent.getSpanId(), parent) == null) {
            parent = byId.get(parent.getParentSpanId());
        }
        return List.copyOf(ancestors.values());
    }

    /** Keeps each event with the MDC that its thread had when it was logged. */
    private static final class CapturingAppender extends AppenderBase<ILoggingEvent> {

        private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            events.add(event);
        }
    }
}
