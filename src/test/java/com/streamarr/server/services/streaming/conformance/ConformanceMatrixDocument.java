package com.streamarr.server.services.streaming.conformance;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fixtures.ConformanceClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.experimental.UtilityClass;

/**
 * Renders the Dolby Vision conformance matrix as AsciiDoc from the cells that production code
 * planned. The text that describes the matrix lives here too, so the document has one source.
 */
@UtilityClass
class ConformanceMatrixDocument {

  static final String REGENERATE_COMMAND =
      "./mvnw test -Dtest=DolbyVisionConformanceMatrixTest -Djacoco.skip=true"
          + " -Dconformance.matrix.write=true";

  private static final String EPIC =
      "https://github.com/streamarr/streamarr-server/issues/399[#399]";
  private static final String AUDIO_RENDITIONS =
      "https://github.com/streamarr/streamarr-server/issues/503[#503]";
  private static final String IDR_KEYFRAMES =
      "https://github.com/streamarr/streamarr-server/issues/1014[#1014]";
  private static final String SAMPLES_PENDING =
      "Sample check pending: no constructed media checks this cell's samples yet.";

  /** The document, one section for each row in the order of the cells. */
  static String render(List<ConformanceCell> cells) {
    var document = new StringBuilder();
    document.append(introduction());
    document.append(clients());
    document.append(evidence(cells));
    document.append("== Sources\n\n");
    cells.stream()
        .collect(
            Collectors.groupingBy(ConformanceCell::row, LinkedHashMap::new, Collectors.toList()))
        .forEach((row, rowCells) -> document.append(section(row, rowCells)));
    return document.toString();
  }

  private static String introduction() {
    return """
        = Dolby Vision Conformance Matrix
        :toc: macro

        // DolbyVisionConformanceMatrixTest renders this file from production code. Do not edit it by hand.

        This is the Dolby Vision conformance matrix of %s. Each section below is a source. Each \
        column is a client. Each cell names the planned output, the bitstream rewrites, the \
        playlist attributes, the initialization segment, the facts that the cell's samples must \
        show, and the evidence behind the cell.

        `DolbyVisionConformanceMatrixTest` renders every cell from the real playback session \
        service, transcode decision and playlist writer, and fails when this file differs. A pull \
        request that changes a cell therefore changes this file in its diff. Regenerate the file \
        with:

        [source,shell]
        ----
        %s
        ----

        toc::[]

        == How the cells are planned

        * Each cell is the first format attempt of a playback session in Auto. After a format \
        error during a Dolby Vision copy of profile 8.1, 8.4, 10.1 or 10.4, or during a profile 7 \
        copy that converts to profile 8.1, the next attempt is the copy with Dolby Vision \
        stripped, and then an encode. After a failed profile 5 or 10.0 copy, the next attempt is \
        an encode. Original takes the same steps after direct play, and an encode that Original \
        reaches plays in Auto (ADR 0052). The matrix shows only the first attempt, and no direct \
        play.
        * One software worker is connected. It advertises what the pinned worker image \
        advertises: libx264 for SDR, libx265 and SVT-AV1 with 10-bit, PQ, HLG and the reshape of \
        Dolby Vision into PQ, every bitstream rewrite, and the `dvh1` sample entry but not `dav1`.
        * Every source is a stored probe outcome that the test builds in code. No row reads a media \
        file. Each source is 1920x1080 at 24 fps with a keyframe every 2 s, at codec level 4.0, \
        beside stereo AAC, and its Dolby Vision level is 3, the level of Dolby's table for that \
        size and rate.
        * A cell's planned output and rewrites must equal what the epic's "Dolby Vision delivery" \
        rules name for the client's declaration. A cell's playlist attributes must follow the \
        planned output as ADR 0013 describes it. Both checks run in the same test class.

        """
        .formatted(EPIC, REGENERATE_COMMAND);
  }

  private static String clients() {
    var text = new StringBuilder("== Clients\n\n");
    text.append(
        """
        Each column is the declaration that the client's code on its main branch sends with an \
        HDR display, under the platform answers that the column names. The Firefox on macOS \
        column's answers were measured in Firefox 157 on macOS 26.6. The other columns' answers \
        are assumed, and the Media3 test app column assumes the declaration itself, because no \
        Android client exists. A declaration lives in `ConformanceClient` and changes only by \
        hand, together with its provenance.

        No cell depends on the kind of picture at a keyframe: a stored probe outcome holds the \
        keyframes' times, and the decision reads nothing else about them. Firefox on macOS \
        accepts only an IDR picture as an HEVC random access point, so after a reset or a seek it \
        drops every picture until the next IDR picture. An HEVC copy whose only IDR picture is \
        its first, with a CRA picture at every later keyframe, as x265 writes by default, \
        therefore fails there in hls.js, which plays through Media Source Extensions. As a \
        variant with its audio muxed in, such a copy freezes at the end of segment 0: the \
        variant keeps the AAC priming frame before media time zero, Firefox shortens that frame \
        to a duration of 0, and the next audio frame then resets the video track as well, which \
        waits for an IDR picture that does not come. A merge gate of %s requires that such a copy \
        plays past segment 0. After a seek into a part that is not yet buffered, it never resumes, \
        and %s accepts that until it ships. The copies played in Firefox 157 on macOS 26.6 were \
        8-bit SDR HEVC at 640x360. No Main 10, PQ or HLG copy was played, so this document claims \
        no playback for the Firefox on macOS cells that copy. An H.264 copy with an IDR picture \
        first and I pictures with a recovery point after it also failed to seek there: it resumed \
        after 1 of 3 seeks, and after none of 3 with the AAC priming frame dropped. The cause is \
        not known, and the first step of %s investigates it. The profile 9 row copies H.264. The \
        smoke tests' libx265 sources have the HEVC layout above: they have no B-frames, an IDR \
        picture first and a CRA picture at every later keyframe. Their checks read a copy's \
        bytes, not its playback.

        """
            .formatted(AUDIO_RENDITIONS, IDR_KEYFRAMES, IDR_KEYFRAMES));
    for (var client : ConformanceClient.values()) {
      text.append(client.getTitle()).append("::\n").append(client.getProvenance()).append("\n");
    }

    return text.append("\n").toString();
  }

  private static String evidence(List<ConformanceCell> cells) {
    var text = new StringBuilder("== Evidence\n\n");
    text.append(
        """
        Real playback and colour evidence comes from a constructed sample played on a real \
        device. No cell has such evidence yet, so every cell says "Structural only". \
        Structural evidence comes from headless checks of the decision, the playlist, the \
        initialization segment and the samples:

        * This document's test checks the decision and the playlist of every cell.
        * The initialization segment and the samples are checked by the smoke tests below. Each \
        reads the output of real FFmpeg in the pinned worker image from a source that the test \
        generates when it runs: FFmpeg test patterns, with RPUs, HDR10+ messages, records and \
        enhancement-layer units constructed in code. A cell names the checks that cover its kind \
        of output from this row's kind of source.
        * %d of %d cells name a check that reads their samples. A cell whose samples no \
        constructed media checks says that its sample check is pending.
        * A cell of a constructed profile 10 sample says that its RPUs check the plumbing only, \
        not the colours.
        * The device round of %s plays the tvOS and Media3 columns. The Safari and iOS columns \
        have their own device gates. No device round is planned for Chromium and Firefox on \
        macOS.

        """
            .formatted(
                cells.stream().filter(ConformanceMatrixDocument::samplesChecked).count(),
                cells.size(),
                EPIC));
    for (var check : SampleCheck.ALL) {
      text.append("[[")
          .append(check.anchor())
          .append("]]")
          .append(check.title())
          .append("::\n")
          .append("`")
          .append(check.repository())
          .append("` `")
          .append(check.path())
          .append("`, `")
          .append(check.method())
          .append("`. ")
          .append(check.description())
          .append("\n");
    }

    return text.append("\n").toString();
  }

  private static String section(ConformanceRow row, List<ConformanceCell> cells) {
    var text = new StringBuilder();
    text.append("=== ").append(row.title()).append("\n\n");
    text.append(row.construction()).append("\n\n");
    text.append("[cols=\"2h,6*3\",options=\"header\"]\n|===\n");
    text.append("|");
    cells.forEach(cell -> text.append(" |").append(cell.client().getTitle()));
    text.append("\n\n");
    line(text, "Planned output", cells, ConformanceMatrixDocument::plannedOutput);
    line(text, "Bitstream rewrites", cells, ConformanceMatrixDocument::rewrites);
    line(text, "CODECS", cells, ConformanceMatrixDocument::codecs);
    line(text, "SUPPLEMENTAL-CODECS", cells, cell -> values(cell, "SUPPLEMENTAL-CODECS"));
    line(text, "VIDEO-RANGE", cells, cell -> values(cell, "VIDEO-RANGE"));
    line(text, "FRAME-RATE", cells, cell -> values(cell, "FRAME-RATE"));
    line(text, "Initialization segment", cells, ConformanceMatrixDocument::initializationSegment);
    line(text, "Sample facts", cells, ConformanceMatrixDocument::sampleFacts);
    line(text, "Evidence", cells, ConformanceMatrixDocument::evidenceOf);
    return text.append("|===\n\n").toString();
  }

  private static void line(
      StringBuilder text,
      String heading,
      List<ConformanceCell> cells,
      Function<ConformanceCell, String> value) {
    text.append("|").append(heading);
    cells.forEach(cell -> text.append("\n|").append(value.apply(cell)));
    text.append("\n\n");
  }

  private static String plannedOutput(ConformanceCell cell) {
    if (cell.decision().isEmpty()) {
      return "Refused: " + cell.refusal().orElseThrow();
    }

    var decision = cell.decision().get();
    var range = decision.videoRange();
    return switch (OutputKind.of(decision)) {
      case DOLBY_VISION_COPY ->
          "Dolby Vision copy, profile " + dolbyVisionOutput(decision) + ", " + range.name();
      case CONVERTED_COPY -> "Profile 7 copy converted to profile " + dolbyVisionOutput(decision);
      case STRIPPED_COPY -> "Copy with Dolby Vision stripped, " + range.name();
      case SDR_BASE_COPY -> "Copy that keeps Dolby Vision under its SDR base";
      case PLAIN_COPY -> "Copy, " + range.name();
      case ENCODE -> encodeRange(range) + " encode, " + encodeProfile(decision);
    };
  }

  private static String dolbyVisionOutput(TranscodeDecision decision) {
    var output = decision.videoDolbyVisionOutput().orElseThrow();
    return profileName(output.profile()) + " at level " + output.level();
  }

  static String profileName(DolbyVisionProfile profile) {
    return profile.name().substring("PROFILE_".length()).replace('_', '.');
  }

  private static String encodeRange(VideoRange range) {
    return switch (range) {
      case PQ -> "HDR10";
      case HLG -> "HLG";
      case SDR -> "SDR";
    };
  }

  private static String encodeProfile(TranscodeDecision decision) {
    return decision
        .encodeCodecProfile()
        .map(
            profile ->
                switch (profile) {
                  case H264_HIGH -> "H.264 High";
                  case HEVC_MAIN -> "HEVC Main";
                  case HEVC_MAIN_10 -> "HEVC Main 10";
                  case AV1_MAIN -> "AV1 Main";
                })
        .map(name -> name + ", " + decision.videoEncodeFormat().bitDepth() + "-bit")
        .orElse(decision.videoCodecFamily());
  }

  private static String rewrites(ConformanceCell cell) {
    var rewrites = cell.decision().map(TranscodeDecision::videoBitstreamRewrites).orElse(List.of());
    if (rewrites.isEmpty()) {
      return "None";
    }

    return rewrites.stream()
        .map(rewrite -> "`" + rewrite.name() + "`")
        .collect(Collectors.joining(", "));
  }

  private static String codecs(ConformanceCell cell) {
    var codecs = cell.attribute("CODECS");
    if (codecs.isEmpty()) {
      return "None";
    }

    var first = "`" + codecs.getFirst().orElse("") + "`";
    if (codecs.size() == 1) {
      return first;
    }

    return first + ", the first of " + codecs.size() + " variants";
  }

  // The distinct values across the variants, or None when no variant carries the attribute.
  private static String values(ConformanceCell cell, String attribute) {
    var values = cell.attribute(attribute).stream().flatMap(Optional::stream).distinct().toList();
    if (values.isEmpty()) {
      return "None";
    }

    return values.stream().map(value -> "`" + value + "`").collect(Collectors.joining(", "));
  }

  private static String initializationSegment(ConformanceCell cell) {
    if (cell.decision().isEmpty()) {
      return "None";
    }

    var decision = cell.decision().get();
    var kind = OutputKind.of(decision);
    if (kind == OutputKind.ENCODE) {
      return "`"
          + sampleEntryOf(cell.attribute("CODECS").getFirst().orElse(""))
          + "` from the encoder, without a Dolby Vision record";
    }

    var entry = "`" + sampleEntryOf(decision.copyCodecString().orElseThrow()) + "`";
    return switch (kind) {
      case DOLBY_VISION_COPY, CONVERTED_COPY ->
          entry + " with " + plannedRecord(decision.videoDolbyVisionOutput().orElseThrow());
      case SDR_BASE_COPY -> entry + "; the plan requires no record" + sdrBaseRecordNote(entry);
      case STRIPPED_COPY, PLAIN_COPY, ENCODE -> entry + " without a Dolby Vision record";
    };
  }

  private static String sampleEntryOf(String codecs) {
    var end = codecs.indexOf('.');
    return end < 0 ? codecs : codecs.substring(0, end);
  }

  // Dolby's ISO base media file format specification: dvcC holds profiles up to 7 and dvvC
  // profiles 8 to 10, and the compatibility identifier names the base: 0 none, 1 PQ, 4 HLG.
  private static String plannedRecord(DolbyVisionOutput output) {
    var number = output.profile().profileNumber();
    var compatibility =
        switch (output.profile().compatibleBase()) {
          case PQ -> 1;
          case HLG -> 4;
          case NONE, SDR, UNSPECIFIED -> 0;
        };
    return "a `%s` record of profile %d, level %d and compatibility %d"
        .formatted(number <= 7 ? "dvcC" : "dvvC", number, output.level(), compatibility);
  }

  // ADR 0013: the pinned FFmpeg build drops the record from a 10-bit profile 8.2 copy, and
  // Streamarr accepts that loss.
  private static String sdrBaseRecordNote(String entry) {
    if (!entry.equals("`hvc1`")) {
      return "";
    }

    return ", and ADR 0013 accepts that the pinned FFmpeg build drops it from a 10-bit profile 8.2"
        + " copy";
  }

  private static String sampleFacts(ConformanceCell cell) {
    if (cell.decision().isEmpty()) {
      return "None";
    }

    var decision = cell.decision().get();
    var av1 = isAv1(cell);
    var rewrites = decision.videoBitstreamRewrites();
    var facts =
        switch (OutputKind.of(decision)) {
          case DOLBY_VISION_COPY ->
              av1
                  ? "Each RPU stays in front of its own frame."
                  : "Each RPU stays the last NAL unit of its own picture's sample.";
          case CONVERTED_COPY ->
              "Exactly one RPU, of profile 8.1, in each picture's sample, so the RPUs equal the"
                  + " pictures. No NAL unit of type 63.";
          case STRIPPED_COPY ->
              av1
                  ? "No Dolby Vision metadata OBU and no record."
                  : "No RPU, no NAL unit of type 63 and no record.";
          case SDR_BASE_COPY, PLAIN_COPY ->
              "Each RPU stays with its own picture: the copy rewrites no sample.";
          case ENCODE ->
              "av1".equals(decision.videoCodecFamily())
                  ? "No Dolby Vision or HDR10+ metadata OBU and no record."
                  : "No RPU, no NAL unit of type 63, no HDR10+ message and no record.";
        };
    if (rewrites.contains(BitstreamRewrite.STRIP_HDR10_PLUS)) {
      return facts + " No HDR10+ message.";
    }

    if (decision.transcodeMode().copiesVideo() && carriesHdr10Plus(cell)) {
      return facts + " Each picture keeps its HDR10+ message.";
    }

    return facts;
  }

  private static List<SampleCheck> checksOf(ConformanceCell cell) {
    return cell.decision()
        .map(OutputKind::of)
        .map(kind -> cell.row().checksFor(kind))
        .orElse(List.of());
  }

  private static boolean samplesChecked(ConformanceCell cell) {
    return checksOf(cell).stream().anyMatch(SampleCheck::readsSamples);
  }

  private static String evidenceOf(ConformanceCell cell) {
    var checks = checksOf(cell);
    var sentences = new ArrayList<String>();
    sentences.add("Structural only.");
    if (!checks.isEmpty()) {
      sentences.add(
          checks.stream()
              .map(check -> "<<" + check.anchor() + "," + check.title() + ">>")
              .collect(Collectors.joining(", ", "Constructed media: ", ".")));
    }

    if (!samplesChecked(cell)) {
      sentences.add(SAMPLES_PENDING);
    }

    if (cell.row().plumbingOnly()) {
      sentences.add("Constructed sample: plumbing only, not colours.");
    }

    sentences.add(deviceRound(cell.client()));
    return String.join(" ", sentences);
  }

  private static String deviceRound(ConformanceClient client) {
    return switch (client) {
      case TVOS -> "Device round pending: the Apple TV 4K check of " + EPIC + ".";
      case MEDIA3 -> "Device round pending: the SHIELD TV Pro check of " + EPIC + ".";
      case SAFARI ->
          "Device round pending: the Safari merge gate of"
              + " https://github.com/streamarr/streamarr-web/issues/29[streamarr/streamarr-web#29].";
      case IOS ->
          "Device round pending: the iOS device evidence of"
              + " https://github.com/streamarr/streamarr-apple/issues/60[streamarr/streamarr-apple#60].";
      case CHROMIUM, FIREFOX -> "No device round is planned.";
    };
  }

  private static boolean isAv1(ConformanceCell cell) {
    return cell.row()
        .source()
        .videoPlaybackFacts()
        .flatMap(VideoPlaybackFacts::codecFamily)
        .filter(ProbedCodecFamily.AV1::equals)
        .isPresent();
  }

  private static boolean carriesHdr10Plus(ConformanceCell cell) {
    return cell.row()
        .source()
        .videoPlaybackFacts()
        .map(facts -> facts.dynamicRange().hdr10Plus() == Presence.PRESENT)
        .orElse(false);
  }
}
