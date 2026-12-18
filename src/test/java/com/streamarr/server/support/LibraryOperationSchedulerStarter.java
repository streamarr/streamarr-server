package com.streamarr.server.support;

import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.streamarr.server.config.LibraryOperationScheduler;
import com.streamarr.server.config.SchedulerOverridesFactory;
import com.streamarr.server.services.library.LibraryOperationExecution;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import lombok.Builder;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;

/**
 * Starts a library-operation scheduler on the shared table, built as the application builds its
 * own. Stop the context's scheduler first, so it does not pick the test's executions.
 */
@Builder(toBuilder = true)
public record LibraryOperationSchedulerStarter(
    SchedulerOverridesFactory overridesFactory,
    DataSource dataSource,
    LibraryOperationExecution execution,
    Environment environment,
    Clock clock,
    int threads,
    Duration shutdownMaxWait) {

  public static LibraryOperationSchedulerStarter fromContext(ApplicationContext context) {
    return LibraryOperationSchedulerStarter.builder()
        .overridesFactory(context.getBean(SchedulerOverridesFactory.class))
        .dataSource(context.getBean(DataSource.class))
        .execution(context.getBean(LibraryOperationExecution.class))
        .environment(context.getEnvironment())
        .clock(Clock.systemUTC())
        .threads(2)
        .shutdownMaxWait(Duration.ofMillis(200))
        .build();
  }

  /** Starts a scheduler that runs library operations. The caller stops the scheduler. */
  public LibraryOperationScheduler start(SchedulerListener listener) {
    var properties = UnstartedSchedulerConfiguration.schedulerProperties(environment);
    properties.setShutdownMaxWait(shutdownMaxWait);
    var scheduler =
        LibraryOperationScheduler.builder()
            .schedulerProperties(properties)
            .overridesFactory(overridesFactory)
            .dataSource(dataSource)
            .execution(execution)
            .threads(threads)
            .clock(clock)
            .listeners(List.of(listener))
            .build();
    scheduler.start();
    return scheduler;
  }
}
