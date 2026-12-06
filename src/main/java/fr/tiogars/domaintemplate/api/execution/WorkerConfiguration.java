package fr.tiogars.domaintemplate.api.execution;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Enables the background worker, scheduler and retention jobs unless {@code app.workers.enabled=false}. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.workers.enabled", havingValue = "true", matchIfMissing = true)
public class WorkerConfiguration {
}
