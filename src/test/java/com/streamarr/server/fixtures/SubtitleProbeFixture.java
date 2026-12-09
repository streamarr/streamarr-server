package com.streamarr.server.fixtures;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.ProbePublication;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.experimental.UtilityClass;

/** Stored probe outcomes whose streams a subtitle extraction reads. */
@UtilityClass
public class SubtitleProbeFixture {

  public static final StreamInfo VIDEO = StreamInfo.builder().index(0).codecType("video").build();

  public static StreamInfo subtitleStream(int index, String codec, String language) {
    return StreamInfo.builder()
        .index(index)
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.ofNullable(language))
        .build();
  }

  public static StreamInfo.StreamInfoBuilder audioStream(int index, String language) {
    return StreamInfo.builder()
        .index(index)
        .codecType("audio")
        .codec(Optional.of("aac"))
        .language(Optional.ofNullable(language));
  }

  /** A current, successful probe outcome of the snapshot that lists a video and these streams. */
  public static ProbePublication probedWith(
      UUID mediaFileId, SourceFileSnapshot snapshot, StreamInfo... streams) {
    return probed(mediaFileId, Stream.concat(Stream.of(VIDEO), Stream.of(streams)))
        .snapshot(snapshot)
        .build();
  }

  /** A current, successful probe outcome of the shared snapshot that lists these streams. */
  public static ProbePublication.ProbePublicationBuilder probedWithVideo(
      UUID mediaFileId, StreamInfo video, StreamInfo... streams) {
    return probed(mediaFileId, Stream.concat(Stream.of(video), Stream.of(streams)));
  }

  private static ProbePublication.ProbePublicationBuilder probed(
      UUID mediaFileId, Stream<StreamInfo> streams) {
    return ProbePublication.builder()
        .mediaFileId(mediaFileId)
        .snapshot(SubtitleExtractionFixture.SNAPSHOT)
        .probeVersion(ProbeVersion.CURRENT)
        .outcome(
            new ProbeOutcome.Success(
                ProbeContainer.builder().build(),
                streams.toList(),
                new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.NO_KEYFRAMES)));
  }

  /** A current probe outcome of the snapshot that failed. */
  public static ProbePublication probeFailed(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return ProbePublication.builder()
        .mediaFileId(mediaFileId)
        .snapshot(snapshot)
        .probeVersion(ProbeVersion.CURRENT)
        .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
        .build();
  }
}
