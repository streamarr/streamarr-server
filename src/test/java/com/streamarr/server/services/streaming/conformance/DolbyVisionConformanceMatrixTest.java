package com.streamarr.server.services.streaming.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fixtures.ConformanceClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The Dolby Vision conformance matrix of #399 through the real services: each cell plans the output
 * the epic's "Dolby Vision delivery" rules name, announced as ADR 0013 describes, and the rendered
 * matrix must equal the committed document, so a changed cell changes the document.
 */
@Tag("UnitTest")
@Tag("HlsConformance")
@DisplayName("Dolby Vision Conformance Matrix Tests")
class DolbyVisionConformanceMatrixTest {

  private static final Path DOCUMENT = Path.of("docs/dolby-vision-conformance-matrix.adoc");
  private static final String WRITE_PROPERTY = "conformance.matrix.write";
  // The stereo AAC that every source carries copies under its own codec string.
  private static final String AUDIO_CODECS = ",mp4a.40.2";

  static Stream<Arguments> cells() {
    return ConformanceRows.all().stream()
        .flatMap(row ->
            Arrays.stream(ConformanceClient.values())
                .map(client ->
                    Arguments.of(Named.of(row.title() + " to " + client.getTitle(), row), client)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cells")
  @DisplayName(
      "Should plan the output that the epic's Dolby Vision delivery rules name when the client's"
          + " declaration meets the source")
  void shouldPlanTheOutputThatTheEpicsRulesNameWhenTheClientsDeclarationMeetsTheSource(
      ConformanceRow row, ConformanceClient client) {
    var cell = ConformanceCell.run(row, client);

    assertThat(cell.decision())
        .as(
            "the decision of the first format attempt, refused with %s",
            cell.refusal().orElse("no refusal"))
        .map(DolbyVisionConformanceMatrixTest::plannedOutputOf)
        .contains(row.expected().of(client));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cells")
  @DisplayName(
      "Should announce the planned output's sample entry, Dolby Vision, range and frame rate on"
          + " a copy or on each variant of an encode when the first format attempt starts")
  void
      shouldAnnounceThePlannedOutputOnACopyOrOnEachVariantOfAnEncodeWhenTheFirstFormatAttemptStarts(
          ConformanceRow row, ConformanceClient client) {
    var expected = row.expected().of(client);

    var cell = ConformanceCell.run(row, client);

    assertThat(cell.streamInfs()).as("the variants of the multivariant playlist").isNotEmpty();
    assertThat(entriesOfThePlannedOutput(cell, "CODECS"))
        .isNotEmpty()
        .allSatisfy(codecs ->
            assertThat(codecs)
                .hasValueSatisfying(value ->
                    assertThat(value).matches(videoCodecsPattern(row, expected) + AUDIO_CODECS)));
    if (expected.kind() == OutputKind.ENCODE) {
      var decision = cell.decision().orElseThrow();
      assertThat(cell.attribute("CODECS"))
          .as(
              "each variant's CODECS, under the codec profile and bit depth that the decision plans")
          .allSatisfy(codecs ->
              assertThat(codecs)
                  .hasValueSatisfying(value ->
                      assertThat(value).matches(encodedCodecsPattern(decision) + AUDIO_CODECS)));
    }

    assertThat(cell.attribute("SUPPLEMENTAL-CODECS")).containsOnly(supplementalCodecsOf(expected));
    assertThat(cell.attribute("VIDEO-RANGE"))
        .containsExactlyElementsOf(videoRangesOf(expected, cell.streamInfs().size()));
    assertThat(cell.attribute("FRAME-RATE")).containsOnly(Optional.of("24.000"));
  }

  @Test
  @DisplayName(
      "Should match the committed matrix document when every cell is rendered from the decision"
          + " and the playlist")
  void shouldMatchTheCommittedMatrixDocumentWhenEveryCellIsRendered() throws IOException {
    var cells =
        ConformanceRows.all().stream()
            .flatMap(row ->
                Arrays.stream(ConformanceClient.values())
                    .map(client -> ConformanceCell.run(row, client)))
            .toList();
    var rendered = ConformanceMatrixDocument.render(cells);
    if (Boolean.getBoolean(WRITE_PROPERTY)) {
      Files.writeString(DOCUMENT, rendered, StandardCharsets.UTF_8);
    }

    assertThat(Files.readAllLines(DOCUMENT, StandardCharsets.UTF_8))
        .as(
            "%s differs from the matrix that production code plans; regenerate it with: %s",
            DOCUMENT, ConformanceMatrixDocument.REGENERATE_COMMAND)
        .containsExactlyElementsOf(rendered.lines().toList());
  }

  // The first entry of a copy is the copy's own; the encoded lower variants follow it (ADR 0050).
  private static List<Optional<String>> entriesOfThePlannedOutput(
      ConformanceCell cell, String attribute) {
    var values = cell.attribute(attribute);
    var copies = cell.decision().orElseThrow().transcodeMode().copiesVideo();
    return copies ? values.subList(0, 1) : values;
  }

  private static ExpectedOutput plannedOutputOf(TranscodeDecision decision) {
    return ExpectedOutput.builder()
        .kind(OutputKind.of(decision))
        .profile(decision.videoDolbyVisionOutput().map(DolbyVisionOutput::profile))
        .rewrites(Set.copyOf(decision.videoBitstreamRewrites()))
        .range(decision.videoRange())
        .build();
  }

  // ADR 0013: CODECS names the sample entry that the output carries. A profile 5 copy carries
  // dvh1 at the decision's level, and every other copy the source's own entry. An HDR encode is
  // 10-bit HEVC Main 10 or AV1. An SDR encode keeps a 10-bit source's depth when its encoder can.
  private static String videoCodecsPattern(ConformanceRow row, ExpectedOutput expected) {
    if (expected.kind() == OutputKind.ENCODE) {
      return expected.range() == VideoRange.SDR
          ? "(avc1\\.64[0-9A-F]{4}|hvc1\\.(1\\.6|2\\.4)\\.L\\d+(\\.[0-9A-F]{2})*|av01\\.0\\.\\d\\dM\\.(08|10))"
          : "(hvc1\\.2\\.4\\.L\\d+(\\.[0-9A-F]{2})*|av01\\.0\\.\\d\\dM\\.10)";
    }

    if (expected.profile().filter(DolbyVisionProfile.PROFILE_5::equals).isPresent()) {
      return "dvh1\\.05\\.0" + ConformanceRows.DOLBY_VISION_LEVEL;
    }

    return row.source()
        .videoPlaybackFacts()
        .flatMap(VideoPlaybackFacts::codecString)
        .map(Pattern::quote)
        .orElseThrow();
  }

  // ADR 0013: every variant of an encode carries the one codec profile that the decision plans, at
  // the decision's bit depth, which an AV1 codec string names and an H.264 High or H.265 profile
  // implies.
  private static String encodedCodecsPattern(TranscodeDecision decision) {
    return switch (decision.encodeCodecProfile().orElseThrow()) {
      case H264_HIGH -> "avc1\\.64[0-9A-F]{4}";
      case HEVC_MAIN -> "hvc1\\.1\\.6\\.L\\d+(\\.[0-9A-F]{2})*";
      case HEVC_MAIN_10 -> "hvc1\\.2\\.4\\.L\\d+(\\.[0-9A-F]{2})*";
      case AV1_MAIN ->
          "av01\\.0\\.\\d\\dM\\.%02d".formatted(decision.videoEncodeFormat().bitDepth());
    };
  }

  // ADR 0013: a copy that keeps Dolby Vision on a PQ or HLG base announces it in
  // SUPPLEMENTAL-CODECS with the brand of its base, db1p for PQ and db4h for HLG.
  private static Optional<String> supplementalCodecsOf(ExpectedOutput expected) {
    var level = ConformanceRows.DOLBY_VISION_LEVEL;
    return expected
        .profile()
        .flatMap(profile ->
            switch (profile) {
              case PROFILE_8_1 -> Optional.of("dvh1.08.0" + level + "/db1p");
              case PROFILE_8_4 -> Optional.of("dvh1.08.0" + level + "/db4h");
              case PROFILE_10_1 -> Optional.of("dav1.10.0" + level + "/db1p");
              case PROFILE_10_4 -> Optional.of("dav1.10.0" + level + "/db4h");
              case PROFILE_5, PROFILE_10_0 -> Optional.empty();
            });
  }

  // ADR 0013 and ADR 0036: every entry names a PQ or HLG output's range. An SDR copy that keeps
  // Dolby Vision names SDR explicitly, but its encoded lower variants keep none. Every other SDR
  // entry names no range.
  private static List<Optional<String>> videoRangesOf(ExpectedOutput expected, int entries) {
    if (expected.range() != VideoRange.SDR) {
      return Collections.nCopies(entries, Optional.of(expected.range().name()));
    }

    var ranges = new ArrayList<Optional<String>>(Collections.nCopies(entries, Optional.empty()));
    if (expected.kind() == OutputKind.SDR_BASE_COPY) {
      ranges.set(0, Optional.of("SDR"));
    }

    return ranges;
  }
}
