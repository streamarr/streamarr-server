package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioRenditionTrack;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.AudioTrackFormat;
import com.streamarr.server.domain.streaming.RenditionLanguage;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.RenditionNames;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;

/**
 * The tags of the audio renditions a stream session delivers (ADR 0043), one per delivered track,
 * in the order the session delivers them.
 */
final class AudioRenditionTags {

  private AudioRenditionTags() {}

  static List<AudioRenditionTag> of(
      @NonNull StreamSession session, @NonNull SessionAudioDelivery.Renditions renditions) {
    var delivered =
        renditions.renditions().stream()
            .map(rendition -> deliveredTrackOf(session, rendition))
            .toList();
    var names =
        RenditionNames.forAudioTracks(delivered.stream().map(DeliveredTrack::track).toList());

    var tags = new ArrayList<AudioRenditionTag>(delivered.size());
    for (int index = 0; index < delivered.size(); index++) {
      tags.add(tagOf(delivered.get(index), names.get(index), renditions.defaultTrackStreamIndex()));
    }

    return tags;
  }

  private record DeliveredTrack(
      @NonNull AudioRenditionTrack track, @NonNull AudioRendition rendition) {}

  private static DeliveredTrack deliveredTrackOf(StreamSession session, AudioRendition rendition) {
    var track =
        AudioRenditionTrack.builder().stream(streamOf(session, rendition.streamIndex()))
            .copied(rendition.decision().mode() == AudioMode.COPY)
            .build();
    return new DeliveredTrack(track, rendition);
  }

  private static StreamInfo streamOf(StreamSession session, int streamIndex) {
    return session.getMediaProbe().streams().stream()
        .filter(stream -> stream.index() == streamIndex)
        .findFirst()
        .orElseThrow();
  }

  // A music-and-effects rendition that is not the default track gets no automatic selection.
  private static AudioRenditionTag tagOf(
      DeliveredTrack delivered, RenditionName name, int defaultTrackStreamIndex) {
    var track = delivered.track();
    var stream = track.stream();
    var isDefaultTrack = delivered.rendition().streamIndex() == defaultTrackStreamIndex;

    return AudioRenditionTag.builder()
        .name(name.name())
        .languageTag(RenditionLanguage.of(stream).map(RenditionLanguage::tag))
        .defaultTrack(isDefaultTrack)
        .autoSelect(isDefaultTrack || !isMusicAndEffects(stream))
        .characteristics(name.characteristics())
        .channels(channelsOf(stream, track.copied(), delivered.rendition().decision().channels()))
        .streamIndex(delivered.rendition().streamIndex())
        .build();
  }

  // A copy of an E-AC-3 track with Dolby Atmos keeps its objects, which the 16/JOC channels name.
  private static String channelsOf(StreamInfo stream, boolean copied, int channels) {
    if (copied
        && AudioCodec.EAC3.probedName().equals(stream.codec().orElse(""))
        && AudioTrackFormat.carriesDolbyAtmos(stream)) {
      return "16/JOC";
    }

    return String.valueOf(channels);
  }

  private static boolean isMusicAndEffects(StreamInfo stream) {
    return stream.audioProperties().filter(AudioStreamProperties::cleanEffects).isPresent();
  }
}
