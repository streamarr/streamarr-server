package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.experimental.UtilityClass;

/** Bitstream and MP4 box writing that the synthetic sources share. */
@UtilityClass
class SyntheticBitstreams {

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

    byte[] bytes() {
      if (filled > 0) {
        bytes.write(current << (Byte.SIZE - filled));
        current = 0;
        filled = 0;
      }

      return bytes.toByteArray();
    }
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
            appended(bytes, List.of("trak", "mdia", "minf", "stbl", "stsd", sampleEntry), child);
      }

      rebuilt.writeBytes(bytes);
      position += size;
    }

    return rebuilt.toByteArray();
  }

  // The box with the child appended to the last box of the path below it.
  private static byte[] appended(byte[] box, List<String> path, byte[] child) {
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
        nested = appended(nested, path.subList(1, path.size()), child);
      }

      body.writeBytes(nested);
      position += size;
    }

    if (path.isEmpty()) {
      body.writeBytes(child);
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
