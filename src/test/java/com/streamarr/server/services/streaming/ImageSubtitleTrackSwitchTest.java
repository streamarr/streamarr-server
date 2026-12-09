package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.AudioSessionRig.SessionRequest;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Image Subtitle Track Switch Tests")
class ImageSubtitleTrackSwitchTest {

  private final AudioSessionRig rig = new AudioSessionRig();
  private final AuthenticatedIdentity viewer =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private final PlaybackSessionService playback =
      PlaybackSessionService.builder()
          .eventPublisher(new CapturingEventPublisher())
          .streamingService(rig.streamingService())
          .authorityGate(new FakePlaybackAuthorityGate())
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(new MutableClock())
          .build();

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor()
        .setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));
  }

  @Test
  @DisplayName("Should list the file's image tracks when the playback session starts")
  void shouldListTheFilesImageTracksWhenThePlaybackSessionStarts() {
    var copy =
        start(
            fileWith(
                subtitleTrack("subrip"),
                subtitleTrack("hdmv_pgs_subtitle"),
                subtitleTrack("dvd_subtitle")));

    assertThat(copy.imageSubtitleTracks())
        .extracting(
            ImageSubtitleTrack::position, ImageSubtitleTrack::name, ImageSubtitleTrack::format)
        .containsExactly(
            tuple(1, "English", ImageSubtitleFormat.PGS),
            tuple(2, "English 2", ImageSubtitleFormat.VOBSUB));
  }

  private PlaybackSessionSnapshot start(SessionRequest.SessionRequestBuilder file) {
    var request = file.build();
    return accepted(
        playback.start(
            StartPlaybackSessionCommand.builder()
                .mediaFileId(rig.storeFile(request))
                .identity(viewer)
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .build()));
  }
}
