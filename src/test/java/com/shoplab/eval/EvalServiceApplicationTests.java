package com.shoplab.eval;

import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class EvalServiceApplicationTests extends ReactivePersistenceIntegrationTestBase {

    @Test
    void contextLoads() {
        // Verifies the service context starts cleanly with no database or external server.
    }
}
