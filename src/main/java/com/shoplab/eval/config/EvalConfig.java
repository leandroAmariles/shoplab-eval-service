package com.shoplab.eval.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wiring of the eval module. */
@Configuration
@EnableConfigurationProperties({EvalProperties.class, EvalHistoryProperties.class, PersistenceProperties.class})
public class EvalConfig {

    private static final Logger LOG = LoggerFactory.getLogger(EvalConfig.class);

    /** Writes the persistence mode once the application is up, so an operator sees which adapters serve the history. */
    @Bean
    ApplicationRunner persistenceModeLogger(PersistenceProperties persistence) {
        return arguments -> LOG.info("Persistence mode: {}", persistence.mode());
    }
}
