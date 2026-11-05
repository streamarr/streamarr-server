package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.CountedAudioRendition;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylist;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Supplier;
import lombok.NonNull;

/** A variant's BANDWIDTH and AVERAGE-BANDWIDTH in the multivariant playlist (RFC 8216 §4.3.4.2). */
record VariantBandwidth(long peak, long average) {

  // RFC 8216 §4.3.4.2: BANDWIDTH is the peak segment bit rate, AVERAGE-BANDWIDTH the average. An
  // encoded variant or an unmeasured copy knows only an average, so BANDWIDTH adds headroom for
  // container overhead and rate variation (ADR 0044).
  private static final int PEAK_HEADROOM_PERCENT = 20;

  /**
   * An encoded variant adds headroom to its average (ADR 0054), or beside a FLAC or ALAC encode to
   * its video alone (#503).
   */
  static VariantBandwidth ofEncoded(
      @NonNull StreamSession session,
      @NonNull QualityVariant variant,
      @NonNull StreamingProperties properties) {
    var renditions = countedRenditions(session, properties);
    var average = variant.averageBandwidth(CountedAudioRendition.largestCount(renditions));
    var losslessPeak =
        largestPeakBesideLossless(
            renditions,
            () ->
                CopyMediaPlaylist.ofEncode(
                    session.getMediaProbe(), MediaSegmentTimelines.gridOf(session, properties)));
    if (losslessPeak.isEmpty()) {
      return withHeadroom(average);
    }

    return besideLossless(variant.videoBitrate(), losslessPeak.getAsLong(), average);
  }

  /**
   * A measured copy advertises its measured peak. An unmeasured copy, like an encoded variant, adds
   * headroom to its average, or beside a FLAC or ALAC encode to the copy without its audio (#503).
   */
  static VariantBandwidth ofCopy(
      @NonNull StreamSession session, @NonNull StreamingProperties properties) {
    var probe = session.getMediaProbe();
    var renditions = countedRenditions(session, properties);
    var playlist = CopyMediaPlaylist.of(probe, properties);
    var average = VideoCopyBandwidth.averageBandwidthOfRenditions(renditions, playlist);
    var peak = VideoCopyBandwidth.peakBandwidthOfRenditions(renditions, playlist);
    if (peak.isPresent()) {
      return new VariantBandwidth(peak.getAsLong(), average);
    }

    if (!CountedAudioRendition.anyLossless(renditions)) {
      return withHeadroom(average);
    }

    var losslessPeak =
        renditions.stream().mapToLong(rendition -> peakInCopy(rendition, playlist)).max();
    var withoutAudio = VideoCopyBandwidth.averageBandwidth(probe, AudioDecision.none(), playlist);
    return besideLossless(withoutAudio, losslessPeak.orElseThrow(), average);
  }

  /** Every variant's cost holds the largest of the renditions the session delivers (ADR 0043). */
  static List<CountedAudioRendition> countedRenditions(
      @NonNull StreamSession session, @NonNull StreamingProperties properties) {
    var decision = session.getTranscodeDecision();
    return CountedAudioRendition.delivered(
        new CountedAudioRendition(
            session.getMediaProbe(), decision.audioDecision(), properties.targetSegmentDuration()),
        decision.audioDelivery());
  }

  private static VariantBandwidth withHeadroom(long average) {
    return new VariantBandwidth(average + average * PEAK_HEADROOM_PERCENT / 100, average);
  }

  // A lossless encode has no target bitrate, so the variant adds the headroom to the average
  // without the audio and then the largest rendition's own peak (#503).
  private static VariantBandwidth besideLossless(
      long averageWithoutAudio, long audioPeak, long average) {
    return new VariantBandwidth(withHeadroom(averageWithoutAudio).peak() + audioPeak, average);
  }

  // The largest rendition peak that a variant adds beside a FLAC or ALAC encode, empty without one
  // (#503). A copied rendition's measured peak reads the encode's segments, which it lists.
  private static OptionalLong largestPeakBesideLossless(
      List<CountedAudioRendition> renditions, Supplier<CopyMediaPlaylist> copyPlaylist) {
    if (!CountedAudioRendition.anyLossless(renditions)) {
      return OptionalLong.empty();
    }

    var playlist = copyPlaylist.get();
    return renditions.stream().mapToLong(rendition -> peakOf(rendition, playlist)).max();
  }

  // Outside a measured copy a rendition peaks at a lossless encode's largest frames, or else at its
  // count with headroom, which keeps a variant's peak above its average; a copied track's measured
  // peak raises that floor (#503).
  private static long peakOf(CountedAudioRendition rendition, CopyMediaPlaylist playlist) {
    var lossless = rendition.lossless();
    if (lossless.isPresent()) {
      return lossless.get().peak();
    }

    var withHeadroom = withHeadroom(rendition.count()).peak();
    if (rendition.decision().mode() != AudioMode.COPY) {
      return withHeadroom;
    }

    return Math.max(
        VideoCopyBandwidth.copiedAudioPeak(rendition.probe(), playlist).orElse(0L), withHeadroom);
  }

  // A copied track peaks at no less than its share of the copy's average with headroom, because
  // that average counts the track at its share, so the variant's peak never falls below its
  // average (#503).
  private static long peakInCopy(CountedAudioRendition rendition, CopyMediaPlaylist playlist) {
    if (rendition.decision().mode() != AudioMode.COPY) {
      return peakOf(rendition, playlist);
    }

    var counted = withHeadroom(rendition.count()).peak();
    var share = withHeadroom(VideoCopyBandwidth.copiedAudioShare(rendition, playlist)).peak();
    return Math.max(
        VideoCopyBandwidth.copiedAudioPeak(rendition.probe(), playlist).orElse(counted), share);
  }
}
