package com.streamarr.server.domain.streaming;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    /**
     * The session's replacement audio tracks in stream order. Each one takes its name from the same
     * audio group as the renditions (ADR 0114), so no rendition shares it.
     */
    public List<ReplacementAudioTrack> replacementAudioTracks(@NonNull MediaProbe source) {
      var inStreamOrder = source.audioStreamsInStreamOrder();
      var names = audioGroupNames(source);
      return inStreamOrder.stream()
          .filter(this::isReplacementAudioTrack)
          .map(
              stream ->
                  ReplacementAudioTrack.builder()
                      .position(inStreamOrder.indexOf(stream))
                      .name(names.get(stream.index()).name())
                      .languageTag(RenditionLanguage.of(stream).map(RenditionLanguage::tag))
                      .mediaEnd(source.withSessionAudioStream(stream).mediaEnd())
                      .build())
          .toList();
    }

    /**
     * The name of each audio rendition and replacement audio track, by stream index: they share one
     * menu, so they share one set of names (ADR 0114).
     */
    public Map<Integer, RenditionName> audioGroupNames(@NonNull MediaProbe source) {
      var group =
          source.audioStreamsInStreamOrder().stream().filter(this::isInTheAudioGroup).toList();
      var names = RenditionNames.forAudioTracks(group.stream().map(this::renditionTrack).toList());
      var byStreamIndex = new HashMap<Integer, RenditionName>();
      for (var member = 0; member < group.size(); member++) {
        byStreamIndex.put(group.get(member).index(), names.get(member));
      }

      return Map.copyOf(byStreamIndex);
    }

    private boolean isInTheAudioGroup(StreamInfo stream) {
      return renditionOf(stream).isPresent() || isReplacementAudioTrack(stream);
    }

    private boolean isReplacementAudioTrack(StreamInfo stream) {
      return replacementAudioTrackStreamIndexes.contains(stream.index());
    }

    private Optional<AudioRendition> renditionOf(StreamInfo stream) {
      return renditions.stream()
          .filter(rendition -> rendition.streamIndex() == stream.index())
          .findFirst();
    }

    // A replacement audio track has no rendition, so nothing copies it.
    private AudioRenditionTrack renditionTrack(StreamInfo stream) {
      var copied =
          renditionOf(stream).filter(rendition -> rendition.decision().mode() == AudioMode.COPY);
      return AudioRenditionTrack.builder().stream(stream).copied(copied.isPresent()).build();
    }
  }
}
