package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Request Size Limit Tests")
class StreamRequestSizeLimitTest {

  // What a stream request holds beside the stream session ID and its signed decisions.
  private static final long REQUEST_ALLOWANCE_BYTES = 3_072;
  private static final Duration LATEST_START_POSITION = Duration.ofNanos(Long.MAX_VALUE);
  private static final SubtitleRendition HIGHEST_TEXT_TRACK =
      SubtitleRendition.builder()
          .trackNumber(Integer.MAX_VALUE)
          .position(2)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.of("en"))
          .build();

  private final TokenCryptoConfig crypto = new TokenCryptoConfig();
  private final SignedDecisionsService signedDecisions = signedDecisionsService();
  private final UUID playbackSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should admit a stream session when its requests fill the limit with its start position,"
          + " subtitle extraction and starting text track at their longest")
  void
      shouldAdmitAStreamSessionWhenItsRequestsFillTheLimitWithItsStartPositionSubtitleExtractionAndStartingTextTrackAtTheirLongest() {
    var session = withTheLongestReturnValues().build();

    assertThat(limitThatItsRequestsFill(session).admits(session, playbackSessionId)).isTrue();
  }

  @Test
  @DisplayName("Should refuse a stream session when its requests exceed the limit by one byte")
  void shouldRefuseAStreamSessionWhenItsRequestsExceedTheLimitByOneByte() {
    var session = withTheLongestReturnValues().build();
    var oneByteShort = requestBytesOf(session) - 1;

    var limit = new StreamRequestSizeLimit(signedDecisions, () -> oneByteShort);

    assertThat(limit.admits(session, playbackSessionId)).isFalse();
  }

  // A return to the earlier track after a refused switch starts where the viewer is, a position
  // that the stream session from the beginning did not sign.
  @Test
  @DisplayName(
      "Should refuse a stream session that starts from the beginning when it would not fit if it"
          + " started again later")
  void
      shouldRefuseAStreamSessionThatStartsFromTheBeginningWhenItWouldNotFitIfItStartedAgainLater() {
    var session =
        encodeBuilder()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)))
            .startingSubtitleRendition(Optional.of(HIGHEST_TEXT_TRACK))
            .build();

    assertThat(limitThatItsRequestsFill(session).admits(session, playbackSessionId)).isFalse();
  }

  // The stream session that starts again reads the subtitle extraction stored by then, which can
  // start a text track.
  @Test
  @DisplayName(
      "Should refuse a stream session without a subtitle extraction when it would not fit once an"
          + " extraction is stored and starts a text track")
  void
      shouldRefuseAStreamSessionWithoutASubtitleExtractionWhenItWouldNotFitOnceAnExtractionIsStoredAndStartsATextTrack() {
    var session = encodeBuilder().startPosition(LATEST_START_POSITION).build();
    var onceAnExtractionIsStored =
        encodeBuilder()
            .sessionId(session.getSessionId())
            .startPosition(LATEST_START_POSITION)
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)))
            .build();

    assertThat(
            limitThatItsRequestsFill(onceAnExtractionIsStored).admits(session, playbackSessionId))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse a stream session without a starting text track when it would not fit once one"
          + " starts")
  void shouldRefuseAStreamSessionWithoutAStartingTextTrackWhenItWouldNotFitOnceOneStarts() {
    var session =
        encodeBuilder()
            .startPosition(LATEST_START_POSITION)
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)))
            .build();

    assertThat(limitThatItsRequestsFill(session).admits(session, playbackSessionId)).isFalse();
  }

  private static StreamSession.StreamSessionBuilder encodeBuilder() {
    return defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264"));
  }

  private static StreamSession.StreamSessionBuilder withTheLongestReturnValues() {
    return encodeBuilder()
        .startPosition(LATEST_START_POSITION)
        .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)))
        .startingSubtitleRendition(Optional.of(HIGHEST_TEXT_TRACK));
  }

  // The limit at which the requests of the session's own stream URLs fit with no byte to spare.
  private StreamRequestSizeLimit limitThatItsRequestsFill(StreamSession session) {
    var requestBytes = requestBytesOf(session);
    return new StreamRequestSizeLimit(signedDecisions, () -> requestBytes);
  }

  private long requestBytesOf(StreamSession session) {
    var signed = signedDecisions.signedDecisionsOf(session, playbackSessionId);
    return session.getSessionId().toString().length() + signed.length() + REQUEST_ALLOWANCE_BYTES;
  }

  private SignedDecisionsService signedDecisionsService() {
    var keys = crypto.tokenSigningKeys(tokenProperties());
    return new SignedDecisionsService(
        crypto.jwtEncoder(keys), keys, StreamingProperties.builder().build());
  }
}
