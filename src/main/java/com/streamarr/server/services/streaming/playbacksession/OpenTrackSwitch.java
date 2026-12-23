package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to {@code track}, which starts the {@code planned} stream session in place of
 * {@code replaced}. Each {@code earlier} component is what the playback session held when the
 * switch opened, and the earlier choices and ends return when the switch fails as it starts.
 */
@Builder(toBuilder = true)
record OpenTrackSwitch(
    @NonNull TrackSwitchId id,
    @NonNull ChosenTrack track,
    @NonNull ViewerChoices earlierChoices,
    @NonNull KnownMediaEnds earlierEnds,
    @NonNull Optional<PlaybackFormatChange> earlierFormatChange,
    @NonNull FormatAttemptDecisions earlierDecisions,
    @NonNull StreamSessionRegistration replaced,
    @NonNull PlannedStreamSession planned,
    @NonNull Stage stage,
    // Its stream session started without the track, although it plays.
    boolean trackMissing,
    boolean answered) {

  /** Where the switch is. Each stage holds only what the switch has there. */
  sealed interface Stage {}

  /**
   * Its stream session starts beside the replaced one, which plays on and holds back its own first
   * failure for the switch. A worker can fail the switch's stream session meanwhile.
   */
  @Builder(toBuilder = true)
  record StartingBeside(
      @NonNull FailedFormatAttempt.StreamSessionOutput replacedOutput,
      @NonNull Optional<StreamSessionFailure> heldBackFailure,
      @NonNull StreamSessionStatus streamSessionStatus,
      // Its stream session's encode continues in software once the switch completes (ADR 0100).
      boolean hardwareEncoderFailed)
      implements Stage {

    static StartingBeside of(@NonNull FailedFormatAttempt.StreamSessionOutput replacedOutput) {
      return builder()
          .replacedOutput(replacedOutput)
          .heldBackFailure(Optional.empty())
          .streamSessionStatus(StreamSessionStatus.STARTING)
          .build();
    }

    boolean failed() {
      return streamSessionStatus == StreamSessionStatus.FAILED;
    }

    /**
     * A failure of the replaced stream session that the switch held back fails the switch too only
     * when it plays the same output: the same delivery, kind of copy, or encode.
     */
    boolean repeatsTheFailedOutput(@NonNull FailedFormatAttempt.StreamSessionOutput started) {
      return heldBackFailure.isPresent() && started.equals(replacedOutput);
    }

    // A later failure of the replaced stream session changes nothing, as it does without a switch.
    private StartingBeside holdingBack(StreamSessionFailure failure) {
      if (heldBackFailure.isPresent()) {
        return this;
      }

      return toBuilder().heldBackFailure(Optional.of(failure)).build();
    }

    private StartingBeside withAFailedHardwareEncoder() {
      return toBuilder().hardwareEncoderFailed(true).build();
    }

    private StartingBeside failedByAWorker() {
      return toBuilder().streamSessionStatus(StreamSessionStatus.FAILED).build();
    }

    private StartingBeside afterItsFirstMediaSegment() {
      if (failed()) {
        return this;
      }

      return toBuilder()
          .streamSessionStatus(StreamSessionStatus.FIRST_MEDIA_SEGMENT_STORED)
          .build();
    }
  }

  /** How the switch's stream session does beside the replaced one. */
  enum StreamSessionStatus {
    STARTING,
    FIRST_MEDIA_SEGMENT_STORED,
    /** A worker failed it. It stays failed, so its switch never completes. */
    FAILED
  }

  /** Its stream session is the current format attempt and stored no media segment yet. */
  record Starting() implements Stage {}

  /** Its stream session stored its first media segment, so its failure keeps the chosen track. */
  record Started() implements Stage {}

  /**
   * Its stream session failed before its first media segment, and {@code returnRegistration} plays
   * the earlier track (ADR 0106).
   */
  record Returned(@NonNull StreamSessionRegistration returnRegistration) implements Stage {}

  /** The streaming service refused its stream session. A switch that returned before keeps that. */
  record Refused(
      @NonNull TrackSwitchError.Refusal rejection,
      @NonNull Optional<StreamSessionRegistration> returnRegistration)
      implements Stage {}

  /** It ended beside the replaced stream session without completing, and that one plays on. */
  record Abandoned(@NonNull TrackSwitchError failure) implements Stage {}

  /**
   * It ended without completing, and the recovery from the failure it held back plays its track.
   */
  record GaveWayToTheRecovery() implements Stage {}

  OpenTrackSwitch in(Stage next) {
    return toBuilder().stage(next).build();
  }

  OpenTrackSwitch withAdmittedRendition(@NonNull Optional<AudioRendition> encoded) {
    return switch (track) {
      case ChosenTrack.Audio(var trackPosition, var position, _) ->
          toBuilder().track(new ChosenTrack.Audio(trackPosition, position, encoded)).build();
      case ChosenTrack.Subtitle(_, _) -> this;
    };
  }

  OpenTrackSwitch withoutItsTrack() {
    return toBuilder().trackMissing(true).build();
  }

  OpenTrackSwitch answeredByItsCall() {
    return toBuilder().answered(true).build();
  }

  Optional<StartingBeside> beside() {
    if (stage instanceof StartingBeside beside) {
      return Optional.of(beside);
    }

    return Optional.empty();
  }

  boolean startsOn(StreamSessionRegistration registration) {
    return stage instanceof Starting && plans(registration);
  }

  /** Its call still waits, and what plays is its answer: its stream session or a recovery of it. */
  boolean waitsOnWhatPlays() {
    return switch (stage) {
      case Starting _, Started _ -> !answered;
      case StartingBeside _, Returned _, Refused _, Abandoned _, GaveWayToTheRecovery _ -> false;
    };
  }

  boolean plans(StreamSessionRegistration registration) {
    return planned.registration().equals(registration);
  }

  OpenTrackSwitch holdingBack(StreamSessionFailure failure) {
    if (!(stage instanceof StartingBeside beside)) {
      return this;
    }

    return in(beside.holdingBack(failure));
  }

  OpenTrackSwitch failedBeside() {
    if (!(stage instanceof StartingBeside beside)) {
      return this;
    }

    return in(beside.failedByAWorker());
  }

  OpenTrackSwitch withAFailedHardwareEncoder() {
    if (!(stage instanceof StartingBeside beside)) {
      return this;
    }

    return in(beside.withAFailedHardwareEncoder());
  }

  OpenTrackSwitch afterTheFirstMediaSegmentOf(StreamSessionRegistration registration) {
    if (!plans(registration)) {
      return this;
    }

    return switch (stage) {
      case StartingBeside beside -> in(beside.afterItsFirstMediaSegment());
      case Starting _ -> in(new Started());
      case Started _, Returned _, Refused _, Abandoned _, GaveWayToTheRecovery _ -> this;
    };
  }

  /**
   * The software continuation of its starting stream session becomes the switch's stream session,
   * so a failure of the continuation before its first segment returns the earlier choices too.
   */
  OpenTrackSwitch afterTheSoftwareContinuationOf(
      StreamSessionRegistration registration, PlannedStreamSession continuation) {
    if (!startsOn(registration)) {
      return this;
    }

    return toBuilder().planned(continuation).build();
  }

  /**
   * A recovery of its return becomes its return unless the recovery plays the switch's track, so
   * the snapshot names the switch's track while the recovery plays (ADR 0106).
   */
  OpenTrackSwitch afterTheRecoveryOf(
      StreamSessionRegistration failed,
      StreamSessionRegistration recovery,
      ViewerChoices recoveryChoices) {
    if (recoveryChoices.chooses(track)) {
      return this;
    }

    return switch (stage) {
      case Returned(var returning) when returning.equals(failed) -> in(new Returned(recovery));
      case Refused(var rejection, var returning)
          when returning.filter(failed::equals).isPresent() ->
          in(new Refused(rejection, Optional.of(recovery)));
      case StartingBeside _,
          Starting _,
          Started _,
          Returned _,
          Refused _,
          Abandoned _,
          GaveWayToTheRecovery _ ->
          this;
    };
  }

  /** Its stream session beside the replaced one became the current format attempt. */
  OpenTrackSwitch completed() {
    if (!(stage instanceof StartingBeside beside)) {
      return this;
    }

    return switch (beside.streamSessionStatus()) {
      case STARTING -> in(new Starting());
      case FIRST_MEDIA_SEGMENT_STORED -> in(new Started());
      case FAILED -> this;
    };
  }

  OpenTrackSwitch returnedTo(StreamSessionRegistration returnRegistration) {
    return in(new Returned(returnRegistration));
  }

  OpenTrackSwitch refused(TrackSwitchError.Refusal rejection) {
    return in(new Refused(rejection, returnRegistration()));
  }

  OpenTrackSwitch abandoned(TrackSwitchError failure) {
    return in(new Abandoned(failure));
  }

  OpenTrackSwitch gaveWayToTheRecovery() {
    return in(new GaveWayToTheRecovery());
  }

  Optional<StreamSessionRegistration> returnRegistration() {
    return switch (stage) {
      case Returned(var returnRegistration) -> Optional.of(returnRegistration);
      case Refused(var _, var returnRegistration) -> returnRegistration;
      case StartingBeside _, Starting _, Started _, Abandoned _, GaveWayToTheRecovery _ ->
          Optional.empty();
    };
  }

  /** The snapshot names the switch's track while its return plays (ADR 0106). */
  boolean namesItsReturnDuring(CurrentFormatAttempt current) {
    return !(current instanceof CurrentFormatAttempt.Failed)
        && returnRegistration().filter(current.registration()::equals).isPresent();
  }

  /** Once its call read the answer, the switch stays while it starts or names its return. */
  boolean staysAfterItsAnswer(CurrentFormatAttempt current) {
    return switch (stage) {
      case StartingBeside _ -> true;
      case Starting _ -> plans(current.registration());
      case Returned _, Refused _ -> namesItsReturnDuring(current);
      case Started _, Abandoned _, GaveWayToTheRecovery _ -> false;
    };
  }

  /** Why it failed, or empty when {@code current} is its answer. See {@link OpenTrackSwitches}. */
  Optional<TrackSwitchError> failureIn(
      CurrentFormatAttempt current, Optional<TrackSwitchError> ended) {
    return switch (stage) {
      case Returned(var earlier) -> Optional.of(failureAfterReturningTo(earlier, current));
      case Refused(var rejection, _) -> failureOfPlayback(ended).or(() -> Optional.of(rejection));
      case Abandoned(var failure) -> failureOfPlayback(ended).or(() -> Optional.of(failure));
      case Starting _, Started _ when trackMissing ->
          ended.or(() -> Optional.of(new TrackSwitchError.TrackNotServed()));
      case StartingBeside _, Starting _, Started _, GaveWayToTheRecovery _ -> ended;
    };
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private static TrackSwitchError failureAfterReturningTo(
      StreamSessionRegistration earlier, CurrentFormatAttempt current) {
    if (current instanceof CurrentFormatAttempt.Failed(var failed, var reason, _)
        && failed.equals(earlier)) {
      return new TrackSwitchError.PlaybackSessionFailed(reason);
    }

    return new TrackSwitchError.StreamSessionFailed();
  }

  // A close leaves the switch the reason that it had.
  private static Optional<TrackSwitchError> failureOfPlayback(Optional<TrackSwitchError> ended) {
    return ended.filter(TrackSwitchError.PlaybackSessionFailed.class::isInstance);
  }

  SwitchedTrack switchedTrack() {
    return switch (track) {
      case ChosenTrack.Audio _ -> SwitchedTrack.AUDIO;
      case ChosenTrack.Subtitle _ -> SwitchedTrack.SUBTITLE;
    };
  }

  /** The earlier choice of the switch's track returns only while the viewer still chooses it. */
  Optional<ViewerChoices> earlierChoicesInPlaceOf(ViewerChoices current) {
    return current.withoutTheTrackOf(track, earlierChoices);
  }

  /** An audio track takes back its chosen end. */
  KnownMediaEnds earlierEndsInPlaceOf(KnownMediaEnds current) {
    if (track instanceof ChosenTrack.Audio) {
      return current.backToTheChosenEndOf(earlierEnds);
    }

    return current;
  }
}
