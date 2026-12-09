package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.fixtures.ProbeFixture;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("HLS Audio Encodes Tests")
class HlsAudioEncodesTest {

  // FFmpeg's speakers of each FLAC layout that a padded track takes.
  private static final Map<String, List<String>> PADDED_FLAC_LAYOUT_SPEAKERS =
      Map.of(
          "5.1(side)", List.of("FL", "FR", "FC", "LFE", "SL", "SR"),
          "6.1", List.of("FL", "FR", "FC", "LFE", "BC", "SL", "SR"),
          "7.1", List.of("FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR"));

  // Two AC-3 entries accept up to 2 and up to 6 channels, so AC-3 accepts up to 6.
  @Test
  @DisplayName(
      "Should take the largest maximum of a codec's entries for HLS when several entries name it")
  void shouldTakeTheLargestMaximumOfACodecsEntriesForHlsWhenSeveralEntriesNameIt() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(2).build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    assertThat(HlsAudioEncodes.channelMaximum(declaration, "ac3")).hasValue(6);
  }

  @Test
  @DisplayName("Should accept no channels for a codec when only an entry outside HLS names it")
  void shouldAcceptNoChannelsForACodecWhenOnlyAnEntryOutsideHlsNamesIt() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).hls(false).build()))
            .build();

    assertThat(HlsAudioEncodes.channelMaximum(declaration, "eac3")).isEmpty();
  }

  // FFmpeg's E-AC-3 encoder stops at 5.1, so a 7.1 track encodes E-AC-3 5.1.
  @ParameterizedTest
  @ValueSource(ints = {8, 6})
  @DisplayName(
      "Should encode E-AC-3 with at most 5.1 when the player declares 7.1 E-AC-3 and the track has"
          + " more than two channels")
  void shouldEncodeEac3WithAtMost51WhenThePlayerDeclares71Eac3AndTheTrackHasMoreThanTwoChannels(
      int trackChannels) {
    assertThat(HlsAudioEncodes.forTrack(stereoAacAnd71Eac3(), trackOf(trackChannels)))
        .isEqualTo(encode("eac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(768_000L).build());
  }

  static Stream<AudioDecision> aacEncodesOfStereoAndMonoTracks() {
    return Stream.of(
        encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build(),
        encode("aac", ChannelLayout.MONO).bitrate(96_000L).build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("aacEncodesOfStereoAndMonoTracks")
  @DisplayName(
      "Should encode AAC with the track's channels when the track has at most two channels")
  void shouldEncodeAacWithTheTracksChannelsWhenTheTrackHasAtMostTwoChannels(
      AudioDecision expected) {
    assertThat(HlsAudioEncodes.forTrack(stereoAacAnd71Eac3(), trackOf(expected.channels())))
        .isEqualTo(expected);
  }

  // FFmpeg's AC-3 and E-AC-3 encoders stop at 5.1, and an AAC encode has at most six channels
  // (ADR 0050), so each writes a 7.1 track in its own 5.1 layout.
  static Stream<MultichannelEncode> codecsTheServerEncodesInSurround() {
    return Stream.of(
        MultichannelEncode.builder()
            .codec("aac")
            .trackChannels(8)
            .encode(encode("aac", ChannelLayout.FIVE_POINT_ONE).bitrate(384_000L).build())
            .build(),
        MultichannelEncode.builder()
            .codec("ac3")
            .trackChannels(8)
            .encode(encode("ac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(640_000L).build())
            .build(),
        MultichannelEncode.builder()
            .codec("eac3")
            .trackChannels(6)
            .encode(encode("eac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(768_000L).build())
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("codecsTheServerEncodesInSurround")
  @DisplayName(
      "Should encode the codec with the track's channels up to the codec's 5.1 layout when the"
          + " server encodes the codec")
  void shouldEncodeTheCodecWithTheTracksChannelsUpToTheCodecs51LayoutWhenTheServerEncodesTheCodec(
      MultichannelEncode expected) {
    var encode =
        HlsAudioEncodes.multichannelEncode(
            everyCodecIn71(), expected.codec(), trackOf(expected.trackChannels()));

    assertThat(encode).contains(expected.encode());
  }

  static Stream<MultichannelEncode> encodesThatKeepAtMostTwoChannels() {
    return Stream.of(
        MultichannelEncode.builder().codec("ac3").trackChannels(2).build(),
        MultichannelEncode.builder().codec("flac").trackChannels(6).build());
  }

  // The player declares FLAC 7.1, but the server does not encode FLAC.
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesThatKeepAtMostTwoChannels")
  @DisplayName(
      "Should offer no multichannel encode when the track has at most two channels or the server"
          + " does not encode the codec")
  void
      shouldOfferNoMultichannelEncodeWhenTheTrackHasAtMostTwoChannelsOrTheServerDoesNotEncodeTheCodec(
          MultichannelEncode request) {
    assertThat(
            HlsAudioEncodes.multichannelEncode(
                everyCodecIn71(), request.codec(), trackOf(request.trackChannels())))
        .isEmpty();
  }

  // A track with more channels than a maximum of 3 or 4 has no layout of its own at that count.
  @ParameterizedTest
  @ValueSource(ints = {3, 4})
  @DisplayName(
      "Should encode AAC stereo when a channel maximum of 3 or 4 caps every codec below the track's"
          + " channels")
  void shouldEncodeAacStereoWhenAChannelMaximumOf3Or4CapsEveryCodecBelowTheTracksChannels(
      int channelMaximum) {
    assertThat(HlsAudioEncodes.forTrack(everyCodecWithMaximum(channelMaximum), trackOf(6)))
        .isEqualTo(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build());
  }

  static Stream<MultichannelEncode> encodesThatAMaximumOf5Caps() {
    return Stream.of(
        MultichannelEncode.builder()
            .codec("aac")
            .trackChannels(6)
            .encode(encode("aac", ChannelLayout.FIVE_POINT_ZERO).bitrate(384_000L).build())
            .build(),
        MultichannelEncode.builder()
            .codec("ac3")
            .trackChannels(8)
            .encode(encode("ac3", ChannelLayout.FIVE_POINT_ZERO_SIDE).bitrate(640_000L).build())
            .build(),
        MultichannelEncode.builder()
            .codec("eac3")
            .trackChannels(6)
            .encode(encode("eac3", ChannelLayout.FIVE_POINT_ZERO_SIDE).bitrate(768_000L).build())
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesThatAMaximumOf5Caps")
  @DisplayName(
      "Should encode 5 channels at the codec's 5.1 bitrate when a channel maximum of 5 caps the"
          + " track")
  void shouldEncode5ChannelsAtTheCodecs51BitrateWhenAChannelMaximumOf5CapsTheTrack(
      MultichannelEncode expected) {
    var encode =
        HlsAudioEncodes.multichannelEncode(
            everyCodecWithMaximum(5), expected.codec(), trackOf(expected.trackChannels()));

    assertThat(encode).contains(expected.encode());
  }

  @Test
  @DisplayName("Should encode AAC 5.1 when a channel maximum of 7 caps an 8-channel track")
  void shouldEncodeAac51WhenAChannelMaximumOf7CapsAn8ChannelTrack() {
    assertThat(HlsAudioEncodes.multichannelEncode(everyCodecWithMaximum(7), "aac", trackOf(8)))
        .contains(encode("aac", ChannelLayout.FIVE_POINT_ONE).bitrate(384_000L).build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesUnderAChannelMaximum")
  @DisplayName(
      "Should keep an encode within a channel maximum, or encode the fewer channels its codec"
          + " writes under that maximum when the encode has more")
  void shouldKeepAnEncodeWithinAChannelMaximumOrEncodeTheFewerChannelsWhenTheEncodeHasMore(
      ChannelCapCase capCase) {
    assertThat(HlsAudioEncodes.withAtMostChannels(capCase.encode(), capCase.maximum()))
        .isEqualTo(capCase.expected());
  }

  static Stream<ChannelCapCase> encodesUnderAChannelMaximum() {
    return Stream.of(
        ChannelCapCase.builder()
            .scenario("AAC 5.1 under 5")
            .encode(encode("aac", ChannelLayout.FIVE_POINT_ONE).bitrate(384_000L).build())
            .maximum(5)
            .expected(encode("aac", ChannelLayout.FIVE_POINT_ZERO).bitrate(384_000L).build())
            .build(),
        ChannelCapCase.builder()
            .scenario("E-AC-3 5.1 under 4")
            .encode(encode("eac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(768_000L).build())
            .maximum(4)
            .expected(encode("eac3", ChannelLayout.STEREO).bitrate(128_000L).build())
            .build(),
        ChannelCapCase.builder()
            .scenario("AAC quad under 2")
            .encode(encode("aac", ChannelLayout.QUAD).bitrate(128_000L).build())
            .maximum(2)
            .expected(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build())
            .build(),
        ChannelCapCase.builder()
            .scenario("AC-3 5.1 under 1")
            .encode(encode("ac3", ChannelLayout.FIVE_POINT_ONE_SIDE).bitrate(640_000L).build())
            .maximum(1)
            .expected(encode("ac3", ChannelLayout.MONO).bitrate(96_000L).build())
            .build(),
        ChannelCapCase.builder()
            .scenario("AAC stereo under 6")
            .encode(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build())
            .maximum(6)
            .expected(encode("aac", ChannelLayout.STEREO).bitrate(128_000L).build())
            .build());
  }

  @Test
  @DisplayName(
      "Should refuse to choose an encode when the declaration, the codec or the track is missing")
  void shouldRefuseToChooseAnEncodeWhenTheDeclarationTheCodecOrTheTrackIsMissing() {
    var declaration = defaultDeclarationBuilder().build();
    var track = trackOf(2);

    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.withAtMostChannels(null, 2))
        .withMessageContaining("encode");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.channelMaximum(null, "aac"))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.channelMaximum(declaration, null))
        .withMessageContaining("codec");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.forTrack(null, track))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.forTrack(declaration, null))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.aacForTrack(null, track))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.aacForTrack(declaration, null))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.multichannelEncode(null, "ac3", track))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.multichannelEncode(declaration, null, track))
        .withMessageContaining("codec");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.multichannelEncode(declaration, "ac3", null))
        .withMessageContaining("track");
  }

  @Test
  @DisplayName(
      "Should refuse to choose a rendition encode when the declaration, the codec, the track or the"
          + " stream is missing")
  void
      shouldRefuseToChooseARenditionEncodeWhenTheDeclarationTheCodecTheTrackOrTheStreamIsMissing() {
    var declaration = flacIn71();
    var track = trackOf(6);
    var stream = pcm24Bit();

    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.encodeIn(null, "ac3", track))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.encodeIn(declaration, null, track))
        .withMessageContaining("codec");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.encodeIn(declaration, "ac3", null))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.flacRenditionEncode(null, track, stream))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.flacRenditionEncode(declaration, null, stream))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.flacRenditionEncode(declaration, track, null))
        .withMessageContaining("stream");
  }

  // The rows (ADR 0043, ADR 0105) are FFmpeg 8.1's named layouts (`ffmpeg -layouts` in the pinned
  // worker image) and one that ffprobe lists as "N channels (A+B+...)"; each group's comment names
  // the stage that the worker's ChannelStage runs.
  @ParameterizedTest(name = "{0} as {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          # Unchanged: FLAC carries the track's layout.
          mono                      | 1 | mono
          stereo                    | 2 | stereo
          3.0                       | 3 | 3.0
          quad                      | 4 | quad
          5.0(side)                 | 5 | 5.0(side)
          5.1(side)                 | 6 | 5.1(side)
          6.1                       | 7 | 6.1
          7.1                       | 8 | 7.1
          # Rename: channelmap moves the surround pair between the sides and the back.
          quad(side)                | 4 | quad
          5.0                       | 5 | 5.0(side)
          5.1                       | 6 | 5.1(side)
          6.1(back)                 | 7 | 6.1
          # Pad: pan keeps every channel in place and writes silence in the added ones.
          2.1                       | 3 | 5.1(side)
          3.1                       | 4 | 5.1(side)
          3.0(back)                 | 3 | 6.1
          4.0                       | 4 | 6.1
          4.1                       | 5 | 6.1
          6.0                       | 6 | 6.1
          7.0                       | 7 | 7.1
          # Rename and pad: the back pair moves to the sides, and the added channels are silent.
          hexagonal                 | 6 | 6.1
          4 channels (FC+LFE+BL+BR) | 4 | 5.1(side)
          """)
  @DisplayName(
      "Should write the smallest FLAC layout that keeps every one of the track's speakers when one"
          + " does")
  void shouldWriteTheSmallestFlacLayoutThatKeepsEveryOneOfTheTracksSpeakersWhenOneDoes(
      String trackLayout, int trackChannels, String flacLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.of(trackLayout));

    var encode = HlsAudioEncodes.flacEncode(flacIn71(), track, pcm24Bit()).orElseThrow();

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(flacLayout);
  }

  // A padded track's FLAC layout names each of the track's speakers, as FFmpeg defines both
  // layouts, so the worker keeps every channel where it is and adds silent ones rather than
  // downmixing.
  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "2.1, FL FR LFE",
    "3.1, FL FR FC LFE",
    "3.0(back), FL FR BC",
    "4.0, FL FR FC BC",
    "4.1, FL FR FC LFE BC",
    "6.0, FL FR FC BC SL SR",
    "7.0, FL FR FC BL BR SL SR"
  })
  @DisplayName(
      "Should name each of the track's speakers in the larger FLAC layout when FLAC pads the"
          + " track's layout")
  void shouldNameEachOfTheTracksSpeakersInTheLargerFlacLayoutWhenFlacPadsTheTracksLayout(
      String trackLayout, String trackSpeakers) {
    var speakers = List.of(trackSpeakers.split(" "));
    var track = new AudioTrackChannels(speakers.size(), Optional.of(trackLayout));

    var encode = HlsAudioEncodes.flacEncode(flacIn71(), track, pcm24Bit()).orElseThrow();

    var flacLayout = encode.channelLayout().map(ChannelLayout::getFfmpegName).orElseThrow();
    assertThat(PADDED_FLAC_LAYOUT_SPEAKERS.get(flacLayout))
        .as("FFmpeg's speakers of %s", flacLayout)
        .containsAll(speakers)
        .hasSizeGreaterThan(speakers.size());
  }

  // FFmpeg decodes a stream without a layout in its default layout for the channel count, the first
  // named layout of that count: 2.1, 4.0, 5.0, 5.1, 6.1 and 7.1 for 3 to 8 channels, 5.1.4 for 10,
  // 7.1.4 for 12 and 22.2 for 24. The worker's SourceAudio reads it the same way.
  @ParameterizedTest(name = "{0} channels as {1}")
  @CsvSource({
    "1, mono",
    "2, stereo",
    "3, 5.1(side)",
    "4, 6.1",
    "5, 5.0(side)",
    "6, 5.1(side)",
    "7, 6.1",
    "8, 7.1",
    "10, 7.1",
    "12, 7.1",
    "24, 7.1"
  })
  @DisplayName(
      "Should write the FLAC layout for FFmpeg's default layout of the channel count when the probe"
          + " stored no layout")
  void shouldWriteTheFlacLayoutForFfmpegsDefaultLayoutOfTheChannelCountWhenTheProbeStoredNone(
      int trackChannels, String flacLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.empty());

    var encode = HlsAudioEncodes.flacEncode(flacIn71(), track, pcm24Bit()).orElseThrow();

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(flacLayout);
  }

  // ADR 0105's downmix layouts. FLAC holds no front-of-centre, wide, height or second LFE speaker,
  // nor a back centre beside both surround pairs; an ambisonic layout and a user channel name no
  // speaker, and FFmpeg has no default layout of 9 channels.
  @ParameterizedTest(name = "{0} as {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          6.0(front)                 | 6  | 5.1(side)
          3.1.2                      | 6  | 5.1(side)
          6.1(front)                 | 7  | 6.1
          7.0(front)                 | 7  | 6.1
          7.1(wide)                  | 8  | 7.1
          7.1(wide-side)             | 8  | 7.1
          5.1.2                      | 8  | 7.1
          5.1.2(back)                | 8  | 7.1
          cube                       | 8  | 7.1
          octagonal                  | 8  | 7.1
          5.1.4                      | 10 | 7.1
          7.1.2                      | 10 | 7.1
          7.1.4                      | 12 | 7.1
          7.2.3                      | 12 | 7.1
          9.1.4                      | 14 | 7.1
          9.1.6                      | 16 | 7.1
          hexadecagonal              | 16 | 7.1
          22.2                       | 24 | 7.1
          1 channels (TFC)           | 1  | mono
          binaural                   | 2  | stereo
          downmix                    | 2  | stereo
          2 channels (FLC+FRC)       | 2  | stereo
          3 channels (FL+FR+TFL)     | 3  | stereo
          4 channels (FL+FR+TFL+TFR) | 4  | stereo
          ambisonic 1                | 4  | stereo
          3 channels (FL+FR+USR63)   | 3  | stereo
          ''                         | 9  | 7.1
          """)
  @DisplayName(
      "Should write the downmix layout for the track's channel count when no FLAC layout is known to"
          + " keep every speaker")
  void shouldWriteTheDownmixLayoutForTheTracksChannelCountWhenNoFlacLayoutIsKnownToKeepEverySpeaker(
      String trackLayout, int trackChannels, String flacLayout) {
    var track =
        new AudioTrackChannels(trackChannels, Optional.of(trackLayout).filter(s -> !s.isEmpty()));

    var encode = HlsAudioEncodes.flacEncode(flacIn71(), track, pcm24Bit()).orElseThrow();

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(flacLayout);
  }

  // A FLAC encode has no target bitrate, so it counts 65 % of its PCM bitrate, at the source's
  // rate and the written depth (#503).
  @ParameterizedTest(name = "{0}")
  @MethodSource("flacEncodesAndTheirCounts")
  @DisplayName(
      "Should count a FLAC encode at 65 percent of the PCM bitrate of its rate and depth when"
          + " unmeasured")
  void shouldCountAFlacEncodeAt65PercentOfThePcmBitrateOfItsRateAndDepthWhenUnmeasured(
      FlacCount count) {
    assertThat(HlsAudioEncodes.flacEncode(flacIn71(), count.track(), count.stream()))
        .contains(count.encode());
  }

  static Stream<FlacCount> flacEncodesAndTheirCounts() {
    return Stream.of(
        FlacCount.builder().scenario("16-bit stereo PCM at 48 kHz").stream(
                ProbeFixture.audioStreamBuilder("pcm_s16le")
                    .sampleRate(OptionalInt.of(48_000))
                    .bitDepth(OptionalInt.of(16))
                    .build())
            .track(new AudioTrackChannels(2, Optional.of("stereo")))
            .encode(flacEncode(ChannelLayout.STEREO, new WrittenSamples(48_000, 16), 998_400L))
            .build(),
        FlacCount.builder().scenario("16-bit stereo PCM at 44.1 kHz").stream(
                ProbeFixture.audioStreamBuilder("pcm_s16le")
                    .sampleRate(OptionalInt.of(44_100))
                    .bitDepth(OptionalInt.of(16))
                    .build())
            .track(new AudioTrackChannels(2, Optional.of("stereo")))
            .encode(flacEncode(ChannelLayout.STEREO, new WrittenSamples(44_100, 16), 917_280L))
            .build(),
        FlacCount.builder().scenario("24-bit 5.1 TrueHD at 48 kHz").stream(
                ProbeFixture.audioStreamBuilder("truehd")
                    .sampleRate(OptionalInt.of(48_000))
                    .bitDepth(OptionalInt.of(24))
                    .build())
            .track(new AudioTrackChannels(6, Optional.of("5.1(side)")))
            .encode(
                flacEncode(
                    ChannelLayout.FIVE_POINT_ONE_SIDE, new WrittenSamples(48_000, 24), 4_492_800L))
            .build(),
        FlacCount.builder().scenario("AC-3 5.1 at 48 kHz, decoded at 16 bits").stream(
                ProbeFixture.audioStreamBuilder("ac3").sampleRate(OptionalInt.of(48_000)).build())
            .track(new AudioTrackChannels(6, Optional.of("5.1(side)")))
            .encode(
                flacEncode(
                    ChannelLayout.FIVE_POINT_ONE_SIDE, new WrittenSamples(48_000, 16), 2_995_200L))
            .build());
  }

  // #503: a FLAC entry that refuses the channel count of the track's FLAC layout, padding included,
  // takes a FLAC downmix only of a track of 7 or more channels, and only when it accepts 6 or 7.
  @ParameterizedTest(name = "{0} under a FLAC maximum of {2}")
  @CsvSource({"7.0, 7, 5", "7.1, 8, 5", "2.1, 3, 5", "4.0, 4, 6", "hexagonal, 6, 6"})
  @DisplayName(
      "Should name no FLAC encode when the FLAC entry caps a track of 6 or fewer channels or accepts"
          + " 5 or fewer")
  void shouldNameNoFlacEncodeWhenTheFlacEntryCapsATrackOf6OrFewerChannelsOrAccepts5OrFewer(
      String trackLayout, int trackChannels, int flacMaximum) {
    var track = new AudioTrackChannels(trackChannels, Optional.of(trackLayout));

    assertThat(
            HlsAudioEncodes.flacEncode(
                declaringFlac(audioEntryBuilder(AudioCodec.FLAC).maxChannels(flacMaximum)),
                track,
                pcm24Bit()))
        .isEmpty();
  }

  // ADR 0049: an entry's minimum block size binds the encode's frames, which hold 2,400 samples at
  // 48 kHz and 4,800 at 96 kHz.
  @ParameterizedTest(name = "{0} Hz under a minimum block size of {1}")
  @CsvSource({"48000, 192, true", "48000, 2400, true", "48000, 4608, false", "96000, 4608, true"})
  @DisplayName(
      "Should encode FLAC only when the FLAC encode's frames reach the entry's minimum block size")
  void shouldEncodeFlacOnlyWhenTheFlacEncodesFramesReachTheEntrysMinimumBlockSize(
      int sampleRateHz, int minBlockSize, boolean encodes) {
    var declaration =
        declaringFlac(
            audioEntryBuilder(AudioCodec.FLAC)
                .maxChannels(8)
                .minBlockSize(OptionalInt.of(minBlockSize)));
    var stream =
        ProbeFixture.audioStreamBuilder("flac")
            .sampleRate(OptionalInt.of(sampleRateHz))
            .bitDepth(OptionalInt.of(24))
            .build();

    assertThat(HlsAudioEncodes.flacEncode(declaration, trackOf(6), stream).isPresent())
        .isEqualTo(encodes);
  }

  // ADR 0049: an output that needs values from two capability entries fits neither.
  @Test
  @DisplayName(
      "Should name no FLAC encode when one entry accepts its channels and another its frames")
  void shouldNameNoFlacEncodeWhenOneEntryAcceptsItsChannelsAndAnotherItsFrames() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(2).build(),
                    audioEntryBuilder(AudioCodec.FLAC)
                        .maxChannels(8)
                        .minBlockSize(OptionalInt.of(4_608))
                        .build()))
            .build();

    assertThat(HlsAudioEncodes.flacEncode(declaration, trackOf(6), pcm24Bit())).isEmpty();
  }

  @Test
  @DisplayName("Should name no FLAC encode when only an entry outside HLS accepts its channels")
  void shouldNameNoFlacEncodeWhenOnlyAnEntryOutsideHlsAcceptsItsChannels() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(8).hls(false).build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(2).build()))
            .build();

    assertThat(HlsAudioEncodes.flacEncode(declaration, trackOf(6), pcm24Bit())).isEmpty();
  }

  @Test
  @DisplayName("Should name no FLAC encode when no entry for HLS names FLAC")
  void shouldNameNoFlacEncodeWhenNoEntryForHlsNamesFlac() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(8).hls(false).build()))
            .build();

    assertThat(HlsAudioEncodes.flacEncode(declaration, trackOf(2), pcm24Bit())).isEmpty();
  }

  // The count of a FLAC encode depends on its rate, which the encode keeps from the source.
  @ParameterizedTest(name = "{0}")
  @MethodSource("sampleRatesThatCountNoFlacEncode")
  @DisplayName(
      "Should name no FLAC encode when the probe knows no sample rate at which a FLAC frame holds a"
          + " sample")
  void shouldNameNoFlacEncodeWhenTheProbeKnowsNoSampleRateAtWhichAFlacFrameHoldsASample(
      String scenario, OptionalInt sampleRate) {
    var stream =
        ProbeFixture.audioStreamBuilder("truehd")
            .sampleRate(sampleRate)
            .bitDepth(OptionalInt.of(24))
            .build();

    assertThat(HlsAudioEncodes.flacEncode(flacIn71(), trackOf(8), stream)).isEmpty();
  }

  static Stream<Arguments> sampleRatesThatCountNoFlacEncode() {
    return Stream.of(
        Arguments.of("no sample rate", OptionalInt.empty()),
        Arguments.of("a sample rate of 19 Hz", OptionalInt.of(19)));
  }

  private static ClientCapabilityDeclaration flacIn71() {
    return declaringFlac(audioEntryBuilder(AudioCodec.FLAC).maxChannels(8));
  }

  private static ClientCapabilityDeclaration declaringFlac(
      AudioCapabilityEntry.AudioCapabilityEntryBuilder flac) {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build(),
                flac.build()))
        .build();
  }

  // 24-bit PCM at 48 kHz.
  private static StreamInfo pcm24Bit() {
    return ProbeFixture.audioStreamBuilder("pcm_s24le")
        .sampleRate(OptionalInt.of(48_000))
        .bitDepth(OptionalInt.of(24))
        .build();
  }

  private static AudioDecision flacEncode(
      ChannelLayout layout, WrittenSamples samples, long bitrate) {
    return encode("flac", layout).writtenSamples(Optional.of(samples)).bitrate(bitrate).build();
  }

  // A track whose layout the probe did not store.
  private static AudioTrackChannels trackOf(int channels) {
    return new AudioTrackChannels(channels, Optional.empty());
  }

  private static ClientCapabilityDeclaration stereoAacAnd71Eac3() {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
        .build();
  }

  private static ClientCapabilityDeclaration everyCodecIn71() {
    return everyCodecWithMaximum(8);
  }

  // AAC, AC-3, E-AC-3 and FLAC, each with the same channel maximum.
  private static ClientCapabilityDeclaration everyCodecWithMaximum(int channelMaximum) {
    return defaultDeclarationBuilder()
        .audio(
            Stream.of(AudioCodec.AAC, AudioCodec.AC3, AudioCodec.EAC3, AudioCodec.FLAC)
                .map(codec -> audioEntryBuilder(codec).maxChannels(channelMaximum).build())
                .toList())
        .build();
  }

  private static AudioDecision.AudioDecisionBuilder encode(String codec, ChannelLayout layout) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout));
  }

  @Builder
  record MultichannelEncode(String codec, int trackChannels, AudioDecision encode) {}

  @Builder
  record FlacCount(
      @NonNull String scenario,
      @NonNull StreamInfo stream,
      @NonNull AudioTrackChannels track,
      @NonNull AudioDecision encode) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  record ChannelCapCase(
      @NonNull String scenario,
      @NonNull AudioDecision encode,
      int maximum,
      @NonNull AudioDecision expected) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
