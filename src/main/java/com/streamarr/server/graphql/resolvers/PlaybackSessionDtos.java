package com.streamarr.server.graphql.resolvers;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.graphql.dto.PlaybackDecisionDto;
import com.streamarr.server.graphql.dto.PlaybackFormatAttemptDto;
import com.streamarr.server.graphql.dto.PlaybackSessionDto;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import com.streamarr.server.graphql.dto.TrackSwitchFailureDto;
import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionErrors;
import com.streamarr.server.services.auth.AccessToken;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenGrant;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import com.streamarr.server.services.streaming.playlist.StreamUrlQuery;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Builds the playback session that a caller reads. Its stream URLs join the stream session's signed
 * decisions to a playback token for that caller, which the issuer mints only for the owner.
 */
@Component
@Builder
@RequiredArgsConstructor
public class PlaybackSessionDtos {

  private static final double NANOSECONDS_PER_SECOND = 1_000_000_000d;

  private final PlaybackTokenIssuer playbackTokenIssuer;
  private final SignedDecisionsService signedDecisionsService;
  private final UploadBudget uploadBudget;
  private final ServerSettingsService serverSettingsService;
  private final ReplacementSubtitleTrackDetails replacementSubtitleTracks;

  /** The playback session that this server instance holds, as the caller reads it. */
  public PlaybackSessionDto of(
      @NonNull PlaybackSessionSnapshot snapshot, @NonNull AuthenticatedIdentity caller) {
    return of(snapshot, caller, UnaryOperator.identity());
  }

  /** As the caller reads it, with its replacement subtitle tracks read through {@code tracks}. */
  PlaybackSessionDto of(
      PlaybackSessionSnapshot snapshot,
      AuthenticatedIdentity caller,
      UnaryOperator<Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>>> tracks) {
    var details =
        PlaybackSessionDetails.of(
            snapshot, signedDecisionsService::signedDecisionsOf, uploadBudget::useOf);
    return of(details, caller, tracks.apply(replacementTrackReaderOf(snapshot)));
  }

  /** The playback session as the caller reads it, with no domain object behind it. */
  PlaybackSessionDto of(
      @NonNull PlaybackSessionDetails details,
      @NonNull AuthenticatedIdentity caller,
      @NonNull
          Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementTrackReader) {
    var attempt =
        switch (details.currentFormatAttempt()) {
          case PlaybackSessionDetails.FormatAttempt.Pending(var streamSessionId) ->
              new PlaybackFormatAttemptDto.PendingPlaybackFormatAttempt(streamSessionId.toString());
          case PlaybackSessionDetails.FormatAttempt.Ready(var streamSession) ->
              new PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt(
                  streamSessionDto(
                      streamSession,
                      streamUrlsOf(details.id(), streamSession, caller),
                      replacementTrackReader));
          case PlaybackSessionDetails.FormatAttempt.Failed(var streamSessionId, var reason) ->
              new PlaybackFormatAttemptDto.FailedPlaybackFormatAttempt(
                  streamSessionId.toString(), PlaybackSessionErrors.ofFailure(reason));
        };
    return PlaybackSessionDto.builder()
        .id(details.id().toString())
        .formatAttemptCount(details.formatAttemptCount())
        .maximumFormatAttempts(details.maximumFormatAttempts())
        .requestedChoice(details.requestedChoice().name())
        .playbackChoice(details.playbackChoice().name())
        .formatChange(details.formatChange().map(Enum::name).orElse(null))
        .formatChangeCause(
            details
                .formatChangeCause()
                .map(budget ->
                    new PlaybackSessionDto.UploadBudgetCause(
                        budget.internetUploadMegabitsPerSecond()))
                .orElse(null))
        .offeredChoices(details.offeredChoices().stream().map(Enum::name).toList())
        .imageSubtitleTracks(
            details.imageSubtitleTracks().stream()
                .map(PlaybackSessionDtos::imageSubtitleTrack)
                .toList())
        .audioSelection(audioSelectionOf(details).orElse(null))
        .currentFormatAttempt(attempt)
        .decisions(details.decisions().stream().map(PlaybackDecisionDto::from).toList())
        .trackSwitchFailure(
            details
                .trackSwitchFailure()
                .map(track ->
                    new TrackSwitchFailureDto(
                        track.name(), PlaybackSessionErrors.trackSwitchFailedMessage(track)))
                .orElse(null))
        .build();
  }

  private Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementTrackReaderOf(
      PlaybackSessionSnapshot snapshot) {
    if (!(snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session))) {
      return List::of;
    }

    return () -> replacementSubtitleTracks.of(session);
  }

  private static Optional<PlaybackSessionDto.AudioSelection> audioSelectionOf(
      PlaybackSessionDetails details) {
    if (!(details.currentFormatAttempt()
        instanceof PlaybackSessionDetails.FormatAttempt.Ready(var streamSession))) {
      return Optional.empty();
    }

    return streamSession
        .audioSelection()
        .map(selection ->
            new PlaybackSessionDto.AudioSelection(
                selection.position(),
                selection.chosenByViewer(),
                selection.renditionName().orElse(null)));
  }

  private static PlaybackSessionDto.ImageSubtitleTrack imageSubtitleTrack(
      ImageSubtitleTrack track) {
    return PlaybackSessionDto.ImageSubtitleTrack.builder()
        .position(track.position())
        .name(track.name())
        .format(track.format().name())
        .language(track.language().orElse(null))
        .forced(track.forced())
        .hearingImpaired(track.hearingImpaired())
        .build();
  }

  private static StreamSessionDto streamSessionDto(
      StreamSessionDetails session,
      StreamUrls urls,
      Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementTrackReader) {
    return switch (session.delivery()) {
      case StreamSessionDetails.Hls hls ->
          StreamSessionDto.HlsStreamSession.builder()
              .id(session.id().toString())
              .streamUrl(urls.of("multivariant.m3u8"))
              .subtitleTracks(subtitleTracks(session, urls))
              .pgsTracks(pgsTracks(session, urls))
              .replacementAudioTracks(replacementAudioTracks(hls))
              .replacementSubtitleTrackReader(replacementTrackReader)
              .fonts(fonts(session, urls))
              .transcodeMode(hls.transcodeMode().name())
              .videoRange(session.videoRange().name())
              .mediaEndSeconds(hls.normalEnd().map(end -> end.toMillis() / 1000.0).orElse(null))
              .startPositionSeconds(startPositionSeconds(session))
              .startingSubtitleRendition(
                  hls.startingSubtitleRendition()
                      .map(PlaybackSessionDtos::subtitleRendition)
                      .orElse(null))
              .burnedInSubtitleTrackPosition(nullable(hls.burnedInSubtitleTrackPosition()))
              .uploadBudgetUse(session.uploadBudgetUse().name())
              .build();
      case StreamSessionDetails.DirectPlay directPlay ->
          StreamSessionDto.DirectPlayStreamSession.builder()
              .id(session.id().toString())
              .streamUrl(urls.of("source." + directPlay.sourceContainer().getExtension()))
              .subtitleTracks(subtitleTracks(session, urls))
              .pgsTracks(pgsTracks(session, urls))
              .replacementSubtitleTrackReader(replacementTrackReader)
              .fonts(fonts(session, urls))
              .sourceContainer(directPlay.sourceContainer().name())
              .videoRange(session.videoRange().name())
              .startPositionSeconds(startPositionSeconds(session))
              .audioTrackPosition(nullable(directPlay.audioTrackPosition()))
              .audioTracks(audioTracks(directPlay))
              .uploadBudgetUse(session.uploadBudgetUse().name())
              .build();
    };
  }

  private static StreamSessionDto.SubtitleRendition subtitleRendition(
      StreamSessionDetails.SubtitleTrack rendition) {
    return StreamSessionDto.SubtitleRendition.builder()
        .name(rendition.name())
        .language(rendition.language().orElse(null))
        .build();
  }

  private static List<StreamSessionDto.SubtitleTrack> subtitleTracks(
      StreamSessionDetails session, StreamUrls urls) {
    return session.subtitleTracks().stream().map(track -> subtitleTrack(track, urls)).toList();
  }

  // GraphQL's null names a track without an original document.
  private static StreamSessionDto.SubtitleTrack subtitleTrack(
      StreamSessionDetails.SubtitleTrack track, StreamUrls urls) {
    var originalUrl = originalDocumentUrl(urls, track.number());
    return StreamSessionDto.SubtitleTrack.builder()
        .number(track.number())
        .position(track.position())
        .name(track.name())
        .language(track.language().orElse(null))
        .forced(track.forced())
        .originalDocument(
            track
                .originalDocument()
                .map(format -> new StreamSessionDto.OriginalDocument(format.name(), originalUrl))
                .orElse(null))
        .build();
  }

  private static List<StreamSessionDto.PgsTrack> pgsTracks(
      StreamSessionDetails session, StreamUrls urls) {
    return session.pgsDocuments().stream()
        .map(document ->
            new StreamSessionDto.PgsTrack(
                document.position(),
                new StreamSessionDto.OriginalDocument(
                    OriginalDocumentFormat.PGS.name(),
                    originalDocumentUrl(urls, document.trackNumber()))))
        .toList();
  }

  private static String originalDocumentUrl(StreamUrls urls, int trackNumber) {
    return urls.of("subtitles/" + trackNumber + "/original");
  }

  private static List<StreamSessionDto.Font> fonts(StreamSessionDetails session, StreamUrls urls) {
    return session.fonts().stream()
        .map(font ->
            StreamSessionDto.Font.builder()
                .fileName(font.fileName().orElse(null))
                .mediaType(font.mediaType().orElse(null))
                .url(urls.of("fonts/" + font.streamIndex()))
                .build())
        .toList();
  }

  // GraphQL's null names a track without a language.
  private static List<StreamSessionDto.ReplacementAudioTrack> replacementAudioTracks(
      StreamSessionDetails.Hls hls) {
    return hls.replacementAudioTracks().stream()
        .map(track ->
            StreamSessionDto.ReplacementAudioTrack.builder()
                .position(track.position())
                .name(track.name())
                .language(track.languageTag().orElse(null))
                .mediaEndSeconds(track.mediaEnd().toNanos() / NANOSECONDS_PER_SECOND)
                .build())
        .toList();
  }

  private static Double startPositionSeconds(StreamSessionDetails session) {
    return session
        .startPosition()
        .map(position -> position.toNanos() / NANOSECONDS_PER_SECOND)
        .orElse(null);
  }

  private static List<StreamSessionDto.AudioTrack> audioTracks(
      StreamSessionDetails.DirectPlay directPlay) {
    var inStreamOrder = directPlay.audioTracks();
    return IntStream.range(0, inStreamOrder.size())
        .mapToObj(position ->
            StreamSessionDto.AudioTrack.builder()
                .position(position)
                .language(inStreamOrder.get(position).language().orElse(null))
                .title(inStreamOrder.get(position).title().orElse(null))
                .build())
        .toList();
  }

  // GraphQL's null names an absent position.
  private static Integer nullable(OptionalInt position) {
    if (position.isEmpty()) {
      return null;
    }

    return position.getAsInt();
  }

  // The issuer refuses to mint for a stream session that the caller does not own, so every DTO
  // checks ownership wherever it is built.
  private StreamUrls streamUrlsOf(
      UUID playbackSessionId, StreamSessionDetails session, AuthenticatedIdentity caller) {
    var grant =
        PlaybackTokenGrant.builder()
            .streamSessionId(session.id())
            .ownerProfileId(session.ownerProfileId())
            .validity(playbackTokenValidity(session))
            .build();
    return new StreamUrls(playbackSessionId, session, playbackTokenIssuer.issue(caller, grant));
  }

  /**
   * The URLs of one stream session's resources, which all carry its signed decisions right after
   * its ID, and its playback session ID and one playback token in the query.
   */
  private record StreamUrls(
      UUID playbackSessionId, StreamSessionDetails session, AccessToken token) {

    String of(String resource) {
      return "/api/stream/%s/%s/%s?%s"
          .formatted(
              session.id(),
              session.signedDecisions(),
              resource,
              StreamUrlQuery.of(playbackSessionId, token.value()));
    }
  }

  // The token lasts through the media end, where the stream session's media ends, and not the
  // duration that the container header states, which can lie far from it or be missing.
  private Duration playbackTokenValidity(StreamSessionDetails session) {
    return session.mediaEnd().plus(serverSettingsService.idleSegmentRetention());
  }
}
