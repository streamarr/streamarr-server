package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.DecimalSeconds;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.EncodedVideoOutput;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.RenditionCharacteristic;
import com.streamarr.server.domain.streaming.RenditionLanguage;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoEncodeDecision;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.VideoStreamCopy;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.CountedAudioRendition;
import com.streamarr.server.services.streaming.segment.ExtinfDurations;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylist;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class HlsPlaylistService {

  private static final String AUDIO_GROUP_ID = "audio";
  private static final String SUBTITLES_GROUP_ID = "subs";
  private static final String GROUP_ID_ATTRIBUTE = ",GROUP-ID=\"";
  private static final String MEDIA_PLAYLIST_BEFORE_QUERY = "/stream.m3u8?";
  private static final int FRAME_RATE_DIGITS = 3;

  private static final String HEADER_TAG = "#EXTM3U\n";
  private static final String INDEPENDENT_SEGMENTS_TAG = "#EXT-X-INDEPENDENT-SEGMENTS\n";

  // RFC 8216 section 7: EXT-X-MAP in a playlist that is not I-frame-only needs version 6.
  private static final int PLAYLIST_VERSION = 6;

  // A WebVTT media playlist needs version 3, and carries no initialization segment.
  private static final int SUBTITLE_PLAYLIST_VERSION = 3;

  private final StreamingProperties properties;

  public String generateMultivariantPlaylist(StreamSession session, String token) {
    var query = StreamUrlQuery.of(session, token);
    var audio = session.getTranscodeDecision().defaultTrackAudio();
    var hasAudio = audio.mode() != AudioMode.NONE;
    var renditions = countedRenditions(session);

    var sb = new StringBuilder();
    sb.append(HEADER_TAG);
    if (isEveryVideoVariantKeyframeVerified(session)) {
      sb.append(INDEPENDENT_SEGMENTS_TAG);
    }

    appendStart(sb, session);
    if (hasAudio) {
      appendAudioRenditions(sb, session, query);
    }
    appendSubtitleRenditions(sb, session.getSubtitles().renditions(), query);

    // Only a copy runs without a ladder. It keeps the source's video bitrate, the displayed source
    // dimensions and, when it is known, the source's frame rate.
    if (session.getVariants().isEmpty()) {
      var probe = session.getMediaProbe();
      var size = probe.displayedSize();
      var codecs = codecs(copiedVideoCodecString(session), renditions);
      appendStreamInf(
          sb, copyBandwidth(probe, renditions), size.width(), size.height(), codecs, hasAudio);
      appendCopiedFrameRate(sb, probe);
      appendVideoRange(sb, session);
      appendSupplementalCodecs(sb, session);
      appendSubtitleGroupReference(sb, session);
      appendClosedCaptions(sb, session);
      sb.append("\n");
      sb.append("stream.m3u8?").append(query).append("\n");
      return sb.toString();
    }

    var largestCount = CountedAudioRendition.largestCount(renditions);
    var losslessPeak =
        largestPeakBesideLossless(
            renditions,
            () ->
                CopyMediaPlaylist.ofEncode(
                    session.getMediaProbe(), MediaSegmentTimelines.gridOf(session, properties)));
    for (var variant : session.getVariants()) {
      var bandwidth = encodedBandwidth(variant, largestCount, losslessPeak);
      var codecs = codecs(encodedVideoCodecString(session, variant), renditions);
      appendStreamInf(sb, bandwidth, variant.width(), variant.height(), codecs, hasAudio);
      appendFrameRate(sb, variant);
      appendVideoRange(sb, session);
      appendSubtitleGroupReference(sb, session);
      appendClosedCaptions(sb, session);
      sb.append("\n");
      sb.append(variant.label()).append(MEDIA_PLAYLIST_BEFORE_QUERY).append(query).append("\n");
    }

    return sb.toString();
  }

  // Every variant's cost holds the largest of the renditions that the session delivers (ADR 0043).
  private List<CountedAudioRendition> countedRenditions(StreamSession session) {
    var decision = session.getTranscodeDecision();
    return CountedAudioRendition.delivered(
        new CountedAudioRendition(
            session.getMediaProbe(), decision.audioDecision(), properties.targetSegmentDuration()),
        decision.audioDelivery());
  }

  // RFC 8216bis section 4.4.2.2: the player starts at the start position, in the segment that holds
  // it, and renders nothing that presents before it. The multivariant playlist carries the tag, so
  // no media playlist repeats it.
  private static void appendStart(StringBuilder sb, StreamSession session) {
    session
        .getStartPosition()
        .ifPresent(start ->
            sb.append("#EXT-X-START:TIME-OFFSET=")
                .append(DecimalSeconds.of(start).stripTrailingZeros().toPlainString())
                .append(",PRECISE=YES\n"));
  }

  // An encoded variant adds headroom to its average (ADR 0054), or beside a FLAC or ALAC encode to
  // its video alone (#503).
  private static Bandwidth encodedBandwidth(
      QualityVariant variant, long largestCount, OptionalLong losslessPeak) {
    var average = variant.averageBandwidth(largestCount);
    if (losslessPeak.isEmpty()) {
      return Bandwidth.withHeadroom(average);
    }

    return Bandwidth.besideLossless(variant.videoBitrate(), losslessPeak.getAsLong(), average);
  }

  // A measured copy advertises its measured peak. An unmeasured copy, like an encoded variant, adds
  // headroom to its average, or beside a FLAC or ALAC encode to the copy without its audio (#503).
  private Bandwidth copyBandwidth(MediaProbe probe, List<CountedAudioRendition> renditions) {
    var playlist = CopyMediaPlaylist.of(probe, properties);
    var average = VideoCopyBandwidth.averageBandwidthOfRenditions(renditions, playlist);
    var peak = VideoCopyBandwidth.peakBandwidthOfRenditions(renditions, playlist);
    if (peak.isPresent()) {
      return new Bandwidth(peak.getAsLong(), average);
    }

    if (!CountedAudioRendition.anyLossless(renditions)) {
      return Bandwidth.withHeadroom(average);
    }

    var losslessPeak =
        renditions.stream().mapToLong(rendition -> peakInCopy(rendition, playlist)).max();
    var withoutAudio = VideoCopyBandwidth.averageBandwidth(probe, AudioDecision.none(), playlist);
    return Bandwidth.besideLossless(withoutAudio, losslessPeak.orElseThrow(), average);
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

    var withHeadroom = Bandwidth.withHeadroom(rendition.count()).peak();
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

    var counted = Bandwidth.withHeadroom(rendition.count()).peak();
    var share =
        Bandwidth.withHeadroom(VideoCopyBandwidth.copiedAudioShare(rendition, playlist)).peak();
    return Math.max(
        VideoCopyBandwidth.copiedAudioPeak(rendition.probe(), playlist).orElse(counted), share);
  }

  // RFC 8216 section 4.3.4.2: CODECS lists the format of every rendition that the variant
  // references, so it lists each audio rendition's codec string once, the default track's first.
  private static String codecs(String videoCodecString, List<CountedAudioRendition> renditions) {
    return Stream.concat(
            Stream.of(videoCodecString),
            renditions.stream().map(rendition -> rendition.decision().hlsCodecString()))
        .filter(codecString -> !codecString.isEmpty())
        .distinct()
        .collect(Collectors.joining(","));
  }

  // An encoded variant advertises the codec string that its job attempts force.
  private static String encodedVideoCodecString(StreamSession session, QualityVariant variant) {
    var decision = session.getTranscodeDecision();
    return VideoEncodeDecision.of(
            EncodedVideoOutput.builder()
                .codecFamily(decision.videoCodecFamily())
                .width(variant.width())
                .height(variant.height())
                .frameRate(variant.frameRate())
                .bitrate(variant.videoBitrate())
                .format(decision.videoEncodeFormat())
                .build())
        .codecString();
  }

  // A copy advertises the codec string of the sample entry that it carries.
  private static String copiedVideoCodecString(StreamSession session) {
    return session.getTranscodeDecision().copyCodecString().orElseThrow();
  }

  // ADR 0037: the tag is true only for a variant whose chosen encoder is keyframe-verified. A
  // stream copy chooses no encoder.
  private static boolean isKeyframeVerified(StreamSession session, String variantLabel) {
    return session
        .getVariantEncoder(variantLabel)
        .map(chosen -> chosen.encoder().keyframeVerified())
        .orElse(false);
  }

  private static boolean isEveryVideoVariantKeyframeVerified(StreamSession session) {
    if (session.getVariants().isEmpty()) {
      return isKeyframeVerified(session, StreamSession.defaultVariant());
    }

    return session.getVariants().stream()
        .allMatch(variant -> isKeyframeVerified(session, variant.label()));
  }

  private void appendAudioRenditions(StringBuilder sb, StreamSession session, String query) {
    var decision = session.getTranscodeDecision();
    switch (decision.audioDelivery()) {
      case SessionAudioDelivery.Multiplexed _ -> appendMultiplexedAudioRendition(sb, session);
      case SessionAudioDelivery.Renditions renditions ->
          AudioRenditionTags.of(session, renditions)
              .forEach(tag -> appendAudioRenditionTag(sb, tag, query));
    }
  }

  private static void appendMultiplexedAudioRendition(StringBuilder sb, StreamSession session) {
    var channels = session.getTranscodeDecision().defaultTrackAudio().channels();
    sb.append("#EXT-X-MEDIA:");
    sb.append("TYPE=AUDIO");
    sb.append(GROUP_ID_ATTRIBUTE).append(AUDIO_GROUP_ID).append("\"");
    sb.append(",NAME=\"Audio\"");
    appendLanguage(
        sb,
        session
            .getMediaProbe()
            .sessionAudioStream()
            .flatMap(RenditionLanguage::of)
            .map(RenditionLanguage::tag));
    sb.append(",DEFAULT=YES");
    sb.append(",AUTOSELECT=YES");
    sb.append(",CHANNELS=\"").append(channels).append("\"");
    sb.append("\n");
  }

  private static void appendLanguage(StringBuilder sb, Optional<String> languageTag) {
    languageTag.ifPresent(tag -> sb.append(",LANGUAGE=\"").append(tag).append("\""));
  }

  private static void appendAudioRenditionTag(
      StringBuilder sb, AudioRenditionTag tag, String query) {
    sb.append("#EXT-X-MEDIA:");
    sb.append("TYPE=AUDIO");
    sb.append(GROUP_ID_ATTRIBUTE).append(AUDIO_GROUP_ID).append("\"");
    sb.append(",NAME=\"").append(tag.name()).append("\"");
    appendLanguage(sb, tag.languageTag());
    if (tag.defaultTrack()) {
      sb.append(",DEFAULT=YES");
    }

    sb.append(",AUTOSELECT=").append(tag.autoSelect() ? "YES" : "NO");
    appendCharacteristics(sb, tag.characteristics());
    sb.append(",CHANNELS=\"").append(tag.channels()).append("\"");
    sb.append(",URI=\"audio/")
        .append(tag.streamIndex())
        .append(MEDIA_PLAYLIST_BEFORE_QUERY)
        .append(query)
        .append("\"");
    sb.append("\n");
  }

  private static void appendSubtitleRenditions(
      StringBuilder sb, List<SubtitleRendition> renditions, String query) {
    for (var rendition : renditions) {
      appendSubtitleRendition(sb, rendition, query);
    }
  }

  // No rendition carries DEFAULT=YES, which RFC 8216 allows only with AUTOSELECT=YES; a client
  // finds the starting rendition by the stream session's name and language.
  private static void appendSubtitleRendition(
      StringBuilder sb, SubtitleRendition rendition, String query) {
    sb.append("#EXT-X-MEDIA:TYPE=SUBTITLES");
    sb.append(GROUP_ID_ATTRIBUTE).append(SUBTITLES_GROUP_ID).append("\"");
    sb.append(",NAME=\"").append(rendition.name().name()).append("\"");
    appendLanguage(sb, rendition.languageTag());
    if (rendition.forced()) {
      sb.append(",FORCED=YES");
      sb.append(",AUTOSELECT=YES");
    } else {
      sb.append(",AUTOSELECT=NO");
    }

    appendCharacteristics(sb, rendition.name().characteristics());
    sb.append(",URI=\"subtitles/")
        .append(rendition.trackNumber())
        .append(MEDIA_PLAYLIST_BEFORE_QUERY)
        .append(query)
        .append("\"");
    sb.append("\n");
  }

  // The identifiers follow the enum's declaration order, whatever the set's order.
  private static void appendCharacteristics(
      StringBuilder sb, Set<RenditionCharacteristic> characteristics) {
    if (characteristics.isEmpty()) {
      return;
    }

    sb.append(",CHARACTERISTICS=\"");
    sb.append(
        Arrays.stream(RenditionCharacteristic.values())
            .filter(characteristics::contains)
            .map(RenditionCharacteristic::identifier)
            .collect(Collectors.joining(",")));
    sb.append("\"");
  }

  private static void appendSubtitleGroupReference(StringBuilder sb, StreamSession session) {
    if (!session.getSubtitles().renditions().isEmpty()) {
      sb.append(",SUBTITLES=\"").append(SUBTITLES_GROUP_ID).append("\"");
    }
  }

  // A copy and a libx264 or libx265 encode keep the video's caption data, which a player would list
  // beside the WebVTT rendition. RFC 8216 section 4.3.4.2 then requires NONE on every variant.
  private static void appendClosedCaptions(StringBuilder sb, StreamSession session) {
    if (session.getSubtitles().servesVideoStreamCaptions()) {
      sb.append(",CLOSED-CAPTIONS=NONE");
    }
  }

  /** A variant's BANDWIDTH and AVERAGE-BANDWIDTH (RFC 8216 §4.3.4.2). */
  private record Bandwidth(long peak, long average) {

    // RFC 8216 §4.3.4.2: BANDWIDTH is the peak segment bit rate, AVERAGE-BANDWIDTH the average. An
    // encoded variant or an unmeasured copy knows only an average, so BANDWIDTH adds headroom for
    // container overhead and rate variation (ADR 0044).
    private static final int PEAK_HEADROOM_PERCENT = 20;

    static Bandwidth withHeadroom(long average) {
      return new Bandwidth(average + average * PEAK_HEADROOM_PERCENT / 100, average);
    }

    // A lossless encode has no target bitrate, so the variant adds the headroom to the average
    // without the audio and then the largest rendition's own peak (#503).
    static Bandwidth besideLossless(long averageWithoutAudio, long audioPeak, long average) {
      return new Bandwidth(withHeadroom(averageWithoutAudio).peak() + audioPeak, average);
    }
  }

  private void appendStreamInf(
      StringBuilder sb,
      Bandwidth bandwidth,
      int width,
      int height,
      String codecs,
      boolean hasAudio) {
    sb.append("#EXT-X-STREAM-INF:");
    sb.append("BANDWIDTH=").append(bandwidth.peak());
    sb.append(",AVERAGE-BANDWIDTH=").append(bandwidth.average());
    sb.append(",RESOLUTION=").append(width).append("x").append(height);
    sb.append(",CODECS=\"").append(codecs).append("\"");
    if (hasAudio) {
      sb.append(",AUDIO=\"").append(AUDIO_GROUP_ID).append("\"");
    }
  }

  // RFC 8216 section 4.3.4.2 gives FRAME-RATE as the maximum rate, to three decimals. An encoded
  // variant runs at its own frame rate.
  private static void appendFrameRate(StringBuilder sb, QualityVariant variant) {
    var frameRate = variant.frameRate();
    appendFrameRate(
        sb,
        BigDecimal.valueOf(frameRate.numerator())
            .divide(
                BigDecimal.valueOf(frameRate.denominator()),
                FRAME_RATE_DIGITS,
                RoundingMode.HALF_UP));
  }

  // A copy writes the rate its copy match checks: the stored maximum frame rate, else the copied
  // rate. Without either it writes none, even for PQ or HLG: no encode can replace it (#446), and
  // players other than AVPlayer may play it (ADR 0013).
  private static void appendCopiedFrameRate(StringBuilder sb, MediaProbe probe) {
    var frameRate =
        VideoStreamCopy.of(probe)
            .map(VideoStreamCopy::highestFrameRate)
            .orElseGet(OptionalDouble::empty);
    if (frameRate.isEmpty()) {
      return;
    }

    appendFrameRate(
        sb,
        BigDecimal.valueOf(frameRate.getAsDouble())
            .setScale(FRAME_RATE_DIGITS, RoundingMode.HALF_UP));
  }

  private static void appendFrameRate(StringBuilder sb, BigDecimal frameRate) {
    sb.append(",FRAME-RATE=").append(frameRate.toPlainString());
  }

  // The playlist announces the planned output's range (ADR 0013). A copy that keeps Dolby Vision
  // under an SDR compatible base declares its SDR base layer explicitly and announces no Dolby
  // Vision (ADR 0036). Every other SDR output announces none, which HLS reads as SDR.
  private static void appendVideoRange(StringBuilder sb, StreamSession session) {
    var decision = session.getTranscodeDecision();
    var range = decision.videoRange();
    if (range != VideoRange.SDR) {
      sb.append(",VIDEO-RANGE=").append(range.name());
      return;
    }

    var keepsDolbyVision =
        decision.plannedVideoOutput() instanceof PlannedVideoOutput.StreamCopy copy
            && copy.dynamicRange().dolbyVision() instanceof DolbyVision.Present;
    if (keepsDolbyVision) {
      sb.append(",VIDEO-RANGE=SDR");
    }
  }

  // A copy that keeps Dolby Vision on a PQ or HLG base announces the Dolby Vision beside its base
  // sample entry's CODECS, at the decision's level (ADR 0013).
  private static void appendSupplementalCodecs(StringBuilder sb, StreamSession session) {
    session
        .getTranscodeDecision()
        .videoDolbyVisionOutput()
        .flatMap(DolbyVisionOutput::supplementalCodecs)
        .ifPresent(codecs -> sb.append(",SUPPLEMENTAL-CODECS=\"").append(codecs).append("\""));
  }

  /**
   * A subtitle rendition's media playlist: one WebVTT segment for each media segment of the stream
   * session, with the same {@code EXTINF} durations as its video, and no initialization segment.
   */
  public String generateSubtitlePlaylist(StreamSession session, String token) {
    var timeline = MediaSegmentTimelines.of(session, properties);
    var extinfDurations = ExtinfDurations.of(timeline);

    var sb = new StringBuilder();
    sb.append(HEADER_TAG);
    sb.append("#EXT-X-VERSION:").append(SUBTITLE_PLAYLIST_VERSION).append("\n");
    sb.append("#EXT-X-TARGETDURATION:")
        .append(ExtinfDurations.targetDurationSeconds(timeline, extinfDurations))
        .append("\n");
    sb.append("#EXT-X-MEDIA-SEQUENCE:0\n");
    sb.append("#EXT-X-PLAYLIST-TYPE:VOD\n");
    appendExtinfSegments(
        sb,
        extinfDurations,
        StreamUrlQuery.of(session, token),
        HlsPlaylistService::subtitleSegmentName);
    sb.append("#EXT-X-ENDLIST\n");

    return sb.toString();
  }

  private static String subtitleSegmentName(int index) {
    return "segment" + index + ".vtt";
  }

  // The video playlist and the subtitle playlist list the same media segments, each under its own
  // segment name, so both share this loop.
  private static void appendExtinfSegments(
      StringBuilder sb,
      List<BigDecimal> extinfDurations,
      String query,
      IntFunction<String> segmentNames) {
    for (int i = 0; i < extinfDurations.size(); i++) {
      sb.append("#EXTINF:").append(extinfDurations.get(i).toPlainString()).append(",\n");
      sb.append(segmentNames.apply(i)).append("?").append(query).append("\n");
    }
  }

  /**
   * The playlist covers the full media duration on an absolute timeline from zero, so player
   * position and duration match real media time.
   */
  public String generateMediaPlaylist(StreamSession session, String variantLabel, String token) {
    var sb = new StringBuilder();
    sb.append(HEADER_TAG);
    appendPlaylistVersion(sb);
    if (isKeyframeVerified(session, variantLabel)
        && !isEveryVideoVariantKeyframeVerified(session)) {
      sb.append(INDEPENDENT_SEGMENTS_TAG);
    }

    appendMediaPlaylistBody(sb, session, token);

    return sb.toString();
  }

  /**
   * The media playlist of one audio rendition: the stream session's segment list behind the
   * rendition's initialization segment (ADR 0043).
   */
  public String generateAudioRenditionPlaylist(StreamSession session, String token) {
    var sb = new StringBuilder();
    sb.append(HEADER_TAG);
    appendPlaylistVersion(sb);
    appendMediaPlaylistBody(sb, session, token);

    return sb.toString();
  }

  private static void appendPlaylistVersion(StringBuilder sb) {
    sb.append("#EXT-X-VERSION:").append(PLAYLIST_VERSION).append("\n");
  }

  private void appendMediaPlaylistBody(StringBuilder sb, StreamSession session, String token) {
    var query = StreamUrlQuery.of(session, token);
    var timeline = MediaSegmentTimelines.of(session, properties);
    var extinfDurations = ExtinfDurations.of(timeline);

    sb.append("#EXT-X-TARGETDURATION:")
        .append(ExtinfDurations.targetDurationSeconds(timeline, extinfDurations))
        .append("\n");
    sb.append("#EXT-X-MEDIA-SEQUENCE:0\n");
    sb.append("#EXT-X-PLAYLIST-TYPE:VOD\n");
    sb.append("#EXT-X-MAP:URI=\"")
        .append(SegmentNames.INITIALIZATION_SEGMENT_NAME)
        .append("?")
        .append(query)
        .append("\"\n");

    appendExtinfSegments(sb, extinfDurations, query, SegmentNames::mediaSegmentName);

    sb.append("#EXT-X-ENDLIST\n");
  }
}
