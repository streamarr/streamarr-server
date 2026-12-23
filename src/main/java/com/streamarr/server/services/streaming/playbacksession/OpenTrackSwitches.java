package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionNotStarted;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The track switches of one playback session that a reader can still find: the call that waits for
 * a switch's answer, a rule for a starting stream session, or the snapshot. A switch that is {@code
 * refusedAtOnce} opened nothing, so only its call reads it.
 */
record OpenTrackSwitches(
    @NonNull List<OpenTrackSwitch> switches,
    @NonNull Map<TrackSwitchId, TrackSwitchError> refusedAtOnce) {

  OpenTrackSwitches {
    switches = List.copyOf(switches);
    refusedAtOnce = Map.copyOf(refusedAtOnce);
    if (switches.stream().filter(OpenTrackSwitches::startsBeside).count() > 1) {
      throw new IllegalArgumentException("One switch at a time starts beside what plays");
    }
  }

  static OpenTrackSwitches none() {
    return new OpenTrackSwitches(List.of(), Map.of());
  }

  OpenTrackSwitches opening(OpenTrackSwitch opened, CurrentFormatAttempt current) {
    var kept = withoutWhatNoReaderFinds(current).switches.stream();
    return new OpenTrackSwitches(Stream.concat(kept, Stream.of(opened)).toList(), refusedAtOnce);
  }

  OpenTrackSwitches refusingAtOnce(TrackSwitchId id, TrackSwitchError failure) {
    var refused = new HashMap<>(refusedAtOnce);
    refused.put(id, failure);
    return new OpenTrackSwitches(switches, refused);
  }

  Optional<OpenTrackSwitch> find(TrackSwitchId id) {
    return first(trackSwitch -> trackSwitch.id().equals(id));
  }

  /**
   * Why switch {@code id} failed, or empty when {@code current} is its answer. {@code ended} tells
   * whether playback closed or failed.
   */
  Optional<TrackSwitchError> failureOf(
      TrackSwitchId id, CurrentFormatAttempt current, Optional<TrackSwitchError> ended) {
    var refused = Optional.ofNullable(refusedAtOnce.get(id));
    if (refused.isPresent()) {
      return refused;
    }

    return find(id).map(trackSwitch -> trackSwitch.failureIn(current, ended)).orElse(ended);
  }

  /** The switch whose stream session starts beside the current one. One starts at a time. */
  Optional<OpenTrackSwitch> beside() {
    return first(OpenTrackSwitches::startsBeside);
  }

  Optional<OpenTrackSwitch> besideOn(StreamSessionRegistration registration) {
    return beside().filter(trackSwitch -> trackSwitch.plans(registration));
  }

  Optional<OpenTrackSwitch> startingOn(StreamSessionRegistration registration) {
    return first(trackSwitch -> trackSwitch.startsOn(registration));
  }

  /** The switch that waits on what plays, although {@code played} lacks the track it chose. */
  Optional<OpenTrackSwitch> waitingForATrackThatIsNotIn(PlayedMedia played, ViewerChoices choices) {
    return first(trackSwitch ->
        trackSwitch.waitsOnWhatPlays()
            && choices.chooses(trackSwitch.track())
            && !played.includes(trackSwitch.track()));
  }

  /** The switch that waits for a refused stream session, with the refusal as its answer. */
  Optional<OpenTrackSwitch> refusedBy(StreamSessionNotStarted event) {
    if (!(event.cause() instanceof NotStarted.Refused(var rejection))) {
      return Optional.empty();
    }

    return waitingFor(event.registration())
        .map(change -> change.refused(new TrackSwitchError.StreamSessionRefused(rejection)));
  }

  /** The track of the switch whose return plays now (ADR 0106). */
  Optional<SwitchedTrack> trackSwitchFailure(CurrentFormatAttempt current) {
    return first(trackSwitch -> trackSwitch.namesItsReturnDuring(current))
        .map(OpenTrackSwitch::switchedTrack);
  }

  /** Switch {@code id} ended, and playback answers its call. */
  OpenTrackSwitches without(TrackSwitchId id) {
    var others = switches.stream().filter(trackSwitch -> !trackSwitch.id().equals(id)).toList();
    return new OpenTrackSwitches(others, refusedAtOnce);
  }

  OpenTrackSwitches replacing(OpenTrackSwitch changed) {
    return changing(trackSwitch -> trackSwitch.id().equals(changed.id()) ? changed : trackSwitch);
  }

  OpenTrackSwitches afterTheFirstMediaSegmentOf(
      StreamSessionRegistration registration, CurrentFormatAttempt current) {
    return changing(trackSwitch -> trackSwitch.afterTheFirstMediaSegmentOf(registration))
        .withoutWhatNoReaderFinds(current);
  }

  OpenTrackSwitches continuedInSoftware(
      StreamSessionRegistration registration, PlannedStreamSession continuation) {
    return changing(
        trackSwitch -> trackSwitch.afterTheSoftwareContinuationOf(registration, continuation));
  }

  OpenTrackSwitches recovered(
      StreamSessionRegistration failed,
      StreamSessionRegistration recovery,
      ViewerChoices recoveryChoices) {
    return changing(
        trackSwitch -> trackSwitch.afterTheRecoveryOf(failed, recovery, recoveryChoices));
  }

  OpenTrackSwitches answered(TrackSwitchId id, CurrentFormatAttempt current) {
    var refused = new HashMap<>(refusedAtOnce);
    refused.remove(id);
    var waiting = new OpenTrackSwitches(switches, refused);
    return find(id)
        .map(trackSwitch -> waiting.replacing(trackSwitch.answeredByItsCall()))
        .orElse(waiting)
        .withoutWhatNoReaderFinds(current);
  }

  // A switch leaves only once no reader can find it, so the time it leaves changes no answer.
  private OpenTrackSwitches withoutWhatNoReaderFinds(CurrentFormatAttempt current) {
    return new OpenTrackSwitches(
        switches.stream()
            .filter(
                trackSwitch -> !trackSwitch.answered() || trackSwitch.staysAfterItsAnswer(current))
            .toList(),
        refusedAtOnce);
  }

  // The switch that waits for the stream session in place of its ended encode, also once a
  // failure returned the earlier track. A software continuation of its stream session is not that.
  private Optional<OpenTrackSwitch> waitingFor(StreamSessionRegistration registration) {
    return first(trackSwitch ->
        trackSwitch.plans(registration) && !trackSwitch.planned().continuesInSoftware());
  }

  private OpenTrackSwitches changing(UnaryOperator<OpenTrackSwitch> change) {
    return new OpenTrackSwitches(switches.stream().map(change).toList(), refusedAtOnce);
  }

  private Optional<OpenTrackSwitch> first(Predicate<OpenTrackSwitch> condition) {
    return switches.stream().filter(condition).findFirst();
  }

  private static boolean startsBeside(OpenTrackSwitch trackSwitch) {
    return trackSwitch.beside().isPresent();
  }
}
