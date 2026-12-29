package com.shoplab.eval.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shoplab.eval.EvalServiceApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * An invalid {@code shoplab.persistence.mode} stops the real application before any bean is created, and the failure
 * says what is wrong: the property, the valid values and the value received. It needs no database because nothing is
 * created, and the test proves it by pointing every connection at a port where nobody listens.
 */
class PersistenceModeStartupTests {

    private static SpringApplicationBuilder application(String mode) {
        return new SpringApplicationBuilder(EvalServiceApplication.class)
                .web(WebApplicationType.NONE)
                .properties("shoplab.persistence.mode=" + mode,
                        "spring.r2dbc.url=r2dbc:postgresql://localhost:1/eval",
                        "spring.datasource.url=jdbc:postgresql://localhost:1/eval");
    }

    @Test
    void anInvalidModeStopsTheStartWithAMessageThatNamesTheProperty() {
        assertThatThrownBy(() -> application("otro").run())
                .satisfies(error -> {
                    StringBuilder chain = new StringBuilder();
                    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                        chain.append(cause.getMessage()).append('\n');
                    }
                    assertThat(chain.toString()).contains("shoplab.persistence.mode must be 'jdbc' or 'r2dbc'",
                            "'otro'");
                    assertThat(chain.toString()).doesNotContain("EvalHistoryPort");
                });
    }

    @Test
    void aBlankModeIsInvalidToo() {
        assertThatThrownBy(() -> application("").run())
                .hasStackTraceContaining("shoplab.persistence.mode must be");
    }
}
