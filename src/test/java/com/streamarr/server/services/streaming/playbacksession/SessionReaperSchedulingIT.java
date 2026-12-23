package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

@Tag("IntegrationTest")
@DisplayName("Session reaper scheduling")
class SessionReaperSchedulingIT extends AbstractIntegrationTest {

  private static final String REAP = SessionReaper.class.getName() + ".reapSessions";

  @Autowired private List<ScheduledTaskHolder> taskHolders;

  @Test
  @DisplayName(
      "Should reap this server instance's stream sessions every 15 seconds when no reaper interval"
          + " is configured")
  void shouldReapThisServerInstancesStreamSessionsEvery15SecondsWhenNoReaperIntervalIsConfigured() {
    var reaps =
        taskHolders.stream()
            .flatMap(holder -> holder.getScheduledTasks().stream())
            .map(ScheduledTask::getTask)
            .filter(task -> task.toString().equals(REAP))
            .toList();

    assertThat(reaps)
        .singleElement()
        .isInstanceOfSatisfying(
            FixedDelayTask.class,
            task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofSeconds(15)));
  }
}
