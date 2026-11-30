package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import lombok.Builder;
import lombok.NonNull;

/**
 * The fields of a Dolby Vision configuration record that a copy's checks read, as Dolby's ISO base
 * media file format specification lays the record out: version 1.0, the profile (7 bits), the level
 * (6 bits), the RPU, enhancement-layer and base-layer flags, the base layer's compatibility
 * identifier (4 bits), the metadata compression (2 bits), and reserved zeros to 24 bytes. A record
 * declares an RPU and a base layer unless it describes one track of a dual-track source.
 */
@Builder
public record DolbyVisionConfigurationBox(
    int profile, int level, int compatibilityId, int compression, @NonNull Layers layers) {

  private static final int RECORD_BYTES = 24;

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class DolbyVisionConfigurationBoxBuilder {
    private Layers layers = Layers.RPU_AND_BASE_LAYER;
  }

  /**
   * The layers that the record's rpu_present, el_present and bl_present flags name: a single-track
   * stream's, or those of a dual-track source's base layer track or enhancement layer track.
   */
  public enum Layers {
    RPU_AND_BASE_LAYER(0x05),
    BASE_LAYER(0x01),
    RPU_AND_ENHANCEMENT_LAYER(0x06);

    private final int flags;

    Layers(int flags) {
      this.flags = flags;
    }

    /** Whether the track's samples carry RPUs. */
    public boolean rpuPresent() {
      return (flags & 0x04) != 0;
    }

    private static Layers of(int flags) {
      return Arrays.stream(values())
          .filter(layers -> layers.flags == flags)
          .findFirst()
          .orElseThrow(
              () -> new AssertionError("A record whose layer flags are %d".formatted(flags)));
    }
  }

  /** The box type that the profile takes: dvcC up to profile 7, dvvC for profiles 8 to 10. */
  public String boxType() {
    return profile <= 7 ? "dvcC" : "dvvC";
  }

  /** The whole box, its size and type included. */
  public byte[] box() {
    return ByteBuffer.allocate(8 + RECORD_BYTES)
        .putInt(8 + RECORD_BYTES)
        .put(boxType().getBytes(StandardCharsets.US_ASCII))
        .put((byte) 1)
        .put((byte) 0)
        .put((byte) ((profile << 1) | (level >> 5)))
        .put((byte) (((level & 0x1F) << 3) | layers.flags))
        .put((byte) ((compatibilityId << 4) | (compression << 2)))
        .array();
  }

  /** The record of a box's body, checked against the type that its profile takes. */
  static DolbyVisionConfigurationBox read(String type, ByteBuffer body) {
    assertThat(body.remaining()).as("the %s body", type).isEqualTo(RECORD_BYTES);
    var profileAndLevel = Byte.toUnsignedInt(body.get(2));
    var levelAndFlags = Byte.toUnsignedInt(body.get(3));
    var compatibilityAndCompression = Byte.toUnsignedInt(body.get(4));
    var fields =
        DolbyVisionConfigurationBox.builder()
            .profile(profileAndLevel >> 1)
            .level(((profileAndLevel & 0x01) << 5) | (levelAndFlags >> 3))
            .compatibilityId(compatibilityAndCompression >> 4)
            .compression((compatibilityAndCompression >> 2) & 0x03)
            .layers(Layers.of(levelAndFlags & 0x07))
            .build();
    assertThat(type).as("the box type of %s", fields).isEqualTo(fields.boxType());
    return fields;
  }
}
