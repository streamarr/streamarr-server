package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;

@Tag("UnitTest")
@DisplayName("Subtitle properties")
class SubtitlePropertiesTest {

  private static final ApplicationContextRunner CONTEXT_RUNNER =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
          .withUserConfiguration(SubtitlePropertiesConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(SubtitleProperties.class)
  static class SubtitlePropertiesConfiguration {}

  @Test
  @DisplayName("Should use the given storage path when one is configured")
  void shouldUseTheGivenStoragePathWhenOneIsConfigured() {
    var properties = new SubtitleProperties("/srv/streamarr/subtitles", Duration.ofHours(1));

    assertThat(properties.storagePath()).isEqualTo("/srv/streamarr/subtitles");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "  "})
  @DisplayName("Should use a folder in the temporary folder when no storage path is configured")
  void shouldUseAFolderInTheTemporaryFolderWhenNoStoragePathIsConfigured(String configured) {
    var properties = new SubtitleProperties(configured, Duration.ofHours(1));

    assertThat(properties.storagePath())
        .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "streamarr-subtitles").toString());
  }

  @Test
  @DisplayName("Should fail startup validation when the sweep interval is under five minutes")
  void shouldFailStartupValidationWhenTheSweepIntervalIsUnderFiveMinutes() {
    CONTEXT_RUNNER
        .withPropertyValues("subtitle.sweep-interval=PT4M59S")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .isInstanceOf(ConfigurationPropertiesBindException.class)
                  .hasRootCauseInstanceOf(BindValidationException.class)
                  .hasStackTraceContaining(
                      "Field error in object 'subtitle' on field 'sweepInterval'");
            });
  }

  @Test
  @DisplayName("Should fail startup validation when no sweep interval is configured")
  void shouldFailStartupValidationWhenNoSweepIntervalIsConfigured() {
    CONTEXT_RUNNER.run(
        context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .isInstanceOf(ConfigurationPropertiesBindException.class)
              .hasRootCauseInstanceOf(BindValidationException.class)
              .hasStackTraceContaining("Field error in object 'subtitle' on field 'sweepInterval'");
        });
  }

  @Test
  @DisplayName("Should bind the sweep interval when it is five minutes")
  void shouldBindTheSweepIntervalWhenItIsFiveMinutes() {
    CONTEXT_RUNNER
        .withPropertyValues("subtitle.sweep-interval=5m")
        .run(
            context ->
                assertThat(context.getBean(SubtitleProperties.class).sweepInterval())
                    .isEqualTo(Duration.ofMinutes(5)));
  }
}
