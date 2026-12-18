package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Session Event Bridge Tests")
class PlaybackSessionEventBridgeTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final TokenCryptoConfig crypto = new TokenCryptoConfig();

  @Test
  @DisplayName(
      "Should count the failure and leave playback unharmed when reading a change to publish fails")
  void shouldCountTheFailureAndLeavePlaybackUnharmedWhenReadingAChangeToPublishFails() {
    var mediaFiles = new UnavailableMediaFiles();
    var playbackSessions = playbackServiceBuilder(streams).build();
    var bridge =
        PlaybackSessionEventBridge.builder()
            .nats(new NatsMessaging(new NatsProperties("nats://localhost:4222")))
            .serverInstance(new ServerInstance())
            .playbackSessions(playbackSessions)
            .signedDecisions(
                new SignedDecisionsService(
                    crypto.jwtEncoder(crypto.tokenSigningKeys(tokenProperties())),
                    crypto.tokenSigningKeys(tokenProperties()),
                    StreamingProperties.builder().build()))
            .replacementTracks(
                new ReplacementSubtitleTrackDetails(
                    new ReplacementSubtitleTracks(
                        (_, _) -> StreamSessionSubtitles.none(), mediaFiles),
                    new PreferredSubtitleTrack(
                        mediaFiles, noLanguagePreferences(), playbackSessions)))
            .meterRegistry(meterRegistry)
            .build();
    var playback = acceptedPlayback(playbackSessions.start(startPlaybackBuilder().build()));
    var changed = new PlaybackSessionChangedEvent(playback.playbackSessionId());

    assertThatCode(() -> bridge.onPlaybackSessionChanged(changed)).doesNotThrowAnyException();

    assertThat(
            meterRegistry
                .counter(
                    LibraryEventListener.PUBLICATION_FAILURES_METRIC,
                    "field",
                    "playbackSessionChanged")
                .count())
        .isEqualTo(1);
  }

  private static final class UnavailableMediaFiles extends FakeMediaFileRepository {

    @Override
    public Optional<MediaFile> findById(UUID id) {
      throw new IllegalStateException("The database is unavailable");
    }
  }
}
