package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;

@Slf4j
public class PlaybackSessionService implements AutoCloseable {
  // Original that reaches an encode plays it in Auto (ADR 0052).
  private static final PlayingChoice AUTO_AFTER_AN_AUDIO_TRACK_SWITCH =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.AUDIO_TRACK_SWITCHED));
  private static final PlayingChoice AUTO_AFTER_A_SUBTITLE_TRACK_SWITCH =
      new PlayingChoice(
          VideoQuality.AUTO, Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED));
  private final StreamingService streamingService;
  private final PlaybackAuthorityGate authorityGate;
  private final Executor executor;
  private final Optional<ExecutorService> ownedExecutor;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final Clock clock;
  private final ApplicationEventPublisher eventPublisher;
  private final ConcurrentHashMap<UUID, PlaybackSession> sessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, PlaybackSession> streamOwners = new ConcurrentHashMap<>();
  private final MutexFactory<UUID> mutexes = new MutexFactory<>();
  private final Object registration = new Object();
  private boolean closed;

  @Builder
  public PlaybackSessionService(
      @NonNull StreamingService streamingService,
      @NonNull PlaybackAuthorityGate authorityGate,
      Executor executor,
      int maximumFormatAttempts,
      Clock clock,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
    this.recoveryPolicy = new FormatRecoveryPolicy(maximumFormatAttempts);
    this.streamingService = streamingService;
    this.authorityGate = authorityGate;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    if (executor == null) {
      var owned = Executors.newVirtualThreadPerTaskExecutor();
      this.executor = owned;
      this.ownedExecutor = Optional.of(owned);
      return;
    }

    this.executor = executor;
    this.ownedExecutor = Optional.empty();
  }

  @Builder
  private static class PlaybackSession {
    private final UUID id;
    private final StartPlaybackSessionCommand command;
    private final VideoQuality requestedChoice;
    // Every later format attempt follows the playback choice that plays now (ADR 0052).
    private PlayingChoice choice;
    // The choice that the last format attempt that began plays when it encodes, which the
    // kept-video recovery repeats.
    private PlayingChoice encodeChoice;
    private PlaybackFormatAttempt current;
    // Every format attempt starts at the start position until playback moves from it.
    private Optional<Duration> startPosition;
    @Builder.Default private Optional<Duration> fixedMediaEnd = Optional.empty();
    // Where every source stream ended, once a copy found it. No track plays past it (ADR 0064).
    @Builder.Default private Optional<Duration> sourceEnd = Optional.empty();
    private Instant lastAccessedAt;
    // The audio track that the viewer switched to during direct play, which every later format
    // attempt plays.
    @Builder.Default private OptionalInt audioTrackPosition = OptionalInt.empty();

    // The subtitle choice that the viewer made, which every later format attempt starts on.
    @Builder.Default
    private SubtitleTrackChoice subtitleTrackChoice = new SubtitleTrackChoice.LanguagePreferences();

    // The video operations of the current format attempt, which its replacement keeps.
    @Builder.Default
    private VideoFormatConstraint videoFormatConstraint =
        VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;

    @Builder.Default private Optional<String> softwareEncodeCodecFamily = Optional.empty();
    // The stream session that a track switch starts while the one it replaces stays current.
    @Builder.Default private Optional<PendingReplacement> replacement = Optional.empty();
    @Builder.Default private List<VideoQuality> offeredChoices = List.of();
    @Builder.Default private List<ImageSubtitleTrack> imageSubtitleTracks = List.of();
    // The format attempts that count against the budget. A track switch's format attempt does
    // not (ADR 0043), nor does a software continuation after a hardware encoder failure (ADR 0044),
    // so it differs from startedFormatAttempts, which numbers each decision.
    @Builder.Default private int formatAttemptCount = 1;
    @Builder.Default private int startedFormatAttempts = 1;
    private final Set<String> excludedEncodeCodecFamilies = new HashSet<>();
    private final Set<EncodeFormat> excludedEncodeFormats = new HashSet<>();
    // The streams that copied-streams-without-samples failures named, which every later format
    // attempt's decision treats as ending early (ADR 0094).
    private final Set<Integer> streamsEndingEarly = new HashSet<>();

    private final Set<UUID> streamIds = new HashSet<>();
    // A retired format attempt can still take a timeline report until its stream session ends.
    private final List<StreamSession> readyAttempts = new ArrayList<>();
    private final List<PlaybackDecision> decisions = new ArrayList<>();
    // The reason that the format attempt before the pending one gives it: its failure, or a track
    // switch that its player could not make in direct play.
    @Builder.Default private Optional<DecisionReason> pendingAttemptCause = Optional.empty();
    // Each track switch whose new stream session has not stored its first media segment, by that
    // stream session: the current one, and a replacement that starts beside it (ADR 0106).
    private final Map<UUID, StartingTrackSwitch> startingTrackSwitches = new HashMap<>();
    // The switch that returned to the earlier track, named while its stream session is current.
    @Builder.Default private Optional<ReturnedTrackSwitch> returnedTrackSwitch = Optional.empty();
    // Each switch's stream session that failed and returned, to the stream session its return
    // started, so that a switch whose call still runs answers with its own return's outcome.
    private final Map<UUID, UUID> earlierChoiceStreamIds = new HashMap<>();
  }

  @Builder
  private record FormatAttemptReservation(
      PlaybackSession playback, UUID retiredStreamId, Optional<ReservedFormatAttempt> next) {}

  @Builder
  private record JobFailure(
      @NonNull UUID streamSessionId,
      @NonNull Set<Integer> streamsWithoutSamples,
      @NonNull Function<PlaybackSession, Optional<FormatAttemptReservation>> reserve) {}

  /**
   * The format attempt a reservation starts: its stream session and the video operations it may
   * use. It plays {@code choice}, or {@code choiceWhenEncoding} once it turns out to encode.
   */
  @Builder
  private record ReservedFormatAttempt(
      @NonNull UUID streamId,
      @NonNull VideoFormatConstraint videoFormatConstraint,
      @NonNull PlayingChoice choice,
      @NonNull PlayingChoice choiceWhenEncoding,
      @NonNull Optional<String> softwareEncodeCodecFamily,
      boolean spendsAFormatAttempt) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S9438")
    private static class ReservedFormatAttemptBuilder {
      private Optional<String> softwareEncodeCodecFamily = Optional.empty();
      private boolean spendsAFormatAttempt = true;
    }
  }

  /**
   * Starts a playback session and its first format attempt. A capability declaration that the API
   * boundary refuses starts nothing and returns every reason together, and a named subtitle track
   * that is neither an image track nor extracted ends the first stream session.
   */
  public Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> start(
      @NonNull StartPlaybackSessionCommand command) {
    if (command.identity().profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    authorityGate.requireAllowed(command.identity(), command.identity().playbackAuthority());
    var declarationRejections =
        CapabilityDeclarationRules.rejectionsOf(command.capabilityDeclaration());
    if (!declarationRejections.isEmpty()) {
      return Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(declarationRejections));
    }

    var childId = UUID.randomUUID();
    var playback = register(command, childId);
    try {
      // Only the first format attempt may direct-play: picking Original again starts a new playback
      // session (ADR 0045, ADR 0052).
      var outcome =
          streamingService.createSession(
              childCommand(playback, childId)
                  .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                  .build());
      return switch (outcome) {
        case Outcome.Accepted(var session) when !holdsTheNamedSubtitleTrack(command, session) -> {
          streamingService.destroySession(session.getSessionId());
          discard(playback);
          yield Outcome.rejected(new StartPlaybackSessionRejection.SubtitleTrackNotExtracted());
        }
        case Outcome.Accepted(var session) -> {
          offerWhatTheSourceHolds(playback, session);
          settle(playback, session, playback.encodeChoice);
          yield Outcome.accepted(
              snapshot(playback).orElseThrow(PlaybackSessionClosedException::new));
        }
        case Outcome.Rejected(var rejections) -> {
          discard(playback);
          yield Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(rejections));
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  // As a switch does, a start names an image track, which the stream session burns in or the
  // client's layer draws, or a text track that the stream session serves.
  private static boolean holdsTheNamedSubtitleTrack(
      StartPlaybackSessionCommand command, StreamSession session) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return true;
    }

    var position = command.subtitleTrackPosition().getAsInt();
    return session.getMediaProbe().burnedInSubtitleAt(position).isPresent()
        || session.servesSubtitleTrackAt(position);
  }

  // Every format attempt plays the same source to the same declaration, so the first one fixes the
  // offered choices and the image subtitle tracks.
  private void offerWhatTheSourceHolds(PlaybackSession playback, StreamSession session) {
    var offered =
        QualityTier.offeredChoicesFor(
            session.getMediaProbe(), playback.command.capabilityDeclaration());
    var imageSubtitleTracks = ImageSubtitleTrack.allOf(session.getMediaProbe());
    locked(
        playback,
        () -> {
          playback.offeredChoices = offered;
          playback.imageSubtitleTracks = imageSubtitleTracks;
          return true;
        });
  }

  private PlaybackSession register(StartPlaybackSessionCommand command, UUID childId) {
    synchronized (registration) {
      if (closed) {
        throw new PlaybackSessionClosedException();
      }

      // A missing quality is Auto.
      var requested = Optional.ofNullable(command.options().quality()).orElse(VideoQuality.AUTO);
      var playback =
          PlaybackSession.builder()
              .id(UUID.randomUUID())
              .command(command)
              .requestedChoice(requested)
              .choice(PlayingChoice.requested(requested))
              .encodeChoice(firstEncodeChoice(requested))
              .current(new PlaybackFormatAttempt.Pending(childId))
              .startPosition(command.startPosition())
              .subtitleTrackChoice(startingChoiceOf(command))
              .lastAccessedAt(clock.instant())
              .build();
      playback.streamIds.add(childId);
      sessions.put(playback.id, playback);
      streamOwners.put(childId, playback);
      return playback;
    }
  }

  /**
   * Refuses a caller who may not play, as {@link #start} does. It reads no playback session, so its
   * answer says nothing about one.
   */
  public void requirePlaybackAuthority(@NonNull AuthenticatedIdentity identity) {
    authorityGate.requireAllowed(identity, identity.playbackAuthority());
  }

  public Optional<PlaybackSessionSnapshot> access(@NonNull PlaybackSessionRequest request) {
    return accessibleSession(request.playbackSessionId(), request.identity())
        .flatMap(this::snapshot);
  }

  public Optional<PlaybackSessionSnapshot> reportFormatFailure(
      @NonNull ReportPlaybackFormatFailureCommand command) {
    return accessibleSession(command.playbackSessionId(), command.identity())
        .flatMap(
            playback -> {
              recover(
                  playback,
                  command.streamSessionId(),
                  new PlaybackSessionFailure.FixedFormatFailed(command.reason()));
              return snapshot(playback);
            });
  }

  /**
   * Stores the viewer's audio track and replaces a stream session that cannot play it at the
   * viewer's position, spending no format attempt (ADR 0043): direct play (ADR 0045), HLS without
   * the track as a rendition, or HLS whose forced image track changes with the audio (ADR 0097).
   */
  public Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchAudioTrack(
      @NonNull SwitchPlaybackAudioTrackCommand command) {
    if (command.position().isNegative()) {
      return Outcome.rejected(
          new AudioTrackSwitchRejection.StreamSessionRefused(
              new CreateStreamSessionRejection.StartPositionOutOfRange()));
    }

    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    return switch (locked(playback, () -> reserveAudioTrackSwitch(playback, command))) {
      case Outcome.Accepted(var trackSwitch) ->
          audioTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
      case Outcome.Rejected(var rejections) -> Outcome.rejected(rejections);
    };
  }

  private static Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection>
      audioTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new AudioTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed(),
                      ReplacementFailure.TrackNotServed() ->
                      new AudioTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new AudioTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new AudioTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
  }

  /**
   * Replaces a stream session that does not play the chosen track with one at the viewer's
   * position, spending no format attempt (ADR 0043). One that plays it already plays on, and the
   * choice holds for later format attempts.
   */
  Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      @NonNull SwitchPlaybackSubtitleTrackCommand command) {
    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    var trackSwitch = locked(playback, () -> reserveSubtitleTrackSwitch(playback, command));
    return subtitleTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
  }

  private static Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection>
      subtitleTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed() ->
                      new SubtitleTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.TrackNotServed() ->
                      new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new SubtitleTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
  }

  /** What a track switch does to the playback session, decided under its lock. */
  private sealed interface TrackSwitch {
    record Unchanged() implements TrackSwitch {}

    /** The replacement starts beside the stream session that it replaces, which plays on. */
    record StartsBeside(PendingReplacement pending) implements TrackSwitch {}

    /**
     * The replaced stream session ends, and the replacement starts as the next format attempt. The
     * {@code earlier} choice returns when the replacement does not play the track.
     */
    record StartsAfter(FormatAttemptReservation replacement, ChosenTrack track, TrackChoice earlier)
        implements TrackSwitch {}
  }

  /** The tracks that later format attempts play, as a switch found them. */
  private record TrackChoice(
      OptionalInt audioTrackPosition,
      SubtitleTrackChoice subtitleTrackChoice,
      Optional<Duration> fixedMediaEnd) {

    static TrackChoice of(PlaybackSession playback) {
      return new TrackChoice(
          playback.audioTrackPosition, playback.subtitleTrackChoice, playback.fixedMediaEnd);
    }

    // Puts back only what the switch changed for its own track, and only while the viewer still
    // chooses the switched track.
    void restoreTo(PlaybackSession playback, ChosenTrack track) {
      if (!isStillChosen(playback, track)) {
        return;
      }

      switch (track) {
        case ChosenTrack.Audio _ -> {
          playback.audioTrackPosition = audioTrackPosition;
          playback.fixedMediaEnd = fixedMediaEnd;
        }
        case ChosenTrack.Subtitle _ -> playback.subtitleTrackChoice = subtitleTrackChoice;
      }
    }
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startTrackSwitch(
      PlaybackSession playback, TrackSwitch trackSwitch) {
    return switch (trackSwitch) {
      case TrackSwitch.Unchanged() -> currentSnapshot(playback);
      case TrackSwitch.StartsBeside(var pending) -> startReplacement(playback, pending);
      case TrackSwitch.StartsAfter startsAfter -> startAfterTheEncode(playback, startsAfter);
    };
  }

  // One replacement at a time: a switch that finds another one starting changes nothing.
  private TrackSwitch reserveSubtitleTrackSwitch(
      PlaybackSession playback, SwitchPlaybackSubtitleTrackCommand command) {
    if (playback.replacement.isPresent()
        || !isCurrentAttempt(playback, command.streamSessionId())
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return new TrackSwitch.Unchanged();
    }

    var track = new ChosenTrack.Subtitle(choiceOf(command), command.position());
    if (plays(playback, session, track.choice())) {
      playback.subtitleTrackChoice = track.choice();
      return new TrackSwitch.Unchanged();
    }

    // A copy that ran short after every source stream ended found where the media ends.
    playback.fixedMediaEnd = session.getNormalEnd().or(() -> playback.fixedMediaEnd);
    return reserveTrackSwitch(playback, session, track);
  }

  private static SubtitleTrackChoice choiceOf(SwitchPlaybackSubtitleTrackCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.Off();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  // An encode holds a transcode slot that its replacement, an encode too, needs. A worker with one
  // slot would refuse that replacement every time, so the encode ends before it starts.
  private TrackSwitch reserveTrackSwitch(
      PlaybackSession playback, StreamSession replaced, ChosenTrack track) {
    playback.sourceEnd = endWhereEverySourceStreamEnded(replaced).or(() -> playback.sourceEnd);
    if (!(outputOf(replaced) instanceof FailedFormatAttempt.Encode)) {
      return new TrackSwitch.StartsBeside(reserveReplacement(playback, replaced, track));
    }

    var earlier = TrackChoice.of(playback);
    keepChosenTrack(playback, track);
    var replacement = reserveFormatAttemptAt(playback, replaced.getSessionId(), track.position());
    markStarting(
        playback,
        new StartingTrackSwitch(
            replacement.next().map(ReservedFormatAttempt::streamId).orElseThrow(), track, earlier));
    return new TrackSwitch.StartsAfter(replacement, track, earlier);
  }

  private static SubtitleTrackChoice startingChoiceOf(StartPlaybackSessionCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.LanguagePreferences();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  // The subtitle track a stream session like this one would show for the choice once it plays the
  // audio track at that position, as SessionMediaChooser chooses it. A starting text rendition
  // replaces the forced track.
  private static Optional<StreamInfo> subtitleTrackFor(
      StreamSession session, SubtitleTrackChoice choice, OptionalInt audioTrackPosition) {
    var probe = session.getMediaProbe();
    if (audioTrackPosition.isPresent()) {
      probe = probe.withSessionAudioTrackAt(audioTrackPosition.getAsInt());
    }

    return switch (choice) {
      case SubtitleTrackChoice.AtPosition(var position) -> probe.subtitleTrackAt(position);
      case SubtitleTrackChoice.Off _ ->
          SelectedSubtitle.forcedImageTrack(probe, session.getSubtitleModeAfterOff());
      case SubtitleTrackChoice.LanguagePreferences _
          when session.getStartingSubtitleRendition().isPresent() ->
          Optional.<StreamInfo>empty();
      case SubtitleTrackChoice.LanguagePreferences _ ->
          SelectedSubtitle.forcedImageTrack(probe, session.getSubtitleMode());
    };
  }

  // The client's subtitle layer draws its formats itself, so the server burns in no such track
  // (ADR 0097).
  private static Optional<BurnedInSubtitle> burnedInBy(
      PlaybackSession playback, Optional<StreamInfo> track) {
    return track.flatMap(playback.command.capabilityDeclaration()::burnedInSubtitleOf);
  }

  // The player shows and hides a text rendition itself, so a choice that the stream session
  // already plays changes only the track that later format attempts start on.
  private static boolean plays(
      PlaybackSession playback, StreamSession session, SubtitleTrackChoice choice) {
    return switch (choice) {
      case SubtitleTrackChoice.Off _ ->
          session
              .getBurnedInSubtitle()
              .equals(
                  burnedInBy(
                      playback, subtitleTrackFor(session, choice, playback.audioTrackPosition)));
      case SubtitleTrackChoice.AtPosition(var position) ->
          playsTrackAt(playback, session, position);
      case SubtitleTrackChoice.LanguagePreferences _ -> false;
    };
  }

  // A format attempt that spends none (ADR 0043) and starts at the viewer's position. It keeps
  // what the current one may do to the video.
  private FormatAttemptReservation reserveFormatAttemptAt(
      PlaybackSession playback, UUID endedId, Duration position) {
    startLaterFormatAttemptsAt(playback, position);
    playback.pendingAttemptCause = Optional.empty();
    return reserveNextFormatAttempt(
        playback,
        endedId,
        ReservedFormatAttempt.builder()
            .videoFormatConstraint(playback.videoFormatConstraint)
            .choice(playback.choice)
            .choiceWhenEncoding(playback.encodeChoice)
            .softwareEncodeCodecFamily(playback.softwareEncodeCodecFamily)
            .spendsAFormatAttempt(false));
  }

  // The encode ended to make room, so nothing plays once the replacement fails to start: a stream
  // session on the earlier choice starts in its place, or playback ends with the earlier choice's
  // own stream session failure (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startAfterTheEncode(
      PlaybackSession playback, TrackSwitch.StartsAfter switched) {
    changed(playback);
    var refusal = new AtomicReference<CreateStreamSessionRejection>();
    var replacementId =
        switched.replacement().next().map(ReservedFormatAttempt::streamId).orElseThrow();
    startFormatAttempt(
        switched.replacement(),
        (refusedId, rejection) -> {
          refusal.set(rejection);
          locked(playback, () -> reserveEarlierChoice(playback, refusedId, switched))
              .ifPresent(this::startFormatAttempt);
        },
        failure -> {
          if (!(failure instanceof TranscodeException)) {
            return false;
          }

          var returned = locked(playback, () -> returnToTheEarlierChoice(playback, replacementId));
          if (returned.isEmpty()) {
            return false;
          }

          startFormatAttempt(returned.get());
          return true;
        });
    if (refusal.get() != null) {
      return Outcome.rejected(new ReplacementFailure.StreamSessionRefused(refusal.get()));
    }

    return locked(
        playback,
        () -> {
          if (returnsToTheEarlierChoiceWithoutTheTrack(playback, switched)) {
            return Outcome.rejected(new ReplacementFailure.TrackNotServed());
          }

          return answerOf(playback, replacementId);
        });
  }

  // The answer and the snapshot that it carries come from one critical section, so a return to
  // the earlier choice cannot fall between them (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerOf(
      PlaybackSession playback, UUID replacementId) {
    return locked(
        playback,
        () ->
            returnedSwitchFailure(playback, replacementId)
                .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::rejected)
                .orElseGet(() -> currentSnapshot(playback)));
  }

  private Optional<ReplacementFailure> returnedSwitchFailure(
      PlaybackSession playback, UUID replacementId) {
    return Optional.ofNullable(playback.earlierChoiceStreamIds.get(replacementId))
        .map(earlierId -> failureAfterReturningTo(playback, earlierId));
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private static ReplacementFailure failureAfterReturningTo(
      PlaybackSession playback, UUID earlierId) {
    return switch (playback.current) {
      case PlaybackFormatAttempt.Failed(var failedId, var reason) when failedId.equals(earlierId) ->
          new ReplacementFailure.PlaybackSessionFailed(reason);
      case PlaybackFormatAttempt.Failed _,
          PlaybackFormatAttempt.Ready _,
          PlaybackFormatAttempt.Pending _ ->
          new ReplacementFailure.StreamSessionFailed();
    };
  }

  private Optional<FormatAttemptReservation> reserveEarlierChoice(
      PlaybackSession playback, UUID refusedId, TrackSwitch.StartsAfter switched) {
    if (!pending(playback, refusedId)) {
      return Optional.empty();
    }

    switched.earlier().restoreTo(playback, switched.track());
    return Optional.of(reserveFormatAttemptAt(playback, refusedId, switched.track().position()));
  }

  // A switch's new stream session that failed before storing its first media segment returns
  // playback to the earlier track at the viewer's position, spending no format attempt (ADR 0106).
  private Optional<FormatAttemptReservation> returnToTheEarlierChoice(
      PlaybackSession playback, UUID failedId) {
    var mark = playback.startingTrackSwitches.get(failedId);
    if (mark == null || !isCurrentAttempt(playback, failedId) || endedNormally(playback)) {
      return Optional.empty();
    }

    playback.startingTrackSwitches.remove(failedId);
    mark.earlier().restoreTo(playback, mark.track());
    var returned = reserveFormatAttemptAt(playback, failedId, mark.track().position());
    var earlierId = returned.next().map(ReservedFormatAttempt::streamId).orElseThrow();
    playback.earlierChoiceStreamIds.put(failedId, earlierId);
    playback.returnedTrackSwitch =
        Optional.of(new ReturnedTrackSwitch(earlierId, switchedTrackOf(mark.track())));
    return Optional.of(returned);
  }

  private static SwitchedTrack switchedTrackOf(ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio _ -> SwitchedTrack.AUDIO;
      case ChosenTrack.Subtitle _ -> SwitchedTrack.SUBTITLE;
    };
  }

  // The stored extraction can change after its tracks were listed, so the new stream session may
  // lack the track that the viewer named. The encode has ended, so that stream session plays on,
  // and later format attempts keep the earlier choice unless the viewer chose since.
  private boolean returnsToTheEarlierChoiceWithoutTheTrack(
      PlaybackSession playback, TrackSwitch.StartsAfter switched) {
    var replacementId = switched.replacement().next().map(ReservedFormatAttempt::streamId);
    if (!owns(playback)
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))
        || !replacementId.equals(Optional.of(session.getSessionId()))
        || serves(playback, session, switched.track())) {
      return false;
    }

    switched.earlier().restoreTo(playback, switched.track());
    return true;
  }

  /**
   * The stream session {@code streamId} that the viewer's choice of {@code track} starts to replace
   * {@code replacedId}, which plays {@code replacedOutput}. {@code failure} keeps it from
   * completing, and {@code heldBackRecovery} recovers from a failure of the replaced one meanwhile.
   */
  @Builder(toBuilder = true)
  private record PendingReplacement(
      UUID streamId,
      UUID replacedId,
      FailedFormatAttempt.Output replacedOutput,
      ChosenTrack track,
      VideoFormatConstraint videoFormatConstraint,
      Optional<String> softwareEncodeCodecFamily,
      Optional<ReplacementFailure> failure,
      Optional<Function<PlaybackSession, Optional<FormatAttemptReservation>>> heldBackRecovery) {

    PendingReplacement failedWith(ReplacementFailure reason) {
      return toBuilder().failure(Optional.of(reason)).build();
    }

    PendingReplacement holdingBack(
        Function<PlaybackSession, Optional<FormatAttemptReservation>> recovery) {
      return toBuilder().heldBackRecovery(Optional.of(recovery)).build();
    }
  }

  /** The track that the viewer chose, which a replacement and every later format attempt play. */
  private sealed interface ChosenTrack {
    /** The viewer's position, where the replacement starts. */
    Duration position();

    /**
     * The audio track at {@code trackPosition} among the file's audio tracks, counting from 0. The
     * replacement starts at the viewer's {@code position}.
     */
    record Audio(int trackPosition, Duration position) implements ChosenTrack {}

    /**
     * The subtitle track that {@code choice} names, or none when it is Off. The replacement starts
     * at the viewer's {@code position}.
     */
    record Subtitle(SubtitleTrackChoice choice, Duration position) implements ChosenTrack {}
  }

  // A track switch whose new stream session has not stored its first media segment. The switch
  // returns to the earlier choice when that stream session fails before it does (ADR 0106).
  private record StartingTrackSwitch(UUID streamId, ChosenTrack track, TrackChoice earlier) {}

  // A switch that returned to the earlier track after its new stream session failed (ADR 0106).
  private record ReturnedTrackSwitch(UUID attemptStreamId, SwitchedTrack track) {}

  /** Why a replacement did not complete. Each switch names it in a rejection of its own. */
  private sealed interface ReplacementFailure {
    record PlaybackSessionClosed() implements ReplacementFailure {}

    record StreamSessionFailed() implements ReplacementFailure {}

    record StreamSessionRefused(CreateStreamSessionRejection rejection)
        implements ReplacementFailure {}

    record TrackNotServed() implements ReplacementFailure {}

    record PlaybackSessionFailed(PlaybackSessionFailure failure) implements ReplacementFailure {}
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioTrackSwitch(
      PlaybackSession playback, SwitchPlaybackAudioTrackCommand command) {
    if (playback.replacement.isPresent()
        || !isCurrentAttempt(playback, command.streamSessionId())
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    var trackPosition = command.audioTrackPosition();
    if (trackPosition < 0 || trackPosition >= session.getMediaProbe().audioStreams().size()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackNotInFile());
    }

    var track = new ChosenTrack.Audio(trackPosition, command.position());
    return switch (session.getDelivery()) {
      case DIRECT_PLAY -> reserveDirectPlayAudioSwitch(playback, session, track);
      case HLS -> reserveHlsAudioSwitch(playback, session, track);
    };
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveDirectPlayAudioSwitch(
      PlaybackSession playback, StreamSession session, ChosenTrack.Audio track) {
    if (session.getDirectPlayAudioTrackPosition().equals(OptionalInt.of(track.trackPosition()))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(playback, session, track));
  }

  // A replacement audio track that ends at or before the viewer's position cannot start there. The
  // player plays any other track as a rendition itself, so the stream session plays on unless the
  // forced image track that it burns in changes with the audio's language.
  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveHlsAudioSwitch(
      PlaybackSession playback, StreamSession session, ChosenTrack.Audio track) {
    var replacement =
        session.getReplacementAudioTracks().stream()
            .filter(candidate -> candidate.position() == track.trackPosition())
            .findFirst();
    if (replacement.isPresent() && track.position().compareTo(replacement.get().mediaEnd()) >= 0) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded());
    }

    var chosenAudio = OptionalInt.of(track.trackPosition());
    var burnedIn =
        burnedInBy(playback, subtitleTrackFor(session, playback.subtitleTrackChoice, chosenAudio));
    if (replacement.isEmpty() && session.getBurnedInSubtitle().equals(burnedIn)) {
      keepRenditionAudioTrack(playback, session, chosenAudio);
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(playback, session, track));
  }

  // ADR 0064: later format attempts keep the end of the stream session only for its own audio
  // track. One for another track chooses that track's end.
  private static void keepRenditionAudioTrack(
      PlaybackSession playback, StreamSession playing, OptionalInt chosenAudio) {
    playback.audioTrackPosition = chosenAudio;
    playback.fixedMediaEnd = Optional.empty();
    if (playing.getMediaProbe().sessionAudioTrackPosition().equals(chosenAudio)) {
      playback.fixedMediaEnd = playing.getFixedMediaEnd();
    }
  }

  private static Optional<Duration> endWhereEverySourceStreamEnded(StreamSession session) {
    return session
        .getShortCopy()
        .filter(ShortCopy::everySourceStreamEnded)
        .map(ShortCopy::mediaEnd);
  }

  // The replaced stream session stays the current format attempt until the replacement completes,
  // so the reaper and a closing client act on it as on any other.
  private PendingReplacement reserveReplacement(
      PlaybackSession playback, StreamSession replaced, ChosenTrack track) {
    var pending =
        PendingReplacement.builder()
            .streamId(UUID.randomUUID())
            .replacedId(replaced.getSessionId())
            .replacedOutput(outputOf(replaced))
            .track(track)
            .videoFormatConstraint(playback.videoFormatConstraint.withoutDirectPlay())
            .softwareEncodeCodecFamily(playback.softwareEncodeCodecFamily)
            .failure(Optional.empty())
            .heldBackRecovery(Optional.empty())
            .build();
    playback.replacement = Optional.of(pending);
    playback.streamIds.add(pending.streamId());
    streamOwners.put(pending.streamId(), playback);
    markStarting(
        playback, new StartingTrackSwitch(pending.streamId(), track, TrackChoice.of(playback)));
    return pending;
  }

  // Only the current stream session and a replacement beside it can still start, so the marks of
  // every other stream session go.
  private static void markStarting(PlaybackSession playback, StartingTrackSwitch starting) {
    var live = new HashSet<UUID>();
    live.add(playback.current.streamSessionId());
    playback.replacement.ifPresent(pending -> live.add(pending.streamId()));
    playback.startingTrackSwitches.keySet().retainAll(live);
    playback.startingTrackSwitches.put(starting.streamId(), starting);
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startReplacement(
      PlaybackSession playback, PendingReplacement pending) {
    var outcome =
        abandoningTheReplacementIfItThrows(
            playback, pending, () -> createReplacement(playback, pending));
    return switch (outcome) {
      case Outcome.Accepted(var session) -> completeReplacement(playback, session);
      case Outcome.Rejected(var failures) ->
          afterFailedReplacement(
              playback, abandonReplacement(playback, pending.streamId()), failures.getFirst());
    };
  }

  // A transcode that cannot start fails the replacement alone, so the switch's outcome names it.
  private Outcome<StreamSession, ReplacementFailure> createReplacement(
      PlaybackSession playback, PendingReplacement pending) {
    try {
      return streamingService
          .createSession(replacementCommand(playback, pending).build())
          .fold(
              Outcome::accepted,
              rejections ->
                  Outcome.rejected(
                      new ReplacementFailure.StreamSessionRefused(rejections.getFirst())));
    } catch (TranscodeException failure) {
      log.warn(
          "The stream session of a track switch failed to start for playback session {}",
          playback.id,
          failure);
      return Outcome.rejected(new ReplacementFailure.StreamSessionFailed());
    }
  }

  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder replacementCommand(
      PlaybackSession playback, PendingReplacement pending) {
    var command =
        childCommand(playback, pending.streamId())
            .videoFormatConstraint(pending.videoFormatConstraint())
            .softwareEncodeCodecFamily(pending.softwareEncodeCodecFamily());
    return switch (pending.track()) {
      case ChosenTrack.Audio(var trackPosition, var position) ->
          command
              .audioTrackPosition(OptionalInt.of(trackPosition))
              .startPosition(Optional.of(position))
              .fixedMediaEnd(playback.sourceEnd);
      case ChosenTrack.Subtitle(var choice, var position) ->
          command.subtitleTrackChoice(choice).startPosition(Optional.of(position));
    };
  }

  private <T> T abandoningTheReplacementIfItThrows(
      PlaybackSession playback, PendingReplacement pending, Supplier<T> start) {
    try {
      return start.get();
    } catch (RuntimeException failure) {
      try {
        abandonReplacement(playback, pending.streamId());
      } catch (RuntimeException cleanupFailure) {
        suppress(failure, cleanupFailure);
      }

      throw failure;
    }
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> completeReplacement(
      PlaybackSession playback, StreamSession session) {
    var ended = locked(playback, () -> endReplacement(playback, session));
    if (ended.isEmpty()) {
      streamingService.destroySession(session.getSessionId());
      return currentSnapshot(playback);
    }

    var failure = ended.get().replacement().failure();
    if (failure.isPresent()) {
      destroyThenStartTheRecovery(session.getSessionId(), ended);
      return afterFailedReplacement(playback, ended, failure.get());
    }

    streamingService.destroySession(ended.get().replacement().replacedId());
    changed(playback);
    // The replaced stream session ends after the replacement became current, so the replacement
    // can fail and return to the earlier choice before the switch answers.
    return answerOf(playback, session.getSessionId());
  }

  // Ending the replacement shares one critical section with adopting its stream session, or with
  // reserving the recovery that it held back, so no worker failure or second switch can fall
  // between them.
  private Optional<EndedReplacement> endReplacement(
      PlaybackSession playback, StreamSession session) {
    var taken =
        takeReplacement(playback, session.getSessionId())
            .map(replacement -> failedUnlessItServesItsTrack(playback, replacement, session))
            .map(replacement -> failedIfItRepeatsTheFailedOutput(replacement, session));
    if (taken.isEmpty()) {
      return Optional.empty();
    }

    var replacement = taken.get();
    if (replacement.failure().isPresent()) {
      forgetStream(playback, session.getSessionId());
      return Optional.of(withTheRecoveryItHeldBack(playback, replacement));
    }

    var track = replacement.track();
    keepChosenTrack(playback, track);
    playback.pendingAttemptCause = causeOf(playback, track);
    playback.videoFormatConstraint = constraintAfter(replacement);
    playback.startedFormatAttempts++;
    playback.lastAccessedAt = clock.instant();
    streamOwners.remove(replacement.replacedId(), playback);
    var encodeChoice = choiceWhenEncodingFor(playback, track);
    playback.encodeChoice = encodeChoice;
    adopt(playback, session, encodeChoice);
    return Optional.of(new EndedReplacement(replacement, Optional.empty()));
  }

  // A copy that failed while its replacement started plays in no later format attempt. A
  // replacement never starts beside an encode, and never direct-plays.
  private static VideoFormatConstraint constraintAfter(PendingReplacement completed) {
    if (completed.heldBackRecovery().isEmpty()) {
      return completed.videoFormatConstraint();
    }

    return switch (completed.replacedOutput()) {
      case FailedFormatAttempt.Copy _, FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          VideoFormatConstraint.ENCODE_ONLY;
      case FailedFormatAttempt.DirectPlay _, FailedFormatAttempt.Encode _ ->
          completed.videoFormatConstraint();
    };
  }

  /**
   * A replacement that ended. {@code recovery} is the format attempt that recovers from a failure
   * of the replaced stream session, which a replacement that did not complete held back.
   */
  private record EndedReplacement(
      PendingReplacement replacement, Optional<FormatAttemptReservation> recovery) {}

  private static EndedReplacement withTheRecoveryItHeldBack(
      PlaybackSession playback, PendingReplacement replacement) {
    var recovery = replacement.heldBackRecovery().flatMap(heldBack -> heldBack.apply(playback));
    return new EndedReplacement(replacement, recovery);
  }

  // The stored extraction can change after its tracks were listed, so a replacement may lack the
  // subtitle track that the viewer named. It then fails, and the replaced stream session goes on.
  private static PendingReplacement failedUnlessItServesItsTrack(
      PlaybackSession playback, PendingReplacement ended, StreamSession replacement) {
    if (ended.failure().isPresent() || serves(playback, replacement, ended.track())) {
      return ended;
    }

    return ended.failedWith(new ReplacementFailure.TrackNotServed());
  }

  // A failure of the replaced stream session that the replacement held back fails the replacement
  // too only when it plays the same output: the same delivery, kind of copy, or encode.
  private static PendingReplacement failedIfItRepeatsTheFailedOutput(
      PendingReplacement ended, StreamSession replacement) {
    if (ended.failure().isPresent()
        || ended.heldBackRecovery().isEmpty()
        || !outputOf(replacement).equals(ended.replacedOutput())) {
      return ended;
    }

    return ended.failedWith(new ReplacementFailure.StreamSessionFailed());
  }

  private static boolean serves(
      PlaybackSession playback, StreamSession replacement, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _) ->
          playsTrackAt(playback, replacement, trackPosition);
      case ChosenTrack.Audio _, ChosenTrack.Subtitle _ -> true;
    };
  }

  private static boolean isStillChosen(PlaybackSession playback, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio(var trackPosition, var _) ->
          playback.audioTrackPosition.equals(OptionalInt.of(trackPosition));
      case ChosenTrack.Subtitle(var choice, var _) -> playback.subtitleTrackChoice.equals(choice);
    };
  }

  // An image track plays drawn into the video, or in the client's subtitle layer while the video
  // carries no other track. A text track plays as a rendition of an HLS stream session that draws
  // no other track over it.
  private static boolean playsTrackAt(
      PlaybackSession playback, StreamSession session, int trackPosition) {
    var imageTrack = session.getMediaProbe().burnedInSubtitleAt(trackPosition);
    if (imageTrack.isPresent()) {
      return burnedInBy(playback, session.getMediaProbe().subtitleTrackAt(trackPosition))
          .equals(session.getBurnedInSubtitle());
    }

    return session.getDelivery() != StreamDelivery.DIRECT_PLAY
        && session.getBurnedInSubtitle().isEmpty()
        && session.servesSubtitleTrackAt(trackPosition);
  }

  private static void keepChosenTrack(PlaybackSession playback, ChosenTrack track) {
    switch (track) {
      case ChosenTrack.Audio(var trackPosition, var position) -> {
        playback.audioTrackPosition = OptionalInt.of(trackPosition);
        playback.fixedMediaEnd = playback.sourceEnd;
        startLaterFormatAttemptsAt(playback, position);
      }
      case ChosenTrack.Subtitle(var choice, var position) -> {
        playback.subtitleTrackChoice = choice;
        startLaterFormatAttemptsAt(playback, position);
      }
    }
  }

  // The viewer is at this position, whatever the earlier format attempts reported.
  private static void startLaterFormatAttemptsAt(PlaybackSession playback, Duration position) {
    playback.startPosition = Optional.of(position);
    playback.readyAttempts.clear();
  }

  // Why the replaced stream session could not play the track itself, which only direct play
  // names. Direct play draws no text track; an encode names an image track's reason itself.
  private static Optional<DecisionReason> causeOf(PlaybackSession playback, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio _ ->
          Optional.of(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE)
              .filter(_ -> playsTheSourceDirectly(playback));
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _)
          when playsTheSourceDirectly(playback) && isTextTrackAt(playback, trackPosition) ->
          Optional.of(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
      case ChosenTrack.Subtitle _ -> Optional.empty();
    };
  }

  private static boolean isTextTrackAt(PlaybackSession playback, int trackPosition) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getMediaProbe().burnedInSubtitleAt(trackPosition).isEmpty();
  }

  private static boolean playsTheSourceDirectly(PlaybackSession playback) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getDelivery() == StreamDelivery.DIRECT_PLAY;
  }

  // Original that reaches an encode plays it in Auto (ADR 0052). Auto and a quality tier play an
  // encode as they are, so a track switch keeps them.
  private static PlayingChoice choiceWhenEncodingFor(PlaybackSession playback, ChosenTrack track) {
    if (playback.choice.playbackChoice() != VideoQuality.ORIGINAL) {
      return playback.choice;
    }

    return switch (track) {
      case ChosenTrack.Audio _ -> AUTO_AFTER_AN_AUDIO_TRACK_SWITCH;
      case ChosenTrack.Subtitle _ -> AUTO_AFTER_A_SUBTITLE_TRACK_SWITCH;
    };
  }

  // The replacement ends here unless the playback session was discarded meanwhile. When the
  // replaced stream session failed during the replacement, every recovery from now on plays the
  // chosen track.
  private Optional<PendingReplacement> takeReplacement(PlaybackSession playback, UUID streamId) {
    var pending = playback.replacement.filter(current -> current.streamId().equals(streamId));
    if (!owns(playback) || pending.isEmpty()) {
      return Optional.empty();
    }

    playback.replacement = Optional.empty();
    if (pending.get().heldBackRecovery().isPresent()) {
      keepChosenTrack(playback, pending.get().track());
    }

    return pending;
  }

  // The recovery that the replacement held back is reserved as the replacement is taken. Another
  // switch that arrives while its stream session is destroyed then finds a format attempt that
  // starts, and changes nothing.
  private Optional<EndedReplacement> abandonReplacement(PlaybackSession playback, UUID streamId) {
    var ended =
        locked(
            playback,
            () -> {
              forgetStream(playback, streamId);
              return takeReplacement(playback, streamId)
                  .map(replacement -> withTheRecoveryItHeldBack(playback, replacement));
            });
    destroyThenStartTheRecovery(streamId, ended);
    return ended;
  }

  // The replacement's stream session can hold the transcode slot that the recovery needs, so it
  // goes first. The recovery is reserved already, so it starts even when that cleanup throws.
  private void destroyThenStartTheRecovery(UUID streamId, Optional<EndedReplacement> ended) {
    try {
      streamingService.destroySession(streamId);
    } finally {
      ended.flatMap(EndedReplacement::recovery).ifPresent(this::scheduleAfterChange);
    }
  }

  // A replacement that does not complete leaves the replaced stream session current. A failure of
  // that stream session that the replacement held back recovers as it would have, with the chosen
  // track, and the caller reads that recovery in place of the replacement's failure.
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> afterFailedReplacement(
      PlaybackSession playback, Optional<EndedReplacement> ended, ReplacementFailure failure) {
    if (ended.flatMap(taken -> taken.replacement().heldBackRecovery()).isEmpty()) {
      return Outcome.rejected(failure);
    }

    return currentSnapshot(playback);
  }

  private Optional<FormatAttemptReservation> reserveOrHoldBack(
      PlaybackSession playback,
      UUID failedId,
      Function<PlaybackSession, Optional<FormatAttemptReservation>> recovery) {
    if (deferToReplacement(playback, failedId, recovery)) {
      return Optional.empty();
    }

    return recovery.apply(playback);
  }

  private void forgetStream(PlaybackSession playback, UUID streamId) {
    playback.streamIds.remove(streamId);
    streamOwners.remove(streamId, playback);
  }

  // A worker failure of the stream session that a replacement starts fails only the replacement,
  // because the replaced stream session still plays.
  private boolean failPendingReplacement(PlaybackSession playback, UUID failedId) {
    var pending = playback.replacement.filter(current -> current.streamId().equals(failedId));
    if (pending.isEmpty()) {
      return false;
    }

    var failure = new ReplacementFailure.StreamSessionFailed();
    playback.replacement = Optional.of(pending.get().failedWith(failure));
    return true;
  }

  // A format failure of the replaced stream session during a replacement waits for it, because
  // the replacement's stream session already starts and may leave the failed output.
  private boolean deferToReplacement(
      PlaybackSession playback,
      UUID failedId,
      Function<PlaybackSession, Optional<FormatAttemptReservation>> recovery) {
    var pending = playback.replacement;
    if (pending.isEmpty() || !isCurrentAttempt(playback, failedId)) {
      return false;
    }

    playback.replacement = Optional.of(pending.get().holdingBack(recovery));
    return true;
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> currentSnapshot(
      PlaybackSession playback) {
    return snapshot(playback)
        .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::accepted)
        .orElseGet(() -> Outcome.rejected(new ReplacementFailure.PlaybackSessionClosed()));
  }

  public void close(@NonNull PlaybackSessionRequest request) {
    accessibleSession(request.playbackSessionId(), request.identity()).ifPresent(this::discard);
  }

  private Optional<PlaybackSession> accessibleSession(
      UUID playbackSessionId, AuthenticatedIdentity identity) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return Optional.empty();
    }

    if (identity.profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    var owner = playback.command.identity().playbackAuthority();
    if (!identity.playbackAuthority().equals(owner)) {
      return Optional.empty();
    }

    authorityGate.requireAllowed(identity, owner);
    return Optional.of(playback);
  }

  /** Rolls back an unpublished start, including any format attempt already reserved. */
  public void abandonStart(@NonNull UUID playbackSessionId) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return;
    }

    discard(playback);
  }

  @Override
  public void close() {
    try {
      closeAll();
    } finally {
      ownedExecutor.ifPresent(ExecutorService::close);
    }
  }

  public void closeOwningStream(@NonNull UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback == null) {
      return;
    }

    destroyChildren(
        removeIf(playback, current -> current.current.streamSessionId().equals(streamSessionId)));
  }

  public void closeMediaFiles(@NonNull Set<UUID> mediaFileIds) {
    discardMatching(playback -> mediaFileIds.contains(playback.command.mediaFileId()));
  }

  public void reapExpired(@NonNull Instant now, @NonNull Duration retention) {
    discardMatching(playback -> lastActivity(playback).plus(retention).isBefore(now));
  }

  public void closeAll() {
    synchronized (registration) {
      closed = true;
    }

    discardMatching(_ -> true);
  }

  private Instant lastActivity(PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getLastAccessedAt().isAfter(playback.lastAccessedAt)) {
      return session.getLastAccessedAt();
    }

    return playback.lastAccessedAt;
  }

  @EventListener
  public void onVideoCopyOutputMismatch(@NonNull VideoCopyOutputMismatchEvent event) {
    recoverFromFailedCopy(event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch());
  }

  /** A copy that ran short while a source stream still has media fails as a copy does. */
  @EventListener
  public void onCopiedVariantRanShort(@NonNull CopiedVariantRanShortEvent event) {
    recoverFromFailedCopy(event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch());
  }

  /**
   * A copied stream without samples fails every replacement attempt the same way, so the named
   * streams end early in the next format attempt's decision (ADR 0094).
   */
  @EventListener
  public void onCopiedStreamsWithoutSamples(@NonNull CopiedStreamsWithoutSamplesEvent event) {
    handleJobFailure(
        event.streamSessionId(),
        event.streamIndexes(),
        playback -> reserveAfterCopiedStreamsWithoutSamples(playback, event));
  }

  private Optional<FormatAttemptReservation> reserveAfterCopiedStreamsWithoutSamples(
      PlaybackSession playback, CopiedStreamsWithoutSamplesEvent event) {
    if (!isCurrentAttempt(playback, event.streamSessionId()) || endedNormally(playback)) {
      return Optional.empty();
    }

    if (event.namesCopiedVideoOrMultiplexedTrack()) {
      return reserveAfterFailedFormatAttempt(
          playback,
          event.streamSessionId(),
          new FailedFormatAttempt(
              new PlaybackSessionFailure.OutputMismatch(), new FailedFormatAttempt.Copy()));
    }

    var exhausted = recoveryPolicy.exhaustedBy(playback.formatAttemptCount);
    if (exhausted.isPresent()) {
      return Optional.of(failPlayback(playback, event.streamSessionId(), exhausted.get()));
    }

    playback.pendingAttemptCause = Optional.of(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
    return Optional.of(
        reserveNextFormatAttempt(
            playback,
            event.streamSessionId(),
            ReservedFormatAttempt.builder()
                .videoFormatConstraint(playback.videoFormatConstraint.withoutDirectPlay())
                .choice(playback.choice)
                .choiceWhenEncoding(playback.encodeChoice)
                .softwareEncodeCodecFamily(playback.softwareEncodeCodecFamily)));
  }

  /**
   * A Dolby Vision copy whose conversion the worker cannot finish falls back to the copy with Dolby
   * Vision stripped, as one that the client rejects does (streamarr/streamarr-server#651, ADR
   * 0052).
   */
  @EventListener
  public void onDolbyVisionConversionFailed(@NonNull DolbyVisionConversionFailedEvent event) {
    recoverFromFailedCopy(
        event.streamSessionId(), new PlaybackSessionFailure.DolbyVisionConversionFailed());
  }

  // Every playback choice falls back from a failed copy to another format attempt, so the failure
  // that this names ends playback only when none follows.
  private void recoverFromFailedCopy(UUID failedId, PlaybackSessionFailure reason) {
    handleJobFailure(
        failedId,
        playback ->
            returnToTheEarlierChoice(playback, failedId)
                .or(() -> reserveFormatAttempt(playback, failedId, reason)));
  }

  /**
   * Fails the playback session without another format attempt, which would fail the same way. A
   * segment over the cap on the segment list starts a new format attempt instead, as a failed copy
   * does, because that attempt's stream session encodes on the plain grid (ADR 0037).
   */
  @EventListener
  public void onTerminalTranscodeFailure(@NonNull TerminalTranscodeFailureEvent event) {
    var failedId = event.streamSessionId();
    switch (event.failure()) {
      case OUTPUT_MISMATCH ->
          failWithoutFormatAttempt(failedId, new PlaybackSessionFailure.OutputMismatch());
      case INVALID_SPECIFICATION ->
          failWithoutFormatAttempt(failedId, new PlaybackSessionFailure.InvalidSpecification());
      case DOLBY_VISION_CONVERSION_FAILED ->
          failWithoutFormatAttempt(
              failedId, new PlaybackSessionFailure.DolbyVisionConversionFailed());
      case SEGMENT_CAP_EXCEEDED, COPIED_STREAMS_WITHOUT_SAMPLES ->
          recoverFromFailedCopy(failedId, new PlaybackSessionFailure.OutputMismatch());
      case FIRST_SEGMENT_OPENED_LATE ->
          failWithoutFormatAttempt(failedId, new PlaybackSessionFailure.FirstSegmentOpenedLate());
    }
  }

  private void failWithoutFormatAttempt(UUID failedId, PlaybackSessionFailure reason) {
    handleJobFailure(
        failedId,
        playback ->
            returnToTheEarlierChoice(playback, failedId)
                .or(() -> reserveFailure(playback, failedId, reason)));
  }

  private void handleJobFailure(
      UUID failedId, Function<PlaybackSession, Optional<FormatAttemptReservation>> reserve) {
    handleJobFailure(failedId, Set.of(), reserve);
  }

  private void handleJobFailure(
      UUID failedId,
      Set<Integer> streamsWithoutSamples,
      Function<PlaybackSession, Optional<FormatAttemptReservation>> reserve) {
    var playback = streamOwners.get(failedId);
    if (playback == null) {
      return;
    }

    try {
      if (allowsRecovery(playback)) {
        retainCurrentMediaEnd(playback, failedId);
        var jobFailure =
            JobFailure.builder()
                .streamSessionId(failedId)
                .streamsWithoutSamples(streamsWithoutSamples)
                .reserve(reserve)
                .build();
        locked(playback, () -> reserveAfterJobFailure(playback, jobFailure))
            .ifPresent(this::scheduleAfterChange);
      }
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      log.warn("Playback recovery failed for session {}", playback.id, failure);
    }
  }

  private Optional<FormatAttemptReservation> reserveAfterJobFailure(
      PlaybackSession playback, JobFailure jobFailure) {
    if (endedNormally(jobFailure.streamSessionId())) {
      return Optional.empty();
    }

    nameStreamsEndingEarly(playback, jobFailure);
    if (failPendingReplacement(playback, jobFailure.streamSessionId())) {
      return Optional.empty();
    }

    return reserveOrHoldBack(playback, jobFailure.streamSessionId(), jobFailure.reserve());
  }

  // A copied stream without samples ends early in every later format attempt, including when the
  // failure only fails the stream session a pending replacement starts (ADR 0094).
  private void nameStreamsEndingEarly(PlaybackSession playback, JobFailure jobFailure) {
    if (jobFailure.streamsWithoutSamples().isEmpty()) {
      return;
    }

    if (failedCurrentAttempt(playback, jobFailure.streamSessionId())
        || failsReplacementStarting(playback, jobFailure.streamSessionId())) {
      playback.streamsEndingEarly.addAll(jobFailure.streamsWithoutSamples());
    }
  }

  private boolean failedCurrentAttempt(PlaybackSession playback, UUID failedId) {
    return isCurrentAttempt(playback, failedId) && !endedNormally(playback);
  }

  private boolean failsReplacementStarting(PlaybackSession playback, UUID failedId) {
    return owns(playback)
        && playback
            .replacement
            .filter(current -> current.streamId().equals(failedId) && current.failure().isEmpty())
            .isPresent();
  }

  private void recover(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure fixedFailure) {
    var reservation = locked(playback, () -> reserveRecovery(playback, failedId, fixedFailure));
    reservation.ifPresent(this::scheduleAfterChange);
  }

  private Optional<FormatAttemptReservation> reserveRecovery(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure fixedFailure) {
    // The worker retries a job that FFmpeg fails, so a switch's stream session that never started
    // can reach the playback session first as the client's report (ADR 0052).
    return reserveOrHoldBack(
        playback,
        failedId,
        failed ->
            returnToTheEarlierChoice(failed, failedId)
                .or(() -> reserveFormatAttempt(failed, failedId, fixedFailure)));
  }

  private Optional<FormatAttemptReservation> reserveFailure(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure reason) {
    if (!isCurrentAttempt(playback, failedId) || endedNormally(playback)) {
      return Optional.empty();
    }

    return Optional.of(failPlayback(playback, failedId, reason));
  }

  private Optional<FormatAttemptReservation> reserveFormatAttempt(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure fixedFailure) {
    if (!isCurrentAttempt(playback, failedId)
        || endedNormally(playback)
        || (fixedFailure instanceof PlaybackSessionFailure.FixedFormatFailed
            && playback.current instanceof PlaybackFormatAttempt.Pending)) {
      return Optional.empty();
    }

    return reserveAfterFailedFormatAttempt(
        playback, failedId, failedAttempt(playback, fixedFailure));
  }

  private Optional<FormatAttemptReservation> reserveAfterFailedFormatAttempt(
      PlaybackSession playback, UUID failedId, FailedFormatAttempt failed) {
    if (failed.output() instanceof FailedFormatAttempt.Encode(var codecFamily, var format)) {
      excludeFailedEncode(playback, codecFamily, format);
    }

    return switch (recoveryPolicy.after(playback.choice, failed, playback.formatAttemptCount)) {
      case NextFormatAttempt.Fail(var reason) ->
          Optional.of(failPlayback(playback, failedId, reason));
      case NextFormatAttempt.Encode(var choice) -> {
        playback.pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                ReservedFormatAttempt.builder()
                    .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                    .choice(choice)
                    .choiceWhenEncoding(choice)));
      }
      case NextFormatAttempt.CopyOrEncode(var whenCopying, var whenEncoding) -> {
        playback.pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                ReservedFormatAttempt.builder()
                    .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                    .choice(whenCopying)
                    .choiceWhenEncoding(whenEncoding)));
      }
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode(
              var whenCopying,
              var whenEncoding) -> {
        playback.pendingAttemptCause = Optional.of(DecisionReason.DOLBY_VISION_COPY_FAILED);
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                ReservedFormatAttempt.builder()
                    .videoFormatConstraint(
                        VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
                    .choice(whenCopying)
                    .choiceWhenEncoding(whenEncoding)));
      }
    };
  }

  /**
   * Continues the requested variant's encode on the software encoder of the same codec family in a
   * new format attempt, which the client reopens at the same position (ADR 0044). It spends no
   * format attempt, and no worker with room for it ends the playback session.
   */
  @EventListener
  public void onRequestedVariantHardwareEncoderFailed(
      @NonNull RequestedVariantHardwareEncoderFailedEvent event) {
    var failedId = event.streamSessionId();
    handleJobFailure(failedId, playback -> reserveSoftwareContinuation(playback, failedId));
  }

  private Optional<FormatAttemptReservation> reserveSoftwareContinuation(
      PlaybackSession playback, UUID failedId) {
    if (!isCurrentAttempt(playback, failedId)
        || endedNormally(playback)
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))
        || !(outputOf(session) instanceof FailedFormatAttempt.Encode(var codecFamily, var _))) {
      return Optional.empty();
    }

    playback.pendingAttemptCause = Optional.of(DecisionReason.HARDWARE_ENCODER_FAILED);
    return Optional.of(
        reserveNextFormatAttempt(
            playback,
            failedId,
            ReservedFormatAttempt.builder()
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .choice(playback.choice)
                .choiceWhenEncoding(playback.choice)
                .softwareEncodeCodecFamily(Optional.of(codecFamily))
                .spendsAFormatAttempt(false)));
  }

  // A failed HDR or 10-bit encode keeps its format out of every later format attempt, in every
  // codec family, so Auto gives HDR up for SDR (#397) and can still try the codec family in 8-bit
  // SDR. A failed 8-bit SDR encode keeps its codec family out.
  private static void excludeFailedEncode(
      PlaybackSession playback, String codecFamily, EncodeFormat format) {
    if (format.equals(EncodeFormat.SDR_8_BIT)) {
      playback.excludedEncodeCodecFamilies.add(codecFamily);
      return;
    }

    playback.excludedEncodeFormats.add(format);
  }

  private static DecisionReason causeOf(FailedFormatAttempt failed) {
    return switch (failed.output()) {
      case FailedFormatAttempt.DirectPlay _ -> DecisionReason.DIRECT_PLAY_FAILED;
      case FailedFormatAttempt.Copy _, FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          DecisionReason.COPY_FAILED;
      case FailedFormatAttempt.Encode _ -> DecisionReason.ENCODE_FAILED;
    };
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  private static void forgetTheStartPositionOncePlaybackMoved(PlaybackSession playback) {
    if (playback.readyAttempts.stream()
        .anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition)) {
      playback.startPosition = Optional.empty();
    }
  }

  // A format attempt fails before it is ready only through a worker's report about a copy, and the
  // Dolby Vision conversion failure only from a profile 7 copy on a PQ base (#651), so that report
  // names a Dolby Vision copy on an HDR base.
  private static FailedFormatAttempt failedAttempt(
      PlaybackSession playback, PlaybackSessionFailure reason) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)) {
      return new FailedFormatAttempt(reason, outputOf(session));
    }

    return new FailedFormatAttempt(reason, outputOfAPendingCopy(reason));
  }

  private static FailedFormatAttempt.Output outputOfAPendingCopy(PlaybackSessionFailure reason) {
    if (reason instanceof PlaybackSessionFailure.DolbyVisionConversionFailed) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  private static FailedFormatAttempt.Output outputOf(StreamSession session) {
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return new FailedFormatAttempt.DirectPlay();
    }

    var decision = session.getTranscodeDecision();
    if (!decision.transcodeMode().copiesVideo()) {
      return new FailedFormatAttempt.Encode(
          decision.videoCodecFamily(), decision.videoEncodeFormat());
    }

    if (keepsDolbyVisionOnAnHdrBase(decision)) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  // Profiles 5 and 10.0 have no compatible base, so their copy has no stripped copy to fall back
  // to.
  private static boolean keepsDolbyVisionOnAnHdrBase(TranscodeDecision decision) {
    return decision
        .videoDolbyVisionOutput()
        .filter(output -> output.profile().compatibleBase() != CompatibleBase.NONE)
        .isPresent();
  }

  private FormatAttemptReservation reserveNextFormatAttempt(
      PlaybackSession playback,
      UUID failedId,
      ReservedFormatAttempt.ReservedFormatAttemptBuilder attempt) {
    var childId = UUID.randomUUID();
    var next = attempt.streamId(childId).build();
    playback.choice = next.choice();
    playback.encodeChoice = next.choiceWhenEncoding();
    playback.videoFormatConstraint = next.videoFormatConstraint();
    playback.softwareEncodeCodecFamily = next.softwareEncodeCodecFamily();
    playback.lastAccessedAt = clock.instant();
    playback.current = new PlaybackFormatAttempt.Pending(childId);
    if (next.spendsAFormatAttempt()) {
      playback.formatAttemptCount++;
    }

    playback.startedFormatAttempts++;
    playback.streamIds.add(childId);
    streamOwners.remove(failedId, playback);
    streamOwners.put(childId, playback);
    return FormatAttemptReservation.builder()
        .playback(playback)
        .retiredStreamId(failedId)
        .next(Optional.of(next))
        .build();
  }

  private boolean isCurrentAttempt(PlaybackSession playback, UUID streamId) {
    return owns(playback)
        && playback.current.streamSessionId().equals(streamId)
        && !(playback.current instanceof PlaybackFormatAttempt.Failed);
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  private static boolean endedNormally(PlaybackSession playback) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getNormalEnd().isPresent();
  }

  private boolean endedNormally(UUID reportedStreamId) {
    return streamingService
        .findSession(reportedStreamId)
        .flatMap(StreamSession::getNormalEnd)
        .isPresent();
  }

  private FormatAttemptReservation failPlayback(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure reason) {
    playback.lastAccessedAt = clock.instant();
    playback.current = new PlaybackFormatAttempt.Failed(failedId, reason);
    streamOwners.remove(failedId, playback);
    return FormatAttemptReservation.builder()
        .playback(playback)
        .retiredStreamId(failedId)
        .next(Optional.empty())
        .build();
  }

  // The reservation changed the current format attempt, so listeners hear of it before the next
  // format attempt starts.
  private void scheduleAfterChange(FormatAttemptReservation work) {
    changed(work.playback());
    schedule(work);
  }

  private void schedule(FormatAttemptReservation work) {
    try {
      executor.execute(() -> startFormatAttempt(work));
    } catch (RejectedExecutionException failure) {
      failFormatAttempt(work, failure, true);
    }
  }

  private void startFormatAttempt(FormatAttemptReservation work) {
    startFormatAttempt(
        work,
        (refusedId, rejection) ->
            failCurrent(
                work.playback(),
                refusedId,
                new PlaybackSessionFailure.CreationRejected(rejection)));
  }

  private void startFormatAttempt(
      FormatAttemptReservation work, BiConsumer<UUID, CreateStreamSessionRejection> whenRefused) {
    startFormatAttempt(work, whenRefused, _ -> false);
  }

  private void startFormatAttempt(
      FormatAttemptReservation work,
      BiConsumer<UUID, CreateStreamSessionRejection> whenRefused,
      Predicate<RuntimeException> whenFailed) {
    try {
      if (!allowsRecovery(work.playback())) {
        return;
      }

      streamingService.destroySession(work.retiredStreamId());
      var pendingAttempt =
          work.next().filter(attempt -> isPending(work.playback(), attempt.streamId()));
      if (pendingAttempt.isEmpty()) {
        return;
      }

      var next = pendingAttempt.orElseThrow();
      var streamId = next.streamId();
      var outcome =
          streamingService.createSession(
              childCommand(work.playback(), streamId)
                  .videoFormatConstraint(next.videoFormatConstraint())
                  .softwareEncodeCodecFamily(next.softwareEncodeCodecFamily())
                  .build());
      switch (outcome) {
        case Outcome.Accepted(var session) ->
            settle(work.playback(), session, next.choiceWhenEncoding());
        case Outcome.Rejected(var rejections) -> {
          whenRefused.accept(streamId, rejections.getFirst());
          streamingService.destroySession(streamId);
        }
      }
    } catch (RuntimeException failure) {
      if (whenFailed.test(failure)) {
        return;
      }

      failFormatAttempt(work, failure, false);
    }
  }

  private void failFormatAttempt(
      FormatAttemptReservation work, RuntimeException failure, boolean retireOld) {
    var nextId = work.next().map(ReservedFormatAttempt::streamId);
    nextId.ifPresent(
        id -> failCurrent(work.playback(), id, new PlaybackSessionFailure.StartupFailed()));
    var children = new HashSet<UUID>();
    nextId.ifPresent(children::add);
    if (retireOld) {
      children.add(work.retiredStreamId());
    }

    try {
      destroyChildren(children);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }

    log.warn("Format attempt failed for playback session {}", work.playback().id, failure);
  }

  private void failCurrent(PlaybackSession playback, UUID childId, PlaybackSessionFailure reason) {
    boolean failed =
        locked(
            playback,
            () -> {
              if (!pending(playback, childId)) {
                return false;
              }

              playback.current = new PlaybackFormatAttempt.Failed(childId, reason);
              streamOwners.remove(childId, playback);
              return true;
            });
    if (failed) {
      changed(playback);
    }
  }

  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder childCommand(
      PlaybackSession playback, UUID streamId) {
    return locked(
        playback,
        () -> {
          // The retired format attempt can take a report until it is destroyed, just before this.
          forgetTheStartPositionOncePlaybackMoved(playback);
          return CreateStreamSessionCommand.builder()
              .streamSessionId(streamId)
              .mediaFileId(playback.command.mediaFileId())
              .identity(playback.command.identity())
              .options(
                  playback.command.options().toBuilder()
                      .quality(playback.choice.playbackChoice())
                      .build())
              .capabilityDeclaration(playback.command.capabilityDeclaration())
              .excludedEncodeCodecFamilies(Set.copyOf(playback.excludedEncodeCodecFamilies))
              .excludedEncodeFormats(Set.copyOf(playback.excludedEncodeFormats))
              .streamsEndingEarly(Set.copyOf(playback.streamsEndingEarly))
              .startPosition(playback.startPosition)
              .fixedMediaEnd(playback.fixedMediaEnd)
              .audioTrackPosition(playback.audioTrackPosition)
              .subtitleTrackChoice(playback.subtitleTrackChoice);
        });
  }

  // Retain the end before reserving recovery: creation can return and retire the old session
  // while the replacement still waits in the executor's queue. Authorization stays outside the
  // lock.
  private void retainCurrentMediaEnd(PlaybackSession playback, UUID streamId) {
    var failed =
        streamingService.accessSession(
            PlaybackRequest.builder()
                .streamSessionId(streamId)
                .identity(playback.command.identity())
                .delivery(StreamDelivery.HLS)
                .build());
    locked(
        playback,
        () -> {
          if (!isCurrentAttempt(playback, streamId)) {
            return false;
          }

          playback.fixedMediaEnd =
              playback.fixedMediaEnd.or(
                  () ->
                      failed
                          .filter(session -> playsTheChosenAudio(playback, session))
                          .flatMap(StreamSession::getFixedMediaEnd));
          return true;
        });
  }

  // Recovery keeps the end of a failed stream session only for the audio track that it played.
  private static boolean playsTheChosenAudio(PlaybackSession playback, StreamSession session) {
    return playback.audioTrackPosition.isEmpty()
        || playback.audioTrackPosition.equals(session.getMediaProbe().sessionAudioTrackPosition());
  }

  private boolean allowsRecovery(PlaybackSession playback) {
    boolean owned = locked(playback, () -> owns(playback));
    if (!owned) {
      return false;
    }

    try {
      return switch (authorityGate.decide(
          playback.command.identity(), playback.command.identity().playbackAuthority())) {
        case ALLOWED -> true;
        case DENIED, UNAVAILABLE -> {
          discard(playback);
          yield false;
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  private void discard(PlaybackSession playback) {
    destroyChildren(removeIf(playback, _ -> true));
  }

  private void discardAfterFailure(PlaybackSession playback, RuntimeException failure) {
    try {
      discard(playback);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }
  }

  private void discardMatching(Predicate<PlaybackSession> condition) {
    var children = new HashSet<UUID>();
    for (var playback : List.copyOf(sessions.values())) {
      children.addAll(removeIf(playback, condition));
    }

    destroyChildren(children);
  }

  private Set<UUID> removeIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    var removed = removeLockedIf(playback, condition);
    if (!removed.isEmpty()) {
      changed(playback);
    }

    return removed;
  }

  private Set<UUID> removeLockedIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    return locked(
        playback,
        () -> {
          if (!owns(playback) || !condition.test(playback)) {
            return Set.of();
          }

          sessions.remove(playback.id, playback);
          playback.streamIds.forEach(id -> streamOwners.remove(id, playback));
          return Set.copyOf(playback.streamIds);
        });
  }

  private void destroyChildren(Set<UUID> children) {
    RuntimeException failure = null;
    for (var id : children) {
      try {
        streamingService.destroySession(id);
      } catch (RuntimeException cleanupFailure) {
        if (failure == null) {
          failure = cleanupFailure;
          continue;
        }

        suppress(failure, cleanupFailure);
      }
    }

    if (failure != null) {
      throw failure;
    }
  }

  private static void suppress(RuntimeException failure, RuntimeException cleanupFailure) {
    if (failure != cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }

  private void settle(
      PlaybackSession playback, StreamSession session, PlayingChoice choiceWhenEncoding) {
    boolean accepted =
        locked(
            playback,
            () -> {
              if (!pending(playback, session.getSessionId())) {
                return false;
              }

              adopt(playback, session, choiceWhenEncoding);
              return true;
            });
    if (!accepted) {
      streamingService.destroySession(session.getSessionId());
      return;
    }

    changed(playback);
  }

  private void changed(PlaybackSession playback) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(playback.id));
  }

  /** The activity of every open playback session. Reading it keeps no playback session open. */
  public List<PlaybackSessionActivity> activity() {
    return sessions.values().stream().map(this::activityOf).flatMap(Optional::stream).toList();
  }

  /** The activity of the playback session, or empty once it ended. */
  public Optional<PlaybackSessionActivity> activity(@NonNull UUID playbackSessionId) {
    return Optional.ofNullable(sessions.get(playbackSessionId)).flatMap(this::activityOf);
  }

  private Optional<PlaybackSessionActivity> activityOf(PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          if (!owns(playback)) {
            return Optional.empty();
          }

          return Optional.of(
              PlaybackSessionActivity.builder()
                  .playbackSessionId(playback.id)
                  .authority(playback.command.identity().playbackAuthority())
                  .mediaFileId(playback.command.mediaFileId())
                  .currentFormatAttempt(playback.current)
                  .decision(lastDecisionOf(playback))
                  .build());
        });
  }

  // A decision belongs to the current format attempt only while that attempt is ready.
  private static Optional<PlaybackDecision> lastDecisionOf(PlaybackSession playback) {
    if (!(playback.current instanceof PlaybackFormatAttempt.Ready)
        || playback.decisions.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(playback.decisions.getLast());
  }

  /** A client's timeline report changed what its playback session plays. */
  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    var playback = streamOwners.get(event.streamSessionId());
    if (playback != null) {
      changed(playback);
    }
  }

  /**
   * A job attempt stored a media segment of a playback session's stream session: the stream session
   * of its current format attempt or of a pending replacement.
   */
  @EventListener
  public void onMediaSegmentStored(@NonNull MediaSegmentStoredEvent event) {
    clearTheStartingSwitch(event.streamSessionId());
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  // A switch's new stream session stores its first media segment, so it counts as started and a
  // later failure of it no longer returns to the earlier track (ADR 0106).
  private void clearTheStartingSwitch(UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback == null) {
      return;
    }

    locked(
        playback,
        () -> {
          playback.startingTrackSwitches.remove(streamSessionId);
          return true;
        });
  }

  /** The requested variant of a playback session's stream session changed. */
  @EventListener
  public void onRequestedVariantChanged(@NonNull RequestedVariantChangedEvent event) {
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  /**
   * The client fetched an audio rendition of another track (ADR 0043): the playback details (#751)
   * show that track's audio until the client fetches another track's audio rendition.
   */
  @EventListener
  public void onFetchedAudioTrackChanged(@NonNull FetchedAudioTrackChangedEvent event) {
    var playback = streamOwners.get(event.streamSessionId());
    if (playback == null) {
      return;
    }

    var replaced = locked(playback, () -> replaceDecisionForFetchedTrack(playback, event));
    if (replaced) {
      changed(playback);
    }
  }

  // A decision that already shows the fetched track stays as it is, so fetching the same track
  // twice announces the change once.
  private boolean replaceDecisionForFetchedTrack(
      PlaybackSession playback, FetchedAudioTrackChangedEvent event) {
    if (!owns(playback)) {
      return false;
    }

    var position = positionOfDecision(playback, event.streamSessionId());
    if (position.isEmpty()) {
      return false;
    }

    var index = position.getAsInt();
    var current = playback.decisions.get(index);
    var fetched =
        readyAttemptOf(playback, event.streamSessionId())
            .flatMap(session -> current.withFetchedAudioTrack(session, event.streamIndex()));
    if (fetched.isEmpty() || fetched.get().equals(current)) {
      return false;
    }

    playback.decisions.set(index, fetched.get());
    return true;
  }

  private static OptionalInt positionOfDecision(PlaybackSession playback, UUID streamSessionId) {
    for (var position = 0; position < playback.decisions.size(); position++) {
      if (playback.decisions.get(position).streamSessionId().equals(streamSessionId)) {
        return OptionalInt.of(position);
      }
    }

    return OptionalInt.empty();
  }

  private static Optional<StreamSession> readyAttemptOf(
      PlaybackSession playback, UUID streamSessionId) {
    return playback.readyAttempts.stream()
        .filter(session -> session.getSessionId().equals(streamSessionId))
        .findFirst();
  }

  private void announceProducedRangeMayHaveMoved(UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback != null) {
      eventPublisher.publishEvent(new ProducedRangeMayHaveMovedEvent(playback.id));
    }
  }

  private static void adopt(
      PlaybackSession playback, StreamSession session, PlayingChoice choiceWhenEncoding) {
    playback.current = new PlaybackFormatAttempt.Ready(session);
    playback.fixedMediaEnd = session.getFixedMediaEnd();
    playback.readyAttempts.add(session);
    playback.decisions.add(
        PlaybackDecision.of(playback.startedFormatAttempts, session, playback.pendingAttemptCause));
    // A direct-play stream session sends the source as it is and holds no transcode decision.
    if (session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo()) {
      playback.choice = choiceWhenEncoding;
    }
  }

  // Original that reaches an encode plays it in Auto (ADR 0052).
  private static PlayingChoice firstEncodeChoice(VideoQuality requested) {
    if (requested != VideoQuality.ORIGINAL) {
      return PlayingChoice.requested(requested);
    }

    return new PlayingChoice(
        VideoQuality.AUTO, Optional.of(PlaybackFormatChange.STARTED_WITH_ENCODE));
  }

  private boolean isPending(PlaybackSession playback, UUID childId) {
    return locked(playback, () -> pending(playback, childId));
  }

  private boolean pending(PlaybackSession playback, UUID childId) {
    return owns(playback)
        && playback.current instanceof PlaybackFormatAttempt.Pending(var currentId)
        && currentId.equals(childId);
  }

  private boolean owns(PlaybackSession playback) {
    return sessions.get(playback.id) == playback;
  }

  private Optional<PlaybackSessionSnapshot> snapshot(PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          if (!owns(playback)) {
            return Optional.empty();
          }

          playback.lastAccessedAt = clock.instant();
          return Optional.of(
              PlaybackSessionSnapshot.builder()
                  .playbackSessionId(playback.id)
                  .formatAttemptCount(playback.formatAttemptCount)
                  .maximumFormatAttempts(recoveryPolicy.maximumFormatAttempts())
                  .requestedChoice(playback.requestedChoice)
                  .playbackChoice(playback.choice.playbackChoice())
                  .formatChange(playback.choice.formatChange())
                  .offeredChoices(playback.offeredChoices)
                  .imageSubtitleTracks(playback.imageSubtitleTracks)
                  .currentFormatAttempt(playback.current)
                  .decisions(List.copyOf(playback.decisions))
                  .trackSwitchFailure(
                      playback
                          .returnedTrackSwitch
                          .filter(mark -> isCurrentAttempt(playback, mark.attemptStreamId()))
                          .map(ReturnedTrackSwitch::track))
                  .build());
        });
  }

  private <T> T locked(PlaybackSession playback, Supplier<T> action) {
    var lock = mutexes.getMutex(playback.id);
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }
}
