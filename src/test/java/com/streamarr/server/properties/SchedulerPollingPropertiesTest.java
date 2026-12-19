package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

@Tag("UnitTest")
@DisplayName("Scheduler Polling Properties Tests")
class SchedulerPollingPropertiesTest {

  private static final ApplicationContextRunner PACKAGED_CONFIGURATION =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withUserConfiguration(SchedulerPollingPropertiesConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(SchedulerPollingProperties.class)
  static class SchedulerPollingPropertiesConfiguration {}

  @Test
  @DisplayName("Should poll every thirty seconds when nothing is configured")
  void shouldPollEveryThirtySecondsWhenNothingIsConfigured() {
    assertThat(SchedulerPollingProperties.builder().build().pollingInterval())
        .isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  @DisplayName("Should use the shared interval when the environment sets it")
  void shouldUseTheSharedIntervalWhenTheEnvironmentSetsIt() {
    PACKAGED_CONFIGURATION
        .withPropertyValues("SCHEDULER_POLLING_INTERVAL=3s")
        .run(context ->
            assertThat(context.getBean(SchedulerPollingProperties.class).pollingInterval())
                .isEqualTo(Duration.ofSeconds(3)));
  }

  @Test
  @DisplayName("Should reject the settings when the interval is not positive")
  void shouldRejectTheSettingsWhenTheIntervalIsNotPositive() {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> SchedulerPollingProperties.builder().pollingInterval(Duration.ZERO).build());
  }
}
