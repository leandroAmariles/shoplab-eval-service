package com.shoplab.eval.infrastructure.out.persistence;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The battery of the ports with the JDBC adapters (the way back while both modes coexist). */
class JdbcModePortContractTests extends EvalPersistencePortContractTests {

    @DynamicPropertySource
    static void mode(DynamicPropertyRegistry registry) {
        registry.add("shoplab.persistence.mode", () -> "jdbc");
    }
}
