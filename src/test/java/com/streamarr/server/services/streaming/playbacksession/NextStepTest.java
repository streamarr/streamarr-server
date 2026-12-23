package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Place;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Retirement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.StopStreamSessions;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Next Step Tests")
class NextStepTest {

  @Test
  @DisplayName("Should refuse a step without an announcement when a stream session retires")
  void shouldRefuseAStepWithoutAnAnnouncementWhenAStreamSessionRetires() {
    var retirement =
        new Retirement(
            StreamSessionRegistration.forNewStreamSession(),
            Optional.empty(),
            Place.ON_THE_EXECUTOR);
    var step =
        StopStreamSessions.builder()
            .registrations(Set.of())
            .announcement(Announcement.NONE)
            .retirement(Optional.of(retirement));

    assertThatIllegalArgumentException().isThrownBy(step::build);
  }

  @Test
  @DisplayName("Should refuse the step when it stops no stream session")
  void shouldRefuseTheStepWhenItStopsNoStreamSession() {
    var step =
        StopStreamSessions.builder()
            .registrations(Set.of())
            .announcement(Announcement.BEFORE_THE_STOPS)
            .retirement(Optional.empty());

    assertThatIllegalArgumentException().isThrownBy(step::build);
  }
}
