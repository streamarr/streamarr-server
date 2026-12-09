package com.streamarr.server.support;

import com.streamarr.server.config.ArtworkPrioritySchedulers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

/**
 * Runs the artwork schedulers in every integration test context, as production does: the test
 * profile turns db-scheduler off, and scans and refreshes wait for recorded artwork results.
 */
@TestConfiguration(proxyBeanMethods = false)
public class RunningArtworkPrioritySchedulersConfiguration {

  @Bean
  SmartLifecycle runningArtworkPrioritySchedulers(
      ArtworkPrioritySchedulers artworkPrioritySchedulers) {
    return new SmartLifecycle() {
      private volatile boolean running;

      @Override
      public void start() {
        artworkPrioritySchedulers.start();
        running = true;
      }

      @Override
      public void stop() {
        artworkPrioritySchedulers.stop();
        running = false;
      }

      @Override
      public boolean isRunning() {
        return running;
      }
    };
  }
}
