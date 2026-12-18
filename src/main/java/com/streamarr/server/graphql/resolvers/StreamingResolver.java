package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsMutation;
import com.netflix.graphql.dgs.DgsQuery;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.graphql.dto.PlaybackDecisionDto;
import com.streamarr.server.graphql.dto.PlaybackFormatAttemptDto;
import com.streamarr.server.graphql.dto.PlaybackSessionDto;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import com.streamarr.server.graphql.dto.StreamingOptionsInput;
import com.streamarr.server.graphql.dto.TrackSwitchFailureDto;
import com.streamarr.server.graphql.mutation.InputPath;
import com.streamarr.server.graphql.mutation.MutationError;
import com.streamarr.server.graphql.mutation.MutationPayloads;
import com.streamarr.server.graphql.mutation.streaming.CapabilityDeclarationErrors;
import com.streamarr.server.graphql.mutation.streaming.CreatePlaybackSessionInput;
import com.streamarr.server.graphql.mutation.streaming.CreatePlaybackSessionPayload;
import com.streamarr.server.graphql.mutation.streaming.CreateStreamSessionError;
import com.streamarr.server.graphql.mutation.streaming.DestroyPlaybackSessionInput;
import com.streamarr.server.graphql.mutation.streaming.DestroyPlaybackSessionPayload;
import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionError;
import com.streamarr.server.graphql.mutation.streaming.ReportPlaybackFormatFailureInput;
import com.streamarr.server.graphql.mutation.streaming.ReportPlaybackFormatFailurePayload;
import com.streamarr.server.graphql.mutation.streaming.SwitchPlaybackAudioTrackInput;
import com.streamarr.server.graphql.mutation.streaming.SwitchPlaybackAudioTrackPayload;
import com.streamarr.server.graphql.mutation.streaming.SwitchPlaybackSubtitleTrackInput;
import com.streamarr.server.graphql.mutation.streaming.SwitchPlaybackSubtitleTrackPayload;
import com.streamarr.server.graphql.mutation.watchprogress.MarkUnwatchedError;
import com.streamarr.server.graphql.mutation.watchprogress.MarkUnwatchedInput;
import com.streamarr.server.graphql.mutation.watchprogress.MarkUnwatchedPayload;
import com.streamarr.server.graphql.mutation.watchprogress.MarkWatchedError;
import com.streamarr.server.graphql.mutation.watchprogress.MarkWatchedInput;
import com.streamarr.server.graphql.mutation.watchprogress.MarkWatchedPayload;
import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.SubscriptionPayloads;
import com.streamarr.server.services.auth.AccessToken;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.AudioTrackSwitchRejection;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.PlaybackSessionFailure;
import com.streamarr.server.services.streaming.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackSwitchRejection;
import com.streamarr.server.services.streaming.SubtitleTrackSwitcher;
import com.streamarr.server.services.streaming.SwitchPlaybackAudioTrackCommand;
import com.streamarr.server.services.streaming.SwitchPlaybackSubtitleTrackCommand;
import com.streamarr.server.services.streaming.SwitchedTrack;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.watchprogress.MarkUnwatchedRejection;
import com.streamarr.server.services.watchprogress.MarkWatchedRejection;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.streamarr.server.services.watchprogress.WatchStatusService;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;

@DgsComponent
@RequiredArgsConstructor
public class StreamingResolver {

  private static final String ITEM_ID = "itemId";
  private static final String PLAYBACK_SESSION_ID = "playbackSessionId";
  private static final String STREAM_SESSION_ID = "streamSessionId";
  private static final String POSITION_SECONDS = "positionSeconds";
  private static final String MEDIA_FILE_GONE =
      "This video's file is no longer on the server. Go back to your library. If the video is still there, open it again.";
  private static final String INVALID_ITEM_ID = "Enter a valid item ID.";
  private static final String ITEM_NOT_FOUND = "This item no longer exists.";
  private static final String AUDIO_TRACK_SWITCH_FAILED =
      "The audio track can't change now. Keep the current audio track, or try again later.";
  private static final String SUBTITLE_TRACK_SWITCH_FAILED =
      "The subtitle track can't change now. Keep watching, or try again later.";
  private static final String STREAM_URL_TOO_LONG =
      "This video can't stream: its stream address is longer than the server accepts. Ask the"
          + " server's admin to raise the server's request header size limit.";
  private static final double NANOSECONDS_PER_SECOND = 1_000_000_000d;

  private final PlaybackSessionService playbackSessions;
  private final AuthorizationService authorizationService;
  private final PlaybackTokenIssuer playbackTokenIssuer;
  private final SignedDecisionsService signedDecisionsService;
  private final ServerSettingsService serverSettingsService;
  private final SessionProgressService sessionProgressService;
  private final WatchStatusService watchStatusService;

  private final KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      finishedSubtitleExtractions;
  private final KeyedSubscriptionBroadcaster<UUID, PlaybackSessionChangedEvent> playbackChanges;

  private final SubscriptionPayloads payloads;
  private final SubtitleTrackSwitcher subtitleTrackSwitcher;

  private PlaybackSessionDto toCreatedSessionDto(PlaybackSessionSnapshot session) {
    try {
      return toPlaybackDto(session);
    } catch (RuntimeException exception) {
      playbackSessions.abandonStart(session.playbackSessionId());
      throw exception;
    }
  }

  @DgsMutation
  public CreatePlaybackSessionPayload createPlaybackSession(
      @InputArgument CreatePlaybackSessionInput input) {
    authorizationService.requireProfile();
    return MutationPayloads.withUuid(
        input.mediaFileId(),
        id -> createSession(id, input),
        () ->
            MutationPayloads.inputError(
                new CreateStreamSessionError.InvalidIdError(
                    "Enter a valid media file ID.", InputPath.of("mediaFileId")),
                CreatePlaybackSessionPayload::new));
  }

  private CreatePlaybackSessionPayload createSession(
      UUID mediaFileId, CreatePlaybackSessionInput input) {
    try {
      var outcome =
          playbackSessions.start(
              StartPlaybackSessionCommand.builder()
                  .mediaFileId(mediaFileId)
                  .identity(authorizationService.currentIdentity())
                  .options(mapOptions(input.options()))
                  .capabilityDeclaration(input.capabilities().toDeclaration())
                  .startPosition(
                      Optional.ofNullable(input.startPositionSeconds()).map(this::toPosition))
                  .subtitleTrackPosition(subtitleTrackPositionOf(input.subtitleTrackPosition()))
                  .build());
      return MutationPayloads.payload(
          outcome.map(this::toCreatedSessionDto),
          this::startPlaybackError,
          CreatePlaybackSessionPayload::new);
    } catch (PlaybackSessionClosedException _) {
      return MutationPayloads.inputError(closedError(), CreatePlaybackSessionPayload::new);
    }
  }

  private MutationError startPlaybackError(StartPlaybackSessionRejection rejection) {
    return switch (rejection) {
      case CreateStreamSessionRejection streamRejection -> createSessionError(streamRejection);
      case CapabilityDeclarationRejection declarationRejection ->
          CapabilityDeclarationErrors.toError(declarationRejection);
      case StartPlaybackSessionRejection.SubtitleTrackNotExtracted() -> subtitleTrackNotExtracted();
    };
  }

  private MutationError createSessionError(CreateStreamSessionRejection rejection) {
    return switch (rejection) {
      case CreateStreamSessionRejection.TranscodeCapacityUnavailable _ ->
          new CreateStreamSessionError.TranscodeCapacityUnavailableError(
              "The server can't start this video right now. Try again in a few minutes.");
      case CreateStreamSessionRejection.MediaFileNotFound _ ->
          new CreateStreamSessionError.MediaFileNotFoundError(
              MEDIA_FILE_GONE, InputPath.of("mediaFileId"));
      case CreateStreamSessionRejection.ProbeNotReady() ->
          new CreateStreamSessionError.MediaFileProbeNotReadyError(
              "The server is still preparing this video. Try again in a few minutes.");
      case CreateStreamSessionRejection.ProbeFailed(var reason) -> probeFailureError(reason);
      case CreateStreamSessionRejection.FrameRateUnknown() ->
          new CreateStreamSessionError.MediaFileFrameRateUnknownError(
              "This video needs converting, but the server can't find its frame rate. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.InvalidPictureSize() ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has no usable picture size. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.NoEligibleVideoFormat() ->
          new CreateStreamSessionError.NoEligibleVideoFormatError(
              "The server can't find a video format this device can play. Try another device.");
      case CreateStreamSessionRejection.NoMediaSegments() ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has no playable length. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.StartPositionOutOfRange() ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "This video can't start at that point. Play it from the beginning instead.",
              InputPath.of("startPositionSeconds"));
      case CreateStreamSessionRejection.StreamUrlTooLong() ->
          new PlaybackSessionError.PlaybackStartupFailedError(STREAM_URL_TOO_LONG);
    };
  }

  // Rounding down keeps a position a fraction of a nanosecond below zero negative, so the service
  // refuses it.
  private Duration toPosition(double seconds) {
    return Duration.ofNanos((long) Math.floor(seconds * NANOSECONDS_PER_SECOND));
  }

  private CreateStreamSessionError probeFailureError(ProbeError reason) {
    return switch (reason) {
      case INVALID_MEDIA ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "The server can't read this video file. Ask your server admin to check the file.");
      case RESULT_TOO_LARGE ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has more tracks or metadata than the server can read. Ask your server admin to check the file.");
      case NO_VIDEO_STREAM ->
          new CreateStreamSessionError.MediaFileHasNoVideoError(
              "This file has no video to play. Ask your server admin to check the file.");
    };
  }

  @DgsQuery
  public Optional<PlaybackSessionDto> playbackSession(@InputArgument String id) {
    authorizationService.requireProfile();
    return playbackSessions.access(playbackRequest(parseUuid(id))).map(this::toPlaybackDto);
  }

  @DgsMutation
  public ReportPlaybackFormatFailurePayload reportPlaybackFormatFailure(
      @InputArgument ReportPlaybackFormatFailureInput input) {
    authorizationService.requireProfile();
    return MutationPayloads.withUuid(
        input.playbackSessionId(),
        playbackId ->
            MutationPayloads.withUuid(
                input.streamSessionId(),
                streamId -> reportFailure(input, playbackId, streamId),
                () -> invalidReportId(STREAM_SESSION_ID)),
        () -> invalidReportId(PLAYBACK_SESSION_ID));
  }

  private ReportPlaybackFormatFailurePayload reportFailure(
      ReportPlaybackFormatFailureInput input, UUID playbackId, UUID streamId) {
    return playbackSessions
        .reportFormatFailure(
            ReportPlaybackFormatFailureCommand.builder()
                .playbackSessionId(playbackId)
                .streamSessionId(streamId)
                .identity(authorizationService.currentIdentity())
                .reason(input.reason())
                .build())
        .map(
            snapshot ->
                new ReportPlaybackFormatFailurePayload(
                    Optional.of(toPlaybackDto(snapshot)), List.of()))
        .orElseGet(
            () ->
                MutationPayloads.inputError(
                    closedError(), ReportPlaybackFormatFailurePayload::new));
  }

  private ReportPlaybackFormatFailurePayload invalidReportId(String field) {
    return MutationPayloads.inputError(
        invalidPlaybackId(field), ReportPlaybackFormatFailurePayload::new);
  }

  @DgsMutation
  public SwitchPlaybackAudioTrackPayload switchPlaybackAudioTrack(
      @InputArgument SwitchPlaybackAudioTrackInput input) {
    authorizationService.requireProfile();
    return MutationPayloads.withUuid(
        input.playbackSessionId(),
        playbackId ->
            MutationPayloads.withUuid(
                input.streamSessionId(),
                streamId -> switchAudioTrack(input, playbackId, streamId),
                () -> invalidSwitchId(STREAM_SESSION_ID)),
        () -> invalidSwitchId(PLAYBACK_SESSION_ID));
  }

  private SwitchPlaybackAudioTrackPayload switchAudioTrack(
      SwitchPlaybackAudioTrackInput input, UUID playbackId, UUID streamId) {
    var selection = input.selection();
    var command =
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(playbackId)
            .streamSessionId(streamId)
            .identity(authorizationService.currentIdentity())
            .selection(
                selection.position() != null
                    ? new SwitchPlaybackAudioTrackCommand.AtPosition(selection.position())
                    : new SwitchPlaybackAudioTrackCommand.Rendition(selection.renditionName()))
            .position(toPosition(input.positionSeconds()));
    var outcome = playbackSessions.switchAudioTrack(command.build());
    if (outcome instanceof Outcome.Rejected(var rejections)
        && rejections.getFirst()
            instanceof AudioTrackSwitchRejection.StreamSessionReplaced replaced) {
      return MutationPayloads.errorBeside(
          toPlaybackDto(replaced.playbackSession()),
          audioTrackSwitchError(replaced),
          SwitchPlaybackAudioTrackPayload::new);
    }

    return MutationPayloads.payload(
        outcome.map(this::toPlaybackDto),
        this::audioTrackSwitchError,
        SwitchPlaybackAudioTrackPayload::new);
  }

  private MutationError audioTrackSwitchError(AudioTrackSwitchRejection rejection) {
    return switch (rejection) {
      case AudioTrackSwitchRejection.PlaybackSessionClosed() -> closedError();
      case AudioTrackSwitchRejection.StreamSessionReplaced _ ->
          streamSessionReplaced(
              "Playback changed before this audio choice arrived. Choose the audio track again.");
      case AudioTrackSwitchRejection.AudioRenditionNotFound() ->
          new PlaybackSessionError.AudioRenditionNotFoundError(
              "This audio rendition is unavailable. Choose another audio track.",
              InputPath.of("selection", "renditionName"));
      case AudioTrackSwitchRejection.AudioTrackNotInFile() ->
          new PlaybackSessionError.AudioTrackNotInFileError(
              "This video has no audio track there. Choose another audio track.",
              InputPath.of("selection", "position"));
      case AudioTrackSwitchRejection.AudioTrackEnded() ->
          new PlaybackSessionError.AudioTrackEndedError(
              "This audio track ends before this point. Choose another audio track.",
              InputPath.of(POSITION_SECONDS));
      case AudioTrackSwitchRejection.StreamSessionFailed() ->
          new PlaybackSessionError.PlaybackStartupFailedError(AUDIO_TRACK_SWITCH_FAILED);
      case AudioTrackSwitchRejection.PlaybackSessionFailed(var failure) -> playbackFailure(failure);
      case AudioTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.StartPositionOutOfRange()) ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "The audio track can't start at that point. Choose the audio track again.",
              InputPath.of(POSITION_SECONDS));
      case AudioTrackSwitchRejection.StreamSessionRefused(var refusal) ->
          createSessionError(refusal);
    };
  }

  @DgsMutation
  public SwitchPlaybackSubtitleTrackPayload switchPlaybackSubtitleTrack(
      @InputArgument SwitchPlaybackSubtitleTrackInput input) {
    authorizationService.requireProfile();
    return MutationPayloads.withUuid(
        input.playbackSessionId(),
        playbackId ->
            MutationPayloads.withUuid(
                input.streamSessionId(),
                streamId -> switchSubtitleTrack(input, playbackId, streamId),
                () -> invalidSubtitleSwitchId(STREAM_SESSION_ID)),
        () -> invalidSubtitleSwitchId(PLAYBACK_SESSION_ID));
  }

  private SwitchPlaybackSubtitleTrackPayload switchSubtitleTrack(
      SwitchPlaybackSubtitleTrackInput input, UUID playbackId, UUID streamId) {
    var outcome =
        subtitleTrackSwitcher.switchSubtitleTrack(
            SwitchPlaybackSubtitleTrackCommand.builder()
                .playbackSessionId(playbackId)
                .streamSessionId(streamId)
                .identity(authorizationService.currentIdentity())
                .subtitleTrackPosition(subtitleTrackPositionOf(input.subtitleTrackPosition()))
                .position(toPosition(input.positionSeconds()))
                .build());
    if (outcome instanceof Outcome.Rejected(var rejections)
        && rejections.getFirst()
            instanceof SubtitleTrackSwitchRejection.StreamSessionReplaced replaced) {
      return MutationPayloads.errorBeside(
          toPlaybackDto(replaced.playbackSession()),
          subtitleTrackSwitchError(replaced),
          SwitchPlaybackSubtitleTrackPayload::new);
    }

    return MutationPayloads.payload(
        outcome.map(this::toPlaybackDto),
        this::subtitleTrackSwitchError,
        SwitchPlaybackSubtitleTrackPayload::new);
  }

  private static OptionalInt subtitleTrackPositionOf(Integer position) {
    if (position == null) {
      return OptionalInt.empty();
    }

    return OptionalInt.of(position);
  }

  private static PlaybackSessionError.StreamSessionReplacedError streamSessionReplaced(
      String message) {
    return new PlaybackSessionError.StreamSessionReplacedError(
        message, InputPath.of(STREAM_SESSION_ID));
  }

  private static PlaybackSessionError.SubtitleTrackNotExtractedError subtitleTrackNotExtracted() {
    return new PlaybackSessionError.SubtitleTrackNotExtractedError(
        "This subtitle track isn't available. Choose another subtitle track.",
        InputPath.of("subtitleTrackPosition"));
  }

  private MutationError subtitleTrackSwitchError(SubtitleTrackSwitchRejection rejection) {
    return switch (rejection) {
      case SubtitleTrackSwitchRejection.PlaybackSessionClosed() -> closedError();
      case SubtitleTrackSwitchRejection.StreamSessionReplaced _ ->
          streamSessionReplaced(
              "Playback changed before this subtitle choice arrived. Choose the subtitle track again.");
      case SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted() -> subtitleTrackNotExtracted();
      case SubtitleTrackSwitchRejection.StreamSessionFailed() ->
          new PlaybackSessionError.PlaybackStartupFailedError(SUBTITLE_TRACK_SWITCH_FAILED);
      case SubtitleTrackSwitchRejection.PlaybackSessionFailed(var failure) ->
          playbackFailure(failure);
      case SubtitleTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.StartPositionOutOfRange()) ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "The subtitle track can't start at that point. Choose the subtitle track again.",
              InputPath.of(POSITION_SECONDS));
      case SubtitleTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.MediaFileNotFound(_)) ->
          new CreateStreamSessionError.MediaFileNotFoundError(
              MEDIA_FILE_GONE, InputPath.of(PLAYBACK_SESSION_ID));
      case SubtitleTrackSwitchRejection.StreamSessionRefused(var refusal) ->
          createSessionError(refusal);
    };
  }

  private SwitchPlaybackSubtitleTrackPayload invalidSubtitleSwitchId(String field) {
    return MutationPayloads.inputError(
        invalidPlaybackId(field), SwitchPlaybackSubtitleTrackPayload::new);
  }

  private SwitchPlaybackAudioTrackPayload invalidSwitchId(String field) {
    return MutationPayloads.inputError(
        invalidPlaybackId(field), SwitchPlaybackAudioTrackPayload::new);
  }

  @DgsMutation
  public DestroyPlaybackSessionPayload destroyPlaybackSession(
      @InputArgument DestroyPlaybackSessionInput input) {
    authorizationService.requireProfile();
    return MutationPayloads.withUuid(
        input.playbackSessionId(),
        id -> {
          playbackSessions.close(playbackRequest(id));
          return new DestroyPlaybackSessionPayload(Optional.of(id.toString()), List.of());
        },
        () ->
            MutationPayloads.inputError(
                invalidPlaybackId(PLAYBACK_SESSION_ID), DestroyPlaybackSessionPayload::new));
  }

  @DgsSubscription
  public Publisher<DataFetcherResult<PlaybackSessionDto>> playbackSessionChanged(
      @InputArgument String playbackSessionId, DataFetchingEnvironment field) {
    var request = playbackRequest(parseUuid(playbackSessionId));
    var changes =
        playbackSessions.ownsOpenSession(request)
            ? playbackChanges.register(
                request.playbackSessionId(), () -> playbackSessions.ownsOpenSession(request))
            : playbackChanges.registerWithoutKey();
    return changes.handle(
        (_, delivery) ->
            playbackSessions
                .observe(request)
                .map(
                    snapshot ->
                        payloads.read(field, () -> toPlaybackDto(snapshot, request.identity())))
                .ifPresentOrElse(delivery::next, delivery::complete));
  }

  // Each delivery reads the playback session as its caller again (ADR 0042), and only a refusal
  // of the caller ends the operation.
  @DgsSubscription
  public Publisher<DataFetcherResult<PlaybackSessionDto>> playbackSubtitleExtractionFinished(
      @InputArgument String playbackSessionId, DataFetchingEnvironment field) {
    var request = subscriptionRequest(playbackSessionId);
    return noticesFor(request)
        .handle(
            (finished, delivery) ->
                playbackSessions
                    .access(request)
                    .filter(snapshot -> plays(snapshot, finished.streamSessionId()))
                    .map(
                        snapshot ->
                            payloads.read(field, () -> toPlaybackDto(snapshot, request.identity())))
                    .ifPresent(delivery::next));
  }

  private PlaybackSessionRequest subscriptionRequest(String playbackSessionId) {
    var identity = authorizationService.currentIdentity();
    playbackSessions.requirePlaybackAuthority(identity);
    return PlaybackSessionRequest.builder()
        .playbackSessionId(parseUuid(playbackSessionId))
        .identity(identity)
        .build();
  }

  // Only the playback session's own caller registers for its notices. Any other operation is
  // open and registered under no key, so no notice can end it and tell its caller that the
  // playback session exists.
  private Flux<PlaybackSubtitleExtractionFinishedEvent> noticesFor(PlaybackSessionRequest request) {
    if (playbackSessions.access(request).isEmpty()) {
      return finishedSubtitleExtractions.registerWithoutKey();
    }

    return finishedSubtitleExtractions.register(request.playbackSessionId());
  }

  private static boolean plays(PlaybackSessionSnapshot snapshot, UUID streamSessionId) {
    return snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getSessionId().equals(streamSessionId);
  }

  private PlaybackSessionRequest playbackRequest(UUID id) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(id)
        .identity(authorizationService.currentIdentity())
        .build();
  }

  private CreateStreamSessionError.InvalidIdError invalidPlaybackId(String field) {
    return new CreateStreamSessionError.InvalidIdError(
        "Enter a valid session ID.", InputPath.of(field));
  }

  private PlaybackSessionError.PlaybackSessionClosedError closedError() {
    return new PlaybackSessionError.PlaybackSessionClosedError("This playback session has ended.");
  }

  private PlaybackSessionDto toPlaybackDto(PlaybackSessionSnapshot snapshot) {
    return toPlaybackDto(snapshot, authorizationService.currentIdentity());
  }

  // A subscription delivery runs outside its caller's request, so it passes the caller.
  private PlaybackSessionDto toPlaybackDto(
      PlaybackSessionSnapshot snapshot, AuthenticatedIdentity caller) {
    var attempt =
        switch (snapshot.currentFormatAttempt()) {
          case PlaybackFormatAttempt.Pending(var streamId) ->
              new PlaybackFormatAttemptDto.PendingPlaybackFormatAttempt(streamId.toString());
          case PlaybackFormatAttempt.Ready(var session) ->
              new PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt(
                  toDto(session, streamUrlsOf(session, snapshot.playbackSessionId(), caller)));
          case PlaybackFormatAttempt.Failed(var streamId, var reason) ->
              new PlaybackFormatAttemptDto.FailedPlaybackFormatAttempt(
                  streamId.toString(), playbackFailure(reason));
        };
    return PlaybackSessionDto.builder()
        .id(snapshot.playbackSessionId().toString())
        .formatAttemptCount(snapshot.formatAttemptCount())
        .maximumFormatAttempts(snapshot.maximumFormatAttempts())
        .requestedChoice(snapshot.requestedChoice().name())
        .playbackChoice(snapshot.playbackChoice().name())
        .formatChange(snapshot.formatChange().map(Enum::name).orElse(null))
        .offeredChoices(snapshot.offeredChoices().stream().map(Enum::name).toList())
        .imageSubtitleTracks(
            snapshot.imageSubtitleTracks().stream()
                .map(StreamingResolver::toImageSubtitleTrackDto)
                .toList())
        .chosenAudioTrackPosition(snapshot.chosenAudioTrackPosition())
        .currentFormatAttempt(attempt)
        .decisions(snapshot.decisions().stream().map(PlaybackDecisionDto::from).toList())
        .trackSwitchFailure(
            snapshot
                .trackSwitchFailure()
                .map(track -> new TrackSwitchFailureDto(track.name(), messageOfTrack(track)))
                .orElse(null))
        .build();
  }

  private static String messageOfTrack(SwitchedTrack track) {
    return switch (track) {
      case AUDIO -> AUDIO_TRACK_SWITCH_FAILED;
      case SUBTITLE -> SUBTITLE_TRACK_SWITCH_FAILED;
    };
  }

  private static PlaybackSessionDto.ImageSubtitleTrack toImageSubtitleTrackDto(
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

  private MutationError playbackFailure(PlaybackSessionFailure failure) {
    return switch (failure) {
      case PlaybackSessionFailure.OutputMismatch() ->
          new PlaybackSessionError.PlaybackOutputMismatchError(
              "This video can't play in this format. Set Quality to Auto and try again. If Quality is already Auto, ask your server admin to check the file.");
      case PlaybackSessionFailure.InvalidSpecification() ->
          new PlaybackSessionError.PlaybackInvalidSpecificationError(
              "This video can't be played right now. Ask your server admin to check the server logs.");
      case PlaybackSessionFailure.FirstSegmentOpenedLate() ->
          new PlaybackSessionError.PlaybackInvalidSpecificationError(
              "This video can't be played from this point. Try another point, or ask your server admin to check the server logs.");
      case PlaybackSessionFailure.DolbyVisionConversionFailed() ->
          new PlaybackSessionError.PlaybackOutputMismatchError(
              "This video's Dolby Vision can't be converted for this device. Set Quality to Auto and try again. If Quality is already Auto, ask your server admin to check the file.");
      case PlaybackSessionFailure.FixedFormatFailed(var reason) ->
          new PlaybackSessionError.PlaybackFormatRejectedError(
              "This device can't play the quality you chose. Set Quality to Auto and try again.",
              reason);
      case PlaybackSessionFailure.AttemptsExhausted() ->
          new PlaybackSessionError.PlaybackFormatAttemptsExhaustedError(
              "This video didn't start on this device. Try again later, or try another device.");
      case PlaybackSessionFailure.CreationRejected(var rejection) -> createSessionError(rejection);
      case PlaybackSessionFailure.StartupFailed() ->
          new PlaybackSessionError.PlaybackStartupFailedError(
              "The server couldn't start this video. Try again in a few minutes.");
    };
  }

  @DgsMutation
  public boolean reportStreamSessionTimeline(
      @InputArgument String sessionId,
      @InputArgument int positionSeconds,
      @InputArgument PlaybackState state) {
    sessionProgressService.reportStreamSessionTimeline(
        selectedProfileIdentity(), parseUuid(sessionId), positionSeconds, state);

    return true;
  }

  @DgsMutation
  public MarkWatchedPayload markWatched(@InputArgument MarkWatchedInput input) {
    var identity = selectedProfileIdentity();
    return MutationPayloads.withUuid(
        input.itemId(),
        itemId ->
            MutationPayloads.payload(
                watchStatusService.markWatched(identity, itemId),
                this::markWatchedError,
                MarkWatchedPayload::new),
        () ->
            MutationPayloads.inputError(
                new MarkWatchedError.InvalidIdError(INVALID_ITEM_ID, InputPath.of(ITEM_ID)),
                MarkWatchedPayload::new));
  }

  private MarkWatchedError markWatchedError(MarkWatchedRejection rejection) {
    return switch (rejection) {
      case MarkWatchedRejection.ItemNotFound _ ->
          new MarkWatchedError.ItemNotFoundError(ITEM_NOT_FOUND, InputPath.of(ITEM_ID));
    };
  }

  @DgsMutation
  public MarkUnwatchedPayload markUnwatched(@InputArgument MarkUnwatchedInput input) {
    var identity = selectedProfileIdentity();
    return MutationPayloads.withUuid(
        input.itemId(),
        itemId ->
            MutationPayloads.payload(
                watchStatusService.markUnwatched(identity, itemId),
                this::markUnwatchedError,
                MarkUnwatchedPayload::new),
        () ->
            MutationPayloads.inputError(
                new MarkUnwatchedError.InvalidIdError(INVALID_ITEM_ID, InputPath.of(ITEM_ID)),
                MarkUnwatchedPayload::new));
  }

  private MarkUnwatchedError markUnwatchedError(MarkUnwatchedRejection rejection) {
    return switch (rejection) {
      case MarkUnwatchedRejection.ItemNotFound _ ->
          new MarkUnwatchedError.ItemNotFoundError(ITEM_NOT_FOUND, InputPath.of(ITEM_ID));
    };
  }

  private AuthenticatedIdentity selectedProfileIdentity() {
    var identity = authorizationService.currentIdentity();
    authorizationService.requireProfile(identity);
    return identity;
  }

  @DgsTypeResolver(name = "WatchStateItem")
  public String resolveWatchStateItem(Object item) {
    return switch (item) {
      case Movie _ -> "Movie";
      case Episode _ -> "Episode";
      case Season _ -> "Season";
      case Series _ -> "Series";
      default ->
          throw new IllegalArgumentException(
              "Unknown watch state item type: " + item.getClass().getSimpleName());
    };
  }

  private StreamingOptions mapOptions(StreamingOptionsInput input) {
    return Optional.ofNullable(input).map(this::buildOptionsFromInput).orElse(defaultOptions());
  }

  private StreamingOptions defaultOptions() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).build();
  }

  private StreamingOptions buildOptionsFromInput(StreamingOptionsInput input) {
    var quality =
        Optional.ofNullable(input.quality()).map(VideoQuality::valueOf).orElse(VideoQuality.AUTO);

    return StreamingOptions.builder()
        .quality(quality)
        .maxWidth(input.maxWidth())
        .maxHeight(input.maxHeight())
        .maxBitrate(input.maxBitrate())
        .audioLanguage(input.audioLanguage())
        .subtitleLanguage(input.subtitleLanguage())
        .dynamicRange(
            Optional.ofNullable(input.dynamicRange()).map(DynamicRangeChoice::valueOf).orElse(null))
        .build();
  }

  private StreamSessionDto toDto(StreamSession session, StreamUrls urls) {
    return switch (session.getDelivery()) {
      case HLS ->
          StreamSessionDto.HlsStreamSession.builder()
              .id(session.getSessionId().toString())
              .streamUrl(urls.of("multivariant.m3u8"))
              .subtitleTracks(subtitleTracks(session, urls))
              .pgsTracks(pgsTracks(session, urls))
              .replacementAudioTracks(replacementAudioTracks(session))
              .session(session)
              .fonts(fonts(session, urls))
              .transcodeMode(session.getTranscodeDecision().transcodeMode().name())
              .videoRange(session.getVideoRange().name())
              .mediaEndSeconds(
                  session.getNormalEnd().map(end -> end.toMillis() / 1000.0).orElse(null))
              .startPositionSeconds(startPositionSeconds(session))
              .startingSubtitleRendition(
                  session
                      .getStartingSubtitleRendition()
                      .map(StreamingResolver::subtitleRendition)
                      .orElse(null))
              .burnedInSubtitleTrackPosition(nullable(session.getBurnedInSubtitleTrackPosition()))
              .build();
      case DIRECT_PLAY -> directPlayDto(session, urls);
    };
  }

  private StreamSessionDto directPlayDto(StreamSession session, StreamUrls urls) {
    var container = session.getSourceContainer().orElseThrow();
    return StreamSessionDto.DirectPlayStreamSession.builder()
        .id(session.getSessionId().toString())
        .streamUrl(urls.of("source." + container.getExtension()))
        .subtitleTracks(subtitleTracks(session, urls))
        .pgsTracks(pgsTracks(session, urls))
        .session(session)
        .fonts(fonts(session, urls))
        .sourceContainer(container.name())
        .videoRange(session.getVideoRange().name())
        .startPositionSeconds(startPositionSeconds(session))
        .audioTrackPosition(nullable(session.getDirectPlayAudioTrackPosition()))
        .audioTracks(audioTracks(session.getMediaProbe()))
        .build();
  }

  private static StreamSessionDto.SubtitleRendition subtitleRendition(SubtitleRendition rendition) {
    return StreamSessionDto.SubtitleRendition.builder()
        .name(rendition.name().name())
        .language(rendition.languageTag().orElse(null))
        .build();
  }

  private static List<StreamSessionDto.SubtitleTrack> subtitleTracks(
      StreamSession session, StreamUrls urls) {
    return session.getSubtitles().renditions().stream()
        .map(track -> subtitleTrack(track, urls))
        .toList();
  }

  // GraphQL's null names a track without an original document.
  private static StreamSessionDto.SubtitleTrack subtitleTrack(
      SubtitleRendition track, StreamUrls urls) {
    var originalUrl = originalDocumentUrl(urls, track.trackNumber());
    return StreamSessionDto.SubtitleTrack.builder()
        .number(track.trackNumber())
        .position(track.position())
        .name(track.name().name())
        .language(track.languageTag().orElse(null))
        .forced(track.forced())
        .originalDocument(
            track
                .originalDocument()
                .map(format -> new StreamSessionDto.OriginalDocument(format.name(), originalUrl))
                .orElse(null))
        .build();
  }

  private static List<StreamSessionDto.PgsTrack> pgsTracks(StreamSession session, StreamUrls urls) {
    return session.getSubtitles().pgsDocuments().stream()
        .map(
            document ->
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

  private static List<StreamSessionDto.Font> fonts(StreamSession session, StreamUrls urls) {
    return session.getSubtitles().fonts().stream()
        .map(
            font ->
                StreamSessionDto.Font.builder()
                    .fileName(font.fileName().orElse(null))
                    .mediaType(font.mediaType().orElse(null))
                    .url(urls.of("fonts/" + font.streamIndex()))
                    .build())
        .toList();
  }

  // GraphQL's null names a track without a language.
  private static List<StreamSessionDto.ReplacementAudioTrack> replacementAudioTracks(
      StreamSession session) {
    return session.getReplacementAudioTracks().stream()
        .map(
            track ->
                StreamSessionDto.ReplacementAudioTrack.builder()
                    .position(track.position())
                    .name(track.name())
                    .language(track.languageTag().orElse(null))
                    .mediaEndSeconds(track.mediaEnd().toNanos() / NANOSECONDS_PER_SECOND)
                    .build())
        .toList();
  }

  private static Double startPositionSeconds(StreamSession session) {
    return session
        .getStartPosition()
        .map(position -> position.toNanos() / NANOSECONDS_PER_SECOND)
        .orElse(null);
  }

  private static List<StreamSessionDto.AudioTrack> audioTracks(MediaProbe probe) {
    var inStreamOrder = probe.audioStreamsInStreamOrder();
    return IntStream.range(0, inStreamOrder.size())
        .mapToObj(
            position ->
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

  // The issuer refuses to mint for sessions the caller does not own — every DTO carries a playback
  // token, so the ownership check rides along wherever this is called from.
  private StreamUrls streamUrlsOf(
      StreamSession session, UUID playbackSessionId, AuthenticatedIdentity caller) {
    var token = playbackTokenIssuer.issue(caller, session, playbackTokenValidity(session));
    return new StreamUrls(
        session.getSessionId(),
        signedDecisionsService.signedDecisionsOf(session, playbackSessionId),
        token);
  }

  /**
   * The URLs of one stream session's resources, which all carry its signed decisions right after
   * its ID, and one playback token.
   */
  private record StreamUrls(UUID sessionId, String signedDecisions, AccessToken token) {

    String of(String resource) {
      return "/api/stream/%s/%s/%s?t=%s"
          .formatted(sessionId, signedDecisions, resource, token.value());
    }
  }

  // The token lasts through the media end, where the stream session's media ends, and not the
  // duration that the container header states, which can lie far from it or be missing.
  private Duration playbackTokenValidity(StreamSession session) {
    return session.getMediaEnd().plus(serverSettingsService.idleSegmentRetention());
  }

  private UUID parseUuid(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(id);
    }
  }
}
