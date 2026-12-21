package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeStreamingService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;

@Tag("UnitTest")
@DisplayName("Removed Media File Sweeper Scheduling Tests")
class RemovedMediaFileSweeperSchedulingTest {

  private static final String SWEEP = RemovedMediaFileSweeper.class.getName() + ".sweep";

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(Scheduling.class, RemovedMediaFileSweeper.class)
          .withBean(
              RemovedMediaFileSessions.class,
              () -> removedMediaFileSessionsBuilder(new FakeStreamingService()).build());

  @Test
  @DisplayName(
      "Should sweep every 15 seconds when neither the sweep switch nor the reaper interval is"
          + " configured")
  void shouldSweepEvery15SecondsWhenNeitherTheSweepSwitchNorTheReaperIntervalIsConfigured() {
    contextRunner.run(context ->
        assertThat(sweeps(context))
            .singleElement()
            .isInstanceOfSatisfying(
                FixedDelayTask.class,
                task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofSeconds(15))));
  }

  @Test
  @DisplayName("Should schedule no sweep when the sweep is switched off")
  void shouldScheduleNoSweepWhenTheSweepIsSwitchedOff() {
    contextRunner
        .withPropertyValues("streaming.removed-media-file-sweep.enabled=false")
        .run(context -> {
          assertThat(context).hasSingleBean(ScheduledTaskHolder.class);
          assertThat(sweeps(context)).isEmpty();
        });
  }

  private static List<Task> sweeps(AssertableApplicationContext context) {
    return context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
        .flatMap(holder -> holder.getScheduledTasks().stream())
        .map(ScheduledTask::getTask)
        .filter(task -> task.toString().equals(SWEEP))
        .toList();
  }

  @Configuration(proxyBeanMethods = false)
  @EnableScheduling
  static class Scheduling {}
}
