package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;

/** Reads the decisions that a stream session's signed decisions record from the stream session. */
final class StreamSessionDecisions {

  // Every UUID has the same length.
  private static final UUID ANY_SUBTITLE_EXTRACTION_ATTEMPT = new UUID(0, 0);

  // With its cause, HDR_NOT_KEPT is longer than every other format change.
  private static final SignedChoice LONGEST_CHOICE =
      new SignedChoice(
          VideoQuality.FULL_HD_1080P,
          Optional.of(PlaybackFormatChange.HDR_NOT_KEPT),
          Optional.of(new UploadBudgetCause(Integer.MAX_VALUE)));

  private StreamSessionDecisions() {}

  static SignedDecisions of(
      StreamSession session, SignedChoice choice, StreamingProperties properties) {
    return builderOf(session, choice, properties).build();
  }

  // These decisions with the start position, subtitle extraction, starting text track and choice at
  // their longest. A return after a refused switch decides its delivery again, so the record it
  // signs can still be longer than this one.
  static SignedDecisions longestInItsPlace(StreamSession session, StreamingProperties properties) {
    return builderOf(session, LONGEST_CHOICE, properties)
        .startPositionNanos(OptionalLong.of(Long.MAX_VALUE))
        .subtitleExtractionAttemptId(Optional.of(ANY_SUBTITLE_EXTRACTION_ATTEMPT))
        .startingSubtitleTrackNumber(OptionalInt.of(Integer.MAX_VALUE))
        .build();
  }

  private static SignedDecisions.SignedDecisionsBuilder builderOf(
      StreamSession session, SignedChoice choice, StreamingProperties properties) {
    var authority = session.getAuthority();
    return SignedDecisions.builder()
        .playbackSessionId(session.getPlaybackSessionId())
        .streamSessionId(session.getStreamSessionId())
        .accountId(authority.accountId())
        .profileId(authority.profileId())
        .mediaFileId(session.getMediaFileId())
        .source(session.getMediaProbe().sourceSnapshot().map(StreamSessionDecisions::sourceOf))
        .subtitleExtractionAttemptId(session.getSubtitles().attemptId())
        .startingSubtitleTrackNumber(
            session.getStartingSubtitleRendition().stream()
                .mapToInt(SubtitleRendition::trackNumber)
                .findFirst())
        .startPositionNanos(
            session
                .getStartPosition()
                .map(position -> OptionalLong.of(position.toNanos()))
                .orElseGet(OptionalLong::empty))
        .networkRoute(session.getNetworkRoute())
        .requestedChoice(choice.requestedChoice())
        .formatChange(choice.formatChange())
        .formatChangeUploadMegabitsPerSecond(
            choice.formatChangeCause().stream()
                .mapToInt(UploadBudgetCause::internetUploadMegabitsPerSecond)
                .findFirst())
        .delivery(deliveryOf(session, properties));
  }

  static SignedChoice choiceOf(SignedDecisions decisions) {
    return new SignedChoice(
        decisions.requestedChoice(),
        decisions.formatChange(),
        decisions.formatChangeUploadMegabitsPerSecond().stream()
            .mapToObj(UploadBudgetCause::new)
            .findFirst());
  }

  static SignedDecisions.Source sourceOf(SourceFileSnapshot snapshot) {
    var modifiedAt = snapshot.modifiedAt();
    return new SignedDecisions.Source(
        snapshot.size(), modifiedAt.getEpochSecond(), modifiedAt.getNano());
  }

  private static SignedDecisions.Delivery deliveryOf(
      StreamSession session, StreamingProperties properties) {
    return switch (session.getDelivery()) {
      case DIRECT_PLAY -> new SignedDecisions.DirectPlay(session.getDirectPlayAudioTrackPosition());
      case HLS -> hlsOf(session, properties);
    };
  }

  private static SignedDecisions.Hls hlsOf(StreamSession session, StreamingProperties properties) {
    var decision = session.getTranscodeDecision();
    return SignedDecisions.Hls.builder()
        .transcodeMode(decision.transcodeMode())
        .video(videoOf(decision))
        .audioStreamIndex(decision.audioStreamIndex())
        .audio(sessionAudioOf(decision.audioDecision()))
        .audioRenditions(audioRenditionsOf(decision.audioDelivery()))
        .burnedInSubtitle(
            decision
                .burnedInSubtitle()
                .map(burnedIn ->
                    new SignedDecisions.BurnedIn(burnedIn.streamIndex(), burnedIn.format())))
        .encoder(ladderEncoderOf(session))
        .ladder(session.getVariants().stream().map(StreamSessionDecisions::variantOf).toList())
        .segments(segmentsOf(session, properties))
        .build();
  }

  private static SignedDecisions.Video videoOf(TranscodeDecision decision) {
    var encode = decision.lowerVariantDecision().orElse(decision);
    return SignedDecisions.Video.builder()
        .encodeCodecProfile(encode.encodeCodecProfile())
        .encodeRange(encode.videoEncodeFormat().range())
        .encodeBitDepth(encode.videoEncodeFormat().bitDepth())
        .softwareEncoder(encode.softwareEncoder())
        .bitstreamRewrites(decision.videoBitstreamRewrites())
        .dolbyVisionOutput(
            decision
                .videoDolbyVisionOutput()
                .map(output -> new SignedDecisions.DolbyVision(output.profile(), output.level())))
        .build();
  }

  // A session without audio, AudioDecision.none(), signs none.
  private static Optional<SignedDecisions.SessionAudio> sessionAudioOf(AudioDecision decision) {
    return Optional.of(decision)
        .filter(audio -> audio.mode() != AudioMode.NONE)
        .map(audio -> new SignedDecisions.SessionAudio(audio.codec(), audioOf(audio)));
  }

  // An encode's layout holds its channel count; a FLAC or ALAC encode's samples give its bitrate.
  private static SignedDecisions.Audio audioOf(AudioDecision decision) {
    var encodes = decision.channelLayout().isPresent();
    var lossless = decision.writtenSamples().isPresent();
    return SignedDecisions.Audio.builder()
        .mode(decision.mode())
        .channels(encodes ? OptionalInt.empty() : OptionalInt.of(decision.channels()))
        .bitrate(lossless ? OptionalLong.empty() : OptionalLong.of(decision.bitrate()))
        .channelLayout(decision.channelLayout())
        .writtenSamples(
            decision
                .writtenSamples()
                .map(samples ->
                    new SignedDecisions.WrittenSamples(samples.sampleRateHz(), samples.bitDepth())))
        .build();
  }

  private static Optional<SignedDecisions.AudioRenditions> audioRenditionsOf(
      SessionAudioDelivery delivery) {
    return switch (delivery) {
      case SessionAudioDelivery.Multiplexed _ -> Optional.empty();
      case SessionAudioDelivery.Renditions(
              _,
              var renditions,
              var replacementAudioTrackStreamIndexes) ->
          Optional.of(
              SignedDecisions.AudioRenditions.builder()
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

  // StartDecider gives every variant of the ladder the same encoder.
  private static Optional<SignedDecisions.Encoder> ladderEncoderOf(StreamSession session) {
    return session.getVariants().stream()
        .findFirst()
        .flatMap(variant -> session.getVariantEncoder(variant.label()))
        .map(StreamSessionDecisions::encoderOf);
  }

  private static SignedDecisions.Variant variantOf(QualityVariant variant) {
    return SignedDecisions.Variant.builder()
        .label(variant.label())
        .width(variant.width())
        .height(variant.height())
        .videoBitrate(variant.videoBitrate())
        .frameRateNumerator(variant.frameRate().numerator())
        .frameRateDenominator(variant.frameRate().denominator())
        .build();
  }

  private static SignedDecisions.Encoder encoderOf(VariantEncoder encoder) {
    var verified = encoder.encoder();
    return SignedDecisions.Encoder.builder()
        .name(verified.backend().encoder())
        .kind(verified.backend().kind())
        .keyframeVerified(verified.keyframeVerified())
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
