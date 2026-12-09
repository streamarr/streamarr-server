package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.properties.SubtitleProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.config.FixedRateTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

@Tag("IntegrationTest")
@DisplayName("Subtitle attempt folder sweep scheduling")
class SubtitleAttemptFolderSweepSchedulingIT extends AbstractIntegrationTest {

  private static final String SWEEP = SubtitleAttemptFolderSweeper.class.getName() + ".sweep";

  @Autowired private List<ScheduledTaskHolder> taskHolders;
  @Autowired private SubtitleProperties subtitleProperties;

  @Test
  @DisplayName(
      "Should schedule the sweep at a fixed rate of an hour when no sweep interval is configured")
  void shouldScheduleTheSweepAtAFixedRateOfAnHourWhenNoSweepIntervalIsConfigured() {
    var sweeps =
        taskHolders.stream()
            .flatMap(holder -> holder.getScheduledTasks().stream())
            .map(ScheduledTask::getTask)
            .filter(task -> task.toString().equals(SWEEP))
            .toList();

    assertThat(sweeps)
        .singleElement()
        .isInstanceOfSatisfying(
            FixedRateTask.class,
            task -> {
              assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(1));
              assertThat(subtitleProperties.sweepInterval()).isEqualTo(Duration.ofHours(1));
              assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(5));
            });
  }
}
