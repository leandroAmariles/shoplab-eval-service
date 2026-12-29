package com.shoplab.eval.infrastructure.out.persistence;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The same battery with the R2DBC adapters: it fails until they exist, then it proves the same guarantees. */
class R2dbcModePortContractTests extends EvalPersistencePortContractTests {

    @DynamicPropertySource
    static void mode(DynamicPropertyRegistry registry) {
        registry.add("shoplab.persistence.mode", () -> "r2dbc");
    }
}
