package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import lombok.experimental.UtilityClass;

/** Bitstream and MP4 box writing that the synthetic sources share. */
@UtilityClass
public class SyntheticBitstreams {

  private static final int HEVC_VPS = 32;
  private static final int HEVC_PPS = 34;
  private static final int LEB128_MAX_BYTES = 8;

  // ISO/IEC 14496-12 12.1.3: the fields of a visual sample entry before its child boxes.
  private static final int VISUAL_SAMPLE_ENTRY_FIELDS = 78;

  // ITU-T H.265 7.4.2: a byte 3 follows every two zero bytes that precede a byte of 3 or less.
  static byte[] withEmulationPrevention(byte[] rbsp) {
    var escaped = new ByteArrayOutputStream();
    var zeros = 0;
    for (var octet : rbsp) {
      if (zeros == 2 && Byte.toUnsignedInt(octet) <= 3) {
        escaped.write(3);
        zeros = 0;
      }

      escaped.write(octet);
      zeros = octet == 0 ? zeros + 1 : 0;
    }

    return escaped.toByteArray();
  }

  /** Writes values most significant bit first and pads the last byte with zero bits. */
  static final class BitWriter {

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private int current;
    private int filled;

    void write(long value, int width) {
      for (var bit = width - 1; bit >= 0; bit--) {
        current = (current << 1) | (int) ((value >> bit) & 1);
        filled++;
        if (filled == Byte.SIZE) {
          bytes.write(current);
          current = 0;
          filled = 0;
        }
      }
    }

    // ITU-T H.265 9.2: ue(v) as leading zero bits, then the value plus 1.
    void writeUnsignedExpGolomb(long value) {
      var coded = value + 1;
      var width = Long.SIZE - Long.numberOfLeadingZeros(coded);
      write(0, width - 1);
      write(coded, width);
    }

    // ITU-T H.265 9.2.2: se(v) maps a positive k to 2k - 1 and any other k to -2k.
    void writeSignedExpGolomb(long value) {
      writeUnsignedExpGolomb(value > 0 ? 2 * value - 1 : -2 * value);
    }

    byte[] bytes() {
      if (filled > 0) {
        bytes.write(current << (Byte.SIZE - filled));
        current = 0;
        filled = 0;
      }

      return bytes.toByteArray();
    }
  }

  // CRC-32/MPEG-2: polynomial 0x04C11DB7, most significant bit first, initial value 0xFFFFFFFF and
  // no final exclusive or, so the CRC of the bytes followed by their CRC is zero.
  static int crc32Mpeg2(byte[] bytes) {
    var crc = 0xFFFFFFFF;
    for (var octet : bytes) {
      crc ^= (octet & 0xFF) << 24;
      for (var bit = 0; bit < Byte.SIZE; bit++) {
        crc = (crc & 0x80000000) == 0 ? crc << 1 : (crc << 1) ^ 0x04C11DB7;
      }
    }

    return crc;
  }

  // The Annex B stream's access units, each split before an access unit delimiter, as the NAL
  // units'
  // upper-case hex.
  static List<List<String>> accessUnitsOf(byte[] annexB, Predicate<byte[]> isDelimiter) {
    var hex = HexFormat.of().withUpperCase();
    var units = new ArrayList<List<String>>();
    for (var unit : nalUnitsOf(annexB)) {
      if (isDelimiter.test(unit) || units.isEmpty()) {
        units.add(new ArrayList<>());
      }

      units.getLast().add(hex.formatHex(unit));
    }

    return units.stream().map(List::copyOf).toList();
  }

  // AV1 4.10.5: an unsigned value in little-endian groups of 7 bits, each but the last with its
  // high bit set, in at most eight bytes. Every caller reads the value as an int, so a larger one
  // is refused rather than cut to its low bits.
  static int leb128(ByteBuffer reading) {
    var value = 0L;
    var length = 0;
    int octet;
    do {
      assertThat(length)
          .as("the bytes of the leb128 value before this one")
          .isLessThan(LEB128_MAX_BYTES);
      octet = Byte.toUnsignedInt(reading.get());
      value |= (long) (octet & 0x7F) << (7 * length);
      length++;
    } while ((octet & 0x80) != 0);

    assertThat(value).as("the leb128 value").isLessThanOrEqualTo(Integer.MAX_VALUE);
    return (int) value;
  }

  /**
   * The HEVC parameter sets of the Annex B stream, the VPS, SPS and PPS (ITU-T H.265 table 7-1), as
   * upper-case hex in stream order, each distinct set once however often the stream repeats it.
   */
  public static List<String> hevcParameterSetsOf(byte[] annexB) {
    var hex = HexFormat.of().withUpperCase();
    return nalUnitsOf(annexB).stream()
        .filter(unit -> isHevcParameterSet((Byte.toUnsignedInt(unit[0]) >> 1) & 0x3F))
        .map(hex::formatHex)
        .distinct()
        .toList();
  }

  private static boolean isHevcParameterSet(int type) {
    return type >= HEVC_VPS && type <= HEVC_PPS;
  }

  static List<byte[]> nalUnitsOf(byte[] annexB) {
    var starts = new ArrayList<Integer>();
    for (var index = 0; index + 2 < annexB.length; index++) {
      if (annexB[index] == 0 && annexB[index + 1] == 0 && annexB[index + 2] == 1) {
        starts.add(index + 3);
      }
    }

    var units = new ArrayList<byte[]>();
    for (var index = 0; index < starts.size(); index++) {
      var end = index + 1 < starts.size() ? starts.get(index + 1) - 3 : annexB.length;
      while (end > starts.get(index) && annexB[end - 1] == 0) {
        end--;
      }

      units.add(Arrays.copyOfRange(annexB, starts.get(index), end));
    }

    assertThat(units).as("the NAL units of the encode").isNotEmpty();
    return units;
  }

  static void writeAnnexB(ByteArrayOutputStream target, byte[] unit) {
    target.writeBytes(new byte[] {0, 0, 0, 1});
    target.writeBytes(unit);
  }

  // The MP4 with the box appended to its sample entry of the type. FFmpeg writes the moov behind
  // the mdat, so no chunk offset moves.
  static byte[] withSampleEntryChild(byte[] mp4, String sampleEntry, byte[] child) {
    return withSampleEntryChildren(mp4, sampleEntry, List.of(child));
  }

  /**
   * The MP4 with the next of the children appended to each sample entry of the type, in the order
   * of their tracks, as a dual-track source carries one record in each track.
   */
  public static byte[] withSampleEntryChildren(
      byte[] mp4, String sampleEntry, List<byte[]> children) {
    var remaining = children.iterator();
    var rebuilt = new ByteArrayOutputStream();
    var position = 0;
    var passedMdat = false;
    while (position < mp4.length) {
      var size = ByteBuffer.wrap(mp4, position, 4).getInt();
      var bytes = Arrays.copyOfRange(mp4, position, position + size);
      var type = typeOf(bytes);
      passedMdat |= type.equals("mdat");
      if (type.equals("moov")) {
        assertThat(passedMdat).as("the moov follows the mdat").isTrue();
        bytes =
            appended(
                bytes, List.of("trak", "mdia", "minf", "stbl", "stsd", sampleEntry), remaining);
      }

      rebuilt.writeBytes(bytes);
      position += size;
    }

    assertThat(remaining.hasNext()).as("a %s sample entry for each child", sampleEntry).isFalse();
    return rebuilt.toByteArray();
  }

  // The box with the child appended to the last box of the path below it.
  private static byte[] appended(byte[] box, List<String> path, Iterator<byte[]> children) {
    var type = typeOf(box);
    var fields =
        switch (type) {
          case "stsd" -> 8;
          case "hvc1", "hev1", "avc1", "av01" -> VISUAL_SAMPLE_ENTRY_FIELDS;
          default -> 0;
        };
    var body = new ByteArrayOutputStream();
    body.write(box, 8, fields);
    var position = 8 + fields;
    while (position < box.length) {
      var size = ByteBuffer.wrap(box, position, 4).getInt();
      var nested = Arrays.copyOfRange(box, position, position + size);
      if (!path.isEmpty() && typeOf(nested).equals(path.getFirst())) {
        nested = appended(nested, path.subList(1, path.size()), children);
      }

      body.writeBytes(nested);
      position += size;
    }

    if (path.isEmpty()) {
      assertThat(children.hasNext()).as("a child for each %s sample entry", type).isTrue();
      body.writeBytes(children.next());
    }

    return ByteBuffer.allocate(8 + body.size())
        .putInt(8 + body.size())
        .put(type.getBytes(StandardCharsets.US_ASCII))
        .put(body.toByteArray())
        .array();
  }

  private static String typeOf(byte[] box) {
    return new String(box, 4, 4, StandardCharsets.US_ASCII);
  }
}
