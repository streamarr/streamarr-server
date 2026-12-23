package com.streamarr.server.services.streaming.conformance;

import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * A headless check, run in its repository's smoke tests, that reads what real FFmpeg's copy
 * delivers from a generated constructed source. {@code anchor} names its matrix document entry, and
 * {@code readsSamples} whether it reads samples beyond the initialization segment.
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
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldAnnounceTheNormalizedRecordAndSampleEntryThatTheCopyDeliversWhenTheClientDeclares")
          .description(
              "Profile 8.1 and 8.4 sources from libx265 with a synthetic RPU behind each picture, whose"
                  + " records name compatibility 6 or 4 and compression 3, and a profile 8.1 source"
                  + " without a record whose RPUs carry a header that names the profile. Each picture"
                  + " keeps one RPU as its sample's last NAL unit, byte for byte the RPU that the source"
                  + " wrote behind that picture, each sample holds the slices of the source's access"
                  + " unit for its picture, and the initialization segment holds the normalized"
                  + " record that SUPPLEMENTAL-CODECS names.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_DOLBY_VISION_STRIPPED =
      SampleCheck.builder()
          .anchor("server-dolby-vision-stripped")
          .title("Server copy that strips Dolby Vision")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverNoRpuEnhancementLayerUnitOrRecordWhenTheClientDeclaresOnlyTheBase")
          .description(
              "A profile 8.1 source from libx265 with a synthetic RPU and NAL units of type 63 on both"
                  + " sides of each slice. From the start, every source frame's sample is delivered"
                  + " and holds the slices of the source's access unit for its picture. From the start"
                  + " and after a seek, no sample holds a NAL unit of type 62 or 63 and no"
                  + " initialization segment holds a record.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_HDR10_PLUS_STRIPPED =
      SampleCheck.builder()
          .anchor("server-hdr10-plus-stripped")
          .title("Server copy that keeps Dolby Vision and strips HDR10+")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverNoHdr10PlusMessageAndEachRpuWhenTheClientDeclaresTheDolbyVisionButNotHdr10Plus")
          .description(
              "A profile 8.1 source from libx265 with a synthetic RPU and a constructed HDR10+ message for"
                  + " each picture. No sample holds an HDR10+ message, and each picture keeps one RPU as"
                  + " its sample's last NAL unit, byte for byte the RPU that the source wrote behind"
                  + " that picture. Each sample holds the slices of the source's access unit for its"
                  + " picture.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_SDR_BASE_KEPT =
      SampleCheck.builder()
          .anchor("server-sdr-base-kept")
          .title("Server copy of profile 8.2")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverEachPicturesOwnRpuUnderHvc1WhenTheCopiedSourceIsProfile82")
          .description(
              "A profile 8.2 source from libx265 with BT.709 colours, a profile 8 record with"
                  + " compatibility 2 and a synthetic RPU behind each picture, copied for a client that"
                  + " declares only SDR HEVC. The copy lists no rewrite, the initialization segment holds"
                  + " an hvc1 sample entry and, as ADR 0013 accepts for every 10-bit profile 8.2 copy,"
                  + " no record, the playlist names CODECS from it, VIDEO-RANGE=SDR and no"
                  + " SUPPLEMENTAL-CODECS, and each delivered sample holds exactly the NAL units of the"
                  + " source's access unit, its RPU included.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_BOTH_STRIPPED =
      SampleCheck.builder()
          .anchor("server-both-stripped")
          .title("Server copy that strips Dolby Vision and HDR10+")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverNoHdr10PlusMessageOrDolbyVisionWhenTheClientDeclaresOnlyPq")
          .description(
              "The profile 8.1 source with a constructed HDR10+ message for each picture and NAL units of"
                  + " type 63 on both sides of each slice, for a client that declares PQ but neither HDR10+"
                  + " nor a Dolby Vision profile. No sample holds an HDR10+ message or a NAL unit of type 62"
                  + " or 63, each holds the slices of the source's access unit for its picture, and the"
                  + " initialization segment holds no record.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_HDR10_PLUS_KEPT =
      SampleCheck.builder()
          .anchor("server-hdr10-plus-kept")
          .title("Server copy that strips Dolby Vision and keeps HDR10+")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverEachHdr10PlusMessageWithoutDolbyVisionWhenTheClientDeclaresPqAndHdr10Plus")
          .description(
              "The same source with NAL units of type 63 on both sides of each slice, for a client that"
                  + " declares PQ and HDR10+. Each picture keeps its one HDR10+ message, which differs"
                  + " from every other picture's, whole as the source wrote it for that picture, no"
                  + " sample holds a"
                  + " NAL unit of type 62 or 63, each holds the slices of the source's access unit for its"
                  + " picture, and the initialization segment holds no record. None of"
                  + " the six columns declares HDR10+, so no cell cites this check; it shows the rule"
                  + " that keeps HDR10+ for a client that declares it.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_PROFILE_5_KEPT =
      SampleCheck.builder()
          .anchor("server-profile-5-kept")
          .title("Server copy of profile 5 under dvh1")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverEachPicturesOwnRpuUnderDvh1WhenTheClientDeclaresProfile5")
          .description(
              "A profile 5 source from libx265 without a colour description, under hvc1 with a profile 5"
                  + " record, and under hev1 without a record, with RPU headers that name profile 5"
                  + " and the parameter sets in its samples and in incomplete hvcC arrays. The copy"
                  + " delivers a dvh1 entry whose hvcC holds, each in a complete array of its own"
                  + " type, byte for byte the VPS, SPS and PPS that libx265 wrote,"
                  + " the profile 5 record at the level that CODECS names, and in each picture's"
                  + " sample the slices of the source's access unit for that picture and, as the last"
                  + " NAL unit, byte for byte the RPU that the source wrote behind it. The check"
                  + " does not read whether the samples also carry parameter sets.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_PROFILE_8_1_WITHOUT_A_RECORD_STRIPPED =
      SampleCheck.builder()
          .anchor("server-profile-8-1-without-a-record-stripped")
          .title("Server copy that strips Dolby Vision from profile 8.1 without a record")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverNoRpuOrRecordWhenTheClientDeclaresTheBaseOfAProfile81SourceWithoutARecord")
          .description(
              "A profile 8.1 source from libx265 without a record, whose RPUs carry a header that names"
                  + " the profile, with NAL units of type 63 on both sides of each slice. Every source"
                  + " frame's sample is delivered and holds the slices of the source's access unit for"
                  + " its picture, none holds a NAL unit of type 62 or 63, and no initialization"
                  + " segment holds a record.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_DUAL_TRACK_STRIPPED =
      SampleCheck.builder()
          .anchor("server-dual-track-stripped")
          .title("Server copy of a dual-track source")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverTheBaseLayerTrackWithoutARecordOrRpuWhenTheClientDeclaresThePqBaseOfADualTrackSource")
          .description(
              "Dual-track profile 6 and profile 7 sources from libx265: a PQ base layer track whose"
                  + " record names the base layer and no RPU, then an enhancement layer track without"
                  + " a colour description whose record names an RPU and an enhancement layer and"
                  + " whose samples carry RPUs. The base layer track never carried an RPU or a NAL unit"
                  + " of type 63, so only the record and colr checks apply: the copy delivers every"
                  + " frame of the base layer track with its PQ colr and VIDEO-RANGE=PQ, and no"
                  + " record, and each sample holds the slices of that track's access unit for its"
                  + " picture.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_PROFILE_9_KEPT =
      SampleCheck.builder()
          .anchor("server-profile-9-kept")
          .title("Server copy of profile 9 under avc1")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverEachPicturesOwnRpuUnderAvc1WhenTheCopiedSourceIsProfile9")
          .description(
              "A profile 9 source from libx264's High profile with BT.709 colours, a profile 9 record"
                  + " with compatibility 2 and a synthetic RPU, a NAL unit of type 28, behind each"
                  + " picture. The copy lists no rewrite, delivers avc1 whose avcC names the High"
                  + " profile, CODECS from it, VIDEO-RANGE=SDR and no"
                  + " SUPPLEMENTAL-CODECS, and each delivered sample holds exactly the NAL units of the"
                  + " source's access unit, its RPU included.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_AV1_KEPT =
      SampleCheck.builder()
          .anchor("server-av1-kept")
          .title("Server copy that keeps AV1 Dolby Vision")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverEachTemporalUnitsOwnRpuUnderAv01WhenTheClientDeclaresTheProfile10")
          .description(
              "SVT-AV1 PQ and HLG sources with a profile 10 record and, in front of each temporal"
                  + " unit's frame, a metadata OBU of Dolby's T.35 registration that numbers the"
                  + " temporal unit. The copy lists the record's normalization and delivers av01"
                  + " with a dvvC record of profile 10, its level and compatibility 1 or 4, CODECS"
                  + " from the av1C, the SUPPLEMENTAL-CODECS that the record names and the base's"
                  + " VIDEO-RANGE. Each delivered temporal unit holds exactly the OBUs of the"
                  + " source's temporal unit, its own numbered RPU in front of its own frame.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_AV1_STRIPPED =
      SampleCheck.builder()
          .anchor("server-av1-stripped")
          .title("Server copy that strips AV1 Dolby Vision")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverNoDolbyVisionMetadataObuOrRecordWhenTheClientDeclaresOnlyTheAv1Base")
          .description(
              "The same AV1 sources, for a client that declares only the base. Each delivered"
                  + " temporal unit holds exactly the OBUs of the source's temporal unit less its RPU,"
                  + " so none holds a T.35 metadata OBU and each holds its own frame, and the"
                  + " initialization segment holds no record.")
          .readsSamples(true)
          .build();

  static final SampleCheck SERVER_DISAGREEING_COMPATIBILITY_ENCODED =
      SampleCheck.builder()
          .anchor("server-disagreeing-compatibility-encoded")
          .title("Server encode of a stream whose compatibility disagrees with its transfer")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method(
              "shouldDeliverAnSdrEncodeWhenTheRecordsCompatibilityClaimsPqButTheStreamSignalsBt709")
          .description(
              "A profile 8 source from libx265 with a BT.709 colour description and a record of"
                  + " compatibility 1, which claims a PQ base, and an RPU behind each picture. The"
                  + " stored probe of the source holds the row's Dolby Vision facts. For each of the"
                  + " six clients' declarations in Auto, the server plans an SDR encode and no copy:"
                  + " no variant names a VIDEO-RANGE or SUPPLEMENTAL-CODECS, and the delivered encode"
                  + " holds a BT.709 colr and no record.")
          .readsSamples(false)
          .build();

  static final SampleCheck SERVER_ENCODE =
      SampleCheck.builder()
          .anchor("server-encode")
          .title("Server encode of a Dolby Vision source")
          .repository("streamarr/streamarr-server")
          .path(
              "src/test/java/com/streamarr/server/services/streaming/streamsession/HdrStreamCopySmokeTest.java")
          .method("shouldDeliverNoDolbyVisionOrHdr10PlusWhenTheServerEncodesADolbyVisionSource")
          .description(
              "Encodes with libx265 and SVT-AV1 in PQ, HLG and SDR from libx265 profile 8.1, 8.2 and 8.4"
                  + " sources that carry an RPU, NAL units of type 63 and an HDR10+ message in each"
                  + " picture and a record, from a profile 5 source, and from SVT-AV1 profile 10.0,"
                  + " 10.1 and 10.4 sources. Each RPU is a whole one that FFmpeg's decoder parses:"
                  + " the source's decoded frames carry its Dolby Vision metadata, and its HDR10+"
                  + " message. The delivered segment holds the planned sample entry and colr, no"
                  + " record, no HDR10+ message in an HEVC encode's hvcC, and no RPU, type 63 unit,"
                  + " HDR10+ message or T.35 metadata OBU in a sample. Each"
                  + " sample holds a slice or a frame OBU and decodes to one frame. An"
                  + " encode writes its samples afresh, so this check covers the encode cells of"
                  + " every row by encoder and range.")
          .readsSamples(true)
          .build();

  static final SampleCheck WORKER_PROFILE_7_FEL_CONVERTED =
      SampleCheck.builder()
          .anchor("worker-profile-7-fel-converted")
          .title("Worker copy that converts profile 7 FEL")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java")
          .method(
              "shouldDeliverEachPicturesOwnRpuConvertedToProfile81WhenTheCopyConvertsAProfile7FelSource")
          .description(
              "A libx265 PQ source with a profile 7 record of compatibility 6, several NAL units of type"
                  + " 63 on both sides of each picture's slice and, in each picture, a synthetic FEL RPU"
                  + " with four luma pieces whose L1 block numbers the picture, so that no two"
                  + " pictures carry the same RPU. From the start and after a seek, the copy that"
                  + " converts to profile 8.1 delivers every planned segment, an hvc1 sample entry"
                  + " whose only record is the planned profile 8.1 dvvC, and no NAL unit of type 63."
                  + " Each picture's sample holds exactly one RPU, byte for byte that picture's own RPU"
                  + " in the profile 8.1 form that libdovi's mode 2 writes, which replaces every FEL"
                  + " curve with one identity piece, and equals the encode's access unit for that"
                  + " picture followed by that RPU. The check requires picture 0's expected RPU to"
                  + " equal the bytes that dovi_tool 2.3.4's mode 2 writes. The decoder of the pinned"
                  + " build reads one Dolby Vision frame for each picture.")
          .readsSamples(true)
          .build();

  static final SampleCheck WORKER_PROFILE_7_MEL_CONVERTED =
      SampleCheck.builder()
          .anchor("worker-profile-7-mel-converted")
          .title("Worker copy that converts profile 7 MEL")
          .repository("streamarr/streamarr-transcode-worker")
          .path("src/test/java/com/streamarr/transcode/engine/BitstreamRewriteSmokeTest.java")
          .method(
              "shouldDeliverEachPicturesOwnRpuConvertedToProfile81WhenTheCopyConvertsAProfile7MelSource")
          .description(
              "The same encode, record and NAL units of type 63, with a synthetic MEL RPU in each"
                  + " picture instead: libdovi's minimal enhancement layer, with no offset, a clamp of"
                  + " exactly 1.0 and no dead zone, numbered by its L1 block as the FEL's is. From the"
                  + " start and after a seek, the copy that converts to profile 8.1 delivers every planned segment, an"
                  + " hvc1 sample entry whose only record is the planned profile 8.1 dvvC, and no NAL"
                  + " unit of type 63. Each picture's sample holds exactly one RPU, byte for byte that"
                  + " picture's own RPU in the profile 8.1 form that libdovi's mode 2 writes, which"
                  + " keeps a MEL's curves, and equals the encode's access unit for that picture"
                  + " followed by that RPU. The check requires picture 0's expected RPU to equal the"
                  + " bytes that dovi_tool 2.3.4's mode 2 writes, and `DolbyVisionRpuTest`,"
                  + " `shouldWriteTheBytesThatDoviToolsMode2WritesWhenItConvertsAMelRpu`, pins the"
                  + " worker's conversion of that RPU to the same bytes. The decoder of the pinned"
                  + " build reads one Dolby Vision frame for each picture.")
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
              "The profile 7 FEL source of the FEL conversion check. No sample holds a NAL unit of"
                  + " type 62 or 63, and the initialization segment holds no record, from the start and"
                  + " after a seek.")
          .readsSamples(true)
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
          SERVER_PROFILE_5_KEPT,
          SERVER_PROFILE_8_1_WITHOUT_A_RECORD_STRIPPED,
          SERVER_DUAL_TRACK_STRIPPED,
          SERVER_PROFILE_9_KEPT,
          SERVER_AV1_KEPT,
          SERVER_AV1_STRIPPED,
          SERVER_DISAGREEING_COMPATIBILITY_ENCODED,
          SERVER_ENCODE,
          WORKER_PROFILE_7_FEL_CONVERTED,
          WORKER_PROFILE_7_MEL_CONVERTED,
          WORKER_PROFILE_7_STRIPPED,
          WORKER_AV1_DOLBY_VISION_KEPT);
}
