package com.streamarr.server.fixtures;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * An 8-bit H.264 source with an SDR base, as Dolby Vision profile 9 has, encoded at test time. Each
 * picture's last NAL unit is a type 28 RPU numbering its picture, with rpu_type 0, which no player
 * or probe reads as an RPU header.
 */
@Builder(builderMethodName = "avcSourceBuilder")
public record SyntheticAvcSource(
    @NonNull String name, @NonNull DolbyVisionConfigurationBox dolbyVisionRecord) {

  // ITU-T H.264 table 7-1: the slices of a picture, and the unspecified type that Dolby Vision
  // gives an RPU.
  private static final int NON_IDR_SLICE = 1;
  private static final int IDR_SLICE = 5;
  private static final int RPU_TYPE = 28;
  private static final int ACCESS_UNIT_DELIMITER = 9;
  private static final int RPU_NAL_PREFIX = 25;

  /** Writes the source under the worker's source root, where the worker reads it. */
  public Path writtenBy(WorkerContainerFixture worker, Path sourceRoot) throws Exception {
    var keyframeInterval = SyntheticHdrSource.FRAME_RATE * SyntheticHdrSource.KEYFRAME_SECONDS;
    var elementary =
        worker.generateMedia(
            sourceRoot.resolve(name + ".h264"),
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=128x72:rate=%d:duration=%d"
                    .formatted(SyntheticHdrSource.FRAME_RATE, SyntheticHdrSource.SOURCE_SECONDS),
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p",
                "-x264-params",
                // The ultrafast preset turns off the 8x8 transform, a High profile tool, and
                // libx264 then writes Constrained Baseline; profile 9 takes a High base.
                "keyint=%d:min-keyint=%d:scenecut=0:bframes=0:aud=1:colorprim=bt709:transfer=bt709"
                        .formatted(keyframeInterval, keyframeInterval)
                    + ":colormatrix=bt709:8x8dct=1",
                "-f",
                "h264"));
    var withRpus =
        Files.write(elementaryStream(sourceRoot), withRpus(Files.readAllBytes(elementary)));
    var muxed =
        worker.generateMedia(
            sourceRoot.resolve(name + "-muxed.mp4"),
            List.of(
                "-f",
                "h264",
                "-framerate",
                String.valueOf(SyntheticHdrSource.FRAME_RATE),
                "-i",
                worker.containerPath(withRpus),
                "-c",
                "copy",
                "-tag:v",
                "avc1",
                "-f",
                "mp4"));
    return Files.write(
        sourceRoot.resolve(name + ".mp4"),
        SyntheticBitstreams.withSampleEntryChild(
            Files.readAllBytes(muxed), "avc1", dolbyVisionRecord.box()));
  }

  /**
   * The NAL units of each access unit that the written source muxed, as upper-case hex, in decode
   * order: what a copy that rewrites no sample delivers as each sample.
   */
  public List<List<String>> accessUnitsHex(Path sourceRoot) throws IOException {
    return SyntheticBitstreams.accessUnitsOf(
        Files.readAllBytes(elementaryStream(sourceRoot)),
        unit -> (unit[0] & 0x1F) == ACCESS_UNIT_DELIMITER);
  }

  /** The RPU NAL unit behind the picture in decode order, as upper-case hex. */
  public static String rpuHexOf(int picture) {
    return HexFormat.of().withUpperCase().formatHex(rpuOf(picture));
  }

  private Path elementaryStream(Path sourceRoot) {
    return sourceRoot.resolve(name + "-with-rpus.h264");
  }

  private static byte[] withRpus(byte[] annexB) {
    var written = new ByteArrayOutputStream();
    var picture = 0;
    for (var unit : SyntheticBitstreams.nalUnitsOf(annexB)) {
      SyntheticBitstreams.writeAnnexB(written, unit);
      var type = unit[0] & 0x1F;
      if (type == NON_IDR_SLICE || type == IDR_SLICE) {
        SyntheticBitstreams.writeAnnexB(written, rpuOf(picture));
        picture++;
      }
    }

    return written.toByteArray();
  }

  private static byte[] rpuOf(int picture) {
    return new byte[] {RPU_TYPE, RPU_NAL_PREFIX, (byte) (picture >> 8), (byte) picture, 0x7F};
  }
}
