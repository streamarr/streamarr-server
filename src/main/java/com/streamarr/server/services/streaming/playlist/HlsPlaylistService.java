package com.streamarr.server.services.streaming.playlist;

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
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoEncodeDecision;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.VideoStreamCopy;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.ExtinfDurations;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.IntFunction;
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
  private final UploadBudget uploadBudget;

  public String generateMultivariantPlaylist(StreamSession session, String token) {
    var query = StreamUrlQuery.of(session, token);

    var sb = new StringBuilder();
    sb.append(HEADER_TAG);
    if (isEveryVideoVariantKeyframeVerified(session)) {
      sb.append(INDEPENDENT_SEGMENTS_TAG);
    }

    appendStart(sb, session);
    if (hasAudio(session)) {
      appendAudioRenditions(sb, session, query);
    }
    appendSubtitleRenditions(sb, session.getSubtitles().renditions(), query);

    // A copy that the playlist lists comes first, so the player starts on it. Its encoded lower
    // variants follow (ADR 0050).
    var withheld = uploadBudget.withholdFromPlaylist(session);
    if (session.listsDefaultVariant() && !withheld.contains(StreamSession.defaultVariant())) {
      appendCopyEntry(sb, session, query);
    }

    session.getVariants().stream()
        .filter(variant -> !withheld.contains(variant.label()))
        .forEach(variant -> appendEncodedEntry(sb, session, variant, query));
    return sb.toString();
  }

  private static boolean hasAudio(StreamSession session) {
    return session.getTranscodeDecision().defaultTrackAudio().mode() != AudioMode.NONE;
  }

  // A copy keeps the source's video bitrate, the displayed source dimensions and, when it is
  // known, the source's frame rate.
  private void appendCopyEntry(StringBuilder sb, StreamSession session, String query) {
    var probe = session.getMediaProbe();
    var size = probe.displayedSize();
    appendStreamInf(sb, VariantBandwidth.ofCopy(session, properties), size.width(), size.height());
    appendCodecs(sb, session, copiedVideoCodecString(session));
    appendAudioGroupReference(sb, session);
    appendCopiedFrameRate(sb, probe);
    appendVideoRange(sb, session.getTranscodeDecision());
    appendSupplementalCodecs(sb, session);
    appendSubtitleGroupReference(sb, session);
    appendClosedCaptions(sb, session);
    sb.append("\n");
    sb.append("stream.m3u8?").append(query).append("\n");
  }

  private void appendEncodedEntry(
      StringBuilder sb, StreamSession session, QualityVariant variant, String query) {
    var decision = session.decisionOf(variant.label());
    var bandwidth = VariantBandwidth.ofEncoded(session, variant, properties);
    appendStreamInf(sb, bandwidth, variant.width(), variant.height());
    appendCodecs(sb, session, encodedVideoCodecString(decision, variant));
    appendAudioGroupReference(sb, session);
    appendFrameRate(sb, variant);
    appendVideoRange(sb, decision);
    appendSubtitleGroupReference(sb, session);
    appendClosedCaptions(sb, session);
    sb.append("\n");
    sb.append(variant.label()).append(MEDIA_PLAYLIST_BEFORE_QUERY).append(query).append("\n");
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

  // RFC 8216 section 4.3.4.2: CODECS lists the format of every rendition that the variant
  // references, so it lists each audio rendition's codec string once, the default track's first.
  private void appendCodecs(StringBuilder sb, StreamSession session, String videoCodecString) {
    var codecs =
        Stream.concat(
                Stream.of(videoCodecString),
                VariantBandwidth.countedRenditions(session, properties).stream()
                    .map(rendition -> rendition.decision().hlsCodecString()))
            .filter(codecString -> !codecString.isEmpty())
            .distinct()
            .collect(Collectors.joining(","));
    sb.append(",CODECS=\"").append(codecs).append("\"");
  }

  private static void appendAudioGroupReference(StringBuilder sb, StreamSession session) {
    if (hasAudio(session)) {
      sb.append(",AUDIO=\"").append(AUDIO_GROUP_ID).append("\"");
    }
  }

  // An encoded variant advertises the codec string that its job attempts force.
  private static String encodedVideoCodecString(
      TranscodeDecision decision, QualityVariant variant) {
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
    if (session.listsDefaultVariant()
        && !isKeyframeVerified(session, StreamSession.defaultVariant())) {
      return false;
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

  private static void appendStreamInf(
      StringBuilder sb, VariantBandwidth bandwidth, int width, int height) {
    sb.append("#EXT-X-STREAM-INF:");
    sb.append("BANDWIDTH=").append(bandwidth.peak());
    sb.append(",AVERAGE-BANDWIDTH=").append(bandwidth.average());
    sb.append(",RESOLUTION=").append(width).append("x").append(height);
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
  private static void appendVideoRange(StringBuilder sb, TranscodeDecision decision) {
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
