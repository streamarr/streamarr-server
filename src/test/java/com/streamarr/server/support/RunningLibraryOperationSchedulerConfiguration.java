package com.streamarr.server.support;

import com.streamarr.server.config.LibraryOperationScheduler;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * Runs the library-operation scheduler in every integration test context, as production does: the
 * test profile turns db-scheduler off, and scans and refreshes run only as its executions.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(LibraryOperationDriver.class)
public class RunningLibraryOperationSchedulerConfiguration {

  @Bean
  SmartLifecycle runningLibraryOperationScheduler(LibraryOperationScheduler scheduler) {
    return new SmartLifecycle() {
      private volatile boolean running;

      @Override
      public void start() {
        scheduler.start();
        running = true;
      }

      @Override
      public void stop() {
        scheduler.stop();
        running = false;
      }

      @Override
      public boolean isRunning() {
        return running;
      }
    };
  }
}
