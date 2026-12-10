package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to {@code track}, from the request until its call read the answer and no rule
 * of the playback session reads it. {@code earlierChoices} return when the switch fails.
 */
@Builder(toBuilder = true)
record OpenTrackSwitch(
    @NonNull TrackSwitchId id,
    @NonNull ChosenTrack track,
    @NonNull ViewerChoices earlierChoices,
    @NonNull KnownMediaEnds earlierEnds,
    @NonNull Stage stage,
    boolean answered) {

  /** Where the switch is. Each stage holds only what the switch has there. */
  sealed interface Stage {}

  /**
   * Its {@code planned} stream session starts beside {@code replacedId}, which plays on and holds
   * back its own first failure for the switch. A worker can fail the switch's stream session.
   */
  @Builder(toBuilder = true)
  record StartingBeside(
      @NonNull PlannedStreamSession planned,
      @NonNull UUID replacedId,
      @NonNull FailedFormatAttempt.Output replacedOutput,
      @NonNull Optional<StreamSessionFailure> heldBackFailure,
      boolean failed,
      boolean storedFirstMediaSegment)
      implements Stage {}

  /** Its stream session is the current format attempt and stored no media segment yet. */
  record Starting(@NonNull UUID streamSessionId) implements Stage {}

  /** Its stream session stored its first media segment, so its failure keeps the chosen track. */
  record Started(@NonNull UUID streamSessionId) implements Stage {}

  /**
   * Its stream session failed before its first media segment, and {@code returnStreamSessionId}
   * plays the earlier track (ADR 0106).
   */
  record Returned(@NonNull UUID returnStreamSessionId) implements Stage {}

  /** The streaming service refused its stream session. A switch that returned before keeps that. */
  record Refused(
      @NonNull CreateStreamSessionRejection rejection,
      @NonNull Optional<UUID> returnStreamSessionId)
      implements Stage {}

  /** It ended beside the replaced stream session without completing, and that one plays on. */
  record Abandoned(@NonNull ReplacementFailure failure) implements Stage {}

  /**
   * It ended without completing, and the recovery from the failure it held back plays its track.
   */
  record GaveWayToTheRecovery() implements Stage {}

  OpenTrackSwitch in(@NonNull Stage next) {
    return toBuilder().stage(next).build();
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

  boolean startsOn(@NonNull UUID streamSessionId) {
    return stage instanceof Starting(var starting) && starting.equals(streamSessionId);
  }

  /** The switch's stream session once it is a format attempt of the playback session. */
  Optional<UUID> formatAttemptStreamSessionId() {
    return switch (stage) {
      case Starting(var streamSessionId) -> Optional.of(streamSessionId);
      case Started(var streamSessionId) -> Optional.of(streamSessionId);
      case StartingBeside _, Returned _, Refused _, Abandoned _, GaveWayToTheRecovery _ ->
          Optional.empty();
    };
  }

  // A later failure of the replaced stream session changes nothing, as it does without a switch.
  OpenTrackSwitch holdingBack(@NonNull StreamSessionFailure failure) {
    if (!(stage instanceof StartingBeside beside) || beside.heldBackFailure().isPresent()) {
      return this;
    }

    return in(beside.toBuilder().heldBackFailure(Optional.of(failure)).build());
  }

  OpenTrackSwitch failedBeside() {
    if (!(stage instanceof StartingBeside beside)) {
      return this;
    }

    return in(beside.toBuilder().failed(true).build());
  }

  OpenTrackSwitch afterTheFirstMediaSegmentOf(@NonNull UUID streamSessionId) {
    return switch (stage) {
      case StartingBeside beside when beside.planned().streamSessionId().equals(streamSessionId) ->
          in(beside.toBuilder().storedFirstMediaSegment(true).build());
      case Starting(var starting) when starting.equals(streamSessionId) ->
          in(new Started(starting));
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

    var streamSessionId = beside.planned().streamSessionId();
    if (beside.storedFirstMediaSegment()) {
      return in(new Started(streamSessionId));
    }

    return in(new Starting(streamSessionId));
  }

  OpenTrackSwitch returnedTo(@NonNull UUID returnStreamSessionId) {
    return in(new Returned(returnStreamSessionId));
  }

  OpenTrackSwitch refused(@NonNull CreateStreamSessionRejection rejection) {
    return in(new Refused(rejection, returnStreamSessionId()));
  }

  OpenTrackSwitch abandoned(@NonNull ReplacementFailure failure) {
    return in(new Abandoned(failure));
  }

  OpenTrackSwitch gaveWayToTheRecovery() {
    return in(new GaveWayToTheRecovery());
  }

  Optional<UUID> returnStreamSessionId() {
    return switch (stage) {
      case Returned(var returnStreamSessionId) -> Optional.of(returnStreamSessionId);
      case Refused(var _, var returnStreamSessionId) -> returnStreamSessionId;
      case StartingBeside _, Starting _, Started _, Abandoned _, GaveWayToTheRecovery _ ->
          Optional.empty();
    };
  }

  /** The snapshot names the switch's track while its return plays (ADR 0106). */
  boolean namesItsReturnDuring(@NonNull PlaybackFormatAttempt current) {
    return !(current instanceof PlaybackFormatAttempt.Failed)
        && returnStreamSessionId().filter(current.streamSessionId()::equals).isPresent();
  }

  /** Once its call read the answer, the switch stays while it starts or names its return. */
  boolean staysAfterItsAnswer(@NonNull PlaybackFormatAttempt current) {
    return switch (stage) {
      case StartingBeside _ -> true;
      case Starting(var streamSessionId) -> current.streamSessionId().equals(streamSessionId);
      case Returned _, Refused _ -> namesItsReturnDuring(current);
      case Started _, Abandoned _, GaveWayToTheRecovery _ -> false;
    };
  }

  SwitchedTrack switchedTrack() {
    return switch (track) {
      case ChosenTrack.Audio _ -> SwitchedTrack.AUDIO;
      case ChosenTrack.Subtitle _ -> SwitchedTrack.SUBTITLE;
    };
  }

  /** The earlier choice of the switch's track returns only while the viewer still chooses it. */
  Optional<ViewerChoices> earlierChoicesInPlaceOf(@NonNull ViewerChoices current) {
    return current.withoutTheTrackOf(track, earlierChoices);
  }

  /** An audio track takes back its chosen end. */
  KnownMediaEnds earlierEndsInPlaceOf(@NonNull KnownMediaEnds current) {
    if (track instanceof ChosenTrack.Audio) {
      return current.backToTheChosenEndOf(earlierEnds);
    }

    return current;
  }
}
