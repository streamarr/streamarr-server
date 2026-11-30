package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.ChromaticityCoordinates;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A synthetic HEVC Main 10 source that the worker image's FFmpeg encodes with libx265 at test time,
 * so no media bytes live in the repository: {@value #SOURCE_SECONDS} s of 128x72 at 24 fps with a
 * keyframe every {@value #KEYFRAME_SECONDS} s, BT.2020 primaries and the PQ or HLG transfer, and an
 * access unit delimiter in front of each picture. An SDR base, as profile 8.2 has, takes BT.709
 * primaries, matrix and transfer instead, and no base, as profile 5 has, no colour description.
 * With static HDR metadata, libx265 writes the mastering display and content light level messages
 * into each keyframe's sample.
 *
 * <p>A Dolby Vision source gets an RPU, a NAL unit of type 62, behind each picture's slice as the
 * sample's last NAL unit, and the configuration record in its MP4 sample entry. With
 * enhancement-layer units, each sample also holds NAL units of type 63 on both sides of its slice,
 * as a single-track profile 7 stream does. No unit holds real RPU or enhancement-layer data: an RPU
 * here opens with rpu_nal_prefix 25 and rpu_type 0, which no player or probe reads as an RPU
 * header, or with an {@link RpuHeader} that the probe reads in place of a record, and then numbers
 * its picture in two bytes, so each of the source's pictures has an RPU of its own. The units check
 * a copy's plumbing, not a picture. With decodable RPUs, every picture instead carries the same
 * {@link RpuHeader#decodableRpu()}, which FFmpeg's decoder reads into Dolby Vision metadata on each
 * frame.
 *
 * <p>With in-band parameter sets, libx265 writes the VPS, SPS and PPS in front of each keyframe as
 * well, and an hev1 sample entry keeps them in its samples.
 *
 * <p>With HDR10+ messages, a prefix SEI NAL unit in front of each picture's slice carries one
 * HDR10+ message: an ITU-T T.35 message of country 0xB5, provider 0x003C, provider-oriented code
 * 0x0001 and application 4, whose SMPTE ST 2094-40 fields describe one window. The values are
 * invented and describe no picture, but average_maxrgb numbers the picture, so each picture's
 * message differs from every other's.
 *
 * <p>With numbered keyframe messages, a prefix SEI message of the user data unregistered type sits
 * in front of each keyframe's slice and carries the keyframe's number, so a record that a muxer
 * built from the first sample of a job attempt would differ between attempts that start at
 * different keyframes.
 */
@Builder(builderMethodName = "hevcSourceBuilder")
public record SyntheticHdrSource(
    @NonNull String name,
    @NonNull CompatibleBase compatibleBase,
    boolean staticHdrMetadata,
    @NonNull Optional<DolbyVisionConfigurationBox> dolbyVisionRecord,
    @NonNull Optional<RpuHeader> rpuHeader,
    @NonNull String sampleEntry,
    boolean decodableRpus,
    boolean inBandParameterSets,
    boolean enhancementLayerUnits,
    boolean hdr10PlusMessages,
    boolean numberedKeyframeMessages) {

  public static final int SOURCE_SECONDS = 12;
  public static final int KEYFRAME_SECONDS = 2;
  public static final int FRAME_RATE = 24;

  /** The BT.2020 primaries and D65 white point of a 1,000 cd/m² mastering display. */
  public static final MasteringDisplayColorVolume MASTERING_DISPLAY =
      MasteringDisplayColorVolume.builder()
          .green(new ChromaticityCoordinates(8500, 39850))
          .blue(new ChromaticityCoordinates(6550, 2300))
          .red(new ChromaticityCoordinates(35400, 14600))
          .whitePoint(new ChromaticityCoordinates(15635, 16450))
          .maxLuminance(10_000_000)
          .minLuminance(50)
          .build();

  public static final ContentLightLevel CONTENT_LIGHT_LEVEL = new ContentLightLevel(1000, 400);

  private static final int FIRST_NON_PICTURE_TYPE = 32;
  // ITU-T H.265 table 7-1: the IRAP pictures, which start a keyframe's sample.
  private static final int FIRST_KEYFRAME_TYPE = 16;
  private static final int LAST_KEYFRAME_TYPE = 21;
  private static final int PREFIX_SEI_TYPE = 39;
  private static final int USER_DATA_UNREGISTERED = 5;
  private static final int USER_DATA_REGISTERED_ITU_T_T35 = 4;
  // ITU-T T.35 country code 0xB5, provider code 0x003C, provider-oriented code 0x0001 and
  // application identifier 4.
  private static final byte[] HDR10_PLUS_IDENTIFIER = HexFormat.of().parseHex("B5003C000104");
  // An arbitrary UUID without zero bytes, so no emulation prevention byte is needed.
  private static final byte[] KEYFRAME_NUMBER_UUID =
      HexFormat.of().parseHex("5354524541D4A3525246524D4E554D42");
  private static final int RPU_TYPE = 62;
  private static final int ACCESS_UNIT_DELIMITER = 35;
  private static final int RPU_NAL_PREFIX = 25;
  private static final int ENHANCEMENT_LAYER_TYPE = 63;

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class SyntheticHdrSourceBuilder {
    private Optional<DolbyVisionConfigurationBox> dolbyVisionRecord = Optional.empty();
    private Optional<RpuHeader> rpuHeader = Optional.empty();
    private String sampleEntry = "hvc1";
  }

  /**
   * An RPU header that the worker's probe reads without a configuration record (ETSI GS CCM 001
   * 5.1): rpu_type 2, then vdr_rpu_profile 0 with a full-range base for profile 5, or 1 without a
   * residual for profile 8. The header's fields name the profile; the bytes behind it describe no
   * picture.
   */
  public enum RpuHeader {
    PROFILE_5(0, true),
    PROFILE_8_1(1, false);

    private static final int COEFFICIENT_LOG2_DENOM = 23;
    private static final int BASE_LAYER_BIT_DEPTH = 10;

    private final int vdrRpuProfile;
    private final boolean baseLayerFullRange;

    RpuHeader(int vdrRpuProfile, boolean baseLayerFullRange) {
      this.vdrRpuProfile = vdrRpuProfile;
      this.baseLayerFullRange = baseLayerFullRange;
    }

    private byte[] fields() {
      var header = new SyntheticBitstreams.BitWriter();
      writeTo(header);
      return header.bytes();
    }

    /**
     * A whole RPU behind its rpu_nal_prefix that FFmpeg's decoder parses into Dolby Vision metadata
     * on the frame (ETSI GS CCM 001 5.1 and 5.2): this header, one mapping of each component that
     * keeps the base layer's values, no display management data, the CRC and the terminator 0x80.
     * It describes no picture.
     */
    public byte[] decodableRpu() {
      var rpu = new SyntheticBitstreams.BitWriter();
      writeTo(rpu);
      rpu.write(0, 1); // vdr_dm_metadata_present_flag
      rpu.write(0, 1); // use_prev_vdr_rpu_flag
      rpu.writeUnsignedExpGolomb(0); // vdr_rpu_id
      rpu.writeUnsignedExpGolomb(0); // mapping_color_space
      rpu.writeUnsignedExpGolomb(0); // mapping_chroma_format_idc
      for (var component = 0; component < 3; component++) {
        rpu.writeUnsignedExpGolomb(0); // num_pivots_minus2: two pivots, one piece
        rpu.write(0, BASE_LAYER_BIT_DEPTH);
        rpu.write((1 << BASE_LAYER_BIT_DEPTH) - 1, BASE_LAYER_BIT_DEPTH);
      }

      rpu.writeUnsignedExpGolomb(0); // num_x_partitions_minus1
      rpu.writeUnsignedExpGolomb(0); // num_y_partitions_minus1
      for (var component = 0; component < 3; component++) {
        rpu.writeUnsignedExpGolomb(0); // mapping_idc: polynomial
        rpu.writeUnsignedExpGolomb(0); // poly_order_minus1: first order
        rpu.write(0, 1); // linear_interp_flag
        writeCoefficient(rpu, 0);
        writeCoefficient(rpu, 1);
      }

      var payload = rpu.bytes();
      return ByteBuffer.allocate(payload.length + 5)
          .put(payload)
          .putInt(SyntheticBitstreams.crc32Mpeg2(payload))
          .put((byte) 0x80)
          .array();
    }

    // A fixed-point coefficient: its integer part as se(v), then its fraction in the denominator's
    // bits.
    private static void writeCoefficient(SyntheticBitstreams.BitWriter rpu, int integer) {
      rpu.writeSignedExpGolomb(integer);
      rpu.write(0, COEFFICIENT_LOG2_DENOM);
    }

    private void writeTo(SyntheticBitstreams.BitWriter header) {
      header.write(2, 6); // rpu_type
      header.write(18, 11); // rpu_format, which carries the bit depths
      header.write(vdrRpuProfile, 4);
      header.write(0, 4); // vdr_rpu_level
      header.write(1, 1); // vdr_seq_info_present_flag
      header.write(0, 1); // chroma_resampling_explicit_filter_flag
      header.write(0, 2); // coefficient_data_type: fixed point
      header.writeUnsignedExpGolomb(COEFFICIENT_LOG2_DENOM);
      header.write(1, 2); // vdr_rpu_normalized_idc
      header.write(baseLayerFullRange ? 1 : 0, 1);
      header.writeUnsignedExpGolomb(BASE_LAYER_BIT_DEPTH - 8); // bl_bit_depth_minus8
      header.writeUnsignedExpGolomb(2); // el_bit_depth_minus8
      header.writeUnsignedExpGolomb(4); // vdr_bit_depth_minus8
      header.write(0, 4); // spatial_resampling_filter_flag and reserved_zero_3bits
      header.write(0, 1); // el_spatial_resampling_filter_flag
      header.write(1, 1); // disable_residual_flag
    }
  }

  /** Writes the source under the worker's source root, where the worker reads it. */
  public Path writtenBy(WorkerContainerFixture worker, Path sourceRoot) throws Exception {
    var elementary = worker.generateMedia(sourceRoot.resolve(name + ".hevc"), encodeArguments());
    if (addsUnits()) {
      elementary =
          Files.write(elementaryStream(sourceRoot), withAddedUnits(Files.readAllBytes(elementary)));
    }

    var muxing =
        new ArrayList<>(
            List.of(
                "-f",
                "hevc",
                "-framerate",
                String.valueOf(FRAME_RATE),
                "-i",
                worker.containerPath(elementary),
                "-c",
                "copy"));
    muxing.addAll(List.of("-tag:v", sampleEntry, "-f", "mp4"));
    var muxed = worker.generateMedia(sourceRoot.resolve(name + "-muxed.mp4"), muxing);
    if (dolbyVisionRecord.isEmpty()) {
      return muxed;
    }

    return Files.write(
        sourceRoot.resolve(name + ".mp4"),
        SyntheticBitstreams.withSampleEntryChild(
            Files.readAllBytes(muxed), sampleEntry, dolbyVisionRecord.get().box()));
  }

  /**
   * The NAL units of each access unit that the written source muxed, as upper-case hex, in decode
   * order: what a copy that rewrites no sample delivers as each sample.
   */
  public List<List<String>> accessUnitsHex(Path sourceRoot) throws IOException {
    return SyntheticBitstreams.accessUnitsOf(
        writtenAnnexB(sourceRoot),
        unit -> ((Byte.toUnsignedInt(unit[0]) >> 1) & 0x3F) == ACCESS_UNIT_DELIMITER);
  }

  /**
   * The VPS, SPS and PPS that libx265 wrote into the written source's stream, as upper-case hex:
   * the parameter sets that a sample entry built from this source must hold.
   */
  public List<String> parameterSetsHex(Path sourceRoot) throws IOException {
    return SyntheticBitstreams.hevcParameterSetsOf(writtenAnnexB(sourceRoot));
  }

  private byte[] writtenAnnexB(Path sourceRoot) throws IOException {
    return Files.readAllBytes(
        addsUnits() ? elementaryStream(sourceRoot) : sourceRoot.resolve(name + ".hevc"));
  }

  /** The RPU NAL unit behind the picture in decode order, as upper-case hex. */
  public String rpuHexOf(int picture) {
    return HexFormat.of().withUpperCase().formatHex(rpuOf(picture));
  }

  private boolean addsUnits() {
    return carriesRpus() || hdr10PlusMessages || numberedKeyframeMessages;
  }

  private Path elementaryStream(Path sourceRoot) {
    return sourceRoot.resolve(name + "-with-added-units.hevc");
  }

  private List<String> encodeArguments() {
    var parameters =
        new StringBuilder(
                "keyint=%d:min-keyint=%d".formatted(keyframeInterval(), keyframeInterval()))
            .append(":scenecut=0:bframes=0:aud=1:log-level=error")
            .append(colorimetry());
    if (inBandParameterSets) {
      parameters.append(":repeat-headers=1");
    }

    if (staticHdrMetadata) {
      parameters
          .append(":master-display=")
          .append(x265MasteringDisplay())
          .append(
              ":max-cll=%d,%d"
                  .formatted(
                      CONTENT_LIGHT_LEVEL.maxContentLightLevel(),
                      CONTENT_LIGHT_LEVEL.maxFrameAverageLightLevel()));
    }

    return List.of(
        "-f",
        "lavfi",
        "-i",
        "testsrc2=size=128x72:rate=%d:duration=%d".formatted(FRAME_RATE, SOURCE_SECONDS),
        "-c:v",
        "libx265",
        "-preset",
        "ultrafast",
        "-pix_fmt",
        "yuv420p10le",
        "-x265-params",
        parameters.toString(),
        "-f",
        "hevc");
  }

  private static int keyframeInterval() {
    return FRAME_RATE * KEYFRAME_SECONDS;
  }

  private String colorimetry() {
    return switch (compatibleBase) {
      case PQ -> ":colorprim=bt2020:colormatrix=bt2020nc:transfer=smpte2084";
      case HLG -> ":colorprim=bt2020:colormatrix=bt2020nc:transfer=arib-std-b67";
      case SDR -> ":colorprim=bt709:colormatrix=bt709:transfer=bt709";
      // A profile 5 stream has no compatible base, so its colour description names none.
      case NONE -> "";
      case UNSPECIFIED ->
          throw new IllegalArgumentException("A synthetic source has a PQ, HLG, SDR or no base");
    };
  }

  // x265 takes the primaries as green, blue and red, then the white point and the luminances.
  private static String x265MasteringDisplay() {
    var display = MASTERING_DISPLAY;
    return "G(%d,%d)B(%d,%d)R(%d,%d)WP(%d,%d)L(%d,%d)"
        .formatted(
            display.green().x(),
            display.green().y(),
            display.blue().x(),
            display.blue().y(),
            display.red().x(),
            display.red().y(),
            display.whitePoint().x(),
            display.whitePoint().y(),
            display.maxLuminance(),
            display.minLuminance());
  }

  private byte[] withAddedUnits(byte[] annexB) {
    var written = new ByteArrayOutputStream();
    var picture = 0;
    var keyframe = 0;
    for (var unit : SyntheticBitstreams.nalUnitsOf(annexB)) {
      var type = (Byte.toUnsignedInt(unit[0]) >> 1) & 0x3F;
      if (type >= FIRST_NON_PICTURE_TYPE) {
        SyntheticBitstreams.writeAnnexB(written, unit);
        continue;
      }

      if (numberedKeyframeMessages && isKeyframe(type)) {
        SyntheticBitstreams.writeAnnexB(written, keyframeNumberMessage(keyframe));
      }

      writePicture(written, unit, picture);
      picture++;
      if (isKeyframe(type)) {
        keyframe++;
      }
    }

    return written.toByteArray();
  }

  private static boolean isKeyframe(int type) {
    return type >= FIRST_KEYFRAME_TYPE && type <= LAST_KEYFRAME_TYPE;
  }

  // One user data unregistered message (ITU-T H.265 D.2.7) of the UUID and the keyframe's number
  // from 1, then the RBSP stop bit.
  private static byte[] keyframeNumberMessage(int keyframe) {
    return ByteBuffer.allocate(2 + 2 + KEYFRAME_NUMBER_UUID.length + 2)
        .put((byte) (PREFIX_SEI_TYPE << 1))
        .put((byte) 0x01)
        .put((byte) USER_DATA_UNREGISTERED)
        .put((byte) (KEYFRAME_NUMBER_UUID.length + 1))
        .put(KEYFRAME_NUMBER_UUID)
        .put((byte) (keyframe + 1))
        .put((byte) 0x80)
        .array();
  }

  private void writePicture(ByteArrayOutputStream written, byte[] slice, int picture) {
    if (hdr10PlusMessages) {
      SyntheticBitstreams.writeAnnexB(written, hdr10PlusMessage(picture));
    }

    if (!carriesRpus()) {
      SyntheticBitstreams.writeAnnexB(written, slice);
      return;
    }

    if (enhancementLayerUnits) {
      SyntheticBitstreams.writeAnnexB(written, unitOf(ENHANCEMENT_LAYER_TYPE, picture));
    }

    SyntheticBitstreams.writeAnnexB(written, slice);
    if (enhancementLayerUnits) {
      SyntheticBitstreams.writeAnnexB(written, unitOf(ENHANCEMENT_LAYER_TYPE, picture));
      SyntheticBitstreams.writeAnnexB(written, unitOf(ENHANCEMENT_LAYER_TYPE, picture));
    }

    SyntheticBitstreams.writeAnnexB(written, rpuOf(picture));
  }

  // A base layer track's record names no RPU, and its samples hold none.
  private boolean carriesRpus() {
    return dolbyVisionRecord.map(box -> box.layers().rpuPresent()).orElse(rpuHeader.isPresent());
  }

  // One user data registered message (ITU-T H.265 D.2.6) of the HDR10+ identifier and SMPTE ST
  // 2094-40 application version 1 with one window, then the RBSP stop bit. average_maxrgb counts
  // 0.00001 units from 0 to 100,000, and the picture's number added to 10,000 stays inside them.
  private static byte[] hdr10PlusMessage(int picture) {
    var fields = new SyntheticBitstreams.BitWriter();
    fields.write(1, 8); // application_version
    fields.write(1, 2); // num_windows
    fields.write(400, 27); // targeted_system_display_maximum_luminance
    fields.write(0, 1); // targeted_system_display_actual_peak_luminance_flag
    for (var component = 0; component < 3; component++) {
      fields.write(50_000, 17); // maxscl
    }

    fields.write(10_000L + picture, 17); // average_maxrgb
    fields.write(1, 4); // num_distribution_maxrgb_percentiles
    fields.write(50, 7); // distribution_maxrgb_percentage
    fields.write(20_000, 17); // distribution_maxrgb_percentile
    fields.write(1, 10); // fraction_bright_pixels
    fields.write(0, 1); // mastering_display_actual_peak_luminance_flag
    fields.write(0, 1); // tone_mapping_flag
    fields.write(0, 1); // color_saturation_mapping_flag
    var payload = new ByteArrayOutputStream();
    payload.writeBytes(HDR10_PLUS_IDENTIFIER);
    payload.writeBytes(fields.bytes());
    var rbsp = new ByteArrayOutputStream();
    rbsp.write(USER_DATA_REGISTERED_ITU_T_T35);
    rbsp.write(payload.size());
    rbsp.writeBytes(payload.toByteArray());
    rbsp.write(0x80);
    var unit = new ByteArrayOutputStream();
    unit.write(PREFIX_SEI_TYPE << 1);
    unit.write(0x01);
    unit.writeBytes(SyntheticBitstreams.withEmulationPrevention(rbsp.toByteArray()));
    return unit.toByteArray();
  }

  private static byte[] unitOf(int type, int picture) {
    return new byte[] {(byte) (type << 1), 0x01, 0x02, (byte) picture, 0x7F};
  }

  // An RPU whose payload ends with its picture's number in two bytes, before emulation prevention,
  // and then 0x7F. Without a header to parse, 0x00 follows the rpu_nal_prefix and names rpu_type 0.
  private byte[] rpuOf(int picture) {
    if (decodableRpus) {
      return decodableRpuUnit();
    }

    var payload = new ByteArrayOutputStream();
    payload.write(RPU_NAL_PREFIX);
    payload.writeBytes(rpuHeader.map(RpuHeader::fields).orElse(new byte[] {0x00}));
    payload.write(picture >> 8);
    payload.write(picture);
    var unit = new ByteArrayOutputStream();
    unit.write(RPU_TYPE << 1);
    unit.write(0x01);
    unit.writeBytes(SyntheticBitstreams.withEmulationPrevention(payload.toByteArray()));
    unit.write(0x7F);
    return unit.toByteArray();
  }

  private byte[] decodableRpuUnit() {
    var header =
        rpuHeader.orElseThrow(
            () -> new IllegalStateException("A decodable RPU needs the header that it opens with"));
    var payload = new ByteArrayOutputStream();
    payload.write(RPU_NAL_PREFIX);
    payload.writeBytes(header.decodableRpu());
    var unit = new ByteArrayOutputStream();
    unit.write(RPU_TYPE << 1);
    unit.write(0x01);
    unit.writeBytes(SyntheticBitstreams.withEmulationPrevention(payload.toByteArray()));
    return unit.toByteArray();
  }
}
