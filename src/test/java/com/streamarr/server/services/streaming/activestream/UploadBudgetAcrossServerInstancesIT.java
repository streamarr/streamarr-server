package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Upload Budget Across Server Instances Integration Tests")
class UploadBudgetAcrossServerInstancesIT {

  private final MutableClock clock = new MutableClock();
  private final ServerSettingsService settings = defaultServerSettings();
  private final StreamingServerInstance here = new StreamingServerInstance(settings, clock);
  private final StreamingServerInstance elsewhere = new StreamingServerInstance(settings, clock);
  private final NatsMessaging natsHere = connection();
  private final NatsMessaging natsElsewhere = connection();
  private ActiveStreamSnapshotBridge bridgeElsewhere;

  @BeforeEach
  void connectBothServerInstances() {
    bridgeOf(here, natsHere);
    bridgeElsewhere = bridgeOf(elsewhere, natsElsewhere);
    natsHere.start();
    natsElsewhere.start();
  }

  @AfterEach
  void disconnectBothServerInstances() {
    natsHere.stop();
    natsElsewhere.stop();
  }

  @Test
  @DisplayName(
      "Should leave out the variants that do not fit beside another server instance's stream when"
          + " NATS delivers that instance's snapshot")
  void shouldLeaveOutTheVariantsThatDoNotFitBesideAnotherInstancesStreamWhenNatsDeliversIt() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the copy, room for 480p and 360p.
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(10));
    var session = here.playEncode();
    assertThat(here.listedVariants(session)).containsExactly("480p", "1080p", "720p", "360p");
    var copy = elsewhere.play5MegabitCopy();

    NatsTraffic.publishUntil(
        bridgeElsewhere::onInterval,
        () -> here.snapshots().activeStream(copy.getPlaybackSessionId()).isPresent());

    assertThat(here.listedVariants(session)).containsExactly("480p", "360p");
  }

  private static NatsMessaging connection() {
    return new NatsMessaging(new NatsProperties(NatsServerContainer.shared().url()));
  }

  private static ActiveStreamSnapshotBridge bridgeOf(
      StreamingServerInstance instance, NatsMessaging nats) {
    return ActiveStreamSnapshotBridge.builder()
        .nats(nats)
        .serverInstance(new ServerInstance())
        .activeStreams(instance.activeStreams())
        .snapshots(instance.snapshots())
        .build();
  }
}
