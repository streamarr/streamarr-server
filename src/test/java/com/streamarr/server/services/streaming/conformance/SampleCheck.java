package com.streamarr.server.services.streaming.conformance;

import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * A headless check that reads the output of a copy that real FFmpeg delivers from a constructed
 * source, which the test generates when it runs. Each check runs in its repository's smoke tests.
 *
 * @param anchor the anchor of the check's entry in the matrix document
 * @param title the check's short name, which a cell shows
 * @param description what the check's source holds and what it asserts about the output
 * @param readsSamples whether the check reads the delivered samples, not only the initialization
 *     segment
 */
@Builder
record SampleCheck(
    @NonNull String anchor,
    @NonNull String title,
    @NonNull String repository,
    @NonNull String path,
    @NonNull String method,
    @NonNull String description,
    boolean readsSamples) {

  static final SampleCheck SERVER_DOLBY_VISION_KEPT =
      SampleCheck.builder()
          .anchor("server-dolby-vision-kept")
          .title("Server copy that keeps Dolby Vision")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method(
              "shouldAnnounceTheNormalizedRecordAndSampleEntryThatTheCopyDeliversWhenTheClientDeclares")
          .description(
              "Profile 8.1 and 8.4 sources from libx265 with a synthetic RPU behind each picture, whose"
                  + " records name compatibility 6 or 4 and compression 3. Each picture keeps one RPU as"
                  + " its sample's last NAL unit, numbered as the source picture that it describes, and the"
                  + " initialization segment holds the normalized record that SUPPLEMENTAL-CODECS names.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_DOLBY_VISION_STRIPPED =
      SampleCheck.builder()
          .anchor("server-dolby-vision-stripped")
          .title("Server copy that strips Dolby Vision")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverNoRpuEnhancementLayerUnitOrRecordWhenTheClientDeclaresOnlyTheBase")
          .description(
              "A profile 8.1 source from libx265 with a synthetic RPU and NAL units of type 63 on both"
                  + " sides of each slice. No sample holds a NAL unit of type 62 or 63, and no"
                  + " initialization segment holds a record, from the start and after a seek.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_HDR10_PLUS_STRIPPED =
      SampleCheck.builder()
          .anchor("server-hdr10-plus-stripped")
          .title("Server copy that keeps Dolby Vision and strips HDR10+")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverNoHdr10PlusMessageAndEachRpuWhenTheClientDeclaresTheDolbyVisionButNotHdr10Plus")
          .description(
              "A profile 8.1 source from libx265 with a synthetic RPU and a constructed HDR10+ message for"
                  + " each picture. No sample holds an HDR10+ message, and each picture keeps one RPU as"
                  + " its sample's last NAL unit, numbered as the source picture that it describes.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_SDR_BASE_KEPT =
      SampleCheck.builder()
          .anchor("server-sdr-base-kept")
          .title("Server copy of profile 8.2")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverEachPicturesOwnRpuUnderHvc1WhenTheCopiedSourceIsProfile82")
          .description(
              "A profile 8.2 source from libx265 with BT.709 colours, a profile 8 record with"
                  + " compatibility 2 and a synthetic RPU behind each picture, copied for a client that"
                  + " declares only SDR HEVC. The copy lists no rewrite, the initialization segment holds"
                  + " an hvc1 sample entry, the playlist names CODECS from it, VIDEO-RANGE=SDR and no"
                  + " SUPPLEMENTAL-CODECS, and each picture keeps the RPU numbered as its own picture.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_BOTH_STRIPPED =
      SampleCheck.builder()
          .anchor("server-both-stripped")
          .title("Server copy that strips Dolby Vision and HDR10+")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverNoHdr10PlusMessageOrDolbyVisionWhenTheClientDeclaresOnlyPq")
          .description(
              "The profile 8.1 source with a constructed HDR10+ message for each picture and NAL units of"
                  + " type 63 on both sides of each slice, for a client that declares PQ but neither HDR10+"
                  + " nor a Dolby Vision profile. No sample holds an HDR10+ message or a NAL unit of type 62"
                  + " or 63, and the initialization segment holds no record.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_HDR10_PLUS_KEPT =
      SampleCheck.builder()
          .anchor("server-hdr10-plus-kept")
          .title("Server copy that strips Dolby Vision and keeps HDR10+")
          .repository("streamarr/streamarr-server")
          .path("src/test/java/com/streamarr/server/services/streaming/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverEachHdr10PlusMessageWithoutDolbyVisionWhenTheClientDeclaresPqAndHdr10Plus")
          .description(
              "The same source with NAL units of type 63 on both sides of each slice, for a client that"
                  + " declares PQ and HDR10+. Each picture keeps its one HDR10+ message, no sample holds a"
                  + " NAL unit of type 62 or 63, and the initialization segment holds no record. None of"
                  + " the six columns declares HDR10+, so no cell cites this check; it shows the rule"
                  + " that keeps HDR10+ for a client that declares it.")
          .readsSamples(true)
          .build();

  static final SampleCheck WORKER_PROFILE_7_CONVERTED =
      SampleCheck.builder()
          .anchor("worker-profile-7-converted")
          .title("Worker copy that converts profile 7")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java")
          .method(
              "shouldDeliverEachRpuConvertedToProfile81LastAndTheProfile81RecordWhenTheCopyConvertsProfile7")
          .description(
              "A libx265 source with a synthetic FEL RPU, several NAL units of type 63 in each picture's"
                  + " sample and a profile 7 record. Each picture keeps exactly one RPU, which parses as"
                  + " profile 8.1, as its sample's last NAL unit, no sample holds a NAL unit of type 63,"
                  + " and ffprobe counts one Dolby Vision frame for each picture.")
          .readsSamples(true)
          .build();

  static final SampleCheck WORKER_PROFILE_7_STRIPPED =
      SampleCheck.builder()
          .anchor("worker-profile-7-stripped")
          .title("Worker copy that strips Dolby Vision from profile 7")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java")
          .method("shouldDeliverNoNalUnitOf62Or63AndNoRecordWhenTheCopyStripsDolbyVision")
          .description(
              "The same profile 7 source. No sample holds a NAL unit of type 62 or 63, and the"
                  + " initialization segment holds no record, from the start and after a seek.")
          .readsSamples(true)
          .build();

  static final SampleCheck WORKER_PROFILE_5_ENTRY =
      SampleCheck.builder()
          .anchor("worker-profile-5-entry")
          .title("Worker copy under dvh1")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/HdrCopySmokeTest.java")
          .method("shouldDeliverADvh1SampleEntryWithTheProfile5RecordWhenTheCopyPlansADvh1Output")
          .description(
              "A libx265 source under hev1 or dvh1 with a constructed profile 5 record. The"
                  + " initialization segment holds a dvh1 sample entry with its parameter sets and the"
                  + " profile 5 record that CODECS names. The check reads no sample.")
          .readsSamples(false)
          .build();

  static final SampleCheck WORKER_AV1_DOLBY_VISION_KEPT =
      SampleCheck.builder()
          .anchor("worker-av1-dolby-vision-kept")
          .title("Worker copy that keeps AV1 Dolby Vision")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/HdrCopySmokeTest.java")
          .method("shouldKeepEachTemporalUnitsRpuInFrontOfItsFrameWhenTheCopyPlansAProfile10Output")
          .description(
              "SVT-AV1 PQ and HLG sources whose every temporal unit carries a numbered RPU in an ITU-T"
                  + " T.35 metadata OBU. Each temporal unit keeps its own RPU in front of its frame.")
          .readsSamples(true)
          .build();

  /** Every check, in the order of the matrix document's legend. */
  static final List<SampleCheck> ALL =
      List.of(
          SERVER_DOLBY_VISION_KEPT,
          SERVER_DOLBY_VISION_STRIPPED,
          SERVER_HDR10_PLUS_STRIPPED,
          SERVER_SDR_BASE_KEPT,
          SERVER_BOTH_STRIPPED,
          SERVER_HDR10_PLUS_KEPT,
          WORKER_PROFILE_7_CONVERTED,
          WORKER_PROFILE_7_STRIPPED,
          WORKER_PROFILE_5_ENTRY,
          WORKER_AV1_DOLBY_VISION_KEPT);
}
