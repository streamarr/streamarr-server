package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionRole.StartsBeside;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * Decides what a track switch needs while {@code playing} plays, and whether the stream session
 * that it started can take that place. It opens no switch itself.
 */
@Builder
record TrackSwitching(
    @NonNull PlaybackSessionOrigin origin,
    @NonNull CurrentFormatAttempt.Ready playing,
    @NonNull ChosenMedia chosenMedia,
    @NonNull FormatFailureHistory formatFailureHistory) {

  // Events can change the question while the service looks it up. After that the switch starts, and
  // its stream session tells whether the audio ended.
  private static final int MOST_LOOK_UPS = 2;

  /** What the viewer's request needs. */
  sealed interface Answer {}

  record Refused(@NonNull TrackSwitchError failure) implements Answer {}

  /** What plays has the track, and later format attempts play {@code chosenMedia}. */
  record PlaysAlready(@NonNull ChosenMedia chosenMedia) implements Answer {}

  /** The switch waits for where the copied audio track ends. */
  record LooksUp(@NonNull TrackSwitchRequest.Audio request, @NonNull CopiedAudioEndQuery query)
      implements Answer {}

  record NeedsAStreamSession(@NonNull ChosenTrack track) implements Answer {}

  Answer to(@NonNull TrackSwitchRequest request) {
    // The declaration decides which image track a stream session burns in, so a playback session
    // started again answers a switch only for a source without one (ADR 0119).
    if (origin.startedAgain()
        && !ImageSubtitleTrack.allOf(playing.streamSession().mediaProbe()).isEmpty()) {
      return needsAnotherPlaybackSession();
    }

    return switch (request) {
      case TrackSwitchRequest.Audio audio -> to(audio);
      case TrackSwitchRequest.Subtitle subtitle -> to(subtitle);
    };
  }

  private Answer to(TrackSwitchRequest.Audio request) {
    var subtitle = chosenMedia.choices().subtitleTrackChoice();
    return switch (media().needOf(request.selection(), request.position(), subtitle)) {
      case AudioTrackNeed.Refused(var failure) -> new Refused(failure);
      case AudioTrackNeed.Nothing() -> new PlaysAlready(chosenMedia);
      case AudioTrackNeed.AnotherRendition rendition ->
          new PlaysAlready(chosenMedia.choosing(rendition, playing.streamSession()));
      case AudioTrackNeed.AnotherStreamSession _ when origin.startedAgain() ->
          needsAnotherPlaybackSession();
      case AudioTrackNeed.AnotherStreamSession(var track, _) when endedAtOrBefore(track) ->
          new Refused(new TrackSwitchError.AudioTrackEnded());
      case AudioTrackNeed.AnotherStreamSession another -> unlessItsCopyEnded(another, request);
    };
  }

  private Answer to(TrackSwitchRequest.Subtitle request) {
    var choice = request.track().choice();
    if (media().shows(choice, chosenMedia.choices().audioTrackPosition())) {
      return new PlaysAlready(chosenMedia.choosing(choice));
    }

    return origin.startedAgain()
        ? needsAnotherPlaybackSession()
        : new NeedsAStreamSession(request.track());
  }

  // A playback session that a stream request started again decides no stream session for the
  // switch, so the client starts a new playback session (ADR 0119).
  private static Refused needsAnotherPlaybackSession() {
    return new Refused(new TrackSwitchError.PlaybackSessionClosed());
  }

  // The source has nothing left to play of the track at the viewer's position.
  private boolean endedAtOrBefore(ChosenTrack.Audio track) {
    var ends = knownMedia().ends();
    return sourceOfAnHlsReplacementFor(track)
        .filter(source ->
            track.position().compareTo(source.mediaEnd()) >= 0
                || ends.sourceEndedAtOrBefore(track.position()))
        .isPresent();
  }

  // The new track chooses its own end. A copied track can shorten it only when the viewer has
  // reached its last sample, and then only at the end of that sample's segment (ADR 0064).
  private Answer unlessItsCopyEnded(
      AudioTrackNeed.AnotherStreamSession need, TrackSwitchRequest.Audio request) {
    var track = need.track();
    var query = copiedAudioEndQueryFor(need, request.next());
    var answer = query.flatMap(request::answerTo);
    if (query.isPresent() && answer.isEmpty() && request.lookedUp().size() < MOST_LOOK_UPS) {
      return new LooksUp(request, query.get());
    }

    var ended = answer.flatMap(CopiedAudioEnd::end);
    if (ended.filter(end -> track.position().compareTo(end) >= 0).isPresent()) {
      return new Refused(new TrackSwitchError.AudioTrackEnded());
    }

    return new NeedsAStreamSession(track);
  }

  private Optional<CopiedAudioEndQuery> copiedAudioEndQueryFor(
      AudioTrackNeed.AnotherStreamSession need, StreamSessionRegistration next) {
    var position = need.track().position();
    return sourceOfAnHlsReplacementFor(need.track())
        .filter(source ->
            source.probedSessionAudioEnd().filter(end -> position.compareTo(end) >= 0).isPresent())
        .map(source ->
            new CopiedAudioEndQuery(commandBeside(need.track(), next), source, need.subtitle()));
  }

  private CreateStreamSessionCommand commandBeside(
      ChosenTrack.Audio track, StreamSessionRegistration next) {
    var basis =
        FormatAttemptBasis.on(origin, playing)
            .chosenMedia(knownMedia())
            .formatFailureHistory(formatFailureHistory)
            .build();
    var planned = FormatAttemptPlanner.planForATrackSwitch(next, basis, track);
    return FormatAttemptPlanner.commandForATrackSwitchBeside(planned, basis, track);
  }

  // What direct play lacks starts whatever its end, because only HLS chooses an end.
  private Optional<MediaProbe> sourceOfAnHlsReplacementFor(ChosenTrack.Audio track) {
    return Optional.of(playing.streamSession())
        .filter(session -> session.delivery() instanceof StreamSessionFacts.Hls)
        .map(session -> session.mediaProbe().withSessionAudioTrackAt(track.trackPosition()));
  }

  /**
   * Why the switch cannot complete on {@code started}. A worker failure takes precedence over an
   * ended audio track, a missing subtitle track or a repeated output that already failed.
   */
  Optional<TrackSwitchError> whyItCannotComplete(
      @NonNull StartsBeside beside, @NonNull StreamSessionFacts started) {
    var stage = beside.stage();
    if (stage.failed()) {
      return Optional.of(new TrackSwitchError.StreamSessionFailed());
    }

    var replaced = StreamSessionOutput.of(playing.streamSession());
    var track = beside.trackSwitch().track();
    if (track instanceof ChosenTrack.Audio(_, var position, _)
        && !(replaced instanceof FailedFormatAttempt.DirectPlay())
        && (started.isFinishedResume() || knownMedia().ends().sourceEndedAtOrBefore(position))) {
      return Optional.of(new TrackSwitchError.AudioTrackEnded());
    }

    if (!origin.mediaPlayedBy(started).includesSubtitleOf(track)) {
      return Optional.of(new TrackSwitchError.TrackNotServed());
    }

    // The failure that the switch held back fails it too only when it plays the same output: the
    // same delivery or kind of copy.
    if (stage.heldBackFailure().isPresent() && StreamSessionOutput.of(started).equals(replaced)) {
      return Optional.of(new TrackSwitchError.StreamSessionFailed());
    }

    return Optional.empty();
  }

  private PlayedMedia media() {
    return origin.mediaPlayedBy(playing.streamSession());
  }

  private ChosenMedia knownMedia() {
    return chosenMedia.withTheEndFoundBy(playing.shortCopy());
  }
}
