package com.streamarr.server.services.streaming.segment;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * An audio rendition whose count a copy's or an encoded variant's cost adds beside its video (ADR
 * 0043, 0054): its decision over the probe its cost reads, counted in target-duration segments.
 */
public record CountedAudioRendition(
    @NonNull MediaProbe probe,
    @NonNull AudioDecision decision,
    @NonNull Duration targetSegmentDuration) {

  /**
   * The renditions that a delivery holds, the default track's first, each over the session's probe
   * with its track as the session's audio; a multiplexed delivery holds the session's audio alone.
   */
  public static List<CountedAudioRendition> delivered(
      CountedAudioRendition sessionAudio, SessionAudioDelivery delivery) {
    return switch (delivery) {
      case SessionAudioDelivery.Multiplexed _ -> List.of(sessionAudio);
      case SessionAudioDelivery.Renditions renditions ->
          renditions.renditions().stream()
              .sorted(
                  Comparator.comparing(
                      rendition -> rendition.streamIndex() != renditions.defaultTrackStreamIndex()))
              .map(sessionAudio::as)
              .toList();
    };
  }

  /** The largest count among the renditions, zero for none (#503). */
  public static long largestCount(List<CountedAudioRendition> renditions) {
    return renditions.stream().mapToLong(CountedAudioRendition::count).max().orElse(0L);
  }

  /** Whether any of the renditions is a FLAC or ALAC encode, whose peak a variant adds (#503). */
  public static boolean anyLossless(List<CountedAudioRendition> renditions) {
    return renditions.stream().map(CountedAudioRendition::lossless).anyMatch(Optional::isPresent);
  }

  /** The count of an unmeasured FLAC or ALAC encode, empty for any other decision (#503). */
  public Optional<UnmeasuredLosslessCount> lossless() {
    return UnmeasuredLosslessCount.of(decision, targetSegmentDuration);
  }

  /** The bits per second the rendition counts beside unmeasured video (#503). */
  public long count() {
    return lossless().map(UnmeasuredLosslessCount::average).orElseGet(decision::countedBitrate);
  }

  // A rendition of a track that the probe does not list reads the probe as it is.
  private CountedAudioRendition as(AudioRendition rendition) {
    var track =
        probe.audioStreams().stream()
            .filter(stream -> stream.index() == rendition.streamIndex())
            .findFirst();
    return new CountedAudioRendition(
        track.map(probe::withSessionAudioStream).orElse(probe),
        rendition.decision(),
        targetSegmentDuration);
  }
}
