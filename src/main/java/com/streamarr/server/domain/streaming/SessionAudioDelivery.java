package com.streamarr.server.domain.streaming;

import java.util.ArrayList;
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

  /** A playlist rendition and its position among all the audio tracks of the file. */
  record NamedAudioRendition(int trackPosition, @NonNull AudioRendition rendition) {}

  /**
   * One audio rendition for each delivered track, in stream order, and the stream index of the
   * default track. A replacement audio track plays as the default track of a new stream session. It
   * has no rendition here unless it is a copyable TrueHD or DTS track (ADR 0043).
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
      var names = groupNames(source).replacements();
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
     * The name of each audio rendition, by stream index. The renditions share one menu with the
     * replacement audio tracks, so they share one set of names (ADR 0114).
     */
    public Map<Integer, RenditionName> audioGroupNames(@NonNull MediaProbe source) {
      return groupNames(source).renditions();
    }

    Optional<NamedAudioRendition> named(@NonNull MediaProbe source, @NonNull String name) {
      var names = audioGroupNames(source);
      var tracks = source.audioStreamsInStreamOrder();
      for (var position = 0; position < tracks.size(); position++) {
        var track = tracks.get(position);
        var rendition = names.get(track.index());
        if (rendition != null && rendition.name().equals(name)) {
          return Optional.of(new NamedAudioRendition(position, renditionOf(track).orElseThrow()));
        }
      }

      return Optional.empty();
    }

    // A track with a rendition that is also listed for a replacement is two members of the group,
    // its rendition first.
    private GroupNames groupNames(MediaProbe source) {
      var members = new ArrayList<GroupMember>();
      for (var stream : source.audioStreamsInStreamOrder()) {
        renditionOf(stream)
            .ifPresent(rendition -> members.add(GroupMember.of(stream, rendition.decision())));
        if (isReplacementAudioTrack(stream)) {
          members.add(GroupMember.replacing(stream));
        }
      }

      var names = RenditionNames.forAudioTracks(members.stream().map(GroupMember::track).toList());
      var renditionNames = new HashMap<Integer, RenditionName>();
      var replacementNames = new HashMap<Integer, RenditionName>();
      for (var position = 0; position < members.size(); position++) {
        var member = members.get(position);
        var byStreamIndex = member.replacement() ? replacementNames : renditionNames;
        byStreamIndex.put(member.track().stream().index(), names.get(position));
      }

      return new GroupNames(Map.copyOf(renditionNames), Map.copyOf(replacementNames));
    }

    private boolean isReplacementAudioTrack(StreamInfo stream) {
      return replacementAudioTrackStreamIndexes.contains(stream.index());
    }

    private Optional<AudioRendition> renditionOf(StreamInfo stream) {
      return renditions.stream()
          .filter(rendition -> rendition.streamIndex() == stream.index())
          .findFirst();
    }

    private record GroupMember(AudioRenditionTrack track, boolean replacement) {

      static GroupMember of(StreamInfo stream, AudioDecision decision) {
        return new GroupMember(
            AudioRenditionTrack.builder().stream(stream)
                .copied(decision.mode() == AudioMode.COPY)
                .build(),
            false);
      }

      // This session plays no copy of a replacement audio track.
      static GroupMember replacing(StreamInfo stream) {
        return new GroupMember(
            AudioRenditionTrack.builder().stream(stream).copied(false).build(), true);
      }
    }

    private record GroupNames(
        Map<Integer, RenditionName> renditions, Map<Integer, RenditionName> replacements) {}
  }
}
