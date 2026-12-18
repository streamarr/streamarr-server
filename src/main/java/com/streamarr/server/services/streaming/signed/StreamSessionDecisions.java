package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.properties.StreamingProperties;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/** Reads the decisions that a stream session's signed decisions record from the stream session. */
final class StreamSessionDecisions {

  private StreamSessionDecisions() {}

  static SignedDecisions of(
      StreamSession session, UUID playbackSessionId, StreamingProperties properties) {
    var authority = session.getAuthority();
    return SignedDecisions.builder()
        .playbackSessionId(playbackSessionId)
        .streamSessionId(session.getSessionId())
        .accountId(authority.accountId())
        .profileId(authority.profileId())
        .mediaFileId(session.getMediaFileId())
        .source(session.getMediaProbe().sourceSnapshot().map(StreamSessionDecisions::sourceOf))
        .subtitleExtractionAttemptId(session.getSubtitles().attemptId())
        .startPositionNanos(
            session
                .getStartPosition()
                .map(position -> OptionalLong.of(position.toNanos()))
                .orElseGet(OptionalLong::empty))
        .delivery(deliveryOf(session, properties))
        .build();
  }

  private static SignedDecisions.Source sourceOf(SourceFileSnapshot snapshot) {
    var modifiedAt = snapshot.modifiedAt();
    return new SignedDecisions.Source(
        snapshot.size(), modifiedAt.getEpochSecond(), modifiedAt.getNano());
  }

  private static SignedDecisions.Delivery deliveryOf(
      StreamSession session, StreamingProperties properties) {
    return switch (session.getDelivery()) {
      case DIRECT_PLAY ->
          new SignedDecisions.DirectPlay(
              session.getSourceContainer().orElseThrow(),
              session.getDirectPlayAudioTrackPosition());
      case HLS -> hlsOf(session, properties);
    };
  }

  private static SignedDecisions.Hls hlsOf(StreamSession session, StreamingProperties properties) {
    var decision = session.getTranscodeDecision();
    return SignedDecisions.Hls.builder()
        .transcodeMode(decision.transcodeMode())
        .video(videoOf(decision))
        .audioStreamIndex(decision.audioStreamIndex())
        .audio(audioOf(decision.audioDecision()))
        .audioRenditions(audioRenditionsOf(decision.audioDelivery()))
        .subtitles(subtitlesOf(decision))
        .ladder(
            session.getVariants().stream()
                .map(variant -> variantOf(variant, session.getVariantEncoder(variant.label())))
                .toList())
        .segments(segmentsOf(session, properties))
        .build();
  }

  private static SignedDecisions.Video videoOf(TranscodeDecision decision) {
    return SignedDecisions.Video.builder()
        .codecFamily(decision.videoCodecFamily())
        .encodeCodecProfile(decision.encodeCodecProfile())
        .encodeRange(decision.videoEncodeFormat().range())
        .encodeBitDepth(decision.videoEncodeFormat().bitDepth())
        .softwareEncoder(decision.softwareEncoder())
        .bitstreamRewrites(decision.videoBitstreamRewrites())
        .dolbyVisionOutput(
            decision
                .videoDolbyVisionOutput()
                .map(output -> new SignedDecisions.DolbyVision(output.profile(), output.level())))
        .assumedSourceMatrix(decision.assumedSourceMatrix())
        .build();
  }

  private static SignedDecisions.Audio audioOf(AudioDecision decision) {
    return SignedDecisions.Audio.builder()
        .mode(decision.mode())
        .codec(decision.codec())
        .channels(decision.channels())
        .bitrate(decision.bitrate())
        .channelLayout(decision.channelLayout())
        .writtenSamples(
            decision
                .writtenSamples()
                .map(
                    samples ->
                        new SignedDecisions.WrittenSamples(
                            samples.sampleRateHz(), samples.bitDepth())))
        .build();
  }

  private static Optional<SignedDecisions.AudioRenditions> audioRenditionsOf(
      SessionAudioDelivery delivery) {
    return switch (delivery) {
      case SessionAudioDelivery.Multiplexed _ -> Optional.empty();
      case SessionAudioDelivery.Renditions(
              var defaultTrackStreamIndex,
              var renditions,
              var replacementAudioTrackStreamIndexes) ->
          Optional.of(
              SignedDecisions.AudioRenditions.builder()
                  .defaultTrackStreamIndex(defaultTrackStreamIndex)
                  .renditions(
                      renditions.stream().map(StreamSessionDecisions::audioRenditionOf).toList())
                  .replacementAudioTrackStreamIndexes(replacementAudioTrackStreamIndexes)
                  .build());
    };
  }

  private static SignedDecisions.AudioRendition audioRenditionOf(AudioRendition rendition) {
    return new SignedDecisions.AudioRendition(
        rendition.streamIndex(), audioOf(rendition.decision()));
  }

  private static SignedDecisions.Subtitles subtitlesOf(TranscodeDecision decision) {
    return SignedDecisions.Subtitles.builder()
        .mode(decision.subtitleDecision().mode())
        .streamIndex(decision.subtitleDecision().streamIndex())
        .burnedIn(
            decision
                .burnedInSubtitle()
                .map(
                    burnedIn ->
                        new SignedDecisions.BurnedIn(burnedIn.streamIndex(), burnedIn.format())))
        .build();
  }

  private static SignedDecisions.Variant variantOf(
      QualityVariant variant, Optional<VariantEncoder> encoder) {
    return SignedDecisions.Variant.builder()
        .label(variant.label())
        .width(variant.width())
        .height(variant.height())
        .videoBitrate(variant.videoBitrate())
        .frameRateNumerator(variant.frameRate().numerator())
        .frameRateDenominator(variant.frameRate().denominator())
        .encoder(encoder.map(StreamSessionDecisions::encoderOf))
        .build();
  }

  private static SignedDecisions.Encoder encoderOf(VariantEncoder encoder) {
    var verified = encoder.encoder();
    return SignedDecisions.Encoder.builder()
        .name(verified.backend().encoder())
        .kind(verified.backend().kind())
        .keyframeVerified(verified.keyframeVerified())
        .encodeFeatures(verified.encodeFeatures())
        .preset(encoder.preset())
        .build();
  }

  private static SignedDecisions.Segments segmentsOf(
      StreamSession session, StreamingProperties properties) {
    return SignedDecisions.Segments.builder()
        .targetDurationNanos(properties.targetSegmentDuration().toNanos())
        .mediaEndNanos(session.getMediaEnd().toNanos())
        .keyframesFingerprint(keyframesFingerprintOf(session))
        .build();
  }

  // A stream copy's segments open at the stored keyframes; an encode lists the plain grid.
  private static Optional<String> keyframesFingerprintOf(StreamSession session) {
    if (!session.getTranscodeDecision().transcodeMode().copiesVideo()) {
      return Optional.empty();
    }

    return session
        .getMediaProbe()
        .keyframes()
        .usablePositions()
        .map(KeyframePositions::fingerprint);
  }
}
