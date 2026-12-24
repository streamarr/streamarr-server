package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.domain.streaming.WrittenSamples;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;

/**
 * Builds the stream session that signed decisions record, from the source as it is stored now (ADR
 * 0119). Empty when the source, its keyframes or the connected workers no longer reproduce it.
 */
final class StreamSessionReplay {

  private StreamSessionReplay() {}

  /**
   * What the process reads now about the record's media file, and {@code sourceFile} what the file
   * holds now. {@code verifiedEncoders} gives the workers' offers, {@code subtitles} a probe's.
   */
  @Builder
  record StoredSource(
      @NonNull PlaybackAuthority authority,
      @NonNull Path sourcePath,
      @NonNull Optional<SourceFileSnapshot> sourceFile,
      @NonNull MediaProbe probe,
      @NonNull Function<MediaProbe, StreamSessionSubtitles> subtitles,
      @NonNull Function<TranscodeDecision, EncoderInventory> verifiedEncoders,
      @NonNull Duration targetSegmentDuration,
      @NonNull Instant now) {}

  static Optional<StreamSession> of(SignedDecisions decisions, StoredSource stored) {
    var storedSource = stored.probe().sourceSnapshot().map(StreamSessionDecisions::sourceOf);
    var sourceFile = stored.sourceFile().map(StreamSessionDecisions::sourceOf);
    if (!decisions.source().equals(storedSource) || !decisions.source().equals(sourceFile)) {
      return Optional.empty();
    }

    var session =
        StreamSession.builder()
            .registration(StreamSessionRegistration.forStartOf(decisions.streamSessionId()))
            .playbackSessionId(decisions.playbackSessionId())
            .mediaFileId(decisions.mediaFileId())
            .authority(stored.authority())
            .sourcePath(stored.sourcePath())
            .options(StreamingOptions.builder().build())
            .startPosition(
                decisions.startPositionNanos().stream()
                    .mapToObj(Duration::ofNanos)
                    .findFirst()
                    .orElse(null))
            .networkRoute(decisions.networkRoute())
            .createdAt(stored.now());
    // A record that the stored probe contradicts fails a decision's own checks.
    try {
      return switch (decisions.delivery()) {
        case SignedDecisions.DirectPlay directPlay ->
            directPlay(session, decisions, directPlay, stored);
        case SignedDecisions.Hls hls -> hls(session, decisions, hls, stored);
      };
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
  }

  // Direct play serves the signed attempt's original documents and fonts too (ADR 0112).
  private static Optional<StreamSession> directPlay(
      StreamSession.StreamSessionBuilder session,
      SignedDecisions decisions,
      SignedDecisions.DirectPlay directPlay,
      StoredSource stored) {
    var audioTrackPosition = directPlay.audioTrackPosition();
    var sessionProbe = stored.probe();
    if (audioTrackPosition.isPresent()) {
      sessionProbe = sessionProbe.withSessionAudioTrackAt(audioTrackPosition.getAsInt());
    }

    var directPlayProbe = sessionProbe;
    return sessionProbe
        .sourceContainer()
        .map(container ->
            session
                .delivery(StreamDelivery.DIRECT_PLAY)
                .mediaProbe(directPlayProbe)
                .sourceContainer(container)
                .directPlayAudioTrackPosition(audioTrackPosition)
                .subtitles(subtitlesOf(decisions, stored.subtitles().apply(directPlayProbe)))
                .build());
  }

  private static Optional<StreamSession> hls(
      StreamSession.StreamSessionBuilder session,
      SignedDecisions decisions,
      SignedDecisions.Hls hls,
      StoredSource stored) {
    var probe = withSessionAudio(stored.probe(), hls.audioStreamIndex());
    if (probe.isEmpty() || !listsTheSameSegments(hls, probe.get(), stored)) {
      return Optional.empty();
    }

    var decision = decisionOf(hls, probe.get());
    var encoders = encodersOf(hls, decision, stored);
    if (encoders.isEmpty()) {
      return Optional.empty();
    }

    var subtitles = subtitlesOf(decisions, stored.subtitles().apply(probe.get()));
    return Optional.of(
        session
            .mediaProbe(probe.get())
            .fixedMediaEnd(fixedMediaEndOf(hls, probe.get()))
            .transcodeDecision(decision)
            .variants(hls.ladder().stream().map(StreamSessionReplay::variantOf).toList())
            .variantEncoders(encoders.get())
            .subtitles(subtitles)
            .startingSubtitleRendition(startingRenditionOf(decisions, subtitles))
            .build());
  }

  private static Optional<MediaProbe> withSessionAudio(
      MediaProbe probe, OptionalInt audioStreamIndex) {
    if (audioStreamIndex.isEmpty()) {
      return Optional.of(probe);
    }

    return streamOf(probe, audioStreamIndex.getAsInt()).map(probe::withSessionAudioStream);
  }

  // A copy's segments open at the stored keyframes; every other segment list is the plain grid.
  private static boolean listsTheSameSegments(
      SignedDecisions.Hls hls, MediaProbe probe, StoredSource stored) {
    var segments = hls.segments();
    if (segments.targetDurationNanos() != stored.targetSegmentDuration().toNanos()) {
      return false;
    }

    if (!hls.transcodeMode().copiesVideo()) {
      return true;
    }

    var fingerprint = probe.keyframes().usablePositions().map(KeyframePositions::fingerprint);
    return segments.keyframesFingerprint().equals(fingerprint);
  }

  private static Optional<Duration> fixedMediaEndOf(SignedDecisions.Hls hls, MediaProbe probe) {
    var mediaEnd = Duration.ofNanos(hls.segments().mediaEndNanos());
    if (mediaEnd.equals(probe.mediaEnd())) {
      return Optional.empty();
    }

    return Optional.of(mediaEnd);
  }

  private static TranscodeDecision decisionOf(SignedDecisions.Hls hls, MediaProbe probe) {
    var video = hls.video();
    var sessionAudio =
        hls.audio()
            .map(audio ->
                audioOf(
                    audio.codec(),
                    audio.decision(),
                    streamOf(probe, hls.audioStreamIndex().orElseThrow())))
            .orElseGet(AudioDecision::none);
    var decision =
        TranscodeDecision.builder()
            .transcodeMode(hls.transcodeMode())
            .audioDecision(sessionAudio)
            .subtitleDecision(SubtitleDecision.exclude())
            .videoSource(probe.videoPlaybackFacts())
            .videoBitstreamRewrites(video.bitstreamRewrites())
            .videoDolbyVisionOutput(
                video
                    .dolbyVisionOutput()
                    .map(output -> new DolbyVisionOutput(output.profile(), output.level())))
            .audioStreamIndex(hls.audioStreamIndex())
            .assumedSourceMatrix(probe.assumedSourceMatrix())
            .audioDelivery(audioDeliveryOf(hls, probe))
            .burnedInSubtitle(
                hls.burnedInSubtitle()
                    .map(burnedIn ->
                        new BurnedInSubtitle(burnedIn.streamIndex(), burnedIn.format())));
    return withTheLaddersEncode(decision, hls, probe);
  }

  // A copy's ladder runs the encode of its lower variants (ADR 0050).
  private static TranscodeDecision withTheLaddersEncode(
      TranscodeDecision.TranscodeDecisionBuilder decision,
      SignedDecisions.Hls hls,
      MediaProbe probe) {
    var video = hls.video();
    var format = new EncodeFormat(video.encodeRange(), video.encodeBitDepth());
    if (hls.transcodeMode().copiesVideo()) {
      return decision
          .videoCodecFamily(probe.videoCodec())
          .lowerVariantEncode(
              video
                  .encodeCodecProfile()
                  .map(profile -> new LowerVariantEncode(profile, format, video.softwareEncoder())))
          .build();
    }

    return decision
        .videoCodecFamily(
            video
                .encodeCodecProfile()
                .map(EncodeCodecProfile::codecFamilyName)
                .orElse(probe.videoCodec()))
        .encodeCodecProfile(video.encodeCodecProfile())
        .videoEncodeFormat(format)
        .softwareEncoder(video.softwareEncoder())
        .build();
  }

  private static SessionAudioDelivery audioDeliveryOf(SignedDecisions.Hls hls, MediaProbe probe) {
    var codec = hls.audio().map(SignedDecisions.SessionAudio::codec);
    return hls.audioRenditions()
        .<SessionAudioDelivery>map(renditions ->
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(hls.audioStreamIndex().orElseThrow())
                .renditions(
                    renditions.renditions().stream()
                        .map(rendition ->
                            new AudioRendition(
                                rendition.streamIndex(),
                                audioOf(
                                    codec.orElseThrow(),
                                    rendition.audio(),
                                    streamOf(probe, rendition.streamIndex()))))
                        .toList())
                .replacementAudioTrackStreamIndexes(renditions.replacementAudioTrackStreamIndexes())
                .build())
        .orElseGet(SessionAudioDelivery.Multiplexed::new);
  }

  // A copy's codec string comes from its stream, as when the server decided the copy. An encode's
  // layout gives its channel count, and a FLAC or ALAC encode's samples give its bitrate.
  private static AudioDecision audioOf(
      String codec, SignedDecisions.Audio audio, Optional<StreamInfo> stream) {
    var writtenSamples =
        audio
            .writtenSamples()
            .map(samples -> new WrittenSamples(samples.sampleRateHz(), samples.bitDepth()));
    var channels =
        audio
            .channelLayout()
            .map(ChannelLayout::getChannels)
            .orElseGet(() -> audio.channels().orElseThrow());
    var bitrate =
        writtenSamples
            .map(samples -> samples.averageBitrate(channels))
            .orElseGet(() -> audio.bitrate().orElseThrow());
    return AudioDecision.builder()
        .mode(audio.mode())
        .codec(codec)
        .channels(channels)
        .bitrate(bitrate)
        .sourceCodecString(
            audio.mode() == AudioMode.COPY ? copyCodecString(codec, stream) : Optional.empty())
        .channelLayout(audio.channelLayout())
        .writtenSamples(writtenSamples)
        .build();
  }

  // The probe names no codec string for TrueHD or DTS.
  private static Optional<String> copyCodecString(String codec, Optional<StreamInfo> stream) {
    return stream
        .flatMap(StreamInfo::codecString)
        .or(() -> AudioCodec.ofProbedName(codec).flatMap(AudioCodec::copyCodecString));
  }

  private static Optional<StreamInfo> streamOf(MediaProbe probe, int streamIndex) {
    return probe.audioStreams().stream()
        .filter(stream -> stream.index() == streamIndex)
        .findFirst();
  }

  // Every variant of the ladder, which a copy's lower variants make up, runs the signed encoder
  // backend with the signed preset; the matching worker's offer gives its encode features.
  private static Optional<Map<String, VariantEncoder>> encodersOf(
      SignedDecisions.Hls hls, TranscodeDecision decision, StoredSource stored) {
    if (hls.encoder().isEmpty()) {
      return Optional.of(Map.of());
    }

    var signed = hls.encoder().get();
    return offerOf(signed, decision.lowerVariantDecision().orElse(decision), stored)
        .map(offer -> new VariantEncoder(offer, signed.preset()))
        .map(encoder ->
            hls.ladder().stream()
                .collect(
                    Collectors.toUnmodifiableMap(SignedDecisions.Variant::label, _ -> encoder)));
  }

  private static Optional<WorkerVerifiedEncoder> offerOf(
      SignedDecisions.Encoder signed, TranscodeDecision decision, StoredSource stored) {
    var needed = decision.videoEncodeFeatures();
    return stored
        .verifiedEncoders()
        .apply(decision)
        .offersFor(_ -> decision.softwareEncoder())
        .stream()
        .filter(offer -> offer.backend().codecFamily().equals(decision.videoCodecFamily()))
        .filter(offer -> offer.backend().encoder().equals(signed.name()))
        .filter(offer -> offer.backend().kind() == signed.kind())
        .filter(offer -> offer.keyframeVerified() == signed.keyframeVerified())
        .filter(offer -> offer.encodeFeatures().containsAll(needed))
        .findFirst();
  }

  private static QualityVariant variantOf(SignedDecisions.Variant variant) {
    return QualityVariant.builder()
        .label(variant.label())
        .width(variant.width())
        .height(variant.height())
        .videoBitrate(variant.videoBitrate())
        .frameRate(new Fraction(variant.frameRateNumerator(), variant.frameRateDenominator()))
        .build();
  }

  // The stream session serves the documents of the signed subtitle extraction attempt only.
  private static StreamSessionSubtitles subtitlesOf(
      SignedDecisions decisions, StreamSessionSubtitles current) {
    if (decisions.subtitleExtractionAttemptId().isEmpty()
        || !decisions.subtitleExtractionAttemptId().equals(current.attemptId())) {
      return StreamSessionSubtitles.none();
    }

    return current;
  }

  private static Optional<SubtitleRendition> startingRenditionOf(
      SignedDecisions decisions, StreamSessionSubtitles subtitles) {
    var trackNumber = decisions.startingSubtitleTrackNumber();
    if (trackNumber.isEmpty()) {
      return Optional.empty();
    }

    return subtitles.renditions().stream()
        .filter(rendition -> rendition.trackNumber() == trackNumber.getAsInt())
        .findFirst();
  }
}
