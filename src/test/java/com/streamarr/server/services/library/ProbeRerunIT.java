package com.streamarr.server.services.library;

import static com.streamarr.server.support.StoppedInstanceExecution.FEWER_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.MORE_THAN_FOUR_MISSED_HEARTBEATS;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.support.StoppedInstanceExecution;
import com.streamarr.server.support.UnstartedSchedulerConfiguration;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("IntegrationTest")
@DisplayName("Probes picked by a stopped server instance")
class ProbeRerunIT extends AbstractProbeSchedulerIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private Environment environment;

  @Test
  @DisplayName(
      "Should bind a 15-second heartbeat and four missed heartbeats when no setting overrides them")
  void shouldBindA15SecondHeartbeatAndFourMissedHeartbeatsWhenNoSettingOverridesThem() {
    var properties = UnstartedSchedulerConfiguration.schedulerProperties(environment);

    assertThat(properties.getHeartbeatInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(properties.getMissedHeartbeatsLimit()).isEqualTo(4);
  }

  @Test
  @DisplayName(
      "Should probe again only the probe whose server instance missed four heartbeats when another"
          + " instance starts")
  void shouldProbeAgainOnlyTheProbeWhoseServerInstanceMissedFourHeartbeatsWhenAnotherStarts()
      throws Exception {
    var requests = requestUnchangedFiles(2);
    var stopped = requests.getFirst();
    var recent = requests.getLast();
    leftPicked(stopped, MORE_THAN_FOUR_MISSED_HEARTBEATS).leave(jdbcTemplate);
    var stillHeartbeating = leftPicked(recent, FEWER_THAN_FOUR_MISSED_HEARTBEATS);
    stillHeartbeating.leave(jdbcTemplate);
    var probed = new CountDownLatch(1);

    startScheduler(
        probeExecution.toBuilder().producer(new FakeFfprobeService()).build(), countingOk(probed));

    assertThat(probed.await(30, TimeUnit.SECONDS)).isTrue();
    assertPublished(List.of(stopped));
    assertThat(reader.find(recent.mediaFileId())).isEmpty();
    assertThat(stillHeartbeating.stillPicked(jdbcTemplate)).isTrue();
  }

  private static StoppedInstanceExecution leftPicked(ProbeTaskRequest request, Duration ago) {
    return StoppedInstanceExecution.builder()
        .table("scheduled_tasks")
        .instance(instanceOf(request))
        .lastHeartbeatAgo(ago)
        .build();
  }
}
