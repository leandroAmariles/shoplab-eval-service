package com.shoplab.eval.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.shoplab.eval.application.port.out.EvalHistoryPort;
import com.shoplab.eval.application.port.out.EvalRunStorePort;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalHistoryAdapter;
import com.shoplab.eval.infrastructure.out.persistence.jdbc.JdbcEvalRunStoreAdapter;
import com.shoplab.eval.infrastructure.out.persistence.r2dbc.R2dbcEvalHistoryAdapter;
import com.shoplab.eval.infrastructure.out.persistence.r2dbc.R2dbcEvalRunStoreAdapter;
import com.shoplab.eval.shared.infrastructure.out.database.ModuleSchemaMigrator;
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

/**
 * Without defining {@code shoplab.persistence.mode} the application is in {@code r2dbc}: the reactive adapters serve
 * the ports and no JDBC bean exists, not even a {@code DataSource}. Flyway still migrates, with a private one.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PersistenceModeR2dbcTests extends ReactivePersistenceIntegrationTestBase {

    @Autowired
    private ApplicationContext context;

    @Test
    void theReactiveAdaptersServeThePortsByDefault() {
        assertThat(context.getBean(EvalRunStorePort.class)).isInstanceOf(R2dbcEvalRunStoreAdapter.class);
        assertThat(context.getBean(EvalHistoryPort.class)).isInstanceOf(R2dbcEvalHistoryAdapter.class);
    }

    @Test
    void noJdbcAdapterAndNoBlockingBeanExist() {
        assertThat(context.getBeansOfType(JdbcEvalRunStoreAdapter.class)).isEmpty();
        assertThat(context.getBeansOfType(JdbcEvalHistoryAdapter.class)).isEmpty();
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        assertThat(context.getBeansOfType(JdbcTemplate.class)).isEmpty();
        assertThat(context.getBeansOfType(TransactionTemplate.class)).isEmpty();
    }

    @Test
    void theSchemaWasMigratedAnyway() {
        assertThat(context.getBeansOfType(ModuleSchemaMigrator.class)).hasSize(1);
    }

    @Test
    void theActiveModeIsInTheStartLog(CapturedOutput output) throws Exception {
        // The runner writes the line once the application is up; a cached context was started by another class, so
        // the test runs the same bean again instead of depending on who created the context.
        context.getBean("persistenceModeLogger", ApplicationRunner.class).run(new DefaultApplicationArguments());

        assertThat(output.getAll()).contains("Persistence mode: r2dbc");
    }
}
