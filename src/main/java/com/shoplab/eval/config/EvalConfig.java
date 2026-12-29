package com.shoplab.eval.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Wiring of the eval module. */
@Configuration
@EnableConfigurationProperties({EvalProperties.class, EvalHistoryProperties.class, PersistenceProperties.class})
public class EvalConfig {

    private static final Logger LOG = LoggerFactory.getLogger(EvalConfig.class);

    /**
     * Rejects an invalid {@code shoplab.persistence.mode} before any bean exists. Left to the properties bean alone, the
     * start would fail first on a use case that finds no persistence adapter, and the message would not name the
     * property. Binding runs the validation of {@link PersistenceProperties}, the one place that knows the valid values.
     */
    @Bean
    static BeanFactoryPostProcessor persistenceModeValidator(Environment environment) {
        return beanFactory -> Binder.get(environment).bindOrCreate("shoplab.persistence", PersistenceProperties.class);
    }

    /** Writes the persistence mode once the application is up, so an operator sees which adapters serve the history. */
    @Bean
    ApplicationRunner persistenceModeLogger(PersistenceProperties persistence) {
        return arguments -> LOG.info("Persistence mode: {}", persistence.mode());
    }
}
