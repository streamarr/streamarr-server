package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.segment.CountedAudioRendition;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.experimental.UtilityClass;

/**
 * Stream copy media playlists whose segment {@code N} opens at the keyframe at index {@code N}, so
 * that each segment holds one keyframe interval, on grid slots as long as the target duration.
 */
@UtilityClass
public class CopyMediaPlaylistFixture {

  public static final CopyMediaPlaylist UNKNOWN = CopyMediaPlaylist.UNKNOWN;

  public static CountedAudioRendition unmeasuredAudioBesideMeasuredVideo() {
    var measured =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(12))
            .keyframeMillis(List.of(0L, 6_000L))
            .videoBytes(List.of(4_500_000L, 4_500_000L))
            .build()
            .probeFrom(
                StreamSessionFixture.defaultProbeBuilder()
                    .bitrate(0L)
                    .audioCodec("flac")
                    .audioBitrate(OptionalLong.empty()));
    var video = measured.streams().getFirst().toBuilder().bitrate(OptionalLong.empty()).build();
    var copied =
        ProbeFixture.audioStreamBuilder("flac").index(1).bitrate(OptionalLong.empty()).build();
    var encoded = ProbeFixture.audioStreamBuilder("pcm_s16le").index(2).build();
    var probe = measured.toBuilder().streams(List.of(video, copied, encoded)).build();
    var copyDecision =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec("flac")
            .channels(2)
            .bitrate(384_000L)
            .sourceCodecString(Optional.of("flac"))
            .build();
    return new CountedAudioRendition(probe, copyDecision, Duration.ofSeconds(6));
  }

  // The segments start on the plain grid, in whole seconds.
  private static final Fraction WHOLE_SECONDS = new Fraction(1, 1);

  /** Segments that last these EXTINF durations, under this EXT-X-TARGETDURATION. */
  static CopyMediaPlaylist listing(int targetDurationSeconds, String... extinfSeconds) {
    return listing(targetDurationSeconds, List.of(extinfSeconds));
  }

  /** This many segments of the same EXTINF duration, which is also the target duration. */
  public static CopyMediaPlaylist evenlyListing(int segmentCount, String extinfSeconds) {
    return listing(
        new BigDecimal(extinfSeconds).intValue(), Collections.nCopies(segmentCount, extinfSeconds));
  }

  private static CopyMediaPlaylist listing(int targetDurationSeconds, List<String> extinfSeconds) {
    var segments = new ArrayList<CopyMediaPlaylist.Segment>();
    for (var index = 0; index < extinfSeconds.size(); index++) {
      segments.add(
          CopyMediaPlaylist.Segment.builder()
              .openingKeyframeIndex(index)
              .startTicks((long) index * targetDurationSeconds)
              .extinfSeconds(new BigDecimal(extinfSeconds.get(index)))
              .build());
    }

    return new CopyMediaPlaylist(segments, targetDurationSeconds, WHOLE_SECONDS);
  }
}
