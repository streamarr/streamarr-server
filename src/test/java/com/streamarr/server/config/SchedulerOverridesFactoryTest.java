package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.github.kagkarlsson.scheduler.jdbc.DefaultJdbcCustomization;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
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
