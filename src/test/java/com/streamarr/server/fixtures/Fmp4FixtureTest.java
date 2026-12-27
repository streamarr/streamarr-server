package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Fragmented MP4 Fixture Tests")
class Fmp4FixtureTest {

  // An IDR slice, an RPU and a trailing slice, each behind a 4-byte length.
  private static final byte[] IDR_UNIT = HexFormat.of().parseHex("000000032601AF");
  private static final byte[] RPU_UNIT = HexFormat.of().parseHex("000000027C01");
  private static final byte[] TRAILING_UNIT = HexFormat.of().parseHex("000000030201AF");

  // Main 10 (profile 2) with compatibility flag 2 and the progressive and frame-only constraints.
  private static final byte[] MAIN_10_FIELDS = HexFormat.of().parseHex("0220000000900000000000");

  // A media rate is a 16.16 fixed-point number: its integer part, then its fraction.
  private static final int RATE_ONE = 0x1_0000;

  @ParameterizedTest
  @CsvSource({"0, 0, 0", "141, 141, 282", "140, 141, 281"})
  @DisplayName("Should count only audio samples when a segment contains multiple track runs")
  void shouldCountOnlyAudioSamplesWhenASegmentContainsMultipleTrackRuns(
      int firstRun, int secondRun, int expected) {
    var media = new ByteArrayOutputStream();
    media.writeBytes(box("moov", track("vide", 2, 128), track("soun", 7, 48_000)));
    media.writeBytes(
        box(
            "moof",
            box("traf", box("tfhd", words(0, 2)), box("trun", words(0, 144))),
            box(
                "traf",
                box("tfhd", words(0, 7)),
                box("trun", words(0, firstRun)),
                box("trun", words(0, secondRun)))));

    assertThat(Fmp4Fixture.audioSampleCount(media.toByteArray())).isEqualTo(expected);
  }

  @Test
  @DisplayName(
      "Should read the unshifted presentation time when CMAF contains negative composition offsets")
  void shouldReadTheUnshiftedPresentationTimeWhenCmafContainsNegativeCompositionOffsets() {
    assertThat(Fmp4Fixture.firstVideoPresentationTime(RecordedStream.START_AT_ZERO.bytes()))
        .isZero();
  }

  @ParameterizedTest
  @CsvSource({"1, 6.0", "0, 33554438.0"})
  @DisplayName(
      "Should use the video track and versioned composition offset when audio precedes video")
  void shouldUseTheVideoTrackAndVersionedCompositionOffsetWhenAudioPrecedesVideo(
      int runVersion, double expectedSeconds) {
    var media = new ByteArrayOutputStream();
    media.writeBytes(box("moov", track("soun", 2, 48_000), track("vide", 7, 128)));
    media.writeBytes(
        box(
            "moof",
            box(
                "traf",
                box("tfhd", words(0, 2)),
                box("tfdt", words(0, 48_000)),
                box("trun", words(0, 1))),
            box(
                "traf",
                box("tfhd", words(0, 7)),
                box("tfdt", words(0x0100_0000), ByteBuffer.allocate(8).putLong(896).array()),
                box("trun", words(runVersion << 24 | 0x800, 1, -128)))));

    assertThat(Fmp4Fixture.firstVideoPresentationTime(media.toByteArray()))
        .isEqualTo(expectedSeconds);
  }

  @Test
  @DisplayName("Should read a media time of zero when the video track has no edit list")
  void shouldReadAMediaTimeOfZeroWhenTheVideoTrackHasNoEditList() {
    var initialization = box("moov", track("vide", 1, 128));

    assertThat(Fmp4Fixture.videoEditMediaTime(initialization)).isZero();
  }

  // ISO/IEC 14496-12 8.6.6: a player subtracts the edit's media time, in the media's timescale of
  // 128, from each composition time. Version 1 holds 64-bit times. The audio track's edit list
  // starts elsewhere, so reading it gives another time.
  @ParameterizedTest
  @CsvSource({"0, 256, 2.0", "1, 64, 0.5"})
  @DisplayName(
      "Should read the edit's media time in the video track's timescale when the video track's edit"
          + " list holds one edit at media rate one")
  void shouldReadTheEditsMediaTimeWhenTheVideoTracksEditListHoldsOneEditAtMediaRateOne(
      int version, long mediaTime, double expectedSeconds) {
    var initialization =
        box(
            "moov",
            trackWithEditList("soun", editList(version, new Edit(1_000, RATE_ONE))),
            trackWithEditList("vide", editList(version, new Edit(mediaTime, RATE_ONE))));

    assertThat(Fmp4Fixture.videoEditMediaTime(initialization)).isEqualTo(expectedSeconds);
  }

  // Media Source Extensions ISO BMFF byte stream format, section 3: a player must support an edit
  // list of one edit at media rate one. An empty edit has the media time -1 (ISO/IEC 14496-12
  // 8.6.6.3).
  @ParameterizedTest
  @MethodSource("editListsThatAPlayerNeedNotSupport")
  @DisplayName(
      "Should refuse the video track's edit list when it holds an edit list that a player need not"
          + " support")
  void shouldRefuseTheVideoTracksEditListWhenItHoldsAnEditListThatAPlayerNeedNotSupport(
      byte[] editList, String field) {
    var initialization = box("moov", trackWithEditList("vide", editList));

    assertThatThrownBy(() -> Fmp4Fixture.videoEditMediaTime(initialization))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(field);
  }

  static Stream<Arguments> editListsThatAPlayerNeedNotSupport() {
    return Stream.of(
        Arguments.of(
            Named.of("an empty edit", editList(0, new Edit(-1, RATE_ONE))),
            "the media time of the"),
        Arguments.of(
            Named.of("two edits", editList(0, new Edit(0, RATE_ONE), new Edit(128, RATE_ONE))),
            "the edits of the"),
        Arguments.of(
            Named.of("an edit at media rate two", editList(0, new Edit(0, 2 * RATE_ONE))),
            "the integer part of the edit's media rate"),
        Arguments.of(
            Named.of("an edit at media rate one and a half", editList(0, new Edit(0, 0x1_8000))),
            "the fraction of the edit's media rate"));
  }

  // A track of the timescale 128 whose edts holds the edit list.
  private static byte[] trackWithEditList(String handler, byte[] editList) {
    var mediaHeader = ByteBuffer.allocate(24).putInt(12, 128).array();
    var handlerHeader = ByteBuffer.allocate(25).put(8, handler.getBytes(StandardCharsets.US_ASCII));
    return box(
        "trak",
        box("tkhd", new byte[84]),
        box("edts", editList),
        box("mdia", box("mdhd", mediaHeader), box("hdlr", handlerHeader.array())));
  }

  private record Edit(long mediaTime, int mediaRate) {}

  // Each edit holds a segment duration of 0, which spans the whole presentation, its media time and
  // its media rate (ISO/IEC 14496-12 8.6.6.2).
  private static byte[] editList(int version, Edit... edits) {
    var timeBytes = 4;
    if (version == 1) {
      timeBytes = 8;
    }

    var list =
        ByteBuffer.allocate(8 + edits.length * (2 * timeBytes + 4))
            .putInt(version << 24)
            .putInt(edits.length);
    for (var edit : edits) {
      putSegmentDurationAndMediaTime(list, version, edit.mediaTime());
      list.putInt(edit.mediaRate());
    }

    return box("elst", list.array());
  }

  private static void putSegmentDurationAndMediaTime(ByteBuffer list, int version, long mediaTime) {
    if (version == 1) {
      list.putLong(0).putLong(mediaTime);
      return;
    }

    list.putInt(0).putInt((int) mediaTime);
  }

  // ISO/IEC 14496-15 E.3 gives hev1.1.6.L93.B0 for Main at level 3.1; Main 10 sets compatibility
  // flag 2 alone, and a zero byte ahead of a non-zero constraint byte stays.
  @ParameterizedTest
  @CsvSource({
    "hev1, 01, 60000000, 93, B00000000000, hev1.1.6.L93.B0",
    "hvc1, 02, 20000000, 123, B00000000000, hvc1.2.4.L123.B0",
    "hvc1, 62, 20000000, 150, 900001000000, hvc1.A2.4.H150.90.00.01"
  })
  @DisplayName(
      "Should build the HEVC codec parameter of annex E when the sample entry's hvcC names the"
          + " profile, compatibility, tier, level and constraints")
  void shouldBuildTheAnnexECodecParameterWhenTheHvccNamesTheProfileTierAndLevel(
      String sampleEntry,
      String profileByte,
      String compatibility,
      int level,
      String constraints,
      String expected) {
    var hvcC =
        hvcc(
            HexFormat.of().parseHex(profileByte + compatibility + constraints), level, new byte[0]);

    assertThat(Fmp4Fixture.hevcCodecString(hevcInitialization(sampleEntry, box("hvcC", hvcC))))
        .isEqualTo(expected);
  }

  @Test
  @DisplayName(
      "Should read each SEI message without its emulation prevention bytes when the hvcC holds an"
          + " SEI NAL unit")
  void shouldReadEachSeiMessageWithoutEmulationPreventionBytesWhenTheHvccHoldsAnSeiNalUnit() {
    // A content light level message of MaxCLL 0 and MaxFALL 1 whose payload needs an emulation
    // prevention byte, then a second message of payload type 300, coded as 255 and 45.
    var messages =
        Fmp4Fixture.hvccSeiMessages(
            initializationWithSei("4E01" + "90040000030001" + "FF2D01AB" + "80"));

    assertThat(messages)
        .containsExactly(
            List.of(
                new Fmp4Fixture.SeiMessage(144, "00000001"),
                new Fmp4Fixture.SeiMessage(300, "AB")));
  }

  // A suffix SEI unit (type 40) carries no mastering display or content light level message.
  @Test
  @DisplayName("Should read no message from a suffix SEI unit when the hvcC holds only that unit")
  void shouldReadNoMessageFromASuffixSeiUnitWhenTheHvccHoldsOnlyThatUnit() {
    assertThat(Fmp4Fixture.hvccSeiMessages(initializationWithSei("5001" + "900403E80190" + "80")))
        .isEmpty();
  }

  // ITU-T H.265 D.2.1 lets a suffix SEI unit carry user data registered by ITU-T T.35, such as a
  // message with the HDR10+ identifier, which a check for leftover HDR10+ must also read.
  @Test
  @DisplayName("Should read each suffix SEI unit's messages when the hvcC holds a suffix SEI unit")
  void shouldReadEachSuffixSeiUnitsMessagesWhenTheHvccHoldsASuffixSeiUnit() {
    var initialization = initializationWithSei("5001" + "0406B5003C000104" + "80");

    assertThat(Fmp4Fixture.hvccSuffixSeiMessages(initialization))
        .containsExactly(List.of(new Fmp4Fixture.SeiMessage(4, "B5003C000104")));
  }

  // ITU-T H.265 7.4.2.2: forbidden_zero_bit is 0, the base layer has nuh_layer_id 0, and
  // nuh_temporal_id_plus1 is never 0.
  @ParameterizedTest
  @CsvSource({"CE01, forbidden_zero_bit", "4F01, nuh_layer_id", "4E00, nuh_temporal_id_plus1"})
  @DisplayName("Should refuse an SEI unit when its NAL unit header is one that decoders discard")
  void shouldRefuseAnSeiUnitWhenItsNalUnitHeaderIsOneThatDecodersDiscard(
      String header, String field) {
    var initialization = initializationWithSei(header + "900403E80190" + "80");

    assertThatThrownBy(() -> Fmp4Fixture.hvccSeiMessages(initialization))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(field);
  }

  // ITU-T H.265 7.3.2.4: sei_rbsp() holds at least one sei_message(), so a strip that leaves an SEI
  // NAL unit with only its RBSP stop bit has not removed the unit.
  @Test
  @DisplayName("Should refuse an SEI unit when it holds no message before its RBSP stop bit")
  void shouldRefuseAnSeiUnitWhenItHoldsNoMessageBeforeItsRbspStopBit() {
    var emptyUnit = HexFormat.of().parseHex("00000003" + "4E01" + "80");
    var media = new ByteArrayOutputStream();
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 1, 0, 1, 7 + 7));
    media.writeBytes(box("mdat", emptyUnit, IDR_UNIT));
    var initialization = main10Initialization();
    var segment = media.toByteArray();

    assertThatThrownBy(() -> Fmp4Fixture.sampleSeiMessages(initialization, segment))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("the messages of an SEI NAL unit");
  }

  @Test
  @DisplayName(
      "Should read an SEI unit's messages without emulation prevention bytes when the unit comes"
          + " from an Annex B stream")
  void shouldReadAnSeiUnitsMessagesWhenTheUnitComesFromAnAnnexBStream() {
    assertThat(Fmp4Fixture.seiMessagesOfUnit("4E01" + "0406B5003C000104" + "050300000301" + "80"))
        .containsExactly(
            new Fmp4Fixture.SeiMessage(4, "B5003C000104"), new Fmp4Fixture.SeiMessage(5, "000001"));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"a slice, 2601AF", "an SEI unit without a message, 4E0180"})
  @DisplayName("Should refuse a unit when it is not an SEI unit or holds no SEI message")
  void shouldRefuseAUnitWhenItIsNotAnSeiUnitOrHoldsNoSeiMessage(
      String description, String unitHex) {
    assertThatThrownBy(() -> Fmp4Fixture.seiMessagesOfUnit(unitHex))
        .as(description)
        .isInstanceOf(AssertionError.class);
  }

  // A Main 10 initialization segment whose hvcC holds one array with the one SEI unit.
  private static byte[] initializationWithSei(String unitHex) {
    var unit = HexFormat.of().parseHex(unitHex);
    var array =
        ByteBuffer.allocate(5 + unit.length)
            .put((byte) ((Byte.toUnsignedInt(unit[0]) >> 1) & 0x3F))
            .putShort((short) 1)
            .putShort((short) unit.length)
            .put(unit);
    return hevcInitialization("hvc1", box("hvcC", hvcc(MAIN_10_FIELDS, 30, array.array())));
  }

  // Dolby's ISO base media file format specification: profile 8.1 at level 1 with an RPU and a
  // base layer, and the same record with compatibility 6 and compression 3.
  @ParameterizedTest
  @CsvSource({"1, 0, 0100100D10", "6, 3, 0100100D6C"})
  @DisplayName(
      "Should write and read the Dolby Vision record's fields at their bit positions when a sample"
          + " entry holds the record")
  void shouldWriteAndReadTheDolbyVisionRecordsFieldsWhenASampleEntryHoldsTheRecord(
      int compatibilityId, int compression, String leadingBytes) {
    var expected =
        DolbyVisionConfigurationBox.builder()
            .profile(8)
            .level(1)
            .compatibilityId(compatibilityId)
            .compression(compression)
            .build();
    var expectedBox = box("dvvC", HexFormat.of().parseHex(leadingBytes + "00".repeat(19)));

    assertThat(expected.box()).isEqualTo(expectedBox);
    assertThat(
            Fmp4Fixture.dolbyVisionRecords(
                hevcInitialization(
                    "hvc1", box("hvcC", hvcc(MAIN_10_FIELDS, 30, new byte[0])), expectedBox)))
        .containsExactly(expected);
  }

  // An RPU that a muxer moved into the next sample must show at that sample's start, not behind
  // the picture that it describes.
  @Test
  @DisplayName(
      "Should group each sample's NAL unit types by the track run's sample sizes when an RPU starts"
          + " the next sample")
  void shouldGroupEachSamplesNalUnitTypesByTheTrackRunsSampleSizesWhenAnRpuStartsTheNextSample() {
    var media = new ByteArrayOutputStream();
    // trun flags 0x301: a data offset, then a duration and a size for each sample.
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 2, 0, 1, 7, 1, 13));
    media.writeBytes(box("mdat", IDR_UNIT, RPU_UNIT, TRAILING_UNIT));
    // tfhd flags 0x10: every sample of the run takes the default size of 7 bytes.
    media.writeBytes(moofAheadOfItsMdat(words(0x10, 1, 7), 0x001, 1, 0));
    media.writeBytes(box("mdat", IDR_UNIT));

    assertThat(Fmp4Fixture.sampleNalUnitTypes(main10Initialization(), media.toByteArray()))
        .containsExactly(List.of(19), List.of(62, 1), List.of(19));
  }

  // An HDR10+ message (ITU-T T.35) in a prefix SEI unit ahead of the first sample's slice, and a
  // message needing an emulation prevention byte in a suffix SEI unit behind the second's slice.
  @Test
  @DisplayName(
      "Should read each sample's SEI messages without emulation prevention bytes when prefix and"
          + " suffix SEI units sit beside the slices")
  void shouldReadEachSamplesSeiMessagesWhenPrefixAndSuffixSeiUnitsSitBesideTheSlices() {
    var hdr10PlusUnit = HexFormat.of().parseHex("0000000B" + "4E01" + "0406B5003C000104" + "80");
    var suffixUnit = HexFormat.of().parseHex("00000009" + "5001" + "050300000301" + "80");
    var media = new ByteArrayOutputStream();
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 3, 0, 1, 22, 1, 20, 1, 7));
    media.writeBytes(box("mdat", hdr10PlusUnit, IDR_UNIT, IDR_UNIT, suffixUnit, TRAILING_UNIT));

    assertThat(Fmp4Fixture.sampleSeiMessages(main10Initialization(), media.toByteArray()))
        .containsExactly(
            List.of(new Fmp4Fixture.SeiMessage(4, "B5003C000104")),
            List.of(new Fmp4Fixture.SeiMessage(5, "000001")),
            List.of());
  }

  @Test
  @DisplayName(
      "Should read each sample's own NAL units of the type when two samples hold one RPU each and"
          + " a third holds none")
  void shouldReadEachSamplesOwnNalUnitsOfTheTypeWhenTwoSamplesHoldOneRpuEach() {
    // Two RPUs that differ only in their last byte, so a reader that moved either to another
    // sample, or repeated one, reads a different list.
    var seventh = HexFormat.of().parseHex("000000047C011907");
    var eighth = HexFormat.of().parseHex("000000047C011908");
    var media = new ByteArrayOutputStream();
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 3, 0, 1, 15, 1, 15, 1, 7));
    media.writeBytes(box("mdat", IDR_UNIT, seventh, TRAILING_UNIT, eighth, TRAILING_UNIT));

    assertThat(Fmp4Fixture.sampleNalUnitsOfType(main10Initialization(), media.toByteArray(), 62))
        .containsExactly(List.of("7C011907"), List.of("7C011908"), List.of());
  }

  @Test
  @DisplayName(
      "Should read each sample's NAL units of an H.264 type when the sample entry is avc1, whose"
          + " NAL unit header is one byte")
  void shouldReadEachSamplesNalUnitsOfAnH264TypeWhenTheSampleEntryIsAvc1() {
    // An HEVC reader would take 0x1C for type 14 and find no unit of type 28.
    var idrSlice = HexFormat.of().parseHex("00000003658884");
    var rpu = HexFormat.of().parseHex("000000051C1900077F");
    var slice = HexFormat.of().parseHex("00000003419A01");
    var avcC = box("avcC", HexFormat.of().parseHex("01640028FFE000"));
    var media = new ByteArrayOutputStream();
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 2, 0, 1, 16, 1, 7));
    media.writeBytes(box("mdat", idrSlice, rpu, slice));

    assertThat(
            Fmp4Fixture.sampleNalUnitsOfType(
                hevcInitialization("avc1", avcC), media.toByteArray(), 28))
        .containsExactly(List.of("1C1900077F"), List.of());
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "a one-byte metadata type, 04B5003C0001",
    "a metadata type in two bytes, 8400B5003C0001",
    "a metadata type in three bytes, 848000B5003C0001"
  })
  @DisplayName(
      "Should read the T.35 country code when a metadata OBU's leb128 metadata type is ITU-T T.35"
          + " in however many bytes it takes")
  void shouldReadTheT35CountryCodeWhenAMetadataObusLeb128MetadataTypeIsItuTT35(
      String description, String payloadHex) {
    assertThat(new Fmp4Fixture.Obu(5, payloadHex).t35CountryCode()).as(description).hasValue(0xB5);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "a frame OBU whose payload starts as a T.35 one would, 6, 04B5003C0001",
    "metadata of another type, 5, 01000003E8",
    "a T.35 metadata type without a country code, 5, 04"
  })
  @DisplayName(
      "Should read no T.35 country code when the OBU is not metadata, its metadata is of another"
          + " type, or it ends before the country code")
  void shouldReadNoT35CountryCodeWhenTheObuIsNotT35MetadataWithACountryCode(
      String description, int type, String payloadHex) {
    assertThat(new Fmp4Fixture.Obu(type, payloadHex).t35CountryCode()).as(description).isEmpty();
  }

  // AV1 4.10.5: 81 80 80 80 90 00 encodes 2^32 + 1, whose low 32 bits would read as a size of 1.
  @Test
  @DisplayName("Should refuse the OBU when its leb128 size exceeds what an int holds")
  void shouldRefuseTheObuWhenItsLeb128SizeExceedsWhatAnIntHolds() {
    var frame = HexFormat.of().parseHex("32" + "818080809000" + "AB");

    assertThatThrownBy(() -> Fmp4Fixture.obusOf(frame)).isInstanceOf(AssertionError.class);
  }

  // FF FF FF FF 07 declares a payload of 2^31 - 1 bytes that the OBU does not hold.
  @Test
  @DisplayName("Should refuse the OBU when its leb128 size exceeds the bytes that remain")
  void shouldRefuseTheObuWhenItsLeb128SizeExceedsTheBytesThatRemain() {
    var frame = HexFormat.of().parseHex("32" + "FFFFFFFF07");

    assertThatThrownBy(() -> Fmp4Fixture.obusOf(frame))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("the bytes that remain");
  }

  // AV1 4.10.5 reads at most eight bytes, so a value whose eighth byte continues is malformed.
  @Test
  @DisplayName("Should refuse the metadata type when its leb128 value takes more than eight bytes")
  void shouldRefuseTheMetadataTypeWhenItsLeb128ValueTakesMoreThanEightBytes() {
    var metadata = new Fmp4Fixture.Obu(5, "848080808080808000" + "B5003C0001");

    assertThatThrownBy(metadata::t35CountryCode).isInstanceOf(AssertionError.class);
  }

  @Test
  @DisplayName(
      "Should read each sample's OBUs with their types and payloads when the sample entry is av01")
  void shouldReadEachSamplesObusWhenTheSampleEntryIsAv01() {
    // A temporal delimiter, a metadata OBU and a frame OBU, each with its size field (AV1 5.3).
    var first = HexFormat.of().parseHex("1200" + "2A0304B580" + "3202ABCD");
    var second = HexFormat.of().parseHex("1200" + "3201EF");
    var media = new ByteArrayOutputStream();
    media.writeBytes(moofAheadOfItsMdat(words(0, 1), 0x301, 2, 0, 1, 11, 1, 5));
    media.writeBytes(box("mdat", first, second));

    assertThat(
            Fmp4Fixture.sampleObus(
                hevcInitialization("av01", box("av1C", HexFormat.of().parseHex("81000C00"))),
                media.toByteArray()))
        .containsExactly(
            List.of(
                new Fmp4Fixture.Obu(2, ""),
                new Fmp4Fixture.Obu(5, "04B580"),
                new Fmp4Fixture.Obu(6, "ABCD")),
            List.of(new Fmp4Fixture.Obu(2, ""), new Fmp4Fixture.Obu(6, "EF")));
  }

  // AV1 ISOBMFF binding: seq_profile 0 and seq_level_idx_0 8 in the second byte; seq_tier_0 0 and
  // high_bitdepth 1 in the third.
  @Test
  @DisplayName(
      "Should build the AV1 codec parameter when the av1C names the profile, level, tier and bit"
          + " depth")
  void shouldBuildTheAv1CodecParameterWhenTheAv1cNamesTheProfileLevelTierAndBitDepth() {
    var initialization =
        hevcInitialization("av01", box("av1C", HexFormat.of().parseHex("81084C00")));

    assertThat(Fmp4Fixture.av1CodecString(initialization)).isEqualTo("av01.0.08M.10");
  }

  @Test
  @DisplayName(
      "Should read the primaries, transfer and matrix when the sample entry carries an nclx colr"
          + " box")
  void shouldReadThePrimariesTransferAndMatrixWhenTheSampleEntryCarriesAnNclxColrBox() {
    var colr = box("colr", HexFormat.of().parseHex("6E636C78" + "0009" + "0010" + "0009" + "00"));

    assertThat(
            Fmp4Fixture.colourDescription(
                hevcInitialization(
                    "hvc1", box("hvcC", hvcc(MAIN_10_FIELDS, 30, new byte[0])), colr)))
        .isEqualTo(new Fmp4Fixture.ColourDescription(9, 16, 9));
  }

  @Test
  @DisplayName(
      "Should read each array's completeness, type and count when the hvcC holds a complete and an"
          + " incomplete array")
  void shouldReadEachArraysCompletenessTypeAndCountWhenTheHvccHoldsTwoArrays() {
    // A complete array of two VPSs, then an incomplete array of one SPS, each NAL unit behind its
    // 2-byte length.
    var arrays =
        HexFormat.of()
            .parseHex(
                "A0" + "0002" + "0002" + "4001" + "0002" + "4001" + "21" + "0001" + "0002"
                    + "4201");

    assertThat(
            Fmp4Fixture.hvccArrays(
                hevcInitialization("dvh1", box("hvcC", hvcc(MAIN_10_FIELDS, 30, arrays)))))
        .containsExactly(
            new Fmp4Fixture.HvccArray(true, 32, List.of("4001", "4001")),
            new Fmp4Fixture.HvccArray(false, 33, List.of("4201")));
  }

  @Test
  @DisplayName(
      "Should refuse to read the samples when the track run's data offset points past the mdat")
  void shouldRefuseToReadTheSamplesWhenTheTrackRunsDataOffsetPointsPastTheMdat() {
    var media = new ByteArrayOutputStream();
    media.writeBytes(
        box(
            "moof",
            box("traf", box("tfhd", words(0, 1)), box("trun", words(0x201, 1, 1_000_000, 7)))));
    media.writeBytes(box("mdat", IDR_UNIT));
    var initialization = main10Initialization();
    var segment = media.toByteArray();

    assertThatThrownBy(() -> Fmp4Fixture.sampleNalUnitTypes(initialization, segment))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("data offset");
  }

  // The moof of one track run whose data offset, the third run word, points at the first byte of
  // the mdat that follows.
  private static byte[] moofAheadOfItsMdat(byte[] trackFragmentHeader, int... runWords) {
    var size =
        box("moof", box("traf", box("tfhd", trackFragmentHeader), box("trun", words(runWords))))
            .length;
    runWords[2] = size + 8;
    return box("moof", box("traf", box("tfhd", trackFragmentHeader), box("trun", words(runWords))));
  }

  private static byte[] main10Initialization() {
    return hevcInitialization("hvc1", box("hvcC", hvcc(MAIN_10_FIELDS, 30, new byte[0])));
  }

  // The hvcC fields (ISO/IEC 14496-15 8.3.3.1.2) with 4-byte NAL unit lengths and the arrays.
  private static byte[] hvcc(byte[] profileCompatibilityAndConstraints, int level, byte[] arrays) {
    var hvcC = ByteBuffer.allocate(23 + arrays.length).put((byte) 1);
    hvcC.put(profileCompatibilityAndConstraints).put((byte) level);
    hvcC.position(21);
    hvcC.put((byte) 0x03).put((byte) arrayCountOf(arrays)).put(arrays);
    return hvcC.array();
  }

  // Each array: its completeness and type, its 2-byte count, then each NAL unit behind its 2-byte
  // length.
  private static int arrayCountOf(byte[] arrays) {
    var reading = ByteBuffer.wrap(arrays);
    var count = 0;
    while (reading.hasRemaining()) {
      reading.get();
      var units = Short.toUnsignedInt(reading.getShort());
      for (var unit = 0; unit < units; unit++) {
        var length = Short.toUnsignedInt(reading.getShort());
        reading.position(reading.position() + length);
      }

      count++;
    }

    return count;
  }

  // A video track whose stsd holds the one sample entry with its 78 fixed bytes and the children.
  private static byte[] hevcInitialization(String sampleEntry, byte[]... children) {
    var handlerHeader = ByteBuffer.allocate(25).put(8, "vide".getBytes(StandardCharsets.US_ASCII));
    var entry = new ByteArrayOutputStream();
    entry.writeBytes(new byte[78]);
    for (var child : children) {
      entry.writeBytes(child);
    }

    return box(
        "moov",
        box(
            "trak",
            box(
                "mdia",
                box("hdlr", handlerHeader.array()),
                box(
                    "minf",
                    box(
                        "stbl",
                        box("stsd", words(0, 1), box(sampleEntry, entry.toByteArray())))))));
  }

  private static byte[] track(String handler, int id, int timescale) {
    var trackHeader = ByteBuffer.allocate(84).putInt(12, id).array();
    var mediaHeader = ByteBuffer.allocate(24).putInt(12, timescale).array();
    var handlerHeader = ByteBuffer.allocate(25);
    handlerHeader.position(8);
    handlerHeader.put(handler.getBytes(StandardCharsets.US_ASCII));
    return box(
        "trak",
        box("tkhd", trackHeader),
        box("mdia", box("mdhd", mediaHeader), box("hdlr", handlerHeader.array())));
  }

  private static byte[] box(String type, byte[]... contents) {
    var payload = new ByteArrayOutputStream();
    for (var content : contents) {
      payload.writeBytes(content);
    }

    return ByteBuffer.allocate(8 + payload.size())
        .putInt(8 + payload.size())
        .put(type.getBytes(StandardCharsets.US_ASCII))
        .put(payload.toByteArray())
        .array();
  }

  private static byte[] words(int... values) {
    var bytes = ByteBuffer.allocate(4 * values.length);
    for (var value : values) {
      bytes.putInt(value);
    }

    return bytes.array();
  }
}
