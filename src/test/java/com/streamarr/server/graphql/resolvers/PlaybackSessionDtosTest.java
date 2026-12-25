package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.graphql.dto.PlaybackFormatAttemptDto;
import com.streamarr.server.graphql.dto.PlaybackSessionDto;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.TokenClaims;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import com.streamarr.server.support.TokenTestSupport;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Session DTOs Tests")
class PlaybackSessionDtosTest {

  private static final String SIGNED_DECISIONS = "signed-decisions-of-the-details";

  private final AuthTokenProperties properties = tokenProperties();
  private final TokenCryptoConfig crypto = new TokenCryptoConfig();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final PlaybackSessionDtos dtos =
      PlaybackSessionDtos.builder()
          .playbackTokenIssuer(
              new PlaybackTokenIssuer(
                  crypto.jwtEncoder(crypto.tokenSigningKeys(properties)),
                  properties,
                  Clock.systemUTC()))
          .signedDecisionsService(
              new SignedDecisionsService(
                  crypto.jwtEncoder(crypto.tokenSigningKeys(properties)),
                  crypto.tokenSigningKeys(properties),
                  StreamingProperties.builder().build()))
          .uploadBudget(UploadBudgetFixture.OFF)
          .serverSettingsService(defaultServerSettings())
          .replacementSubtitleTracks(
              new ReplacementSubtitleTrackDetails(
                  new ReplacementSubtitleTracks(
                      (_, _) -> StreamSessionSubtitles.none(), mediaFiles),
                  new PreferredSubtitleTrack(
                      mediaFiles,
                      noLanguagePreferences(),
                      playbackServiceBuilder(new FakeCreatingStreamingService()).build())))
          .build();
  private final UUID viewerProfileId = UUID.randomUUID();
  private final UUID playbackSessionId = UUID.randomUUID();
  private final UUID streamSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should join the signed decisions to a playback token for the caller when no domain stream"
          + " session stands behind the details")
  void shouldJoinTheSignedDecisionsToATokenForTheCallerWhenNoDomainStreamSessionStandsBehind() {
    var replacement =
        StreamSessionDetails.ReplacementSubtitleTrack.builder()
            .position(2)
            .name("English")
            .language(Optional.of("en"))
            .forced(false)
            .preferred(true)
            .build();

    var dto = dtos.of(playbackOwnedBy(viewerProfileId), viewer(), () -> List.of(replacement));

    assertThat(dto.audioSelection())
        .isEqualTo(new PlaybackSessionDto.AudioSelection(1, true, "English 5.1"));
    assertThat(dto.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt.class,
            ready ->
                assertThat(ready.streamSession())
                    .isInstanceOfSatisfying(
                        StreamSessionDto.HlsStreamSession.class,
                        hls -> {
                          var root =
                              "/api/stream/%s/%s/".formatted(streamSessionId, SIGNED_DECISIONS);
                          assertThat(hls.streamUrl())
                              .startsWith(
                                  root + "multivariant.m3u8?ps=" + playbackSessionId + "&t=");
                          var token = TokenTestSupport.decode(tokenOf(hls.streamUrl()), properties);
                          assertThat(token.getClaimAsString(TokenClaims.PROFILE_ID))
                              .isEqualTo(viewerProfileId.toString());
                          assertThat(token.getClaimAsString(TokenClaims.STREAM_SESSION_ID))
                              .isEqualTo(streamSessionId.toString());
                          assertThat(hls.replacementSubtitleTrackReader().get())
                              .containsExactly(replacement);
                        }));
  }

  @Test
  @DisplayName("Should mint another playback token when the owner reads the same details again")
  void shouldMintAnotherPlaybackTokenWhenTheOwnerReadsTheSameDetailsAgain() {
    var details = playbackOwnedBy(viewerProfileId);

    var first = tokenIdOf(dtos.of(details, viewer(), List::of));
    var second = tokenIdOf(dtos.of(details, viewer(), List::of));

    assertThat(second).isNotEqualTo(first);
  }

  @Test
  @DisplayName("Should refuse the playback session when the caller does not own its stream session")
  void shouldRefuseThePlaybackSessionWhenTheCallerDoesNotOwnItsStreamSession() {
    var someoneElses = playbackOwnedBy(UUID.randomUUID());
    var viewer = viewer();

    assertThatThrownBy(() -> dtos.of(someoneElses, viewer, List::of))
        .isInstanceOf(SessionNotFoundException.class);
  }

  private PlaybackSessionDetails playbackOwnedBy(UUID ownerProfileId) {
    var streamSession =
        StreamSessionDetails.builder()
            .id(streamSessionId)
            .ownerProfileId(ownerProfileId)
            .mediaEnd(Duration.ofMinutes(90))
            .signedDecisions(SIGNED_DECISIONS)
            .videoRange(VideoRange.SDR)
            .uploadBudgetUse(UploadBudgetUse.BUDGET_OFF)
            .startPosition(Optional.empty())
            .subtitleTracks(List.of())
            .pgsDocuments(List.of())
            .fonts(List.of())
            .audioSelection(
                Optional.of(
                    new StreamSessionDetails.AudioSelection(1, true, Optional.of("English 5.1"))))
            .delivery(
                StreamSessionDetails.Hls.builder()
                    .transcodeMode(TranscodeMode.REMUX)
                    .replacementAudioTracks(List.of())
                    .normalEnd(Optional.empty())
                    .startingSubtitleRendition(Optional.empty())
                    .burnedInSubtitleTrackPosition(OptionalInt.empty())
                    .build())
            .build();
    return PlaybackSessionDetails.builder()
        .id(playbackSessionId)
        .formatAttemptCount(1)
        .maximumFormatAttempts(3)
        .requestedChoice(VideoQuality.AUTO)
        .playbackChoice(VideoQuality.AUTO)
        .formatChange(Optional.empty())
        .formatChangeCause(Optional.empty())
        .offeredChoices(List.of(VideoQuality.AUTO))
        .imageSubtitleTracks(List.of())
        .currentFormatAttempt(new PlaybackSessionDetails.FormatAttempt.Ready(streamSession))
        .decisions(List.of())
        .trackSwitchFailure(Optional.empty())
        .build();
  }

  private AuthenticatedIdentity viewer() {
    return identityFor(defaultPlaybackAuthorityBuilder().profileId(viewerProfileId).build());
  }

  private String tokenIdOf(PlaybackSessionDto dto) {
    if (dto.currentFormatAttempt()
            instanceof PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt ready
        && ready.streamSession() instanceof StreamSessionDto.HlsStreamSession hls) {
      return TokenTestSupport.decode(tokenOf(hls.streamUrl()), properties).getId();
    }

    throw new AssertionError("No ready HLS stream session in " + dto);
  }

  private static String tokenOf(String url) {
    return url.substring(url.indexOf("&t=") + "&t=".length());
  }
}
