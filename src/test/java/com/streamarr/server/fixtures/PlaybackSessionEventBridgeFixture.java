package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.graphql.subscriptions.PlaybackSessionEventBridge;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.experimental.UtilityClass;

@UtilityClass
public class PlaybackSessionEventBridgeFixture {

  /** A bridge over NATS messaging that never starts, so it publishes nothing and never listens. */
  public static PlaybackSessionEventBridge.PlaybackSessionEventBridgeBuilder
      unconnectedBridgeBuilder(
          PlaybackSessionService playbackSessions, MediaFileRepository mediaFiles) {
    var crypto = new TokenCryptoConfig();
    return PlaybackSessionEventBridge.builder()
        .nats(new NatsMessaging(new NatsProperties("nats://localhost:4222")))
        .serverInstance(new ServerInstance())
        .playbackSessions(playbackSessions)
        .signedDecisions(
            new SignedDecisionsService(
                crypto.jwtEncoder(crypto.tokenSigningKeys(tokenProperties())),
                crypto.tokenSigningKeys(tokenProperties()),
                StreamingProperties.builder().build()))
        .uploadBudget(UploadBudgetFixture.OFF)
        .replacementTracks(
            new ReplacementSubtitleTrackDetails(
                new ReplacementSubtitleTracks((_, _) -> StreamSessionSubtitles.none(), mediaFiles),
                new PreferredSubtitleTrack(mediaFiles, noLanguagePreferences(), playbackSessions)))
        .meterRegistry(new SimpleMeterRegistry());
  }
}
