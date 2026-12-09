package com.streamarr.server.domain.streaming;

import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * How a stream session delivers its audio. Multiplexed variants carry the default track's audio
 * beside their video. With renditions, every variant carries video alone, and each audio track that
 * the session delivers is its own audio rendition in one group (ADR 0043).
 */
public sealed interface SessionAudioDelivery {

  /**
   * Every variant multiplexes the session's audio decision, the default track's, with its video.
   */
  record Multiplexed() implements SessionAudioDelivery {}

  /**
   * One audio rendition for each delivered track, in stream order, and the stream index of the
   * default track. A replacement audio track gets no rendition: it plays only as the default track
   * of a new stream session (ADR 0043).
   */
  @Builder
  record Renditions(
      int defaultTrackStreamIndex,
      @NonNull List<AudioRendition> renditions,
      @NonNull List<Integer> replacementAudioTrackStreamIndexes)
      implements SessionAudioDelivery {

    public Renditions {
      renditions = List.copyOf(renditions);
      replacementAudioTrackStreamIndexes = List.copyOf(replacementAudioTrackStreamIndexes);
    }

    /** The decision of the rendition that plays as the default track. */
    public AudioDecision defaultTrackDecision() {
      return renditions.stream()
          .filter(rendition -> rendition.streamIndex() == defaultTrackStreamIndex)
          .map(AudioRendition::decision)
          .findFirst()
          .orElseThrow();
    }

    /** True when any delivered track's rendition encodes its audio. */
    public boolean encodesAnyTrack() {
      return renditions.stream()
          .anyMatch(rendition -> rendition.decision().mode() == AudioMode.TRANSCODE);
    }
  }
}
