package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.CompatibleBase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * A synthetic 10-bit AV1 source that the worker image's FFmpeg encodes with SVT-AV1 at test time,
 * so no media bytes live in the repository: {@value SyntheticHdrSource#SOURCE_SECONDS} s of 128x72
 * at 24 fps with BT.2020 primaries and the PQ or HLG transfer, or no colour description for profile
 * 10.0, which has no compatible base, and a keyframe every second. In front of each temporal unit's
 * first frame sits an RPU: a metadata OBU of type ITU-T T.35 with Dolby's registration, whose
 * payload numbers its temporal unit instead of holding RPU data, or with decodable RPUs, the same
 * {@link #decodableRpuPayload()} in each temporal unit. The record goes into the av01 sample entry.
 */
@Builder(builderMethodName = "av1SourceBuilder")
public record SyntheticAv1Source(
    @NonNull String name,
    @NonNull CompatibleBase compatibleBase,
    @NonNull DolbyVisionConfigurationBox dolbyVisionRecord,
    boolean decodableRpus) {

  // AV1 6.2.2 and 6.7.1: the OBU types and the metadata type of ITU-T T.35.
  private static final int OBU_TEMPORAL_DELIMITER = 2;
  private static final int OBU_METADATA = 5;
  private static final int OBU_FRAME = 6;
  private static final int OBU_FRAME_HEADER = 3;
  private static final int METADATA_TYPE_ITUT_T35 = 4;
  // Dolby's T.35 registration: country code 0xB5, provider code 0x003B and provider-oriented code
  // 0x00000800.
  public static final String DOLBY_VISION_T35 = "B5003B00000800";
  private static final int IVF_FRAME_HEADER_BYTES = 12;
  // The EMDF container that carries an RPU in AV1 (ETSI GS CCM 001 annex), as FFmpeg reads it:
  // emdf_version 0, key_id 6, emdf_payload_id 31 and its extension 225, then five flags of which
  // only discard_unknown_payload is set; and the protection fields that close it.
  private static final long EMDF_HEADER = 0x01BE6841L;
  private static final int EMDF_HEADER_BITS = 27;
  private static final int EMDF_PROTECTION = 0x400;
  private static final int EMDF_PROTECTION_BITS = 17;

  /** Writes the source under the worker's source root, where the worker reads it. */
  public Path writtenBy(WorkerContainerFixture worker, Path sourceRoot) throws Exception {
    var ivf =
        worker.generateMedia(
            sourceRoot.resolve(name + ".ivf"),
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=128x72:rate=%d:duration=%d"
                    .formatted(SyntheticHdrSource.FRAME_RATE, SyntheticHdrSource.SOURCE_SECONDS),
                "-c:v",
                "libsvtav1",
                "-preset",
                "8",
                "-pix_fmt",
                "yuv420p10le",
                "-svtav1-params",
                "keyint=%d:scd=0%s".formatted(SyntheticHdrSource.FRAME_RATE, colorimetry()),
                "-f",
                "ivf"));
    var withRpus =
        Files.write(sourceRoot.resolve(name + "-rpus.ivf"), withRpuObus(Files.readAllBytes(ivf)));
    var muxed =
        worker.generateMedia(
            sourceRoot.resolve(name + "-muxed.mp4"),
            List.of("-i", worker.containerPath(withRpus), "-c", "copy", "-f", "mp4"));
    return Files.write(
        sourceRoot.resolve(name + ".mp4"),
        SyntheticBitstreams.withSampleEntryChild(
            Files.readAllBytes(muxed), "av01", dolbyVisionRecord.box()));
  }

  /** The payload of the metadata OBU that numbers the temporal unit, as upper-case hex. */
  public static String rpuPayloadOf(int temporalUnit) {
    return "%02X%s%04X80".formatted(METADATA_TYPE_ITUT_T35, DOLBY_VISION_T35, temporalUnit);
  }

  // ITU-T H.273: BT.2020 primaries and matrix 9, and transfer characteristics 16 for PQ and 18
  // for HLG. Profile 10.0 has no compatible base, so its colour description names none.
  private String colorimetry() {
    return switch (compatibleBase) {
      case PQ -> ":color-primaries=9:matrix-coefficients=9:transfer-characteristics=16";
      case HLG -> ":color-primaries=9:matrix-coefficients=9:transfer-characteristics=18";
      case NONE -> "";
      case SDR, UNSPECIFIED ->
          throw new IllegalArgumentException("A synthetic AV1 source is PQ, HLG or without a base");
    };
  }

  /**
   * The OBUs (AV1 5.3) of each temporal unit of the written source, its RPU metadata OBU included,
   * less its temporal delimiter, which an ISOBMFF sample never holds (AV1 Codec ISO Media File
   * Format Binding 2.4): what a copy that rewrites no temporal unit delivers as each sample.
   */
  public List<List<Fmp4Fixture.Obu>> temporalUnitObus(Path sourceRoot) throws IOException {
    return ivfFrames(Files.readAllBytes(sourceRoot.resolve(name + "-rpus.ivf"))).stream()
        .map(
            frame ->
                Fmp4Fixture.obusOf(frame.temporalUnit()).stream()
                    .filter(obu -> obu.type() != OBU_TEMPORAL_DELIMITER)
                    .toList())
        .toList();
  }

  // One IVF frame: its timestamp and its temporal unit.
  private record IvfFrame(long timestamp, byte[] temporalUnit) {}

  // IVF: a file header whose length sits at byte 6, then each frame's 4-byte little-endian size,
  // 8-byte timestamp and temporal unit.
  private static List<IvfFrame> ivfFrames(byte[] ivf) {
    var reading = ByteBuffer.wrap(ivf).order(ByteOrder.LITTLE_ENDIAN);
    reading.position(ivfHeaderLength(ivf));
    var frames = new ArrayList<IvfFrame>();
    while (reading.remaining() >= IVF_FRAME_HEADER_BYTES) {
      var temporalUnit = new byte[reading.getInt()];
      var timestamp = reading.getLong();
      reading.get(temporalUnit);
      frames.add(new IvfFrame(timestamp, temporalUnit));
    }

    return frames;
  }

  private static int ivfHeaderLength(byte[] ivf) {
    return Short.toUnsignedInt(ByteBuffer.wrap(ivf).order(ByteOrder.LITTLE_ENDIAN).getShort(6));
  }

  private byte[] withRpuObus(byte[] ivf) {
    var rebuilt = new ByteArrayOutputStream();
    rebuilt.write(ivf, 0, ivfHeaderLength(ivf));
    var frames = ivfFrames(ivf);
    for (var number = 0; number < frames.size(); number++) {
      var temporalUnit = frames.get(number).temporalUnit();
      var frameStart = firstFrameStart(temporalUnit);
      var withRpu = new ByteArrayOutputStream();
      withRpu.write(temporalUnit, 0, frameStart);
      withRpu.writeBytes(rpuObu(decodableRpus ? decodableRpuPayload() : rpuPayloadOf(number)));
      withRpu.writeBytes(Arrays.copyOfRange(temporalUnit, frameStart, temporalUnit.length));
      rebuilt.writeBytes(
          ByteBuffer.allocate(IVF_FRAME_HEADER_BYTES)
              .order(ByteOrder.LITTLE_ENDIAN)
              .putInt(withRpu.size())
              .putLong(frames.get(number).timestamp())
              .array());
      rebuilt.writeBytes(withRpu.toByteArray());
    }

    return rebuilt.toByteArray();
  }

  /**
   * The payload of the metadata OBU that carries {@link
   * SyntheticHdrSource.RpuHeader#decodableRpu()} in its EMDF container, which FFmpeg's decoder
   * reads into Dolby Vision metadata on the frame, as upper-case hex.
   */
  public static String decodableRpuPayload() {
    var rpu = SyntheticHdrSource.RpuHeader.PROFILE_8_1.decodableRpu();
    var emdf = new SyntheticBitstreams.BitWriter();
    emdf.write(EMDF_HEADER, EMDF_HEADER_BITS);
    emdf.write(rpu.length, 8); // emdf_payload_size as variable_bits(8), which this size fits
    emdf.write(0, 1);
    for (var octet : rpu) {
      emdf.write(octet & 0xFF, 8);
    }

    emdf.write(EMDF_PROTECTION, EMDF_PROTECTION_BITS);
    return "%02X%s%s80"
        .formatted(
            METADATA_TYPE_ITUT_T35,
            DOLBY_VISION_T35,
            HexFormat.of().withUpperCase().formatHex(emdf.bytes()));
  }

  private static byte[] rpuObu(String payloadHex) {
    var payload = HexFormat.of().parseHex(payloadHex);
    var obu = new ByteArrayOutputStream();
    obu.write(OBU_METADATA << 3 | 0x02);
    obu.write(payload.length);
    obu.writeBytes(payload);
    return obu.toByteArray();
  }

  // The offset of the first frame or frame header OBU (AV1 5.3), each with its size field.
  private static int firstFrameStart(byte[] temporalUnit) {
    var reading = ByteBuffer.wrap(temporalUnit);
    while (reading.hasRemaining()) {
      var start = reading.position();
      var header = Byte.toUnsignedInt(reading.get());
      var type = (header >> 3) & 0x0F;
      if (type == OBU_FRAME || type == OBU_FRAME_HEADER) {
        return start;
      }

      if ((header & 0x04) != 0) {
        reading.get();
      }

      var size = SyntheticBitstreams.leb128(reading);
      reading.position(reading.position() + size);
    }

    throw new IllegalStateException("The temporal unit holds no frame");
  }
}
