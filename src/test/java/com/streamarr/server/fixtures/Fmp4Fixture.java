package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;

public final class Fmp4Fixture {

  // ISO/IEC 14496-15 E.3: general_profile_space 0 to 3 prefixes the profile with no letter or A to
  // C.
  private static final List<String> PROFILE_SPACE_PREFIXES = List.of("", "A", "B", "C");
  // A visual sample entry's fixed fields precede its child boxes (ISO/IEC 14496-12 12.1.3).
  private static final int VISUAL_SAMPLE_ENTRY_FIELDS = 78;
  private static final int HVCC_ARRAY_COUNT_OFFSET = 22;
  private static final int PREFIX_SEI = 39;
  private static final int SUFFIX_SEI = 40;
  private static final Set<Integer> SEI_TYPES = Set.of(PREFIX_SEI, SUFFIX_SEI);
  private static final int AUDIO_HANDLER_TYPE = 0x736F756E; // soun

  private Fmp4Fixture() {}

  /** The number of samples in the first audio track across every fragment of the media. */
  public static long audioSampleCount(byte[] media) {
    var topLevel = boxes(ByteBuffer.wrap(media));
    var track =
        requiredBox(topLevel, "moov").children("trak").stream()
            .filter(
                box -> box.child("mdia").child("hdlr").payload().getInt(8) == AUDIO_HANDLER_TYPE)
            .findFirst()
            .orElseThrow();
    var trackId = headerField(track.child("tkhd"));
    return topLevel.stream()
        .filter(box -> box.type().equals("moof"))
        .flatMap(box -> box.children("traf").stream())
        .filter(box -> Integer.toUnsignedLong(box.child("tfhd").payload().getInt(4)) == trackId)
        .flatMap(box -> box.children("trun").stream())
        .mapToLong(box -> Integer.toUnsignedLong(box.payload().getInt(4)))
        .sum();
  }

  /** The type of the first ISOBMFF box: {@code ftyp} opens an initialization segment. */
  public static String firstBoxType(byte[] media) {
    assertThat(media).hasSizeGreaterThanOrEqualTo(8);
    return new String(media, 4, 4, StandardCharsets.US_ASCII);
  }

  /** The type of the video track's sample entry, such as {@code avc1} or {@code hvc1}. */
  public static String videoSampleEntryType(byte[] initialization) {
    return videoSampleEntry(initialization).type();
  }

  /** The AVC codec parameter carried by the video track's initialization sample entry. */
  public static String avcCodecString(byte[] initialization) {
    var track =
        requiredBox(boxes(ByteBuffer.wrap(initialization)), "moov").children("trak").stream()
            .filter(Fmp4Fixture::isVideo)
            .findFirst()
            .orElseThrow();
    var descriptions = track.child("mdia").child("minf").child("stbl").child("stsd").payload();
    // stsd has a full-box header and entry count; an AVC visual sample entry has 78 fixed bytes.
    var sample =
        requiredBox(boxes(descriptions.slice(8, descriptions.remaining() - 8)), "avc1").payload();
    var configuration =
        requiredBox(boxes(sample.slice(78, sample.remaining() - 78)), "avcC").payload();
    assertThat(configuration.get(0)).isEqualTo((byte) 1);
    return "avc1.%02X%02X%02X"
        .formatted(configuration.get(1), configuration.get(2), configuration.get(3));
  }

  /**
   * The AV1 codec parameter of the video track's sample entry in its short form, built from its
   * av1C as the AV1 ISOBMFF binding's codecs parameter string specifies: the profile, the level
   * with its tier, and the bit depth.
   */
  public static String av1CodecString(byte[] initialization) {
    var entry = videoSampleEntry(initialization);
    var av1C = entry.visualChild("av1C").payload();
    var profileAndLevel = Byte.toUnsignedInt(av1C.get(1));
    var flags = Byte.toUnsignedInt(av1C.get(2));
    var bitDepth = (flags & 0x20) == 0 ? bitDepthOf(flags) : 12;
    return String.format(
        Locale.ROOT,
        "%s.%d.%02d%s.%02d",
        entry.type(),
        profileAndLevel >> 5,
        profileAndLevel & 0x1F,
        (flags & 0x80) == 0 ? "M" : "H",
        bitDepth);
  }

  // av1C: seq_tier_0, high_bitdepth, twelve_bit, then the chroma fields.
  private static int bitDepthOf(int flags) {
    return (flags & 0x40) == 0 ? 8 : 10;
  }

  /**
   * The HEVC codec parameter of the video track's sample entry, built from its type and its hvcC as
   * ISO/IEC 14496-15 annex E specifies: the profile, the compatibility flags in reverse bit order,
   * the tier and level, and the constraint bytes without trailing zero bytes.
   */
  public static String hevcCodecString(byte[] initialization) {
    var entry = videoSampleEntry(initialization);
    var hvcC = entry.visualChild("hvcC").payload();
    var profileByte = Byte.toUnsignedInt(hvcC.get(1));
    var codec =
        new StringBuilder(entry.type())
            .append('.')
            .append(PROFILE_SPACE_PREFIXES.get(profileByte >> 6))
            .append(profileByte & 0x1F)
            .append('.')
            .append(Integer.toHexString(Integer.reverse(hvcC.getInt(2))).toUpperCase(Locale.ROOT))
            .append('.')
            .append((profileByte & 0x20) == 0 ? 'L' : 'H')
            .append(Byte.toUnsignedInt(hvcC.get(12)));
    var constraints = new byte[6];
    hvcC.get(6, constraints);
    var last = constraints.length;
    while (last > 0 && constraints[last - 1] == 0) {
      last--;
    }

    for (var index = 0; index < last; index++) {
      codec.append('.').append("%02X".formatted(constraints[index]));
    }

    return codec.toString();
  }

  /**
   * The messages of each prefix SEI NAL unit in the video sample entry's hvcC, in order (ITU-T
   * H.265 7.3.5). Each unit's header must name the base layer and a temporal identifier (7.4.2.2).
   */
  public static List<List<SeiMessage>> hvccSeiMessages(byte[] initialization) {
    return hvccSeiMessagesOfType(initialization, PREFIX_SEI);
  }

  /**
   * The messages of each suffix SEI NAL unit in the video sample entry's hvcC, in order, read as
   * {@link #hvccSeiMessages} reads a prefix unit's.
   */
  public static List<List<SeiMessage>> hvccSuffixSeiMessages(byte[] initialization) {
    return hvccSeiMessagesOfType(initialization, SUFFIX_SEI);
  }

  private static List<List<SeiMessage>> hvccSeiMessagesOfType(byte[] initialization, int type) {
    return hvccNalUnits(initialization).stream()
        .filter(unit -> nalUnitType(unit) == type)
        .map(Fmp4Fixture::seiMessagesOf)
        .toList();
  }

  /**
   * The Dolby Vision configuration records (dvcC, dvvC or dvwC) of the video sample entry, each
   * checked against the box type that its profile takes.
   */
  public static List<DolbyVisionConfigurationBox> dolbyVisionRecords(byte[] initialization) {
    return boxes(videoSampleEntry(initialization).visualChildren()).stream()
        .filter(box -> box.type().matches("dv[cvw]C"))
        .map(box -> DolbyVisionConfigurationBox.read(box.type(), box.payload()))
        .toList();
  }

  /**
   * The NAL unit types of each sample, for fragments that each hold one track run of the HEVC
   * track, samples back to back and delimited by the trun or tfhd sizes (ISO/IEC 14496-12 8.8.7,
   * 8.8.8).
   */
  public static List<List<Integer>> sampleNalUnitTypes(byte[] initialization, byte[] media) {
    return sampleNalUnits(initialization, media).stream()
        .map(units -> units.stream().map(Fmp4Fixture::nalUnitType).toList())
        .toList();
  }

  /**
   * The messages of each sample's prefix and suffix SEI NAL units, in order, each with its payload
   * as an SEI message carries it (ITU-T H.265 7.3.5), for media that {@link #sampleNalUnitTypes}
   * reads. A sample without an SEI NAL unit holds no message.
   */
  public static List<List<SeiMessage>> sampleSeiMessages(byte[] initialization, byte[] media) {
    return sampleNalUnits(initialization, media).stream()
        .map(units ->
            units.stream()
                .filter(unit -> SEI_TYPES.contains(nalUnitType(unit)))
                .flatMap(unit -> seiMessagesOf(unit).stream())
                .toList())
        .toList();
  }

  /**
   * The messages of one prefix or suffix SEI NAL unit, given as hex with its header, as {@link
   * #sampleSeiMessages} reads each unit of a sample: for an Annex B stream's units.
   */
  public static List<SeiMessage> seiMessagesOfUnit(String unitHex) {
    var unit = HexFormat.of().parseHex(unitHex);
    assertThat(SEI_TYPES).as("the SEI NAL unit types").contains(nalUnitType(unit));
    return seiMessagesOf(unit);
  }

  /** Each video sample's NAL units in order, each without its length, as upper-case hex. */
  public static List<List<String>> sampleNalUnitsHex(byte[] initialization, byte[] media) {
    var hex = HexFormat.of().withUpperCase();
    return sampleNalUnits(initialization, media).stream()
        .map(units -> units.stream().map(hex::formatHex).toList())
        .toList();
  }

  /**
   * Each sample's NAL units of the type, in order, each as upper-case hex with its header and any
   * emulation prevention bytes, for media that {@link #sampleNalUnitTypes} reads. An avc1 sample
   * entry takes H.264's NAL unit types, and an HEVC one HEVC's.
   */
  public static List<List<String>> sampleNalUnitsOfType(
      byte[] initialization, byte[] media, int type) {
    var hex = HexFormat.of().withUpperCase();
    var avc = isAvc(videoSampleEntry(initialization));
    return sampleNalUnits(initialization, media).stream()
        .map(units ->
            units.stream()
                .filter(unit -> nalUnitType(unit, avc) == type)
                .map(hex::formatHex)
                .toList())
        .toList();
  }

  // Each sample's NAL units, each without its length.
  private static List<List<byte[]>> sampleNalUnits(byte[] initialization, byte[] media) {
    var lengthSize = nalUnitLengthSize(videoSampleEntry(initialization));
    return sampleBytes(media).stream().map(sample -> nalUnitsOf(sample, lengthSize)).toList();
  }

  // ISO/IEC 14496-15 5.3.2.1.2 and 8.3.2.1.2: lengthSizeMinusOne sits in the low 2 bits of the
  // avcC's fifth byte and of the hvcC's 22nd.
  private static int nalUnitLengthSize(Box sampleEntry) {
    if (isAvc(sampleEntry)) {
      return (sampleEntry.visualChild("avcC").payload().get(4) & 0x03) + 1;
    }

    return (sampleEntry.visualChild("hvcC").payload().get(21) & 0x03) + 1;
  }

  private static boolean isAvc(Box sampleEntry) {
    return sampleEntry.type().equals("avc1");
  }

  // Each sample's bytes, from the run that precedes each mdat.
  private static List<ByteBuffer> sampleBytes(byte[] media) {
    var samples = new ArrayList<ByteBuffer>();
    var run = new TrackRun(-1, List.of());
    var boxStart = 0L;
    for (var box : boxes(ByteBuffer.wrap(media))) {
      if (box.type().equals("moof")) {
        run = trackRun(box, boxStart);
      }

      if (box.type().equals("mdat")) {
        var data = box.payload();
        assertThat(run.dataStart())
            .as("the data offset of the run that precedes the mdat")
            .isEqualTo(boxStart + 8);
        assertThat(run.sampleSizes().stream().mapToInt(Integer::intValue).sum())
            .as("the sample sizes of the run that precedes the mdat")
            .isEqualTo(data.remaining());
        for (var size : run.sampleSizes()) {
          samples.add(data.slice(data.position(), size));
          data.position(data.position() + size);
        }
      }

      boxStart += 8 + box.payload().remaining();
    }

    return samples;
  }

  /**
   * Each av01 sample's OBUs (AV1 5.3), in order, each with its type and its payload after its
   * header and size field, for media that {@link #sampleNalUnitTypes} reads.
   */
  public static List<List<Obu>> sampleObus(byte[] initialization, byte[] media) {
    assertThat(videoSampleEntryType(initialization)).as("the video sample entry").isEqualTo("av01");
    return sampleBytes(media).stream().map(Fmp4Fixture::obusOf).toList();
  }

  /** An OBU's type (AV1 6.2.2) and its payload as upper-case hex. */
  public record Obu(int type, String payloadHex) {

    // AV1 6.2.2 and 6.7.1: the metadata OBU type and the metadata type of ITU-T T.35.
    private static final int METADATA = 5;
    private static final int METADATA_TYPE_ITUT_T35 = 4;

    /**
     * The ITU-T T.35 country code of a metadata OBU whose metadata_type is ITU-T T.35 (AV1 5.8.1),
     * read as leb128, which AV1 4.10.5 lets an encoder write in more bytes than the value needs;
     * empty for every other OBU.
     */
    public OptionalInt t35CountryCode() {
      if (type != METADATA) {
        return OptionalInt.empty();
      }

      var reading = ByteBuffer.wrap(HexFormat.of().parseHex(payloadHex));
      if (SyntheticBitstreams.leb128(reading) != METADATA_TYPE_ITUT_T35
          || !reading.hasRemaining()) {
        return OptionalInt.empty();
      }

      return OptionalInt.of(Byte.toUnsignedInt(reading.get()));
    }
  }

  // The OBUs of one temporal unit whose every OBU has a size field, as IVF stores it.
  static List<Obu> obusOf(byte[] temporalUnit) {
    return obusOf(ByteBuffer.wrap(temporalUnit));
  }

  private static List<Obu> obusOf(ByteBuffer sample) {
    var reading = sample.duplicate();
    var obus = new ArrayList<Obu>();
    while (reading.hasRemaining()) {
      var header = Byte.toUnsignedInt(reading.get());
      assertThat(header & 0x02).as("the OBU's obu_has_size_field").isNotZero();
      if ((header & 0x04) != 0) {
        reading.get();
      }

      var size = SyntheticBitstreams.leb128(reading);
      assertThat(size)
          .as("the OBU's size against the bytes that remain")
          .isLessThanOrEqualTo(reading.remaining());
      var payload = new byte[size];
      reading.get(payload);
      obus.add(new Obu((header >> 3) & 0x0F, HexFormat.of().withUpperCase().formatHex(payload)));
    }

    return obus;
  }

  /** The colour description of the video sample entry's nclx colr box (ISO/IEC 14496-12 12.1.5). */
  public static ColourDescription colourDescription(byte[] initialization) {
    var colr = videoSampleEntry(initialization).visualChild("colr").payload();
    var type = new byte[4];
    colr.get(type);
    assertThat(new String(type, StandardCharsets.US_ASCII)).as("the colr type").isEqualTo("nclx");
    return new ColourDescription(
        Short.toUnsignedInt(colr.getShort()),
        Short.toUnsignedInt(colr.getShort()),
        Short.toUnsignedInt(colr.getShort()));
  }

  /** The ITU-T H.273 colour primaries, transfer characteristics and matrix coefficients. */
  public record ColourDescription(int primaries, int transfer, int matrix) {}

  /**
   * The hvcC's arrays (ISO/IEC 14496-15 8.3.3.1.2): each array's completeness, NAL unit type and
   * NAL units. A complete array holds every NAL unit of its type, and the samples none.
   */
  public static List<HvccArray> hvccArrays(byte[] initialization) {
    var hvcC = videoSampleEntry(initialization).visualChild("hvcC").payload();
    hvcC.position(HVCC_ARRAY_COUNT_OFFSET);
    var arrays = Byte.toUnsignedInt(hvcC.get());
    var read = new ArrayList<HvccArray>();
    for (var array = 0; array < arrays; array++) {
      var completenessAndType = Byte.toUnsignedInt(hvcC.get());
      var count = Short.toUnsignedInt(hvcC.getShort());
      var units = new ArrayList<String>();
      for (var unit = 0; unit < count; unit++) {
        var bytes = new byte[Short.toUnsignedInt(hvcC.getShort())];
        hvcC.get(bytes);
        units.add(HexFormat.of().withUpperCase().formatHex(bytes));
      }

      read.add(
          new HvccArray(
              (completenessAndType & 0x80) != 0, completenessAndType & 0x3F, List.copyOf(units)));
    }

    return read;
  }

  /** One hvcC array: whether it is complete, its NAL unit type and its NAL units as hex. */
  public record HvccArray(boolean complete, int nalUnitType, List<String> unitsHex) {}

  // Where a track run's first sample starts in the media, and the size of each of its samples.
  private record TrackRun(long dataStart, List<Integer> sampleSizes) {}

  // The run's data offset counts from the tfhd's base data offset, or else from the moof's first
  // byte, as default-base-is-moof and the first track fragment of a moof both give.
  private static TrackRun trackRun(Box fragment, long fragmentStart) {
    var trackFragments = fragment.children("traf");
    assertThat(trackFragments).as("the track fragments of a moof").hasSize(1);
    var header = trackFragments.getFirst().child("tfhd").payload();
    var headerFlags = header.getInt(0) & 0x00FF_FFFF;
    // track_ID, then the optional base data offset, sample description index and default duration.
    var defaultSizeOffset =
        8 + ((headerFlags & 0x01) == 0 ? 0 : 8) + Integer.bitCount(headerFlags & 0x0A) * 4;
    var run = trackFragments.getFirst().child("trun").payload();
    var runFlags = run.getInt(0) & 0x00FF_FFFF;
    var count = run.getInt(4);
    assertThat(runFlags & 0x01).as("the run's data offset").isNotZero();
    var base = (headerFlags & 0x01) == 0 ? fragmentStart : header.getLong(8);
    var dataStart = base + run.getInt(8);
    // The data offset and first-sample flags precede the per-sample fields.
    var position = 8 + Integer.bitCount(runFlags & 0x005) * 4;
    var fieldsPerSample = Integer.bitCount(runFlags & 0xF00);
    var sizes = new ArrayList<Integer>();
    for (var sample = 0; sample < count; sample++) {
      var fields = position + sample * fieldsPerSample * 4;
      if ((runFlags & 0x200) == 0) {
        assertThat(headerFlags & 0x10).as("a default sample size").isNotZero();
        sizes.add(header.getInt(defaultSizeOffset));
        continue;
      }

      sizes.add(run.getInt(fields + ((runFlags & 0x100) == 0 ? 0 : 4)));
    }

    return new TrackRun(dataStart, sizes);
  }

  private static List<byte[]> nalUnitsOf(ByteBuffer sample, int lengthSize) {
    var units = new ArrayList<byte[]>();
    while (sample.hasRemaining()) {
      var length = 0;
      for (var index = 0; index < lengthSize; index++) {
        length = (length << 8) | Byte.toUnsignedInt(sample.get());
      }

      assertThat(length).as("NAL unit length").isBetween(1, sample.remaining());
      var unit = new byte[length];
      sample.get(unit);
      units.add(unit);
    }

    return units;
  }

  /** One SEI message: its payload type and its payload in hexadecimal, without emulation bytes. */
  public record SeiMessage(int payloadType, String payloadHex) {}

  /** The first video sample's composition time in seconds, without a demuxer's timestamp shift. */
  public static double firstVideoPresentationTime(byte[] media) {
    var topLevel = boxes(ByteBuffer.wrap(media));
    var track =
        requiredBox(topLevel, "moov").children("trak").stream()
            .filter(Fmp4Fixture::isVideo)
            .findFirst()
            .orElseThrow();
    var trackId = headerField(track.child("tkhd"));
    var timescale = headerField(track.child("mdia").child("mdhd"));
    assertThat(timescale).isPositive();
    var fragment =
        topLevel.stream()
            .filter(box -> box.type().equals("moof"))
            .flatMap(box -> box.children("traf").stream())
            .filter(box -> Integer.toUnsignedLong(box.child("tfhd").payload().getInt(4)) == trackId)
            .findFirst()
            .orElseThrow();
    return (decodeTime(fragment.child("tfdt")) + compositionOffset(fragment.child("trun")))
        / (double) timescale;
  }

  /**
   * The media time in seconds of the video track's edit, or 0 without one, which a player subtracts
   * from each sample's composition time (ISO/IEC 14496-12 8.6.6). A Media Source Extensions player
   * need only support one edit at media rate one, so any other edit list fails.
   */
  public static double videoEditMediaTime(byte[] initialization) {
    var track =
        requiredBox(boxes(ByteBuffer.wrap(initialization)), "moov").children("trak").stream()
            .filter(Fmp4Fixture::isVideo)
            .findFirst()
            .orElseThrow();
    var editBoxes = track.children("edts");
    if (editBoxes.isEmpty()) {
      return 0;
    }

    var editList = editBoxes.getFirst().child("elst").payload();
    assertThat(editList.getInt(4)).as("the edits of the video track's edit list").isOne();
    // The edit holds its segment duration, its media time and its media rate (8.6.6.2).
    var mediaTime = (long) editList.getInt(12);
    var rate = 16;
    if (editList.get(0) == 1) {
      mediaTime = editList.getLong(16);
      rate = 24;
    }

    assertThat(mediaTime)
        .as("the media time of the video track's edit, where -1 marks an empty edit")
        .isNotNegative();
    assertThat(editList.getShort(rate)).as("the integer part of the edit's media rate").isOne();
    assertThat(editList.getShort(rate + 2)).as("the fraction of the edit's media rate").isZero();
    return mediaTime / (double) headerField(track.child("mdia").child("mdhd"));
  }

  // The first sample entry of the video track's stsd, whose full-box header and entry count take 8
  // bytes.
  private static Box videoSampleEntry(byte[] initialization) {
    var track =
        requiredBox(boxes(ByteBuffer.wrap(initialization)), "moov").children("trak").stream()
            .filter(Fmp4Fixture::isVideo)
            .findFirst()
            .orElseThrow();
    var descriptions = track.child("mdia").child("minf").child("stbl").child("stsd").payload();
    return boxes(descriptions.slice(8, descriptions.remaining() - 8)).getFirst();
  }

  // The NAL units of the hvcC arrays, each without its length.
  private static List<byte[]> hvccNalUnits(byte[] initialization) {
    return hvccArrays(initialization).stream()
        .flatMap(array -> array.unitsHex().stream())
        .map(HexFormat.of()::parseHex)
        .toList();
  }

  private static int nalUnitType(byte[] unit) {
    return nalUnitType(Byte.toUnsignedInt(unit[0]));
  }

  // ITU-T H.264 7.3.1 and H.265 7.3.1.2.
  private static int nalUnitType(byte[] unit, boolean avc) {
    return avc ? unit[0] & 0x1F : nalUnitType(unit);
  }

  private static int nalUnitType(int firstHeaderByte) {
    return (firstHeaderByte >> 1) & 0x3F;
  }

  // The SEI messages of the NAL unit's RBSP, after its 2-byte header, with each emulation
  // prevention byte removed (ITU-T H.265 7.3.5 and 7.4.2).
  private static List<SeiMessage> seiMessagesOf(byte[] unit) {
    assertThat(unit[0] & 0x80).as("forbidden_zero_bit").isZero();
    assertThat(((unit[0] & 0x01) << 5) | (Byte.toUnsignedInt(unit[1]) >> 3))
        .as("nuh_layer_id")
        .isZero();
    assertThat(unit[1] & 0x07).as("nuh_temporal_id_plus1").isPositive();
    var rbsp = new ByteArrayOutputStream();
    var zeros = 0;
    for (var index = 2; index < unit.length; index++) {
      var octet = Byte.toUnsignedInt(unit[index]);
      if (zeros >= 2 && octet == 3) {
        zeros = 0;
        continue;
      }

      zeros = octet == 0 ? zeros + 1 : 0;
      rbsp.write(octet);
    }

    var reading = ByteBuffer.wrap(rbsp.toByteArray());
    var messages = new ArrayList<SeiMessage>();
    while (reading.remaining() > 1) {
      var type = seiCodedValue(reading);
      var payload = new byte[seiCodedValue(reading)];
      reading.get(payload);
      messages.add(new SeiMessage(type, HexFormat.of().withUpperCase().formatHex(payload)));
    }

    assertThat(Byte.toUnsignedInt(reading.get())).as("the RBSP stop byte").isEqualTo(0x80);
    // ITU-T H.265 7.3.2.4: an SEI RBSP holds at least one SEI message.
    assertThat(messages).as("the messages of an SEI NAL unit").isNotEmpty();
    return messages;
  }

  // An SEI payload type or size: each 0xFF byte adds 255 until another byte ends the value.
  private static int seiCodedValue(ByteBuffer reading) {
    var value = 0;
    var octet = 0xFF;
    while (octet == 0xFF) {
      octet = Byte.toUnsignedInt(reading.get());
      value += octet;
    }

    return value;
  }

  private static boolean isVideo(Box track) {
    var handler = track.child("mdia").child("hdlr").payload();
    var type = new byte[4];
    handler.get(8, type);
    return new String(type, StandardCharsets.US_ASCII).equals("vide");
  }

  private static long headerField(Box header) {
    var fields = header.payload();
    var timestampsLength = fields.get(0) == 1 ? 16 : 8;
    return Integer.toUnsignedLong(fields.getInt(4 + timestampsLength));
  }

  private static long decodeTime(Box decodeTime) {
    var fields = decodeTime.payload();
    return fields.get(0) == 1 ? fields.getLong(4) : Integer.toUnsignedLong(fields.getInt(4));
  }

  private static long compositionOffset(Box run) {
    var fields = run.payload();
    var flags = fields.getInt(0) & 0x00FF_FFFF;
    assertThat(Integer.toUnsignedLong(fields.getInt(4))).as("video sample count").isPositive();
    if ((flags & 0x800) == 0) {
      return 0;
    }

    // data offset, first-sample flags, duration, size and flags precede the composition offset.
    var offset = 8 + 4 * Integer.bitCount(flags & 0x705);
    return fields.get(0) == 1
        ? fields.getInt(offset)
        : Integer.toUnsignedLong(fields.getInt(offset));
  }

  private static List<Box> boxes(ByteBuffer contents) {
    var fields = contents.asReadOnlyBuffer();
    var result = new ArrayList<Box>();
    while (fields.hasRemaining()) {
      assertThat(fields.remaining()).as("box header").isGreaterThanOrEqualTo(8);
      var size = fields.getInt();
      assertThat(size).as("box size").isBetween(8, fields.remaining() + 4);
      var type = new byte[4];
      fields.get(type);
      result.add(
          new Box(
              new String(type, StandardCharsets.US_ASCII),
              fields.slice(fields.position(), size - 8)));
      fields.position(fields.position() + size - 8);
    }

    return result;
  }

  private static Box requiredBox(List<Box> boxes, String type) {
    return boxes.stream().filter(box -> box.type().equals(type)).findFirst().orElseThrow();
  }

  private record Box(String type, ByteBuffer payload) {

    private List<Box> children(String childType) {
      return boxes(payload).stream().filter(box -> box.type().equals(childType)).toList();
    }

    private Box child(String childType) {
      return children(childType).getFirst();
    }

    private ByteBuffer visualChildren() {
      return payload.slice(
          VISUAL_SAMPLE_ENTRY_FIELDS, payload.remaining() - VISUAL_SAMPLE_ENTRY_FIELDS);
    }

    private Box visualChild(String childType) {
      return requiredBox(boxes(visualChildren()), childType);
    }
  }

  /**
   * The stream session's stored initialization segment followed by the media segment, which a
   * player decodes together.
   */
  public static byte[] withInitializationSegment(
      SegmentStore segmentStore, StreamSessionRegistration registration, byte[] mediaSegment) {
    var media = new ByteArrayOutputStream();
    media.writeBytes(
        StoredSegments.bytes(segmentStore, registration, SegmentNames.INITIALIZATION_SEGMENT_NAME));
    media.writeBytes(mediaSegment);
    return media.toByteArray();
  }

  /** The stream session's stored initialization segment followed by its stored media segment. */
  public static byte[] withInitializationSegment(
      SegmentStore segmentStore, StreamSessionRegistration registration, String mediaSegmentName) {
    return withInitializationSegment(
        segmentStore,
        registration,
        StoredSegments.bytes(segmentStore, registration, mediaSegmentName));
  }

  /**
   * The stored initialization segment in the stored media segment's own directory, such as an audio
   * rendition's, followed by the media segment.
   */
  public static byte[] withInitializationSegmentBeside(
      SegmentStore segmentStore, StreamSessionRegistration registration, String storedSegmentName) {
    var directory = storedSegmentName.substring(0, storedSegmentName.lastIndexOf('/') + 1);
    var media = new ByteArrayOutputStream();
    media.writeBytes(
        StoredSegments.bytes(
            segmentStore, registration, directory + SegmentNames.INITIALIZATION_SEGMENT_NAME));
    media.writeBytes(StoredSegments.bytes(segmentStore, registration, storedSegmentName));
    return media.toByteArray();
  }
}
