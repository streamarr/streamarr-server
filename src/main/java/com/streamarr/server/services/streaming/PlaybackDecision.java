package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.VideoStreamCopy;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * How one format attempt of a playback session delivers the media title, and why its output differs
 * from its source (#751). {@code formatAttempt} counts from 1, and direct play has no {@code
 * videoCapabilityEntryRefusals}, as it checks no HLS entry (#396).
 */
@Builder(toBuilder = true)
public record PlaybackDecision(
    int formatAttempt,
    @NonNull UUID streamSessionId,
    @NonNull TrackDelivery<VideoFormat> video,
    @NonNull Optional<TrackDelivery<AudioFormat>> audio,
    @NonNull List<DecisionReason> reasons,
    @NonNull List<VideoCapabilityEntryRefusal> videoCapabilityEntryRefusals) {

  public PlaybackDecision {
    reasons = List.copyOf(reasons);
    videoCapabilityEntryRefusals = List.copyOf(videoCapabilityEntryRefusals);
  }

  /** How one track is delivered, and its source and output formats. */
  @Builder
  public record TrackDelivery<F>(
      @NonNull PlaybackDelivery delivery, @NonNull F source, @NonNull F output) {}

  /**
   * The decision of a stream session that a format attempt started. {@code cause} is the reason
   * that an earlier format attempt's failure, or an audio switch away from direct play, gives this
   * one, which comes before the stream decision's own reasons.
   */
  static PlaybackDecision of(
      int formatAttempt, @NonNull StreamSession session, @NonNull Optional<DecisionReason> cause) {
    var source = session.getMediaProbe();
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return directPlay(formatAttempt, session, cause);
    }

    var decision = session.getTranscodeDecision();
    return PlaybackDecision.builder()
        .formatAttempt(formatAttempt)
        .streamSessionId(session.getSessionId())
        .video(video(source, decision, session.getVariants()))
        .audio(defaultTrackDelivery(source, decision))
        .reasons(Stream.concat(cause.stream(), decision.reasons().stream()).toList())
        .videoCapabilityEntryRefusals(decision.videoCapabilityEntryRefusals())
        .build();
  }

  // This decision with the audio rendition the client last fetched as its audio track (ADR 0043).
  // A direct-play session holds no transcode decision, so its delivery is checked first.
  Optional<PlaybackDecision> withFetchedAudioTrack(
      @NonNull StreamSession session, int streamIndex) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Optional.empty();
    }

    var source = session.getMediaProbe();
    var decision = session.getTranscodeDecision();
    return switch (decision.audioDelivery()) {
      case SessionAudioDelivery.Multiplexed _ -> Optional.empty();
      case SessionAudioDelivery.Renditions renditions
          when renditions.defaultTrackStreamIndex() == streamIndex ->
          Optional.of(toBuilder().audio(defaultTrackDelivery(source, decision)).build());
      case SessionAudioDelivery.Renditions renditions ->
          fetchedAudio(renditions, source, streamIndex)
              .map(delivery -> toBuilder().audio(Optional.of(delivery)).build());
    };
  }

  // Fetching the default track again restores exactly the audio that the decision started with.
  private static Optional<TrackDelivery<AudioFormat>> defaultTrackDelivery(
      MediaProbe source, TranscodeDecision decision) {
    return audio(source, decision.defaultTrackAudio());
  }

  private static Optional<TrackDelivery<AudioFormat>> fetchedAudio(
      SessionAudioDelivery.Renditions renditions, MediaProbe source, int streamIndex) {
    var rendition = renditionAt(renditions, streamIndex);
    if (rendition.isEmpty()) {
      return Optional.empty();
    }

    return audioTrackAt(source, streamIndex)
        .flatMap(PlaybackDecision::trackSource)
        .flatMap(track -> audioDelivery(track, rendition.get().decision()));
  }

  // An unknown index, and a replacement audio track without a rendition, hold no audio rendition.
  private static Optional<AudioRendition> renditionAt(
      SessionAudioDelivery.Renditions renditions, int streamIndex) {
    return renditions.renditions().stream()
        .filter(rendition -> rendition.streamIndex() == streamIndex)
        .findFirst();
  }

  private static Optional<StreamInfo> audioTrackAt(MediaProbe source, int streamIndex) {
    return source.audioStreams().stream()
        .filter(stream -> stream.index() == streamIndex)
        .findFirst();
  }

  private static Optional<AudioFormat> trackSource(StreamInfo stream) {
    return stream
        .codec()
        .map(
            codec ->
                AudioFormat.builder()
                    .codec(codec)
                    .channels(knownChannels(stream.channels()))
                    .bitrate(stream.bitrate())
                    .build());
  }

  // A direct-play stream session sends the source file as it is, so each output is its source.
  private static PlaybackDecision directPlay(
      int formatAttempt, StreamSession session, Optional<DecisionReason> cause) {
    var source = session.getMediaProbe();
    var video = videoSource(source);
    var audio = audioSource(source).map(PlaybackDecision::asItIs);
    return PlaybackDecision.builder()
        .formatAttempt(formatAttempt)
        .streamSessionId(session.getSessionId())
        .video(asItIs(video))
        .audio(audio)
        .reasons(cause.stream().toList())
        .videoCapabilityEntryRefusals(List.of())
        .build();
  }

  private static <F> TrackDelivery<F> asItIs(F format) {
    return new TrackDelivery<>(PlaybackDelivery.DIRECT_PLAY, format, format);
  }

  private static Optional<AudioFormat> audioSource(MediaProbe source) {
    if (source.audioCodec() == null) {
      return Optional.empty();
    }

    return Optional.of(
        AudioFormat.builder()
            .codec(source.audioCodec())
            .channels(knownChannels(source.audioChannels()))
            .bitrate(source.audioBitrate())
            .build());
  }

  // A probe that reports zero channels knows no more than one that reports none.
  private static OptionalInt knownChannels(OptionalInt channels) {
    if (channels.isPresent() && channels.getAsInt() <= 0) {
      return OptionalInt.empty();
    }

    return channels;
  }

  private static TrackDelivery<VideoFormat> video(
      MediaProbe source, TranscodeDecision decision, List<QualityVariant> variants) {
    var sourceFormat = videoSource(source);
    if (decision.transcodeMode().copiesVideo()) {
      var output =
          sourceFormat.toBuilder()
              .videoRange(decision.videoRange())
              .dolbyVision(hasDolbyVision(decision.plannedVideoOutput().dynamicRange()))
              .details(Optional.of(VideoFormatDetails.from(decision.plannedVideoOutput())))
              .build();
      return new TrackDelivery<>(PlaybackDelivery.COPY, sourceFormat, output);
    }

    var output =
        largest(variants)
            .map(variant -> encodedVariant(decision, variant))
            .orElseGet(() -> sourceFormat.toBuilder().codec(decision.videoCodecFamily()).build())
            .toBuilder()
            .videoRange(decision.videoRange())
            .dolbyVision(false)
            .details(Optional.of(VideoFormatDetails.from(decision.plannedVideoOutput())))
            .build();
    return new TrackDelivery<>(PlaybackDelivery.ENCODE, sourceFormat, output);
  }

  private static VideoFormat videoSource(MediaProbe source) {
    var picture = source.displayedSize();
    var facts = source.videoPlaybackFacts();
    var range = facts.map(VideoPlaybackFacts::dynamicRange);
    return VideoFormat.builder()
        .codec(Optional.ofNullable(source.videoCodec()).orElse(VideoFormat.UNKNOWN_CODEC))
        .width(picture.width())
        .height(picture.height())
        .frameRate(frameRate(source))
        .bitrate(videoStreamBitrate(source, facts))
        .videoRange(range.map(it -> rangeOf(it.compatibleBase())).orElse(VideoRange.SDR))
        .dolbyVision(range.filter(PlaybackDecision::hasDolbyVision).isPresent())
        .details(facts.map(VideoFormatDetails::from))
        .build();
  }

  // The frame-rate rule's output rate is the rate an encode runs at, which can be below the
  // source's measured rate, so the source keeps the rate that a copy carries.
  private static OptionalDouble frameRate(MediaProbe source) {
    return VideoStreamCopy.of(source)
        .map(VideoStreamCopy::frameRate)
        .filter(OptionalDouble::isPresent)
        .orElse(source.framerate());
  }

  private static OptionalLong videoStreamBitrate(
      MediaProbe source, Optional<VideoPlaybackFacts> facts) {
    if (facts.isEmpty()) {
      return OptionalLong.empty();
    }

    var streamIndex = facts.get().streamIndex();
    return source.streams().stream()
        .filter(stream -> stream.index() == streamIndex)
        .map(StreamInfo::bitrate)
        .flatMapToLong(OptionalLong::stream)
        .findFirst();
  }

  private static Optional<QualityVariant> largest(List<QualityVariant> variants) {
    return variants.stream()
        .max(Comparator.comparingLong(variant -> (long) variant.width() * variant.height()));
  }

  private static VideoFormat encodedVariant(TranscodeDecision decision, QualityVariant variant) {
    return VideoFormat.builder()
        .codec(decision.videoCodecFamily())
        .width(variant.width())
        .height(variant.height())
        .frameRate(OptionalDouble.of(variant.frameRate().toDouble()))
        .bitrate(OptionalLong.of(variant.videoBitrate()))
        .videoRange(VideoRange.SDR)
        .dolbyVision(false)
        .build();
  }

  // Dolby Vision without a compatible base plays as PQ, as a playlist names it.
  private static VideoRange rangeOf(CompatibleBase base) {
    return switch (base) {
      case SDR, UNSPECIFIED -> VideoRange.SDR;
      case PQ, NONE -> VideoRange.PQ;
      case HLG -> VideoRange.HLG;
    };
  }

  private static boolean hasDolbyVision(VideoDynamicRange range) {
    return range.dolbyVision() instanceof DolbyVision.Present;
  }

  private static Optional<TrackDelivery<AudioFormat>> audio(
      MediaProbe source, AudioDecision decision) {
    return audioSource(source).flatMap(format -> audioDelivery(format, decision));
  }

  // A copy delivers the source's audio as it is; the decision's channels and bitrate only plan.
  private static Optional<TrackDelivery<AudioFormat>> audioDelivery(
      AudioFormat source, AudioDecision decision) {
    return switch (decision.mode()) {
      case NONE -> Optional.empty();
      case COPY -> Optional.of(new TrackDelivery<>(PlaybackDelivery.COPY, source, source));
      case TRANSCODE ->
          Optional.of(
              new TrackDelivery<>(PlaybackDelivery.ENCODE, source, encodedOutput(decision)));
    };
  }

  private static AudioFormat encodedOutput(AudioDecision decision) {
    return AudioFormat.builder()
        .codec(decision.codec())
        .channels(OptionalInt.of(decision.channels()))
        .bitrate(OptionalLong.of(decision.bitrate()))
        .build();
  }
}
