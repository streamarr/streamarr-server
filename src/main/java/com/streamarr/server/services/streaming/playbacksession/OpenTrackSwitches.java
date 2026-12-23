package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The track switches of one playback session that a reader can still find: the call that waits for
 * a switch's answer, a rule for a starting stream session, or the snapshot.
 */
final class OpenTrackSwitches {
  private final List<OpenTrackSwitch> switches = new ArrayList<>();

  void open(OpenTrackSwitch opened, PlaybackFormatAttempt current) {
    forgetWhatNoReaderFinds(current);
    switches.add(opened);
  }

  Optional<OpenTrackSwitch> find(TrackSwitchId id) {
    return first(trackSwitch -> trackSwitch.id().equals(id));
  }

  /** The switch whose stream session starts beside the current one. One starts at a time. */
  Optional<OpenTrackSwitch> beside() {
    return first(trackSwitch -> trackSwitch.beside().isPresent());
  }

  Optional<OpenTrackSwitch> besideOn(StreamSessionRegistration registration) {
    return first(
        trackSwitch -> trackSwitch.beside().isPresent() && trackSwitch.plans(registration));
  }

  Optional<OpenTrackSwitch> startingOn(StreamSessionRegistration registration) {
    return first(trackSwitch -> trackSwitch.startsOn(registration));
  }

  /** The track of the switch whose return plays now (ADR 0106). */
  Optional<SwitchedTrack> trackSwitchFailure(PlaybackFormatAttempt current) {
    return first(trackSwitch -> trackSwitch.namesItsReturnDuring(current))
        .map(OpenTrackSwitch::switchedTrack);
  }

  void replace(OpenTrackSwitch changed) {
    switches.replaceAll(trackSwitch -> changedIfTheSame(trackSwitch, changed));
  }

  void storedFirstMediaSegment(
      StreamSessionRegistration registration, PlaybackFormatAttempt current) {
    switches.replaceAll(trackSwitch -> trackSwitch.afterTheFirstMediaSegmentOf(registration));
    forgetWhatNoReaderFinds(current);
  }

  void continuedInSoftware(
      StreamSessionRegistration registration, PlannedStreamSession continuation) {
    switches.replaceAll(
        trackSwitch -> trackSwitch.afterTheSoftwareContinuationOf(registration, continuation));
  }

  void recovered(
      StreamSessionRegistration failed,
      StreamSessionRegistration recovery,
      ViewerChoices recoveryChoices) {
    switches.replaceAll(
        trackSwitch -> trackSwitch.afterTheRecoveryOf(failed, recovery, recoveryChoices));
  }

  void answered(TrackSwitchId id, PlaybackFormatAttempt current) {
    find(id).ifPresent(trackSwitch -> replace(trackSwitch.answeredByItsCall()));
    forgetWhatNoReaderFinds(current);
  }

  // A switch leaves only once no reader can find it, so the time it leaves changes no answer.
  private void forgetWhatNoReaderFinds(PlaybackFormatAttempt current) {
    switches.removeIf(
        trackSwitch -> trackSwitch.answered() && !trackSwitch.staysAfterItsAnswer(current));
  }

  private Optional<OpenTrackSwitch> first(Predicate<OpenTrackSwitch> condition) {
    return switches.stream().filter(condition).findFirst();
  }

  private static OpenTrackSwitch changedIfTheSame(
      OpenTrackSwitch trackSwitch, OpenTrackSwitch changed) {
    if (trackSwitch.id().equals(changed.id())) {
      return changed;
    }

    return trackSwitch;
  }
}
