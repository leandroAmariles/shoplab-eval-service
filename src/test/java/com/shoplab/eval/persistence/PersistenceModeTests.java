package com.shoplab.eval.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalHistoryAdapter;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalRunStoreAdapter;
import com.shoplab.eval.support.ReactivePersistenceIntegrationTestBase;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** With {@code shoplab.persistence.mode=jdbc} the JDBC pair of adapters and the blocking beans they need exist. */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "shoplab.persistence.mode=jdbc")
class PersistenceModeTests extends ReactivePersistenceIntegrationTestBase {

    @Autowired
    private ApplicationContext context;

    @Test
    void theJdbcAdaptersServeThePorts() {
        assertThat(context.getBean(EvalRunStorePort.class)).isInstanceOf(JdbcEvalRunStoreAdapter.class);
        assertThat(context.getBean(EvalHistoryPort.class)).isInstanceOf(JdbcEvalHistoryAdapter.class);
    }

    @Test
    void theDataSourceTheJdbcTemplateAndTheTransactionTemplateExist() {
        assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
        assertThat(context.getBeansOfType(JdbcTemplate.class)).hasSize(1);
        assertThat(context.getBeansOfType(TransactionTemplate.class)).hasSize(1);
    }

    @Test
    void theActiveModeIsInTheStartLog(CapturedOutput output) throws Exception {
        // The runner writes the line once the application is up; a cached context was started by another class, so
        // the test runs the same bean again instead of depending on who created the context.
        context.getBean("persistenceModeLogger", ApplicationRunner.class).run(new DefaultApplicationArguments());

        assertThat(output.getAll()).contains("Persistence mode: jdbc");
    }
}
