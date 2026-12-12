package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Audio Steps Tests")
class AudioStepsTest {

  private static final String STEREO_STEPS = "aac 2 128000, aac 2 96000";
  private static final String STEREO_STEPS_WITH_LAYOUT = "aac 2 128000 stereo, aac 2 96000 stereo";

  @ParameterizedTest(name = "{0}")
  @MethodSource("surroundEncodes")
  @DisplayName(
      "Should step a surround encode through its codec's multichannel bitrates and then AAC stereo"
          + " when the session encodes the audio")
  void
      shouldStepASurroundEncodeThroughItsCodecsMultichannelBitratesAndThenAacStereoWhenTheSessionEncodesTheAudio(
          StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  static Stream<StepsCase> surroundEncodes() {
    return Stream.of(
        StepsCase.builder()
            .sessionAudio(
                encode("eac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(768_000L).build())
            .entries(entries(AudioCodec.EAC3, 6))
            .steps(
                List.of(
                    "eac3 6 768000",
                    "eac3 6 640000",
                    "eac3 6 448000",
                    "eac3 6 384000",
                    STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(
                encode("ac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(640_000L).build())
            .entries(entries(AudioCodec.AC3, 6))
            .steps(List.of("ac3 6 640000", "ac3 6 448000", "ac3 6 384000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(encode("aac", ChannelLayout.FIVE_POINT_ONE).bitrate(384_000L).build())
            .entries(entries(AudioCodec.AAC, 6))
            .steps(List.of("aac 6 384000", "aac 6 320000", STEREO_STEPS))
            .build());
  }

  // An AAC encode has at most six channels, so a copied AAC 7.1 track steps through AAC 5.1, which
  // needs no entry beyond the one that accepts AAC 7.1 (ADR 0050).
  @ParameterizedTest(name = "{0}")
  @MethodSource("aacAbove51")
  @DisplayName(
      "Should step a copied AAC track above 5.1 straight to AAC 5.1 before stereo when the track"
          + " has more than 5.1")
  void shouldStepACopiedAacTrackAbove51StraightToAac51BeforeStereoWhenTheTrackHasMoreThan51(
      StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  static Stream<StepsCase> aacAbove51() {
    var aac71 = StepsCase.builder().entries(entries(AudioCodec.AAC, 8));
    return Stream.of(
        aac71
            .sessionAudio(copy("aac").channels(8).bitrate(640_000L).build())
            .steps(List.of("aac 8 640000", "aac 6 320000", STEREO_STEPS))
            .build(),
        aac71
            .sessionAudio(copy("aac").channels(8).bitrate(400_000L).build())
            .steps(List.of("aac 8 400000", "aac 6 320000", STEREO_STEPS))
            .build());
  }

  // A copied codec that the server also encodes adds its own multichannel bitrates: the steps of
  // both codecs below the copy, highest bitrate first, the copied codec first at an equal bitrate.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesInACodecTheServerEncodes")
  @DisplayName(
      "Should step a copy through its own codec's and the server's encode's multichannel bitrates,"
          + " highest first, when the server encodes the copied codec")
  void
      shouldStepACopyThroughItsOwnCodecsAndTheServersEncodesMultichannelBitratesHighestFirstWhenTheServerEncodesTheCopiedCodec(
          StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  static Stream<StepsCase> copiesInACodecTheServerEncodes() {
    return Stream.of(
        StepsCase.builder()
            .sessionAudio(copy("ac3").channels(6).bitrate(640_000L).build())
            .entries(entries(AudioCodec.AC3, 6))
            .steps(List.of("ac3 6 640000", "ac3 6 448000", "ac3 6 384000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("ac3").channels(6).bitrate(640_000L).build())
            .entries(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .steps(List.of("ac3 6 640000", "ac3 6 448000", "ac3 6 384000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("aac").channels(6).bitrate(640_000L).build())
            .entries(aac51AndEac351())
            .steps(
                List.of(
                    "aac 6 640000", "eac3 6 448000", "eac3 6 384000", "aac 6 320000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("aac").channels(8).bitrate(512_000L).build())
            .entries(
                List.of(
                    aacEntryBuilder().maxChannels(8).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .steps(
                List.of(
                    "aac 8 512000", "eac3 6 448000", "eac3 6 384000", "aac 6 320000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("eac3").channels(8).bitrate(1_024_000L).build())
            .entries(entries(AudioCodec.EAC3, 8))
            .steps(
                List.of(
                    "eac3 8 1024000",
                    "eac3 6 640000",
                    "eac3 6 448000",
                    "eac3 6 384000",
                    STEREO_STEPS))
            .build());
  }

  // ADR 0050: a 3- or 4-channel copy keeps its channels in its own codec's steps only in a layout
  // the codec carries exactly: AAC 3.0 and 4.0 at 64 kb/s per full-band channel, AC-3 and E-AC-3
  // 2.1, 3.0, 4.0, quad and quad(side). The server's own encode of such a track stays stereo.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesOfThreeOrFourChannelsInALayoutTheirCodecCarries")
  @DisplayName(
      "Should step a copy of 3 or 4 channels through its own codec in the copy's layout before"
          + " stereo when the codec carries that layout exactly")
  void
      shouldStepACopyOf3Or4ChannelsThroughItsOwnCodecInTheCopysLayoutBeforeStereoWhenTheCodecCarriesThatLayoutExactly(
          LayoutStepsCase stepsCase) {
    assertLayoutSteps(stepsCase);
  }

  static Stream<LayoutStepsCase> copiesOfThreeOrFourChannelsInALayoutTheirCodecCarries() {
    return Stream.of(
        LayoutStepsCase.builder()
            .sessionAudio(copy("aac").channels(4).bitrate(384_000L).build())
            .trackLayout("4.0")
            .entries(entries(AudioCodec.AAC, 6))
            .steps(List.of("aac 4 384000 copy", "aac 4 256000 4.0", STEREO_STEPS_WITH_LAYOUT))
            .build(),
        LayoutStepsCase.builder()
            .sessionAudio(copy("aac").channels(3).bitrate(320_000L).build())
            .trackLayout("3.0")
            .entries(entries(AudioCodec.AAC, 6))
            .steps(List.of("aac 3 320000 copy", "aac 3 192000 3.0", STEREO_STEPS_WITH_LAYOUT))
            .build(),
        LayoutStepsCase.builder()
            .sessionAudio(copy("aac").channels(4).bitrate(384_000L).build())
            .trackLayout("4.0")
            .entries(aac51AndEac351())
            .steps(List.of("aac 4 384000 copy", "aac 4 256000 4.0", STEREO_STEPS_WITH_LAYOUT))
            .build(),
        ac3Copy("2.1", 3),
        ac3Copy("3.0", 3),
        ac3Copy("4.0", 4),
        ac3Copy("quad", 4),
        ac3Copy("quad(side)", 4),
        LayoutStepsCase.builder()
            .sessionAudio(copy("eac3").channels(4).bitrate(768_000L).build())
            .trackLayout("quad")
            .entries(entries(AudioCodec.EAC3, 6))
            .steps(
                List.of(
                    "eac3 4 768000 copy",
                    "eac3 4 640000 quad",
                    "eac3 4 448000 quad",
                    "eac3 4 384000 quad",
                    STEREO_STEPS_WITH_LAYOUT))
            .build());
  }

  // AAC writes 2.1 and quad as channel configuration 0, which Chromium refuses, and AC-3 and
  // E-AC-3 misplace 3.0(back) and 3.1 on AVFoundation (ADR 0050). A layout that the probe did not
  // store, or that ffprobe names only by its channels, is unknown.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesOfThreeOrFourChannelsInALayoutTheirCodecDoesNotCarry")
  @DisplayName(
      "Should step a copy of 3 or 4 channels straight to stereo when its codec does not carry the"
          + " copy's layout exactly")
  void shouldStepACopyOf3Or4ChannelsStraightToStereoWhenItsCodecDoesNotCarryTheCopysLayoutExactly(
      LayoutStepsCase stepsCase) {
    assertLayoutSteps(stepsCase);
  }

  static Stream<LayoutStepsCase> copiesOfThreeOrFourChannelsInALayoutTheirCodecDoesNotCarry() {
    return Stream.of(
        stereoOnlyCopy(AudioCodec.AAC, 4, "quad"),
        stereoOnlyCopy(AudioCodec.AAC, 4, "quad(side)"),
        stereoOnlyCopy(AudioCodec.AAC, 3, "2.1"),
        stereoOnlyCopy(AudioCodec.AAC, 3, "3.0(back)"),
        stereoOnlyCopy(AudioCodec.AAC, 4, null),
        stereoOnlyCopy(AudioCodec.AC3, 3, "3.0(back)"),
        stereoOnlyCopy(AudioCodec.AC3, 4, "3.1"),
        stereoOnlyCopy(AudioCodec.EAC3, 4, "4 channels (FL+FR+LFE+BC)"),
        stereoOnlyCopy(AudioCodec.EAC3, 3, null));
  }

  // A copy of 3 or 4 channels never steps above the channels that the codec's entry accepts.
  @Test
  @DisplayName(
      "Should step a copy of 4 channels straight to stereo when its codec's entry accepts fewer"
          + " channels than the copy")
  void
      shouldStepACopyOf4ChannelsStraightToStereoWhenItsCodecsEntryAcceptsFewerChannelsThanTheCopy() {
    assertLayoutSteps(
        LayoutStepsCase.builder()
            .sessionAudio(copy("ac3").channels(4).bitrate(640_000L).build())
            .trackLayout("4.0")
            .entries(entries(AudioCodec.AC3, 3))
            .steps(List.of("ac3 4 640000 copy", STEREO_STEPS_WITH_LAYOUT))
            .build());
  }

  // The server encodes E-AC-3 and then AC-3 in surround, but not Opus or FLAC.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesInACodecTheServerDoesNotEncode")
  @DisplayName(
      "Should step a copy through the server's encode only when the server does not encode the"
          + " copied codec")
  void shouldStepACopyThroughTheServersEncodeOnlyWhenTheServerDoesNotEncodeTheCopiedCodec(
      StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  static Stream<StepsCase> copiesInACodecTheServerDoesNotEncode() {
    return Stream.of(
        StepsCase.builder()
            .sessionAudio(copy("opus").channels(6).bitrate(450_000L).build())
            .entries(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.OPUS).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .steps(List.of("opus 6 450000", "eac3 6 448000", "eac3 6 384000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("flac").channels(6).bitrate(2_500_000L).build())
            .entries(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .steps(List.of("flac 6 2500000", "ac3 6 448000", "ac3 6 384000", STEREO_STEPS))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionAudioAtOrBelowAStepsBitrate")
  @DisplayName(
      "Should leave out a step when its bitrate is not below the bitrate of every step before it")
  void shouldLeaveOutAStepWhenItsBitrateIsNotBelowTheBitrateOfEveryStepBeforeIt(
      StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  // A copy at or below a multichannel bitrate skips that step, and a stereo encode at 128 kb/s
  // skips the 128 kb/s stereo step.
  static Stream<StepsCase> sessionAudioAtOrBelowAStepsBitrate() {
    return Stream.of(
        StepsCase.builder()
            .sessionAudio(copy("aac").channels(6).bitrate(384_000L).build())
            .entries(aac51AndEac351())
            .steps(List.of("aac 6 384000", "aac 6 320000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("aac").channels(6).bitrate(320_000L).build())
            .entries(aac51AndEac351())
            .steps(List.of("aac 6 320000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("eac3").channels(6).bitrate(384_000L).build())
            .entries(entries(AudioCodec.EAC3, 6))
            .steps(List.of("eac3 6 384000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("aac").channels(2).bitrate(256_000L).build())
            .entries(List.of(aacEntryBuilder().build()))
            .steps(List.of("aac 2 256000", STEREO_STEPS))
            .build(),
        StepsCase.builder()
            .sessionAudio(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build())
            .entries(List.of(aacEntryBuilder().build()))
            .steps(List.of(STEREO_STEPS))
            .build());
  }

  @Test
  @DisplayName(
      "Should step an AAC, AC-3 or E-AC-3 encode through its own codec when the server would"
          + " encode the track in another")
  void shouldStepALossyEncodeThroughItsOwnCodecWhenTheServerWouldEncodeTheTrackInAnother() {
    assertSteps(
        StepsCase.builder()
            .sessionAudio(encode("aac", ChannelLayout.FIVE_POINT_ONE).bitrate(384_000L).build())
            .entries(aac51AndEac351())
            .steps(List.of("aac 6 384000", "aac 6 320000", STEREO_STEPS))
            .build());
  }

  @Test
  @DisplayName(
      "Should keep a step at an Opus encode's bitrate when the encode counts more than its bitrate")
  void shouldKeepAStepAtAnOpusEncodesBitrateWhenTheEncodeCountsMoreThanItsBitrate() {
    assertSteps(
        StepsCase.builder()
            .sessionAudio(encode("opus", ChannelLayout.FIVE_POINT_ONE).bitrate(448_000L).build())
            .entries(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.OPUS).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .steps(List.of("opus 6 448000", "eac3 6 448000", "eac3 6 384000", STEREO_STEPS))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("monoTracks")
  @DisplayName("Should step a mono track only to AAC mono at 96 kb/s when the track is mono")
  void shouldStepAMonoTrackOnlyToAacMonoAt96KbpsWhenTheTrackIsMono(StepsCase stepsCase) {
    assertSteps(stepsCase);
  }

  static Stream<StepsCase> monoTracks() {
    return Stream.of(
        StepsCase.builder()
            .sessionAudio(encode("aac", ChannelLayout.MONO).bitrate(96_000L).build())
            .entries(List.of(aacEntryBuilder().build()))
            .steps(List.of("aac 1 96000"))
            .build(),
        StepsCase.builder()
            .sessionAudio(copy("ac3").channels(1).bitrate(128_000L).build())
            .entries(entries(AudioCodec.AC3, 6))
            .steps(List.of("ac3 1 128000", "aac 1 96000"))
            .build());
  }

  @Test
  @DisplayName(
      "Should step a surround track straight to AAC stereo when the player declares only stereo"
          + " AAC")
  void shouldStepASurroundTrackStraightToAacStereoWhenThePlayerDeclaresOnlyStereoAac() {
    var steps =
        stepsBelow(
            copy("flac").channels(6).bitrate(2_500_000L).build(),
            trackOf(6),
            defaultDeclarationBuilder()
                .audio(
                    List.of(
                        aacEntryBuilder().build(),
                        audioEntryBuilder(AudioCodec.FLAC).maxChannels(6).build()))
                .build());

    assertThat(describe(steps)).isEqualTo("flac 6 2500000, " + STEREO_STEPS);
  }

  @Test
  @DisplayName("Should encode every step below the session's audio when the session copies it")
  void shouldEncodeEveryStepBelowTheSessionsAudioWhenTheSessionCopiesIt() {
    var declaration = defaultDeclarationBuilder().audio(entries(AudioCodec.AC3, 6)).build();

    var steps =
        stepsBelow(copy("ac3").channels(6).bitrate(640_000L).build(), trackOf(6), declaration);

    assertThat(steps.highestFirst().subList(1, steps.highestFirst().size()))
        .isNotEmpty()
        .allSatisfy(
            step -> {
              assertThat(step.mode()).isEqualTo(AudioMode.TRANSCODE);
              assertThat(step.sourceCodecString()).isEmpty();
            });
    assertThat(steps.sessionAudio().mode()).isEqualTo(AudioMode.COPY);
  }

  // ADR 0050 prices multichannel AAC at 64 kb/s for each full-band channel: 320 kb/s for 5.0 as
  // for 5.1.
  @Test
  @DisplayName(
      "Should count every channel as full-band when a multichannel encode has no low-frequency"
          + " channel")
  void shouldCountEveryChannelAsFullBandWhenAMultichannelEncodeHasNoLowFrequencyChannel() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(5).build()))
            .build();

    var steps =
        stepsBelow(
            encode("aac", ChannelLayout.FIVE_POINT_ZERO).bitrate(384_000L).build(),
            trackOf(6),
            declaration);

    assertThat(describe(steps)).isEqualTo("aac 5 384000, aac 5 320000, " + STEREO_STEPS);
  }

  // A copied AAC 7.1 track beside an E-AC-3 entry: E-AC-3 and AC-3 write the side surround pair,
  // AAC writes 5.1 (ADR 0050).
  @Test
  @DisplayName("Should name the encoder's own layout on every step below the session's audio")
  void shouldNameTheEncodersOwnLayoutOnEveryStepBelowTheSessionsAudio() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().maxChannels(8).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .build();

    var steps =
        stepsBelow(
            copy("aac").channels(8).bitrate(512_000L).build(),
            new AudioTrackChannels(8, Optional.of("7.1")),
            declaration);

    assertThat(steps.highestFirst())
        .extracting(AudioDecision::channelLayout)
        .containsExactly(
            Optional.empty(),
            Optional.of(ChannelLayout.FIVE_POINT_ONE_SIDE),
            Optional.of(ChannelLayout.FIVE_POINT_ONE_SIDE),
            Optional.of(ChannelLayout.FIVE_POINT_ONE),
            Optional.of(ChannelLayout.STEREO),
            Optional.of(ChannelLayout.STEREO));
  }

  // A 7.0 track encodes in AAC 5.0, which AAC prices at 64 kb/s for each of its five channels.
  @Test
  @DisplayName("Should step a copied 7.0 AAC track through AAC 5.0 when AAC accepts 8 channels")
  void shouldStepACopied70AacTrackThroughAac50WhenAacAccepts8Channels() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(8).build()))
            .build();

    var steps =
        stepsBelow(
            copy("aac").channels(7).bitrate(448_000L).build(),
            new AudioTrackChannels(7, Optional.of("7.0")),
            declaration);

    assertThat(steps.highestFirst().get(1).channelLayout()).contains(ChannelLayout.FIVE_POINT_ZERO);
    assertThat(describe(steps)).isEqualTo("aac 7 448000, aac 5 320000, " + STEREO_STEPS);
  }

  @Test
  @DisplayName(
      "Should refuse audio steps when the session's audio, the track or the declaration is missing")
  void shouldRefuseAudioStepsWhenTheSessionsAudioTheTrackOrTheDeclarationIsMissing() {
    var declaration = defaultDeclarationBuilder().build();
    var sessionAudio = AudioDecision.stereoAac();
    var track = trackOf(2);

    assertThatNullPointerException()
        .isThrownBy(() -> AudioSteps.below(null, track, declaration))
        .withMessageContaining("sessionAudio");
    assertThatNullPointerException()
        .isThrownBy(() -> AudioSteps.below(sessionAudio, null, declaration))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> AudioSteps.below(sessionAudio, track, null))
        .withMessageContaining("declaration");
  }

  @ParameterizedTest(name = "FLAC counts {0} b/s")
  @CsvSource({"96000, 'flac 1 95000'", "96001, 'flac 1 95000, aac 1 96000'"})
  @DisplayName("Should keep only cheaper steps when framing changes the order")
  void shouldKeepOnlyCheaperStepsWhenFramingChangesTheOrder(long count, String expected) {
    var flac =
        encode("flac", ChannelLayout.MONO)
            .writtenSamples(Optional.of(new WrittenSamples(9_500, 16)))
            .bitrate(95_000L)
            .build();
    var declaration = defaultDeclarationBuilder().audio(entries(AudioCodec.FLAC, 1)).build();

    var steps =
        AudioSteps.below(flac, trackOf(1), declaration)
            .countedBy(step -> step.equals(flac) ? count : step.countedBitrate());

    assertThat(describe(steps)).isEqualTo(expected);
  }

  @Test
  @DisplayName(
      "Should step within the encode's own channels when an Opus encode holds fewer channels than"
          + " its track")
  void shouldStepWithinTheEncodesOwnChannelsWhenAnOpusEncodeHoldsFewerChannelsThanItsTrack() {
    var declaration = defaultDeclarationBuilder().audio(entries(AudioCodec.OPUS, 1)).build();
    var track = new AudioTrackChannels(2, Optional.of("stereo"));
    var opusMono = HlsAudioEncodes.opusEncode(declaration, track);

    var steps = stepsBelow(opusMono, track, declaration);

    assertThat(describe(steps)).isEqualTo("opus 1 96000, aac 1 96000");
  }

  @Test
  @DisplayName("Should keep only the session's audio when the session has no audio")
  void shouldKeepOnlyTheSessionsAudioWhenTheSessionHasNoAudio() {
    var steps = stepsBelow(AudioDecision.none(), trackOf(2), defaultDeclarationBuilder().build());

    assertThat(steps.highestFirst()).containsExactly(AudioDecision.none());
    assertThat(steps.sessionAudio()).isEqualTo(AudioDecision.none());
  }

  @Test
  @DisplayName("Should refuse audio steps when they hold no session audio")
  void shouldRefuseAudioStepsWhenTheyHoldNoSessionAudio() {
    var noSteps = List.<AudioDecision>of();

    assertThatThrownBy(() -> new AudioSteps(noSteps)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesCappedAtABitrate")
  @DisplayName(
      "Should take the highest of an encode's own bitrates at or below a cap, or its lowest when"
          + " none is")
  void shouldTakeTheHighestOfAnEncodesOwnBitratesAtOrBelowACapOrItsLowestWhenNoneIs(
      BitrateCapCase capCase) {
    assertThat(AudioSteps.cappedAt(capCase.encode(), capCase.cap()))
        .isEqualTo(capCase.encode().toBuilder().bitrate(capCase.expected()).build());
  }

  static Stream<BitrateCapCase> encodesCappedAtABitrate() {
    return Stream.of(
        BitrateCapCase.builder()
            .scenario("E-AC-3 5.1 under 500 kb/s")
            .encode(encode("eac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(768_000L).build())
            .cap(500_000L)
            .expected(448_000L)
            .build(),
        BitrateCapCase.builder()
            .scenario("AC-3 5.1 under 300 kb/s")
            .encode(encode("ac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(640_000L).build())
            .cap(300_000L)
            .expected(384_000L)
            .build(),
        BitrateCapCase.builder()
            .scenario("AAC 5.0 under 1,000 kb/s")
            .encode(encode("aac", ChannelLayout.FIVE_POINT_ZERO).bitrate(384_000L).build())
            .cap(1_000_000L)
            .expected(384_000L)
            .build(),
        BitrateCapCase.builder()
            .scenario("AAC 5.0 under 350 kb/s")
            .encode(encode("aac", ChannelLayout.FIVE_POINT_ZERO).bitrate(384_000L).build())
            .cap(350_000L)
            .expected(320_000L)
            .build(),
        BitrateCapCase.builder()
            .scenario("AAC stereo under 100 kb/s")
            .encode(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build())
            .cap(100_000L)
            .expected(96_000L)
            .build(),
        BitrateCapCase.builder()
            .scenario("E-AC-3 stereo under 96 kb/s")
            .encode(encode("eac3", ChannelLayout.STEREO).bitrate(128_000L).build())
            .cap(96_000L)
            .expected(128_000L)
            .build());
  }

  @Test
  @DisplayName("Should refuse to cap an encode's bitrate when the encode is missing")
  void shouldRefuseToCapAnEncodesBitrateWhenTheEncodeIsMissing() {
    assertThatNullPointerException()
        .isThrownBy(() -> AudioSteps.cappedAt(null, 128_000L))
        .withMessageContaining("encode");
  }

  // Stereo AAC, which every declaration carries, beside one surround entry for the codec.
  private static List<AudioCapabilityEntry> entries(AudioCodec codec, int maxChannels) {
    if (codec == AudioCodec.AAC) {
      return List.of(aacEntryBuilder().maxChannels(maxChannels).build());
    }

    return List.of(
        aacEntryBuilder().build(), audioEntryBuilder(codec).maxChannels(maxChannels).build());
  }

  private static List<AudioCapabilityEntry> aac51AndEac351() {
    return List.of(
        aacEntryBuilder().maxChannels(6).build(),
        audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build());
  }

  private static AudioDecision.AudioDecisionBuilder encode(String codec, ChannelLayout layout) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout));
  }

  private static AudioDecision.AudioDecisionBuilder copy(String codec) {
    return AudioDecision.builder()
        .mode(AudioMode.COPY)
        .codec(codec)
        .sourceCodecString(Optional.of("copied"));
  }

  // A copied AC-3 track at 640 kb/s, whose steps keep its layout at 448 and 384 kb/s.
  private static LayoutStepsCase ac3Copy(String layout, int channels) {
    return LayoutStepsCase.builder()
        .sessionAudio(copy("ac3").channels(channels).bitrate(640_000L).build())
        .trackLayout(layout)
        .entries(entries(AudioCodec.AC3, 6))
        .steps(
            List.of(
                "ac3 %d 640000 copy".formatted(channels),
                "ac3 %d 448000 %s".formatted(channels, layout),
                "ac3 %d 384000 %s".formatted(channels, layout),
                STEREO_STEPS_WITH_LAYOUT))
        .build();
  }

  // A copy at 640 kb/s beside a surround entry for its codec, whose only lower steps are stereo.
  private static LayoutStepsCase stereoOnlyCopy(AudioCodec codec, int channels, String layout) {
    var name = codec.probedName();
    return LayoutStepsCase.builder()
        .sessionAudio(copy(name).channels(channels).bitrate(640_000L).build())
        .trackLayout(layout)
        .entries(entries(codec, 6))
        .steps(List.of("%s %d 640000 copy".formatted(name, channels), STEREO_STEPS_WITH_LAYOUT))
        .build();
  }

  private static void assertLayoutSteps(LayoutStepsCase stepsCase) {
    var declaration = defaultDeclarationBuilder().audio(stepsCase.entries()).build();
    var sessionAudio = stepsCase.sessionAudio();
    var track =
        new AudioTrackChannels(
            sessionAudio.channels(), Optional.ofNullable(stepsCase.trackLayout()));

    var steps = stepsBelow(sessionAudio, track, declaration);

    assertThat(
            String.join(
                ", ",
                steps.highestFirst().stream()
                    .map(
                        step ->
                            "%s %d %d %s"
                                .formatted(
                                    step.codec(),
                                    step.channels(),
                                    step.bitrate(),
                                    step.channelLayout()
                                        .map(ChannelLayout::getFfmpegName)
                                        .orElse("copy")))
                    .toList()))
        .isEqualTo(String.join(", ", stepsCase.steps()));
  }

  // A track whose layout the probe did not store.
  private static AudioTrackChannels trackOf(int channels) {
    return new AudioTrackChannels(channels, Optional.empty());
  }

  private static void assertSteps(StepsCase stepsCase) {
    var declaration = defaultDeclarationBuilder().audio(stepsCase.entries()).build();

    var sessionAudio = stepsCase.sessionAudio();
    var steps = stepsBelow(sessionAudio, trackOf(sessionAudio.channels()), declaration);

    assertThat(describe(steps)).isEqualTo(String.join(", ", stepsCase.steps()));
  }

  private static AudioSteps stepsBelow(
      AudioDecision audio, AudioTrackChannels track, ClientCapabilityDeclaration declaration) {
    return AudioSteps.below(audio, track, declaration).countedBy(AudioDecision::countedBitrate);
  }

  private static String describe(AudioSteps steps) {
    return String.join(
        ", ",
        steps.highestFirst().stream()
            .map(step -> step.codec() + " " + step.channels() + " " + step.bitrate())
            .toList());
  }

  // Each step as "codec channels bitrate layout", such as "aac 4 256000 4.0", highest first; the
  // copy names no layout. trackLayout is ffprobe's name for the track's layout, or null when the
  // probe stored none.
  @Builder
  record LayoutStepsCase(
      AudioDecision sessionAudio,
      String trackLayout,
      List<AudioCapabilityEntry> entries,
      List<String> steps) {}

  // Each step as "codec channels bitrate", such as "eac3 6 768000", highest first.
  @Builder
  record StepsCase(
      AudioDecision sessionAudio, List<AudioCapabilityEntry> entries, List<String> steps) {}

  @Builder
  record BitrateCapCase(String scenario, AudioDecision encode, long cap, long expected) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
