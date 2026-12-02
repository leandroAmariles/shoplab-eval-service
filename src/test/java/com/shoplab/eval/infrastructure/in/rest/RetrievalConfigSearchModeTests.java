package com.shoplab.eval.infrastructure.in.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shoplab.eval.EvalRunFixtures;
import com.shoplab.eval.application.port.in.FindEvalRunServicePort;
import com.shoplab.eval.application.port.in.SaveEvalRunServicePort;
import com.shoplab.eval.domain.model.EvalRun;
import com.shoplab.eval.domain.model.SavedRun;
import com.shoplab.eval.domain.model.enums.RunKind;
import com.shoplab.eval.shared.infrastructure.in.rest.filter.RequestIdFilter;
import com.shoplab.eval.shared.infrastructure.in.rest.handler.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/** {@code retrieval_config.search_mode} in the body of a run (specs/LAB-35): optional, mapped and never invented. */
@WebFluxTest(EvalRunController.class)
@Import({RequestIdFilter.class, GlobalExceptionHandler.class})
class RetrievalConfigSearchModeTests {

    private static final String TOKEN = "controller-token";
    private static final String CONFIG = "\"retrieval_config\":{\"top_k\":4,\"similarity_threshold\":0.6,"
            + "\"max_context_characters\":8000}";

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private SaveEvalRunServicePort save;

    @MockitoBean
    private FindEvalRunServicePort find;

    private WebTestClient.ResponseSpec post(String retrievalConfig) {
        String body = EvalRunFixtures.qualityJson("lab35-1", 6).replace(CONFIG, retrievalConfig);
        return webTestClient.post().uri("/api/eval/runs").contentType(MediaType.APPLICATION_JSON)
                .header("X-Eval-Token", TOKEN).bodyValue(body).exchange();
    }

    private EvalRun sent() {
        ArgumentCaptor<EvalRun> sent = ArgumentCaptor.forClass(EvalRun.class);
        verify(save).save(eq(TOKEN), sent.capture());
        return sent.getValue();
    }

    @Test
    void theSearchModeOfTheBodyReachesTheRunAsItWasSent() {
        when(save.save(eq(TOKEN), any())).thenReturn(Mono.just(new SavedRun("lab35-1", RunKind.QUALITY, 2, 2)));

        post("\"retrieval_config\":{\"top_k\":4,\"similarity_threshold\":0.6,\"max_context_characters\":8000,"
                + "\"search_mode\":\"hybrid\"}").expectStatus().isCreated();

        assertThat(sent().retrievalConfig().searchMode()).isEqualTo("hybrid");
    }

    @Test
    void aBodyWithoutSearchModeIsStillAcceptedAndHasNone() {
        when(save.save(eq(TOKEN), any())).thenReturn(Mono.just(new SavedRun("lab35-1", RunKind.QUALITY, 2, 2)));

        post(CONFIG).expectStatus().isCreated();

        assertThat(sent().retrievalConfig().searchMode()).isNull();
    }

    @Test
    void aKeyThatIsNotDefinedIsStillRefusedBeforeAnythingIsSaved() {
        post("\"retrieval_config\":{\"top_k\":4,\"similarity_threshold\":0.6,\"max_context_characters\":8000,"
                + "\"searchMode\":\"hybrid\"}").expectStatus().isBadRequest().expectBody()
                .jsonPath("$.code").isEqualTo("SLHD_GENE_00002");

        verifyNoInteractions(save);
    }
}
