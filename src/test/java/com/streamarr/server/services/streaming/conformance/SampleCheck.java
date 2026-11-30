package com.streamarr.server.services.streaming.conformance;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * A headless check that reads the samples of a copy that real FFmpeg delivers from a constructed
 * source, which the test generates when it runs. Each check runs in its repository's smoke tests.
 */
@Getter
@RequiredArgsConstructor
enum SampleCheck {
  SERVER_DOLBY_VISION_KEPT(
      "server-dolby-vision-kept",
      "Server copy that keeps Dolby Vision",
      "streamarr/streamarr-server",
      "src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java",
      "shouldAnnounceTheNormalizedRecordAndSampleEntryThatTheCopyDeliversWhenTheClientDeclares",
      "Profile 8.1 and 8.4 sources from libx265 with a synthetic RPU behind each picture, whose"
          + " records name compatibility 6 or 4 and compression 3. Each picture keeps one RPU as"
          + " its sample's last NAL unit, and the initialization segment holds the normalized"
          + " record that SUPPLEMENTAL-CODECS names."),
  SERVER_DOLBY_VISION_STRIPPED(
      "server-dolby-vision-stripped",
      "Server copy that strips Dolby Vision",
      "streamarr/streamarr-server",
      "src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java",
      "shouldDeliverNoRpuEnhancementLayerUnitOrRecordWhenTheClientDeclaresOnlyTheBase",
      "A profile 8.1 source from libx265 with a synthetic RPU and NAL units of type 63 on both"
          + " sides of each slice. No sample holds a NAL unit of type 62 or 63, and no"
          + " initialization segment holds a record, from the start and after a seek."),
  SERVER_HDR10_PLUS_STRIPPED(
      "server-hdr10-plus-stripped",
      "Server copy that keeps Dolby Vision and strips HDR10+",
      "streamarr/streamarr-server",
      "src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java",
      "shouldDeliverNoHdr10PlusMessageAndEachRpuWhenTheClientDeclaresTheDolbyVisionButNotHdr10Plus",
      "A profile 8.1 source from libx265 with a synthetic RPU and a constructed HDR10+ message for"
          + " each picture. No sample holds an HDR10+ message, and each picture keeps one RPU as"
          + " its sample's last NAL unit."),
  SERVER_BOTH_STRIPPED(
      "server-both-stripped",
      "Server copy that strips Dolby Vision and HDR10+",
      "streamarr/streamarr-server",
      "src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java",
      "shouldDeliverNoHdr10PlusMessageOrDolbyVisionWhenTheClientDeclaresOnlyPq",
      "The profile 8.1 source with a constructed HDR10+ message for each picture and NAL units of"
          + " type 63 on both sides of each slice, for a client that declares PQ but neither HDR10+"
          + " nor a Dolby Vision profile. No sample holds an HDR10+ message or a NAL unit of type 62"
          + " or 63, and the initialization segment holds no record."),
  SERVER_HDR10_PLUS_KEPT(
      "server-hdr10-plus-kept",
      "Server copy that strips Dolby Vision and keeps HDR10+",
      "streamarr/streamarr-server",
      "src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java",
      "shouldDeliverEachHdr10PlusMessageWithoutDolbyVisionWhenTheClientDeclaresPqAndHdr10Plus",
      "The same source with NAL units of type 63 on both sides of each slice, for a client that"
          + " declares PQ and HDR10+. Each picture keeps its one HDR10+ message, no sample holds a"
          + " NAL unit of type 62 or 63, and the initialization segment holds no record. None of"
          + " the six columns declares HDR10+, so no cell cites this check; it shows the rule"
          + " that keeps HDR10+ for a client that declares it."),
  WORKER_PROFILE_7_CONVERTED(
      "worker-profile-7-converted",
      "Worker copy that converts profile 7",
      "streamarr/streamarr-transcode-worker",
      "src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java",
      "shouldDeliverEachRpuConvertedToProfile81LastAndTheProfile81RecordWhenTheCopyConvertsProfile7",
      "A libx265 source with a synthetic FEL RPU, several NAL units of type 63 in each picture's"
          + " sample and a profile 7 record. Each picture keeps exactly one RPU, which parses as"
          + " profile 8.1, as its sample's last NAL unit, no sample holds a NAL unit of type 63,"
          + " and ffprobe counts one Dolby Vision frame for each picture."),
  WORKER_PROFILE_7_STRIPPED(
      "worker-profile-7-stripped",
      "Worker copy that strips Dolby Vision from profile 7",
      "streamarr/streamarr-transcode-worker",
      "src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java",
      "shouldDeliverNoNalUnitOf62Or63AndNoRecordWhenTheCopyStripsDolbyVision",
      "The same profile 7 source. No sample holds a NAL unit of type 62 or 63, and the"
          + " initialization segment holds no record, from the start and after a seek."),
  WORKER_SAMPLES_PASSED_THROUGH(
      "worker-samples-passed-through",
      "Worker copy that rewrites no sample",
      "streamarr/streamarr-transcode-worker",
      "src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java",
      "shouldDeliverTheRpusEnhancementLayerUnitsAndRecordWhenTheCopyListsNoRewrite",
      "The same profile 7 source, copied without a rewrite. Each picture keeps its one RPU and"
          + " its NAL units of type 63, and the source's record stays. A copy of profile 8.2 lists"
          + " no rewrite either, so this check covers the path that its samples take; no check"
          + " reads a constructed profile 8.2 source."),
  WORKER_PROFILE_5_ENTRY(
      "worker-profile-5-entry",
      "Worker copy under dvh1",
      "streamarr/streamarr-transcode-worker",
      "src/test/java/com/streamarr/transcode/engine/HdrCopySmokeTest.java",
      "shouldDeliverADvh1SampleEntryWithTheProfile5RecordWhenTheCopyPlansADvh1Output",
      "A libx265 source under hev1 or dvh1 with a constructed profile 5 record. The"
          + " initialization segment holds a dvh1 sample entry with its parameter sets and the"
          + " profile 5 record that CODECS names. The check reads no sample."),
  WORKER_AV1_DOLBY_VISION_KEPT(
      "worker-av1-dolby-vision-kept",
      "Worker copy that keeps AV1 Dolby Vision",
      "streamarr/streamarr-transcode-worker",
      "src/test/java/com/streamarr/transcode/engine/HdrCopySmokeTest.java",
      "shouldKeepEachTemporalUnitsRpuInFrontOfItsFrameWhenTheCopyPlansAProfile10Output",
      "SVT-AV1 PQ and HLG sources whose every temporal unit carries a numbered RPU in an ITU-T"
          + " T.35 metadata OBU. Each temporal unit keeps its own RPU in front of its frame.");

  /** The anchor of the check's entry in the matrix document. */
  private final String anchor;

  /** The check's short name, which a cell shows. */
  private final String title;

  private final String repository;

  private final String path;

  private final String method;

  /** What the check's source holds and what it asserts about the samples. */
  private final String description;
}
