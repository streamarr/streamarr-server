package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.github.kagkarlsson.scheduler.Executor;
import com.github.kagkarlsson.scheduler.SystemClock;
import com.github.kagkarlsson.scheduler.jdbc.DefaultJdbcCustomization;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@Tag("UnitTest")
@DisplayName("Scheduler overrides factory")
class SchedulerOverridesFactoryTest {

  @ParameterizedTest
  @ValueSource(strings = {"serializer", "dataSource", "jdbcCustomization", "checks"})
  @DisplayName("Should reject a scheduler overrides factory when a required setting is missing")
  void shouldRejectASchedulerOverridesFactoryWhenARequiredSettingIsMissing(String missing) {
    var builder = builderWithout(missing);

    assertThatNullPointerException().isThrownBy(builder::build).withMessageContaining(missing);
  }

  // db-scheduler's executor frees an execution's thread at the end of the command that it submits.
  // A check before then claims for one execution fewer than the worker's free units allow.
  @Test
  @DisplayName(
      "Should check the scheduler for freed worker capacity once the execution's thread is free"
          + " when an execution ends")
  void shouldCheckTheSchedulerForFreedWorkerCapacityOnceTheExecutionsThreadIsFreeWhenItEnds()
      throws Exception {
    var checks = SchedulerChecksFixture.defaultChecksBuilder().build();
    var factory =
        SchedulerOverridesFactory.builder()
            .serializer(Serializer.DEFAULT_JAVA_SERIALIZER)
            .dataSource(new DriverManagerDataSource())
            .jdbcCustomization(new DefaultJdbcCustomization(false))
            .checks(checks)
            .build();
    var executionsAtCheck = new CompletableFuture<Integer>();
    try (var threads =
        factory.newOverrides(ServerScheduler.SUBTITLE_EXTRACTION).executorService().orElseThrow()) {
      var executor = new Executor(threads, new SystemClock());
      checks.register(
          ServerScheduler.SUBTITLE_EXTRACTION,
          () -> executionsAtCheck.complete(executor.getNumberInQueueOrProcessing()));

      executor.addToQueue(() -> {}, () -> {});

      assertThat(executionsAtCheck.get(5, TimeUnit.SECONDS))
          .as("Executions that still hold a thread when the check runs")
          .isZero();
    }
  }

  private static SchedulerOverridesFactory.SchedulerOverridesFactoryBuilder builderWithout(
      String missing) {
    var settings =
        Map.<String, Consumer<SchedulerOverridesFactory.SchedulerOverridesFactoryBuilder>>of(
            "serializer", builder -> builder.serializer(Serializer.DEFAULT_JAVA_SERIALIZER),
            "dataSource", builder -> builder.dataSource(new DriverManagerDataSource()),
            "jdbcCustomization",
                builder -> builder.jdbcCustomization(new DefaultJdbcCustomization(false)),
            "checks",
                builder -> builder.checks(SchedulerChecksFixture.defaultChecksBuilder().build()));
    var builder = SchedulerOverridesFactory.builder();
    settings.forEach((name, setIt) -> {
      if (!name.equals(missing)) {
        setIt.accept(builder);
      }
    });
    return builder;
  }
}
