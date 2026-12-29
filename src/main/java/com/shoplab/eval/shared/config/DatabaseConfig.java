package com.shoplab.eval.shared.config;

import com.shoplab.eval.shared.infrastructure.out.database.ModuleSchema;
import com.shoplab.eval.shared.infrastructure.out.database.ModuleSchemaMigrator;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The database is mandatory: the schemas of all modules are migrated while the context starts, and a failure stops
 * the application. Beans that read or write data must declare {@code @DependsOn("moduleSchemaMigrator")} so they never
 * see a schema that is not ready.
 *
 * <p>Transitional (LAB-136, ADR-0041): as soon as a reactive {@code ConnectionFactory} exists, Spring Boot stops
 * configuring the {@link DataSource}, so it is declared here from {@code spring.datasource.*}. It is removed together
 * with the JDBC adapters.
 */
@Configuration
@EnableConfigurationProperties(DataSourceProperties.class)
public class DatabaseConfig {

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    @Bean(initMethod = "migrate")
    public ModuleSchemaMigrator moduleSchemaMigrator(ObjectProvider<ModuleSchema> schemas, DataSource dataSource) {
        return new ModuleSchemaMigrator(schemas.orderedStream().toList(), dataSource);
    }
}
