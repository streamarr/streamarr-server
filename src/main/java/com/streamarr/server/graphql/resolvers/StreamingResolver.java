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
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.graphql.dto.PlaybackFormatAttemptDto;
import com.streamarr.server.graphql.dto.PlaybackSessionDto;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import com.streamarr.server.graphql.dto.StreamingOptionsInput;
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
import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionErrors;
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
import com.streamarr.server.graphql.subscriptions.FinishedSubtitleExtractions;
import com.streamarr.server.graphql.subscriptions.PlaybackSessionChanges;
import com.streamarr.server.graphql.subscriptions.SubscriptionPayloads;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.AudioTrackSwitchRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.SubtitleTrackSwitchRejection;
import com.streamarr.server.services.streaming.playbacksession.SubtitleTrackSwitcher;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackAudioTrackCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackSubtitleTrackCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchedTrack;
import com.streamarr.server.services.watchprogress.MarkUnwatchedRejection;
import com.streamarr.server.services.watchprogress.MarkWatchedRejection;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.streamarr.server.services.watchprogress.WatchStatusService;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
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
  private static final String INVALID_ITEM_ID = "Enter a valid item ID.";
  private static final String ITEM_NOT_FOUND = "This item no longer exists.";
  private static final double NANOSECONDS_PER_SECOND = 1_000_000_000d;
  private static final String REPLACEMENT_SUBTITLE_TRACKS =
      "currentFormatAttempt/streamSession/replacementSubtitleTracks";

  private final PlaybackSessionService playbackSessions;
  private final AuthorizationService authorizationService;
  private final PlaybackSessionDtos playbackSessionDtos;
  private final SessionProgressService sessionProgressService;
  private final WatchStatusService watchStatusService;

  private final FinishedSubtitleExtractions finishedSubtitleExtractions;
  private final PlaybackSessionChanges playbackChanges;

  private final SubscriptionPayloads payloads;
  private final SubtitleTrackSwitcher subtitleTrackSwitcher;

  private PlaybackSessionDto toCreatedSessionDto(PlaybackSessionSnapshot session) {
    try {
      return toPlaybackDto(session);
    } catch (RuntimeException exception) {
      playbackSessions.rollbackUnpublishedStart(
          session.playbackSessionId(), session.currentFormatAttempt().registration());
      throw exception;
    }
  }

  @DgsMutation
  public CreatePlaybackSessionPayload createPlaybackSession(
      @InputArgument CreatePlaybackSessionInput input) {
    authorizationService.requireProfile();
    var playbackSessionId = Ids.canonicalUuid(input.playbackSessionId());
    if (playbackSessionId.isEmpty()) {
      return MutationPayloads.inputError(
          new CreateStreamSessionError.InvalidIdError(
              "Enter the playback session ID as a lowercase UUID.",
              InputPath.of(PLAYBACK_SESSION_ID)),
          CreatePlaybackSessionPayload::new);
    }

    return MutationPayloads.withUuid(
        input.mediaFileId(),
        mediaFileId -> createSession(playbackSessionId.get(), mediaFileId, input),
        () ->
            MutationPayloads.inputError(
                new CreateStreamSessionError.InvalidIdError(
                    "Enter a valid media file ID.", InputPath.of("mediaFileId")),
                CreatePlaybackSessionPayload::new));
  }

  private CreatePlaybackSessionPayload createSession(
      UUID playbackSessionId, UUID mediaFileId, CreatePlaybackSessionInput input) {
    try {
      var outcome =
          playbackSessions.start(
              StartPlaybackSessionCommand.builder()
                  .playbackSessionId(playbackSessionId)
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
      case CreateStreamSessionRejection streamRejection ->
          PlaybackSessionErrors.ofRefusal(streamRejection);
      case CapabilityDeclarationRejection declarationRejection ->
          CapabilityDeclarationErrors.toError(declarationRejection);
      case StartPlaybackSessionRejection.SubtitleTrackNotExtracted() -> subtitleTrackNotExtracted();
      case StartPlaybackSessionRejection.PlaybackSessionIdInUse() ->
          new PlaybackSessionError.PlaybackSessionIdInUseError(
              "Another playback session already uses this ID. Start playback again.",
              InputPath.of(PLAYBACK_SESSION_ID));
    };
  }

  // Rounding down keeps a position a fraction of a nanosecond below zero negative, so the service
  // refuses it.
  private Duration toPosition(double seconds) {
    return Duration.ofNanos((long) Math.floor(seconds * NANOSECONDS_PER_SECOND));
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
        .map(snapshot ->
            new ReportPlaybackFormatFailurePayload(Optional.of(toPlaybackDto(snapshot)), List.of()))
        .orElseGet(() ->
            MutationPayloads.inputError(closedError(), ReportPlaybackFormatFailurePayload::new));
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
          new PlaybackSessionError.PlaybackStartupFailedError(
              PlaybackSessionErrors.trackSwitchFailedMessage(SwitchedTrack.AUDIO));
      case AudioTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.StartPositionOutOfRange()) ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "The audio track can't start at that point. Choose the audio track again.",
              InputPath.of(POSITION_SECONDS));
      // The input of a switch names no media file.
      case AudioTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.MediaFileNotFound(_)),
          AudioTrackSwitchRejection.PlaybackSessionFailed(
              PlaybackSessionFailure.CreationRejected(
                  CreateStreamSessionRejection.MediaFileNotFound(_))) ->
          PlaybackSessionErrors.mediaFileNotFound(InputPath.of(PLAYBACK_SESSION_ID));
      case AudioTrackSwitchRejection.PlaybackSessionFailed(var failure) ->
          PlaybackSessionErrors.ofFailure(failure);
      case AudioTrackSwitchRejection.StreamSessionRefused(var refusal) ->
          PlaybackSessionErrors.ofRefusal(refusal);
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
          new PlaybackSessionError.PlaybackStartupFailedError(
              PlaybackSessionErrors.trackSwitchFailedMessage(SwitchedTrack.SUBTITLE));
      case SubtitleTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.StartPositionOutOfRange()) ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "The subtitle track can't start at that point. Choose the subtitle track again.",
              InputPath.of(POSITION_SECONDS));
      // The input of a switch names no media file.
      case SubtitleTrackSwitchRejection.StreamSessionRefused(
              CreateStreamSessionRejection.MediaFileNotFound(_)),
          SubtitleTrackSwitchRejection.PlaybackSessionFailed(
              PlaybackSessionFailure.CreationRejected(
                  CreateStreamSessionRejection.MediaFileNotFound(_))) ->
          PlaybackSessionErrors.mediaFileNotFound(InputPath.of(PLAYBACK_SESSION_ID));
      case SubtitleTrackSwitchRejection.PlaybackSessionFailed(var failure) ->
          PlaybackSessionErrors.ofFailure(failure);
      case SubtitleTrackSwitchRejection.StreamSessionRefused(var refusal) ->
          PlaybackSessionErrors.ofRefusal(refusal);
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
    if (!playbackSessions.ownsOpenSession(request) || playbackChanges.crossesServerInstances()) {
      return ownersChanges(request, field);
    }

    return playbackChanges
        .heldHere(request.playbackSessionId(), () -> playbackSessions.ownsOpenSession(request))
        .handle((_, delivery) ->
            playbackSessions
                .observe(request)
                .map(snapshot ->
                    payloads.read(field, () -> toPlaybackDto(snapshot, request.identity())))
                .ifPresentOrElse(delivery::next, delivery::complete));
  }

  // Another server instance may hold the playback session, now or after its requests move. The
  // operation starts with the next change, and no local copy ends it. The service checks the caller
  // before any token is minted.
  private Flux<DataFetcherResult<PlaybackSessionDto>> ownersChanges(
      PlaybackSessionRequest request, DataFetchingEnvironment field) {
    return playbackChanges
        .owned(request.playbackSessionId(), request.identity().playbackAuthority())
        .handle(
            (notice, delivery) -> ownersChange(request, notice, field).ifPresent(delivery::next));
  }

  private Optional<DataFetcherResult<PlaybackSessionDto>> ownersChange(
      PlaybackSessionRequest request,
      PlaybackSessionChanges.Notice notice,
      DataFetchingEnvironment field) {
    var caller = request.identity();
    return switch (notice) {
      case PlaybackSessionChanges.Notice.Changed() ->
          playbackSessions
              .observe(request)
              .map(snapshot -> payloads.read(field, () -> toPlaybackDto(snapshot, caller)));
      case PlaybackSessionChanges.Notice.Published(var change) ->
          publishedPlayback(request, change, field);
    };
  }

  private Optional<DataFetcherResult<PlaybackSessionDto>> publishedPlayback(
      PlaybackSessionRequest request, PlaybackSessionChange change, DataFetchingEnvironment field) {
    var caller = request.identity();
    return playbackSessions
        .observePublished(request, change)
        .map(published ->
            payloads.read(
                field,
                () ->
                    playbackSessionDtos.of(
                        published.details(), caller, published::replacementSubtitleTracks)));
  }

  // Each delivery reads the playback session as its caller again (ADR 0042).
  @DgsSubscription
  public Publisher<DataFetcherResult<PlaybackSessionDto>> playbackSubtitleExtractionFinished(
      @InputArgument String playbackSessionId, DataFetchingEnvironment field) {
    var request = subscriptionRequest(playbackSessionId);
    var deliveries = new FinishedExtractionDeliveries(request, field);
    return openNoticesFor(request)
        .handle((notice, delivery) -> deliveries.once(notice).ifPresent(delivery::next));
  }

  // Without NATS, only the playback session's own caller registers for its notices, which counts as
  // an access. Any other operation is open and registered under no key, so no notice can end it and
  // tell its caller that the playback session exists.
  private Flux<FinishedSubtitleExtractions.Notice> openNoticesFor(PlaybackSessionRequest request) {
    if (!finishedSubtitleExtractions.crossesServerInstances()
        && playbackSessions.access(request).isEmpty()) {
      return finishedSubtitleExtractions.unowned();
    }

    return finishedSubtitleExtractions.owned(
        request.playbackSessionId(), request.identity().playbackAuthority());
  }

  private PlaybackSessionRequest subscriptionRequest(String playbackSessionId) {
    var identity = authorizationService.currentIdentity();
    playbackSessions.requirePlaybackAuthority(identity);
    return PlaybackSessionRequest.builder()
        .playbackSessionId(parseUuid(playbackSessionId))
        .identity(identity)
        .build();
  }

  // One operation's deliveries of finished extractions, each read as its caller.
  @RequiredArgsConstructor
  private final class FinishedExtractionDeliveries {

    private final PlaybackSessionRequest request;
    private final DataFetchingEnvironment field;
    private final Set<UUID> delivered = new HashSet<>();

    // A stream session can be told again: when it starts again, by another server instance after a
    // move (ADR 0119), or here once its publication failed. It counts once a delivery reads without
    // errors.
    private Optional<DataFetcherResult<PlaybackSessionDto>> once(
        FinishedSubtitleExtractions.Notice notice) {
      var told = notice.streamSessionId();
      if (delivered.contains(told)) {
        return Optional.empty();
      }

      var tracks = new TracksOfOneDelivery();
      var read = read(notice, tracks::replacing);
      read.filter(result -> !result.hasErrors() && tracksReadWhenSelected(result.getData(), tracks))
          .ifPresent(_ -> delivered.add(told));
      return read;
    }

    private Optional<DataFetcherResult<PlaybackSessionDto>> read(
        FinishedSubtitleExtractions.Notice notice,
        UnaryOperator<Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>>> tracks) {
      var caller = request.identity();
      return switch (notice) {
        case FinishedSubtitleExtractions.Notice.FinishedHere finished ->
            playbackSessions
                .access(request)
                .filter(finished::playedBy)
                .map(snapshot ->
                    payloads.read(field, () -> playbackSessionDtos.of(snapshot, caller, tracks)));
        case FinishedSubtitleExtractions.Notice.Published(var change) ->
            publishedPlayback(request, change, field);
      };
    }

    // A failed read leaves the stream session to the next notice, so the delivery counts only once
    // the tracks that the query selects for its stream session's type have been read.
    private boolean tracksReadWhenSelected(
        PlaybackSessionDto playback, TracksOfOneDelivery tracks) {
      if (playback.currentFormatAttempt()
              instanceof PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt(var streamSession)
          && selectsTheTracksOf(streamSession)) {
        return tracks.readNow();
      }

      return true;
    }

    // DGS names an object's GraphQL type after its class.
    private boolean selectsTheTracksOf(StreamSessionDto streamSession) {
      var type = streamSession.getClass().getSimpleName();
      return field.getSelectionSet().getFields(REPLACEMENT_SUBTITLE_TRACKS).stream()
          .anyMatch(selected -> selected.getObjectTypeNames().contains(type));
    }
  }

  // The tracks of one delivery. Once read, the field replays that read, failure included.
  private static final class TracksOfOneDelivery
      implements Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> {

    private Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> tracks = List::of;

    private Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacing(
        Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> reader) {
      tracks = reader;
      return this;
    }

    private boolean readNow() {
      try {
        var read = tracks.get();
        tracks = () -> read;
        return true;
      } catch (RuntimeException failure) {
        tracks =
            () -> {
              throw failure;
            };
        return false;
      }
    }

    @Override
    public List<StreamSessionDetails.ReplacementSubtitleTrack> get() {
      return tracks.get();
    }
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
    return playbackSessionDtos.of(snapshot, caller);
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

  private UUID parseUuid(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(id);
    }
  }
}
