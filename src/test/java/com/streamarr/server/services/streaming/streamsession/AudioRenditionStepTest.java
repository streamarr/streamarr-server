package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.TrackLayout;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Step Tests")
class AudioRenditionStepTest {

  private static final TrackLayout FIVE_POINT_ZERO = new TrackLayout("5.0(side)", 5);
  private static final TrackLayout QUAD = new TrackLayout("quad", 4);
  private static final long VIDEO_BITRATE = 800_000L;
  private static final Duration MEDIA_END = Duration.ofSeconds(7_200);

  private final AudioSessionRig rig = new AudioSessionRig();

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
  }

  // Mono AAC costs 96,000 b/s. FLAC counts 96,000 or 95,000 before its 2,646 b/s of framing.
  @ParameterizedTest(name = "{0}, {1} Hz")
  @CsvSource({
    "COPY_OR_ENCODE, 9600, 98646",
    "ENCODE_ONLY, 9600, 98646",
    "COPY_OR_ENCODE, 9500, 97646",
    "ENCODE_ONLY, 9500, 97646"
  })
  @DisplayName("Should keep the video when mono AAC costs less than framed FLAC")
  void shouldKeepTheVideoWhenMonoAacCostsLessThanFramedFlac(
      VideoFormatConstraint video, int rate, int framed) {
    var request =
        StepRequest.builder()
            .tracks(
                List.of(
                    english("pcm_s16le", new TrackLayout("mono", 1))
                        .isDefault(true)
                        .sampleRate(OptionalInt.of(rate))
                        .bitDepth(OptionalInt.of(16))))
            .declaration(declaring(upTo(AudioCodec.FLAC, 1)))
            .videoFormatConstraint(video);

    assertThat(deliveredWithBudget(request, framed))
        .containsExactly(encoded(1, "flac", 1).at(10L * rate));
    assertThat(deliveredWithBudget(request, framed - 1))
        .containsExactly(encoded(1, "aac", 1).at(96_000));
  }

  // 8 kHz × 8 channels × 10 bits ties E-AC-3 at 640 kb/s before 120 FLAC or 12 ALAC frames.
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "FLAC, COPY_OR_ENCODE, 642646",
    "FLAC, ENCODE_ONLY, 642646",
    "ALAC, COPY_OR_ENCODE, 640342",
    "ALAC, ENCODE_ONLY, 640342"
  })
  @DisplayName("Should take the first E-AC-3 step when framing breaks the tie")
  void shouldTakeTheFirstEac3StepWhenFramingBreaksTheTie(
      AudioCodec codec, VideoFormatConstraint video, int framed) {
    var request =
        StepRequest.builder()
            .tracks(
                List.of(
                    english(codec.probedName(), STEREO)
                        .isDefault(true)
                        .bitrate(OptionalLong.of(320_000)),
                    french("pcm_s16le", new TrackLayout("7.1(wide)", 8))
                        .sampleRate(OptionalInt.of(8_000))
                        .bitDepth(OptionalInt.of(16))))
            .declaration(declaring(upTo(codec, 8), upTo(AudioCodec.EAC3, 6)))
            .videoFormatConstraint(video);

    assertThat(deliveredWithBudget(request, framed))
        .containsExactly(
            copied(1, codec.probedName(), 2).at(320_000),
            encoded(2, codec.probedName(), 8).at(640_000));
    assertThat(deliveredWithBudget(request, framed - 1).getLast())
        .isEqualTo(encoded(2, "eac3", 6).at(640_000));
  }

  private List<Delivered> deliveredWithBudget(
      StepRequest.StepRequestBuilder builder, int audioBudget) {
    var request = builder.maxBitrate(Math.toIntExact(VIDEO_BITRATE + audioBudget)).build();
    var session = createSession(request);
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo())
        .isEqualTo(request.videoFormatConstraint() == VideoFormatConstraint.COPY_OR_ENCODE);
    return delivered(session);
  }

  @Test
  @DisplayName(
      "Should step the larger copied AAC track to AAC 5.1 at 320 kb/s and keep the default's copy"
          + " when the maximum bitrate is 1,150 kb/s")
  void shouldStepTheLargerCopiedAacTrackAndKeepTheDefaultsCopyWhenTheMaximumIs1150Kbps() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("aac", SURROUND).bitrate(OptionalLong.of(384_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_150_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(copied(1, "aac", 2).at(128_000L), encoded(2, "aac", 6).at(320_000L));
  }

  @Test
  @DisplayName(
      "Should name the audio lowered for the maximum bitrate when the step lowers only another"
          + " track than the default")
  void shouldNameTheAudioLoweredForTheMaximumBitrateWhenTheStepLowersOnlyAnotherTrack() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("aac", SURROUND).bitrate(OptionalLong.of(384_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_150_000)
                .build());

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
  }

  @Test
  @DisplayName(
      "Should step through the encode's own codec when the step track's rendition is an AAC, AC-3"
          + " or E-AC-3 encode")
  void shouldStepThroughTheEncodesOwnCodecWhenTheStepTracksRenditionIsALossyEncode() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("ac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_150_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(copied(1, "aac", 2).at(128_000L), encoded(2, "aac", 6).at(320_000L));
  }

  @Test
  @DisplayName(
      "Should cap every rendition by the ladder's step from the largest rendition when the video"
          + " is encoded")
  void shouldCapEveryRenditionByTheLaddersStepFromTheLargestRenditionWhenTheVideoIsEncoded() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("eac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_000_000)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .build());

    assertThat(delivered(session))
        .containsExactly(copied(1, "aac", 2).at(128_000L), encoded(2, "aac", 2).at(128_000L));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoFormatConstraint.class,
      names = {"COPY_OR_ENCODE", "ENCODE_ONLY"})
  @DisplayName(
      "Should keep a capped rendition at its own bitrate when the step's codec would encode it at"
          + " a higher one")
  void shouldKeepACappedRenditionAtItsOwnBitrateWhenTheStepsCodecWouldEncodeItAtAHigherOne(
      VideoFormatConstraint videoFormatConstraint) {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("eac3", SURROUND).isDefault(true).bitrate(OptionalLong.of(640_000)),
                        french("eac3", STEREO).bitrate(OptionalLong.of(96_000))))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.AAC, 2)))
                .maxBitrate(1_000_000)
                .videoFormatConstraint(videoFormatConstraint)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 2).at(128_000L), encoded(2, "aac", 2).at(96_000L));
  }

  @Test
  @DisplayName(
      "Should keep a capped rendition within its own channels when the step's codec would encode"
          + " more of them")
  void shouldKeepACappedRenditionWithinItsOwnChannelsWhenTheStepsCodecWouldEncodeMoreOfThem() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", SURROUND).isDefault(true).bitrate(OptionalLong.of(640_000)),
                        french("ac3", QUAD).bitrate(OptionalLong.of(192_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_250_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "eac3", 6).at(448_000L), encoded(2, "eac3", 2).at(128_000L));
  }

  @Test
  @DisplayName(
      "Should step the step track within its rendition's own channels when its FLAC encode holds"
          + " fewer channels than the track")
  void shouldStepTheStepTrackWithinItsRenditionsOwnChannelsWhenItsFlacEncodeHoldsFewerChannels() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("flac", STEREO)
                            .isDefault(true)
                            .bitDepth(OptionalInt.of(16))
                            .bitrate(OptionalLong.of(700_000)),
                        french("ac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                .declaration(declaring(upTo(AudioCodec.FLAC, 2), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_500_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 2).at(128_000L), encoded(2, "aac", 2).at(128_000L));
  }

  @Test
  @DisplayName(
      "Should step from the default track's encoded rendition when its copy ends early and the"
          + " encode is the largest rendition")
  void
      shouldStepFromTheDefaultTracksEncodedRenditionWhenItsCopyEndsEarlyAndTheEncodeIsTheLargestRendition() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO)
                            .isDefault(true)
                            .bitrate(OptionalLong.of(96_000))
                            .endTime(Optional.of(MEDIA_END.dividedBy(2))),
                        french("aac", STEREO)
                            .bitrate(OptionalLong.of(64_000))
                            .endTime(Optional.of(MEDIA_END))))
                .declaration(declaring())
                .maxBitrate(900_000)
                .videoEnd(Optional.of(MEDIA_END))
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 2).at(96_000L), copied(2, "aac", 2).at(64_000L));
  }

  @Test
  @DisplayName(
      "Should step from the default track when it ties with another track for the largest"
          + " rendition")
  void shouldStepFromTheDefaultTrackWhenItTiesWithAnotherTrackForTheLargestRendition() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", SURROUND).isDefault(true).bitrate(OptionalLong.of(384_000)),
                        french("aac", FIVE_POINT_ZERO).bitrate(OptionalLong.of(384_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_150_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 6).at(320_000L), encoded(2, "aac", 5).at(320_000L));
  }

  @Test
  @DisplayName(
      "Should step from the first track in stream order when tracks other than the default tie"
          + " for the largest rendition")
  void shouldStepFromTheFirstTrackInStreamOrderWhenTracksOtherThanTheDefaultTie() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("aac", FIVE_POINT_ZERO).bitrate(OptionalLong.of(384_000)),
                        german("aac", SURROUND).bitrate(OptionalLong.of(384_000))))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_150_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(
            copied(1, "aac", 2).at(128_000L),
            encoded(2, "aac", 5).at(320_000L),
            encoded(3, "aac", 5).at(320_000L));
  }

  @Test
  @DisplayName("Should step from the default track when a copied rendition's bitrate is unknown")
  void shouldStepFromTheDefaultTrackWhenACopiedRenditionsBitrateIsUnknown() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                        french("aac", SURROUND)))
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_000_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 2).at(96_000L), encoded(2, "aac", 2).at(96_000L));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stepTracksWithoutStepsOfTheirOwn")
  @DisplayName(
      "Should step through the E-AC-3 encode that the server would choose for the step track when"
          + " the step track's rendition is a FLAC, ALAC or Opus encode")
  void shouldStepThroughTheEac3EncodeWhenTheStepTracksRenditionIsAFlacAlacOrOpusEncode(
      StepCase stepCase) {
    var session = createSession(stepCase.request());

    assertThat(delivered(session)).containsExactlyElementsOf(stepCase.expected());
  }

  static Stream<StepCase> stepTracksWithoutStepsOfTheirOwn() {
    return Stream.of(
        StepCase.builder()
            .scenario("a FLAC encode of a DTS core default track")
            .request(
                StepRequest.builder()
                    .tracks(
                        List.of(
                            english("dts", SURROUND)
                                .isDefault(true)
                                .audioProfile(Optional.of("DTS"))
                                .bitrate(OptionalLong.of(1_509_000)),
                            french("aac", STEREO).bitrate(OptionalLong.of(128_000))))
                    .declaration(declaring(upTo(AudioCodec.FLAC, 6), upTo(AudioCodec.EAC3, 6)))
                    .maxBitrate(1_300_000)
                    .build())
            .expected(
                List.of(encoded(1, "eac3", 6).at(448_000L), encoded(2, "eac3", 2).at(128_000L)))
            .build(),
        StepCase.builder()
            .scenario("an ALAC encode beside a copied ALAC default track")
            .request(
                StepRequest.builder()
                    .tracks(
                        List.of(
                            english("alac", STEREO)
                                .isDefault(true)
                                .bitDepth(OptionalInt.of(16))
                                .bitrate(OptionalLong.of(700_000)),
                            french("ac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                    .declaration(declaring(upTo(AudioCodec.ALAC, 6), upTo(AudioCodec.EAC3, 6)))
                    .maxBitrate(1_300_000)
                    .build())
            .expected(
                List.of(encoded(1, "eac3", 2).at(128_000L), encoded(2, "eac3", 6).at(448_000L)))
            .build(),
        StepCase.builder()
            .scenario("an Opus encode beside a copied Opus default track")
            .request(
                StepRequest.builder()
                    .tracks(
                        List.of(
                            english("opus", STEREO)
                                .isDefault(true)
                                .bitrate(OptionalLong.of(160_000)),
                            french("ac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                    .declaration(declaring(upTo(AudioCodec.OPUS, 6), upTo(AudioCodec.EAC3, 6)))
                    .maxBitrate(1_250_000)
                    .build())
            .expected(
                List.of(encoded(1, "eac3", 2).at(128_000L), encoded(2, "eac3", 6).at(448_000L)))
            .build());
  }

  @Test
  @DisplayName(
      "Should step through the copied codec's own steps when the step track is a copied AC-3"
          + " track")
  void shouldStepThroughTheCopiedCodecsOwnStepsWhenTheStepTrackIsACopiedAc3Track() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("ac3", STEREO).isDefault(true).bitrate(OptionalLong.of(192_000)),
                        french("ac3", SURROUND).bitrate(OptionalLong.of(640_000))))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_300_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(copied(1, "ac3", 2).at(192_000L), encoded(2, "ac3", 6).at(448_000L));
  }

  @Test
  @DisplayName(
      "Should step through the server's E-AC-3 encode only when the step track is a copied FLAC"
          + " track")
  void shouldStepThroughTheServersEac3EncodeOnlyWhenTheStepTrackIsACopiedFlacTrack() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("flac", STEREO)
                            .isDefault(true)
                            .bitDepth(OptionalInt.of(16))
                            .bitrate(OptionalLong.of(900_000)),
                        french("flac", SURROUND)
                            .bitDepth(OptionalInt.of(16))
                            .bitrate(OptionalLong.of(3_000_000))))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_500_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "eac3", 2).at(128_000L), encoded(2, "eac3", 6).at(640_000L));
  }

  // ADR 0043: the server never encodes TrueHD, so under the step the other TrueHD copy takes the
  // step's E-AC-3 encode too.
  @Test
  @DisplayName(
      "Should step through the server's E-AC-3 encode when the step track is a copied TrueHD track")
  void shouldStepThroughTheServersEac3EncodeWhenTheStepTrackIsACopiedTrueHdTrack() {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("truehd", SEVEN_ONE)
                            .isDefault(true)
                            .bitDepth(OptionalInt.of(24))
                            .bitrate(OptionalLong.of(4_000_000)),
                        french("truehd", SURROUND)
                            .bitDepth(OptionalInt.of(24))
                            .bitrate(OptionalLong.of(3_000_000))))
                .declaration(declaring(upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.EAC3, 6)))
                .maxBitrate(1_500_000)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "eac3", 6).at(640_000L), encoded(2, "eac3", 6).at(640_000L));
  }

  @ParameterizedTest(name = "audio track position {0}")
  @MethodSource("audioTrackPositions")
  @DisplayName(
      "Should take the same step from the largest rendition when the session starts on either"
          + " track")
  void shouldTakeTheSameStepFromTheLargestRenditionWhenTheSessionStartsOnEitherTrack(
      OptionalInt audioTrackPosition) {
    var session =
        createSession(
            StepRequest.builder()
                .tracks(
                    List.of(
                        english("eac3", SURROUND).isDefault(true).bitrate(OptionalLong.of(640_000)),
                        french("aac", STEREO).bitrate(OptionalLong.of(96_000))))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.AAC, 6)))
                .maxBitrate(1_000_000)
                .audioTrackPosition(audioTrackPosition)
                .build());

    assertThat(delivered(session))
        .containsExactly(encoded(1, "aac", 2).at(128_000L), copied(2, "aac", 2).at(96_000L));
  }

  static Stream<OptionalInt> audioTrackPositions() {
    return Stream.of(OptionalInt.empty(), OptionalInt.of(1));
  }

  private StreamSession createSession(StepRequest request) {
    return rig.createSession(
        sessionWith(request.tracks())
            .probe(defaultProbeBuilder().bitrate(0))
            .videoBitrate(OptionalLong.of(VIDEO_BITRATE))
            .videoEnd(request.videoEnd())
            .declaration(request.declaration())
            .audioTrackPosition(request.audioTrackPosition())
            .videoFormatConstraint(request.videoFormatConstraint())
            .options(
                StreamingOptions.builder()
                    .quality(VideoQuality.AUTO)
                    .maxBitrate(request.maxBitrate())));
  }

  private static List<Delivered> delivered(StreamSession session) {
    var delivery = session.getTranscodeDecision().audioDelivery();
    assertThat(delivery).isInstanceOf(SessionAudioDelivery.Renditions.class);
    return ((SessionAudioDelivery.Renditions) delivery)
        .renditions().stream().map(Delivered::of).toList();
  }

  private static StreamInfo.StreamInfoBuilder french(String codec, TrackLayout layout) {
    return english(codec, layout).language(Optional.of("fre"));
  }

  private static StreamInfo.StreamInfoBuilder german(String codec, TrackLayout layout) {
    return english(codec, layout).language(Optional.of("ger"));
  }

  private static Delivered copied(int streamIndex, String codec, int channels) {
    return Delivered.builder()
        .streamIndex(streamIndex)
        .mode(AudioMode.COPY)
        .codec(codec)
        .channels(channels)
        .build();
  }

  private static Delivered encoded(int streamIndex, String codec, int channels) {
    return Delivered.builder()
        .streamIndex(streamIndex)
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(channels)
        .build();
  }

  @Builder(toBuilder = true)
  record Delivered(
      int streamIndex, @NonNull AudioMode mode, @NonNull String codec, int channels, long bitrate) {

    static Delivered of(AudioRendition rendition) {
      var decision = rendition.decision();
      return Delivered.builder()
          .streamIndex(rendition.streamIndex())
          .mode(decision.mode())
          .codec(decision.codec())
          .channels(decision.channels())
          .bitrate(decision.bitrate())
          .build();
    }

    Delivered at(long deliveredBitrate) {
      return toBuilder().bitrate(deliveredBitrate).build();
    }
  }

  @Builder
  record StepRequest(
      @NonNull List<StreamInfo.StreamInfoBuilder> tracks,
      @NonNull ClientCapabilityDeclaration declaration,
      int maxBitrate,
      @NonNull OptionalInt audioTrackPosition,
      @NonNull VideoFormatConstraint videoFormatConstraint,
      @NonNull Optional<Duration> videoEnd) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    static class StepRequestBuilder {
      private OptionalInt audioTrackPosition = OptionalInt.empty();
      private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
      private Optional<Duration> videoEnd = Optional.empty();
    }
  }

  @Builder
  record StepCase(
      @NonNull String scenario, @NonNull StepRequest request, @NonNull List<Delivered> expected) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
