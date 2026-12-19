package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SchedulerPollingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class SubtitleExtractionConfiguration {

  /** Runs subtitle extractions on their own scheduler, which starts while db-scheduler is on. */
  @Bean
  @SuppressWarnings("java:S107") // Spring injects each collaborator by type.
  public SubtitleExtractionScheduler subtitleExtractionScheduler(
      SchedulerOverridesFactory schedulerOverridesFactory,
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      SubtitleExtractionExecution execution,
      SubtitleExtractionRepository extractions,
      ProbeSchedulingProperties probeProperties,
      SubtitleExtractionProperties properties,
      SchedulerPollingProperties pollingProperties,
      Clock clock,
      ApplicationEventPublisher eventPublisher,
      Environment environment) {
    var schedulerProperties =
        Binder.get(environment)
            .bind("db-scheduler", Bindable.of(DbSchedulerProperties.class))
            .orElseGet(DbSchedulerProperties::new);
    schedulerProperties.setPollingInterval(pollingProperties.pollingInterval());
    return SubtitleExtractionScheduler.builder()
        .schedulerProperties(schedulerProperties)
        .overridesFactory(schedulerOverridesFactory)
        .dataSource(dataSource)
        .transactionManager(transactionManager)
        .execution(execution)
        .extractions(extractions)
        .probeProperties(probeProperties)
        .properties(properties)
        .clock(clock)
        .eventPublisher(eventPublisher)
        .autoStartup(schedulerProperties.isEnabled())
        .build();
  }
}
