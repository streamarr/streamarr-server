package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * The source's tracks as {@code streamSession} plays them to the client. No {@code declaration}
 * remains once a stream request started the playback session again (ADR 0119).
 */
record PlayedMedia(
    @NonNull StreamSessionFacts streamSession,
    @NonNull Optional<ClientCapabilityDeclaration> declaration) {

  boolean includesSubtitleOf(@NonNull ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _) ->
          includesTheSubtitleTrackAt(trackPosition);
      case ChosenTrack.Audio _, ChosenTrack.Subtitle _ -> true;
    };
  }

  /**
   * The player shows and hides a text rendition itself, so a choice that the stream session already
   * plays changes only the track that later format attempts start on.
   */
  boolean shows(@NonNull SubtitleTrackChoice choice, @NonNull OptionalInt audioTrackPosition) {
    return switch (choice) {
      case SubtitleTrackChoice.Off _ ->
          videoAlreadySuits(subtitleTrackFor(choice, audioTrackPosition));
      case SubtitleTrackChoice.AtPosition(var position) -> includesTheSubtitleTrackAt(position);
      case SubtitleTrackChoice.LanguagePreferences _ -> false;
    };
  }

  // An image track plays drawn into the video, or in the client's subtitle layer while the video
  // carries no other track. A text track plays as a rendition of an HLS stream session that draws
  // no other track over it.
  private boolean includesTheSubtitleTrackAt(int trackPosition) {
    var probe = streamSession.mediaProbe();
    if (probe.burnedInSubtitleAt(trackPosition).isPresent()) {
      return videoAlreadySuits(probe.subtitleTrackAt(trackPosition));
    }

    return streamSession.delivery() instanceof StreamSessionFacts.Hls
        && streamSession.burnedInSubtitle().isEmpty()
        && streamSession.servesSubtitleTrackAt(trackPosition);
  }

  /** Whether the video carries {@code subtitle}, or no track where the client draws it itself. */
  boolean videoAlreadySuits(@NonNull Optional<StreamInfo> subtitle) {
    return streamSession.burnedInSubtitle().equals(burnedInBy(subtitle));
  }

  // The client's subtitle layer draws its formats itself, so the server burns in no such track
  // (ADR 0097).
  private Optional<BurnedInSubtitle> burnedInBy(Optional<StreamInfo> track) {
    return declaration.flatMap(declared -> track.flatMap(declared::burnedInSubtitleOf));
  }

  /**
   * The subtitle track that a stream session like this one would show for {@code choice} once it
   * plays the audio track at that position, as {@code SessionMediaChooser} chooses it.
   */
  Optional<StreamInfo> subtitleTrackFor(
      @NonNull SubtitleTrackChoice choice, @NonNull OptionalInt audioTrackPosition) {
    var probe = streamSession.mediaProbe();
    if (audioTrackPosition.isPresent()) {
      probe = probe.withSessionAudioTrackAt(audioTrackPosition.getAsInt());
    }

    var subtitles = streamSession.subtitles();
    return switch (choice) {
      case SubtitleTrackChoice.AtPosition(var position) -> probe.subtitleTrackAt(position);
      case SubtitleTrackChoice.Off _ ->
          SubtitleTrackChoice.forcedImageTrack(probe, subtitles.modeAfterOff());
      // A starting text rendition replaces the forced track.
      case SubtitleTrackChoice.LanguagePreferences _
          when subtitles.startingRendition().isPresent() ->
          Optional.<StreamInfo>empty();
      case SubtitleTrackChoice.LanguagePreferences _ ->
          SubtitleTrackChoice.forcedImageTrack(probe, subtitles.mode());
    };
  }

  /** What the audio track of {@code selection} needs while {@code subtitle} stays the choice. */
  AudioTrackNeed needOf(
      @NonNull SwitchPlaybackAudioTrackCommand.Selection selection,
      @NonNull Duration position,
      @NonNull SubtitleTrackChoice subtitle) {
    return switch (selection) {
      case SwitchPlaybackAudioTrackCommand.AtPosition(var trackPosition) ->
          needOfTheTrack(new ChosenTrack.Audio(trackPosition, position), subtitle);
      case SwitchPlaybackAudioTrackCommand.Rendition(var name) ->
          streamSession
              .audioRenditionNamed(name)
              .map(named -> {
                var track = new ChosenTrack.Audio(named.trackPosition(), position);
                return needOfTheRendition(
                    new AudioTrackNeed.AnotherRendition(track, Optional.of(named.rendition())),
                    subtitle);
              })
              .orElseGet(
                  () -> new AudioTrackNeed.Refused(new TrackSwitchError.AudioRenditionNotFound()));
    };
  }

  private AudioTrackNeed needOfTheTrack(ChosenTrack.Audio track, SubtitleTrackChoice subtitle) {
    var trackPosition = track.trackPosition();
    if (trackPosition < 0 || trackPosition >= streamSession.mediaProbe().audioStreams().size()) {
      return new AudioTrackNeed.Refused(new TrackSwitchError.AudioTrackNotInFile());
    }

    if (streamSession.delivery() instanceof StreamSessionFacts.DirectPlay(var playing)
        && playing.equals(OptionalInt.of(trackPosition))) {
      return new AudioTrackNeed.Nothing();
    }

    if (streamSession.delivery() instanceof StreamSessionFacts.DirectPlay
        || isAReplacementTrack(trackPosition)) {
      return anotherStreamSession(track, subtitle);
    }

    return needOfTheRendition(
        new AudioTrackNeed.AnotherRendition(track, Optional.empty()), subtitle);
  }

  private boolean isAReplacementTrack(int trackPosition) {
    return streamSession.replacementAudioTracks().stream()
        .anyMatch(candidate -> candidate.position() == trackPosition);
  }

  // The player switches renditions itself unless the forced image track burned into the video
  // changes.
  private AudioTrackNeed needOfTheRendition(
      AudioTrackNeed.AnotherRendition rendition, SubtitleTrackChoice subtitle) {
    var needed = anotherStreamSession(rendition.track(), subtitle);
    return videoAlreadySuits(needed.subtitle()) ? rendition : needed;
  }

  private AudioTrackNeed.AnotherStreamSession anotherStreamSession(
      ChosenTrack.Audio track, SubtitleTrackChoice subtitle) {
    return new AudioTrackNeed.AnotherStreamSession(
        track, subtitleTrackFor(subtitle, OptionalInt.of(track.trackPosition())));
  }

  /**
   * Why the stream session cannot play {@code track} itself, which only direct play names. Direct
   * play draws no text track. An encode names an image track's reason itself.
   */
  Optional<DecisionReason> whyDirectPlayLacks(@NonNull ChosenTrack track) {
    if (!(streamSession.delivery() instanceof StreamSessionFacts.DirectPlay)) {
      return Optional.empty();
    }

    return switch (track) {
      case ChosenTrack.Audio _ ->
          Optional.of(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE);
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _)
          when streamSession.mediaProbe().burnedInSubtitleAt(trackPosition).isEmpty() ->
          Optional.of(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
      case ChosenTrack.Subtitle _ -> Optional.empty();
    };
  }
}
