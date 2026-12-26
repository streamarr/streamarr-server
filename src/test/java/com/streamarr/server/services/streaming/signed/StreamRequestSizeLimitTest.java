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
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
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

  @Test
  @DisplayName(
      "Should admit a stream session when its requests fill the limit with everything that a later"
          + " signing can change at its longest")
  void shouldAdmitAStreamSessionWhenItsRequestsFillTheLimitWithEveryLaterChangeAtItsLongest() {
    var session = withTheLongestReturnValues();

    assertThat(limitThatItsLongestRequestsFill(session).admits(session.build())).isTrue();
  }

  @Test
  @DisplayName("Should refuse a stream session when its requests exceed the limit by one byte")
  void shouldRefuseAStreamSessionWhenItsRequestsExceedTheLimitByOneByte() {
    var session = withTheLongestReturnValues();
    var oneByteShort = longestRequestBytesOf(session) - 1;

    var limit = new StreamRequestSizeLimit(signedDecisions, () -> oneByteShort);

    assertThat(limit.admits(session.build())).isFalse();
  }

  // The server admits a stream session before it knows whether SDR plays of an HDR source.
  @Test
  @DisplayName(
      "Should refuse a stream session when it would fit without a format change but not once it"
          + " names one")
  void shouldRefuseAStreamSessionWhenItWouldFitWithoutAFormatChangeButNotOnceItNamesOne() {
    var session = withTheLongestReturnValues();
    var withoutAFormatChange =
        requestBytesOf(session.build(), SignedChoice.of(VideoQuality.FULL_HD_1080P));

    var limit = new StreamRequestSizeLimit(signedDecisions, () -> withoutAFormatChange);

    assertThat(limit.admits(session.build())).isFalse();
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
            .startingSubtitleRendition(Optional.of(HIGHEST_TEXT_TRACK));

    assertThat(limitThatItsLongestRequestsFill(session).admits(session.build())).isFalse();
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
            .registration(session.getRegistration())
            .startPosition(LATEST_START_POSITION)
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)));

    assertThat(limitThatItsLongestRequestsFill(onceAnExtractionIsStored).admits(session)).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse a stream session without a starting text track when it would not fit once one"
          + " starts")
  void shouldRefuseAStreamSessionWithoutAStartingTextTrackWhenItWouldNotFitOnceOneStarts() {
    var session =
        encodeBuilder()
            .startPosition(LATEST_START_POSITION)
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(HIGHEST_TEXT_TRACK)));

    assertThat(limitThatItsLongestRequestsFill(session).admits(session.build())).isFalse();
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

  // The limit at which the requests of the session's own stream URLs fit with no byte to spare on
  // the choice that makes them longest.
  private StreamRequestSizeLimit limitThatItsLongestRequestsFill(
      StreamSession.StreamSessionBuilder session) {
    var requestBytes = longestRequestBytesOf(session);
    return new StreamRequestSizeLimit(signedDecisions, () -> requestBytes);
  }

  // Each choice signs its own stream session, because a stream session keeps what it signed first.
  private long longestRequestBytesOf(StreamSession.StreamSessionBuilder session) {
    return everyChoice()
        .mapToLong(choice -> requestBytesOf(session.build(), choice))
        .max()
        .orElseThrow();
  }

  private static Stream<SignedChoice> everyChoice() {
    return Stream.of(VideoQuality.values())
        .flatMap(requested ->
            Stream.concat(
                Stream.of(SignedChoice.of(requested)),
                Stream.of(PlaybackFormatChange.values())
                    .map(change ->
                        new SignedChoice(requested, Optional.of(change), causeOf(change)))));
  }

  private static Optional<UploadBudgetCause> causeOf(PlaybackFormatChange change) {
    return Optional.of(new UploadBudgetCause(Integer.MAX_VALUE))
        .filter(_ -> change == PlaybackFormatChange.HDR_NOT_KEPT);
  }

  private long requestBytesOf(StreamSession session, SignedChoice choice) {
    var signed = signedDecisions.signedDecisionsOf(session, choice);
    return session.getStreamSessionId().toString().length()
        + signed.length()
        + REQUEST_ALLOWANCE_BYTES;
  }

  private SignedDecisionsService signedDecisionsService() {
    var keys = crypto.tokenSigningKeys(tokenProperties());
    return new SignedDecisionsService(
        crypto.jwtEncoder(keys), keys, StreamingProperties.builder().build());
  }
}
