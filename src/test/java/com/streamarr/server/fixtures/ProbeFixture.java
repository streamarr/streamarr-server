package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;

import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.experimental.UtilityClass;

@UtilityClass
public class ProbeFixture {

  private static final Map<String, String> AUDIO_CODEC_STRINGS =
      Map.of(
          "aac", "mp4a.40.2",
          "ac3", "ac-3",
          "eac3", "ec-3",
          "flac", "fLaC",
          "opus", "Opus",
          "alac", "alac");

  public static StreamInfo.StreamInfoBuilder audioStreamBuilder(String codec) {
    return StreamInfo.builder()
        .codecType("audio")
        .codec(Optional.ofNullable(codec))
        .codecString(Optional.ofNullable(AUDIO_CODEC_STRINGS.get(codec)));
  }

  /** The video stream that {@link #completeProbe} stores for a probe that lists no streams. */
  public static StreamInfo.StreamInfoBuilder videoStreamBuilder(MediaProbe probe) {
    var facts = probe.videoPlaybackFacts();
    return StreamInfo.builder()
        .index(facts.map(VideoPlaybackFacts::streamIndex).orElse(0))
        .codecType("video")
        .codec(Optional.ofNullable(probe.videoCodec()))
        .width(OptionalInt.of(probe.width()))
        .height(OptionalInt.of(probe.height()))
        .framerate(probe.framerate())
        .dynamicRange(facts.map(VideoPlaybackFacts::dynamicRange))
        .bitDepth(facts.map(VideoPlaybackFacts::bitDepth).orElse(OptionalInt.empty()))
        .chromaSubsampling(facts.flatMap(VideoPlaybackFacts::chromaSubsampling))
        .codecString(facts.flatMap(VideoPlaybackFacts::codecString))
        .rotationDegrees(facts.map(VideoPlaybackFacts::rotationDegrees).orElse(OptionalInt.empty()))
        .containerCropping(facts.flatMap(VideoPlaybackFacts::containerCropping))
        .videoProperties(facts.flatMap(VideoPlaybackFacts::videoProperties))
        .masteringDisplay(facts.flatMap(VideoPlaybackFacts::masteringDisplay))
        .contentLightLevel(facts.flatMap(VideoPlaybackFacts::contentLightLevel))
        .sampleEntry(facts.flatMap(VideoPlaybackFacts::sampleEntry));
  }

  /** A Matroska file with H.264 High video and stereo AAC audio. */
  public static MediaProbe.MediaProbeBuilder directPlayableProbeBuilder() {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    return defaultProbeBuilder()
        .containerFormat(Optional.of("matroska,webm"))
        .audioChannels(OptionalInt.of(2))
        .videoPlaybackFacts(Optional.of(facts));
  }

  /**
   * The directly playable Matroska file with one stereo AAC track for each language, in stream
   * order after the video stream.
   */
  public static MediaProbe directPlayableProbeWithAudioIn(String... languages) {
    var streams = new ArrayList<StreamInfo>();
    streams.add(videoStreamBuilder(directPlayableProbeBuilder().build()).build());
    for (var language : languages) {
      streams.add(
          audioStreamBuilder("aac")
              .index(streams.size())
              .channels(OptionalInt.of(2))
              .language(Optional.of(language))
              .build());
    }

    return directPlayableProbeBuilder().streams(streams).build();
  }

  /** An HEVC source, which a client without an HEVC entry plays only after an encode. */
  public static MediaProbe.MediaProbeBuilder encodedSourceProbeBuilder() {
    return defaultProbeBuilder()
        .framerate(OptionalDouble.of(23.976))
        .videoCodec("hevc")
        .bitrate(8_000_000L);
  }

  /**
   * A 1920x1080 HDR10 HEVC Main 10 source that probe version 5 described, with its mastering
   * display and content light level.
   */
  public static MediaProbe hdr10HevcProbe() {
    return hdr10HevcProbe(Presence.ABSENT);
  }

  public static MediaProbe hdr10HevcProbe(Presence hdr10Plus) {
    return hevcMain10Probe(
        new VideoDynamicRange(CompatibleBase.PQ, hdr10Plus, new DolbyVision.Absent()));
  }

  public static MediaProbe hevcMain10Probe(VideoDynamicRange range) {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
                    .codecString(Optional.of("hvc1.2.4.L150.90"))
                    .bitDepth(OptionalInt.of(10))
                    .dynamicRange(range)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .videoProperties(
                        Optional.of(
                            VideoStreamProperties.builder()
                                .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
                                .codecLevel(OptionalInt.of(50))
                                .codecTier(Optional.of(VideoCodecTier.MAIN))
                                .firstFramesRead(true)
                                .build()))
                    .masteringDisplay(Optional.of(VideoPlaybackFactsFixture.MASTERING_DISPLAY))
                    .contentLightLevel(Optional.of(VideoPlaybackFactsFixture.CONTENT_LIGHT_LEVEL))
                    .build()))
        .build();
  }

  /** An 8-bit SDR H.264 High source at level 5.1 and 24 fps that probe version 5 described. */
  public static MediaProbe.MediaProbeBuilder probeVersion5At24(PictureSize decodedSize) {
    return defaultProbeBuilder()
        .width(decodedSize.width())
        .height(decodedSize.height())
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .videoProperties(
                        Optional.of(
                            VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                                .codecLevel(OptionalInt.of(51))
                                .build()))
                    .build()));
  }

  /** A 3840x1920 HEVC source at 49 Mb/s and 24 fps. Its probe names no codec profile. */
  public static MediaProbe.MediaProbeBuilder wideUhdHevcProbe() {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .width(3840)
        .height(1920)
        .bitrate(49_000_000L)
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
                    .codecString(Optional.of("hvc1.1.6.L150.90"))
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .build()));
  }

  /** The HDR10 source with a Dolby Vision profile 8.1 record at level 6. */
  public static MediaProbe profile81HevcProbe() {
    return hevcMain10Probe(
        new VideoDynamicRange(
            CompatibleBase.PQ,
            Presence.ABSENT,
            new DolbyVision.Present(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(8))
                        .level(OptionalInt.of(6))
                        .baseLayerCompatibilityId(OptionalInt.of(1))
                        .baseLayer(true)
                        .rpu(true)
                        .build()),
                Presence.PRESENT)));
  }

  /** A 26 s video with a keyframe every 6.5 s, beside a stereo AAC track with the given end. */
  public static MediaProbe.MediaProbeBuilder probeWithAudioEnd(Optional<Duration> end) {
    return defaultProbeBuilder()
        .duration(Duration.ofSeconds(26))
        .keyframes(keyframesAtMillis(0, 6_500, 13_000, 19_500))
        .streams(
            List.of(
                videoStreamBuilder(defaultProbeBuilder().build())
                    .endTime(Optional.of(Duration.ofSeconds(26)))
                    .build(),
                StreamInfo.builder()
                    .index(1)
                    .codecType("audio")
                    .codec(Optional.of("aac"))
                    .codecString(Optional.of("mp4a.40.2"))
                    .channels(OptionalInt.of(2))
                    .sampleRate(OptionalInt.of(48_000))
                    .endTime(end)
                    .build()));
  }

  /**
   * A probe outcome whose {@link ProbeOutcome.Success#mediaProbe()} reads back the given probe. A
   * probe that names its chosen video stream reads back as a probe version 4 outcome.
   */
  public static ProbeOutcome.Success completeProbe(MediaProbe probe) {
    return completeProbeBuilder(probe).build();
  }

  /** The builder of {@link #completeProbe}, for a caller that sets another fact of the outcome. */
  public static ProbeOutcome.Success.SuccessBuilder completeProbeBuilder(MediaProbe probe) {
    return ProbeOutcome.Success.builder()
        .container(
            ProbeContainer.builder()
                .format(probe.containerFormat())
                .duration(Optional.of(probe.duration()))
                .bitrate(OptionalLong.of(probe.bitrate()))
                .majorBrand(probe.majorBrand())
                .build())
        .streams(streams(probe))
        .keyframes(probe.keyframes())
        .chosenVideoStream(chosenVideoStream(probe));
  }

  // The stored rule chooses the probe's frame rate from the declared rates, or refuses when the
  // probe has none, so the outcome reads back the probe's frame rate.
  private static Optional<ChosenVideoStream> chosenVideoStream(MediaProbe probe) {
    if (probe.videoPlaybackFacts().isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        new ChosenVideoStream(
            probe.videoPlaybackFacts().get().streamIndex(), frameRateRule(probe.framerate())));
  }

  private static FrameRateRule frameRateRule(OptionalDouble framerate) {
    if (framerate.isEmpty()) {
      return VideoPlaybackFactsFixture.refusedRule();
    }

    return VideoPlaybackFactsFixture.declaredRateRule(declaredRate(framerate.getAsDouble()));
  }

  // The listed NTSC rates, such as 23.976, are whole rates times 1000/1001.
  private static Fraction declaredRate(double framerate) {
    var whole = (int) Math.round(framerate);
    if (Math.abs(framerate - whole) < 0.001) {
      return new Fraction(whole, 1);
    }

    return new Fraction((int) Math.round(framerate * 1.001) * 1000, 1001);
  }

  /**
   * Keyframes from zero through the media duration, one every {@code spacing}, in a millisecond
   * time base.
   */
  public static KeyframeKnowledge keyframesEvery(Duration spacing, Duration mediaDuration) {
    return keyframesAt(
        LongStream.iterate(
                0, time -> time <= mediaDuration.toMillis(), time -> time + spacing.toMillis())
            .mapToObj(Duration::ofMillis)
            .toArray(Duration[]::new));
  }

  /** Keyframes at these times, in a millisecond time base. */
  public static KeyframeKnowledge keyframesAt(Duration... times) {
    var keyframes =
        Stream.of(times)
            .map(time -> new KeyframePosition(time.toMillis(), time.toMillis()))
            .toList();
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(keyframes)
            .build());
  }

  /** Keyframes at these times in milliseconds, in a millisecond time base. */
  public static KeyframeKnowledge keyframesAtMillis(long... times) {
    return keyframesAt(Arrays.stream(times).mapToObj(Duration::ofMillis).toArray(Duration[]::new));
  }

  /** Keyframes that all present before zero, so none opens a segment of the media. */
  public static KeyframeKnowledge keyframesBeforeTheStart() {
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(
                List.of(new KeyframePosition(-4_000, -4_000), new KeyframePosition(-2_000, -2_000)))
            .build());
  }

  /**
   * Each keyframe knowledge that does not hold the source's keyframe positions, with every reason
   * that leaves the keyframes unavailable.
   */
  public static Stream<KeyframeKnowledge> keyframesThatAreNotKnown() {
    return Stream.concat(
        Stream.of(
            new KeyframeKnowledge.NotReported(),
            new KeyframeKnowledge.PacketScanRequired(KeyframePacketScanReason.NO_CONTAINER_INDEX)),
        Arrays.stream(KeyframesUnavailableReason.values()).map(KeyframeKnowledge.Unavailable::new));
  }

  private static List<StreamInfo> streams(MediaProbe probe) {
    if (!probe.streams().isEmpty()) {
      return probe.streams();
    }

    var video = videoStreamBuilder(probe).build();
    var streams = new ArrayList<StreamInfo>();
    streams.add(video);
    if (probe.audioCodec() == null) {
      return streams;
    }

    streams.add(
        audioStreamBuilder(probe.audioCodec())
            .index(video.index() + 1)
            .channels(probe.audioChannels())
            .bitrate(probe.audioBitrate())
            .audioProperties(
                probe
                    .audioChannelLayout()
                    .map(layout ->
                        AudioStreamProperties.builder().channelLayout(Optional.of(layout)).build()))
            .build());
    return streams;
  }
}
